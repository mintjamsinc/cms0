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

package org.mintjams.rt.cms.internal.seed;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.pkg.Finding;
import org.mintjams.rt.cms.internal.pkg.InstallResult;
import org.mintjams.rt.cms.internal.pkg.InstalledPackage;
import org.mintjams.rt.cms.internal.pkg.PackageCheck;
import org.mintjams.rt.cms.internal.pkg.PackageChecks;
import org.mintjams.rt.cms.internal.pkg.PackageInstaller;
import org.mintjams.rt.cms.internal.pkg.PackageManifest;
import org.mintjams.rt.cms.internal.pkg.PackageRecords;
import org.mintjams.rt.cms.internal.pkg.PackageSource;
import org.mintjams.rt.cms.internal.pkg.Semver;
import org.mintjams.rt.cms.internal.pkg.UninstallInspection;
import org.mintjams.rt.cms.internal.pkg.checks.PlatformVersionCheck;
import org.mintjams.script.resource.Resource;
import org.mintjams.script.resource.Session;

/**
 * Installs the packages the image bundles into a workspace, at every start.
 *
 * <p>The seed carries the bundled packages in {@code packages/}: one ZIP per
 * package, named {@code <id>-<version>.zip}, and a list, {@code PACKAGES},
 * with one line per package:</p>
 * <pre>
 * &lt;id&gt; &lt;version&gt; &lt;sha256 of the ZIP&gt; &lt;workspaces&gt;
 * </pre>
 * <p>where {@code workspaces} is {@code all} or the name of the one workspace
 * the package goes into. Lines starting with {@code #} are comments.</p>
 *
 * <p>For each package of the list that goes into the workspace:</p>
 * <ul>
 * <li>not installed: it is installed;</li>
 * <li>installed in an older version: it is upgraded;</li>
 * <li>installed in the same or a newer version (one updated from the portal):
 * it is left alone.</li>
 * </ul>
 * <p>A package the image placed at an earlier start and no longer bundles is
 * uninstalled, unless another installed package requires it: then it stays,
 * and is tried again at the next start. What the image placed is recorded in
 * the workspace ({@value #APPLIED_PACKAGES_PATH}), beside the record of the
 * seed's files.</p>
 *
 * <p>The installer runs the same checks as an administrator's installation,
 * except that of {@code requires.platform}: a bundled package is built with the
 * image that carries it. A package that fails is logged and tried again at the
 * next start; the others go on, and the start is never stopped.</p>
 */
public final class BundledPackageDeployer {

	/** The folder of the seed that holds the bundled packages. */
	public static final String PACKAGES_FOLDER = "packages";
	/** The list of the bundled packages, in {@link #PACKAGES_FOLDER}. */
	public static final String PACKAGES_FILE = "PACKAGES";
	/** The packages the image placed in the workspace at the last start. */
	public static final String APPLIED_PACKAGES_PATH = "/var/seed/PACKAGES";
	/** The workspaces column for a package that goes into every workspace. */
	public static final String ALL_WORKSPACES = "all";

	private static final Pattern DIGEST_PATTERN = Pattern.compile("[0-9a-f]{64}");

	/** One line of {@code PACKAGES}. */
	public static final class Entry {
		private final String fId;
		private final String fVersion;
		private final String fDigest;
		private final String fWorkspaces;

		Entry(String id, String version, String digest, String workspaces) {
			fId = id;
			fVersion = version;
			fDigest = digest;
			fWorkspaces = workspaces;
		}

		public String getId() {
			return fId;
		}

		public String getVersion() {
			return fVersion;
		}

		/** The SHA-256 of the ZIP, in lower-case hexadecimal. */
		public String getDigest() {
			return fDigest;
		}

		/** {@value BundledPackageDeployer#ALL_WORKSPACES} or the name of a workspace. */
		public String getWorkspaces() {
			return fWorkspaces;
		}

		public String getFileName() {
			return fId + "-" + fVersion + ".zip";
		}

		public boolean appliesTo(String workspaceName) {
			return ALL_WORKSPACES.equals(fWorkspaces) || fWorkspaces.equals(workspaceName);
		}
	}

	private final Session fSession;
	private final Path fPackagesPath;

	private BundledPackageDeployer(Session session, Path seedPath) {
		fSession = session;
		fPackagesPath = seedPath.resolve(PACKAGES_FOLDER);
	}

	/**
	 * Returns a deployer for the workspace of the given session, or
	 * {@code null} when no seed is configured.
	 */
	public static BundledPackageDeployer create(Session session) {
		Path seedPath = SeedDeployer.getSeedPath();
		if (seedPath == null) {
			return null;
		}
		return new BundledPackageDeployer(session, seedPath);
	}

	/**
	 * Reads the list of the packages the image bundles, in its order. A seed
	 * without the list bundles no package.
	 */
	public static List<Entry> readBundled(Path seedPath) throws IOException {
		Path listPath = seedPath.resolve(PACKAGES_FOLDER).resolve(PACKAGES_FILE);
		if (!Files.isRegularFile(listPath)) {
			return Collections.emptyList();
		}
		return parse(Files.readString(listPath, StandardCharsets.UTF_8), listPath.toString());
	}

