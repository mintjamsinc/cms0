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

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.jcr.Credentials;
import javax.jcr.Session;

import org.mintjams.jcr.cluster.ClusterTransport;
import org.mintjams.rt.cms.internal.CmsService;

/**
 * Which node of a cluster holds a session of a local service.
 *
 * <p>A service that keeps something in memory for a browser — the document
 * editor keeps the open document — holds it on the node the browser's
 * WebSocket reached, and the browser's other requests for it (a download, an
 * upload) may reach another node. A service names what ties them together
 * with {@code sessionParameter} in its declaration: requests that carry the
 * same value of that query parameter, from the same user, are one session.
 *
 * <p>The node that accepts a session's WebSocket writes itself into a table
 * every node holds ({@link ClusterTransport.Table}) for as long as the
 * WebSocket is open; a node that receives a request of a session it does not
 * hold looks the holder up there and passes the request on
 * ({@link LocalServiceForwarder}). A standalone server keeps nothing.
 *
 * <p>One user with the same session open on two nodes — the same document in
 * two tabs that reached different nodes — has one entry, the later one; each
 * of the two nodes answers what it receives itself.
 */
final class LocalServiceSessions {

	private static final String TABLE = "local-service-sessions";
	private static final String SYSTEM_WORKSPACE = "system";
	/** An entry outlives its node by this much; a live one is written again well within it. */
	private static final long TTL_MILLIS = 90000L;

	/** The sessions whose WebSocket this node holds, and how many WebSockets each has. */
	private static final Map<String, Integer> HELD = new ConcurrentHashMap<>();

	private LocalServiceSessions() {}

	/**
	 * The session a request belongs to, as the service's declaration tells:
	 * the value of the query parameter it names, or null. Read from the query
	 * string itself, so a posted form is left unread.
	 */
	static String sessionOf(LocalServices.Service service, String rawQuery) {
		String parameter = service.getSessionParameter();
		if (parameter == null || rawQuery == null) {
			return null;
		}
		for (String pair : rawQuery.split("&")) {
			int eq = pair.indexOf('=');
			if (eq == -1 || !pair.substring(0, eq).equals(parameter)) {
				continue;
			}
			try {
				String value = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
				return value.isEmpty() ? null : value;
			} catch (IllegalArgumentException ex) {
				return null;
			}
		}
		return null;
	}

	/**
	 * The key of a user's session of a service, or null when the user is not
	 * known. A digest, so the table's keys stay short whatever the value.
	 */
	static String keyOf(String service, Credentials credentials, String session) {
		String userId = userIdOf(credentials);
		if (userId == null) {
			return null;
		}
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256")
					.digest((userId + "\n" + session).getBytes(StandardCharsets.UTF_8));
			StringBuilder key = new StringBuilder(service).append(':');
			for (byte b : digest) {
				key.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
			}
			return key.toString();
		} catch (Exception ex) {
			return null;
		}
	}

	/**
	 * The user the credentials sign in as, whatever their class, so that a
	 * WebSocket opened with one kind of login and a request carrying another
	 * compare equal.
	 */
	private static String userIdOf(Credentials credentials) {
		Session session = null;
		try {
			session = CmsService.getRepository().login(credentials, SYSTEM_WORKSPACE);
			return session.getUserID();
		} catch (Throwable ex) {
			return null;
		} finally {
			if (session != null) {
				try {
					session.logout();
				} catch (Throwable ignore) {}
			}
		}
	}

	/**
	 * Records that this node holds a WebSocket of the session. Running the
	 * answer — once the WebSocket has ended; more than once does no harm —
	 * takes the record back.
	 */
	static Runnable hold(ClusterTransport transport, String key) {
		HELD.merge(key, 1, Integer::sum);
		write(transport, key);
		AtomicBoolean released = new AtomicBoolean();
		return () -> {
			if (!released.compareAndSet(false, true)) {
				return;
			}
			if (HELD.compute(key, (k, n) -> (n == null || n <= 1) ? null : n - 1) != null) {
				return;
			}
			try {
				ClusterTransport.Table table = transport.getTable(TABLE);
				if (transport.getNodeId().equals(table.get(key))) {
					table.remove(key);
				}
			} catch (Throwable ignore) {}
		};
	}

	/** Whether this node holds a WebSocket of the session. */
	static boolean holds(String key) {
		return HELD.containsKey(key);
	}

	/** The other node that holds the session, or null when none is known to. */
	static String holderOf(ClusterTransport transport, String key) {
		try {
			String node = transport.getTable(TABLE).get(key);
			return (node == null || node.equals(transport.getNodeId())) ? null : node;
		} catch (Throwable ex) {
			return null;
		}
	}

	/** Writes the sessions held here again, before their entries expire. */
	static void refresh(ClusterTransport transport) {
		for (String key : HELD.keySet()) {
			write(transport, key);
		}
	}

	private static void write(ClusterTransport transport, String key) {
		try {
			transport.getTable(TABLE).put(key, transport.getNodeId(), TTL_MILLIS);
		} catch (Throwable ex) {
			// A full table: the session is answered where its requests arrive, as without a cluster.
			CmsService.getLogger(LocalServiceSessions.class).debug("The session of a local service could not be"
					+ " recorded for the cluster: " + ex.getMessage());
		}
	}

}
