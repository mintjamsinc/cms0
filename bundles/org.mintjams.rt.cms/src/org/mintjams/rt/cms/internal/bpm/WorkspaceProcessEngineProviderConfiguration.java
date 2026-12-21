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

package org.mintjams.rt.cms.internal.bpm;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.operaton.bpm.engine.ProcessEngine;
import org.operaton.bpm.engine.ProcessEngineConfiguration;
import org.operaton.bpm.engine.ProcessEngineException;
import org.operaton.bpm.engine.impl.bpmn.parser.BpmnParseListener;
import org.operaton.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl;
import org.operaton.bpm.engine.impl.cfg.ProcessEnginePlugin;
import org.operaton.bpm.engine.impl.scripting.ExecutableScript;
import org.operaton.bpm.engine.impl.scripting.ScriptFactory;
import org.operaton.bpm.engine.impl.scripting.engine.BeansResolverFactory;
import org.operaton.bpm.engine.impl.scripting.engine.DefaultScriptEngineResolver;
import org.operaton.bpm.engine.impl.scripting.engine.ResolverFactory;
import org.operaton.bpm.engine.impl.scripting.engine.ScriptBindingsFactory;
import org.operaton.bpm.engine.impl.scripting.engine.ScriptingEngines;
import org.operaton.bpm.engine.impl.scripting.engine.VariableScopeResolverFactory;
import org.mintjams.cms.config.ConfigValues;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.WorkspaceDelegatingClassLoader;
import org.mintjams.rt.cms.internal.bpm.event.EventAdminProcessEnginePlugin;
import org.mintjams.rt.cms.internal.bpm.record.ProcessRecordParseListener;
import org.mintjams.rt.cms.internal.util.ResourceLoader;
import org.mintjams.tools.collections.AdaptableList;
import org.mintjams.tools.collections.AdaptableMap;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.osgi.Configuration;
import org.mintjams.tools.osgi.VariableProvider;
import org.snakeyaml.engine.v2.api.Dump;
import org.snakeyaml.engine.v2.api.DumpSettings;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.common.FlowStyle;

public class WorkspaceProcessEngineProviderConfiguration {

	/**
	 * History levels supported for {@code bpm.yml#history}, including the
	 * special {@code auto} value that lets the engine adopt the level already
	 * recorded in the database. The deprecated {@code variable} level is
	 * intentionally excluded.
	 */
	private static final List<String> SUPPORTED_HISTORY_LEVELS = Arrays.asList(
			ProcessEngineConfiguration.HISTORY_NONE,
			ProcessEngineConfiguration.HISTORY_ACTIVITY,
			ProcessEngineConfiguration.HISTORY_AUDIT,
			ProcessEngineConfiguration.HISTORY_FULL,
			ProcessEngineConfiguration.HISTORY_AUTO);

	private final String fWorkspaceName;
	private Map<String, Object> fConfig;

	public WorkspaceProcessEngineProviderConfiguration(String workspaceName) {
		fWorkspaceName = workspaceName;
	}

	public void load() throws IOException {
		Path configPath = getConfigPath();
		if (!Files.exists(configPath)) {
			Files.createDirectories(configPath);
		}
		Path bpmPath = configPath.resolve("bpm.yml");
		if (!Files.exists(bpmPath)) {
			try (Writer out = Files.newBufferedWriter(bpmPath, StandardCharsets.UTF_8)) {
				String yamlString = new Dump(DumpSettings.builder()
						.setIndent(4)
						.setIndicatorIndent(2)
						.setDefaultFlowStyle(FlowStyle.BLOCK)
						.build()).dumpToString(AdaptableMap.<String, Object>newBuilder()
						.put("jdbcURL", "jdbc:h2:retry:" + getDataPath().resolve("data").toAbsolutePath())
						.put("history", ProcessEngineConfiguration.HISTORY_AUDIT)
						.build());
				out.append(yamlString);
			}
		}

		Map<String, Object> bpmYaml;
		try (InputStream in = new BufferedInputStream(Files.newInputStream(bpmPath))) {
			fConfig = (Map<String, Object>) new Load(LoadSettings.builder().build()).loadFromInputStream(in);
		}
	}

