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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.pkg.Finding;
import org.mintjams.rt.cms.internal.pkg.checks.ProvisioningCheck;
import org.mintjams.script.resource.Resource;
import org.mintjams.script.resource.Session;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;

/**
 * The provisioning descriptors an administrator can apply from Tasks, read
 * from the two places they are kept:
 *
 * <ul>
 * <li>{@link #DISK} — {@code <workspace>/etc/jcr/provisioning/} on the file
 * system, the folder the deployment at boot also applies;</li>
 * <li>{@link #REPOSITORY} — {@value #REPOSITORY_FOLDER} in the workspace,
 * which is applied only when an administrator chooses a descriptor there.</li>
 * </ul>
 *
 * <p>Only the {@code *.yml} / {@code *.yaml} files directly in each folder are
 * read, at most {@value #MAX_PER_SOURCE} of them (by name) and each at most
 * {@value #MAX_SIZE} bytes. Every descriptor is checked as a package's
 * descriptors are ({@link ProvisioningCheck}), and carries the SHA-256 of its
 * bytes so that an application can refuse one that has changed since it was
 * looked at, and its last application from Tasks ({@link ProvisioningRecords})
 * with whether it has changed since.</p>
 */
public final class ProvisioningDescriptors {

	/** The descriptors in the workspace's folder on the file system. */
	public static final String DISK = "disk";
	/** The descriptors in the repository folder of the workspace. */
	public static final String REPOSITORY = "repository";

	/** The repository folder of the descriptors applied from Tasks. */
	public static final String REPOSITORY_FOLDER = "/etc/jcr/provisioning";
	/** The folder of the descriptors on the file system, relative to the workspace directory. */
	public static final String DISK_FOLDER = "etc/jcr/provisioning";

	/** The most descriptors read from one place. */
	public static final int MAX_PER_SOURCE = 100;
	/** The largest descriptor read, in bytes. */
	public static final long MAX_SIZE = 256 * 1024;

	/** How a reserved-path finding names the one applying the descriptor. */
	private static final String WHO = "A descriptor applied from Tasks";

	private final Session fSession;
	private final ProvisioningRecords fRecords;

	public ProvisioningDescriptors(Session session) {
		fSession = session;
		fRecords = new ProvisioningRecords(session);
	}

	/** The descriptors of both places, disk first, each place by name. */
	public Listing list() throws IOException {
		Listing listing = new Listing();
		listDisk(listing);
		listRepository(listing);
		return listing;
	}

	/**
	 * Reads one descriptor again, as it is now. Returns {@code null} when there
	 * is no such descriptor; a name that is not one of a descriptor in the
	 * folder (a path, another extension) is never read.
	 */
	public Descriptor read(String source, String name) throws IOException {
		if (!isDescriptorName(name)) {
			return null;
		}
		if (DISK.equals(source)) {
			Path file = diskFolder().resolve(name);
			if (!Files.isRegularFile(file)) {
				return null;
			}
			return readDisk(file);
		}
		if (REPOSITORY.equals(source)) {
			try {
				Resource file = fSession.getResource(REPOSITORY_FOLDER + "/" + name);
				if (!file.exists() || file.isCollection()) {
					return null;
				}
				return readRepository(file);
			} catch (IOException ex) {
				throw ex;
			} catch (Throwable ex) {
				throw Cause.create(ex).wrap(IOException.class);
			}
		}
		return null;
	}

	/** The workspace's descriptor folder on the file system. */
	public Path diskFolder() {
		return CmsService.getWorkspacePath(fSession.getWorkspace().getName()).resolve(DISK_FOLDER);
	}

	private void listDisk(Listing listing) throws IOException {
		Path folder = diskFolder();
		if (!Files.isDirectory(folder)) {
			return;
		}
		List<Path> files;
		try (Stream<Path> stream = Files.list(folder)) {
			files = stream
					.filter(Files::isRegularFile)
					.filter(p -> isDescriptorName(p.getFileName().toString()))
					.sorted((a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString()))
					.collect(Collectors.toList());
		}
		if (files.size() > MAX_PER_SOURCE) {
			listing.fTruncated.add(DISK);
			files = files.subList(0, MAX_PER_SOURCE);
		}
		for (Path file : files) {
			listing.fDescriptors.add(readDisk(file));
		}
	}

