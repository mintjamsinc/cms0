# Webtop Memo: dropdowns

A dropdown shows one value chosen from a short list, in the middle of a
text: "Status: In progress". It stands in a paragraph, a list item or a
table cell like a word, on the colour of its choice.

## For the person writing a memo

- **Inserting.** Choose *Dropdown* in the slash menu (type `/`). The new
  dropdown starts out edited (below), with the Inspector open: add its
  choices with "+" there, or take a list with *Use shared choices* or
  *Use a list of this memo*.
- **Choosing.** Click the dropdown and choose from the list. With the
  keyboard, select it with the arrow keys and press Enter, or Alt+↓; then
  ↑, ↓ and Enter choose, and Escape leaves it as it was. *Clear the choice*
  in the same list makes it empty again.
- **Changing the list.** *Edit the choices* at the bottom of the list
  starts the dropdown's editing, the way a dataset is edited
  (`datasets.md`), its choices taking the place of the columns. The
  dropdown opens up in the text: the light blue bar on top, with the "…"
  menu, and the choices in a row. Drag a choice there to put it in another
  place. The Inspector shows the dropdown: "+" adds choices (in a dialog;
  several lines add as many, all in one colour), a click on a choice edits
  its name and colour, and its "…" deletes it, after a question. A renamed
  choice stays chosen where it was chosen; a deleted one becomes empty.
  Every change is in the memo at once. When other dropdowns in the memo
  have the same list, they are changed too, unless the box in the
  Inspector is unticked.
- **Leaving the editing.** *Finish editing the block* in the "…" menu,
  Escape, a click elsewhere in the document, another tab, or printing the
  memo. A change of the display language does not end it; the words change
  at once.
- **Removing.** *Remove the dropdown* in the "…" menu while it is edited,
  or select it and press Delete.
- **Copying** a dropdown copies its list with it.
- **Printing** and **pages of a space** show the chosen label on its colour,
  without the arrow. One with nothing chosen prints empty, and is left out
  of a page.

A dropdown has up to 100 choices, each named in up to 100 characters, and
holds one value. Its list belongs to the memo, and changing it changes no
other memo, unless the list is shared.

Dropdowns come with Memo 1.2.0, which needs MintJams CMS 0.14.0; the
embeddable editor shows them from 0.14.0 on. An older Memo, or the
embeddable editor of an older release, opens a memo that has a dropdown as
an empty document, without a message.

## A list many memos share

A list that many memos use, such as the departments or the steps of a
process, can be kept in a file of its own. Change it once, and every
dropdown that uses it shows the new names, colours and choices.

- **Sharing a list.** *Share the choices with other memos…* in the "…"
  menu of the edited dropdown asks for a name and shows a file to drag:
  drop it into a folder of the Content Browser. The dropdown then uses the
  file, and so do the dropdowns of the memo that had the same list.
- **Using one.** While a dropdown is edited, *Use shared choices* in the
  Inspector offers the lists you can read, those nearest to the memo first.
- **Changing one.** Edit the dropdown as above: each change is written to
  the file at once, and the Inspector shows where the file is. Those who
  cannot write the file can choose from the list and not change it. When
  someone else has changed the file in the meantime nothing is written: the
  Inspector says so and shows the list as it is now, to make the change
  again.
- **Going back.** *Stop sharing here* in the "…" menu gives that one
  dropdown a list of its own, as the shared one is now.

The file can be anywhere. It is found by its name, which ends in
`.choices.yml`, and who may read and change it is decided by its permissions,
like any file. Put it where those who write the memos can read it; renaming
or moving it breaks nothing. It can be written by hand too:

```yaml
title: Departments          # optional; otherwise the name of the file
choices:
  - Sales
  - { value: hr, label: Human resources, color: peacock }
```

A change from the Memo keeps the other keys of the file, but not its
comments. A file with more than 100 choices takes no more from the Memo.

**What a memo keeps.** The memo has a copy of the list as it was when a
choice was last made, beside the reference to the file. It is shown when the
file cannot be read: deleted, or not permitted to the reader. A change of
the file does not change the memos. They show it when they are open in the
Memo app and on a page of a space; a program that reads the memo, and the
embeddable editor, see the copy.

A choice taken out of a shared list stays where it was chosen, with its last
name. For a list of records rather than of choices, use a dataset
(`datasets.md`) and a column with choices.

## What a memo stores

One inline node, `dropdown`:

```json
{ "type": "dropdown", "attrs": { "value": "doing", "choices": [
	{ "value": "todo", "label": "Not started", "color": "" },
	{ "value": "doing", "label": "In progress", "color": "peacock" } ] } }
```

and in HTML, where the label is text for whoever reads it without this
editor:

```html
<span data-dropdown data-value="doing" data-choices='[…]' style="background-color: …">In progress</span>
```

| | |
|---|---|
| `source` | the id of the file of a shared list (`data-source` in HTML); `''` or absent for a list of the memo's own. `choices` is then the copy. |
| `value` | the `value` of the chosen choice; `''` while nothing is chosen. A value the list does not have shows as it is. |
| `choices[].value` | made from the first name of the choice, and never changed afterwards |
| `choices[].label` | what the dropdown shows |
| `choices[].color` | a name of the shared palette (`lib/color-palette.ts`), or `''` |

A program that fills in a memo sets `value` and leaves the rest. In
a dropdown with a `source`, the value is one the file lists. One that
reads a memo's text has to look at this node too: a dropdown is not a text
node, and its text is the label of the chosen choice.

## Where the code is

| | |
|---|---|
| `webtop/src/webtop/lib/memo-dropdown.ts`, `apps/memo/memo-dropdown.ts` | The node: the same source for the embeddable editor and for the Memo app, as with `memo-document.ts` (`webtop-memo-editor.md`). |
| `webtop/src/webtop/apps/memo/dropdown-menu.ts` | The list, in the shell's popup. |
| `webtop/src/webtop/apps/memo/dropdown-editing.ts` | The editing: the dropdown opened up in the text, its pane in the Inspector. |
| `webtop/src/webtop/apps/memo/shared-choices.ts` | The files of shared lists: finding, reading, following and writing them. |
| `webtop/src/webtop/apps/memo/app.ts`, `index.html` | The dialog of one choice, and the one that shares the list. |
| `webtop/src/webtop/ui/memo-editor.ts` | The list of the embeddable editor, which reads no shared list. |
| `webtop/src/webtop/ui/wt-memo.css` | The look, on the screen and printed. |
| `webtop/src/webtop/apps/memo/assets/css/style.css` | The look while the list is edited. |
