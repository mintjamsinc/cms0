# Webtop Sheet

Sheet is the Webtop's spreadsheet: cells, formulas, and a little decoration
(borders, background and text colours, bold, alignment, merged cells, number
formats), with sorting, filters and find & replace. One window holds one
workbook, which may have several sheets.

It is a spreadsheet of the Webtop's own. It keeps its own file format and
does not read or write the files of other spreadsheet programs; there are no
macros, charts or pivot tables, and two people do not edit one workbook at
the same time.

The cells, the formulas and the spreadsheet's toolbar come from the
open-source spreadsheet library [Univer](https://github.com/dream-num/univer)
(Apache-2.0; see `webtop/THIRD_PARTY_LICENSES.md`). Sheet is the window
around it: opening and saving, "Save As", printing, version control,
read-only files, the Inspector, and the question asked when a window with
unsaved changes is closed.

## The file

A sheet file has the MIME type `application/vnd.mintjams.cms.sheet+json` and
the extension `.sheet`. Content Browser and the desktop offer it under "New
File" as *Sheet*, and opening one starts the Sheet app.

The content is JSON in a small envelope:

```json
{ "version": 1, "type": "univer", "workbook": { … }, "display": { … } }
```

| Field | |
|---|---|
| `version` | The version of this envelope: `1`. |
| `type` | The library whose snapshot `workbook` is: `univer`. A file with another `type`, or a newer `version`, is not opened. |
| `workbook` | The workbook as the library saves it. An empty object is a new, empty workbook; that is what "New File" writes. |
| `display` | The text of the cells whose text is not simply their value. Optional. |

What a reader needs from `workbook`:

| | |
|---|---|
| `sheetOrder` | The ids of the sheets, in the order of their tabs. |
| `sheets.<id>.name` | The sheet's name. |
| `sheets.<id>.cellData.<row>.<column>` | A cell; rows and columns count from 0. `v` is the value. A formula is in `f`, and `v` beside it is its result when the file was saved. `s` is the cell's look: the id of an entry of `styles`, or the look itself. |
| `styles.<id>` | A look: `bl` bold, `it` italic, `cl.rgb` text colour, `bg.rgb` background, `bd` borders (`t`, `r`, `b`, `l`), `ht` / `vt` horizontal and vertical alignment, `n.pattern` number format. |
| `sheets.<id>.mergeData` | The merged ranges (`startRow`, `endRow`, `startColumn`, `endColumn`). |
| `sheets.<id>.columnData.<column>.w`, `rowData.<row>.h` | Widths and heights in pixels, where they differ from `defaultColumnWidth` and `defaultRowHeight`. |

`v` is the raw value: a date is a serial number and an amount is a plain
number, whatever the cell shows. `display` holds what such a cell showed
when the file was saved, keyed sheet id → row → column:

```json
"display": { "s1": { "2": { "1": "2026-12-04", "4": "¥4,800" } } }
```

Only the cells whose text differs from their value are there. It is a cache:
the Sheet app writes it again on every save and never reads it. It is for
whatever shows a sheet without the spreadsheet library, which reads
`display` where it has an entry and `v` otherwise.

The results in the file are those of the last save. A formula whose result
changes with time (`TODAY()`) shows, to such a reader, the day the file was
saved; opening the file in Sheet and saving it brings them up to date.

`webtop/src/webtop/apps/sheet/sheet-document.ts` holds the MIME type, the
extension, and the functions that read and write the envelope
(`parseSheetDocument`, `serializeSheetDocument`). It does not import the
spreadsheet library.

## Opening and saving

- **Opening.** A sheet file opens from Content Browser or the desktop, each
  in a window of its own. Started without a file, Sheet shows a new workbook
  that has no file yet.
- **Save** (Ctrl+S) writes the open file. It is available when the workbook
  has a file and has changed.
- **Save As** gives a name and a chip to drag to a folder in Content Browser
  or to the desktop. What was written becomes the open file: the title and
  the next Save are its. A new workbook is saved this way the first time.
- **Unsaved changes.** The status bar says *Modified* or *Saved*. Sheet
  compares what it would save with what it last saved or opened, so moving
  the selection or scrolling does not count as a change. Closing a window
  with unsaved changes asks first.
- **A file that is not a sheet** (other content under the `.sheet` type, or
  a newer envelope) is not opened: the window says so and shows a new
  workbook without a file, so nothing can be saved over the original by
  mistake.

## Sorting, filters, find & replace

- **Sorting** is in the cells' menu (right-click): ascending, descending, or
  by several columns. It moves the rows, so it is a change like typing.
- **A filter** is put on the selected table with Ctrl+Shift+L or from the
  *Data* tab; each column's heading then has a button that chooses the rows
  to show. The filter is saved with the sheet. The rows it leaves out are
  left out wherever the sheet is shown as a table too: in print, and in a
  memo.
- **Find & replace** is a pane on the left of the window, as in Memo: the
  button at the right of the toolbar, or Ctrl+F (Ctrl+H too), opens it. See
  below.

### Find & replace

The pane finds as you type and marks the matching cells; the current one is
marked more strongly, and the sheet scrolls to it (moving to another sheet
when it is there). Enter, or the arrow buttons, go to the next match,
Shift+Enter to the previous one; the line under the fields counts them.
Escape selects the current match and goes back to the sheet.

| Setting | |
|---|---|
| **Aa** | Match upper and lower case. |
| Match the whole cell | A cell matches only when its whole text is the term. |
| Search in | This sheet, or all sheets of the workbook. On this sheet, when more than one cell is selected, only the selection is searched. |
| Search order | By rows or by columns: the order Enter goes through the matches. |
| Look in | The values the cells show, or the formulas written in them. A cell with a formula is replaced only when looking in formulas. |

**Replace** replaces the current match and goes on to the next; **All**
replaces every match at once and says how many it replaced. Either is a
change like typing, and one undo (Ctrl+Z) takes back a whole **All**. A file
that is read-only has no replace field. Hidden sheets and the rows a filter
leaves out are not searched.

The spreadsheet's own find dialog (the *Data* tab's button) is not used:
the pane does the same through the spreadsheet library, with the same
options.