	/**
	 * Returns whether the process engine runs for this workspace
	 * ({@code bpm.yml#enabled}). Enabled by default, so existing workspaces
	 * keep behaving exactly as before this property was introduced; disable
	 * it for workspaces that run no processes (e.g. the system workspace
	 * when identity workflows are not used) to save the engine's database
	 * and job-executor resources.
	 */
	public boolean isEnabled() {
		if (fConfig == null) {
			return true;
		}
		Object v = fConfig.get("enabled");
		if (v instanceof Boolean) {
			return (Boolean) v;
		}
		if (v instanceof String) {
			return Boolean.parseBoolean(((String) v).trim());
		}
		return true;
	}

	/**
	 * Reads the persisted {@code bpm.yml#enabled} switch for
	 * {@code workspaceName} without starting the engine or generating the
	 * default file. Returns the configured intent regardless of whether the
	 * workspace's services are running, which is what lets the Workspace Manager
	 * show and edit the switch for a stopped workspace. Defaults to {@code true}
	 * when the file is absent or unreadable, matching {@link #isEnabled()}.
	 */
	@SuppressWarnings("unchecked")
	public static boolean isEnabledOnDisk(String workspaceName) {
		Path bpmPath = new WorkspaceProcessEngineProviderConfiguration(workspaceName)
				.getConfigPath().resolve("bpm.yml");
		if (!Files.exists(bpmPath)) {
			return true;
		}
		try (InputStream in = new BufferedInputStream(Files.newInputStream(bpmPath))) {
			Object loaded = new Load(LoadSettings.builder().build()).loadFromInputStream(in);
			if (!(loaded instanceof Map)) {
				return true;
			}
			Object v = ((Map<String, Object>) loaded).get("enabled");
			if (v instanceof Boolean) {
				return (Boolean) v;
			}
			if (v instanceof String) {
				return Boolean.parseBoolean(((String) v).trim());
			}
			return true;
		} catch (IOException ex) {
			CmsService.getLogger(WorkspaceProcessEngineProviderConfiguration.class)
					.warn("Could not read bpm.yml for workspace: " + workspaceName, ex);
			return true;
		}
	}

	/**
	 * Switches the process engine on or off for {@code workspaceName} by
	 * persisting {@code bpm.yml#enabled}, preserving every other key in the
	 * file. The change is a configuration edit only: it takes effect the next
	 * time the workspace's services start (the provider reads {@code enabled}
	 * in {@link WorkspaceProcessEngineProvider#open()}), so callers restart the
	 * workspace to apply it.
	 */
	public static void setEnabled(String workspaceName, boolean enabled) throws IOException {
		WorkspaceProcessEngineProviderConfiguration config = new WorkspaceProcessEngineProviderConfiguration(workspaceName);
		config.load();
		if (config.fConfig == null) {
			config.fConfig = new java.util.LinkedHashMap<>();
		}
		config.fConfig.put("enabled", enabled);
		config.save();
	}

	/**
	 * Writes the in-memory configuration back to {@code bpm.yml}, using the
	 * same block style {@link #load()} generates the default file in.
	 */
	public void save() throws IOException {
		Path configPath = getConfigPath();
		if (!Files.exists(configPath)) {
			Files.createDirectories(configPath);
		}
		Path bpmPath = configPath.resolve("bpm.yml");
		String yamlString = new Dump(DumpSettings.builder()
				.setIndent(4)
				.setIndicatorIndent(2)
				.setDefaultFlowStyle(FlowStyle.BLOCK)
				.build()).dumpToString(fConfig);
		try (Writer out = Files.newBufferedWriter(bpmPath, StandardCharsets.UTF_8)) {
			out.append(yamlString);
		}
	}

