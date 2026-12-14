/*
 * Copyright (c) 2024 MintJams Inc.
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

package org.mintjams.rt.cms.internal.provisioning;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.jcr.NamespaceException;
import javax.jcr.NamespaceRegistry;
import javax.jcr.Node;
import javax.jcr.Value;
import javax.jcr.security.AccessControlEntry;
import javax.jcr.security.Privilege;

import org.mintjams.cms.security.UserCredentials;
import org.mintjams.jcr.security.AccessControlList;
import org.mintjams.jcr.security.EveryonePrincipal;
import org.mintjams.jcr.security.GroupPrincipal;
import org.mintjams.jcr.security.GuestPrincipal;
import org.mintjams.jcr.security.PrincipalIds;
import org.mintjams.jcr.security.PrincipalNotFoundException;
import org.mintjams.jcr.security.PrincipalUnavailableException;
import org.mintjams.jcr.security.PrincipalProvider;
import org.mintjams.jcr.security.RolePrincipal;
import org.mintjams.jcr.security.UserPrincipal;
import org.mintjams.rt.cms.internal.security.UserHomeAccess;
import org.mintjams.rt.cms.internal.security.PrincipalIdHistory;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.extensions.FolderExtensions;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;
import org.mintjams.rt.cms.internal.security.IdentityProfiles;
import org.mintjams.script.resource.Resource;
import org.mintjams.script.resource.Session;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

/**
 * Declarative identity and access provisioning for a workspace.
 *
 * <p>{@link org.mintjams.script.resource.Session#deploy()} delegates to this
 * component to apply the YAML descriptors found under
 * {@code <workspace>/etc/jcr/provisioning/}. Each {@code *.yml} / {@code *.yaml}
 * file is an independent descriptor designed and shipped by an application, so
 * multiple applications can provision side by side without colliding: drop one
 * file per application into the folder.</p>
 *
 * <p>A descriptor may declare the following top-level sections (all optional):</p>
 * <pre>
 * namespaces:            # JCR namespace mappings for the deployed workspace
 *   - prefix: acme
 *     uri: http://www.example.com/acme/1.0
 *
 * roles:                 # hierarchical roles, stored under /home/roles
 *   - id: administrator
 *     displayName: Administrators
 *     description: Built-in administrators
 *
 * groups:                # hierarchical groups, stored under /home/groups
 *   - id: commerce-operators
 *     displayName: Commerce Operators
 *
 * users:                 # users, stored under /home/users
 *   - id: alice
 *     password: changeit
 *     displayName: Alice Smith
 *     givenName: Alice
 *     sn: Smith
 *     mail: alice&#64;example.com
 *     enabled: true
 *     roles: [administrator]
 *     memberOf: [commerce-operators]
 *   - id: commerce-service-user # a service account: non-interactive identity
 *     service: true             # marks it as a service account (isService=true)
 *     displayName: Commerce Service
 *     memberOf: [commerce-service-group]
 *                               # no password: service accounts never sign in,
 *                               # they are only assumed via runAs
 *
 * nodes:                 # folders/files and their ACLs (mirrors jcr.yml defaultNodes)
 *   - path: /content/commerce
 *     primaryType: nt:folder      # optional; the node is created if missing
 *     acl:
 *       - group: commerce-operators
 *         privileges: jcr:read, jcr:write
 *         effect: allow
 *       - role: site-approver     # a role users hold (Identity Manager)
 *         privileges: jcr:read
 *         effect: allow
 * </pre>
 *
 * <p>Provisioning is <strong>idempotent</strong> because {@code deploy()} runs on
 * every boot: principals are created only when absent (passwords are never
 * reset), and access control entries are added only when an equivalent entry is
 * not already present.</p>
 *
 * <p>Identity (users/groups/roles) is always written to the {@code system}
 * workspace — the global identity store shared by every workspace — while ACLs
 * are applied to the resources of the workspace currently being deployed. The
 * identity data model (paths and {@code application/vnd.webtop.*} content types)
 * is the same one managed by the Identity Manager
 * ({@code org.mintjams.rt.cms.internal.graphql.IdpMutationExecutor}); keep the
 * two in sync.</p>
 */
public class Provisioner implements Closeable {

	/** The system workspace that owns the global identity store. */
	private static final String SYSTEM_WORKSPACE_NAME = "system";

	/** Identity store roots in the system workspace (see IdpQueryExecutor). */
	private static final String USERS_ROOT = "/home/users";
	private static final String ROLES_ROOT = "/home/roles";
	private static final String GROUPS_ROOT = "/home/groups";

	/** Content types used by the Identity Manager for each authorizable kind. */
	private static final String USER_CONTENT_TYPE = "application/vnd.webtop.user";
	private static final String GROUP_CONTENT_TYPE = "application/vnd.webtop.group";
	private static final String ROLE_CONTENT_TYPE = "application/vnd.webtop.role";

	private final Session fSession;
	private final String fWorkspaceName;

	private javax.jcr.Session fIdentitySession;
	private boolean fOwnsIdentitySession;

	private Listener fListener = Listener.NONE;
	/** The descriptor of the entry being applied, for the listener. */
	private String fSource;

	/** Whether this provisioner only works out what applying would do (see {@link #dryRun(boolean)}). */
	private boolean fDryRun;
	// What a dry run would have created so far, so that the entries after it
	// are judged as applying would judge them: namespaces (prefix to URI), the
	// ids of roles, groups and users, the paths of nodes and of the folders
	// above them, the access control entries added to each path, and the text
	// of each .extensions.yml.
	private final Map<String, String> fPlannedNamespaces = new HashMap<>();
	private final Set<String> fPlannedRoles = new HashSet<>();
	private final Set<String> fPlannedGroups = new HashSet<>();
	private final Set<String> fPlannedUsers = new HashSet<>();
	private final Set<String> fPlannedPaths = new HashSet<>();
	private final Map<String, List<AccessControlEntryDescriptor>> fPlannedEntries = new HashMap<>();
	private final Map<String, String> fPlannedFiles = new HashMap<>();

