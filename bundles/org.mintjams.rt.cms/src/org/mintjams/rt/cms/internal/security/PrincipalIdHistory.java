/*
 * Copyright (c) 2026 MintJams Inc.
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

import java.util.Calendar;
import java.util.Collection;

import javax.jcr.Node;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.security.AccessControlEntry;
import javax.jcr.security.Privilege;

import org.mintjams.jcr.security.AccessControlList;
import org.mintjams.jcr.security.EveryonePrincipal;
import org.mintjams.jcr.util.JCRs;

/**
 * The ids that users, groups and roles have held, kept after they are deleted.
 *
 * <p>Deleting a principal does not delete everything that names it: a chat
 * conversation, a workflow history or an application's records may still name
 * the id, and a principal created later under the same id comes into them. The
 * Identity Manager asks this history before it creates a user, a group or a
 * role, so that the administrator is warned when an id is taken again.</p>
 *
 * <p>An id is recorded when a principal is created (by the Identity Manager or
 * by provisioning) and when it is deleted, so that a principal created before
 * the history existed is recorded when it is deleted. A group that is moved or
 * renamed leaves its id (and the ids of the groups below it), which is recorded
 * as well. An id deleted before the history existed is not known.</p>
 *
 * <p>Users, groups and roles never share an id, but each kind has its own
 * history: a role id is never reported as a used group id. Group and role ids
 * are hierarchical ({@code sales/teamA}); a record is named after the id with
 * {@code %} and {@code /} percent-encoded, and the id itself is kept in
 * {@code identifier}.</p>
 *
 * <p>Layout, in the {@code system} workspace:</p>
 * <pre>
 * /home/history                                  nt:folder (everyone: deny jcr:all)
 * /home/history/{users,groups,roles}/&lt;name&gt;     nt:file
 * /home/history/.../&lt;name&gt;/jcr:content          @identifier, @firstCreated, @lastCreated, @lastDeleted, @lastRenamed
 * </pre>
 *
 * <p>The folder is closed to everyone, like the credential store: only system,
 * service and administrator sessions reach it, so every caller passes a
 * service session and authorizes the operation beforehand.</p>
 */
public final class PrincipalIdHistory {

	/** The root folder of the history. */
	public static final String ROOT = "/home/history";

	/** The kinds of principal, each with its own folder below {@link #ROOT}. */
	public enum Kind {
		USER("users", "application/vnd.webtop.user-id-history"),
		GROUP("groups", "application/vnd.webtop.group-id-history"),
		ROLE("roles", "application/vnd.webtop.role-id-history");

		/** The folder below {@link #ROOT} that holds one file per id. */
		public final String folder;

		private final String mimeType;

		Kind(String folder, String mimeType) {
			this.folder = folder;
			this.mimeType = mimeType;
		}
	}

	private PrincipalIdHistory() {}

	/** A recorded id: when it was first and last created, last deleted and last renamed away (each may be {@code null}). */
	public static final class Entry {
		public final Kind kind;
		public final String id;
		public final Calendar firstCreated;
		public final Calendar lastCreated;
		public final Calendar lastDeleted;
		public final Calendar lastRenamed;

		private Entry(Kind kind, String id, Calendar firstCreated, Calendar lastCreated, Calendar lastDeleted,
				Calendar lastRenamed) {
			this.kind = kind;
			this.id = id;
			this.firstCreated = firstCreated;
			this.lastCreated = lastCreated;
			this.lastDeleted = lastDeleted;
			this.lastRenamed = lastRenamed;
		}
	}

	/** Returns the absolute path of an id's record. */
	public static String getPath(Kind kind, String id) {
		return ROOT + "/" + kind.folder + "/" + recordName(id);
	}

	/**
	 * The name of an id's record: the id with {@code %} and {@code /}
	 * percent-encoded, so that a hierarchical id is one name and no two ids
	 * share one.
	 */
	static String recordName(String id) {
		return id.replace("%", "%25").replace("/", "%2F");
	}