	public ProcessEngine createProcessEngine() {
		ScriptingEngines scriptingEngines = new ScriptingEngines(new DefaultScriptEngineResolver(CmsService.getWorkspaceScriptEngineManager(getWorkspaceName())));
		List<ResolverFactory> resolverFactories = new ArrayList<>();
		resolverFactories.add(new VariableScopeResolverFactory());
		resolverFactories.add(new BeansResolverFactory());
		scriptingEngines.setScriptBindingsFactory(new ScriptBindingsFactory(resolverFactories));
		ProcessEngineConfigurationImpl config = (ProcessEngineConfigurationImpl) ProcessEngineConfiguration.createStandaloneProcessEngineConfiguration();
		config.setClassLoader(new WorkspaceDelegatingClassLoader(getWorkspaceName()))
				.setDatabaseSchemaUpdate(ProcessEngineConfiguration.DB_SCHEMA_UPDATE_TRUE)
				.setJdbcUrl(getJdbcURL())
				.setScriptingEngines(scriptingEngines)
				.setJobExecutorActivate(true);
		String username = getUsername();
		if (username != null) {
			config.setJdbcUsername(username);
		}
		String password = getPassword();
		if (password != null) {
			config.setJdbcPassword(password);
		}
		String driverClassName = getDriverClassName();
		if (driverClassName != null) {
			prepareJdbcDriver(driverClassName);
			config.setJdbcDriver(driverClassName);
		}
		config.setJobExecutorAcquireByPriority(true);
		config.setHistory(getHistory());
		// A process without historyTimeToLive is deployed, as before: its
		// history is kept until removed (bpm.yml#historyTimeToLive gives the
		// default for all of them).
		config.setEnforceHistoryTimeToLive(false);
		// History cleanup is opt-in: without a time to live nothing is ever due for
		// removal, and without a batch window the cleanup job is never scheduled.
		String historyTimeToLive = getOptionalString("historyTimeToLive");
		if (historyTimeToLive != null) {
			config.setHistoryTimeToLive(historyTimeToLive);
		}
		String cleanupStart = getOptionalString("historyCleanupBatchWindowStartTime");
		String cleanupEnd = getOptionalString("historyCleanupBatchWindowEndTime");
		if ((cleanupStart == null) != (cleanupEnd == null)) {
			throw new ProcessEngineException("bpm.yml: historyCleanupBatchWindowStartTime and"
					+ " historyCleanupBatchWindowEndTime must be set together.");
		}
		if (cleanupStart != null) {
			config.setHistoryCleanupBatchWindowStartTime(cleanupStart);
			config.setHistoryCleanupBatchWindowEndTime(cleanupEnd);
		}
		config.setScriptFactory(new WorkspaceScriptFactory());
		config.setIdentityProviderSessionFactory(new CmsIdentityProviderFactory());
		List<ProcessEnginePlugin> plugins = config.getProcessEnginePlugins();
		if (plugins == null) {
			plugins = new ArrayList<>();
			config.setProcessEnginePlugins(plugins);
		}
		// First: nothing else touches a database an older engine created.
		plugins.add(0, new WorkspaceSchemaCheckPlugin(getWorkspaceName()));
		plugins.add(new EventAdminProcessEnginePlugin(getWorkspaceName()));
		// audit also keeps who held each task (WorkspaceAuditHistoryLevel).
		plugins.add(new WorkspaceHistoryLevelPlugin());
		// The records of who did what in a process (ProcessRecords). A post-parse
		// listener, so a step's own listeners have set their variables before its
		// body is recorded.
		List<BpmnParseListener> postParseListeners = config.getCustomPostBPMNParseListeners();
		if (postParseListeners == null) {
			postParseListeners = new ArrayList<>();
			config.setCustomPostBPMNParseListeners(postParseListeners);
		}
		postParseListeners.add(new ProcessRecordParseListener());
		return config.buildProcessEngine();
	}

