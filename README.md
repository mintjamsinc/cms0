# MintJams CMS (AI-Ready CMS & Business Workspace)

**An AI-native, self-hosted CMS and virtual desktop built for small businesses and local shops.**

Manage your website, documents, inventory, and daily workflows in a familiar OS-like browser desktop—or simply ask your AI assistant (like Claude Desktop) to update your site for you via the built-in **MCP (Model Context Protocol) server**.

![MintJams CMS Screenshot](documents/images/webtop-preview1.jpg)

## ✨ Why MintJams?

- **🤖 AI-Ready with Built-in MCP Server:** Connect Claude Desktop or any MCP-compatible AI assistant directly to your CMS. Just say, *"Add an autumn limited menu page to our cafe website using the photos I just uploaded,"* and the AI handles the rest.
- **🖥️ Intuitive "Webtop" Experience:** No complicated admin panels. Organize content, edit documents, preview PDFs, and check commerce analytics *(via an optional Shopify extension package)* in a clean, multi-window virtual desktop right in your browser.
- **🏪 Designed for Small Businesses & Shops:** Everything you need to run a shop or small company in one place—content management, task workflows (BPMN), and optional commerce reporting *(Shopify integration available as an add-on package)*.
- **🔒 Enterprise-Grade Security, Zero Config:** Includes built-in Passkey (WebAuthn), TOTP two-factor authentication, and SAML 2.0 out of the box—no complex setup required.

---

## Quick start (Docker)

The published image bundles the full server runtime, all default bundles, and
the pre-built Webtop assets. The only required configuration is the external
URL the CMS will be reachable on.

```bash
docker run --rm \
  -p 8080:8080 \
  -e CMS_PUBLIC_BASE_URL=http://localhost:8080 \
  -v cms-repository:/data/repository \
  -v cms-secrets:/data/secrets \
  -v cms-local:/data/local \
  mintjams/cms:latest
```

Then open <http://localhost:8080/> in a browser.

For a fixed deployment behind a reverse proxy, set `CMS_PUBLIC_BASE_URL` to the
externally visible URL (e.g. `https://cms.example.org`) so the SAML SP and IdP
generate correct redirect URLs.

### docker compose

```yaml
services:
  cms:
    image: mintjams/cms:1.10.0
    restart: unless-stopped
    environment:
      CMS_PUBLIC_BASE_URL: "http://localhost:8080"
    ports:
      - "8080:8080"
    volumes:
      - cms-repository:/data/repository
      - cms-secrets:/data/secrets
      - cms-local:/data/local

volumes:
  cms-repository:
  cms-secrets:
  cms-local:
```

---

## First login

On the **first** start, the container generates a random password for the
built-in `admin` user and writes it (mode `0600`) into the repository volume.
Read it from the host:

```bash
docker exec <container> cat /data/repository/INITIAL_PASSWORD.txt
```

Log in as `admin` with that password, change it via Preferences, then delete
the file:

```bash
docker exec <container> rm /data/repository/INITIAL_PASSWORD.txt
```

To set the initial password explicitly instead, pass
`-e CMS_INITIAL_ADMIN_PASSWORD=...` on the first run.

---

## Configuration

The settings and the values they take differ between the Docker image and
the ZIP distribution:

| Distribution | Settings |
|---|---|
| Docker image | [`documents/configuration-docker.md`](documents/configuration-docker.md): environment variables, volumes, port |
| ZIP | [`documents/configuration-zip.md`](documents/configuration-zip.md): `config.properties`, where the data lives, Java |

### Behind a reverse proxy

The HTTP service reads the forwarding headers of a request and answers as if
the client had connected to it directly: the scheme, host, port and client
address the CMS sees — and the redirects it sends — are the ones the proxy
reports. This is turned on by one line in `conf/config.properties`, which the
image ships with:

```properties
org.apache.felix.proxy.load.balancer.connection.enable=true
```

Without it the CMS takes every request for plain HTTP on its own port, and
redirects lead to the wrong address.

| Header | What the CMS takes from it |
|---|---|
| `X-Forwarded-Proto` | The scheme (`https`). |
| `X-Forwarded-Host` | The host and port, in place of `Host`. |
| `X-Forwarded-Port` | The port. Not needed when `X-Forwarded-Host` carries it. |
| `X-Forwarded-For` | The client address. |
| `Forwarded` | All of the above, in the standard form. |

