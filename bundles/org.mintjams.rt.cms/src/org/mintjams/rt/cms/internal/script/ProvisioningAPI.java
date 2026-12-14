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

package org.mintjams.rt.cms.internal.script;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import javax.jcr.Node;
import javax.jcr.Session;

import org.mintjams.jcr.security.User;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.job.JobNodes;
import org.mintjams.rt.cms.internal.job.JobStatus;
import org.mintjams.rt.cms.internal.job.provisioning.ProvisioningJob;
import org.mintjams.rt.cms.internal.provisioning.ProvisioningApplier;
import org.mintjams.rt.cms.internal.provisioning.ProvisioningDescriptors;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;
import org.mintjams.script.ScriptingContext;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;

import com.google.gson.Gson;

/**
 * Applies provisioning descriptors without a restart, for an administrator:
 * the descriptors of the workspace's folder on the file system
 * ({@code <workspace>/etc/jcr/provisioning/}) and of the repository folder
 * {@code /etc/jcr/provisioning}. See
 * {@link org.mintjams.rt.cms.internal.provisioning.ProvisioningDescriptors} and
 * {@link org.mintjams.rt.cms.internal.provisioning.ProvisioningApplier}.
 *
 * <p>Every method takes the id of the user it acts for, who must hold the
 * administrator role: a route or a task runs as a service account and passes
 * the user who started it. The work runs in a service session carrying that
 * user's id.</p>
 */
public class ProvisioningAPI {

	private static final String ADMINISTRATOR_ROLE = "administrator";
	private static final Gson GSON = new Gson();

	private final WorkspaceScriptContext fContext;

	public ProvisioningAPI(WorkspaceScriptContext context) {
		fContext = context;
	}

	public static ProvisioningAPI get(ScriptingContext context) {
		return (ProvisioningAPI) context.getAttribute(ProvisioningAPI.class.getSimpleName());
	}

	/** The descriptors of both places with what the checks found, without their text. */
	public Map<String, Object> list(String userId) throws IOException {
		return list(userId, false);
	}

	/**
	 * The descriptors of both places with what the checks found (the
	 * {@code descriptors}, the places that held too many as {@code truncated});
	 * with {@code withText}, each descriptor's text too.
	 */
	public Map<String, Object> list(String userId, boolean withText) throws IOException {
		requireAdministrator(userId);
		try (WorkspaceScriptContext context = openContext(userId)) {
			return descriptors(context).list().toMap(withText);
		}
	}

	/** One descriptor with its text, or {@code null} when there is none: {@code source} is disk or repository. */
	public Map<String, Object> read(String source, String name, String userId) throws IOException {
		requireAdministrator(userId);
		try (WorkspaceScriptContext context = openContext(userId)) {
			ProvisioningDescriptors.Descriptor d = descriptors(context).read(source, name);
			return (d != null) ? d.toMap(true) : null;
		}
	}

