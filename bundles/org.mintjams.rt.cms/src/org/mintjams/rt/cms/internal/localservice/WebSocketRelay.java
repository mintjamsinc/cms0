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
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.http.HttpServletResponse;

import org.eclipse.jetty.ee11.servlet.ServletContextRequest;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Blocker;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.websocket.core.CloseStatus;
import org.eclipse.jetty.websocket.core.CoreSession;
import org.eclipse.jetty.websocket.core.Frame;
import org.eclipse.jetty.websocket.core.FrameHandler;
import org.eclipse.jetty.websocket.core.OpCode;
import org.eclipse.jetty.websocket.core.WebSocketComponents;
import org.eclipse.jetty.websocket.core.server.Handshaker;
import org.eclipse.jetty.websocket.core.server.WebSocketNegotiator;
import org.eclipse.jetty.websocket.core.server.WebSocketServerComponents;
import org.mintjams.rt.cms.internal.CmsService;

/**
 * Relays one WebSocket connection between the browser and a local service.
 *
 * <p>The browser side is Jetty's WebSocket core (the handshake is done on the
 * Jetty request underneath Felix's javax wrappers); the service side is the
 * JDK's {@link WebSocket} client. Messages are relayed frame by frame as they
 * arrive, fragments included, with back-pressure both ways: a frame is taken
 * from one side only after the previous one was written to the other.
 *
 * <p>The service is connected first, so a service that is not running is
 * answered 502 before the browser's connection is upgraded.
 *
 * <p>This class is the only one that links against the Jetty WebSocket
 * packages, which rt.cms imports optionally: without those bundles the
 * caller catches the {@link NoClassDefFoundError} and answers 501.
 */
final class WebSocketRelay {

	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
	/** Longer than any pause in an editing session; the service closes idle documents itself. */
	private static final Duration IDLE_TIMEOUT = Duration.ofHours(1);
	private static final long MAX_FRAME_SIZE = 64L * 1024 * 1024;

	private static final HttpClient CLIENT = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(CONNECT_TIMEOUT)
			.build();

	private WebSocketRelay() {}

	/**
	 * Relays the handshake in {@code request}. Answers whether the browser's
	 * connection was upgraded; when it was, {@code ended} is run once the
	 * connection has closed, and otherwise the answer has been sent and
	 * {@code ended} is not run.
	 */
	static boolean upgrade(jakarta.servlet.http.HttpServletRequest request, HttpServletResponse response, URI target,
			Map<String, String> forwardedHeaders, Runnable ended) throws IOException {
		jakarta.servlet.http.HttpServletRequest jakartaRequest = unwrap(request, "getRequest",
				jakarta.servlet.http.HttpServletRequest.class);
		jakarta.servlet.http.HttpServletResponse jakartaResponse = unwrap(response, "getResponse",
				jakarta.servlet.http.HttpServletResponse.class);
		ServletContextRequest baseRequest = (jakartaRequest == null) ? null
				: ServletContextRequest.getServletContextRequest(jakartaRequest);
		if (baseRequest == null || jakartaResponse == null) {
			sendError(response, HttpServletResponse.SC_NOT_IMPLEMENTED, "WebSocket is not available on this server.");
			return false;
		}

		Relay relay = new Relay(target, ended);
		WebSocket.Builder builder = CLIENT.newWebSocketBuilder().connectTimeout(CONNECT_TIMEOUT);
		for (Map.Entry<String, String> e : forwardedHeaders.entrySet()) {
			builder.header(e.getKey(), e.getValue());
		}
		String origin = request.getHeader("Origin");
		if (origin != null) {
			builder.header("Origin", origin);
		}
		try {
			relay.fBack = builder.buildAsync(target, relay).get(CONNECT_TIMEOUT.toMillis() * 2, TimeUnit.MILLISECONDS);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			sendError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Interrupted.");
			return false;
		} catch (ExecutionException | TimeoutException ex) {
			sendError(response, HttpServletResponse.SC_BAD_GATEWAY, "The service could not be reached.");
			return false;
		}

		WebSocketComponents components = WebSocketServerComponents.ensureWebSocketComponents(
				baseRequest.getConnectionMetaData().getConnector().getServer(), baseRequest.getServletContextHandler());
		WebSocketNegotiator negotiator = WebSocketNegotiator.from((upgradeRequest, upgradeResponse, callback) -> {
			// No extension and no subprotocol: the frames are relayed as they are.
			upgradeResponse.setExtensions(Collections.emptyList());
			return relay;
		}, (websocket, upgradeRequest, upgradeResponse) -> (FrameHandler) websocket, configuration -> {
			configuration.setIdleTimeout(IDLE_TIMEOUT);
			configuration.setMaxFrameSize(MAX_FRAME_SIZE);
			configuration.setMaxBinaryMessageSize(-1);
			configuration.setMaxTextMessageSize(-1);
			configuration.setAutoFragment(true);
		});
		boolean upgraded = false;
		// The upgrade is done on Jetty's own request and response under the
		// servlet API objects, as Jetty's WebSocketUpgradeFilter does.
		Request coreRequest = baseRequest;
		Response coreResponse = baseRequest.getServletContextResponse();
		try (Blocker.Callback callback = Blocker.callback()) {
			upgraded = Handshaker.newInstance().upgradeRequest(negotiator, coreRequest, coreResponse, callback, components, null);
			if (upgraded) {
				callback.block();
			}
		} finally {
			if (!upgraded) {
				relay.fBack.abort();
			}
		}
		if (!upgraded && !response.isCommitted()) {
			sendError(response, HttpServletResponse.SC_BAD_REQUEST, "Not a WebSocket handshake.");
		}
		return upgraded;
	}

