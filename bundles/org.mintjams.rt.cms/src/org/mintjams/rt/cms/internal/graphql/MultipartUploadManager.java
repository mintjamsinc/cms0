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

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Base64;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Map;

import javax.jcr.Node;
import javax.jcr.RepositoryException;
import javax.jcr.Session;

import org.mintjams.jcr.JcrPath;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.upload.Uploads;

/**
 * The chunked uploads of GraphQL ({@code initiateMultipartUpload} and what
 * follows it) for the user of a session, in the session's workspace. The
 * bytes are staged by {@link Uploads}, on the node that answered
 * {@code initiate}; whatever reaches another node is passed to that one.
 */
public class MultipartUploadManager {

	private final Session session;

	public MultipartUploadManager(Session session) {
		this.session = session;
	}

	private String userId() {
		return session.getUserID();
	}

	private String workspace() {
		return session.getWorkspace().getName();
	}

	/**
	 * Initiate a new multipart upload.
	 *
	 * @return Map containing uploadId, totalSize (0) and chunkSize
	 */
	public Map<String, Object> initiate() throws IOException, RepositoryException {
		// Every guest is one and the same user: their uploads would share one
		// owner and one limit, and a guest has nowhere to save them. Uploads
		// are for signed-in users; an anonymous sender is taken in by its own
		// endpoint, with limits of its own.
		if (session instanceof org.mintjams.jcr.Session) {
			org.mintjams.jcr.Session jcrSession = (org.mintjams.jcr.Session) session;
			if (jcrSession.isGuest() || jcrSession.isAnonymous()) {
				throw new javax.jcr.AccessDeniedException("Sign in to upload files.");
			}
		}
		String uploadId = Uploads.get().initiate(userId(), workspace());
		return info(uploadId, 0L);
	}

	/**
	 * Writes a Base64 chunk at the offset, or after the last chunk when the
	 * offset is {@code null}.
	 *
	 * @return Map containing uploadId, totalSize (the bytes held from offset 0
	 *         without a gap) and chunkSize
	 */
	public Map<String, Object> append(String uploadId, String base64Data, Long offset) throws IOException {
		if (uploadId == null || uploadId.trim().isEmpty()) {
			throw new IllegalArgumentException("uploadId is required");
		}
		if (base64Data == null || base64Data.trim().isEmpty()) {
			throw new IllegalArgumentException("data is required");
		}
		byte[] data = Base64.getDecoder().decode(base64Data.trim());
		long size = Uploads.get().append(uploadId, userId(), workspace(), offset, data);
		return info(uploadId, size);
	}

	private static Map<String, Object> info(String uploadId, long totalSize) {
		Map<String, Object> result = new HashMap<>();
		result.put("uploadId", uploadId);
		result.put("totalSize", totalSize);
		result.put("chunkSize", Uploads.getChunkSize());
		return result;
	}

	/**
	 * Complete a multipart upload by writing it to a file node. The upload is
	 * discarded once the file is saved; when anything fails it is kept, so
	 * that missing chunks can be sent and the call made again.
	 *
	 * @param totalSize the size of the whole file, or a negative value when
	 *                  the whole is what the chunks cover
	 * @return The created or overwritten Node
	 */
	public Node complete(String uploadId, String parentPath, String name, String mimeType, boolean overwrite,
			long totalSize) throws Exception {
		if (uploadId == null || uploadId.trim().isEmpty()) {
			throw new IllegalArgumentException("uploadId is required");
		}
		if (parentPath == null || parentPath.trim().isEmpty()) {
			throw new IllegalArgumentException("path is required");
		}
		if (name == null || name.trim().isEmpty()) {
			throw new IllegalArgumentException("name is required");
		}
		if (mimeType == null || mimeType.trim().isEmpty()) {
			throw new IllegalArgumentException("mimeType is required");
		}

		// Checked before anything is written: a missing chunk is told now.
		Uploads.get().completeSize(uploadId, userId(), workspace(), totalSize);

		Calendar now = Calendar.getInstance();
		if (!session.nodeExists(parentPath)) {
			JCRs.getOrCreateFolder(JcrPath.valueOf(parentPath), session);
		}
		Node parentNode = session.getNode(parentPath);
		String targetPath = "/".equals(parentPath) ? "/" + name : parentPath + "/" + name;

		Node fileNode;
		if (session.nodeExists(targetPath)) {
			if (!overwrite) {
				throw new IllegalArgumentException("Node already exists: " + targetPath);
			}
			// Overwrite existing node — preserve existing MIME type
			fileNode = session.getNode(targetPath);
			FileContents.checkReplaceable(fileNode);
			Node existingContent = JCRs.getContentNode(fileNode);
			if (existingContent.hasProperty("jcr:mimeType")) {
				mimeType = existingContent.getProperty("jcr:mimeType").getString();
			}
		} else {
			fileNode = JCRs.createFile(parentNode, name);
		}

		try (InputStream in = new BufferedInputStream(openInputStream(uploadId, totalSize))) {
			JCRs.write(fileNode, in);
		}
		Node contentNode = JCRs.getContentNode(fileNode);
		contentNode.setProperty("jcr:mimeType", mimeType);
		contentNode.setProperty("jcr:lastModified", now);
		contentNode.setProperty("jcr:lastModifiedBy", session.getUserID());

		session.save();
		deleteQuietly(uploadId);
		return session.getNode(targetPath);
	}

	/**
	 * Abort a multipart upload and discard what it staged.
	 *
	 * @return true if there was such an upload
	 */
	public boolean abort(String uploadId) throws IOException {
		if (uploadId == null || uploadId.trim().isEmpty()) {
			throw new IllegalArgumentException("uploadId is required");
		}
		return Uploads.get().discard(uploadId, userId(), workspace());
	}

	/**
	 * Opens the whole upload for reading. The caller closes the stream and
	 * calls {@link #deleteUpload} once the bytes are where they belong.
	 */
	public InputStream openInputStream(String uploadId) throws IOException {
		return openInputStream(uploadId, -1L);
	}

	public InputStream openInputStream(String uploadId, long totalSize) throws IOException {
		return Uploads.get().open(uploadId, userId(), workspace(), totalSize);
	}

	/** The size of the whole upload, checked to have no gap. */
	public long size(String uploadId) throws IOException {
		return Uploads.get().completeSize(uploadId, userId(), workspace(), -1L);
	}

	/** Discards the upload. */
	public boolean deleteUpload(String uploadId) throws IOException {
		return Uploads.get().discard(uploadId, userId(), workspace());
	}

	/** Discards the upload; a failure is no failure of the caller's, the sweep removes it later. */
	public void deleteQuietly(String uploadId) {
		try {
			deleteUpload(uploadId);
		} catch (Throwable ignore) {}
	}

	/**
	 * Writes the upload as the value of a binary property, then discards it.
	 */
	public javax.jcr.Binary createBinary(String uploadId) throws IOException, RepositoryException {
		javax.jcr.Binary binary;
		try (InputStream in = openInputStream(uploadId)) {
			binary = session.getValueFactory().createBinary(in);
		}
		deleteQuietly(uploadId);
		return binary;
	}
}
