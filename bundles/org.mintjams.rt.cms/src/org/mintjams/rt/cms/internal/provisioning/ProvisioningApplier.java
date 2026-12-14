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

package org.mintjams.rt.cms.internal.provisioning;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.mintjams.jcr.cluster.ClusterLeaseStore;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.pkg.Finding;
import org.mintjams.script.resource.Session;
import org.mintjams.tools.adapter.Adaptables;
import org.mintjams.tools.lang.Strings;

/**
 * Applies the provisioning descriptors an administrator chose in Tasks
 * ({@link ProvisioningDescriptors}) to the workspace of the session.
 *
 * <p>Under the {@code content-deployment} cluster lease — the one the
 * deployment at boot and a package installation take, so that none of them
 * overlap — every chosen descriptor is read again. If one is gone, has changed
 * since it was looked at (its SHA-256), or has a finding of the checks that is
 * an error, <strong>nothing is applied</strong> and the result names each such
 * descriptor and why. Otherwise the descriptors are applied together by the
 * {@link Provisioner}, exactly as at boot: what is missing is created, what is
 * there is left as it is, and access control entries are only ever added.</p>
 *
 * <p>The provisioner saves as it goes. A failure stops the work at the entry
 * that failed; what was applied before it stays, and applying the same
 * descriptors again goes on from there. The result says what was done with
 * every entry either way ({@link ProvisioningItem}).</p>
 */
public final class ProvisioningApplier {

	/** Waiting for the content-deployment lease, which a deployment or a package installation holds. */
	public static final String PHASE_WAITING = "waiting";
	/** Reading the chosen descriptors again and checking them. */
	public static final String PHASE_CHECKING = "checking";
	/** Applying the descriptors; the work can no longer be stopped. */
	public static final String PHASE_APPLYING = "applying";

	/** Everything was applied (some items may have been skipped). */
	public static final String STATE_APPLIED = "applied";
	/** Nothing was applied: a chosen descriptor is gone, changed or has an error. */
	public static final String STATE_REFUSED = "refused";
	/** An entry failed; what came before it was applied. */
	public static final String STATE_FAILED = "failed";
	/** Stopped while waiting for the lease; nothing was applied. */
	public static final String STATE_CANCELLED = "cancelled";
	/** A plan ({@link #plan(List)}): applying would go through every entry; the items say what it would do. */
	public static final String STATE_PLANNED = "planned";

	/** The lease {@code Session.deploy()} and the package installer take. */
	private static final String LEASE_NAME = "content-deployment";
	/** As for a package installation: a node that dies holds the others back this long at most. */
	private static final long LEASE_TTL_MILLIS = 5 * 60 * 1000L;

	/**
	 * Follows an application as it runs. Every method is called on the
	 * thread doing the work.
	 */
	public interface Monitor {

		Monitor NONE = new Monitor() {};

		/** A phase begins; one of the {@code PHASE_} constants. */
		default void phase(String phase) {}

		/** The number of entries the chosen descriptors declare. */
		default void total(int entries) {}

		/** One entry is done. */
		default void worked() {}

		/** Asked once the lease is taken, before anything is read: true stops the work. */
		default boolean isCancelled() {
			return false;
		}
	}

	/** One chosen descriptor: where it is, its name, and the SHA-256 it had when it was chosen (or {@code null}). */
	public static final class Selection {
		private final String fSource;
		private final String fName;
		private final String fSha256;

		public Selection(String source, String name, String sha256) {
			fSource = (source != null) ? source.trim() : null;
			fName = (name != null) ? name.trim() : null;
			fSha256 = Strings.isEmpty(sha256) ? null : sha256.trim();
		}

		public String getSource() {
			return fSource;
		}

		public String getName() {
			return fName;
		}

		public String getSha256() {
			return fSha256;
		}

		public String getId() {
			return fSource + ":" + fName;
		}
	}

	private final Session fSession;

	public ProvisioningApplier(Session session) {
		fSession = session;
	}

	/**
	 * Applies the chosen descriptors for the user and returns what happened.
	 * Never throws for a descriptor that is refused or fails: the result says
	 * so. Throws only when there is nothing to apply, or when the lease
	 * cannot be taken.
	 */
	public Result apply(List<Selection> selection, String appliedBy, Monitor monitor) throws IOException {
		return apply(selection, appliedBy, null, monitor);
	}

