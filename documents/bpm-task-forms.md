# BPM Task Forms — the `TasksFormHost` bridge

A task form (`operaton:formKey`) is user-authored HTML stored in the CMS. The
Tasks app loads it into a **same-origin, non-sandboxed** iframe and publishes a
bridge object the form calls directly:

```js
const host = window.parent.TasksFormHost;
```

There is no postMessage RPC and no serialization boundary: the bridge hands the
form the live GraphQL client and the BPM / CMS / IdP service facades the Tasks
app already built, running as the signed-in user. Server-side authorization
(process engine + JCR ACLs) is the only thing gating what a form can do — the method
list is convenience, not a security boundary. **Deploying a form is as
privileged as deploying an app**; the JCR write ACL on the form node is the
trust boundary.

Implementation: `webtop/src/webtop/apps/tasks/app.ts` (`buildFormHost()`).

## Versioning

`host.version` is bumped whenever the shape changes incompatibly, so a form can
refuse to run against a host older than it expects.

| Version | Change |
|---------|--------|
| 1 | Initial bridge. |
| 2 | `notifyReady()` became **mandatory** — the host holds a loading overlay over the frame until the form calls it. A version 1 form never calls it and sits behind the overlay until the watchdog fires. |
| 3 | Adds app launch: `listApps()`, `openApp()`, `openFile()`. Purely additive; every version 2 form keeps working. |
| 4 | Adds `watchNode(path, listener, deep?)`. Additive as well. |
| 5 | Adds `startSaveDrag(event, items, options?)` and `endSaveDrag()`. Additive as well. |
| 6 | Adds `popupAdapter`: the menus of `wt-select`, `wt-autocomplete` and `wt-combobox` are drawn by the shell, over the window. Additive as well. With platform 0.10.0. |

```js
if (!host || host.version < 3) throw new Error('Tasks host is too old for this form');
```

## Who may start a process

The read access of the **start form** decides it. Take the read access of the
form's node (or of its folder) away from everyone and give it to the groups,
roles or people who may start the process: the others no longer see the process
in the start list of the Tasks app, and `startProcess` refuses them with
`FORBIDDEN`, whichever client calls it. By default everyone who signs in may
read `/etc/bpm/forms`, so a process is open to all until its form is closed.

- Only access that is **denied** closes a process. One whose form file is
  missing stays in the list, and opening it says that the form was not found.
- A process without a start form is not checked: it is not in the start list,
  and there is nothing to set an access on. Give it a start form to limit who
  starts it.
- Routes (`bpm:startProcess`) and scripts that start a process through the
  engine are not checked. Neither are the steps after the start: who does a
  task is the matter of its assignee and candidates.
- Each version of a process is checked against the form it names itself.
- A provisioning descriptor is applied before the files are placed, so at a
  first installation it cannot set the access of a form file, which is not
  there yet. Let it create the folder (`primaryType: nt:folder`) and close
  that. When others do the tasks of the process, keep the start form in a
  folder of its own: the assignees have to read the forms of their tasks.

`ProcessDefinition.startFormReadable` in GraphQL tells a client the same:
`false` when access to the form is denied, `null` without a start form.

The forms of the processes that come with the platform (installing and
uninstalling a package, applying provisioning descriptors, rebuilding the
search index and removing old chat messages) are closed to everyone but
administrators.

## Who may change a process or a task

The engine itself checks no permission, so the GraphQL API does, for every
client:

| Operation | Who |
|-----------|-----|
| `completeTask`, `addTaskComment`, `setTaskVariables`, `unclaimTask`, `setTaskAssignee`, `assignTask`, `delegateTask` | The assignee of the task, an administrator or a supervisor |
| `claimTask` | The candidates of the task (users, and the members of its candidate groups or roles), an administrator or a supervisor; everyone when the task names no candidate |
| `setProcessVariables` | The assignee of an open task of the process, an administrator or a supervisor |
| `deployProcess`, `deleteDeployment`; suspending, activating, cancelling, deleting and migrating processes; retrying, resolving and annotating incidents; `processDefinitionXml`, `activityHistory`, `incident` | Administrators: these are the operations of the BPM Console |

