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

package org.mintjams.rt.cms.internal.web;

import jakarta.servlet.http.HttpServletResponse;

import org.mintjams.rt.cms.internal.dataset.Datasets;
import org.mintjams.tools.util.Action;
import org.mintjams.tools.util.ActionChain;
import org.mintjams.tools.util.ActionContext;
import org.mintjams.tools.util.ActionException;

public class CheckProtectedAction implements Action {

	public void doAction(ActionContext context, ActionChain chain) throws ActionException {
		String resourcePath = Webs.getResourcePath(context);

		// /WEB-INF is a reserved folder name, and must never be served.
		// This is a security measure to prevent accidental exposure of sensitive configuration files.
		if (resourcePath.endsWith("/WEB-INF") || 
				resourcePath.indexOf("/WEB-INF/") != -1) {
			Webs.getResponse(context).setStatus(HttpServletResponse.SC_NOT_FOUND);
			return;
		}

		// Per-folder descriptors (rendering, dataset) are configuration, not
		// content, and must never be served. Protection is keyed on these
		// reserved names only, deliberately NOT on a "leading dot" rule, so
		// dot-prefixed paths such as /.well-known/ (ACME / Let's Encrypt) remain
		// publicly served.
		int p = resourcePath.lastIndexOf('/');
		String lastSegment = (p == -1) ? resourcePath : resourcePath.substring(p + 1);
		if (lastSegment.equals(Webs.WEB_DESCRIPTOR_NAME) || lastSegment.equals(Datasets.DESCRIPTOR_NAME)) {
			Webs.getResponse(context).setStatus(HttpServletResponse.SC_NOT_FOUND);
			return;
		}

		chain.doAction(context);
	}

}
