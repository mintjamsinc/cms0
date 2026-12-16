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

package org.mintjams.rt.cms.internal.cms.event;

import java.io.Closeable;
import java.io.IOException;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.jcr.Node;

import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.tools.io.Closer;
import org.mintjams.tools.osgi.BundleLocalization;
import org.mintjams.tools.osgi.Registration;
import org.osgi.framework.Constants;
import org.osgi.service.event.Event;
import org.osgi.service.event.EventConstants;
import org.osgi.service.event.EventHandler;

public class WorkspaceCmsEventManager implements Closeable {

	private final String fWorkspaceName;
	private final Closer fCloser = Closer.create();
	/** Handlers that see the events of this workspace only. */
	private final CopyOnWriteArrayList<CmsEventHandler> fEventHandlers = new CopyOnWriteArrayList<>();
	/** Handlers that see the events of every workspace (the workspace list). */
	private final CopyOnWriteArrayList<CmsEventHandler> fAllWorkspaceHandlers = new CopyOnWriteArrayList<>();

	private final EventHandler fEventHandler = new EventHandler() {
		@Override
		public void handleEvent(Event event) {
			CmsEvent cmsEvent = new OSGiCmsEvent(event);
			if (fWorkspaceName.equals(cmsEvent.getWorkspaceName())) {
				for (CmsEventHandler handler : fEventHandlers) {
					deliver(handler, cmsEvent);
				}
			}
			for (CmsEventHandler handler : fAllWorkspaceHandlers) {
				deliver(handler, cmsEvent);
			}
		}
	};

	public WorkspaceCmsEventManager(String workspaceName) {
		fWorkspaceName = workspaceName;
	}

	public String getWorkspaceName() {
		return fWorkspaceName;
	}

	/**
	 * Adds a handler for the events of this workspace. It is called on the
	 * EventAdmin thread, one handler after another, so it must return at once:
	 * work that reads the repository belongs on another thread.
	 */
	public void addEventHandler(CmsEventHandler handler) {
		fEventHandlers.addIfAbsent(handler);
	}

	/**
	 * Adds a handler that also sees the events of the other workspaces: the
	 * settings signal of any workspace, and node events wherever they happen.
	 * Only something about the workspaces themselves needs this.
	 */
	public void addEventHandlerForAllWorkspaces(CmsEventHandler handler) {
		fAllWorkspaceHandlers.addIfAbsent(handler);
	}

	public void removeEventHandler(CmsEventHandler handler) {
		fEventHandlers.remove(handler);
		fAllWorkspaceHandlers.remove(handler);
	}

	private void deliver(CmsEventHandler handler, CmsEvent event) {
		try {
			handler.handleEvent(event);
		} catch (Throwable ex) {
			// One handler must not keep the event from the others.
			CmsService.getLogger(getClass()).debug("An event handler failed in workspace: " + fWorkspaceName, ex);
		}
	}

	public void open() {
		// JCR node-change events, plus the cluster-wide workspace-settings signal.
		// Both reach every workspace's manager: the settings signal carries no
		// path, only the affected workspace name, and the operations records a
		// workspace list reflects (desired and reported states) are node events
		// of the system workspace. So any connected desktop, whichever workspace
		// it is bound to, can refresh its workspace switcher and dashboard via
		// the workspaceChanged subscription. The manager passes on to its
		// ordinary handlers only the events of its own workspace; the handlers
		// added for all workspaces see the rest.
		Registration.Builder<EventHandler> builder = Registration.newBuilder(EventHandler.class)
				.setService(fEventHandler)
				.setProperty(EventConstants.EVENT_TOPIC, new String[] {
						Node.class.getName().replace(".", "/") + "/*",
						CmsService.TOPIC_WORKSPACE_SETTINGS_CHANGED })
				.setProperty(Constants.SERVICE_DESCRIPTION, "CMS Event Manager for workspace: " + fWorkspaceName)
				.setProperty(Constants.SERVICE_VENDOR, BundleLocalization.create(CmsService.getDefault().getBundle()).getVendor())
				.setBundleContext(CmsService.getDefault().getBundleContext());
		fCloser.add(builder.build());
	}

	@Override
	public void close() throws IOException {
		fCloser.close();
	}

}
