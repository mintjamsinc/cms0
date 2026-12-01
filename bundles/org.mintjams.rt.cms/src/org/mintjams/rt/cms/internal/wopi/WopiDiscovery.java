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

package org.mintjams.rt.cms.internal.wopi;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.localservice.LocalServiceSupervisor;
import org.mintjams.rt.cms.internal.localservice.LocalServices;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * The WOPI discovery of a local service: for each file extension, the URL of
 * the page that edits it and of the page that views it, and the keys the
 * service signs its calls with ({@link WopiProof}). Read from the service's
 * {@code /hosting/discovery} below its mount point, over the loopback
 * address, and kept for a few minutes, or until the node starts the service
 * again.
 */
final class WopiDiscovery {

	private static final Duration TTL = Duration.ofMinutes(10);
	private static final HttpClient CLIENT = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(5))
			.build();
	private static final Map<String, WopiDiscovery> fCache = new ConcurrentHashMap<>();
	/** The services already reported as publishing no proof key. */
	private static final Set<String> fUnsigned = ConcurrentHashMap.newKeySet();

	private final long fLoadedMillis;
	private final String fAuthority;
	private final Map<String, String> fEdit;
	private final Map<String, String> fView;
	private final WopiProof fProof;

	private WopiDiscovery(String authority, Map<String, String> edit, Map<String, String> view, WopiProof proof) {
		fLoadedMillis = System.currentTimeMillis();
		fAuthority = authority;
		fEdit = edit;
		fView = view;
		fProof = proof;
	}

	static WopiDiscovery get(LocalServices.Service service) throws IOException {
		WopiDiscovery cached = fCache.get(service.getName());
		if (cached != null && cached.isCurrent(service, TTL)) {
			return cached;
		}
		WopiDiscovery loaded = load(service);
		fCache.put(service.getName(), loaded);
		return loaded;
	}

	/**
	 * Reads the discovery again when the one kept is older than
	 * {@code minAge}: for a call that did not verify, as the service may have
	 * been given a new key since. Null when the one kept is younger than that,
	 * so that calls that do not verify cannot make the server read it over and
	 * over.
	 */
	static WopiDiscovery reload(LocalServices.Service service, Duration minAge) throws IOException {
		WopiDiscovery cached = fCache.get(service.getName());
		if (cached != null && cached.isCurrent(service, minAge)) {
			return null;
		}
		WopiDiscovery loaded = load(service);
		fCache.put(service.getName(), loaded);
		return loaded;
	}

	/**
	 * Whether this is still what the service says: read from the same address,
	 * no longer ago than {@code maxAge}, and — for a service this node runs —
	 * from the process that runs now. A process started since may sign with
	 * another key, or with one where there was none.
	 */
	private boolean isCurrent(LocalServices.Service service, Duration maxAge) {
		if (!fAuthority.equals(service.getAuthority()) || System.currentTimeMillis() - fLoadedMillis >= maxAge.toMillis()) {
			return false;
		}
		Instant started = LocalServiceSupervisor.getStartedAt(service.getName());
		return started == null || started.toEpochMilli() <= fLoadedMillis;
	}

	private static WopiDiscovery load(LocalServices.Service service) throws IOException {
		HttpResponse<byte[]> response;
		try {
			response = CLIENT.send(HttpRequest.newBuilder(URI.create("http://" + service.getAuthority()
					+ service.getMountPath() + "/hosting/discovery")).timeout(Duration.ofSeconds(10)).GET().build(),
					HttpResponse.BodyHandlers.ofByteArray());
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while reading the discovery of '" + service.getName() + "'.");
		}
		if (response.statusCode() != 200) {
			throw new IOException("The discovery of '" + service.getName() + "' answered " + response.statusCode() + ".");
		}

		Map<String, String> edit = new HashMap<>();
		Map<String, String> view = new HashMap<>();
		WopiProof proof = null;
		try {
			DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
			factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
			factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
			factory.setExpandEntityReferences(false);
			DocumentBuilder builder = factory.newDocumentBuilder();
			Document doc = builder.parse(new ByteArrayInputStream(response.body()));
			NodeList actions = doc.getElementsByTagName("action");
			for (int i = 0; i < actions.getLength(); i++) {
				Element action = (Element) actions.item(i);
				String ext = action.getAttribute("ext").toLowerCase(Locale.ROOT);
				String urlsrc = action.getAttribute("urlsrc");
				if (ext.isEmpty() || urlsrc.isEmpty()) {
					continue;
				}
				String name = action.getAttribute("name");
				if ("edit".equals(name)) {
					edit.putIfAbsent(ext, urlsrc);
				} else if ("view".equals(name)) {
					view.putIfAbsent(ext, urlsrc);
				}
			}

			// A key that is published but cannot be read fails the whole
			// discovery: it must not be taken for a service that has none.
			NodeList keys = doc.getElementsByTagName("proof-key");
			if (keys.getLength() > 0) {
				Element key = (Element) keys.item(0);
				PublicKey current = publicKey(key, "modulus", "exponent");
				PublicKey old = publicKey(key, "oldmodulus", "oldexponent");
				if (current != null || old != null) {
					proof = new WopiProof(current, old);
				}
			}
		} catch (Exception ex) {
			throw new IOException("The discovery of '" + service.getName() + "' could not be read: " + ex.getMessage());
		}

		if (proof != null) {
			fUnsigned.remove(service.getName());
		} else if (fUnsigned.add(service.getName())) {
			CmsService.getLogger(WopiDiscovery.class).warn("The discovery of '" + service.getName() +
					"' publishes no proof key: the service does not sign its calls to the WOPI host." +
					" They are refused, and it opens no document, unless " + WopiConfiguration.FILE_NAME +
					" says proof.required: false.");
		}
		return new WopiDiscovery(service.getAuthority(), edit, view, proof);
	}

	private static PublicKey publicKey(Element key, String modulus, String exponent) throws GeneralSecurityException {
		if (key.getAttribute(modulus).isEmpty() || key.getAttribute(exponent).isEmpty()) {
			return null;
		}
		try {
			return WopiProof.publicKey(key.getAttribute(modulus), key.getAttribute(exponent));
		} catch (GeneralSecurityException ex) {
			throw new GeneralSecurityException("the proof key (" + modulus + ", " + exponent + ") is not an RSA key");
		}
	}

	/**
	 * The keys the service signs its calls with, or null when it publishes
	 * none and so does not sign them.
	 */
	WopiProof getProof() {
		return fProof;
	}

	/**
	 * The page for {@code ext}: the edit page when {@code edit}, else the view
	 * page, falling back to the edit page (a WOPI client opens it read-only
	 * when the file info says the user cannot write). Null when the service
	 * does not handle the extension.
	 */
	String getUrl(String ext, boolean edit) {
		String e = ext.toLowerCase(Locale.ROOT);
		if (edit) {
			return fEdit.get(e);
		}
		String url = fView.get(e);
		return (url != null) ? url : fEdit.get(e);
	}

}
