# Access control: users, groups and roles

Who may read or change a node is decided by the access control entries on
the node and its ancestors. An entry names a **principal**, a set of
privileges and whether it allows or denies them. This document describes the
three kinds of principal an entry can name, how the entries are evaluated,
and where the same decision is applied outside a session (search, event
delivery, workflow tasks).

## Principals

| Kind | Where it lives | Name used in entries | Notes |
| --- | --- | --- | --- |
| User | `/home/users/{name}/profile` | the user name | Signs in; has roles and group memberships |
| Group | `/home/groups/{path}/profile` | the path below `/home/groups` (`identifier`, e.g. `sales/teamA`) | Groups nest; a member of a group is a member of its ancestors |
| Role | `/home/roles/{path}/profile` | the path below `/home/roles` (`identifier`, e.g. `ops/readonly`) | Roles nest; a holder of a role holds its ancestors |
| `everyone` | built in | `everyone` | Every session, signed in or not |
| `anonymous` | built in | `anonymous` | The guest session |

Users, groups and roles are managed in the Identity Manager and by package
[provisioning](cms-provisioning.md). Roles were always part of the identity
model (the built-in `administrator` and `supervisor` roles decide who may
administer the installation); since this version a role is also an ordinary
access control principal, so a folder can be granted to "everyone holding the
`site-approver` role" without a parallel group.

### Hierarchical ids

The id of a group or role is its path below `/home/groups` or `/home/roles`,
segments joined by `/` with no leading slash: `sales`, `sales/teamA`,
`developers/teamA`. Two groups of the same name under different parents are
therefore distinct principals, and an entry for `sales/teamA` never matches a
member of `developers/teamA`. A top-level group or role keeps its plain name
(`administrator`, `chat-service-group`). The parent of an id is read from the
id itself (`sales/teamA` → `sales`). A user id has no slash.

Ids are written without a leading slash; one given with it (`/sales/teamA`,
as SAML identity providers send them) is normalized wherever an id is
accepted: entries, provisioning, GraphQL, `app.yml`.

### Ids are unique across kinds

Entries store the bare principal id, and the id is resolved to a user, a
group or a role, in that order. An id therefore identifies exactly one
principal: the Identity Manager and provisioning refuse to create a user, a
group or a role whose id is already held by another of any kind (`sales/x`
cannot be both a group and a role; `alice` cannot be both a user and a
top-level group).

### Entries for principals that are gone

Deleting a user, a group or a role in the Identity Manager (the `deleteUser`,
`deleteGroup` and `deleteRole` mutations) removes the entries naming it from
the access control lists of every workspace; deleting a group or a role with
`recursive` removes those of every group or role below it as well. The other
entries of each list keep their order, and a list left empty is removed. The
lists are rewritten as any policy change is, so search results and the other
cluster nodes follow. A group or role created later under the same id
therefore starts with no access. An id that a principal of another kind still
holds (a user and a group could share a name before ids were unique) is left
alone, and the log says so.

Entries can still be left behind: by a deletion made before this version, by a
profile removed directly in the repository rather than through the Identity
Manager, or in a workspace that was not running when the principal was
deleted. A background task of each workspace (`WorkspaceAccessControlCleaner`)
removes them:

- It runs once a day, and for the first time ten minutes after the workspace
  has started — not during the start, when the services that know the
  principals may not be up yet. When it last ran is kept in the workspace's
  database, so a restart does not start the wait over, and in a cluster one
  node runs it (the `access-control-cleaner` lease).
- For every name the access control lists hold it asks whether a principal is
  known by it, and removes the entries of the names for which the answer is
  **no**, in the same way a deletion does. The log names them
  (`Removed the access control entries naming [...]`).
- "No" and "cannot be told" are different answers. A principal provider says
  `false` from `hasPrincipal(name)` when it looked and found nothing, and
  throws `PrincipalUnavailableException` when it could not look. The identity
  store answers "cannot be told" when the `system` workspace is not running,
  when reading it fails, and when it has no `/home/users` at all; the
  repository answers it as well when a provider named in
  `security.principalProviders` is not registered or failed. A provider that
  does not implement `hasPrincipal` never says "no".
