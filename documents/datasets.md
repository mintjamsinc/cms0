# Datasets

A dataset is a folder whose direct child files are rows, with the typed
properties (columns) those rows carry declared once, in the folder. The
declaration lives in the repository next to the data, so the same rows are
seen by every memo that embeds the folder, by the Content Browser, by the
Inspector and by any XPath statement; nothing is copied into a document.

This note covers the descriptor, how the server exposes it, how the Inspector
and the Memo app use it, and the constraints that come from the search index.

## The descriptor (`.dataset.yml`)

A folder becomes a dataset by carrying a file named `.dataset.yml`:

```yaml
id: dmg4k2x9a          # required: the prefix of every stored property name
label: Equipment loans
description: Who has what, and until when.
properties:
  - key: status        # stored on each row as "<id>_<key>"
    label: Status
    type: STRING       # STRING | LONG | DOUBLE | DECIMAL | BOOLEAN | DATE
    required: true
    default: available # what a new row starts with
    choices:
      - value: available
        label: Available
        color: sage        # a swatch of the shared palette
      - value: loaned
        label: On loan
  - key: due
    label: Due
    type: DATE
  - key: tags
    type: STRING
    multiple: true
    print: false           # left out when the rows are printed
```

| Field | Meaning |
| --- | --- |
| `id` | A letter followed by letters, digits or underscores. Generated once when the dataset is created and never changed: every row's values are stored under names derived from it. |
| `label`, `description` | Shown to users. `label` falls back to the id. |
| `properties[].key` | Same shape as the id. The value is stored on the row's `jcr:content` under the property name `<id>_<key>`. |
| `properties[].type` | One of `STRING`, `LONG`, `DOUBLE`, `DECIMAL`, `BOOLEAN`, `DATE`; defaults to `STRING`. |
| `properties[].multiple` | Multi-valued property. |
| `properties[].required` | Reported to the Inspector as a required property; the Memo block does not let a cell of the column be emptied. |
| `properties[].print` | `false` leaves the column out when the rows are printed (the Memo app hides it under `@media print`); absent means printed. |
| `properties[].default` | What a row added from the Memo block starts with: a scalar, or a list for a multi-valued column. The server carries it as text (`defaultValues`) without checking it; the block leaves out a value the type cannot hold or that is not among the choices. A `DATE` column takes only `today`: the day the row is added, at 0:00 in the time zone of the user who adds it. |
| `properties[].choices` | Allowed values, each `{ value, label, color }` or a bare scalar. `color` names a swatch of the shared palette (`webtop/src/webtop/lib/color-palette.ts`: `tomato`, `tangerine`, `banana`, `basil`, `sage`, `peacock`, `blueberry`, `lavender`, `grape`, `flamingo`, `graphite`); the server carries it, the client tints the value's chip with it, and an unknown name shows as no color. |

Two more keys describe how the folder is used rather than what it holds:

| Field | Meaning |
| --- | --- |
| `managed` | `true` when the rows are written by a process (a route, a BPMN step) and people only look. The Memo app's block then offers no way to add, edit, move, rename or delete a row - no new-row input, no cell editor, no dragging on the board or the calendar - and says so in its pane. Columns can still be edited. It is a courtesy, not a guard: write access is the folder's ACL. |
| `view` | The block attributes a Memo block starts with when it is linked to the folder, in the shape a dataset template's `view` has (`view`, `group`, `date`, `sort`, `hidden`, `chart`, ...). Applied when a block is created for the folder or the folder is dropped on one, not on later reads, so a reader who switched the block to another view keeps it. A dataset created from a template carries the template's `view`. |

Both are carried by `node.dataset` (`managed`, `view`) and ignored by the
Inspector and the search.

The descriptor is parsed by `Datasets.java` (`org.mintjams.rt.cms.internal.dataset`)
with the same rules as `.web.yml`: a descriptor that is missing, unreadable or
malformed means "no dataset" and never breaks a read. A column with an invalid
key or an unknown type is skipped rather than defaulted, so a typo cannot
write values under a name with the wrong type. Duplicate keys keep the first.

Like `.web.yml`, the descriptor is configuration, never served over the web
(`CheckProtectedAction` answers 404 for the reserved name).

### Why the id prefix

The search index types a field by its name across the whole repository: the
first document that carries `due` as a Date makes `due` a date field, and a
later `due` written as a String breaks that field's index. Two datasets that
both name a column `due` with different types would collide. The id gives each
dataset a namespace of its own while the key stays readable in the descriptor
and in queries:

