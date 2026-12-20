# org.apache.felix.http.jetty12 (patched)

Apache Felix HTTP Jetty 12 (Jetty 12.1, in the variant that embeds Jetty's
WebSocket support) with three changes: Jetty's session store can be
supplied by an OSGi service, a relative path given to
`ServletRequest.getRequestDispatcher` is resolved against the request path,
as the Servlet specification asks (a bug in Felix HTTP base, which the jar
embeds), and forwarding headers count only from trusted proxies. This is an Eclipse PDE plug-in project like the
other bundles: the unchanged upstream jar lives in `lib/` and is embedded on
the `Bundle-ClassPath`, the few sources we patch live in `src/`, and the
exported bundle goes into `felix-dist/bundle`.

## Why

Jetty's `SessionHandler` resolves its `SessionCacheFactory` and
`SessionDataStoreFactory` from the beans of the Jetty `Server` while it starts
(`SessionHandler.doStart()`). A bean added afterwards is never seen. Felix
creates the server and starts it inside `JettyService.initializeJetty()` and
offers no hook that runs in between (`ConnectorFactory` is called after
`server.start()`; there is no `JettyCustomizer` and no jetty.xml support), so
without this patch the session store cannot be replaced from another bundle.

Felix HTTP base resolves a relative path given to
`ServletRequest.getRequestDispatcher` by appending it to the servlet path
(`UriUtils.concat(getServletPath(), path)`, `ServletRequestWrapper`). The
Servlet specification (3.0, section 9.1) makes it relative to the current
request, and Jetty and Tomcat resolve it against the parent of the request
path within the context (servlet path plus path info). With a servlet mapped
to `/bin/cms.cgi/*`, `getRequestDispatcher("inc/part.gsp")` therefore pointed
at `/bin/cms.cgi/inc/part.gsp` instead of a path beside the requested page.
The code is unchanged in Felix HTTP base master (2026-11-09). The base
classes are a private package inside the Jetty jar, so they are patched the
same way as the Jetty ones.

With `org.apache.felix.proxy.load.balancer.connection.enable=true`, Felix
installs Jetty's `ForwardedRequestCustomizer` on the connectors. It takes
`X-Forwarded-*` and `Forwarded` from every request, whoever sent it, and
the left-most value of a list. That is the value a client wrote itself when a
proxy appends to `X-Forwarded-For`. Any client could therefore give itself
another address (and so get around a limit per address), scheme or host.
Felix has no setting for trusted proxies, and neither does Jetty's
customizer.

## What is patched

| File | Change |
| --- | --- |
| `internal/SessionStoreFactoryTracker.java` | New. Tracks `org.eclipse.jetty.session.SessionDataStoreFactory` and `SessionCacheFactory` services; the highest ranking of each kind wins; a change notifies `JettyService`. |
| `internal/JettyService.java` | Opens the tracker in `start()` before Jetty starts. `configureSessionStore()` adds the tracked factories as server beans right after `configureSessionManager()`, before `server.start()`. A factory change restarts Jetty when it is running. With `org.apache.felix.http.session.store.require=true`, Jetty does not start until a `SessionDataStoreFactory` is available. Start / stop / configuration update are serialized on one lock. |
| `internal/JettyConfig.java` | New property `org.apache.felix.http.session.store.require` (default `false`) and `isRequireSessionStore()`. |
| `internal/ForwardedRequestCustomizerFactory.java` | Felix's default `LoadBalancerCustomizerFactory` (registered by `JettyActivator`). Upstream it returns `new ForwardedRequestCustomizer()`. Here it wraps that in a `TrustedProxyCustomizer` built from the framework (or system) property `org.mintjams.http.proxy.trusted`. |
| `internal/TrustedProxyCustomizer.java` | New. If the connection's peer is not a trusted address, removes `Forwarded`, every `X-Forwarded-*`, `X-Proxied-Https`, `Proxy-auth-cert` and `Proxy-ssl-id`, and does not call the delegate. From a trusted peer, it keeps in `X-Forwarded-For` and in `Forwarded` only the client's hop: read from the right, the first address that is not trusted (the left-most when all are; a value that is not an address removes the header). It keeps the right-most `X-Forwarded-Proto/-Host/-Port/-Server`, then calls Jetty's customizer. A Jetty 12 request cannot be changed, so the kept headers are passed on in a `Request.Wrapper`. Trusted: addresses and CIDR ranges (Jetty's `InetAddressSet`). Default `127.0.0.0/8, ::1, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, fc00::/7`; an empty value trusts no one. |
| `../base/internal/dispatch/ServletRequestWrapper.java` | `getRequestDispatcher(path)`: a relative path is resolved against the parent of the current request's path within the context (request URI without the context path, kept encoded because the servlet context decodes it), instead of being appended to the servlet path. From Felix HTTP base 6.0.6, the version the upstream pom embeds. |

