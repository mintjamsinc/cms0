# Packages — installing applications into a workspace

A **package** is a ZIP file that carries an application or an extension for
cms0: the files to place in a workspace and the provisioning to apply. An
administrator obtains it from its provider and installs it from the Webtop
**Tasks** app; the platform reads it, runs a set of checks, shows what
installing it would do, and installs it when the administrator confirms.
Installing a newer package of the same id upgrades the installation and
removes what the previous version placed and the new one no longer ships.

The platform does not verify a signature on a package and keeps no trust
store. Who to obtain a package from is the administrator's decision, made
when downloading it; the installer unpacks and places what it is given. For
the same reason an installation always starts with an administrator's
action — there is no scheduled or background path that fetches and applies
packages.

Two routes lead to the same installer. The Tasks app route described here
ships with cms0. A vendor's **portal app**, installed once by hand and then
used to browse, download and install that vendor's packages, is a separate
project; it hands the installer the same package file and gets the same
inspection and installation (see
[One installer, two routes](#one-installer-two-routes)).

## Package format (version 1)

```
jp.example.blog-1.2.0.zip
├── package.yml                       the manifest (required, at the root)
├── LICENSE.md                        the license text (optional, at the root)
├── deploy/                           files mirrored into the workspace
│   └── usr/share/webtop/apps/blog/   → /usr/share/webtop/apps/blog/
│       ├── app.yml
│       └── ...
│   └── usr/local/classes/blog/       → /usr/local/classes/blog/  (hot-deployed)
│   └── etc/graphql/blog/             → /etc/graphql/blog/  (schema, resolvers, tools.yml)
├── provisioning/                     descriptors applied at installation
│   └── blog.yml                      (the schema of documents/cms-provisioning.md)
└── images/                           the images the manifest names (optional)
    ├── icon.svg
    └── thumbnail.png
```

The layout under `deploy/` is the layout of the repository: an entry
`deploy/usr/share/webtop/apps/blog/app.yml` becomes the file
`/usr/share/webtop/apps/blog/app.yml` in the workspace. This is the same
layout as the image seed (`docker/seed/assets/*/deploy/`) and the
workspace's own `etc/jcr/deploy/`, so an application authored for either is
packaged by zipping its `deploy/` and `provisioning/` folders together with
a manifest. Nothing else may be in the ZIP; directory entries are ignored.

**License text.** `LICENSE.md` at the root of the ZIP is the text a reader
opens to see under which terms the package is distributed: the package's
own license first, then, for each piece of third-party software the package
ships, its name, copyright, license, where its source is, and the full text
of its license. It is one UTF-8 Markdown file of at most 1 MiB, in English.
It is not placed in the workspace: the installer keeps it in the
installation record, and a portal shows it from there or from its catalog.
The name is fixed (a `LICENSE` without the extension is refused as
`layout.unexpected`). `LICENSE.md` was added in 0.4.0; a package that ships
it states `requires.platform: ">=0.4.0"`, since an older platform refuses
the entry as `layout.unexpected`. The manifest's `license` stays the short
form a list shows (an SPDX identifier or a short text).

Files are written with the MIME type the repository derives from the file
name. Whatever the repository does with a file at that path — hot-deploying
classes under `/usr/local/classes`, deploying processes under
`/etc/bpm/processes`, serving a Webtop app under `/usr/share/webtop/apps` —
happens for a file a package places, exactly as for a file deployed any other
way.

### The manifest — `package.yml`

```yaml
format: cms-package
formatVersion: 1
id: jp.example.blog              # reverse-DNS, lower case: letters, digits, dots, dashes
version: 1.2.0                   # semantic version; a pre-release such as 1.2.0-beta.1 is allowed
title: Example Blog
description: Posts and pages for the public site.
vendor:
  name: Example Inc.
  url: https://www.example.jp/
homepage: https://www.example.jp/blog/   # optional, an http(s) URL
license: MIT                     # optional, an SPDX identifier or a short text
category: site                   # optional, one slug
tags: [blog, pages]              # optional, slugs (20 at most)
images:                          # optional, entries under images/ of the package
  icon: images/icon.svg
  thumbnail: images/thumbnail.png
  main: images/main.png
  screenshots:
    - path: images/editor.png
      caption: Writing a post
    - images/list.png            # a bare name is a screenshot without caption
locales:                         # optional, per language tag: title, description, images
  ja:
    title: サンプルブログ
    description: 公開サイトの投稿とページ。
    images:
      main: images/main.ja.png
requires:
  platform: ">=0.1.30"           # the running cms0 (optional)
  workspace: system              # only the system workspace takes the package (optional)
  packages:                      # other packages that must be installed (optional)
    jp.example.commons: ">=1.0 <2"
```

`format`, `formatVersion`, `id`, `version` and `title` are required; the
rest is optional. The manifest is kept verbatim in the installation record.
Fields may be added to the format later as optional fields; a required field
is never added to version 1, so every package written against it keeps
installing. (`homepage`, `license`, `category`, `tags`, `images` and
`locales`, and the `images/` folder, were added in 0.1.41-beta; a package
that uses them should state `requires.platform: ">=0.1.41-beta"`, since an
older platform refuses the folder as `layout.unexpected`. The pre-release
is named because it precedes its release: `>=0.1.41` would reject
`0.1.41-beta`.)

**Texts in several languages.** `title` and `description` are the texts a
reader sees when nothing better is known: write them in the language most
of your readers share. `locales` holds, per language tag (`ja`, `en`,
`en-US`, …), a block of the same keys that **overrides** them for readers
of that language. A reader's locale is matched as a whole and then with its
last subtags dropped (`ja-JP` → `ja`); what the block does not give stays
as the top level has it. A block may override `title`, `description` and
`images` only; everything else is the same in every language. The Tasks
app's forms resolve the texts in the reader's language and follow a change
of the preference; `Query.installedPackages(locale:)` resolves them on the
server for a caller that lists once.

**Images.** The files under `images/` are not placed in the workspace; they
are what the installer and a portal show *about* the package. The manifest
assigns them to roles: `icon` (square, for lists and menus), `thumbnail`
(the card of a grid), `main` (the main image of a confirmation or details
page) and `screenshots` (each a name, or `path` with a `caption`). An
image is a `.png`, `.jpg`, `.jpeg`, `.gif`, `.webp` or `.svg` of at most
2 MiB; at most 10 screenshots. A locale block overrides images per role
(its `main` replaces the main image, the others stay), and `screenshots`
as a whole list — for screenshots of a UI in that language, say. An image
under `images/` that no role names is reported as a warning. Where the
images are shown from before and after the installation is under
[Installation records](#installation-records--etcpackagesid).

**Category and tags.** `category` is one slug (lower-case letters, digits
and dashes, 32 characters at most) and `tags` a list of such slugs. cms0
keeps no vocabulary: a portal groups and filters by them, and translates
the labels it shows for them. Suggested categories for a catalog: `site`,
`business`, `communication`, `integration`, `tool`, `game`, `template`.

**Version constraints** (`requires.platform`, `requires.packages`) are terms
separated by spaces or commas, each an operator and a version: `>=1.2`,
`>=1.2 <2`, `!=1.3.0`, or a bare version meaning that version exactly. `*`
or an empty constraint accepts every version. Versions compare as semantic
versions: a missing component is zero, a pre-release precedes its release,
and a build suffix (`+…`) is ignored.

**A package for the system workspace only** states
`requires.workspace: system`. It is for what serves the whole instance and
must exist once — a local service every node runs, say — where a copy in
each workspace would be a second one. Every other workspace refuses the
package (`workspace.systemOnly`), an update or a reinstallation included;
`system` is the only value there is. A package without the key goes into
any workspace, the `system` workspace among them. The key was added in
0.4.0: an older platform does not know it and would install the package
anywhere, so a package that states it should also state
`requires.platform: ">=0.4.0"`.

### What belongs in a package, and what does not

An upgrade **replaces** the files of the previous version and **removes**
those the new package does not ship. A file a user is meant to edit after
installation therefore does not belong in `deploy/`: it would be overwritten
or removed by the next upgrade. Create such files through a provisioning
descriptor instead — provisioning only creates what is missing, so an
existing, edited file is left alone.

| Content | Where | On upgrade |
| --- | --- | --- |
| The application itself (UI, scripts, routes, processes, classes) | `deploy/` | replaced; files no longer shipped are removed |
| Folders, ACLs, service accounts, namespaces, settings a user edits | `provisioning/` | re-applied; existing items are kept as they are |

An app of a package can also bring things the platform takes up from its
`app.yml`. The installer has no step for them: placing the app is what
installs them, and removing it is what takes them away.

| Declared under `extensions` | What it adds | Documented in |
| --- | --- | --- |
| `content-browser` | extensions of the Content Browser, turned on by a folder's `.extensions.yml` (a provisioning descriptor can add the item there) | [webtop-content-browser.md](webtop-content-browser.md) |
| `content-browser-menu` | items in the context menu of the Content Browser, in every folder | [webtop-content-browser.md](webtop-content-browser.md) |
| `content-browser-column` | a column of states in the list of the Content Browser, in every folder; shown while a row has a state | [webtop-content-browser.md](webtop-content-browser.md) |
| `desktop-icon-menu` | items in the context menu of the icons on the Webtop's desktop | [webtop-content-browser.md](webtop-content-browser.md) |
| `text-editor` | ways to open files that are not text in the Text Editor | [webtop-text-editor.md](webtop-text-editor.md) |
| `dashboard` | sections and cards of the Dashboard, with their providers | [webtop-dashboard.md](webtop-dashboard.md) |
| `new-file` | file types of *New File*, in the Content Browser and on the desktop, with the content a new file starts with | [webtop-content-browser.md](webtop-content-browser.md) |
| `desktop` | handlers of desktop sessions: a desktop app on the user's computer reads and saves a file through `/bin/desktop.cgi` | [desktop-apps.md](desktop-apps.md) |

The classes these name are sources of the workspace (`/usr/local/classes`),
shipped in `deploy/` like every other class of the package. An item a
provisioning descriptor added to a `.extensions.yml` stays when the package
is uninstalled: it names an extension no app declares any more, and is
ignored.

## Installation

### What the installer does

1. **Reads** the package once: the manifest, the provisioning descriptors,
   and the name and size of every entry. The ZIP is streamed from the
   repository and never unpacked to disk, so a package's size is bounded by
   the repository, not by the node's temporary directory.
2. **Checks** it (next section). An error finding refuses the package; a
   warning is shown and the installation may go on.
3. Under the cluster lease that content deployment also takes
   (`content-deployment`), so an installation never overlaps a deployment:
   - applies the **provisioning** descriptors (idempotent, as at boot);
   - **places** every file under `deploy/`, streaming it from the ZIP and
     digesting it on the way;
   - **removes** the files of the previous version the package no longer
     ships, and the folders that leaves empty;
   - writes the **installation record**;
   - **commits** all of that in one transaction.

The order is *place, remove, record*. A run that stops halfway leaves old
and new files side by side rather than a workspace without the package, and
running it again converges. A failure rolls the transaction back, so the
previous version stays as it was; the provisioning that already ran is
idempotent and harmless.

### Installation records — `/etc/packages/<id>/`

| File | Content |
| --- | --- |
| `package.yml` | the manifest as it was in the package |
| `MANIFEST` | every file placed, as `sha256  /path` lines (the `sha256sum` format the image seed also records) |
| `install.yml` | `version`, `installedAt`, `installedBy`, `previousVersion`, `source` (the package file name), and `silent: true` for a silent installation (the [bundled packages](#bundled-packages)) |
| `images/` | the images the manifest names, at their name under `images/` of the package (`images/icon.svg` → `images/icon.svg`); absent when the package names none |
| `LICENSE.md` | the package's license text, as it was in the package; absent when the package ships none |

The record is what makes an upgrade exact and what answers "what is
installed in this workspace". `/etc/packages` is writable by administrators
only.

The images are repository files, so a page shows them through the
download servlet with the reader's own access:
`/bin/download.cgi/<workspace>/etc/packages/<id>/images/icon.svg`. An
upgrade replaces the folder with the new package's images. **Before** the
installation, the inspection (`PackageAPI.inspect`, which backs
`Query.packageInspection`) takes the images out of a staged package into
the folder `images` beside it (`/var/lib/packages/incoming/<id>/images/`)
and answers its path as `imagesPath`, so the confirmation can show them;
discarding the package removes them with it.

The license text is served the same way:
`/bin/download.cgi/<workspace>/etc/packages/<id>/LICENSE.md`. An upgrade
replaces it with the new package's, and removes it when the new package
ships none.

### First installation, upgrade, reinstallation

| Installed version | Package version | Action |
| --- | --- | --- |
| none | any | **install** |
| older | newer | **upgrade**: files placed, files no longer shipped removed |
| same | same | **reinstall**: every file written again, nothing removed |
| newer | older | **refused** (`version.downgrade`) |

A downgrade is refused because the record of the installed version describes
files the older package knows nothing about. To go back, uninstall the
package first (see [Uninstalling](#uninstalling)).

### Installation is per workspace

Every workspace installs its own packages: the Tasks app of a workspace
installs into that workspace, and the records live in that workspace. A
package that states `requires.workspace: system` is the exception: it is
installed once, into the `system` workspace, and the Tasks app of any other
workspace refuses it and says to switch to the `system` workspace. The
Webtop of each workspace lists the apps under its own
`/usr/share/webtop/apps`, so an app installed into one workspace appears
there only. It appears without a reload: the Webtop watches that folder
(the `nodeChanged` subscription) and reads the list again about a second
after the installer's last write, then tells the user with a notice that
the app is available, was updated or was removed — unless a silent
installation placed it ([Bundled packages](#bundled-packages)). The list
is read from the search index, which follows the commits, so an app can be
listed some seconds after its files are in place; the `pending` field of
`Query.apps` counts the apps not listed yet. Windows already open
are left alone — an upgraded app runs its new version from its next
launch. A removed app's window stays open, but its files are gone, so
whatever it still requests from the server (scripts such as Groovy files
beside the app, GraphQL resolvers, routes, and assets it loads later)
fails; the notice asks the user to close it. Provisioned identity (users, groups, roles) is shared by all
workspaces through the `system` workspace, as for every provisioning
descriptor: a package installed into several workspaces has **one** set of
accounts, created by the first installation and reused by the others. This
is by design. The code of an application names its service accounts (a
`runAs` in a process or a route is a fixed name), and one account per role
across the instance is what keeps the accounts of an installation few,
known and reviewable; a set per workspace would multiply accounts that can
never be removed and that nobody watches. Workspaces separate content and
its access control, not the accounts the applications run as. Where the
accounts themselves must be separate, run a separate cms0 instance: that
boundary is complete, and it is the one everybody understands.

### Installing over an application deployed by hand

An application that was put into the workspace before it was packaged, by
upload or through the workspace's `etc/jcr/deploy/` folder, has no
installation record. Installing its package over it works: a file the
package ships is written over the file at that path (the result counts it
as replaced), and from then on the record describes the installation. What
the installer does not know about, it does not touch: **a file the earlier
deployment placed and the package does not ship stays**, because no record
names it. That matters when the file is something that runs — an EIP route,
a BPMN process, a class — since it keeps running against the new version.

Before the first installation, or right after it:

1. List the places the application writes to (its README names them; for
   a package, every folder under `deploy/`).
2. Remove what is there and is not in the package. After the installation
   the record `/etc/packages/<id>/MANIFEST` is the list to compare with:
   a file in one of those places that the record does not name is a
   leftover. Leave the application's configuration and data alone — they
   are outside the package by design ([What belongs in a package](#what-belongs-in-a-package-and-what-does-not)).
3. If the workspace's `etc/jcr/deploy/` or `etc/jcr/provisioning/` on the
   file system still holds a copy of the application, remove it. The
   deployment at boot writes a file whose modification time is newer than
   the repository's, so a copy touched later would overwrite what the
   package placed; the descriptor copy is harmless but applies twice.

The cleanest order is to remove first and install second: the record then
describes exactly what is in the workspace.

## Checks

A package goes through every check in order; all of them run even after one
reported an error, so one inspection lists every problem. Each finding has
a stable code (shown here), a severity, an English message, and where
applicable the package entry or repository path it is about. The confirm
form translates known codes and falls back to the message.

| Check | Finding codes | What it refuses |
| --- | --- | --- |
| Manifest | `manifest.missing`, `manifest.invalid`, `manifest.format`, `manifest.formatVersion`, `manifest.id`, `manifest.version`, `manifest.title`, `manifest.vendor`, `manifest.homepage`, `manifest.category`, `manifest.tags`, `manifest.locales`, `manifest.requires`, `manifest.requires.platform`, `manifest.requires.workspace`, `manifest.requires.packages` | a missing or malformed manifest: a home page that is not an http(s) URL, a category or tag that is not a slug, a locale key that is not a language tag or a block that is not a mapping, a `requires.workspace` other than `system` |
| Layout | `layout.path`, `layout.duplicate`, `layout.unexpected`, `layout.provisioning`, `layout.image`, `layout.license`, `layout.empty` | entries outside `package.yml` / `LICENSE.md` / `deploy/` / `provisioning/` / `images/`, a `LICENSE.md` larger than 1 MiB, `..` segments, one path placed twice, descriptors not directly under `provisioning/`, a file under `images/` that is not an image, a package with nothing to install |
| Platform | `platform.incompatible`; warning `platform.unknown` | a `requires.platform` the running platform does not meet; when the platform does not know its version (outside the container image) the requirement is not checked and a warning says so |
| Workspace | `workspace.systemOnly` | a package that states `requires.workspace: system`, in any workspace but `system`. Switch to the `system` workspace and install it there |
| Dependencies | `dependency.missing`, `dependency.version`, `dependency.self` | a required package that is not installed, or installed in a version the constraint rejects. Nothing is resolved or fetched: install the dependency first |
| Version | `version.downgrade`; warning `version.installedUnknown` | an older version than the installed one |
| Paths | `path.reserved`, `path.bundled`, `path.owned` | files under the areas the platform keeps for itself (`/etc/packages`, `/var/lib/packages`, `/var/lib/provisioning`, `/var/seed`, `/var/jobs`, `/home`, `/jcr:system`), over a file the bundled assets of the image own (the applied seed manifest), or over a file another installed package owns |
| Provisioning | `provisioning.invalid`, `provisioning.userPassword`, `provisioning.reservedPath`; warnings `provisioning.empty`, `provisioning.unknownSection` | descriptors that are not mappings of the known sections, entries missing what the provisioner insists on (an id, a password for a non-service user, an absolute node path), nodes under a reserved area |
| Images | `images.invalid`, `images.path`, `images.missing`, `images.size`, `images.screenshots`; warning `images.unused` | an `images` (of the manifest or of a locale block) that is not a mapping of the roles, a role that does not name an image under `images/`, an image the package does not hold, one larger than 2 MiB, more than 10 screenshots; an image no role names is carried for nothing |

Two more codes come from reading the package itself: `package.missing`
(no file at the path) and `package.unreadable` (not a ZIP). A check that
fails on its own becomes `check.failed`, so a broken check can never let a
package through.

### Adding a check

Implement `org.mintjams.rt.cms.internal.pkg.PackageCheck` and list it in
`PackageChecks.defaults()`. A check receives an `InspectionContext` — the
package (`getContents()`, `getManifest()`), the workspace session, the
installed package of the same id, the installation records, the platform
version, the paths the seed owns and the paths other packages own — and adds
`Finding`s. It adds nothing when it lacks what it needs (for example no
manifest), and it never throws for a problem in the package. Give new codes
a text in `etc/i18n/packages-forms.*.json` under
`form.system.packages.finding.<code>`.

## Installing from the Tasks app

1. Open the **Tasks** app of the workspace and switch to **Start a process**.
2. Select **Install Package**. Choose the package file (.zip) and continue.
   The form uploads the file to the staging area
   (`/var/lib/packages/incoming/<id>/<file>`), reads and checks it
   (`Query.packageInspection`), and shows the package title and version,
   the workspace (and that the package is for the `system` workspace only,
   when it is), whether this is a new installation, an update or a
   reinstallation, the description, provider, home page, category, tags
   and license from the manifest, the package's icon, main image and
   screenshots (in the reader's language where the manifest has them),
   the checks' findings, and under *Details* the files it places, the
   files an update removes, the provisioning descriptors it applies and
   the file's SHA-256. The button is shown to administrators
   only; the server enforces the role again at every step.
3. **Install** (or **Update** / **Reinstall**) starts the process: starting
   it is the decision. **Cancel**, or **Choose another file** for a package
   with an error finding, removes the upload and goes back to choosing a
   file. Closing the form without deciding removes the upload too (best
   effort; nothing else owns it yet).
4. A **Package Installation Progress** task appears in your task list. Its
   form follows the installation live (`jobProgress`): the phase, the files
   placed and removed against the total, and the file being written. **Abort**
   stops it before the commit and rolls it back. When it ends, the form shows
   what was done — files created, replaced and removed, descriptors applied
   — or the error. **Try again** runs a failed or aborted installation again;
   **Complete task** ends the process.

The uploaded package is removed from the staging area when the progress task
is completed, whatever the outcome; until then **Try again** installs it
again.

```
Start form ──▶ Dispatch ──▶ Progress (user task) ──▶ close ──▶ Discard ──▶ ●
 (upload,          │   ▲                 │
  inspect,         │   └──── rerun ──────┘
  decide)          └── unauthorized ──▶ ●
```

The dispatch service task only queues the installation as a background job
(`PackageAPI.requestInstall`) and returns, as the search index rebuild does.
The job runs on the node that queued it, inspects the package again, refuses
it when a check now reports an error **or when its SHA-256 is no longer the
one the start form showed** (the process carries it as `packageSha256`), and
installs. Its phases are `waiting` (for the content-deployment lease a
deployment or another installation holds), `inspecting`, `provisioning`,
`placing`, `removing` and `committing`; `itemsTotal` counts the files placed
plus the files an update removes. Progress and the result (`resultDetail`,
the `InstallResult` as JSON) live on the job record under `/var/jobs`, never
in process variables, which would emit engine history on every write; the
process carries only the start form's inputs and `jobId`. A node restart
during the job leaves it failed (nothing committed); **Try again** runs it
anew.

Files: `etc/bpm/processes/system/packages/package-install.bpmn`, the
scripts under `etc/bpm/scripts/system/packages/` (`dispatch.groovy`,
`discard.groovy`), the forms under `etc/bpm/forms/system/packages/`
(`start.html`, and `progress.html`, which both processes share), the texts
in `etc/i18n/packages-forms.{en,ja}.json`, and `provisioning/packages.yml`.
They are seed assets for every workspace. The job is
`org.mintjams.rt.cms.internal.job.pkg.PackageJob`.

### Authorization

- The start form shows its button to administrators only; that is display
  control.
- Each service task runs as `package-service-user` (`runAs`), a service
  account that only needs to read the scripts. Every script validates the
  process **initiator**'s administrator role and throws the
  `packages.install.unauthorized` BPMN error otherwise, which ends the
  process without queuing anything.
- `Query.packageInspection` and `Query.packageUninstallInspection` go through
  `PackageAPI` for the caller, so a caller without the administrator role
  gets an error.
- `PackageAPI` checks the administrator role once more for the user it acts
  for, then does the work (and the job does the installation) in a service
  session carrying that user's id. The files placed and the installation
  record therefore name the administrator who installed, while the script's
  own account can do nothing of the sort.
- `abortPackageJob` is allowed to the user the job runs for and to
  administrators, like every job abort.
- The staging area `/var/lib/packages` is closed to everyone but
  administrators (an explicit deny, since the root of a workspace grants
  everyone read). `/etc/packages` is writable by administrators only.

## Uninstalling

Uninstalling removes what a package placed, using its record: every file the
`MANIFEST` lists, the folders that leaves empty, and the record itself.
Several packages are uninstalled together, in one transaction, in
dependents-first order (a package before the packages it requires), so no
record ever names a dependency that is already gone.

What stays:

- **Provisioned identity, ACLs and namespaces.** Users, groups and roles are
  shared by every workspace through the `system` workspace, and an ACL or a
  namespace cannot be told apart from one set by hand; none of them is
  touched.
- **Anything the package did not place itself**: the data an application
  wrote, the files its provisioning created. The package format has no
  declaration of such data yet, so nothing of it is removed.
- **A file the image has since taken over.** When a path the package placed
  is now in the applied seed manifest, it belongs to the platform and is left
  in place (reported as a warning).

A local service the package declared (`/etc/graphql/<app>/local-services.yml`)
goes with its file: every node stops it and removes its own copy of the
service's files ([local-services.md](local-services.md)). The
administrator's settings for it (`/etc/<app>/local-services.yml`) stay.

### Uninstall checks

The same shape as the installation checks: every check runs, an error refuses
the selection, and a new check is added to `UninstallChecks.defaults()` by
implementing `UninstallCheck`. A finding about one package carries that
package's id as its path.

| Check | Finding codes | What it refuses or reports |
| --- | --- | --- |
| Selection | `uninstall.nothingSelected`, `uninstall.notInstalled` | an empty selection; an id that is not installed |
| Bundled | `uninstall.bundled` | a package the running image bundles for the workspace (its seed's `packages/PACKAGES`, see [Bundled packages](#bundled-packages)): it comes with the platform and can be updated but not uninstalled. Once an image no longer bundles it, it can be |
| Required by | `uninstall.requiredBy` | a package that another installed package **outside the selection** requires. Dependents selected along with it are fine: the selection is removed as one |
| Recorded files | warnings `uninstall.noFiles`, `uninstall.bundledPath`, `uninstall.missingFiles` | a record without files (only the record is removed); a file now owned by the platform (left in place); files already gone (skipped) |

### Uninstalling from the Tasks app

1. Open the **Tasks** app of the workspace and switch to **Start a process**.
2. Select **Uninstall Packages**. The form lists the installed packages with
   their version, installation date and the packages that require them.
   A package that comes with the platform (`bundled`) has no checkbox.
   Select one or more: each change of the selection is checked
   (`Query.packageUninstallInspection`) and the form shows the checks'
   findings and, under *Details*, the files each package removes. The
   button is shown to administrators only; the server enforces the role
   again at every step.
3. **Uninstall** starts the process: starting it is the decision. It is
   enabled only when the check of exactly the current selection found no
   error. Leaving the form starts nothing.
4. A **Package Uninstallation Progress** task appears in your task list. Its
   form (the same `progress.html` as the installation's) follows the
   uninstallation live: the phase, the files removed against the total, the
   file being removed. **Abort** stops it before the commit and rolls it
   back. When it ends, the form shows, per package, the files removed, the
   files that were already gone and the files left to the platform — or the
   error. **Try again** runs a failed or aborted uninstallation again;
   **Complete task** ends the process.

```
Start form ──▶ Dispatch ──▶ Progress (user task) ──▶ close ──▶ ●
 (select,          │   ▲                 │
  check,           │   └──── rerun ──────┘
  decide)          └── unauthorized ──▶ ●
```

The dispatch queues the uninstallation as a background job
(`PackageAPI.requestUninstall`), which checks the selection again and
removes the packages together. Its phases are `waiting`, `inspecting`,
`removing` and `committing`; `itemsTotal` counts the recorded files of the
selected packages; `resultDetail` is the `UninstallResult` as JSON.

Files: `package-uninstall.bpmn`, `uninstall-dispatch.groovy`,
`uninstall-start.html` and the shared `progress.html`, in the same folders as
the installation process. The start form lists the packages through the
GraphQL query below.

### `Query.installedPackages`

```graphql
query {
  installedPackages(locale: "ja") {
    id title version installedAt installedBy previousVersion sourceFileName
    fileCount
    requires { id constraint }
    requiredBy
    bundled
    description vendor { name url } homepage license category tags
    images { icon thumbnail main screenshots { path caption } }
    imagesPath
    licensePath
    manifest
  }
}
```

The installation records of the workspace, sorted by id, read as the caller.
`requires` comes from each package's recorded manifest; `requiredBy` lists
the installed packages that require it. `bundled` is true for a package the
running image bundles for the workspace: every start installs and upgrades
it, and it cannot be uninstalled (`uninstall.bundled`). A page that offers
uninstallation leaves such a package out. With a `locale`, `title`,
`description` and `images` are those the manifest gives for that language
(see [Texts in several languages](#the-manifest--packageyml)); without one
they are the manifest's own. `images` are repository paths under
`imagesPath` (the record's `images/` folder, null when the package shipped
none), to be served through `/bin/download.cgi/<workspace><path>`.
`licensePath` is the record's `LICENSE.md` (null when the package shipped
none), served the same way.
`manifest` is the whole recorded manifest as JSON, locale blocks included,
for a page that resolves the language itself. A portal app lists installed
packages through the same query.

### Inspection and job operations

```graphql
query { packageInspection(path: "/var/lib/packages/incoming/<id>/<file>.zip") }
query { packageUninstallInspection(ids: ["com.example.app"]) }
query { jobProgress(jobId: "<jobId>") { status phase itemsTotal itemsProcessed currentPath errorMessage resultDetail } }
mutation { abortPackageJob(input: { jobId: "<jobId>" }) { jobId status } }
```

`packageInspection` and `packageUninstallInspection` return
`PackageAPI.inspect` / `PackageAPI.inspectUninstall` (below) as JSON, for
administrators only; the start forms show their confirmation from them.
`jobProgress` (also as a subscription) follows a package job, and
`abortPackageJob` stops one before its commit.

## One installer, two routes

Every route uses the same installer, so every installation is inspected by
the same checks and recorded in the same place, and "what is installed in
this workspace" has one answer.

**From a script** (BPMN service tasks, EIP routes), `PackageAPI` is in the
binding:

| Method | Returns |
| --- | --- |
| `PackageAPI.inspect(path, userId)` | the inspection as plain data: `ok`, `action` (`install` / `upgrade` / `reinstall` / null), `manifest` (with `images` as entry names, `locales` and `requires` with `platform`, `workspace` and `packages`), `installedVersion`, `platformVersion`, `sha256` (of the package file), `findings[]` (`severity`, `code`, `message`, `path`), `fileCount`, `totalSize`, `deployPaths[]`, `removedPaths[]`, `provisioning[]`, `imagesPath` (the folder beside a staged package the images were taken out into, null when it names none) |
| `PackageAPI.install(path, userId)` | the result: `action`, `id`, `title`, `version`, `previousVersion`, `created`, `updated`, `removed`, `provisioningDescriptors`, `durationMillis`; throws when a check reports an error |
| `PackageAPI.requestInstall(path, userId, sha256)` | queues the installation as a background job on this node and returns its `jobId` at once; the job refuses a file whose SHA-256 differs from `sha256` (null or empty skips that check); progress and result through `jobProgress(jobId)` |
| `PackageAPI.discard(path, userId)` | removes a staged package (under `/var/lib/packages/incoming` only) and the images taken out beside it |
| `PackageAPI.inspectUninstall(ids, userId)` | the inspection as plain data: `ok`, `packages[]` (each record plus `requiredBy[]` and `files[]`), `order[]`, `fileCount`, `findings[]`; `ids` is a collection, an array or one comma-separated string |
| `PackageAPI.uninstall(ids, userId)` | the result: `packages[]` (`id`, `title`, `version`, `removed`, `missing`, `kept`), the totals, `durationMillis`; throws when a check reports an error |
| `PackageAPI.requestUninstall(ids, userId)` | queues the uninstallation as a background job on this node and returns its `jobId` at once |
| `PackageAPI.listInstalled()`, `PackageAPI.getInstalled(id)` | the installation records as plain data (the shape of `Query.installedPackages`); `listInstalled(locale)` and `getInstalled(id, locale)` give the texts and images of that language |
| `PackageAPI.getStagingRoot()`, `PackageAPI.getPlatformVersion()` | the staging area; the running version, or null when unknown |

`userId` is the administrator the call acts for; a user without the
administrator role is refused.

**From Java** (the GraphQL resolvers a portal app will call),
`org.mintjams.rt.cms.internal.pkg.PackageInstaller` on a privileged
`org.mintjams.script.resource.Session` of the target workspace offers the
same `inspect(path)`, `install(path, installedBy)`, `discard(path)`,
`inspectUninstall(ids)` and `uninstall(ids, uninstalledBy)`; the
installation and uninstallation also take a `PackageInstaller.Monitor` that
follows the phases and files and may stop the work before the commit
(`PackageJob` is the monitor the Tasks routes use). `PackageRecords` reads
the records, and `Query.installedPackages` already lists them. A portal app
uploads or fetches the package into the staging area, shows its own
confirmation from `Query.packageInspection`, and has the installation
queued the same way (`PackageAPI.requestInstall`, then `jobProgress`).

## Bundled packages

Every app of the Webtop comes with MintJams CMS as a package of its own, one
per app, each with its own version, so that each is updated by itself and a
change of the Webtop alone changes none of them. The Webtop itself (the
shell, the runtime, `ui/`, `components/`) is not a package; it comes with the
image's assets.

Some of the packages are also offered in a catalog, from which an
installation of an older image can take a newer version:

| Folder | Package | Webtop apps |
| --- | --- | --- |
| `packages/mail/` | `jp.mintjams.mail` | `mail` |
| `packages/reversi/` | `jp.mintjams.games.reversi` | `reversi` |
| `packages/minesweeper/` | `jp.mintjams.games.minesweeper` | `minesweeper` |
| `packages/numberplace/` | `jp.mintjams.games.numberplace` | `numberplace` |
| `packages/memo/` | `jp.mintjams.memo` | `memo` |
| `packages/sheet/` | `jp.mintjams.sheet` | `sheet` |
| `packages/text-editor/` | `jp.mintjams.text-editor` | `text-editor`, `text-editor-preview` |
| `packages/pdf-viewer/` | `jp.mintjams.pdf-viewer` | `pdf-viewer` |
| `packages/radio/` | `jp.mintjams.radio` | `radio` |
| `packages/sticky-notes/` | `jp.mintjams.sticky-notes` | `sticky-notes` |

The others are the platform's own apps. They come with the image only and
are updated with it (`"catalog": false` in `bundled.json`):

| Folder | Package | Webtop apps |
| --- | --- | --- |
| `packages/content-browser/` | `jp.mintjams.content-browser` | `content-browser` |
| `packages/tasks/` | `jp.mintjams.tasks` | `tasks` |
| `packages/preferences/` | `jp.mintjams.preferences` | `preferences` |
| `packages/chat/` | `jp.mintjams.chat` | `chat` |
| `packages/dashboard/` | `jp.mintjams.dashboard` | `dashboard` |
| `packages/identity-manager/` | `jp.mintjams.identity-manager` | `identity-manager` |
| `packages/workspace-manager/` | `jp.mintjams.workspace-manager` | `workspace-manager` (the `system` workspace only) |
| `packages/bpm-console/` | `jp.mintjams.bpm-console` | `bpm-console` |
| `packages/bpmn-modeler/` | `jp.mintjams.bpmn-modeler` | `bpmn-modeler` |
| `packages/eip-console/` | `jp.mintjams.eip-console` | `eip-console` |
| `packages/eip-modeler/` | `jp.mintjams.eip-modeler` | `eip-modeler` |
| `packages/osgi-console/` | `jp.mintjams.osgi-console` | `osgi-console` |
| `packages/schema-manager/` | `jp.mintjams.schema-manager` | `schema-manager` |

These packages carry the app only. Their server side stays part of the
platform: what is Java (the file, BPM, identity, workspace and other APIs),
the Dashboard's cards, which other packages add to, and Chat's server side,
which the Webtop itself uses (the Inspector's Conversation tab, a memo's
conversation block, the games' invitations).

The image carries them in its seed: `scripts/assemble-seed.sh` builds them
from the same Webtop as the rest of the seed into `packages/`, with their
list `PACKAGES`, and leaves their apps out of the seed's assets. Every start
installs or upgrades them in every workspace (and removes a package an
earlier image bundled and this one does not; see
[`docker/README.md`](../docker/README.md#bundled-assets-and-configuration),
"Bundled packages"). They can be updated like any package, from the portal
say, but not uninstalled.

The start installs them **silently** (`silent: true` in the record, `silent`
on each of their apps in `Query.apps`): nobody asked for them, so the Webtop
does not tell its users that their apps arrived, were updated or went. A
package installed from the Tasks app or the portal, a newer version of a
bundled one included, is announced as usual. At the first start of a new
image the bundled apps are listed only once the search index has caught up
with them (tens of seconds after a fresh installation); meanwhile the Webtop
keeps its boot screen up and says it is getting the apps ready, for two
minutes at most, so that nobody sees a desktop without its apps.

### Where a bundled package comes from

| Source | What it gives |
| --- | --- |
| `packages/bundled.json` | the bundled packages: each one's folder under `packages/`, the Webtop apps it carries, and optionally `workspaces` (`"system"`: that workspace only; every workspace when not given) and `catalog` (`false`: not offered in a catalog) |
| `packages/<app>/package.yml` | the manifest |
| `packages/<app>/deploy/`, `provisioning/` | the server side (GraphQL, classes, EIP routes, descriptors), laid out as in any package |
| `packages/<app>/images/` | optional; without it the package's icon is the first app's `assets/icons/icon.svg` |
| `webtop/node_modules/` | the license texts of the third-party software in the apps (see [License text](#license-text)) |
| `webtop/dist/webtop/apps/<app>/` | the app, from a production build of the Webtop, under `deploy/usr/share/webtop/apps/<app>/` |
| `packages/released.json` | the contents of every version released |

### Building

```console
$ cd webtop && npm run build:prod && cd ..
$ node scripts/build-bundled-packages.mjs              # every bundled package
$ node scripts/build-bundled-packages.mjs mail sheet   # the packages in these folders
```

The ZIPs are written to `build/packages/<id>-<version>.zip` (`--out` names
another folder, `--webtop-dist` another Webtop build). The same contents
always make the same ZIP: entries in path order, no folder entries, one
fixed timestamp. Each line of the output names the package, its version, the
first characters of its contents digest and whether that version was
released. When every package of `bundled.json` has its ZIP in the output
folder, the build also writes `PACKAGES` there, the list the image carries
beside the ZIPs: `<id> <version> <sha256 of the ZIP> <workspaces>` per line,
where the workspaces are the entry's `workspaces` in `bundled.json` (`all`
when not given) or the name of one workspace.

The output marks a package with `"catalog": false` as "bundled only", and
its last line lists the ZIPs for the catalog.

The build stops, and writes no ZIP for the package, when the package:

- has no `id`, `version` or `requires.platform`, or one of them is
  malformed;
- states `requires.workspace: system` while its entry in `bundled.json`
  does not say `"workspaces": "system"`;
- comes from a development build of the Webtop;
- has a `LICENSE.md` of its own in its folder (the build makes it), or
  bundles a package that ships no license file under a license without a
  standard text here, or its `LICENSE.md` comes to more than 1 MiB;
- has the version of a released package but other contents, or a version
  older than one released.

### License text

The build writes each package's `LICENSE.md`; there is none in
`packages/<app>/`. It holds:

1. **The package itself**: the MIT License of MintJams CMS (the
   repository's `LICENSE`), which covers the app and the parts of the Webtop
   built into it (its components, services and libraries).
2. **Every third-party package in the app's scripts**: name, version, the
   scripts it went into, its copyright notices, license, source and the full
   text of its license, with its `NOTICE` file when it has one. The list is
   read from the source maps of the app's built scripts, as for
   `webtop/THIRD_PARTY_LICENSES.md`, and the texts from the packages in
   `webtop/node_modules`.
3. **Files shipped beside the scripts** (PDF.js in the PDF Viewer, the
   spreadsheet library's stylesheets in Sheet), under the package they come
   from, with every further license file in their folder (the fonts, CMaps
   and image decoders PDF.js brings).

A package that ships no license file gets the standard text of its license
(MIT, ISC or Apache-2.0, in `webtop/scripts/license-texts/`) with the
copyright its `package.json` names, and its entry says so. Where neither the
license text nor `package.json` names a copyright holder, the notice is taken
from the comment that opens the package's main file. The code that makes the
text is `webtop/scripts/third-party-licenses.mjs`, which also writes
`webtop/THIRD_PARTY_LICENSES.md` (`npm run licenses` in `webtop/`).

Since the text is part of the package's contents, upgrading a library
changes the contents of every package that bundles it, and its version has to
be raised.

### Versions

**`requires.platform` is required.** A bundled app loads the Webtop's own
styles, components and icons and is built with the Webtop's shared code, so
it states the oldest platform whose Webtop it works with. When in doubt, that
is the platform release it is built for.

**Contents that change need a new version.** The build takes a digest of
the files of the ZIP, byte for byte, and compares it with
`packages/released.json`. The cache-busting value in an app's files (the
`?v=…` its page names its scripts and styles with) is made by the Webtop
build from the app's own files (`webtop/scripts/stamp-apps.mjs`), not from
the build: a rebuild of unchanged sources makes the same ZIP, and so does a
build after a change of the Webtop alone (its shell, `runtime/`, `ui/`,
`components/`), since an app takes the Webtop's code at run time rather than
carrying it. What changes an app's files, and so the package, is a change in
the app's folder or in a library bundled into it; the build names each
package whose version has to be raised.

**Releasing.** The packages are released with the platform release whose
image carries them:

1. On the sources of the release, record the versions:

   ```console
   $ node scripts/build-bundled-packages.mjs --release
   ```

   It records the contents of each version not released before in
   `packages/released.json`. Commit the file with the release. Any build of
   the same sources records the same contents.
2. Build the image from that commit (`assemble-seed`, then `docker-build`).
   The packages built there pass the check against the record.
3. Publish the ZIPs for the catalog, the ones the build's last line lists
   from `build/seed/packages/` (not the "bundled only" ones, and not
   `PACKAGES`), once the platform release is out. They are the same files as
   in the image, and as any other build of the same sources makes. Published
   before the platform release, they would
   be offered to platforms below their `requires.platform`, which cannot
   install them.

**Releasing one package by itself.** A change that needs nothing new from the
platform, a correction of an app's page say, can go out between two platform
releases, for the packages a catalog offers (not those with
`"catalog": false`). Raise the package's version, leave `requires.platform`
as it is, and on the released sources with that change alone:

1. Build the app and its package, and record the version:

   ```console
   $ cd webtop && node scripts/build.mjs --prod memo && cd ..
   $ node scripts/build-bundled-packages.mjs --release --out build/packages/memo-1.4.1 memo
   ```

   Run `npm ci` in `webtop/` first when `package-lock.json` has changed. The
   folder of its own keeps the ZIPs of the last platform release in
   `build/packages/`.
2. Commit `packages/released.json`, and tag the commit with the name of the
   app and the version (`memo-v1.4.1`; `v<version>` is the platform's).
3. Publish the ZIP for the catalog.

No image is built. The next platform release bundles the same version with
the same contents, which the check against the record makes sure of; when
shared code of the Webtop that is built into the app has changed in the
meantime, the build stops and the version has to be raised. An installation
updated from the catalog is left alone by the start of the new image, and any
other is upgraded by it.

Record only what is released: a version recorded and then changed before
its release has to be raised, although it never went out.

## Not yet

- **Data declarations**: a package naming the data it writes outside its
  files (and whether an uninstallation may remove it), so that uninstalling
  can offer to remove it. Today everything a package did not place itself
  stays.
- **Portal app** and its GraphQL operations (a separate project).

Not planned: choosing the names of a package's accounts at installation
time. The accounts are shared across workspaces on purpose (see
[Installation is per workspace](#installation-is-per-workspace)).
