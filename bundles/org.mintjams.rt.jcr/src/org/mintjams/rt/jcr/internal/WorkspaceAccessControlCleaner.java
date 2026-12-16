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
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

import org.mintjams.jcr.security.PrincipalUnavailableException;
import org.mintjams.rt.jcr.internal.cluster.ClusterController;
import org.mintjams.rt.jcr.internal.security.SystemPrincipal;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;

/**
 * The workspace's daily cleaning of access control entries: removes the
 * entries that name a user, group or role that no longer exists.
 *
 * <p>Deleting a principal removes its entries at once, in the workspaces that
 * are running (see {@link JcrWorkspaceProvider#removePrincipals}). That leaves
 * the entries of a principal deleted before that was so, of a profile removed
 * directly in the repository, and of a workspace that was not running at the
 * time. This task finds them: it asks, for every name the access control
 * lists of the workspace hold, whether a principal is known by it
 * ({@link Activator#hasPrincipal}), and removes the entries of the names for
 * which the answer is no.
 *
 * <p>Only a definite no removes an entry. When the question cannot be
 * answered — a principal provider is not running, the identity store cannot
 * be read ({@link PrincipalUnavailableException}) — the run stops where it
 * is, changes nothing more, is not recorded, and is tried again after
 * {@link #RETRY_MILLIS}: an identity store that is away for a while must not
 * cost the entries of everyone it holds. This is also why the task does not
 * run while the workspace starts but {@link #STARTUP_DELAY_MILLIS} after,
 * when the services that answer the question have had the time to start.
 *
 * <p>The schedule is that of {@link WorkspaceGarbageCollection}: a run is due
 * {@link #INTERVAL_MILLIS} after the last one that ran to its end, and at once
 * on a workspace where none ever has; when that was is recorded in the
 * workspace's database ({@code jcr_maintenance}), so a restart does not start
 * the wait over and the nodes of a cluster share one schedule.
 *
 * <p>An instance is opened once and closed once: after {@link #close()} it
 * stays closed, and the next start creates a new instance. Do not open
 * it again.
 */
public class WorkspaceAccessControlCleaner implements Closeable, Adaptable {

	/** The name under which the task records its runs. */
	private static final String TASK_NAME = "access-control-cleaning";
	/** The lease that keeps the task to one node of a cluster at a time. */
	private static final String LEASE_NAME = "access-control-cleaner";

	/** How long after one run the next is due. */
	private static final long INTERVAL_MILLIS = 24L * 60 * 60 * 1000;
	/** How long a node leaves a due run alone after it has started. */
	private static final long STARTUP_DELAY_MILLIS = 10 * 60 * 1000L;
	/** How long before a run that failed, could not ask, or that another node holds the lease for, is looked at again. */
	private static final long RETRY_MILLIS = 60 * 60 * 1000L;
	/** How long a "no such principal" is acted on before the question is asked again. */
	private static final long ABSENCE_VALID_MILLIS = 60 * 1000L;

	private final JcrWorkspaceProvider fWorkspaceProvider;
	private Thread fThread;
	private volatile boolean fCloseRequested;
	private final Object fLock = new Object();

	private WorkspaceAccessControlCleaner(JcrWorkspaceProvider workspaceProvider) {
		fWorkspaceProvider = workspaceProvider;
	}

	public static WorkspaceAccessControlCleaner create(JcrWorkspaceProvider workspaceProvider) {
		return new WorkspaceAccessControlCleaner(workspaceProvider);
	}

