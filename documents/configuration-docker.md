# Configuration: Docker image

How to configure the Docker image `mintjams/cms`. Everything here is set
with environment variables on the container (`environment:` in a compose
file, `-e` with `docker run`). For the ZIP distribution, see
[configuration-zip.md](configuration-zip.md).

## Required

| Variable | Value |
|---|---|
| `CMS_PUBLIC_BASE_URL` | The URL users open the CMS at, e.g. `https://cms.example.org`. The sign-in (SAML) addresses are built from it. The container does not start without it. |

## First start

These are read only when the repository is created, on the first start.

| Variable | Value |
|---|---|
| `CMS_INITIAL_ADMIN_PASSWORD` | The password of the built-in `admin` user. Unset: a random password is written to `/data/repository/INITIAL_PASSWORD.txt` (mode `0600`). |
| `CMS_SP_KEYSTORE_PASSWORD` | The password of the sign-in service's keystore (`etc/sp-keystore.p12`). Unset: a random one is written to `/data/repository/SP_KEYSTORE_PASSWORD.txt`. Kept encrypted in `etc/saml2.yml` either way. |
| `CMS_IDP_KEYSTORE_PASSWORD` | The password of the identity provider's keystore (`etc/idp-keystore.p12`). Unset: a random one is written to `/data/repository/IDP_KEYSTORE_PASSWORD.txt`. Kept encrypted in `etc/idp.yml` either way. |

Each of the three may instead be given as a file: `CMS_INITIAL_ADMIN_PASSWORD_FILE`,
`CMS_SP_KEYSTORE_PASSWORD_FILE` and `CMS_IDP_KEYSTORE_PASSWORD_FILE` name a file
holding the value (a Docker secret, `/run/secrets/...`), which keeps it out of
`docker inspect`. The file wins over the variable.

The three `*.txt` files hold passwords in plain text. Read them, then delete
them.

## Reverse proxy

| Variable | Value |
|---|---|
| `CMS_TRUSTED_PROXIES` | The proxies whose forwarding headers (`X-Forwarded-*`, `Forwarded`) count: addresses and CIDR ranges separated by commas, e.g. `10.0.5.12` or `172.18.0.0/16`. Unset: the loopback and private networks (`127.0.0.0/8, ::1, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, fc00::/7`). Set but empty: no one. |

