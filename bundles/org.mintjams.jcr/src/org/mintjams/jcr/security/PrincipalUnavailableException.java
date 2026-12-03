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

package org.mintjams.jcr.security;

import javax.jcr.RepositoryException;

/**
 * Whether a principal exists cannot be told at the moment: the identity
 * store cannot be read, a principal provider is not running, or a provider
 * failed. This is not {@link PrincipalNotFoundException}, which says that the
 * principal does not exist: a caller that acts on the absence of a principal
 * (removing the access control entries that name it, for one) must leave
 * things as they are when this is thrown, and ask again later.
 */
public class PrincipalUnavailableException extends RepositoryException {

	private static final long serialVersionUID = 1L;

	public PrincipalUnavailableException(String message) {
		super(message);
	}

	public PrincipalUnavailableException(String message, Throwable cause) {
		super(message, cause);
	}

}
