# Webtop notifications

The Webtop tells the user that something happened — a message for them, a
task — whether or not the app it concerns is open: a **toast** appears at
the lower right of the desktop for a few seconds, and the **notification
center**, opened from the bell or the clock in the menubar, keeps what the
toasts showed. A click on either opens the app at what the notice is about.

A notice is **kept for the user**, on the server, in the user's home
(`/home/users/<user>/notices`): the notification center shows the same
list on every desktop the user opens, a notice that arrived while the user
was away is there when they come back, and one read or dismissed on one
desktop is read or dismissed on all. The list holds the latest hundred.
Being in the home, it goes with the user: deleting the user removes it, and
a user made anew under the same id starts with none.
Whatever a notice is about is in the repository besides — the message with
its unread and mention marks, the task — and the app that owns it shows it
on its own; the center is what one glances at to catch up, and what one
clicks to get there.

Any app can raise a notice. Nothing in the shell is written per app: a
notice names the app a click opens, carries its texts as messages the shell
resolves in the reader's language, and tells what it is about, so that the
shell can hold it back while the reader is looking at that.

## A notice

A notice is a JSON object:

| Field | Meaning |
|---|---|
| `title` | required; text, or a message reference (below) |
| `body` | text or a message reference; the toast shows up to three lines of it |
| `app` | the folder name of the app a click opens (`chat`, `tasks`); also the i18n scope the texts are resolved in |
| `options` | launch options for the app, as for `open-app` (`openAppWithOptions`): a singleton already running receives them as `app-reopen` |
| `icon` | a Bootstrap icon class (`bi-chat-dots`), shown when the app has no icon |
| `context` | what the notice is about, e.g. `chat:channel:<id>`; see *Not while the reader is looking* |
| `key` | notices with the same key supersede one another: the newer replaces the older, read or not |
| `actions` | up to three buttons, each `{ label, options, style }`: `label` text or a message reference, `options` the launch options its click opens `app` with, `style` `primary` or `danger` (or none); see *Buttons, a time limit and a sound* |
| `until` | a point in time (ISO 8601; from a script also a `Date` or epoch milliseconds): past it the toast goes and the buttons are no longer offered |
| `persistent` | `true`: the toast stays until `until` (at most two minutes), or until the notice is read, dismissed or taken back, instead of a few seconds |
| `sound` | `chime` (played once) or `ring` (played while the toast is shown) |

