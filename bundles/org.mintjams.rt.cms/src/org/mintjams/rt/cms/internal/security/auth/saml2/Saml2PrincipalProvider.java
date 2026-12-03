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

package org.mintjams.rt.cms.internal.security.auth.saml2;

import java.security.Principal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import org.mintjams.jcr.security.GroupPrincipal;
import org.mintjams.jcr.security.PrincipalIds;
import org.mintjams.jcr.security.PrincipalNotFoundException;
import org.mintjams.jcr.security.RolePrincipal;
import org.mintjams.jcr.security.UserPrincipal;
import org.mintjams.jcr.spi.security.PrincipalProvider;
import org.mintjams.jcr.util.ExpressionContext;
import org.mintjams.rt.cms.internal.security.DefaultGroupPrincipal;
import org.mintjams.tools.adapter.Adaptables;
import org.mintjams.tools.lang.Strings;

public class Saml2PrincipalProvider implements PrincipalProvider {

	private final Saml2ServiceProviderConfiguration fConfig;

	public Saml2PrincipalProvider(Saml2ServiceProviderConfiguration config) {
		fConfig = config;
	}

	@Override
	public Principal getPrincipal(String name) throws PrincipalNotFoundException {
		throw new UnsupportedOperationException();
	}

	@Override
	public UserPrincipal getUserPrincipal(String name) throws PrincipalNotFoundException {
		throw new UnsupportedOperationException();
	}

	@Override
	public GroupPrincipal getGroupPrincipal(String name) throws PrincipalNotFoundException {
		throw new UnsupportedOperationException();
	}

	@Override
	public Collection<GroupPrincipal> getMemberOf(Principal principal) throws PrincipalNotFoundException {
		if (!(principal instanceof Saml2UserPrincipal)) {
			throw new PrincipalNotFoundException("Principal '" + principal.getName() + "' is not found.");
		}

		// Each value is a group's hierarchical id, as the identity provider
		// sends it ("/sales/teamA"); values may also be joined by commas. The
		// user is a member of every group named and of each of its ancestors:
		// "/a/b/c" gives a, a/b and a/b/c, and the same groups sent one by one
		// ("/a", "/a/b", "/a/b/c") give them once.
		ExpressionContext el = fConfig.getExpressionContext();
		String name = el.getString("config.user.attributes.memberOf.name");
		if (Strings.isEmpty(name)) {
			return new ArrayList<>();
		}
		Saml2Credentials creds = Adaptables.getAdapter(principal, Saml2Credentials.class);
		List<String> groups = creds.getAttributes().get(name);
		List<String> ids = new ArrayList<>();
		if (groups != null) {
			for (String e : groups) {
				if (e == null) {
					continue;
				}
				for (String group : e.split(",")) {
					String id = PrincipalIds.normalize(group);
					if (id != null) {
						ids.add(id);
					}
				}
			}
		}
		List<GroupPrincipal> l = new ArrayList<>();
		for (String id : PrincipalIds.expand(ids)) {
			l.add(new DefaultGroupPrincipal(id));
		}
		return l;
	}


	@Override
	public RolePrincipal getRolePrincipal(String name) throws PrincipalNotFoundException {
		throw new UnsupportedOperationException();
	}

	/**
	 * Roles are held in the identity store, not carried by the assertion: the
	 * default provider answers for a signed-in SAML user with a local profile.
	 */
	@Override
	public Collection<RolePrincipal> getRolesOf(Principal principal) throws PrincipalNotFoundException {
		throw new UnsupportedOperationException();
	}

}
