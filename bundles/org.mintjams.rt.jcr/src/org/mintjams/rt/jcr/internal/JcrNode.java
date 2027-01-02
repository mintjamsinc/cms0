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

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.UnaryOperator;

import javax.jcr.AccessDeniedException;
import javax.jcr.Binary;
import javax.jcr.InvalidItemStateException;
import javax.jcr.InvalidLifecycleTransitionException;
import javax.jcr.Item;
import javax.jcr.ItemExistsException;
import javax.jcr.ItemNotFoundException;
import javax.jcr.NamespaceException;
import javax.jcr.ItemVisitor;
import javax.jcr.MergeException;
import javax.jcr.NoSuchWorkspaceException;
import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.PathNotFoundException;
import javax.jcr.Property;
import javax.jcr.PropertyIterator;
import javax.jcr.PropertyType;
import javax.jcr.ReferentialIntegrityException;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.UnsupportedRepositoryOperationException;
import javax.jcr.Value;
import javax.jcr.ValueFormatException;
import javax.jcr.lock.Lock;
import javax.jcr.lock.LockException;
import javax.jcr.nodetype.ConstraintViolationException;
import javax.jcr.nodetype.NoSuchNodeTypeException;
import javax.jcr.nodetype.NodeDefinition;
import javax.jcr.nodetype.NodeType;
import javax.jcr.nodetype.NodeTypeManager;
import javax.jcr.security.Privilege;
import javax.jcr.version.ActivityViolationException;
import javax.jcr.version.Version;
import javax.jcr.version.VersionException;
import javax.jcr.version.VersionHistory;

import org.mintjams.jcr.JcrName;
import org.mintjams.jcr.JcrPath;
import org.mintjams.jcr.NamespaceProvider;
import org.mintjams.jcr.UncheckedRepositoryException;
import org.mintjams.jcr.util.ExpressionContext;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.jcr.internal.lock.JcrLockManager;
import org.mintjams.rt.jcr.internal.nodetype.JcrNodeTypeManager;
import org.mintjams.rt.jcr.internal.version.JcrVersion;
import org.mintjams.rt.jcr.internal.version.JcrVersionHistory;
import org.mintjams.rt.jcr.internal.version.JcrVersionManager;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;
import org.mintjams.tools.collections.AdaptableMap;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;
import org.mintjams.tools.sql.Query;

public class JcrNode implements org.mintjams.jcr.Node, Adaptable {

	private final AdaptableMap<String, Object> fItemData;
	private final JcrSession fSession;

	private JcrNode(AdaptableMap<String, Object> itemData, JcrSession session) {
		fItemData = itemData;
		fSession = session;
	}

	public static JcrNode create(AdaptableMap<String, Object> itemData, JcrSession session) {
		return new JcrNode(itemData, session);
	}

	@Override
	public void accept(ItemVisitor mixinName) throws RepositoryException {
		// TODO Auto-generated method stub

	}

	@Override
	public Item getAncestor(int visitor) throws ItemNotFoundException, AccessDeniedException, RepositoryException {
		// TODO Auto-generated method stub
		return null;
	}

	@Override
	public int getDepth() throws RepositoryException {
		String path = getPath();
		if (path.equals("/")) {
			return 0;
		}

		return path.substring(1).split("/").length;
	}

	@Override
	public String getName() throws RepositoryException {
		if (isRootNode()) {
			return "";
		}

		return JcrPath.valueOf(getPath()).getName().toString();
	}

	@Override
	public Node getParent() throws ItemNotFoundException, AccessDeniedException, RepositoryException {
		if (isRootNode()) {
			throw new ItemNotFoundException("This item is the root node.");
		}

		return fSession.getNodeByIdentifier(fItemData.getString("parent_item_id"));
	}

	@Override
	public String getPath() throws RepositoryException {
		return fItemData.getString("item_path");
	}

	@Override
	public Session getSession() throws RepositoryException {
		return fSession;
	}

