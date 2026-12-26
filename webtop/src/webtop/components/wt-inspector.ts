// wt-inspector custom element
//
// Reusable right-pane Inspector for browsing and editing a content item's
// metadata, properties, access control entries and version history. The
// content-browser embeds it for the currently-selected item; other editors
// (text-editor, etc.) can embed it for whichever file is active.
//
// Contract:
//   props:
//     target  — InspectorTarget | InspectorTarget[] | null
//               null = no selection, array = multi selection,
//               single = single selection
//     api     — { content: ContentServiceGraphQL, eventHub: EventHub }
//               handed straight through from vm.instance.api
//     viewOptions — optional display flags.
//               showOpenItem (default true) toggles the "Open File/Folder"
//               action button; hosts that already have the item open
//               (text-editor) pass false to hide it.
//               hasUnsavedChanges (default false) tells the Inspector the
//               host is holding unsaved edits for the target; destructive
//               quick actions (version restore, cancel checkout) then warn
//               that those edits will be discarded before proceeding.
//               pane (default null) hands the panel body to the host: while
//               it is set ({ title? }), the node sections and the overlays
//               are not rendered and the `pane` slot shows in their place,
//               inside the same frame and header (the header shows
//               pane.title when given). The host keeps `target` bound so the
//               node view is ready the moment the pane is cleared. The memo
//               app uses this to show a dataset block's details while the
//               cursor is in the block.
//               NOTE: bound as `:view-options` — the attribute name `options`
//               is reserved by ichigojs for directive options, so a plain
//               `:options` binding is silently ignored.
//               `conversation: false` takes away the Conversation tab, which
//               is otherwise offered for every single file or folder.
//     width   — optional pixel width applied to the panel root
//   slots:
//     pane    — the host's own panel body, shown while viewOptions.pane is
//               set. Compiled in the host's scope, as ichigojs slots are.
//   emits:
//     open-item     { target }
//     navigate-path { path }
//     content-reverted { target, reason: 'restore' | 'uncheckout', versionName? }
//               — the node's *stored content* was rewritten server-side by a
//               quick action. Hosts that display the content (text-editor)
//               reload it; metadata-only changes are NOT announced this way,
//               they flow through the SSE node update stream as usual.
//     request-close — (reserved for the header close button)
//
// Internal data flow:
//   - The component watches its own target.path via api.eventHub so the
//     SSE-driven node update stream keeps the panel fresh without the host
//     having to relay anything (see §10.1 of the design document).
//   - Schemas are read from the shell's window.parent.Webtop.metadataDefinitions
//     cache, and refreshed when the shell broadcasts a postMessage of
//     type 'metadata-definitions-updated' (see §10.3).
//   - Properties and access control are read and edited in the same list.
//     A row's "…" menu opens a dialog; the dialog either hands its result to
//     the list as an unsaved change ("Change" / "Add") or writes it to the
//     server at once ("… and save"). Unsaved changes are saved or discarded
//     with the bar at the top of the section.
import { METADATA_DEFINITIONS_CHANGED } from '../services/metadata-cache.js';
import { defineComponent } from '@mintjamsinc/ichigojs';
import { isOfficeMimeType } from '../lib/file-handle.js';
import { CONTENT_BROWSER_APP_ID, openApp } from '../lib/open-file.js';
import { MimeTypes } from '../utils/mime-types.js';
import { Encodings } from '../utils/encodings.js';
import { Dates } from '../utils/dates.js';
import { drawSpectrum } from '../lib/spectrum-canvas.js';
import { BUILD_VERSION } from '../utils/build-version.js';
import { createGraphQLClient } from '../graphql/client.js';
import { ChatServiceGraphQL, chatIsUnread } from '../services/chat-service-graphql.js';
// Side-effect import: registers the <wt-chat-thread> the Conversation tab shows.
import { loadChatThreadTemplate } from './wt-chat-thread.js';
import { isFolderNode, type Node, type Dataset, type DatasetProperty } from '../graphql/types.js';
import type { LocalizationSnapshot } from '../composables/use-localization.js';
import { translate, createLocalizationSnapshot } from '../composables/use-localization.js';
import {
	displaySize as displaySizeUtil,
	displayType as displayTypeUtil,
	fileKindName as fileKindNameUtil,
	displayEncoding as displayEncodingUtil,
	formatDetailDate as formatDetailDateUtil,
	getFileIcon as getFileIconUtil,
	getFileIconClass as getFileIconClassUtil,
} from '../lib/inspector-utils.js';

// CodeMirror imports for structured text editors (JSON/XML/HTML/Markdown)
import { EditorState, Compartment } from '@codemirror/state';
import { EditorView, keymap, lineNumbers, highlightActiveLine, drawSelection } from '@codemirror/view';
import { defaultKeymap, history, historyKeymap } from '@codemirror/commands';
import { syntaxHighlighting, bracketMatching, indentOnInput } from '@codemirror/language';
import { search, findNext, findPrevious, replaceNext, replaceAll, setSearchQuery, SearchQuery } from '@codemirror/search';
import { lintGutter } from '@codemirror/lint';
import { marked } from 'marked';
// Shared, stateless CodeMirror building blocks (theme, highlight palette,
// structured-text formatter, language resolution) — see lib/codemirror-helpers.
import { cmTheme, cmHighlight, formatStructuredText, getLanguageExtensionForEditorType } from '../lib/codemirror-helpers.js';
// The swatch palette a file's color is chosen from (shared with Mail, Memo and
// the EIP Console), and the names of the label properties.
import { SWATCH_COLORS } from '../lib/color-palette.js';
import { COLOR_PROPERTY, TAGS_PROPERTY } from '../lib/inspector-target.js';
import { propertyTypeIcon } from '../lib/property-icons.js';

// Module-scope popup handles for autocomplete popups, mirroring the
// content-browser implementation. PopupHandle stores an un-Proxied result
// Promise — wrapping it in ichigojs's reactive Proxy would break `.then`.
let mimeTypePopupHandle: any = null;
let encodingPopupHandle: any = null;
let principalPopupHandle: any = null;
let tagPopupHandle: any = null;

// Tag limits, the same as the Mail app's: at most this many tags on one file,
// each at most this long (whitespace collapsed).
const MAX_TAGS = 20;
const MAX_TAG_LENGTH = 50;
// The suggestion popup lists at most this many known tags.
const TAG_SUGGESTIONS = 12;
// Known tags come from a count facet over every file the user can read; the
// statement fetches no node (see ContentServiceGraphQL.xpathFacets).
const KNOWN_TAGS_STATEMENT = `//element(*, nt:file) facet accumulate top(@${TAGS_PROPERTY}, 200)`;

// Access control entries in the editor get a key of their own: a principal may
// have several entries, even with the same effect, so no field identifies one.
let aclEntrySeq = 0;

// CodeMirror theme, highlight palette, linters, structured-text formatter and
// language resolution now live in lib/codemirror-helpers.ts (shared with the
// Schema Manager property editor). cmTheme / cmHighlight / formatStructuredText /
// getLanguageExtensionForEditorType are imported at the top of this file.

// ────────────────────────────────────────────────────────────────────────
// Schema script context (ctx)
//
// A single context object shared by every schema-defined ECMAScript hook:
// property validation, display formatting and calculated default values.
// Each hook runs as `new Function('ctx', body)` and receives exactly this
// shape, so the three are interchangeable. The same contract is meant to be
// reproduced server-side (NativeEcmaScriptEngine), where the target node is
// handed in as JSON — hence `item` is a frozen, serialisable snapshot rather
// than a live InspectorTarget instance, and nothing here is passed as a
// positional function argument.
// ────────────────────────────────────────────────────────────────────────

// Read-only snapshot of the node (file/folder) the script is acting on.
export interface ScriptItem {
	id: string | null;
	name: string;
	path: string;
	isCollection: boolean;
	mimeType: string;
	contentLength: number;
	encoding: string;
	created: Date | string | null;
	createdBy: string;
	createdByDisplayName: string | null;
	lastModified: Date | string | null;
	lastModifiedBy: string;
	lastModifiedByDisplayName: string | null;
	isLocked: boolean;
	baseVersionName: string | null;
}

// Build the frozen `item` snapshot from an InspectorTarget. Returns null when
// there is no single target (e.g. a multi-selection).
function buildScriptItem(target: any): ScriptItem | null {
	if (!target) return null;
	return Object.freeze({
		id: target.id ?? null,
		name: target.name ?? '',
		path: target.path ?? '',
		isCollection: !!target.isCollection,
		mimeType: target.mimeType ?? '',
		contentLength: target.contentLength ?? 0,
		encoding: target.encoding ?? '',
		created: target.created ?? null,
		createdBy: target.createdBy ?? '',
		createdByDisplayName: target.createdByDisplayName ?? null,
		lastModified: target.lastModified ?? null,
		lastModifiedBy: target.lastModifiedBy ?? '',
		lastModifiedByDisplayName: target.lastModifiedByDisplayName ?? null,
		isLocked: !!target.isLocked,
		baseVersionName: target.baseVersionName ?? null,
	});
}

interface ScriptContextOptions {
	allPropsRaw: Map<string, { value: any; values: any[] }>;
	item: ScriptItem | null;
	propertyName: string;
	value: any;
	values: any[];
	isArray: boolean;
	// Default locale / time zone for ctx.formatDate and ctx.formatCurrency
	// when the script doesn't pass an explicit option. On the client this
	// carries the user's Preferences > Localization values so scripts that
	// just call `ctx.formatDate(date)` follow the preference automatically.
	// On the server the same fallbacks are supplied by MetadataItem
	// (MetadataItem.setLocale / setTimeZone, typically derived from
	// HttpServletRequest in a GSP template, defaulting to the JVM locale /
	// zone when unset) so the same schema script renders the same way on
	// both sides.
	effectiveLocale?: string;
	effectiveTimeZone?: string;
}

// Construct the unified ctx handed to every schema script. The shape of `ctx`
// mirrors the server-side runtime in MetadataAPI.RUNTIME_SCRIPT exactly so a
// single `displayFormat` / validation / calculated-default script runs the
// same way in the browser and in GSP server-side rendering.
function buildScriptContext(opts: ScriptContextOptions): any {
	const { allPropsRaw, item, propertyName, value, values, isArray, effectiveLocale, effectiveTimeZone } = opts;
	return {
		item,
		propertyName,
		value,
		values,
		isArray,
		get(propName: string, defaultValue?: any): any {
			const entry = allPropsRaw.get(propName);
			if (!entry || entry.value == null) return defaultValue ?? null;
			return entry.value;
		},
		getString(propName: string, defaultValue?: string): string {
			const entry = allPropsRaw.get(propName);
			if (!entry || entry.value == null) return defaultValue ?? '';
			return String(entry.value);
		},
		getNumber(propName: string, defaultValue?: number): number {
			const entry = allPropsRaw.get(propName);
			if (!entry || entry.value == null) return defaultValue ?? 0;
			const n = Number(entry.value);
			return isNaN(n) ? (defaultValue ?? 0) : n;
		},
		getValues(propName: string, defaultValue?: any[]): any[] {
			const entry = allPropsRaw.get(propName);
			if (!entry || !entry.values) return defaultValue ?? [];
			return entry.values;
		},
		// ctx.formatCurrency(amount, currencyCodeOrOptions?)
		//   - 2nd arg as string: legacy currency code, e.g. 'JPY'.
		//   - 2nd arg as object: { currency?, locale? }.
		//   On the client, `locale` falls back to the Preferences locale.
		formatCurrency(amount: number, currencyCodeOrOptions?: string | { currency?: string; locale?: string }): string {
			let currencyCode: string | undefined;
			let locale: string | undefined;
			if (typeof currencyCodeOrOptions === 'string') {
				currencyCode = currencyCodeOrOptions;
			} else if (currencyCodeOrOptions && typeof currencyCodeOrOptions === 'object') {
				currencyCode = currencyCodeOrOptions.currency;
				locale = currencyCodeOrOptions.locale;
			}
			if (locale == null) locale = effectiveLocale;
			try {
				return new Intl.NumberFormat(locale || undefined, {
					style: 'currency',
					currency: currencyCode || 'USD',
				}).format(amount);
			} catch {
				return String(amount);
			}
		},
		// ctx.formatDate(date, optionsOrPattern?)
		//   - 2nd arg as string: legacy pattern (e.g. 'YYYY/MM/DD HH:mm').
		//   - 2nd arg as object: { pattern?, locale?, timeZone? }.
		//   On the client, `locale` / `timeZone` fall back to Preferences;
		//   when a timeZone is in effect the pattern tokens are resolved in
		//   that zone via Intl.DateTimeFormat, not the OS clock.
		formatDate(date: string | number | Date, optionsOrPattern?: string | { pattern?: string; locale?: string; timeZone?: string }): string {
			try {
				const d = date instanceof Date ? date : new Date(date);
				if (isNaN(d.getTime())) return String(date);
				let pattern: string | undefined;
				let locale: string | undefined;
				let timeZone: string | undefined;
				if (typeof optionsOrPattern === 'string') {
					pattern = optionsOrPattern;
				} else if (optionsOrPattern && typeof optionsOrPattern === 'object') {
					pattern = optionsOrPattern.pattern;
					locale = optionsOrPattern.locale;
					timeZone = optionsOrPattern.timeZone;
				}
				if (locale == null) locale = effectiveLocale;
				if (timeZone == null) timeZone = effectiveTimeZone;
				if (!pattern) {
					const dtOpts: Intl.DateTimeFormatOptions = {};
					if (timeZone) dtOpts.timeZone = timeZone;
					return d.toLocaleString(locale || undefined, dtOpts);
				}
				if (timeZone || locale) {
					const dtfOpts: Intl.DateTimeFormatOptions = {
						hourCycle: 'h23',
						year: 'numeric', month: '2-digit', day: '2-digit',
						hour: '2-digit', minute: '2-digit', second: '2-digit',
					};
					if (timeZone) dtfOpts.timeZone = timeZone;
					const dtf = new Intl.DateTimeFormat('en-US', dtfOpts);
					const map: Record<string, string> = {};
					for (const p of dtf.formatToParts(d)) {
						if (p.type !== 'literal') map[p.type] = p.value;
					}
					return pattern
						.replace('YYYY', map.year)
						.replace('MM', map.month)
						.replace('DD', map.day)
						.replace('HH', map.hour === '24' ? '00' : map.hour)
						.replace('mm', map.minute)
						.replace('ss', map.second);
				}
				const pad = (n: number) => String(n).padStart(2, '0');
				return pattern
					.replace('YYYY', String(d.getFullYear()))
					.replace('MM', pad(d.getMonth() + 1))
					.replace('DD', pad(d.getDate()))
					.replace('HH', pad(d.getHours()))
					.replace('mm', pad(d.getMinutes()))
					.replace('ss', pad(d.getSeconds()));
			} catch {
				return String(date);
			}
		},
	};
}

// Execute a user-provided validation script returning {valid, errors?}.
function executeValidationScript(
	script: string,
	propertyName: string,
	currentValue: any,
	currentValues: any[],
	isArray: boolean,
	allPropsRaw: Map<string, { value: any; values: any[] }>,
	item: ScriptItem | null,
	effectiveLocale?: string,
	effectiveTimeZone?: string,
): { valid: boolean; errors?: any[] } | null {
	try {
		const ctx = buildScriptContext({
			allPropsRaw,
			item,
			propertyName,
			value: isArray ? null : currentValue,
			values: isArray ? currentValues : [currentValue],
			isArray,
			effectiveLocale,
			effectiveTimeZone,
		});
		const fn = new Function('ctx', script);
		const result = fn(ctx);
		if (result && typeof result === 'object' && 'valid' in result) {
			return result as { valid: boolean; errors?: any[] };
		}
		return null;
	} catch {
		return null;
	}
}

function validatePropertyValues(
	prop: any,
	values: string[],
	allPropsRaw?: Map<string, { value: any; values: any[] }>,
	i18nFormat?: (err: any) => string,
	item?: ScriptItem | null,
	effectiveLocale?: string,
	effectiveTimeZone?: string,
	t?: (id: string, params?: Record<string, any>, fallback?: string) => string,
): string {
	// Resolve a built-in validation message via the supplied translator,
	// falling back to the English literal when no translator is wired.
	const vt = (id: string, fallback: string, params?: Record<string, any>): string =>
		t ? t('webtop.inspector.validation.' + id, params, fallback) : fallback;
	if (!prop || !prop.schemaType) return '';
	const type = prop.schemaType as string;
	if (type === 'BINARY' || type === 'REFERENCE' || type === 'WEAKREFERENCE') return '';
	const nonEmpty = values.filter((v: string) => v != null && String(v).trim() !== '');
	if (prop.schemaRequired && nonEmpty.length === 0) {
		return vt('required', 'This property is required');
	}
	for (const raw of nonEmpty) {
		const v = String(raw);
		if (type === 'STRING' || type === 'NAME' || type === 'PATH' || type === 'URI') {
			if (prop.schemaMinLength != null && v.length < prop.schemaMinLength) {
				return vt('minLength', `Min length is ${prop.schemaMinLength}`, { min: prop.schemaMinLength });
			}
			if (prop.schemaMaxLength != null && v.length > prop.schemaMaxLength) {
				return vt('maxLength', `Max length is ${prop.schemaMaxLength}`, { max: prop.schemaMaxLength });
			}
		}
		if (type === 'STRING' && prop.schemaPattern) {
			try {
				const re = new RegExp(prop.schemaPattern);
				if (!re.test(v)) return vt('pattern', 'Value does not match pattern');
			} catch {
				// Invalid regex in schema — ignore
			}
		}
		if (type === 'STRING' && prop.editorType === 'Email') {
			if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(v)) return vt('email', 'Invalid email format');
		}
		if (type === 'STRING' && prop.editorType === 'URL') {
			try { new URL(v); } catch { return vt('url', 'Invalid URL format'); }
		}
		if (type === 'STRING' && prop.editorType === 'Tel') {
			if (!/^\+?[0-9\s\-()]{3,}$/.test(v)) return vt('tel', 'Invalid phone number format');
		}
		if (type === 'NAME') {
			if (!/^([A-Za-z_][A-Za-z0-9_\-.]*:)?[A-Za-z_][A-Za-z0-9_\-.]*$/.test(v)) {
				return vt('name', 'Invalid NAME format');
			}
		}
		if (type === 'PATH') {
			if (!/^\/([^\/]+(\/[^\/]+)*)?$/.test(v)) return vt('path', 'Invalid PATH format');
		}
		if (type === 'URI') {
			try { new URL(v, 'http://a'); } catch { return vt('uri', 'Invalid URI format'); }
		}
		if (type === 'LONG' || type === 'DOUBLE' || type === 'DECIMAL') {
			const n = Number(v);
			if (isNaN(n)) return vt('number', 'Invalid number');
			if (type === 'LONG' && !Number.isInteger(n)) return vt('integer', 'Must be an integer');
			if (prop.schemaMinValue != null && prop.schemaMinValue !== '' && n < Number(prop.schemaMinValue)) {
				return vt('minValue', `Min value is ${prop.schemaMinValue}`, { min: prop.schemaMinValue });
			}
			if (prop.schemaMaxValue != null && prop.schemaMaxValue !== '' && n > Number(prop.schemaMaxValue)) {
				return vt('maxValue', `Max value is ${prop.schemaMaxValue}`, { max: prop.schemaMaxValue });
			}
		}
		if (type === 'BOOLEAN') {
			if (v !== 'true' && v !== 'false') return vt('boolean', 'Must be true or false');
		}
		if (type === 'DATE') {
			if (isNaN(new Date(v).getTime())) return vt('date', 'Invalid date');
		}
	}
	if (prop.schemaValidation && allPropsRaw) {
		const isArray = !!prop.isArray;
		const currentValue = isArray ? '' : (values[0] ?? '');
		const result = executeValidationScript(
			prop.schemaValidation,
			prop.name || '',
			currentValue,
			values,
			isArray,
			allPropsRaw,
			item ?? null,
			effectiveLocale,
			effectiveTimeZone,
		);
		if (result && result.valid === false && result.errors && result.errors.length > 0) {
			const errors = result.errors.filter((e: any) =>
				!e.severity || e.severity === 'error'
			);
			if (errors.length > 0) {
				const first = errors[0];
				if (i18nFormat) return i18nFormat(first);
				return first.fallbackMessage || first.messageId || vt('failed', 'Validation failed');
			}
		}
	}
	return '';
}

