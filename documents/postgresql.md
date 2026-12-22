# PostgreSQL settings

What a PostgreSQL server needs to be set to for MintJams CMS: how many
connections the CMS opens, and the formula for `max_connections`. It applies
to a cluster and to a single node whose databases are in PostgreSQL. The
embedded H2 database needs none of this.

## In short

```
max_connections >= N x W x (maxSessions + 14) + R + A
```

| Symbol | Meaning |
|---|---|
| `N` | Nodes that run at the same time |
| `W` | Workspaces of the repository, `system` included |
| `maxSessions` | `org.mintjams.jcr.workspace.maxSessions`: 32 by default and at the least (128 by default up to version 1.2.0) |
| 14 | 4 connections of the repository outside its sessions, and 10 of the process engine |
| `R` | Connections PostgreSQL keeps back: `superuser_reserved_connections` (default 3) plus `reserved_connections` (PostgreSQL 16 and later, default 0) |
| `A` | Connections for everything else: `psql`, `pg_dump`, monitoring, other applications. 10 is a good start |

For a workspace whose `bpm.yml` says `enabled: false`, count
`maxSessions + 4`.

With `R` = 3 and `A` = 10:

| Nodes | Workspaces | `maxSessions` | `max_connections` at least |
|---|---|---|---|
| 1 | 1 | 32 (default) | 59 |
| 1 | 1 | 128 | 155 |
| 1 | 2 | 32 (default) | 105 |
| 2 | 1 | 32 (default) | 105 |
| 2 | 1 | 128 | 297 |
| 2 | 3 | 32 (default) | 289 |
| 3 | 2 | 64 | 481 |

**The default `max_connections` of 100 is enough for one node with one
workspace at the default `maxSessions`.** With a second node, a second
workspace or a higher `maxSessions`, raise it first.

## Where the connections come from

Per node and workspace:

| Pool | While idle | At most |
|---|---|---|
| Content repository (`jcr_<workspace>`) | 2 to about 10 | `maxSessions` + 4 |
| Process engine (`bpm_<workspace>`) | up to 5 | 10 |

- **Every session holds one connection**, whoever it belongs to: a user, a
  service user or the system. They share one pool.
- **The 4 others** serve short work that takes a connection without a
  session: reading the access control entries, and the leases and the
  heartbeat of a cluster.
- **The pool opens connections as they are needed.** One that has not been
  used for two minutes is closed again, down to 2. The regular background
  work keeps a few more in use, most of all in the `system` workspace. The
  number of CPU cores makes no difference.
- **`max_connections` has to cover the "at most" column**, not the idle one.
  Under load the pool really grows that far.

## Why the pool does not run dry

A session first waits for one of the `maxSessions` places, and only then
takes its connection. Sessions therefore never hold more than `maxSessions`
connections, and the 4 others are always left for work without a session. That
work opens no session while it holds its connection, so it always finishes
and gives the connection back. Under load requests wait for each other; they
do not block each other for good.

When all places are taken, the next request waits up to 10 seconds and then
fails with "JCR session login timed out." Places for sessions opened by work
that already holds one are kept back; see
[database-migration.md](database-migration.md#before-you-start).

This only holds while the server grants the connections. When
`max_connections` is too low, the CMS cannot open what its pool allows, and
requests fail under load with "too many clients already" or "remaining
connection slots are reserved".

At the start of a workspace the CMS compares its pool with the server and
warns in the log when the server cannot take even that one pool, as here with
`maxSessions` 128 on a server with the default `max_connections`:

```
The JCR workspace 'system' may open up to 132 database connections, but the
database server takes only 97. Under load, requests will fail. ...
```

No warning does not mean that the setting is high enough: the other
workspaces, the process engine and the other nodes are not part of the
comparison. Use the formula.

## Choosing the values

1. Choose `maxSessions`. The default of 32 suits ordinary use; choose more for many large
   downloads at once or pages that wait long on another service.
2. Work out `max_connections` with the formula, for the nodes and workspaces
   you expect to have. Creating a workspace adds `N x (maxSessions + 14)`.
3. Check the memory. Every connection is a server process of several MB, and
   each may use `work_mem` more than once in a query. When the number gets
   into the several hundreds, lower `maxSessions` rather than raise
   `max_connections` further.

In `postgresql.conf`, for two nodes, one workspace and `maxSessions` 32:

```
max_connections = 110
```

or for the `postgres` container image:

```yaml
services:
  db:
    image: postgres:16
    command: ["postgres", "-c", "max_connections=110"]
```

Changing `max_connections` needs a restart of PostgreSQL.

## `max_locks_per_transaction`

Leave it at its default (64).

The server's lock table has room for about

```
max_locks_per_transaction x (max_connections + max_prepared_transactions)
```

locks. Up to version 1.2.0 the CMS kept one of them for nearly every node it
wrote until the save was over. The first start, which places about 900 files
with their folders and properties in one save, needed more than 12,000 and
failed with "out of shared memory" at the default of 6,400, unless
`max_locks_per_transaction` was raised to 256. Later versions let go of each
at once; the first start then stayed below 100. **On version 1.2.0 and
earlier, set it to 256** (it needs a restart).

## Checking a running server

The connections of the CMS, by database:

```sql
SELECT datname, state, count(*)
  FROM pg_stat_activity
 WHERE datname LIKE 'jcr\_%' OR datname LIKE 'bpm\_%'
 GROUP BY datname, state
 ORDER BY datname, state;
```

The connections in use, and what ordinary users can have:

```sql
SELECT (SELECT count(*) FROM pg_stat_activity WHERE backend_type = 'client backend') AS in_use,
       current_setting('max_connections')::int
       - current_setting('superuser_reserved_connections')::int
       - coalesce(current_setting('reserved_connections', true)::int, 0) AS available;
```
