// The sheet block of a memo: a sheet of a spreadsheet file shown as a table.
//
// This is the module the Sheet app declares as a block of the Memo app
// (`extensions.memo.table` in app.yml; see the Memo's extension-block.ts for
// what a block module is). The Memo loads it into its own frame, so it must
// stay small: it reads the file and builds an HTML table from it
// (lib/sheet-table.ts) and does not load the spreadsheet library. Editing
// happens in the Sheet app, which the block opens.
//
// The memo stores a reference only:
//
//   { file: '<identifier of the sheet file>', sheet: '<sheet name>', range: 'A1:E6' }
//
// `sheet` and `range` may be '' (the first sheet, the cells it uses). The
// file is named by its identifier, so the block follows the file when it is
// moved or renamed. Nothing of the sheet is copied into the memo: the block
// reads the file each time it is shown, and again whenever the file changes.

import { parseSheetDocument, SHEET_MIME, SHEET_EXTENSION, EMPTY_SHEET_CONTENT, type SheetDocument } from '../sheet-document.js';
import { buildSheetTable, sheetNames, parseSheetRange, formatSheetRange, type SheetTable } from '../sheet-table.js';

interface Attrs {
	file: string;
	sheet: string;
	range: string;
}

interface Block {
	setAttrs(attrs: Record<string, unknown>): void;
	readonly readOnly: boolean;
	readonly memo: { readonly path: string; readonly id: string };
}

const STYLE_ID = 'wt-sheet-block-style';
// How long after a change of the file the block reads it again: a save
// arrives as a few events.
const RELOAD_DELAY_MS = 300;

// The block's own stylesheet, added to the page once. The table itself needs
// none (its looks are inline); this is the frame around it and the print
// rule: on paper the table keeps its size, or the page's width when it is
// wider, with the columns in the proportions of the screen.
const CSS = `
.wt-sheet-block-scroll { overflow-x: auto; font-size: 11pt; }
.wt-sheet-block-scroll > .wt-sheet-table { cursor: default; }
.wt-sheet-block-more, .wt-sheet-block-message, .wt-sheet-block-hint { color: var(--text-muted-color); font-size: 13px; }
.wt-sheet-block-more { margin-top: 0.25rem; }
.wt-sheet-block-message { display: flex; align-items: center; gap: 0.5rem; padding: 0.5rem 0.75rem; border: 1px dashed var(--input-border-color); border-radius: 0.375rem; }
.wt-sheet-block-setup, .wt-sheet-block-form { display: flex; flex-direction: column; gap: 0.5rem; padding: 0.75rem; border: 1px dashed var(--input-border-color); border-radius: 0.375rem; font-size: 13px; }
.wt-sheet-block-form { margin-bottom: 0.5rem; }
.wt-sheet-block-row { display: flex; flex-wrap: wrap; align-items: center; gap: 0.5rem; }
.wt-sheet-block-row > input { flex: 1; min-width: 8rem; }
.wt-sheet-block-caption { flex: none; color: var(--text-muted-color); }
.wt-sheet-block-current { color: var(--text-muted-color); }
.wt-sheet-block-error { color: var(--danger-color, #dc3545); }
.wt-sheet-block-notice { margin-top: 0.25rem; font-size: 13px; }
@media print {
	.wt-sheet-block-scroll { overflow: visible; }
	.wt-sheet-block-scroll > .wt-sheet-table { width: min(var(--wt-sheet-width), 100%) !important; --wt-sheet-gridline: transparent; }
	.wt-sheet-block-scroll > .wt-sheet-table col { width: var(--wt-sheet-print-width) !important; }
	.wt-sheet-block-form, .wt-sheet-block-setup, .wt-sheet-block-more, .wt-sheet-block-notice { display: none !important; }
}
`;

function addStyle(): void {
	if (document.getElementById(STYLE_ID)) return;
	const style = document.createElement('style');
	style.id = STYLE_ID;
	style.textContent = CSS;
	document.head.appendChild(style);
}

