// A sheet as an HTML table.
//
// Builds a <table> from a sheet document (lib/sheet-document.ts) without the
// spreadsheet library: what a memo shows of a sheet, and what is printed.
// The Sheet app draws its cells on a canvas, which a browser's print leaves
// out; a table is laid out and paginated like any other content.
//
// The table shows a range of one sheet: the values (the text kept in the
// document's `display` where a cell has one, the value otherwise), the looks
// (bold, italic, underline, strike, size, colours, alignment, wrapping,
// borders), the merged cells, the column widths and the row heights. A
// formula shows its last saved result; nothing is calculated here.
//
// Every look is an inline style, so the table needs no stylesheet, and the
// styles a page has for its own tables (a border and a padding on every
// cell, say) are set back where they would show. Three things are left to
// the page through custom properties:
//
//   --wt-sheet-gridline   the colour of the faint lines between cells that
//                         have no border of their own (set it to
//                         `transparent` to leave them out, in print say)
//   --wt-sheet-width      on the table: its width on screen, for a print
//                         stylesheet that keeps the table that wide unless
//                         the page is narrower
//   --wt-sheet-print-width on each <col>: the column's share of the table's
//                         width, for a print stylesheet that sets the
//                         table's width itself
//
// A cell with a background colour always gets a text colour too (its own,
// or black or white by contrast), so a light cell stays readable on a dark
// page. A cell without a background takes the page's text colour unless it
// has one of its own; a near-black one counts as none, because the
// spreadsheet library writes its default ink into every cell that is typed
// in, and that ink would not show on a dark page.

import type { SheetDocument } from './sheet-document.js';

export interface SheetTableOptions {
	/** The sheet to show, by name or id; the first sheet when left out or not found by neither. */
	sheet?: string;
	/** The cells to show, as `A1:F20` (or one cell, `B2`); what the sheet uses when left out. */
	range?: string;
	/** The most rows shown; the rest are counted in `omittedRows`. */
	maxRows?: number;
	/** The most columns shown; the rest are counted in `omittedColumns`. */
	maxColumns?: number;
	/** Faint lines between the cells without borders, as on the sheet's screen. Default: as the sheet has them set. */
	gridlines?: boolean;
}

export interface SheetRange {
	startRow: number;
	endRow: number;
	startColumn: number;
	endColumn: number;
}

export interface SheetTable {
	/** The table; null when the document has no such sheet or the sheet has nothing to show. */
	element: HTMLTableElement | null;
	sheetId: string;
	sheetName: string;
	/** The cells shown, after the limits; null with a null element. */
	range: SheetRange | null;
	/** Rows of the range left out by `maxRows`. */
	omittedRows: number;
	/** Columns of the range left out by `maxColumns`. */
	omittedColumns: number;
}

/** The names of a document's sheets in the order of their tabs, hidden sheets left out. */
export function sheetNames(document: SheetDocument): { id: string; name: string }[] {
	const workbook = document.workbook || {};
	const sheets = workbook.sheets || {};
	const order: string[] = Array.isArray(workbook.sheetOrder) ? workbook.sheetOrder : Object.keys(sheets);
	return order.filter((id) => sheets[id] && sheets[id].hidden !== 1).map((id) => ({ id, name: String(sheets[id].name || id) }));
}

const DEFAULT_MAX_ROWS = 500;
const DEFAULT_MAX_COLUMNS = 50;
const DEFAULT_COLUMN_WIDTH = 88;
const DEFAULT_ROW_HEIGHT = 24;
const GRIDLINE = '1px solid var(--wt-sheet-gridline, rgba(128, 128, 128, 0.28))';

// The spreadsheet library's enums, as they are stored.
const ALIGN: Record<number, string> = { 1: 'left', 2: 'center', 3: 'right', 4: 'justify' };
const VALIGN: Record<number, string> = { 1: 'top', 2: 'middle', 3: 'bottom' };
const WRAP = 3;
const CELL_NUMBER = 2;
const CELL_BOOLEAN = 3;
/** The name the workbook's resources keep the sheets' filters under. */
const FILTER_RESOURCE = 'SHEET_FILTER_PLUGIN';
/** Border style → CSS width and style. Anything else is drawn as a thin solid line. */
const BORDER: Record<number, string> = {
	1: '1px solid', 2: '1px dotted', 3: '1px dotted', 4: '1px dashed', 5: '1px dashed', 6: '1px dashed',
	7: '3px double', 8: '2px solid', 9: '2px dashed', 10: '2px dashed', 11: '2px dashed', 12: '2px dashed', 13: '3px solid',
};

