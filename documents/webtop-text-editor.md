# Text Editor: what other apps add

The Text Editor opens text. Another app can turn a file that is not text into
text when the file is opened there: it says which of the files dropped on the
editor it takes, the editor asks the person, and what the app hands back
becomes a new tab. The editor knows nothing of what the app does with the
file.

Without such an app installed, nothing of this is seen: every file dropped on
the editor is opened as text.

## What an app declares

```yaml
# apps/transcript/app.yml
extensions:
  text-editor:
    read:
      title: Transcript             # shown when no message has the title's id
      module: editor/open.js        # inside the app directory
```

The name under `text-editor` is the app's own; `<app relPath>/<name>`
(`transcript/read`) is how a launch names the extension. It is in force
wherever the app is installed: no folder turns it on, and there is no setting
for it. An app that offers nothing else has no page and no entry in the start
menu (`enableStartMenu: false`).

The title is the heading of the dialog. It is looked up in the app's messages
under `app.<relPath>.text-editor.<name>.title`, and falls back to the `title`
of `app.yml`.

## The module

The module is loaded into the editor's window the first time files are dropped
on it, or when a launch names it. Its default export is called once with a
context and answers with two functions. Both hand back **data**; the question,
the progress and the failures are drawn by the editor.

```js
export default function (ctx) {
	return {
		// Files were dropped. Which of them can this app open?
		async offer(files) {
			const mine = files.filter((f) => f.mimeType.startsWith('audio/'));
			if (mine.length === 0) return null;
			return {
				files: mine,
				message: { id: 'app.transcript.ask', params: { count: mine.length } },
				choiceLabel: { id: 'app.transcript.language' },
				choices: [
					{ id: 'ja', label: { id: 'app.transcript.ja' }, selected: true },
					{ id: 'en', label: { id: 'app.transcript.en' } },
				],
				start: { id: 'app.transcript.start' },
			};
		},

		// Opens one file. What it resolves to becomes a new tab.
		async open(file, { choice, progress, signal }) {
			progress({ message: { id: 'app.transcript.sending' } });
			const response = await fetch('/bin/cms.cgi/main/content/transcribe.groovy', {
				method: 'POST', body: await file.blob(), signal,
			});
			if (!response.ok) {
				throw Object.assign(new Error('not transcribed'), {
					display: { id: 'app.transcript.error.failed', params: { name: file.name } },
					detail: `HTTP ${response.status}`,
				});
			}
			return { name: file.name.replace(/\.[^.]+$/, '') + '.txt', mimeType: 'text/plain', content: await response.text() };
		},
	};
}
```

| `ctx` | |
| --- | --- |
| `api` | The editor's `instance.api`: `graphql`, `eventHub`, `content`, `i18n`. |
| `userId`, `locale` | The signed-in user and the display language, as it is when it is read. |
| `t(id, params, fallback)` | A message of the extension's own app, as a string. For what the editor shows, hand over the id instead (below). |

| A file | |
| --- | --- |
| `name`, `mimeType` | The type is `application/octet-stream` when neither the file nor its name tells it. |
| `size` | In bytes, or `null` when it is not known yet. |
| `path` | The repository path; `null` for a file of cloud storage, of the user's computer or at a URL. |
| `blob()` | The bytes, wherever the file lies, as a promise of a `Blob`. Rejects when they cannot be read. |

**Texts** are handed over as the id of a message in the app's own bundle and
its values, `{ id, params, fallback }`, not as a finished string. The editor
looks the message up, and again when the person changes the language while the
dialog is open. A plain string is shown as it is: for a name that is the same
in every language.

### `offer(files)`

Answers `null` for "none of these", or:

| | |
| --- | --- |
| `files` | The files it takes, out of the ones it was given. Without it, all of them. |
| `message` | The question. |
| `choices` | The ways to open them, `{ id, label, selected }`; the `selected` one is chosen at first, or else the first. Without choices there is only the question. |
| `choiceLabel` | The label of the choice. |
| `start` | The label of the button that goes on. |

It is asked for every drop, so it answers from what it has at hand and takes
only files that are of no use as text. The files no extension takes are opened
as text first; then the question is asked. The person who cancels does not get
the files as text: they are not opened.

Every installed extension is asked at the same time. One that has not answered
after five seconds, throws or cannot be loaded is logged in the browser's
console and left out of this drop; it is asked again at the next. A file that
two or more extensions take is asked about once, with the choices of all of
them in one list.

### `open(file, { choice, progress, signal })`

Called for one file at a time, in the order of the files.

| | |
| --- | --- |
| `choice` | The `id` of the choice; `null` when there was none, or when a launch did not name one. The extension uses its own default then. |
| `progress({ message, ratio })` | What the dialog shows: the stage, and a bar for a `ratio` from 0 to 1. Without a `ratio` there is no bar. |
| `signal` | An `AbortSignal`. It is aborted when the person cancels and when the window is closed. |

It resolves to `{ name, mimeType, content, note }`. Without a `name` the tab is named
after the file, with `.txt`; without a `mimeType` the name decides. `content`
is a string and is required.

`note` is for a file that was opened and of which the person has to know
something, such as pages that are missing: `{ display, detail }`, as in an
error (below). The notes are shown in the dialog with the files' names once
all files are done, together with the failures. Leave it out otherwise.

The tab is an unsaved document: it is marked as changed, closing it asks
first, and it is saved with *Save As*. The file it was made from is not
touched.

There is no time limit on `open`. When the signal is aborted, the editor does
not wait: the dialog closes at once, and what the extension still returns is
dropped. Work that goes on somewhere else, such as a job on the server, is
stopped by the extension. When the window is being closed, only what the
`abort` listener does itself, at once, is sure to happen:

```js
signal.addEventListener('abort', () => { ctx.api.graphql.query(CANCEL, { id }); });
```

**Failures.** An error thrown by `open` is shown in the dialog with the file's
name: `display`, a text for the person, and `detail`, a string for the one who
looks into it. Without a `display` the dialog says that the file could not be
opened and shows the error's message as the detail. The files after it are
still opened; the failures are shown together at the end, where the person can
try those files again.

## Opening files from another app

An app opens files in the editor with an extension through the launch option
`openAction`, without a question to the person:

```js
instance.open({
	appId: '51d5e4ba-d4f4-4829-8f52-b89936cf1dab',     // the Text Editor
	options: {
		openAction: {
			use: 'transcript/read',
			choice: 'ja',                              // optional
			files: [{ path: 'jcr:///content/a.mp3', name: 'a.mp3', mimeType: 'audio/mpeg' }],
		},
	},
});
```

| | |
| --- | --- |
| `use` | The extension, `<app relPath>/<name>`. Only what an installed app declares runs; anything else is answered with a message in the editor. |
| `choice` | The `id` of one of its choices. |
| `files` | `path` is a URL as in `instance.open` ([webtop-app-windows.md](webtop-app-windows.md)): `jcr:///…`, `cloud://…` or a same-origin `https://…`. `name` and `mimeType` are read from the path when they are missing; a cloud file needs its `name`. |

The window opens at once and shows the progress. `offer` is not called. When
nothing was opened, the window is left with an empty document.

## Other editors

The module behind this is not the Text Editor's own. An editor that wants the
same under a key of its own (`extensions.<key>`) uses `OpenActionHost` of
`@webtop/runtime/lib/open-actions.js`, and draws the dialog itself.

Source: `webtop/src/webtop/lib/open-actions.ts` (loading, asking and running
the extensions), `webtop/src/webtop/apps/text-editor/app.ts` (the drops, the
launch option, the dialog, the tabs).
