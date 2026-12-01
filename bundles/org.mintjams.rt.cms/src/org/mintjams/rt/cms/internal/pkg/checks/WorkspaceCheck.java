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


package org.mintjams.rt.cms.internal.pkg.checks;

import java.util.List;

import org.mintjams.rt.cms.internal.pkg.Finding;
import org.mintjams.rt.cms.internal.pkg.InspectionContext;
import org.mintjams.rt.cms.internal.pkg.PackageCheck;
import org.mintjams.rt.cms.internal.pkg.PackageManifest;

/**
 * A package that states {@code requires.workspace: system} is installed into
 * the system workspace only: what it carries serves the whole instance (a
 * local service every node runs, say), so a copy in another workspace would
 * be a second one. Any other workspace refuses it, an upgrade or a
 * reinstallation included.
 */
public final class WorkspaceCheck implements PackageCheck {

	@Override
	public String getId() {
		return "workspace";
	}

	@Override
	public void check(InspectionContext context, List<Finding> findings) {
		PackageManifest manifest = context.getManifest();
		if (manifest == null || !manifest.isSystemWorkspaceOnly()) {
			return;
		}
		String workspace = context.getWorkspaceName();
		if (!PackageManifest.WORKSPACE_SYSTEM.equals(workspace)) {
			findings.add(Finding.error("workspace.systemOnly",
					"The package is for the " + PackageManifest.WORKSPACE_SYSTEM
							+ " workspace only; this workspace is " + workspace
							+ ". Switch to the " + PackageManifest.WORKSPACE_SYSTEM
							+ " workspace and install it there."));
		}
	}

}
