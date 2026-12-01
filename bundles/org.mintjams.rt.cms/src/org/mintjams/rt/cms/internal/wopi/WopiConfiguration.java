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

package org.mintjams.rt.cms.internal.wopi;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;

import org.mintjams.rt.cms.internal.CmsService;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

/**
 * Configuration of the WOPI host, read from {@code <repository>/etc/wopi.yml}.
 *
 * <pre>
 * token:
 *     ttl: 36000        # seconds; how long a document session's access token is valid
 * proof:
 *     required: true    # whether an editor must sign its calls (see {@link WopiProof})
 * </pre>
 *
 * <p>The file is optional: without it the defaults apply. It is re-read
 * whenever its modification time changes, so a change applies to the next
 * document that is opened without a restart; a session already open keeps the
 * lifetime its token was issued with.
 *
 * <p>A file that exists but cannot be read or parsed <strong>stops documents
 * from being opened</strong> rather than falling back to the defaults: a
 * lifetime shortened here would otherwise silently become the default one.
 * The editor's calls for documents already open are then held to the
 * defaults, so a signature is required of them.
 */
final class WopiConfiguration {

	static final String FILE_NAME = "wopi.yml";

	static final long DEFAULT_TOKEN_TTL_SECONDS = 10L * 60 * 60;

	private static volatile WopiConfiguration fCached;

	private final long fLastModified;
	private final String fError;
	private final long fTokenTtlSeconds;
	private final boolean fProofRequired;

	/** The current configuration, reloaded when {@code wopi.yml} changed on disk. */
	static WopiConfiguration get() {
		Path file = CmsService.getEtcPath().resolve(FILE_NAME);
		if (!Files.exists(file)) {
			WopiConfiguration cached = fCached;
			if (cached != null && cached.fLastModified == -1) {
				return cached;
			}
			WopiConfiguration missing = parse(-1, null);
			fCached = missing;
			return missing;
		}

		long lastModified;
		try {
			lastModified = Files.getLastModifiedTime(file).toMillis();
		} catch (Throwable ex) {
			return failed(-2, "Could not read " + FILE_NAME + ": " + ex.getMessage());
		}

		WopiConfiguration cached = fCached;
		if (cached != null && cached.fLastModified == lastModified) {
			return cached;
		}

		WopiConfiguration loaded;
		try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
			Object parsed = new Load(LoadSettings.builder().build()).loadFromInputStream(in);
			if (parsed != null && !(parsed instanceof Map)) {
				throw new IllegalArgumentException("the document is not a mapping");
			}
			loaded = parse(lastModified, (Map<?, ?>) parsed);
		} catch (Throwable ex) {
			CmsService.getLogger(WopiConfiguration.class)
					.error("Invalid " + file + "; documents cannot be opened until it is fixed.", ex);
			loaded = failed(lastModified, "Invalid " + FILE_NAME + ": " + ex.getMessage());
		}
		fCached = loaded;
		return loaded;
	}

	/**
	 * Builds a configuration from an already parsed document ({@code null} for
	 * the defaults). Throws when a value is of the wrong shape, so that a typo
	 * is not read as a default.
	 */
	static WopiConfiguration parse(long lastModified, Map<?, ?> config) {
		return new WopiConfiguration(lastModified, config, null);
	}

	/** A configuration that could not be loaded: documents are not opened. */
	static WopiConfiguration failed(long lastModified, String error) {
		return new WopiConfiguration(lastModified, null, error);
	}

	private WopiConfiguration(long lastModified, Map<?, ?> config, String error) {
		fLastModified = lastModified;
		fError = error;

		Map<?, ?> root = (config != null) ? config : Collections.emptyMap();
		Object token = root.get("token");
		if (token != null && !(token instanceof Map)) {
			throw new IllegalArgumentException("token is not a mapping");
		}
		Map<?, ?> tokenMap = (token != null) ? (Map<?, ?>) token : Collections.emptyMap();

		fTokenTtlSeconds = asPositiveLong(tokenMap.get("ttl"), DEFAULT_TOKEN_TTL_SECONDS, "token.ttl");

		Object proof = root.get("proof");
		if (proof != null && !(proof instanceof Map)) {
			throw new IllegalArgumentException("proof is not a mapping");
		}
		Map<?, ?> proofMap = (proof != null) ? (Map<?, ?>) proof : Collections.emptyMap();

		fProofRequired = asBoolean(proofMap.get("required"), true, "proof.required");
	}

	/** Why the configuration could not be loaded, or {@code null} when it loaded. */
	String getError() {
		return fError;
	}

	/** How long a document session's access token is valid. */
	long getTokenTtlSeconds() {
		return fTokenTtlSeconds;
	}

	/**
	 * Whether an editor must sign its calls. When it must, an editor whose
	 * discovery publishes no proof key opens no document, and its calls are
	 * refused; when it need not, such an editor's calls are accepted on the
	 * access token alone. An editor that publishes a key is held to it either
	 * way.
	 */
	boolean isProofRequired() {
		return fProofRequired;
	}

	private static boolean asBoolean(Object value, boolean defaultValue, String key) {
		if (value == null) {
			return defaultValue;
		}
		if (value instanceof Boolean) {
			return (Boolean) value;
		}
		String s = value.toString().trim();
		if (s.equalsIgnoreCase("true")) {
			return true;
		}
		if (s.equalsIgnoreCase("false")) {
			return false;
		}
		throw new IllegalArgumentException(key + " is neither true nor false: " + value);
	}

	private static long asPositiveLong(Object value, long defaultValue, String key) {
		if (value == null) {
			return defaultValue;
		}
		long n;
		try {
			n = (value instanceof Number) ? ((Number) value).longValue() : Long.parseLong(value.toString().trim());
		} catch (NumberFormatException ex) {
			throw new IllegalArgumentException(key + " is not a number: " + value);
		}
		if (n <= 0) {
			throw new IllegalArgumentException(key + " must be positive: " + value);
		}
		return n;
	}

}
