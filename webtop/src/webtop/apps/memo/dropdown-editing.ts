// Editing the list of a dropdown in the Memo app, the way a dataset's columns
// are edited (dataset-view.ts): the dropdown is the block, its choices are the
// columns.
//
// "Edit the choices" in the dropdown's list starts it; a dropdown just
// inserted starts out edited. While it is edited, the dropdown opens up in the
// text: the light blue bar on top (its name and the "…" menu, which holds
// "Finish editing the block") and its choices in a row. The choices are put
// in order by dragging them there. The Inspector shows the dropdown's pane:
// where the list is kept, and the choices, added, edited and deleted through
// the app's dialogs. Every change is in the memo at once; there is no button
// to confirm it.
//
// Editing ends like a block's (block-editing.ts): from the menu, with Escape,
// with a click elsewhere in the document, or when the tab changes.
//
// A list of the memo's own is changed in the memo, and by default in the
// other dropdowns of the memo that have the same list. A shared list
// (shared-choices.ts) is changed in its file; the memo's copy is brought up to
// date when something is chosen, as before.
import { SWATCH_COLOR_MAP, SWATCH_HIGHLIGHT_COLOR_MAP } from '../../lib/color-palette.js';
import { editingEnded, editingStarted, leaveBlock, startsEdited, type EditingBlock } from './block-editing.js';
import type { DatasetPane } from './dataset-view.js';
import { DROPDOWN_NODE, MAX_DROPDOWN_CHOICES, readDropdownChoices, type DropdownChoice, type DropdownEditing, type DropdownTarget, type DropdownView } from './memo-dropdown.js';
import { SharedListChangedError, type SharedChoices, type SharedList } from './shared-choices.js';

const CHOICE_DRAG_TYPE = 'application/x-memo-dropdown-choice';
// The highlight colours are pale in both themes (see memo-dropdown.ts).
const TEXT_ON_COLOR = '#202124';

/** What the dialog for one choice starts from. */
export interface ChoiceDraft {
	/** A new choice: several lines pasted become as many choices. */
	isNew: boolean;
	label: string;
	color: string;
	/** The labels of the other choices: a label cannot be there twice. */
	others: string[];
	/** How many more choices the list takes. */
	room: number;
}

export interface DropdownEditingHost {
	t(key: string, params?: Record<string, any>, fallback?: string): string;
	popup(): any;
	shared(): SharedChoices;
	/** The memo's path, '' while it was never saved: shared lists near it come first. */
	memoPath(): string;
	activatePane(pane: DatasetPane): void;
	deactivatePane(pane: DatasetPane): void;
	revealPane(): void;
	confirmDelete(title: string, message: string): Promise<boolean>;
	/** Asks for a choice in the app's dialog. When `apply` rejects, the dialog shows the error and stays open. */
	editChoice(draft: ChoiceDraft, apply: (labels: string[], color: string) => Promise<void>): void;
	/** Puts the memo's own list into a file other memos can use. */
	share(target: DropdownTarget): void;
}

// The editors of the dropdowns on the page, by their element: the list a
// dropdown opens starts its editing through it.
const editors = new Map<HTMLElement, DropdownEditor>();

/** Starts the editing of the dropdown `anchor` is; false when it cannot be. */
export function editDropdown(anchor: HTMLElement): boolean {
	const editor = editors.get(anchor);
	if (!editor) return false;
	editor.start();
	return editor.editing;
}

/** Has every dropdown say its words in the language chosen now. */
export function relocalizeDropdowns(): void {
	for (const editor of Array.from(editors.values())) editor.relocalize();
}

export function createDropdownEditing(host: DropdownEditingHost, view: DropdownView): DropdownEditing {
	return new DropdownEditor(host, view);
}

function el<K extends keyof HTMLElementTagNameMap>(tag: K, className?: string, text?: string): HTMLElementTagNameMap[K] {
	const e = document.createElement(tag);
	if (className) e.className = className;
	if (text != null) e.textContent = text;
	return e;
}

function icon(name: string): HTMLElement {
	return el('i', 'bi ' + name);
}

