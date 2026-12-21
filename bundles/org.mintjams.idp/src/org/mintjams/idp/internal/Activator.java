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

package org.mintjams.idp.internal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;

import javax.jcr.Node;
import javax.jcr.Repository;
import javax.jcr.Session;
import javax.jcr.Value;
import javax.jcr.security.Privilege;

import jakarta.servlet.Servlet;

import org.mintjams.cms.CmsService;
import org.mintjams.cms.config.ConfigValues;
import org.mintjams.cms.mail.MailService;
import org.mintjams.cms.security.BCrypt;
import org.mintjams.cms.security.Encryptor;
import org.mintjams.cms.security.PasswordGenerator;
import org.mintjams.cms.security.SignInPolicy;
import org.mintjams.cms.security.UserCredentials;
import org.mintjams.cms.security.mfa.MultiFactorService;
import org.mintjams.cms.security.saml2.LocalIdentityProvider;
import org.mintjams.idp.internal.auth.JcrUserStore;
import org.mintjams.idp.internal.auth.SignInPolicyImpl;
import org.mintjams.idp.internal.auth.UserStore;
import org.mintjams.idp.internal.mfa.MultiFactorServiceImpl;
import org.mintjams.idp.internal.security.FileKeyStoreManager;
import org.mintjams.idp.internal.security.IdpServiceCredentials;
import org.mintjams.idp.internal.security.KeyStoreManager;
import org.mintjams.idp.internal.servlet.LoginApiServlet;
import org.mintjams.idp.internal.servlet.LogoutApiServlet;
import org.mintjams.idp.internal.servlet.SpApiServlet;
import org.mintjams.idp.internal.servlet.LoginServlet;
import org.mintjams.idp.internal.servlet.MetadataServlet;
import org.mintjams.idp.internal.servlet.SsoServlet;
import org.mintjams.idp.internal.servlet.WebAuthnApiServlet;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.tools.io.Closer;
import org.mintjams.tools.osgi.Registration;
import org.mintjams.tools.osgi.Tracker;
import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceReference;
import org.osgi.service.servlet.runtime.HttpServiceRuntime;
import org.osgi.service.servlet.whiteboard.HttpWhiteboardConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * OSGi Bundle Activator for the MintJams SAML 2.0 Identity Provider.
 * 
 * <p>This class manages the lifecycle of the IdP bundle, including initializing
 * the JCR repository structure, loading configuration, and registering HTTP servlets
 * for metadata, login, and SSO endpoints.</p>
 */
public class Activator implements BundleActivator {

	private static final Logger log = LoggerFactory.getLogger(Activator.class);

	private static Activator fActivator;
	private BundleContext fBundleContext;
	private IdpConfiguration fConfig;
	private final Closer fCloser = Closer.create();
	private Tracker<CmsService> fCmsServiceTracker;
	private Tracker<HttpServiceRuntime> fHttpServiceTracker;
	private KeyStoreManager fKeyStoreManager;
	private Encryptor fEncryptor;
	private UserStore fUserStore;
	private SignInPolicyImpl fSignInPolicy;
	private final ObjectMapper fObjectMapper = new ObjectMapper();

	private Tracker.Listener<Object> fTrackerListener = new Tracker.Listener<Object>() {
		@Override
		public void on(Tracker.Event<Object> event) {
			if (event instanceof Tracker.ServiceAddingEvent) {
				try {
					open();
				} catch (Throwable ignore) {}
				return;
			}

			if (event instanceof Tracker.ServiceRemovedEvent) {
				try {
					close();
				} catch (Throwable ignore) {}
				return;
			}
		}
	};

	@Override
	public void start(BundleContext context) throws Exception {
		log.info("Starting MintJams IdP bundle...");
		fBundleContext = context;
		fActivator = this;

		fCmsServiceTracker = fCloser.register(Tracker.newBuilder(CmsService.class)
				.setBundleContext(fBundleContext)
				.setListener(fTrackerListener)
				.build());
		fCmsServiceTracker.open();

		fHttpServiceTracker = fCloser.register(Tracker.newBuilder(HttpServiceRuntime.class)
				.setBundleContext(fBundleContext)
				.setListener(fTrackerListener)
				.build());
		fHttpServiceTracker.open();

		log.info("MintJams IdP bundle started. Waiting for CMS service...");
	}

	@Override
	public void stop(BundleContext context) throws Exception {
		log.info("Stopping MintJams IdP bundle...");

		close();
		fActivator = null;
		fBundleContext = null;

		log.info("MintJams IdP bundle stopped.");
	}

