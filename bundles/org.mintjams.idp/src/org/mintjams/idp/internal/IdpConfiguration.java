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

package org.mintjams.idp.internal;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.mintjams.cms.config.ConfigValues;
import org.mintjams.cms.config.PublicBaseUrl;
import org.mintjams.cms.security.PasswordGenerator;
import org.mintjams.cms.security.saml2.LocalServiceProvider;
import org.mintjams.jcr.util.ExpressionContext;
import org.mintjams.tools.lang.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.snakeyaml.engine.v2.api.Dump;
import org.snakeyaml.engine.v2.api.DumpSettings;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.common.FlowStyle;

public class IdpConfiguration {

	private static final Logger log = LoggerFactory.getLogger(IdpConfiguration.class);

	public static final String DEFAULT_BASE_URL = "https://localhost:8443";
	public static final String DEFAULT_CONTEXT_PATH = "/idp";

	public static final String DEFAULT_ROLE_ATTRIBUTE = "Role";
	public static final String DEFAULT_KEYSTORE_TYPE = "PKCS12";
	public static final String DEFAULT_KEYSTORE_PASSWORD = "changeit";
	public static final String DEFAULT_KEYSTORE_ALIAS = "idp-signing";
	public static final String DEFAULT_CERTIFICATE_SUBJECT_DN = "CN=Sample Identity Provider, OU=Quick Start, O=Open Components Project";
	public static final String DEFAULT_CERTIFICATE_KEY_ALGORITHM = "RSA";
	public static final int DEFAULT_CERTIFICATE_KEY_SIZE = 2048;
	public static final String DEFAULT_CERTIFICATE_SIGNATURE_ALGORITHM = "SHA256withRSA";
	public static final int DEFAULT_CERTIFICATE_VALIDITY = 7300;
	public static final int DEFAULT_ASSERTION_VALIDITY_SECONDS = 300;
	public static final String DEFAULT_WEBAUTHN_RP_NAME = "MintJams";
	public static final String DEFAULT_TOTP_ISSUER = "MintJams";

	private Map<String, Object> fConfig;