function button(className: string, title: string, iconName: string | null, text?: string): HTMLButtonElement {
	const b = el('button', className);
	b.type = 'button';
	if (title) b.title = title;
	if (iconName) b.appendChild(icon(iconName));
	if (text) b.appendChild(document.createTextNode((iconName ? ' ' : '') + text));
	return b;
}

function anchorOf(target: HTMLElement) {
	const r = target.getBoundingClientRect();
	return { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height };
}

class DropdownEditor implements EditingBlock, DropdownEditing {
	readonly dom: HTMLElement;
	editing = false;

	private box: HTMLElement | null = null;
	private readonly paneEl: HTMLElement;
	private readonly pane: DatasetPane;
	// Whether a change goes to the other dropdowns of the memo with the same list too.
	private all = true;
	// The shared list as it was read for this editing; null while it is read or cannot be.
	private sharedList: SharedList | null = null;
	private sharedSource = '';
	private sharedLoading = false;
	private busy = false;
	private error = '';
	private destroyed = false;

	constructor(private readonly host: DropdownEditingHost, private readonly view: DropdownView) {
		this.dom = view.dom;
		this.paneEl = el('div', 'memo-dataset-pane memo-dropdown-pane');
		this.pane = { el: this.paneEl, blockEl: this.dom, deactivate: () => this.finishEditing() };
		editors.set(this.dom, this);
		startsEdited(() => this.start());
	}

	private t(key: string, params?: Record<string, any>, fallback?: string): string {
		return this.host.t(key, params, fallback);
	}

	// ---- DropdownEditing ----

	update(): void {
		if (!this.editing) return;
		const source = this.view.target().attrs.source;
		if (source !== this.sharedSource) {
			void this.readShared();
		} else if (source && !this.sharedLoading) {
			// The file changed: what is edited, and saved against, is the list as it is now.
			void this.host.shared().read(source).then((list) => {
				if (!list || this.sharedSource !== source || list === this.sharedList) return;
				this.sharedList = list;
				this.render();
			});
		}
		this.render();
	}

	/** The placeholder of the chip, and while it is edited the bar and the pane. */
	relocalize(): void {
		if (!this.destroyed) this.view.redraw();
	}

	destroy(): void {
		this.destroyed = true;
		this.finishEditing();
		editors.delete(this.dom);
	}

	// ---- editing ----

	start(): void {
		if (this.destroyed || this.editing || !this.view.editor.isEditable) return;
		this.editing = true;
		this.error = '';
		this.all = true;
		this.dom.classList.add('is-editing');
		editingStarted(this);
		this.box = el('span', 'memo-dropdown-edit');
		this.box.tabIndex = -1;
		this.box.addEventListener('keydown', (event) => {
			if (event.key !== 'Escape' || event.isComposing) return;
			event.preventDefault();
			event.stopPropagation();
			this.leave();
		});
		this.dom.appendChild(this.box);
		// A host that refuses the dropdown (its tab is not the one shown) ends the editing.
		this.host.activatePane(this.pane);
		if (!this.editing) return;
		const attrs = this.view.target().attrs;
		// Choices are added in the pane: a dropdown without any needs it shown.
		if (!attrs.choices.length && !attrs.source) this.host.revealPane();
		void this.readShared();
		this.render();
		// The focus in the dropdown keeps the editor's selection from ending the editing.
		this.box.focus({ preventScroll: true });
	}

	finishEditing(): boolean {
		if (!this.editing) return true;
		this.editing = false;
		this.dom.classList.remove('is-editing');
		editingEnded(this);
		this.box?.remove();
		this.box = null;
		this.host.deactivatePane(this.pane);
		return true;
	}

	/** Ends the editing, and gives the text the cursor back, after the dropdown. */
	private leave(): void {
		const pos = this.view.pos();
		const node = pos == null ? null : this.view.editor.state.doc.nodeAt(pos);
		this.finishEditing();
		if (pos != null && node) leaveBlock(this.view.editor, pos + node.nodeSize);
	}

	// ---- the list ----

	private get source(): string {
		return this.view.target().attrs.source;
	}

