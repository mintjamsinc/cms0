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

package org.mintjams.rt.jcr.internal.cluster;

import java.io.Closeable;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.mintjams.jcr.cluster.ClusterCoordinator;
import org.mintjams.jcr.cluster.ClusterLeaseStore;
import org.mintjams.rt.jcr.internal.Activator;
import org.mintjams.rt.jcr.internal.SchemaScript;
import org.mintjams.rt.jcr.internal.sql.DatabaseDialect;
import org.mintjams.tools.collections.AdaptableMap;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;
import org.mintjams.tools.sql.Query;
import org.mintjams.tools.sql.Update;

/**
 * Coordinates the repository nodes that share a workspace's database in a
 * clustered deployment. Coordination state lives in two workspace tables:
 * {@code jcr_cluster_nodes} (node registry, refreshed by a heartbeat, which
 * also records where each node accepts cluster connections) and
 * {@code jcr_cluster_locks} (platform-internal leases that serialize the
 * repository's own bootstrap and maintenance work — workspace startup,
 * blob cleanup and the like — across nodes). Notifications between the nodes
 * do not go through the database: they travel over the repository's
 * {@link ClusterTransportImpl}.
 *
 * <p>Leases are node-scoped: a lease names its owning node and an expiry,
 * so a crashed node never blocks the cluster for longer than the lease's
 * time-to-live. A node that is running keeps the leases it holds: the
 * heartbeat extends each of them until it is released, however long the
 * work under it lasts. The heartbeat also watches that work: when it stops
 * moving, the node gives the lease up instead of holding the other nodes
 * off for good (see {@link #lock(String, long)}).
 *
 * <p>A lease is held by the node, not by a thread: it keeps the other
 * nodes out, and does not serialize the threads of one node. Most callers
 * are per-JVM singletons (a scheduled maintenance thread, a startup step);
 * where several threads of a node take the same lease at once (two package
 * installations), the node holds it until the last of them is done. These
 * leases are repository infrastructure and do not serialize application
 * tasks — application code uses session-scoped JCR locks for that. In
 * standalone mode (the default) the registry, heartbeat and signal
 * machinery are a no-op and every lease is granted immediately.
 *
 * <p>An instance is opened once and closed once: after {@link #close()} it
 * stays closed, and the next start creates a new instance. Do not open
 * it again.
 */
public class ClusterController implements ClusterCoordinator, ClusterLeaseStore, Closeable {

	/**
	 * How long a node that died keeps a lease, for the leases of the
	 * repository itself. It is not a limit on the work: a node that is
	 * running keeps a lease for as long as it holds it.
	 */
	public static final long LEASE_TTL_MILLIS = 5 * 60 * 1000L;

	private static final long HEARTBEAT_INTERVAL_MILLIS = 30000L;
	private static final long HEARTBEAT_STALE_MILLIS = HEARTBEAT_INTERVAL_MILLIS * 3;
	/**
	 * The shortest time-to-live. The heartbeat is what extends a lease, so a
	 * lease that lasted less than a few heartbeats could run out between two
	 * of them, under a node that is alive.
	 */
	private static final long LEASE_MIN_TTL_MILLIS = HEARTBEAT_STALE_MILLIS;
	/**
	 * How long the work under a lease may stand still, none of its threads
	 * doing anything at all, before the node gives the lease up.
	 */
	private static final long LEASE_STALL_MILLIS = 10 * 60 * 1000L;
	private static final long LOCK_RETRY_INTERVAL_MILLIS = 500L;
	private static final int PREPARE_RETRY_COUNT = 3;

	private final String fWorkspaceName;
	private final boolean fClusterEnabled;
	private final String fNodeId;
	private final ConnectionFactory fConnections;
	private final DatabaseDialect fDialect;
	private final ClusterTransportImpl fTransport;
	private Thread fThread;
	private boolean fCloseRequested;
	private final Object fLock = new Object();
	/**
	 * The leases this node holds. The heartbeat extends each of them until it
	 * is released: the time-to-live is how long a node that has died keeps a
	 * lease, not how long the work may take.
	 */
	private final Map<String, Held> fHeldLeases = new ConcurrentHashMap<>();
	/**
	 * Taken while a lease is taken or released, so that a thread of this node
	 * that takes a lease never meets another that is just releasing it.
	 */
	private final Object fLeaseLock = new Object();

