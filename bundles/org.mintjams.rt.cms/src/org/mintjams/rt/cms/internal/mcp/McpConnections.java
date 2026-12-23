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
import java.io.IOException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;

import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.PathNotFoundException;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.Value;

import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.WorkspaceUserHomes;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;
import org.mintjams.rt.cms.internal.security.UserHomeAccess;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * A user's MCP connection to a workspace: whether it is on, and what the
 * clients using it may do.
 *
 * <p>The user turns the connection on and off in Preferences. While it is on,
 * a client the user authorizes works as that user — also after the user has
 * signed out of the browser, which is what lets a client wait for something or
 * watch over it. Turning it off stops every client at once.
 *
 * <p>The connection is kept with the user's other preferences of the workspace
 * it belongs to, at {@code /home/users/<user>/preferences/mcp}, so it goes when
 * the user does. It is written with a service session and the user may only
 * read it: a change comes through here, and so into the history (see
 * {@link McpConnectionHistory}), which is saved together with it.
 *
 * <p>Each time the connection is turned on it starts a new <em>generation</em>.
 * Tokens carry the generation they were issued under (see
 * {@link McpAccessToken}) and are honoured only while it is the current one, so
 * no token survives an off-and-on.
 */
public final class McpConnections {

	private static final String PREFERENCES_FOLDER_NAME = "preferences";
	private static final String CATEGORY = "mcp";
	private static final String MIME_TYPE = "application/vnd.webtop." + CATEGORY;

	private static final String PROP_ENABLED = "mcpEnabled";
	private static final String PROP_ENABLED_AT = "mcpEnabledAt";
	private static final String PROP_GENERATION = "mcpGeneration";
	private static final String PROP_WRITE = "mcpWrite";
	/** One JSON object per client, most recent first. */
	private static final String PROP_CLIENTS = "mcpClients";

	/** Where earlier versions kept the connections, one {@code <user>.json} each. */
	private static final String EARLIER_CONNECTIONS_PATH = "/var/mcp/connections";
	private static final String EARLIER_FILE_SUFFIX = ".json";

	private static final String SYSTEM_WORKSPACE_NAME = "system";

	/** How many authorized clients a connection remembers, most recent first. */
	private static final int MAX_CLIENTS = 20;

	private McpConnections() {}

	/** The connection of {@code userId} to the workspace; off when the user never turned it on. */
	public static Connection get(String workspaceName, String userId) throws RepositoryException {
		Session session = CmsService.getRepository().login(new CmsServiceCredentials(), workspaceName);
		try {
			return read(session, userId);
		} finally {
			session.logout();
		}
	}

	/**
	 * Turns the connection on or off and sets whether its clients may change
	 * content. Turning it on while it is on only changes that setting; turning
	 * it on from off starts a new generation; turning it off forgets its clients.
	 */
	public static Connection set(String workspaceName, String userId, boolean enabled, boolean write, long nowMillis)
			throws RepositoryException {
		Session session = CmsService.getRepository().login(new CmsServiceCredentials(), workspaceName);
		try {
			Connection current = read(session, userId);
			Connection updated;
			if (!enabled) {
				updated = new Connection(false, current.getGeneration(), false, 0, Collections.emptyList());
			} else if (current.isEnabled()) {
				updated = new Connection(true, current.getGeneration(), write, current.getEnabledAtMillis(),
						current.getClients());
			} else {
				// Later than any generation before it, even if the clock stepped back.
				updated = new Connection(true, Math.max(nowMillis, current.getGeneration() + 1), write, nowMillis,
						Collections.emptyList());
			}
			McpConnectionHistory.Event event = changeOf(current, updated);
			if (event == null) {
				return current;
			}
			save(session, workspaceName, userId, updated, event, null, nowMillis);
			return updated;
		} finally {
			session.logout();
		}
	}

	/** What a change of the settings is in the history, or {@code null} when nothing changed. */
	private static McpConnectionHistory.Event changeOf(Connection current, Connection updated) {
		if (current.isEnabled() != updated.isEnabled()) {
			return updated.isEnabled() ? McpConnectionHistory.Event.TURNED_ON : McpConnectionHistory.Event.TURNED_OFF;
		}
		if (current.isWrite() != updated.isWrite()) {
			return updated.isWrite() ? McpConnectionHistory.Event.WRITE_ALLOWED
					: McpConnectionHistory.Event.WRITE_DISALLOWED;
		}
		return null;
	}

	/**
	 * Remembers that the user authorized a client, so that Preferences can show
	 * what is connected. Ignored when the connection is off or has moved on to
	 * another generation.
	 */
	public static void addClient(String workspaceName, String userId, long generation, Client client)
			throws RepositoryException {
		Session session = CmsService.getRepository().login(new CmsServiceCredentials(), workspaceName);
		try {
			Connection current = read(session, userId);
			if (!current.isEnabled() || current.getGeneration() != generation) {
				return;
			}
			List<Client> clients = new ArrayList<>();
			clients.add(client);
			for (Client existing : current.getClients()) {
				if (clients.size() >= MAX_CLIENTS) {
					break;
				}
				// Authorizing the same client again replaces its entry.
				if (!existing.getName().equals(client.getName())
						|| !existing.getRedirectTarget().equals(client.getRedirectTarget())) {
					clients.add(existing);
				}
			}
			save(session, workspaceName, userId, new Connection(true, current.getGeneration(), current.isWrite(),
					current.getEnabledAtMillis(), clients), McpConnectionHistory.Event.CLIENT_AUTHORIZED, client,
					client.getAuthorizedAtMillis());
		} finally {
			session.logout();
		}
	}