	/**
	 * What applying the chosen descriptors would do now, saving nothing
	 * ({@link ProvisioningApplier#plan(List)}): the same map as a job's
	 * result, its {@code state} {@code planned}, {@code refused} or
	 * {@code failed} (applying would stop at the failed item).
	 * {@code selection} is as for {@link #requestApply(Object, String)}; one
	 * that chooses nothing or is not in one of its forms is refused with an
	 * {@link IllegalArgumentException} (GraphQL {@code BAD_REQUEST}).
	 */
	public Map<String, Object> plan(Object selection, String userId) throws IOException {
		requireAdministrator(userId);
		List<ProvisioningApplier.Selection> chosen = selection(selection);
		try (WorkspaceScriptContext context = openContext(userId)) {
			return new ProvisioningApplier(context.getSession()).plan(chosen).toMap();
		} catch (IOException ex) {
			throw ex;
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	/**
	 * Queues the application of the chosen descriptors for the given
	 * administrator, as a background job on this node, and returns the job id
	 * at once. The job's progress and result are read with
	 * {@code jobProgress(jobId)}.
	 *
	 * <p>{@code selection} lists the descriptors: a collection or array whose
	 * elements are maps with {@code source}, {@code name} and, to refuse a
	 * descriptor that has changed since it was looked at, {@code sha256}; or
	 * strings {@code source:name}; or the same as JSON text (a process
	 * variable), or one comma-separated string of {@code source:name}. A
	 * selection that chooses nothing (an element without a source or a name
	 * chooses nothing) or is not in one of these forms is refused with an
	 * {@link IllegalArgumentException}: the caller's mistake, not a failure.</p>
	 */
	public String requestApply(Object selection, String userId) throws IOException {
		requireAdministrator(userId);
		List<ProvisioningApplier.Selection> chosen = selection(selection);
		String jobId = JobNodes.newJobId();
		createJobRecord(jobId, userId, chosen);
		CmsService.getJobManager().submit(new ProvisioningJob(jobId, fContext.getWorkspaceName(), userId, chosen));
		return jobId;
	}

	private static ProvisioningDescriptors descriptors(WorkspaceScriptContext context) throws IOException {
		try {
			return new ProvisioningDescriptors(context.getSession());
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	/**
	 * The descriptors a selection chooses (a descriptor named twice is applied
	 * once: ProvisioningApplier keeps the first); an element
	 * without a source or a name chooses nothing. Throws
	 * {@link IllegalArgumentException} when it chooses nothing or is not in
	 * one of the forms {@link #requestApply(Object, String)} describes.
	 */
	private static List<ProvisioningApplier.Selection> selection(Object value) {
		List<ProvisioningApplier.Selection> result = new ArrayList<>();
		for (ProvisioningApplier.Selection s : parse(value)) {
			if (Strings.isNotEmpty(s.getSource()) && Strings.isNotEmpty(s.getName())) {
				result.add(s);
			}
		}
		if (result.isEmpty()) {
			throw new IllegalArgumentException("No provisioning descriptor is selected.");
		}
		return result;
	}

	private static List<ProvisioningApplier.Selection> parse(Object value) {
		List<ProvisioningApplier.Selection> result = new ArrayList<>();
		if (value == null) {
			return result;
		}
		if (value instanceof String) {
			String text = ((String) value).trim();
			if (text.startsWith("[")) {
				try {
					value = GSON.fromJson(text, List.class);
				} catch (Throwable ex) {
					throw new IllegalArgumentException("The selection is not a JSON list: " + ex.getMessage());
				}
			} else {
				for (String s : text.split(",")) {
					add(result, s);
				}
				return result;
			}
		}
		if (value instanceof Object[]) {
			value = java.util.Arrays.asList((Object[]) value);
		}
		if (!(value instanceof Collection)) {
			throw new IllegalArgumentException("The selection must be a list of descriptors.");
		}
		for (Object e : (Collection<?>) value) {
			add(result, e);
		}
		return result;
	}

	private static void add(List<ProvisioningApplier.Selection> result, Object element) {
		if (element == null) {
			return;
		}
		if (element instanceof Map) {
			Map<?, ?> m = (Map<?, ?>) element;
			result.add(new ProvisioningApplier.Selection(string(m.get("source")), string(m.get("name")),
					string(m.get("sha256"))));
			return;
		}
		String s = element.toString().trim();
		if (s.isEmpty()) {
			return;
		}
		int colon = s.indexOf(':');
		if (colon <= 0) {
			throw new IllegalArgumentException("A descriptor is chosen as source:name: " + s);
		}
		result.add(new ProvisioningApplier.Selection(s.substring(0, colon), s.substring(colon + 1), null));
	}

	private static String string(Object value) {
		return (value != null) ? value.toString() : null;
	}

	/** Whether the user may apply provisioning descriptors: holds the administrator role. */
	public boolean isPermitted(String userId) throws IOException {
		if (Strings.isEmpty(userId)) {
			return false;
		}
		User user;
		try {
			user = fContext.getSession().getIdentityProvider().getUser(userId);
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
		return user != null && user.hasRole(ADMINISTRATOR_ROLE);
	}

	/** The message a refusal of {@link #isPermitted(String)} gives. */
	public static String notPermitted(String userId) {
		return "User '" + userId + "' is not permitted to apply provisioning descriptors.";
	}

	private void requireAdministrator(String userId) throws IOException {
		if (Strings.isEmpty(userId)) {
			throw new IOException("A user is required to apply provisioning descriptors.");
		}
		if (!isPermitted(userId)) {
			throw new IOException(notPermitted(userId));
		}
	}

	/** Persists the QUEUED record of the job, owned by this node, attributed to the user. */
	private void createJobRecord(String jobId, String userId, List<ProvisioningApplier.Selection> chosen)
			throws IOException {
		try {
			Session session = CmsService.getRepository()
					.login(new CmsServiceCredentials(userId), fContext.getWorkspaceName());
			try {
				Node content = JobNodes.getContent(JobNodes.createJobNode(session, jobId, ProvisioningJob.TYPE, userId, 0));
				List<String> ids = new ArrayList<>();
				for (ProvisioningApplier.Selection s : chosen) {
					ids.add(s.getId());
				}
				content.setProperty(JobNodes.PROP_PROVISIONING_DESCRIPTORS, ids.toArray(new String[ids.size()]));
				JobNodes.setNodeId(session, content);
				JobNodes.setStatus(content, JobStatus.QUEUED);
				session.save();
			} finally {
				try {
					session.logout();
				} catch (Throwable ignore) {}
			}
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	private WorkspaceScriptContext openContext(String userId) {
		WorkspaceScriptContext context = new WorkspaceScriptContext(fContext.getWorkspaceName());
		context.setSessionFamily(fContext.getSessionFamily());
		context.setCredentials(new CmsServiceCredentials(userId));
		return context;
	}

}
