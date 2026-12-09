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

package org.mintjams.script;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.jcr.Node;
import javax.jcr.RepositoryException;
import javax.jcr.Session;

import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.connections.ConnectionClients;
import org.mintjams.rt.cms.internal.connections.ConnectionProviders;
import org.mintjams.rt.cms.internal.connections.ConnectionTokens;
import org.mintjams.rt.cms.internal.connections.LinkedAccounts;
import org.mintjams.rt.cms.internal.connections.cloud.CloudFiles;
import org.mintjams.rt.cms.internal.job.JobNodes;
import org.mintjams.rt.cms.internal.job.JobStatus;
import org.mintjams.rt.cms.internal.job.cloud.CloudUploadJob;
import org.mintjams.rt.cms.internal.script.WorkspaceScriptContext;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;

/**
 * The linked accounts of the user a script runs as: the {@code Connections}
 * binding.
 *
 * <pre>
 * String token = Connections.accessToken('google', 'mail');            // XOAUTH2, Drive, ...
 * String graph = Connections.accessToken('microsoft', 'mail', 'graph'); // the Graph API, same consent
 * </pre>
 *
 * <p>{@link #accessToken} returns a token from the cache or renews one; when
 * the user has to act first (no account linked, the bundle not granted, or
 * the provider no longer honouring the grant) it throws
 * {@link ConsentRequiredException}, whose message starts with
 * {@code consent_required}, so the app can open the grant page
 * ({@code /bin/auth.cgi/oauth/authorize?provider=&bundle=}) and try again.
 * When a service refuses a token before it expires (revoked, issued before
 * a new grant), {@link #renewAccessToken} gets another with the refresh token.
 * Tokens are never written anywhere by the script; only used.
 *
 * <p>{@link #startUpload} writes a stream to a folder of the user's drive as
 * a background job, so a package need not talk to the drive itself.
 */
public class Connections {

	private final WorkspaceScriptContext fContext;

	public Connections(WorkspaceScriptContext context) {
		fContext = context;
	}

	public static Connections get(ScriptingContext context) {
		return (Connections) context.getAttribute(Connections.class.getSimpleName());
	}

	private String userId() {
		Session session = fContext.adaptTo(Session.class);
		if (session == null) {
			throw new IllegalStateException("No session.");
		}
		return session.getUserID();
	}

	/** The providers an administrator configured: google, microsoft. */
	public List<String> providers() {
		List<String> ids = new ArrayList<>();
		for (ConnectionClients.Client client : ConnectionClients.get().all()) {
			ids.add(client.getProvider().getId());
		}
		return ids;
	}

	/** The bundles an app may ask for: mail, files, contacts, calendar. */
	public List<String> bundles() {
		return new ArrayList<>(ConnectionProviders.BUNDLES);
	}

	/**
	 * The user's linked account of the provider, or null: provider, subject,
	 * email, displayName, bundles, linkedAt, lastUsed, needsReauth.
	 */
	public Map<String, Object> account(String provider) throws RepositoryException {
		LinkedAccounts.Account account = LinkedAccounts.get(userId(), provider);
		if (account == null) {
			return null;
		}
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("provider", account.getProvider());
		map.put("subject", account.getSubject());
		map.put("email", account.getEmail());
		map.put("displayName", account.getDisplayName());
		map.put("bundles", new ArrayList<>(account.getBundles()));
		map.put("linkedAt", account.getLinkedAtMillis());
		map.put("lastUsed", account.getLastUsedMillis());
		map.put("needsReauth", account.isNeedsReauth());
		return map;
	}

	/** Whether the user has the bundle of the provider, usable right now. */
	public boolean has(String provider, String bundle) throws RepositoryException {
		LinkedAccounts.Account account = LinkedAccounts.get(userId(), provider);
		return account != null && !account.isNeedsReauth() && account.getBundles().contains(bundle);
	}