	/** The choices as they are edited: the shared list's when it is read, otherwise the memo's. */
	private choices(): DropdownChoice[] {
		const target = this.view.target();
		if (target.attrs.source && this.sharedList && this.sharedSource === target.attrs.source) return this.sharedList.choices;
		return target.attrs.choices;
	}

	/** Whether the choices can be changed here and now. */
	private canChange(): boolean {
		if (this.busy || !this.view.editor.isEditable) return false;
		return !this.source || !!this.sharedList?.writable;
	}

	private async readShared(): Promise<void> {
		const source = this.source;
		this.sharedSource = source;
		this.sharedList = null;
		if (!source) return;
		this.sharedLoading = true;
		this.render();
		const list = await this.host.shared().read(source, true);
		if (this.sharedSource !== source) return;
		this.sharedList = list;
		this.sharedLoading = false;
		this.render();
	}

	/** The other dropdowns of the memo whose own list is the same as this one's. */
	private sameLists(list: string): { pos: number; value: string }[] {
		const out: { pos: number; value: string }[] = [];
		const self = this.view.pos();
		this.view.editor.state.doc.descendants((node, pos) => {
			if (node.type.name !== DROPDOWN_NODE || node.attrs.source || pos === self) return;
			if (JSON.stringify(readDropdownChoices(node.attrs.choices)) === list) out.push({ pos, value: String(node.attrs.value || '') });
		});
		return out;
	}

	/** The lists the memo's other dropdowns have, other than this one's. */
	private otherLists(): DropdownChoice[][] {
		const own = JSON.stringify(this.view.target().attrs.choices);
		const lists = new Map<string, DropdownChoice[]>();
		this.view.editor.state.doc.descendants((node) => {
			if (node.type.name !== DROPDOWN_NODE || node.attrs.source) return;
			const choices = readDropdownChoices(node.attrs.choices);
			const key = JSON.stringify(choices);
			if (choices.length && key !== own) lists.set(key, choices);
		});
		return Array.from(lists.values());
	}

	/** Puts the changed list where it is kept. A chosen value the list does not have any more is cleared. */
	private async apply(choices: DropdownChoice[]): Promise<void> {
		const target = this.view.target();
		this.error = '';
		if (target.attrs.source) {
			const before = this.sharedList;
			if (!before) return;
			this.busy = true;
			this.render();
			try {
				await this.host.shared().save(before, choices);
				if (this.sharedSource === before.id) this.sharedList = await this.host.shared().read(before.id);
			} catch (e: any) {
				if (e instanceof SharedListChangedError) {
					this.error = this.t('app.memo.dropdown.changedReread', undefined, 'The shared choices were changed elsewhere. They are shown as they are now; make the change again.');
					if (this.sharedSource === before.id) this.sharedList = await this.host.shared().read(before.id, true);
				} else {
					this.error = e?.message || String(e);
				}
			} finally {
				this.busy = false;
				this.render();
			}
			return;
		}
		const editor = this.view.editor;
		const self = this.view.pos();
		if (self == null) return;
		const keep = (value: string) => (choices.some((c) => c.value === value) ? value : '');
		const tr = editor.state.tr;
		const others = this.all ? this.sameLists(JSON.stringify(target.attrs.choices)) : [];
		for (const { pos, value } of [{ pos: self, value: target.attrs.value }, ...others]) {
			tr.setNodeAttribute(pos, 'choices', choices);
			tr.setNodeAttribute(pos, 'value', keep(value));
		}
		editor.view.dispatch(tr);
	}

	/** New choices take their first label as their value, made different from the values there are. */
	private withValues(choices: DropdownChoice[]): DropdownChoice[] {
		const taken = new Set(choices.map((c) => c.value).filter(Boolean));
		return choices.map((c) => {
			if (c.value) return c;
			let value = c.label;
			for (let n = 2; taken.has(value); n++) value = `${c.label} ${n}`;
			taken.add(value);
			return { ...c, value };
		});
	}

	private addChoices(): void {
		if (!this.canChange()) return;
		const choices = this.choices();
		this.host.editChoice({
			isNew: true, label: '', color: '',
			others: choices.map((c) => c.label),
			room: MAX_DROPDOWN_CHOICES - choices.length,
		}, async (labels, color) => {
			const now = this.choices();
			await this.apply(this.withValues([...now, ...labels.map((label) => ({ value: '', label, color }))]));
			if (this.error) throw new Error(this.error);
		});
	}

