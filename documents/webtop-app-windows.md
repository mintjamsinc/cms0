# Webtop app windows

An app of the Webtop runs in a window of the desktop: a frame that shows the
app's own page. This document says what that frame is, what the page may use
in it — the camera, the microphone, the screen, full screen, sound — how a
window is started, sized and closed, and what the app and the shell tell
each other.

## The window is a frame

The content of a window is an `<iframe>` whose address is the app's page,
`apps/<app folder>/index.html`, served from the Webtop's own origin. The
frame is **not sandboxed**: the page runs in the user's session, with the
user's rights, and reaches the shell's objects directly — which is how it
gets its `instance` (below). An app is therefore trusted like the Webtop
itself; only what an administrator installs, with the Webtop or as a
package, becomes one ([packages.md](packages.md)).

The address carries no `?v=`: the browser asks each time whether the page
has changed, so an upgraded app is loaded anew rather than from the
browser's cache, and an app that did not change answers "not modified".

## Apps and the runtime

An app does not carry the Webtop's code. The Webtop serves it at run time,
as the **runtime** in `runtime/` beside `apps/`, the way an operating system
serves its libraries to the programs it runs. An app's own files hold only
the app, so a change to the Webtop changes no app's files.

The page loads the runtime's start script before any module script:

```html
<title>…</title>
<script src="../../runtime/boot.js"></script>
```

`boot.js` adds an import map to the page. With it, a module script of the
app imports the Webtop's modules and ichigo.js by name:

| Name | What it is |
|---|---|
| `@webtop/runtime/<path>.js` | a module of the Webtop, by its path in the Webtop's source (`@webtop/runtime/ui/index.js`) |
| `@mintjamsinc/ichigojs` | ichigo.js, with which the Webtop's components (`wt-*`) are made |

Every app gets the same copy of these, so a module the Webtop already
loaded for one window is taken from the browser's cache for the next one.

The runtime serves no other library. Any other library an app uses — a
code editor, a rich-text editor, a chart library — is the app's own (see
"Building an app"). The Webtop neither hands an app an object of such a
library nor takes one from it, so an app may use whichever version it
needs.

The supported interface of the Webtop is the `instance` an app receives
(below) and what the Webtop's documentation names. The other runtime
modules are the Webtop's internals: an app can import them, but they may
change in any release of the Webtop, and an app that uses them may stop
working with it.

### Caching

| File | Address | When the browser fetches it again |
|---|---|---|
| the app's page (`index.html`, a widget's page) | without `?v=` | it asks each time; the answer is "not modified" until the app changes |
| `runtime/boot.js` | without `?v=` | it asks each time; the answer is "not modified" until the Webtop changes |
| runtime modules and ichigo.js | `?v=` and the Webtop's build version, written in the import map | never; a new Webtop writes a new version into the map |
| the Webtop's CSS and components (`assets/css/webtop-app.css`, `vendor/…`) | without `?v=` | it asks each time, as for `boot.js` |
| the app's own files | `?v=` and the value the app's build writes into its page | when the page names a new value |

An app therefore runs with the Webtop that is installed, without being
rebuilt when the Webtop changes.

The value an app's files carry is the app's own, never the Webtop's. The
apps that come with the Webtop are stamped by its build with a value made
from the app's own files, so an app whose files did not change keeps its
value, and its bytes, whatever else changed. An app built elsewhere chooses
its own value the same way, or names its files without `?v=` and lets the
browser ask each time, as for its page.

### Building an app

An app may be HTML and JavaScript only: its module scripts import the names
above, and nothing is built. An app that is built — TypeScript, a bundler —
needs the Webtop only for its type definitions, and its build must:

- leave the names above as imports, not copy the modules into its output;
- not copy any file from outside the app's folder into its output.

A Web Worker is the exception: a worker has no import map, so the build
bundles everything a worker uses into the worker's own file.

Other libraries:

- A built app takes them from npm and bundles them into its output.
- An app that is not built loads them from a CDN with a `<script>` tag
  that carries an `integrity` attribute, so that the browser runs only the
  file the app was written for: the code runs with the user's rights, like
  the app. Where the users' browsers cannot reach
  a CDN, the app ships the library's file in its own folder and imports it
  from there.

## What the page may use

The frame names the browser features an app may ask for:

```html
<iframe … allow="camera; microphone; display-capture; fullscreen; autoplay"></iframe>
```