	/**
	 * An access token of the user for the bundle.
	 *
	 * @throws ConsentRequiredException when the user has to link, grant or link again
	 * @throws IOException when the provider could not be reached or refused
	 */
	public String accessToken(String provider, String bundle) throws IOException, RepositoryException {
		return ConnectionTokens.accessToken(userId(), provider, bundle);
	}

	/**
	 * An access token of the user for one audience of the bundle. Microsoft
	 * issues a token per resource: the {@code mail} bundle has {@code outlook}
	 * (IMAP and SMTP, the default) and {@code graph} (sending through the
	 * Graph API); the other bundles have {@code graph} only. Google's bundles
	 * have one audience each, so the name may be left null.
	 *
	 * @throws ConsentRequiredException when the user has to link, grant or link again
	 * @throws IOException when the provider could not be reached or refused
	 * @throws IllegalArgumentException when the bundle has no such audience
	 */
	public String accessToken(String provider, String bundle, String audience) throws IOException, RepositoryException {
		return ConnectionTokens.accessToken(userId(), provider, bundle, audience);
	}

	/**
	 * A new access token of the user for the bundle, for when the service
	 * refused the one {@link #accessToken} returned: the cached tokens of the
	 * provider are thrown away and a new one is obtained with the stored
	 * refresh token. Call it once per refusal, not in a loop: a grant the
	 * provider no longer honours throws {@link ConsentRequiredException}, but
	 * a token that is renewed and still refused (another mailbox, a service
	 * turned off) has to be reported, not tried again.
	 *
	 * @throws ConsentRequiredException when the user has to link, grant or link again
	 * @throws IOException when the provider could not be reached or refused
	 */
	public String renewAccessToken(String provider, String bundle) throws IOException, RepositoryException {
		return renewAccessToken(provider, bundle, null);
	}

	/**
	 * A new access token of the user for one audience of the bundle; see
	 * {@link #renewAccessToken(String, String)} and
	 * {@link #accessToken(String, String, String)}.
	 */
	public String renewAccessToken(String provider, String bundle, String audience)
			throws IOException, RepositoryException {
		String userId = userId();
		ConnectionTokens.invalidate(userId, provider);
		return ConnectionTokens.accessToken(userId, provider, bundle, audience);
	}

	/**
	 * The base URL of a provider API, as the administrator may have overridden
	 * it in {@code clients.yml} ({@code endpoints:}), or {@code fallback}: the
	 * Graph API is {@code endpoint('microsoft', 'graph', 'https://graph.microsoft.com/v1.0')}.
	 * Null when the provider is not configured.
	 */
	public String endpoint(String provider, String name, String fallback) {
		ConnectionClients.Client client = ConnectionClients.get().get(provider);
		if (client == null) {
			return null;
		}
		String url = client.getEndpoint(name, fallback);
		while (url != null && url.endsWith("/")) {
			url = url.substring(0, url.length() - 1);
		}
		return url;
	}

