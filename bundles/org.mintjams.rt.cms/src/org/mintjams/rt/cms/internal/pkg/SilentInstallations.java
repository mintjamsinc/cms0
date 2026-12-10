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

package org.mintjams.rt.cms.internal.pkg;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.RepositoryException;
import javax.jcr.Session;

import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

/**
 * The files that silent installations placed ({@link InstalledPackage#isSilent()}),
 * read from the installation records with the session of whoever asks.
 *
 * <p>The records are read straight from the repository, never through the
 * search index: an installation is known the moment it is committed.</p>
 */
public final class SilentInstallations {

	private SilentInstallations() {}

	/**
	 * The repository paths of every file that a silent installation placed in
	 * the session's workspace. A record that cannot be read or parsed counts
	 * as not silent.
	 */
	public static Set<String> placedFiles(Session session) throws RepositoryException {
		Set<String> paths = new HashSet<>();
		if (!session.nodeExists(PackageRecords.ROOT)) {
			return paths;
		}
		for (NodeIterator i = session.getNode(PackageRecords.ROOT).getNodes(); i.hasNext();) {
			Node folder = i.nextNode();
			String install = readText(folder, PackageRecords.INSTALL_FILE);
			if (install == null || !isSilent(install)) {
				continue;
			}
			String files = readText(folder, PackageRecords.FILES_FILE);
			if (files == null) {
				continue;
			}
			try {
				paths.addAll(PackageRecords.parseManifest(files, folder.getPath() + "/" + PackageRecords.FILES_FILE).keySet());
			} catch (IOException ex) {
				// Not a record this can read; its apps are announced as usual.
			}
		}
		return paths;
	}

	private static boolean isSilent(String install) {
		try {
			Object document = new Load(LoadSettings.builder().build()).loadFromString(install);
			return (document instanceof Map) && Boolean.TRUE.equals(((Map<?, ?>) document).get("silent"));
		} catch (RuntimeException ex) {
			return false;
		}
	}

	private static String readText(Node folder, String name) throws RepositoryException {
		if (!folder.hasNode(name)) {
			return null;
		}
		Node file = folder.getNode(name);
		if (!file.hasNode("jcr:content") || !file.getNode("jcr:content").hasProperty("jcr:data")) {
			return null;
		}
		try (InputStream in = file.getNode("jcr:content").getProperty("jcr:data").getBinary().getStream()) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException ex) {
			return null;
		}
	}

}
