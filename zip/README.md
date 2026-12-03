# MintJams CMS — ZIP distribution

The same runtime as the Docker image `mintjams/cms`, without the container
and without Java. One ZIP runs on Linux **x86_64 (amd64)** and **arm64
(aarch64)**: the native libraries of both architectures are in `felix/bundle/`,
and the runtime loads the ones for the running JVM's `os.arch`.

## Requirements

- Linux on x86_64 or arm64 (glibc)
- A Java 17 or later runtime (JRE is enough), for the machine's architecture
- bash

## Layout

| Path | What |
|---|---|
| `bin/cms-start.sh` | starts the CMS in the foreground |
| `bin/cms-encrypt`, `bin/cms-migrate-db` | the image's `cms-encrypt` / `cms-migrate-db` |
| `cms.env.example` | settings; copy to `cms.env` |
| `felix/` | the Felix runtime (the image's `/opt/felix`) |
| `seed/` | bundled assets and configuration (the image's `/opt/cms/seed`), read-only |
| `libexec/` | the image's entrypoint and tools, used by `bin/` |
| `data/` | created on first start: repository, secrets, node-local data (the image's `/data/*` volumes) |

## Start

```sh
unzip mintjams-cms-<version>.zip
cd mintjams-cms-<version>
cp cms.env.example cms.env     # set CMS_PUBLIC_BASE_URL
bin/cms-start.sh
```

It listens on port 8080. Logs are written under `felix/log/`.

## Upgrading

Keep the data outside the installation directory (`CMS_DATA_DIR` in
`cms.env`), unpack the new version beside the old one, copy `cms.env` over,
and start the new one. The seed's assets are applied to every workspace on
start, as in the image.

## systemd

```ini
# /etc/systemd/system/mintjams-cms.service
[Unit]
Description=MintJams CMS
After=network-online.target
Wants=network-online.target

[Service]
User=cms
Group=cms
ExecStart=/opt/mintjams-cms/bin/cms-start.sh
SuccessExitStatus=143
Restart=on-failure
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
```

The service user needs write access to `felix/` (Felix's cache and logs) and
to the data directory.
