/*
 * Copyright (c) 2026 MintJams Inc.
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

package org.mintjams.rt.cms.internal.desktop;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.jcr.AccessDeniedException;
import javax.jcr.Credentials;
import javax.jcr.NoSuchWorkspaceException;
import javax.jcr.Node;
import javax.jcr.PathNotFoundException;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.CmsConfiguration;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.graphql.AppRoles;
import org.mintjams.rt.cms.internal.pubsub.TopicMessages;
import org.mintjams.rt.cms.internal.script.Scripts;
import org.mintjams.rt.cms.internal.script.WorkspaceScriptContext;
import org.mintjams.rt.cms.internal.security.auth.saml2.Saml2Credentials;
import org.mintjams.rt.cms.internal.web.CmsServlet;
import org.mintjams.rt.cms.internal.web.Webs;
import org.mintjams.script.ScriptAPI;
import org.mintjams.script.resource.Resource;
import org.mintjams.tools.adapter.Adaptables;
import org.mintjams.tools.lang.ClassLoaders;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.servlet.whiteboard.HttpWhiteboardConstants;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import groovy.lang.GroovyClassLoader;

/**
 * Desktop sessions: lets an app on the user's computer that is handed an
 * address read and save a file of the repository on behalf of the user who
 * opened it, through a handler that an installed Webtop app declares
 * ({@link DesktopHandlers}).
 *
 * <pre>
 * POST /bin/desktop.cgi/&lt;workspace&gt;/open                   the browser: open a session
 * GET  /bin/desktop.cgi/&lt;workspace&gt;/sessions               the browser: the user's sessions
 * POST /bin/desktop.cgi/&lt;workspace&gt;/sessions/&lt;id&gt;/close    the browser: end one
 * POST /bin/desktop.cgi/&lt;workspace&gt;/sessions/&lt;id&gt;/forget   the browser: list an ended one no more
 *      /bin/desktop.cgi/&lt;workspace&gt;/s/&lt;token&gt;/…            the desktop app: any method, handed to the handler
 * </pre>
 *
 * <p>This servlet knows nothing of any desktop app. It does the two things a
 * handler cannot do for itself, and leaves the rest — what address the app is
 * started with, what its requests mean, what is locked and when — to the
 * handler.
 *
 * <p><b>Whose requests they are.</b> The desktop app carries no sign-in: its
 * requests have no cookie, and nothing in them says who sent them. A session
 * is opened by the browser, with the user's own login, from the CMS's own
 * pages; the address the desktop app is given holds a token that names the
 * session, and every request to it is served under a repository session
 * opened with the sign-in identity of the user who opened it. So the user's
 * rights apply as they stand at that moment, and a handler cannot serve a
 * request as anyone else. The token is a random value kept nowhere: the
 * session's record is named by its hash ({@link DesktopSessions}).
 *
 * <p><b>An address that ends in a file name.</b> What follows the token is
 * the handler's: a desktop app wants the name of the file at the end of the
 * address, and may ask about the "folder" above it.
 *
 * <p><b>How long.</b> A session lasts as long as its handler keeps extending
 * it, never longer than {@code desktop.yml} allows, and ends when the handler
 * or the user says so. Nothing runs in the background: a session whose time
 * has passed is ended when it is next looked at, and the records of ended
 * sessions are removed when another is opened.
 *
 * <p>An address that names no open session answers 404 to everything, whether
 * the token was never one, the session has ended or its time has passed.
 */
@Component(service = Servlet.class, property = {
		HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_PATTERN + "=" + CmsConfiguration.DESKTOP_CGI_PATH + "/*",
		HttpWhiteboardConstants.HTTP_WHITEBOARD_CONTEXT_SELECT + "=("
				+ HttpWhiteboardConstants.HTTP_WHITEBOARD_CONTEXT_NAME + "=org.osgi.service.http)" })
public class DesktopServlet extends CmsServlet {
	private static final long serialVersionUID = 1L;

	/** The topic the user is told on that a session of theirs was opened, ended, or has something new to tell. */
	static final String TOPIC = "desktop/sessions";

	private static final int MAX_OPEN_BODY = 16 * 1024;

	private static final String METHOD_OPEN = "open";
	private static final String METHOD_SERVICE = "service";
	private static final String METHOD_CLOSE = "close";

	static final String REASON_CLOSED = "closed";