	/**
	 * Starts writing {@code content} to a folder of the user's drive as a
	 * background job, and returns the job id at once. The job's progress and
	 * result are read with {@code jobProgress(jobId)}: on {@code completed},
	 * {@code resultDetail} is the written entry as the JSON of GraphQL's
	 * {@code CloudEntry}; on {@code failed}, {@code errorMessage} says why.
	 * A job is stopped with the {@code abortCloudUpload} mutation.
	 *
	 * <pre>
	 * String jobId = Connections.startUpload('google', [
	 *     driveId: 'me', folderId: folderId,        // folderId null: the drive's root
	 *     name: 'invoice.pdf', mimeType: 'application/pdf',
	 *     convert: false, conflict: 'rename',       // 'fail' / 'replace' / 'rename' (the default)
	 * ], inputStream);
	 * </pre>
	 *
	 * <p>The stream is read to its end here, into a file of this node's
	 * temporary directory, before the job is queued (so content of unknown
	 * length can be sent, and read again when the provider asks for a fresh
	 * token); the caller closes it. The job runs on this node and deletes the
	 * file when it ends, however it ends.
	 *
	 * @param provider google or microsoft
	 * @param options  {@code name} (required), {@code mimeType} (default
	 *                 application/octet-stream), {@code driveId} (default
	 *                 {@code me}), {@code folderId}, {@code convert} (Google
	 *                 turns the file into its native document),
	 *                 {@code conflict} for a name the folder has
	 * @throws ConsentRequiredException when the user has to link the account or
	 *         grant the files bundle first; checked before anything is written
	 * @throws IllegalArgumentException for an unknown provider, a missing name,
	 *         an unknown conflict, or {@code replace} with {@code convert}
	 */
	public String startUpload(String provider, Map<String, Object> options, InputStream content)
			throws IOException, RepositoryException {
		if (content == null) {
			throw new IllegalArgumentException("No content to upload.");
		}
		Map<String, Object> o = (options != null) ? options : Collections.emptyMap();
		String name = text(o.get("name"));
		if (name == null) {
			throw new IllegalArgumentException("A name is required.");
		}
		String mimeType = text(o.get("mimeType"));
		if (mimeType == null) {
			mimeType = "application/octet-stream";
		}
		String driveId = text(o.get("driveId"));
		if (driveId == null) {
			driveId = "me";
		}
		String folderId = text(o.get("folderId"));
		boolean convert = isTrue(o.get("convert"));
		CloudFiles.Conflict conflict = conflictOf(o.get("conflict"));
		if (convert && conflict == CloudFiles.Conflict.REPLACE) {
			throw new IllegalArgumentException("A converted file cannot replace another: use rename or fail.");
		}

		String userId = userId();
		CloudFiles.requireProvider(provider);
		// Refused now, before anything is written, when the user has to act first.
		CloudFiles.token(userId, provider);

		Path directory = CmsService.getTemporaryDirectoryPath().resolve("cloud-uploads");
		Files.createDirectories(directory);
		Path file = Files.createTempFile(directory, "upload-", ".tmp");
		boolean queued = false;
		try {
			Files.copy(content, file, StandardCopyOption.REPLACE_EXISTING);
			long size = Files.size(file);
			String jobId = JobNodes.newJobId();
			queueJob(jobId, userId, size, name);
			CmsService.getJobManager().submit(CloudUploadJob.ofFile(jobId, fContext.getWorkspaceName(), userId,
					provider, file, driveId, folderId, name, mimeType, convert, conflict));
			queued = true;
			return jobId;
		} finally {
			if (!queued) {
				try {
					Files.deleteIfExists(file);
				} catch (Throwable ignore) {}
			}
		}
	}

	/** Records the queued job for the user, as the GraphQL cloud uploads do. */
	private void queueJob(String jobId, String userId, long size, String label)
			throws IOException, RepositoryException {
		Session session = CmsService.getRepository().login(new CmsServiceCredentials(userId),
				fContext.getWorkspaceName());
		try {
			Node content = JobNodes.getContent(
					JobNodes.createJobNode(session, jobId, CloudUploadJob.TYPE, userId, 0));
			content.setProperty(JobNodes.PROP_ITEMS_TOTAL, size);
			content.setProperty(JobNodes.PROP_CURRENT_PATH, label);
			JobNodes.setNodeId(session, content);
			JobNodes.setStatus(content, JobStatus.QUEUED);
			session.save();
		} finally {
			try {
				session.logout();
			} catch (Throwable ignore) {}
		}
	}

	private static String text(Object value) {
		if (value == null) {
			return null;
		}
		String text = value.toString().trim();
		return text.isEmpty() ? null : text;
	}

	private static boolean isTrue(Object value) {
		return (value instanceof Boolean) ? (Boolean) value : "true".equalsIgnoreCase(text(value));
	}

	private static CloudFiles.Conflict conflictOf(Object value) {
		String text = text(value);
		if (text == null) {
			return CloudFiles.Conflict.RENAME;
		}
		try {
			return CloudFiles.Conflict.valueOf(text.toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException ex) {
			throw new IllegalArgumentException("Unknown conflict: " + text + " (fail, replace or rename).");
		}
	}

}
