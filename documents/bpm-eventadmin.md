# BPM EventAdmin Bridge

This document describes how the embedded process engine
publishes its runtime lifecycle to the OSGi **EventAdmin** service, so that
other bundles, EIP/Camel routes, GraphQL subscriptions and server-side scripts
can react to process activity **without any BPMN authoring**.

## Overview

Every workspace engine is augmented at build time with a process engine plugin,
`org.mintjams.rt.cms.internal.bpm.event.EventAdminProcessEnginePlugin`, wired in
`WorkspaceProcessEngineProviderConfiguration.createProcessEngine()`. The plugin
installs two complementary, engine-wide hooks — no `extensionElements`,
listeners or service tasks need to be declared in any process model:

| Hook | Mechanism | Covers | History-level dependent? |
|------|-----------|--------|--------------------------|
| `EventAdminBpmnParseListener` | A pre-parse `BpmnParseListener` that attaches execution/task listeners to **every** process, flow node, sequence flow and user task. | Process start/end, every activity start/end, every sequence flow take, full user task lifecycle. | **No** — fires even with `history: none`. |
| `EventAdminHistoryEventHandler` | A `HistoryEventHandler`, composed with the engine's own DB history handler via `CompositeDbHistoryEventHandler`. | Variable instance create/update/delete, incident create/resolve/delete. | **Yes** — these are produced by the engine only at/above the configured level. |

The two hooks have **non-overlapping responsibilities**, so a given occurrence is
published exactly once. Database history persistence is unaffected — the custom
history handler runs *alongside* the standard `DbHistoryEventHandler`.

## Delivery semantics: published on transaction commit

All hooks run **inside** the engine command and its surrounding transaction.
Publishing directly from them would announce work that may still roll back (a
later command failing, an optimistic-locking retry, etc.).

To give consumers a predictable *"only what actually happened"* contract, every
notification is deferred via an engine transaction listener and posted when
the transaction has committed. **Events for a rolled-back transaction are never
published.** Delivery uses EventAdmin's asynchronous `postEvent`, so it never
blocks the engine and never joins the engine transaction.

## Topics

Topics are the product's own names, independent of the engine that runs the
processes, suffixed with an upper-case action:

```
org/mintjams/bpm/<Type>/<ACTION>
```

| Domain | Topic root | Actions |
|--------|-----------|---------|
| Process instance | `org/mintjams/bpm/ProcessInstance` | `STARTED`, `ENDED` |
| Activity (any flow node) | `org/mintjams/bpm/ActivityInstance` | `STARTED`, `ENDED` |
| Sequence flow | `org/mintjams/bpm/SequenceFlow` | `TAKEN` |
| User task | `org/mintjams/bpm/Task` | `CREATED`, `ASSIGNED`, `COMPLETED`, `UPDATED`, `DELETED` |
| Process variable | `org/mintjams/bpm/VariableInstance` | `CREATED`, `UPDATED`, `MIGRATED`, `DELETED` |
| Incident | `org/mintjams/bpm/Incident` | `CREATED`, `RESOLVED`, `UPDATED`, `MIGRATED`, `DELETED` |
| Process file | `org/mintjams/bpm/Deployment` | `DEPLOYED`, `UNDEPLOYED` |

The topics have these names since 0.15.0. Earlier versions named them after
the engine's Java classes; those names are no longer posted.

`Deployment` events are posted when a BPMN file under `/etc/bpm/processes` is
deployed or removed (one event per file, also when a folder is removed),
outside the engine transaction.

## Event properties

Every event carries `workspace` (the originating workspace name). Optional
attributes are **omitted when null** rather than set to `null`. Beyond
`workspace`:

| Topic root | Additional properties |
|------------|-----------------------|
| `ProcessInstance` | `processDefinitionId`, `processInstanceId`, `executionId`, `businessKey`, `tenantId` |
| `ActivityInstance` | `processDefinitionId`, `processInstanceId`, `executionId`, `activityInstanceId`, `activityId`, `activityName`, `businessKey`, `tenantId` |
| `SequenceFlow` | `processDefinitionId`, `processInstanceId`, `executionId`, `transitionId`, `activityId`, `businessKey`, `tenantId` |
| `Task` | `taskId`, `taskName`, `taskDefinitionKey`, `assignee`, `eventName`, `processInstanceId`, `processDefinitionId`, `executionId`, `businessKey`, `tenantId`, `createTime`, `dueDate`, `actor`, `previousAssignee`, `candidateUsers`, `candidateGroups` |
| `VariableInstance` | `variableInstanceId`, `variableName`, `serializerName`, `scopeActivityInstanceId`, `processInstanceId`, `processDefinitionId`, `executionId` |
| `Incident` | `incidentId`, `incidentType`, `incidentMessage`, `activityId`, `causeIncidentId`, `processInstanceId`, `processDefinitionId`, `executionId`, `tenantId` |
| `Deployment` | `path` (the file that was deployed or removed), `type` (`nt:file`) |

