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

import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.PathNotFoundException;
import javax.jcr.Session;

import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.CmsConfiguration;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;
import org.osgi.framework.BundleContext;
import org.osgi.framework.FrameworkUtil;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

/**
 * The services on this node's loopback interface that the CMS relays to
 * browsers, and — for those it runs itself — how to run them. Read from the
 * system workspace, in two parts that share a folder name:
 *
 * <ul>
 * <li><b>What runs</b>: {@code /etc/graphql/<app>/local-services.yml}, the
 * app's own file (a package installs it as it is), with the services by
 * name (lower-case letters, digits, {@code -} and {@code _}).</li>
 * <li><b>Whether it runs, and what differs per node</b>:
 * {@code /etc/<app>/local-services.yml}, the administrator's file (a package
 * installs only {@code local-services.yml.example} there). A service runs —
 * and is relayed to — only where it is enabled; without the file it is
 * not.</li>
 * </ul>
 *
 * <pre>
 * # /etc/graphql/editor/local-services.yml: served at /bin/proxy.cgi/editor/...
 * editor:
 *   url: http://127.0.0.1:9000     # loopback only: 127.0.0.0/8, ::1 or localhost
 *   deny:                          # optional: paths below the mount point never relayed
 *     - /admin
 *     - /metrics
 *   callbackUrl: http://127.0.0.1:8080   # optional: how the service reaches the CMS
 *   sessionParameter: WOPISrc      # optional: the query parameter that names a session
 *   process:                       # optional: the CMS runs the service itself
 *     files: /usr/lib/editor       # a folder of the system workspace, copied to each node
 *     prepare: [bash, launch.sh, prepare]   # run once in the copy, after copying
 *     command: [bash, launch.sh, run]       # run in the copy; the service's process
 *     health: /hosting/discovery   # below the mount point; 200 means running
 *     stopTimeout: 30              # seconds between SIGTERM and SIGKILL
 *     env:                         # optional extra variables
 *       EXAMPLE: value
 *     memory: 512                  # optional: MB the service takes with nothing to do
 *     workers:                     # optional: the processes it starts for its work
 *       name: worker_              # a process whose name starts so is one worker
 *       memory: 100                # MB a worker takes
 *
 * # /etc/editor/local-services.yml: the administrator's
 * editor:
 *   enabled: true                  # on every node (default: false)
 *   env:                           # added to process.env on every node
 *     EXAMPLE: other
 *   nodes:                         # by node id (org.mintjams.jcr.cluster.nodeId)
 *     node-2:
 *       url: http://127.0.0.1:9001 # this node's port (two nodes on one host)
 *       env:                       # added again, on this node
 *         EXAMPLE: node-2
 *     node-3:
 *       enabled: false             # not on this node
 * </pre>
 *
 * <p>A service is <em>mounted</em> at {@code /bin/proxy.cgi/<name>} and must
 * serve below that prefix itself, in the service's own configuration: the
 * request path is relayed unchanged.
 *
 * <p>Only a loopback address is accepted as the target. The relay is a way
 * to reach a helper process this node runs, never a way to reach another
 * host through the CMS. A target with any other host is ignored and logged.
 *
 * <p>Nothing is shipped. The files are re-read when they change; no restart
 * is needed. The configuration is read from the system workspace, so in a
 * cluster every node relays to — and runs — its own copy of each service;
 * the node reads its own section of the settings, by the identifier it
 * records in {@code <node-local directory>/node.id}.
 *
 * <p>A service that keeps something in memory for a browser names, with
 * {@code sessionParameter}, the query parameter its requests carry to say
 * which of those things they are about. In a cluster the node that holds a
 * session's WebSocket then answers the session's other requests, whichever
 * node they reach (see {@link LocalServiceSessions}).
 *
 * <p>A package's file is one of the files the package places: installing the
 * package declares the service, and uninstalling it removes the declaration,
 * upon which every node stops the service and removes what it kept for it
 * (see {@link LocalServiceSupervisor}). Disabling it stops it and keeps what
 * the node kept.
 */