A **message reference** is `{ id, params, fallback }`: an i18n message id,
the values of its placeholders, and the text to show when no bundle has the
id. It is resolved when shown, in the language of whoever is looking, in
the scope of `app` first (that app's own `i18n/<locale>.json`) and the
global bundles then — the same lookup that localizes an app's title. A
notice published once to several users therefore reads right for each. A
text given as a plain string is shown as it is. A placeholder value may
itself be a message reference, resolved the same way before it is put in:
the "task assigned" notice passes the task's name as
`{ id: 'bpm.process.<processKey>.task.<taskDefinitionKey>.name', params: { name: <name> }, fallback: <name> }`.

The server and the shell take what is well-formed and drop the rest: a
payload without a title is no notice; an `app` that is not installed leaves
the notice with nothing to open; `icon` must be a `bi-*` class; a text is
cut at 500 characters, the whole at 16 KB. Notices come from other users
and from other apps, so nothing in them is trusted beyond its shape.

## Raising a notice

**From a script**, through `webtop.notices.Notices.publish` with the
script's `ScriptAPI` (in a GraphQL resolver, `context.getAttribute('ScriptAPI')`),
the notice and the user ids it is for; the Chat app's `ChatNotices` is the
model:

```groovy
webtop.notices.Notices.publish(scriptAPI, [
    app: 'chat',
    title: [id: 'app.chat.notify.direct.title', params: [author: name], fallback: name],
    body: text,
    icon: 'bi-chat-dots',
    options: [channelId: channelId, messageId: messageId],
    context: 'chat:channel:' + channelId,
    key: 'chat:channel:' + channelId,
], [peer]);
```

The notice is written for each recipient, as the notice service user, and
each recipient's desktops — every one they have open, on every node of the
cluster — show it at once; a recipient who is not connected finds it when
they next sign in. A recipient that is no user is skipped; at most a
hundred recipients at a time. `Notices.withdraw(scriptAPI, key, recipients)`
takes a notice back — the "task assigned" notice goes when the task is done.

A notice is kept, but it is not the record of what it tells: the message,
the task, the file is what the app keeps and shows, and a notice that
could not be written (`publish` throws) loses nothing of that. Publish one
only for what the app also keeps in some durable form.

**From an app**, for its own user, with `instance.api.notices`
(`webtop/src/webtop/services/notice-service-graphql.ts`):

```ts
await instance.api.notices.publish({
  title: { id: 'app.myapp.export.done', fallback: 'Export finished' },
  body: fileName,
  options: { path: exportedPath },
  key: 'export:' + jobId,
});
```

The notice is kept like any other: in the notification center, on every
desktop the user has open, and there when they come back. It goes to the
user who calls only; a notice for someone else comes from a script. The app
is the caller's unless `app` names another. The same checks apply as to a
script's notice: a title, at most three buttons, `chime` or `ring` as the
sound. A notice with the `key` of one kept takes its place, and
`instance.api.notices.withdraw(key)` takes the user's notices with the key
back (false when there was none).

**At a later time** — a reminder — the notice carries `at`, at most a year
ahead: it is kept, out of the list, until then, and appears within about a
minute of it, whether or not a window of the app, or the browser, is open
(a browser opened later finds it unread in the center). A notice held for
later is replaced and withdrawn by its key as one shown is; clearing the
center leaves it alone. A user holds at most a hundred such notices, beside
the hundred shown; `publish` refuses the one past that, and an `at` more
than a year ahead. An `at` in the past publishes at once. A notice whose
`until` passed before it was shown is shown unread in the center, without a
toast. Something that repeats — every day, every week — is held one time
at a time: the app holds the next when the last one is shown.

**On the topic** `webtop/notifications`
([`topic-messages.md`](topic-messages.md)), as before: a topic message to
named recipients is shown on the desktops connected at that moment and
kept nowhere — the right thing for what is of the moment only. Any
signed-in user may publish to it through the `publish` mutation; what such
a notice can do is show two lines of text and open an app with launch
options — no more than that user could do by sending a message. Such a
notice may carry buttons, which only open an app as a click does, but
`persistent` and `sound` are dropped from it: a toast that stays or rings
comes from a script, or from the reader's own app. A notice kept on the
server comes from a script, or from an app for its own user.

**From the server, for a task**: the route
`etc/eip/routes/webtop/notices.xml` keeps a notice for the user a task is
assigned to ([`bpm-eventadmin.md`](bpm-eventadmin.md)) — *New task*,
*Task "…" was assigned to you.*, opening the Tasks app at the task — for as long as
the task is theirs (`webtop.notices.TaskNotices`):

| What happens to the task | The notice |
|---|---|
| assigned to a user by someone else | written for that user |
| created with an assignee (by the process) | written for that user, also when it is the user who started the process or completed the step before |
| claimed, or assigned to oneself | none: nobody is told of what they did themselves |
| assigned to another user | taken back from the one, written for the other |
| given back (no assignee) | taken back |
| completed or deleted | taken back |

The candidates of a task are not told; what a user may claim is on the
Dashboard ([`webtop-dashboard.md`](webtop-dashboard.md)). An event tells
what the task is now, not what it was, so who holds the notice of a task
is kept beside the notices (`/var/lib/notices/tasks`, closed to everyone
but the notice service): every event of a task brings the notice in line
with the task, and a change missed once is put right by the next. The
route listens to the engine topics, which a cluster posts on the
committing node only, so it runs once per event however many nodes there
are.

## What the shell does

At start the shell asks for the user's list (`webtopNotices`) and watches
the user's folder (`webtopNoticeWatchPath`) with the platform's
`nodeChanged`; whenever something under it changes — a notice added, read
or dismissed, on this desktop or another — it reads the list again. It
reads the list again, too, each time the event stream was lost and is back
(`EventHub.watchReconnect`): a change is told only while the stream is
open, so a notice written meanwhile — the network gone for a moment, the
computer asleep — would otherwise stay unseen until the next change, and
a call would ring out unnoticed. A
notice that is new and unread is shown as a toast; one that arrives
already read was read elsewhere and only takes its place in the center. A
click, *Mark all as read*, *Dismiss* and *Clear all* change the list on
the server (`webtopNoticeRead`, `webtopNoticesReadAll`,
`webtopNoticeRemove`, `webtopNoticesClear`), and every desktop follows.

The resolvers act on the caller's own list only, as the notice service
user. The folder is created with the first notice, as the user — only the
user may write the home — through `ScriptAPI.createUserContext`, which also
makes sure of the user's home in the workspace; it is granted to the notice
service group then, which writes it from then on (`provisioning/notices.yml`).
The user owns the folder as any of the home, and the shell and the server
check the shape of what they read, so a record the user alters by hand is
dropped, not shown.

## Not while the reader is looking

An app tells the shell what its window is showing — a conversation, a room,
a file — with `setAppContext(key)` from `lib/notifications.ts`, whenever
that changes (an empty key clears it). A notice whose `context` equals the
key of the **active** window, while the browser has focus, is not shown:
the reader is looking at it, and the app shows the change itself. A notice
kept on the server is marked read then, for every desktop; one of this
browser only is dropped. The Chat app announces `chat:channel:<id>` /
`chat:file:<id>`, which is what `ChatNotices` puts on its notices.

The shell knows only keys; what they mean is between the app's client and
its server code. Keep them in one place on each side.

When the active window starts showing a context, a toast about it that is
on the screen goes: it has done its work.

## Buttons, a time limit and a sound

Some notices ask for an answer now — an incoming call. Such a notice
carries **buttons** (`actions`), a **time limit** (`until`), stays on the
screen (`persistent`) and may **ring** (`sound`):

```groovy
webtop.notices.Notices.publish(scriptAPI, [
    app: 'videocall',
    title: [id: 'app.videocall.notify.incoming.title', params: [name: name], fallback: name + ' is calling'],
    icon: 'bi-camera-video',
    options: [callId: callId],
    actions: [
        [label: [id: 'app.videocall.notify.answer', fallback: 'Answer'], options: [callId: callId, answer: true], style: 'primary'],
        [label: [id: 'app.videocall.notify.decline', fallback: 'Decline'], options: [callId: callId, decline: true], style: 'danger'],
    ],
    until: new Date(System.currentTimeMillis() + 45000L),
    persistent: true,
    sound: 'ring',
    context: 'videocall:call:' + callId,
    key: 'videocall:call:' + callId,
], [callee]);
```

- **A button** opens the notice's `app` with the button's own launch options,
  and counts the notice as read — on every desktop, for one kept on the
  server — as a click on the notice does with `options`. What the button
  means is the app's to carry out: the shell only opens it. A button that
  should leave nothing open behind (decline) is the app's to close again
  when it was opened for that alone.
- **`until`**: past it the toast goes, a toast is not raised for the notice
  any more (a reader who signs in later finds it in the center only), and
  the center no longer offers the buttons. The notice itself is kept until
  it is taken back or superseded — a missed call replaces the ringing
  notice by its `key`.
- **`persistent`**: the toast stays until `until`, at most two minutes, or
  until the notice is read, dismissed or taken back. When the stack is
  full, other toasts make room first. A desktop opened while such a notice
  is unread and its time not up raises it at once, with its sound — a call
  ringing as the user signs in rings there too — where notices that were
  already there otherwise go to the center without a toast.
- **`sound`**: `chime` is two soft tones, once; `ring` is a double tone
  every two seconds while the toast is shown — it stops when the toast
  goes, whatever made it go (a button, the close button, the time limit,
  the notice taken back on another desktop, the center opened). The
  shell makes the tones itself (`lib/notice-sound.ts`, Web Audio); there
  are no sound files, and an app cannot name others. A browser plays
  sound only once the page has been used; until then the toast is shown
  without it.

The ringing notice of a call is taken back by the server as soon as the
call is answered, declined or over, so every desktop of the reader stops
ringing at once.

What the app that such a notice opens may use in its window — the camera,
the microphone, the screen, sound of its own — is in
[`webtop-app-windows.md`](webtop-app-windows.md).

## What the Chat app publishes

A direct message is a notice to the other user, titled with the author's
name. A message that names a user as `@user` is a notice to that user,
titled *A mentioned you in B* (a channel) or *A mentioned you about F* (the
conversation of a file) — only when that user is a participant, as for the
mention mark, and only when a user is newly named by an edit. Nothing is
published for an ordinary message in a channel: the channel's unread mark
is enough there. The body is the first 140 characters of the message.

A click opens the Chat app at the message (`channelId` or `fileId` with
`messageId`). The notice's key is the conversation, so the notification
center shows one entry per conversation, the latest.

## Where things are

| | |
|---|---|
| `/home/users/<user>/notices/<id>` | one file per notice, the notice as JSON; `notice:read`, `notice:key`, `notice:app` as properties; `notice:due` while it is held for later |
| `docker/seed/.../classes/webtop/notices/Notices.groovy` | the records: `publish`, `withdraw`, and what the resolvers do for the caller |
| `docker/seed/.../classes/webtop/notices/TaskNotices.groovy` | the "task assigned" notice, from the engine's task events |
| `docker/seed/.../etc/graphql/webtop/notices` | `webtopNotices`, `webtopNoticeWatchPath`, `webtopNoticeRead`, `webtopNoticesReadAll`, `webtopNoticeRemove`, `webtopNoticesClear`; `webtopNoticePublish`, `webtopNoticeWithdraw` for apps |
| `docker/seed/.../etc/eip/routes/webtop/notices.xml` | the route that keeps a task's notice, and the one that shows held notices when they are due (every minute) |
| `docker/seed/.../provisioning/notices.yml` | the service user and its group |
| `webtop/src/webtop/lib/notifications.ts` | the notice's shape and the checks on it; `setAppContext` for apps |
| `webtop/src/webtop/lib/notice-sound.ts` | the `chime` and `ring` sounds |
| `webtop/src/webtop/services/notice-service-graphql.ts` | the calls to the resolvers (`api.notices`): the shell's, and `publish`, `withdraw` for apps |
| `webtop/src/webtop/stores/notification-store.ts` | the list the center shows, newest first, 100 at most |
| `webtop/src/webtop/index.ts`, `index.gsp` | the bell, the center and the toasts (*Notices* in both); the folder and the `webtop/notifications` watches |
| `docker/seed/.../classes/webtop/chat/ChatNotices.groovy` | what the Chat app publishes |
| `/etc/i18n/*.json` (`webtop.notifications.*`, `webtop.notification.task.*`) | the shell's texts; an app's notice texts live in the app's own bundle |