	private editChoice(index: number): void {
		if (!this.canChange()) return;
		const choices = this.choices();
		const choice = choices[index];
		if (!choice) return;
		this.host.editChoice({
			isNew: false, label: choice.label, color: choice.color,
			others: choices.filter((_, i) => i !== index).map((c) => c.label),
			room: 0,
		}, async ([label], color) => {
			// Renamed, the choice keeps its value: what was chosen stays chosen.
			const now = this.choices();
			const at = now.findIndex((c) => c.value === choice.value);
			if (at < 0) throw new Error(this.t('app.memo.dropdown.gone', undefined, 'The choice is not there any more.'));
			await this.apply(now.map((c, i) => (i === at ? { ...c, label, color } : c)));
			if (this.error) throw new Error(this.error);
		});
	}

	private async deleteChoice(index: number): Promise<void> {
		if (!this.canChange()) return;
		const choice = this.choices()[index];
		if (!choice) return;
		const ok = await this.host.confirmDelete(
			this.t('app.memo.dropdown.deleteTitle', undefined, 'Delete the choice'),
			this.source
				? this.t('app.memo.dropdown.deleteSharedConfirm', { label: choice.label }, `Delete "${choice.label}"? It goes from every memo that uses these choices; where it is chosen, it stays as it is.`)
				: this.t('app.memo.dropdown.deleteConfirm', { label: choice.label }, `Delete "${choice.label}"? Where it is chosen, nothing is chosen any more.`),
		);
		if (!ok || !this.editing) return;
		await this.apply(this.choices().filter((c) => c.value !== choice.value));
	}

	private move(from: number, to: number): void {
		if (!this.canChange() || from === to) return;
		const choices = [...this.choices()];
		const [choice] = choices.splice(from, 1);
		if (!choice) return;
		choices.splice(to, 0, choice);
		void this.apply(choices);
	}

	// ---- the dropdown in the text ----

	private render(): void {
		if (!this.editing || !this.box) return;
		const target = this.view.target();
		const choices = this.choices();
		const box = this.box;
		// Drawn anew, the dropdown keeps the focus it had.
		const focused = box.contains(document.activeElement);
		box.replaceChildren();

		const bar = el('span', 'memo-block-bar');
		bar.appendChild(icon(target.attrs.source ? 'bi-share' : 'bi-menu-button'));
		bar.appendChild(el('span', 'memo-block-bar-title', target.attrs.source && this.sharedList
			? this.sharedList.title
			: this.t('app.memo.dropdown.name', undefined, 'Dropdown')));
		bar.appendChild(el('span', 'memo-block-bar-spacer'));
		const menu = button('wt wt-circle wt-primary', this.t('app.memo.extension.menu', undefined, 'Block menu'), 'bi-three-dots');
		menu.addEventListener('click', () => this.openMenu(menu));
		bar.appendChild(menu);
		box.appendChild(bar);

		const row = el('span', 'memo-dropdown-edit-items');
		if (this.sharedLoading) {
			row.appendChild(el('span', 'memo-dropdown-edit-note', this.t('app.memo.dataset.loading', undefined, 'Loading…')));
		} else if (!choices.length) {
			row.appendChild(el('span', 'memo-dropdown-edit-note', this.t('app.memo.dropdown.noChoices', undefined, 'No choices yet. Add them with "+" in the Inspector.')));
		} else {
			const movable = this.canChange() && choices.length > 1;
			choices.forEach((choice, index) => row.appendChild(this.renderItem(choice, index, choice.value === target.attrs.value, movable)));
		}
		box.appendChild(row);
		if (focused && !box.contains(document.activeElement)) box.focus({ preventScroll: true });
		this.renderPane();
	}

