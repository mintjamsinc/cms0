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
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.mintjams.script.resource.Resource;
import org.mintjams.script.resource.ResourceException;
import org.mintjams.script.resource.Session;
import org.mintjams.tools.lang.Cause;
import org.snakeyaml.engine.v2.api.Dump;
import org.snakeyaml.engine.v2.api.DumpSettings;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.common.FlowStyle;

/**
 * When each descriptor was last applied from Tasks, one small YAML file per
 * descriptor:
 *
 * <pre>
 * /var/lib/provisioning/applied/&lt;source&gt;/&lt;name&gt;   sha256, appliedAt, appliedBy, jobId
 * </pre>
 *
 * <p>A record is written only when an application succeeds (state
 * {@code applied}): a refused or failed application leaves the previous record
 * as it was. Comparing a record's SHA-256 with the descriptor's tells whether
 * the descriptor has changed since. The area is the platform's: closed to
 * everyone but administrators, and no descriptor or package may write there.</p>
 */
public final class ProvisioningRecords {

	/** The area of the records, closed to everyone but administrators. */
	public static final String AREA = "/var/lib/provisioning";
	/** The folder of the application records, one sub-folder per source. */
	public static final String ROOT = AREA + "/applied";

	/** A descriptor that has no record: never applied from Tasks. */
	public static final String NOT_APPLIED = "notApplied";
	/** The descriptor is the one last applied from Tasks. */
	public static final String APPLIED = "applied";
	/** The descriptor has changed since it was last applied from Tasks. */
	public static final String CHANGED = "changed";

	private final Session fSession;

	public ProvisioningRecords(Session session) {
		fSession = session;
	}

	static String recordPath(String source, String name) {
		return ROOT + "/" + source + "/" + name;
	}

	/** The record of the descriptor, or {@code null} when it was never applied from Tasks (or the record cannot be read). */
	@SuppressWarnings("unchecked")
	public Record get(String source, String name) {
		if (!ProvisioningDescriptors.isDescriptorName(name)) {
			return null;
		}
		try {
			Resource file = fSession.getResource(recordPath(source, name));
			if (!file.exists() || file.isCollection()) {
				return null;
			}
			Object document = new Load(LoadSettings.builder().build()).loadFromString(file.getContent());
			if (!(document instanceof Map)) {
				return null;
			}
			Map<String, Object> m = (Map<String, Object>) document;
			return new Record(string(m.get("sha256")), string(m.get("appliedAt")), string(m.get("appliedBy")),
					string(m.get("jobId")));
		} catch (Throwable ex) {
			return null;
		}
	}

	/** Records that the descriptor with this SHA-256 has just been applied, and commits. */
	public void write(String source, String name, String sha256, String appliedBy, String jobId) throws IOException {
		if (!ProvisioningDescriptors.isDescriptorName(name)) {
			return;
		}
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("sha256", sha256);
		m.put("appliedAt", Instant.now().toString());
		m.put("appliedBy", appliedBy);
		if (jobId != null) {
			m.put("jobId", jobId);
		}
		String text = new Dump(DumpSettings.builder().setDefaultFlowStyle(FlowStyle.BLOCK).build()).dumpToString(m);
		try {
			Resource file = fSession.getResource(recordPath(source, name));
			Resource parent = file.getParent();
			if (!parent.exists()) {
				createFolders(parent);
			}
			if (!file.exists()) {
				file.createFile();
			}
			file.write(text);
			fSession.commit();
		} catch (ResourceException ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	private static void createFolders(Resource folder) throws ResourceException {
		Resource parent = folder.getParent();
		if (!parent.exists()) {
			createFolders(parent);
		}
		folder.createFolder();
	}

	private static String string(Object value) {
		return (value != null) ? value.toString() : null;
	}

	/** The state of a descriptor with this SHA-256 against its record: {@link #NOT_APPLIED}, {@link #APPLIED} or {@link #CHANGED}. */
	public static String state(Record record, String sha256) {
		if (record == null) {
			return NOT_APPLIED;
		}
		return (record.getSha256() != null && record.getSha256().equalsIgnoreCase(String.valueOf(sha256))) ? APPLIED
				: CHANGED;
	}

	/** One descriptor's last application from Tasks. */
	public static final class Record {
		private final String fSha256;
		private final String fAppliedAt;
		private final String fAppliedBy;
		private final String fJobId;

		private Record(String sha256, String appliedAt, String appliedBy, String jobId) {
			fSha256 = sha256;
			fAppliedAt = appliedAt;
			fAppliedBy = appliedBy;
			fJobId = jobId;
		}

		public String getSha256() {
			return fSha256;
		}

		public Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("sha256", fSha256);
			m.put("appliedAt", fAppliedAt);
			m.put("appliedBy", fAppliedBy);
			m.put("jobId", fJobId);
			return m;
		}
	}

}
