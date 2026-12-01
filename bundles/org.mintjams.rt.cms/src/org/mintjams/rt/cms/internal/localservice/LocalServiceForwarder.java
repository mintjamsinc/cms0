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
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.mintjams.jcr.cluster.ClusterTransport;
import org.mintjams.rt.cms.internal.CmsService;

/**
 * Passes a request of a local service's session to the node of the cluster
 * that holds the session, and that node's answer back to the browser.
 *
 * <p>The request and the answer travel over the cluster's own connections
 * ({@link ClusterTransport}), which carry small messages: the bodies go in
 * pieces of {@value #PIECE_BYTES} bytes, one request each, pulled by the node
 * the browser reached. That is the pace of a download or an upload of a few
 * megabytes — what a session's occasional plain requests are — and not of a
 * stream; a WebSocket is never passed on, it is what makes a node the holder.
 *
 * <pre>
 * begin  {session, method, uri, query, headers, body, length}  -> {id} | {gone} | {status, message}
 * write  {id, data, last}                                      -> {}
 * read   {id}             -> {pending} | {failed, status, message} | {status, headers, length, data, last}
 * end    {id}                                                  -> {}
 * </pre>
 *
 * <p>The holder checks the request as it checks its own — the service must
 * be declared, the path not denied — and relays it only for a session it
 * holds; the user was checked by the node that received the request, and the
 * session's key is that user's. A few requests are served at a time; another
 * is answered 503.
 */
public final class LocalServiceForwarder {

	private static final String BEGIN = "local-service/begin";
	private static final String WRITE = "local-service/write";
	private static final String READ = "local-service/read";
	private static final String END = "local-service/end";

	/** A piece of a body: as base64 it stays well inside one message of the cluster's connections. */
	static final int PIECE_BYTES = 32 * 1024;
	/** How long one message waits for the other node. */
	private static final long REQUEST_TIMEOUT_MILLIS = 30000L;
	/** How long one read waits for the service's answer before saying it is still pending. */
	private static final long PENDING_MILLIS = 15000L;
	/** How many times in a row a read may be pending: five minutes. */
	private static final int MAX_PENDING = 20;
	/** How long a piece of the request's body waits to be taken, or to arrive. */
	private static final long BODY_MILLIS = 20000L;
	/** A request the other node has not touched for this long is given up. */
	private static final long IDLE_MILLIS = 60000L;
	private static final long SWEEP_SECONDS = 10L;
	private static final int SWEEPS_PER_REFRESH = 3;
	/** The requests served for other nodes at a time; each may hold one of the cluster's request threads. */
	private static final int MAX_EXCHANGES = 8;

	private static final Map<String, Exchange> EXCHANGES = new ConcurrentHashMap<>();

	private LocalServiceForwarder() {}

	// ---------------------------------------------------------------------
	// The node the browser reached
	// ---------------------------------------------------------------------

