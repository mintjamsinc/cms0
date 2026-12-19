/*
 * Copyright (c) 2022 MintJams Inc.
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

package org.mintjams.rt.cms.internal;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Calendar;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.Repository;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.security.Privilege;

import jakarta.servlet.Servlet;

import org.apache.commons.io.IOUtils;
import org.apache.felix.webconsole.spi.SecurityProvider;
import org.mintjams.cms.mail.MailService;
import org.mintjams.cms.security.Encryptor;
import org.mintjams.cms.security.Encryptors;
import org.mintjams.cms.security.SecretKeyProvider;
import org.mintjams.jcr.Workspace;
import org.mintjams.jcr.cluster.ClusterTransport;
import org.mintjams.jcr.security.AccessControlList;
import org.mintjams.jcr.security.AccessControlManager;
import org.mintjams.jcr.security.GroupPrincipal;
import org.mintjams.jcr.security.GuestPrincipal;
import org.mintjams.jcr.security.PrincipalNotFoundException;
import org.mintjams.jcr.security.RolePrincipal;
import org.mintjams.jcr.spi.security.Authenticator;
import org.mintjams.jcr.spi.security.IdentityProvider;
import org.mintjams.jcr.spi.security.PrincipalProvider;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.graphql.engine.WorkspaceGraphQLEngineProvider;
import org.mintjams.rt.cms.internal.bpm.WorkspaceProcessEngineProvider;
import org.mintjams.rt.cms.internal.cms.event.WorkspaceCmsEventManager;
import org.mintjams.rt.cms.internal.eip.WorkspaceIntegrationEngineProvider;
import org.mintjams.rt.cms.internal.job.JobManager;
import org.mintjams.rt.cms.internal.localservice.LocalServiceForwarder;
import org.mintjams.rt.cms.internal.job.JobNodes;
import org.mintjams.rt.cms.internal.job.JobStatus;
import org.mintjams.rt.cms.internal.mail.MailTransport;
import org.mintjams.rt.cms.internal.mcp.LogTools;
import org.mintjams.rt.cms.internal.operations.WorkspaceReconciler;
import org.mintjams.rt.cms.internal.script.Scripts;
import org.mintjams.rt.cms.internal.script.WorkspaceClassLoaderProvider;
import org.mintjams.rt.cms.internal.script.WorkspaceFacetProvider;
import org.mintjams.rt.cms.internal.script.WorkspaceScriptContext;
import org.mintjams.rt.cms.internal.script.WorkspaceScriptEngineManager;
import org.mintjams.rt.cms.internal.secrets.SecretsWatcher;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;
import org.mintjams.rt.cms.internal.security.DefaultIdentityProvider;
import org.mintjams.rt.cms.internal.security.DefaultPrincipalProvider;
import org.mintjams.rt.cms.internal.security.FelixWebConsoleSecurityProvider;
import org.mintjams.rt.cms.internal.security.HierarchicalPrincipals;
import org.mintjams.rt.cms.internal.security.ServiceUserAuthenticator;
import org.mintjams.rt.cms.internal.security.auth.saml2.Saml2Authenticator;
import org.mintjams.rt.cms.internal.security.auth.saml2.Saml2PrincipalProvider;
import org.mintjams.rt.cms.internal.security.auth.saml2.Saml2ServiceProvider;
import org.mintjams.rt.cms.internal.upload.Uploads;
import org.mintjams.rt.cms.internal.connections.cloud.CloudEntry;
import org.mintjams.rt.cms.internal.connections.cloud.CloudServlet;
import org.mintjams.rt.cms.internal.web.ClusterSessionStore;
import org.mintjams.rt.cms.internal.web.GraphQLStreamHandler;
import org.mintjams.rt.cms.internal.web.RepositoryServletsProvider;
import org.mintjams.rt.cms.internal.web.WebServlet;
import org.mintjams.rt.cms.internal.web.WorkspaceWebServletProvider;
import org.mintjams.script.resource.ResourceException;
import org.mintjams.script.web.WebAPI;
import org.mintjams.tools.adapter.Adaptables;
import org.mintjams.tools.io.Closer;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;
import org.mintjams.tools.osgi.Properties;
import org.mintjams.tools.osgi.Registration;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.wiring.BundleWiring;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import org.osgi.service.event.Event;
import org.osgi.service.event.EventAdmin;
import org.osgi.service.log.Logger;
import org.osgi.service.log.LoggerFactory;
import org.osgi.service.servlet.whiteboard.HttpWhiteboardConstants;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

@Component(name = CmsService.COMPONENT_NAME, configurationPolicy = ConfigurationPolicy.OPTIONAL, enabled = true, immediate = true)
public class CmsService {

	public static final String COMPONENT_NAME = "org.mintjams.rt.cms.CmsService";

	@Reference(cardinality = ReferenceCardinality.MANDATORY, policy = ReferencePolicy.STATIC)
	private LoggerFactory fLoggerFactory;

	@Reference(cardinality = ReferenceCardinality.MANDATORY, policy = ReferencePolicy.STATIC)
	private Repository fRepository;

	@Reference(cardinality = ReferenceCardinality.MANDATORY, policy = ReferencePolicy.STATIC)
	private EventAdmin fEventAdmin;

	private static CmsService fCmsService;
	/**
	 * Whether {@link #open()} finished, so the CMS serves requests. The
	 * servlet components register as soon as the bundle starts, which is
	 * before this component activates (it waits for the repository) and
	 * long before the workspaces are up; until then they answer 503.
	 */
	private volatile boolean fOpened;
	private BundleContext fBundleContext;
	private String fBootIdentifier;
	private Properties fProperties;
	private CmsConfiguration fConfig;
	private final Map<String, WorkspaceClassLoaderProvider> fWorkspaceClassLoaderProviders = new HashMap<>();
	private final Map<String, WorkspaceScriptEngineManager> fWorkspaceScriptEngineManagers = new HashMap<>();
	private final Map<String, WorkspaceFacetProvider> fWorkspaceFacetProviders = new HashMap<>();
	private final Map<String, WorkspaceProcessEngineProvider> fWorkspaceProcessEngineProviders = new HashMap<>();
	private final Map<String, WorkspaceIntegrationEngineProvider> fWorkspaceIntegrationEngineProviders = new HashMap<>();
	private final Map<String, WorkspaceGraphQLEngineProvider> fWorkspaceGraphQLEngineProviders = new HashMap<>();
	private final Map<String, WorkspaceWebServletProvider> fWorkspaceServletProviders = new HashMap<>();
	private final Map<String, WorkspaceCmsEventManager> fWorkspaceCmsEventManagers = new HashMap<>();
	private final Map<String, org.mintjams.rt.cms.internal.dashboard.DashboardWorker> fWorkspaceDashboardWorkers = new HashMap<>();
	private final Map<String, org.mintjams.rt.cms.internal.searchindex.SearchIndexRebuildService> fWorkspaceSearchIndexRebuildServices = new HashMap<>();
	private final Map<String, org.mintjams.rt.cms.internal.secrets.WorkspaceSecrets> fWorkspaceSecrets = new java.util.concurrent.ConcurrentHashMap<>();
	/**
	 * The last service-start failure per workspace, keyed by name. A workspace
	 * whose start threw is neither online (no servlet provider) nor merely
	 * still starting — it is FAILED, and this is what lets the Dashboard and
	 * Workspace Manager say so (and show why) instead of leaving the user
	 * waiting on a workspace that will never come up. Entries are cleared when
	 * a (re)start begins or the workspace is stopped, so the map only ever
	 * holds genuinely-failed workspaces. Node-local, like the runtime state it
	 * complements.
	 */
	private final Map<String, String> fWorkspaceStartErrors = new java.util.concurrent.ConcurrentHashMap<>();
	/**
	 * Workspaces that are deliberately not running on this node: either their
	 * {@code workspace.yml#autoStart} was false at boot, or they were stopped
	 * by an operator at runtime. This is what distinguishes a STOPPED workspace
	 * (idle on purpose — the operator must start it) from one that is merely
	 * STARTING (start in progress) or FAILED (start threw). An entry is added
	 * when services stop and removed when they (re)start. Node-local, like the
	 * runtime state it complements.
	 */
	private final java.util.Set<String> fStoppedWorkspaces = java.util.concurrent.ConcurrentHashMap.newKeySet();
	// Workspaces whose services are being stopped for their removal.
	private final java.util.Set<String> fRemovingWorkspaces = java.util.concurrent.ConcurrentHashMap.newKeySet();
	/**
	 * Workspaces whose services came fully up on this node and were announced
	 * with {@link org.mintjams.cms.Workspace#TOPIC_STARTED}. A workspace leaves
	 * the set when it is announced with
	 * {@link org.mintjams.cms.Workspace#TOPIC_STOPPED}, so every STOPPED event
	 * pairs with an earlier STARTED: a start that failed part-way — rolled back,
	 * or left half up at boot — announces neither.
	 */
	private final java.util.Set<String> fStartedWorkspaces = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private final Closer fCloser = Closer.create();
	private JobManager fJobManager;
	private WorkspaceReconciler fWorkspaceReconciler;
	private volatile ClusterTransport fClusterTransport;
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().serializeNulls().create();

	/**
	 * EventAdmin topic posted when a workspace's shared settings are edited
	 * (display name, auto-start, engine switches). The settings live in files
	 * every node reads, so the change is a fact for the whole cluster: the event
	 * is posted locally and sent to the other nodes as a cluster signal, and every
	 * workspace's event manager delivers it so any connected desktop can refresh
	 * via the {@code workspaceChanged} subscription. It carries no path — only
	 * the {@code workspace} property.
	 *
	 * <p>Runtime state is not announced here: each node reports its own state
	 * under {@code /var/operations/workspaces} in the system workspace, and that
	 * write reaches every node through the cluster journal as a node event.
	 */
	public static final String TOPIC_WORKSPACE_SETTINGS_CHANGED = "org/mintjams/rt/cms/workspace/SETTINGS_CHANGED";

	@Activate
	void activate(ComponentContext cc, BundleContext bc, Map<String, Object> config) {
		fBundleContext = bc;
		fCmsService = this;

		try {
			Path etcPath = getRepositoryPath().resolve("etc");
			if (!Files.exists(etcPath)) {
				Files.createDirectories(etcPath);
			}
			Path bootIdPath = etcPath.resolve("boot.id");
			if (!Files.exists(bootIdPath)) {
				try (Writer out = Files.newBufferedWriter(bootIdPath, StandardCharsets.UTF_8)) {
					out.write(UUID.randomUUID().toString());
				}
			}
			try (InputStream in = new BufferedInputStream(Files.newInputStream(bootIdPath))) {
				fBootIdentifier = IOUtils.toString(in, StandardCharsets.UTF_8.toString()).trim();
				UUID.fromString(fBootIdentifier);
			}

			// Read (or mint) the secret key now, so an unreadable key file
			// fails the start instead of the first request that needs it.
			Encryptors.getSecretKeyProvider();

			fProperties = Properties.create(config);
			registerServlets();
			open();
			fOpened = true;
		} catch (Throwable ex) {
			fLoggerFactory.getLogger(getClass()).error("CMS service could not be started.", ex);
		}
	}

	@Deactivate
	void deactivate(ComponentContext cc, BundleContext bc) {
		fOpened = false;
		// Stop converging first, outside this component's monitor: the
		// reconciler must not start or stop services while they are torn down,
		// and it may be waiting on that monitor to finish its current step.
		if (fWorkspaceReconciler != null) {
			try {
				fWorkspaceReconciler.close();
			} catch (Throwable ex) {
				fLoggerFactory.getLogger(getClass()).warn("An error occurred while stopping the workspace reconciler.", ex);
			}
		}
		try {
			close();
		} catch (Throwable ex) {
			fLoggerFactory.getLogger(getClass()).warn("An error occurred while stopping the CMS service.", ex);
		}
		fCmsService = null;
		fBundleContext = null;
	}

	private synchronized void open() throws IOException, RepositoryException {
		// The repository registers its cluster connections before itself, so
		// they are here when this component starts, and they live as long as
		// the repository this component is bound to.
		ServiceReference<ClusterTransport> transportReference = fBundleContext.getServiceReference(ClusterTransport.class);
		if (transportReference != null) {
			fClusterTransport = fBundleContext.getService(transportReference);
			fCloser.add(() -> {
				fClusterTransport = null;
				try {
					fBundleContext.ungetService(transportReference);
				} catch (Throwable ignore) {}
			});
		}
		if (fClusterTransport != null) {
			// First, so that a Jetty waiting for its session store starts now.
			try {
				fCloser.add(ClusterSessionStore.register(fBundleContext, fClusterTransport));
			} catch (Throwable ex) {
				fLoggerFactory.getLogger(getClass()).error("The cluster session store could not be registered;"
						+ " HTTP sessions stay on the node that created them.", ex);
			}
			fCloser.add(GraphQLStreamHandler.registerClusterHandler(fClusterTransport));
			fCloser.add(LogTools.registerClusterHandler(fClusterTransport));
			fCloser.add(LocalServiceForwarder.register(fClusterTransport));
			fCloser.add(JobManager.registerClusterHandler(fClusterTransport));
		}
		// The upload staging of this node; in a cluster it answers the other
		// nodes for the uploads it owns.
		fCloser.register(Uploads.open(fClusterTransport));

		fConfig = new CmsConfiguration();
		fJobManager = fCloser.register(new JobManager(fConfig.getJobManagerWorkers()));
		fCloser.register(new RepositoryServletsProvider(fConfig)).open();

		// Prepare standard folders for all workspaces
		prepareStandardFolders();

		// The service user authenticator
		fCloser.register(Registration.newBuilder(Authenticator.class)
				.setService(new ServiceUserAuthenticator())
				.setBundleContext(getBundleContext())
				.build());
		// The default principal provider
		fCloser.register(Registration.newBuilder(PrincipalProvider.class)
				.setService(new DefaultPrincipalProvider())
				.setBundleContext(getBundleContext())
				.build());

		// The SAML2 authenticator
		Saml2ServiceProvider saml2ServiceProvider = new Saml2ServiceProvider();
		fCloser.register(saml2ServiceProvider).open();
		fCloser.register(Registration.newBuilder(Authenticator.class)
				.setService(new Saml2Authenticator(saml2ServiceProvider.getConfiguration()))
				.setBundleContext(getBundleContext())
				.build());
		// The SAML2 principal provider
		fCloser.register(Registration.newBuilder(PrincipalProvider.class)
				.setService(new Saml2PrincipalProvider(saml2ServiceProvider.getConfiguration()))
				.setBundleContext(getBundleContext())
				.build());

		// Finalise the jobs that died with this node's previous run, before
		// anything starts accepting new submissions
		try {
			recoverJobs("system");
		} catch (Throwable ex) {
			fLoggerFactory.getLogger(getClass()).warn("An error occurred while recovering jobs: system", ex);
		}
		// Settle the cluster-wide desired state before any workspace starts, so
		// this node starts exactly what the running cluster runs — or, when the
		// whole cluster is starting, what the auto-start settings say. A
		// workspace meant to be stopped skips every start step and is recorded
		// as deliberately stopped (not STARTING, not FAILED).
		fWorkspaceReconciler = new WorkspaceReconciler();
		Set<String> stoppedAtBoot;
		try {
			stoppedAtBoot = fWorkspaceReconciler.bootstrap();
		} catch (Throwable ex) {
			fLoggerFactory.getLogger(getClass()).error("Could not settle the desired workspace states; following the auto-start settings.", ex);
			stoppedAtBoot = new java.util.HashSet<>();
			for (String workspaceName : getWorkspaceNames()) {
				if (!workspaceName.equals("system")
						&& !org.mintjams.rt.cms.internal.workspace.WorkspaceSettings.isAutoStartOf(workspaceName)) {
					stoppedAtBoot.add(workspaceName);
				}
			}
		}
		for (String workspaceName : getWorkspaceNames()) {
			if (workspaceName.equals("system")) {
				continue;
			}
			if (stoppedAtBoot.contains(workspaceName)) {
				fStoppedWorkspaces.add(workspaceName);
				fLoggerFactory.getLogger(getClass()).info("Leaving the workspace stopped: " + workspaceName);
				continue;
			}

			try {
				recoverJobs(workspaceName);
			} catch (Throwable ex) {
				fLoggerFactory.getLogger(getClass()).warn("An error occurred while recovering jobs: " + workspaceName, ex);
			}
		}

		// Load content for all workspaces
		try {
			loadContent("system");
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
		for (String workspaceName : getWorkspaceNames()) {
			if (workspaceName.equals("system")) {
				continue;
			}
			if (fStoppedWorkspaces.contains(workspaceName)) {
				continue;
			}

			try {
				loadContent(workspaceName);
			} catch (Throwable ex) {
				fLoggerFactory.getLogger(getClass()).warn("An error occurred while loading workspace content: " + workspaceName, ex);
				fWorkspaceStartErrors.put(workspaceName, startErrorMessage(ex));
			}
		}

		// Prepare services for all workspaces
		prepareServices("system");
		workspaceStarted("system");
		for (String workspaceName : getWorkspaceNames()) {
			if (workspaceName.equals("system")) {
				continue;
			}
			if (fStoppedWorkspaces.contains(workspaceName)) {
				continue;
			}

			try {
				prepareServices(workspaceName);
				workspaceStarted(workspaceName);
			} catch (Throwable ex) {
				fLoggerFactory.getLogger(getClass()).error("An error occurred while starting the workspace service: " + workspaceName, ex);
				fWorkspaceStartErrors.put(workspaceName, startErrorMessage(ex));
			}
		}

		// The web console security provider
		fCloser.register(Registration.newBuilder(SecurityProvider.class)
				.setService(new FelixWebConsoleSecurityProvider())
				.setProperty(Constants.SERVICE_PID, FelixWebConsoleSecurityProvider.SERVICE_PID)
				.setBundleContext(getBundleContext())
				.build());

		// The default identity provider
		fCloser.register(Registration.newBuilder(IdentityProvider.class)
				.setService(new DefaultIdentityProvider())
				.setBundleContext(getBundleContext())
				.build());

		// The outgoing mail transport (etc/mail.yml; optional)
		fCloser.register(Registration.newBuilder(MailService.class)
				.setService(new MailTransport())
				.setBundleContext(getBundleContext())
				.build());

		// The CMS service
		fCloser.register(Registration.newBuilder(org.mintjams.cms.CmsService.class)
				.setService(new OSGiCmsService())
				.setBundleContext(getBundleContext())
				.build());

		// The clock events
		fCloser.register(new CmsClock()).open();

		// Values written in the clear into etc/secrets.yml are encrypted in place
		fCloser.register(new SecretsWatcher()).open();

		// From here on, workspaces are opened, started, stopped and closed by
		// converging on the cluster-wide desired state.
		fWorkspaceReconciler.open();
	}

	private void prepareStandardFolders() throws IOException, RepositoryException {
		for (String workspaceName : getWorkspaceNames()) {
			prepareStandardFolders(workspaceName);
		}
	}

	private void prepareStandardFolders(String workspaceName) throws IOException, RepositoryException {
		Session session = null;
		try {
			session = fRepository.login(new CmsServiceCredentials(), workspaceName);
			Node root = session.getRootNode();
			if (!JCRs.exists(root, "content")) {
				Node content = JCRs.createFolder(root, "content");
				AccessControlManager acm = Adaptables.getAdapter(content.getSession().getAccessControlManager(), AccessControlManager.class);
				AccessControlList acl = (AccessControlList) acm.getPolicies(content.getPath())[0];
				acl.addAccessControlEntry(new GuestPrincipal(), true, Privilege.JCR_READ);
				acm.setPolicy(content.getPath(), acl);
			}
			JCRs.getOrCreateFolder(root, "etc");
			JCRs.getOrCreateFolder(root, "lib");
			JCRs.getOrCreateFolder(root, "opt");
			Node usrFolder = JCRs.getOrCreateFolder(root, "usr");
			JCRs.getOrCreateFolder(usrFolder, "local");
			JCRs.getOrCreateFolder(usrFolder, "classes");
			JCRs.getOrCreateFolder(usrFolder, "lib");
			if (workspaceName.equals("system")) {
				Node shareFolder = JCRs.getOrCreateFolder(usrFolder, "share");
				JCRs.getOrCreateFolder(shareFolder, "classes");
				JCRs.getOrCreateFolder(shareFolder, "lib");
			}
			session.save();
		} catch (Throwable ex) {
			try {
				session.refresh(false);
			} catch (Throwable ignore) {}
			throw Cause.create(ex).wrap(IOException.class);
		} finally {
			try {
				session.logout();
			} catch (Throwable ignore) {}
		}
	}

	private String[] getWorkspaceNames() throws RepositoryException {
		Session session = null;
		try {
			session = fRepository.login(new CmsServiceCredentials(), "system");
			return session.getWorkspace().getAccessibleWorkspaceNames();
		} finally {
			try {
				session.logout();
			} catch (Throwable ignore) {}
		}
	}

	/**
	 * Brings a workspace fully online: standard folders, provisioning and
	 * content deployment, then the per-workspace services (script engines,
	 * process engine, integration engine, servlets, events). This can take
	 * minutes for a freshly created workspace, which is why it is reached only
	 * from the workspace reconciler and background jobs — never on a request
	 * thread. Idempotent — a workspace whose services are already running is
	 * left untouched — so the reconciler and a lifecycle job can race safely.
	 */
	public synchronized void startWorkspaceServices(String workspaceName) throws IOException, RepositoryException {
		if (fWorkspaceServletProviders.containsKey(workspaceName)) {
			return;
		}

		// A fresh start attempt supersedes any previous failure record, and the
		// workspace is no longer deliberately stopped.
		fWorkspaceStartErrors.remove(workspaceName);
		fStoppedWorkspaces.remove(workspaceName);
		getLogger(getClass()).info("Starting the workspace services: " + workspaceName);
		try {
			prepareStandardFolders(workspaceName);
			// Group and role ids are hierarchical: bring the identity store and
			// the access control entries of this workspace up to them, so that
			// entries written before (or while a group moved and this workspace
			// was not live) keep naming the group or role they were granted to.
			try {
				HierarchicalPrincipals.migrateProfileIdentifiers();
				HierarchicalPrincipals.reconcileAccessControl(workspaceName);
			} catch (Throwable ex) {
				getLogger(getClass()).warn("An error occurred while bringing the access control entries of the workspace '"
						+ workspaceName + "' up to hierarchical group and role ids.", ex);
			}
			try {
				recoverJobs(workspaceName);
			} catch (Throwable ex) {
				getLogger(getClass()).warn("An error occurred while recovering jobs: " + workspaceName, ex);
			}
			try {
				loadContent(workspaceName);
			} catch (Throwable ex) {
				throw Cause.create(ex).wrap(IOException.class);
			}
			prepareServices(workspaceName);
		} catch (Throwable ex) {
			// Roll back whatever services did come up so a retry starts from a
			// clean slate, then record the failure so the workspace reports
			// FAILED (not an eternal STARTING). stopWorkspaceServices clears the
			// error map, so the record is written afterwards.
			stopWorkspaceServices(workspaceName);
			fWorkspaceStartErrors.put(workspaceName, startErrorMessage(ex));
			if (ex instanceof IOException) {
				throw (IOException) ex;
			}
			if (ex instanceof RepositoryException) {
				throw (RepositoryException) ex;
			}
			if (ex instanceof RuntimeException) {
				throw (RuntimeException) ex;
			}
			if (ex instanceof Error) {
				throw (Error) ex;
			}
			throw Cause.create(ex).wrap(IOException.class);
		}
		workspaceStarted(workspaceName);
		getLogger(getClass()).info("Workspace services have been started: " + workspaceName);
	}

	/** First non-blank message walking the cause chain, for the FAILED reason. */
	private static String startErrorMessage(Throwable ex) {
		for (Throwable t = ex; t != null; t = t.getCause()) {
			if (t.getMessage() != null && !t.getMessage().isBlank()) {
				return t.getMessage();
			}
		}
		return ex.getClass().getSimpleName();
	}

	/**
	 * Stops and discards a workspace's services. The reverse of
	 * {@link #startWorkspaceServices(String)}, in reverse start order.
	 * Idempotent: stopping a workspace without running services is a no-op.
	 */
	public synchronized void stopWorkspaceServices(String workspaceName) {
		getLogger(getClass()).info("Stopping the workspace services: " + workspaceName);
		// A stopped workspace is not a failed one; drop any stale failure record
		// so a later restart is judged on its own merits. Mark it as deliberately
		// stopped so it reports STOPPED rather than an eternal STARTING.
		fWorkspaceStartErrors.remove(workspaceName);
		fStoppedWorkspaces.add(workspaceName);
		WorkspaceUserHomes.invalidateWorkspace(workspaceName);
		closeWorkspaceService(fWorkspaceSearchIndexRebuildServices.remove(workspaceName));
		closeWorkspaceService(fWorkspaceDashboardWorkers.remove(workspaceName));
		closeWorkspaceService(fWorkspaceCmsEventManagers.remove(workspaceName));
		closeWorkspaceService(fWorkspaceServletProviders.remove(workspaceName));
		closeWorkspaceService(fWorkspaceGraphQLEngineProviders.remove(workspaceName));
		closeWorkspaceService(fWorkspaceIntegrationEngineProviders.remove(workspaceName));
		closeWorkspaceService(fWorkspaceProcessEngineProviders.remove(workspaceName));
		closeWorkspaceService(fWorkspaceSecrets.remove(workspaceName));
		closeWorkspaceService(fWorkspaceFacetProviders.remove(workspaceName));
		closeWorkspaceService(fWorkspaceScriptEngineManagers.remove(workspaceName));
		closeWorkspaceService(fWorkspaceClassLoaderProviders.remove(workspaceName));
		workspaceStopped(workspaceName);
		getLogger(getClass()).info("Workspace services have been stopped: " + workspaceName);
	}

	/**
	 * Stops a workspace's services ahead of its removal, like
	 * {@link #stopWorkspaceServices(String)}, but without finishing the work
	 * still pending for it on this node: exchange history records not yet
	 * written are dropped rather than waited for, as they go with the
	 * workspace.
	 */
	public synchronized void stopWorkspaceServicesForRemoval(String workspaceName) {
		fRemovingWorkspaces.add(workspaceName);
		try {
			stopWorkspaceServices(workspaceName);
		} finally {
			fRemovingWorkspaces.remove(workspaceName);
		}
	}

	/**
	 * Whether the services of a workspace are being stopped for its removal
	 * ({@link #stopWorkspaceServicesForRemoval(String)}): a service stopping
	 * now drops its pending work instead of finishing it.
	 */
	public static boolean isWorkspaceBeingRemoved(String workspaceName) {
		CmsService self = fCmsService;
		return self != null && self.fRemovingWorkspaces.contains(workspaceName);
	}

	/**
	 * The {@code STOPPED} half of the workspace's runtime state: {@code true}
	 * when the workspace is deliberately not running on this node (auto-start
	 * was off at boot, or an operator stopped it), as opposed to still starting
	 * or failed. Node-local, mirroring {@link #getWorkspaceServletProvider} and
	 * {@link #getWorkspaceStartError}.
	 */
	public static boolean isWorkspaceStopped(String workspaceName) {
		CmsService self = fCmsService;
		return self != null && self.fStoppedWorkspaces.contains(workspaceName);
	}

	/**
	 * Announces that a workspace's shared settings were edited (display name,
	 * auto-start, engine switches) to every connected desktop so its workspace
	 * switcher and dashboard can refresh live. Best-effort: a delivery failure
	 * must never derail the update that triggered it.
	 *
	 * <p>The notification reaches the whole cluster: it is posted locally for
	 * the desktops connected here, and sent to the other nodes as a cluster signal so
	 * the desktops connected to the other nodes refresh too. In a standalone
	 * deployment the broadcast is a no-op.
	 */
	public static void postWorkspaceSettingsChanged(String workspaceName) {
		postWorkspaceEvent(TOPIC_WORKSPACE_SETTINGS_CHANGED, workspaceName, true);
	}

	/**
	 * Announces that a workspace was created. Creation is a fact for the whole
	 * cluster — every node opens the new workspace — so, like a settings change,
	 * the event is posted locally and sent to the other nodes as a cluster signal:
	 * every node receives it once, whichever node carried out the creation.
	 * Best-effort.
	 */
	public static void postWorkspaceCreated(String workspaceName) {
		postWorkspaceEvent(org.mintjams.cms.Workspace.TOPIC_CREATED, workspaceName, true);
	}

	/**
	 * Announces that a workspace was deleted: no node has it open any more, and
	 * its directory and operations record are gone. Posted locally and broadcast
	 * to the cluster, like {@link #postWorkspaceCreated(String)}. Best-effort.
	 */
	public static void postWorkspaceDeleted(String workspaceName) {
		postWorkspaceEvent(org.mintjams.cms.Workspace.TOPIC_DELETED, workspaceName, true);
	}

	/**
	 * Records that a workspace's services came fully up on this node and
	 * announces it. Running is a node's own state, so the event is not
	 * broadcast: each node announces its own start.
	 */
	private void workspaceStarted(String workspaceName) {
		fStartedWorkspaces.add(workspaceName);
		postWorkspaceEvent(org.mintjams.cms.Workspace.TOPIC_STARTED, workspaceName, false);
	}

	/**
	 * Announces, on this node only, that a workspace's services went down —
	 * provided their start was announced.
	 */
	private void workspaceStopped(String workspaceName) {
		if (fStartedWorkspaces.remove(workspaceName)) {
			postWorkspaceEvent(org.mintjams.cms.Workspace.TOPIC_STOPPED, workspaceName, false);
		}
	}

	/**
	 * Posts an event whose only property is {@code workspace}, and broadcasts it
	 * to the other nodes when it is a fact for the whole cluster. A delivery
	 * failure is logged and never derails the operation that triggered it.
	 */
	private static void postWorkspaceEvent(String topic, String workspaceName, boolean clusterWide) {
		Map<String, Object> properties = new HashMap<>();
		properties.put("workspace", workspaceName);
		try {
			postEvent(topic, properties);
		} catch (Throwable ex) {
			getLogger(CmsService.class).warn("Could not post '" + topic + "': " + workspaceName, ex);
		}
		if (clusterWide) {
			broadcastToCluster(topic, workspaceName, properties);
		}
	}

	/**
	 * Fans an event out to the other cluster nodes, which re-emit it as a local
	 * event of the same topic and properties. The local post is the caller's;
	 * a workspace-wide event is posted locally and broadcast, see
	 * {@link org.mintjams.rt.cms.internal.pubsub.TopicMessages}. Best-effort,
	 * and a no-op outside a cluster. The properties must be JSON scalars.
	 */
	public static void broadcast(String topic, String workspaceName, Map<String, Object> properties) {
		broadcastToCluster(topic, workspaceName, properties);
	}

	/**
	 * Fans a notification out to the other cluster nodes over the cluster
	 * connections, which reach every node regardless of which workspaces each
	 * node runs. Each receiving node re-emits the notification as a local
	 * event, indistinguishable from a local post. Only queues the frames, so it
	 * is safe on any thread. Best-effort, and a no-op outside a cluster.
	 */
	private static void broadcastToCluster(String topic, String workspaceName, Map<String, Object> properties) {
		ClusterTransport transport = getClusterTransport();
		if (transport == null) {
			return;
		}
		try {
			transport.signal(topic, properties);
		} catch (Throwable ex) {
			getLogger(CmsService.class).warn("Could not broadcast '" + topic + "' to the cluster: " + workspaceName, ex);
		}
	}

	private void closeWorkspaceService(java.io.Closeable service) {
		if (service == null) {
			return;
		}

		try {
			fCloser.unregister(service);
		} catch (Throwable ignore) {}
		try {
			service.close();
		} catch (Throwable ex) {
			getLogger(getClass()).warn("An error occurred while stopping the workspace service.", ex);
		}
	}

	/**
	 * Clears what this node remembers about a workspace it has closed, so a
	 * workspace of the same name created later is not reported as stopped or
	 * failed from its predecessor's record.
	 */
	public void forgetWorkspace(String workspaceName) {
		fWorkspaceStartErrors.remove(workspaceName);
		fStoppedWorkspaces.remove(workspaceName);
	}

	private void prepareServices(String workspaceName) throws IOException, RepositoryException {
		WorkspaceClassLoaderProvider classLoaderProvider = fCloser.register(new WorkspaceClassLoaderProvider(workspaceName));
		fWorkspaceClassLoaderProviders.put(workspaceName, classLoaderProvider);
		classLoaderProvider.open();

		WorkspaceScriptEngineManager scriptEngineManager = fCloser.register(new WorkspaceScriptEngineManager(workspaceName));
		fWorkspaceScriptEngineManagers.put(workspaceName, scriptEngineManager);
		scriptEngineManager.open();

		WorkspaceFacetProvider facetProvider = fCloser.register(new WorkspaceFacetProvider(workspaceName));
		fWorkspaceFacetProviders.put(workspaceName, facetProvider);
		facetProvider.open();

		// Before the engines, whose start-up scripts may read secrets.
		org.mintjams.rt.cms.internal.secrets.WorkspaceSecrets secrets = fCloser
				.register(new org.mintjams.rt.cms.internal.secrets.WorkspaceSecrets(workspaceName));
		fWorkspaceSecrets.put(workspaceName, secrets);
		secrets.open();

		WorkspaceProcessEngineProvider processEngineProvider = fCloser.register(new WorkspaceProcessEngineProvider(workspaceName));
		fWorkspaceProcessEngineProviders.put(workspaceName, processEngineProvider);
		try {
			processEngineProvider.open();
		} catch (Throwable ex) {
			fLoggerFactory.getLogger(getClass()).error("An error occurred while starting the workspace process engine: " + workspaceName, ex);
		}

		WorkspaceIntegrationEngineProvider integrationEngineProvider = fCloser.register(new WorkspaceIntegrationEngineProvider(workspaceName));
		fWorkspaceIntegrationEngineProviders.put(workspaceName, integrationEngineProvider);
		try {
			integrationEngineProvider.open();
		} catch (Throwable ex) {
			fLoggerFactory.getLogger(getClass()).error("An error occurred while starting the workspace integration engine: " + workspaceName, ex);
		}

		WorkspaceGraphQLEngineProvider graphqlEngineProvider = fCloser.register(new WorkspaceGraphQLEngineProvider(workspaceName));
		fWorkspaceGraphQLEngineProviders.put(workspaceName, graphqlEngineProvider);
		try {
			graphqlEngineProvider.open();
		} catch (Throwable ex) {
			fLoggerFactory.getLogger(getClass()).error("An error occurred while starting the workspace GraphQL engine: " + workspaceName, ex);
		}

		WorkspaceWebServletProvider servletProvider = fCloser.register(new WorkspaceWebServletProvider(workspaceName));
		fWorkspaceServletProviders.put(workspaceName, servletProvider);
		servletProvider.open();

		WorkspaceCmsEventManager cmsEventManager = fCloser.register(new WorkspaceCmsEventManager(workspaceName));
		fWorkspaceCmsEventManagers.put(workspaceName, cmsEventManager);
		cmsEventManager.open();

		org.mintjams.rt.cms.internal.dashboard.DashboardWorker dashboardWorker = fCloser.register(new org.mintjams.rt.cms.internal.dashboard.DashboardWorker(workspaceName));
		fWorkspaceDashboardWorkers.put(workspaceName, dashboardWorker);
		dashboardWorker.open();

		// Picks up the search index rebuild jobs addressed to this node —
		// dispatched while it runs (node events) or while it was down (its
		// startup scan) — and re-queues its own restart casualties.
		org.mintjams.rt.cms.internal.searchindex.SearchIndexRebuildService searchIndexRebuildService = fCloser
				.register(new org.mintjams.rt.cms.internal.searchindex.SearchIndexRebuildService(workspaceName));
		fWorkspaceSearchIndexRebuildServices.put(workspaceName, searchIndexRebuildService);
		searchIndexRebuildService.open();
	}

	/**
	 * Finalises the jobs that died with this node's previous run. Queues and
	 * workers are in-memory, so a job that was QUEUED or RUNNING when the
	 * node went down can never resume; without this it would stay "running"
	 * in the UI forever. Jobs are matched by their recorded executing node —
	 * in a cluster, the other nodes' live jobs are left strictly alone. Only
	 * the current and previous month's job buckets are scanned: anything
	 * older was already recovered by an earlier boot.
	 */
	private void recoverJobs(String workspaceName) throws RepositoryException {
		Session session = fRepository.login(new CmsServiceCredentials(), workspaceName);
		try {
			String nodeId = JobNodes.getCurrentNodeId(session);
			org.mintjams.jcr.cluster.ClusterCoordinator coordinator = Adaptables.getAdapter(session,
					org.mintjams.jcr.cluster.ClusterCoordinator.class);
			boolean clusterEnabled = (coordinator != null && coordinator.isClusterEnabled());

			int recovered = 0;
			java.time.YearMonth thisMonth = java.time.YearMonth.now(java.time.ZoneOffset.UTC);
			for (java.time.YearMonth month : new java.time.YearMonth[] { thisMonth, thisMonth.minusMonths(1) }) {
				String folderPath = JobNodes.JOBS_ROOT + "/" + month.getYear()
						+ "/" + String.format("%02d", month.getMonthValue());
				if (!session.nodeExists(folderPath)) {
					continue;
				}

				for (NodeIterator i = session.getNode(folderPath).getNodes("job-*"); i.hasNext();) {
					Node content = JobNodes.getContent(i.nextNode());
					JobStatus status = JobNodes.getStatus(content);
					if (status == null || status == JobStatus.INIT || status.isTerminal()) {
						// INIT jobs were never queued; they can still be
						// started and lose nothing in a restart.
						continue;
					}

					if (clusterEnabled) {
						// Only this node's jobs died with it; a job without a
						// recorded node predates the attribution and cannot be
						// claimed safely.
						String owner = JobNodes.getString(content, JobNodes.PROP_NODE_ID, null);
						if (owner == null || !owner.equals(nodeId)) {
							continue;
						}
					}

					if (status == JobStatus.ABORTING) {
						JobNodes.setStatus(content, JobStatus.ABORTED);
					} else {
						JobNodes.setStatus(content, JobStatus.FAILED);
						content.setProperty(JobNodes.PROP_ERROR_MESSAGE, JobNodes.RESTART_ERROR_MESSAGE);
					}
					content.setProperty(JobNodes.PROP_FINISHED_AT, Calendar.getInstance());
					recovered++;
				}
			}

			if (recovered > 0) {
				session.save();
				fLoggerFactory.getLogger(getClass()).info("Recovered " + recovered
						+ " job(s) that died with this node's previous run: " + workspaceName);
			}
		} catch (RepositoryException ex) {
			try {
				session.refresh(false);
			} catch (Throwable ignore) {}
			throw ex;
		} finally {
			try {
				session.logout();
			} catch (Throwable ignore) {}
		}
	}

	private void loadContent(String workspaceName) throws ResourceException, IOException {
		getLogger(getClass()).info("Content update has started.");
		try (WorkspaceScriptContext context = new WorkspaceScriptContext(workspaceName)) {
			context.setCredentials(new CmsServiceCredentials());
			Scripts.prepareAPIs(context);

			context.getResourceResolver().getSession().deploy();
		}
		getLogger(getClass()).info("Content update is complete.");
	}

	/**
	 * The servlets that read multipart bodies. They are registered here, not
	 * declared as components, because their multipart configuration names
	 * this node's temporary directory, which the repository decides. They
	 * answer 503 until the CMS has started.
	 */
	private void registerServlets() throws IOException {
		Path tmpPath = getTemporaryDirectoryPath().toAbsolutePath();
		Files.createDirectories(tmpPath);
		String location = tmpPath.toString();

		fCloser.register(Registration.newBuilder(Servlet.class)
				.setService(new WebServlet())
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_PATTERN, CmsConfiguration.CMS_CGI_PATH + "/*")
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_CONTEXT_SELECT,
						"(" + HttpWhiteboardConstants.HTTP_WHITEBOARD_CONTEXT_NAME + "=org.osgi.service.http)")
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_ASYNC_SUPPORTED, "true")
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_MULTIPART_ENABLED, "true")
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_MULTIPART_FILESIZETHRESHOLD, MULTIPART_MEMORY_BYTES)
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_MULTIPART_LOCATION, location)
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_MULTIPART_MAXREQUESTSIZE,
						WebAPI.MULTIPART_MAX_BYTES)
				.setProperty(MULTIPART_MAX_FILE_COUNT, (long) WebAPI.MULTIPART_MAX_PARTS)
				.setBundleContext(fBundleContext)
				.build());

		// Uploads to a cloud drive: no size limit, the parts go to disk.
		fCloser.register(Registration.newBuilder(Servlet.class)
				.setService(new CloudServlet())
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_PATTERN,
						CloudEntry.CONTENT_PATH + "/*")
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_CONTEXT_SELECT,
						"(" + HttpWhiteboardConstants.HTTP_WHITEBOARD_CONTEXT_NAME + "=org.osgi.service.http)")
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_ASYNC_SUPPORTED, "true")
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_MULTIPART_ENABLED, "true")
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_MULTIPART_FILESIZETHRESHOLD, MULTIPART_MEMORY_BYTES)
				.setProperty(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_MULTIPART_LOCATION, location)
				.setProperty(MULTIPART_MAX_FILE_COUNT, CLOUD_MAX_FILE_COUNT)
				.setBundleContext(fBundleContext)
				.build());
	}

	/** Parts up to this size stay in memory; larger ones are written to the temporary directory. */
	private static final int MULTIPART_MEMORY_BYTES = 10240;

	/** The HTTP service's own limit on file parts (not in the specification; 50 when unset). */
	private static final String MULTIPART_MAX_FILE_COUNT = "osgi.http.whiteboard.servlet.multipart.maxFileCount";

	/** Files one cloud upload request may carry. */
	private static final long CLOUD_MAX_FILE_COUNT = 1000L;

	private synchronized void close() throws IOException {
		try {
			fCloser.close();
		} finally {
			// Services that go down with the component bypass
			// stopWorkspaceServices; announce them so every STARTED is paired.
			for (String workspaceName : fStartedWorkspaces) {
				workspaceStopped(workspaceName);
			}
		}
	}

	public static CmsService getDefault() {
		return fCmsService;
	}

	/**
	 * Whether the CMS has started and serves requests: {@code false} before
	 * this component activates, while it starts the workspaces, after a start
	 * that failed, and once it is being stopped. Requests that arrive then are
	 * answered 503.
	 */
	public static boolean isAvailable() {
		CmsService self = fCmsService;
		return self != null && self.fOpened;
	}

	/**
	 * Whether the repository has a workspace of this name, running on this
	 * node or not. A request for a workspace that exists but is not online
	 * (starting, stopped or failed) is answered 503; one for a name that does
	 * not exist is not.
	 */
	public static boolean workspaceExists(String workspaceName) {
		if (workspaceName == null || workspaceName.isEmpty()) {
			return false;
		}
		return java.util.Arrays.asList(getRepositoryWorkspaceNames()).contains(workspaceName);
	}

	public BundleContext getBundleContext() {
		return fBundleContext;
	}

	public Bundle getBundle() {
		return getBundleContext().getBundle();
	}

	public ClassLoader getBundleClassLoader() {
		return fBundleContext.getBundle().adapt(BundleWiring.class).getClassLoader();
	}

	public static String getBootIdentifier() {
		return getDefault().fBootIdentifier;
	}

	public static Logger getLogger(Class<?> type) {
		return getDefault().fLoggerFactory.getLogger(type);
	}

	public static void postEvent(String topic, Map<String, ?> properties) {
		postEvent(new Event(topic, properties));
	}

	public static void postEvent(Event event) {
		getDefault().fEventAdmin.postEvent(event);
	}

	public static CmsConfiguration getConfiguration() {
		return getDefault().fConfig;
	}

	public static Repository getRepository() {
		return getDefault().fRepository;
	}

	public static Path getRepositoryPath() {
		return Path.of(Strings.defaultIfEmpty(getDefault().getBundleContext().getProperty("org.mintjams.jcr.repository.rootdir"), "repository"));
	}

	/** The directory the log writer keeps its daily files in (the same property, the same default). */
	public static Path getLogPath() {
		return Path.of(Strings.defaultIfEmpty(getDefault().getBundleContext().getProperty("org.mintjams.log.rootdir"), "log")).normalize();
	}

	public static Path getWorkspacePath(String workspaceName) {
		return getRepositoryPath().resolve("workspaces").resolve(workspaceName).toAbsolutePath();
	}

	public static WorkspaceClassLoaderProvider getWorkspaceClassLoaderProvider(String workspaceName) {
		return getDefault().fWorkspaceClassLoaderProviders.get(workspaceName);
	}

	public static WorkspaceScriptEngineManager getWorkspaceScriptEngineManager(String workspaceName) {
		return getDefault().fWorkspaceScriptEngineManagers.get(workspaceName);
	}

	public static WorkspaceFacetProvider getWorkspaceFacetProvider(String workspaceName) {
		return getDefault().fWorkspaceFacetProviders.get(workspaceName);
	}

	public static WorkspaceProcessEngineProvider getWorkspaceProcessEngineProvider(String workspaceName) {
		return getDefault().fWorkspaceProcessEngineProviders.get(workspaceName);
	}

	public static WorkspaceIntegrationEngineProvider getWorkspaceIntegrationEngineProvider(String workspaceName) {
		return getDefault().fWorkspaceIntegrationEngineProviders.get(workspaceName);
	}

	public static WorkspaceGraphQLEngineProvider getWorkspaceGraphQLEngineProvider(String workspaceName) {
		return getDefault().fWorkspaceGraphQLEngineProviders.get(workspaceName);
	}

	public static WorkspaceWebServletProvider getWorkspaceServletProvider(String workspaceName) {
		return getDefault().fWorkspaceServletProviders.get(workspaceName);
	}

	public static org.mintjams.rt.cms.internal.dashboard.DashboardWorker getWorkspaceDashboardWorker(String workspaceName) {
		return getDefault().fWorkspaceDashboardWorkers.get(workspaceName);
	}

	public static WorkspaceCmsEventManager getWorkspaceCmsEventManager(String workspaceName) {
		return getDefault().fWorkspaceCmsEventManagers.get(workspaceName);
	}

	/** The secrets of a workspace ({@code /etc/security/secrets.yml}), or null while its services are not up. */
	public static org.mintjams.rt.cms.internal.secrets.WorkspaceSecrets getWorkspaceSecrets(String workspaceName) {
		return getDefault().fWorkspaceSecrets.get(workspaceName);
	}

	/**
	 * The reason a workspace's services failed to start on this node, or
	 * {@code null} if the last start attempt succeeded or none has failed.
	 * A non-null value with no servlet provider is the platform's definition
	 * of a FAILED workspace.
	 */
	public static String getWorkspaceStartError(String workspaceName) {
		return getDefault().fWorkspaceStartErrors.get(workspaceName);
	}

	/**
	 * Returns the connections to the other cluster nodes, or {@code null} in
	 * standalone deployments.
	 */
	public static ClusterTransport getClusterTransport() {
		CmsService service = fCmsService;
		return (service == null) ? null : service.fClusterTransport;
	}

	public static SecretKeyProvider getSecretKeyProvider() {
		return Encryptors.getSecretKeyProvider();
	}

	public static Encryptor getEncryptor() {
		return Encryptors.getDefault();
	}

	public static JobManager getJobManager() {
		return getDefault().fJobManager;
	}

	/** The reconciler that keeps this node's workspaces at the cluster-wide desired state. */
	public static WorkspaceReconciler getWorkspaceReconciler() {
		return getDefault().fWorkspaceReconciler;
	}

	/** The names of the workspaces open on this node, or none when they cannot be read. */
	public static String[] getRepositoryWorkspaceNames() {
		try {
			return getDefault().getWorkspaceNames();
		} catch (Throwable ex) {
			return new String[0];
		}
	}

	public static Path getEtcPath() {
		return getRepositoryPath().resolve("etc");
	}

	public static Path getTemporaryDirectoryPath() {
		// The repository decides where this node's temporary directory lives
		// (per-node in a cluster); fall back to the legacy location when the
		// descriptor is not available.
		try {
			String path = getRepository().getDescriptor(org.mintjams.jcr.Repository.REPOSITORY_TMP_PATH);
			if (path != null && !path.isEmpty()) {
				return Path.of(path);
			}
		} catch (Throwable ignore) {}
		return getRepositoryPath().resolve("tmp");
	}

	public static boolean groupExists(String groupId) throws RepositoryException {
		Session jcrSession = null;
		try {
			jcrSession = getRepository().login(new CmsServiceCredentials(), "system");
			Workspace.class.cast(jcrSession.getWorkspace()).getPrincipalProvider().getGroupPrincipal(groupId);
			return true;
		} catch (PrincipalNotFoundException ex) {
			return false;
		} finally {
			try {
				jcrSession.logout();
			} catch (Throwable ignore) {}
		}
	}

	public static boolean userExists(String userId) throws RepositoryException {
		Session jcrSession = null;
		try {
			jcrSession = getRepository().login(new CmsServiceCredentials(), "system");
			Workspace.class.cast(jcrSession.getWorkspace()).getPrincipalProvider().getUserPrincipal(userId);
			return true;
		} catch (PrincipalNotFoundException ex) {
			return false;
		} finally {
			try {
				jcrSession.logout();
			} catch (Throwable ignore) {}
		}
	}

	public static boolean roleExists(String roleId) throws RepositoryException {
		Session jcrSession = null;
		try {
			jcrSession = getRepository().login(new CmsServiceCredentials(), "system");
			Workspace.class.cast(jcrSession.getWorkspace()).getPrincipalProvider().getRolePrincipal(roleId);
			return true;
		} catch (PrincipalNotFoundException ex) {
			return false;
		} finally {
			try {
				jcrSession.logout();
			} catch (Throwable ignore) {}
		}
	}

	/** The roles the user holds directly, by the identifiers the security layer knows them by. */
	public static Collection<RolePrincipal> getRolesOf(String userId) throws RepositoryException {
		Session jcrSession = null;
		try {
			jcrSession = getRepository().login(new CmsServiceCredentials(), "system");
			org.mintjams.jcr.security.PrincipalProvider pp = Workspace.class.cast(jcrSession.getWorkspace()).getPrincipalProvider();
			return pp.getRolesOf(pp.getUserPrincipal(userId));
		} catch (PrincipalNotFoundException ex) {
			return List.of();
		} finally {
			try {
				jcrSession.logout();
			} catch (Throwable ignore) {}
		}
	}

	public static Collection<GroupPrincipal> getMemberOf(String userId) throws RepositoryException {
		Session jcrSession = null;
		try {
			jcrSession = getRepository().login(new CmsServiceCredentials(), "system");
			org.mintjams.jcr.security.PrincipalProvider pp = Workspace.class.cast(jcrSession.getWorkspace()).getPrincipalProvider();
			return pp.getMemberOf(pp.getUserPrincipal(userId));
		} catch (PrincipalNotFoundException ex) {
			return List.of();
		} finally {
			try {
				jcrSession.logout();
			} catch (Throwable ignore) {}
		}
	}

	public static String toJSON(Object obj) {
		return GSON.toJson(obj);
	}

	@SuppressWarnings("unchecked")
	public static <T> T fromJSON(String json, Class<T> type) {
		return (T) GSON.toJson(json);
	}

}
