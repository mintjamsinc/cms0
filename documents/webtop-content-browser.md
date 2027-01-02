# Webtop Content Browser

Notes on the parts of the **Content Browser** that are not obvious from its
source: how a search result is paged and sorted, the labels a user can put on a
file, the grid view and where its thumbnails come from, the orientation of
images and videos that a background route maintains, and what the Inspector
shows for a video or audio file.

## Search results

A search (the keyword box at the top, or the *Properties* section of the sidebar)
is one XPath statement over `nt:file` nodes under the current folder. The
statement is sent through the platform's `xpath` GraphQL query and answered
**one page at a time** (`SEARCH_PAGE_SIZE` rows, 100). The first page is shown
as soon as it arrives; the next one is requested when the list is scrolled to
within `SEARCH_LOAD_MORE_MARGIN` of its end, and pages keep coming while the
list is too short to scroll. The count in the search bar is the index's exact
total; while pages remain it reads *showing N of M*.

Because only part of the result is loaded, **the server orders it**. The
statement carries an `order by` clause built from the list's sort column
(`SEARCH_SORT_FIELDS` in `app.ts`):

| Column | Orders on |
| --- | --- |
| Name | `@jcr:name` |
| Date modified | `@jcr:lastModified` |
| Modified by | `@jcr:lastModifiedBy` |
| Kind | `@jcr:mimeType` |
| Size | `@jcr:contentLength` |

Clicking one of these headers re-runs the search in the new order. The index
orders names by their bytes, so upper-case names sort before lower-case ones,
unlike the folder listing, which sorts on the client and ignores case. *Lock
owner* and *Version* are not indexed: those two headers sort what has been
loaded, on the client, as before.

A page that arrives after the search was closed, or after another search was
started, is dropped (`_xpathSearchSeq`).

The magnifier with an empty keyword box (and no condition) lists every
file under the current folder: the starting point for narrowing by facet.

## Conditions on properties

While a search result is listed, the *Properties* section of the sidebar
narrows it by the values of properties. *Add a condition* offers the standard
properties (created, created by, modified, modified by, MIME type, name, size)
and, under the name of each schema, the properties defined in the Schema
Manager; typing narrows the list by the schema's name, the label and the key.
Conditions on properties of different schemas can be combined. A property that
two schemas define with different types is listed but cannot be chosen, and
binary and reference properties are left out. *Apply* runs the search again.

| Property | Condition |
| --- | --- |
| String, name, path, URI | `=` equals, `A…` starts with, `…A` ends with, `…A…` contains; several values |
| With a list of choices | the checked ones |
| Boolean | true or false |
| Number | from and to, each with or without the bound itself; several ranges |
| Date | today, the past N days, or ranges as for a number, entered in the user's time zone |

The conditions must all hold; of the values, or the ranges, of one condition,
any may. Strings are compared as they are, upper and lower case told apart.

The section is the shared component `<wt-property-conditions>`
(`ui/wt-property-conditions.ts`), whose value is a list of plain condition
objects (`lib/property-conditions.ts`). Smart folders keep that list
(`propertyConditions`); one saved earlier, with `schemaKey` and
`conditions`, is still read and finds the same files.

### Opening the Content Browser already searched

An app that opens the Content Browser can have it show a search. The
conditions are in the sidebar, so the user sees what was searched for and can
change it. From a task form, for example ([bpm-task-forms.md](bpm-task-forms.md),
*openApp*; an app uses the ways in
[webtop-app-windows.md](webtop-app-windows.md)):

```js
host.openApp(contentBrowserId, {
  initialPath: '/content/legal',
  search: {
    conditions: [
      { property: 'contract:type', type: 'STRING', match: 'equals', values: ['A', 'B'] },
      { property: 'contract:endDate', type: 'DATE', ranges: [{ to: '2017-01-14T16:00:00Z' }] },
    ],
  },
});
```

| Key | Meaning |
| --- | --- |
| `property` | the property's name; required |
| `type` | its type (`STRING`, `LONG`, `DATE`, …). Left out, it is that of the schema that defines the property, or else told from the values. Better given: the schemas may not have it |
| `match` | for strings: `equals` (the default), `startsWith`, `endsWith`, `contains` |
| `values` | the values, any of which may match: strings, numbers, booleans |
| `ranges` | for numbers and dates: `{ from, to, fromExclusive, toExclusive }`, any of which may match. A date is an ISO 8601 instant; `from` or `to` may be left out |
| `sinceDaysAgo` | for dates: from the start of the day that many days ago; `0` is today |

A condition has one of `values`, `ranges` and `sinceDaysAgo`. One that cannot
be read, an unknown key included, stops the search with a message instead of
being skipped: a condition less would list files that were not asked for. An
empty list lists every file under the folder. `select` takes precedence over
`search`.

## Facets

While a search result is listed, the sidebar shows **facets** in place of the
*Favorites* and *Smart folders* sections; closing the search (the ×
in the search bar) brings those back. Each entry shows how many results
choosing it would leave.