	@Override
	protected void service(HttpServletRequest request, HttpServletResponse response)
			throws ServletException, IOException {
		// /<workspace>/open | /<workspace>/sessions[/<id>/close] | /<workspace>/s/<token>[/<rest>]
		String pathInfo = Webs.getEffectivePathInfo(request);
		String[] parts = (pathInfo == null) ? new String[0] : pathInfo.replaceFirst("^/", "").split("/", 4);
		DesktopConfiguration config = DesktopConfiguration.get();
		if (parts.length < 2 || parts[0].isEmpty() || !config.isEnabled()) {
			sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
			return;
		}
		String workspace = parts[0];
		try {
			if ("s".equals(parts[1])) {
				if (parts.length < 3) {
					sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
					return;
				}
				desktop(request, response, config, workspace, parts[2], (parts.length == 4) ? parts[3] : "");
				return;
			}

			response.setHeader("Cache-Control", "no-store");
			response.setHeader("X-Content-Type-Options", "nosniff");
			if (parts.length == 2 && "open".equals(parts[1])) {
				open(request, response, config, workspace);
			} else if (parts.length == 2 && "sessions".equals(parts[1])) {
				sessions(request, response, workspace);
			} else if (parts.length == 4 && "sessions".equals(parts[1]) && "close".equals(parts[3])) {
				close(request, response, config, workspace, parts[2]);
			} else if (parts.length == 4 && "sessions".equals(parts[1]) && "forget".equals(parts[3])) {
				forget(request, response, workspace, parts[2]);
			} else {
				sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
			}
		} catch (NoSuchWorkspaceException ex) {
			sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
		} catch (RepositoryException ex) {
			CmsService.getLogger(getClass()).error("Desktop session request failed: " + request.getMethod() + " "
					+ withoutToken(parts), ex);
			sendText(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "The request failed.");
		}
	}

	// ---- opening (the browser) ----

	private void open(HttpServletRequest request, HttpServletResponse response, DesktopConfiguration config,
			String workspace) throws IOException, RepositoryException {
		if (!"POST".equals(request.getMethod())) {
			sendText(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "POST only.");
			return;
		}
		Saml2Credentials user = signedIn(request, response);
		if (user == null || !isOwnPage(request, response)) {
			return;
		}
		String contentType = request.getContentType();
		if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("application/json")) {
			sendText(response, HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE, "The body must be application/json.");
			return;
		}
		JsonObject body;
		try (InputStream in = request.getInputStream()) {
			byte[] bytes = in.readNBytes(MAX_OPEN_BODY + 1);
			if (bytes.length > MAX_OPEN_BODY) {
				sendText(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "Too large.");
				return;
			}
			body = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
		} catch (Throwable ex) {
			sendText(response, HttpServletResponse.SC_BAD_REQUEST, "The body is not a JSON object.");
			return;
		}
		String handlerId = string(body.get("handler"));
		String path = string(body.get("path"));
		if (!DesktopHandlers.isId(handlerId)) {
			sendText(response, HttpServletResponse.SC_BAD_REQUEST, "handler is required: <app>/<name>.");
			return;
		}
		if (path == null || !path.startsWith("/")) {
			sendText(response, HttpServletResponse.SC_BAD_REQUEST, "path is required.");
			return;
		}
		if (body.has("options") && !body.get("options").isJsonNull() && !body.get("options").isJsonObject()) {
			sendText(response, HttpServletResponse.SC_BAD_REQUEST, "options is not an object.");
			return;
		}
		if (config.getError() != null) {
			// What is wrong with the file is in the log.
			sendText(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
					"Desktop sessions cannot be opened until the server's configuration (" + DesktopConfiguration.FILE_NAME + ") is fixed.");
			return;
		}
		// The address is the session's credential: it is not sent in the clear.
		if (config.isHttpsRequired() && !"https".equalsIgnoreCase(request.getScheme()) && !isLoopback(request)) {
			sendReason(response, HttpServletResponse.SC_FORBIDDEN, "insecure");
			return;
		}

