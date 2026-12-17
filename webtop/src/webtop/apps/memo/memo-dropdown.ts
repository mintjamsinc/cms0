// Dropdown: a value chosen from a short list, in the middle of a text.
//
// It is an inline node, so it stands in a paragraph, a list item or a table
// cell like a word. It shows the label of the chosen value on the colour of
// the choice. A press on it, or Enter while it is selected, asks the host to
// offer the list; how the list looks is the host's (the Memo app shows the
// shell's popup, the embeddable editor a small panel of its own).
//
// The memo stores the list with the value:
//
//   <span data-dropdown data-value="doing" data-choices='[{"value":"doing","label":"Doing","color":"peacock"}, …]'>Doing</span>
//
// so a copy of the memo, or of the paragraph, can be changed like the
// original. A choice is what a choice of a dataset's column is: a value, a
// label and a colour of the shared palette (lib/color-palette). The value
// never changes once it is made; renaming a choice changes its label, and
// what was chosen stays chosen.
//
// The list can also be one that many memos share, a file of the repository
// named by its node id (`source`, data-source). The memo still carries a copy,
// the list as it was when something was last chosen: who cannot read the file,
// or the repository at all, has a list to show and to choose from. A host that
// can read the file (`shared`) shows the list as it is now; the copy is not
// touched by that, so looking at a memo does not change it.
import { Node, mergeAttributes, type Editor } from '@tiptap/core';
import type { Node as PMNode } from '@tiptap/pm/model';
import { NodeSelection } from '@tiptap/pm/state';
import { SWATCH_HIGHLIGHT_COLOR_MAP } from '../../lib/color-palette.js';

export const DROPDOWN_NODE = 'dropdown';

/** More than a person would look through in a popup. */
export const MAX_DROPDOWN_CHOICES = 100;

// The highlight colours are pale in both themes, so the text on them is dark
// in both.
const TEXT_ON_COLOR = '#202124';

export interface DropdownChoice {
	value: string;
	label: string;
	/** A key of the shared palette, or ''. */
	color: string;
}

export interface DropdownAttrs {
	/** The chosen value; '' while nothing is chosen. */
	value: string;
	choices: DropdownChoice[];
	/** The node id of the file the list is kept in; '' for a list of the memo's own. */
	source: string;
}

/** The shared lists a host can read. */
export interface SharedChoiceLists {
	/** The list as far as it is known; null before it is read and when it cannot be. */
	choices(source: string): DropdownChoice[] | null;
	/** Calls back when a list is read and when it changes; answers the function that stops it. */
	watch(source: string, callback: () => void): () => void;
}

/** One dropdown in an editor, as a host works with it. */
export interface DropdownTarget {
	editor: Editor;
	/** The element on the page, to put the list next to. */
	anchor: HTMLElement;
	attrs: DropdownAttrs;
	set(attrs: Partial<DropdownAttrs>): void;
	remove(): void;
}

/** A dropdown on the page, for a host that edits its list in place. */
export interface DropdownView {
	/** The dropdown's element; while its list is edited, the host draws in it. */
	readonly dom: HTMLElement;
	readonly editor: Editor;
	/** The dropdown as it is now. */
	target(): DropdownTarget;
	/** Where it is in the document; undefined once it is gone. */
	pos(): number | undefined;
	/** Draws the dropdown again, as when it changes: after a change of language, say. */
	redraw(): void;
}

/** The editing of a dropdown's list, as a host does it (the Memo app's dropdown-editing.ts). */
export interface DropdownEditing {
	/** While it is true the dropdown does not open, and what happens in it is the host's. */
	readonly editing: boolean;
	/** The dropdown changed, or its shared list did. */
	update(): void;
	destroy(): void;
}

export interface DropdownHost {
	/** What a dropdown says while nothing is chosen. */
	placeholder(): string;
	/** Offers the list of a dropdown. Without it the dropdowns only show. */
	open?(target: DropdownTarget): void;
	/** Without it a dropdown with a shared list shows its copy. */
	shared?: SharedChoiceLists;
	/** Called once for each dropdown drawn. Without it a list is not edited in place. */
	edit?(view: DropdownView): DropdownEditing;
}

/** A list of choices from anything: what is no choice, or a value twice, is left out. */
export function readDropdownChoices(list: unknown): DropdownChoice[] {
	const out: DropdownChoice[] = [];
	const seen = new Set<string>();
	for (const item of Array.isArray(list) ? list : []) {
		const value = typeof item?.value === 'string' ? item.value.trim() : '';
		if (!value || seen.has(value) || out.length >= MAX_DROPDOWN_CHOICES) continue;
		seen.add(value);
		const label = typeof item.label === 'string' ? item.label.trim() : '';
		const color = typeof item.color === 'string' && SWATCH_HIGHLIGHT_COLOR_MAP[item.color] ? item.color : '';
		out.push({ value, label: label || value, color });
	}
	return out;
}

function attrsOf(node: PMNode): DropdownAttrs {
	return { value: String(node.attrs.value || ''), choices: readDropdownChoices(node.attrs.choices), source: String(node.attrs.source || '') };
}

/** The choice a dropdown shows; null while nothing is chosen. A value its list does not have shows as it is. */
export function chosenOf(attrs: DropdownAttrs): DropdownChoice | null {
	if (!attrs.value) return null;
	return attrs.choices.find((c) => c.value === attrs.value) || { value: attrs.value, label: attrs.value, color: '' };
}

