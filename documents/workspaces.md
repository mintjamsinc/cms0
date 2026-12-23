# Workspaces

The repository is organised into workspaces. Each workspace is a fully
isolated content store with its own database, blob storage, full-text
search index, metadata schemas, process engine and integration
engine (Apache Camel). Workspaces are the unit of deployment for
applications built on the platform: a typical installation runs the
mandatory `system` workspace plus one workspace per domain — for example
`web`, `commerce`, `hr`.

## What lives where

The `system` workspace is the repository's **identity store** and is
shared by every other workspace:

| Data | Workspace | Notes |
| --- | --- | --- |
| Users, groups, roles (`/home/users`, `/home/groups`, `/home/roles`) | `system` | Read by SSO (SAML SP/IdP) and by every workspace's principal resolution. Identity provisioning always writes here, regardless of which workspace's provisioning descriptor declared it. |
| User profile, avatar, language and region, security, linked accounts | `system` | What belongs to the person and follows them across workspaces. The webtop reads these through its dedicated system-workspace client. |
| Appearance (theme, wallpapers), desktop icons and widgets, favorites and smart folders of the Content Browser, sticky notes, saved sessions, MCP connection | each workspace | Kept in the user's home of the workspace the webtop is opened in (see *Settings per workspace* below). |
| User working area (`/home/users/<id>/Desktop`) | each workspace | Created lazily on the user's first request to a workspace (see below). Files are not expected to move between workspaces. |
| Content (`/content`), metadata schemas and mixins (`/etc/metadata/schemas`, `/etc/metadata/mixins`), i18n bundles (`/etc/i18n`) | each workspace | Defined and deployed per workspace. |
| BPMN processes, Camel routes | each workspace | Each workspace runs its own engines; see service toggles below. |

Because all content used to live in the `system` workspace, the default
workspace for logins that do not specify one is still `system`. Once
content has moved into its own workspaces, point unqualified logins at
the content workspace instead:

```yaml
# <repository>/etc/repository.yml
defaultWorkspace: web
```

or set the framework property `org.mintjams.jcr.workspace.default`.

## Workspace lifecycle

Workspaces can be created and deleted at runtime — no restart required:

- **Webtop:** the *Workspace Manager* app of the `system` workspace (administrators only).
- **GraphQL:** the `createWorkspace` / `deleteWorkspace` /
  `startWorkspace` / `stopWorkspace` / `restartWorkspace` /
  `retryWorkspace` mutations and the `workspaces` query (see
  `workspace-schema.graphqls`). Mutations are restricted to administrators
  and service accounts.
- **JCR API:** `javax.jcr.Workspace#createWorkspace(String)` /
  `#deleteWorkspace(String)` from an admin, system, or service session.

Workspace names appear in URLs (`/bin/graphql.cgi/<workspace>`,
`/bin/cms.cgi/<workspace>/...`) and as directory names, so they are
restricted to lowercase letters, digits, hyphens and underscores,
starting with a letter (max 64 characters).

Every operation acts on the **whole cluster** — Webtop cannot choose a
node. It records the desired state, which every node converges on (see
*Clustering* below; a standalone deployment is a cluster of one).

The lifecycle operations run as background **jobs** on the server —
service start includes provisioning and content deployment and can take
minutes on each node (far beyond typical HTTP idle timeouts), and it can
fail on any node. The mutations validate synchronously (privileges, name,
already-exists / not-found) and return a `jobId`; callers watch the
generic `jobProgress(jobId)` subscription for the operation's phase and
its terminal `completed` / `failed` event. A job completes once every
alive node has converged, and fails with the reasons of the nodes it
failed on; its item counters report the nodes that have settled. The
Workspace Manager app does exactly this — it shows a progress overlay with
each node's state while the job runs and, on failure, a dismissable error
instead of a spinner that never stops.

Creating a workspace (job phases `creating` then `starting`):

1. Any leftover directory for the name — debris from an incomplete earlier
   delete — is removed first, so create/delete of the same name is
   repeatable.
2. The workspace directory is staged under
   `<repository>/workspaces/.creating-<uuid>` and atomically moved into
   place when fully populated, so a crash or another node never sees a
   half-created workspace.
3. If `<repository>/etc/workspace-template/` exists, its contents seed
   the new workspace directory (copied verbatim — see below).
4. The JCR workspace starts: database **schema** (tables are created if
   missing), default nodes, search index.
5. The workspace is recorded as present and running, and every node opens
   it and brings its services online: standard folders, provisioning
   (`etc/jcr/provisioning/*.yml`), content deployment (`etc/jcr/deploy/`),
   script engines, process engine, integration engine, servlets, events.

