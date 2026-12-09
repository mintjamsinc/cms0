# Save As in the editors

Memo, Sheet, the Text Editor, the BPMN Modeler and the EIP Modeler save a file
under a new name, or in a new place, the same way: *Save As* (the second
floppy in the toolbar) opens a small dialog with the name, the format and a
**chip**, and the chip is dragged to where the file should go. There is no
folder picker: the place is wherever the chip lands.

## Where the chip can go

| Where | What happens |
| --- | --- |
| A folder of the repository, in the Content Browser (the folder being browsed, or a folder row) | The file is written there. A name the folder already has is asked about. The editor switches to the new file: the title, the tab and the next *Save* are the new file's. |
| The Desktop (its background, or a folder icon on it) | The same, in the Desktop folder or in that folder. |
| A folder of Google Drive or OneDrive, in the Content Browser (see `webtop-cloud-storage.md`) | The file is written to the drive, and the editor switches to it there: the next *Save* writes to the drive. A Google document is the exception (see *Formats*): the editor keeps the file it has open, and a note at the bottom of its window says the copy was saved, with a link that opens it at the provider. |

Once the chip has been dropped somewhere that took it, the dialog closes
and the file appears where it was dropped. A drop that was refused (the
cursor said no) leaves the dialog open for another try. Dropping the chip
back on the editor does nothing.

## Formats

The format list names what the editor can write; the extension of the name
follows the format chosen (`notes.memo` → `notes.html` → `notes`), and the
name can still be edited by hand.

| Editor | Formats |
| --- | --- |
| Memo | **Memo** (the memo itself, `.memo`); **HTML**; **Google document** (the HTML, converted by Google Drive); **Plain text** (the text without its formatting, `.txt`) |
| Sheet | **Sheet** (the workbook, `.sheet`) |
| Text Editor | **As named**: the type follows the extension typed (`.md` is Markdown, `.json` is JSON, and so on; an unknown extension keeps the open file's type); **Google document** (the text, or the HTML of an HTML file, converted by Google Drive) |
| BPMN Modeler | BPMN XML |
| EIP Modeler | EIP XML (`application/vnd.webtop.eip+xml`; route files saved earlier as `application/x-camel-route` still open) |

A **Google document** is not a file format but a conversion Google Drive
performs, so that format can only be dropped into Google Drive: the dialog
says so, and over the repository, the Desktop or OneDrive the cursor says
no. A Google document has no extension; the name is the document's title.

The editor switches to the new file only when the file is something it can
keep editing: a memo or an HTML file for Memo, any file for Sheet, the Text
Editor and the modelers, in the repository or in a drive alike. A memo saved as
plain text, like anything saved as a Google document, is a copy: the file
stays open, and the note says the copy was saved.

A file opened read-only — a mail attachment, which is not a file of the
repository or of a drive — can be saved only this way: *Save* is off and the
status bar says *Read-only* until the chip has been dropped somewhere, and
the editor then switches to the copy and can save it as usual.

## For app authors

The dialog is the shared component `<wt-save-as>` (`webtop/src/webtop/ui/`):

```html
<wt-save-as v-model:open="saveAsDialog.visible" :file-name="currentFile.name"
    :formats="saveAsFormats" default-format="memo" :labels="saveAsLabels"
    @saved="onSaveAsSaved($event.detail)"></wt-save-as>
```

- `formats` is a list of `{ id, label, extension, mimeType, convert?,
  targets?, produce(name) }`; `produce` makes the content the moment the
  chip is picked up. `mimeTypeOf(name)` lets the type follow the name.
  `convert: 'google-document'` with `targets: ['cloud:google']` is the
  Google document format.
- The chip is a save drag (below) of one file, the content as a `Blob`, with
  `saveAsToken`, `convert` and `targets`; the receivers answer on the
  `webtop-save-as` channel (`save-as-complete` with `path`, `name`,
  `mimeType`, the token and, for a drive, `cloud`). Its drag data also keeps
  the chip's earlier form (`{name, mimeType, content, saveAsToken,
  convert?}`): an editor package can run on an earlier platform, whose
  receivers read only that.
- `saved` fires with `{path, location, name, mimeType, format, cloud?,
  adopted}`. An app that switches to the saved file sets `adopted = true` on
  the detail; otherwise the component shows the "saved" note itself.
- The labels come from `saveAsLabels(t)` in `lib/save-as.ts` (global bundle
  `/etc/i18n/wt-save-as.<locale>.json`, keys `webtop.saveAs.*`), and
  `saveAsFormatLabel(t, key)` names the shared formats.

## Save drags

The chip is one sender of a more general drag: a **save drag** hands over one
or more files to be saved where they are dropped, whatever their type and
size. The Content Browser (a folder of the repository or of a drive) and the
Desktop (its background, or a folder icon) receive it, through one shared
receiver (`lib/save-drop.ts`).

### Sending one

An app sends a save drag with `startSaveDrag` from `lib/drag-save.ts`, from
its `dragstart`, and ends it with `endSaveDrag` from its `dragend`; a Tasks
form uses the same two through its host (`TasksFormHost.startSaveDrag`, see
`bpm-task-forms.md`).

```js
import { startSaveDrag, endSaveDrag } from '../../lib/drag-save.js';

