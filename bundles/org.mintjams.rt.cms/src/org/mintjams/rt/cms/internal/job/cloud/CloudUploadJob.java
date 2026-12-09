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

package org.mintjams.rt.cms.internal.job.cloud;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Calendar;

import javax.jcr.Node;
import javax.jcr.Session;

import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.connections.cloud.CloudEntry;
import org.mintjams.rt.cms.internal.connections.cloud.CloudFiles;
import org.mintjams.rt.cms.internal.connections.cloud.CloudProvider;
import org.mintjams.rt.cms.internal.job.Job;
import org.mintjams.rt.cms.internal.job.JobContext;
import org.mintjams.rt.cms.internal.job.JobNodes;
import org.mintjams.rt.cms.internal.job.JobStatus;
import org.mintjams.rt.cms.internal.upload.Uploads;
import org.mintjams.script.ConsentRequiredException;

import com.google.gson.Gson;

/**
 * Sends a file to a folder of the user's drive as a background job, so a
 * long upload neither holds a request open nor is lost when the browser
 * moves on. What is sent is a repository file or folder (as
 * {@code exportCloudFile} sends it), bytes the browser staged
 * ({@code uploadId}), or a file a script wrote to this node's temporary
 * directory ({@code Connections.startUpload}); the staged bytes and the
 * temporary file are discarded once the job ends, however it ends.
 *
 * <h2>Progress</h2>
 * For a file, {@code itemsTotal} is its size in bytes and
 * {@code itemsProcessed} the bytes the provider has read; for a folder they
 * count its files. On completion {@link JobNodes#PROP_RESULT_DETAIL} holds the
 * written entry as the JSON of GraphQL's {@code CloudEntry}.
 *
 * <h2>Failure</h2>
 * {@link JobNodes#PROP_ERROR_MESSAGE} holds what the user is told: the
 * provider's own words, or, when the account has to be linked or the files
 * bundle granted, the {@link ConsentRequiredException} message, which starts
 * with {@code consent_required}. A job that dies with its node is failed by
 * the restart, like every job, and is not run again: the upload could be
 * written twice.
 *
 * <h2>Who</h2>
 * The repository is read in a session of the requesting user, and the token
 * is the user's.
 */
public class CloudUploadJob implements Job {

	public static final String TYPE = "cloudUpload";

	/** Progress is saved at most once per this many milliseconds. */
	private static final long SAVE_INTERVAL_MILLIS = 1000L;

	private static final Gson GSON = new Gson();

	private final String fJobId;
	private final String fWorkspaceName;
	private final String fUserId;
	private final String fProviderId;
	private final String fPath;
	private final String fUploadId;
	private final Path fFile;
	private final String fDriveId;
	private final String fFolderId;
	private final String fName;
	private final String fMimeType;
	private final boolean fConvert;
	private final CloudFiles.Conflict fConflict;

	private CloudUploadJob(String jobId, String workspaceName, String userId, String providerId, String path,
			String uploadId, Path file, String driveId, String folderId, String name, String mimeType, boolean convert,
			CloudFiles.Conflict conflict) {
		fJobId = jobId;
		fWorkspaceName = workspaceName;
		fUserId = userId;
		fProviderId = providerId;
		fPath = path;
		fUploadId = uploadId;
		fFile = file;
		fDriveId = driveId;
		fFolderId = folderId;
		fName = name;
		fMimeType = mimeType;
		fConvert = convert;
		fConflict = conflict;
	}

	/** A job sending the repository file or folder at {@code path}. */
	public static CloudUploadJob ofNode(String jobId, String workspaceName, String userId, String providerId,
			String path, String driveId, String folderId, String name, boolean convert, CloudFiles.Conflict conflict) {
		return new CloudUploadJob(jobId, workspaceName, userId, providerId, path, null, null, driveId, folderId, name,
				null, convert, conflict);
	}

	/** A job sending the bytes staged under {@code uploadId}, as a file of the name and type. */
	public static CloudUploadJob ofUpload(String jobId, String workspaceName, String userId, String providerId,
			String uploadId, String driveId, String folderId, String name, String mimeType, boolean convert,
			CloudFiles.Conflict conflict) {
		return new CloudUploadJob(jobId, workspaceName, userId, providerId, null, uploadId, null, driveId, folderId,
				name, mimeType, convert, conflict);
	}

