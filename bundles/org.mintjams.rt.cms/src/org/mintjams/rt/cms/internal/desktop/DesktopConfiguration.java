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

package org.mintjams.rt.cms.internal.desktop;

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
 * Configuration of the desktop sessions, read from
 * {@code <repository>/etc/desktop.yml}.
 *
 * <pre>
 * enabled: true         # false: no session is opened, and those open are answered no more
 * session:
 *     ttl: 36000        # seconds; the longest a session lasts, however often it is extended
 *     idle: 1800        # seconds; how long a session lasts when its handler does not extend it
 * https:
 *     required: true    # a session is opened over HTTPS only (the loopback address excepted)
 * </pre>
 *
 * <p>The file is optional: without it the defaults apply. It is re-read
 * whenever its modification time changes, so a change applies without a
 * restart.
 *
 * <p>A file that exists but cannot be read or parsed <strong>stops sessions
 * from being opened</strong> rather than falling back to the defaults: a
 * switch turned off here would otherwise silently be on. Sessions already
 * open are held to the defaults meanwhile.
 */
final class DesktopConfiguration {

	static final String FILE_NAME = "desktop.yml";

	static final long DEFAULT_SESSION_TTL_SECONDS = 10L * 60 * 60;
	static final long DEFAULT_SESSION_IDLE_SECONDS = 30L * 60;

	private static volatile DesktopConfiguration fCached;

	private final long fLastModified;
	private final String fError;
	private final boolean fEnabled;
	private final long fSessionTtlSeconds;
	private final long fSessionIdleSeconds;
	private final boolean fHttpsRequired;

	/** The current configuration, reloaded when {@code desktop.yml} changed on disk. */
	static DesktopConfiguration get() {
		Path file = CmsService.getEtcPath().resolve(FILE_NAME);
		if (!Files.exists(file)) {
			DesktopConfiguration cached = fCached;
			if (cached != null && cached.fLastModified == -1) {
				return cached;
			}
			DesktopConfiguration missing = parse(-1, null);
			fCached = missing;
			return missing;
		}

		long lastModified;
		try {
			lastModified = Files.getLastModifiedTime(file).toMillis();
		} catch (Throwable ex) {
			return failed(-2, "Could not read " + FILE_NAME + ": " + ex.getMessage());
		}

		DesktopConfiguration cached = fCached;
		if (cached != null && cached.fLastModified == lastModified) {
			return cached;
		}

		DesktopConfiguration loaded;
		try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
			Object parsed = new Load(LoadSettings.builder().build()).loadFromInputStream(in);
			if (parsed != null && !(parsed instanceof Map)) {
				throw new IllegalArgumentException("the document is not a mapping");
			}
			loaded = parse(lastModified, (Map<?, ?>) parsed);
		} catch (Throwable ex) {
			CmsService.getLogger(DesktopConfiguration.class)
					.error("Invalid " + file + "; desktop sessions cannot be opened until it is fixed.", ex);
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
	static DesktopConfiguration parse(long lastModified, Map<?, ?> config) {
		return new DesktopConfiguration(lastModified, config, null);
	}

	/** A configuration that could not be loaded: sessions are not opened. */
	static DesktopConfiguration failed(long lastModified, String error) {
		return new DesktopConfiguration(lastModified, null, error);
	}

	private DesktopConfiguration(long lastModified, Map<?, ?> config, String error) {
		fLastModified = lastModified;
		fError = error;

		Map<?, ?> root = (config != null) ? config : Collections.emptyMap();
		fEnabled = asBoolean(root.get("enabled"), true, "enabled");

		Map<?, ?> session = asMap(root.get("session"), "session");
		fSessionTtlSeconds = asPositiveLong(session.get("ttl"), DEFAULT_SESSION_TTL_SECONDS, "session.ttl");
		fSessionIdleSeconds = Math.min(fSessionTtlSeconds,
				asPositiveLong(session.get("idle"), DEFAULT_SESSION_IDLE_SECONDS, "session.idle"));

		Map<?, ?> https = asMap(root.get("https"), "https");
		fHttpsRequired = asBoolean(https.get("required"), true, "https.required");
	}

	/** Why the configuration could not be loaded, or {@code null} when it loaded. */
	String getError() {
		return fError;
	}

	/** Whether desktop sessions are served at all. */
	boolean isEnabled() {
		return fEnabled;
	}

	/** The longest a session lasts, counted from its opening. */
	long getSessionTtlSeconds() {
		return fSessionTtlSeconds;
	}

	/** How long a session lasts from its opening when its handler does not extend it; never more than the longest. */
	long getSessionIdleSeconds() {
		return fSessionIdleSeconds;
	}

	/** Whether a session is opened over HTTPS only. A request to the loopback address is let through either way. */
	boolean isHttpsRequired() {
		return fHttpsRequired;
	}

	private static Map<?, ?> asMap(Object value, String key) {
		if (value == null) {
			return Collections.emptyMap();
		}
		if (!(value instanceof Map)) {
			throw new IllegalArgumentException(key + " is not a mapping");
		}
		return (Map<?, ?>) value;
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
