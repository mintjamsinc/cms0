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

package org.mintjams.rt.cms.internal.bpm;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.PathNotFoundException;
import javax.jcr.Property;
import javax.jcr.RepositoryException;
import javax.jcr.Session;

import org.operaton.bpm.engine.ProcessEngine;
import org.operaton.bpm.engine.RepositoryService;
import org.operaton.bpm.engine.repository.Deployment;
import org.mintjams.jcr.nodetype.NodeType;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.bpm.event.BpmEventDispatcher;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;
import org.mintjams.tools.collections.AdaptableMap;
import org.mintjams.tools.io.Closer;
import org.mintjams.tools.io.IOs;
import org.mintjams.tools.osgi.Registration;
import org.osgi.service.event.Event;
import org.osgi.service.event.EventConstants;
import org.osgi.service.event.EventHandler;

public class WorkspaceProcessEngineProvider implements Closeable {

	private final WorkspaceProcessEngineProviderConfiguration fConfig;
	private final Closer fCloser = Closer.create();
	private ProcessEngine fProcessEngine;

	public WorkspaceProcessEngineProvider(String workspaceName) {
		fConfig = new WorkspaceProcessEngineProviderConfiguration(workspaceName);
	}

	public synchronized void open() throws IOException, RepositoryException {
		fConfig.load();

		if (!fConfig.isEnabled()) {
			CmsService.getLogger(getClass())
					.info("The process engine is disabled for the workspace: " + getWorkspaceName());
			return;
		}

		fProcessEngine = fConfig.createProcessEngine();
		fCloser.add(new Closeable() {
			@Override
			public void close() throws IOException {
				try {
					fProcessEngine.close();
				} catch (Throwable ignore) {}
			}
		});

		Deployer deployer = fCloser.register(new Deployer());
		deployer.open();
	}

	@Override
	public synchronized void close() throws IOException {
		fCloser.close();
	}

	public String getWorkspaceName() {
		return fConfig.getWorkspaceName();
	}

	/**
	 * Returns whether the process engine is switched on for this workspace
	 * ({@code bpm.yml#enabled}). Together with {@link #isAvailable()} this
	 * distinguishes a deliberately disabled engine (a normal configuration
	 * choice) from one that is enabled but failed to start (an operational
	 * problem).
	 */
	public boolean isEnabled() {
		return fConfig.isEnabled();
	}

	/**
	 * Returns whether the process engine is running for this workspace. The
	 * engine may be absent because it is disabled ({@code bpm.yml#enabled})
	 * or because it failed to start.
	 */
	public boolean isAvailable() {
		return fProcessEngine != null;
	}

	public ProcessEngine getProcessEngine() {
		if (fProcessEngine == null) {
			throw new IllegalStateException("The process engine is not available for the workspace: " + getWorkspaceName());
		}
		return fProcessEngine;
	}

	private void deploy(Node item) throws IOException, RepositoryException {
		if (item.getPrimaryNodeType().getName().equals(NodeType.NT_FILE_NAME)) {
			String itemPath = item.getPath();
			RepositoryService repositoryService = getProcessEngine().getRepositoryService();

			// Whether a file is deployed again is decided by its content, not by
			// jcr:lastModified: copying or re-saving a file moves the date without
			// changing the process, and each deployment adds a definition version.
			// The engine compares the bytes with the latest deployment of the same name
			// and, when they are equal, returns that deployment instead of a new one.
			List<Deployment> existing = repositoryService.createDeploymentQuery()
					.deploymentName(itemPath)
					.orderByDeploymentTime().desc()
					.listPage(0, 1);

			Deployment deployment;
			try (InputStream in = new BufferedInputStream(item.getNode(Node.JCR_CONTENT).getProperty(Property.JCR_DATA).getBinary().getStream())) {
				deployment = repositoryService.createDeployment()
						.name(itemPath)
						.enableDuplicateFiltering(false)
						.addInputStream(itemPath, in)
						.deploy();
			}
			if (!existing.isEmpty() && existing.get(0).getId().equals(deployment.getId())) {
				return;
			}

			CmsService.postEvent(BpmEventDispatcher.topic(BpmEventDispatcher.TYPE_DEPLOYMENT, BpmEventDispatcher.ACTION_DEPLOYED), AdaptableMap.<String, Object>newBuilder()
					.put("path", itemPath)
					.put("type", item.getPrimaryNodeType().getName())
					.put("workspace", getWorkspaceName())
					.build());
			return;
		}

		if (item.getPrimaryNodeType().getName().equals(NodeType.NT_FOLDER_NAME)) {
			NodeIterator i = item.getNodes();
			while (i.hasNext()) {
				Node child = i.nextNode();
				String childPath = child.getPath();
				// One file that fails to deploy must not keep the files after it from
				// being deployed, and only the failing file is named in the log.
				try {
					deploy(child);
				} catch (Throwable ex) {
					CmsService.getLogger(getClass()).error("Failed to deploy the process file: " + childPath, ex);
				}
			}
			return;
		}
	}