	/**
	 * A job sending a file of this node's temporary directory as a file of the
	 * name and type; the job deletes it when it ends.
	 */
	public static CloudUploadJob ofFile(String jobId, String workspaceName, String userId, String providerId,
			Path file, String driveId, String folderId, String name, String mimeType, boolean convert,
			CloudFiles.Conflict conflict) {
		return new CloudUploadJob(jobId, workspaceName, userId, providerId, null, null, file, driveId, folderId,
				name, mimeType, convert, conflict);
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
		try {
			run(context);
		} finally {
			if (fUploadId != null) {
				try {
					Uploads.get().discard(fUploadId, fUserId, fWorkspaceName);
				} catch (Throwable ex) {
					context.getLogger().warn("Could not discard the staged upload " + fUploadId + " of job " + fJobId,
							ex);
				}
			}
			if (fFile != null) {
				try {
					Files.deleteIfExists(fFile);
				} catch (Throwable ex) {
					context.getLogger().warn("Could not delete the temporary file " + fFile + " of job " + fJobId, ex);
				}
			}
		}
	}

	private void run(JobContext context) throws Exception {
		Session progressSession = context.getProgressSession();
		Node fileNode = JobNodes.getJobNode(progressSession, fJobId);
		if (fileNode == null) {
			context.getLogger().warn("Job node missing for cloud upload job " + fJobId + "; aborting.");
			return;
		}
		Node content = JobNodes.getContent(fileNode);

		JobNodes.setStatus(content, JobStatus.RUNNING);
		content.setProperty(JobNodes.PROP_STARTED_AT, Calendar.getInstance());
		progressSession.save();

		if (context.isAborted()) {
			finalise(context, progressSession, content, JobStatus.ABORTED, null, null);
			return;
		}

		Progress progress = new Progress(context, progressSession, content);
		CloudEntry entry;
		try {
			entry = send(context, progress);
		} catch (Throwable ex) {
			if (context.isAborted() || ex instanceof CloudFiles.CancelledException) {
				finalise(context, progressSession, content, JobStatus.ABORTED, null, null);
				return;
			}
			String message = messageOf(ex);
			if (ex instanceof ConsentRequiredException || ex instanceof IllegalArgumentException
					|| ex instanceof CloudProvider.CloudException) {
				context.getLogger().info("Cloud upload job " + fJobId + " failed: " + message);
			} else {
				context.getLogger().error("Cloud upload job " + fJobId + " failed.", ex);
			}
			finalise(context, progressSession, content, JobStatus.FAILED, message, null);
			return;
		}
		finalise(context, progressSession, content, JobStatus.COMPLETED, null, GSON.toJson(entry.toMap()));
		context.getLogger().info("Cloud upload job " + fJobId + " wrote to " + fProviderId + ": user=" + fUserId
				+ " " + ((fPath != null) ? "path=" + fPath : "name=" + fName));
	}

	private CloudEntry send(JobContext context, Progress progress) throws Exception {
		Session session = context.getJobSession();
		if (fPath != null) {
			if (!session.nodeExists(fPath)) {
				throw new IllegalArgumentException("The file " + fPath + " does not exist.");
			}
			Node node = session.getNode(fPath);
			// A folder counts its files; a file its bytes.
			progress.fCountFiles = JCRs.isFolder(node);
			progress.total(progress.fCountFiles ? CloudFiles.countFiles(node) : JCRs.getContentLength(node));
			return CloudFiles.exportNode(session, fProviderId, fPath, fDriveId, fFolderId, fName, fConvert, fConflict,
					progress);
		}
		if (fFile != null) {
			long length = Files.size(fFile);
			progress.total(length);
			return CloudFiles.exportContent(fUserId, fProviderId, fDriveId, fFolderId, fName, fMimeType,
					() -> {
						progress.restart();
						return Files.newInputStream(fFile);
					}, length, fConvert, fConflict, progress);
		}
		Uploads uploads = Uploads.get();
		if (!uploads.isLocal(fUploadId)) {
			// Staged on another node: copied here first, at the speed of the
			// network between the nodes, so that the owner is not held while
			// the provider takes its time.
			Path copy = Files.createTempFile(CmsService.getTemporaryDirectoryPath(), "cloud-upload-", ".bin");
			try {
				try (InputStream in = uploads.open(fUploadId, fUserId, fWorkspaceName, -1L)) {
					Files.copy(in, copy, StandardCopyOption.REPLACE_EXISTING);
				}
				try {
					uploads.discard(fUploadId, fUserId, fWorkspaceName);
				} catch (Throwable ex) {
					context.getLogger().info("Could not discard the staged upload " + fUploadId + " of job " + fJobId
							+ " on its node; it is removed when it expires: " + ex.getMessage());
				}
				long length = Files.size(copy);
				progress.total(length);
				return CloudFiles.exportContent(fUserId, fProviderId, fDriveId, fFolderId, fName, fMimeType,
						() -> {
							progress.restart();
							return Files.newInputStream(copy);
						}, length, fConvert, fConflict, progress);
			} finally {
				Files.deleteIfExists(copy);
			}
		}
		long length = uploads.completeSize(fUploadId, fUserId, fWorkspaceName, -1L);
		progress.total(length);
		return CloudFiles.exportContent(fUserId, fProviderId, fDriveId, fFolderId, fName, fMimeType,
				() -> {
					progress.restart();
					return uploads.open(fUploadId, fUserId, fWorkspaceName, -1L);
				}, length, fConvert, fConflict, progress);
	}

