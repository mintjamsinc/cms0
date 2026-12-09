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

package org.mintjams.jcr.cluster;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

/**
 * The direct connections between the nodes of a cluster, for platform code.
 * Registered as an OSGi service by the repository bundle when the repository
 * runs as part of a cluster; there is no such service in standalone
 * deployments.
 *
 * <p>The connections run on a dedicated port meant for the management
 * network, never on the public HTTP port, and every frame is signed with the
 * cluster's own key. They are a fast path only: a node that cannot be reached
 * makes a request fail, and a table update or a broadcast simply does not
 * reach it, so every user of this interface keeps working (more slowly, or
 * with a retry by the client) without it.
 *
 * <p>Bodies of bytes (a file's content) go over separate data connections
 * ({@link #send}), which keep the order of a message and its answer and never
 * drop anything: the sender waits for the network instead.
 *
 * <p>This is deliberately separate from {@link ClusterCoordinator}, which
 * application code uses: requests and tables are platform plumbing.
 */
public interface ClusterTransport {

	/**
	 * Returns the identifier under which this node appears in the cluster.
	 */
	String getNodeId();

	/**
	 * Sends a request of the given type to another node and waits for its
	 * answer. The payload and the answer are JSON objects (maps of strings,
	 * numbers, booleans, lists and maps) and must stay small (a few tens of
	 * kilobytes).
	 *
	 * @throws IOException when the node is not connected, does not answer in
	 *                     time, has no handler for the type, or its handler
	 *                     failed
	 */
	Map<String, Object> request(String nodeId, String type, Map<String, Object> payload, long timeoutMillis)
			throws IOException;

	/**
	 * Registers the handler for requests of the given type, replacing any
	 * previous one. Closing the returned handle removes it again.
	 */
	AutoCloseable setRequestHandler(String type, RequestHandler handler);

	/**
	 * Sends an event to every node connected at this moment, which posts it
	 * locally as an event of the same topic and properties. The local post is
	 * the caller's. Never blocks and never fails: a node that is not
	 * connected does not receive the event, so whoever listens must have
	 * another way to catch up. The properties are JSON values (strings,
	 * numbers, booleans, lists and maps) and must stay small.
	 */
	void signal(String topic, Map<String, Object> properties);

	/**
	 * Returns the replicated table of the given name.
	 */
	Table getTable(String name);

	/**
	 * The largest body a data message or its answer carries, in bytes. A
	 * longer piece of data is sent as several messages (a file in ranges).
	 */
	int MAX_DATA_BYTES = 1024 * 1024;

	/**
	 * Sends a message with a body of bytes to another node over the data
	 * connections and waits for its answer. The data connections are separate
	 * from the ones {@link #request} uses, so a large body never holds up the
	 * cluster's own traffic, and nothing sent on them is dropped: the sender
	 * waits for the network instead. A few connections are kept open to each
	 * node and used one message at a time; a connection that fails is
	 * replaced by a new one once, when the node is still running, and the
	 * message is sent again on it.
	 *
	 * <p>A connection can fail after the other node has taken the message
	 * and before its answer arrives, so <b>a message may be handled twice</b>:
	 * the handler of a type must answer the same message again without doing
	 * it twice (a chunk written at its offset, a piece of a body numbered).
	 *
	 * @throws DataBusyException        when every data connection to the node
	 *                                  stays in use for the time this node
	 *                                  waits for one: send again later
	 * @throws NodeUnavailableException when the node is not running (it is
	 *                                  gone from the heartbeat, has restarted
	 *                                  since the connections were opened, or
	 *                                  cannot be reached on either kind of
	 *                                  connection)
	 * @throws IOException              when the node does not answer in time,
	 *                                  has no handler for the type, or its
	 *                                  handler failed
	 */
	Data send(String nodeId, String type, Data message, long timeoutMillis) throws IOException;

	/**
	 * Registers the handler for data messages of the given type, replacing
	 * any previous one. Closing the returned handle removes it again.
	 */
	AutoCloseable setDataHandler(String type, DataHandler handler);

	/**
	 * Answers the requests of one type sent by other nodes. Runs on a pool
	 * thread, never on a connection's reader.
	 */
	interface RequestHandler {
		Map<String, Object> handle(String fromNodeId, Map<String, Object> payload) throws Exception;
	}

	/**
	 * Answers the data messages of one type sent by other nodes. Runs on the
	 * thread of the data connection the message came in on, which carries
	 * nothing else until the answer is sent. May receive the same message
	 * twice (see {@link ClusterTransport#send}).
	 */
	interface DataHandler {
		Data handle(String fromNodeId, Data message) throws Exception;
	}

	/**
	 * A data message or its answer: a small header of JSON values (strings,
	 * numbers, booleans, lists and maps) and a body of at most
	 * {@link #MAX_DATA_BYTES} bytes. Both are signed with the cluster's key.
	 */
	final class Data {
		private final Map<String, Object> fHeader;
		private final byte[] fBody;

		public Data(Map<String, Object> header, byte[] body) {
			fHeader = (header == null) ? java.util.Collections.emptyMap() : header;
			fBody = (body == null) ? new byte[0] : body;
			if (fBody.length > MAX_DATA_BYTES) {
				throw new IllegalArgumentException("A data message carries at most " + MAX_DATA_BYTES + " bytes: "
						+ fBody.length);
			}
		}

		public Map<String, Object> getHeader() {
			return fHeader;
		}

		public byte[] getBody() {
			return fBody;
		}
	}

	/**
	 * Every data connection to the node was in use for as long as the sender
	 * waits for one. Nothing was sent; sending the same message again later
	 * is safe.
	 */
	class DataBusyException extends IOException {
		private static final long serialVersionUID = 1L;

		public DataBusyException(String message) {
			super(message);
		}
	}

	/**
	 * The node is not running, or no longer the process the connections were
	 * opened to: what it held in memory or on its local disk is gone.
	 */
	class NodeUnavailableException extends IOException {
		private static final long serialVersionUID = 1L;

		public NodeUnavailableException(String message) {
			super(message);
		}
	}

	/**
	 * A table that every node holds in memory and that every node can write:
	 * a write is applied locally at once and sent to the other nodes, a read
	 * never leaves the node. A key is meant to have one writer at a time (the
	 * node that owns what the key describes); concurrent writes are resolved
	 * by the later timestamp. The table is not durable — it is empty again
	 * when every node has stopped — so it holds state that may be lost, and
	 * whatever must survive goes to the repository.
	 */
	interface Table {

		/**
		 * The longest value a table accepts, in characters. A value travels
		 * to the other nodes in one frame, so a longer one is refused by
		 * {@link #put} outright rather than kept on one node only.
		 */
		int MAX_VALUE_LENGTH = 56 * 1024;

		/**
		 * Returns the value of the key, or {@code null} when there is none or
		 * it has expired.
		 */
		String get(String key);

		/**
		 * Sets the value of the key. A positive time-to-live makes every node
		 * drop the value on its own once it has passed; otherwise the value
		 * lasts until it is removed.
		 *
		 * @throws IllegalArgumentException when the value is longer than
		 *                                  {@link #MAX_VALUE_LENGTH}
		 * @throws IllegalStateException    when the table holds as many keys
		 *                                  as it may and this one is new
		 */
		void put(String key, String value, long ttlMillis);

		/**
		 * Removes the key on every node.
		 */
		void remove(String key);

		/**
		 * Returns the keys that currently have a value.
		 */
		Set<String> keySet();
	}

}