public final class LocalServices {

	/** Below it, in an app's folder, the file that declares what runs. */
	public static final String DECLARATIONS = "/etc/graphql";
	/** Below it, in the folder of the same name, the administrator's settings. */
	public static final String SETTINGS = "/etc";
	public static final String FILE_NAME = "local-services.yml";
	private static final String SYSTEM_WORKSPACE = "system";
	/** Folders below {@link #DECLARATIONS} looked into, at most this deep. */
	private static final int MAX_DEPTH = 6;
	private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
	private static final Pattern PARAMETER = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

	/** What {@link #load} answers for a file that could not be read. */
	private static final Map<?, ?> UNREADABLE = new LinkedHashMap<>();

	private static volatile LocalServices fCached;
	/** The last settings read from each file that could be read: a mistake in one keeps them. */
	private static final Map<String, Map<?, ?>> fLastSettings = new java.util.concurrent.ConcurrentHashMap<>();

	private final String fStamp;
	/** Every declared service, enabled on this node or not. */
	private final Map<String, Service> fServices;
	private final Set<String> fProcessNames;
	private final boolean fComplete;

	private LocalServices(String stamp, Map<String, Service> services, Set<String> processNames, boolean complete) {
		fStamp = stamp;
		fServices = services;
		fProcessNames = processNames;
		fComplete = complete;
	}

	/** What is answered while the configuration cannot be read at all. */
	private static LocalServices unreadable() {
		return new LocalServices("", Collections.emptyMap(), Collections.emptySet(), false);
	}

	/** The current configuration; unreadable files yield no services from them. */
	public static LocalServices get() {
		Session session;
		try {
			session = CmsService.getRepository().login(new CmsServiceCredentials(), SYSTEM_WORKSPACE);
		} catch (Throwable ex) {
			return unreadable();
		}
		try {
			String nodeId = nodeId();
			// What the configuration is read from, and when each file changed:
			// the declarations, each with its settings beside it.
			List<Node> declarations = new ArrayList<>();
			try {
				scan(session.getNode(DECLARATIONS), 0, declarations);
			} catch (PathNotFoundException ignore) {
			}
			declarations.sort((a, b) -> path(a).compareTo(path(b)));
			StringBuilder stamp = new StringBuilder(String.valueOf(nodeId)).append(';');
			Map<String, Node> settingsFiles = new LinkedHashMap<>();
			for (Node d : declarations) {
				String settingsPath = settingsPathOf(path(d));
				Node settings = null;
				try {
					Node n = session.getNode(settingsPath);
					if (JCRs.isFile(n)) {
						settings = n;
					}
				} catch (PathNotFoundException ignore) {
				}
				settingsFiles.put(path(d), settings);
				stamp.append(path(d)).append('@').append(JCRs.getLastModified(d).getTime()).append(';')
						.append(settingsPath).append('@').append((settings == null) ? "-" : JCRs.getLastModified(settings).getTime())
						.append(';');
			}

			LocalServices cached = fCached;
			if (cached != null && cached.fStamp.equals(stamp.toString())) {
				return cached;
			}

			boolean complete = true;
			Map<String, Service> services = new LinkedHashMap<>();
			Map<String, String> declaredIn = new HashMap<>();
			Set<String> processNames = new HashSet<>();
			for (Node d : declarations) {
				String source = path(d);
				Map<?, ?> m = load(d, source);
				if (m == UNREADABLE) {
					complete = false;
					continue;
				}
				if (m == null) {
					continue;
				}
				String settingsPath = settingsPathOf(source);
				Map<?, ?> settings = settings(settingsFiles.get(source), settingsPath);
				for (Map.Entry<?, ?> e : m.entrySet()) {
					String name = String.valueOf(e.getKey());
					if (!(e.getValue() instanceof Map)) {
						warn(source + ": '" + name + "' is not a mapping; it is ignored.");
						continue;
					}
					if (declaredIn.containsKey(name)) {
						warn(source + ": the local service '" + name + "' is declared in " + declaredIn.get(name)
								+ " already; this one is ignored.");
						continue;
					}
					declaredIn.put(name, source);
					Map<String, Object> declaration = copy((Map<?, ?>) e.getValue());
					// Named even when the rest of the declaration is refused, or it is
					// not enabled: a mistake in it, or a pause, is not the service going away.
					if (declaration.get("process") != null) {
						processNames.add(name);
					}
					Object own = (settings == null) ? null : settings.get(name);
					Service service = parse(name, effective(declaration, (own instanceof Map) ? (Map<?, ?>) own : null, nodeId),
							source, settingsPath, enabled((own instanceof Map) ? (Map<?, ?>) own : null, nodeId));
					if (service != null) {
						services.put(service.getName(), service);
					}
				}
			}
			LocalServices loaded = new LocalServices(stamp.toString(), Collections.unmodifiableMap(services),
					Collections.unmodifiableSet(processNames), complete);
			fCached = loaded;
			return loaded;
		} catch (Throwable ex) {
			CmsService.getLogger(LocalServices.class).error("Could not read the local services configuration", ex);
			return unreadable();
		} finally {
			session.logout();
		}
	}