Conditional formatting and input rules (drop-down lists, checkboxes) are
not part of Sheet. What they draw is worked out by the spreadsheet library
while the sheet is open and is not in the file's cells, so a memo and a
printed page would not show it.

## Printing

**Print** in the toolbar (Ctrl+P) prints the sheet in front: the cells it
uses, as they are now, saved or not. Nothing is written by printing.

The page shows the sheet as a table (see "A sheet as a table"), not the
window: the texts as the cells show them, the looks, the merged cells. The
table keeps the size it has on screen; a sheet wider than the paper is made
as wide as the paper, the columns keeping their proportions. The faint
lines between cells without a border are not printed, hidden rows and
columns and the rows a filter leaves out are not either, and a row is not
split over two pages. The page is named after the file, which a browser
uses for the header line and for the name of a PDF.

At most 5,000 rows and 100 columns are printed; a line under the table says
how many are left out. The other sheets of the workbook are printed one at
a time, each from its own tab. The paper's size, its direction and the
margins are the browser's print settings.

## Read-only

A file opens read-only when

- another user holds its lock, or
- what opened it names it read-only (a file that is not in the repository
  or in cloud storage, such as an attachment).

The status bar and the window's title say *Read-only*, the spreadsheet's
toolbar is disabled, and typing into a cell changes nothing. "Save As" still
works, and the copy it writes can be edited.

The lock is looked at when the file is opened. A file locked after that
stays editable in the window; the save is then refused by the repository,
the window shows the reason, and the changes stay in the window.

## Version control

A file under version control is saved as in the other editors. Saving a file
that is not checked out asks first: *Checkout*, or *Checkout & Checkin after
Save*, which checks the file in again as soon as it is written. After a save
of a checked-out file, the window offers *Checkin*, *Checkpoint* or *Keep
Editing*.

## Inspector

The Inspector on the right shows the open file, as in Memo and the Text
Editor: its details, properties, versions, permissions and conversation. The
button at the right of the toolbar, or Ctrl+I, shows and hides it; Ctrl+I
does so also while a cell is selected, and italic stays on the spreadsheet's
toolbar. Whether it is shown and its width are kept per user. A new
workbook without a file, and a file opened from an attachment, have nothing
to show in it.

When the Inspector puts an older version back, or cancels a checkout, the
workbook is opened again from the file. With unsaved changes in the window,
the Inspector asks first.

## Language and theme