function el<K extends keyof HTMLElementTagNameMap>(tag: K, className?: string, text?: string): HTMLElementTagNameMap[K] {
	const e = document.createElement(tag);
	if (className) e.className = className;
	if (text != null) e.textContent = text;
	return e;
}

function attrsOf(value: any): Attrs {
	const text = (v: unknown) => (typeof v === 'string' ? v : '');
	return { file: text(value?.file), sheet: text(value?.sheet), range: text(value?.range) };
}

function parentOf(path: string): string {
	const index = path.lastIndexOf('/');
	return index <= 0 ? '/' : path.substring(0, index);
}

/** Whether a dragged item is a sheet file, wherever it is kept. */
function looksLikeSheet(item: any): boolean {
	if (!item || item.isCollection) return false;
	return item.mimeType === SHEET_MIME || new RegExp('\\.' + SHEET_EXTENSION + '$', 'i').test(String(item.name || item.path || ''));
}

/** A sheet file of the repository: the only kind a block can name by its identifier. */
function isSheetItem(item: any): boolean {
	return looksLikeSheet(item) && typeof item.path === 'string' && item.path.startsWith('/');
}

class SheetBlock {
	private attrs: Attrs;
	/** The file as it was found last: its path changes when it is moved. */
	private node: { id: string; path: string; name: string; downloadUrl?: string | null } | null = null;
	private document: SheetDocument | null = null;
	private unwatch: (() => void) | null = null;
	private watched = '';
	private timer: ReturnType<typeof setTimeout> | null = null;
	// Counts the loads, so an answer that arrives late is not shown over a newer one.
	private generation = 0;
	// While the block is edited, the form for the sheet and the cells shows over the table.
	private editing = false;
	private destroyed = false;

	constructor(
		private readonly ctx: any,
		private readonly container: HTMLElement,
		attrs: unknown,
		private readonly block: Block,
	) {
		this.attrs = attrsOf(attrs);
		this.container.classList.add('wt-sheet-block');
		this.container.addEventListener('dblclick', (event) => {
			if ((event.target as HTMLElement | null)?.closest?.('.wt-sheet-table')) this.open();
		});
		void this.load();
	}

	private t(key: string, params: Record<string, unknown> | undefined, fallback: string): string {
		return this.ctx.t('app.sheet.memo.' + key, params, fallback);
	}

	update(attrs: unknown): void {
		const next = attrsOf(attrs);
		const sameFile = next.file === this.attrs.file;
		this.attrs = next;
		// Another range of the file in hand needs no request.
		if (sameFile && this.document) this.draw();
		else void this.load();
	}

	destroy(): void {
		this.destroyed = true;
		this.stopWatching();
		if (this.timer) clearTimeout(this.timer);
	}

	menu(): { id: string; label: string; icon: string }[] {
		const items: { id: string; label: string; icon: string }[] = [];
		if (this.node) items.push({ id: 'open', label: this.t('open', undefined, 'Open in Sheet'), icon: 'bi-box-arrow-up-right' });
		// Also for a sheet that is gone or may not be read: the block can then take another.
		if (this.attrs.file && !this.block.readOnly) items.push({ id: 'unlink', label: this.t('unlink', undefined, 'Unlink the sheet'), icon: 'bi-file-earmark-minus' });
		return items;
	}

	run(id: string): void {
		if (id === 'open') this.open();
		// The file stays as it is; the block offers to make or take a sheet again.
		else if (id === 'unlink') this.block.setAttrs({ file: '', sheet: '', range: '' });
	}

	/** The block's editing started or ended: the form shows over the table, or goes. */
	edit(editing: boolean): void {
		if (this.editing === editing) return;
		this.editing = editing;
		if (this.document) this.draw();
		else if (!this.attrs.file) this.drawSetup();
		if (editing) setTimeout(() => (this.container.querySelector('.wt-sheet-block-form input, .wt-sheet-block-setup input') as HTMLInputElement | null)?.focus(), 0);
	}

