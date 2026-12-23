# CMS Provisioning (`Session.deploy()`)

This document describes the declarative identity & access provisioning that runs
as part of `org.mintjams.script.resource.Session.deploy()`.

## Overview

`deploy()` is invoked once per workspace at boot (see
`CmsService.loadContent(...)`). Historically it only synchronised file content
from `<workspace>/etc/jcr/deploy/` into the repository. It now also applies
**provisioning descriptors** from `<workspace>/etc/jcr/provisioning/`:

```
<workspace>/etc/jcr/
├── jcr.yml                 # repository bootstrap (defaultNodes, security filters)
├── deploy/                 # file content mirrored into the repository
└── provisioning/           # declarative identity & ACL descriptors  ← this feature
    ├── README.md           # schema reference (ignored by deploy)
    ├── commerce.yml        # one descriptor per application
    └── ...
```

Each application ships its own `*.yml` descriptor, so multiple applications can
provision independently without editing a shared file. This directly answers the
"multiple files?" question: yes — drop one file per application into the folder.

## Why descriptors and not just `jcr.yml`

`jcr.yml#defaultNodes` is consumed by the JCR layer (`JcrWorkspaceProvider`)
**only when a node is first created** at repository bootstrap. It cannot create
users/groups/roles, and it does not re-run. Provisioning descriptors are the
**application-facing, re-runnable** layer on top of `deploy()`:

- they create identity (users/groups/roles), which `jcr.yml` cannot;
- they are idempotent and re-applied on every boot;
- they live with the owning application, not in the shared bootstrap file.

The ACL entry syntax is deliberately identical to `jcr.yml`'s `acl` blocks
(`group`/`user`/`role`/`principal`, `privileges`, `effect`) so the two are
consistent; `role` names an Identity Manager role, which is an access control
principal like a user or a group (see [access control](access-control.md)).

## Processing model

1. All `*.yml` / `*.yaml` files in `provisioning/` are loaded (lexical order).
2. Their sections are aggregated and applied in phases so cross-file references
   resolve, and so a custom namespace is registered before any node/property
   name that relies on it is written: **namespaces → roles → groups → users →
   nodes**.
3. Each step is **idempotent**:
   - namespaces are registered only when absent; a prefix/URI already bound
     differently is reported as a conflict rather than silently remapped;
   - principals are created only when absent (passwords are never reset);
   - ACEs are added only when an equivalent entry is not already present.

## Scope: which workspace?

| Section            | Target workspace                                  |
| ------------------ | ------------------------------------------------- |
| `namespaces`       | the workspace currently being deployed            |
| `roles`            | `system` (global identity store, `/home/roles`)   |
| `groups`           | `system` (global identity store, `/home/groups`)  |
| `users`            | `system` (global identity store, `/home/users`)   |
| `nodes` (+ `acl`)  | the workspace currently being deployed            |

Identity is intentionally global: principals are shared across all workspaces.
When `deploy()` runs for the `system` workspace, the provisioner reuses the
deploy session via `Session.adaptTo(javax.jcr.Session.class)`; for any other
workspace it opens a dedicated `system` session for the identity writes.

## Namespaces

Register the JCR namespace mappings an application relies on so that its node
and property names (e.g. `acme:price`) resolve on the deployed workspace:

```yaml
namespaces:
  - prefix: acme
    uri: http://www.example.com/acme/1.0
```

Both `prefix` and `uri` are required. Registration targets the workspace
currently being deployed (namespaces are per-workspace in this repository), and
runs before every other phase so later sections may use the new prefixes. The
predefined prefixes (`jcr`, `nt`, `mix`, `xml`, `mi`) are always available and
need not be declared.

## Identity data model

The provisioner writes the **same** model the Identity Manager uses
(`org.mintjams.rt.cms.internal.graphql.wiring.PlatformIdpWiringContributor`), so accounts created
by provisioning are indistinguishable from those created in the UI:

