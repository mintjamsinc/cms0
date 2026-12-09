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

package org.mintjams.rt.jcr.internal.cluster;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.mintjams.jcr.cluster.ClusterTransport;
import org.mintjams.jcr.cluster.ClusterTransport.Data;
import org.mintjams.jcr.cluster.ClusterTransport.DataBusyException;
import org.mintjams.jcr.cluster.ClusterTransport.DataHandler;
import org.mintjams.jcr.cluster.ClusterTransport.NodeUnavailableException;
import org.mintjams.rt.jcr.internal.Activator;

/**
 * The data connections between the cluster nodes: bodies of bytes (a file's
 * content) that would not fit, or would hold up everything else, on the
 * control connections of {@link ClusterTransportImpl}.
 *
 * <p>A data connection is opened to the same port as a control connection
 * and says what it is with its first four bytes ({@link #MAGIC}, where a
 * control frame would start with its length). The node that needs something
 * opens the connection, sends one message and reads its answer on the same
 * connection; a connection carries one message at a time, so nothing waits
 * behind a large body. Up to {@link #MAX_CONNECTIONS_PER_NODE} connections
 * are kept open to each node and used again; a caller that finds them all in
 * use waits up to {@link #ACQUIRE_WAIT_MILLIS} and is then refused
 * ({@link DataBusyException}), which bounds what one node sends another.
 * Writes block on the network: nothing is queued or dropped.
 *
 * <p>Every message (header and body) is signed with a key derived from the
 * cluster key, as the control frames are; the receiver reads the whole
 * message before checking the signature and drops the connection when it
 * does not match. Headers carry the sender and the time, which must be
 * within 30 seconds of the receiver's clock; an answer echoes the request's
 * nonce. Nothing is encrypted: the port belongs on the management network.
 *
 * <p>Who is running is decided by the heartbeat ({@link Members}). A node
 * gone from it, or started again since its connections were opened, is
 * refused at once with {@link NodeUnavailableException}, and its connections
 * are closed, which fails the calls waiting on them. A connection that fails
 * is replaced by a new one once, and the message sent again on it — which the
 * other node may then handle twice, when the first connection failed after
 * it had taken the message; the handlers allow for that. When the new one
 * fails too while the control connection to the node is down as well, the
 * node is taken to be stopped. A call that waits longer than its time for an
 * answer is not sent again: the other node may still be at work on it.
 */
final class ClusterDataChannel implements Closeable {

	/** The first four bytes of a data connection ("MJD1"). Larger than any control frame's length. */
	static final int MAGIC = 0x4D4A4431;

	/** Data connections this node keeps open to one other node, at most. */
	static final int MAX_CONNECTIONS_PER_NODE = 4;
	/** How long a caller waits for one of them to be free. */
	static final long ACQUIRE_WAIT_MILLIS = 5000L;
	/** A connection unused this long is closed. */
	static final long IDLE_CLOSE_MILLIS = 60000L;
	/** An accepted connection that receives nothing this long is closed. */
	static final int INBOUND_IDLE_MILLIS = 120000;
	/** Data connections this node accepts from all the others together, at most. */
	static final int MAX_INBOUND = 64;
	static final int MAX_HEADER_BYTES = 64 * 1024;

	private static final int CONNECT_TIMEOUT_MILLIS = 3000;
	private static final long MAX_CLOCK_SKEW_MILLIS = 30000L;
	private static final int MAC_BYTES = 32;
	private static final int BUFFER_BYTES = 64 * 1024;
	private static final byte REQUEST = 1;
	private static final byte RESPONSE = 2;

	/** What the heartbeat says about the other nodes. */
	interface Members {
		/** The address ({@code host:port}) of the node when it is a live member, else {@code null}. */
		String addressOf(String nodeId);

		/** When the live member started, to tell a restart; {@code 0} when unknown. */
		long startedOf(String nodeId);

		/** Whether this node's control connection to the node is up. */
		boolean isConnected(String nodeId);
	}

	private final String fNodeId;
	private final byte[] fKey;
	private final Members fMembers;
	private final SecureRandom fRandom = new SecureRandom();
	private final ConcurrentMap<String, Pool> fPools = new ConcurrentHashMap<>();
	private final ConcurrentMap<String, DataHandler> fHandlers = new ConcurrentHashMap<>();
	private final Set<Socket> fInbound = ConcurrentHashMap.newKeySet();
	private final AtomicInteger fInboundCount = new AtomicInteger();
	private final Set<String> fWarned = ConcurrentHashMap.newKeySet();
	private volatile boolean fClosed;

