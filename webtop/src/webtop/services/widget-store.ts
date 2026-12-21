// Where the user's desktop widgets are placed.
//
// Placements are kept in the user's preferences (category `widgets`) as one
// JSON string property, the same shape content-browser uses, so they follow
// the user to every browser and arrive live through `preferenceChanged`. The
// shell keeps only where a placement is; what a widget shows (a note's text,
// a timer) is the app's own data, keyed by the placement id.
//
// A position is kept as the distance from the nearest corner of the desktop
// area, so a widget put in the top-right corner stays there on a screen of
// another size.
//
// A placement is put either freely (`arrange: free`, the default: anywhere,
// sized in pixels) or on the grid the desktop icons use (`arrange: cell`,
// sized in cells; services/desktop-layout-store.ts has the grid). A cell
// placement's cells are counted from the grid's nearest corner too, and its
// pixel fields are kept equal to its cells' box, so switching it to free
// leaves it where it is.
import { DESKTOP_GRID, cellKey, type DesktopGrid } from './desktop-layout-store.js';
import type { AppWidget, WidgetArrange, WidgetLayer } from './webtop-service.js';

export type WidgetAnchor = 'top-left' | 'top-right' | 'bottom-left' | 'bottom-right';

export interface WidgetPlacement {
	id: string;
	appId: string;
	widget: string;        // AppWidget.identifier
	layer: WidgetLayer;
	anchor: WidgetAnchor;
	dx: number;
	dy: number;
	width: number;
	height: number;
	arrange: WidgetArrange;
	/** Where it is on the grid; only while `arrange` is `cell`. */
	cell?: WidgetCell | null;
}

/** A cell placement as stored: `col` / `row` count from the `anchor` corner of the grid. */
export interface WidgetCell {
	anchor: WidgetAnchor;
	col: number;
	row: number;
	cols: number;
	rows: number;
}

/** Cells on this grid, counted from its top-left corner. */
export interface CellArea {
	col: number;
	row: number;
	cols: number;
	rows: number;
}

/** A widget's size in cells and the range it may be resized within. */
export interface WidgetCellRange {
	width: number;
	height: number;
	minWidth: number;
	minHeight: number;
	maxWidth: number;
	maxHeight: number;
}

export interface WidgetRect {
	x: number;
	y: number;
	width: number;
	height: number;
}

/** Placements per user. Each is an iframe, so the desktop stays light. */
export const MAX_WIDGET_PLACEMENTS = 20;

/** The most cells a widget spans either way (the server's limit too). */
export const MAX_WIDGET_CELLS = 8;
/** Beyond this a stored cell index is taken as corrupt. */
const MAX_CELL_INDEX = 10000;

const CATEGORY = 'widgets';
const PROPERTY = 'widgetPlacements';
const SAVE_DELAY_MS = 500;
const ANCHORS: WidgetAnchor[] = ['top-left', 'top-right', 'bottom-left', 'bottom-right'];

/** The placement's rectangle in desktop-area pixels, kept inside the area. */
export function placementRect(p: WidgetPlacement, areaWidth: number, areaHeight: number): WidgetRect {
	const width = Math.min(p.width, Math.max(areaWidth, 1));
	const height = Math.min(p.height, Math.max(areaHeight, 1));
	let x = p.anchor.endsWith('left') ? p.dx : areaWidth - width - p.dx;
	let y = p.anchor.startsWith('top') ? p.dy : areaHeight - height - p.dy;
	x = Math.max(0, Math.min(x, areaWidth - width));
	y = Math.max(0, Math.min(y, areaHeight - height));
	return { x, y, width, height };
}

/** The anchor and offsets that put a rectangle where it is, from its nearest corner. */
export function anchorRect(r: WidgetRect, areaWidth: number, areaHeight: number): Pick<WidgetPlacement, 'anchor' | 'dx' | 'dy'> {
	const left = r.x + r.width / 2 < areaWidth / 2;
	const top = r.y + r.height / 2 < areaHeight / 2;
	return {
		anchor: `${top ? 'top' : 'bottom'}-${left ? 'left' : 'right'}` as WidgetAnchor,
		dx: Math.max(0, Math.round(left ? r.x : areaWidth - r.width - r.x)),
		dy: Math.max(0, Math.round(top ? r.y : areaHeight - r.height - r.y)),
	};
}

