// Dataset block for the Memo editor.
//
// A dataset is a folder carrying a `.dataset.yml` descriptor (see
// Datasets.java); its direct child files are rows and the descriptor declares
// the typed properties (columns) each row carries. This block embeds one such
// folder in a memo and shows it four ways: a table with editable cells, a
// board whose lanes are the choices of one text column, a calendar placing
// rows on the days of one date column, and a chart aggregating the rows over
// one column (dataset-chart.ts). The rows are read through the search
// index (an XPath statement over the folder), every edit goes to the row's
// properties through setProperties, and the descriptor is rewritten when a
// column is added, changed or removed. The memo itself stores only where the
// dataset lives and how the block shows it (path, view, hidden columns, sort,
// column order and widths, the board's group column, the calendar's date
// column, the chart's kind and columns, full width); the data stays in the
// repository, where every other memo, the Content Browser and the Inspector
// see the same rows.
//
// The block has two faces. In the document it shows the rows, with a header
// (view switch, the view's own controls, the block menu) that appears only
// while the block is active: it is being edited, which its "Edit block" pill
// starts (block-editing.ts). The rows work either way: a cell is edited, a
// row is added or opened without editing the block. While it is active the
// block also hands the host a pane — the dataset's name, path and row count,
// and the column list — which the host shows in the Inspector in place of the
// memo's own details. Both faces are rendered here, so the pane is only ever a
// second view of the same state. A column is added or edited in the host's
// dialog; the block fills it in and writes what comes back.
//
// The block is a Tiptap atom node with a hand-written node view: the editor
// never looks inside it, so the inputs and selects it renders are not part of
// the document and typing in them does not reach ProseMirror.
import { Node as TiptapNode, mergeAttributes } from '@tiptap/core';
import type { Editor } from '@tiptap/core';
import type { Node as PMNode } from '@tiptap/pm/model';
import type { NodeView } from '@tiptap/pm/view';
import type { Node as GNode, Dataset, DatasetProperty, DatasetPropertyType, PropertyInput } from '../../graphql/types.js';
import { isFolderNode } from '../../graphql/types.js';
import { Dates } from '../../utils/dates.js';
import { SWATCH_COLOR_MAP, SWATCH_HIGHLIGHT_COLOR_MAP } from '../../lib/color-palette.js';
import { propertyTypeIcon } from './property-icons.js';
import { resolveChartTheme } from './chart-theme.js';
import { Chart } from 'chart.js';
import type { ChartConfiguration } from 'chart.js';
import {
	CHART_KINDS, CHART_ICONS, AGGREGATES, BUCKETS,
	buildChartModel, buildChartConfig, chartValueLabel, formatChartNumber,
	chartXColumns, chartYColumns, chartSeriesColumns, chartDateColumns, isNumericColumn,
} from './dataset-chart.js';
import type { ChartKind, Aggregate, Bucket, ChartSpec } from './dataset-chart.js';

import { createEditPill, editingEnded, editingStarted, leaveBlock, relabelEditPill, startsEdited, type EditingBlock } from './block-editing.js';

export const DATASET_VIEW_NODE = 'datasetView';
export const DATASET_DESCRIPTOR_NAME = '.dataset.yml';
const DATASET_DESCRIPTOR_MIME = 'application/yaml';
const MEMO_MIME = 'application/vnd.mintjams.cms.memo+json';
const MEMO_EXTENSION = 'memo';
// Dataset templates: the columns of a dataset and a block's view settings,
// saved as a JSON file to start the next dataset from. The shared ones live
// under /etc (a package may ship them there), a user's own under their home.
// A template carries no id: every dataset made from one gets an id of its own.
export const TEMPLATE_SHARED_FOLDER = '/etc/datasets/templates';
const TEMPLATE_EXTENSION = '.json';
const TEMPLATE_MIME = 'application/json';
export function templatePersonalFolder(userId: string): string {
	return `/home/users/${userId}/datasets/templates`;
}
// Rows read per block. A dataset is a working list, not an archive; past this
// the pane says how many rows it left out.
const ROW_LIMIT = 500;
// Types offered for a new column. DOUBLE is left out: a number that may have
// a fraction is a DECIMAL, which keeps the digits as they were typed. A column
// a descriptor declares as DOUBLE still works.
export const COLUMN_TYPES: DatasetPropertyType[] = ['STRING', 'LONG', 'DECIMAL', 'BOOLEAN', 'DATE'];
const NAME_PATTERN = /^[A-Za-z][A-Za-z0-9_]*$/;
// Marks the block's root so the memo's drop handler can hand a dropped folder
// to the block instead of opening it (see handleDropEvent in app.ts).
export const DATASET_DROP_HANDLER = '__datasetDrop';
// Drag payload of a row moved between board lanes or calendar days, and of a
// table column moved to another position. Types of their own, so the memo's
// file-drop handling ignores them.
const ROW_DRAG_TYPE = 'application/x-memo-dataset-row';
const COLUMN_DRAG_TYPE = 'application/x-memo-dataset-column';
const VIEWS = ['table', 'board', 'calendar', 'chart'] as const;
type ViewKind = typeof VIEWS[number];
const VIEW_ICONS: Record<ViewKind, string> = { table: 'bi-table', board: 'bi-kanban', calendar: 'bi-calendar3', chart: 'bi-bar-chart' };
const DEFAULT_CHART_KIND: ChartKind = 'bar';
// The height of a Gantt chart's canvas: a slot per row, the time axis, the
// legend when there is one, and never less than a few rows' worth.
const GANTT_ROW_HEIGHT = 26;
const GANTT_AXIS_HEIGHT = 48;
const GANTT_LEGEND_HEIGHT = 32;
const GANTT_MIN_HEIGHT = 160;
const DEFAULT_BUCKET: Bucket = 'month';
// Table column widths, in pixels. The name column has no descriptor key, so
// its width is stored under a key no column can have (keys start with a
// letter).
const NAME_COLUMN_KEY = '$name';
const DEFAULT_NAME_WIDTH = 200;
const DEFAULT_COLUMN_WIDTH = 160;
const DEFAULT_BOOLEAN_WIDTH = 96;
const MIN_COLUMN_WIDTH = 64;
// Text on a colored chip: the pale swatch tints are light in both themes, so
// the ink is pinned dark, as the memo's highlight marks are.
const CHIP_TEXT_COLOR = '#202124';

// What the block needs from the hosting app. Kept as callbacks so the node
// view, which lives outside the reactive component, never holds a Proxy.
/** How the rename dialog asks for something other than a row's name. */
export interface RenameOptions {
	title: string;
	/** Caption of the field. */
	label: string;
	/** What goes in place of an empty name; without it a name is required. */
	emptyName?: string;
}

export interface DatasetViewHost {
	api(): any;
	popup(): any;
	t(key: string, params?: Record<string, any>, fallback?: string): string;
	timeZone(): string | undefined;
	locale(): string | undefined;
	// Open a row (a memo file) in a tab of this app.
	openPath(path: string): void;
	// Path of the memo the block sits in; '' while the memo is unsaved.
	activeMemoPath(): string;
	// Id of the signed-in user, '' when unknown; their own templates live
	// under their home folder.
	userId(): string;
	// The block that is being edited now: the host shows `pane.el` in the
	// Inspector in place of the memo's own details, and deactivates the block
	// that was active before. deactivatePane clears the pane only when it is
	// the active one, so a block going away cannot unseat its successor.
	activatePane(pane: DatasetPane): void;
	deactivatePane(pane: DatasetPane): void;
	// Ask the user to confirm a deletion in the app's own dialog (the same
	// kind as the unsaved-changes one). Resolves to whether they confirmed.
	// `run` does the deleting while the dialog is still open; when it rejects,
	// the dialog shows the error and stays open.
	confirmDelete(title: string, message: string, run?: () => Promise<void>): Promise<boolean>;
	// Ask the user for the new name of a row, or of what `options` says, in the
	// app's own dialog, starting from `name`. `apply` does the renaming; when it
	// rejects, the dialog shows the error and stays open.
	promptRename(name: string, apply: (name: string) => Promise<void>, options?: RenameOptions): void;
	// Ask the user for a column's settings in the app's own dialog, starting
	// from `draft`. `column` is the column edited, null for a new one; once a
	// column exists its key, type and multiplicity are fixed. `apply` checks
	// and writes the settings; when it rejects, the dialog shows the error and
	// stays open.
	editColumn(column: DatasetProperty | null, draft: ColumnDraft, apply: (draft: ColumnDraft) => Promise<void>): void;
	// Ask the user for a template's name and where to save it in the app's own
	// dialog, starting from `draft`; "My templates" cannot be chosen while the
	// user is unknown. `apply` saves the template; when it rejects, the dialog
	// shows the error and stays open.
	saveTemplate(draft: TemplateDraft, apply: (draft: TemplateDraft) => Promise<void>): void;
}

// The block's Inspector face, handed to the host while the block is active.
export interface DatasetPane {
	// The pane's content, owned and re-rendered by the block; the host only
	// places it.
	el: HTMLElement;
	// The block's root in the document, so the host can tell a click inside
	// the block from one elsewhere in the editor.
	blockEl: HTMLElement;
	// Called by the host when another block takes the pane, or the block's
	// tab is not the one shown.
	deactivate(): void;
}

export interface DatasetViewAttrs {
	path: string;
	view: ViewKind;
	// Keys of the columns the block hides; every other column shows.
	hidden: string[];
	sort: { key: string; dir: 'asc' | 'desc' } | null;
	// Key of the choice column whose values are the board's lanes.
	group: string;
	// Key of the date column the calendar places rows by.
	date: string;
	// The chart: its kind, the category column (x), the value column (y; ''
	// counts rows) and how it is aggregated, the column that splits it into
	// series ('' for one), the bucket of a date category, and the date
	// columns a Gantt chart's bars start and end at.
	chart: ChartKind;
	x: string;
	y: string;
	agg: Aggregate;
	series: string;
	bucket: Bucket;
	start: string;
	end: string;
	// Table column widths in pixels by key (NAME_COLUMN_KEY for the name
	// column); a column not listed has its default width.
	widths: Record<string, number>;
	// Keys in the order the table shows them; columns not listed follow in
	// descriptor order. The name column is always first.
	order: string[];
}

interface Row {
	path: string;
	name: string;
	title: string;
	// Stored property values by property name, as the index/GraphQL returns
	// them: a scalar or an array of scalars, already typed by the server.
	values: Record<string, { type: string; value: any; values: any[] | null }>;
}

// The shape written back to the descriptor. It is JSON, which YAML reads, so
// a hand-written descriptor keeps working and one the block has rewritten is
// still a valid `.dataset.yml`; only comments are lost on the first rewrite.
interface DescriptorDocument {
	id: string;
	label?: string;
	description?: string;
	properties: DescriptorProperty[];
	[extra: string]: any;
}

interface DescriptorProperty {
	key: string;
	label?: string;
	description?: string;
	type?: string;
	multiple?: boolean;
	required?: boolean;
	// Absent means printed; only `false` is written.
	print?: boolean;
	// What a new row starts with: a list for a multi-valued column.
	default?: string | number | boolean | (string | number | boolean)[];
	choices?: (DescriptorChoice | string)[];
	[extra: string]: any;
}

interface DescriptorChoice {
	value: string;
	label?: string;
	// A swatch key from the shared palette; absent for no color.
	color?: string;
}

// A template file: a descriptor without an id, plus the view settings a
// block made from it starts with (any DatasetViewAttrs but `path`, defaults
// left out). An `id` in the file is ignored.
interface TemplateDocument {
	label?: string;
	description?: string;
	properties: DescriptorProperty[];
	view?: Partial<Omit<DatasetViewAttrs, 'path'>>;
	[extra: string]: any;
}

export type TemplateScope = 'personal' | 'shared';

// What the "Save as template" dialog edits.
export interface TemplateDraft {
	name: string;
	scope: TemplateScope;
}

// A template as the setup screen lists it: where it is and what it is
// called (the file name). Its contents are read when it is chosen.
interface TemplateEntry {
	path: string;
	scope: TemplateScope;
	name: string;
}

// A choice while it is edited in the column dialog; `color` is a swatch key,
// '' for none; `isDefault` when a new row starts with it.
export interface ChoiceDraft {
	value: string;
	label: string;
	color: string;
	isDefault: boolean;
}

// A column while it is edited in the column dialog.
export interface ColumnDraft {
	label: string;
	key: string;
	type: DatasetPropertyType;
	multiple: boolean;
	required: boolean;
	print: boolean;
	choices: ChoiceDraft[];
	// What a new row starts with, as a cell's editor shows it ('true' for a
	// checked box, TODAY for the day a row is added). A column with choices
	// marks them instead.
	defaultText: string;
}

/** The default of a DATE column that stands for the day a row is added. */
export const TODAY = 'today';

/** Whether the column dialog offers a default for a column of this kind. */
export function hasDefaultField(type: DatasetPropertyType, multiple: boolean): boolean {
	return !(type === 'BOOLEAN' && multiple);
}

// Whether `text` can be the default of a column of `type`.
function isDefaultOf(type: DatasetPropertyType, text: string): boolean {
	switch (type) {
		case 'LONG': return /^[+-]?\d+$/.test(text) && Number.isSafeInteger(Number(text));
		case 'DOUBLE': case 'DECIMAL': return /^[+-]?(\d+(\.\d*)?|\.\d+)([eE][+-]?\d+)?$/.test(text);
		case 'BOOLEAN': return text === 'true' || text === 'false';
		case 'DATE': return text === TODAY;
		default: return text !== '';
	}
}

// Set or clear the default of a descriptor's column. Numbers stay text, which
// keeps their digits as they were typed.
function writeDefault(entry: DescriptorProperty, type: DatasetPropertyType, multiple: boolean, values: string[]): void {
	const items = type === 'BOOLEAN' ? values.map(v => v === 'true') : values;
	if (items.length === 0) delete entry.default;
	else entry.default = multiple ? items : items[0];
}

// The values a new row starts with in `column`. A descriptor can be written by
// hand: what the column cannot hold, or is not among its choices, is left out.
// TODAY is given as it is; it becomes a day when the row is added.
function defaultValuesOf(column: DatasetProperty): string[] {
	return (column.defaultValues || []).filter(v => isDefaultOf(column.type, v)
		&& (column.choices.length === 0 || column.choices.some(c => c.value === v)));
}

// The blocks on the page, so the app can have the ones still being set up
// look again when their memo gets a path (its first save).
const views = new Set<DatasetNodeView>();

/** Has every block that is not linked to a folder yet draw its setup again. */
export function refreshDatasetViews(): void {
	for (const view of views) view.refreshSetup();
}

/** Has every block draw itself again in the language chosen now. */
export function relocalizeDatasetViews(): void {
	for (const view of views) view.relocalize();
}