/** `A1:F20`, `B2`, `$A$1:$C$3` → a range; null when it is not one. */
export function parseSheetRange(text: string | null | undefined): SheetRange | null {
	const m = /^\s*\$?([A-Za-z]{1,3})\$?(\d{1,7})(?:\s*:\s*\$?([A-Za-z]{1,3})\$?(\d{1,7}))?\s*$/.exec(text || '');
	if (!m) return null;
	const column = (letters: string) => letters.toUpperCase().split('').reduce((n, ch) => n * 26 + (ch.charCodeAt(0) - 64), 0) - 1;
	const r1 = Number(m[2]) - 1;
	const c1 = column(m[1]);
	const r2 = m[4] ? Number(m[4]) - 1 : r1;
	const c2 = m[3] ? column(m[3]) : c1;
	if (r1 < 0 || r2 < 0) return null;
	return { startRow: Math.min(r1, r2), endRow: Math.max(r1, r2), startColumn: Math.min(c1, c2), endColumn: Math.max(c1, c2) };
}

/** A range as `A1:F20`. */
export function formatSheetRange(range: SheetRange): string {
	const column = (index: number) => {
		let s = '';
		for (let n = index + 1; n > 0; n = Math.floor((n - 1) / 26)) s = String.fromCharCode(65 + ((n - 1) % 26)) + s;
		return s;
	};
	const a = column(range.startColumn) + (range.startRow + 1);
	const b = column(range.endColumn) + (range.endRow + 1);
	return a === b ? a : `${a}:${b}`;
}

type Style = Record<string, any>;

function styleOf(styles: Record<string, Style>, s: unknown): Style | null {
	if (!s) return null;
	if (typeof s === 'string') return styles[s] || null;
	return typeof s === 'object' ? s as Style : null;
}

function hasText(cell: any): boolean {
	if (!cell) return false;
	if (cell.f || cell.si || cell.p) return true;
	return cell.v !== undefined && cell.v !== null && cell.v !== '';
}

/** Whether a look is something to see in a cell that has no text. */
function isVisibleLook(style: Style | null): boolean {
	return !!style && (!!style.bg?.rgb || !!(style.bd && Object.values(style.bd).some((b: any) => b && b.s)));
}

/**
 * The rows a filter of the sheet leaves out. The spreadsheet library keeps a
 * sheet's filter beside the sheets, as a resource of the workbook, and the
 * rows it hides with it; they are not marked hidden in the sheet itself.
 */
function filteredOutRows(workbook: Record<string, any>, sheetId: string): Set<number> {
	const rows = new Set<number>();
	const resources: any[] = Array.isArray(workbook.resources) ? workbook.resources : [];
	const resource = resources.find((r) => r && r.name === FILTER_RESOURCE);
	if (!resource || typeof resource.data !== 'string' || !resource.data) return rows;
	try {
		const out = JSON.parse(resource.data)?.[sheetId]?.cachedFilteredOut;
		if (Array.isArray(out)) for (const r of out) if (Number.isInteger(r)) rows.add(r);
	} catch {
		// Not a filter this reader knows: every row shows.
	}
	return rows;
}

