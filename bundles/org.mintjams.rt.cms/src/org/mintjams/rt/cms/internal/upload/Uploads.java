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

package org.mintjams.rt.cms.internal.upload;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.mintjams.jcr.cluster.ClusterTransport;
import org.mintjams.jcr.cluster.ClusterTransport.Data;
import org.mintjams.rt.cms.internal.CmsService;

/**
 * The staging of chunked uploads ({@code initiateMultipartUpload} and what
 * follows it), on whichever node a request reaches.
 *
 * <p>The node that answers {@code initiate} owns the upload: it stages it on
 * its local disk ({@link UploadStaging}) and its node id is the first part of
 * the upload id ({@code <node id, base64url>.<random>}), so every node knows
 * the owner from the id alone. A request for the upload that reaches another
 * node is passed to the owner over the cluster's data connections: a chunk is
 * sent to it, and what is read (to complete the upload, set a binary
 * property, or send it to a drive) is read from it in ranges. Whatever is
 * written to the repository is written by the node that received the
 * request, in the user's session. In a standalone server there is no owner
 * part and everything is local.
 *
 * <p>An upload lives as long as its owner: when the owner stops or starts
 * again, the upload is gone and the browser starts over.
 */
public final class Uploads implements Closeable {

	/** The data messages of this type carry the operations passed to an upload's owner. */
	static final String DATA_TYPE = "upload";
	private static final long WRITE_TIMEOUT_MILLIS = 30000L;
	private static final long READ_TIMEOUT_MILLIS = 30000L;
	private static final long SWEEP_INTERVAL_MINUTES = 5;

	private static final Pattern RANDOM = Pattern.compile("[A-Za-z0-9_-]{22}");
	private static final Pattern OWNER = Pattern.compile("[A-Za-z0-9_-]{1,172}");

	private static volatile Uploads fInstance;

	private final ClusterTransport fTransport;
	private final String fNodeId;
	private final UploadStaging fStaging;
	private final SecureRandom fRandom = new SecureRandom();
	private final ScheduledExecutorService fSweeper;
	private AutoCloseable fHandler;

