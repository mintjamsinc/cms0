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
import java.util.List;

import javax.jcr.ItemNotFoundException;
import javax.jcr.Node;
import javax.jcr.RepositoryException;
import javax.jcr.Value;

import org.mintjams.jcr.security.Group;
import org.mintjams.jcr.security.PrincipalIds;
import org.mintjams.jcr.security.Role;
import org.mintjams.jcr.security.User;
import org.mintjams.jcr.spi.security.IdentityProvider;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.tools.lang.Cause;

public class DefaultIdentityProvider implements IdentityProvider {

	@Override
	public User getUser(String identifier) {
		javax.jcr.Session systemSession = null;
		try {
			systemSession = CmsService.getRepository().login(new CmsServiceCredentials(), "system");

			Node profile = IdentityProfiles.findUserProfile(systemSession, identifier);
			return (profile != null) ? new UserImpl(profile) : null;
		} catch (RepositoryException ex) {
			throw Cause.create(ex).wrap(IllegalStateException.class);
		} finally {
			try {
				systemSession.logout();
			} catch (Throwable ignore) {}
			systemSession = null;
		}
	}

	@Override
	public Group getGroup(String identifier) {
		javax.jcr.Session systemSession = null;
		try {
			systemSession = CmsService.getRepository().login(new CmsServiceCredentials(), "system");

			Node profile = IdentityProfiles.findGroupProfile(systemSession, identifier);
			return (profile != null) ? new GroupImpl(profile) : null;
		} catch (RepositoryException ex) {
			throw Cause.create(ex).wrap(IllegalStateException.class);
		} finally {
			try {
				systemSession.logout();
			} catch (Throwable ignore) {}
			systemSession = null;
		}
	}

	@Override
	public Role getRole(String identifier) {
		javax.jcr.Session systemSession = null;
		try {
			systemSession = CmsService.getRepository().login(new CmsServiceCredentials(), "system");

			Node profile = IdentityProfiles.findRoleProfile(systemSession, identifier);
			return (profile != null) ? new RoleImpl(profile) : null;
		} catch (RepositoryException ex) {
			throw Cause.create(ex).wrap(IllegalStateException.class);
		} finally {
			try {
				systemSession.logout();
			} catch (Throwable ignore) {}
			systemSession = null;
		}
	}

	private static final class UserImpl implements User {
		private final String fIdentifier;
		private final String fDisplayName;
		private final String fEmail;
		private final boolean fEnabled;
		/** The ids of the roles the user holds, with their ancestors (hierarchical ids). */
		private final List<String> fRoleIds;

		public UserImpl(Node node) throws RepositoryException {
			Node contentNode = JCRs.getContentNode(node);
			fIdentifier = contentNode.getProperty("identifier").getString();
			fDisplayName = contentNode.hasProperty("displayName") ? contentNode.getProperty("displayName").getString() : null;
			fEmail = contentNode.hasProperty("mail") ? contentNode.getProperty("mail").getString() : null;
			fEnabled = contentNode.hasProperty("enabled") ? contentNode.getProperty("enabled").getBoolean() : true;
			List<String> direct = new ArrayList<>();
			if (contentNode.hasProperty("roles")) {
				for (Value value : contentNode.getProperty("roles").getValues()) {
					try {
						String id = IdentityProfiles.idOf(node.getSession().getNodeByIdentifier(value.getString()));
						if (id != null) {
							direct.add(id);
						}
					} catch (ItemNotFoundException dangling) {
						// A role that was deleted without being revoked from the user.
					}
				}
			}
			fRoleIds = PrincipalIds.expand(direct);
		}

		@Override
		public String getIdentifier() {
			return fIdentifier;
		}

		@Override
		public String getDisplayName() {
			return fDisplayName;
		}

		@Override
		public String getEmail() {
			return fEmail;
		}

		@Override
		public boolean isEnabled() {
			return fEnabled;
		}

		@Override
		/**
		 * Whether the user holds the role, directly or through a role below it:
		 * a holder of {@code a/b} holds {@code a} as well. The id may be given
		 * with a leading slash.
		 */
		public boolean hasRole(String roleIdentifier) {
			String id = PrincipalIds.normalize(roleIdentifier);
			return id != null && fRoleIds.contains(id);
		}
	}

	private static final class GroupImpl implements Group {
		private final String fIdentifier;
		private final String fDisplayName;
		private final String fDescription;

		public GroupImpl(Node node) throws RepositoryException {
			Node contentNode = JCRs.getContentNode(node);
			// The hierarchical id: the path of the group below /home/groups.
			fIdentifier = IdentityProfiles.idOf(node);
			fDisplayName = contentNode.hasProperty("displayName") ? contentNode.getProperty("displayName").getString() : null;
			fDescription = contentNode.hasProperty("description") ? contentNode.getProperty("description").getString() : null;
		}

		@Override
		public String getIdentifier() {
			return fIdentifier;
		}

		@Override
		public String getDisplayName() {
			return fDisplayName;
		}

		@Override
		public String getDescription() {
			return fDescription;
		}
	}

	private static final class RoleImpl implements Role {
		private final String fIdentifier;
		private final String fDisplayName;
		private final String fDescription;

		public RoleImpl(Node node) throws RepositoryException {
			Node contentNode = JCRs.getContentNode(node);
			// The hierarchical id: the path of the role below /home/roles.
			fIdentifier = IdentityProfiles.idOf(node);
			fDisplayName = contentNode.hasProperty("displayName") ? contentNode.getProperty("displayName").getString() : null;
			fDescription = contentNode.hasProperty("description") ? contentNode.getProperty("description").getString() : null;
		}

		@Override
		public String getIdentifier() {
			return fIdentifier;
		}

		@Override
		public String getDisplayName() {
			return fDisplayName;
		}

		@Override
		public String getDescription() {
			return fDescription;
		}
	}

}
