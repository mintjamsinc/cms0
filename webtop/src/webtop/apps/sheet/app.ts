/**
 * Sheet Application
 *
 * A spreadsheet. One window holds one workbook: a sheet file
 * (lib/sheet-document.ts) opened from the repository or from cloud storage,
 * or a new workbook that has no file yet.
 *
 * The cells, the formulas and the spreadsheet's own toolbar are the
 * spreadsheet library's (Univer); this app is the window around it: opening
 * and saving, "Save As", the version-control dialogs, read-only files and
 * the question asked when a window with unsaved changes is closed. The
 * library is used by this app only; the shell and the other apps do not
 * load it.
 *
 * Printing does not go through the library, which draws on a canvas: the
 * sheet in front is built as an HTML table (lib/sheet-table.ts, what a memo
 * shows of a sheet) from the workbook as it is now, and the browser prints
 * that table in place of the window.
 *
 * Whether the workbook has unsaved changes is told by comparing what would
 * be saved with what was last saved (or opened), each time the library
 * changes the workbook. Moving the selection or scrolling changes nothing
 * that is saved, so it does not count.
 *
 * A file is opened read-only when it is named so (a mail attachment) or when
 * another user holds its lock; the library is then put into its viewer mode.
 *
 * The Inspector on the right shows the open file, as in the Memo app and the
 * Text Editor. When it puts an older version back (or cancels a checkout),
 * the workbook is opened again from the file.
 *
 * Find and replace is a pane on the left, as in the Memo app, in place of the
 * library's own dialog (its button is hidden, Ctrl+F and Ctrl+H open the
 * pane). The form is this app's; the finding, the marks on the matching
 * cells, the moving between them and the replacing are the library's: the
 * pane drives a find session of the library's own (its find state and model
 * over the sheet's find provider), the one its dialog drives, with the same
 * options.
 *
 * The library's questions (deleting a sheet, hiding every row, ...) are asked
 * in a dialog of the app's, like its other dialogs (webtop-confirm.ts).
 */

import { VDOM } from '@mintjamsinc/ichigojs';
import { createUniver, LifecycleStages, LocaleType, mergeLocales } from '@univerjs/presets';
import type { FUniver, IWorkbookData, Univer } from '@univerjs/presets';
import { UniverSheetsCorePreset, ColumnHeaderLayout, RowHeaderLayout, ILayoutService } from '@univerjs/preset-sheets-core';
import sheetsCoreEnUS from '@univerjs/preset-sheets-core/locales/en-US';
import sheetsCoreJaJP from '@univerjs/preset-sheets-core/locales/ja-JP';
import { UniverSheetsSortPreset } from '@univerjs/preset-sheets-sort';
import sheetsSortEnUS from '@univerjs/preset-sheets-sort/locales/en-US';
import sheetsSortJaJP from '@univerjs/preset-sheets-sort/locales/ja-JP';
import { UniverSheetsFilterPreset } from '@univerjs/preset-sheets-filter';
import sheetsFilterEnUS from '@univerjs/preset-sheets-filter/locales/en-US';
import sheetsFilterJaJP from '@univerjs/preset-sheets-filter/locales/ja-JP';
import { UniverSheetsFindReplacePreset } from '@univerjs/preset-sheets-find-replace';
import sheetsFindReplaceEnUS from '@univerjs/preset-sheets-find-replace/locales/en-US';
import sheetsFindReplaceJaJP from '@univerjs/preset-sheets-find-replace/locales/ja-JP';
import {
	FindReplaceModel, FindReplaceState, IFindReplaceService, createInitFindReplaceState,
	FindScope, FindDirection, FindBy, type IFindReplaceState, type IReplaceAllResult,
} from '@univerjs/preset-sheets-find-replace';
import { initUi } from "../../ui/index.js";
import { BUILD_VERSION } from "../../utils/build-version.js";
import { nodeToInspectorTarget, type InspectorTarget } from "../../lib/inspector-target.js";
// Side-effect import: registers the <wt-inspector> custom element.
import "../../components/wt-inspector.js";
import { createShellPopupAdapter } from "../../ui/shell-popup-adapter.js";
import { ApplicationInstance } from "../../services/webtop-service.js";
import type { Node } from "../../graphql/types.js";
import {
	createLocalizationSnapshot,
	refreshLocalization,
	handleLocalizationMessage,
	translate,
} from "../../composables/use-localization.js";
import { saveAsLabels, saveAsFormatLabel, type SaveAsFormat, type SaveAsSaved } from "../../lib/save-as.js";
import {
	openFileHandle, cloudFileHandle, repositoryFileHandle, FileConflictError,
	type FileHandle, type FileHandleKind, type FileRef,
} from "../../lib/file-handle.js";
import {
	SHEET_MIME, SHEET_EXTENSION, SheetFormatError, parseSheetDocument, serializeSheetDocument,
	type SheetDisplay,
} from "../../lib/sheet-document.js";
import { buildSheetTable } from "../../lib/sheet-table.js";
import { webtopConfirmPlugin, type ConfirmRequest } from "./webtop-confirm.js";

interface LaunchOptions {
	path?: string;
	mimeType?: string;
	file?: FileRef | null;
	[key: string]: any;
}

type CloseChoice = 'save' | 'discard' | 'cancel';
/** The library's handle on an open workbook. */
type FWorkbook = ReturnType<FUniver['createWorkbook']>;

// The spreadsheet library's objects and the open file's handle carry private
// fields and services, so they stay outside the reactive data.
let univer: Univer | null = null;
let univerAPI: FUniver | null = null;
let workbook: FWorkbook | null = null;
let handle: FileHandle | null = null;
/** What was last saved or opened, as the library would save it now. */
let baseline = '';
let unwatchFile: (() => void) | null = null;
let modifiedTimer: ReturnType<typeof setTimeout> | null = null;
/**
 * The find session the left pane drives: the library's find state and model,
 * made when the pane first looks for something and ended when it closes or
 * another workbook is shown. Ending it takes the marks off the cells.
 */
