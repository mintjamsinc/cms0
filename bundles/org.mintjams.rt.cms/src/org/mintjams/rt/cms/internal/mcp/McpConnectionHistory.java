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


package org.mintjams.rt.cms.internal.mcp;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

import javax.jcr.Node;
import javax.jcr.RepositoryException;
import javax.jcr.Session;

import org.mintjams.jcr.JcrPath;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.util.ISO8601;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

/**
 * Who changed their MCP connection to a workspace, when and how, and which
 * clients they authorized: one JSON file per event, never changed afterwards,
 * at
 *
 * <pre>
 * /var/mcp/history/{yyyy}/{MM}/{time}_{user}_{event}_{random}.json
 * </pre>
 *
 * <p>The time is UTC, so the files of a folder sort by it. {@code /var/mcp} is
 * closed to everyone but administrators ({@code provisioning/records.yml}). The
 * history outlives the connection and the user it is about. What a client does
 * once it is connected is not in it but in the server log.
 */
final class McpConnectionHistory {

	private static final String HISTORY_ROOT = "/var/mcp/history";

	private static final DateTimeFormatter FOLDER_FORMAT = DateTimeFormatter.ofPattern("yyyy/MM")
			.withZone(ZoneOffset.UTC);
	private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS'Z'")
			.withZone(ZoneOffset.UTC);
	private static final SecureRandom RANDOM = new SecureRandom();
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	enum Event {
		TURNED_ON("turnedOn"),
		TURNED_OFF("turnedOff"),
		WRITE_ALLOWED("writeAllowed"),
		WRITE_DISALLOWED("writeDisallowed"),
		CLIENT_AUTHORIZED("clientAuthorized");

		private final String fName;

		Event(String name) {
			fName = name;
		}
	}

	private McpConnectionHistory() {}

	/**
	 * Adds an event. The caller saves the session, together with the change the
	 * event is about.
	 *
	 * @param write  whether clients may change content after the event
	 * @param client the client that was authorized, or {@code null}
	 */
	static void add(Session session, String workspaceName, String userId, Event event, boolean write,
			McpConnections.Client client, long atMillis) throws RepositoryException {
		Instant at = Instant.ofEpochMilli(atMillis);
		JsonObject json = new JsonObject();
		json.addProperty("at", ISO8601.format(at));
		json.addProperty("user", userId);
		json.addProperty("workspace", workspaceName);
		json.addProperty("event", event.fName);
		json.addProperty("write", write);
		if (client != null) {
			JsonObject c = new JsonObject();
			c.addProperty("name", client.getName());
			c.addProperty("redirectTarget", client.getRedirectTarget());
			json.add("client", c);
		}

		Node folder = JCRs.getOrCreateFolder(JcrPath.valueOf(HISTORY_ROOT + "/" + FOLDER_FORMAT.format(at)), session);
		Node file = JCRs.createFile(folder, TIME_FORMAT.format(at) + "_" + userId + "_" + event.fName + "_"
				+ String.format("%04x", RANDOM.nextInt(0x10000)) + ".json");
		JCRs.write(file, new ByteArrayInputStream(GSON.toJson(json).getBytes(StandardCharsets.UTF_8)));
		JCRs.setProperty(file, "jcr:mimeType", "application/json");
		JCRs.setProperty(file, "jcr:encoding", "UTF-8");
	}

}