| Facet | Values | Choice | Predicate |
| --- | --- | --- | --- |
| Kind | Images, Videos, Audio, Scripts, Documents | one | `jcr:like(@jcr:mimeType, 'image/%')` etc. for the media kinds; a script is a file of any script MIME type (`FACET_SCRIPT_FORMATS` in `app.ts`, `@jcr:mimeType='…'` over all of them); a document is anything that is neither a media kind nor a script |
| Orientation (with Images or Videos) | Portrait, Landscape, Square, Panorama | several, OR | `@mi:orientation='…'` |
| Format (with Documents) | PDF, Text, Markdown, Web, Memo, Rich text, Other | several, OR | `@jcr:mimeType='…'` over the MIME types of each format (`FACET_DOCUMENT_FORMATS` in `app.ts`); *Other* is `not(…)` of every listed MIME type, so templates, archives and the like land there |
| Format (with Scripts) | Groovy, TypeScript, JavaScript, Python, Shell | several, OR | `@jcr:mimeType='…'` over the MIME types of each language (`FACET_SCRIPT_FORMATS`); the languages together are what the Script kind matches, so there is no *Other* |
| Color | the swatch palette | several, OR | `@mi:color='…'` |
| Tags | the selected tags, then the 50 most frequent | several, AND | one `@mi:tags='…'` per tag |

Choosing a kind drops the orientation and format chosen under the previous
one. *Clear* in the panel's header removes every choice; closing the search
does the same.

*Save* in the panel's header saves the search as a smart folder, facets
included. The folder stores the selection next to the keyword and conditions
(`facets` in its definition; folders saved earlier have none) and restores it
when run. Its name lists what it searches for, then where: the properties of
the conditions or the keyword, each chosen facet, and the path, for example
*Images・Portrait・#event — /content/photos*.

The smart folders and the favorites are kept for each workspace (see *Settings
per workspace* in `workspaces.md`). The history of the paths shown is kept for
each workspace as well, but in the browser only.

### Counts

The counts come from the index's `facet accumulate` clause
([search-facets.md](search-facets.md)), fetched with no node through
`xpathFacets`. One statement carries every filter; it feeds the tag counts
(a tag narrows to files carrying all the chosen tags, so its count is taken
over the narrowed set) and every dimension with nothing chosen. Each
dimension with a choice gets one more statement with **its own filter left
out**, so an unchosen value still shows what choosing it instead would give:
with *Images* chosen, *Videos* still shows the number of videos. The kind's
statement also leaves out the orientation and format, which belong to it.

Kinds and formats are groups of MIME types: their counts are the
`jcr:mimeType` facet summed per group (`facetKindOf`, `facetFormatOf`; the
formats are those of the chosen kind). The
statements run alongside the list's first page; a result for an earlier
choice is dropped (`_facetSeq`).

## Labels: color and tags

A file can carry a **color** and any number of **tags**, shown in the list (a
dot before the name, up to three tags after it) and edited in the Inspector's
*Info* section. Folders have neither: the properties live on the file's
`jcr:content`, which is also where the search index reads them.

| Property | Type | Value |
| --- | --- | --- |
| `mi:color` | String | A key of the shared swatch palette (`lib/color-palette.ts`): `tomato`, `tangerine`, `banana`, `basil`, `sage`, `peacock`, `blueberry`, `lavender`, `grape`, `flamingo`, `graphite`. Absent when the file has no color. |
| `mi:tags` | String[] | The tags, in the order they were added. Absent when the file has none (the repository refuses an empty multi-value). At most 20 per file, each at most 50 characters, whitespace collapsed; the same limits as the Mail app's `mail:tags`. |

Both are written through the platform's `setProperties` mutation, as the MIME
type is. A cleared value deletes the property. The tag input suggests the tags
already in use: one count facet over every file the user can read,

```
//element(*, nt:file) facet accumulate top(@mi:tags, 200)
```

fetched with `first: 0` (no node is materialised; see
[search-facets.md](search-facets.md)), loaded once per Inspector and extended
with each tag the user adds.

Any String property is a keyword field and a facet dimension in the index, so
a search can filter on them (`@mi:color='tomato'`, `@mi:tags='draft'`, which
matches any value of the multi-value) and count them (`facet accumulate
@mi:color, top(@mi:tags, 20)`).

## List and grid view

The two buttons left of the pane toggles switch the file list between
**rows with columns** (the default) and a **grid of tiles**. The choice is
kept per user (`content-browser/listView` in the settings store), like the
panes. A tile is the same item as a row: selection, the rubber band, the
keyboard cursor, drag and drop, the context menu and the real-time updates
work unchanged, because the tiles carry the classes and handlers of the rows
and both render `filteredItems` in order. In the grid, Left and Right move
the cursor by one tile and Up and Down by a row of tiles (the grid's track
count); the sort button that appears beside the view buttons opens the
column and direction choices the headers offer in the list.