	/**
	 * The jakarta object under Felix's javax wrapper. Felix hands a javax
	 * servlet an {@code org.apache.felix.http.javaxwrappers} object whose public
	 * {@code getRequest()} / {@code getResponse()} returns the jakarta original;
	 * the package is not exported, so it is reached by reflection. Wrappers
	 * the CMS put around it are taken off first.
	 */
	private static <T> T unwrap(Object o, String getter, Class<T> type) {
		Object current = o;
		for (int i = 0; i < 16 && current != null; i++) {
			if (type.isInstance(current)) {
				return type.cast(current);
			}
			if (current instanceof jakarta.servlet.ServletRequestWrapper) {
				current = ((jakarta.servlet.ServletRequestWrapper) current).getRequest();
				continue;
			}
			if (current instanceof jakarta.servlet.ServletResponseWrapper) {
				current = ((jakarta.servlet.ServletResponseWrapper) current).getResponse();
				continue;
			}
			try {
				Method m = current.getClass().getMethod(getter);
				current = m.invoke(current);
			} catch (Throwable ex) {
				return null;
			}
		}
		return null;
	}

	private static void sendError(HttpServletResponse response, int status, String message) throws IOException {
		if (response.isCommitted()) {
			return;
		}
		response.setStatus(status);
		response.setHeader("Cache-Control", "no-store");
		response.setContentType("text/plain; charset=UTF-8");
		response.getWriter().print(message);
	}

	/** Both ends of one relayed connection. */
	private static final class Relay implements FrameHandler, WebSocket.Listener {
		private final URI fTarget;
		private final Runnable fEnded;
		private volatile WebSocket fBack;
		private volatile CoreSession fFront;
		private final AtomicBoolean fClosed = new AtomicBoolean();

		// browser -> service: the type of the message in progress, and the
		// decoder that carries a UTF-8 sequence split between two frames.
		private byte fFrontMessage = OpCode.UNDEFINED;
		private CharsetDecoder fDecoder;

		// service -> browser: whether a message is in progress, and a high
		// surrogate held back when a part ends in the middle of a pair.
		private boolean fBackMessage;
		private char fPendingHigh;

		Relay(URI target, Runnable ended) {
			fTarget = target;
			fEnded = ended;
		}

		// ---- browser side (Jetty) ----

		@Override
		public void onOpen(CoreSession coreSession, Callback callback) {
			fFront = coreSession;
			callback.succeeded();
			coreSession.demand();
			// The service's first message is taken only now that it has somewhere to go.
			fBack.request(1);
		}

		@Override
		public void onFrame(Frame frame, Callback callback) {
			try {
				switch (frame.getOpCode()) {
					case OpCode.TEXT:
						fFrontMessage = OpCode.TEXT;
						fDecoder = StandardCharsets.UTF_8.newDecoder()
								.onMalformedInput(CodingErrorAction.REPORT)
								.onUnmappableCharacter(CodingErrorAction.REPORT);
						sendText(frame, callback);
						return;
					case OpCode.BINARY:
						fFrontMessage = OpCode.BINARY;
						sendBinary(frame, callback);
						return;
					case OpCode.CONTINUATION:
						if (fFrontMessage == OpCode.TEXT) {
							sendText(frame, callback);
						} else {
							sendBinary(frame, callback);
						}
						return;
					case OpCode.PING:
						fFront.sendFrame(new Frame(OpCode.PONG).setPayload(copy(frame.getPayload())),
								Callback.from(() -> {
									callback.succeeded();
									fFront.demand();
								}, callback::failed), false);
						return;
					case OpCode.CLOSE: {
						CloseStatus status = new CloseStatus(frame.getPayload());
						closeBack(status.getCode(), status.getReason());
						// Jetty answers the browser's close once this succeeds.
						callback.succeeded();
						return;
					}
					default:
						callback.succeeded();
						fFront.demand();
				}
			} catch (Throwable ex) {
				callback.failed(ex);
			}
		}

