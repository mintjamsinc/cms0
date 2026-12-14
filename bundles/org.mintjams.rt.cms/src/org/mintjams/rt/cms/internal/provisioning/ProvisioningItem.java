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

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the provisioner did with one entry of a descriptor, as a
 * {@link Provisioner.Listener} hears it.
 *
 * <p>The outcome is one of:</p>
 * <ul>
 * <li>{@link #CREATED} — the namespace, role, group, user or node did not exist
 * and was created; for an extension, the item was added to the folder's
 * {@code .extensions.yml};</li>
 * <li>{@link #EXISTED} — it was there already and was left as it is (an existing
 * user keeps its groups, roles and password); for a node, every access
 * control entry was there too;</li>
 * <li>{@link #ACL_ADDED} — the node was there and access control entries were
 * added to it;</li>
 * <li>{@link #SKIPPED} — nothing was done and the provisioning went on: a
 * reference to a group or role that does not exist, the access control of a
 * node that does not exist and cannot be created, an extension that could not
 * be added;</li>
 * <li>{@link #FAILED} — the entry failed, and the provisioning stopped there.</li>
 * </ul>
 */
public final class ProvisioningItem {

	public static final String CREATED = "created";
	public static final String EXISTED = "existed";
	public static final String ACL_ADDED = "aclAdded";
	public static final String SKIPPED = "skipped";
	public static final String FAILED = "failed";

	private final String fSource;
	private final String fSection;
	private final String fKey;
	private final String fOutcome;
	private final Map<String, Object> fDetails = new LinkedHashMap<>();
	private String fNote;
	private String fReason;

	ProvisioningItem(String source, String section, String key, String outcome) {
		fSource = source;
		fSection = section;
		fKey = key;
		fOutcome = outcome;
	}

	/** The descriptor the entry came from, as the caller named it, or {@code null}. */
	public String getSource() {
		return fSource;
	}

	/** The section of the entry: namespaces, roles, groups, users, nodes or extensions. */
	public String getSection() {
		return fSection;
	}

	/** The prefix of a namespace, the id of a principal, the path of a node or folder. */
	public String getKey() {
		return fKey;
	}

	public String getOutcome() {
		return fOutcome;
	}

	/** Why the item was skipped or failed, or what was left unchanged; {@code null} when there is nothing to say. */
	public String getNote() {
		return fNote;
	}

	/**
	 * A code for the note, for a reader that shows it in another language:
	 * {@code existingUserUnchanged}, {@code unknownRole}, {@code unknownGroup},
	 * {@code noPrimaryType}, {@code extensionName} or
	 * {@code extensionNotAdded}; {@code null} for a failure, whose note is the
	 * error.
	 */
	public String getReason() {
		return fReason;
	}

	ProvisioningItem note(String note) {
		fNote = note;
		return this;
	}

	ProvisioningItem note(String reason, String note) {
		fReason = reason;
		fNote = note;
		return this;
	}

	ProvisioningItem detail(String name, Object value) {
		fDetails.put(name, value);
		return this;
	}

	public Map<String, Object> toMap() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("section", fSection);
		m.put("key", fKey);
		m.put("outcome", fOutcome);
		m.putAll(fDetails);
		if (fReason != null) {
			m.put("reason", fReason);
		}
		if (fNote != null) {
			m.put("note", fNote);
		}
		return m;
	}

	@Override
	public String toString() {
		return fSection + " " + fKey + ": " + fOutcome + (fNote != null ? " (" + fNote + ")" : "");
	}

}