	private ClusterController(String workspaceName, boolean clusterEnabled, String nodeId,
			ConnectionFactory connections, DatabaseDialect dialect, ClusterTransportImpl transport) {
		fWorkspaceName = workspaceName;
		fClusterEnabled = clusterEnabled;
		fNodeId = nodeId;
		fConnections = connections;
		fDialect = dialect;
		fTransport = transport;
	}

	/**
	 * @param dialect   the database the workspace is kept in
	 * @param transport the repository's cluster connections; {@code null} in
	 *                  standalone deployments
	 */
	public static ClusterController create(String workspaceName, boolean clusterEnabled, String nodeId,
			ConnectionFactory connections, DatabaseDialect dialect, ClusterTransportImpl transport) {
		return new ClusterController(workspaceName, clusterEnabled, nodeId, connections, dialect, transport);
	}

	/**
	 * Supplies a pooled connection with auto-commit disabled, as handed out
	 * by the workspace's connection pool.
	 */
	public interface ConnectionFactory {
		Connection getConnection() throws SQLException;
	}

	/**
	 * A held lease. Closing the lease releases it; closing it more than
	 * once has no effect.
	 */
	public interface Lease extends ClusterLeaseStore.Lease {
	}

	@Override
	public boolean isClusterEnabled() {
		return fClusterEnabled;
	}

	@Override
	public String getNodeId() {
		return fNodeId;
	}

	public synchronized ClusterController open() throws IOException {
		if (!fClusterEnabled || fThread != null) {
			return this;
		}

		prepareTables();
		beat();

		fThread = new Thread(new HeartbeatTask());
		fThread.setDaemon(true);
		fThread.start();

		Activator.getDefault().getLogger(getClass()).info("Cluster node '" + fNodeId
				+ "' has joined the JCR workspace '" + fWorkspaceName + "'.");
		return this;
	}

	/**
	 * Acquires the named lease, waiting as long as it takes. Intended for
	 * startup-critical sections; the time-to-live only bounds how long a
	 * crashed owner can keep the lease, since the heartbeat extends a lease
	 * for as long as it is held.
	 *
	 * <p>The work under the lease, which is the calling thread's from here
	 * until the lease is closed, is watched. A node that is running keeps a
	 * lease for as long as it holds it. That is right while the work goes on,
	 * however long, and wrong when it has come to a standstill: the nodes
	 * waiting for the lease would wait until somebody stopped this one. So
	 * the heartbeat looks at the thread each time, and when the thread has
	 * done nothing at all for {@link #LEASE_STALL_MILLIS} (no processor time
	 * used, the same place in the code, no {@link Lease#progress()}), the
	 * lease is given up: it runs out at once, and the next node takes it. The
	 * work is not interrupted. If it comes to life again and nobody has taken
	 * the lease meanwhile, the lease is kept again.
	 */
	@Override
	public Lease lock(String name, long ttlMillis) throws IOException {
		if (!fClusterEnabled) {
			// Standalone: there is no other node to keep out, and the lease is
			// granted immediately.
			return () -> {};
		}

		long started = System.currentTimeMillis();
		long lastReported = started;
		while (!fCloseRequested) {
			Lease lease = acquire(name, ttlMillis);
			if (lease != null) {
				return lease;
			}

			if (System.currentTimeMillis() - lastReported >= 30000) {
				lastReported = System.currentTimeMillis();
				String owner = ownerOf(name);
				Activator.getDefault().getLogger(getClass()).info("Waiting for the cluster lock '" + name +
						"' on workspace '" + fWorkspaceName + "'" +
						((owner == null) ? "" : ", which cluster node '" + owner + "' holds") + " (" +
						((System.currentTimeMillis() - started) / 1000) + " seconds).");
			}

			try {
				Thread.sleep(LOCK_RETRY_INTERVAL_MILLIS);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new IOException("Interrupted while waiting for the cluster lock '" + name + "'.");
			}
		}
		throw new IOException("The cluster controller has been closed.");
	}