The headers count only on a connection from a **trusted proxy**. The CMS
removes them from a request that comes from any other address, before
anything reads them. A client that reaches port 8080 directly therefore
cannot pass for another address, scheme or host. The trusted addresses are the
property `org.mintjams.http.proxy.trusted`, set with the variable
`CMS_TRUSTED_PROXIES` (see *Configuration*): addresses and CIDR ranges
separated by commas. By default the
loopback and private networks are trusted (`127.0.0.0/8, ::1, 10.0.0.0/8,
172.16.0.0/12, 192.168.0.0/16, fc00::/7`). Name your proxy's address instead
when other machines on those networks can reach the CMS. Set it to an empty
value and no one is trusted.

From a trusted proxy, the client address is read from `X-Forwarded-For`
(or the `for=` of `Forwarded`) from the right. The addresses of trusted
proxies are skipped, and the first address that is not trusted is the client.
Whatever the client wrote into the header itself stays to the left of it, so
a proxy may append (`$proxy_add_x_forwarded_for`) as well as replace. A value
that is not an address (`unknown`) leaves the proxy's own address. Of
`X-Forwarded-Proto`, `-Host` and `-Port`, the right-most value counts, the
one the nearest proxy wrote.

The proxy has to pass `Host` exactly as the client sent it, port included,
in both `Host` and `X-Forwarded-Host`, and set `X-Forwarded-Proto`. The
scheme and `Host` the CMS then sees are its own address: pages that open
something for the signed-in user (a document in the editor, a file in a
desktop app) are accepted only when the browser's `Origin` is that address,
and a desktop session's address is built from it. A default port written out
(`:443`, `:80`) is left out before they are compared, so `$host:$server_port`
or an `X-Forwarded-Port` of the port the browser used does no harm. What
breaks it is nginx's `$host`, which drops the port: a site opened at
`https://cms.example.org:7001` is seen as `https://cms.example.org`, and
every such opening is answered 403 `Cross-origin requests are refused.`.
nginx's `$http_host` is the `Host` the client sent, port included only when
the client gave one:

```nginx
server {
    listen 443 ssl;
    server_name cms.example.org;
    # ssl_certificate and ssl_certificate_key left out

    location / {
        proxy_pass http://127.0.0.1:8080;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_buffering off;
        proxy_set_header Host $http_host;
        proxy_set_header X-Forwarded-Host $http_host;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Port "";
        proxy_set_header Forwarded "";
    }
}
```

The proxy should still set or remove each of these headers itself instead of
passing on what a client sent (the last two lines remove the ones this
example does not set). Port 8080 should be reachable only from the proxy:
a container port published by Docker can show every client with the address
of the Docker network's gateway, which is in the trusted default.

The image's `conf/config.properties` also makes every redirect carry an
absolute URL, so that a proxy which maps the public paths onto
`/bin/cms.cgi/...` rewrites it like any other; a relative one would reach
the visitor as the internal path:

```properties
org.apache.felix.jetty.relativeredirectallowed=false
```

#### Client certificates

A proxy that asks the browser for a client certificate can hand the
certificate to the CMS in a header. The bundled SSL filter
(`org.apache.felix.http.sslfilter`) then places it in the request attribute
`javax.servlet.request.X509Certificate`. A direct TLS connection gives the
certificate under `jakarta.servlet.request.X509Certificate` instead, so a script
that serves both reads both names. Nothing in the CMS reads that attribute by
itself; this is for your own scripts.

The filter does nothing until it is configured. In the OSGi Console, open the
configuration with the PID `org.apache.felix.http.sslfilter.SslFilter` and set:

| Property | Value |
|---|---|
| `ssl-forward.header` | `X-Forwarded-Proto` |
| `ssl-forward.value` | `https` |
| `ssl-forward-cert.header` | The header the proxy puts the certificate in. `X-Forwarded-SSL-Certificate` by default. |

Two things to get right at the proxy:

- **The form of the certificate.** The filter reads a PEM certificate written
  on one line, with a space where each line break was. A URL-encoded
  certificate is not accepted: the filter logs the failure and the request
  goes on without a certificate.
- **The port.** Once the filter is configured, it reports port 443 for every
  forwarded request unless the proxy sends `X-Forwarded-Port`. Send that
  header when the CMS is published on another port (in the example above,
  `proxy_set_header X-Forwarded-Port $server_port;` in place of the line that
  removes it).