// -----------------------------------------------------------------------------
// Cells
// -----------------------------------------------------------------------------

/** The pixel box of cells, in desktop-area pixels. */
export function cellAreaRect(a: CellArea, remPx: number): WidgetRect {
	const g = DESKTOP_GRID;
	return {
		x: (g.padding + a.col * g.cellWidth) * remPx,
		y: (g.padding + a.row * g.cellHeight) * remPx,
		width: (a.cols * g.cellWidth - g.gap) * remPx,
		height: (a.rows * g.cellHeight - g.gap) * remPx,
	};
}

/** How many cells a pixel length comes nearest to (cells are square), within 1 to MAX_WIDGET_CELLS. */
export function cellsForPixels(px: number, remPx: number): number {
	const n = Math.round((px / remPx + DESKTOP_GRID.gap) / DESKTOP_GRID.cellWidth);
	return Math.max(1, Math.min(MAX_WIDGET_CELLS, Number.isFinite(n) ? n : 1));
}

/**
 * The size a widget is put on the grid at and the range it may be resized
 * within: as the app declares (`cells`), else its pixel size rounded to
 * cells, resizable from 1 to MAX_WIDGET_CELLS.
 */
export function widgetCellRange(def: Pick<AppWidget, 'width' | 'height' | 'cells'>, remPx: number): WidgetCellRange {
	if (def.cells) {
		const c = def.cells;
		return {
			width: c.width,
			height: c.height,
			minWidth: c.minWidth,
			minHeight: c.minHeight,
			maxWidth: c.maxWidth,
			maxHeight: c.maxHeight,
		};
	}
	return {
		width: cellsForPixels(def.width, remPx),
		height: cellsForPixels(def.height, remPx),
		minWidth: 1,
		minHeight: 1,
		maxWidth: MAX_WIDGET_CELLS,
		maxHeight: MAX_WIDGET_CELLS,
	};
}

/** A size in cells kept within a range. */
export function clampCells(cols: number, rows: number, range: WidgetCellRange): { cols: number; rows: number } {
	return {
		cols: Math.max(range.minWidth, Math.min(cols, range.maxWidth)),
		rows: Math.max(range.minHeight, Math.min(rows, range.maxHeight)),
	};
}

/**
 * Where a stored cell placement falls on this grid, counted from its
 * top-left. A size larger than the grid is cut to the grid; the position
 * may still lie outside it.
 */
export function cellAreaOf(c: WidgetCell, grid: DesktopGrid): CellArea {
	const cols = Math.min(c.cols, grid.cols);
	const rows = Math.min(c.rows, grid.rows);
	return {
		col: c.anchor.endsWith('left') ? c.col : grid.cols - cols - c.col,
		row: c.anchor.startsWith('top') ? c.row : grid.rows - rows - c.row,
		cols,
		rows,
	};
}

/** Cells as stored: counted from the grid corner their centre is nearest to. */
export function anchorCellArea(a: CellArea, grid: DesktopGrid): WidgetCell {
	const left = a.col + a.cols / 2 < grid.cols / 2;
	const top = a.row + a.rows / 2 < grid.rows / 2;
	return {
		anchor: `${top ? 'top' : 'bottom'}-${left ? 'left' : 'right'}` as WidgetAnchor,
		col: Math.max(0, left ? a.col : grid.cols - a.cols - a.col),
		row: Math.max(0, top ? a.row : grid.rows - a.rows - a.row),
		cols: a.cols,
		rows: a.rows,
	};
}

/** The keys (cellKey) of the cells an area covers. */
export function areaCells(a: CellArea): string[] {
	const out: string[] = [];
	for (let c = a.col; c < a.col + a.cols; c++) {
		for (let r = a.row; r < a.row + a.rows; r++) out.push(cellKey({ col: c, row: r }));
	}
	return out;
}

export function areaInGrid(a: CellArea, grid: DesktopGrid): boolean {
	return a.col >= 0 && a.row >= 0 && a.col + a.cols <= grid.cols && a.row + a.rows <= grid.rows;
}

export function areaFree(a: CellArea, taken: Set<string>): boolean {
	return areaCells(a).every((k) => !taken.has(k));
}

/** An area moved the least needed to lie inside the grid (its size already fits). */
export function clampArea(a: CellArea, grid: DesktopGrid): CellArea {
	return {
		...a,
		col: Math.max(0, Math.min(a.col, grid.cols - a.cols)),
		row: Math.max(0, Math.min(a.row, grid.rows - a.rows)),
	};
}

