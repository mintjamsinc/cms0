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

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

import org.mintjams.rt.cms.internal.upload.Uploads;
import org.mintjams.tools.adapter.Adaptable;

/**
 * One upload, as {@link UploadAPI#get} handed it to its owner.
 *
 * <p>Reading does not use it up: the script saves what it read, then calls
 * {@link #remove}. One that is never removed is swept 24 hours after it was
 * last touched. It can be passed to {@code Resource.write} and
 * {@code Resource.setProperty}, which read it as a stream.
 */
public final class Upload implements Adaptable {

	private final String fUploadId;
	private final String fUserId;
	private final String fWorkspace;

	Upload(String uploadId, String userId, String workspace) {
		fUploadId = uploadId;
		fUserId = userId;
		fWorkspace = workspace;
	}

	public String getId() {
		return fUploadId;
	}

	/**
	 * The size of the whole upload. {@code UPLOAD_INCOMPLETE}, with the first
	 * missing offset, when the chunks leave a gap.
	 */
	public long getSize() throws IOException {
		return Uploads.get().completeSize(fUploadId, fUserId, fWorkspace, -1L);
	}

	/**
	 * Opens the whole upload for reading, checked to have no gap. An upload
	 * held by another node of the cluster is read from that node as the
	 * stream is read. The caller closes the stream.
	 */
	public InputStream getInputStream() throws IOException {
		return new BufferedInputStream(Uploads.get().open(fUploadId, fUserId, fWorkspace, -1L));
	}

	/** Discards the upload; answers whether there was one. */
	public boolean remove() throws IOException {
		return Uploads.get().discard(fUploadId, fUserId, fWorkspace);
	}

	@SuppressWarnings("unchecked")
	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		if (adapterType.equals(InputStream.class)) {
			try {
				return (AdapterType) getInputStream();
			} catch (IOException ex) {
				// Adapting cannot throw: the failure, with its upload code, is
				// carried out of the writer that asked for the stream.
				throw new UncheckedIOException(ex);
			}
		}
		return null;
	}

	@Override
	public String toString() {
		return "Upload[" + fUploadId + "]";
	}

}