| Feature | What the page calls | For |
|---|---|---|
| `camera` | `navigator.mediaDevices.getUserMedia({ video })` | the camera |
| `microphone` | `navigator.mediaDevices.getUserMedia({ audio })` | the microphone |
| `display-capture` | `navigator.mediaDevices.getDisplayMedia()` | a screen, a window or a tab |
| `fullscreen` | `element.requestFullscreen()` | full screen |
| `autoplay` | `<video autoplay>`, Web Audio | playing without a click on the element |

Apps are served from the Webtop's own origin, where a browser allows these to
a frame by default; naming them keeps it so in every browser. An app
declares nothing for it, and with them an app connects browsers to each
other as well (`RTCPeerConnection`): the Video Call app is built on these
alone.

What stays the browser's, and the user's, to decide:

- **The browser asks the user** before the camera, the microphone or the
  screen is used; the frame only lets the page ask. For a screen, the user
  chooses what is shown every time.
- **HTTPS.** A browser gives the camera, the microphone and the screen only
  to a page served over HTTPS (or from `localhost`): on a Webtop opened over
  plain HTTP, `navigator.mediaDevices` is not there.
- **The operating system** may keep the camera, the microphone or the
  recording of the screen from the browser; the request then fails before
  the user is asked.
- **Not every browser has everything**: a phone's browser has no
  `getDisplayMedia`. An app looks before it offers the button.
- **Sound** is played only once the page has been used (a click, a key):
  a Webtop that was opened and not touched stays silent, as its notices do
  ([webtop-notifications.md](webtop-notifications.md)).
- **A frame the page makes itself** for another origin gets none of this
  unless the page names it in that frame's own `allow`.

An app goes on without what it cannot have — sound only where the camera is
refused, receiving only where there is neither — and says what is missing.
A picker the user cancelled (`NotAllowedError`) is no error to report.

## Starting

The shell loads the page and calls the function the page defines:

```js
window.appLaunch = async (instance, options) => {
	// build the UI, read what is needed …
	instance.notifyLaunched();
};
```

- `instance` is the window's `ApplicationInstance`
  (`webtop/src/webtop/services/webtop-service.ts`): `id`, `app`,
  `currentUser`, `api` (GraphQL, the event hubs, content, i18n, the local
  database, notices), `popup`, `onClockTick` and `open` (below), `windowTitle`, and
  the window's controls (below).
- `options` are the **launch options**: what `open-app` was given, a
  notice's `options` or a button's, `{ path, mimeType }` for a file opened
  with the app. The shell takes one key for itself,
  `options.initialWindowState` (`{ x, y, width, height }`), which places the
  window.
- The window shows a spinner until the app calls `instance.notifyLaunched()`.
- The shell waits ten seconds for `appLaunch` to be defined. When it is not,
  or when it throws or its promise is rejected, the window says *The
  application could not be started.* and offers to close.

**One window or several.** `singleton: true` in `app.yml` keeps an app to
one window: opening it again brings that window to the front, and launch
options given with it arrive as a message instead of a second
`appLaunch`:

```js
window.addEventListener('message', (e) => {
	if (e.origin !== window.location.origin || e.source !== window.parent) return;
	if (e.data?.type === 'app-reopen') routeTo(e.data.options);
});
```

An app that does not listen is brought to the front all the same. A file
opened with a singleton app (`open-file-with-app`) arrives the same way, as
`{ path, mimeType, file }` in `options`: the app shows it in the window it has
(the Schema Manager selects the schema).

## Size and place

| `app.yml` | |
|---|---|
| `minimumWidth`, `minimumHeight` | the smallest the window can be made, and its size the first time it is opened (without them: at least 200 × 200, and 600 × 400 at first) |

