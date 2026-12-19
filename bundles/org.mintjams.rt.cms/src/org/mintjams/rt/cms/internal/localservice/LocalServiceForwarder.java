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

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.mintjams.jcr.cluster.ClusterTransport;
import org.mintjams.jcr.cluster.ClusterTransport.Data;
import org.mintjams.rt.cms.internal.CmsService;

/**
 * Passes a request of a local service's session to the node of the cluster
 * that holds the session, and that node's answer back to the browser.
 *
 * <p>The request and the answer travel over the cluster's data connections
 * ({@link ClusterTransport#send}), not over its control connections, which a
 * body would hold up: the bodies go as bytes in pieces of up to
 * {@value #PIECE_BYTES} bytes, one message each, pulled by the node the
 * browser reached. That suits a session's occasional plain requests — an
 * export, a download, an inserted image — and not a stream; a WebSocket is
 * never passed on, it is what makes a node the holder.
 *
 * <pre>
 * begin {id, session, method, uri, query, headers, body, length} -> {ok} | {gone} | {failed, status, message}
 * write {id, seq, last} + bytes                                   -> {}
 * read  {id, seq}  -> {pending} | {failed, status, message} | {status, headers, length, last} + bytes
 * end   {id}                                                      -> {}
 * </pre>
 *
 * <p>The node the browser reached names the request ({@code id}) and numbers
 * the pieces ({@code seq}). The data connections send a message once more on
 * a new connection when the first one fails, and the holder may already have
 * taken it: a {@code begin} of a request it knows, a piece it has taken and a
 * piece it has given are then answered as the first time, so nothing is
 * passed twice or lost. {@code end} lets the holder forget the request.
 *
 * <p>The holder checks the request as it checks its own — the service must
 * be declared, the path not denied — and relays it only for a session it
 * holds; the user was checked by the node that received the request, and the
 * session's key is that user's. A few requests are served at a time; another
 * is answered 503.
 */
public final class LocalServiceForwarder {

	/** The data messages of this type carry the requests passed to a session's holder. */
	static final String DATA_TYPE = "local-service";

	/** A piece of a body, as one data message. */
	static final int PIECE_BYTES = 256 * 1024;
	/** How long one message waits for the other node. */
	private static final long MESSAGE_TIMEOUT_MILLIS = 30000L;
	/**
	 * How long one read waits for the service's answer before saying it is
	 * still pending. It holds one of the data connections to the holder
	 * meanwhile, which uploads use too, so it is short.
	 */
	private static final long PENDING_MILLIS = 5000L;
	/** How many times in a row a read may be pending: five minutes. */
	private static final int MAX_PENDING = 60;
	/** How many times a message is sent again when every data connection to the holder is in use. */
	private static final int BUSY_RETRIES = 2;
	/** How long a piece of the request's body waits to be taken, or to arrive. */
	private static final long BODY_MILLIS = 20000L;
	/** A request the other node has not touched for this long is given up. */
	private static final long IDLE_MILLIS = 60000L;
	private static final long SWEEP_SECONDS = 10L;
	private static final int SWEEPS_PER_REFRESH = 3;
	/** The requests served for other nodes at a time. */
	private static final int MAX_EXCHANGES = 8;

	private static final Map<String, Exchange> EXCHANGES = new ConcurrentHashMap<>();
	private static final Object BEGIN_LOCK = new Object();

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
		String id = UUID.randomUUID().toString();

		Map<String, Object> begin = header("begin", id);
		begin.put("session", sessionKey);
		begin.put("method", method);
		begin.put("uri", request.getRequestURI());
		begin.put("query", request.getQueryString());
		begin.put("headers", LocalServiceProxyServlet.requestHeaders(request));
		begin.put("body", hasBody);
		begin.put("length", request.getContentLengthLong());

