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

package org.mintjams.rt.jcr.internal;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.jcr.RepositoryException;

import org.mintjams.cms.config.FrameworkProperties;
import org.mintjams.cms.config.RepositoryLocation;
import org.mintjams.jcr.security.EveryonePrincipal;
import org.mintjams.jcr.security.Group;
import org.mintjams.jcr.security.GroupPrincipal;
import org.mintjams.jcr.security.GuestPrincipal;
import org.mintjams.jcr.security.PrincipalIds;
import org.mintjams.jcr.security.PrincipalNotFoundException;
import org.mintjams.jcr.security.PrincipalUnavailableException;
import org.mintjams.jcr.security.Role;
import org.mintjams.jcr.security.RolePrincipal;
import org.mintjams.jcr.security.User;
import org.mintjams.jcr.security.UserPrincipal;
import org.mintjams.jcr.service.Bootstrap;
import org.mintjams.jcr.spi.security.Authenticator;
import org.mintjams.jcr.spi.security.IdentityProvider;
import org.mintjams.jcr.spi.security.PrincipalProvider;
import org.mintjams.searchindex.SearchIndexFactory;
import org.mintjams.tools.io.Closer;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;
import org.mintjams.tools.osgi.Registration;
import org.mintjams.tools.osgi.Tracker;
import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;
import org.osgi.service.event.Event;
import org.osgi.service.event.EventAdmin;
import org.osgi.service.log.Logger;
import org.osgi.service.log.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

public class Activator implements BundleActivator {

	private static Activator fActivator;
	private BundleContext fBundleContext;
	private final Closer fCloser = Closer.create();
	private Tracker<LoggerFactory> fLoggerFactoryTracker;
	private Tracker<EventAdmin> fEventAdminTracker;
	private Tracker<SearchIndexFactory> fSearchIndexFactoryTracker;
	private Tracker<Authenticator> fAuthenticatorTracker;
	private Tracker<PrincipalProvider> fPrincipalProviderTracker;
	private Tracker<IdentityProvider> fIdentityProviderTracker;
	private JcrBootstrap fBootstrap;
	private final ObjectMapper fObjectMapper = new ObjectMapper();

	private Tracker.Listener<Object> fTrackerListener = new Tracker.Listener<Object>() {
		@Override
		public void on(Tracker.Event<Object> event) {
			if (event instanceof Tracker.ServiceAddingEvent) {
				try {
					open();
				} catch (Throwable ignore) {}
				return;
			}

			if (event instanceof Tracker.ServiceRemovedEvent) {
				try {
					close();
				} catch (Throwable ignore) {}
				return;
			}
		}
	};

	@Override
	public void start(BundleContext bc) throws Exception {
		fBundleContext = bc;
		fActivator = this;

		// The API bundle reads etc/secret.key and etc/secrets.yml without an
		// OSGi context; it learns where the repository is from the first
		// bundle that knows, before the first jcr.yml value is resolved.
		FrameworkProperties.setSource(bc::getProperty);
		RepositoryLocation.set(Path.of(Strings.defaultIfEmpty(
				bc.getProperty(RepositoryLocation.SYSTEM_PROPERTY), "repository")));

		fLoggerFactoryTracker = fCloser.register(Tracker.newBuilder(LoggerFactory.class)
				.setBundleContext(fBundleContext)
				.setListener(fTrackerListener)
				.build());
		fLoggerFactoryTracker.open();

		fEventAdminTracker = fCloser.register(Tracker.newBuilder(EventAdmin.class)
				.setBundleContext(fBundleContext)
				.setListener(fTrackerListener)
				.build());
		fEventAdminTracker.open();

		fSearchIndexFactoryTracker = fCloser.register(Tracker.newBuilder(SearchIndexFactory.class)
				.setBundleContext(fBundleContext)
				.setListener(fTrackerListener)
				.build());
		fSearchIndexFactoryTracker.open();

		fAuthenticatorTracker = fCloser.register(Tracker.newBuilder(Authenticator.class)
				.setBundleContext(fBundleContext)
				.build());
		fAuthenticatorTracker.open();

		fPrincipalProviderTracker = fCloser.register(Tracker.newBuilder(PrincipalProvider.class)
				.setBundleContext(fBundleContext)
				.build());
		fPrincipalProviderTracker.open();

		fIdentityProviderTracker = fCloser.register(Tracker.newBuilder(IdentityProvider.class)
				.setBundleContext(fBundleContext)
				.build());
		fIdentityProviderTracker.open();
	}