	/** Content Browser items dropped on the block: the first sheet file becomes the block's. */
	drop(items: unknown[]): boolean {
		const list: any[] = Array.isArray(items) ? items : [];
		const item: any = list.find(isSheetItem);
		if (this.block.readOnly) return false;
		if (!item) {
			// A sheet kept in cloud storage has no identifier to refer to. It is
			// taken all the same, with a word about it, so that the Memo does
			// not open its content as a tab.
			if (!list.some(looksLikeSheet)) return false;
			this.container.querySelector('.wt-sheet-block-notice')?.remove();
			this.container.appendChild(el('div', 'wt-sheet-block-error wt-sheet-block-notice',
				this.t('cloud', undefined, 'A sheet in cloud storage cannot be shown in a memo. Drop a sheet of the repository from the Content Browser.')));
			return true;
		}
		void (async () => {
			try {
				const node = await this.ctx.api.content.getNode(item.path);
				if (node?.id && !this.destroyed) this.block.setAttrs({ file: node.id, sheet: '', range: '' });
			} catch (error) {
				console.warn('[Sheet] The dropped sheet could not be read:', error);
			}
		})();
		return true;
	}

	private open(): void {
		if (this.node) this.ctx.openFile(this.node.path, SHEET_MIME);
	}

	private stopWatching(): void {
		if (this.unwatch) {
			try { this.unwatch(); } catch { /* already stopped */ }
		}
		this.unwatch = null;
		this.watched = '';
	}

	/** Reads the file again shortly after it changed. */
	private watch(path: string): void {
		if (this.watched === path) return;
		this.stopWatching();
		const eventHub = this.ctx.api?.eventHub;
		if (!eventHub || typeof eventHub.watchNode !== 'function') return;
		this.watched = path;
		this.unwatch = eventHub.watchNode(path, () => {
			if (this.timer) clearTimeout(this.timer);
			this.timer = setTimeout(() => {
				this.timer = null;
				if (!this.destroyed) void this.load();
			}, RELOAD_DELAY_MS);
		}, false);
	}

	private message(icon: string, text: string): void {
		const box = el('div', 'wt-sheet-block-message');
		box.append(el('i', 'bi ' + icon), el('span', undefined, text));
		this.container.replaceChildren(box);
	}

	/** Finds the file by its identifier and reads it. */
	private async load(): Promise<void> {
		const generation = ++this.generation;
		const file = this.attrs.file;
		if (!file) {
			this.node = null;
			this.document = null;
			this.stopWatching();
			this.drawSetup();
			return;
		}
		try {
			const node = await this.ctx.api.content.getNodeById(file);
			if (this.destroyed || generation !== this.generation) return;
			if (!node) {
				this.node = null;
				this.document = null;
				this.stopWatching();
				this.message('bi-exclamation-triangle', this.t('notFound', undefined, 'The sheet is not there any more, or you may not read it.'));
				return;
			}
			this.node = node;
			this.watch(node.path);
			if (!node.downloadUrl) throw new Error('the file has no content');
			const response = await fetch(node.downloadUrl, { credentials: 'same-origin', cache: 'no-store' });
			if (!response.ok) throw new Error(`HTTP ${response.status}`);
			const text = await response.text();
			if (this.destroyed || generation !== this.generation) return;
			this.document = parseSheetDocument(text);
			this.draw();
		} catch (error) {
			if (this.destroyed || generation !== this.generation) return;
			console.warn('[Sheet] The sheet of a memo block could not be read:', error);
			this.document = null;
			this.message('bi-exclamation-triangle', this.t('unreadable', { name: this.node?.name || '' }, 'The sheet could not be read.'));
		}
	}

