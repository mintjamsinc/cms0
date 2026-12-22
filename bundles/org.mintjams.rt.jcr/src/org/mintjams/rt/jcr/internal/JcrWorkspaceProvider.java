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

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

import javax.jcr.LoginException;
import javax.jcr.PathNotFoundException;
import javax.jcr.PropertyType;
import javax.jcr.RepositoryException;
import javax.xml.namespace.QName;

import org.mintjams.jcr.JcrPath;
import org.mintjams.jcr.SessionFamily;
import org.mintjams.jcr.search.SearchIndexRebuilder;
import org.mintjams.jcr.security.AdminPrincipal;
import org.mintjams.jcr.security.EveryonePrincipal;
import org.mintjams.jcr.security.GroupPrincipal;
import org.mintjams.jcr.security.LoginTimedOutException;
import org.mintjams.jcr.security.PrincipalIds;
import org.mintjams.jcr.security.RolePrincipal;
import org.mintjams.jcr.security.UserPrincipal;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.jcr.internal.blob.BlobStore;
import org.mintjams.rt.jcr.internal.blob.BlobStores;
import org.mintjams.rt.jcr.internal.cluster.ClusterController;
import org.mintjams.rt.jcr.internal.cluster.ClusterJournal;
import org.mintjams.rt.jcr.internal.nodetype.JcrNodeType;
import org.mintjams.rt.jcr.internal.observation.JournalObserver;
import org.mintjams.rt.jcr.internal.security.JcrAccessControlEntry;
import org.mintjams.rt.jcr.internal.security.JcrAccessControlList;
import org.mintjams.rt.jcr.internal.security.JcrAccessControlManager;
import org.mintjams.rt.jcr.internal.security.ServicePrincipal;
import org.mintjams.rt.jcr.internal.security.SystemPrincipal;
import org.mintjams.rt.jcr.internal.sql.DatabaseDialect;
import org.mintjams.rt.jcr.internal.sql.Dialects;
import org.mintjams.rt.jcr.internal.sql.SimpleDriverDataSource;
import org.mintjams.searchindex.SearchIndex;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;
import org.mintjams.tools.collections.AdaptableMap;
import org.mintjams.tools.io.Closer;
import org.mintjams.tools.io.IOs;
import org.mintjams.tools.io.LockFile;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;
import org.mintjams.tools.sql.Query;
import org.mintjams.tools.sql.Update;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

public class JcrWorkspaceProvider implements Closeable, Adaptable {

	public static final String SYSTEM_WORKSPACE_NAME = "system";

	private final JcrWorkspaceProviderConfiguration fConfig;
	private final JcrRepository fRepository;
	private final Closer fCloser = Closer.create();
	private ConnectionPool fConnectionPool;
	private ClusterController fClusterController;
	private BlobStore fBlobStore;
	private AccessControlStore fAccessControlStore;
	private NodeCache fNodeCache;
	private SearchIndex fSearchIndex;
	private JournalObserver fJournalObserver;
	private SearchIndexRebuilder fSearchIndexRebuilder;
	private WorkspaceCleaner fWorkspaceCleaner;
	private WorkspaceOrphanMonitor fWorkspaceOrphanMonitor;
	private boolean fLive;
	private final List<JcrWorkspace> fActiveSessions = new ArrayList<>();
	/** Sessions being opened: places taken under {@link #fActiveSessions}, not in it yet. Guarded by it. */
	private int fOpeningSessions;
	/** Whether a session deeper than the last depth has been reported (once per workspace). */
	private volatile boolean fDeepSessionReported;

	private JcrWorkspaceProvider(String workspaceName, JcrRepository repository) {
		fConfig = new JcrWorkspaceProviderConfiguration(workspaceName);
		fRepository = repository;
	}

	public static JcrWorkspaceProvider create(String name, JcrRepository repository) {
		return new JcrWorkspaceProvider(name, repository);
	}

	public String getWorkspaceName() {
		return fConfig.getWorkspaceName();
	}

	public Path getWorkspacePath() {
		return fRepository.getConfiguration().getWorkspaceRootPath().resolve(getWorkspaceName()).normalize();
	}

	private Path getWorkspaceLockPath() {
		return getWorkspacePath().resolve(".lock").normalize();
	}

	public Path getJcrBinPath() {
		return getWorkspacePath().resolve("var/jcr/bin").normalize();
	}

	public Path getJcrDataPath() {
		return getWorkspacePath().resolve("var/jcr/data").normalize();
	}

	public Path getWorkspaceEtcPath() {
		return getWorkspacePath().resolve("etc").normalize();
	}

	/**
	 * Returns the directory holding this node's search index. The index is
	 * node-local data: it lives in {@code workspaces/<workspace>/search} under
	 * the node-local directory, never in the workspace directory (which the
	 * cluster nodes share), unless {@code jcr.yml#search.indexPath} points
	 * somewhere else explicitly.
	 */
	public Path getWorkspaceSearchPath() {
		Path configured = fConfig.getSearchIndexPath();
		if (configured != null) {
			return configured;
		}
		return fRepository.getConfiguration().getLocalWorkspacePath(getWorkspaceName()).resolve("search").normalize();
	}

	/**
	 * Returns where the search index was kept before node-local data had a
	 * root of its own: inside the workspace directory.
	 */
	private Path getLegacyWorkspaceSearchPath() {
		if (fRepository.getConfiguration().isClusterEnabled()) {
			return getWorkspacePath().resolve("var/search/nodes")
					.resolve(fRepository.getConfiguration().getClusterNodeId()).normalize();
		}
		return getWorkspacePath().resolve("var/search").normalize();
	}

	/**
	 * Returns the record of which workspace the search index was built for:
	 * the identifier of the workspace's root node, which is generated when
	 * the workspace's database is first populated. It tells a workspace that
	 * was deleted and created again under the same name (or a repository that
	 * was set up anew) from the one the node-local index belongs to.
	 */
	private Path getWorkspaceSearchIdentityPath() {
		return getWorkspaceSearchPath().resolve(".workspace-id").normalize();
	}

	/**
	 * Returns the marker that records that a from-scratch rebuild of the search
	 * index is in progress (or crashed before completing). The rebuild now
	 * defers its Lucene commit to a single commit at the end, so a rebuild that
	 * is killed or fails part way leaves the index directory present but empty
	 * or partial. Because the rebuild is gated on the directory merely existing,
	 * that incomplete index would otherwise be treated as "built" and never
	 * rebuilt. This marker is written before the rebuild starts and removed only
	 * after the final commit succeeds, so its presence on the next startup forces
	 * a rebuild. It lives inside the index directory so discarding that directory
	 * discards the marker too. Existing, fully-built indexes have no marker, so
	 * they are never rebuilt spuriously.
	 */
	public Path getWorkspaceSearchRebuildMarkerPath() {
		return getWorkspaceSearchPath().resolve(".rebuild-incomplete").normalize();
	}

	/**
	 * Writes the rebuild-incomplete marker before a from-scratch rebuild begins.
	 * Best-effort: a failure to write it only means a crash mid-rebuild would not
	 * be detected on the next startup (the historical behaviour), so it must not
	 * abort startup.
	 */
	private void markSearchIndexRebuildIncomplete() {
		try {
			Path marker = getWorkspaceSearchRebuildMarkerPath();
			Files.createDirectories(marker.getParent());
			if (!Files.exists(marker)) {
				Files.createFile(marker);
			}
		} catch (Throwable ex) {
			Activator.getDefault().getLogger(getClass())
					.warn("Could not write the search index rebuild marker.", ex);
		}
	}

