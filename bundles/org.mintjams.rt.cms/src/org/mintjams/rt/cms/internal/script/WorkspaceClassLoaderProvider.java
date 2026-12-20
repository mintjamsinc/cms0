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

package org.mintjams.rt.cms.internal.script;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.PathNotFoundException;
import javax.jcr.RepositoryException;
import javax.jcr.Session;

import org.codehaus.groovy.control.CompilationFailedException;
import org.codehaus.groovy.control.CompilationUnit;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.runtime.InvokerHelper;
import org.mintjams.jcr.nodetype.NodeType;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.WorkspaceDelegatingClassLoader;
import org.mintjams.rt.cms.internal.script.engine.ScriptCacheManager;
import org.mintjams.rt.cms.internal.security.CmsServiceCredentials;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.io.Closer;
import org.mintjams.tools.io.IOs;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.osgi.Registration;
import org.osgi.service.event.Event;
import org.osgi.service.event.EventConstants;
import org.osgi.service.event.EventHandler;

import groovy.lang.GroovyClassLoader;
import groovy.lang.GroovyCodeSource;

public class WorkspaceClassLoaderProvider implements Closeable, Adaptable {

	private final String fWorkspaceName;
	private final Path fCachePath;
	private final Map<Path, String> fCachedFiles = new HashMap<>();
	private final Closer fCloser = Closer.create();
	// Read by getClassLoader()/adaptTo() without holding fCachedFiles (the hot
	// class-loading path), and swapped under fCachedFiles by reload(); volatile so
	// the swap publishes safely and readers never see a stale reference.
	private volatile WorkspaceClassLoader fWorkspaceClassLoader;
	private volatile GroovyClassLoader fGroovyClassLoader;
	// One instance for the life of the provider: the script engine factories
	// register their caches once, at construction, so the registrations have to
	// outlive every reload for the caches to be cleared each time.
	private final ScriptCacheManager fScriptCacheManager = new ScriptCacheManager();
	private boolean fHasChanges;

	public WorkspaceClassLoaderProvider(String workspaceName) throws IOException {
		fWorkspaceName = workspaceName;
		fCachePath = Files.createTempDirectory(CmsService.getTemporaryDirectoryPath(), "cld-");
	}

	public synchronized void open() throws IOException, RepositoryException {
		reload(true);
		Deployer deployer = fCloser.register(new Deployer());
		deployer.open();
		Reloader reloader = fCloser.register(new Reloader());
		reloader.open();
	}