### Zero-configuration SAML

On first boot the bundles create `etc/saml2.yml`, `etc/idp.yml`, and both
keystores automatically. The SP trusts the co-located IdP via in-JVM OSGi
services — no manual metadata exchange is required. `CMS_PUBLIC_BASE_URL`
is the single source of truth for the external hostname; restarting with a
new value retargets both SP and IdP. To federate with an external IdP, edit
`etc/saml2.yml` after first boot; values written there take precedence over
the auto-generated defaults.

### Sign-in methods and second factors

The built-in IdP offers three ways to sign in, chosen on the login page:

- **Passkey** (WebAuthn): face or fingerprint recognition, a device PIN, or
  a security key. Passkeys are registered as discoverable credentials with
  user verification, so no user name is typed and a passkey alone counts as
  two factors.
- **Password**, followed by a 6-digit code from an authenticator app when
  the user has turned on two-step verification (TOTP, RFC 6238). Ten
  single-use backup codes are issued with it for when the app is not at
  hand.
- **A code sent by email**: a 6-digit code goes to the address on the
  account, valid for five minutes and once. Only an address the user has
  confirmed (by entering a code sent to it in Preferences › Profile)
  receives sign-in codes; an address an administrator enters waits for
  that confirmation. It needs the outgoing mail transport (`etc/mail.yml`,
  see [`documents/mail-transport.md`](documents/mail-transport.md)) and is
  followed by the authenticator code too when TOTP is on. An administrator
  can turn passwords off and leave this as the way in; see
  [`documents/sign-in-methods.md`](documents/sign-in-methods.md). The texts
  of these messages can be rewritten per language in
  `/etc/mail/templates`; see
  [`documents/mail-templates.md`](documents/mail-templates.md).

Users manage the second factors in **Preferences › Security** (turn TOTP on or off, get
new backup codes and download them, add, rename and remove passkeys). Every
step that starts an enrollment or weakens a sign-in asks for the current
password again. An administrator can turn off a user's TOTP and remove their
passkeys for account recovery from the **Identity Manager** (user › Security),
or through the GraphQL mutations `disableTotp` and `deletePasskey`; neither
needs the user's password.

The SAML assertion tells the SP how the user authenticated
(`AuthnContextClassRef`: `PasswordProtectedTransport`, `TimeSyncToken`,
`urn:mintjams:idp:ac:classes:WebAuthn`, `urn:mintjams:idp:ac:classes:EmailCode`
or `urn:mintjams:idp:ac:classes:EmailCodeTimeSyncToken`), and the SP records
the factors in the session and the authentication token (`saml2,password`,
`saml2,password,totp`, `saml2,webauthn`, `saml2,emailCode`,
`saml2,emailCode,totp`).

`etc/idp.yml` settings (all optional; the defaults are written on first
boot):

| Key | Default | Purpose |
|---|---|---|
| `signIn.password` | `true` | Offer username and password. `false` is honoured only while a code sent by email can be offered; otherwise passwords stay on and the log says so. `org.mintjams.idp.allowPassword=true` (`config.properties` or `-D`; `CMS_IDP_ALLOW_PASSWORD=true` in the container image) turns them back on for one run. |
| `signIn.emailCode` | `true` | Offer a code sent to the user's email address. Needs `etc/mail.yml`. |
| `webauthn.rpId` | host of `baseUrl` | The WebAuthn relying-party id. Passkeys are bound to it; changing it invalidates every registered passkey. Leave blank unless the IdP is served under a different host than the one users see. |
| `webauthn.rpName` | `MintJams` | The name authenticators show when a passkey is created. |
| `webauthn.origins` | `[]` | Extra origins allowed to run WebAuthn ceremonies. The origin of `baseUrl` is always allowed. |
| `totp.issuer` | `MintJams` | The issuer shown in authenticator apps. |
| `customLoginPageUrl` | (unset) | Serve your own login page instead of the bundled one; see below. |

Password hashes, TOTP secrets, backup codes and passkeys live in the system
workspace under `/home/credentials`, which denies every privilege to
`everyone`; only system, service and administrator sessions can read it.
User profiles under `/home/users` carry no credentials.

### Branding the login page

