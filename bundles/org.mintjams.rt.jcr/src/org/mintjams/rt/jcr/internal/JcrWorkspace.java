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
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.jcr.AccessDeniedException;
import javax.jcr.InvalidItemStateException;
import javax.jcr.InvalidSerializedDataException;
import javax.jcr.ItemExistsException;
import javax.jcr.ItemNotFoundException;
import javax.jcr.NamespaceRegistry;
import javax.jcr.NoSuchWorkspaceException;
import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.PathNotFoundException;
import javax.jcr.Property;
import javax.jcr.PropertyIterator;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.UnsupportedRepositoryOperationException;
import javax.jcr.ValueFactory;
import javax.jcr.lock.LockException;
import javax.jcr.lock.LockManager;
import javax.jcr.nodetype.ConstraintViolationException;
import javax.jcr.nodetype.NodeType;
import javax.jcr.nodetype.NodeTypeManager;
import javax.jcr.nodetype.PropertyDefinition;
import javax.jcr.observation.ObservationManager;
import javax.jcr.query.QueryManager;
import javax.jcr.security.AccessControlManager;
import javax.jcr.security.Privilege;
import javax.jcr.version.Version;
import javax.jcr.version.VersionException;
import javax.jcr.version.VersionManager;

import org.mintjams.jcr.JcrPath;
import org.mintjams.jcr.NamespaceProvider;
import org.mintjams.jcr.SessionFamily;
import org.mintjams.jcr.UncheckedRepositoryException;
import org.mintjams.jcr.security.IdentityProvider;
import org.mintjams.jcr.security.PrincipalProvider;
import org.mintjams.jcr.security.UserPrincipal;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.jcr.internal.lock.JcrLock;
import org.mintjams.rt.jcr.internal.lock.JcrLockManager;
import org.mintjams.rt.jcr.internal.nodetype.JcrNodeTypeManager;
import org.mintjams.rt.jcr.internal.observation.JcrObservationManager;
import org.mintjams.rt.jcr.internal.query.JcrQueryManager;
import org.mintjams.rt.jcr.internal.security.JcrAccessControlManager;
import org.mintjams.rt.jcr.internal.security.JcrIdentityProvider;
import org.mintjams.rt.jcr.internal.security.JcrPrincipalProvider;
import org.mintjams.rt.jcr.internal.security.ServicePrincipal;
import org.mintjams.rt.jcr.internal.version.JcrVersionManager;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;
import org.mintjams.tools.collections.AdaptableMap;
import org.mintjams.tools.io.Closer;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.sql.Query;
import org.xml.sax.ContentHandler;

public class JcrWorkspace implements org.mintjams.jcr.Workspace, Closeable, Adaptable {

	private final UserPrincipal fUserPrincipal;
	private final JcrWorkspaceProvider fWorkspaceProvider;
	private final SessionIdentifier fSessionIdentifier;
	private final Closer fCloser = Closer.create();
	private JcrSession fSession;
	private JcrNamespaceRegistry fNamespaceRegistry;
	private JcrNamespaceProvider fNamespaceProvider;
	private JcrNodeTypeManager fNodeTypeManager;
	private JcrValueFactory fValueFactory;
	private JcrAccessControlManager fAccessControlManager;
	private JcrLockManager fLockManager;
	private JcrVersionManager fVersionManager;
	private JcrQueryManager fQueryManager;
	private JcrObservationManager fObservationManager;
	private Connection fConnection;
	private WorkspaceQuery fWorkspaceQuery;
	private PrincipalProvider fPrincipalProvider;
	private IdentityProvider fIdentityProvider;
	/** The family the session joined when it opened, and its depth there. Guarded by the provider's active sessions. */
	private SessionFamily fFamily;
	private int fDepth;

	private JcrWorkspace(UserPrincipal principal, JcrWorkspaceProvider workspaceProvider) {
		fUserPrincipal = principal;
		fWorkspaceProvider = workspaceProvider;
		fSessionIdentifier = SessionIdentifier.create(principal);
	}

