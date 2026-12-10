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
  database, notices), `popup` and `onClockTick` (below), `windowTitle`, and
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
| `instance.setBeforeCloseCallback(fn)` | asked before the window closes, however that was asked for: `false`, or a promise of it, keeps it open (unsaved changes) |

`webtop-app.css` has the look of the buttons (`.window-controls`,
`.btn-icon`, `.window-control-close`).

**Moving.** Any element of the page with the class `window-drag-region`
moves the window when dragged and maximizes it on a double click; buttons,
links and fields inside it stay what they are. A click anywhere in the page
brings the window to the front.

**Closing ends the page.** The frame is removed, and a request the page
starts while it goes may never be sent. What must reach the server when a
window closes — leaving a call, releasing something held — is sent with
`navigator.sendBeacon` from a `pagehide` listener, on the app's own window
and on the top window too (closing the browser tab ends both), and the
server still clears, after a while, what an app stopped keeping alive.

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

The built-in apps send the first two through `lib/open-file.ts` (`openApp`,
`openFileWithApp`, `openFileInEditor`, `revealInContentBrowser`), which also
holds the ids of the Content Browser and of Chat.

The shell tells the app, as messages from `window.parent` (an app checks
`event.source === window.parent`):

| Message | When |
|---|---|
| `{ type: 'app-reopen', options }` | a singleton app is opened again (above) |
| `{ type: 'theme-changed', theme }` | the theme shown changed: `light` or `dark` (the "automatic" setting switches in the browser, at 19:00 and 6:00) |
| `{ type: 'localization-changed', settings }` | the user's language, time zone, number format or currency changed: `settings` is `{ locale, timezone, numberFormat, currency }` |
| `{ type: 'i18n-bundles-updated' }` | the texts of an app were changed on the server |
| `{ type: 'widget-layer-changed', layer }` | to a widget's page: the user moved it to another layer |

The UI kit follows the first three by itself (`handleLocalizationMessage`).
What changes on the server — the user's profile and photo, files, notices —
comes from the server, through the event hubs of `instance.api`: the user's
own records (`preferenceChanged`, `avatarChanged`) through
`api.systemEventHub`, the workspace's content through `api.eventHub`.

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
extensions ([webtop-content-browser.md](webtop-content-browser.md)),
desktop handlers ([desktop-apps.md](desktop-apps.md)).

## Related code

- `webtop/src/webtop/components/wt-window.html`, `wt-window.ts` — the window: the frame and its `allow`, launching, size, the drag region
- `webtop/src/webtop/services/webtop-service.ts` — `ApplicationInstance`
- `webtop/rollup.config.js`, `webtop/scripts/runtime-modules.mjs` — the runtime and `boot.js`; what an app build leaves as imports
- `webtop/src/webtop/lib/frame-drag.ts` — `window-drag-region`
- `webtop/src/webtop/index.ts` — the messages the shell takes, the singleton rule, where a window is placed
- `webtop/src/webtop/lib/notifications.ts`, `lib/open-file.ts` — `setAppContext`, opening apps and files from an app
- `webtop/src/webtop/services/notice-service-graphql.ts` — `api.notices`
