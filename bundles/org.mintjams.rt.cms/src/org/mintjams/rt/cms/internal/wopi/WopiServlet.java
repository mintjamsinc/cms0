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

package org.mintjams.rt.cms.internal.wopi;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Locale;

import javax.jcr.AccessDeniedException;
import javax.jcr.Credentials;
import javax.jcr.ItemNotFoundException;
import javax.jcr.Node;
import javax.jcr.NoSuchWorkspaceException;
import javax.jcr.PathNotFoundException;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.lock.Lock;
import javax.jcr.lock.LockException;
import javax.jcr.lock.LockManager;
import javax.servlet.Servlet;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.CmsConfiguration;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.graphql.type.PrincipalDisplayNameResolver;
import org.mintjams.rt.cms.internal.localservice.LocalServiceSupervisor;
import org.mintjams.rt.cms.internal.localservice.LocalServices;
import org.mintjams.rt.cms.internal.script.resource.JcrAction;
import org.mintjams.rt.cms.internal.security.auth.saml2.Saml2Credentials;
import org.mintjams.rt.cms.internal.web.CmsServlet;
import org.mintjams.rt.cms.internal.web.Webs;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.http.whiteboard.HttpWhiteboardConstants;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * The WOPI host: lets an editor that runs as a local service (see
 * {@link LocalServices}) open, read and save a file
 * of the repository on behalf of the user who opened it.
 *
 * <pre>
 * POST /bin/wopi.cgi/&lt;workspace&gt;/open                    the browser: start a document session
 * GET  /bin/wopi.cgi/&lt;workspace&gt;/files/&lt;id&gt;              the editor: CheckFileInfo
 * POST /bin/wopi.cgi/&lt;workspace&gt;/files/&lt;id&gt;              the editor: LOCK, REFRESH_LOCK, UNLOCK (X-WOPI-Override)
 * GET  /bin/wopi.cgi/&lt;workspace&gt;/files/&lt;id&gt;/contents     the editor: GetFile
 * POST /bin/wopi.cgi/&lt;workspace&gt;/files/&lt;id&gt;/contents     the editor: PutFile
 * </pre>
 *
 * <p><b>Opening.</b> The browser asks to open a file with its own login. The
 * server decides the mode and issues an access token ({@link WopiAccessToken})
 * and the URL of the editor's page. One session at a time may write a file:
 * an edit is granted only when the user may write the file and nobody holds it,
 * and the server then takes an open-scoped JCR lock on the file — the edit
 * lease. Anyone else who opens the file meanwhile, the same user in another
 * window included, gets a read-only session and is told who holds it. The
 * lock is what other writers see too: the Content Browser shows the file
 * locked, and uploads and other writes are refused until it is released.
 *
 * <p><b>Version control.</b> A file under version control that is checked in
 * cannot be written, so it is opened read-only ({@code "reason":"checkedIn"})
 * and no lease is taken; checking it out is the user's step, taken before the
 * file is opened. The answer says whether the file is under version control
 * and checked out, for what the page asks before and after. A save never
 * makes a version, and one that arrives after the file was checked in is
 * refused (409).
 *
 * <p><b>The lease.</b> The editor takes, refreshes and releases its WOPI lock
 * while it has the document open; those calls refresh and release the JCR
 * lock. A lease the editor never takes up (a window closed before the
 * document loaded) ends with the lock's timeout. A save is accepted only while
 * the token's lock is still the file's lock.
 *
 * <p><b>Room.</b> An editor the CMS runs on this node is given no more
 * documents at a time than fit its share of the node's memory
 * ({@link LocalServiceSupervisor#admit}). An opening beyond that is answered
 * 503 with {@code {"reason":"busy"}}, before a lease is taken.
 *
 * <p><b>The editor's calls</b> carry no CMS login, only the access token. Each
 * one is served under a session opened with the user's sign-in identity from
 * the token, so the user's current rights apply. How long the token is valid
 * is set in {@code wopi.yml} (see {@link WopiConfiguration}).
 *
 * <p><b>Only the editor's.</b> The token passes through the user's browser,
 * and these URLs answer wherever the CMS does. An editor whose discovery
 * publishes a proof key signs every call, and a call that carries a valid
 * token without the editor's signature is refused ({@link WopiProof}): a
 * token that got into other hands opens nothing here. An editor that
 * publishes no key opens no document — an opening is answered 503 with
 * {@code {"reason":"unsigned"}}, before a lease is taken — unless
 * {@code wopi.yml} says a signature is not required.
 */
@Component(service = Servlet.class, property = {
		HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_PATTERN + "=" + CmsConfiguration.WOPI_CGI_PATH + "/*",
		HttpWhiteboardConstants.HTTP_WHITEBOARD_CONTEXT_SELECT + "=("
				+ HttpWhiteboardConstants.HTTP_WHITEBOARD_CONTEXT_NAME + "=org.osgi.service.http)" })
public class WopiServlet extends CmsServlet {
	private static final long serialVersionUID = 1L;

	/**
	 * The edit lease: the lock's timeout. The editor refreshes its lock every
	 * 15 minutes by default, so a live session keeps it; a dead one gives the
	 * file back within this time.
	 */
	private static final long LEASE_TIMEOUT_SECONDS = 30 * 60;
	private static final String DEFAULT_SERVICE = "office";
	private static final int MAX_OPEN_BODY = 16 * 1024;
	/**
	 * A call that does not verify makes the server read the editor's discovery
	 * again, for a new key, no more often than this.
	 */
	private static final Duration DISCOVERY_MIN_AGE = Duration.ofSeconds(10);

	@Override
	protected void service(HttpServletRequest request, HttpServletResponse response)
			throws ServletException, IOException {
		response.setHeader("Cache-Control", "no-store");
		response.setHeader("X-Content-Type-Options", "nosniff");

		// /<workspace>/open | /<workspace>/files/<id>[/contents]
		String pathInfo = Webs.getEffectivePathInfo(request);
		String[] parts = (pathInfo == null) ? new String[0] : pathInfo.replaceFirst("^/", "").split("/", -1);
		if (parts.length < 2 || parts[0].isEmpty()) {
			sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
			return;
		}
		String workspace = parts[0];
		try {
			if (parts.length == 2 && "open".equals(parts[1])) {
				open(request, response, workspace);
				return;
			}
			if ((parts.length == 3 || (parts.length == 4 && "contents".equals(parts[3]))) && "files".equals(parts[1])
					&& !parts[2].isEmpty()) {
				file(request, response, workspace, URLDecoder.decode(parts[2], StandardCharsets.UTF_8), parts.length == 4);
				return;
			}
			sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
		} catch (NoSuchWorkspaceException ex) {
			sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
		} catch (RepositoryException ex) {
			CmsService.getLogger(getClass()).error("WOPI request failed: " + request.getMethod() + " " + pathInfo, ex);
			sendText(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "The request failed.");
		}
	}

	// ---- opening (the browser) ----

	private void open(HttpServletRequest request, HttpServletResponse response, String workspace)
			throws IOException, RepositoryException {
		if (!"POST".equals(request.getMethod())) {
			sendText(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "POST only.");
			return;
		}
		Credentials credentials = Webs.getCredentials(request);
		if (!(credentials instanceof Saml2Credentials)) {
			sendText(response, HttpServletResponse.SC_UNAUTHORIZED, "Sign in to open a document.");
			return;
		}
		// The browser login is honoured from the CMS's own pages only, and the
		// body must be JSON: together these keep another site from opening
		// (and so locking) a user's files through the user's browser.
		// A default port is left out on both sides: a proxy may forward the Host as host:443.
		String ownOrigin = Webs.getOwnOrigin(request);
		if (!Webs.isOwnOrigin(request)) {
			sendText(response, HttpServletResponse.SC_FORBIDDEN, "Cross-origin requests are refused.");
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
		String path = string(body.get("path"));
		String serviceName = string(body.get("service"));
		if (serviceName == null) {
			serviceName = DEFAULT_SERVICE;
		}
		boolean wantEdit = !body.has("edit") || body.get("edit").getAsBoolean();
		if (path == null || !path.startsWith("/")) {
			sendText(response, HttpServletResponse.SC_BAD_REQUEST, "path is required.");
			return;
		}
		LocalServices.Service service = LocalServices.get().getService(serviceName);
		if (service == null) {
			sendText(response, HttpServletResponse.SC_NOT_FOUND, "No such service: " + serviceName);
			return;
		}
		WopiConfiguration config = WopiConfiguration.get();
		if (config.getError() != null) {
			// What is wrong with the file is in the log.
			sendText(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
					"Documents cannot be opened until the server's configuration (" + WopiConfiguration.FILE_NAME + ") is fixed.");
			return;
		}

		Saml2Credentials user = (Saml2Credentials) credentials;
		Session session = CmsService.getRepository().login(user, workspace);
		try {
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
			String name = node.getName();
			int dot = name.lastIndexOf('.');
			String ext = (dot == -1) ? "" : name.substring(dot + 1);

			WopiDiscovery discovery;
			try {
				discovery = WopiDiscovery.get(service);
			} catch (IOException ex) {
				CmsService.getLogger(getClass()).warn(ex.getMessage());
				sendText(response, HttpServletResponse.SC_BAD_GATEWAY, "The editor is not available.");
				return;
			}

			// An editor that does not sign its calls would have every one of
			// them refused: the document is not opened, and no lease is taken.
			if (discovery.getProof() == null && config.isProofRequired()) {
				CmsService.getLogger(getClass()).warn(
						"WOPI session refused: user={} workspace={} path={}: the editor '{}' publishes no proof key," +
								" and " + WopiConfiguration.FILE_NAME + " requires one (proof.required)",
						session.getUserID(), workspace, node.getPath(), service.getName());
				JsonObject unsigned = new JsonObject();
				unsigned.addProperty("reason", "unsigned");
				sendJson(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, unsigned);
				return;
			}

			// Before anything is taken: an editor this node runs opens no more
			// documents at a time than fit its share of the node's memory.
			LocalServiceSupervisor.Admission admission = LocalServiceSupervisor.admit(service.getName());
			if (admission != null && !admission.isAdmitted()) {
				CmsService.getLogger(getClass()).info(
						"WOPI session refused: user={} workspace={} path={}: the editor has no room ({} documents open, counting as {}"
								+ " with those being opened and the memory they take; {} at a time)",
						session.getUserID(), workspace, node.getPath(), admission.getWorkers(), admission.getCounted(),
						admission.getLimit());
				JsonObject busy = new JsonObject();
				busy.addProperty("reason", "busy");
				sendJson(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, busy);
				return;
			}

			boolean canWrite = session.hasPermission(node.getPath() + "/jcr:content", Session.ACTION_SET_PROPERTY);
			boolean versionable = isVersionable(node);
			boolean checkedOut = !versionable || node.isCheckedOut();
			String reason = null;
			String lockToken = null;
			String lockedBy = null;
			LockManager lockManager = session.getWorkspace().getLockManager();
			if (wantEdit && !canWrite) {
				reason = "readonly";
			} else if (wantEdit && !checkedOut) {
				// A file that is checked in cannot be written: no lease is taken for it.
				reason = "checkedIn";
			} else if (wantEdit) {
				Lock lock = currentLock(lockManager, node);
				if (lock == null) {
					try {
						lockToken = takeLease(session, node);
					} catch (LockException ex) {
						lock = currentLock(lockManager, node);
					}
				}
				if (lockToken == null) {
					reason = "locked";
					lockedBy = (lock == null) ? null : lock.getLockOwner();
				}
			}
			boolean edit = (lockToken != null);

			String url = discovery.getUrl(ext, edit);
			if (url == null) {
				if (lockToken != null) {
					lockManager.unlock(node.getPath());
				}
				sendText(response, HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE, "The editor does not open ." + ext + " files.");
				return;
			}

			long expires = System.currentTimeMillis() + config.getTokenTtlSeconds() * 1000L;
			String fileId = node.getIdentifier();
			WopiAccessToken token = new WopiAccessToken(user, workspace, fileId, edit, lockToken, ownOrigin,
					service.getName(), expires);
			String wopiSrc = callbackUrl(service, request) + CmsConfiguration.WOPI_CGI_PATH + "/" + encode(workspace) + "/files/" + encode(fileId);
			// The discovery's urlsrc may carry <name=VALUE&> placeholders; none is filled in.
			String page = url.replaceAll("<[^>]*>", "");
			page += (page.endsWith("?") || page.endsWith("&")) ? "" : (page.contains("?") ? "&" : "?");
			page += "WOPISrc=" + encode(wopiSrc);

			JsonObject out = new JsonObject();
			out.addProperty("url", page);
			out.addProperty("accessToken", token.seal(CmsService.getEncryptor()));
			out.addProperty("accessTokenTtl", expires);
			out.addProperty("mode", edit ? "edit" : "view");
			out.addProperty("reason", reason);
			if (lockedBy != null) {
				JsonObject by = new JsonObject();
				by.addProperty("id", lockedBy);
				by.addProperty("name", new PrincipalDisplayNameResolver(session).getUserDisplayName(lockedBy));
				by.addProperty("self", lockedBy.equals(session.getUserID()));
				out.add("lockedBy", by);
			} else {
				out.add("lockedBy", JsonNull.INSTANCE);
			}
			out.addProperty("fileName", name);
			out.addProperty("extension", ext.toLowerCase(Locale.ROOT));
			// For what the page asks about the file's version, before and after.
			out.addProperty("versionable", versionable);
			out.addProperty("checkedOut", versionable && checkedOut);
			CmsService.getLogger(getClass()).info("WOPI session opened: user={} workspace={} path={} mode={}",
					session.getUserID(), workspace, node.getPath(), edit ? "edit" : "view");
			sendJson(response, HttpServletResponse.SC_OK, out);
		} finally {
			session.logout();
		}
	}

	/** Takes the edit lease: an open-scoped lock on the file, owned by the user. Returns its token. */
	private static String takeLease(Session session, Node node) throws RepositoryException {
		if (!node.isNodeType("mix:lockable")) {
			node.addMixin("mix:lockable");
			session.save();
		}
		Lock lock = session.getWorkspace().getLockManager().lock(node.getPath(), JcrAction.isDeepLock(node, true),
				false, LEASE_TIMEOUT_SECONDS, session.getUserID());
		return lock.getLockToken();
	}

	/** Whether the file is under version control. */
	private static boolean isVersionable(Node node) throws RepositoryException {
		return node.isNodeType("mix:versionable");
	}

	/** Whether the file can be written as far as version control goes: not under it, or checked out. */
	private static boolean isCheckedOut(Node node) throws RepositoryException {
		return !isVersionable(node) || node.isCheckedOut();
	}

	/** The lock that holds the file (its own, or a deep lock above it), or null. */
	private static Lock currentLock(LockManager lockManager, Node node) throws RepositoryException {
		if (!lockManager.isLocked(node.getPath())) {
			return null;
		}
		try {
			Lock lock = lockManager.getLock(node.getPath());
			return (lock != null && lock.isLive()) ? lock : null;
		} catch (LockException ex) {
			return null;
		}
	}

	// ---- the editor's calls ----

	private void file(HttpServletRequest request, HttpServletResponse response, String workspace, String fileId,
			boolean contents) throws IOException, RepositoryException {
		String accessToken = request.getParameter("access_token");
		WopiAccessToken token = WopiAccessToken.open(CmsService.getEncryptor(), accessToken, workspace, fileId,
				System.currentTimeMillis());
		if (token == null) {
			sendText(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid access token.");
			return;
		}
		if (!isFromEditor(request, response, token, accessToken)) {
			return;
		}
		Session session;
		try {
			session = CmsService.getRepository().login(token.credentials, workspace);
		} catch (javax.jcr.LoginException ex) {
			sendText(response, HttpServletResponse.SC_UNAUTHORIZED, "The user can no longer sign in.");
			return;
		}
		try {
			Node node;
			try {
				node = session.getNodeByIdentifier(fileId);
			} catch (ItemNotFoundException ex) {
				sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
				return;
			} catch (AccessDeniedException ex) {
				sendText(response, HttpServletResponse.SC_UNAUTHORIZED, "Access denied.");
				return;
			}
			if (!JCRs.isFile(node)) {
				sendText(response, HttpServletResponse.SC_NOT_FOUND, "Not found.");
				return;
			}

			String method = request.getMethod();
			if (contents) {
				if ("GET".equals(method)) {
					getFile(response, node);
				} else if ("POST".equals(method)) {
					putFile(request, response, session, node, token);
				} else {
					sendText(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "Not allowed.");
				}
				return;
			}
			if ("GET".equals(method)) {
				checkFileInfo(response, session, node, token);
				return;
			}
			if ("POST".equals(method)) {
				String override = String.valueOf(request.getHeader("X-WOPI-Override")).toUpperCase(Locale.ROOT);
				switch (override) {
					case "LOCK":
					case "REFRESH_LOCK":
					case "UNLOCK_AND_RELOCK":
						keepLease(response, session, node, token);
						return;
					case "UNLOCK":
						releaseLease(response, session, node, token);
						return;
					default:
						sendText(response, HttpServletResponse.SC_NOT_IMPLEMENTED, "Not supported: " + override);
						return;
				}
			}
			sendText(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "Not allowed.");
		} finally {
			session.logout();
		}
	}

	/**
	 * Whether a call that carries a valid token was made by the editor the
	 * token was issued for: signed with the key the editor's discovery
	 * publishes, for the URL it was given, within the last minutes
	 * ({@link WopiProof}). When it was not, the call is answered here and false
	 * is returned. An editor that publishes no key does not sign its calls:
	 * they are refused, unless {@code wopi.yml} says a signature is not
	 * required ({@link WopiConfiguration#isProofRequired}), in which case they
	 * are accepted on the token alone.
	 */
	private boolean isFromEditor(HttpServletRequest request, HttpServletResponse response, WopiAccessToken token,
			String accessToken) throws IOException {
		LocalServices.Service service = LocalServices.get().getService(token.service);
		if (service == null) {
			sendText(response, HttpServletResponse.SC_FORBIDDEN, "The editor is no longer declared.");
			return false;
		}
		WopiDiscovery discovery;
		try {
			discovery = WopiDiscovery.get(service);
		} catch (IOException ex) {
			CmsService.getLogger(getClass()).warn(ex.getMessage());
			sendText(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "The editor's keys could not be read.");
			return false;
		}
		boolean required = WopiConfiguration.get().isProofRequired();
		if (discovery.getProof() == null) {
			if (!required) {
				return true;
			}
			CmsService.getLogger(getClass()).warn(
					"WOPI call refused: the editor '{}' publishes no proof key, and " + WopiConfiguration.FILE_NAME +
							" requires one (proof.required): user={} workspace={} file={} {} from {}",
					service.getName(), token.credentials.getName(), token.workspace, token.fileId, request.getMethod(),
					request.getRemoteAddr());
			sendText(response, HttpServletResponse.SC_FORBIDDEN, "The editor does not sign its calls.");
			return false;
		}

		// The URL as the editor wrote it: what it was given, and the path and
		// query it sent.
		String query = request.getQueryString();
		String url = callbackUrl(service, request) + request.getRequestURI() + ((query == null) ? "" : "?" + query);
		String timestamp = request.getHeader("X-WOPI-TimeStamp");
		String proof = request.getHeader("X-WOPI-Proof");
		String proofOld = request.getHeader("X-WOPI-ProofOld");
		if (discovery.getProof().verify(accessToken, url, timestamp, proof, proofOld, System.currentTimeMillis())) {
			return true;
		}
		if (proof != null) {
			// Signed, but not with a key the discovery named when it was read:
			// the editor may have been given a new one since.
			try {
				WopiDiscovery fresh = WopiDiscovery.reload(service, DISCOVERY_MIN_AGE);
				if (fresh != null && ((fresh.getProof() == null) ? !required :
						fresh.getProof().verify(accessToken, url, timestamp, proof, proofOld, System.currentTimeMillis()))) {
					return true;
				}
			} catch (IOException ex) {
				CmsService.getLogger(getClass()).warn(ex.getMessage());
			}
		}
		CmsService.getLogger(getClass()).warn(
				"WOPI call refused: not signed by the editor: user={} workspace={} file={} {} from {} ({})",
				token.credentials.getName(), token.workspace, token.fileId, request.getMethod(), request.getRemoteAddr(),
				(proof == null) ? "no signature" : "the signature does not verify");
		sendText(response, HttpServletResponse.SC_FORBIDDEN, "The call is not signed by the editor.");
		return false;
	}

	/** The CMS as a service reaches it: what the WOPISrc it is given starts with. */
	private static String callbackUrl(LocalServices.Service service, HttpServletRequest request) {
		return (service.getCallbackUrl() != null) ? service.getCallbackUrl() : "http://127.0.0.1:" + request.getLocalPort();
	}

	/** Whether the token's edit lease is still the file's lock. */
	private static boolean holdsLease(Session session, Node node, WopiAccessToken token) throws RepositoryException {
		if (!token.edit || token.lockToken == null) {
			return false;
		}
		Lock lock = currentLock(session.getWorkspace().getLockManager(), node);
		return lock != null && token.lockToken.equals(lock.getLockToken());
	}

	private void checkFileInfo(HttpServletResponse response, Session session, Node node, WopiAccessToken token)
			throws IOException, RepositoryException {
		boolean canWrite = holdsLease(session, node, token) && isCheckedOut(node)
				&& session.hasPermission(node.getPath() + "/jcr:content", Session.ACTION_SET_PROPERTY);
		Instant modified = lastModified(node);
		String userId = session.getUserID();

		JsonObject info = new JsonObject();
		info.addProperty("BaseFileName", node.getName());
		info.addProperty("Size", JCRs.getContentLength(node));
		info.addProperty("Version", String.valueOf(modified.toEpochMilli()));
		info.addProperty("LastModifiedTime", modified.toString());
		info.addProperty("OwnerId", node.hasProperty("jcr:createdBy") ? node.getProperty("jcr:createdBy").getString() : userId);
		info.addProperty("UserId", userId);
		info.addProperty("UserFriendlyName", displayName(session, userId));
		info.addProperty("UserCanWrite", canWrite);
		info.addProperty("ReadOnly", !canWrite);
		info.addProperty("SupportsLocks", true);
		info.addProperty("SupportsGetLock", false);
		info.addProperty("SupportsUpdate", true);
		info.addProperty("SupportsRename", false);
		info.addProperty("UserCanRename", false);
		// Save As would create a file beside this one; not offered.
		info.addProperty("UserCanNotWriteRelative", true);
		info.addProperty("PostMessageOrigin", token.origin);
		info.addProperty("IsAdminUser", false);
		info.addProperty("EnableOwnerTermination", false);
		sendJson(response, HttpServletResponse.SC_OK, info);
	}

	private void getFile(HttpServletResponse response, Node node) throws IOException, RepositoryException {
		response.setStatus(HttpServletResponse.SC_OK);
		response.setContentType("application/octet-stream");
		response.setContentLengthLong(JCRs.getContentLength(node));
		response.setHeader("X-WOPI-ItemVersion", String.valueOf(lastModified(node).toEpochMilli()));
		try (InputStream in = JCRs.getContentAsStream(node)) {
			OutputStream out = response.getOutputStream();
			in.transferTo(out);
		}
	}

	private void putFile(HttpServletRequest request, HttpServletResponse response, Session session, Node node,
			WopiAccessToken token) throws IOException, RepositoryException {
		if (!token.edit) {
			sendText(response, HttpServletResponse.SC_UNAUTHORIZED, "The document was opened read-only.");
			return;
		}
		if (!holdsLease(session, node, token)) {
			lockConflict(response, "The edit lease has ended.");
			return;
		}
		// Checked in since it was opened (the lease's owner may do that from
		// another window): what is checked in is a version, and is not written.
		if (!isCheckedOut(node)) {
			lockConflict(response, "The file is checked in.");
			return;
		}
		// The editor names the version it loaded; a file changed since then
		// would be overwritten by an older copy. (The lease keeps others out,
		// so this is the guard for a lease that lapsed and came back.)
		String timestamp = request.getHeader("X-COOL-WOPI-Timestamp");
		if (timestamp == null) {
			timestamp = request.getHeader("X-LOOL-WOPI-Timestamp");
		}
		Instant modified = lastModified(node);
		if (timestamp != null && !timestamp.isEmpty()) {
			boolean same;
			try {
				same = Instant.parse(timestamp).toEpochMilli() == modified.toEpochMilli();
			} catch (DateTimeParseException ex) {
				same = false;
			}
			if (!same) {
				JsonObject conflict = new JsonObject();
				conflict.addProperty("COOLStatusCode", 1010);
				sendJson(response, HttpServletResponse.SC_CONFLICT, conflict);
				return;
			}
		}
		session.getWorkspace().getLockManager().addLockToken(token.lockToken);
		try (InputStream in = request.getInputStream()) {
			JCRs.write(node, in);
		}
		session.save();

		JsonObject out = new JsonObject();
		out.addProperty("LastModifiedTime", lastModified(node).toString());
		CmsService.getLogger(getClass()).info("WOPI save: user={} path={} autosave={} exit={}", session.getUserID(),
				node.getPath(), request.getHeader("X-COOL-WOPI-IsAutosave"), request.getHeader("X-COOL-WOPI-IsExitSave"));
		sendJson(response, HttpServletResponse.SC_OK, out);
	}

	/** LOCK / REFRESH_LOCK: the editor holds the document; the lease is renewed. */
	private void keepLease(HttpServletResponse response, Session session, Node node, WopiAccessToken token)
			throws IOException, RepositoryException {
		if (!holdsLease(session, node, token)) {
			lockConflict(response, token.edit ? "The edit lease has ended." : "The document was opened read-only.");
			return;
		}
		currentLock(session.getWorkspace().getLockManager(), node).refresh();
		response.setStatus(HttpServletResponse.SC_OK);
	}

	/** UNLOCK: the editor closed the document; the lease ends and the file is free. */
	private void releaseLease(HttpServletResponse response, Session session, Node node, WopiAccessToken token)
			throws IOException, RepositoryException {
		LockManager lockManager = session.getWorkspace().getLockManager();
		if (holdsLease(session, node, token)) {
			lockManager.addLockToken(token.lockToken);
			lockManager.unlock(node.getPath());
			CmsService.getLogger(getClass()).info("WOPI session closed: user={} path={}", session.getUserID(), node.getPath());
			response.setStatus(HttpServletResponse.SC_OK);
			return;
		}
		if (currentLock(lockManager, node) == null) {
			// Already free (the lease timed out): nothing to release.
			response.setStatus(HttpServletResponse.SC_OK);
			return;
		}
		lockConflict(response, "The file is locked by another session.");
	}

	private static void lockConflict(HttpServletResponse response, String reason) throws IOException {
		response.setHeader("X-WOPI-Lock", "");
		response.setHeader("X-WOPI-LockFailureReason", reason);
		sendText(response, HttpServletResponse.SC_CONFLICT, reason);
	}

	// ---- helpers ----

	private static Instant lastModified(Node node) throws RepositoryException {
		try {
			return JCRs.getLastModified(node).toInstant();
		} catch (IOException ex) {
			throw new RepositoryException(ex);
		}
	}

	private static String displayName(Session session, String userId) {
		try {
			String name = new PrincipalDisplayNameResolver(session).getUserDisplayName(userId);
			return (name == null || name.isEmpty()) ? userId : name;
		} catch (Throwable ex) {
			return userId;
		}
	}

	private static String string(JsonElement e) {
		return (e == null || e.isJsonNull()) ? null : e.getAsString();
	}

	private static String encode(String s) {
		return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
	}

	private static void sendJson(HttpServletResponse response, int status, JsonObject json) throws IOException {
		byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
		response.setStatus(status);
		response.setContentType("application/json; charset=UTF-8");
		response.setContentLength(bytes.length);
		response.getOutputStream().write(bytes);
	}

	private static void sendText(HttpServletResponse response, int status, String message) throws IOException {
		if (response.isCommitted()) {
			return;
		}
		response.setStatus(status);
		response.setContentType("text/plain; charset=UTF-8");
		response.getWriter().print(message);
	}

}