	/**
	 * Removes the rebuild-incomplete marker after the rebuild's final commit has
	 * succeeded. Best-effort: if the marker cannot be removed the only cost is a
	 * redundant rebuild on the next startup.
	 */
	private void markSearchIndexRebuildComplete() {
		try {
			Files.deleteIfExists(getWorkspaceSearchRebuildMarkerPath());
		} catch (Throwable ex) {
			Activator.getDefault().getLogger(getClass())
					.warn("Could not clear the search index rebuild marker; the index will be rebuilt on the next startup.", ex);
		}
	}

	public synchronized JcrWorkspaceProvider open() throws IOException {
		Activator.getDefault().getLogger(getClass()).info("Start the JCR workspace '" + getWorkspaceName() + "'.");

		boolean clusterEnabled = fRepository.getConfiguration().isClusterEnabled();
		if (!clusterEnabled) {
			// In a cluster the workspace directory is shared by all nodes, so
			// exclusive ownership of the directory must not be claimed; mutual
			// exclusion is provided by database leases instead.
			fCloser.add(LockFile.create(getWorkspaceLockPath()));
		}

		fConfig.load();

		fConnectionPool = fCloser.register(new ConnectionPool());
		fConnectionPool.open();

		fBlobStore = fCloser.register(BlobStores.create(fConfig.getBlobStoreType(),
				fConfig.getBlobStoreDirectory(getJcrBinPath()),
				ex -> Activator.getDefault().getLogger(BlobStore.class)
						.error("An error occurred while accessing the blob store.", ex)));

		fClusterController = fCloser.register(ClusterController.create(getWorkspaceName(), clusterEnabled,
				fRepository.getConfiguration().getClusterNodeId(),
				() -> getConnection(), fConnectionPool.getDialect(),
				fRepository.getClusterTransport()));
		fClusterController.open();

		boolean needsBuildSearchIndex;

		// Schema preparation, migrations, default-node creation, and orphan
		// removal mutate state shared by every cluster node, so they run under
		// the workspace startup lease. Standalone mode grants it immediately.
		// A node that is running keeps the lease for as long as its start
		// lasts. One that dies in the middle of it keeps the others waiting
		// for the time-to-live, and one whose start comes to a standstill
		// gives the lease up, so that the other nodes start all the same. An
		// index that the database takes hours to build is not a standstill:
		// the schema script says that it is getting on.
		try (ClusterController.Lease startupLease = fClusterController.lock("workspace-startup",
				ClusterController.LEASE_TTL_MILLIS)) {
			prepareInitialData(startupLease);

			fAccessControlStore = fCloser.register(AccessControlStore.create(this));
			fAccessControlStore.open();

			fNodeCache = fCloser.register(NodeCache.create(this));

			if (clusterEnabled) {
				discardStaleSearchIndex();
			}
			discardForeignSearchIndex();
			// Rebuild when the index directory is missing, or when a previous
			// rebuild started but never finished (its marker is still present).
			// The latter guards against the deferred single commit: a rebuild that
			// crashes leaves the directory present but not durably committed, and
			// without this check it would be mistaken for a completed index.
			needsBuildSearchIndex = !Files.exists(getWorkspaceSearchPath())
					|| Files.exists(getWorkspaceSearchRebuildMarkerPath());
			fSearchIndex = fCloser.register(Activator.getDefault().getSearchIndexFactory().createSearchIndexConfiguration()
					.setDataPath(getWorkspaceSearchPath()).setConfigPath(getWorkspaceEtcPath().resolve("search"))
					.createSearchIndex());

			fJournalObserver = fCloser.register(JournalObserver.create(this));
			fJournalObserver.open();

			// The public entry point for rebuilding the search index while the
			// workspace is live (adapt a session to SearchIndexRebuilder). The
			// startup rebuild below goes through the same staged-swap path.
			fSearchIndexRebuilder = new SearchIndexRebuilder() {
				@Override
				public long countIndexableItems() throws RepositoryException, IOException {
					return fJournalObserver.countIndexableItems();
				}

				@Override
				public void rebuild(SearchIndex.UpdateMonitor monitor) throws RepositoryException, IOException {
					fJournalObserver.rebuildSearchIndex(monitor);
				}
			};

			prepareDefaultNodes();

			fWorkspaceCleaner = fCloser.register(WorkspaceCleaner.create(this));
			fWorkspaceCleaner.open();

			WorkspaceGarbageCollection workspaceGarbageCollection = fCloser
					.register(WorkspaceGarbageCollection.create(this));
			workspaceGarbageCollection.open();

			fWorkspaceOrphanMonitor = fCloser.register(WorkspaceOrphanMonitor.create(this));
			fWorkspaceOrphanMonitor.open();

			WorkspaceAccessControlCleaner workspaceAccessControlCleaner = fCloser
					.register(WorkspaceAccessControlCleaner.create(this));
			workspaceAccessControlCleaner.open();

			removeOrphanNodes();
		}

		if (needsBuildSearchIndex) {
			Activator.getDefault().getLogger(getClass()).info("Creating the JCR search index.");
			SearchIndexUpdateMonitor updateMonitor = new SearchIndexUpdateMonitor();
			long startedAt = System.currentTimeMillis();
			// Mark the rebuild incomplete until its single deferred commit lands.
			// If the process dies mid-rebuild, the marker survives and the next
			// startup rebuilds instead of trusting a half-written index.
			markSearchIndexRebuildIncomplete();
			try {
				// Deferred-commit, optionally multi-threaded rebuild. Committing
				// the index per node (fsync each time) and extracting every
				// document's text on a single thread made a from-scratch rebuild
				// very slow; the observer defers the commit and fans the work
				// out across a pool of workers. The rebuild is staged: it is
				// written next to the live index and swapped in on completion
				// (the same path an online rebuild via SearchIndexRebuilder
				// takes), so a crash mid-rebuild never leaves a half-written
				// live index.
				fJournalObserver.rebuildSearchIndex(updateMonitor);
			} catch (RepositoryException ex) {
				throw Cause.create(ex).wrap(IOException.class);
			}
			// The index is durably committed; clear the marker so subsequent
			// startups trust it. Left in place on any failure above so the next
			// startup rebuilds.
			markSearchIndexRebuildComplete();
			Activator.getDefault().getLogger(getClass()).info("JCR search index has been created. Total indexed "
					+ updateMonitor.getCount() + " nodes in " + (System.currentTimeMillis() - startedAt) + " ms.");
		}
		recordSearchIndexIdentity();
		removeLegacySearchIndex();

		fLive = true;
		Activator.getDefault().getLogger(getClass())
				.info("JCR workspace '" + getWorkspaceName() + "' has been started.");
		return this;
	}

	/**
	 * Takes a connection from the workspace's pool. Outside a session, only
	 * for short work that opens no session and takes no second connection
	 * while it holds this one (see {@link ConnectionPool}).
	 */
	protected Connection getConnection() throws SQLException {
		return fConnectionPool.getConnection();
	}