onDragStart(event) {
  startSaveDrag(event, [
    { name: 'report.pdf', mimeType: 'application/pdf', size: 48213760,
      source: { kind: 'node', path: '/var/reports/report.pdf' } },
    { name: 'chart.png', mimeType: 'image/png',
      source: { kind: 'blob', blob: pngBlob } },
    { name: 'summary.csv', mimeType: 'text/csv',
      source: { kind: 'lazy', provide: async () => ({ kind: 'blob', blob: await makeCsv() }) } },
  ], {
    targets: null,       // or e.g. ['repository', 'cloud:google']: where it may land
    convert: null,       // 'google-document': Google Drive converts the files
    saveAsToken: token,  // optional: asks for an answer on the webtop-save-as channel
  });
},
onDragEnd() { endSaveDrag(); },
```

An item it cannot hand over (no name, no source, a source of an unknown
kind) is refused with a `TypeError`.

### The payload

The drag type is `application/x-webtop-save`. Live objects cannot travel in
drag data, so `startSaveDrag` puts the items on the **top** window
(`window.top.__webtopDragData.save`: `{items, targets, convert,
saveAsToken}`; the top window, not the parent, because a form inside an
app's frame is two frames down), and in the drag data what serialises:
`{items, targets, convert, saveAsToken}` with a blob as `{ kind: 'blob',
ref: <index> }`, a lazy source as `{ kind: 'lazy' }` and `saveTo` as the
kinds it takes. `text/plain` holds the names. `endSaveDrag` clears the top
window's data when it is still that drag's; a receiver clears it too once it
has taken the drop.

| Source | What it is | How it is saved |
| --- | --- | --- |
| `blob` | Bytes in the browser (a `Blob` or `File`; text is `new Blob([text], { type })`) | Sent up in chunks of 512 KiB, never read whole, then written: into a folder as a new file, to a drive by a job (`startExportCloudUpload`) |
| `node` | A file of the repository, in the workspace the Webtop runs in | Copied on the server, nothing passes through the browser: `copyNode` into a folder, a job (`startExportCloudFile`) to a drive. The person dropping must be able to read it |
| `lazy` | `provide()`, a function answering a `blob` or `node` source | Called the moment the file is dropped, for what is made only when it is wanted or is heavy to make. A failure is reported as the file not being readable. It runs in the sender's frame: if that frame goes away before it answers, the file is not saved and the progress waits until it is stopped (a `Blob` the sender made outlives its frame) |

`size` is optional (the progress uses it when given); `name` loses path
separators and control characters.

### `saveTo`: the sender writes the file

An item may also carry `saveTo`, functions with which the sender writes the
file on the server itself — for content only the sender knows how to take
out (an attachment inside a stored message, say). The receiver calls the one
for the kind of place it was dropped on instead of reading the source:

```ts
saveTo?: {
  /** Into a folder of the repository: answers the written file's path. */
  repository?(target: { path: string; name: string; overwrite: boolean }): Promise<{ path: string }>;
  /** To a drive: starts a job and answers its id; the receiver waits for it. */
  cloud?(target: { provider: string; driveId: string; folderId: string | null; name: string;
                   convert: boolean; conflict: 'fail' | 'replace' | 'rename' }): Promise<{ jobId: string }>;
}
```

What an implementation keeps to:

- An item with `saveTo` still has a source, for a receiver that does not know
  `saveTo` and for the kind of place `saveTo` does not cover.
- The receiver has already asked about a name the folder has: `overwrite` and
  `conflict` carry the answer. Overwriting a repository file replaces its
  content and keeps the file (version history, lock, access control and
  properties), and a file locked by someone else is refused — as
  `completeMultipartUpload` and `copyNode` with `overwrite` do.
- Write only in the workspace the Webtop runs in.
- `cloud` answers a job whose terminal event has the written `CloudEntry` as
  JSON in `resultDetail`, as `startExportCloudFile` does.
- A failure (a rejected promise, or a job that ends `failed`) is the item's
  failure: the receiver does not try the source as well, so nothing is
  written twice.

### What the receiver does

Files are written two at a time, after the names the place already has have
been asked about one by one (overwrite, skip, each with an "all" form, or
cancel). Bytes being sent stop at the next chunk when the progress is
stopped, and a drive job is stopped; a copy on the server, once started, runs
to its end. With `saveAsToken`, the answer on the `webtop-save-as` channel
names the first file as before (`path`, `name`, `mimeType`, `cloud` for a
drive) and, for more than one, all of them in `items`. The chip's older
`{name, mimeType, content}` is still taken, as one text file. Mail hands its
attachments over as save drags whose `saveTo` lets the server copy them (see
`webtop-mail.md`).
