# Webtop Memo: blocks other apps add

A memo is made of blocks: paragraphs, headings, lists, tables, images. Some
blocks are working parts, not text: a dataset, a conversation. An app can
add a block of its own to this second kind. The Sheet app adds one that
shows a sheet as a table (see `webtop-sheet.md`); a package can add its own
the same way.

Such a block is drawn by the app that declares it, inside the memo. The memo
stores a reference only: the name of the block and the few settings the block
chose. What the block shows is read each time the memo is opened.

## For the person writing a memo

- **Inserting.** The slash menu (type `/`) lists the blocks of the installed
  apps after the Memo's own, each under the name and icon its app gave it.
- **The heading.** While the pointer is on the block, or the block is
  selected, a small heading shows at its top right corner: the block's name
  and a menu button. The menu holds what the block offers, and *Remove
  block*.
- **Selecting, moving, deleting, copying, undo.** As for any block: a press
  on the block selects it, the grip in the left margin moves it, Delete
  removes it, and a change of its settings is undone with the rest of the
  memo's edits. The block's own buttons and fields work as they are.
- **Printing.** The block prints what it shows, without the heading and the
  selection ring.
- **A block whose app is not installed** shows a note with the block's name
  (`<app>/<block>`) and is kept as it is, settings included. When the app is
  installed again, the block shows as before. It can still be removed.
- **In the embeddable editor** (`webtop-memo-editor.md`) such a block shows
  as a note and survives an edit unchanged.

## Declaring a block

```yaml
# apps/sheet/app.yml
extensions:
  memo:
    table:                      # the block's name within the app
      title: Sheet              # the name in the slash menu and the heading
      icon: bi-table            # a class of the Webtop's icon font; optional
      module: memo/table.js     # ES module inside the app directory
```

The server hands the declaration to the shell with the app
(`App.extensions`: `kind` is `memo`, then `identifier`, `title`, `icon`,
`module`). A module path that leaves the app directory, or is not a `.js` /
`.mjs` file, is dropped; an `icon` that is not a `bi-*` class is left out.

A block is named `<app relPath>/<name>` — `sheet/table` here. Unlike the
extensions of the Content Browser, nothing turns a block on for a folder:
a block is where a person put it, and that is in the memo itself.

The name and the description in the slash menu are looked up in the app's
own message bundles first, under `app.<relPath>.memo.<name>.title` and
`app.<relPath>.memo.<name>.description`; `title` of `app.yml` is the
fallback for the name.

## The module

The Memo loads the module into its own frame the first time one of the
block's instances is shown or inserted, once per window. The default export
is called once with a context and answers with hooks:

```js
export default function (ctx) {
	return {
		// Chosen in the slash menu: the settings of the new block, or null
		// to insert nothing. Optional; without it a block starts with {}.
		async insert(block) {
			return { file: '' };
		},

		// Draws one block into `container`. What it returns is optional, and
		// so is each member.
		render(container, attrs, block) {
			container.textContent = attrs.file || 'No file yet.';
			return {
				update(attrs) {},     // the settings changed, or the memo was saved for the first time
				destroy() {},         // the block is gone
				menu() { return [{ id: 'open', label: 'Open', icon: 'bi-box-arrow-up-right' }]; },
				run(id) {},           // a menu item was chosen
				drop(items) { return false; },   // Content Browser items dropped on the block; true when taken
			};
		},
	};
}
```

| `ctx` | |
|---|---|
| `api` | the Memo's `instance.api`: `graphql`, `content`, `eventHub`, `i18n` |
| `userId`, `locale` | the signed-in user and the display language |
| `t(id, params, fallback)` | a message of the declaring app's own bundles |
| `openApp(options)` | opens the declaring app with launch options |
| `openFile(path, mimeType)` | opens a repository file in the editor registered for its type; resolves to whether it opened |

| `block` | |
|---|---|
| `setAttrs(attrs)` | replaces the block's settings. An edit of the memo like any other: it marks the memo changed and can be undone. Does nothing in a memo that cannot be edited. |
| `readOnly` | whether the memo cannot be edited |
| `memo.path`, `memo.id` | the path and the identifier of the memo the block is in; `''` until the memo is saved in the repository |

| Hook of a block | |
|---|---|
| `update(attrs)` | Called with the new settings after `setAttrs`, undo, or a change by someone else's edit; also when the memo gets its path (its first save), with the same settings. A block without `update` is drawn again from scratch. |
| `destroy()` | Stop watching, clear timers. |
| `menu()` | Synchronous. Up to 8 items `{ id, label, icon, danger }`; `icon` is a `bi-*` class. |
| `run(id)` | A menu item was chosen. A form the block needs for it is drawn by the block, in its container. |
| `drop(items)` | Synchronous. The items are those of a Content Browser drag (`path`, `name`, `mimeType`, `isCollection`); `path` is a repository path, or a `cloud://` location for a file in cloud storage. Answer `true` to take them; otherwise the Memo does what it does with any drop (opens the files as tabs, places images). A block that cannot use an item of its own kind should take it and say why, so that the file is not opened as a tab instead. |

`attrs` is plain data (what JSON holds). Keep it small: a reference and a
few settings, never the content shown. A block that shows a file should name
it by its identifier (`Node.id`, read with `api.content.getNodeById(id)`),
so that the block follows the file when it is moved or renamed.

### What belongs to whom

| The Memo | The block |
|---|---|
| The node: selection, moving, deleting, copying, undo | What is inside `container` |
| The frame around the block, the heading and its menu button | The menu's items and what they do |
| Leaving the heading and the selection ring off the printed page | The print styles of what is inside `container` |
| The note shown for a block that cannot be drawn | Reading its own data, and drawing again when that changes |

The module runs in the Memo's frame, not in a frame of its own: what it
draws is laid out, paginated and printed with the rest of the memo. In
return it must keep to its container: it does not touch the document
outside it or the editor. Nothing enforces this; as with the extensions of
the Content Browser, an app is installed by an administrator and is trusted
with the frame it is loaded into. A module that needs styles adds one
`<style>` element of its own to the page, with class names of its own.

A module that cannot be loaded, has no `render`, or throws while drawing
turns that one block into a note. The memo opens all the same, and the
block's reference stays.

## What a memo stores

One node type, `extensionBlock`, serves every block of every app, so a
memo's format does not change as apps come and go:

```json
{ "type": "extensionBlock", "attrs": { "use": "sheet/table", "attrs": { "file": "…", "sheet": "", "range": "A1:E6" } } }
```

and in a memo kept as HTML:

```html
<div data-extension-block="sheet/table" data-attrs='{"file":"…","sheet":"","range":"A1:E6"}'></div>
```

The memo names the block, never the module: who can write a memo cannot
choose the code that runs for its readers. Only the declaration of an
installed app names a module.

## Where the code is

| | |
|---|---|
| `webtop/src/webtop/apps/memo/extension-block.ts` | The node, its frame, loading the modules, the slash menu's entries. |
| `webtop/src/webtop/ui/memo-editor.ts` | The note the embeddable editor shows in place of a block. |
| `webtop/src/webtop/apps/sheet/memo/table.ts` | A block: Sheet's table. |
| `bundles/org.mintjams.rt.cms/…/extensions/FolderExtensions.java` | Reads `extensions` of `app.yml` into `App.extensions`. |