	private Uploads(ClusterTransport transport) {
		fTransport = transport;
		fNodeId = (transport == null) ? null : transport.getNodeId();
		fStaging = new UploadStaging(CmsService.getTemporaryDirectoryPath().resolve(UploadStaging.FOLDER));
		fSweeper = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "UploadStaging-Sweeper");
			t.setDaemon(true);
			return t;
		});
	}

	/** Starts the staging of this node; the cluster connections are {@code null} in a standalone server. */
	public static Uploads open(ClusterTransport transport) {
		Uploads uploads = new Uploads(transport);
		uploads.fStaging.clear();
		if (transport != null) {
			uploads.fHandler = transport.setDataHandler(DATA_TYPE, uploads::answer);
		}
		uploads.fSweeper.scheduleWithFixedDelay(uploads::sweep, SWEEP_INTERVAL_MINUTES, SWEEP_INTERVAL_MINUTES,
				TimeUnit.MINUTES);
		fInstance = uploads;
		return uploads;
	}

	public static Uploads get() {
		Uploads uploads = fInstance;
		if (uploads == null) {
			throw new IllegalStateException("Uploads are not available: the CMS service is not running.");
		}
		return uploads;
	}

	@Override
	public void close() {
		if (fInstance == this) {
			fInstance = null;
		}
		fSweeper.shutdownNow();
		if (fHandler != null) {
			try {
				fHandler.close();
			} catch (Throwable ignore) {}
		}
	}

	/** Bytes per chunk the browser sends. */
	public static int getChunkSize() {
		return UploadSettings.CHUNK_SIZE;
	}

	/** Whether the text has the shape of an upload id. */
	public static boolean isUploadId(String uploadId) {
		if (uploadId == null) {
			return false;
		}
		int dot = uploadId.indexOf('.');
		if (dot < 0) {
			return RANDOM.matcher(uploadId).matches();
		}
		return OWNER.matcher(uploadId.substring(0, dot)).matches()
				&& RANDOM.matcher(uploadId.substring(dot + 1)).matches();
	}

	// ---------------------------------------------------------------------
	// Operations
	// ---------------------------------------------------------------------

	/** Starts an upload owned by this node; answers its id. */
	public String initiate(String userId, String workspace) throws IOException {
		byte[] random = new byte[16];
		fRandom.nextBytes(random);
		String id = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
		if (fNodeId != null) {
			id = Base64.getUrlEncoder().withoutPadding().encodeToString(fNodeId.getBytes(StandardCharsets.UTF_8)) + "."
					+ id;
		}
		fStaging.initiate(id, userId, workspace);
		return id;
	}

	/**
	 * Writes a chunk at the offset, or after the last one when there is none.
	 * Answers the bytes the upload holds from offset 0 without a gap.
	 */
	public long append(String uploadId, String userId, String workspace, Long offset, byte[] data) throws IOException {
		if (data.length > UploadSettings.CHUNK_SIZE) {
			// Refused here, before it is passed on.
			throw new UploadException(UploadException.CHUNK_TOO_LARGE, "A chunk carries at most "
					+ UploadSettings.CHUNK_SIZE + " bytes; this one has " + data.length + ".",
					Map.of("chunkSize", UploadSettings.CHUNK_SIZE));
		}
		String owner = owner(uploadId);
		if (owner == null) {
			return fStaging.write(uploadId, userId, workspace, offset, data);
		}
		Map<String, Object> header = header("write", uploadId, userId, workspace);
		if (offset != null) {
			header.put("offset", offset);
		} else {
			// Names this append, so that the owner adds it once when the data
			// connection sends it again (a chunk with an offset is simply
			// written at its place again).
			byte[] append = new byte[12];
			fRandom.nextBytes(append);
			header.put("append", Base64.getUrlEncoder().withoutPadding().encodeToString(append));
		}
		return longOf(call(owner, uploadId, header, data, WRITE_TIMEOUT_MILLIS).getHeader(), "size");
	}

	/** The bytes the upload holds from offset 0 without a gap. */
	public long size(String uploadId, String userId, String workspace) throws IOException {
		String owner = owner(uploadId);
		if (owner == null) {
			return fStaging.size(uploadId, userId, workspace);
		}
		return longOf(call(owner, uploadId, header("size", uploadId, userId, workspace), null, READ_TIMEOUT_MILLIS)
				.getHeader(), "size");
	}

	/**
	 * The size of the whole upload, checked to be complete: up to
	 * {@code totalSize} when it is not negative, else up to its last chunk.
	 */
	public long completeSize(String uploadId, String userId, String workspace, long totalSize) throws IOException {
		String owner = owner(uploadId);
		if (owner == null) {
			return fStaging.completeSize(uploadId, userId, workspace, totalSize);
		}
		Map<String, Object> header = header("complete", uploadId, userId, workspace);
		header.put("totalSize", totalSize);
		return longOf(call(owner, uploadId, header, null, READ_TIMEOUT_MILLIS).getHeader(), "size");
	}

	/**
	 * Opens the whole upload for reading, checked to be complete (see
	 * {@link #completeSize}). On another node it is read from the owner in
	 * ranges as the stream is read.
	 */
	public InputStream open(String uploadId, String userId, String workspace, long totalSize) throws IOException {
		String owner = owner(uploadId);
		if (owner == null) {
			return fStaging.open(uploadId, userId, workspace, totalSize);
		}
		long size = completeSize(uploadId, userId, workspace, totalSize);
		return new RemoteStream(owner, uploadId, userId, workspace, size);
	}

	/** Removes the upload; answers whether there was one. */
	public boolean discard(String uploadId, String userId, String workspace) throws IOException {
		String owner = owner(uploadId);
		if (owner == null) {
			return fStaging.discard(uploadId, userId, workspace);
		}
		Object existed = call(owner, uploadId, header("discard", uploadId, userId, workspace), null,
				READ_TIMEOUT_MILLIS).getHeader().get("existed");
		return Boolean.TRUE.equals(existed);
	}

	/** Whether this node stages the upload. */
	public boolean isLocal(String uploadId) throws IOException {
		return owner(uploadId) == null;
	}

	/**
	 * The node that owns the upload, or {@code null} when it is this one. An
	 * id that names no node of this cluster names no upload.
	 */
	private String owner(String uploadId) throws IOException {
		if (!isUploadId(uploadId)) {
			throw UploadException.notFound(uploadId);
		}
		int dot = uploadId.indexOf('.');
		if (dot < 0) {
			if (fNodeId != null) {
				throw UploadException.notFound(uploadId);
			}
			return null;
		}
		String owner;
		try {
			owner = new String(Base64.getUrlDecoder().decode(uploadId.substring(0, dot)), StandardCharsets.UTF_8);
		} catch (IllegalArgumentException ex) {
			throw UploadException.notFound(uploadId);
		}
		if (fNodeId == null) {
			throw UploadException.notFound(uploadId);
		}
		return owner.equals(fNodeId) ? null : owner;
	}

	private static Map<String, Object> header(String op, String uploadId, String userId, String workspace) {
		Map<String, Object> header = new LinkedHashMap<>();
		header.put("op", op);
		header.put("uploadId", uploadId);
		header.put("userId", userId);
		header.put("workspace", workspace);
		return header;
	}

	/**
	 * Passes an operation to the owner. A node that could not take it this
	 * time is {@code UPLOAD_BUSY} (the browser sends it again); an owner that
	 * stopped is {@code UPLOAD_OWNER_STOPPED}; the owner's own refusals keep
	 * their codes.
	 */
	private Data call(String owner, String uploadId, Map<String, Object> header, byte[] body, long timeoutMillis)
			throws IOException {
		Data answer;
		try {
			answer = fTransport.send(owner, DATA_TYPE, new Data(header, body), timeoutMillis);
		} catch (ClusterTransport.NodeUnavailableException ex) {
			throw new UploadException(UploadException.OWNER_STOPPED, "The server that was receiving this upload has"
					+ " stopped. Upload the file again.");
		} catch (IOException ex) {
			CmsService.getLogger(getClass()).info("The upload " + uploadId + " could not be passed to cluster node '"
					+ owner + "': " + ex.getMessage());
			throw new UploadException(UploadException.BUSY, "The server that is receiving this upload could not be"
					+ " reached this time. Send the chunk again.");
		}
		UploadException refused = UploadException.fromMap(answer.getHeader());
		if (refused != null) {
			throw refused;
		}
		return answer;
	}

	private static long longOf(Map<String, Object> header, String key) throws IOException {
		Object value = header.get(key);
		if (!(value instanceof Number)) {
			throw new IOException("The answer carries no " + key + ".");
		}
		return ((Number) value).longValue();
	}

	// ---------------------------------------------------------------------
	// The owner's side
	// ---------------------------------------------------------------------

	/** Answers an operation another node passed on. Refusals are answers, not failures. */
	private Data answer(String fromNodeId, Data message) throws Exception {
		Map<String, Object> h = message.getHeader();
		String op = String.valueOf(h.get("op"));
		String uploadId = String.valueOf(h.get("uploadId"));
		String userId = String.valueOf(h.get("userId"));
		String workspace = String.valueOf(h.get("workspace"));
		Map<String, Object> answer = new LinkedHashMap<>();
		byte[] body = null;
		try {
			if (owner(uploadId) != null) {
				throw UploadException.notFound(uploadId);
			}
			switch (op) {
			case "write": {
				Object offset = h.get("offset");
				Object append = h.get("append");
				answer.put("size", fStaging.write(uploadId, userId, workspace,
						(offset instanceof Number) ? Long.valueOf(((Number) offset).longValue()) : null,
						message.getBody(), (append instanceof String) ? (String) append : null));
				break;
			}
			case "size":
				answer.put("size", fStaging.size(uploadId, userId, workspace));
				break;
			case "complete":
				answer.put("size", fStaging.completeSize(uploadId, userId, workspace,
						((Number) h.get("totalSize")).longValue()));
				break;
			case "read": {
				long offset = ((Number) h.get("offset")).longValue();
				int length = Math.min(ClusterTransport.MAX_DATA_BYTES, ((Number) h.get("length")).intValue());
				body = fStaging.read(uploadId, userId, workspace, offset, length);
				break;
			}
			case "discard":
				answer.put("existed", fStaging.discard(uploadId, userId, workspace));
				break;
			default:
				throw new IllegalArgumentException("Unknown upload operation: " + op);
			}
		} catch (UploadException ex) {
			return new Data(ex.toMap(), null);
		} catch (IllegalArgumentException ex) {
			return new Data(Map.of("error", "BAD_REQUEST", "message", String.valueOf(ex.getMessage())), null);
		}
		return new Data(answer, body);
	}

	private void sweep() {
		try {
			int removed = fStaging.sweep(System.currentTimeMillis());
			if (removed > 0) {
				CmsService.getLogger(getClass()).info("Removed " + removed + " upload(s) nobody had touched for 24"
						+ " hours; " + fStaging.count() + " staged, " + fStaging.total() + " bytes.");
			}
		} catch (Throwable ex) {
			CmsService.getLogger(getClass()).warn("An error occurred while removing stale uploads.", ex);
		}
	}

	/** Reads an upload of another node in ranges, as it is read. */
	private final class RemoteStream extends InputStream {
		private final String fOwner;
		private final String fUploadId;
		private final String fUserId;
		private final String fWorkspace;
		private final long fSize;
		private long fPosition;
		private byte[] fBuffer = new byte[0];
		private int fIndex;

		RemoteStream(String owner, String uploadId, String userId, String workspace, long size) {
			fOwner = owner;
			fUploadId = uploadId;
			fUserId = userId;
			fWorkspace = workspace;
			fSize = size;
		}

		private boolean fill() throws IOException {
			if (fIndex < fBuffer.length) {
				return true;
			}
			if (fPosition >= fSize) {
				return false;
			}
			Map<String, Object> header = header("read", fUploadId, fUserId, fWorkspace);
			header.put("offset", fPosition);
			header.put("length", (int) Math.min(ClusterTransport.MAX_DATA_BYTES, fSize - fPosition));
			byte[] got = call(fOwner, fUploadId, header, null, READ_TIMEOUT_MILLIS).getBody();
			if (got.length == 0) {
				throw UploadException.incomplete(fPosition);
			}
			fBuffer = got;
			fIndex = 0;
			fPosition += got.length;
			return true;
		}

		@Override
		public int read() throws IOException {
			return fill() ? (fBuffer[fIndex++] & 0xff) : -1;
		}

		@Override
		public int read(byte[] b, int off, int len) throws IOException {
			if (len == 0) {
				return 0;
			}
			if (!fill()) {
				return -1;
			}
			int n = Math.min(len, fBuffer.length - fIndex);
			System.arraycopy(fBuffer, fIndex, b, off, n);
			fIndex += n;
			return n;
		}
	}

}