	@SuppressWarnings("unchecked")
	private Map<String, Object> getConfig() throws Exception {
		if (fConfig == null) {
			Path configPath = getConfigPath();
			Path idpPath = configPath.resolve("idp.yml");
			if (!Files.exists(idpPath)) {
				// Resolve initial IdP keystore password: env var > -D > random generation.
				// Avoiding the legacy "changeit" default closes the well-known weak-default hole
				// when the image is distributed publicly.
				// CMS_IDP_KEYSTORE_PASSWORD_FILE names a file holding it (a Docker secret).
				String operatorIdpKeystorePassword = ConfigValues.findEnvironmentVariable("CMS_IDP_KEYSTORE_PASSWORD");
				if (operatorIdpKeystorePassword == null) {
					operatorIdpKeystorePassword = System.getProperty("cms.idp.keystore.password");
				}
				boolean idpKeystorePasswordGenerated = (operatorIdpKeystorePassword == null || operatorIdpKeystorePassword.isEmpty());
				String idpKeystorePassword = idpKeystorePasswordGenerated
						? PasswordGenerator.generate(24)
						: operatorIdpKeystorePassword;

				try (Writer out = Files.newBufferedWriter(idpPath, StandardCharsets.UTF_8)) {
					String yamlString = new Dump(DumpSettings.builder()
							.setIndent(4)
							.setIndicatorIndent(2)
							.setDefaultFlowStyle(FlowStyle.BLOCK)
							.build()).dumpToString(Map.ofEntries(
							// Blank baseUrl/entityId on first boot so getBaseURL() falls
							// through to the org.mintjams.cms.publicBaseUrl property, the
							// one place the external host name is configured.
							Map.entry("entityId", ""),
							Map.entry("baseUrl", ""),
							Map.entry("contextPath", DEFAULT_CONTEXT_PATH), // Servlet context path (default: /idp)
							Map.entry("roleAttribute", DEFAULT_ROLE_ATTRIBUTE), // SAML attribute name for roles (default: Role)
							Map.entry("keystore", Map.of(
								"type", DEFAULT_KEYSTORE_TYPE, // Keystore type (default: PKCS12)
								"password", Activator.getDefault().getEncryptor().encrypt(idpKeystorePassword), // Keystore password (generated or supplied via CMS_IDP_KEYSTORE_PASSWORD)
								"alias", DEFAULT_KEYSTORE_ALIAS // Alias of the signing key in the keystore (default: idp-signing)
								)),
							Map.entry("certificateTemplate", Map.of(
								"subjectDN", DEFAULT_CERTIFICATE_SUBJECT_DN, // Subject DN for the self-signed certificate (default: CN=Sample Identity Provider, OU=Quick Start, O=Open Components Project)
								"keyAlgorithm", DEFAULT_CERTIFICATE_KEY_ALGORITHM, // Key algorithm for the signing key (default: RSA)
								"keySize", DEFAULT_CERTIFICATE_KEY_SIZE, // Key size for the signing key (default: 2048)
								"signatureAlgorithm", DEFAULT_CERTIFICATE_SIGNATURE_ALGORITHM, // Signature algorithm for certificate generation (default: SHA256withRSA)
								"validity", DEFAULT_CERTIFICATE_VALIDITY // Validity period of the self-signed certificate in days (default: 7300, i.e., 20 years)
								)),
							Map.entry("assertionValiditySeconds", DEFAULT_ASSERTION_VALIDITY_SECONDS), // Validity period of SAML assertions in seconds (default: 300)
							Map.entry("signIn", Map.of(
								"password", true, // Offer username and password; false disables it (needs emailCode or the server ignores it)
								"emailCode", true // Offer a one-time code sent to the user's email address (needs etc/mail.yml)
								)),
							Map.entry("webauthn", Map.of(
								"rpId", "", // Relying-party id for passkeys; blank means the host of the base URL
								"rpName", DEFAULT_WEBAUTHN_RP_NAME, // Relying-party name shown by authenticators
								"origins", Collections.emptyList() // Extra allowed origins; the base URL is always allowed
								)),
							Map.entry("totp", Map.of(
								"issuer", DEFAULT_TOTP_ISSUER // Issuer shown in authenticator apps
								)),
							Map.entry("trustedSPs", Collections.emptyList()) // List of trusted Service Providers (default: empty list)
						));
					out.append(yamlString);
				}

				// Only persist the plaintext password to disk when we generated it
				// ourselves — operator-supplied passwords (env var / -D) are assumed
				// to already live in a secrets store on their side.
				if (idpKeystorePasswordGenerated) {
					writeInitialSecretFile(configPath.getParent(), "IDP_KEYSTORE_PASSWORD.txt", idpKeystorePassword);
				}
				idpKeystorePassword = null;
			}

			try (InputStream in = new BufferedInputStream(Files.newInputStream(idpPath))) {
				fConfig = (Map<String, Object>) new Load(LoadSettings.builder().build()).loadFromInputStream(in);

				String password = ExpressionContext.create()
						.setVariable("config", getConfig())
						.defaultIfEmpty("config.keystore.password", DEFAULT_KEYSTORE_PASSWORD);
				if (!Activator.getDefault().getEncryptor().isEncrypted(password)) {
					((Map<String, Object>) fConfig.get("keystore")).put("password", Activator.getDefault().getEncryptor().encrypt(password));
					try (Writer out = Files.newBufferedWriter(idpPath, StandardCharsets.UTF_8)) {
						String yamlString = new Dump(DumpSettings.builder()
								.setIndent(4)
								.setIndicatorIndent(2)
								.setDefaultFlowStyle(FlowStyle.BLOCK)
								.build()).dumpToString(fConfig);
						out.append(yamlString);
					}
					log.info("The keystorePassword parameter has been encrypted and the configuration file has been updated.");
				}
			}
		}
		return fConfig;
	}

	public Path getConfigPath() {
		return Activator.getDefault().getCmsService().getEtcPath().normalize();
	}