	/**
	 * Hears what the provisioner does with each entry. Every method is called
	 * on the thread doing the work. Without a listener the provisioner only
	 * logs, as it always has.
	 */
	public interface Listener {

		/** A listener that hears nothing. */
		Listener NONE = new Listener() {};

		/**
		 * What was done with an entry. An entry gives one item, a user with an
		 * unknown group or role one more for each such reference, an
		 * extensions entry one for each extension.
		 */
		default void item(ProvisioningItem item) {}

		/** An entry is done, whatever its outcome; once per entry, for progress. */
		default void entryDone() {}
	}

	/** Sets the listener; {@code null} for none. Returns this provisioner. */
	public Provisioner listener(Listener listener) {
		fListener = (listener != null) ? listener : Listener.NONE;
		return this;
	}

	/**
	 * With {@code true}, the provisioner saves nothing: it goes through the
	 * entries with the checks applying makes, and the listener hears what
	 * applying would do with each (created, existed, aclAdded, skipped), or
	 * the entry at which applying would fail, where the work stops as it
	 * would. What an entry would create counts as there for the entries after
	 * it. Returns this provisioner.
	 */
	public Provisioner dryRun(boolean dryRun) {
		fDryRun = dryRun;
		return this;
	}

	public Provisioner(Session session) {
		fSession = session;
		fWorkspaceName = session.getWorkspace().getName();
	}

	/**
	 * Applies every descriptor found directly under the given directory. The
	 * directory is optional: a workspace without provisioning descriptors is
	 * simply skipped, exactly like the content {@code deploy} folder.
	 */
	public void provision(Path provisioningPath) throws IOException {
		if (!Files.isDirectory(provisioningPath)) {
			return;
		}

		List<Path> descriptors;
		try (Stream<Path> stream = Files.list(provisioningPath)) {
			descriptors = stream
					.filter(Files::isRegularFile)
					.filter(Provisioner::isDescriptor)
					.sorted()
					.collect(Collectors.toList());
		}
		if (descriptors.isEmpty()) {
			return;
		}

		Map<String, Map<String, Object>> documents = new LinkedHashMap<>();
		for (Path descriptor : descriptors) {
			Map<String, Object> document = load(descriptor);
			if (document != null) {
				documents.put(descriptor.getFileName().toString(), document);
			}
		}
		provisionNamed(documents);
	}

	/**
	 * Applies descriptors that have already been read, in the same way as
	 * {@link #provision(Path)}. A descriptor is the mapping of one YAML
	 * document, so a package or any other source that does not keep its
	 * descriptors on the file system applies them through this method.
	 */
	public void provision(List<Map<String, Object>> documents) throws IOException {
		if (documents == null || documents.isEmpty()) {
			return;
		}
		List<Entry> all = new ArrayList<>();
		for (Map<String, Object> document : documents) {
			all.add(new Entry(null, document));
		}
		provisionEntries(all);
	}

	/**
	 * Applies descriptors that have already been read, like
	 * {@link #provision(List)}, keeping the name each was given (its key) so
	 * that the listener can tell which descriptor an item comes from.
	 */
	public void provisionNamed(Map<String, Map<String, Object>> documents) throws IOException {
		if (documents == null || documents.isEmpty()) {
			return;
		}
		List<Entry> all = new ArrayList<>();
		for (Map.Entry<String, Map<String, Object>> e : documents.entrySet()) {
			all.add(new Entry(e.getKey(), e.getValue()));
		}
		provisionEntries(all);
	}

	/** The number of entries the descriptors declare in the sections the provisioner applies. */
	public static int countEntries(Iterable<Map<String, Object>> documents) {
		int count = 0;
		for (Map<String, Object> document : documents) {
			if (document == null) {
				continue;
			}
			for (String section : SECTIONS) {
				Object value = document.get(section);
				if (value instanceof List) {
					count += ((List<?>) value).size();
				}
			}
		}
		return count;
	}

	private void provisionEntries(List<Entry> documents) throws IOException {
		// Aggregate every descriptor up front, then apply in well-defined phases
		// (namespaces -> roles -> groups -> users -> nodes) so that references
		// between authorizables resolve regardless of which file declared them,
		// and so that any custom namespace is registered before node/property
		// names that rely on it are written.
		List<Entry> namespaces = new ArrayList<>();
		List<Entry> roles = new ArrayList<>();
		List<Entry> groups = new ArrayList<>();
		List<Entry> users = new ArrayList<>();
		List<Entry> nodes = new ArrayList<>();
		List<Entry> extensions = new ArrayList<>();
		for (Entry document : documents) {
			if (document.definition == null) {
				continue;
			}
			fSource = document.source;
			namespaces.addAll(entries(document, "namespaces"));
			roles.addAll(entries(document, "roles"));
			groups.addAll(entries(document, "groups"));
			users.addAll(entries(document, "users"));
			nodes.addAll(entries(document, "nodes"));
			extensions.addAll(entries(document, "extensions"));
		}

		try {
			apply(namespaces, "namespaces", "prefix", this::provisionNamespace);
			apply(roles, "roles", "id", this::provisionRole);
			apply(groups, "groups", "id", this::provisionGroup);
			apply(users, "users", "id", this::provisionUser);
			apply(nodes, "nodes", "path", this::provisionNode);
			apply(extensions, "extensions", "path", this::provisionExtensions);
		} catch (IOException | RuntimeException ex) {
			throw ex;
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		} finally {
			fSource = null;
		}
	}

	private interface EntryAction {
		void apply(Map<String, Object> definition) throws Exception;
	}

	private void apply(List<Entry> entries, String section, String keyName, EntryAction action) throws Exception {
		for (Entry entry : entries) {
			fSource = entry.source;
			try {
				action.apply(entry.definition);
			} catch (Throwable ex) {
				String message = (ex.getMessage() != null) ? ex.getMessage() : ex.getClass().getName();
				fListener.item(item(section, string(entry.definition.get(keyName)), ProvisioningItem.FAILED).note(message));
				throw ex;
			}
			fListener.entryDone();
		}
	}

