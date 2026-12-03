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

package org.mintjams.jcr.security;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The identifiers of groups and roles.
 *
 * <p>Groups and roles are hierarchical: a group or role id is the slash
 * separated path of the group or role below its root ({@code /home/groups} or
 * {@code /home/roles}), such as {@code sales/teamA}. The id names the group
 * or role everywhere the security layer does: in access control entries, in
 * {@link org.mintjams.jcr.Session#getGroups()} and
 * {@link org.mintjams.jcr.Session#getRoles()}, and in the search index. Two
 * groups of the same name below different parents ({@code sales/teamA} and
 * {@code developers/teamA}) are therefore two principals.
 *
 * <p>Membership is inherited upwards: a member of {@code sales/teamA} is a
 * member of {@code sales} as well, so an entry that names {@code sales}
 * applies to the members of {@code sales/teamA}. {@link #expand(Collection)}
 * turns the groups or roles a user holds directly into the full set.
 *
 * <p>User ids are never hierarchical: they contain no slash. A user, a group
 * and a role never share an id, since an access control entry names its
 * principal without saying its kind.
 */
public final class PrincipalIds {

	public static final char SEPARATOR = '/';

	private PrincipalIds() {}

	/**
	 * The canonical form of a group or role id: without leading or trailing
	 * slashes and without empty segments, so {@code /sales/teamA/} becomes
	 * {@code sales/teamA}, as an identity provider may send it. Returns
	 * {@code null} for {@code null} or an id that holds nothing but slashes.
	 */
	public static String normalize(String id) {
		if (id == null) {
			return null;
		}
		String s = id.trim();
		if (s.indexOf(SEPARATOR) < 0) {
			return s.isEmpty() ? null : s;
		}
		StringBuilder buf = new StringBuilder(s.length());
		for (String segment : s.split("/")) {
			String e = segment.trim();
			if (e.isEmpty()) {
				continue;
			}
			if (buf.length() > 0) {
				buf.append(SEPARATOR);
			}
			buf.append(e);
		}
		return (buf.length() == 0) ? null : buf.toString();
	}

	/** Whether the id names a group or role below another one. */
	public static boolean isNested(String id) {
		return id != null && id.indexOf(SEPARATOR) >= 0;
	}

	/** The id of the parent group or role, or {@code null} for a top-level one. */
	public static String getParent(String id) {
		if (id == null) {
			return null;
		}
		int i = id.lastIndexOf(SEPARATOR);
		return (i < 0) ? null : id.substring(0, i);
	}

	/** The last segment of the id: the name of the group or role below its parent. */
	public static String getName(String id) {
		if (id == null) {
			return null;
		}
		int i = id.lastIndexOf(SEPARATOR);
		return (i < 0) ? id : id.substring(i + 1);
	}

	/** The child id of {@code parentId} named {@code name}, or {@code name} itself below the root. */
	public static String child(String parentId, String name) {
		String parent = normalize(parentId);
		return (parent == null) ? name : parent + SEPARATOR + name;
	}

	/**
	 * The id itself preceded by the ids of its ancestors, the topmost first:
	 * {@code a/b/c} gives {@code [a, a/b, a/b/c]}. The id is normalized first.
	 */
	public static List<String> withAncestors(String id) {
		String normalized = normalize(id);
		if (normalized == null) {
			return Collections.emptyList();
		}
		List<String> l = new ArrayList<>();
		int i = normalized.indexOf(SEPARATOR);
		while (i >= 0) {
			l.add(normalized.substring(0, i));
			i = normalized.indexOf(SEPARATOR, i + 1);
		}
		l.add(normalized);
		return l;
	}

	/**
	 * The ids together with all of their ancestors, normalized and without
	 * duplicates, in the order they are first met. An identity provider that
	 * sends {@code /a/b/c} and one that sends {@code /a}, {@code /a/b} and
	 * {@code /a/b/c} both give {@code [a, a/b, a/b/c]}.
	 */
	public static List<String> expand(Collection<String> ids) {
		if (ids == null || ids.isEmpty()) {
			return Collections.emptyList();
		}
		Set<String> s = new LinkedHashSet<>();
		for (String id : ids) {
			s.addAll(withAncestors(id));
		}
		return new ArrayList<>(s);
	}

	/** Whether {@code id} is {@code ancestorId} or lies below it. */
	public static boolean isSelfOrDescendant(String id, String ancestorId) {
		if (id == null || ancestorId == null) {
			return false;
		}
		return id.equals(ancestorId) || id.startsWith(ancestorId + SEPARATOR);
	}

	/**
	 * The id {@code id} takes when the group or role {@code oldBaseId} becomes
	 * {@code newBaseId}: {@code oldBaseId} itself and every id below it are
	 * moved along; any other id is returned unchanged.
	 */
	public static String rebase(String id, String oldBaseId, String newBaseId) {
		if (id == null || oldBaseId == null || newBaseId == null) {
			return id;
		}
		if (id.equals(oldBaseId)) {
			return newBaseId;
		}
		if (id.startsWith(oldBaseId + SEPARATOR)) {
			return newBaseId + id.substring(oldBaseId.length());
		}
		return id;
	}

	/**
	 * Whether {@code name} may be the name of a group or role below its
	 * parent: a single, non-empty segment that is not {@code .} or {@code ..}.
	 */
	public static boolean isValidName(String name) {
		if (name == null) {
			return false;
		}
		String s = name.trim();
		if (s.isEmpty() || !s.equals(name)) {
			return false;
		}
		if (s.equals(".") || s.equals("..")) {
			return false;
		}
		return s.indexOf(SEPARATOR) < 0;
	}

	/**
	 * Whether {@code id} is a valid group or role id: one or more valid names
	 * joined by slashes, already in canonical form.
	 */
	public static boolean isValidId(String id) {
		if (id == null || id.isEmpty()) {
			return false;
		}
		for (String segment : id.split("/", -1)) {
			if (!isValidName(segment)) {
				return false;
			}
		}
		return true;
	}

}