	private static Connection read(Session session, String userId) throws RepositoryException {
		Node file;
		try {
			file = session.getNode(pathOf(userId));
		} catch (PathNotFoundException ex) {
			return Connection.OFF;
		}

		try {
			Node content = JCRs.getContentNode(file);
			List<Client> clients = new ArrayList<>();
			if (content.hasProperty(PROP_CLIENTS)) {
				for (Value value : content.getProperty(PROP_CLIENTS).getValues()) {
					clients.add(toClient(JsonParser.parseString(value.getString()).getAsJsonObject()));
				}
			}
			return new Connection(content.getProperty(PROP_ENABLED).getBoolean(),
					content.getProperty(PROP_GENERATION).getLong(), content.getProperty(PROP_WRITE).getBoolean(),
					content.hasProperty(PROP_ENABLED_AT) ? content.getProperty(PROP_ENABLED_AT).getLong() : 0, clients);
		} catch (Throwable ex) {
			// A record that cannot be read grants nothing.
			CmsService.getLogger(McpConnections.class).warn("Unreadable MCP connection record: " + file.getPath(), ex);
			return Connection.OFF;
		}
	}

	/** Saves the connection and the history record of the change in one transaction. */
	private static void save(Session session, String workspaceName, String userId, Connection connection,
			McpConnectionHistory.Event event, Client client, long atMillis) throws RepositoryException {
		try {
			write(session, workspaceName, userId, connection);
			McpConnectionHistory.add(session, workspaceName, userId, event, connection.isWrite(), client, atMillis);
			session.save();
		} catch (RepositoryException | RuntimeException ex) {
			try {
				session.refresh(false);
			} catch (Throwable ignore) {}
			throw ex;
		}
	}

	/** Writes the connection into the user's preferences. The caller saves the session. */
	private static void write(Session session, String workspaceName, String userId, Connection connection)
			throws RepositoryException {
		String path = pathOf(userId);
		if (!session.nodeExists(UserHomeAccess.USERS_ROOT + "/" + userId)) {
			if (SYSTEM_WORKSPACE_NAME.equals(workspaceName)) {
				throw new RepositoryException("The user has no home: " + userId);
			}
			WorkspaceUserHomes.createUserHome(workspaceName, userId);
		}

		Node folder = JCRs.getOrCreateFolder(session.getNode(UserHomeAccess.USERS_ROOT + "/" + userId),
				PREFERENCES_FOLDER_NAME);
		boolean created = !session.nodeExists(path);
		Node file = created ? JCRs.createFile(folder, CATEGORY) : session.getNode(path);
		if (created) {
			JCRs.write(file, new ByteArrayInputStream(new byte[0]));
			JCRs.setProperty(file, "jcr:mimeType", MIME_TYPE);
			UserHomeAccess.makeReadOnly(file, userId);
		}

		Node content = JCRs.getContentNode(file);
		content.setProperty(PROP_ENABLED, connection.isEnabled());
		content.setProperty(PROP_GENERATION, connection.getGeneration());
		content.setProperty(PROP_WRITE, connection.isWrite());
		content.setProperty(PROP_ENABLED_AT, connection.getEnabledAtMillis());
		content.setProperty(PROP_CLIENTS, connection.getClients().stream()
				.map(client -> toJson(client).toString()).toArray(String[]::new));
		content.setProperty("jcr:lastModified", Calendar.getInstance());
	}

	static JsonObject toJson(Client client) {
		JsonObject json = new JsonObject();
		json.addProperty("name", client.getName());
		json.addProperty("redirectTarget", client.getRedirectTarget());
		json.addProperty("authorizedAt", client.getAuthorizedAtMillis());
		return json;
	}

	private static Client toClient(JsonObject json) {
		return new Client(json.get("name").getAsString(), json.get("redirectTarget").getAsString(),
				json.get("authorizedAt").getAsLong());
	}

	private static String pathOf(String userId) throws RepositoryException {
		if (userId == null || userId.isEmpty() || userId.indexOf('/') != -1) {
			throw new RepositoryException("Not a user id an MCP connection can be kept for.");
		}
		return UserHomeAccess.USERS_ROOT + "/" + userId + "/" + PREFERENCES_FOLDER_NAME + "/" + CATEGORY;
	}