The size the user leaves a window at is remembered for that user and app, in
the browser (the Webtop's local database), and used the next time — the
size it had before it was maximized, not the maximized one. A window is
never opened larger than the desktop. New windows are placed in a cascade.

**A widget** (`extensions.widgets` in `app.yml`) is placed in one of two
ways, chosen for each placement: anywhere on the desktop, sized in pixels
(`free`), or on the grid the desktop icons use (`cell`). The grid's cells
are square, 6.5rem apart, and widgets side by side keep 0.5rem between
them; icons stay out of the cells a widget uses. The user switches a
placement with its menu ("Snap to Grid", "Place Freely").

| `extensions.widgets.<id>` in `app.yml` | |
|---|---|
| `width`, `height` | the size in pixels when placed freely; may be left out when `cells` is given (the size of those cells is used) |
| `arrange` | how a new placement is put: `free` (the default) or `cell` |
| `cells` | `width`, `height`: the size on the grid, in cells (1 to 8); `minWidth`, `minHeight`, `maxWidth`, `maxHeight`: the range it may be resized within (1 and 8 when left out). Without `cells`, the pixel size is rounded to cells |

`instance.addWidget(widgetId, { layer?, arrange? })` places a widget from
the app's window, as declared unless `arrange` says otherwise, and
`instance.listWidgets()` gives each placement's `arrange`. In the widget's
page, `widget.arrange` and `widget.cells` (`{ cols, rows }`, or null when
placed freely) say how it is placed now: the cells it is shown at, which a
screen too small for it makes fewer. A widget can draw itself differently
at 1 × 1 and at 2 × 2, say; a change arrives as a message (below).

**A window that stands in for its widget.** A player, say, may have a small
screen on the desktop and a large one in a window. `instance.setWidgetVisible(id,
false)`, called from the window, hides one of the app's placements while that
window is open. Nothing is saved: the placement keeps its place, other
browsers go on showing it, and its page keeps running. It shows again when the
app asks for it (`true`, or `revealWidget`) and by itself when the window
closes, however that happens. `listWidgets()` says which are `visible`.

**An app without a window.** The window is the app's `index.html`. An app
that offers only widgets, extensions or Dashboard cards leaves that file out
and ships its `app.yml` with the pages and modules it names:

```
apps/clock/
├── app.yml        # extensions.widgets.clock, entry: widget.html
├── icon.svg
└── widget.html
```

There is nothing to set in `app.yml`: the shell goes by whether `index.html`
is there (`hasWindow` of `App` in GraphQL). Such an app is not in the Start
Menu, its widgets' menu has no "Open App", and a request to open it
(`open-app`, or a widget's `openApp()`) opens nothing. Its widgets are placed
with "Add Widget…" on the desktop.

## Work that outlives a window

Closing a window ends its page, and removing a widget ends the widget's. Work
that must go on while they come and go — the Radio app's playing — runs in a
**background page**: a page of the app that the shell opens without showing
it, one per desktop, shared by the app's windows and widgets.

```js
// In a window or a widget:
const engine = await instance.connectBackground('background.html');

// In background.html's script:
window.backgroundLaunch = async (background) => {
	const engine = new Engine(background.api);
	background.setBeforeEndCallback(() => engine.saveAndStop());
	return engine;            // what connectBackground resolves to
};
```

- The path is that of a page inside the app's folder. Nothing is declared in
  `app.yml`. The page loads the runtime as any page of the app does.
- The first window or widget that connects opens the page; the others get the
  same value. The value is the page's own object, not a copy: what a screen
  subscribed to it must be taken back when the screen goes (`pagehide`), and
  what is kept in a screen's reactive data is copied first.
- The page ends when the last window or widget connected is gone. The shell
  first calls what `setBeforeEndCallback` was given and waits for it, five
  seconds at most.
- `background` has `app`, `currentUser`, `api` and `util`. It has no window, so
  nothing in it asks or shows the user anything.
- Like every page it ends with the browser tab. It is not shown, so it gets no
  animation frames: drawing is done by the screens.
- `connectBackground` is rejected when the page does not define
  `backgroundLaunch` within ten seconds, or when that fails; the next call
  tries again.

## Controls, moving and closing

The shell draws no title bar and no buttons of its own: the page fills the
whole window, and the app draws the controls itself, in its own toolbar
(`customWindowControls: true` in `app.yml` says so; every built-in app has
it). The buttons call the instance.

| | |
|---|---|
| `instance.minimize()`, `maximize()`, `restore()`, `toggleMaximize()` | the window's state |
| `instance.activate()` | brings the window to the front, for a click the shell cannot see (inside a frame of another origin) |
| `instance.requestClose()` | closes the window, after asking the app (below) |
| `instance.windowTitle` | the window's title, for the app to keep and to show: the app's title until the app sets it — to the name of the file it has open, say — and again when it is set to `null`. The shell draws no title bar and shows it nowhere; an app that wants it seen puts it in its own toolbar, as text or as the tooltip (`title`) of an icon there |
| `instance.setDisplayInfo({ subtitle })` | what the Dock's preview says the window is showing |
| `instance.setBeforeCloseCallback(fn, { confirms })` | asked before the window closes, however that was asked for: `false`, or a promise of it, keeps it open (unsaved changes). `confirms: true` says that the function only asks the user and ends nothing (below) |

`webtop-app.css` has the look of the buttons (`.window-controls`,
`.btn-icon`, `.window-control-close`).

**Moving.** Any element of the page with the class `window-drag-region`
moves the window when dragged and maximizes it on a double click; buttons,
links and fields inside it stay what they are. A click anywhere in the page
brings the window to the front.

**Several windows closed together.** Restoring a saved session closes every
window first, each one asked through its `setBeforeCloseCallback`. The
windows that set theirs with `confirms: true` are asked before any window is
closed, and when one of them stays open nothing is closed. A function that
stops timers, leaves a room or lets go of something else must not be set with
it: its window is closed as soon as it has agreed.

**Closing ends the page.** The frame is removed, and a request the page
starts while it goes may never be sent. What must reach the server when a
window closes — leaving a call, releasing something held — is sent with
`navigator.sendBeacon` from a `pagehide` listener, on the app's own window
and on the top window too (closing the browser tab ends both), and the
server still clears, after a while, what an app stopped keeping alive.

## Opening apps and files

`instance.open(request)` opens another app, or a file or folder in an app.
A widget has the same (`widget.open`). It returns a promise of the result.

```js
const result = await instance.open({
	path: 'jcr:///content/docs/readme.md',
	options: { readOnly: true },
});
if (!result.opened && result.reason === 'no-app') {
	// nothing on this Webtop opens result.mimeType
}
```

| Field | What it is |
|---|---|
| `appId` | The app that opens it (`identifier` in its `app.yml`). Without it, the shell picks the app for the type. |
| `path` | What is opened, always as a URL: `jcr:///content/…` (a node of the workspace the Webtop shows), `cloud://<provider>/<driveId>/<id>` (a cloud file or folder), `https://…` (a file served at a URL, opened read-only). Needed unless `appId` is given. |
| `mimeType` | The type. When it is not given, the shell reads the node's (the cloud file's) type, or else takes the one the name's extension stands for. |
| `name` | The name of a file at a URL, when the URL does not tell it (a mail attachment). |
| `choose` | `true` lets the user pick the app from a list (below). |
| `options` | The launch options of the app that opens it. The shell reads `readOnly` and `initialWindowState` and hands every option to the app. |

**The app the shell picks.** It looks at the apps with `editor: true` whose
`contentTypes` match the type. An app that lists the type itself
(`text/markdown`) comes before one that matches through a wildcard
(`text/*`). Among the ones that match equally, the first in the order of
their names (in the user's language) is taken. A file that is read-only
(`options.readOnly`), in cloud storage or at a URL is opened only by the apps
that open files through `lib/file-handle.ts` (`fileHandles: true`).

**The list** (`choose`) is drawn by the shell over the window (or widget)
that asked, kept on the screen. It shows the apps the shell would pick from,
in the order of their names. An app that lists the type itself is chosen
beforehand, and so is the only app when there is one; otherwise the user
chooses before **Open** can be pressed. The list is shown even for a single
app. Up and down, Enter and Escape work in it, a double click opens, a click
outside closes it. When no app opens the type, no list is shown and the
result is `no-app`. A second request with `choose` closes a list still open
(that request is `cancelled`).

**A folder** opens in the Content Browser, on that folder (`initialPath`).
`options.select` selects an item in it. A file opened with the Content
Browser's id is shown selected in its folder. The Content Browser takes
`initialPath` and `select` as `jcr:///…` URLs too.

**What the app receives** is what it always received: `{ path, mimeType,
file?, ...options }`. `path` is the repository path (no scheme) or the
`cloud://` location; `file` is the `FileRef` the shell makes for a
read-only file and for a file at a URL (`path` is then `null`).

| Result | When |
|---|---|
| `{ opened: true, appId }` | The window was opened, or a singleton's window brought to the front and given the options. The app's start is not awaited. |
| `{ opened: false, reason: 'no-app', mimeType }` | No app opens the type. |
| `{ opened: false, reason: 'cancelled' }` | The user closed the list (`choose`). |
| `{ opened: false, reason: 'not-found' }` | Nothing is at the path, or the user cannot read it. |
| `{ opened: false, reason: 'unknown-app' }` | No app has the id, or the user does not see it. |

A request that names neither `appId` nor `path`, a `path` without a scheme or
with one the shell does not know, and options that cannot be copied (a
function) are mistakes in the app: the promise is rejected with a
`TypeError`.

An app that uses `instance.open` states the platform that has it in
`requires.platform`. The messages below open apps and files as before.

Code with no `instance` at hand — the UI components, the modules of an
app — makes the same request with `open(request)` of the runtime's
`lib/open-file.js`, for the window or widget whose frame it runs in (a frame
nested in an app's page is refused). Its helpers resolve to whether the item
opened: `openFileInEditor(path, mimeType, file?)`, `openFileWithApp(appId,
path, mimeType?, file?)`, `revealInContentBrowser(path)` (a file selected in
its folder, a folder itself), `openApp(appId, options?)` and
`openConversationInChat(ref)`. They take repository paths; `openUrlOf(path)`
makes the `jcr:///…` URL `open` takes. The built-in apps open what they open
this way, the desktop's icons included.

## What the app and the shell tell each other

Besides the instance, an app asks the shell with messages
(`window.parent.postMessage(…, window.location.origin)`). The shell takes
them from its own origin, and only from the frames of its windows and
widgets — not from a frame nested in one: what a message does is done for
the window that sent it.

| Message | What it does | Where it is described |
|---|---|---|
| `{ type: 'open-app', appId, options }` | opens the app with the id (`identifier` in its `app.yml`) with launch options; a singleton app already open is brought to the front and given them (`app-reopen`) | [bpm-task-forms.md](bpm-task-forms.md) (`openApp`) |
| `{ type: 'open-file-with-app', appId, filePath, mimeType, file? }` | opens a file in the app: a window of its own, or the open window of a singleton app | the same (`openFile`) |
| `{ type: 'app-context', key }` | says what the window is showing, so that a notice about it is held back | [webtop-notifications.md](webtop-notifications.md) |

Both end where `instance.open` does: a singleton app already open is given
the options, and `open-file-with-app` opens the app named without looking
the file up. The built-in apps no longer send them: they use
`lib/open-file.ts` (above), which also holds the ids of the Content Browser
and of Chat.

The shell tells the app, as messages from `window.parent` (an app checks
`event.source === window.parent`):

| Message | When |
|---|---|
| `{ type: 'app-reopen', options }` | a singleton app is opened again (above) |
| `{ type: 'theme-changed', theme }` | the theme shown changed: `light` or `dark` (the "automatic" setting switches in the browser, at 19:00 and 6:00) |
| `{ type: 'localization-changed', settings }` | the user's language, time zone, number format or currency changed: `settings` is `{ locale, timezone, numberFormat, currency }` |
| `{ type: 'i18n-bundles-updated' }` | the texts of an app were changed on the server |
| `{ type: 'widget-layer-changed', layer }` | to a widget's page: the user moved it to another layer |
| `{ type: 'widget-cells-changed', arrange, cells }` | to a widget's page: it was switched between the grid and free placing, or the cells it is shown at changed (resized, or a screen of another size); `cells` is `{ cols, rows }`, or null when placed freely |

The UI kit follows the first three by itself (`handleLocalizationMessage`).
What changes on the server — the user's profile and photo, files, notices —
comes from the server, through the event hubs of `instance.api`: the user's
own records (`preferenceChanged` of the profile and the language,
`avatarChanged`) through `api.systemEventHub`, the workspace's content and
what the user sets per workspace through `api.eventHub`.

**Menus.** A menu, a dropdown or a colour picker that must not be cut off by
the window is drawn by the shell: `instance.popup.open({ anchor, items })`
returns `{ result, update, close }`, and `result` is a promise of the chosen
item's `id` (`null` when the menu is dismissed).

- `anchor` is an element's box (`getBoundingClientRect()`), under which the
  menu opens (`placement`: `bottom-start`, `bottom-end`, `top-start`,
  `top-end`), or a point with no size — `{ left: event.clientX, top:
  event.clientY }` for a context menu — where it opens and is kept on the
  screen.
- `items` are `{ id, label, description?, icon?, swatch?, selected?, danger?,
  disabled?, actions? }`, `{ type: 'separator' }`, or groups (`{ label,
  items }`). `icon` is a Bootstrap icon (`bi-folder`), `swatch` a CSS colour
  shown as a dot.
- `variant: 'swatch-grid'` lays the items out as colour cells, `columns` to a
  row (6 by default); an item without `swatch` is a "no colour" cell.

**The clock.** `instance.onClockTick((tick) => …)` calls back at each minute,
on the minute: `tick.now` (a `Date`) and `tick.dateChanged` (the date changed
in the user's time zone). It returns a function that stops it, and stops when
the window closes. It is the browser's clock, for what the screen shows —
"5 minutes ago", today's date — not for keeping time on the server. A widget
has the same (`widget.onClockTick`).

**Notices.** An app keeps notices for its user in the notification center
with `instance.api.notices.publish(notice)`, now or at a later time (`at`),
and takes them back with `withdraw(key)`:
[webtop-notifications.md](webtop-notifications.md).

Everything else an app shows the user outside its window is declared in its
`app.yml` and described where it belongs: Dashboard cards
([webtop-dashboard.md](webtop-dashboard.md)), buttons in Chat
([webtop-chat.md](webtop-chat.md), *What other apps add*), Content Browser
extensions ([webtop-content-browser.md](webtop-content-browser.md)), ways to
open files in the Text Editor ([webtop-text-editor.md](webtop-text-editor.md)),
desktop handlers ([desktop-apps.md](desktop-apps.md)).

## What an app keeps for its user

| Where | For | How |
|---|---|---|
| the user's home of the workspace | a setting that follows the user to another browser | `instance.api.preferences` |
| the browser (IndexedDB) | what may be lost, such as a panel's width or a history | `instance.api.db` |

`preferences.load(userId, category)` returns the string values of
`/home/users/<id>/preferences/<category>`, with those of the `system`
workspace as initial values; `save(userId, category, data)` writes the given
properties, leaves the others and throws when it fails. A category is
lowercase letters, digits and hyphens. Lists and objects are saved as JSON
strings. A change made elsewhere arrives through
`api.eventHub.watchPreferences(userId, …)`.

The IndexedDB is one for every workspace of the server. A setting that names
something of a workspace (a path, a process) is kept under
`preferences.localScope(appId)` in place of the app's id:

```js
const { db, preferences } = instance.api;
await db.setUserSetting(userId, preferences.localScope(appId), 'favorites', { ...this.favorites });
```

Hand it **a plain copy**, not a list or an object of the screen's data:
IndexedDB refuses the reactive proxies with a `DataCloneError`. The spread above
does for a flat object; nested ones are copied with
`JSON.parse(JSON.stringify(value))`. Report the error rather than
swallow it; the screen looks right until it is opened again.

## What the user used lately

`instance.api.history` is the usage history: the apps started (`apps`), the
files opened (`opened`) and the files saved (`saved`), 50 of each, newest
first. It is kept in the browser (IndexedDB), per user and workspace, and
never on the server. The *Recent Items* widget of the Content Browser shows it
([webtop-content-browser.md](webtop-content-browser.md)).

The shell records, without the app doing anything:

- an app that is started, except when a session is restored, and except an app
  the start menu does not show;
- a file handed to an app with `editor: true` as the launch option `path`;
- a file such an app writes through `instance.api.content`
  (`completeMultipartUpload`, `createFile`) or `instance.api.cloud`
  (`writeUpload`). A name that starts with a dot is left out.

What an app does by itself it records by itself:

```js
// A file dropped onto the window. `?.`: a Webtop before 1.7.0 has no history.
instance.api.history?.recordOpened({ location, name, mimeType });
// A file saved some other way.
instance.api.history?.recordSaved({ location, name, mimeType });
```

`location` is a repository path or a `cloud://` location. Both name the app on
the entry, never throw, and need not be awaited. `list(kind)`,
`remove(kind, key)` (an app's id, a file's location), `clear(kinds?)` and
`watch(listener)` read and change the history; `watch` also tells of changes
made in another tab, and returns the function that ends it.

## Related code

- `webtop/src/webtop/components/wt-window.html`, `wt-window.ts` — the window: the frame and its `allow`, launching, size, the drag region
- `webtop/src/webtop/services/webtop-service.ts` — `ApplicationInstance`, `open`
- `webtop/src/webtop/services/background-pages.ts` — background pages; `index.ts` `setWidgetVisible` hides a widget
- `webtop/src/webtop/lib/open-request.ts` — what `open` is asked and how the shell reads it: the URL of `path`, the apps for a type; `index.ts` `openRequest` does the opening
- `webtop/rollup.config.js`, `webtop/scripts/runtime-modules.mjs` — the runtime and `boot.js`; what an app build leaves as imports
- `webtop/src/webtop/lib/frame-drag.ts` — `window-drag-region`
- `webtop/src/webtop/index.ts` — the messages the shell takes, the singleton rule, where a window is placed
- `webtop/src/webtop/lib/notifications.ts`, `lib/open-file.ts` — `setAppContext`, opening apps and files from an app
- `webtop/src/webtop/services/workspace-preferences.ts`, `services/webtop-database.ts` — `api.preferences`, `api.db`
- `webtop/src/webtop/services/notice-service-graphql.ts` — `api.notices`
