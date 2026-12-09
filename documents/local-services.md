# Local services

A *local service* is a helper process that listens on the server's own
loopback interface — a document editor, for example — and that browsers reach
only through the CMS:

```
/bin/proxy.cgi/<name>/...
```

The CMS relays plain HTTP requests and WebSocket connections to the service.
It decides who may use the service; the service never faces the network and
never sees a request the CMS has not accepted.

## Configuration

A service is described in two files of the system workspace, in folders of
the same name — the app's:

| File | Whose | What |
| --- | --- | --- |
| `/etc/graphql/<app>/local-services.yml` | the app's: a package installs it as it is | **what runs**: the services by name, where they listen, how the CMS runs them |
| `/etc/<app>/local-services.yml` | the administrator's: a package installs only `local-services.yml.example` beside it | **whether it runs**, and what differs on each node |

The app's folder below `/etc/graphql` is the one its GraphQL schema and
`tools.yml` live in; the settings are in the folder of the same name below
`/etc` — `/etc/graphql/videocall-turn/` and `/etc/videocall-turn/`, say. A folder
deeper down keeps its path: `/etc/graphql/webtop/reversi/` has its settings
in `/etc/webtop/reversi/`.

### What runs — `/etc/graphql/<app>/local-services.yml`

The services by name — lower-case letters, digits, `-` and `_`. A service is
*mounted* at `/bin/proxy.cgi/<name>`. A name declared by two files is taken
from the first one (by path), and the other is logged.

```yaml
# /etc/graphql/editor/local-services.yml — served at /bin/proxy.cgi/editor/...
editor:
  url: http://127.0.0.1:9000     # loopback only: 127.0.0.0/8, ::1 or localhost
  deny:                          # optional: paths below the mount point never relayed
    - /admin
    - /metrics
  sessionParameter: doc          # optional: the query parameter that names a session
```

| Key | Meaning |
| --- | --- |
| `url` | `http://<loopback address>:<port>`, with no path. Any other host is refused and logged: the relay reaches a process on this node, never another host |
| `deny` | paths below the mount point that are answered 403 instead of being relayed; a path matches an entry exactly or lies below it |
| `callbackUrl` | optional: how the service reaches the CMS (`http(s)://host[:port]`), for a service that calls back; default: the CMS's own loopback address |
| `sessionParameter` | optional: the name of the query parameter with which the service's requests say which of the things it keeps in memory they are about (a document editor: the open document). In a cluster, the node that holds such a session answers its requests ([Sessions in a cluster](#sessions-in-a-cluster)) |
| `process` | optional: the CMS runs the service itself (below). Without it, the service runs elsewhere and the CMS only relays to it |

### Whether it runs — `/etc/<app>/local-services.yml`

A declared service runs — and is relayed to — only on the nodes where the
administrator's file enables it. Without the file, nothing of the app's
runs: installing a package starts no service.

```yaml
# /etc/editor/local-services.yml — the administrator's
editor:
  enabled: true                  # on every node (default: false)
  env:                           # added to process.env, on every node
    EDITOR_LANGUAGE: ja
  nodes:                         # by node id
    node-2:
      url: http://127.0.0.1:9001 # this node's own address (two nodes on one host)
      env:                       # added again, on this node
        EDITOR_LANGUAGE: en
    node-3:
      enabled: false             # not on this node
```

| Key | Meaning |
| --- | --- |
| `enabled` | `true` runs the service on every node; anything else, or no file, does not |
| `env` | variables added to the declaration's `process.env`, on every node; a name the declaration also gives takes this value |
| `nodes.<node id>.enabled` | the node's own: `false` keeps the service off there, `true` runs it there whatever `enabled` above says |
| `nodes.<node id>.url` | where the service listens on that node, in place of the declared `url` (loopback only, as there) |
| `nodes.<node id>.env` | variables added once more, on that node |

A node finds its section by its identifier: the `org.mintjams.jcr.cluster.nodeId`
in its `config.properties` (`CMS_CLUSTER_NODE_ID`; without either, the host
name), which the node also records in `<node-local directory>/node.id`.
Nothing else of the declaration changes per node.