If service start fails on a node, the job ends `failed` naming the node and
its reason, and that node reports the workspace `FAILED` rather than
leaving it waiting in `STARTING`; the half-started services are rolled
back. A failed start is not retried automatically: start the workspace
again, or retry the failed nodes (`retryWorkspace`, the *Retry* buttons in
the Workspace Manager).

Deleting a workspace (job phases `stopping` then `deleting`) marks it for
deletion and waits until every alive node has stopped its services and
closed it **before** removing the directory — removing files while a node
still has the workspace open is what leaves debris behind — then removes
the directory and everything in it (retried briefly if a background flush
still holds a handle, and verified gone), and finally its record. The
`system` workspace and the workspace the calling session is bound to can
never be deleted. Open sessions on the deleted workspace are invalidated. A
deletion that did not complete (for example because a node did not close
the workspace in time) can be run again; when the whole cluster restarts,
the first node completes it.

The underlying JCR API (`Workspace#createWorkspace(String)` /
`#deleteWorkspace(String)`) is synchronous and performs only the JCR-level
work on the calling node — create stages and opens the workspace directory
(steps 1–4); delete closes and removes it. A workspace created this way is
adopted: the node records it as present (its run state from `autoStart`),
so the other nodes open it too. Deletion through the JCR API, however,
bypasses the other nodes, which may still have the workspace open; delete
through the job (the GraphQL mutation or the Workspace Manager) instead.

> **External databases and shared blob storage are not deleted.** With the
> embedded per-directory H2 default (standalone), all of a workspace's state
> lives under its directory, so delete removes everything and a same-name
> create starts clean. In a cluster the content lives *outside* the
> directory — in the shared datasource (and, when configured, shared blob
> storage) — and the platform never creates or drops those by itself. See
> *Clustering* below.

The repository posts the OSGi events
`org/mintjams/jcr/Workspace/CREATED` and
`org/mintjams/jcr/Workspace/DELETED` (property `workspace`) on the node
that performed the operation; other bundles can listen to the same
topics. The CMS layer does not act on them: it opens, starts, stops and
closes workspaces by converging on the cluster-wide desired state.

For applications, the CMS layer posts its own events (constants in
`org.mintjams.cms.Workspace`, property `workspace`). They are what a
handler should listen to: they say when a workspace can be used, on which
nodes.

| Topic | Posted |
|-------|--------|
| `org/mintjams/cms/Workspace/CREATED` | on every node of the cluster, once, after the workspace has been created; its services start afterwards (`STARTED`) |
| `org/mintjams/cms/Workspace/DELETED` | on every node of the cluster, once no node has the workspace open and its data has been removed |
| `org/mintjams/cms/Workspace/STARTED` | on this node only, once the workspace's services on this node have fully started, node startup included; a start that fails part-way posts nothing |
| `org/mintjams/cms/Workspace/STOPPED` | on this node only, once those services have stopped, node shutdown included; always preceded by `STARTED` for the same workspace on the same node |

Posting is best-effort: a failure to post the event, or to send it to the
other nodes, is logged as a warning.

### Observing workspace state

The `workspaces` query reports, per workspace:

- `clusterState` — the workspace across the cluster, aggregated over the
  alive nodes: `ONLINE` (running on every node, with the latest restart
  applied), `STARTING` / `STOPPING` (some nodes have not got there yet),
  `STOPPED`, `DEGRADED` (meant to run and failed on some, not all,
  nodes), `FAILED` (failed on every node), `DELETING`.
- `desiredRun` — whether the workspace is meant to run (`RUNNING` /
  `STOPPED`).
- `nodes` (administrators and service accounts only) — the workspace on
  each node: its state (`ONLINE` / `STARTING` / `STOPPED` / `FAILED` /
  `CLOSED`, or `UNKNOWN` before the node has reported), the failure
  reason, the engines as started there, whether the node's heartbeat is
  fresh, and whether the latest restart (`restartPending`) and the saved
  engine switches (`engineSettingsPending`) are applied there.
- `state`, `stateMessage`, `processEngine`, `integrationEngine` — the same
  for the node that served the request (`enabled` is the saved switch,
  `running` the actual state — enabled but not running means the engine
  failed to start).

The Workspace Manager lists the nodes with their state, heartbeat, engines,
whether the latest restart and engine settings are applied, and the failure
reason, and offers a retry for the nodes the workspace failed on. The
webtop Dashboard app's Operations section (administrators only) visualises
the cluster-wide state: a Workspaces card lists every workspace with its
state and engine health, drills into the Workspace Manager, and surfaces
trouble in the "Are operations healthy?" overall status: a `FAILED` or
`DEGRADED` workspace or a failed engine is an outage, while a workspace
still `STARTING` is the lighter attention tier.