	// One choice in the row: dragged onto another, it goes before it (left
	// half) or after it (right half).
	private renderItem(choice: DropdownChoice, index: number, chosen: boolean, movable: boolean): HTMLElement {
		const item = el('span', 'memo-dropdown-edit-item' + (chosen ? ' is-chosen' : ''));
		const color = SWATCH_HIGHLIGHT_COLOR_MAP[choice.color];
		if (color) {
			item.style.backgroundColor = color;
			item.style.color = TEXT_ON_COLOR;
		}
		if (chosen) item.appendChild(icon('bi-check2'));
		item.appendChild(document.createTextNode(choice.label));
		if (!movable) return item;
		item.draggable = true;
		item.title = this.t('app.memo.dropdown.dragHint', undefined, 'Drag to put the choices in order');
		item.addEventListener('dragstart', (e: DragEvent) => {
			if (!e.dataTransfer) return;
			e.dataTransfer.setData(CHOICE_DRAG_TYPE, String(index));
			e.dataTransfer.effectAllowed = 'move';
			item.classList.add('is-dragging');
		});
		item.addEventListener('dragend', () => item.classList.remove('is-dragging'));
		const isChoiceDrag = (e: DragEvent) => !!e.dataTransfer && Array.from(e.dataTransfer.types).includes(CHOICE_DRAG_TYPE);
		const after = (e: DragEvent) => {
			const r = item.getBoundingClientRect();
			return e.clientX > r.left + r.width / 2;
		};
		item.addEventListener('dragover', (e: DragEvent) => {
			if (!isChoiceDrag(e)) return;
			e.preventDefault();
			e.stopPropagation();
			e.dataTransfer!.dropEffect = 'move';
			const later = after(e);
			item.classList.toggle('is-drop-before', !later);
			item.classList.toggle('is-drop-after', later);
		});
		item.addEventListener('dragleave', () => item.classList.remove('is-drop-before', 'is-drop-after'));
		item.addEventListener('drop', (e: DragEvent) => {
			if (!isChoiceDrag(e)) return;
			e.preventDefault();
			e.stopPropagation();
			item.classList.remove('is-drop-before', 'is-drop-after');
			const from = Number(e.dataTransfer!.getData(CHOICE_DRAG_TYPE));
			if (!Number.isInteger(from) || from === index) return;
			let to = index + (after(e) ? 1 : 0);
			if (from < to) to--;
			this.move(from, to);
		});
		return item;
	}

	private openMenu(anchor: HTMLElement): void {
		const popup = this.host.popup();
		if (!popup) return;
		const target = this.view.target();
		const items: any[] = [
			{ id: 'finish', label: this.t('app.memo.block.finish', undefined, 'Finish editing the block'), icon: 'bi bi-check-lg' },
		];
		if (!target.attrs.source) {
			if (target.attrs.choices.length) items.push({ id: 'share', label: this.t('app.memo.dropdown.share', undefined, 'Share the choices with other memos…'), icon: 'bi bi-share' });
		} else {
			items.push({ id: 'unshare', label: this.t('app.memo.dropdown.unshare', undefined, 'Stop sharing here'), icon: 'bi bi-scissors' });
		}
		items.push({ id: 'remove', label: this.t('app.memo.dropdown.remove', undefined, 'Remove the dropdown'), icon: 'bi bi-x-lg' });
		popup.open({ anchor: anchorOf(anchor), placement: 'bottom-end', minWidth: 220, items }).result.then((id: string | null) => {
			const now = this.view.target();
			switch (id) {
				case 'finish': this.leave(); break;
				case 'share': this.host.share(now); break;
				// The memo keeps the list as the file has it now.
				case 'unshare': now.set({ source: '', ...(this.sharedList ? { choices: this.sharedList.choices } : {}) }); break;
				case 'remove': {
					this.finishEditing();
					now.remove();
					this.view.editor.view.focus();
					break;
				}
				default: this.box?.focus({ preventScroll: true });
			}
		});
	}

	// ---- the Inspector pane ----

