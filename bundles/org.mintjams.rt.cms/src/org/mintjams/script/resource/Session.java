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

package org.mintjams.script.resource;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import javax.jcr.ItemNotFoundException;
import javax.jcr.Node;
import javax.jcr.Property;

import org.mintjams.jcr.cluster.ClusterLeaseStore;
import org.mintjams.jcr.security.GroupPrincipal;
import org.mintjams.jcr.security.IdentityProvider;
import org.mintjams.jcr.security.PrincipalProvider;
import org.mintjams.jcr.security.RolePrincipal;
import org.mintjams.jcr.security.UserPrincipal;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.WorkspaceUserSessions;
import org.mintjams.rt.cms.internal.mcp.McpConnections;
import org.mintjams.rt.cms.internal.provisioning.Provisioner;
import org.mintjams.rt.cms.internal.script.WorkspaceScriptContext;
import org.mintjams.rt.cms.internal.script.resource.CheckedInResource;
import org.mintjams.rt.cms.internal.seed.BundledPackageDeployer;
import org.mintjams.rt.cms.internal.seed.SeedDeployer;
import org.mintjams.script.ScriptingContext;
import org.mintjams.script.resource.security.AccessControlManager;
import org.mintjams.script.resource.security.AccessDeniedException;
import org.mintjams.script.resource.security.UserManager;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;
import org.mintjams.tools.lang.Cause;

public class Session implements Closeable, Adaptable {

	/** How long a node that died in the middle of a deployment keeps the other nodes from deploying. */
	private static final long DEPLOYMENT_LEASE_TTL_MILLIS = 5 * 60 * 1000L;

	private final javax.jcr.Session fJcrSession;
	private final WorkspaceScriptContext fContext;
	private final Workspace fWorkspace;
	private final ResourceResolver fResourceResolver;
	private final UserManager fUserManager;
	private final AccessControlManager fAccessControlManager;

	public Session(javax.jcr.Session session, WorkspaceScriptContext context) {
		fJcrSession = session;
		fContext = context;
		fResourceResolver = new ResourceResolver(this);
		fWorkspace = new Workspace(this);
		fUserManager = new UserManager(this);
		fAccessControlManager = new AccessControlManager(this);
	}

	public String getUserID() {
		return fJcrSession.getUserID();
	}

	public UserPrincipal getUserPrincipal() {
		return adaptTo(org.mintjams.jcr.Session.class).getUserPrincipal();
	}

	public Collection<GroupPrincipal> getGroups() {
		return adaptTo(org.mintjams.jcr.Session.class).getGroups();
	}

	/** The roles granted to the user of this session (see org.mintjams.jcr.Session#getRoles). */
	public Collection<RolePrincipal> getRoles() {
		return adaptTo(org.mintjams.jcr.Session.class).getRoles();
	}

	public boolean isAdmin() {
		return adaptTo(org.mintjams.jcr.Session.class).isAdmin();
	}

	public boolean isAnonymous() {
		return adaptTo(org.mintjams.jcr.Session.class).isAnonymous();
	}

	public boolean isService() {
		return adaptTo(org.mintjams.jcr.Session.class).isService();
	}

	public boolean isSystem() {
		return adaptTo(org.mintjams.jcr.Session.class).isSystem();
	}

	public Resource getResource(String absPath) throws ResourceException {
		return new ResourceImpl(absPath, this);
	}

	public Resource getResourceByIdentifier(String id) throws ResourceException {
		Node node = null;
		try {
			node = fJcrSession.getNodeByIdentifier(id);
		} catch (ItemNotFoundException ignore) {
			return new UnknownIdentifierResource(id, this);
		} catch (javax.jcr.AccessDeniedException ex) {
			throw (AccessDeniedException) new AccessDeniedException(id).initCause(ex);
		} catch (RuntimeException ex) {
			throw ex;
		} catch (Throwable ex) {
			throw ResourceException.wrap(ex);
		}

		try {
			return new ResourceImpl(node, this);
		} catch (Throwable ex) {
			throw ResourceException.wrap(ex);
		}
	}

	public Resource getRootFolder() throws ResourceException {
		Node node;
		try {
			node = fJcrSession.getRootNode();
		} catch (javax.jcr.AccessDeniedException ex) {
			throw (AccessDeniedException) new AccessDeniedException("/").initCause(ex);
		} catch (RuntimeException ex) {
			throw ex;
		} catch (Throwable ex) {
			throw ResourceException.wrap(ex);
		}

		try {
			return new ResourceImpl(node, this);
		} catch (Throwable ex) {
			throw ResourceException.wrap(ex);
		}
	}

