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
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.mintjams.cms.config.ConfigValues;
import org.mintjams.rt.cms.internal.CmsService;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

/**
 * The limits of the upload staging, read from {@code <repository>/etc/upload.yml}.
 *
 * <pre>
 * maxFileSize: 2GiB          # the largest file one upload may stage
 * maxStagingSize: 8GiB       # all uploads this node stages together
 * minFreeSpace: 10GiB        # leave at least this much free on the disk of
 *                            # the temporary directory (default: 10% of the
 *                            # disk or 10 GiB, whichever is smaller)
 * maxUploadsPerUser: 16      # uploads one user may have open on this node
 * </pre>
 *
 * <p>Sizes are bytes, or a number with {@code KiB}, {@code MiB}, {@code GiB}
 * or {@code TiB}. A value may be written as {@code ${env.NAME}} or
 * {@code ${env.NAME:-default}}. Every node counts for itself, against the
 * uploads it stages; give every node the same file.
 *
 * <p>The file is optional and re-read when it changes. A file that cannot be
 * read is logged and the defaults apply: a broken limit must not stop every
 * upload.
 */
final class UploadSettings {

	static final String FILE_NAME = "upload.yml";

	/** Bytes per chunk. Fixed: base64 in a GraphQL request, it stays under a proxy's default 1 MiB. */
	static final int CHUNK_SIZE = 512 * 1024;

	static final long DEFAULT_MAX_FILE_SIZE = 2L << 30;
	static final long DEFAULT_MAX_STAGING_SIZE = 8L << 30;
	static final long DEFAULT_MIN_FREE_SPACE_CAP = 10L << 30;
	static final int DEFAULT_MAX_UPLOADS_PER_USER = 16;

	private static final Pattern SIZE = Pattern.compile("(\\d+)\\s*([KMGT]i?B?)?", Pattern.CASE_INSENSITIVE);

	private static volatile UploadSettings fCached;

	private final long fLastModified;
	final long fMaxFileSize;
	final long fMaxStagingSize;
	/** {@code -1}: the default, computed from the disk. */
	final long fMinFreeSpace;
	final int fMaxUploadsPerUser;

	static UploadSettings get() {
		Path file = CmsService.getEtcPath().resolve(FILE_NAME);
		long lastModified = -1;
		try {
			if (Files.exists(file)) {
				lastModified = Files.getLastModifiedTime(file).toMillis();
			}
		} catch (Throwable ignore) {}
		UploadSettings cached = fCached;
		if (cached != null && cached.fLastModified == lastModified) {
			return cached;
		}
		UploadSettings loaded;
		if (lastModified == -1) {
			loaded = new UploadSettings(-1, Collections.emptyMap());
		} else {
			try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
				Object parsed = new Load(LoadSettings.builder().build()).loadFromInputStream(in);
				if (parsed != null && !(parsed instanceof Map)) {
					throw new IllegalArgumentException("the document is not a mapping");
				}
				loaded = new UploadSettings(lastModified, (parsed == null) ? Collections.emptyMap() : (Map<?, ?>) parsed);
				CmsService.getLogger(UploadSettings.class).info("Upload limits: maxFileSize=" + loaded.fMaxFileSize
						+ " maxStagingSize=" + loaded.fMaxStagingSize + " minFreeSpace="
						+ ((loaded.fMinFreeSpace < 0) ? "default" : String.valueOf(loaded.fMinFreeSpace))
						+ " maxUploadsPerUser=" + loaded.fMaxUploadsPerUser);
			} catch (Throwable ex) {
				CmsService.getLogger(UploadSettings.class).error("Invalid " + file + "; the default upload limits apply"
						+ " until it is fixed: " + ex.getMessage());
				loaded = new UploadSettings(lastModified, Collections.emptyMap());
			}
		}
		fCached = loaded;
		return loaded;
	}

	private UploadSettings(long lastModified, Map<?, ?> config) {
		fLastModified = lastModified;
		fMaxFileSize = size(config, "maxFileSize", DEFAULT_MAX_FILE_SIZE);
		fMaxStagingSize = size(config, "maxStagingSize", DEFAULT_MAX_STAGING_SIZE);
		fMinFreeSpace = size(config, "minFreeSpace", -1L);
		fMaxUploadsPerUser = (int) Math.min(Integer.MAX_VALUE, size(config, "maxUploadsPerUser",
				DEFAULT_MAX_UPLOADS_PER_USER));
	}

	/** The free space to keep on a disk of the given size. */
	long minFreeSpace(long diskSize) {
		return (fMinFreeSpace >= 0) ? fMinFreeSpace : Math.min(diskSize / 10, DEFAULT_MIN_FREE_SPACE_CAP);
	}

	private static long size(Map<?, ?> config, String key, long defaultValue) {
		Object value = config.get(key);
		if (value == null) {
			return defaultValue;
		}
		if (value instanceof Number) {
			return check(key, ((Number) value).longValue());
		}
		String text = ConfigValues.resolve(value.toString(), FILE_NAME + "#" + key).trim();
		if (text.isEmpty()) {
			return defaultValue;
		}
		Matcher m = SIZE.matcher(text);
		if (!m.matches()) {
			throw new IllegalArgumentException(key + ": '" + text + "' is not a size (e.g. 2GiB)");
		}
		long number = Long.parseLong(m.group(1));
		String unit = (m.group(2) == null) ? "" : m.group(2).toUpperCase(Locale.ROOT).substring(0, 1);
		int shift = unit.equals("K") ? 10 : unit.equals("M") ? 20 : unit.equals("G") ? 30 : unit.equals("T") ? 40 : 0;
		return check(key, number << shift);
	}

	private static long check(String key, long value) {
		if (value < 0) {
			throw new IllegalArgumentException(key + " must not be negative");
		}
		return value;
	}

}
