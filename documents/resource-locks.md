# Resource locks

This document describes the JCR lock: what it guarantees, how it behaves when
the holder dies, and where it belongs.

A lock protects **a specific resource against concurrent mutation**. Two
editors must not overwrite each other; a document being processed must not be
edited underneath the processor. That is what a lock is for.

> **Serializing a recurring task is a different question, and it has a different
> answer.** "This work runs on one node only" is a property of the route that
> drives the work, taken at the top of the route — in the first script node
> with `tryLock`, or with `cms:lock` — and enforced before the work begins, not
> something buried in the middle of the work. The mechanism is the same lock
> described here; where it is taken is what differs, and it decides whether a
> reader can see from the route what is serialized. See
> `documents/eip-session-lifecycle.md` §6.

## Design

Lock state lives in the workspace database (`jcr_locks`), so it follows the
deployment automatically: node-local when standalone, shared by all nodes when
clustered. The same code gives in-JVM exclusion and cluster-wide exclusion with
no mode-specific branch.

The platform's own bootstrap and maintenance work (workspace startup, blob
cleanup, content deployment) is serialized by a different, purely internal
mechanism (`ClusterLeaseStore`, `jcr_cluster_locks`) — see
`documents/clustering.md`. The two are separate by design: one is repository
infrastructure, the other is an application-level guarantee, and they share
neither tables nor lock names.

## Two modes, and why the choice is never implicit

| | Session-scoped | Persistent (open-scoped) |
|---|---|---|
| `isSessionScoped` | `true` | `false` |
| Released by | The owning session closing, or an explicit unlock | An explicit unlock only |
| Token inheritance | The acquiring session alone holds the token | Any session of the same principal inherits it |
| Timeout | Recommended: bounds how long a crashed owner blocks the resource | Usually omitted, meaning no expiry |
| Typical use | A critical section within one unit of work | Content held across requests while someone edits it |

The inheritance rule is what makes each mode usable. A persistent lock outlives
the session that took it, so its token has to be inheritable — otherwise nobody
could ever release it. A session-scoped lock means "held by that one session", so
its token stays with the acquiring session: inheriting it would let a second
session running as the same user unlock, and write through, a critical section
somebody else is inside. Since almost all service work runs as the same service
user, that is not a hypothetical.

Because the lifecycles differ this much, state `isSessionScoped` on every
`cms:lock`, even where its default (`false`, a persistent lock) is what you want.

## A file is always locked deep

A file's content is not on the file node: it is the `jcr:data` of its
`jcr:content` child, where its MIME type, encoding and custom properties live
too. A shallow lock covers the locked node alone (JSR-283), so a shallow lock
on a file leaves its content writable by anyone, and the JCR layer applies
the specification as it stands.

The platform therefore locks a file deep, whatever was asked: GraphQL
`lockNode`, the Resource API's `lock` / `tryLock` and the EIP `cms:lock` all
apply the rule (`JcrAction.isDeepLock`). A folder is locked as asked — the
folder alone, or with `isDeep` everything beneath it as well; Webtop offers
both ("Lock" and "Lock Including Contents"), and locks a file deep.

A lock taken shallow on a file before this rule is still honoured on the way
in: Resource writes, GraphQL `setProperties`, uploads that replace a file and
the MCP `write_file` / `edit_file` check the lock of the file node itself
(`JcrAction.checkLock`) before they write its content. The check refuses the
write unless the session holds the lock's token — an open-scoped lock's
token is held by every session of its owner, a session-scoped lock's by the
session that took it alone.

An open-scoped lock is released by its owner — or by an **administrator**
(the `administrator` role), on the owner's behalf: when an administrator
unlocks, the session takes the lock's token and releases the lock (GraphQL
`unlockNode`, the Resource API's `unlock`, *Unlock* in the Content Browser).
This is the way out when the owner is away or has been deleted; deleting a
user does not release the locks the user held. The token is taken at the
unlock and not before, so a write by an administrator to a node someone else
locked is refused like anyone's: unlock first. A session-scoped lock is not
released this way; it goes with its session or its timeout.

The Webtop follows the same rule in the context menu of the Content Browser
and in the Inspector: *Unlock* is disabled for a lock the user cannot
release, and an administrator is asked to confirm before a lock of another
user is released. In a selection of several items, only the locks the user can
release are released.

## Timeouts

A timeout bounds how long a crashed owner — process kill, OOM, power loss, cases
where the session never closes — can keep the resource. A lock past its timeout
is treated as free and reclaimed atomically by the next claimer; the stale row is
pinned by its token, so a lock refreshed or re-acquired in the meantime is never
clobbered.

