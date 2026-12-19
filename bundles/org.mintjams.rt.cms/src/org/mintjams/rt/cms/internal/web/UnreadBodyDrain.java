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

package org.mintjams.rt.cms.internal.web;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;

import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.servlet.whiteboard.Preprocessor;

/**
 * Reads what is left of a request body once the servlet has answered, so that
 * the answer reaches the client.
 *
 * <p>A servlet may answer without reading the body: a refusal (401, 403, 413,
 * 503), or a script that never looks at what was posted. The server then closes
 * the connection with the rest of the body still unread, and closing a socket
 * that has unread input resets the connection. A client that is still sending
 * (a browser, unlike a client that waits for {@code 100 Continue}) sees the
 * reset instead of the answer, and reports a network error.</p>
 *
 * <p>This preprocessor runs around every request. After the servlet returns,
 * and before the server completes the response, it reads and discards the rest
 * of the body, at most {@link #MAX_DRAIN_BYTES}. A body that declares a larger
 * length is left alone, as is a request the servlet put into asynchronous mode
 * (the servlet still owns its input) and a request without a body.</p>
 */
@Component(service = Preprocessor.class)
public class UnreadBodyDrain implements Preprocessor {

	/**
	 * The most that is read and discarded per request: twice the largest body
	 * the CMS accepts (16 MB), so that a body somewhat over a limit still gets
	 * its answer.
	 */
	static final long MAX_DRAIN_BYTES = 32L * 1024 * 1024;

	@Override
	public void init(FilterConfig filterConfig) throws ServletException {}

	@Override
	public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
			throws IOException, ServletException {
		try {
			chain.doFilter(request, response);
		} finally {
			drain(request);
		}
	}

	@Override
	public void destroy() {}

	static void drain(ServletRequest request) {
		try {
			if (request.isAsyncStarted()) {
				return;
			}
			long length = request.getContentLengthLong();
			if (length == 0 || length > MAX_DRAIN_BYTES) {
				return;
			}
			if (length < 0 && !(request instanceof HttpServletRequest
					&& ((HttpServletRequest) request).getHeader("Transfer-Encoding") != null)) {
				return;
			}

			long total = 0;
			InputStream in;
			try {
				in = request.getInputStream();
			} catch (IllegalStateException ex) {
				// The servlet read the body as characters.
				Reader reader = request.getReader();
				char[] chars = new char[8192];
				int n;
				while ((n = reader.read(chars)) != -1) {
					total += n;
					if (total > MAX_DRAIN_BYTES) {
						return;
					}
				}
				return;
			}
			byte[] bytes = new byte[8192];
			int n;
			while ((n = in.read(bytes)) != -1) {
				total += n;
				if (total > MAX_DRAIN_BYTES) {
					return;
				}
			}
		} catch (IOException | RuntimeException ignore) {
			// The client went away or the body is broken: the server closes the connection.
		}
	}

}
