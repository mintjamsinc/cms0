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

package org.mintjams.rt.cms.internal.job.provisioning;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

import javax.jcr.Node;
import javax.jcr.Session;

import org.mintjams.rt.cms.internal.job.Job;
import org.mintjams.rt.cms.internal.job.JobContext;
import org.mintjams.rt.cms.internal.job.JobNodes;
import org.mintjams.rt.cms.internal.job.JobStatus;
import org.mintjams.rt.cms.internal.provisioning.ProvisioningApplier;
import org.mintjams.rt.cms.internal.script.WorkspaceScriptContext;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;

import com.google.gson.Gson;

/**
 * Applies the provisioning descriptors an administrator chose in Tasks as a
 * background job with persisted progress ({@link ProvisioningApplier}).
 *
 * <h2>Progress</h2>
 * The job record carries the phase ({@code waiting} → {@code checking} →
 * {@code applying}), the number of entries the chosen descriptors declare as
 * {@code itemsTotal} and the entries done as {@code itemsProcessed}. When the
 * job ends, whatever the outcome, the result
 * ({@link ProvisioningApplier.Result#toMap()}) is stored as JSON in
 * {@link JobNodes#PROP_RESULT_DETAIL}: the job is COMPLETED when everything was
 * applied, FAILED when the descriptors were refused (nothing applied) or an
 * entry failed (what came before it applied), ABORTED when it was stopped
 * while waiting for the lease.
 *
 * <h2>Who</h2>
 * The work runs in a service session carrying the requesting user's id, so
 * what it writes names that user. The administrator role is checked by
 * whoever queues the job.
 *
 * <h2>Abort</h2>
 * An abort is honoured only until the lease is taken. The provisioner saves
 * as it goes, so applying cannot be rolled back; applying the same
 * descriptors again converges.
 */
public class ProvisioningJob implements Job {

	public static final String TYPE = "provisioningApply";

	private static final Gson GSON = new Gson();

	private final String fJobId;
	private final String fWorkspaceName;
	private final String fUserId;
	private final List<ProvisioningApplier.Selection> fSelection;

	public ProvisioningJob(String jobId, String workspaceName, String userId,
			List<ProvisioningApplier.Selection> selection) {
		fJobId = jobId;
		fWorkspaceName = workspaceName;
		fUserId = userId;
		fSelection = new ArrayList<>(selection);
	}

	@Override
	public String getJobId() {
		return fJobId;
	}

	@Override
	public String getJobType() {
		return TYPE;
	}

	@Override
	public String getWorkspaceName() {
		return fWorkspaceName;
	}

	@Override
	public String getUserId() {
		return fUserId;
	}

	@Override
	public String getJobNodePath() {
		return JobNodes.jobNodePath(fJobId);
	}

	@Override
	public void execute(JobContext context) throws Exception {
		Session progressSession = context.getProgressSession();
		Node fileNode = JobNodes.getJobNode(progressSession, fJobId);
		if (fileNode == null) {
			context.getLogger().warn("Job node missing for provisioning job " + fJobId + "; aborting.");
			return;
		}
		Node content = JobNodes.getContent(fileNode);

		JobNodes.setStatus(content, JobStatus.RUNNING);
		content.setProperty(JobNodes.PROP_STARTED_AT, Calendar.getInstance());
		progressSession.save();

		if (context.isAborted()) {
			finalise(context, progressSession, content, JobStatus.ABORTED, null, null, -1);
			return;
		}

		Progress progress = new Progress(context, progressSession, content);
		ProvisioningApplier.Result result;
		try (WorkspaceScriptContext script = new WorkspaceScriptContext(fWorkspaceName)) {
			script.setCredentials(new CmsServiceCredentials(fUserId));
			result = new ProvisioningApplier(script.getSession()).apply(fSelection, fUserId, fJobId, progress);
		} catch (Throwable ex) {
			context.getLogger().error("Provisioning job " + fJobId + " failed.", ex);
			String message = (ex.getMessage() != null) ? ex.getMessage() : ex.getClass().getName();
			finalise(context, progressSession, content, JobStatus.FAILED, message, null, progress.fCount);
			return;
		}
		JobStatus status;
		if (result.isApplied()) {
			status = JobStatus.COMPLETED;
		} else if (ProvisioningApplier.STATE_CANCELLED.equals(result.getState())) {
			status = JobStatus.ABORTED;
		} else {
			status = JobStatus.FAILED;
		}
		finalise(context, progressSession, content, status, result.getMessage(), GSON.toJson(result.toMap()),
				progress.fCount);
	}

	private void finalise(JobContext context, Session progressSession, Node content, JobStatus status,
			String errorMessage, String resultDetail, long processed) {
		try {
			// Drop whatever an interrupted progress write left pending so the
			// final state is exactly what is set here.
			try {
				progressSession.refresh(false);
			} catch (Throwable ignore) {}
			JobNodes.setStatus(content, status);
			if (errorMessage != null && status != JobStatus.COMPLETED) {
				content.setProperty(JobNodes.PROP_ERROR_MESSAGE, errorMessage);
			}
			if (resultDetail != null) {
				content.setProperty(JobNodes.PROP_RESULT_DETAIL, resultDetail);
			}
			if (processed >= 0) {
				content.setProperty(JobNodes.PROP_ITEMS_PROCESSED, processed);
			}
			content.setProperty(JobNodes.PROP_FINISHED_AT, Calendar.getInstance());
			progressSession.save();
		} catch (Throwable ex) {
			context.getLogger().error("Could not finalise provisioning job " + fJobId + " as " + status, ex);
		}
	}

	/**
	 * Bridges the applier to the job record: phases and the total are saved
	 * as they come, entries in throttled batches, and cancellation comes from
	 * the job's abort flag (including an abort requested on another node).
	 */
	private class Progress implements ProvisioningApplier.Monitor {
		private static final long SAVE_BATCH_MILLIS = 1000L;

		private final JobContext fContext;
		private final Session fProgressSession;
		private final Node fContent;
		private long fCount;
		private long fLastSavedAt = System.currentTimeMillis();

		private Progress(JobContext context, Session progressSession, Node content) {
			fContext = context;
			fProgressSession = progressSession;
			fContent = content;
		}

		@Override
		public void phase(String phase) {
			try {
				fContent.setProperty(JobNodes.PROP_PHASE, phase);
				fContent.setProperty(JobNodes.PROP_ITEMS_PROCESSED, fCount);
				save();
			} catch (Throwable ex) {
				failedWrite(ex);
			}
		}

		@Override
		public void total(int entries) {
			try {
				fContent.setProperty(JobNodes.PROP_ITEMS_TOTAL, (long) entries);
				save();
			} catch (Throwable ex) {
				failedWrite(ex);
			}
		}

		@Override
		public void worked() {
			fCount++;
			if ((System.currentTimeMillis() - fLastSavedAt) < SAVE_BATCH_MILLIS) {
				return;
			}
			try {
				fContent.setProperty(JobNodes.PROP_ITEMS_PROCESSED, fCount);
				save();
			} catch (Throwable ex) {
				failedWrite(ex);
			}
		}

		@Override
		public boolean isCancelled() {
			return fContext.isAborted();
		}

		private void save() throws Exception {
			fProgressSession.save();
			fLastSavedAt = System.currentTimeMillis();
		}

		// A progress write must never fail the work.
		private void failedWrite(Throwable ex) {
			fContext.getLogger().warn("Could not write provisioning job progress: " + fJobId, ex);
			try {
				fProgressSession.refresh(false);
			} catch (Throwable ignore) {}
		}
	}

}