		long now = System.currentTimeMillis();
		DesktopSessions.Record record = new DesktopSessions.Record();
		Map<String, Object> answer;
		try (WorkspaceScriptContext context = new WorkspaceScriptContext(workspace)) {
			context.setCredentials(user);
			Scripts.prepareAPIs(context);
			Session session = context.adaptTo(Session.class);

			Node node;
			try {
				node = session.getNode(path);
			} catch (PathNotFoundException ex) {
				sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
				return;
			} catch (AccessDeniedException ex) {
				sendText(response, HttpServletResponse.SC_FORBIDDEN, "Access denied.");
				return;
			}
			if (!JCRs.isFile(node)) {
				sendText(response, HttpServletResponse.SC_BAD_REQUEST, "Not a file.");
				return;
			}
			DesktopHandlers.Handler handler = DesktopHandlers.find(session, handlerId);
			if (handler == null || !AppRoles.isOffered(session, handler.roles)) {
				sendReason(response, HttpServletResponse.SC_NOT_FOUND, "handler");
				return;
			}

			String token = DesktopSessions.newToken();
			record.id = DesktopSessions.newToken();
			record.tokenHash = DesktopSessions.hash(token);
			record.userId = session.getUserID();
			record.identity = DesktopSessions.seal(CmsService.getEncryptor(), user);
			record.handler = handler.id;
			record.fileId = node.getIdentifier();
			record.path = node.getPath();
			record.created = now;
			record.expires = now + config.getSessionIdleSeconds() * 1000L;
			record.options = DesktopSessions.toMap(body.get("options"));

			String url = ownOrigin(request) + CmsConfiguration.DESKTOP_CGI_PATH + "/" + encode(workspace) + "/s/" + token + "/";
			Object result;
			try {
				DesktopSession call = new DesktopSession(record, workspace, url, "", context.getSession(),
						context.getSession().getResourceByIdentifier(record.fileId), null, null,
						now + config.getSessionTtlSeconds() * 1000L);
				result = invoke(workspace, handler, METHOD_OPEN, context, call, false);
			} catch (Throwable ex) {
				CmsService.getLogger(getClass()).error("Desktop session not opened: user=" + record.userId + " workspace="
						+ workspace + " path=" + record.path + " handler=" + handler.id, ex);
				sendText(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "The session could not be opened.");
				return;
			}
			answer = (result instanceof Map) ? DesktopSessions.toMap(DesktopSessions.toJson(result)) : new LinkedHashMap<>();
		}

		// A session its handler ended while opening it was refused: no record is kept of it.
		if (record.isOpen()) {
			Session service = DesktopSessions.login(workspace);
			try {
				DesktopSessions.sweep(service, now);
				DesktopSessions.save(service, record);
			} finally {
				service.logout();
			}
			publish(workspace, record, "opened");
			CmsService.getLogger(getClass()).info("Desktop session opened: user={} workspace={} path={} handler={}",
					record.userId, workspace, record.path, record.handler);
		}

