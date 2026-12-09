/**
 * The sending side of a save drag (`application/x-webtop-save`): files
 * handed over to be saved wherever they are dropped — a folder of the
 * Content Browser (in the repository or in a drive), or the Desktop. The
 * receivers read it through `lib/save-drop.ts`.
 *
 *   onDragStart(event) {
 *     startSaveDrag(event, [
 *       { name: 'report.pdf', mimeType: 'application/pdf', source: { kind: 'node', path: file.path } },
 *       { name: 'chart.png', mimeType: 'image/png', source: { kind: 'blob', blob: png } },
 *     ]);
 *   },
 *   onDragEnd() { endSaveDrag(); },
 *
 * Live objects (Blobs, `provide()`, `saveTo`) cannot travel in drag data, so
 * the items go on the top window's `__webtopDragData.save` (every frame of
 * the Webtop is same-origin; the top window, not the parent, because a Tasks
 * form is two frames down); the drag data carries what serialises, with a
 * blob as `{ kind: 'blob', ref: <index> }`.
 */
import { SAVE_DRAG_TYPE, type SaveSource, type SaveTo } from './save-drop.js';

export type { SaveSource, SaveTo } from './save-drop.js';

/** A file to hand over. */
export interface SaveDragItem {
	name: string;
	mimeType: string;
	/** Bytes, when known: the receiver's progress uses it. */
	size?: number | null;
	/** Always given, even with `saveTo`: a receiver may not take `saveTo` for the place it is dropped on. */
	source: SaveSource;
	/** The sender's own ways to write the file on the server. */
	saveTo?: SaveTo | null;
}

export interface SaveDragOptions {
	/** Asks for an answer on the `webtop-save-as` channel (`save-as-complete` with this token). */
	saveAsToken?: string | null;
	/** `google-document`: Google Drive converts the files. */
	convert?: string | null;
	/** Where the drag may land (`repository`, `cloud:google`, `cloud:microsoft`); everywhere when null. */
	targets?: string[] | null;
	/** More fields for the drag data, read by receivers of earlier releases (the Save As chip's `{name, mimeType, content}`). */
	legacy?: Record<string, unknown> | null;
}

/** The top window's drag data this realm set last, cleared by endSaveDrag(). */
let current: object | null = null;

function topWindow(): any {
	try {
		return window.top || window;
	} catch {
		return window;
	}
}

function isBlobLike(value: any): value is Blob {
	// A form's Blob comes from another realm, so instanceof cannot be used.
	return !!value && typeof value.slice === 'function' && typeof value.size === 'number';
}

function checkItem(item: SaveDragItem, index: number): void {
	const where = `startSaveDrag: item ${index}`;
	if (!item || typeof item !== 'object') throw new TypeError(`${where} is not an object`);
	if (typeof item.name !== 'string' || !item.name.trim()) throw new TypeError(`${where} has no name`);
	const source: any = item.source;
	if (!source || typeof source !== 'object') throw new TypeError(`${where} has no source`);
	if (source.kind === 'blob') {
		if (!isBlobLike(source.blob)) throw new TypeError(`${where}: a blob source needs a Blob`);
	} else if (source.kind === 'node') {
		if (typeof source.path !== 'string' || !source.path.startsWith('/')) throw new TypeError(`${where}: a node source needs an absolute path`);
	} else if (source.kind === 'lazy') {
		if (typeof source.provide !== 'function') throw new TypeError(`${where}: a lazy source needs provide()`);
	} else {
		throw new TypeError(`${where}: unknown source kind ${String(source.kind)}`);
	}
	if (item.saveTo != null) {
		const saveTo: any = item.saveTo;
		if (typeof saveTo !== 'object'
			|| (saveTo.repository != null && typeof saveTo.repository !== 'function')
			|| (saveTo.cloud != null && typeof saveTo.cloud !== 'function')) {
			throw new TypeError(`${where}: saveTo holds functions (repository, cloud)`);
		}
	}
}

/** What of an item serialises: a blob by its index, a lazy source by its kind, saveTo by the kinds it takes. */
function serialItem(item: SaveDragItem, index: number): Record<string, unknown> {
	const source: any = item.source;
	const out: Record<string, unknown> = {
		name: item.name,
		mimeType: item.mimeType || 'application/octet-stream',
		size: typeof item.size === 'number' ? item.size : (source.kind === 'blob' ? source.blob.size : null),
		source: source.kind === 'node' ? { kind: 'node', path: source.path } : source.kind === 'blob' ? { kind: 'blob', ref: index } : { kind: 'lazy' },
	};
	if (item.saveTo) {
		out.saveTo = (['repository', 'cloud'] as const).filter((k) => typeof (item.saveTo as any)[k] === 'function');
	}
	return out;
}

/**
 * Starts a save drag from a `dragstart` event: one or more files to be saved
 * where they are dropped. Throws a TypeError for an item it cannot hand over.
 */
export function startSaveDrag(event: DragEvent, items: SaveDragItem[], options: SaveDragOptions = {}): void {
	const dataTransfer = event && event.dataTransfer;
	if (!dataTransfer) return;
	if (!Array.isArray(items) || items.length === 0) throw new TypeError('startSaveDrag: no items');
	items.forEach(checkItem);
	const live = items.map((item) => ({
		name: item.name,
		mimeType: item.mimeType || 'application/octet-stream',
		size: typeof item.size === 'number' ? item.size : (item.source.kind === 'blob' ? item.source.blob.size : null),
		source: item.source,
		saveTo: item.saveTo || null,
	}));
	const targets = Array.isArray(options.targets) ? [...options.targets] : null;
	const convert = options.convert || null;
	const saveAsToken = options.saveAsToken || null;
	dataTransfer.effectAllowed = 'copy';
	dataTransfer.setData(SAVE_DRAG_TYPE, JSON.stringify({
		...(options.legacy || {}),
		items: items.map(serialItem),
		targets,
		convert,
		saveAsToken,
	}));
	dataTransfer.setData('text/plain', items.map((item) => item.name).join('\n'));
	const save = { items: live, targets, convert, saveAsToken };
	try {
		topWindow().__webtopDragData = { save };
		current = save;
	} catch { /* cross-origin safety */ }
}

/** Ends this window's save drag on `dragend`: clears the top window's drag data when it is still this drag's. */
export function endSaveDrag(): void {
	const mine = current;
	current = null;
	if (!mine) return;
	try {
		const top = topWindow();
		if (top.__webtopDragData && top.__webtopDragData.save === mine) top.__webtopDragData = null;
	} catch { /* cross-origin safety */ }
}
