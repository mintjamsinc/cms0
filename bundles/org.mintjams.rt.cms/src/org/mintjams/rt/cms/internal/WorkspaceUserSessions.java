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


package org.mintjams.rt.cms.internal;

import java.util.ArrayList;
import java.util.List;

import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.RepositoryException;
import javax.jcr.Session;

import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;
import org.mintjams.rt.cms.internal.security.UserHomeAccess;

/**
 * The Webtop sessions a user saved, kept in {@code /home/users/<user>/sessions}
 * of the workspace they were saved in.
 *
 * <p>Earlier versions kept them in {@code preferences/desktop/sessions}, below
 * the name the desktop's icon layout is kept under as a file: a user had
 * either saved sessions or a layout, and saving the other failed.
 */
public final class WorkspaceUserSessions {

	private static final String SESSIONS_FOLDER_NAME = "sessions";
	private static final String EARLIER_PARENT = "preferences/desktop";

	private WorkspaceUserSessions() {}

	/**
	 * Moves the sessions earlier versions saved to where they are kept now, and
	 * makes room for the icon layout. Called when a workspace is deployed, by one
	 * node at a time; does nothing for a home that has none. A home that fails
	 * is logged and tried again at the next start.
	 */
	public static void moveEarlierSessions(String workspaceName) {
		try {
			Session session = CmsService.getRepository().login(new CmsServiceCredentials(), workspaceName);
			try {
				if (!session.nodeExists(UserHomeAccess.USERS_ROOT)) {
					return;
				}
				int moved = 0;
				for (Node home : childrenOf(session.getNode(UserHomeAccess.USERS_ROOT))) {
					String path = home.getPath();
					try {
						moved += moveEarlierSessions(session, home);
					} catch (Throwable ex) {
						session.refresh(false);
						CmsService.getLogger(WorkspaceUserSessions.class).warn("The saved sessions could not be moved: "
								+ path + " (" + workspaceName + ")", ex);
					}
				}
				if (moved > 0) {
					CmsService.getLogger(WorkspaceUserSessions.class).info("Moved " + moved + " saved session(s) to "
							+ SESSIONS_FOLDER_NAME + " in the users' homes (" + workspaceName + ")");
				}
			} finally {
				session.logout();
			}
		} catch (Throwable ex) {
			CmsService.getLogger(WorkspaceUserSessions.class)
					.warn("The saved sessions could not be moved (" + workspaceName + ")", ex);
		}
	}

	private static int moveEarlierSessions(Session session, Node home) throws RepositoryException {
		if (!JCRs.isFolder(home) || !home.hasNode(EARLIER_PARENT)) {
			return 0;
		}
		Node parent = home.getNode(EARLIER_PARENT);
		// The icon layout is a file of that name: nothing was saved below it.
		if (!JCRs.isFolder(parent)) {
			return 0;
		}

		int moved = 0;
		if (parent.hasNode(SESSIONS_FOLDER_NAME)) {
			Node earlier = parent.getNode(SESSIONS_FOLDER_NAME);
			Node folder = JCRs.getOrCreateFolder(home, SESSIONS_FOLDER_NAME);
			for (Node saved : childrenOf(earlier)) {
				if (folder.hasNode(saved.getName())) {
					continue;
				}
				session.move(saved.getPath(), folder.getPath() + "/" + saved.getName());
				moved++;
			}
			session.save();
			if (!earlier.hasNodes()) {
				earlier.remove();
				session.save();
			}
		}
		if (!parent.hasNodes()) {
			parent.remove();
			session.save();
		}
		return moved;
	}

	private static List<Node> childrenOf(Node node) throws RepositoryException {
		List<Node> children = new ArrayList<>();
		for (NodeIterator i = node.getNodes(); i.hasNext();) {
			children.add(i.nextNode());
		}
		return children;
	}

}
