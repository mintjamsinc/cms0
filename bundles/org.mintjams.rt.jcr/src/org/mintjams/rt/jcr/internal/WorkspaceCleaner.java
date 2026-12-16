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

import org.mintjams.rt.jcr.internal.cluster.ClusterController;
import org.mintjams.rt.jcr.internal.security.SystemPrincipal;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;

/**
 * Removes the blobs of binary values that were replaced or removed, and
 * their {@code jcr_files} rows, after the transaction that marked them
 * deleted has committed.
 *
 * <p>In a cluster a deleted blob is kept for
 * {@link #CLUSTER_RETENTION_MILLIS} first. Every node caches the values it
 * has read and learns of another node's commit a moment later — longer when
 * it is busy, or was just started — so until then a read on that node still
 * goes by the value that names the old blob. The blob and its row must be
 * there for it: the reader gets the previous content, as it does for every
 * other property, rather than an error. A standalone server has no such
 * reader (its cache is corrected by the commit itself) and removes at once.
 *
 * <p>An instance is opened once and closed once: after {@link #close()} it
 * stays closed, and the next start creates a new instance. Do not open
 * it again.
 */
public class WorkspaceCleaner implements Closeable, Adaptable {

	/** How long a deleted blob stays in the storage the nodes of a cluster share. */
	public static final long CLUSTER_RETENTION_MILLIS = 5 * 60 * 1000L;
	/** When to look again for rows a run had to leave although they were due. */
	private static final long RETRY_MILLIS = 5000L;

	private final JcrWorkspaceProvider fWorkspaceProvider;
	private Thread fThread;
	private boolean fCloseRequested;
	private final Object fLock = new Object();
	/**
	 * Set by a commit, and from the start: rows marked before this node
	 * stopped, or by a node that is gone, wait for no commit of their own.
	 */
	private boolean fCommitPending = true;
	/** When the next run is due (epoch milliseconds), or 0 while none is planned. */
	private long fNextRun;

	private WorkspaceCleaner(JcrWorkspaceProvider workspaceProvider) {
		fWorkspaceProvider = workspaceProvider;
	}

	public static WorkspaceCleaner create(JcrWorkspaceProvider workspaceProvider) {
		return new WorkspaceCleaner(workspaceProvider);
	}

	public WorkspaceCleaner open() {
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

	public WorkspaceCleaner comitted() {
		synchronized (fLock) {
			fCommitPending = true;
			fLock.notifyAll();
		}

		return this;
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

	/** How long a deleted blob is kept before it is removed. */
	private long retention() {
		return adaptTo(ClusterController.class).isClusterEnabled() ? CLUSTER_RETENTION_MILLIS : 0;
	}

	/** Plans a run for the given time, unless an earlier one is planned. Called with the lock held. */
	private void plan(long when) {
		if (fNextRun == 0 || when < fNextRun) {
			fNextRun = when;
		}
	}

	private class Task implements Runnable {
		@Override
		public void run() {
			while (!fCloseRequested) {
				if (Thread.interrupted()) {
					fCloseRequested = true;
					break;
				}
				long retention = retention();
				synchronized (fLock) {
					while (!fCloseRequested) {
						long now = System.currentTimeMillis();
						// What a commit marked deleted is due once it has been
						// kept long enough. A commit that arrives while a run
						// is cleaning is not lost: it plans the next run.
						if (fCommitPending) {
							fCommitPending = false;
							plan(now + retention);
						}
						if (fNextRun != 0 && now >= fNextRun) {
							fNextRun = 0;
							break;
						}
						try {
							if (fNextRun == 0) {
								fLock.wait();
							} else {
								fLock.wait(fNextRun - now);
							}
						} catch (InterruptedException ignore) {}
					}
				}

				if (fCloseRequested) {
					continue;
				}

				try {
					// Deleted blobs are removed from storage shared by every
					// cluster node, so only one node may clean at a time; a
					// skipped run is picked up again on the next commit.
					ClusterController.Lease lease = adaptTo(ClusterController.class)
							.tryLock("blob-cleaner", ClusterController.LEASE_TTL_MILLIS);
					if (lease == null) {
						continue;
					}

					try (lease; JcrWorkspace workspace = fWorkspaceProvider.createSession(new SystemPrincipal())) {
						WorkspaceQuery workspaceQuery = Adaptables.getAdapter(workspace, WorkspaceQuery.class);
						try {
							long earliest = workspaceQuery.files().clean(new WorkspaceQuery.QueryMonitor() {
								@Override
								public boolean isCancelled() {
									return fCloseRequested;
								}
							}, System.currentTimeMillis() - retention);
							workspaceQuery.commit();
							if (earliest >= 0) {
								// Rows are left: not due yet, or due and locked
								// by a transaction that was still running.
								synchronized (fLock) {
									plan(Math.max(earliest + retention, System.currentTimeMillis() + RETRY_MILLIS));
								}
							}
						} catch (Throwable ex) {
							try {
								workspaceQuery.rollback();
							} catch (Throwable ignore) {}
							throw ex;
						}
					}
				} catch (Throwable ex) {
					Activator.getDefault().getLogger(WorkspaceCleaner.class).error("An error occurred while processing the cleaning task.", ex);
				}
			}
		}
	}

}