		private void sendText(Frame frame, Callback callback) throws CharacterCodingException {
			CharBuffer chars = CharBuffer.allocate((int) (frame.getPayloadLength() * fDecoder.maxCharsPerByte()) + 2);
			ByteBuffer payload = frame.hasPayload() ? frame.getPayload().slice() : ByteBuffer.allocate(0);
			java.nio.charset.CoderResult r = fDecoder.decode(payload, chars, frame.isFin());
			if (r.isError()) {
				r.throwException();
			}
			if (frame.isFin()) {
				fDecoder.flush(chars);
			}
			chars.flip();
			fBack.sendText(chars, frame.isFin()).whenComplete((ws, ex) -> complete(callback, ex));
		}

		private void sendBinary(Frame frame, Callback callback) {
			fBack.sendBinary(copy(frame.getPayload()), frame.isFin()).whenComplete((ws, ex) -> complete(callback, ex));
		}

		private void complete(Callback callback, Throwable ex) {
			if (ex == null) {
				callback.succeeded();
				fFront.demand();
			} else {
				callback.failed(ex);
				abortBoth();
			}
		}

		@Override
		public void onError(Throwable cause, Callback callback) {
			CmsService.getLogger(WebSocketRelay.class).debug("WebSocket relay to " + fTarget + ": " + cause.getMessage());
			WebSocket back = fBack;
			if (back != null) {
				back.abort();
			}
			callback.succeeded();
		}

		@Override
		public void onClosed(CloseStatus closeStatus, Callback callback) {
			// The last call on the browser side, after an error as after a close.
			try {
				fEnded.run();
			} catch (Throwable ignore) {}
			closeBack(closeStatus.getCode(), closeStatus.getReason());
			callback.succeeded();
		}

		// ---- service side (JDK) ----

		@Override
		public void onOpen(WebSocket webSocket) {
			// Nothing is requested until the browser side is open.
		}

		@Override
		public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
			StringBuilder text = new StringBuilder(data.length() + 1);
			if (fPendingHigh != 0) {
				text.append(fPendingHigh);
				fPendingHigh = 0;
			}
			text.append(data);
			if (!last && text.length() > 0 && Character.isHighSurrogate(text.charAt(text.length() - 1))) {
				fPendingHigh = text.charAt(text.length() - 1);
				text.setLength(text.length() - 1);
			}
			ByteBuffer bytes = StandardCharsets.UTF_8.encode(CharBuffer.wrap(text));
			return toFront(fBackMessage ? OpCode.CONTINUATION : OpCode.TEXT, last, bytes);
		}

		@Override
		public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
			return toFront(fBackMessage ? OpCode.CONTINUATION : OpCode.BINARY, last, copy(data));
		}

		private CompletionStage<?> toFront(byte opCode, boolean last, ByteBuffer payload) {
			fBackMessage = !last;
			CompletableFuture<Void> done = new CompletableFuture<>();
			fFront.sendFrame(new Frame(opCode, last, payload), Callback.from(() -> {
				done.complete(null);
				fBack.request(1);
			}, ex -> {
				done.completeExceptionally(ex);
				abortBoth();
			}), false);
			return done;
		}

		@Override
		public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
			// The JDK client answers the ping itself.
			webSocket.request(1);
			return null;
		}

		@Override
		public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
			webSocket.request(1);
			return null;
		}

		@Override
		public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
			CoreSession front = fFront;
			if (front != null && front.isOutputOpen()) {
				front.close(transmittable(statusCode), reason, Callback.NOOP);
			}
			return null;
		}

		@Override
		public void onError(WebSocket webSocket, Throwable error) {
			CmsService.getLogger(WebSocketRelay.class).debug("WebSocket relay from " + fTarget + ": " + error.getMessage());
			CoreSession front = fFront;
			if (front != null) {
				front.close(CloseStatus.SERVER_ERROR, "The service connection failed.", Callback.NOOP);
			}
		}

		// ---- both ----

		private void closeBack(int code, String reason) {
			WebSocket back = fBack;
			if (back == null || !fClosed.compareAndSet(false, true) || back.isOutputClosed()) {
				return;
			}
			back.sendClose(transmittable(code), (reason == null) ? "" : reason)
					.orTimeout(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
					.whenComplete((ws, ex) -> {
						if (ex != null) {
							back.abort();
						}
					});
		}

		private void abortBoth() {
			WebSocket back = fBack;
			if (back != null) {
				back.abort();
			}
			CoreSession front = fFront;
			if (front != null) {
				front.abort();
			}
		}

		/** A code that may be sent in a close frame (1005, 1006 and 1015 may not). */
		private static int transmittable(int code) {
			if (code == CloseStatus.NO_CODE || code == CloseStatus.NO_CLOSE || code == CloseStatus.FAILED_TLS_HANDSHAKE
					|| code < 1000 || code > 4999) {
				return CloseStatus.NORMAL;
			}
			return code;
		}

		private static ByteBuffer copy(ByteBuffer source) {
			if (source == null) {
				return ByteBuffer.allocate(0);
			}
			ByteBuffer copy = ByteBuffer.allocate(source.remaining());
			copy.put(source.slice());
			copy.flip();
			return copy;
		}
	}

}
