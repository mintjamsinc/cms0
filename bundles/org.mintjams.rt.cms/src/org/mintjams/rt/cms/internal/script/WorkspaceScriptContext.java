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

package org.mintjams.rt.cms.internal.script;

import java.io.Closeable;
import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import javax.jcr.Credentials;
import javax.jcr.GuestCredentials;
import javax.jcr.RepositoryException;
import javax.script.Bindings;
import javax.script.ScriptContext;
import javax.script.ScriptEngineManager;
import javax.script.SimpleScriptContext;

import org.mintjams.jcr.SessionFamily;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.web.ScriptWriter;
import org.mintjams.script.JSON;
import org.mintjams.script.ScriptingContext;
import org.mintjams.script.YAML;
import org.mintjams.script.resource.ResourceException;
import org.mintjams.script.resource.ResourceResolver;
import org.mintjams.script.resource.Session;
import org.mintjams.script.resource.security.LoginException;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;
import org.mintjams.tools.io.Closer;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.util.ActionContext;

public class WorkspaceScriptContext extends SimpleScriptContext implements ScriptingContext, ActionContext, Closeable, Adaptable {

	private final String fWorkspaceName;
	private final Closer fCloser = Closer.create();
	private Credentials fCredentials;
	private List<Session> fSessionList = new ArrayList<>();
	private SessionFamily fSessionFamily;

	public WorkspaceScriptContext(String workspaceName) {
		fWorkspaceName = workspaceName;
		setAttribute("context", this);
		Writer out = new ScriptWriter(this);
		setWriter(out);
		setAttribute("out", out);
	}

	public String getWorkspaceName() {
		return fWorkspaceName;
	}

	public void setCredentials(Credentials credentials) {
		fCredentials = credentials;
	}

	/**
	 * The family the context's repository sessions join (see
	 * {@link SessionFamily}): the one given by {@link #setSessionFamily}, or
	 * else the one current on the thread when first asked for, which then
	 * stays the context's whatever thread it moves to.
	 */
	public synchronized SessionFamily getSessionFamily() {
		if (fSessionFamily == null) {
			fSessionFamily = SessionFamily.current();
		}
		return fSessionFamily;
	}

	/**
	 * Makes the context's sessions join {@code family}: for a context opened
	 * by work that holds sessions of its own, so that its sessions count as
	 * that work's next ones.
	 */
	public synchronized void setSessionFamily(SessionFamily family) {
		fSessionFamily = family;
	}

	public void setResourcePath(String path) {
		setAttribute("resourcePath", path);
	}

	public String getResourcePath() {
		return (String) getAttribute("resourcePath");
	}

	public ScriptEngineManager getScriptEngineManager() {
		return Scripts.getScriptEngineManager(this);
	}

	private Credentials getCredentials() {
		if (fCredentials == null) {
			return new GuestCredentials();
		}
		return fCredentials;
	}

	public Session getSession() throws ResourceException {
		if (fSessionList.isEmpty()) {
			switchSession(getCredentials());
		}
		return fSessionList.get(0);
	}

	@Deprecated
	public Session getRepositorySession() throws ResourceException {
		return getSession();
	}

	/**
	 * Logs in with the credentials and makes the new session the context's
	 * current one ({@link #getSession()}), on top of the sessions the context
	 * already holds. Those stay open, with their unsaved changes and the
	 * resources taken from them; closing the returned session makes the one
	 * below it current again. Sessions still open when the context closes
	 * are closed with it.
	 *
	 * <p>The new session is the next of the context's family (see
	 * {@link SessionFamily}): one deeper than the deepest it holds.
	 */
	public Session switchSession(Credentials credentials) throws ResourceException {
		try {
			fSessionList.add(0, fCloser.register(new SessionImpl(getJcrSession(credentials), this)));
		} catch (Throwable ex) {
			throw LoginException.wrap(ex);
		}
		return fSessionList.get(0);
	}

	public ResourceResolver getResourceResolver() throws ResourceException {
		return getSession().getResourceResolver();
	}

	private javax.jcr.Session getJcrSession(Credentials credentials) throws RepositoryException {
		javax.jcr.Session jcrSession = getSessionFamily()
				.run(() -> CmsService.getRepository().login(credentials, getWorkspaceName()));
		fCloser.add(new Closeable() {
			@Override
			public void close() throws IOException {
				for (int scope : new int[] { ENGINE_SCOPE, GLOBAL_SCOPE }) {
					Bindings bindings = getBindings(scope);
					if (bindings == null) {
						continue;
					}

					for (Object e : bindings.values()) {
						if (e instanceof Closeable && !this.equals(e)) {
							try {
								((Closeable) e).close();
							} catch (Throwable ignore) {}
						}
					}

					bindings.clear();
				}
			}
		});
		fCloser.add(new Closeable() {
			@Override
			public void close() throws IOException {
				if (jcrSession.isLive()) {
					jcrSession.logout();
				}
			}
		});
		return jcrSession;
	}

	public List<String> getAttributeNames() {
		Bindings bindings = super.getBindings(ENGINE_SCOPE);
		if (bindings == null) {
			return List.of();
		}
		return bindings.keySet().stream().map(Object::toString).collect(Collectors.toList());
	}

	public boolean hasAttribute(String name) {
		Bindings bindings = super.getBindings(ENGINE_SCOPE);
		if (bindings == null) {
			return false;
		}
		return bindings.containsKey(name);
	}

	public Map<String, Object> getAttributes() {
		Bindings bindings = super.getBindings(ENGINE_SCOPE);
		if (bindings == null) {
			return Map.of();
		}
		return bindings.entrySet().stream().collect(Collectors.toMap(e -> e.getKey().toString(), Map.Entry::getValue));
	}

	@Override
	public void setAttribute(String name, Object value) {
		super.setAttribute(name, value, ScriptContext.ENGINE_SCOPE);
	}

	@Override
	public Object removeAttribute(String name) {
		return super.removeAttribute(name, ScriptContext.ENGINE_SCOPE);
	}

	@Override
	public void close() throws IOException {
		fCloser.close();
	}

	@SuppressWarnings("unchecked")
	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		if (adapterType.equals(javax.jcr.Session.class)) {
			try {
				return Adaptables.getAdapter(getSession(), adapterType);
			} catch (ResourceException ex) {
				throw Cause.create(ex).wrap(IllegalStateException.class);
			}
		}

		if (adapterType.equals(Credentials.class)) {
			return (AdapterType) fCredentials;
		}

		if (adapterType.equals(JSON.class)) {
			return (AdapterType) getAttribute(JSON.class.getSimpleName());
		}

		if (adapterType.equals(YAML.class)) {
			return (AdapterType) getAttribute(YAML.class.getSimpleName());
		}

		return null;
	}

	private class SessionImpl extends Session {
		public SessionImpl(javax.jcr.Session session, WorkspaceScriptContext context) {
			super(session, context);
			setAttribute("repositorySession", this);
		}

		@Override
		public void close() throws IOException {
			super.close();
			fCloser.remove(this);
			fSessionList.remove(this);
			if (!fSessionList.isEmpty()) {
				setAttribute("repositorySession", fSessionList.get(0));
			} else {
				removeAttribute("repositorySession");
			}
		}
	}

}
