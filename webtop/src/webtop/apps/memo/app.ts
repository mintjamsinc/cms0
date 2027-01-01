import { initUi } from "../../ui/index.js";
import { createShellPopupAdapter } from "../../ui/shell-popup-adapter.js";
import { revealInContentBrowser } from '../../lib/open-file.js';
import { ApplicationInstance } from "../../services/webtop-service.js";
import type { Node } from "../../graphql/types.js";
import { saveAsLabels, saveAsFormatLabel, type SaveAsFormat, type SaveAsSaved } from "../../lib/save-as.js";
import { openFileHandle, cloudFileHandle, repositoryFileHandle, fileRefOfDragItem, FileConflictError, type FileHandle, type FileHandleKind, type FileRef } from "../../lib/file-handle.js";
import { BUILD_VERSION } from "../../utils/build-version.js";
import { nodeToInspectorTarget, type InspectorTarget } from "../../lib/inspector-target.js";
import { SWATCH_COLORS, SWATCH_COLOR_MAP, SWATCH_HIGHLIGHT_COLORS } from "../../lib/color-palette.js";
import {
	createLocalizationSnapshot,
	refreshLocalization,
	handleLocalizationMessage,
	translate,
} from "../../composables/use-localization.js";

// Side-effect import: registers the <wt-inspector> custom element so the
// right-pane Inspector can be embedded for the active tab's memo.
import "../../components/wt-inspector.js";

// Tiptap / ProseMirror
import { Editor, Extension } from "@tiptap/core";
import type { Range } from "@tiptap/core";
import Suggestion from "@tiptap/suggestion";
// The memo document itself (the extensions, the file format), shared with the
// embeddable editor wt-memo.esm.js; see memo-document.ts.
import { memoDocumentExtensions, MEMO_MIME, MEMO_EXTENSION, MEMO_FORMAT_VERSION } from "./memo-document.js";
import {
	createSearchExtension,
	setMemoSearch,
	clearMemoSearch,
	getMemoSearchState,
	memoSearchNext,
	memoSearchPrev,
	memoReplaceCurrent,
	memoReplaceAll,
	type SearchOptions,
} from "./search.js";
// Dataset block: a folder of memos shown as an editable table; see
// dataset-view.ts.
import {
	createDatasetViewExtension, refreshDatasetViews, relocalizeDatasetViews, DATASET_VIEW_NODE, DATASET_DROP_HANDLER, COLUMN_TYPES, suggestKey, typeIcon,
	hasDefaultField, TODAY, type DatasetPane, type RenameOptions, type ChoiceDraft, type ColumnDraft, type TemplateDraft, type TemplateScope,
} from "./dataset-view.js";
// Conversation block: a conversation shown inside the memo; see chat-view.ts.
import { createChatViewExtension, refreshChatViews, relocalizeChatViews, CHAT_VIEW_NODE, type ChatThreadApi } from "./chat-view.js";
import { ChatServiceGraphQL } from "../../services/chat-service-graphql.js";
// Extension block: a block another app draws; see extension-block.ts.
import {
	createExtensionBlockExtension, refreshExtensionBlocks, relocalizeExtensionBlocks, insertExtensionBlock, declaredBlocks, EXTENSION_DROP_HANDLER,
	type ExtensionBlockHost,
} from "./extension-block.js";
// Side-effect import: registers the <wt-chat-thread> the conversation block shows.
import { loadChatThreadTemplate } from "../../components/wt-chat-thread.js";
// Block drag handle (the grip in the left gutter); see drag-handle.ts.
import { createDragHandleExtension } from "./drag-handle.js";
import { openDropdownMenu } from "./dropdown-menu.js";
import { DROPDOWN_NODE, MAX_DROPDOWN_CHOICES, readDropdownChoices, type DropdownChoice, type DropdownTarget } from "./memo-dropdown.js";
import { createDropdownEditing, editDropdown, relocalizeDropdowns, type ChoiceDraft as DropdownChoiceDraft } from "./dropdown-editing.js";
import { CHOICES_EXTENSION, CHOICES_MIME, SharedChoices, choicesFileText } from "./shared-choices.js";
// Starting and ending the editing of a working block; see block-editing.ts.
import { checkEditingSelection, finishEditingOutside, insertEdited, watchEditingClicks } from "./block-editing.js";

// ----------------------------------------------------------------------------
// Native memo document format
//
// New memos are stored as Tiptap JSON (lossless) wrapped in a small envelope so
// the on-disk shape is self-describing and forward-compatible. The custom MIME
// type routes such files back to this app (see app.yml contentTypes). HTML
// files that are dragged in are round-tripped as HTML instead, preserving their
// markup; the Text Editor stays the default editor for HTML.
// ----------------------------------------------------------------------------
// MEMO_MIME, MEMO_EXTENSION and MEMO_FORMAT_VERSION come from memo-document.ts.

type MemoFormat = 'json' | 'html';

// Text- and highlight-colour menus draw from the shared swatch palette
// (lib/color-palette) — the same 11 variations as the EIP Console's elapsed
// picker. Values are concrete hex so a saved document is theme-independent (a
// memo authored in dark mode reads correctly on a light page, and vice versa).
// The colour menus themselves are rendered by the shell as swatch-grid context
// menus (see openColorMenu / openHighlightMenu), so they escape the iframe and
// match every other app's menu chrome.
const COLOR_CLEAR = '__clear__';

interface MemoFile {
	id: string;
	// Where the file lies (lib/file-handle.ts); a new or local file counts as 'repository' until it is saved.
	kind: FileHandleKind;
	// A URL file (a mail attachment) cannot be written: Save is off until "Save As" puts it somewhere.
	readOnly: boolean;
	// Repository path or cloud:// location; '' for a new, local or URL file.
	path: string;
	name: string;
	mimeType: string;
	// 'json' = native Tiptap document, 'html' = round-tripped HTML file.
	format: MemoFormat;
	// Serialized representation of the last-saved (or last-loaded) content.
	// Editor changes are compared against this to derive the dirty flag.
	originalContent: string;
	isModified: boolean;
	isVersionable: boolean;
	isCheckedOut: boolean;
	baseVersionName: string;
	encoding: string;
	downloadUrl: string;
	uuid: string;
	// Raw jcr:lastModified of the backing node as last seen by this tab.
	modified: string;
	// Object handed to <wt-inspector> as its target. Null for unsaved tabs.
	inspectorItem: InspectorTarget | null;
}

interface CurrentFile {
	kind: FileHandleKind;
	readOnly: boolean;
	path: string;
	name: string;
	mimeType: string;
	format: MemoFormat;
	originalContent: string;
	isModified: boolean;
	isLoading: boolean;
	encoding: string;
	downloadUrl: string;
	isVersionable: boolean;
	isCheckedOut: boolean;
	baseVersionName: string;
	uuid: string;
}

interface LaunchOptions {
	path?: string | null;
	mimeType?: string;
	paths?: string[];
	activeIndex?: number;
	// A cloud file or a URL file (a mail attachment), from the shell.
	file?: FileRef | null;
}

// Tiptap Editor instances live OUTSIDE reactive data: ichigo.js wraps stored
// objects in deep Proxies, which breaks ProseMirror's identity-based internals
// (the same reason the Text Editor keeps its CodeMirror states module-scoped).
// Each tab keeps its own Editor (and therefore its own undo history) keyed by
// MemoFile.id, mounted into its own child of #editor-host.
const editors = new Map<string, Editor>();
// The file handle of each tab (lib/file-handle.ts), keyed by MemoFile.id and
// kept outside reactive data as well: it holds services with private fields.
const fileHandles = new Map<string, FileHandle>();
const mounts = new Map<string, HTMLElement>();

// SSE subscription for the active tab's node. Module-scoped for the same
// Proxy-safety reason; there is only ever one memo instance per iframe.
let activeNodeWatchUnsubscribe: (() => void) | null = null;

// Save As response channel. Native objects with privileged internals must not
// be stored in reactive data().

// What the document carries for the duration of the print dialog in place of
// its own title and theme, restored by afterprint (see attachPrintHandlers).
// Module-scoped: transient state, not something the screen renders.
let printRestore: { title: string; theme: string | undefined } | null = null;

// The dataset block that holds the cursor, if any (see DatasetPane in
// dataset-view.ts). Module-scoped: it carries DOM elements and a callback into
// a ProseMirror node view, none of which may be wrapped in a reactive Proxy.
// The reactive mirror is `datasetPane` in data(), which switches the Inspector
// to the block's pane.
let activeDatasetPane: DatasetPane | null = null;

// What the conversation blocks' <wt-chat-thread> works with. Module-scoped:
// the services carry private fields a reactive Proxy cannot call.
let chatThreadApi: ChatThreadApi | null = null;

// Where a colour picked in the shell swatch grid a dataset block raised goes
// (see pickDatasetColor). Module-scoped for the same reason: a callback into
// a node view. Replaced by the next open; left behind when the grid is
// dismissed, since the shell reports nothing then.
let datasetColorApply: ((key: string) => void) | null = null;
// What to do with the choice of the dropdown choice dialog (dropdown-editing.ts).
let dropdownChoiceApply: null | ((labels: string[], color: string) => Promise<void>) = null;
// The lists memos share, read once for all the dropdowns of this window.
let sharedChoices: SharedChoices | null = null;
// The list being put into a file, and the document it is in.
let dropdownShare: null | { editor: Editor; choices: DropdownChoice[] } = null;

function unwatchActiveNode(): void {
	if (activeNodeWatchUnsubscribe) {
		try { activeNodeWatchUnsubscribe(); } catch { /* ignore */ }
		activeNodeWatchUnsubscribe = null;
	}
}

// Fetch and inject the wt-inspector <template> into <body> so the custom
// element can resolve `template: '#wt-inspector'` once mounted via the v-if
// guard. Mirrors the Text Editor / Content Browser helper of the same name.
async function loadInspectorTemplate(): Promise<void> {
	const res = await fetch(`../../components/wt-inspector.html?v=${BUILD_VERSION}`);
	const html = await res.text();
	const doc = new DOMParser().parseFromString(html, 'text/html');
	for (const tmpl of Array.from(doc.querySelectorAll('template'))) {
		document.body.appendChild(tmpl);
	}
}

// Decide the on-disk format for a node from its MIME type / file name. Native
// memo documents are JSON; HTML files round-trip as HTML; everything else is
// treated as HTML too (plain text becomes a single paragraph on parse).
function detectFormat(mimeType: string, fileName: string): MemoFormat {
	const ext = (fileName.split('.').pop() || '').toLowerCase();
	const mt = (mimeType || '').toLowerCase();
	if (mt === MEMO_MIME || ext === MEMO_EXTENSION) return 'json';
	if (mt === 'application/json' && ext === MEMO_EXTENSION) return 'json';
	return 'html';
}

// Parse a fetched memo body into Tiptap-acceptable content (a JSON doc object
// for native memos, or an HTML string otherwise).
function parseContent(format: MemoFormat, raw: string): any {
	if (format !== 'json') return raw || '';
	const text = (raw || '').trim();
	if (!text) return emptyDoc();
	try {
		const parsed = JSON.parse(text);
		// Enveloped form { version, type: 'tiptap', doc } …
		if (parsed && parsed.type === 'tiptap' && parsed.doc) return parsed.doc;
		// … or a bare ProseMirror document.
		if (parsed && parsed.type === 'doc') return parsed;
		// Unexpected JSON shape — fall back to an empty doc rather than throw.
		return emptyDoc();
	} catch {
		// Not valid JSON: treat the bytes as HTML/plain text so nothing is lost.
		return raw;
	}
}

function emptyDoc(): any {
	return { type: 'doc', content: [{ type: 'paragraph' }] };
}

// Whether a dragged node / file is an image, by MIME type or file extension.
// Used to route Content Browser drops to in-document image placement instead of
// opening the file in a new tab.
const IMAGE_EXTENSIONS = new Set(['png', 'jpg', 'jpeg', 'gif', 'webp', 'svg', 'bmp', 'avif', 'ico']);
function isImageFile(mimeType: string | undefined, fileName: string | undefined): boolean {
	if (mimeType && mimeType.toLowerCase().startsWith('image/')) return true;
	const ext = (fileName || '').split('.').pop()?.toLowerCase() || '';
	return IMAGE_EXTENSIONS.has(ext);
}

/** Text placed inside an HTML element or attribute of the exported document. */
function escapeHtmlText(text: string): string {
	return text.replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c] as string));
}

// Numbers the choices of the column dialog, so that the default stays with its
// choice while others are added and removed.
let choiceSerial = 0;

