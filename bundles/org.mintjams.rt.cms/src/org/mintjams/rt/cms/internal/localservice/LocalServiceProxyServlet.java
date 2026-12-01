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

package org.mintjams.rt.cms.internal.localservice;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.jcr.Credentials;
import javax.jcr.GuestCredentials;
import javax.servlet.Servlet;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.mintjams.jcr.cluster.ClusterTransport;
import org.mintjams.rt.cms.internal.CmsConfiguration;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.web.CmsServlet;
import org.mintjams.rt.cms.internal.web.Webs;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.http.whiteboard.HttpWhiteboardConstants;

/**
 * Relays {@code /bin/proxy.cgi/<name>/...} to a service on this node's
 * loopback interface (see {@link LocalServices}): plain HTTP requests, and
 * WebSocket connections through {@link WebSocketRelay}.
 *
 * <p>Only a signed-in user is relayed; a guest is answered 401. The browser
 * login (session or authentication cookie) is what a page or a frame served
 * by the CMS carries anyway. Because a browser sends that login with a
 * WebSocket handshake and with a form post from any website, a WebSocket
 * handshake and every request other than GET, HEAD and OPTIONS must come from
 * the CMS's own origin (an {@code Origin} that names another site is refused).
 *
 * <p>The CMS's cookies and an {@code Authorization} header are not passed on:
 * the service authorizes its own work (a WOPI editor, for one, with the access
 * token of the document) and never needs the user's CMS login.
 *
 * <p>In a cluster, a request of a session whose WebSocket another node holds
 * is passed to that node and answered from there (see
 * {@link LocalServiceSessions} and {@link LocalServiceForwarder}); every
 * other request is answered by this node's own instance of the service.
 */
@Component(service = Servlet.class, property = {
		HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_PATTERN + "=" + CmsConfiguration.PROXY_CGI_PATH + "/*",
		HttpWhiteboardConstants.HTTP_WHITEBOARD_CONTEXT_SELECT + "=("
				+ HttpWhiteboardConstants.HTTP_WHITEBOARD_CONTEXT_NAME + "=org.osgi.service.http)" })
public class LocalServiceProxyServlet extends CmsServlet {
	private static final long serialVersionUID = 1L;

	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

	/** Headers that belong to one connection, or that the client sets itself. */
	private static final Set<String> NOT_FORWARDED_REQUEST = Set.of("connection", "keep-alive", "proxy-connection",
			"proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade", "host", "content-length", "expect",
			"cookie", "authorization", "http2-settings", "x-forwarded-for", "x-forwarded-proto", "x-forwarded-host");
	private static final Set<String> NOT_FORWARDED_RESPONSE = Set.of("connection", "keep-alive", "proxy-connection",
			"te", "trailer", "transfer-encoding", "upgrade", "content-length", ":status");
	private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

	static final HttpClient CLIENT = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.followRedirects(HttpClient.Redirect.NEVER)
			.connectTimeout(CONNECT_TIMEOUT)
			.build();

	@Override
	protected void service(HttpServletRequest request, HttpServletResponse response)
			throws ServletException, IOException {
		Target target = resolve(request.getRequestURI(), request.getQueryString());
		if (target.error != 0) {
			send(response, target.error, target.message);
			return;
		}

		Credentials credentials = Webs.getCredentials(request);
		if (credentials == null || credentials instanceof GuestCredentials) {
			send(response, HttpServletResponse.SC_UNAUTHORIZED, "Sign in to use this service.");
			return;
		}

		boolean upgrade = "websocket".equalsIgnoreCase(request.getHeader("Upgrade"));
		String origin = request.getHeader("Origin");
		if ((upgrade || !SAFE_METHODS.contains(request.getMethod().toUpperCase(Locale.ROOT)))
				&& origin != null && !Webs.isOwnHost(request, origin)) {
			send(response, HttpServletResponse.SC_FORBIDDEN, "Cross-origin requests are not relayed.");
			return;
		}

		// In a cluster, the session the request belongs to: the node that
		// holds its WebSocket is the one that can answer.
		ClusterTransport transport = CmsService.getClusterTransport();
		String session = (transport == null) ? null
				: LocalServiceSessions.sessionOf(target.service, request.getQueryString());
		String sessionKey = (session == null) ? null
				: LocalServiceSessions.keyOf(target.service.getName(), credentials, session);

		if (upgrade) {
			Runnable ended = (sessionKey == null) ? () -> {} : LocalServiceSessions.hold(transport, sessionKey);
			boolean upgraded = false;
			try {
				upgraded = WebSocketRelay.upgrade(request, response,
						URI.create("ws://" + target.service.getAuthority() + target.rawPathAndQuery),
						forwardedHeaders(request), ended);
			} catch (NoClassDefFoundError ex) {
				// rt.cms imports the WebSocket packages optionally; without the
				// Jetty WebSocket bundles only plain HTTP is relayed.
				send(response, HttpServletResponse.SC_NOT_IMPLEMENTED, "WebSocket is not available on this server.");
			} finally {
				if (!upgraded) {
					ended.run();
				}
			}
			return;
		}

		if (sessionKey != null && !LocalServiceSessions.holds(sessionKey)) {
			String holder = LocalServiceSessions.holderOf(transport, sessionKey);
			if (holder != null && LocalServiceForwarder.forward(transport, holder, sessionKey, request, response)) {
				return;
			}
		}

		relay(request, response, target);
	}

