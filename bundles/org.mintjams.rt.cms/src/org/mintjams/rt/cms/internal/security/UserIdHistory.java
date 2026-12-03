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

import javax.jcr.Node;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.security.AccessControlEntry;
import javax.jcr.security.Privilege;

import org.mintjams.jcr.security.AccessControlList;
import org.mintjams.jcr.security.EveryonePrincipal;
import org.mintjams.jcr.util.JCRs;

/**
 * The ids that users have held, kept after the users are deleted.
 *
 * <p>Deleting a user does not delete everything the user left: a chat
 * conversation, a workflow history or an application's records may still name
 * the id, and a user created later under the same id comes into them. The
 * Identity Manager asks this history before it creates a user, so that the
 * administrator is warned when an id is taken again.</p>
 *
 * <p>An id is recorded when a user is created (by the Identity Manager or by
 * provisioning) and when a user is deleted, so that a user created before the
 * history existed is recorded when they are deleted. An id deleted before the
 * history existed is not known.</p>
 *
 * <p>Layout, in the {@code system} workspace:</p>
 * <pre>
 * /home/history                          nt:folder (everyone: deny jcr:all)
 * /home/history/users/&lt;id&gt;             nt:file
 * /home/history/users/&lt;id&gt;/jcr:content @identifier, @firstCreated, @lastCreated, @lastDeleted
 * </pre>
 *
 * <p>The folder is closed to everyone, like the credential store: only system,
 * service and administrator sessions reach it, so every caller passes a
 * service session and authorizes the operation beforehand.</p>
 */
public final class UserIdHistory {

	/** The root folder of the history. */
	public static final String ROOT = "/home/history";

	/** The folder below {@link #ROOT} that holds one file per user id. */
	public static final String USERS_FOLDER = "users";

	private static final String MIME_TYPE = "application/vnd.webtop.user-id-history";

	private UserIdHistory() {}

	/** A recorded id: when it was first and last created, and last deleted (each may be {@code null}). */
	public static final class Entry {
		public final String username;
		public final Calendar firstCreated;
		public final Calendar lastCreated;
		public final Calendar lastDeleted;

		private Entry(String username, Calendar firstCreated, Calendar lastCreated, Calendar lastDeleted) {
			this.username = username;
			this.firstCreated = firstCreated;
			this.lastCreated = lastCreated;
			this.lastDeleted = lastDeleted;
		}
	}

	/** Returns the absolute path of an id's record. */
	public static String getPath(String username) {
		return ROOT + "/" + USERS_FOLDER + "/" + username;
	}

	/**
	 * Returns the record of an id, or {@code null} when no user has held it
	 * (as far as the history knows).
	 */
	public static Entry get(Session session, String username) throws RepositoryException {
		String path = getPath(username);
		if (!session.nodeExists(path)) {
			return null;
		}
		Node content = JCRs.getContentNode(session.getNode(path));
		return new Entry(username, date(content, "firstCreated"), date(content, "lastCreated"),
				date(content, "lastDeleted"));
	}

	/** Records that a user was created under the id. Pending changes are saved. */
	public static void recordCreated(Session session, String username) throws RepositoryException {
		Node content = getOrCreateRecord(session, username);
		Calendar now = Calendar.getInstance();
		if (!content.hasProperty("firstCreated")) {
			content.setProperty("firstCreated", now);
		}
		content.setProperty("lastCreated", now);
		session.save();
	}

	/** Records that the user holding the id was deleted. Pending changes are saved. */
	public static void recordDeleted(Session session, String username) throws RepositoryException {
		Node content = getOrCreateRecord(session, username);
		content.setProperty("lastDeleted", Calendar.getInstance());
		session.save();
	}

	private static Node getOrCreateRecord(Session session, String username) throws RepositoryException {
		Node root = ensureRoot(session);
		Node users = root.hasNode(USERS_FOLDER) ? root.getNode(USERS_FOLDER) : JCRs.createFolder(root, USERS_FOLDER);
		Node record;
		if (users.hasNode(username)) {
			record = users.getNode(username);
		} else {
			record = JCRs.createFile(users, username);
			JCRs.setProperty(record, "jcr:mimeType", MIME_TYPE);
		}
		Node content = JCRs.getContentNode(record);
		content.setProperty("identifier", username);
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