export const App = {
	data() {
		return {
			// Readiness gate for the whole screen (see the <template v-if> in
			// index.html). Flipped by appLaunch() once the wt-* templates are
			// present, so no component element is connected before its
			// <template> exists.
			isReady: false,
			instance: null as ApplicationInstance | null,
			files: [] as MemoFile[],
			currentFileIndex: -1,
			currentFile: {
				kind: 'repository',
				readOnly: false,
				path: '',
				name: 'Untitled',
				mimeType: MEMO_MIME,
				format: 'json' as MemoFormat,
				originalContent: '',
				isModified: false,
				isLoading: false,
				encoding: 'UTF-8',
				downloadUrl: '',
				isVersionable: false,
				isCheckedOut: false,
				baseVersionName: '',
				uuid: '',
			} as CurrentFile,
			errorMessage: '',
			isSaving: false,
			canUndo: false,
			canRedo: false,
			wordCount: 0,
			charCount: 0,
			// Reactive toolbar state — mirrors the active editor's marks/blocks so
			// the formatting buttons can highlight. Refreshed on every selection
			// or document change via refreshActiveState().
			active: {
				paragraph: false,
				h1: false, h2: false, h3: false,
				bold: false, italic: false, underline: false, strike: false,
				code: false, highlight: false, link: false,
				bulletList: false, orderedList: false, taskList: false,
				blockquote: false, codeBlock: false,
				alignLeft: false, alignCenter: false, alignRight: false,
				table: false,
			},
			messageListener: null as ((e: MessageEvent) => void) | null,
			// Reactive Localization snapshot (effective locale + IANA time zone).
			localization: createLocalizationSnapshot(),
			// Left pane: Find & Replace. Mirrors the Text Editor's sidebar but
			// drives a custom ProseMirror search plugin (see search.ts) instead of
			// CodeMirror. Hidden by default so the memo opens uncluttered.
			sidebarPanelVisible: false,
			sidebarPanelWidth: 260,
			// True while the sidebar wt-splitter drag is in progress
			// (drives #app.is-resizing).
			sidebarResizing: false,
			// Bumped (after the pane is in the DOM) to focus wt-find-replace's
			// find input — pane open and Ctrl+F.
			searchFocusSeq: 0,
			searchTerm: '',
			replaceTerm: '',
			searchCaseSensitive: false,
			searchWholeWord: false,
			searchRegex: false,
			searchNotFound: false,
			// Live match registry, surfaced as "{current} / {total}" in the panel.
			searchMatchCount: 0,
			searchMatchCurrent: 0,
			// Right pane: Inspector (wt-inspector). Layout owned by the host.
			detailPanelVisible: false,
			detailPanelWidth: 280,
			detailPanelMinWidth: 200,
			detailPanelMaxWidth: 500,
			inspectorApi: null as any,
			inspectorOverlayOpen: false,
			// Set while a dataset block holds the cursor: the Inspector then shows
			// the block's pane (viewOptions.pane + the `pane` slot) instead of the
			// memo's own details. The pane element itself is activeDatasetPane.el.
			// No pane title is given on purpose: the header stays "Inspector",
			// and the pane body carries its own "Dataset" section header.
			datasetPane: false,
			// Deletion confirmation (a dataset, its rows and columns, the choices
			// of a dropdown), a dialog like the unsaved-changes one; the block
			// awaits the promise. With `run`, the dialog does the deleting itself
			// and stays open, with the error, when that fails.
			datasetDeleteDialog: {
				visible: false,
				title: '',
				message: '',
				errorMessage: '',
				isLoading: false,
				run: null as null | (() => Promise<void>),
				resolve: null as null | ((ok: boolean) => void),
			},
			// "Rename…" of a dataset row and "Rename dataset…": the block hands
			// over the current name and what to do with the new one; the dialog
			// stays open, with the error, when that fails. `title` and `label`
			// are empty for a row; `emptyName` is what goes in place of an empty
			// name, '' when a name is required.
			datasetRenameDialog: {
				visible: false,
				title: '',
				label: '',
				emptyName: '',
				name: '',
				errorMessage: '',
				isLoading: false,
				apply: null as null | ((name: string) => Promise<void>),
			},
			// A dataset block's "Add column" / "Edit column…": the block hands
			// over the column's settings and what to do with them; the dialog
			// stays open, with the error, when that fails. `storedName` is the
			// property name of an existing column ('' for a new one, whose key,
			// type and multiplicity are still open); `keyTouched` stops the
			// label from suggesting a key once the user typed one.
			datasetColumnDialog: {
				visible: false,
				storedName: '',
				label: '',
				key: '',
				type: 'STRING' as ColumnDraft['type'],
				multiple: false,
				required: false,
				print: true,
				choices: [] as (ChoiceDraft & { id: string })[],
				// What a new row starts with: the id of a choice ('' for none;
				// a multi-valued column marks the choices themselves), a
				// checkbox's state, '' or TODAY for a date, or the text of the
				// other types.
				defaultChoice: '',
				defaultChecked: false,
				defaultDate: '',
				defaultText: '',
				keyTouched: false,
				errorMessage: '',
				isLoading: false,
				apply: null as null | ((draft: ColumnDraft) => Promise<void>),
			},
			// A dataset block's "Save as template…": the block hands over the
			// template's name and place and what to do with them; the dialog
			// stays open, with the error, when that fails (a template of that
			// name exists: a second Save replaces it).
			datasetTemplateDialog: {
				visible: false,
				name: '',
				scope: 'personal' as TemplateScope,
				errorMessage: '',
				isLoading: false,
				apply: null as null | ((draft: TemplateDraft) => Promise<void>),
			},
			// One choice of a dropdown, from the dropdown's pane: a new one
			// (`isNew`, one per line) or one that is there. `others` are the
			// labels of the other choices, `room` how many more the list takes.
			dropdownChoiceDialog: {
				visible: false,
				isNew: false,
				label: '',
				color: '',
				others: [] as string[],
				room: 0,
				isSaving: false,
				errorMessage: '',
			},
			// "Share the choices": the list becomes a file where its chip is dropped.
			dropdownShareDialog: { visible: false, fileName: '' },
			// Editor width: false keeps the memo's text column (max-width 48rem),
			// true lets the document use the whole pane. Persisted per user.
			editorWide: false,
			// Checkout / checkin / close dialogs (version control flow, identical
			// in spirit to the Text Editor's).
			checkoutDialog: {
				visible: false,
				resolve: null as null | ((result: { checkout: boolean; checkinAfterSave: boolean }) => void),
			},
			checkinAfterSave: false,
			checkinDialog: { visible: false, isLoading: false },
			closeConfirmDialog: {
				visible: false,
				resolve: null as null | ((result: 'save' | 'discard' | 'cancel') => void),
			},
			// "Save As": the dialog is <wt-save-as>; the format it starts with
			// follows the open file (a memo, or an HTML file round-tripped).
			saveAsDialog: { visible: false, fileName: '', format: 'memo' },
			// Link editor dialog (standard webtop dialog format, replacing the
			// native window.prompt). `hasExisting` toggles the "Remove link"
			// button when the caret already sits on a link.
			linkDialog: { visible: false, url: '', hasExisting: false },
		};
	},
	computed: {
		saveAsLabels(): Record<string, string> {
			return saveAsLabels((id, params, fallback) => this.t(id, params, fallback));
		},
		// What "Save As" can write: the memo itself, HTML, a Google document
		// (the HTML converted by Drive, so only Google Drive takes it) and the
		// text alone. The content is made when the chip is picked up.
		saveAsFormats(): SaveAsFormat[] {
			const vm = this;
			const t = (id: string, params?: Record<string, any>, fallback?: string) => vm.t(id, params, fallback);
			const html = (name: string) => {
				const ed = vm.activeEditor();
				const title = name.replace(/\.[^.]+$/, '') || name;
				return `<!DOCTYPE html>\n<html><head><meta charset="utf-8"><title>${escapeHtmlText(title)}</title></head><body>\n${ed ? ed.getHTML() : ''}\n</body></html>\n`;
			};
			return [
				{ id: 'memo', label: saveAsFormatLabel(t, 'memo'), extension: MEMO_EXTENSION, mimeType: MEMO_MIME,
					produce: () => { const ed = vm.activeEditor(); return ed ? vm.serializeEditor(ed, 'json') : vm.currentFile.originalContent; } },
				{ id: 'html', label: saveAsFormatLabel(t, 'html'), extension: 'html', mimeType: 'text/html', produce: html },
				{ id: 'gdoc', label: saveAsFormatLabel(t, 'googleDocument'), extension: '', mimeType: 'text/html',
					convert: 'google-document', targets: ['cloud:google'], produce: html },
				{ id: 'text', label: saveAsFormatLabel(t, 'text'), extension: 'txt', mimeType: 'text/plain',
					produce: () => { const ed = vm.activeEditor(); return ed ? ed.getText() : ''; } },
			];
		},
		// A shared list of choices is a file of the repository, named by its id.
		dropdownShareFormats(): SaveAsFormat[] {
			return [{
				id: 'choices', label: this.t('app.memo.dropdown.title', undefined, 'Choices of the dropdown'),
				extension: CHOICES_EXTENSION, mimeType: CHOICES_MIME, targets: ['repository'],
				produce: () => choicesFileText(dropdownShare?.choices || []),
			}];
		},
		// Items for the wt-file-tabs strip.
		fileTabItems(): { key: string; label: string; modified: boolean; title: string }[] {
			return (this.files as MemoFile[]).map((f: MemoFile) => ({
				key: f.id, label: f.name, modified: f.isModified, title: f.path || f.name,
			}));
		},

		// I18n labels for wt-find-replace (computed so they re-resolve on
		// locale change).
		findReplaceLabels(): Record<string, string> {
			return {
				find: this.t('app.memo.find.find', undefined, 'Find'),
				replace: this.t('app.memo.find.replace', undefined, 'Replace'),
				findPlaceholder: this.t('app.memo.find.findPlaceholder', undefined, 'Find...'),
				replacePlaceholder: this.t('app.memo.find.replacePlaceholder', undefined, 'Replace...'),
				replaceAll: this.t('app.memo.find.replaceAll', undefined, 'All'),
				clear: this.t('app.memo.find.clear', undefined, 'Clear'),
				matchCase: this.t('app.memo.find.matchCase', undefined, 'Match case'),
				wholeWord: this.t('app.memo.find.wholeWord', undefined, 'Whole word'),
				regex: this.t('app.memo.find.regex', undefined, 'Regular expression'),
				previous: this.t('app.memo.find.previous', undefined, 'Previous (Shift+Enter)'),
				next: this.t('app.memo.find.next', undefined, 'Next (Enter)'),
			};
		},

		dockSubtitle(): string {
			const f = (this as any).files[(this as any).currentFileIndex];
			return f?.name || '';
		},
		inspectorTarget(): InspectorTarget | null {
			const f = (this as any).files[(this as any).currentFileIndex];
			return f?.inspectorItem ?? null;
		},
		inspectorOptions(): Record<string, any> {
			return {
				showOpenItem: false,
				hasUnsavedChanges: !!(this as any).currentFile.isModified,
				pane: (this as any).datasetPane ? {} : null,
			};
		},
	},
	watch: {
		dockSubtitle(val: string) {
			(this as any).instance?.setDisplayInfo({ subtitle: val });
		},
		// The pane host in the Inspector's slot exists only while a pane is
		// set and the panel is open; (re)attach the block's element once the
		// DOM has caught up.
		datasetPane() {
			(this as any).$nextTick(() => (this as any).attachDatasetPane());
		},
		detailPanelVisible(visible: boolean) {
			if (visible) (this as any).$nextTick(() => (this as any).attachDatasetPane());
		},
	},
	methods: {
		// The language changed, or its messages did: what the editors draw
		// themselves, outside the app's bindings, says its words again. A
		// block being edited stays edited.
		relocalizeDocuments() {
			const vm = this;
			relocalizeDatasetViews();
			relocalizeExtensionBlocks();
			relocalizeChatViews();
			relocalizeDropdowns();
			const pageBreak = vm.t('app.memo.pageBreak', undefined, 'Page break');
			document.querySelectorAll('.memo-page-break-label').forEach((label) => { label.textContent = pageBreak; });
			// The placeholder of an empty memo is drawn as the editor updates.
			for (const ed of editors.values()) {
				if (!ed.isDestroyed) ed.view.dispatch(ed.state.tr.setMeta('addToHistory', false));
			}
		},
		// Reactive i18n lookup. Reads the localization snapshot so every binding
		// repaints when the user switches language or a bundle hot-reloads.
		t(messageId: string, params?: Record<string, any>, fallback?: string): string {
			return translate(this.localization, this.instance, messageId, params, fallback);
		},
		// Synchronous on purpose: window.appLaunch must be defined by the time
		// this returns, so the shell finds it on the first try instead of
		// polling for it (see wt-window.ts `appLaunch not found after waiting`).
		// Everything that needs a fetch — the wt-* templates, the inspector
		// template — is awaited inside appLaunch(), ahead of the readiness gate.
		onMounted() {
			const vm = this;

			vm.messageListener = async (event: MessageEvent) => {
				if (event.origin !== window.location.origin || event.source !== window.parent) return;
				const { type, ...payload } = event.data || {};
				if (type === 'theme-changed') {
					document.documentElement.dataset.theme = payload.theme;
					return;
				}
				if (handleLocalizationMessage(type, vm.localization, vm.instance)) {
					vm.relocalizeDocuments();
					return;
				}
			};
			window.addEventListener('message', vm.messageListener);

			document.addEventListener('keydown', (e: KeyboardEvent) => {
				// While an Inspector overlay is up the user is editing inside the
				// panel — let it own the keyboard and skip our global shortcuts.
				if (vm.inspectorOverlayOpen) return;
				if ((e.ctrlKey || e.metaKey) && (e.key === 's' || e.key === 'S')) {
					e.preventDefault();
					if (vm.currentFile.isModified && !vm.isSaving && !vm.currentFile.readOnly) vm.saveFile();
				} else if ((e.ctrlKey || e.metaKey) && (e.key === 'f' || e.key === 'F') && !e.shiftKey && !e.altKey) {
					// Ctrl+F opens the Find & Replace sidebar (matches the Text Editor).
					e.preventDefault();
					vm.openFindPanel();
				} else if ((e.ctrlKey || e.metaKey) && (e.key === 'i' || e.key === 'I')) {
					// Ctrl+I toggles the Inspector. ProseMirror also uses Ctrl+I for
					// italic, but the inspector toggle matches the Text Editor; the
					// toolbar / Ctrl+B still cover inline formatting.
					e.preventDefault();
					vm.toggleDetailPanel();
				} else if ((e.ctrlKey || e.metaKey) && (e.key === 'p' || e.key === 'P') && !e.shiftKey && !e.altKey) {
					// Ctrl+P prints the memo. Left to the browser it would print the
					// whole desktop (the top-level page), not this document.
					e.preventDefault();
					vm.printMemo();
				}
			});
			vm.attachPrintHandlers();

			window.appLaunch = async (instance: ApplicationInstance, options?: LaunchOptions) => {
				vm.instance = vm.$markRaw(instance);
				vm.inspectorApi = vm.$markRaw({
					content: instance.api.content,
					eventHub: instance.api.eventHub,
					popup: instance.popup,
				});
				instance.appState = () => {
					const paths = vm.files.map((f: MemoFile) => f.path).filter((p: string) => !!p);
					if (paths.length === 0) return {};
					return { paths, activeIndex: vm.currentFileIndex };
				};
				instance.setDisplayInfo({ subtitle: vm.dockSubtitle });

				const theme = vm.instance.api.theme.currentTheme || 'light';
				document.documentElement.dataset.theme = theme;

				refreshLocalization(vm.localization, vm.instance);

				// --- Readiness gate ---
				// Load every component template BEFORE the gated markup is
				// compiled, so each <wt-*> element finds its <template> on the
				// single connectedCallback it gets. Both loads are idempotent
				// enough for one call per window; appLaunch runs once per iframe.
				try {
					await Promise.all([initUi({ popupAdapter: createShellPopupAdapter(instance) }), loadInspectorTemplate(), loadChatThreadTemplate()]);
				} catch (e) {
					console.warn('[Memo] Failed to load component templates:', e);
				}
				chatThreadApi = {
					chat: new ChatServiceGraphQL(instance.api.graphql),
					eventHub: instance.api.eventHub,
					systemEventHub: instance.api.systemEventHub,
					content: instance.api.content,
					workspace: instance.api.workspace,
					userId: instance.currentUser?.id || '',
				};

				// Opening the gate builds the screen. Wait for that DOM before
				// touching anything inside it ($refs, the editor host).
				vm.isReady = true;
				await new Promise<void>((resolve) => vm.$nextTick(() => resolve()));
				vm.attachEditorHostErrorHandler();
				vm.attachEditorHostPointerHandler();

				await Promise.all([vm.loadDetailPanelState(), vm.loadEditorState()]);

				instance.setBeforeCloseCallback(async () => vm.confirmClose(), { confirms: true });

				if (options?.paths && options.paths.length > 0) {
					for (const p of options.paths) await vm.loadFile(p);
					const idx = options.activeIndex != null
						? Math.min(options.activeIndex, vm.files.length - 1)
						: vm.files.length - 1;
					if (vm.files.length > 0) vm.selectTab(idx);
					else vm.newFile();
				} else if (options?.path || options?.file) {
					await vm.loadFile(options.path || '', options.file);
					if (vm.files.length === 0) vm.newFile();
				} else {
					vm.newFile();
				}

				vm.$nextTick(() => instance.notifyLaunched());
			};
		},
		onUnmount() {
			const vm = this;
			unwatchActiveNode();
			activeDatasetPane = null;
			if (vm.messageListener) window.removeEventListener('message', vm.messageListener);
			for (const ed of editors.values()) {
				try { ed.destroy(); } catch { /* ignore */ }
			}
			editors.clear();
			fileHandles.clear();
			mounts.clear();
		},
		// ---- Window controls ----
		onMinimizeWindow() { this.instance?.minimize(); },
		onToggleMaximizeWindow() { this.instance?.toggleMaximize(); },
		onCloseWindow() { this.instance?.requestClose(); },
		// ---- Find & Replace (left sidebar drives the ProseMirror search plugin) ----
		searchOptions(): SearchOptions {
			return {
				caseSensitive: this.searchCaseSensitive,
				wholeWord: this.searchWholeWord,
				regex: this.searchRegex,
			};
		},
		toggleSidebarPanel() {
			const vm = this;
			vm.sidebarPanelVisible = !vm.sidebarPanelVisible;
			if (vm.sidebarPanelVisible) {
				vm.applySearchQuery();
				// Bump AFTER the pane exists so the component's focus-seq watcher
				// sees a change (a fresh component would miss a same-tick bump).
				vm.$nextTick(() => { vm.searchFocusSeq++; });
			} else {
				vm.clearSearchHighlight();
			}
		},
		openFindPanel() {
			const vm = this;
			const ed = vm.activeEditor();
			if (ed) {
				const { from, to, empty } = ed.state.selection;
				if (!empty) {
					const selected = ed.state.doc.textBetween(from, to);
					if (selected && !selected.includes('\n')) {
						vm.searchTerm = selected;
						vm.searchNotFound = false;
					}
				}
			}
			vm.sidebarPanelVisible = true;
			vm.applySearchQuery();
			vm.$nextTick(() => { vm.searchFocusSeq++; });
		},
		// Push the current term/options into the active editor's search plugin and
		// refresh the reactive match counters. Idempotent — safe to call before
		// every navigation/replace.
		applySearchQuery() {
			const ed = this.activeEditor();
			if (!ed) return;
			setMemoSearch(ed, this.searchTerm, this.searchOptions());
			this.syncSearchStatus();
		},
		syncSearchStatus() {
			const ed = this.activeEditor();
			const st = ed ? getMemoSearchState(ed) : null;
			const total = st ? st.matches.length : 0;
			this.searchMatchCount = total;
			this.searchMatchCurrent = st && st.current >= 0 ? st.current + 1 : 0;
			this.searchNotFound = !!this.searchTerm && total === 0;
		},
		clearSearchHighlight() {
			const ed = this.activeEditor();
			if (ed) clearMemoSearch(ed);
			this.searchMatchCount = 0;
			this.searchMatchCurrent = 0;
			this.searchNotFound = false;
		},
		// wt-find-replace 'change': the models (term / options) are already
		// updated when this fires — re-run the query.
		onSearchTermInput() {
			this.searchNotFound = false;
			this.applySearchQuery();
		},
		findNextMatch() {
			const ed = this.activeEditor();
			if (!ed || !this.searchTerm) return;
			this.applySearchQuery();
			const ok = memoSearchNext(ed);
			this.syncSearchStatus();
			this.searchNotFound = !ok;
		},
		findPrev() {
			const ed = this.activeEditor();
			if (!ed || !this.searchTerm) return;
			this.applySearchQuery();
			const ok = memoSearchPrev(ed);
			this.syncSearchStatus();
			this.searchNotFound = !ok;
		},
		replaceCurrent() {
			const ed = this.activeEditor();
			if (!ed || !this.searchTerm) return;
			this.applySearchQuery();
			const ok = memoReplaceCurrent(ed, this.replaceTerm);
			this.syncSearchStatus();
			if (!ok) this.searchNotFound = true;
		},
		replaceAllInDoc() {
			const ed = this.activeEditor();
			if (!ed || !this.searchTerm) return;
			this.applySearchQuery();
			const count = memoReplaceAll(ed, this.replaceTerm);
			this.syncSearchStatus();
			// A successful replace-all naturally leaves zero matches; don't report
			// that as "No matches" (which reads like the operation failed).
			this.searchNotFound = count === 0;
		},
		// ---- Inspector (right pane) ----
		toggleDetailPanel() {
			this.detailPanelVisible = !this.detailPanelVisible;
			this.persistDetailPanelState();
		},
		async persistDetailPanelState() {
			const vm = this;
			const db = vm.instance?.api?.db;
			const userID = vm.instance?.currentUser?.id || '*';
			if (!db) return;
			try {
				await db.setUserSetting(userID, 'memo', 'detailPanel', {
					visible: vm.detailPanelVisible,
					width: vm.detailPanelWidth,
				});
			} catch { /* ignore */ }
		},
		async loadDetailPanelState() {
			const vm = this;
			const db = vm.instance?.api?.db;
			const userID = vm.instance?.currentUser?.id || '*';
			if (!db) return;
			try {
				const state = await db.getUserSetting(userID, 'memo', 'detailPanel');
				if (state) {
					vm.detailPanelVisible = state.visible ?? false;
					vm.detailPanelWidth = state.width ?? 280;
				}
			} catch { /* ignore */ }
		},
		// ---- Editor width ----
		toggleEditorWide() {
			this.editorWide = !this.editorWide;
			this.persistEditorState();
		},
		async persistEditorState() {
			const vm = this;
			const db = vm.instance?.api?.db;
			const userID = vm.instance?.currentUser?.id || '*';
			if (!db) return;
			try {
				await db.setUserSetting(userID, 'memo', 'editor', { wide: vm.editorWide });
			} catch { /* ignore */ }
		},
		async loadEditorState() {
			const vm = this;
			const db = vm.instance?.api?.db;
			const userID = vm.instance?.currentUser?.id || '*';
			if (!db) return;
			try {
				const state = await db.getUserSetting(userID, 'memo', 'editor');
				if (state) vm.editorWide = state.wide === true;
			} catch { /* ignore */ }
		},
		// ---- Deletion confirmation ----
		confirmDatasetDelete(title: string, message: string, run?: () => Promise<void>): Promise<boolean> {
			const vm = this;
			const dialog = vm.datasetDeleteDialog;
			if (dialog.resolve) dialog.resolve(false);
			dialog.title = title;
			dialog.message = message;
			dialog.errorMessage = '';
			dialog.isLoading = false;
			dialog.run = run || null;
			dialog.visible = true;
			return new Promise((resolve) => { dialog.resolve = resolve; });
		},
		async onDatasetDeleteDialogAction(ok: boolean) {
			const vm = this;
			const dialog = vm.datasetDeleteDialog;
			if (dialog.isLoading) return;
			if (ok && dialog.run) {
				dialog.isLoading = true;
				dialog.errorMessage = '';
				try {
					await dialog.run();
				} catch (e: any) {
					dialog.errorMessage = e?.message || String(e);
					return;
				} finally {
					dialog.isLoading = false;
				}
			}
			if (dialog.resolve) dialog.resolve(ok);
			dialog.visible = false;
			dialog.run = null;
			dialog.resolve = null;
		},
		// ---- Dataset and row rename ----
		promptDatasetRename(name: string, apply: (name: string) => Promise<void>, options?: RenameOptions) {
			const vm = this;
			const dialog = vm.datasetRenameDialog;
			dialog.title = options?.title || '';
			dialog.label = options?.label || '';
			dialog.emptyName = options?.emptyName || '';
			dialog.name = name;
			dialog.errorMessage = '';
			dialog.isLoading = false;
			dialog.apply = apply;
			dialog.visible = true;
			vm.$nextTick(() => {
				const input = vm.$refs.datasetRenameInput as HTMLInputElement | undefined;
				input?.focus();
				input?.select();
			});
		},
		closeDatasetRenameDialog() {
			const vm = this;
			const dialog = vm.datasetRenameDialog;
			if (dialog.isLoading) return;
			dialog.visible = false;
			dialog.apply = null;
		},
		async submitDatasetRename() {
			const vm = this;
			const dialog = vm.datasetRenameDialog;
			const name = dialog.name.trim();
			if ((!name && !dialog.emptyName) || dialog.isLoading || !dialog.apply) return;
			dialog.isLoading = true;
			dialog.errorMessage = '';
			try {
				await dialog.apply(name);
				dialog.visible = false;
				dialog.apply = null;
			} catch (e: any) {
				dialog.errorMessage = e?.message || String(e);
			} finally {
				dialog.isLoading = false;
			}
		},
		onDatasetRenameKeydown(e: KeyboardEvent) {
			// Keys that belong to an input method composing text are not ours.
			if (e.isComposing) return;
			if (e.key === 'Enter') { e.preventDefault(); void this.submitDatasetRename(); }
		},
		// ---- Dataset column add / edit ----
		promptDatasetColumn(column: { name: string } | null, draft: ColumnDraft, apply: (draft: ColumnDraft) => Promise<void>) {
			const vm = this;
			const dialog = vm.datasetColumnDialog;
			dialog.storedName = column ? column.name : '';
			dialog.label = draft.label;
			dialog.key = draft.key;
			dialog.type = draft.type;
			dialog.multiple = draft.multiple;
			dialog.required = draft.required;
			dialog.print = draft.print;
			dialog.choices = draft.choices.map((c) => ({ ...c, id: 'c' + (++choiceSerial) }));
			dialog.defaultChoice = dialog.choices.find((c: ChoiceDraft) => c.isDefault)?.id || '';
			dialog.defaultChecked = draft.defaultText === 'true';
			dialog.defaultDate = draft.type === 'DATE' ? draft.defaultText : '';
			dialog.defaultText = draft.defaultText;
			dialog.keyTouched = !!column;
			dialog.errorMessage = '';
			dialog.isLoading = false;
			dialog.apply = apply;
			dialog.visible = true;
			vm.$nextTick(() => (vm.$refs.datasetColumnLabelInput as HTMLInputElement | undefined)?.focus());
		},
		closeDatasetColumnDialog() {
			const vm = this;
			const dialog = vm.datasetColumnDialog;
			if (dialog.isLoading) return;
			dialog.visible = false;
			dialog.apply = null;
		},
		async submitDatasetColumn() {
			const vm = this;
			const dialog = vm.datasetColumnDialog;
			if (dialog.isLoading || !dialog.apply) return;
			dialog.isLoading = true;
			dialog.errorMessage = '';
			try {
				await dialog.apply({
					label: dialog.label,
					key: dialog.key,
					type: dialog.type,
					multiple: dialog.multiple,
					required: dialog.required,
					print: dialog.print,
					choices: dialog.choices.map((c: ChoiceDraft & { id: string }) => ({
						value: c.value, label: c.label, color: c.color,
						isDefault: dialog.multiple ? c.isDefault : c.id === dialog.defaultChoice,
					})),
					defaultText: dialog.type === 'BOOLEAN' ? (dialog.defaultChecked ? 'true' : '')
						: dialog.type === 'DATE' ? dialog.defaultDate : dialog.defaultText,
				});
				dialog.visible = false;
				dialog.apply = null;
			} catch (e: any) {
				dialog.errorMessage = e?.message || String(e);
			} finally {
				dialog.isLoading = false;
			}
		},
		// Enter in any of the dialog's text inputs saves.
		onDatasetColumnKeydown(e: KeyboardEvent) {
			if (e.isComposing) return;
			if (e.key === 'Enter' && (e.target as HTMLElement | null)?.tagName === 'INPUT') {
				e.preventDefault();
				void this.submitDatasetColumn();
			}
		},
		// A new column's key follows its label until the user types one.
		onDatasetColumnLabelInput(e: Event) {
			const dialog = this.datasetColumnDialog;
			if (dialog.keyTouched) return;
			dialog.key = suggestKey((e.target as HTMLInputElement).value);
		},
		onDatasetColumnKeyInput(e: Event) {
			this.datasetColumnDialog.keyTouched = (e.target as HTMLInputElement).value !== '';
		},
		// ---- Dropdown choices ----
		// The dropdowns of a document whose own list is `list`, with their positions.
		dropdownsWith(editor: Editor, list: string): { pos: number; value: string }[] {
			const out: { pos: number; value: string }[] = [];
			editor.state.doc.descendants((node, pos) => {
				if (node.type.name !== DROPDOWN_NODE || node.attrs.source) return;
				if (JSON.stringify(readDropdownChoices(node.attrs.choices)) === list) out.push({ pos, value: String(node.attrs.value || '') });
			});
			return out;
		},
		// The dialog for one choice (dropdown-editing.ts asks for it).
		promptDropdownChoice(draft: DropdownChoiceDraft, apply: (labels: string[], color: string) => Promise<void>) {
			const vm = this;
			const dialog = vm.dropdownChoiceDialog;
			dialog.isNew = draft.isNew;
			dialog.label = draft.label;
			dialog.color = draft.color;
			dialog.others = draft.others.slice();
			dialog.room = draft.room;
			dialog.isSaving = false;
			dialog.errorMessage = '';
			dropdownChoiceApply = apply;
			dialog.visible = true;
			vm.$nextTick(() => {
				const input = document.querySelector('.memo-dropdown-choice-input') as HTMLInputElement | HTMLTextAreaElement | null;
				input?.focus();
				input?.select();
			});
		},
		closeDropdownChoiceDialog() {
			if (this.dropdownChoiceDialog.isSaving) return;
			this.dropdownChoiceDialog.visible = false;
			dropdownChoiceApply = null;
		},
		// The labels typed: one, or one per line for new choices.
		dropdownChoiceLabels(): string[] {
			const dialog = this.dropdownChoiceDialog;
			const lines = dialog.isNew ? dialog.label.split(/\r\n?|\n/) : [dialog.label];
			return lines.map((line: string) => line.trim()).filter(Boolean);
		},
		// What is wrong with the labels as they are typed; '' when they can be kept.
		dropdownChoiceProblem(): string {
			const vm = this;
			const dialog = vm.dropdownChoiceDialog;
			const labels: string[] = vm.dropdownChoiceLabels();
			const long = labels.find((label) => label.length > 100);
			if (long) return vm.t('app.memo.dropdown.tooLong', undefined, 'A choice is up to 100 characters.');
			const twice = labels.find((label, i) => labels.indexOf(label) !== i || dialog.others.includes(label));
			if (twice) return vm.t('app.memo.dropdown.twice', { label: twice }, '"{label}" is there twice.');
			if (dialog.isNew && labels.length > dialog.room) return vm.t('app.memo.dropdown.tooMany', { count: MAX_DROPDOWN_CHOICES }, 'Up to {count} choices.');
			return '';
		},
		canSaveDropdownChoice(): boolean {
			return !this.dropdownChoiceDialog.isSaving && !this.dropdownChoiceProblem() && this.dropdownChoiceLabels().length > 0;
		},
		async submitDropdownChoice() {
			const vm = this;
			const dialog = vm.dropdownChoiceDialog;
			if (!vm.canSaveDropdownChoice() || !dropdownChoiceApply) return;
			dialog.isSaving = true;
			dialog.errorMessage = '';
			try {
				await dropdownChoiceApply(vm.dropdownChoiceLabels(), dialog.color);
				dialog.visible = false;
				dropdownChoiceApply = null;
			} catch (e: any) {
				dialog.errorMessage = e?.message || String(e);
			} finally {
				dialog.isSaving = false;
			}
		},
		// Enter saves; in the lines of new choices it starts a line, and Ctrl+Enter saves.
		onDropdownChoiceKeydown(event: KeyboardEvent) {
			if (event.isComposing || event.key !== 'Enter') return;
			if (this.dropdownChoiceDialog.isNew && !(event.ctrlKey || event.metaKey)) return;
			event.preventDefault();
			void this.submitDropdownChoice();
		},
		pickDropdownChoiceColor(event: MouseEvent) {
			const dialog = this.dropdownChoiceDialog;
			this.pickDatasetColor(event.currentTarget as HTMLElement, dialog.color, (key: string) => { dialog.color = key; });
		},
		// ---- Shared lists of choices (shared-choices.ts) ----
		sharedLists(): SharedChoices {
			return sharedChoices || (sharedChoices = new SharedChoices(() => this.instance?.api));
		},
		shareDropdown(target: DropdownTarget) {
			dropdownShare = { editor: target.editor, choices: target.attrs.choices };
			this.dropdownShareDialog.fileName = `${this.t('app.memo.dropdown.fileName', undefined, 'choices')}.${CHOICES_EXTENSION}`;
			this.dropdownShareDialog.visible = true;
		},
		// The file is written: every dropdown of the memo with that list uses it.
		async onDropdownShared(detail: SaveAsSaved) {
			const vm = this;
			const share = dropdownShare;
			dropdownShare = null;
			if (!share || share.editor.isDestroyed) return;
			const node = await vm.instance?.api?.content?.getNode(detail.path);
			if (!node?.id) return;
			const { editor, choices } = share;
			const tr = editor.state.tr;
			for (const { pos, value } of vm.dropdownsWith(editor, JSON.stringify(choices))) tr.setNodeMarkup(pos, undefined, { value, choices, source: node.id });
			if (tr.docChanged) editor.view.dispatch(tr);
		},
		// ---- Dataset save as template ----
		promptDatasetTemplate(draft: TemplateDraft, apply: (draft: TemplateDraft) => Promise<void>) {
			const vm = this;
			const dialog = vm.datasetTemplateDialog;
			dialog.name = draft.name;
			dialog.scope = draft.scope;
			dialog.errorMessage = '';
			dialog.isLoading = false;
			dialog.apply = apply;
			dialog.visible = true;
			vm.$nextTick(() => {
				const input = vm.$refs.datasetTemplateNameInput as HTMLInputElement | undefined;
				input?.focus();
				input?.select();
			});
		},
		closeDatasetTemplateDialog() {
			const vm = this;
			const dialog = vm.datasetTemplateDialog;
			if (dialog.isLoading) return;
			dialog.visible = false;
			dialog.apply = null;
		},
		async submitDatasetTemplate() {
			const vm = this;
			const dialog = vm.datasetTemplateDialog;
			const name = dialog.name.trim();
			if (!name || dialog.isLoading || !dialog.apply) return;
			dialog.isLoading = true;
			dialog.errorMessage = '';
			try {
				await dialog.apply({ name, scope: dialog.scope });
				dialog.visible = false;
				dialog.apply = null;
			} catch (e: any) {
				dialog.errorMessage = e?.message || String(e);
			} finally {
				dialog.isLoading = false;
			}
		},
		onDatasetTemplateKeydown(e: KeyboardEvent) {
			if (e.isComposing) return;
			if (e.key === 'Enter') { e.preventDefault(); void this.submitDatasetTemplate(); }
		},
		// "My templates" lives under the user's home folder: not on offer while
		// the user is unknown.
		datasetTemplateScopeItems(): { value: TemplateScope; label: string; disabled: boolean }[] {
			const vm = this;
			return [
				{ value: 'personal', label: vm.t('app.memo.dataset.template.scope.personal', undefined, 'My templates'), disabled: !vm.instance?.currentUser?.id },
				{ value: 'shared', label: vm.t('app.memo.dataset.template.scope.shared', undefined, 'Shared templates'), disabled: false },
			];
		},
		datasetTypeLabel(type: string): string {
			return this.t('app.memo.dataset.type.' + type, undefined, type);
		},
		datasetTypeIcon(type: string): string {
			return typeIcon(type as ColumnDraft['type']);
		},
		// The type picker: the same menu as the block header's controls, with
		// each type's icon, rather than a plain wt-select.
		openDatasetColumnTypeMenu(event: MouseEvent) {
			const vm = this;
			const dialog = vm.datasetColumnDialog;
			const popup = vm.instance?.popup;
			if (!popup || dialog.storedName) return;
			const trigger = event.currentTarget as HTMLElement;
			const r = trigger.getBoundingClientRect();
			const handle = popup.open({
				anchor: { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height },
				placement: 'bottom-start',
				minWidth: r.width,
				items: COLUMN_TYPES.map((type) => ({ id: type, label: vm.datasetTypeLabel(type), icon: 'bi ' + typeIcon(type), selected: type === dialog.type })),
			});
			handle.result.then((id: string | null) => {
				if (id == null || !(COLUMN_TYPES as readonly string[]).includes(id)) return;
				dialog.type = id as ColumnDraft['type'];
			});
		},
		addDatasetColumnChoice() {
			const vm = this;
			vm.datasetColumnDialog.choices.push({ value: '', label: '', color: '', isDefault: false, id: 'c' + (++choiceSerial) });
			vm.$nextTick(() => {
				const inputs = document.querySelectorAll<HTMLInputElement>('.memo-dataset-choice-value');
				inputs[inputs.length - 1]?.focus();
			});
		},
		removeDatasetColumnChoice(index: number) {
			const dialog = this.datasetColumnDialog;
			const [removed] = dialog.choices.splice(index, 1);
			if (removed && removed.id === dialog.defaultChoice) dialog.defaultChoice = '';
		},
		// Which editor the column dialog shows for the default value, '' for none.
		datasetDefaultEditor(): '' | 'choice' | 'choices' | 'checkbox' | 'date' | 'number' | 'text' {
			const dialog = this.datasetColumnDialog;
			if (!hasDefaultField(dialog.type, dialog.multiple)) return '';
			if (dialog.type === 'STRING') {
				if (!dialog.choices.some((c: ChoiceDraft) => c.value.trim())) return 'text';
				return dialog.multiple ? 'choices' : 'choice';
			}
			if (dialog.type === 'DATE') return 'date';
			return dialog.type === 'BOOLEAN' ? 'checkbox' : 'number';
		},
		// The choices a default can be: the ones that have a value.
		datasetDefaultChoices(): (ChoiceDraft & { id: string })[] {
			return this.datasetColumnDialog.choices.filter((c: ChoiceDraft) => c.value.trim());
		},
		datasetDefaultChoiceItems(): { value: string; label: string }[] {
			return [
				{ value: '', label: this.t('app.memo.dataset.form.defaultNone', undefined, 'None') },
				...this.datasetDefaultChoices().map((c: ChoiceDraft & { id: string }) => ({ value: c.id, label: c.label.trim() || c.value.trim() })),
			];
		},
		datasetDefaultDateItems(): { value: string; label: string }[] {
			return [
				{ value: '', label: this.t('app.memo.dataset.form.defaultNone', undefined, 'None') },
				{ value: TODAY, label: this.t('app.memo.dataset.form.defaultToday', undefined, "Today's date") },
			];
		},
		datasetChoiceColor(key: string): string {
			return key ? (SWATCH_COLOR_MAP[key] || '') : '';
		},
		pickDatasetChoiceColor(event: MouseEvent, choice: ChoiceDraft) {
			this.pickDatasetColor(event.currentTarget as HTMLElement, choice.color, (key: string) => { choice.color = key; });
		},
		onInspectorOverlayChanged(open: boolean) { this.inspectorOverlayOpen = !!open; },
		onInspectorRevealItem(target: any) {
			const path = target?.path;
			if (!path) return;
			revealInContentBrowser(path);
		},
		watchActiveFileNode() {
			const vm = this;
			unwatchActiveNode();
			const file = vm.files[vm.currentFileIndex];
			// Only a repository node tells when it changes; a cloud file is read as
			// it was, and a write that finds it changed is refused (412).
			if (!file || !file.path || file.kind !== 'repository') return;
			const eventHub = vm.instance?.api?.eventHub;
			if (!eventHub || typeof eventHub.watchNode !== 'function') return;
			const path = file.path;
			activeNodeWatchUnsubscribe = eventHub.watchNode(path, () => {
				vm.refreshActiveFileMetadata(path);
			}, false);
		},
		async refreshActiveFileMetadata(path: string) {
			const vm = this;
			const idx = vm.files.findIndex((f: MemoFile) => f.path === path);
			if (idx < 0 || vm.files[idx].kind !== 'repository') return;
			const contentService = vm.instance?.api?.content;
			if (!contentService) return;
			let node: Node | null;
			try {
				node = await contentService.getNode(path);
			} catch {
				return;
			}
			if (!node) return;
			const file = vm.files[idx];
			const prevModified = file.modified || '';
			const nextModified = node.modified || '';
			const contentMayHaveChanged = !!prevModified && !!nextModified && prevModified !== nextModified;
			file.mimeType = node.mimeType || file.mimeType;
			file.encoding = node.encoding || 'UTF-8';
			file.isVersionable = node.isVersionable || false;
			file.isCheckedOut = node.isCheckedOut || false;
			file.baseVersionName = node.baseVersionName || '';
			file.downloadUrl = node.downloadUrl || '';
			file.uuid = node.uuid || '';
			file.modified = nextModified;
			file.inspectorItem = nodeToInspectorTarget(node);
			fileHandles.set(file.id, repositoryFileHandle(vm.instance.api, node));
			// A memo saved for the first time now has the identifier its
			// conversation is kept by, and the path a dataset is created next to.
			refreshChatViews();
			refreshDatasetViews();
			refreshExtensionBlocks();
			if (idx === vm.currentFileIndex) {
				vm.currentFile.mimeType = file.mimeType;
				vm.currentFile.encoding = file.encoding;
				vm.currentFile.isVersionable = file.isVersionable;
				vm.currentFile.isCheckedOut = file.isCheckedOut;
				vm.currentFile.baseVersionName = file.baseVersionName;
				vm.currentFile.downloadUrl = file.downloadUrl;
			}
			if (contentMayHaveChanged) vm.reloadFileContent(path, false);
		},
		async reloadFileContent(path: string, force: boolean) {
			const vm = this;
			const idx = vm.files.findIndex((f: MemoFile) => f.path === path);
			if (idx < 0 || vm.files[idx].kind !== 'repository') return;
			let file = vm.files[idx];
			if (!force && file.isModified) return;
			const contentService = vm.instance?.api?.content;
			if (!contentService) return;
			let text: string;
			try {
				const node: Node | null = await contentService.getNode(path);
				if (!node || !node.downloadUrl) return;
				const response = await fetch(node.downloadUrl);
				if (!response.ok) return;
				text = await response.text();
			} catch {
				return;
			}
			const liveIdx = vm.files.findIndex((f: MemoFile) => f.path === path);
			if (liveIdx < 0) return;
			file = vm.files[liveIdx];
			if (!force && file.isModified) return;
			if (text === file.originalContent && !file.isModified) return;
			file.originalContent = text;
			file.isModified = false;
			const ed = editors.get(file.id);
			if (ed) {
				ed.commands.setContent(parseContent(file.format, text), { emitUpdate: false } as any);
			}
			if (liveIdx === vm.currentFileIndex) {
				vm.currentFile.originalContent = text;
				vm.currentFile.isModified = false;
				vm.refreshActiveState();
				vm.refreshCounts();
			}
		},
		onInspectorContentReverted(detail: any) {
			const path = detail?.target?.path;
			if (!path) return;
			this.reloadFileContent(path, true);
			this.refreshActiveFileMetadata(path);
		},
		// ---- Dataset pane (a dataset block's face in the Inspector) ----
		// A block whose editing starts hands its pane here; the one that had it
		// is told to let go. Only the reactive mirror goes into data().
		activateDatasetPane(pane: DatasetPane) {
			const vm = this;
			const previous = activeDatasetPane;
			if (previous === pane) return;
			// A block whose tab is no longer shown cannot be edited.
			if (!pane.blockEl.closest('.memo-editor-mount.is-active')) {
				pane.deactivate();
				return;
			}
			activeDatasetPane = pane;
			if (previous) previous.deactivate();
			vm.datasetPane = true;
		},
		// Clear the pane, but only when it is still the active one: a block
		// being destroyed must not unseat the block that replaced it.
		deactivateDatasetPane(pane?: DatasetPane) {
			const vm = this;
			const current = activeDatasetPane;
			if (!current) return;
			if (pane && pane !== current) return;
			activeDatasetPane = null;
			vm.datasetPane = false;
			if (!pane) current.deactivate();
		},
		// A block asked for a form that lives in its pane: make sure the
		// Inspector is open to show it.
		revealDatasetPane() {
			const vm = this;
			if (vm.detailPanelVisible) return;
			vm.detailPanelVisible = true;
			vm.persistDetailPanelState();
		},
		// Put the active block's pane element into the Inspector's slot host
		// (see index.html). Idempotent: called whenever the pane or the panel's
		// visibility changes, and when the host element mounts.
		attachDatasetPane() {
			const vm = this;
			const host = (vm.$refs.datasetPaneHost as HTMLElement | undefined)
				|| (document.querySelector('.memo-dataset-pane-host') as HTMLElement | null);
			if (!host) return;
			const pane = activeDatasetPane;
			if (!pane) {
				host.replaceChildren();
				return;
			}
			if (pane.el.parentElement !== host) host.replaceChildren(pane.el);
		},
		// A click in the document outside an edited block ends its editing.
		attachEditorHostPointerHandler(): void {
			const editorHost = (this as any).$refs.editorHost as HTMLElement | undefined;
			if (editorHost) watchEditingClicks(editorHost);
		},
		// ---- Editor lifecycle ----
		buildExtensions(tabId?: string) {
			const vm = this;
			const placeholder = () => vm.t('app.memo.hint.slash', undefined, "Type '/' for commands, or just start writing…");
			return [
				// The document (memo-document.ts), the same in every editor of
				// a memo. Images are placed by dragging a Content Browser image onto
				// the editor (see handleDropEvent → insertImagesAtDrop); the node
				// stores the source node's URL, so the image remains the
				// repository-managed asset.
				...memoDocumentExtensions({
					placeholder,
					pageBreakLabel: () => vm.t('app.memo.pageBreak', undefined, 'Page break'),
					dropdown: {
						placeholder: () => vm.t('app.memo.dropdown.empty', undefined, 'Choose'),
						shared: vm.sharedLists(),
						open: (target) => void openDropdownMenu({
							popup: () => vm.instance?.popup,
							t: (key: string, params?: Record<string, any>, fallback?: string) => vm.t(key, params, fallback),
							editChoices: (t) => editDropdown(t.anchor),
							readShared: (source) => vm.sharedLists().read(source),
						}, target),
						// The list is edited in the dropdown and the Inspector, like a dataset's columns.
						edit: (view) => createDropdownEditing({
							t: (key: string, params?: Record<string, any>, fallback?: string) => vm.t(key, params, fallback),
							popup: () => vm.instance?.popup,
							shared: () => vm.sharedLists(),
							memoPath: () => (vm.files as MemoFile[]).find((f: MemoFile) => f.id === tabId)?.path || '',
							activatePane: (pane: DatasetPane) => vm.activateDatasetPane(pane),
							deactivatePane: (pane: DatasetPane) => vm.deactivateDatasetPane(pane),
							revealPane: () => vm.revealDatasetPane(),
							confirmDelete: (title: string, message: string) => vm.confirmDatasetDelete(title, message),
							editChoice: (draft, apply) => vm.promptDropdownChoice(draft, apply),
							share: (t) => vm.shareDropdown(t),
						}, view),
					},
				}),
				// What only this app does with the document:
				vm.buildSlashExtension(),
				// Dataset block (see dataset-view.ts). The host callbacks read the
				// component lazily so the node view never captures a reactive Proxy.
				createDatasetViewExtension({
					api: () => vm.instance?.api,
					popup: () => vm.instance?.popup,
					t: (key: string, params?: Record<string, any>, fallback?: string) => vm.t(key, params, fallback),
					timeZone: () => vm.localization?.timeZone || undefined,
					locale: () => vm.localization?.locale || undefined,
					openPath: (path: string) => { void vm.loadFile(path); },
					// The path of this editor's own tab, not of whichever tab is in
					// front: a block is drawn before its tab is selected.
					activeMemoPath: () => (vm.files as MemoFile[]).find((f: MemoFile) => f.id === tabId)?.path || '',
					userId: () => vm.instance?.currentUser?.id || '',
					activatePane: (pane: DatasetPane) => vm.activateDatasetPane(pane),
					deactivatePane: (pane: DatasetPane) => vm.deactivateDatasetPane(pane),
					confirmDelete: (title: string, message: string, run?: () => Promise<void>) => vm.confirmDatasetDelete(title, message, run),
					promptRename: (name: string, apply: (name: string) => Promise<void>, options?: RenameOptions) => vm.promptDatasetRename(name, apply, options),
					editColumn: (column: { name: string } | null, draft: ColumnDraft, apply: (draft: ColumnDraft) => Promise<void>) => vm.promptDatasetColumn(column, draft, apply),
					saveTemplate: (draft: TemplateDraft, apply: (draft: TemplateDraft) => Promise<void>) => vm.promptDatasetTemplate(draft, apply),
				}),
				// Conversation block (see chat-view.ts). The memo's identifier is
				// that of this editor's own tab, not of whichever tab is in front.
				createChatViewExtension({
					api: () => chatThreadApi,
					popup: () => vm.instance?.popup,
					t: (key: string, params?: Record<string, any>, fallback?: string) => vm.t(key, params, fallback),
					localization: () => vm.localization,
					memoId: () => {
						const file = (vm.files as MemoFile[]).find((f: MemoFile) => f.id === tabId);
						const id = file?.inspectorItem?.id || '';
						// Without an identifier the target falls back to the path, which names no conversation.
						return id.startsWith('/') ? '' : id;
					},
				}),
				// Blocks other apps draw (see extension-block.ts).
				createExtensionBlockExtension(vm.extensionBlockHost(tabId)),
				// The grip next to the hovered block that drags it elsewhere.
				createDragHandleExtension({
					title: () => vm.t('app.memo.dragHandle', undefined, 'Drag to move, click to select'),
				}),
				// Find & Replace (highlights + match registry); see search.ts.
				createSearchExtension(),
			];
		},
		// What an extension block is lent (see extension-block.ts). The memo is
		// that of this editor's own tab, not of whichever tab is in front; the
		// callbacks read the component lazily, so a block never holds a Proxy.
		extensionBlockHost(tabId?: string): ExtensionBlockHost {
			const vm = this;
			return {
				api: () => vm.instance?.api,
				popup: () => vm.instance?.popup,
				t: (key: string, params?: Record<string, any>, fallback?: string) => vm.t(key, params, fallback),
				locale: () => vm.localization?.locale || '',
				userId: () => vm.instance?.currentUser?.id || '',
				apps: () => (window.parent as any).Webtop?.apps || [],
				memo: () => {
					const file = (vm.files as MemoFile[]).find((f: MemoFile) => f.id === tabId);
					// Only a memo of the repository has a folder to put things next to
					// and an identifier; the target's id falls back to the path.
					const id = file?.inspectorItem?.id || '';
					return {
						path: file && file.kind === 'repository' ? file.path : '',
						id: id.startsWith('/') ? '' : id,
					};
				},
			};
		},
		// Tiptap's ResizableNodeView keeps each image hidden
		// (visibility:hidden; pointer-events:none) until its <img> fires `load`.
		// If a referenced repository asset is gone (deleted / moved / expired),
		// `load` never fires, so the node would stay invisible *and* unclickable —
		// impossible to select or delete with the mouse. `error` events don't
		// bubble, so catch them in the capture phase on the shared editor host and
		// reveal the failed image's container so the broken node stays selectable.
		//
		// Called from appLaunch after the readiness gate opens: the editor host
		// lives inside the gate, so it does not exist at onMounted time.
		attachEditorHostErrorHandler(): void {
			const vm = this as any;
			const editorHost = vm.$refs.editorHost as HTMLElement | undefined;
			if (!editorHost) {
				console.warn('[Memo] editor host not found; broken images may stay unselectable.');
				return;
			}
			editorHost.addEventListener('error', (e: Event) => {
				const target = e.target as HTMLElement | null;
				if (!target || target.tagName !== 'IMG') return;
				const container = target.closest('[data-resize-container]') as HTMLElement | null;
				if (container) {
					container.style.visibility = '';
					container.style.pointerEvents = '';
				}
			}, true);
		},
		// Create (once) the per-tab Editor and its mount, returning the Editor.
		ensureEditor(file: MemoFile, content: any): Editor {
			const vm = this;
			let ed = editors.get(file.id);
			if (ed) return ed;
			const host = vm.$refs.editorHost as HTMLElement | undefined;
			const mount = document.createElement('div');
			mount.className = 'memo-editor-mount';
			mount.dataset.tabId = file.id;
			if (host) host.appendChild(mount);
			mounts.set(file.id, mount);
			ed = new Editor({
				element: mount,
				extensions: vm.buildExtensions(file.id),
				content,
				autofocus: false,
				onUpdate: () => vm.onEditorUpdate(file.id),
				onSelectionUpdate: () => {
					if (file.id !== vm.activeId()) return;
					vm.refreshActiveState();
					checkEditingSelection(ed!);
				},
			});
			editors.set(file.id, ed);
			return ed;
		},
		activeId(): string {
			const f = (this as any).files[(this as any).currentFileIndex];
			return f?.id || '';
		},
		activeEditor(): Editor | null {
			return editors.get(this.activeId()) || null;
		},
		// Serialize the active editor's content to the on-disk string form.
		serializeActive(): string {
			const ed = this.activeEditor();
			if (!ed) return this.currentFile.originalContent;
			return this.serializeEditor(ed, this.currentFile.format);
		},
		serializeEditor(ed: Editor, format: MemoFormat): string {
			if (format === 'json') {
				return JSON.stringify({ version: MEMO_FORMAT_VERSION, type: 'tiptap', doc: ed.getJSON() });
			}
			return ed.getHTML();
		},
		onEditorUpdate(tabId: string) {
			const vm = this;
			if (tabId !== vm.activeId()) return;
			const ed = editors.get(tabId);
			if (!ed) return;
			const serialized = vm.serializeEditor(ed, vm.currentFile.format);
			const modified = serialized !== vm.currentFile.originalContent;
			vm.currentFile.isModified = modified;
			if (vm.currentFileIndex >= 0 && vm.currentFileIndex < vm.files.length) {
				vm.files[vm.currentFileIndex].isModified = modified;
			}
			vm.refreshActiveState();
			vm.refreshCounts();
		},
		refreshCounts() {
			const ed = this.activeEditor();
			if (!ed) { this.wordCount = 0; this.charCount = 0; return; }
			const text = ed.getText({ blockSeparator: '\n' } as any) || '';
			this.charCount = text.length;
			const words = text.trim().match(/\S+/g);
			this.wordCount = words ? words.length : 0;
		},
		refreshActiveState() {
			const vm = this;
			const ed = vm.activeEditor();
			const a = vm.active;
			if (!ed) return;
			a.paragraph = ed.isActive('paragraph');
			a.h1 = ed.isActive('heading', { level: 1 });
			a.h2 = ed.isActive('heading', { level: 2 });
			a.h3 = ed.isActive('heading', { level: 3 });
			a.bold = ed.isActive('bold');
			a.italic = ed.isActive('italic');
			a.underline = ed.isActive('underline');
			a.strike = ed.isActive('strike');
			a.code = ed.isActive('code');
			a.highlight = ed.isActive('highlight');
			a.link = ed.isActive('link');
			a.bulletList = ed.isActive('bulletList');
			a.orderedList = ed.isActive('orderedList');
			a.taskList = ed.isActive('taskList');
			a.blockquote = ed.isActive('blockquote');
			a.codeBlock = ed.isActive('codeBlock');
			a.alignLeft = ed.isActive({ textAlign: 'left' });
			a.alignCenter = ed.isActive({ textAlign: 'center' });
			a.alignRight = ed.isActive({ textAlign: 'right' });
			a.table = ed.isActive('table');
			vm.canUndo = ed.can().undo();
			vm.canRedo = ed.can().redo();
		},
		focusEditor() {
			const vm = this;
			const ed = vm.activeEditor();
			if (!ed) return;
			const doFocus = () => {
				try { window.focus(); ed.commands.focus(); } catch { /* ignore */ }
			};
			vm.$nextTick(() => { doFocus(); setTimeout(doFocus, 0); });
		},
		// ---- Formatting actions (chained through the active editor) ----
		chain() {
			const ed = this.activeEditor();
			return ed ? ed.chain().focus() : null;
		},
		setParagraph() { this.chain()?.setParagraph().run(); },
		toggleHeading(level: number) { this.chain()?.toggleHeading({ level }).run(); },
		toggleBold() { this.chain()?.toggleBold().run(); },
		toggleItalic() { this.chain()?.toggleItalic().run(); },
		toggleUnderline() { this.chain()?.toggleUnderline().run(); },
		toggleStrike() { this.chain()?.toggleStrike().run(); },
		toggleCode() { this.chain()?.toggleCode().run(); },
		toggleHighlight() { this.chain()?.toggleHighlight().run(); },
		toggleBulletList() { this.chain()?.toggleBulletList().run(); },
		toggleOrderedList() { this.chain()?.toggleOrderedList().run(); },
		toggleTaskList() { this.chain()?.toggleTaskList().run(); },
		toggleBlockquote() { this.chain()?.toggleBlockquote().run(); },
		toggleCodeBlock() { this.chain()?.toggleCodeBlock().run(); },
		setAlign(align: string) { this.chain()?.setTextAlign(align).run(); },
		insertHorizontalRule() { this.chain()?.setHorizontalRule().run(); },
		insertPageBreak() { this.chain()?.setPageBreak().run(); },
		insertTable() { this.chain()?.insertTable({ rows: 3, cols: 3, withHeaderRow: true }).run(); },
		addColumnAfter() { this.chain()?.addColumnAfter().run(); },
		addRowAfter() { this.chain()?.addRowAfter().run(); },
		deleteColumn() { this.chain()?.deleteColumn().run(); },
		deleteRow() { this.chain()?.deleteRow().run(); },
		toggleHeaderRow() { this.chain()?.toggleHeaderRow().run(); },
		deleteTable() { this.chain()?.deleteTable().run(); },
		// ---- Link dialog (standard webtop dialog, replaces window.prompt) ----
		promptLink() {
			const vm = this;
			const ed = vm.activeEditor();
			if (!ed) return;
			const hasExisting = ed.isActive('link');
			vm.linkDialog.url = hasExisting ? (ed.getAttributes('link').href || '') : '';
			vm.linkDialog.hasExisting = hasExisting;
			vm.linkDialog.visible = true;
			vm.$nextTick(() => {
				const input = vm.$refs.linkInput as HTMLInputElement | undefined;
				input?.focus();
				input?.select();
			});
		},
		confirmLinkDialog() {
			const vm = this;
			const ed = vm.activeEditor();
			const url = vm.linkDialog.url.trim();
			vm.linkDialog.visible = false;
			if (!ed) return;
			if (url === '') {
				// Empty URL clears any existing link rather than setting a blank href.
				ed.chain().focus().extendMarkRange('link').unsetLink().run();
				return;
			}
			ed.chain().focus().extendMarkRange('link').setLink({ href: url }).run();
		},
		removeLinkDialog() {
			const vm = this;
			const ed = vm.activeEditor();
			vm.linkDialog.visible = false;
			ed?.chain().focus().extendMarkRange('link').unsetLink().run();
		},
		cancelLinkDialog() {
			this.linkDialog.visible = false;
		},
		// ---- Colour menus (shell-rendered swatch-grid context menus) ----
		// Text colour and highlight colour both raise the same swatch grid in the
		// shell realm (so it escapes the iframe and matches every other app's
		// menu chrome). The chosen swatch's id is
		// `<kind>:<paletteKey|__clear__>` — see applyColorAction.
		openColorMenu(event: MouseEvent) { this.openSwatchMenu(event, 'text'); },
		openHighlightMenu(event: MouseEvent) { this.openSwatchMenu(event, 'highlight'); },
		openSwatchMenu(event: MouseEvent, kind: 'text' | 'highlight') {
			const vm = this;
			const ed = vm.activeEditor();
			if (!ed) return;
			const current = kind === 'text'
				? (ed.getAttributes('textStyle').color || '')
				: (ed.getAttributes('highlight').color || '');
			const currentLc = String(current).toLowerCase();
			// Highlights use the pale companion palette so dark body text stays
			// readable; foreground text colour uses the saturated base palette.
			const palette = kind === 'highlight' ? SWATCH_HIGHLIGHT_COLORS : SWATCH_COLORS;
			const items: any[] = palette.map((c) => ({
				id: `${kind}:${c.key}`,
				label: vm.t('app.memo.color.' + c.key, undefined, c.label),
				swatch: c.value,
				selected: c.value.toLowerCase() === currentLc,
			}));
			// Trailing "Default / none" cell (no swatch → rendered as a dashed X).
			items.push({
				id: `${kind}:${COLOR_CLEAR}`,
				label: vm.t('app.memo.format.colorClear', undefined, 'Default'),
				icon: 'bi-x-lg',
				selected: currentLc === '',
			});
			const btn = (event.currentTarget as HTMLElement) || (event.target as HTMLElement);
			vm.openSwatchGrid(btn.getBoundingClientRect(), items);
		},
		// A dataset column choice's colour: the same swatch grid, anchored to
		// the choice's dot, with a trailing "No color" cell. The pick comes back as
		// `choice:<paletteKey|__clear__>` and goes to `apply` ('' for none).
		pickDatasetColor(anchor: HTMLElement, current: string, apply: (key: string) => void) {
			const vm = this;
			const items: any[] = SWATCH_COLORS.map((c) => ({
				id: `choice:${c.key}`,
				label: vm.t('app.memo.color.' + c.key, undefined, c.label),
				swatch: c.value,
				selected: c.key === current,
			}));
			items.push({
				id: `choice:${COLOR_CLEAR}`,
				label: vm.t('app.memo.dataset.color.none', undefined, 'No color'),
				icon: 'bi-x-lg',
				selected: !current,
			});
			datasetColorApply = apply;
			vm.openSwatchGrid(anchor.getBoundingClientRect(), items);
		},
		// The shell's swatch grid under `rect`; the chosen id goes to applyColorAction.
		openSwatchGrid(rect: DOMRect, items: any[]) {
			const vm = this;
			vm.instance?.popup.open({ anchor: rect, items, variant: 'swatch-grid', columns: 6 })
				.result.then((id: string | number | null) => {
					if (id != null) vm.applyColorAction(String(id));
				});
		},
		// Apply a colour chosen from the shell swatch grid. `action` is
		// `<kind>:<paletteKey|__clear__>`.
		applyColorAction(action: string) {
			const vm = this;
			if (!action) return;
			const sep = action.indexOf(':');
			if (sep < 0) return;
			const kind = action.slice(0, sep);
			const key = action.slice(sep + 1);
			if (kind === 'choice') {
				const apply = datasetColorApply;
				datasetColorApply = null;
				if (apply) apply(key === COLOR_CLEAR ? '' : key);
				return;
			}
			const ed = vm.activeEditor();
			if (!ed) return;
			if (kind === 'text') {
				if (key === COLOR_CLEAR) ed.chain().focus().unsetColor().run();
				else {
					const c = SWATCH_COLORS.find((x) => x.key === key);
					if (c) ed.chain().focus().setColor(c.value).run();
				}
			} else if (kind === 'highlight') {
				if (key === COLOR_CLEAR) ed.chain().focus().unsetHighlight().run();
				else {
					const c = SWATCH_HIGHLIGHT_COLORS.find((x) => x.key === key);
					if (c) ed.chain().focus().setHighlight({ color: c.value }).run();
				}
			}
		},
		// ---- Slash command menu ----
		// The command catalog. Each entry runs against the active editor, first
		// deleting the typed "/query" range so only the resulting block remains.
		slashItems(query: string): any[] {
			const vm = this;
			const items = [
				{ key: 'text', icon: 'bi-text-paragraph', title: vm.t('app.memo.slash.text', undefined, 'Text'), desc: vm.t('app.memo.slash.textDesc', undefined, 'Plain paragraph'), run: (e: Editor, r: Range) => e.chain().focus().deleteRange(r).setParagraph().run() },
				{ key: 'h1', icon: 'bi-type-h1', title: vm.t('app.memo.slash.h1', undefined, 'Heading 1'), desc: vm.t('app.memo.slash.h1Desc', undefined, 'Large section heading'), run: (e: Editor, r: Range) => e.chain().focus().deleteRange(r).setNode('heading', { level: 1 }).run() },
				{ key: 'h2', icon: 'bi-type-h2', title: vm.t('app.memo.slash.h2', undefined, 'Heading 2'), desc: vm.t('app.memo.slash.h2Desc', undefined, 'Medium section heading'), run: (e: Editor, r: Range) => e.chain().focus().deleteRange(r).setNode('heading', { level: 2 }).run() },
				{ key: 'h3', icon: 'bi-type-h3', title: vm.t('app.memo.slash.h3', undefined, 'Heading 3'), desc: vm.t('app.memo.slash.h3Desc', undefined, 'Small section heading'), run: (e: Editor, r: Range) => e.chain().focus().deleteRange(r).setNode('heading', { level: 3 }).run() },
				{ key: 'bullet', icon: 'bi-list-ul', title: vm.t('app.memo.slash.bullet', undefined, 'Bullet list'), desc: vm.t('app.memo.slash.bulletDesc', undefined, 'Simple bulleted list'), run: (e: Editor, r: Range) => e.chain().focus().deleteRange(r).toggleBulletList().run() },
				{ key: 'ordered', icon: 'bi-list-ol', title: vm.t('app.memo.slash.ordered', undefined, 'Numbered list'), desc: vm.t('app.memo.slash.orderedDesc', undefined, 'Ordered list'), run: (e: Editor, r: Range) => e.chain().focus().deleteRange(r).toggleOrderedList().run() },
				{ key: 'task', icon: 'bi-list-check', title: vm.t('app.memo.slash.task', undefined, 'Task list'), desc: vm.t('app.memo.slash.taskDesc', undefined, 'Checklist with checkboxes'), run: (e: Editor, r: Range) => e.chain().focus().deleteRange(r).toggleTaskList().run() },
				{ key: 'quote', icon: 'bi-quote', title: vm.t('app.memo.slash.quote', undefined, 'Quote'), desc: vm.t('app.memo.slash.quoteDesc', undefined, 'Block quotation'), run: (e: Editor, r: Range) => e.chain().focus().deleteRange(r).toggleBlockquote().run() },
				{ key: 'code', icon: 'bi-code-square', title: vm.t('app.memo.slash.code', undefined, 'Code block'), desc: vm.t('app.memo.slash.codeDesc', undefined, 'Preformatted code'), run: (e: Editor, r: Range) => e.chain().focus().deleteRange(r).toggleCodeBlock().run() },
				{ key: 'table', icon: 'bi-table', title: vm.t('app.memo.slash.table', undefined, 'Table'), desc: vm.t('app.memo.slash.tableDesc', undefined, '3×3 table with header'), run: (e: Editor, r: Range) => e.chain().focus().deleteRange(r).insertTable({ rows: 3, cols: 3, withHeaderRow: true }).run() },
				{ key: 'dropdown', icon: 'bi-menu-button', title: vm.t('app.memo.slash.dropdown', undefined, 'Dropdown'), desc: vm.t('app.memo.slash.dropdownDesc', undefined, 'A value chosen from a list, in the text'), run: (e: Editor, r: Range) => insertEdited(() => e.chain().focus().deleteRange(r).insertContent({ type: DROPDOWN_NODE, attrs: { value: '', choices: [] } }).run()) },
				{ key: 'dataset', icon: 'bi-database', title: vm.t('app.memo.slash.dataset', undefined, 'Dataset'), desc: vm.t('app.memo.slash.datasetDesc', undefined, 'Folder of memos as an editable table'), run: (e: Editor, r: Range) => insertEdited(() => e.chain().focus().deleteRange(r).insertContent({ type: DATASET_VIEW_NODE, attrs: { path: '' } }).run()) },
				{ key: 'chat', icon: 'bi-chat-dots', title: vm.t('app.memo.slash.chat', undefined, 'Conversation'), desc: vm.t('app.memo.slash.chatDesc', undefined, 'The conversation of this memo, live in the page'), run: (e: Editor, r: Range) => e.chain().focus().deleteRange(r).insertContent({ type: CHAT_VIEW_NODE }).run() },
				// The blocks the installed apps add (see extension-block.ts). The
				// typed "/query" goes first; the block comes once its app answered.
				...declaredBlocks(vm.extensionBlockHost()).map((b) => ({
					key: 'ext:' + b.use,
					icon: b.icon,
					title: b.title,
					desc: b.description,
					run: (e: Editor, r: Range) => {
						e.chain().focus().deleteRange(r).run();
						const tabId = (vm.files as MemoFile[])[vm.currentFileIndex]?.id;
						void insertExtensionBlock(vm.extensionBlockHost(tabId), e, b.use);
					},
				})),
				{ key: 'divider', icon: 'bi-dash-lg', title: vm.t('app.memo.slash.divider', undefined, 'Divider'), desc: vm.t('app.memo.slash.dividerDesc', undefined, 'Horizontal rule'), run: (e: Editor, r: Range) => e.chain().focus().deleteRange(r).setHorizontalRule().run() },
				{ key: 'pagebreak', icon: 'bi-file-break', title: vm.t('app.memo.slash.pageBreak', undefined, 'Page break'), desc: vm.t('app.memo.slash.pageBreakDesc', undefined, 'Start a new page when printed'), run: (e: Editor, r: Range) => e.chain().focus().deleteRange(r).setPageBreak().run() },
			];
			const q = (query || '').toLowerCase().trim();
			if (!q) return items;
			return items.filter((it) => it.title.toLowerCase().includes(q) || it.key.includes(q));
		},
		buildSlashExtension(): any {
			const vm = this;
			return Extension.create({
				name: 'slashCommand',
				addProseMirrorPlugins() {
					return [
						Suggestion({
							editor: this.editor,
							char: '/',
							startOfLine: false,
							// Don't trigger inside code blocks.
							allow: ({ editor }: any) => !editor.isActive('codeBlock'),
							items: ({ query }: { query: string }) => vm.slashItems(query),
							command: ({ editor, range, props }: any) => props.run(editor, range),
							render: () => vm.makeSlashRenderer(),
						}),
					];
				},
			});
		},
		// Returns the render lifecycle object the Suggestion plugin drives. The
		// menu itself is rendered by the shell via the popup service (the same
		// iframe-escaping mechanism the Inspector dropdowns use), so it can't be
		// clipped by the editor iframe and shares every other app's menu chrome.
		// The editor keeps keyboard focus and drives selection: arrow keys move
		// the `highlighted` row via handle.update(), Enter runs the command.
		makeSlashRenderer() {
			const vm = this;
			let handle: any = null;
			let items: any[] = [];
			let selected = 0;
			let command: (item: any) => void = () => {};

			const toPopupItems = () => {
				if (!items.length) {
					return [{
						id: '__none__',
						label: vm.t('app.memo.slash.empty', undefined, 'No matching blocks'),
						disabled: true,
					}];
				}
				return items.map((it, i) => ({
					id: it.key,
					label: it.title,
					description: it.desc,
					icon: 'bi ' + it.icon,
					highlighted: i === selected,
				}));
			};

			const anchorFrom = (rect: DOMRect | null | undefined) => rect
				? { left: rect.left, top: rect.top, right: rect.right, bottom: rect.bottom, width: rect.width, height: rect.height }
				: { left: 0, top: 0 };

			const refresh = () => { if (handle) handle.update(toPopupItems()); };

			const closeHandle = () => {
				if (handle) { try { handle.close(); } catch { /* ignore */ } handle = null; }
			};

			return {
				onStart: (props: any) => {
					items = props.items || [];
					selected = 0;
					command = (item: any) => props.command(item);
					const popup = vm.instance?.popup;
					if (!popup) return;
					handle = popup.open({
						anchor: anchorFrom(props.clientRect?.()),
						placement: 'bottom-start',
						minWidth: 240,
						items: toPopupItems(),
					});
					// Mouse click resolves the result promise with the chosen id.
					handle.result.then((id: string | number | null) => {
						handle = null;
						if (id == null || id === '__none__') return;
						const chosen = items.find((it) => it.key === id);
						if (chosen) command(chosen);
					});
				},
				onUpdate: (props: any) => {
					items = props.items || [];
					selected = 0;
					command = (item: any) => props.command(item);
					refresh();
				},
				onKeyDown: (props: any) => {
					const e = props.event as KeyboardEvent;
					if (!handle) return false;
					if (e.key === 'ArrowDown') {
						if (items.length) { selected = (selected + 1) % items.length; refresh(); }
						return true;
					}
					if (e.key === 'ArrowUp') {
						if (items.length) { selected = (selected - 1 + items.length) % items.length; refresh(); }
						return true;
					}
					if (e.key === 'Enter') {
						const chosen = items[selected];
						if (chosen) { const run = command; closeHandle(); run(chosen); }
						return true;
					}
					if (e.key === 'Escape') {
						closeHandle();
						return true;
					}
					return false;
				},
				onExit: () => { closeHandle(); },
			};
		},
		// ---- Tab management ----
		generateFileID(): string {
			return 'memo_' + Date.now() + '_' + Math.random().toString(36).substr(2, 9);
		},
		saveCurrentFileState() {
			const vm = this;
			if (vm.currentFileIndex < 0 || vm.currentFileIndex >= vm.files.length) return;
			const file = vm.files[vm.currentFileIndex];
			file.kind = vm.currentFile.kind;
			file.readOnly = vm.currentFile.readOnly;
			file.path = vm.currentFile.path;
			file.name = vm.currentFile.name;
			file.mimeType = vm.currentFile.mimeType;
			file.format = vm.currentFile.format;
			file.originalContent = vm.currentFile.originalContent;
			file.isModified = vm.currentFile.isModified;
			file.isVersionable = vm.currentFile.isVersionable;
			file.isCheckedOut = vm.currentFile.isCheckedOut;
			file.baseVersionName = vm.currentFile.baseVersionName;
			file.encoding = vm.currentFile.encoding;
			file.downloadUrl = vm.currentFile.downloadUrl;
		},
		restoreFileState(index: number) {
			const vm = this;
			const file = vm.files[index];
			if (!file) return;
			// The cursor leaves the previous tab's document, and the block edited
			// there with it.
			finishEditingOutside(null);
			vm.deactivateDatasetPane();
			vm.currentFile.kind = file.kind;
			vm.currentFile.readOnly = file.readOnly;
			vm.currentFile.path = file.path;
			vm.currentFile.name = file.name;
			vm.currentFile.mimeType = file.mimeType;
			vm.currentFile.format = file.format;
			vm.currentFile.originalContent = file.originalContent;
			vm.currentFile.isModified = file.isModified;
			vm.currentFile.isVersionable = file.isVersionable;
			vm.currentFile.isCheckedOut = file.isCheckedOut;
			vm.currentFile.baseVersionName = file.baseVersionName;
			vm.currentFile.encoding = file.encoding;
			vm.currentFile.downloadUrl = file.downloadUrl;
			// Show only this tab's editor mount.
			for (const [id, m] of mounts) m.classList.toggle('is-active', id === file.id);
			vm.refreshActiveState();
			vm.refreshCounts();
			vm.focusEditor();
			vm.watchActiveFileNode();
			// Re-apply the find query to this tab's editor so highlights and the
			// match count follow the active document (each editor owns its own
			// search plugin state).
			if (vm.sidebarPanelVisible) vm.applySearchQuery();
		},
		selectTab(index: number) {
			const vm = this;
			if (index === vm.currentFileIndex) return;
			if (index < 0 || index >= vm.files.length) return;
			vm.saveCurrentFileState();
			vm.currentFileIndex = index;
			vm.restoreFileState(index);
			if (vm.instance) vm.instance.windowTitle = vm.windowTitleFor(vm.files[index]);
		},
		async closeFile(index: number) {
			const vm = this;
			if (index < 0 || index >= vm.files.length) return;
			const file = vm.files[index];
			const originalIndex = vm.currentFileIndex;
			if (vm.currentFileIndex >= 0) vm.saveCurrentFileState();

			if (file.isModified) {
				if (index !== vm.currentFileIndex) {
					vm.currentFileIndex = index;
					vm.restoreFileState(index);
				}
				const result = await vm.showCloseConfirmDialog();
				if (result === 'cancel') return;
				if (result === 'save') {
					await vm.saveFile();
					if (vm.currentFile.isModified) return;
				}
			}

			// Tear down the tab's editor + mount.
			const ed = editors.get(file.id);
			if (ed) { try { ed.destroy(); } catch { /* ignore */ } editors.delete(file.id); }
			fileHandles.delete(file.id);
			const m = mounts.get(file.id);
			if (m) { try { m.remove(); } catch { /* ignore */ } mounts.delete(file.id); }
			vm.files.splice(index, 1);

			if (vm.files.length === 0) {
				vm.currentFileIndex = -1;
				vm.newFile();
				return;
			}

			let targetIndex: number;
			if (index === originalIndex) targetIndex = Math.min(index, vm.files.length - 1);
			else if (index < originalIndex) targetIndex = originalIndex - 1;
			else targetIndex = originalIndex;

			vm.currentFileIndex = targetIndex;
			vm.restoreFileState(targetIndex);
			if (vm.instance) vm.instance.windowTitle = vm.windowTitleFor(vm.files[targetIndex]);
		},
		newFile() {
			const vm = this;
			if (vm.currentFileIndex >= 0) vm.saveCurrentFileState();

			const baseName = vm.t('app.memo.untitled', undefined, 'Untitled');
			const name = `${baseName}.${MEMO_EXTENSION}`;
			const original = JSON.stringify({ version: MEMO_FORMAT_VERSION, type: 'tiptap', doc: emptyDoc() });

			const newFile: MemoFile = {
				id: vm.generateFileID(),
				kind: 'repository',
				readOnly: false,
				path: '',
				name,
				mimeType: MEMO_MIME,
				format: 'json',
				originalContent: original,
				isModified: false,
				isVersionable: false,
				isCheckedOut: false,
				baseVersionName: '',
				encoding: 'UTF-8',
				downloadUrl: '',
				uuid: '',
				modified: '',
				inspectorItem: null,
			};

			vm.files.push(newFile);
			vm.ensureEditor(newFile, emptyDoc());
			vm.currentFileIndex = vm.files.length - 1;
			vm.restoreFileState(vm.currentFileIndex);
			if (vm.instance) vm.instance.windowTitle = name;
		},
		// ---- Drag & drop ----
		onAppDragOver(event: DragEvent) {
			if (event.dataTransfer) event.dataTransfer.dropEffect = 'none';
		},
		onCenterPaneDragOver(event: DragEvent) {
			if (!event.dataTransfer) return;
			if (event.dataTransfer.types.includes('application/x-webtop-save')) {
				event.dataTransfer.dropEffect = 'none';
				return;
			}
			// The editor's own drag (a block by its handle, a selection, a
			// draggable node): ProseMirror handles the drop, so the effect must
			// stay allowed here or the browser never delivers it.
			if (this.activeEditor()?.view.dragging) {
				event.dataTransfer.dropEffect = 'move';
				return;
			}
			const isFileDrop = event.dataTransfer.types.includes('Files')
				|| event.dataTransfer.types.includes('application/x-webtop-file')
				|| event.dataTransfer.types.includes('application/x-webtop-files');
			event.dataTransfer.dropEffect = isFileDrop ? 'copy' : 'none';
		},
		async onCenterPaneDrop(event: DragEvent) {
			// A drop on a conversation block is the block's: on its heading it
			// picks the conversation, on the messages it goes into a message
			// (see chat-view.ts and wt-chat-thread). Both handle the event
			// themselves, and this runs first, in the capture phase.
			if ((event.target as HTMLElement | null)?.closest?.('[data-chat-view]')) return;
			const types = event.dataTransfer?.types ?? [];
			if (types.includes('application/x-webtop-save')) {
				event.preventDefault();
				event.stopPropagation();
				return;
			}
			const isFileDrop = types.includes('Files')
				|| types.includes('application/x-webtop-file')
				|| types.includes('application/x-webtop-files');
			if (!isFileDrop) return;
			event.preventDefault();
			event.stopPropagation();
			await this.handleDropEvent(event);
		},
		onForbiddenDragOver(event: DragEvent) {
			if (event.dataTransfer) event.dataTransfer.dropEffect = 'none';
		},
		async handleDropEvent(event: DragEvent) {
			const vm = this;
			const dt = event.dataTransfer;

			// Internal Content Browser drag — one or more repository nodes. Image
			// nodes are placed into the document at the drop point (referencing the
			// node's URL); everything else keeps the "open in a new tab" behaviour.
			let items: any[] = [];
			const multi = dt?.getData('application/x-webtop-files');
			const single = dt?.getData('application/x-webtop-file');
			if (multi) {
				try { const arr = JSON.parse(multi); if (Array.isArray(arr)) items = arr; }
				catch (e) { console.error('Failed to parse webtop files data:', e); }
			} else if (single) {
				try { const o = JSON.parse(single); if (o) items = [o]; }
				catch (e) { console.error('Failed to parse webtop file data:', e); }
			}
			if (items.length > 0) {
				// A drop onto a dataset block hands the block the dropped folder
				// (the block links to it) instead of opening anything.
				const block = (event.target as HTMLElement | null)?.closest?.('[data-dataset-view]') as any;
				if (block && typeof block[DATASET_DROP_HANDLER] === 'function' && block[DATASET_DROP_HANDLER](items)) {
					return;
				}
				// A drop onto an extension block is offered to the block first.
				const extension = (event.target as HTMLElement | null)?.closest?.('[data-extension-block]') as any;
				if (extension && typeof extension[EXTENSION_DROP_HANDLER] === 'function' && extension[EXTENSION_DROP_HANDLER](items)) {
					return;
				}
				const isImg = (it: any) => it && !it.isCollection && isImageFile(it.mimeType, it.name);
				const images = items.filter(isImg);
				if (images.length > 0) await vm.insertImagesAtDrop(images, event);
				for (const it of items) {
					// A file of the repository or of cloud storage opens in its own tab.
					const ref = isImg(it) ? null : fileRefOfDragItem(it);
					if (!ref) continue;
					await vm.loadFile(it.path, ref);
					// The shell records the files it opens; a dropped one it does not see.
					vm.instance.api.history?.recordOpened({ location: it.path, name: ref.name, mimeType: ref.mimeType });
				}
				return;
			}

			const files = dt?.files;
			if (files && files.length > 0) {
				const file = files[0];
				try {
					const raw = await file.text();
					const mimeType = file.type || 'text/html';
					const format = detectFormat(mimeType, file.name);
					if (vm.currentFileIndex >= 0) vm.saveCurrentFileState();
					const newFile: MemoFile = {
						id: vm.generateFileID(),
						kind: 'repository',
						readOnly: false,
						path: '',
						name: file.name,
						mimeType,
						format,
						originalContent: raw,
						isModified: false,
						isVersionable: false,
						isCheckedOut: false,
						baseVersionName: '',
						encoding: 'UTF-8',
						downloadUrl: '',
						uuid: '',
						modified: '',
						inspectorItem: null,
					};
					vm.files.push(newFile);
					vm.ensureEditor(newFile, parseContent(format, raw));
					// Reconcile originalContent with the editor's normalized output so
					// the freshly opened tab is not immediately flagged as modified.
					const ed = editors.get(newFile.id)!;
					newFile.originalContent = vm.serializeEditor(ed, format);
					vm.currentFileIndex = vm.files.length - 1;
					vm.restoreFileState(vm.currentFileIndex);
					if (vm.instance) vm.instance.windowTitle = file.name;
				} catch (e) {
					console.error('Failed to load local file:', file.name, e);
				}
			}
		},
		// Insert dragged Content Browser images into the active document at the
		// drop point. Each image references the source node's URL (downloadURL
		// from the drag payload, or the node's downloadUrl as a fallback) so the
		// memo stays lightweight and the image remains a repository-managed asset.
		async insertImagesAtDrop(images: any[], event: DragEvent) {
			const vm = this;
			const ed = vm.activeEditor();
			if (!ed) return;
			const nodes: any[] = [];
			for (const it of images) {
				let src: string = it.downloadURL || '';
				if (!src && it.path) {
					try {
						const node = await vm.instance?.api?.content?.getNode(it.path);
						src = node?.downloadUrl || '';
					} catch { /* ignore */ }
				}
				if (!src) continue;
				nodes.push({ type: 'image', attrs: { src, alt: it.name || null } });
			}
			if (!nodes.length) return;
			// Place at the drop point when it resolves to a document position;
			// otherwise fall back to the current caret.
			const at = ed.view.posAtCoords({ left: event.clientX, top: event.clientY })?.pos;
			let chain = ed.chain().focus();
			if (at != null) chain = chain.setTextSelection(at);
			chain.insertContent(nodes).run();
		},
		// ---- Loading ----
		// `path` is a repository path or a cloud:// location; `ref` names a file
		// the sender already knows (a cloud file from the Content Browser, a mail
		// attachment at a URL, which has no path and is not restored). Everything
		// goes through a file handle (lib/file-handle.ts).
		async loadFile(path: string, ref?: FileRef | null) {
			const vm = this;
			if (path) {
				const existingIndex = vm.files.findIndex((f) => f.path === path);
				if (existingIndex >= 0) { vm.selectTab(existingIndex); return; }
			}

			vm.currentFile.isLoading = true;
			vm.errorMessage = '';
			try {
				const handle = await openFileHandle(vm.instance.api, { path, file: ref });
				const node: Node | null = handle.node;

				if (vm.currentFileIndex >= 0) vm.saveCurrentFileState();

				let raw = '';
				if (handle.downloadURL) {
					const response = await handle.read();
					if (!response.ok) throw new Error(vm.t('app.memo.error.fetchFailed', { status: response.statusText }, `Failed to fetch: ${response.statusText}`));
					raw = await response.text();
				}

				const mimeType = handle.mimeType || MEMO_MIME;
				const format = detectFormat(mimeType, handle.name);

				const newFile: MemoFile = {
					id: vm.generateFileID(),
					kind: handle.kind,
					readOnly: handle.readOnly,
					path: handle.location || '',
					name: handle.name,
					mimeType,
					format,
					originalContent: raw,
					isModified: false,
					isVersionable: node?.isVersionable || false,
					isCheckedOut: node?.isCheckedOut || false,
					baseVersionName: node?.baseVersionName || '',
					encoding: node?.encoding || 'UTF-8',
					downloadUrl: handle.downloadURL,
					uuid: node?.uuid || '',
					modified: handle.modified || '',
					inspectorItem: handle.inspectorTarget(),
				};

				fileHandles.set(newFile.id, handle);
				vm.files.push(newFile);
				vm.ensureEditor(newFile, parseContent(format, raw));
				// Normalize originalContent against the parsed/reserialized output so
				// round-trip whitespace differences don't mark a pristine tab dirty.
				const ed = editors.get(newFile.id)!;
				newFile.originalContent = vm.serializeEditor(ed, format);

				vm.currentFileIndex = vm.files.length - 1;
				vm.restoreFileState(vm.currentFileIndex);
				if (vm.instance) vm.instance.windowTitle = vm.windowTitleFor(newFile);
			} catch (error: any) {
				vm.errorMessage = error?.message || String(error) || vm.t('app.memo.error.loadFile', undefined, 'Failed to load memo');
			} finally {
				vm.currentFile.isLoading = false;
			}
		},
		// The window's title: the memo's name, marked when it cannot be written.
		windowTitleFor(file: { name: string; readOnly?: boolean }): string {
			return file.readOnly ? `${file.name} — ${this.t('app.memo.readOnly', undefined, 'Read-only')}` : file.name;
		},
		// ---- Saving ----
		async saveFile() {
			const vm = this;
			if (!vm.currentFile.path || vm.isSaving || vm.currentFile.readOnly) return;
			if (vm.currentFile.kind === 'cloud') {
				await vm.saveCloudFile();
				return;
			}
			vm.errorMessage = '';
			try {
				const contentService = vm.instance.api.content;

				if (vm.currentFile.isVersionable && !vm.currentFile.isCheckedOut) {
					const result = await vm.showCheckoutDialog();
					if (!result.checkout) return;
					await contentService.checkout(vm.currentFile.path);
					vm.currentFile.isCheckedOut = true;
					vm.checkinAfterSave = result.checkinAfterSave;
				}

				vm.isSaving = true;

				const content = vm.serializeActive();

				const pathParts = vm.currentFile.path.split('/');
				const fileName = pathParts.pop() as string;
				const parentPath = pathParts.join('/') || '/';

				const uploadInfo = await contentService.initiateMultipartUpload();
				const uploadId = uploadInfo.uploadId;
				try {
					await contentService.appendMultipartUploadData(uploadId, content);
					await contentService.completeMultipartUpload(
						uploadId, parentPath, fileName, vm.currentFile.mimeType, true,
					);

					vm.currentFile.originalContent = content;
					vm.currentFile.isModified = false;
					if (vm.currentFileIndex >= 0 && vm.currentFileIndex < vm.files.length) {
						vm.files[vm.currentFileIndex].isModified = false;
						vm.files[vm.currentFileIndex].originalContent = content;
					}

					if (vm.checkinAfterSave && vm.currentFile.isVersionable && vm.currentFile.isCheckedOut) {
						await contentService.checkin(vm.currentFile.path);
						vm.currentFile.isCheckedOut = false;
						vm.checkinAfterSave = false;
						const node = await contentService.getNode(vm.currentFile.path);
						if (node) vm.currentFile.baseVersionName = node.baseVersionName || '';
					} else if (vm.currentFile.isVersionable && vm.currentFile.isCheckedOut) {
						vm.showCheckinDialog();
					}
				} catch (error) {
					try { await contentService.abortMultipartUpload(uploadId); } catch { /* ignore */ }
					throw error;
				}
			} catch (error: any) {
				vm.errorMessage = error?.message || String(error) || vm.t('app.memo.error.saveFile', undefined, 'Failed to save memo');
			} finally {
				vm.isSaving = false;
			}
		},
		// A cloud file: PUT through its handle, conditioned on the etag it was
		// read with. Changed elsewhere meanwhile (412), it is not overwritten:
		// the user is told and offered "Save As".
		async saveCloudFile() {
			const vm = this;
			const file = vm.files[vm.currentFileIndex] as MemoFile | undefined;
			const handle = file ? fileHandles.get(file.id) : null;
			if (!file || !handle) return;
			vm.errorMessage = '';
			vm.isSaving = true;
			const content = vm.serializeActive();
			try {
				const saved = await handle.write(content, vm.currentFile.mimeType);
				fileHandles.set(file.id, saved);
				file.downloadUrl = saved.downloadURL;
				file.modified = saved.modified || '';
				file.inspectorItem = saved.inspectorTarget();
				file.originalContent = content;
				file.isModified = false;
				vm.currentFile.downloadUrl = saved.downloadURL;
				vm.currentFile.originalContent = content;
				vm.currentFile.isModified = false;
			} catch (error: any) {
				if (error instanceof FileConflictError) {
					vm.errorMessage = vm.t('app.memo.error.conflict', undefined, 'The memo was changed elsewhere. Save it under another name.');
					vm.openSaveAsDialog();
				} else {
					vm.errorMessage = error?.message || String(error) || vm.t('app.memo.error.saveFile', undefined, 'Failed to save memo');
				}
			} finally {
				vm.isSaving = false;
			}
		},
		// ---- Save As (<wt-save-as>: a chip dragged to the Content Browser or the Desktop) ----
		openSaveAsDialog() {
			this.saveAsDialog.fileName = this.currentFile.name || `untitled.${MEMO_EXTENSION}`;
			this.saveAsDialog.format = this.currentFile.format === 'html' ? 'html' : 'memo';
			this.saveAsDialog.visible = true;
		},
		closeSaveAsDialog() { this.saveAsDialog.visible = false; },
		// The chip has been written. A memo or an HTML file — in the repository
		// or in cloud storage — becomes the open file: the title, the tab and the
		// next Save are its, and a read-only file (a mail attachment) can be
		// written from here on. A copy in another form (plain text, which drops
		// the formatting; a Google document, which is a conversion) leaves the
		// open file as it is, and the dialog says the copy was saved.
		onSaveAsSaved(detail: SaveAsSaved) {
			const vm = this;
			if (detail.format !== 'memo' && detail.format !== 'html') return;
			const index = vm.currentFileIndex;
			const f = index >= 0 && index < vm.files.length ? vm.files[index] as MemoFile : null;
			if (!f) return;
			detail.adopted = true;
			unwatchActiveNode();
			const kind: FileHandleKind = detail.cloud ? 'cloud' : 'repository';
			const format = detectFormat(detail.mimeType, detail.name);
			const content = vm.serializeActive();
			for (const x of [vm.currentFile, f]) {
				x.kind = kind;
				x.readOnly = false;
				x.path = detail.path;
				x.name = detail.name;
				x.mimeType = detail.mimeType;
				x.format = format;
				x.isModified = false;
				x.originalContent = content;
				x.isVersionable = false;
				x.isCheckedOut = false;
				x.baseVersionName = '';
				x.uuid = '';
			}
			if (vm.instance) vm.instance.windowTitle = vm.windowTitleFor(f);
			if (detail.cloud) {
				const c = detail.cloud;
				const handle = cloudFileHandle(vm.instance.api, {
					provider: c.provider, driveId: c.driveId, id: c.id, name: detail.name, mimeType: detail.mimeType,
					size: null, folder: false, webUrl: c.webUrl ?? null, modified: null, created: null, nativeType: null,
					parentId: null, etag: c.etag ?? null, owner: null, shared: false, hasThumbnail: false, path: null,
					contentUrl: c.contentUrl || '',
				});
				fileHandles.set(f.id, handle);
				f.downloadUrl = handle.downloadURL;
				f.modified = '';
				f.inspectorItem = handle.inspectorTarget();
				vm.currentFile.downloadUrl = handle.downloadURL;
				return;
			}
			vm.watchActiveFileNode();
			vm.refreshActiveFileMetadata(detail.path);
		},
		// ---- Printing ----
		// Prints the active memo: the browser's print dialog over this iframe's
		// document, where the print stylesheet (style.css, @media print) keeps
		// only the document itself on the page. Choosing "Save as PDF" there
		// writes the memo as a PDF, named after the memo since the document
		// title carries the memo's name for the duration.
		async printMemo() {
			const vm = this;
			const ed = vm.activeEditor();
			if (!ed) return;
			// The bar of an edited block is left off the page, but its form would
			// be printed: end the editing, so the page shows the blocks as they
			// stand.
			finishEditingOutside(null);
			vm.deactivateDatasetPane();
			try { ed.commands.blur(); } catch { /* ignore */ }
			vm.preparePrint();
			// The dataset charts follow the theme switch through a
			// MutationObserver, which runs only once this call stack unwinds;
			// window.print() takes its snapshot synchronously, so give them a
			// task to redraw in the light colours first.
			await new Promise<void>((resolve) => setTimeout(resolve, 0));
			try { window.print(); } catch (e) { console.warn('[Memo] print failed:', e); }
		},
		// For the duration of the print dialog the document carries the memo's
		// name as its title (the header line and the PDF file name) and the
		// light theme: paper is white, and the dataset charts redraw on the
		// theme switch (see the theme observer in dataset-view.ts). afterprint
		// restores both.
		preparePrint() {
			const vm = this;
			if (printRestore) return;
			const root = document.documentElement;
			printRestore = { title: document.title, theme: root.dataset.theme };
			const extension = new RegExp('\\.' + MEMO_EXTENSION + '$', 'i');
			const base = (vm.currentFile.name || '').replace(extension, '');
			if (base) document.title = base;
			root.dataset.theme = 'light';
		},
		attachPrintHandlers() {
			const vm = this;
			// A print not started by printMemo (the browser's own menu) still
			// gets the title and the theme; the charts may keep the screen
			// colours, since nothing runs between this event and the snapshot.
			window.addEventListener('beforeprint', () => vm.preparePrint());
			window.addEventListener('afterprint', () => {
				const saved = printRestore;
				if (!saved) return;
				printRestore = null;
				document.title = saved.title;
				const root = document.documentElement;
				if (saved.theme === undefined) delete root.dataset.theme;
				else root.dataset.theme = saved.theme;
			});
		},
		// ---- Undo / Redo ----
		undo() { this.activeEditor()?.chain().focus().undo().run(); },
		redo() { this.activeEditor()?.chain().focus().redo().run(); },
		dismissError() { this.errorMessage = ''; },
		// ---- Checkout / Checkin dialogs ----
		showCheckoutDialog(): Promise<{ checkout: boolean; checkinAfterSave: boolean }> {
			const vm = this;
			vm.checkoutDialog.visible = true;
			return new Promise((resolve) => { vm.checkoutDialog.resolve = resolve; });
		},
		onCheckoutDialogAction(action: 'checkout' | 'checkoutAndCheckin' | 'cancel') {
			const vm = this;
			if (vm.checkoutDialog.resolve) {
				if (action === 'checkout') vm.checkoutDialog.resolve({ checkout: true, checkinAfterSave: false });
				else if (action === 'checkoutAndCheckin') vm.checkoutDialog.resolve({ checkout: true, checkinAfterSave: true });
				else vm.checkoutDialog.resolve({ checkout: false, checkinAfterSave: false });
			}
			vm.checkoutDialog.visible = false;
			vm.checkoutDialog.resolve = null;
		},
		showCheckinDialog() { this.checkinDialog.visible = true; this.checkinDialog.isLoading = false; },
		closeCheckinDialog() { this.checkinDialog.visible = false; this.checkinDialog.isLoading = false; },
		async submitCheckin() {
			const vm = this;
			vm.checkinDialog.isLoading = true;
			try {
				const contentService = vm.instance.api.content;
				await contentService.checkin(vm.currentFile.path);
				vm.currentFile.isCheckedOut = false;
				const node = await contentService.getNode(vm.currentFile.path);
				if (node) vm.currentFile.baseVersionName = node.baseVersionName || '';
				vm.closeCheckinDialog();
			} catch (error: any) {
				vm.errorMessage = error?.message || String(error) || vm.t('app.memo.error.checkin', undefined, 'Failed to checkin');
				vm.closeCheckinDialog();
			}
		},
		async submitCheckpoint() {
			const vm = this;
			vm.checkinDialog.isLoading = true;
			try {
				const contentService = vm.instance.api.content;
				await contentService.checkpoint(vm.currentFile.path);
				const node = await contentService.getNode(vm.currentFile.path);
				if (node) vm.currentFile.baseVersionName = node.baseVersionName || '';
				vm.closeCheckinDialog();
			} catch (error: any) {
				vm.errorMessage = error?.message || String(error) || vm.t('app.memo.error.checkpoint', undefined, 'Failed to create checkpoint');
				vm.closeCheckinDialog();
			}
		},
		// ---- Close confirmation ----
		async confirmClose(): Promise<boolean> {
			const vm = this;
			if (vm.currentFileIndex >= 0) vm.saveCurrentFileState();
			const hasModified = vm.files.some((f) => f.isModified);
			if (!hasModified) return true;

			const result = await vm.showCloseConfirmDialog();
			if (result === 'cancel') return false;
			if (result === 'save') {
				for (let i = 0; i < vm.files.length; i++) {
					if (vm.files[i].isModified) {
						if (i !== vm.currentFileIndex) {
							vm.saveCurrentFileState();
							vm.currentFileIndex = i;
							vm.restoreFileState(i);
						}
						await vm.saveFile();
						if (vm.currentFile.isModified) return false;
					}
				}
			}
			return true;
		},
		showCloseConfirmDialog(): Promise<'save' | 'discard' | 'cancel'> {
			const vm = this;
			vm.closeConfirmDialog.visible = true;
			return new Promise((resolve) => { vm.closeConfirmDialog.resolve = resolve; });
		},
		onCloseConfirmDialogAction(action: 'save' | 'discard' | 'cancel') {
			const vm = this;
			if (vm.closeConfirmDialog.resolve) vm.closeConfirmDialog.resolve(action);
			vm.closeConfirmDialog.visible = false;
			vm.closeConfirmDialog.resolve = null;
		},
	},
};

// Mount immediately. The screen itself is behind the readiness gate
// (<template v-if="isReady"> in index.html), which appLaunch opens once the
// component templates are loaded — so mounting no longer has to wait on a
// fetch, and window.appLaunch is defined the moment the iframe finishes
// loading.
import { VDOM } from '@mintjamsinc/ichigojs';
VDOM.createApp(App).mount('#app');