	private void undeploy(String itemPath, Event event) throws IOException, RepositoryException {
		String nodeType = event.getProperty("type").toString();

		if (nodeType.equals(NodeType.NT_FILE_NAME)) {
			RepositoryService repositoryService = getProcessEngine().getRepositoryService();
			for (Deployment deployment : repositoryService.createDeploymentQuery().deploymentName(itemPath).list()) {
				repositoryService.deleteDeployment(deployment.getId());

				CmsService.postEvent(BpmEventDispatcher.topic(BpmEventDispatcher.TYPE_DEPLOYMENT, BpmEventDispatcher.ACTION_UNDEPLOYED), AdaptableMap.<String, Object>newBuilder()
						.put("path", itemPath)
						.put("type", nodeType)
						.put("workspace", getWorkspaceName())
						.build());
			}
			return;
		}

		if (nodeType.equals(NodeType.NT_FOLDER_NAME)) {
			RepositoryService repositoryService = getProcessEngine().getRepositoryService();
			for (Deployment deployment : repositoryService.createDeploymentQuery().deploymentNameLike(itemPath + "/%").list()) {
				repositoryService.deleteDeployment(deployment.getId());

				CmsService.postEvent(BpmEventDispatcher.topic(BpmEventDispatcher.TYPE_DEPLOYMENT, BpmEventDispatcher.ACTION_UNDEPLOYED), AdaptableMap.<String, Object>newBuilder()
						.put("path", deployment.getName())
						.put("type", NodeType.NT_FILE_NAME)
						.put("workspace", getWorkspaceName())
						.build());
			}
			return;
		}
	}

	/**
	 * An instance is opened once and closed once: after {@link #close()} it
	 * stays closed, and the next start creates a new instance. Do not open
	 * it again.
	 */
	private class Deployer implements EventHandler, Closeable {
		private Thread fThread;
		private boolean fCloseRequested;
		private final List<Event> fEvents = new ArrayList<>();
		private final List<String> fPaths = new ArrayList<>();
		private Registration<EventHandler> fEventHandlerRegistration;

		private Deployer() {
			fPaths.add("/etc/bpm/processes");
			fPaths.add("/content/WEB-INF/processes");
		}

		@Override
		public void handleEvent(Event event) {
			synchronized (fEvents) {
				fEvents.add(event);
				fEvents.notifyAll();
			}
		}

		private Deployer open() throws IOException, RepositoryException {
			if (fThread != null) {
				return this;
			}

			Session session = null;
			try {
				session = CmsService.getRepository().login(new CmsServiceCredentials(), getWorkspaceName());
				for (String e : fPaths) {
					try {
						deploy(session.getNode(e));
					} catch (PathNotFoundException ignore) {
						// Ignore if the path does not exist
					} catch (Throwable ex) {
						CmsService.getLogger(getClass()).error("Failed to deploy items under " + e, ex);
					}
				}
			} finally {
				try {
					session.logout();
				} catch (Throwable ignore) {}
			}

			fThread = new Thread(new Task());
			fThread.setDaemon(true);
			fThread.start();

			fEventHandlerRegistration = fCloser.register(Registration.newBuilder(EventHandler.class)
					.setService(this)
					.setProperty(EventConstants.EVENT_TOPIC, new String[] { Node.class.getName().replace(".", "/") + "/*" })
					.setProperty(EventConstants.EVENT_FILTER, "(workspace=" + getWorkspaceName() + ")")
					.setBundleContext(CmsService.getDefault().getBundleContext())
					.build());

			return this;
		}

		@Override
		public void close() throws IOException {
			if (fCloseRequested) {
				return;
			}

			fCloseRequested = true;
			IOs.closeQuietly(fEventHandlerRegistration);
			synchronized (fEvents) {
				fEvents.notifyAll();
			}
			try {
				fThread.interrupt();
				fThread.join(10000);
			} catch (InterruptedException ignore) {}
			fThread = null;
		}

		private class Task implements Runnable {
			@Override
			public void run() {
				while (!fCloseRequested) {
					if (Thread.interrupted()) {
						fCloseRequested = true;
						break;
					}
					Event event;
					synchronized (fEvents) {
						if (fEvents.isEmpty()) {
							try {
								fEvents.wait();
							} catch (InterruptedException ignore) {}
							continue;
						}

						event = fEvents.remove(0);
						if (Thread.interrupted()) {
							fCloseRequested = true;
							break;
						}
					}

					try {
						String topic = event.getTopic();
						if (topic.endsWith("/ADDED") || topic.endsWith("/CHANGED") || topic.endsWith("/MOVED")) {
							if (topic.endsWith("/MOVED")) {
								String srcPath = event.getProperty("source_path").toString();
								if (pathMatches(srcPath)) {
									undeploy(srcPath, event);
								}
							}

							String path = event.getProperty("path").toString();
							if (!pathMatches(path)) {
								continue;
							}

							String type = event.getProperty("type").toString();
							// A moved folder is reported alone, not file by file, so the files
							// under it are deployed from here or not at all.
							boolean movedFolder = topic.endsWith("/MOVED") && type.equals(NodeType.NT_FOLDER_NAME);
							if (!type.equals(NodeType.NT_FILE_NAME) && !movedFolder) {
								continue;
							}
							if (movedFolder) {
								CmsService.getLogger(getClass()).info("Deploying the process files under the moved folder: " + path
										+ " (moved from " + event.getProperty("source_path") + ")");
							}

							Session session = null;
							try {
								session = CmsService.getRepository().login(new CmsServiceCredentials(), getWorkspaceName());
								deploy(session.getNodeByIdentifier(event.getProperty("identifier").toString()));
							} finally {
								try {
									session.logout();
								} catch (Throwable ignore) {}
							}
						} else if (topic.endsWith("/REMOVED")) {
							String path = event.getProperty("path").toString();
							if (!pathMatches(path)) {
								continue;
							}

							undeploy(path, event);
						}
					} catch (Throwable ex) {
						CmsService.getLogger(getClass()).error("An error occurred while processing the event: " + event, ex);
					}
				}
			}

			private boolean pathMatches(String path) {
				for (String e : fPaths) {
					if (path.startsWith(e + "/")) {
						return true;
					}
				}
				return false;
			}
		}
	}

}