	/**
	 * Loads the configured JDBC driver class eagerly through the process
	 * engine bundle's class loader — the loader MyBatis resolves drivers with — so
	 * that a missing driver bundle fails fast with a clear message instead
	 * of surfacing as an obscure connection error during engine bootstrap.
	 */
	private void prepareJdbcDriver(String driverClassName) {
		try {
			Class.forName(driverClassName, true, ProcessEngineConfiguration.class.getClassLoader());
		} catch (Throwable ex) {
			throw new ProcessEngineException("The JDBC driver class could not be loaded: " + driverClassName
					+ " (is the driver bundle installed?)", ex);
		}
	}

	private String getJdbcURL() {
		String v = adapt(fConfig.get("jdbcURL"), String.class).trim();
		return openThroughRetry(resolve(v, "bpm.yml#jdbcURL"));
	}

	private static final String H2_URL_PREFIX = "jdbc:h2:";

	/**
	 * Opens an embedded H2 database file through H2's {@code retry:} file
	 * system, which reopens the file when a thread is interrupted in the
	 * middle of reading or writing it. Without it the JDK closes the file for
	 * every connection, and the engine fails every request until the
	 * workspace restarts. Only a URL that names the file itself
	 * ({@code jdbc:h2:/path}, {@code ./path}, {@code ~/path}, {@code C:\path}
	 * or {@code file:path}) is changed; a server ({@code tcp:}, {@code ssl:}),
	 * an in-memory database, a URL that already names a file system, and
	 * other databases are used as written. The database file stays the same.
	 */
	static String openThroughRetry(String jdbcUrl) {
		if (jdbcUrl == null || !jdbcUrl.startsWith(H2_URL_PREFIX)) {
			return jdbcUrl;
		}
		String location = jdbcUrl.substring(H2_URL_PREFIX.length());
		if (!namesH2File(location)) {
			return jdbcUrl;
		}
		return H2_URL_PREFIX + "retry:" + location;
	}

	private static boolean namesH2File(String location) {
		if (location.startsWith("file:")) {
			return true;
		}
		if (location.startsWith("/") || location.startsWith("\\")
				|| location.startsWith("./") || location.startsWith(".\\")
				|| location.startsWith("../") || location.startsWith("..\\")
				|| location.startsWith("~")) {
			return true;
		}
		// A Windows drive: C:\path or C:/path
		return location.length() >= 3
				&& Character.isLetter(location.charAt(0))
				&& location.charAt(1) == ':'
				&& (location.charAt(2) == '\\' || location.charAt(2) == '/');
	}

	/**
	 * Returns the database user for the engine database
	 * ({@code bpm.yml#username}, with {@code ${...}} variable substitution),
	 * or {@code null} to keep the engine default ({@code sa}, matching the
	 * embedded H2 database that is generated by default).
	 */
	private String getUsername() {
		return getOptionalString("username");
	}

	/**
	 * Returns the database password for the engine database
	 * ({@code bpm.yml#password}, with {@code ${...}} variable substitution),
	 * or {@code null} to keep the engine default (empty, matching the
	 * embedded H2 database that is generated by default).
	 */
	private String getPassword() {
		return getOptionalString("password");
	}

	/**
	 * Returns the JDBC driver class name to load before the engine connects
	 * ({@code bpm.yml#driverClassName}), or {@code null} to let the engine
	 * resolve the driver from the JDBC URL. Needed for drivers (such as
	 * PostgreSQL's) that live in their own OSGi bundle.
	 */
	private String getDriverClassName() {
		return getOptionalString("driverClassName");
	}

	private String getOptionalString(String key) {
		Object value = (fConfig == null) ? null : fConfig.get(key);
		if (value == null) {
			return null;
		}
		String v = adapt(value, String.class);
		if (v == null || v.trim().isEmpty()) {
			return null;
		}
		return resolve(v.trim(), "bpm.yml#" + key);
	}

	/**
	 * Substitutes the {@code ${...}} variables of a configured value and
	 * decrypts it when it is an {@code ENC[...]} one.
	 *
	 * @param source the setting the value came from, for error messages
	 */
	private String resolve(String value, String source) {
		String resolved = Configuration.create(CmsService.getDefault().getBundleContext())
				.with(new VariableProviderImpl()).replaceVariables(value);
		return ConfigValues.decrypt(resolved, source);
	}

