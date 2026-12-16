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
import java.sql.Connection;

import org.mintjams.rt.jcr.internal.blob.BlobStore;
import org.mintjams.rt.jcr.internal.cluster.ClusterController;
import org.mintjams.rt.jcr.internal.cluster.ClusterJournal;
import org.mintjams.rt.jcr.internal.security.SystemPrincipal;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;

/**
 * The workspace's daily sweep: removes the blobs no {@code jcr_files} row
 * names (what a transaction wrote and then rolled back, or a node wrote and
 * then died), the commit markers a cluster no longer replays, and the
 * journal entries nothing reads any more.
 *
 * <p>A run is due {@link #INTERVAL_MILLIS} after the last one that ran to its
 * end, and at once on a workspace where none ever has. When that was is
 * recorded in the workspace's database ({@code jcr_maintenance}), not in
 * memory: a server that is restarted every night would otherwise start the
 * wait over each time and never sweep, and the nodes of a cluster — which
 * share the database, the blob store and therefore the work — would each
 * keep a schedule of their own. A node does not sweep in its first
 * {@link #STARTUP_DELAY_MILLIS}, so that a due run does not compete with the
 * start itself; a run that fails, or that another node is at, is looked at
 * again after {@link #RETRY_MILLIS}. A run cut short by a shutdown is not
 * recorded, and so is made up for after the next start.
 *
 * <p>An instance is opened once and closed once: after {@link #close()} it
 * stays closed, and the next start creates a new instance. Do not open
 * it again.
 */
public class WorkspaceGarbageCollection implements Closeable, Adaptable {

	/** The name under which the sweep records its runs. */
	private static final String TASK_NAME = "garbage-collection";
	/** The lease that keeps the sweep to one node of a cluster at a time. */
	private static final String LEASE_NAME = "blob-garbage-collection";

	/** How long after one run the next is due. */
	private static final long INTERVAL_MILLIS = 24L * 60 * 60 * 1000;
	/** How long a node leaves a due run alone after it has started. */
	private static final long STARTUP_DELAY_MILLIS = 5 * 60 * 1000L;
	/** How long before a run that failed, or that another node holds the lease for, is looked at again. */
	private static final long RETRY_MILLIS = 60 * 60 * 1000L;

	/**
	 * How long consumed cluster commit markers are kept before being purged.
	 * A node that stays offline longer than this can no longer catch up by
	 * replaying the journal and rebuilds its search index instead.
	 */
	private static final long COMMIT_MARKER_RETENTION_MILLIS = 7L * 24 * 60 * 60 * 1000;

	/**
	 * How long journal entries are kept before being purged. An entry is
	 * read when its transaction commits and, in a cluster, while the commit
	 * marker of its transaction exists; nothing reads it afterwards. The
	 * extra day covers a transaction whose entries were written before the
	 * marker retention's cutoff and whose marker was written after it.
	 */
	private static final long JOURNAL_RETENTION_MILLIS = COMMIT_MARKER_RETENTION_MILLIS + 24L * 60 * 60 * 1000;

	/** Journal entries removed per transaction. */
	private static final int JOURNAL_PURGE_BATCH_SIZE = 10000;

	private final JcrWorkspaceProvider fWorkspaceProvider;
	private Thread fThread;
	private boolean fCloseRequested;
	private final Object fLock = new Object();

	private WorkspaceGarbageCollection(JcrWorkspaceProvider workspaceProvider) {
		fWorkspaceProvider = workspaceProvider;
	}

	public static WorkspaceGarbageCollection create(JcrWorkspaceProvider workspaceProvider) {
		return new WorkspaceGarbageCollection(workspaceProvider);
	}

	public WorkspaceGarbageCollection open() {
		if (fThread != null) {
			return this;
		}

		fThread = new Thread(new Task());
		fThread.setDaemon(true);
		fThread.start();

		return this;
	}

	public boolean isLive() {
		return (fThread != null && !fCloseRequested);
	}

