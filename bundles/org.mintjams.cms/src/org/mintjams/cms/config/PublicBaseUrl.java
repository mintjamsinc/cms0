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

package org.mintjams.cms.config;

/**
 * The URL users open the CMS at, e.g. {@code https://cms.example.org}: the
 * framework property {@value #PROPERTY}. The sign-in (SAML) addresses, the
 * callbacks of linked accounts and the local services are built from it.
 */
public final class PublicBaseUrl {

	/** The framework property (a line of {@code config.properties}). */
	public static final String PROPERTY = "org.mintjams.cms.publicBaseUrl";

	private PublicBaseUrl() {}

	/** The configured URL without a trailing slash, or {@code null} when it is not set. */
	public static String get() {
		String value = FrameworkProperties.get(PROPERTY);
		if (value == null) {
			return null;
		}
		value = value.replaceAll("/+$", "");
		return value.isEmpty() ? null : value;
	}

}
