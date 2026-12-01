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

package org.mintjams.rt.cms.internal.localservice;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.Session;

import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;
import org.osgi.framework.BundleContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;

/**
 * Runs the local services that declare a {@code process} (see
 * {@link LocalServices}) on this node: each node runs its own copy, as a
 * child process of the CMS.
 *
 * <p>Every few seconds the declarations are compared with what runs:
 *
 * <ul>
 * <li><b>Files.</b> The folder {@code process.files} names in the system
 * workspace is copied to this node's local directory
 * ({@code <local>/local-services/<name>/v-<digest>}), every file made
 * executable, and {@code process.prepare} run once in the copy (unpacking an
 * archive, say). A folder that changes — a package upgrade — is copied anew
 * and the service restarted on it; older copies are removed.</li>
 * <li><b>Process.</b> {@code process.command} runs in the copy with a clean
 * environment: the CMS's own environment (database passwords, initial
 * passwords) is not passed on. What the service needs is given as
 * {@code CMS_SERVICE_*} variables (name, host, port, mount point, home and
 * work directories), {@code CMS_PUBLIC_BASE_URL} and
 * {@code CMS_CALLBACK_URL}, plus {@code process.env}. Its output goes to
 * {@code <local>/local-services/<name>/work/process.log}.</li>
 * <li><b>Health.</b> With {@code process.health}, the service counts as
 * running once that path answers 200, and is restarted when it stops
 * answering, or when it never starts answering within three minutes.</li>
 * <li><b>Restart.</b> A process that ends is started again after a delay that
 * doubles with each failure in a row (5 seconds up to 5 minutes).</li>
 * <li><b>Stop.</b> When the bundle stops (the CMS shuts down), the
 * declaration goes away, or the service is no longer enabled on this node
 * (the administrator's settings, see {@link LocalServices}), the process gets
 * SIGTERM and {@code stopTimeout} seconds to end; then it and every process
 * it started are killed. A service that is not enabled is
 * {@link State#DISABLED}: what the node kept for it stays, for when it is
 * enabled again.</li>
 * <li><b>Removal.</b> When no declaration names a {@code process} for the
 * service any more — its package was uninstalled — this node's directory of
 * the service ({@code <local>/local-services/<name>}: the copies and the work
 * directory) is removed, also on a node that was down at the time.</li>
 * </ul>
 *
 * <p><b>Memory.</b> The services share the node with the CMS's own JVM. What
 * they may take together is worked out once ({@link LocalServiceMemory}) and
 * shared equally among the services this node runs. A service that declares
 * its {@code workers} — the processes it starts for its work, one for each
 * piece of it — is given no more work than fits its share: {@link #admit}
 * answers whether there is room for one more worker, and is asked before a
 * document is opened in an editor.
 *
 * <p>Each change of state is posted as {@value #TOPIC_STATE_CHANGED} with the
 * properties {@code service}, {@code state}, {@code pid}, {@code restarts} and
 * {@code message}, on this node only.
 *
 * <p>The declarations live in the system workspace's {@code /etc}, which only
 * administrators and packages they install can write: a declared command runs
 * with the CMS's own user, as a deployed script does.
 */
@Component(immediate = true)
public class LocalServiceSupervisor {

	public static final String TOPIC_STATE_CHANGED = "org/mintjams/rt/cms/localservice/STATE_CHANGED";

	public enum State { STARTING, RUNNING, STOPPING, STOPPED, FAILED, DISABLED }