	/**
	 * Acquires the named lease if it is free (or its previous lease has
	 * expired) and returns it, or returns {@code null} without waiting.
	 * Intended for recurring maintenance tasks, where "another node is
	 * already doing it" simply means there is nothing to do. The work under
	 * the lease is watched as under {@link #lock(String, long)}.
	 */
	@Override
	public Lease tryLock(String name, long ttlMillis) {
		if (!fClusterEnabled) {
			// Standalone: there is no other node to keep out, and the lease is
			// granted immediately.
			return () -> {};
		}

		return acquire(name, ttlMillis);
	}

	/**
	 * Takes the lease for the calling thread when no other node holds it, and
	 * returns it, kept by the heartbeat until it is closed; {@code null} when
	 * another node holds it. A lease this node holds already is shared: the
	 * node keeps it until the last of its threads has closed it.
	 */
	private Lease acquire(String name, long ttlMillis) {
		long ttl = Math.max(ttlMillis, LEASE_MIN_TTL_MILLIS);
		Work work = new Work(Thread.currentThread());
		Held held;
		synchronized (fLeaseLock) {
			if (!tryAcquire(name, ttl)) {
				return null;
			}
			held = fHeldLeases.get(name);
			if (held == null) {
				held = new Held();
				fHeldLeases.put(name, held);
			}
			held.fTtlMillis = Math.max(held.fTtlMillis, ttl);
			held.fWorks.add(work);
			held.fMoved = System.currentTimeMillis();
		}

		Held lease = held;
		return new Lease() {
			@Override
			public void close() {
				synchronized (fLeaseLock) {
					// Closing it once more has no effect.
					if (!lease.fWorks.remove(work)) {
						return;
					}
					// Released when the last thread of this node is done with
					// it, unless it is gone already (it ran out, and may be
					// another node's by now).
					if (lease.fWorks.isEmpty() && fHeldLeases.remove(name, lease)) {
						release(name);
					}
				}
			}

			@Override
			public void progress() {
				lease.fMoved = System.currentTimeMillis();
			}
		};
	}

	/** A lease this node holds, and what is known of the work under it. */
	private static final class Held {
		private volatile long fTtlMillis;
		/** The threads of this node that are at work under the lease. */
		private final List<Work> fWorks = new CopyOnWriteArrayList<>();
		/** When the work last showed a sign of life. */
		private volatile long fMoved = System.currentTimeMillis();
		/** Whether the lease was given up because the work stood still. */
		private boolean fGivenUp;

		/** Looks at every thread, and returns whether any of them did anything since the last look. */
		private boolean look() {
			boolean moved = false;
			for (Work work : fWorks) {
				if (work.look()) {
					moved = true;
				}
			}
			return moved;
		}

		/** Where the threads are, for the log. */
		private String where() {
			StringBuilder buf = new StringBuilder();
			for (Work work : fWorks) {
				buf.append("\nThe thread '").append(work.fThread.getName()).append("' is at:").append(work.where());
			}
			return buf.toString();
		}
	}

	/** A thread at work under a lease. */
	private static final class Work {
		private final Thread fThread;
		/** What the thread had used of the processor, and where it was, at the last heartbeat. */
		private long fCpuTime;
		private int fStack;

		private Work(Thread thread) {
			fThread = thread;
			look();
		}

		/**
		 * Looks at the thread, and returns whether it did anything since the
		 * last look: a thread that works uses the processor or moves on in
		 * the code, one that is stuck (in a read that never returns, behind a
		 * lock nobody lets go of) does neither.
		 */
		private boolean look() {
			long cpuTime = -1;
			try {
				ThreadMXBean threads = ManagementFactory.getThreadMXBean();
				if (threads.isThreadCpuTimeSupported() && threads.isThreadCpuTimeEnabled()) {
					cpuTime = threads.getThreadCpuTime(fThread.threadId());
				}
			} catch (Throwable ignore) {}
			int stack = Arrays.hashCode(fThread.getStackTrace());
			boolean moved = (cpuTime != fCpuTime || stack != fStack);
			fCpuTime = cpuTime;
			fStack = stack;
			return moved;
		}