Of a task, `actor` is the user on whose behalf the engine ran the command
(the caller of a claim, an assignment, a completion; absent for work the
engine did on its own), `previousAssignee` the user the task was assigned
to before this change when the change is one of the assignee, and
`candidateUsers` / `candidateGroups` the lists of who may claim it.

## On one node, and on every node

In a cluster the events above are posted **on the node that committed the
transaction, and nowhere else**. Whatever acts on them — a route that
leaves a notice, a script that sends mail — therefore acts once, however
many nodes there are.

What a screen shows must change on every node, though: a user connected to
another node waits otherwise. So task, process instance and incident events
are announced a second time under the **view topics**, on every node:

```
org/mintjams/rt/cms/bpm/<Type>/<ACTION>
```

| Engine topic root | View topic root |
|---|---|
| `org/mintjams/bpm/Task` | `org/mintjams/rt/cms/bpm/Task` |
| `org/mintjams/bpm/ProcessInstance` | `org/mintjams/rt/cms/bpm/ProcessInstance` |
| `org/mintjams/bpm/Incident` | `org/mintjams/rt/cms/bpm/Incident` |

The view topics have a root of their own: a subscription to
`org/mintjams/bpm/*` takes in everything below it, and must not receive the
per-node copies as well.

A view event carries the same properties as JSON values: a date is an ISO
8601 string, a text is cut at 500 characters. It is posted on the
committing node and sent to the others over the cluster connections
([`clustering.md`](clustering.md), *Signals*), which costs no repository
session. Activity, sequence flow and variable events have no view topic:
there are too many of them, and no screen follows them.

| Listen to | For | Delivered |
|---|---|---|
| the engine topics | acting on what happened: notices, mail, calling another system | once per cluster, on the committing node |
| the view topics | showing what happened: a list, a count, a card of the Dashboard | on every node, to whoever is connected; an event may be lost while a node is disconnected |

A view event is a hint that something changed, never a record: read the
state again rather than trust the payload, and do not act on it — an
action would run once per node. The GraphQL subscriptions `taskAssigned`,
`taskCompleted`, `taskUpdated`, `processStarted` and `processEnded`, and
the Dashboard ([`webtop-dashboard.md`](webtop-dashboard.md)), listen to the
view topics; the task notices
([`webtop-notifications.md`](webtop-notifications.md)) to the engine topics.

A standalone deployment posts both, on its one node.

## Interaction with the `history` level

Lifecycle and flow events (process, activity, sequence flow, user task) are
emitted via parse-listener-injected execution/task listeners and are therefore
**independent of the history level** — they are published even with
`history: none`.

Variable and incident events ride the engine's history event stream, so they
follow the configured level (see `bpm-configuration.md`):

- `none` — variable/incident events are **not** produced.
- `activity` — variable/incident events are **not** produced (the engine
  produces history for processes, activities and tasks only).
- `audit` (default) — variable create/update/migrate/delete events are
  produced. Incident events are **not**.
- `full` — incident events are produced as well: the engine creates incident
  history only at this level, so subscribing to incidents needs
  `history: full`. It additionally records the variable-update *detail*
  stream; the bridge
  deliberately ignores the extra `UPDATE_DETAIL` record so a single value change
  still yields at most one `VariableInstance/UPDATED` event.

## Consuming the events

Register an OSGi `EventHandler` (or use the existing CMS scripting/EIP event
facilities) with an `event.topics` filter. Wildcards are supported by
EventAdmin, e.g.:

```
org/mintjams/bpm/ProcessInstance/*
org/mintjams/bpm/Task/*
org/mintjams/bpm/Incident/*
```

## Related code

- `org.mintjams.rt.cms.internal.bpm.event.EventAdminProcessEnginePlugin`
  — installs both hooks into the engine configuration.
- `org.mintjams.rt.cms.internal.bpm.event.EventAdminBpmnParseListener`
  — injects process/activity/sequence-flow/user-task listeners.
- `org.mintjams.rt.cms.internal.bpm.event.EventAdminHistoryEventHandler`
  — bridges variable and incident history events.
- `org.mintjams.rt.cms.internal.bpm.event.BpmEventDispatcher`
  — topic/property conventions and commit-time dispatch.
- `org.mintjams.rt.cms.internal.bpm.WorkspaceProcessEngineProviderConfiguration`
  — registers the plugin while building the engine.