	private void relay(HttpServletRequest request, HttpServletResponse response, Target target) throws IOException {
		String method = request.getMethod().toUpperCase(Locale.ROOT);
		HttpRequest.Builder builder = newRequest(target, requestHeaders(request));
		long length = request.getContentLengthLong();
		boolean hasBody = hasBody(request);
		if (hasBody) {
			HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.ofInputStream(() -> {
				try {
					return request.getInputStream();
				} catch (IOException ex) {
					throw new IllegalStateException(ex);
				}
			});
			if (length > 0) {
				body = HttpRequest.BodyPublishers.fromPublisher(body, length);
			}
			builder.method(method, body);
		} else {
			builder.method(method, HttpRequest.BodyPublishers.noBody());
		}

		HttpResponse<InputStream> upstream;
		try {
			upstream = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			send(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Interrupted.");
			return;
		} catch (IOException ex) {
			Failure failure = Failure.of(target.service, ex);
			send(response, failure.status, failure.message);
			return;
		}

		try (InputStream in = upstream.body()) {
			response.setStatus(upstream.statusCode());
			for (List<String> header : responseHeaders(upstream)) {
				response.addHeader(header.get(0), header.get(1));
			}
			upstream.headers().firstValueAsLong("Content-Length").ifPresent(response::setContentLengthLong);
			if ("HEAD".equals(method)) {
				return;
			}
			OutputStream out = response.getOutputStream();
			byte[] buf = new byte[16384];
			int n;
			while ((n = in.read(buf)) != -1) {
				out.write(buf, 0, n);
				if (in.available() == 0) {
					// Stream as the service produces, so a slow or long
					// response reaches the browser in pieces.
					out.flush();
				}
			}
		}
	}

	/** Whether the request carries a body to pass on. */
	static boolean hasBody(HttpServletRequest request) {
		long length = request.getContentLengthLong();
		return length > 0 || (length < 0 && request.getHeader("Transfer-Encoding") != null);
	}

	/**
	 * The headers the service is given, as name and value pairs: the
	 * browser's, without those that belong to its connection or carry its CMS
	 * login, and {@code X-Forwarded-*}.
	 */
	static List<List<String>> requestHeaders(HttpServletRequest request) {
		List<List<String>> headers = new ArrayList<>();
		for (String name : Collections.list(request.getHeaderNames())) {
			if (NOT_FORWARDED_REQUEST.contains(name.toLowerCase(Locale.ROOT))) {
				continue;
			}
			for (String value : Collections.list(request.getHeaders(name))) {
				headers.add(List.of(name, value));
			}
		}
		for (Map.Entry<String, String> e : forwardedHeaders(request).entrySet()) {
			headers.add(List.of(e.getKey(), e.getValue()));
		}
		return headers;
	}

	/** A request to the service for the target, with the headers of {@link #requestHeaders}. */
	static HttpRequest.Builder newRequest(Target target, List<List<String>> headers) {
		HttpRequest.Builder builder = HttpRequest.newBuilder(
				URI.create("http://" + target.service.getAuthority() + target.rawPathAndQuery));
		for (List<String> header : headers) {
			try {
				builder.header(header.get(0), header.get(1));
			} catch (IllegalArgumentException ex) {
				// A header the HTTP client reserves for itself; drop it.
			}
		}
		return builder;
	}

	/** The headers of the service's answer that are passed on, as name and value pairs. */
	static List<List<String>> responseHeaders(HttpResponse<?> upstream) {
		List<List<String>> headers = new ArrayList<>();
		for (Map.Entry<String, List<String>> e : upstream.headers().map().entrySet()) {
			if (NOT_FORWARDED_RESPONSE.contains(e.getKey().toLowerCase(Locale.ROOT))) {
				continue;
			}
			for (String value : e.getValue()) {
				headers.add(List.of(e.getKey(), value));
			}
		}
		return headers;
	}

	/** {@code X-Forwarded-*}: who asked and how, for a service that logs or builds URLs. */
	private static Map<String, String> forwardedHeaders(HttpServletRequest request) {
		String host = request.getHeader("Host");
		return Map.of(
				"X-Forwarded-For", String.valueOf(request.getRemoteAddr()),
				"X-Forwarded-Proto", request.isSecure() ? "https" : "http",
				"X-Forwarded-Host", (host == null) ? "" : host);
	}

	/**
	 * Splits a request URI (raw: still percent-encoded) into the service and
	 * the raw path to relay, with the query string when there is one.
	 */
	static Target resolve(String uri, String query) {
		String prefix = CmsConfiguration.PROXY_CGI_PATH + "/";
		if (uri == null || !uri.startsWith(prefix)) {
			return Target.error(HttpServletResponse.SC_NOT_FOUND, "Not found.");
		}
		String rest = uri.substring(prefix.length());
		int slash = rest.indexOf('/');
		String name = (slash == -1) ? rest : rest.substring(0, slash);
		String below = (slash == -1) ? "/" : rest.substring(slash);

		LocalServices.Service service = LocalServices.get().getService(name);
		if (service == null) {
			return Target.error(HttpServletResponse.SC_NOT_FOUND, "No such service.");
		}

		// The deny list is checked against the decoded path, with repeated
		// slashes folded, so an encoded or doubled spelling cannot slip past it.
		String decoded;
		try {
			decoded = URLDecoder.decode(below.replace("+", "%2B"), StandardCharsets.UTF_8).replaceAll("/{2,}", "/");
		} catch (IllegalArgumentException ex) {
			return Target.error(HttpServletResponse.SC_BAD_REQUEST, "Bad request.");
		}
		if (decoded.contains("/../") || decoded.endsWith("/..") || decoded.contains("/./") || decoded.endsWith("/.")) {
			return Target.error(HttpServletResponse.SC_BAD_REQUEST, "Bad request.");
		}
		if (!service.isAllowed(decoded)) {
			return Target.error(HttpServletResponse.SC_FORBIDDEN, "Not relayed.");
		}

		String rawPathAndQuery = service.getMountPath() + below + ((query == null) ? "" : "?" + query);
		return new Target(service, rawPathAndQuery);
	}

	static void send(HttpServletResponse response, int status, String message) throws IOException {
		if (response.isCommitted()) {
			return;
		}
		response.setStatus(status);
		response.setHeader("Cache-Control", "no-store");
		response.setContentType("text/plain; charset=UTF-8");
		response.getWriter().print(message);
	}

	/** What the proxy answers itself when the service gives no answer. */
	static final class Failure {
		final int status;
		final String message;

		private Failure(int status, String message) {
			this.status = status;
			this.message = message;
		}

		static Failure of(LocalServices.Service service, Throwable ex) {
			if (ex instanceof HttpConnectTimeoutException || ex instanceof ConnectException) {
				return new Failure(HttpServletResponse.SC_BAD_GATEWAY, "The service '" + service.getName() + "' is not running.");
			}
			if (ex instanceof HttpTimeoutException) {
				return new Failure(HttpServletResponse.SC_GATEWAY_TIMEOUT, "The service '" + service.getName() + "' did not answer.");
			}
			CmsService.getLogger(LocalServiceProxyServlet.class).warn("Could not relay to the service '" + service.getName()
					+ "': " + ex.getMessage());
			return new Failure(HttpServletResponse.SC_BAD_GATEWAY, "The service '" + service.getName() + "' could not be reached.");
		}
	}

	static final class Target {
		final LocalServices.Service service;
		final String rawPathAndQuery;
		final int error;
		final String message;

		Target(LocalServices.Service service, String rawPathAndQuery) {
			this.service = service;
			this.rawPathAndQuery = rawPathAndQuery;
			this.error = 0;
			this.message = null;
		}

		private Target(int error, String message) {
			this.service = null;
			this.rawPathAndQuery = null;
			this.error = error;
			this.message = message;
		}

		static Target error(int status, String message) {
			return new Target(status, message);
		}
	}

}