What a tile shows (`gridMediaKind` in `app.ts`):

| File | Picture |
| --- | --- |
| Image with `mi:thumbnail` | The thumbnail, through the download URL's property mode (`?property=mi:thumbnail&v=<mi:thumbnailVersion>`). |
| Image without one yet | The image itself, lazily (`loading="lazy"`): a file uploaded before the route ran, or one ImageIO cannot decode (WebP, HEIC). |
| Video | Its first frame in a `<video>` that gets its `src` only when the tile scrolls into view (`v-intersection`), so a folder of videos does not fetch every header at once. |
| Audio with `mi:thumbnail` | The embedded cover art, with a note badge. |
| Anything else, or a picture the browser could not load | The file's icon. |

The `v` in the thumbnail URL is `mi:thumbnailVersion`, the file's
modification time the picture was made from. It exists because the download
servlet validates a property binary by the file's `jcr:lastModified`, which a
property write does not touch: without it a thumbnail remade after the
content was replaced would be answered with a 304 from the browser's cache.
While the route is still working on a replaced file, the version is the old
modification time, so the URL is new for that content and served
`no-cache`; once the route has written the new picture the version equals
the file's modification time and the servlet caches it immutably
(`HttpCaching.applyAndCheckNotModifiedContentAddressed`).

## Orientation and thumbnails of media files

The route `webtop-media-metadata`
(`etc/eip/routes/webtop/media-metadata.xml`, class
`webtop.media.MediaMetadata` under `/usr/local/classes`) keeps these
properties on every image, video and audio file:

| Property | Type | Files | Value |
| --- | --- | --- | --- |
| `mi:orientation` | String | image, video | `portrait`, `landscape`, `square` (sides within 5 % of each other) or `panorama` (long side at least twice the short side). |
| `mi:width` | Long | image, video | Pixels, after the EXIF rotation is applied. |
| `mi:height` | Long | image, video | Pixels, after the EXIF rotation is applied. |
| `mi:thumbnail` | Binary | image, audio | A JPEG of at most 320 pixels on its long side (`THUMBNAIL_SIZE`), quality 0.82, drawn on white: the image, turned the way its EXIF orientation says, or the cover art embedded in the audio file. Absent when there is none or it could not be decoded. |
| `mi:thumbnailVersion` | Long | image, audio | The file's `jcr:lastModified` in epoch milliseconds when the thumbnail was made (see *List and grid view*). |

The Inspector shows the first three as an *Orientation* row once they
exist. The search index stores a Binary as an empty keyword, so the
thumbnail costs the index nothing; the GraphQL `properties` of a listed
node report it as a `BinaryPropertyValue` (its MIME type detected from the
first bytes, `NodeMapper.getBinaryPropertyMetadata`) without its bytes.

The thumbnail is decoded with ImageIO (JPEG, PNG, GIF, BMP), subsampled so
that no more than about twice the thumbnail size is materialised
(`decodeScaled`), halved step by step and then drawn bilinearly (`fit`). The
cover art is read from the container without Tika, which does not extract
pictures: the `APIC` (v2.3, v2.4) or `PIC` (v2.2) frame of an ID3v2 tag,
the `moov/udta/meta/ilst/covr` item of an MP4 or M4A, or the `PICTURE` block
of a FLAC file, preferring the front cover (type 3) when there are several.
An Ogg or WAV file yields none. A video gets no thumbnail: nothing on the
server decodes video, and the browser shows the first frame instead.

### How the route works

The repository posts an OSGi EventAdmin event `javax/jcr/Node/<ADDED |
CHANGED | MOVED | REMOVED>` for every node change, with the node's `path`,
`type`, the `user_id` of the session that made the change and, for a CHANGED,
the `properties` that changed (a change to `jcr:content` is reported on the
file). The route consumes them through the `eventadmin:` component, filtered
to `nt:file`, and acts on **an added file, or a changed file whose `jcr:data`
or `jcr:mimeType` changed** (`MediaMetadata.isContentChange`).

That condition is also what keeps the route from looping: its own write
raises a CHANGED that names `mi:orientation`, `mi:width` and `mi:height` (and
the modification stamps), never `jcr:data`, so it is dropped. So is every
other property change to the file, such as a new color or tag.

The size comes from Tika (`AutoDetectParser`): the EXIF / TIFF tags of a JPEG,
the header of a PNG, GIF, BMP or WebP, the track header of an MP4 or
QuickTime file. EXIF orientations 5 to 8 are a quarter turn, so their sides
are swapped. A file the parser cannot read, or larger than
`MediaMetadata.MAX_BYTES` (512 MB), keeps whatever it had; a file whose MIME
type is no longer `image/*`, `video/*` or `audio/*` loses every property, an
audio file the orientation, a video the thumbnail. The thumbnail is remade on
every content change, and removed when the new content yields none, so the
picture never outlives the content it was made from.