	/**
	 * Returns the record of an id, or {@code null} when no principal of the
	 * kind has held it (as far as the history knows).
	 */
	public static Entry get(Session session, Kind kind, String id) throws RepositoryException {
		String path = getPath(kind, id);
		if (!session.nodeExists(path)) {
			return null;
		}
		Node content = JCRs.getContentNode(session.getNode(path));
		return new Entry(kind, id, date(content, "firstCreated"), date(content, "lastCreated"),
				date(content, "lastDeleted"), date(content, "lastRenamed"));
	}

	/** Records that a principal was created under the id. Pending changes are saved. */
	public static void recordCreated(Session session, Kind kind, String id) throws RepositoryException {
		Node content = getOrCreateRecord(session, kind, id);
		Calendar now = Calendar.getInstance();
		if (!content.hasProperty("firstCreated")) {
			content.setProperty("firstCreated", now);
		}
		content.setProperty("lastCreated", now);
		session.save();
	}

	/** Records that the principals holding the ids were deleted. Pending changes are saved. */
	public static void recordDeleted(Session session, Kind kind, Collection<String> ids) throws RepositoryException {
		record(session, kind, ids, "lastDeleted");
	}

	/**
	 * Records that the principals holding the ids were moved or renamed, and
	 * hold other ids now. Pending changes are saved.
	 */
	public static void recordRenamed(Session session, Kind kind, Collection<String> ids) throws RepositoryException {
		record(session, kind, ids, "lastRenamed");
	}

	private static void record(Session session, Kind kind, Collection<String> ids, String property)
			throws RepositoryException {
		Calendar now = Calendar.getInstance();
		for (String id : ids) {
			getOrCreateRecord(session, kind, id).setProperty(property, now);
		}
		session.save();
	}

	private static Node getOrCreateRecord(Session session, Kind kind, String id) throws RepositoryException {
		Node root = ensureRoot(session);
		Node folder = root.hasNode(kind.folder) ? root.getNode(kind.folder) : JCRs.createFolder(root, kind.folder);
		String name = recordName(id);
		Node record;
		if (folder.hasNode(name)) {
			record = folder.getNode(name);
		} else {
			record = JCRs.createFile(folder, name);
			JCRs.setProperty(record, "jcr:mimeType", kind.mimeType);
		}
		Node content = JCRs.getContentNode(record);
		content.setProperty("identifier", id);
		return content;
	}

	/**
	 * Returns the root folder, creating it (with its deny-everyone entry) when
	 * it does not exist yet. Pending changes are saved.
	 */
	private static Node ensureRoot(Session session) throws RepositoryException {
		if (session.nodeExists(ROOT)) {
			Node root = session.getNode(ROOT);
			if (!hasEveryoneDeny(root)) {
				JCRs.setAccessControlEntry(root, new EveryonePrincipal(), false, Privilege.JCR_ALL);
				session.save();
			}
			return root;
		}

		Node home = session.nodeExists("/home") ? session.getNode("/home") : JCRs.createFolder(session.getRootNode(), "home");
		Node root = JCRs.createFolder(home, ROOT.substring(ROOT.lastIndexOf('/') + 1));
		session.save();
		JCRs.setAccessControlEntry(root, new EveryonePrincipal(), false, Privilege.JCR_ALL);
		session.save();
		return root;
	}

	private static boolean hasEveryoneDeny(Node node) throws RepositoryException {
		AccessControlList acl = (AccessControlList) JCRs.getAccessControlList(node);
		for (AccessControlEntry entry : acl) {
			if (!EveryonePrincipal.NAME.equals(entry.getPrincipal().getName())) {
				continue;
			}
			if (entry instanceof org.mintjams.jcr.security.AccessControlEntry &&
					!((org.mintjams.jcr.security.AccessControlEntry) entry).isAllow()) {
				return true;
			}
		}
		return false;
	}

	private static Calendar date(Node content, String name) throws RepositoryException {
		return content.hasProperty(name) ? content.getProperty(name).getDate() : null;
	}
}