	/** What the user is told, in the words {@code exportCloudFile} uses for the same failures. */
	private String messageOf(Throwable ex) {
		if (ex instanceof ConsentRequiredException) {
			return ex.getMessage();
		}
		if (ex instanceof CloudProvider.CloudException) {
			return CloudFiles.displayName(fProviderId) + " refused: " + ex.getMessage();
		}
		if (ex instanceof IOException) {
			return CloudFiles.displayName(fProviderId) + " could not be reached: " + ex.getMessage();
		}
		return (ex.getMessage() != null) ? ex.getMessage() : ex.getClass().getName();
	}

	private void finalise(JobContext context, Session progressSession, Node content, JobStatus status,
			String errorMessage, String resultDetail) {
		try {
			// Drop whatever an interrupted progress write left pending so the
			// final state is exactly what is set here.
			try {
				progressSession.refresh(false);
			} catch (Throwable ignore) {}
			JobNodes.setStatus(content, status);
			if (errorMessage != null) {
				content.setProperty(JobNodes.PROP_ERROR_MESSAGE, errorMessage);
			}
			if (resultDetail != null) {
				content.setProperty(JobNodes.PROP_RESULT_DETAIL, resultDetail);
				content.setProperty(JobNodes.PROP_ITEMS_PROCESSED,
						JobNodes.getLong(content, JobNodes.PROP_ITEMS_TOTAL, 0L));
			}
			content.setProperty(JobNodes.PROP_FINISHED_AT, Calendar.getInstance());
			progressSession.save();
		} catch (Throwable ex) {
			context.getLogger().error("Could not finalise cloud upload job " + fJobId + " as " + status, ex);
		}
	}

	/**
	 * Bridges the export to the job record: bytes (or files) are saved at most
	 * once a second, and a stop comes from the job's abort flag (including an
	 * abort requested on another cluster node).
	 */
	private class Progress implements CloudFiles.Monitor {
		private final JobContext fContext;
		private final Session fProgressSession;
		private final Node fContent;
		private boolean fCountFiles;
		private long fTotal;
		private long fCount;
		private long fLastSavedAt = System.currentTimeMillis();

		private Progress(JobContext context, Session progressSession, Node content) {
			fContext = context;
			fProgressSession = progressSession;
			fContent = content;
		}

		void total(long total) {
			fTotal = total;
			try {
				fContent.setProperty(JobNodes.PROP_ITEMS_TOTAL, total);
				fContent.setProperty(JobNodes.PROP_ITEMS_PROCESSED, 0L);
				save();
			} catch (Throwable ex) {
				failedWrite(ex);
			}
		}

		/** The content is read again from the start (the call is made once more with a fresh token). */
		void restart() {
			fCount = 0;
		}

		@Override
		public void sent(long count) {
			if (!fCountFiles) {
				worked(count, null);
			}
		}

		@Override
		public void fileDone(String path) {
			if (fCountFiles) {
				worked(1, path);
			}
		}

		@Override
		public boolean isCancelled() {
			return fContext.isAborted();
		}

		private void worked(long count, String path) {
			fCount += count;
			if (System.currentTimeMillis() - fLastSavedAt < SAVE_INTERVAL_MILLIS) {
				return;
			}
			try {
				// A call made once more reads a file again; never report more than the whole.
				fContent.setProperty(JobNodes.PROP_ITEMS_PROCESSED, Math.min(fCount, fTotal));
				if (path != null) {
					fContent.setProperty(JobNodes.PROP_CURRENT_PATH, path);
				}
				save();
			} catch (Throwable ex) {
				failedWrite(ex);
			}
		}

		private void save() throws Exception {
			fProgressSession.save();
			fLastSavedAt = System.currentTimeMillis();
		}

		// A progress write must never fail the work.
		private void failedWrite(Throwable ex) {
			fContext.getLogger().warn("Could not write cloud upload job progress: " + fJobId, ex);
			try {
				fProgressSession.refresh(false);
			} catch (Throwable ignore) {}
		}
	}

}
