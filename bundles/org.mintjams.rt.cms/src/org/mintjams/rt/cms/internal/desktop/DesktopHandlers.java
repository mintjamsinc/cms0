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

package org.mintjams.rt.cms.internal.desktop;

import java.io.InputStream;
import java.util.Map;
import java.util.regex.Pattern;

import javax.jcr.AccessDeniedException;
import javax.jcr.Node;
import javax.jcr.PathNotFoundException;
import javax.jcr.RepositoryException;
import javax.jcr.Session;

import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.extensions.FolderExtensions;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

/**
 * The handlers of desktop sessions that the Webtop apps declare, in the
 * {@code extensions.desktop} map of their {@code app.yml}:
 *
 * <pre>
 * extensions:
 *   desktop:
 *     office:
 *       title: Microsoft Office
 *       handler: mintjams.office.desktop.OfficeHandler
 * </pre>
 *
 * A handler is named {@code <app relPath>/<name>} ({@code office-desktop/office}),
 * and its class is a source of the workspace ({@code /usr/local/classes}).
 * What the class does is its own; who the desktop app's requests are served
 * as, and for how long, is {@link DesktopServlet}'s.
 *
 * <p>The declarations are read from the apps folder of the Webtop alone, so
 * the classes that run are those of the apps an administrator installed: a
 * descriptor someone keeps elsewhere declares nothing.
 */
public final class DesktopHandlers {

	/** The key under {@code extensions} in {@code app.yml}. */
	public static final String KIND = "desktop";

	/** Where the apps whose declarations count are installed. */
	static final String APPS_PATH = "/usr/share/webtop/apps";

	private static final String DESCRIPTOR_NAME = "app.yml";
	private static final Pattern ID_PATTERN = Pattern.compile("([A-Za-z0-9][A-Za-z0-9._-]*/)+[A-Za-z0-9][A-Za-z0-9_-]*");
	private static final Pattern CLASS_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*");
	private static final int MAX_ID_LENGTH = 255;

	private DesktopHandlers() {}

	/** A declared handler. */
	static final class Handler {
		/** {@code <app relPath>/<name>}. */
		final String id;
		final String app;
		final String name;
		final String title;
		final String className;
		/** The {@code roles} of the app's descriptor, as {@code AppRoles} reads them. */
		final Object roles;

		private Handler(String id, String app, String name, String title, String className, Object roles) {
			this.id = id;
			this.app = app;
			this.name = name;
			this.title = title;
			this.className = className;
			this.roles = roles;
		}
	}

	/** Whether {@code id} has the form {@code <app relPath>/<name>}. */
	static boolean isId(String id) {
		return id != null && id.length() <= MAX_ID_LENGTH && ID_PATTERN.matcher(id).matches() && !id.contains("..");
	}

	/**
	 * The handler named {@code id}, as the session reads its app's descriptor,
	 * or {@code null}: no such app, a descriptor the session cannot read, or
	 * no usable declaration under that name.
	 */
	@SuppressWarnings("unchecked")
	static Handler find(Session session, String id) throws RepositoryException {
		if (!isId(id)) {
			return null;
		}
		int slash = id.lastIndexOf('/');
		String app = id.substring(0, slash);
		String name = id.substring(slash + 1);

		Node descriptorNode;
		try {
			descriptorNode = session.getNode(APPS_PATH + "/" + app + "/" + DESCRIPTOR_NAME);
		} catch (PathNotFoundException | AccessDeniedException ex) {
			return null;
		}
		if (!JCRs.isFile(descriptorNode)) {
			return null;
		}

		Map<String, Object> descriptor;
		try (InputStream in = JCRs.getContentAsStream(descriptorNode)) {
			Object parsed = new Load(LoadSettings.builder().build()).loadFromInputStream(in);
			if (!(parsed instanceof Map)) {
				return null;
			}
			descriptor = (Map<String, Object>) parsed;
		} catch (RepositoryException ex) {
			throw ex;
		} catch (Throwable ex) {
			// A descriptor that cannot be parsed declares nothing.
			return null;
		}

		Object declared = FolderExtensions.declared(descriptor, KIND);
		if (!(declared instanceof Map)) {
			return null;
		}
		Object value = ((Map<String, Object>) declared).get(name);
		if (!(value instanceof Map)) {
			return null;
		}
		Map<String, Object> declaration = (Map<String, Object>) value;
		Object className = declaration.get("handler");
		if (!(className instanceof String) || !CLASS_PATTERN.matcher(((String) className).trim()).matches()) {
			return null;
		}
		Object title = declaration.get("title");
		// The same value the list of apps goes by, so a handler is offered to whom its app is.
		return new Handler(id, app, name, (title instanceof String) ? (String) title : null,
				((String) className).trim(), descriptor.get("roles"));
	}

}
