// Named commands of the Webtop's rich-text editors (wt-memo.esm.js,
// wt-markdown.esm.js), for a page that draws its own toolbar.
//
// The editors are made with Tiptap, but Tiptap stays inside them: a page
// never gets the Tiptap editor, so it does not depend on the editor's
// library or its version. What a toolbar needs goes through the handle by
// name instead:
//
//     handle.run('bold');                          // toggles bold at the selection
//     handle.run('heading', { level: 2 });
//     handle.run('link', { href: 'https://…' });   // href '' or null removes the link
//     handle.isActive('heading', { level: 2 });    // for the button's pressed state
//     handle.can('undo');                          // for the button's disabled state
//     handle.attributes('link').href;              // the link at the selection
//
// A command the editor does not have (a task list in the Markdown editor,
// say) does nothing: run() and can() answer false, isActive() false.

import type { ChainedCommands, Editor } from '@tiptap/core';

/** A document of the editor as JSON: nodes with a type, attributes, children, marks and text. */
export interface RichTextJSON {
	type?: string;
	attrs?: Record<string, unknown>;
	content?: RichTextJSON[];
	marks?: Array<{ type: string; attrs?: Record<string, unknown> }>;
	text?: string;
}

/** What run() and can() take. */
export type EditorCommand =
	| 'bold' | 'italic' | 'underline' | 'strike' | 'code'
	| 'link'            // { href }: sets the link at the selection; '' or null removes it
	| 'color'           // { color }: the text colour; null removes it
	| 'highlight'       // { color }: the highlight colour; null removes it
	| 'paragraph'
	| 'heading'         // { level: 1 | 2 | 3 ... }
	| 'bulletList' | 'orderedList' | 'taskList' | 'blockquote' | 'codeBlock'
	| 'textAlign'       // { align: 'left' | 'center' | 'right' | 'justify' }
	| 'table'           // { rows, cols, header }: inserts a table (3 x 3 with a header row by default)
	| 'addColumn' | 'addRow' | 'deleteColumn' | 'deleteRow' | 'headerRow' | 'deleteTable'
	| 'horizontalRule'
	| 'pageBreak'
	| 'image'           // { src, alt }: puts a picture at the caret
	| 'undo' | 'redo';

/** What isActive() and attributes() take. */
export type EditorFormat =
	| 'bold' | 'italic' | 'underline' | 'strike' | 'code' | 'link' | 'color' | 'highlight'
	| 'paragraph' | 'heading' | 'bulletList' | 'orderedList' | 'taskList' | 'blockquote' | 'codeBlock'
	| 'textAlign' | 'table' | 'image';

export interface EditorCommands {
	/** Runs a command at the selection; false when it could not be done. */
	run(command: EditorCommand, args?: Record<string, unknown>): boolean;
	/** Whether the command could be done now. */
	can(command: EditorCommand, args?: Record<string, unknown>): boolean;
	/** Whether the selection has the format (with these attributes, when given). */
	isActive(format: EditorFormat, attrs?: Record<string, unknown>): boolean;
	/** The attributes of the format at the selection ({ href } of a link, { level } of a heading, { color } ...). */
	attributes(format: EditorFormat): Record<string, unknown>;
}

type Args = Record<string, unknown>;
type Step = [tiptapCommand: string, apply: (chain: any, args: Args) => ChainedCommands];

const STEPS: Record<EditorCommand, Step> = {
	bold: ['toggleBold', (c) => c.toggleBold()],
	italic: ['toggleItalic', (c) => c.toggleItalic()],
	underline: ['toggleUnderline', (c) => c.toggleUnderline()],
	strike: ['toggleStrike', (c) => c.toggleStrike()],
	code: ['toggleCode', (c) => c.toggleCode()],
	link: ['setLink', (c, a) => (a.href ? c.extendMarkRange('link').setLink({ href: String(a.href) }) : c.extendMarkRange('link').unsetLink())],
	color: ['setColor', (c, a) => (a.color ? c.setColor(String(a.color)) : c.unsetColor())],
	highlight: ['setHighlight', (c, a) => (a.color ? c.setHighlight({ color: String(a.color) }) : c.unsetHighlight())],
	paragraph: ['setParagraph', (c) => c.setParagraph()],
	heading: ['toggleHeading', (c, a) => c.toggleHeading({ level: Number(a.level) || 1 })],
	bulletList: ['toggleBulletList', (c) => c.toggleBulletList()],
	orderedList: ['toggleOrderedList', (c) => c.toggleOrderedList()],
	taskList: ['toggleTaskList', (c) => c.toggleTaskList()],
	blockquote: ['toggleBlockquote', (c) => c.toggleBlockquote()],
	codeBlock: ['toggleCodeBlock', (c) => c.toggleCodeBlock()],
	textAlign: ['setTextAlign', (c, a) => c.setTextAlign(String(a.align || 'left'))],
	table: ['insertTable', (c, a) => c.insertTable({ rows: Number(a.rows) || 3, cols: Number(a.cols) || 3, withHeaderRow: a.header !== false })],
	addColumn: ['addColumnAfter', (c) => c.addColumnAfter()],
	addRow: ['addRowAfter', (c) => c.addRowAfter()],
	deleteColumn: ['deleteColumn', (c) => c.deleteColumn()],
	deleteRow: ['deleteRow', (c) => c.deleteRow()],
	headerRow: ['toggleHeaderRow', (c) => c.toggleHeaderRow()],
	deleteTable: ['deleteTable', (c) => c.deleteTable()],
	horizontalRule: ['setHorizontalRule', (c) => c.setHorizontalRule()],
	pageBreak: ['setPageBreak', (c) => c.setPageBreak()],
	image: ['setImage', (c, a) => c.insertContent({ type: 'image', attrs: { src: String(a.src || ''), alt: a.alt ? String(a.alt) : null } })],
	undo: ['undo', (c) => c.undo()],
	redo: ['redo', (c) => c.redo()],
};

// The mark or node a format is read from, where its name differs.
const FORMAT_NAMES: Partial<Record<EditorFormat, string>> = { color: 'textStyle' };

/** The named commands of an editor, for its handle. */
export function editorCommands(editor: Editor): EditorCommands {
	const has = (command: EditorCommand) => typeof (editor.commands as unknown as Record<string, unknown>)[STEPS[command]?.[0]] === 'function';
	return {
		run(command, args = {}) {
			if (!has(command) || !editor.isEditable) return false;
			return STEPS[command][1](editor.chain().focus(), args).run();
		},
		can(command, args = {}) {
			if (!has(command) || !editor.isEditable) return false;
			return STEPS[command][1](editor.can().chain().focus(), args).run();
		},
		isActive(format, attrs) {
			if (format === 'textAlign') return attrs?.align ? editor.isActive({ textAlign: attrs.align }) : false;
			return editor.isActive(FORMAT_NAMES[format] || format, attrs || {});
		},
		attributes(format) {
			if (format === 'textAlign') {
				const { textAlign } = { ...editor.getAttributes('paragraph'), ...editor.getAttributes('heading') };
				return { align: textAlign ?? null };
			}
			return { ...editor.getAttributes(FORMAT_NAMES[format] || format) };
		},
	};
}