	/** The declaration files below a folder: {@value #FILE_NAME} in it and in its folders. */
	private static void scan(Node folder, int depth, List<Node> found) throws Exception {
		NodeIterator it = folder.getNodes();
		while (it.hasNext()) {
			Node n = it.nextNode();
			if (JCRs.isFile(n)) {
				if (n.getName().equals(FILE_NAME)) {
					found.add(n);
				}
			} else if (JCRs.isFolder(n) && depth < MAX_DEPTH) {
				scan(n, depth + 1, found);
			}
		}
	}

	private static String path(Node n) {
		try {
			return n.getPath();
		} catch (Exception ex) {
			return "";
		}
	}

	/**
	 * Where the settings of a declaration file are: the folder of the same
	 * name below {@value #SETTINGS}. {@code /etc/graphql/video/local-services.yml}
	 * has its settings in {@code /etc/video/local-services.yml}.
	 */
	public static String settingsPathOf(String declarationPath) {
		String folder = declarationPath.substring(DECLARATIONS.length(), declarationPath.length() - FILE_NAME.length() - 1);
		return SETTINGS + folder + "/" + FILE_NAME;
	}

	/**
	 * The administrator's settings, by service name; null when there are none.
	 * A file that cannot be read keeps the settings last read from it.
	 */
	private static Map<?, ?> settings(Node file, String source) {
		if (file == null) {
			fLastSettings.remove(source);
			return null;
		}
		Map<?, ?> m = load(file, source);
		if (m == UNREADABLE) {
			Map<?, ?> last = fLastSettings.get(source);
			if (last != null) {
				warn(source + " cannot be read; the settings last read from it stay in force until it is fixed.");
			}
			return last;
		}
		if (m == null) {
			fLastSettings.remove(source);
			return null;
		}
		fLastSettings.put(source, m);
		return m;
	}

	/** Whether the service is enabled on this node: the node's own {@code enabled}, else the service's; false when neither says. */
	private static boolean enabled(Map<?, ?> settings, String nodeId) {
		if (settings == null) {
			return false;
		}
		Map<?, ?> node = nodeSettings(settings, nodeId);
		if (node != null && node.get("enabled") instanceof Boolean) {
			return (Boolean) node.get("enabled");
		}
		return Boolean.TRUE.equals(settings.get("enabled"));
	}

	private static Map<?, ?> nodeSettings(Map<?, ?> settings, String nodeId) {
		if (nodeId == null || !(settings.get("nodes") instanceof Map)) {
			return null;
		}
		Object node = ((Map<?, ?>) settings.get("nodes")).get(nodeId);
		return (node instanceof Map) ? (Map<?, ?>) node : null;
	}