		JsonObject out = DesktopSessions.toJson(answer).getAsJsonObject();
		out.addProperty("id", record.id);
		out.addProperty("handler", record.handler);
		out.addProperty("open", record.isOpen());
		out.addProperty("expires", record.expires);
		// Why the handler refused the session. One that is open has no such reason,
		// and whatever the handler answered under that name is left as it is.
		if (!record.isOpen()) {
			out.addProperty("reason", record.reason);
		}
		sendJson(response, HttpServletResponse.SC_OK, out);
	}

	// ---- the user's sessions (the browser) ----

	private void sessions(HttpServletRequest request, HttpServletResponse response, String workspace)
			throws IOException, RepositoryException {
		if (!"GET".equals(request.getMethod())) {
			sendText(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "GET only.");
			return;
		}
		Saml2Credentials user = signedIn(request, response);
		if (user == null) {
			return;
		}
		String userId = userId(user, workspace);
		long now = System.currentTimeMillis();
		JsonArray list = new JsonArray();
		Session service = DesktopSessions.login(workspace);
		try {
			for (DesktopSessions.Record record : DesktopSessions.list(service, userId)) {
				if (record.settle(now)) {
					DesktopSessions.save(service, record);
					publish(workspace, record, "ended");
				}
				list.add(toJson(record));
			}
		} finally {
			service.logout();
		}
		JsonObject out = new JsonObject();
		out.add("sessions", list);
		sendJson(response, HttpServletResponse.SC_OK, out);
	}

	private void close(HttpServletRequest request, HttpServletResponse response, DesktopConfiguration config,
			String workspace, String id) throws IOException, RepositoryException {
		if (!"POST".equals(request.getMethod())) {
			sendText(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "POST only.");
			return;
		}
		Saml2Credentials user = signedIn(request, response);
		if (user == null || !isOwnPage(request, response)) {
			return;
		}
		String userId = userId(user, workspace);
		long now = System.currentTimeMillis();
		Session service = DesktopSessions.login(workspace);
		try {
			DesktopSessions.Record record = DesktopSessions.findById(service, userId, id);
			if (record == null) {
				sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
				return;
			}
			boolean changed = record.settle(now);
			if (record.isOpen()) {
				changed = true;
				// The handler lets go of what it holds for the session (a lock, say), if it has anything to do.
				try (WorkspaceScriptContext context = new WorkspaceScriptContext(workspace)) {
					context.setCredentials(user);
					Scripts.prepareAPIs(context);
					Session session = context.adaptTo(Session.class);
					DesktopHandlers.Handler handler = DesktopHandlers.find(session, record.handler);
					Resource file = context.getSession().getResourceByIdentifier(record.fileId);
					if (handler != null && file.exists()) {
						invoke(workspace, handler, METHOD_CLOSE, context, new DesktopSession(record, workspace, null, "",
								context.getSession(), file, null, null, record.created + config.getSessionTtlSeconds() * 1000L), true);
					}
				} catch (Throwable ex) {
					CmsService.getLogger(getClass()).warn("The handler of a desktop session failed to close it: user=" + userId
							+ " workspace=" + workspace + " handler=" + record.handler, ex);
				}
				if (record.isOpen()) {
					record.ended = now;
					record.reason = REASON_CLOSED;
				}
			}
			if (changed) {
				DesktopSessions.save(service, record);
				publish(workspace, record, "ended");
				CmsService.getLogger(getClass()).info("Desktop session ended: user={} workspace={} path={} handler={} reason={}",
						record.userId, workspace, record.path, record.handler, record.reason);
			}
			sendJson(response, HttpServletResponse.SC_OK, toJson(record));
		} finally {
			service.logout();
		}
	}

	/**
	 * Removes the record of a session that has ended, so that the user's
	 * sessions list it no more: the user has seen that it ended and has
	 * nothing left to do about it. A session that is open is not forgotten;
	 * it is closed first.
	 */
	private void forget(HttpServletRequest request, HttpServletResponse response, String workspace, String id)
			throws IOException, RepositoryException {
		if (!"POST".equals(request.getMethod())) {
			sendText(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "POST only.");
			return;
		}
		Saml2Credentials user = signedIn(request, response);
		if (user == null || !isOwnPage(request, response)) {
			return;
		}
		String userId = userId(user, workspace);
		long now = System.currentTimeMillis();
		Session service = DesktopSessions.login(workspace);
		try {
			DesktopSessions.Record record = DesktopSessions.findById(service, userId, id);
			if (record == null) {
				sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
				return;
			}
			record.settle(now);
			if (record.isOpen()) {
				sendText(response, HttpServletResponse.SC_CONFLICT, "The session is open.");
				return;
			}
			DesktopSessions.remove(service, record);
			publish(workspace, record, "forgotten");
			JsonObject out = new JsonObject();
			out.addProperty("id", record.id);
			out.addProperty("forgotten", true);
			sendJson(response, HttpServletResponse.SC_OK, out);
		} finally {
			service.logout();
		}
	}

	// ---- the desktop app's requests ----

	private void desktop(HttpServletRequest request, HttpServletResponse response, DesktopConfiguration config,
			String workspace, String token, String rest) throws IOException, RepositoryException {
		long now = System.currentTimeMillis();
		DesktopSessions.Record record;
		Session service = DesktopSessions.login(workspace);
		try {
			record = DesktopSessions.findByToken(service, token);
			if (record != null && record.settle(now)) {
				DesktopSessions.save(service, record);
				publish(workspace, record, "ended");
			}
		} finally {
			service.logout();
		}
		Saml2Credentials user = (record != null && record.isOpen()) ? record.credentials(CmsService.getEncryptor()) : null;
		if (user == null) {
			sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
			return;
		}

		String notes = record.notesJson();
		String info = DesktopSessions.toJson(record.info).toString();
		long expires = record.expires;
		try (WorkspaceScriptContext context = new WorkspaceScriptContext(workspace)) {
			context.setAttribute("request", request);
			context.setAttribute("response", response);
			context.setCredentials(user);
			Scripts.prepareAPIs(context);
			DesktopHandlers.Handler handler = null;
			DesktopSession call = null;
			try {
				// What the request carries by way of credentials is not looked at: the session says who it is.
				Session session = context.adaptTo(Session.class);
				Resource file = context.getSession().getResourceByIdentifier(record.fileId);
				DesktopHandlers.Handler declared = DesktopHandlers.find(session, record.handler);
				// The app may have been removed or be offered to the user no more; the file may be gone, or no longer the user's to read.
				if (declared != null && AppRoles.isOffered(session, declared.roles) && file.exists() && !file.isCollection()) {
					handler = declared;
					String url = ownOrigin(request) + CmsConfiguration.DESKTOP_CGI_PATH + "/" + encode(workspace) + "/s/" + token + "/";
					call = new DesktopSession(record, workspace, url, rest, context.getSession(), file, request, response,
							record.created + config.getSessionTtlSeconds() * 1000L);
				}
			} catch (Throwable ex) {
				// The user can no longer sign in.
				CmsService.getLogger(getClass()).warn("Desktop session request refused: user=" + record.userId + " workspace="
						+ workspace + " handler=" + record.handler + ": " + ex);
			}
			if (handler == null) {
				sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
				return;
			}
			try {
				invoke(workspace, handler, METHOD_SERVICE, context, call, false);
			} catch (Throwable ex) {
				CmsService.getLogger(getClass()).error("Desktop session request failed: user=" + record.userId + " workspace="
						+ workspace + " handler=" + record.handler + " " + request.getMethod(), ex);
				// The session goes on as it was: what the handler noted on the way to failing is not kept.
				if (!response.isCommitted()) {
					response.reset();
					sendText(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "The request failed.");
				}
				return;
			}
		}

		if (!record.isOpen() || record.expires != expires || !record.notesJson().equals(notes)) {
			service = DesktopSessions.login(workspace);
			try {
				DesktopSessions.save(service, record);
			} finally {
				service.logout();
			}
			if (!record.isOpen()) {
				publish(workspace, record, "ended");
				CmsService.getLogger(getClass()).info("Desktop session ended: user={} workspace={} path={} handler={} reason={}",
						record.userId, workspace, record.path, record.handler, record.reason);
			} else if (!DesktopSessions.toJson(record.info).toString().equals(info)) {
				// What the handler tells the user's Webtop changed: the Webtop reads the session again.
				publish(workspace, record, "changed");
			}
		}
	}

	// ---- the handler ----

	/**
	 * Calls the static method of the handler's class with the script API of
	 * the session's user and the session. Returns what the method returns;
	 * {@code null} too when the method is {@code optional} and the class has
	 * none of that name.
	 */
	private static Object invoke(String workspace, DesktopHandlers.Handler handler, String methodName,
			WorkspaceScriptContext context, DesktopSession call, boolean optional) throws Exception {
		Object api = context.getAttribute(ScriptAPI.class.getSimpleName());
		// The handlers are sources of the workspace, which the Groovy loader of the workspace compiles.
		ClassLoader workspaceLoader = CmsService.getWorkspaceClassLoaderProvider(workspace).getClassLoader();
		ClassLoader groovyLoader = Adaptables.getAdapter(workspaceLoader, GroovyClassLoader.class);
		ClassLoader classLoader = (groovyLoader != null) ? groovyLoader : workspaceLoader;
		try (Closeable c = ClassLoaders.withClassLoader(classLoader)) {
			Class<?> type = classLoader.loadClass(handler.className);
			for (Method method : type.getMethods()) {
				if (method.getName().equals(methodName) && Modifier.isStatic(method.getModifiers())
						&& method.getParameterCount() == 2) {
					try {
						return method.invoke(null, api, call);
					} catch (InvocationTargetException ex) {
						if (ex.getCause() instanceof Exception) {
							throw (Exception) ex.getCause();
						}
						throw ex;
					}
				}
			}
			if (optional) {
				return null;
			}
			throw new NoSuchMethodException(handler.className + "." + methodName + " with 2 parameters");
		}
	}

	// ---- helpers ----

	/** The browser's login, or null after answering 401. */
	private static Saml2Credentials signedIn(HttpServletRequest request, HttpServletResponse response) throws IOException {
		Credentials credentials = Webs.getCredentials(request);
		if (!(credentials instanceof Saml2Credentials)) {
			sendText(response, HttpServletResponse.SC_UNAUTHORIZED, "Sign in first.");
			return null;
		}
		return (Saml2Credentials) credentials;
	}

	/**
	 * Whether the request comes from one of the CMS's own pages; answers 403
	 * when it does not. The browser login is honoured from those pages only,
	 * so another site cannot open or end a user's sessions through the
	 * user's browser.
	 */
	private static boolean isOwnPage(HttpServletRequest request, HttpServletResponse response) throws IOException {
		if (!Webs.isOwnOrigin(request)) {
			sendText(response, HttpServletResponse.SC_FORBIDDEN, "Cross-origin requests are refused.");
			return false;
		}
		return true;
	}

	/** The address the browser reached the CMS by, a default port left out (a proxy may spell it out). */
	private static String ownOrigin(HttpServletRequest request) {
		return Webs.getOwnOrigin(request);
	}

	private static boolean isLoopback(HttpServletRequest request) {
		String host = String.valueOf(request.getHeader("Host")).toLowerCase(Locale.ROOT);
		if (host.startsWith("[")) {
			int end = host.indexOf(']');
			return end != -1 && "[::1]".equals(host.substring(0, end + 1));
		}
		int colon = host.indexOf(':');
		String name = (colon == -1) ? host : host.substring(0, colon);
		return "localhost".equals(name) || "127.0.0.1".equals(name);
	}

	/** The id the user has in the repository. */
	private static String userId(Saml2Credentials user, String workspace) throws RepositoryException {
		Session session = CmsService.getRepository().login(user, workspace);
		try {
			return session.getUserID();
		} finally {
			session.logout();
		}
	}

	private static void publish(String workspace, DesktopSessions.Record record, String type) {
		try {
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("type", type);
			payload.put("id", record.id);
			payload.put("handler", record.handler);
			payload.put("reason", record.reason);
			TopicMessages.publish(workspace, TOPIC, payload, record.userId, List.of(record.userId), null, true);
		} catch (Throwable ex) {
			// The Webtop reads the sessions again on its own; a message that is not sent loses nothing.
			CmsService.getLogger(DesktopServlet.class).warn("A desktop session message was not published.", ex);
		}
	}

	/** A session as the user's Webtop is told of it. Neither the token nor the handler's notes are in it. */
	private static JsonObject toJson(DesktopSessions.Record record) {
		JsonObject json = new JsonObject();
		json.addProperty("id", record.id);
		json.addProperty("handler", record.handler);
		json.addProperty("path", record.path);
		json.addProperty("fileId", record.fileId);
		json.addProperty("open", record.isOpen());
		json.addProperty("created", record.created);
		json.addProperty("expires", record.expires);
		if (!record.isOpen()) {
			json.addProperty("ended", record.ended);
			json.addProperty("reason", record.reason);
		}
		json.add("info", DesktopSessions.toJson(record.info));
		return json;
	}

	/** The request, without the token, for the log. */
	private static String withoutToken(String[] parts) {
		if (parts.length >= 3 && "s".equals(parts[1])) {
			return "/" + parts[0] + "/s/…" + ((parts.length == 4) ? "/" + parts[3] : "");
		}
		return "/" + String.join("/", parts);
	}

	private static String string(JsonElement e) {
		return (e == null || e.isJsonNull() || !e.isJsonPrimitive()) ? null : e.getAsString();
	}

	private static String encode(String s) {
		return URLEncoder.encode(s, StandardCharsets.UTF_8);
	}

	private static void sendReason(HttpServletResponse response, int status, String reason) throws IOException {
		JsonObject json = new JsonObject();
		json.addProperty("reason", reason);
		sendJson(response, status, json);
	}

	private static void sendJson(HttpServletResponse response, int status, JsonObject json) throws IOException {
		byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
		response.setStatus(status);
		response.setContentType("application/json; charset=utf-8");
		response.setContentLength(bytes.length);
		try (OutputStream out = response.getOutputStream()) {
			out.write(bytes);
		}
	}

	private static void sendText(HttpServletResponse response, int status, String message) throws IOException {
		byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
		response.setStatus(status);
		response.setContentType("text/plain; charset=utf-8");
		response.setContentLength(bytes.length);
		try (OutputStream out = response.getOutputStream()) {
			out.write(bytes);
		}
	}

}