The login page is a small single-page application: the sign-in flow
(method choice, password, verification code, passkey) is served by the IdP
at `/idp/login/app.js` and renders itself into an element with the id
`idp-login`; the page around it is yours. Start from the bundled template,
which the Webtop ships at `/content/public/auth/login.html` in the system
workspace (reachable as
`/bin/cms.cgi/system/content/public/auth/login.html`). Copy it to a path of
your own first — the bundled file is a seed asset, and a later release
replaces it in place, so edits made to it are lost on upgrade. In the copy,
change the logo, colours (the `--idp-*` custom properties theme the flow),
background and footer, keep the `idp-login` element and the module script,
and point the IdP at the copy:

```yaml
customLoginPageUrl: /bin/cms.cgi/system/content/public/auth/my-login.html
```

Because the flow lives in `app.js`, a branded page keeps working when a
later release adds a step.

The flow is in English and Japanese. It picks the language in this order:
`window.IDP_LOGIN.lang`, the visitor's own choice (localStorage key
`idp.login.lang`), `<html lang>` when the page sets one, then the browser's
preferred languages; English when none matches. The bundled page offers the
switch in its footer by writing that key and reloading, and translates its
own frame (title, heading, footer) from a small table inline in the HTML
when the flow reports the language in the `idp-login-ready` event's
`detail.lang`. Server errors carry a `code`; the flow shows its own label
for the code and falls back to the server's English `message` otherwise.
`window.IDP_LOGIN = { lang, labels, mount }` set before the script loads
pins the language, overrides individual labels, or changes the mount
element.

---

## Upgrading

From **0.1.24-beta** on, upgrading means replacing the image and keeping the
volumes. On every start, the bundled content (Webtop apps, built-in
provisioning, and the other default content shipped with the image) is
brought in line with the running image in every workspace, including the
removal of files the image no longer ships. Configuration files in the
repository volume (`etc/*.yml`, `<workspace>/etc/**/*.yml`) are written only
when missing and never overwritten; settings introduced by a later release
use their defaults until you set them.

### ZIP distribution: settings move from cms.env to config.properties

The ZIP distribution no longer reads `cms.env` or any environment variable,
and no longer has `libexec/`. Every setting is a line of
`felix/conf/config.properties`, the same for a standalone server and a
cluster node and for `bin/cms-start.sh` and systemd; JVM options are
arguments of the `java` command. Move your settings over:

| `cms.env` | `felix/conf/config.properties` |
|---|---|
| `CMS_PUBLIC_BASE_URL` | `org.mintjams.cms.publicBaseUrl` |
| `CMS_DATA_DIR` | the three paths below, each set itself |
| `CMS_REPOSITORY_PATH` | `org.mintjams.jcr.repository.rootdir` |
| `MINTJAMS_CMS_SECRET_KEY_PATH` | `mintjams.cms.secret-key.path` |
| `CMS_NODE_LOCAL_PATH` | `org.mintjams.jcr.repository.localdir` |
| `CMS_TRUSTED_PROXIES` | `org.mintjams.http.proxy.trusted` |
| `CMS_LOCAL_SERVICES_MEMORY` | `org.mintjams.cms.localServices.memory` |
| `CMS_IDP_ALLOW_PASSWORD` | `org.mintjams.idp.allowPassword` (was `-Dcms.idp.allowPassword`) |
| `CMS_CLUSTER_ENABLED=true` | `org.mintjams.jcr.cluster.enabled=true` and `org.apache.felix.http.session.store.require=true` |
| `CMS_CLUSTER_NODE_ID`, `_PORT`, `_BIND_ADDRESS`, `_ADVERTISE_ADDRESS`, `_SECRET_KEY_PATH` | `org.mintjams.jcr.cluster.nodeId`, `.port`, `.bindAddress`, `.advertiseAddress`, `.secretKeyPath` |
| `CMS_DB_HOST`, `CMS_DB_PORT`, `CMS_DB_USER`, `CMS_DB_PASSWORD` | `org.mintjams.db.host`, `.port`, `.user`, `.password`, for a `jcr.yml` / `bpm.yml` placed from now on; one placed before keeps its `${env.CMS_DB_*}`: change it to `${org.mintjams.db.host}` and the like, or to `${secrets.*}` |
| `CMS_JAVA_OPTS` | arguments of `bin/cms-start.sh`, or of `java` in the systemd unit |

