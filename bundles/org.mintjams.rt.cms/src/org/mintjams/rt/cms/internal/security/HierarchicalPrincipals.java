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

package org.mintjams.rt.cms.internal.security;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import javax.jcr.Node;
import javax.jcr.RepositoryException;
import javax.jcr.Session;

import org.mintjams.jcr.Repository;
import org.mintjams.jcr.security.EveryonePrincipal;
import org.mintjams.jcr.security.GuestPrincipal;
import org.mintjams.jcr.security.PrincipalIds;
import org.mintjams.rt.cms.internal.CmsService;

/**
 * Keeps access control entries naming the groups and roles they were granted
 * to when the hierarchical id of a group or role changes (see
 * {@link PrincipalIds}).
 *
 * <p>An access control entry names its principal by id. Moving a group
 * changes the id of the group and of every group below it, so the entries of
 * every live workspace are rewritten at once ({@link #renameInAccessControl}).
 * A workspace that was not live then, and entries written before group and
 * role ids were hierarchical (they named a nested group by its last segment
 * alone), are brought up to date when the workspace starts
 * ({@link #reconcileAccessControl}): an entry whose name no user, group or
 * role holds any more, and that exactly one group or role was known by
 * before, is rewritten to name that group or role.
 *
 * <p>Deleting a user, group or role removes the entries naming it
 * ({@link #removeFromAccessControl}), so that a principal created later under
 * the same id is not granted what the deleted one was.
 */
public final class HierarchicalPrincipals {

	private static final String SYSTEM_WORKSPACE_NAME = "system";

	private HierarchicalPrincipals() {}

	/**
	 * Brings the {@code identifier} of every group and role profile up to its
	 * hierarchical id, keeping the earlier identifier in
	 * {@code previousIdentifiers}. Profiles written before ids were
	 * hierarchical carry the last segment of the path alone.
	 *
	 * @return the number of profiles changed
	 */
	public static int migrateProfileIdentifiers() throws RepositoryException {
		Session session = CmsService.getRepository().login(new CmsServiceCredentials(), SYSTEM_WORKSPACE_NAME);
		try {
			int updated = 0;
			for (String root : new String[] { IdentityProfiles.GROUPS_ROOT, IdentityProfiles.ROLES_ROOT }) {
				if (!session.nodeExists(root)) {
					continue;
				}
				Node folder = session.getNode(root);
				for (javax.jcr.NodeIterator i = folder.getNodes(); i.hasNext();) {
					Node child = i.nextNode();
					if (child.isNodeType(javax.jcr.nodetype.NodeType.NT_FOLDER)) {
						updated += IdentityProfiles.updateIdentifiers(child);
					}
				}
			}
			if (session.hasPendingChanges()) {
				session.save();
			}
			if (updated > 0) {
				CmsService.getLogger(HierarchicalPrincipals.class)
						.info("The identifiers of " + updated + " group or role profile(s) were brought up to their hierarchical ids.");
			}
			return updated;
		} finally {
			session.logout();
		}
	}

	/**
	 * Rewrites, in every live workspace, the access control entries naming a
	 * group or role by an id that changed: each key of {@code renamed} (an
	 * earlier id) becomes its value (the current id). Only these ids are
	 * renamed, so a group move leaves a role of a similar id alone.
	 *
	 * @return the number of access control lists rewritten
	 */
	public static int renameInAccessControl(Map<String, String> renamed) {
		if (renamed == null || renamed.isEmpty()) {
			return 0;
		}
		Map<String, String> ids = new HashMap<>(renamed);
		Repository repository = (Repository) CmsService.getRepository();
		int count = 0;
		for (String workspaceName : repository.getAvailableWorkspaceNames()) {
			try {
				count += repository.renamePrincipals(workspaceName, ids::get);
			} catch (Throwable ex) {
				CmsService.getLogger(HierarchicalPrincipals.class).warn("The access control entries of the workspace '"
						+ workspaceName + "' could not be renamed: " + ids, ex);
			}
		}
		return count;
	}