	private synchronized void open() throws IOException {
		if (fCmsServiceTracker.getTrackingCount() == 0 || fHttpServiceTracker.getTrackingCount() == 0) {
			return;
		}

		Session jcrSession = null;
		try {
			jcrSession = getRepository().login(new IdpServiceCredentials(), "system");

			// Initialize Encryptor
			fEncryptor = fCmsServiceTracker.getService().getEncryptor();

			// Load IdP configuration
			fConfig = new IdpConfiguration();

			// Ensure JCR node structure is initialized
			initializeJcrStructure(jcrSession);

			// Initialize KeyStore
			fKeyStoreManager = new FileKeyStoreManager();

			// Initialize UserStore
			fUserStore = new JcrUserStore();
		} catch (Throwable ex) {
			try {
				jcrSession.refresh(false);
			} catch (Throwable ignore) {}
			log.error("Failed to initialize IdP from JCR", ex);
			return;
		} finally {
			try {
				jcrSession.logout();
			} catch (Throwable ignore) {}
		}

		try {
			registerServlet(fConfig.getMetadataPath(), new MetadataServlet());
			registerServlet(fConfig.getLoginPath(), new LoginServlet());
			registerServlet(fConfig.getLoginApiPath(), new LoginApiServlet());
			registerServlet(fConfig.getLogoutApiPath(), new LogoutApiServlet());
			registerServlet(fConfig.getSpApiPath(), new SpApiServlet());
			registerServlet(fConfig.getSsoPath(), new SsoServlet());
			registerServlet(fConfig.getWebAuthnApiPath(), new WebAuthnApiServlet());

			// Publish ourselves so the co-located SP (org.mintjams.rt.cms) can
			// resolve idp.* metadata at runtime without any entry in saml2.yml.
			fCloser.register(Registration.newBuilder(LocalIdentityProvider.class)
					.setService(new LocalIdpServiceImpl())
					.setBundleContext(fBundleContext)
					.build());

			// Second-factor enrollment for the platform GraphQL layer (preferences).
			fCloser.register(Registration.newBuilder(MultiFactorService.class)
					.setService(new MultiFactorServiceImpl())
					.setBundleContext(fBundleContext)
					.build());

			// Which sign-in methods are offered (idp.yml signIn, the mail
			// transport, the passkey relying party), for the login page and
			// the platform GraphQL layer alike.
			fSignInPolicy = new SignInPolicyImpl();
			fCloser.register(Registration.newBuilder(SignInPolicy.class)
					.setService(fSignInPolicy)
					.setBundleContext(fBundleContext)
					.build());
			fSignInPolicy.logStartup(fUserStore);

			log.info("IdP servlets registered at: {}", fConfig.getBaseURL());
			log.info("  Entity ID : {}", fConfig.getEntityId());
			log.info("  SSO URL   : {}", fConfig.getSsoUrl());
			log.info("  Metadata  : {}", fConfig.getMetadataUrl());
			log.info("  Login     : {}", fConfig.getLoginUrl());
			log.info("  Login API : {}", fConfig.getBaseURL() + fConfig.getLoginApiPath());
			log.info("  Logout API: {}", fConfig.getBaseURL() + fConfig.getLogoutApiPath());
			if (fConfig.getCustomLoginPageURL() != null) {
				log.info("  Custom Login: {}", fConfig.getCustomLoginPageURL());
			}
		} catch (Throwable ex) {
			log.error("Failed to register IdP servlets", ex);
		}
	}

	private void initializeJcrStructure(Session jcrSession) throws Exception {
		try {
			Node homeFolder = JCRs.getOrCreateFolder(jcrSession.getRootNode(), "home");
			Node usersFolder = JCRs.getOrCreateFolder(homeFolder, "users");
			Node groupsFolder = JCRs.getOrCreateFolder(homeFolder, "groups");
			Node rolesFolder = JCRs.getOrCreateFolder(homeFolder, "roles");
			if (jcrSession.hasPendingChanges()) {
				jcrSession.save();
			}
			UserCredentials.ensureRoot(jcrSession);

			initializeAdminRole(rolesFolder);
			initializeSupervisorRole(rolesFolder);
			ensureRoleProfiles(rolesFolder);
			initializeAdminUser(usersFolder, rolesFolder);
			initializeAnonymousUser(usersFolder);
			initializeEveryoneGroup(groupsFolder);
		} catch (Throwable ex) {
			log.error("Failed to initialize JCR node structure", ex);
			throw ex;
		}
	}