	/** The entries of a section of a descriptor, each named after the descriptor. */
	private List<Entry> entries(Entry document, String section) throws IOException {
		List<Entry> result = new ArrayList<>();
		try {
			for (Map<String, Object> definition : section(document.definition, section)) {
				result.add(new Entry(document.source, definition));
			}
		} catch (IOException ex) {
			throw (document.source != null) ? new IOException(ex.getMessage() + " (" + document.source + ")", ex) : ex;
		}
		return result;
	}

	private ProvisioningItem item(String section, String key, String outcome) {
		return new ProvisioningItem(fSource, section, key, outcome);
	}

	private void report(ProvisioningItem item) {
		fListener.item(item);
	}

	private static final class Entry {
		private final String source;
		private final Map<String, Object> definition;

		private Entry(String source, Map<String, Object> definition) {
			this.source = source;
			this.definition = definition;
		}
	}

	/**
	 * Closes the homes of the workspace being deployed to everyone but their
	 * owners (see {@link UserHomeAccess}). Homes are created closed; this brings
	 * along those created before they were, and is a no-op once every home is.
	 */
	public void protectUserHomes() throws IOException {
		try {
			javax.jcr.Session session = fSession.adaptTo(javax.jcr.Session.class);
			int changed = UserHomeAccess.protectAll(session);
			if (changed > 0) {
				session.save();
				CmsService.getLogger(getClass()).info("Closed user homes to other users: " + changed
						+ " access control list(s) changed (" + fWorkspaceName + ")");
			}
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	// =========================================================================
	// Namespace provisioning (current workspace)
	// =========================================================================

	/**
	 * Registers a JCR namespace mapping on the workspace currently being deployed.
	 *
	 * <p>Registration is idempotent: a mapping that already exists exactly as
	 * declared is left untouched. A prefix that is already bound to a different URI
	 * (or a URI already bound to a different prefix) is reported as a conflict
	 * rather than silently remapped, so an application can never quietly hijack a
	 * namespace another descriptor depends on.</p>
	 */
	private void provisionNamespace(Map<String, Object> definition) throws Exception {
		String prefix = string(definition.get("prefix"));
		if (Strings.isEmpty(prefix)) {
			throw new IOException("A prefix is required for every namespace provisioning entry.");
		}
		prefix = prefix.trim();
		String uri = string(definition.get("uri"));
		if (Strings.isEmpty(uri)) {
			throw new IOException("A uri is required for namespace provisioning entry: " + prefix);
		}
		uri = uri.trim();

		javax.jcr.Session session = fSession.adaptTo(javax.jcr.Session.class);
		NamespaceRegistry registry = session.getWorkspace().getNamespaceRegistry();

		// Idempotency / conflict detection by prefix.
		String boundURI = fPlannedNamespaces.get(prefix);
		if (boundURI == null) {
			try {
				boundURI = registry.getURI(prefix);
			} catch (NamespaceException notBound) {
				// The prefix is free.
			}
		}
		if (boundURI != null) {
			if (uri.equals(boundURI)) {
				report(item("namespaces", prefix, ProvisioningItem.EXISTED));
				return;
			}
			throw new IOException("Namespace prefix '" + prefix
					+ "' is already registered to a different URI: " + boundURI);
		}

		// The prefix is free, but the URI may already be bound to another prefix.
		String boundPrefix = null;
		for (Map.Entry<String, String> planned : fPlannedNamespaces.entrySet()) {
			if (planned.getValue().equals(uri)) {
				boundPrefix = planned.getKey();
			}
		}
		if (boundPrefix == null) {
			try {
				boundPrefix = registry.getPrefix(uri);
			} catch (NamespaceException notBound) {
				// The URI is free.
			}
		}
		if (boundPrefix != null) {
			throw new IOException("Namespace URI '" + uri
					+ "' is already registered under prefix '" + boundPrefix + "'.");
		}

		if (fDryRun) {
			fPlannedNamespaces.put(prefix, uri);
		} else {
			registry.registerNamespace(prefix, uri);
			CmsService.getLogger(getClass()).info("Provisioned namespace: " + prefix + " -> " + uri);
		}
		report(item("namespaces", prefix, ProvisioningItem.CREATED));
	}

	// =========================================================================
	// Identity provisioning (system workspace)
	// =========================================================================

	/**
	 * Creates a role unless it exists. A role id is hierarchical (see
	 * {@link PrincipalIds}): {@code site/editor} is the role {@code editor}
	 * below the role {@code site}, which must exist already (declare it
	 * first). The id must not be held by a user or a group.
	 */
	private void provisionRole(Map<String, Object> definition) throws Exception {
		String id = requireHierarchicalId(definition, "role");
		javax.jcr.Session session = identitySession();
		if (fPlannedRoles.contains(id) || IdentityProfiles.findRoleProfile(session, id) != null) {
			report(item("roles", id, ProvisioningItem.EXISTED));
			return;
		}

		requireFreeId(id, "role");
		requireParent(session, id, "role");
		if (fDryRun) {
			fPlannedRoles.add(id);
			report(item("roles", id, ProvisioningItem.CREATED));
			return;
		}

		Node roleFolder = getOrCreateJcrFolder(session, ROLES_ROOT + "/" + id);
		Node profile = JCRs.createFile(roleFolder, "profile");
		profile.addMixin("mix:referenceable");
		JCRs.setProperty(profile, "jcr:mimeType", ROLE_CONTENT_TYPE);
		Node contentNode = JCRs.getContentNode(profile);
		// The hierarchical id is the role identifier exposed to the security layer.
		contentNode.setProperty("identifier", id);
		contentNode.setProperty("isRole", true);
		setStringIfPresent(profile, "displayName", definition);
		setStringIfPresent(profile, "description", definition);
		session.save();
		recordCreated(session, PrincipalIdHistory.Kind.ROLE, id);
		CmsService.getLogger(getClass()).info("Provisioned role: " + id);
		report(item("roles", id, ProvisioningItem.CREATED));
	}

	/**
	 * Creates a group unless it exists. A group id is hierarchical:
	 * {@code sales/teamA} is the group {@code teamA} below the group
	 * {@code sales}, which must exist already (declare it first), and another
	 * group than {@code developers/teamA}. The id must not be held by a user or
	 * a role.
	 */
	private void provisionGroup(Map<String, Object> definition) throws Exception {
		String id = requireHierarchicalId(definition, "group");
		javax.jcr.Session session = identitySession();
		if (fPlannedGroups.contains(id) || IdentityProfiles.findGroupProfile(session, id) != null) {
			report(item("groups", id, ProvisioningItem.EXISTED));
			return;
		}

		requireFreeId(id, "group");
		requireParent(session, id, "group");
		if (fDryRun) {
			fPlannedGroups.add(id);
			report(item("groups", id, ProvisioningItem.CREATED));
			return;
		}

		Node groupFolder = getOrCreateJcrFolder(session, GROUPS_ROOT + "/" + id);
		Node profile = JCRs.createFile(groupFolder, "profile");
		profile.addMixin("mix:referenceable");
		JCRs.setProperty(profile, "jcr:mimeType", GROUP_CONTENT_TYPE);
		Node contentNode = JCRs.getContentNode(profile);
		// The hierarchical id is the group identifier exposed to the security layer.
		contentNode.setProperty("identifier", id);
		contentNode.setProperty("isGroup", true);
		setStringIfPresent(profile, "displayName", definition);
		setStringIfPresent(profile, "description", definition);
		session.save();
		recordCreated(session, PrincipalIdHistory.Kind.GROUP, id);
		CmsService.getLogger(getClass()).info("Provisioned group: " + id);
		report(item("groups", id, ProvisioningItem.CREATED));
	}

	/**
	 * Records a provisioned id in the id history the Identity Manager reads
	 * before it creates a user, group or role; the history never stops
	 * provisioning.
	 */
	private void recordCreated(javax.jcr.Session session, PrincipalIdHistory.Kind kind, String id) {
		try {
			PrincipalIdHistory.recordCreated(session, kind, id);
		} catch (Exception ex) {
			CmsService.getLogger(getClass()).warn("Failed to record the " + kind.folder + " id " + id + " in the history", ex);
		}
	}

	private void provisionUser(Map<String, Object> definition) throws Exception {
		String id = requireId(definition, "user");
		String userFolderPath = USERS_ROOT + "/" + id;
		javax.jcr.Session session = identitySession();
		if (fPlannedUsers.contains(id) || session.nodeExists(userFolderPath)) {
			// Existing users are left untouched; passwords are never reset here.
			ProvisioningItem existed = item("users", id, ProvisioningItem.EXISTED);
			if (definition.get("memberOf") != null || definition.get("roles") != null) {
				existed.note("existingUserUnchanged", "The groups and roles of an existing user are not changed.");
			}
			report(existed);
			return;
		}

		// Service accounts are non-interactive identities used by integrations
		// (e.g. EIP routes / BPMN service tasks via runAs). They never sign in,
		// so a password is neither required nor stored for them; for every other
		// user a password is mandatory.
		boolean service = bool(definition.get("service"), false);
		String password = string(definition.get("password"));
		if (!service && Strings.isEmpty(password)) {
			throw new IOException("A password is required to provision user: " + id);
		}

		// User ids are never hierarchical, and never the id of a group or role.
		if (!PrincipalIds.isValidName(id)) {
			throw new IOException("Cannot provision user '" + id + "': a user id must not contain a slash.");
		}
		requireFreeId(id, "user");
		if (fDryRun) {
			List<String> unknownRoles = unknownReferences(session, ROLES_ROOT, list(definition.get("roles")));
			List<String> unknownGroups = unknownReferences(session, GROUPS_ROOT, list(definition.get("memberOf")));
			fPlannedUsers.add(id);
			reportUser(id, unknownRoles, unknownGroups);
			return;
		}

		Node userFolder = getOrCreateJcrFolder(session, userFolderPath);
		Node profile = JCRs.createFile(userFolder, "profile");
		JCRs.setProperty(profile, "jcr:mimeType", USER_CONTENT_TYPE);

		Node contentNode = JCRs.getContentNode(profile);
		contentNode.setProperty("identifier", id);
		contentNode.setProperty("isGroup", false);
		contentNode.setProperty("isService", service);
		setStringIfPresent(profile, "sn", definition);
		setStringIfPresent(profile, "givenName", definition);
		setStringIfPresent(profile, "displayName", definition);
		setStringIfPresent(profile, "mail", definition);
		contentNode.setProperty("enabled", bool(definition.get("enabled"), true));

		List<String> unknownRoles = setReferences(contentNode, "roles", ROLES_ROOT, list(definition.get("roles")));
		List<String> unknownGroups = setReferences(contentNode, "memberOf", GROUPS_ROOT, list(definition.get("memberOf")));

		JCRs.getOrCreateFolder(userFolder, "preferences");
		JCRs.getOrCreateFolder(userFolder, "Desktop");
		session.save();

		// Grant the user full control over their own home, mirroring the
		// Identity Manager so the account behaves consistently afterwards.
		JCRs.setAccessControlEntry(userFolder, userPrincipal(id), true, Privilege.JCR_ALL);
		// The root lets everyone read: close the home, and leave the profile open.
		UserHomeAccess.protect(userFolder, id);
		UserHomeAccess.publish(profile);
		session.save();
		if (Strings.isNotEmpty(password)) {
			UserCredentials.setPassword(session, id, password);
		}
		recordCreated(session, PrincipalIdHistory.Kind.USER, id);
		CmsService.getLogger(getClass()).info("Provisioned user: " + id);
		reportUser(id, unknownRoles, unknownGroups);
	}

	private void reportUser(String id, List<String> unknownRoles, List<String> unknownGroups) {
		report(item("users", id, ProvisioningItem.CREATED));
		for (String role : unknownRoles) {
			report(item("users", id, ProvisioningItem.SKIPPED).detail("role", role)
					.note("unknownRole", "The role does not exist, so the user was not given it: " + role));
		}
		for (String group : unknownGroups) {
			report(item("users", id, ProvisioningItem.SKIPPED).detail("group", group)
					.note("unknownGroup", "The group does not exist, so the user was not made a member of it: " + group));
		}
	}

	/**
	 * A new user, group or role must not take an id that a user, a group or a
	 * role already holds: an access control entry names its principal without
	 * its kind.
	 */
	private void requireFreeId(String id, String kind) throws Exception {
		String holder = (EveryonePrincipal.NAME.equals(id) || GuestPrincipal.NAME.equals(id)) ? "user"
				: fPlannedUsers.contains(id) ? "user"
				: fPlannedGroups.contains(id) ? "group"
				: fPlannedRoles.contains(id) ? "role"
				: IdentityProfiles.findConflict(identitySession(), id);
		if (holder != null) {
			throw new IOException("Cannot provision " + kind + " '" + id + "': the id is already taken by a " + holder + ".");
		}
	}

	/** The parent of a nested group or role must exist: declare it first. */
	private void requireParent(javax.jcr.Session session, String id, String kind) throws Exception {
		String parent = PrincipalIds.getParent(id);
		if (parent == null) {
			return;
		}
		if (("group".equals(kind) ? fPlannedGroups : fPlannedRoles).contains(parent)) {
			return;
		}
		Node parentProfile = "group".equals(kind) ? IdentityProfiles.findGroupProfile(session, parent)
				: IdentityProfiles.findRoleProfile(session, parent);
		if (parentProfile == null) {
			throw new IOException("Cannot provision " + kind + " '" + id + "': the parent " + kind + " '" + parent
					+ "' does not exist; declare it before its children.");
		}
	}

	/**
	 * Resolves each id to its authorizable profile under {@code root} and stores
	 * the set as weak references, exactly as the Identity Manager does. Unknown
	 * ids are skipped so a descriptor never fails on a forward reference.
	 */
	/**
	 * The ids among the groups or roles that neither exist nor would be
	 * created by a dry run before: those {@link #setReferences} skips.
	 */
	private List<String> unknownReferences(javax.jcr.Session session, String root, List<String> ids) throws Exception {
		List<String> unknown = new ArrayList<>();
		Set<String> planned = GROUPS_ROOT.equals(root) ? fPlannedGroups : fPlannedRoles;
		for (String id : ids) {
			String normalized = PrincipalIds.normalize(id);
			if (normalized != null && planned.contains(normalized)) {
				continue;
			}
			Node profile = GROUPS_ROOT.equals(root) ? IdentityProfiles.findGroupProfile(session, id)
					: IdentityProfiles.findRoleProfile(session, id);
			if (profile == null) {
				unknown.add(id);
			}
		}
		return unknown;
	}

	/** Sets the references to the groups or roles, and returns the ids that do not exist (skipped). */
	private List<String> setReferences(Node contentNode, String propertyName, String root, List<String> ids) throws Exception {
		List<String> unknown = new ArrayList<>();
		if (ids.isEmpty()) {
			return unknown;
		}

		javax.jcr.Session session = contentNode.getSession();
		List<Value> values = new ArrayList<>();
		for (String id : ids) {
			// Groups and roles by hierarchical id: "/sales/teamA" and "sales/teamA" are one group.
			Node profile = GROUPS_ROOT.equals(root) ? IdentityProfiles.findGroupProfile(session, id)
					: IdentityProfiles.findRoleProfile(session, id);
			if (profile == null) {
				CmsService.getLogger(getClass()).warn("Skipping unknown reference '" + id + "' under " + root);
				unknown.add(id);
				continue;
			}
			if (!profile.isNodeType("mix:referenceable")) {
				profile.addMixin("mix:referenceable");
			}
			values.add(session.getValueFactory().createValue(profile, true));
		}
		if (!values.isEmpty()) {
			contentNode.setProperty(propertyName, values.toArray(new Value[0]));
		}
		return unknown;
	}

	// =========================================================================
	// Node and ACL provisioning (current workspace)
	// =========================================================================

	private void provisionNode(Map<String, Object> definition) throws Exception {
		String path = string(definition.get("path"));
		if (Strings.isEmpty(path)) {
			throw new IOException("A path is required for every node provisioning entry.");
		}

		// A dry run reads the node only when it would not have created it.
		boolean plannedPath = fPlannedPaths.contains(path);
		Resource resource = plannedPath ? null : resourceOf(path);
		boolean exists = plannedPath || (resource != null && resource.exists());
		boolean created = false;
		if (!exists) {
			String primaryType = string(definition.get("primaryType"));
			if (Strings.isEmpty(primaryType)) {
				if (!fDryRun) {
					CmsService.getLogger(getClass())
							.warn("Skipping ACL for missing node (no primaryType to create it): " + path);
				}
				report(item("nodes", path, ProvisioningItem.SKIPPED)
						.note("noPrimaryType", "The node does not exist and has no primaryType to create it, so its access control is not set."));
				return;
			}
			if (fDryRun) {
				planPath(path);
				resource = null;
			} else {
				resource = createNode(path, primaryType);
				fSession.commit();
				CmsService.getLogger(getClass()).info("Provisioned node: " + path);
			}
			created = true;
		}

		List<Map<String, Object>> entries = mapList(definition.get("acl"));
		int added = 0;
		int existing = 0;
		if (!entries.isEmpty() && fDryRun) {
			// The entries the node has now (none for one the dry run would
			// create), with those the entries before would add.
			AccessControlList acl = (resource != null && resource.exists()) ? resource.getAccessControlList() : null;
			List<AccessControlEntryDescriptor> planned = fPlannedEntries.computeIfAbsent(path, k -> new ArrayList<>());
			for (Map<String, Object> entry : entries) {
				AccessControlEntryDescriptor ace = parseEntry(entry, path);
				if ((acl != null && containsEntry(acl, ace)) || containsPlannedEntry(planned, ace)) {
					existing++;
					continue;
				}
				planned.add(ace);
				added++;
			}
		} else if (!entries.isEmpty()) {
			AccessControlList acl = resource.getAccessControlList();
			for (Map<String, Object> entry : entries) {
				AccessControlEntryDescriptor ace = parseEntry(entry, path);
				if (containsEntry(acl, ace)) {
					existing++;
					continue;
				}
				acl.addAccessControlEntry(ace.principal, ace.allow, ace.privileges);
				added++;
			}
			if (added > 0) {
				resource.setAccessControlList(acl);
				fSession.commit();
				CmsService.getLogger(getClass()).info("Provisioned ACL: " + path);
			}
		}
		String outcome = created ? ProvisioningItem.CREATED
				: (added > 0) ? ProvisioningItem.ACL_ADDED : ProvisioningItem.EXISTED;
		report(item("nodes", path, outcome).detail("aclAdded", added).detail("aclExisted", existing));
	}

	// =========================================================================
	// Folder extensions (.extensions.yml of the current workspace)
	// =========================================================================

	/**
	 * Turns extensions on for a folder by adding their items to its
	 * {@code .extensions.yml}:
	 *
	 * <pre>
	 * extensions:
	 *   - path: /content/drafts
	 *     content-browser:
	 *       - site/drafts
	 *       - use: site/public
	 *         options: { draftRoot: /content/drafts }
	 * </pre>
	 *
	 * The file is shared by every app and by the people who run the workspace,
	 * so an item is only ever added: the file is created when missing, an item
	 * that is already there (enabled or not, with whatever options) is left as
	 * it is, and every other line stays untouched. A file that cannot be added
	 * to is left alone with a warning.
	 */
	private void provisionExtensions(Map<String, Object> definition) throws Exception {
		String path = string(definition.get("path"));
		if (Strings.isEmpty(path) || !path.startsWith("/")) {
			throw new IOException("An absolute path is required for every extensions provisioning entry.");
		}

		for (Map.Entry<String, Object> kind : definition.entrySet()) {
			if ("path".equals(kind.getKey()) || !(kind.getValue() instanceof List)) {
				continue;
			}
			for (Object item : (List<?>) kind.getValue()) {
				String use = null;
				Map<String, Object> options = null;
				if (item instanceof String) {
					use = ((String) item).trim();
				} else if (item instanceof Map) {
					use = string(((Map<?, ?>) item).get("use"));
					Object optionsObj = ((Map<?, ?>) item).get("options");
					if (optionsObj instanceof Map) {
						options = new LinkedHashMap<>();
						for (Map.Entry<?, ?> option : ((Map<?, ?>) optionsObj).entrySet()) {
							options.put(String.valueOf(option.getKey()), option.getValue());
						}
					}
				}
				if (!FolderExtensions.isUse(use)) {
					CmsService.getLogger(getClass()).warn("Skipping an extension that is not <app>/<name>: " + item
							+ " (" + path + ")");
					report(item("extensions", path, ProvisioningItem.SKIPPED).detail("extension", String.valueOf(item))
							.note("extensionName", "An extension is named <app>/<name>."));
					continue;
				}
				addExtension(path, kind.getKey(), use, options);
			}
		}
	}

	private void addExtension(String folderPath, String kind, String use, Map<String, Object> options) throws Exception {
		Resource folder = null;
		Resource file = null;
		boolean exists;
		String text;
		String filePath = (folderPath.endsWith("/") ? folderPath : folderPath + "/") + FolderExtensions.FILE_NAME;
		if (fDryRun) {
			// The text the entries before would leave, else the file as it is.
			text = fPlannedFiles.get(filePath);
			if (text == null) {
				Resource current = fPlannedPaths.contains(folderPath) ? null : resourceOf(filePath);
				text = (current != null && current.exists()) ? current.getContent() : "";
			}
			exists = true;
		} else {
			folder = getOrCreateFolderPath(folderPath);
			file = folder.getResource(FolderExtensions.FILE_NAME);
			exists = file.exists();
			text = exists ? file.getContent() : "";
		}
		FolderExtensions.Addition addition = FolderExtensions.add(text, kind, use, options);
		if (addition.text == null) {
			if (!"present".equals(addition.skipped)) {
				if (!fDryRun) {
					CmsService.getLogger(getClass()).warn("Could not add the extension " + use + " to "
							+ filePath + " (" + addition.skipped + "); the file is left as it is.");
				}
				report(item("extensions", folderPath, ProvisioningItem.SKIPPED).detail("extension", use)
						.note("extensionNotAdded", "The extension could not be added to " + filePath + " (" + addition.skipped
								+ "); the file is left as it is."));
			} else {
				report(item("extensions", folderPath, ProvisioningItem.EXISTED).detail("extension", use));
			}
			return;
		}
		if (fDryRun) {
			planPath(folderPath);
			fPlannedFiles.put(filePath, addition.text);
			report(item("extensions", folderPath, ProvisioningItem.CREATED).detail("extension", use));
			return;
		}
		if (!exists) {
			file = folder.createFile(FolderExtensions.FILE_NAME);
		}
		file.write(addition.text);
		fSession.commit();
		CmsService.getLogger(getClass()).info("Provisioned extension: " + use + " (" + file.getPath() + ")");
		report(item("extensions", folderPath, ProvisioningItem.CREATED).detail("extension", use));
	}

	/**
	 * The resource at the path, for a dry run as well: a path with a prefix
	 * that only a dry run would register cannot be looked up yet, and counts
	 * as not there.
	 */
	private Resource resourceOf(String absPath) throws Exception {
		try {
			return fSession.getResource(absPath);
		} catch (Throwable ex) {
			if (fDryRun && usesPlannedNamespace(absPath)) {
				return null;
			}
			throw ex;
		}
	}

	private boolean usesPlannedNamespace(String absPath) {
		for (String segment : absPath.split("/")) {
			int colon = segment.indexOf(':');
			if (colon > 0 && fPlannedNamespaces.containsKey(segment.substring(0, colon))) {
				return true;
			}
		}
		return false;
	}

	/** In a dry run, the node at the path and the folders above it are there from now on. */
	private void planPath(String absPath) {
		String path = absPath;
		while (path.length() > 1) {
			fPlannedPaths.add(path);
			int slash = path.lastIndexOf('/');
			path = (slash > 0) ? path.substring(0, slash) : "/";
		}
	}

	private static boolean containsPlannedEntry(List<AccessControlEntryDescriptor> planned, AccessControlEntryDescriptor ace) {
		for (AccessControlEntryDescriptor e : planned) {
			if (e.allow == ace.allow && e.principal.getName().equals(ace.principal.getName())
					&& java.util.Arrays.asList(e.privileges).containsAll(java.util.Arrays.asList(ace.privileges))) {
				return true;
			}
		}
		return false;
	}

	private Resource createNode(String absPath, String primaryType) throws Exception {
		Resource parent = getOrCreateFolderPath(absPath.substring(0, absPath.lastIndexOf('/')));
		String name = absPath.substring(absPath.lastIndexOf('/') + 1);
		if ("nt:file".equals(primaryType) || "mi:file".equals(primaryType)) {
			return parent.createFile(name);
		}
		return parent.getOrCreateFolder(name);
	}

	private Resource getOrCreateFolderPath(String absPath) throws Exception {
		if (Strings.isEmpty(absPath) || absPath.equals("/")) {
			return fSession.getRootFolder();
		}
		Resource parent = getOrCreateFolderPath(absPath.substring(0, absPath.lastIndexOf('/')));
		return parent.getOrCreateFolder(absPath.substring(absPath.lastIndexOf('/') + 1));
	}

	private AccessControlEntryDescriptor parseEntry(Map<String, Object> entry, String path) throws IOException {
		String[] privileges = privileges(entry.get("privileges"));
		if (privileges.length == 0) {
			throw new IOException("At least one privilege must be specified for an ACL entry on: " + path);
		}

		String effect = string(entry.get("effect"));
		boolean allow;
		if ("allow".equalsIgnoreCase(effect)) {
			allow = true;
		} else if ("deny".equalsIgnoreCase(effect)) {
			allow = false;
		} else {
			throw new IOException("The effect must be specified as either allow or deny on: " + path);
		}

		return new AccessControlEntryDescriptor(resolvePrincipal(entry, path), allow, privileges);
	}

	/**
	 * Resolves the ACE principal from the {@code principal}, {@code group},
	 * {@code user} or {@code role} key. The principal provider is consulted first so that the
	 * canonical principal is stored; when it cannot be resolved (e.g. a built-in
	 * or not-yet-known principal) a typed placeholder is used so the entry is
	 * still recorded by name, matching the behaviour of the jcr.yml loader.
	 */
	private Principal resolvePrincipal(Map<String, Object> entry, String path) throws IOException {
		String name = string(entry.get("principal"));
		PrincipalKind kind = PrincipalKind.ANY;
		if (Strings.isEmpty(name)) {
			name = string(entry.get("group"));
			if (Strings.isNotEmpty(name)) {
				kind = PrincipalKind.GROUP;
			}
		}
		if (Strings.isEmpty(name)) {
			name = string(entry.get("user"));
			if (Strings.isNotEmpty(name)) {
				kind = PrincipalKind.USER;
			}
		}
		if (Strings.isEmpty(name)) {
			name = string(entry.get("role"));
			if (Strings.isNotEmpty(name)) {
				kind = PrincipalKind.ROLE;
			}
		}
		if (Strings.isEmpty(name)) {
			throw new IOException("An ACL principal must be specified as a user, a group or a role on: " + path);
		}
		// Groups and roles are named by hierarchical id; "/sales/teamA" is stored as "sales/teamA".
		if (kind == PrincipalKind.GROUP || kind == PrincipalKind.ROLE || name.indexOf(PrincipalIds.SEPARATOR) >= 0) {
			String id = PrincipalIds.normalize(name);
			if (id == null) {
				throw new IOException("Invalid ACL principal '" + name + "' on: " + path);
			}
			name = id;
		}

		PrincipalProvider provider = fSession.getPrincipalProvider();
		final String principalName = name;
		try {
			if (kind == PrincipalKind.GROUP) {
				return provider.getGroupPrincipal(principalName);
			}
			if (kind == PrincipalKind.USER) {
				return provider.getUserPrincipal(principalName);
			}
			if (kind == PrincipalKind.ROLE) {
				return provider.getRolePrincipal(principalName);
			}
			return provider.getPrincipal(principalName);
		} catch (PrincipalUnavailableException unavailable) {
			// Not "unknown": an entry recorded by name now would lose the kind
			// the identity store gives it.
			throw new IOException("The ACL principal '" + principalName + "' could not be looked up at the moment on: " + path, unavailable);
		} catch (PrincipalNotFoundException notFound) {
			if (kind == PrincipalKind.GROUP) {
				return (GroupPrincipal) () -> principalName;
			}
			if (kind == PrincipalKind.USER) {
				return (UserPrincipal) () -> principalName;
			}
			if (kind == PrincipalKind.ROLE) {
				return (RolePrincipal) () -> principalName;
			}
			return () -> principalName;
		}
	}

	private boolean containsEntry(AccessControlList acl, AccessControlEntryDescriptor ace) throws Exception {
		for (AccessControlEntry existing : acl) {
			if (!(existing instanceof org.mintjams.jcr.security.AccessControlEntry)) {
				continue;
			}
			if (((org.mintjams.jcr.security.AccessControlEntry) existing).isAllow() != ace.allow) {
				continue;
			}
			if (existing.getPrincipal() == null || !existing.getPrincipal().getName().equals(ace.principal.getName())) {
				continue;
			}
			if (privilegeNames(existing.getPrivileges()).containsAll(java.util.Arrays.asList(ace.privileges))) {
				return true;
			}
		}
		return false;
	}

	// =========================================================================
	// Identity session lifecycle
	// =========================================================================

	private javax.jcr.Session identitySession() throws Exception {
		if (fIdentitySession == null) {
			if (SYSTEM_WORKSPACE_NAME.equals(fWorkspaceName)) {
				// Already operating on the identity store; reuse the deploy session.
				fIdentitySession = fSession.adaptTo(javax.jcr.Session.class);
				fOwnsIdentitySession = false;
			} else {
				fIdentitySession = CmsService.getRepository().login(new CmsServiceCredentials(), SYSTEM_WORKSPACE_NAME);
				fOwnsIdentitySession = true;
			}
		}
		return fIdentitySession;
	}

	@Override
	public void close() throws IOException {
		if (fOwnsIdentitySession && fIdentitySession != null) {
			try {
				fIdentitySession.logout();
			} catch (Throwable ignore) {}
		}
		fIdentitySession = null;
	}

	// =========================================================================
	// Helpers
	// =========================================================================

	private static boolean isDescriptor(Path path) {
		String name = path.getFileName().toString().toLowerCase();
		return name.endsWith(".yml") || name.endsWith(".yaml");
	}

	private Map<String, Object> load(Path descriptor) throws IOException {
		try (InputStream in = new BufferedInputStream(Files.newInputStream(descriptor))) {
			return load(in, descriptor.toString());
		}
	}

	/**
	 * Reads one descriptor. Returns {@code null} for an empty document; a
	 * document that is not a mapping is rejected, naming {@code source}.
	 */
	@SuppressWarnings("unchecked")
	public static Map<String, Object> load(InputStream in, String source) throws IOException {
		Object document = new Load(LoadSettings.builder().build()).loadFromInputStream(in);
		if (document == null) {
			return null;
		}
		if (!(document instanceof Map)) {
			throw new IOException("A provisioning descriptor must be a mapping: " + source);
		}
		return (Map<String, Object>) document;
	}

	/** The section names a descriptor may declare. */
	public static final List<String> SECTIONS = List.of("namespaces", "roles", "groups", "users", "nodes", "extensions");

	@SuppressWarnings("unchecked")
	private List<Map<String, Object>> section(Map<String, Object> document, String name) throws IOException {
		Object value = document.get(name);
		if (value == null) {
			return Collections.emptyList();
		}
		if (!(value instanceof List)) {
			throw new IOException("The '" + name + "' section must be a list.");
		}
		return (List<Map<String, Object>>) value;
	}

	@SuppressWarnings("unchecked")
	private List<Map<String, Object>> mapList(Object value) {
		if (value instanceof List) {
			return (List<Map<String, Object>>) value;
		}
		return Collections.emptyList();
	}

	private String requireId(Map<String, Object> definition, String kind) throws IOException {
		String id = string(definition.get("id"));
		if (Strings.isEmpty(id)) {
			throw new IOException("An id is required for every " + kind + " provisioning entry.");
		}
		// Normalise to a relative path under the corresponding /home root.
		id = id.trim();
		while (id.startsWith("/")) {
			id = id.substring(1);
		}
		if (Strings.isEmpty(id)) {
			throw new IOException("An id is required for every " + kind + " provisioning entry.");
		}
		return id;
	}

	/** The id of a group or role entry, in canonical hierarchical form. */
	private String requireHierarchicalId(Map<String, Object> definition, String kind) throws IOException {
		String id = PrincipalIds.normalize(requireId(definition, kind));
		if (!PrincipalIds.isValidId(id)) {
			throw new IOException("Invalid " + kind + " id: " + definition.get("id"));
		}
		return id;
	}

	private void setStringIfPresent(Node fileNode, String name, Map<String, Object> definition) throws Exception {
		Object value = definition.get(name);
		if (value instanceof String) {
			JCRs.setProperty(fileNode, name, (String) value);
		}
	}

	private Node getOrCreateJcrFolder(javax.jcr.Session session, String absPath) throws Exception {
		return JCRs.getOrCreateFolder(org.mintjams.jcr.JcrPath.valueOf(absPath), session);
	}

	private UserPrincipal userPrincipal(String name) {
		// The account is brand new and lives in the system identity store, so a
		// named principal is used here, matching the Identity Manager.
		return () -> name;
	}

	private static List<String> privilegeNames(Privilege[] privileges) {
		List<String> names = new ArrayList<>();
		for (Privilege privilege : privileges) {
			names.add(privilege.getName());
		}
		return names;
	}

	private static String[] privileges(Object value) {
		if (value == null) {
			return new String[0];
		}
		Stream<String> tokens;
		if (value instanceof List) {
			tokens = ((List<?>) value).stream().filter(e -> e != null).map(Object::toString);
		} else {
			tokens = Stream.of(value.toString().split(","));
		}
		return tokens.map(String::trim).filter(Strings::isNotEmpty).toArray(String[]::new);
	}

	private static String string(Object value) {
		return (value == null) ? null : value.toString();
	}

	private static boolean bool(Object value, boolean defaultValue) {
		if (value instanceof Boolean) {
			return (Boolean) value;
		}
		if (value instanceof String) {
			return Boolean.parseBoolean((String) value);
		}
		return defaultValue;
	}

	@SuppressWarnings("unchecked")
	private static List<String> list(Object value) {
		if (value == null) {
			return Collections.emptyList();
		}
		if (value instanceof List) {
			List<String> result = new ArrayList<>();
			for (Object e : (List<Object>) value) {
				if (e != null) {
					result.add(e.toString());
				}
			}
			return result;
		}
		return new ArrayList<>(Collections.singletonList(value.toString()));
	}

	private enum PrincipalKind {
		ANY, USER, GROUP, ROLE
	}

	private static final class AccessControlEntryDescriptor {
		private final Principal principal;
		private final boolean allow;
		private final String[] privileges;

		private AccessControlEntryDescriptor(Principal principal, boolean allow, String[] privileges) {
			this.principal = principal;
			this.allow = allow;
			this.privileges = privileges;
		}
	}
}