	/**
	 * Removes, in every live workspace, the access control entries naming the
	 * users, groups or roles of {@code ids}, which were just deleted. An id that
	 * a user, group or role still holds (two principals of different kinds
	 * shared it before ids were unique) is left alone, so its holder keeps its
	 * entries.
	 *
	 * @return the number of access control lists rewritten
	 */
	public static int removeFromAccessControl(Collection<String> ids) {
		if (ids == null || ids.isEmpty()) {
			return 0;
		}
		Set<String> gone = new HashSet<>();
		try {
			Session session = CmsService.getRepository().login(new CmsServiceCredentials(), SYSTEM_WORKSPACE_NAME);
			try {
				for (String id : ids) {
					if (id == null || EveryonePrincipal.NAME.equals(id) || GuestPrincipal.NAME.equals(id)) {
						continue;
					}
					if (IdentityProfiles.findConflict(session, id) != null) {
						CmsService.getLogger(HierarchicalPrincipals.class).warn("The access control entries naming '" + id
								+ "' are kept: a user, group or role of that id still exists.");
						continue;
					}
					gone.add(id);
				}
			} finally {
				session.logout();
			}
		} catch (RepositoryException ex) {
			CmsService.getLogger(HierarchicalPrincipals.class)
					.warn("The access control entries naming " + ids + " could not be removed.", ex);
			return 0;
		}
		if (gone.isEmpty()) {
			return 0;
		}
		Repository repository = (Repository) CmsService.getRepository();
		int count = 0;
		for (String workspaceName : repository.getAvailableWorkspaceNames()) {
			try {
				count += repository.removePrincipals(workspaceName, gone::contains);
			} catch (Throwable ex) {
				CmsService.getLogger(HierarchicalPrincipals.class).warn("The access control entries of the workspace '"
						+ workspaceName + "' naming " + gone + " could not be removed.", ex);
			}
		}
		if (count > 0) {
			CmsService.getLogger(HierarchicalPrincipals.class)
					.info("Access control entries naming " + gone + " were removed from " + count + " item(s).");
		}
		return count;
	}

	/**
	 * Rewrites the access control entries of a workspace that name a group or
	 * role by an id it was known by before: an entry is rewritten when no
	 * user, group or role holds its name now and exactly one group or role
	 * was known by it. A name that more than one was known by is reported and
	 * left as it is.
	 *
	 * @return the number of access control lists rewritten
	 */
	public static int reconcileAccessControl(String workspaceName) throws RepositoryException {
		Map<String, String> previous;
		Session session = CmsService.getRepository().login(new CmsServiceCredentials(), SYSTEM_WORKSPACE_NAME);
		try {
			previous = IdentityProfiles.previousIdentifierMap(session);
			if (previous.isEmpty()) {
				return 0;
			}

			Map<String, String> decided = new HashMap<>();
			Repository repository = (Repository) CmsService.getRepository();
			int count = repository.renamePrincipals(workspaceName, name -> {
				if (name == null || !previous.containsKey(name)) {
					return null;
				}
				return decided.computeIfAbsent(name, n -> {
					try {
						if (EveryonePrincipal.NAME.equals(n) || GuestPrincipal.NAME.equals(n)
								|| IdentityProfiles.findConflict(session, n) != null) {
							// The name is held now: the entry is about its holder.
							return n;
						}
					} catch (RepositoryException ex) {
						return n;
					}
					String current = previous.get(n);
					if (current == null) {
						CmsService.getLogger(HierarchicalPrincipals.class).warn("Access control entries of the workspace '"
								+ workspaceName + "' name '" + n + "', which more than one group or role was known by;"
								+ " they are left as they are and match no one.");
						return n;
					}
					return current;
				});
			});
			if (count > 0) {
				CmsService.getLogger(HierarchicalPrincipals.class).info("Access control entries on " + count
						+ " item(s) of the workspace '" + workspaceName + "' now name groups or roles by their hierarchical ids.");
			}
			return count;
		} finally {
			session.logout();
		}
	}

}