	private void initializeAdminRole(Node rolesFolder) throws Exception {
		Session jcrSession = rolesFolder.getSession();

		if (rolesFolder.hasNode("administrator/profile")) {
			// Ensure mix:referenceable is present (migration for existing installations)
			Node roleProfile = rolesFolder.getNode("administrator/profile");
			if (!roleProfile.isNodeType("mix:referenceable")) {
				roleProfile.addMixin("mix:referenceable");
			}
			if (jcrSession.hasPendingChanges()) {
				jcrSession.save();
			}
			return;
		}

		Node roleFolder = JCRs.getOrCreateFolder(rolesFolder, "administrator");
		Node profileFile = JCRs.createFile(roleFolder, "profile");
		profileFile.addMixin("mix:referenceable");
		JCRs.setProperty(profileFile, "jcr:mimeType", "application/vnd.webtop.role");
		JCRs.setProperty(profileFile, "identifier", "administrator");
		JCRs.setProperty(profileFile, "displayName", "Administrator");
		JCRs.setProperty(profileFile, "description", "Full administrative access");
		if (jcrSession.hasPendingChanges()) {
			jcrSession.save();
		}
		log.info("Created default 'administrator' role at {}", profileFile.getPath());
	}

	/**
	 * Every role profile carries the identifier the access control layer knows
	 * the role by (its hierarchical id: the path below {@code /home/roles},
	 * such as {@code site/editor}) and the {@code isRole} flag. Roles created
	 * before these were written are brought up to date here; an identifier
	 * written before ids were hierarchical is brought up to the id by the CMS
	 * when a workspace starts.
	 */
	private void ensureRoleProfiles(Node rolesFolder) throws Exception {
		int updated = completeRoleProfiles(rolesFolder);
		warnRoleNameCollisions(rolesFolder);
		Session jcrSession = rolesFolder.getSession();
		if (jcrSession.hasPendingChanges()) {
			jcrSession.save();
		}
		if (updated > 0) {
			log.info("Completed {} role profile(s) under {}", updated, rolesFolder.getPath());
		}
	}

	/**
	 * Access control entries name a principal without saying its kind, so a
	 * role whose identifier a user or a group already uses can never be
	 * granted on its own. Such a role is reported; renaming is left to the
	 * administrator.
	 */
	private void warnRoleNameCollisions(Node rolesFolder) throws Exception {
		Session jcrSession = rolesFolder.getSession();
		java.util.Set<String> taken = new java.util.HashSet<>();
		if (jcrSession.nodeExists("/home/users")) {
			for (javax.jcr.NodeIterator i = jcrSession.getNode("/home/users").getNodes(); i.hasNext();) {
				Node user = i.nextNode();
				if (user.hasNode("profile")) {
					taken.add(user.getName());
				}
			}
		}
		if (jcrSession.nodeExists("/home/groups")) {
			collectProfileIds(jcrSession.getNode("/home/groups"), null, taken);
		}
		java.util.Set<String> roles = new java.util.HashSet<>();
		collectProfileIds(rolesFolder, null, roles);
		for (String role : roles) {
			if (taken.contains(role)) {
				log.warn("The role '{}' has the id of a user or a group; it cannot be granted in access control until one of them is renamed.", role);
			}
		}
	}

	/** Collects the hierarchical ids (paths below the folder) of the profiles in the folder's subtree. */
	private void collectProfileIds(Node folder, String parentId, java.util.Set<String> ids) throws Exception {
		for (javax.jcr.NodeIterator i = folder.getNodes(); i.hasNext();) {
			Node child = i.nextNode();
			if (!child.isNodeType("nt:folder")) {
				continue;
			}
			String id = (parentId == null) ? child.getName() : parentId + "/" + child.getName();
			if (child.hasNode("profile")) {
				ids.add(id);
			}
			collectProfileIds(child, id, ids);
		}
	}

	private int completeRoleProfiles(Node folder) throws Exception {
		return completeRoleProfiles(folder, null);
	}