```
/jcr:root/home/users/alice/Desktop/Loans/element(*, nt:file)[@dmg4k2x9a_status = 'loaned']
  facet accumulate @dmg4k2x9a_status
```

The joined name needs no registered namespace (there is no colon), is a valid
JCR name and reads as one token in an XPath predicate.

### The Memo app rewrites the descriptor as JSON

When a column is added, edited or removed from a memo, the block writes the
descriptor back as JSON. YAML reads JSON, so the file stays a valid
`.dataset.yml` and the server parses it as before. A descriptor that is
already JSON is edited in place and keeps any keys the block does not know; a
hand-written YAML descriptor is rebuilt from the server's parsed view on its
first rewrite, which drops comments and anything the server ignored.

## GraphQL: `node.dataset`

The server resolves the dataset a node belongs to, the way it resolves
`webRender`, because the declaration lives in the folder and a client looking
at one row cannot see it:

```graphql
query {
  node(path: "/home/users/alice/Desktop/Loans/Projector.memo") {
    dataset {
      id
      path          # the dataset folder
      label
      description
      properties {
        key         # as written in the descriptor
        name        # the stored property name: "<id>_<key>"
        label
        type        # STRING | LONG | DOUBLE | DECIMAL | BOOLEAN | DATE
        multiple
        required
        print       # false only when the descriptor says so
        defaultValues # `default` as a list of texts, empty for none
        choices { value label color }
      }
    }
  }
}
```

| Node | `dataset` |
| --- | --- |
| A folder with a descriptor | Its own dataset. |
| A file directly inside such a folder | The parent folder's dataset. |
| The descriptor file itself | `null`: it is not a row. |
| Anything else | `null`. |

