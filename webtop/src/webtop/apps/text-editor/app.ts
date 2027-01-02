import { initUi } from "../../ui/index.js";
import { ApplicationInstance } from "../../services/webtop-service.js";
import { openApp, revealInContentBrowser } from '../../lib/open-file.js';
import type { Node, Property } from "../../graphql/types.js";
import { BUILD_VERSION } from "../../utils/build-version.js";
import { nodeToInspectorTarget, type InspectorTarget } from "../../lib/inspector-target.js";
import { mimeTypeByName } from "../../lib/new-file-types.js";
import { createShellPopupAdapter } from "../../ui/shell-popup-adapter.js";
import { nameOfUrl, parseOpenPath } from "../../lib/open-request.js";
import {
	OpenActionHost, OpenActionError, openActionFileOfLocal, openActionFileOfRef,
	type OpenActionFile, type OpenActionGroup, type OpenActionLaunch, type OpenActionText,
} from "../../lib/open-actions.js";
import { saveAsLabels, saveAsFormatLabel, type SaveAsFormat, type SaveAsSaved } from "../../lib/save-as.js";
import { openFileHandle, cloudFileHandle, repositoryFileHandle, fileRefOfDragItem, FileConflictError, type FileHandle, type FileHandleKind, type FileRef } from "../../lib/file-handle.js";
import {
	createLocalizationSnapshot,
	refreshLocalization,
	handleLocalizationMessage,
	translate,
} from "../../composables/use-localization.js";

// Side-effect import: registers the <wt-inspector> custom element so the
// right-pane Inspector can be embedded for the active tab's file.
import "../../components/wt-inspector.js";

// CodeMirror imports
import { EditorState, Compartment } from "@codemirror/state";
import { EditorView, keymap, lineNumbers, highlightActiveLineGutter, highlightActiveLine, drawSelection } from "@codemirror/view";
import { defaultKeymap, history, historyKeymap, indentWithTab, undo, redo } from "@codemirror/commands";
import { syntaxHighlighting, HighlightStyle, bracketMatching, indentOnInput } from "@codemirror/language";
import { tags as t } from "@lezer/highlight";
import { search, findNext, findPrevious, replaceNext, replaceAll, setSearchQuery, SearchQuery } from "@codemirror/search";
import { autocompletion, completionKeymap, acceptCompletion } from "@codemirror/autocomplete";

// Language imports
import { javascript } from "@codemirror/lang-javascript";
import { json } from "@codemirror/lang-json";
import { html } from "@codemirror/lang-html";
import { css } from "@codemirror/lang-css";
import { xml } from "@codemirror/lang-xml";
import { markdown } from "@codemirror/lang-markdown";
import { python } from "@codemirror/lang-python";
import { java } from "@codemirror/lang-java";
import { yaml } from "@codemirror/lang-yaml";
import { sql } from "@codemirror/lang-sql";
import { php } from "@codemirror/lang-php";

// CodeMirror theme — colors come from CSS variables, so the editor follows
// the app's light/dark theme automatically (variables defined in style.css).
const cmTheme = EditorView.theme({
	"&": { backgroundColor: "var(--body-bg)", color: "var(--body-color)" },
	".cm-content": { caretColor: "var(--body-color)" },
	".cm-cursor, .cm-dropCursor": { borderLeftColor: "var(--body-color)" },
	".cm-scroller .cm-layer.cm-selectionLayer .cm-selectionBackground, ::selection": { backgroundColor: "var(--item-selected-bg)" },
	".cm-gutters": { backgroundColor: "var(--list-header-bg)", color: "var(--text-soft-color)", border: "none" },
	".cm-activeLineGutter": { backgroundColor: "var(--btn-icon-hover-bg)" },
	".cm-activeLine": { backgroundColor: "var(--btn-icon-hover-bg)" },
});

// Syntax highlight — color values are CSS variables, so the highlight
// follows the app's light/dark theme automatically.
const cmHighlight = HighlightStyle.define([
	{ tag: [t.keyword, t.controlKeyword, t.modifier, t.operatorKeyword, t.self], color: "var(--cm-keyword)" },
	{ tag: [t.string, t.special(t.string), t.regexp, t.attributeValue], color: "var(--cm-string)" },
	{ tag: [t.comment, t.lineComment, t.blockComment, t.docComment], color: "var(--cm-comment)", fontStyle: "italic" },
	{ tag: [t.number, t.bool, t.null, t.atom, t.literal], color: "var(--cm-number)" },
	{ tag: [t.function(t.variableName), t.function(t.propertyName), t.macroName, t.labelName], color: "var(--cm-function)" },
	{ tag: [t.className, t.typeName, t.namespace, t.definition(t.typeName)], color: "var(--cm-class)" },
	{ tag: [t.propertyName, t.attributeName], color: "var(--cm-property)" },
	{ tag: [t.tagName, t.angleBracket], color: "var(--cm-tag)" },
	{ tag: [t.operator, t.derefOperator, t.compareOperator, t.arithmeticOperator, t.logicOperator, t.bitwiseOperator, t.updateOperator], color: "var(--cm-operator)" },
	{ tag: [t.punctuation, t.bracket, t.brace, t.paren, t.separator], color: "var(--cm-punctuation)" },
	{ tag: [t.meta, t.processingInstruction, t.definition(t.variableName)], color: "var(--cm-meta)" },
	{ tag: t.heading, color: "var(--cm-keyword)", fontWeight: "bold" },
	{ tag: [t.link, t.url], color: "var(--cm-property)", textDecoration: "underline" },
	{ tag: t.emphasis, fontStyle: "italic" },
	{ tag: t.strong, fontWeight: "bold" },
	{ tag: t.strikethrough, textDecoration: "line-through" },
	{ tag: t.invalid, color: "var(--cm-invalid)" },
]);

// MIME / extension to language extension mapping
function getLanguageExtension(mimeType: string, fileName: string) {
	const extension = fileName.split('.').pop()?.toLowerCase() || '';

	const extensionMap: Record<string, () => any> = {
		'js': () => javascript(),
		'mjs': () => javascript(),
		'jsx': () => javascript({ jsx: true }),
		'ts': () => javascript({ typescript: true }),
		'tsx': () => javascript({ jsx: true, typescript: true }),
		'json': () => json(),
		'html': () => html(),
		'htm': () => html(),
		'css': () => css(),
		'xml': () => xml(),
		'svg': () => xml(),
		'md': () => markdown(),
		'markdown': () => markdown(),
		'py': () => python(),
		'java': () => java(),
		'groovy': () => java(),
		'yml': () => yaml(),
		'yaml': () => yaml(),
		'sql': () => sql(),
		'php': () => php(),
	};

	if (extensionMap[extension]) {
		return extensionMap[extension]();
	}

	const mimeMap: Record<string, () => any> = {
		'text/javascript': () => javascript(),
		'application/javascript': () => javascript(),
		'application/x-javascript': () => javascript(),
		'text/typescript': () => javascript({ typescript: true }),
		'application/json': () => json(),
		'text/html': () => html(),
		'text/css': () => css(),
		'application/xml': () => xml(),
		'text/xml': () => xml(),
		'text/markdown': () => markdown(),
		'text/x-markdown': () => markdown(),
		'text/x-python': () => python(),
		'application/x-python': () => python(),
		'text/x-java': () => java(),
		'application/x-groovy': () => java(),
		'application/x-gsp': () => html(),
		'application/yaml': () => yaml(),
		'application/x-yaml': () => yaml(),
		'text/yaml': () => yaml(),
		'application/sql': () => sql(),
		'text/x-sql': () => sql(),
		'text/x-php': () => php(),
		'application/x-php': () => php(),
	};

	if (mimeMap[mimeType]) {
		return mimeMap[mimeType]();
	}

	return [];
}

interface CurrentFile {
	// Where the file lies (lib/file-handle.ts); a new or local file counts as 'repository' until it is saved.
	kind: FileHandleKind;
	// A URL file (a mail attachment) cannot be written: Save is off until "Save As" puts it somewhere.
	readOnly: boolean;
	path: string;
	name: string;
	mimeType: string;
	content: string;
	originalContent: string;
	isModified: boolean;
	isLoading: boolean;
	encoding: string;
	downloadUrl: string;
	isVersionable: boolean;
	isCheckedOut: boolean;
	baseVersionName: string;
	uuid: string;
	hasWebTemplate: boolean;
	scriptable: boolean;
}

interface TextFile {
	id: string;
	kind: FileHandleKind;
	readOnly: boolean;
	// Repository path or cloud:// location; '' for a new, local or URL file.
	path: string;
	name: string;
	mimeType: string;
	originalContent: string;
	isModified: boolean;
	isVersionable: boolean;
	isCheckedOut: boolean;
	baseVersionName: string;
	encoding: string;
	downloadUrl: string;
	uuid: string;
	hasWebTemplate: boolean;
	scriptable: boolean;
	// Raw jcr:lastModified of the backing node as last seen by this tab
	// (ISO string, '' when unknown). Compared against incoming node events
	// to detect out-of-band changes to the stored content.
	modified: string;
	// Object handed to <wt-inspector> as its target. Null for unsaved tabs
	// (new file / dropped local file) that have no backing node yet.
	inspectorItem: InspectorTarget | null;
}

// MIME type → preview extension hint. Used to seed the extension input on the
// templated preview header. Fallback is 'html'.
const MIME_TO_EXTENSION: Record<string, string> = {
	'text/html': 'html',
	'application/xhtml+xml': 'html',
	'text/css': 'css',
	'text/javascript': 'js',
	'application/javascript': 'js',
	'application/json': 'json',
	'text/csv': 'csv',
	'text/tab-separated-values': 'tsv',
	'text/plain': 'txt',
	'application/xml': 'xml',
	'text/xml': 'xml',
	'application/rss+xml': 'rss',
	'application/atom+xml': 'atom',
	'application/yaml': 'yaml',
	'text/yaml': 'yaml',
	'text/markdown': 'md',
};

function guessExtensionFromMime(mimeType: string): string {
	if (!mimeType) return 'html';
	const ext = MIME_TO_EXTENSION[mimeType.toLowerCase()];
	return ext || 'html';
}

