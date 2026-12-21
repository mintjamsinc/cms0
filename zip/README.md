# MintJams CMS — ZIP distribution

The same runtime as the Docker image `mintjams/cms`, without the container
and without Java. One ZIP runs on Linux **x86_64 (amd64)** and **arm64
(aarch64)**: the native libraries of both architectures are in `felix/bundle/`,
and the runtime loads the ones for the running JVM's `os.arch`.

## Requirements

- Linux on x86_64 or arm64 (glibc)
- A Java 25 or later runtime (JRE is enough), for the machine's architecture
- bash, for the commands in `bin/`

## Layout

| Path | What |
|---|---|
| `felix/` | the Felix runtime (the image's `/opt/felix`); the server runs in this directory |
| `felix/conf/config.properties` | **every setting of the CMS** (see [Configuration](#configuration)) |
| `seed/` | bundled assets and configuration (the image's `/opt/cms/seed`), read-only |
| `bin/cms-start.sh` | runs `java -jar bin/felix.jar` in `felix/`: in the background, printing the Java process ID, or in the foreground with `--foreground` |
| `bin/cms-encrypt`, `bin/cms-migrate-db` | the image's `cms-encrypt` / `cms-migrate-db` |
| `data/` | where the data lives as the ZIP ships `config.properties`: repository, secret key, node-local data |

## Start

```sh
unzip mintjams-cms-<version>.zip
cd mintjams-cms-<version>
vi felix/conf/config.properties   # org.mintjams.cms.publicBaseUrl, where the data lives
bin/cms-start.sh                  # prints the Java process ID
```

It listens on port 8080. Logs are written under `felix/log/`; the console
output goes to `felix/log/console.log`. To stop the CMS, send the process
`TERM` (`kill <pid>`) and wait for it to exit.

`bin/cms-start.sh` is a shortcut, not a requirement: it runs `java` from
`JAVA_HOME` (or the `PATH`) with the default JVM options below, plus the
arguments you give it (`bin/cms-start.sh -Xmx4g`):

```sh
cd felix
java -XX:+UseG1GC -XX:MaxRAMPercentage=50.0 --enable-native-access=ALL-UNNAMED -jar bin/felix.jar
```

## Configuration

Every setting is a line of `felix/conf/config.properties`, whether the CMS
runs standalone or as a cluster node, and whether it is started by
`bin/cms-start.sh` or by systemd. JVM options (the heap size and the like)
are arguments of the `java` command. The CMS reads no environment variable.

The file ends with the CMS's section: the seed, the public URL, where the
data lives, and the cluster settings, commented out. Every property is
described in
[`documents/configuration-zip.md`](https://github.com/mintjamsinc/cms0/blob/main/documents/configuration-zip.md).

Keep these lines at the top of the file as they are unless there is a
reason to change them: `org.apache.felix.proxy.load.balancer.connection.enable`,
`org.apache.felix.jetty.relativeredirectallowed` and
`org.eclipse.jetty.UriComplianceMode`.

## Upgrading

Keep the data outside the installation directory (absolute paths in
`config.properties`). Unpack the new version beside the old one — it gets a
folder of its own, `mintjams-cms-<version>` — and carry `config.properties`
over: copy it from the old folder, copy the lines you changed, or keep your
own file elsewhere and make `felix/conf/config.properties` a symbolic link to
it. Compare it with the new version's file, which may add settings. Then
stop the old version and start the new one. The seed's assets are applied to
every workspace on start, as in the image.

## systemd

The service runs the same `java` command in `felix/`. Everything else comes
from `config.properties`, so the unit is the same for a standalone server
and a cluster node.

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
ExecStart=/usr/bin/java \
    -XX:+UseG1GC -XX:MaxRAMPercentage=50.0 --enable-native-access=ALL-UNNAMED \
    -jar bin/felix.jar
SuccessExitStatus=143
Restart=on-failure
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
```

- `/usr/bin/java` stands for the absolute path of a Java 25 or later runtime.
- `/opt/mintjams-cms` stands for the installation directory, or a symbolic
  link to the current version's folder.
- Add JVM options (`-Xmx4g`, `-Duser.timezone=Asia/Tokyo`) before `-jar`.
- The console output goes to the journal (`journalctl -u mintjams-cms`).

The service user needs write access to `felix/` (Felix's cache and logs) and
to the directories of the data.
