# Configuration: ZIP distribution

How to configure the ZIP distribution (`mintjams-cms-<version>.zip`). For
the Docker image, see [configuration-docker.md](configuration-docker.md).

## cms.env

The settings go into `cms.env` in the installation directory (copy
`cms.env.example`). Every command in `bin/` reads it.

- It is read by bash: one `NAME=value` per line. Quote a value that contains
  spaces: `CMS_JAVA_OPTS="-Xmx4g -Duser.timezone=Asia/Tokyo"`.
- A variable that is already set in the environment wins over `cms.env`.
- A systemd service reads `cms.env` with systemd's own rules, not bash's
  (see the ZIP's `README.md`, *systemd*).
- An unquoted `~` at the start of a value becomes the home directory of the
  user running the command. Run the CMS and the `bin/` commands as the same
  user, or write absolute paths.
- Do not write these settings into `felix/conf/config.properties`. A value
  there wins over `cms.env`, and the file is replaced by the next version.

## Required

| Variable | Value |
|---|---|
| `CMS_PUBLIC_BASE_URL` | The URL users open the CMS at, e.g. `https://cms.example.org`. The sign-in (SAML) addresses are built from it. The CMS does not start without it. |

## Where the data lives

| Variable | Default | What it holds | Back up |
|---|---|---|---|
| `CMS_DATA_DIR` | `<installation>/data` | The parent of the three below, unless they are set themselves. | |
| `CMS_REPOSITORY_PATH` | `${CMS_DATA_DIR}/repository` | The content, the configuration files (`etc/`) and the keystores. | Yes |
| `MINTJAMS_CMS_SECRET_KEY_PATH` | `${CMS_DATA_DIR}/secrets/secret.key` | The key of every `ENC[...]` value and of `etc/secrets.yml`. Created on the first start when the file does not exist. **Losing it makes those values unreadable.** | Yes, on its own schedule |
| `CMS_NODE_LOCAL_PATH` | `${CMS_DATA_DIR}/local` | This node's search indexes and temporary files. Rebuilt from the repository when empty. Never shared between nodes. | No |

Keep the data outside the installation directory, so that a new version can
be unpacked beside the old one and use the same data: set `CMS_DATA_DIR`, or
set all three paths.

```bash
CMS_DATA_DIR=/var/lib/mintjams-cms
```

Set the key's path before the first start, and keep it there. A start that
finds no file at that path creates a new key, and values encrypted with the
old one can no longer be read.

## First start

These are read only when the repository is created, on the first start.

| Variable | Value |
|---|---|
| `CMS_INITIAL_ADMIN_PASSWORD` | The password of the built-in `admin` user. Unset: a random password is written to `${CMS_REPOSITORY_PATH}/INITIAL_PASSWORD.txt` (mode `0600`). |
| `CMS_SP_KEYSTORE_PASSWORD` | The password of the sign-in service's keystore (`etc/sp-keystore.p12`). Unset: a random one is written to `${CMS_REPOSITORY_PATH}/SP_KEYSTORE_PASSWORD.txt`. Kept encrypted in `etc/saml2.yml` either way. |
| `CMS_IDP_KEYSTORE_PASSWORD` | The password of the identity provider's keystore (`etc/idp-keystore.p12`). Unset: a random one is written to `${CMS_REPOSITORY_PATH}/IDP_KEYSTORE_PASSWORD.txt`. Kept encrypted in `etc/idp.yml` either way. |

The three `*.txt` files hold passwords in plain text. Read them, then delete
them.

## Reverse proxy

| Variable | Value |
|---|---|
| `CMS_TRUSTED_PROXIES` | The proxies whose forwarding headers (`X-Forwarded-*`, `Forwarded`) count: addresses and CIDR ranges separated by commas, e.g. `127.0.0.1`. Unset: the loopback and private networks (`127.0.0.0/8, ::1, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, fc00::/7`). Set but empty: no one. |

See *Behind a reverse proxy* in the [README](../README.md#behind-a-reverse-proxy).

## Java and memory

| Variable | Value |
|---|---|
| `JAVA_HOME` | The Java runtime (Java 25 or later). Unset: `java` on the `PATH`. |
| `CMS_JAVA_OPTS` | Extra JVM flags, e.g. `"-Xmx4g"`. They come last, so they win over the defaults. |
| `CMS_LOCAL_SERVICES_MEMORY` | What the local services of this node may use together: bytes, or with a suffix (`1536m`, `2g`). Unset: worked out from the memory the JVM leaves (below). |

Do not set `JAVA_TOOL_OPTIONS`: `bin/cms-start.sh` builds it from the paths
above and `CMS_JAVA_OPTS`, and setting it replaces all of that. Never put a
secret into `CMS_JAVA_OPTS`; the JVM prints its flags at every start.

**Memory.** The heap may grow to half of the machine's memory. The other
half is for what the JVM uses beside the heap, the file cache, local
services, and anything else the machine runs. To divide it otherwise, give
the heap in `CMS_JAVA_OPTS`: `-XX:MaxRAMPercentage=30.0`, or a fixed size
such as `-Xmx3g`.

A package's local service (see [local-services.md](local-services.md)) runs
beside the JVM. It may use the machine's memory less the maximum heap and a
quarter of it again (at least 384 MB). The Dashboard of the `system`
workspace shows the figures of each node on the *Document editor* card.

### Repository settings

These are JVM system properties, given in `CMS_JAVA_OPTS`:

| Property | Value |
|---|---|
| `org.mintjams.jcr.workspace.maxSessions` | The repository sessions a workspace keeps open at once (each holds one database connection). Default `128`; a smaller value counts as `32`. |
| `org.mintjams.jcr.workspace.cacheSizeMB` | The database page cache of a workspace, in MB. Default: 15% of the maximum heap, between 16 and 256. |

```bash
CMS_JAVA_OPTS="-Dorg.mintjams.jcr.workspace.maxSessions=32 -Dorg.mintjams.jcr.workspace.cacheSizeMB=64"
```

## Cluster

| Variable | Value |
|---|---|
| `CMS_CLUSTER_ENABLED` | `true` or `false` (default). `true` places the clustered configuration files on the first start and turns clustering on. |
| `CMS_CLUSTER_NODE_ID` | This node's identifier. Unique per node. |
| `CMS_CLUSTER_PORT` | The port the node accepts the other nodes on. Default `9080`. Keep it off the public network. |
| `CMS_CLUSTER_BIND_ADDRESS` | The interface that port listens on (the management network's). |
| `CMS_CLUSTER_ADVERTISE_ADDRESS` | Where the other nodes reach this one, `host` or `host:port`. Needed when the machine has more than one site-local address. |
| `CMS_CLUSTER_SECRET_KEY_PATH` | The key that signs the traffic between the nodes. Default `${CMS_REPOSITORY_PATH}/etc/cluster-secret.key`, created on the first start. |
| `CMS_DB_HOST` | The shared PostgreSQL server. Required with `CMS_CLUSTER_ENABLED=true`. |
| `CMS_DB_PORT` | Its port. Default `5432`. |
| `CMS_DB_USER` | The database user. Required with `CMS_CLUSTER_ENABLED=true`. |
| `CMS_DB_PASSWORD`, `CMS_DB_PASSWORD_FILE` | The password, or a file holding it. Not needed when the password is written into the configuration file as `ENC[...]`. |

Every node mounts the same repository directory and uses the same key file;
`CMS_NODE_LOCAL_PATH` is each node's own. See [clustering.md](clustering.md).

## Recovery

| Variable | Value |
|---|---|
| `CMS_IDP_ALLOW_PASSWORD` | `true` turns password sign-in back on for this run, when it was turned off and no one can sign in otherwise. Remove it once the problem is fixed. See [sign-in-methods.md](sign-in-methods.md). |

## Values in configuration files

A configuration file under `etc/` can take a value from the environment
instead of carrying it:

| Written as | Value |
|---|---|
| `${env.NAME}` | The variable `NAME`. |
| `${env.NAME:-default}` | The variable `NAME`, or `default` when it is unset or empty. |
| `${env.NAME}` with `NAME_FILE` set | The contents of the file `NAME_FILE` names (one trailing line break removed). It wins over `NAME`. |
| `${secrets.KEY}` | The value `KEY` of `etc/secrets.yml`, which the server keeps encrypted. See [secrets.md](secrets.md). |
| `ENC[v1:...]` | A value encrypted with this installation's key (`bin/cms-encrypt`). |

## Port and logs

The CMS listens on port `8080` (HTTP). Terminate TLS at a reverse proxy and
forward to this port. Logs are written under `felix/log/`. `bin/cms-start.sh`
runs the CMS in the background, prints its Java process ID and sends the
console output to `felix/log/console.log`; with `--foreground` as the first
argument it stays in the foreground and writes to the terminal. A systemd
service runs Java directly instead; see the ZIP's `README.md`, *systemd*.