	@Override
	public synchronized void close() throws IOException {
		GroovyClassLoader groovyClassLoader;
		WorkspaceClassLoader workspaceClassLoader;
		synchronized (fCachedFiles) {
			groovyClassLoader = fGroovyClassLoader;
			workspaceClassLoader = fWorkspaceClassLoader;
			fGroovyClassLoader = null;
			fWorkspaceClassLoader = null;
		}
		retire(groovyClassLoader, workspaceClassLoader);
		fCloser.close();
	}

	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		return null;
	}

	public String getWorkspaceName() {
		return fWorkspaceName;
	}

	public Path getCachePath() {
		return fCachePath;
	}

	public ClassLoader getClassLoader() {
		return fWorkspaceClassLoader;
	}

	// Retires a generation that can no longer be handed out. A script may still be
	// compiling on its GroovyClassLoader - an EIP route or a request that obtained
	// it before the swap - so the loader's caches are left alone:
	// GroovyClassLoader.clearCache() empties the class cache under that compile, and
	// when the compile then needs a class it had already resolved from that cache
	// (a superclass, when its subclass is defined), Groovy recompiles it from source
	// while still holding the source cache's lock, which it cannot take a second
	// time: the thread waits on itself forever, and every later clearCache() on the
	// loader with it. Only the meta classes are released here, as clearCache() would;
	// the loader and the classes it defined are collected once nothing uses them.
	// Called without holding fCachedFiles, so that nothing done here can keep the
	// Deployer, its event delivery or close() waiting.
	private void retire(GroovyClassLoader groovyClassLoader, WorkspaceClassLoader workspaceClassLoader) {
		if (groovyClassLoader != null) {
			for (Class<?> c : groovyClassLoader.getLoadedClasses()) {
				InvokerHelper.removeClass(c);
			}
		}
		if (workspaceClassLoader != null) {
			IOs.closeQuietly(workspaceClassLoader);
		}
		fScriptCacheManager.clearCache();
	}

	private void openClassLoader() {
		WorkspaceClassLoader workspaceClassLoader;
		try {
			List<URL> urls = new ArrayList<>();
			collectFiles("lib", urls);
			addIfExists("usr/local/classes", urls);
			collectFiles("usr/local/lib", urls);
			addIfExists("content/WEB-INF/classes", urls);
			collectFiles("content/WEB-INF/lib", urls);
			workspaceClassLoader = new WorkspaceClassLoader(urls.toArray(URL[]::new));
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IllegalStateException.class, "An error occurred while creating the class loader: " + fWorkspaceName);
		}
		GroovyClassLoader groovyClassLoader = new WorkspaceGroovyClassLoader(new WorkspaceDelegatingClassLoader(fWorkspaceName));

		// Publish the sibling loader first and the workspace class loader last:
		// getClassLoader() keys off fWorkspaceClassLoader, so by the time a reader
		// can observe it the GroovyClassLoader that a caller may adapt to from it
		// is already in place.
		fGroovyClassLoader = groovyClassLoader;
		fWorkspaceClassLoader = workspaceClassLoader;
	}

	private void reload(boolean force) {
		GroovyClassLoader previousGroovyClassLoader;
		WorkspaceClassLoader previousWorkspaceClassLoader;
		synchronized (fCachedFiles) {
			if (!force) {
				if (!fHasChanges) {
					return;
				}
			}

			fHasChanges = false;
			// Build the replacement generation before retiring the current one, and
			// publish it with a single (volatile) assignment inside openClassLoader,
			// so a concurrent getClassLoader() - an EIP route or a script loading a
			// class on another thread while a reload runs - never observes the
			// momentary null that a close-then-open would expose. The previous
			// generation keeps serving until the replacement is ready, and is only
			// retired once it can no longer be handed out.
			previousGroovyClassLoader = fGroovyClassLoader;
			previousWorkspaceClassLoader = fWorkspaceClassLoader;

			openClassLoader();
		}

		retire(previousGroovyClassLoader, previousWorkspaceClassLoader);

		CmsService.getLogger(getClass()).info("The class loader has been reloaded successfully.");
	}

	private void reload() {
		reload(false);
	}

	private void addIfExists(String directoryPath, List<URL> urls) throws IOException {
		addIfExists(fCachePath.resolve(directoryPath), urls);
	}

	private void addIfExists(Path directoryPath, List<URL> urls) throws IOException {
		if (!Files.exists(directoryPath) || !Files.isDirectory(directoryPath)) {
			return;
		}

		urls.add(directoryPath.toUri().toURL());
	}

	private void collectFiles(String directoryPath, List<URL> urls) throws IOException {
		collectFiles(fCachePath.resolve(directoryPath), urls);
	}

	private void collectFiles(Path directoryPath, List<URL> urls) throws IOException {
		if (!Files.exists(directoryPath) || !Files.isDirectory(directoryPath)) {
			return;
		}

		try (Stream<Path> stream = Files.list(directoryPath)) {
			stream.forEach(path -> {
				try {
					if (Files.isDirectory(path)) {
						collectFiles(path, urls);
						return;
					}

					urls.add(path.toUri().toURL());
				} catch (IOException ex) {
					throw (IllegalStateException) new IllegalStateException(ex.getMessage()).initCause(ex);
				}
			});
		}
	}

	public class WorkspaceClassLoader extends URLClassLoader implements Adaptable {
		private WorkspaceClassLoader(URL[] urls) {
			super(WorkspaceClassLoader.class.getSimpleName() + "/" + getWorkspaceName(), urls, CmsService.getDefault().getBundleClassLoader());
		}

		@SuppressWarnings("unchecked")
		@Override
		public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
			if (adapterType.equals(GroovyClassLoader.class)) {
				return (AdapterType) fGroovyClassLoader;
			}

			if (adapterType.equals(ScriptCacheManager.class)) {
				return (AdapterType) fScriptCacheManager;
			}

			return null;
		}
	}

	/**
	 * Puts the classes of one compile into the class cache together, and only
	 * when they agree with what is there.
	 * <p>
	 * A compile that needs a workspace class not in the cache yet compiles that
	 * class's source along with it. Compiles run side by side - EIP routes
	 * starting together, dashboard providers - and two of them can each define
	 * their own copy of a class both need. Groovy puts every class a compile
	 * defined into the cache as the compile ends, replacing what is there, so the
	 * cache could end up mixing the two: a class from one compile whose
	 * constructor takes a class from the other, and a call between them finds no
	 * matching constructor.
	 * <p>
	 * Here the classes a compile defined are held back until it ends. If none of
	 * them has been cached by another compile in the meantime, they all go in at
	 * once. If one has, none of them goes in and the compile runs again, now
	 * taking those classes from the cache - or, when the class compiled is itself
	 * the one cached meanwhile, the cached class is used. A class declared in a
	 * script is defined anew by every compile of that script and has no source of
	 * its own to be taken from; it replaces the cached one, as before.
	 * <p>
	 * No lock is held while compiling: a compile loads classes, and the JVM holds
	 * a class loader's lock while it loads a class through it, so a lock held
	 * across a compile can wait on a thread that waits on it.
	 */
	private static class WorkspaceGroovyClassLoader extends GroovyClassLoader {
		// Attempts at a compile whose workspace classes another compile cached first.
		private static final int MAX_ATTEMPTS = 5;

		static {
			registerAsParallelCapable();
		}

		private final ThreadLocal<Compile> fCompile = new ThreadLocal<>();
		private final Object fCacheLock = new Object();

		private WorkspaceGroovyClassLoader(ClassLoader parent) {
			super(parent);
		}

		@SuppressWarnings("rawtypes")
		@Override
		public Class parseClass(GroovyCodeSource codeSource, boolean shouldCacheSource) throws CompilationFailedException {
			for (int attempt = 1;; attempt++) {
				Compile compile = new Compile();
				Compile outer = fCompile.get();
				fCompile.set(compile);
				Class<?> compiled;
				try {
					// Not through the source cache: a compile whose classes are
					// discarded must not be handed out from there afterwards.
					compiled = super.parseClass(codeSource, false);
				} finally {
					if (outer == null) {
						fCompile.remove();
					} else {
						fCompile.set(outer);
					}
				}

				List<String> taken;
				synchronized (fCacheLock) {
					taken = compile.getTakenNames();
					if (taken.isEmpty()) {
						compile.commit();
						return compiled;
					}
				}

				if (taken.contains(compiled.getName())) {
					Class<?> cached = getClassCacheEntry(compiled.getName());
					if (cached != null) {
						return cached;
					}
				}

				if (attempt < MAX_ATTEMPTS && hasSource(taken)) {
					continue;
				}

				synchronized (fCacheLock) {
					compile.commit();
				}
				return compiled;
			}
		}

		@Override
		protected ClassCollector createCollector(CompilationUnit unit, SourceUnit su) {
			ClassCollector collector = super.createCollector(unit, su);
			Compile compile = fCompile.get();
			if (compile != null && compile.fDefiningClassLoader == null) {
				compile.fDefiningClassLoader = collector.getDefiningClassLoader();
			}
			return collector;
		}

		@SuppressWarnings("rawtypes")
		@Override
		protected void setClassCacheEntry(Class cls) {
			Compile compile = fCompile.get();
			if (compile != null && compile.defines(cls)) {
				compile.fClasses.add(cls);
				return;
			}

			super.setClassCacheEntry(cls);
		}

		private void cache(Class<?> cls) {
			super.setClassCacheEntry(cls);
		}

		private boolean hasSource(List<String> classNames) {
			for (String className : classNames) {
				try {
					if (getResourceLoader().loadGroovySource(className) != null) {
						return true;
					}
				} catch (MalformedURLException ignore) {}
			}
			return false;
		}

		private class Compile {
			private GroovyClassLoader fDefiningClassLoader;
			private final List<Class<?>> fClasses = new ArrayList<>();

			private boolean defines(Class<?> cls) {
				return fDefiningClassLoader != null && cls.getClassLoader() == fDefiningClassLoader;
			}

			// The names among this compile's classes that the cache now holds
			// another class for.
			private List<String> getTakenNames() {
				List<String> l = new ArrayList<>();
				for (Class<?> cls : fClasses) {
					Class<?> cached = getClassCacheEntry(cls.getName());
					if (cached != null && cached != cls) {
						l.add(cls.getName());
					}
				}
				return l;
			}

			private void commit() {
				for (Class<?> cls : fClasses) {
					cache(cls);
				}
			}
		}
	}

	/**
	 * An instance is opened once and closed once: after {@link #close()} it
	 * stays closed, and the next start creates a new instance. Do not open
	 * it again.
	 */
	private class Deployer implements EventHandler, Closeable {
		private Thread fThread;
		private boolean fCloseRequested;
		private final List<Event> fEvents = new ArrayList<>();
		private final List<String> fPaths = new ArrayList<>();
		private Registration<EventHandler> fEventHandlerRegistration;

		private Deployer() {
			fPaths.add("/lib");
			fPaths.add("/usr/local/classes");
			fPaths.add("/usr/local/lib");
			fPaths.add("/content/WEB-INF/classes");
			fPaths.add("/content/WEB-INF/lib");
			if (getWorkspaceName().equals("system")) {
				fPaths.add("/usr/share/classes");
				fPaths.add("/usr/share/lib");
			}
		}

		@Override
		public void handleEvent(Event event) {
			synchronized (fEvents) {
				fEvents.add(event);
				fEvents.notifyAll();
			}
		}

		private Deployer open() throws IOException, RepositoryException {
			if (fThread != null) {
				return this;
			}

			Session session = null;
			try {
				session = CmsService.getRepository().login(new CmsServiceCredentials(), getWorkspaceName());
				for (String e : fPaths) {
					try {
						deploy(session.getNode(e));
					} catch (PathNotFoundException ignore) {}
				}
			} finally {
				try {
					session.logout();
				} catch (Throwable ignore) {}
			}

			fThread = new Thread(new Task());
			fThread.setDaemon(true);
			fThread.start();

			fEventHandlerRegistration = fCloser.register(Registration.newBuilder(EventHandler.class)
					.setService(this)
					.setProperty(EventConstants.EVENT_TOPIC, new String[] { Node.class.getName().replace(".", "/") + "/*" })
					.setProperty(EventConstants.EVENT_FILTER, "(workspace=" + getWorkspaceName() + ")")
					.setBundleContext(CmsService.getDefault().getBundleContext())
					.build());

			return this;
		}

		@Override
		public void close() throws IOException {
			if (fCloseRequested) {
				return;
			}

			fCloseRequested = true;
			IOs.closeQuietly(fEventHandlerRegistration);
			synchronized (fEvents) {
				fEvents.notifyAll();
			}
			try {
				fThread.interrupt();
				fThread.join(10000);
			} catch (InterruptedException ignore) {}
			fThread = null;
		}

		private void deploy(Node item) throws IOException, RepositoryException {
			if (item.getPrimaryNodeType().getName().equals(NodeType.NT_FILE_NAME)) {
				synchronized (fCachedFiles) {
					String itemPath = item.getPath();
					Path path = fCachePath.resolve(itemPath.substring(1));
					Files.createDirectories(path.getParent());
					try (OutputStream out = Files.newOutputStream(path)) {
						try (InputStream in = JCRs.getContentAsStream(item)) {
							IOs.copy(in, out);
						}
					}
					fCachedFiles.put(path, itemPath);
					fHasChanges = true;
					CmsService.getLogger(getClass()).info("Deployed: " + itemPath);
				}
				return;
			}

			if (item.getPrimaryNodeType().getName().equals(NodeType.NT_FOLDER_NAME)) {
				NodeIterator i = item.getNodes();
				while (i.hasNext()) {
					deploy(i.nextNode());
				}
				return;
			}
		}

		private void undeploy(String itemPath, Event event) throws IOException, RepositoryException {
			String nodeType = event.getProperty("type").toString();

			if (nodeType.equals(NodeType.NT_FILE_NAME)) {
				synchronized (fCachedFiles) {
					Path path = fCachePath.resolve(itemPath.substring(1));
					fCachedFiles.remove(path);
					Files.deleteIfExists(path);
					fHasChanges = true;
					CmsService.getLogger(getClass()).info("Undeployed: " + itemPath);
				}
				return;
			}

			if (nodeType.equals(NodeType.NT_FOLDER_NAME)) {
				synchronized (fCachedFiles) {
					Path parentPath = fCachePath.resolve(itemPath.substring(1));
					for (Path path : fCachedFiles.keySet().toArray(Path[]::new)) {
						if (path.startsWith(parentPath)) {
							String removedItemPath = fCachedFiles.remove(path);
							if (removedItemPath != null) {
								fHasChanges = true;
								CmsService.getLogger(getClass()).info("Undeployed: " + removedItemPath);
							}
						}
					}
					IOs.deleteIfExists(parentPath);
				}
				return;
			}
		}

		private class Task implements Runnable {
			@Override
			public void run() {
				while (!fCloseRequested) {
					if (Thread.interrupted()) {
						fCloseRequested = true;
						break;
					}
					Event event = null;
					synchronized (fEvents) {
						if (!fEvents.isEmpty()) {
							event = fEvents.remove(0);
						}
					}

					if (event == null) {
						// The queue has run dry: apply what was deployed. Not under
						// fEvents, so that handleEvent() - called on the event delivery
						// thread - never waits for a reload.
						reload();
						synchronized (fEvents) {
							if (fEvents.isEmpty() && !fCloseRequested) {
								try {
									fEvents.wait();
								} catch (InterruptedException ignore) {}
							}
						}
						continue;
					}

					if (Thread.interrupted()) {
						fCloseRequested = true;
						break;
					}

					try {
						String topic = event.getTopic();
						if (topic.endsWith("/ADDED") || topic.endsWith("/CHANGED") || topic.endsWith("/MOVED")) {
							if (topic.endsWith("/MOVED")) {
								String srcPath = event.getProperty("source_path").toString();
								if (pathMatches(srcPath)) {
									undeploy(srcPath, event);
								}
							}

							String path = event.getProperty("path").toString();
							if (!pathMatches(path)) {
								continue;
							}

							String type = event.getProperty("type").toString();
							if (!type.equals(NodeType.NT_FILE_NAME)) {
								continue;
							}

							Session session = null;
							try {
								session = CmsService.getRepository().login(new CmsServiceCredentials(), getWorkspaceName());
								deploy(session.getNodeByIdentifier(event.getProperty("identifier").toString()));
							} finally {
								try {
									session.logout();
								} catch (Throwable ignore) {}
							}
						} else if (topic.endsWith("/REMOVED")) {
							String path = event.getProperty("path").toString();
							if (!pathMatches(path)) {
								continue;
							}

							undeploy(path, event);
						}
					} catch (Throwable ex) {}
				}
			}

			private boolean pathMatches(String path) {
				for (String e : fPaths) {
					if (path.startsWith(e + "/")) {
						return true;
					}
				}
				return false;
			}
		}
	}

	/**
	 * An instance is opened once and closed once: after {@link #close()} it
	 * stays closed, and the next start creates a new instance. Do not open
	 * it again.
	 */
	private class Reloader implements Closeable {
		private Thread fThread;
		private boolean fCloseRequested;
		private final Object fLock = new Object();

		private Reloader open() {
			if (fThread != null) {
				return this;
			}

			fThread = new Thread(new Task());
			fThread.setDaemon(true);
			fThread.start();

			return this;
		}

		@Override
		public void close() throws IOException {
			if (fCloseRequested) {
				return;
			}

			fCloseRequested = true;
			synchronized (fLock) {
				fLock.notifyAll();
			}
			try {
				fThread.interrupt();
				fThread.join(10000);
			} catch (InterruptedException ignore) {}
			fThread = null;
		}

		private class Task implements Runnable {
			@Override
			public void run() {
				while (!fCloseRequested) {
					if (Thread.interrupted()) {
						fCloseRequested = true;
						break;
					}
					synchronized (fLock) {
						try {
							fLock.wait(CmsService.getConfiguration().getClassLoaderRefreshInterval() * 3600000);
						} catch (InterruptedException ignore) {}
					}

					if (fCloseRequested) {
						continue;
					}

					reload(true);
				}
			}
		}
	}

}
