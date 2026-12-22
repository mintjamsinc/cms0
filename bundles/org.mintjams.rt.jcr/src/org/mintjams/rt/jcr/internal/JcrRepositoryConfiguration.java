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

package org.mintjams.rt.jcr.internal;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import javax.jcr.Credentials;
import javax.jcr.RepositoryException;

import org.mintjams.jcr.security.ServiceCredentials;
import org.mintjams.jcr.util.ExpressionContext;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.io.IOs;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;
import org.mintjams.tools.osgi.Properties;
import org.osgi.framework.BundleContext;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

public class JcrRepositoryConfiguration implements Adaptable {

	private final Properties fProperties;
	private Map<String, Object> fConfig;

	private JcrRepositoryConfiguration(Properties properties) {
		fProperties = properties;
	}

	public static JcrRepositoryConfiguration create(Properties properties) {
		return new JcrRepositoryConfiguration(properties);
	}

	public JcrRepositoryConfiguration load() throws IOException {
		Path etcPath = getEtcPath();
		if (!Files.exists(etcPath)) {
			Files.createDirectories(etcPath);
		}
		placeSeedConfiguration();
		Path repositoryPath = etcPath.resolve("repository.yml");
		if (!Files.exists(repositoryPath)) {
			try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(repositoryPath))) {
				try (InputStream in = getClass().getResourceAsStream("repository.yml")) {
					IOs.copy(in, out);
				}
			}
		}

		try (InputStream in = new BufferedInputStream(Files.newInputStream(repositoryPath))) {
			fConfig = (Map<String, Object>) new Load(LoadSettings.builder().build()).loadFromInputStream(in);
		}

		return this;
	}

	public Path getRepositoryPath() {
		BundleContext bc = Activator.getDefault().getBundleContext();
		return Path.of(Strings.defaultIfEmpty(bc.getProperty("org.mintjams.jcr.repository.rootdir"), "repository")).normalize();
	}

	public Path getWorkspaceRootPath() {
		return getRepositoryPath().resolve("workspaces").normalize();
	}

	public Path getSystemWorkspacePath() {
		return getWorkspaceRootPath().resolve(JcrWorkspaceProvider.SYSTEM_WORKSPACE_NAME).normalize();
	}

	public Path getEtcPath() {
		return getRepositoryPath().resolve("etc").normalize();
	}

	/**
	 * Returns this node's local directory: the root of the data that belongs
	 * to this node alone and can be rebuilt when lost — the temporary
	 * directory and the search indexes. It is the counterpart of the
	 * repository directory, which holds the data to keep (and, in a cluster,
	 * the data every node shares). Resolved from the framework property
	 * {@code org.mintjams.jcr.repository.localdir}; defaults to
	 * {@code repository-local} under the working directory, next to the
	 * default repository directory, {@code felix-cache} and the logs. Like the
	 * node id it differs per node and never comes from the shared
	 * configuration, and it must not be on storage another node uses.
	 */
	public Path getLocalPath() {
		String value = getNodeSetting("org.mintjams.jcr.repository.localdir");
		return Path.of(Strings.defaultIfEmpty(value, "repository-local")).normalize();
	}

	/**
	 * Returns the directory of this node's own data of a workspace, under the
	 * local directory.
	 */
	public Path getLocalWorkspacePath(String workspaceName) {
		return getLocalPath().resolve("workspaces").resolve(workspaceName).normalize();
	}

	/**
	 * Returns this node's temporary directory. The directory is wiped on
	 * startup and must therefore never be shared between nodes: it is
	 * {@code tmp} under the local directory, and the framework property
	 * {@code org.mintjams.jcr.repository.tmpdir} can redirect it (e.g. to a
	 * tmpfs).
	 */
	public Path getTmpPath() {
		BundleContext bc = Activator.getDefault().getBundleContext();
		String configured = bc.getProperty("org.mintjams.jcr.repository.tmpdir");
		if (Strings.isNotEmpty(configured)) {
			return Path.of(configured.trim()).normalize();
		}
		return getLocalPath().resolve("tmp").normalize();
	}

	/**
	 * Returns the workspace used when a login does not specify one. Resolved
	 * from the framework property {@code org.mintjams.jcr.workspace.default}
	 * first, then {@code repository.yml#defaultWorkspace}; the system
	 * workspace is the default so existing deployments keep behaving exactly
	 * as before this property was introduced. Once content lives in its own
	 * workspaces, point this at the content workspace so unqualified logins
	 * no longer land in the identity store.
	 */
	public String getDefaultWorkspaceName() {
		BundleContext bc = Activator.getDefault().getBundleContext();
		String value = bc.getProperty("org.mintjams.jcr.workspace.default");
		if (Strings.isNotEmpty(value)) {
			return value.trim();
		}

		try {
			String configured = ExpressionContext.create().setVariable("config", fConfig)
					.defaultString("config.defaultWorkspace", null);
			if (Strings.isNotEmpty(configured)) {
				return configured.trim();
			}
		} catch (Throwable ignore) {}
		return JcrWorkspaceProvider.SYSTEM_WORKSPACE_NAME;
	}

	/**
	 * How many sessions a workspace keeps open at once, configured via
	 * {@code org.mintjams.jcr.workspace.maxSessions}: 32 by default and at the
	 * least. Every session holds a database connection, so the default is one
	 * that a database server with its own defaults (PostgreSQL: 100
	 * connections) can serve.
	 */
	public int getMaxSessions() {
		BundleContext bc = Activator.getDefault().getBundleContext();
		int value = Integer.parseInt(Strings.defaultIfEmpty(bc.getProperty("org.mintjams.jcr.workspace.maxSessions"), "32"));
		if (value < 32) {
			value = 32;
		}
		return value;
	}

	/**
	 * The database connections a workspace has beyond one for each session: for
	 * the work that takes a connection without a session, often while the
	 * thread holds a session already (reading the access control entries, the
	 * cluster's leases and heartbeat). Because sessions cannot use them up, that
	 * work goes on when all sessions are open.
	 */
	public static final int DIRECT_CONNECTIONS = 4;

	/** The most database connections the pool of one workspace opens. */
	public int getMaxConnections() {
		return getMaxSessions() + DIRECT_CONNECTIONS;
	}

	/**
	 * The number of session depths told apart (see
	 * {@link org.mintjams.jcr.SessionFamily}): 0 to 3. A deeper session counts
	 * as depth 3.
	 */
	public static final int SESSION_DEPTHS = 4;

	/**
	 * How many of a workspace's {@link #getMaxSessions()} places a session of
	 * the given depth must leave free: {@code (3 - depth) * r}, where {@code r}
	 * is a sixteenth of {@code maxSessions} and at least 1. A session opens only
	 * while fewer than {@code maxSessions - reserve} sessions are open. The
	 * reserve shrinks with depth and is 0 at the deepest, so the deepest family
	 * waiting can always open its session: a full workspace never leaves every
	 * family that holds a session waiting for another.
	 */
	public int getSessionReserve(int depth) {
		int d = Math.min(Math.max(depth, 0), SESSION_DEPTHS - 1);
		int r = Math.max(1, getMaxSessions() / 16);
		return (SESSION_DEPTHS - 1 - d) * r;
	}

	/**
	 * Returns the number of worker threads used to rebuild a workspace's search
	 * index from scratch on startup (when its index directory is missing),
	 * configured via {@code org.mintjams.jcr.searchindex.rebuildThreads}.
	 * <p>
	 * A from-scratch rebuild extracts the full text of every document (Tika),
	 * which is CPU/IO bound and embarrassingly parallel, so the default is one
	 * worker per available processor. Each worker holds its own JCR session for
	 * the duration of the rebuild, so the value is capped below the places a
	 * workspace's first sessions may take ({@link #getMaxSessions()} less
	 * {@link #getSessionReserve(int)} for depth 0) to leave headroom for
	 * the traversal producer <em>and</em> the workspace's other startup-time
	 * threads (the journal observer, workspace cleaner, garbage collector,
	 * orphan monitor, and - under clustering - the remote poller), each of which
	 * may take a session concurrently; without that headroom a worker could block
	 * on {@code createSession} and time out, failing the rebuild. Set it to
	 * {@code 1} to force the historical single-threaded rebuild.
	 */
	public int getSearchIndexRebuildThreads() {
		BundleContext bc = Activator.getDefault().getBundleContext();
		int value;
		String configured = bc.getProperty("org.mintjams.jcr.searchindex.rebuildThreads");
		if (Strings.isNotEmpty(configured)) {
			value = Integer.parseInt(configured.trim());
		} else {
			value = Runtime.getRuntime().availableProcessors();
		}
		if (value < 1) {
			value = 1;
		}
		// Reserve slots for the traversal producer plus the handful of other
		// per-workspace startup threads that each briefly take a session, so the
		// worker pool can never starve them (or itself) into a login timeout.
		int reserved = 6;
		int cap = Math.max(1, getMaxSessions() - getSessionReserve(0) - reserved);
		if (value > cap) {
			value = cap;
		}
		return value;
	}

	/**
	 * Returns how often, in milliseconds, each node polls the cluster journal to
	 * invalidate its caches for changes committed on <em>other</em> nodes — i.e.
	 * the cross-node read-after-write window. A local commit already invalidates
	 * the committing node's own caches synchronously; this only governs how
	 * quickly other nodes notice. Lower values tighten cross-node visibility at
	 * the cost of more (cheap, indexed) polling queries. Configured via
	 * {@code org.mintjams.jcr.cluster.pollIntervalMillis}; defaults to sub-second.
	 * Single-node deployments are unaffected (the consumer only runs under
	 * clustering).
	 */
	public long getClusterPollIntervalMillis() {
		BundleContext bc = Activator.getDefault().getBundleContext();
		long value = Long.parseLong(
				Strings.defaultIfEmpty(bc.getProperty("org.mintjams.jcr.cluster.pollIntervalMillis"), "500"));
		if (value < 50) {
			value = 50;
		}
		return value;
	}

	/**
	 * Returns the upper bound, in milliseconds, of the <em>adaptive</em>
	 * cluster-journal poll interval. While a node keeps finding remote commits it
	 * polls at the floor ({@link #getClusterPollIntervalMillis()}); while it finds
	 * none it backs the interval off geometrically toward this ceiling so a quiet
	 * cluster costs little, and the next remote commit it sees snaps the cadence
	 * straight back to the floor. Raise it to make an idle cluster cheaper (at the
	 * cost of a longer first-event latency after a quiet period); set it equal to
	 * the floor to disable the back-off and poll at a fixed rate. Configured via
	 * {@code org.mintjams.jcr.cluster.pollMaxIntervalMillis}; defaults to the
	 * historical fixed cadence and is never less than the floor.
	 */
	public long getClusterPollMaxIntervalMillis() {
		BundleContext bc = Activator.getDefault().getBundleContext();
		long value = Long.parseLong(
				Strings.defaultIfEmpty(bc.getProperty("org.mintjams.jcr.cluster.pollMaxIntervalMillis"), "2000"));
		long floor = getClusterPollIntervalMillis();
		if (value < floor) {
			value = floor;
		}
		return value;
	}

	/** Fraction of the JVM max heap used for the page cache when unconfigured. */
	private static final int DEFAULT_CACHE_HEAP_PERCENT = 15;

	/** Lower bound for the heap-derived default cache size, in MB. */
	private static final int MIN_DEFAULT_CACHE_SIZE_MB = 16;

	/** Upper bound (historical ceiling) for the heap-derived default, in MB. */
	private static final int MAX_DEFAULT_CACHE_SIZE_MB = 256;

	/**
	 * Returns the target size of the workspace database page cache, in
	 * <strong>megabytes</strong> ({@code org.mintjams.jcr.workspace.cacheSizeMB}).
	 * <p>
	 * When the property is not set the default is derived from the JVM max heap
	 * ({@code -Xmx}): {@value #DEFAULT_CACHE_HEAP_PERCENT}% of the heap, clamped
	 * to [{@value #MIN_DEFAULT_CACHE_SIZE_MB}, {@value #MAX_DEFAULT_CACHE_SIZE_MB}]
	 * MB. A fixed default sized near the heap (e.g. 256 MB on a 512 MB heap) let
	 * the first compaction after a bulk delete fill the heap and OOM the MVStore
	 * background writer in {@code rewriteChunks}; scaling with the heap keeps the
	 * cache a safe fraction of available memory on small deployments while still
	 * reaching the historical ceiling on large ones.
	 * <p>
	 * Operators configure the cache in MB; each backend boundary converts to
	 * the unit it expects (for example H2's {@code CACHE_SIZE}, which is in KB).
	 * Keeping the operator-facing unit fixed at MB avoids the byte/KB confusion
	 * that previously sized the cache ~1000x too large and exhausted the heap.
	 * <p>
	 * For backward compatibility the deprecated byte-valued property
	 * {@code org.mintjams.jcr.workspace.cacheSize} is still honoured when the MB
	 * property is not set; its value is converted from bytes to MB and a warning
	 * is logged. The MB property takes precedence when both are set.
	 */
	public int getCacheSizeMB() {
		BundleContext bc = Activator.getDefault().getBundleContext();
		int value;
		String configured = bc.getProperty("org.mintjams.jcr.workspace.cacheSizeMB");
		if (Strings.isNotEmpty(configured)) {
			value = Integer.parseInt(configured.trim());
		} else {
			String legacyBytes = bc.getProperty("org.mintjams.jcr.workspace.cacheSize");
			if (Strings.isNotEmpty(legacyBytes)) {
				value = (int) Math.min(Long.parseLong(legacyBytes.trim()) / (1024L * 1024L), Integer.MAX_VALUE);
				Activator.getDefault().getLogger(getClass()).warn(
						"Property 'org.mintjams.jcr.workspace.cacheSize' (bytes) is deprecated; "
						+ "use 'org.mintjams.jcr.workspace.cacheSizeMB' (megabytes) instead.");
			} else {
				// No explicit configuration: scale the default with the JVM max
				// heap (-Xmx) instead of using a fixed size. A fixed default near
				// the heap (256 MB on a 512 MB heap) let a compaction's
				// rewriteChunks exhaust the heap and OOM the background writer.
				long maxHeapMB = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
				long scaled = maxHeapMB * DEFAULT_CACHE_HEAP_PERCENT / 100L;
				value = (int) Math.min(Math.max(scaled, MIN_DEFAULT_CACHE_SIZE_MB), MAX_DEFAULT_CACHE_SIZE_MB);
			}
		}
		// Clamp to a sane floor so caching is never effectively disabled.
		if (value < 1) {
			value = 1;
		}
		return value;
	}

	public int getNodeCacheSize() {
		BundleContext bc = Activator.getDefault().getBundleContext();
		int cacheSize = Integer.parseInt(Strings.defaultIfEmpty(bc.getProperty("org.mintjams.jcr.session.nodeCacheSize"), "64"));
		int value = cacheSize;
		try {
			value = BigDecimal.valueOf(Runtime.getRuntime().freeMemory())
					.multiply(BigDecimal.valueOf(0.2))
					.divide(BigDecimal.valueOf(1048576)).intValue();
		} catch (Throwable ignore) {}
		if (value < 8) {
			value = 8;
		}
		if (value > cacheSize) {
			value = cacheSize;
		}
		return value;
	}

	public int getWorkspaceNodeCacheSize() {
		BundleContext bc = Activator.getDefault().getBundleContext();
		int value = Integer.parseInt(
				Strings.defaultIfEmpty(bc.getProperty("org.mintjams.jcr.workspace.nodeCacheSize"), "8192"));
		if (value < 64) {
			value = 64;
		}
		return value;
	}

	/** Fraction of the JVM max heap one workspace's node cache may hold when unconfigured. */
	private static final int DEFAULT_NODE_CACHE_HEAP_PERCENT = 5;

	/** Lower bound for the heap-derived default node cache memory, in MB. */
	private static final int MIN_DEFAULT_NODE_CACHE_MEMORY_MB = 8;

	/** Upper bound for the heap-derived default node cache memory, in MB. */
	private static final int MAX_DEFAULT_NODE_CACHE_MEMORY_MB = 128;

	/**
	 * Returns the memory budget of one workspace's node cache, in
	 * <strong>megabytes</strong> ({@code org.mintjams.jcr.workspace.nodeCacheMemoryMB}).
	 * <p>
	 * {@link #getWorkspaceNodeCacheSize()} bounds the cache by entry count only; with
	 * nodes carrying large property sets the default 8192 entries reached ~117 MB of
	 * retained heap <em>per workspace</em> and drove the process into OOM. The byte
	 * budget bounds what the entry count cannot. When the property is not set the
	 * default is derived from the JVM max heap ({@code -Xmx}):
	 * {@value #DEFAULT_NODE_CACHE_HEAP_PERCENT}% of the heap, clamped to
	 * [{@value #MIN_DEFAULT_NODE_CACHE_MEMORY_MB}, {@value #MAX_DEFAULT_NODE_CACHE_MEMORY_MB}] MB,
	 * following the same pattern as {@link #getCacheSizeMB()}.
	 */
	public int getWorkspaceNodeCacheMemoryMB() {
		BundleContext bc = Activator.getDefault().getBundleContext();
		int value;
		String configured = bc.getProperty("org.mintjams.jcr.workspace.nodeCacheMemoryMB");
		if (Strings.isNotEmpty(configured)) {
			value = Integer.parseInt(configured.trim());
		} else {
			long maxHeapMB = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
			long scaled = maxHeapMB * DEFAULT_NODE_CACHE_HEAP_PERCENT / 100L;
			value = (int) Math.min(Math.max(scaled, MIN_DEFAULT_NODE_CACHE_MEMORY_MB),
					MAX_DEFAULT_NODE_CACHE_MEMORY_MB);
		}
		// Clamp to a sane floor so caching is never effectively disabled.
		if (value < 1) {
			value = 1;
		}
		return value;
	}

	public int getAccessControlStoreWarningThreshold() {
		BundleContext bc = Activator.getDefault().getBundleContext();
		return Integer.parseInt(Strings.defaultIfEmpty(
				bc.getProperty("org.mintjams.jcr.workspace.accessControlStoreWarningThreshold"), "100000"));
	}

	/**
	 * Returns whether this repository runs as part of a cluster of nodes
	 * sharing the same workspace databases and blob storage. Resolved from
	 * the framework property {@code org.mintjams.jcr.cluster.enabled} first,
	 * then {@code repository.yml#cluster.enabled}; standalone is the default.
	 */
	public boolean isClusterEnabled() {
		BundleContext bc = Activator.getDefault().getBundleContext();
		String value = bc.getProperty("org.mintjams.jcr.cluster.enabled");
		if (Strings.isNotEmpty(value)) {
			return Boolean.parseBoolean(value.trim());
		}

		try {
			return ExpressionContext.create().setVariable("config", fConfig).getBoolean("config.cluster.enabled", false);
		} catch (Throwable ignore) {}
		return false;
	}

	private String fClusterNodeId;

	/**
	 * Returns the identifier under which this node appears in the cluster.
	 * Resolved from the framework property
	 * {@code org.mintjams.jcr.cluster.nodeId}, or {@code repository.yml#cluster.nodeId};
	 * when none of these is set, the host name is used, with a random
	 * identifier as the last resort. The identifier must be unique per node;
	 * give every node an explicit identifier when host names are not unique.
	 */
	public synchronized String getClusterNodeId() {
		if (fClusterNodeId != null) {
			return fClusterNodeId;
		}

		String value = getNodeSetting("org.mintjams.jcr.cluster.nodeId");
		if (Strings.isEmpty(value)) {
			try {
				value = ExpressionContext.create().setVariable("config", fConfig).defaultString("config.cluster.nodeId", null);
			} catch (Throwable ignore) {}
		}
		if (Strings.isEmpty(value)) {
			try {
				value = java.net.InetAddress.getLocalHost().getHostName();
			} catch (Throwable ignore) {}
		}
		if (Strings.isEmpty(value)) {
			value = java.util.UUID.randomUUID().toString();
		}

		fClusterNodeId = value.trim();
		return fClusterNodeId;
	}

	/** The port of the cluster connections when none is configured. */
	public static final int DEFAULT_CLUSTER_PORT = 9080;

	/**
	 * Returns the port on which this node accepts connections from the other
	 * cluster nodes. Resolved from the framework property
	 * {@code org.mintjams.jcr.cluster.port}; defaults to {@value #DEFAULT_CLUSTER_PORT}.
	 * Give each node on the same host its own port.
	 */
	public int getClusterPort() {
		String value = getNodeSetting("org.mintjams.jcr.cluster.port");
		if (Strings.isEmpty(value)) {
			return DEFAULT_CLUSTER_PORT;
		}
		return Integer.parseInt(value);
	}

	/**
	 * Returns the address of the interface on which this node accepts
	 * connections from the other cluster nodes — the management network's —
	 * or {@code null} when none is configured. Resolved from the framework
	 * property {@code org.mintjams.jcr.cluster.bindAddress}.
	 */
	public String getClusterBindAddress() {
		return getNodeSetting("org.mintjams.jcr.cluster.bindAddress");
	}

	/**
	 * Returns the address ({@code host} or {@code host:port}) under which the
	 * other nodes reach this one, or {@code null} when none is configured.
	 * Resolved from the framework property
	 * {@code org.mintjams.jcr.cluster.advertiseAddress}. Like the node id, it
	 * differs per node and never comes from the shared configuration.
	 */
	public String getClusterAdvertiseAddress() {
		return getNodeSetting("org.mintjams.jcr.cluster.advertiseAddress");
	}

	/**
	 * Returns the file holding the key that signs the frames between the
	 * cluster nodes. Resolved from the framework property
	 * {@code org.mintjams.jcr.cluster.secretKeyPath}; defaults to
	 * {@code <repository>/etc/cluster-secret.key}, which every node shares
	 * when the repository directory is on shared storage. The name the file
	 * had before, {@code cluster-secret-key.yml}, is still read when it is
	 * the one that exists, with a warning that asks for the rename: the
	 * {@code .key} ending lets a backup leave every key out with
	 * {@code etc/*.key}.
	 */
	public Path getClusterSecretKeyPath() {
		String value = getNodeSetting("org.mintjams.jcr.cluster.secretKeyPath");
		if (Strings.isNotEmpty(value)) {
			return Path.of(value).normalize();
		}
		Path current = getEtcPath().resolve(CLUSTER_SECRET_KEY_FILE_NAME).normalize();
		if (Files.exists(current)) {
			return current;
		}
		Path renamed = getEtcPath().resolve(LEGACY_CLUSTER_SECRET_KEY_FILE_NAME).normalize();
		if (Files.exists(renamed)) {
			if (fWarnedAboutClusterKeyName.compareAndSet(false, true)) {
				Activator.getDefault().getLogger(getClass()).warn("The cluster key is " + renamed.toAbsolutePath()
						+ ". Rename it to " + CLUSTER_SECRET_KEY_FILE_NAME
						+ " so that a backup can leave every key out with etc/*.key.");
			}
			return renamed;
		}
		return current;
	}

	/** The file name of the cluster key under {@code <repository>/etc}. */
	public static final String CLUSTER_SECRET_KEY_FILE_NAME = "cluster-secret.key";

	/** The name the cluster key file had before it became a {@code .key}. */
	public static final String LEGACY_CLUSTER_SECRET_KEY_FILE_NAME = "cluster-secret-key.yml";

	private static final java.util.concurrent.atomic.AtomicBoolean fWarnedAboutClusterKeyName = new java.util.concurrent.atomic.AtomicBoolean();

	private String getNodeSetting(String propertyName) {
		BundleContext bc = Activator.getDefault().getBundleContext();
		String value = bc.getProperty(propertyName);
		if (Strings.isEmpty(value) || value.trim().isEmpty()) {
			return null;
		}
		return value.trim();
	}

	public void validate() {
		Path repositoryPath = getRepositoryPath();
		if (Files.exists(repositoryPath)) {
			if (!Files.isDirectory(repositoryPath)) {
				throw new IllegalStateException("Path is not a directory: " + repositoryPath.toString());
			}
		}

		// Settings that only work together: refuse to start rather than run
		// a node that silently behaves otherwise than configured.
		String clusterEnabled = getNodeSetting(CLUSTER_ENABLED_PROPERTY);
		if (clusterEnabled != null && !"true".equalsIgnoreCase(clusterEnabled)
				&& !"false".equalsIgnoreCase(clusterEnabled)) {
			throw new IllegalStateException(CLUSTER_ENABLED_PROPERTY + " must be true or false (got \""
					+ clusterEnabled + "\").");
		}
		if (isClusterEnabled()) {
			if (!"true".equalsIgnoreCase(getNodeSetting(SESSION_STORE_REQUIRE_PROPERTY))) {
				throw new IllegalStateException("Clustering is on, but " + SESSION_STORE_REQUIRE_PROPERTY
						+ " is not true: each node would keep its own HTTP sessions, and a user would be"
						+ " signed out whenever a request reaches another node. Set "
						+ SESSION_STORE_REQUIRE_PROPERTY + "=true in conf/config.properties.");
			}
			String advertise = getClusterAdvertiseAddress();
			if (advertise != null && isLoopback(advertise)) {
				Activator.getDefault().getLogger(getClass()).warn("org.mintjams.jcr.cluster.advertiseAddress is "
						+ advertise + ", a loopback address: only nodes on this host can reach this node.");
			}
		}
	}

	/** The framework property that turns clustering on, the switch of the seed's configuration as well. */
	public static final String CLUSTER_ENABLED_PROPERTY = "org.mintjams.jcr.cluster.enabled";

	/** The framework property of the HTTP service that makes Jetty wait for the cluster's session store. */
	public static final String SESSION_STORE_REQUIRE_PROPERTY = "org.apache.felix.http.session.store.require";

	/** The framework property naming the seed directory (see the CMS's SeedDeployer). */
	public static final String SEED_PATH_PROPERTY = "mintjams.cms.seed.path";

	private static boolean isLoopback(String address) {
		String host = address.trim();
		if (host.startsWith("[")) {
			int end = host.indexOf(']');
			host = (end > 0) ? host.substring(1, end) : host;
		} else if (host.indexOf(':') == host.lastIndexOf(':') && host.indexOf(':') > 0) {
			host = host.substring(0, host.indexOf(':'));
		}
		return host.equalsIgnoreCase("localhost") || host.startsWith("127.") || host.equals("::1");
	}

	/**
	 * Places the configuration files of the seed ({@code <seed>/config}) that
	 * the repository does not have yet: those of the clustered or the
	 * standalone deployment, as {@value #CLUSTER_ENABLED_PROPERTY} says, then
	 * the common ones. A file that exists is never replaced, so an operator's
	 * edits — or files placed before the first start, such as
	 * {@code etc/secrets.yml} or a {@code jcr.yml} of their own — are kept.
	 * Nothing happens without a seed ({@value #SEED_PATH_PROPERTY}).
	 */
	private void placeSeedConfiguration() throws IOException {
		String seed = getNodeSetting(SEED_PATH_PROPERTY);
		if (seed == null) {
			return;
		}
		Path configPath = Path.of(seed).resolve("config").normalize();
		if (!Files.isDirectory(configPath)) {
			return;
		}

		// The variant goes first so that it wins over a common file of the same path.
		String variant = "true".equalsIgnoreCase(getNodeSetting(CLUSTER_ENABLED_PROPERTY)) ? "cluster" : "standalone";
		placeMissingFiles(configPath.resolve(variant), getRepositoryPath());
		placeMissingFiles(configPath.resolve("common"), getRepositoryPath());
	}

	private static void placeMissingFiles(Path sourcePath, Path targetPath) throws IOException {
		if (!Files.isDirectory(sourcePath)) {
			return;
		}
		List<Path> files;
		try (java.util.stream.Stream<Path> stream = Files.walk(sourcePath)) {
			files = stream.filter(Files::isRegularFile).toList();
		}
		for (Path file : files) {
			Path target = targetPath.resolve(sourcePath.relativize(file).toString()).normalize();
			if (Files.exists(target)) {
				continue;
			}
			Files.createDirectories(target.getParent());
			try {
				Files.copy(file, target);
			} catch (java.nio.file.FileAlreadyExistsException ignore) {
				// Another node placed it in the meantime.
			}
		}
	}

	public JcrRepository createRepository() throws IOException {
		return JcrRepository.create(this);
	}

	private List<String> fServiceCredentials = null;
	@SuppressWarnings("unchecked")
	public boolean isServiceCredentials(Credentials credentials) throws RepositoryException {
		if (!(credentials instanceof ServiceCredentials)) {
			return false;
		}

		try {
			if (fServiceCredentials == null) {
				ExpressionContext el = ExpressionContext.create().setVariable("config", fConfig);
				fServiceCredentials = (List<String>) el.evaluate("config.security.serviceCredentials");
				if (fServiceCredentials == null) {
					Activator.getDefault().getLogger(getClass())
							.warn("repository.yml has no security.serviceCredentials entries;"
									+ " all service logins will be rejected.");
					fServiceCredentials = Collections.emptyList();
				}
			}

			for (String name : fServiceCredentials) {
				if (Strings.isEmpty(name)) {
					continue;
				}
				name = name.trim();
				if (name.equals("*")) {
					return true;
				}
				if (name.endsWith("*") && credentials.getClass().getName().startsWith(name.substring(0, name.length() - 1))) {
					return true;
				}
				if (credentials.getClass().getName().equals(name)) {
					return true;
				}
			}
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
		return false;
	}

	private List<String> fPrincipalProviderServices = null;
	@SuppressWarnings("unchecked")
	public List<String> getPrincipalProviderServices() throws RepositoryException {
		try {
			if (fPrincipalProviderServices == null) {
				ExpressionContext el = ExpressionContext.create().setVariable("config", fConfig);
				fPrincipalProviderServices = (List<String>) el.evaluate("config.security.principalProviders");
				if (fPrincipalProviderServices == null) {
					fPrincipalProviderServices = Collections.emptyList();
				}
			}
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
		return Collections.unmodifiableList(fPrincipalProviderServices);
	}

	private List<String> fIdentityProviderServices = null;
	@SuppressWarnings("unchecked")
	public List<String> getIdentityProviderServices() throws RepositoryException {
		try {
			if (fIdentityProviderServices == null) {
				ExpressionContext el = ExpressionContext.create().setVariable("config", fConfig);
				fIdentityProviderServices = (List<String>) el.evaluate("config.security.identityProviders");
				if (fIdentityProviderServices == null) {
					fIdentityProviderServices = Collections.emptyList();
				}
			}
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
		return Collections.unmodifiableList(fIdentityProviderServices);
	}

	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		return null;
	}

}