In a cluster every node receives the same event (the journal replays a
commit as local events on the other nodes), so the route runs on each. The
first node to get there writes the size and the thumbnail in one commit; a
node that then finds `mi:thumbnailVersion` equal to the file's
`jcr:lastModified` returns without reading the file
(`MediaMetadata.hasCurrentThumbnail`). Two nodes that read the file before
either has committed both write, with the same values. A video has no
thumbnail, so each node reads its size and writes only what differs.

The file is read and written **as the user who made the change**
(`ScriptAPI.createServiceUserContext(user_id)`), so the route never touches
what that user could not; a change without a repository user (a deployment, a
system job) runs as the system. Like the Mail route, the context is put on the
exchange as `mi:cms.context` and closed in `doFinally`.

The route is deployed with the seed into every workspace (`scripts/assemble-seed`
copies it and the class from the `system` assets) and reacts to that
workspace's events (the component's default).

### Existing files

The route reacts to changes, so files that were already in the repository
have no orientation or thumbnail until their content is next written; the
grid shows such an image itself and such an audio file as its icon. To fill
them in, run the class over a query from a script or a route, for example

```
/jcr:root/content//element(*, nt:file)[jcr:like(@jcr:mimeType, 'image/%') and not(@mi:thumbnailVersion)]
```

(or `audio/%` for the cover art) and call
`webtop.media.MediaMetadata.create(context).update(path)` for each path.

## Video and audio in the Inspector

The preview at the top of the Inspector shows an image as it is; a file whose
MIME type is `video/*` or `audio/*` gets the browser's own player instead
(`<video controls>`, or a spectrum view above an `<audio controls>`). The
player loads the same download URL the image preview uses, with
`preload="metadata"`, so selecting a file fetches only its header. The
download servlet answers Range requests, so seeking and playback stream the
part that is needed rather than the whole file.

Nothing is decoded on the server: the browser plays what it can. A file the
browser cannot play (an AVI, a WMV, a codec the platform lacks) raises the
element's `error` event and the preview falls back to the file icon, the same
way a broken image does.

The spectrum of the audio preview is drawn with the Web Audio API: on the
first play the `<audio>` element is routed through an `AnalyserNode`
(`lib/spectrum-canvas.ts` draws the bars; the Radio app draws its spectrum with
the same module). The context is created inside the play gesture, so it starts
running, and the element stays connected while the audio preview is shown.
Where Web Audio is unavailable the file plays without the spectrum.

Once the player has read the file's header, the *Info* section shows what the
browser knows:

| Row | Source | Shown when |
| --- | --- | --- |
| Duration | `HTMLMediaElement.duration`, as m:ss or h:mm:ss | finite and above zero (a live stream has none) |
| Dimensions | `videoWidth` × `videoHeight` | a video, unless the *Orientation* row already shows `mi:width` × `mi:height` |
| Bitrate | file size × 8 ÷ duration, as kbps or Mbps, marked *average* | duration and size are known |

The codec, the sample rate and the channel count are not available to the
browser. They would come from Tika through the `webtop-media-metadata` route,
the way the orientation does, in properties of their own.

## Drops from other apps

Besides files from the PC and its own items, the file list accepts two kinds
of drops from other Webtop windows. Apps run in their own frames, so a drag
across windows carries its payload twice: in the drag data, which the browser
hands over on drop, and on the parent window (`__webtopDragData`), which the
list reads while the drag is still over it to choose the cursor.

| Drag type | From | What happens |
| --- | --- | --- |
| `application/x-webtop-save` | A save drag: the editors' *Save As* chip (the shared `<wt-save-as>` dialog), or any app or form that hands over files to save (see `webtop-save-as.md`, *Save drags*) | Each file of the drag is written as a new file of the folder being browsed or of the folder row it was dropped on. Bytes made in the browser go up in chunks like a file from the PC; a file of the repository is copied on the server; a sender that writes the file itself is left to do it. Into cloud storage, each file is sent by a background job, and the progress shows the bytes sent. The sender is told where its files went over the `webtop-save-as` channel. `__webtopDragData.save.targets` names where a drag may land (`repository`, `cloud:google`, `cloud:microsoft`), and elsewhere — here as on the Desktop — the cursor says no. |

A name the folder already has is asked about with the conflict dialog, item
by item. Overwriting a file replaces its content and keeps the file: its
version history, lock, access control and properties stay. A checked-in file
is asked about first (check out, optionally check in again afterwards); a
file locked by someone else refuses it. In cloud storage, a name the folder
being browsed shows is asked about the same way and overwriting replaces the
drive's file; a name the list does not show gets a number.

The Desktop takes save drags the same way, on its background and on a folder
icon, with its own progress and conflict dialog. It does not ask about
checked-in files: one is refused with a message. Files from the PC dropped
on the Desktop overwrite in place too.

Only a payload with `items` on the parent window counts as an internal move
or copy of the browser's own items; the other payloads are looked at by
their own keys (`save`).

### Between the repository and cloud storage

