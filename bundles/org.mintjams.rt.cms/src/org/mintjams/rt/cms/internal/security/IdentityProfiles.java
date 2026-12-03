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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.PathNotFoundException;
import javax.jcr.Property;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.Value;
import javax.jcr.nodetype.NodeType;

import org.mintjams.jcr.security.PrincipalIds;

/**
 * The profiles of the identity store in the {@code system} workspace, found
 * by the ids the security layer knows users, groups and roles by.
 *
 * <p>A user lives at {@code /home/users/<user id>/profile}; user ids contain
 * no slash. Groups and roles are hierarchical: a group lives at
 * {@code /home/groups/<group id>/profile} and a role at
 * {@code /home/roles/<role id>/profile}, where the id is the slash separated
 * path below the root (see {@link PrincipalIds}), such as {@code sales/teamA}.
 * The path is the id, so a profile is found by reading one node, never by
 * searching: {@code sales/teamA} and {@code developers/teamA} are two groups.
 *
 * <p>The {@code identifier} property of a group or role profile repeats the
 * id, for the readers that see the profile alone (the principal search, the
 * identity provider). When a group moves, its id and the ids of the groups
 * below it change: {@link #updateIdentifiers} brings the property up to date
 * and keeps the earlier ids in {@code previousIdentifiers}, by which access
 * control entries that still name an earlier id are found again.
 *
 * <p>A user, a group and a role never share an id: an access control entry
 * names its principal without saying its kind. {@link #findConflict} tells
 * whether an id is taken.
 */
public final class IdentityProfiles {

	public static final String USERS_ROOT = "/home/users";
	public static final String GROUPS_ROOT = "/home/groups";
	public static final String ROLES_ROOT = "/home/roles";
	public static final String GROUP_CONTENT_TYPE = "application/vnd.webtop.group";
	public static final String ROLE_CONTENT_TYPE = "application/vnd.webtop.role";
	public static final String IDENTIFIER = "identifier";
	public static final String PREVIOUS_IDENTIFIERS = "previousIdentifiers";

	private static final String PROFILE = "profile";
	private static final String CONTENT = "jcr:content";

	private IdentityProfiles() {}

	// ---- lookups ------------------------------------------------------------

	/**
	 * The {@code profile} file of the user with the given id, or {@code null}
	 * when there is no such user.
	 */
	public static Node findUserProfile(Session session, String id) throws RepositoryException {
		if (id == null || id.isEmpty() || id.indexOf(PrincipalIds.SEPARATOR) >= 0 || !PrincipalIds.isValidName(id)) {
			return null;
		}
		Node profile = profileAt(session, USERS_ROOT + "/" + id);
		if (profile == null) {
			return null;
		}
		Node content = profile.getNode(CONTENT);
		if (content.hasProperty("isGroup") && content.getProperty("isGroup").getBoolean()) {
			return null;
		}
		if (content.hasProperty("isRole") && content.getProperty("isRole").getBoolean()) {
			return null;
		}
		return profile;
	}

	/**
	 * The {@code profile} file of the group with the given id, or {@code null}
	 * when there is no such group. The id is normalized first, so
	 * {@code /sales/teamA} finds {@code sales/teamA}.
	 */
	public static Node findGroupProfile(Session session, String id) throws RepositoryException {
		String normalized = PrincipalIds.normalize(id);
		if (!PrincipalIds.isValidId(normalized)) {
			return null;
		}
		Node profile = profileAt(session, GROUPS_ROOT + "/" + normalized);
		return (profile != null && isGroupProfile(profile)) ? profile : null;
	}

	/**
	 * The {@code profile} file of the role with the given id, or {@code null}
	 * when there is no such role. The id is normalized first.
	 */
	public static Node findRoleProfile(Session session, String id) throws RepositoryException {
		String normalized = PrincipalIds.normalize(id);
		if (!PrincipalIds.isValidId(normalized)) {
			return null;
		}
		Node profile = profileAt(session, ROLES_ROOT + "/" + normalized);
		return (profile != null && isRoleProfile(profile)) ? profile : null;
	}

	/**
	 * What already holds {@code id}: {@code "user"}, {@code "group"} or
	 * {@code "role"}, or {@code null} when the id is free. A group or role id
	 * is normalized first; only a top-level one can be taken by a user.
	 */
	public static String findConflict(Session session, String id) throws RepositoryException {
		String normalized = PrincipalIds.normalize(id);
		if (normalized == null) {
			return null;
		}
		if (!PrincipalIds.isNested(normalized) && session.nodeExists(USERS_ROOT + "/" + normalized + "/" + PROFILE)) {
			return "user";
		}
		if (session.nodeExists(GROUPS_ROOT + "/" + normalized + "/" + PROFILE)) {
			return "group";
		}
		if (session.nodeExists(ROLES_ROOT + "/" + normalized + "/" + PROFILE)) {
			return "role";
		}
		return null;
	}

	private static Node profileAt(Session session, String folderPath) throws RepositoryException {
		try {
			Node profile = session.getNode(folderPath + "/" + PROFILE);
			return profile.hasNode(CONTENT) ? profile : null;
		} catch (PathNotFoundException ignore) {
			return null;
		} catch (RepositoryException | RuntimeException ignore) {
			// The id does not make a valid path.
			return null;
		}
	}