	@Override
	public void close() throws IOException {
		if (fCloseRequested) {
			return;
		}

		fCloseRequested = true;
		synchronized (fLock) {
			fLock.notifyAll();
		}
		try {
			fThread.interrupt();
			fThread.join(10000);
		} catch (InterruptedException ignore) {}
		fThread = null;
	}

	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		return Adaptables.getAdapter(fWorkspaceProvider, adapterType);
	}

	/** When the sweep last ran to its end, or -1 when it never has on this workspace. */
	private long lastCompleted() throws Exception {
		try (JcrWorkspace workspace = fWorkspaceProvider.createSession(new SystemPrincipal())) {
			WorkspaceQuery workspaceQuery = Adaptables.getAdapter(workspace, WorkspaceQuery.class);
			try {
				return workspaceQuery.maintenance().getLastCompleted(TASK_NAME);
			} finally {
				workspaceQuery.rollback();
			}
		}
	}

	private class Task implements Runnable {
		@Override
		public void run() {
			long notBefore = System.currentTimeMillis() + STARTUP_DELAY_MILLIS;
			while (!fCloseRequested) {
				if (Thread.interrupted()) {
					fCloseRequested = true;
					break;
				}

				long now = System.currentTimeMillis();
				long due;
				try {
					long last = lastCompleted();
					due = Math.max(notBefore, (last < 0) ? 0 : last + INTERVAL_MILLIS);
				} catch (Throwable ex) {
					Activator.getDefault().getLogger(WorkspaceGarbageCollection.class).warn("Could not read when the workspace '"
							+ fWorkspaceProvider.getWorkspaceName() + "' was last garbage collected.", ex);
					due = now + RETRY_MILLIS;
					notBefore = due;
				}
				if (now < due) {
					synchronized (fLock) {
						if (!fCloseRequested) {
							try {
								fLock.wait(due - now);
							} catch (InterruptedException ignore) {}
						}
					}
					// Read again: another node may have run meanwhile.
					continue;
				}

				// Whatever comes of this attempt, the next is not before this.
				notBefore = now + RETRY_MILLIS;

				try {
					// All cluster nodes share the blob store, so only one node
					// may collect at a time; the others look again later, and
					// find the run recorded.
					ClusterController.Lease lease = adaptTo(ClusterController.class)
							.tryLock(LEASE_NAME, ClusterController.LEASE_TTL_MILLIS);
					if (lease == null) {
						continue;
					}

					try (lease; JcrWorkspace workspace = fWorkspaceProvider.createSession(new SystemPrincipal())) {
						WorkspaceQuery workspaceQuery = Adaptables.getAdapter(workspace, WorkspaceQuery.class);
						try {
							// Looked at again now that the lease is held: another
							// node may have finished the run between this node's
							// look at the record and its taking the lease.
							long last = workspaceQuery.maintenance().getLastCompleted(TASK_NAME);
							if (last >= 0 && last + INTERVAL_MILLIS > System.currentTimeMillis()) {
								workspaceQuery.rollback();
								continue;
							}

							adaptTo(BlobStore.class).collectGarbage(new BlobStore.GarbageCollectionContext() {
								@Override
								public boolean isCancelled() {
									if (Thread.currentThread().isInterrupted()) {
										fCloseRequested = true;
									}
									return fCloseRequested;
								}

								@Override
								public boolean isReferenced(String id) throws IOException {
									try {
										return workspaceQuery.files().exists(id);
									} catch (java.sql.SQLException ex) {
										throw new IOException(ex);
									}
								}
							});

							if (adaptTo(ClusterController.class).isClusterEnabled() && !fCloseRequested) {
								ClusterJournal.purgeCommitMarkers(
										Adaptables.getAdapter(workspace, Connection.class),
										COMMIT_MARKER_RETENTION_MILLIS);
							}

							workspaceQuery.commit();

							// One batch per transaction: the first run after an
							// upgrade meets every entry written since the workspace
							// was created.
							long before = System.currentTimeMillis() - JOURNAL_RETENTION_MILLIS;
							long purged = 0;
							while (!fCloseRequested) {
								int removed = workspaceQuery.journal().purge(before, JOURNAL_PURGE_BATCH_SIZE);
								workspaceQuery.commit();
								purged += removed;
								if (removed < JOURNAL_PURGE_BATCH_SIZE) {
									break;
								}
							}
							if (purged > 0) {
								Activator.getDefault().getLogger(WorkspaceGarbageCollection.class).info("Purged " + purged
										+ " journal entries of the workspace '" + fWorkspaceProvider.getWorkspaceName() + "'.");
							}

							// Only a run that got to the end counts: one cut
							// short by a shutdown is made up for after the start.
							if (!fCloseRequested) {
								workspaceQuery.maintenance().setLastCompleted(TASK_NAME, System.currentTimeMillis());
								workspaceQuery.commit();
							}
						} catch (Throwable ex) {
							try {
								workspaceQuery.rollback();
							} catch (Throwable ignore) {}
							throw ex;
						}
					}
				} catch (Throwable ex) {
					Activator.getDefault().getLogger(WorkspaceGarbageCollection.class).error("An error occurred while performing garbage collection.", ex);
				}
			}
		}
	}

}
