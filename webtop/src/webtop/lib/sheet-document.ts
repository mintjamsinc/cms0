// The sheet document: what a spreadsheet file holds and how it is stored.
//
// A sheet file (application/vnd.mintjams.cms.sheet+json, saved with a .sheet
// extension) is JSON in a small envelope:
//
//   { version: 1, type: 'univer', workbook, display }
//
// `workbook` is the snapshot of the spreadsheet library the Sheet app is
// built on, as that library saves it: the sheets, their cells (a formula in
// `f` beside its last result in `v`), the looks, the merges, the sizes.
// `type` names that library, so a file written by another one can be told
// apart.
//
// `display` is what the cells looked like when the file was saved, for the
// cells whose text is not simply their value: a date kept as a serial
// number, an amount shown with a currency sign. It is keyed sheet id → row →
// column, and holds text only. It is a cache: everything in it can be made
// again from `workbook`, and a reader that shows a sheet without the
// spreadsheet library (a table in a memo, a printout) reads it instead of
// formatting the values itself.
//
// This module does not import the spreadsheet library: only the Sheet app
// does. What reads a sheet elsewhere reads this envelope.

export const SHEET_MIME = 'application/vnd.mintjams.cms.sheet+json';
export const SHEET_EXTENSION = 'sheet';
export const SHEET_FORMAT_VERSION = 1;
export const SHEET_TYPE = 'univer';

/** The text shown in the cells whose text is not their value: sheet id → row → column. */
export type SheetDisplay = Record<string, Record<number, Record<number, string>>>;

export interface SheetDocument {
	version: number;
	type: string;
	/** The spreadsheet library's snapshot; an empty object is a new, empty workbook. */
	workbook: Record<string, any>;
	display?: SheetDisplay;
}

/** A sheet file's content that cannot be read as a sheet. */
export class SheetFormatError extends Error {
	constructor(readonly reason: 'json' | 'envelope' | 'type' | 'version') {
		super(`Not a sheet document (${reason}).`);
		this.name = 'SheetFormatError';
	}
}

/** What "New File" writes: a workbook with nothing in it (ASCII). */
export const EMPTY_SHEET_CONTENT = JSON.stringify({ version: SHEET_FORMAT_VERSION, type: SHEET_TYPE, workbook: {} });

/** Reads a sheet file's content. An empty file is a new, empty workbook. */
export function parseSheetDocument(content: string): SheetDocument {
	if (!content || !content.trim()) {
		return { version: SHEET_FORMAT_VERSION, type: SHEET_TYPE, workbook: {} };
	}
	let parsed: any;
	try {
		parsed = JSON.parse(content);
	} catch {
		throw new SheetFormatError('json');
	}
	if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new SheetFormatError('envelope');
	if (parsed.type !== SHEET_TYPE) throw new SheetFormatError('type');
	if (typeof parsed.version !== 'number' || parsed.version < 1 || parsed.version > SHEET_FORMAT_VERSION) throw new SheetFormatError('version');
	const workbook = parsed.workbook;
	if (!workbook || typeof workbook !== 'object' || Array.isArray(workbook)) throw new SheetFormatError('envelope');
	const display = parsed.display && typeof parsed.display === 'object' && !Array.isArray(parsed.display) ? parsed.display as SheetDisplay : undefined;
	return { version: parsed.version, type: parsed.type, workbook, display };
}

/** The content of a sheet file for a workbook snapshot and the text of its cells. */
export function serializeSheetDocument(workbook: Record<string, any>, display?: SheetDisplay): string {
	const document: SheetDocument = { version: SHEET_FORMAT_VERSION, type: SHEET_TYPE, workbook };
	if (display && Object.keys(display).length > 0) document.display = display;
	return JSON.stringify(document);
}
