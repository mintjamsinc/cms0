# Configuration: ZIP distribution

How to configure the ZIP distribution (`mintjams-cms-<version>.zip`). For
the Docker image, see [configuration-docker.md](configuration-docker.md).

## config.properties

Every setting of the CMS is a line of `felix/conf/config.properties`, the
configuration file of the Felix runtime. It is the same file whether the CMS
runs standalone or as a cluster node, and whether it is started with
`bin/cms-start.sh` or by systemd. No environment variable is read.

- One `name=value` per line (Java properties). `#` starts a comment.
- A relative path is relative to `felix/`, the working directory of the
  server and of the `bin/` commands.
- `${name}` in a value is replaced by another property of the file (or a
  system property); an unknown one becomes empty. The server and the `bin/`
  commands expand it the same way. Environment variables are not available
  here. Do not write
  `${secrets.KEY}` here: write it into the configuration file under `etc/`
  that needs the value (see *Values in configuration files*).
- `-Dname=value` on the `java` command line sets a property too, and wins
  over the file.
- JVM options (heap size and the like) are not properties: they are
  arguments of the `java` command (see *Java and memory*).

The ZIP's `config.properties` ends with a section of the CMS's settings,
with the ones that are commented out showing what can be set.

### Settings to keep as they are

The file starts with the settings of the runtime. Keep these as the ZIP
ships them unless there is a reason to change them:

| Property | Value | Why |
|---|---|---|
| `org.apache.felix.proxy.load.balancer.connection.enable` | `true` | The CMS reads the forwarding headers of a trusted reverse proxy. Without it every request counts as plain HTTP on the CMS's own port, and redirects lead to the wrong address. |
| `org.apache.felix.jetty.relativeredirectallowed` | `false` | Redirects carry the public URL. A relative one reaches visitors behind a reverse proxy as the internal `/bin/cms.cgi/...` path. |
| `org.eclipse.jetty.UriComplianceMode` | `LEGACY` | A path containing `%2F` (and other ambiguous forms) is accepted instead of refused with "400 Ambiguous URI path separator". |

## Upgrading

A new version unpacks into a folder of its own (`mintjams-cms-<version>`),
so nothing of the old one is overwritten. Carry `felix/conf/config.properties`
over: copy it from the old folder, copy the lines you changed into the new
file, or keep your own file elsewhere and make `felix/conf/config.properties`
a symbolic link to it. Compare it with the new version's file, which may add
settings. Keep the data outside the installation folder (*Where the data
lives*) so that both versions use the same data.

## Required

| Property | Value |
|---|---|
| `mintjams.cms.seed.path` | The seed: the Webtop, the bundled packages and the configuration files placed on the first start. The ZIP ships `../seed`, its own `seed/`. Without it the CMS starts without the Webtop. |
| `org.mintjams.cms.publicBaseUrl` | The URL users open the CMS at, e.g. `https://cms.example.org`. The sign-in (SAML) addresses are built from it. The ZIP ships `http://localhost:8080`. |

## Where the data lives

| Property | ZIP's value | What it holds | Back up |
|---|---|---|---|
| `org.mintjams.jcr.repository.rootdir` | `../data/repository` | The content, the configuration files (`etc/`) and the keystores. | Yes |
| `mintjams.cms.secret-key.path` | `../data/secrets/secret.key` | The key of every `ENC[...]` value and of `etc/secrets.yml`. Created on the first start when the file does not exist. Without the line: `<rootdir>/etc/secret.key`. **Losing it makes those values unreadable.** | Yes, on its own schedule |
| `org.mintjams.jcr.repository.localdir` | `../data/local` | This node's search indexes and temporary files. Rebuilt from the repository when empty. Never shared between nodes. | No |

The ZIP's values put the data under the installation folder. Change them to
absolute paths outside it, so that a new version can use the same data:

```properties
org.mintjams.jcr.repository.rootdir=/var/lib/mintjams-cms/repository
org.mintjams.jcr.repository.localdir=/var/lib/mintjams-cms/local
mintjams.cms.secret-key.path=/var/lib/mintjams-cms/secrets/secret.key
```

Set the key's path before the first start, and keep it there. A start that
finds no file at that path creates a new key, and values encrypted with the
old one can no longer be read.

## First start

On the first start the CMS places the configuration files of the seed
(`<seed>/config`) into the repository: the standalone or the clustered ones,
as `org.mintjams.jcr.cluster.enabled` says, and the common ones. A file that
already exists is never replaced. Since you choose where the repository is,
you can place files there before the first start — `etc/secrets.yml` with the
secrets the configuration refers to, or a `jcr.yml` of your own under
`etc/workspace-template/etc/jcr/` — and they are used from the first start
on. The server encrypts `etc/secrets.yml` as soon as it runs.

The repository is created with random passwords for the built-in `admin`
user and for the two keystores, written to `<rootdir>/INITIAL_PASSWORD.txt`,
`SP_KEYSTORE_PASSWORD.txt` and `IDP_KEYSTORE_PASSWORD.txt` (mode `0600`). The
keystore passwords are kept encrypted in `etc/saml2.yml` and `etc/idp.yml`.
The three files hold passwords in plain text. Read them, then delete them.

## Reverse proxy

| Property | Value |
|---|---|
| `org.mintjams.http.proxy.trusted` | The proxies whose forwarding headers (`X-Forwarded-*`, `Forwarded`) count: addresses and CIDR ranges separated by commas, e.g. `127.0.0.1`. Unset: the loopback and private networks (`127.0.0.0/8, ::1, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, fc00::/7`). Set but empty: no one. |