	ClusterDataChannel(String nodeId, byte[] key, Members members) {
		fNodeId = nodeId;
		fKey = key;
		fMembers = members;
	}

	// ---------------------------------------------------------------------
	// Sending
	// ---------------------------------------------------------------------

	Data send(String nodeId, String type, Data message, long timeoutMillis) throws IOException {
		if (nodeId == null || nodeId.equals(fNodeId)) {
			throw new IllegalArgumentException("A data message goes to another cluster node: " + nodeId);
		}
		if (fClosed) {
			throw new IOException("The cluster connections are closed.");
		}
		IOException last = null;
		for (int attempt = 0; attempt < 2; attempt++) {
			String address = fMembers.addressOf(nodeId);
			if (address == null) {
				forget(nodeId, "is not running");
				throw new NodeUnavailableException("Cluster node '" + nodeId + "' is not running.");
			}
			Pool pool = pool(nodeId, fMembers.startedOf(nodeId));
			// The second attempt opens a new connection: the one used again
			// may have been closed by the other side while it was idle.
			Connection connection = pool.acquire(attempt > 0);
			boolean keep = false;
			try {
				connection.open(address);
				Data answer = connection.exchange(type, message, timeoutMillis);
				keep = true;
				return answer;
			} catch (HandlerFailure ex) {
				keep = true;
				throw new IOException(ex.getMessage());
			} catch (SocketTimeoutException ex) {
				throw new IOException("Cluster node '" + nodeId + "' did not answer within " + timeoutMillis + " ms.");
			} catch (ClusterFrame.SignatureException ex) {
				throw new IOException("Cluster node '" + nodeId + "' sent an answer that is not correctly signed: "
						+ ex.getMessage() + " Check that every node uses the same cluster-secret-key.yml.");
			} catch (IOException ex) {
				if (pool.isRetired()) {
					throw new NodeUnavailableException("Cluster node '" + nodeId + "' " + pool.retiredBecause() + ".");
				}
				last = ex;
			} finally {
				pool.release(connection, keep);
			}
		}
		if (!fMembers.isConnected(nodeId) || fMembers.addressOf(nodeId) == null) {
			throw new NodeUnavailableException("Cluster node '" + nodeId + "' cannot be reached (" + last.getMessage()
					+ ").");
		}
		throw new IOException("The data connection to cluster node '" + nodeId + "' failed: " + last.getMessage(), last);
	}

	AutoCloseable setHandler(String type, DataHandler handler) {
		fHandlers.put(type, handler);
		return () -> fHandlers.remove(type, handler);
	}

	/** The pool of the node's connections; a pool of an earlier start of the node is closed first. */
	private Pool pool(String nodeId, long started) {
		for (;;) {
			Pool pool = fPools.get(nodeId);
			if (pool != null && !pool.isRetired() && (started == 0L || pool.fStarted == 0L || pool.fStarted == started)) {
				return pool;
			}
			if (pool != null) {
				if (!pool.isRetired()) {
					pool.retire("was restarted");
				}
				fPools.remove(nodeId, pool);
				continue;
			}
			Pool created = new Pool(nodeId, started);
			if (fPools.putIfAbsent(nodeId, created) == null) {
				return created;
			}
		}
	}

	/**
	 * Closes the connections to a node that stopped: calls waiting on them
	 * fail at once.
	 */
	void forget(String nodeId, String reason) {
		Pool pool = fPools.remove(nodeId);
		if (pool != null) {
			pool.retire(reason);
		}
	}

	/** Closes the connections nobody has used for {@link #IDLE_CLOSE_MILLIS}. */
	void sweep(long now) {
		for (Pool pool : fPools.values()) {
			pool.sweep(now);
		}
	}

	/** The number of open data connections to the node, in use or not (for the tests). */
	int countConnections(String nodeId) {
		Pool pool = fPools.get(nodeId);
		return (pool == null) ? 0 : pool.count();
	}

	@Override
	public void close() {
		fClosed = true;
		for (String nodeId : new ArrayList<>(fPools.keySet())) {
			forget(nodeId, "is not reachable: this node is stopping");
		}
		for (Socket socket : fInbound) {
			closeQuietly(socket);
		}
	}

	/**
	 * The connections this node keeps open to one other node, for one start
	 * of it. Used most-recently-first, so that what is not needed goes idle
	 * and is closed.
	 */
	private final class Pool {
		final String fTo;
		final long fStarted;
		private final Deque<Connection> fIdle = new ArrayDeque<>();
		private final Set<Connection> fInUse = new HashSet<>();
		private String fRetired;

