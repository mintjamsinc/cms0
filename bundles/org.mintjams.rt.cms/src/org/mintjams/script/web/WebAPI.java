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

package org.mintjams.script.web;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;

import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.script.WorkspaceScriptContext;
import org.mintjams.rt.cms.internal.web.Webs;
import org.mintjams.script.ScriptingContext;
import org.mintjams.script.resource.Resource;
import org.mintjams.tools.io.Closer;
import org.mintjams.tools.io.IOs;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;

public class WebAPI implements Closeable {

	/**
	 * The most a multipart request body may hold, files and fields together.
	 * Larger files are sent in chunks (the upload API), not in one request.
	 */
	public static final long MULTIPART_MAX_BYTES = 10L * 1024 * 1024;

	/** The most parts, files and fields together, a multipart request may hold. */
	public static final int MULTIPART_MAX_PARTS = 100;

	private WorkspaceScriptContext fContext;
	private boolean fMultipartRead;
	private Map<String, List<Part>> fMultipart;
	private IOException fMultipartError;
	private final Closer fCloser = Closer.create();

	public WebAPI(WorkspaceScriptContext context) throws IOException {
		fContext = context;
	}

	/**
	 * The parts of a multipart request, read when a script first asks for a
	 * parameter, never before: a script that does not want the body (one
	 * that refuses multipart) leaves it unread. Reading stops at
	 * {@link #MULTIPART_MAX_BYTES} and {@link #MULTIPART_MAX_PARTS} with a
	 * {@link WebRequestTooLargeException}, the same one on every later call.
	 * Null when the request is not multipart.
	 */
	private Map<String, List<Part>> getMultipart() throws IOException {
		if (fMultipartError != null) {
			throw fMultipartError;
		}
		if (fMultipartRead) {
			return fMultipart;
		}
		fMultipartRead = true;

		HttpServletRequest request = Webs.getRequest(fContext);
		if (!isMultipartFormData(request)) {
			return null;
		}

		// The container reads the body under the servlet's multipart
		// configuration (whiteboard properties of the servlet): the size
		// limit, the memory threshold and the directory for larger parts.
		Collection<Part> parts;
		try {
			parts = request.getParts();
		} catch (Throwable ex) {
			if (isFileCountExceeded(ex)) {
				fMultipartError = new WebRequestTooLargeException("The multipart request has more than "
						+ MULTIPART_MAX_PARTS + " parts.", ex);
			} else if (isSizeExceeded(ex)) {
				fMultipartError = new WebRequestTooLargeException("The multipart request is larger than "
						+ (MULTIPART_MAX_BYTES / (1024 * 1024)) + " MB: send large files in chunks.", ex);
			} else {
				fMultipartError = Cause.create(ex).wrap(IOException.class);
			}
			throw fMultipartError;
		}
		for (Part e : parts) {
			fCloser.add(new Closeable() {
				@Override
				public void close() throws IOException {
					e.delete();
				}
			});
		}
		if (parts.size() > MULTIPART_MAX_PARTS) {
			fMultipartError = new WebRequestTooLargeException("The multipart request has more than "
					+ MULTIPART_MAX_PARTS + " parts.", null);
			throw fMultipartError;
		}
		Map<String, List<Part>> multipart = new LinkedHashMap<>();
		for (Part e : parts) {
			multipart.computeIfAbsent(e.getName(), k -> new ArrayList<>()).add(e);
		}
		fMultipart = multipart;
		return fMultipart;
	}