	@Override
	public void stop(BundleContext bc) throws Exception {
		close();
		FrameworkProperties.setSource(null);
		fActivator = null;
		fBundleContext = null;
	}

	private synchronized void open() throws IOException {
		if (fLoggerFactoryTracker.getTrackingCount() == 0 ||
				fEventAdminTracker.getTrackingCount() == 0 ||
				fSearchIndexFactoryTracker.getTrackingCount() == 0) {
			return;
		}

		fBootstrap = new JcrBootstrap();
		fCloser.add(Registration.newBuilder(Bootstrap.class)
				.setService(fBootstrap)
				.setBundleContext(fBundleContext)
				.build());
	}

	private synchronized void close() throws IOException {
		fCloser.close();
	}

	public static Activator getDefault() {
		return fActivator;
	}

	public BundleContext getBundleContext() {
		return fBundleContext;
	}

	public Logger getLogger(Class<?> type) {
		return fLoggerFactoryTracker.getService().getLogger(type);
	}

	public void postEvent(String topic, Map<String, ?> properties) {
		fEventAdminTracker.getService().postEvent(new Event(topic, properties));
	}

	public SearchIndexFactory getSearchIndexFactory() {
		return fSearchIndexFactoryTracker.getService();
	}

	public JcrBootstrap getBootstrap() {
		return fBootstrap;
	}

	public JcrRepository getRepository() {
		Bootstrap bootstrap = getDefault().fBootstrap;
		if (bootstrap == null) {
			throw new IllegalStateException("The repository has not started.");
		}

		JcrRepository repository = (JcrRepository) getBootstrap().getRepository();
		if (repository == null) {
			throw new IllegalStateException("The repository has not started.");
		}

		return repository;
	}

	public Collection<Authenticator> getAuthenticators() {
		return fAuthenticatorTracker.getServices();
	}

	public List<PrincipalProvider> getPrincipalProviders() {
		List<PrincipalProvider> l = new ArrayList<>();
		try {
			List<String> classNames = getRepository().getConfiguration().getPrincipalProviderServices();
			for (PrincipalProvider provider : getDefault().fPrincipalProviderTracker.getServices()) {
				if (classNames.contains(provider.getClass().getName())) {
					l.add(provider);
				}
			}
		} catch (RepositoryException ex) {
			throw Cause.create(ex).wrap(IllegalStateException.class);
		}
		return l;
	}

	public List<IdentityProvider> getIdentityProviders() {
		List<IdentityProvider> l = new ArrayList<>();
		try {
			List<String> classNames = getRepository().getConfiguration().getIdentityProviderServices();
			for (IdentityProvider provider : getDefault().fIdentityProviderTracker.getServices()) {
				if (classNames.contains(provider.getClass().getName())) {
					l.add(provider);
				}
			}
		} catch (RepositoryException ex) {
			throw Cause.create(ex).wrap(IllegalStateException.class);
		}
		return l;
	}

	/**
	 * The principal a name stands for, from the first principal provider that
	 * resolves it. {@link PrincipalNotFoundException} only when every provider
	 * could look and none knows the name; when one of them could not look (its
	 * store cannot be read at the moment) and no other resolved the name, that
	 * is {@link PrincipalUnavailableException}: a sign-in refused because the
	 * store was busy must not read as "no such user".
	 */
	public Principal getPrincipal(String name) throws PrincipalNotFoundException, PrincipalUnavailableException {
		if (name.equals(GuestPrincipal.NAME)) {
			return new GuestPrincipal();
		}
		if (name.equals(EveryonePrincipal.NAME)) {
			return new EveryonePrincipal();
		}

		Throwable failure = null;
		for (PrincipalProvider principalProvider : getPrincipalProviders()) {
			try {
				return principalProvider.getPrincipal(name);
			} catch (PrincipalNotFoundException | UnsupportedOperationException ignore) {
				// ignore
			} catch (Throwable ex) {
				if (failure == null) {
					failure = ex;
				}
			}
		}

		if (failure != null) {
			throw unavailable("The principal could not be looked up: " + name, failure);
		}
		throw new PrincipalNotFoundException(name);
	}

	private static PrincipalUnavailableException unavailable(String message, Throwable cause) {
		if (cause instanceof PrincipalUnavailableException) {
			return (PrincipalUnavailableException) cause;
		}
		return new PrincipalUnavailableException(message, cause);
	}

