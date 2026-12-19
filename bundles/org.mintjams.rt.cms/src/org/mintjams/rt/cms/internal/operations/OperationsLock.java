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

package org.mintjams.rt.cms.internal.operations;

import javax.jcr.Node;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.lock.LockException;
import javax.jcr.lock.LockManager;
import javax.jcr.nodetype.NodeType;

import org.mintjams.jcr.JcrPath;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;

/**
 * The cluster-wide lock that serializes the writes to the workspace records
 * under {@link OperationNodes#WORKSPACES_ROOT}.
 *
 * <p>The operations (the lifecycle jobs, the Webtop requests) and every
 * node's {@link WorkspaceReconciler} write the same records, each in its own
 * session. Unserialized, two of them could create the same record at once
 * (one fails with "already exists"), or remove a record while another writes
 * under it (the database detects a deadlock and rolls one back). Each writer
 * takes this lock, reads what it decides on, writes, saves, and releases it,
 * so the writes come one after the other on the whole cluster.
 *
 * <p>The lock is a session-scoped JCR lock on
 * {@code /var/lock/operations/workspaces}, held with a service session of its
 * own. It is kept out of the records, so taking it raises no event the
 * reconciler would answer. It is held for the time of one write: never while
 * a workspace opens, starts or closes. A node that dies holding it keeps it
 * for {@link #TIMEOUT_SECONDS} at most.
 */
final class OperationsLock implements AutoCloseable {

	static final String LOCK_ROOT = "/var/lock/operations";
	static final String LOCK_PATH = LOCK_ROOT + "/workspaces";
	/** How long a node that died holding the lock keeps it. */
	private static final long TIMEOUT_SECONDS = 60L;
	/** How long a writer waits; longer than the timeout, so the lock of a node that died expires meanwhile. */
	private static final long WAIT_MILLIS = 90_000L;
	private static final long RETRY_INTERVAL_MILLIS = 100L;
	private static final String SYSTEM_WORKSPACE_NAME = "system";

	private Session fSession;

	private OperationsLock(Session session) {
		fSession = session;
	}

	/**
	 * Takes the lock, waiting while another writer holds it.
	 *
	 * @throws LockException when the lock could not be taken in time
	 */
	static OperationsLock take() throws RepositoryException {
		Session session = CmsService.getRepository().login(new CmsServiceCredentials(), SYSTEM_WORKSPACE_NAME);
		try {
			prepare(session);
			LockManager lockManager = session.getWorkspace().getLockManager();
			long deadline = System.currentTimeMillis() + WAIT_MILLIS;
			for (;;) {
				try {
					lockManager.lock(LOCK_PATH, false, true, TIMEOUT_SECONDS, null);
					return new OperationsLock(session);
				} catch (LockException held) {
					if (System.currentTimeMillis() >= deadline) {
						throw new LockException("Another writer has held " + LOCK_PATH + " for over "
								+ (WAIT_MILLIS / 1000L) + " seconds.");
					}
				}
				try {
					Thread.sleep(RETRY_INTERVAL_MILLIS);
				} catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					throw new LockException("Interrupted while waiting for " + LOCK_PATH + ".");
				}
			}
		} catch (Throwable ex) {
			logoutQuietly(session);
			throw ex;
		}
	}

	/**
	 * Creates the lock node, lockable, when it is missing. Two nodes may create
	 * it at the same moment: the one whose save fails uses the other's.
	 */
	private static void prepare(Session session) throws RepositoryException {
		if (session.nodeExists(LOCK_PATH) && session.getNode(LOCK_PATH).isNodeType(NodeType.MIX_LOCKABLE)) {
			return;
		}
		try {
			Node folder = JCRs.getOrCreateFolder(JcrPath.valueOf(LOCK_ROOT), session);
			String name = LOCK_PATH.substring(LOCK_ROOT.length() + 1);
			Node file = JCRs.exists(folder, name) ? folder.getNode(name) : JCRs.createFile(folder, name);
			// JCRs creates nodes without mix:lockable.
			if (!file.isNodeType(NodeType.MIX_LOCKABLE)) {
				file.addMixin(NodeType.MIX_LOCKABLE);
			}
			session.save();
		} catch (RepositoryException ex) {
			session.refresh(false);
			if (!session.nodeExists(LOCK_PATH) || !session.getNode(LOCK_PATH).isNodeType(NodeType.MIX_LOCKABLE)) {
				throw ex;
			}
		}
	}

	/** Releases the lock. Never fails: a lock that could not be released goes with the session. */
	@Override
	public void close() {
		Session session = fSession;
		fSession = null;
		if (session == null) {
			return;
		}
		try {
			session.getWorkspace().getLockManager().unlock(LOCK_PATH);
		} catch (Throwable ex) {
			CmsService.getLogger(OperationsLock.class).warn("Could not release " + LOCK_PATH
					+ "; it goes when the session closes.", ex);
		}
		logoutQuietly(session);
	}

	private static void logoutQuietly(Session session) {
		try {
			session.logout();
		} catch (Throwable ignore) {}
	}

}
