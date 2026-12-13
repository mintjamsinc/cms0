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

import java.security.Principal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import javax.jcr.ItemNotFoundException;
import javax.jcr.Node;
import javax.jcr.Property;
import javax.jcr.PropertyType;
import javax.jcr.RepositoryException;
import javax.jcr.Value;

import org.mintjams.jcr.security.EveryonePrincipal;
import org.mintjams.jcr.security.GroupPrincipal;
import org.mintjams.jcr.security.GuestPrincipal;
import org.mintjams.jcr.security.PrincipalIds;
import org.mintjams.jcr.security.PrincipalNotFoundException;
import org.mintjams.jcr.security.PrincipalUnavailableException;
import org.mintjams.jcr.security.RolePrincipal;
import org.mintjams.jcr.security.UserPrincipal;
import org.mintjams.jcr.spi.security.PrincipalProvider;
import org.mintjams.rt.cms.internal.CmsService;

public class DefaultPrincipalProvider implements PrincipalProvider {

	/**
	 * The principal a name stands for. A user is known by its user id; a
	 * group or a role by its hierarchical id (see {@link PrincipalIds}), which
	 * may be given with a leading slash: {@code /sales/teamA} and
	 * {@code sales/teamA} name the same group, and the principal returned
	 * carries the canonical {@code sales/teamA}.
	 */
	@Override
	public Principal getPrincipal(String name) throws PrincipalNotFoundException, PrincipalUnavailableException {
		if (name == null) {
			throw new PrincipalNotFoundException("null");
		}
		// Handle special principals
		if (name.equals("anonymous")) {
			return new GuestPrincipal();
		}
		if (name.equals("everyone")) {
			return new EveryonePrincipal();
		}

		javax.jcr.Session systemSession = null;
		try {
			systemSession = CmsService.getRepository().login(new CmsServiceCredentials(), "system");

			// First, try to find a user with the given name
			Node userProfile = IdentityProfiles.findUserProfile(systemSession, name);
			if (userProfile != null) {
				Node contentNode = userProfile.getNode("jcr:content");
				if (directRoleIds(contentNode).stream().anyMatch(id -> PrincipalIds.isSelfOrDescendant(id, ADMIN_ROLE))) {
					return new DefaultAdminPrincipal(name);
				}
				return new DefaultUserPrincipal(name);
			}

			// If not found, try to find a group with the given id
			String id = PrincipalIds.normalize(name);
			if (IdentityProfiles.findGroupProfile(systemSession, id) != null) {
				return new DefaultGroupPrincipal(id);
			}

			// Then a role
			if (IdentityProfiles.findRoleProfile(systemSession, id) != null) {
				return new DefaultRolePrincipal(id);
			}

			// Not found
			throw new PrincipalNotFoundException(name);
		} catch (PrincipalNotFoundException ex) {
			// Not an error: the caller decides what an unknown name means
			// (e.g. an event raised by a system principal).
			throw ex;
		} catch (RepositoryException ex) {
			// The store could not be read (the system workspace is busy or not
			// running): that says nothing about whether the name exists.
			throw new PrincipalUnavailableException("The identity store could not be read to look up the principal: " + name, ex);
		} finally {
			try {
				systemSession.logout();
			} catch (Throwable ignore) {}
			systemSession = null;
		}
	}

	/**
	 * Whether a user, group or role is known by the name, told apart from "the
	 * identity store cannot be read": the background cleaning of access control
	 * entries removes what this answers {@code false} for.
	 *
	 * <p>A name is known when a profile holds it now, and also when a group or
	 * role was known by it before ({@code previousIdentifiers}): such an entry
	 * is waiting to be rewritten to the current id, not left over from a
	 * deletion. Anything that keeps the store from being read — the
	 * {@code system} workspace not running, a failing query — is reported as
	 * {@link PrincipalUnavailableException}, and so is a store that has no
	 * {@code /home/users} at all: that is a store that is not there, not one
	 * every user was deleted from.
	 */
	@Override
	public boolean hasPrincipal(String name) throws PrincipalUnavailableException {
		if (name == null) {
			return false;
		}
		if (name.equals("anonymous") || name.equals("everyone")) {
			return true;
		}

		javax.jcr.Session systemSession = null;
		try {
			systemSession = CmsService.getRepository().login(new CmsServiceCredentials(), "system");
			if (!systemSession.nodeExists(IdentityProfiles.USERS_ROOT)) {
				throw new PrincipalUnavailableException("The identity store has no " + IdentityProfiles.USERS_ROOT + ".");
			}

			String id = PrincipalIds.normalize(name);
			if (id == null || !PrincipalIds.isValidId(id)) {
				// No profile can live under such a name.
				return false;
			}
			if (IdentityProfiles.findConflict(systemSession, id) != null) {
				return true;
			}
			Map<String, String> previous = IdentityProfiles.previousIdentifierMap(systemSession);
			return previous.containsKey(name) || previous.containsKey(id);
		} catch (PrincipalUnavailableException ex) {
			throw ex;
		} catch (Throwable ex) {
			throw new PrincipalUnavailableException("The identity store could not be read to look up the principal: " + name, ex);
		} finally {
			try {
				systemSession.logout();
			} catch (Throwable ignore) {}
			systemSession = null;
		}
	}

	/** The role whose holders, and the holders of any role below it, are administrators. */
	private static final String ADMIN_ROLE = "administrator";

