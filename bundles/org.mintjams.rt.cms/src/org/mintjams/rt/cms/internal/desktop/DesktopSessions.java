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

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.PathNotFoundException;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.security.Privilege;

import org.mintjams.cms.security.Encryptor;
import org.mintjams.jcr.security.EveryonePrincipal;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;
import org.mintjams.rt.cms.internal.security.auth.SealedTokens;
import org.mintjams.rt.cms.internal.security.auth.saml2.Saml2Credentials;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/**
 * The records of the desktop sessions of a workspace, one file per session
 * under {@code /var/desktop/sessions}, written with a service session. They
 * are in the repository so that every node of a cluster answers for a session
 * another node opened, and so that a session outlives a restart: the desktop
 * app that holds its URL may have unsaved work.
 *
 * <p>A record is named by the hash of the session's token and never holds the
 * token itself: whoever reads a record cannot use the session. The user's
 * sign-in identity is kept sealed with the installation key
 * ({@link SealedTokens}). The folder is closed to everyone when it is made;
 * the platform reads it with a service session, which access control does not
 * apply to.
 */
final class DesktopSessions {

	private static final String VAR_FOLDER_NAME = "var";
	private static final String DESKTOP_FOLDER_NAME = "desktop";
	private static final String SESSIONS_FOLDER_NAME = "sessions";
	private static final String SESSIONS_PATH = "/" + VAR_FOLDER_NAME + "/" + DESKTOP_FOLDER_NAME + "/" + SESSIONS_FOLDER_NAME;
	private static final String FILE_SUFFIX = ".json";

	private static final String IDENTITY_PREFIX = "midesk_";
	private static final String IDENTITY_TYPE = "desktop";

	/** 16 random bytes, URL-safe: what a token and a session id look like. */
	private static final Pattern TOKEN_PATTERN = Pattern.compile("[A-Za-z0-9_-]{22}");
	private static final Pattern HASH_PATTERN = Pattern.compile("[0-9a-f]{64}");

	/** A session that ended this long ago is forgotten. */
	private static final long KEEP_ENDED_MILLIS = 24L * 60 * 60 * 1000;
	/** What a handler may keep in a record ({@code state} and {@code info} together), in characters of JSON. */
	static final int MAX_NOTES_LENGTH = 32 * 1024;

	static final String REASON_EXPIRED = "expired";

	private static final SecureRandom RANDOM = new SecureRandom();

	private DesktopSessions() {}

	/** One session, as its record holds it. */
	static final class Record {
		/** The name the browser asks about the session by. It opens nothing. */
		String id;
		String tokenHash;
		String userId;
		/** The user's sign-in identity, sealed. */
		String identity;
		/** {@code <app relPath>/<name>}. */
		String handler;
		String fileId;
		/** Where the file was when the session was opened. */
		String path;
		long created;
		long expires;
		/** When the session ended, or 0 while it is open. */
		long ended;
		String reason;
		Map<String, Object> options = new LinkedHashMap<>();
		/** The handler's own notes; the platform does not read them. */
		Map<String, Object> state = new LinkedHashMap<>();
		/** What the handler tells the user's Webtop about the session. */
		Map<String, Object> info = new LinkedHashMap<>();

		boolean isOpen() {
			return ended == 0;
		}

		/**
		 * Ends the session when its time has passed. Returns whether it did:
		 * the record is then to be saved.
		 */
		boolean settle(long nowMillis) {
			if (ended == 0 && nowMillis > expires) {
				ended = expires;
				reason = REASON_EXPIRED;
				return true;
			}
			return false;
		}

		Saml2Credentials credentials(Encryptor encryptor) {
			JsonObject payload = SealedTokens.open(encryptor, IDENTITY_PREFIX, IDENTITY_TYPE, identity);
			if (payload == null) {
				return null;
			}
			try {
				return SealedTokens.getIdentity(payload);
			} catch (Throwable ex) {
				return null;
			}
		}

		String notesJson() {
			JsonObject json = new JsonObject();
			json.add("state", toJson(state));
			json.add("info", toJson(info));
			return json.toString();
		}
	}

	static Session login(String workspaceName) throws RepositoryException {
		return CmsService.getRepository().login(new CmsServiceCredentials(), workspaceName);
	}