`mintjams.cms.seed.path=../seed` is required, and the new version's
`config.properties` has it: start from that file. A node with clustering on
and `org.apache.felix.http.session.store.require` not `true` no longer
starts. See [`documents/configuration-zip.md`](documents/configuration-zip.md)
and the systemd unit in the ZIP's `README.md`.

A Felix runtime of your own reads these properties the same way; the
environment variables `CMS_PUBLIC_BASE_URL` and `MINTJAMS_CMS_SEED_PATH` are
no longer read there either. The container image is unchanged: its
variables are passed on as these properties.

### The database password of a cluster

The clustered `jcr.yml` and `bpm.yml` placed on the first start now name the
password as the property `org.mintjams.db.password`, like the server, port and
user: a line of `config.properties` in the ZIP distribution,
`CMS_DB_PASSWORD` or `CMS_DB_PASSWORD_FILE` with the container image. Whether
the password is there or in `etc/secrets.yml`, under a key of your own, is
your choice ([ZIP](documents/configuration-zip.md#cluster),
[Docker](documents/configuration-docker.md#cluster)). Files placed by an
earlier version are kept as they are and keep working: those of 1.2.0 and
1.2.1 read `${secrets.DB_PASSWORD}`, older ones of the image
`${env.CMS_DB_PASSWORD}`. The
container now refuses to start when it cannot write to one of its
directories.

### Installations of 0.1.23-beta or earlier

These releases copied the bundled content into the repository volume only
when the volume was first created, so replacing the image never updated it.
They cannot be upgraded in place. Install 0.1.24-beta or later on new, empty
volumes instead:

1. In the old installation, export the content you want to keep as a CMS
   Archive from the Content Browser.
2. Start the new version with new volumes for `/data/repository` and
   `/data/secrets`. A new `admin` password is generated (see
   [First login](#first-login)).
3. Import the archives in the new installation's Content Browser, and reapply
   any changes you made to configuration files (for example an external IdP in
   `etc/saml2.yml`).

Until 1.0, a release may again require a fresh installation; such releases
are announced in this section.

### Installations before the credential store

The release that introduced passkeys and two-step verification moved
password hashes out of the user profiles into `/home/credentials` (see
[Sign-in methods and second factors](#sign-in-methods-and-second-factors)).
Passwords stored on profiles by earlier releases are not read any more, so
nobody, `admin` included, can sign in to an upgraded repository. Install
this release on new, empty volumes following the steps above.

### Installations before 0.15.0

0.15.0 replaces the process engine, and the new engine does not read the
process databases of earlier releases. Install 0.15.0 on new, empty volumes
following the steps above. A CMS Archive carries content, not the process
database: running processes, open tasks, process history and task comments
are not carried over. Complete or cancel the processes you need before you
move.

Started on a repository of an earlier release, each workspace opens without
its process engine, and the log names the workspace: content can still be
read and exported, while processes and tasks are unavailable.

Scripts that use classes of the process engine (for example `BpmnError` in
a script task) import them from `org.operaton.bpm` instead of
`org.camunda.bpm`.

BPMN files that use the `camunda:` extension attributes and elements of
earlier releases keep running. The bundled processes and the BPMN Modeler use
`operaton:` (`xmlns:operaton="http://operaton.org/schema/1.0/bpmn"`); the
modeler opens files of either kind and saves them with `operaton:`.

The EventAdmin topics of the two engines have the product's own names:
`org/mintjams/bpm/<Type>/<ACTION>` and `org/mintjams/eip/<Type>/<ACTION>`
(`documents/bpm-eventadmin.md`, `documents/eip-eventadmin.md`). The earlier
topics, named after the engines' Java classes, are no longer posted, so a route
or handler that subscribes to them names the new topics. The EIP event
properties `camelContextName` and `camelContextManagementName` are now
`engineName` and `engineManagementName`, and the GraphQL query `camelContext`
is now `integrationSources` (types `IntegrationSource` and
`IntegrationSourceRoute`). A package that relies on any of this states
`requires.platform: ">=0.15.0"`.

Scripts see the servlet API as Jakarta Servlet 6.1. A script that names a
servlet type imports it from `jakarta.servlet` instead of `javax.servlet`, and
request attributes set by the container have `jakarta.servlet` names (for
example `jakarta.servlet.include.request_uri`): the old names return `null`.
Methods that Servlet 6 removed, such as `session.getValue`, fail when called.
In a `multipart/form-data` request, `request.getParameter` now also returns the
text fields of the form, reading the body to do so.

### From 0.15.0 to 0.15.1

0.15.1 upgrades in place: replace the image, or unpack the new ZIP, and keep
the data.

- **Java 25.** The image brings its own. The ZIP needs a Java 25 runtime;
  its start script refuses an older one.
- **Search index.** The search engine moves to a new index format. The
  existing index opens and keeps working; rebuild each workspace's index
  once from Tasks afterwards (see
  [Rebuilding the search index](#rebuilding-the-search-index)). An index
  0.15.1 has written cannot be opened by 0.15.0: to go back, delete the
  index directories so that 0.15.0 rebuilds them, as
  [`documents/search-index-rebuild.md`](documents/search-index-rebuild.md#index-format-and-upgrades)
  describes.
- **Redirects and encoded slashes.** 0.15.0 answered a folder opened
  without its trailing slash with a relative redirect, which reached
  visitors behind a reverse proxy as the internal `/bin/cms.cgi/...` path,
  and refused a path containing `%2F` with "400 Ambiguous URI path
  separator". 0.15.1 behaves as 0.14 did, through two lines in
  `conf/config.properties` that the image and the ZIP ship. If you run the
  Felix distribution with a `config.properties` of your own, add them:

  ```properties
  org.apache.felix.jetty.relativeredirectallowed=false
  org.eclipse.jetty.UriComplianceMode=LEGACY
  ```

  The same settings can be given as `-D` options (`CMS_JAVA_OPTS` in the
  image and the ZIP). `LEGACY` also accepts the other ambiguous path forms,
  such as encoded dots.

### EIP routes that used `cms:` value operations

The `cms:` route component no longer has the operations that read and wrote
content: `createFolder`, `createFile`, `getMimeType`, `setMimeType`,
`GetEncoding`, `SetEncoding`, `load`, `getContent`, `store`, `getProperty`,
`setProperty`, `getProperties`, `setProperties`, `move`, `exists`, `query`,
`list`, `remove`, `addVersionControl`, `checkout`, `checkin`, `uncheckout`
and `checkpoint`. Routes do this work in `<script><groovy>` nodes through the
script API instead, as the bundled routes always have. `cms:login`,
`cms:commit`, `cms:rollback`, `cms:logout`, `cms:lock`, `cms:unlock` and
`cms:<path>` for running a script remain.

A route that still names one of the removed operations deploys, but fails on
its first message with "Resource not found" because an unknown operation is
read as the path of a script. Search your route files for `cms:` and rewrite
each such node before upgrading.

---

## Maintenance

### Rebuilding the search index

Administrators can rebuild a workspace's full-text search index from that
workspace's Webtop **Tasks** app (*Start a process* → **Search Index Rebuild**) — for
example after changing the search configuration under
`<workspace>/etc/search`. The rebuild runs in the background on every
cluster node while search and content updates keep working; a progress
task shows every node live and supports abort and re-running failed
nodes. See
[`documents/search-index-rebuild.md`](documents/search-index-rebuild.md).

### Installing packages

Administrators install applications and extensions into a workspace from
the Webtop **Tasks** app (*Start a process* → **Install Package**) from a
package file: a ZIP with a `package.yml` manifest, the files to place
under `deploy/`, the provisioning to apply under `provisioning/` and,
optionally, the images that present the package under `images/`. The
manifest can carry its texts in several languages, a category, tags, a
home page and a license. The package is read and checked first (manifest,
layout, platform version, dependencies, version, reserved paths,
provisioning, images); a confirmation task shows what it is and what
installing it does before anything is written. Installing a
newer version upgrades in place and removes what the previous version
placed and the new one no longer ships. **Uninstall Packages** lists the
installed packages, lets several be selected, checks that nothing left
behind requires them, and removes what they placed. See
[`documents/packages.md`](documents/packages.md).

---

## Platform support

The published image is a **multi-arch manifest covering `linux/amd64` and
`linux/arm64`**. Docker automatically pulls the variant matching the host, so
Apple Silicon and arm64 servers run natively — no emulation required. Native
JavaScript support (V8 via JNI) is delivered by per-architecture fragment
bundles (`org.mintjams.rt.cms.linux.x86_64` and
`org.mintjams.rt.cms.linux.arm64`); the runtime loads the libraries for the
running architecture and ignores the rest. See
[`docker/README.md`](docker/README.md#platform-support) for details.

---

## Documentation

The reference documents live in [`documents/`](documents/).

**Operating the server**

| Document | About |
| --- | --- |
| [`configuration-docker.md`](documents/configuration-docker.md) | Settings of the Docker image: environment variables, volumes, port |
| [`configuration-zip.md`](documents/configuration-zip.md) | Settings of the ZIP distribution: `config.properties`, where the data lives, Java |
| [`workspaces.md`](documents/workspaces.md) | Workspaces: what each one holds, creating, starting, stopping and deleting them, their events |
| [`clustering.md`](documents/clustering.md) | Running several nodes against a shared repository |
| [`database-migration.md`](documents/database-migration.md) | Moving the workspace databases from H2 to PostgreSQL (`cms-migrate-db`) |
| [`postgresql.md`](documents/postgresql.md) | PostgreSQL settings: the connections the CMS opens and the formula for `max_connections` |
| [`secrets.md`](documents/secrets.md) | The server's passwords and API keys in `etc/secrets.yml`, kept encrypted |
| [`workspace-secrets.md`](documents/workspace-secrets.md) | Passwords and API keys a workspace's scripts need |
| [`sign-in-methods.md`](documents/sign-in-methods.md) | The ways in offered by the built-in identity provider, and second factors |
| [`linked-accounts.md`](documents/linked-accounts.md) | Linking a Google or Microsoft account to a Webtop account |
| [`mail-transport.md`](documents/mail-transport.md) | The mail the server sends itself, and the SMTP server it goes through |
| [`mail-templates.md`](documents/mail-templates.md) | Replacing the texts of that mail |
| [`access-control.md`](documents/access-control.md) | Access control entries: users, groups and roles as principals |
| [`search-index-rebuild.md`](documents/search-index-rebuild.md) | Rebuilding a workspace's full-text search index while it stays in use |
| [`packages.md`](documents/packages.md) | Packages: installing applications into a workspace, and the package format |
| [`local-services.md`](documents/local-services.md) | Helper processes that run beside the CMS and are reached through it |
| [`mcp-server.md`](documents/mcp-server.md) | The MCP server: connecting an AI client to a workspace |

**Building applications**

| Document | About |
| --- | --- |
| [`graphql.md`](documents/graphql.md) | Each workspace's GraphQL API and how an application extends it |
| [`topic-messages.md`](documents/topic-messages.md) | Publishing topic messages to clients |
| [`cms-content-rendering.md`](documents/cms-content-rendering.md) | Rendering stored content through templates |
| [`cms-provisioning.md`](documents/cms-provisioning.md) | Declarative provisioning of users, groups, roles, nodes and ACLs |
| [`cms-archive-export-import.md`](documents/cms-archive-export-import.md) | Exporting content to an archive and importing it back |
| [`datasets.md`](documents/datasets.md) | Datasets: folders whose files are rows with declared columns |
| [`search-queries.md`](documents/search-queries.md) | Writing values, types and `order by` in a search query |
| [`search-facets.md`](documents/search-facets.md) | Counting a query's results by property values |
| [`search-facet-statistics.md`](documents/search-facet-statistics.md) | Sums, averages, percentiles and other statistics over a query's results |
| [`resource-locks.md`](documents/resource-locks.md) | Locks on repository nodes: what they guarantee and where they belong |
| [`eip-conventions.md`](documents/eip-conventions.md) | Rules that hold across integration routes |
| [`eip-session-lifecycle.md`](documents/eip-session-lifecycle.md) | The session a route works in: identity, transactions, locking |
| [`eip-change-operations.md`](documents/eip-change-operations.md) | Reading and writing the repository from a route |
| [`eip-exchange-history.md`](documents/eip-exchange-history.md) | The history the integration engine records per run |
| [`eip-eventadmin.md`](documents/eip-eventadmin.md) | The integration engine's events |
| [`bpm-configuration.md`](documents/bpm-configuration.md) | The per-workspace process engine configuration (`bpm.yml`) |
| [`bpm-eventadmin.md`](documents/bpm-eventadmin.md) | The process engine's events |
| [`bpm-task-forms.md`](documents/bpm-task-forms.md) | Task forms and the bridge the Tasks app gives them |
| [`bpm-subjects-and-records.md`](documents/bpm-subjects-and-records.md) | What a process says about itself, and what the Tasks app shows of it |
| [`desktop-apps.md`](documents/desktop-apps.md) | Opening and saving repository files from apps on the user's computer |

**The Webtop**

| Document | About |
| --- | --- |
| [`webtop-app-windows.md`](documents/webtop-app-windows.md) | App windows: the frame, what a page may use in it, starting and closing |
| [`webtop-i18n-guidelines.md`](documents/webtop-i18n-guidelines.md) | Text, numbers, dates and currency in the user's language and region |
| [`webtop-notifications.md`](documents/webtop-notifications.md) | Toasts and the notification center |
| [`webtop-dashboard.md`](documents/webtop-dashboard.md) | The Dashboard and the cards apps add to it |
| [`webtop-content-browser.md`](documents/webtop-content-browser.md) | Notes on the Content Browser |
| [`webtop-cloud-storage.md`](documents/webtop-cloud-storage.md) | Google Drive and OneDrive in the Content Browser |
| [`webtop-text-editor.md`](documents/webtop-text-editor.md) | What other apps add to the Text Editor: opening files that are not text |
| [`webtop-save-as.md`](documents/webtop-save-as.md) | Save As in the editors |
| [`webtop-chat.md`](documents/webtop-chat.md) | Chat |
| [`webtop-mail.md`](documents/webtop-mail.md) | Mail |
| [`webtop-memo-blocks.md`](documents/webtop-memo-blocks.md) | Blocks other apps add to a memo |
| [`webtop-memo-editor.md`](documents/webtop-memo-editor.md) | The memo editor for pages outside the Memo app |
| [`webtop-markdown-editor.md`](documents/webtop-markdown-editor.md) | The Markdown editor component |
| [`webtop-sheet.md`](documents/webtop-sheet.md) | Sheet, the spreadsheet |
| [`webtop-reversi.md`](documents/webtop-reversi.md), [`webtop-minesweeper.md`](documents/webtop-minesweeper.md), [`webtop-numberplace.md`](documents/webtop-numberplace.md) | The games, alone or with another user |

## Repository layout

```
bundles/    Server-side OSGi bundles (JCR, CMS, SAML SP/IdP, integration and process engines, ...)
webtop/    Client-side virtual desktop and built-in apps (TypeScript + Rollup)
packages/  Bundled packages: the apps that come with the CMS as packages of their own
           (manifest and server side per app; see documents/packages.md)
docker/    Dockerfile, entrypoint, compose example, image seed (bundled assets, default configuration)
scripts/   assemble-seed.sh / assemble-seed.ps1 to assemble the seed with the Webtop
           and the bundled packages (build-bundled-packages.mjs),
           docker-build.sh / docker-build.ps1 wrappers around `docker buildx`,
           zip-build.sh / zip-build.ps1 for the ZIP distribution
build/     build output, never committed: build/seed, build/docker, build/zip
```

## Building from source

The published image is produced from this repository. If you want to build it
yourself (custom bundles, private fork, etc.), see
[`docker/README.md`](docker/README.md) for the full build pipeline:

1. Produce a `felix-dist/` directory at the repo root (Felix runtime + the
   bundles compiled from `bundles/`).
2. Build the Webtop (`cd webtop && npm run build:prod`) and run
   `./scripts/assemble-seed.sh` (or the PowerShell equivalent) to assemble
   the seed in `build/seed/` from the sources in `docker/seed/`, the
   Webtop and the bundled packages built from it (Node.js runs the package
   build).
3. Run `./scripts/docker-build.sh -v <version>` (or the PowerShell
   equivalent) to produce a `mintjams/cms:<version>` image.

The Webtop's build targets are the `build:*` scripts of
[`webtop/package.json`](webtop/package.json) (one per app, each with a `:prod`
variant); each server bundle's build lives in its own metadata.

---

## License

MIT. See [`LICENSE`](LICENSE) for the project and
[`docker/THIRD_PARTY_LICENSES.md`](docker/THIRD_PARTY_LICENSES.md) for the
inventory of third-party software shipped inside the container image.

## Links

- Docker Hub: <https://hub.docker.com/r/mintjams/cms>
- Source: <https://github.com/mintjamsinc/cms0>
- Vendor: <https://www.mintjams.jp/>

## Trademarks

All trademarks are the property of their respective owners.

---

Built with ❤️ by [MintJams Inc.](https://www.mintjams.jp/)