export function createDatasetViewExtension(host: DatasetViewHost) {
	return TiptapNode.create({
		name: DATASET_VIEW_NODE,
		group: 'block',
		atom: true,
		// Not draggable by ProseMirror's own means: for an atom node view that
		// would mark the block's root `draggable`, and selecting text in one of
		// its inputs would start a native drag of the whole block. The block is
		// moved with the editor's drag handle (drag-handle.ts), which selects
		// it and hands ProseMirror the slice itself.
		draggable: false,
		selectable: true,

		addAttributes() {
			return {
				path: { default: '', rendered: false },
				view: { default: 'table', rendered: false },
				hidden: { default: [], rendered: false },
				sort: { default: null, rendered: false },
				group: { default: '', rendered: false },
				date: { default: '', rendered: false },
				chart: { default: DEFAULT_CHART_KIND, rendered: false },
				x: { default: '', rendered: false },
				y: { default: '', rendered: false },
				agg: { default: 'count', rendered: false },
				series: { default: '', rendered: false },
				bucket: { default: DEFAULT_BUCKET, rendered: false },
				start: { default: '', rendered: false },
				end: { default: '', rendered: false },
				widths: { default: {}, rendered: false },
				order: { default: [], rendered: false },
			};
		},

		parseHTML() {
			return [{
				tag: 'div[data-dataset-view]',
				getAttrs: (element) => {
					const el = element as HTMLElement;
					const view = el.getAttribute('data-view') || 'table';
					const chart = el.getAttribute('data-chart') || DEFAULT_CHART_KIND;
					const agg = el.getAttribute('data-agg') || 'count';
					const bucket = el.getAttribute('data-bucket') || DEFAULT_BUCKET;
					return {
						path: el.getAttribute('data-path') || '',
						view: (VIEWS as readonly string[]).includes(view) ? view : 'table',
						hidden: parseJSONAttribute(el.getAttribute('data-hidden'), []),
						sort: parseJSONAttribute(el.getAttribute('data-sort'), null),
						group: el.getAttribute('data-group') || '',
						date: el.getAttribute('data-date') || '',
						chart: (CHART_KINDS as readonly string[]).includes(chart) ? chart : DEFAULT_CHART_KIND,
						x: el.getAttribute('data-x') || '',
						y: el.getAttribute('data-y') || '',
						agg: (AGGREGATES as readonly string[]).includes(agg) ? agg : 'count',
						series: el.getAttribute('data-series') || '',
						bucket: (BUCKETS as readonly string[]).includes(bucket) ? bucket : DEFAULT_BUCKET,
						start: el.getAttribute('data-start') || '',
						end: el.getAttribute('data-end') || '',
						widths: parseJSONAttribute(el.getAttribute('data-widths'), {}),
						order: parseJSONAttribute(el.getAttribute('data-order'), []),
					};
				},
			}];
		},

		renderHTML({ node }) {
			const attrs = node.attrs as DatasetViewAttrs;
			return ['div', mergeAttributes({
				'data-dataset-view': '',
				'data-path': attrs.path,
				'data-view': attrs.view,
				'data-hidden': attrs.hidden && attrs.hidden.length ? JSON.stringify(attrs.hidden) : null,
				'data-sort': attrs.sort ? JSON.stringify(attrs.sort) : null,
				'data-group': attrs.group || null,
				'data-date': attrs.date || null,
				'data-chart': attrs.chart && attrs.chart !== DEFAULT_CHART_KIND ? attrs.chart : null,
				'data-x': attrs.x || null,
				'data-y': attrs.y || null,
				'data-agg': attrs.agg && attrs.agg !== 'count' ? attrs.agg : null,
				'data-series': attrs.series || null,
				'data-bucket': attrs.bucket && attrs.bucket !== DEFAULT_BUCKET ? attrs.bucket : null,
				'data-start': attrs.start || null,
				'data-end': attrs.end || null,
				'data-widths': attrs.widths && Object.keys(attrs.widths).length ? JSON.stringify(attrs.widths) : null,
				'data-order': attrs.order && attrs.order.length ? JSON.stringify(attrs.order) : null,
			})];
		},

		addNodeView() {
			return ({ node, getPos, editor }) => new DatasetNodeView(host, editor as Editor, node, getPos as () => number | undefined);
		},
	});
}

function parseJSONAttribute(raw: string | null, fallback: any): any {
	if (!raw) return fallback;
	try { return JSON.parse(raw); } catch { return fallback; }
}

// UTF-8 text as Base64, the form createFile takes.
function toBase64(text: string): string {
	const bytes = new TextEncoder().encode(text);
	let binary = '';
	for (let i = 0; i < bytes.length; i += 0x8000) {
		binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
	}
	return btoa(binary);
}

// Write a text file, replacing one of the same name.
async function writeTextFile(content: any, parent: string, name: string, mimeType: string, text: string): Promise<void> {
	const upload = await content.initiateMultipartUpload();
	try {
		await content.appendMultipartUploadData(upload.uploadId, text);
		await content.completeMultipartUpload(upload.uploadId, parent, name, mimeType, true);
	} catch (e) {
		try { await content.abortMultipartUpload(upload.uploadId); } catch { /* ignore */ }
		throw e;
	}
}

// The view settings of a template as block attributes: only the attributes
// the block has, each only when its value is one the block accepts (the file
// may be hand-written). `path` is never taken from a template.
function templateViewAttrs(view: any): Partial<DatasetViewAttrs> {
	const out: Partial<DatasetViewAttrs> = {};
	if (!view || typeof view !== 'object') return out;
	const keyOf = (v: any) => typeof v === 'string' && NAME_PATTERN.test(v) ? v : null;
	const keys = (v: any) => Array.isArray(v) ? v.filter(k => typeof k === 'string' && NAME_PATTERN.test(k)) : null;
	if ((VIEWS as readonly string[]).includes(view.view)) out.view = view.view;
	const hidden = keys(view.hidden);
	if (hidden && hidden.length) out.hidden = hidden;
	if (view.sort && typeof view.sort === 'object' && typeof view.sort.key === 'string' && (view.sort.dir === 'asc' || view.sort.dir === 'desc')) {
		out.sort = { key: view.sort.key, dir: view.sort.dir };
	}
	for (const name of ['group', 'date', 'x', 'y', 'series', 'start', 'end'] as const) {
		const value = keyOf(view[name]);
		if (value) out[name] = value;
	}
	if ((CHART_KINDS as readonly string[]).includes(view.chart)) out.chart = view.chart;
	if ((AGGREGATES as readonly string[]).includes(view.agg)) out.agg = view.agg;
	if ((BUCKETS as readonly string[]).includes(view.bucket)) out.bucket = view.bucket;
	if (view.widths && typeof view.widths === 'object' && !Array.isArray(view.widths)) {
		const widths: Record<string, number> = {};
		for (const [key, width] of Object.entries(view.widths)) {
			if ((key === NAME_COLUMN_KEY || NAME_PATTERN.test(key)) && typeof width === 'number' && width >= MIN_COLUMN_WIDTH) widths[key] = width;
		}
		if (Object.keys(widths).length) out.widths = widths;
	}
	const order = keys(view.order);
	if (order && order.length) out.order = order;
	return out;
}

// A block's view settings for a template file: every attribute but `path`,
// those at their default left out, as the HTML form does.
function compactViewAttrs(attrs: DatasetViewAttrs): Partial<Omit<DatasetViewAttrs, 'path'>> {
	const out: Partial<Omit<DatasetViewAttrs, 'path'>> = {};
	if (attrs.view && attrs.view !== 'table') out.view = attrs.view;
	if (attrs.hidden && attrs.hidden.length) out.hidden = [...attrs.hidden];
	if (attrs.sort) out.sort = { ...attrs.sort };
	for (const name of ['group', 'date', 'x', 'y', 'series', 'start', 'end'] as const) {
		if (attrs[name]) out[name] = attrs[name];
	}
	if (attrs.chart && attrs.chart !== DEFAULT_CHART_KIND) out.chart = attrs.chart;
	if (attrs.agg && attrs.agg !== 'count') out.agg = attrs.agg;
	if (attrs.bucket && attrs.bucket !== DEFAULT_BUCKET) out.bucket = attrs.bucket;
	if (attrs.widths && Object.keys(attrs.widths).length) out.widths = { ...attrs.widths };
	if (attrs.order && attrs.order.length) out.order = [...attrs.order];
	return out;
}

// A dataset id: a letter first, so the joined property name is a JCR name in
// the default namespace and a single XPath token; the rest is time and chance.
export function generateDatasetId(): string {
	return 'd' + Date.now().toString(36) + Math.random().toString(36).slice(2, 6);
}

// The key a label suggests: ASCII letters, digits and underscores only. A
// label with none of those (e.g. Japanese) yields '' and the caller numbers it.
export function suggestKey(label: string): string {
	const s = label.normalize('NFKD').replace(/[^A-Za-z0-9_ ]+/g, '').trim().replace(/\s+/g, '_');
	return NAME_PATTERN.test(s) ? s : (s ? 'c_' + s : '');
}