- User: `/home/users/{id}/profile` (`application/vnd.webtop.user`) with
  `identifier`, `isGroup=false`, `isService`,
  `enabled`, optional `sn`/`givenName`/`displayName`/`mail`, and `roles` /
  `memberOf` as weak references; plus `preferences` and `Desktop` folders and a
  `jcr:all` self-grant on the user's home. The password hash (`{bcrypt}…`) is
  not on the profile: it is kept in `/home/credentials/users/{id}/password`.
  The home is closed to everyone else and the `profile` is left readable (see
  [workspaces](workspaces.md#user-home-directories)).
- Group: `/home/groups/{id}/profile` (`application/vnd.webtop.group`),
  `mix:referenceable`, `identifier`, `isGroup=true`.
- Role: `/home/roles/{id}/profile` (`application/vnd.webtop.role`),
  `mix:referenceable`, `identifier`, `isRole=true`.

`id` may be a nested path (e.g. `ops/readonly`) to build the role/group
hierarchy; declare parents before children (provisioning fails when the parent
does not exist). The whole path is the id the security layer knows the role or
group by (`identifier`), so `sales/teamA` and `developers/teamA` are different
groups; a leading `/` is dropped. A member of a group is a member of its
ancestors and a holder of a role holds its ancestors (see
[access control](access-control.md)). The id must be unique across users,
groups and roles: provisioning fails when a user, a group or a role takes an
id another of any kind already has. A user `id` has no `/`.

## Service accounts

A user entry marked `service: true` is provisioned as a **service account** — a
non-interactive identity used by integrations (e.g. EIP routes / BPMN service
tasks via `runAs`):

- It is stored exactly like any other user, with `isService=true` on its
  profile content node (`isService` defaults to `false` when absent).
- It has **no password** (none is required, and none is stored), so it can
  never sign in interactively — `JcrUserStore.authenticate(...)` rejects it.
- It is still an ordinary principal subject to ACLs, so grant it access by
  making it a member of a normal group (`memberOf`) and granting that group on
  the relevant `nodes`.

This replaces the former `security.serviceAccounts` block in `cms.yml` and the
dedicated `ServiceAccountPrincipalProvider`: service accounts now live in the
global identity store and are resolved by the `DefaultPrincipalProvider` like
every other principal. There is no separate concept of a "service group" — use
a regular group.

## Applying descriptors without a restart

An administrator can apply descriptors to a running workspace, choosing them
one by one from two places:

| Source | Where | Applied at boot |
| --- | --- | --- |
| `disk` | `<workspace>/etc/jcr/provisioning/` on the file system | yes, as always |
| `repository` | `/etc/jcr/provisioning/` in the workspace | **no** — only when an administrator chooses the descriptor |

Only the `*.yml` / `*.yaml` files directly in each folder count, at most 100
per place (by name) and 256 KiB each. A descriptor in the repository is
applied only when an administrator has looked at it and chosen it. The
platform's own descriptor (`provisioning/provisioning.yml`) creates the folder
in every workspace and closes it to everyone but administrators (an
`everyone` `jcr:read` deny, as for `/var/lib/packages`), since a descriptor
can hold the password of a user who signs in. Administrators put descriptors
there from the Content Browser, over MCP or with GraphQL.

Applying works exactly as at boot — what is missing is created, what is
there is left as it is (an existing user keeps its groups, roles and
password), access control entries are only added — with three differences:

- **Every chosen descriptor is checked first**, with the checks a package's
  descriptors get (`provisioning.invalid`, `provisioning.userPassword`,
  `provisioning.reservedPath`; warnings `provisioning.empty`,
  `provisioning.unknownSection`), plus `provisioning.tooLarge`. A descriptor
  writing under a reserved area (`/home`, `/var/jobs`, `/etc/packages`,
  `/var/lib/packages`, `/var/lib/provisioning`, `/var/seed`, `/jcr:system`)
  cannot be applied this way,
  even from the disk (boot still applies it).
- **One refusal stops everything.** When a chosen descriptor is gone
  (`provisioning.missing`), has changed since it was looked at (its `sha256`,
  `provisioning.changed`) or has an error finding, nothing at all is applied,
  and the result names each such descriptor and why. Nothing is applied in
  part.
- **The result says what was done with every entry**, by descriptor.

### From the Tasks app

The process **Apply Provisioning** (`provisioning-apply`) is in the Tasks app
of every workspace. Like a package installation, it is for administrators:
the form shows its button to them only, and the dispatch script checks the
role of the person who started the process (anyone else's process ends
there, without a job).

1. **Start form.** It lists the descriptors of both places with their place,
   the sections they declare and how many entries each has, when they were
   changed (and by whom, for the repository), when it was last applied from
   Tasks and by whom (see "Application records" below), and what the checks
   found. A descriptor with an error finding cannot be chosen; the row under
   it says why, with the check's message under each reason. **View** opens a descriptor's text
   read-only in the Text Editor; when it has changed since the list was loaded, the row takes the current
   descriptor and is unchosen, so what is read is what gets applied.
   **Preview** shows, in place of the list, what applying the chosen
   descriptors would do (see "Preview" below); **Back** returns to the list
   as it was. **Apply**, from the list or the preview, starts the process
   with the chosen descriptors and the `sha256` of each as listed (the
   process variable `provisioningSelection`, kept in the task history).
2. **Provisioning Progress** (a task for the person who started it) follows
   the job: the phase, how many entries are done, and at the end the counts
   and, per descriptor, every entry with its result. **Apply again** (after a
   failure or an abort) queues a new job for the same selection: applying
   only adds what is missing, so it goes on from where it stopped. A refusal
   is not offered again — fix the descriptor or choose again from a new
   Apply Provisioning. **Abort** is there while the job waits for the lease.
   **Complete task** ends the process.

### Preview

The preview goes through the chosen descriptors as an application would,
saving nothing. It makes the same checks first (a descriptor that is gone,
has changed since it was listed, or has an error finding refuses them all),
then judges every entry in the same order and by the same rules
(`Provisioner#dryRun`), with what an earlier entry would create counted as
there for the entries after it: a group declared in one descriptor is a
known group for a user in another, a folder an entry would create is there
for the next entry on that path, and so on. Each entry comes out as an
application would report it: to be created, already there, access control
to be added (with how many entries), or to be skipped and why.

| `state` | Meaning |
| --- | --- |
| `planned` | Applying would go through every entry; the items say what it would do. |
| `refused` | Applying would refuse the selection; each refused descriptor says why. |
| `failed` | Applying would stop at the entry that fails (`message`); the items before it would be applied. |

The preview shows the state of the workspace when it is asked for. It takes
no lease, so a deployment, a package installation or a person changing the
same users, groups or nodes between the preview and the application makes
the application differ; the application's own result is what was done.

### Application records

When an application succeeds (state `applied`), the job records each of its
descriptors in `/var/lib/provisioning/applied/<source>/<name>`, a small YAML
file: `sha256`, `appliedAt`, `appliedBy`, `jobId`. A refused or failed
application leaves the previous record as it was. Listing compares a
descriptor's `sha256` with its record:

| `applied` | The start form says | Meaning |
| --- | --- | --- |
| `notApplied` | Not applied (a disk descriptor: Applied at boot) | No record: never applied from Tasks. A disk descriptor is still applied at every boot. |
| `applied` | Applied, with when and by whom | It is the descriptor last applied from Tasks. |
| `changed` | Changed since applied, with the last application | It has changed since it was last applied from Tasks. |

The platform's descriptor closes `/var/lib/provisioning` to everyone but
administrators, and the area is reserved: no descriptor applied from Tasks
and no package may write there.

### From a script

`ProvisioningAPI` is in every script context. Each method takes the id of the
user it acts for, who must hold the administrator role (a route or a task runs
as a service account and passes the user who started it):

| Method | Returns |
| --- | --- |
| `list(userId)` / `list(userId, withText)` | `descriptors` (each with `id` = `source:name`, `source`, `name`, `location`, `size`, `lastModified`, `lastModifiedBy` for the repository, `sha256`, `applied` (`notApplied`, `applied` or `changed`), `lastApplied` (the record: `sha256`, `appliedAt`, `appliedBy`, `jobId`, or `null`), `ok`, `sections` (entries per section), `findings`, and with `withText` the `text`), `truncated` (the places that held more than 100) |
| `read(source, name, userId)` | one descriptor with its text, or `null` |
| `plan(selection, userId)` | what applying the selection would do now, saving nothing: the shape of a job's result (`state` `planned`, `refused` or `failed`, `message`, `descriptors` with `refused` and `items`, `counts`) |
| `requestApply(selection, userId)` | the id of the job that applies the selection |

`selection` lists maps with `source`, `name` and `sha256` (the one `list`
gave; without it the descriptor is applied as it is when the job runs), or
strings `source:name`, or the same as JSON text. A selection that chooses
nothing (an element without a `source` or a `name` chooses nothing) or is in
none of these forms is the caller's mistake: `plan` and `requestApply` throw
`IllegalArgumentException`, which GraphQL reports as `BAD_REQUEST` with the
message (`No provisioning descriptor is selected.`, `A descriptor is chosen
as source:name: …`, `The selection is not a JSON list: …`, `The selection
must be a list of descriptors.`).

The GraphQL queries `provisioningDescriptors(text: Boolean = false): JSON`,
`provisioningDescriptor(source: String!, name: String!): JSON` and
`provisioningPlan(selection: JSON!): JSON` return `list`, `read` and `plan`
for the caller; anyone else than an administrator gets
`FORBIDDEN`. The mutation `abortProvisioningJob(input: { jobId })` asks a job
to stop.

### The job

`requestApply` queues a background job of type `provisioningApply` on the node
that was asked; `jobProgress(jobId)` follows it. Its phases are `waiting` (for
the `content-deployment` cluster lease, which the deployment at boot and a
package installation also take, so none of them overlap), `checking` and
`applying`; `itemsTotal` is the number of entries the chosen descriptors
declare. An abort is honoured only while the job waits for the lease.

When the job ends, `resultDetail` holds:

```json
{
  "state": "applied",
  "message": null,
  "descriptors": [
    {
      "id": "repository:contact.yml", "source": "repository", "name": "contact.yml",
      "sha256": "…",
      "refused": [],
      "items": [
        { "section": "groups", "key": "www-contact-service-group", "outcome": "created" },
        { "section": "users", "key": "www-contact-service-user", "outcome": "existed",
          "note": "The groups and roles of an existing user are not changed." },
        { "section": "nodes", "key": "/content/contact/inbox", "outcome": "aclAdded",
          "aclAdded": 1, "aclExisted": 0 }
      ]
    }
  ],
  "counts": { "created": 1, "existed": 1, "aclAdded": 1, "skipped": 0, "failed": 0 }
}
```

| `state` | Job status | Meaning |
| --- | --- | --- |
| `applied` | COMPLETED | Every entry was applied; some may have been skipped. |
| `refused` | FAILED | Nothing was applied; `refused` of each descriptor names why (findings with `code` and `message`). |
| `failed` | FAILED | An entry failed (its item has outcome `failed` and the reason as `note`); the entries before it were applied, the rest were not. Applying again goes on from there. |
| `cancelled` | ABORTED | Stopped while waiting for the lease; nothing was applied. |

An item's `outcome`:

| Outcome | Meaning |
| --- | --- |
| `created` | The namespace, role, group, user or node did not exist and was created (for a node, its entries were added too); for an extension, the item was added to `.extensions.yml`. |
| `existed` | It was there and was left as it is; for a node, every entry was there too. |
| `aclAdded` | The node was there; access control entries were added (`aclAdded`, and `aclExisted` for those already there). |
| `skipped` | Nothing was done and the work went on: a `memberOf` group or a role that does not exist (one item each, with `group` or `role`), the ACL of a node that does not exist and has no `primaryType`, an extension that could not be added. |
| `failed` | The entry failed and the work stopped there. |

An item with a `note` (other than a failure, whose `note` is the error) also
has a `reason`, for a reader that shows it in another language:

| `reason` | `note` says |
| --- | --- |
| `existingUserUnchanged` | An existing user that declares `memberOf` or `roles` keeps its own. |
| `unknownGroup` / `unknownRole` | The `group` / `role` does not exist, so the user was not given it. |
| `noPrimaryType` | The node does not exist and has no `primaryType`, so its ACL is not set. |
| `extensionName` | The `extension` is not named `<app>/<name>`. |
| `extensionNotAdded` | The `extension` could not be added; `.extensions.yml` is left as it is. |

The server log has one line per application (`Provisioning applied from
Tasks by …` with the counts, or `… refused …`, or a WARN for a failure).

In a cluster the job runs once, on one node: identities, ACLs and namespaces
are in the shared database (another node reads a namespace it does not know
yet from there), and the workspace directory — with the disk folder — is on
storage every node shares.

## Implementation

- `org.mintjams.rt.cms.internal.provisioning.Provisioner` — loads, validates and
  applies the descriptors; a `Listener` hears what was done with each entry
  (`ProvisioningItem`). With `dryRun(true)` it saves nothing and reports what
  applying would do (the preview).
- `org.mintjams.script.resource.Session#deploy()` — calls the provisioner (the
  image seed's descriptors first, then the workspace's) before the content
  deploy, within the existing deploy/rollback boundary.
- `ProvisioningDescriptors` (the two places, limits, checks, sha256),
  `ProvisioningApplier` (lease, checks, apply, result; `plan` for the
  preview),
  `job.provisioning.ProvisioningJob`, `script.ProvisioningAPI` — applying
  without a restart.
- The Tasks process, in the seed of every workspace:
  `etc/bpm/processes/system/provisioning/provisioning-apply.bpmn`,
  `etc/bpm/forms/system/provisioning/{start,progress}.html`,
  `etc/bpm/scripts/system/provisioning/dispatch.groovy` (runs as
  `provisioning-service-user`), `etc/i18n/provisioning-forms.{en,ja}.json`
  and `provisioning/provisioning.yml` (the service account, the script
  folder's ACL, the closed `/etc/jcr/provisioning` and `/var/lib/provisioning`).
- `ProvisioningRecords` — the application records.

## Areas the platform closes

The root of a workspace grants `jcr:read` to everyone, so an area that holds
the platform's own records is closed with an `everyone` `jcr:read` deny.
Administrators and service sessions are not subject to entries and go on
reading and writing it.

| Area | Holds | Descriptor | Workspaces |
| --- | --- | --- | --- |
| `/var/jobs` | The records of background jobs, with the paths they work on, and the ZIP files of archive downloads and imports | `records.yml` | every |
| `/var/eip` | The exchange history, with captured headers and errors | `records.yml` | every |
| `/var/mcp` | Who changed their MCP connection and which clients they authorized (see [mcp-server.md](mcp-server.md), *The history*) | `records.yml` | every |
| `/var/operations` | The desired and actual state of the workspaces on each node | `operations.yml` | `system` |

A user follows their own job with `jobProgress(jobId)` and collects the
result from the download URL, which checks that the job is theirs; neither
needs access to `/var/jobs`. The descriptors are applied at every start, so an
installation made before they existed is closed when it starts with them. To
let someone who is not an administrator read the exchange history, add an
allow entry on `/var/eip/history` and keep the deny.

## Folder extensions

The `extensions` section turns an app's extensions on for a folder, by
adding their names to the folder's `.extensions.yml` (see
[webtop-content-browser.md](webtop-content-browser.md), *Extensions*):

```yaml
extensions:
  - path: /content/drafts
    content-browser:
      - site/drafts
      - use: site/public
        options: { draftRoot: /content/drafts }
```

`path` is the folder; every other key is a kind of extension with the items
to add, each `<app relPath>/<name>` or a mapping with `use` and `options`.

The file belongs to every app and to the people who run the workspace, so
an item is only ever **added**:

| The folder's `.extensions.yml` | What happens |
| --- | --- |
| missing | The folder is created if need be, and the file with the item. |
| has an item for the same extension | Nothing — whether it is enabled or not, whatever its options. |
| has no such item | The item is appended to the list of its kind, in the list's own indentation; a kind the file does not have is appended to the file. Every other line, comment and the order stay as they are. |
| is not YAML, or holds the kind in a form a line cannot be appended to (a flow list `[a, b]`) | Nothing; a warning is logged. |

The result is read back before it is written: if it does not hold everything
the file held plus the new item, the file is left alone.

Provisioning runs at every boot, so an item that was **deleted** from the
file comes back. To turn an extension off, keep the item and set
`enabled: false`; it is then "there", and left as it is.

The section is applied after `nodes`, so a `nodes` entry can give the file an
ACL once it exists. Uninstalling the package leaves the items: nothing
provisioning made is removed, and an item whose app is gone is ignored.

## Schema

See [`provisioning/README.md`](../docker/seed/config/common/workspaces/system/etc/jcr/provisioning/README.md)
for the full descriptor schema and examples.
