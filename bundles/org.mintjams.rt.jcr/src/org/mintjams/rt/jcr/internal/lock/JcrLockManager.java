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

package org.mintjams.rt.jcr.internal.lock;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.jcr.AccessDeniedException;
import javax.jcr.InvalidItemStateException;
import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.PathNotFoundException;
import javax.jcr.RepositoryException;
import javax.jcr.UnsupportedRepositoryOperationException;
import javax.jcr.lock.Lock;
import javax.jcr.lock.LockException;
import javax.jcr.lock.LockManager;
import javax.jcr.nodetype.NodeType;

import org.mintjams.jcr.JcrPath;
import org.mintjams.jcr.Session;
import org.mintjams.jcr.security.Privilege;
import org.mintjams.rt.jcr.internal.JcrWorkspace;
import org.mintjams.rt.jcr.internal.JcrWorkspaceProvider;
import org.mintjams.rt.jcr.internal.WorkspaceQuery;
import org.mintjams.rt.jcr.internal.security.SystemPrincipal;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;
import org.mintjams.tools.collections.AdaptableMap;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;
import org.mintjams.tools.sql.Query;

public class JcrLockManager implements LockManager, Adaptable {

	private final JcrWorkspace fWorkspace;
	private final List<String> fLockTokens = new ArrayList<>();

	private JcrLockManager(JcrWorkspace workspace) {
		fWorkspace = workspace;
	}

	public static JcrLockManager create(JcrWorkspace workspace) {
		return new JcrLockManager(workspace);
	}

	@Override
	public void addLockToken(String lockToken) throws LockException, RepositoryException {
		if (Strings.isEmpty(lockToken)) {
			throw new IllegalArgumentException("Invalid lock token: " + lockToken);
		}

		if (fLockTokens.contains(lockToken)) {
			return;
		}

		fLockTokens.add(lockToken);
	}