The spreadsheet's menus follow the Webtop's language: Japanese, and English
for every other language. It follows the light and dark theme, also when the
theme is switched while the window is open. In the dark theme the
background and text colours of the cells are shown adjusted to the dark
background; the colours stored in the file do not change.

## Size

The spreadsheet library is large: the app's `app.js` is about 13.6 MB (about
3 MB compressed). It is loaded by the Sheet window only. The shell and the
other apps do not load it, and nothing outside `apps/sheet/` imports it.

## In a memo

A sheet can be shown in a memo as a table. In the Memo app, the slash menu
(type `/`) has **Sheet**; the block it inserts shows one sheet of a sheet
file, and prints with the memo. The block is Sheet's, added to the Memo
through the Memo's block extensions (`webtop-memo-blocks.md`).

- **Choosing the sheet.** A new block starts out edited and offers to make
  a sheet next to the memo (the memo's name is suggested; the new sheet
  opens in Sheet), or takes a sheet file dropped on it from the Content
  Browser. A memo that was never saved has no folder yet: save it first, or
  drop a sheet. A block without a sheet that is not edited says so, and
  takes a dropped sheet all the same. *Unlink the sheet* in the "…" menu
  of the edited block lets go of the sheet (the file stays as it is), so
  that the block can make or take another; it is there too for a sheet
  that is gone or may not be read.
- **A sheet of the repository only.** The block names the file by its
  identifier, which a file in cloud storage does not have: a sheet kept in
  cloud storage cannot be shown, and the block says so when one is dropped
  on it. A memo kept in cloud storage can show a sheet of the repository,
  but the pair is then in two places; the block is meant for memos and
  sheets that are both in the repository.
- **What is shown.** The first sheet and the cells it uses, as a table: the
  texts as Sheet showed them when the file was saved, the looks, the merged
  cells, the column widths. While the block is edited (*Edit block*), a
  form over the table says what is shown now, and chooses another sheet of
  the file and the cells to show (`A1:E6`; empty for all the sheet uses):
  *Apply* shows them. What is typed and not applied is dropped when the
  editing ends. At most 500 rows and 50 columns are shown; a line under
  the table says how many are left out.
- **Editing.** Not in the memo. *Open in Sheet* in the block's menu (*Edit
  block*, then "…"), or a
  double-click on the table, opens the file in Sheet. When Sheet saves, the
  table in the memo changes by itself.
- **Printing.** The table prints at the size it has on screen, without the
  faint lines between cells that have no border; a table wider than the
  page is made as wide as the page, the columns keeping their proportions.
- **What the memo stores.** A reference: the file's identifier, the sheet's
  name and the range. Nothing of the sheet is copied into the memo. Because
  the file is named by its identifier, the block follows it when it is
  moved or renamed. Copying the memo together with the sheet gives a memo
  that still shows the original sheet.
- **A sheet that is gone**, or that the reader may not read, shows as one
  line in place of the table. The reference is kept.

The block reads the file with the reader's own rights, each time the memo
is opened and whenever the file changes. It does not load the spreadsheet
library (the bundle the Memo loads, `apps/sheet/memo/table.js`, is about
18 KB), and calculates nothing: a formula shows the result of the last
save.

The editing of the block comes with Memo 1.2.0. With an older Memo, Sheet
1.2.0's block shows its sheet and takes a sheet dropped on it, but its range
cannot be changed and it cannot make a new sheet.

## A sheet as a table

`lib/sheet-table.ts` builds an HTML `<table>` from a sheet file. It is how
something other than the Sheet app shows a sheet, and how a sheet is
printed: the app draws its cells on a canvas, which a browser's print leaves
out, while a table is laid out and paginated like any other content. The
module reads the file only; it does not load the spreadsheet library and
calculates nothing. A formula shows its last saved result.

```ts
import { parseSheetDocument } from './lib/sheet-document.js';
import { buildSheetTable } from './lib/sheet-table.js';

const table = buildSheetTable(parseSheetDocument(content), { sheet: 'Sheet1', range: 'A1:E6' });
if (table.element) container.appendChild(table.element);
```