/**
 * The place inside the grid nearest to a wanted top-left cell where an area
 * of the given size covers no taken cell; the wanted place itself when it
 * is free, null when there is none. Ties go to the upper, then the left one.
 */
export function nearestFreeArea(wanted: { col: number; row: number }, cols: number, rows: number, taken: Set<string>, grid: DesktopGrid): CellArea | null {
	let best: CellArea | null = null;
	let bestDist = Infinity;
	for (let row = 0; row + rows <= grid.rows; row++) {
		for (let col = 0; col + cols <= grid.cols; col++) {
			const dc = col - wanted.col;
			const dr = row - wanted.row;
			const dist = dc * dc + dr * dr;
			if (dist >= bestDist) continue;
			const a = { col, row, cols, rows };
			if (!areaFree(a, taken)) continue;
			best = a;
			bestDist = dist;
		}
	}
	return best;
}

export interface ResolvedCells {
	/** Placement id → the cells it is shown at in this render. */
	areas: Record<string, CellArea>;
	/** The keys (cellKey) of every cell a shown cell placement covers. */
	blocked: string[];
}

/**
 * Where the cell placements are shown on this grid. In list order (oldest
 * first) each goes to its stored cells when they are inside the grid and
 * clear of the ones placed before it; else to the nearest free place of the
 * same size; else, when nothing is free, to its stored cells moved inside
 * the grid, overlapping. Nothing here is stored: the placement comes back
 * to its own cells once there is room. Free placements are left out.
 */
export function resolveCellPlacements(list: WidgetPlacement[], grid: DesktopGrid): ResolvedCells {
	const areas: Record<string, CellArea> = {};
	const taken = new Set<string>();
	if (!grid.measured) return { areas, blocked: [] };
	for (const p of list) {
		if (p.arrange !== 'cell' || !p.cell) continue;
		const stored = cellAreaOf(p.cell, grid);
		let area: CellArea | null = areaInGrid(stored, grid) && areaFree(stored, taken) ? stored : null;
		if (!area) area = nearestFreeArea(stored, stored.cols, stored.rows, taken, grid);
		if (!area) area = clampArea(stored, grid);
		areas[p.id] = area;
		for (const k of areaCells(area)) taken.add(k);
	}
	return { areas, blocked: [...taken] };
}

/**
 * The fields that put a placement at the given cells: the cells as stored,
 * and the free position set to their pixel box.
 */
export function cellPlacementFields(a: CellArea, grid: DesktopGrid, areaWidth: number, areaHeight: number, remPx: number): Pick<WidgetPlacement, 'arrange' | 'cell' | 'anchor' | 'dx' | 'dy' | 'width' | 'height'> {
	const r = cellAreaRect(a, remPx);
	const rounded = { x: Math.round(r.x), y: Math.round(r.y), width: Math.round(r.width), height: Math.round(r.height) };
	return {
		arrange: 'cell',
		cell: anchorCellArea(a, grid),
		...anchorRect(rounded, areaWidth, areaHeight),
		width: rounded.width,
		height: rounded.height,
	};
}

function parseCell(raw: unknown): WidgetCell | null {
	if (!raw || typeof raw !== 'object') return null;
	const { anchor, col, row, cols, rows } = raw as Record<string, unknown>;
	if (!ANCHORS.includes(anchor as WidgetAnchor)) return null;
	const index = (n: unknown) => Number.isInteger(n) && (n as number) >= 0 && (n as number) <= MAX_CELL_INDEX;
	const count = (n: unknown) => Number.isInteger(n) && (n as number) >= 1 && (n as number) <= MAX_WIDGET_CELLS;
	if (!index(col) || !index(row) || !count(cols) || !count(rows)) return null;
	return { anchor: anchor as WidgetAnchor, col: col as number, row: row as number, cols: cols as number, rows: rows as number };
}

// -----------------------------------------------------------------------------
// Stored form
// -----------------------------------------------------------------------------