	/**
	 * As {@link #apply(List, String, Monitor)}; once every descriptor is
	 * applied, records it ({@link ProvisioningRecords}) with the job that did
	 * it.
	 */
	public Result apply(List<Selection> selection, String appliedBy, String jobId, Monitor monitor) throws IOException {
		if (monitor == null) {
			monitor = Monitor.NONE;
		}
		List<Selection> chosen = distinct(selection);
		if (chosen.isEmpty()) {
			throw new IOException("No provisioning descriptor is selected.");
		}
		String workspaceName = fSession.getWorkspace().getName();
		Result result = new Result();

		ClusterLeaseStore.Lease lease = null;
		ClusterLeaseStore leases = Adaptables.getAdapter(fSession.adaptTo(javax.jcr.Session.class), ClusterLeaseStore.class);
		if (leases != null) {
			monitor.phase(PHASE_WAITING);
			lease = leases.lock(LEASE_NAME, LEASE_TTL_MILLIS);
		}
		try {
			if (monitor.isCancelled()) {
				result.fState = STATE_CANCELLED;
				return result;
			}

			// 1. Read every chosen descriptor again and check it; one that is
			//    gone, changed or in error stops everything before anything is
			//    applied.
			monitor.phase(PHASE_CHECKING);
			Map<String, Map<String, Object>> documents = check(chosen, result);
			if (result.isRefused()) {
				result.fState = STATE_REFUSED;
				CmsService.getLogger(getClass()).info("Provisioning from Tasks refused for '" + appliedBy
						+ "' in workspace '" + workspaceName + "': " + result.refusalSummary());
				return result;
			}

			// 2. Apply them together, as the deployment at boot does.
			monitor.phase(PHASE_APPLYING);
			monitor.total(Provisioner.countEntries(documents.values()));
			final Monitor m = monitor;
			try (Provisioner provisioner = new Provisioner(fSession)) {
				provisioner.listener(new Provisioner.Listener() {
					@Override
					public void item(ProvisioningItem item) {
						result.add(item);
					}

					@Override
					public void entryDone() {
						m.worked();
					}
				});
				provisioner.provisionNamed(documents);
				result.fState = STATE_APPLIED;
				CmsService.getLogger(getClass()).info("Provisioning applied from Tasks by '" + appliedBy
						+ "' in workspace '" + workspaceName + "': " + String.join(", ", documents.keySet())
						+ " " + result.getCounts());
			} catch (Throwable ex) {
				try {
					fSession.rollback();
				} catch (Throwable ignore) {}
				result.fState = STATE_FAILED;
				result.fMessage = (ex.getMessage() != null) ? ex.getMessage() : ex.getClass().getName();
				CmsService.getLogger(getClass()).warn("Provisioning from Tasks failed for '" + appliedBy
						+ "' in workspace '" + workspaceName + "' after " + result.getCounts() + ": " + result.fMessage, ex);
			}
			if (STATE_APPLIED.equals(result.fState)) {
				record(chosen, result, appliedBy, jobId);
			}
			return result;
		} finally {
			if (lease != null) {
				lease.close();
			}
		}
	}

	/**
	 * What applying the chosen descriptors would do now, saving nothing: the
	 * same checks as {@link #apply}, then each entry judged as applying would
	 * judge it ({@link Provisioner#dryRun(boolean)}). The state is
	 * {@link #STATE_PLANNED}, {@link #STATE_REFUSED} (applying would refuse
	 * them), or {@link #STATE_FAILED} (applying would stop at the failed item,
	 * the items before it applied). It takes no lease: a deployment or an
	 * installation running at the same time can make the application differ.
	 */
	public Result plan(List<Selection> selection) throws IOException {
		List<Selection> chosen = distinct(selection);
		if (chosen.isEmpty()) {
			throw new IOException("No provisioning descriptor is selected.");
		}
		Result result = new Result();
		Map<String, Map<String, Object>> documents = check(chosen, result);
		if (result.isRefused()) {
			result.fState = STATE_REFUSED;
			return result;
		}
		try (Provisioner provisioner = new Provisioner(fSession)) {
			provisioner.dryRun(true).listener(new Provisioner.Listener() {
				@Override
				public void item(ProvisioningItem item) {
					result.add(item);
				}
			});
			provisioner.provisionNamed(documents);
			result.fState = STATE_PLANNED;
		} catch (Throwable ex) {
			result.fState = STATE_FAILED;
			result.fMessage = (ex.getMessage() != null) ? ex.getMessage() : ex.getClass().getName();
		} finally {
			// Nothing was meant to change; whatever a lookup left is dropped.
			try {
				fSession.rollback();
			} catch (Throwable ignore) {}
		}
		return result;
	}

	/**
	 * Reads every chosen descriptor again and checks it, adding to the result
	 * a refusal for each that is gone, has changed since it was chosen, or
	 * has an error finding. Returns the descriptors that passed, by id.
	 */
	private Map<String, Map<String, Object>> check(List<Selection> chosen, Result result) throws IOException {
		ProvisioningDescriptors descriptors = new ProvisioningDescriptors(fSession);
		Map<String, Map<String, Object>> documents = new LinkedHashMap<>();
		for (Selection s : chosen) {
			ProvisioningDescriptors.Descriptor d = descriptors.read(s.getSource(), s.getName());
			DescriptorResult r = result.descriptor(s.getId(), s.getSource(), s.getName());
			if (d == null) {
				r.refuse(Finding.error("provisioning.missing",
						"The descriptor is not there (any more): " + s.getId(), s.getName()));
				continue;
			}
			r.fSha256 = d.getSha256();
			if (s.getSha256() != null && !s.getSha256().equalsIgnoreCase(String.valueOf(d.getSha256()))) {
				r.refuse(Finding.error("provisioning.changed",
						"The descriptor has changed since it was chosen; look at it and choose it again: " + s.getId(),
						s.getName()));
			}
			if (!d.isOk()) {
				for (Finding f : d.getFindings()) {
					if (f.isError()) {
						r.refuse(f);
					}
				}
			}
			if (r.fRefusals.isEmpty() && d.getDocument() != null) {
				documents.put(s.getId(), d.getDocument());
			}
		}
		return documents;
	}