- On "cannot be told" the run stops at once, removes nothing more, logs a
  warning (`... were not cleaned: whether their principals exist cannot be
  told at the moment`) and is tried again an hour later. An identity store
  that is away for a while therefore costs no entry.
- An id a group or role was known by before it moved (`previousIdentifiers`)
  counts as known: such an entry is waiting to be renamed, not left over.

Until the task has run, such an entry matches nobody, and the access control
dialog shows it under the bare id. Writing a policy (`setPolicy`: the `setAccessControl`
and `deleteAccessControl` mutations, the permissions dialog, provisioning)
refuses an entry whose principal does not exist, **unless the node's stored
policy already has an entry for that id**. So a stale entry never blocks a
change to the rest of the list, and it stays until the background task or
someone (`deleteAccessControl` with its id) removes it. A new entry for an id that resolves to
nothing is still refused (`Unknown principal: <id>`). Remove such entries
before a principal is created again under the same id: it would gain what
they grant.

### Taking a user, group or role id again

Deleting a user, group or role removes the access control entries that name
it, but not everything that names the id: a chat conversation, a workflow
history, an application's records or settings may still do so, and a
principal created later under the same id comes into them. The ids principals
have held are therefore kept in an id history in the `system` workspace
(`/home/history`, closed to everyone like the credential store), one folder
per kind: `users/`, `groups/` and `roles/`. A group or role id is hierarchical,
so its record is named after the id with `%` and `/` percent-encoded
(`sales/teamA` is `groups/sales%2FteamA`); the id itself is the record's
`identifier`.

An id is recorded when a principal is created (by the Identity Manager or by
provisioning) and again when it is deleted, so a principal created before the
history existed is recorded when deleted. Deleting a group or role records the
groups or roles below it as well. A group that is moved or renamed leaves its
id, and the ids of the groups below it, which are recorded too (`lastRenamed`).
An id freed before the history existed is not known.

Before it creates a user, a group or a role, the Identity Manager asks the
`usedUserId`, `usedGroupId` or `usedRoleId` query; for an id in the history of
that kind it shows a confirmation saying that past history and data may carry
over to the new principal, and creates it only when the administrator
confirms. The queries answer only a caller who may create a principal of the
kind, and the history never stops one from being created: the confirmation is
the Identity Manager's, not the server's.

### Nested groups and roles inherit upward

A member of a group is a member of each of its ancestors, and a holder of a
role holds each of its ancestors: belonging to `sales/teamA` makes a user a
member of `sales` as well, so an entry granted to `sales` reaches the members
of every group below it. The reverse does not hold: a member of `sales` alone
is not a member of `sales/teamA`.

`Session.getGroups()` and `Session.getRoles()` return the expanded list,
ancestors first and without duplicates: membership of `group1/group2/group3`
gives `group1`, `group1/group2`, `group1/group2/group3`. An identity provider
that already sends the ancestors (`/group1`, `/group1/group2`, …) gives the
same list. The same expansion applies wherever the decision is made without a
session (below), so an administrator role nested below `administrator` is an
administrator too.

### Moving a group

Moving or renaming a group in the Identity Manager changes its id and the ids
of every group below it. The profiles' `identifier` is updated, the earlier id
is kept in `previousIdentifiers`, and the entries naming the moved groups are
rewritten to the new ids in every workspace. A workspace that was not running
then is brought up to date when it starts. Roles cannot be moved.

## Evaluation

The entries from the root down to the node are applied in order. An entry
counts when its principal is `everyone`, the session's user, one of the user's
groups or one of the user's roles (each with its ancestors, as above). An allow entry adds its privileges, a deny
entry removes them; the deeper entry, and within one node the later entry,
wins. Aggregate privileges (`jcr:write`, `jcr:all`) stand for their
constituents.

A session reads the user's groups and roles from the identity store once,
when it first needs them. If the store cannot be read at that moment (the
`system` workspace busy or not running), the check fails and the operation
with it; the session does not go on without the groups and roles, which
would leave out the deny entries that name them, and reads them again next
time. Looking up a user, group or role likewise throws
`PrincipalUnavailableException` then, not `PrincipalNotFoundException`.