The browser's own items carry `cloud` (`provider`, `driveId`, `id`) when they
come from a drive, and the list decides by where they come from and where
they land:

| From → to | What happens |
| --- | --- |
| Repository → repository | A move; Ctrl copies. A name the folder already has is asked about with the conflict dialog. When a copy overwrites a file with a file, the existing file stays and only its content is replaced (`copyNode` with `overwrite`): its version history, lock, access control and properties are kept. A checked-in file is asked about first (check out, optionally check in again afterwards), as an upload asks; a file locked by someone else refuses it. A folder on either side, or a move, replaces the existing item. The Desktop overwrites the same way but does not ask: a checked-in file there is refused with a message. |
| Cloud → the same drive | A move; Ctrl copies. A folder cannot go into itself or below, and a plain move into the folder the items are in does nothing. |
| Cloud → another drive of the same provider | Always a copy (the providers do not move between drives). |
| Cloud → another provider | Nothing; the cursor says no. |
| Cloud → repository, or the Desktop | A copy (`importCloudFile`), a folder with everything in it; a name the folder has gets a number. |
| Repository → cloud | A copy (`exportCloudFile`), a folder with everything in it. |
| Files from the PC → cloud | Uploaded through `/bin/cloud.cgi`, folders made first. A name the folder being browsed already has is asked about with the conflict dialog (overwrite replaces the content); on a folder row, a taken name gets a number. |
| Anything → the listings above the drives | Nothing. A drive's row takes a drop for its root, and so does a provider in the sidebar (the own drive's root). |

Copy and paste follow the same table; a cut is a move, so a cut pasted
anywhere but a folder of the same drive is refused.

## Cloud storage