	private int completeRoleProfiles(Node folder, String parentId) throws Exception {
		int updated = 0;
		for (javax.jcr.NodeIterator i = folder.getNodes(); i.hasNext();) {
			Node child = i.nextNode();
			if (!child.isNodeType("nt:folder")) {
				continue;
			}
			String id = (parentId == null) ? child.getName() : parentId + "/" + child.getName();
			if (child.hasNode("profile")) {
				Node profile = child.getNode("profile");
				Node content = JCRs.getContentNode(profile);
				boolean changed = false;
				if (!content.hasProperty("identifier")) {
					JCRs.setProperty(profile, "identifier", id);
					changed = true;
				}
				if (!content.hasProperty("isRole")) {
					JCRs.setProperty(profile, "isRole", true);
					changed = true;
				}
				if (changed) {
					updated++;
				}
			}
			updated += completeRoleProfiles(child, id);
		}
		return updated;
	}

	private void initializeSupervisorRole(Node rolesFolder) throws Exception {
		Session jcrSession = rolesFolder.getSession();

		if (rolesFolder.hasNode("supervisor/profile")) {
			// Ensure mix:referenceable is present (migration for existing installations)
			Node roleProfile = rolesFolder.getNode("supervisor/profile");
			if (!roleProfile.isNodeType("mix:referenceable")) {
				roleProfile.addMixin("mix:referenceable");
			}
			if (jcrSession.hasPendingChanges()) {
				jcrSession.save();
			}
			return;
		}

		Node roleFolder = JCRs.getOrCreateFolder(rolesFolder, "supervisor");
		Node profileFile = JCRs.createFile(roleFolder, "profile");
		profileFile.addMixin("mix:referenceable");
		JCRs.setProperty(profileFile, "jcr:mimeType", "application/vnd.webtop.role");
		JCRs.setProperty(profileFile, "identifier", "supervisor");
		JCRs.setProperty(profileFile, "displayName", "Supervisor");
		JCRs.setProperty(profileFile, "description", "Users responsible for supervising business processes and handling escalations.");
		if (jcrSession.hasPendingChanges()) {
			jcrSession.save();
		}
		log.info("Created default 'supervisor' role at {}", profileFile.getPath());
	}

	private void initializeAdminUser(Node usersFolder, Node rolesFolder) throws Exception {
		Session jcrSession = usersFolder.getSession();

		if (usersFolder.hasNode("admin/profile")) {
			// Migrate roles from String[] to WEAKREFERENCE[] if needed
			migrateUserRolesToWeakReference(usersFolder, rolesFolder);
			return;
		}

		Node adminFolder = JCRs.getOrCreateFolder(usersFolder, "admin");

		String configuredPassword = resolveConfiguredAdminPassword();
		boolean passwordFromConfig = (configuredPassword != null);
		String password = passwordFromConfig ? configuredPassword : PasswordGenerator.generate(16);
		String passwordHash = "{bcrypt}" + BCrypt.hash(password);

		Node profileFile = JCRs.createFile(adminFolder, "profile");
		JCRs.setProperty(profileFile, "jcr:mimeType", "application/vnd.webtop.user");
		JCRs.setProperty(profileFile, "identifier", "admin");
		JCRs.setProperty(profileFile, "isGroup", false);
		JCRs.setProperty(profileFile, "isService", false);
		JCRs.setProperty(profileFile, "displayName", "Administrator");
		JCRs.setProperty(profileFile, "mail", "admin@example.com");
		JCRs.setProperty(profileFile, "enabled", true);

		// Assign administrator role as WEAKREFERENCE
		Node adminRoleProfile = rolesFolder.getNode("administrator/profile");
		Node adminContentNode = JCRs.getContentNode(profileFile);
		Value weakRef = usersFolder.getSession().getValueFactory().createValue(adminRoleProfile, true);
		adminContentNode.setProperty("roles", new Value[] { weakRef });

		JCRs.getOrCreateFolder(adminFolder, "preferences");
		JCRs.getOrCreateFolder(adminFolder, "Desktop");

		// The hash goes to the credential store, which only system, service and
		// administrator sessions can read.
		UserCredentials.setPasswordHash(jcrSession, "admin", passwordHash);

		// Surface the password without ever putting it in the log stream.
		// If it was provided by the operator (env var or -D), just acknowledge.
		// If we generated one, write it to a 0600 file inside the repository
		// rootdir so the operator can `docker exec ... cat` it.
		if (passwordFromConfig) {
			log.info("Created default admin user profile at {} using the initial password supplied via CMS_INITIAL_ADMIN_PASSWORD.",
					profileFile.getPath());
		} else {
			Path passwordFile = writeInitialAdminPasswordFile(password);
			log.info("""
					Created default admin user profile at %s

					**********************************************************************
					* [MintJams CMS] Initial Setup Required                              *
					*                                                                    *
					* The generated initial password for 'admin' has been written to:    *
					*   %s
					*                                                                    *
					* Retrieve it (e.g. `docker exec <container> cat <file>`), log in,   *
					* change the password, then delete the file.                         *
					*                                                                    *
					* To skip file generation, set CMS_INITIAL_ADMIN_PASSWORD before     *
					* the first boot.                                                    *
					**********************************************************************
					""".formatted(profileFile.getPath(), passwordFile));
		}
		password = null; // Clear password variable for security

		jcrSession.save();

		// Grant full access to the admin user on their own profile
		JCRs.setAccessControlEntry(adminFolder, new Principal() {
			@Override
			public String getName() {
				return "admin";
			}
		}, true, Privilege.JCR_ALL);
		jcrSession.save();
	}