	public static boolean isGroupProfile(Node profile) throws RepositoryException {
		if (!profile.hasNode(CONTENT)) {
			return false;
		}
		Node content = profile.getNode(CONTENT);
		return (content.hasProperty("isGroup") && content.getProperty("isGroup").getBoolean())
				|| (content.hasProperty("jcr:mimeType") && GROUP_CONTENT_TYPE.equals(content.getProperty("jcr:mimeType").getString()));
	}

	public static boolean isRoleProfile(Node profile) throws RepositoryException {
		if (!profile.hasNode(CONTENT)) {
			return false;
		}
		Node content = profile.getNode(CONTENT);
		return (content.hasProperty("isRole") && content.getProperty("isRole").getBoolean())
				|| (content.hasProperty("jcr:mimeType") && ROLE_CONTENT_TYPE.equals(content.getProperty("jcr:mimeType").getString()));
	}

	// ---- ids ----------------------------------------------------------------

	/**
	 * The id of the group or role whose {@code profile} file this is: its path
	 * below {@code /home/groups} or {@code /home/roles}. Returns {@code null}
	 * for a node that is not such a profile.
	 */
	public static String idOf(Node profile) throws RepositoryException {
		String path = profile.getPath();
		String suffix = "/" + PROFILE;
		if (!path.endsWith(suffix)) {
			return null;
		}
		for (String root : new String[] { GROUPS_ROOT, ROLES_ROOT }) {
			if (path.startsWith(root + "/")) {
				return path.substring(root.length() + 1, path.length() - suffix.length());
			}
		}
		return null;
	}

	/** The id of a role profile: see {@link #idOf}. */
	public static String roleIdentifier(Node profile) throws RepositoryException {
		return idOf(profile);
	}

	/**
	 * Brings the {@code identifier} of every group or role profile in the
	 * folder's subtree (the folder's own included) up to the profile's id. An
	 * identifier that changes is kept in {@code previousIdentifiers}. Does not
	 * save.
	 *
	 * @return the number of profiles changed
	 */
	public static int updateIdentifiers(Node folder) throws RepositoryException {
		int updated = 0;
		if (folder.hasNode(PROFILE)) {
			Node profile = folder.getNode(PROFILE);
			if (isGroupProfile(profile) || isRoleProfile(profile)) {
				if (updateIdentifier(profile)) {
					updated++;
				}
			}
		}
		for (NodeIterator i = folder.getNodes(); i.hasNext();) {
			Node child = i.nextNode();
			if (!child.isNodeType(NodeType.NT_FOLDER)) {
				continue;
			}
			updated += updateIdentifiers(child);
		}
		return updated;
	}

	private static boolean updateIdentifier(Node profile) throws RepositoryException {
		String id = idOf(profile);
		if (id == null) {
			return false;
		}
		Node content = profile.getNode(CONTENT);
		String current = content.hasProperty(IDENTIFIER) ? content.getProperty(IDENTIFIER).getString() : null;
		if (id.equals(current)) {
			return false;
		}
		if (current != null && !current.isEmpty()) {
			Set<String> previous = new LinkedHashSet<>(previousIdentifiers(content));
			previous.add(current);
			previous.remove(id);
			content.setProperty(PREVIOUS_IDENTIFIERS, previous.toArray(String[]::new));
		}
		content.setProperty(IDENTIFIER, id);
		return true;
	}

	private static List<String> previousIdentifiers(Node content) throws RepositoryException {
		List<String> l = new ArrayList<>();
		if (!content.hasProperty(PREVIOUS_IDENTIFIERS)) {
			return l;
		}
		Property p = content.getProperty(PREVIOUS_IDENTIFIERS);
		if (p.isMultiple()) {
			for (Value v : p.getValues()) {
				l.add(v.getString());
			}
		} else {
			l.add(p.getString());
		}
		return l;
	}

	/**
	 * The current id of every group and role by each id it was known by
	 * before (its {@code previousIdentifiers}). An earlier id that more than
	 * one group or role was known by maps to {@code null}: an entry naming it
	 * cannot be told apart.
	 */
	public static Map<String, String> previousIdentifierMap(Session session) throws RepositoryException {
		Map<String, String> map = new HashMap<>();
		for (String root : new String[] { GROUPS_ROOT, ROLES_ROOT }) {
			if (session.nodeExists(root)) {
				collectPreviousIdentifiers(session.getNode(root), map);
			}
		}
		return map;
	}

	private static void collectPreviousIdentifiers(Node folder, Map<String, String> map) throws RepositoryException {
		for (NodeIterator i = folder.getNodes(); i.hasNext();) {
			Node child = i.nextNode();
			if (!child.isNodeType(NodeType.NT_FOLDER)) {
				continue;
			}
			if (child.hasNode(PROFILE)) {
				Node profile = child.getNode(PROFILE);
				if (profile.hasNode(CONTENT)) {
					String id = idOf(profile);
					for (String previous : previousIdentifiers(profile.getNode(CONTENT))) {
						if (map.containsKey(previous) && !id.equals(map.get(previous))) {
							map.put(previous, null);
						} else {
							map.put(previous, id);
						}
					}
				}
			}
			collectPreviousIdentifiers(child, map);
		}
	}

}