	private static boolean isMultipartFormData(HttpServletRequest request) {
		if (!"POST".equalsIgnoreCase(request.getMethod())) {
			return false;
		}
		String contentType = request.getContentType();
		return (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data"));
	}

	/** The container's file-count limit (osgi.http.whiteboard.servlet.multipart.maxFileCount). */
	private static boolean isFileCountExceeded(Throwable ex) {
		for (Throwable t = ex; t != null; t = t.getCause()) {
			if (t.getClass().getSimpleName().equals("FileCountLimitExceededException")) {
				return true;
			}
		}
		return false;
	}

	/** The Servlet specification reports a body over maxFileSize or maxRequestSize as IllegalStateException. */
	private static boolean isSizeExceeded(Throwable ex) {
		for (Throwable t = ex; t != null; t = t.getCause()) {
			if (t instanceof IllegalStateException) {
				return true;
			}
		}
		return false;
	}

	public static WebAPI get(ScriptingContext context) {
		return (WebAPI) context.getAttribute(WebAPI.class.getSimpleName());
	}

	public static ScriptingContext getScriptingContext(ServletRequest request) {
		return (ScriptingContext) request.getAttribute(WorkspaceScriptContext.class.getName());
	}

	private Reader getContentAsReader(String src, String encoding) throws IOException {
		if (src.startsWith("http://") || src.startsWith("https://")) {
			WebResource resource = fetch(src);
			if (Strings.isEmpty(encoding)) {
				encoding = Strings.defaultIfEmpty(resource.getContentEncoding(), StandardCharsets.UTF_8.name());
			}
			return new InputStreamReader(resource.getContentAsStream(), encoding);
		}

		if (src.startsWith("jcr://")) {
			src = src.substring("jcr://".length());
		}

		try {
			Resource resource = ((Resource) fContext.getAttribute("resource")).getResource(src);
			if (Strings.isEmpty(encoding)) {
				return resource.getContentAsReader();
			}
			return new InputStreamReader(resource.getContentAsStream(), encoding);
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	public void importContent(String path, String encoding) throws IOException {
		try (Reader in = getContentAsReader(path, encoding)) {
			IOs.copy(in, fContext.getWriter());
		}
	}

	public void importContent(String path) throws IOException {
		try (Reader in = getContentAsReader(path, null)) {
			IOs.copy(in, fContext.getWriter());
		}
	}

	public void include(String path) throws ServletException, IOException {
		HttpServletRequest request = Webs.getRequest(fContext);
		HttpServletResponse response = Webs.getResponse(fContext);
		request.getRequestDispatcher(toDispatcherPath(path)).include(request, response);
	}

	public void forward(String path) throws ServletException, IOException {
		HttpServletRequest request = Webs.getRequest(fContext);
		HttpServletResponse response = Webs.getResponse(fContext);
		request.getRequestDispatcher(toDispatcherPath(path)).forward(request, response);
	}

	/**
	 * Turns the path given to {@link #include(String)} or {@link #forward(String)}
	 * into the path the servlet container dispatches to.
	 * <p>
	 * An absolute path ({@code /content/...}) names a resource of this workspace.
	 * A relative path is resolved against the folder of the resource that is
	 * currently being rendered, which is the included or forwarded resource when
	 * the call is nested, not the resource the browser requested. The container's
	 * own rule (Servlet specification, section 9.1) would resolve it against the
	 * requested URL throughout, so a part included from several pages could not
	 * include its own neighbours by a relative path.
	 */
	private String toDispatcherPath(String path) {
		String query = "";
		int q = path.indexOf('?');
		if (q != -1) {
			query = path.substring(q);
			path = path.substring(0, q);
		}

		if (!path.startsWith("/")) {
			String base = Webs.getCollectionPath(fContext);
			if (!base.endsWith("/")) {
				base += "/";
			}
			path = JCRs.normalizePath(base + path);
		}

		return Webs.getWorkspacePath(fContext) + path + query;
	}

	public String encodeURIComponent(String value) throws IOException {
		return Webs.encode(value);
	}

	public String encodeURI(String value) throws IOException {
		return Webs.encodePath(value);
	}

	public String decodeURIComponent(String value) throws IOException {
		return Webs.decode(value);
	}

	public WebParameter getParameter(String name) throws IOException {
		Map<String, List<Part>> multipart = getMultipart();
		return new WebParameter(Webs.getRequest(fContext), name, (multipart != null) ? multipart.get(name) : null);
	}

	public WebResource fetch(String uri) throws IOException {
		try {
			// Create HttpClient with timeouts
			HttpClient httpClient = HttpClient.newBuilder()
					.connectTimeout(Duration.ofSeconds(3))
					.build();

			// Create HttpRequest
			HttpRequest request = HttpRequest.newBuilder()
					.uri(URI.create(uri))
					.timeout(Duration.ofSeconds(10))
					.GET()
					.build();

			// Send request and get response
			HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());

			// Check status code
			if (response.statusCode() == 200) {
				// Get content type from headers
				String contentType = response.headers().firstValue("Content-Type").orElse(null);
				String contentEncoding = response.headers().firstValue("Content-Encoding").orElse(null);

				try {
					return fCloser.register(new WebResource(response.body()))
							.setURI(uri)
							.setContentType(contentType)
							.setContentEncoding(contentEncoding);
				} catch (URISyntaxException ex) {
					throw Cause.create(ex).wrap(IOException.class);
				}
			}

			throw new IOException(uri + ": HTTP " + response.statusCode());
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IOException("Request interrupted: " + uri, ex);
		}
	}

	@Override
	public void close() throws IOException {
		fCloser.close();
	}

}