	/** The table of the file in hand, with the form for the range over it while the block is edited. */
	private draw(): void {
		const document = this.document;
		if (!document) return;
		const parts: HTMLElement[] = [];
		const table = buildSheetTable(document, { sheet: this.attrs.sheet, range: this.attrs.range });
		if (this.editing && !this.block.readOnly) parts.push(this.rangeForm(document, table));
		if (!table.element) {
			const box = el('div', 'wt-sheet-block-message');
			box.append(el('i', 'bi bi-table'), el('span', undefined, this.t('empty', { name: this.node?.name || '' }, 'The sheet is empty. Double-click to open it in Sheet.')));
			box.addEventListener('dblclick', () => this.open());
			parts.push(box);
		} else {
			const scroll = el('div', 'wt-sheet-block-scroll');
			table.element.title = this.node?.name || '';
			scroll.appendChild(table.element);
			parts.push(scroll);
			if (table.omittedRows > 0 || table.omittedColumns > 0) {
				parts.push(el('div', 'wt-sheet-block-more', this.t('more', { rows: table.omittedRows, columns: table.omittedColumns },
					`Not shown: ${table.omittedRows} more rows, ${table.omittedColumns} more columns.`)));
			}
		}
		this.container.replaceChildren(...parts);
	}

	/**
	 * The sheet and the cells to show, with what shows now. An empty range is
	 * the cells the sheet uses. Nothing changes until "Apply".
	 */
	private rangeForm(document: SheetDocument, shown: SheetTable): HTMLElement {
		const form = el('div', 'wt-sheet-block-form');
		const cells = shown.range ? formatSheetRange(shown.range) : '—';
		form.appendChild(el('div', 'wt-sheet-block-current', this.attrs.range
			? this.t('range.current', { sheet: shown.sheetName, cells }, `Now: ${cells} of ${shown.sheetName}`)
			: this.t('range.currentUsed', { sheet: shown.sheetName, cells }, `Now: ${cells} of ${shown.sheetName} (the cells the sheet uses)`)));
		const names = sheetNames(document);
		let sheet = names.find((s) => s.name === this.attrs.sheet)?.name || names[0]?.name || '';
		if (names.length > 1) {
			const row = el('div', 'wt-sheet-block-row');
			row.appendChild(el('span', 'wt-sheet-block-caption', this.t('range.sheet', undefined, 'Sheet')));
			const buttons: HTMLButtonElement[] = [];
			for (const s of names) {
				const button = el('button', 'wt wt-slim', s.name);
				button.type = 'button';
				button.classList.toggle('wt-primary', s.name === sheet);
				button.addEventListener('click', () => {
					sheet = s.name;
					for (const b of buttons) b.classList.toggle('wt-primary', b === button);
				});
				buttons.push(button);
				row.appendChild(button);
			}
			form.appendChild(row);
		}
		const row = el('div', 'wt-sheet-block-row');
		row.appendChild(el('span', 'wt-sheet-block-caption', this.t('range.cells', undefined, 'Cells')));
		const input = el('input', 'wt');
		input.type = 'text';
		input.value = this.attrs.range;
		input.placeholder = this.t('range.placeholder', undefined, 'A1:E6 (empty: the cells the sheet uses)');
		const apply = el('button', 'wt wt-primary wt-slim', this.t('range.apply', undefined, 'Apply'));
		apply.type = 'button';
		row.append(input, apply);
		form.appendChild(row);
		const error = el('div', 'wt-sheet-block-error');
		error.style.display = 'none';
		form.appendChild(error);

		const submit = () => {
			const text = input.value.trim();
			const range = text ? parseSheetRange(text) : null;
			if (text && !range) {
				error.textContent = this.t('range.invalid', undefined, 'Write the cells as A1:E6.');
				error.style.display = '';
				return;
			}
			const next: Attrs = {
				file: this.attrs.file,
				// The first sheet is stored as '', so a renamed first sheet still shows.
				sheet: sheet === names[0]?.name ? '' : sheet,
				range: range ? formatSheetRange(range) : '',
			};
			if (next.sheet === this.attrs.sheet && next.range === this.attrs.range) this.draw();
			else this.block.setAttrs({ ...next });
		};
		apply.addEventListener('click', submit);
		input.addEventListener('keydown', (event) => {
			if (event.isComposing) return;
			if (event.key === 'Enter') { event.preventDefault(); submit(); }
		});
		return form;
	}

