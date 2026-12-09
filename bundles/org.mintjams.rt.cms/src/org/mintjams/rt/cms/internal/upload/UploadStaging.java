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

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

import org.mintjams.rt.cms.internal.CmsService;

/**
 * The uploads this node stages, on its local disk: one folder per upload
 * under {@code <temporary directory>/uploads/<uploadId>}, holding
 * {@code upload.json} (who made it, in which workspace, when) and one file per
 * chunk, named by the chunk's offset. A chunk is written under a temporary
 * name and then renamed, so a half-written chunk is never seen and sending the
 * same offset again replaces it. The order the chunks arrive in does not
 * matter; reading follows the offsets from 0.
 *
 * <p>What the node knows of its uploads is kept in memory, so that every limit
 * is counted here, exactly, at once. The temporary directory is wiped when the
 * node starts, and so is this.
 *
 * <p>Every operation names the user and the workspace it is made for: an
 * upload is only ever seen by the user who made it, in the workspace it was
 * made in. Another user's upload answers as one that does not exist.
 */
final class UploadStaging {

	static final String FOLDER = "uploads";
	private static final String LEGACY_FOLDER = "graphql-uploads";
	private static final String RECORD = "upload.json";
	/** An upload nobody has touched for this long is removed. */
	static final long EXPIRY_MILLIS = 24L * 60 * 60 * 1000;

	private final Path fRoot;
	private final ConcurrentMap<String, Staged> fUploads = new ConcurrentHashMap<>();
	private final AtomicLong fTotal = new AtomicLong();

	UploadStaging(Path root) {
		fRoot = root;
	}

	/** Removes whatever an earlier run left (the temporary directory is normally wiped already). */
	void clear() {
		for (Path dir : new Path[] { fRoot, fRoot.getParent().resolve(LEGACY_FOLDER) }) {
			try {
				deleteTree(dir);
			} catch (Throwable ex) {
				CmsService.getLogger(getClass()).warn("Could not clear " + dir + ".", ex);
			}
		}
	}

	/** One staged upload: its chunks (offset → length) and how it is used. */
	static final class Staged {
		final String fId;
		final String fUserId;
		final String fWorkspace;
		final long fCreated;
		final Path fDir;
		/** Guarded by this. */
		final NavigableMap<Long, Integer> fChunks = new TreeMap<>();
		long fBytes;
		volatile long fTouched;
		int fReaders;
		boolean fGone;
		/** The name of the last append another node passed on, and where it went. */
		String fLastAppend;
		long fLastAppendAt;

		Staged(String id, String userId, String workspace, Path dir) {
			fId = id;
			fUserId = userId;
			fWorkspace = workspace;
			fCreated = System.currentTimeMillis();
			fTouched = fCreated;
			fDir = dir;
		}

		/** The end of the last chunk. */
		synchronized long end() {
			Map.Entry<Long, Integer> last = fChunks.lastEntry();
			return (last == null) ? 0L : last.getKey() + last.getValue();
		}

		/**
		 * The bytes in order from offset 0, or the first offset that is
		 * missing: before {@code totalSize}, or before a chunk that lies past a
		 * gap. A negative {@code totalSize} means the whole is what the chunks
		 * cover.
		 */
		synchronized List<Map.Entry<Long, Integer>> sequence(long totalSize) throws UploadException {
			List<Map.Entry<Long, Integer>> sequence = new ArrayList<>();
			long position = 0;
			for (;;) {
				Integer length = fChunks.get(position);
				if (length == null) {
					break;
				}
				sequence.add(Map.entry(position, length));
				position += length;
			}
			if (totalSize >= 0) {
				if (position < totalSize) {
					throw UploadException.incomplete(position);
				}
				if (position > totalSize) {
					throw new UploadException(UploadException.INCOMPLETE, "The upload holds " + position
							+ " bytes, more than the " + totalSize + " it was said to have.");
				}
			} else if (fChunks.ceilingKey(position) != null) {
				throw UploadException.incomplete(position);
			}
			return sequence;
		}
	}