	static String newToken() {
		byte[] bytes = new byte[16];
		RANDOM.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	static boolean isToken(String value) {
		return value != null && TOKEN_PATTERN.matcher(value).matches();
	}

	static String hash(String token) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
			StringBuilder hex = new StringBuilder(digest.length * 2);
			for (byte b : digest) {
				hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
			}
			return hex.toString();
		} catch (java.security.NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

	static String seal(Encryptor encryptor, Saml2Credentials credentials) {
		JsonObject payload = new JsonObject();
		SealedTokens.putIdentity(payload, credentials);
		return SealedTokens.seal(encryptor, IDENTITY_PREFIX, IDENTITY_TYPE, payload);
	}

	/** The session the token opens, or {@code null}. */
	static Record findByToken(Session session, String token) throws RepositoryException {
		if (!isToken(token)) {
			return null;
		}
		try {
			return read(session.getNode(SESSIONS_PATH + "/" + hash(token) + FILE_SUFFIX));
		} catch (PathNotFoundException ex) {
			return null;
		}
	}

	/** The user's session of that id, or {@code null}. */
	static Record findById(Session session, String userId, String id) throws RepositoryException {
		if (!isToken(id)) {
			return null;
		}
		for (Record record : list(session, userId)) {
			if (id.equals(record.id)) {
				return record;
			}
		}
		return null;
	}

	/** The user's sessions: those open, and those that ended within the last day. Oldest first. */
	static List<Record> list(Session session, String userId) throws RepositoryException {
		List<Record> records = new ArrayList<>();
		if (!session.nodeExists(SESSIONS_PATH)) {
			return records;
		}
		for (NodeIterator i = session.getNode(SESSIONS_PATH).getNodes(); i.hasNext();) {
			Record record = read(i.nextNode());
			if (record != null && userId.equals(record.userId)) {
				records.add(record);
			}
		}
		records.sort((a, b) -> Long.compare(a.created, b.created));
		return records;
	}

	/**
	 * Removes the records of sessions that ended more than a day ago. Nothing
	 * runs in the background for this: it is done when a session is opened.
	 */
	static void sweep(Session session, long nowMillis) {
		try {
			if (!session.nodeExists(SESSIONS_PATH)) {
				return;
			}
			boolean removed = false;
			for (NodeIterator i = session.getNode(SESSIONS_PATH).getNodes(); i.hasNext();) {
				Node file = i.nextNode();
				Record record = read(file);
				long end = (record == null) ? 0 : (record.ended != 0) ? record.ended : record.expires;
				// A record that cannot be read opens nothing; it goes with the next sweep after its file is a day old.
				if (record == null) {
					java.util.Date modified = JCRs.getLastModified(file);
					end = (modified == null) ? 0 : modified.getTime();
				}
				if (nowMillis - end > KEEP_ENDED_MILLIS) {
					file.remove();
					removed = true;
				}
			}
			if (removed) {
				session.save();
			}
		} catch (Throwable ex) {
			try {
				session.refresh(false);
			} catch (Throwable ignore) {}
			CmsService.getLogger(DesktopSessions.class).warn("The records of ended desktop sessions could not be removed.", ex);
		}
	}

	/** Removes the record. One that is already gone is no error. */
	static void remove(Session session, Record record) throws RepositoryException {
		String path = SESSIONS_PATH + "/" + record.tokenHash + FILE_SUFFIX;
		try {
			if (session.nodeExists(path)) {
				session.getNode(path).remove();
				session.save();
			}
		} catch (RepositoryException | RuntimeException ex) {
			try {
				session.refresh(false);
			} catch (Throwable ignore) {}
			throw ex;
		}
	}

	/** Writes the record, new or changed. */
	static void save(Session session, Record record) throws RepositoryException {
		if (record.tokenHash == null || !HASH_PATTERN.matcher(record.tokenHash).matches()) {
			throw new RepositoryException("Not a desktop session record.");
		}
		if (record.notesJson().length() > MAX_NOTES_LENGTH) {
			throw new RepositoryException("The handler keeps more in the session than a record holds.");
		}
		JsonObject json = new JsonObject();
		json.addProperty("id", record.id);
		json.addProperty("user", record.userId);
		json.addProperty("identity", record.identity);
		json.addProperty("handler", record.handler);
		json.addProperty("fileId", record.fileId);
		json.addProperty("path", record.path);
		json.addProperty("created", record.created);
		json.addProperty("expires", record.expires);
		json.addProperty("ended", record.ended);
		json.addProperty("reason", record.reason);
		json.add("options", toJson(record.options));
		json.add("state", toJson(record.state));
		json.add("info", toJson(record.info));

		try {
			Node folder = folder(session);
			String fileName = record.tokenHash + FILE_SUFFIX;
			Node file = JCRs.exists(folder, fileName) ? folder.getNode(fileName) : JCRs.createFile(folder, fileName);
			JCRs.write(file, new ByteArrayInputStream(json.toString().getBytes(StandardCharsets.UTF_8)));
			JCRs.setProperty(file, "jcr:mimeType", "application/json");
			session.save();
		} catch (RepositoryException | RuntimeException ex) {
			try {
				session.refresh(false);
			} catch (Throwable ignore) {}
			throw ex;
		}
	}

	/** The folder of the records. Made on first use, and closed to everyone then. */
	private static Node folder(Session session) throws RepositoryException {
		if (session.nodeExists(SESSIONS_PATH)) {
			return session.getNode(SESSIONS_PATH);
		}
		Node var = JCRs.getOrCreateFolder(session.getRootNode(), VAR_FOLDER_NAME);
		boolean made = !JCRs.exists(var, DESKTOP_FOLDER_NAME);
		Node desktop = JCRs.getOrCreateFolder(var, DESKTOP_FOLDER_NAME);
		Node sessions = JCRs.getOrCreateFolder(desktop, SESSIONS_FOLDER_NAME);
		session.save();
		if (made) {
			// The root of a workspace lets everyone read.
			JCRs.addAccessControlEntry(desktop, new EveryonePrincipal(), false, Privilege.JCR_READ);
			session.save();
		}
		return sessions;
	}

	private static Record read(Node file) {
		try {
			String name = file.getName();
			if (!name.endsWith(FILE_SUFFIX) || !JCRs.isFile(file)) {
				return null;
			}
			String tokenHash = name.substring(0, name.length() - FILE_SUFFIX.length());
			if (!HASH_PATTERN.matcher(tokenHash).matches()) {
				return null;
			}
			JsonObject json = JsonParser.parseString(JCRs.getContentAsString(file)).getAsJsonObject();
			Record record = new Record();
			record.tokenHash = tokenHash;
			record.id = json.get("id").getAsString();
			record.userId = json.get("user").getAsString();
			record.identity = json.get("identity").getAsString();
			record.handler = json.get("handler").getAsString();
			record.fileId = json.get("fileId").getAsString();
			record.path = json.get("path").getAsString();
			record.created = json.get("created").getAsLong();
			record.expires = json.get("expires").getAsLong();
			record.ended = json.get("ended").getAsLong();
			record.reason = (json.has("reason") && !json.get("reason").isJsonNull()) ? json.get("reason").getAsString() : null;
			record.options = toMap(json.get("options"));
			record.state = toMap(json.get("state"));
			record.info = toMap(json.get("info"));
			return record;
		} catch (Throwable ex) {
			// A record that cannot be read opens nothing.
			try {
				CmsService.getLogger(DesktopSessions.class).warn("Unreadable desktop session record: " + file.getPath(), ex);
			} catch (Throwable ignore) {}
			return null;
		}
	}

	// ---- JSON, as plain maps, lists, strings, numbers and booleans ----

	static JsonElement toJson(Object value) {
		if (value == null) {
			return JsonNull.INSTANCE;
		}
		if (value instanceof Map) {
			JsonObject object = new JsonObject();
			for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
				if (e.getKey() != null) {
					object.add(String.valueOf(e.getKey()), toJson(e.getValue()));
				}
			}
			return object;
		}
		if (value instanceof Iterable) {
			JsonArray array = new JsonArray();
			for (Object item : (Iterable<?>) value) {
				array.add(toJson(item));
			}
			return array;
		}
		if (value instanceof Boolean) {
			return new JsonPrimitive((Boolean) value);
		}
		if (value instanceof Number) {
			return new JsonPrimitive((Number) value);
		}
		if (value instanceof java.util.Date) {
			return new JsonPrimitive(((java.util.Date) value).getTime());
		}
		// A string, and whatever else a script puts there (a GString, say).
		return new JsonPrimitive(value.toString());
	}

	static Map<String, Object> toMap(JsonElement element) {
		Map<String, Object> map = new LinkedHashMap<>();
		if (element != null && element.isJsonObject()) {
			for (Map.Entry<String, JsonElement> e : element.getAsJsonObject().entrySet()) {
				map.put(e.getKey(), toValue(e.getValue()));
			}
		}
		return map;
	}

	private static Object toValue(JsonElement element) {
		if (element == null || element.isJsonNull()) {
			return null;
		}
		if (element.isJsonObject()) {
			return toMap(element);
		}
		if (element.isJsonArray()) {
			List<Object> list = new ArrayList<>();
			for (JsonElement item : element.getAsJsonArray()) {
				list.add(toValue(item));
			}
			return list;
		}
		JsonPrimitive primitive = element.getAsJsonPrimitive();
		if (primitive.isBoolean()) {
			return primitive.getAsBoolean();
		}
		if (primitive.isNumber()) {
			double number = primitive.getAsDouble();
			// A whole number comes back as one: a count or a time a script wrote stays a long.
			if (number == Math.rint(number) && Math.abs(number) < 9.0e15) {
				return primitive.getAsLong();
			}
			return number;
		}
		return primitive.getAsString();
	}

}