	@Override
	public Lock getLock(String absPath)
			throws PathNotFoundException, LockException, AccessDeniedException, RepositoryException {
		try {
			return JcrLock.create(getWorkspaceQuery().items().getLock(absPath), fWorkspace.getSession());
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	@Override
	public String[] getLockTokens() throws RepositoryException {
		return fLockTokens.toArray(String[]::new);
	}

	@Override
	public boolean holdsLock(String absPath) throws PathNotFoundException, RepositoryException {
		try {
			return getLock(absPath).getNode().getPath().equals(JcrPath.valueOf(absPath).toString());
		} catch (LockException ignore) {
			return false;
		}
	}

	@Override
	public boolean isLocked(String absPath) throws PathNotFoundException, RepositoryException {
		try {
			getLock(absPath);
			return true;
		} catch (LockException ignore) {
			return false;
		}
	}

	@Override
	public Lock lock(String absPath, boolean isDeep, boolean isSessionScoped, long timeoutHint, String ownerInfo)
			throws LockException, PathNotFoundException, AccessDeniedException, InvalidItemStateException,
			RepositoryException {
		Node item = fWorkspace.getSession().getNode(absPath);
		if (!item.isNodeType(NodeType.MIX_LOCKABLE)) {
			throw new UnsupportedRepositoryOperationException("Node '" + absPath + "' is not " + NodeType.MIX_LOCKABLE);
		}
		adaptTo(Session.class).checkPrivileges(absPath, Privilege.JCR_LOCK_MANAGEMENT);
		checkItemState(item);
		// Check for existing lock on the item
		JcrLock lock = null;
		try {
			lock = (JcrLock) adaptTo(JcrLockManager.class).getLock(absPath);
		} catch (LockException ignore) {}
		if (lock != null) {
			throw new LockException("Node '" + absPath + "' is locked.");
		}
		// Check for locks on descendants if isDeep is true
		if (isDeep) {
			long count;
			try {
				count = getWorkspaceQuery().items().countNotOwnedLocksInDescendants(absPath);
			} catch (IOException | SQLException ex) {
				throw Cause.create(ex).wrap(RepositoryException.class);
			}
			if (count > 0) {
				throw new LockException("A descendant node of node '" + absPath + "' is locked.");
			}
		}

		try (JcrWorkspace workspace = adaptTo(JcrWorkspaceProvider.class).createSession(new SystemPrincipal(fWorkspace.getSession().getUserID()), fWorkspace)) {
			WorkspaceQuery workspaceQuery = Adaptables.getAdapter(workspace, WorkspaceQuery.class);

			// The acquiring session's identifier, not the throwaway system
			// session's: unlockSessionScopedLocks() matches on that column when
			// the acquiring session closes, so recording the system session
			// would leave every session-scoped lock held until its timeout
			// expired.
			String sessionIdentifier = isSessionScoped ? getWorkspaceQuery().getSessionIdentifier().toString() : null;

			AdaptableMap<String, Object> lockData = workspaceQuery.items().createLock(item.getIdentifier(), isDeep,
					sessionIdentifier, timeoutHint, ownerInfo);
			addLockToken(lockData.getString("lock_token"));

			workspace.getSession().save();

			return JcrLock.create(lockData, fWorkspace.getSession());
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	@Override
	public void removeLockToken(String lockToken) throws LockException, RepositoryException {
		if (Strings.isEmpty(lockToken)) {
			throw new IllegalArgumentException("Invalid lock token: " + lockToken);
		}

		if (!fLockTokens.contains(lockToken)) {
			throw new LockException("Invalid lock token: " + lockToken);
		}

		fLockTokens.remove(lockToken);
	}

	@Override
	public void unlock(String absPath) throws PathNotFoundException, LockException, AccessDeniedException,
			InvalidItemStateException, RepositoryException {
		Node item = fWorkspace.getSession().getNode(absPath);
		adaptTo(Session.class).checkPrivileges(absPath, Privilege.JCR_LOCK_MANAGEMENT);
		checkItemState(item);
		JcrLock lock = null;
		try {
			lock = (JcrLock) adaptTo(JcrLockManager.class).getLock(absPath);
		} catch (LockException ignore) {}
		if (lock == null) {
			// Asked only of a node that holds no lock: an earlier release could
			// take mix:lockable away under a lock (a checkout undone, a version
			// restored), and that lock has to be released like any other.
			if (!item.isNodeType(NodeType.MIX_LOCKABLE)) {
				throw new UnsupportedRepositoryOperationException("Node '" + absPath + "' is not " + NodeType.MIX_LOCKABLE);
			}
			throw new LockException("Node '" + absPath + "' is not locked.");
		}

		try (JcrWorkspace workspace = adaptTo(JcrWorkspaceProvider.class).createSession(new SystemPrincipal(fWorkspace.getSession().getUserID()), fWorkspace)) {
			WorkspaceQuery workspaceQuery = Adaptables.getAdapter(workspace, WorkspaceQuery.class);

			if (!lock.getNode().getIdentifier().equals(item.getIdentifier())) {
				throw new LockException("Node '" + absPath + "' is locked on node '" + lock.getNode().getPath() + "'.");
			}

			if (!Arrays.asList(fWorkspace.getLockManager().getLockTokens()).contains(lock.getLockToken())) {
				if (!canTakeLockToken(lock)) {
					throw new LockException("Could not unlock node '" + absPath + "'.");
				}
				addLockToken(lock.getLockToken());
			}

			workspaceQuery.items().unlock(item.getIdentifier(), lock.getLockToken());

			workspace.getSession().save();
			removeLockToken(lock.getLockToken());
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	/**
	 * Whether this session may take the token of a lock it does not hold, to
	 * release the lock on its owner's behalf.
	 * <p>
	 * An administrator may, for an open-scoped lock: such a lock is released by
	 * its owner alone, so one whose owner is away, or no longer exists, would
	 * otherwise stay for good. The token is taken when the administrator unlocks
	 * and not before, so an administrator's session is refused a write to a
	 * locked node like anyone else's. A session-scoped lock is left to the
	 * session that holds it: it goes when that session closes or its timeout
	 * passes.
	 */
	private boolean canTakeLockToken(JcrLock lock) throws RepositoryException {
		if (lock.isSessionScoped()) {
			return false;
		}
		Session session = adaptTo(Session.class);
		return session.isAdmin() || session.isSystem();
	}

	/**
	 * Loads the lock tokens this session inherits from its principal.
	 * <p>
	 * An open-scoped lock outlives the session that took it, so its token must be
	 * inherited per principal — otherwise nobody could ever release it. A
	 * session-scoped lock means "held by that one session" (JSR-283), so its token
	 * stays with the acquiring session: inheriting it would let a second session
	 * running as the same user unlock, and write through, a critical section
	 * someone else is inside. {@code JcrAction.addLockToken} already makes that
	 * distinction; this is the same rule applied at login.
	 */
	public JcrLockManager load() throws IOException {
		String sessionIdentifier = getWorkspaceQuery().getSessionIdentifier().toString();
		try (Query.Result result = getWorkspaceQuery().items().listLockTokens()) {
			for (AdaptableMap<String, Object> r : result) {
				String lockToken = r.getString("lock_token");
				if (Strings.isEmpty(lockToken) || fLockTokens.contains(lockToken)) {
					continue;
				}
				String lockSessionIdentifier = r.getString("session_id");
				if (Strings.isNotEmpty(lockSessionIdentifier) && !lockSessionIdentifier.equals(sessionIdentifier)) {
					continue;
				}
				fLockTokens.add(lockToken);
			}
			return this;
		} catch (SQLException ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	/**
	 * Extends the lease on a lock this session holds, so that a finite
	 * {@code timeoutSeconds} can act as a failover-detection window rather than a
	 * budget for how long the work may run.
	 * <p>
	 * The token pins the exact claim the caller believes it holds: if the lock
	 * expired and was re-acquired by someone else in the meantime, the row no
	 * longer carries this token and the refresh fails instead of silently
	 * extending a stranger's lease. Like {@code lock} and {@code unlock}, the row
	 * is written through a dedicated system session, so a refresh neither joins
	 * nor disturbs the caller's transaction.
	 */
	public void refresh(String absPath, String lockToken) throws LockException, PathNotFoundException,
			AccessDeniedException, RepositoryException {
		if (Strings.isEmpty(lockToken)) {
			throw new IllegalArgumentException("Invalid lock token: " + lockToken);
		}

		Node item = fWorkspace.getSession().getNode(absPath);
		adaptTo(Session.class).checkPrivileges(absPath, Privilege.JCR_LOCK_MANAGEMENT);

		try (JcrWorkspace workspace = adaptTo(JcrWorkspaceProvider.class)
				.createSession(new SystemPrincipal(fWorkspace.getSession().getUserID()), fWorkspace)) {
			WorkspaceQuery workspaceQuery = Adaptables.getAdapter(workspace, WorkspaceQuery.class);
			int count = workspaceQuery.items().refreshLock(item.getIdentifier(), lockToken);
			if (count == 0) {
				throw new LockException("Could not refresh the lock on node '" + absPath + "'.");
			}

			workspace.getSession().save();
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	private void checkItemState(Node item) throws RepositoryException {
		if (item.isNew() || item.isModified()) {
			throw new InvalidItemStateException("Node '" + item.getPath() + "' has unsaved changes.");
		}

		for (NodeIterator i = item.getNodes(); i.hasNext();) {
			checkItemState(i.nextNode());
		}
	}

	private WorkspaceQuery getWorkspaceQuery() {
		return adaptTo(WorkspaceQuery.class);
	}

	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		return Adaptables.getAdapter(fWorkspace, adapterType);
	}

}
