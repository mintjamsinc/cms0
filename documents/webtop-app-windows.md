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

The address carries the time the page was last changed (`?v=…`), so an
upgraded app is loaded anew rather than from the browser's cache.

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
  `currentUser`, `api` (GraphQL, the event hub, content, i18n, the local
  database), `popup`, `windowTitle`, and the window's controls (below).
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
	if (e.origin !== window.location.origin) return;
	if (e.data?.type === 'app-reopen') routeTo(e.data.options);
});
```

An app that does not listen is brought to the front all the same. A file
opened with an app (`open-file-with-app`) always gets a window of its own.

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

Besides the instance, an app talks to the shell with messages
(`window.parent.postMessage(…, window.location.origin)`); the shell takes
them from its own origin only.

| Message | What it does | Where it is described |
|---|---|---|
| `{ type: 'open-app', appId, options }` | opens an app with launch options | [bpm-task-forms.md](bpm-task-forms.md) (`openApp`) |
| `{ type: 'open-file-with-app', … }` | opens a file in the editor registered for its type, in a new window | the same (`openFile`) |
| `{ type: 'notify', … }` | raises a notice of this browser | [webtop-notifications.md](webtop-notifications.md) |
| `{ type: 'app-context', key }` | says what the window is showing, so that a notice about it is held back | the same |
| `{ type: 'window-control', action }` | `maximize`, `minimize`, `restore`, `toggle-maximize`, `close`: for a page that has no instance at hand | — |

And the shell tells the app: `{ type: 'app-reopen', options }` (above), and
the changes of theme and language its UI kit follows by itself.

Everything else an app shows the user outside its window is declared in its
`app.yml` and described where it belongs: Dashboard cards
([webtop-dashboard.md](webtop-dashboard.md)), buttons in Chat
([webtop-chat.md](webtop-chat.md), *What other apps add*), Content Browser
extensions ([webtop-content-browser.md](webtop-content-browser.md)),
desktop handlers ([desktop-apps.md](desktop-apps.md)).

## Related code

- `webtop/src/webtop/components/wt-window.html`, `wt-window.ts` — the window: the frame and its `allow`, launching, size, the drag region
- `webtop/src/webtop/services/webtop-service.ts` — `ApplicationInstance`
- `webtop/src/webtop/lib/frame-drag.ts` — `window-drag-region`
- `webtop/src/webtop/index.ts` — the messages the shell takes, the singleton rule, where a window is placed
- `webtop/src/webtop/lib/notifications.ts`, `lib/open-file.ts` — `notify`, `setAppContext`, opening apps and files from an app