function targetAt(editor: Editor, node: PMNode, anchor: HTMLElement, getPos: () => number | undefined): DropdownTarget {
	return {
		editor,
		anchor,
		attrs: attrsOf(node),
		set(attrs) {
			const pos = getPos();
			const current = pos == null ? null : editor.state.doc.nodeAt(pos);
			if (pos == null || current?.type.name !== DROPDOWN_NODE) return;
			// Attribute steps leave the node where it is, and a selection on it.
			const tr = editor.state.tr;
			for (const [key, value] of Object.entries(attrs)) tr.setNodeAttribute(pos, key, value);
			if (tr.docChanged) editor.view.dispatch(tr);
		},
		remove() {
			const pos = getPos();
			const current = pos == null ? null : editor.state.doc.nodeAt(pos);
			if (pos == null || current?.type.name !== DROPDOWN_NODE) return;
			editor.view.dispatch(editor.state.tr.delete(pos, pos + current.nodeSize));
		},
	};
}

export function createDropdownExtension(host: DropdownHost) {
	return Node.create({
		name: DROPDOWN_NODE,
		group: 'inline',
		inline: true,
		atom: true,
		selectable: true,
		draggable: false,
		// Ahead of the list items and the table, which have a use for Enter.
		priority: 1000,

		addAttributes() {
			return {
				value: { default: '', rendered: false },
				choices: { default: [], rendered: false },
				source: { default: '', rendered: false },
			};
		},

		parseHTML() {
			return [{
				tag: 'span[data-dropdown]',
				// Before the text style, which takes every <span> with a style.
				priority: 60,
				getAttrs: (element) => {
					const el = element as HTMLElement;
					let choices: unknown = [];
					try {
						choices = JSON.parse(el.getAttribute('data-choices') || '[]');
					} catch { /* a list that cannot be read is no list */ }
					return { value: el.getAttribute('data-value') || '', choices: readDropdownChoices(choices), source: el.getAttribute('data-source') || '' };
				},
			}];
		},

		// The label is text in the HTML, with its colour, for whoever reads it
		// without this editor.
		renderHTML({ node }) {
			const attrs = attrsOf(node);
			const chosen = chosenOf(attrs);
			const color = chosen && SWATCH_HIGHLIGHT_COLOR_MAP[chosen.color];
			return ['span', mergeAttributes({
				'data-dropdown': '',
				'data-value': attrs.value || null,
				'data-choices': JSON.stringify(attrs.choices),
				'data-source': attrs.source || null,
				style: color ? `background-color: ${color}; color: ${TEXT_ON_COLOR}` : null,
			}), chosen ? chosen.label : ''];
		},

		renderText({ node }) {
			return chosenOf(attrsOf(node))?.label || '';
		},

		addNodeView() {
			return ({ node: first, editor, getPos }) => {
				let node = first;
				const dom = document.createElement('span');
				dom.className = 'memo-dropdown';
				dom.contentEditable = 'false';
				dom.setAttribute('data-dropdown', '');
				const label = document.createElement('span');
				label.className = 'memo-dropdown-label';
				const chevron = document.createElement('i');
				chevron.className = 'bi bi-chevron-down memo-dropdown-chevron';
				dom.append(label, chevron);
				if (host.open) {
					dom.setAttribute('role', 'button');
					dom.setAttribute('aria-haspopup', 'listbox');
				}
				// The shared list says how the choice is called now; the copy says it
				// for a choice that list does not have any more.
				let editing: DropdownEditing | undefined;
				const draw = () => {
					const attrs = attrsOf(node);
					const live = attrs.source ? host.shared?.choices(attrs.source) : null;
					const chosen = live?.find((c) => c.value === attrs.value) || chosenOf(attrs);
					const color = chosen && SWATCH_HIGHLIGHT_COLOR_MAP[chosen.color];
					label.textContent = chosen ? chosen.label : host.placeholder();
					dom.classList.toggle('is-empty', !chosen);
					dom.style.backgroundColor = color || '';
					dom.style.color = color ? TEXT_ON_COLOR : '';
					editing?.update();
				};
				let source = '';
				let unwatch: (() => void) | undefined;
				const follow = () => {
					const next = String(node.attrs.source || '');
					if (next === source) return;
					unwatch?.();
					source = next;
					unwatch = next ? host.shared?.watch(next, draw) : undefined;
				};
				follow();
				draw();
				editing = host.edit?.({
					dom,
					editor,
					target: () => targetAt(editor, node, dom, getPos as () => number | undefined),
					pos: () => (getPos as () => number | undefined)(),
					redraw: () => draw(),
				});
				const opens = () => !!host.open && editor.isEditable && !editing?.editing;
				// The press stays with the dropdown: the cursor does not move.
				dom.addEventListener('mousedown', (event) => {
					if (event.button === 0 && opens()) event.preventDefault();
				});
				dom.addEventListener('click', () => {
					if (opens()) host.open!(targetAt(editor, node, dom, getPos as () => number | undefined));
				});
				return {
					dom,
					update(next) {
						if (next.type !== node.type) return false;
						node = next;
						follow();
						draw();
						return true;
					},
					destroy() {
						unwatch?.();
						editing?.destroy();
					},
					// While its list is edited, everything in it is the host's.
					stopEvent: (event) => !!editing?.editing || (event.type === 'mousedown' && (event as MouseEvent).button === 0 || event.type === 'click') && opens(),
					ignoreMutation: () => true,
				};
			};
		},

		addKeyboardShortcuts() {
			// Enter on a selected dropdown (the arrow keys select it) opens it.
			const open = () => {
				const { selection } = this.editor.state;
				if (!host.open || !this.editor.isEditable || !(selection instanceof NodeSelection) || selection.node.type.name !== DROPDOWN_NODE) return false;
				const dom = this.editor.view.nodeDOM(selection.from);
				if (!(dom instanceof HTMLElement)) return false;
				host.open(targetAt(this.editor, selection.node, dom, () => selection.from));
				return true;
			};
			return { Enter: open, 'Alt-ArrowDown': open };
		},
	});
}