Sessions of the system, service and admin principals hold every privilege;
everyone may read below `/jcr:system`; public-access rules of the workspace
configuration grant read without entries.

## Where else the decision is applied

- **Search.** The index records, per document, the principals allowed to read
  it (`name@user`, `name@group`, `name@role`). A query is restricted to the
  session's user, groups and roles (with their ancestors) plus `everyone`, so
  results, facet counts and suggestions only cover what the session may read.
  A document readable by `sales` is found by a member of `sales/teamA`.
  Where a deny follows an allow (everyone may read it, one user or group is
  denied), the document also records the entries in the order they are
  applied, and the query leaves it out for those it denies. An index written
  by 1.6.0 or earlier has no such record: until it is rebuilt, the denied
  document is still left out of the listed results, but is counted in
  `totalCount`, the facets and the suggestions.
- **Event delivery.** Subscriptions decide readability without a session
  through `Repository.hasPrivileges(workspace, user, groups, roles, path,
  privileges...)`, which adds the ancestors of the groups and roles it is
  given, whether or not the caller did; the decision cache is invalidated when `/home/users`,
  `/home/groups` or `/home/roles` change.
- **Workflow tasks.** The BPM engine knows groups only. A user's roles are
  reported to it beside the groups, so a task's `candidateGroups` may name a
  role (`operaton:candidateGroups="site-approver"`), and the Tasks app lists
  such tasks under "Available to claim". A task for `sales` is a candidate task of
  the members of `sales/teamA` as well.

## Roles an app is offered to

A Webtop app may name, in its `app.yml`, the roles it is for:

```yaml
# apps/site/app.yml
roles: [site-editor, site-approver, site-administrator]
```

- Without `roles` the app is offered to everyone.
- With `roles` it is offered to the holders of at least one of them — as in
  the entries above, holding `site/editor` counts as holding `site` — and to
  administrators, whatever the list names. `roles: [administrator]` is an
  app for administrators only; so is an empty list.
- The server applies this when it lists the apps (the `apps` query), so an
  app that is not offered is absent from everything the shell builds from
  that list: the app menu, the widgets, the apps a file opens with, the
  extensions the app adds to the Content Browser, and the apps a task form
  can open.

This decides what is listed, not what may be read: the files of the app stay
readable under the entries of `/usr/share/webtop/apps`, and what the app
calls is guarded by each operation. To close the files as well, give the
app's folder entries of its own. The shell reads the list when the desktop
loads, so a role granted or revoked shows there from the next load on.

## Granting

- **Content Browser.** The access control dialog searches users, groups and
  roles alike; a role is shown with a badge icon and the label *Role*.
- **Provisioning.** An `acl` entry names its principal with `user:`, `group:`
  or `role:` (or `principal:` to resolve any kind):

  ```yaml
  nodes:
    - path: /content/site/draft
      acl:
        - role: site-approver
          privileges: jcr:read, jcr:write
          effect: allow
  ```

- **GraphQL.** `setAccessControl` takes the bare principal name. The read side
  (`accessControl`, `effectiveAccessControl`) reports `isGroup` and `isRole`
  on each principal; `searchPrincipals` returns roles with `isRole: true`.
- **Archives.** Exported entries carry the principal name; on import it is
  resolved in the target installation, so a role must exist there as well.

## Upgrading

Role profiles created by earlier versions carry no `identifier`. The IdP
bundle completes them at start (the path below `/home/roles` becomes the
identifier and `isRole` is set), so existing roles can be used in entries
without any manual step. An id that collides with an existing user or group is
reported in the log; rename one of them before granting.

Earlier versions identified a nested group or role by the last segment of its
path alone (`teamA` for `sales/teamA`). At start the `identifier` of every
group and role profile becomes its hierarchical id, and the earlier value is
kept in `previousIdentifiers`. When a workspace starts, an entry naming an id
that no user, group or role holds any more, and that exactly one group or
role was known by before, is rewritten to that group's or role's current id.
An earlier id that more than one group or role was known by (`teamA` for both
`sales/teamA` and `developers/teamA`) cannot be told apart: such entries are
reported in the log, match nobody, and must be granted again to the intended
group.