/** The cells a sheet uses: those with text or a visible look, and the merges; null for an empty sheet. */
function usedRange(sheet: any, styles: Record<string, Style>): SheetRange | null {
	let range: SheetRange | null = null;
	const include = (r1: number, c1: number, r2 = r1, c2 = c1) => {
		if (!range) range = { startRow: r1, endRow: r2, startColumn: c1, endColumn: c2 };
		else {
			range.startRow = Math.min(range.startRow, r1); range.endRow = Math.max(range.endRow, r2);
			range.startColumn = Math.min(range.startColumn, c1); range.endColumn = Math.max(range.endColumn, c2);
		}
	};
	const cellData = sheet.cellData || {};
	for (const r of Object.keys(cellData)) {
		const row = cellData[r] || {};
		for (const c of Object.keys(row)) {
			const cell = row[c];
			if (hasText(cell) || isVisibleLook(styleOf(styles, cell?.s))) include(Number(r), Number(c));
		}
	}
	for (const m of sheet.mergeData || []) {
		if (range && m.startRow <= (range as SheetRange).endRow && m.startColumn <= (range as SheetRange).endColumn) {
			include(m.startRow, m.startColumn, m.endRow, m.endColumn);
		}
	}
	return range;
}

/** The text of a cell that has no entry in `display`. */
function plainText(cell: any): string {
	if (!cell) return '';
	if (cell.p?.body?.dataStream) return String(cell.p.body.dataStream).replace(/\r\n$/, '').replace(/\r/g, '\n');
	const v = cell.v;
	if (v === undefined || v === null) return '';
	if (cell.t === CELL_BOOLEAN || typeof v === 'boolean') return (v === true || v === 1 || v === '1' || v === 'TRUE') ? 'TRUE' : 'FALSE';
	return String(v);
}

function isNumberCell(cell: any): boolean {
	if (!cell) return false;
	if (cell.t === CELL_NUMBER) return true;
	return cell.t === undefined && typeof cell.v === 'number';
}

/** A colour as the document stores it (`#rrggbb`, `rgb(…)`), or '' when it is not one a style may carry. */
function cssColor(rgb: unknown): string {
	const s = typeof rgb === 'string' ? rgb.trim() : '';
	return /^#[0-9a-fA-F]{3,8}$/.test(s) || /^rgba?\([\d\s.,%]+\)$/.test(s) ? s : '';
}

/** Black or white, whichever reads on the background. */
function contrastOf(background: string): string {
	const [r, g, b] = channels(background) || [255, 255, 255];
	return (0.299 * r + 0.587 * g + 0.114 * b) / 255 > 0.55 ? '#000000' : '#ffffff';
}

function channels(color: string): [number, number, number] | null {
	const hex = /^#([0-9a-fA-F]{3,8})$/.exec(color);
	if (hex) {
		const h = hex[1].length <= 4 ? hex[1].split('').map((ch) => ch + ch).join('') : hex[1];
		return [parseInt(h.slice(0, 2), 16), parseInt(h.slice(2, 4), 16), parseInt(h.slice(4, 6), 16)];
	}
	const parts = color.match(/[\d.]+/g);
	return parts && parts.length >= 3 ? [Number(parts[0]), Number(parts[1]), Number(parts[2])] : null;
}

/** Whether a text colour is the ordinary dark ink rather than a colour someone chose to stand out. */
function isInk(color: string): boolean {
	const rgb = channels(color);
	return !!rgb && Math.max(...rgb) <= 0x40;
}

function borderCss(border: any): string {
	if (!border || !border.s) return '';
	return `${BORDER[border.s] || '1px solid'} ${cssColor(border.cl?.rgb) || 'currentColor'}`;
}

/**
 * Builds the table of a sheet document. `owner` is the document the
 * elements are made in (the page's, by default).
 */
