/**
 * File types offered by "New File".
 *
 * Shared by Content Browser and the desktop's empty-area menu so both create
 * the same kinds of file with the same starting content.
 *
 * `id`        — value of the type selector.
 * `label`     — English fallback; localized via `<prefix>.<labelKey>` at the
 *               call site.
 * `extension` — appended to the entered name unless it already ends with it.
 * `content`   — initial file content (ASCII); the file starts empty without it.
 */
import { EMPTY_SHEET_CONTENT, SHEET_EXTENSION, SHEET_MIME } from './sheet-document.js';

export interface NewFileType {
	id: string;
	label: string;
	labelKey: string;
	extension: string;
	mimeType: string;
	content?: string;
}

export const NEW_FILE_TYPES: NewFileType[] = [
	{ id: 'text', label: 'Text Document', labelKey: 'text', extension: '.txt', mimeType: 'text/plain' },
	{ id: 'html', label: 'HTML Document', labelKey: 'html', extension: '.html', mimeType: 'text/html' },
	{ id: 'css', label: 'CSS Stylesheet', labelKey: 'css', extension: '.css', mimeType: 'text/css' },
	{ id: 'javascript', label: 'JavaScript', labelKey: 'javascript', extension: '.js', mimeType: 'application/javascript' },
	{ id: 'json', label: 'JSON', labelKey: 'json', extension: '.json', mimeType: 'application/json' },
	{ id: 'xml', label: 'XML Document', labelKey: 'xml', extension: '.xml', mimeType: 'application/xml' },
	{ id: 'markdown', label: 'Markdown', labelKey: 'markdown', extension: '.md', mimeType: 'text/markdown' },
	{ id: 'csv', label: 'CSV', labelKey: 'csv', extension: '.csv', mimeType: 'text/csv' },
	{ id: 'yml', label: 'YAML Document', labelKey: 'yml', extension: '.yml', mimeType: 'application/yaml' },
	{ id: 'bpmn', label: 'BPMN Document', labelKey: 'bpmn', extension: '.bpmn', mimeType: 'application/bpmn+xml' },
	{ id: 'eip.xml', label: 'EIP/Route Document', labelKey: 'eipxml', extension: '.eip.xml', mimeType: 'application/vnd.webtop.eip+xml' },
	// Starts as the empty document the Memo app writes for a new memo.
	{ id: 'memo', label: 'Memo', labelKey: 'memo', extension: '.memo', mimeType: 'application/vnd.mintjams.cms.memo+json',
		content: JSON.stringify({ version: 1, type: 'tiptap', doc: { type: 'doc', content: [{ type: 'paragraph' }] } }) },
	// Starts as the empty workbook the Sheet app opens as a new sheet.
	{ id: 'sheet', label: 'Sheet', labelKey: 'sheet', extension: '.' + SHEET_EXTENSION, mimeType: SHEET_MIME,
		content: EMPTY_SHEET_CONTENT },
];

/**
 * The type of a file as the Webtop knows it. A cloud storage works out a
 * file's type from its name and reports the ones it does not know (a .memo,
 * a .sheet) as plain bytes, which no app opens; for such a file the name
 * decides, by the extensions of the types above. A type the storage does
 * report is kept.
 */
export function mimeTypeByName(name: string, reported: string | null | undefined): string {
	if (reported && reported !== 'application/octet-stream') return reported;
	const lower = (name || '').toLowerCase();
	// The longest extension first: .eip.xml before .xml.
	const type = [...NEW_FILE_TYPES]
		.sort((a, b) => b.extension.length - a.extension.length)
		.find((t) => lower.endsWith(t.extension));
	return type ? type.mimeType : (reported || 'application/octet-stream');
}

/** The entered name with the type's extension appended unless already present. */
export function withExtension(name: string, type: NewFileType): string {
	return name.toLowerCase().endsWith(type.extension.toLowerCase()) ? name : name + type.extension;
}