**A timeout is not a budget for how long the work may take.** A holder that is
still alive extends its lease:

```groovy
javax.jcr.lock.LockManager lockManager =
        repositorySession.adaptTo(javax.jcr.Session.class).getWorkspace().getLockManager()
lockManager.getLock("/var/locks/<name>").refresh()  // restarts the timeout
```

Nothing refreshes a lock in the background. A route whose work may run longer
than its timeout refreshes from the Groovy that does the work —
`lockFile.getLock().refresh()` once per round of a loop, as the commerce queue
routes do, with the timeout sized for one round. So the timeout is the window
within which another node may take over after this one dies, and the refresh
is what keeps a live run inside it.

## The `/var/locks` convention

Lock resources that do not correspond to a content node live under `/var/locks`,
one folder per name. The folder is empty content — its only job is to carry the
lock.

`nt:folder` does not inherit `mix:lockable`. A folder or file created through
the Resource API carries the mixin from the start; one created by other means
(provisioning, `JCRs`) gets it from the Resource API's `lock` / `tryLock` on
the first lock, which saves the mixin before taking the lock — only when that
is the session's sole pending change, so that locking never commits work the
caller has not committed; otherwise the first lock is refused with
"commit the session before locking it for the first time". A route creates
the target, commits, and then locks it:

```groovy
def lockFile = context.session.getResource('/var/locks/nightly-report');
if (!lockFile.exists()) {
    lockFile.getParent().getOrCreateFolder();
    lockFile.createFile();
    context.session.commit();
}
def locked = lockFile.tryLock(false, true, 600);
```

Creating content and locking it are separate steps, with a commit between
them: JCR refuses to lock a node whose session has unsaved changes beneath the
target. `cms:lock` adds no mixin, so a target meant for it has to be locked
once through the Resource API first, or created with `mix:lockable` by other
means.

Access control on `/var/locks` decides who can take these locks: grant the
service users that run scheduled work write access there.

## Semantics

| Property | Behaviour |
|----------|-----------|
| Acquisition | Atomic: the lock row insert is guarded by the primary key on the locked item, so of N concurrent claimers exactly one wins |
| Normal release | An explicit unlock, or — for a session-scoped lock — the owning session closing |
| Crash release | The timeout: a lock past `lock_created + timeoutHint` is treated as free; the next claimer reclaims the stale row atomically |
| Timeout accounting | `Lock.getSecondsRemaining()` reports the real remaining time (`Long.MAX_VALUE` when there is no timeout); `Lock.isLive()` follows it; `Lock.refresh()` restarts it |
| Transactions | The lock row is written through a dedicated system session, so a lock survives a rollback of the work it protects and is released when the session closes |
| Scope | Workspace-wide: standalone, all sessions in the JVM; clustered, all sessions on all nodes |
| Observability | Acquisition, refresh and release are journaled (`LOCKED` / `LOCK_REFRESHED` / `UNLOCKED`) and visible in `jcr:lockOwner` on the resource; the `jcr_locks` table shows every held lock |

### Versions, moves and copies

- **A checked-in node can be locked and unlocked.** A lock is not part of
  what a version records, so neither needs a checkout; `mix:lockable` is the one
  mixin that can be added to a checked-in node, for the first lock on it.
  Cancelling a checkout and restoring a version leave the lock where it is, and
  the node `mix:lockable`.
- **A lock follows its node when the node is moved or renamed**, as do the
  access control entries set on it: both are kept with the node, not with the
  path. The same holds for everything below a folder that is moved. A deep lock
  of a folder, and entries a node inherits, belong to the folder: after the move,
  those of the new place apply.
- A node locked by somebody else cannot be moved, nor can anything be moved
  into a folder somebody else has locked deep.

## Java API

```java
LockManager lockManager = session.getWorkspace().getLockManager();
try {
    Lock lock = lockManager.lock("/var/locks/nightly-report", false, true, 600, null);
    try {
        // critical section
    } finally {
        lockManager.unlock("/var/locks/nightly-report");
    }
} catch (LockException held) {
    // somebody else holds it
}
```

`timeoutHint` is in seconds, per the JCR specification. `Long.MAX_VALUE` (or the
Resource API's `timeoutSeconds <= 0`) means no timeout — appropriate for
interactive content locking, and the wrong choice for a guard, where it would
leave a crashed holder blocking the resource forever.

## Clustering caveat

Cluster-wide exclusion depends on the nodes sharing a database. Enabling
clustering without a shared `jdbcURL` silently degrades to per-node exclusion:
each node takes the lock in its own database and every node believes it won.
There is no detection for this — see `documents/clustering.md`.