Reading a task (`task`) or the variables of a process (`processInstance`; the
host's `getTaskVariables()`, `getTaskWithVariables()` and `getProcessVariables()`) is
for those involved in it, and is refused to others with `FORBIDDEN`: who started
the process, who holds or held a task of it, the candidates of its open tasks
(everyone while a task that nobody holds names no candidate), an administrator
or a supervisor. A form thus shows its values to a candidate before the task is
claimed. The lists (`tasks`, `processInstances`) carry no variables.

The task list (`tasks`) shows an administrator and a supervisor every open task.
Anyone else gets their own tasks, those they are a candidate for (also while
another candidate holds them, so that one sees who is on it) and those that
nobody holds and that name no candidate. In the Tasks app that is "All";
"Available to claim" (`claimableBy`) is what the user can claim now. The task
events go to every client as the signal to query again, without the subject,
the records and the comments of the process.

A candidate claims a task before the form writes variables
(`host.claimTask()`), as before completing it. Routes and scripts that use the
engine directly are not checked.

## Method summary

| Group | Members |
|-------|---------|
| Environment | `workspace`, `webtopBaseUrl` |
| Popups | `popupAdapter` |
| GraphQL | `graphql`, `createGraphQLClient(workspace)`, `bpm`, `cms`, `idp` |
| Context | `context`, `theme`, `localization`, `currentUser`, `commentsEnabled`, `subscribe(listener)` |
| Readiness | `notifyReady()`, `activate()` |
| **App launch** | **`listApps()`, `openApp(appId, options?)`, `openFile(path, opts?)`** |
| Identity | `getUser(username)` |
| Localization | `translate(id, params?, fallback?)`, `formatTemplate(template, params?)`, `getI18nMessages(prefix?)` |
| Process start (`start` mode) | `getProcessDefinition()`, `startProcess(opts?)` |
| Task operations | `getTask()`, `getTaskWithVariables()`, `getTaskVariables()`, `setTaskVariables()`, `getProcessVariables()`, `setProcessVariables()`, `claimTask()`, `unclaimTask()`, `setAssignee()`, `completeTask(variables?, { comment }?)` |
| Comments | `addComment(message)`, `getComments()` |
| CMS convenience | `getNode(path)`, `listChildren(path, opts?)`, `setNodeProperty()`, `readNodeText(path)`, `watchNode(path, listener, deep?)` |
| Drag to save | `startSaveDrag(event, items, options?)`, `endSaveDrag()` |

Task, process and CMS values come back as deep copies (plain JSON data), so a
form can never mutate the host's list or selection through a returned
reference. The service facades (`graphql`, `bpm`, `cms`, `idp`) are the
deliberate exception — they are the live objects, which is the point of them.

`notifyReady()` is required — see the doc comment on the method. Call it on
failure paths too, once the form has rendered its own error state.

In task mode, `context.task` also carries `app` (the relPath of the app the
process belongs to) and `subject` (the process's subject, rendered in the
user's language) — see [`bpm-subjects-and-records.md`](bpm-subjects-and-records.md).
The Tasks app shows both above the form, so a form need not repeat them.

### Comments

What a person writes at a task - the comment given with a decision, a note
for whoever takes the task over - is kept as a **comment** of the task
(the engine's `TaskService.createComment`), written by that person with the time,
never as a process variable. The Tasks app's history shows each comment at
the step and among the operations of the person who wrote it.

- `commentsEnabled` (also `context.commentsEnabled`) is false when the
  workspace keeps no comments (BPM history level `none`). A form then shows
  no comment field.
- `completeTask(variables, { comment })` writes the comment and completes the
  task in one transaction. A blank comment writes none; a comment while
  comments are off is refused.
- `addComment(message)` leaves a comment without completing the task (the
  assignee only). The Tasks app offers the same in its form bar.
- `getComments()` lists the comments of the task's process, oldest first:
  `{ id, time, userId, userDisplayName, taskId, message }`, `taskId` null for
  one written on the process itself.

When the process needs the words as well (a script after the task that puts
them on a record of its own, or sends them on), pass them once more as a
**transient** variable, which the process sees until it next waits and never
stores:

```js
const comment = host.commentsEnabled ? text.trim() : '';
await host.completeTask([
	{ name: 'decision', value: 'approve' },
	{ name: 'approverComment', value: comment, valueInfo: { transient: true } },
], { comment });
```

A transient variable cannot take the name of a stored variable of the same
scope (the engine refuses it), so give it a name the process never stored.

The task list reloads itself on every task event of the workspace. When the
task a form is open for is completed elsewhere (another app, another person)
it leaves the list and its form is closed; when it is still there but was
reassigned or changed, the form gets a `context` announcement with the new
assignee and revision instead.

## Dropdowns that leave the frame

A form is a document in a frame, and a menu the form draws itself ends at the
frame's edge: a dropdown near the bottom of the form is cut off. From host
version 6 the menus of the wt-* components are drawn by the shell instead, as
they are in an app, over the window and anything else on the screen.

`host.popupAdapter` is the adapter those components open their menus with.
The form bundle takes it by itself:

```js
const { VDOM, initUi } = await import(new URL('ui/wt-ui.esm.js', host.webtopBaseUrl).href);
await initUi();                       // the host's popup adapter, when it has one
```

so a form written for an older host gets the shell's menus without a change,
and the same form on an older host (below 6) draws them inline as before.
`initUi({ popupAdapter: undefined })` keeps them inline on purpose - needed
only for a `wt-select` that draws its options with the `option` slot, which
the shell's menu does not show.

| Component | For |
|-----------|-----|
| `<wt-select v-model :items>` | One of a short list: `[{ value, label, disabled? }]`. |
| `<wt-autocomplete :search @pick>` | A text input whose matches open as the user types; choosing one is the answer. |
| `<wt-combobox v-model :search>` | A value that is clicked to change it: the field becomes an input with matches under it, a check button that takes the new value and an × that leaves the old - the MIME type of the Inspector. With `strict` only one of the matches may be taken; without it any text. `allow-empty` lets an empty input be taken as `''`; `label` is what the field shows for the value. See `webtop/src/webtop/ui/wt-combobox.ts`. |

```html
<wt-combobox v-model="zone" :label="zoneLabel" :search="findZones" :delay="0"
    strict allow-empty :placeholder="defaultZoneLabel"
    @change="applyZone($event.detail)"></wt-combobox>
```

`search(keyword)` answers `[{ value, label, description?, icon? }]`, at once
or as a promise; it is called with `''` when the field is opened, for the
first choices. A match that is clicked only fills the input: the value
changes when the check button or Enter confirms it.

A menu the form left open is closed when the form goes away. While a menu is
open, a click outside it closes it first, as with every menu of the shell.

## App launch

The drill-down a review step usually wants: *"show me the order this approval is
about"*. The Webtop shell owns window creation; the bridge validates the request
and hands it over through the same messages Content Browser uses for a
double-click.

### `listApps(): AppInfo[]`

The installed apps as plain data. Use it to resolve an id by title or category
rather than hard-coding a UUID that differs per deployment.

```js
const orderApp = host.listApps().find(a => a.title === 'Order Manager');
```

| Field | Description |
|-------|-------------|
| `id` | Application id (`identifier` in `app.yml`). |
| `title` | Display title. |
| `category` | App-menu category id, or `null`. |
| `editor` | True when the app is registered as an editor for content types. |
| `contentTypes` | MIME patterns the editor claims (`text/*` wildcards allowed). |
| `singleton` | True when only one instance may run at a time. |

### `openApp(appId, options?): void`

Launches an app by id, optionally handing it a launch payload.

```js
host.openApp(orderApp.id, { view: 'order', orderId: task.businessKey });
```

`options` arrives at the target app as the second argument of its
`window.appLaunch(instance, options)` (see
[webtop-app-windows.md](webtop-app-windows.md)). One key is consumed by the shell:
`options.initialWindowState` (`{ x, y, width, height }`) places the window
verbatim instead of cascading it. Every other key is the target app's own
business.

Throws when `appId` is empty or unknown. Otherwise fire-and-forget: the new
window has its own lifecycle, so there is nothing to await and nothing to
return.

**Singleton apps are re-targeted, not duplicated.** If the app is already
running, the shell focuses the existing window and sends it
`{ type: 'app-reopen', options }` instead of opening a second one — a form
button clicked repeatedly lands on one window rather than a stack of them. Apps
that do not handle `app-reopen` still get focused.

### `openFile(path, opts?): Promise<void>`

Content Browser's double-click, addressable from a form.

```js
await host.openFile('/content/orders/4711/invoice.pdf');
```

Both parts of the resolution are optional and filled in when omitted: the MIME
type from the node itself, the app from the editors registered for that type,
as Content Browser picks it (an exact type before a `text/*` wildcard). Pass
`opts.appId` to force a specific editor, or `opts.mimeType` to use that type
instead of the node's.

The target app receives `{ path, mimeType }` as its `appLaunch` options. The
form's window makes the request, as `instance.open` does (see
[webtop-app-windows.md](webtop-app-windows.md)): a singleton app already
running is brought to the front and given the file, as with `openApp()`.

It resolves once the window is opened, not when the app is up. Throws on an
empty path, a node that does not exist (or that the user cannot read), an
unknown `appId`, or no editor for the content type.

## Watching a node

### `watchNode(path, listener, deep?): () => void`

Calls `listener(path)` whenever the node at `path` changes — its content or
its properties; with `deep`, any node below it as well — over the shell's
change stream. What changed is not said: read the node again. Changes the
form made itself are reported too, so a form that saves and watches the same
node compares what it reads with what it wrote.

The returned function ends the watch. Every watch a form started also ends
when the form goes away (another task is selected, the form is reloaded), so
a form need not clean up after itself.

```js
const unwatch = host.watchNode(rowPath, async () => {
  const text = await host.readNodeText(rowPath);
  if (text !== shown) show(text);
});
```

To edit a memo file in a form, load the Memo app's editor,
`ui/wt-memo.esm.js` (`documents/webtop-memo-editor.md`), beside wt-ui.

## Drag to save

### `startSaveDrag(event, items, options?): void` / `endSaveDrag(): void`

Lets the user drag files out of the form to where they should be saved: a
folder of the Content Browser, in the repository or in a drive, or the
Desktop (its background, or a folder icon). Call `startSaveDrag` from the
`dragstart` of a `draggable` element and `endSaveDrag` from its `dragend`.
What a drop does there — the conflict dialog, the progress, the jobs that
send to a drive — is the receiver's; see `webtop-save-as.md`, *Save drags*.

```js
// A file the process made, in the repository: copied on the server.
onFileDragStart(event, file) {
  host.startSaveDrag(event, [{
    name: file.name, mimeType: file.mimeType, size: file.size,
    source: { kind: 'node', path: file.path },
  }]);
},
// A file the form makes itself, only when it is dropped.
onCsvDragStart(event) {
  host.startSaveDrag(event, [{
    name: 'summary.csv', mimeType: 'text/csv',
    source: { kind: 'lazy', provide: async () =>
      ({ kind: 'blob', blob: new Blob([await buildCsv()], { type: 'text/csv' }) }) },
  }]);
},
onDragEnd() { host.endSaveDrag(); },
```

| Item field | |
| --- | --- |
| `name`, `mimeType` | The file's name and type. |
| `size` | Bytes, when known: the progress uses it. |
| `source` | `{ kind: 'node', path }` — a file of the repository in this workspace, which the user can read; nothing passes through the browser. `{ kind: 'blob', blob }` — bytes in the form, sent in chunks. `{ kind: 'lazy', provide }` — a function answering one of the two, called the moment the file is dropped: for what is made only when wanted, or heavy to make. |
| `saveTo` | Optional: `{ repository?, cloud? }`, functions with which the form writes the file on the server itself (through its own GraphQL, say). Give a `source` as well. See *Save drags* in `webtop-save-as.md` for what they are given and must keep to. |

`options` takes `targets` (where the drag may land: `repository`,
`cloud:google`, `cloud:microsoft`; everywhere when left out), `convert`
(`google-document`) and `saveAsToken` (the receiver then answers on the
`webtop-save-as` BroadcastChannel with `save-as-complete`, the token, and the
saved `path`, `name`, `mimeType` and `cloud`; `items` lists them all when
there is more than one).

The items are live objects (a `Blob`, functions), so they are not copied to
plain data. A form that goes away (another task is selected) leaves no drag
behind: the host ends it. A `Blob` the form made is still saved after the
form has gone, but `provide()` runs in the form: if the form goes away before
it answers, that file is not saved, and the receiver's progress waits until
it is stopped. Keep `provide()` short, or make the file before the drag.

## App launch: the receiving side

### Receiving side (the launched app)

```js
window.appLaunch = async (instance, options) => {
  if (options?.view === 'order') await openOrder(options.orderId);
  if (options?.path) await openDocument(options.path, options.mimeType);
  instance.notifyLaunched();
};

// Singleton apps: handle re-targeting from a second launch request.
window.addEventListener('message', (e) => {
  if (e.origin !== location.origin) return;
  if (e.data?.type === 'app-reopen') routeTo(e.data.options);
});
```

## Worked example

A commerce approval form with a link to the order screen:

```html
<button id="show-order" type="button">Show order</button>
<script type="module">
  const host = window.parent.TasksFormHost;
  if (!host || host.version < 3) throw new Error('Tasks host is too old');

  try {
    const task = host.getTask();
    const orderApp = host.listApps().find(a => a.title === 'Order Manager');

    document.querySelector('#show-order').addEventListener('click', () => {
      if (!orderApp) return;
      host.openApp(orderApp.id, { view: 'order', orderId: task.businessKey });
    });
  } finally {
    // Always signal, success or failure, or the user waits out the watchdog.
    host.notifyReady();
  }
</script>
```