	public WorkspaceAccessControlCleaner open() {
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

	/** When the task last ran to its end, or -1 when it never has on this workspace. */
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

	private void recordCompleted() throws Exception {
		try (JcrWorkspace workspace = fWorkspaceProvider.createSession(new SystemPrincipal())) {
			WorkspaceQuery workspaceQuery = Adaptables.getAdapter(workspace, WorkspaceQuery.class);
			try {
				workspaceQuery.maintenance().setLastCompleted(TASK_NAME, System.currentTimeMillis());
				workspaceQuery.commit();
			} catch (Throwable ex) {
				try {
					workspaceQuery.rollback();
				} catch (Throwable ignore) {}
				throw ex;
			}
		}
	}

	/**
	 * One run's answers to "is the principal of this entry gone?". Accepts a
	 * name only on a definite no; the first time the question cannot be
	 * answered ends the run ({@link #isStopped()}), and from then on no name
	 * is accepted.
	 */
	private class Sweep implements Predicate<String> {
		private final Set<String> fKnown = new HashSet<>();
		private final Map<String, Long> fGone = new HashMap<>();
		private Throwable fUnavailable;

		@Override
		public boolean test(String name) {
			if (name == null || isStopped() || fKnown.contains(name)) {
				return false;
			}

			// A principal may be created under the name while the run goes on:
			// a "no" is good for a short while only, so that the answer that
			// removes an entry is a recent one.
			long now = System.currentTimeMillis();
			Long asked = fGone.get(name);
			if (asked != null && now - asked < ABSENCE_VALID_MILLIS) {
				return true;
			}

			try {
				if (Activator.getDefault().hasPrincipal(name)) {
					fGone.remove(name);
					fKnown.add(name);
					return false;
				}
				fGone.put(name, now);
				return true;
			} catch (Throwable ex) {
				// PrincipalUnavailableException, or anything else that keeps
				// the question from being answered: not a "no".
				fUnavailable = ex;
				return false;
			}
		}

		boolean isStopped() {
			if (Thread.currentThread().isInterrupted()) {
				fCloseRequested = true;
			}
			return fCloseRequested || fUnavailable != null;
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
					if (fCloseRequested) {
						break;
					}
					Activator.getDefault().getLogger(WorkspaceAccessControlCleaner.class).warn("Could not read when the access control entries of the workspace '"
							+ fWorkspaceProvider.getWorkspaceName() + "' were last cleaned.", ex);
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
					// The nodes of a cluster share the access control entries, so
					// one of them cleans; the others look again later, and find
					// the run recorded.
					ClusterController.Lease lease = adaptTo(ClusterController.class)
							.tryLock(LEASE_NAME, ClusterController.LEASE_TTL_MILLIS);
					if (lease == null) {
						continue;
					}

					try (lease) {
						// Looked at again now that the lease is held: another
						// node may have finished the run between this node's
						// look at the record and its taking the lease.
						long last = lastCompleted();
						if (last >= 0 && last + INTERVAL_MILLIS > System.currentTimeMillis()) {
							continue;
						}

						Sweep sweep = new Sweep();
						int count = fWorkspaceProvider.removePrincipals(sweep, sweep::isStopped);

						if (count > 0) {
							Activator.getDefault().getLogger(WorkspaceAccessControlCleaner.class).info("Removed the access control entries naming "
									+ new TreeSet<>(sweep.fGone.keySet()) + ", which no user, group or role is known by, from "
									+ count + " item(s) of the workspace '" + fWorkspaceProvider.getWorkspaceName() + "'.");
						}
						if (sweep.fUnavailable != null) {
							// Not a "no": nothing more was removed, and the run
							// does not count.
							Activator.getDefault().getLogger(WorkspaceAccessControlCleaner.class).warn("The access control entries of the workspace '"
									+ fWorkspaceProvider.getWorkspaceName() + "' were not cleaned: whether their principals exist"
									+ " cannot be told at the moment. Trying again in " + (RETRY_MILLIS / 60000) + " minutes.",
									sweep.fUnavailable);
							continue;
						}

						// Only a run that got to the end counts: one cut short
						// by a shutdown is made up for after the start.
						if (!fCloseRequested) {
							recordCompleted();
						}
					}
				} catch (Throwable ex) {
					if (fCloseRequested) {
						break;
					}
					Activator.getDefault().getLogger(WorkspaceAccessControlCleaner.class).error("An error occurred while cleaning the access control entries.", ex);
				}
			}
		}
	}

}