| Option | Meaning | Default |
|---|---|---|
| `sheet` | The sheet, by name or id. | The first sheet that is not hidden. |
| `range` | The cells, as `A1:E6` or one cell. | The cells the sheet uses: those with text, a background or a border, and the merged cells. |
| `maxRows`, `maxColumns` | The most rows and columns shown. | 500 and 50. |
| `gridlines` | Faint lines between the cells that have no border. | As the sheet has them set. |

Shown whole (no `range`, no column left out by the limit), the table ends
where the cells with something in them end, and text longer than that runs
on past the table's edge, as it does on the sheet. With a `range` or a
limit, text is cut at the edge.

The result holds `element` (the table, or `null` when there is no such
sheet or nothing to show), `sheetId`, `sheetName`, `range` (the cells
shown), and `omittedRows` and `omittedColumns` (what the limits left out).
`sheetNames(document)` lists the sheets for a chooser; `parseSheetRange` and
`formatSheetRange` turn `A1:E6` into numbers and back.

What the table shows:

| | |
|---|---|
| Text | The entry in `display` where the cell has one, the value otherwise. Always as text, never as markup. |
| Looks | Bold, italic, underline, strike, font size, text and background colours, horizontal and vertical alignment, wrapping, borders (thin, medium, thick, dotted, dashed, double). A cell's look goes over its row's, which goes over its column's. |
| Defaults | Numbers to the right, text to the left, bottom of the cell, as on the sheet. |
| Size | Column widths and row heights. Hidden rows and columns are left out, and so are the rows a filter of the sheet leaves out. |
| Merged cells | One cell over the rows and columns of the merge that are shown. |
| Long text | Text that does not fit runs over the empty cells to its right, up to the next cell with text. |

Not shown: the font family (the table takes the page's), text rotation,
rich text within one cell (its plain text is shown), and anything the open
app shows that is not in the file.

Every look is an inline style, so the table needs no stylesheet, and the
styles a page has for its own tables (a border and a padding on every cell)
are set back on the table's cells. Three custom properties are left to the
page:

| Property | On | Use |
|---|---|---|
| `--wt-sheet-gridline` | the table | The colour of the faint lines. Set it to `transparent` to leave them out, in print for example. |
| `--wt-sheet-width` | the table | The table's width on screen, for a print stylesheet that keeps it unless the page is narrower: `.wt-sheet-table { width: min(var(--wt-sheet-width), 100%) !important; }` |
| `--wt-sheet-print-width` | each `<col>` | The column's share of the table's width, to go with a width set that way: `.wt-sheet-table col { width: var(--wt-sheet-print-width) !important; }` |

Colours on a dark page: a cell with a background colour always gets a text
colour (its own, or black or white, whichever reads on the background). A
cell without a background takes the page's text colour. The spreadsheet
library writes its ordinary dark ink into each cell that is typed in, so a
near-black text colour on a cell without a background is treated as no
colour; any other text colour is kept.

## Where the code is

| | |
|---|---|
| `webtop/src/webtop/apps/sheet/` | The app: `app.ts`, `index.html`, `app.yml`, styles and messages. |
| `webtop/src/webtop/apps/sheet/sheet-document.ts` | The file format. |
| `webtop/src/webtop/lib/sheet-table.ts` | A sheet as an HTML table. |
| `webtop/src/webtop/ui/wt-find-replace.ts` | The find & replace form, shared with Memo and the Text Editor. Sheet shows only the **Aa** button (`toggles`) and puts its own settings in the `settings` slot; `app.ts` drives the library's find session with them. |
| `webtop/src/webtop/apps/sheet/memo/table.ts` | The block of the Memo app, declared in `app.yml` (`extensions.memo.table`); built to `apps/sheet/memo/table.js` by the same target. The build fails if it imports the spreadsheet library. |
| `webtop/src/webtop/apps/sheet/new-file.ts` | What "New File" writes, declared in `app.yml` (`extensions.new-file.sheet`). |
| `webtop/rollup.config.js` (`sheetConfig`) | The build target `sheet` (`npm run build:sheet`). The library's stylesheets and license are copied to `apps/sheet/vendor/univer/`. |

Only the library's open-source presets are dependencies, at a fixed
version: `@univerjs/preset-sheets-core`, and `-sort`, `-filter` and
`-find-replace` beside it. Its commercially licensed packages
(`@univerjs-pro/*`, and the presets named `advanced` and `collaboration`)
are not, and must not be added: they need a license to run without
watermarks and limits.