	public String getBaseURL() {
		try {
			String configured = ExpressionContext.create()
					.setVariable("config", getConfig())
					.getString("config.baseUrl");
			if (Strings.isNotEmpty(configured)) {
				return stripTrailingSlash(configured);
			}
		} catch (Throwable ex) {
			log.warn("The baseUrl parameter is invalid. Default values will be used instead.");
		}
		// When baseUrl is blank in idp.yml: the public URL of the CMS
		// (config.properties), shared with the SP side so that the public
		// host name is configured in one place across the product.
		String fromProperty = PublicBaseUrl.get();
		if (Strings.isNotEmpty(fromProperty)) {
			return fromProperty;
		}
		return DEFAULT_BASE_URL;
	}

	private static String stripTrailingSlash(String url) {
		if (url.endsWith("/")) {
			return url.substring(0, url.length() - 1);
		}
		return url;
	}

	public String geContextPath() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.defaultIfEmpty("config.contextPath", DEFAULT_CONTEXT_PATH);
		} catch (Throwable ex) {
			log.warn("The contextPath parameter is invalid. Default values will be used instead.");
		}
		return DEFAULT_CONTEXT_PATH;
	}

	public String getRoleAttribute() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.defaultIfEmpty("config.roleAttribute", DEFAULT_ROLE_ATTRIBUTE);
		} catch (Throwable ex) {
			log.warn("The roleAttribute parameter is invalid. Default values will be used instead.");
		}
		return DEFAULT_ROLE_ATTRIBUTE;
	}

	public String getKeystoreType() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.defaultIfEmpty("config.keystore.type", DEFAULT_KEYSTORE_TYPE);
		} catch (Throwable ex) {
			log.warn("The keystore.type parameter is invalid. Default values will be used instead.");
		}
		return DEFAULT_KEYSTORE_TYPE;
	}

	public String getKeystorePassword() {
		try {
			String password = ExpressionContext.create()
					.setVariable("config", getConfig())
					.defaultIfEmpty("config.keystore.password", DEFAULT_KEYSTORE_PASSWORD);
			return Activator.getDefault().getEncryptor().decrypt(password);
		} catch (Throwable ex) {
			log.warn("The keystore.password parameter is invalid. Default values will be used instead.");
		}
		return DEFAULT_KEYSTORE_PASSWORD;
	}

	public String getKeystoreAlias() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.defaultIfEmpty("config.keystore.alias", DEFAULT_KEYSTORE_ALIAS);
		} catch (Throwable ex) {
			log.warn("The keystore.alias parameter is invalid. Default values will be used instead.");
		}
		return DEFAULT_KEYSTORE_ALIAS;
	}

	public String getSubjectDN() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.defaultIfEmpty("config.certificateTemplate.subjectDN", DEFAULT_CERTIFICATE_SUBJECT_DN);
		} catch (Throwable ex) {
			log.warn("The certificate.subjectDN parameter is invalid. Default values will be used instead.");
		}
		return DEFAULT_CERTIFICATE_SUBJECT_DN;
	}

	public String getKeyAlgorithm() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.defaultIfEmpty("config.certificateTemplate.keyAlgorithm", DEFAULT_CERTIFICATE_KEY_ALGORITHM);
		} catch (Throwable ex) {
			log.warn("The certificate.keyAlgorithm parameter is invalid. Default values will be used instead.");
		}
		return DEFAULT_CERTIFICATE_KEY_ALGORITHM;
	}

	public int getKeySize() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.getInt("config.certificateTemplate.keySize", DEFAULT_CERTIFICATE_KEY_SIZE);
		} catch (Throwable ex) {
			log.warn("The certificate.keySize parameter is invalid. Default values will be used instead.");
		}
		return DEFAULT_CERTIFICATE_KEY_SIZE;
	}

	public int getCertificateValidity() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.getInt("config.certificateTemplate.validity", DEFAULT_CERTIFICATE_VALIDITY);
		} catch (Throwable ex) {
			log.warn("The certificate.validity parameter is invalid. Default values will be used instead.");
		}
		return DEFAULT_CERTIFICATE_VALIDITY;
	}

	public String getSignatureAlgorithm() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.defaultIfEmpty("config.certificateTemplate.signatureAlgorithm", DEFAULT_CERTIFICATE_SIGNATURE_ALGORITHM);
		} catch (Throwable ex) {
			log.warn("The certificate.signatureAlgorithm parameter is invalid. Default values will be used instead.");
		}
		return DEFAULT_CERTIFICATE_SIGNATURE_ALGORITHM;
	}

	public int getAssertionValiditySeconds() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.getInt("config.assertionValiditySeconds", DEFAULT_ASSERTION_VALIDITY_SECONDS);
		} catch (Throwable ex) {
			log.warn("The assertionValiditySeconds parameter is invalid. Default values will be used instead.");
		}
		return DEFAULT_ASSERTION_VALIDITY_SECONDS;
	}

	public String getEntityId() {
		return getBaseURL() + geContextPath();
	}

	public String getSsoPath() {
		return geContextPath() + "/sso";
	}

	public String getSsoUrl() {
		return getBaseURL() + getSsoPath();
	}

	public String getSloUrl() {
		return getBaseURL() + geContextPath() + "/slo";
	}

	public String getMetadataPath() {
		return geContextPath() + "/metadata";
	}

	public String getMetadataUrl() {
		return getBaseURL() + getMetadataPath();
	}

	public String getLoginPath() {
		return geContextPath() + "/login";
	}

	public String getLoginUrl() {
		return getBaseURL() + getLoginPath();
	}

	public String getLoginApiPath() {
		return geContextPath() + "/api/login";
	}

	public String getLogoutApiPath() {
		return geContextPath() + "/api/logout";
	}

	public String getSpApiPath() {
		return geContextPath() + "/api/sp";
	}

	public String getWebAuthnApiPath() {
		return geContextPath() + "/api/webauthn";
	}

	/**
	 * The WebAuthn relying-party id: {@code webauthn.rpId} when set, otherwise
	 * the host name of the base URL. Passkeys are bound to this value, so
	 * changing it invalidates every registered passkey.
	 */
	public String getWebAuthnRpId() {
		try {
			String configured = ExpressionContext.create()
					.setVariable("config", getConfig())
					.getString("config.webauthn.rpId");
			if (Strings.isNotEmpty(configured)) {
				return configured.trim();
			}
		} catch (Throwable ex) {
			log.warn("The webauthn.rpId parameter is invalid. Default values will be used instead.");
		}
		try {
			String host = java.net.URI.create(getBaseURL()).getHost();
			if (Strings.isNotEmpty(host)) {
				return host;
			}
		} catch (Throwable ignore) {}
		return null;
	}

	/**
	 * The human-readable relying-party name shown by authenticators
	 * ({@code webauthn.rpName}).
	 */
	public String getWebAuthnRpName() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.defaultIfEmpty("config.webauthn.rpName", DEFAULT_WEBAUTHN_RP_NAME);
		} catch (Throwable ex) {
			log.warn("The webauthn.rpName parameter is invalid. Default values will be used instead.");
		}
		return DEFAULT_WEBAUTHN_RP_NAME;
	}

	/**
	 * The origins a WebAuthn ceremony may come from ({@code webauthn.origins}).
	 * The base URL's origin is always included.
	 */
	public List<String> getWebAuthnOrigins() {
		List<String> origins = new ArrayList<>();
		try {
			java.net.URI base = java.net.URI.create(getBaseURL());
			StringBuilder origin = new StringBuilder(base.getScheme()).append("://").append(base.getHost());
			if (base.getPort() > 0) {
				origin.append(":").append(base.getPort());
			}
			origins.add(origin.toString());
		} catch (Throwable ignore) {}
		try {
			List<?> configured = ExpressionContext.create()
					.setVariable("config", getConfig())
					.getList("config.webauthn.origins");
			if (configured != null) {
				for (Object o : configured) {
					if (o != null && Strings.isNotEmpty(o.toString()) && !origins.contains(o.toString().trim())) {
						origins.add(o.toString().trim());
					}
				}
			}
		} catch (Throwable ex) {
			log.warn("The webauthn.origins parameter is invalid. Default values will be used instead.");
		}
		return origins;
	}

	/**
	 * The issuer shown in authenticator apps for TOTP ({@code totp.issuer}).
	 */
	public String getTotpIssuer() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.defaultIfEmpty("config.totp.issuer", DEFAULT_TOTP_ISSUER);
		} catch (Throwable ex) {
			log.warn("The totp.issuer parameter is invalid. Default values will be used instead.");
		}
		return DEFAULT_TOTP_ISSUER;
	}

	/**
	 * Whether {@code signIn.password} allows username-and-password sign-in
	 * (default {@code true}). This is the administrator's wish; whether the
	 * server honours it is decided by {@code SignInPolicyImpl}.
	 */
	public boolean isPasswordSignInConfigured() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.getBoolean("config.signIn.password", true);
		} catch (Throwable ex) {
			log.warn("The signIn.password parameter is invalid. Default values will be used instead.");
		}
		return true;
	}

	/**
	 * Whether {@code signIn.emailCode} allows signing in with a one-time code
	 * sent to the user's email address (default {@code true}). It also needs
	 * a mail transport ({@code etc/mail.yml}).
	 */
	public boolean isEmailCodeSignInConfigured() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.getBoolean("config.signIn.emailCode", true);
		} catch (Throwable ex) {
			log.warn("The signIn.emailCode parameter is invalid. Default values will be used instead.");
		}
		return true;
	}

	public String getCustomLoginPageURL() {
		try {
			return ExpressionContext.create()
					.setVariable("config", getConfig())
					.defaultIfEmpty("config.customLoginPageUrl", null);
		} catch (Throwable ex) {
			log.warn("The customLoginPageUrl parameter is invalid. Default values will be used instead.");
		}
		return null;
	}

	public List<TrustedSP> getTrustedSPs() {
		try {
			List<?> entries = ExpressionContext.create()
					.setVariable("config", getConfig())
					.getList("config.trustedSPs");
			if (entries == null) {
				return Collections.emptyList();
			}

			List<TrustedSP> trustedSPs = new ArrayList<>();
			for (Object e : entries) {
				if (e instanceof Map) {
					@SuppressWarnings("unchecked")
					Map<String, Object> spConfig = (Map<String, Object>) e;
					String entityId = (String) spConfig.get("entityId");
					String acsUrl = (String) spConfig.get("acsUrl");
					if (entityId != null && acsUrl != null) {
						String certificate = (String) spConfig.get("certificate");
						String displayName = (String) spConfig.get("displayName");
						trustedSPs.add(new TrustedSP(entityId, acsUrl, certificate, displayName));
					} else {
						log.warn("Invalid trusted SP configuration: {}", spConfig);
					}
				} else {
					log.warn("Invalid trusted SP entry: {}", e);
				}
			}
			return trustedSPs;
		} catch (Throwable ex) {
			log.warn("The trustedSPs parameter is invalid. Default values will be used instead.");
		}
		return Collections.emptyList();
	}

	/**
	 * Checks if the given SP entity ID is trusted.
	 * If no trusted SPs are configured, all SPs are trusted (starter mode).
	 *
	 * <p>The co-located CMS SP, published via the
	 * {@link LocalServiceProvider} OSGi service, is always trusted regardless
	 * of {@code trustedSPs} content — it shares the same JVM and is therefore
	 * authoritative.</p>
	 */
	public boolean isTrustedSP(String spEntityId) {
		if (matchesLocalServiceProvider(spEntityId)) {
			return true;
		}

		List<TrustedSP> trustedSPs = getTrustedSPs();
		if (trustedSPs.isEmpty()) {
			return true;
		}

		for (TrustedSP sp : trustedSPs) {
			if (sp.getEntityId().equals(spEntityId)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Returns the TrustedSP for the given entity ID, or null if not found.
	 * Returns null (not an error) when in starter mode (trustedSPs is empty).
	 *
	 * <p>The local CMS SP takes precedence over the YAML list so its live
	 * certificate is always used for signature verification, even after a key
	 * rotation that hasn't been propagated to {@code idp.yml}.</p>
	 */
	public TrustedSP getTrustedSP(String spEntityId) {
		TrustedSP local = getLocalTrustedSP(spEntityId);
		if (local != null) {
			return local;
		}
		for (TrustedSP sp : getTrustedSPs()) {
			if (sp.getEntityId().equals(spEntityId)) {
				return sp;
			}
		}
		return null;
	}

	private boolean matchesLocalServiceProvider(String spEntityId) {
		LocalServiceProvider local = lookupLocalServiceProvider();
		return local != null && spEntityId != null && spEntityId.equals(local.getEntityId());
	}

	private TrustedSP getLocalTrustedSP(String spEntityId) {
		LocalServiceProvider local = lookupLocalServiceProvider();
		if (local == null || spEntityId == null || !spEntityId.equals(local.getEntityId())) {
			return null;
		}
		String certificate = null;
		try {
			java.security.cert.X509Certificate cert = local.getSigningCertificate();
			if (cert != null) {
				certificate = java.util.Base64.getMimeEncoder(64, new byte[]{'\n'})
						.encodeToString(cert.getEncoded());
			}
		} catch (Throwable ex) {
			log.warn("Failed to encode local SP signing certificate; SP signatures will not be verified.", ex);
		}
		return new TrustedSP(local.getEntityId(), local.getAcsUrl(), certificate, local.getDisplayName());
	}

	private LocalServiceProvider lookupLocalServiceProvider() {
		try {
			org.osgi.framework.BundleContext bc = Activator.getDefault().getBundleContext();
			if (bc == null) {
				return null;
			}
			org.osgi.framework.ServiceReference<LocalServiceProvider> ref =
					bc.getServiceReference(LocalServiceProvider.class);
			if (ref == null) {
				return null;
			}
			return bc.getService(ref);
		} catch (Throwable ex) {
			log.debug("LocalServiceProvider lookup failed: {}", ex.getMessage());
			return null;
		}
	}

	private static void writeInitialSecretFile(Path directory, String fileName, String secret) throws IOException {
		Files.createDirectories(directory);
		Path file = directory.resolve(fileName).toAbsolutePath();
		Files.writeString(file, secret + System.lineSeparator(),
				StandardCharsets.UTF_8,
				StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
		try {
			Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
		} catch (UnsupportedOperationException ignored) {
			// Non-POSIX filesystem; fall back to host ACLs.
		}
		log.info("Initial secret written to {}. Retrieve it, then delete the file.", file);
	}

	/**
	 * Represents a trusted Service Provider.
	 */
	public static class TrustedSP {
		private String entityId;
		private String acsUrl;
		private String certificate;
		private String displayName;

		public TrustedSP() {
		}

		public TrustedSP(String entityId, String acsUrl) {
			this.entityId = entityId;
			this.acsUrl = acsUrl;
		}

		public TrustedSP(String entityId, String acsUrl, String certificate) {
			this.entityId = entityId;
			this.acsUrl = acsUrl;
			this.certificate = certificate;
		}

		public TrustedSP(String entityId, String acsUrl, String certificate, String displayName) {
			this.entityId = entityId;
			this.acsUrl = acsUrl;
			this.certificate = certificate;
			this.displayName = displayName;
		}

		public String getEntityId() {
			return entityId;
		}

		public void setEntityId(String entityId) {
			this.entityId = entityId;
		}

		public String getAcsUrl() {
			return acsUrl;
		}

		public void setAcsUrl(String acsUrl) {
			this.acsUrl = acsUrl;
		}

		public String getCertificate() {
			return certificate;
		}

		public void setCertificate(String certificate) {
			this.certificate = certificate;
		}

		public String getDisplayName() {
			return displayName;
		}

		public void setDisplayName(String displayName) {
			this.displayName = displayName;
		}

		/**
		 * Parses and returns the SP signing certificate, or null if not configured.
		 */
		public X509Certificate getX509Certificate() throws Exception {
			if (certificate == null || certificate.isEmpty()) {
				return null;
			}
			byte[] certBytes = Base64.getMimeDecoder().decode(certificate.replaceAll("\\s+", ""));
			return (X509Certificate) CertificateFactory.getInstance("X.509")
					.generateCertificate(new ByteArrayInputStream(certBytes));
		}
	}

}