	/**
	 * Whether a principal is known by the name, across the configured
	 * principal providers, told apart from "cannot be told":
	 * {@link #getPrincipal(String)} answers {@link PrincipalNotFoundException}
	 * for both, which is right for a login and wrong for whoever is about to
	 * remove what names the principal.
	 *
	 * <p>{@code true} as soon as one provider knows the name. {@code false}
	 * only when every provider named in the configuration is running, none of
	 * them failed, and at least one could look (a provider that does not
	 * resolve names is not asked). Anything else — the repository not started,
	 * a provider not registered yet or stopped, a provider that failed or
	 * could not read its store — is {@link PrincipalUnavailableException}.
	 */
	public boolean hasPrincipal(String name) throws PrincipalUnavailableException {
		if (GuestPrincipal.NAME.equals(name) || EveryonePrincipal.NAME.equals(name)) {
			return true;
		}

		List<String> configured;
		List<PrincipalProvider> providers;
		try {
			configured = getRepository().getConfiguration().getPrincipalProviderServices();
			providers = getPrincipalProviders();
		} catch (Throwable ex) {
			throw new PrincipalUnavailableException("The principal providers are not available.", ex);
		}

		boolean answered = false;
		PrincipalProvider failed = null;
		Throwable failure = null;
		for (PrincipalProvider provider : providers) {
			try {
				if (provider.hasPrincipal(name)) {
					return true;
				}
				answered = true;
			} catch (UnsupportedOperationException ignore) {
				// This provider does not resolve names.
			} catch (Throwable ex) {
				if (failure == null) {
					failed = provider;
					failure = ex;
				}
			}
		}
		if (failure != null) {
			throw new PrincipalUnavailableException("The principal provider " + failed.getClass().getName()
					+ " could not tell whether the principal exists: " + name, failure);
		}

		List<String> missing = new ArrayList<>(configured);
		for (PrincipalProvider provider : providers) {
			missing.remove(provider.getClass().getName());
		}
		if (!missing.isEmpty()) {
			throw new PrincipalUnavailableException("The principal provider(s) " + missing + " are not running.");
		}
		if (!answered) {
			throw new PrincipalUnavailableException("No principal provider resolves principal names.");
		}
		return false;
	}

	/**
	 * The groups the user is a member of, across every principal provider: the
	 * groups each provider reports and every ancestor of them, by their
	 * hierarchical ids, each once (see {@link PrincipalIds#expand}). A provider
	 * that cannot read its store fails the whole answer with
	 * {@link PrincipalUnavailableException}: the groups the others reported
	 * are not all of them, and a deny entry naming a missing one would be lost.
	 */
	public Collection<GroupPrincipal> getMemberOf(Principal principal) throws PrincipalNotFoundException, PrincipalUnavailableException {
		if (!(principal instanceof UserPrincipal)) {
			throw new IllegalArgumentException("Principal must be a user principal: " + principal.getName());
		}
		if (principal instanceof GuestPrincipal) {
			return List.of();
		}

		Map<String, GroupPrincipal> reported = new LinkedHashMap<>();
		for (PrincipalProvider principalManager : getDefault().fPrincipalProviderTracker.getServices()) {
			try {
				for (GroupPrincipal p : principalManager.getMemberOf(principal)) {
					String id = PrincipalIds.normalize(p.getName());
					if (id != null) {
						reported.putIfAbsent(id, p.getName().equals(id) ? p : new HierarchicalGroupPrincipal(id));
					}
				}
			} catch (PrincipalNotFoundException | UnsupportedOperationException ignore) {
				// ignore
			} catch (Throwable ex) {
				throw unavailable("The groups could not be looked up: " + principal.getName(), ex);
			}
		}
		List<GroupPrincipal> memberOf = new ArrayList<>();
		for (String id : PrincipalIds.expand(reported.keySet())) {
			GroupPrincipal p = reported.get(id);
			memberOf.add((p != null) ? p : new HierarchicalGroupPrincipal(id));
		}
		return memberOf;
	}