		Pool(String nodeId, long started) {
			fTo = nodeId;
			fStarted = started;
		}

		synchronized Connection acquire(boolean fresh) throws IOException {
			long deadline = System.currentTimeMillis() + ACQUIRE_WAIT_MILLIS;
			for (;;) {
				if (fRetired != null) {
					throw new NodeUnavailableException("Cluster node '" + fTo + "' " + fRetired + ".");
				}
				if (!fresh && !fIdle.isEmpty()) {
					Connection connection = fIdle.pollFirst();
					fInUse.add(connection);
					return connection;
				}
				if (fInUse.size() + fIdle.size() < MAX_CONNECTIONS_PER_NODE) {
					Connection connection = new Connection(fTo);
					fInUse.add(connection);
					return connection;
				}
				if (fresh && !fIdle.isEmpty()) {
					fIdle.pollLast().close();
					continue;
				}
				long left = deadline - System.currentTimeMillis();
				if (left <= 0) {
					throw new DataBusyException("Every data connection to cluster node '" + fTo + "' is in use.");
				}
				try {
					wait(left);
				} catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					throw new IOException("Interrupted while waiting for a data connection to cluster node '" + fTo + "'.");
				}
			}
		}

		synchronized void release(Connection connection, boolean keep) {
			fInUse.remove(connection);
			if (keep && fRetired == null && connection.isOpen()) {
				connection.fLastUsed = System.currentTimeMillis();
				fIdle.addFirst(connection);
			} else {
				connection.close();
			}
			notifyAll();
		}

		synchronized void sweep(long now) {
			for (java.util.Iterator<Connection> i = fIdle.iterator(); i.hasNext();) {
				Connection connection = i.next();
				if (now - connection.fLastUsed >= IDLE_CLOSE_MILLIS) {
					i.remove();
					connection.close();
				}
			}
		}

		synchronized void retire(String reason) {
			if (fRetired != null) {
				return;
			}
			fRetired = reason;
			for (Connection connection : fIdle) {
				connection.close();
			}
			fIdle.clear();
			for (Connection connection : fInUse) {
				connection.close();
			}
			notifyAll();
		}

		synchronized boolean isRetired() {
			return fRetired != null;
		}

		synchronized String retiredBecause() {
			return fRetired;
		}