export function buildSheetTable(document: SheetDocument, options: SheetTableOptions = {}, owner: Document = globalThis.document): SheetTable {
	const workbook = document.workbook || {};
	const sheets: Record<string, any> = workbook.sheets || {};
	const styles: Record<string, Style> = workbook.styles || {};
	const names = sheetNames(document);
	const wanted = options.sheet || '';
	const picked = names.find((s) => s.name === wanted) || names.find((s) => s.id === wanted) || names[0];
	const empty = (id = '', name = ''): SheetTable => ({ element: null, sheetId: id, sheetName: name, range: null, omittedRows: 0, omittedColumns: 0 });
	if (!picked) return empty();
	const sheet = sheets[picked.id];
	const full = parseSheetRange(options.range) || usedRange(sheet, styles);
	if (!full) return empty(picked.id, picked.name);

	const cellData: Record<string, Record<string, any>> = sheet.cellData || {};
	const rowData: Record<string, any> = sheet.rowData || {};
	const columnData: Record<string, any> = sheet.columnData || {};
	const display = document.display?.[picked.id] || {};
	const defaultWidth = Number(sheet.defaultColumnWidth) || DEFAULT_COLUMN_WIDTH;
	const defaultHeight = Number(sheet.defaultRowHeight) || DEFAULT_ROW_HEIGHT;
	const gridlines = options.gridlines ?? (sheet.showGridlines !== 0);

	// The rows and columns shown: hidden ones and the rows a filter leaves
	// out are not, then the limits apply.
	const filtered = filteredOutRows(workbook, picked.id);
	const allRows: number[] = [];
	for (let r = full.startRow; r <= full.endRow; r++) if (rowData[r]?.hd !== 1 && !filtered.has(r)) allRows.push(r);
	const allColumns: number[] = [];
	for (let c = full.startColumn; c <= full.endColumn; c++) if (columnData[c]?.hd !== 1) allColumns.push(c);
	const rows = allRows.slice(0, Math.max(1, options.maxRows ?? DEFAULT_MAX_ROWS));
	const columns = allColumns.slice(0, Math.max(1, options.maxColumns ?? DEFAULT_MAX_COLUMNS));
	if (rows.length === 0 || columns.length === 0) return empty(picked.id, picked.name);
	const shown: SheetRange = { startRow: rows[0], endRow: rows[rows.length - 1], startColumn: columns[0], endColumn: columns[columns.length - 1] };
	const columnIndex = new Map(columns.map((c, i) => [c, i] as [number, number]));
	// Whether the table reaches the last column the sheet uses.
	const wholeWidth = !parseSheetRange(options.range) && columns.length === allColumns.length;

	// Merges, clipped to what is shown: the first shown cell of a merge
	// carries the spans, the others are not drawn. The text and the look of
	// a merge are its top-left cell's.
	const spans = new Map<string, { rowSpan: number; colSpan: number; source: [number, number]; end: [number, number] }>();
	const covered = new Set<string>();
	for (const m of (sheet.mergeData || []) as SheetRange[]) {
		const mr = rows.filter((r) => r >= m.startRow && r <= m.endRow);
		const mc = columns.filter((c) => c >= m.startColumn && c <= m.endColumn);
		if (mr.length === 0 || mc.length === 0) continue;
		spans.set(`${mr[0]}:${mc[0]}`, { rowSpan: mr.length, colSpan: mc.length, source: [m.startRow, m.startColumn], end: [m.endRow, m.endColumn] });
		for (const r of mr) for (const c of mc) if (r !== mr[0] || c !== mc[0]) covered.add(`${r}:${c}`);
	}

	const widths = columns.map((c) => Number(columnData[c]?.w) || defaultWidth);
	const total = widths.reduce((sum, w) => sum + w, 0);

	const table = owner.createElement('table');
	table.className = 'wt-sheet-table';
	table.dataset.sheet = picked.name;
	table.dataset.range = formatSheetRange(shown);
	table.style.cssText = `border-collapse: collapse; table-layout: fixed; width: ${total}px; max-width: none; margin: 0; overflow: visible;`;
	table.style.setProperty('--wt-sheet-width', `${total}px`);
	const colgroup = owner.createElement('colgroup');
	for (const w of widths) {
		const col = owner.createElement('col');
		col.style.width = `${w}px`;
		col.style.setProperty('--wt-sheet-print-width', (w / total * 100).toFixed(3) + '%');
		colgroup.appendChild(col);
	}
	table.appendChild(colgroup);

	const body = owner.createElement('tbody');
	for (const r of rows) {
		const tr = owner.createElement('tr');
		const height = Number(rowData[r]?.h) || defaultHeight;
		tr.style.height = `${height}px`;
		for (const c of columns) {
			const key = `${r}:${c}`;
			if (covered.has(key)) continue;
			const span = spans.get(key);
			const [sr, sc] = span ? span.source : [r, c];
			const cell = cellData[sr]?.[sc];
			const td = owner.createElement('td');
			if (span) {
				if (span.rowSpan > 1) td.rowSpan = span.rowSpan;
				if (span.colSpan > 1) td.colSpan = span.colSpan;
			}
			const text = display[sr]?.[sc] ?? plainText(cell);

			// A cell's look over its row's over its column's.
			const style: Style = { ...(styleOf(styles, columnData[sc]?.s) || {}), ...(styleOf(styles, rowData[sr]?.s) || {}), ...(styleOf(styles, cell?.s) || {}) };
			const css: string[] = ['padding: 0 2px', 'box-sizing: border-box', 'line-height: 1.25', 'min-width: 0', 'font-weight: normal',
				'background-color: transparent', `border: ${gridlines ? GRIDLINE : '0'}`];
			const wrap = style.tb === WRAP;
			css.push(wrap ? 'white-space: pre-wrap; overflow-wrap: anywhere' : 'white-space: pre');
			const align = ALIGN[style.ht] || (isNumberCell(cell) ? 'right' : (cell?.t === CELL_BOOLEAN ? 'center' : 'left'));
			css.push(`text-align: ${align}`);
			css.push(`vertical-align: ${VALIGN[style.vt] || 'bottom'}`);
			// Text that does not fit runs over the empty cells to its right, as on
			// the sheet, up to the next cell with text; aligned otherwise, it is
			// cut at its own cell. The run is a share of the cell's width, so it
			// holds when print changes the widths. Where nothing stops it before
			// the last column, it ends at the table's edge when the table shows
			// a part of the sheet (a given range, a limit), and runs on past the
			// edge when the table shows all the sheet uses: there the edge is
			// only where the cells with something in them end.
			let run = 0;
			let open = false;
			if (!wrap && align === 'left' && text !== '') {
				const first = columnIndex.get(c)!;
				const own = span ? span.colSpan : 1;
				let stopped = false;
				for (let i = first + own; i < columns.length; i++) {
					const k = `${r}:${columns[i]}`;
					if (hasText(cellData[r]?.[columns[i]]) || covered.has(k) || spans.has(k)) { stopped = true; break; }
					run += widths[i];
				}
				open = !stopped && wholeWidth;
				if (run > 0 && !open) {
					const width = widths.slice(first, first + own).reduce((sum, w) => sum + w, 0);
					const inner = owner.createElement('div');
					inner.textContent = text;
					inner.style.cssText = `width: ${((width + run) / width * 100).toFixed(2)}%; overflow: hidden;`;
					td.appendChild(inner);
				}
			}
			if (run === 0 || open) td.textContent = text;
			if (!wrap) css.push(run > 0 || open ? 'overflow: visible' : 'overflow: hidden');
			if (style.bl === 1) css.push('font-weight: bold');
			if (style.it === 1) css.push('font-style: italic');
			const lines = [style.ul?.s === 1 ? 'underline' : '', style.st?.s === 1 ? 'line-through' : ''].filter(Boolean).join(' ');
			if (lines) css.push(`text-decoration: ${lines}`);
			if (Number(style.fs) > 0) css.push(`font-size: ${Number(style.fs)}pt`);
			const background = cssColor(style.bg?.rgb);
			const ink = cssColor(style.cl?.rgb);
			const color = !background && isInk(ink) ? '' : ink;
			if (background) css.push(`background-color: ${background}`);
			if (color || background) css.push(`color: ${color || contrastOf(background)}`);
			// Borders. The far sides of a merge are kept on the cell at its far corner.
			const far = span ? (styleOf(styles, cellData[span.end[0]]?.[span.end[1]]?.s) || {}) : style;
			const bd = style.bd || {};
			const sides: [string, any][] = [['top', bd.t], ['left', bd.l], ['bottom', (far.bd || {}).b ?? bd.b], ['right', (far.bd || {}).r ?? bd.r]];
			for (const [side, border] of sides) {
				const value = borderCss(border);
				if (value) css.push(`border-${side}: ${value}`);
			}
			td.style.cssText = css.join('; ');
			tr.appendChild(td);
		}
		body.appendChild(tr);
	}
	table.appendChild(body);

	return {
		element: table,
		sheetId: picked.id,
		sheetName: picked.name,
		range: shown,
		omittedRows: allRows.length - rows.length,
		omittedColumns: allColumns.length - columns.length,
	};
}