	/**
	 * The ids of the packages the running image bundles for the given
	 * workspace: those it keeps up to date at every start and that cannot be
	 * uninstalled. Empty outside the container image.
	 */
	public static Set<String> readBundledIds(String workspaceName) throws IOException {
		Path seedPath = SeedDeployer.getSeedPath();
		if (seedPath == null) {
			return Collections.emptySet();
		}
		Set<String> ids = new LinkedHashSet<>();
		for (Entry e : readBundled(seedPath)) {
			if (e.appliesTo(workspaceName)) {
				ids.add(e.getId());
			}
		}
		return Collections.unmodifiableSet(ids);
	}

	/** Parses {@code PACKAGES}; throws for a line that is not an entry. */
	static List<Entry> parse(String text, String source) throws IOException {
		List<Entry> entries = new ArrayList<>();
		Set<String> ids = new LinkedHashSet<>();
		for (String raw : text.split("\n")) {
			String line = raw.trim();
			if (line.isEmpty() || line.startsWith("#")) {
				continue;
			}
			String[] fields = line.split("\\s+");
			if (fields.length != 4
					|| !PackageManifest.ID_PATTERN.matcher(fields[0]).matches()
					|| Semver.tryParse(fields[1]) == null
					|| !DIGEST_PATTERN.matcher(fields[2]).matches()
					|| fields[3].isEmpty()) {
				throw new IOException("Invalid line in " + source + ": " + raw);
			}
			if (!ids.add(fields[0])) {
				throw new IOException("The package is listed twice in " + source + ": " + fields[0]);
			}
			entries.add(new Entry(fields[0], fields[1], fields[2], fields[3]));
		}
		return entries;
	}

	/**
	 * Brings the bundled packages of the workspace in line with the image.
	 * Never throws: whatever fails is logged, and tried again at the next
	 * start.
	 */
	public void deploy() {
		long started = System.currentTimeMillis();
		String workspaceName = fSession.getWorkspace().getName();
		try {
			List<Entry> bundled = new ArrayList<>();
			for (Entry e : readBundled(fPackagesPath.getParent())) {
				if (e.appliesTo(workspaceName)) {
					bundled.add(e);
				}
			}
			Map<String, String> applied = readApplied();
			PackageRecords records = new PackageRecords(fSession);
			PackageInstaller installer = new PackageInstaller(fSession, checks());
			String by = fSession.getUserID();

			// 1. Uninstall what the image placed before and no longer bundles,
			//    first, so that a package taking over its paths finds them free.
			Set<String> bundledIds = new LinkedHashSet<>();
			for (Entry e : bundled) {
				bundledIds.add(e.getId());
			}
			Map<String, String> kept = new LinkedHashMap<>();
			List<String> dropped = new ArrayList<>();
			for (Map.Entry<String, String> e : applied.entrySet()) {
				if (bundledIds.contains(e.getKey())) {
					continue;
				}
				if (records.get(e.getKey()) == null) {
					continue; // gone already
				}
				dropped.add(e.getKey());
			}
			int removed = 0;
			if (!dropped.isEmpty()) {
				try {
					removed = uninstall(installer, dropped, by, applied, kept);
				} catch (Throwable ex) {
					// Those that did go have no record any more and drop out
					// of the record at the next start.
					for (String id : dropped) {
						kept.putIfAbsent(id, applied.get(id));
					}
					CmsService.getLogger(getClass()).error("Packages no longer bundled with the image could not be uninstalled from workspace '"
							+ workspaceName + "'; they are tried again at the next start: " + describe(ex));
				}
			}

			// 2. Install or upgrade, in the order of the list. A package that
			//    requires one listed after it is tried again once the others
			//    are in.
			List<Entry> pending = new ArrayList<>();
			int unchanged = 0;
			for (Entry e : bundled) {
				InstalledPackage installed = records.get(e.getId());
				if (installed != null && !isOlder(installed.getVersion(), e.getVersion())) {
					if (!installed.getVersion().equals(e.getVersion())) {
						CmsService.getLogger(getClass()).info("Bundled package " + e.getId() + " " + e.getVersion()
								+ " left alone in workspace '" + workspaceName + "': version " + installed.getVersion()
								+ " is installed.");
					}
					unchanged++;
					continue;
				}
				pending.add(e);
			}
			int installedCount = 0;
			int upgraded = 0;
			Map<String, String> failures = new LinkedHashMap<>();
			boolean progress = true;
			while (progress && !pending.isEmpty()) {
				progress = false;
				failures.clear();
				for (Entry e : new ArrayList<>(pending)) {
					try {
						InstallResult result = install(installer, e, by);
						pending.remove(e);
						progress = true;
						if (result.getPreviousVersion() == null) {
							installedCount++;
						} else {
							upgraded++;
						}
					} catch (Throwable ex) {
						failures.put(e.getId() + " " + e.getVersion(), describe(ex));
					}
				}
			}
			for (Map.Entry<String, String> e : failures.entrySet()) {
				CmsService.getLogger(getClass()).error("Bundled package " + e.getKey()
						+ " could not be installed in workspace '" + workspaceName + "'; it is tried again at the next start: "
						+ e.getValue());
			}

			// 3. Record what the image placed: every package it bundles for
			//    the workspace, and those it dropped that had to stay.
			Map<String, String> record = new LinkedHashMap<>();
			for (Entry e : bundled) {
				record.put(e.getId(), e.getVersion());
			}
			record.putAll(kept);
			writeApplied(record);

			CmsService.getLogger(getClass()).info("Bundled package deployment finished in workspace '" + workspaceName
					+ "': " + installedCount + " installed, " + upgraded + " upgraded, " + removed + " removed, "
					+ unchanged + " unchanged, " + failures.size() + " failed ("
					+ ((System.currentTimeMillis() - started) / 1000) + " seconds).");
		} catch (Throwable ex) {
			try {
				fSession.rollback();
			} catch (Throwable ignore) {}
			CmsService.getLogger(getClass()).error("Bundled package deployment failed in workspace '" + workspaceName
					+ "'; it is tried again at the next start.", ex);
		}
	}