// Extension → MIME type, for "Save As" with a name whose extension differs
// from the open file's, where no app declares a type of that extension for
// "New File": the ones the preview knows. The open file's own type wins when
// the extension is its own.
const MIME_BY_EXTENSION: Record<string, string> = (() => {
	const map: Record<string, string> = {};
	for (const [mime, ext] of Object.entries(MIME_TO_EXTENSION)) map[ext] = mime;
	map.htm = 'text/html';
	map.markdown = 'text/markdown';
	map.yml = 'application/yaml';
	map.txt = 'text/plain';
	return map;
})();

function extensionOf(name: string): string {
	const m = /\.([^./]+)$/.exec(name || '');
	return m ? m[1].toLowerCase() : '';
}

/** The MIME type a file of this name is saved as, given the open file's name and type. */
function mimeTypeForName(name: string, currentName: string, currentMimeType: string): string {
	const ext = extensionOf(name);
	if (ext && ext === extensionOf(currentName) && currentMimeType) return currentMimeType;
	const declared = mimeTypeByName(name, null);
	if (declared !== 'application/octet-stream') return declared;
	if (ext && MIME_BY_EXTENSION[ext]) return MIME_BY_EXTENSION[ext];
	return currentMimeType || 'text/plain';
}

// Whether a node is a templated source — i.e. the CMS serves it as rendered
// output rather than raw bytes, so its preview must be server-rendered. The
// server resolves this from the file's own `web.template` property OR a folder
// `.web.yml` descriptor and reports the result via `node.webRender`; only the
// server can see a folder-descriptor binding, so prefer it. Fall back to the
// raw property for older servers that don't return `webRender`.
function nodeIsTemplated(node: Node | null | undefined): boolean {
	if (node?.webRender && typeof node.webRender.templated === 'boolean') {
		return node.webRender.templated;
	}
	return !!(node?.properties || []).find(
		(p: Property) => p && p.name === 'web.template',
	);
}

// EditorStates are kept outside of reactive data because ichigo.js wraps
// stored objects in deep Proxies, which breaks CodeMirror's identity-based
// facet/extension resolution (notably syntaxHighlighting). Indexed by
// TextFile.id so each tab keeps its own undo history and selection.
const editorStates = new Map<string, EditorState>();
// The file handle of each tab (lib/file-handle.ts), keyed by TextFile.id and
// kept outside reactive data: it holds services with private fields.
const fileHandles = new Map<string, FileHandle>();

// SSE subscription for the active tab's node. Kept in module scope (not in
// reactive data) for the same reason as the preview channels below: there is
// only ever one text-editor instance per iframe, and the unsubscribe handle
// carries privileged internals that must not be Proxy-wrapped. The editor
// watches whichever file is active so changes made through the Inspector
// (MIME type, encoding, lock/version) flow back into the editor's own state.
let activeNodeWatchUnsubscribe: (() => void) | null = null;

function unwatchActiveNode(): void {
	if (activeNodeWatchUnsubscribe) {
		try { activeNodeWatchUnsubscribe(); } catch { /* ignore */ }
		activeNodeWatchUnsubscribe = null;
	}
}

// Fetch and inject the wt-inspector <template> into <body> so the custom
// element can resolve `template: '#wt-inspector'` once it is mounted via the
// v-if guard. Mirrors content-browser's helper of the same name.
async function loadInspectorTemplate(): Promise<void> {
	const res = await fetch(`../../components/wt-inspector.html?v=${BUILD_VERSION}`);
	const html = await res.text();
	const doc = new DOMParser().parseFromString(html, 'text/html');
	for (const tmpl of Array.from(doc.querySelectorAll('template'))) {
		document.body.appendChild(tmpl);
	}
}

// Companion Preview window — see apps/text-editor-preview. The text-editor
// keeps at most one preview window per editor instance; it follows whichever
// tab is currently active. previewKey is set to the editor's
// ApplicationInstance id so multiple text-editor windows can each have their
// own preview without crosstalk on the shared BroadcastChannel.
const PREVIEW_APP_ID = 'e7a6fc4b-41c4-4362-8358-58839be4dd96';
const PREVIEW_CHANNEL = 'webtop-text-preview';
const PREVIEW_PING_INTERVAL_MS = 2000;

// Native objects with privileged internal slots (BroadcastChannel, ...) must
// NOT be stored in ichigojs's reactive data(). Even $markRaw isn't enough:
// reads still pass through the parent data Proxy and `this` gets unbound
// from the underlying instance, throwing "Illegal invocation" the moment
// any native method runs. Keep these in module scope — there is only ever
// one text-editor instance per iframe.
let previewChannelRef: BroadcastChannel | null = null;
// Path that the companion preview window is currently pinned to. When the
// matching tab is closed, the editor notifies the preview so it can drop the
// pin and follow the new active tab.
let previewPinnedPath: string = '';

interface LaunchOptions {
	path?: string | null;
	mimeType?: string;
	paths?: string[];
	activeIndex?: number;
	// A cloud file or a URL file (a mail attachment), from the shell.
	file?: FileRef | null;
	// Files to open with another app's extension (lib/open-actions.ts).
	openAction?: OpenActionLaunch | null;
}

// What other apps do when a file is opened here (`extensions.text-editor` in
// their app.yml; lib/open-actions.ts). The host, the files in hand and the
// controller that stops a running extension stay outside the reactive data:
// an extension compares the files it was given by identity.
let openActionHost: OpenActionHost | null = null;
let openActionAbort: AbortController | null = null;
let openActionAnswer: ((answer: string | null) => void) | null = null;

/** A file dropped here, with the two ways to open it: as text, or by an extension. */
interface DroppedFile {
	offered: OpenActionFile;
	openAsText: () => Promise<void>;
}

interface OpenActionFailure {
	key: string;
	name: string;
	message: OpenActionText | null;
	detail: string;
}

// The dialog of an extension, from the question to the failures:
//   waiting  the extensions are being asked what they can do with the files
//   ask      the person chooses how to open them, or not to
//   run      they are being opened, one after another
//   ended    some could not be opened, or there is something to say of one that was
interface OpenActionState {
	phase: '' | 'waiting' | 'ask' | 'run' | 'ended';
	title: OpenActionText | null;
	fileNames: string[];
	message: OpenActionText | null;
	choiceLabel: OpenActionText | null;
	start: OpenActionText | null;
	// More than one extension takes the files: the choices name theirs.
	several: boolean;
	choices: { value: string; label: OpenActionText; title: OpenActionText }[];
	choice: string;
	fileName: string;
	index: number;
	total: number;
	progress: OpenActionText | null;
	ratio: number | null;
	failures: OpenActionFailure[];
	notes: OpenActionFailure[];
}

function createOpenActionState(): OpenActionState {
	return {
		phase: '', title: null, fileNames: [], message: null, choiceLabel: null, start: null,
		several: false, choices: [], choice: '', fileName: '', index: 0, total: 0,
		progress: null, ratio: null, failures: [], notes: [],
	};
}

// Non-reactive compartments for live reconfiguration (kept outside data() so
// ichigo.js does not Proxy-wrap them — Compartment relies on identity).
// languageCompartment swaps the per-file language; lineWrapCompartment toggles
// soft line wrapping vs. horizontal scrolling for the whole editor.
const languageCompartment = new Compartment();
const lineWrapCompartment = new Compartment();
// readOnlyCompartment locks the document of a read-only file (a mail
// attachment, a package's license text): it can be read, selected, copied and
// searched, but not changed. "Save As" lifts the lock for the copy.
const readOnlyCompartment = new Compartment();

// Resolve the line-wrap compartment's contents. When wrapping is on,
// EditorView.lineWrapping sets the scroller to wrap long lines at the right
// edge; when off, lines run past the edge and the scroller scrolls
// horizontally (CodeMirror's default).
function lineWrapExtension(wrap: boolean) {
	return wrap ? EditorView.lineWrapping : [];
}

function readOnlyExtension(readOnly: boolean) {
	return readOnly ? EditorState.readOnly.of(true) : [];
}

// Build the standard set of CodeMirror extensions used for every editor
// state. The built-in search panel is suppressed because search/replace UI
// lives in the left sidebar.
function buildEditorExtensions(updateListener: any, languageExt: any, lineWrap: boolean, readOnly = false) {
	return [
		lineNumbers(),
		highlightActiveLineGutter(),
		history(),
		drawSelection(),
		bracketMatching(),
		indentOnInput(),
		syntaxHighlighting(cmHighlight, { fallback: true }),
		highlightActiveLine(),
		search({ top: true, createPanel: () => ({ dom: document.createElement('div') }) }),
		autocompletion(),
		keymap.of([
			{ key: "Tab", run: acceptCompletion },
			indentWithTab,
			...defaultKeymap,
			...historyKeymap,
			...completionKeymap,
		]),
		cmTheme,
		languageCompartment.of(languageExt),
		lineWrapCompartment.of(lineWrapExtension(lineWrap)),
		readOnlyCompartment.of(readOnlyExtension(readOnly)),
		updateListener,
	];
}