	/**
	 * Passes the request to the holder of its session and writes the holder's
	 * answer. Answers false — with nothing read and nothing written — when
	 * the holder says it does not hold the session (any more): the request is
	 * then this node's to relay.
	 */
	static boolean forward(ClusterTransport transport, String holder, String sessionKey, HttpServletRequest request,
			HttpServletResponse response) throws IOException {
		String method = request.getMethod().toUpperCase(Locale.ROOT);
		boolean hasBody = LocalServiceProxyServlet.hasBody(request);

		Map<String, Object> begin = new LinkedHashMap<>();
		begin.put("session", sessionKey);
		begin.put("method", method);
		begin.put("uri", request.getRequestURI());
		begin.put("query", request.getQueryString());
		begin.put("headers", LocalServiceProxyServlet.requestHeaders(request));
		begin.put("body", hasBody);
		begin.put("length", request.getContentLengthLong());

		Map<String, Object> begun;
		try {
			begun = transport.request(holder, BEGIN, begin, REQUEST_TIMEOUT_MILLIS);
		} catch (IOException ex) {
			CmsService.getLogger(LocalServiceForwarder.class).debug("Could not pass a request to cluster node '"
					+ holder + "': " + ex.getMessage());
			LocalServiceProxyServlet.send(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
					"The node that holds this session cannot be reached.");
			return true;
		}
		if (Boolean.TRUE.equals(begun.get("gone"))) {
			return false;
		}
		String id = string(begun.get("id"));
		if (id == null) {
			LocalServiceProxyServlet.send(response, intOf(begun.get("status"), HttpServletResponse.SC_BAD_GATEWAY),
					string(begun.get("message")));
			return true;
		}

		boolean finished = false;
		try {
			if (hasBody) {
				InputStream in = request.getInputStream();
				byte[] piece = new byte[PIECE_BYTES];
				boolean last = false;
				while (!last) {
					int n = 0;
					while (n < piece.length) {
						int read = in.read(piece, n, piece.length - n);
						if (read == -1) {
							last = true;
							break;
						}
						n += read;
					}
					Map<String, Object> write = new LinkedHashMap<>();
					write.put("id", id);
					write.put("data", encode(piece, n));
					write.put("last", last);
					transport.request(holder, WRITE, write, REQUEST_TIMEOUT_MILLIS);
				}
			}

			boolean head = false;
			int pending = 0;
			OutputStream out = null;
			for (;;) {
				Map<String, Object> piece = transport.request(holder, READ, Map.of("id", id), REQUEST_TIMEOUT_MILLIS);
				if (Boolean.TRUE.equals(piece.get("pending"))) {
					if (++pending >= MAX_PENDING) {
						LocalServiceProxyServlet.send(response, HttpServletResponse.SC_GATEWAY_TIMEOUT,
								"The service did not answer.");
						return true;
					}
					continue;
				}
				pending = 0;
				if (Boolean.TRUE.equals(piece.get("failed"))) {
					finished = true;
					LocalServiceProxyServlet.send(response, intOf(piece.get("status"), HttpServletResponse.SC_BAD_GATEWAY),
							string(piece.get("message")));
					return true;
				}
				if (!head) {
					head = true;
					response.setStatus(intOf(piece.get("status"), HttpServletResponse.SC_BAD_GATEWAY));
					if (piece.get("headers") instanceof List) {
						for (Object header : (List<?>) piece.get("headers")) {
							if (header instanceof List && ((List<?>) header).size() == 2) {
								response.addHeader(String.valueOf(((List<?>) header).get(0)),
										String.valueOf(((List<?>) header).get(1)));
							}
						}
					}
					long length = longOf(piece.get("length"), -1L);
					if (length >= 0) {
						response.setContentLengthLong(length);
					}
				}
				byte[] data = decode(piece.get("data"));
				if (data.length > 0 && !"HEAD".equals(method)) {
					if (out == null) {
						out = response.getOutputStream();
					}
					out.write(data);
					out.flush();
				}
				if (Boolean.TRUE.equals(piece.get("last"))) {
					finished = true;
					return true;
				}
			}
		} catch (IOException ex) {
			if (response.isCommitted()) {
				// Part of the answer is out: the browser must see it break off.
				throw ex;
			}
			CmsService.getLogger(LocalServiceForwarder.class).debug("A request passed to cluster node '" + holder
					+ "' failed: " + ex.getMessage());
			response.reset();
			LocalServiceProxyServlet.send(response, HttpServletResponse.SC_BAD_GATEWAY,
					"The node that holds this session did not answer.");
			return true;
		} finally {
			if (!finished) {
				try {
					transport.request(holder, END, Map.of("id", id), REQUEST_TIMEOUT_MILLIS);
				} catch (IOException ignore) {
					// The holder gives the request up by itself.
				}
			}
		}
	}

	// ---------------------------------------------------------------------
	// The node that holds the session
	// ---------------------------------------------------------------------