Changes reach connected desktops through the `workspaceChanged`
subscription: it fires when a workspace's settings change (the
`org/mintjams/rt/cms/workspace/SETTINGS_CHANGED` signal) and when its
desired state or a node's reported state is written.

## Workspace template

`<repository>/etc/workspace-template/` is copied verbatim into every
newly created workspace directory. Use it for anything that must exist
before or at the workspace's first start:

- `etc/jcr/jcr.yml` — **required in a clustered deployment**, so that
  the new workspace points at the shared database
  (`datasource.jdbcURL`, typically with `${workspace.name}`
  substitution) instead of the embedded per-directory H2 default.
- `etc/jcr/provisioning/*.yml` — initial groups, ACLs and folder
  structure for new workspaces.
- `etc/jcr/deploy/` — your own content deployed on start. The Webtop
  desktop does not belong here: in the container image it is part of
  the bundled assets, which every start applies to every workspace from
  the image (see `docker/README.md`, "Bundled assets and
  configuration"). Outside the image, place the webtop distribution
  here (`etc/jcr/deploy/usr/share/webtop/**` plus
  `etc/jcr/deploy/etc/i18n/**`), and copy the seed's
  `docker/seed/assets/system/provisioning/webtop.yml` into
  `etc/jcr/provisioning/`: it grants `anonymous` read on
  `/usr/share/webtop`, which the Webtop needs to send a signed-out
  visitor to the sign-in page. Copy `security.yml` from the same folder
  too: it closes `/etc/security`, where the workspace's secrets live
  (see [workspace-secrets.md](workspace-secrets.md)).
- `etc/search/` — full-text search analyzer configuration
  (`search.yml`, `userdict.txt`, `stopwords.txt`, `stoptags.txt`,
  `mapping.txt`). A file missing here is written from the built-in
  defaults when the workspace opens its index: the same Japanese
  analyzers and stop lists as the seed. Copy the system workspace's
  `etc/search/` here when it has settings of its own (a user
  dictionary, other analyzers) that new workspaces should share.

A workspace has no `etc/web.yml`: the servlet context path is always
`/bin/cms.cgi/<workspace>`, derived from the directory name. Older
versions generated the file on first start; a leftover copy is ignored
and can be deleted.

When the template directory does not exist, new workspaces start empty
with generated defaults — identical to dropping a bare directory under
`<repository>/workspaces/` and restarting.

## Switching workspaces in the webtop

The desktop (shell and apps) is served from the workspace it operates
on: the URL `/bin/cms.cgi/<workspace>/usr/share/webtop/` determines which
workspace every app's data client talks to. The menubar workspace
switcher therefore navigates to the target workspace's webtop rather
than swapping endpoints in place. A workspace only appears usable in
the switcher if the webtop content is deployed in it (see the template
section above).

## User home directories

Identity provisioning creates the full home (`profile`, `preferences`,
`Desktop`, avatar) in the `system` workspace. Content workspaces hold
the user's working area and the settings of that workspace: on a user's
first request to a workspace,
`/home/users/<id>/Desktop` is created automatically and the user is
granted `jcr:all` on their home folder. Deleting a user removes the
identity home and the per-workspace homes in every workspace.

### Settings per workspace

| Where in `/home/users/<id>` | What |
| --- | --- |
| `preferences/appearance` | The theme and which wallpaper is chosen |
| `wallpapers/` | The user's own pictures |
| `preferences/desktop`, `preferences/widgets` | The layout of the desktop icons and where the widgets are |
| `preferences/content-browser` | The favorites and the smart folders of the Content Browser |
| `sticky-notes/` | The text of the sticky notes, one file per note |
| `sessions/` | The saved sessions |
| `preferences/mcp` | The MCP connection (see `mcp-server.md`) |

Until the user sets the appearance, the layout, the favorites or the smart
folders in a workspace, the value of the `system` workspace is its **initial
value**: a new workspace looks like `system` until something is changed
there, and a later change in `system` does not reach a workspace that has its
own value. The favorites and the smart folders are two values: changing one
leaves the other as it is, and a list the user empties stays empty. The
pictures of the `system` workspace are offered as wallpapers in every
workspace and are deleted in `system`. A sticky note that comes with the
initial widgets is copied into the workspace when it is first shown; from
then on the two are separate notes.

Saved sessions and the MCP connection have no initial value. A session names
files of the workspace it was saved in and is listed only there. Sessions an
earlier version saved in `preferences/desktop/sessions` of `system` are moved
to `sessions/` when the workspace starts.

Two things are kept for each workspace in the browser only, not in the home:
the processes starred in Tasks and the path history of the Content Browser.
They have no initial value and do not follow the user to another browser.

Dates in the names of files and folders are in UTC, here as everywhere in the
repository.

A home is **closed to everyone but its owner**. The root of a workspace
grants `jcr:read` to everyone, so each home denies it again before granting
its owner `jcr:all`; whatever an application later stores in a home (the
desktop, preferences, mail, uploads) is private without the application
doing anything. The exceptions are the `profile` and the `avatar` in the
`system` workspace, which every signed-in user can read: the names and
photos of other users are shown throughout (an assignee, an author).

| Node | Entries, in order |
| --- | --- |
| `/home/users/<id>` | deny `everyone` `jcr:read`; allow `<id>` `jcr:all` |
| `/home/users/<id>/profile`, `/home/users/<id>/avatar` (`system` only) | allow `everyone` `jcr:read`; deny `anonymous` `jcr:read` |

An app that keeps records *for* a user, written by its service account
rather than by the user — the notification center's notices, the Chat app's
mention marks — keeps them in a folder of the home as well, so that they go
with the user: deleting the user removes them, and a user made anew under
the same id inherits none. Since only the owner may write the home, the app
creates that folder as the user, through `ScriptAPI.createUserContext(userId)`
(which also makes sure of the home in the workspace, as a request would),
and grants it to its service group, which writes it from then on. A service
account cannot list the homes, so such records are bounded by the app itself
rather than swept by a maintenance run.

Homes created before this rule carried the owner's grant only. Every boot
checks the homes of each workspace and closes those that are still open,
keeping any other entry an administrator added to them; a home that is
already closed is left alone. Because a user cannot read the other homes,
the `users` identity query lists the user names with service privileges and
reads each profile in the caller's own session.

## Per-workspace service toggles

Both engines run per workspace and are enabled by default. Workspaces
that run no processes or routes — commonly the `system` workspace, when
identity workflows are not used — can switch them off to save the
engine database, job executor and Camel context resources:

```yaml
# <workspace>/etc/bpm/bpm.yml
enabled: false
```

```yaml
# <workspace>/etc/eip/eip.yml
enabled: false
```

When an engine is disabled, its GraphQL queries and console apps report
"not available" for that workspace; everything else works normally.

## Clustering

In a cluster (see `clustering.md`, *Workspace operations across the
cluster*) every Webtop operation acts on all nodes. The operation records
the desired state in the system workspace (`/var/operations/workspaces`),
the cluster journal delivers the write to every node, and each node opens,
starts, stops, restarts or closes the workspace accordingly and records
its own state next to it. A node that was down converges when it boots.
When the whole cluster starts with every node stopped, each workspace's
run state is reset from its auto-start setting; a node joining a running
cluster follows the cluster instead.

A workspace created on one node is opened on the others once its directory
is ready — its `etc/jcr/jcr.yml` exists, which in a cluster must carry the
shared datasource configuration. Keep a populated `etc/workspace-template/`
on shared storage so runtime-created workspaces are born with the correct
cluster configuration. The workspace directories themselves must be on
shared storage: they carry `etc/workspace.yml`, `etc/bpm/bpm.yml` and
`etc/eip/eip.yml`, which every node reads.

### External databases and shared blob storage are managed by the operator

With the embedded H2 default (standalone) a workspace's durable state —
content tables and blobs — lives under its directory, so creating and
deleting workspaces is self-contained: delete removes everything, and
creating the same name again starts from nothing. The search index is not
in the workspace directory but in each node's node-local directory
(`<node-local>/workspaces/<workspace>/search`, see `clustering.md`,
*Architecture*); every node removes its own when the workspace is deleted,
and an index left over from an earlier workspace of the same name is
recognised and rebuilt.

In a cluster the durable content lives **outside** the workspace
directory: in the per-workspace database named by
`etc/jcr/jcr.yml#datasource.jdbcURL` (and the BPM database in
`etc/bpm/bpm.yml#jdbcURL`, if used), and optionally in shared blob storage
(`etc/jcr/jcr.yml#blobstore.directory`). The platform deliberately neither
creates nor drops these — they are shared, destructive to remove, and often
outside the runtime's database privileges — so they are the operator's
responsibility:

- **Before creating** a workspace, the per-workspace database(s) must
  already exist. The platform creates the **schema** (its tables) on first
  start, but never the database/schema container itself. Provision it the
  same way as in the deployment checklist (`clustering.md`).
- **After deleting** a workspace, the directory and the node-local search
  index are gone, but the database and any shared blob storage **remain**.
  Drop the database (or empty its tables) and remove the shared blob
  directory manually.
- **Reusing a name** is the trap to remember: because schema creation is
  "create if missing", creating a workspace whose database still holds the
  old tables will **resurrect the old content** instead of starting clean.
  Always drop/empty the database before recreating a workspace of the same
  name.