	public static JcrWorkspace create(UserPrincipal principal, JcrWorkspaceProvider workspaceProvider) {
		return new JcrWorkspace(principal, workspaceProvider);
	}

	/**
	 * Records the family the session joined when it opened. Called by the
	 * provider once the session is counted.
	 */
	void joinFamily(SessionFamily family, int depth) {
		fFamily = family;
		fDepth = depth;
		family.opened(depth);
	}

	/**
	 * Takes the session out of its family. Called by the provider when the
	 * session stops being counted.
	 */
	void leaveFamily() {
		SessionFamily family = fFamily;
		if (family != null) {
			fFamily = null;
			family.closed(fDepth);
		}
	}

	/**
	 * The family the session belongs to, so that work done on its behalf on
	 * another thread opens its sessions there; the current one if the session
	 * has none (it is not open).
	 */
	public SessionFamily getSessionFamily() {
		SessionFamily family = fFamily;
		return (family != null) ? family : SessionFamily.current();
	}

	public JcrWorkspace open() throws IOException, SQLException {
		fCloser.add(new Closeable() {
			@Override
			public void close() throws IOException {
				try {
					fWorkspaceProvider.closeSession(JcrWorkspace.this);
				} catch (Throwable ignore) {}
			}
		});

		fConnection = fWorkspaceProvider.getConnection(fUserPrincipal);
		fCloser.add(new Closeable() {
			@Override
			public void close() throws IOException {
				try {
					fConnection.close();
				} catch (Throwable ignore) {}
			}
		});

		fWorkspaceQuery = WorkspaceQuery.create(this);
		fCloser.add(new Closeable() {
			@Override
			public void close() throws IOException {
				try {
					fWorkspaceQuery.items().unlockSessionScopedLocks();
					fWorkspaceQuery.commit();
				} catch (Throwable ignore) {
				} finally {
					try {
						fWorkspaceQuery.rollback();
					} catch (Throwable ignore) {}
				}
			}
		});
		fCloser.add(new Closeable() {
			@Override
			public void close() throws IOException {
				try {
					fWorkspaceQuery.rollback();
				} catch (Throwable ignore) {}
			}
		});

		fSession = JcrSession.create(fUserPrincipal, this);
		fNamespaceRegistry = JcrNamespaceRegistry.create(this);
		fNamespaceProvider = JcrNamespaceProvider.create(this);
		fNodeTypeManager = JcrNodeTypeManager.create(this);
		fValueFactory = JcrValueFactory.create(this);
		fAccessControlManager = JcrAccessControlManager.create(this).load();
		fVersionManager = JcrVersionManager.create(this);
		fLockManager = JcrLockManager.create(this).load();
		fQueryManager = JcrQueryManager.create(this);
		fObservationManager = JcrObservationManager.create(this);
		fPrincipalProvider = JcrPrincipalProvider.create(this);
		fIdentityProvider = JcrIdentityProvider.create(this);

		return this;
	}

	@Override
	public void clone(String srcWorkspace, String srcAbsPath, String destAbsPath, boolean removeExisting)
			throws NoSuchWorkspaceException, ConstraintViolationException, VersionException, AccessDeniedException,
			PathNotFoundException, ItemExistsException, LockException, RepositoryException {
		throw new UnsupportedRepositoryOperationException("Not implemented yet.");
	}

