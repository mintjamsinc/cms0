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

package org.mintjams.rt.cms.internal.graphql;

import java.io.InputStream;

import javax.jcr.Node;
import javax.jcr.RepositoryException;

import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.script.resource.JcrAction;

/**
 * Overwriting a file the way every GraphQL operation does it: the existing
 * file node stays and only the bytes of its {@code jcr:content} are replaced.
 * The file therefore keeps its version history, its lock, its access control,
 * its own properties and its {@code jcr:mimeType}; {@code jcr:lastModified}
 * and {@code jcr:lastModifiedBy} advance with the bytes ({@link JCRs#write}).
 *
 * <p>The caller saves the session. A checked-in file is refused: it has to be
 * checked out first.
 */
public final class FileContents {

	private FileContents() {}

	/**
	 * Refuses unless {@code fileNode} is a file whose content this session may
	 * replace: a checked-in file, or a lock held by someone else, refuses it.
	 */
	public static void checkReplaceable(Node fileNode) throws RepositoryException {
		if (!JCRs.isFile(fileNode)) {
			throw new IllegalArgumentException("Not a file: " + fileNode.getPath());
		}
		// The JCR layer refuses the write too, but with a VersionException the
		// client is only told that the server failed.
		if (!fileNode.isCheckedOut()) {
			throw new IllegalArgumentException("The file is checked in: check it out to replace its content: "
					+ fileNode.getPath());
		}
		// The content is in jcr:content, which the JCR layer protects only
		// under a deep lock; a file locked shallow before files were always
		// locked deep is refused here.
		JcrAction.create(fileNode).addLockToken().checkLock();
	}

	/**
	 * Replaces the bytes of {@code fileNode} with {@code in}, after
	 * {@link #checkReplaceable}. Does not save.
	 */
	public static void replace(Node fileNode, InputStream in) throws RepositoryException {
		checkReplaceable(fileNode);
		JCRs.write(fileNode, in);
	}
}