defineComponent('wt-inspector', {
	template: '#wt-inspector',
	props: ['target', 'api', 'viewOptions', 'width', 'command', 'localization'],
	emits: ['open-item', 'navigate-path', 'reveal-item', 'request-close', 'overlay-changed', 'content-reverted'],
	data(this: any) {
		return {
			// Non-reactive private state (subscriptions, listeners, timers).
			_: this.$markRaw({
				el: null as HTMLElement | null,
				nodeWatchUnsubscribe: null as (() => void) | null,
				messageListener: null as ((e: MessageEvent) => void) | null,
				keydownListener: null as ((e: KeyboardEvent) => void) | null,
				lastCommandNonce: 0,
				conversationTimer: null as ReturnType<typeof setTimeout> | null,
				conversationSeq: 0,
				targetReloadSeq: 0,
				cloudPreviewSeq: 0,
				aclReloadSeq: 0,
				// The path the panel last loaded for, to tell a new target from
				// the same one handed over again (the host rebuilds `target`
				// when the node changes).
				targetPath: '',
				// The access control load in flight, awaited before the dialog
				// copies the entries.
				aclLoad: null as Promise<void> | null,
				// Key of the dataset schema the pickers were last switched to on
				// their own, so a row's columns are preselected once per target and
				// a user's explicit "No schema" survives the next node refresh.
				datasetAutoKey: '',
				// Audio preview: the Web Audio graph behind the spectrum view. One
				// AudioContext per Inspector, created on the first play (a user
				// gesture) and closed with the component. The <audio> element is
				// connected once (a media element can be connected only once) and
				// stays connected while the audio preview is shown.
				audioCtx: null as AudioContext | null,
				audioSource: null as MediaElementAudioSourceNode | null,
				analyser: null as AnalyserNode | null,
				spectrumData: null as Uint8Array<ArrayBuffer> | null,
				spectrumCanvas: null as HTMLCanvasElement | null,
				spectrumRaf: 0,
				audioEl: null as HTMLAudioElement | null,
			}),
			// Tick bumped when i18n bundles change so validation computeds re-run.
			_i18nTick: 0,
			// Details / Conversation. The conversation is the target's own, by
			// its identifier; the tab stays chosen while the selection moves
			// from one item to the next.
			inspectorTab: 'details' as 'details' | 'conversation',
			// Set once the thread's template and stylesheet are in the page.
			conversationReady: false,
			// What <wt-chat-thread> works with; built on first use, marked raw.
			conversationApi: null as any,
			// The reference handed to the thread; replaced only when the target is another item.
			conversationRef: null as { fileId: string } | null,
			conversationUnread: false,
			// Available metadata schemas (loaded from the shell cache).
			availableSchemas: [] as any[],
			// The dataset the target row belongs to, as a schema in the same shape
			// as availableSchemas (key "dataset:<id>"), or null when the target is
			// not a file directly inside a dataset folder. Built from node.dataset
			// each time the node is fetched, and offered first in the schema
			// pickers: the columns a folder declares are the schema of its rows.
			datasetSchema: null as any | null,
			// Property type options for the "Add new property" form.
			propTypeOptions: [
				{ id: 'STRING', label: 'String' },
				{ id: 'LONG', label: 'Long' },
				{ id: 'DOUBLE', label: 'Double' },
				{ id: 'DECIMAL', label: 'Decimal' },
				{ id: 'BOOLEAN', label: 'Boolean' },
				{ id: 'DATE', label: 'Date' },
				{ id: 'NAME', label: 'Name' },
				{ id: 'PATH', label: 'Path' },
				{ id: 'URI', label: 'URI' },
				{ id: 'BINARY', label: 'Binary' },
				{ id: 'REFERENCE', label: 'Reference' },
				{ id: 'WEAKREFERENCE', label: 'WeakReference' },
			],
			// Preview image error state
			previewImageError: false,
			// The provider's embedded viewer of the cloud file shown, when it has one
			// (an Office document in OneDrive); '' otherwise. Asked for on each
			// target, as the URL is short-lived.
			cloudPreviewURL: '',
			// Video / audio preview: set when the browser cannot play the file
			// (the preview then falls back to the icon), and what the browser
			// read from the file's header once the player loaded it.
			previewMediaError: false,
			previewMedia: {
				duration: 0,
				width: 0,
				height: 0,
				playing: false,
			},
			// Properties section. `propEditorItems` (below) is the one list the
			// section shows and edits.
			propEditorFilter: '' as string,
			propEditorErrorFilter: '' as '' | 'mismatch' | 'choice' | 'validation',
			// Access control section: the effective policies, nearest first.
			detailACL: [] as { path: string; entries: { principal: any; privileges: string[]; allow: boolean }[] }[],
			detailACLLoading: false,
			detailACLError: '',
			// Version history sub-view
			detailVersionHistoryVisible: false,
			// Quick action (lock / version control) state. actionConfirm holds
			// the id of the action awaiting confirmation in the confirmation
			// dialog ('uncheckout', 'unlock'; '' = none).
			actionBusy: false,
			actionErrorMessage: '',
			actionConfirm: '' as string,
			// Version history dialog state. confirmVersionName holds the version
			// awaiting restore confirmation ('' = none). loadedPath is the path
			// `versions` was read for, so a refresh of the same node replaces
			// the list in place. labelEdit.versionName is the version whose
			// label input is open ('' = none); moveFrom names the version that
			// holds the typed label while moving it awaits the user's answer.
			versionHistoryDialog: {
				visible: false,
				item: null as any,
				versions: [] as { name: string; created: string; predecessors: string[]; successors: string[]; createdBy?: string; createdByDisplayName?: string | null; labels?: string[] }[],
				baseVersionName: '',
				confirmVersionName: '',
				isLoading: false,
				errorMessage: '',
				loadedPath: '',
				labelEdit: { versionName: '', value: '', moveFrom: '', error: '' },
				labelBusy: false,
			},
			// Access control editing. pendingEntries is the item's own entries as
			// the section shows them and originalEntries what the server holds;
			// they differ while a change is unsaved. The dialog works on
			// draftEntries and hands them over on "Change".
			aclDialog: {
				visible: false,
				isSaving: false,
				errorMessage: '',
				draftEntries: [] as { key: number; principal: any; privileges: string[]; allow: boolean }[],
				pendingEntries: [] as { key: number; principal: any; privileges: string[]; allow: boolean }[],
				originalEntries: [] as { key: number; principal: any; privileges: string[]; allow: boolean }[],
				addEntry: {
					visible: false,
					allow: true,
					principal: '',
					principalIsGroup: false,
					principalIsRole: false,
					principalDisplayName: '' as string,
					privileges: [] as string[],
					searchKeyword: '',
					searchResults: [] as { identifier: string; isGroup: boolean; isRole?: boolean; isService?: boolean; displayName?: string | null }[],
					isSearching: false,
					errorMessage: '',
				},
			},
			aclSearchDebounceTimer: null as ReturnType<typeof setTimeout> | null,
			// Properties: the list and its unsaved changes. Each item carries its
			// stored value (original*) and its current one; isModified / isNew /
			// isDeleted mark what is not saved yet.
			propEditorSchemaKey: '' as string,
			propEditorItems: [] as any[],
			propEditorLoading: false,
			propEditorError: '',
			propEditorEditingName: null as string | null,
			propEditorEditType: 'STRING',
			propEditorEditIsArray: false,
			propEditorEditIsArrayLocked: false,
			propEditorEditInput: '',
			propEditorEditValues: [] as string[],
			propEditorEditNewChip: '',
			propEditorNewName: '',
			propEditorNewType: 'STRING',
			propEditorSaving: false,
			propEditorSaveError: '',
			// Property dialog. 'edit' works on the property named by
			// propEditorEditingName, 'add' on a draft built from
			// propEditorNewName / propEditorNewType. schemaMatchKey is the key of
			// the schema property a new name matches ('' = none); its type then
			// comes from the schema.
			propDialog: {
				visible: false,
				mode: 'edit' as 'edit' | 'add',
				saving: false,
				errorMessage: '',
				schemaMatchKey: '',
			},
			// Query-based reference selection
			propEditorQueryItems: [] as { value: string; label: string }[],
			propEditorQueryLoading: false,
			propEditorQueryConfig: null as { xpath: string; labelKey: string } | null,
			propEditorQueryCache: {} as Record<string, { value: string; label: string }[]>,
			// Reference property edit: display paths alongside UUID values
			propEditorEditDisplayValue: '' as string,
			propEditorEditDisplayValues: [] as string[],
			// Reference property drop zone tracking
			refDragOverProp: null as string | null,
			// Binary property inline editing state
			binaryEditIsUploading: false,
			binaryEditProgress: 0,
			binaryEditFileName: '',
			binaryEditFileSizeFormatted: '',
			binaryEditFileNames: [] as string[],
			binaryEditFileSizesFormatted: [] as string[],
			binaryEditServerItems: [] as { mimeType: string; sizeFormatted: string; downloadURL: string }[],
			binaryEditPreviewURL: '',
			binaryEditPreviewURLs: [] as string[],
			binaryEditFileMimeTypes: [] as string[],
			binaryEditDragOver: false,
			binaryEditArrayDragOver: null as number | null,
			// MIME type inline editor state
			mimeTypeEditing: false,
			mimeTypeInput: '',
			mimeTypeSuggestions: [] as { mimeType: string; description: string }[],
			mimeTypeSaving: false,
			mimeTypeHighlightIndex: -1,
			// Encoding inline editor state
			encodingEditing: false,
			encodingInput: '',
			encodingSuggestions: [] as { name: string; description: string }[],
			encodingSaving: false,
			encodingHighlightIndex: -1,
			// Color / tags (mi:color, mi:tags) editor state. `knownTags` is the
			// tags in use across the files the user can read, loaded on the
			// first suggestion and refreshed after a tag is added.
			labelsSaving: false,
			tagInput: '',
			tagSuggestions: [] as string[],
			tagHighlightIndex: -1,
			knownTags: null as string[] | null,
			// CodeMirror structured-text editor state
			cmEditor: null as EditorView | null,
			cmLanguageCompartment: null as Compartment | null,
			cmThemeCompartment: null as Compartment | null,
			cmEditorType: '' as string,
			cmExpanded: false,
			cmPreview: false,
			cmPreviewHtml: '' as string,
			cmEscHandler: null as ((e: KeyboardEvent) => void) | null,
			cmSearchVisible: false,
			cmSearchTerm: '' as string,
			cmReplaceTerm: '' as string,
			cmSearchCaseSensitive: false,
			cmSearchRegex: false,
			cmSearchWholeWord: false,
			cmSearchNotFound: false,
		};
	},
	computed: {
		// Resolved single target. Null when nothing is selected or when the
		// caller passed an array (multi-selection).
		singleTarget(this: any): any {
			const t = this.target;
			if (!t) return null;
			if (Array.isArray(t)) return t.length === 1 ? t[0] : null;
			return t;
		},
		// Whether the user can release the lock of the target, as the server
		// decides (JcrLockManager): the owner can, and an administrator on the
		// owner's behalf unless the lock belongs to a session.
		canUnlock(this: any): boolean {
			const target = this.singleTarget;
			if (!target?.isLocked) return false;
			const info = target.lockInfo;
			if (info?.isLockOwner) return true;
			return !!(window.parent as any)?.Webtop?.currentUser?.isAdmin && !info?.isSessionScoped;
		},
		multiTargets(this: any): any[] {
			const t = this.target;
			return Array.isArray(t) && t.length > 1 ? t : [];
		},
		// Frozen `item` snapshot exposed to schema scripts as ctx.item. Null when
		// there is no single target (multi-selection or empty selection).
		scriptItem(this: any): ScriptItem | null {
			return buildScriptItem(this.singleTarget);
		},
		// Whether to show the "Open File/Folder" action button. Hosts that have
		// the item open already (e.g. text-editor) pass viewOptions.showOpenItem
		// = false to hide it. Defaults to shown.
		showOpenAction(this: any): boolean {
			return this.viewOptions?.showOpenItem !== false;
		},
		// Whether the host holds unsaved edits for the target (text-editor's
		// dirty flag). Destructive quick actions warn about discarding them.
		hostHasUnsavedChanges(this: any): boolean {
			return this.viewOptions?.hasUnsavedChanges === true;
		},
		// Title of the version history sub-view, split around the file name
		// ("index.gsp のバージョン履歴") so only the name is shortened in a
		// narrow pane. Without a single item it is the plain title.
		versionHistoryTitle(this: any): { prefix: string; name: string; suffix: string; full: string } {
			const name = this.versionHistoryDialog.item?.name || '';
			if (!name) {
				const title = this.t('webtop.inspector.versionHistory.title', undefined, 'Version History');
				return { prefix: title, name: '', suffix: '', full: title };
			}
			const mark = '\u0001';
			const parts = String(this.t('webtop.inspector.versionHistory.titleFor', { name: mark }, 'Version history of {name}')).split(mark);
			const prefix = parts[0] ?? '';
			const suffix = parts.slice(1).join(name);
			return { prefix, name, suffix, full: prefix + name + suffix };
		},
		// Whether the host has taken the panel over with viewOptions.pane: the
		// node sections and overlays step aside and the `pane` slot shows.
		paneActive(this: any): boolean {
			return !!this.viewOptions?.pane;
		},
		// Whether the Conversation tab is offered: a single file or folder, no
		// host pane, and the host did not turn it off.
		conversationAvailable(this: any): boolean {
			// A cloud entry is not a node of the repository: no conversation hangs off it.
			return !!this.singleTarget?.id && !this.singleTarget?.cloud && !this.paneActive && !this.detailVersionHistoryVisible &&
				this.viewOptions?.conversation !== false && !!this.api?.eventHub;
		},
		conversationShown(this: any): boolean {
			return this.conversationAvailable && this.inspectorTab === 'conversation' && this.conversationReady && !!this.conversationRef;
		},
		// The header title while a host pane is shown: the pane's own title, or
		// the Inspector's when it gives none.
		panelTitle(this: any): string {
			const pane = this.viewOptions?.pane;
			return (pane && typeof pane === 'object' && pane.title) ? String(pane.title) : this.t('webtop.inspector.title');
		},
		// A cloud file the browser cannot show, pictured by the provider's large
		// thumbnail: a Google document, or any cloud file with a thumbnail that is
		// not an image, a video or an audio file itself.
		isSelectedItemCloudThumbnail(this: any): boolean {
			const item = this.singleTarget;
			if (!item || item.isCollection || !item.cloud || !item.cloud.hasThumbnail || this.previewImageError) return false;
			const mimeType = item.mimeType || '';
			return !mimeType.startsWith('image/') && !mimeType.startsWith('video/') && !mimeType.startsWith('audio/');
		},
		cloudThumbnailURL(this: any): string {
			const item = this.singleTarget;
			if (!item?.downloadURL || !item.cloud) return '';
			const base = item.downloadURL.replace(/[?&]attachment$/, '');
			return base + (base.includes('?') ? '&' : '?') + 'thumbnail=large&v=' + encodeURIComponent(item.cloud.etag || '');
		},
		isSelectedItemImage(this: any): boolean {
			const item = this.singleTarget;
			if (!item || item.isCollection || this.previewImageError) return false;
			const mimeType = item.mimeType || '';
			return mimeType.startsWith('image/');
		},
		isSelectedItemVideo(this: any): boolean {
			const item = this.singleTarget;
			if (!item || item.isCollection || this.previewMediaError) return false;
			return (item.mimeType || '').startsWith('video/');
		},
		isSelectedItemAudio(this: any): boolean {
			const item = this.singleTarget;
			if (!item || item.isCollection || this.previewMediaError) return false;
			return (item.mimeType || '').startsWith('audio/');
		},
		// Average bitrate of the previewed media, from the file size and the
		// duration the browser read ('' until both are known). Rendered as kbps
		// below 1 Mbps, Mbps above.
		previewMediaBitrate(this: any): string {
			const item = this.singleTarget;
			const duration = this.previewMedia.duration;
			if (!item || !item.contentLength || !duration) return '';
			const bps = (item.contentLength * 8) / duration;
			if (bps >= 1_000_000) {
				return (bps / 1_000_000).toFixed(1) + ' Mbps';
			}
			return Math.round(bps / 1000) + ' kbps';
		},
		// The swatches of the Color row, in palette order.
		swatchColors(this: any): { key: string; label: string; value: string }[] {
			return SWATCH_COLORS;
		},
		selectedItemPreviewURL(this: any): string {
			const item = this.singleTarget;
			if (!item || !item.downloadURL) return '';
			const base = item.downloadURL.replace(/[?&]attachment$/, '');
			// Pin the preview to the file's last-modified time so overwriting it
			// yields a new URL: the <img> reliably reloads instead of reusing the
			// browser's per-URL in-memory copy. The server also revalidates this
			// URL (ETag / 304), so an unchanged file is not re-downloaded.
			const v = item.lastModified ? new Date(item.lastModified).getTime() : Date.now();
			return base + (base.includes('?') ? '&' : '?') + 'v=' + v;
		},
		selectedFolderCount(this: any): number {
			return this.multiTargets.filter((i: any) => i.isCollection).length;
		},
		selectedFileCount(this: any): number {
			return this.multiTargets.filter((i: any) => !i.isCollection).length;
		},
		selectedTotalSize(this: any): number {
			return this.multiTargets
				.filter((i: any) => !i.isCollection)
				.reduce((sum: number, i: any) => sum + (i.contentLength || 0), 0);
		},
		displayTotalSize(this: any): string {
			if (this.selectedTotalSize === 0) return '';
			// Format size using the same approach as Bytes.format short mode
			const bytes = this.selectedTotalSize;
			const units = ['B', 'KB', 'MB', 'GB', 'TB'];
			let i = 0;
			let n = bytes;
			while (n >= 1024 && i < units.length - 1) { n /= 1024; i++; }
			return `${n.toFixed(i === 0 ? 0 : 1)} ${units[i]}`;
		},
		localTZ(this: any): string {
			const tz = (this.localization as LocalizationSnapshot | undefined)?.timeZone || undefined;
			return new Intl.DateTimeFormat('en', { timeZone: tz, timeZoneName: 'short' })
				.formatToParts(new Date()).find(p => p.type === 'timeZoneName')?.value || '';
		},
		propEditorModifiedCount(this: any): number {
			return (this.propEditorItems as any[]).filter((p: any) => p.isModified || p.isDeleted || p.isNew).length;
		},
		// Properties are stored on a file's jcr:content, which a folder has
		// none of: a folder's properties are shown, not edited.
		canEditProperties(this: any): boolean {
			const item = this.singleTarget;
			return !!item && !item.isCollection;
		},
		// The schemas the pickers offer for the current target: the dataset the
		// row belongs to (when it does), then the workspace's metadata schemas.
		effectiveSchemas(this: any): any[] {
			return this.datasetSchema ? [this.datasetSchema, ...(this.availableSchemas as any[])] : this.availableSchemas;
		},
		propEditorDisplayItems(this: any): any[] {
			const schema = this.propEditorSchema;
			if (!schema) return this.propEditorItems;

			const propMap = new Map<string, any>();
			for (const p of this.propEditorItems as any[]) {
				propMap.set(p.name, p);
			}
			const allPropsRaw = this.propsRawLookup();

			const ordered: any[] = [];
			const matched = new Set<string>();
			for (const schemaProp of schema.properties) {
				const item = propMap.get(schemaProp.key);
				if (item) {
					ordered.push(this.enrichPropItem(item, schemaProp, allPropsRaw));
					matched.add(schemaProp.key);
				}
			}
			for (const p of this.propEditorItems as any[]) {
				if (!matched.has(p.name)) {
					ordered.push(p);
				}
			}
			return ordered;
		},
		// The selected schema, or null.
		propEditorSchema(this: any): any | null {
			if (!this.propEditorSchemaKey) return null;
			return (this.effectiveSchemas as any[]).find((s: any) => s.key === this.propEditorSchemaKey) || null;
		},
		// What the property dialog edits, as a list of one so the template can
		// name it `prop` the way the rows do: the property being edited, or the
		// draft of the one being added. Empty while the dialog is closed.
		propDialogProps(this: any): any[] {
			if (!this.propDialog.visible) return [];
			if (this.propDialog.mode === 'add') {
				const name = (this.propEditorNewName as string).trim();
				const draft = this.buildDraftProp(name);
				const schemaProp = this.findSchemaProp(name);
				const prop = schemaProp ? this.enrichPropItem(draft, schemaProp, this.propsRawLookup()) : draft;
				return [{ ...prop, dialogKey: '+' + prop.type + ':' + (schemaProp ? schemaProp.key : '') }];
			}
			const prop = (this.propEditorDisplayItems as any[]).find((p: any) => p.name === this.propEditorEditingName);
			return prop ? [{ ...prop, dialogKey: '=' + prop.name }] : [];
		},
		propDialogCanApply(this: any): boolean {
			if (this.propDialog.saving || this.binaryEditIsUploading || this.propEditorEditError) return false;
			return this.propDialog.mode === 'edit' || (this.propEditorNewName as string).trim() !== '';
		},
		// The open entry form has its own Add / Cancel; the footer waits for it.
		aclDialogCanApply(this: any): boolean {
			return !this.aclDialog.isSaving && !this.aclDialog.addEntry.visible;
		},
		aclInheritedPolicies(this: any): any[] {
			const item = this.singleTarget;
			if (!item) return [];
			return (this.detailACL as any[]).filter((policy: any) => policy.path !== item.path);
		},
		aclHasChanges(this: any): boolean {
			const pending = this.aclDialog.pendingEntries;
			const original = this.aclDialog.originalEntries;
			if (pending.length !== original.length) return true;
			for (let i = 0; i < pending.length; i++) {
				const p = pending[i];
				const o = original[i];
				if (!o) return true;
				const pID = typeof p.principal === 'object' ? p.principal.id : p.principal;
				const oID = typeof o.principal === 'object' ? o.principal.id : o.principal;
				if (pID !== oID || p.allow !== o.allow) return true;
				if (p.privileges.length !== o.privileges.length) return true;
				const sortedP = [...p.privileges].sort();
				const sortedO = [...o.privileges].sort();
				if (sortedP.some((v, idx) => v !== sortedO[idx])) return true;
			}
			return false;
		},
		filteredPropEditorDisplayItems(this: any): any[] {
			const q = (this.propEditorFilter || '').trim().toLowerCase();
			const errorMode = this.propEditorErrorFilter;
			let items = this.propEditorDisplayItems as any[];
			if (errorMode === 'mismatch') {
				items = items.filter((p: any) => p.typeMismatch);
			} else if (errorMode === 'choice') {
				items = items.filter((p: any) => p.choiceMismatch);
			} else if (errorMode === 'validation') {
				items = items.filter((p: any) => p.validationError);
			}
			if (!q) return items;
			return items.filter((p: any) =>
				p.name.toLowerCase().includes(q) ||
				(p.schemaLabel && String(p.schemaLabel).toLowerCase().includes(q))
			);
		},
		propEditorEditError(this: any): string {
			void (this as any)._i18nTick;
			const prop = (this.propDialogProps as any[])[0];
			if (!prop) return '';
			const isArray = this.propEditorEditIsArray as boolean;
			const values: string[] = isArray
				? [...(this.propEditorEditValues as string[])]
				: [this.propEditorEditInput as string];
			const allPropsRaw = this.propsRawLookup({ name: prop.name, isArray, values });
			const i18nFormat = (err: any): string => {
				const i18n = (window.parent as any)?.Webtop?.i18n;
				if (i18n && typeof i18n.formatValidationError === 'function') {
					return i18n.formatValidationError(err);
				}
				return err.fallbackMessage || err.messageId || 'Validation failed';
			};
			return validatePropertyValues({ ...prop, isArray }, values, allPropsRaw, i18nFormat, this.scriptItem, this.localization?.locale, this.localization?.timeZone, (id, params, fallback) => this.t(id, params, fallback));
		},
		propEditorEditChoiceMismatch(this: any): string {
			const prop = (this.propDialogProps as any[])[0];
			if (!prop || !prop.schemaChoices || prop.schemaChoices.length === 0) return '';
			if (prop.type === 'REFERENCE' || prop.type === 'WEAKREFERENCE') return '';
			const allowed = new Set((prop.schemaChoices as any[]).map((c: any) => String(c.value)));
			const isArray = this.propEditorEditIsArray as boolean;
			const values: string[] = isArray
				? [...(this.propEditorEditValues as string[])]
				: [this.propEditorEditInput as string];
			const offending = values.filter((v) => v != null && String(v).trim() !== '' && !allowed.has(String(v)));
			if (offending.length === 0) return '';
			return offending.length === 1
				? `Value "${offending[0]}" is not one of the defined choices.`
				: `${offending.length} values are not among the defined choices: ${offending.map((v) => `"${v}"`).join(', ')}.`;
		},
		propEditorMissingProperties(this: any): { required: any[]; optional: any[] } {
			const required: any[] = [];
			const optional: any[] = [];
			const schema = this.propEditorSchema;
			if (!schema) return { required, optional };
			const existingNames = new Set<string>();
			for (const p of this.propEditorItems as any[]) {
				if (!p.isDeleted) existingNames.add(p.name);
			}
			for (const sp of schema.properties) {
				if (existingNames.has(sp.key)) continue;
				if (sp.readOnly) continue;
				if (sp.required) required.push(sp);
				else optional.push(sp);
			}
			return { required, optional };
		},
		propEditorIssueCounts(this: any): { mismatch: number; choiceMismatch: number; validation: number; modified: number } {
			const items = this.propEditorDisplayItems as any[];
			let mismatch = 0;
			let choiceMismatch = 0;
			let validation = 0;
			let modified = 0;
			for (const p of items) {
				if (p.typeMismatch) mismatch++;
				if (p.choiceMismatch) choiceMismatch++;
				if (p.validationError) validation++;
				if (p.isModified || p.isNew || p.isDeleted) modified++;
			}
			return { mismatch, choiceMismatch, validation, modified };
		},
	},
	watch: {
		target(this: any, newVal: any, _oldVal: any) {
			// The host hands over a new target object when the node changes as
			// well as when the selection does. Only a different path is a
			// different item: that drops what belongs to the previous one,
			// unsaved changes and open dialogs included.
			const single = Array.isArray(newVal) ? (newVal.length === 1 ? newVal[0] : null) : (newVal || null);
			const path = single?.path || '';
			const samePath = path !== '' && path === this._.targetPath;
			this._.targetPath = path;

			this.cancelMimeTypeEdit?.();
			this.cancelEncodingEdit?.();
			this.previewImageError = false;
			this.resetPreviewMedia();
			this.loadCloudPreview(single);
			this.actionErrorMessage = '';
			this.actionConfirm = '';
			this.versionHistoryDialog.confirmVersionName = '';
			if (!samePath) {
				this.resetSectionState();
			}
			this.resubscribeNodeWatch();
			this.loadDetailData();
			this.onConversationTargetChanged();
		},
		// The confirmation dialog covers the window, like the other dialogs.
		actionConfirm(this: any) {
			this._notifyOverlayState();
		},
		// Host-issued imperative command (open an overlay, etc.). The host
		// bumps a nonce so repeated identical actions still re-trigger.
		command(this: any, newVal: any) {
			this.applyCommand(newVal);
		},
	},
	methods: {
		/**
		 * Reactive i18n lookup for the Inspector. Reads the `localization`
		 * snapshot (passed down as a prop from the host app) so every
		 * `{{ t(...) }}` binding repaints when the user switches language or an
		 * i18n bundle is hot-reloaded. The Inspector runs inside the host app's
		 * iframe, so `translate` resolves the shell's I18nService via
		 * `window.parent.Webtop.i18n` (no instance is needed here).
		 * See composables/use-localization.ts.
		 */
		t(this: any, messageId: string, params?: Record<string, any>, fallback?: string): string {
			return translate(this.localization || createLocalizationSnapshot(), undefined, messageId, params, fallback);
		},
		// =====================================================================
		// Conversation tab
		// =====================================================================

		/**
		 * What the thread needs, built on first use: the Chat service of the
		 * workspace the host works in, the host's event stream and content
		 * service, and whose home uploads go to.
		 */
		conversationServices(this: any): any {
			if (!this.conversationApi) {
				const workspace = this.api.eventHub.workspace;
				this.conversationApi = this.$markRaw({
					chat: new ChatServiceGraphQL(createGraphQLClient(workspace)),
					eventHub: this.api.eventHub,
					systemEventHub: (window.parent as any)?.Webtop?.api?.systemEventHub,
					content: this.api.content,
					workspace,
					userId: (window.parent as any)?.Webtop?.currentUser?.id || '',
				});
			}
			return this.conversationApi;
		},
		showDetailsTab(this: any) {
			this.inspectorTab = 'details';
			this.checkConversationUnread();
		},
		/** Opens the Conversation tab; the thread's template and styles are fetched the first time. */
		async showConversationTab(this: any) {
			const vm = this;
			vm.inspectorTab = 'conversation';
			vm.conversationUnread = false;
			vm.conversationServices();
			vm.syncConversationRef();
			if (vm.conversationReady) return;
			try {
				if (!document.querySelector('link[data-wt-chat-thread]')) {
					const link = document.createElement('link');
					link.rel = 'stylesheet';
					link.href = new URL(`../../components/wt-chat-thread.css?v=${BUILD_VERSION}`, document.baseURI).href;
					link.dataset.wtChatThread = '';
					document.head.appendChild(link);
				}
				await loadChatThreadTemplate();
				vm.conversationReady = true;
			} catch (e) {
				console.warn('[wt-inspector] The conversation could not be shown:', e);
				vm.inspectorTab = 'details';
			}
		},
		/** Points the thread at the target, keeping the reference while the target is the same item. */
		syncConversationRef(this: any) {
			const id = this.singleTarget?.id || '';
			if (!id) {
				this.conversationRef = null;
			} else if (this.conversationRef?.fileId !== id) {
				this.conversationRef = { fileId: id };
			}
		},
		onConversationTargetChanged(this: any) {
			const vm = this;
			vm.syncConversationRef();
			vm.conversationUnread = false;
			if (vm._.conversationTimer) clearTimeout(vm._.conversationTimer);
			// The selection may be moving through a list: ask once it rests.
			vm._.conversationTimer = setTimeout(() => {
				vm._.conversationTimer = null;
				vm.checkConversationUnread();
			}, 400);
		},
		/** Marks the Conversation tab when the target's conversation has messages not yet read. */
		async checkConversationUnread(this: any) {
			const vm = this;
			const id = vm.singleTarget?.id || '';
			if (!id || !vm.conversationAvailable || vm.inspectorTab === 'conversation') return;
			const seq = ++vm._.conversationSeq;
			try {
				const conversation = await vm.conversationServices().chat.getConversation({ fileId: id });
				if (seq !== vm._.conversationSeq || vm.singleTarget?.id !== id) return;
				vm.conversationUnread = vm.inspectorTab !== 'conversation' && chatIsUnread(conversation);
			} catch {
				// No Chat in this workspace, or the item cannot be read: no mark.
				if (seq === vm._.conversationSeq) vm.conversationUnread = false;
			}
		},
		onConversationRead(this: any) {
			this.conversationUnread = false;
		},

		onMounted(this: any, $ctx: any) {
			const vm = this;
			vm._.el = $ctx?.element || null;

			vm._.messageListener = (e: MessageEvent) => {
				if (e.origin !== window.location.origin || e.source !== window.parent) return;
				const type = e.data?.type;
				if (type === 'i18n-bundles-updated') {
					vm._i18nTick = (vm._i18nTick || 0) + 1;
				}
			};
			window.addEventListener('message', vm._.messageListener);
			// The shell's schema cache was read again: the Inspector listens on
			// the shell's document itself (the app windows are not told).
			vm._.shellDocument = (window.parent as any)?.document || null;
			vm._.definitionsListener = () => vm.onSchemasUpdated();
			vm._.shellDocument?.addEventListener(METADATA_DEFINITIONS_CHANGED, vm._.definitionsListener);

			// Close the open dialog or sub-view on Escape. The component owns
			// that state, so it handles its own Escape and stops propagation
			// (capture phase) to keep the host's global Escape handling from
			// also firing. The maximized CodeMirror editor has its own handler.
			vm._.keydownListener = (e: KeyboardEvent) => {
				if (e.key !== 'Escape' || vm.cmExpanded) return;
				if (vm.propDialog.visible) {
					e.preventDefault();
					e.stopPropagation();
					if (!vm.propDialog.saving) vm.closePropDialog();
				} else if (vm.aclDialog.visible) {
					e.preventDefault();
					e.stopPropagation();
					if (vm.aclDialog.isSaving) return;
					if (vm.aclDialog.addEntry.visible) {
						vm.closeAddAclEntryDialog();
					} else {
						vm.closeAclDialog();
					}
				} else if (vm.detailVersionHistoryVisible) {
					// An open label input takes the first Escape (not the one
					// that ends an IME composition).
					if (e.isComposing) return;
					e.preventDefault();
					e.stopPropagation();
					if (vm.versionHistoryDialog.labelEdit.versionName) {
						if (!vm.versionHistoryDialog.labelBusy) vm.cancelVersionLabelEdit();
					} else {
						vm.closeDetailVersionHistory();
					}
				}
			};
			document.addEventListener('keydown', vm._.keydownListener, true);

			vm._.targetPath = vm.singleTarget?.path || '';
			vm.loadAvailableSchemas();
			vm.resubscribeNodeWatch();
			vm.loadDetailData();
			vm.onConversationTargetChanged();
			// Act on a command that was set before the component mounted (e.g.
			// the host opened the panel and asked for the permissions dialog
			// in the same tick).
			vm.applyCommand(vm.command);
		},
		onUnmount(this: any, _$ctx: any) {
			const vm = this;
			if (vm._.nodeWatchUnsubscribe) {
				try { vm._.nodeWatchUnsubscribe(); } catch { /* ignore */ }
				vm._.nodeWatchUnsubscribe = null;
			}
			if (vm._.messageListener) {
				window.removeEventListener('message', vm._.messageListener);
				vm._.messageListener = null;
			}
			if (vm._.definitionsListener) {
				vm._.shellDocument?.removeEventListener(METADATA_DEFINITIONS_CHANGED, vm._.definitionsListener);
				vm._.definitionsListener = null;
			}
			if (vm._.keydownListener) {
				document.removeEventListener('keydown', vm._.keydownListener, true);
				vm._.keydownListener = null;
			}
			if (vm._.conversationTimer) {
				clearTimeout(vm._.conversationTimer);
				vm._.conversationTimer = null;
			}
			if (vm.aclSearchDebounceTimer) {
				clearTimeout(vm.aclSearchDebounceTimer);
				vm.aclSearchDebounceTimer = null;
			}
			vm.closePrincipalSuggestionsPopup();
			vm.destroyCodeMirrorEditor();
			vm.stopSpectrum();
			if (vm._.audioSource) {
				try { vm._.audioSource.disconnect(); } catch { /* ignore */ }
				vm._.audioSource = null;
			}
			if (vm._.audioCtx) {
				try { vm._.audioCtx.close(); } catch { /* ignore */ }
				vm._.audioCtx = null;
				vm._.analyser = null;
				vm._.spectrumData = null;
			}
			vm._.audioEl = null;
			vm._.spectrumCanvas = null;
			if (vm.cmEscHandler) {
				document.removeEventListener('keydown', vm.cmEscHandler, true);
				vm.cmEscHandler = null;
			}
		},
		// Asks the provider for its embedded viewer of an Office document in a
		// drive (Microsoft answers; Google has none and returns null). The answer
		// is dropped when the target moved on meanwhile.
		async loadCloudPreview(this: any, target: any) {
			const vm = this;
			vm.cloudPreviewURL = '';
			const cloud = target?.cloud;
			const api = vm.api?.cloud;
			if (!cloud || !cloud.id || target.isCollection || !api || typeof api.getPreview !== 'function') return;
			if (!isOfficeMimeType(target.mimeType)) return;
			const seq = (vm._.cloudPreviewSeq = (vm._.cloudPreviewSeq || 0) + 1);
			try {
				const url = await api.getPreview(cloud.provider, cloud.driveId, cloud.id);
				if (seq !== vm._.cloudPreviewSeq) return;
				if (url && /^https:\/\//.test(url)) vm.cloudPreviewURL = url;
			} catch {
				/* no preview: the icon stays */
			}
		},
		resubscribeNodeWatch(this: any) {
			const vm = this;
			if (vm._.nodeWatchUnsubscribe) {
				try { vm._.nodeWatchUnsubscribe(); } catch { /* ignore */ }
				vm._.nodeWatchUnsubscribe = null;
			}
			const target = vm.singleTarget;
			if (!target?.path) return;
			// A cloud entry is not a node: there is nothing to watch.
			if (target.cloud) return;
			const eventHub = vm.api?.eventHub;
			if (!eventHub || typeof eventHub.watchNode !== 'function') return;
			vm._.nodeWatchUnsubscribe = eventHub.watchNode(target.path, (_event: any) => {
				vm.onTargetNodeChanged();
			}, false);
		},
		// The node changed on the server. loadDetailData leaves a section with
		// unsaved changes, or with its dialog open, as it is.
		onTargetNodeChanged(this: any) {
			this.loadDetailData();
		},
		onSchemasUpdated(this: any) {
			this.loadAvailableSchemas();
		},
		// Turn the dataset a fetched node belongs to into the schema its row is
		// edited with, and preselect it once per target. The dataset's columns
		// are keyed by their stored property name (`<id>_<key>`), which is what
		// the schema machinery matches node properties against; the label is
		// what the user sees. A folder is the dataset itself, not a row, so it
		// gets no schema.
		applyDataset(this: any, node: Node | null) {
			const vm = this;
			const dataset: Dataset | null | undefined = node && !isFolderNode(node) ? node.dataset : null;
			if (!dataset) {
				vm.datasetSchema = null;
				return;
			}
			const key = 'dataset:' + dataset.id;
			vm.datasetSchema = {
				key,
				label: dataset.label || dataset.id,
				properties: dataset.properties.map((p: DatasetProperty) => ({
					key: p.name,
					label: p.label || p.key,
					type: p.type || 'STRING',
					required: p.required,
					multiple: p.multiple || undefined,
					choices: p.choices.length > 0
						? p.choices.map(c => ({ value: c.value, label: c.label || c.value }))
						: undefined,
					readOnly: false,
				})),
			};
			if (vm._.datasetAutoKey !== key) {
				vm._.datasetAutoKey = key;
				if (!vm.propEditorSchemaKey) vm.propEditorSchemaKey = key;
			}
		},
		loadAvailableSchemas(this: any) {
			const vm = this;
			try {
				const cache = (window.parent as any)?.Webtop?.metadataDefinitions;
				if (!cache || !cache.loaded) return;

				const allDefs = cache.getAllDefinitions();
				const schemas = allDefs.map((def: any) => ({
					key: def.key || '',
					label: def.label || def.key || '',
					properties: (def.properties || []).map((p: any) => ({
						key: p.key || '',
						label: p.label || p.key || '',
						type: p.type || 'STRING',
						required: p.constraints?.required ?? false,
						minLength: p.constraints?.minLength,
						maxLength: p.constraints?.maxLength,
						pattern: p.constraints?.pattern,
						minValue: p.constraints?.minValue,
						maxValue: p.constraints?.maxValue,
						displayFormat: p.uiHint?.displayFormat || undefined,
						choices: (p.constraints?.choices || []).length > 0
							? p.constraints.choices.map((c: any) => ({ value: c.value || '', label: c.label || '' }))
							: undefined,
						readOnly: p.uiHint?.readOnly ?? false,
						multiple: p.constraints?.multiple ?? undefined,
						editorType: p.uiHint?.editorType || undefined,
						rows: p.uiHint?.rows || undefined,
						query: p.constraints?.query?.xpath
							? { xpath: p.constraints.query.xpath, labelKey: p.constraints.query.labelKey || '' }
							: undefined,
						defaultValue: p.behavior?.defaultValue?.value
							? {
								type: p.behavior.defaultValue.type || 'STATIC',
								value: p.behavior.defaultValue.value,
							}
							: undefined,
						validation: p.uiHint?.validation || undefined,
					})),
				}));
				schemas.sort((a: any, b: any) => a.label.localeCompare(b.label));
				vm.availableSchemas = schemas;
				vm.propEditorQueryCache = {};
			} catch {
				// Non-critical
			}
		},
		// Emit helpers. Child→parent communication uses ichigo's $emit, which
		// dispatches a bubbling CustomEvent from the component root; the host
		// binds with @event-name and reads the payload from $event.detail.
		_dispatch(this: any, name: string, detail?: any) {
			this.$emit(name, detail);
		},
		emitOpenItem(this: any, target: any) {
			this._dispatch('open-item', target);
		},
		emitNavigatePath(this: any, path: string) {
			this._dispatch('navigate-path', path);
		},
		// Ask the host to open the folder that contains the given item and
		// reveal (select) the item within it. The host computes the parent
		// path and handles selection.
		emitRevealItem(this: any, target: any) {
			this._dispatch('reveal-item', target);
		},
		// A cloud entry: where the provider shows it, in a new tab.
		openAtProvider(this: any) {
			const url = this.singleTarget?.cloud?.webUrl;
			if (url) window.open(url, '_blank', 'noopener');
		},
		emitRequestClose(this: any) {
			this._dispatch('request-close');
		},
		// Notify the host whenever a dialog or sub-view opens or closes so it
		// can suppress its own global keyboard shortcuts meanwhile.
		_notifyOverlayState(this: any) {
			const open = !!(this.detailVersionHistoryVisible
				|| this.propDialog.visible
				|| this.aclDialog.visible
				|| this.actionConfirm);
			this._dispatch('overlay-changed', open);
		},
		// Apply a host-issued command. Guarded by nonce so the same action can
		// be re-issued (e.g. context menu → Permissions twice in a row).
		applyCommand(this: any, cmd: any) {
			if (!cmd || typeof cmd !== 'object') return;
			if (cmd.nonce != null && cmd.nonce === this._.lastCommandNonce) return;
			this._.lastCommandNonce = cmd.nonce ?? 0;
			switch (cmd.action) {
				case 'version-history':
					this.showDetailVersionHistory();
					break;
				case 'permissions':
					this.openAclDialog();
					break;
				case 'properties':
					this.revealPropertiesSection();
					break;
				case 'close-overlays':
					if (this.detailVersionHistoryVisible) this.closeDetailVersionHistory();
					if (this.aclDialog.visible) this.closeAclDialog();
					if (this.propDialog.visible) this.closePropDialog();
					break;
			}
		},
		// Bring the Properties section into view (the 'properties' command).
		revealPropertiesSection(this: any) {
			const vm = this;
			if (vm.detailVersionHistoryVisible) vm.closeDetailVersionHistory();
			vm.$nextTick(() => {
				const header = vm.$refs.propertiesSection as HTMLElement | undefined;
				header?.scrollIntoView({ block: 'start' });
			});
		},
		// Inline clipboard helper — replaces the host's copyToClipboard().
		async copyPathToClipboard(this: any, event?: MouseEvent) {
			// A cloud entry's path is made of ids; its location as names is what
			// a person can use.
			const path = this.singleTarget?.cloud?.location || this.singleTarget?.path;
			if (!path) return;
			try {
				await navigator.clipboard.writeText(path);
			} catch {
				const textarea = document.createElement('textarea');
				textarea.value = path;
				document.body.appendChild(textarea);
				textarea.select();
				document.execCommand('copy');
				document.body.removeChild(textarea);
			}
			// Visual feedback: swap icon to a checkmark for ~1.5s.
			if (event) {
				const btn = (event.target as HTMLElement).closest('button');
				const icon = btn?.querySelector('i');
				if (btn && icon) {
					const original = icon.className;
					icon.className = 'bi bi-check-lg';
					btn.classList.add('copied');
					setTimeout(() => {
						icon.className = original;
						btn.classList.remove('copied');
					}, 1500);
				}
			}
		},
		// ────────────────────────────────────────────────────────────────────
		// Display helpers (delegated to inspector-utils)
		// ────────────────────────────────────────────────────────────────────
		displaySize(this: any, item: any) { return displaySizeUtil(item); },
		displayType(this: any, item: any) { return displayTypeUtil(item, (id, params, fallback) => this.t(id, params, fallback)); },
		displayEncoding(this: any, item: any) { return displayEncodingUtil(item); },
		getFileIcon(this: any, item: any) { return getFileIconUtil(item); },
		getFileIconClass(this: any, item: any) { return getFileIconClassUtil(item); },
		formatDetailDate(this: any, date: Date | null) {
			const loc = this.localization as LocalizationSnapshot | undefined;
			return formatDetailDateUtil(date, { locale: loc?.locale, timeZone: loc?.timeZone });
		},
		formatVersionDate(this: any, dateString: string) {
			if (!dateString) return '';
			const loc = this.localization as LocalizationSnapshot | undefined;
			return formatDetailDateUtil(new Date(dateString), { locale: loc?.locale, timeZone: loc?.timeZone });
		},
		onPreviewImageError(this: any) {
			this.previewImageError = true;
		},
		// ────────────────────────────────────────────────────────────────────
		// Video / audio preview
		// ────────────────────────────────────────────────────────────────────
		resetPreviewMedia(this: any) {
			this.previewMediaError = false;
			this.previewMedia.duration = 0;
			this.previewMedia.width = 0;
			this.previewMedia.height = 0;
			this.previewMedia.playing = false;
			this.stopSpectrum();
		},
		// loadedmetadata: the browser has read the header. A live stream has an
		// infinite duration, which is not a duration to show.
		onPreviewMediaLoaded(this: any, event: Event) {
			const el = event?.target as HTMLMediaElement | null;
			if (!el) return;
			this.previewMedia.duration = Number.isFinite(el.duration) && el.duration > 0 ? el.duration : 0;
			const video = el as HTMLVideoElement;
			this.previewMedia.width = video.videoWidth || 0;
			this.previewMedia.height = video.videoHeight || 0;
		},
		onPreviewMediaError(this: any) {
			this.previewMediaError = true;
			this.previewMedia.playing = false;
			this.stopSpectrum();
		},
		onPreviewMediaPlay(this: any, event: Event) {
			const el = event?.target as HTMLAudioElement | null;
			this.previewMedia.playing = true;
			if (el) this.connectSpectrum(el);
			this.startSpectrum();
		},
		onPreviewMediaPause(this: any) {
			this.previewMedia.playing = false;
			this.stopSpectrum();
		},
		onPreviewAudioUnmount(this: any) {
			const vm = this;
			vm.previewMedia.playing = false;
			vm.stopSpectrum();
			if (vm._.audioSource) {
				try { vm._.audioSource.disconnect(); } catch { /* ignore */ }
				vm._.audioSource = null;
			}
			vm._.audioEl = null;
		},
		onSpectrumMounted(this: any, $ctx: any) {
			this._.spectrumCanvas = $ctx?.element || null;
			this.drawSpectrumFrame();
		},
		onSpectrumUnmount(this: any) {
			this.stopSpectrum();
			this._.spectrumCanvas = null;
		},
		// Routes the <audio> element through an AnalyserNode. Called on play, so
		// the AudioContext is created inside a user gesture and starts running.
		// When Web Audio is unavailable the element keeps playing on its own,
		// just without the spectrum.
		connectSpectrum(this: any, el: HTMLAudioElement) {
			const vm = this;
			if (vm._.audioEl === el && vm._.audioSource) {
				if (vm._.audioCtx?.state === 'suspended') {
					vm._.audioCtx.resume().catch(() => { /* stays suspended until the next gesture */ });
				}
				return;
			}
			try {
				if (!vm._.audioCtx) {
					const Ctor = window.AudioContext || (window as any).webkitAudioContext;
					if (!Ctor) return;
					vm._.audioCtx = new Ctor();
				}
				const ctx: AudioContext = vm._.audioCtx;
				if (vm._.audioSource) {
					try { vm._.audioSource.disconnect(); } catch { /* ignore */ }
					vm._.audioSource = null;
				}
				if (!vm._.analyser) {
					const analyser = ctx.createAnalyser();
					analyser.fftSize = 256;
					analyser.smoothingTimeConstant = 0.82;
					analyser.connect(ctx.destination);
					vm._.analyser = analyser;
					vm._.spectrumData = new Uint8Array(new ArrayBuffer(analyser.frequencyBinCount));
				}
				const source = ctx.createMediaElementSource(el);
				source.connect(vm._.analyser);
				vm._.audioSource = source;
				vm._.audioEl = el;
				if (ctx.state === 'suspended') {
					ctx.resume().catch(() => { /* stays suspended until the next gesture */ });
				}
			} catch (err) {
				console.warn('[Inspector] Web Audio is unavailable; playing without the spectrum view.', err);
			}
		},
		startSpectrum(this: any) {
			const vm = this;
			if (vm._.spectrumRaf) return;
			const frame = () => {
				vm._.spectrumRaf = 0;
				vm.drawSpectrumFrame();
				if (vm._.spectrumCanvas && vm.previewMedia.playing) {
					vm._.spectrumRaf = requestAnimationFrame(frame);
				}
			};
			vm._.spectrumRaf = requestAnimationFrame(frame);
		},
		stopSpectrum(this: any) {
			const vm = this;
			if (vm._.spectrumRaf) {
				cancelAnimationFrame(vm._.spectrumRaf);
				vm._.spectrumRaf = 0;
			}
			vm.drawSpectrumFrame();
		},
		drawSpectrumFrame(this: any) {
			const vm = this;
			const canvas: HTMLCanvasElement | null = vm._.spectrumCanvas;
			if (!canvas) return;
			const live = vm.previewMedia.playing && vm._.analyser && vm._.spectrumData &&
				vm._.audioEl && !vm._.audioEl.paused;
			if (live) {
				vm._.analyser.getByteFrequencyData(vm._.spectrumData);
				drawSpectrum(canvas, vm._.spectrumData);
			} else {
				drawSpectrum(canvas, null);
			}
		},
		// m:ss, or h:mm:ss from an hour.
		displayDuration(this: any, seconds: number): string {
			const total = Math.round(seconds);
			const h = Math.floor(total / 3600);
			const m = Math.floor((total % 3600) / 60);
			const sec = total % 60;
			const two = (n) => String(n).padStart(2, '0');
			return h > 0 ? h + ':' + two(m) + ':' + two(sec) : m + ':' + two(sec);
		},
		// ────────────────────────────────────────────────────────────────────
		// Main detail loader
		// ────────────────────────────────────────────────────────────────────
		// Loads what the panel shows for the target. A section is left as it is
		// while it holds unsaved changes or its dialog is open, so a node
		// update from the server does not take the user's edits away; saving
		// or discarding loads it again.
		loadDetailData(this: any) {
			const vm = this;
			vm.cancelMimeTypeEdit?.();
			const item = vm.singleTarget;
			if (!item) {
				vm.resetSectionState();
				if (vm.detailVersionHistoryVisible) {
					vm.versionHistoryDialog.item = null;
					vm.versionHistoryDialog.versions = [];
					vm.versionHistoryDialog.isLoading = false;
				}
				return;
			}
			// A cloud entry has no properties, access control or versions of its
			// own to load; its rows come from the target itself.
			if (item.cloud) {
				vm.resetSectionState();
				return;
			}
			if (!vm.propDialog.visible && vm.propEditorModifiedCount === 0) {
				vm.loadPropEditorData(item);
			}
			if (!vm.aclDialog.visible && !vm.aclHasChanges) {
				vm.loadDetailACL(item);
			}
			if (vm.detailVersionHistoryVisible) {
				vm.versionHistoryDialog.item = item;
				if (item.isVersionable) {
					vm.refreshDetailVersionHistory();
				} else {
					vm.versionHistoryDialog.versions = [];
					vm.versionHistoryDialog.isLoading = false;
					vm.versionHistoryDialog.errorMessage = '';
				}
			}
		},
		// Forget what the Properties and Access Control sections hold: their
		// lists, unsaved changes and dialogs. For a new target, or none.
		resetSectionState(this: any) {
			const vm = this;
			if (vm.propDialog.visible) vm.closePropDialog();
			if (vm.aclDialog.visible) vm.closeAclDialog();
			vm._.targetReloadSeq++;
			vm._.aclReloadSeq++;
			vm.releasePropPreviews(vm.propEditorItems);
			vm.propEditorItems = [];
			vm.propEditorLoading = false;
			vm.propEditorError = '';
			vm.propEditorSaveError = '';
			vm.propEditorFilter = '';
			vm.propEditorErrorFilter = '';
			vm.propEditorSchemaKey = '';
			vm.datasetSchema = null;
			vm._.datasetAutoKey = '';
			vm.detailACL = [];
			vm.detailACLLoading = false;
			vm.detailACLError = '';
			vm.aclDialog.pendingEntries = [];
			vm.aclDialog.originalEntries = [];
			vm.aclDialog.errorMessage = '';
		},
		loadDetailACL(this: any, item: any): Promise<void> {
			const vm = this;
			const seq = ++vm._.aclReloadSeq;
			vm.detailACLLoading = true;
			vm.detailACLError = '';
			const load = (async () => {
				try {
					const policies = await vm.api.content.getEffectiveAccessControl(item.path);
					if (seq !== vm._.aclReloadSeq) return;
					vm.detailACL = policies || [];
					vm._syncAclPendingEntries();
				} catch (error: any) {
					if (seq !== vm._.aclReloadSeq) return;
					vm.detailACL = [];
					vm._syncAclPendingEntries();
					vm.detailACLError = error?.message || vm.t('webtop.inspector.acl.loadFailed', undefined, 'Failed to load access control');
				} finally {
					if (seq === vm._.aclReloadSeq) vm.detailACLLoading = false;
				}
			})();
			vm._.aclLoad = load;
			return load;
		},
		// Simple byte formatter (used inside loaders; same shape as Bytes.format short)
		_formatBytes(this: any, bytes: number): string {
			if (bytes == null) return '';
			const units = ['B', 'KB', 'MB', 'GB', 'TB'];
			let i = 0;
			let n = bytes;
			while (n >= 1024 && i < units.length - 1) { n /= 1024; i++; }
			return `${n.toFixed(i === 0 ? 0 : 1)} ${units[i]}`;
		},
		// The current value of every property, by name, as schema scripts read
		// them (ctx.get and friends). `override` stands in for the property
		// being edited in the dialog, whose value is not in the list yet.
		propsRawLookup(this: any, override?: { name: string; isArray: boolean; values: string[] }): Map<string, { value: any; values: any[] }> {
			const map = new Map<string, { value: any; values: any[] }>();
			for (const p of this.propEditorItems as any[]) {
				if (p.isDeleted) continue;
				const val = p.isArray ? (p.currentValues.length > 0 ? p.currentValues[0] : null) : (p.currentValue || null);
				const vals = p.isArray ? [...p.currentValues] : [p.currentValue];
				map.set(p.name, { value: val, values: vals });
			}
			if (override) {
				const values = override.values;
				const val = override.isArray ? (values.length > 0 ? values[0] : null) : (values[0] || null);
				map.set(override.name, { value: val, values: [...values] });
			}
			return map;
		},
		// The schema property of the selected schema with this key, or null.
		findSchemaProp(this: any, key: string): any | null {
			const schema = this.propEditorSchema;
			if (!schema || !key) return null;
			return (schema.properties as any[]).find((p: any) => p.key === key) || null;
		},
		// A property item with what its schema property says about it: label,
		// formatted value, choices, editor hints, constraints, and the
		// mismatch / validation findings.
		enrichPropItem(this: any, item: any, schemaProp: any, allPropsRaw: Map<string, { value: any; values: any[] }>): any {
			let schemaLabel: string | null = schemaProp.label || schemaProp.key;
			let formattedValue: string | null = null;
			let formatError: string | null = null;
			let choiceLabel: string | null = null;
			let choiceLabels: string[] | null = null;

			if (schemaProp.displayFormat) {
				const compatProp = {
					isArray: item.isArray,
					items: item.currentValues || [],
					value: item.currentValue || '',
				};
				try {
					formattedValue = this.executeDisplayFormat(
						schemaProp.displayFormat, compatProp, allPropsRaw, schemaProp.key
					);
				} catch (e: any) {
					formatError = e.message || String(e);
				}
			}

			if (!formattedValue && !formatError && schemaProp.choices && schemaProp.choices.length > 0) {
				const choiceMap = new Map<string, string>();
				for (const c of schemaProp.choices) {
					choiceMap.set(c.value, c.label || c.value);
				}
				if (item.isArray) {
					choiceLabels = (item.currentValues as string[]).map(
						(v: string) => choiceMap.get(v) ?? v
					);
				} else {
					choiceLabel = choiceMap.get(item.currentValue) ?? null;
				}
			}

			const readOnly = schemaProp.readOnly ?? false;
			const schemaMultiple = schemaProp.multiple;
			const editorType = schemaProp.editorType;
			const editorRows = schemaProp.rows;
			const queryConfig = schemaProp.query;

			let enrichedItem = { ...item };
			if (queryConfig && (item.type === 'REFERENCE' || item.type === 'WEAKREFERENCE')) {
				const cached = this.propEditorQueryCache[queryConfig.xpath];
				if (cached) {
					const labelMap = new Map<string, string>();
					for (const qi of cached) {
						labelMap.set(qi.value, qi.label);
					}
					if (item.isArray) {
						enrichedItem.displayValues = (item.currentValues as string[]).map(
							(v: string) => labelMap.get(v) ?? item.displayValues?.[item.currentValues.indexOf(v)] ?? v
						);
					} else {
						enrichedItem.displayValue = labelMap.get(item.currentValue) ?? item.displayValue ?? item.currentValue;
					}
				}
			}

			const schemaChoices = schemaProp.choices;
			const schemaType = schemaProp.type;
			const schemaRequired = schemaProp.required ?? false;
			const schemaMinLength = schemaProp.minLength;
			const schemaMaxLength = schemaProp.maxLength;
			const schemaPattern = schemaProp.pattern;
			const schemaMinValue = schemaProp.minValue;
			const schemaMaxValue = schemaProp.maxValue;
			const schemaValidation = schemaProp.validation;
			const enrichedWithMeta: any = {
				...enrichedItem,
				schemaLabel, formattedValue, formatError, choiceLabel, choiceLabels,
				readOnly, schemaMultiple, editorType, editorRows, queryConfig, schemaChoices,
				schemaType, schemaRequired, schemaMinLength, schemaMaxLength, schemaPattern,
				schemaMinValue, schemaMaxValue, schemaValidation,
			};
			if (schemaType && item.type && item.type !== schemaType
				&& schemaType !== 'BINARY' && schemaType !== 'REFERENCE' && schemaType !== 'WEAKREFERENCE'
				&& item.type !== 'BINARY' && item.type !== 'REFERENCE' && item.type !== 'WEAKREFERENCE') {
				enrichedWithMeta.typeMismatch = true;
				enrichedWithMeta.mismatchMessage = this.t('webtop.inspector.mismatch.type', { stored: item.type, expected: schemaType });
			}
			if (schemaChoices && schemaChoices.length > 0
				&& item.type !== 'REFERENCE' && item.type !== 'WEAKREFERENCE'
				&& schemaType !== 'REFERENCE' && schemaType !== 'WEAKREFERENCE') {
				const allowedValues = new Set(schemaChoices.map((c: any) => String(c.value)));
				const valuesToCheck = item.isArray ? (item.currentValues || []) : [item.currentValue];
				const offending: string[] = [];
				for (const cv of valuesToCheck) {
					if (cv == null || String(cv).trim() === '') continue;
					if (!allowedValues.has(String(cv))) offending.push(String(cv));
				}
				if (offending.length > 0) {
					enrichedWithMeta.choiceMismatch = true;
					enrichedWithMeta.choiceMismatchMessage = offending.length === 1
						? this.t('webtop.inspector.mismatch.choiceOne', { value: offending[0] })
						: this.t('webtop.inspector.mismatch.choiceMany', { count: offending.length, values: offending.map((v) => `"${v}"`).join(', ') });
				}
			}
			void (this as any)._i18nTick;
			const currentValues = item.isArray ? (item.currentValues || []) : [item.currentValue ?? ''];
			const i18nFormat = (err: any): string => {
				const i18n = (window.parent as any)?.Webtop?.i18n;
				if (i18n && typeof i18n.formatValidationError === 'function') {
					return i18n.formatValidationError(err);
				}
				return err.fallbackMessage || err.messageId || this.t('webtop.inspector.validation.failed', undefined, 'Validation failed');
			};
			const validationError = validatePropertyValues(enrichedWithMeta, currentValues, allPropsRaw, i18nFormat, this.scriptItem, this.localization?.locale, this.localization?.timeZone, (id, params, fallback) => this.t(id, params, fallback));
			if (validationError) {
				enrichedWithMeta.validationError = validationError;
			}
			return enrichedWithMeta;
		},
		executeDisplayFormat(this: any, script: string, prop: any, allPropsRaw: Map<string, { value: any; values: any[] }>, propertyName: string): string {
			const isArray = !!prop.isArray;
			const value = isArray
				? (prop.items.length > 0 ? prop.items[0] : null)
				: (prop.value || null);
			const values = isArray ? [...prop.items] : [prop.value];

			// Reading `this.localization` here registers a dependency on the
			// reactive snapshot, so the computeds that call this method
			// (propEditorDisplayItems, propDialogProps) re-evaluate
			// when the user changes Preferences > Localization, and the
			// `displayFormat` script is re-run with the new defaults.
			const loc = this.localization as { locale?: string; timeZone?: string } | undefined;

			const ctx = buildScriptContext({
				allPropsRaw,
				item: this.scriptItem,
				propertyName,
				value,
				values,
				isArray,
				effectiveLocale: loc?.locale,
				effectiveTimeZone: loc?.timeZone,
			});
			const fn = new Function('ctx', script);
			const result = fn(ctx);
			return result == null ? '' : String(result);
		},
		// ────────────────────────────────────────────────────────────────────
		// MIME type inline editor
		// ────────────────────────────────────────────────────────────────────
		startMimeTypeEdit(this: any) {
			const vm = this;
			const item = vm.singleTarget;
			// The type of a cloud entry is the provider's to change.
			if (!item || item.isCollection || item.cloud) return;
			vm.mimeTypeEditing = true;
			vm.mimeTypeInput = item.mimeType || '';
			vm.mimeTypeSaving = false;
			vm.mimeTypeHighlightIndex = -1;
			vm.$nextTick(() => {
				const input = vm.$refs.mimeTypeInput as HTMLInputElement | undefined;
				if (input) {
					input.focus();
					input.select();
				}
				vm.refreshMimeTypeSuggestionsPopup();
			});
		},
		cancelMimeTypeEdit(this: any) {
			this.mimeTypeEditing = false;
			this.mimeTypeInput = '';
			this.mimeTypeSuggestions = [];
			this.mimeTypeHighlightIndex = -1;
			this.closeMimeTypeSuggestionsPopup();
		},
		updateMimeTypeSuggestions(this: any) {
			const vm = this;
			const query = vm.mimeTypeInput.trim();
			if (!query) {
				vm.mimeTypeSuggestions = [];
				vm.mimeTypeHighlightIndex = -1;
				vm.closeMimeTypeSuggestionsPopup();
				return;
			}
			const filtered = MimeTypes.filterMimeTypes(query).slice(0, 20);
			vm.mimeTypeSuggestions = filtered.map((mt: string) => ({
				mimeType: mt,
				description: fileKindNameUtil(mt, (id, params, fallback) => vm.t(id, params, fallback)),
			}));
			vm.mimeTypeHighlightIndex = -1;
			vm.refreshMimeTypeSuggestionsPopup();
		},
		buildMimeTypeSuggestionItems(this: any) {
			const vm = this;
			return vm.mimeTypeSuggestions.map((s: any, i: number) => ({
				id: s.mimeType,
				label: s.mimeType,
				description: s.description,
				highlighted: i === vm.mimeTypeHighlightIndex,
			}));
		},
		refreshMimeTypeSuggestionsPopup(this: any) {
			const vm = this;
			if (vm.mimeTypeSuggestions.length === 0) {
				vm.closeMimeTypeSuggestionsPopup();
				return;
			}
			const items = vm.buildMimeTypeSuggestionItems();
			if (mimeTypePopupHandle) {
				mimeTypePopupHandle.update(items);
				return;
			}
			const input = vm.$refs.mimeTypeInput as HTMLInputElement | undefined;
			const popup = vm.api?.popup;
			if (!input || !popup) return;
			const rect = input.getBoundingClientRect();
			mimeTypePopupHandle = popup.open({
				anchor: rect,
				placement: 'bottom-start',
				minWidth: rect.width,
				maxHeight: 360,
				items,
			});
			mimeTypePopupHandle.result.then((picked: any) => {
				mimeTypePopupHandle = null;
				if (picked == null) return;
				vm.mimeTypeInput = String(picked);
				vm.mimeTypeSuggestions = [];
				vm.mimeTypeHighlightIndex = -1;
				const inp = vm.$refs.mimeTypeInput as HTMLInputElement | undefined;
				inp?.focus();
			});
		},
		closeMimeTypeSuggestionsPopup(this: any) {
			if (mimeTypePopupHandle) {
				mimeTypePopupHandle.close();
				mimeTypePopupHandle = null;
			}
		},
		handleMimeTypeKeydown(this: any, e: KeyboardEvent) {
			const vm = this;
			if (e.key === 'Escape') {
				vm.cancelMimeTypeEdit();
				return;
			}
			if (e.key === 'ArrowDown') {
				e.preventDefault();
				if (vm.mimeTypeSuggestions.length > 0) {
					vm.mimeTypeHighlightIndex = Math.min(
						vm.mimeTypeHighlightIndex + 1,
						vm.mimeTypeSuggestions.length - 1
					);
					vm.refreshMimeTypeSuggestionsPopup();
				}
				return;
			}
			if (e.key === 'ArrowUp') {
				e.preventDefault();
				if (vm.mimeTypeHighlightIndex > 0) {
					vm.mimeTypeHighlightIndex--;
					vm.refreshMimeTypeSuggestionsPopup();
				}
				return;
			}
			if (e.key === 'Enter') {
				e.preventDefault();
				if (vm.mimeTypeHighlightIndex >= 0 && vm.mimeTypeHighlightIndex < vm.mimeTypeSuggestions.length) {
					const picked = vm.mimeTypeSuggestions[vm.mimeTypeHighlightIndex];
					vm.mimeTypeInput = picked.mimeType;
					vm.mimeTypeSuggestions = [];
					vm.mimeTypeHighlightIndex = -1;
					vm.closeMimeTypeSuggestionsPopup();
				} else {
					vm.confirmMimeTypeEdit();
				}
				return;
			}
		},
		async confirmMimeTypeEdit(this: any) {
			const item = this.singleTarget;
			const newMimeType = this.mimeTypeInput.trim();
			if (!item || !newMimeType || newMimeType === item.mimeType) {
				this.cancelMimeTypeEdit();
				return;
			}
			const vm = this;
			vm.mimeTypeSaving = true;
			try {
				const contentService = vm.api.content;
				await contentService.updateMimeType(item.path, newMimeType);
				item.mimeType = newMimeType;
				vm.cancelMimeTypeEdit();
			} catch (err: any) {
				console.error('Failed to update MIME type:', err);
				vm.mimeTypeSaving = false;
			}
		},
		// ────────────────────────────────────────────────────────────────────
		// Encoding inline editor
		// ────────────────────────────────────────────────────────────────────
		startEncodingEdit(this: any) {
			const vm = this;
			const item = vm.singleTarget;
			if (!item || item.isCollection) return;
			vm.encodingEditing = true;
			vm.encodingInput = item.encoding || '';
			vm.encodingSaving = false;
			vm.encodingHighlightIndex = -1;
			vm.$nextTick(() => {
				const input = vm.$refs.encodingInput as HTMLInputElement | undefined;
				if (input) {
					input.focus();
					input.select();
				}
				vm.updateEncodingSuggestions();
			});
		},
		cancelEncodingEdit(this: any) {
			this.encodingEditing = false;
			this.encodingInput = '';
			this.encodingSuggestions = [];
			this.encodingHighlightIndex = -1;
			this.closeEncodingSuggestionsPopup();
		},
		updateEncodingSuggestions(this: any) {
			const vm = this;
			const query = vm.encodingInput.trim();
			const filtered = Encodings.filterEncodings(query).slice(0, 20);
			vm.encodingSuggestions = filtered.map((name: string) => ({
				name,
				description: Encodings.description(name) || name,
			}));
			vm.encodingHighlightIndex = -1;
			vm.refreshEncodingSuggestionsPopup();
		},
		buildEncodingSuggestionItems(this: any) {
			const vm = this;
			return vm.encodingSuggestions.map((s: any, i: number) => ({
				id: s.name,
				label: s.name,
				description: s.description,
				highlighted: i === vm.encodingHighlightIndex,
			}));
		},
		refreshEncodingSuggestionsPopup(this: any) {
			const vm = this;
			if (vm.encodingSuggestions.length === 0) {
				vm.closeEncodingSuggestionsPopup();
				return;
			}
			const items = vm.buildEncodingSuggestionItems();
			if (encodingPopupHandle) {
				encodingPopupHandle.update(items);
				return;
			}
			const input = vm.$refs.encodingInput as HTMLInputElement | undefined;
			const popup = vm.api?.popup;
			if (!input || !popup) return;
			const rect = input.getBoundingClientRect();
			encodingPopupHandle = popup.open({
				anchor: rect,
				placement: 'bottom-start',
				minWidth: rect.width,
				maxHeight: 360,
				items,
			});
			encodingPopupHandle.result.then((picked: any) => {
				encodingPopupHandle = null;
				if (picked == null) return;
				vm.encodingInput = String(picked);
				vm.encodingSuggestions = [];
				vm.encodingHighlightIndex = -1;
				const inp = vm.$refs.encodingInput as HTMLInputElement | undefined;
				inp?.focus();
			});
		},
		closeEncodingSuggestionsPopup(this: any) {
			if (encodingPopupHandle) {
				encodingPopupHandle.close();
				encodingPopupHandle = null;
			}
		},
		handleEncodingKeydown(this: any, e: KeyboardEvent) {
			const vm = this;
			if (e.key === 'Escape') {
				vm.cancelEncodingEdit();
				return;
			}
			if (e.key === 'ArrowDown') {
				e.preventDefault();
				if (vm.encodingSuggestions.length === 0) {
					vm.updateEncodingSuggestions();
					return;
				}
				vm.encodingHighlightIndex = Math.min(
					vm.encodingHighlightIndex + 1,
					vm.encodingSuggestions.length - 1
				);
				vm.refreshEncodingSuggestionsPopup();
				return;
			}
			if (e.key === 'ArrowUp') {
				e.preventDefault();
				if (vm.encodingHighlightIndex > 0) {
					vm.encodingHighlightIndex--;
					vm.refreshEncodingSuggestionsPopup();
				}
				return;
			}
			if (e.key === 'Enter') {
				e.preventDefault();
				if (vm.encodingHighlightIndex >= 0 && vm.encodingHighlightIndex < vm.encodingSuggestions.length) {
					const picked = vm.encodingSuggestions[vm.encodingHighlightIndex];
					vm.encodingInput = picked.name;
					vm.encodingSuggestions = [];
					vm.encodingHighlightIndex = -1;
					vm.closeEncodingSuggestionsPopup();
				} else {
					vm.confirmEncodingEdit();
				}
				return;
			}
		},
		async confirmEncodingEdit(this: any) {
			const item = this.singleTarget;
			const newEncoding = this.encodingInput.trim();
			if (!item) {
				this.cancelEncodingEdit();
				return;
			}
			if (newEncoding === (item.encoding || '')) {
				this.cancelEncodingEdit();
				return;
			}
			const vm = this;
			vm.encodingSaving = true;
			try {
				const contentService = vm.api.content;
				await contentService.updateEncoding(item.path, newEncoding);
				item.encoding = newEncoding;
				vm.cancelEncodingEdit();
			} catch (err: any) {
				console.error('Failed to update encoding:', err);
				vm.encodingSaving = false;
			}
		},
		// ────────────────────────────────────────────────────────────────────
		// Color and tags (mi:color / mi:tags)
		//
		// Both are stored on the file's jcr:content through setProperties, the
		// same way the MIME type is. A cleared value removes the property (the
		// repository refuses an empty multi-value, and the search index has
		// nothing to count for it). The target is patched in place after the
		// save, as the MIME type editor does, so the host's list shows the
		// change at once.
		// ────────────────────────────────────────────────────────────────────
		colorLabel(this: any, key: string): string {
			const swatch = SWATCH_COLORS.find(c => c.key === key);
			return this.t(`webtop.inspector.color.${key}`, undefined, swatch?.label || key);
		},
		orientationLabel(this: any, orientation: string): string {
			return this.t(`webtop.inspector.orientation.${orientation}`, undefined, orientation);
		},
		normalizeTag(this: any, value: string): string {
			const tag = (value || '').replace(/\s+/g, ' ').trim();
			return tag.length > MAX_TAG_LENGTH ? tag.substring(0, MAX_TAG_LENGTH).trim() : tag;
		},
		async setColor(this: any, key: string) {
			const item = this.singleTarget;
			if (!item || item.isCollection || this.labelsSaving) return;
			const color = SWATCH_COLORS.some(c => c.key === key) ? key : '';
			if (color === (item.color || '')) return;
			const value = color ? { stringValue: color } : null;
			await this.saveLabels([{ name: COLOR_PROPERTY, value }], () => { item.color = color; });
		},
		async addTag(this: any, value: string) {
			const item = this.singleTarget;
			const tag = this.normalizeTag(value);
			if (!item || item.isCollection || this.labelsSaving || !tag) return;
			const current: string[] = item.tags || [];
			if (current.includes(tag) || current.length >= MAX_TAGS) return;
			const tags = [...current, tag];
			await this.saveLabels([{ name: TAGS_PROPERTY, value: { stringArrayValue: tags } }], () => { item.tags = tags; });
			// A tag this file introduced is offered on the next file.
			if (this.knownTags && !this.knownTags.includes(tag)) {
				this.knownTags = [...this.knownTags, tag].sort((a, b) => a.localeCompare(b));
			}
		},
		async removeTag(this: any, tag: string) {
			const item = this.singleTarget;
			if (!item || item.isCollection || this.labelsSaving) return;
			const tags = (item.tags || []).filter((t: string) => t !== tag);
			if (tags.length === (item.tags || []).length) return;
			const value = tags.length ? { stringArrayValue: tags } : null;
			await this.saveLabels([{ name: TAGS_PROPERTY, value }], () => { item.tags = tags; });
		},
		async saveLabels(this: any, properties: { name: string; value: any }[], apply: () => void) {
			const item = this.singleTarget;
			const vm = this;
			vm.labelsSaving = true;
			try {
				await vm.api.content.setProperties(item.path, properties);
				apply();
			} catch (err: any) {
				console.error('Failed to update labels:', err);
			} finally {
				vm.labelsSaving = false;
			}
		},
		// The tags in use, for the suggestion popup. Loaded once per panel; a
		// failure (no index, no permission) leaves the popup empty.
		async loadKnownTags(this: any) {
			const vm = this;
			if (vm.knownTags !== null) return;
			vm.knownTags = [];
			try {
				const result = await vm.api.content.xpathFacets(KNOWN_TAGS_STATEMENT);
				const facet = (result.facets || []).find((f: any) => f.dimension === TAGS_PROPERTY);
				const tags = (facet?.entries || []).map((e: any) => String(e.label)).filter((t: string) => t);
				vm.knownTags = tags.sort((a: string, b: string) => a.localeCompare(b));
			} catch (err: any) {
				console.warn('Could not load the tags in use:', err);
			}
			vm.updateTagSuggestions();
		},
		updateTagSuggestions(this: any) {
			const vm = this;
			const item = vm.singleTarget;
			if (!item) return;
			if (vm.knownTags === null) {
				vm.loadKnownTags();
				return;
			}
			const query = vm.tagInput.trim().toLowerCase();
			const taken: string[] = item.tags || [];
			vm.tagSuggestions = (vm.knownTags as string[]).
				filter((t: string) => !taken.includes(t) && (!query || t.toLowerCase().includes(query))).
				slice(0, TAG_SUGGESTIONS);
			vm.tagHighlightIndex = -1;
			vm.refreshTagSuggestionsPopup();
		},
		refreshTagSuggestionsPopup(this: any) {
			const vm = this;
			if (vm.tagSuggestions.length === 0 || document.activeElement !== vm.$refs.tagInput) {
				vm.closeTagSuggestionsPopup();
				return;
			}
			const items = (vm.tagSuggestions as string[]).map((t: string, i: number) => ({
				id: t,
				label: t,
				highlighted: i === vm.tagHighlightIndex,
			}));
			if (tagPopupHandle) {
				tagPopupHandle.update(items);
				return;
			}
			const input = vm.$refs.tagInput as HTMLInputElement | undefined;
			const popup = vm.api?.popup;
			if (!input || !popup) return;
			const rect = input.getBoundingClientRect();
			tagPopupHandle = popup.open({
				anchor: rect,
				placement: 'bottom-start',
				minWidth: Math.max(rect.width, 200),
				maxHeight: 360,
				items,
			});
			tagPopupHandle.result.then((picked: any) => {
				tagPopupHandle = null;
				if (picked == null) return;
				vm.tagInput = '';
				vm.tagSuggestions = [];
				vm.addTag(String(picked));
			});
		},
		closeTagSuggestionsPopup(this: any) {
			if (tagPopupHandle) {
				tagPopupHandle.close();
				tagPopupHandle = null;
			}
		},
		handleTagKeydown(this: any, e: KeyboardEvent) {
			const vm = this;
			if (e.key === 'Escape') {
				vm.closeTagSuggestionsPopup();
				vm.tagInput = '';
				return;
			}
			if (e.key === 'ArrowDown' && vm.tagSuggestions.length) {
				e.preventDefault();
				vm.tagHighlightIndex = Math.min(vm.tagHighlightIndex + 1, vm.tagSuggestions.length - 1);
				vm.refreshTagSuggestionsPopup();
				return;
			}
			if (e.key === 'ArrowUp' && vm.tagSuggestions.length) {
				e.preventDefault();
				vm.tagHighlightIndex = Math.max(vm.tagHighlightIndex - 1, -1);
				vm.refreshTagSuggestionsPopup();
				return;
			}
			if (e.key === 'Enter') {
				e.preventDefault();
				const value = vm.tagHighlightIndex >= 0 ? vm.tagSuggestions[vm.tagHighlightIndex] : vm.tagInput;
				vm.closeTagSuggestionsPopup();
				vm.tagInput = '';
				vm.tagSuggestions = [];
				vm.addTag(value);
			}
		},
		onTagInputBlur(this: any) {
			// Later than the popup's own click, which would otherwise be lost.
			const vm = this;
			setTimeout(() => {
				if (document.activeElement !== vm.$refs.tagInput) {
					vm.closeTagSuggestionsPopup();
				}
			}, 200);
		},
		// ────────────────────────────────────────────────────────────────────
		// Schema picker dropdowns
		// ────────────────────────────────────────────────────────────────────
		async openSchemaPicker(this: any, event: MouseEvent, currentKey: string): Promise<string | undefined> {
			const vm = this;
			const trigger = event.currentTarget as HTMLElement;
			const popup = vm.api?.popup;
			if (!trigger || !popup) return undefined;
			const rect = trigger.getBoundingClientRect();
			const NONE = '__none__';
			const items: any[] = [{
				id: NONE,
				label: vm.t('webtop.inspector.schema.none', undefined, '— No schema —'),
				selected: !currentKey,
			}];
			for (const s of vm.effectiveSchemas as any[]) {
				items.push({
					id: s.key,
					label: s.label,
					selected: s.key === currentKey,
				});
			}
			const handle = popup.open({
				anchor: rect,
				placement: 'bottom-start',
				minWidth: rect.width,
				items,
			});
			const result = await handle.result;
			if (result == null) return undefined;
			return result === NONE ? '' : String(result);
		},
		async openPropEditorSchemaDropdown(this: any, event: MouseEvent) {
			const value = await this.openSchemaPicker(event, this.propEditorSchemaKey);
			if (value === undefined) return;
			this.propEditorSchemaKey = value;
			if (value) this.loadQueriesForSchema(value);
		},
		propEditorSchemaLabel(this: any): string {
			const s = this.propEditorSchema;
			return s ? s.label : '';
		},
		async openPropEditChoicesMultiDropdown(this: any, prop: any, event: MouseEvent) {
			const vm = this;
			const trigger = event.currentTarget as HTMLElement;
			const popup = vm.api?.popup;
			if (!trigger || !popup) return;
			const rect = trigger.getBoundingClientRect();
			const build = () => (prop.schemaChoices as any[]).map((ci: any) => {
				const selected = (vm.propEditorEditValues as string[]).includes(ci.value);
				return {
					id: ci.value,
					label: ci.label || ci.value,
					icon: selected ? 'bi bi-check-square-fill' : 'bi bi-square',
					selected,
				};
			});
			while (true) {
				const handle = popup.open({
					anchor: rect,
					placement: 'bottom-start',
					minWidth: rect.width,
					items: build(),
				});
				const result = await handle.result;
				if (result == null) break;
				const value = String(result);
				const choice = (prop.schemaChoices as any[]).find((c: any) => c.value === value);
				const values = vm.propEditorEditValues as string[];
				const labels = vm.propEditorEditDisplayValues as string[];
				const idx = values.indexOf(value);
				if (idx >= 0) {
					values.splice(idx, 1);
					labels.splice(idx, 1);
				} else {
					values.push(value);
					labels.push(choice ? (choice.label || choice.value) : value);
				}
			}
		},
		propEditChoicesMultiLabel(this: any, prop: any): string {
			const values = this.propEditorEditValues as string[];
			if (!values.length) return this.t('webtop.inspector.select.none', undefined, '— Select —');
			const choices = prop.schemaChoices as any[];
			return values
				.map(v => {
					const c = choices.find(x => x.value === v);
					return c ? (c.label || c.value) : v;
				})
				.join(', ');
		},
		async openPropEditChoicesSingleDropdown(this: any, prop: any, event: MouseEvent) {
			const vm = this;
			const trigger = event.currentTarget as HTMLElement;
			const popup = vm.api?.popup;
			if (!trigger || !popup) return;
			const rect = trigger.getBoundingClientRect();
			const EMPTY = '__empty__';
			const items: any[] = [{
				id: EMPTY,
				label: vm.t('webtop.inspector.select.none', undefined, '— Select —'),
				selected: !vm.propEditorEditInput,
			}];
			for (const ci of prop.schemaChoices as any[]) {
				items.push({
					id: ci.value,
					label: ci.label || ci.value,
					selected: ci.value === vm.propEditorEditInput,
				});
			}
			const handle = popup.open({
				anchor: rect,
				placement: 'bottom-start',
				minWidth: rect.width,
				items,
			});
			const result = await handle.result;
			if (result == null) return;
			vm.propEditorEditInput = result === EMPTY ? '' : String(result);
		},
		propEditChoicesSingleLabel(this: any, prop: any): string {
			const val = this.propEditorEditInput as string;
			if (!val) return this.t('webtop.inspector.select.none', undefined, '— Select —');
			const c = (prop.schemaChoices as any[]).find((x: any) => x.value === val);
			return c ? (c.label || c.value) : val;
		},
		async openPropEditBooleanDropdown(this: any, event: MouseEvent) {
			const vm = this;
			const trigger = event.currentTarget as HTMLElement;
			const popup = vm.api?.popup;
			if (!trigger || !popup) return;
			const rect = trigger.getBoundingClientRect();
			const items = [
				{ id: 'true', label: 'true', selected: vm.propEditorEditInput === 'true' },
				{ id: 'false', label: 'false', selected: vm.propEditorEditInput === 'false' },
			];
			const handle = popup.open({
				anchor: rect,
				placement: 'bottom-start',
				minWidth: rect.width,
				items,
			});
			const result = await handle.result;
			if (result == null) return;
			vm.propEditorEditInput = String(result);
		},
		async openPropEditChipBooleanDropdown(this: any, idx: number, event: MouseEvent) {
			const vm = this;
			const trigger = event.currentTarget as HTMLElement;
			const popup = vm.api?.popup;
			if (!trigger || !popup) return;
			const rect = trigger.getBoundingClientRect();
			const current = (vm.propEditorEditValues as string[])[idx];
			const items = [
				{ id: 'true', label: 'true', selected: current === 'true' },
				{ id: 'false', label: 'false', selected: current === 'false' },
			];
			const handle = popup.open({
				anchor: rect,
				placement: 'bottom-start',
				minWidth: rect.width,
				items,
			});
			const result = await handle.result;
			if (result == null) return;
			vm.updateEditChip(idx, String(result));
		},
		async openPropEditNewTypeDropdown(this: any, event: MouseEvent) {
			const vm = this;
			const trigger = event.currentTarget as HTMLElement;
			const popup = vm.api?.popup;
			if (!trigger || !popup) return;
			const rect = trigger.getBoundingClientRect();
			const items = (vm.propTypeOptions as any[]).map((o: any) => ({
				id: o.id,
				label: vm.t('webtop.inspector.propType.' + o.id, undefined, o.label),
				selected: o.id === vm.propEditorNewType,
			}));
			const handle = popup.open({
				anchor: rect,
				placement: 'bottom-start',
				minWidth: rect.width,
				items,
			});
			const result = await handle.result;
			if (result == null) return;
			vm.propEditorNewType = String(result);
			vm.resetAddEditor();
		},
		propEditNewTypeLabel(this: any): string {
			const o = (this.propTypeOptions as any[]).find((x: any) => x.id === this.propEditorNewType);
			return o ? this.t('webtop.inspector.propType.' + o.id, undefined, o.label) : String(this.propEditorNewType);
		},
		// ────────────────────────────────────────────────────────────────────
		// Version History overlay
		// ────────────────────────────────────────────────────────────────────
		async showDetailVersionHistory(this: any) {
			const vm = this;
			const item = vm.singleTarget;
			if (!item) return;
			if (vm.propDialog.visible) vm.closePropDialog();
			if (vm.aclDialog.visible) vm.closeAclDialog();
			const panel = vm.$refs.detailPanel as HTMLElement | undefined;
			if (panel) panel.scrollTop = 0;
			vm.detailVersionHistoryVisible = true;
			vm.versionHistoryDialog.item = item;
			vm._notifyOverlayState();
			await vm.refreshDetailVersionHistory();
		},
		async refreshDetailVersionHistory(this: any) {
			const vm = this;
			const dialog = vm.versionHistoryDialog;
			const item = dialog.item;
			if (!item) return;
			// A refresh of the node already listed (a node update, a label
			// change) replaces the list in place: the rows, an open label input
			// and a pending restore confirmation stay where they are.
			const inPlace = dialog.loadedPath === item.path && dialog.versions.length > 0;
			if (!inPlace) {
				dialog.versions = [];
				dialog.baseVersionName = '';
				dialog.confirmVersionName = '';
				dialog.loadedPath = '';
				dialog.labelEdit = { versionName: '', value: '', moveFrom: '', error: '' };
			}
			dialog.errorMessage = '';
			dialog.isLoading = true;

			try {
				const contentService = vm.api.content;
				const history = await contentService.getVersionHistory(item.path);
				// The selection moved on while this was loading.
				if (dialog.item?.path !== item.path) return;
				if (history) {
					dialog.versions = (history.edges || []).map((edge: any) => edge.node).reverse();
					dialog.baseVersionName = history.baseVersion?.name || '';
					dialog.loadedPath = item.path;
					if (dialog.labelEdit.versionName && !dialog.versions.some((v: any) => v.name === dialog.labelEdit.versionName)) {
						dialog.labelEdit = { versionName: '', value: '', moveFrom: '', error: '' };
					}
				}
			} catch (error: any) {
				if (dialog.item?.path !== item.path) return;
				dialog.errorMessage = error?.message || vm.t('webtop.inspector.versionHistory.loadFailed', undefined, 'Failed to load version history');
			} finally {
				if (dialog.item?.path === item.path) dialog.isLoading = false;
			}
		},
		closeDetailVersionHistory(this: any) {
			const vm = this;
			vm.detailVersionHistoryVisible = false;
			vm.versionHistoryDialog.item = null;
			vm.versionHistoryDialog.versions = [];
			vm.versionHistoryDialog.baseVersionName = '';
			vm.versionHistoryDialog.confirmVersionName = '';
			vm.versionHistoryDialog.errorMessage = '';
			vm.versionHistoryDialog.isLoading = false;
			vm.versionHistoryDialog.loadedPath = '';
			vm.versionHistoryDialog.labelEdit = { versionName: '', value: '', moveFrom: '', error: '' };
			vm.versionHistoryDialog.labelBusy = false;
			vm._notifyOverlayState();
		},
		isCurrentVersion(this: any, versionName: string) {
			return versionName === this.versionHistoryDialog.baseVersionName;
		},
		// Version labels. A label names one version of the history at a time,
		// so adding one that another version holds asks before moving it.
		startVersionLabelEdit(this: any, versionName: string) {
			const vm = this;
			vm.versionHistoryDialog.labelEdit = { versionName, value: '', moveFrom: '', error: '' };
			vm.focusVersionLabelInput();
		},
		cancelVersionLabelEdit(this: any) {
			this.versionHistoryDialog.labelEdit = { versionName: '', value: '', moveFrom: '', error: '' };
		},
		focusVersionLabelInput(this: any) {
			const vm = this;
			vm.$nextTick(() => {
				const panel = vm.$refs.detailPanel as HTMLElement | undefined;
				(panel?.querySelector('.version-label-input') as HTMLInputElement | null)?.focus();
			});
		},
		// Typing again withdraws the question about moving and the last error.
		onVersionLabelInput(this: any) {
			const edit = this.versionHistoryDialog.labelEdit;
			edit.moveFrom = '';
			edit.error = '';
		},
		handleVersionLabelKeydown(this: any, e: KeyboardEvent) {
			// Enter that confirms an IME conversion is not a commit. Escape is
			// taken by the component's document-level handler.
			if (e.key !== 'Enter' || e.isComposing) return;
			e.preventDefault();
			this.commitVersionLabel(false);
		},
		// Leaving an empty input closes it; typed text stays until it is
		// committed or cancelled.
		onVersionLabelBlur(this: any) {
			const vm = this;
			setTimeout(() => {
				const dialog = vm.versionHistoryDialog;
				if (dialog.labelBusy || !dialog.labelEdit.versionName) return;
				if ((document.activeElement as HTMLElement | null)?.classList?.contains('version-label-input')) return;
				if (!String(dialog.labelEdit.value || '').trim()) vm.cancelVersionLabelEdit();
			}, 200);
		},
		async commitVersionLabel(this: any, move: boolean) {
			const vm = this;
			const dialog = vm.versionHistoryDialog;
			const edit = dialog.labelEdit;
			const item = dialog.item;
			const versionName = edit.versionName;
			if (!item || !versionName || dialog.labelBusy) return;
			const label = String(edit.value || '').trim();
			if (!label) {
				vm.cancelVersionLabelEdit();
				return;
			}
			// The server refuses the same: a label is stored as a name.
			if (label.length > 64 || /[\/:\[\]*|\u0000-\u001f\u007f-\u009f]/.test(label)) {
				edit.error = vm.t('webtop.inspector.versionHistory.labelInvalid', undefined, 'A label can be up to 64 characters long and cannot contain / : [ ] * |');
				return;
			}
			const holder = dialog.versions.find((v: any) => (v.labels || []).includes(label));
			if (holder && holder.name === versionName) {
				edit.value = '';
				return;
			}
			if (holder && !move) {
				edit.moveFrom = holder.name;
				return;
			}
			dialog.labelBusy = true;
			edit.error = '';
			try {
				await vm.api.content.addVersionLabel(item.path, versionName, label, !!holder);
				edit.value = '';
				edit.moveFrom = '';
				await vm.refreshDetailVersionHistory();
			} catch (error: any) {
				edit.moveFrom = '';
				edit.error = error?.message || vm.t('webtop.inspector.versionHistory.labelAddFailed', undefined, 'Failed to add the label');
			} finally {
				dialog.labelBusy = false;
				if (dialog.labelEdit.versionName) vm.focusVersionLabelInput();
			}
		},
		async removeVersionLabel(this: any, label: string) {
			const vm = this;
			const dialog = vm.versionHistoryDialog;
			const item = dialog.item;
			if (!item || !label || dialog.labelBusy) return;
			dialog.labelBusy = true;
			dialog.errorMessage = '';
			try {
				await vm.api.content.removeVersionLabel(item.path, label);
				await vm.refreshDetailVersionHistory();
			} catch (error: any) {
				dialog.errorMessage = error?.message || vm.t('webtop.inspector.versionHistory.labelRemoveFailed', undefined, 'Failed to remove the label');
			} finally {
				dialog.labelBusy = false;
			}
		},
		// Restoring rewrites the node's stored content, so it always goes
		// through a confirmation dialog first (with an extra warning when the
		// host reports unsaved edits — see viewOptions.hasUnsavedChanges).
		requestRestoreVersion(this: any, versionName: string) {
			this.versionHistoryDialog.confirmVersionName = versionName;
		},
		cancelRestoreVersion(this: any) {
			this.versionHistoryDialog.confirmVersionName = '';
		},
		async restoreVersion(this: any, versionName: string) {
			const vm = this;
			const item = vm.versionHistoryDialog.item;
			if (!item || !versionName) return;
			vm.versionHistoryDialog.confirmVersionName = '';
			vm.versionHistoryDialog.isLoading = true;
			vm.versionHistoryDialog.errorMessage = '';
			try {
				const contentService = vm.api.content;
				await contentService.restoreVersion(item.path, versionName);
				// Tell the host the stored content changed so an open editor can
				// reload it (the user already confirmed discarding local edits).
				vm._dispatch('content-reverted', { target: item, reason: 'restore', versionName });
				// Refresh both the version listing and detail data
				await vm.refreshDetailVersionHistory();
				vm.loadDetailData();
			} catch (error: any) {
				vm.versionHistoryDialog.errorMessage = error?.message || vm.t('webtop.inspector.versionHistory.restoreFailed', undefined, 'Failed to restore version');
				vm.versionHistoryDialog.isLoading = false;
			}
		},
		// ────────────────────────────────────────────────────────────────────
		// Quick actions (lock / version control)
		//
		// Mirrors the content-browser context menu so hosts without one
		// (text-editor) can still operate on the target. The mutations
		// themselves refresh nothing here: the SSE node update stream notifies
		// both this panel and the host, which rebuilds the `target` prop.
		// ────────────────────────────────────────────────────────────────────
		async _runQuickAction(this: any, run: (path: string) => Promise<any>, failureMessage: string): Promise<boolean> {
			const vm = this;
			const item = vm.singleTarget;
			if (!item?.path || vm.actionBusy) return false;
			vm.actionBusy = true;
			vm.actionErrorMessage = '';
			try {
				await run(item.path);
				return true;
			} catch (error: any) {
				vm.actionErrorMessage = error?.message || failureMessage;
				return false;
			} finally {
				vm.actionBusy = false;
			}
		},
		actionLock(this: any) {
			const vm = this;
			// A file is always locked deep, so its content is covered; a folder
			// shallow, as the content browser's plain "Lock" does.
			const isDeep = !vm.singleTarget?.isCollection;
			vm._runQuickAction(
				(path: string) => vm.api.content.lockNode(path, { isDeep }),
				vm.t('webtop.inspector.action.lockFailed', undefined, 'Failed to lock'),
			);
		},
		// Unlocks right away when the user holds the lock; another user's lock
		// is confirmed via a dialog first.
		requestUnlock(this: any) {
			if (!this.canUnlock) return;
			if (this.singleTarget?.lockInfo?.isLockOwner) {
				this.actionUnlock();
				return;
			}
			this.actionErrorMessage = '';
			this.actionConfirm = 'unlock';
		},
		actionUnlock(this: any) {
			const vm = this;
			vm.actionConfirm = '';
			vm._runQuickAction(
				(path: string) => vm.api.content.unlockNode(path),
				vm.t('webtop.inspector.action.unlockFailed', undefined, 'Failed to unlock'),
			);
		},
		actionEnableVersionControl(this: any) {
			const vm = this;
			vm._runQuickAction(
				(path: string) => vm.api.content.addVersionControl(path),
				vm.t('webtop.inspector.action.enableVersionControlFailed', undefined, 'Failed to enable version control'),
			);
		},
		actionCheckout(this: any) {
			const vm = this;
			vm._runQuickAction(
				(path: string) => vm.api.content.checkout(path),
				vm.t('webtop.inspector.action.checkoutFailed', undefined, 'Failed to checkout'),
			);
		},
		actionCheckin(this: any) {
			const vm = this;
			vm._runQuickAction(
				(path: string) => vm.api.content.checkin(path),
				vm.t('webtop.inspector.action.checkinFailed', undefined, 'Failed to checkin'),
			);
		},
		actionCheckpoint(this: any) {
			const vm = this;
			vm._runQuickAction(
				(path: string) => vm.api.content.checkpoint(path),
				vm.t('webtop.inspector.action.checkpointFailed', undefined, 'Failed to create checkpoint'),
			);
		},
		// Cancel Checkout reverts the stored content to the base version, so it
		// is confirmed via a dialog first, like a version restore.
		requestCancelCheckout(this: any) {
			this.actionErrorMessage = '';
			this.actionConfirm = 'uncheckout';
		},
		dismissActionConfirm(this: any) {
			this.actionConfirm = '';
		},
		async actionCancelCheckout(this: any) {
			const vm = this;
			vm.actionConfirm = '';
			const target = vm.singleTarget;
			const ok = await vm._runQuickAction(
				(path: string) => vm.api.content.uncheckout(path),
				vm.t('webtop.inspector.action.cancelCheckoutFailed', undefined, 'Failed to cancel checkout'),
			);
			if (ok) {
				vm._dispatch('content-reverted', { target, reason: 'uncheckout' });
			}
		},
		// ────────────────────────────────────────────────────────────────────
		// Access control
		// ────────────────────────────────────────────────────────────────────
		// The row menu: a popup against the "…" button. Resolves to the id of
		// the chosen item, or null.
		async openRowMenu(this: any, detail: any, items: any[]): Promise<string | null> {
			const popup = this.api?.popup;
			if (!popup || !detail?.anchor) return null;
			const handle = popup.open({
				anchor: detail.anchor,
				placement: 'bottom-end',
				minWidth: 200,
				items,
			});
			const result = await handle.result;
			return result == null ? null : String(result);
		},
		async openAclOwnMenu(this: any, detail: any) {
			const vm = this;
			const id = await vm.openRowMenu(detail, [
				{ id: 'edit', label: vm.t('webtop.inspector.acl.editMenu', undefined, 'Edit permissions…'), icon: 'bi bi-pencil' },
			]);
			if (id === 'edit') vm.openAclDialog();
		},
		async openAclInheritedMenu(this: any, policy: any, detail: any) {
			const vm = this;
			const id = await vm.openRowMenu(detail, [
				{ id: 'navigate', label: vm.t('webtop.inspector.acl.navigate'), icon: 'bi bi-box-arrow-up-right' },
			]);
			if (id === 'navigate') vm.emitNavigatePath(policy.path);
		},
		_cloneAclEntries(this: any, entries: any[]): any[] {
			return entries.map((e: any) => ({
				key: ++aclEntrySeq,
				principal: e.principal,
				privileges: [...e.privileges],
				allow: e.allow,
			}));
		},
		// Takes the item's own entries from the loaded policies as both the
		// stored and the shown state.
		_syncAclPendingEntries(this: any) {
			const vm = this;
			const item = vm.singleTarget;
			const own = item ? (vm.detailACL as any[]).find((policy: any) => policy.path === item.path) : null;
			const entries = own?.entries || [];
			vm.aclDialog.pendingEntries = vm._cloneAclEntries(entries);
			vm.aclDialog.originalEntries = vm._cloneAclEntries(entries);
		},
		async openAclDialog(this: any) {
			const vm = this;
			const item = vm.singleTarget;
			if (!item) return;
			if (vm.propDialog.visible) vm.closePropDialog();
			if (vm.detailVersionHistoryVisible) vm.closeDetailVersionHistory();
			// The entries must be there before they are copied.
			if (vm._.aclLoad) {
				try { await vm._.aclLoad; } catch { /* shown by the section */ }
			}
			if (vm.singleTarget?.path !== item.path) return;
			vm.aclDialog.isSaving = false;
			vm.aclDialog.errorMessage = '';
			vm.aclDialog.draftEntries = vm._cloneAclEntries(vm.aclDialog.pendingEntries);
			vm.closeAddAclEntryDialog();
			vm.aclDialog.visible = true;
			vm._notifyOverlayState();
		},
		closeAclDialog(this: any) {
			const vm = this;
			vm.aclDialog.visible = false;
			vm.aclDialog.isSaving = false;
			vm.aclDialog.errorMessage = '';
			vm.aclDialog.draftEntries = [];
			vm.closeAddAclEntryDialog();
			if (vm.aclSearchDebounceTimer) {
				clearTimeout(vm.aclSearchDebounceTimer);
				vm.aclSearchDebounceTimer = null;
			}
			vm._notifyOverlayState();
		},
		showAddAclEntryDialog(this: any) {
			const vm = this;
			vm.aclDialog.addEntry.visible = true;
			vm.aclDialog.addEntry.allow = true;
			vm.aclDialog.addEntry.principal = '';
			vm.aclDialog.addEntry.principalIsGroup = false;
			vm.aclDialog.addEntry.principalDisplayName = '';
			vm.aclDialog.addEntry.principalIsRole = false;
			vm.aclDialog.addEntry.privileges = [];
			vm.aclDialog.addEntry.searchKeyword = '';
			vm.aclDialog.addEntry.searchResults = [];
			vm.aclDialog.addEntry.isSearching = false;
			vm.aclDialog.addEntry.errorMessage = '';
		},
		closeAddAclEntryDialog(this: any) {
			const vm = this;
			vm.aclDialog.addEntry.visible = false;
			vm.aclDialog.addEntry.principal = '';
			vm.aclDialog.addEntry.principalDisplayName = '';
			vm.aclDialog.addEntry.principalIsRole = false;
			vm.aclDialog.addEntry.privileges = [];
			vm.aclDialog.addEntry.searchKeyword = '';
			vm.aclDialog.addEntry.searchResults = [];
			vm.aclDialog.addEntry.errorMessage = '';
			vm.closePrincipalSuggestionsPopup();
		},
		onAclSearchInput(this: any) {
			const vm = this;
			if (vm.aclSearchDebounceTimer) {
				clearTimeout(vm.aclSearchDebounceTimer);
			}
			vm.aclSearchDebounceTimer = setTimeout(() => {
				vm.searchPrincipals();
			}, 300);
		},
		onAclSearchFocus(this: any) {
			const vm = this;
			if (vm.aclDialog.addEntry.searchResults.length > 0) {
				vm.refreshPrincipalSuggestionsPopup();
			}
		},
		async searchPrincipals(this: any) {
			const vm = this;
			const keyword = vm.aclDialog.addEntry.searchKeyword.trim();
			if (!keyword) {
				vm.aclDialog.addEntry.searchResults = [];
				vm.closePrincipalSuggestionsPopup();
				return;
			}

			vm.aclDialog.addEntry.isSearching = true;
			try {
				const contentService = vm.api.content;
				vm.aclDialog.addEntry.searchResults = await contentService.searchPrincipals(keyword, 0, 20);
				vm.refreshPrincipalSuggestionsPopup();
			} catch (error: any) {
				vm.aclDialog.addEntry.searchResults = [];
				vm.closePrincipalSuggestionsPopup();
			} finally {
				vm.aclDialog.addEntry.isSearching = false;
			}
		},
		buildPrincipalSuggestionItems(this: any) {
			const vm = this;
			return (vm.aclDialog.addEntry.searchResults as any[]).map(r => {
				const kindLabel = r.isRole
					? 'Role'
					: r.isService
						? (r.isGroup ? 'Service Group' : 'Service User')
						: (r.isGroup ? 'Group' : 'User');
				const description = r.displayName
					? `${kindLabel} · ${r.identifier}`
					: kindLabel;
				return {
					id: r.identifier,
					label: r.displayName || r.identifier,
					description,
					icon: r.isRole ? 'bi bi-person-badge' : (r.isGroup ? 'bi bi-people' : 'bi bi-person'),
				};
			});
		},
		refreshPrincipalSuggestionsPopup(this: any) {
			const vm = this;
			const results = vm.aclDialog.addEntry.searchResults as any[];
			if (results.length === 0) {
				vm.closePrincipalSuggestionsPopup();
				return;
			}
			const items = vm.buildPrincipalSuggestionItems();
			if (principalPopupHandle) {
				principalPopupHandle.update(items);
				return;
			}
			const input = vm.$refs.aclPrincipalInput as HTMLInputElement | undefined;
			const popup = vm.api?.popup;
			if (!input || !popup) return;
			const rect = input.getBoundingClientRect();
			principalPopupHandle = popup.open({
				anchor: rect,
				placement: 'bottom-start',
				minWidth: rect.width,
				maxHeight: 360,
				items,
			});
			principalPopupHandle.result.then((picked: any) => {
				principalPopupHandle = null;
				if (picked == null) return;
				const match = (vm.aclDialog.addEntry.searchResults as any[])
					.find(r => r.identifier === picked);
				if (match) vm.selectPrincipal(match);
			});
		},
		closePrincipalSuggestionsPopup(this: any) {
			if (principalPopupHandle) {
				principalPopupHandle.close();
				principalPopupHandle = null;
			}
		},
		selectPrincipal(this: any, principal: { identifier: string; isGroup: boolean; isRole?: boolean; isService?: boolean; displayName?: string | null }) {
			const vm = this;
			vm.aclDialog.addEntry.principal = principal.identifier;
			vm.aclDialog.addEntry.principalIsGroup = principal.isGroup;
			vm.aclDialog.addEntry.principalIsRole = !!principal.isRole;
			vm.aclDialog.addEntry.principalDisplayName = principal.displayName || '';
			vm.aclDialog.addEntry.searchKeyword = principal.identifier;
			vm.aclDialog.addEntry.searchResults = [];
			vm.closePrincipalSuggestionsPopup();
		},
		togglePrivilege(this: any, privilege: string) {
			const vm = this;
			const idx = vm.aclDialog.addEntry.privileges.indexOf(privilege);
			if (idx >= 0) {
				vm.aclDialog.addEntry.privileges.splice(idx, 1);
			} else {
				vm.aclDialog.addEntry.privileges.push(privilege);
			}
		},
		// The entry form's Add: puts the entry into the draft.
		submitAclEntry(this: any) {
			const vm = this;
			const { principal, privileges, allow, principalDisplayName } = vm.aclDialog.addEntry;

			if (!principal.trim()) {
				vm.aclDialog.addEntry.errorMessage = vm.t('webtop.inspector.acl.principalRequired', undefined, 'Principal is required');
				return;
			}
			if (privileges.length === 0) {
				vm.aclDialog.addEntry.errorMessage = vm.t('webtop.inspector.acl.privilegeRequired', undefined, 'At least one privilege is required');
				return;
			}

			vm.aclDialog.draftEntries.push({
				key: ++aclEntrySeq,
				principal: { id: principal.trim(), displayName: principalDisplayName || null, isGroup: vm.aclDialog.addEntry.principalIsGroup, isRole: vm.aclDialog.addEntry.principalIsRole },
				privileges: [...privileges],
				allow,
			});
			vm.closeAddAclEntryDialog();
		},
		deleteAclEntry(this: any, index: number) {
			this.aclDialog.draftEntries.splice(index, 1);
		},
		// Entries are evaluated in order, the later ones overriding the earlier,
		// so where an entry sits decides what it does.
		moveAclEntry(this: any, index: number, offset: number) {
			const entries = this.aclDialog.draftEntries;
			const to = index + offset;
			if (to < 0 || to >= entries.length) return;
			const [entry] = entries.splice(index, 1);
			entries.splice(to, 0, entry);
		},
		// The dialog's footer. Without `save` the entries go to the section as
		// an unsaved change; with it they are written to the server.
		async applyAclDialog(this: any, save: boolean) {
			const vm = this;
			if (!vm.aclDialogCanApply) return;
			vm.aclDialog.errorMessage = '';
			const entries = vm._cloneAclEntries(vm.aclDialog.draftEntries);
			if (save) {
				if (!(await vm._saveAclEntries(entries))) return;
				vm.closeAclDialog();
				return;
			}
			vm.aclDialog.pendingEntries = entries;
			vm.closeAclDialog();
		},
		// Writes the item's own entries and loads the policies again. False
		// (with aclDialog.errorMessage set) when the server refuses.
		async _saveAclEntries(this: any, pending: any[]): Promise<boolean> {
			const vm = this;
			const item = vm.singleTarget;
			if (!item) return false;
			vm.aclDialog.isSaving = true;
			vm.aclDialog.errorMessage = '';
			try {
				const entries = pending.map((e: any) => ({
					principal: typeof e.principal === 'object' ? e.principal.id : e.principal,
					privileges: e.privileges,
					allow: e.allow,
				}));
				await vm.api.content.setAccessControl(item.path, { entries });
				await vm.loadDetailACL(item);
				return true;
			} catch (error: any) {
				vm.aclDialog.errorMessage = error?.message || vm.t('webtop.inspector.acl.saveFailed', undefined, 'Failed to save access control');
				return false;
			} finally {
				vm.aclDialog.isSaving = false;
			}
		},
		async saveAclChanges(this: any) {
			await this._saveAclEntries(this.aclDialog.pendingEntries);
		},
		discardAclChanges(this: any) {
			const vm = this;
			vm.aclDialog.pendingEntries = vm._cloneAclEntries(vm.aclDialog.originalEntries);
			vm.aclDialog.errorMessage = '';
		},
		// ────────────────────────────────────────────────────────────────────
		// Properties
		// ────────────────────────────────────────────────────────────────────
		propIcon(this: any, prop: any): string {
			const hasChoices = !!(prop.schemaChoices && prop.schemaChoices.length > 0);
			return 'bi ' + (hasChoices ? 'bi-tag' : propertyTypeIcon(prop.type));
		},
		// The line under a row's label: the type, the time zone a date shows
		// in, and the property name where the label is the schema's.
		propMeta(this: any, prop: any): string {
			const parts: string[] = [prop.isArray ? prop.type + '[]' : prop.type];
			if (prop.type === 'DATE') parts.push(this.localTZ);
			if (prop.schemaLabel && prop.schemaLabel !== prop.name) parts.push(prop.name);
			return parts.join(' · ');
		},
		propState(this: any, prop: any): string {
			if (prop.isDeleted) return 'deleted';
			if (prop.validationError) return 'invalid';
			if (prop.isNew) return 'new';
			if (prop.isModified) return 'modified';
			return '';
		},
		propCanEdit(this: any, prop: any): boolean {
			return this.canEditProperties && !prop.readOnly && !prop.isDeleted;
		},
		async openPropertyMenu(this: any, prop: any, detail: any) {
			const vm = this;
			const items = prop.isDeleted
				? [
					{ id: 'restore', label: vm.t('webtop.inspector.propertyEditor.restoreProp'), icon: 'bi bi-arrow-counterclockwise' },
				]
				: [
					{ id: 'edit', label: vm.t('webtop.inspector.properties.editMenu', undefined, 'Edit property…'), icon: 'bi bi-pencil' },
					{ id: 'delete', label: vm.t('webtop.inspector.propertyEditor.deleteProp'), icon: 'bi bi-trash', danger: true },
				];
			const id = await vm.openRowMenu(detail, items);
			switch (id) {
				case 'edit': vm.openEditPropertyDialog(prop); break;
				case 'delete': vm.markPropertyDeleted(prop); break;
				case 'restore': vm.unmarkPropertyDeleted(prop); break;
			}
		},
		// Object URLs made for binary values that were uploaded but are not
		// kept: released with the items that hold them.
		releasePropPreviews(this: any, items: any[]) {
			for (const prop of items) {
				if (prop.binaryPreviewURL) {
					URL.revokeObjectURL(prop.binaryPreviewURL);
				}
				if (prop.binaryPreviewURLs) {
					for (const u of prop.binaryPreviewURLs) { if (u) URL.revokeObjectURL(u); }
				}
			}
		},
		// Loads the target's properties into the list. With `keepPending` the
		// unsaved changes stay on top of what the server returns (all but
		// `exclude`, the property that was just saved).
		async loadPropEditorData(this: any, item: any, options?: { keepPending?: boolean; exclude?: string }) {
			const vm = this;
			if (!item) return;
			const seq = ++vm._.targetReloadSeq;
			const previous = vm.propEditorItems as any[];
			const pending = options?.keepPending
				? previous.filter((p: any) => (p.isModified || p.isDeleted || p.isNew) && p.name !== options.exclude)
				: [];

			vm.propEditorSaveError = '';
			vm.propEditorLoading = true;
			vm.propEditorError = '';

			try {
				const contentService = vm.api.content;
				const node = await contentService.getNode(item.path);
				if (seq !== vm._.targetReloadSeq) return;
				vm.applyDataset(node);
				const systemPrefixes = ['jcr:', 'rep:', 'oak:'];
				const filtered = (node?.properties || []).filter((p: any) =>
					!systemPrefixes.some((prefix: string) => p.name.startsWith(prefix))
				);
				const loaded: any[] = filtered.map((p: any) => {
					const pv = p.propertyValue;
					const isArray = 'values' in pv && Array.isArray(pv.values);
					const type = (pv.type || 'STRING').toUpperCase();
					const origVal = isArray ? '' : String(pv.value ?? '');
					const origVals = isArray ? (pv.values || []).map(String) : [];
					if (type === 'BINARY') {
						if (pv.__typename === 'BinaryPropertyValueArray') {
							const mimeTypeList: string[] = pv.mimeTypes || [];
							const sizeList: number[] = pv.sizes || [];
							const propertyDownloadURLs: string[] = [];
							const sizesFormatted: string[] = sizeList.map((s: number) => vm._formatBytes(s));
							if (node.downloadUrl) {
								const sep = node.downloadUrl.includes('?') ? '&' : '?';
								const baseURL = node.downloadUrl + sep + 'property=' + encodeURIComponent(p.name);
								for (let i = 0; i < mimeTypeList.length; i++) {
									propertyDownloadURLs.push(baseURL + '&index=' + i);
								}
							}
							return {
								name: p.name, type, isArray: true,
								originalValue: '', originalValues: [],
								currentValue: '', currentValues: [],
								displayValue: '', displayValues: [],
								isModified: false, isDeleted: false, isNew: false,
								mimeTypes: mimeTypeList,
								sizes: sizeList,
								sizesFormatted,
								propertyDownloadURLs,
							};
						}
						const mimeType = pv.mimeType || 'application/octet-stream';
						const size = pv.size ?? 0;
						const sizeFormatted = vm._formatBytes(size);
						const isImage = mimeType.startsWith('image/');
						let propertyDownloadURL = '';
						if (node.downloadUrl) {
							const sep = node.downloadUrl.includes('?') ? '&' : '?';
							propertyDownloadURL = node.downloadUrl + sep + 'property=' + encodeURIComponent(p.name);
						}
						return {
							name: p.name, type, isArray: false,
							originalValue: '', originalValues: [],
							currentValue: '', currentValues: [],
							displayValue: '', displayValues: [],
							isModified: false, isDeleted: false, isNew: false,
							mimeType, size, sizeFormatted, isImage, propertyDownloadURL,
						};
					}
					let displayValue = origVal;
					let displayValues = [...origVals];
					if (type === 'REFERENCE' || type === 'WEAKREFERENCE') {
						if (isArray) {
							const paths: (string | null)[] = pv.paths || [];
							displayValues = origVals.map((uuid: string, i: number) => paths[i] || uuid);
						} else {
							displayValue = pv.path || origVal;
						}
					}
					return {
						name: p.name,
						type,
						isArray,
						originalValue: origVal,
						originalValues: origVals,
						currentValue: origVal,
						currentValues: [...origVals],
						displayValue,
						displayValues,
						isModified: false,
						isDeleted: false,
						isNew: false,
					};
				});

				// An unsaved change takes the place of the stored property. One
				// whose property is gone from the server goes with it, unless it
				// is a new property.
				for (const p of pending) {
					const idx = loaded.findIndex((l: any) => l.name === p.name);
					if (idx !== -1) {
						loaded.splice(idx, 1, p);
					} else if (p.isNew) {
						loaded.push(p);
					}
				}
				vm.releasePropPreviews(previous.filter((p: any) => !loaded.includes(p)));
				vm.propEditorItems = loaded;
				if (vm.propEditorSchemaKey) {
					vm.loadQueriesForSchema(vm.propEditorSchemaKey);
				}
			} catch (error: any) {
				if (seq !== vm._.targetReloadSeq) return;
				vm.propEditorError = error?.message || vm.t('webtop.inspector.propertyEditor.loadFailed', undefined, 'Failed to load properties');
			} finally {
				if (seq === vm._.targetReloadSeq) vm.propEditorLoading = false;
			}
		},
		openEditPropertyDialog(this: any, prop: any) {
			const vm = this;
			if (!vm.propCanEdit(prop)) return;
			if (vm.aclDialog.visible) vm.closeAclDialog();
			vm.propDialog.mode = 'edit';
			vm.propDialog.saving = false;
			vm.propDialog.errorMessage = '';
			vm.propDialog.schemaMatchKey = '';
			vm.startEditingProperty(prop);
			vm.propDialog.visible = true;
			vm._notifyOverlayState();
		},
		openAddPropertyDialog(this: any) {
			const vm = this;
			if (!vm.canEditProperties) return;
			if (vm.aclDialog.visible) vm.closeAclDialog();
			vm.propDialog.mode = 'add';
			vm.propDialog.saving = false;
			vm.propDialog.errorMessage = '';
			vm.propEditorNewName = '';
			vm.propEditorNewType = 'STRING';
			vm.resetAddEditor();
			vm.propDialog.visible = true;
			vm._notifyOverlayState();
			vm.$nextTick(() => {
				(vm.$refs.propDialogNameInput as HTMLInputElement | undefined)?.focus();
			});
		},
		closePropDialog(this: any) {
			const vm = this;
			vm.cancelPropertyEdit();
			vm.propDialog.visible = false;
			vm.propDialog.saving = false;
			vm.propDialog.errorMessage = '';
			vm.propDialog.schemaMatchKey = '';
			vm.binaryEditPreviewURL = '';
			vm.binaryEditPreviewURLs = [];
			vm.binaryEditFileMimeTypes = [];
			vm._notifyOverlayState();
		},
		// The item a new property starts as: what the selected schema declares
		// for the name (type, multiplicity, default value), or an empty value
		// of the chosen type.
		buildDraftProp(this: any, name: string): any {
			const vm = this;
			const schemaProp = vm.findSchemaProp(name);
			if (!schemaProp) {
				return {
					name,
					type: vm.propEditorNewType,
					isArray: false,
					originalValue: '',
					originalValues: [],
					currentValue: '',
					currentValues: [],
					isModified: true,
					isDeleted: false,
					isNew: true,
				};
			}
			const draft = vm.buildNewPropItemFromSchema(schemaProp);
			if (schemaProp.defaultValue && schemaProp.defaultValue.type === 'CALCULATED' && schemaProp.defaultValue.value) {
				const result = vm.evaluateCalculatedDefault(schemaProp.defaultValue.value, vm.propsRawLookup(), schemaProp.key);
				if (result != null) {
					if (draft.isArray) draft.currentValues = [result];
					else draft.currentValue = result;
				}
			}
			return draft;
		},
		// 'add' mode: starts the value editor over for the draft, after the
		// type changed or the name began or stopped matching the schema.
		resetAddEditor(this: any) {
			const vm = this;
			const name = (vm.propEditorNewName as string).trim();
			const schemaProp = vm.findSchemaProp(name);
			vm.propDialog.schemaMatchKey = schemaProp ? schemaProp.key : '';
			if (schemaProp) vm.propEditorNewType = schemaProp.type || 'STRING';
			const draft = vm.buildDraftProp(name);
			vm.startEditingProperty(schemaProp ? vm.enrichPropItem(draft, schemaProp, vm.propsRawLookup()) : draft);
			vm.propEditorEditingName = null;
		},
		onPropDialogNameInput(this: any, value: string) {
			const vm = this;
			vm.propEditorNewName = value;
			vm.propDialog.errorMessage = '';
			const schemaProp = vm.findSchemaProp(String(value).trim());
			if ((schemaProp ? schemaProp.key : '') !== vm.propDialog.schemaMatchKey) {
				vm.resetAddEditor();
			}
		},
		// The dialog's footer. Without `save` the property goes to the list as
		// an unsaved change; with it this one property is written to the
		// server, and the other unsaved changes stay as they are.
		async applyPropDialog(this: any, save: boolean) {
			const vm = this;
			const item = vm.singleTarget;
			if (!item || !vm.propDialogCanApply) return;
			vm.propDialog.errorMessage = '';

			let base: any;
			let schemaType: string | undefined;
			if (vm.propDialog.mode === 'add') {
				const name = (vm.propEditorNewName as string).trim();
				if ((vm.propEditorItems as any[]).some((p: any) => p.name === name)) {
					vm.propDialog.errorMessage = vm.t('webtop.inspector.propertyEditor.nameExists', { name }, `A property named "${name}" already exists`);
					return;
				}
				base = vm.buildDraftProp(name);
				schemaType = vm.findSchemaProp(name)?.type;
			} else {
				const name = vm.propEditorEditingName;
				base = (vm.propEditorItems as any[]).find((p: any) => p.name === name);
				if (!base) {
					vm.closePropDialog();
					return;
				}
				schemaType = vm.findSchemaProp(name)?.type;
			}
			const update = vm._buildEditedPropItem(base, schemaType);

			if (save) {
				if (update.isModified || update.isNew) {
					vm.propDialog.saving = true;
					try {
						const result = await vm.api.content.setProperties(item.path, [
							{ name: update.name, value: vm.buildPropertyValueInput(update) },
						]);
						if (result?.errors?.length > 0) {
							vm.propDialog.errorMessage = result.errors.map((e: any) => e.message).join(', ');
							return;
						}
					} catch (error: any) {
						vm.propDialog.errorMessage = error?.message || vm.t('webtop.inspector.propertyEditor.saveFailed', undefined, 'Failed to save properties');
						return;
					} finally {
						vm.propDialog.saving = false;
					}
				}
				vm.closePropDialog();
				await vm.loadPropEditorData(item, { keepPending: true, exclude: update.name });
				return;
			}

			const idx = (vm.propEditorItems as any[]).findIndex((p: any) => p.name === update.name);
			if (idx === -1) {
				(vm.propEditorItems as any[]).push(update);
			} else {
				(vm.propEditorItems as any[]).splice(idx, 1, update);
			}
			vm.closePropDialog();
		},
		startEditingProperty(this: any, prop: any) {
			const vm = this;
			if (prop.isDeleted) return;
			const hasSchemaMultiple = prop.schemaMultiple != null;
			const effectiveIsArray = hasSchemaMultiple ? prop.schemaMultiple : prop.isArray;
			vm.propEditorEditIsArrayLocked = hasSchemaMultiple;

			if (prop.type === 'BINARY') {
				vm.propEditorEditingName = prop.name;
				vm.propEditorEditType = 'BINARY';
				vm.propEditorEditIsArray = effectiveIsArray;
				vm.binaryEditIsUploading = false;
				vm.binaryEditProgress = 0;
				if (prop.isArray && (prop.currentValues as string[]).length > 0) {
					vm.binaryEditServerItems = [];
					vm.propEditorEditValues = [...(prop.currentValues as string[])];
					vm.propEditorEditInput = '';
					vm.binaryEditFileName = '';
					vm.binaryEditFileSizeFormatted = '';
					vm.binaryEditFileNames = [...((prop.binaryFileNames as string[]) || [])];
					vm.binaryEditFileSizesFormatted = [...((prop.binaryFileSizesFormatted as string[]) || [])];
					vm.binaryEditPreviewURLs = [...((prop.binaryPreviewURLs as string[]) || [])];
					vm.binaryEditFileMimeTypes = [...((prop.binaryFileMimeTypes as string[]) || [])];
				} else if (prop.isArray && ((prop.mimeTypes as string[]) || []).length > 0) {
					const mimeTypes: string[] = prop.mimeTypes || [];
					const sizesFormatted: string[] = prop.sizesFormatted || [];
					const dlURLs: string[] = prop.propertyDownloadURLs || [];
					vm.binaryEditServerItems = [];
					vm.propEditorEditValues = mimeTypes.map((_mt: string, i: number) => '__keep:' + i);
					vm.propEditorEditInput = '';
					vm.binaryEditFileName = '';
					vm.binaryEditFileSizeFormatted = '';
					vm.binaryEditFileNames = mimeTypes.map((mt: string) => mt);
					vm.binaryEditFileSizesFormatted = sizesFormatted.map((s: string) => s);
					vm.binaryEditPreviewURLs = dlURLs.map((url: string) => url);
					vm.binaryEditFileMimeTypes = mimeTypes.map((mt: string) => mt);
				} else if (!prop.isArray && prop.currentValue) {
					vm.binaryEditServerItems = [];
					vm.propEditorEditInput = String(prop.currentValue);
					vm.binaryEditFileName = String((prop.binaryFileName as string) || '');
					vm.binaryEditFileSizeFormatted = String((prop.binaryFileSizeFormatted as string) || '');
					vm.binaryEditPreviewURL = String((prop.binaryPreviewURL as string) || '');
					vm.propEditorEditValues = [];
					vm.binaryEditFileNames = [];
					vm.binaryEditFileSizesFormatted = [];
					vm.binaryEditPreviewURLs = [];
					vm.binaryEditFileMimeTypes = [(prop.binaryFileMimeType as string) || ''];
				} else if (!prop.isArray && prop.mimeType) {
					vm.binaryEditServerItems = [];
					vm.propEditorEditInput = '__keep:0';
					vm.binaryEditFileName = prop.mimeType || '';
					vm.binaryEditFileSizeFormatted = prop.sizeFormatted || '';
					vm.binaryEditPreviewURL = prop.propertyDownloadURL || '';
					vm.propEditorEditValues = [];
					vm.binaryEditFileNames = [];
					vm.binaryEditFileSizesFormatted = [];
					vm.binaryEditPreviewURLs = [];
					vm.binaryEditFileMimeTypes = [prop.mimeType || ''];
				} else {
					vm.binaryEditServerItems = [];
					vm.propEditorEditInput = '';
					vm.propEditorEditValues = [];
					vm.binaryEditFileName = '';
					vm.binaryEditFileSizeFormatted = '';
					vm.binaryEditFileNames = [];
					vm.binaryEditFileSizesFormatted = [];
					vm.binaryEditPreviewURLs = [];
					vm.binaryEditFileMimeTypes = [];
				}
				return;
			}
			vm.propEditorEditingName = prop.name;
			vm.propEditorEditType = prop.type;
			vm.propEditorEditIsArray = effectiveIsArray;
			if (effectiveIsArray) {
				vm.propEditorEditValues = [...prop.currentValues];
				vm.propEditorEditInput = '';
			} else {
				// Keep DATE values as the ISO instant in the editor model; the
				// template converts to the wall-clock via toLocalDatetimeInput()
				// against the current preference time zone.
				vm.propEditorEditInput = String(prop.currentValue ?? '');
				vm.propEditorEditValues = [];
			}
			vm.propEditorEditNewChip = '';
			if (prop.type === 'REFERENCE' || prop.type === 'WEAKREFERENCE') {
				if (prop.isArray) {
					vm.propEditorEditDisplayValues = [...(prop.displayValues || [])];
					vm.propEditorEditDisplayValue = '';
				} else {
					vm.propEditorEditDisplayValue = prop.displayValue || '';
					vm.propEditorEditDisplayValues = [];
				}
			} else if (prop.schemaChoices && prop.schemaChoices.length > 0) {
				const choiceMap = new Map<string, string>();
				for (const c of prop.schemaChoices) {
					choiceMap.set(c.value, c.label || c.value);
				}
				if (effectiveIsArray) {
					vm.propEditorEditDisplayValues = (prop.currentValues as string[]).map(
						(v: string) => choiceMap.get(v) ?? v
					);
					vm.propEditorEditDisplayValue = '';
				} else {
					vm.propEditorEditDisplayValue = choiceMap.get(prop.currentValue) ?? prop.currentValue ?? '';
					vm.propEditorEditDisplayValues = [];
				}
			} else {
				vm.propEditorEditDisplayValue = '';
				vm.propEditorEditDisplayValues = [];
			}
			if ((prop.type === 'REFERENCE' || prop.type === 'WEAKREFERENCE') && prop.queryConfig) {
				vm.executeQueryForRef(prop.queryConfig);
			} else {
				vm.propEditorQueryItems = [];
				vm.propEditorQueryConfig = null;
			}
			const isCmType = prop.type === 'STRING' && !effectiveIsArray &&
				(prop.editorType === 'Text Editor' || prop.editorType === 'JSON' || prop.editorType === 'XML' || prop.editorType === 'HTML' || prop.editorType === 'Markdown');
			if (isCmType) {
				vm.cmExpanded = false;
				vm.cmPreview = false;
				vm.cmEditorType = prop.editorType;
				const initWhenReady = (attempts = 0) => {
					const container = document.getElementById('cm-editor-inline');
					if (container) {
						vm.initCodeMirrorEditor('cm-editor-inline', prop.editorType, vm.propEditorEditInput as string);
					} else if (attempts < 20) {
						requestAnimationFrame(() => initWhenReady(attempts + 1));
					}
				};
				vm.$nextTick(() => initWhenReady());
			} else {
				vm.destroyCodeMirrorEditor();
				vm.cmEditorType = '';
				vm.cmExpanded = false;
				vm.cmPreview = false;
			}
		},
		// The item as the value editor leaves it: `source` with the edited
		// value, and with the schema's type where the stored one differs.
		_buildEditedPropItem(this: any, source: any, schemaType?: string): any {
			const vm = this;
			const prop = { ...source };
			let typeChanged = false;
			if (schemaType && schemaType !== prop.type) {
				prop.type = schemaType;
				typeChanged = true;
			}

			const isRef = prop.type === 'REFERENCE' || prop.type === 'WEAKREFERENCE';
			if (vm.propEditorEditIsArray) {
				if (!isRef) {
					const pendingChip = (vm.propEditorEditNewChip as string).trim();
					if (pendingChip) {
						const stored = prop.type === 'DATE'
							? vm.editInputDateToISO(pendingChip)
							: pendingChip;
						(vm.propEditorEditValues as string[]).push(stored);
						vm.propEditorEditNewChip = '';
					}
				}
				const newValues = [...(vm.propEditorEditValues as string[])];
				const changed = typeChanged || JSON.stringify(newValues) !== JSON.stringify(prop.originalValues) || !source.isArray;
				const update: any = {
					...prop,
					isArray: true,
					currentValues: newValues,
					currentValue: '',
					isModified: changed || prop.isNew,
				};
				if (isRef) {
					update.displayValues = [...(vm.propEditorEditDisplayValues as string[])];
				}
				if (prop.type === 'BINARY') {
					update.binaryPreviewURLs = [...(vm.binaryEditPreviewURLs as string[])];
					update.binaryFileNames = [...(vm.binaryEditFileNames as string[])];
					update.binaryFileSizesFormatted = [...(vm.binaryEditFileSizesFormatted as string[])];
					update.binaryFileMimeTypes = [...(vm.binaryEditFileMimeTypes as string[])];
				}
				return update;
			}

			let newValue = vm.propEditorEditInput as string;
			if (prop.type === 'DATE' && newValue) {
				newValue = vm.editInputDateToISO(newValue);
			}
			const isKeptBinary = prop.type === 'BINARY' && typeof newValue === 'string' && newValue.startsWith('__keep:');
			const changed = isKeptBinary ? false : (typeChanged || newValue !== prop.originalValue || source.isArray);
			const update: any = {
				...prop,
				isArray: false,
				currentValue: newValue,
				currentValues: [],
				isModified: changed || prop.isNew,
			};
			if (isRef) {
				update.displayValue = vm.propEditorEditDisplayValue as string;
			}
			if (prop.type === 'BINARY' && newValue) {
				update.binaryPreviewURL = vm.binaryEditPreviewURL as string;
				update.binaryFileName = vm.binaryEditFileName as string;
				update.binaryFileSizeFormatted = vm.binaryEditFileSizeFormatted as string;
				update.binaryFileMimeType = (vm.binaryEditFileMimeTypes as string[])[0] || '';
				// A kept server item carries its download URL in binaryPreviewURL;
				// surface it as propertyDownloadURL so the single read-mode shows a
				// download link (e.g. after converting BINARY[] back to BINARY).
				if (typeof newValue === 'string' && newValue.startsWith('__keep:')) {
					update.propertyDownloadURL = update.binaryPreviewURL;
				}
			}
			return update;
		},
		cancelPropertyEdit(this: any) {
			const vm = this as any;
			vm.propEditorEditingName = null;
			vm.propEditorEditNewChip = '';
			vm.destroyCodeMirrorEditor();
			if (vm.cmEscHandler) {
				document.removeEventListener('keydown', vm.cmEscHandler, true);
				vm.cmEscHandler = null;
			}
			vm.cmExpanded = false;
			vm.cmPreview = false;
		},
		toggleEditArray(this: any) {
			const vm = this;
			const isRef = (vm.propEditorEditType as string) === 'REFERENCE' || (vm.propEditorEditType as string) === 'WEAKREFERENCE';
			const isBinary = (vm.propEditorEditType as string) === 'BINARY';
			vm.propEditorEditIsArray = !vm.propEditorEditIsArray;
			if (isBinary) {
				vm.binaryEditServerItems = [];
				if (vm.propEditorEditIsArray) {
					const singleId = vm.propEditorEditInput as string;
					const singleName = vm.binaryEditFileName as string;
					const singleSize = vm.binaryEditFileSizeFormatted as string;
					const singlePreview = vm.binaryEditPreviewURL as string;
					const singleMime = (vm.binaryEditFileMimeTypes as string[])[0] || '';
					vm.propEditorEditInput = '';
					vm.binaryEditPreviewURL = '';
					vm.binaryEditFileName = '';
					vm.binaryEditFileSizeFormatted = '';
					if (singleId) {
						vm.propEditorEditValues = [singleId];
						vm.binaryEditFileNames = [singleName];
						vm.binaryEditFileSizesFormatted = [singleSize];
						vm.binaryEditPreviewURLs = [singlePreview];
						vm.binaryEditFileMimeTypes = [singleMime];
					} else {
						vm.propEditorEditValues = [];
						vm.binaryEditFileNames = [];
						vm.binaryEditFileSizesFormatted = [];
						vm.binaryEditPreviewURLs = [];
						vm.binaryEditFileMimeTypes = [];
					}
				} else {
					const firstId = (vm.propEditorEditValues as string[])[0] || '';
					const firstName = (vm.binaryEditFileNames as string[])[0] || '';
					const firstSize = (vm.binaryEditFileSizesFormatted as string[])[0] || '';
					const firstPreview = (vm.binaryEditPreviewURLs as string[])[0] || '';
					const firstMime = (vm.binaryEditFileMimeTypes as string[])[0] || '';
					for (let i = 1; i < (vm.binaryEditPreviewURLs as string[]).length; i++) {
						const u = (vm.binaryEditPreviewURLs as string[])[i];
						const id = (vm.propEditorEditValues as string[])[i];
						if (u && id && !id.startsWith('__keep:')) URL.revokeObjectURL(u);
					}
					vm.propEditorEditInput = firstId;
					vm.binaryEditFileName = firstName;
					vm.binaryEditFileSizeFormatted = firstSize;
					vm.binaryEditPreviewURL = firstPreview;
					vm.propEditorEditValues = [];
					vm.binaryEditFileNames = [];
					vm.binaryEditFileSizesFormatted = [];
					vm.binaryEditPreviewURLs = [];
					vm.binaryEditFileMimeTypes = [firstMime];
				}
				return;
			}
			if (vm.propEditorEditIsArray) {
				if (isRef) {
					const uuid = vm.propEditorEditInput as string;
					const disp = vm.propEditorEditDisplayValue as string;
					vm.propEditorEditValues = uuid ? [uuid] : [];
					vm.propEditorEditDisplayValues = disp ? [disp] : [];
					vm.propEditorEditInput = '';
					vm.propEditorEditDisplayValue = '';
				} else {
					const singleVal = vm.propEditorEditInput as string;
					let storedVal = singleVal;
					if ((vm.propEditorEditType as string) === 'DATE' && singleVal) {
						storedVal = vm.editInputDateToISO(singleVal);
					}
					vm.propEditorEditValues = storedVal ? [storedVal] : [];
					vm.propEditorEditInput = '';
				}
			} else {
				if (isRef) {
					const firstUUID = (vm.propEditorEditValues as string[]).length > 0 ? (vm.propEditorEditValues as string[])[0] : '';
					const firstDisp = (vm.propEditorEditDisplayValues as string[]).length > 0 ? (vm.propEditorEditDisplayValues as string[])[0] : '';
					vm.propEditorEditInput = firstUUID;
					vm.propEditorEditDisplayValue = firstDisp;
					vm.propEditorEditValues = [];
					vm.propEditorEditDisplayValues = [];
				} else {
					const firstVal = (vm.propEditorEditValues as string[]).length > 0 ? (vm.propEditorEditValues as string[])[0] : '';
					if ((vm.propEditorEditType as string) === 'DATE' && firstVal) {
						vm.propEditorEditInput = vm.toLocalDatetimeInput(firstVal);
					} else {
						vm.propEditorEditInput = firstVal;
					}
					vm.propEditorEditValues = [];
				}
			}
		},
		addEditChip(this: any) {
			const type = this.propEditorEditType as string;
			const defaultVal = type === 'BOOLEAN' ? 'true' : '';
			(this.propEditorEditValues as string[]).push(defaultVal);
		},
		updateEditChip(this: any, idx: number, val: string) {
			(this.propEditorEditValues as string[]).splice(idx, 1, val);
		},
		updateEditChipDate(this: any, idx: number, localVal: string) {
			(this.propEditorEditValues as string[]).splice(idx, 1, this.editInputDateToISO(localVal));
		},
		// Interpret a datetime-local wall-clock string as a time in the user's
		// preference time zone and return the absolute ISO instant. Keeping
		// the editor model in ISO means switching TZ while the editor is open
		// re-renders the input via toLocalDatetimeInput() without shifting the
		// stored instant.
		editInputDateToISO(this: any, localVal: string): string {
			if (!localVal) return '';
			const tz = (this.localization as LocalizationSnapshot | undefined)?.timeZone || undefined;
			const d = Dates.fromZonedInputValue(localVal, tz);
			return d && !isNaN(d.getTime()) ? d.toISOString() : localVal;
		},
		removeEditChip(this: any, idx: number) {
			(this.propEditorEditValues as string[]).splice(idx, 1);
		},
		formatDateLocal(this: any, val: string): string {
			if (!val) return val;
			const loc = this.localization as LocalizationSnapshot | undefined;
			return Dates.format(val, {
				format: 'datetime',
				locale: loc?.locale || undefined,
				timeZone: loc?.timeZone || undefined,
			}) || val;
		},
		moveEditChip(this: any, idx: number, dir: number) {
			const arr = this.propEditorEditValues as string[];
			const target = idx + dir;
			if (target < 0 || target >= arr.length) return;
			const tmp = arr[idx];
			arr.splice(idx, 1);
			arr.splice(target, 0, tmp);
		},
		// Runs the queries of a schema's reference properties so the list can
		// show their labels. Fills the cache only: the dialog's query state is
		// executeQueryForRef's.
		async loadQueriesForSchema(this: any, schemaKey: string) {
			const vm = this;
			if (!schemaKey) return;
			const schema = (vm.effectiveSchemas as any[]).find((s: any) => s.key === schemaKey);
			if (!schema) return;
			const promises: Promise<any>[] = [];
			for (const sp of schema.properties) {
				if (sp.query && !vm.propEditorQueryCache[sp.query.xpath]) {
					promises.push(vm.fetchQueryItems(sp.query).catch((e: any) => {
						console.error('Failed to execute query for reference:', e);
					}));
				}
			}
			await Promise.all(promises);
		},
		async fetchQueryItems(this: any, queryConfig: { xpath: string; labelKey: string }): Promise<{ value: string; label: string }[]> {
			const vm = this;
			const cached = vm.propEditorQueryCache[queryConfig.xpath];
			if (cached) return cached;
			const result = await vm.api.content.xpathWithProperties(queryConfig.xpath, { first: 100 });
			const items: { value: string; label: string }[] = [];
			for (const edge of result.edges) {
				const node = edge.node;
				const value = node.uuid || '';
				if (!value) continue;
				let label = '';
				if (queryConfig.labelKey === 'jcr:name') {
					label = node.name;
				} else if (queryConfig.labelKey === 'jcr:path' || queryConfig.labelKey === 'path') {
					label = node.path;
				} else {
					const prop = node.properties.find((p: any) => p.name === queryConfig.labelKey);
					if (prop?.propertyValue) {
						label = String((prop.propertyValue as any).value ?? '');
					}
				}
				items.push({ value, label: label || node.name });
			}
			vm.propEditorQueryCache = { ...vm.propEditorQueryCache, [queryConfig.xpath]: items };
			return items;
		},
		async executeQueryForRef(this: any, queryConfig: { xpath: string; labelKey: string }) {
			const vm = this;
			vm.propEditorQueryConfig = queryConfig;
			const cached = vm.propEditorQueryCache[queryConfig.xpath];
			if (cached) {
				vm.propEditorQueryItems = cached;
				vm.propEditorQueryLoading = false;
				return;
			}
			vm.propEditorQueryLoading = true;
			vm.propEditorQueryItems = [];
			try {
				const items = await vm.fetchQueryItems(queryConfig);
				if (vm.propEditorQueryConfig === queryConfig) vm.propEditorQueryItems = items;
			} catch (e: any) {
				console.error('Failed to execute query for reference:', e);
			} finally {
				vm.propEditorQueryLoading = false;
			}
		},
		async refreshQueryItems(this: any) {
			const vm = this;
			if (!vm.propEditorQueryConfig) return;
			const { [vm.propEditorQueryConfig.xpath]: _, ...rest } = vm.propEditorQueryCache;
			vm.propEditorQueryCache = rest;
			await vm.executeQueryForRef(vm.propEditorQueryConfig);
		},
		// ────────────────────────────────────────────────────────────────────
		// CodeMirror editor
		// ────────────────────────────────────────────────────────────────────
		initCodeMirrorEditor(this: any, containerId: string, editorType: string, initialValue: string) {
			const vm = this;
			const container = document.getElementById(containerId);
			if (!container) return;
			vm.destroyCodeMirrorEditor();

			const languageCompartment = new Compartment();
			const themeCompartment = new Compartment();
			vm.cmLanguageCompartment = languageCompartment;
			vm.cmThemeCompartment = themeCompartment;
			vm.cmEditorType = editorType;

			const editorTheme = cmTheme;

			const updateListener = EditorView.updateListener.of((update) => {
				if (update.docChanged) {
					const content = update.state.doc.toString();
					vm.propEditorEditInput = content;
					if (vm.cmPreview && (editorType === 'Markdown' || editorType === 'HTML')) {
						vm.updateCmPreview(content);
					}
				}
			});

			const searchKeyBindings = vm.cmExpanded ? [
				{ key: "Mod-f", run: () => { vm.openCmSearch(); return true; } },
				{ key: "Mod-h", run: () => { vm.openCmSearch(); return true; } },
				{ key: "F3", run: (view: EditorView) => findNext(view) },
				{ key: "Shift-F3", run: (view: EditorView) => findPrevious(view) },
			] : [];
			const searchExtension = vm.cmExpanded ? [
				search({ top: true, createPanel: () => ({ dom: document.createElement('div') }) }),
			] : [];

			const state = EditorState.create({
				doc: initialValue,
				extensions: [
					lineNumbers(),
					highlightActiveLine(),
					history(),
					drawSelection(),
					bracketMatching(),
					indentOnInput(),
					syntaxHighlighting(cmHighlight, { fallback: true }),
					...searchExtension,
					keymap.of([...searchKeyBindings, ...defaultKeymap, ...historyKeymap]),
					themeCompartment.of(editorTheme),
					languageCompartment.of(getLanguageExtensionForEditorType(editorType)),
					vm.cmExpanded ? lintGutter() : [],
					updateListener,
				],
			});

			vm.cmEditor = (vm as any).$markRaw
				? (vm as any).$markRaw(new EditorView({ state, parent: container }))
				: new EditorView({ state, parent: container });

			if (vm.cmPreview && (editorType === 'Markdown' || editorType === 'HTML')) {
				vm.updateCmPreview(initialValue);
			}
		},
		destroyCodeMirrorEditor(this: any) {
			const vm = this;
			if (vm.cmEditor) {
				vm.cmEditor.destroy();
				vm.cmEditor = null;
			}
			vm.cmLanguageCompartment = null;
			vm.cmThemeCompartment = null;
		},
		toggleCmExpanded(this: any) {
			const vm = this;
			const editorType = vm.cmEditorType;
			const currentValue = vm.cmEditor ? vm.cmEditor.state.doc.toString() : (vm.propEditorEditInput as string);
			vm.cmExpanded = !vm.cmExpanded;
			if (!vm.cmExpanded) {
				vm.cmPreview = false;
			}
			const containerId = vm.cmExpanded ? 'cm-editor-expanded' : 'cm-editor-inline';
			const initWhenReady = (attempts = 0) => {
				if (document.getElementById(containerId)) {
					vm.initCodeMirrorEditor(containerId, editorType, currentValue);
				} else if (attempts < 20) {
					requestAnimationFrame(() => initWhenReady(attempts + 1));
				}
			};
			vm.$nextTick(() => initWhenReady());
			if (vm.cmExpanded) {
				vm.cmEscHandler = (e: KeyboardEvent) => {
					if (e.key === 'Escape') {
						if (vm.cmSearchVisible) {
							e.preventDefault();
							e.stopPropagation();
							e.stopImmediatePropagation();
							vm.closeCmSearch();
							return;
						}
						e.preventDefault();
						e.stopPropagation();
						e.stopImmediatePropagation();
						if (vm.cmExpanded) vm.toggleCmExpanded();
					}
				};
				document.addEventListener('keydown', vm.cmEscHandler, true);
			} else if (vm.cmEscHandler) {
				document.removeEventListener('keydown', vm.cmEscHandler, true);
				vm.cmEscHandler = null;
			}
		},
		openCmSearch(this: any) {
			const vm = this;
			if (!vm.cmEditor) return;
			vm.cmSearchVisible = true;
			vm.cmSearchNotFound = false;
			vm.applyCmSearchQuery();
			vm.$nextTick(() => {
				const el = vm.$refs.cmSearchInput as HTMLInputElement | undefined;
				if (el) { el.focus(); el.select(); }
			});
		},
		closeCmSearch(this: any) {
			const vm = this;
			vm.cmSearchVisible = false;
			vm.cmSearchNotFound = false;
			if (vm.cmEditor) vm.cmEditor.focus();
		},
		applyCmSearchQuery(this: any) {
			const vm = this;
			if (!vm.cmEditor) return;
			const query = new SearchQuery({
				search: vm.cmSearchTerm,
				caseSensitive: vm.cmSearchCaseSensitive,
				regexp: vm.cmSearchRegex,
				wholeWord: vm.cmSearchWholeWord,
				replace: vm.cmReplaceTerm,
			});
			vm.cmEditor.dispatch({ effects: setSearchQuery.of(query) });
		},
		onCmSearchInput(this: any) {
			this.cmSearchNotFound = false;
			this.applyCmSearchQuery();
		},
		cmFindNext(this: any) {
			const vm = this;
			if (!vm.cmEditor || !vm.cmSearchTerm) return;
			vm.applyCmSearchQuery();
			vm.cmSearchNotFound = !findNext(vm.cmEditor);
		},
		cmFindPrev(this: any) {
			const vm = this;
			if (!vm.cmEditor || !vm.cmSearchTerm) return;
			vm.applyCmSearchQuery();
			vm.cmSearchNotFound = !findPrevious(vm.cmEditor);
		},
		cmReplaceNext(this: any) {
			const vm = this;
			if (!vm.cmEditor || !vm.cmSearchTerm) return;
			vm.applyCmSearchQuery();
			vm.cmSearchNotFound = !replaceNext(vm.cmEditor);
		},
		cmReplaceAll(this: any) {
			const vm = this;
			if (!vm.cmEditor || !vm.cmSearchTerm) return;
			vm.applyCmSearchQuery();
			vm.cmSearchNotFound = !replaceAll(vm.cmEditor);
		},
		toggleCmSearchCaseSensitive(this: any) {
			this.cmSearchCaseSensitive = !this.cmSearchCaseSensitive;
			this.applyCmSearchQuery();
		},
		toggleCmSearchRegex(this: any) {
			this.cmSearchRegex = !this.cmSearchRegex;
			this.applyCmSearchQuery();
		},
		toggleCmSearchWholeWord(this: any) {
			this.cmSearchWholeWord = !this.cmSearchWholeWord;
			this.applyCmSearchQuery();
		},
		onCmSearchKeydown(this: any, event: KeyboardEvent) {
			if (event.key === 'Enter') {
				event.preventDefault();
				if (event.shiftKey) this.cmFindPrev(); else this.cmFindNext();
			} else if (event.key === 'Escape') {
				event.preventDefault();
				this.closeCmSearch();
			}
		},
		onCmReplaceKeydown(this: any, event: KeyboardEvent) {
			if (event.key === 'Enter') {
				event.preventDefault();
				if (event.ctrlKey || event.metaKey) this.cmReplaceAll(); else this.cmReplaceNext();
			} else if (event.key === 'Escape') {
				event.preventDefault();
				this.closeCmSearch();
			}
		},
		formatCmContent(this: any) {
			const vm = this;
			if (!vm.cmEditor) return;
			const current = vm.cmEditor.state.doc.toString();
			const formatted = formatStructuredText(current, vm.cmEditorType);
			if (formatted === current) return;
			vm.cmEditor.dispatch({
				changes: { from: 0, to: current.length, insert: formatted },
			});
		},
		toggleCmPreview(this: any) {
			const vm = this;
			vm.cmPreview = !vm.cmPreview;
			if (vm.cmPreview && vm.cmEditor) {
				vm.updateCmPreview(vm.cmEditor.state.doc.toString());
			}
		},
		updateCmPreview(this: any, content: string) {
			const vm = this;
			try {
				if (vm.cmEditorType === 'Markdown') {
					marked.setOptions({ breaks: true, gfm: true });
					vm.cmPreviewHtml = marked.parse(content) as string;
				} else if (vm.cmEditorType === 'HTML') {
					vm.cmPreviewHtml = content;
				}
			} catch {
				vm.cmPreviewHtml = '<p style="color:var(--error-color)">Preview error</p>';
			}
		},
		// ────────────────────────────────────────────────────────────────────
		// REFERENCE/WEAKREFERENCE selection & drop
		// ────────────────────────────────────────────────────────────────────
		selectQueryItem(this: any, item: { value: string; label: string }) {
			const vm = this;
			if (vm.propEditorEditIsArray) {
				const values = vm.propEditorEditValues as string[];
				const idx = values.indexOf(item.value);
				if (idx >= 0) {
					values.splice(idx, 1);
					(vm.propEditorEditDisplayValues as string[]).splice(idx, 1);
				} else {
					values.push(item.value);
					(vm.propEditorEditDisplayValues as string[]).push(item.label);
				}
			} else {
				if (vm.propEditorEditInput === item.value) {
					vm.propEditorEditInput = '';
					vm.propEditorEditDisplayValue = '';
				} else {
					vm.propEditorEditInput = item.value;
					vm.propEditorEditDisplayValue = item.label;
				}
			}
		},
		isQueryItemSelected(this: any, value: string): boolean {
			if (this.propEditorEditIsArray) {
				return (this.propEditorEditValues as string[]).includes(value);
			}
			return this.propEditorEditInput === value;
		},
		openRefBrowser(this: any, currentDisplayPath: string) {
			let initialPath = '/';
			if (currentDisplayPath) {
				const lastSlash = currentDisplayPath.lastIndexOf('/');
				if (lastSlash > 0) {
					initialPath = currentDisplayPath.substring(0, lastSlash);
				} else if (lastSlash === 0) {
					initialPath = '/';
				}
			}
			openApp(CONTENT_BROWSER_APP_ID, { initialPath });
		},
		onRefDragOver(this: any, slotKey: string, event: DragEvent) {
			if (!event.dataTransfer?.types.includes('application/x-webtop-file')) return;
			event.preventDefault();
			event.dataTransfer.dropEffect = 'copy';
			this.refDragOverProp = slotKey;
		},
		onRefDragLeave(this: any, slotKey: string, _event: DragEvent) {
			if (this.refDragOverProp === slotKey) {
				this.refDragOverProp = null;
			}
		},
		_parseWebtopFileDrop(this: any, event: DragEvent): { path: string; name: string; mimeType?: string; uuid?: string; isReferenceable?: boolean; isCollection?: boolean; downloadURL?: string } | null {
			const raw = event.dataTransfer?.getData('application/x-webtop-file');
			if (!raw) return null;
			try { return JSON.parse(raw); }
			catch { return null; }
		},
		onRefPropDropSingle(this: any, event: DragEvent) {
			const vm = this;
			event.preventDefault();
			vm.refDragOverProp = null;
			const file = vm._parseWebtopFileDrop(event);
			if (!file || !file.isReferenceable || !file.uuid) return;
			if (file.path === vm.singleTarget?.path) return;
			vm.propEditorEditInput = file.uuid;
			vm.propEditorEditDisplayValue = file.path;
		},
		onRefPropDropArrayItem(this: any, idx: number, event: DragEvent) {
			const vm = this;
			event.preventDefault();
			vm.refDragOverProp = null;
			const file = vm._parseWebtopFileDrop(event);
			if (!file || !file.isReferenceable || !file.uuid) return;
			if (file.path === vm.singleTarget?.path) return;
			const values = vm.propEditorEditValues as string[];
			const dispValues = vm.propEditorEditDisplayValues as string[];
			values.splice(idx, 1, file.uuid);
			dispValues.splice(idx, 1, file.path);
		},
		onRefPropDropArrayAdd(this: any, event: DragEvent) {
			const vm = this;
			event.preventDefault();
			vm.refDragOverProp = null;
			const file = vm._parseWebtopFileDrop(event);
			if (!file || !file.isReferenceable || !file.uuid) return;
			if (file.path === vm.singleTarget?.path) return;
			(vm.propEditorEditValues as string[]).push(file.uuid);
			(vm.propEditorEditDisplayValues as string[]).push(file.path);
		},
		clearRefSingleItem(this: any) {
			this.propEditorEditInput = '';
			this.propEditorEditDisplayValue = '';
		},
		removeRefEditChip(this: any, idx: number) {
			(this.propEditorEditValues as string[]).splice(idx, 1);
			(this.propEditorEditDisplayValues as string[]).splice(idx, 1);
		},
		moveRefEditChip(this: any, idx: number, dir: number) {
			const values = this.propEditorEditValues as string[];
			const dispValues = this.propEditorEditDisplayValues as string[];
			const target = idx + dir;
			if (target < 0 || target >= values.length) return;
			const tmpVal = values[idx];
			const tmpDisp = dispValues[idx];
			values.splice(idx, 1);
			values.splice(target, 0, tmpVal);
			dispValues.splice(idx, 1);
			dispValues.splice(target, 0, tmpDisp);
		},
		// ────────────────────────────────────────────────────────────────────
		// Binary property inline editing
		// ────────────────────────────────────────────────────────────────────
		async _resolveDropToFile(this: any, event: DragEvent): Promise<File | null> {
			const dt = event.dataTransfer;
			if (!dt) return null;
			if (dt.types.includes('application/x-webtop-file')) {
				const raw = dt.getData('application/x-webtop-file');
				try {
					const info = JSON.parse(raw);
					if (info.isCollection) return null;
					if (!info.downloadURL) return null;
					const response = await fetch(info.downloadURL, { credentials: 'same-origin' });
					if (!response.ok) return null;
					const blob = await response.blob();
					return new File([blob], info.name, { type: blob.type || info.mimeType || 'application/octet-stream' });
				} catch { return null; }
			}
			if (dt.files && dt.files.length > 0) return dt.files[0];
			return null;
		},
		async _uploadFileToBinaryProp(this: any, file: File): Promise<{ uploadId: string; fileName: string; sizeFormatted: string; previewURL: string; mimeType: string }> {
			const vm = this;
			const contentService = vm.api.content;
			const uploadInfo = await contentService.initiateMultipartUpload();
			const uploadId = uploadInfo.uploadId;
			try {
				await contentService.appendMultipartUploadData(uploadId, file, {
					onProgress: (sent: number, total: number) => {
						vm.binaryEditProgress = total > 0 ? Math.min(99, Math.floor((sent / total) * 100)) : 99;
					},
				});
				vm.binaryEditProgress = 100;
				const previewURL = URL.createObjectURL(file);
				return { uploadId, fileName: file.name, sizeFormatted: vm._formatBytes(file.size), previewURL, mimeType: file.type };
			} catch (err) {
				try { await contentService.abortMultipartUpload(uploadId); } catch {}
				throw err;
			}
		},
		onBinaryDragOver(this: any, event: DragEvent) {
			if (this.binaryEditIsUploading) return;
			const dt = event.dataTransfer;
			if (!dt) return;
			if (!dt.types.includes('application/x-webtop-file') && !dt.types.includes('Files')) return;
			event.preventDefault();
			event.stopPropagation();
			dt.dropEffect = 'copy';
			this.binaryEditDragOver = true;
		},
		onBinaryDragLeave(this: any, _event: DragEvent) {
			this.binaryEditDragOver = false;
		},
		onBinaryArrayDragOver(this: any, key: number, event: DragEvent) {
			if (this.binaryEditIsUploading) return;
			const dt = event.dataTransfer;
			if (!dt) return;
			if (!dt.types.includes('application/x-webtop-file') && !dt.types.includes('Files')) return;
			event.preventDefault();
			event.stopPropagation();
			dt.dropEffect = 'copy';
			this.binaryEditArrayDragOver = key;
		},
		onBinaryArrayDragLeave(this: any, key: number, _event: DragEvent) {
			if (this.binaryEditArrayDragOver === key) this.binaryEditArrayDragOver = null;
		},
		async onBinaryDropSingle(this: any, event: DragEvent) {
			const vm = this;
			event.preventDefault();
			event.stopPropagation();
			vm.binaryEditDragOver = false;
			if (vm.binaryEditIsUploading) return;
			try {
				vm.binaryEditIsUploading = true;
				vm.binaryEditProgress = 0;
				const file = await vm._resolveDropToFile(event);
				if (!file) return;
				const { uploadId, fileName, sizeFormatted, previewURL, mimeType } = await vm._uploadFileToBinaryProp(file);
				const prevId = vm.propEditorEditInput as string;
				if (vm.binaryEditPreviewURL && !prevId.startsWith('__keep:')) URL.revokeObjectURL(vm.binaryEditPreviewURL as string);
				vm.propEditorEditInput = uploadId;
				vm.binaryEditFileName = fileName;
				vm.binaryEditFileSizeFormatted = sizeFormatted;
				vm.binaryEditPreviewURL = previewURL;
				vm.binaryEditFileMimeTypes = [mimeType];
			} catch {
				vm.propEditorEditInput = '';
				vm.binaryEditFileName = '';
				vm.binaryEditFileSizeFormatted = '';
			} finally {
				vm.binaryEditIsUploading = false;
			}
		},
		async onBinaryDropArrayItem(this: any, idx: number, event: DragEvent) {
			const vm = this;
			event.preventDefault();
			event.stopPropagation();
			vm.binaryEditArrayDragOver = null;
			if (vm.binaryEditIsUploading) return;
			try {
				vm.binaryEditIsUploading = true;
				vm.binaryEditProgress = 0;
				const file = await vm._resolveDropToFile(event);
				if (!file) return;
				const { uploadId, fileName, sizeFormatted, previewURL, mimeType } = await vm._uploadFileToBinaryProp(file);
				const prevItemId = (vm.propEditorEditValues as string[])[idx];
				const prevURL = (vm.binaryEditPreviewURLs as string[])[idx];
				if (prevURL && !prevItemId.startsWith('__keep:')) URL.revokeObjectURL(prevURL);
				(vm.propEditorEditValues as string[]).splice(idx, 1, uploadId);
				(vm.binaryEditFileNames as string[]).splice(idx, 1, fileName);
				(vm.binaryEditFileSizesFormatted as string[]).splice(idx, 1, sizeFormatted);
				(vm.binaryEditPreviewURLs as string[]).splice(idx, 1, previewURL);
				(vm.binaryEditFileMimeTypes as string[]).splice(idx, 1, mimeType);
			} catch {} finally {
				vm.binaryEditIsUploading = false;
			}
		},
		async onBinaryDropArrayAdd(this: any, event: DragEvent) {
			const vm = this;
			event.preventDefault();
			event.stopPropagation();
			vm.binaryEditArrayDragOver = null;
			if (vm.binaryEditIsUploading) return;
			try {
				vm.binaryEditIsUploading = true;
				vm.binaryEditProgress = 0;
				const file = await vm._resolveDropToFile(event);
				if (!file) return;
				const { uploadId, fileName, sizeFormatted, previewURL, mimeType } = await vm._uploadFileToBinaryProp(file);
				(vm.propEditorEditValues as string[]).push(uploadId);
				(vm.binaryEditFileNames as string[]).push(fileName);
				(vm.binaryEditFileSizesFormatted as string[]).push(sizeFormatted);
				(vm.binaryEditPreviewURLs as string[]).push(previewURL);
				(vm.binaryEditFileMimeTypes as string[]).push(mimeType);
			} catch {} finally {
				vm.binaryEditIsUploading = false;
			}
		},
		clearBinarySingleItem(this: any) {
			const vm = this;
			const itemId = vm.propEditorEditInput as string;
			const url = vm.binaryEditPreviewURL as string;
			if (url && !itemId.startsWith('__keep:')) URL.revokeObjectURL(url);
			vm.propEditorEditInput = '';
			vm.binaryEditPreviewURL = '';
			vm.binaryEditFileName = '';
			vm.binaryEditFileSizeFormatted = '';
			vm.binaryEditFileMimeTypes = [];
		},
		removeBinaryEditItem(this: any, idx: number) {
			const itemId = (this.propEditorEditValues as string[])[idx];
			const url = (this.binaryEditPreviewURLs as string[])[idx];
			if (url && !itemId.startsWith('__keep:')) URL.revokeObjectURL(url);
			(this.propEditorEditValues as string[]).splice(idx, 1);
			(this.binaryEditFileNames as string[]).splice(idx, 1);
			(this.binaryEditFileSizesFormatted as string[]).splice(idx, 1);
			(this.binaryEditPreviewURLs as string[]).splice(idx, 1);
			(this.binaryEditFileMimeTypes as string[]).splice(idx, 1);
		},
		moveBinaryEditItem(this: any, idx: number, dir: number) {
			const uploadIds = this.propEditorEditValues as string[];
			const fileNames = this.binaryEditFileNames as string[];
			const sizes = this.binaryEditFileSizesFormatted as string[];
			const target = idx + dir;
			if (target < 0 || target >= uploadIds.length) return;
			const previewURLs = this.binaryEditPreviewURLs as string[];
			const mimeTypes = this.binaryEditFileMimeTypes as string[];
			[uploadIds[idx], uploadIds[target]] = [uploadIds[target], uploadIds[idx]];
			[fileNames[idx], fileNames[target]] = [fileNames[target], fileNames[idx]];
			[sizes[idx], sizes[target]] = [sizes[target], sizes[idx]];
			[previewURLs[idx], previewURLs[target]] = [previewURLs[target], previewURLs[idx]];
			[mimeTypes[idx], mimeTypes[target]] = [mimeTypes[target], mimeTypes[idx]];
		},
		toLocalDatetimeInput(this: any, isoStr: string): string {
			if (!isoStr) return '';
			// Render the datetime-local wall-clock in the preference time zone
			// so display and read-back stay consistent.
			const tz = (this.localization as LocalizationSnapshot | undefined)?.timeZone || undefined;
			return Dates.toZonedInputValue(isoStr, tz) || isoStr.substring(0, 16);
		},
		// ────────────────────────────────────────────────────────────────────
		// Property delete / restore / save
		// ────────────────────────────────────────────────────────────────────
		markPropertyDeleted(this: any, prop: any) {
			const vm = this;
			const idx = (vm.propEditorItems as any[]).findIndex((p: any) => p.name === prop.name);
			if (idx === -1) return;
			if (vm.propEditorItems[idx].isNew) {
				(vm.propEditorItems as any[]).splice(idx, 1);
			} else {
				(vm.propEditorItems as any[]).splice(idx, 1, { ...vm.propEditorItems[idx], isDeleted: true, isModified: false });
			}
		},
		unmarkPropertyDeleted(this: any, prop: any) {
			const vm = this;
			const idx = (vm.propEditorItems as any[]).findIndex((p: any) => p.name === prop.name);
			if (idx === -1) return;
			const p = vm.propEditorItems[idx];
			const isModified = p.isArray
				? JSON.stringify(p.currentValues) !== JSON.stringify(p.originalValues)
				: p.currentValue !== p.originalValue;
			(vm.propEditorItems as any[]).splice(idx, 1, { ...p, isDeleted: false, isModified });
		},
		buildNewPropItemFromSchema(this: any, schemaProp: any): any {
			const isArray = typeof schemaProp.multiple === 'boolean' ? schemaProp.multiple : false;
			let initialValue = '';
			let initialValues: string[] = [];
			if (schemaProp.defaultValue && schemaProp.defaultValue.type === 'STATIC' && schemaProp.defaultValue.value != null) {
				if (isArray) initialValues = [String(schemaProp.defaultValue.value)];
				else initialValue = String(schemaProp.defaultValue.value);
			}
			return {
				name: schemaProp.key,
				type: schemaProp.type || 'STRING',
				isArray,
				originalValue: '',
				originalValues: [],
				currentValue: initialValue,
				currentValues: initialValues,
				isModified: true,
				isDeleted: false,
				isNew: true,
			};
		},
		evaluateCalculatedDefault(this: any, formula: string, allPropsRaw: Map<string, { value: any; values: any[] }>, propertyName: string): string | null {
			try {
				const loc = this.localization as { locale?: string; timeZone?: string } | undefined;
				const ctx = buildScriptContext({
					allPropsRaw,
					item: this.scriptItem,
					propertyName,
					value: null,
					values: [],
					isArray: false,
					effectiveLocale: loc?.locale,
					effectiveTimeZone: loc?.timeZone,
				});
				const fn = new Function('ctx', formula);
				const result = fn(ctx);
				return result == null ? null : String(result);
			} catch {
				return null;
			}
		},
		addAllMissingProperties(this: any) {
			const vm = this;
			const missing = vm.propEditorMissingProperties;
			const all = [...missing.required, ...missing.optional];
			if (all.length === 0) return;

			const newItems: any[] = [];
			for (const sp of all) {
				const item = vm.buildNewPropItemFromSchema(sp);
				(vm.propEditorItems as any[]).push(item);
				newItems.push({ schemaProp: sp, item });
			}

			const calcItems = newItems.filter((ni: any) =>
				ni.schemaProp.defaultValue
				&& ni.schemaProp.defaultValue.type === 'CALCULATED'
				&& ni.schemaProp.defaultValue.value
			);
			const calcKeys = new Set<string>(calcItems.map((ci: any) => ci.schemaProp.key));
			const depMap = new Map<string, Set<string>>();
			const calcRefRe = /ctx\.\w+\s*\(\s*['"]([^'"]+)['"]/g;
			for (const ci of calcItems) {
				const deps = new Set<string>();
				const formula = ci.schemaProp.defaultValue.value as string;
				let m: RegExpExecArray | null;
				calcRefRe.lastIndex = 0;
				while ((m = calcRefRe.exec(formula)) != null) {
					const ref = m[1];
					if (calcKeys.has(ref) && ref !== ci.schemaProp.key) {
						deps.add(ref);
					}
				}
				depMap.set(ci.schemaProp.key, deps);
			}
			const ordered: any[] = [];
			const remaining = new Map<string, Set<string>>();
			for (const [k, deps] of depMap) remaining.set(k, new Set(deps));
			while (remaining.size > 0) {
				const ready: string[] = [];
				for (const [k, deps] of remaining) {
					if (deps.size === 0) ready.push(k);
				}
				if (ready.length === 0) {
					for (const k of remaining.keys()) ready.push(k);
				}
				for (const k of ready) {
					const ci = calcItems.find((c: any) => c.schemaProp.key === k);
					if (ci) ordered.push(ci);
					remaining.delete(k);
					for (const deps of remaining.values()) deps.delete(k);
				}
			}

			for (const ci of ordered) {
				const lookup = vm.propsRawLookup();
				const result = vm.evaluateCalculatedDefault(ci.schemaProp.defaultValue.value, lookup, ci.schemaProp.key);
				if (result != null) {
					if (ci.item.isArray) ci.item.currentValues = [result];
					else ci.item.currentValue = result;
				}
			}
		},
		displayPropValue(this: any, prop: any): string {
			if (prop.isDeleted) return '(deleted)';
			if (prop.type === 'REFERENCE' || prop.type === 'WEAKREFERENCE') {
				if (prop.isArray) {
					return (prop.displayValues as string[]).join(', ') || (null as any);
				}
				return (prop.displayValue as string) || (null as any);
			}
			if (prop.isArray) {
				return (prop.currentValues as string[]).join(', ') || (null as any);
			}
			const val = String(prop.currentValue ?? '');
			return val !== '' ? val : (null as any);
		},
		buildPropertyValueInput(this: any, prop: any): any {
			const type = prop.type as string;
			if (prop.isArray) {
				const values = prop.currentValues as string[];
				switch (type) {
					case 'LONG': return { longArrayValue: values.map(Number) };
					case 'DOUBLE': return { doubleArrayValue: values.map(Number) };
					case 'DECIMAL': return { decimalArrayValue: values };
					case 'BOOLEAN': return { booleanArrayValue: values.map((v: string) => v === 'true') };
					case 'DATE': return { dateArrayValue: values };
					case 'NAME': return { nameArrayValue: values };
					case 'PATH': return { pathArrayValue: values };
					case 'URI': return { uriArrayValue: values };
					case 'REFERENCE': return { referenceArrayValue: values };
					case 'WEAKREFERENCE': return { weakReferenceArrayValue: values };
					case 'BINARY': {
						const hasServerItems = values.some((v: string) => v.startsWith('__keep:'));
						if (hasServerItems) {
							return { binaryArrayItems: values.filter(Boolean).map((v: string) => {
								if (v.startsWith('__keep:')) {
									return { keepIndex: parseInt(v.substring(7), 10) };
								}
								return { uploadId: v };
							}) };
						}
						return { binaryArrayUploadIds: values.filter(Boolean) };
					}
					default: return { stringArrayValue: values };
				}
			} else {
				const value = prop.currentValue as string;
				switch (type) {
					case 'LONG': return { longValue: Number(value) };
					case 'DOUBLE': return { doubleValue: Number(value) };
					case 'DECIMAL': return { decimalValue: value };
					case 'BOOLEAN': return { booleanValue: value === 'true' };
					case 'DATE': return { dateValue: value };
					case 'NAME': return { nameValue: value };
					case 'PATH': return { pathValue: value };
					case 'URI': return { uriValue: value };
					case 'REFERENCE': return { referenceValue: value };
					case 'WEAKREFERENCE': return { weakReferenceValue: value };
					case 'BINARY': return { binaryUploadId: value };
					default: return { stringValue: value };
				}
			}
		},
		async saveAllProperties(this: any) {
			const vm = this;
			const item = vm.singleTarget;
			if (!item) return;

			const changedItems = (vm.propEditorItems as any[]).filter((p: any) =>
				p.isModified || p.isDeleted || p.isNew
			);
			if (changedItems.length === 0) return;

			vm.propEditorSaving = true;
			vm.propEditorSaveError = '';

			try {
				const contentService = vm.api.content;
				const properties = changedItems.map((p: any) => {
					if (p.isDeleted) {
						return { name: p.name, value: null as any };
					}
					return { name: p.name, value: vm.buildPropertyValueInput(p) };
				});

				const result = await contentService.setProperties(item.path, properties);
				if (result?.errors?.length > 0) {
					vm.propEditorSaveError = result.errors.map((e: any) => e.message).join(', ');
					return;
				}

				await vm.loadPropEditorData(item);
			} catch (error: any) {
				vm.propEditorSaveError = error?.message || vm.t('webtop.inspector.propertyEditor.saveFailed', undefined, 'Failed to save properties');
			} finally {
				vm.propEditorSaving = false;
			}
		},
		async revertAllProperties(this: any) {
			const vm = this;
			const item = vm.singleTarget;
			if (!item) return;
			await vm.loadPropEditorData(item);
		},
	},
});