	@Override
	public void copy(String srcAbsPath, String destAbsPath) throws ConstraintViolationException, VersionException,
			AccessDeniedException, PathNotFoundException, ItemExistsException, LockException, RepositoryException {
		Node item = getSession().getNode(srcAbsPath);
		checkItemState(item);

		// Normalize paths
		JcrPath srcPath = JcrPath.valueOf(srcAbsPath).with(adaptTo(NamespaceProvider.class));
		JcrPath destPath = JcrPath.valueOf(destAbsPath).with(adaptTo(NamespaceProvider.class));

		// The destination introduces a new node name; its namespace must be registered.
		JCRs.checkNamespaceRegistered(JcrPath.valueOf(destAbsPath).getName().toString(), getNamespaceRegistry());

		// Check root copy
		if (srcPath.isRoot()) {
			throw new RepositoryException("Cannot copy the root node.");
		}

		// Check cyclic copy
		if (destPath.equals(srcPath) || destPath.isDescendantOf(srcPath)) {
			throw new RepositoryException("Cannot copy a node to itself or its descendant: " + srcAbsPath + " -> " + destAbsPath);
		}

		// Check existence
		if (!fSession.nodeExists(srcPath.toString())) {
			throw new PathNotFoundException("Source node not found: " + srcAbsPath);
		}
		if (fSession.nodeExists(destPath.toString())) {
			throw new ItemExistsException("Destination node already exists: " + destAbsPath);
		}
		if (!fSession.nodeExists(destPath.getParent().toString())) {
			throw new PathNotFoundException("Destination parent node not found: " + destPath.getParent().toString());
		}

		// Check node types
		Node srcNode = getNode(srcPath.toString());
		Node destParentNode = getNode(destPath.getParent().toString());
		if (!srcNode.isNodeType(NodeType.NT_FOLDER) && !srcNode.isNodeType(NodeType.NT_FILE)) {
			throw new ConstraintViolationException("Source node must be of type nt:folder or nt:file: " + srcAbsPath);
		}
		if (!destParentNode.isNodeType(NodeType.NT_FOLDER)) {
			throw new ConstraintViolationException("Destination parent node must be of type nt:folder: " + destPath.getParent().toString());
		}

		// Check permissions
		fSession.checkPrivileges(destPath.getParent().toString(), Privilege.JCR_ADD_CHILD_NODES);

		// The destination parent gains a child: it must not be checked in.
		((JcrNode) destParentNode).checkCheckedOut();

		// Check locks
		JcrLock srcLock = null;
		try {
			srcLock = (JcrLock) adaptTo(JcrLockManager.class).getLock(srcAbsPath);
		} catch (LockException ignore) {}
		if (srcLock != null && !srcLock.isLockOwner()) {
			throw new LockException("Source node is locked: " + srcAbsPath);
		}
		JcrLock destParentLock = null;
		try {
			destParentLock = (JcrLock) adaptTo(JcrLockManager.class).getLock(destPath.getParent().toString());
		} catch (LockException ignore) {}
		if (destParentLock != null && !destParentLock.isLockOwner() && destParentLock.isDeep()) {
			throw new LockException("Destination parent node is locked: " + destPath.getParent().toString());
		}

		// Perform copy
		try (JcrWorkspace workspace = adaptTo(JcrWorkspaceProvider.class)
				.createSession(new ServicePrincipal(fUserPrincipal.getName()), this)) {
			for (String lockToken : getLockManager().getLockTokens()) {
				workspace.getLockManager().addLockToken(lockToken);
			}

			copyTree(workspace.getSession().getNode(srcAbsPath), destAbsPath);

			workspace.getSession().save();
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	/**
	 * Copies the node and everything beneath it to the destination path. The
	 * copies are written through the source node's session, so they belong to
	 * that session's transaction: {@link #copy(String, String)} runs this in a
	 * session of its own and saves at once, {@link JcrSession#copy(String, String)}
	 * in the caller's session, where the copy waits for the caller's save.
	 * Children the session cannot read are not seen and not copied.
	 *
	 * @return the number of nodes copied below the root of the copy
	 */
	int copyTree(Node srcItem, String destAbsPath) throws RepositoryException, IOException, SQLException {
		WorkspaceQuery workspaceQuery = Adaptables.getAdapter(srcItem, WorkspaceQuery.class);

		String primaryType = srcItem.getPrimaryNodeType().getName();
		String[] mixinTypes = Arrays.stream(srcItem.getMixinNodeTypes())
				.map(e -> {
					return e.getName();
				})
				.filter(e -> {
					if (e.equals(workspaceQuery.getResolved(NodeType.MIX_SIMPLE_VERSIONABLE))
							|| e.equals(workspaceQuery.getResolved(NodeType.MIX_VERSIONABLE))) {
						return false;
					}
					return true;
				})
				.toArray(String[]::new);
		List<String> propertyNames = new ArrayList<>();
		{
			List<String> nodeNames = new ArrayList<>();
			nodeNames.add(primaryType);
			nodeNames.addAll(Arrays.asList(mixinTypes));
			NodeTypeManager ntm = srcItem.getSession().getWorkspace().getNodeTypeManager();
			for (String type : nodeNames) {
				for (PropertyDefinition e : ntm.getNodeType(type).getPropertyDefinitions()) {
					if (e.getName().equals("*")) {
						continue;
					}
					if (propertyNames.contains(e.getName())) {
						continue;
					}
					propertyNames.add(e.getName());
				}
			}
		}

		AdaptableMap<String, Object> destItemData;
		try {
			Map<String, Object> definition = new HashMap<>();
			definition.put("path", destAbsPath);
			definition.put("primaryType", primaryType);
			definition.put("mixinTypes", mixinTypes);
			destItemData = workspaceQuery.items().createNode(definition);
		} catch (UncheckedRepositoryException ex) {
			throw ex.getCause();
		}

		String destItemId = destItemData.getString("item_id");
		for (PropertyIterator i = srcItem.getProperties(); i.hasNext();) {
			Property p = i.nextProperty();

			if (p.getName().startsWith(JcrNamespaceRegistry.PREFIX_JCR + ":")) {
				if (!propertyNames.contains(p.getName())) {
					continue;
				}
			}

			if (p.isMultiple()) {
				workspaceQuery.items().setProperty(destItemId, p.getName(), p.getType(), p.getValues());
			} else {
				workspaceQuery.items().setProperty(destItemId, p.getName(), p.getType(), p.getValue());
			}
		}

		int copied = 0;
		for (NodeIterator i = srcItem.getNodes(); i.hasNext();) {
			Node childItem = i.nextNode();
			copied += 1 + copyTree(childItem,
					workspaceQuery.getResolved(JcrPath.valueOf(destAbsPath)).resolve(childItem.getName()).toString());
		}
		return copied;
	}

	@Override
	public void copy(String srcWorkspace, String srcAbsPath, String destAbsPath)
			throws NoSuchWorkspaceException, ConstraintViolationException, VersionException, AccessDeniedException,
			PathNotFoundException, ItemExistsException, LockException, RepositoryException {
		throw new UnsupportedRepositoryOperationException("Cross-workspace copy is not supported.");
	}

	@Override
	public void createWorkspace(String name)
			throws AccessDeniedException, UnsupportedRepositoryOperationException, RepositoryException {
		createWorkspace(name, null);
	}

	@Override
	public void createWorkspace(String name, String srcWorkspace) throws AccessDeniedException,
			UnsupportedRepositoryOperationException, NoSuchWorkspaceException, RepositoryException {
		if (srcWorkspace != null) {
			throw new UnsupportedRepositoryOperationException("Creating a workspace from a source workspace is not supported.");
		}

		checkWorkspaceManagementPermission();
		adaptTo(JcrRepository.class).createWorkspace(name);
	}

	@Override
	public void deleteWorkspace(String name) throws AccessDeniedException, UnsupportedRepositoryOperationException,
			NoSuchWorkspaceException, RepositoryException {
		checkWorkspaceManagementPermission();
		adaptTo(JcrRepository.class).deleteWorkspace(name);
	}

	/**
	 * Workspace management is a repository-wide operation, so it is not
	 * governed by any node's ACL: it is reserved for administrative
	 * sessions — admin, system, and service principals — which the access
	 * control manager already trusts with full privileges everywhere.
	 */
	private void checkWorkspaceManagementPermission() throws AccessDeniedException {
		if (fSession.isAdmin() || fSession.isSystem() || fSession.isService()) {
			return;
		}

		throw new AccessDeniedException("Workspace management requires administrative privileges.");
	}

	@Override
	public String[] getAccessibleWorkspaceNames() throws RepositoryException {
		return adaptTo(JcrRepository.class).getAvailableWorkspaceNames();
	}

	@Override
	public ContentHandler getImportContentHandler(String parentAbsPath, int uuidBehavior) throws PathNotFoundException,
			ConstraintViolationException, VersionException, LockException, AccessDeniedException, RepositoryException {
		throw new UnsupportedRepositoryOperationException("Importing XML is not supported.");
	}

	@Override
	public LockManager getLockManager() throws UnsupportedRepositoryOperationException, RepositoryException {
		return fLockManager;
	}

	@Override
	public String getName() {
		return fWorkspaceProvider.getWorkspaceName();
	}

	@Override
	public NamespaceRegistry getNamespaceRegistry() throws RepositoryException {
		return fNamespaceRegistry;
	}

	@Override
	public NodeTypeManager getNodeTypeManager() throws RepositoryException {
		return adaptTo(JcrNodeTypeManager.class);
	}

	@Override
	public ObservationManager getObservationManager()
			throws UnsupportedRepositoryOperationException, RepositoryException {
		return fObservationManager;
	}

	@Override
	public QueryManager getQueryManager() throws RepositoryException {
		return fQueryManager;
	}

	@Override
	public Session getSession() {
		return fSession;
	}

	@Override
	public VersionManager getVersionManager() throws UnsupportedRepositoryOperationException, RepositoryException {
		return fVersionManager;
	}

	@Override
	public PrincipalProvider getPrincipalProvider() {
		return fPrincipalProvider;
	}

	@Override
	public IdentityProvider getIdentityProvider() {
		return fIdentityProvider;
	}

	@Override
	public void importXML(String parentAbsPath, InputStream in, int uuidBehavior) throws IOException, VersionException,
			PathNotFoundException, ItemExistsException, ConstraintViolationException, InvalidSerializedDataException,
			LockException, AccessDeniedException, RepositoryException {
		throw new UnsupportedRepositoryOperationException("Importing XML is not supported.");
	}

	@Override
	public void move(String srcAbsPath, String destAbsPath) throws ConstraintViolationException, VersionException,
			AccessDeniedException, PathNotFoundException, ItemExistsException, LockException, RepositoryException {
		Node item = fSession.getNode(srcAbsPath);
		checkItemState(item);

		// Normalize paths
		JcrPath srcPath = JcrPath.valueOf(srcAbsPath).with(adaptTo(NamespaceProvider.class));
		JcrPath destPath = JcrPath.valueOf(destAbsPath).with(adaptTo(NamespaceProvider.class));

		// The destination introduces a new node name; its namespace must be registered.
		JCRs.checkNamespaceRegistered(JcrPath.valueOf(destAbsPath).getName().toString(), getNamespaceRegistry());

		// Check root move
		if (srcPath.isRoot()) {
			throw new RepositoryException("Cannot move the root node.");
		}

		// Check cyclic move
		if (destPath.equals(srcPath) || destPath.isDescendantOf(srcPath)) {
			throw new RepositoryException("Cannot move a node to itself or its descendant: " + srcAbsPath + " -> " + destAbsPath);
		}

		// Check existence
		if (!fSession.nodeExists(srcPath.toString())) {
			throw new PathNotFoundException("Source node not found: " + srcAbsPath);
		}
		if (fSession.nodeExists(destPath.toString())) {
			throw new ItemExistsException("Destination node already exists: " + destAbsPath);
		}
		if (!fSession.nodeExists(destPath.getParent().toString())) {
			throw new PathNotFoundException("Destination parent node not found: " + destPath.getParent().toString());
		}

		// Check node types
		Node srcNode = getNode(srcPath.toString());
		Node destParentNode = getNode(destPath.getParent().toString());
		if (!srcNode.isNodeType(NodeType.NT_FOLDER) && !srcNode.isNodeType(NodeType.NT_FILE)) {
			throw new ConstraintViolationException("Source node must be of type nt:folder or nt:file: " + srcAbsPath);
		}
		if (!destParentNode.isNodeType(NodeType.NT_FOLDER)) {
			throw new ConstraintViolationException("Destination parent node must be of type nt:folder: " + destPath.getParent().toString());
		}

		// Check permissions
		fSession.checkPrivileges(srcPath.toString(), Privilege.JCR_REMOVE_NODE);
		fSession.checkPrivileges(srcPath.getParent().toString(), Privilege.JCR_REMOVE_CHILD_NODES);
		fSession.checkPrivileges(destPath.getParent().toString(), Privilege.JCR_ADD_CHILD_NODES);

		// Both parents change: neither may be checked in. The node itself may be.
		((JcrNode) srcNode).checkParentCheckedOut();
		((JcrNode) destParentNode).checkCheckedOut();

		// Check locks
		JcrLock srcLock = null;
		try {
			srcLock = (JcrLock) adaptTo(JcrLockManager.class).getLock(srcAbsPath);
		} catch (LockException ignore) {}
		if (srcLock != null && !srcLock.isLockOwner()) {
			throw new LockException("Source node is locked: " + srcAbsPath);
		}
		JcrLock destParentLock = null;
		try {
			destParentLock = (JcrLock) adaptTo(JcrLockManager.class).getLock(destPath.getParent().toString());
		} catch (LockException ignore) {}
		if (destParentLock != null && !destParentLock.isLockOwner() && destParentLock.isDeep()) {
			throw new LockException("Destination parent node is locked: " + destPath.getParent().toString());
		}

		// Perform move
		try (JcrWorkspace workspace = adaptTo(JcrWorkspaceProvider.class)
				.createSession(new ServicePrincipal(fUserPrincipal.getName()), this)) {
			for (String lockToken : getLockManager().getLockTokens()) {
				workspace.getLockManager().addLockToken(lockToken);
			}

			WorkspaceQuery workspaceQuery = Adaptables.getAdapter(workspace, WorkspaceQuery.class);
			workspaceQuery.items().moveNode(srcAbsPath, destAbsPath);

			workspace.getSession().save();
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	@Override
	public void restore(Version[] versions, boolean removeExisting)
			throws ItemExistsException, UnsupportedRepositoryOperationException, VersionException, LockException,
			InvalidItemStateException, RepositoryException {
		fVersionManager.restore(versions, removeExisting);
	}

	public boolean isLive() {
		try {
			return (fConnection != null && !fConnection.isClosed());
		} catch (SQLException ex) {
			throw Cause.create(ex).wrap(IllegalStateException.class);
		}
	}

	public <CloseableType extends Closeable> CloseableType add(CloseableType closeable) {
		return fCloser.register(closeable);
	}

	public <CloseableType extends Closeable> CloseableType remove(CloseableType closeable) {
		return fCloser.unregister(closeable);
	}

	public Node getNode(String absPath) throws PathNotFoundException, RepositoryException {
		absPath = JcrPath.valueOf(absPath).with(adaptTo(NamespaceProvider.class)).toString();
		AdaptableMap<String, Object> itemData = fWorkspaceQuery.getCachedNode(absPath);
		if (itemData == null) {
			long revision = fWorkspaceQuery.getNodeCacheRevision();
			try (Query.Result result = fWorkspaceQuery.items().collectNodes(absPath)) {
				for (AdaptableMap<String, Object> data : result) {
					fWorkspaceQuery.cacheNode(data, revision);
					if (data.getString("item_path").equals(absPath)) {
						itemData = data;
					}
				}
			} catch (IOException | SQLException ex) {
				throw Cause.create(ex).wrap(RepositoryException.class);
			}

			if (itemData == null) {
				throw new PathNotFoundException(absPath);
			}
		}

		return JcrNode.create(itemData, fSession);
	}

	public Node getNodeByIdentifier(String id) throws ItemNotFoundException, RepositoryException {
		AdaptableMap<String, Object> itemData = fWorkspaceQuery.getCachedNodeByIdentifier(id);
		if (itemData == null) {
			long revision = fWorkspaceQuery.getNodeCacheRevision();
			try (Query.Result result = fWorkspaceQuery.items().collectNodesByIdentifier(id)) {
				for (AdaptableMap<String, Object> data : result) {
					fWorkspaceQuery.cacheNode(data, revision);
					if (data.getString("item_id").equals(id)) {
						itemData = data;
					}
				}
			} catch (IOException | SQLException ex) {
				throw Cause.create(ex).wrap(RepositoryException.class);
			}

			if (itemData == null) {
				throw new ItemNotFoundException(id);
			}
		}

		return JcrNode.create(itemData, fSession);
	}

	@Override
	public void close() throws IOException {
		fCloser.close();
	}

	@Override
	public int hashCode() {
		return (JcrWorkspace.class.getSimpleName() + "|" + fSessionIdentifier.hashCode()).hashCode();
	}

	@Override
	public boolean equals(Object obj) {
		if (this == obj) {
			return true;
		}
		if (obj == null) {
			return false;
		}
		if (!(obj instanceof JcrWorkspace)) {
			return false;
		}
		return (hashCode() == obj.hashCode());
	}

	private void checkItemState(Node item) throws RepositoryException {
		if (item.isNew() || item.isModified()) {
			throw new InvalidItemStateException("Node '" + item.getPath() + "' has unsaved changes.");
		}

		for (NodeIterator i = item.getNodes(); i.hasNext();) {
			checkItemState(i.nextNode());
		}
	}

	@SuppressWarnings("unchecked")
	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		if (adapterType.equals(SessionIdentifier.class)) {
			return (AdapterType) fSessionIdentifier;
		}

		if (adapterType.equals(Connection.class)) {
			return (AdapterType) fConnection;
		}

		if (adapterType.equals(WorkspaceQuery.class)) {
			return (AdapterType) fWorkspaceQuery;
		}

		if (adapterType.equals(Session.class) || adapterType.equals(org.mintjams.jcr.Session.class) || adapterType.equals(JcrSession.class)) {
			return (AdapterType) fSession;
		}

		if (adapterType.equals(NamespaceRegistry.class) || adapterType.equals(JcrNamespaceRegistry.class)) {
			return (AdapterType) fNamespaceRegistry;
		}

		if (adapterType.equals(NamespaceProvider.class) || adapterType.equals(JcrNamespaceProvider.class)) {
			return (AdapterType) fNamespaceProvider;
		}

		if (adapterType.equals(NodeTypeManager.class) || adapterType.equals(JcrNodeTypeManager.class)) {
			return (AdapterType) fNodeTypeManager;
		}

		if (adapterType.equals(ValueFactory.class) || adapterType.equals(JcrValueFactory.class)) {
			return (AdapterType) fValueFactory;
		}

		if (adapterType.equals(AccessControlManager.class) || adapterType.equals(JcrAccessControlManager.class)) {
			return (AdapterType) fAccessControlManager;
		}

		if (adapterType.equals(LockManager.class) || adapterType.equals(JcrLockManager.class)) {
			return (AdapterType) fLockManager;
		}

		if (adapterType.equals(VersionManager.class) || adapterType.equals(JcrVersionManager.class)) {
			return (AdapterType) fVersionManager;
		}

		if (adapterType.equals(ObservationManager.class) || adapterType.equals(JcrObservationManager.class)) {
			return (AdapterType) fObservationManager;
		}

		if (adapterType.equals(PrincipalProvider.class) || adapterType.equals(JcrPrincipalProvider.class)) {
			return (AdapterType) fPrincipalProvider;
		}

		if (adapterType.equals(IdentityProvider.class) || adapterType.equals(JcrIdentityProvider.class)) {
			return (AdapterType) fIdentityProvider;
		}

		if (adapterType.equals(org.mintjams.jcr.WorkspaceManager.class)) {
			// Opening and closing workspaces is repository-wide management, held
			// to the same administrative sessions as creating and deleting them.
			if (fSession.isAdmin() || fSession.isSystem() || fSession.isService()) {
				return (AdapterType) adaptTo(JcrRepository.class);
			}
			return null;
		}

		return Adaptables.getAdapter(fWorkspaceProvider, adapterType);
	}

}