	/**
	 * Returns the configured history level for this workspace.
	 *
	 * <p>The level is read from {@code bpm.yml#history}. When the property is
	 * absent or blank, the engine's documented default ({@code audit}) is used,
	 * so existing workspaces keep behaving exactly as before this property was
	 * introduced. An unknown value is rejected eagerly rather than silently
	 * falling back, so a typo can never quietly disable history recording.
	 *
	 * <p>Note: the engine persists the resolved level into the database on the
	 * first engine bootstrap ({@code ACT_GE_PROPERTY#historyLevel}) and, on
	 * subsequent boots, fails with a "historyLevel mismatch" exception if the
	 * configured level no longer matches the stored one. Changing this value for
	 * an existing workspace therefore requires a deliberate migration; see
	 * {@code documents/bpm-configuration.md}.
	 */
	private String getHistory() {
		Object value = (fConfig == null) ? null : fConfig.get("history");
		String history = adapt(value, String.class);
		if (history != null) {
			history = history.trim().toLowerCase();
		}
		if (history == null || history.isEmpty()) {
			return ProcessEngineConfiguration.HISTORY_DEFAULT;
		}
		if (!SUPPORTED_HISTORY_LEVELS.contains(history)) {
			throw new ProcessEngineException("Unsupported BPM history level: \"" + history
					+ "\". Supported levels are: " + SUPPORTED_HISTORY_LEVELS + ".");
		}
		return history;
	}

	public String getWorkspaceName() {
		return fWorkspaceName;
	}

	public Path getWorkspacePath() {
		return CmsService.getRepositoryPath().resolve("workspaces").resolve(getWorkspaceName()).normalize();
	}

	public Path getDataPath() {
		return getWorkspacePath().resolve("var/bpm").normalize();
	}

	public Path getConfigPath() {
		return getWorkspacePath().resolve("etc/bpm").normalize();
	}

	private <AdapterType> AdapterType adapt(Object value, Class<AdapterType> adapterType) {
		return AdaptableList.<Object>newBuilder()
				.setEncoding(StandardCharsets.UTF_8.name())
				.add(value).build().adapt(0, adapterType).getValue();
	}

	private class VariableProviderImpl implements VariableProvider {
		@Override
		public Object getVariable(String name) {
			if (ConfigValues.isEnvironmentVariable(name)) {
				return ConfigValues.getEnvironmentVariable(name);
			}
			if (ConfigValues.isSecretReference(name)) {
				return ConfigValues.getSecret(name);
			}

			// Resolved directly instead of via mutated global system
			// properties: each workspace must see its own values even when
			// several workspaces resolve their configuration concurrently.
			if ("repository.home".equals(name)) {
				return CmsService.getRepositoryPath().toString();
			}
			if ("workspace.home".equals(name)) {
				return CmsService.getWorkspacePath(getWorkspaceName()).toString();
			}
			if ("workspace.name".equals(name)) {
				return getWorkspaceName();
			}

			if ("osgi.instance.area".equals(name)
					&& CmsService.getDefault().getBundleContext().getProperty(name) == null) {
				return ".";
			}

			// A framework property (a line of config.properties) or a system
			// property, with an optional default: ${org.mintjams.db.port:-5432}.
			return ConfigValues.getProperty(name, CmsService.getDefault().getBundleContext()::getProperty);
		}
	}

	private class WorkspaceScriptFactory extends ScriptFactory {
		@Override
		public ExecutableScript createScriptFromResource(String language, String resource) {
			if (resource.startsWith("jcr:///")) {
				try {
					// Read as a URI: no URL handler is registered for jcr:, so new URL()
					// would refuse the address as an unknown protocol.
					String scriptSource = ResourceLoader.load(getWorkspaceName(), URI.create(resource).getPath());
					return createScriptFromSource(language, scriptSource);
				} catch (Throwable ex) {
					throw Cause.create(ex).wrap(ProcessEngineException.class);
				}
			}

			return super.createScriptFromResource(language, resource);
		}
	}

}