	/** The default checks, without that of {@code requires.platform}. */
	private static List<PackageCheck> checks() {
		List<PackageCheck> checks = new ArrayList<>();
		for (PackageCheck check : PackageChecks.defaults()) {
			if (!(check instanceof PlatformVersionCheck)) {
				checks.add(check);
			}
		}
		return checks;
	}

	private InstallResult install(PackageInstaller installer, Entry e, String by) throws Exception {
		PackageSource source = PackageSource.ofFile(fPackagesPath.resolve(e.getFileName()));
		if (!source.exists()) {
			throw new IOException("The image has no file " + e.getFileName() + ".");
		}
		String digest = source.digest();
		if (!digest.equalsIgnoreCase(e.getDigest())) {
			throw new IOException("The file " + e.getFileName() + " does not match its SHA-256 in " + PACKAGES_FILE + ".");
		}
		// Silently: what the image brings is the platform's own, and nobody
		// asked for it, so the Webtop does not announce its apps to its users.
		return installer.install(source, by, digest, PackageInstaller.Monitor.NONE, true);
	}

	/**
	 * Uninstalls the dropped packages: all together, or, when that is refused,
	 * each that can go on its own. Those that cannot go are put in
	 * {@code kept} with the version recorded for them.
	 *
	 * @return how many were uninstalled
	 */
	private int uninstall(PackageInstaller installer, List<String> dropped, String by, Map<String, String> applied,
			Map<String, String> kept) throws IOException {
		String workspaceName = fSession.getWorkspace().getName();
		if (installer.inspectUninstall(dropped).isOk()) {
			installer.uninstall(dropped, by);
			return dropped.size();
		}

		int removed = 0;
		for (String id : dropped) {
			UninstallInspection inspection = installer.inspectUninstall(List.of(id));
			if (inspection.isOk()) {
				installer.uninstall(List.of(id), by);
				removed++;
				continue;
			}
			StringBuilder sb = new StringBuilder();
			for (Finding f : inspection.getErrors()) {
				sb.append(' ').append(f.getMessage());
			}
			CmsService.getLogger(getClass()).warn("Package " + id + " is no longer bundled with the image but stays in workspace '"
					+ workspaceName + "'; it is tried again at the next start:" + sb);
			kept.put(id, applied.get(id));
		}
		return removed;
	}

	private static boolean isOlder(String installed, String bundled) {
		Semver a = Semver.tryParse(installed);
		Semver b = Semver.tryParse(bundled);
		if (a == null || b == null) {
			return !bundled.equals(installed);
		}
		return a.compareTo(b) < 0;
	}

	private static String describe(Throwable ex) {
		String message = ex.getMessage();
		return (message == null || message.isEmpty()) ? ex.getClass().getName() : message;
	}

	/** The record of the last start: package id to the version the image had. */
	private Map<String, String> readApplied() throws Exception {
		Map<String, String> applied = new LinkedHashMap<>();
		Resource resource = fSession.getResource(APPLIED_PACKAGES_PATH);
		if (!resource.exists()) {
			return applied;
		}
		for (String raw : resource.getContent().split("\n")) {
			String[] fields = raw.trim().split("\\s+");
			if (fields.length >= 2 && !fields[0].startsWith("#")) {
				applied.put(fields[0], fields[1]);
			}
		}
		return applied;
	}

	private void writeApplied(Map<String, String> record) throws Exception {
		StringBuilder sb = new StringBuilder();
		for (Map.Entry<String, String> e : record.entrySet()) {
			sb.append(e.getKey()).append(' ').append(e.getValue()).append('\n');
		}
		String content = sb.toString();
		Resource resource = fSession.getResource(APPLIED_PACKAGES_PATH);
		if (!resource.exists()) {
			if (content.isEmpty()) {
				return;
			}
			resource.createFile();
		} else if (content.equals(resource.getContent())) {
			return;
		}
		resource.write(content);
		fSession.commit();
	}

}
