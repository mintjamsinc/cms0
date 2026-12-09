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

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * An upload refused for a reason the browser acts on: the code tells it
 * whether to send the same chunk again, to wait, or to give the upload up.
 * GraphQL answers it with the code as {@code extensions.code}, and with the
 * values of {@link #getExtensions()} beside it.
 */
public class UploadException extends IOException {

	private static final long serialVersionUID = 1L;

	/** The id names no upload of the caller (never made, discarded, swept, or its node restarted). */
	public static final String NOT_FOUND = "UPLOAD_NOT_FOUND";
	/** One append carried more than the chunk size. */
	public static final String CHUNK_TOO_LARGE = "UPLOAD_CHUNK_TOO_LARGE";
	/** The file would be larger than one upload may be. */
	public static final String TOO_LARGE = "UPLOAD_TOO_LARGE";
	/** The node holding the upload has no room for it now. */
	public static final String STORAGE_FULL = "UPLOAD_STORAGE_FULL";
	/** The caller has as many uploads open on the node as one may. */
	public static final String LIMIT_EXCEEDED = "UPLOAD_LIMIT_EXCEEDED";
	/** The node holding the upload could not take the chunk this time: send it again. */
	public static final String BUSY = "UPLOAD_BUSY";
	/** The node holding the upload has stopped; it is gone. */
	public static final String OWNER_STOPPED = "UPLOAD_OWNER_STOPPED";
	/** Bytes are missing; {@code offset} says from where. */
	public static final String INCOMPLETE = "UPLOAD_INCOMPLETE";

	private final String fCode;
	private final Map<String, Object> fExtensions;

	public UploadException(String code, String message) {
		this(code, message, null);
	}

	public UploadException(String code, String message, Map<String, Object> extensions) {
		super(message);
		fCode = code;
		fExtensions = (extensions == null) ? Collections.emptyMap()
				: Collections.unmodifiableMap(new LinkedHashMap<>(extensions));
	}

	public String getCode() {
		return fCode;
	}

	/** Values that go with the code, such as the missing {@code offset}. */
	public Map<String, Object> getExtensions() {
		return fExtensions;
	}

	static UploadException notFound(String uploadId) {
		return new UploadException(NOT_FOUND, "Upload not found: " + uploadId);
	}

	static UploadException incomplete(long offset) {
		return new UploadException(INCOMPLETE, "The upload is missing the bytes from offset " + offset + ".",
				Map.of("offset", offset));
	}

	/** As a header of the answer another node is sent. */
	Map<String, Object> toMap() {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("error", fCode);
		map.put("message", getMessage());
		if (!fExtensions.isEmpty()) {
			map.put("extensions", fExtensions);
		}
		return map;
	}

	/** The error another node answered with, or {@code null} when the answer is not one. */
	@SuppressWarnings("unchecked")
	static UploadException fromMap(Map<String, Object> map) {
		Object code = map.get("error");
		if (!(code instanceof String)) {
			return null;
		}
		Object extensions = map.get("extensions");
		return new UploadException((String) code, String.valueOf(map.get("message")),
				(extensions instanceof Map) ? (Map<String, Object>) extensions : null);
	}

}