function memoTitle(name: string): string {
	return name.toLowerCase().endsWith('.' + MEMO_EXTENSION) ? name.slice(0, -(MEMO_EXTENSION.length + 1)) : name;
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

// A slim toolbar button: an icon, optional text, a tooltip.
function button(className: string, title: string, iconName: string | null, text?: string): HTMLButtonElement {
	const b = el('button', className);
	b.type = 'button';
	if (title) b.title = title;
	if (iconName) b.appendChild(icon(iconName));
	if (text) b.appendChild(document.createTextNode((iconName ? ' ' : '') + text));
	return b;
}

function anchorOf(target: HTMLElement) {
	const rect = target.getBoundingClientRect();
	return { left: rect.left, top: rect.top, right: rect.right, bottom: rect.bottom, width: rect.width, height: rect.height };
}

// The swatch key a choice carries, or '' when it has none or the palette does
// not know it (a descriptor edited by hand).
function swatchKeyOf(color: string | null | undefined): string {
	return color && SWATCH_COLOR_MAP[color] ? color : '';
}

// Whether a column is printed: only an explicit `false` says no, so a server
// that does not report the flag yet prints everything.
function isPrinted(column: DatasetProperty): boolean {
	return column.print !== false;
}

// The icon a column shows in lists: what kind of value it holds.
function columnIcon(column: DatasetProperty): string {
	if (column.choices.length > 0) return 'bi-tag';
	return typeIcon(column.type);
}

export function typeIcon(type: DatasetPropertyType): string {
	return propertyTypeIcon(type);
}

// Calendar day arithmetic on "yyyy-mm-dd" strings, done in UTC so the
// browser's own time zone never shifts a day. Wall-clock days come from the
// user's preference time zone through Dates.toZonedInputValue.
function dayString(utcMs: number): string {
	return new Date(utcMs).toISOString().slice(0, 10);
}

class DatasetNodeView implements NodeView, EditingBlock {
	dom: HTMLElement;

	private node: PMNode;
	private dataset: Dataset | null = null;
	private rows: Row[] = [];
	private error = '';
	private loading = false;
	private truncated = 0;
	private loadSeq = 0;
	private unwatch: (() => void) | null = null;
	private reloadTimer: ReturnType<typeof setTimeout> | null = null;
	private destroyed = false;
	private editingCell: { rowPath: string; name: string } | null = null;
	// A reload that came due while a cell was being edited. Rendering replaces
	// the table, and with it the editor, so it waits for the edit to finish.
	private reloadPending = false;
	// The month the calendar shows ("yyyy-mm"); the current month until the
	// user navigates. Not stored in the memo: where a reader lands is today.
	private month: string | null = null;
	// Whether the block is being edited: the header shows and the pane is in
	// the Inspector.
	private active = false;
	private readonly pill: HTMLElement;
	// The Inspector face (see DatasetPane); rendered together with the block.
	private readonly paneEl: HTMLElement;
	private readonly pane: DatasetPane;
	// The Chart.js instance of the chart view, while one is drawn. Destroyed
	// before every re-render, so a canvas never outlives its chart.
	private chart: Chart | null = null;
	// Redraws the chart when the shell switches theme: a canvas cannot follow
	// CSS variables on its own.
	private themeObserver: MutationObserver | null = null;
	// The templates the setup screen offers, read once per block; null until
	// asked for, and again after this block saved one.
	private templates: TemplateEntry[] | null = null;
	private templatesLoading: Promise<TemplateEntry[]> | null = null;
	// Set when the block was just linked to a folder (dropped, or created from
	// the setup screen): the descriptor's `view` becomes the block's attributes
	// once the dataset is read. Only then - a reader who switched a board back
	// to a table keeps the table.
	private applyDescriptorView = false;

	constructor(
		private readonly host: DatasetViewHost,
		private readonly editor: Editor,
		node: PMNode,
		private readonly getPos: () => number | undefined,
	) {
		this.node = node;
		this.dom = el('div', 'memo-dataset');
		this.dom.setAttribute('data-dataset-view', '');
		(this.dom as any)[DATASET_DROP_HANDLER] = (items: any[]) => this.onDropItems(items);
		this.paneEl = el('div', 'memo-dataset-pane');
		this.pane = { el: this.paneEl, blockEl: this.dom, deactivate: () => this.deactivate() };
		this.pill = createEditPill(this.t('app.memo.block.edit', undefined, 'Edit block'), () => this.activate());
		if (typeof MutationObserver === 'function') {
			this.themeObserver = new MutationObserver(() => {
				if (this.chart && this.attrs.view === 'chart') this.render();
			});
			this.themeObserver.observe(document.documentElement, { attributes: true, attributeFilter: ['data-theme'] });
		}
		views.add(this);
		this.render();
		this.connect();
		startsEdited(() => this.activate());
	}

	// ---- NodeView contract ----

	update(node: PMNode): boolean {
		if (node.type !== this.node.type) return false;
		const before = this.attrs;
		this.node = node;
		const after = this.attrs;
		if (before.path !== after.path) {
			this.connect();
		} else if (before.sort !== after.sort || before.hidden !== after.hidden
			|| before.view !== after.view || before.group !== after.group || before.date !== after.date
			|| before.chart !== after.chart || before.x !== after.x || before.y !== after.y
			|| before.agg !== after.agg || before.series !== after.series || before.bucket !== after.bucket
			|| before.start !== after.start || before.end !== after.end
			|| before.widths !== after.widths || before.order !== after.order) {
			this.render();
		}
		return true;
	}

	// Everything inside the block is ours: keep ProseMirror out of the inputs
	// and buttons, and out of the row and column drags. The block itself is
	// moved with the editor's block drag handle (drag-handle.ts), which sits
	// outside the block.
	stopEvent(): boolean {
		return true;
	}

	ignoreMutation(): boolean {
		return true;
	}

	// The whole block is selected (a click on the grip, arrow keys onto it).
	selectNode(): void {
		this.dom.classList.add('is-selected');
	}

	deselectNode(): void {
		this.dom.classList.remove('is-selected');
	}

	destroy(): void {
		this.destroyed = true;
		views.delete(this);
		this.deactivate();
		this.disconnect();
		this.destroyChart();
		if (this.themeObserver) {
			this.themeObserver.disconnect();
			this.themeObserver = null;
		}
	}

	// The language changed: the pill, and everything the block draws.
	relocalize(): void {
		if (this.destroyed) return;
		relabelEditPill(this.pill, this.t('app.memo.block.edit', undefined, 'Edit block'));
		this.render();
	}

	// Draw the setup screen again (see refreshDatasetViews); a linked block is
	// left as it is.
	refreshSetup(): void {
		if (this.destroyed || this.attrs.path) return;
		this.render();
	}

	// ---- activation (block-editing.ts) ----

	private activate(): void {
		if (this.destroyed || this.active || !this.editor.isEditable) return;
		this.active = true;
		this.dom.classList.add('is-editing');
		editingStarted(this);
		// A block without a folder shows its setup in place of the note.
		if (!this.attrs.path) this.render();
		// A host that refuses the block (its tab is not the active one)
		// answers by deactivating it.
		this.host.activatePane(this.pane);
		if (this.active) this.focusSetup();
	}

	private deactivate(): void {
		if (!this.active) return;
		this.active = false;
		this.dom.classList.remove('is-editing');
		editingEnded(this);
		this.host.deactivatePane(this.pane);
		if (!this.destroyed) this.render();
	}

	// A block can be left at any time: what its header changes is in the memo
	// at once, and a block without a folder waits for one.
	finishEditing(): boolean {
		this.deactivate();
		return true;
	}

	// The folder's name on the setup screen, when that is what shows.
	private focusSetup(): void {
		const input = this.dom.querySelector('.memo-dataset-setup input') as HTMLInputElement | null;
		if (!input) return;
		input.focus();
		input.select();
	}

	// ---- attributes ----

	private get attrs(): DatasetViewAttrs {
		return this.node.attrs as DatasetViewAttrs;
	}

	private setAttrs(patch: Partial<DatasetViewAttrs>): void {
		const pos = this.getPos();
		if (pos == null) return;
		const tr = this.editor.view.state.tr.setNodeMarkup(pos, undefined, { ...this.node.attrs, ...patch });
		this.editor.view.dispatch(tr);
	}

	private removeBlock(): void {
		const pos = this.getPos();
		if (pos == null) return;
		const tr = this.editor.view.state.tr.delete(pos, pos + this.node.nodeSize);
		this.editor.view.dispatch(tr);
		this.editor.commands.focus();
	}

	// Switch the view, picking a usable column for it when none is set.
	private switchView(view: ViewKind): void {
		const patch: Partial<DatasetViewAttrs> = { view };
		if (view === 'board' && !this.groupColumn()) {
			patch.group = this.groupableColumns()[0]?.key || '';
		}
		if (view === 'calendar' && !this.dateColumn()) {
			patch.date = this.dateColumns()[0]?.key || '';
		}
		if (view === 'chart') Object.assign(patch, this.chartDefaults(this.chartKind()));
		this.setAttrs(patch);
	}

	// ---- loading ----

	private connect(): void {
		this.disconnect();
		this.dataset = null;
		this.rows = [];
		this.error = '';
		this.truncated = 0;
		const path = this.attrs.path;
		if (!path) {
			this.render();
			return;
		}
		const eventHub = this.host.api()?.eventHub;
		if (eventHub && typeof eventHub.watchNode === 'function') {
			try {
				this.unwatch = eventHub.watchNode(path, () => this.scheduleReload(), true);
			} catch { /* live updates are a convenience */ }
		}
		void this.reload();
	}

	private disconnect(): void {
		if (this.unwatch) {
			try { this.unwatch(); } catch { /* ignore */ }
			this.unwatch = null;
		}
		if (this.reloadTimer) {
			clearTimeout(this.reloadTimer);
			this.reloadTimer = null;
		}
	}

	private scheduleReload(): void {
		if (this.reloadTimer) clearTimeout(this.reloadTimer);
		this.reloadTimer = setTimeout(() => {
			this.reloadTimer = null;
			if (this.editingCell) {
				this.reloadPending = true;
				return;
			}
			void this.reload();
		}, 300);
	}

	private async reload(): Promise<void> {
		const path = this.attrs.path;
		if (!path || this.destroyed) return;
		const seq = ++this.loadSeq;
		this.loading = true;
		this.error = '';
		this.render();
		try {
			const content = this.host.api().content;
			const folder: GNode | null = await content.getNode(path);
			if (seq !== this.loadSeq || this.destroyed) return;
			if (!folder) {
				this.dataset = null;
				this.error = this.t('app.memo.dataset.error.notFound', { path }, `Folder not found: ${path}`);
				return;
			}
			if (folder.dataset === undefined) {
				// The field is missing altogether, not null: the GraphQL call ran
				// through a shell (window.parent) built before datasets existed,
				// which happens when the desktop page was not reloaded after a
				// deploy. Say so instead of blaming the folder.
				this.dataset = null;
				this.error = this.t('app.memo.dataset.error.staleShell', undefined,
					'The desktop is running an older version that does not know datasets. Reload the browser page and try again.');
				return;
			}
			if (!folder.dataset) {
				this.dataset = null;
				this.error = this.t('app.memo.dataset.error.notDataset', { path }, `Not a dataset folder: ${path}`);
				return;
			}
			this.dataset = folder.dataset;
			if (this.applyDescriptorView) {
				this.applyDescriptorView = false;
				const view = templateViewAttrs(folder.dataset.view);
				if (Object.keys(view).length > 0) this.setAttrs(view);
			}
			const statement = `/jcr:root${path}/element(*, nt:file)`;
			const result = await content.xpathWithProperties(statement, { first: ROW_LIMIT });
			if (seq !== this.loadSeq || this.destroyed) return;
			const nodes: GNode[] = (result?.edges || []).map((e: any) => e.node);
			this.rows = nodes.filter(n => n.name !== DATASET_DESCRIPTOR_NAME).map(n => this.toRow(n));
			this.truncated = Math.max(0, (result?.totalCount || 0) - nodes.length);
		} catch (e: any) {
			if (seq !== this.loadSeq || this.destroyed) return;
			this.error = e?.message || String(e);
		} finally {
			if (seq === this.loadSeq && !this.destroyed) {
				this.loading = false;
				// An edit begun while the rows were loading keeps its editor; the
				// rows are read again once it is finished.
				if (this.editingCell) this.reloadPending = true;
				else this.render();
			}
		}
	}

	private toRow(node: GNode): Row {
		const values: Row['values'] = {};
		for (const p of node.properties || []) {
			const pv: any = p.propertyValue;
			if (!pv) continue;
			const isArray = Array.isArray(pv.values);
			values[p.name] = {
				type: String(pv.type || 'STRING').toUpperCase(),
				value: isArray ? null : pv.value,
				values: isArray ? pv.values : null,
			};
		}
		return { path: node.path, name: node.name, title: memoTitle(node.name), values };
	}

	// ---- column helpers ----

	private t(key: string, params?: Record<string, any>, fallback?: string): string {
		return this.host.t(key, params, fallback);
	}

	// The columns in the order the block shows them: the stored order first,
	// then any column the order does not know, in descriptor order.
	private orderedColumns(): DatasetProperty[] {
		if (!this.dataset) return [];
		const all = this.dataset.properties;
		const order = this.attrs.order || [];
		const byKey = new Map(all.map(p => [p.key, p]));
		const result: DatasetProperty[] = [];
		for (const key of order) {
			const p = byKey.get(key);
			if (p && !result.includes(p)) result.push(p);
		}
		for (const p of all) if (!result.includes(p)) result.push(p);
		return result;
	}

	private visibleColumns(): DatasetProperty[] {
		const hidden = new Set(this.attrs.hidden || []);
		return this.orderedColumns().filter(p => !hidden.has(p.key));
	}

	private isHidden(column: DatasetProperty): boolean {
		return (this.attrs.hidden || []).includes(column.key);
	}

	// Columns a board can group by: single-valued text with declared choices,
	// so every lane is a known value.
	private groupableColumns(): DatasetProperty[] {
		return (this.dataset?.properties || []).filter(p => p.type === 'STRING' && !p.multiple && p.choices.length > 0);
	}

	private dateColumns(): DatasetProperty[] {
		return (this.dataset?.properties || []).filter(p => p.type === 'DATE');
	}

	private groupColumn(): DatasetProperty | null {
		const key = this.attrs.group;
		return key ? this.groupableColumns().find(p => p.key === key) || null : null;
	}

	private dateColumn(): DatasetProperty | null {
		const key = this.attrs.date;
		return key ? this.dateColumns().find(p => p.key === key) || null : null;
	}

	// The stored width of a table column; the default for its kind when none.
	private columnWidth(column: DatasetProperty | null): number {
		const widths = this.attrs.widths || {};
		const key = column ? column.key : NAME_COLUMN_KEY;
		const stored = widths[key];
		if (typeof stored === 'number' && stored >= MIN_COLUMN_WIDTH) return Math.round(stored);
		if (!column) return DEFAULT_NAME_WIDTH;
		return column.type === 'BOOLEAN' ? DEFAULT_BOOLEAN_WIDTH : DEFAULT_COLUMN_WIDTH;
	}

	// The scalar values a row stores in a column, as strings; [] when none.
	private valuesOf(row: Row, column: DatasetProperty): string[] {
		const stored = row.values[column.name];
		if (!stored) return [];
		const raw: any[] = stored.values ? stored.values : [stored.value];
		return raw.filter(v => v != null && v !== '').map(String);
	}

	private sortedRows(): Row[] {
		const sort = this.attrs.sort;
		const rows = this.rows.slice();
		const collator = new Intl.Collator(this.host.locale() || undefined, { numeric: true, sensitivity: 'base' });
		if (!sort || !sort.key) {
			return rows.sort((a, b) => collator.compare(a.title, b.title));
		}
		const column = this.dataset?.properties.find(p => p.key === sort.key);
		const dir = sort.dir === 'desc' ? -1 : 1;
		const keyOf = (row: Row): any => {
			if (!column) return row.title;
			const v = row.values[column.name];
			if (!v) return null;
			return v.values ? v.values[0] ?? null : v.value;
		};
		return rows.sort((a, b) => {
			const x = keyOf(a);
			const y = keyOf(b);
			if (x == null && y == null) return collator.compare(a.title, b.title);
			if (x == null) return 1;
			if (y == null) return -1;
			let c: number;
			if (column && (column.type === 'LONG' || column.type === 'DOUBLE' || column.type === 'DECIMAL')) {
				c = Number(x) - Number(y);
			} else if (column && column.type === 'DATE') {
				c = new Date(x).getTime() - new Date(y).getTime();
			} else if (column && column.type === 'BOOLEAN') {
				c = (x === true || x === 'true' ? 1 : 0) - (y === true || y === 'true' ? 1 : 0);
			} else {
				c = collator.compare(String(x), String(y));
			}
			return c === 0 ? collator.compare(a.title, b.title) : c * dir;
		});
	}

	// ---- rendering ----

	private render(): void {
		this.destroyChart();
		this.dom.replaceChildren();
		this.editingCell = null;
		if (this.reloadPending) {
			this.reloadPending = false;
			this.scheduleReload();
		}
		const attrs = this.attrs;
		this.dom.dataset.view = attrs.view;
		this.dom.append(this.pill, this.renderHeader());
		if (!attrs.path) {
			this.dom.appendChild(this.active ? this.renderSetup() : this.renderUnset());
			this.renderPane();
			return;
		}
		if (this.error) {
			const msg = el('div', 'memo-dataset-message text-danger');
			msg.appendChild(icon('bi-exclamation-circle me-1'));
			msg.appendChild(document.createTextNode(this.error));
			this.dom.appendChild(msg);
		}
		if (this.dataset) {
			switch (attrs.view) {
				case 'board': this.dom.appendChild(this.renderBoard()); break;
				case 'calendar': this.dom.appendChild(this.renderCalendar()); break;
				case 'chart': this.dom.appendChild(this.renderChart()); break;
				default: this.dom.appendChild(this.renderTable());
			}
		}
		if (this.loading) {
			const status = el('div', 'memo-dataset-status');
			status.appendChild(icon('bi-arrow-repeat me-1'));
			status.appendChild(document.createTextNode(this.t('app.memo.dataset.loading', undefined, 'Loading…')));
			this.dom.appendChild(status);
		}
		this.renderPane();
	}

	// One row, shown while the block is active: the view switch with the
	// view's own controls (the board's group column; the calendar's month and
	// date column), and the block menu. The dataset's name, path and row
	// count live in the pane.
	private renderHeader(): HTMLElement {
		const attrs = this.attrs;
		const header = el('div', 'memo-block-bar memo-dataset-header');
		if (this.dataset) {
			const viewLabel = this.t('app.memo.dataset.view.' + attrs.view, undefined, attrs.view);
			const viewBtn = button('wt wt-slim wt-primary memo-dataset-btn memo-dataset-picker',
				this.t('app.memo.dataset.view.switch', undefined, 'View'), VIEW_ICONS[attrs.view] || VIEW_ICONS.table, viewLabel);
			viewBtn.appendChild(icon('bi-chevron-down ms-1'));
			viewBtn.addEventListener('click', () => this.openViewMenu(viewBtn));
			header.appendChild(viewBtn);

			if (attrs.view === 'board') {
				header.appendChild(this.renderColumnPicker(
					this.t('app.memo.dataset.board.group', undefined, 'Group by'),
					this.groupColumn(), this.groupableColumns(), key => this.setAttrs({ group: key })));
			} else if (attrs.view === 'calendar') {
				const nav = el('div', 'memo-dataset-nav');
				const prev = button('wt wt-circle wt-primary memo-dataset-btn', this.t('app.memo.dataset.calendar.prev', undefined, 'Previous month'), 'bi-chevron-left');
				prev.addEventListener('click', () => this.shiftMonth(-1));
				const label = el('span', 'memo-dataset-month', this.monthLabel(this.currentMonth()));
				const next = button('wt wt-circle wt-primary memo-dataset-btn', this.t('app.memo.dataset.calendar.next', undefined, 'Next month'), 'bi-chevron-right');
				next.addEventListener('click', () => this.shiftMonth(1));
				const today = button('wt wt-slim wt-primary memo-dataset-btn', '', null, this.t('app.memo.dataset.calendar.today', undefined, 'Today'));
				today.addEventListener('click', () => { this.month = null; this.render(); });
				nav.appendChild(prev);
				nav.appendChild(label);
				nav.appendChild(next);
				nav.appendChild(today);
				header.appendChild(nav);
				header.appendChild(this.renderColumnPicker(
					this.t('app.memo.dataset.calendar.date', undefined, 'Date'),
					this.dateColumn(), this.dateColumns(), key => this.setAttrs({ date: key })));
			} else if (attrs.view === 'chart') {
				this.renderChartControls(header);
			}
		} else {
			header.appendChild(icon('bi-database'));
			header.appendChild(el('span', 'memo-block-bar-title', this.t('app.memo.dataset.title', undefined, 'Dataset')));
		}

		header.appendChild(el('span', 'memo-block-bar-spacer'));
		const menu = button('wt wt-circle wt-primary memo-dataset-btn', this.t('app.memo.dataset.menu', undefined, 'Block menu'), 'bi-three-dots');
		menu.addEventListener('click', (e) => this.openBlockMenu(e));
		header.appendChild(menu);
		return header;
	}

	private openViewMenu(anchor: HTMLElement): void {
		const popup = this.host.popup();
		if (!popup) return;
		const current = this.attrs.view;
		const handle = popup.open({
			anchor: anchorOf(anchor),
			placement: 'bottom-start',
			minWidth: 160,
			items: VIEWS.map(view => ({
				id: view,
				label: this.t('app.memo.dataset.view.' + view, undefined, view),
				icon: 'bi ' + VIEW_ICONS[view],
				selected: view === current,
			})),
		});
		handle.result.then((id: string | null) => {
			if (id && id !== current && (VIEWS as readonly string[]).includes(id)) this.switchView(id as ViewKind);
		});
	}

	private renderColumnPicker(caption: string, current: DatasetProperty | null, candidates: DatasetProperty[], choose: (key: string) => void): HTMLElement {
		const btn = el('button', 'wt wt-slim wt-primary memo-dataset-btn memo-dataset-picker');
		btn.type = 'button';
		btn.appendChild(el('span', 'memo-dataset-picker-caption', caption + ': '));
		btn.appendChild(el('span', undefined, current ? (current.label || current.key) : '—'));
		btn.appendChild(icon('bi-chevron-down ms-1'));
		btn.addEventListener('click', () => {
			const popup = this.host.popup();
			if (!popup || candidates.length === 0) return;
			const handle = popup.open({
				anchor: anchorOf(btn),
				placement: 'bottom-start',
				minWidth: 180,
				items: candidates.map(c => ({ id: c.key, label: c.label || c.key, selected: current?.key === c.key })),
			});
			handle.result.then((id: string | null) => { if (id != null) choose(String(id)); });
		});
		return btn;
	}

	// A block that points nowhere, while it is not edited. It takes a folder
	// dropped from the Content Browser all the same.
	private renderUnset(): HTMLElement {
		const note = el('div', 'memo-ext-note');
		note.append(icon('bi-database'), el('span', undefined, this.t('app.memo.dataset.unset', undefined,
			'No dataset yet. Create one with "Edit block", or drop a dataset folder here from the Content Browser.')));
		return note;
	}

	// The same while it is edited: create a folder next to the memo, or take a
	// folder dropped from the Content Browser.
	private renderSetup(): HTMLElement {
		const box = el('div', 'memo-dataset-setup');
		const memoPath = this.host.activeMemoPath();
		if (!memoPath) {
			const note = el('div', 'memo-dataset-message');
			note.appendChild(icon('bi-info-circle me-1'));
			note.appendChild(document.createTextNode(this.t('app.memo.dataset.setup.saveFirst', undefined,
				'Save the memo first, then create a dataset next to it, or drop a dataset folder here from the Content Browser.')));
			box.appendChild(note);
			return box;
		}
		const memoName = memoTitle(memoPath.slice(memoPath.lastIndexOf('/') + 1));
		const label = el('label', 'memo-dataset-setup-label', this.t('app.memo.dataset.setup.name', undefined, 'Create a dataset folder next to this memo'));
		box.appendChild(label);
		const row = el('div', 'memo-dataset-setup-row');
		const input = el('input', 'wt');
		input.type = 'text';
		input.value = memoName;
		input.placeholder = this.t('app.memo.dataset.setup.namePlaceholder', undefined, 'Folder name');
		row.appendChild(input);
		const create = el('button', 'wt wt-primary wt-slim');
		create.type = 'button';
		create.textContent = this.t('app.memo.dataset.setup.create', undefined, 'Create');
		row.appendChild(create);
		box.appendChild(row);
		// The template to start from: none, or one of the user's own or the
		// shared ones, picked in the shell's popup (a native select would open
		// inside the app's frame). The row shows once the list is read and is
		// filled in place, so a name typed meanwhile is kept.
		const templateRow = el('div', 'memo-dataset-setup-row');
		templateRow.style.display = 'none';
		templateRow.appendChild(el('span', 'memo-dataset-setup-caption', this.t('app.memo.dataset.setup.template', undefined, 'Template')));
		const noTemplateLabel = this.t('app.memo.dataset.setup.templateNone', undefined, 'None (empty dataset)');
		let templatePath = '';
		const templateSelect = el('div', 'wt-select');
		const templateTrigger = el('button', 'wt-select-trigger');
		templateTrigger.type = 'button';
		const templateValue = el('span', 'wt-select-value', noTemplateLabel);
		templateTrigger.appendChild(templateValue);
		templateTrigger.appendChild(icon('bi-chevron-down wt-select-chevron'));
		templateSelect.appendChild(templateTrigger);
		templateRow.appendChild(templateSelect);
		box.appendChild(templateRow);
		void this.loadTemplates().then(entries => {
			if (entries.length === 0 || this.destroyed) return;
			templateTrigger.addEventListener('click', () => {
				const popup = this.host.popup();
				if (!popup) return;
				const handle = popup.open({
					anchor: anchorOf(templateTrigger),
					placement: 'bottom-start',
					minWidth: templateTrigger.getBoundingClientRect().width,
					items: [
						{ id: '', label: noTemplateLabel, selected: templatePath === '' },
						...entries.map(entry => ({
							id: entry.path,
							label: entry.name,
							description: this.templateScopeLabel(entry.scope),
							icon: entry.scope === 'shared' ? 'bi bi-people' : 'bi bi-person',
							selected: templatePath === entry.path,
						})),
					],
				});
				handle.result.then((id: string | null) => {
					if (id == null) return;
					templatePath = String(id);
					templateValue.textContent = entries.find(e => e.path === templatePath)?.name || noTemplateLabel;
				});
			});
			templateRow.style.display = '';
		});
		const hint = el('div', 'memo-dataset-hint', this.t('app.memo.dataset.setup.dropHint', undefined,
			'Or drop an existing dataset folder here from the Content Browser.'));
		box.appendChild(hint);
		const errorLine = el('div', 'memo-dataset-message text-danger');
		errorLine.style.display = 'none';
		box.appendChild(errorLine);

		const submit = async () => {
			const name = input.value.trim();
			if (!name || name.includes('/')) {
				input.focus();
				return;
			}
			create.disabled = true;
			errorLine.style.display = 'none';
			try {
				const parent = memoPath.slice(0, memoPath.lastIndexOf('/')) || '/';
				// A folder or file of that name next to the memo: the server
				// would refuse it with a bare error.
				if (await this.host.api().content.exists((parent === '/' ? '' : parent) + '/' + name)) {
					throw new Error(this.t('app.memo.dataset.error.exists', { name }, `"${name}" already exists next to this memo. Choose another name, or drop that folder here if it is a dataset.`));
				}
				const template = templatePath ? await this.readTemplate(templatePath) : null;
				const path = await this.createDataset(parent, name, template);
				this.setAttrs({ path, ...(template ? templateViewAttrs(template.view) : {}) });
			} catch (e: any) {
				errorLine.textContent = e?.message || String(e);
				errorLine.style.display = '';
				create.disabled = false;
			}
		};
		create.addEventListener('click', () => { void submit(); });
		input.addEventListener('keydown', (e) => {
			if (e.key === 'Enter') { e.preventDefault(); void submit(); }
		});
		return box;
	}

	// ---- Inspector pane ----

	// The block's Inspector face: the dataset's name, path and row count, and
	// the column list, where columns are added, edited and deleted. Rebuilt
	// with the block.
	private renderPane(): void {
		const pane = this.paneEl;
		pane.replaceChildren();
		const attrs = this.attrs;
		const dataset = this.dataset;

		pane.appendChild(el('div', 'detail-section-header', this.t('app.memo.dataset.title', undefined, 'Dataset')));
		const info = el('div', 'detail-section-body memo-dataset-pane-info');
		if (!attrs.path) {
			info.appendChild(el('div', 'text-muted small', this.t('app.memo.dataset.pane.unlinked', undefined, 'This block is not linked to a dataset folder yet.')));
		} else {
			const name = el('div', 'memo-dataset-pane-name');
			name.appendChild(icon((VIEW_ICONS[attrs.view] || VIEW_ICONS.table) + ' me-1'));
			name.appendChild(document.createTextNode(dataset ? (dataset.label || dataset.id) : this.t('app.memo.dataset.title', undefined, 'Dataset')));
			if (dataset) name.title = dataset.id;
			info.appendChild(name);
			const path = el('div', 'memo-dataset-pane-path', attrs.path);
			path.title = attrs.path;
			info.appendChild(path);
			const rows = el('div', 'memo-dataset-pane-rows');
			if (this.loading) {
				rows.appendChild(icon('bi-arrow-repeat me-1'));
				rows.appendChild(document.createTextNode(this.t('app.memo.dataset.loading', undefined, 'Loading…')));
			} else if (dataset) {
				const count = this.rows.length;
				let text = this.t('app.memo.dataset.rowCount', { count }, `${count} rows`);
				if (this.truncated > 0) {
					text += ' · ' + this.t('app.memo.dataset.truncated', { count: this.truncated }, `${this.truncated} more not shown`);
				}
				rows.textContent = text;
			}
			info.appendChild(rows);
			if (this.managed) {
				const note = el('div', 'text-muted small');
				note.appendChild(icon('bi-lock me-1'));
				note.appendChild(document.createTextNode(this.t('app.memo.dataset.pane.managed', undefined, 'The rows are written by a process; they are read here, not edited.')));
				info.appendChild(note);
			}
			if (this.error) {
				const msg = el('div', 'text-danger small');
				msg.appendChild(icon('bi-exclamation-circle me-1'));
				msg.appendChild(document.createTextNode(this.error));
				info.appendChild(msg);
			}
		}
		pane.appendChild(info);

		if (!dataset) return;

		const columns = this.orderedColumns();
		const head = el('div', 'detail-section-header');
		head.appendChild(document.createTextNode(this.t('app.memo.dataset.pane.columns', { count: columns.length }, `Columns (${columns.length})`)));
		const add = button('detail-section-header-btn ms-auto', this.t('app.memo.dataset.addColumn', undefined, 'Add column'), 'bi-plus-lg');
		add.addEventListener('click', () => this.openColumnForm(null));
		head.appendChild(add);
		pane.appendChild(head);

		const body = el('div', 'detail-section-body memo-dataset-pane-columns');
		if (columns.length === 0) {
			body.appendChild(el('div', 'text-muted small', this.t('app.memo.dataset.pane.noColumns', undefined, 'No columns yet. Add one with "+".')));
		} else {
			const list = el('div', 'memo-dataset-pane-list');
			for (const column of columns) list.appendChild(this.renderPaneColumn(column));
			body.appendChild(list);
		}
		pane.appendChild(body);
	}

	// One column of the pane, in the shared item row look (ui/wt-item-row).
	private renderPaneColumn(column: DatasetProperty): HTMLElement {
		const row = el('div', 'wt-item-row clickable');
		const head = el('div', 'wt-item-row-head');
		head.appendChild(icon(columnIcon(column) + ' wt-item-row-icon'));
		const text = el('div', 'wt-item-row-text');
		text.appendChild(el('div', 'wt-item-row-label', column.label || column.key));
		const meta = this.t('app.memo.dataset.type.' + column.type, undefined, column.type) + (column.multiple ? ' []' : '') + ' · ' + column.key;
		text.appendChild(el('div', 'wt-item-row-meta', meta));
		head.appendChild(text);
		const flags = el('span', 'wt-item-row-flags');
		if (this.isHidden(column)) {
			const f = icon('bi-eye-slash');
			f.title = this.t('app.memo.dataset.pane.hidden', undefined, 'Hidden in this block');
			flags.appendChild(f);
		}
		if (!isPrinted(column)) {
			const f = icon('bi-printer memo-dataset-pane-noprint');
			f.title = this.t('app.memo.dataset.pane.noPrint', undefined, 'Not printed');
			flags.appendChild(f);
		}
		head.appendChild(flags);
		const menu = button('wt-item-row-menu', this.t('app.memo.dataset.pane.columnMenu', undefined, 'More actions'), 'bi-three-dots');
		menu.addEventListener('click', (e) => { e.stopPropagation(); this.openPaneColumnMenu(menu, column); });
		head.appendChild(menu);
		head.addEventListener('click', () => this.openColumnForm(column));
		row.appendChild(head);
		return row;
	}

	private openPaneColumnMenu(anchor: HTMLElement, column: DatasetProperty): void {
		const popup = this.host.popup();
		if (!popup) return;
		const hidden = this.isHidden(column);
		const handle = popup.open({
			anchor: anchorOf(anchor),
			placement: 'bottom-end',
			minWidth: 200,
			items: [
				{ id: 'edit', label: this.t('app.memo.dataset.editColumn', undefined, 'Edit column…'), icon: 'bi bi-pencil' },
				hidden
					? { id: 'show', label: this.t('app.memo.dataset.showColumn', undefined, 'Show column'), icon: 'bi bi-eye' }
					: { id: 'hide', label: this.t('app.memo.dataset.hideColumn', undefined, 'Hide column'), icon: 'bi bi-eye-slash' },
				{ id: 'delete', label: this.t('app.memo.dataset.deleteColumn', undefined, 'Delete column…'), icon: 'bi bi-trash', danger: true },
			],
		});
		handle.result.then((id: string | null) => {
			switch (id) {
				case 'edit': this.openColumnForm(column); break;
				case 'show': this.setAttrs({ hidden: (this.attrs.hidden || []).filter(k => k !== column.key) }); break;
				case 'hide': this.setAttrs({ hidden: [...(this.attrs.hidden || []), column.key] }); break;
				case 'delete': this.confirmDeleteColumn(column); break;
			}
		});
	}

	// ---- table view ----

	private renderTable(): HTMLElement {
		const wrap = el('div', 'memo-dataset-scroll');
		const table = el('table', 'memo-dataset-table');
		const columns = this.visibleColumns();
		const sort = this.attrs.sort;

		// Fixed layout: every column has the width the block stores (or its
		// default), the last, empty column takes what is left of the block's
		// width, and the wrapper scrolls sideways when the columns exceed it.
		// On paper the table is the page width, and each printed column keeps
		// its share of the printed columns' total: that share goes on the col
		// as --memo-print-width for the print stylesheet, so the proportions
		// set on screen carry over. A column that is not printed has no share
		// and prints at zero width.
		const colgroup = el('colgroup');
		const cols = new Map<string, HTMLTableColElement>();
		const printedTotal = this.columnWidth(null) + columns.filter(isPrinted).reduce((sum, c) => sum + this.columnWidth(c), 0);
		const printShare = (width: number) => (width / printedTotal * 100).toFixed(3) + '%';
		const nameCol = el('col');
		nameCol.style.width = this.columnWidth(null) + 'px';
		nameCol.style.setProperty('--memo-print-width', printShare(this.columnWidth(null)));
		cols.set(NAME_COLUMN_KEY, nameCol);
		colgroup.appendChild(nameCol);
		for (const column of columns) {
			const col = el('col');
			col.style.width = this.columnWidth(column) + 'px';
			if (isPrinted(column)) col.style.setProperty('--memo-print-width', printShare(this.columnWidth(column)));
			cols.set(column.key, col);
			colgroup.appendChild(col);
		}
		colgroup.appendChild(el('col', 'memo-dataset-filler-col'));
		table.appendChild(colgroup);

		const thead = el('thead');
		const headRow = el('tr');
		const nameTh = el('th', 'memo-dataset-th memo-dataset-name');
		nameTh.appendChild(this.renderHeaderCell(this.t('app.memo.dataset.nameColumn', undefined, 'Name'), null, sort && !sort.key ? sort.dir : (sort ? null : 'asc')));
		nameTh.appendChild(this.renderResizer(null, nameCol, table));
		this.acceptColumnDrops(nameTh, null);
		headRow.appendChild(nameTh);
		for (const column of columns) {
			const th = el('th', 'memo-dataset-th' + (isPrinted(column) ? '' : ' is-noprint'));
			th.appendChild(this.renderHeaderCell(column.label || column.key, column, sort && sort.key === column.key ? sort.dir : null));
			th.appendChild(this.renderResizer(column, cols.get(column.key)!, table));
			this.acceptColumnDrops(th, column);
			headRow.appendChild(th);
		}
		headRow.appendChild(el('th', 'memo-dataset-th memo-dataset-filler'));
		thead.appendChild(headRow);
		table.appendChild(thead);

		const tbody = el('tbody');
		for (const row of this.sortedRows()) {
			const tr = el('tr');
			tr.dataset.path = row.path;
			const nameTd = el('td', 'memo-dataset-name');
			nameTd.appendChild(this.renderRowLink(row));
			nameTd.addEventListener('contextmenu', (e) => { e.preventDefault(); this.openRowMenu(e, row); });
			tr.appendChild(nameTd);
			for (const column of columns) {
				tr.appendChild(this.renderCell(row, column));
			}
			tr.appendChild(el('td', 'memo-dataset-filler'));
			tbody.appendChild(tr);
		}
		if (this.rows.length === 0 && !this.loading) {
			const tr = el('tr');
			const td = el('td', 'memo-dataset-empty', this.managed
				? this.t('app.memo.dataset.emptyManaged', undefined, 'No rows yet.')
				: this.t('app.memo.dataset.empty', undefined, 'No rows yet. Type a name below to add one.'));
			td.colSpan = columns.length + 2;
			tr.appendChild(td);
			tbody.appendChild(tr);
		}
		table.appendChild(tbody);

		if (!this.managed) {
			const tfoot = el('tfoot');
			const footRow = el('tr');
			const footTd = el('td');
			footTd.colSpan = columns.length + 2;
			footTd.appendChild(this.renderNewRowInput());
			footRow.appendChild(footTd);
			tfoot.appendChild(footRow);
			table.appendChild(tfoot);
		}

		wrap.appendChild(table);
		return wrap;
	}

	// The handle at a header cell's right edge: dragging it changes the
	// column's width live and stores it when the mouse is released.
	private renderResizer(column: DatasetProperty | null, col: HTMLTableColElement, table: HTMLTableElement): HTMLElement {
		const handle = el('span', 'memo-dataset-resizer');
		handle.title = this.t('app.memo.dataset.resize', undefined, 'Drag to resize');
		handle.addEventListener('mousedown', (e: MouseEvent) => {
			if (e.button !== 0) return;
			e.preventDefault();
			e.stopPropagation();
			const startX = e.clientX;
			const startWidth = this.columnWidth(column);
			let width = startWidth;
			table.classList.add('is-resizing');
			const onMove = (ev: MouseEvent) => {
				width = Math.max(MIN_COLUMN_WIDTH, Math.round(startWidth + ev.clientX - startX));
				col.style.width = width + 'px';
			};
			const onUp = () => {
				document.removeEventListener('mousemove', onMove);
				document.removeEventListener('mouseup', onUp);
				table.classList.remove('is-resizing');
				if (width === startWidth) return;
				const key = column ? column.key : NAME_COLUMN_KEY;
				this.setAttrs({ widths: { ...(this.attrs.widths || {}), [key]: width } });
			};
			document.addEventListener('mousemove', onMove);
			document.addEventListener('mouseup', onUp);
		});
		return handle;
	}

	// Let a header cell take a dragged column: dropped on the left half it
	// goes before the cell's column, on the right half after it. The name
	// column stays first, so a drop on it puts the column right after it.
	private acceptColumnDrops(th: HTMLElement, column: DatasetProperty | null): void {
		const isColumnDrag = (e: DragEvent) => !!e.dataTransfer && Array.from(e.dataTransfer.types).includes(COLUMN_DRAG_TYPE);
		th.addEventListener('dragover', (e: DragEvent) => {
			if (!isColumnDrag(e)) return;
			e.preventDefault();
			e.stopPropagation();
			e.dataTransfer!.dropEffect = 'move';
			th.classList.add('is-drop-target');
		});
		th.addEventListener('dragleave', (e: DragEvent) => {
			if (!th.contains(e.relatedTarget as globalThis.Node | null)) th.classList.remove('is-drop-target');
		});
		th.addEventListener('drop', (e: DragEvent) => {
			if (!isColumnDrag(e)) return;
			e.preventDefault();
			e.stopPropagation();
			th.classList.remove('is-drop-target');
			const key = e.dataTransfer!.getData(COLUMN_DRAG_TYPE);
			if (!key || (column && column.key === key)) return;
			const order = this.orderedColumns().map(p => p.key).filter(k => k !== key);
			let at: number;
			if (!column) {
				at = 0;
			} else {
				const rect = th.getBoundingClientRect();
				const after = e.clientX > rect.left + rect.width / 2;
				at = order.indexOf(column.key) + (after ? 1 : 0);
			}
			order.splice(at, 0, key);
			this.setAttrs({ order });
		});
	}

	private renderRowLink(row: Row): HTMLElement {
		const link = el('a', 'memo-dataset-link', row.title);
		link.href = '#';
		link.title = row.path;
		link.addEventListener('click', (e) => { e.preventDefault(); this.host.openPath(row.path); });
		return link;
	}

	// The "+ New row" input: Enter creates a memo in the folder, with the
	// given column preset (a board lane's value, '' in its "No value" lane; a
	// calendar day).
	private renderNewRowInput(preset?: { column: DatasetProperty; text: string }, placeholder?: string): HTMLInputElement {
		const input = el('input', 'memo-dataset-new-row');
		input.type = 'text';
		input.placeholder = placeholder || this.t('app.memo.dataset.newRow', undefined, '+ New row');
		input.addEventListener('keydown', (e) => {
			if (e.key !== 'Enter') return;
			e.preventDefault();
			const title = input.value.trim();
			if (!title) return;
			input.disabled = true;
			void this.createRow(title, preset).then(() => {
				input.value = '';
			}).catch((err: any) => {
				this.error = err?.message || String(err);
				this.render();
			}).finally(() => {
				input.disabled = false;
				input.focus();
			});
		});
		return input;
	}

	// A header cell: the label, the sort indicator, the column menu on click;
	// a value column can be dragged to another position.
	private renderHeaderCell(label: string, column: DatasetProperty | null, dir: 'asc' | 'desc' | null): HTMLElement {
		const cell = el('div', 'memo-dataset-head');
		if (column) cell.appendChild(icon(columnIcon(column) + ' memo-dataset-head-icon'));
		const text = el('span', 'memo-dataset-head-label', label);
		if (column) text.title = `${column.name} (${column.type}${column.multiple ? '[]' : ''})`;
		cell.appendChild(text);
		if (dir) cell.appendChild(icon(dir === 'asc' ? 'bi-sort-down-alt memo-dataset-sort' : 'bi-sort-up memo-dataset-sort'));
		cell.addEventListener('click', (e) => this.openColumnMenu(e, column));
		if (column) {
			cell.draggable = true;
			cell.addEventListener('dragstart', (e: DragEvent) => {
				if (!e.dataTransfer) return;
				e.dataTransfer.setData(COLUMN_DRAG_TYPE, column.key);
				e.dataTransfer.effectAllowed = 'move';
				cell.classList.add('is-dragging');
			});
			cell.addEventListener('dragend', () => cell.classList.remove('is-dragging'));
		}
		return cell;
	}

	private renderCell(row: Row, column: DatasetProperty): HTMLElement {
		const td = el('td', 'memo-dataset-cell' + (isPrinted(column) ? '' : ' is-noprint'));
		td.dataset.column = column.key;
		const stored = row.values[column.name];
		if (column.type === 'BOOLEAN') {
			const box = el('input');
			box.type = 'checkbox';
			box.checked = stored ? (stored.value === true || stored.value === 'true') : false;
			box.addEventListener('change', () => {
				// Unchecked is no value, except in a required column, which
				// stores false.
				void this.writeCell(row, column, box.checked ? 'true' : (column.required ? 'false' : ''), td);
			});
			td.appendChild(box);
			return td;
		}
		td.appendChild(this.renderValue(column, stored));
		td.tabIndex = 0;
		td.addEventListener('click', () => this.startCellEdit(row, column, td));
		td.addEventListener('keydown', (e) => {
			// Only on the cell itself: the Enter that commits its editor comes
			// through here too, and would open it again.
			if (e.key === 'Enter' && e.target === td && !this.editingCell) { e.preventDefault(); this.startCellEdit(row, column, td); }
		});
		return td;
	}

	// A value as a chip, tinted with the choice's swatch when it has one.
	private renderChip(text: string, color: string): HTMLElement {
		const chip = el('span', 'memo-dataset-chip', text);
		const key = swatchKeyOf(color);
		if (key) {
			chip.style.backgroundColor = SWATCH_HIGHLIGHT_COLOR_MAP[key];
			chip.style.color = CHIP_TEXT_COLOR;
			chip.dataset.color = key;
		}
		return chip;
	}

	private renderValue(column: DatasetProperty, stored: Row['values'][string] | undefined): HTMLElement {
		const span = el('span', 'memo-dataset-value');
		if (!stored) {
			span.classList.add('is-empty');
			return span;
		}
		const raw: any[] = stored.values ? stored.values : [stored.value];
		const choices = new Map(column.choices.map(c => [c.value, c]));
		const parts = raw.filter(v => v != null && v !== '').map(v => ({ value: String(v), text: this.formatValue(column, v, choices) }));
		if (parts.length === 0) {
			span.classList.add('is-empty');
			return span;
		}
		if (column.choices.length > 0 || column.multiple) {
			for (const part of parts) span.appendChild(this.renderChip(part.text, choices.get(part.value)?.color || ''));
		} else {
			span.textContent = parts.map(p => p.text).join(', ');
		}
		return span;
	}

	private formatValue(column: DatasetProperty, value: any, choices: Map<string, { value: string; label: string }>): string {
		switch (column.type) {
			case 'DATE':
				return Dates.format(value, { format: 'datetime', locale: this.host.locale() || undefined, timeZone: this.host.timeZone() }) || String(value);
			case 'BOOLEAN':
				return value === true || value === 'true' ? '✓' : '';
			default: {
				const choice = choices.get(String(value));
				return choice ? (choice.label || choice.value) : String(value);
			}
		}
	}

	// ---- board view ----

	private renderBoard(): HTMLElement {
		const column = this.groupColumn();
		const board = el('div', 'memo-dataset-board');
		if (!column) {
			const msg = el('div', 'memo-dataset-message');
			msg.appendChild(icon('bi-info-circle me-1'));
			msg.appendChild(document.createTextNode(this.groupableColumns().length === 0
				? this.t('app.memo.dataset.board.noColumn', undefined, 'A board needs a text column with choices to group by. Add one in the Inspector.')
				: this.t('app.memo.dataset.board.pickColumn', undefined, 'Choose the column to group by.')));
			board.appendChild(msg);
			return board;
		}
		// Lanes: the column's choices in their declared order, then any value
		// in use that is not a choice, then a lane for rows without a value.
		const choices = new Map(column.choices.map(c => [c.value, c]));
		const laneValues: string[] = column.choices.map(c => c.value);
		for (const row of this.rows) {
			for (const v of this.valuesOf(row, column)) if (!laneValues.includes(v)) laneValues.push(v);
		}
		const lanes: { value: string | null; label: string; color: string }[] = laneValues.map(v => {
			const choice = choices.get(v);
			return { value: v, label: choice ? (choice.label || v) : v, color: choice?.color || '' };
		});
		lanes.push({ value: null, label: this.t('app.memo.dataset.board.none', undefined, 'No value'), color: '' });

		const sorted = this.sortedRows();
		const cardColumns = this.visibleColumns().filter(p => p.key !== column.key).slice(0, 3);
		for (const lane of lanes) {
			const laneRows = sorted.filter(r => {
				const v = this.valuesOf(r, column)[0] ?? null;
				return v === lane.value;
			});
			if (lane.value === null && laneRows.length === 0) continue;
			const laneEl = el('div', 'memo-dataset-lane');
			laneEl.dataset.value = lane.value ?? '';
			const head = el('div', 'memo-dataset-lane-head');
			head.appendChild(this.renderChip(lane.label, lane.color));
			head.appendChild(el('span', 'memo-dataset-lane-count', String(laneRows.length)));
			laneEl.appendChild(head);
			const cards = el('div', 'memo-dataset-cards');
			for (const row of laneRows) cards.appendChild(this.renderCard(row, cardColumns));
			laneEl.appendChild(cards);
			if (!this.managed) laneEl.appendChild(this.renderNewRowInput(
				{ column, text: lane.value ?? '' },
				this.t('app.memo.dataset.board.newRow', undefined, '+ New'),
			));
			// The "No value" lane of a required column takes no cards: a drop
			// there would delete the value.
			if (lane.value !== null || !column.required) {
				this.acceptRowDrops(laneEl, (row) => {
					if ((this.valuesOf(row, column)[0] ?? null) === lane.value) return Promise.resolve();
					return this.storeValue(row, column, lane.value ?? '');
				});
			}
			board.appendChild(laneEl);
		}
		return board;
	}

	private renderCard(row: Row, columns: DatasetProperty[]): HTMLElement {
		const card = el('div', 'memo-dataset-card');
		card.draggable = !this.managed;
		card.appendChild(this.renderRowLink(row));
		for (const column of columns) {
			const stored = row.values[column.name];
			if (!stored) continue;
			const value = this.renderValue(column, stored);
			if (value.classList.contains('is-empty')) continue;
			const line = el('div', 'memo-dataset-card-field' + (isPrinted(column) ? '' : ' is-noprint'));
			line.appendChild(el('span', 'memo-dataset-card-label', (column.label || column.key) + ' '));
			line.appendChild(value);
			card.appendChild(line);
		}
		if (!this.managed) this.makeRowDraggable(card, row);
		card.addEventListener('contextmenu', (e) => { e.preventDefault(); this.openRowMenu(e, row); });
		return card;
	}

	private makeRowDraggable(element: HTMLElement, row: Row): void {
		element.addEventListener('dragstart', (e: DragEvent) => {
			if (!e.dataTransfer) return;
			e.dataTransfer.setData(ROW_DRAG_TYPE, row.path);
			e.dataTransfer.effectAllowed = 'move';
			element.classList.add('is-dragging');
		});
		element.addEventListener('dragend', () => element.classList.remove('is-dragging'));
	}

	// Let a lane or a day take a dragged row. The memo's own drag-over handler
	// sits above the block and would refuse the drop, so propagation stops
	// here for our payload.
	private acceptRowDrops(target: HTMLElement, onDrop: (row: Row) => Promise<void>): void {
		if (this.managed) return;
		const isRowDrag = (e: DragEvent) => !!e.dataTransfer && Array.from(e.dataTransfer.types).includes(ROW_DRAG_TYPE);
		target.addEventListener('dragover', (e: DragEvent) => {
			if (!isRowDrag(e)) return;
			e.preventDefault();
			e.stopPropagation();
			e.dataTransfer!.dropEffect = 'move';
			target.classList.add('is-drop-target');
		});
		target.addEventListener('dragleave', (e: DragEvent) => {
			if (!target.contains(e.relatedTarget as globalThis.Node | null)) target.classList.remove('is-drop-target');
		});
		target.addEventListener('drop', (e: DragEvent) => {
			if (!isRowDrag(e)) return;
			e.preventDefault();
			e.stopPropagation();
			target.classList.remove('is-drop-target');
			const path = e.dataTransfer!.getData(ROW_DRAG_TYPE);
			const row = this.rows.find(r => r.path === path);
			if (!row) return;
			void onDrop(row).then(() => this.render()).catch((err: any) => {
				this.error = err?.message || String(err);
				this.render();
			});
		});
	}

	// ---- calendar view ----

	private todayString(): string {
		return Dates.toZonedInputValue(new Date(), this.host.timeZone()).slice(0, 10);
	}

	private currentMonth(): string {
		return this.month || this.todayString().slice(0, 7);
	}

	private shiftMonth(delta: number): void {
		const [y, m] = this.currentMonth().split('-').map(Number);
		const d = new Date(Date.UTC(y, m - 1 + delta, 1));
		this.month = d.toISOString().slice(0, 7);
		this.render();
	}

	private monthLabel(month: string): string {
		const [y, m] = month.split('-').map(Number);
		return new Intl.DateTimeFormat(this.host.locale() || undefined, { year: 'numeric', month: 'long', timeZone: 'UTC' })
			.format(new Date(Date.UTC(y, m - 1, 1)));
	}

	private renderCalendar(): HTMLElement {
		const column = this.dateColumn();
		const cal = el('div', 'memo-dataset-calendar');
		if (!column) {
			const msg = el('div', 'memo-dataset-message');
			msg.appendChild(icon('bi-info-circle me-1'));
			msg.appendChild(document.createTextNode(this.dateColumns().length === 0
				? this.t('app.memo.dataset.calendar.noColumn', undefined, 'A calendar needs a date column. Add one in the Inspector.')
				: this.t('app.memo.dataset.calendar.pickColumn', undefined, 'Choose the date column.')));
			cal.appendChild(msg);
			return cal;
		}
		const tz = this.host.timeZone();
		const locale = this.host.locale() || undefined;
		const today = this.todayString();
		const month = this.currentMonth();
		const [y, m] = month.split('-').map(Number);
		const firstOfMonth = Date.UTC(y, m - 1, 1);
		const lastOfMonth = Date.UTC(y, m, 0);
		const DAY = 86400000;
		const gridStart = firstOfMonth - new Date(firstOfMonth).getUTCDay() * DAY;
		const gridEnd = lastOfMonth + (6 - new Date(lastOfMonth).getUTCDay()) * DAY;

		// Rows by the day of each of their dates, in the user's time zone.
		const byDay = new Map<string, { row: Row; iso: string }[]>();
		const undated: Row[] = [];
		for (const row of this.sortedRows()) {
			const values = this.valuesOf(row, column);
			if (values.length === 0) { undated.push(row); continue; }
			for (const iso of values) {
				const local = Dates.toZonedInputValue(iso, tz);
				if (!local) continue;
				const day = local.slice(0, 10);
				if (!byDay.has(day)) byDay.set(day, []);
				byDay.get(day)!.push({ row, iso });
			}
		}

		const weekdayFormat = new Intl.DateTimeFormat(locale, { weekday: 'short', timeZone: 'UTC' });
		const grid = el('div', 'memo-dataset-grid');
		for (let i = 0; i < 7; i++) {
			// 2024-06-02 is a Sunday.
			grid.appendChild(el('div', 'memo-dataset-weekday', weekdayFormat.format(new Date(Date.UTC(2024, 5, 2 + i)))));
		}
		for (let t = gridStart; t <= gridEnd; t += DAY) {
			const day = dayString(t);
			const cell = el('div', 'memo-dataset-day'
				+ (day.slice(0, 7) !== month ? ' is-outside' : '')
				+ (day === today ? ' is-today' : ''));
			cell.dataset.day = day;
			const head = el('div', 'memo-dataset-day-head');
			head.appendChild(el('span', 'memo-dataset-day-number', String(new Date(t).getUTCDate())));
			const add = el('button', 'memo-dataset-day-add');
			add.type = 'button';
			add.title = this.t('app.memo.dataset.calendar.newRow', undefined, 'New row on this day');
			add.appendChild(icon('bi-plus'));
			add.addEventListener('click', () => {
				const existing = cell.querySelector('input.memo-dataset-new-row') as HTMLInputElement | null;
				if (existing) { existing.focus(); return; }
				const input = this.renderNewRowInput({ column, text: `${day}T00:00` }, this.t('app.memo.dataset.calendar.newRowPlaceholder', undefined, 'Name, Enter'));
				input.classList.add('memo-dataset-day-input');
				input.addEventListener('keydown', (e) => { if (e.key === 'Escape') input.remove(); });
				input.addEventListener('blur', () => { if (!input.value) input.remove(); });
				cell.appendChild(input);
				input.focus();
			});
			head.appendChild(add);
			cell.appendChild(head);
			for (const entry of byDay.get(day) || []) {
				cell.appendChild(this.renderEvent(entry.row, entry.iso, column));
			}
			this.acceptRowDrops(cell, (row) => this.moveRowToDay(row, column, day));
			grid.appendChild(cell);
		}
		cal.appendChild(grid);

		if (undated.length > 0) {
			const tray = el('div', 'memo-dataset-undated');
			tray.appendChild(el('span', 'memo-dataset-undated-label', this.t('app.memo.dataset.calendar.undated', { count: undated.length }, `No date (${undated.length})`)));
			for (const row of undated) {
				const chip = el('span', 'memo-dataset-event');
				chip.draggable = !column.multiple;
				chip.appendChild(this.renderRowLink(row));
				if (!column.multiple) this.makeRowDraggable(chip, row);
				chip.addEventListener('contextmenu', (e) => { e.preventDefault(); this.openRowMenu(e, row); });
				tray.appendChild(chip);
			}
			cal.appendChild(tray);
		}
		return cal;
	}

	private renderEvent(row: Row, iso: string, column: DatasetProperty): HTMLElement {
		const chip = el('div', 'memo-dataset-event');
		const local = Dates.toZonedInputValue(iso, this.host.timeZone());
		const time = local.slice(11, 16);
		if (time && time !== '00:00') chip.appendChild(el('span', 'memo-dataset-event-time', time + ' '));
		chip.appendChild(this.renderRowLink(row));
		// A row with several dates cannot be moved by dragging one of them.
		if (!column.multiple && !this.managed) {
			chip.draggable = true;
			this.makeRowDraggable(chip, row);
		}
		chip.addEventListener('contextmenu', (e) => { e.preventDefault(); this.openRowMenu(e, row); });
		return chip;
	}

	// Put the row on `day`, keeping its time of day (midnight when it had none).
	private moveRowToDay(row: Row, column: DatasetProperty, day: string): Promise<void> {
		const current = this.valuesOf(row, column)[0];
		const time = current ? (Dates.toZonedInputValue(current, this.host.timeZone()).slice(11, 16) || '00:00') : '00:00';
		return this.storeValue(row, column, `${day}T${time}`);
	}

	// ---- chart view ----

	private chartKind(): ChartKind {
		const kind = this.attrs.chart;
		return (CHART_KINDS as readonly string[]).includes(kind) ? kind : DEFAULT_CHART_KIND;
	}

	private columnByKey(key: string, candidates: DatasetProperty[]): DatasetProperty | null {
		return key ? candidates.find(p => p.key === key) || null : null;
	}

	private chartXColumns(kind: ChartKind): DatasetProperty[] {
		return chartXColumns(kind, this.dataset?.properties || []);
	}

	private chartYColumns(): DatasetProperty[] {
		return chartYColumns(this.dataset?.properties || []);
	}

	private chartSeriesColumns(kind: ChartKind): DatasetProperty[] {
		return chartSeriesColumns(kind, this.dataset?.properties || []);
	}

	private chartDateColumns(): DatasetProperty[] {
		return chartDateColumns(this.dataset?.properties || []);
	}

	// The chart as configured, with columns that no longer fit the kind (a
	// text column under a scatter, say) dropped.
	private chartSpec(): ChartSpec {
		const attrs = this.attrs;
		const kind = this.chartKind();
		const y = this.columnByKey(attrs.y, this.chartYColumns());
		const dates = kind === 'gantt' ? this.chartDateColumns() : [];
		return {
			kind,
			x: this.columnByKey(attrs.x, this.chartXColumns(kind)),
			y,
			// A value column is aggregated; "count" belongs to no column.
			agg: y ? ((AGGREGATES as readonly string[]).includes(attrs.agg) && attrs.agg !== 'count' ? attrs.agg : 'sum') : 'count',
			series: this.columnByKey(attrs.series, this.chartSeriesColumns(kind)),
			bucket: (BUCKETS as readonly string[]).includes(attrs.bucket) ? attrs.bucket : DEFAULT_BUCKET,
			start: this.columnByKey(attrs.start, dates),
			end: this.columnByKey(attrs.end, dates),
		};
	}

	// Columns for a chart kind when the stored ones do not fit it: the first
	// usable X column, for a scatter a second number column as Y, and for a
	// Gantt chart the first two date columns as start and end.
	private chartDefaults(kind: ChartKind): Partial<DatasetViewAttrs> {
		const patch: Partial<DatasetViewAttrs> = {};
		if (kind === 'gantt') {
			const dates = this.chartDateColumns();
			const start = this.columnByKey(this.attrs.start, dates) || dates[0] || null;
			if (start && start.key !== this.attrs.start) patch.start = start.key;
			const ends = dates.filter(p => p.key !== start?.key);
			if (!this.columnByKey(this.attrs.end, dates) && ends.length > 0) patch.end = ends[0].key;
			return patch;
		}
		const xs = this.chartXColumns(kind);
		let x = this.columnByKey(this.attrs.x, xs);
		if (!x && xs.length > 0) {
			// A chart of counts over a choice column is the most likely want;
			// then any text or date column; then whatever there is.
			x = xs.find(p => p.type === 'STRING' && p.choices.length > 0) || xs.find(p => !isNumericColumn(p)) || xs[0];
			patch.x = x.key;
		}
		if (kind === 'scatter') {
			const ys = this.chartYColumns().filter(p => p.key !== (x ? x.key : this.attrs.x));
			if (!this.columnByKey(this.attrs.y, ys) && ys.length > 0) patch.y = ys[0].key;
		}
		return patch;
	}

	private switchChartKind(kind: ChartKind): void {
		if (kind === this.chartKind()) return;
		this.setAttrs({ chart: kind, ...this.chartDefaults(kind) });
	}

	// A picker in the header: a caption, the current choice, a menu of items.
	private renderOptionPicker(caption: string, current: string, items: { id: string; label: string; icon?: string }[], currentId: string, choose: (id: string) => void): HTMLElement {
		const btn = el('button', 'wt wt-slim wt-primary memo-dataset-btn memo-dataset-picker');
		btn.type = 'button';
		if (caption) btn.appendChild(el('span', 'memo-dataset-picker-caption', caption + ': '));
		btn.appendChild(el('span', undefined, current || '—'));
		btn.appendChild(icon('bi-chevron-down ms-1'));
		btn.addEventListener('click', () => {
			const popup = this.host.popup();
			if (!popup || items.length === 0) return;
			const handle = popup.open({
				anchor: anchorOf(btn),
				placement: 'bottom-start',
				minWidth: 180,
				items: items.map(i => ({ id: i.id, label: i.label, icon: i.icon ? 'bi ' + i.icon : undefined, selected: i.id === currentId })),
			});
			handle.result.then((id: string | null) => { if (id != null) choose(String(id)); });
		});
		return btn;
	}

	// The chart's controls in the header: kind, X column, value (count or a
	// number column with its aggregate), series column, date bucket. Each
	// picker offers only the columns whose type fits its role.
	private renderChartControls(header: HTMLElement): void {
		const spec = this.chartSpec();
		const kind = spec.kind;
		const none = this.t('app.memo.dataset.chart.none', undefined, 'None');
		const kindLabel = (k: ChartKind) => this.t('app.memo.dataset.chart.type.' + k, undefined, k);
		header.appendChild(this.renderOptionPicker('', kindLabel(kind),
			CHART_KINDS.map(k => ({ id: k, label: kindLabel(k), icon: CHART_ICONS[k] })), kind,
			id => this.switchChartKind(id as ChartKind)));

		if (kind === 'gantt') {
			// Where the bars start and end: two date columns.
			const dates = this.chartDateColumns();
			const items = dates.map(p => ({ id: p.key, label: p.label || p.key, icon: columnIcon(p) }));
			header.appendChild(this.renderOptionPicker(
				this.t('app.memo.dataset.chart.start', undefined, 'Start'),
				spec.start ? (spec.start.label || spec.start.key) : '',
				items, spec.start?.key || '',
				key => this.setAttrs({ start: key })));
			header.appendChild(this.renderOptionPicker(
				this.t('app.memo.dataset.chart.end', undefined, 'End'),
				spec.end ? (spec.end.label || spec.end.key) : '',
				items, spec.end?.key || '',
				key => this.setAttrs({ end: key })));
		} else if (kind !== 'number') {
			const xs = this.chartXColumns(kind);
			header.appendChild(this.renderOptionPicker(
				this.t('app.memo.dataset.chart.x', undefined, 'X axis'),
				spec.x ? (spec.x.label || spec.x.key) : '',
				xs.map(p => ({ id: p.key, label: p.label || p.key, icon: columnIcon(p) })), spec.x?.key || '',
				key => this.setAttrs({ x: key })));
		}

		if (kind !== 'gantt') {
			const ys = this.chartYColumns().filter(p => kind !== 'scatter' || p.key !== spec.x?.key);
			const countLabel = this.t('app.memo.dataset.chart.agg.count', undefined, 'Count');
			const yItems = (kind === 'scatter' ? [] : [{ id: '', label: countLabel, icon: 'bi-hash' }])
				.concat(ys.map(p => ({ id: p.key, label: p.label || p.key, icon: columnIcon(p) })));
			header.appendChild(this.renderOptionPicker(
				this.t('app.memo.dataset.chart.y', undefined, 'Value'),
				spec.y ? (spec.y.label || spec.y.key) : (kind === 'scatter' ? '' : countLabel),
				yItems, spec.y?.key || '',
				key => this.setAttrs({ y: key, agg: key && this.attrs.agg !== 'count' ? this.attrs.agg : (key ? 'sum' : 'count') })));
		}

		if (spec.y && kind !== 'scatter' && kind !== 'gantt') {
			const aggLabel = (a: Aggregate) => this.t('app.memo.dataset.chart.agg.' + a, undefined, a);
			const aggs = AGGREGATES.filter(a => a !== 'count');
			header.appendChild(this.renderOptionPicker('', aggLabel(spec.agg),
				aggs.map(a => ({ id: a, label: aggLabel(a) })), spec.agg,
				id => this.setAttrs({ agg: id as Aggregate })));
		}

		const seriesColumns = this.chartSeriesColumns(kind).filter(p => p.key !== spec.x?.key);
		if (seriesColumns.length > 0) {
			header.appendChild(this.renderOptionPicker(
				this.t('app.memo.dataset.chart.series', undefined, 'Split by'),
				spec.series ? (spec.series.label || spec.series.key) : none,
				[{ id: '', label: none }].concat(seriesColumns.map(p => ({ id: p.key, label: p.label || p.key, icon: columnIcon(p) }))), spec.series?.key || '',
				key => this.setAttrs({ series: key })));
		}

		if (spec.x && spec.x.type === 'DATE' && kind !== 'scatter') {
			const bucketLabel = (b: Bucket) => this.t('app.memo.dataset.chart.bucket.' + b, undefined, b);
			header.appendChild(this.renderOptionPicker(
				this.t('app.memo.dataset.chart.bucket', undefined, 'Interval'),
				bucketLabel(spec.bucket), BUCKETS.map(b => ({ id: b, label: bucketLabel(b) })), spec.bucket,
				id => this.setAttrs({ bucket: id as Bucket })));
		}
	}

	private destroyChart(): void {
		if (!this.chart) return;
		try { this.chart.destroy(); } catch { /* a detached canvas */ }
		this.chart = null;
	}

	private renderChart(): HTMLElement {
		const box = el('div', 'memo-dataset-chart');
		box.dataset.kind = this.chartKind();
		const spec = this.chartSpec();
		const ctx = { t: (k: string, p?: Record<string, any>, f?: string) => this.t(k, p, f), locale: this.host.locale() || undefined, timeZone: this.host.timeZone() };

		const note = (text: string): HTMLElement => {
			const msg = el('div', 'memo-dataset-message');
			msg.appendChild(icon('bi-info-circle me-1'));
			msg.appendChild(document.createTextNode(text));
			box.appendChild(msg);
			return box;
		};
		if (spec.kind === 'scatter') {
			if (!spec.x || !spec.y) {
				return note(this.chartYColumns().length < 2
					? this.t('app.memo.dataset.chart.scatterNeedsNumbers', undefined, 'A scatter chart needs two number columns. Add them in the Inspector.')
					: this.t('app.memo.dataset.chart.pickColumns', undefined, 'Choose the columns for the X axis and the value.'));
			}
		} else if (spec.kind === 'gantt') {
			if (!spec.start || !spec.end) {
				return note(this.chartDateColumns().length === 0
					? this.t('app.memo.dataset.chart.ganttNeedsDates', undefined, 'A Gantt chart needs date columns for the start and the end. Add them in the Inspector.')
					: this.t('app.memo.dataset.chart.pickDates', undefined, 'Choose the columns for the start and the end.'));
			}
		} else if (spec.kind !== 'number' && !spec.x) {
			return note(this.chartXColumns(spec.kind).length === 0
				? this.t('app.memo.dataset.chart.noColumn', undefined, 'A chart needs a column for the X axis. Add one in the Inspector.')
				: this.t('app.memo.dataset.chart.pickColumn', undefined, 'Choose the column for the X axis.'));
		}

		// A Gantt chart draws the rows one by one, in the block's sort order;
		// the other kinds aggregate them, so their order does not matter.
		const model = buildChartModel(spec, spec.kind === 'gantt' ? this.sortedRows() : this.rows, ctx);

		if (spec.kind === 'number') {
			const tile = el('div', 'memo-dataset-number');
			tile.appendChild(el('div', 'memo-dataset-number-value', formatChartNumber(model.total, ctx.locale)));
			tile.appendChild(el('div', 'memo-dataset-number-label', chartValueLabel(spec, ctx)));
			box.appendChild(tile);
			return box;
		}

		if (this.rows.length === 0 && !this.loading) {
			return note(this.t('app.memo.dataset.chart.noRows', undefined, 'No rows to chart yet.'));
		}

		const canvasBox = el('div', 'memo-dataset-canvas');
		const canvas = el('canvas');
		canvas.setAttribute('role', 'img');
		canvas.setAttribute('aria-label', `${model.valueLabel}${spec.x ? ' · ' + (spec.x.label || spec.x.key) : ''}`);
		canvasBox.appendChild(canvas);
		// A Gantt chart is as tall as its rows, with room for the time axis
		// and, with several series, the legend; the other kinds have a fixed
		// height from the stylesheet.
		if (spec.kind === 'gantt') {
			canvasBox.style.height = Math.max(GANTT_MIN_HEIGHT, GANTT_AXIS_HEIGHT + model.labels.length * GANTT_ROW_HEIGHT + (model.bars.length >= 2 ? GANTT_LEGEND_HEIGHT : 0)) + 'px';
		}
		box.appendChild(canvasBox);
		// The chart is created once the canvas is in the document, so Chart.js
		// measures a laid-out box rather than a detached one.
		requestAnimationFrame(() => {
			if (this.destroyed || !canvas.isConnected) return;
			this.destroyChart();
			try {
				this.chart = new Chart(canvas, buildChartConfig(model, resolveChartTheme(), ctx) as ChartConfiguration);
			} catch (e: any) {
				canvasBox.replaceChildren(el('div', 'memo-dataset-message text-danger', e?.message || String(e)));
			}
		});
		if (model.skipped > 0) {
			box.appendChild(el('div', 'memo-dataset-chart-note', this.t('app.memo.dataset.chart.skipped', { count: model.skipped }, `${model.skipped} rows without a value are not shown`)));
		}
		return box;
	}

	// ---- cell editing ----

	private startCellEdit(row: Row, column: DatasetProperty, td: HTMLElement): void {
		if (this.managed) return;
		if (this.editingCell) return;
		this.editingCell = { rowPath: row.path, name: column.name };
		const stored = row.values[column.name];
		const current: any[] = stored ? (stored.values ? stored.values : [stored.value]) : [];
		td.replaceChildren();
		td.classList.add('is-editing');

		let input: HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement;
		// What the editor showed when it opened: leaving it untouched writes
		// nothing.
		let initial = '';
		let multiline = false;
		const fitHeight = (area: HTMLTextAreaElement) => {
			area.style.height = 'auto';
			area.style.height = area.scrollHeight + 'px';
		};
		const finish = (commit: boolean) => {
			if (!this.editingCell) return;
			this.editingCell = null;
			td.classList.remove('is-editing');
			// A date left filled in by half reads as '', which is not the wish
			// to empty the cell.
			if (input.validity.badInput) commit = false;
			// A required column is never emptied: committing nothing leaves the
			// cell as it was.
			if (commit && input.value !== initial && !(column.required && this.toPropertyValue(column, input.value) == null)) {
				void this.writeCell(row, column, input.value, td);
			} else {
				td.replaceChildren(this.renderValue(column, row.values[column.name]));
			}
			if (this.reloadPending) {
				this.reloadPending = false;
				this.scheduleReload();
			}
		};

		if (column.choices.length > 0 && !column.multiple) {
			const select = el('select', 'wt memo-dataset-input');
			const value = current[0] != null ? String(current[0]) : '';
			// A required column offers no empty choice. A cell that has no value
			// yet still shows one, since the select has to show that state, but
			// it cannot be picked.
			if (!column.required || value === '') {
				const none = el('option', undefined, '');
				none.value = '';
				if (column.required) {
					none.disabled = true;
					none.hidden = true;
				}
				select.appendChild(none);
			}
			for (const c of column.choices) {
				const opt = el('option', undefined, c.label || c.value);
				opt.value = c.value;
				select.appendChild(opt);
			}
			// A stored value that is no longer a choice stays selectable, so
			// closing the select without picking anything keeps it.
			if (value !== '' && !column.choices.some(c => c.value === value)) {
				const opt = el('option', undefined, value);
				opt.value = value;
				select.appendChild(opt);
			}
			select.value = value;
			select.addEventListener('change', () => finish(true));
			input = select;
		} else if (column.type === 'DATE') {
			const date = el('input', 'wt memo-dataset-input');
			date.type = 'datetime-local';
			date.value = current[0] ? (Dates.toZonedInputValue(String(current[0]), this.host.timeZone()) || '') : '';
			// No 'change' listener: it fires on every key that leaves a whole
			// date, long before the typing is over. Enter or leaving commits.
			input = date;
		} else if (column.type === 'LONG' || column.type === 'DOUBLE' || column.type === 'DECIMAL') {
			const num = el('input', 'wt memo-dataset-input');
			num.type = 'number';
			if (column.type !== 'LONG') num.step = 'any';
			num.value = current[0] != null ? String(current[0]) : '';
			input = num;
		} else {
			// A textarea as tall as its text: it wraps the way the cell shows
			// the value, so the row keeps its height when the editor opens.
			const text = el('textarea', 'wt memo-dataset-input');
			text.rows = 1;
			text.value = current.filter(v => v != null).map(String).join(column.multiple ? ', ' : '');
			if (column.multiple) text.placeholder = this.t('app.memo.dataset.multiplePlaceholder', undefined, 'value, value, …');
			text.addEventListener('input', () => fitHeight(text));
			// Only a single text value holds line breaks.
			multiline = column.type === 'STRING' && !column.multiple;
			input = text;
		}
		input.addEventListener('keydown', (e: KeyboardEvent) => {
			// Keys that belong to an input method composing text are not ours.
			if (e.isComposing) return;
			if (e.key === 'Enter') {
				// Shift+Enter breaks the line where the value can hold one.
				if (e.shiftKey && multiline) return;
				e.preventDefault();
				finish(true);
			}
			else if (e.key === 'Escape') { e.preventDefault(); finish(false); }
			// Within a date, Tab moves from the year to the month and so on;
			// leaving the last part is a blur.
			else if (e.key === 'Tab' && column.type !== 'DATE') { finish(true); }
		});
		input.addEventListener('blur', () => finish(true));
		initial = input.value;
		td.appendChild(input);
		if (input instanceof HTMLTextAreaElement) fitHeight(input);
		input.focus();
		if (input instanceof HTMLTextAreaElement) input.select();
	}

	// Store one cell and repaint it.
	private async writeCell(row: Row, column: DatasetProperty, text: string, td: HTMLElement): Promise<void> {
		td.classList.add('is-saving');
		try {
			await this.storeValue(row, column, text);
			td.classList.remove('is-error');
			td.title = '';
		} catch (e: any) {
			td.classList.add('is-error');
			td.title = e?.message || String(e);
		} finally {
			td.classList.remove('is-saving');
			if (column.type !== 'BOOLEAN') td.replaceChildren(this.renderValue(column, row.values[column.name]));
		}
	}

	// Store one value on a row. The input's text is turned into a typed value
	// by the column's type; an empty text deletes the property. The row model
	// is updated to match, and the node watch confirms it later.
	private async storeValue(row: Row, column: DatasetProperty, text: string): Promise<void> {
		const value = this.toPropertyValue(column, text);
		const content = this.host.api().content;
		const result = await content.setProperties(row.path, [{ name: column.name, value } as PropertyInput]);
		const errors = result?.errors || [];
		if (errors.length > 0) {
			throw new Error(errors.map((e: any) => e.message).join('; '));
		}
		if (value == null) {
			delete row.values[column.name];
		} else {
			const parsed = this.toLocalValue(column, text);
			row.values[column.name] = { type: column.type, value: parsed.values ? null : parsed.value, values: parsed.values };
		}
	}

	private splitMultiple(text: string): string[] {
		return text.split(/[,\n]/).map(s => s.trim()).filter(s => s !== '');
	}

	private toPropertyValue(column: DatasetProperty, text: string): any | null {
		return this.toTypedValue(column, column.multiple ? this.splitMultiple(text) : [text]);
	}

	private toTypedValue(column: DatasetProperty, items: string[]): any | null {
		const trimmed = (items[0] || '').trim();
		if (column.multiple) {
			if (items.length === 0) return null;
			switch (column.type) {
				case 'LONG': return { longArrayValue: items.map(Number) };
				case 'DOUBLE': return { doubleArrayValue: items.map(Number) };
				case 'DECIMAL': return { decimalArrayValue: items };
				case 'BOOLEAN': return { booleanArrayValue: items.map(s => s === 'true') };
				case 'DATE': return { dateArrayValue: items.map(s => this.toISO(s)) };
				default: return { stringArrayValue: items };
			}
		}
		if (trimmed === '') return null;
		switch (column.type) {
			case 'LONG': return { longValue: Number(trimmed) };
			case 'DOUBLE': return { doubleValue: Number(trimmed) };
			case 'DECIMAL': return { decimalValue: trimmed };
			case 'BOOLEAN': return { booleanValue: trimmed === 'true' };
			case 'DATE': return { dateValue: this.toISO(trimmed) };
			default: return { stringValue: trimmed };
		}
	}

	private toLocalValue(column: DatasetProperty, text: string): { value: any; values: any[] | null } {
		const convert = (s: string): any => {
			switch (column.type) {
				case 'LONG': case 'DOUBLE': return Number(s);
				case 'BOOLEAN': return s === 'true';
				case 'DATE': return this.toISO(s);
				default: return s;
			}
		};
		if (column.multiple) return { value: null, values: this.splitMultiple(text).map(convert) };
		return { value: convert(text.trim()), values: null };
	}

	// A datetime-local wall-clock in the user's time zone as an ISO instant,
	// the way the Inspector stores a DATE.
	private toISO(local: string): string {
		const d = Dates.fromZonedInputValue(local, this.host.timeZone());
		return d && !isNaN(d.getTime()) ? d.toISOString() : local;
	}

	// ---- rows ----

	// Create an empty memo in the folder, with the columns' default values. A
	// preset column (a board lane's value, a calendar day) takes the preset
	// instead, '' for no value.
	private async createRow(title: string, preset?: { column: DatasetProperty; text: string }): Promise<void> {
		const path = this.attrs.path;
		const name = this.rowFileName(title);
		const content = this.host.api().content;
		const body = JSON.stringify({ version: 1, type: 'tiptap', doc: { type: 'doc', content: [{ type: 'paragraph' }] } });
		const created: GNode = await content.createFile(path, name, MEMO_MIME, toBase64(body));
		const inputs: PropertyInput[] = [];
		for (const column of this.dataset?.properties || []) {
			const value = preset && preset.column.key === column.key
				? this.toPropertyValue(column, preset.text)
				: this.toTypedValue(column, defaultValuesOf(column).map(v => column.type === 'DATE' ? `${this.todayString()}T00:00` : v));
			if (value != null) inputs.push({ name: column.name, value } as PropertyInput);
		}
		// The row is there whatever comes of its values.
		this.scheduleReload();
		if (inputs.length === 0) return;
		const result = await content.setProperties(created?.path || `${path}/${name}`, inputs);
		const errors = result?.errors || [];
		if (errors.length > 0) throw new Error(errors.map((e: any) => e.message).join('; '));
		this.scheduleReload();
	}

	// The file name a row's title stands for.
	private rowFileName(title: string): string {
		const name = title.toLowerCase().endsWith('.' + MEMO_EXTENSION) ? title : `${title}.${MEMO_EXTENSION}`;
		if (name.includes('/')) {
			throw new Error(this.t('app.memo.dataset.error.badName', undefined, 'A name cannot contain "/".'));
		}
		return name;
	}

	// Rename the row's memo. The values are properties of the file, so they
	// move with it.
	private async renameRow(row: Row, title: string): Promise<void> {
		const name = this.rowFileName(title);
		if (name === row.name) return;
		const content = this.host.api().content;
		const renamed: GNode = await content.renameNode(row.path, name);
		row.path = renamed?.path || row.path.slice(0, row.path.length - row.name.length) + name;
		row.name = name;
		row.title = memoTitle(name);
	}

	// Asked in the app's dialog, which shows what went wrong and stays open
	// when the renaming fails.
	private openRowRenameDialog(row: Row): void {
		this.host.promptRename(row.title, async (title) => {
			await this.renameRow(row, title);
			if (!this.destroyed) this.render();
		});
	}

	private async deleteRow(row: Row): Promise<void> {
		const content = this.host.api().content;
		await content.deleteNode(row.path);
		this.rows = this.rows.filter(r => r.path !== row.path);
		if (!this.destroyed) this.render();
	}

	private openRowMenu(event: MouseEvent, row: Row): void {
		const popup = this.host.popup();
		if (!popup) return;
		const handle = popup.open({
			anchor: { left: event.clientX, top: event.clientY },
			placement: 'bottom-start',
			minWidth: 200,
			items: this.managed
				? [{ id: 'open', label: this.t('app.memo.dataset.row.open', undefined, 'Open'), icon: 'bi bi-box-arrow-up-right' }]
				: [
					{ id: 'open', label: this.t('app.memo.dataset.row.open', undefined, 'Open'), icon: 'bi bi-box-arrow-up-right' },
					{ id: 'rename', label: this.t('app.memo.dataset.row.rename', undefined, 'Rename…'), icon: 'bi bi-pencil' },
					{ id: 'delete', label: this.t('app.memo.dataset.row.delete', undefined, 'Delete row…'), icon: 'bi bi-trash', danger: true },
				],
		});
		handle.result.then((id: string | null) => {
			if (id === 'open') this.host.openPath(row.path);
			else if (id === 'rename') this.openRowRenameDialog(row);
			else if (id === 'delete') void this.host.confirmDelete(
				this.t('app.memo.dataset.row.deleteDialog.title', undefined, 'Delete row'),
				this.t('app.memo.dataset.row.deleteConfirm', { name: row.title }, `Delete "${row.title}"? The memo and its values are removed.`),
				() => this.deleteRow(row),
			);
		});
	}

	// ---- menus ----

	private openBlockMenu(event: MouseEvent): void {
		const popup = this.host.popup();
		if (!popup) return;
		const target = event.currentTarget as HTMLElement;
		const attrs = this.attrs;
		const hidden = attrs.hidden || [];
		const items: any[] = [
			{ id: 'finish', label: this.t('app.memo.block.finish', undefined, 'Finish editing the block'), icon: 'bi bi-check-lg' },
		];
		if (this.dataset) {
			items.push({ id: 'reload', label: this.t('app.memo.dataset.reload', undefined, 'Reload'), icon: 'bi bi-arrow-clockwise' });
			if (hidden.length > 0) {
				items.push({ id: 'showAll', label: this.t('app.memo.dataset.showAllColumns', { count: hidden.length }, `Show hidden columns (${hidden.length})`), icon: 'bi bi-eye' });
			}
			items.push({ id: 'rename', label: this.t('app.memo.dataset.rename', undefined, 'Rename dataset…'), icon: 'bi bi-pencil' });
			items.push({ id: 'saveTemplate', label: this.t('app.memo.dataset.saveTemplate', undefined, 'Save as template…'), icon: 'bi bi-journal-plus' });
		}
		if (attrs.path) {
			items.push({ id: 'unlink', label: this.t('app.memo.dataset.unlink', undefined, 'Unlink folder'), icon: 'bi bi-folder-minus' });
		}
		items.push({ id: 'remove', label: this.t('app.memo.dataset.removeBlock', undefined, 'Remove block'), icon: 'bi bi-x-lg' });
		if (this.dataset) {
			items.push({ id: 'removeAll', label: this.t('app.memo.dataset.removeBlockAndDataset', undefined, 'Remove block and delete dataset…'), icon: 'bi bi-trash', danger: true });
		}
		const handle = popup.open({
			anchor: anchorOf(target),
			placement: 'bottom-end',
			minWidth: 240,
			items,
		});
		handle.result.then((id: string | null) => {
			switch (id) {
				case 'finish': {
					const pos = this.getPos();
					if (this.finishEditing() && pos != null) leaveBlock(this.editor, pos + this.node.nodeSize);
					break;
				}
				case 'reload': void this.reload(); break;
				case 'showAll': this.setAttrs({ hidden: [] }); break;
				case 'rename': this.openRenameDialog(); break;
				case 'saveTemplate': this.openTemplateForm(); break;
				case 'unlink': this.setAttrs({ path: '' }); break;
				case 'remove': this.removeBlock(); break;
				case 'removeAll': this.confirmDeleteDataset(); break;
			}
		});
	}

	private openColumnMenu(event: MouseEvent, column: DatasetProperty | null): void {
		const popup = this.host.popup();
		if (!popup) return;
		const target = event.currentTarget as HTMLElement;
		const key = column ? column.key : '';
		const items: any[] = [
			{ id: 'asc', label: this.t('app.memo.dataset.sortAsc', undefined, 'Sort ascending'), icon: 'bi bi-sort-down-alt' },
			{ id: 'desc', label: this.t('app.memo.dataset.sortDesc', undefined, 'Sort descending'), icon: 'bi bi-sort-up' },
		];
		if (column) {
			items.push({ id: 'hide', label: this.t('app.memo.dataset.hideColumn', undefined, 'Hide column'), icon: 'bi bi-eye-slash' });
			items.push({ id: 'edit', label: this.t('app.memo.dataset.editColumn', undefined, 'Edit column…'), icon: 'bi bi-pencil' });
			items.push({ id: 'delete', label: this.t('app.memo.dataset.deleteColumn', undefined, 'Delete column…'), icon: 'bi bi-trash', danger: true });
		}
		const handle = popup.open({
			anchor: anchorOf(target),
			placement: 'bottom-start',
			minWidth: 200,
			items,
		});
		handle.result.then((id: string | null) => {
			switch (id) {
				case 'asc': this.setAttrs({ sort: { key, dir: 'asc' } }); break;
				case 'desc': this.setAttrs({ sort: { key, dir: 'desc' } }); break;
				case 'hide': this.setAttrs({ hidden: [...(this.attrs.hidden || []), key] }); break;
				case 'edit': this.openColumnForm(column); break;
				case 'delete': if (column) this.confirmDeleteColumn(column); break;
			}
		});
	}

	// ---- forms and confirmations ----

	private confirmDeleteColumn(column: DatasetProperty): void {
		void this.host.confirmDelete(
			this.t('app.memo.dataset.deleteColumnDialog.title', undefined, 'Delete column'),
			this.t('app.memo.dataset.deleteColumnConfirm', { label: column.label || column.key }, `Delete column "${column.label || column.key}"? Values already stored on rows are kept.`),
			() => this.rewriteDescriptor(doc => {
				doc.properties = (doc.properties || []).filter(p => p.key !== column.key);
			}),
		);
	}

	// Delete the dataset folder with every row in it, then the block. Asked
	// in the app's dialog, not the pane: it destroys data beyond this memo.
	private confirmDeleteDataset(): void {
		const dataset = this.dataset;
		if (!dataset) return;
		const label = dataset.label || dataset.id;
		const path = this.attrs.path;
		void this.host.confirmDelete(
			this.t('app.memo.dataset.deleteDialog.title', undefined, 'Delete dataset'),
			this.t('app.memo.dataset.removeBlockAndDatasetConfirm', { label }, `Delete the dataset folder "${label}" with every row in it, and remove this block? This cannot be undone.`),
		).then(async (ok) => {
			if (!ok || this.destroyed) return;
			try {
				await this.host.api().content.deleteNode(path);
				this.removeBlock();
			} catch (e: any) {
				if (this.destroyed) return;
				this.error = e?.message || String(e);
				this.render();
			}
		});
	}

	// Rename the dataset: its label only, the folder keeps its name. Left empty,
	// the dataset goes by its id again.
	private openRenameDialog(): void {
		const dataset = this.dataset;
		if (!dataset) return;
		this.host.promptRename(dataset.label || '', (label) => this.rewriteDescriptor(doc => {
			if (label) doc.label = label; else delete doc.label;
		}), {
			title: this.t('app.memo.dataset.renameDialog.title', undefined, 'Rename dataset'),
			label: this.t('app.memo.dataset.form.label', undefined, 'Label'),
			emptyName: dataset.id,
		});
	}

	// Save the dataset's columns and this block's view settings as a template,
	// among the user's own templates or the shared ones. The rows are not part
	// of it, nor is the id: a dataset made from the template gets its own. A
	// template of the same name is replaced on a second Save. Asked in the
	// app's dialog, which shows what went wrong and stays open.
	private openTemplateForm(): void {
		if (!this.dataset) return;
		// The template a second Save replaces: set once the first Save found
		// one of that name at that place.
		let replacing = '';
		const draft: TemplateDraft = {
			name: this.dataset.label || '',
			scope: this.host.userId() ? 'personal' : 'shared',
		};
		this.host.saveTemplate(draft, async (values) => {
			const name = values.name.trim();
			if (name.includes('/') || name.startsWith('.')) {
				throw new Error(this.t('app.memo.dataset.error.badName', undefined, 'A name cannot contain "/".'));
			}
			const content = this.host.api().content;
			const folder = this.templateFolder(values.scope);
			const fileName = name + TEMPLATE_EXTENSION;
			const target = `${folder}/${fileName}`;
			if (replacing !== target && await content.exists(target)) {
				replacing = target;
				throw new Error(this.t('app.memo.dataset.template.exists', { name }, `A template named "${name}" already exists. Save again to replace it.`));
			}
			const template = await this.buildTemplate();
			await this.ensureFolder(folder);
			await writeTextFile(content, folder, fileName, TEMPLATE_MIME, JSON.stringify(template, null, 2) + '\n');
			this.templates = null;
		});
	}

	// Add a column, or edit one, in the host's dialog. The key and the type
	// are fixed once a column exists: the stored property name is derived from
	// the key, and the search index types a name once for the whole
	// repository.
	private openColumnForm(column: DatasetProperty | null): void {
		if (!this.dataset) return;
		const dataset = this.dataset;
		const defaults = column ? defaultValuesOf(column) : [];
		const draft: ColumnDraft = column
			? {
				label: column.label || '',
				key: column.key,
				type: column.type,
				multiple: column.multiple,
				required: column.required,
				print: isPrinted(column),
				choices: column.choices.map(c => ({ value: c.value, label: c.label && c.label !== c.value ? c.label : '', color: swatchKeyOf(c.color), isDefault: defaults.includes(c.value) })),
				defaultText: column.choices.length > 0 ? '' : defaults.join(', '),
			}
			: { label: '', key: '', type: 'STRING', multiple: false, required: false, print: true, choices: [], defaultText: '' };
		this.host.editColumn(column, draft, async (values) => {
			const label = values.label.trim();
			let key = column ? column.key : values.key.trim();
			if (!column && !key) {
				key = 'c' + (dataset.properties.length + 1);
				let n = dataset.properties.length + 1;
				while (dataset.properties.some(p => p.key === key)) key = 'c' + (++n);
			}
			if (!NAME_PATTERN.test(key)) {
				throw new Error(this.t('app.memo.dataset.error.badKey', undefined, 'The key must start with a letter and contain only letters, digits and underscores.'));
			}
			if (!column && dataset.properties.some(p => p.key === key)) {
				throw new Error(this.t('app.memo.dataset.error.duplicateKey', { key }, `A column with the key "${key}" already exists.`));
			}
			const type = column ? column.type : values.type;
			const multiple = column ? column.multiple : values.multiple;
			const declared: DescriptorChoice[] = [];
			let defaultValues: string[] = [];
			if (type === 'STRING') {
				for (const choice of values.choices) {
					const value = choice.value.trim();
					if (!value || declared.some(c => c.value === value)) continue;
					const entry: DescriptorChoice = { value };
					const text = choice.label.trim();
					if (text && text !== value) entry.label = text;
					if (choice.color) entry.color = choice.color;
					declared.push(entry);
					if (choice.isDefault) defaultValues.push(value);
				}
			}
			if (declared.length === 0) {
				defaultValues = multiple ? this.splitMultiple(values.defaultText) : [values.defaultText.trim()].filter(v => v !== '');
			}
			const offered = hasDefaultField(type, multiple);
			if (offered && !defaultValues.every(v => isDefaultOf(type, v))) {
				throw new Error(type === 'LONG'
					? this.t('app.memo.dataset.error.badDefaultInteger', undefined, 'The default value must be an integer.')
					: this.t('app.memo.dataset.error.badDefaultNumber', undefined, 'The default value must be a number.'));
			}
			await this.rewriteDescriptor(doc => {
				const properties = Array.isArray(doc.properties) ? doc.properties : [];
				let entry = properties.find(p => p && p.key === key);
				if (!entry) {
					entry = { key, type };
					properties.push(entry);
				}
				if (label) entry.label = label; else delete entry.label;
				if (!column) {
					entry.type = type;
					if (values.multiple) entry.multiple = true; else delete entry.multiple;
				}
				if (values.required) entry.required = true; else delete entry.required;
				if (values.print) delete entry.print; else entry.print = false;
				if (offered) writeDefault(entry, type, multiple, defaultValues);
				if (declared.length > 0) entry.choices = declared; else delete entry.choices;
				doc.properties = properties;
			});
		});
	}

	// ---- descriptor ----

	// Create a dataset folder with a descriptor and return its path: an empty
	// descriptor, or the columns and description of `template` under a new id.
	private async createDataset(parent: string, name: string, template: TemplateDocument | null = null): Promise<string> {
		const content = this.host.api().content;
		const folder: GNode = await content.createFolder(parent, name);
		const path = folder?.path || (parent === '/' ? '' : parent) + '/' + name;
		const doc: DescriptorDocument = { id: generateDatasetId(), label: name, properties: [] };
		if (template) {
			if (typeof template.description === 'string' && template.description) doc.description = template.description;
			doc.properties = (template.properties || []).filter(p => p && typeof p.key === 'string').map(p => ({ ...p }));
			// The folder remembers how it is meant to be shown, so a block it
			// is dropped on later opens the same way.
			const view = templateViewAttrs(template.view);
			if (Object.keys(view).length > 0) doc.view = view;
		}
		await content.createFile(path, DATASET_DESCRIPTOR_NAME, DATASET_DESCRIPTOR_MIME, toBase64(JSON.stringify(doc, null, 2) + '\n'));
		return path;
	}

	// ---- templates ----

	private templateFolder(scope: TemplateScope): string {
		return scope === 'shared' ? TEMPLATE_SHARED_FOLDER : templatePersonalFolder(this.host.userId());
	}

	private templateScopeLabel(scope: TemplateScope): string {
		return scope === 'shared'
			? this.t('app.memo.dataset.template.scope.shared', undefined, 'Shared templates')
			: this.t('app.memo.dataset.template.scope.personal', undefined, 'My templates');
	}

	// The templates on offer, the user's own before the shared ones, each
	// group by name. A folder that is missing or cannot be read offers none.
	private loadTemplates(): Promise<TemplateEntry[]> {
		if (this.templates) return Promise.resolve(this.templates);
		if (this.templatesLoading) return this.templatesLoading;
		const content = this.host.api().content;
		const scopes: TemplateScope[] = this.host.userId() ? ['personal', 'shared'] : ['shared'];
		this.templatesLoading = Promise.all(scopes.map(async (scope): Promise<TemplateEntry[]> => {
			try {
				const result = await content.listChildren(this.templateFolder(scope), { first: 200 });
				const nodes: GNode[] = (result?.edges || []).map((e: any) => e.node);
				return nodes
					.filter(n => n && !isFolderNode(n) && n.name.toLowerCase().endsWith(TEMPLATE_EXTENSION))
					.map(n => ({ path: n.path, scope, name: n.name.slice(0, -TEMPLATE_EXTENSION.length) }))
					.sort((a, b) => a.name.localeCompare(b.name));
			} catch {
				return [];
			}
		})).then(lists => {
			this.templates = lists.flat();
			this.templatesLoading = null;
			return this.templates;
		});
		return this.templatesLoading;
	}

	private async readTemplate(path: string): Promise<TemplateDocument> {
		const content = this.host.api().content;
		const node: GNode | null = await content.getNode(path);
		const response = node?.downloadUrl ? await fetch(node.downloadUrl) : null;
		if (!response || !response.ok) {
			throw new Error(this.t('app.memo.dataset.template.unreadable', { path }, `The template could not be read: ${path}`));
		}
		let parsed: any = null;
		try { parsed = JSON.parse(await response.text()); } catch { /* reported below */ }
		if (!parsed || typeof parsed !== 'object' || !Array.isArray(parsed.properties)) {
			throw new Error(this.t('app.memo.dataset.template.invalid', { path }, `Not a dataset template: ${path}`));
		}
		return parsed as TemplateDocument;
	}

	// This dataset's columns and this block's view settings as a template.
	private async buildTemplate(): Promise<TemplateDocument> {
		const doc = await this.readDescriptor();
		const template: TemplateDocument = { properties: doc.properties || [] };
		if (doc.label && doc.label !== doc.id) template.label = doc.label;
		if (doc.description) template.description = doc.description;
		const view = compactViewAttrs(this.attrs);
		if (Object.keys(view).length > 0) template.view = view;
		return template;
	}

	// Create `path` and the folders above it that are missing.
	private async ensureFolder(path: string): Promise<void> {
		const content = this.host.api().content;
		if (await content.exists(path)) return;
		const index = path.lastIndexOf('/');
		const parent = index > 0 ? path.slice(0, index) : '/';
		if (parent !== '/') await this.ensureFolder(parent);
		await content.createFolder(parent, path.slice(index + 1));
	}

	// ---- descriptor ----

	// Read the descriptor, apply `mutate`, write it back and reload.
	private async rewriteDescriptor(mutate: (doc: DescriptorDocument) => void): Promise<void> {
		const path = this.attrs.path;
		const dataset = this.dataset;
		if (!path || !dataset) return;
		const content = this.host.api().content;
		const doc = await this.readDescriptor();
		mutate(doc);
		await writeTextFile(content, path, DATASET_DESCRIPTOR_NAME, DATASET_DESCRIPTOR_MIME, JSON.stringify(doc, null, 2) + '\n');
		await this.reload();
	}

	// The descriptor as a document to edit. A descriptor the block wrote (or
	// any JSON one) is taken as it is, so keys this block does not know
	// survive; a hand-written YAML one is rebuilt from the server's parsed
	// view, which drops anything the server ignored.
	private async readDescriptor(): Promise<DescriptorDocument> {
		const path = this.attrs.path;
		const dataset = this.dataset;
		if (!path || !dataset) throw new Error(this.t('app.memo.dataset.pane.unlinked', undefined, 'This block is not linked to a dataset folder yet.'));
		const content = this.host.api().content;
		const descriptorPath = `${path}/${DATASET_DESCRIPTOR_NAME}`;
		let doc: DescriptorDocument | null = null;
		const node: GNode | null = await content.getNode(descriptorPath);
		if (node?.downloadUrl) {
			const response = await fetch(node.downloadUrl);
			if (response.ok) {
				const text = await response.text();
				try {
					const parsed = JSON.parse(text);
					if (parsed && typeof parsed === 'object' && parsed.id) doc = parsed;
				} catch { /* not JSON: rebuilt below */ }
			}
		}
		if (!doc) {
			doc = {
				id: dataset.id,
				properties: dataset.properties.map(p => {
					const entry: DescriptorProperty = { key: p.key, type: p.type };
					if (p.label && p.label !== p.key) entry.label = p.label;
					if (p.description) entry.description = p.description;
					if (p.multiple) entry.multiple = true;
					if (p.required) entry.required = true;
					if (!isPrinted(p)) entry.print = false;
					writeDefault(entry, p.type, p.multiple, p.defaultValues || []);
					if (p.choices.length > 0) {
						entry.choices = p.choices.map(c => {
							const choice: DescriptorChoice = { value: c.value };
							if (c.label && c.label !== c.value) choice.label = c.label;
							if (c.color) choice.color = c.color;
							return choice;
						});
					}
					return entry;
				}),
			};
			if (dataset.label && dataset.label !== dataset.id) doc.label = dataset.label;
			if (dataset.description) doc.description = dataset.description;
		}
		return doc;
	}

	// ---- drops ----

	// A Content Browser drop on the block: the first folder becomes the
	// block's dataset. Returns whether the drop was taken.
	private onDropItems(items: any[]): boolean {
		const folder = items.find(it => it && it.isCollection && it.path);
		if (!folder) return false;
		this.applyDescriptorView = true;
		this.setAttrs({ path: folder.path });
		return true;
	}

	// Whether the rows belong to a process: shown here, never edited here.
	private get managed(): boolean {
		return !!this.dataset?.managed;
	}
}