	private String resolveConfiguredAdminPassword() {
		// Env var first — easiest to wire from docker-compose, ECS task defs,
		// k8s manifests, and CI secret stores. CMS_INITIAL_ADMIN_PASSWORD_FILE
		// names a file holding it (a Docker secret) and wins over the variable.
		String fromEnv = ConfigValues.findEnvironmentVariable("CMS_INITIAL_ADMIN_PASSWORD");
		if (fromEnv != null) {
			return fromEnv;
		}
		// -D fallback for operators who prefer JAVA_TOOL_OPTIONS.
		String fromSys = fBundleContext.getProperty("cms.initial.admin.password");
		if (fromSys != null && !fromSys.isEmpty()) {
			return fromSys;
		}
		return null;
	}

	private Path writeInitialAdminPasswordFile(String password) throws IOException {
		String repoRootDir = fBundleContext.getProperty("org.mintjams.jcr.repository.rootdir");
		if (repoRootDir == null || repoRootDir.isEmpty()) {
			repoRootDir = "repository";
		}
		Path file = Paths.get(repoRootDir, "INITIAL_PASSWORD.txt").toAbsolutePath();
		Files.createDirectories(file.getParent());
		Files.writeString(file, password + System.lineSeparator(),
				StandardCharsets.UTF_8,
				StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
		try {
			Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
		} catch (UnsupportedOperationException ignored) {
			// Non-POSIX filesystem (e.g. Windows bind mount); fall back to host ACLs.
		}
		return file;
	}

	private void initializeAnonymousUser(Node usersFolder) throws Exception {
		Session jcrSession = usersFolder.getSession();

		if (usersFolder.hasNode("anonymous/profile")) {
			return;
		}

		Node anonymousFolder = JCRs.getOrCreateFolder(usersFolder, "anonymous");

		Node profileFile = JCRs.createFile(anonymousFolder, "profile");
		JCRs.setProperty(profileFile, "jcr:mimeType", "application/vnd.webtop.user");
		JCRs.setProperty(profileFile, "identifier", "anonymous");
		JCRs.setProperty(profileFile, "isGroup", false);
		JCRs.setProperty(profileFile, "isService", false);
		JCRs.setProperty(profileFile, "displayName", "Anonymous");
		JCRs.setProperty(profileFile, "mail", "anonymous@example.com");
		JCRs.setProperty(profileFile, "enabled", true);

		JCRs.getOrCreateFolder(anonymousFolder, "preferences");
		// Note: Anonymous user typically should not have a Desktop folder or any access permissions

		jcrSession.save();
	}

	private void initializeEveryoneGroup(Node groupsFolder) throws Exception {
		Session jcrSession = groupsFolder.getSession();

		if (groupsFolder.hasNode("everyone/profile")) {
			return;
		}

		Node everyoneFolder = JCRs.getOrCreateFolder(groupsFolder, "everyone");

		Node profileFile = JCRs.createFile(everyoneFolder, "profile");
		JCRs.setProperty(profileFile, "jcr:mimeType", "application/vnd.webtop.group");
		JCRs.setProperty(profileFile, "identifier", "everyone");
		JCRs.setProperty(profileFile, "isGroup", true);
		JCRs.setProperty(profileFile, "displayName", "Everyone");

		jcrSession.save();
	}

	private void migrateUserRolesToWeakReference(Node usersFolder, Node rolesFolder) throws Exception {
		Session jcrSession = usersFolder.getSession();
		javax.jcr.NodeIterator userIt = usersFolder.getNodes();
		while (userIt.hasNext()) {
			Node userFolder = userIt.nextNode();
			if (!userFolder.hasNode("profile")) continue;
			Node contentNode = JCRs.getContentNode(userFolder.getNode("profile"));
			if (!contentNode.hasProperty("roles")) continue;
			if (contentNode.getProperty("roles").getType() == javax.jcr.PropertyType.WEAKREFERENCE) continue;

			// Migrate String[] to WEAKREFERENCE[]
			List<Value> weakRefs = new ArrayList<>();
			for (Value v : contentNode.getProperty("roles").getValues()) {
				String roleId = v.getString();
				String rolePath = rolesFolder.getPath() + "/" + roleId + "/profile";
				if (!jcrSession.nodeExists(rolePath)) continue;
				Node roleProfile = jcrSession.getNode(rolePath);
				if (!roleProfile.isNodeType("mix:referenceable")) {
					roleProfile.addMixin("mix:referenceable");
				}
				weakRefs.add(jcrSession.getValueFactory().createValue(roleProfile, true));
			}
			if (!weakRefs.isEmpty()) {
				contentNode.setProperty("roles", weakRefs.toArray(new Value[0]));
				log.info("Migrated roles to WeakReference for user: {}", userFolder.getName());
			}
		}
		if (jcrSession.hasPendingChanges()) {
			jcrSession.save();
		}
	}

	private synchronized void close() throws IOException {
		fCloser.close();
	}

	/**
	 * Registers a servlet with the HTTP whiteboard at {@code path} and below,
	 * in the context the CMS servlets share.
	 */
	private void registerServlet(String path, Servlet servlet) {
		fCloser.register(Registration.newBuilder(Servlet.class)
				.setService(servlet)
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_PATTERN, new String[] { path, path + "/*" })
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_CONTEXT_SELECT,
						"(" + HttpWhiteboardConstants.HTTP_WHITEBOARD_CONTEXT_NAME + "=org.osgi.service.http)")
				.setBundleContext(fBundleContext)
				.build());
	}

	/**
	 * In-process {@link LocalIdentityProvider} implementation backed by the
	 * IdP's keystore and configuration.
	 */
	private class LocalIdpServiceImpl implements LocalIdentityProvider {
		@Override
		public String getEntityId() {
			return fConfig.getEntityId();
		}

		@Override
		public String getBaseUrl() {
			return fConfig.getBaseURL();
		}

		@Override
		public String getLoginUrl() {
			return fConfig.getSsoUrl();
		}

		@Override
		public String getLogoutUrl() {
			return fConfig.getSloUrl();
		}

		@Override
		public String getLogoutResponseUrl() {
			return fConfig.getSloUrl();
		}

		@Override
		public java.security.cert.X509Certificate getSigningCertificate() {
			return fKeyStoreManager.getCertificate();
		}
	}

	public static Activator getDefault() {
		return fActivator;
	}

	public BundleContext getBundleContext() {
		return fBundleContext;
	}

	public CmsService getCmsService() {
		return fCmsServiceTracker.getService();
	}

	public IdpConfiguration getConfiguration() {
		return fConfig;
	}

	public Repository getRepository() {
		return getCmsService().getRepository();
	}

	public KeyStoreManager getKeyStoreManager() {
		return fKeyStoreManager;
	}

	public Encryptor getEncryptor() {
		return fEncryptor;
	}

	public UserStore getUserStore() {
		return fUserStore;
	}

	/** The sign-in methods offered right now (never null once the IdP is open). */
	public SignInPolicyImpl getSignInPolicy() {
		return fSignInPolicy;
	}

	/**
	 * The platform's outgoing mail, or null when the platform publishes none.
	 * Looked up on every call: the service is optional and may come and go.
	 */
	public MailService getMailService() {
		BundleContext context = fBundleContext;
		if (context == null) {
			return null;
		}
		ServiceReference<MailService> ref = context.getServiceReference(MailService.class);
		return (ref == null) ? null : context.getService(ref);
	}

	/** Whether a sign-in code could be sent now. */
	public boolean isMailTransportAvailable() {
		MailService mail = getMailService();
		return mail != null && mail.isAvailable();
	}

	public String toJSON(Object value) throws IOException {
		return fObjectMapper.writeValueAsString(value);
	}

	@SuppressWarnings("unchecked")
	public <T> T parseJSON(String value) throws IOException {
		if (value == null) {
			return null;
		}
		return (T) fObjectMapper.readValue(value, new TypeReference<>() {});
	}

}