Only the direct children are rows; a descriptor does not apply to
subfolders. `GetNode` (the webtop's `contentService.getNode`) selects the field;
the listing and search queries do not, since every row of one folder shares
the folder's dataset.

## The Inspector

`wt-inspector` turns `node.dataset` into a metadata schema of the same shape
as the ones from `/etc/metadata/schemas` (key `dataset:<id>`, columns keyed
by their stored property name) and offers it first in the schema picker of
the Properties section. The first time a row is shown, the dataset schema is
selected on its own, so the row's columns appear with their labels, choices
and types, and the section's "add all missing properties" creates the columns
the row does not carry yet. A user who
switches to "No schema" keeps that choice through the row's next refresh.

A folder is the dataset, not a row, so the Inspector gives it no schema.

### A host's own pane

`wt-inspector` also lets its host take the panel over: while the host sets
`viewOptions.pane` (`{ title? }`), the Inspector keeps its frame and header
(showing `pane.title` when given) but renders its `pane` slot instead of the
node sections and overlays, and goes back to the node the moment `pane` is
cleared. The host keeps `target` bound throughout. The slot content is
compiled in the host's scope, as ichigojs slots are, so the host binds and
mounts whatever it likes there. The Memo app uses this for the dataset block
(below); any app with a selection that is not a node can use it the same
way, without touching the Inspector's internals.

## The Memo app: the dataset block

`/dataset` inserts a block (Tiptap node `datasetView`, see
`webtop/src/webtop/apps/memo/dataset-view.ts`). The memo stores only how the
block shows the folder; the rows and their values stay in the repository.

| Attribute | Stored in the memo |
| --- | --- |
| `path` | The dataset folder. `''` while the block is being set up. |
| `view` | `table`, `board`, `calendar` or `chart`. |
| `hidden` | Keys of the columns the block hides (table columns, board card fields). |
| `sort` | `{ key, dir }`; an empty key sorts by name. Applies to every view. |
| `group` | Board: key of the single-valued `STRING` column with choices whose values are the lanes. |
| `date` | Calendar: key of the `DATE` column rows are placed by. |
| `chart` | Chart: its kind, `bar`, `hbar` (horizontal), `line`, `pie`, `scatter`, `gantt` or `number`. Absent means `bar`. |
| `x` | Chart: key of the category column (the X axis, the slices); a number column for a scatter. |
| `y` | Chart: key of the number column the values come from; absent counts rows. |
| `agg` | Chart: how `y` is aggregated per category, `sum`, `avg`, `min` or `max`. Absent means `count`. |
| `series` | Chart: key of the single-valued choice or `BOOLEAN` column whose values split the data into series; absent for one series. |
| `bucket` | Chart: the bucket of a `DATE` category, `day`, `week`, `month` or `year`. Absent means `month`. |
| `start`, `end` | Gantt chart: keys of the `DATE` columns a row's bar starts and ends at. |
| `widths` | Table: column widths in pixels by key (`$name` for the name column); a column not listed has its default width. |
| `order` | Table: keys in display order; columns not listed follow in descriptor order. The name column is always first. |
| `wide` | Stretch the table, board or chart to the editor's width instead of the memo's text column (a calendar keeps the text column). |

In the HTML round-trip form the block is `<div data-dataset-view data-path=…
data-view=… data-hidden=… data-sort=… data-group=… data-date=… data-chart=…
data-x=… data-y=… data-agg=… data-series=… data-bucket=… data-start=…
data-end=… data-widths=… data-order=… data-wide>`; an attribute at its
default is left out.

**Editing the block.** The block has two faces. In the document it shows the
rows, and they are worked with as they are: a cell is edited, a row added or
deleted, a row's memo opened. Its header — the view dropdown (table / board / calendar / chart), the
view's own controls (the board's group column; the calendar's month, "Today"
and date column; the chart's kind and columns) and the "⋯" block menu —
appears only while the block is
edited. The block is moved like any other block, with
the editor's drag handle in the left gutter (`apps/memo/drag-handle.ts`).
The button *Edit block*, shown at the block's corner while the pointer is on
it, starts the editing; a click in the block does not. A block just inserted
is edited from the start, with the cursor in the name of the new dataset; a
block without a folder that is not edited shows a note in place of that
form. The editing ends with *Finish editing the block* in the "⋯" menu, with
a click elsewhere in the document, when the caret moves elsewhere, when the
tab changes, when the memo is printed, or when the block is destroyed.
Clicks in the Inspector, the toolbars or the shell's menus leave it as it
is. The blocks of other apps work the same way
(`apps/memo/block-editing.ts`, `webtop-memo-blocks.md`).

While a block is edited, the Memo app hands its *pane* to the Inspector
(`viewOptions.pane` and the `pane` slot, see above): the dataset's name and
path, the row count (and how many rows were left out), and the column list.
Columns are added, edited and deleted there; the table's column menu still
offers "Edit column…" and "Delete column…". Adding or editing a column opens
the app's own dialog, from the pane or the column menu alike. Deleting a
column or a row asks in the app's dialog as well, which stays open with the
error when the deletion fails. "Rename dataset…" of the block menu asks for the
label in the dialog that renames a row; left empty, the dataset goes by its id.
Switching to a board or a calendar picks the
first usable column when none is set, and the header's picker changes it. The
month a calendar shows is not stored: a reader lands on the current month.

**Table.** Columns have a fixed width each (`widths`, dragged at the header
cell's right edge; the empty last column takes what is left of the block).
Dragging a header cell onto another reorders the columns (`order`; dropped on
the left half it goes before that column, on the right half after). A choice
column shows its values as chips tinted with the choice's `color`. Columns
with `print: false` carry `is-noprint`, which the memo's print stylesheet
hides together with the block's controls.

**Board.** The group column must be a single-valued `STRING` column with
choices, so every lane is a known value. One lane per choice, in declared
order, tinted with the choice's color, plus a lane for each value in use that
is not a choice, and a "No value" lane when rows lack the value. A card shows
the row's name and up to three other visible columns. Dragging a card to
another lane writes that lane's value to the row's property; the lane's
"+ New" creates a row with the value set.

**Calendar.** A month grid in the user's preference time zone, one chip per
date a row carries (a multi-valued date column places the row several times),
rows without a date in a tray below. Dragging a chip to another day keeps the
row's time of day and changes the date; the "+" of a day creates a row dated
at midnight of that day. Chips of a multi-valued date column cannot be
dragged, since one chip does not say which of the dates to move.

**Chart.** An aggregation of the rows over one column, drawn with Chart.js
(`apps/memo/dataset-chart.ts`; only the controllers and scales the block
uses are registered). The header picks the kind, the X column, the value
(the row count, or a number column with sum / average / minimum / maximum),
an optional column to split the data into series, and, for a date X column,
the bucket (day / week / month / year). Each picker offers only the columns
whose type fits its role, so the kind and the columns together decide what
is drawn:

| X column | Y | Series | Drawn as |
| --- | --- | --- | --- |
| `STRING` with choices, `BOOLEAN` | count, or a number column aggregated | — | One bar / slice per value, in the choices' order and colours; a "No value" entry when rows lack one. |
| `STRING` without choices (tags too) | count / aggregate | — | One bar per value, biggest first; a multi-valued column counts a row once per value. |
| `DATE` | count / aggregate | — | One point or bar per bucket; the gaps between the first and last bucket are filled with zeros (up to 400 buckets). |
| number column | count / aggregate | — | A histogram: bins of a nice width (1, 2 or 5 × 10ⁿ) covering the values. |
| any of the above | count / aggregate | a single-valued choice or `BOOLEAN` column | Bars stack, lines overlay; one series per value in use, in the series column's colours. |
| number column (scatter) | number column | optional | One point per row at (x, y), coloured by series. |
| — (gantt) | — | optional | One horizontal bar per row, from its `start` date to its `end` date, on a time axis; see below. |
| — (number) | count / aggregate | — | A single figure with what it is under it. |

A Gantt chart is the one kind that does not aggregate. The header picks two
`DATE` columns, the start and the end (the first two date columns when the
kind is chosen), and optionally the series column that colours the bars. One
row is one bar, labelled with the row's name, in the block's sort order (sort
the table by the start column to get a timeline). The time axis runs in the
user's time zone with its grid on calendar boundaries — days, weeks, months
or years, whichever keeps the bars readable for the span — from the boundary
before the first start to the one after the last end, and a dashed line marks
the present moment when the axis covers it. The canvas grows with the rows,
one slot each. A row without a start or an end is left out and counted under
the chart; a bar whose start and end coincide keeps a minimum width so it can
still be seen and hovered. A multi-valued date column contributes its first
date.

Colours are the shared swatches: a value whose choice declares a colour keeps
it (the board's lanes, the table's chips and the chart agree), values without
one take swatches from a fixed order, and "No value" is graphite. The axis,
grid and tooltip colours follow the shell theme (`lib/chart-theme.ts`, shared
with the EIP Console) and are redrawn when the theme switches. The rows are
aggregated in the client from the same list the table shows, so the chart
follows every edit and live update; rows that lack the X value (dates,
numbers) or the Y value are left out and counted under the chart. A chart is
printed as it is drawn; the header's pickers are not.

**Setup.** A new block offers to create a folder next to the memo (a folder
plus an empty descriptor with a generated id), or takes a folder dropped from
the Content Browser. An unsaved memo has no "next to", so it asks to be saved
first; a dropped folder works either way.

**Rows.** Read through the search index with
`/jcr:root<path>/element(*, nt:file)` (direct children only, up to 500; the
status line says how many were left out) and filtered of the descriptor.
The name column is the file name without `.memo` and opens the row in a tab.
"+ New row" creates an empty memo in the folder with the columns' default
values; in a board lane or a calendar day the lane's value or the day goes
before the column's default (the "No value" lane gives none). A row that comes
about another way, such as a file moved into the folder, gets no defaults. The
row's context menu
renames it (in the app's dialog; the file is renamed, and its values go with
it) or deletes it.

**Cells.** A click edits the cell with an editor chosen by the column: a
select for choices, `datetime-local` for `DATE` (stored as an ISO instant in
the user's preference time zone, as the Inspector does), a number input for
the numeric types, a checkbox for `BOOLEAN`, a textarea otherwise, with
values separated by commas or line breaks for a multi-valued column. The
textarea fills the cell, wraps and grows with its text. Enter commits;
Shift+Enter breaks the line in a single-valued `STRING` column, and the cell
shows the line breaks. Each commit is one
`setProperties` call on the row; an empty value deletes the property.
Leaving an editor without changing its value writes nothing. While a cell is
being edited the block does not reload its rows (a reload redraws the table
and would take the editor with it); a reload that comes due, from the block's
own write or from someone else's, runs once the edit is finished. A
`required` column is never emptied from the block: its select offers no empty
choice once the cell has a value, committing an empty input leaves the cell
as it was, an unchecked `BOOLEAN` is stored as `false`, and the board's
"No value" lane takes no cards. A row that has no value yet (a new row, a
column made required later) stays empty until one is given. A stored value
that is no longer among the choices is offered in the select next to them.

**Columns.** The pane's "+" button, its column list and the table's column
menu add, edit and delete columns by rewriting the descriptor. The column
dialog offers two number types, "Integer" (`LONG`) and "Number (with decimals)"
(`DECIMAL`, which keeps the digits as they were typed); `DOUBLE` is not
offered, and a column a descriptor declares as `DOUBLE` works as before. The key and
the type are fixed once a column exists (see "Why the id prefix"); label,
required, print, the default value and the choices (value, label, color) can
change; a changed default applies to rows added from then on. Deleting a
column removes it from the descriptor only: the values already stored on the
rows are kept, and a column added back with the same key and type shows them
again. The block menu's "Remove block and delete dataset…" deletes the folder
with every row in it, and then the block; it asks in the same dialog.

**Live updates.** The block watches the folder (`nodeChanged`, deep) and
reloads after a change, so edits from another memo, the Inspector or the
Content Browser appear without a refresh.

## Templates

A dataset that is set up the same way again and again (a task list, a
shipping ledger) is saved once as a template and the next dataset starts
from it. A template is a JSON file:

```json
{
  "label": "Tasks",
  "description": "What is being worked on, by whom, and until when.",
  "properties": [
    { "key": "status", "label": "Status", "type": "STRING", "required": true,
      "choices": [ { "value": "todo", "label": "To do" }, { "value": "doing", "label": "Doing", "color": "peacock" }, { "value": "done", "label": "Done", "color": "sage" } ] },
    { "key": "owner", "label": "Owner", "type": "STRING" },
    { "key": "due", "label": "Due", "type": "DATE" }
  ],
  "view": { "view": "board", "group": "status", "sort": { "key": "due", "dir": "asc" } }
}
```

| Field | Meaning |
| --- | --- |
| `label` | What the template was saved from; informational. The lists show the file name, and a new dataset's `label` is the folder name the user types. |
| `description` | Copied into the new descriptor. |
| `properties` | The columns, in the descriptor's own form (key, label, type, multiple, required, print, choices). Copied as they are; the server's rules apply when it reads the new descriptor. |
| `view` | The block attributes a block made from the template starts with: any of the attributes above but `path`, those at their default left out. Attributes the block does not know, and values it does not accept, are ignored. |

A template carries **no id**. Every dataset made from one gets a freshly
generated id, so two datasets from the same template store their values under
different property names and never meet in the search index; an `id` that a
hand-written template does carry is ignored. (A template that kept its id
would let one XPath statement span every dataset made from it, at the price
of every copy having to keep the same key → type registry; that is not what
templates do.)

Templates live in two places, both plain folders of `*.json` files:

| Place | Path | Who |
| --- | --- | --- |
| The user's own | `/home/users/<userId>/datasets/templates/` | Saved and read by that user. |
| Shared | `/etc/datasets/templates/` | Read by everyone; written by whoever has write access there, which is normally administrators. A package may ship templates here. |

The file name without `.json` is the template's name in the lists. Neither
folder is created until the first template is saved into it; a folder that is
missing or unreadable simply offers no templates.

**Saving.** The dataset block's "⋯" menu has "Save as template…", a
dialog asking for the template's name (the dataset's label to begin with) and where
to save it, the user's own templates or the shared ones. It writes the
descriptor as it is (a JSON descriptor keeps keys the block does not know),
minus the id, together with this block's current view settings; the rows are
not part of it. When a template of that name already exists at that place,
the dialog says so and a second Save replaces it. A user without a known id
can only save to the shared templates.

**Using.** The setup screen of a new block (the one that offers to create a
folder next to the memo) gains a "Template" select once any template is
found, the user's own first, then the shared ones. Creating the folder with a
template chosen writes the template's columns and description into the new
descriptor, under a new id, and sets the block's attributes from the
template's `view`, so a board template opens as a board grouped by the right
column. The template is read when "Create" is pressed, so an unreadable or
malformed file fails the creation with a message rather than producing an
empty dataset.

## Constraints to keep in mind

- A column's key and type cannot change after creation, and a dataset's id
  never changes: both are part of the stored property names.
- Multi-valued numeric and date properties indexed before the
  `SortedNumericDocValues` change carry only their first value in statistics;
  a rebuild of the index (`search-index-rebuild.md`) fixes it.
- Rows are files; a subfolder inside a dataset folder is neither a row nor a
  dataset of its own unless it carries its own descriptor.