See *Behind a reverse proxy* in the [README](../README.md#behind-a-reverse-proxy).

## Java and memory

`bin/cms-start.sh` runs `java` from `JAVA_HOME` when it is set, otherwise
the one on the `PATH` (Java 25 or later). Its arguments are JVM options,
added after its defaults (`-XX:+UseG1GC -XX:MaxRAMPercentage=50.0
--enable-native-access=ALL-UNNAMED`), so they win:

```sh
bin/cms-start.sh -Xmx4g -Duser.timezone=Asia/Tokyo
```

A systemd service states the same options on its `java` command line (see
the ZIP's `README.md`, *systemd*).

**Memory.** The heap may grow to half of the machine's memory. The other
half is for what the JVM uses beside the heap, the file cache, local
services, and anything else the machine runs. To divide it otherwise, give
the heap as a JVM option: `-XX:MaxRAMPercentage=30.0`, or a fixed size such
as `-Xmx3g`.

A package's local service (see [local-services.md](local-services.md)) runs
beside the JVM. It may use the machine's memory less the maximum heap and a
quarter of it again (at least 384 MB), unless this says otherwise:

| Property | Value |
|---|---|
| `org.mintjams.cms.localServices.memory` | What the local services of this node may use together: bytes, or with a suffix (`1536m`, `2g`). |

The Dashboard of the `system` workspace shows the figures of each node on
the *Document editor* card.

### Repository settings

| Property | Value |
|---|---|
| `org.mintjams.jcr.workspace.maxSessions` | The repository sessions a workspace keeps open at once (each holds one database connection). Default `32`, which is also the least: a lower value counts as `32`. Raise it when requests wait for a session (many large downloads at once). On PostgreSQL it decides how high `max_connections` has to be: see [postgresql.md](postgresql.md). |
| `org.mintjams.jcr.workspace.cacheSizeMB` | The database page cache of a workspace, in MB. Default: 15% of the maximum heap, between 16 and 256. |

## Cluster

| Property | Value |
|---|---|
| `org.mintjams.jcr.cluster.enabled` | `true` or `false` (default). `true` places the clustered configuration files on the first start and turns clustering on. |
| `org.apache.felix.http.session.store.require` | `true` with clustering: the HTTP sessions are kept in the cluster's shared table, and the HTTP service waits for it. The CMS does not start with clustering on and this not `true`. |
| `org.mintjams.jcr.cluster.nodeId` | This node's identifier. Unique per node. Unset: the host name. |
| `org.mintjams.jcr.cluster.port` | The port the node accepts the other nodes on. Default `9080`. Give each node on the same host its own. Keep it off the public network. |
| `org.mintjams.jcr.cluster.bindAddress` | The interface that port listens on (the management network's). |
| `org.mintjams.jcr.cluster.advertiseAddress` | Where the other nodes reach this one, `host` or `host:port`. Needed when the machine has more than one site-local address. A loopback address (`127.0.0.1`) works only for nodes on the same host; the log warns about it. |
| `org.mintjams.jcr.cluster.secretKeyPath` | The key that signs the traffic between the nodes. Default `<rootdir>/etc/cluster-secret.key`, created on the first start. |
| `org.mintjams.db.host` | The shared PostgreSQL server, named by the clustered `jcr.yml` and `bpm.yml`. |
| `org.mintjams.db.port` | Its port. Default `5432`. |
| `org.mintjams.db.user` | The database user. |
| `org.mintjams.db.password` | Its password, in the clear or as `ENC[v1:...]` (`bin/cms-encrypt`). Write a backslash in it as `\\`. |

A password in the clear stays so in `config.properties`: let only the user
the CMS runs as read the file.

To keep the password (or any of the others) in `<rootdir>/etc/secrets.yml`
instead, which the server encrypts, write it there under a key of your choice
and name that key in `jcr.yml` and `bpm.yml`, in place of
`${org.mintjams.db.password}`:

```yaml
password: ${secrets.YOUR_KEY}
```

The files are in `<rootdir>/workspaces/<workspace>/etc/` (`jcr/jcr.yml`,
`bpm/bpm.yml`) of every workspace and, for workspaces created later, in
`<rootdir>/etc/workspace-template/etc/`. To have it so from the first start,
copy those of `seed/config/cluster/` to the same places under `<rootdir>`,
edit them and write `etc/secrets.yml` before it.

The CMS does not start a workspace whose `jcr.yml` names no
`datasource.jdbcURL` while clustering is on: every node would use its own
embedded database.

Every node uses the same repository directory and the same key file;
`org.mintjams.jcr.repository.localdir` is each node's own. See
[clustering.md](clustering.md).

## Recovery

| Property | Value |
|---|---|
| `org.mintjams.idp.allowPassword` | `true` turns password sign-in back on for this run, when it was turned off and no one can sign in otherwise. Remove it once the problem is fixed. See [sign-in-methods.md](sign-in-methods.md). |

## Values in configuration files

A configuration file under `etc/` can take a value from elsewhere instead of
carrying it:

| Written as | Value |
|---|---|
| `${secrets.KEY}` | The value `KEY` of `etc/secrets.yml`, which the server keeps encrypted. See [secrets.md](secrets.md). |
| `${name}`, `${name:-default}` | The property `name` of `config.properties` (in `jcr.yml` and `bpm.yml`), or `default` when it is unset or empty. |
| `ENC[v1:...]` | A value encrypted with this installation's key (`bin/cms-encrypt`). |

## Port and logs

The CMS listens on port `8080` (HTTP; `org.osgi.service.http.port`).
Terminate TLS at a reverse proxy and forward to this port. Logs are written
under `felix/log/`. `bin/cms-start.sh` runs the CMS in the background, prints
its Java process ID and sends the console output to `felix/log/console.log`;
with `--foreground` as the first argument it stays in the foreground and
writes to the terminal.