The bundle is laid out as

```
META-INF/MANIFEST.MF                         upstream headers + Bundle-ClassPath + X-MintJams-Patch
org/apache/felix/http/jetty/internal/*.class the patched classes (compiled from src/)
org/apache/felix/http/base/internal/dispatch/ServletRequestWrapper.class  the patched base class (same)
lib/org.apache.felix.http.jetty12-2.0.12-with-jetty-websockets.jar
                                             the upstream jar, unchanged
```

`Bundle-ClassPath: ., lib/org.apache.felix.http.jetty12-2.0.12-with-jetty-websockets.jar` puts the
patched classes in front of the upstream ones; everything else is loaded
from the upstream jar as released. `META-INF/MANIFEST.MF` repeats the
upstream manifest's headers (exports, imports, capabilities, activator)
verbatim, except that the build-tool headers are dropped and
`Bundle-RequiredExecutionEnvironment: JavaSE-25` replaces the upstream
`osgi.ee` requirement, like the other bundles. It adds
`Bundle-ClassPath` and the header `X-MintJams-Patch: session-store-factory, relative-request-dispatcher, trusted-proxies`.

`upstream/` holds the unmodified copies of the patched sources so the change
stays reviewable:

```
git diff --no-index bundles/org.apache.felix.http.jetty12/upstream bundles/org.apache.felix.http.jetty12/src
```

## How a bundle supplies the store

Register a `SessionDataStoreFactory` (and optionally a `SessionCacheFactory`,
for example Jetty's own `NullSessionCacheFactory` so that every request reads
the store) as OSGi services. The packages `org.eclipse.jetty.session`
and `org.eclipse.jetty.server` are exported by this bundle. With
`org.apache.felix.http.session.store.require=true` in `conf/config.properties`
the HTTP service waits for the data store factory, so the order in which
bundles start does not matter and Jetty is started exactly once.

Register both factories in one call (one object registered under both
interface names): a change of either factory restarts Jetty, so two separate
registrations at boot cost one restart.

Session attributes pass through the store, so they must be serializable and
small; the CMS credentials, principals and the IdP's pending user are. A
store implementation must restore attributes with the class loader of the
bundle that owns each attribute's class (Jetty's own stores resolve classes
through this bundle's loader, which cannot see application classes).

## Building

Import the directory into Eclipse as an existing project and export it with
the other bundles (Export > Deployable plug-ins and fragments) into
`felix-dist/bundle`. The export is named `org.apache.felix.http.jetty12_2.0.12.jar`;
remove any `org.apache.felix.http.jetty12-*.jar` (the plain upstream file name)
from `felix-dist/bundle`, otherwise Felix finds two bundles with the same
symbolic name and version. The bundle needs
`org.apache.felix.http.servlet-api` 6.1.0 (it provides both the
`javax.servlet` and the `jakarta.servlet` packages).

`src/` comes first on the project's build path, so its classes shadow the
copies inside the upstream jar. `JettyService` names the Jakarta WebSocket
initializer, which this variant of the jar does not embed (an optional import,
used only when a Jakarta WebSocket bundle is deployed); `compile-lib/` holds
the jar needed to compile that reference. It is on `.classpath` and on
`jars.extra.classpath` in `build.properties`, but not in `bin.includes`, so
it is not exported. Any compile warnings are in upstream code and kept so
that `upstream/` and `src/` differ only by the patch.

## Upgrading upstream

1. Put the new upstream jar in `lib/` and remove the old one; update its name
   in `.classpath`, `build.properties` and `Bundle-ClassPath`.
2. Copy the new upstream manifest's headers into `META-INF/MANIFEST.MF`
   (keeping `Bundle-ClassPath`, `Bundle-RequiredExecutionEnvironment` and
   `X-MintJams-Patch`).
3. Copy the new upstream `JettyService.java`, `JettyConfig.java` and
   `ForwardedRequestCustomizerFactory.java` (from the
   Jetty sources jar) and `ServletRequestWrapper.java` (from the sources jar of
   the `org.apache.felix.http.base` version named in the Jetty jar's
   `META-INF/maven/.../pom.xml`) into `upstream/`, then re-apply the diff
   above onto `src/`.
4. Replace the jar in `compile-lib/` (`jetty-ee11-websocket-jakarta-server`)
   with the version matching the upstream jar's `X-Jetty-Version`.
5. Export, then check `Started Jetty <version>` and
   `Using session data store factory` in the log.
