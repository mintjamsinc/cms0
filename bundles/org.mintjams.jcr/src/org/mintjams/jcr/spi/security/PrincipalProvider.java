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

package org.mintjams.jcr.spi.security;

import java.security.Principal;
import java.util.Collection;

import org.mintjams.jcr.security.GroupPrincipal;
import org.mintjams.jcr.security.PrincipalNotFoundException;
import org.mintjams.jcr.security.PrincipalUnavailableException;
import org.mintjams.jcr.security.RolePrincipal;
import org.mintjams.jcr.security.UserPrincipal;

public interface PrincipalProvider {

	/**
	 * Returns the principal with the specified name.
	 * 
	 * @param name the principal name
	 * @return the principal with the specified name
	 * @throws PrincipalNotFoundException if no such principal exists
	 * @throws PrincipalUnavailableException if the identity store cannot be read at the moment, so
	 *         that whether the principal exists cannot be told
	 */
	Principal getPrincipal(String name) throws PrincipalNotFoundException, PrincipalUnavailableException;

	/**
	 * Tells whether a principal is known by the specified name, for the callers
	 * that act on its absence and so must tell "does not exist" from "cannot be
	 * told". {@link #getPrincipal(String)} is to report a store it cannot
	 * read as {@link PrincipalUnavailableException}, but a provider may still
	 * report both as {@link PrincipalNotFoundException}.
	 *
	 * <p>{@code false} is a statement: this provider could look, and no
	 * principal is known by the name. A provider that could not look (its
	 * store cannot be read, the service behind it does not answer) throws
	 * {@link PrincipalUnavailableException}. A provider that does not resolve
	 * names at all throws {@link UnsupportedOperationException}, as it does
	 * from {@link #getPrincipal(String)}, and is not asked.
	 *
	 * <p>The default implementation cannot make that statement: it answers
	 * {@code true} for a name {@link #getPrincipal(String)} resolves, and
	 * otherwise says that it cannot tell.
	 *
	 * @param name the principal name
	 * @return {@code true} if a principal is known by the name, {@code false} if none is
	 * @throws PrincipalUnavailableException if it cannot be told at the moment
	 */
	default boolean hasPrincipal(String name) throws PrincipalUnavailableException {
		// getPrincipal's PrincipalUnavailableException passes through.
		try {
			getPrincipal(name);
			return true;
		} catch (PrincipalNotFoundException ex) {
			throw new PrincipalUnavailableException("The principal provider " + getClass().getName()
					+ " does not tell a principal that does not exist from one that cannot be looked up: " + name, ex);
		}
	}

	/**
	 * Returns the user principal with the specified name.
	 * 
	 * @param name the user principal name
	 * @return the user principal with the specified name
	 * @throws PrincipalNotFoundException if no such user principal exists
	 * @throws PrincipalUnavailableException if the identity store cannot be read at the moment, so
	 *         that whether the principal exists cannot be told
	 */
	UserPrincipal getUserPrincipal(String name) throws PrincipalNotFoundException, PrincipalUnavailableException;

	/**
	 * Returns the group principal with the specified name.
	 * 
	 * @param name the group principal name
	 * @return the group principal with the specified name
	 * @throws PrincipalNotFoundException if no such group principal exists
	 * @throws PrincipalUnavailableException if the identity store cannot be read at the moment, so
	 *         that whether the principal exists cannot be told
	 */
	GroupPrincipal getGroupPrincipal(String name) throws PrincipalNotFoundException, PrincipalUnavailableException;

	/**
	 * Returns the collection of group principals that the specified principal is a member of:
	 * the groups it belongs to directly and every ancestor of them, by their hierarchical ids
	 * (see {@link org.mintjams.jcr.security.PrincipalIds}), each once.
	 * 
	 * @param principal the principal
	 * @return the collection of group principals that the specified principal is a member of
	 * @throws PrincipalNotFoundException if the specified principal does not exist
	 * @throws PrincipalUnavailableException if the identity store cannot be read at the moment, so
	 *         that whether the principal exists cannot be told
	 */
	Collection<GroupPrincipal> getMemberOf(Principal principal) throws PrincipalNotFoundException, PrincipalUnavailableException;

	/**
	 * Returns the role principal with the specified name.
	 * 
	 * @param name the role principal name
	 * @return the role principal with the specified name
	 * @throws PrincipalNotFoundException if no such role principal exists
	 * @throws PrincipalUnavailableException if the identity store cannot be read at the moment, so
	 *         that whether the principal exists cannot be told
	 */
	RolePrincipal getRolePrincipal(String name) throws PrincipalNotFoundException, PrincipalUnavailableException;

	/**
	 * Returns the collection of role principals held by the specified user principal.
	 * 
	 * @param principal the user principal
	 * @return the collection of role principals the user holds: the roles granted directly
	 *         and every ancestor of them, by their hierarchical ids, each once
	 * @throws PrincipalNotFoundException if the specified principal does not exist
	 * @throws PrincipalUnavailableException if the identity store cannot be read at the moment, so
	 *         that whether the principal exists cannot be told
	 */
	Collection<RolePrincipal> getRolesOf(Principal principal) throws PrincipalNotFoundException, PrincipalUnavailableException;

}