See *Behind a reverse proxy* in the [README](../README.md#behind-a-reverse-proxy).

## Java and memory

| Variable | Value |
|---|---|
| `CMS_JAVA_OPTS` | Extra JVM flags, e.g. `-Xmx4g`. They come last, so they win over the image's own. |
| `CMS_LOCAL_SERVICES_MEMORY` | What the local services of this node may use together: bytes, or with a suffix (`1536m`, `2g`). Unset: worked out from the memory the JVM leaves (below). |

Do not set `JAVA_TOOL_OPTIONS`: the container builds it from the paths below
and `CMS_JAVA_OPTS`, and setting it replaces all of that. Never put a secret
into `CMS_JAVA_OPTS`; the JVM prints its flags at every start.

**Memory.** The heap may grow to half of the container's memory (of the
machine's, when the container has no limit). The other half is for what the
JVM uses beside the heap, the file cache, and local services. To divide it
otherwise, give the heap in `CMS_JAVA_OPTS`: `-XX:MaxRAMPercentage=60.0`, or a
fixed size such as `-Xmx3g`.

A package's local service (see [local-services.md](local-services.md)) runs
in the container beside the JVM. It may use the container's memory less the
maximum heap and a quarter of it again (at least 384 MB):

| Container | Heap | Local services | Documents at a time |
|---|---|---|---|
| 2 GB | 1 GB | 0.6 GB | 1 |
| 4 GB | 2 GB | 1.5 GB | 10 |
| 8 GB | 4 GB | 3 GB | 25 |

The Dashboard of the `system` workspace shows the figures of each node on the
*Document editor* card.

### Repository settings

These are JVM system properties, given in `CMS_JAVA_OPTS`:

| Property | Value |
|---|---|
| `org.mintjams.jcr.workspace.maxSessions` | The repository sessions a workspace keeps open at once (each holds one database connection). Default `32`, which is also the least: a lower value counts as `32`. Raise it when requests wait for a session (many large downloads at once). On PostgreSQL it decides how high `max_connections` has to be: see [postgresql.md](postgresql.md). |
| `org.mintjams.jcr.workspace.cacheSizeMB` | The database page cache of a workspace, in MB. Default: 15% of the maximum heap, between 16 and 256. |

```yaml
environment:
  CMS_JAVA_OPTS: "-Dorg.mintjams.jcr.workspace.maxSessions=64 -Dorg.mintjams.jcr.workspace.cacheSizeMB=64"
```

## Cluster

| Variable | Value |
|---|---|
| `CMS_CLUSTER_ENABLED` | `true` or `false` (default). `true` places the clustered configuration files on the first start and turns clustering on. |
| `CMS_CLUSTER_NODE_ID` | This node's identifier. Unique per node. |
| `CMS_CLUSTER_PORT` | The port the node accepts the other nodes on. Default `9080`. Keep it off `ports:` and the public network. |
| `CMS_CLUSTER_BIND_ADDRESS` | The interface that port listens on (the management network's). |
| `CMS_CLUSTER_ADVERTISE_ADDRESS` | Where the other nodes reach this one, `host` or `host:port` (a Compose service name works: `node-1:9080`). Needed when the container has more than one site-local address. |
| `CMS_CLUSTER_SECRET_KEY_PATH` | The key that signs the traffic between the nodes. Default `/data/repository/etc/cluster-secret.key`, created on the first start. |
| `CMS_DB_HOST` | The shared PostgreSQL server (the property `org.mintjams.db.host`). Required with `CMS_CLUSTER_ENABLED=true`. |
| `CMS_DB_PORT` | Its port (`org.mintjams.db.port`). Default `5432`. |
| `CMS_DB_USER` | The database user (`org.mintjams.db.user`). Required with `CMS_CLUSTER_ENABLED=true`. |
| `CMS_DB_PASSWORD` | Its password (`org.mintjams.db.password`), in the clear or as `ENC[v1:...]`. Required with `CMS_CLUSTER_ENABLED=true`, unless `jcr.yml` and `bpm.yml` take it from elsewhere (below). |
| `CMS_DB_PASSWORD_FILE` | A file holding the password instead, e.g. a Docker secret. It wins over `CMS_DB_PASSWORD`. |

The clustered `jcr.yml` and `bpm.yml` the image places name the database by
these properties. To keep the password (or any of the others) in
`etc/secrets.yml`, which the server encrypts, write it there under a key of
your choice and name that key in the two files, in place of
`${org.mintjams.db.password}`:

```yaml
password: ${secrets.YOUR_KEY}
```

The files are in `workspaces/<workspace>/etc/` of every workspace and, for
workspaces created later, in `etc/workspace-template/etc/`. To have it so from
the first start, place your own copies and `etc/secrets.yml` before it (see
[Before the first start](#before-the-first-start)).

See [clustering.md](clustering.md).

## Recovery

| Variable | Value |
|---|---|
| `CMS_IDP_ALLOW_PASSWORD` | `true` turns password sign-in back on for this run, when it was turned off and no one can sign in otherwise. Remove it once the problem is fixed. See [sign-in-methods.md](sign-in-methods.md). |

## Values in configuration files

A configuration file under `etc/` can take a value from the environment
instead of carrying it:

| Written as | Value |
|---|---|
| `${NAME}` | The property `NAME`. The image passes some of its variables on as properties: `CMS_DB_HOST` is `${org.mintjams.db.host}`, and so on (see [Cluster](#cluster)). |
| `${env.NAME}` | The variable `NAME`. |
| `${env.NAME:-default}` | The variable `NAME`, or `default` when it is unset or empty. |
| `${env.NAME}` with `NAME_FILE` set | The contents of the file `NAME_FILE` names (one trailing line break removed). It wins over `NAME`, so a Docker secret never shows in `docker inspect`. |
| `${secrets.KEY}` | The value `KEY` of `etc/secrets.yml`, which the server keeps encrypted. See [secrets.md](secrets.md). |
| `ENC[v1:...]` | A value encrypted with this installation's key (`docker exec -i <container> cms-encrypt`). |

## Before the first start

Some files are best written into the repository before the CMS first starts:
`etc/secrets.yml` with the passwords the configuration names as
`${secrets.KEY}` (the database's, a mail server's), or a `jcr.yml` of your
own. The CMS places its own configuration files only where none exists, and
encrypts the values of `etc/secrets.yml` in place on start, so both are used
as written. This is the same as with the ZIP distribution.

For that, mount a directory you can write to at `/data/repository` instead
of a volume Docker manages:

- **A host directory** (a bind mount):

  ```yaml
  volumes:
    - /srv/cms/repository:/data/repository
    - /srv/cms/secrets:/data/secrets
    - cms-local:/data/local
  ```

- **An NFS export**, mounted on the host and bound as above, or as a volume
  of its own (the shared storage of a cluster):

  ```yaml
  volumes:
    cms-repository:
      driver: local
      driver_opts:
        type: nfs
        o: addr=nfs.example.org,rw,nfsvers=4.1
        device: ":/export/cms/repository"
  ```

  The files are then written into the export from any machine that mounts
  it.

The container runs as UID 1000 (GID 1000), which must be able to write to
these directories and to the files placed in them: the server rewrites
`etc/secrets.yml` when it encrypts it.

```sh
mkdir -p /srv/cms/repository/etc /srv/cms/secrets
vi /srv/cms/repository/etc/secrets.yml
chown -R 1000:1000 /srv/cms/repository /srv/cms/secrets
```

On an NFS export with `root_squash`, a file written as root belongs to
`nobody`: write the files as UID 1000, or have the export map its users
to it. The container refuses to start when it cannot write to one of its
directories, and says which.

Keep `/data/local` on the node's own disk (a volume Docker manages is fine);
a standalone CMS keeps its workspace databases in the repository directory,
so put that on NFS only in a cluster, whose databases are in PostgreSQL.

## Volumes

| Mount | What it holds | Back up |
|---|---|---|
| `/data/repository` | The content, the configuration files (`etc/`) and the keystores. Losing it means starting from an empty repository. | Yes |
| `/data/secrets` | `secret.key`, the key of every `ENC[...]` value and of `etc/secrets.yml`. **Losing it makes those values unreadable.** | Yes, on its own schedule |
| `/data/local` | This node's search indexes and temporary files. Rebuilt from the repository when empty. Never shared between nodes. | No |

In a cluster, every node mounts the same `/data/repository` and
`/data/secrets`; `/data/local` is each node's own.

The paths are fixed by these mounts. Change where the data lives by mounting
another volume or directory there, not with variables (see
[Before the first start](#before-the-first-start)).

How to back the volumes up and restore them:
[`docker/README.md`](../docker/README.md#backup-and-restore).

## Port

| Port | |
|---|---|
| `8080` | HTTP. Terminate TLS at a reverse proxy and forward to this port. |