	// The records say when each descriptor was last applied; one that cannot
	// be written does not undo the application.
	private void record(List<Selection> chosen, Result result, String appliedBy, String jobId) {
		ProvisioningRecords records = new ProvisioningRecords(fSession);
		for (Selection s : chosen) {
			DescriptorResult r = result.fDescriptors.get(s.getId());
			if (r == null || r.fSha256 == null) {
				continue;
			}
			try {
				records.write(s.getSource(), s.getName(), r.fSha256, appliedBy, jobId);
			} catch (Throwable ex) {
				try {
					fSession.rollback();
				} catch (Throwable ignore) {}
				CmsService.getLogger(getClass()).warn("Could not record the application of " + s.getId(), ex);
			}
		}
	}

	private static List<Selection> distinct(List<Selection> selection) {
		Map<String, Selection> byId = new LinkedHashMap<>();
		if (selection != null) {
			for (Selection s : selection) {
				if (s != null && Strings.isNotEmpty(s.getSource()) && Strings.isNotEmpty(s.getName())) {
					byId.putIfAbsent(s.getId(), s);
				}
			}
		}
		return new ArrayList<>(byId.values());
	}

	/** What an application did: its state, each descriptor's items or refusals, the counts. */
	public static final class Result {
		private String fState;
		private String fMessage;
		private final Map<String, DescriptorResult> fDescriptors = new LinkedHashMap<>();
		private final Map<String, Integer> fCounts = new LinkedHashMap<>();

		private Result() {
			for (String outcome : List.of(ProvisioningItem.CREATED, ProvisioningItem.EXISTED,
					ProvisioningItem.ACL_ADDED, ProvisioningItem.SKIPPED, ProvisioningItem.FAILED)) {
				fCounts.put(outcome, 0);
			}
		}

		private DescriptorResult descriptor(String id, String source, String name) {
			return fDescriptors.computeIfAbsent(id, k -> new DescriptorResult(id, source, name));
		}

		private void add(ProvisioningItem item) {
			DescriptorResult r = fDescriptors.get(item.getSource());
			if (r == null) {
				r = descriptor(String.valueOf(item.getSource()), null, item.getSource());
			}
			r.fItems.add(item);
			fCounts.merge(item.getOutcome(), 1, Integer::sum);
		}

		private boolean isRefused() {
			for (DescriptorResult r : fDescriptors.values()) {
				if (!r.fRefusals.isEmpty()) {
					return true;
				}
			}
			return false;
		}

		private String refusalSummary() {
			List<String> lines = new ArrayList<>();
			for (DescriptorResult r : fDescriptors.values()) {
				for (Finding f : r.fRefusals) {
					lines.add(r.fId + " " + f.getCode());
				}
			}
			return String.join(", ", lines);
		}

		/** One of the {@code STATE_} constants. */
		public String getState() {
			return fState;
		}

		public boolean isApplied() {
			return STATE_APPLIED.equals(fState);
		}

		/** A one-line account for the job record when the state is not applied. */
		public String getMessage() {
			if (STATE_REFUSED.equals(fState)) {
				return "Nothing was applied: " + refusalSummary();
			}
			if (STATE_FAILED.equals(fState)) {
				return fMessage;
			}
			if (STATE_CANCELLED.equals(fState)) {
				return "Cancelled before anything was applied.";
			}
			return null;
		}

		/** The number of items by outcome. */
		public Map<String, Integer> getCounts() {
			return fCounts;
		}

		public Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("state", fState);
			m.put("message", getMessage());
			List<Map<String, Object>> descriptors = new ArrayList<>();
			for (DescriptorResult r : fDescriptors.values()) {
				descriptors.add(r.toMap());
			}
			m.put("descriptors", descriptors);
			m.put("counts", fCounts);
			return m;
		}
	}

	private static final class DescriptorResult {
		private final String fId;
		private final String fSource;
		private final String fName;
		private String fSha256;
		private final List<Finding> fRefusals = new ArrayList<>();
		private final List<ProvisioningItem> fItems = new ArrayList<>();

		private DescriptorResult(String id, String source, String name) {
			fId = id;
			fSource = source;
			fName = name;
		}

		private void refuse(Finding finding) {
			fRefusals.add(finding);
		}

		private Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("id", fId);
			m.put("source", fSource);
			m.put("name", fName);
			m.put("sha256", fSha256);
			List<Map<String, Object>> refused = new ArrayList<>();
			for (Finding f : fRefusals) {
				refused.add(f.toMap());
			}
			m.put("refused", refused);
			List<Map<String, Object>> items = new ArrayList<>();
			for (ProvisioningItem item : fItems) {
				items.add(item.toMap());
			}
			m.put("items", items);
			return m;
		}
	}

}