/** Placements read from the stored JSON; malformed entries are dropped. */
export function parsePlacements(raw: unknown): WidgetPlacement[] {
	if (typeof raw !== 'string' || !raw) return [];
	let list: unknown;
	try {
		list = JSON.parse(raw);
	} catch {
		return [];
	}
	if (!Array.isArray(list)) return [];
	const seen = new Set<string>();
	const out: WidgetPlacement[] = [];
	for (const p of list) {
		if (!p || typeof p !== 'object') continue;
		const { id, appId, widget, layer, anchor, dx, dy, width, height, arrange } = p as Record<string, unknown>;
		if (typeof id !== 'string' || !id || seen.has(id)) continue;
		if (typeof appId !== 'string' || typeof widget !== 'string') continue;
		if (![dx, dy, width, height].every((n) => typeof n === 'number' && Number.isFinite(n))) continue;
		seen.add(id);
		// A cell placement whose cells are unusable falls back to its free position.
		const cell = arrange === 'cell' ? parseCell((p as Record<string, unknown>).cell) : null;
		out.push({
			id,
			appId,
			widget,
			layer: layer === 'pinned' ? 'pinned' : 'desktop',
			anchor: ANCHORS.includes(anchor as WidgetAnchor) ? anchor as WidgetAnchor : 'top-left',
			dx: Math.max(0, dx as number),
			dy: Math.max(0, dy as number),
			width: Math.max(1, width as number),
			height: Math.max(1, height as number),
			arrange: cell ? 'cell' : 'free',
			...(cell ? { cell } : {}),
		});
		if (out.length >= MAX_WIDGET_PLACEMENTS) break;
	}
	return out;
}

/**
 * Placements as stored: plain objects with the known fields only. A free
 * placement is stored as before cells existed; `arrange` and `cell` are
 * written only for a cell placement.
 */
export function serializePlacements(list: WidgetPlacement[]): string {
	return JSON.stringify(list.map((p) => {
		const out: Record<string, unknown> = {
			id: p.id,
			appId: p.appId,
			widget: p.widget,
			layer: p.layer,
			anchor: p.anchor,
			dx: p.dx,
			dy: p.dy,
			width: p.width,
			height: p.height,
		};
		if (p.arrange === 'cell' && p.cell) {
			const c = p.cell;
			out.arrange = 'cell';
			out.cell = { anchor: c.anchor, col: c.col, row: c.row, cols: c.cols, rows: c.rows };
		}
		return out;
	}));
}

export class WidgetStore {
	#api: any;
	#userId: string;
	#timer: ReturnType<typeof setTimeout> | null = null;
	#pending: string | null = null;
	#inFlight = 0;
	#lastWritten: string | null = null;

	/** @param api WebtopAPI */
	constructor(api: any, userId: string) {
		this.#api = api;
		this.#userId = userId;
	}

	/** Whether a save is waiting or on its way, so an incoming change may be stale. */
	get busy(): boolean {
		return this.#pending !== null || this.#inFlight > 0;
	}

	/** Whether the stored value is the one this store last wrote (its own echo). */
	isOwnWrite(raw: unknown): boolean {
		return typeof raw === 'string' && raw === this.#lastWritten;
	}

	async load(): Promise<WidgetPlacement[]> {
		try {
			const node = await this.#api.systemContent.getNode(`/home/users/${this.#userId}/preferences/${CATEGORY}`);
			const prop = (node?.properties || []).find((p: any) => p.name === PROPERTY);
			const raw = prop?.propertyValue?.value;
			this.#lastWritten = typeof raw === 'string' ? raw : null;
			return parsePlacements(raw);
		} catch {
			return [];
		}
	}

	/** Save after a short pause; a newer call replaces a waiting one. */
	save(list: WidgetPlacement[]): void {
		this.#pending = serializePlacements(list);
		if (this.#timer) clearTimeout(this.#timer);
		this.#timer = setTimeout(() => {
			this.#timer = null;
			this.flush();
		}, SAVE_DELAY_MS);
	}

	async flush(): Promise<void> {
		if (this.#timer) {
			clearTimeout(this.#timer);
			this.#timer = null;
		}
		const value = this.#pending;
		if (value === null) return;
		this.#pending = null;
		this.#inFlight++;
		try {
			this.#lastWritten = value;
			await this.#api.idp.updatePreferences({
				username: this.#userId,
				category: CATEGORY,
				data: { [PROPERTY]: value },
			});
		} catch (e) {
			console.warn('[Webtop] Failed to save widget placements:', e);
		} finally {
			this.#inFlight--;
		}
	}
}