	// ---------------------------------------------------------------------
	// Operations
	// ---------------------------------------------------------------------

	void initiate(String uploadId, String userId, String workspace) throws IOException {
		UploadSettings settings = UploadSettings.get();
		int open = 0;
		for (Staged s : fUploads.values()) {
			if (s.fUserId.equals(userId)) {
				open++;
			}
		}
		if (open >= settings.fMaxUploadsPerUser) {
			throw new UploadException(UploadException.LIMIT_EXCEEDED, "You have " + open + " uploads in progress on"
					+ " this server, as many as one may have. Wait until one of them finishes, then try again.",
					Map.of("limit", settings.fMaxUploadsPerUser));
		}
		checkRoom(settings, 0);
		Path dir = fRoot.resolve(uploadId);
		Files.createDirectories(dir);
		Staged staged = new Staged(uploadId, userId, workspace, dir);
		Map<String, Object> record = new LinkedHashMap<>();
		record.put("uploadId", uploadId);
		record.put("userId", userId);
		record.put("workspace", workspace);
		record.put("chunkSize", UploadSettings.CHUNK_SIZE);
		record.put("created", staged.fCreated);
		Files.write(dir.resolve(RECORD), CmsService.toJSON(record).getBytes(StandardCharsets.UTF_8));
		fUploads.put(uploadId, staged);
	}

	/**
	 * Writes a chunk at the offset, or after the last chunk when there is none.
	 * Answers the bytes held from offset 0 without a gap.
	 */
	long write(String uploadId, String userId, String workspace, Long offset, byte[] data) throws IOException {
		return write(uploadId, userId, workspace, offset, data, null);
	}

	/**
	 * As {@link #write(String, String, String, Long, byte[])}; an append
	 * (no offset) that another node passed on carries a name, and the same
	 * name again — the data connection sent it twice — is written at the
	 * same place as the first time rather than after it.
	 */
	long write(String uploadId, String userId, String workspace, Long offset, byte[] data, String append)
			throws IOException {
		if (data.length > UploadSettings.CHUNK_SIZE) {
			throw new UploadException(UploadException.CHUNK_TOO_LARGE, "A chunk carries at most "
					+ UploadSettings.CHUNK_SIZE + " bytes; this one has " + data.length + ".",
					Map.of("chunkSize", UploadSettings.CHUNK_SIZE));
		}
		if (offset != null && offset < 0) {
			throw new IllegalArgumentException("offset must not be negative");
		}
		Staged staged = find(uploadId, userId, workspace);
		UploadSettings settings = UploadSettings.get();
		if (offset == null) {
			// Appending to the end: the order is this node's, one at a time.
			synchronized (staged) {
				long at = (append != null && append.equals(staged.fLastAppend)) ? staged.fLastAppendAt : staged.end();
				Path part = writePart(staged, settings, at, data);
				commit(staged, at, data.length, part);
				if (append != null) {
					staged.fLastAppend = append;
					staged.fLastAppendAt = at;
				}
			}
		} else {
			Path part = writePart(staged, settings, offset, data);
			synchronized (staged) {
				commit(staged, offset, data.length, part);
			}
		}
		return contiguous(staged);
	}

	private Path writePart(Staged staged, UploadSettings settings, long offset, byte[] data) throws IOException {
		if (offset + data.length > settings.fMaxFileSize) {
			throw new UploadException(UploadException.TOO_LARGE, "The file is larger than the largest upload this"
					+ " server accepts (" + settings.fMaxFileSize + " bytes).", Map.of("limit", settings.fMaxFileSize));
		}
		// Sending a chunk again (a retry) replaces it: only what it adds counts.
		Integer replaced;
		synchronized (staged) {
			replaced = staged.fChunks.get(offset);
		}
		checkRoom(settings, data.length - ((replaced == null) ? 0 : replaced));
		Path part = staged.fDir.resolve("." + UUID.randomUUID() + ".part");
		try {
			Files.write(part, data);
		} catch (IOException ex) {
			Files.deleteIfExists(part);
			if (!Files.isDirectory(staged.fDir)) {
				throw UploadException.notFound(staged.fId);
			}
			throw ex;
		}
		return part;
	}