	/**
	 * Discards this node's search index when the node has been offline for
	 * so long that the commit markers it would need to catch up on have
	 * already been purged from the cluster journal. The index is then
	 * rebuilt from the repository content and the node resumes consuming at
	 * the current head.
	 */
	private String getRootNodeIdentifier() throws IOException {
		try (JcrWorkspace workspace = createSession(new SystemPrincipal())) {
			return workspace.getSession().getRootNode().getIdentifier();
		} catch (IOException ex) {
			throw ex;
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	/**
	 * Discards a search index that was built for another workspace of the
	 * same name: the node-local index outlives the workspace directory, so a
	 * workspace deleted and created again (or a repository set up anew while
	 * this node's local directory was kept) must not find the old index. An
	 * index without a record predates the record and is kept.
	 */
	private void discardForeignSearchIndex() throws IOException {
		Path identityPath = getWorkspaceSearchIdentityPath();
		if (!Files.exists(identityPath)) {
			return;
		}
		String recorded = Files.readString(identityPath, StandardCharsets.UTF_8).trim();
		if (recorded.equals(getRootNodeIdentifier())) {
			return;
		}
		Activator.getDefault().getLogger(getClass()).warn("The search index at " + getWorkspaceSearchPath()
				+ " was built for another workspace named '" + getWorkspaceName() + "' and will be rebuilt.");
		IOs.deleteIfExists(getWorkspaceSearchPath());
	}

	/** Records which workspace the search index belongs to. */
	private void recordSearchIndexIdentity() {
		try {
			Path identityPath = getWorkspaceSearchIdentityPath();
			String identifier = getRootNodeIdentifier();
			if (Files.exists(identityPath)
					&& identifier.equals(Files.readString(identityPath, StandardCharsets.UTF_8).trim())) {
				return;
			}
			Files.createDirectories(identityPath.getParent());
			Files.writeString(identityPath, identifier, StandardCharsets.UTF_8);
		} catch (Throwable ex) {
			Activator.getDefault().getLogger(getClass())
					.warn("Could not record which workspace the search index belongs to.", ex);
		}
	}

	/**
	 * Removes the index this node kept inside the workspace directory before
	 * node-local data had a root of its own, once the index in its current
	 * place is complete. Only this node's own index is removed; in a cluster
	 * the other nodes remove theirs.
	 */
	private void removeLegacySearchIndex() {
		Path legacy = getLegacyWorkspaceSearchPath();
		Path current = getWorkspaceSearchPath().toAbsolutePath().normalize();
		if (!Files.exists(legacy) || legacy.toAbsolutePath().normalize().equals(current)
				|| current.startsWith(legacy.toAbsolutePath().normalize())) {
			return;
		}
		try {
			IOs.deleteIfExists(legacy);
			for (Path parent : new Path[] { getWorkspacePath().resolve("var/search/nodes"),
					getWorkspacePath().resolve("var/search") }) {
				try (Stream<Path> stream = Files.list(parent)) {
					if (stream.findAny().isEmpty()) {
						Files.deleteIfExists(parent);
					}
				} catch (Throwable ignore) {}
			}
			Activator.getDefault().getLogger(getClass()).info("Removed the former search index: " + legacy);
		} catch (Throwable ex) {
			Activator.getDefault().getLogger(getClass()).warn("Could not remove the former search index: " + legacy, ex);
		}
	}

	private void discardStaleSearchIndex() throws IOException {
		try (Connection connection = getConnection()) {
			try {
				String nodeId = fRepository.getConfiguration().getClusterNodeId();
				long consumed = ClusterJournal.getConsumedSeq(connection, nodeId);
				long purged = ClusterJournal.getConsumedSeq(connection, ClusterJournal.PURGED_NODE_ID);
				if (consumed < 0 || consumed >= purged) {
					connection.rollback();
					return;
				}

				Activator.getDefault().getLogger(getClass()).warn("The search index of cluster node '" + nodeId
						+ "' is behind the purged cluster journal and will be rebuilt from the repository content.");
				ClusterJournal.deleteConsumedSeq(connection, nodeId);
				connection.commit();
			} catch (Throwable ex) {
				try {
					connection.rollback();
				} catch (Throwable ignore) {}
				throw ex;
			}
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}

		IOs.deleteIfExists(getWorkspaceSearchPath());
	}

	private void prepareInitialData(ClusterController.Lease startupLease) throws IOException {
		try (Connection connection = getConnection()) {
			// The normalized reference index is backfilled from existing property
			// rows once it first appears; detect its absence before the DDL below
			// creates it.
			boolean referencesTableExisted = false;
			try (ResultSet tables = connection.getMetaData().getTables(null, null, "%", new String[] { "TABLE" })) {
				while (tables.next()) {
					if ("jcr_references".equalsIgnoreCase(tables.getString("TABLE_NAME"))) {
						referencesTableExisted = true;
						break;
					}
				}
			}

			// Only what is missing is created, one statement to a transaction:
			// the other nodes of a cluster are at work on these tables, and a
			// start that locked them all at once could deadlock with one.
			SchemaScript schema = SchemaScript.create(fConnectionPool.getDialect(),
					fRepository.getConfiguration().isClusterEnabled(), getWorkspaceName())
					.watch(startupLease::progress, () -> getConnection());
			int applied = schema.apply(connection, Strings.readAll(
					getClass().getResourceAsStream("workspace-prepare.sql"), StandardCharsets.UTF_8.toString()).toString());
			if (applied > 0) {
				Activator.getDefault().getLogger(getClass()).info("Updated the database schema of the workspace '" +
						getWorkspaceName() + "' (" + applied + " statements).");
			}

			// Fix root node format
			do {
				try (Query.Result result = Query.newBuilder(connection)
						.setStatement("SELECT * FROM jcr_items WHERE item_path = '/' AND parent_item_id IS NOT NULL")
						.build().setOffset(0).setLimit(1).execute()) {
					if (!result.iterator().hasNext()) {
						break;
					}

					Update.newBuilder(connection)
							.setStatement("UPDATE jcr_items SET parent_item_id = NULL WHERE item_path = '/'")
							.build().execute();
					connection.commit();
				} catch (Throwable ex) {
					try {
						connection.rollback();
					} catch (Throwable ignore) {}
					throw ex;
				}
			} while (false);

			// Migrate existing data
			do {
				// Check whether the 'is_system' column exists
				AdaptableMap<String, Object> checkRow;
				try (Query.Result result = Query.newBuilder(connection)
						.setStatement("SELECT * FROM jcr_items ORDER BY item_path")
						.build().setOffset(0).setLimit(1).execute()) {
					if (!result.iterator().hasNext()) {
						break;
					}

					checkRow = result.iterator().next();
					if (checkRow.containsKey("is_system") && checkRow.get("is_system") != null) {
						break;
					}
				}

				Activator.getDefault().getLogger(getClass())
						.info("Old JCR workspace data format detected. Starting migration process...");

				// Add the 'is_system' column and set its value
				try {
					if (!checkRow.containsKey("is_system")) {
						Update.newBuilder(connection)
								.setStatement("ALTER TABLE jcr_items ADD COLUMN is_system BOOLEAN")
								.build().execute();
					}

					try (Query.Result result = Query.newBuilder(connection)
							.setStatement("SELECT * FROM jcr_items ORDER BY item_path")
							.build().execute()) {
						for (AdaptableMap<String, Object> r : result) {
							Update.newBuilder(connection)
									.setStatement("UPDATE jcr_items SET is_system = {{isSystem}} WHERE item_id = {{itemId}}")
									.setVariable("isSystem", JCRs.isSystemPath(r.getString("item_path")))
									.setVariable("itemId", r.getString("item_id"))
									.build().execute();
						}
					}

					connection.commit();

					Update.newBuilder(connection)
							.setStatement("ALTER TABLE jcr_items ALTER COLUMN is_system SET DEFAULT FALSE")
							.build().execute();
					Update.newBuilder(connection)
							.setStatement("ALTER TABLE jcr_items ALTER COLUMN is_system SET NOT NULL")
							.build().execute();
				} catch (Throwable ex) {
					try {
						connection.rollback();
					} catch (Throwable ignore) {
					}
					throw ex;
				}

				Activator.getDefault().getLogger(getClass())
						.info("JCR workspace data migration process has been completed.");
			} while (false);

			// Migrate jcr:system and jcr:versionStorage node types from nt:folder to custom types
			do {
				String oldValue = "{http://www.mintjams.jp/jcr/1.0/value/string}nt:folder";

				// Check if jcr:system still uses nt:folder
				boolean needsMigration = false;
				try (Query.Result result = Query.newBuilder(connection)
						.setStatement("SELECT p.property_value FROM jcr_properties p"
								+ " INNER JOIN jcr_items i ON i.item_id = p.parent_item_id"
								+ " WHERE i.item_path = '/jcr:system'"
								+ " AND p.item_name = 'jcr:primaryType'"
								+ " AND p.is_deleted = FALSE")
						.build().setOffset(0).setLimit(1).execute()) {
					Iterator<AdaptableMap<String, Object>> iter = result.iterator();
					if (iter.hasNext()) {
						AdaptableMap<String, Object> row = iter.next();
						Object[] values = row.getObjectArray("property_value");
						if (values != null && values.length > 0 && oldValue.equals(values[0])) {
							needsMigration = true;
						}
					}
				}

				if (!needsMigration) {
					break;
				}

				Activator.getDefault().getLogger(getClass())
						.info("Migrating version storage node types from nt:folder to mi:system/mi:versionStorage...");

				try {
					// Update jcr:system to mi:system
					Update.newBuilder(connection)
							.setStatement("UPDATE jcr_properties SET property_value = {{newValue}}"
									+ " WHERE item_name = 'jcr:primaryType'"
									+ " AND parent_item_id IN (SELECT item_id FROM jcr_items WHERE item_path = '/jcr:system')")
							.setVariable("newValue", new String[]{"{http://www.mintjams.jp/jcr/1.0/value/string}mi:system"})
							.build().execute();

					// Update jcr:versionStorage to mi:versionStorage
					Update.newBuilder(connection)
							.setStatement("UPDATE jcr_properties SET property_value = {{newValue}}"
									+ " WHERE item_name = 'jcr:primaryType'"
									+ " AND parent_item_id IN (SELECT item_id FROM jcr_items WHERE item_path = '/jcr:system/jcr:versionStorage')")
							.setVariable("newValue", new String[]{"{http://www.mintjams.jp/jcr/1.0/value/string}mi:versionStorage"})
							.build().execute();

					connection.commit();
				} catch (Throwable ex) {
					try {
						connection.rollback();
					} catch (Throwable ignore) {
					}
					throw ex;
				}

				Activator.getDefault().getLogger(getClass())
						.info("Version storage node type migration has been completed.");
			} while (false);

			// Enforce unique live node paths.
			// Historically two concurrent sessions could each pass the in-memory
			// "does this path already exist?" check and then both insert a row with
			// the same item_path, because nothing at the database level prevented it.
			// We add an 'active_path' column (the live path, NULL once the node is
			// removed) and a UNIQUE index on it, turning that best-effort check into a
			// hard guarantee that holds under concurrency. NULLs are exempt from
			// uniqueness on every supported database, so a removed node and its
			// same-path replacement may coexist within a transaction.
			do {
				// Ensure the column exists on workspaces created before it was
				// introduced. Not run where the column is there: stating it
				// again would still lock the table against every other node.
				schema.apply(connection, "ALTER TABLE jcr_items ADD COLUMN IF NOT EXISTS active_path VARCHAR");

				// Populate the column for existing rows once. New rows maintain it
				// themselves, so a live row with a NULL active_path can only occur
				// before this backfill has run.
				boolean needsBackfill;
				try (Query.Result result = Query.newBuilder(connection)
						.setStatement("SELECT COUNT(*) AS c FROM jcr_items WHERE is_deleted = FALSE AND active_path IS NULL")
						.build().setOffset(0).setLimit(1).execute()) {
					needsBackfill = result.iterator().next().getLong("c") > 0;
				}

				if (needsBackfill) {
					try {
						Update.newBuilder(connection)
								.setStatement("UPDATE jcr_items SET active_path = item_path"
										+ " WHERE is_deleted = FALSE AND active_path IS NULL")
								.build().execute();

						// Repair any duplicates left behind by the historical race so the
						// unique index can be created. Non-destructive: the losing rows
						// keep their data and item_path; only their (otherwise duplicate)
						// active_path is moved aside under a unique sentinel.
						List<String> duplicatePaths = new ArrayList<>();
						try (Query.Result result = Query.newBuilder(connection)
								.setStatement("SELECT item_path FROM jcr_items"
										+ " WHERE is_deleted = FALSE GROUP BY item_path HAVING COUNT(*) > 1")
								.build().setOffset(0).execute()) {
							for (AdaptableMap<String, Object> row : result) {
								duplicatePaths.add(row.getString("item_path"));
							}
						}
						for (String duplicatePath : duplicatePaths) {
							List<String> itemIds = new ArrayList<>();
							try (Query.Result result = Query.newBuilder(connection)
									.setStatement("SELECT item_id FROM jcr_items"
											+ " WHERE is_deleted = FALSE AND item_path = {{path}} ORDER BY item_id")
									.setVariable("path", duplicatePath)
									.build().setOffset(0).execute()) {
								for (AdaptableMap<String, Object> row : result) {
									itemIds.add(row.getString("item_id"));
								}
							}
							// Keep the first row at the real path; quarantine the rest.
							for (int i = 1; i < itemIds.size(); i++) {
								Update.newBuilder(connection)
										.setStatement("UPDATE jcr_items"
												+ " SET active_path = COALESCE(item_path, '') || '#__duplicate__#' || item_id"
												+ " WHERE item_id = {{id}}")
										.setVariable("id", itemIds.get(i))
										.build().execute();
							}
							Activator.getDefault().getLogger(getClass()).warn(
									"Workspace '" + getWorkspaceName() + "': found " + itemIds.size()
									+ " live nodes sharing the path '" + duplicatePath
									+ "'. Kept '" + (itemIds.isEmpty() ? "" : itemIds.get(0))
									+ "'; the rest were quarantined (their data is preserved and still"
									+ " reachable by identifier) and need manual resolution.");
						}

						connection.commit();
					} catch (Throwable ex) {
						try {
							connection.rollback();
						} catch (Throwable ignore) {
						}
						throw ex;
					}
				}

				// Create the guarantee, once: it is not run again where the index is there.
				schema.apply(connection,
						"CREATE UNIQUE INDEX IF NOT EXISTS jcr_items_active_path ON jcr_items (active_path)");
			} while (false);

			// Backfill the normalized reference index (jcr_references) from the
			// existing property rows. Runs once when the table first appears; an
			// interrupted backfill (empty table while live reference-typed rows
			// exist) is detected and retried on the next start. New rows are
			// maintained transactionally by the property write paths.
			do {
				if (referencesTableExisted) {
					boolean hasIndexRows;
					try (Query.Result result = Query.newBuilder(connection)
							.setStatement("SELECT item_id FROM jcr_references")
							.build().setOffset(0).setLimit(1).execute()) {
						hasIndexRows = result.iterator().hasNext();
					}
					if (hasIndexRows) {
						break;
					}

					boolean hasReferenceRows;
					try (Query.Result result = Query.newBuilder(connection)
							.setStatement("SELECT item_id FROM jcr_properties"
									+ " WHERE property_type IN ({{types;list}}) AND is_deleted = FALSE")
							.setVariable("types", List.of(PropertyType.REFERENCE, PropertyType.WEAKREFERENCE))
							.build().setOffset(0).setLimit(1).execute()) {
						hasReferenceRows = result.iterator().hasNext();
					}
					if (!hasReferenceRows) {
						break;
					}
				}

				Activator.getDefault().getLogger(getClass())
						.info("Building the reference index for workspace '" + getWorkspaceName() + "'...");
				try {
					Update.newBuilder(connection).setStatement("DELETE FROM jcr_references").build().execute();

					long count = 0;
					try (PreparedStatement insert = connection.prepareStatement(
							"INSERT INTO jcr_references (item_id, parent_item_id, property_type, target_item_id)"
							+ " VALUES (?, ?, ?, ?)");
							Query.Result result = Query.newBuilder(connection)
									.setStatement("SELECT item_id, parent_item_id, property_type, property_value"
											+ " FROM jcr_properties"
											+ " WHERE property_type IN ({{types;list}}) AND is_deleted = FALSE")
									.setVariable("types", List.of(PropertyType.REFERENCE, PropertyType.WEAKREFERENCE))
									.build().setOffset(0).execute()) {
						int batched = 0;
						for (AdaptableMap<String, Object> r : result) {
							Set<String> targets = new LinkedHashSet<>();
							for (Object e : r.getObjectArray("property_value")) {
								QName propertyValue = QName.valueOf((String) e);
								if (JcrValue.STRING_NS_URI.equals(propertyValue.getNamespaceURI())) {
									targets.add(propertyValue.getLocalPart());
								}
							}
							for (String target : targets) {
								insert.setString(1, r.getString("item_id"));
								insert.setString(2, r.getString("parent_item_id"));
								insert.setInt(3, r.getInteger("property_type"));
								insert.setString(4, target);
								insert.addBatch();
								count++;
								if (++batched >= 1000) {
									insert.executeBatch();
									batched = 0;
								}
							}
						}
						if (batched > 0) {
							insert.executeBatch();
						}
					}
					connection.commit();

					Activator.getDefault().getLogger(getClass())
							.info("Reference index build has been completed (" + count + " rows).");
				} catch (Throwable ex) {
					try {
						connection.rollback();
					} catch (Throwable ignore) {
					}
					throw ex;
				}
			} while (false);
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	private void prepareDefaultNodes() throws IOException {
		try (JcrWorkspace workspace = createSession(new SystemPrincipal())) {
			WorkspaceQuery workspaceQuery = Adaptables.getAdapter(workspace, WorkspaceQuery.class);

			for (Map<String, Object> definition : fConfig.getDefaultNodes()) {
				JcrPath path = JcrPath.valueOf((String) definition.get("path"));
				try {
					workspace.getSession().getNode(path.toString());
				} catch (PathNotFoundException pathNotFound) {
					try {
						if (!path.isRoot()) {
							JCRs.getOrCreateFolder(path.getParent(), workspace.getSession());
						}
						workspaceQuery.items().createNode(definition);
						workspaceQuery.commit();
					} catch (Throwable ex) {
						try {
							workspaceQuery.rollback();
						} catch (Throwable ignore) {
						}
						throw Cause.create(ex).wrap(IOException.class);
					}
				}
			}

			// /
			try {
				workspace.getSession().getRootNode();
			} catch (PathNotFoundException pathNotFound) {
				try {
					workspaceQuery.items().createRootNode();
					workspaceQuery.commit();
				} catch (Throwable ex) {
					try {
						workspaceQuery.rollback();
					} catch (Throwable ignore) {
					}
					throw Cause.create(ex).wrap(IOException.class);
				}
			}

			// /jcr:system
			JcrPath systemPath = JcrPath.valueOf("/" + JcrNode.JCR_SYSTEM_NAME);
			try {
				workspace.getSession().getNode(systemPath.toString());
			} catch (PathNotFoundException pathNotFound) {
				try {
					workspaceQuery.items().createNode(systemPath.toString(), JcrNodeType.MI_SYSTEM_NAME);
					workspaceQuery.commit();
				} catch (Throwable ex) {
					try {
						workspaceQuery.rollback();
					} catch (Throwable ignore) {
					}
					throw Cause.create(ex).wrap(IOException.class);
				}
			}

			// /jcr:system/jcr:versionStorage
			JcrPath versionStoragePath = systemPath.resolve(JcrNode.JCR_VERSION_STORAGE_NAME);
			try {
				workspace.getSession().getNode(versionStoragePath.toString());
			} catch (PathNotFoundException pathNotFound) {
				try {
					workspaceQuery.items().createNode(versionStoragePath.toString(), JcrNodeType.MI_VERSION_STORAGE_NAME);
					workspaceQuery.commit();
				} catch (Throwable ex) {
					try {
						workspaceQuery.rollback();
					} catch (Throwable ignore) {
					}
					throw Cause.create(ex).wrap(IOException.class);
				}
			}
		} catch (RepositoryException ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	private void removeOrphanNodes() throws IOException {
		try (JcrWorkspace workspace = createSession(new SystemPrincipal())) {
			WorkspaceQuery workspaceQuery = Adaptables.getAdapter(workspace, WorkspaceQuery.class);

			Consumer<AdaptableMap<String, Object>> nodeConsumer = new Consumer<>() {
				@Override
				public void accept(AdaptableMap<String, Object> r) {
					try {
						JcrNode node = JcrNode.class.cast(workspace.getSession().getNodeByIdentifier(r.getString("item_id")));
						if (JcrPath.valueOf(node.getPath()).isRoot()) {
							return;
						}

						String log = """
								Removing orphan node:
								  * Workspace: %s
								  * Identifier: %s
								  * Path: %s
								  * IsDeleted: %s
								  * IsSystem: %s
								""".formatted(
										workspace.getName(),
										r.getString("item_id"),
										r.getString("item_path"),
										r.getBoolean("is_deleted"),
										r.getBoolean("is_system"));
						Activator.getDefault().getLogger(JcrWorkspaceProvider.class).warn(log);

						node.remove(options -> {
							options.put("force", true);
							return options;
						});

						Activator.getDefault().getLogger(JcrWorkspaceProvider.class).warn("Orphan node has been removed: " + r.getString("item_id"));
					} catch (Throwable ex) {
						throw Cause.create(ex).wrap(IllegalStateException.class);
					}
				}
			};

			try {
				workspaceQuery.items().checkOrphanNodes(new WorkspaceQuery.OrphanMonitor() {
					@Override
					public boolean isCancelled() {
						return false;
					}

					@Override
					public Function<Query, Query> getQueryCustomizer() {
						return null;
					}

					@Override
					public Consumer<AdaptableMap<String, Object>> getNodeConsumer() {
						return nodeConsumer;
					}
				});

				workspace.getSession().save();
			} catch (Throwable ex) {
				try {
					workspace.getSession().refresh(false);
				} catch (Throwable ignore) {}
				throw ex;
			}
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	public boolean isLive() {
		return fLive;
	}

	/**
	 * Opens a session. A place is taken under the lock of the active sessions;
	 * the session is opened outside it. Opening waits for a database
	 * connection, and a session that closes needs the lock before its
	 * connection goes back to the pool: waiting for a connection with the lock
	 * held kept every closing session from returning one, so that a full pool
	 * stayed full.
	 * <p>
	 * The session joins the {@link SessionFamily} current on this thread and is
	 * given its depth there. It opens only while fewer than {@code maxSessions}
	 * less the reserve for that depth are open
	 * ({@link JcrRepositoryConfiguration#getSessionReserve(int)}): a session
	 * opened by work that already holds one may go nearer the limit, so work
	 * waiting for its second session is not starved by work waiting for its
	 * first. This holds in every workspace, the system workspace included.
	 */
	public JcrWorkspace createSession(UserPrincipal principal) throws LoginException {
		SessionFamily family = SessionFamily.current();
		int depth = family.nextDepth();
		JcrRepositoryConfiguration configuration = fRepository.getConfiguration();
		int limit = configuration.getMaxSessions() - configuration.getSessionReserve(depth);
		if (depth >= JcrRepositoryConfiguration.SESSION_DEPTHS && !fDeepSessionReported) {
			fDeepSessionReported = true;
			Activator.getDefault().getLogger(getClass()).warn("A JCR session of the workspace '" + getWorkspaceName()
					+ "' was opened at depth " + depth + ", by work that already holds " + depth
					+ " sessions at once; sessions deeper than " + (JcrRepositoryConfiguration.SESSION_DEPTHS - 1)
					+ " share the last depth's places and may wait for one another.");
		}

		synchronized (fActiveSessions) {
			long timeoutMillis = 10000;
			long deadline = System.currentTimeMillis() + timeoutMillis;
			while (fActiveSessions.size() + fOpeningSessions >= limit) {
				// Every close notifies, so waiting out what is left of the timeout
				// does not delay a place that frees up.
				long remaining = deadline - System.currentTimeMillis();
				if (remaining > 0) {
					try {
						fActiveSessions.wait(remaining);
					} catch (Throwable ignore) {
					}
				}
				if (System.currentTimeMillis() >= deadline) {
					Activator.getDefault().getLogger(getClass()).warn("JCR session login timed out in the workspace '"
							+ getWorkspaceName() + "': " + (fActiveSessions.size() + fOpeningSessions)
							+ " sessions open, a session of depth " + depth + " opens below " + limit + ".");
					throw new LoginTimedOutException("JCR session login timed out.");
				}
			}
			fOpeningSessions++;
		}

		JcrWorkspace workspace = JcrWorkspace.create(principal, this);
		boolean opened = false;
		try {
			workspace.open();
			opened = true;
		} catch (Throwable ex) {
			try {
				workspace.close();
			} catch (Throwable ignore) {
			}
			throw new LoginException("JCR session could not be created.", ex);
		} finally {
			synchronized (fActiveSessions) {
				fOpeningSessions--;
				if (opened) {
					fActiveSessions.add(workspace);
					workspace.joinFamily(family, depth);
				}
				fActiveSessions.notifyAll();
			}
		}
		return workspace;
	}

	/**
	 * Opens a session for work done on behalf of {@code holder}, a session that
	 * stays open meanwhile: the new session joins the holder's family, whatever
	 * thread the work runs on.
	 */
	public JcrWorkspace createSession(UserPrincipal principal, javax.jcr.Workspace holder) throws LoginException {
		if (!(holder instanceof JcrWorkspace)) {
			return createSession(principal);
		}
		return ((JcrWorkspace) holder).getSessionFamily().run(() -> createSession(principal));
	}

	public void closeSession(JcrWorkspace workspace) {
		synchronized (fActiveSessions) {
			if (fActiveSessions.remove(workspace)) {
				workspace.leaveFamily();
			}
			try {
				fActiveSessions.notifyAll();
			} catch (Throwable ignore) {
			}
		}
	}

	@Override
	public synchronized void close() throws IOException {
		fLive = false;
		fCloser.close();
	}

	/**
	 * Gives up the work still pending for this workspace before a close that
	 * is followed by its removal: the search index updates of transactions
	 * not yet applied are dropped rather than waited for.
	 */
	public void dropPendingWork() {
		JournalObserver journalObserver = fJournalObserver;
		if (journalObserver != null) {
			journalObserver.dropPending();
		}
	}

	public JcrWorkspaceProviderConfiguration getConfiguration() {
		return fConfig;
	}

	/**
	 * Decides whether a user holds the given privileges on a path from the
	 * committed access control entries alone, without a session: the same rules
	 * a session's access control manager applies (everything below
	 * {@code /jcr:system} is readable and the node itself is not, administrators
	 * and service users hold everything, public access filters grant read, and
	 * otherwise the entries along the root-to-path chain for everyone, the
	 * user's groups and the user decide), except that the access control changes
	 * of an uncommitted transaction are not seen and the node need not exist.
	 * The answer is as fresh as {@link #getAccessControlRevision()}.
	 */
	public boolean hasPrivileges(UserPrincipal user, Collection<GroupPrincipal> groups, String absPath, String... privileges)
			throws RepositoryException {
		return hasPrivileges(user, groups, List.of(), absPath, privileges);
	}

	/**
	 * As {@link #hasPrivileges(UserPrincipal, Collection, String, String...)}, with
	 * the roles the user holds matched against the entries as well.
	 */
	public boolean hasPrivileges(UserPrincipal user, Collection<GroupPrincipal> groups, Collection<RolePrincipal> roles,
			String absPath, String... privileges) throws RepositoryException {
		if (user == null || absPath == null || !absPath.startsWith("/")) {
			return false;
		}
		long required = 0;
		for (String privilege : privileges) {
			long bits = JcrAccessControlManager.standardPrivilegeBits(privilege);
			if (bits == 0) {
				// An unknown privilege can never be held.
				return false;
			}
			required |= bits;
		}
		return (privilegesMask(user, groups, roles, absPath) & required) == required;
	}

	/**
	 * The revision of the committed access control entries this workspace
	 * evaluates against; it changes whenever an access control change is
	 * observed, so a decision taken at one revision stays valid while the
	 * revision does.
	 */
	public long getAccessControlRevision() throws RepositoryException {
		try {
			return fAccessControlStore.getSnapshot().getRevision();
		} catch (IOException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	/**
	 * Renames principals in the committed access control entries of this
	 * workspace: every entry whose principal {@code renamer} maps to another
	 * name is rewritten to name that principal, in place, keeping the order of
	 * the entries. A name the renamer maps to {@code null} or to itself, and a
	 * new name that no principal holds, leave the entry as it is. The lists are
	 * rewritten through the access control manager, as any change of a policy,
	 * so the search index and the other cluster nodes follow.
	 *
	 * @return the number of access control lists rewritten
	 */
	public int renamePrincipals(Function<String, String> renamer) throws RepositoryException {
		return rewriteAccessControl(name -> {
			String renamed = renamer.apply(name);
			return renamed != null && !renamed.equals(name);
		}, (path, principal) -> {
			String newName = renamer.apply(principal.getName());
			if (newName == null || newName.equals(principal.getName())) {
				return principal;
			}
			try {
				return Activator.getDefault().getPrincipal(newName);
			} catch (org.mintjams.jcr.security.PrincipalNotFoundException ex) {
				Activator.getDefault().getLogger(getClass()).warn("The access control entry for '"
						+ principal.getName() + "' on " + getWorkspaceName() + ":" + path
						+ " is left as it is: no principal '" + newName + "' exists.");
				return principal;
			}
		}, "renamed", () -> false);
	}

	/**
	 * Removes from the committed access control lists of this workspace every
	 * entry whose principal name {@code names} accepts, as when the user, group
	 * or role it names is deleted. The other entries of each list are kept in
	 * their order; a list left with no entry is removed. The lists are
	 * rewritten through the access control manager, as any change of a policy,
	 * so the search index and the other cluster nodes follow.
	 *
	 * @return the number of access control lists rewritten
	 */
	public int removePrincipals(Predicate<String> names) throws RepositoryException {
		return removePrincipals(names, () -> false);
	}

	/**
	 * As {@link #removePrincipals(Predicate)}, for a caller that may have to
	 * stop half way: {@code cancelled} is asked before each list, and the
	 * lists not reached yet are left as they are. {@code names} is asked for
	 * each entry once when the lists are looked through and once more when a
	 * list is rewritten, and it is the second answer that removes the entry.
	 */
	public int removePrincipals(Predicate<String> names, BooleanSupplier cancelled) throws RepositoryException {
		return rewriteAccessControl(names, (path, principal) -> names.test(principal.getName()) ? null : principal,
				"removed", cancelled);
	}

	/** Rewrites one entry: the principal to keep, another one to name instead, or {@code null} to drop the entry. */
	private interface EntryRewrite {
		Principal apply(String path, Principal principal) throws RepositoryException;
	}

	/**
	 * Rewrites the access control lists holding an entry whose principal name
	 * {@code affected} accepts, entry by entry through {@code rewrite}, as the
	 * system. A list that fails is logged and left as it is; the others go on.
	 */
	private int rewriteAccessControl(Predicate<String> affected, EntryRewrite rewrite, String what,
			BooleanSupplier cancelled) throws RepositoryException {
		AccessControlStore.Snapshot snapshot;
		try {
			snapshot = fAccessControlStore.getSnapshot();
		} catch (IOException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
		List<String> paths = new ArrayList<>();
		for (String path : snapshot.getPaths()) {
			for (AccessControlStore.Entry entry : snapshot.getEntries(path)) {
				if (affected.test(entry.getPrincipalName())) {
					paths.add(path);
					break;
				}
			}
		}
		if (paths.isEmpty()) {
			return 0;
		}

		int count = 0;
		try (JcrWorkspace workspace = createSession(new SystemPrincipal())) {
			javax.jcr.Session session = workspace.getSession();
			JcrAccessControlManager acm = Adaptables.getAdapter(workspace, JcrAccessControlManager.class);
			for (String path : paths) {
				if (cancelled.getAsBoolean()) {
					break;
				}
				try {
					if (!session.nodeExists(path)) {
						continue;
					}
					javax.jcr.security.AccessControlPolicy[] policies = acm.getPolicies(path);
					if (policies.length == 0) {
						continue;
					}
					JcrAccessControlList current = (JcrAccessControlList) policies[0];
					JcrAccessControlList rewritten = JcrAccessControlList.create(path, acm);
					boolean changed = false;
					for (javax.jcr.security.AccessControlEntry ace : current.getAccessControlEntries()) {
						Principal principal = rewrite.apply(path, ace.getPrincipal());
						if (principal != ace.getPrincipal()) {
							changed = true;
						}
						if (principal != null) {
							rewritten.addAccessControlEntry(principal, ((JcrAccessControlEntry) ace).isAllow(), ace.getPrivileges());
						}
					}
					if (!changed) {
						continue;
					}
					acm.setPolicy(path, rewritten);
					session.save();
					count++;
				} catch (Throwable ex) {
					try {
						session.refresh(false);
					} catch (Throwable ignore) {}
					Activator.getDefault().getLogger(getClass()).warn("The access control entries on "
							+ getWorkspaceName() + ":" + path + " could not be " + what + ".", ex);
				}
			}
		} catch (IOException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
		return count;
	}

	private long privilegesMask(UserPrincipal user, Collection<GroupPrincipal> groups, Collection<RolePrincipal> roles,
			String absPath)
			throws RepositoryException {
		long all = JcrAccessControlManager.standardPrivilegeBits(javax.jcr.security.Privilege.JCR_ALL);
		long read = JcrAccessControlManager.standardPrivilegeBits(javax.jcr.security.Privilege.JCR_READ);
		if (user instanceof SystemPrincipal) {
			return all;
		}
		String systemPath = "/" + JcrNode.JCR_SYSTEM_NAME;
		if (absPath.equals(systemPath)) {
			return 0;
		}
		if (absPath.startsWith(systemPath + "/")) {
			return read;
		}
		if (user instanceof ServicePrincipal || user instanceof AdminPrincipal) {
			return all;
		}
		if (fConfig.isPublicAccess(user.getName(), absPath)) {
			return read;
		}

		// The groups and roles count with their ancestors (hierarchical ids):
		// an entry that names a parent group applies to the members of its
		// child groups, whether or not the caller passed the ancestors.
		List<String> principals = new ArrayList<>();
		principals.add(new EveryonePrincipal().getName());
		if (groups != null) {
			List<String> names = new ArrayList<>();
			for (GroupPrincipal group : groups) {
				names.add(group.getName());
			}
			principals.addAll(PrincipalIds.expand(names));
		}
		if (roles != null) {
			List<String> names = new ArrayList<>();
			for (RolePrincipal role : roles) {
				names.add(role.getName());
			}
			principals.addAll(PrincipalIds.expand(names));
		}
		principals.add(user.getName());

		AccessControlStore.Snapshot snapshot;
		try {
			snapshot = fAccessControlStore.getSnapshot();
		} catch (IOException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}

		// Root first: allow adds bits, deny removes them, the deeper entry wins.
		List<String> paths = new ArrayList<>();
		for (String p = absPath;; ) {
			paths.add(p);
			if (p.equals("/")) {
				break;
			}
			int i = p.lastIndexOf('/');
			p = (i <= 0) ? "/" : p.substring(0, i);
		}
		Collections.reverse(paths);

		long allowed = 0;
		for (String p : paths) {
			for (AccessControlStore.Entry entry : snapshot.getEntries(p)) {
				if (!principals.contains(entry.getPrincipalName())) {
					continue;
				}
				long bits = 0;
				for (String privilegeName : entry.getPrivilegeNames()) {
					bits |= JcrAccessControlManager.standardPrivilegeBits(privilegeName);
				}
				if (entry.isAllow()) {
					allowed |= bits;
				} else {
					allowed &= ~bits;
				}
			}
		}
		return allowed;
	}

	@SuppressWarnings("unchecked")
	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		if (adapterType.equals(AccessControlStore.class)) {
			return (AdapterType) fAccessControlStore;
		}

		if (adapterType.equals(NodeCache.class)) {
			return (AdapterType) fNodeCache;
		}

		if (adapterType.equals(DatabaseDialect.class)) {
			return (AdapterType) fConnectionPool.getDialect();
		}

		if (adapterType.equals(BlobStore.class)) {
			return (AdapterType) fBlobStore;
		}

		if (adapterType.equals(ClusterController.class)
				|| adapterType.equals(org.mintjams.jcr.cluster.ClusterCoordinator.class)
				|| adapterType.equals(org.mintjams.jcr.cluster.ClusterLeaseStore.class)) {
			return (AdapterType) fClusterController;
		}

		if (adapterType.equals(SearchIndex.class)) {
			return (AdapterType) fSearchIndex;
		}

		if (adapterType.equals(JournalObserver.class)) {
			return (AdapterType) fJournalObserver;
		}

		if (adapterType.equals(SearchIndexRebuilder.class)) {
			return (AdapterType) fSearchIndexRebuilder;
		}

		if (adapterType.equals(WorkspaceCleaner.class)) {
			return (AdapterType) fWorkspaceCleaner;
		}

		return Adaptables.getAdapter(fRepository, adapterType);
	}

	private class SearchIndexUpdateMonitor implements SearchIndex.UpdateMonitor {
		// The rebuild may drive this consumer from several worker threads at
		// once, so the counter must be atomic to report an accurate total.
		private final AtomicLong fCount = new AtomicLong();

		private final Consumer<String> fPathConsumer = new Consumer<>() {
			@Override
			public void accept(String path) {
				long count = fCount.incrementAndGet();
				if (count % 100 == 0) {
					Activator.getDefault().getLogger(JcrWorkspaceProvider.class).info("Indexed " + count + " nodes.");
				}
			}
		};

		@Override
		public boolean isCancelled() {
			return false;
		}

		@Override
		public Consumer<String> getPathConsumer() {
			return fPathConsumer;
		}

		public long getCount() {
			return fCount.get();
		}
	};

	/**
	 * The database connections of the workspace: one pool, for the sessions of
	 * every kind of user and for the work that takes a connection without a
	 * session (reading the access control entries, the cluster's leases and
	 * heartbeat, preparing the schema).
	 * <p>
	 * The pool never leaves work that holds a connection waiting for another
	 * for good. A session waits for its place before it asks for a connection
	 * ({@link #createSession(UserPrincipal)}) and gives the connection back
	 * before the place, so sessions never hold more than {@code maxSessions}.
	 * The pool has {@link JcrRepositoryConfiguration#DIRECT_CONNECTIONS} more,
	 * so whenever it is empty, some of its connections are out without a
	 * session. That work must not open a session or wait for a second
	 * connection while it holds one, and is short once the workspace has
	 * started. It therefore always finishes and gives its connection back, to
	 * whoever waits, a session included.
	 * <p>
	 * An instance is opened once and closed once: after {@link #close()} it
	 * stays closed, and the next start creates a new instance. Do not open
	 * it again.
	 */
	private class ConnectionPool implements Closeable {
		private boolean fCloseRequested;
		/** The least connections kept open, used or not. */
		private static final int MIN_IDLE_CONNECTIONS = 2;
		/** How long a connection above those stays open unused. */
		private static final long IDLE_TIMEOUT_MILLIS = 120000;

		private HikariDataSource fDataSource;
		private DatabaseDialect fDialect;
		private String fJdbcUrl;

		public ConnectionPool open() throws IOException {
			if (fDataSource != null) {
				return this;
			}

			int cacheSizeMB = fRepository.getConfiguration().getCacheSizeMB();
			// H2's CACHE_SIZE is specified in KB, but the cache is configured in
			// MB; convert here so we cap the MVStore page cache at the intended
			// size. Sizing it ~1000x too large would stop eviction from ever
			// firing and let the first compaction after a bulk delete fill the
			// heap (OutOfMemoryError in the MVStore background writer's
			// rewriteChunks).
			int cacheSizeKb = (int) Math.min((long) cacheSizeMB * 1024L, Integer.MAX_VALUE);
			int maxPoolSize = fRepository.getConfiguration().getMaxConnections();

			// "retry:" reopens the database file when a thread is interrupted
			// in the middle of reading or writing it. Without it the JDK closes
			// the file for every connection, and the database fails every
			// request ("Reading from file ... failed") until it is opened again.
			if (!fConfig.hasDatasourceJdbcUrl() && fRepository.getConfiguration().isClusterEnabled()) {
				// Without it every node would open its own embedded database
				// and take its locks there: the nodes would not see each
				// other's content, and each would think itself the only one.
				throw new IllegalStateException("Clustering is on, but the jcr.yml of workspace '"
						+ getWorkspaceName() + "' names no datasource.jdbcURL: every node would use its own"
						+ " embedded database. Point datasource.jdbcURL at the database the nodes share.");
			}
			String jdbcUrl = fConfig.getDatasourceJdbcUrl("jdbc:h2:retry:" + getJcrDataPath().resolve("data").toAbsolutePath()
					+ ";DB_CLOSE_DELAY=-1;CACHE_SIZE=" + cacheSizeKb);
			String username = fConfig.getDatasourceUsername("sa");
			String password = fConfig.getDatasourcePassword("");
			String driverClassName = fConfig.getDatasourceDriverClassName();

			try {
				fDialect = Dialects.of(jdbcUrl);
			} catch (IllegalArgumentException ex) {
				throw new IOException(ex.getMessage(), ex);
			}
			fJdbcUrl = jdbcUrl;

			fDataSource = createDataSource(jdbcUrl, username, password, driverClassName, maxPoolSize);
			checkServerConnections(maxPoolSize);

			return this;
		}

		private HikariDataSource createDataSource(String jdbcUrl, String username, String password,
				String driverClassName, int maxPoolSize) throws IOException {
			HikariConfig config = new HikariConfig();
			if (Strings.isNotEmpty(driverClassName)) {
				// Hand the pool a DataSource built around the driver instance:
				// DriverManager-based resolution cannot see drivers that live
				// in another OSGi bundle.
				try {
					config.setDataSource(SimpleDriverDataSource.create(driverClassName, jdbcUrl, username, password));
				} catch (SQLException ex) {
					throw Cause.create(ex).wrap(IOException.class);
				}
			} else {
				config.setJdbcUrl(jdbcUrl);
				config.setUsername(username);
				config.setPassword(password);
			}
			config.setMaximumPoolSize(maxPoolSize);
			config.setMinimumIdle(MIN_IDLE_CONNECTIONS);
			config.setConnectionTimeout(30000);
			config.setIdleTimeout(IDLE_TIMEOUT_MILLIS);
			config.setMaxLifetime(1800000);
			config.setAutoCommit(false);

			ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
			Thread.currentThread().setContextClassLoader(JcrWorkspaceProvider.class.getClassLoader());
			try {
				return new HikariDataSource(config);
			} finally {
				Thread.currentThread().setContextClassLoader(contextClassLoader);
			}
		}

		/**
		 * Warns when the database server does not take as many connections as
		 * this pool alone may open. The workspace starts all the same: the
		 * shortage only shows under load, as failing logins. The connections
		 * of the other workspaces, of the process engine and of the other
		 * nodes come on top and are not known here.
		 */
		private void checkServerConnections(int maxPoolSize) {
			try (Connection connection = fDataSource.getConnection()) {
				try {
					Integer available = fDialect.getAvailableConnections(connection);
					if (available != null && available < maxPoolSize) {
						Activator.getDefault().getLogger(JcrWorkspaceProvider.class).warn("The JCR workspace '"
								+ getWorkspaceName() + "' may open up to " + maxPoolSize
								+ " database connections, but the database server takes only " + available
								+ ". Under load, requests will fail. Raise max_connections on the server, or lower"
								+ " org.mintjams.jcr.workspace.maxSessions (" + fRepository.getConfiguration().getMaxSessions()
								+ ").");
					}
				} finally {
					connection.rollback();
				}
			} catch (Throwable ex) {
				Activator.getDefault().getLogger(JcrWorkspaceProvider.class).debug(
						"The number of connections the database server takes could not be read.", ex);
			}
		}

		public DatabaseDialect getDialect() {
			return fDialect;
		}

		public Connection getConnection() throws SQLException {
			Connection connection = fDataSource.getConnection();
			if (connection.getAutoCommit()) {
				throw new SQLException("Auto-commit mode is not allowed for JCR workspace connections.");
			}
			return fDialect.wrap(connection);
		}

		@Override
		public void close() throws IOException {
			if (fCloseRequested) {
				return;
			}

			fCloseRequested = true;
			shutdownEmbeddedDatabase();
			try {
				fDataSource.close();
			} catch (Throwable ignore) {}
		}

		/**
		 * Closes an embedded H2 database for good. The default URL carries
		 * {@code DB_CLOSE_DELAY=-1}, which keeps the database open in the JVM
		 * after its last connection is closed: closing the pool alone would
		 * leave it open, still holding the files of a deleted workspace, and a
		 * workspace created again under the same name would reach that open
		 * database through the same URL and see the deleted workspace's nodes.
		 * A database reached over the network ({@code jdbc:h2:tcp:},
		 * {@code jdbc:h2:ssl:}) may be shared with other nodes and is left alone.
		 */
		private void shutdownEmbeddedDatabase() {
			if (fDataSource == null || !isEmbeddedH2(fJdbcUrl)) {
				return;
			}
			Connection connection = null;
			Statement statement = null;
			try {
				connection = fDataSource.getConnection();
				statement = connection.createStatement();
				statement.execute("SHUTDOWN");
			} catch (Throwable ex) {
				Activator.getDefault().getLogger(getClass())
						.warn("An error occurred while shutting down the database of the JCR workspace '"
								+ getWorkspaceName() + "'.", ex);
			} finally {
				// SHUTDOWN closes every connection of the database, this one
				// included, so handing it back to the pool fails; that is expected.
				try {
					if (statement != null) {
						statement.close();
					}
				} catch (Throwable ignore) {}
				try {
					if (connection != null) {
						connection.close();
					}
				} catch (Throwable ignore) {}
			}
		}

		private boolean isEmbeddedH2(String jdbcUrl) {
			if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:h2:")) {
				return false;
			}
			String location = jdbcUrl.substring("jdbc:h2:".length()).toLowerCase(Locale.ROOT);
			return !location.startsWith("tcp:") && !location.startsWith("ssl:");
		}
	}

}