	/**
	 * Moves the connections earlier versions kept under
	 * {@value #EARLIER_CONNECTIONS_PATH} into the users' preferences, as they
	 * are, so that the clients authorized then go on working. The record of a
	 * user who is gone is dropped. Called when a workspace is deployed, by one
	 * node at a time; does nothing once the folder is gone. A record that cannot
	 * be moved stays for the next start, and its connection is off until then:
	 * it does not stop the workspace from starting.
	 */
	public static void moveEarlierConnections(String workspaceName) {
		try {
			moveEarlierConnections0(workspaceName);
		} catch (Throwable ex) {
			CmsService.getLogger(McpConnections.class).warn("The MCP connections could not be moved into the users' "
					+ "preferences (" + workspaceName + ")", ex);
		}
	}

	private static void moveEarlierConnections0(String workspaceName) throws RepositoryException {
		Session session = CmsService.getRepository().login(new CmsServiceCredentials(), workspaceName);
		try {
			if (!session.nodeExists(EARLIER_CONNECTIONS_PATH)) {
				return;
			}
			List<String> names = new ArrayList<>();
			for (NodeIterator i = session.getNode(EARLIER_CONNECTIONS_PATH).getNodes(); i.hasNext();) {
				names.add(i.nextNode().getName());
			}

			int moved = 0;
			boolean complete = true;
			for (String name : names) {
				try {
					Node earlier = session.getNode(EARLIER_CONNECTIONS_PATH + "/" + name);
					String userId = name.endsWith(EARLIER_FILE_SUFFIX)
							? name.substring(0, name.length() - EARLIER_FILE_SUFFIX.length()) : "";
					if (!userId.isEmpty() && userExists(userId) && !session.nodeExists(pathOf(userId))) {
						write(session, workspaceName, userId, readEarlier(earlier));
						moved++;
					}
					earlier.remove();
					session.save();
				} catch (Throwable ex) {
					complete = false;
					session.refresh(false);
					CmsService.getLogger(McpConnections.class).warn("The MCP connection record could not be moved: "
							+ EARLIER_CONNECTIONS_PATH + "/" + name + " (" + workspaceName + ")", ex);
				}
			}
			if (complete) {
				session.getNode(EARLIER_CONNECTIONS_PATH).remove();
				session.save();
			}
			CmsService.getLogger(McpConnections.class).info("Moved " + moved
					+ " MCP connection(s) into the users' preferences (" + workspaceName + ")");
		} finally {
			session.logout();
		}
	}

	private static Connection readEarlier(Node file) throws RepositoryException, IOException {
		JsonObject json = JsonParser.parseString(JCRs.getContentAsString(file)).getAsJsonObject();
		List<Client> clients = new ArrayList<>();
		if (json.has("clients")) {
			for (JsonElement client : json.getAsJsonArray("clients")) {
				clients.add(toClient(client.getAsJsonObject()));
			}
		}
		return new Connection(json.get("enabled").getAsBoolean(), json.get("generation").getAsLong(),
				json.get("write").getAsBoolean(), json.get("enabledAt").getAsLong(), clients);
	}

	private static boolean userExists(String userId) throws RepositoryException {
		Session session = CmsService.getRepository().login(new CmsServiceCredentials(), SYSTEM_WORKSPACE_NAME);
		try {
			return session.nodeExists(
					UserHomeAccess.USERS_ROOT + "/" + userId + "/" + UserHomeAccess.PROFILE_NAME);
		} finally {
			session.logout();
		}
	}

	/** The state of one user's connection to one workspace. */
	public static final class Connection {
		static final Connection OFF = new Connection(false, 0, false, 0, Collections.emptyList());

		private final boolean fEnabled;
		private final long fGeneration;
		private final boolean fWrite;
		private final long fEnabledAtMillis;
		private final List<Client> fClients;

		private Connection(boolean enabled, long generation, boolean write, long enabledAtMillis,
				List<Client> clients) {
			fEnabled = enabled;
			fGeneration = generation;
			fWrite = write;
			fEnabledAtMillis = enabledAtMillis;
			fClients = Collections.unmodifiableList(new ArrayList<>(clients));
		}

		public boolean isEnabled() {
			return fEnabled;
		}

		/** Changes each time the connection is turned on; tokens of an earlier generation are dead. */
		public long getGeneration() {
			return fGeneration;
		}

		/** Whether the user lets clients change content. */
		public boolean isWrite() {
			return fWrite;
		}

		/** When the connection was turned on; {@code 0} while it is off. */
		public long getEnabledAtMillis() {
			return fEnabledAtMillis;
		}

		/** The clients authorized since the connection was turned on, most recent first. */
		public List<Client> getClients() {
			return fClients;
		}
	}

	/** A client the user authorized. */
	public static final class Client {
		private final String fName;
		private final String fRedirectTarget;
		private final long fAuthorizedAtMillis;

		public Client(String name, String redirectTarget, long authorizedAtMillis) {
			fName = name;
			fRedirectTarget = redirectTarget;
			fAuthorizedAtMillis = authorizedAtMillis;
		}

		/** The name the client registered under. It is the client's own claim. */
		public String getName() {
			return fName;
		}

		/** Where the authorization was delivered: the host of the client's redirect URI. */
		public String getRedirectTarget() {
			return fRedirectTarget;
		}

		public long getAuthorizedAtMillis() {
			return fAuthorizedAtMillis;
		}
	}

}