export const App = {
	data() {
		return {
			// Readiness gate for the whole screen (see the <template v-if> in
			// index.html). Flipped by appLaunch() once the component templates
			// are present, so no component element is connected before its
			// <template> exists.
			isReady: false,
			instance: null as ApplicationInstance | null,
			files: [] as TextFile[],
			currentFileIndex: -1,
			currentFile: {
				kind: 'repository',
				readOnly: false,
				path: '',
				name: 'Untitled',
				mimeType: 'text/plain',
				content: '',
				originalContent: '',
				isModified: false,
				isLoading: false,
				encoding: 'UTF-8',
				downloadUrl: '',
				isVersionable: false,
				isCheckedOut: false,
				baseVersionName: '',
				uuid: '',
				hasWebTemplate: false,
				scriptable: false,
			} as CurrentFile,
			editor: null as EditorView | null,
			errorMessage: '',
			isSaving: false,
			cursorLine: 1,
			cursorColumn: 1,
			canUndo: false,
			canRedo: false,
			messageListener: null as ((e: MessageEvent) => void) | null,
			// Reactive Localization snapshot (effective locale + IANA time
			// zone). Handed to <wt-inspector> so its date displays repaint on
			// `localization-changed`. See `composables/use-localization.ts`.
			localization: createLocalizationSnapshot(),
			// Editor view options. lineWrap toggles between horizontal
			// scrolling (false, the default) and wrapping long lines at the
			// editor's right edge (true). Persisted per user.
			lineWrap: false,
			// Pane visibility
			sidebarPanelVisible: true,
			sidebarPanelWidth: 260,
			// Right pane: Inspector (wt-inspector). Layout (visibility/width)
			// is the host's responsibility; the component owns everything
			// inside. The API surface is built once (marked raw) in appLaunch.
			detailPanelVisible: false,
			detailPanelWidth: 280,
			detailPanelMinWidth: 200,
			detailPanelMaxWidth: 500,
			inspectorApi: null as any,
			// Mirrors whether the Inspector currently has an overlay open, so
			// the editor can suppress its own global keyboard shortcuts
			// (Ctrl+S / Ctrl+F) while the user edits inside the panel.
			inspectorOverlayOpen: false,
			// Companion preview window — open/ready state and last-used
			// extension hint per tab so re-opening reuses prior input.
			previewOpen: false,
			previewReady: false,
			previewPingTimer: null as number | null,
			previewExtensionByTab: {} as Record<string, string>,
			// Server-resolved site document root (e.g. '/content/public') per tab,
			// from node.webRender.documentRoot. Forwarded in preview-state so the
			// preview can rewrite site-root-absolute asset URLs to the preview mount.
			documentRootByTab: {} as Record<string, string>,
			// Search/replace state (lives in the sidebar)
			searchTerm: '',
			replaceTerm: '',
			searchCaseSensitive: false,
			searchWholeWord: false,
			searchRegex: false,
			searchNotFound: false,
			// Resize state
			// True while the sidebar wt-splitter drag is in progress
			// (drives #app.is-resizing).
			sidebarResizing: false,
			// Bumped (after the pane is in the DOM) to focus wt-find-replace's
			// find input — Ctrl+F.
			searchFocusSeq: 0,
			// Checkout dialog state
			checkoutDialog: {
				visible: false,
				resolve: null as null | ((result: { checkout: boolean; checkinAfterSave: boolean }) => void),
			},
			checkinAfterSave: false,
			checkinDialog: {
				visible: false,
				isLoading: false,
			},
			closeConfirmDialog: {
				visible: false,
				resolve: null as null | ((result: 'save' | 'discard' | 'cancel') => void),
			},
			// "Save As": the dialog is <wt-save-as>.
			saveAsDialog: {
				visible: false,
				fileName: '',
			},
			openAction: createOpenActionState(),
		};
	},
	computed: {
		saveAsLabels(): Record<string, string> {
			return saveAsLabels((id, params, fallback) => this.t(id, params, fallback));
		},
		// What "Save As" can write: the text as named (the type follows the
		// extension typed), or a Google document made from it by Drive, which
		// only Google Drive takes.
		saveAsFormats(): SaveAsFormat[] {
			const vm = this;
			const t = (id: string, params?: Record<string, any>, fallback?: string) => vm.t(id, params, fallback);
			const produce = () => vm.currentFile.content;
			return [
				{ id: 'asNamed', label: saveAsFormatLabel(t, 'asNamed'), extension: '', mimeType: vm.currentFile.mimeType || 'text/plain',
					mimeTypeOf: (name: string) => mimeTypeForName(name, vm.currentFile.name, vm.currentFile.mimeType), produce },
				{ id: 'gdoc', label: saveAsFormatLabel(t, 'googleDocument'), extension: '', mimeType: vm.isHtml ? 'text/html' : 'text/plain',
					convert: 'google-document', targets: ['cloud:google'], produce },
			];
		},
		// The ways to open the files in hand, for the select of the question.
		openActionItems(): { value: string; label: string }[] {
			const vm = this;
			return vm.openAction.choices.map((c: OpenActionState['choices'][number]) => {
				const label = vm.openActionText(c.label);
				const title = vm.openActionText(c.title);
				return { value: c.value, label: vm.openAction.several && title !== label ? `${title}: ${label}` : label };
			});
		},
		openActionDialogOpen(): boolean {
			const phase = this.openAction.phase;
			return phase === 'ask' || phase === 'run' || phase === 'ended';
		},
		// The question: the extension's own, or ours when more than one could open the files.
		openActionQuestion(): string {
			const o = this.openAction;
			if (o.message) return this.openActionText(o.message);
			return o.choices.length > 1 ? this.t('app.text-editor.openAction.choose', undefined, 'Choose how to open them.') : '';
		},
		// Items for the wt-file-tabs strip.
		fileTabItems(): { key: string; label: string; modified: boolean; title: string }[] {
			return (this.files as TextFile[]).map((f: TextFile) => ({
				key: f.id, label: f.name, modified: f.isModified, title: f.path || f.name,
			}));
		},

		// I18n labels for wt-find-replace (computed so they re-resolve on
		// locale change).
		findReplaceLabels(): Record<string, string> {
			return {
				find: this.t('app.text-editor.find.find', undefined, 'Find'),
				replace: this.t('app.text-editor.find.replace', undefined, 'Replace'),
				findPlaceholder: this.t('app.text-editor.find.findPlaceholder', undefined, 'Find...'),
				replacePlaceholder: this.t('app.text-editor.find.replacePlaceholder', undefined, 'Replace...'),
				replaceAll: this.t('app.text-editor.find.replaceAll', undefined, 'All'),
				clear: this.t('app.text-editor.find.clear', undefined, 'Clear'),
				matchCase: this.t('app.text-editor.find.matchCase', undefined, 'Match case'),
				wholeWord: this.t('app.text-editor.find.wholeWord', undefined, 'Whole word'),
				regex: this.t('app.text-editor.find.regex', undefined, 'Regex'),
				previous: this.t('app.text-editor.find.previous', undefined, 'Previous (Shift+Enter)'),
				next: this.t('app.text-editor.find.next', undefined, 'Next (Enter)'),
			};
		},

		isMarkdown(): boolean {
			const name = this.currentFile.name || '';
			const ext = name.split('.').pop()?.toLowerCase() || '';
			const mimeType = this.currentFile.mimeType || '';
			return ext === 'md' || ext === 'markdown' ||
				mimeType === 'text/markdown' ||
				mimeType === 'text/x-markdown';
		},
		isHtml(): boolean {
			const name = this.currentFile.name || '';
			const ext = name.split('.').pop()?.toLowerCase() || '';
			const mimeType = this.currentFile.mimeType || '';
			return ext === 'html' || ext === 'htm' ||
				mimeType === 'text/html' ||
				mimeType === 'application/xhtml+xml' ||
				mimeType === 'application/x-gsp';
		},
		isTemplated(): boolean {
			return !!this.currentFile.hasWebTemplate;
		},
		// True when the server evaluates this file through a script engine
		// (e.g. .gsp). Such files must be previewed via server-side rendering,
		// not by displaying their raw source.
		isScriptable(): boolean {
			return !!this.currentFile.scriptable;
		},
		// Subtitle pushed to the shell for the Dock hover preview.
		// Recomputed when the active file (or its name) changes; the
		// watcher below forwards updates via instance.setDisplayInfo().
		dockSubtitle(): string {
			const f = (this as any).files[(this as any).currentFileIndex];
			return f?.name || '';
		},
		// Target handed to <wt-inspector>: the active tab's backing node.
		// Null for unsaved tabs (new / dropped local file) — the Inspector
		// shows its "select an item" empty state for those.
		inspectorTarget(): InspectorTarget | null {
			const f = (this as any).files[(this as any).currentFileIndex];
			return f?.inspectorItem ?? null;
		},
		// Display options handed to <wt-inspector>. The file is already open
		// in the editor, so the Inspector's "Open File" action is redundant —
		// hide it. hasUnsavedChanges mirrors the active tab's dirty flag so
		// the Inspector warns before destructive actions (version restore,
		// cancel checkout) that the unsaved edits will be discarded.
		inspectorOptions(): Record<string, any> {
			return {
				showOpenItem: false,
				hasUnsavedChanges: !!(this as any).currentFile.isModified,
			};
		},
	},
	watch: {
		dockSubtitle(val: string) {
			(this as any).instance?.setDisplayInfo({ subtitle: val });
		},
	},
	methods: {
		// Reactive i18n lookup. Reads the localization snapshot so every binding
		// repaints when the user switches language in Preferences or an i18n
		// bundle is hot-reloaded. See composables/use-localization.ts.
		t(messageId: string, params?: Record<string, any>, fallback?: string): string {
			return translate(this.localization, this.instance, messageId, params, fallback);
		},
		// What an extension says, in the language of the moment: its messages are
		// looked up in its own app, and again when the language changes.
		openActionText(text: OpenActionText | null): string {
			if (!text) return '';
			if (!text.id) return text.literal;
			return translate(this.localization, this.instance, text.id, text.params || undefined, text.literal, text.app);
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
				// Re-snapshot the effective locale / time zone so the embedded
				// Inspector's date displays repaint when the user edits the
				// Preferences > Localization settings.
				if (handleLocalizationMessage(type, vm.localization, vm.instance)) {
					return;
				}
			};
			window.addEventListener('message', vm.messageListener);

			// The window is closed while an extension works: it is told to stop.
			// Closing takes the frame away without unmounting the app.
			window.addEventListener('pagehide', () => { openActionAbort?.abort(); });

			document.addEventListener('keydown', (e: KeyboardEvent) => {
				// While an Inspector overlay is up (property/ACL editor, version
				// history) the user is editing inside the panel — let it own the
				// keyboard and skip the editor's global shortcuts.
				if (vm.inspectorOverlayOpen) return;
				// Nor do they act behind the dialog of an extension.
				if (vm.openAction.phase) return;
				if ((e.ctrlKey || e.metaKey) && e.key === 's') {
					e.preventDefault();
					if (vm.currentFile.isModified && !vm.isSaving && !vm.currentFile.readOnly) {
						vm.saveFile();
					}
				} else if ((e.ctrlKey || e.metaKey) && (e.key === 'f' || e.key === 'F') && !e.shiftKey && !e.altKey) {
					e.preventDefault();
					vm.openFindPanel();
				} else if ((e.ctrlKey || e.metaKey) && (e.key === 'i' || e.key === 'I')) {
					e.preventDefault();
					vm.toggleDetailPanel();
				}
			});

			window.appLaunch = async (instance: ApplicationInstance, options?: LaunchOptions) => {
				vm.instance = vm.$markRaw(instance);
				// Build the <wt-inspector> api surface once, marked raw so the
				// reactive system never Proxy-wraps it. content/eventHub/popup all
				// carry private fields (#client, etc.) that throw "Cannot read
				// private member" when invoked through a Proxy.
				vm.inspectorApi = vm.$markRaw({
					content: instance.api.content,
					eventHub: instance.api.eventHub,
					popup: instance.popup,
				});
				instance.appState = () => {
					const paths = vm.files.map((f: TextFile) => f.path).filter((p: string) => !!p);
					if (paths.length === 0) return {};
					return { paths, activeIndex: vm.currentFileIndex };
				};
				instance.setDisplayInfo({ subtitle: vm.dockSubtitle });

				const theme = vm.instance.api.theme.currentTheme || 'light';
				document.documentElement.dataset.theme = theme;

				// snapshot the effective Localization preference
				refreshLocalization(vm.localization, vm.instance);

				// --- Readiness gate ---
				// Load every component template BEFORE the gated markup is
				// compiled, so each <wt-*> element finds its <template> on the
				// single connectedCallback it gets. The inspector template is
				// loaded here too: <wt-inspector> sits behind detailPanelVisible,
				// which loadDetailPanelState() below may set.
				try {
					await Promise.all([initUi({ popupAdapter: createShellPopupAdapter(instance) }), loadInspectorTemplate()]);
				} catch (e) {
					console.warn('[TextEditor] Failed to load component templates:', e);
				}

				// Opening the gate builds the screen. Wait for that DOM before
				// initEditor() looks for its container ($refs.editorContainer
				// lives inside the gate, and initEditor bails out silently when
				// it is missing).
				vm.isReady = true;
				await new Promise<void>((resolve) => vm.$nextTick(() => resolve()));

				await vm.loadDetailPanelState();
				await vm.loadLineWrapState();

				vm.initEditor();

				instance.setBeforeCloseCallback(async () => {
					const ok = await vm.confirmClose();
					if (ok && vm.previewOpen) {
						// Close the preview window now (before the editor
						// iframe is torn down) so the user doesn't see the
						// "Editor was closed" placeholder for several seconds.
						try {
							previewChannelRef?.postMessage({
								type: 'preview-close',
								previewKey: vm.getPreviewKey(),
							});
						} catch { /* ignore */ }
						vm.previewOpen = false;
						vm.previewReady = false;
					}
					return ok;
				}, { confirms: true });

				if (options?.openAction) {
					// Another app asks for an extension: the window is ready as
					// soon as it is drawn, and the work goes on in its dialog.
					const launch = options.openAction;
					vm.$nextTick(() => {
						instance.notifyLaunched();
						vm.openActionLaunched(launch);
					});
					return;
				}

				if (options?.paths && options.paths.length > 0) {
					for (const p of options.paths) {
						await vm.loadFile(p);
					}
					const idx = options.activeIndex != null ? Math.min(options.activeIndex, vm.files.length - 1) : vm.files.length - 1;
					vm.selectTab(idx);
				} else if (options?.path || options?.file) {
					await vm.loadFile(options.path || '', options.file);
					if (vm.files.length === 0) vm.newFile();
				} else {
					vm.newFile();
				}

				vm.$nextTick(() => {
					instance.notifyLaunched();
				});
			};
		},
		async onUnmount() {
			const vm = this;
			// Tell the preview window the editor is closing so it can show
			// the disconnected placeholder, then tear down the channel.
			if (vm.previewOpen) {
				try {
					previewChannelRef?.postMessage({
						type: 'preview-close',
						previewKey: vm.getPreviewKey(),
					});
				} catch { /* ignore */ }
			}
			vm.closePreviewChannel();
			unwatchActiveNode();
			if (vm.messageListener) {
				window.removeEventListener('message', vm.messageListener);
			}
			if (vm.editor) {
				vm.editor.destroy();
			}
			for (const f of vm.files) { editorStates.delete(f.id); fileHandles.delete(f.id); }
		},
		// ---- Window controls ----
		onMinimizeWindow() {
			this.instance?.minimize();
		},
		onToggleMaximizeWindow() {
			this.instance?.toggleMaximize();
		},
		onCloseWindow() {
			this.instance?.requestClose();
		},
		// ---- Pane toggles ----
		toggleSidebarPanel() {
			this.sidebarPanelVisible = !this.sidebarPanelVisible;
		},
		// ---- Line wrap (horizontal scroll vs. wrap at right edge) ----
		toggleLineWrap() {
			this.lineWrap = !this.lineWrap;
			this.applyLineWrap();
			this.persistLineWrapState();
		},
		// Reconfigure the live editor's wrap mode. The compartment is shared
		// across every tab's EditorState, so each saved state carries the wrap
		// value it was created with; restoring a tab reconfigures it back to the
		// current setting (see restoreFileState) to keep all tabs consistent.
		applyLineWrap() {
			const vm = this;
			if (!vm.editor) return;
			vm.editor.dispatch({
				effects: lineWrapCompartment.reconfigure(lineWrapExtension(vm.lineWrap)),
			});
		},
		async persistLineWrapState() {
			const vm = this;
			const db = vm.instance?.api?.db;
			const userID = vm.instance?.currentUser?.id || '*';
			if (!db) return;
			try {
				await db.setUserSetting(userID, 'text-editor', 'lineWrap', {
					enabled: vm.lineWrap,
				});
			} catch { /* ignore */ }
		},
		async loadLineWrapState() {
			const vm = this;
			const db = vm.instance?.api?.db;
			const userID = vm.instance?.currentUser?.id || '*';
			if (!db) return;
			try {
				const state = await db.getUserSetting(userID, 'text-editor', 'lineWrap');
				if (state) {
					vm.lineWrap = state.enabled ?? false;
				}
			} catch { /* ignore */ }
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
				await db.setUserSetting(userID, 'text-editor', 'detailPanel', {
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
				const state = await db.getUserSetting(userID, 'text-editor', 'detailPanel');
				if (state) {
					vm.detailPanelVisible = state.visible ?? false;
					vm.detailPanelWidth = state.width ?? 280;
				}
			} catch { /* ignore */ }
		},
		// wt-inspector event handlers. "Open File" is hidden via inspectorOptions
		// (the file is already open here), and navigation has no in-editor list,
		// so only reveal + overlay-changed are wired.
		onInspectorOverlayChanged(open: boolean) {
			this.inspectorOverlayOpen = !!open;
		},
		// "Open Containing Folder": launch a fresh Content Browser at the file's
		// parent folder. (Content Browser navigates its own list instead; that
		// behavior lives in its own host handler.)
		onInspectorRevealItem(target: any) {
			const path = target?.path;
			if (!path) return;
			revealInContentBrowser(path);
		},
		// Re-point the active-tab node watch and refresh editor metadata when the
		// Inspector (or another client) changes the backing node.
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
		// Pull the latest node metadata for the given path into its tab. Keeps the
		// editor in sync with Inspector-driven changes (MIME type drives syntax
		// highlighting; encoding/version/lock drive the status bar and save flow).
		// Also rebuilds the Inspector target so the panel reloads.
		async refreshActiveFileMetadata(path: string) {
			const vm = this;
			const idx = vm.files.findIndex((f: TextFile) => f.path === path);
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
			const prevMime = file.mimeType;
			// Detect an out-of-band change to the *stored content* (version
			// restore or cancel checkout from the Inspector or another client,
			// a save from another editor, ...) by comparing the modification
			// timestamps. Metadata-only edits don't move jcr:lastModified.
			const prevModified = file.modified || '';
			const nextModified = node.modified || '';
			const contentMayHaveChanged = !!prevModified && !!nextModified
				&& prevModified !== nextModified;
			const hasWebTemplate = nodeIsTemplated(node);
			file.mimeType = node.mimeType || 'text/plain';
			file.encoding = node.encoding || 'UTF-8';
			file.isVersionable = node.isVersionable || false;
			file.isCheckedOut = node.isCheckedOut || false;
			file.baseVersionName = node.baseVersionName || '';
			file.downloadUrl = node.downloadUrl || '';
			file.uuid = node.uuid || '';
			file.hasWebTemplate = hasWebTemplate;
			file.scriptable = node.scriptable || false;
			file.modified = nextModified;
			file.inspectorItem = nodeToInspectorTarget(node);
			fileHandles.set(file.id, repositoryFileHandle(vm.instance.api, node));
			if (idx === vm.currentFileIndex) {
				vm.currentFile.mimeType = file.mimeType;
				vm.currentFile.encoding = file.encoding;
				vm.currentFile.isVersionable = file.isVersionable;
				vm.currentFile.isCheckedOut = file.isCheckedOut;
				vm.currentFile.baseVersionName = file.baseVersionName;
				vm.currentFile.downloadUrl = file.downloadUrl;
				vm.currentFile.uuid = file.uuid;
				vm.currentFile.hasWebTemplate = file.hasWebTemplate;
				vm.currentFile.scriptable = file.scriptable;
				if (prevMime !== file.mimeType) {
					vm.applyLanguageForActiveFile();
				}
				// A node change here means the file's metadata was edited out of
				// band — typically via the Inspector (MIME type, web.template,
				// other properties), or by another client. The companion preview
				// renders from that metadata too: server-rendered (templated /
				// scriptable) output depends on the node's properties, and a
				// MIME/web.template flip switches the preview mode itself. The
				// content-edit path already refreshes the preview, but property
				// edits don't touch the document, so push the refreshed state
				// here so the preview reflects the change as well.
				if (vm.previewOpen && vm.previewReady) vm.sendPreviewState();
			}
			// Stored content changed server-side: pull it into the editor so
			// the tab tracks the node in real time. Never clobbers unsaved
			// edits (force=false skips dirty tabs) — destructive flows confirm
			// in the Inspector first and arrive via onInspectorContentReverted.
			if (contentMayHaveChanged) {
				vm.reloadFileContent(path, false);
			}
		},
		// Re-pull the stored content of the given path into its tab. When
		// `force` is false the reload is skipped while the tab has unsaved
		// edits so the user's work is never discarded silently; when true the
		// caller has already obtained the user's confirmation (Inspector
		// version restore / cancel checkout).
		async reloadFileContent(path: string, force: boolean) {
			const vm = this;
			const idx = vm.files.findIndex((f: TextFile) => f.path === path);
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
			// Re-resolve the tab: it may have moved or closed during the fetch.
			const liveIdx = vm.files.findIndex((f: TextFile) => f.path === path);
			if (liveIdx < 0) return;
			file = vm.files[liveIdx];
			if (!force && file.isModified) return;
			// Identical content (e.g. the SSE echo of our own save): no-op so
			// the cursor, selection and undo history stay untouched.
			if (text === file.originalContent && !file.isModified) return;
			file.originalContent = text;
			file.isModified = false;
			if (liveIdx === vm.currentFileIndex && vm.editor) {
				// Set originalContent before dispatching so the update listener
				// recomputes isModified as false and pushes the preview state.
				vm.currentFile.originalContent = text;
				vm.editor.dispatch({
					changes: { from: 0, to: vm.editor.state.doc.length, insert: text },
				});
			} else {
				// Background tab: rebuild its saved editor state. The undo
				// history is dropped deliberately — it no longer matches the
				// reverted content.
				const languageExt = getLanguageExtension(file.mimeType, file.name);
				editorStates.set(file.id, EditorState.create({
					doc: text,
					extensions: buildEditorExtensions(vm.createUpdateListener(), languageExt, vm.lineWrap, file.readOnly),
				}));
			}
		},
		// The Inspector reverted the node's stored content (version restore or
		// cancel checkout). The user already confirmed discarding any unsaved
		// edits there, so force-reload the editor content.
		onInspectorContentReverted(detail: any) {
			const path = detail?.target?.path;
			if (!path) return;
			this.reloadFileContent(path, true);
			// Pull the post-revert metadata (isCheckedOut, baseVersionName, …)
			// right away instead of waiting for the SSE node event.
			this.refreshActiveFileMetadata(path);
		},
		// Reconfigure CodeMirror's language for the active file (used when the
		// MIME type changes via the Inspector). The language compartment is
		// module-scoped so it can be reconfigured on the live editor state.
		applyLanguageForActiveFile() {
			const vm = this;
			if (!vm.editor) return;
			const languageExt = getLanguageExtension(vm.currentFile.mimeType, vm.currentFile.name);
			vm.editor.dispatch({
				effects: languageCompartment.reconfigure(languageExt),
			});
		},
		openFindPanel() {
			const vm = this;
			if (vm.editor) {
				const sel = vm.editor.state.selection.main;
				if (!sel.empty) {
					const selected = vm.editor.state.sliceDoc(sel.from, sel.to);
					if (selected && !selected.includes('\n')) {
						vm.searchTerm = selected;
						vm.searchNotFound = false;
						vm.applySearchQuery();
					}
				}
			}
			vm.sidebarPanelVisible = true;
			// Bump AFTER the pane exists so the component's focus-seq watcher
			// sees a change (a fresh component would miss a same-tick bump).
			vm.$nextTick(() => { vm.searchFocusSeq++; });
		},
		// Toggle the companion Preview window. The text-editor keeps at most
		// one preview window open (per editor instance) — re-clicking the
		// button closes the existing preview.
		togglePreviewPanel() {
			const vm = this;
			if (vm.previewOpen) {
				vm.closePreviewWindow();
			} else {
				vm.openPreviewWindow();
			}
		},
		// ---- Editor lifecycle ----
		createUpdateListener() {
			const vm = this;
			let previewTimeout: number | null = null;
			return EditorView.updateListener.of((update) => {
				if (update.docChanged) {
					const content = update.state.doc.toString();
					vm.currentFile.content = content;
					vm.currentFile.isModified = content !== vm.currentFile.originalContent;
					if (vm.currentFileIndex >= 0 && vm.currentFileIndex < vm.files.length) {
						vm.files[vm.currentFileIndex].isModified = vm.currentFile.isModified;
					}
					// Debounce updates to the companion Preview window so
					// rapid typing does not flood the BroadcastChannel.
					if (previewTimeout) clearTimeout(previewTimeout);
					previewTimeout = window.setTimeout(() => {
						if (vm.previewOpen && vm.previewReady) vm.sendPreviewState();
						previewTimeout = null;
					}, 300);
				}
				const pos = update.state.selection.main.head;
				const line = update.state.doc.lineAt(pos);
				vm.cursorLine = line.number;
				vm.cursorColumn = pos - line.from + 1;
				vm.canUndo = true;
				vm.canRedo = true;
			});
		},
		initEditor() {
			const vm = this;
			const container = vm.$refs.editorContainer as HTMLElement | undefined;
			if (!container) return;
			const updateListener = vm.createUpdateListener();
			const state = EditorState.create({
				doc: '',
				extensions: buildEditorExtensions(updateListener, [], vm.lineWrap),
			});
			vm.editor = vm.$markRaw(new EditorView({ state, parent: container }));
		},
		// Move keyboard focus into the editor. Called whenever a tab becomes
		// active (open, new, tab-switch, restore) so the user can start typing
		// without clicking. Uses $nextTick + a brief deferral because the
		// iframe is not always focusable on the very first paint after launch.
		focusEditor() {
			const vm = this;
			if (!vm.editor) return;
			const doFocus = () => {
				// Not behind the dialog of an extension, which opens tabs while it is up.
				if (vm.openAction.phase) return;
				try {
					window.focus();
					vm.editor?.focus();
				} catch { /* ignore */ }
			};
			vm.$nextTick(() => {
				doFocus();
				setTimeout(doFocus, 0);
			});
		},
		generateFileID(): string {
			return 'file_' + Date.now() + '_' + Math.random().toString(36).substr(2, 9);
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
			file.originalContent = vm.currentFile.originalContent;
			file.isModified = vm.currentFile.isModified;
			file.isVersionable = vm.currentFile.isVersionable;
			file.isCheckedOut = vm.currentFile.isCheckedOut;
			file.baseVersionName = vm.currentFile.baseVersionName;
			file.encoding = vm.currentFile.encoding;
			file.downloadUrl = vm.currentFile.downloadUrl;
			file.uuid = vm.currentFile.uuid;
			file.hasWebTemplate = vm.currentFile.hasWebTemplate;
			file.scriptable = vm.currentFile.scriptable;
			if (vm.editor) {
				editorStates.set(file.id, vm.editor.state);
			}
		},
		restoreFileState(index: number) {
			const vm = this;
			const file = vm.files[index];
			if (!file) return;
			vm.currentFile.kind = file.kind;
			vm.currentFile.readOnly = file.readOnly;
			vm.currentFile.path = file.path;
			vm.currentFile.name = file.name;
			vm.currentFile.mimeType = file.mimeType;
			vm.currentFile.originalContent = file.originalContent;
			vm.currentFile.isModified = file.isModified;
			vm.currentFile.isVersionable = file.isVersionable;
			vm.currentFile.isCheckedOut = file.isCheckedOut;
			vm.currentFile.baseVersionName = file.baseVersionName;
			vm.currentFile.encoding = file.encoding;
			vm.currentFile.downloadUrl = file.downloadUrl;
			vm.currentFile.uuid = file.uuid;
			vm.currentFile.hasWebTemplate = file.hasWebTemplate;
			vm.currentFile.scriptable = file.scriptable;
			const savedState = editorStates.get(file.id);
			if (vm.editor && savedState) {
				vm.editor.setState(savedState);
				// The restored state carries whatever wrap value it was created
				// with; re-apply the current setting so every tab honors the
				// active wrap mode.
				vm.applyLineWrap();
			}
			if (vm.editor) {
				vm.currentFile.content = vm.editor.state.doc.toString();
			}
			vm.$nextTick(() => {
				if (vm.previewOpen && vm.previewReady) vm.sendPreviewState();
			});
			vm.focusEditor();
			// Point the Inspector node-watch at the now-active tab so changes
			// made through the panel flow back into the editor's own state.
			vm.watchActiveFileNode();
		},
		selectTab(index: number) {
			const vm = this;
			if (index === vm.currentFileIndex) return;
			if (index < 0 || index >= vm.files.length) return;
			vm.saveCurrentFileState();
			vm.currentFileIndex = index;
			vm.restoreFileState(index);
			if (vm.instance) {
				vm.instance.windowTitle = vm.windowTitleFor(vm.files[index]);
			}
		},
		async closeFile(index: number) {
			const vm = this;
			if (index < 0 || index >= vm.files.length) return;

			const file = vm.files[index];
			const originalIndex = vm.currentFileIndex;

			if (vm.currentFileIndex >= 0) {
				vm.saveCurrentFileState();
			}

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

			editorStates.delete(file.id);
			fileHandles.delete(file.id);
			// If the preview window was pinned to this file, let it know so
			// it can drop the pin and follow the new active tab.
			if (previewPinnedPath && file.path && file.path === previewPinnedPath) {
				previewPinnedPath = '';
				if (vm.previewOpen) {
					try {
						previewChannelRef?.postMessage({
							type: 'preview-unpinned',
							previewKey: vm.getPreviewKey(),
						});
					} catch { /* ignore */ }
				}
			}
			vm.files.splice(index, 1);

			if (vm.files.length === 0) {
				vm.currentFileIndex = -1;
				vm.newFile();
				return;
			}

			let targetIndex: number;
			if (index === originalIndex) {
				targetIndex = Math.min(index, vm.files.length - 1);
			} else if (index < originalIndex) {
				targetIndex = originalIndex - 1;
			} else {
				targetIndex = originalIndex;
			}

			vm.currentFileIndex = targetIndex;
			vm.restoreFileState(targetIndex);
			if (vm.instance) {
				vm.instance.windowTitle = vm.windowTitleFor(vm.files[targetIndex]);
			}
		},
		newFile() {
			const vm = this;

			if (vm.currentFileIndex >= 0) {
				vm.saveCurrentFileState();
			}

			const untitledName = vm.t('app.text-editor.untitled', undefined, 'Untitled');

			const newFile: TextFile = {
				id: vm.generateFileID(),
				kind: 'repository',
				readOnly: false,
				path: '',
				name: untitledName,
				mimeType: 'text/plain',
				originalContent: '',
				isModified: false,
				isVersionable: false,
				isCheckedOut: false,
				baseVersionName: '',
				encoding: 'UTF-8',
				downloadUrl: '',
				uuid: '',
				hasWebTemplate: false,
				scriptable: false,
				modified: '',
				inspectorItem: null,
			};

			if (vm.editor) {
				editorStates.set(newFile.id, EditorState.create({
					doc: '',
					extensions: buildEditorExtensions(vm.createUpdateListener(), [], vm.lineWrap),
				}));
			}

			vm.files.push(newFile);
			vm.currentFileIndex = vm.files.length - 1;
			vm.restoreFileState(vm.currentFileIndex);

			if (vm.instance) {
				vm.instance.windowTitle = untitledName;
			}
		},
		// ---- Drag & drop ----
		// App root rejects drops by default so browser does not navigate to
		// a dropped file; individual panes opt in or out as needed.
		onAppDragOver(event: DragEvent) {
			if (event.dataTransfer) event.dataTransfer.dropEffect = 'none';
		},
		// Center pane: accept files from Content Browser or the OS, but reject
		// the Save As chip (so it cannot be dropped back onto this editor).
		onCenterPaneDragOver(event: DragEvent) {
			if (!event.dataTransfer) return;
			if (event.dataTransfer.types.includes('application/x-webtop-save')) {
				event.dataTransfer.dropEffect = 'none';
				return;
			}
			event.dataTransfer.dropEffect = 'copy';
		},
		async onCenterPaneDrop(event: DragEvent) {
			const types = event.dataTransfer?.types ?? [];
			// Reject the Save As chip so it cannot be dropped back onto this editor.
			if (types.includes('application/x-webtop-save')) {
				event.preventDefault();
				event.stopPropagation();
				return;
			}
			// Only intercept file-like drops; let CodeMirror handle its own text drag/drop.
			const isFileDrop = types.includes('Files')
				|| types.includes('application/x-webtop-file')
				|| types.includes('application/x-webtop-files');
			if (!isFileDrop) return;
			event.preventDefault();
			event.stopPropagation();
			await this.handleDropEvent(event);
		},
		// Side panes (sidebar / preview) and the Save As chip area reject all
		// drops with a forbidden cursor.
		onForbiddenDragOver(event: DragEvent) {
			if (event.dataTransfer) event.dataTransfer.dropEffect = 'none';
		},
		async handleDropEvent(event: DragEvent) {
			const vm = this;
			// One drop at a time: while an extension is asked or works, its dialog covers the editor.
			if (vm.openAction.phase) return;
			const api = vm.instance.api;
			const dropped: DroppedFile[] = [];

			// Content Browser: every selected file (folders skipped), from the
			// repository or from cloud storage.
			const multi = event.dataTransfer?.getData('application/x-webtop-files');
			const single = multi ? '' : event.dataTransfer?.getData('application/x-webtop-file');
			if (multi || single) {
				try {
					const items = multi ? JSON.parse(multi) : [JSON.parse(single as string)];
					for (const item of items) {
						const ref = fileRefOfDragItem(item);
						if (!ref) continue;
						dropped.push({
							offered: openActionFileOfRef(api, ref, mimeTypeByName(ref.name || item.path, ref.mimeType)),
							openAsText: async () => {
								await vm.loadFile(item.path, ref);
								// The shell records the files it opens; a dropped one it does not see.
								api.history?.recordOpened({ location: item.path, name: ref.name, mimeType: ref.mimeType });
							},
						});
					}
				} catch (e) {
					console.error('Failed to parse webtop file data:', e);
				}
			}

			// The user's computer. The list is read before anything is waited for:
			// the browser empties it when the event is over.
			if (dropped.length === 0) {
				for (const file of Array.from(event.dataTransfer?.files || [])) {
					dropped.push({
						offered: openActionFileOfLocal(file, mimeTypeByName(file.name, file.type)),
						openAsText: () => vm.openLocalFile(file),
					});
				}
			}
			if (dropped.length === 0) return;

			const groups = await vm.openActionOffers(dropped.map((d) => d.offered));
			const taken = new Set(groups.flatMap((g: OpenActionGroup) => g.files));
			for (const d of dropped) {
				if (!taken.has(d.offered)) await d.openAsText();
			}
			for (const group of groups) {
				await vm.openActionGroup(group);
			}
		},
		// A text file of the user's computer.
		async openLocalFile(file: File) {
			try {
				this.openTextTab(file.name, file.type || 'text/plain', await file.text(), false);
			} catch (e) {
				console.error('Failed to load local file:', file.name, e);
			}
		},
		// A tab for a text that no file is behind yet. An `unsaved` one is marked
		// as changed from the start, and asked about before it is closed.
		openTextTab(name: string, mimeType: string, content: string, unsaved: boolean) {
			const vm = this;
			if (vm.currentFileIndex >= 0) {
				vm.saveCurrentFileState();
			}

			const newFile: TextFile = {
				id: vm.generateFileID(),
				kind: 'repository',
				readOnly: false,
				path: '',
				name,
				mimeType,
				originalContent: unsaved ? '' : content,
				isModified: unsaved && content !== '',
				isVersionable: false,
				isCheckedOut: false,
				baseVersionName: '',
				encoding: 'UTF-8',
				downloadUrl: '',
				uuid: '',
				hasWebTemplate: false,
				scriptable: false,
				modified: '',
				inspectorItem: null,
			};

			editorStates.set(newFile.id, EditorState.create({
				doc: content,
				extensions: buildEditorExtensions(vm.createUpdateListener(), getLanguageExtension(mimeType, name), vm.lineWrap),
			}));
			vm.files.push(newFile);
			vm.currentFileIndex = vm.files.length - 1;
			vm.restoreFileState(vm.currentFileIndex);

			if (vm.instance) {
				vm.instance.windowTitle = name;
			}
		},
		// ---- What other apps do when a file is opened (lib/open-actions.ts) ----
		openActionHost(): OpenActionHost {
			const vm = this;
			openActionHost ||= new OpenActionHost('text-editor', {
				api: vm.instance.api,
				userId: vm.instance.currentUser?.id || null,
				locale: () => vm.localization.locale || null,
				apps: () => (window.parent as any).Webtop?.apps || [],
			});
			return openActionHost;
		},
		// Which of the files extensions take. Without an extension installed the
		// answer is there at once, and nothing of this is seen.
		async openActionOffers(files: OpenActionFile[]): Promise<OpenActionGroup[]> {
			const vm = this;
			const host = vm.openActionHost();
			if (!host.available) return [];
			vm.openAction = { ...createOpenActionState(), phase: 'waiting' };
			try {
				return await host.offers(files);
			} catch (error) {
				console.warn('[text-editor] extensions failed', error);
				return [];
			} finally {
				vm.openAction = createOpenActionState();
			}
		},
		// Asks how to open the files of a group and opens them that way.
		async openActionGroup(group: OpenActionGroup) {
			const vm = this;
			const { offers } = group;
			const choices = offers.flatMap((offer, i) => offer.choices.map((choice, j) => ({
				value: `${i}:${j}`, label: choice.label, title: offer.title, selected: choice.selected,
			})));
			const only = offers.length === 1 ? offers[0] : null;
			(document.activeElement as HTMLElement | null)?.blur();
			vm.openAction = {
				...createOpenActionState(),
				phase: 'ask',
				title: only ? only.title : null,
				fileNames: group.files.map((f) => f.name),
				message: only ? only.message : null,
				choiceLabel: only ? only.choiceLabel : null,
				start: only ? only.start : null,
				several: !only,
				choices: choices.map(({ value, label, title }) => ({ value, label, title })),
				choice: (choices.find((c) => c.selected) || choices[0]).value,
			};
			const answer = await new Promise<string | null>((resolve) => { openActionAnswer = resolve; });
			if (answer === null) {
				vm.endOpenAction();
				return;
			}
			const [i, j] = answer.split(':').map(Number);
			await vm.runOpenAction(offers[i].use, offers[i].title, offers[i].choices[j].id, group.files);
		},
		// A launch that names an extension (`openAction`): no question, straight to the work.
		async openActionLaunched(launch: OpenActionLaunch) {
			const vm = this;
			try {
				const title = vm.openActionHost().titleOf(launch.use);
				if (!title) throw new Error(vm.t('app.text-editor.openAction.notInstalled', undefined, 'The app that opens these files is not installed.'));
				const files = (launch.files || []).map((f) => {
					const target = parseOpenPath(f.path);
					const location = target.kind === 'repository' ? target.path : target.kind === 'cloud' ? target.location : null;
					const name = f.name || (target.kind === 'url' ? nameOfUrl(target.url) : target.kind === 'repository' ? target.path.replace(/^.*\//, '') : '');
					return openActionFileOfRef(vm.instance.api, {
						kind: target.kind, location, url: target.kind === 'url' ? target.url : null, name, mimeType: f.mimeType || null,
					}, mimeTypeByName(name, f.mimeType));
				});
				await vm.runOpenAction(launch.use, title, launch.choice || null, files);
			} catch (error: any) {
				vm.endOpenAction();
				vm.errorMessage = error?.message || String(error);
			}
			// Nothing was opened: the window is an editor with an empty document.
			if (vm.files.length === 0) vm.newFile();
		},
		// Opens files with an extension, one after another; each becomes a tab as
		// soon as it is there. One that fails does not hold up the others: the
		// failures are shown together at the end, and can be tried again. So is
		// what an extension has to say of a file it did open.
		async runOpenAction(use: string, title: OpenActionText, choice: string | null, files: OpenActionFile[]) {
			const vm = this;
			let pending = files;
			while (pending.length > 0) {
				const abort = new AbortController();
				openActionAbort = abort;
				(document.activeElement as HTMLElement | null)?.blur();
				vm.openAction = { ...createOpenActionState(), phase: 'run', title, total: pending.length };
				const failed: OpenActionFile[] = [];
				const failures: OpenActionFailure[] = [];
				const notes: OpenActionFailure[] = [];
				for (const [index, file] of pending.entries()) {
					vm.openAction.fileName = file.name;
					vm.openAction.index = index + 1;
					vm.openAction.progress = null;
					vm.openAction.ratio = null;
					try {
						const opened = await vm.openActionHost().open(use, file, {
							choice,
							signal: abort.signal,
							progress: (progress) => {
								vm.openAction.progress = progress.message;
								vm.openAction.ratio = progress.ratio;
							},
						});
						vm.openTextTab(opened.name, opened.mimeType || mimeTypeForName(opened.name, '', ''), opened.content, true);
						if (opened.note) notes.push({ key: `n${index}`, name: file.name, message: opened.note.display, detail: opened.note.detail });
					} catch (error: any) {
						if (abort.signal.aborted) break;
						failed.push(file);
						failures.push({
							key: String(index),
							name: file.name,
							message: error instanceof OpenActionError ? error.display : null,
							detail: error instanceof OpenActionError ? error.detail : String(error?.message || error),
						});
					}
				}
				openActionAbort = null;
				// Cancelled: what was opened until then stays.
				if (abort.signal.aborted || failures.length + notes.length === 0) break;
				vm.openAction = { ...createOpenActionState(), phase: 'ended', title, failures, notes };
				const answer = await new Promise<string | null>((resolve) => { openActionAnswer = resolve; });
				if (answer === null) break;
				pending = failed;
			}
			vm.endOpenAction();
		},
		// The button that goes on: the choice of the question, or "Try again".
		onOpenActionStart() {
			const answer = openActionAnswer;
			openActionAnswer = null;
			answer?.(this.openAction.phase === 'ask' ? this.openAction.choice : 'retry');
		},
		// Cancel, Close, the ✕ and Escape.
		onOpenActionCancel() {
			if (this.openAction.phase === 'run') {
				openActionAbort?.abort();
				return;
			}
			const answer = openActionAnswer;
			openActionAnswer = null;
			answer?.(null);
		},
		endOpenAction() {
			this.openAction = createOpenActionState();
			if (this.files.length > 0) this.focusEditor();
		},
		// ---- File loading ----
		// `path` is a repository path or a cloud:// location; `ref` names a file
		// the sender already knows (a cloud file from the Content Browser, a mail
		// attachment at a URL, which has no path and is not restored). Everything
		// goes through a file handle (lib/file-handle.ts).
		async loadFile(path: string, ref?: FileRef | null) {
			const vm = this;

			if (path) {
				const existingIndex = vm.files.findIndex(f => f.path === path);
				if (existingIndex >= 0) {
					vm.selectTab(existingIndex);
					return;
				}
			}

			vm.currentFile.isLoading = true;
			vm.errorMessage = '';

			try {
				const handle = await openFileHandle(vm.instance.api, { path, file: ref });
				const node: Node | null = handle.node;

				if (vm.currentFileIndex >= 0) {
					vm.saveCurrentFileState();
				}

				let content = '';
				if (handle.downloadURL) {
					const response = await handle.read();
					if (!response.ok) throw new Error(vm.t('app.text-editor.error.fetchFailed', { status: response.statusText }, `Failed to fetch: ${response.statusText}`));
					content = await response.text();
				}

				const mimeType = handle.mimeType || 'text/plain';
				const languageExt = getLanguageExtension(mimeType, handle.name);

				const editorState = EditorState.create({
					doc: content,
					extensions: buildEditorExtensions(vm.createUpdateListener(), languageExt, vm.lineWrap, handle.readOnly),
				});

				const hasWebTemplate = nodeIsTemplated(node);

				const newFile: TextFile = {
					id: vm.generateFileID(),
					kind: handle.kind,
					readOnly: handle.readOnly,
					path: handle.location || '',
					name: handle.name,
					mimeType: mimeType,
					originalContent: content,
					isModified: false,
					isVersionable: node?.isVersionable || false,
					isCheckedOut: node?.isCheckedOut || false,
					baseVersionName: node?.baseVersionName || '',
					encoding: node?.encoding || 'UTF-8',
					downloadUrl: handle.downloadURL,
					uuid: node?.uuid || '',
					hasWebTemplate,
					scriptable: node?.scriptable || false,
					modified: handle.modified || '',
					inspectorItem: handle.inspectorTarget(),
				};

				editorStates.set(newFile.id, editorState);
				fileHandles.set(newFile.id, handle);
				vm.files.push(newFile);
				// Seed the preview output extension from the server's binding so a
				// templated source (e.g. index.md bound to html) previews at the
				// right representation without the user having to choose one.
				if (node?.webRender?.outputs?.length) {
					vm.previewExtensionByTab[newFile.id] = node.webRender.outputs[0];
				}
				// Remember the server-resolved document root so the preview can
				// rewrite site-root-absolute references for its mount point.
				if (node?.webRender?.documentRoot) {
					vm.documentRootByTab[newFile.id] = node.webRender.documentRoot;
				}
				vm.currentFileIndex = vm.files.length - 1;
				vm.restoreFileState(vm.currentFileIndex);

				if (vm.instance) {
					vm.instance.windowTitle = vm.windowTitleFor(newFile);
				}
			} catch (error: any) {
				vm.errorMessage = error?.message || String(error) || vm.t('app.text-editor.error.loadFile', undefined, 'Failed to load file');
			} finally {
				vm.currentFile.isLoading = false;
			}
		},
		// The window's title: the file's name, marked when it cannot be written.
		windowTitleFor(file: { name: string; readOnly?: boolean }): string {
			return file.readOnly ? `${file.name} — ${this.t('app.text-editor.readOnly', undefined, 'Read-only')}` : file.name;
		},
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

				const content = vm.currentFile.content;

				const pathParts = vm.currentFile.path.split('/');
				const fileName = pathParts.pop() as string;
				const parentPath = pathParts.join('/') || '/';

				const uploadInfo = await contentService.initiateMultipartUpload();
				const uploadId = uploadInfo.uploadId;

				try {
					await contentService.appendMultipartUploadData(uploadId, content);
					await contentService.completeMultipartUpload(
						uploadId,
						parentPath,
						fileName,
						vm.currentFile.mimeType,
						true
					);

					vm.currentFile.originalContent = content;
					vm.currentFile.isModified = false;
					if (vm.currentFileIndex >= 0 && vm.currentFileIndex < vm.files.length) {
						vm.files[vm.currentFileIndex].isModified = false;
						vm.files[vm.currentFileIndex].originalContent = vm.currentFile.originalContent;
					}

					if (vm.checkinAfterSave && vm.currentFile.isVersionable && vm.currentFile.isCheckedOut) {
						await contentService.checkin(vm.currentFile.path);
						vm.currentFile.isCheckedOut = false;
						vm.checkinAfterSave = false;
						const node = await contentService.getNode(vm.currentFile.path);
						if (node) {
							vm.currentFile.baseVersionName = node.baseVersionName || '';
						}
					} else if (vm.currentFile.isVersionable && vm.currentFile.isCheckedOut) {
						vm.showCheckinDialog();
					}
				} catch (error) {
					try {
						await contentService.abortMultipartUpload(uploadId);
					} catch { /* ignore */ }
					throw error;
				}
			} catch (error: any) {
				vm.errorMessage = error?.message || String(error) || vm.t('app.text-editor.error.saveFile', undefined, 'Failed to save file');
			} finally {
				vm.isSaving = false;
			}
		},
		// A cloud file: PUT through its handle, conditioned on the etag it was
		// read with. Changed elsewhere meanwhile (412), it is not overwritten:
		// the user is told and offered "Save As".
		async saveCloudFile() {
			const vm = this;
			const index = vm.currentFileIndex;
			const file = vm.files[index] as TextFile | undefined;
			const handle = file ? fileHandles.get(file.id) : null;
			if (!file || !handle) return;
			vm.errorMessage = '';
			vm.isSaving = true;
			const content = vm.currentFile.content;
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
					vm.errorMessage = vm.t('app.text-editor.error.conflict', undefined, 'The file was changed elsewhere. Save it under another name.');
					vm.openSaveAsDialog();
				} else {
					vm.errorMessage = error?.message || String(error) || vm.t('app.text-editor.error.saveFile', undefined, 'Failed to save file');
				}
			} finally {
				vm.isSaving = false;
			}
		},
		// ---- Save As (<wt-save-as>: a chip dragged to the Content Browser or the Desktop) ----
		openSaveAsDialog() {
			this.saveAsDialog.fileName = this.currentFile.name || 'untitled.txt';
			this.saveAsDialog.visible = true;
		},
		closeSaveAsDialog() {
			this.saveAsDialog.visible = false;
		},
		// The chip has been written. The file it made — in the repository or in
		// cloud storage — becomes the open file: the title, the tab and the next
		// Save are its, and a read-only file (a mail attachment) can be written
		// from here on. A Google document is a conversion, not this file: the
		// open file stays, and the dialog says the copy was saved.
		onSaveAsSaved(detail: SaveAsSaved) {
			const vm = this;
			if (detail.format !== 'asNamed') return;
			const index = vm.currentFileIndex;
			const file = index >= 0 && index < vm.files.length ? vm.files[index] as TextFile : null;
			if (!file) return;
			detail.adopted = true;
			unwatchActiveNode();
			const kind: FileHandleKind = detail.cloud ? 'cloud' : 'repository';
			const content = vm.currentFile.content;
			for (const f of [vm.currentFile, file]) {
				f.kind = kind;
				f.readOnly = false;
				f.path = detail.path;
				f.name = detail.name;
				f.mimeType = detail.mimeType;
				f.isModified = false;
				f.originalContent = content;
				f.isVersionable = false;
				f.isCheckedOut = false;
				f.baseVersionName = '';
				f.uuid = '';
			}
			if (vm.editor) {
				vm.editor.dispatch({ effects: readOnlyCompartment.reconfigure(readOnlyExtension(false)) });
			}
			if (vm.instance) {
				vm.instance.windowTitle = vm.windowTitleFor(file);
			}
			if (detail.cloud) {
				const c = detail.cloud;
				const handle = cloudFileHandle(vm.instance.api, {
					provider: c.provider, driveId: c.driveId, id: c.id, name: detail.name, mimeType: detail.mimeType,
					size: null, folder: false, webUrl: c.webUrl ?? null, modified: null, created: null, nativeType: null,
					parentId: null, etag: c.etag ?? null, owner: null, shared: false, hasThumbnail: false, path: null,
					contentUrl: c.contentUrl || '',
				});
				fileHandles.set(file.id, handle);
				file.downloadUrl = handle.downloadURL;
				file.modified = '';
				file.inspectorItem = handle.inspectorTarget();
				vm.currentFile.downloadUrl = handle.downloadURL;
				return;
			}
			// The tab now has a backing node — wire the Inspector to it and pull
			// the freshly created node's metadata (which also sets its handle).
			vm.watchActiveFileNode();
			vm.refreshActiveFileMetadata(detail.path);
		},
		// ---- Undo / Redo ----
		undo() {
			if (this.editor) undo(this.editor);
		},
		redo() {
			if (this.editor) redo(this.editor);
		},
		// ---- Search / Replace (sidebar form drives CodeMirror) ----
		applySearchQuery() {
			const vm = this;
			if (!vm.editor) return;
			const query = new SearchQuery({
				search: vm.searchTerm,
				caseSensitive: vm.searchCaseSensitive,
				regexp: vm.searchRegex,
				wholeWord: vm.searchWholeWord,
				replace: vm.replaceTerm,
			});
			vm.editor.dispatch({ effects: setSearchQuery.of(query) });
		},
		// wt-find-replace 'change': the models (term / options) are already
		// updated when this fires — re-run the query.
		onSearchTermInput() {
			this.searchNotFound = false;
			this.applySearchQuery();
		},
		findNextMatch() {
			const vm = this;
			if (!vm.editor || !vm.searchTerm) return;
			vm.applySearchQuery();
			vm.searchNotFound = !findNext(vm.editor);
		},
		findPrev() {
			const vm = this;
			if (!vm.editor || !vm.searchTerm) return;
			vm.applySearchQuery();
			vm.searchNotFound = !findPrevious(vm.editor);
		},
		replaceCurrent() {
			const vm = this;
			if (!vm.editor || !vm.searchTerm || vm.currentFile.readOnly) return;
			vm.applySearchQuery();
			// replaceNext() leaves the selection on the inserted text instead of advancing.
			// Detect whether a replacement actually happened (doc changed) and, if so, move
			// to the next match so the following click replaces it directly.
			const before = vm.editor.state.doc;
			if (!replaceNext(vm.editor)) {
				vm.searchNotFound = true;
				return;
			}
			vm.searchNotFound = false;
			if (vm.editor.state.doc !== before) {
				findNext(vm.editor);
			}
		},
		replaceAllInDoc() {
			const vm = this;
			if (!vm.editor || !vm.searchTerm || vm.currentFile.readOnly) return;
			vm.applySearchQuery();
			vm.searchNotFound = !replaceAll(vm.editor);
		},
		// ---- Companion Preview window ----
		// Rendering itself lives in the text-editor-preview app. The editor
		// pushes content via BroadcastChannel; the preview window renders
		// markdown / plain HTML / templated HTML on its own.
		openPreviewChannel() {
			const vm = this;
			if (previewChannelRef) return;
			const ch = new BroadcastChannel(PREVIEW_CHANNEL);
			ch.onmessage = (event: MessageEvent) => {
				const msg = event.data || {};
				if (!msg.previewKey || msg.previewKey !== vm.getPreviewKey()) return;
				if (msg.type === 'preview-ready') {
					vm.previewReady = true;
					vm.sendPreviewState();
				} else if (msg.type === 'preview-closed') {
					vm.previewOpen = false;
					vm.previewReady = false;
					previewPinnedPath = '';
				} else if (msg.type === 'preview-pin') {
					previewPinnedPath = msg.filePath || '';
				} else if (msg.type === 'preview-unpin') {
					previewPinnedPath = '';
				} else if (msg.type === 'preview-set-extension') {
					// User chose a templated output extension in the preview
					// window. Persist it on the owning tab so it survives tab
					// switches and seeds future preview-state messages.
					const ext = (msg.extension || '').trim();
					const fp = msg.filePath || '';
					if (ext && fp) {
						const f = vm.files.find((x: any) => x.path === fp);
						if (f?.id) vm.previewExtensionByTab[f.id] = ext;
					}
				}
			};
			previewChannelRef = ch;
		},
		closePreviewChannel() {
			const vm = this;
			if (vm.previewPingTimer != null) {
				clearInterval(vm.previewPingTimer);
				vm.previewPingTimer = null;
			}
			if (previewChannelRef) {
				try { previewChannelRef.close(); } catch { /* ignore */ }
				previewChannelRef = null;
			}
		},
		getPreviewKey(): string {
			// Use the editor's ApplicationInstance id so multiple text-editor
			// windows each have their own preview without crosstalk.
			return (this as any).instance?.id || '';
		},
		// Place the preview window just to the right of this editor. If the
		// editor sits near the right edge and there's no room, slide the
		// preview left until it fits; this overlaps the editor but keeps the
		// preview fully on-screen. Returns null when we can't read the
		// editor's bounds (e.g. it's maximized — fall back to the cascade).
		computePreviewBounds(): { x: number; y: number; width: number; height: number } | null {
			const vm = this;
			const ed = (vm.instance as any)?._sessionState
				|| (vm.instance as any)?._initialWindowState;
			if (!ed
				|| typeof ed.x !== 'number' || typeof ed.y !== 'number'
				|| typeof ed.width !== 'number' || typeof ed.height !== 'number') {
				return null;
			}
			if (ed.maximized) return null;
			const parent = window.parent || window;
			const viewportW = (parent as Window).innerWidth || window.innerWidth;
			const viewportH = (parent as Window).innerHeight || window.innerHeight;
			// Preview minimums declared in text-editor-preview/app.yml.
			const previewMinW = 480;
			const previewMinH = 320;
			let pw = Math.max(previewMinW, Math.min(ed.width, 800));
			let ph = ed.height;
			pw = Math.max(previewMinW, Math.min(pw, viewportW));
			ph = Math.max(previewMinH, Math.min(ph, viewportH));
			let px = ed.x + ed.width;
			let py = ed.y;
			if (px + pw > viewportW) px = Math.max(0, viewportW - pw);
			if (py + ph > viewportH) py = Math.max(0, viewportH - ph);
			return { x: px, y: py, width: pw, height: ph };
		},
		openPreviewWindow() {
			const vm = this;
			if (vm.previewOpen) return;
			const key = vm.getPreviewKey();
			if (!key) return;
			vm.openPreviewChannel();
			vm.previewOpen = true;
			vm.previewReady = false;
			// Ping every 2s so the preview can detect editor closures.
			if (vm.previewPingTimer == null) {
				vm.previewPingTimer = window.setInterval(() => {
					if (vm.previewOpen) {
						previewChannelRef?.postMessage({ type: 'preview-ping', previewKey: key });
					}
				}, PREVIEW_PING_INTERVAL_MS) as unknown as number;
			}
			const launchOptions: Record<string, any> = { previewKey: key };
			const bounds = vm.computePreviewBounds();
			if (bounds) launchOptions.initialWindowState = bounds;
			openApp(PREVIEW_APP_ID, launchOptions);
			// If the preview never reports ready (app missing, blocked,
			// crashed), unstick the toggle so the user can retry.
			window.setTimeout(() => {
				if (vm.previewOpen && !vm.previewReady) {
					vm.previewOpen = false;
					if (vm.previewPingTimer != null) {
						clearInterval(vm.previewPingTimer);
						vm.previewPingTimer = null;
					}
				}
			}, 10000);
		},
		closePreviewWindow() {
			const vm = this;
			if (!vm.previewOpen) return;
			const key = vm.getPreviewKey();
			previewChannelRef?.postMessage({ type: 'preview-close', previewKey: key });
			vm.previewOpen = false;
			vm.previewReady = false;
		},
		sendPreviewState() {
			const vm = this;
			if (!vm.previewOpen || !previewChannelRef) return;
			const key = vm.getPreviewKey();
			const file = vm.files[vm.currentFileIndex];
			const tabId = file?.id || '';
			const previewExtension = vm.previewExtensionByTab[tabId]
				|| guessExtensionFromMime(vm.currentFile.mimeType);
			previewChannelRef.postMessage({
				type: 'preview-state',
				previewKey: key,
				fileName: vm.currentFile.name,
				mimeType: vm.currentFile.mimeType,
				content: vm.currentFile.content,
				filePath: vm.currentFile.path,
				workspace: vm.instance?.api?.workspace || '',
				isMarkdown: vm.isMarkdown,
				isHtml: vm.isHtml,
				isTemplated: vm.isTemplated,
				isScriptable: vm.isScriptable,
				previewExtension,
				documentRoot: vm.documentRootByTab[tabId] || '',
			});
		},
		dismissError() {
			this.errorMessage = '';
		},
		// ---- Checkout / Checkin dialogs ----
		showCheckoutDialog(): Promise<{ checkout: boolean; checkinAfterSave: boolean }> {
			const vm = this;
			vm.checkoutDialog.visible = true;
			return new Promise((resolve) => {
				vm.checkoutDialog.resolve = resolve;
			});
		},
		onCheckoutDialogAction(action: 'checkout' | 'checkoutAndCheckin' | 'cancel') {
			const vm = this;
			if (vm.checkoutDialog.resolve) {
				if (action === 'checkout') {
					vm.checkoutDialog.resolve({ checkout: true, checkinAfterSave: false });
				} else if (action === 'checkoutAndCheckin') {
					vm.checkoutDialog.resolve({ checkout: true, checkinAfterSave: true });
				} else {
					vm.checkoutDialog.resolve({ checkout: false, checkinAfterSave: false });
				}
			}
			vm.checkoutDialog.visible = false;
			vm.checkoutDialog.resolve = null;
		},
		showCheckinDialog() {
			this.checkinDialog.visible = true;
			this.checkinDialog.isLoading = false;
		},
		closeCheckinDialog() {
			this.checkinDialog.visible = false;
			this.checkinDialog.isLoading = false;
		},
		async submitCheckin() {
			const vm = this;
			vm.checkinDialog.isLoading = true;
			try {
				const contentService = vm.instance.api.content;
				await contentService.checkin(vm.currentFile.path);
				vm.currentFile.isCheckedOut = false;
				const node = await contentService.getNode(vm.currentFile.path);
				if (node) {
					vm.currentFile.baseVersionName = node.baseVersionName || '';
				}
				vm.closeCheckinDialog();
			} catch (error: any) {
				vm.errorMessage = error?.message || String(error) || vm.t('app.text-editor.error.checkin', undefined, 'Failed to checkin');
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
				if (node) {
					vm.currentFile.baseVersionName = node.baseVersionName || '';
				}
				vm.closeCheckinDialog();
			} catch (error: any) {
				vm.errorMessage = error?.message || String(error) || vm.t('app.text-editor.error.checkpoint', undefined, 'Failed to create checkpoint');
				vm.closeCheckinDialog();
			}
		},
		// ---- Close confirmation ----
		async confirmClose(): Promise<boolean> {
			const vm = this;
			if (vm.currentFileIndex >= 0) {
				vm.saveCurrentFileState();
			}
			const firstModified = vm.files.findIndex(f => f.isModified);
			if (firstModified < 0) return true;
			// The dialog names the open tab: show one that is unsaved.
			if (!vm.currentFile.isModified) vm.selectTab(firstModified);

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
			return new Promise((resolve) => {
				vm.closeConfirmDialog.resolve = resolve;
			});
		},
		onCloseConfirmDialogAction(action: 'save' | 'discard' | 'cancel') {
			const vm = this;
			if (vm.closeConfirmDialog.resolve) {
				vm.closeConfirmDialog.resolve(action);
			}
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