		/** Where the thread is, for the log. */
		private String where() {
			StringBuilder buf = new StringBuilder();
			StackTraceElement[] stack = fThread.getStackTrace();
			for (int i = 0; i < stack.length && i < 12; i++) {
				buf.append("\n\tat ").append(stack[i]);
			}
			if (stack.length > 12) {
				buf.append("\n\t...");
			}
			return buf.toString();
		}
	}

	@Override
	public List<ClusterCoordinator.Member> listMembers() throws IOException {
		if (!fClusterEnabled) {
			return Collections.emptyList();
		}

		try (Connection connection = fConnections.getConnection()) {
			try {
				long staleBefore = System.currentTimeMillis() - HEARTBEAT_STALE_MILLIS;
				List<ClusterCoordinator.Member> members = new ArrayList<>();
				try (Query.Result result = Query.newBuilder(connection)
						.setStatement("SELECT node_id, host_name, node_started, last_heartbeat, transport_address"
								+ " FROM jcr_cluster_nodes ORDER BY node_id")
						.build().setOffset(0).execute()) {
					for (AdaptableMap<String, Object> r : result) {
						long lastHeartbeat = r.getLong("last_heartbeat");
						members.add(new MemberImpl(r.getString("node_id"), r.getString("host_name"),
								r.getLong("node_started"), lastHeartbeat, lastHeartbeat >= staleBefore,
								r.getString("transport_address")));
					}
				}
				connection.rollback();
				return members;
			} catch (Throwable ex) {
				try {
					connection.rollback();
				} catch (Throwable ignore) {}
				throw ex;
			}
		} catch (IOException ex) {
			throw ex;
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	@Override
	public void publish(String topic, Map<String, Object> properties) {
		if (!fClusterEnabled || Strings.isEmpty(topic) || fTransport == null) {
			return;
		}

		try {
			fTransport.signal(topic, properties);
		} catch (Throwable ex) {
			// Best-effort: a node that misses the broadcast falls back to its
			// own polling or a client reload, so a publish failure must never
			// derail the operation that triggered it.
			Activator.getDefault().getLogger(getClass()).warn("An error occurred while publishing the cluster signal '"
					+ topic + "' on workspace '" + fWorkspaceName + "'.", ex);
		}
	}

	/**
	 * Tells the other nodes that a transaction with a journal marker has just
	 * committed on this workspace, so that they read the journal now instead
	 * of at their next poll. Never blocks; a wake-up that does not arrive only
	 * means the next poll finds the marker.
	 */
	public void notifyCommitted() {
		if (!fClusterEnabled || fTransport == null) {
			return;
		}
		fTransport.wake(fWorkspaceName);
	}

	private class MemberImpl implements ClusterCoordinator.Member {
		private final String fNodeId;
		private final String fHostName;
		private final long fStarted;
		private final long fLastHeartbeat;
		private final boolean fAlive;
		private final String fAddress;

		private MemberImpl(String nodeId, String hostName, long started, long lastHeartbeat, boolean alive,
				String address) {
			fNodeId = nodeId;
			fHostName = hostName;
			fStarted = started;
			fLastHeartbeat = lastHeartbeat;
			fAlive = alive;
			fAddress = address;
		}

		@Override
		public String getAddress() {
			return fAddress;
		}

		@Override
		public ClusterCoordinator.Link getLink() {
			return (fTransport == null) ? null : fTransport.getLink(fNodeId);
		}

		@Override
		public List<ClusterCoordinator.Link> getReportedLinks() {
			return (fTransport == null) ? Collections.emptyList() : fTransport.getReportedLinks(fNodeId);
		}

		@Override
		public String getNodeId() {
			return fNodeId;
		}

		@Override
		public String getHostName() {
			return fHostName;
		}

		@Override
		public long getStarted() {
			return fStarted;
		}

		@Override
		public long getLastHeartbeat() {
			return fLastHeartbeat;
		}

		@Override
		public boolean isAlive() {
			return fAlive;
		}
	}

	private void prepareTables() throws IOException {
		for (int i = 0;; i++) {
			try (Connection connection = fConnections.getConnection()) {
				try {
					// Only what is missing, one statement to a transaction: the
					// nodes that are running write these tables at every commit
					// and heartbeat.
					int applied = SchemaScript.create(fDialect, true, fWorkspaceName).apply(connection, Strings.readAll(
							getClass().getResourceAsStream("workspace-cluster-prepare.sql"),
							StandardCharsets.UTF_8.toString()).toString());
					if (applied > 0) {
						Activator.getDefault().getLogger(getClass()).info("Updated the cluster tables of the workspace '" +
								fWorkspaceName + "' (" + applied + " statements).");
					}
					return;
				} catch (Throwable ex) {
					// Several nodes may race to create the tables; losing the
					// race is fine as long as the tables exist afterwards.
					if (i < PREPARE_RETRY_COUNT) {
						try {
							Thread.sleep(LOCK_RETRY_INTERVAL_MILLIS);
						} catch (InterruptedException ignore) {}
						continue;
					}
					throw ex;
				}
			} catch (IOException ex) {
				throw ex;
			} catch (Throwable ex) {
				throw Cause.create(ex).wrap(IOException.class);
			}
		}
	}

	private boolean tryAcquire(String name, long ttlMillis) {
		try (Connection connection = fConnections.getConnection()) {
			try {
				long now = System.currentTimeMillis();

				Update.newBuilder(connection)
						.setStatement("DELETE FROM jcr_cluster_locks"
								+ " WHERE lock_name = {{name}} AND lock_expires < {{now}} AND owner_id <> {{owner}}")
						.setVariable("name", name)
						.setVariable("now", now)
						.setVariable("owner", fNodeId)
						.build().execute();

				int renewed = Update.newBuilder(connection)
						.setStatement("UPDATE jcr_cluster_locks SET lock_expires = {{expires}}"
								+ " WHERE lock_name = {{name}} AND owner_id = {{owner}}")
						.setVariable("expires", now + ttlMillis)
						.setVariable("name", name)
						.setVariable("owner", fNodeId)
						.build().execute();
				if (renewed == 0) {
					Update.newBuilder(connection)
							.setStatement("INSERT INTO jcr_cluster_locks"
									+ " (lock_name, owner_id, lock_acquired, lock_expires)"
									+ " VALUES ({{name}}, {{owner}}, {{now}}, {{expires}})")
							.setVariable("name", name)
							.setVariable("owner", fNodeId)
							.setVariable("now", now)
							.setVariable("expires", now + ttlMillis)
							.build().execute();
				}

				connection.commit();
				return true;
			} catch (Throwable ex) {
				try {
					connection.rollback();
				} catch (Throwable ignore) {}
				return false;
			}
		} catch (Throwable ex) {
			Activator.getDefault().getLogger(getClass())
					.error("An error occurred while acquiring the cluster lock '" + name + "'.", ex);
			return false;
		}
	}

	private void release(String name) {
		try (Connection connection = fConnections.getConnection()) {
			try {
				Update.newBuilder(connection)
						.setStatement("DELETE FROM jcr_cluster_locks WHERE lock_name = {{name}} AND owner_id = {{owner}}")
						.setVariable("name", name)
						.setVariable("owner", fNodeId)
						.build().execute();
				connection.commit();
			} catch (Throwable ex) {
				try {
					connection.rollback();
				} catch (Throwable ignore) {}
				throw ex;
			}
		} catch (Throwable ex) {
			// The lease expires on its own; failing to release early is harmless.
			Activator.getDefault().getLogger(getClass())
					.warn("An error occurred while releasing the cluster lock '" + name + "'.", ex);
		}
	}

	/** The node that holds the lease, or {@code null} when nobody does or it cannot be told. */
	private String ownerOf(String name) {
		try (Connection connection = fConnections.getConnection()) {
			try (Query.Result result = Query.newBuilder(connection)
					.setStatement("SELECT owner_id FROM jcr_cluster_locks WHERE lock_name = {{name}}")
					.setVariable("name", name)
					.build().setOffset(0).setLimit(1).execute()) {
				for (AdaptableMap<String, Object> r : result) {
					return r.getString("owner_id");
				}
				return null;
			} finally {
				connection.rollback();
			}
		} catch (Throwable ex) {
			return null;
		}
	}

	/**
	 * Extends the leases this node holds by their times-to-live. Without it a
	 * lease would run out under work that lasts longer than its time-to-live
	 * (a start that builds an index on a large table, a long sweep), and a
	 * second node would begin the same work beside the first.
	 */
	private void keepLeases() {
		if (fHeldLeases.isEmpty()) {
			return;
		}

		try (Connection connection = fConnections.getConnection()) {
			try {
				for (Map.Entry<String, Held> e : fHeldLeases.entrySet()) {
					Held held = e.getValue();
					long now = System.currentTimeMillis();
					long expires = now + held.fTtlMillis;
					if (held.look()) {
						held.fMoved = now;
					}
					if (now - held.fMoved > LEASE_STALL_MILLIS) {
						if (held.fGivenUp) {
							continue;
						}
						// Standing still: the lease runs out now, so that the
						// nodes waiting for it get on.
						held.fGivenUp = true;
						expires = now - 1;
						Activator.getDefault().getLogger(getClass()).warn("The work under the cluster lock '" + e.getKey() +
								"' on workspace '" + fWorkspaceName + "' has not moved for " +
								((now - held.fMoved) / 1000) + " seconds. The lock is given up, so that the other" +
								" nodes do not wait for it." + held.where());
					} else if (held.fGivenUp) {
						held.fGivenUp = false;
						Activator.getDefault().getLogger(getClass()).info("The work under the cluster lock '" + e.getKey() +
								"' on workspace '" + fWorkspaceName + "' is moving again.");
					}

					int kept = Update.newBuilder(connection)
							.setStatement("UPDATE jcr_cluster_locks SET lock_expires = {{expires}}" +
									" WHERE lock_name = {{name}} AND owner_id = {{owner}}")
							.setVariable("expires", expires)
							.setVariable("name", e.getKey())
							.setVariable("owner", fNodeId)
							.build().execute();
					// Gone: it ran out (this node could not reach the database,
					// or gave it up), and another node may hold it by now.
					// Taking it back would put two nodes under one lease.
					if (kept == 0 && fHeldLeases.remove(e.getKey(), held)) {
						Activator.getDefault().getLogger(getClass()).warn("The cluster lock '" + e.getKey() +
								"' on workspace '" + fWorkspaceName + "' is no longer held by this node," +
								" while the work under it is still going on.");
					}
				}
				connection.commit();
			} catch (Throwable ex) {
				try {
					connection.rollback();
				} catch (Throwable ignore) {}
				throw ex;
			}
		} catch (Throwable ex) {
			Activator.getDefault().getLogger(getClass())
					.error("An error occurred while extending the cluster locks.", ex);
		}
	}

	private void beat() {
		try (Connection connection = fConnections.getConnection()) {
			try {
				long now = System.currentTimeMillis();
				// Where this node accepts cluster connections; null when it does
				// not listen, so the other nodes do not try to connect.
				String address = (fTransport == null) ? null : fTransport.getAdvertisedAddress();

				int updated = Update.newBuilder(connection)
						.setStatement("UPDATE jcr_cluster_nodes SET last_heartbeat = {{now}},"
								+ " transport_address = {{address}} WHERE node_id = {{nodeId}}")
						.setVariable("now", now)
						.setVariable("address", address)
						.setVariable("nodeId", fNodeId)
						.build().execute();
				if (updated == 0) {
					Update.newBuilder(connection)
							.setStatement("INSERT INTO jcr_cluster_nodes"
									+ " (node_id, host_name, node_started, last_heartbeat, transport_address)"
									+ " VALUES ({{nodeId}}, {{hostName}}, {{now}}, {{now}}, {{address}})")
							.setVariable("nodeId", fNodeId)
							.setVariable("hostName", getHostName())
							.setVariable("now", now)
							.setVariable("address", address)
							.build().execute();
				}

				connection.commit();
			} catch (Throwable ex) {
				try {
					connection.rollback();
				} catch (Throwable ignore) {}
				throw ex;
			}
		} catch (Throwable ex) {
			Activator.getDefault().getLogger(getClass())
					.error("An error occurred while updating the cluster heartbeat.", ex);
		}
	}

	private String getHostName() {
		try {
			return InetAddress.getLocalHost().getHostName();
		} catch (Throwable ignore) {
			return null;
		}
	}

	@Override
	public synchronized void close() throws IOException {
		if (fCloseRequested) {
			return;
		}

		fCloseRequested = true;
		synchronized (fLock) {
			fLock.notifyAll();
		}
		if (fThread != null) {
			try {
				fThread.interrupt();
				fThread.join(10000);
			} catch (InterruptedException ignore) {}
			fThread = null;

			try (Connection connection = fConnections.getConnection()) {
				try {
					Update.newBuilder(connection)
							.setStatement("DELETE FROM jcr_cluster_nodes WHERE node_id = {{nodeId}}")
							.setVariable("nodeId", fNodeId)
							.build().execute();
					connection.commit();
				} catch (Throwable ex) {
					try {
						connection.rollback();
					} catch (Throwable ignore) {}
					throw ex;
				}
			} catch (Throwable ex) {
				Activator.getDefault().getLogger(getClass())
						.warn("An error occurred while deregistering the cluster node.", ex);
			}
		}
	}

	private class HeartbeatTask implements Runnable {
		private final Set<String> fStaleReported = new HashSet<>();

		@Override
		public void run() {
			while (!fCloseRequested) {
				if (Thread.interrupted()) {
					fCloseRequested = true;
					break;
				}
				synchronized (fLock) {
					try {
						fLock.wait(HEARTBEAT_INTERVAL_MILLIS);
					} catch (InterruptedException ignore) {}
				}

				if (fCloseRequested) {
					continue;
				}

				beat();
				keepLeases();
				checkMembers();
			}
		}

		/**
		 * Warns when another member's heartbeat goes stale (it crashed, lost
		 * its database connection, or was partitioned away) and reports its
		 * recovery — once per transition, not per check.
		 */
		private void checkMembers() {
			try {
				Set<String> stale = new HashSet<>();
				Set<String> present = new HashSet<>();
				for (ClusterCoordinator.Member member : listMembers()) {
					if (member.getNodeId().equals(fNodeId)) {
						continue;
					}
					present.add(member.getNodeId());
					if (!member.isAlive()) {
						stale.add(member.getNodeId());
						if (fStaleReported.add(member.getNodeId())) {
							Activator.getDefault().getLogger(ClusterController.class)
									.warn("Cluster node '" + member.getNodeId() + "' on workspace '" + fWorkspaceName
											+ "' has not sent a heartbeat for "
											+ ((System.currentTimeMillis() - member.getLastHeartbeat()) / 1000)
											+ " seconds and is presumed dead.");
						}
					}
				}
				for (String nodeId : new HashSet<>(fStaleReported)) {
					if (stale.contains(nodeId)) {
						continue;
					}
					fStaleReported.remove(nodeId);
					// A node that deregistered (clean shutdown) just leaves;
					// only a node that is present again has recovered.
					if (present.contains(nodeId)) {
						Activator.getDefault().getLogger(ClusterController.class)
								.info("Cluster node '" + nodeId + "' on workspace '" + fWorkspaceName
										+ "' is sending heartbeats again.");
					}
				}
			} catch (Throwable ex) {
				Activator.getDefault().getLogger(ClusterController.class)
						.error("An error occurred while checking the cluster members.", ex);
			}
		}
	}

}