	/**
	 * Registers what answers the requests other nodes pass to the sessions
	 * held here, and keeps this node's sessions in the cluster's table.
	 * Closing the returned handle ends both.
	 */
	public static AutoCloseable register(ClusterTransport transport) {
		List<AutoCloseable> handlers = new ArrayList<>();
		handlers.add(transport.setRequestHandler(BEGIN, (from, payload) -> begin(payload)));
		handlers.add(transport.setRequestHandler(WRITE, (from, payload) -> exchange(payload).write(payload)));
		handlers.add(transport.setRequestHandler(READ, (from, payload) -> exchange(payload).read()));
		handlers.add(transport.setRequestHandler(END, (from, payload) -> {
			Exchange exchange = EXCHANGES.get(string(payload.get("id")));
			if (exchange != null) {
				exchange.close();
			}
			return Map.of();
		}));

		ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread thread = new Thread(r, "local-service-sessions");
			thread.setDaemon(true);
			return thread;
		});
		int[] sweeps = { 0 };
		timer.scheduleWithFixedDelay(() -> {
			try {
				long now = System.currentTimeMillis();
				for (Exchange exchange : EXCHANGES.values()) {
					if (now - exchange.fTouched > IDLE_MILLIS) {
						exchange.close();
					}
				}
				if (++sweeps[0] % SWEEPS_PER_REFRESH == 0) {
					LocalServiceSessions.refresh(transport);
				}
			} catch (Throwable ex) {
				CmsService.getLogger(LocalServiceForwarder.class).debug("Sessions of local services: " + ex.getMessage());
			}
		}, SWEEP_SECONDS, SWEEP_SECONDS, TimeUnit.SECONDS);

		return () -> {
			timer.shutdownNow();
			for (AutoCloseable handler : handlers) {
				try {
					handler.close();
				} catch (Throwable ignore) {}
			}
			for (Exchange exchange : EXCHANGES.values()) {
				exchange.close();
			}
		};
	}

	private static Map<String, Object> begin(Map<String, Object> payload) {
		String sessionKey = string(payload.get("session"));
		if (sessionKey == null || !LocalServiceSessions.holds(sessionKey)) {
			return Map.of("gone", true);
		}
		LocalServiceProxyServlet.Target target = LocalServiceProxyServlet.resolve(string(payload.get("uri")),
				string(payload.get("query")));
		if (target.error != 0) {
			return failure(target.error, target.message);
		}
		if (EXCHANGES.size() >= MAX_EXCHANGES) {
			return failure(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "The node that holds this session is busy.");
		}

		List<List<String>> headers = new ArrayList<>();
		if (payload.get("headers") instanceof List) {
			for (Object header : (List<?>) payload.get("headers")) {
				if (header instanceof List && ((List<?>) header).size() == 2) {
					headers.add(List.of(String.valueOf(((List<?>) header).get(0)), String.valueOf(((List<?>) header).get(1))));
				}
			}
		}
		String method = String.valueOf(payload.get("method")).toUpperCase(Locale.ROOT);
		Body body = Boolean.TRUE.equals(payload.get("body")) ? new Body() : null;
		HttpRequest.Builder builder = LocalServiceProxyServlet.newRequest(target, headers);
		if (body == null) {
			builder.method(method, HttpRequest.BodyPublishers.noBody());
		} else {
			HttpRequest.BodyPublisher publisher = HttpRequest.BodyPublishers.ofInputStream(() -> body);
			long length = longOf(payload.get("length"), -1L);
			builder.method(method, (length > 0) ? HttpRequest.BodyPublishers.fromPublisher(publisher, length) : publisher);
		}

		Exchange exchange = new Exchange(UUID.randomUUID().toString(), target.service, method, body,
				LocalServiceProxyServlet.CLIENT.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofInputStream()));
		EXCHANGES.put(exchange.fId, exchange);
		return Map.of("id", exchange.fId);
	}

	private static Exchange exchange(Map<String, Object> payload) throws IOException {
		Exchange exchange = EXCHANGES.get(string(payload.get("id")));
		if (exchange == null) {
			throw new IOException("The request is not known here (any more).");
		}
		exchange.fTouched = System.currentTimeMillis();
		return exchange;
	}

	private static Map<String, Object> failure(int status, String message) {
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("failed", true);
		answer.put("status", status);
		answer.put("message", message);
		return answer;
	}

	/** One request served for another node: the call to the service, and how far its answer was read. */
	private static final class Exchange {
		private final String fId;
		private final LocalServices.Service fService;
		private final String fMethod;
		private final Body fBody;
		private final CompletableFuture<HttpResponse<InputStream>> fResponse;
		private volatile long fTouched = System.currentTimeMillis();
		private InputStream fIn;
		private boolean fHead;

		Exchange(String id, LocalServices.Service service, String method, Body body,
				CompletableFuture<HttpResponse<InputStream>> response) {
			fId = id;
			fService = service;
			fMethod = method;
			fBody = body;
			fResponse = response;
		}

		Map<String, Object> write(Map<String, Object> payload) throws IOException {
			if (fBody == null) {
				throw new IOException("The request has no body.");
			}
			fBody.put(decode(payload.get("data")), Boolean.TRUE.equals(payload.get("last")));
			return Map.of();
		}

		synchronized Map<String, Object> read() throws IOException {
			Map<String, Object> piece = new LinkedHashMap<>();
			if (!fHead) {
				HttpResponse<InputStream> response;
				try {
					response = fResponse.get(PENDING_MILLIS, TimeUnit.MILLISECONDS);
				} catch (TimeoutException ex) {
					return Map.of("pending", true);
				} catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					close();
					throw new IOException("Interrupted.");
				} catch (ExecutionException | RuntimeException ex) {
					close();
					LocalServiceProxyServlet.Failure failure = LocalServiceProxyServlet.Failure.of(fService,
							(ex.getCause() == null) ? ex : ex.getCause());
					return failure(failure.status, failure.message);
				}
				fHead = true;
				fIn = response.body();
				piece.put("status", response.statusCode());
				piece.put("headers", LocalServiceProxyServlet.responseHeaders(response));
				piece.put("length", response.headers().firstValueAsLong("Content-Length").orElse(-1L));
				if ("HEAD".equals(fMethod)) {
					piece.put("data", "");
					piece.put("last", true);
					close();
					return piece;
				}
			}

			// What the service has produced so far, a piece at most: a slow
			// answer is passed on as it comes.
			byte[] data = new byte[PIECE_BYTES];
			int n = 0;
			boolean last = false;
			try {
				do {
					int read = fIn.read(data, n, data.length - n);
					if (read == -1) {
						last = true;
						break;
					}
					n += read;
				} while (n < data.length && fIn.available() > 0);
			} catch (IOException ex) {
				close();
				throw ex;
			}
			piece.put("data", encode(data, n));
			piece.put("last", last);
			if (last) {
				close();
			}
			return piece;
		}

		void close() {
			EXCHANGES.remove(fId, this);
			fResponse.cancel(true);
			if (fBody != null) {
				fBody.close();
			}
			// Not under the lock a read may be holding while it waits for the service.
			fResponse.thenAccept(response -> {
				try {
					response.body().close();
				} catch (IOException ignore) {}
			});
		}
	}

	/** The request's body, as the pieces arrive from the other node. */
	private static final class Body extends InputStream {
		private static final byte[] END = new byte[0];

		private final LinkedBlockingQueue<byte[]> fPieces = new LinkedBlockingQueue<>(4);
		private byte[] fCurrent;
		private int fOffset;
		private boolean fEnded;
		private volatile boolean fClosed;

		void put(byte[] data, boolean last) throws IOException {
			try {
				if (data.length > 0) {
					offer(data);
				}
				if (last) {
					offer(END);
				}
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new IOException("Interrupted.");
			}
		}

		private void offer(byte[] piece) throws IOException, InterruptedException {
			if (fClosed || !fPieces.offer(piece, BODY_MILLIS, TimeUnit.MILLISECONDS)) {
				throw new IOException("The service does not take the request's body.");
			}
		}

		@Override
		public int read() throws IOException {
			byte[] one = new byte[1];
			return (read(one, 0, 1) == -1) ? -1 : (one[0] & 0xff);
		}

		@Override
		public int read(byte[] b, int off, int len) throws IOException {
			if (len == 0) {
				return 0;
			}
			while (fCurrent == null || fOffset >= fCurrent.length) {
				if (fEnded) {
					return -1;
				}
				if (fClosed) {
					throw new IOException("The request was given up.");
				}
				byte[] next;
				try {
					next = fPieces.poll(BODY_MILLIS, TimeUnit.MILLISECONDS);
				} catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					throw new IOException("Interrupted.");
				}
				if (next == null) {
					throw new IOException("The request's body stopped arriving.");
				}
				if (next == END) {
					fEnded = true;
					return -1;
				}
				fCurrent = next;
				fOffset = 0;
			}
			int n = Math.min(len, fCurrent.length - fOffset);
			System.arraycopy(fCurrent, fOffset, b, off, n);
			fOffset += n;
			return n;
		}

		@Override
		public void close() {
			fClosed = true;
			fPieces.clear();
		}
	}

	// ---------------------------------------------------------------------
	// Values of a message
	// ---------------------------------------------------------------------

	private static String encode(byte[] data, int length) {
		return Base64.getEncoder().encodeToString((length == data.length) ? data : Arrays.copyOf(data, length));
	}

	private static byte[] decode(Object data) throws IOException {
		if (data == null) {
			return new byte[0];
		}
		try {
			return Base64.getDecoder().decode(String.valueOf(data));
		} catch (IllegalArgumentException ex) {
			throw new IOException("A piece of a body could not be read.");
		}
	}

	private static String string(Object value) {
		return (value == null) ? null : String.valueOf(value);
	}

	private static int intOf(Object value, int otherwise) {
		return (value instanceof Number) ? ((Number) value).intValue() : otherwise;
	}

	private static long longOf(Object value, long otherwise) {
		return (value instanceof Number) ? ((Number) value).longValue() : otherwise;
	}

}