The user's Google Drive and OneDrive open as locations of the list, beside the
repository's folders: the **Places** section of the sidebar lists the
providers whose *files* bundle the user allowed, below the **Workspace**, and a provider opens at its
drives (the user's own, then the shared drives or libraries). Folders,
breadcrumbs, favourites, history, the grid's thumbnails and the Inspector
work as in the repository; the context menu copies in both directions
(*Copy to repository…*, *Put a link in the repository…* on a cloud item,
*Copy to cloud storage…* on a repository item). See
`webtop-cloud-storage.md` for what cloud storage offers (drops, search and
its facets, the Folder column of a result, opening a cloud file in an app of
the Webtop) and what stays with the provider (Google documents and Office
files open in its editor).

## Recent Items

The widget `recent` (`widget.html`, `widget.ts`) puts on the desktop what the
user used lately, from the usage history the shell keeps in the browser (*What
the user used lately* in [webtop-app-windows.md](webtop-app-windows.md)). Its
heading chooses what it shows:

| Choice | Shows |
| --- | --- |
| Hidden | nothing; the size and place stay. The page holds no entry and asks the server nothing. The history goes on being recorded |
| Recent Apps | the apps started |
| Recently Opened Files | the files opened in an app; the choice of a widget just placed |
| Recently Saved Files | the files saved in an app, made with *New File*, or dropped from *Save As*. Uploads and copies are not saves |

The choice is kept for each placement, in the browser like the history itself.
Several can be placed.

A click opens the entry, a file in the app it was used in before. A repository
file is listed only when it can be read; what was found is used for 5 minutes.
A file that is gone, moved or renamed, or that the user may not read any more,
is left out but stays in the history. A cloud file is not looked up before it
is clicked.

The × on an entry takes it out of the history. The bin in the heading deletes
the history of one kind, or all of it. The files themselves stay, and so does
the history of the folders shown in the Content Browser, which is another one.

## New File

*New File*, in the Content Browser and in the menu of the desktop, offers the
file types the installed apps declare. The Webtop has none of its own: an
editor brings the types it edits, and they go when the app is uninstalled.
With no type declared, the menus do not show *New File*.

```yaml
# apps/sheet/app.yml
extensions:
  new-file:
    sheet:
      title: Sheet
      extension: .sheet
      mimeType: application/vnd.mintjams.cms.sheet+json
      order: 30
      module: new-file.js
```

| Key | |
| --- | --- |
| `title` | The name in the list, when the app's bundles have no `app.<relPath>.new-file.<name>.title`. |
| `extension` | Required, with its leading dot; it may have several parts (`.min.js`). Appended to the name entered unless it is there already. Two types may share one, as XML and EIP do: the file gets the MIME type of the type chosen, and where only the name is known the first in the list counts. |
| `mimeType` | Required. The type the file is created with. |
| `order` | The place in the list, lower first; types without one come last (1000). The first type is the one chosen when the dialog opens. The bundled apps use 10 to 130. |
| `module` | A `.js` / `.mjs` file inside the app directory that makes the content of a new file. Without it the file starts empty. |

A type without a usable extension or MIME type is dropped, and so is one
whose `module` leaves the app directory. The types are always on: a folder's
`.extensions.yml` has no say in them. The server hands them out as
`App.newFiles`.

The app decides what a new file holds. The module's default export is called
with a context when a file is created, and answers with the function that
makes the content:

```js
export default function (ctx) {
	return {
		async create(file) {
			return `<h1>${file.name}</h1>`;
		},
	};
}
```

| | |
| --- | --- |
| `file` | `type` (the name in `app.yml`, so one module can serve several types), `name` (the full file name), `folder` (its path) and `mimeType`. |
| `ctx` | `api` (as an app's `instance.api`), `userId`, `locale` and `t(id, params, fallback)`, a string of the module's own app. |
| Answer | A string, written as UTF-8, or bytes: a `Blob`, an `ArrayBuffer` or a typed array. An empty string makes an empty file. |

The file is created with that content in one step. When the module cannot be
loaded, throws, answers with anything else or takes longer than 30 seconds,
**no file is created** and the dialog stays open: it shows the message of an
error `create` threw, or that the file could not be created.

The module must be self-contained. The desktop's dialog belongs to the shell,
which has no import map, so `@webtop/runtime/…` cannot be imported there; the
build of a bundled app fails when its `new-file.ts` imports from the Webtop.

What the bundled types start with:

| Type | Content |
| --- | --- |
| HTML | An empty page: the language of the user, UTF-8, the viewport and the file name as its title. |
| Memo, Sheet | An empty memo, an empty workbook. |
| BPMN | A process with its start event, named after the file and **not executable**: in `/etc/bpm/processes` it is no process definition until *Is Executable* is turned on in the BPMN Modeler. |
| EIP | A route from a `direct:` endpoint to a log step: once deployed it is idle until another route calls it. |
| The others | Nothing. |

The process id, the route id and the endpoint are new for every file, so a new
file never becomes a version of another process or replaces another route. A
type whose files are deployed where they are written should start the same
way, with content that does nothing by itself.

The declared extensions also tell the type of a file in cloud storage that
the drive does not know (see [webtop-cloud-storage.md](webtop-cloud-storage.md)).

Source: `lib/new-file-types.ts` (both dialogs),
`org.mintjams.rt.cms.internal.graphql.AppNewFiles` (the declaration),
the `new-file.ts` of `text-editor`, `memo`, `sheet`, `bpmn-modeler` and
`eip-modeler` (the content).

## Extensions

Another app can add to the Content Browser, in the folders that ask for it:
a column with a state for each row, items in the context menu, and a note
above the list. What is added is declared by the app; where it applies is
said by the folder.

### What an app declares

`app.yml` names the extensions the app offers, each a module of the app:

```yaml
# apps/site/app.yml
extensions:
  content-browser:
    drafts:
      title: Site (drafts)          # for the person who reads .extensions.yml
      module: browser/drafts.js     # inside the app directory
    public:
      title: Site (public site)
      module: browser/public.js
```

The key under `extensions` is what is extended; the names under it are the
app's own. The server hands them to the shell with the app
(`App.extensions`: `kind`, `identifier`, `title`, `icon`, `module`). A
module path that leaves the app directory, or is not a `.js` / `.mjs` file,
is dropped.

The Content Browser reads `extensions.content-browser`, and
`extensions.content-browser-menu` and `extensions.content-browser-column`
for menu items and columns that apply everywhere
(*Menu items for every folder* and *Columns for every folder*, below). It
ignores every other key under `extensions` — in `app.yml` as in `.extensions.yml`.
The same `extensions` holds what an app adds to the Dashboard
(`extensions.dashboard`, [webtop-dashboard.md](webtop-dashboard.md)) and
the desktop widgets (`extensions.widgets`) and the types of *New File*
(`extensions.new-file`, above); those are not turned on by folders, and are
not listed in `App.extensions` but in `App.dashboard`, `App.widgets` and
`App.newFiles`. Nor are the handlers of desktop sessions
(`extensions.desktop`, [desktop-apps.md](desktop-apps.md)), which the server
alone reads. What an app adds to the Text Editor (`extensions.text-editor`,
[webtop-text-editor.md](webtop-text-editor.md)) and to the icons of the desktop
(`extensions.desktop-icon-menu`, *Menu items for the desktop's icons*, below)
is listed in `App.extensions`, and is not turned on by folders either.

### What a folder turns on

A file `.extensions.yml` in a folder turns extensions on for the folder and
everything below it:

```yaml
# /content/drafts/.extensions.yml
content-browser:
  - site/drafts                 # <app relPath>/<name>
  - use: blog/posts             # the same, with settings for the extension
    options:
      feed: /content/public/feed
  - use: shop/items
    enabled: false              # kept in the file, turned off
```

- **The nearest file counts**, as with `.web.yml`: the browser walks up from
  the folder shown and takes the first `.extensions.yml` it finds, and only
  that one. A file with an empty list turns everything off below it.
- **The file names extensions; it never says which code runs.** Only what an
  installed app declares can be turned on, so someone who can write a folder
  cannot make other people's browsers run a script of their choosing.
- **An item no installed app declares is dropped without a word.** Removing
  an app leaves its items in the files (see *Packages* below); nothing is
  shown for them, and they work again when the app is back.
- A file that is not YAML turns nothing on; the browser says so in the
  console, once per file.

The server resolves the file: `folderExtensions(paths)` answers, for each
path (a folder, or a file's folder), the folder whose `.extensions.yml`
counts (`root`) and its enabled items (`kind`, `use`, `options`), read as the
caller — a file the caller cannot read does not count. The browser asks once
per folder shown, and once per page of a search result for the folders of
its rows.

### The module

The module's default export is called once per extension and root, with a
context, and answers with hooks. Every hook is optional, and all of them
hand back **data**; the browser draws it.

```js
export default function (ctx) {
	return {
		column: { title: 'Site' },
		// path -> { label, tone, title }; a row without an entry shows nothing
		async states(items, folder) { … },
		// [{ id, label, icon, danger, disabled }]; synchronous: a menu does not wait
		menu(selection, folder) { … },
		// a menu item or a button of the note was chosen
		async run(id, selection, folder) { … },
		// { text, tone, actions: [{ id, label }] } or null
		async banner(folder) { … },
	};
}
```

| `ctx` | |
| --- | --- |
| `root` | The folder of the `.extensions.yml` that turned the extension on. |
| `options` | The item's `options` (an empty object without). |
| `api` | The browser's `instance.api`: `graphql`, `eventHub`, `content`, `i18n`. |
| `userId`, `locale` | The signed-in user and the display language. |
| `t(id, params, fallback)` | A string of the extension's own app (`app.<relPath>.*`). |
| `openApp(options)` | Opens the extension's app with launch options (a singleton gets them as `app-reopen`). |
| `open(request)` | Opens any app or file, as `instance.open` does ([webtop-app-windows.md](webtop-app-windows.md)), and resolves to its result: `{ opened: true, appId }`, or `{ opened: false, reason }` when there is no such app or file. Content Browser 1.6.0. |
| `openFolder(path)`, `select(paths)` | Moves the browser. |
| `refresh()` | Asks the browser to call `states` and `banner` again: for a change the extension learned of that the folder's own events do not show. |
| `notify(text, tone)` | A toast in the browser's window. |
| `ask({ title, message, detail, icon, tone, buttons })` | A short question in the browser's own dialog; resolves to the `id` of the button pressed, or `null` when it was closed (Escape, or another question asked over it). `buttons` are `[{ id, label, primary, danger, disabled }]`, at most four; a disabled one cannot be pressed. `detail` is a second, smaller paragraph; `icon` a `bi-*` class before the title. Rejects without a title or message, or without a button. |
| `launch(url)` | Hands an address of a desktop app's URI scheme (`ms-word:…`) to the computer, which starts the app registered for it; the browser asks the user first. The address goes to a hidden frame and is kept nowhere. Throws for an address of a scheme that would load something in the browser instead (`http`, `https`, `javascript`, `data`, `blob`, `file`, `about`, …). |

`items` and `selection` are rows as `{ path, name, isCollection, mimeType,
modified, lockOwner }`; a selected row also carries `state`, what the
extension said of it last. `folder` is the folder shown, or `null` in a
search result, whose rows come from many folders and which shows no note.
`tone` is `neutral`, `info`, `success`, `warning` or `danger`; anything else
is `neutral`.

When the hooks run:

| Hook | When |
| --- | --- |
| `states` | A folder is opened; a page of a search result arrives; rows change (the folder's `nodeChanged` events, after the rows are read again); `refresh()`. |
| `menu` | The context menu opens, on rows or on the empty area of the list. |
| `banner` | With `states`, except in a search result. |

What the browser does with the answers:

- **List**: one column per extension, left of *Lock owner*, shown only while
  an extension with a `column` is in force; the state is a chip (`label`, in
  the color of `tone`, `title` as its tooltip). The column is not sortable.
- **Grid**: the chip of the first extension that has one, under the name.
- **Menu**: the extensions' items as a group of their own, before *Delete*
  (and at the end of the empty area's menu). One that is `disabled` (Content
  Browser 1.6.0) is shown and cannot be chosen: for something the selection
  does not allow, where a missing item would leave the person looking for it.
- **Note**: one line above the list per extension, its text and up to three
  buttons.

Nothing an extension does holds the list back: the list is shown first and
the states are added when they arrive, `states` and `banner` are given five
seconds, and a module that fails to load, throws or answers late is logged
and left out. An extension cannot remove or replace what the browser offers,
and it is for showing, not for protection: whoever can write a folder can
also turn an extension off there, so what must not happen is refused by the
server, with access control and locks.

What an extension asks before an action it was chosen for — "open it
read-only or edit it?", "end the editing?" — it asks with `ask`, where the
action was chosen. Screens of its own (a comparison, a preview, a form)
belong in its app's window, opened with `openApp`.

### Menu items for every folder

An item that is about the files themselves, and not about a place, is declared
under a key of its own. It needs Content Browser 1.6.0; an older one ignores
it.

```yaml
# apps/transcript/app.yml
extensions:
  content-browser-menu:
    read:
      title: Transcript
      module: browser/menu.js
```

It is in force wherever the app is installed: no `.extensions.yml` turns it on
or off, and its items are in the menu of every folder of the repository and of
a search result. They are not in the menus of cloud storage.

The module is written as above, with two differences: of the hooks, only
`menu` and `run` are called; and there is no folder that turned it on, so
`ctx.root` is `null`, `ctx.options` is empty and a selected row has no
`state`. It is called once per window. The items stand in the group of the
extensions, after those of the folder's own.

```js
export default function (ctx) {
	return {
		menu(selection) {
			if (selection.length === 0) return [];      // the empty area of the list
			return [{
				id: 'read', icon: 'bi-mic', label: ctx.t('app.transcript.menu.read'),
				disabled: !selection.every((i) => (i.mimeType || '').startsWith('audio/')),
			}];
		},
		async run(id, selection) {
			await ctx.open({
				appId: '51d5e4ba-d4f4-4829-8f52-b89936cf1dab',     // the Text Editor
				options: { openAction: { use: 'transcript/read', files: selection.map((i) => (
					{ path: 'jcr://' + encodeURI(i.path), name: i.name, mimeType: i.mimeType }
				)) } },
			});
		},
	};
}
```

The module is loaded in the background when the window shows its first folder,
and looked for again when a folder is opened, so an app installed meanwhile is
taken up without opening the window again. The menu does not wait for it.

### Columns for every folder

A state that is about the files themselves, and not about a place ("being
edited"), is declared in the same way. It needs Content Browser 1.7.0; an
older one ignores it.

```yaml
# apps/transcript/app.yml
extensions:
  content-browser-column:
    running:
      title: Transcript
      module: browser/column.js
```

It is in force wherever the app is installed, as the menu items above are: in
every folder of the repository and in a search result, not in cloud storage,
and no `.extensions.yml` turns it on or off. Of the hooks, only `column` and
`states` are used; `ctx.root` is `null` and `ctx.options` is empty.

**The column is shown only while a row has a state.** One in force everywhere
would otherwise stand empty in nearly every folder. It stands after the
columns of the folder's own extensions. A column that should be there even
when it is empty belongs to a place: declare it under `content-browser`.

`states` is called for every folder that is opened, so it returns at once when
no row can have a state (by the file name, say), and asks the server about the
others together.

### Menu items for the desktop's icons

The icons of the Webtop's desktop are files and folders too, and the shell,
not the Content Browser, draws their context menu. An item for them is
declared under a key of its own. It needs platform 1.10.0; an older one
ignores it.

```yaml
# apps/transcript/app.yml
extensions:
  content-browser-menu:
    read:
      title: Transcript
      module: browser/menu.js
  desktop-icon-menu:
    read:
      title: Transcript
      module: browser/menu.js        # the same module
```

The module is written as one for `content-browser-menu`, and one file can
serve both: `menu` and `run` are called, and `ctx` has the same functions. An
app says for each place whether its items belong there, so what is declared for
the Content Browser alone does not turn up on the desktop.

On the desktop, `folder` is the user's desktop folder, the selection is never
empty (the background has no items of apps), `ask` shows the question in a
dialog of the shell, `notify` shows a notice under the app's name, `refresh`
reads the icons again, `select` selects icons, and `openFolder` opens a window
of the Content Browser. The items stand in a group of their own before
*Delete*. The modules are loaded in the background when the desktop has icons,
and again when an app is installed, updated or removed.

The shell's own items follow the Content Browser's: *Copy*, *Cut* and *Paste*
(one clipboard for both), *Lock*, *Lock Including Contents* and *Unlock*, *Enable
/ Disable Referenceable*, and the steps of version control, each offered under
the same conditions.

Source: `services/desktop-icon-menu.ts` (the extensions),
`services/desktop-file-actions.ts` (the shell's own items),
`lib/extension-module.ts` (what the two places share).

### More than one place

An app that offers a menu item and a column everywhere declares both, each
with a module of its own; what they share goes into a third module that both
import. The two are separate instances: `state` is not set on the rows given
to the menu. `ctx.refresh()` of the menu's makes the browser ask the column
again.

### Packages

A package turns its extensions on with the `extensions` section of a
provisioning descriptor (see [cms-provisioning.md](cms-provisioning.md)),
which adds its items to a folder's `.extensions.yml` without touching what
is there. The file is not placed through `deploy/`: it is shared by every
app and by the people who run the workspace, and a deployed file is
replaced on every update.

Uninstalling a package leaves the items it added, as it leaves everything
provisioning made; they are ignored from then on.

Source: `apps/content-browser/extensions.ts` (the host),
`org.mintjams.rt.cms.internal.extensions.FolderExtensions` (the two
descriptors, the resolution, adding an item).