	public void commit() throws ResourceException {
		if (fJcrSession == null) {
			return;
		}

		if (!fJcrSession.isLive()) {
			return;
		}

		try {
			if (fJcrSession.hasPendingChanges()) {
				fJcrSession.save();
			}
		} catch (Throwable ex) {
			throw ResourceException.wrap(ex);
		}
	}

	public void rollback() throws ResourceException {
		if (fJcrSession == null) {
			return;
		}

		if (!fJcrSession.isLive()) {
			return;
		}

		try {
			fJcrSession.refresh(false);
		} catch (Throwable ex) {
			throw ResourceException.wrap(ex);
		}
	}

	public void logout() {
		if (fJcrSession == null) {
			return;
		}

		if (!fJcrSession.isLive()) {
			return;
		}

		fJcrSession.logout();
	}

	@Override
	public void close() throws IOException {
		try {
			logout();
		} catch (Throwable ignore) {}
	}

	public Workspace getWorkspace() {
		return fWorkspace;
	}

	public ResourceResolver getResourceResolver() {
		return fResourceResolver;
	}

	/**
	 * @deprecated
	 */
	public UserManager getUserManager() {
		return fUserManager;
	}

	public IdentityProvider getIdentityProvider() {
		return Adaptables.getAdapter(fJcrSession, IdentityProvider.class);
	}

	public PrincipalProvider getPrincipalProvider() {
		return Adaptables.getAdapter(fJcrSession, PrincipalProvider.class);
	}

	public AccessControlManager getAccessControlManager() {
		return fAccessControlManager;
	}

	public ScriptingContext getContext() {
		return fContext;
	}

	public void deploy() throws ResourceException, IOException {
		// In a cluster every node deploys from the shared directory at
		// startup; the lease serializes them so that two nodes never create
		// or update the same resource concurrently. The second node then
		// finds everything already up to date and walks through unchanged.
		// In standalone mode the lease is granted immediately.
		// A node that is running keeps the lease for as long as the deployment
		// lasts. One that dies in the middle of it keeps the others waiting for
		// the time-to-live, and one whose deployment comes to a standstill (its
		// thread doing nothing at all for ten minutes) gives the lease up, so
		// that the other nodes start all the same.
		ClusterLeaseStore.Lease lease = null;
		ClusterLeaseStore leases = Adaptables.getAdapter(fJcrSession, ClusterLeaseStore.class);
		if (leases != null) {
			lease = leases.lock("content-deployment", DEPLOYMENT_LEASE_TTL_MILLIS);
		}
		try {
			Path jcrPath = CmsService.getWorkspacePath(fContext.getWorkspaceName()).resolve("etc/jcr");
			// The bundled assets shipped in the image seed are applied before
			// the workspace's own folders, so that the workspace's descriptors
			// can refer to what the seed provisions. Outside the container image
			// there is no seed and only the workspace's folders are deployed.
			SeedDeployer seed = SeedDeployer.create(this);
			// Provision identity and access control first so that the node
			// hierarchy, ACLs and principals are already in place before content
			// is imported into them. Importing files into an established,
			// permission-bounded structure keeps the workspace consistent and
			// avoids resolving content against not-yet-known principals.
			try (Provisioner provisioner = new Provisioner(this)) {
				if (seed != null) {
					provisioner.provision(seed.getProvisioningPath());
				}
				provisioner.provision(jcrPath.resolve("provisioning"));
				provisioner.protectUserHomes();
			}
			McpConnections.moveEarlierConnections(fContext.getWorkspaceName());
			WorkspaceUserSessions.moveEarlierSessions(fContext.getWorkspaceName());
			Set<String> seedPaths = Collections.emptySet();
			if (seed != null) {
				seedPaths = seed.deploy();
				// The packages the image bundles come right after its files,
				// in the same lease: an application moved from the seed into
				// a package is removed by the seed and placed again by its
				// package before anyone can use the workspace. A package that
				// fails is logged and never stops the deployment.
				BundledPackageDeployer.create(this).deploy();
			}
			// The workspace's own files are created and updated in one save,
			// like the seed's: one journal transaction, which the search index
			// takes in with one commit. A checked-in file cannot be part of it,
			// as it is checked in again after its own save; those follow one by
			// one.
			DeployProgress progress = new DeployProgress();
			Map<Resource, Path> checkedInUpdates = new LinkedHashMap<>();
			deploy(jcrPath.resolve("deploy"), getRootFolder(), seedPaths, progress, checkedInUpdates);
			commit();
			for (Map.Entry<Resource, Path> e : checkedInUpdates.entrySet()) {
				updateCheckedIn(e.getKey(), e.getValue());
				progress.updated();
			}
			CmsService.getLogger(getClass()).info("Content deployment finished: " + progress.summarize());
		} catch (Throwable ex) {
			try {
				rollback();
			} catch (Throwable ignore) {}
			throw ex;
		} finally {
			if (lease != null) {
				lease.close();
			}
		}
	}