	private static final String SYSTEM_WORKSPACE = "system";
	private static final long RECONCILE_SECONDS = 5;
	private static final Duration START_GRACE = Duration.ofMinutes(3);
	private static final Duration PREPARE_TIMEOUT = Duration.ofMinutes(15);
	private static final int HEALTH_FAILURES_BEFORE_RESTART = 3;
	private static final long MAX_BACKOFF_SECONDS = 300;
	/** What a process is given to end when its declaration, and with it its {@code stopTimeout}, is gone. */
	private static final int DEFAULT_STOP_TIMEOUT_SECONDS = 30;
	private static final long MAX_LOG_BYTES = 10L * 1024 * 1024;
	/** At most this many processes of one service are listed in its status. */
	private static final int MAX_PROCESSES = 200;
	/**
	 * How long an admitted piece of work is waited for: a page has to load,
	 * and a worker to be started, before it shows among the processes. Until
	 * then, or until this has passed, it is counted as a worker already.
	 */
	private static final long RESERVATION_MILLIS = 30_000;
	private static final HttpClient CLIENT = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(3))
			.build();

	private static volatile LocalServiceSupervisor fInstance;

	private BundleContext fBundleContext;
	private ScheduledExecutorService fExecutor;
	private final Map<String, Managed> fManaged = new ConcurrentHashMap<>();
	/** The configuration this node's directories were last cleaned up for. Supervisor thread only. */
	private LocalServices fCleanedUpFor;

	@Activate
	void activate(BundleContext bc) {
		fBundleContext = bc;
		fExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "local-service-supervisor");
			t.setDaemon(true);
			return t;
		});
		fExecutor.scheduleWithFixedDelay(this::reconcileSafely, RECONCILE_SECONDS, RECONCILE_SECONDS, TimeUnit.SECONDS);
		fInstance = this;
	}

	@Deactivate
	void deactivate() {
		fInstance = null;
		fExecutor.shutdownNow();
		try {
			fExecutor.awaitTermination(30, TimeUnit.SECONDS);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
		List<Thread> stoppers = new ArrayList<>();
		for (Managed m : fManaged.values()) {
			Thread t = new Thread(() -> m.stop("The CMS is stopping."), "local-service-stop-" + m.fName);
			t.start();
			stoppers.add(t);
		}
		for (Thread t : stoppers) {
			try {
				t.join(120_000);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		}
		fManaged.clear();
	}

	/** The state of every service this node runs, for the dashboard and operators. */
	public static List<Map<String, Object>> getStatus() {
		LocalServiceSupervisor self = fInstance;
		List<Map<String, Object>> list = new ArrayList<>();
		if (self == null) {
			return list;
		}
		for (Managed m : new TreeMap<>(self.fManaged).values()) {
			list.add(m.status());
		}
		return list;
	}

	/**
	 * When the process of a service this node runs was started; null when this
	 * node does not run the service, or it is not running. What the service
	 * said before then was said by an earlier process.
	 */
	public static Instant getStartedAt(String name) {
		LocalServiceSupervisor self = fInstance;
		Managed m = (self == null) ? null : self.fManaged.get(name);
		return (m == null || m.fProcess == null) ? null : m.fStartedAt;
	}

	/**
	 * Asks for room for one more worker of the service — one more open
	 * document, for an editor — on this node. Null when nothing limits the
	 * service here: this node does not run it, it declares no workers, or the
	 * node's memory is not known. An admission is counted at once, until its
	 * worker shows, so that requests arriving together are not all let in on
	 * the same room.
	 */
	public static Admission admit(String name) {
		LocalServiceSupervisor self = fInstance;
		Managed m = (self == null) ? null : self.fManaged.get(name);
		return (m == null) ? null : m.admit();
	}

	/** The answer to {@link #admit}. */
	public static final class Admission {
		private final boolean fAdmitted;
		private final int fWorkers;
		private final long fCounted;
		private final int fLimit;

		private Admission(boolean admitted, int workers, long counted, int limit) {
			fAdmitted = admitted;
			fWorkers = workers;
			fCounted = counted;
			fLimit = limit;
		}

		/** Whether there was room. */
		public boolean isAdmitted() {
			return fAdmitted;
		}

		/** The workers that ran when asked. */
		public int getWorkers() {
			return fWorkers;
		}

		/**
		 * What counted against the limit when asked: the workers that ran — more,
		 * when they took more memory than declared — and the work admitted whose
		 * worker had not shown yet.
		 */
		public long getCounted() {
			return fCounted;
		}

		/** How many may run at a time on this node. */
		public int getLimit() {
			return fLimit;
		}
	}

	private void reconcileSafely() {
		try {
			if (!CmsService.isAvailable()) {
				return;
			}
			LocalServices services = LocalServices.get();
			Set<String> declared = new HashSet<>();
			for (LocalServices.Service service : services.getDeclaredServices()) {
				if (service.getProcess() == null) {
					continue;
				}
				declared.add(service.getName());
				Managed m = fManaged.computeIfAbsent(service.getName(), Managed::new);
				if (!service.isEnabled()) {
					m.disable(service);
					continue;
				}
				m.reconcile(service);
				m.lookForAdmitted();
			}
			for (String name : new ArrayList<>(fManaged.keySet())) {
				if (!declared.contains(name)) {
					Managed m = fManaged.remove(name);
					m.stop("The service is no longer declared.");
				}
			}
			// Once per configuration, and only for one that was read whole: a
			// file that cannot be read hides its service, it does not end it.
			if (services != fCleanedUpFor && services.isComplete()) {
				fCleanedUpFor = services;
				removeUndeclared(services.getProcessNames());
			}
		} catch (Throwable ex) {
			Log.error("Local service supervision failed", ex);
		}
	}

	/**
	 * Removes this node's directory of every service that no declaration names
	 * a process for any more: the service's package was uninstalled, now or
	 * while this node was down. A process the CMS left behind there is stopped
	 * first.
	 */
	private void removeUndeclared(Set<String> processNames) {
		Path root = localPath().resolve("local-services");
		if (!Files.isDirectory(root)) {
			return;
		}
		List<Path> directories;
		try (Stream<Path> entries = Files.list(root)) {
			directories = entries.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).toList();
		} catch (IOException ex) {
			Log.warn("{} could not be listed: {}", root, ex.getMessage());
			return;
		}
		for (Path directory : directories) {
			String name = directory.getFileName().toString();
			if (processNames.contains(name)) {
				continue;
			}
			try {
				killLeftover(name, directory.resolve("work"), DEFAULT_STOP_TIMEOUT_SECONDS);
				deleteTree(directory);
				Log.info("Local service '{}' is no longer declared: {} was removed.", name, directory);
			} catch (Throwable ex) {
				Log.warn("Local service '{}' is no longer declared, but {} could not be removed: {}", name, directory,
						ex.getMessage());
			}
		}
	}

	/** How many services share this node's memory: those not disabled here. */
	private int sharing() {
		int n = 0;
		for (Managed m : fManaged.values()) {
			if (m.fState != State.DISABLED) {
				n++;
			}
		}
		return Math.max(1, n);
	}

	/** This node's local directory, resolved as the repository resolves it. */
	private Path localPath() {
		return LocalServices.localPath();
	}

	private String httpPort() {
		String port = fBundleContext.getProperty("org.osgi.service.http.port");
		return (port == null || port.isBlank()) ? "8080" : port.trim();
	}

	/** One supervised service. Touched by the supervisor thread only, except {@link #stop}. */
	private final class Managed {
		private final String fName;
		private LocalServices.Service fService;
		private volatile LocalServices.ProcessSpec fSpec;
		private String fFilesKey;
		private Path fHome;
		private volatile Process fProcess;
		private volatile State fState = State.STOPPED;
		private volatile String fMessage = "";
		private volatile Instant fSince = Instant.now();
		private volatile Instant fStartedAt;
		private volatile int fRestarts;
		private int fFailures;
		private int fHealthFailures;
		private long fNextStartMillis;
		/** Admitted work whose worker has not shown yet, oldest first: when each stops being waited for. */
		private final List<Long> fReservations = new ArrayList<>();
		/** The workers that ran when last looked. Guarded by {@link #fReservations}. */
		private int fWorkersSeen;

		Managed(String name) {
			fName = name;
		}

		Path base() {
			return localPath().resolve("local-services").resolve(fName);
		}

		Path work() {
			return base().resolve("work");
		}

		synchronized void reconcile(LocalServices.Service service) {
			LocalServices.ProcessSpec spec = service.getProcess();
			String filesKey;
			try {
				filesKey = (spec.getFiles() == null) ? "" : filesKey(spec.getFiles());
			} catch (Throwable ex) {
				setState(State.FAILED, "The files could not be read: " + ex.getMessage());
				return;
			}
			boolean changed = !spec.equals(fSpec) || !filesKey.equals(fFilesKey) || fService == null
					|| !fService.getAuthority().equals(service.getAuthority())
					|| !String.valueOf(fService.getCallbackUrl()).equals(String.valueOf(service.getCallbackUrl()));
			if (changed) {
				if (fProcess != null) {
					stop("The declaration or its files changed.");
				}
				fService = service;
				fSpec = spec;
				fFilesKey = filesKey;
				fHome = null;
				fFailures = 0;
				fNextStartMillis = 0;
			}

			Process process = fProcess;
			if (process == null || !process.isAlive()) {
				if (process != null) {
					fProcess = null;
					fFailures++;
					fRestarts++;
					fNextStartMillis = System.currentTimeMillis() + backoffMillis();
					setState(State.FAILED, "The process ended with exit code " + process.exitValue() + "; it is started again in "
							+ (backoffMillis() / 1000) + " s.");
				}
				if (System.currentTimeMillis() >= fNextStartMillis) {
					start();
				}
				return;
			}

			if (fSpec.getHealth() == null) {
				if (fState == State.STARTING) {
					setState(State.RUNNING, "pid " + process.pid());
				}
				return;
			}
			if (healthy()) {
				fHealthFailures = 0;
				if (fState != State.RUNNING) {
					fFailures = 0;
					setState(State.RUNNING, "pid " + process.pid());
				}
				return;
			}
			if (fState == State.STARTING) {
				if (Duration.between(fStartedAt, Instant.now()).compareTo(START_GRACE) > 0) {
					restart("It did not answer within " + START_GRACE.toMinutes() + " minutes of starting.");
				}
				return;
			}
			if (++fHealthFailures >= HEALTH_FAILURES_BEFORE_RESTART) {
				restart("It stopped answering.");
			}
		}

		private void restart(String reason) {
			Log.warn("Restarting local service '{}': {}", fName, reason);
			stop(reason);
			fFailures++;
			fRestarts++;
			fNextStartMillis = System.currentTimeMillis() + backoffMillis();
		}

		/** Not enabled on this node: stopped; what the node kept for it stays, for when it is enabled again. */
		synchronized void disable(LocalServices.Service service) {
			String reason = "Not enabled on this node: " + service.getSettingsPath() + ".";
			if (fProcess != null) {
				stop(reason);
			}
			// Enabled again, it starts afresh.
			fService = null;
			fSpec = null;
			fHome = null;
			fFailures = 0;
			fNextStartMillis = 0;
			if (fState != State.DISABLED) {
				setState(State.DISABLED, reason);
			}
		}

		private long backoffMillis() {
			long seconds = 5L << Math.min(Math.max(fFailures - 1, 0), 10);
			return Math.min(seconds, MAX_BACKOFF_SECONDS) * 1000;
		}

		private void start() {
			try {
				killLeftover(fName, work(), fSpec.getStopTimeoutSeconds());
				if (fHome == null) {
					fHome = materialize();
				}
				Path work = work();
				Files.createDirectories(work.resolve("tmp"));
				Path log = work.resolve("process.log");
				if (Files.exists(log) && Files.size(log) > MAX_LOG_BYTES) {
					Files.move(log, work.resolve("process.log.1"), StandardCopyOption.REPLACE_EXISTING);
				}
				ProcessBuilder pb = new ProcessBuilder(resolve(fSpec.getCommand()))
						.directory(fHome.toFile())
						.redirectErrorStream(true)
						.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
				environment(pb.environment());
				Process process = pb.start();
				fProcess = process;
				fStartedAt = Instant.now();
				fHealthFailures = 0;
				Files.writeString(work.resolve("process.pid"), process.pid() + " "
						+ process.info().startInstant().map(Instant::toString).orElse(""), StandardCharsets.UTF_8);
				Log.info("Local service '{}' started: pid {}", fName, process.pid());
				Load load = load(List.of());
				Log.info("Local service '{}': memory for the local services of this node: {}{}{}", fName, LocalServiceMemory.get(),
						(sharing() > 1) ? ", shared by " + sharing() + " services" : "",
						(load.fWorkerLimit != null) ? "; up to " + load.fWorkerLimit + " workers at a time" : "");
				setState(State.STARTING, "pid " + process.pid());
			} catch (Throwable ex) {
				fFailures++;
				fNextStartMillis = System.currentTimeMillis() + backoffMillis();
				Log.error("Local service '" + fName + "' could not be started", ex);
				setState(State.FAILED, "It could not be started: " + ex.getMessage());
			}
		}

		/** Stops the process and everything it started. Safe from any thread. */
		void stop(String reason) {
			Process process = fProcess;
			if (process == null) {
				return;
			}
			setState(State.STOPPING, reason);
			terminate(process.toHandle(), fSpec.getStopTimeoutSeconds());
			fProcess = null;
			try {
				Files.deleteIfExists(work().resolve("process.pid"));
			} catch (IOException ignore) {
			}
			Log.info("Local service '{}' stopped: {}", fName, reason);
			setState(State.STOPPED, reason);
		}

		private boolean healthy() {
			try {
				HttpResponse<Void> response = CLIENT.send(HttpRequest.newBuilder(URI.create("http://"
						+ fService.getAuthority() + fService.getMountPath() + fSpec.getHealth()))
						.timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.discarding());
				return response.statusCode() == 200;
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return false;
			} catch (Throwable ex) {
				return false;
			}
		}

		/** Copies the declared files to this node (once per version) and prepares the copy. */
		private Path materialize() throws Exception {
			Path base = base();
			Files.createDirectories(base);
			if (fSpec.getFiles() == null) {
				Path home = base.resolve("home");
				Files.createDirectories(home);
				return home;
			}
			Path home = base.resolve("v-" + fFilesKey);
			if (Files.exists(home.resolve(".ready"))) {
				return home;
			}
			deleteTree(home);
			Files.createDirectories(home);
			setState(State.STARTING, "Copying the files.");
			Session session = CmsService.getRepository().login(new CmsServiceCredentials(), SYSTEM_WORKSPACE);
			try {
				copyFolder(session.getNode(fSpec.getFiles()), home);
			} finally {
				session.logout();
			}
			if (!fSpec.getPrepare().isEmpty()) {
				setState(State.STARTING, "Preparing the files.");
				ProcessBuilder pb = new ProcessBuilder(resolve(fSpec.getPrepare(), home))
						.directory(home.toFile())
						.redirectErrorStream(true)
						.redirectOutput(ProcessBuilder.Redirect.to(base.resolve("prepare.log").toFile()));
				environment(pb.environment(), home);
				Process prepare = pb.start();
				if (!prepare.waitFor(PREPARE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
					terminate(prepare.toHandle(), 5);
					throw new IOException("The preparation did not end within " + PREPARE_TIMEOUT.toMinutes() + " minutes.");
				}
				if (prepare.exitValue() != 0) {
					throw new IOException("The preparation ended with exit code " + prepare.exitValue() + " (see "
							+ base.resolve("prepare.log") + ").");
				}
			}
			Files.writeString(home.resolve(".ready"), Instant.now().toString(), StandardCharsets.UTF_8);
			// The copies of earlier versions are not needed any more.
			try (Stream<Path> entries = Files.list(base)) {
				for (Path p : (Iterable<Path>) entries::iterator) {
					if (p.getFileName().toString().startsWith("v-") && !p.equals(home)) {
						deleteTree(p);
					}
				}
			}
			return home;
		}

		private void copyFolder(Node folder, Path target) throws Exception {
			boolean posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
			NodeIterator it = folder.getNodes();
			while (it.hasNext()) {
				Node child = it.nextNode();
				Path path = target.resolve(child.getName()).normalize();
				if (!path.startsWith(target)) {
					continue;
				}
				if (JCRs.isFile(child)) {
					try (InputStream in = JCRs.getContentAsStream(child)) {
						Files.copy(in, path, StandardCopyOption.REPLACE_EXISTING);
					}
					if (posix) {
						Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-x---"));
					}
				} else if (JCRs.isFolder(child)) {
					Files.createDirectories(path);
					copyFolder(child, path);
				}
			}
		}

		/** A digest of the folder's file names, sizes and modification times: changes when the files do. */
		private String filesKey(String folderPath) throws Exception {
			Session session = CmsService.getRepository().login(new CmsServiceCredentials(), SYSTEM_WORKSPACE);
			try {
				MessageDigest digest = MessageDigest.getInstance("SHA-256");
				collectKey(session.getNode(folderPath), "", digest);
				StringBuilder hex = new StringBuilder();
				byte[] bytes = digest.digest();
				for (int i = 0; i < 8; i++) {
					hex.append(String.format("%02x", bytes[i] & 0xff));
				}
				return hex.toString();
			} finally {
				session.logout();
			}
		}

		private void collectKey(Node folder, String prefix, MessageDigest digest) throws Exception {
			List<Node> children = new ArrayList<>();
			NodeIterator it = folder.getNodes();
			while (it.hasNext()) {
				children.add(it.nextNode());
			}
			children.sort(Comparator.comparing(n -> {
				try {
					return n.getName();
				} catch (Exception ex) {
					return "";
				}
			}));
			for (Node child : children) {
				String rel = prefix + "/" + child.getName();
				if (JCRs.isFile(child)) {
					digest.update((rel + "|" + JCRs.getContentLength(child) + "|" + JCRs.getLastModified(child).getTime() + "\n")
							.getBytes(StandardCharsets.UTF_8));
				} else if (JCRs.isFolder(child)) {
					collectKey(child, rel, digest);
				}
			}
		}

		private List<String> resolve(List<String> args) {
			return resolve(args, fHome);
		}

		private List<String> resolve(List<String> args, Path home) {
			List<String> resolved = new ArrayList<>();
			for (String a : args) {
				resolved.add(placeholders(a, home));
			}
			return resolved;
		}

		private String placeholders(String s, Path home) {
			return s.replace("${home}", home.toString())
					.replace("${work}", work().toString())
					.replace("${port}", String.valueOf(fService.getPort()))
					.replace("${mount}", fService.getMountPath());
		}

		private void environment(Map<String, String> env) {
			environment(env, fHome);
		}

		/** A clean environment: nothing of the CMS's own, only what the service is given. */
		private void environment(Map<String, String> env, Path home) {
			env.clear();
			env.put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
			env.put("HOME", work().toString());
			env.put("TMPDIR", work().resolve("tmp").toString());
			env.put("LANG", "C.UTF-8");
			String tz = System.getenv("TZ");
			if (tz != null) {
				env.put("TZ", tz);
			}
			env.put("CMS_SERVICE_NAME", fName);
			env.put("CMS_SERVICE_HOST", fService.getHost());
			env.put("CMS_SERVICE_PORT", String.valueOf(fService.getPort()));
			env.put("CMS_SERVICE_MOUNT", fService.getMountPath());
			env.put("CMS_SERVICE_HOME", home.toString());
			env.put("CMS_SERVICE_WORK", work().toString());
			String publicBaseUrl = System.getenv("CMS_PUBLIC_BASE_URL");
			env.put("CMS_PUBLIC_BASE_URL", (publicBaseUrl == null) ? "http://localhost:" + httpPort() : publicBaseUrl);
			env.put("CMS_CALLBACK_URL", (fService.getCallbackUrl() != null) ? fService.getCallbackUrl()
					: "http://127.0.0.1:" + httpPort());
			for (Map.Entry<String, String> e : fSpec.getEnvironment().entrySet()) {
				env.put(e.getKey(), placeholders(e.getValue(), home));
			}
		}

		private void setState(State state, String message) {
			if (state != fState) {
				fSince = Instant.now();
			}
			fState = state;
			fMessage = (message == null) ? "" : message;
			Map<String, Object> props = new HashMap<>();
			props.put("service", fName);
			props.put("state", state.name());
			Process process = fProcess;
			props.put("pid", (process == null) ? -1L : process.pid());
			props.put("restarts", fRestarts);
			props.put("message", fMessage);
			try {
				CmsService.postEvent(TOPIC_STATE_CHANGED, props);
			} catch (Throwable ignore) {
				// Best effort: the state is kept either way.
			}
		}

		Map<String, Object> status() {
			Map<String, Object> m = new LinkedHashMap<>();
			Process process = fProcess;
			m.put("service", fName);
			m.put("state", fState.name());
			m.put("since", fSince.toString());
			m.put("pid", (process == null) ? null : process.pid());
			m.put("startedAt", (fStartedAt == null || process == null) ? null : fStartedAt.toString());
			m.put("restarts", fRestarts);
			m.put("message", fMessage);
			m.put("version", fFilesKey);
			List<Map<String, Object>> processes = (process == null) ? List.of() : processes(process.toHandle());
			m.put("processes", processes);
			Load load = load(processes);
			m.put("memoryLimit", load.fMemoryLimit);
			m.put("workers", load.fWorkers);
			m.put("workerLimit", load.fWorkerLimit);
			return m;
		}

		/** What the service may take on this node, against the given processes of it. */
		private Load load(List<Map<String, Object>> processes) {
			LocalServices.ProcessSpec spec = fSpec;
			long share = LocalServiceMemory.get().share(sharing());
			Long memoryLimit = (share < 0) ? null : share;
			if (spec == null || spec.getWorkerName() == null) {
				return new Load(memoryLimit, null, null, 0);
			}
			int workers = 0;
			long used = 0;
			boolean usedKnown = !processes.isEmpty();
			for (Map<String, Object> p : processes) {
				if (String.valueOf(p.get("name")).startsWith(spec.getWorkerName())) {
					workers++;
				}
				if (p.get("memory") instanceof Long) {
					used += (Long) p.get("memory");
				} else {
					usedKnown = false;
				}
			}
			Integer workerLimit = (share < 0) ? null
					: (int) Math.min(Integer.MAX_VALUE, Math.max(0, (share - spec.getMemory()) / spec.getWorkerMemory()));
			// Workers that take more than declared count as more than one each:
			// the limit is on the memory, of which the number is an estimate.
			int counted = workers;
			if (usedKnown) {
				counted = (int) Math.min(Integer.MAX_VALUE,
						Math.max(workers, (used - spec.getMemory()) / spec.getWorkerMemory()));
			}
			return new Load(memoryLimit, workers, workerLimit, counted);
		}

		/**
		 * Takes note of the workers that run: those that showed since the last
		 * look are the oldest admissions arriving, which are then not waited for
		 * any more; neither are those waited for long enough.
		 */
		private void seen(int workers) {
			long now = System.currentTimeMillis();
			fReservations.removeIf(expiry -> expiry <= now);
			for (int shown = workers - fWorkersSeen; shown > 0 && !fReservations.isEmpty(); shown--) {
				fReservations.remove(0);
			}
			fWorkersSeen = workers;
		}

		/**
		 * While admitted work is waited for, looks whether its workers have
		 * shown. The supervisor does so every few seconds, so that work which
		 * comes and goes between two requests for room does not keep counting.
		 */
		void lookForAdmitted() {
			Process process = fProcess;
			LocalServices.ProcessSpec spec = fSpec;
			synchronized (fReservations) {
				if (fReservations.isEmpty()) {
					return;
				}
				if (process == null || spec == null || spec.getWorkerName() == null) {
					fReservations.clear();
					return;
				}
				seen(countWorkers(process.toHandle(), spec.getWorkerName()));
			}
		}

		Admission admit() {
			Process process = fProcess;
			if (process == null) {
				return null;
			}
			// One request at a time: each sees what the one before it was given.
			synchronized (fReservations) {
				Load load = load(processes(process.toHandle()));
				if (load.fWorkerLimit == null) {
					return null;
				}
				seen(load.fWorkers);
				long counted = (long) load.fCounted + fReservations.size();
				if (counted >= load.fWorkerLimit) {
					return new Admission(false, load.fWorkers, counted, load.fWorkerLimit);
				}
				fReservations.add(System.currentTimeMillis() + RESERVATION_MILLIS);
				return new Admission(true, load.fWorkers, counted + 1, load.fWorkerLimit);
			}
		}
	}

	/** How many of the process's descendants are workers: their names start with the given one. */
	private static int countWorkers(ProcessHandle root, String name) {
		return (int) root.descendants().limit(MAX_PROCESSES)
				.filter(h -> h.isAlive() && processName(h).startsWith(name)).count();
	}

	/** A service's share of the node's memory and what that makes in workers, against what runs. */
	private static final class Load {
		/** What the service may take, in bytes; null when it is not limited. */
		final Long fMemoryLimit;
		/** The workers that run; null when the service declares none. */
		final Integer fWorkers;
		/** How many may run at a time; null when not limited. */
		final Integer fWorkerLimit;
		/** The workers as they count against the limit: their number, or more when they take more than declared. */
		final int fCounted;

		Load(Long memoryLimit, Integer workers, Integer workerLimit, int counted) {
			fMemoryLimit = memoryLimit;
			fWorkers = workers;
			fWorkerLimit = workerLimit;
			fCounted = counted;
		}
	}

	/**
	 * The process and every process it started, with their names and the
	 * memory each takes. A service that runs one process per document shows
	 * its documents here (as {@code worker_<n>}, say).
	 */
	private static List<Map<String, Object>> processes(ProcessHandle root) {
		List<ProcessHandle> handles = new ArrayList<>();
		handles.add(root);
		root.descendants().limit(MAX_PROCESSES).forEach(handles::add);
		List<Map<String, Object>> list = new ArrayList<>();
		for (ProcessHandle h : handles) {
			if (!h.isAlive()) {
				continue;
			}
			Map<String, Object> p = new LinkedHashMap<>();
			p.put("pid", h.pid());
			p.put("parentPid", h.parent().map(ProcessHandle::pid).orElse(null));
			p.put("name", processName(h));
			ProcessHandle.Info info = h.info();
			p.put("command", info.command().orElse(null));
			p.put("arguments", info.arguments().map(List::of).orElse(null));
			p.put("startedAt", info.startInstant().map(Instant::toString).orElse(null));
			p.put("memory", proportionalMemory(h.pid()));
			list.add(p);
		}
		return list;
	}

	/** The name the process gave itself (Linux), else the file name of its executable. */
	private static String processName(ProcessHandle h) {
		Path comm = Path.of("/proc", String.valueOf(h.pid()), "comm");
		try {
			if (Files.isReadable(comm)) {
				return Files.readString(comm, StandardCharsets.UTF_8).trim();
			}
		} catch (IOException ignore) {
		}
		return h.info().command().map(c -> Path.of(c).getFileName().toString()).orElse("");
	}

	/**
	 * The process's proportional share of memory in bytes (Linux: Pss, which
	 * divides each shared page among the processes that share it, so the
	 * values of a process tree add up to what it takes), or null where it
	 * cannot be read.
	 */
	private static Long proportionalMemory(long pid) {
		Path rollup = Path.of("/proc", String.valueOf(pid), "smaps_rollup");
		try {
			if (!Files.isReadable(rollup)) {
				return null;
			}
			for (String line : Files.readAllLines(rollup, StandardCharsets.UTF_8)) {
				if (line.startsWith("Pss:")) {
					String[] parts = line.substring(4).trim().split("\\s+");
					return Long.parseLong(parts[0]) * 1024L;
				}
			}
		} catch (Throwable ignore) {
		}
		return null;
	}

	/**
	 * A process this node started before the CMS last went down without
	 * stopping it (killed, crashed) still holds the port: it is recognised
	 * by the pid and start time recorded beside the log, and stopped.
	 */
	private static void killLeftover(String name, Path work, int timeoutSeconds) {
		Path pidFile = work.resolve("process.pid");
		if (!Files.exists(pidFile)) {
			return;
		}
		try {
			String[] parts = Files.readString(pidFile, StandardCharsets.UTF_8).trim().split(" ");
			Optional<ProcessHandle> handle = ProcessHandle.of(Long.parseLong(parts[0]));
			if (handle.isPresent() && parts.length > 1 && handle.get().info().startInstant()
					.map(i -> i.toString().equals(parts[1])).orElse(false)) {
				Log.warn(
						"Local service '{}': stopping pid {} left over from an earlier run.", name, parts[0]);
				terminate(handle.get(), timeoutSeconds);
			}
			Files.deleteIfExists(pidFile);
		} catch (Throwable ex) {
			Log.warn("Local service '{}': {} could not be read: {}",
					name, pidFile, ex.getMessage());
		}
	}

	/** SIGTERM to the process, then SIGKILL to it and to every process it started. */
	private static void terminate(ProcessHandle handle, int timeoutSeconds) {
		List<ProcessHandle> descendants = new ArrayList<>(handle.descendants().toList());
		handle.destroy();
		try {
			handle.onExit().get(timeoutSeconds, TimeUnit.SECONDS);
		} catch (Throwable ignore) {
		}
		if (handle.isAlive()) {
			handle.destroyForcibly();
		}
		// What it started outlives it unless killed too (an orphaned
		// document process holds memory and files); look again, as more
		// may have been started while it was ending.
		descendants.addAll(handle.descendants().toList());
		for (ProcessHandle d : descendants) {
			if (d.isAlive()) {
				d.destroyForcibly();
			}
		}
	}

	private static void deleteTree(Path path) throws IOException {
		if (!Files.exists(path)) {
			return;
		}
		// An unpacked archive may hold read-only folders, whose entries could
		// not be removed: open them first.
		if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
			try (Stream<Path> walk = Files.walk(path)) {
				for (Path p : (Iterable<Path>) walk::iterator) {
					if (Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
						try {
							Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------"));
						} catch (IOException ignore) {
						}
					}
				}
			}
		}
		try (Stream<Path> walk = Files.walk(path)) {
			for (Path p : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
				Files.deleteIfExists(p);
			}
		}
	}

	/**
	 * Logging that also works while the CMS shuts down: the supervisor stops
	 * its processes when its bundle stops, and by then the CMS's logger may be
	 * gone. Lines that cannot reach it go to standard error.
	 */
	static final class Log {
		static void info(String format, Object... args) {
			try {
				CmsService.getLogger(LocalServiceSupervisor.class).info(format, args);
			} catch (Throwable ex) {
				fallback("INFO", format, args);
			}
		}

		static void warn(String format, Object... args) {
			try {
				CmsService.getLogger(LocalServiceSupervisor.class).warn(format, args);
			} catch (Throwable ex) {
				fallback("WARN", format, args);
			}
		}

		static void error(String message, Throwable cause) {
			try {
				CmsService.getLogger(LocalServiceSupervisor.class).error(message, cause);
			} catch (Throwable ex) {
				fallback("ERROR", message + ": " + cause);
			}
		}

		private static void fallback(String level, String format, Object... args) {
			StringBuilder line = new StringBuilder();
			int argument = 0;
			for (int i = 0; i < format.length(); i++) {
				if (format.startsWith("{}", i) && argument < args.length) {
					line.append(args[argument++]);
					i++;
				} else {
					line.append(format.charAt(i));
				}
			}
			System.err.println(level + ": [local-service] " + line);
		}
	}

}
