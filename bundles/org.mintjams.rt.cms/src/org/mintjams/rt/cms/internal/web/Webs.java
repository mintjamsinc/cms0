/*
 * Copyright (c) 2022 MintJams Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package org.mintjams.rt.cms.internal.web;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;

import javax.jcr.Credentials;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.apache.commons.lang3.StringUtils;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.CmsConfiguration;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.script.Scripts;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;
import org.mintjams.rt.cms.internal.security.auth.AuthToken;
import org.mintjams.rt.cms.internal.script.WorkspaceScriptContext;
import org.mintjams.script.YAML;
import org.mintjams.script.resource.Resource;
import org.mintjams.script.resource.ResourceException;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;
import org.mintjams.tools.util.ActionContext;

public class Webs {

	public static final String CONTENT_PATH = "/content";
	public static final String DEFAULT_WEB_TEMPLATE_PATH = "/content/WEB-INF/templates";
	public static final String DEFAULT_WEB_YML_PATH = "/content/WEB-INF/web.yml";
	public static final String WEB_TEMPLATE = "web.template";
	/**
	 * Reserved name of the per-folder rendering descriptor. A file with this
	 * name declares how the files in its folder (and descendants) are rendered,
	 * so that content can be bound to a template without setting the
	 * {@link #WEB_TEMPLATE} property on every file. It is a configuration file,
	 * never served over the web (see {@code CheckProtectedAction}).
	 *
	 * <p>Note: hidden-from-the-web status is decided by this explicit reserved
	 * name, not by a "leading dot" rule. Dot-prefixed paths such as
	 * {@code /.well-known/} (used by ACME / Let's Encrypt) remain publicly
	 * served.</p>
	 */
	public static final String WEB_DESCRIPTOR_NAME = ".web.yml";
	public static final String PREVIEW_CONTENT_TYPE = "application/vnd.cms.preview+json";

	public static final String AUTHENTICATED_FACTORS_ATTRIBUTE = "org.mintjams.cms.security.auth.AuthenticatedFactors";

	private Webs() {}

	/**
	 * The origin this request was addressed to, written as a browser writes it
	 * in {@code Origin}: the scheme and the {@code Host} header, without the
	 * scheme's default port. Behind a proxy both come from its forwarding
	 * headers, and a proxy may forward the host with the default port spelled
	 * out ({@code host:443}). Returns {@code null} when the request has no
	 * {@code Host}.
	 */
	public static String getOwnOrigin(HttpServletRequest request) {
		String host = request.getHeader("Host");
		if (host == null || host.isEmpty()) {
			return null;
		}
		String scheme = request.getScheme();
		return scheme + "://" + stripDefaultPort(host, scheme);
	}

	/**
	 * Whether the request's {@code Origin} header names this server: scheme,
	 * host and port, a default port written out or left out alike. False when
	 * the request has no {@code Origin} or no {@code Host}.
	 */
	public static boolean isOwnOrigin(HttpServletRequest request) {
		String origin = request.getHeader("Origin");
		String own = getOwnOrigin(request);
		if (origin == null || own == null) {
			return false;
		}
		int p = origin.indexOf("://");
		if (p == -1) {
			return false;
		}
		String scheme = origin.substring(0, p);
		return (scheme + "://" + stripDefaultPort(origin.substring(p + 3), scheme)).equalsIgnoreCase(own);
	}

	/**
	 * Whether {@code origin} names the host and port this request was
	 * addressed to, a default port written out or left out alike. The scheme
	 * is not compared: behind a TLS-terminating proxy the scheme the servlet
	 * sees need not be the one the browser used. {@link #isOwnOrigin} is the
	 * stricter check, for what may be opened over HTTPS only.
	 */
	public static boolean isOwnHost(HttpServletRequest request, String origin) {
		String host = request.getHeader("Host");
		if (host == null || host.isEmpty() || origin == null) {
			return false;
		}
		int p = origin.indexOf("://");
		if (p == -1) {
			return false;
		}
		String scheme = origin.substring(0, p);
		return stripDefaultPort(origin.substring(p + 3), scheme).equalsIgnoreCase(stripDefaultPort(host, scheme));
	}

	/** {@code host[:port]} without the port when it is the default one of {@code scheme}. */
	public static String stripDefaultPort(String host, String scheme) {
		if ("https".equalsIgnoreCase(scheme) && host.endsWith(":443")) {
			return host.substring(0, host.length() - 4);
		}
		if ("http".equalsIgnoreCase(scheme) && host.endsWith(":80")) {
			return host.substring(0, host.length() - 3);
		}
		return host;
	}

	/**
	 * Resolves the authenticated credentials of the request: from the HTTP
	 * session when the login was established on it (the SAML sign-in writes
	 * them there), or from the cluster-portable authentication token. The
	 * token travels with every request and is read on whichever node the
	 * request reaches, so credentials restored from it are kept as request
	 * attributes only: a stateless call (GraphQL, MCP, a download) creates no
	 * HTTP session, and in a cluster nothing is written to the shared session
	 * store for it. Returns {@code null} when the request carries no
	 * authentication.
	 */
	public static Credentials getCredentials(HttpServletRequest request) {
		Object cached = request.getAttribute(Credentials.class.getName());
		if (cached instanceof Credentials) {
			return (Credentials) cached;
		}

		HttpSession session = request.getSession(false);
		if (session != null) {
			Object credentials = session.getAttribute(Credentials.class.getName());
			if (credentials instanceof Credentials) {
				return (Credentials) credentials;
			}
		}

		AuthToken.Restored restored = AuthToken.restore(request);
		if (restored == null) {
			return null;
		}

		request.setAttribute(Credentials.class.getName(), restored.getCredentials());
		request.setAttribute(AUTHENTICATED_FACTORS_ATTRIBUTE, restored.getAuthenticatedFactors());
		return restored.getCredentials();
	}

	public static WorkspaceScriptContext newActionScriptContext(String workspaceName, HttpServletRequest request) {
		WorkspaceScriptContext context = new WorkspaceScriptContext(workspaceName);
		request.setAttribute(WorkspaceScriptContext.class.getName(), context);
		return context;
	}

	public static WorkspaceScriptContext getActionScriptContext(HttpServletRequest request) {
		return (WorkspaceScriptContext) request.getAttribute(WorkspaceScriptContext.class.getName());
	}

	/**
	 * The site configuration, {@code /content/WEB-INF/web.yml}. A workspace
	 * without the file (or with an empty one) is served with
	 * {@link #defaultWebConfig()}. A file that exists but the caller cannot read
	 * is not taken for a missing one: its filters and error pages must not be
	 * skipped, so that stays an error.
	 */
	@SuppressWarnings("unchecked")
	public static Map<String, Object> getWebConfig(ActionContext context) {
		WorkspaceScriptContext ctx = Scripts.getWorkspaceScriptContext(context);
		Map<String, Object> webConfig = (Map<String, Object>) ctx.getAttribute("webConfig");
		if (webConfig == null) {
			try {
				Resource resource = ctx.getSession().getResource(DEFAULT_WEB_YML_PATH);
				if (!resource.exists() && !existsForService(ctx.getWorkspaceName(), DEFAULT_WEB_YML_PATH)) {
					webConfig = defaultWebConfig();
				} else {
					webConfig = (Map<String, Object>) ctx.adaptTo(YAML.class).parse(resource);
					if (webConfig == null) {
						webConfig = defaultWebConfig();
					}
				}
				ctx.setAttribute("webConfig", webConfig);
			} catch (ResourceException | IOException | RepositoryException ex) {
				throw Cause.create(ex).wrap(IllegalStateException.class);
			}
		}
		return webConfig;
	}

	/**
	 * What a workspace without {@code web.yml} is served with: the welcome files
	 * {@code index.html} and {@code index.gsp}, HTML as the default content type,
	 * no filters and no error pages.
	 */
	public static Map<String, Object> defaultWebConfig() {
		Map<String, Object> headers = new LinkedHashMap<>();
		headers.put("Content-Type", "text/html; charset=utf-8");
		Map<String, Object> config = new LinkedHashMap<>();
		config.put("welcomeFiles", new ArrayList<>(Arrays.asList("index.html", "index.gsp")));
		config.put("defaultResponseHeaders", headers);
		return config;
	}

	private static boolean existsForService(String workspaceName, String path) throws RepositoryException {
		Session session = CmsService.getRepository().login(new CmsServiceCredentials(), workspaceName);
		try {
			return session.nodeExists(path);
		} finally {
			session.logout();
		}
	}

	@SuppressWarnings("unchecked")
	public static Map<String, Object> getDefaultResponseHeaderConfig(ActionContext context) {
		return  (Map<String, Object>) getWebConfig(context).get("defaultResponseHeaders");
	}

	public static String[] getWelcomeFiles(ActionContext context) {
		String[] a = Scripts.asStringArray(getWebConfig(context).get("welcomeFiles"));
		if (a.length == 0) {
			return new String[] { "index.html", "index.gsp" };
		}
		return a;
	}

	/**
	 * The path of the welcome file that serves the folder at {@code folderPath}:
	 * the first of {@link #getWelcomeFiles} that resolves inside it, the way a
	 * request for that path would (a stored file, a script, or a source rendered
	 * through a template). A welcome file the visitor may not read counts, so
	 * that it answers 403 rather than being skipped. Returns {@code null} when
	 * {@code folderPath} is not a readable folder or none of the welcome files
	 * resolves.
	 */
	public static String findWelcomeFile(ActionContext context, String folderPath) throws RepositoryException {
		WebResourceResolver resolver = new WebResourceResolver(context);
		WebResourceResolver.ResolveResult folder = resolver.resolve(folderPath);
		if (!folder.exists() || !folder.isFolder()) {
			return null;
		}

		String prefix = folderPath.endsWith("/") ? folderPath : folderPath + "/";
		for (String welcomeFile : getWelcomeFiles(context)) {
			WebResourceResolver.ResolveResult result = resolver.resolve(prefix + welcomeFile);
			if (result.isNotFound()) {
				continue;
			}
			if (result.exists() && result.isFolder()) {
				continue;
			}
			return prefix + welcomeFile;
		}
		return null;
	}

	/**
	 * Source extensions that a templated content node may carry in its natural
	 * file name (e.g. {@code index.md}). When a request for an output
	 * representation (e.g. {@code index.html}) cannot be matched directly, the
	 * resolver also looks for a stored source whose name is the same base name
	 * with one of these extensions. The legacy extension-less convention
	 * (a node literally named {@code index}) keeps working regardless of this
	 * setting. Defaults to {@code md}.
	 */
	public static String[] getSourceExtensions(ActionContext context) {
		String[] a = Scripts.asStringArray(getWebConfig(context).get("sourceExtensions"));
		if (a.length == 0) {
			return new String[] { "md" };
		}
		return a;
	}

	@SuppressWarnings("unchecked")
	public static Collection<Map<String, Object>> getErrorPageConfig(ActionContext context) {
		return (Collection<Map<String, Object>>) getWebConfig(context).get("errorPages");
	}

	@SuppressWarnings("unchecked")
	public static Collection<Map<String, Object>> getFilterConfig(ActionContext context) {
		return (Collection<Map<String, Object>>) getWebConfig(context).get("filters");
	}

	public static String getEffectivePathInfo(HttpServletRequest request) {
		DispatcherType type = request.getDispatcherType();
		if (type == DispatcherType.INCLUDE) {
			return (String) request.getAttribute(RequestDispatcher.INCLUDE_PATH_INFO);
		} else {
			return request.getPathInfo();
		}
	}

	public static String getWorkspacePath(ActionContext context) {
		return CmsConfiguration.CMS_CGI_PATH + "/" + Scripts.getWorkspaceScriptContext(context).getWorkspaceName();
	}

	public static String getResourcePath(ActionContext context) {
		String resourcePath = Scripts.getWorkspaceScriptContext(context).getResourcePath();
		if (resourcePath != null) {
			return resourcePath;
		}

		try {
			return getRelativePathWithinWorkspace(JCRs.normalizePath(getEffectivePathInfo(getRequest(context))));
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IllegalStateException.class);
		}
	}

	private static String getRelativePathWithinWorkspace(String path) {
		if (path.length() > 1) {
			path = StringUtils.substring(path, StringUtils.indexOf(path, '/', 1));
		}
		return path;
	}

	public static String getCollectionPath(ActionContext context) {
		String path = getResourcePath(context);
		if (Strings.isEmpty(path) || path.equals("/")) {
			return "/";
		}
		int p = path.lastIndexOf('/');
		if (p <= 0) {
			return "/";
		}
		return path.substring(0, p);
	}

	public static int getResponseStatus(ActionContext context) {
		return getResponse(context).getStatus();
	}

	public static HttpServletRequest getRequest(ActionContext context) {
		return (HttpServletRequest) Scripts.getWorkspaceScriptContext(context).getAttribute("request");
	}

	public static HttpServletResponse getResponse(ActionContext context) {
		return (HttpServletResponse) Scripts.getWorkspaceScriptContext(context).getAttribute("response");
	}

	public static boolean isNormalRequest(HttpServletRequest request) {
		return !isForwardRequest(request) && !isIncludeRequest(request) && !isErrorRequest(request);
	}

	public static boolean isNormalRequest(ActionContext context) {
		return isNormalRequest(getRequest(context));
	}

	public static boolean isForwardRequest(HttpServletRequest request) {
		return (request.getAttribute(RequestDispatcher.FORWARD_REQUEST_URI) != null);
	}

	public static boolean isForwardRequest(ActionContext context) {
		return isForwardRequest(getRequest(context));
	}

	public static boolean isIncludeRequest(HttpServletRequest request) {
		return (request.getAttribute(RequestDispatcher.INCLUDE_REQUEST_URI) != null);
	}

	public static boolean isIncludeRequest(ActionContext context) {
		return isIncludeRequest(getRequest(context));
	}

	public static boolean isErrorRequest(HttpServletRequest request) {
		return (request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI) != null);
	}

	public static boolean isErrorRequest(ActionContext context) {
		return isErrorRequest(getRequest(context));
	}

	public static boolean isPreviewRequest(HttpServletRequest request) {
		String mime = extractMimeType(request.getContentType());
		return isNormalRequest(request) && PREVIEW_CONTENT_TYPE.equals(mime);
	}

	/**
	 * Extracts the MIME type from a Content-Type header value.
	 * For example, "text/html; charset=UTF-8" -> "text/html".
	 * Returns null if contentType is null.
	 */
	public static String extractMimeType(String contentType) {
		if (contentType == null) {
			return null;
		}
		int idx = contentType.indexOf(';');
		String mime = (idx == -1) ? contentType.trim() : contentType.substring(0, idx).trim();
		return mime.toLowerCase(Locale.ROOT);
	}

	public static String encode(String text) throws IOException {
		try {
			return URLEncoder.encode(text, StandardCharsets.UTF_8.name()).replaceAll("\\+", "%20");
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	public static String encodePath(String path) throws IOException {
		try {
			return String.join("/", Arrays.stream(path.split("/")).map(e -> {
				try {
					return encode(e);
				} catch (IOException ex) {
					throw new UncheckedIOException(ex);
				}
			}).toArray(String[]::new));
		} catch (UncheckedIOException ex) {
			throw ex.getCause();
		}
	}

	public static String decode(String text) throws IOException {
		try {
			return URLDecoder.decode(text, StandardCharsets.UTF_8.name());
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

}
