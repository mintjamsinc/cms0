// Editing a working block of a memo: what the dataset block (dataset-view.ts)
// and the blocks of other apps (extension-block.ts) have in common.
//
// A working block has two states. As it stands it works: a button opens its
// app, a row of a dataset opens its memo. While the pointer is on it, a pill
// "Edit block" shows at its corner; pressing the pill is the one way in to
// editing. While it is edited, the block wears a bar on top (its name or its
// controls, and the "…" menu, which holds "Finish editing the block"), and
// shows whatever it is set up with. A block just inserted starts out edited.
//
// Editing ends from the menu, with a click elsewhere in the document, when
// the cursor moves elsewhere, or when the tab changes. A block whose entries
// cannot stand as they are refuses: it stays open, and says what is wrong.
import type { Editor } from '@tiptap/core';
import { GapCursor } from '@tiptap/pm/gapcursor';
import { Selection } from '@tiptap/pm/state';

export interface EditingBlock {
	/** The block's root in the document. */
	readonly dom: HTMLElement;
	/** Ends the editing; false when the block cannot be left as it is. */
	finishEditing(): boolean;
}

const editing = new Set<EditingBlock>();
// Whether the pointer is down in the document. Ending a block's editing takes
// its bar and its form away and moves everything below it; between a press
// and its release that would put the click, or the end of a text selection,
// somewhere the user never pointed at. So nothing ends until the click.
let pointerDown = false;
let inserting = false;

export function editingStarted(block: EditingBlock): void {
	editing.add(block);
}

export function editingEnded(block: EditingBlock): void {
	editing.delete(block);
}

/** Ends the editing of every block that does not hold `target`; of all of them when it is null. */
export function finishEditingOutside(target: globalThis.Node | null): void {
	for (const block of [...editing]) {
		if (target && block.dom.contains(target)) continue;
		block.finishEditing();
	}
}

/** Watches the clicks in the element the editors are in: one outside an edited block ends its editing. */
export function watchEditingClicks(host: HTMLElement): void {
	host.addEventListener('mousedown', () => { pointerDown = true; }, true);
	// After the click, which follows the release; a drag ends without one.
	const released = () => setTimeout(() => { pointerDown = false; }, 0);
	window.addEventListener('mouseup', released, true);
	window.addEventListener('dragend', released, true);
	// A click in the Inspector, the toolbars or the shell's menus is not in the
	// host and leaves the block as it is.
	host.addEventListener('click', (e) => finishEditingOutside(e.target as globalThis.Node | null), true);
}

/** The selection of an editor moved (arrow keys, typing): the cursor may have left an edited block. */
export function checkEditingSelection(editor: Editor): void {
	if (pointerDown) return;
	const view = editor.view;
	if (!view.hasFocus()) return;
	const selection: any = editor.state.selection;
	const selected = selection?.node ? view.nodeDOM(selection.from) : null;
	for (const block of [...editing]) {
		if (block.dom === selected || block.dom.contains(document.activeElement)) continue;
		block.finishEditing();
	}
}

/**
 * Gives the document the cursor back after a block's editing ended from its
 * menu, so that typing and the keyboard shortcuts go on. The cursor goes after
 * the block (`end`), not onto it: a key typed on a selected block replaces it.
 */
export function leaveBlock(editor: Editor, end: number): void {
	const { state, view } = editor;
	const $end = state.doc.resolve(Math.min(end, state.doc.content.size));
	const selection = (GapCursor as any).valid($end) ? new GapCursor($end) : Selection.findFrom($end, 1, true);
	if (selection) view.dispatch(state.tr.setSelection(selection).setMeta('addToHistory', false));
	view.focus();
}

/** Runs a command that inserts a block; the block it makes starts out edited (see `startsEdited`). */
export function insertEdited(run: () => boolean): boolean {
	inserting = true;
	try {
		return run();
	} finally {
		inserting = false;
	}
}

/**
 * Called by a block as it is made: has `start` run when the block was just
 * inserted, once the editor has taken the focus back (Tiptap does so in an
 * animation frame), so that the block's first field keeps it.
 */
export function startsEdited(start: () => void): void {
	if (!inserting) return;
	requestAnimationFrame(() => setTimeout(start, 0));
}

/** The pill that starts a block's editing. Shown by the stylesheet while the pointer is on the block. */
export function createEditPill(label: string, start: () => void): HTMLButtonElement {
	const pill = document.createElement('button');
	pill.type = 'button';
	pill.className = 'wt wt-slim wt-primary memo-block-edit';
	const icon = document.createElement('i');
	icon.className = 'bi bi-pencil';
	pill.append(icon, document.createTextNode(label));
	pill.addEventListener('click', start);
	return pill;
}

/** Says the pill's label in the language chosen now. */
export function relabelEditPill(pill: HTMLElement, label: string): void {
	const text = Array.from(pill.childNodes).find((n) => n.nodeType === Node.TEXT_NODE);
	if (text) text.textContent = label;
}