		Map<String, Object> begun;
		try {
			begun = call(transport, holder, begin, null).getHeader();
		} catch (ClusterTransport.DataBusyException ex) {
			LocalServiceProxyServlet.send(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
					"The node that holds this session is busy.");
			return true;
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
		if (!Boolean.TRUE.equals(begun.get("ok"))) {
			LocalServiceProxyServlet.send(response, intOf(begun.get("status"), HttpServletResponse.SC_BAD_GATEWAY),
					string(begun.get("message")));
			return true;
		}

		try {
			if (hasBody) {
				InputStream in = request.getInputStream();
				byte[] piece = new byte[PIECE_BYTES];
				boolean last = false;
				for (int seq = 0; !last; seq++) {
					int n = 0;
					while (n < piece.length) {
						int read = in.read(piece, n, piece.length - n);
						if (read == -1) {
							last = true;
							break;
						}
						n += read;
					}
					Map<String, Object> write = header("write", id);
					write.put("seq", seq);
					write.put("last", last);
					call(transport, holder, write, Arrays.copyOf(piece, n));
				}
			}

			boolean head = false;
			int pending = 0;
			OutputStream out = null;
			for (int seq = 0;;) {
				Map<String, Object> read = header("read", id);
				read.put("seq", seq);
				Data piece = call(transport, holder, read, null);
				Map<String, Object> h = piece.getHeader();
				if (Boolean.TRUE.equals(h.get("pending"))) {
					if (++pending >= MAX_PENDING) {
						LocalServiceProxyServlet.send(response, HttpServletResponse.SC_GATEWAY_TIMEOUT,
								"The service did not answer.");
						return true;
					}
					continue;
				}
				pending = 0;
				seq++;
				if (Boolean.TRUE.equals(h.get("failed"))) {
					LocalServiceProxyServlet.send(response, intOf(h.get("status"), HttpServletResponse.SC_BAD_GATEWAY),
							string(h.get("message")));
					return true;
				}
				if (!head) {
					head = true;
					response.setStatus(intOf(h.get("status"), HttpServletResponse.SC_BAD_GATEWAY));
					if (h.get("headers") instanceof List) {
						for (Object header : (List<?>) h.get("headers")) {
							if (header instanceof List && ((List<?>) header).size() == 2) {
								response.addHeader(String.valueOf(((List<?>) header).get(0)),
										String.valueOf(((List<?>) header).get(1)));
							}
						}
					}
					long length = longOf(h.get("length"), -1L);
					if (length >= 0) {
						response.setContentLengthLong(length);
					}
				}
				byte[] data = piece.getBody();
				if (data.length > 0 && !"HEAD".equals(method)) {
					if (out == null) {
						out = response.getOutputStream();
					}
					out.write(data);
					out.flush();
				}
				if (Boolean.TRUE.equals(h.get("last"))) {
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
			try {
				transport.send(holder, DATA_TYPE, new Data(header("end", id), null), MESSAGE_TIMEOUT_MILLIS);
			} catch (IOException ignore) {
				// The holder gives the request up by itself.
			}
		}
	}

	/**
	 * Sends one message to the holder. A message refused because every data
	 * connection to the holder was in use was not sent, and is sent again.
	 */
	private static Data call(ClusterTransport transport, String holder, Map<String, Object> header, byte[] body)
			throws IOException {
		for (int attempt = 0;; attempt++) {
			try {
				return transport.send(holder, DATA_TYPE, new Data(header, body), MESSAGE_TIMEOUT_MILLIS);
			} catch (ClusterTransport.DataBusyException ex) {
				if (attempt >= BUSY_RETRIES) {
					throw ex;
				}
			}
		}
	}

	private static Map<String, Object> header(String op, String id) {
		Map<String, Object> header = new LinkedHashMap<>();
		header.put("op", op);
		header.put("id", id);
		return header;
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
		AutoCloseable handler = transport.setDataHandler(DATA_TYPE, LocalServiceForwarder::answer);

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
			try {
				handler.close();
			} catch (Throwable ignore) {}
			for (Exchange exchange : EXCHANGES.values()) {
				exchange.close();
			}
		};
	}

	/** Answers a message of a request another node passed on; runs on the data connection's thread. */
	private static Data answer(String from, Data message) throws IOException {
		Map<String, Object> h = message.getHeader();
		String op = string(h.get("op"));
		String id = string(h.get("id"));
		if (id == null) {
			throw new IOException("The message names no request.");
		}
		if ("begin".equals(op)) {
			return new Data(begin(from, id, h), null);
		}
		Exchange exchange = EXCHANGES.get(id);
		if ("end".equals(op)) {
			if (exchange != null && exchange.fFrom.equals(from)) {
				exchange.close();
			}
			return new Data(Map.of(), null);
		}
		if (exchange == null || !exchange.fFrom.equals(from)) {
			throw new IOException("The request is not known here (any more).");
		}
		exchange.fTouched = System.currentTimeMillis();
		if ("write".equals(op)) {
			exchange.write(intOf(h.get("seq"), -1), Boolean.TRUE.equals(h.get("last")), message.getBody());
			return new Data(Map.of(), null);
		}
		if ("read".equals(op)) {
			return exchange.read(intOf(h.get("seq"), -1));
		}
		throw new IOException("Unknown operation: " + op);
	}

	private static Map<String, Object> begin(String from, String id, Map<String, Object> payload) {
		String sessionKey = string(payload.get("session"));
		if (sessionKey == null || !LocalServiceSessions.holds(sessionKey)) {
			return Map.of("gone", true);
		}
		LocalServiceProxyServlet.Target target = LocalServiceProxyServlet.resolve(string(payload.get("uri")),
				string(payload.get("query")));
		if (target.error != 0) {
			return failure(target.error, target.message);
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

		synchronized (BEGIN_LOCK) {
			Exchange known = EXCHANGES.get(id);
			if (known != null) {
				// Sent again: the request was begun already.
				return known.fFrom.equals(from) ? Map.of("ok", true)
						: failure(HttpServletResponse.SC_BAD_GATEWAY, "The request is not this node's.");
			}
			long serving = EXCHANGES.values().stream().filter(exchange -> !exchange.fDone).count();
			if (serving >= MAX_EXCHANGES) {
				return failure(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "The node that holds this session is busy.");
			}

			Body body = Boolean.TRUE.equals(payload.get("body")) ? new Body() : null;
			HttpRequest.Builder builder = LocalServiceProxyServlet.newRequest(target, headers);
			if (body == null) {
				builder.method(method, HttpRequest.BodyPublishers.noBody());
			} else {
				HttpRequest.BodyPublisher publisher = HttpRequest.BodyPublishers.ofInputStream(() -> body);
				long length = longOf(payload.get("length"), -1L);
				builder.method(method, (length > 0) ? HttpRequest.BodyPublishers.fromPublisher(publisher, length) : publisher);
			}

			Exchange exchange = new Exchange(id, from, target.service, method, body,
					LocalServiceProxyServlet.CLIENT.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofInputStream()));
			EXCHANGES.put(id, exchange);
		}
		return Map.of("ok", true);
	}

	private static Map<String, Object> failure(int status, String message) {
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("failed", true);
		answer.put("status", status);
		answer.put("message", message);
		return answer;
	}

	/**
	 * One request served for another node: the call to the service, and how
	 * far its body was taken and its answer given. Done once the answer has
	 * been given whole (or failed); it is kept, with its last piece, until the
	 * other node ends it, so that a piece asked for again is given again.
	 */
	private static final class Exchange {
		private final String fId;
		private final String fFrom;
		private final LocalServices.Service fService;
		private final String fMethod;
		private final Body fBody;
		private final CompletableFuture<HttpResponse<InputStream>> fResponse;
		private volatile long fTouched = System.currentTimeMillis();
		private volatile boolean fDone;
		// Guarded by this.
		private InputStream fIn;
		private boolean fHead;
		private int fWritten;
		private int fGiven;
		private Data fLastGiven;

		Exchange(String id, String from, LocalServices.Service service, String method, Body body,
				CompletableFuture<HttpResponse<InputStream>> response) {
			fId = id;
			fFrom = from;
			fService = service;
			fMethod = method;
			fBody = body;
			fResponse = response;
		}

		synchronized void write(int seq, boolean last, byte[] data) throws IOException {
			if (fBody == null) {
				throw new IOException("The request has no body.");
			}
			if (seq == fWritten - 1) {
				// Sent again after its answer was lost: taken already.
				return;
			}
			if (seq != fWritten) {
				throw new IOException("A piece of the request's body is missing.");
			}
			fBody.put(data, last);
			fWritten++;
		}

		synchronized Data read(int seq) throws IOException {
			if (seq == fGiven - 1 && fLastGiven != null) {
				// Asked for again after the answer was lost.
				return fLastGiven;
			}
			if (seq != fGiven || fDone) {
				throw new IOException("A piece of the answer is missing.");
			}
			Data piece = next();
			if (!Boolean.TRUE.equals(piece.getHeader().get("pending"))) {
				fGiven++;
				fLastGiven = piece;
			}
			return piece;
		}

		/** The next piece of the answer: its head first. */
		private Data next() throws IOException {
			Map<String, Object> header = new LinkedHashMap<>();
			if (!fHead) {
				HttpResponse<InputStream> response;
				try {
					response = fResponse.get(PENDING_MILLIS, TimeUnit.MILLISECONDS);
				} catch (TimeoutException ex) {
					return new Data(Map.of("pending", true), null);
				} catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					close();
					throw new IOException("Interrupted.");
				} catch (ExecutionException | RuntimeException ex) {
					finish();
					LocalServiceProxyServlet.Failure failure = LocalServiceProxyServlet.Failure.of(fService,
							(ex.getCause() == null) ? ex : ex.getCause());
					return new Data(failure(failure.status, failure.message), null);
				}
				fHead = true;
				fIn = response.body();
				header.put("status", response.statusCode());
				header.put("headers", LocalServiceProxyServlet.responseHeaders(response));
				header.put("length", response.headers().firstValueAsLong("Content-Length").orElse(-1L));
				if ("HEAD".equals(fMethod)) {
					header.put("last", true);
					finish();
					return new Data(header, null);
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
			header.put("last", last);
			if (last) {
				finish();
			}
			return new Data(header, (n == data.length) ? data : Arrays.copyOf(data, n));
		}

		/** Lets go of the service's request and answer; the exchange stays known. */
		void finish() {
			fDone = true;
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

		void close() {
			EXCHANGES.remove(fId, this);
			finish();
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
