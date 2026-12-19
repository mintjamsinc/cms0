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

import java.util.Collections;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.mintjams.script.resource.Resource;
import org.mintjams.script.resource.Session;

/**
 * A desktop session, as its handler sees it for the length of one call: the
 * opening, one request of the desktop app, or the user's closing.
 *
 * <p>Everything here is the session's user's: {@link #getFile()} and
 * {@link #getRepository()} read and write with the user's rights, whoever
 * sent the request. The handler keeps what it must remember between calls in
 * {@link #getState()}, tells the user's Webtop about the session through
 * {@link #getInfo()}, and decides how long the session lasts with
 * {@link #extend} and {@link #end}. The token, the user and the longest a
 * session may last are not the handler's to change.
 */
public final class DesktopSession {

	private final DesktopSessions.Record fRecord;
	private final String fWorkspaceName;
	private final String fUrl;
	private final String fPath;
	private final Session fRepository;
	private final Resource fFile;
	private final HttpServletRequest fRequest;
	private final HttpServletResponse fResponse;
	private final long fLatestExpiry;

	DesktopSession(DesktopSessions.Record record, String workspaceName, String url, String path, Session repository,
			Resource file, HttpServletRequest request, HttpServletResponse response, long latestExpiry) {
		fRecord = record;
		fWorkspaceName = workspaceName;
		fUrl = url;
		fPath = path;
		fRepository = repository;
		fFile = file;
		fRequest = request;
		fResponse = response;
		fLatestExpiry = latestExpiry;
	}

	/** The name the user's Webtop knows the session by. */
	public String getId() {
		return fRecord.id;
	}

	/** The handler's own name, {@code <app relPath>/<name>}. */
	public String getHandler() {
		return fRecord.handler;
	}

	public String getWorkspace() {
		return fWorkspaceName;
	}

	/** The user who opened the session, and as whom every call is served. */
	public String getUserId() {
		return fRecord.userId;
	}

	/** The file the session is for, read and written as the user. */
	public Resource getFile() {
		return fFile;
	}

	/** The user's session of the repository. A change the handler makes is the handler's to commit. */
	public Session getRepository() {
		return fRepository;
	}

	/**
	 * The address the desktop app reaches this session at, ending with a
	 * slash: what follows it is {@link #getPath()} of the request that comes
	 * back. It is the session's credential — it is handed to the desktop app
	 * and to nobody else. {@code null} when the user closes the session: the
	 * platform keeps no address, so it has none to give then.
	 */
	public String getUrl() {
		return fUrl;
	}

	/**
	 * What follows the session's address in the request, without a leading
	 * slash; empty for the address itself (the "folder"), and when the call
	 * is not a request of the desktop app.
	 */
	public String getPath() {
		return fPath;
	}

	/** The desktop app's request, or {@code null} when the call is not one. */
	public HttpServletRequest getRequest() {
		return fRequest;
	}

	/** The answer to the desktop app's request, or {@code null} when the call is not one. */
	public HttpServletResponse getResponse() {
		return fResponse;
	}

	/** What the opening was given as {@code options}. */
	public Map<String, Object> getOptions() {
		return Collections.unmodifiableMap(fRecord.options);
	}

	/**
	 * The handler's notes, kept from call to call: maps, lists, strings,
	 * numbers and booleans. Nobody else reads them.
	 */
	public Map<String, Object> getState() {
		return fRecord.state;
	}

	/**
	 * What the user's Webtop is told about the session (how far it is, what
	 * was saved), kept from call to call like the notes. Nothing here is
	 * secret from the user.
	 */
	public Map<String, Object> getInfo() {
		return fRecord.info;
	}

	/** When the session was opened, in milliseconds. */
	public long getCreated() {
		return fRecord.created;
	}

	/** When the session ends unless it is extended, in milliseconds. */
	public long getExpires() {
		return fRecord.expires;
	}

	public boolean isEnded() {
		return !fRecord.isOpen();
	}

	/**
	 * Makes the session last {@code seconds} from now, whether that is longer
	 * or shorter than it would have lasted — but never beyond the longest a
	 * session may last.
	 */
	public void extend(long seconds) {
		if (!fRecord.isOpen()) {
			return;
		}
		long expires = System.currentTimeMillis() + Math.max(1, seconds) * 1000L;
		fRecord.expires = Math.min(expires, fLatestExpiry);
	}

	/** Ends the session: its address answers nothing from now on. */
	public void end(String reason) {
		if (!fRecord.isOpen()) {
			return;
		}
		fRecord.ended = System.currentTimeMillis();
		fRecord.reason = (reason == null || reason.trim().isEmpty()) ? "ended"
				: (reason.length() > 64) ? reason.substring(0, 64) : reason;
	}

}