		synchronized int count() {
			return fIdle.size() + fInUse.size();
		}
	}

	/** A connection this node opened to another. */
	private final class Connection {
		private final String fTo;
		private final Mac fMac;
		private volatile Socket fSocket;
		private DataInputStream fIn;
		private DataOutputStream fOut;
		long fLastUsed;

		Connection(String nodeId) throws IOException {
			fTo = nodeId;
			fMac = newMac();
		}

		void open(String address) throws IOException {
			if (fSocket != null) {
				return;
			}
			Socket socket = new Socket();
			try {
				String[] hostPort = ClusterTransportImpl.splitHostPort(address);
				int port = (hostPort[1] == null) ? org.mintjams.rt.jcr.internal.JcrRepositoryConfiguration.DEFAULT_CLUSTER_PORT
						: Integer.parseInt(hostPort[1]);
				socket.connect(new InetSocketAddress(hostPort[0], port), CONNECT_TIMEOUT_MILLIS);
				socket.setTcpNoDelay(true);
				socket.setKeepAlive(true);
				fIn = new DataInputStream(new BufferedInputStream(socket.getInputStream(), BUFFER_BYTES));
				fOut = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), BUFFER_BYTES));
				fOut.writeInt(MAGIC);
			} catch (IOException ex) {
				closeQuietly(socket);
				throw ex;
			}
			fSocket = socket;
		}

		Data exchange(String type, Data message, long timeoutMillis) throws IOException {
			String nonce = newNonce();
			Map<String, Object> header = newHeader();
			header.put("nonce", nonce);
			header.put("type", type);
			header.put("h", message.getHeader());
			Socket socket = fSocket;
			socket.setSoTimeout((int) Math.max(1L, Math.min(timeoutMillis, Integer.MAX_VALUE)));
			write(fOut, fMac, REQUEST, header, message.getBody());
			Message answer = read(fIn, fMac);
			if (answer == null) {
				throw new EOFException("The data connection was closed by cluster node '" + fTo + "'.");
			}
			if (answer.fKind != RESPONSE || !fTo.equals(answer.fHeader.get("node"))
					|| !nonce.equals(answer.fHeader.get("nonce"))) {
				throw new ClusterFrame.SignatureException("The answer does not belong to the request.");
			}
			checkTime(answer.fHeader);
			Object error = answer.fHeader.get("error");
			if (error != null) {
				throw new HandlerFailure(String.valueOf(error));
			}
			return new Data(mapOf(answer.fHeader.get("h")), answer.fBody);
		}

		boolean isOpen() {
			Socket socket = fSocket;
			return socket != null && !socket.isClosed();
		}

		void close() {
			closeQuietly(fSocket);
		}
	}

	/** The other node answered with an error: the connection itself is fine. */
	private static final class HandlerFailure extends IOException {
		private static final long serialVersionUID = 1L;

		HandlerFailure(String message) {
			super(message);
		}
	}

	// ---------------------------------------------------------------------
	// Receiving
	// ---------------------------------------------------------------------

	/**
	 * Answers the messages on a data connection another node opened, whose
	 * first four bytes have been read; returns when it closes. Runs on the
	 * connection's own thread.
	 */
	void serve(Socket socket, DataInputStream in) {
		if (fClosed || fInboundCount.incrementAndGet() > MAX_INBOUND) {
			fInboundCount.decrementAndGet();
			if (!fClosed && fWarned.add("inbound")) {
				Activator.getDefault().getLogger(getClass()).warn("Refused a cluster data connection from "
						+ socket.getInetAddress().getHostAddress() + ": this node already has " + MAX_INBOUND
						+ " open.");
			}
			closeQuietly(socket);
			return;
		}
		fInbound.add(socket);
		String from = null;
		try {
			socket.setSoTimeout(INBOUND_IDLE_MILLIS);
			socket.setTcpNoDelay(true);
			socket.setKeepAlive(true);
			DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), BUFFER_BYTES));
			Mac mac = newMac();
			for (;;) {
				Message message;
				try {
					message = read(in, mac);
				} catch (SocketTimeoutException ex) {
					break;
				}
				if (message == null) {
					break;
				}
				Object node = message.fHeader.get("node");
				if (message.fKind != REQUEST || !(node instanceof String)) {
					throw new ClusterFrame.SignatureException("The message is not a request.");
				}
				checkTime(message.fHeader);
				if (from == null) {
					from = (String) node;
					fWarned.remove("rejected:" + from);
				} else if (!from.equals(node)) {
					throw new ClusterFrame.SignatureException("The connection changed its sender.");
				}
				Map<String, Object> reply = newHeader();
				reply.put("nonce", message.fHeader.get("nonce"));
				byte[] body = new byte[0];
				Object type = message.fHeader.get("type");
				DataHandler handler = (type instanceof String) ? fHandlers.get(type) : null;
				if (handler == null) {
					reply.put("error", "Cluster node '" + fNodeId + "' does not handle data messages of type '" + type
							+ "'.");
				} else {
					try {
						Data answer = handler.handle(from, new Data(mapOf(message.fHeader.get("h")), message.fBody));
						if (answer == null) {
							answer = new Data(null, null);
						}
						reply.put("h", answer.getHeader());
						body = answer.getBody();
					} catch (Throwable ex) {
						Activator.getDefault().getLogger(getClass()).warn("An error occurred while answering a data"
								+ " message of type '" + type + "' from cluster node '" + from + "'.", ex);
						reply.put("error", String.valueOf(ex.getMessage()));
					}
				}
				write(out, mac, RESPONSE, reply, body);
			}
		} catch (ClusterFrame.SignatureException ex) {
			String who = (from != null) ? "node '" + from + "' (" + socket.getInetAddress().getHostAddress() + ")"
					: socket.getInetAddress().getHostAddress();
			if (fWarned.add("rejected:" + ((from != null) ? from : socket.getInetAddress().getHostAddress()))) {
				Activator.getDefault().getLogger(getClass()).warn("Dropped the cluster data connection from " + who
						+ ": " + ex.getMessage() + " Check that every node uses the same cluster-secret-key.yml.");
			}
		} catch (Throwable ex) {
			if (!fClosed) {
				Activator.getDefault().getLogger(getClass()).debug("A cluster data connection from "
						+ socket.getInetAddress().getHostAddress() + " was closed.", ex);
			}
		} finally {
			closeQuietly(socket);
			fInbound.remove(socket);
			fInboundCount.decrementAndGet();
		}
	}

	// ---------------------------------------------------------------------
	// Messages
	// ---------------------------------------------------------------------

	/**
	 * One message: kind (1 byte), header length (4), header (UTF-8 JSON),
	 * body length (4), body, and an HMAC-SHA256 (32) over everything before
	 * it.
	 */
	private static final class Message {
		final byte fKind;
		final Map<String, Object> fHeader;
		final byte[] fBody;

		Message(byte kind, Map<String, Object> header, byte[] body) {
			fKind = kind;
			fHeader = header;
			fBody = body;
		}
	}

	private static void write(DataOutputStream out, Mac mac, byte kind, Map<String, Object> header, byte[] body)
			throws IOException {
		byte[] headerBytes = Activator.getDefault().toJSON(header).getBytes(StandardCharsets.UTF_8);
		if (headerBytes.length > MAX_HEADER_BYTES) {
			throw new IOException("The header of the data message is too large (" + headerBytes.length + " bytes).");
		}
		byte[] prefix = ByteBuffer.allocate(5).put(kind).putInt(headerBytes.length).array();
		byte[] length = ByteBuffer.allocate(4).putInt(body.length).array();
		mac.reset();
		mac.update(prefix);
		mac.update(headerBytes);
		mac.update(length);
		mac.update(body);
		out.write(prefix);
		out.write(headerBytes);
		out.write(length);
		out.write(body);
		out.write(mac.doFinal());
		out.flush();
	}

	/**
	 * Reads the next message whole, then checks its signature. Returns
	 * {@code null} at the end of the stream.
	 */
	private static Message read(DataInputStream in, Mac mac) throws IOException {
		int first = in.read();
		if (first < 0) {
			return null;
		}
		byte kind = (byte) first;
		int headerLength = in.readInt();
		if (headerLength < 0 || headerLength > MAX_HEADER_BYTES) {
			throw new ClusterFrame.SignatureException("Invalid header length: " + headerLength);
		}
		byte[] headerBytes = new byte[headerLength];
		in.readFully(headerBytes);
		int bodyLength = in.readInt();
		if (bodyLength < 0 || bodyLength > ClusterTransport.MAX_DATA_BYTES) {
			throw new ClusterFrame.SignatureException("Invalid body length: " + bodyLength);
		}
		byte[] body = new byte[bodyLength];
		in.readFully(body);
		byte[] signature = new byte[MAC_BYTES];
		in.readFully(signature);

		mac.reset();
		mac.update(ByteBuffer.allocate(5).put(kind).putInt(headerLength).array());
		mac.update(headerBytes);
		mac.update(ByteBuffer.allocate(4).putInt(bodyLength).array());
		mac.update(body);
		if (!MessageDigest.isEqual(mac.doFinal(), signature)) {
			throw new ClusterFrame.SignatureException("The data message signature does not match.");
		}
		Map<String, Object> header;
		try {
			header = Activator.getDefault().parseJSON(new String(headerBytes, StandardCharsets.UTF_8));
		} catch (IOException ex) {
			throw new ClusterFrame.SignatureException("The header could not be read: " + ex.getMessage());
		}
		if (header == null) {
			throw new ClusterFrame.SignatureException("The data message has no header.");
		}
		return new Message(kind, header, body);
	}

	private Map<String, Object> newHeader() {
		Map<String, Object> header = new LinkedHashMap<>();
		header.put("node", fNodeId);
		header.put("time", System.currentTimeMillis());
		return header;
	}

	private static void checkTime(Map<String, Object> header) throws ClusterFrame.SignatureException {
		Object time = header.get("time");
		if (!(time instanceof Number)) {
			throw new ClusterFrame.SignatureException("The data message carries no time.");
		}
		long skew = Math.abs(System.currentTimeMillis() - ((Number) time).longValue());
		if (skew > MAX_CLOCK_SKEW_MILLIS) {
			throw new ClusterFrame.SignatureException("The data message was sent " + skew + " ms away from this"
					+ " node's clock (the cluster nodes must run with synchronized clocks).");
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> mapOf(Object value) {
		return (value instanceof Map) ? (Map<String, Object>) value : Collections.emptyMap();
	}

	private String newNonce() {
		byte[] bytes = new byte[12];
		fRandom.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	private Mac newMac() throws IOException {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(fKey, "HmacSHA256"));
			return mac;
		} catch (GeneralSecurityException ex) {
			throw new IOException("The data message signature could not be initialized.", ex);
		}
	}

	private static void closeQuietly(Socket socket) {
		if (socket != null) {
			try {
				socket.close();
			} catch (Throwable ignore) {}
		}
	}

}