	/** Puts the written part in place of the offset's chunk; called holding the upload. */
	private void commit(Staged staged, long offset, int length, Path part) throws IOException {
		if (staged.fGone) {
			Files.deleteIfExists(part);
			throw UploadException.notFound(staged.fId);
		}
		Path chunk = staged.fDir.resolve(chunkName(offset));
		try {
			Files.move(part, chunk, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException ex) {
			Files.move(part, chunk, StandardCopyOption.REPLACE_EXISTING);
		} catch (IOException ex) {
			Files.deleteIfExists(part);
			throw ex;
		}
		Integer replaced = staged.fChunks.put(offset, length);
		long change = length - ((replaced == null) ? 0 : replaced);
		staged.fBytes += change;
		fTotal.addAndGet(change);
		staged.fTouched = System.currentTimeMillis();
	}

	/** Refuses when the node's staging is full or the disk would fall under its free space. */
	private void checkRoom(UploadSettings settings, long adding) throws IOException {
		if (fTotal.get() + adding > settings.fMaxStagingSize) {
			throw new UploadException(UploadException.STORAGE_FULL, "The server holds as many uploads as it may at"
					+ " the moment. Try again later.");
		}
		Files.createDirectories(fRoot);
		FileStore store = Files.getFileStore(fRoot);
		if (store.getUsableSpace() - adding < settings.minFreeSpace(store.getTotalSpace())) {
			throw new UploadException(UploadException.STORAGE_FULL, "The server is running out of disk space for"
					+ " uploads. Try again later.");
		}
	}

	/** The bytes held from offset 0 without a gap. */
	long size(String uploadId, String userId, String workspace) throws IOException {
		return contiguous(find(uploadId, userId, workspace));
	}

	private static long contiguous(Staged staged) {
		synchronized (staged) {
			long position = 0;
			for (;;) {
				Integer length = staged.fChunks.get(position);
				if (length == null) {
					return position;
				}
				position += length;
			}
		}
	}

	/**
	 * The whole upload, checked to be complete. The upload is marked as being
	 * read until the stream is closed, so the sweep leaves it alone.
	 */
	InputStream open(String uploadId, String userId, String workspace, long totalSize) throws IOException {
		Staged staged = find(uploadId, userId, workspace);
		List<Map.Entry<Long, Integer>> sequence = staged.sequence(totalSize);
		synchronized (staged) {
			if (staged.fGone) {
				throw UploadException.notFound(uploadId);
			}
			staged.fReaders++;
			staged.fTouched = System.currentTimeMillis();
		}
		return new ChunkStream(staged, sequence);
	}

	/** The size of the whole, checked to be complete. */
	long completeSize(String uploadId, String userId, String workspace, long totalSize) throws IOException {
		List<Map.Entry<Long, Integer>> sequence = find(uploadId, userId, workspace).sequence(totalSize);
		long size = 0;
		for (Map.Entry<Long, Integer> e : sequence) {
			size += e.getValue();
		}
		return size;
	}

	/** Up to {@code length} bytes from the offset, read across chunks. */
	byte[] read(String uploadId, String userId, String workspace, long offset, int length) throws IOException {
		Staged staged = find(uploadId, userId, workspace);
		staged.fTouched = System.currentTimeMillis();
		ByteArrayOutputStream out = new ByteArrayOutputStream(length);
		long position = offset;
		while (out.size() < length) {
			Map.Entry<Long, Integer> chunk;
			synchronized (staged) {
				chunk = staged.fChunks.floorEntry(position);
			}
			if (chunk == null || position >= chunk.getKey() + chunk.getValue()) {
				break;
			}
			int skip = (int) (position - chunk.getKey());
			int n = Math.min(length - out.size(), chunk.getValue() - skip);
			byte[] buffer = new byte[n];
			try (RandomAccessFile file = new RandomAccessFile(staged.fDir.resolve(chunkName(chunk.getKey())).toFile(), "r")) {
				file.seek(skip);
				file.readFully(buffer);
			} catch (IOException ex) {
				if (staged.fGone) {
					throw UploadException.notFound(uploadId);
				}
				throw ex;
			}
			out.write(buffer);
			position += n;
		}
		return out.toByteArray();
	}

	/** Removes the upload; answers whether there was one. */
	boolean discard(String uploadId, String userId, String workspace) throws IOException {
		Staged staged = fUploads.get(uploadId);
		if (staged == null || !staged.fUserId.equals(userId) || !staged.fWorkspace.equals(workspace)) {
			return false;
		}
		remove(staged);
		return true;
	}

	private void remove(Staged staged) {
		synchronized (staged) {
			if (staged.fGone) {
				return;
			}
			staged.fGone = true;
			fTotal.addAndGet(-staged.fBytes);
		}
		fUploads.remove(staged.fId, staged);
		try {
			deleteTree(staged.fDir);
		} catch (Throwable ex) {
			CmsService.getLogger(getClass()).warn("Could not delete the staged upload " + staged.fDir + ".", ex);
		}
	}

	/** Removes the uploads nobody has touched or read for {@link #EXPIRY_MILLIS}. */
	int sweep(long now) {
		int removed = 0;
		for (Staged staged : fUploads.values()) {
			synchronized (staged) {
				if (staged.fReaders > 0 || now - staged.fTouched < EXPIRY_MILLIS) {
					continue;
				}
			}
			remove(staged);
			removed++;
		}
		return removed;
	}

	/** The bytes staged on this node. */
	long total() {
		return fTotal.get();
	}

	int count() {
		return fUploads.size();
	}

	private Staged find(String uploadId, String userId, String workspace) throws UploadException {
		Staged staged = fUploads.get(uploadId);
		if (staged == null || !staged.fUserId.equals(userId) || !staged.fWorkspace.equals(workspace)) {
			throw UploadException.notFound(uploadId);
		}
		return staged;
	}

	static String chunkName(long offset) {
		return String.format("%018d", offset);
	}

	private static void deleteTree(Path dir) throws IOException {
		if (!Files.exists(dir)) {
			return;
		}
		if (Files.isDirectory(dir)) {
			try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
				for (Path entry : entries) {
					deleteTree(entry);
				}
			}
		}
		Files.deleteIfExists(dir);
	}