	/**
	 * The roles the user holds, across every principal provider: the roles each
	 * provider reports and every ancestor of them, by their hierarchical ids,
	 * each once (see {@link PrincipalIds#expand}). A provider that cannot read
	 * its store fails the whole answer with {@link PrincipalUnavailableException}.
	 */
	public Collection<RolePrincipal> getRolesOf(Principal principal) throws PrincipalNotFoundException, PrincipalUnavailableException {
		if (!(principal instanceof UserPrincipal)) {
			throw new IllegalArgumentException("Principal must be a user principal: " + principal.getName());
		}
		if (principal instanceof GuestPrincipal) {
			return List.of();
		}

		Map<String, RolePrincipal> reported = new LinkedHashMap<>();
		for (PrincipalProvider principalManager : getDefault().fPrincipalProviderTracker.getServices()) {
			try {
				for (RolePrincipal p : principalManager.getRolesOf(principal)) {
					String id = PrincipalIds.normalize(p.getName());
					if (id != null) {
						reported.putIfAbsent(id, p.getName().equals(id) ? p : new HierarchicalRolePrincipal(id));
					}
				}
			} catch (PrincipalNotFoundException | UnsupportedOperationException ignore) {
				// ignore
			} catch (Throwable ex) {
				throw unavailable("The roles could not be looked up: " + principal.getName(), ex);
			}
		}
		List<RolePrincipal> roles = new ArrayList<>();
		for (String id : PrincipalIds.expand(reported.keySet())) {
			RolePrincipal p = reported.get(id);
			roles.add((p != null) ? p : new HierarchicalRolePrincipal(id));
		}
		return roles;
	}

	/** An ancestor group a provider did not report by itself. */
	private static final class HierarchicalGroupPrincipal implements GroupPrincipal {
		private final String fName;

		private HierarchicalGroupPrincipal(String name) {
			fName = name;
		}

		@Override
		public String getName() {
			return fName;
		}

		@Override
		public int hashCode() {
			return (GroupPrincipal.class.getSimpleName() + "|" + getName()).hashCode();
		}

		@Override
		public boolean equals(Object obj) {
			return (obj instanceof GroupPrincipal) && ((GroupPrincipal) obj).getName().equals(fName);
		}

		@Override
		public String toString() {
			return fName;
		}
	}

	/** An ancestor role a provider did not report by itself. */
	private static final class HierarchicalRolePrincipal implements RolePrincipal {
		private final String fName;

		private HierarchicalRolePrincipal(String name) {
			fName = name;
		}

		@Override
		public String getName() {
			return fName;
		}

		@Override
		public int hashCode() {
			return (RolePrincipal.class.getSimpleName() + "|" + getName()).hashCode();
		}

		@Override
		public boolean equals(Object obj) {
			return (obj instanceof RolePrincipal) && ((RolePrincipal) obj).getName().equals(fName);
		}

		@Override
		public String toString() {
			return fName;
		}
	}

	public User getUser(String identifier) {
		for (IdentityProvider provider : getIdentityProviders()) {
			try {
				return provider.getUser(identifier);
			} catch (UnsupportedOperationException ignore) {
				// ignore
			} catch (Throwable ex) {
				throw Cause.create(ex).wrap(IllegalStateException.class);
			}
		}
		return null;
	}

	public Group getGroup(String identifier) {
		for (IdentityProvider provider : getIdentityProviders()) {
			try {
				return provider.getGroup(identifier);
			} catch (UnsupportedOperationException ignore) {
				// ignore
			} catch (Throwable ex) {
				throw Cause.create(ex).wrap(IllegalStateException.class);
			}
		}
		return null;
	}

	public Role getRole(String identifier) {
		for (IdentityProvider provider : getIdentityProviders()) {
			try {
				return provider.getRole(identifier);
			} catch (UnsupportedOperationException ignore) {
				// ignore
			} catch (Throwable ex) {
				throw Cause.create(ex).wrap(IllegalStateException.class);
			}
		}
		return null;
	}

	public Path getTemporaryDirectoryPath() {
		Path path = null;
		try {
			path = getRepository().getConfiguration().getTmpPath();
		} catch (Throwable ignore) {}
		if (path == null) {
			path = Paths.get(System.getProperty("java.io.tmpdir"));
		}
		return path;
	}

	public String toJSON(Object value) throws IOException {
		return fObjectMapper.writeValueAsString(value);
	}

	@SuppressWarnings("unchecked")
	public <T> T parseJSON(String value) throws IOException {
		if (value == null) {
			return null;
		}
		return (T) fObjectMapper.readValue(value, new TypeReference<>() {});
	}

}
