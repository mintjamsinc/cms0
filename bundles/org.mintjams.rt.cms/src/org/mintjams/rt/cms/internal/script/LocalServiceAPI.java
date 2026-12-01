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

package org.mintjams.rt.cms.internal.script;

import org.mintjams.rt.cms.internal.localservice.LocalServices;
import org.mintjams.script.ScriptingContext;

/**
 * The local services of this node for application code: where a service
 * listens here, for a script that talks to it on the loopback interface
 * itself (the Video Call app asks its relay for credentials this way). See
 * {@code documents/local-services.md}.
 */
public class LocalServiceAPI {

	public LocalServiceAPI(WorkspaceScriptContext context) {
	}

	public static LocalServiceAPI get(ScriptingContext context) {
		return (LocalServiceAPI) context.getAttribute(LocalServiceAPI.class.getSimpleName());
	}

	/**
	 * Returns where the service listens on this node, {@code http://host:port}
	 * (no trailing slash): the declared address, or the node's own one from the
	 * administrator's settings. Null when no such service is declared, or it
	 * is not enabled on this node.
	 */
	public String getUrl(String name) {
		LocalServices.Service service = LocalServices.get().getService(name);
		return (service == null) ? null : "http://" + service.getAuthority();
	}

	/**
	 * Returns whether the service is declared and enabled on this node.
	 */
	public boolean isEnabled(String name) {
		return LocalServices.get().getService(name) != null;
	}
}
