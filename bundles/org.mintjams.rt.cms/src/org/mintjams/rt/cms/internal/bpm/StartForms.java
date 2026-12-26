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

package org.mintjams.rt.cms.internal.bpm;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.jcr.AccessDeniedException;
import javax.jcr.RepositoryException;
import javax.jcr.Session;

/**
 * The start form of a process as the place that says who may start it: a person
 * who may not read the form is not offered the process and cannot start it.
 */
public final class StartForms {

	/** The same prefix the Tasks app resolves: {@code cms:/path}, {@code cms://path}, {@code cms:///path}. */
	private static final Pattern CMS_PREFIX = Pattern.compile("^cms:/{1,3}", Pattern.CASE_INSENSITIVE);

	private StartForms() {}

	/**
	 * Fails when the session may not read the form. A form that does not exist,
	 * and a key that names no form in the repository, pass: nobody was denied
	 * anything there, and opening the form reports the mistake.
	 *
	 * @throws AccessDeniedException when access to the form is denied
	 */
	public static void checkReadable(Session session, String formKey) throws RepositoryException {
		String path = pathOf(formKey);
		if (path != null) {
			// Throws AccessDeniedException for a node the session may not read.
			session.nodeExists(path);
		}
	}

	/** The repository path of a form key, without its query string; null when it is not a {@code cms:} key. */
	static String pathOf(String formKey) {
		if (formKey == null) {
			return null;
		}
		int q = formKey.indexOf('?');
		String key = ((q < 0) ? formKey : formKey.substring(0, q)).replace("\uFEFF", "").strip();
		Matcher m = CMS_PREFIX.matcher(key);
		return m.find() ? "/" + key.substring(m.end()) : null;
	}

}
