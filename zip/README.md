# MintJams CMS — ZIP distribution

The same runtime as the Docker image `mintjams/cms`, without the container
and without Java. One ZIP runs on Linux **x86_64 (amd64)** and **arm64
(aarch64)**: the native libraries of both architectures are in `felix/bundle/`,
and the runtime loads the ones for the running JVM's `os.arch`.

## Requirements

- Linux on x86_64 or arm64 (glibc)
- A Java 25 or later runtime (JRE is enough), for the machine's architecture
- bash

## Layout

| Path | What |
|---|---|
| `bin/cms-start.sh` | starts the CMS in the background and prints its Java process ID (`--foreground` keeps it in the foreground) |
| `bin/cms-encrypt`, `bin/cms-migrate-db` | the image's `cms-encrypt` / `cms-migrate-db` |
| `cms.env.example` | settings; copy to `cms.env` (see [Configuration](#configuration)) |
| `felix/` | the Felix runtime (the image's `/opt/felix`) |
| `seed/` | bundled assets and configuration (the image's `/opt/cms/seed`), read-only |
| `libexec/` | the image's entrypoint and tools, used by `bin/` |
| `data/` | the default place of the data (`CMS_DATA_DIR`): repository, secret key, node-local data |

## Start

```sh
unzip mintjams-cms-<version>.zip
cd mintjams-cms-<version>
cp cms.env.example cms.env     # set CMS_PUBLIC_BASE_URL
bin/cms-start.sh               # prints the Java process ID
```

It listens on port 8080. Logs are written under `felix/log/`; the console
output, including a start that fails before Java runs, goes to
`felix/log/console.log`. To stop the CMS, send the process `TERM`
(`kill <pid>`) and wait for it to exit.

## Configuration

The settings in `cms.env`, where the data lives and what each variable
takes are described in
[`documents/configuration-zip.md`](https://github.com/mintjamsinc/cms0/blob/main/documents/configuration-zip.md).

## Upgrading

Keep the data outside the installation directory (`CMS_DATA_DIR` in
`cms.env`), unpack the new version beside the old one, copy `cms.env` over,
and start the new one. The seed's assets are applied to every workspace on
start, as in the image.

## systemd

The service runs Java directly. Before it, `ExecStartPre` runs the
entrypoint with `/bin/true` as its command: it creates the data directories
and places the seed's configuration files that are missing, as
`bin/cms-start.sh` does, and exits.

```ini
# /etc/systemd/system/mintjams-cms.service
[Unit]
Description=MintJams CMS
After=network-online.target
Wants=network-online.target

[Service]
User=cms
Group=cms
WorkingDirectory=/opt/mintjams-cms/felix
EnvironmentFile=/opt/mintjams-cms/cms.env
Environment=MINTJAMS_CMS_SEED_PATH=/opt/mintjams-cms/seed
ExecStartPre=/opt/mintjams-cms/libexec/entrypoint.sh /bin/true
ExecStart=/usr/bin/java \
    -Dorg.mintjams.jcr.repository.rootdir=${CMS_REPOSITORY_PATH} \
    -XX:+UseG1GC -XX:MaxRAMPercentage=50.0 --enable-native-access=ALL-UNNAMED \
    $CMS_JAVA_OPTS \
    -jar bin/felix.jar
SuccessExitStatus=143
Restart=on-failure
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
```

- `/usr/bin/java` stands for the absolute path of a Java 25 or later runtime.
- systemd reads `cms.env` itself, not through bash: write absolute paths,
  without `~` or `${...}`, and set `CMS_REPOSITORY_PATH`,
  `MINTJAMS_CMS_SECRET_KEY_PATH` and `CMS_NODE_LOCAL_PATH` each, since
  `CMS_DATA_DIR` does not fill them in here. Written so, the file gives the
  `bin/` commands the same values.
- `${CMS_REPOSITORY_PATH}` passes the repository path to Java;
  `$CMS_JAVA_OPTS` adds the JVM options of `cms.env`, split at spaces. The
  flags between them are the defaults `bin/cms-start.sh` uses.
- `bin/cms-start.sh` turns two more settings into JVM flags, which the unit
  has to state itself: with `CMS_CLUSTER_ENABLED=true`, add
  `-Dorg.mintjams.jcr.cluster.enabled=true
  -Dorg.apache.felix.http.session.store.require=true`; with
  `CMS_TRUSTED_PROXIES`, add `-Dorg.mintjams.http.proxy.trusted=` and the
  list without spaces.
- Do not set `JAVA_TOOL_OPTIONS`.
- The console output goes to the journal (`journalctl -u mintjams-cms`).

The service user needs write access to `felix/` (Felix's cache and logs) and
to the data directory.