	private void listRepository(Listing listing) throws IOException {
		try {
			Resource folder = fSession.getResource(REPOSITORY_FOLDER);
			if (!folder.exists() || !folder.isCollection()) {
				return;
			}
			List<Resource> files = new ArrayList<>();
			for (Resource.ResourceIterator i = folder.list(); i.hasNext();) {
				Resource r = i.next();
				if (!r.isCollection() && isDescriptorName(r.getName())) {
					files.add(r);
				}
			}
			files.sort((a, b) -> {
				try {
					return a.getName().compareTo(b.getName());
				} catch (Throwable ex) {
					return 0;
				}
			});
			if (files.size() > MAX_PER_SOURCE) {
				listing.fTruncated.add(REPOSITORY);
				files = files.subList(0, MAX_PER_SOURCE);
			}
			for (Resource file : files) {
				listing.fDescriptors.add(readRepository(file));
			}
		} catch (IOException ex) {
			throw ex;
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	private Descriptor readDisk(Path file) throws IOException {
		Descriptor d = new Descriptor(DISK, file.getFileName().toString(), DISK_FOLDER + "/" + file.getFileName());
		d.fSize = Files.size(file);
		d.fLastModified = new Date(Files.getLastModifiedTime(file).toMillis());
		if (d.fSize > MAX_SIZE) {
			d.tooLarge();
		} else {
			d.read(Files.readAllBytes(file));
		}
		d.fLastApplied = fRecords.get(d.fSource, d.fName);
		return d;
	}

	private Descriptor readRepository(Resource file) throws Exception {
		Descriptor d = new Descriptor(REPOSITORY, file.getName(), file.getPath());
		d.fSize = file.getContentLength();
		d.fLastModified = file.getLastModified();
		d.fLastModifiedBy = file.getLastModifiedBy();
		if (d.fSize > MAX_SIZE) {
			d.tooLarge();
		} else {
			d.read(file.getContentAsByteArray());
		}
		d.fLastApplied = fRecords.get(d.fSource, d.fName);
		return d;
	}

	/** A plain file name ending in .yml or .yaml: never a path. */
	static boolean isDescriptorName(String name) {
		if (Strings.isEmpty(name) || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.startsWith(".")) {
			return false;
		}
		String lower = name.toLowerCase();
		return lower.endsWith(".yml") || lower.endsWith(".yaml");
	}

	/** The descriptors of both places, and which places held more than {@value #MAX_PER_SOURCE}. */
	public static final class Listing {
		private final List<Descriptor> fDescriptors = new ArrayList<>();
		private final List<String> fTruncated = new ArrayList<>();

		public List<Descriptor> getDescriptors() {
			return fDescriptors;
		}

		public Map<String, Object> toMap(boolean withText) {
			Map<String, Object> m = new LinkedHashMap<>();
			List<Map<String, Object>> descriptors = new ArrayList<>();
			for (Descriptor d : fDescriptors) {
				descriptors.add(d.toMap(withText));
			}
			m.put("descriptors", descriptors);
			m.put("truncated", fTruncated);
			m.put("maxPerSource", MAX_PER_SOURCE);
			m.put("maxSize", MAX_SIZE);
			return m;
		}
	}

	/** One descriptor: where it is, its bytes' SHA-256, what the checks found. */
	public static final class Descriptor {
		private final String fSource;
		private final String fName;
		private final String fLocation;
		private long fSize;
		private Date fLastModified;
		private String fLastModifiedBy;
		private String fSha256;
		private String fText;
		private Map<String, Object> fDocument;
		private final List<Finding> fFindings = new ArrayList<>();
		private ProvisioningRecords.Record fLastApplied;

		private Descriptor(String source, String name, String location) {
			fSource = source;
			fName = name;
			fLocation = location;
		}

		private void tooLarge() {
			fFindings.add(Finding.error("provisioning.tooLarge",
					"The descriptor is larger than " + MAX_SIZE + " bytes: " + fName, fName));
		}

		private void read(byte[] bytes) throws IOException {
			fSha256 = sha256(bytes);
			fText = new String(bytes, StandardCharsets.UTF_8);
			fDocument = ProvisioningCheck.check(fName, fText, WHO, fFindings);
		}

		/** {@link #DISK} or {@link #REPOSITORY}. */
		public String getSource() {
			return fSource;
		}

		public String getName() {
			return fName;
		}

		/** {@code source:name}, which names the descriptor in a selection and in a result. */
		public String getId() {
			return fSource + ":" + fName;
		}

		/** The SHA-256 of the bytes, in hex; {@code null} when the descriptor was too large to read. */
		public String getSha256() {
			return fSha256;
		}

		/** The descriptor's mapping; {@code null} when it is empty, unreadable or too large. */
		public Map<String, Object> getDocument() {
			return fDocument;
		}

		public List<Finding> getFindings() {
			return fFindings;
		}

		/** True when no check found an error. */
		public boolean isOk() {
			for (Finding f : fFindings) {
				if (f.isError()) {
					return false;
				}
			}
			return true;
		}

		public Map<String, Object> toMap(boolean withText) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("id", getId());
			m.put("source", fSource);
			m.put("name", fName);
			m.put("location", fLocation);
			m.put("size", fSize);
			m.put("lastModified", fLastModified != null ? fLastModified.toInstant().toString() : null);
			m.put("lastModifiedBy", fLastModifiedBy);
			m.put("sha256", fSha256);
			m.put("applied", ProvisioningRecords.state(fLastApplied, fSha256));
			m.put("lastApplied", (fLastApplied != null) ? fLastApplied.toMap() : null);
			m.put("ok", isOk());
			Map<String, Object> sections = new LinkedHashMap<>();
			if (fDocument != null) {
				for (String section : Provisioner.SECTIONS) {
					Object value = fDocument.get(section);
					if (value instanceof List) {
						sections.put(section, ((List<?>) value).size());
					}
				}
			}
			m.put("sections", sections);
			List<Map<String, Object>> findings = new ArrayList<>();
			for (Finding f : fFindings) {
				findings.add(f.toMap());
			}
			m.put("findings", findings);
			if (withText) {
				m.put("text", fText);
			}
			return m;
		}
	}

	private static String sha256(byte[] bytes) throws IOException {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
			StringBuilder hex = new StringBuilder(digest.length * 2);
			for (byte b : digest) {
				hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
			}
			return hex.toString();
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

}