let finder: { state: FindReplaceState; model: FindReplaceModel; end(): void } | null = null;
/**
 * Settles once the library has reached its last start-up stage ("steady"), a
 * little after the sheet is first drawn: its sheet find provider is there
 * from then on. A search made before would find nothing.
 */
let steady: Promise<void> = Promise.resolve();

/** How long after a change the workbook is compared with what was saved. */
const MODIFIED_CHECK_MS = 300;
/** How long the first calculation of an opened workbook is waited for. */
const CALCULATION_WAIT_MS = 3000;
/** The library's command type of a change to what is saved (CommandType.MUTATION). */
const MUTATION = 2;
/** The most rows and columns of a sheet that are printed. */
const PRINT_MAX_ROWS = 5000;
const PRINT_MAX_COLUMNS = 100;
/** The element the printed table is put in; it shows on paper only (see style.css). */
const PRINT_ID = 'sheet-print';
/** The page's title while it is printed, to be put back afterwards. */
let printRestore: { title: string } | null = null;
/** Answers the library's question on the screen (libraryConfirm). */
let libraryConfirmResolve: ((yes: boolean) => void) | null = null;

// Content Browser app id (see apps/content-browser/app.yml). The Inspector's
// "Open Containing Folder" opens a Content Browser at the file's folder.
const CONTENT_BROWSER_APP_ID = '2468cf47-1a30-4053-b80a-9c5486954b08';

// The <template> of wt-inspector is put into <body> before the screen is
// built, so the element finds it (as in the Memo app).
async function loadInspectorTemplate(): Promise<void> {
	const res = await fetch(`../../components/wt-inspector.html?v=${BUILD_VERSION}`);
	const html = await res.text();
	const doc = new DOMParser().parseFromString(html, 'text/html');
	for (const tmpl of Array.from(doc.querySelectorAll('template'))) {
		document.body.appendChild(tmpl);
	}
}

/**
 * Draws the row and column headers in the page font, the one webtop-app.css
 * gives every app, so that they read like the rest of the window. They are
 * drawn on a canvas, and the library takes their size from its header style
 * but always draws them in its own built-in family (Univer 1.6.2), so the
 * font is set again after its own. The font is loaded first: a canvas drawn
 * before that would keep a fallback font until the next redraw.
 */
async function useWebtopFontInHeaders(): Promise<void> {
	const style = getComputedStyle(document.body);
	const font = (size: number) => `${style.fontWeight} ${size}px ${style.fontFamily}`;
	for (const layout of [ColumnHeaderLayout, RowHeaderLayout]) {
		const proto = layout.prototype as unknown as {
			setStyleToCtx(ctx: CanvasRenderingContext2D, headerStyle: { fontSize?: number }): void;
			webtopFont?: boolean;
		};
		if (proto.webtopFont) continue;
		proto.webtopFont = true;
		const ownStyle = proto.setStyleToCtx;
		proto.setStyleToCtx = function (ctx, headerStyle) {
			ownStyle.call(this, ctx, headerStyle);
			if (headerStyle.fontSize) ctx.font = font(headerStyle.fontSize);
		};
	}
	try {
		await document.fonts.load(font(13), 'A1');
	} catch { /* drawn in a fallback font until the next redraw */ }
}

function univerLocale(locale: string): LocaleType {
	return (locale || '').toLowerCase().startsWith('ja') ? LocaleType.JA_JP : LocaleType.EN_US;
}

function stopWatchingFile(): void {
	if (unwatchFile) {
		try { unwatchFile(); } catch { /* ignore */ }
		unwatchFile = null;
	}
}

/** The workbook as the library saves it now. */
function snapshot(): IWorkbookData | null {
	return workbook ? workbook.save() : null;
}

/**
 * The text of the cells whose text is not simply their value (a date, an
 * amount with a currency sign), for the readers that show the sheet without
 * the library; see lib/sheet-document.ts.
 */
function displayOf(book: FWorkbook): SheetDisplay {
	const display: SheetDisplay = {};
	for (const sheet of book.getSheets()) {
		const range = sheet.getDataRange();
		const values = range.getValues();
		const texts = range.getDisplayValues();
		const top = range.getRow();
		const left = range.getColumn();
		const rows: Record<number, Record<number, string>> = {};
		for (let r = 0; r < texts.length; r++) {
			for (let c = 0; c < texts[r].length; c++) {
				const text = texts[r][c];
				const value = values[r]?.[c];
				if (!text || text === String(value ?? '')) continue;
				(rows[top + r] ||= {})[left + c] = text;
			}
		}
		if (Object.keys(rows).length > 0) display[sheet.getSheetId()] = rows;
	}
	return display;
}