	@Override
	public boolean isModified() {
		try {
			return getWorkspaceQuery().items().nodeIsModified(getIdentifier());
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IllegalStateException.class);
		}
	}

	@Override
	public boolean isNew() {
		try {
			return getWorkspaceQuery().items().nodeIsNew(getIdentifier());
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IllegalStateException.class);
		}
	}

	@Override
	public boolean isNode() {
		return true;
	}

	@Override
	public boolean isSame(Item otherItem) throws RepositoryException {
		return equals(otherItem);
	}

	@Override
	public void refresh(boolean keepChanges) throws InvalidItemStateException, RepositoryException {
		throw new UnsupportedRepositoryOperationException();
	}

	@Override
	public void remove() throws VersionException, LockException, ConstraintViolationException, AccessDeniedException,
			RepositoryException {
		remove(options -> {
			return options;
		});
	}

	public void remove(UnaryOperator<Map<String, Object>> op) throws VersionException, LockException,
			ConstraintViolationException, AccessDeniedException, RepositoryException {
		remove(op, false);
	}

	/**
	 * @param descendant whether this node goes because an ancestor is being
	 *        removed: only the root of the removal changes a node that stays,
	 *        its parent, so only there must the parent be checked out.
	 */
	private void remove(UnaryOperator<Map<String, Object>> op, boolean descendant) throws VersionException,
			LockException, ConstraintViolationException, AccessDeniedException, RepositoryException {
		Map<String, Object> options = new HashMap<>();
		options.put("identifier", getIdentifier());
		options.put("path", getPath());
		options = op.apply(options);
		ExpressionContext el = ExpressionContext.create().setVariable("options", options);

		if (!el.getBoolean("options.force")) {
			if (isNodeType(NodeType.NT_VERSION_HISTORY) || isNodeType(NodeType.NT_VERSION)
					|| isNodeType(NodeType.NT_FROZEN_NODE)) {
				JcrPath path = JcrPath.valueOf(JCRs.getVersionHistoryNode(this)
						.getProperty(JcrProperty.JCR_VERSIONABLE_UUID).getNode().getPath());
				fSession.checkPrivileges(path.getParent().toString(), Privilege.JCR_REMOVE_CHILD_NODES);
				fSession.checkPrivileges(path.toString(), Privilege.JCR_REMOVE_NODE);
			} else {
				JcrPath path = JcrPath.valueOf(getPath());
				fSession.checkPrivileges(path.getParent().toString(), Privilege.JCR_REMOVE_CHILD_NODES);
				fSession.checkPrivileges(path.toString(), Privilege.JCR_REMOVE_NODE);
				if (!descendant) {
					checkParentCheckedOut();
				}
			}
			checkRemovable();
			if (adaptTo(JcrNodeTypeManager.class).isProtectedNode(getName())) {
				throw new ConstraintViolationException("The node '" + getName() + "' is protected.");
			}
		}

		for (NodeIterator i = getNodes(); i.hasNext();) {
			JcrNode childItem = (JcrNode) i.nextNode();
			childItem.remove(op, true);
		}

		if (hasProperty(JcrProperty.JCR_VERSION_HISTORY)) {
			if (!el.getBoolean("options.leaveVersionHistory")) {
				((JcrNode) getProperty(JcrProperty.JCR_VERSION_HISTORY).getNode()).remove(opt -> {
					opt.put("force", true);
					return opt;
				});
			}
		}

		try {
			getWorkspaceQuery().items().removeNode(getIdentifier(), options);
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The set-based removal replaces the per-node checks of {@link #remove()}
	 * with a single check on the subtree root, so it is only taken when that
	 * check provably covers every descendant:
	 * <ul>
	 *   <li>the node is a plain {@code nt:file} or {@code nt:folder} — the
	 *       content-delete shapes this fast path is built for; version storage
	 *       and other special types keep the per-node semantics of
	 *       {@link #remove()};</li>
	 *   <li>privileges are uniform across the subtree: the session is
	 *       privileged, or no descendant carries its own access control entries
	 *       (and this transaction holds no uncommitted access control changes,
	 *       whose effect on descendants cannot be read from the workspace-wide
	 *       store);</li>
	 *   <li>no descendant is locked by another session — such a lock must fail
	 *       exactly at the locked node, which only the per-node path reports.</li>
	 * </ul>
	 * When a condition does not hold, nothing is touched and {@code -1} is
	 * returned so the caller can fall back to {@link #remove()}.
	 */
	@Override
	public long removeTree() throws RepositoryException {
		if (isRootNode()) {
			return -1;
		}
		if (!isNodeType(NodeType.NT_FILE) && !isNodeType(NodeType.NT_FOLDER)) {
			return -1;
		}

		// The same guards remove() applies to this node.
		JcrPath path = JcrPath.valueOf(getPath());
		fSession.checkPrivileges(path.getParent().toString(), Privilege.JCR_REMOVE_CHILD_NODES);
		fSession.checkPrivileges(path.toString(), Privilege.JCR_REMOVE_NODE);
		checkParentCheckedOut();
		checkRemovable();
		if (adaptTo(JcrNodeTypeManager.class).isProtectedNode(getName())) {
			throw new ConstraintViolationException("The node '" + getName() + "' is protected.");
		}

		WorkspaceQuery workspaceQuery = getWorkspaceQuery();
		if (!(fSession.isAdmin() || fSession.isSystem() || fSession.isService())) {
			if (workspaceQuery.isAccessControlAffected()) {
				return -1;
			}
			// hasEntriesUnder answers true conservatively while the store is stale.
			if (adaptTo(AccessControlStore.class).hasEntriesUnder(getPath())) {
				return -1;
			}
		}

		try {
			if (workspaceQuery.items().countNotOwnedLocksInDescendants(getPath()) > 0) {
				return -1;
			}

			return workspaceQuery.items().removeTree(getIdentifier());
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The conditions {@link #removeTree()} checks per subtree root are checked
	 * here as well, but the two that answer for a whole subtree — descendant
	 * access control entries and foreign locks — are answered once for this node.
	 * Every child and every descendant of a child lies under it, so one check
	 * covers the batch; a stray entry or lock anywhere below merely sends the
	 * whole batch to the per-node path, which is where it has to be reported
	 * from anyway.
	 */
	@Override
	public long removeChildTrees(Collection<javax.jcr.Node> children) throws RepositoryException {
		if (children == null || children.isEmpty()) {
			return 0;
		}

		// The guards remove() applies to the parent of a removed node.
		fSession.checkPrivileges(getPath(), Privilege.JCR_REMOVE_CHILD_NODES);
		checkCheckedOut();

		WorkspaceQuery workspaceQuery = getWorkspaceQuery();
		if (!(fSession.isAdmin() || fSession.isSystem() || fSession.isService())) {
			if (workspaceQuery.isAccessControlAffected()) {
				return -1;
			}
			// hasEntriesUnder answers true conservatively while the store is stale.
			if (adaptTo(AccessControlStore.class).hasEntriesUnder(getPath())) {
				return -1;
			}
		}

		String prefix = getPath();
		if (!prefix.endsWith("/")) {
			prefix += "/";
		}
		JcrNodeTypeManager nodeTypeManager = adaptTo(JcrNodeTypeManager.class);
		List<String> ids = new ArrayList<>();
		for (javax.jcr.Node child : children) {
			if (!(child instanceof JcrNode)) {
				return -1;
			}
			JcrNode childNode = (JcrNode) child;
			if (!childNode.getPath().equals(prefix + childNode.getName())) {
				throw new IllegalArgumentException("Node '" + childNode.getPath()
						+ "' is not a child of '" + getPath() + "'.");
			}
			// Removed earlier in this transaction: it would drop out of the
			// removal below anyway, and reading its type here would fail.
			if (!fSession.nodeExists(childNode.getPath())) {
				continue;
			}
			if (!childNode.isNodeType(NodeType.NT_FILE) && !childNode.isNodeType(NodeType.NT_FOLDER)) {
				return -1;
			}

			// The remaining guards remove() applies to the node itself. The lock
			// it checks with checkRemovable() is covered by the descendant lock
			// check below: this node's prefix matches every child.
			fSession.checkPrivileges(childNode.getPath(), Privilege.JCR_REMOVE_NODE);
			if (nodeTypeManager.isProtectedNode(childNode.getName())) {
				throw new ConstraintViolationException("The node '" + childNode.getName() + "' is protected.");
			}
			ids.add(childNode.getIdentifier());
		}
		if (ids.isEmpty()) {
			return 0;
		}

		try {
			if (workspaceQuery.items().countNotOwnedLocksInDescendants(getPath()) > 0) {
				return -1;
			}

			return workspaceQuery.items().removeTree(ids);
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	@Override
	public void save() throws AccessDeniedException, ItemExistsException, ConstraintViolationException,
			InvalidItemStateException, ReferentialIntegrityException, VersionException, LockException,
			NoSuchNodeTypeException, RepositoryException {
		throw new UnsupportedRepositoryOperationException();
	}

	@Override
	public void addMixin(String mixinName) throws NoSuchNodeTypeException, VersionException,
			ConstraintViolationException, LockException, RepositoryException {
		fSession.checkPrivileges(getPath(), Privilege.JCR_NODE_TYPE_MANAGEMENT);
		checkWritable();
		NodeType type = adaptTo(JcrNodeTypeManager.class).getNodeType(mixinName);
		// A checked-in node can be locked (JCR 2.0, 15.2.2: what is not versioned
		// stays writable), so it can be made lockable too: that adds nothing to
		// what a version records, and the first lock on a node needs it.
		if (!type.getName().equals(adaptTo(JcrNodeTypeManager.class).getNodeType(NodeType.MIX_LOCKABLE).getName())) {
			checkCheckedOut();
		}
		if (!type.isMixin()) {
			throw new NoSuchNodeTypeException("Node type '" + mixinName + "' is not mixin type.");
		}
		try {
			getWorkspaceQuery().items().addMixin(getIdentifier(), mixinName);
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	@Override
	public Node addNode(String relPath) throws ItemExistsException, PathNotFoundException, VersionException,
			ConstraintViolationException, LockException, RepositoryException {
		return addNode(relPath, null);
	}

	@Override
	public Node addNode(String relPath, String primaryNodeTypeName)
			throws ItemExistsException, PathNotFoundException, NoSuchNodeTypeException, LockException, VersionException,
			ConstraintViolationException, RepositoryException {
		fSession.checkPrivileges(getPath(), Privilege.JCR_ADD_CHILD_NODES);
		checkCanAddNode();
		checkCheckedOut();
		JcrPath path = JcrPath.valueOf(getPath()).resolve(relPath);
		validateNamePrefixRegistered(path.getName().toString());
		if (adaptTo(JcrNodeTypeManager.class).isProtectedNode(path.getName().toString())) {
			throw new ConstraintViolationException("The node '" + path.getName().toString() + "' is protected.");
		}
		try {
			Node node = JcrNode.create(getWorkspaceQuery().items().createNode(path.toString(), primaryNodeTypeName),
					fSession);
			if (primaryNodeTypeName != null) {
				fSession.checkPrivileges(node.getPath(), Privilege.JCR_NODE_TYPE_MANAGEMENT);
			}
			return node;
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	@Override
	public Node addNode(String relPath, String primaryNodeTypeName, String identifier)
			throws ItemExistsException, PathNotFoundException, NoSuchNodeTypeException, LockException, VersionException,
			ConstraintViolationException, RepositoryException {
		return addNode(relPath, primaryNodeTypeName, identifier, null);
	}

	@Override
	public Node addNode(String relPath, String primaryNodeTypeName, String identifier, java.util.Calendar created)
			throws ItemExistsException, PathNotFoundException, NoSuchNodeTypeException, LockException, VersionException,
			ConstraintViolationException, RepositoryException {
		if (Strings.isEmpty(identifier) && created == null) {
			// Neither identity nor a creation timestamp requested: identical to the
			// standard addNode.
			return addNode(relPath, primaryNodeTypeName);
		}
		fSession.checkPrivileges(getPath(), Privilege.JCR_ADD_CHILD_NODES);
		checkCanAddNode();
		checkCheckedOut();
		JcrPath path = JcrPath.valueOf(getPath()).resolve(relPath);
		validateNamePrefixRegistered(path.getName().toString());
		if (adaptTo(JcrNodeTypeManager.class).isProtectedNode(path.getName().toString())) {
			throw new ConstraintViolationException("The node '" + path.getName().toString() + "' is protected.");
		}
		if (!Strings.isEmpty(identifier)) {
			// The identifier must be free. Overwriting existing data is the caller's
			// decision (restore removes the colliding node first), never an implicit
			// side effect of preserving identity.
			try {
				fSession.getNodeByIdentifier(identifier);
				throw new ItemExistsException("A node with this identifier already exists: " + identifier);
			} catch (ItemNotFoundException notFound) {
				// free to use
			}
		}
		try {
			Map<String, Object> definition = new HashMap<>();
			definition.put("path", path.toString());
			definition.put("primaryType", primaryNodeTypeName);
			definition.put("mixinTypes", null);
			if (!Strings.isEmpty(identifier)) {
				definition.put("identifier", identifier);
			}
			if (created != null) {
				// Honoured for the protected jcr:created when the node carries
				// mix:created; ignored otherwise (the property would not exist).
				definition.put("created", created);
			}
			Node node = JcrNode.create(getWorkspaceQuery().items().createNode(definition), fSession);
			if (primaryNodeTypeName != null) {
				fSession.checkPrivileges(node.getPath(), Privilege.JCR_NODE_TYPE_MANAGEMENT);
			}
			return node;
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	@Override
	public boolean canAddMixin(String mixinName) throws NoSuchNodeTypeException, RepositoryException {
		try {
			checkWritable();
			checkCheckedOut();
			NodeType type = adaptTo(JcrNodeTypeManager.class).getNodeType(mixinName);
			if (!type.isMixin()) {
				return false;
			}
		} catch (Throwable ignore) {
			return false;
		}
		if (!fSession.hasPrivileges(getPath(), Privilege.JCR_NODE_TYPE_MANAGEMENT)) {
			return false;
		}
		for (NodeType type : getMixinNodeTypes()) {
			if (type.isNodeType(mixinName)) {
				return false;
			}
		}
		return true;
	}

	@Override
	public void cancelMerge(Version version) throws VersionException, InvalidItemStateException,
			UnsupportedRepositoryOperationException, RepositoryException {
		adaptTo(JcrVersionManager.class).cancelMerge(getPath(), version);
	}

	@Override
	public Version checkin() throws VersionException, UnsupportedRepositoryOperationException,
			InvalidItemStateException, LockException, RepositoryException {
		return adaptTo(JcrVersionManager.class).checkin(getPath());
	}

	@Override
	public void checkout() throws UnsupportedRepositoryOperationException, LockException, ActivityViolationException,
			RepositoryException {
		adaptTo(JcrVersionManager.class).checkout(getPath());
	}

	@Override
	public void doneMerge(Version version) throws VersionException, InvalidItemStateException,
			UnsupportedRepositoryOperationException, RepositoryException {
		adaptTo(JcrVersionManager.class).doneMerge(getPath(), version);
	}

	@Override
	public void followLifecycleTransition(String transition)
			throws UnsupportedRepositoryOperationException, InvalidLifecycleTransitionException, RepositoryException {
		// TODO Auto-generated method stub

	}

	@Override
	public String[] getAllowedLifecycleTransistions()
			throws UnsupportedRepositoryOperationException, RepositoryException {
		// TODO Auto-generated method stub
		return null;
	}

	@Override
	public Version getBaseVersion() throws UnsupportedRepositoryOperationException, RepositoryException {
		return adaptTo(JcrVersionManager.class).getBaseVersion(getPath());
	}

	@Override
	public String getCorrespondingNodePath(String workspaceName)
			throws ItemNotFoundException, NoSuchWorkspaceException, AccessDeniedException, RepositoryException {
		// TODO Auto-generated method stub
		return null;
	}

	@Override
	public NodeDefinition getDefinition() throws RepositoryException {
		if (isRootNode()) {
			return adaptTo(JcrNodeTypeManager.class).getRootNodeDefinition();
		}

		return JCRs.findChildNodeDefinition(getParent(), getName());
	}

	@Override
	public String getIdentifier() throws RepositoryException {
		return fItemData.getString("item_id");
	}

	@Override
	public int getIndex() throws RepositoryException {
		return 1;
	}

	@Override
	public Lock getLock()
			throws UnsupportedRepositoryOperationException, LockException, AccessDeniedException, RepositoryException {
		return adaptTo(JcrLockManager.class).getLock(getPath());
	}

	@Override
	public NodeType[] getMixinNodeTypes() throws RepositoryException {
		if (!hasProperty(Property.JCR_MIXIN_TYPES)) {
			return new NodeType[0];
		}

		try {
			return Arrays.stream(getProperty(Property.JCR_MIXIN_TYPES).getValues()).map(e -> {
				try {
					return adaptTo(NodeTypeManager.class).getNodeType(e.getString());
				} catch (RepositoryException ex) {
					throw new UncheckedRepositoryException(ex);
				}
			}).toArray(NodeType[]::new);
		} catch (UncheckedRepositoryException ex) {
			throw ex.getCause();
		}
	}

	@Override
	public Node getNode(String relPath) throws PathNotFoundException, RepositoryException {
		return fSession.getNode(JcrPath.valueOf(getPath()).resolve(relPath).toString());
	}

	@Override
	public NodeIterator getNodes() throws RepositoryException {
		return JcrNodeIterator.create(this);
	}

	@Override
	public NodeIterator getNodes(String namePattern) throws RepositoryException {
		List<String> globs = new ArrayList<>();
		for (String glob : namePattern.split("\\|")) {
			glob = Strings.trimToEmpty(glob);
			if (Strings.isEmpty(glob)) {
				throw new IllegalArgumentException("Invalid name pattern: " + namePattern);
			}
			globs.add(glob);
		}
		return getNodes(globs.toArray(String[]::new));
	}

	@Override
	public NodeIterator getNodes(String[] nameGlobs) throws RepositoryException {
		return JcrNodeIterator.create(this, nameGlobs);
	}

	@Override
	public Item getPrimaryItem() throws ItemNotFoundException, RepositoryException {
		// TODO Auto-generated method stub
		return null;
	}

	@Override
	public NodeType getPrimaryNodeType() throws RepositoryException {
		return adaptTo(NodeTypeManager.class).getNodeType(getProperty(Property.JCR_PRIMARY_TYPE).getString());
	}

	@Override
	public PropertyIterator getProperties() throws RepositoryException {
		return getProperties((String[]) null);
	}

	@Override
	public PropertyIterator getProperties(String namePattern) throws RepositoryException {
		List<String> globs = new ArrayList<>();
		for (String glob : namePattern.split("\\|")) {
			glob = Strings.trimToEmpty(glob);
			if (Strings.isEmpty(glob)) {
				throw new IllegalArgumentException("Invalid name pattern: " + namePattern);
			}
			globs.add(glob);
		}
		return getProperties(globs.toArray(String[]::new));
	}

	@Override
	public PropertyIterator getProperties(String[] nameGlobs) throws RepositoryException {
		return new CachedPropertyIterator(nameGlobs);
	}

	@Override
	public Property getProperty(String relPath) throws PathNotFoundException, RepositoryException {
		relPath = getWorkspaceQuery().getResolved(relPath);

		// Check if relPath contains node path separator
		int lastSlash = relPath.lastIndexOf('/');
		if (lastSlash > 0) {
			// relPath contains subnode path
			String nodePath = relPath.substring(0, lastSlash);
			String propertyName = relPath.substring(lastSlash + 1);

			// Resolve the subnode and get property from it
			Node targetNode = getNode(nodePath);
			return targetNode.getProperty(propertyName);
		}

		// Direct property on current node
		Map<String, AdaptableMap<String, Object>> properties = getCachedProperties();
		if (!properties.containsKey(relPath)) {
			throw new PathNotFoundException(getPath() + "/" + relPath);
		}
		return JcrProperty.create(properties.get(relPath), this);
	}

	@Override
	public PropertyIterator getReferences() throws RepositoryException {
		return getReferences((String) null);
	}

	@Override
	public PropertyIterator getReferences(String name) throws RepositoryException {
		return JcrReferencePropertyIterator.create(this, name, false);
	}

	@Override
	public NodeIterator getSharedSet() throws RepositoryException {
		// TODO Auto-generated method stub
		return null;
	}

	@Override
	public String getUUID() throws UnsupportedRepositoryOperationException, RepositoryException {
		return getIdentifier();
	}

	@Override
	public VersionHistory getVersionHistory() throws UnsupportedRepositoryOperationException, RepositoryException {
		return adaptTo(JcrVersionManager.class).getVersionHistory(getPath());
	}

	@Override
	public PropertyIterator getWeakReferences() throws RepositoryException {
		return getWeakReferences((String) null);
	}

	@Override
	public PropertyIterator getWeakReferences(String name) throws RepositoryException {
		return JcrReferencePropertyIterator.create(this, name, true);
	}

	@Override
	public boolean hasNode(String relPath) throws RepositoryException {
		return fSession.nodeExists(JcrPath.valueOf(getPath()).resolve(relPath).toString());
	}

	@Override
	public boolean hasNodes() throws RepositoryException {
		try {
			return getWorkspaceQuery().items().hasChildNodes(getIdentifier());
		} catch (SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	@Override
	public boolean hasProperties() throws RepositoryException {
		return !getCachedProperties().isEmpty();
	}

	@Override
	public boolean hasProperty(String relPath) throws RepositoryException {
		return getCachedProperties().containsKey(getWorkspaceQuery().getResolved(relPath));
	}

	@Override
	public boolean holdsLock() throws RepositoryException {
		return fSession.getWorkspace().getLockManager().holdsLock(getPath());
	}

	@Override
	public boolean isCheckedOut() throws RepositoryException {
		return adaptTo(JcrVersionManager.class).isCheckedOut(getPath());
	}

	@Override
	public boolean isLocked() throws RepositoryException {
		return fSession.getWorkspace().getLockManager().isLocked(getPath());
	}

	@Override
	public boolean isNodeType(String nodeTypeName) throws RepositoryException {
		nodeTypeName = JcrName.valueOf(nodeTypeName).with(adaptTo(NamespaceProvider.class)).toString();

		NodeType primaryType = getPrimaryNodeType();
		if (primaryType.isNodeType(nodeTypeName)) {
			return true;
		}

		for (NodeType mixinType : getMixinNodeTypes()) {
			if (mixinType.isNodeType(nodeTypeName)) {
				return true;
			}
		}

		return false;
	}

	@Override
	public Lock lock(boolean isDeep, boolean isSessionScoped) throws UnsupportedRepositoryOperationException,
			LockException, AccessDeniedException, InvalidItemStateException, RepositoryException {
		return fSession.getWorkspace().getLockManager().lock(getPath(), isDeep, isSessionScoped, -1, null);
	}

	@Override
	public NodeIterator merge(String srcWorkspace, boolean bestEffort) throws NoSuchWorkspaceException,
			AccessDeniedException, MergeException, LockException, InvalidItemStateException, RepositoryException {
		return adaptTo(JcrVersionManager.class).merge(getPath(), srcWorkspace, bestEffort);
	}

	@Override
	public void orderBefore(String srcChildRelPath, String destChildRelPath)
			throws UnsupportedRepositoryOperationException, VersionException, ConstraintViolationException,
			ItemNotFoundException, LockException, RepositoryException {
		// TODO Auto-generated method stub
		JcrPath path = JcrPath.valueOf(getPath());
		fSession.checkPrivileges(path.getParent().toString(), Privilege.JCR_REMOVE_CHILD_NODES);
		fSession.checkPrivileges(path.getParent().toString(), Privilege.JCR_ADD_CHILD_NODES);
	}

	@Override
	public void removeMixin(String mixinName) throws NoSuchNodeTypeException, VersionException,
			ConstraintViolationException, LockException, RepositoryException {
		fSession.checkPrivileges(getPath(), Privilege.JCR_NODE_TYPE_MANAGEMENT);
		checkWritable();
		checkCheckedOut();
		try {
			getWorkspaceQuery().items().removeMixin(getIdentifier(), mixinName);
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	@Override
	public void removeShare()
			throws VersionException, LockException, ConstraintViolationException, RepositoryException {
		// TODO Auto-generated method stub

	}

	@Override
	public void removeSharedSet()
			throws VersionException, LockException, ConstraintViolationException, RepositoryException {
		// TODO Auto-generated method stub

	}

	@Override
	public void restore(String versionName, boolean removeExisting) throws VersionException, ItemExistsException,
			UnsupportedRepositoryOperationException, LockException, InvalidItemStateException, RepositoryException {
		adaptTo(JcrVersionManager.class).restore(getPath(), versionName, removeExisting);
	}

	@Override
	public void restore(Version version, boolean removeExisting) throws VersionException, ItemExistsException,
			InvalidItemStateException, UnsupportedRepositoryOperationException, LockException, RepositoryException {
		adaptTo(JcrVersionManager.class).restore(getPath(), version, removeExisting);
	}

	@Override
	public void restore(Version version, String relPath, boolean removeExisting)
			throws PathNotFoundException, ItemExistsException, VersionException, ConstraintViolationException,
			UnsupportedRepositoryOperationException, LockException, InvalidItemStateException, RepositoryException {
		adaptTo(JcrVersionManager.class).restore(JcrPath.valueOf(getPath()).resolve(relPath).toString(), version,
				removeExisting);
	}

	@Override
	public void restoreByLabel(String versionLabel, boolean removeExisting)
			throws VersionException, ItemExistsException, UnsupportedRepositoryOperationException, LockException,
			InvalidItemStateException, RepositoryException {
		adaptTo(JcrVersionManager.class).restoreByLabel(getPath(), versionLabel, removeExisting);
	}

	@Override
	public void setPrimaryType(String nodeTypeName) throws NoSuchNodeTypeException, VersionException,
			ConstraintViolationException, LockException, RepositoryException {
		// TODO Auto-generated method stub
		fSession.checkPrivileges(getPath(), Privilege.JCR_NODE_TYPE_MANAGEMENT);
		checkWritable();
		checkCheckedOut();
		NodeType type = adaptTo(JcrNodeTypeManager.class).getNodeType(nodeTypeName);
		if (!type.isMixin()) {
			throw new NoSuchNodeTypeException("Node type '" + nodeTypeName + "' is mixin type.");
		}
	}

	@Override
	public Property setProperty(String name, Value value) throws ValueFormatException, VersionException, LockException,
			ConstraintViolationException, RepositoryException {
		return setProperty(name, value, PropertyType.UNDEFINED);
	}

	@Override
	public Property setProperty(String name, Value[] value) throws ValueFormatException, VersionException,
			LockException, ConstraintViolationException, RepositoryException {
		return setProperty(name, value, PropertyType.UNDEFINED);
	}

	@Override
	public Property setProperty(String name, String[] value) throws ValueFormatException, VersionException,
			LockException, ConstraintViolationException, RepositoryException {
		if (value == null) {
			return removePropertyIfExists(name);
		}
		return setProperty(name, getValueFactory().createValue(value), PropertyType.STRING);
	}

	@Override
	public Property setProperty(String name, String value) throws ValueFormatException, VersionException, LockException,
			ConstraintViolationException, RepositoryException {
		if (value == null) {
			return removePropertyIfExists(name);
		}
		return setProperty(name, getValueFactory().createValue(value), PropertyType.STRING);
	}

	@Override
	public Property setProperty(String name, InputStream value) throws ValueFormatException, VersionException,
			LockException, ConstraintViolationException, RepositoryException {
		if (value == null) {
			return removePropertyIfExists(name);
		}
		return setProperty(name, getValueFactory().createValue(value), PropertyType.BINARY);
	}

	@Override
	public Property setProperty(String name, Binary value) throws ValueFormatException, VersionException, LockException,
			ConstraintViolationException, RepositoryException {
		if (value == null) {
			return removePropertyIfExists(name);
		}
		return setProperty(name, getValueFactory().createValue(value), PropertyType.BINARY);
	}

	@Override
	public Property setProperty(String name, boolean value) throws ValueFormatException, VersionException,
			LockException, ConstraintViolationException, RepositoryException {
		return setProperty(name, getValueFactory().createValue(value), PropertyType.BOOLEAN);
	}

	@Override
	public Property setProperty(String name, double value) throws ValueFormatException, VersionException, LockException,
			ConstraintViolationException, RepositoryException {
		return setProperty(name, getValueFactory().createValue(value), PropertyType.DOUBLE);
	}

	@Override
	public Property setProperty(String name, BigDecimal value) throws ValueFormatException, VersionException,
			LockException, ConstraintViolationException, RepositoryException {
		if (value == null) {
			return removePropertyIfExists(name);
		}
		return setProperty(name, getValueFactory().createValue(value), PropertyType.DECIMAL);
	}

	@Override
	public Property setProperty(String name, long value) throws ValueFormatException, VersionException, LockException,
			ConstraintViolationException, RepositoryException {
		return setProperty(name, getValueFactory().createValue(value), PropertyType.LONG);
	}

	@Override
	public Property setProperty(String name, Calendar value) throws ValueFormatException, VersionException,
			LockException, ConstraintViolationException, RepositoryException {
		if (value == null) {
			return removePropertyIfExists(name);
		}
		return setProperty(name, getValueFactory().createValue(value), PropertyType.DATE);
	}

	@Override
	public Property setProperty(String name, Node value) throws ValueFormatException, VersionException, LockException,
			ConstraintViolationException, RepositoryException {
		if (value == null) {
			return removePropertyIfExists(name);
		}
		return setProperty(name, getValueFactory().createValue(value), PropertyType.REFERENCE);
	}

	@Override
	public Property setProperty(String name, Value value, int type) throws ValueFormatException, VersionException,
			LockException, ConstraintViolationException, RepositoryException {
		if (value == null) {
			return removePropertyIfExists(name);
		}

		fSession.checkPrivileges(getPath(), Privilege.JCR_MODIFY_PROPERTIES);
		checkWritable();
		checkCheckedOut();
		validateNamePrefixRegistered(name);
		if (adaptTo(JcrNodeTypeManager.class).isProtectedProperty(name)) {
			throw new ConstraintViolationException("Unable to set a value for a protected property: " + name);
		}
		if (type == PropertyType.UNDEFINED) {
			type = value.getType();
		}
		validateNamespaceRegistration(value, type);
		try {
			AdaptableMap<String, Object> updated = getWorkspaceQuery().items().setProperty(
					getIdentifier(),
					name,
					type,
					value);
			if (updated == null) {
				return null;
			}
			return JcrProperty.create(updated, this);
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	@Override
	public Property setProperty(String name, Value[] values, int type) throws ValueFormatException, VersionException,
			LockException, ConstraintViolationException, RepositoryException {
		// A null array removes the property; an empty one, or one of nulls only (null
		// elements are dropped), leaves a multi-valued property without values
		// (JCR 2.0, 10.4.2).
		if (values == null) {
			return removePropertyIfExists(name);
		}

		fSession.checkPrivileges(getPath(), Privilege.JCR_MODIFY_PROPERTIES);
		checkWritable();
		checkCheckedOut();
		validateNamePrefixRegistered(name);
		if (adaptTo(JcrNodeTypeManager.class).isProtectedProperty(name)) {
			throw new ConstraintViolationException("Unable to set a value for a protected property: " + name);
		}
		if (type == PropertyType.UNDEFINED) {
			for (Value v : values) {
				if (v != null) {
					type = v.getType();
					break;
				}
			}
			if (type == PropertyType.UNDEFINED) {
				// No value to take the type from.
				type = PropertyType.STRING;
			}
		}
		for (Value v : values) {
			validateNamespaceRegistration(v, type);
		}
		try {
			AdaptableMap<String, Object> updated = getWorkspaceQuery().items().setProperty(
					getIdentifier(),
					name,
					type,
					Arrays.stream(values).toArray(JcrValue[]::new));
			if (updated == null) {
				return null;
			}
			return JcrProperty.create(updated, this);
		} catch (IOException | SQLException ex) {
			throw Cause.create(ex).wrap(RepositoryException.class);
		}
	}

	@Override
	public Property setProperty(String name, String value, int type) throws ValueFormatException, VersionException,
			LockException, ConstraintViolationException, RepositoryException {
		if (value == null) {
			return removePropertyIfExists(name);
		}
		return setProperty(name, getValueFactory().createValue(value, type), type);
	}

	@Override
	public Property setProperty(String name, String[] values, int type) throws ValueFormatException, VersionException,
			LockException, ConstraintViolationException, RepositoryException {
		if (values == null) {
			return removePropertyIfExists(name);
		}
		return setProperty(name, getValueFactory().createValue(values, type), type);
	}

	/**
	 * setProperty with a null value removes the property (JCR 2.0, 10.4.2.1).
	 * Removing a property that does not exist is not an error.
	 */
	private Property removePropertyIfExists(String name) throws RepositoryException {
		if (hasProperty(name)) {
			getProperty(name).remove();
		}
		return null;
	}

	private void validateNamespaceRegistration(Value value, int type) throws RepositoryException {
		if (value == null) {
			return;
		}
		if (type != PropertyType.NAME && type != PropertyType.PATH) {
			return;
		}

		String stringValue = value.getString();
		if (type == PropertyType.NAME) {
			validateNamePrefixRegistered(stringValue);
		} else {
			// Split path into segments, respecting {namespaceURI} syntax
			boolean inBraces = false;
			StringBuilder segment = new StringBuilder();
			for (int i = 0; i < stringValue.length(); i++) {
				char c = stringValue.charAt(i);
				if (c == '{') {
					segment.append(c);
					inBraces = true;
				} else if (c == '}') {
					segment.append(c);
					inBraces = false;
				} else if (c == '/' && !inBraces) {
					String seg = segment.toString();
					if (!seg.isEmpty() && !seg.equals(".") && !seg.equals("..")) {
						validateNamePrefixRegistered(seg.replaceAll("\\[\\d+\\]$", ""));
					}
					segment = new StringBuilder();
				} else {
					segment.append(c);
				}
			}
			if (segment.length() > 0) {
				String seg = segment.toString();
				if (!seg.equals(".") && !seg.equals("..")) {
					validateNamePrefixRegistered(seg.replaceAll("\\[\\d+\\]$", ""));
				}
			}
		}
	}

	private void validateNamePrefixRegistered(String name) throws NamespaceException, RepositoryException {
		JCRs.checkNamespaceRegistered(name, fSession.getWorkspace().getNamespaceRegistry());
	}

	@Override
	public void unlock() throws UnsupportedRepositoryOperationException, LockException, AccessDeniedException,
			InvalidItemStateException, RepositoryException {
		fSession.getWorkspace().getLockManager().unlock(getPath());
	}

	@Override
	public void update(String srcWorkspace) throws NoSuchWorkspaceException, AccessDeniedException, LockException,
			InvalidItemStateException, RepositoryException {
		// TODO Auto-generated method stub

	}

	@Override
	public String[] getPropertyKeys() throws RepositoryException {
		return new TreeSet<>(getCachedProperties().keySet()).toArray(String[]::new);
	}

	public AdaptableMap<String, Object> getRawData() {
		return fItemData;
	}

	private void checkCanAddNode() throws LockException, RepositoryException {
		if (!fSession.isLive()) {
			throw new RepositoryException("The session has been closed.");
		}

		Lock lock = null;
		try {
			lock = adaptTo(JcrLockManager.class).getLock(getPath());
		} catch (LockException ex) {
		}
		if (lock != null && lock.isDeep()) {
			if (!Arrays.asList(adaptTo(JcrLockManager.class).getLockTokens()).contains(lock.getLockToken())) {
				throw new LockException("Node '" + getPath() + "' is locked.");
			}
		}
	}

	protected void checkWritable() throws LockException, RepositoryException {
		if (!fSession.isLive()) {
			throw new RepositoryException("The session has been closed.");
		}

		Lock lock = null;
		try {
			lock = adaptTo(JcrLockManager.class).getLock(getPath());
		} catch (LockException ex) {
		}
		if (lock != null) {
			if (!Arrays.asList(adaptTo(JcrLockManager.class).getLockTokens()).contains(lock.getLockToken())) {
				throw new LockException("Node '" + getPath() + "' is locked.");
			}
		}
	}

	/**
	 * Refuses a change to this node while it, or the versionable node it lies
	 * under, is checked in: a checked-in node and everything under it are
	 * read-only until it is checked out again (JCR 2.0, 15.2.2).
	 */
	protected void checkCheckedOut() throws VersionException, RepositoryException {
		checkCheckedOut(getIdentifier());
	}

	/**
	 * Refuses adding or removing this node while its parent is read-only: the
	 * parent is what changes (JCR 2.0, 15.2.2). The node itself may be checked
	 * in; it goes, or moves, as a whole.
	 */
	protected void checkParentCheckedOut() throws VersionException, RepositoryException {
		if (isRootNode()) {
			return;
		}
		checkCheckedOut(fItemData.getString("parent_item_id"));
	}

	private void checkCheckedOut(String identifier) throws VersionException, RepositoryException {
		Node checkedIn = adaptTo(JcrVersionManager.class).getCheckedInNode(identifier);
		if (checkedIn != null) {
			throw new VersionException("Node '" + checkedIn.getPath() + "' is checked in: check it out to change it"
					+ " or what is under it.");
		}
	}

	private void checkRemovable() throws LockException, RepositoryException {
		if (!fSession.isLive()) {
			throw new RepositoryException("The session has been closed.");
		}

		Lock lock = null;
		try {
			lock = adaptTo(JcrLockManager.class).getLock(getPath());
		} catch (LockException ex) {
		}
		if (lock != null) {
			if (!Arrays.asList(adaptTo(JcrLockManager.class).getLockTokens()).contains(lock.getLockToken())) {
				throw new LockException("Node '" + getPath() + "' is locked.");
			}
		}

	}

	private boolean isRootNode() {
		return (fItemData.getString("parent_item_id") == null);
	}

	private WorkspaceQuery getWorkspaceQuery() {
		return adaptTo(WorkspaceQuery.class);
	}

	private JcrValueFactory getValueFactory() {
		return adaptTo(JcrValueFactory.class);
	}

	private Map<String, AdaptableMap<String, Object>> getCachedProperties() throws RepositoryException {
		WorkspaceQuery workspaceQuery = getWorkspaceQuery();
		Map<String, AdaptableMap<String, Object>> properties = workspaceQuery.getCachedProperties(getIdentifier());
		if (properties == null) {
			long revision = workspaceQuery.getNodeCacheRevision();
			properties = new HashMap<>();
			try (Query.Result result = workspaceQuery.items().listProperties(getIdentifier(), null, 0)) {
				for (AdaptableMap<String, Object> itemData : result) {
					if (itemData.getBoolean("is_deleted")) {
						continue;
					}

					properties.put(itemData.getString("item_name"), itemData);
				}
			} catch (IOException | SQLException ex) {
				throw Cause.create(ex).wrap(RepositoryException.class);
			}
			workspaceQuery.cacheProperties(getIdentifier(), properties, revision);
		}
		return properties;
	}

	@SuppressWarnings("unchecked")
	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		if (adapterType.equals(Version.class) || adapterType.equals(JcrVersion.class)) {
			try {
				if (isNodeType(NodeType.NT_VERSION)) {
					return (AdapterType) JcrVersion.create(this);
				}
			} catch (RepositoryException ex) {
				throw new IllegalStateException(ex);
			}
		}

		if (adapterType.equals(VersionHistory.class) || adapterType.equals(JcrVersionHistory.class)) {
			try {
				if (isNodeType(NodeType.NT_VERSION_HISTORY)) {
					return (AdapterType) JcrVersionHistory.create(this);
				}
			} catch (RepositoryException ex) {
				throw new IllegalStateException(ex);
			}
		}

		return Adaptables.getAdapter(fSession, adapterType);
	}

	@Override
	public int hashCode() {
		try {
			return (JcrNode.class.getSimpleName() + "|" + getIdentifier()).hashCode();
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IllegalStateException.class);
		}
	}

	@Override
	public boolean equals(Object obj) {
		if (this == obj) {
			return true;
		}
		if (obj == null) {
			return false;
		}
		if (!(obj instanceof JcrNode)) {
			return false;
		}
		return (hashCode() == obj.hashCode());
	}

	@Override
	public String toString() {
		try {
			return getPath();
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IllegalStateException.class);
		}
	}

	private class CachedPropertyIterator implements PropertyIterator {
		private final List<JcrProperty> fItems = new ArrayList<>();
		private int fPosition = 0;

		private CachedPropertyIterator(String[] nameGlobs) throws RepositoryException {
			for (Map.Entry<String, AdaptableMap<String, Object>> e : new TreeMap<String, AdaptableMap<String, Object>>(
					getCachedProperties()).entrySet()) {
				boolean matches = false;
				if (nameGlobs != null) {
					for (String glob : nameGlobs) {
						if (glob.startsWith("*") && glob.endsWith("*")) {
							if (e.getKey().contains(glob.substring(1, glob.length() - 1))) {
								matches = true;
								break;
							}
						} else if (glob.startsWith("*")) {
							if (e.getKey().endsWith(glob.substring(1))) {
								matches = true;
								break;
							}
						} else if (glob.endsWith("*")) {
							if (e.getKey().startsWith(glob.substring(0, glob.length() - 1))) {
								matches = true;
								break;
							}
						} else {
							if (e.getKey().equals(glob)) {
								matches = true;
								break;
							}
						}
					}
				} else {
					matches = true;
				}
				if (!matches) {
					continue;
				}

				fItems.add(JcrProperty.create(e.getValue(), JcrNode.this));
			}
		}

		@Override
		public long getPosition() {
			return fPosition;
		}

		@Override
		public long getSize() {
			return fItems.size();
		}

		@Override
		public void skip(long skipNum) {
			if (skipNum < 0 || Integer.MAX_VALUE < skipNum) {
				throw new NoSuchElementException("Invalid skip number: " + skipNum);
			}

			for (long i = 0; i < skipNum; i++) {
				if (!hasNext()) {
					break;
				}
				nextProperty();
			}
		}

		@Override
		public boolean hasNext() {
			return (fPosition < fItems.size());
		}

		@Override
		public Object next() {
			return nextProperty();
		}

		@Override
		public Property nextProperty() {
			if (!hasNext()) {
				throw new IllegalStateException("No more items.");
			}

			JcrProperty property = fItems.get(fPosition);
			fPosition++;
			return property;
		}
	}

}