	/**
	 * The declaration as this node runs it: the node's {@code url} in place of
	 * the declared one, and {@code process.env} with the settings' {@code env}
	 * and then the node's added. Nothing else of the declaration is changed
	 * by the settings.
	 */
	private static Map<String, Object> effective(Map<String, Object> declaration, Map<?, ?> settings, String nodeId) {
		if (settings == null) {
			return declaration;
		}
		Map<String, Object> d = new LinkedHashMap<>(declaration);
		Map<?, ?> node = nodeSettings(settings, nodeId);
		if (node != null && node.get("url") != null) {
			d.put("url", node.get("url"));
		}
		if (d.get("process") instanceof Map) {
			Map<String, Object> process = copy((Map<?, ?>) d.get("process"));
			Map<String, Object> env = new LinkedHashMap<>();
			if (process.get("env") instanceof Map) {
				env.putAll(copy((Map<?, ?>) process.get("env")));
			}
			if (settings.get("env") instanceof Map) {
				env.putAll(copy((Map<?, ?>) settings.get("env")));
			}
			if (node != null && node.get("env") instanceof Map) {
				env.putAll(copy((Map<?, ?>) node.get("env")));
			}
			process.put("env", env);
			d.put("process", process);
		}
		return d;
	}

	/**
	 * This node's identifier, as the repository records it in the node-local
	 * directory ({@code node.id}) at every start; null when it cannot be read.
	 */
	public static String nodeId() {
		try {
			Path file = localPath().resolve("node.id");
			return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8).trim() : null;
		} catch (Throwable ex) {
			return null;
		}
	}

	/** This node's local directory, resolved as the repository resolves it. */
	public static Path localPath() {
		String value = null;
		try {
			BundleContext bc = FrameworkUtil.getBundle(LocalServices.class).getBundleContext();
			value = (bc == null) ? null : bc.getProperty("org.mintjams.jcr.repository.localdir");
		} catch (Throwable ignore) {
		}
		if (value == null || value.isBlank()) {
			value = System.getenv("CMS_NODE_LOCAL_PATH");
		}
		if (value == null || value.isBlank()) {
			value = "repository-local";
		}
		return Path.of(value.trim()).toAbsolutePath().normalize();
	}

	/** The file's mapping; null for an empty file, {@link #UNREADABLE} for one that is not a mapping. */
	private static Map<?, ?> load(Node file, String source) {
		try {
			Object parsed = new Load(LoadSettings.builder().build()).loadFromString(JCRs.getContentAsString(file));
			if (parsed == null) {
				return null;
			}
			if (!(parsed instanceof Map)) {
				throw new IllegalArgumentException("the document is not a mapping");
			}
			return (Map<?, ?>) parsed;
		} catch (Throwable ex) {
			CmsService.getLogger(LocalServices.class).error("Invalid " + source + "; it is ignored until it is fixed.", ex);
			return UNREADABLE;
		}
	}

	private static Map<String, Object> copy(Map<?, ?> m) {
		Map<String, Object> copy = new LinkedHashMap<>();
		for (Map.Entry<?, ?> e : m.entrySet()) {
			copy.put(String.valueOf(e.getKey()), e.getValue());
		}
		return copy;
	}

	private static void warn(String message) {
		CmsService.getLogger(LocalServices.class).warn(message);
	}

	private static Service parse(String name, Map<String, Object> m, String declaredIn, String settingsPath, boolean enabled) {
		if (!NAME.matcher(name).matches()) {
			warn(declaredIn + ": the local service '" + name + "' is ignored: a service's name is" +
					" lower-case letters, digits, '-' and '_'.");
			return null;
		}
		URI target;
		try {
			target = URI.create(String.valueOf(m.get("url")).trim());
		} catch (Throwable ex) {
			warn("Local service '" + name + "': the url is not a URI; the service is ignored.");
			return null;
		}
		if (!"http".equalsIgnoreCase(target.getScheme()) || target.getPort() <= 0 || !isLoopback(target.getHost())
				|| (target.getRawPath() != null && !target.getRawPath().isEmpty() && !target.getRawPath().equals("/"))) {
			warn("Local service '" + name + "': the url must be http://<loopback address>:<port>; the service is ignored.");
			return null;
		}
		List<String> deny = new ArrayList<>();
		if (m.get("deny") instanceof List) {
			for (Object d : (List<?>) m.get("deny")) {
				String p = String.valueOf(d).trim();
				if (!p.isEmpty()) {
					deny.add(p.startsWith("/") ? p : "/" + p);
				}
			}
		}
		String callbackUrl = null;
		if (m.get("callbackUrl") != null) {
			try {
				URI callback = URI.create(String.valueOf(m.get("callbackUrl")).trim());
				if (!"http".equalsIgnoreCase(callback.getScheme()) && !"https".equalsIgnoreCase(callback.getScheme())
						|| callback.getHost() == null) {
					throw new IllegalArgumentException();
				}
				callbackUrl = callback.toString().replaceAll("/+$", "");
			} catch (Throwable ex) {
				warn("Local service '" + name + "': callbackUrl is not an http(s) URL; it is ignored.");
			}
		}
		String sessionParameter = null;
		if (m.get("sessionParameter") != null) {
			sessionParameter = String.valueOf(m.get("sessionParameter")).trim();
			if (!PARAMETER.matcher(sessionParameter).matches()) {
				warn("Local service '" + name + "': sessionParameter is not the name of a query parameter; it is ignored.");
				sessionParameter = null;
			}
		}
		ProcessSpec process = null;
		if (m.get("process") instanceof Map) {
			process = ProcessSpec.parse(name, (Map<?, ?>) m.get("process"));
		} else if (m.get("process") != null) {
			warn("Local service '" + name + "': process is not a mapping; the service is relayed but not run.");
		}
		return new Service(name, target.getHost(), target.getPort(), deny, callbackUrl, sessionParameter, process, declaredIn,
				settingsPath, enabled);
	}

	private static boolean isLoopback(String host) {
		if (host == null || host.isEmpty()) {
			return false;
		}
		if ("localhost".equalsIgnoreCase(host)) {
			return true;
		}
		String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
		// A literal address only: a name could resolve elsewhere later.
		if (!h.matches("[0-9.]+") && !h.contains(":")) {
			return false;
		}
		try {
			return InetAddress.getByName(h).isLoopbackAddress();
		} catch (Throwable ex) {
			return false;
		}
	}

	/** The service mounted under {@code name}, when it is enabled on this node; null otherwise. */
	public Service getService(String name) {
		Service service = fServices.get(name);
		return (service != null && service.isEnabled()) ? service : null;
	}

	/** The services enabled on this node, in declaration order. */
	public List<Service> getServices() {
		List<Service> list = new ArrayList<>();
		for (Service service : fServices.values()) {
			if (service.isEnabled()) {
				list.add(service);
			}
		}
		return list;
	}

	/** Every declared service, enabled on this node or not, in declaration order. */
	public List<Service> getDeclaredServices() {
		return new ArrayList<>(fServices.values());
	}

	/**
	 * The names whose declaration has a {@code process}, whether or not the
	 * declaration is otherwise accepted.
	 */
	public Set<String> getProcessNames() {
		return fProcessNames;
	}

	/**
	 * Whether every file was read. While one cannot be — the repository does
	 * not answer, or a file is not valid YAML — a name missing from
	 * {@link #getProcessNames()} may only be hidden by that, and nothing is to
	 * be concluded from its absence.
	 */
	public boolean isComplete() {
		return fComplete;
	}

	/** A relayed service. */
	public static final class Service {
		private final String fName;
		private final String fHost;
		private final int fPort;
		private final List<String> fDeny;
		private final String fCallbackUrl;
		private final String fSessionParameter;
		private final ProcessSpec fProcess;
		private final String fDeclaredIn;
		private final String fSettingsPath;
		private final boolean fEnabled;

		private Service(String name, String host, int port, List<String> deny, String callbackUrl, String sessionParameter,
				ProcessSpec process, String declaredIn, String settingsPath, boolean enabled) {
			fName = name;
			fHost = host;
			fPort = port;
			fDeny = Collections.unmodifiableList(deny);
			fCallbackUrl = callbackUrl;
			fSessionParameter = sessionParameter;
			fProcess = process;
			fDeclaredIn = declaredIn;
			fSettingsPath = settingsPath;
			fEnabled = enabled;
		}

		public String getName() {
			return fName;
		}

		/** The file that declares the service. */
		public String getDeclaredIn() {
			return fDeclaredIn;
		}

		/** The administrator's file that enables the service, and says what differs on a node. */
		public String getSettingsPath() {
			return fSettingsPath;
		}

		/** Whether the service runs — and is relayed to — on this node. */
		public boolean isEnabled() {
			return fEnabled;
		}

		public String getHost() {
			return fHost;
		}

		public int getPort() {
			return fPort;
		}

		/**
		 * How the service reaches the CMS (scheme://host[:port], no trailing
		 * slash), for a service that calls back (a WOPI client fetching and
		 * saving documents); null when not configured, in which case the CMS's
		 * own loopback address is used.
		 */
		public String getCallbackUrl() {
			return fCallbackUrl;
		}

		/**
		 * The query parameter whose value names a session of the service: what
		 * it keeps in memory on the node that holds the session's WebSocket
		 * (the document editor: the open document). Null when the service
		 * declares none, in which case every request is answered by the node
		 * that receives it.
		 */
		public String getSessionParameter() {
			return fSessionParameter;
		}

		/** How the CMS runs the service, or null when it runs elsewhere. */
		public ProcessSpec getProcess() {
			return fProcess;
		}

		/** The path the service is mounted at: {@code /bin/proxy.cgi/<name>}. */
		public String getMountPath() {
			return CmsConfiguration.PROXY_CGI_PATH + "/" + fName;
		}

		/** {@code host:port} of the target, the host bracketed when it is an IPv6 literal. */
		public String getAuthority() {
			String host = (fHost.contains(":") && !fHost.startsWith("[")) ? "[" + fHost + "]" : fHost;
			return host + ":" + fPort;
		}

		/**
		 * Whether a path below the mount point (decoded, starting with {@code /})
		 * may be relayed. A denied path matches a {@code deny} entry exactly or
		 * lies below it.
		 */
		public boolean isAllowed(String pathBelowMount) {
			for (String d : fDeny) {
				if (pathBelowMount.equals(d) || pathBelowMount.startsWith(d.endsWith("/") ? d : d + "/")) {
					return false;
				}
			}
			return true;
		}
	}

	/** How the CMS runs a service: see {@link LocalServiceSupervisor}. */
	public static final class ProcessSpec {
		private final String fFiles;
		private final List<String> fPrepare;
		private final List<String> fCommand;
		private final Map<String, String> fEnvironment;
		private final String fHealth;
		private final int fStopTimeoutSeconds;
		private final long fMemory;
		private final String fWorkerName;
		private final long fWorkerMemory;

		private ProcessSpec(String files, List<String> prepare, List<String> command, Map<String, String> environment,
				String health, int stopTimeoutSeconds, long memory, String workerName, long workerMemory) {
			fFiles = files;
			fPrepare = prepare;
			fCommand = command;
			fEnvironment = environment;
			fHealth = health;
			fStopTimeoutSeconds = stopTimeoutSeconds;
			fMemory = memory;
			fWorkerName = workerName;
			fWorkerMemory = workerMemory;
		}

		private static ProcessSpec parse(String name, Map<?, ?> m) {
			List<String> command = strings(m.get("command"));
			if (command.isEmpty()) {
				warn("Local service '" + name + "': process.command is missing; the service is relayed but not run.");
				return null;
			}
			String files = (m.get("files") == null) ? null : String.valueOf(m.get("files")).trim();
			if (files != null && (!files.startsWith("/") || files.contains("/../") || files.endsWith("/.."))) {
				warn("Local service '" + name + "': process.files must be an absolute path; the service is relayed but not run.");
				return null;
			}
			Map<String, String> env = new LinkedHashMap<>();
			if (m.get("env") instanceof Map) {
				for (Map.Entry<?, ?> e : ((Map<?, ?>) m.get("env")).entrySet()) {
					env.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
				}
			}
			String health = (m.get("health") == null) ? null : String.valueOf(m.get("health")).trim();
			if (health != null && !health.startsWith("/")) {
				health = "/" + health;
			}
			int stopTimeout = 30;
			if (m.get("stopTimeout") instanceof Number) {
				stopTimeout = Math.max(1, ((Number) m.get("stopTimeout")).intValue());
			}
			long memory = megabytes(m.get("memory"));
			String workerName = null;
			long workerMemory = 0;
			if (m.get("workers") instanceof Map) {
				Map<?, ?> workers = (Map<?, ?>) m.get("workers");
				workerName = (workers.get("name") == null) ? "" : String.valueOf(workers.get("name")).trim();
				workerMemory = megabytes(workers.get("memory"));
				if (workerName.isEmpty() || workerMemory <= 0) {
					warn("Local service '" + name + "': process.workers needs a name and a memory in MB; the workers are not limited.");
					workerName = null;
					workerMemory = 0;
				}
			} else if (m.get("workers") != null) {
				warn("Local service '" + name + "': process.workers is not a mapping; the workers are not limited.");
			}
			return new ProcessSpec(files, strings(m.get("prepare")), command, env, health, stopTimeout, memory, workerName,
					workerMemory);
		}

		/** A number of megabytes as bytes; 0 for anything else. */
		private static long megabytes(Object o) {
			return (o instanceof Number && ((Number) o).longValue() > 0) ? ((Number) o).longValue() * 1024L * 1024L : 0;
		}

		private static List<String> strings(Object o) {
			List<String> list = new ArrayList<>();
			if (o instanceof List) {
				for (Object e : (List<?>) o) {
					list.add(String.valueOf(e));
				}
			} else if (o != null && !String.valueOf(o).isBlank()) {
				list.add(String.valueOf(o));
			}
			return Collections.unmodifiableList(list);
		}

		/** The folder of the system workspace copied to each node, or null. */
		public String getFiles() {
			return fFiles;
		}

		public List<String> getPrepare() {
			return fPrepare;
		}

		public List<String> getCommand() {
			return fCommand;
		}

		public Map<String, String> getEnvironment() {
			return Collections.unmodifiableMap(fEnvironment);
		}

		/** The path below the mount point that answers 200 while the service runs, or null. */
		public String getHealth() {
			return fHealth;
		}

		public int getStopTimeoutSeconds() {
			return fStopTimeoutSeconds;
		}

		/** What the service takes with nothing to do, in bytes; 0 when not declared. */
		public long getMemory() {
			return fMemory;
		}

		/**
		 * The start of the name of the processes the service starts for its work,
		 * one for each piece of it (the document editor: one for each open
		 * document), or null when the service declares no workers.
		 */
		public String getWorkerName() {
			return fWorkerName;
		}

		/** What a worker takes, in bytes; 0 when the service declares no workers. */
		public long getWorkerMemory() {
			return fWorkerMemory;
		}

		@Override
		public boolean equals(Object o) {
			if (!(o instanceof ProcessSpec)) {
				return false;
			}
			ProcessSpec p = (ProcessSpec) o;
			return Objects.equals(fFiles, p.fFiles) && fPrepare.equals(p.fPrepare) && fCommand.equals(p.fCommand)
					&& fEnvironment.equals(p.fEnvironment) && Objects.equals(fHealth, p.fHealth)
					&& fStopTimeoutSeconds == p.fStopTimeoutSeconds && fMemory == p.fMemory
					&& Objects.equals(fWorkerName, p.fWorkerName) && fWorkerMemory == p.fWorkerMemory;
		}

		@Override
		public int hashCode() {
			return Objects.hash(fFiles, fPrepare, fCommand, fEnvironment, fHealth, fStopTimeoutSeconds, fMemory, fWorkerName,
					fWorkerMemory);
		}
	}

}