export const App = {
	data() {
		return {
			// Readiness gate for the whole screen (see the <template v-if> in
			// index.html), opened by appLaunch() once the wt-* templates are
			// present.
			isReady: false,
			instance: null as ApplicationInstance | null,
			localization: createLocalizationSnapshot(),
			file: {
				kind: 'repository' as FileHandleKind,
				readOnly: false,
				path: '',
				name: '',
				isModified: false,
				isLoading: false,
				isVersionable: false,
				isCheckedOut: false,
				baseVersionName: '',
			},
			// What the Inspector shows: the open file. Null for a workbook that
			// has no file yet and for a file at a URL (an attachment).
			inspectorTarget: null as InspectorTarget | null,
			// Left pane: find and replace (see the find methods).
			sidebarPanelVisible: false,
			sidebarPanelWidth: 260,
			find: {
				term: '',
				replace: '',
				caseSensitive: false,
				wholeCell: false,
				scope: FindScope.SUBUNIT as string,
				direction: FindDirection.ROW as string,
				by: FindBy.VALUE as string,
				// Bumped (once the pane is on the screen) to put the keyboard
				// in the find field.
				focusSeq: 0,
				// What the library has found: how many cells, and which of them
				// is the current one (from 1; 0 when none is).
				count: 0,
				position: 0,
				completed: false,
				// What the last "replace all" did, until the search changes.
				replaced: null as IReplaceAllResult | null,
			},
			// Right pane: Inspector (wt-inspector), as in the Memo app.
			detailPanelVisible: false,
			detailPanelWidth: 280,
			detailPanelMinWidth: 200,
			detailPanelMaxWidth: 500,
			inspectorApi: null as any,
			inspectorOverlayOpen: false,
			errorMessage: '',
			isSaving: false,
			messageListener: null as ((e: MessageEvent) => void) | null,
			keyListener: null as ((e: KeyboardEvent) => void) | null,
			saveAsDialog: { visible: false, fileName: '' },
			// Checkout / checkin / close dialogs (version control flow, as in the
			// Memo app).
			checkoutDialog: {
				visible: false,
				resolve: null as null | ((result: { checkout: boolean; checkinAfterSave: boolean }) => void),
			},
			checkinAfterSave: false,
			checkinDialog: { visible: false, isLoading: false },
			closeConfirmDialog: {
				visible: false,
				resolve: null as null | ((result: CloseChoice) => void),
			},
			// A question of the spreadsheet library's (webtop-confirm.ts).
			libraryConfirm: {
				visible: false,
				id: '', title: '', message: '', confirmText: '', cancelText: '', danger: false,
			},
		};
	},
	computed: {
		/** The name shown in the toolbar, the window title and the dock. */
		displayName(): string {
			return this.file.name || this.t('app.sheet.untitled', undefined, 'Untitled');
		},
		canSave(): boolean {
			return !!this.file.path && this.file.isModified && !this.isSaving && !this.file.readOnly;
		},
		saveAsLabels(): Record<string, string> {
			return saveAsLabels((id, params, fallback) => this.t(id, params, fallback));
		},
		saveAsFormats(): SaveAsFormat[] {
			const vm = this;
			const t = (id: string, params?: Record<string, any>, fallback?: string) => vm.t(id, params, fallback);
			return [
				{ id: 'sheet', label: saveAsFormatLabel(t, 'sheet'), extension: SHEET_EXTENSION, mimeType: SHEET_MIME,
					produce: () => vm.serialize().content },
			];
		},
		// The file is open here already, so the Inspector does not offer to
		// open it; it is told of unsaved changes before it puts a version back.
		inspectorOptions(): Record<string, any> {
			return { showOpenItem: false, hasUnsavedChanges: !!this.file.isModified };
		},
		findReplaceLabels(): Record<string, string> {
			return {
				find: this.t('app.sheet.find.find', undefined, 'Find'),
				replace: this.t('app.sheet.find.replace', undefined, 'Replace'),
				findPlaceholder: this.t('app.sheet.find.findPlaceholder', undefined, 'Find...'),
				replacePlaceholder: this.t('app.sheet.find.replacePlaceholder', undefined, 'Replace with...'),
				replaceAll: this.t('app.sheet.find.replaceAll', undefined, 'All'),
				clear: this.t('app.sheet.find.clear', undefined, 'Clear'),
				matchCase: this.t('app.sheet.find.matchCase', undefined, 'Match case'),
				previous: this.t('app.sheet.find.previous', undefined, 'Previous (Shift+Enter)'),
				next: this.t('app.sheet.find.next', undefined, 'Next (Enter)'),
			};
		},
		findScopeItems(): { value: string; label: string }[] {
			return [
				{ value: FindScope.SUBUNIT, label: this.t('app.sheet.find.scope.sheet', undefined, 'This sheet') },
				{ value: FindScope.UNIT, label: this.t('app.sheet.find.scope.workbook', undefined, 'All sheets') },
			];
		},
		findDirectionItems(): { value: string; label: string }[] {
			return [
				{ value: FindDirection.ROW, label: this.t('app.sheet.find.direction.row', undefined, 'By rows') },
				{ value: FindDirection.COLUMN, label: this.t('app.sheet.find.direction.column', undefined, 'By columns') },
			];
		},
		findByItems(): { value: string; label: string }[] {
			return [
				{ value: FindBy.VALUE, label: this.t('app.sheet.find.by.value', undefined, 'Values') },
				{ value: FindBy.FORMULA, label: this.t('app.sheet.find.by.formula', undefined, 'Formulas') },
			];
		},
		/** The library has looked for the term and found no cell. */
		findNotFound(): boolean {
			return !!this.find.term && this.find.completed && this.find.count === 0;
		},
		/** What the last "replace all" did, for the pane's status line. */
		replacedMessage(): string {
			const r = this.find.replaced;
			if (!r) return '';
			return r.failure > 0 ?
				this.t('app.sheet.find.replacedSome', { success: r.success, failure: r.failure }, 'Replaced {success}; {failure} could not be replaced') :
				this.t('app.sheet.find.replaced', { success: r.success }, 'Replaced {success}');
		},
	},
	methods: {
		/** Reactive i18n lookup; repaints on language change. */
		t(messageId: string, params?: Record<string, any>, fallback?: string): string {
			return translate(this.localization, this.instance, messageId, params, fallback);
		},
		// Synchronous on purpose: window.appLaunch must be defined by the time
		// this returns, so the shell finds it on the first try.
		onMounted() {
			const vm = this;

			vm.messageListener = (event: MessageEvent) => {
				if (event.origin !== window.location.origin) return;
				const { type, ...payload } = event.data || {};
				if (type === 'theme-changed') {
					document.documentElement.dataset.theme = payload.theme;
					univerAPI?.toggleDarkMode(payload.theme === 'dark');
					return;
				}
				if (handleLocalizationMessage(type, vm.localization, vm.instance)) {
					univer?.setLocale(univerLocale(vm.localization.locale));
					vm.showTitle();
				}
			};
			window.addEventListener('message', vm.messageListener);

			// In the capture phase: the spreadsheet takes the keys of its cells
			// for itself, and Ctrl+S must not reach the browser either way.
			// Ctrl+I toggles the Inspector, as in the Memo app and the Text
			// Editor (the spreadsheet's italic stays on its toolbar). Ctrl+F and
			// Ctrl+H open the find pane in place of the spreadsheet's find
			// dialog. While an Inspector overlay is up, the keys are the
			// overlay's.
			// The spreadsheet's own shortcuts listen on this window in the
			// capture phase too, after this listener (it is added before the
			// spreadsheet is built): stopImmediatePropagation keeps the keys
			// this app takes from reaching them.
			vm.keyListener = (e: KeyboardEvent) => {
				if (vm.inspectorOverlayOpen) return;
				if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey &&
					(e.key === 'f' || e.key === 'F' || e.key === 'h' || e.key === 'H')) {
					e.preventDefault();
					e.stopImmediatePropagation();
					vm.openFindPanel();
				} else if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey && (e.key === 'i' || e.key === 'I')) {
					e.preventDefault();
					e.stopImmediatePropagation();
					vm.toggleDetailPanel();
				} else if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey && (e.key === 's' || e.key === 'S')) {
					e.preventDefault();
					e.stopImmediatePropagation();
					if (vm.canSave) vm.saveFile();
				} else if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey && (e.key === 'p' || e.key === 'P')) {
					e.preventDefault();
					e.stopImmediatePropagation();
					vm.printSheet();
				}
			};
			window.addEventListener('keydown', vm.keyListener, true);
			// A print the browser starts itself (its own menu) prints the same.
			window.addEventListener('beforeprint', () => { vm.preparePrint(); });
			window.addEventListener('afterprint', () => { vm.finishPrint(); });

			window.appLaunch = async (instance: ApplicationInstance, options?: LaunchOptions) => {
				vm.instance = vm.$markRaw(instance);
				vm.inspectorApi = vm.$markRaw({
					content: instance.api.content,
					eventHub: instance.api.eventHub,
					popup: instance.popup,
				});
				instance.appState = () => (vm.file.path ? { path: vm.file.path } : {});

				const theme = instance.api.theme.currentTheme || 'light';
				document.documentElement.dataset.theme = theme;
				refreshLocalization(vm.localization, vm.instance);

				// --- Readiness gate --- (see index.html). The Inspector's place
				// is known before the spreadsheet is built in the space beside it.
				try {
					await Promise.all([
						initUi({ popupAdapter: createShellPopupAdapter(instance) }),
						loadInspectorTemplate(),
						vm.loadDetailPanelState(),
					]);
				} catch (e) {
					console.warn('[Sheet] Failed to load component templates:', e);
				}
				vm.isReady = true;
				await new Promise<void>((resolve) => vm.$nextTick(() => resolve()));

				await useWebtopFontInHeaders();
				const created = createUniver({
					locale: univerLocale(vm.localization.locale),
					locales: {
						[LocaleType.EN_US]: mergeLocales(sheetsCoreEnUS, sheetsSortEnUS, sheetsFilterEnUS, sheetsFindReplaceEnUS),
						[LocaleType.JA_JP]: mergeLocales(sheetsCoreJaJP, sheetsSortJaJP, sheetsFilterJaJP, sheetsFindReplaceJaJP),
					},
					darkMode: theme === 'dark',
					presets: [
						UniverSheetsCorePreset({
							container: vm.$refs.sheetHost as HTMLElement,
							menu: {
								// The window is the app's frame: no full screen
								// ("View" tab).
								'base-ui.operation.toggle-fullscreen': { hidden: true },
								// Find and replace is the app's left pane: no
								// find dialog of the library's ("Data" tab).
								'ui.operation.open-find-dialog': { hidden: true },
							},
						}),
						UniverSheetsSortPreset(),
						UniverSheetsFilterPreset(),
						UniverSheetsFindReplacePreset(),
					],
					plugins: [webtopConfirmPlugin({
						show: (request) => vm.showLibraryConfirm(request),
						hide: (id) => { if (vm.libraryConfirm.id === id) vm.answerLibraryConfirm(false); },
					})],
				});
				univer = created.univer;
				univerAPI = created.univerAPI;
				const api = univerAPI;
				steady = new Promise<void>((resolve) => {
					if (api.getCurrentLifecycleStage() >= LifecycleStages.Steady) { resolve(); return; }
					const listening = api.addEvent(api.Event.LifeCycleChanged, ({ stage }) => {
						if (stage < LifecycleStages.Steady) return;
						listening.dispose();
						resolve();
					});
				});
				// A change to what is saved: look whether it differs from what was
				// saved, once the changes of this moment are all in.
				univerAPI.addEvent(univerAPI.Event.CommandExecuted, (event) => {
					if (event.type === MUTATION) vm.scheduleModifiedCheck();
				});

				instance.setBeforeCloseCallback(async () => vm.confirmClose());

				if (options?.path || options?.file) {
					await vm.loadFile(options.path || '', options.file);
				}
				if (!workbook) await vm.showWorkbook({}, false);
				vm.showTitle();

				vm.$nextTick(() => instance.notifyLaunched());
			};
		},
		onUnmount() {
			const vm = this;
			stopWatchingFile();
			vm.endFinder();
			if (modifiedTimer) { clearTimeout(modifiedTimer); modifiedTimer = null; }
			if (vm.messageListener) window.removeEventListener('message', vm.messageListener);
			if (vm.keyListener) window.removeEventListener('keydown', vm.keyListener, true);
			try { univer?.dispose(); } catch { /* ignore */ }
			univer = null;
			univerAPI = null;
			workbook = null;
			handle = null;
		},
		// ---- Window controls ----
		onMinimizeWindow() { this.instance?.minimize(); },
		onToggleMaximizeWindow() { this.instance?.toggleMaximize(); },
		onCloseWindow() { this.instance?.requestClose(); },
		/** The window's title and the dock's subtitle: the file's name, marked when it cannot be written. */
		showTitle() {
			const vm = this;
			if (!vm.instance) return;
			vm.instance.windowTitle = vm.file.readOnly ?
				`${vm.displayName} — ${vm.t('app.sheet.readOnly', undefined, 'Read-only')}` :
				vm.displayName;
			vm.instance.setDisplayInfo({ subtitle: vm.file.name });
		},
		// ---- The workbook ----
		/**
		 * Puts a workbook on the screen in place of the one shown, and takes it
		 * as what was saved. The first calculation is waited for, so that the
		 * results the library writes into an opened workbook are not taken for
		 * a change of the user's.
		 */
		async showWorkbook(data: Record<string, any>, readOnly: boolean) {
			const vm = this;
			if (!univerAPI) return;
			// The find session belongs to the workbook shown so far.
			vm.endFinder();
			if (workbook) {
				try { univerAPI.disposeUnit(workbook.getId()); } catch { /* ignore */ }
				workbook = null;
			}
			workbook = univerAPI.createWorkbook({ ...data, locale: univerLocale(vm.localization.locale) } as Partial<IWorkbookData>);
			await Promise.race([
				univerAPI.getFormula().onCalculationResultApplied(),
				new Promise<void>((resolve) => setTimeout(resolve, CALCULATION_WAIT_MS)),
			]);
			await vm.applyReadOnly(readOnly);
			baseline = JSON.stringify(snapshot());
			vm.file.isModified = false;
			if (vm.sidebarPanelVisible && vm.find.term) vm.applyFindQuery();
		},
		/** The library's viewer mode for a file that cannot be written, its owner mode otherwise. */
		async applyReadOnly(readOnly: boolean) {
			if (!workbook) return;
			try {
				await workbook.getWorkbookPermission().setMode(readOnly ? 'viewer' : 'owner');
			} catch (e) {
				console.warn('[Sheet] Failed to set the permission mode:', e);
			}
		},
		scheduleModifiedCheck() {
			const vm = this;
			if (modifiedTimer) clearTimeout(modifiedTimer);
			modifiedTimer = setTimeout(() => {
				modifiedTimer = null;
				if (!workbook || vm.file.readOnly) return;
				vm.file.isModified = JSON.stringify(snapshot()) !== baseline;
			}, MODIFIED_CHECK_MS);
		},
		/** The file's content for the workbook as it is, and that workbook as the library saves it. */
		serialize(): { content: string; saved: string } {
			const data = snapshot() || {};
			return {
				content: serializeSheetDocument(data, workbook ? displayOf(workbook) : undefined),
				saved: JSON.stringify(data),
			};
		},
		// ---- Loading ----
		// `path` is a repository path or a cloud:// location; `ref` names a file
		// the sender already knows (a cloud file from the Content Browser, a mail
		// attachment at a URL). Everything goes through a file handle
		// (lib/file-handle.ts).
		async loadFile(path: string, ref?: FileRef | null) {
			const vm = this;
			vm.file.isLoading = true;
			vm.errorMessage = '';
			try {
				const opened = await openFileHandle(vm.instance.api, { path, file: ref });
				let raw = '';
				if (opened.downloadURL) {
					const response = await opened.read();
					if (!response.ok) throw new Error(vm.t('app.sheet.error.fetchFailed', { status: response.statusText }, `Failed to fetch: ${response.statusText}`));
					raw = await response.text();
				}
				const document = parseSheetDocument(raw);
				const node: Node | null = opened.node;
				const readOnly = opened.readOnly || vm.lockedByAnother(node);

				stopWatchingFile();
				handle = opened;
				vm.file.kind = opened.kind;
				vm.file.readOnly = readOnly;
				vm.file.path = opened.location || '';
				vm.file.name = opened.name;
				vm.file.isVersionable = node?.isVersionable || false;
				vm.file.isCheckedOut = node?.isCheckedOut || false;
				vm.file.baseVersionName = node?.baseVersionName || '';
				vm.inspectorTarget = opened.inspectorTarget();
				await vm.showWorkbook(document.workbook, readOnly);
				vm.watchFile();
			} catch (error: any) {
				vm.errorMessage = error instanceof SheetFormatError ?
					vm.t('app.sheet.error.notSheet', undefined, 'The file is not a sheet this app can open.') :
					(error?.message || String(error) || vm.t('app.sheet.error.loadFile', undefined, 'Failed to load the sheet'));
			} finally {
				vm.file.isLoading = false;
			}
		},
		/** Whether another user holds the lock of a repository file. */
		lockedByAnother(node: Node | null): boolean {
			if (!node?.isLocked) return false;
			const owner = node.lockInfo?.lockOwner || '';
			return !!owner && owner !== (this.instance?.currentUser?.id || '');
		},
		// A repository file tells when it changes: its version-control state is
		// read again. The cells are not: what is on the screen is what the user
		// is working on.
		watchFile() {
			const vm = this;
			stopWatchingFile();
			if (!handle || handle.kind !== 'repository' || !handle.watch) return;
			const path = handle.location;
			unwatchFile = handle.watch(() => { vm.refreshFileMetadata(path); });
		},
		async refreshFileMetadata(path: string | null) {
			const vm = this;
			if (!path || vm.file.path !== path || vm.file.kind !== 'repository') return;
			let node: Node | null;
			try {
				node = await vm.instance.api.content.getNode(path);
			} catch {
				return;
			}
			if (!node || vm.file.path !== path) return;
			handle = repositoryFileHandle(vm.instance.api, node, handle?.readOnly || false);
			vm.inspectorTarget = nodeToInspectorTarget(node);
			vm.file.isVersionable = node.isVersionable || false;
			vm.file.isCheckedOut = node.isCheckedOut || false;
			vm.file.baseVersionName = node.baseVersionName || '';
		},
		// ---- Saving ----
		async saveFile() {
			const vm = this;
			if (!handle || !vm.file.path || vm.isSaving || vm.file.readOnly) return;
			vm.errorMessage = '';
			try {
				const contentService = vm.instance.api.content;
				const repository = vm.file.kind === 'repository';

				if (repository && vm.file.isVersionable && !vm.file.isCheckedOut) {
					const result = await vm.showCheckoutDialog();
					if (!result.checkout) return;
					await contentService.checkout(vm.file.path);
					vm.file.isCheckedOut = true;
					vm.checkinAfterSave = result.checkinAfterSave;
				}

				vm.isSaving = true;
				const { content, saved } = vm.serialize();
				handle = await handle.write(content, SHEET_MIME);
				vm.inspectorTarget = handle.inspectorTarget();
				baseline = saved;
				vm.file.isModified = false;
				// A change made while the file was being written.
				vm.scheduleModifiedCheck();

				if (!repository) return;
				if (vm.checkinAfterSave && vm.file.isVersionable && vm.file.isCheckedOut) {
					await contentService.checkin(vm.file.path);
					vm.file.isCheckedOut = false;
					vm.checkinAfterSave = false;
					const node = await contentService.getNode(vm.file.path);
					if (node) vm.file.baseVersionName = node.baseVersionName || '';
				} else if (vm.file.isVersionable && vm.file.isCheckedOut) {
					vm.showCheckinDialog();
				}
			} catch (error: any) {
				if (error instanceof FileConflictError) {
					// A cloud file changed elsewhere since it was read: it is not
					// overwritten; the user is offered another name.
					vm.errorMessage = vm.t('app.sheet.error.conflict', undefined, 'The sheet was changed elsewhere. Save it under another name.');
					vm.openSaveAsDialog();
				} else {
					vm.errorMessage = error?.message || String(error) || vm.t('app.sheet.error.saveFile', undefined, 'Failed to save the sheet');
				}
			} finally {
				vm.isSaving = false;
			}
		},
		// ---- Save As (<wt-save-as>: a chip dragged to the Content Browser or the Desktop) ----
		openSaveAsDialog() {
			const untitled = `${this.t('app.sheet.untitled', undefined, 'Untitled')}.${SHEET_EXTENSION}`;
			this.saveAsDialog.fileName = this.file.name || untitled;
			this.saveAsDialog.visible = true;
		},
		// The chip has been written: what it wrote becomes the open file. The
		// title and the next Save are its, and a file that was read-only can be
		// written from here on.
		async onSaveAsSaved(detail: SaveAsSaved) {
			const vm = this;
			if (detail.format !== 'sheet') return;
			detail.adopted = true;
			stopWatchingFile();
			vm.file.kind = detail.cloud ? 'cloud' : 'repository';
			vm.file.path = detail.path;
			vm.file.name = detail.name;
			vm.file.isVersionable = false;
			vm.file.isCheckedOut = false;
			vm.file.baseVersionName = '';
			vm.checkinAfterSave = false;
			baseline = JSON.stringify(snapshot());
			vm.file.isModified = false;
			if (vm.file.readOnly) {
				vm.file.readOnly = false;
				await vm.applyReadOnly(false);
			}
			vm.showTitle();
			if (detail.cloud) {
				const c = detail.cloud;
				handle = cloudFileHandle(vm.instance.api, {
					provider: c.provider, driveId: c.driveId, id: c.id, name: detail.name, mimeType: detail.mimeType,
					size: null, folder: false, webUrl: c.webUrl ?? null, modified: null, created: null, nativeType: null,
					parentId: null, etag: c.etag ?? null, owner: null, shared: false, hasThumbnail: false, path: null,
					contentUrl: c.contentUrl || '',
				});
				vm.inspectorTarget = handle.inspectorTarget();
				return;
			}
			try {
				handle = await openFileHandle(vm.instance.api, { path: detail.path });
				vm.inspectorTarget = handle.inspectorTarget();
				vm.file.isVersionable = handle.node?.isVersionable || false;
				vm.file.isCheckedOut = handle.node?.isCheckedOut || false;
				vm.file.baseVersionName = handle.node?.baseVersionName || '';
				vm.watchFile();
			} catch (error: any) {
				handle = null;
				vm.inspectorTarget = null;
				vm.errorMessage = error?.message || String(error);
			}
		},
		dismissError() { this.errorMessage = ''; },
		// ---- Find and replace (left pane) ----
		// The pane's form drives a find session of the library's own: the state
		// it searches with (the term and the options) and the model that finds,
		// marks the cells, moves between them and replaces. It is what the
		// library's dialog drives, made here without the dialog. The library
		// looks again by itself when the term or an option changes and when the
		// cells change.
		toggleSidebarPanel() {
			const vm = this;
			if (vm.sidebarPanelVisible) {
				vm.sidebarPanelVisible = false;
				vm.endFinder();
				return;
			}
			vm.openFindPanel();
		},
		/** Opens the pane (also Ctrl+F, Ctrl+H) and puts the keyboard in its find field. */
		openFindPanel() {
			const vm = this;
			vm.sidebarPanelVisible = true;
			if (vm.find.term) vm.applyFindQuery();
			// Once the pane is on the screen, so that the field sees the change.
			vm.$nextTick(() => { vm.find.focusSeq++; });
		},
		/** The term and the options, as the library's find state holds them. */
		findQuery(): Partial<IFindReplaceState> {
			const f = this.find;
			return {
				findString: f.term,
				replaceString: f.replace,
				caseSensitive: f.caseSensitive,
				matchesTheWholeCell: f.wholeCell,
				findScope: f.scope as FindScope,
				findDirection: f.direction as FindDirection,
				findBy: f.by as FindBy,
			};
		},
		/**
		 * The find session, made when there is none yet. Null while no workbook
		 * is shown. Made only once the library is steady (see `steady`).
		 */
		startFinder() {
			const vm = this;
			if (finder) return finder;
			if (!univer || !workbook) return null;
			const injector = univer.__getInjector();
			const state = new FindReplaceState();
			const model = injector.createInstance(FindReplaceModel, state, injector.get(IFindReplaceService).getProviders());
			const subscription = state.state$.subscribe((s) => {
				vm.find.count = s.matchesCount;
				vm.find.position = s.matchesPosition;
				vm.find.completed = s.findCompleted;
			});
			finder = {
				state,
				model,
				end() {
					subscription.unsubscribe();
					model.dispose();
				},
			};
			// Not "revealed": that is the library's dialog showing.
			state.changeState({ ...createInitFindReplaceState(), revealed: false });
			return finder;
		},
		/** Ends the find session: the marks come off the cells. */
		endFinder() {
			const vm = this;
			if (finder) {
				const ending = finder;
				finder = null;
				try { ending.end(); } catch (e) { console.warn('[Sheet] Failed to end the find session:', e); }
			}
			vm.find.count = 0;
			vm.find.position = 0;
			vm.find.completed = false;
		},
		/**
		 * The term or an option changed: the library is given them and looks
		 * again, moving to the first match from the selected cell. An empty term
		 * takes the marks off.
		 */
		async applyFindQuery() {
			const vm = this;
			vm.find.replaced = null;
			await steady;
			vm.startFinder()?.state.changeState(vm.findQuery());
		},
		/**
		 * The session, with what the pane shows; searched now when it has
		 * nothing found (after "replace all", or before the library's own look
		 * has come round). `fresh` tells that the search was made now: the
		 * library has then moved to the first match itself.
		 */
		async searchedFinder(): Promise<{ session: NonNullable<typeof finder>; fresh: boolean } | null> {
			const vm = this;
			if (!vm.find.term) return null;
			await steady;
			const session = vm.startFinder();
			if (!session) return null;
			session.state.changeState(vm.findQuery());
			if (session.model.searched) return { session, fresh: false };
			await session.model.start();
			return { session, fresh: true };
		},
		async findNextMatch() {
			const vm = this;
			vm.find.replaced = null;
			const found = await vm.searchedFinder();
			if (found && !found.fresh) found.session.model.moveToNextMatch();
		},
		async findPreviousMatch() {
			const vm = this;
			vm.find.replaced = null;
			const found = await vm.searchedFinder();
			if (found && !found.fresh) found.session.model.moveToPreviousMatch();
		},
		/** Replaces the current match; the library then goes on to the next one. */
		async replaceCurrentMatch() {
			const vm = this;
			if (vm.file.readOnly) return;
			vm.find.replaced = null;
			const found = await vm.searchedFinder();
			if (!found) return;
			try {
				await found.session.model.replace();
			} catch (e) {
				console.warn('[Sheet] Replace failed:', e);
			}
		},
		/** Replaces every match as one change, which one undo takes back. */
		async replaceAllMatches() {
			const vm = this;
			if (vm.file.readOnly) return;
			const found = await vm.searchedFinder();
			if (!found) return;
			try {
				vm.find.replaced = await found.session.model.replaceAll();
			} catch (e) {
				console.warn('[Sheet] Replace all failed:', e);
				vm.find.replaced = { success: 0, failure: Math.max(vm.find.count, 1) };
			}
		},
		/** Escape in the pane: the current match is selected and the keyboard goes back to the sheet. */
		focusSheet() {
			try { finder?.model.focusSelection(); } catch { /* ignore */ }
			try { univer?.__getInjector().get(ILayoutService).focus(); } catch { /* ignore */ }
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
				await db.setUserSetting(userID, 'sheet', 'detailPanel', {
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
				const state = await db.getUserSetting(userID, 'sheet', 'detailPanel');
				if (state) {
					vm.detailPanelVisible = state.visible ?? false;
					vm.detailPanelWidth = state.width ?? 280;
				}
			} catch { /* ignore */ }
		},
		onInspectorOverlayChanged(open: boolean) { this.inspectorOverlayOpen = !!open; },
		onInspectorRevealItem(target: any) {
			const path = target?.path;
			if (!path) return;
			const idx = path.lastIndexOf('/');
			const parent = idx > 0 ? path.substring(0, idx) : '/';
			window.parent?.postMessage({
				type: 'open-app',
				appId: CONTENT_BROWSER_APP_ID,
				options: { initialPath: parent },
			}, window.location.origin);
		},
		// The Inspector put an older version of the file back, or cancelled its
		// checkout: the workbook is opened again from the file. (It asks first
		// when the window has unsaved changes; see inspectorOptions.)
		async onInspectorContentReverted(detail: any) {
			const vm = this;
			const path = detail?.target?.path;
			if (!path || vm.file.kind !== 'repository' || path !== vm.file.path) return;
			await vm.loadFile(path);
			vm.showTitle();
		},
		// ---- Printing ----
		/** Prints the sheet in front, as it is now (saved or not). */
		printSheet() {
			const vm = this;
			if (!workbook || vm.file.isLoading) return;
			if (!vm.preparePrint()) {
				vm.errorMessage = vm.t('app.sheet.print.empty', undefined, 'The sheet has nothing to print.');
				return;
			}
			try { window.print(); } catch (e) { console.warn('[Sheet] print failed:', e); }
			// Where the browser tells nothing of the print's end, the table stays
			// until the next print; it does not show on the screen.
		},
		/**
		 * Puts the sheet in front into the page as a table that shows on paper
		 * only, and names the page after the file (the header line and the name
		 * of a PDF). False when the sheet has nothing in it.
		 */
		preparePrint(): boolean {
			const vm = this;
			if (!workbook) return false;
			let holder = document.getElementById(PRINT_ID);
			if (!holder) {
				holder = document.createElement('div');
				holder.id = PRINT_ID;
				document.body.appendChild(holder);
			}
			const table = buildSheetTable(
				{ version: 1, type: 'univer', workbook: snapshot() || {}, display: displayOf(workbook) },
				{ sheet: workbook.getActiveSheet().getSheetId(), maxRows: PRINT_MAX_ROWS, maxColumns: PRINT_MAX_COLUMNS },
			);
			holder.replaceChildren();
			if (!table.element) return false;
			holder.appendChild(table.element);
			if (table.omittedRows > 0 || table.omittedColumns > 0) {
				const more = document.createElement('p');
				more.className = 'sheet-print-more';
				more.textContent = vm.t('app.sheet.print.more', { rows: table.omittedRows, columns: table.omittedColumns },
					`Not printed: ${table.omittedRows} more rows, ${table.omittedColumns} more columns.`);
				holder.appendChild(more);
			}
			if (!printRestore) printRestore = { title: document.title };
			document.title = vm.file.name ? vm.file.name.replace(new RegExp('\\.' + SHEET_EXTENSION + '$', 'i'), '') : vm.displayName;
			return true;
		},
		finishPrint() {
			document.getElementById(PRINT_ID)?.replaceChildren();
			if (printRestore) {
				document.title = printRestore.title;
				printRestore = null;
			}
		},
		// ---- Checkout / Checkin dialogs ----
		showCheckoutDialog(): Promise<{ checkout: boolean; checkinAfterSave: boolean }> {
			const vm = this;
			vm.checkoutDialog.visible = true;
			return new Promise((resolve) => { vm.checkoutDialog.resolve = resolve; });
		},
		onCheckoutDialogAction(action: 'checkout' | 'checkoutAndCheckin' | 'cancel') {
			const vm = this;
			if (vm.checkoutDialog.resolve) {
				vm.checkoutDialog.resolve({ checkout: action !== 'cancel', checkinAfterSave: action === 'checkoutAndCheckin' });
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
				await contentService.checkin(vm.file.path);
				vm.file.isCheckedOut = false;
				const node = await contentService.getNode(vm.file.path);
				if (node) vm.file.baseVersionName = node.baseVersionName || '';
			} catch (error: any) {
				vm.errorMessage = error?.message || String(error) || vm.t('app.sheet.error.checkin', undefined, 'Failed to checkin');
			} finally {
				vm.closeCheckinDialog();
			}
		},
		async submitCheckpoint() {
			const vm = this;
			vm.checkinDialog.isLoading = true;
			try {
				const contentService = vm.instance.api.content;
				await contentService.checkpoint(vm.file.path);
				const node = await contentService.getNode(vm.file.path);
				if (node) vm.file.baseVersionName = node.baseVersionName || '';
			} catch (error: any) {
				vm.errorMessage = error?.message || String(error) || vm.t('app.sheet.error.checkpoint', undefined, 'Failed to create checkpoint');
			} finally {
				vm.closeCheckinDialog();
			}
		},
		// ---- The library's questions ----
		/** Shows a question of the library's; one at a time, an earlier one is answered no. */
		showLibraryConfirm(request: ConfirmRequest): Promise<boolean> {
			const vm = this;
			vm.answerLibraryConfirm(false);
			Object.assign(vm.libraryConfirm, request, { visible: true });
			return new Promise((resolve) => { libraryConfirmResolve = resolve; });
		},
		answerLibraryConfirm(yes: boolean) {
			const resolve = libraryConfirmResolve;
			libraryConfirmResolve = null;
			this.libraryConfirm.visible = false;
			this.libraryConfirm.id = '';
			resolve?.(yes);
		},
		// ---- Close confirmation ----
		async confirmClose(): Promise<boolean> {
			const vm = this;
			// A change of this very moment has not been looked at yet.
			if (modifiedTimer && workbook && !vm.file.readOnly) {
				clearTimeout(modifiedTimer);
				modifiedTimer = null;
				vm.file.isModified = JSON.stringify(snapshot()) !== baseline;
			}
			if (!vm.file.isModified) return true;
			const result = await vm.showCloseConfirmDialog();
			if (result === 'cancel') return false;
			if (result === 'save') {
				await vm.saveFile();
				if (vm.file.isModified) return false;
			}
			return true;
		},
		showCloseConfirmDialog(): Promise<CloseChoice> {
			const vm = this;
			vm.closeConfirmDialog.visible = true;
			return new Promise((resolve) => { vm.closeConfirmDialog.resolve = resolve; });
		},
		onCloseConfirmDialogAction(action: CloseChoice) {
			const vm = this;
			if (vm.closeConfirmDialog.resolve) vm.closeConfirmDialog.resolve(action);
			vm.closeConfirmDialog.visible = false;
			vm.closeConfirmDialog.resolve = null;
		},
	},
};

// Mount immediately. The screen itself is behind the readiness gate
// (<template v-if="isReady"> in index.html), which appLaunch opens once the
// component templates are loaded.
VDOM.createApp(App).mount('#app');