	private void deploy(Path path, Resource resource, Set<String> seedPaths, DeployProgress progress,
			Map<Resource, Path> checkedInUpdates) throws ResourceException, IOException {
		if (!Files.exists(path)) {
			return;
		}

		if (Files.isDirectory(path)) {
			if (!resource.exists()) {
				resource.createFolder();
				progress.created();
			}

			try (Stream<Path> stream = Files.list(path)) {
				stream.forEach(childPath -> {
					try {
						deploy(childPath, resource.getResource(childPath.getFileName().toString()), seedPaths, progress,
								checkedInUpdates);
					} catch (Throwable ex) {
						throw new UncheckedIOException(Cause.create(ex).wrap(IOException.class));
					}
				});
			} catch (UncheckedIOException ex) {
				throw ex.getCause();
			}
			return;
		}

		// A file the seed owns is kept at the seed's content; otherwise a copy
		// in the workspace directory would override the image and bring back
		// files the image has removed.
		if (seedPaths.contains(resource.getPath())) {
			CmsService.getLogger(getClass()).warn("Skip content owned by the bundled assets: " + path.toAbsolutePath().toString());
			progress.skipped();
			return;
		}

		if (!resource.exists()) {
			CmsService.getLogger(getClass()).debug("Create content: " + path.toAbsolutePath().toString());
			resource.createFile();
			resource.write(path);
			progress.created();
		} else {
			if (resource.getLastModified().getTime() < Files.getLastModifiedTime(path).toMillis()) {
				CmsService.getLogger(getClass()).debug("Update content: " + path.toAbsolutePath().toString());
				if (CheckedInResource.of(resource) != null) {
					checkedInUpdates.put(resource, path);
					return;
				}
				resource.write(path);
				resource.setProperty(Property.JCR_LAST_MODIFIED, new java.util.Date(Files.getLastModifiedTime(path).toMillis()));
				progress.updated();
			} else {
				progress.unchanged();
			}
		}
	}

	/**
	 * Updates a checked-in file, or one under a checked-in folder, which is
	 * read-only: the deployment checks it out for the update and checks it in
	 * again, so the deployed content is recorded as a new version and the
	 * file is left as read-only as it was found.
	 */
	private void updateCheckedIn(Resource resource, Path path) throws ResourceException, IOException {
		Resource checkedIn = CheckedInResource.of(resource);
		if (checkedIn != null) {
			checkedIn.checkout();
		}
		resource.write(path);
		resource.setProperty(Property.JCR_LAST_MODIFIED, new java.util.Date(Files.getLastModifiedTime(path).toMillis()));
		commit();
		if (checkedIn != null) {
			checkedIn.checkin();
		}
	}

	/**
	 * Reports content deployment progress periodically. A full deployment
	 * against a networked database can run for minutes, and without these
	 * reports it is indistinguishable from a hung process.
	 */
	private class DeployProgress {
		private static final long REPORT_INTERVAL_MILLIS = 10000L;

		private final long fStarted = System.currentTimeMillis();
		private long fLastReported = fStarted;
		private long fCreated;
		private long fUpdated;
		private long fUnchanged;
		private long fSkipped;

		private void created() {
			fCreated++;
			reportIfStale();
		}

		private void updated() {
			fUpdated++;
			reportIfStale();
		}

		private void unchanged() {
			fUnchanged++;
			reportIfStale();
		}

		private void skipped() {
			fSkipped++;
			reportIfStale();
		}

		private void reportIfStale() {
			if (System.currentTimeMillis() - fLastReported < REPORT_INTERVAL_MILLIS) {
				return;
			}

			fLastReported = System.currentTimeMillis();
			CmsService.getLogger(Session.class).info("Content deployment in progress: " + summarize());
		}

		private String summarize() {
			return fCreated + " created, " + fUpdated + " updated, " + fUnchanged + " unchanged, " + fSkipped + " skipped ("
					+ ((System.currentTimeMillis() - fStarted) / 1000) + " seconds).";
		}
	}

	@SuppressWarnings("unchecked")
	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		if (adapterType.equals(javax.jcr.Session.class) || adapterType.equals(org.mintjams.jcr.Session.class)) {
			return (AdapterType) fJcrSession;
		}

		if (adapterType.equals(WorkspaceScriptContext.class)) {
			return (AdapterType) fContext;
		}

		return null;
	}

}
