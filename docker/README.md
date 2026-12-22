# MintJams CMS — Container packaging

This directory contains the artifacts needed to run the CMS as a Docker
container with zero manual SAML configuration on first boot.

## Files

- `Dockerfile`   — runtime image based on `eclipse-temurin:25-jre-noble`
- `entrypoint.sh` — startup script that prepares persistent dirs, validates
   `CMS_PUBLIC_BASE_URL` and assembles `JAVA_TOOL_OPTIONS`
- `cms-encrypt.sh` — installed as `cms-encrypt`; turns a value read from
   standard input into the `ENC[...]` form the configuration files accept
- `cms-migrate-db.sh` — installed as `cms-migrate-db`; moves the workspace
   databases from the embedded H2 files to PostgreSQL (see
   [`documents/database-migration.md`](../documents/database-migration.md))
- `docker-compose.yml` — example compose file with the named volumes
- `seed/` — bundled assets and default configuration shipped in the image
  (see [Bundled assets and configuration](#bundled-assets-and-configuration))

## Configuration

The environment variables, volumes and port of the image, with the values
they take, are in
[`documents/configuration-docker.md`](../documents/configuration-docker.md).

## Process 1

The image runs [tini](https://github.com/krallin/tini) as the
container's first process, with `entrypoint.sh` and the JVM under it. A
process whose parent ends is handed to process 1, which must reap it when it
exits; tini does, the JVM would not.

## Backup and restore

### What to back up

| Data | Back up? | Contents |
|---|---|---|
| `/data/repository` | **Yes** | Every workspace (its settings, its binaries under `workspaces/<workspace>/var/jcr/bin`, and in a standalone installation its embedded databases under `workspaces/<workspace>/var/jcr/data` and `var/bpm/data`), plus `etc/`: the keystores, `boot.id`, `saml2.yml`, `idp.yml`, `secrets.yml` (encrypted, see [`documents/secrets.md`](../documents/secrets.md)) and, in a cluster, `cluster-secret.key`. |
| `/data/secrets` | **Yes** | `secret.key`, the AES key. A repository restored without the key it was written with cannot decrypt its keystore passwords or its `ENC[...]` values. |
| PostgreSQL databases (cluster only) | **Yes** | `jcr_<workspace>` and `bpm_<workspace>` for every workspace: the content, properties, ACLs and the process engine's data. |
| `/data/local` | No | The search indexes and the temporary directory, rebuilt from the repository. On a restore it is emptied, so that the indexes are rebuilt from the restored content. |

The procedures below take the backup while the CMS is **stopped**. The
database rows and the binary files are written together, so a copy taken
while the CMS runs can pair rows with files that are not there yet, or catch
an embedded database file in the middle of a write. Plan a maintenance
window: the CMS is unavailable from the moment it is stopped until it is
started again.

### Before you start

- The commands are for a Linux shell (bash) on the Docker host. Run them in
  the directory that holds your `docker-compose.yml` — for the example in
  this repository, `docker/`. They assume the service and the container are
  both named `cms`, as in the example file; use your own names otherwise.
- The archives are made by a short-lived helper container, `ubuntu:24.04`
  (any image with GNU `tar` works). Docker downloads it on first use. It
  runs as root, so that it can read every file and restore the original
  owners.
- **Find the volume names.** Compose puts the project name in front of the
  names in the file: with the example file in `docker/`, `cms-repository`
  becomes `docker_cms-repository`. Ask the container which volumes it
  mounts:

  ```bash
  docker inspect cms --format '{{range .Mounts}}{{.Destination}}  {{.Name}}  {{.Source}}{{"\n"}}{{end}}'
  ```

  ```text
  /data/repository  docker_cms-repository  /var/lib/docker/volumes/docker_cms-repository/_data
  /data/secrets  docker_cms-secrets  /var/lib/docker/volumes/docker_cms-secrets/_data
  /data/local  docker_cms-local  /var/lib/docker/volumes/docker_cms-local/_data
  ```

  The second column is the volume name. When it is empty, that mount is a
  bind mount (a host directory): use the third column, the host path,
  wherever the commands below say volume name.

### Standalone installation

#### Backing up

1. **Set the names** found above, and a new directory for this backup:

   ```bash
   REPOSITORY_VOLUME=docker_cms-repository
   SECRETS_VOLUME=docker_cms-secrets
   BACKUP_DIR=/srv/backup/cms/$(date +%Y%m%d-%H%M%S)
   mkdir -p "$BACKUP_DIR" && chmod 700 "$BACKUP_DIR"
   ```

2. **Record the image** the installation runs. A backup is restored with the
   same image version or a newer one (see
   [Keeping backups safe](#keeping-backups-safe)):

   ```bash
   docker inspect cms --format '{{.Config.Image}}' > "$BACKUP_DIR/image.txt"
   ```

3. **Stop the CMS** and check that it is stopped:

   ```bash
   docker compose stop cms
   docker compose ps --all cms
   ```

   The `STATUS` column must read `Exited`.

4. **Archive the two volumes.** The volume is mounted read-only (`:ro`), so
   the backup cannot change it; `umask 077` makes the archives readable by
   root only.

   ```bash
   docker run --rm -v "$REPOSITORY_VOLUME":/volume:ro -v "$BACKUP_DIR":/backup ubuntu:24.04 \
     sh -c 'umask 077 && tar -czpf /backup/repository.tar.gz --numeric-owner -C /volume .'
   docker run --rm -v "$SECRETS_VOLUME":/volume:ro -v "$BACKUP_DIR":/backup ubuntu:24.04 \
     sh -c 'umask 077 && tar -czpf /backup/secrets.tar.gz --numeric-owner -C /volume .'
   ```

5. **Start the CMS again:**

   ```bash
   docker compose start cms
   ```

6. **Check the archives.** Both must list files without an error, and the
   secrets archive must contain `./secret.key` (`./secret-key.yml` until
   the key is renamed; see [secrets.md](../documents/secrets.md#the-key)):

   ```bash
   ls -l "$BACKUP_DIR"
   docker run --rm -v "$BACKUP_DIR":/backup:ro ubuntu:24.04 tar -tzf /backup/repository.tar.gz | head
   docker run --rm -v "$BACKUP_DIR":/backup:ro ubuntu:24.04 tar -tzf /backup/secrets.tar.gz
   ```

7. **Copy the backup off the host** (the archives belong to root, so use
   `sudo`), keeping `secrets.tar.gz` apart from the rest — see
   [Keeping backups safe](#keeping-backups-safe).

#### Restoring

Restoring replaces everything in the volumes with the backup. Changes made
after the backup was taken are lost.

1. **Get a stopped container whose volumes can be filled.**

   - On the same host: stop the CMS.

     ```bash
     docker compose stop cms
     ```

   - On a new host: put your `docker-compose.yml` in place, set its `image:`
     to the version in `image.txt` (or a newer one), and let Compose create
     the container and empty volumes without starting anything:

     ```bash
     docker compose create
     ```

   Do not use `docker compose down -v` at any point: `-v` deletes the
   volumes.

2. **Set the names** (look them up with `docker inspect` as in
   [Before you start](#before-you-start)) and the backup to restore:

   ```bash
   REPOSITORY_VOLUME=docker_cms-repository
   SECRETS_VOLUME=docker_cms-secrets
   LOCAL_VOLUME=docker_cms-local
   BACKUP_DIR=/srv/backup/cms/20261019-030000
   ```

   When the backup was copied back from elsewhere, make sure `BACKUP_DIR`
   holds both `repository.tar.gz` and `secrets.tar.gz`.

3. **Empty the three volumes.** Emptying `/data/local` makes the CMS rebuild
   its search indexes from the restored content; an index kept from before
   would still show what was deleted since the backup.

   ```bash
   for volume in "$REPOSITORY_VOLUME" "$SECRETS_VOLUME" "$LOCAL_VOLUME"; do
     docker run --rm -v "$volume":/volume ubuntu:24.04 find /volume -mindepth 1 -delete
   done
   ```

4. **Unpack the backup** into the volumes:

   ```bash
   docker run --rm -v "$REPOSITORY_VOLUME":/volume -v "$BACKUP_DIR":/backup:ro ubuntu:24.04 \
     tar -xzpf /backup/repository.tar.gz --numeric-owner -C /volume
   docker run --rm -v "$SECRETS_VOLUME":/volume -v "$BACKUP_DIR":/backup:ro ubuntu:24.04 \
     tar -xzpf /backup/secrets.tar.gz --numeric-owner -C /volume
   ```

5. **Start the CMS** and follow its log (press Ctrl+C to stop following; the
   CMS keeps running):

   ```bash
   docker compose up -d
   docker compose logs -f cms
   ```

   The first start rebuilds every workspace's search index. Until that has
   finished, search results can be incomplete; a large repository takes a
   while.

6. **Check the result:** sign in with an account that existed when the
   backup was taken, and open a few documents and their binaries (images,
   attachments).

### Clustered installation

This assumes the layout of the clustered seed and of
[`documents/clustering.md`](../documents/clustering.md): the content in a
shared PostgreSQL database per workspace, `/data/repository` and
`/data/secrets` on storage that every node mounts, and a `/data/local` volume
of its own on every node.

All nodes are stopped for the whole backup: the databases and the shared
storage have to be copied at the same moment, and with every node stopped
nothing changes in between.

Two more things belong in the backup when the installation uses them:

- a `jcr.yml#blobstore.directory` outside the repository directory — the
  binaries are then stored there; archive it the same way as the shared
  storage, at the same time;
- `CMS_CLUSTER_SECRET_KEY_PATH` pointing outside the repository directory —
  copy that file too.

The database commands use the PostgreSQL client tools (`psql`, `pg_dump`,
`pg_restore`, `createdb`, `dropdb`), of the same major version as the server
or newer. They read the connection from the `PG*` environment variables;
connect as a user that may create and drop databases (for example
`postgres`):

```bash
export PGHOST=db.example.internal PGPORT=5432 PGUSER=postgres
export PGPASSWORD='…'   # or keep it in ~/.pgpass instead
CMS_DB_USER=jcr         # the CMS's own database user (CMS_DB_USER)
```

When PostgreSQL runs in a container and its host has no client tools, the
container's own tools can be used: run each command as
`docker exec -i -e PGUSER -e PGPASSWORD <postgres-container> <command>`
(leave `PGHOST` unset; the commands below read and write the dumps through
standard input and output, so they work the same way through
`docker exec`).

#### Backing up

1. **Stop every node.** On each node's host:

   ```bash
   docker compose stop cms
   docker compose ps --all cms
   ```

   Go on only when every node reads `Exited`.

2. **Make a directory for this backup and record the image** (on the host
   where you run the following steps):

   ```bash
   BACKUP_DIR=/srv/backup/cms/$(date +%Y%m%d-%H%M%S)
   mkdir -p "$BACKUP_DIR" && chmod 700 "$BACKUP_DIR"
   docker inspect cms --format '{{.Config.Image}}' > "$BACKUP_DIR/image.txt"
   ```

3. **Dump every workspace database.** With the seed's settings their names
   are `jcr_<workspace>` and `bpm_<workspace>`; if you changed the `jdbcURL`s
   in `jcr.yml` / `bpm.yml`, list your own names instead.

   ```bash
   psql -d postgres -Atc "SELECT datname FROM pg_database WHERE datname LIKE 'jcr\_%' OR datname LIKE 'bpm\_%' ORDER BY 1"
   ```

   Check that the list holds one `jcr_` database per workspace (and a `bpm_`
   one for each workspace that runs processes), then dump them all:

   ```bash
   umask 077
   for db in $(psql -d postgres -Atc "SELECT datname FROM pg_database WHERE datname LIKE 'jcr\_%' OR datname LIKE 'bpm\_%' ORDER BY 1"); do
     echo "dumping $db"
     pg_dump -Fc "$db" > "$BACKUP_DIR/$db.dump" || echo "FAILED: $db"
   done
   ```

   Read the output: no line may say `FAILED`.

4. **Archive the shared storage** — once, on one node's host, with that
   node's volume names (from `docker inspect`):

   ```bash
   REPOSITORY_VOLUME=docker_cms-repository
   SECRETS_VOLUME=docker_cms-secrets
   docker run --rm -v "$REPOSITORY_VOLUME":/volume:ro -v "$BACKUP_DIR":/backup ubuntu:24.04 \
     sh -c 'umask 077 && tar -czpf /backup/repository.tar.gz --numeric-owner -C /volume .'
   docker run --rm -v "$SECRETS_VOLUME":/volume:ro -v "$BACKUP_DIR":/backup ubuntu:24.04 \
     sh -c 'umask 077 && tar -czpf /backup/secrets.tar.gz --numeric-owner -C /volume .'
   ```

   A snapshot or copy taken on the storage server itself (for example of
   the NFS export) serves just as well, provided it is taken now, while the
   nodes are stopped.

5. **Start the nodes again:** one node first, and when you can sign in
   through it, the others, one at a time, each after the log of the one
   before shows that it is up (see *Starting and restarting nodes* in
   [`documents/clustering.md`](../documents/clustering.md)).

   ```bash
   docker compose start cms
   ```

6. **Check the backup** as in the standalone procedure, and also
   `ls -l "$BACKUP_DIR"`: every `.dump` file must have a size above zero.

#### Restoring

1. **Stop every node** (`docker compose stop cms` on each host) and check
   that all of them read `Exited`. A node left running would write into the
   databases while they are being replaced.

2. **Set the backup to restore:**

   ```bash
   BACKUP_DIR=/srv/backup/cms/20261019-030000
   ```

3. **Restore every database.** Each one is dropped, created again for the
   CMS's database user, and filled from its dump:

   ```bash
   for dump in "$BACKUP_DIR"/*.dump; do
     db=$(basename "$dump" .dump)
     echo "restoring $db"
     dropdb --if-exists "$db" &&
       createdb --owner="$CMS_DB_USER" "$db" &&
       pg_restore --no-owner --role="$CMS_DB_USER" --dbname="$db" < "$dump" ||
       echo "FAILED: $db"
   done
   ```

   No line may say `FAILED`. A workspace created after the backup still has
   its databases, but the restored shared storage no longer has its
   directory: drop those databases (`dropdb jcr_<workspace>`,
   `dropdb bpm_<workspace>`), since a workspace created later under the same
   name would otherwise come back with their old content.

4. **Restore the shared storage** — once, on one node's host. Empty the two
   volumes, then unpack:

   ```bash
   REPOSITORY_VOLUME=docker_cms-repository
   SECRETS_VOLUME=docker_cms-secrets
   for volume in "$REPOSITORY_VOLUME" "$SECRETS_VOLUME"; do
     docker run --rm -v "$volume":/volume ubuntu:24.04 find /volume -mindepth 1 -delete
   done
   docker run --rm -v "$REPOSITORY_VOLUME":/volume -v "$BACKUP_DIR":/backup:ro ubuntu:24.04 \
     tar -xzpf /backup/repository.tar.gz --numeric-owner -C /volume
   docker run --rm -v "$SECRETS_VOLUME":/volume -v "$BACKUP_DIR":/backup:ro ubuntu:24.04 \
     tar -xzpf /backup/secrets.tar.gz --numeric-owner -C /volume
   ```

5. **Empty `/data/local` on every node.** On each node's host, with that
   node's own volume name:

   ```bash
   LOCAL_VOLUME=docker_cms-local
   docker run --rm -v "$LOCAL_VOLUME":/volume ubuntu:24.04 find /volume -mindepth 1 -delete
   ```

   This step is not optional: the restored databases record how far each
   node had indexed at backup time, and an index kept from before would not
   match them.

6. **Start one node** and follow its log until it is up; sign in through it
   and check a few documents, as in the standalone procedure:

   ```bash
   docker compose up -d
   docker compose logs -f cms
   ```

7. **Start the other nodes.** Each one rebuilds its own search index on its
   first start.

### Keeping backups safe

- **Keep `secrets.tar.gz` apart from the rest, and encrypted.** Whoever holds
  both the key and the repository (or the database dumps) can decrypt every
  encrypted value. Store the key archive encrypted (a password-protected
  archive, an encryption tool, your organization's secret store) in a
  separate place with tighter access, and keep it as long as any backup made
  with it: the key normally never changes, so each repository backup needs a
  copy of the same key. The repository archive also carries
  `etc/cluster-secret.key` in a cluster; that key only signs the connections
  between the nodes and is recreated by restarting every node, so it may
  stay in the archive — or leave it out with `--exclude='etc/*.key'`.
- **The archives and dumps hold all content.** Store them encrypted or on
  storage with restricted access, and copy them off the Docker host — a
  backup on the same disk is lost together with it.
- `INITIAL_PASSWORD.txt`, `SP_KEYSTORE_PASSWORD.txt` and
  `IDP_KEYSTORE_PASSWORD.txt` in `/data/repository` hold passwords in plain
  text and are in every backup taken while they still exist (see
  [First start](../documents/configuration-docker.md#first-start)).
  Delete them once you no longer need them.
- **Restore with the image version in `image.txt` or a newer one.** An older
  image brings the bundled assets back to its own state (see
  [Bundled assets and configuration](#bundled-assets-and-configuration)).
- **Practise a restore** now and then on a separate host (the procedure
  for a new host above), so that the procedure and the backups are known to
  work before they are needed.

## Encrypting a value

```console
$ docker exec -i cms cms-encrypt
<the value, on one line>
ENC[v1:...]
```

The value is read from standard input, never taken as an argument, so it does
not reach the process list or the shell history. Paste the result into
`jcr.yml` / `bpm.yml` and restart.

Usually there is no need for this: write the value in the clear into
`/data/repository/etc/secrets.yml` and refer to it as `${secrets.KEY}` in the
configuration file. The server reads it as it is and encrypts it in place
within seconds of starting; see
[`documents/secrets.md`](../documents/secrets.md). `cms-encrypt` remains for
a value that has to be an `ENC[...]` literal in the configuration file
itself; it creates the secret key when it does not exist yet, so it can run
before the first start with only the secrets volume mounted.

## Bundled assets and configuration

The image carries a read-only seed at `/opt/cms/seed`
(`MINTJAMS_CMS_SEED_PATH`), built from [`seed/`](seed/). It has two parts
with different owners:

| Part | Owner | On every start |
|---|---|---|
| `assets/system/`, `assets/workspace/` | The image | The runtime applies them to the repository: the `system` workspace gets `assets/system`, every other workspace `assets/workspace`. Each has a `deploy/` folder (content) and a `provisioning/` folder (descriptors). |
| `config/common/` plus `config/standalone/` or `config/cluster/` | The operator | `entrypoint.sh` copies them into `/data/repository`, but only where no file exists yet. An existing file is never overwritten. |

**Bundled assets.** The build writes `MANIFEST`, every asset with its
SHA-256 digest, and `VERSION`, the image version. Each workspace records the
manifest it applied last in `/var/seed/MANIFEST` (and the version in
`/var/seed/VERSION`), and every start compares the image's manifest with
that record:

- a file that is not recorded is created;
- a file whose digest changed is overwritten;
- a recorded file the image no longer ships is removed, together with the
  folders it leaves empty;
- a file whose digest is unchanged is left alone, even if it was edited in
  the repository.

`/content/WEB-INF/web.yml` is the exception, because it is yours to edit: it
is created where it does not exist, and an existing one is never overwritten
or removed, whatever the record says.

Upgrading therefore means replacing the image, and running an older image
brings the other assets back to that image's state. The comparison runs under
the `content-deployment` cluster lease, so the nodes of a cluster share one
record. Provisioning descriptors only ever add: principals and ACL entries
they no longer declare are not removed.

A workspace's own `etc/jcr/deploy/` is still deployed as before, except at
paths the image owns: those files are skipped with a warning.

**Bundled packages.** The seed's `packages/` folder holds the packages the
image comes with, one ZIP per package (`<id>-<version>.zip`), and
`packages/PACKAGES`, which lists them, one per line:

```
<id> <version> <sha256 of the ZIP> <workspaces>
```

`<workspaces>` is `all` or the name of the one workspace the package goes
into. `scripts/build-bundled-packages.mjs` writes the ZIPs and the list (see
[`documents/packages.md`](../documents/packages.md#bundled-packages)). Right
after the assets, under the same lease, every start brings each workspace in
line with the list:

| The image bundles the package and the workspace has | What happens |
|---|---|
| no installation of it | it is installed |
| an older version | it is upgraded |
| the same or a newer version (updated from the portal, say) | nothing |

A package that an earlier image bundled and this one does not is
uninstalled: its files and its record go, while its data, principals, ACLs
and namespaces stay, as with any uninstallation. When another installed
package requires it, it stays, and the next start tries again. The packages
the image placed are recorded in `/var/seed/PACKAGES` in each workspace.

The installer runs the same checks as an installation from the Tasks app,
except `requires.platform`: a bundled package is built together with the
image that carries it. The ZIP's SHA-256 must match the list. A package that
fails is logged as an error and tried again at the next start; the other
packages go on and the CMS starts all the same. A package's files belong to
the package, not to the image: they are not in `MANIFEST`, and a file in the
assets at a path a package places makes that package fail with
`path.bundled`.

**Configuration.** `config/` holds `etc/cms.yml`, `etc/repository.yml`,
`etc/workspace-template/`, and the system workspace's `etc/` files.
`CMS_CLUSTER_ENABLED=true` places `config/cluster`, whose `repository.yml`
enables clustering and whose `jcr.yml` / `bpm.yml` point at a shared
PostgreSQL database named by `CMS_DB_HOST` and the other variables of
[Cluster](../documents/configuration-docker.md#cluster).
Those files are meant to be used as placed: set the variables and the cluster
starts. Put your own copies into the repository
before the first start if you would rather write the values in (they are
kept as they are; see
[Before the first start](../documents/configuration-docker.md#before-the-first-start)),
or edit the placed files and restart. A setting a later release introduces takes its
default until you add it; the files are never rewritten for you. See
[`documents/clustering.md`](../documents/clustering.md) for the rest of a
clustered deployment.

**Assembling the seed.** The Webtop is build output, not a source. After
building it (`cd webtop && npm run build:prod`), run
`./scripts/assemble-seed.sh` (or `.\scripts\assemble-seed.ps1`; both need
Node.js). It copies the sources in `docker/seed/` to `build/seed/`, lays the
Webtop into `build/seed/assets/`, without its apps, and builds the bundled
packages from the same Webtop into `build/seed/packages/`, with their list
`PACKAGES` (sources in `packages/<app>/`, see
[`documents/packages.md`](../documents/packages.md#bundled-packages)). Every
app is placed by its package: the script stops when the Webtop build has an
app that no bundled package carries. `docker/seed/` itself is never changed, and `build/seed/` is
assembled anew on every run, so no Webtop from another build is shipped. The
image and the ZIP are built from `build/seed/`; the image build fails when the
Webtop or the packages are missing there, or when a package does not match
its SHA-256 in `PACKAGES`. Earlier versions of
the script laid the Webtop down in `docker/seed/` itself: it refuses to run
while `seed/assets/system/deploy/usr/share/webtop/` or `seed/assets/workspace/`
is still there, so remove both.

## Zero-configuration SAML

On first boot the bundles do all of the following automatically:

1. `Saml2ServiceProviderConfiguration` creates `etc/saml2.yml` with blank
   `sp.rootURL` and blank `idp.*` fields. The blanks are deliberate.
2. `SpKeyStoreManager` generates `etc/sp-keystore.p12` from the certificate
   template.
3. `IdpConfiguration` creates `etc/idp.yml` with blank `baseUrl` and empty
   `trustedSPs`. Empty `trustedSPs` means "starter mode": the IdP trusts the
   co-located SP automatically.
4. `FileKeyStoreManager` generates `etc/idp-keystore.p12`.
5. Both bundles register OSGi services
   (`LocalIdentityProvider`, `LocalServiceProvider`). When the SP next builds
   its SAML settings the IdP entityId / endpoints / certificate are pulled
   straight from the live IdP service in the same JVM — no manual exchange
   of metadata XML is necessary.
6. `CMS_PUBLIC_BASE_URL` becomes the single source of truth for the external
   hostname; restarting with a new value retargets both SP and IdP.

The auto-created YAML files leave the relevant fields blank intentionally.
If you want to pin a specific value, set it in YAML and it will take
precedence over the OSGi fallback.

## Building the Felix distribution

The Dockerfile assumes the build context already contains `felix-dist/`, a
pre-laid-out Felix runtime including the project's bundles. Wire your build
pipeline (Tycho/Maven/Gradle/etc.) to produce that directory before invoking
`docker build`.

Test bundles (`bundle/<name>.test_<version>.jar`, such as
`org.mintjams.rt.jcr.test`) may stay in a local `felix-dist/` to run the test
suites there; they are not distributed. `.dockerignore` keeps them out of the
image, and `scripts/zip-build.*` leave them out of the ZIP.

## Building the container image

Once `felix-dist/` exists and the seed is assembled (see
[Assembling the seed](#bundled-assets-and-configuration)), build the image
with one of the included wrappers from the repository root.

**Linux / macOS (bash):**

```bash
# Local smoke test: single arch, loaded into the local docker daemon.
./scripts/docker-build.sh -v 1.0.0 -p linux/amd64

# Release build: both arches, tag :1.0.0 + :latest, push as one manifest.
./scripts/docker-build.sh -v 1.0.0 --latest --push
```

**Windows (PowerShell):**

```powershell
.\scripts\docker-build.ps1 -Version 1.0.0 -Platforms linux/amd64
.\scripts\docker-build.ps1 -Version 1.0.0 -Latest -Push
```

Both wrappers call `docker buildx build` and:

- Bootstrap a `docker-container` buildx builder named `cms-builder`.
- Stamp the image with OCI metadata (`org.opencontainers.image.version`,
  `revision`, `created`) derived from git. `felix-dist/` is not tracked, so
  the build context is often a copy on another host where `git` has nothing
  to answer; the revision then reads `unknown`. Pass the commit from the
  checkout instead: `-r "$(git rev-parse HEAD)"` (bash) or
  `-Revision (git rev-parse HEAD)` (PowerShell). The bash wrapper also reads
  the `IMAGE_REVISION` environment variable.
- Target both `linux/amd64` and `linux/arm64` by default — see
  "Platform support" below.

A multi-platform build cannot be loaded into the local daemon. With `--push`
the wrappers publish a single multi-arch manifest; without it, the build is
written to `build/docker/cms-image.tar` (OCI archive). For a quick local smoke test, pass
a single platform — it loads into the local daemon automatically, as shown
above.

If you prefer to call `docker buildx` directly:

```bash
docker buildx build \
  --platform linux/amd64,linux/arm64 \
  --build-arg IMAGE_VERSION=1.0.0 \
  --build-arg IMAGE_REVISION="$(git rev-parse HEAD)" \
  --build-arg IMAGE_CREATED="$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
  -f docker/Dockerfile \
  -t mintjams/cms:1.0.0 \
  --push \
  .
```

## Vulnerability scans

The image is built from `eclipse-temurin:25-jre-noble` (Ubuntu 24.04) and
applies Ubuntu's security updates at build time, so a scan of a fresh build
shows only packages Ubuntu has not fixed yet. Two things to know when reading
a report:

- A finding with a fixed version is cleared by rebuilding the image: the
  build runs `apt-get upgrade` against the current Ubuntu repositories.
- A finding marked "not fixed" has no fix in Ubuntu yet. It is cleared by a
  later rebuild once Ubuntu publishes one.
- A published image ages: Ubuntu keeps publishing fixes after the build, so
  a scan of the same image weeks later reports them with a fixed version. The
  answer is a rebuild and a new release; nothing in the repository needs to
  change for it.
- The build never serves `apt-get upgrade` from the build cache: the scripts
  stamp `IMAGE_CREATED` fresh on every build, the update step names it, and
  `--pull` refreshes the base image as well. A plain `docker build` that omits
  `IMAGE_CREATED` may reuse the cached step; pass `--no-cache` then.
- The image has no `curl`, `wget` or `gnupg`. The base image carries them to
  fetch and verify the JDK; the build removes them, together with the
  libraries only they needed (krb5, sqlite3, rtmpdump, cyrus-sasl2, ...), so
  those packages no longer appear in a scan. To call the server from inside
  the container, use a tool from the host or from another container.
- A finding against a Maven package points at a JAR under `/opt/felix/bundle`,
  possibly one shaded inside another. Compare the version shipped with the
  advisory's own affected range before acting: a scanner's range can be wider.

The floating `-jre` tag (Ubuntu 26.04 and later) ships a Go-built service
manager at `/usr/bin/pebble` that this image never runs; its Go standard
library is what a scanner reports as Go vulnerabilities. The base is pinned
to noble for that reason, and the Dockerfile removes the binary anyway so a
later move to a newer Ubuntu stays clean at runtime.

## Platform support

The published image is a **multi-arch manifest covering `linux/amd64` and
`linux/arm64`**. Docker automatically pulls the variant matching the host, so
Apple Silicon and arm64 servers run natively — no emulation, no performance
penalty.

Native JavaScript support (V8 via JNI) is delivered by per-architecture
fragment bundles attached to the `org.mintjams.rt.cms` host:

- `org.mintjams.rt.cms.linux.x86_64` — ships `native/linux/x86_64/*.so`
- `org.mintjams.rt.cms.linux.arm64`  — ships `native/linux/arm64/*.so`

Both fragments must be present in `felix-dist/bundle/`. They carry only
native libraries under distinct `native/linux/<arch>/` paths, so shipping both
in one image is harmless: at runtime the host bundle loads the libraries for
the running architecture (resolved from `os.arch`) and ignores the rest. This
is why a single `felix-dist/` yields a working image for both architectures —
the base image (`eclipse-temurin:25-jre-noble`) is itself multi-arch, and `buildx`
selects the matching JRE layer per platform.

> Adding a new architecture is purely additive: build the matching
> `org.mintjams.rt.cms.linux.<arch>` fragment, drop its jar into
> `felix-dist/bundle/`, and append the platform to the `--platform` list. The
> Dockerfile and the runtime loader need no changes.