	private renderPane(): void {
		const pane = this.paneEl;
		pane.replaceChildren();
		const target = this.view.target();
		const choices = this.choices();
		const source = target.attrs.source;

		pane.appendChild(el('div', 'detail-section-header', this.t('app.memo.dropdown.name', undefined, 'Dropdown')));
		const info = el('div', 'detail-section-body memo-dataset-pane-info');
		if (source) {
			const name = el('div', 'memo-dataset-pane-name');
			name.append(icon('bi-share me-1'), document.createTextNode(this.sharedList?.title || this.t('app.memo.dropdown.sharedList', undefined, 'Shared choices')));
			info.appendChild(name);
			if (this.sharedList) {
				const path = el('div', 'memo-dataset-pane-path', this.sharedList.path);
				path.title = this.sharedList.path;
				info.appendChild(path);
				info.appendChild(el('div', 'text-muted small', this.t('app.memo.dropdown.sharedNote', undefined, 'These choices are shared. A change shows in every memo that uses them.')));
				if (!this.sharedList.writable) info.appendChild(this.note('bi-lock', this.t('app.memo.dropdown.readOnly', undefined, 'You may not change these shared choices.')));
			} else if (!this.sharedLoading) {
				info.appendChild(this.note('bi-exclamation-circle', this.t('app.memo.dropdown.unreadable', undefined, 'The shared choices cannot be read'), 'text-danger'));
			}
		} else {
			info.appendChild(el('div', 'text-muted small', this.t('app.memo.dropdown.ownList', undefined, 'The choices are kept in this memo.')));
			if (this.view.editor.isEditable) {
				const buttons = el('div', 'memo-dropdown-pane-buttons');
				const takeShared = button('wt wt-slim', '', 'bi-share', this.t('app.memo.dropdown.takeShared', undefined, 'Use shared choices'));
				takeShared.addEventListener('click', () => { void this.pickSharedList(takeShared); });
				buttons.appendChild(takeShared);
				const lists = this.otherLists();
				if (lists.length) {
					const take = button('wt wt-slim', '', 'bi-copy', this.t('app.memo.dropdown.take', undefined, 'Use a list of this memo'));
					take.addEventListener('click', () => this.pickList(take, lists));
					buttons.appendChild(take);
				}
				info.appendChild(buttons);
			}
			const same = choices.length ? this.sameLists(JSON.stringify(choices)).length : 0;
			if (same > 0) {
				const label = el('label', 'memo-dropdown-pane-all');
				const box = el('input');
				box.type = 'checkbox';
				box.checked = this.all;
				box.addEventListener('change', () => { this.all = box.checked; });
				label.append(box, document.createTextNode(this.t('app.memo.dropdown.all', { count: same }, 'Change the other {count} dropdowns with the same choices too')));
				info.appendChild(label);
			}
		}
		if (this.error) info.appendChild(this.note('bi-exclamation-circle', this.error, 'text-danger'));
		pane.appendChild(info);

		const head = el('div', 'detail-section-header');
		head.appendChild(document.createTextNode(this.t('app.memo.dropdown.choices', { count: choices.length }, `Choices (${choices.length})`)));
		const canChange = this.canChange() && !this.sharedLoading;
		const add = button('detail-section-header-btn ms-auto', this.t('app.memo.dataset.form.addChoice', undefined, 'Add choice'), 'bi-plus-lg');
		add.disabled = !canChange || choices.length >= MAX_DROPDOWN_CHOICES;
		add.addEventListener('click', () => this.addChoices());
		head.appendChild(add);
		pane.appendChild(head);

		const body = el('div', 'detail-section-body');
		if (!choices.length) {
			body.appendChild(el('div', 'text-muted small', this.t('app.memo.dropdown.paneEmpty', undefined, 'No choices yet. Add one with "+".')));
		} else {
			const list = el('div', 'memo-dataset-pane-list');
			choices.forEach((choice, index) => list.appendChild(this.renderPaneChoice(choice, index, canChange, choice.value === target.attrs.value)));
			body.appendChild(list);
			if (canChange && choices.length > 1) body.appendChild(el('div', 'text-muted small memo-dropdown-pane-hint', this.t('app.memo.dropdown.orderHint', undefined, 'Put the choices in order by dragging them in the memo.')));
		}
		pane.appendChild(body);
	}

	private note(iconName: string, text: string, className = 'text-muted'): HTMLElement {
		const note = el('div', className + ' small');
		note.append(icon(iconName + ' me-1'), document.createTextNode(text));
		return note;
	}

