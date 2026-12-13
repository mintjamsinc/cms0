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

import org.mintjams.rt.cms.internal.script.WorkspaceScriptContext;
import org.mintjams.rt.cms.internal.security.ServiceUserCredentials;
import org.mintjams.script.ScriptingContext;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;

public class SessionAPI implements Adaptable {

	private WorkspaceScriptContext fContext;

	public SessionAPI(WorkspaceScriptContext context) {
		fContext = context;
	}

	public static SessionAPI get(ScriptingContext context) {
		return (SessionAPI) context.getAttribute(SessionAPI.class.getSimpleName());
	}

	/**
	 * Opens a session as the service user and makes it the context's session
	 * until it is closed: code that asks the context for its session
	 * ({@code context.session}, the script APIs) acts as that user meanwhile.
	 * The session it replaces stays open, with its unsaved changes, and is the
	 * context's session again once the returned one is closed; calls may be
	 * nested. Close the returned session when done, for one with
	 * {@code withCloseable}.
	 */
	public Session switchUser(String userId) throws ResourceException {
		return fContext.switchSession(new ServiceUserCredentials(userId));
	}

	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		return Adaptables.getAdapter(fContext, adapterType);
	}

}
