# Cloud storage in the Content Browser

The Content Browser opens the user's Google Drive and OneDrive beside the
repository's folders: the same list, the same breadcrumbs, favourites,
history and back / forward, the same Inspector. Nothing is synchronized or
mounted. A listing is read from the provider when the user looks at it and
again after what the user does to it; a copy between a drive and the
repository is an action of the user and produces an ordinary file.

What a user needs first is the *files* bundle of a linked account
(Preferences › Linked accounts; see `linked-accounts.md`). An administrator
enables the providers there.

## Where things are

The sidebar's **Places** section lists the **Workspace**, which opens
`/content`, and below it the providers whose files bundle the user allowed. A
provider the administrator enabled but the user has not allowed yet is not
listed.

Clicking a provider shows its **drives**:

| Google | Microsoft | What it is |
| --- | --- | --- |
| My Drive | My files | The user's own drive |
| Shared drives | Libraries | The shared drives the user is a member of; the document libraries of the SharePoint sites the user follows |

A shared drive or library looks the same to every member and is named by the
same ids for everyone, so a location in one can be passed from one person to
another; a location in someone's own drive cannot. A library is named "Site ›
Library", or by the site alone for its default library.

Below a drive, folders open as in the repository: a double-click goes down,
the breadcrumbs go up ("Google Drive › My Drive › 2026 › Invoices"), Back and
Forward and the Up key work, and the Dock preview shows the same names. The
path bar cannot be typed into here: a cloud location is made of the provider's
ids, which only the names stand for. Copying the path copies the names.

A folder's listing arrives a page at a time (200 entries) and the next page
loads as the list is scrolled. The list is ordered by the provider: the
*Name* header lists folders first and then by name, the *Date modified* header
newest first; the other headers do nothing in cloud storage. The grid view
shows the provider's thumbnails.

## Favourites, history and sessions

A cloud folder, a drive or the shared drives can be pinned as a favourite
(*Add to favorites* in its menu, or the pin in the history). The favourite
keeps the location as names under its name. A favourite of a provider the
user no longer allows is shown locked until the bundle is allowed again.

Opening a favourite, a history entry or a restored session lands on the
folder cold: the list is shown first with "…" in the breadcrumbs, and the
names above the folder are looked up and filled in (Google tells only the
parent of each folder, so this costs one request per level; the result is
remembered for a minute). A folder that is gone, or a shared drive the user
is no longer a member of, takes the list to the listing above it with a
message.

## What a cloud item offers

The context menu of a file or folder of a drive:

| Entry | What happens |
| --- | --- |
| Open | A folder is listed. A file opens in the app of the Webtop for its type (see *Opening a cloud file in an app* below); a Google document or an Office file opens where the provider edits it, in a new tab. |
| Open at Google Drive / OneDrive | The provider's own page for the item, in a new tab. |
| Copy link | Copies the provider's link to the item — the one thing another person can open, with their own access at the provider. |
| Download | The file's bytes, through the Webtop (a Google document as its Office export). |
| Copy to repository… | A folder of the repository is picked (the picker starts at the repository folder last shown); the selected items are copied there, folders with everything in them. A Google document becomes its Office export. |
| Put a link in the repository… | A small file of type `application/vnd.mintjams.webtop.cloud-link+json` per item, which opens the item at the provider. |
| Rename | Renames at the provider. |
| Add to favorites | A folder. |
| New Folder | Beside the selection (also on empty space). |
| Delete | Moves the item to the provider's trash, where it can be restored. The dialog says so. |

The menu of a repository file or folder gains **Copy to cloud storage…**: the
provider is chosen when several are enabled, the account is linked and the
bundle allowed on first use, and a folder of a drive is picked. Folders are
copied with everything in them, up to 1,000 entries per folder.

The rows above a drive's folders (the drives, the shared drives) open and link
and can be pinned; nothing is made in them.

## Drops

Items drag between the repository and cloud storage as they drag within the
repository, and the cursor says what a drop would do:

| From → to | What happens |
| --- | --- |
| Within one drive | A move; Ctrl copies. Not into itself, and a plain move into the folder the items are in does nothing. |
| Between two drives of one provider | A copy, always (the providers do not move between drives). |
| Between providers | Nothing. |
| Cloud → repository (a folder of the list, or the Desktop) | A copy; a folder with everything in it. |
| Repository → cloud (a folder of the list, a drive's row, or a provider in the sidebar) | A copy; a folder with everything in it. |
| Files from the PC → cloud | Uploaded, folders made first: each file is staged on the server in chunks ([uploads.md](uploads.md)), then sent to the drive by a background job (*Uploads to a drive as jobs*, below). A name the folder already has is asked about: overwrite replaces the file's content, skip leaves it. Closing the progress only hides it; the uploads go on. |
| A mail attachment → cloud | A save drag whose job the Mail package starts on the server (`exportMailAttachment`, see `webtop-mail.md`): the attachment goes from the stored message to the drive without passing through the browser. |
| A save drag (an editor's *Save As* chip, see `webtop-save-as.md`) → cloud | Each file is sent to the drive by a background job (*Uploads to a drive as jobs*, below); the progress shows the bytes sent, and stopping it stops the job. A file of the repository goes from the server to the drive without passing through the browser. For an editor's chip, the editor switches to the file in the drive and keeps editing it there. A chip whose format is a Google document is accepted on Google Drive only; the editor keeps the file it has open and says the copy was saved, with a link to it at the provider. |

The listings above the drives (the drives, the shared drives) take nothing.
Copy and paste do the same as a drop; a cut is a move, so it can only be
pasted into a folder of the same drive.

A cloud item dropped on a chat conversation (the Chat app, a memo's
conversation) is not linked like a repository file: its name and the
provider's own link go into the message as text, since that link is what
another person can open.

## Uploads to a drive as jobs

An upload can take longer than a request should stay open, so two mutations
write to a drive as a background job, the same kind of job as a delete or an
archive download, and return at once with it (`JobRef`):

| Mutation | What it sends |
| --- | --- |
| `startExportCloudFile` | A repository file or folder, as `exportCloudFile` does. |
| `startExportCloudUpload` | Bytes the browser staged with `initiateMultipartUpload` / `appendMultipartUploadChunk` (`uploadId`), as a file of the given name and type. The staged bytes are discarded when the job ends, however it ends. |

Both take `conflict` for a name the drive folder already has (`RENAME`, the
default, `REPLACE` or `FAIL`); it applies to a file, and a folder is always
written as a new folder whose name gets a number when taken. What can be
checked at once is checked before the job is queued and refused with the
usual errors: the file or the staged bytes, the provider, and the account
(`CONSENT_REQUIRED` when it has to be linked or the files bundle allowed).

| | |
| --- | --- |
| Progress | `jobProgress(jobId)`, subscription and query. `itemsTotal` and `itemsProcessed` count bytes for a file and files for a folder. |
| Result | On `completed`, `resultDetail` is the written entry as the JSON of `CloudEntry`. |
| Failure | On `failed`, `errorMessage` says why: the provider's words, or a text starting with `consent_required` when the account has to be linked again or the bundle allowed. |
| Stop | `abortCloudUpload(jobId)`. What the provider received of an unfinished upload is dropped by the provider. In a cluster the abort reaches the job on its node at once, whichever node takes it. A small file the job has already sent stays in the drive. |
| A node restart | The job fails ("The node restarted before the job finished.") and is not run again, since the file could be written twice; the user saves again. |
| Cluster | The job runs on the node that accepted the mutation; its record is in the repository, so progress can be read on any node. `startExportCloudUpload` may reach another node than the one holding the staged bytes: the job then copies them to its own node first ([uploads.md](uploads.md#in-a-cluster)). |

In the Webtop, the cloud service has `startExportFile`, `startExportUpload`
and `abortExport`; `waitForJob` (`services/job-watch.ts`) follows the job with
the subscription and a poll of the record every 1.5 s, and resolves with the
terminal event; `cloudEntryOfJob` reads the written entry out of it, and
`isConsentRequired(event.errorMessage)` tells an account that has to be
linked. Files dropped from the PC and save drags dropped on a drive folder
of the Content Browser (an editor's chip, a mail attachment, any app's files)
are written this way. The
Content Browser's *Copy to cloud storage…* and its drops of its own items
still use `exportCloudFile`, which waits for the upload in the request.

## The Inspector

A cloud item shows its preview (an image, a video or an audio file plays from
the Webtop's own URL of the file; an Office document in OneDrive is shown in
Microsoft's embedded viewer; a Google document and any other file the
provider has a picture of show the provider's thumbnail), its name, type,
size, the dates, the **Owner**, whether it is **Shared**, and its
**Location** as names with a copy button, plus an **Open at provider** action. The repository's sections
(properties, access control, versions, locks, labels, the conversation) do not
apply and are not shown.

## Search

The search field above the list searches a drive through its provider. What
a search covers depends on the provider, and the search bar says which:

| Provider | Scope | The search bar says |
| --- | --- | --- |
| Google | The whole drive the folder is in: My Drive, or the shared drive. Drive's API has no "below this folder" condition. | "Searching all of My Drive", "Searching all of shared drive “Sales”" |
| Microsoft | The folder being browsed and everything below it. | "Searching in Documents" |

The words go to the provider, which matches them against names and, where
it indexes content, against content; the provider also decides the ranking.
A search of My Drive on Google also finds files shared with the user, since
Drive keeps them in the same corpus. The field is disabled above the drives
(the drives and the shared drives listings): a drive has to be open first.

Results arrive 100 at a time; the next page loads as the list is scrolled.
The providers give no total, so the search bar counts what has been loaded
("100 results so far", then "130 results"). The *Name* and *Date modified*
headers sort what has been loaded, in either direction; the other headers do
nothing, as in a listing.

A result's folder is not the one being browsed, so the list gains a
**Folder** column naming it; clicking the name opens that folder. Google
tells only the id of the folder, so the names of each result's folder are
looked up after the results are shown (one request per folder, remembered
for a minute); the column shows "…" until then. Microsoft names the folders
in the result itself. A Google file shared with the user has no folder of
the user's, and the column is empty. The Inspector's **Location** follows the
same look-up and says "Looking up…" meanwhile.

While a result is listed, the sidebar shows the facets the provider offers
in place of its other sections, without counts (the providers count
nothing):

| Facet | Choices | Providers |
| --- | --- | --- |
| Kind | Images, Videos, Audio, Documents, Folders (one at a time; choosing it again clears it) | both |
| Modified | Today, Past 7 days, Past 30 days, Date range (two dates, in the user's time zone) | both |
| Owner | Owned by me | Google |

*Clear* in the panel's header removes every choice. Google applies the
facets itself; Microsoft's search takes words only, so the server applies
the kind and the dates to the answers, reading on until a page is full.
A cloud search cannot be saved as a smart folder. Renaming or deleting a
result runs the search again; closing the search (the × in the search bar)
lists the folder again, with its breadcrumbs as they were.

## Opening a cloud file in an app

A double-click (or *Open*) on a file of a drive opens it in the app of the
Webtop registered for its type, as a repository file would open: the PDF
Viewer for a PDF, the Text Editor for text, Markdown, JSON and the like,
Memo for a memo or an HTML file it wrote, the BPMN and EIP modelers for
their diagrams, Sheet for a sheet. The app reads the file through the Webtop's own URL of it and,
in the editors, **Save** writes it back to the drive. The window's title and
the tab are the file's name; the Inspector shows the cloud item's rows.

A drive works out a file's type from its name, and reports a type it does
not know as plain bytes: a `.memo` or a `.sheet` on OneDrive, for one. For
such a file the Webtop goes by the name, using the extensions of the types
the apps declare for "New File", so the file is listed as what it is and opens in its
app. A type the drive does report is kept.

What the drive itself edits stays with the drive: a Google document (Docs,
Sheets, Slides, …) and an Office document (`.docx`, `.xlsx`, `.pptx` and the
older types) open in the provider's editor, in a new tab. A file no app of the
Webtop takes opens in a new tab too: Google shows it in its own viewer; a
OneDrive file's bytes are shown by the browser when it can (an image, a PDF)
and downloaded otherwise.

A drive has neither versions nor locks, so two people editing one file are
told apart only at the moment of saving: the Webtop writes the file on the
condition that it has not changed since it was read (the provider's ETag).
When it has, the save is refused, nothing is overwritten, and the editor says
*The file was changed elsewhere. Save it under another name.* and opens
*Save As* — the chip then writes the user's version wherever it is dropped.
There is no notice before that moment, and the editors do not reload a cloud
file that changed while it was open.

A save stages the bytes on the server first, as an upload does
([uploads.md](uploads.md)), and `writeCloudUpload` writes them over the file
with the ETag the editor read as `ifMatch`: a stale one is refused with the
code `CONFLICT`, and `"*"` writes whatever version the file is at. Once the
write is tried, the staged bytes are discarded, whatever the outcome. So a
file the editors save may be larger than one request through a reverse proxy
may carry.

Autosave is not offered for cloud files (every write is a request to the
provider, and the providers limit their rate); the editors save on the
button, on Ctrl+S and when a window with changes is closed, as they do in the
repository.

A cloud file can be dropped on an editor's window, as a repository file can,
and a restored session reopens the cloud files its windows had open (asking
the provider for each). The same mechanism opens a mail attachment, which is
not a file of anything, read-only: see `webtop-mail.md`.

For app authors: an app declares `fileHandles: true` in its `app.yml` and
opens its files through `lib/file-handle.ts` (`openFileHandle(instance.api,
launchOptions)`), which gives one object — `read()`, `write()`, `location`,
`readOnly`, the Inspector target — for a repository node, a cloud file and a
URL file alike. The shell hands such an app `launchOptions.file` for anything
that is not a repository path; an app without the flag is never handed a
cloud file, and the Content Browser opens the file at the provider instead.

## Where the pieces are

- `webtop/src/webtop/lib/cloud-location.ts`: the `cloud://<provider>/<driveId>/<folderId>` paths the Content Browser, the favourites and the sessions keep.
- `webtop/src/webtop/apps/content-browser/sources/cloud-source.ts`: the cloud listings (the two listings above the drives are made here), the crumbs, the location text.
- `webtop/src/webtop/lib/file-handle.ts`: how the editors open and write a repository file, a cloud file (staged, then `writeCloudUpload`) and a URL file (read-only) through one handle.
- `/bin/cloud.cgi/<provider>/<driveId>/<id>/<name>`: the bytes of a cloud file, with `?thumbnail=` for the grid and the Inspector (see `linked-accounts.md`).