**Saved, it takes effect.** The files are re-read when they change; no
restart is needed. Enabled, the service starts; `enabled: false` stops it,
and what the node kept for it — the copy of its files, its work directory —
stays, for when it is enabled again. A changed `url` or `env` restarts it
on the nodes it concerns. A settings file that cannot be read keeps the
settings last read from it, and is logged.

**Installed and removed with its package.** A package declares its service
by shipping `deploy/etc/graphql/<app>/local-services.yml` — and the
service's files, in the folder `process.files` names — like every other file
it places ([packages.md](packages.md)); its settings it ships as
`deploy/etc/<app>/local-services.yml.example`, which the administrator
copies to `local-services.yml` and fills in. Installing the package into the
`system` workspace declares the service; uninstalling it removes the
declaration and the files, and every node then stops the service and
removes what it kept for it ([Services the CMS runs](#services-the-cms-runs--process)).
The administrator's settings stay; with no declaration left, they name
nothing. Such a package states `requires.workspace: system` in its
manifest, so the installer refuses it in every other workspace, where the
declaration would never be read.

**Written by an operator.** A service that is run by other means — started
by the host, or in a container that shares the node's loopback interface —
is declared by an app folder of one's own: `/etc/graphql/<app>/local-services.yml`
without `process`, and `/etc/<app>/local-services.yml` that enables it. No
package's record names these files, so no package removes them.

**A script that talks to the service.** A deployed script that calls the
service itself, on the loopback interface — an app asking its helper for
something no browser may have — finds where it listens on this node with
`context.getAttribute('LocalServiceAPI').getUrl('<name>')`: `http://host:port`,
the node's own `url` where the settings give one; null when the service is
not enabled on the node.

**Services that keep state.** A request reaches the instance on the node
that received it, unless the service declares `sessionParameter`: the
requests of a session then reach the node that holds it, whichever node the
load balancer picked ([Sessions in a cluster](#sessions-in-a-cluster)). A
service that keeps something in memory between a browser's requests and
declares nothing answers only on the node that holds it, and needs a load
balancer that routes each browser to one node for `/bin/proxy.cgi/` (sticky
sessions). While a package upgrade reaches the nodes one after another, the
nodes may run different versions for a moment; sticky routing keeps a page
on one version.

## Services the CMS runs — `process`

```yaml
process:
  files: /usr/lib/editor         # a folder of the system workspace, copied to each node
  prepare: [bash, launch.sh, prepare]   # run once in the copy, after copying
  command: [bash, launch.sh, run]       # the service's process, run in the copy
  health: /hosting/discovery     # below the mount point; 200 means running
  stopTimeout: 60                # seconds between SIGTERM and SIGKILL (default 30)
  env:                           # optional extra variables
    EXAMPLE: value
  memory: 512                    # optional: MB the service takes with nothing to do
  workers:                       # optional: the processes it starts for its work
    name: worker_                # a process whose name starts so is one worker
    memory: 100                  # MB a worker takes
```

Each node supervises its own copy, as a child process of the CMS:

- **Files.** The folder `files` names is copied to the node's local directory
  (`CMS_NODE_LOCAL_PATH`, `/data/local` in the container image) as
  `local-services/<name>/v-<digest>/`, every file made executable, and
  `prepare` is run once in the copy — to unpack an archive, say. When the
  folder changes (a package upgrade), it is copied anew, the service is
  restarted on the new copy and the old copy is removed. Without `files`,
  the command runs in `local-services/<name>/home/`. Every node gets the
  same folder, whatever its architecture, and the nodes of a cluster need
  not share one: a service that is a compiled program carries a build for
  each architecture it supports and picks the node's own in `prepare` (a
  `launch.sh` that goes by `uname -m` and removes the other, say).
- **Process.** `command` runs in the copy with a **clean environment**: the
  CMS's own environment (database passwords, initial passwords) is not
  passed on. The service is given `CMS_SERVICE_NAME`, `CMS_SERVICE_HOST`,
  `CMS_SERVICE_PORT`, `CMS_SERVICE_MOUNT`, `CMS_SERVICE_HOME` (the copy),
  `CMS_SERVICE_WORK` (`local-services/<name>/work/`, kept across versions),
  `CMS_PUBLIC_BASE_URL`, `CMS_CALLBACK_URL` (`callbackUrl`, or the CMS's own
  loopback address), `PATH`, `HOME`, `TMPDIR`, `LANG`, `TZ` (when the CMS
  has one), and `env`. In
  `command`, `prepare` and `env`, `${home}`, `${work}`, `${port}` and
  `${mount}` are replaced. Output goes to `work/process.log` (rotated at 10
  MB); the output of `prepare` to `local-services/<name>/prepare.log`.
- **Health.** With `health`, the service counts as running once that path
  answers 200; it is restarted when it stops answering three times in a row,
  or when it does not answer within three minutes of starting. Without it,
  the service counts as running while its process lives.
- **Restart.** A process that ends is started again after 5 seconds, a delay
  that doubles with each failure in a row up to 5 minutes.
- **Stop.** When the CMS shuts down, the declaration goes away, or the
  settings no longer enable the service on the node, the process gets
  SIGTERM and `stopTimeout` seconds to end; then it and every process it
  started are killed. A service that is not enabled is `DISABLED`; the node
  keeps its copy and work directory. A process left over from a CMS that was
  killed is recognised by the pid and start time recorded in
  `work/process.pid`, and stopped before a new one starts.
- **Removal.** When no declaration names a `process` for the service any
  more — its package was uninstalled — the node removes its
  `local-services/<name>/` directory: the copies and the work directory, the
  logs with it. A node that was down at the time does so when it starts.
  Nothing is removed while a file is not valid YAML, or for a declaration
  that is refused for a mistake in a key: a service that stops over it
  starts again on the same copy once the file is put right.

Each change of state is posted as the EventAdmin event
`org/mintjams/rt/cms/localservice/STATE_CHANGED` (properties `service`,
`state` — `STARTING`, `RUNNING`, `STOPPING`, `STOPPED`, `FAILED`,
`DISABLED` — `pid`,
`restarts`, `message`) on the node where it happened.

### Memory

The services share the node — a container, usually — with the CMS's own
JVM, whose share is fixed when it starts. Each node works out what is left
for its local services, once, and nothing has to be set:

```
the node's memory        the container's limit, else the machine's
- the JVM's share        its maximum heap, plus a quarter of it (at least
                         384 MB) for what a JVM takes beside the heap
```

The figure is shared equally among the services the node runs, and is
written to the log when a service starts. The nodes of a cluster may differ
in size; each works out its own.

**Workers.** A service that does its work in processes of its own — a
document editor that starts one for each open document, say — declares them:
`workers.name` is how the name of such a process starts, `workers.memory`
what one takes, and `memory` what the service takes with none. The node
then knows how many fit:

```
workers at a time = (the service's share - memory) / workers.memory
```

and the service's status shows that number beside the workers that run
(**Status**, below). The CMS does not hold the service to it: a service
that takes on work decides for itself whether there is room.

**Stating the figure.** `CMS_LOCAL_SERVICES_MEMORY` in the node's
environment replaces the figure worked out: a number of bytes, or with a
suffix (`1536m`, `2g`). It is the node's own value, like the node's other
`CMS_` variables, and applies when the CMS starts. The JVM's share is set by
its own options (`CMS_JAVA_OPTS` in the container image, see
`docker/README.md`); the two are sized together with the container.

Where the node's memory cannot be read, nothing is worked out and the
services are not limited.

**Status.** Administrators (and service accounts) read what a node knows
of its services with the GraphQL query `localServices`:

```graphql
query {
  localServices {
    name address enabled declaredIn settings managed
    state since message pid startedAt restarts version
    processes { pid parentPid name command arguments startedAt memory }
    memoryLimit workers workerLimit
  }
}
```

It answers for the node that serves the request, every declared service,
enabled there or not (`enabled`; `state` is `DISABLED` for a service the CMS
runs that is not enabled there); `address` is where the service listens on
that node, and `declaredIn` and `settings` name its two files; a Dashboard card declared
`collect: node` gathers every node's answer
([webtop-dashboard.md](webtop-dashboard.md)), and naming the
`STATE_CHANGED` topic in its `refresh.topics` redraws it as soon as a state
changes. `processes` lists the service's process and every process it
started: `name` is the name a process gave itself on Linux (`worker_<n>` in
the example above), `command` and
`arguments` how it was started, and `memory` its
proportional share in bytes (Pss: a page shared by several processes is
divided among them, so the values add up to what the service takes; null
where it cannot be read). `restarts` counts since the CMS started.
`memoryLimit` is the service's share of the node's memory in bytes,
`workers` how many of its workers run and `workerLimit` how many may run at
a time ([Memory](#memory)); each is null where it does not apply — a service
that declares no workers, a node whose memory cannot be read.

**Who may declare one.** The declarations live in the system workspace's
`/etc`, which only administrators — and the packages they install — can
write. A declared command runs as the CMS's own user, as a deployed script
does.

**Two nodes on one host.** The nodes of a cluster read the same
declaration, so two CMS nodes on one host would both start the service on
the same port. Give one of them an address of its own in the settings
(`nodes.<node id>.url`), and the service's own ports, where it has any, by
its `env` there.

**In the container image**, the JVM runs under tini (process 1), which reaps
the processes a service leaves behind. The JVM's heap may grow to half of
the container's memory, which leaves the services their share
([Memory](#memory); `docker/README.md` has the figures by container size).

### The service serves below the mount point

The request path is relayed **unchanged**:
`/bin/proxy.cgi/editor/hosting/discovery` reaches the service as
`/bin/proxy.cgi/editor/hosting/discovery`. A service is configured to serve
below that prefix itself, so the pages it generates name their own URLs
without knowing they are proxied. In the service's own configuration:

- the path it serves below: the mount point (`/bin/proxy.cgi/editor`);
- the host name it puts in its pages: the host (and port) of
  `CMS_PUBLIC_BASE_URL`;
- where it listens: the loopback interface only.

## Who is relayed

- **Signed-in users only.** The browser login (session or authentication
  cookie) is what a page or a frame served by the CMS carries anyway. A guest
  is answered 401.
- **Own origin for anything that changes state.** A browser sends the login
  with a WebSocket handshake and with a form post from any website, so a
  WebSocket handshake and every request other than `GET`, `HEAD` and
  `OPTIONS` whose `Origin` names another site is answered 403.
- **The CMS login is not passed on.** `Cookie` and `Authorization` headers are
  dropped; the service authorizes its own work. `X-Forwarded-For`, `X-Forwarded-Proto` and
  `X-Forwarded-Host` are added.
- **Paths are checked decoded.** The `deny` list is matched against the
  percent-decoded path with repeated slashes folded, so an encoded or doubled
  spelling cannot slip past it; `.` and `..` segments are refused.

## Sessions in a cluster

Every node runs its own instance of a service. A service that keeps
something in memory for a browser keeps it in one instance: a document
editor holds an open document in the instance the browser's WebSocket
reached, and the browser's other requests for that document — a PDF export,
a print, a download, an inserted image — can only be answered there. A load
balancer that does not keep a browser on one node sends some of them
elsewhere.

The service's declaration says what ties such requests together:

```yaml
sessionParameter: doc
```

Requests that carry the same value of that query parameter, from the same
user, are one *session*.

- **The node that accepts a session's WebSocket holds the session.** It
  writes itself into the cluster's replicated table
  ([clustering.md](clustering.md)) for as long as the WebSocket is open, and
  again every 30 seconds; the entry of a node that died expires after 90
  seconds.
- **A request of a session another node holds is passed to that node** over
  the cluster's data connections ([clustering.md](clustering.md#data-connections))
  and answered with what its instance says. The browser notices nothing; no
  node needs to reach another's HTTP port.
- **Everything else is answered where it arrives**, as on a standalone
  server: a request that names no session, a session no node holds, a
  session this node holds itself, and every WebSocket — a WebSocket is what
  makes a node the holder, and is never passed on.

So nothing has to be routed stickily for such a service; behind a load
balancer that does keep a browser on one node, nothing is passed on.

What to know:

- **Who is checked where.** The node that receives the request checks the
  user and the origin, as for any request. The holder checks that the service
  is declared and the path not denied, and answers only for a session it
  holds — a session is one user's, so another user's request with the same
  value is not passed on.
- **Size and pace.** A request's body and the answer travel as bytes in
  pieces of up to 256 KB, one message each, on the data connections the
  nodes also pass uploads on — not on the connections that carry the
  cluster's own traffic, which a large body would hold up. That suits what a
  session asks for now and then — an export, a download, an upload of a few
  megabytes (1.2 MB in about 90 ms and 10 MB in about 160 ms between two
  nodes on one host, against 45 ms and 95 ms on the holder itself) — and is
  not meant for streams.
- **A slow answer.** While the service has not answered yet, the node that
  received the request asks the holder again every 5 seconds, for at most 5
  minutes (then 504).
- **A holder serves 8 passed-on requests at a time**; one beyond that is
  answered 503, as is one that finds every data connection to the holder in
  use for longer than a few seconds.
- **A holder that cannot be reached** is answered 503 until its entry
  expires; what it held is gone with it, and the page has to be opened again.
- **One user, one session, two nodes.** A user who has the same session open
  through two nodes — the same document in two tabs whose WebSockets reached
  different nodes — has one entry in the table. Each of the two nodes answers
  what it receives itself, so such a request may meet the wrong one.

## Answers of the proxy itself

| Status | When |
| --- | --- |
| 400 | a path with `.` or `..` segments, or one that cannot be decoded |
| 401 | not signed in |
| 403 | a denied path, or a cross-origin WebSocket handshake or state-changing request |
| 404 | no service of that name is enabled on this node |
| 501 | a WebSocket handshake on a server without the Jetty WebSocket bundles |
| 502 | the service is not running (connection refused) or could not be reached; in a cluster, the node that holds the session stopped answering in the middle of a request |
| 503 | in a cluster: the node that holds the session cannot be reached, or is serving as many passed-on requests as it takes, or every data connection to it is in use |
| 504 | the service did not answer |

Everything else is the service's own answer.

## WebSocket

WebSocket connections are relayed frame by frame, fragments included, with
back-pressure in both directions. The browser side uses Jetty's WebSocket
core; the service side uses the JDK's WebSocket client. The service is
connected first, so a service that is not running is answered 502 before the
browser's connection is upgraded. No extension (such as permessage-deflate)
and no subprotocol is negotiated. A connection is closed after an hour
without traffic.

This needs two bundles in `felix-dist/bundle` (both Eclipse Jetty 11.0.26,
matching the Jetty that Felix HTTP embeds):

- `websocket-core-common-11.0.26.jar`
- `websocket-core-server-11.0.26.jar`

`org.mintjams.rt.cms` imports their packages optionally: without them the
server starts as before, plain HTTP is relayed, and a WebSocket handshake is
answered 501. Neither bundle requires the OSGi service loader extender
(Aries SPI Fly); Jetty's higher-level WebSocket API bundles do, which is why
they are not used.

## Related code

- `org.mintjams.rt.cms.internal.localservice.LocalServices` — the configuration: declarations, settings, the node's own
- `org.mintjams.rt.cms.internal.script.LocalServiceAPI` — a service's address on this node, for scripts
- `org.mintjams.rt.cms.internal.localservice.LocalServiceProxyServlet` — HTTP relay, access rules
- `org.mintjams.rt.cms.internal.localservice.WebSocketRelay` — WebSocket relay
- `org.mintjams.rt.cms.internal.localservice.LocalServiceSessions` — which node holds a session
- `org.mintjams.rt.cms.internal.localservice.LocalServiceForwarder` — passing a request to the holder
- `org.mintjams.rt.cms.internal.localservice.LocalServiceSupervisor` — the processes the CMS runs
- `Query.localServices` in `platform-schema.graphqls` / `PlatformWiringContributor` — the status