	/**
	 * A block without a file. While it is edited: make a sheet next to the
	 * memo, or take one that is dropped. Otherwise a note says so; a sheet
	 * dropped on it is taken all the same.
	 */
	private drawSetup(): void {
		if (this.block.readOnly || !this.editing) {
			this.message('bi-table', this.block.readOnly
				? this.t('setup.none', undefined, 'No sheet is chosen.')
				: this.t('setup.unset', undefined, 'No sheet yet. Create one with "Edit block", or drop a sheet here from the Content Browser.'));
			return;
		}
		const box = el('div', 'wt-sheet-block-setup');
		const memoPath = this.block.memo.path;
		const row = el('div', 'wt-sheet-block-row');
		const error = el('div', 'wt-sheet-block-error');
		error.style.display = 'none';
		if (memoPath) {
			const memoName = memoPath.slice(memoPath.lastIndexOf('/') + 1).replace(/\.[^.]+$/, '');
			row.appendChild(el('span', 'wt-sheet-block-caption', this.t('setup.name', undefined, 'New sheet next to this memo')));
			const input = el('input', 'wt');
			input.type = 'text';
			input.value = memoName;
			const create = el('button', 'wt wt-primary wt-slim', this.t('setup.create', undefined, 'Create'));
			create.type = 'button';
			row.append(input, create);
			const submit = async () => {
				const base = input.value.trim().replace(new RegExp('\\.' + SHEET_EXTENSION + '$', 'i'), '');
				if (!base || /[\\/]/.test(base)) {
					error.textContent = this.t('setup.badName', undefined, 'Type a name without "/".');
					error.style.display = '';
					return;
				}
				create.disabled = true;
				try {
					const content = this.ctx.api.content;
					const folder = parentOf(memoPath);
					const name = `${base}.${SHEET_EXTENSION}`;
					const path = (folder === '/' ? '' : folder) + '/' + name;
					if (await content.getNode(path)) {
						throw new Error(this.t('setup.exists', { name }, `"${name}" is already there. Choose another name, or drop that sheet here.`));
					}
					await content.createFile(folder, name, SHEET_MIME, btoa(EMPTY_SHEET_CONTENT));
					const node = await content.getNode(path);
					if (!node?.id) throw new Error(this.t('setup.failed', undefined, 'The sheet could not be created.'));
					if (this.destroyed) return;
					this.block.setAttrs({ file: node.id, sheet: '', range: '' });
					this.ctx.openFile(node.path, SHEET_MIME);
				} catch (e: any) {
					create.disabled = false;
					error.textContent = e?.message || String(e);
					error.style.display = '';
				}
			};
			create.addEventListener('click', () => { void submit(); });
			input.addEventListener('keydown', (event) => {
				if (event.key === 'Enter') { event.preventDefault(); void submit(); }
			});
			box.append(row, el('div', 'wt-sheet-block-hint', this.t('setup.dropHint', undefined, 'Or drop a sheet here from the Content Browser.')), error);
		} else {
			box.appendChild(el('div', 'wt-sheet-block-hint', this.t('setup.saveFirst', undefined,
				'Save the memo first, then create a sheet next to it, or drop a sheet here from the Content Browser.')));
		}
		this.container.replaceChildren(box);
	}
}

export default function (ctx: any) {
	addStyle();
	return {
		// A new block has no file yet: the block itself offers to make one.
		insert() {
			return { file: '', sheet: '', range: '' };
		},
		render(container: HTMLElement, attrs: unknown, block: Block) {
			const view = new SheetBlock(ctx, container, attrs, block);
			return {
				update: (next: unknown) => view.update(next),
				destroy: () => view.destroy(),
				edit: (editing: boolean) => view.edit(editing),
				menu: () => view.menu(),
				run: (id: string) => view.run(id),
				drop: (items: unknown[]) => view.drop(items),
			};
		},
	};
}
