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

import org.mintjams.cms.security.Encryptor;
import org.mintjams.rt.cms.internal.security.auth.SealedTokens;
import org.mintjams.rt.cms.internal.security.auth.saml2.Saml2Credentials;

import com.google.gson.JsonObject;

/**
 * The access token of one document session: who opened which file, in which
 * workspace, to edit or to view, until when — sealed with the installation key
 * (see {@link SealedTokens}), and stored nowhere on the server. How long it is
 * valid is the document sessions' own setting ({@code wopi.yml#token.ttl}, see
 * {@link WopiConfiguration}).
 *
 * <p>The identity is the user's sign-in identity as the browser login
 * established it, so every WOPI request is served under a session opened with
 * the same credentials the user's own requests use: the user's ACLs, groups
 * and roles apply, and a right taken away is taken away at once, whatever the
 * token says.
 *
 * <p>An edit token also carries the token of the JCR lock taken when the
 * session was opened (the edit lease). A save is accepted only while that
 * lock is still the file's lock.
 */
final class WopiAccessToken {

	static final String PREFIX = "miwopi_";
	private static final String TYPE = "wopi";

	final Saml2Credentials credentials;
	final String workspace;
	final String fileId;
	final boolean edit;
	final String lockToken;
	final String origin;
	final String service;
	final long expiresMillis;

	WopiAccessToken(Saml2Credentials credentials, String workspace, String fileId, boolean edit, String lockToken,
			String origin, String service, long expiresMillis) {
		this.credentials = credentials;
		this.workspace = workspace;
		this.fileId = fileId;
		this.edit = edit;
		this.lockToken = lockToken;
		this.origin = origin;
		this.service = service;
		this.expiresMillis = expiresMillis;
	}

	String seal(Encryptor encryptor) {
		JsonObject payload = new JsonObject();
		SealedTokens.putIdentity(payload, credentials);
		payload.addProperty("ws", workspace);
		payload.addProperty("fid", fileId);
		payload.addProperty("ed", edit);
		if (lockToken != null) {
			payload.addProperty("lt", lockToken);
		}
		payload.addProperty("org", origin);
		payload.addProperty("svc", service);
		payload.addProperty("exp", expiresMillis);
		return SealedTokens.seal(encryptor, PREFIX, TYPE, payload);
	}

	/**
	 * The token for a request to {@code fileId} in {@code workspace}, or null
	 * when it is not a valid one: not sealed here, expired, or issued for
	 * another file or workspace.
	 */
	static WopiAccessToken open(Encryptor encryptor, String value, String workspace, String fileId, long nowMillis) {
		JsonObject payload = SealedTokens.open(encryptor, PREFIX, TYPE, value);
		if (payload == null) {
			return null;
		}
		try {
			WopiAccessToken token = new WopiAccessToken(
					SealedTokens.getIdentity(payload),
					payload.get("ws").getAsString(),
					payload.get("fid").getAsString(),
					payload.get("ed").getAsBoolean(),
					payload.has("lt") ? payload.get("lt").getAsString() : null,
					payload.get("org").getAsString(),
					payload.get("svc").getAsString(),
					payload.get("exp").getAsLong());
			if (token.expiresMillis < nowMillis || !token.workspace.equals(workspace) || !token.fileId.equals(fileId)) {
				return null;
			}
			return token;
		} catch (Throwable ex) {
			return null;
		}
	}

}