	/** Reads the chunks in order; closing it ends the read mark. */
	private static final class ChunkStream extends InputStream {
		private final Staged fStaged;
		private final Iterator<Map.Entry<Long, Integer>> fNext;
		private InputStream fCurrent;
		private boolean fClosed;

		ChunkStream(Staged staged, List<Map.Entry<Long, Integer>> sequence) {
			fStaged = staged;
			fNext = sequence.iterator();
		}

		private InputStream current() throws IOException {
			while (fCurrent == null) {
				if (!fNext.hasNext()) {
					return null;
				}
				long offset = fNext.next().getKey();
				try {
					fCurrent = new BufferedInputStream(Files.newInputStream(fStaged.fDir.resolve(chunkName(offset))),
							64 * 1024);
				} catch (IOException ex) {
					if (fStaged.fGone) {
						throw UploadException.notFound(fStaged.fId);
					}
					throw ex;
				}
			}
			return fCurrent;
		}

		@Override
		public int read() throws IOException {
			byte[] one = new byte[1];
			int n = read(one, 0, 1);
			return (n < 0) ? -1 : (one[0] & 0xff);
		}

		@Override
		public int read(byte[] b, int off, int len) throws IOException {
			if (len == 0) {
				return 0;
			}
			for (;;) {
				InputStream in = current();
				if (in == null) {
					return -1;
				}
				int n = in.read(b, off, len);
				if (n > 0) {
					return n;
				}
				in.close();
				fCurrent = null;
			}
		}

		@Override
		public void close() throws IOException {
			if (fClosed) {
				return;
			}
			fClosed = true;
			if (fCurrent != null) {
				fCurrent.close();
			}
			synchronized (fStaged) {
				fStaged.fReaders--;
				fStaged.fTouched = System.currentTimeMillis();
			}
		}
	}

}