	@Override
	public UserPrincipal getUserPrincipal(String name) throws PrincipalNotFoundException, PrincipalUnavailableException {
		Principal p = getPrincipal(name);
		if (p instanceof UserPrincipal) {
			return (UserPrincipal) p;
		}

		throw new PrincipalNotFoundException(name);
	}

	@Override
	public GroupPrincipal getGroupPrincipal(String name) throws PrincipalNotFoundException, PrincipalUnavailableException {
		Principal p = getPrincipal(name);
		if (p instanceof GroupPrincipal) {
			return (GroupPrincipal) p;
		}

		throw new PrincipalNotFoundException(name);
	}

	/**
	 * The groups the user is a member of: the groups its profile names in
	 * {@code memberOf} and every ancestor of them, by their hierarchical ids,
	 * each once. A reference to a group that no longer exists is skipped. A
	 * store that cannot be read is {@link PrincipalUnavailableException}, never
	 * "no groups": a deny entry that names a group must not be lost to it.
	 */
	@Override
	public Collection<GroupPrincipal> getMemberOf(Principal principal) throws PrincipalUnavailableException {
		if (!(principal instanceof UserPrincipal)) {
			throw new IllegalArgumentException("Principal must be a user principal: " + principal.getName());
		}
		if (principal.getName().equals("anonymous")) {
			return Collections.emptyList();
		}

		javax.jcr.Session systemSession = null;
		try {
			systemSession = CmsService.getRepository().login(new CmsServiceCredentials(), "system");

			Node userProfile = IdentityProfiles.findUserProfile(systemSession, principal.getName());
			if (userProfile == null) {
				return Collections.emptyList();
			}
			List<String> groupIds = referencedIds(userProfile.getNode("jcr:content"), "memberOf", IdentityProfiles.GROUPS_ROOT);
			return PrincipalIds.expand(groupIds).stream().map(DefaultGroupPrincipal::new).collect(Collectors.toList());
		} catch (RepositoryException ex) {
			throw new PrincipalUnavailableException("The identity store could not be read to look up the groups of: " + principal.getName(), ex);
		} finally {
			try {
				systemSession.logout();
			} catch (Throwable ignore) {}
			systemSession = null;
		}
	}

	@Override
	public RolePrincipal getRolePrincipal(String name) throws PrincipalNotFoundException, PrincipalUnavailableException {
		Principal p = getPrincipal(name);
		if (p instanceof RolePrincipal) {
			return (RolePrincipal) p;
		}

		throw new PrincipalNotFoundException(name);
	}

	/**
	 * The roles the user holds: the roles its profile names in {@code roles}
	 * and every ancestor of them, by their hierarchical ids, each once. A
	 * reference to a role that no longer exists is skipped. A store that cannot
	 * be read is {@link PrincipalUnavailableException}, never "no roles".
	 */
	@Override
	public Collection<RolePrincipal> getRolesOf(Principal principal) throws PrincipalUnavailableException {
		if (!(principal instanceof UserPrincipal)) {
			throw new IllegalArgumentException("Principal must be a user principal: " + principal.getName());
		}
		if (principal.getName().equals("anonymous")) {
			return Collections.emptyList();
		}

		javax.jcr.Session systemSession = null;
		try {
			systemSession = CmsService.getRepository().login(new CmsServiceCredentials(), "system");

			Node userProfile = IdentityProfiles.findUserProfile(systemSession, principal.getName());
			if (userProfile == null) {
				return Collections.emptyList();
			}
			List<String> roleIds = directRoleIds(userProfile.getNode("jcr:content"));
			return PrincipalIds.expand(roleIds).stream().map(DefaultRolePrincipal::new).collect(Collectors.toList());
		} catch (RepositoryException ex) {
			throw new PrincipalUnavailableException("The identity store could not be read to look up the roles of: " + principal.getName(), ex);
		} finally {
			try {
				systemSession.logout();
			} catch (Throwable ignore) {}
			systemSession = null;
		}
	}

	/** The ids of the roles the user profile names directly. */
	private static List<String> directRoleIds(Node contentNode) throws RepositoryException {
		return referencedIds(contentNode, "roles", IdentityProfiles.ROLES_ROOT);
	}

	/**
	 * The ids of the groups or roles a property of the user profile refers to.
	 * The property holds weak references to the profiles; an installation
	 * that predates them holds the ids as strings.
	 */
	private static List<String> referencedIds(Node contentNode, String propertyName, String root) throws RepositoryException {
		List<String> ids = new ArrayList<>();
		if (!contentNode.hasProperty(propertyName)) {
			return ids;
		}
		Property property = contentNode.getProperty(propertyName);
		Value[] values = property.isMultiple() ? property.getValues() : new Value[] { property.getValue() };
		boolean byReference = property.getType() == PropertyType.WEAKREFERENCE || property.getType() == PropertyType.REFERENCE;
		for (Value val : values) {
			String id;
			if (byReference) {
				Node refNode;
				try {
					refNode = contentNode.getSession().getNodeByIdentifier(val.getString());
				} catch (ItemNotFoundException dangling) {
					// A group or role that was deleted without being removed from the user.
					continue;
				}
				id = IdentityProfiles.idOf(refNode);
				if (id == null || !refNode.getPath().startsWith(root + "/")) {
					continue;
				}
			} else {
				id = PrincipalIds.normalize(val.getString());
				if (id == null) {
					continue;
				}
			}
			if (!ids.contains(id)) {
				ids.add(id);
			}
		}
		return ids;
	}

}