	// One choice of the pane, in the shared item row look (ui/wt-item-row).
	private renderPaneChoice(choice: DropdownChoice, index: number, canChange: boolean, chosen: boolean): HTMLElement {
		const row = el('div', 'wt-item-row' + (canChange ? ' clickable' : ''));
		const head = el('div', 'wt-item-row-head');
		const dot = el('span', 'wt-item-row-icon memo-dropdown-pane-dot' + (choice.color ? '' : ' is-none'));
		if (choice.color) dot.style.backgroundColor = SWATCH_COLOR_MAP[choice.color] || '';
		head.appendChild(dot);
		const text = el('div', 'wt-item-row-text');
		text.appendChild(el('div', 'wt-item-row-label', choice.label));
		if (chosen) text.appendChild(el('div', 'wt-item-row-meta', this.t('app.memo.dropdown.chosen', undefined, 'Chosen here')));
		head.appendChild(text);
		if (canChange) {
			const menu = button('wt-item-row-menu', this.t('app.memo.dataset.pane.columnMenu', undefined, 'More actions'), 'bi-three-dots');
			menu.addEventListener('click', (e) => {
				e.stopPropagation();
				const popup = this.host.popup();
				if (!popup) return;
				popup.open({
					anchor: anchorOf(menu),
					placement: 'bottom-end',
					minWidth: 180,
					items: [
						{ id: 'edit', label: this.t('app.memo.dropdown.editChoice', undefined, 'Edit the choice…'), icon: 'bi bi-pencil' },
						{ id: 'delete', label: this.t('app.memo.dropdown.deleteChoice', undefined, 'Delete the choice…'), icon: 'bi bi-trash', danger: true },
					],
				}).result.then((id: string | null) => {
					if (id === 'edit') this.editChoice(index);
					else if (id === 'delete') void this.deleteChoice(index);
				});
			});
			head.appendChild(menu);
			head.addEventListener('click', () => this.editChoice(index));
		}
		row.appendChild(head);
		return row;
	}

	/** Offers the lists kept in files; the one picked becomes this dropdown's. */
	private async pickSharedList(anchor: HTMLElement): Promise<void> {
		const popup = this.host.popup();
		if (!popup) return;
		this.error = '';
		try {
			const files = await this.host.shared().find(this.host.memoPath());
			if (!this.editing) return;
			const id: string | null = await popup.open({
				anchor: anchorOf(anchor),
				placement: 'bottom-start',
				minWidth: 220,
				items: files.length
					? files.map((f) => ({ id: f.id, label: f.name, description: f.path.slice(0, f.path.lastIndexOf('/')) || '/', icon: 'bi bi-list-ul' }))
					: [{ id: '', label: this.t('app.memo.dropdown.noShared', undefined, 'No shared choices yet'), icon: 'bi bi-info-circle', disabled: true }],
			}).result;
			if (!id || !this.editing) return;
			const list = await this.host.shared().read(id, true);
			if (!list) throw new Error(this.t('app.memo.dropdown.unreadable', undefined, 'The shared choices cannot be read'));
			const target = this.view.target();
			target.set({ source: id, choices: list.choices, value: list.choices.some((c) => c.value === target.attrs.value) ? target.attrs.value : '' });
		} catch (e: any) {
			this.error = e?.message || String(e);
			this.render();
		}
	}

	/** Offers the lists of the memo's other dropdowns; the one picked becomes this dropdown's. */
	private pickList(anchor: HTMLElement, lists: DropdownChoice[][]): void {
		const popup = this.host.popup();
		if (!popup) return;
		popup.open({
			anchor: anchorOf(anchor),
			placement: 'bottom-start',
			minWidth: 220,
			items: lists.map((list, i) => ({ id: `list:${i}`, label: list.map((c) => c.label).join(' / '), icon: 'bi bi-list-ul' })),
		}).result.then((id: string | null) => {
			const list = typeof id === 'string' ? lists[Number(id.slice('list:'.length))] : null;
			if (!list || !this.editing) return;
			const target = this.view.target();
			target.set({ choices: list, value: list.some((c) => c.value === target.attrs.value) ? target.attrs.value : '' });
		});
	}
}
