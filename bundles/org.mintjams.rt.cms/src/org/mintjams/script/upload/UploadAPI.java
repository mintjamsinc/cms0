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

package org.mintjams.script.upload;

import java.io.IOException;

import javax.jcr.Session;

import org.mintjams.rt.cms.internal.script.WorkspaceScriptContext;
import org.mintjams.rt.cms.internal.upload.UploadException;
import org.mintjams.rt.cms.internal.upload.Uploads;
import org.mintjams.script.ScriptingContext;

/**
 * The uploads a browser sent with {@code initiateMultipartUpload} and the
 * chunks after it, as a script reads them.
 *
 * <p>An upload belongs to the user who opened it, in the workspace it was
 * opened in. {@link #get} hands it only to that user's context; the
 * {@link Upload} it answers keeps the owner, so it can still be read after
 * the script has moved on to a service user's context.
 */
public class UploadAPI {

	private final WorkspaceScriptContext fContext;

	public UploadAPI(WorkspaceScriptContext context) {
		fContext = context;
	}

	public static UploadAPI get(ScriptingContext context) {
		return (UploadAPI) context.getAttribute(UploadAPI.class.getSimpleName());
	}

	/**
	 * The upload of the context's user. An id of another user's upload, of an
	 * upload that is gone, or of no upload at all is {@code UPLOAD_NOT_FOUND},
	 * and so is every id for a guest, anonymous, system or service context: no
	 * one but the user who opened an upload can tell whether it exists.
	 */
	public Upload get(String uploadId) throws IOException {
		Session session = fContext.adaptTo(Session.class);
		if (session == null || isNotAUser(session)) {
			throw notFound(uploadId);
		}
		String userId = session.getUserID();
		String workspace = session.getWorkspace().getName();
		// Refuses an id that is not this user's upload in this workspace.
		Uploads.get().size(uploadId, userId, workspace);
		return new Upload(uploadId, userId, workspace);
	}

	/** The most bytes one chunk may carry. */
	public int getChunkSize() {
		return Uploads.getChunkSize();
	}

	private static boolean isNotAUser(Session session) {
		if (!(session instanceof org.mintjams.jcr.Session)) {
			return true;
		}
		org.mintjams.jcr.Session jcrSession = (org.mintjams.jcr.Session) session;
		return jcrSession.isGuest() || jcrSession.isAnonymous() || jcrSession.isSystem() || jcrSession.isService();
	}

	private static UploadException notFound(String uploadId) {
		return new UploadException(UploadException.NOT_FOUND, "Upload not found: " + uploadId);
	}

}
