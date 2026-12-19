/*
 * Copyright (c) 2024 MintJams Inc.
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

package org.mintjams.idp.internal.servlet;

import java.io.IOException;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.mintjams.idp.internal.Activator;
import org.mintjams.idp.internal.IdpConfiguration;
import org.mintjams.idp.internal.model.AuthnRequest;
import org.mintjams.idp.internal.model.IdpUser;
import org.mintjams.idp.internal.saml.AuthnRequestParser;
import org.mintjams.idp.internal.saml.SamlResponseBuilder;
import org.mintjams.tools.lang.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * SAML 2.0 SSO endpoint at {@code /idp/sso}.
 *
 * <p>Handles the SAML authentication flow:</p>
 * <ol>
 *   <li>Receives AuthnRequest from SP (via HTTP-Redirect or HTTP-POST binding)</li>
 *   <li>If user is not logged in, redirects to login form</li>
 *   <li>If user is logged in, builds signed SAMLResponse and posts it back to SP</li>
 * </ol>
 */
public class SsoServlet extends HttpServlet {

	private static final long serialVersionUID = 1L;
	private static final Logger log = LoggerFactory.getLogger(SsoServlet.class);

	/**
	 * Handles HTTP-Redirect binding (SP sends AuthnRequest as query parameter).
	 */
	@Override
	protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
		String samlRequest = request.getParameter("SAMLRequest");
		String relayState = request.getParameter("RelayState");

		if (samlRequest == null || samlRequest.isEmpty()) {
			response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Missing SAMLRequest parameter");
			return;
		}

		// Check if this is a re-entry after login with a different original binding
		String binding = request.getParameter("binding");
		if ("POST".equals(binding)) {
			processSsoRequest(request, response, samlRequest, relayState, "POST");
		} else {
			processSsoRequest(request, response, samlRequest, relayState, "REDIRECT");
		}
	}

	/**
	 * Handles HTTP-POST binding (SP sends AuthnRequest as form field).
	 */
	@Override
	protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
		String samlRequest = request.getParameter("SAMLRequest");
		String relayState = request.getParameter("RelayState");

		if (samlRequest == null || samlRequest.isEmpty()) {
			response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Missing SAMLRequest parameter");
			return;
		}

		processSsoRequest(request, response, samlRequest, relayState, "POST");
	}

	private void processSsoRequest(HttpServletRequest request, HttpServletResponse response,
			String samlRequest, String relayState, String binding) throws IOException {
		IdpConfiguration config = Activator.getDefault().getConfiguration();

		try {
			// Parse the AuthnRequest
			AuthnRequestParser parser = new AuthnRequestParser();
			AuthnRequest authnRequest;

			if ("REDIRECT".equals(binding)) {
				authnRequest = parser.parseRedirectBinding(samlRequest, relayState);
			} else {
				authnRequest = parser.parsePostBinding(samlRequest, relayState);
			}

			log.info("Received AuthnRequest from SP: {} (ID: {})", authnRequest.getIssuer(), authnRequest.getId());

			// Validate trusted SP
			if (!config.isTrustedSP(authnRequest.getIssuer())) {
				log.warn("Untrusted SP: {}", authnRequest.getIssuer());
				response.sendError(HttpServletResponse.SC_FORBIDDEN, "Untrusted Service Provider");
				return;
			}

			// Verify SP signature if a certificate is configured for this SP
			IdpConfiguration.TrustedSP trustedSP = config.getTrustedSP(authnRequest.getIssuer());
			if (trustedSP != null && trustedSP.getCertificate() != null) {
				try {
					if ("REDIRECT".equals(binding)) {
						parser.verifyRedirectSignature(request, trustedSP.getX509Certificate());
					} else {
						parser.verifyPostSignature(samlRequest, trustedSP.getX509Certificate());
					}
					log.info("SP signature verified for: {}", authnRequest.getIssuer());
				} catch (SecurityException ex) {
					log.warn("SP signature verification failed for {}: {}", authnRequest.getIssuer(), ex.getMessage());
					response.sendError(HttpServletResponse.SC_FORBIDDEN, "SP signature verification failed");
					return;
				}
			}

			// Check if user is already authenticated
			HttpSession session = request.getSession(true);
			IdpUser user = (IdpUser) session.getAttribute(LoginServlet.SESSION_USER);

			if (user == null || authnRequest.isForceAuthn()) {
				// Store the SAML request in session and redirect to login. The
				// SP-signature check above succeeded for THIS hit; LoginServlet
				// will build the SAMLResponse directly after the user
				// authenticates, so we never re-enter this servlet without
				// signed parameters (which the post-login redirect could not
				// carry along anyway).
				session.setAttribute(LoginServlet.SESSION_SAML_REQUEST, samlRequest);
				session.setAttribute(LoginServlet.SESSION_RELAY_STATE, relayState);
				session.setAttribute(LoginServlet.SESSION_BINDING, binding);

				// Redirect to custom login page if configured, otherwise use built-in login
				String customLoginPageURL = config.getCustomLoginPageURL();
				if (Strings.isNotBlank(customLoginPageURL)) {
					response.sendRedirect(customLoginPageURL);
				} else {
					response.sendRedirect(config.getLoginUrl());
				}
				return;
			}

			// User is authenticated - build and send SAML Response
			writeSamlResponse(response, authnRequest, user, config);

		} catch (Exception e) {
			log.error("SSO processing failed", e);
			response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "SSO processing failed");
		}
	}

	/**
	 * Builds a signed SAMLResponse for the given AuthnRequest and writes it
	 * as an auto-submitting HTML POST form to the response.
	 *
	 * <p>Exposed package-private so {@link LoginServlet} can produce the
	 * SAMLResponse immediately after authentication without redirecting back
	 * through {@code /idp/sso}. Re-entering the SSO endpoint after login would
	 * lose the SP's {@code SigAlg}/{@code Signature} query parameters and
	 * trigger a 403 on the (otherwise valid) request.</p>
	 */
	static void writeSamlResponse(HttpServletResponse response, AuthnRequest authnRequest, IdpUser user,
			IdpConfiguration config) throws Exception {

		log.info("Sending SAMLResponse for user: {} to SP: {}",
				user.getUsername(), authnRequest.getIssuer());

		SamlResponseBuilder builder = new SamlResponseBuilder(config);
		String base64Response = builder.buildBase64Response(authnRequest, user);

		// Build and send auto-submit POST form
		String html = builder.buildPostForm(
				authnRequest.getAssertionConsumerServiceUrl(),
				base64Response,
				authnRequest.getRelayState());

		response.setContentType("text/html; charset=UTF-8");
		response.getWriter().write(html);
	}

}
