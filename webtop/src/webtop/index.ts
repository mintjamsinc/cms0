import { WebtopContext } from './global.js';
import { VDOM } from '@mintjamsinc/ichigojs';
import { WebtopAPI } from './services/webtop-api.js';
import { User } from './services/user-service.js';
import { forgetAvatar } from './services/avatars.js';
import { Application, ApplicationInstance, CLOCK_TICK_EVENT, type AppWidget, type WidgetArrange, type WidgetLayer } from './services/webtop-service.js';
import type { ListAppsResult } from './services/webtop-service-graphql.js';
import {
	WidgetStore,
	MAX_WIDGET_PLACEMENTS,
	anchorRect,
	areaCells,
	areaFree,
	cellAreaRect,
	cellPlacementFields,
	cellsForPixels,
	clampArea,
	clampCells,
	nearestFreeArea,
	parsePlacements,
	placementRect,
	resolveCellPlacements,
	widgetCellRange,
	type CellArea,
	type ResolvedCells,
	type WidgetPlacement,
	type WidgetRect,
} from './services/widget-store.js';
import { DESKTOP_GRID, gridFor, remPixels, type DesktopGrid } from './services/desktop-layout-store.js';
import type { SessionData, SessionEntry } from './services/session-manager.js';
import { WebtopUtil } from './services/webtop-util.js';
import './components/wt-window.js';
import './components/wt-desktop-icons.js';
import './components/wt-widget.js';
import { loadSavedWindowSize } from './components/wt-window.js';
import { UrlUtils, type UrlInfo } from './utils/url.js';
import { BUILD_VERSION, appIconQuery } from './utils/build-version.js';
import { MetadataDefinitionCache } from './services/metadata-cache.js';
import { I18nService } from './services/webtop-i18n-service.js';
import {
	createLocalizationSnapshot,
	refreshLocalization,
	handleLocalizationMessage,
	translate,
} from './composables/use-localization.js';
import { deleteContentItems, type DeleteJobHandle, type DeleteJobProgress } from './services/content-delete.js';
import { downloadContentAsZip, zipFilenameFor, type ArchiveJobHandle, type ArchiveJobProgress } from './services/content-archive.js';
import { readSaveDrag, clearSaveDrag, saveDropAllowedAt, writeSaveDrop, SaveSourceError, type SaveDrag } from './lib/save-drop.js';
import { handToComputer, type ExtensionQuestion } from './lib/extension-module.js';
import { DesktopIconMenu } from './services/desktop-icon-menu.js';
import { fileActionItems, fileActionTargets, runFileAction } from './services/desktop-file-actions.js';
import { newFileContent, newFileTitleKey, newFileTypesOf, withExtension, type NewFileType } from './lib/new-file-types.js';
import { CONTENT_BROWSER_APP_ID, openUrlOf } from './lib/open-file.js';
import { parseOpenPath, candidatesFor, nameOfUrl, type Candidates, type OpenRequest, type OpenResult, type OpenTarget } from './lib/open-request.js';
import { MimeTypes } from './utils/mime-types.js';
import { type JobStatus, type TopicMessageEvent, isFolderNode } from './graphql/types.js';
import { notificationStore, notificationActions, type Notification, type NotificationText } from './stores/notification-store.js';
import { NOTIFICATIONS_TOPIC, toNotice, isExpired, type Notice, type NoticeAction } from './lib/notifications.js';
import { playNoticeSound } from './lib/notice-sound.js';
import type { WebtopNotice } from './services/notice-service-graphql.js';

// Re-export GraphQL, services, stores, realtime, utilities, and composables for external use
export * from './graphql/index.js';
export * from './services/content-service-graphql.js';
export * from './services/metadata-cache.js';
export * from './services/webtop-i18n-service.js';
export * from './services/bpm-service-graphql.js';
export * from './services/eip-service-graphql.js';
export * from './services/webtop-service-graphql.js';
export * from './services/notice-service-graphql.js';
export * from './stores/index.js';
export * from './realtime/index.js';
export { UrlUtils } from './utils/url.js';
export { BUILD_VERSION, CACHE_BUSTER, appendCacheBuster } from './utils/build-version.js';
// Re-export composables excluding PageInfo and Connection which conflict with graphql exports
export {
  useAsync,
  usePaginated,
  useNode,
  useNodeList,
  useSearch,
  useNodeMutations,
  useXPath,
  useTask,
  useTaskList,
  useTaskCounts,
  useTaskMutations,
  useProcessDefinitions,
  useProcessInstance,
  useProcessOperations,
  useRoute,
  useRouteList,
  useRouteStatistics,
} from './composables/index.js';

// Single shared keydown handler reference for the app popup.
// Kept at module scope because ichigo.js treats every methods-entry as a
// function (a null-valued field in methods triggers a binding warning).
let popupIframeEscHandler: ((e: KeyboardEvent) => void) | null = null;
// The documents the handler is on, to take it off the same ones.
let popupIframeEscDocuments: Document[] = [];

/**
 * The documents of the app windows and of the frames inside them (a BPMN
 * form in the Tasks app), as far as they are same-origin: a cross-origin
 * frame's document cannot be read and is left out.
 */
function appFrameDocuments(): Document[] {
	const found: Document[] = [];
	const collect = (iframe: HTMLIFrameElement) => {
		let doc: Document | null = null;
		try {
			doc = iframe.contentDocument;
		} catch { /* cross-origin */ }
		if (!doc || found.includes(doc)) return;
		found.push(doc);
		for (const inner of Array.from(doc.querySelectorAll('iframe'))) {
			collect(inner as HTMLIFrameElement);
		}
	};
	for (const iframe of Array.from(document.querySelectorAll('iframe[data-app-id]'))) {
		collect(iframe as HTMLIFrameElement);
	}
	return found;
}

// How long a window has to answer whether it may be closed before it is
// brought to the front: by then it is asking the user.
const CLOSE_QUESTION_MS = 200;
// How long a toast stays, and how many stack at the corner at once.
const TOAST_MS = 8000;
const MAX_TOASTS = 4;
// The longest a persistent toast (an incoming call) stays, whatever its `until` says.
const PERSISTENT_TOAST_MAX_MS = 120000;
// How long after the last change to the user's notice list it is read again.
const NOTICE_RELOAD_MS = 250;
// How long after the last node event under apps/ the app list is re-read:
// an installation writes an app's files one by one.
const APPS_RELOAD_DEBOUNCE_MS = 1000;
// While apps are installed but not listed yet, the boot screen reads the list
// again this often, and gives up waiting after APPS_PENDING_LIMIT_MS.
const APPS_PENDING_POLL_MS = 2000;
const APPS_PENDING_LIMIT_MS = 120000;
// The notices the shell has seen in the store, so that a toast is shown for
// each one that is new, wherever it came from. Module scope: not reactive.
let knownNoticeIDs = new Set<string>();

/** A notice from the topic, which anyone signed in may publish to: it neither stays nor plays a sound. */
function fromTopic(notice: Notice | null): Notice | null {
	if (!notice) return null;
	const { persistent, sound, ...rest } = notice;
	return rest;
}

// Desktop widgets. z-index bands: placements on the desktop layer sit between
// the icons and #window-layer (z-index 200 in style.css), pinned ones above it;
// all of them stay below the Dock (1000). Module scope: not reactive (the store
// has private fields, which a reactive proxy cannot reach).
const WIDGET_Z_DESKTOP = 100;
const WIDGET_Z_PINNED = 300;
// A placement an app reveals (ApplicationInstance.revealWidget) shows above
// the pinned ones until a window is used again.
const WIDGET_Z_REVEALED = 400;
const WIDGET_HIGHLIGHT_MS = 1200;
const WIDGET_RESYNC_MS = 500;
let widgetStore: WidgetStore | null = null;
// What apps add to the icons' menu. Outside the reactive state: it holds the
// modules' instances, which must not be proxied.
let desktopIconMenu: DesktopIconMenu | null = null;
let widgetZSeed = 0;
let widgetHighlightTimer: ReturnType<typeof setTimeout> | null = null;
let widgetResyncTimer: ReturnType<typeof setTimeout> | null = null;
let widgetResizeHandler: (() => void) | null = null;
let widgetPageHideHandler: (() => void) | null = null;

async function loadComponent(relPath: string): Promise<void> {
	const res = await fetch(`./components/${relPath}?v=${BUILD_VERSION}`);
	const html = await res.text();
	const doc = new DOMParser().parseFromString(html, 'text/html');
	for (const tmpl of Array.from(doc.querySelectorAll('template'))) {
		document.body.appendChild(tmpl);
	}
}

const WtDesktop = {
	data() {
		return {
			isReady: false,
			// Reactive Localization snapshot for the shell itself. `t()` and the
			// menubar clock read this, so the desktop, menus and dialogs repaint
			// the moment the user changes their language / region preference or
			// an i18n bundle is hot-reloaded. See composables/use-localization.ts.
			localization: createLocalizationSnapshot(),
			username: null,
			avatarURL: null,
			isMenuOpen: false,
			logoURL: null,
			// The workspace this desktop is bound to. The shell and every app
			// are served from the workspace they operate on, so switching is a
			// navigation to the target workspace's webtop, not an in-place
			// endpoint swap. The label shows the workspace's display name when
			// one is configured, falling back to its (immutable) name.
			workspaceName: '',
			// Cached workspace list backing the switcher, kept live by the
			// `workspaceChanged` subscription so stopped workspaces drop out and
			// freshly started ones appear without a manual refresh.
			workspaceList: [] as any[],
			workspaceListUnsub: null as null | (() => void),
			// The app list is kept live by a deep `nodeChanged` watch on the
			// apps folder: an app installed, upgraded or removed (by the package
			// installer or by hand) shows in the start menu without a reload.
			// Reloads are debounced, as an installation writes many files.
			appsUnsub: null as null | (() => void),
			_appsReloadTimer: null as any,
			displayDate: null,
			displayTime: null,
			sortedApps: null,
			// Start-menu category sections: [{ id, apps }]. Ordered by localized
			// label at render time via orderedStartMenuGroups().
			startMenuGroups: [] as { id: string; apps: any[] }[],
			// Ids of collapsed category sections. In-memory only (not persisted);
			// sections default to expanded and reset on reload.
			collapsedCategories: [] as string[],
			timerId: null,
			_clockDate: '',
			appInstances: [],
			activeAppInstanceID: null as string | null,
			maximizedWindowIDs: [] as string[],
			minimizedWindowIDs: [] as string[],
			// Dock hover preview state. Hovering a dock entry opens a horizontal
			// preview popover above it. Hovering an individual card "peeks" the
			// corresponding window by hiding all others (z-index unchanged).
			hoverDockAppID: null as string | null,
			peekedInstanceID: null as string | null,
			_dockHideTimer: null as any,
			// Live UI hints pushed by apps via instance.setDisplayInfo().
			// Keyed by instance.id. Stored as a reactive object so the Dock
			// preview re-renders when an app updates its state without
			// requiring the shell to call back into the iframe realm.
			instanceDisplayInfo: {} as Record<string, { subtitle: string }>,
			// What each app's window is showing (instance.id -> key), told by
			// the app with setAppContext(); a notice about it is not raised
			// while that window is active. See lib/notifications.ts.
			instanceContext: {} as Record<string, string>,
			// Notices: a mirror of the notification store (newest first) for
			// the toasts and the notification center. Most are kept for the
			// user on the server and read from there whenever the list
			// changes; see startNotifications().
			notifications: [] as Notification[],
			unreadNotificationCount: 0,
			// Ids of the notices shown as toasts right now, oldest first.
			toastIDs: [] as string[],
			notificationCenterOpen: false,
			_notificationUnsub: null as null | (() => void),
			_notificationTopicUnwatch: null as null | (() => void),
			_noticeFolderUnwatch: null as null | (() => void),
			_noticeStreamUnwatch: null as null | (() => void),
			_noticeReloadTimer: null as any,
			_toastTimers: {} as Record<string, any>,
			// How to stop the sound of each toast that plays one.
			_toastSounds: {} as Record<string, () => void>,
			// Session save overlay
			showSaveSessionOverlay: false,
			sessionNameInput: '',
			// Whether saving ends with signing out
			sessionSaveSignsOut: false,
			sessionSaving: false,
			sessionSaveError: '',
			// Session picker overlay (shown at startup, and from the start menu)
			showSessionPicker: false,
			sessionPickerAtStartup: false,
			sessionPickerList: [] as SessionEntry[],
			selectedSessionID: null as string | null,
			// Restoring overlay
			restoringSession: false,
			// Context menu of the shell itself (desktop icons, dock, ...): the
			// chosen id goes to `onAction`. Apps raise theirs with
			// instance.popup (the app popup below).
			contextMenu: {
				visible: false,
				x: 0,
				y: 0,
				// `variant` selects the layout: 'list' (default vertical menu) or
				// 'swatch-grid' (a compact grid of colour swatches, e.g. a colour
				// picker). `columns` is the grid width when variant is 'swatch-grid'.
				// Items may carry `swatch` (a CSS colour rendered as a dot/tile) and
				// `selected` (marks the current choice).
				variant: 'list' as 'list' | 'swatch-grid',
				columns: 6,
				items: [] as { id: string; label: string; icon?: string; iconSvg?: string; swatch?: string; selected?: boolean; danger?: boolean; type?: string }[],
				onAction: null as ((id: string) => void) | null,
				// Raised from inside a shell dialog (e.g. the New File type
				// selector): stacks the menu above .session-overlay.
				overDialog: false,
			},
			// Desktop folder state. Set in onMounted by probing
			// /home/users/{userID}/Desktop. Existing users created before this
			// feature won't have one — drop/paste then shows desktopAlert.
			hasDesktopFolder: false,
			desktopFolderPath: '' as string,
			// Desktop widgets (components/wt-widget.ts, services/widget-store.ts).
			// The array is never reordered: v-for would move the rows, and a
			// moved iframe reloads. Stacking within a layer is widgetZ instead
			// (placement id -> a seed that grows each time one is raised).
			widgetPlacements: [] as WidgetPlacement[],
			widgetZ: {} as Record<string, number>,
			highlightedWidgetID: null as string | null,
			revealedWidgetID: null as string | null,
			// Placement id → the window it is hidden for, until that window
			// closes (ApplicationInstance.setWidgetVisible). Never saved.
			hiddenWidgets: {} as Record<string, string>,
			desktopSize: { width: 0, height: 0 },
			// While a widget on the grid is moved or resized: the box of the
			// cells it will land in (#desktop-area pixels).
			widgetCellTarget: null as { id: string; rect: WidgetRect } | null,
			// "Add Widget" dialog. `at` is where the desktop was right-clicked,
			// in #desktop-area coordinates.
			widgetPicker: {
				visible: false,
				at: null as { x: number; y: number } | null,
				entries: [] as { key: string; app: Application; widget: AppWidget; placed: boolean }[],
			},
			desktopAlert: {
				visible: false,
				title: '',
				message: '',
			},
			// A question with buttons: an extension's (ctx.ask), or the one
			// asked before another user's lock is released.
			desktopQuestion: {
				visible: false,
				question: null as ExtensionQuestion | null,
				resolve: null as null | ((id: string | null) => void),
			},
			// The sign-in is gone (see graphql/auth.ts): the overlay stays until
			// the same user has signed in again in the popup.
			reauth: {
				visible: false,
				blocked: false,
			},
			// Rename dialog for a single desktop icon. Item is captured on open
			// so subsequent selection changes don't redirect the rename target.
			desktopRenameDialog: {
				visible: false,
				item: null as any,
				newName: '',
				isLoading: false,
				errorMessage: '',
			},
			// The list to pick the app that opens a file (instance.open with
			// choose). Items are plain { id, title, icon }: the apps themselves
			// hold private fields a reactive proxy cannot reach.
			openChooser: {
				visible: false,
				name: '',
				items: [] as { id: string; title: string; icon: string }[],
				selectedId: '',
				style: '',
			},
			// New Folder / New File dialogs for the empty-area menu. Both
			// create in the Desktop folder, like Content Browser's do in the
			// folder being browsed.
			desktopNewFolderDialog: {
				visible: false,
				name: '',
				isLoading: false,
				errorMessage: '',
			},
			desktopNewFileDialog: {
				visible: false,
				name: '',
				// The types the installed apps declare, read when the dialog opens.
				types: [] as NewFileType[],
				fileType: '',
				isLoading: false,
				errorMessage: '',
			},
			// Confirmation dialog shown before running a desktop delete.
			// Items are captured at open time so subsequent selection changes
			// don't affect what gets deleted on submit.
			desktopDeleteDialog: {
				visible: false,
				items: [] as any[],
			},
			// Async delete monitor for the desktop. Mirrors content-browser's
			// deleteMonitor; populated only when the helper takes the async
			// path (folders or multi-select).
			desktopDeleteMonitor: null as null | {
				jobId: string;
				handle: DeleteJobHandle;
				itemsTotal: number;
				itemsProcessed: number;
				itemsDeleted: number;
				currentPath: string;
				status: JobStatus;
				errorMessage: string;
				isFinished: boolean;
				isAborting: boolean;
			},
			// The ZIP being made for a download of a folder or several items.
			desktopArchiveMonitor: null as null | {
				jobId: string;
				handle: ArchiveJobHandle;
				filename: string;
				itemsTotal: number;
				itemsProcessed: number;
				itemsArchived: number;
				currentFile: string;
				status: JobStatus;
				errorMessage: string;
				isFinished: boolean;
				isAborting: boolean;
			},
			// Selection state for desktop icons. Source-of-truth lives here so
			// rubber-band, click and context-menu paths stay consistent.
			desktopItems: [] as { id: string; path: string; name: string; isCollection: boolean; mimeType?: string; isReferenceable: boolean; downloadURL?: string | null }[],
			// How the icons are laid out: owned by wt-desktop-icons and
			// mirrored here for the context menu and drop handling.
			desktopLayoutMode: 'auto' as 'auto' | 'manual',
			desktopSelectedIds: [] as string[],
			desktopLastSelectedIndex: -1,
			desktopDragOverItemID: null as string | null,
			// Rubber-band selection rectangle, in #desktop-area-relative coords.
			desktopDragSelection: {
				active: false,
				startX: 0,
				startY: 0,
				currentX: 0,
				currentY: 0,
				additive: false,            // true if Ctrl/Meta held at start
				baseSelection: [] as string[],
			},
			// Upload monitor — drives the upload-overlay + cancel button.
			// Shape mirrors content-browser/app.ts so the same template can
			// render for OS uploads, paste and Content Browser drops.
			desktopUploadMonitor: null as null | {
				isCanceled: boolean;
				target: { currentFile: string; progressPercent: number };
				cancel(): void;
			},
			desktopConflictDialog: {
				visible: false,
				resolve: null as null | ((action: string) => void),
			},
			desktopErrorMessage: '',
			// App popup state — single shared instance; only one popup at a time.
			// Apps request a popup via instance.popup.open(); the PopupService
			// (shell-realm) dispatches CustomEvents on document — see below.
			popup: {
				visible: false,
				popupId: null as string | null,
				sourceAppId: null as string | null,
				x: 0,
				y: 0,
				placement: 'bottom-start' as 'bottom-start' | 'bottom-end' | 'top-start' | 'top-end',
				items: [] as any[],            // (PopupItem | PopupSeparator)[] | PopupGroup[]
				variant: 'list' as 'list' | 'swatch-grid',
				columns: 6,
				minWidth: 0,
				maxHeight: 0,
				anchorWidth: 0,
				anchorHeight: 0,
			},
		};
	},
	computed: {
		currentDate() {
			return new Date();
		},
		// The name is taken by an icon already on the desktop.
		desktopNewFolderNameExists(): boolean {
			const name = this.desktopNewFolderDialog.name.trim().toLowerCase();
			if (!name) return false;
			return this.desktopItems.some((i: any) => i.name.toLowerCase() === name);
		},
		desktopNewFileNameExists(): boolean {
			const name = this.desktopNewFileDialog.name.trim();
			if (!name) return false;
			const fileType = this.desktopNewFileDialog.types.find((o: NewFileType) => o.id === this.desktopNewFileDialog.fileType);
			if (!fileType) return false;
			const fullName = withExtension(name, fileType).toLowerCase();
			return this.desktopItems.some((i: any) => i.name.toLowerCase() === fullName);
		},
		popupStyle() {
			const p = (this as any).popup;
			const style: Record<string, string> = {
				left: p.x + 'px',
				top: p.y + 'px',
			};
			if (p.variant === 'swatch-grid') {
				style.gridTemplateColumns = 'repeat(' + p.columns + ', 1fr)';
				return style;
			}
			let min = p.minWidth || p.anchorWidth;
			if (!min || min < 160) min = 160;
			if (min) style.minWidth = min + 'px';
			if (p.maxHeight) style.maxHeight = p.maxHeight + 'px';
			return style;
		},
		dockEntries() {
			const groups = new Map<string, { app: Application; instances: ApplicationInstance[] }>();
			for (const inst of this.appInstances) {
				const id = inst.app.id;
				let group = groups.get(id);
				if (!group) {
					group = { app: inst.app, instances: [] };
					groups.set(id, group);
				}
				group.instances.push(inst);
			}
			return Array.from(groups.values());
		},
		dockHidden() {
			return (this as any).maximizedWindowIDs.length > 0;
		},
		// A placement whose app or widget is gone (uninstalled, no longer
		// permitted) is kept but not shown; installing the app again brings it
		// back where it was.
		visibleWidgetPlacements() {
			const vm = this as any;
			const apps: Application[] = window.Webtop?.apps || [];
			return vm.widgetPlacements.filter((p: WidgetPlacement) => {
				const app = apps.find((a) => a.id === p.appId);
				return !!app && app.widgets.some((w) => w.identifier === p.widget);
			});
		},
		// The grid the icons and the widgets on it share, as big as the desktop.
		desktopGrid(): DesktopGrid {
			const vm = this as any;
			return gridFor(vm.desktopSize.width, vm.desktopSize.height, remPixels());
		},
		// Where the widgets on the grid are shown, and the cells they use.
		widgetCellLayout(): ResolvedCells {
			const vm = this as any;
			return resolveCellPlacements(vm.visibleWidgetPlacements, vm.desktopGrid);
		},
		widgetBlockedCells(): string[] {
			return (this as any).widgetCellLayout.blocked;
		},
		// Placement id → its box in #desktop-area pixels, for the widgets on the grid.
		widgetCellRects(): Record<string, WidgetRect> {
			const vm = this as any;
			const rem = remPixels();
			const out: Record<string, WidgetRect> = {};
			const areas = vm.widgetCellLayout.areas;
			for (const id of Object.keys(areas)) out[id] = cellAreaRect(areas[id], rem);
			return out;
		},
		widgetCellTargetStyle() {
			const vm = this as any;
			const t = vm.widgetCellTarget;
			if (!t) return {};
			return {
				left: t.rect.x + 'px',
				top: t.rect.y + 'px',
				width: t.rect.width + 'px',
				height: t.rect.height + 'px',
				'z-index': String(vm.widgetZIndexes[t.id] || 0),
			};
		},
		// z-index per placement: its layer's band plus its rank in that layer.
		widgetZIndexes() {
			const vm = this as any;
			const out: Record<string, number> = {};
			for (const layer of ['desktop', 'pinned'] as WidgetLayer[]) {
				const band = layer === 'pinned' ? WIDGET_Z_PINNED : WIDGET_Z_DESKTOP;
				vm.widgetPlacements
					.filter((p: WidgetPlacement) => p.layer === layer)
					.sort((a: WidgetPlacement, b: WidgetPlacement) => (vm.widgetZ[a.id] || 0) - (vm.widgetZ[b.id] || 0))
					.forEach((p: WidgetPlacement, i: number) => { out[p.id] = band + 1 + i; });
			}
			if (vm.revealedWidgetID && out[vm.revealedWidgetID] !== undefined) {
				out[vm.revealedWidgetID] = WIDGET_Z_REVEALED;
			}
			return out;
		},
		hoveredDockEntry() {
			const id = (this as any).hoverDockAppID;
			if (!id) return null;
			return (this as any).dockEntries.find(
				(e: { app: Application }) => e.app.id === id,
			) || null;
		},
		desktopSelectionRect() {
			const d = (this as any).desktopDragSelection;
			return {
				left: Math.min(d.startX, d.currentX),
				top: Math.min(d.startY, d.currentY),
				right: Math.max(d.startX, d.currentX),
				bottom: Math.max(d.startY, d.currentY),
			};
		},
		desktopSelectionStyle() {
			const r = (this as any).desktopSelectionRect;
			return {
				left: r.left + 'px',
				top: r.top + 'px',
				width: (r.right - r.left) + 'px',
				height: (r.bottom - r.top) + 'px',
			};
		},
		activeAppName() {
			if (!this.activeAppInstanceID) return '';
			const inst = this.appInstances.find((i: ApplicationInstance) => i.id === this.activeAppInstanceID);
			return inst?.app ? (this as any).appTitle(inst.app) : '';
		},
	},
	methods: {
		async onMounted() {
			const vm = this;

			// API初期化（デフォルトのテーマと壁紙も適用される）
			await window.Webtop.api.initialize();

			// ゲストユーザーの場合はログインへ
			if (window.Webtop.currentUser.isAnonymous) {
				window.location.href = '/bin/auth.cgi/saml2/login?RelayState=' + encodeURIComponent(window.location.href);
				return;
			}

			vm.watchSignIn();

			// Register the webtop service worker (best-effort). It lets the
			// text-editor preview reproduce published pages by rewriting their
			// site-root-absolute asset URLs to the preview mount; all other
			// traffic is passed through untouched. './sw.js' resolves to the
			// webtop root so its scope covers every app iframe. Requires a secure
			// context — when unavailable the preview falls back to its base-tag
			// relative-path rendering, so registration failure is non-fatal.
			if ('serviceWorker' in navigator) {
				navigator.serviceWorker.register('./sw.js').catch((err) => {
					console.warn('[webtop] Service worker registration failed:', err);
				});
			}

			vm.username = window.Webtop.currentUser.fullName || window.Webtop.currentUser.id;
			vm.workspaceName = window.Webtop.api.workspace;

			// Seed the switcher's workspace list and keep it live: when any
			// workspace starts or stops anywhere in the repository, re-read the
			// list so the switcher only ever offers selectable (running)
			// workspaces and shows the current one's display name.
			vm.refreshWorkspaceList();
			try {
				vm.workspaceListUnsub = window.Webtop.api.eventHub?.watchWorkspaces(() => vm.refreshWorkspaceList()) || null;
			} catch (err) {
				console.warn('[Webtop] Failed to subscribe to workspace changes:', err);
			}

			// Seed the shell's localization snapshot now that the API (and with it
			// LocalizationManager) is initialized. `window.Webtop` acts as the
			// context: its `api.localization` / `api.i18n` back the helpers.
			refreshLocalization(vm.localization, window.Webtop);

			// I18n バンドルキャッシュの初期化を開始。残りの起動処理（アバター、
			// テーマ、アプリ一覧など）と並行して読み込み、boot indicator を消す
			// 直前に完了を待つ（下記参照）。これにより、デスクトップの初回描画が
			// 最初から利用者の表示言語で行われ、起動後に言語が切り替わって見える
			// ことがなくなる。
			const i18nReady = window.Webtop.initI18n().then(() => {
				// Bundles loaded — bump the snapshot revision so every t() binding
				// resolves against the loaded bundles on the desktop's first paint.
				handleLocalizationMessage('i18n-bundles-updated', vm.localization, window.Webtop);
			}).catch((err: any) => {
				// 読み込みに失敗しても起動は継続する（フォールバック表示）。
				console.warn('[Webtop] Failed to initialize i18n bundles cache:', err);
			});

			// The user's photo, or an identicon when none is set.
			vm.avatarURL = `url(${await window.Webtop.currentUser.getPhotoURL()})`;

			// Probe the user's Desktop folder. New users get one auto-created at
			// registration time; existing users may not have one yet, in which
			// case drop/paste is rejected with desktopAlert.
			try {
				const userId = window.Webtop.currentUser.id;
				vm.desktopFolderPath = `/home/users/${userId}/Desktop`;
				const desktopNode = await window.Webtop.api.content.getNode(vm.desktopFolderPath);
				vm.hasDesktopFolder = !!desktopNode;
			} catch {
				vm.hasDesktopFolder = false;
			}

			// ユーザーにパーソナライズされたテーマと壁紙を適用
			await window.Webtop.api.theme.applyTheme();
			await window.Webtop.api.wallpaper.applyWallpaper();

			// アプリケーションをロード。インストールされたばかりのアプリ（新しい
			// イメージの初回起動で同梱パッケージが入ったとき）は、検索インデックスに
			// 載るまで一覧に出ない。その間は起動画面のままで待つ（waitForApps）。
			let listing = await window.Webtop.api.webtop.listApps();
			if (listing.pending > 0) {
				listing = await vm.waitForApps(listing, i18nReady);
			}
			window.Webtop.apps = listing.apps;
			vm.sortedApps = window.Webtop.sortedApps;
			vm.startMenuGroups = window.Webtop.startMenuCategoryGroups;

			// Keep the list live (see appsUnsub). Watched only after the first
			// load, so a change arriving in between is picked up by the reload.
			try {
				vm.appsUnsub = window.Webtop.api.eventHub?.watchNode(
					UrlUtils.getAppsPath(window.Webtop.rootPath),
					() => vm.scheduleAppsReload(),
					true, // deep - app.yml and the app's files live below the app folder
				) || null;
			} catch (err) {
				console.warn('[Webtop] Failed to subscribe to app changes:', err);
			}

			// メタデータ定義キャッシュを初期化（バックグラウンド）
			window.Webtop.initMetadataDefinitions().catch((err: any) => {
				console.warn('[Webtop] Failed to initialize metadata definitions cache:', err);
			});
			// onTimer内で初回必ず commit される

			// ロゴ設定（アセットを廃止）
			// vm.logoURL = await window.Webtop.api.resource.getResource('asset:logo');

			// 日時表示タイマー開始
			vm.onTimer();
			vm.timerId = setInterval(() => {
				vm.onTimer();
			}, 5000);
			vm.scheduleMinute();

			// イベント
			document.addEventListener('app-instance-closed', (event: CustomEvent) => {
				const index = vm.appInstances.findIndex(instance => {
					return instance.id == event.detail.id;
				});
				if (index != -1) {
					vm.appInstances.splice(index, 1);
				}
				if (vm.activeAppInstanceID === event.detail.id) {
					vm.activeAppInstanceID = null;
				}
				vm.showWidgetsHiddenFor(event.detail.id);
				if (vm.instanceContext[event.detail.id] !== undefined) {
					const next = { ...vm.instanceContext };
					delete next[event.detail.id];
					vm.instanceContext = next;
				}
				const mIdx = vm.maximizedWindowIDs.indexOf(event.detail.id);
				if (mIdx !== -1) {
					vm.maximizedWindowIDs.splice(mIdx, 1);
				}
				const minIdx = vm.minimizedWindowIDs.indexOf(event.detail.id);
				if (minIdx !== -1) {
					vm.minimizedWindowIDs.splice(minIdx, 1);
				}
				if (vm.peekedInstanceID === event.detail.id) {
					vm.clearPeek();
				}
				if (vm.instanceDisplayInfo[event.detail.id]) {
					const next = { ...vm.instanceDisplayInfo };
					delete next[event.detail.id];
					vm.instanceDisplayInfo = next;
				}
			});

			// Apps push display info (subtitle, etc.) via
			// instance.setDisplayInfo(). Keep the value in shell-side
			// reactive state so the Dock preview reflects the latest value
			// without crossing realm boundaries during render.
			document.addEventListener('window-display-info-changed', (event: CustomEvent) => {
				const { id, info } = event.detail || {};
				if (!id) return;
				vm.instanceDisplayInfo = {
					...vm.instanceDisplayInfo,
					[id]: { subtitle: (info && typeof info.subtitle === 'string') ? info.subtitle : '' },
				};
			});

			// ウィンドウ最大化状態の追跡（Dockの表示制御に使用）
			document.addEventListener('window-maximize-changed', (event: CustomEvent) => {
				const { id, maximized } = event.detail;
				const idx = vm.maximizedWindowIDs.indexOf(id);
				if (maximized && idx === -1) {
					vm.maximizedWindowIDs.push(id);
				} else if (!maximized && idx !== -1) {
					vm.maximizedWindowIDs.splice(idx, 1);
				}
			});

			// ウィンドウ最小化状態の追跡（Dockプレビューでの表示に使用）
			document.addEventListener('window-minimize-changed', (event: CustomEvent) => {
				const { id, minimized } = event.detail;
				const idx = vm.minimizedWindowIDs.indexOf(id);
				if (minimized && idx === -1) {
					vm.minimizedWindowIDs.push(id);
				} else if (!minimized && idx !== -1) {
					vm.minimizedWindowIDs.splice(idx, 1);
				}
			});

			// アクティブウィンドウの追跡
			document.addEventListener('window-activated', (event: CustomEvent) => {
				vm.activeAppInstanceID = event.detail.id;
				// A revealed widget goes back to its layer once a window is used.
				vm.revealedWidgetID = null;
			});
			document.addEventListener('window-deactivated', (event: CustomEvent) => {
				if (vm.activeAppInstanceID === event.detail.id) {
					vm.activeAppInstanceID = null;
				}
			});

			// Desktop widgets: wt-widget, WidgetInstance and the preferences
			// subscription (webtop-api.ts) talk to the shell through these.
			document.addEventListener('widget-add', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				vm.addWidget(d.appId, d.widgetId, { layer: d.layer, arrange: d.arrange })
					.then((id: string | null) => { if (typeof d.resolve === 'function') d.resolve(id); });
			});
			document.addEventListener('widget-activated', (e: Event) => {
				vm.raiseWidget((e as CustomEvent).detail?.id);
			});
			document.addEventListener('widget-moved', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				vm.onWidgetMoved(d.id, d.rect, d.gesture);
			});
			document.addEventListener('widget-cell-preview', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				vm.onWidgetCellPreview(d.id, d.rect, d.gesture);
			});
			document.addEventListener('widget-removed', (e: Event) => {
				vm.removeWidgetPlacement((e as CustomEvent).detail?.id);
			});
			document.addEventListener('webtop-widget-menu', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				vm.showWidgetMenu(d.id, d.x, d.y);
			});
			document.addEventListener('widget-list', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				if (typeof d.resolve !== 'function') return;
				d.resolve(vm.widgetPlacements
					.filter((p: WidgetPlacement) => p.appId === d.appId)
					.map((p: WidgetPlacement) => ({ id: p.id, widget: p.widget, layer: p.layer, arrange: p.arrange, visible: !vm.hiddenWidgets[p.id] })));
			});
			document.addEventListener('widget-reveal', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				vm.revealWidget(d.appId, d.id);
			});
			document.addEventListener('widget-set-visible', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				vm.setWidgetVisible(d.appId, d.id, d.visible !== false, d.windowId);
			});
			document.addEventListener('widget-set-layer', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				const placement = vm.widgetPlacements.find((p: WidgetPlacement) => p.id === d.id);
				if (placement && placement.appId === d.appId && (d.layer === 'desktop' || d.layer === 'pinned')) {
					vm.setWidgetLayer(d.id, d.layer);
				}
			});
			document.addEventListener('webtop-widgets-changed', (e: Event) => {
				vm.onWidgetsChanged((e as CustomEvent).detail || {});
			});
			widgetResizeHandler = () => vm.measureDesktop();
			window.addEventListener('resize', widgetResizeHandler);
			widgetPageHideHandler = () => { widgetStore?.flush(); };
			window.addEventListener('pagehide', widgetPageHideHandler);

			// instance.open / widget.open (services/webtop-service.ts): the
			// request comes as a CustomEvent, the answer settles its Promise.
			document.addEventListener('webtop-open', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				vm.openRequest(d.request || {}, d.source || null).then(
					(result: OpenResult) => { if (typeof d.resolve === 'function') d.resolve(result); },
					(error: unknown) => { if (typeof d.reject === 'function') d.reject(error); },
				);
			});

			// Messages from the windows to the shell (open-app, open-file-with-app,
			// app-context). Taken only from the shell itself and from the frames
			// of its app windows and widgets, never from a frame nested in one:
			// what a message does is done for the window that sent it.
			window.addEventListener('message', (event: MessageEvent) => {
				if (event.origin !== window.location.origin) return;
				const source = event.source as Window | null;
				if (source !== window && !vm.isShellFrame(source)) return;
				const { type, ...payload } = event.data || {};
				if (type === 'open-file-with-app') {
					vm.openFileWithApp(payload);
				} else if (type === 'open-app') {
					vm.openAppWithOptions(payload);
				} else if (type === 'app-context') {
					vm.setInstanceContext(source, payload.key);
				}
			});

			// App popup events — dispatched in shell-realm by PopupService
			// (bundled with the shell). See services/webtop-service.ts.
			document.addEventListener('webtop-popup-show', (e: Event) => {
				vm.showPopup((e as CustomEvent).detail || {});
			});
			document.addEventListener('webtop-popup-update', (e: Event) => {
				vm.updatePopup((e as CustomEvent).detail || {});
			});
			document.addEventListener('webtop-popup-close', (e: Event) => {
				vm.closePopup((e as CustomEvent).detail || {});
			});

			// Dismiss popup on Escape pressed in the shell.
			document.addEventListener('keydown', (e: KeyboardEvent) => {
				if (e.key === 'Escape' && vm.popup.visible) {
					vm.dismissPopup(null);
				}
			});

			// Desktop keyboard shortcuts (copy / cut / paste / rename / delete).
			// Events only reach the shell document when focus is NOT inside an app
			// iframe, so these never collide with an app's own shortcuts (e.g.
			// Content Browser handles its own Ctrl+C). The clipboard is shared with
			// Content Browser via window.__webtopClipboard, so Copy in one and
			// Paste in the other interoperate.
			document.addEventListener('keydown', (e: KeyboardEvent) => {
				vm.onDesktopShellKeydown(e);
			});

			// Clipboard paste targeting the desktop background. Inputs and
			// editable elements are skipped so app-internal paste keeps working.
			document.addEventListener('paste', (e: ClipboardEvent) => {
				const target = e.target as HTMLElement | null;
				if (target && (target.matches('input, textarea, [contenteditable="true"]')
					|| target.closest('input, textarea, [contenteditable="true"]'))) {
					return;
				}
				vm.onDesktopAreaPaste(e);
			});

			// wt-desktop-icons → shell. The component is in shell-realm but
			// keeps no selection/UI state of its own; CustomEvents on document
			// drive selection, context menu, and folder-drop pipelines.
			document.addEventListener('webtop-desktop-items-changed', (e: Event) => {
				const items = (e as CustomEvent).detail?.items || [];
				vm.desktopItems = items;
				if (items.length > 0 && !desktopIconMenu) vm.loadDesktopIconMenu();
				// Drop selectedIds whose items disappeared.
				const stillExists = new Set(items.map((i: any) => i.id));
				vm.desktopSelectedIds = vm.desktopSelectedIds.filter((id: string) => stillExists.has(id));
				if (vm.desktopLastSelectedIndex >= items.length) {
					vm.desktopLastSelectedIndex = -1;
				}
			});
			document.addEventListener('webtop-desktop-layout-changed', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				vm.desktopLayoutMode = d.mode === 'manual' ? 'manual' : 'auto';
			});
			document.addEventListener('webtop-desktop-icon-click', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				vm.onDesktopIconSelect(d.itemId, { ctrlKey: !!d.ctrlKey, shiftKey: !!d.shiftKey });
			});
			document.addEventListener('webtop-desktop-icon-contextmenu', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				vm.onDesktopIconContextMenu(d.itemId, d.x, d.y);
			});
			document.addEventListener('webtop-desktop-icon-dragover', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				vm.desktopDragOverItemID = d.itemId;
			});
			document.addEventListener('webtop-desktop-icon-dragleave', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				if (vm.desktopDragOverItemID === d.itemId) vm.desktopDragOverItemID = null;
			});
			document.addEventListener('webtop-desktop-icon-dragend', () => {
				vm.desktopDragOverItemID = null;
			});
			document.addEventListener('webtop-desktop-icon-drop', (e: Event) => {
				const d = (e as CustomEvent).detail || {};
				vm.desktopDragOverItemID = null;
				vm.onDesktopIconDrop(d.path, d.ctrlKey, d.osItems, d.save);
			});

			// Broadcasts from WebtopServiceGraphQL.postMessage (via CustomEvent)
			document.addEventListener('webtop-message', (event: CustomEvent) => {
				const { type, ...payload } = (event.detail as any) || {};
				if (type === 'profile-changed') {
					if (payload.displayName) {
						vm.username = payload.displayName;
					}
				} else if (handleLocalizationMessage(type, vm.localization, window.Webtop)) {
					// `localization-changed` re-resolves the snapshot (locale,
					// zone, number format, currency); `i18n-bundles-updated`
					// bumps its revision. Both repaint every `t()` binding. Also
					// refresh the menubar clock so the new locale/timezone shows
					// without waiting for the next tick.
					vm.onTimer();
				} else if (type === 'avatar-changed') {
					const userId = window.Webtop.currentUser?.id;
					if (userId) {
						forgetAvatar(userId);
						window.Webtop.currentUser.getPhotoURL().then((url: string) => {
							vm.avatarURL = `url(${url})`;
						});
					}
				}
			});

			// 多言語バンドルの読み込み完了（とスナップショットへの反映）を待って
			// から起動完了とする。boot indicator はこの後の初回描画後に消えるため、
			// 表示言語が切り替わる瞬間を利用者に見せない。
			await i18nReady;

			// 起動完了
			// Notices for the reader: toasts and the notification center. Not
			// awaited: the list comes in behind the desktop.
			void vm.startNotifications();

			vm.isReady = true;

			// Show webtop screen and hide boot screen
			const webtopScreen = document.getElementById('webtop');
			if (webtopScreen) {
				webtopScreen.style.display = 'block';
			}
			vm.$nextTick(() => {
				const bootScreen = document.getElementById('boot');
				if (bootScreen) {
					bootScreen.style.display = 'none';
				}
				// Widgets come back at every sign-in, whether or not a
				// session is restored.
				vm.measureDesktop();
				vm.loadWidgets().catch((e: any) => console.warn('[Webtop] Failed to load widgets:', e));
			});

			// Check for saved sessions and show picker if any exist
			vm.checkForSessions().catch(e => console.warn('[Webtop] Session check failed:', e));
		},
		async onUnmount() {
			const vm = this;

			// 日時表示タイマー終了
			if (vm.timerId) {
				clearInterval(vm.timerId);
				vm.timerId = null;
			}
			vm.stopNotifications();
			if (widgetResizeHandler) {
				window.removeEventListener('resize', widgetResizeHandler);
				widgetResizeHandler = null;
			}
			if (widgetPageHideHandler) {
				window.removeEventListener('pagehide', widgetPageHideHandler);
				widgetPageHideHandler = null;
			}
			if (widgetResyncTimer) {
				clearTimeout(widgetResyncTimer);
				widgetResyncTimer = null;
			}
			await widgetStore?.flush();
		},
		onTimer() {
			const vm = this;

			const now = new Date();
			// Follow the user's Preferences > Localization (locale + timezone).
			// LocalizationManager.effectiveLocale / effectiveTimezone already
			// fall back to the browser default when the preference is unset.
			const loc = window.Webtop.api.localization;
			const locale = loc?.effectiveLocale || navigator.language || 'en-US';
			const timeZone = loc?.effectiveTimezone || undefined;

			const dateText = now.toLocaleString(locale, {
				weekday: 'short',
				year: undefined,
				month: 'short',
				day: 'numeric',
				timeZone,
			});
			const timeText = now.toLocaleString(locale, {
				hour: 'numeric',
				minute: 'numeric',
				timeZone,
			});

			if (vm.displayDate != dateText || vm.displayTime != timeText) {
				vm.displayDate = dateText;
				vm.displayTime = timeText;
			}

			window.Webtop.api.theme.applyTheme();
		},
		/**
		 * At each minute boundary: the menubar clock, and the clock event every
		 * instance can listen to (instance.onClockTick), with whether the date
		 * changed in the user's time zone.
		 */
		onMinute() {
			const vm = this;
			vm.onTimer();
			const now = new Date();
			let date = '';
			try {
				date = now.toLocaleDateString('en-CA', { timeZone: window.Webtop.api.localization?.effectiveTimezone || undefined });
			} catch {
				date = now.toDateString();
			}
			const dateChanged = !!vm._clockDate && vm._clockDate !== date;
			vm._clockDate = date;
			document.dispatchEvent(new CustomEvent(CLOCK_TICK_EVENT, { detail: { now, dateChanged } }));
		},
		/** Runs onMinute at the next minute boundary, and so on. */
		scheduleMinute() {
			const vm = this;
			const now = new Date();
			const wait = 60000 - (now.getSeconds() * 1000 + now.getMilliseconds()) + 20;
			setTimeout(() => {
				vm.onMinute();
				vm.scheduleMinute();
			}, wait);
		},
		toggleMenu() {
			const vm = this;
			vm.isMenuOpen = !vm.isMenuOpen;
			// The menu stays in the DOM while closed and keeps its scroll
			// position; always open it at the top.
			if (vm.isMenuOpen && vm.$refs.sideMenuApps) {
				vm.$refs.sideMenuApps.scrollTop = 0;
			}
		},
		// Workspace switcher (menubar). Lists every workspace in the repository
		// and navigates to the selected workspace's webtop — the desktop is
		// served from the workspace it operates on, so switching reloads the
		// whole shell rather than swapping endpoints in place.
		// Re-read the workspace list backing the switcher and refresh the
		// menubar label. Driven once at startup and then by the
		// workspaceChanged subscription. Failures are non-fatal — the switcher
		// just keeps its last known list.
		async refreshWorkspaceList() {
			const vm = this;
			try {
				const list = await window.Webtop.api.webtop.listWorkspaces();
				vm.workspaceList = list;
				const current = list.find((w: any) => w.current);
				if (current) {
					vm.workspaceName = current.displayName || current.name;
				}
			} catch (err) {
				console.error('[Webtop] Failed to list workspaces:', err);
			}
		},
		/**
		 * Keeps the boot screen up while apps are installed but not listed yet
		 * (`pending`): the listing follows the search index, which comes some
		 * seconds behind an installation. Says so under the indicator, reads
		 * the list again every APPS_PENDING_POLL_MS, and gives up after
		 * APPS_PENDING_LIMIT_MS so that an app that never gets listed does not
		 * keep the desktop away; the rest then turn up through reloadApps.
		 */
		async waitForApps(listing: ListAppsResult, i18nReady: Promise<void>): Promise<ListAppsResult> {
			const vm = this;
			await i18nReady;
			const boot = document.getElementById('boot');
			const message = document.createElement('div');
			message.className = 'boot-message';
			message.setAttribute('role', 'status');
			boot?.appendChild(message);
			const show = (count: number) => {
				message.textContent = vm.t('webtop.boot.preparingApps', { count }, 'Getting the apps ready ({count} left)');
			};
			const giveUpAt = Date.now() + APPS_PENDING_LIMIT_MS;
			try {
				while (listing.pending > 0 && Date.now() < giveUpAt) {
					show(listing.pending);
					await new Promise((resolve) => setTimeout(resolve, APPS_PENDING_POLL_MS));
					try {
						listing = await window.Webtop.api.webtop.listApps();
					} catch (err) {
						console.warn('[Webtop] Failed to list apps while waiting for them:', err);
						break;
					}
				}
				if (listing.pending > 0) {
					console.warn(`[Webtop] ${listing.pending} app(s) not listed yet; showing the desktop without them`);
				}
			} finally {
				message.remove();
			}
			return listing;
		},
		/** Coalesce the burst of node events an installation produces into one reload. */
		scheduleAppsReload() {
			const vm = this;
			if (vm._appsReloadTimer) clearTimeout(vm._appsReloadTimer);
			vm._appsReloadTimer = setTimeout(() => {
				vm._appsReloadTimer = null;
				vm.reloadApps();
			}, APPS_RELOAD_DEBOUNCE_MS);
		},
		// Re-read the app list and tell the user what changed, except for the
		// apps a silent installation placed (the bundled packages). Running
		// instances are left alone: a window of a removed app stays open, but
		// the app's files are gone from the repository, so anything it still
		// fetches (server-side scripts, i18n, assets) fails — the notice asks
		// the user to close it. An upgraded app runs its new version from its
		// next launch. Failures are non-fatal — the last known list is kept.
		async reloadApps() {
			const vm = this;
			let apps: Application[];
			try {
				apps = (await window.Webtop.api.webtop.listApps()).apps;
			} catch (err) {
				console.error('[Webtop] Failed to reload apps:', err);
				return;
			}
			const before: Application[] = window.Webtop.apps || [];
			window.Webtop.apps = apps;
			vm.sortedApps = window.Webtop.sortedApps;
			vm.startMenuGroups = window.Webtop.startMenuCategoryGroups;
			vm.loadDesktopIconMenu();

			const was = new Map(before.map((a) => [a.id, a]));
			const now = new Set(apps.map((a) => a.id));
			for (const app of apps) {
				if (app.silent) continue;
				const old = was.get(app.id);
				if (!old) {
					vm.noticeAppChange('installed', app);
				} else if ((old.modified?.getTime() ?? 0) !== (app.modified?.getTime() ?? 0)) {
					vm.noticeAppChange('updated', app);
				}
			}
			for (const old of before) {
				if (!now.has(old.id) && !old.silent) vm.noticeAppChange('removed', old);
			}
		},
		/** A notice about an app that appeared, changed or went; a click opens it while it exists. */
		noticeAppChange(change: 'installed' | 'updated' | 'removed', app: Application) {
			const vm = this;
			const title = vm.appTitle(app);
			notificationActions.info(
				{ id: `webtop.apps.${change}.title`, params: { app: title }, fallback: title },
				{ id: `webtop.apps.${change}.body`, params: { app: title }, fallback: '' },
				{
					...(change === 'removed' ? { icon: 'bi-box-seam' } : { app: app.relPath }),
					key: `webtop:apps:${app.id}`,
				},
			);
		},
		async openWorkspaceMenu(event: MouseEvent) {
			const vm = this;
			const anchor = (event.currentTarget as HTMLElement).getBoundingClientRect();

			// Offer only workspaces the user can switch to: those that are
			// running (ONLINE), plus the current one. Stopped workspaces are
			// hidden — there is nothing to switch to. The list is kept live by
			// the workspaceChanged subscription.
			const selectable = (vm.workspaceList || [])
				.filter((ws: any) => ws.state === 'ONLINE' || ws.current);

			vm.showContextMenu({
				x: anchor.left,
				y: anchor.bottom + 4,
				items: selectable.map((ws: any) => ({
					id: ws.name,
					label: ws.displayName || ws.name,
					icon: ws.system ? 'bi-shield-lock' : 'bi-hdd-stack',
					selected: ws.current,
				})),
				onAction: (id: string) => vm.switchToWorkspace(id),
			});
		},
		switchToWorkspace(workspace: string) {
			if (!workspace || workspace === window.Webtop.api.workspace) {
				return;
			}
			window.location.href = UrlUtils.getWorkspaceRootUrl(window.Webtop.urlInfo, workspace) + 'index.gsp';
		},
		iconURL(app: Application) {
			if (!app?.icon) {
				return '';
			}
			return `./apps/${app.relPath}/${app.icon}${appIconQuery(app)}`;
		},
		// Pick a launch position that doesn't exactly overlap an already-open
		// window. We cascade by (CASCADE_STEP, CASCADE_STEP) until we find a
		// free (x,y), wrapping back near the origin if we walk off-screen.
		// Matching by exact coordinates is intentional — mirroring native OS
		// behavior — so manually-moved windows don't poison new launches.
		computeInitialWindowPosition() {
			const vm = this as any;
			const BASE_X = 100, BASE_Y = 100, CASCADE_STEP = 30, MAX_ITER = 50;
			const used = new Set<string>();
			for (const inst of vm.appInstances) {
				const s = (inst as any)._sessionState;
				if (s && typeof s.x === 'number' && typeof s.y === 'number') {
					used.add(`${s.x},${s.y}`);
					continue;
				}
				const init = (inst as any)._initialWindowState;
				if (init && typeof init.x === 'number' && typeof init.y === 'number') {
					used.add(`${init.x},${init.y}`);
				}
			}
			let x = BASE_X, y = BASE_Y, i = 0;
			while (used.has(`${x},${y}`) && i < MAX_ITER) {
				i++;
				x = BASE_X + ((i * CASCADE_STEP) % Math.max(CASCADE_STEP, window.innerWidth - BASE_X - 200));
				y = BASE_Y + ((i * CASCADE_STEP) % Math.max(CASCADE_STEP, window.innerHeight - BASE_Y - 200));
			}
			return { x, y };
		},
		async openApp(app: Application) {
			// const url = window.Webtop.getFullPath(`/apps/${app.relPath}/`);
			// window.open(url, '_blank');
			const vm = this;
			vm.isMenuOpen = false;
			if (!app.hasWindow) return;
			vm.recordUse(app);
			if (app.singleton) {
				const existing = vm.appInstances.find((i: ApplicationInstance) => i.app.id === app.id);
				if (existing) {
					vm.restoreWindow(existing);
					return;
				}
			}
			const instance = new ApplicationInstance(app, window.Webtop);
			const pos = vm.computeInitialWindowPosition();
			const saved = await loadSavedWindowSize(app.id);
			(instance as any)._initialWindowState = saved
				? { ...pos, width: saved.width, height: saved.height }
				: pos;
			// Mark instance as raw before adding to reactive array
			// This prevents ApplicationInstance (which has private fields) from being wrapped in Proxy
			vm.appInstances.push(this.$markRaw(instance));
		},
		/**
		 * Keeps the start of an app in the usage history, and the file an app
		 * that edits files was given. A session that is restored does not come
		 * through here. An app the start menu does not show is a part of
		 * another one (the text editor's preview).
		 */
		recordUse(app: Application, options?: Record<string, any>) {
			const history = window.Webtop.api.history;
			if (app.enableStartMenu !== false) void history.recordApp(app.id);
			if (app.editor && typeof options?.path === 'string') {
				void history.recordOpened({ location: options.path, name: options.file?.name, mimeType: options.mimeType, appId: app.id });
			}
		},
		restoreWindow(instance: ApplicationInstance) {
			document.dispatchEvent(new CustomEvent('restore-window', { detail: { id: instance.id } }));
		},
		dockItemClick(instance: ApplicationInstance) {
			const vm = this as any;
			vm.clearPeek();
			vm.hoverDockAppID = null;
			this.restoreWindow(instance);
		},
		dockIconClick(entry: { app: Application; instances: ApplicationInstance[] }) {
			// Single-instance shortcut: clicking the icon directly restores the
			// window. With multiple instances, the user picks via the hover
			// preview cards instead.
			const vm = this as any;
			if (entry.instances.length === 1) {
				vm.clearPeek();
				vm.hoverDockAppID = null;
				this.restoreWindow(entry.instances[0]);
			}
		},
		instanceSubtitle(instance: ApplicationInstance): string {
			const info = this.instanceDisplayInfo[instance.id];
			return info?.subtitle || '';
		},
		onDockEntryEnter(entry: { app: Application; instances: ApplicationInstance[] }, event?: MouseEvent) {
			const vm = this as any;
			if (vm._dockHideTimer) {
				clearTimeout(vm._dockHideTimer);
				vm._dockHideTimer = null;
			}
			vm.hoverDockAppID = entry.app.id;
			const target = event?.currentTarget as HTMLElement | undefined;
			if (!target) return;
			// Anchor the global #dock-preview to this icon. We use position:
			// fixed (set in CSS) so the preview lives outside #dock's
			// stacking context — required for backdrop-filter to see the
			// desktop behind it. bottom = (viewport_h - icon_top) puts the
			// preview's bottom edge exactly at the icon's top edge.
			const iconRect = target.getBoundingClientRect();
			const previewBottom = window.innerHeight - iconRect.top;
			const anchorX = iconRect.left + iconRect.width / 2;
			vm.$nextTick(() => {
				const preview = vm.$refs.dockPreview as HTMLElement | undefined;
				if (!preview) return;
				preview.style.bottom = previewBottom + 'px';
				preview.style.left = anchorX + 'px';
				// Clamp horizontal position so the preview stays inside the
				// viewport even when many windows force it to wrap or push
				// it past a screen edge.
				preview.style.setProperty('--preview-shift', '0px');
				const rect = preview.getBoundingClientRect();
				const margin = 8;
				let dx = 0;
				if (rect.left < margin) {
					dx = margin - rect.left;
				} else if (rect.right > window.innerWidth - margin) {
					dx = (window.innerWidth - margin) - rect.right;
				}
				if (dx !== 0) {
					preview.style.setProperty('--preview-shift', dx + 'px');
				}
			});
		},
		onDockEntryLeave() {
			const vm = this as any;
			if (vm._dockHideTimer) clearTimeout(vm._dockHideTimer);
			vm._dockHideTimer = setTimeout(() => {
				vm.hoverDockAppID = null;
				vm.clearPeek();
				vm._dockHideTimer = null;
			}, 150);
		},
		onPreviewEnter() {
			const vm = this as any;
			if (vm._dockHideTimer) {
				clearTimeout(vm._dockHideTimer);
				vm._dockHideTimer = null;
			}
		},
		onPreviewItemEnter(instance: ApplicationInstance) {
			const vm = this as any;
			// Minimized windows don't peek — the card itself shows the state.
			if (vm.minimizedWindowIDs.indexOf(instance.id) !== -1) {
				vm.clearPeek();
				return;
			}
			vm.peekedInstanceID = instance.id;
			document.dispatchEvent(new CustomEvent('window-peek-set', {
				detail: { id: instance.id },
			}));
		},
		clearPeek() {
			const vm = this as any;
			if (vm.peekedInstanceID === null) return;
			vm.peekedInstanceID = null;
			document.dispatchEvent(new CustomEvent('window-peek-clear'));
		},
		selectApp(_app: Application) {
			// Placeholder for future app preview logic
		},
		signOut() {
			sessionStorage.clear();
			window.location.href = '/bin/auth.cgi/saml2/logout?RelayState=' + encodeURIComponent('/');
		},
		/** Asks for a name to save the open windows under; `signsOut` when saving is to end with signing out. */
		showSaveSessionDialog(signsOut: boolean) {
			const vm = this;
			vm.sessionNameInput = new Date().toLocaleString(navigator.language || 'en-US', {
				month: 'short', day: 'numeric', hour: 'numeric', minute: 'numeric',
			});
			vm.sessionSaveSignsOut = signsOut;
			vm.sessionSaveError = '';
			vm.showSaveSessionOverlay = true;
			vm.isMenuOpen = false;
			vm.$nextTick(() => {
				(vm.$refs.sessionNameField as HTMLInputElement | undefined)?.focus();
			});
		},
		cancelSaveSession() {
			this.showSaveSessionOverlay = false;
			this.sessionNameInput = '';
		},
		async confirmSaveSession() {
			const vm = this;
			if (vm.sessionSaving) return;
			const name = vm.sessionNameInput.trim() || 'Session';
			vm.sessionSaving = true;
			vm.sessionSaveError = '';
			try {
				await window.Webtop.api.session.saveSession(name, vm.captureWindowStates());
			} catch (e) {
				// The dialog stays, and so does the user: signing out now would lose the session.
				console.warn('[Webtop] Failed to save session:', e);
				vm.sessionSaveError = vm.t('webtop.session.save.failed', undefined, 'The session could not be saved.');
				return;
			} finally {
				vm.sessionSaving = false;
			}
			vm.showSaveSessionOverlay = false;
			vm.sessionNameInput = '';
			if (vm.sessionSaveSignsOut) {
				vm.signOut();
				return;
			}
			notificationActions.info(vm.t('webtop.session.save.done', undefined, 'Session saved'), name);
		},
		captureWindowStates() {
			return this.appInstances
				.filter((inst: any) => inst._sessionState)
				.map((inst: any) => ({
					appId: inst.app.id,
					x: inst._sessionState.x,
					y: inst._sessionState.y,
					width: inst._sessionState.width,
					height: inst._sessionState.height,
					zIndex: inst._sessionState.zIndex,
					maximized: inst._sessionState.maximized || false,
					launchOptions: { ...(inst.launchOptions || {}), ...(typeof inst.appState === 'function' ? inst.appState() : {}) },
				}))
				.sort((a: any, b: any) => a.zIndex - b.zIndex);
		},
		async checkForSessions() {
			const vm = this;
			if (window.Webtop.currentUser?.isAnonymous) return;
			const sessions = await window.Webtop.api.session.listSessions();
			if (sessions.length === 0) return;
			vm.openSessionPicker(sessions, true);
		},
		/** "Restore session" of the start menu. */
		async showRestoreSessionDialog() {
			const vm = this;
			vm.isMenuOpen = false;
			vm.openSessionPicker(await window.Webtop.api.session.listSessions(), false);
		},
		openSessionPicker(sessions: SessionEntry[], atStartup: boolean) {
			const vm = this;
			vm.sessionPickerList = sessions;
			vm.selectedSessionID = sessions[0]?.id ?? null;
			vm.sessionPickerAtStartup = atStartup;
			vm.showSessionPicker = true;
		},
		selectSession(id: string) {
			this.selectedSessionID = id;
		},
		skipSessionRestore() {
			this.showSessionPicker = false;
			this.sessionPickerList = [];
			this.selectedSessionID = null;
		},
		async restoreSelectedSession() {
			const vm = this;
			const entry = vm.sessionPickerList.find((s: SessionEntry) => s.id === vm.selectedSessionID);
			if (!entry) return;
			vm.showSessionPicker = false;
			const failed = (e: unknown) => {
				console.warn('[Webtop] Failed to restore session:', e);
				notificationActions.error(vm.t('webtop.session.restore.failed', undefined, 'The session could not be restored.'), entry.displayName);
			};
			// Read before any window is closed: a session that cannot be read changes nothing.
			let data: SessionData;
			try {
				data = await window.Webtop.api.session.loadSession(entry.downloadUrl);
			} catch (e) {
				failed(e);
				return;
			}
			if (!(await vm.closeAllWindows())) return;
			vm.restoringSession = true;
			try {
				// Restore windows in z-order (bottom to top)
				const windows = [...data.windows].sort((a, b) => (a.zIndex ?? 0) - (b.zIndex ?? 0));
				for (const win of windows) {
					const app = window.Webtop.apps.find((a: Application) => a.id === win.appId);
					if (!app || !app.hasWindow) continue;
					const scaled = window.Webtop.api.session.scaleWindowState(win, data.environment);
					const instance = new ApplicationInstance(app, window.Webtop);
					(instance as any)._initialWindowState = {
						x: scaled.x, y: scaled.y, width: scaled.width, height: scaled.height,
						maximized: !!win.maximized,
					};
					if (win.launchOptions) (instance as any).launchOptions = win.launchOptions;
					vm.appInstances.push(vm.$markRaw(instance));
					// Allow ichigo.js to process each window before creating the next
					await new Promise(r => setTimeout(r, 30));
				}
			} catch (e) {
				failed(e);
			} finally {
				vm.restoringSession = false;
			}
		},
		/**
		 * Closes every window, each one asked as when it is closed by itself.
		 * The windows that only ask about unsaved changes come first, and
		 * nothing is closed until all of them agree; an answer that keeps a
		 * window open stops it. Returns whether all windows are closed.
		 */
		async closeAllWindows(): Promise<boolean> {
			const vm = this;
			const isOpen = (instance: ApplicationInstance) => vm.appInstances.some((i: ApplicationInstance) => i.id === instance.id);
			const ask = async (instance: ApplicationInstance): Promise<boolean> => {
				// Still not answered after a moment: it is asking the user, so it has to be seen.
				const timer = setTimeout(() => vm.restoreWindow(instance), CLOSE_QUESTION_MS);
				try {
					return await instance.canClose();
				} finally {
					clearTimeout(timer);
				}
			};
			const instances: ApplicationInstance[] = vm.appInstances.slice();
			const confirming = instances.filter((i) => i.confirmsClose);
			for (const instance of confirming) {
				if (isOpen(instance) && !(await ask(instance))) return false;
			}
			for (const instance of instances.filter((i) => !i.confirmsClose)) {
				if (!isOpen(instance)) continue;
				if (!(await ask(instance))) return false;
				vm.closeInstance(instance);
			}
			for (const instance of confirming) {
				if (isOpen(instance)) vm.closeInstance(instance);
			}
			return true;
		},
		/** Takes a window away that has agreed to be closed. */
		closeInstance(instance: ApplicationInstance) {
			document.dispatchEvent(new CustomEvent('app-instance-closed', { detail: { id: instance.id } }));
		},
		/**
		 * Reactive i18n lookup for the shell. Reads the localization snapshot so
		 * every `{{ t(...) }}` binding repaints on language / bundle change.
		 * `window.Webtop` is the context (its `api.i18n` backs the lookup).
		 */
		t(messageId: string, params?: Record<string, any>, fallback?: string): string {
			return translate((this as any).localization, window.Webtop, messageId, params, fallback);
		},
		/**
		 * Localized display title for an app. By convention an app's title is
		 * translated under `app.<relPath>.title` (relPath is the app folder, the
		 * same id used for the app's own `app.<id>.*` messages), falling back to
		 * the literal `title` from app.yml when no bundle key exists. Resolved
		 * against the app's own scoped bundle (`<app>/i18n/`) first — the shell
		 * passes the app's id as the explicit scope — then the global bundles.
		 * Reactive via translate(), so the start menu / dock / menubar repaint
		 * on language change.
		 */
		appTitle(app: any): string {
			if (!app) return '';
			const literal = app.title || '';
			const relPath = app.relPath || '';
			if (!relPath) return literal;
			return translate(
				(this as any).localization, window.Webtop,
				`app.${relPath}.title`, undefined, literal, relPath,
			);
		},
		/**
		 * Localized label for a start-menu category. Resolved by convention under
		 * `webtop.appmenu.category.<categoryId>`, falling back to the capitalized
		 * category id when no bundle key exists. Reactive via t(), so section
		 * headers repaint on language change. Modules ship their own labels in
		 * their i18n bundles (e.g. the Commerce category label lives in the
		 * commerce module), so the shell needs no built-in category registry.
		 */
		categoryLabel(id: string): string {
			if (!id) return '';
			const fallback = id.charAt(0).toUpperCase() + id.slice(1);
			return (this as any).t(`webtop.appmenu.category.${id}`, undefined, fallback);
		},
		/**
		 * Start-menu category sections ordered by their localized label. Called
		 * during render so re-sorting follows language changes (categoryLabel
		 * reads the reactive localization snapshot).
		 */
		orderedStartMenuGroups(): { id: string; apps: any[] }[] {
			const vm = this as any;
			return (vm.startMenuGroups as { id: string; apps: any[] }[])
				.slice()
				.sort((a, b) => vm.categoryLabel(a.id).localeCompare(vm.categoryLabel(b.id)));
		},
		isCategoryCollapsed(id: string): boolean {
			return (this as any).collapsedCategories.includes(id);
		},
		toggleCategory(id: string): void {
			const vm = this as any;
			if (vm.collapsedCategories.includes(id)) {
				vm.collapsedCategories = vm.collapsedCategories.filter((c: string) => c !== id);
			} else {
				vm.collapsedCategories = [...vm.collapsedCategories, id];
			}
		},
		formatDate(dateStr: string): string {
			const vm = this as any;
			try {
				const locale = vm.localization?.locale || navigator.language || 'en-US';
				const timeZone = vm.localization?.timeZone || undefined;
				return new Date(dateStr).toLocaleString(locale, { timeZone });
			} catch {
				return dateStr;
			}
		},
		windowOptions(appInstance: ApplicationInstance) {
			const opts: any = { appInstance };
			const state = (appInstance as any)._initialWindowState;
			if (state) {
				opts.x = state.x;
				opts.y = state.y;
				opts.width = state.width;
				opts.height = state.height;
			}
			return opts;
		},
		// Context menu methods
		showContextMenu(payload: { x: number; y: number; items: any[]; variant?: 'list' | 'swatch-grid'; columns?: number; onAction: (id: string) => void; overDialog?: boolean }) {
			const vm = this;

			const variant = payload.variant === 'swatch-grid' ? 'swatch-grid' : 'list';
			const columns = payload.columns && payload.columns > 0 ? payload.columns : 6;

			const actualX = payload.x;
			const actualY = payload.y;

			// 画面端からはみ出さないように位置を調整。グリッドと縦リストで
			// 想定サイズが異なるため、variant ごとに概算する。
			let menuWidth: number;
			let menuHeight: number;
			if (variant === 'swatch-grid') {
				// swatch ≈ 1.5rem(24px) + 0.3rem(≈5px) gap、外周 padding 0.5rem(8px)*2。
				const cellPx = 29;
				const rows = Math.ceil(payload.items.length / columns);
				menuWidth = columns * cellPx + 16;
				menuHeight = rows * cellPx + 16;
			} else {
				menuWidth = 200;
				menuHeight = payload.items.length * 32 + 16;
			}
			const maxX = window.innerWidth - menuWidth;
			const maxY = window.innerHeight - menuHeight;

			vm.contextMenu.x = Math.max(0, Math.min(actualX, maxX));
			vm.contextMenu.y = Math.max(0, Math.min(actualY, maxY));
			vm.contextMenu.variant = variant;
			vm.contextMenu.columns = columns;
			vm.contextMenu.items = payload.items;
			vm.contextMenu.onAction = payload.onAction;
			vm.contextMenu.overDialog = !!payload.overDialog;
			vm.contextMenu.visible = true;
			// 高さは概算なので、描画後の実寸ではみ出す分だけ上げる。
			vm.$nextTick(() => {
				const el = document.getElementById('context-menu');
				if (!el) return;
				const over = el.getBoundingClientRect().bottom - window.innerHeight;
				if (over > 0) vm.contextMenu.y = Math.max(0, vm.contextMenu.y - over);
			});
		},
		hideContextMenu() {
			const vm = this;
			vm.contextMenu.visible = false;
			vm.contextMenu.variant = 'list';
			vm.contextMenu.items = [];
			vm.contextMenu.onAction = null;
			vm.contextMenu.overDialog = false;
		},
		onContextMenuAction(action: string) {
			const vm = this;
			const onAction = vm.contextMenu.onAction;
			vm.hideContextMenu();
			if (onAction) {
				try { onAction(action); } catch (err) { console.warn('[Webtop] context menu action failed:', err); }
			}
		},
		// ----------------------------------------------------------------
		// App popup (iframe-escaping dropdown / menu)
		// ----------------------------------------------------------------
		_attachPopupEscListeners() {
			const vm = this;
			// A popup opened over another: the handler of the one before.
			(vm as any)._detachPopupEscListeners();
			popupIframeEscHandler = (e: KeyboardEvent) => {
				if (e.key === 'Escape' && vm.popup.visible) {
					e.preventDefault();
					e.stopPropagation();
					vm.dismissPopup(null);
				}
			};
			// The originating element keeps the focus inside its own
			// document, which may be a frame inside the app window.
			popupIframeEscDocuments = appFrameDocuments();
			for (const doc of popupIframeEscDocuments) {
				try {
					doc.addEventListener('keydown', popupIframeEscHandler, true);
				} catch { /* gone */ }
			}
		},
		_detachPopupEscListeners() {
			if (!popupIframeEscHandler) return;
			for (const doc of popupIframeEscDocuments) {
				try {
					doc.removeEventListener('keydown', popupIframeEscHandler, true);
				} catch { /* gone */ }
			}
			popupIframeEscDocuments = [];
			popupIframeEscHandler = null;
		},
		showPopup(payload: any) {
			const vm = this;
			const iframe = document.querySelector(`iframe[data-app-id="${CSS.escape(String(payload.sourceAppId ?? ''))}"]`) as HTMLIFrameElement | null;
			if (!iframe) return;
			const iframeRect = iframe.getBoundingClientRect();
			const a = payload.anchor || {};
			// Translate iframe-local anchor to page coords
			const pageLeft = iframeRect.left + (a.left ?? 0);
			const pageTop = iframeRect.top + (a.top ?? 0);
			const pageRight = iframeRect.left + (a.right ?? a.left + (a.width ?? 0));
			const pageBottom = iframeRect.top + (a.bottom ?? a.top + (a.height ?? 0));
			// An anchor with no size is a point (a context menu at the mouse):
			// the popup opens right there and is kept inside the screen.
			const isPoint = !a.width && !a.height && (a.right ?? a.left) === a.left && (a.bottom ?? a.top) === a.top;
			const placement = isPoint ? 'bottom-start' : (payload.placement || 'bottom-start');

			let x = pageLeft;
			let y = isPoint ? pageTop : pageBottom + 4;
			if (placement === 'bottom-end') { x = pageRight; }
			if (placement === 'top-start') { y = pageTop - 4; }
			if (placement === 'top-end') { x = pageRight; y = pageTop - 4; }

			vm.popup.visible = true;
			vm.popup.popupId = payload.popupId;
			vm.popup.sourceAppId = payload.sourceAppId;
			vm.popup.x = x;
			vm.popup.y = y;
			vm.popup.placement = placement;
			vm.popup.items = payload.items || [];
			vm.popup.variant = payload.variant === 'swatch-grid' ? 'swatch-grid' : 'list';
			vm.popup.columns = payload.columns > 0 ? payload.columns : 6;
			vm.popup.minWidth = payload.minWidth || 0;
			vm.popup.maxHeight = payload.maxHeight || 0;
			vm.popup.anchorWidth = a.width || 0;
			vm.popup.anchorHeight = a.height || 0;
			// The originating click stays focused inside its iframe, so
			// shell-document keydown won't see Escape. Attach a capture
			// listener directly on every same-origin iframe document.
			(vm as any)._attachPopupEscListeners();
			// Keep it inside the screen: a point-opened popup moves wholly,
			// one opened under an element only sideways.
			const popupId = payload.popupId;
			vm.$nextTick(() => {
				if (vm.popup.popupId !== popupId) return;
				const el = document.getElementById('app-popup');
				if (!el) return;
				const r = el.getBoundingClientRect();
				const dx = r.right > window.innerWidth ? window.innerWidth - r.right : (r.left < 0 ? -r.left : 0);
				if (dx) vm.popup.x = vm.popup.x + dx;
				if (isPoint) {
					const dy = r.bottom > window.innerHeight ? window.innerHeight - r.bottom : (r.top < 0 ? -r.top : 0);
					if (dy) vm.popup.y = Math.max(0, vm.popup.y + dy);
				}
			});
		},
		// 'bi-folder' and 'bi bi-folder' both name a Bootstrap icon.
		popupIconClass(icon: string): string {
			return /^bi-/.test(icon) ? 'bi ' + icon : icon;
		},
		updatePopup(payload: any) {
			const vm = this;
			if (vm.popup.popupId !== payload.popupId) return;
			vm.popup.items = payload.items || [];
		},
		closePopup(payload?: any) {
			const vm = this;
			if (payload && payload.popupId && payload.popupId !== vm.popup.popupId) return;
			vm.dismissPopup(null);
		},
		dismissPopup(itemId: string | number | null) {
			const vm = this;
			const popupId = vm.popup.popupId;
			vm.popup.visible = false;
			vm.popup.popupId = null;
			vm.popup.sourceAppId = null;
			vm.popup.items = [];
			(vm as any)._detachPopupEscListeners();
			if (popupId) {
				// Deliver result via CustomEvent — PopupService runs in the
				// shell realm (same document), so window postMessage would miss.
				document.dispatchEvent(new CustomEvent('webtop-popup-result', {
					detail: { popupId, itemId },
				}));
			}
		},
		onPopupItemClick(item: any, index: number) {
			if (item.disabled || item.type === 'separator') return;
			const id = item.id ?? index;
			this.dismissPopup(id);
		},
		onPopupItemActionClick(item: any, index: number, action: any) {
			const vm = this;
			const popupId = vm.popup.popupId;
			if (!popupId) return;
			const itemId = item.id ?? index;
			document.dispatchEvent(new CustomEvent('webtop-popup-action', {
				detail: { popupId, kind: 'item', itemId, actionId: action.id },
			}));
		},
		onPopupGroupActionClick(group: any, action: any) {
			const vm = this;
			const popupId = vm.popup.popupId;
			if (!popupId) return;
			document.dispatchEvent(new CustomEvent('webtop-popup-action', {
				detail: { popupId, kind: 'group', groupLabel: group.label, actionId: action.id },
			}));
		},
		isPopupGrouped(): boolean {
			const items = this.popup.items;
			return items.length > 0 && items[0] && 'items' in items[0];
		},
		// Opens the app's window with the launch options (or, for a singleton
		// already running, brings it to the front and re-targets it). False
		// when there is no such app, or it has no window (no index.html: an app
		// of widgets, extensions or Dashboard cards alone). Every way of opening
		// ends here: the open-app and open-file-with-app messages, instance.open,
		// the desktop.
		// `folder` says that `path` names a folder.
		async openAppWithOptions(payload: { appId: string; options?: Record<string, any>; folder?: boolean }): Promise<boolean> {
			const vm = this;
			const app = window.Webtop.apps.find((a: Application) => a.id === payload.appId);
			if (!app) {
				console.warn(`[Webtop] App not found: ${payload.appId}`);
				return false;
			}
			if (!app.hasWindow) {
				console.warn(`[Webtop] App has no window: ${app.relPath}`);
				return false;
			}
			vm.recordUse(app, payload.folder ? undefined : payload.options);
			// Singleton apps must not spawn a second window when re-launched with
			// options (e.g. a dashboard drill-down into an already-open operator
			// console). Focus the running instance and re-target it with the new
			// options instead, so it routes to the requested view/filter.
			if (app.singleton) {
				const existing = vm.appInstances.find((i: ApplicationInstance) => i.app.id === app.id);
				if (existing) {
					if (payload.options) {
						(existing as any).launchOptions = payload.options;
						vm.retargetApp(existing, payload.options);
					}
					vm.restoreWindow(existing);
					return true;
				}
			}
			const instance = new ApplicationInstance(app, window.Webtop);
			// If the caller pre-computed an exact placement (e.g. text-editor
			// opens its preview to its own right), honor that verbatim and
			// skip the cascade/saved-size logic.
			const requested = payload.options?.initialWindowState;
			if (requested && typeof requested.x === 'number' && typeof requested.y === 'number'
				&& typeof requested.width === 'number' && typeof requested.height === 'number') {
				(instance as any)._initialWindowState = { ...requested };
			} else {
				const pos = vm.computeInitialWindowPosition();
				const saved = await loadSavedWindowSize(app.id);
				(instance as any)._initialWindowState = saved
					? { ...pos, width: saved.width, height: saved.height }
					: pos;
			}
			if (payload.options) {
				(instance as any).launchOptions = payload.options;
			}
			vm.appInstances.push(vm.$markRaw(instance));
			return true;
		},
		/**
		 * instance.open / widget.open (lib/open-request.ts): opens the app
		 * named, or the app for the type of what `path` names, or the one the
		 * user picks (`choose`). A folder opens in the Content Browser.
		 */
		async openRequest(request: OpenRequest, source: { kind: 'window' | 'widget'; id: string } | null): Promise<OpenResult> {
			const vm = this as any;
			const apps: Application[] = window.Webtop.apps || [];
			const options: Record<string, any> = { ...(request.options || {}) };
			const readOnly = options.readOnly === true;
			const target: OpenTarget | null = request.path ? parseOpenPath(request.path) : null;
			let app: Application | null = null;
			if (request.appId) {
				app = apps.find((a) => a.id === request.appId) || null;
				if (!app) return { opened: false, reason: 'unknown-app' };
			}
			if (!target) {
				if (!app) throw new TypeError('open: give appId or path.');
				await vm.openAppWithOptions({ appId: app.id, options });
				return { opened: true, appId: app.id };
			}
			const found = await vm.lookUpOpenTarget(target, request);
			if (!found) return { opened: false, reason: 'not-found' };
			const location = target.kind === 'repository' ? target.path : target.kind === 'cloud' ? target.location : null;
			if (found.folder) {
				// Only the Content Browser opens a folder: no list to choose from.
				if (!app) app = apps.find((a) => a.id === CONTENT_BROWSER_APP_ID) || null;
				if (!app) return { opened: false, reason: 'no-app', mimeType: found.mimeType };
				const launch = app.id === CONTENT_BROWSER_APP_ID
					? { ...options, initialPath: location }
					: { path: location, mimeType: found.mimeType, ...options };
				await vm.openAppWithOptions({ appId: app.id, options: launch, folder: true });
				return { opened: true, appId: app.id };
			}
			if (!app) {
				// A file that is read-only, in cloud storage or at a URL is opened only
				// by the apps that open files through lib/file-handle.ts.
				const fileHandlesOnly = readOnly || target.kind !== 'repository';
				const candidates = candidatesFor(apps, found.mimeType, fileHandlesOnly,
					(a) => vm.appTitle(a), vm.localization?.locale || undefined);
				if (!candidates.apps.length) return { opened: false, reason: 'no-app', mimeType: found.mimeType };
				if (request.choose) {
					app = await vm.chooseAppToOpen(candidates, found, source);
					if (!app) return { opened: false, reason: 'cancelled' };
				} else {
					app = candidates.pick;
				}
			}
			if (!app) return { opened: false, reason: 'no-app', mimeType: found.mimeType };
			if (app.id === CONTENT_BROWSER_APP_ID && location) {
				// A file in the Content Browser: its folder, with the file selected.
				await vm.openAppWithOptions({ appId: app.id, options: { select: location, ...options } });
				return { opened: true, appId: app.id };
			}
			let file: Record<string, unknown> | null = null;
			if (target.kind === 'url') {
				file = { kind: 'url', url: target.url, name: found.name, mimeType: found.mimeType, readOnly: true };
			} else if (readOnly && target.kind === 'cloud') {
				file = {
					kind: 'cloud', location: target.location, provider: target.cloud.provider,
					driveId: target.cloud.driveId, id: target.cloud.id,
					name: found.name, mimeType: found.mimeType, readOnly: true,
				};
			} else if (readOnly) {
				file = { kind: 'repository', location, name: found.name, mimeType: found.mimeType, readOnly: true };
			}
			await vm.openAppWithOptions({
				appId: app.id,
				options: { path: location, mimeType: found.mimeType, ...(file ? { file } : {}), ...options },
			});
			return { opened: true, appId: app.id };
		},
		/**
		 * What a request's path names: whether it is a folder, its type and
		 * its name; null when there is nothing there (or nothing the user can
		 * read). The type is the one the request gives, else the node's (the
		 * cloud entry's), else the one its name's extension stands for.
		 */
		async lookUpOpenTarget(target: OpenTarget, request: OpenRequest): Promise<{ folder: boolean; mimeType: string; name: string } | null> {
			const given = typeof request.mimeType === 'string' && request.mimeType ? request.mimeType : '';
			const typeOf = (name: string, known?: string | null) => given || known || MimeTypes.detectType(name || '', 'application/octet-stream');
			if (target.kind === 'url') {
				const name = (typeof request.name === 'string' && request.name) || nameOfUrl(target.url) || 'file';
				return { folder: false, mimeType: typeOf(name), name };
			}
			if (target.kind === 'cloud') {
				const { provider, driveId, id } = target.cloud;
				// The listings above a drive's folders, and a drive's root, are folders.
				if (!driveId || !id) return { folder: true, mimeType: given, name: '' };
				const entry = await window.Webtop.api.cloud.getFile(provider, driveId, id).catch(() => null);
				if (!entry) return null;
				return { folder: !!entry.folder, mimeType: entry.folder ? given : typeOf(entry.name, entry.mimeType), name: entry.name || '' };
			}
			const node = await window.Webtop.api.content.getNode(target.path).catch(() => null);
			if (!node) return null;
			const folder = isFolderNode(node);
			return { folder, mimeType: folder ? given : typeOf(node.name, node.mimeType), name: node.name || '' };
		},
		/**
		 * The list to pick the app from (`choose`), centred on the window or
		 * widget that asked (on the screen when it cannot be found). The apps
		 * come in the order of their names, the preselected one chosen. A
		 * list already open for another request is cancelled. Resolves to the
		 * app picked, or null when the list is closed.
		 */
		chooseAppToOpen(candidates: Candidates<Application>, found: { name: string }, source: { kind: 'window' | 'widget'; id: string } | null): Promise<Application | null> {
			const vm = this as any;
			vm.settleOpenChooser(null);
			const byId = new Map(candidates.apps.map((a) => [a.id, a]));
			vm.openChooser.items = candidates.apps.map((a) => ({ id: a.id, title: vm.appTitle(a), icon: vm.iconURL(a) }));
			vm.openChooser.selectedId = candidates.preselect ? candidates.preselect.id : '';
			vm.openChooser.name = found.name || '';
			vm.openChooser.style = vm.openChooserPlacement(source);
			vm.openChooser.visible = true;
			vm.$nextTick(() => {
				vm.keepOpenChooserOnScreen();
				const list = vm.$refs.openChooserList as HTMLElement | undefined;
				list?.focus();
				list?.querySelector('.open-chooser-item.selected')?.scrollIntoView({ block: 'nearest' });
			});
			return new Promise((resolve) => {
				vm._openChooserSettle = (id: string | null) => resolve(id ? byId.get(id) || null : null);
			});
		},
		/** Where the list goes: centred on the window or widget that asked, or '' (the middle of the screen). */
		openChooserPlacement(source: { kind: 'window' | 'widget'; id: string } | null): string {
			if (!source?.id) return '';
			const selector = source.kind === 'widget' ? '.widget[data-id]' : '.window[data-id]';
			const el = Array.from(document.querySelectorAll(selector))
				.find((e) => (e as HTMLElement).dataset.id === source.id) as HTMLElement | undefined;
			const rect = el?.getBoundingClientRect();
			if (!rect || rect.width < 1 || rect.height < 1) return '';
			const x = Math.round(rect.left + rect.width / 2);
			const y = Math.round(rect.top + rect.height / 2);
			return `position: fixed; left: ${x}px; top: ${y}px; transform: translate(-50%, -50%);`;
		},
		/** Moves the list into the screen when the window it is centred on is partly off it. */
		keepOpenChooserOnScreen() {
			const vm = this as any;
			const frame = vm.$refs.openChooserFrame as HTMLElement | undefined;
			if (!frame || !vm.openChooser.style) return;
			const r = frame.getBoundingClientRect();
			const margin = 8;
			const left = Math.min(Math.max(r.left, margin), Math.max(margin, window.innerWidth - r.width - margin));
			const top = Math.min(Math.max(r.top, margin), Math.max(margin, window.innerHeight - r.height - margin));
			if (left !== r.left || top !== r.top) {
				vm.openChooser.style = `position: fixed; left: ${Math.round(left)}px; top: ${Math.round(top)}px;`;
			}
		},
		/** Closes the list and answers the request waiting on it. */
		settleOpenChooser(id: string | null) {
			const vm = this as any;
			const settle = vm._openChooserSettle;
			vm._openChooserSettle = null;
			vm.openChooser.visible = false;
			vm.openChooser.items = [];
			vm.openChooser.selectedId = '';
			if (typeof settle === 'function') settle(id);
		},
		confirmOpenChooser(id: string) {
			if (id) (this as any).settleOpenChooser(id);
		},
		cancelOpenChooser() {
			(this as any).settleOpenChooser(null);
		},
		/** Up and down move the choice, Home and End go to the ends, Enter opens, Escape closes. */
		onOpenChooserKeydown(event: KeyboardEvent) {
			const vm = this as any;
			const items = vm.openChooser.items as { id: string }[];
			const index = items.findIndex((i) => i.id === vm.openChooser.selectedId);
			let next = -1;
			switch (event.key) {
				case 'Escape': event.preventDefault(); event.stopPropagation(); vm.cancelOpenChooser(); return;
				case 'Enter':
					if ((event.target as HTMLElement)?.tagName === 'BUTTON') return;
					event.preventDefault(); vm.confirmOpenChooser(vm.openChooser.selectedId); return;
				case 'ArrowDown': next = index < 0 ? 0 : Math.min(items.length - 1, index + 1); break;
				case 'ArrowUp': next = index < 0 ? items.length - 1 : Math.max(0, index - 1); break;
				case 'Home': next = 0; break;
				case 'End': next = items.length - 1; break;
				default: return;
			}
			event.preventDefault();
			if (next >= 0 && items[next]) {
				vm.openChooser.selectedId = items[next].id;
				vm.$nextTick(() => {
					(vm.$refs.openChooserList as HTMLElement | undefined)
						?.querySelector('.open-chooser-item.selected')?.scrollIntoView({ block: 'nearest' });
				});
			}
		},
		// Deliver fresh launch options to an already-running app (singleton
		// re-launch). The app receives `{ type: 'app-reopen', options }` in its
		// window message listener and re-routes to the requested view. Apps that
		// do not handle it simply ignore the message (the window still gets
		// focused), so this is safe for every app.
		retargetApp(instance: ApplicationInstance, options: Record<string, any>) {
			const iframe = document.querySelector(`iframe[data-app-id="${instance.id}"]`) as HTMLIFrameElement | null;
			if (iframe?.contentWindow) {
				iframe.contentWindow.postMessage({ type: 'app-reopen', options }, window.location.origin);
			}
		},
		/** Whether the window is the frame of one of the shell's app windows or widgets. */
		isShellFrame(source: Window | null): boolean {
			if (!source) return false;
			for (const iframe of Array.from(document.querySelectorAll('iframe[data-app-id]')) as HTMLIFrameElement[]) {
				if (iframe.contentWindow === source) return true;
			}
			return false;
		},
		// =====================================================================
		// Notices: toasts and the notification center
		// (lib/notifications.ts, stores/notification-store.ts)
		// =====================================================================

		/**
		 * Mirrors the notification store into the view-model, reads the
		 * notices kept for the user on the server — again whenever the list
		 * changes, on this desktop or another — and listens for the notices
		 * published to this browser on the Webtop's event stream.
		 */
		async startNotifications() {
			const vm = this;
			vm.stopNotifications();
			const mirror = (state: { notifications: Notification[]; unreadCount: number }) => {
				vm.notifications = state.notifications.slice();
				vm.unreadNotificationCount = state.unreadCount;
			};
			mirror(notificationStore.state);
			// The user's folder first, so that nothing changes unseen between
			// reading the list and watching it.
			try {
				const path = await window.Webtop.api.notices.watchPath();
				vm._noticeFolderUnwatch = window.Webtop.api.eventHub.watchNode(path, () => vm.scheduleNoticeReload());
			} catch (e) {
				console.warn('[Webtop] Notices cannot be watched:', e);
			}
			// What is there already goes to the center without a toast: the
			// store is subscribed, and so the toasts begin, only after it —
			// except a notice that asks for an answer now (persistent, its time
			// not up, unread: a call ringing while this desktop opened), which
			// is raised as it would have been, with its sound.
			await vm.loadNotices();
			mirror(notificationStore.state);
			knownNoticeIDs = new Set(notificationStore.state.notifications.map((n) => n.id));
			for (const n of (notificationStore.state.notifications as Notification[]).slice().reverse()) {
				if (!n.read && n.data?.persistent && !isExpired(n.data || {})) vm.showToast(n.id);
			}
			vm._notificationUnsub = notificationStore.subscribe((state) => {
				mirror(state);
				// A toast for each notice that is new and unread — one kept
				// on the server, a topic message, an app's notify alike —
				// oldest first; a toast whose notice is gone (cleared,
				// superseded) goes with it. A notice already read when it
				// arrives was read on another desktop: no toast.
				const alive = new Set(state.notifications.map((n) => n.id));
				const fresh = state.notifications.filter((n) => !knownNoticeIDs.has(n.id) && !n.read && !isExpired(n.data || {})).reverse();
				knownNoticeIDs = alive;
				for (const id of vm.toastIDs.slice()) {
					if (!alive.has(id)) vm.dismissToast(id);
				}
				for (const n of fresh) vm.showToast(n.id);
			});
			// The event stream tells of a change only while it is open: what
			// changed while it was lost (the network gone for a moment, the
			// computer asleep, the server restarted) is never told. So the list
			// is read again each time the stream is back — a call that began to
			// ring meanwhile is raised then, for the time it still rings.
			try {
				vm._noticeStreamUnwatch = window.Webtop.api.eventHub.watchReconnect(() => vm.scheduleNoticeReload());
			} catch (e) {
				console.warn('[Webtop] The event stream cannot be followed:', e);
			}
			try {
				vm._notificationTopicUnwatch = window.Webtop.api.eventHub.watchTopic(
					NOTIFICATIONS_TOPIC,
					// Anyone signed in may publish here: such a notice neither stays nor
					// plays a sound (see lib/notifications.ts).
					(event: TopicMessageEvent) => vm.receiveNotice(fromTopic(toNotice(event.payload))),
				);
			} catch (e) {
				console.warn('[Webtop] Notifications cannot be watched:', e);
			}
		},
		stopNotifications() {
			const vm = this;
			if (vm._notificationUnsub) {
				vm._notificationUnsub();
				vm._notificationUnsub = null;
			}
			if (vm._notificationTopicUnwatch) {
				try { vm._notificationTopicUnwatch(); } catch { /* ignore */ }
				vm._notificationTopicUnwatch = null;
			}
			if (vm._noticeFolderUnwatch) {
				try { vm._noticeFolderUnwatch(); } catch { /* ignore */ }
				vm._noticeFolderUnwatch = null;
			}
			if (vm._noticeStreamUnwatch) {
				try { vm._noticeStreamUnwatch(); } catch { /* ignore */ }
				vm._noticeStreamUnwatch = null;
			}
			if (vm._noticeReloadTimer) {
				clearTimeout(vm._noticeReloadTimer);
				vm._noticeReloadTimer = null;
			}
			for (const id of Object.keys(vm._toastTimers)) {
				clearTimeout(vm._toastTimers[id]);
			}
			vm._toastTimers = {};
			for (const stop of Object.values(vm._toastSounds) as (() => void)[]) stop();
			vm._toastSounds = {};
			vm.toastIDs = [];
		},
		/** The list changed somewhere: read it again, once, when the changes stop coming. */
		scheduleNoticeReload() {
			const vm = this;
			if (vm._noticeReloadTimer) clearTimeout(vm._noticeReloadTimer);
			vm._noticeReloadTimer = setTimeout(() => {
				vm._noticeReloadTimer = null;
				void vm.loadNotices();
			}, NOTICE_RELOAD_MS);
		},
		/**
		 * Reads the notices kept for the user and puts them in the store in
		 * place of those read before. A notice that is new here and about
		 * what the reader is looking at is counted as read right away, for
		 * every desktop, instead of being shown.
		 */
		async loadNotices() {
			const vm = this;
			let kept: WebtopNotice[];
			try {
				kept = await window.Webtop.api.notices.list();
			} catch (e) {
				console.warn('[Webtop] Notices cannot be read:', e);
				return;
			}
			const notifications: Notification[] = [];
			for (const record of kept) {
				const notice = toNotice(record);
				if (!notice) continue;
				let read = record.read;
				if (!read && !knownNoticeIDs.has(record.id) && notice.context && vm.isContextActive(notice.context)) {
					read = true;
					window.Webtop.api.notices.markRead(record.id).catch((e: unknown) => console.warn('[Webtop] Notice not marked read:', e));
				}
				const { title, body, ...data } = notice;
				notifications.push({
					id: record.id,
					type: 'INFO',
					title,
					message: body ?? '',
					severity: 'LOW',
					timestamp: record.at,
					read,
					remote: true,
					data,
				});
			}
			notificationActions.replaceRemote(notifications);
		},
		/**
		 * Takes a notice in: kept in the store, and so shown as a toast and
		 * in the notification center — unless the reader is looking at what
		 * it is about, in which case it is dropped.
		 */
		receiveNotice(notice: Notice | null) {
			const vm = this;
			if (!notice) return;
			if (notice.context && vm.isContextActive(notice.context)) return;
			const { title, body, ...data } = notice;
			notificationActions.info(title, body ?? '', data);
		},
		/** Whether the active window reports that it is showing the context. */
		isContextActive(context: string): boolean {
			const vm = this;
			const active = vm.activeAppInstanceID;
			if (!active || !document.hasFocus()) return false;
			return vm.instanceContext[active] === context;
		},
		/** The app instance whose iframe is the window, or undefined. */
		instanceOfWindow(source: Window | null): ApplicationInstance | undefined {
			const vm = this;
			if (!source) return undefined;
			for (const iframe of Array.from(document.querySelectorAll('iframe[data-app-id]')) as HTMLIFrameElement[]) {
				if (iframe.contentWindow === source) {
					const id = iframe.getAttribute('data-app-id');
					return vm.appInstances.find((i: ApplicationInstance) => i.id === id);
				}
			}
			return undefined;
		},
		setInstanceContext(source: Window | null, key: unknown) {
			const vm = this;
			const instance = vm.instanceOfWindow(source);
			if (!instance) return;
			const value = typeof key === 'string' ? key : '';
			if (vm.instanceContext[instance.id] === value) return;
			vm.instanceContext = { ...vm.instanceContext, [instance.id]: value };
			// A toast about what the reader now looks at has done its work.
			if (value && vm.isContextActive(value)) {
				for (const n of vm.toastNotifications() as Notification[]) {
					if (n.data?.context === value) vm.dismissToast(n.id);
				}
			}
		},

		// --- toasts ------------------------------------------------------------

		/**
		 * Shows the notice as a toast for a few seconds — or, for a persistent
		 * one, until its `until` (at most PERSISTENT_TOAST_MAX_MS), or until it
		 * is read, dismissed or taken back — and plays its sound.
		 */
		showToast(id: string) {
			const vm = this;
			const n = (notificationStore.state.notifications as Notification[]).find((x) => x.id === id);
			const persistent = !!n?.data?.persistent;
			// Only so many at once: the oldest makes room, a persistent one last.
			while (vm.toastIDs.length >= MAX_TOASTS) {
				const all = notificationStore.state.notifications as Notification[];
				const passing = (vm.toastIDs as string[]).find((t) => !all.find((x) => x.id === t)?.data?.persistent);
				vm.dismissToast(passing ?? vm.toastIDs[0]);
			}
			vm.toastIDs = [...vm.toastIDs, id];
			let ms = TOAST_MS;
			if (persistent) {
				const until = typeof n?.data?.until === 'string' ? Date.parse(n.data.until) - Date.now() : PERSISTENT_TOAST_MAX_MS;
				ms = Math.max(0, Math.min(until, PERSISTENT_TOAST_MAX_MS));
			}
			vm._toastTimers[id] = setTimeout(() => vm.dismissToast(id), ms);
			const sound = n?.data?.sound;
			if (sound === 'chime' || sound === 'ring') vm._toastSounds[id] = playNoticeSound(sound);
		},
		dismissToast(id: string) {
			const vm = this;
			if (vm._toastTimers[id]) {
				clearTimeout(vm._toastTimers[id]);
				delete vm._toastTimers[id];
			}
			if (vm._toastSounds[id]) {
				vm._toastSounds[id]();
				delete vm._toastSounds[id];
			}
			if (vm.toastIDs.indexOf(id) !== -1) {
				vm.toastIDs = vm.toastIDs.filter((x: string) => x !== id);
			}
		},
		/** The toasts in the order they stack: newest at the bottom, nearest the corner. */
		toastNotifications(): Notification[] {
			const vm = this;
			const byId = new Map<string, Notification>((vm.notifications as Notification[]).map((n) => [n.id, n]));
			return (vm.toastIDs as string[]).map((id) => byId.get(id)).filter((n): n is Notification => !!n);
		},

		// --- what a notice shows -------------------------------------------------

		/** A text of a notice in the reader's language, resolved in the sending app's scope. */
		noticeText(n: Notification, which: 'title' | 'message'): string {
			return this.resolveNoticeText(n[which], n.data?.app);
		},
		/**
		 * One message reference in the reader's language. A placeholder value
		 * may itself be a message reference (e.g. a task's localized name),
		 * resolved the same way before it is put in.
		 */
		resolveNoticeText(value: NotificationText, app?: string): string {
			const vm = this;
			if (typeof value === 'string') return value;
			if (!value || !value.id) return '';
			let params: Record<string, any> | undefined;
			if (value.params) {
				params = {};
				for (const [name, param] of Object.entries(value.params)) {
					const isRef = !!param && typeof param === 'object' && typeof (param as any).id === 'string';
					params[name] = isRef ? vm.resolveNoticeText(param as NotificationText, app) : param;
				}
			}
			return translate(vm.localization, window.Webtop, value.id, params, value.fallback ?? value.id, app);
		},
		noticeApp(n: Notification): Application | null {
			const relPath = n.data?.app;
			if (!relPath) return null;
			return (window.Webtop.apps || []).find((a: Application) => a.relPath === relPath) || null;
		},
		noticeAppIconURL(n: Notification): string {
			const app = this.noticeApp(n);
			return app ? this.iconURL(app) : '';
		},
		noticeIcon(n: Notification): string {
			const icon = n.data?.icon;
			if (icon) return icon;
			switch (n.type) {
				case 'ERROR': return 'bi-exclamation-octagon';
				case 'WARNING': return 'bi-exclamation-triangle';
				case 'TASK': return 'bi-check2-square';
				default: return 'bi-bell';
			}
		},
		/** When the notice came: the time today, the date and time before. */
		noticeTime(n: Notification): string {
			const vm = this;
			const locale = vm.localization.locale || undefined;
			const timeZone = vm.localization.timeZone || undefined;
			const at = new Date(n.timestamp);
			const now = new Date();
			try {
				const sameDay = at.toLocaleDateString(locale, { timeZone }) === now.toLocaleDateString(locale, { timeZone });
				return sameDay
					? at.toLocaleTimeString(locale, { hour: 'numeric', minute: 'numeric', timeZone })
					: at.toLocaleString(locale, { month: 'short', day: 'numeric', hour: 'numeric', minute: 'numeric', timeZone });
			} catch {
				return at.toLocaleString();
			}
		},

		// --- what a click does ---------------------------------------------------

		/** Opens what the notice is about, and counts it as read — on every desktop, for one kept on the server. */
		openNotification(n: Notification) {
			const vm = this;
			if (n.remote && !n.read) {
				window.Webtop.api.notices.markRead(n.id).catch((e: unknown) => console.warn('[Webtop] Notice not marked read:', e));
			}
			notificationActions.markAsRead(n.id);
			vm.dismissToast(n.id);
			vm.notificationCenterOpen = false;
			const app = vm.noticeApp(n);
			if (!app) return;
			// A plain copy: `n` comes from reactive state, and the options
			// are posted to the app's window, which a Proxy cannot be.
			const options = JSON.parse(JSON.stringify(n.data?.options || {}));
			vm.openAppWithOptions({ appId: app.id, options });
		},
		/** The buttons of a notice, while its time is not up. */
		noticeActions(n: Notification): NoticeAction[] {
			const actions = n.data?.actions;
			if (!Array.isArray(actions) || !actions.length || isExpired(n.data || {})) return [];
			return actions as NoticeAction[];
		},
		/** A button of a notice: opens its app with the button's launch options, and counts the notice as read. */
		runNoticeAction(n: Notification, action: NoticeAction) {
			const vm = this;
			if (n.remote && !n.read) {
				window.Webtop.api.notices.markRead(n.id).catch((e: unknown) => console.warn('[Webtop] Notice not marked read:', e));
			}
			notificationActions.markAsRead(n.id);
			vm.dismissToast(n.id);
			vm.notificationCenterOpen = false;
			const app = vm.noticeApp(n);
			if (!app) return;
			const options = JSON.parse(JSON.stringify(action.options || {}));
			vm.openAppWithOptions({ appId: app.id, options });
		},
		noticeActionLabel(n: Notification, action: NoticeAction): string {
			return this.resolveNoticeText(action.label, n.data?.app);
		},
		removeNotification(n: Notification) {
			if (n.remote) {
				window.Webtop.api.notices.remove(n.id).catch((e: unknown) => console.warn('[Webtop] Notice not dismissed:', e));
			}
			notificationActions.remove(n.id);
		},
		toggleNotificationCenter() {
			const vm = this;
			vm.notificationCenterOpen = !vm.notificationCenterOpen;
			if (vm.notificationCenterOpen) {
				// The list shows what the toasts were showing.
				for (const id of vm.toastIDs.slice()) vm.dismissToast(id);
			}
		},
		closeNotificationCenter() {
			this.notificationCenterOpen = false;
		},
		markAllNotificationsRead() {
			if ((this.notifications as Notification[]).some((n) => n.remote && !n.read)) {
				window.Webtop.api.notices.markAllRead().catch((e: unknown) => console.warn('[Webtop] Notices not marked read:', e));
			}
			notificationActions.markAllAsRead();
		},
		clearNotifications() {
			if ((this.notifications as Notification[]).some((n) => n.remote)) {
				window.Webtop.api.notices.clear().catch((e: unknown) => console.warn('[Webtop] Notices not cleared:', e));
			}
			notificationActions.clearAll();
			this.notificationCenterOpen = false;
		},

		// `file` names what is not a repository path — a cloud file, or a file served
		// at a URL (a mail attachment) — for an app that opens files through
		// lib/file-handle.ts (app.yml `fileHandles: true`); it reaches the app as
		// `launchOptions.file`, as it is.
		// A file opened in an app is a launch with `path`, `mimeType` and `file`:
		// a singleton app already running is brought to the front and given
		// them as an `app-reopen` message.
		async openFileWithApp(payload: { appId: string; filePath: string | null; mimeType: string; file?: Record<string, unknown> | null }) {
			await this.openAppWithOptions({
				appId: payload.appId,
				options: {
					path: payload.filePath || null,
					mimeType: payload.mimeType,
					...(payload.file ? { file: payload.file } : {}),
				},
			});
		},
		// =====================================================================
		// Desktop drag/drop, paste, selection, context menu, upload progress.
		// =====================================================================
		_hasInternalDragData(event: DragEvent): boolean {
			if (event.dataTransfer?.types && Array.from(event.dataTransfer.types).includes('application/x-webtop-files')) return true;
			// The drag data of a save chip (`save`) is not an internal drag.
			try { if (Array.isArray((window as any).__webtopDragData?.items)) return true; } catch { /* ignore */ }
			return false;
		},
		_getInternalDragItems(event: DragEvent): { path: string; name: string; isCollection: boolean }[] | null {
			try {
				const raw = event.dataTransfer?.getData('application/x-webtop-files');
				if (raw) return JSON.parse(raw);
			} catch { /* ignore */ }
			try {
				const parentData = (window as any).__webtopDragData;
				if (parentData?.items) return parentData.items;
			} catch { /* ignore */ }
			return null;
		},
		_isInternalDropForbidden(event: DragEvent): boolean {
			const vm = this as any;
			try {
				const parentData = (window as any).__webtopDragData;
				if (parentData && parentData.sourceFolderPath === vm.desktopFolderPath) {
					// Same folder: Ctrl (copy) duplicates; a plain move is a
					// reposition in the manual layout and a no-op in the flow.
					return !event.ctrlKey && vm.desktopLayoutMode !== 'manual';
				}
			} catch { /* ignore */ }
			return false;
		},
		// A plain drag of desktop icons onto empty desktop, in the manual
		// layout: nothing moves in the repository, only the icons' cells.
		_isDesktopReposition(event: DragEvent): boolean {
			const vm = this as any;
			if (vm.desktopLayoutMode !== 'manual' || event.ctrlKey) return false;
			try {
				const parentData = (window as any).__webtopDragData;
				return !!parentData && parentData.sourceFolderPath === vm.desktopFolderPath;
			} catch {
				return false;
			}
		},
		// Desktop background drop target. Accepts OS file drops AND internal
		// Webtop drags (e.g. dragged out of Content Browser).
		onDesktopAreaDragOver(event: DragEvent) {
			const vm = this as any;
			if (!event.dataTransfer) return;
			const types = Array.from(event.dataTransfer.types || []);
			const hasInternal = vm._hasInternalDragData(event);
			const hasFiles = types.includes('Files');
			// A file to save: an editor's Save As chip, a form's file, a mail attachment.
			const save = readSaveDrag(event);
			if (!hasInternal && !hasFiles && !save) return;
			event.preventDefault();
			if (hasInternal) {
				if (vm._isInternalDropForbidden(event)) {
					event.dataTransfer.dropEffect = 'none';
				} else {
					// An entry of a cloud drive is always copied into the Desktop.
					let cloud = false;
					try { cloud = !!(window as any).__webtopDragData?.items?.some((it: any) => it && it.cloud); } catch { /* ignore */ }
					event.dataTransfer.dropEffect = (event.ctrlKey || cloud) ? 'copy' : 'move';
				}
			} else if (save) {
				// A file to save copies into the Desktop, unless its sender
				// says it cannot be saved in the repository.
				event.dataTransfer.dropEffect = saveDropAllowedAt(save, { kind: 'repository', path: vm.desktopFolderPath }) ? 'copy' : 'none';
			} else {
				// OS files copy into the Desktop.
				event.dataTransfer.dropEffect = 'copy';
			}
		},
		async onDesktopAreaDrop(event: DragEvent) {
			const vm = this as any;
			if (!event.dataTransfer) return;
			const types = Array.from(event.dataTransfer.types || []);
			const hasInternal = vm._hasInternalDragData(event);
			const hasFiles = types.includes('Files');
			// Read now: the drag data and the sender's objects are gone once anything is awaited.
			const save = readSaveDrag(event);
			if (!hasInternal && !hasFiles && !save) return;
			event.preventDefault();

			if (!vm.hasDesktopFolder) {
				vm.showMissingDesktopAlert();
				return;
			}

			if (hasInternal) {
				if (vm._isDesktopReposition(event)) {
					const area = vm.$refs.desktopArea as HTMLElement | undefined;
					const rect = area?.getBoundingClientRect();
					if (rect) {
						document.dispatchEvent(new CustomEvent('webtop-desktop-place', {
							detail: { x: event.clientX - rect.left, y: event.clientY - rect.top },
						}));
					}
					try { (window as any).__webtopDragData = null; } catch { /* ignore */ }
					return;
				}
				if (vm._isInternalDropForbidden(event)) return;
				const items = vm._getInternalDragItems(event);
				if (!items || items.length === 0) return;
				await vm._executeInternalDropToDesktop(items, vm.desktopFolderPath, event.ctrlKey);
				try { (window as any).__webtopDragData = null; } catch { /* ignore */ }
				return;
			}

			// A file to save (an editor's Save As chip, a form's file, a mail
			// attachment), written as a new file on the Desktop.
			if (save) {
				await vm._saveDropToDesktop(save, vm.desktopFolderPath);
				return;
			}

			// OS file drop — collect entries (preserves directory structure).
			const itemList = event.dataTransfer.items;
			if (itemList && itemList.length > 0) {
				const entries = Array.from(itemList).map(i => (i as any).webkitGetAsEntry?.()).filter(e => e);
				if (entries.length > 0) {
					const files: { file: File; relPath: string }[] = [];
					for (const entry of entries) {
						await vm._collectFileEntry(entry, '', files);
					}
					await vm.uploadFilesToDesktop(files);
					return;
				}
			}
			const files = Array.from(event.dataTransfer.files || []);
			if (files.length > 0) {
				await vm.uploadFilesToDesktop(files.map((f: File) => ({ file: f, relPath: f.name })));
			}
		},
		async onDesktopAreaPaste(event: ClipboardEvent) {
			const vm = this as any;
			if (!event.clipboardData) return;
			const files = Array.from(event.clipboardData.files || []);
			if (files.length === 0) return;
			event.preventDefault();

			if (!vm.hasDesktopFolder) {
				vm.showMissingDesktopAlert();
				return;
			}
			await vm.uploadFilesToDesktop(files.map((f: File) => ({ file: f, relPath: f.name })));
		},
		// Drop on a folder icon — same logic as drop on the desktop background
		// but the destination is the inner folder.
		async onDesktopIconDrop(targetPath: string, isCopy: boolean, _osItems?: any[], save?: SaveDrag) {
			const vm = this as any;
			if (!vm.hasDesktopFolder) return;
			// A file to save dropped onto a folder icon (read in the icon's own
			// drop event and forwarded here) → saved into that folder.
			if (save) {
				await vm._saveDropToDesktop(save, targetPath);
				return;
			}
			// Internal drag is the common case. OS files dropped on a folder
			// icon: not currently supported (would require holding the
			// DataTransfer until after async work; we keep desktop-area drop
			// handling for now).
			const data = (window as any).__webtopDragData;
			const items = data?.items;
			if (!items || items.length === 0) return;
			if (data.sourceFolderPath === targetPath && !isCopy) return;
			await vm._executeInternalDropToDesktop(items, targetPath, isCopy);
			try { (window as any).__webtopDragData = null; } catch { /* ignore */ }
		},
		async _collectFileEntry(entry: any, prefix: string, out: { file: File; relPath: string }[]) {
			const full = prefix ? `${prefix}/${entry.name}` : entry.name;
			if (entry.isFile) {
				await new Promise<void>((resolve, reject) => {
					entry.file((f: File) => { out.push({ file: f, relPath: full }); resolve(); }, reject);
				});
			} else if (entry.isDirectory) {
				const reader = entry.createReader();
				await new Promise<void>((resolve, reject) => {
					const read = () => reader.readEntries(async (ents: any[]) => {
						if (!ents.length) { resolve(); return; }
						for (const e of ents) {
							await this._collectFileEntry(e, full, out);
						}
						read();
					}, reject);
					read();
				});
			}
		},
		// ---------------------------------------------------------------------
		// Upload pipeline (OS files / paste / Content Browser drop reused this).
		// ---------------------------------------------------------------------
		async uploadFilesToDesktop(files: { file: File; relPath: string }[]) {
			const vm = this as any;
			if (vm.desktopUploadMonitor) return;
			if (files.length === 0) return;

			const userId = window.Webtop.currentUser.id;
			const parentPath = `/home/users/${userId}/Desktop`;
			const contentService = window.Webtop.api.content;

			vm.desktopErrorMessage = '';
			vm.desktopUploadMonitor = {
				isCanceled: false,
				target: { currentFile: '', progressPercent: 0 },
				cancel() { this.isCanceled = true; },
			};

			let overwriteAll = false;
			let skipAll = false;

			try {
				for (const info of files) {
					if (vm.desktopUploadMonitor.isCanceled) break;
					vm.desktopUploadMonitor.target.currentFile = info.relPath;
					vm.desktopUploadMonitor.target.progressPercent = 0;

					// Ensure parent subdirectories exist (preserves OS folder structure).
					const parts = info.relPath.split('/');
					const filename = parts.pop() as string;
					const dir = parts.join('/');
					const folderPath = parentPath + (dir ? '/' + dir : '');
					await vm._ensureDesktopFolder(folderPath);

					const destPath = folderPath + '/' + filename;
					const existing = await contentService.getNode(destPath).catch(() => null);
					let nameToUse = filename;
					if (existing) {
						let action = overwriteAll ? 'overwrite' : skipAll ? 'skip' : await vm.askDesktopConflict(info.relPath);
						if (action === 'overwriteAll') { overwriteAll = true; action = 'overwrite'; }
						if (action === 'skipAll') { skipAll = true; action = 'skip'; }
						if (action === 'cancel') { vm.desktopUploadMonitor.cancel(); break; }
						if (action === 'skip') continue;
					}

					const uploadInfo = await contentService.initiateMultipartUpload();
					const uploadId = uploadInfo.uploadId;
					try {
						const appended = await contentService.appendMultipartUploadData(uploadId, info.file, {
							onProgress: (sent, total) => {
								vm.desktopUploadMonitor.target.progressPercent = total > 0
									? Math.min(100, Math.floor((sent / total) * 100))
									: 100;
							},
							isCanceled: () => vm.desktopUploadMonitor.isCanceled,
						});
						if (!appended || vm.desktopUploadMonitor.isCanceled) {
							try { await contentService.abortMultipartUpload(uploadId); } catch { /* ignore */ }
							break;
						}
						// A taken name keeps its file: the content is replaced, the
						// version history, lock and access control stay.
						await contentService.completeMultipartUpload(
							uploadId,
							folderPath,
							nameToUse,
							info.file.type || 'application/octet-stream',
							!!existing,
						);
					} catch (error: any) {
						try { await contentService.abortMultipartUpload(uploadId); } catch { /* ignore */ }
						if (!vm.desktopUploadMonitor.isCanceled) {
							vm.desktopErrorMessage = error?.message || String(error) || 'Upload failed';
						}
						break;
					}
				}
			} finally {
				if (!vm.desktopErrorMessage) {
					vm.desktopUploadMonitor = null;
				}
				document.dispatchEvent(new CustomEvent('webtop-desktop-reload'));
			}
		},
		// Saves what a save drag carries (an editor's Save As chip, a form's
		// file, a mail attachment) into a Desktop folder: the Desktop itself
		// for a background drop, a folder icon's folder for an icon drop. The
		// same writer as the Content Browser's, with the Desktop's progress
		// overlay and conflict dialog. `save` was read in the drop event, and
		// this starts writing before anything is awaited.
		async _saveDropToDesktop(save: SaveDrag, destFolderPath: string) {
			const vm = this as any;
			const target = { kind: 'repository' as const, path: destFolderPath };
			if (vm.desktopUploadMonitor || !save.items.length || !saveDropAllowedAt(save, target)) {
				clearSaveDrag();
				return;
			}
			vm.desktopErrorMessage = '';
			vm.desktopUploadMonitor = {
				isCanceled: false,
				target: { currentFile: save.items[0].name, progressPercent: 0 },
				cancel() { this.isCanceled = true; },
			};
			const monitor = vm.desktopUploadMonitor;
			const api = window.Webtop.api;
			const writing = writeSaveDrop(save, target, {
				content: api.content,
				cloud: api.cloud,
				eventHub: api.eventHub,
				monitor,
				askConflict: (name: string) => vm.askDesktopConflict(name),
				saved: (entries) => { for (const e of entries) void api.history.recordSaved({ location: e.path, name: e.name, mimeType: e.mimeType }); },
			});
			clearSaveDrag();
			try {
				await writing;
			} catch (error: any) {
				if (error instanceof SaveSourceError) {
					vm.desktopErrorMessage = vm.t('webtop.desktop.dragReadFailed', { name: error.itemName, error: error.detail }, '{name} could not be read from where it was dragged. {error}');
				} else if (!monitor.isCanceled) {
					vm.desktopErrorMessage = error?.message || String(error) || 'Save failed';
				}
			} finally {
				if (!vm.desktopErrorMessage) {
					vm.desktopUploadMonitor = null;
				}
				document.dispatchEvent(new CustomEvent('webtop-desktop-reload'));
			}
		},
		closeDesktopUpload() {
			const vm = this as any;
			vm.desktopUploadMonitor = null;
			vm.desktopErrorMessage = '';
		},
		askDesktopConflict(path: string): Promise<string> {
			const vm = this as any;
			return new Promise<string>((resolve) => {
				vm.desktopUploadMonitor.target.currentFile = path;
				vm.desktopConflictDialog.resolve = resolve;
				vm.desktopConflictDialog.visible = true;
			});
		},
		onDesktopConflictAction(action: string) {
			const vm = this as any;
			vm.desktopConflictDialog.visible = false;
			const resolve = vm.desktopConflictDialog.resolve;
			vm.desktopConflictDialog.resolve = null;
			if (resolve) resolve(action);
		},
		async _ensureDesktopFolder(path: string) {
			const contentService = window.Webtop.api.content;
			const userId = window.Webtop.currentUser.id;
			const root = `/home/users/${userId}/Desktop`;
			if (path === root) return;
			const existing = await contentService.getNode(path).catch(() => null);
			if (existing) return;
			const slash = path.lastIndexOf('/');
			const parent = path.substring(0, slash);
			const name = path.substring(slash + 1);
			await this._ensureDesktopFolder(parent);
			await contentService.createFolder(parent, name).catch(() => null);
		},
		// ---------------------------------------------------------------------
		// Internal move/copy from Content Browser → Desktop folder/icon.
		// ---------------------------------------------------------------------
		async _executeInternalDropToDesktop(
			dragItems: { path: string; name: string; isCollection: boolean }[],
			destPath: string,
			isCopy: boolean,
		) {
			const vm = this as any;
			const contentService = window.Webtop.api.content;
			vm.desktopErrorMessage = '';
			vm.desktopUploadMonitor = {
				isCanceled: false,
				target: { currentFile: '', progressPercent: 0 },
				cancel() { this.isCanceled = true; },
			};
			let overwriteAll = false;
			let skipAll = false;

			try {
				for (const dragItem of dragItems) {
					if (vm.desktopUploadMonitor.isCanceled) break;
					vm.desktopUploadMonitor.target.currentFile = dragItem.name;
					vm.desktopUploadMonitor.target.progressPercent = 0;

					// An entry of a cloud drive (dragged out of the Content Browser's
					// cloud listing) is copied into the folder, never moved: the
					// provider keeps it. A name the folder has gets a number.
					const cloud = (dragItem as any).cloud;
					if (cloud && cloud.id) {
						await window.Webtop.api.cloud.importFile(cloud.provider, cloud.id, destPath, { driveId: cloud.driveId });
						vm.desktopUploadMonitor.target.progressPercent = 100;
						continue;
					}

					const sourceParent = dragItem.path.substring(0, dragItem.path.lastIndexOf('/'));
					if (dragItem.isCollection && (destPath === dragItem.path || destPath.startsWith(dragItem.path + '/'))) {
						continue;
					}
					if (!isCopy && sourceParent === destPath) continue;

					if (isCopy && sourceParent === destPath) {
						const copyName = await vm._generateDesktopCopyName(dragItem.name, destPath, contentService);
						await contentService.copyNode(dragItem.path, destPath, copyName);
						continue;
					}

					const targetNodePath = destPath + '/' + dragItem.name;
					const existing = await contentService.getNode(targetNodePath).catch(() => null);
					if (existing) {
						let action = overwriteAll ? 'overwrite' : skipAll ? 'skip' : await vm.askDesktopConflict(dragItem.name);
						if (action === 'overwriteAll') { overwriteAll = true; action = 'overwrite'; }
						if (action === 'skipAll') { skipAll = true; action = 'skip'; }
						if (action === 'cancel') { vm.desktopUploadMonitor.cancel(); break; }
						if (action === 'skip') continue;
						// Overwrite: a file copied onto a file keeps the existing
						// node (versions, lock, ACL) and takes the new content;
						// anything else replaces the existing item.
						if (isCopy && !dragItem.isCollection && !isFolderNode(existing)) {
							await contentService.copyNode(dragItem.path, destPath, undefined, { overwrite: true });
							vm.desktopUploadMonitor.target.progressPercent = 100;
							continue;
						}
						await contentService.deleteNode(targetNodePath);
					}
					if (isCopy) {
						await contentService.copyNode(dragItem.path, destPath);
					} else {
						await contentService.moveNode(dragItem.path, destPath);
					}
					vm.desktopUploadMonitor.target.progressPercent = 100;
				}
			} catch (error: any) {
				if (!vm.desktopUploadMonitor.isCanceled) {
					vm.desktopErrorMessage = error?.message || String(error) || 'Operation failed';
				}
			} finally {
				if (!vm.desktopErrorMessage) {
					vm.desktopUploadMonitor = null;
				}
				document.dispatchEvent(new CustomEvent('webtop-desktop-reload'));
			}
		},
		async _generateDesktopCopyName(originalName: string, destPath: string, contentService: any): Promise<string> {
			const dot = originalName.lastIndexOf('.');
			const base = dot > 0 ? originalName.substring(0, dot) : originalName;
			const ext = dot > 0 ? originalName.substring(dot) : '';
			let candidate = `${base} - Copy${ext}`;
			let existing = await contentService.getNode(`${destPath}/${candidate}`).catch(() => null);
			if (!existing) return candidate;
			for (let i = 2; i <= 100; i++) {
				candidate = `${base} - Copy (${i})${ext}`;
				existing = await contentService.getNode(`${destPath}/${candidate}`).catch(() => null);
				if (!existing) return candidate;
			}
			return `${base} - Copy (${Date.now()})${ext}`;
		},
		// ---------------------------------------------------------------------
		// Keyboard shortcuts + shared clipboard (copy / cut / paste).
		//
		// The clipboard lives on the top window as __webtopClipboard, the same
		// object Content Browser reads/writes via window.parent. That makes
		// "Copy in Content Browser → Paste on the Desktop" (and vice-versa) work
		// with no extra messaging. Shape: { mode: 'copy'|'cut', items: [{ path,
		// name, isCollection }] } — identical to content-browser/app.ts.
		// ---------------------------------------------------------------------
		_getDesktopClipboard(): { mode: 'copy' | 'cut' | null; items: { path: string; name: string; isCollection: boolean }[] } {
			try {
				const shared = (window as any).__webtopClipboard;
				if (shared?.mode && shared?.items?.length > 0) return shared;
			} catch { /* ignore */ }
			return { mode: null, items: [] };
		},
		_setDesktopClipboard(mode: 'copy' | 'cut', items: { path: string; name: string; isCollection: boolean }[]) {
			try { (window as any).__webtopClipboard = { mode, items }; } catch { /* ignore */ }
		},
		_clearDesktopClipboard() {
			try { (window as any).__webtopClipboard = null; } catch { /* ignore */ }
		},
		desktopClipboardSelected(mode: 'copy' | 'cut') {
			const vm = this as any;
			const selected = vm.desktopItems.filter((i: any) => vm.desktopSelectedIds.includes(i.id));
			if (selected.length === 0) return;
			vm._setDesktopClipboard(mode, selected.map((i: any) => ({ path: i.path, name: i.name, isCollection: i.isCollection })));
		},
		// Paste the shared clipboard into the Desktop root. The internal
		// move/copy pipeline already resolves same-directory duplicates, blocks
		// pasting a folder into itself, and raises the conflict dialog, so we
		// reuse it verbatim and just clear the clipboard after a cut.
		async desktopClipboardPaste() {
			const vm = this as any;
			const cb = vm._getDesktopClipboard();
			if (!cb.mode || cb.items.length === 0) return;
			if (vm.desktopUploadMonitor) return;
			if (!vm.hasDesktopFolder) { vm.showMissingDesktopAlert(); return; }
			const isCopy = cb.mode === 'copy';
			await vm._executeInternalDropToDesktop(cb.items, vm.desktopFolderPath, isCopy);
			if (cb.mode === 'cut') vm._clearDesktopClipboard();
		},
		// Open a desktop icon the way a double-click does: a folder in the
		// Content Browser, a file in the app for its type (as instance.open).
		async openDesktopItem(item: any) {
			const vm = this as any;
			try {
				await vm.openRequest({ path: openUrlOf(item.path), mimeType: item.isCollection ? null : (item.mimeType || null) }, null);
			} catch (error) {
				console.warn('[Webtop] The desktop item was not opened:', error);
			}
		},
		// Routes Ctrl+C / Ctrl+X / Ctrl+V / F2 / Delete / Enter to the desktop.
		// Only fires while the desktop surface holds focus (see the listener
		// comment); we additionally bail out when typing in a field, when any
		// blocking dialog/overlay is up, or when focus sits inside an app
		// window's chrome.
		onDesktopShellKeydown(event: KeyboardEvent) {
			const vm = this as any;
			const target = event.target as HTMLElement | null;
			if (!target) return;
			if (target.closest('input, textarea, select, [contenteditable="true"]')) return;
			// Focus inside an app window (or its iframe wrapper) → leave it to the app.
			if (target.closest('wt-window, .wt-window, wt-widget')) return;
			// Suppress while a modal overlay owns the screen.
			if (vm.desktopRenameDialog.visible || vm.desktopDeleteDialog.visible
				|| vm.desktopNewFolderDialog.visible || vm.desktopNewFileDialog.visible
				|| vm.desktopConflictDialog.visible || vm.desktopAlert.visible || vm.desktopQuestion.visible
				|| vm.desktopUploadMonitor || vm.desktopDeleteMonitor || vm.desktopArchiveMonitor
				|| vm.popup.visible || vm.restoringSession || vm.showSessionPicker
				|| vm.openChooser.visible) {
				return;
			}

			const ctrl = event.ctrlKey || event.metaKey;
			const hasSelection = vm.desktopSelectedIds.length > 0;

			if (ctrl && (event.key === 'c' || event.key === 'C')) {
				if (hasSelection) { event.preventDefault(); vm.desktopClipboardSelected('copy'); }
				return;
			}
			if (ctrl && (event.key === 'x' || event.key === 'X')) {
				if (hasSelection) { event.preventDefault(); vm.desktopClipboardSelected('cut'); }
				return;
			}
			if (ctrl && (event.key === 'v' || event.key === 'V')) {
				if (vm._getDesktopClipboard().mode) { event.preventDefault(); vm.desktopClipboardPaste(); }
				return;
			}
			if (event.key === 'F2') {
				if (vm.desktopSelectedIds.length === 1) {
					const item = vm.desktopItems.find((i: any) => i.id === vm.desktopSelectedIds[0]);
					if (item) { event.preventDefault(); vm.showDesktopRenameDialog(item); }
				}
				return;
			}
			// Enter: open the selected icon, as a double-click does. Single
			// selection only. Left alone when a button or link has focus
			// (taskbar, launcher) so Enter still presses it. Backspace has no
			// meaning on the desktop: there is no folder above it to go to.
			if (event.key === 'Enter' && !ctrl && !event.altKey && !event.shiftKey) {
				if (target.closest('button, a, [role="button"]')) return;
				if (vm.desktopSelectedIds.length === 1) {
					const item = vm.desktopItems.find((i: any) => i.id === vm.desktopSelectedIds[0]);
					if (item) { event.preventDefault(); vm.openDesktopItem(item); }
				}
				return;
			}
			if (event.key === 'Delete') {
				if (hasSelection) {
					event.preventDefault();
					const selected = vm.desktopItems.filter((i: any) => vm.desktopSelectedIds.includes(i.id));
					vm.desktopDeleteDialog.items = selected.slice();
					vm.desktopDeleteDialog.visible = true;
				}
				return;
			}
		},
		// ---------------------------------------------------------------------
		// Selection — click, ctrl/meta toggle, shift extend, rubber-band.
		// ---------------------------------------------------------------------
		onDesktopIconSelect(itemId: string, mods: { ctrlKey: boolean; shiftKey: boolean }) {
			const vm = this as any;
			const items = vm.desktopItems;
			const index = items.findIndex((i: any) => i.id === itemId);
			if (index < 0) return;

			if (mods.shiftKey && vm.desktopLastSelectedIndex >= 0) {
				const start = Math.min(vm.desktopLastSelectedIndex, index);
				const end = Math.max(vm.desktopLastSelectedIndex, index);
				const next: string[] = mods.ctrlKey ? [...vm.desktopSelectedIds] : [];
				for (let i = start; i <= end; i++) {
					const id = items[i].id;
					if (!next.includes(id)) next.push(id);
				}
				vm.desktopSelectedIds = next;
			} else if (mods.ctrlKey) {
				const idx = vm.desktopSelectedIds.indexOf(itemId);
				if (idx >= 0) vm.desktopSelectedIds.splice(idx, 1);
				else vm.desktopSelectedIds.push(itemId);
				vm.desktopLastSelectedIndex = index;
			} else {
				vm.desktopSelectedIds = [itemId];
				vm.desktopLastSelectedIndex = index;
			}
		},
		// Rubber-band selection. Mousedown on #desktop-area falls through any
		// app windows because they sit above only inside their own bounds; the
		// .desktop-icons overlay is pointer-events: none so clicking empty
		// space lands here. We early-return when the target is inside an icon so
		// pressing an icon (to click or drag it) never starts a rubber-band.
		onDesktopAreaMouseDown(event: MouseEvent) {
			const vm = this as any;
			if (event.button !== 0) return;
			const target = event.target as HTMLElement | null;
			if (target?.closest('.desktop-icon')) return;
			if (target?.closest('wt-window, .wt-window, wt-widget')) return;
			const area = vm.$refs.desktopArea as HTMLElement | undefined;
			if (!area) return;
			const rect = area.getBoundingClientRect();
			vm.desktopDragSelection.active = true;
			vm.desktopDragSelection.startX = event.clientX - rect.left;
			vm.desktopDragSelection.startY = event.clientY - rect.top;
			vm.desktopDragSelection.currentX = vm.desktopDragSelection.startX;
			vm.desktopDragSelection.currentY = vm.desktopDragSelection.startY;
			vm.desktopDragSelection.additive = event.ctrlKey || event.metaKey;
			vm.desktopDragSelection.baseSelection = vm.desktopDragSelection.additive ? [...vm.desktopSelectedIds] : [];
			if (!vm.desktopDragSelection.additive) {
				vm.desktopSelectedIds = [];
				vm.desktopLastSelectedIndex = -1;
			}
			vm._desktopBoundMouseMove = vm.onDesktopAreaMouseMove.bind(vm);
			vm._desktopBoundMouseUp = vm.onDesktopAreaMouseUp.bind(vm);
			document.addEventListener('mousemove', vm._desktopBoundMouseMove);
			document.addEventListener('mouseup', vm._desktopBoundMouseUp);
		},
		onDesktopAreaMouseMove(event: MouseEvent) {
			const vm = this as any;
			if (!vm.desktopDragSelection.active) return;
			const area = vm.$refs.desktopArea as HTMLElement | undefined;
			if (!area) return;
			const rect = area.getBoundingClientRect();
			vm.desktopDragSelection.currentX = event.clientX - rect.left;
			vm.desktopDragSelection.currentY = event.clientY - rect.top;
			const sel = vm.desktopSelectionRect;
			const next: string[] = [...vm.desktopDragSelection.baseSelection];
			const icons = area.querySelectorAll('.desktop-icon[data-item-id]') as NodeListOf<HTMLElement>;
			icons.forEach((el) => {
				const r = el.getBoundingClientRect();
				const top = r.top - rect.top;
				const left = r.left - rect.left;
				const right = left + r.width;
				const bottom = top + r.height;
				if (!(sel.right < left || sel.left > right || sel.bottom < top || sel.top > bottom)) {
					const id = el.getAttribute('data-item-id');
					if (id && !next.includes(id)) next.push(id);
				}
			});
			vm.desktopSelectedIds = next;
		},
		onDesktopAreaMouseUp(_event: MouseEvent) {
			const vm = this as any;
			vm.desktopDragSelection.active = false;
			if (vm._desktopBoundMouseMove) {
				document.removeEventListener('mousemove', vm._desktopBoundMouseMove);
				vm._desktopBoundMouseMove = null;
			}
			if (vm._desktopBoundMouseUp) {
				document.removeEventListener('mouseup', vm._desktopBoundMouseUp);
				vm._desktopBoundMouseUp = null;
			}
		},
		// ---------------------------------------------------------------------
		// Context menu (per-icon and empty area).
		// ---------------------------------------------------------------------
		onDesktopIconContextMenu(itemId: string, x: number, y: number) {
			const vm = this as any;
			if (!vm.desktopSelectedIds.includes(itemId)) {
				const idx = vm.desktopItems.findIndex((i: any) => i.id === itemId);
				vm.desktopSelectedIds = [itemId];
				vm.desktopLastSelectedIndex = idx;
			}
			const selected = vm.desktopItems.filter((i: any) => vm.desktopSelectedIds.includes(i.id));
			const isSingle = selected.length === 1;
			const hasFolder = selected.some((i: any) => i.isCollection);
			const items: any[] = [];
			if (isSingle && hasFolder) items.push({ id: 'open', label: vm.t('webtop.contextMenu.open', undefined, 'Open'), icon: 'bi-folder2-open' });
			if (isSingle && !hasFolder) items.push({ id: 'open', label: vm.t('webtop.contextMenu.open', undefined, 'Open'), icon: 'bi-box-arrow-up-right' });
			items.push({ id: 'download', label: vm.t('webtop.contextMenu.download', undefined, 'Download'), icon: 'bi-download' });
			items.push(
				{ type: 'separator', id: '', label: '' },
				{ id: 'copy', label: vm.t('webtop.contextMenu.copy', undefined, 'Copy'), icon: 'bi-clipboard' },
				{ id: 'cut', label: vm.t('webtop.contextMenu.cut', undefined, 'Cut'), icon: 'bi-scissors' },
			);
			if (vm._getDesktopClipboard().mode) items.push(vm.desktopPasteMenuItem());
			items.push({ type: 'separator', id: '', label: '' });
			if (isSingle) items.push({ id: 'rename', label: vm.t('webtop.contextMenu.rename', undefined, 'Rename'), icon: 'bi-pencil' });
			items.push(...fileActionItems(selected, !!window.Webtop.currentUser?.isAdmin, vm.t));
			// What apps add, as a group of their own.
			const added = desktopIconMenu?.items(selected, vm.desktopFolderPath) || [];
			if (added.length > 0) items.push({ type: 'separator', id: '', label: '' }, ...added);
			items.push({ type: 'separator', id: '', label: '' });
			items.push({ id: 'delete', label: vm.t('common.delete', undefined, 'Delete'), icon: 'bi-trash', danger: true });
			vm.showContextMenu({
				x, y, items,
				onAction: (id: string) => vm.onDesktopContextAction(id, selected),
			});
		},
		desktopPasteMenuItem() {
			return { id: 'paste', label: this.t('webtop.contextMenu.paste', undefined, 'Paste'), icon: 'bi-clipboard-check' };
		},
		/** Loads what apps add to the icons' menu (services/desktop-icon-menu.ts), or brings it up to date. */
		loadDesktopIconMenu() {
			const vm = this as any;
			desktopIconMenu ||= new DesktopIconMenu({
				api: window.Webtop.api,
				userId: window.Webtop.currentUser?.id || null,
				locale: () => vm.localization?.locale || null,
				apps: () => window.Webtop.apps || [],
				openApp: (appId, options) => { vm.openAppWithOptions({ appId, options }); },
				open: (request) => vm.openRequest(request, null),
				openFolder: (path) => { vm.openAppWithOptions({ appId: CONTENT_BROWSER_APP_ID, options: { initialPath: path } }); },
				select: (paths) => {
					vm.desktopSelectedIds = vm.desktopItems.filter((i: any) => paths.includes(i.path)).map((i: any) => i.id);
				},
				notify: (text, tone, app) => {
					const show = tone === 'danger' ? 'error' : tone === 'warning' ? 'warning' : 'info';
					notificationActions[show](vm.appTitle(app), text, { app: app.relPath });
				},
				ask: (question) => vm.askDesktopQuestion(question),
				launch: handToComputer,
				refresh: () => { document.dispatchEvent(new CustomEvent('webtop-desktop-reload')); },
			});
			desktopIconMenu.load();
		},
		// One question at a time: a new one answers the one still open as closed.
		askDesktopQuestion(question: ExtensionQuestion): Promise<string | null> {
			const vm = this as any;
			if (vm.desktopQuestion.resolve) vm.desktopQuestion.resolve(null);
			vm.desktopQuestion.question = question;
			vm.desktopQuestion.visible = true;
			// Focus moves into the dialog, so that its keys reach it.
			vm.$nextTick(() => (vm.$refs.desktopQuestionFrame as HTMLElement | undefined)?.focus());
			return new Promise((resolve) => { vm.desktopQuestion.resolve = resolve; });
		},
		answerDesktopQuestion(id: string | null) {
			const vm = this as any;
			const button = id === null ? null : (vm.desktopQuestion.question?.buttons || []).find((b: any) => b.id === id);
			if (id !== null && (!button || button.disabled)) return;
			const resolve = vm.desktopQuestion.resolve;
			vm.desktopQuestion.visible = false;
			vm.desktopQuestion.question = null;
			vm.desktopQuestion.resolve = null;
			if (resolve) resolve(id);
		},
		onDesktopQuestionKeydown(event: KeyboardEvent) {
			if (event.key !== 'Escape') return;
			event.preventDefault();
			event.stopPropagation();
			(this as any).answerDesktopQuestion(null);
		},
		/** Locks, checks out and so on (services/desktop-file-actions.ts), and shows the icons as they are then. */
		async runDesktopFileAction(action: string, items: any[]) {
			const vm = this as any;
			const isAdmin = !!window.Webtop.currentUser?.isAdmin;
			const targets = fileActionTargets(action, items, isAdmin);
			if (!targets || targets.length === 0) return;
			if (action === 'unlock' && !(await vm.confirmDesktopUnlock(targets))) return;
			const failure = await runFileAction(action, targets, window.Webtop.api.content, vm.t);
			document.dispatchEvent(new CustomEvent('webtop-desktop-reload'));
			if (failure) vm.desktopAlert = { visible: true, ...failure };
		},
		/** Asks before an administrator releases locks other users hold; the user's own need no question. */
		async confirmDesktopUnlock(targets: any[]): Promise<boolean> {
			const vm = this as any;
			const others = targets.filter((i: any) => !i.lockInfo?.isLockOwner);
			if (others.length === 0) return true;
			const ownerOf = (item: any) => item.lockInfo?.lockOwnerDisplayName || item.lockInfo?.lockOwner || '';
			const answer = await vm.askDesktopQuestion({
				title: vm.t('webtop.unlock.title', undefined, 'Unlock'),
				icon: 'bi-unlock',
				tone: 'neutral',
				message: targets.length === 1
					? vm.t('webtop.unlock.confirmOne', { name: others[0].name, owner: ownerOf(others[0]) }, '"{name}" is locked by {owner}. Unlock it?')
					: vm.t('webtop.unlock.confirmMany', { count: targets.length }, 'Unlock {count} items? Other users have locked these:'),
				detail: targets.length === 1 ? undefined : others.map((i: any) => `${i.name} (${ownerOf(i)})`).join('\n'),
				buttons: [
					{ id: 'cancel', label: vm.t('common.cancel', undefined, 'Cancel'), primary: false, danger: false, disabled: false },
					{ id: 'unlock', label: vm.t('webtop.contextMenu.unlock', undefined, 'Unlock'), primary: true, danger: false, disabled: false },
				],
			});
			return answer === 'unlock';
		},
		onDesktopAreaContextMenu(event: MouseEvent) {
			const vm = this as any;
			const target = event.target as HTMLElement | null;
			if (target?.closest('.desktop-icon')) return;
			if (target?.closest('wt-window, .wt-window, wt-widget')) return;
			event.preventDefault();
			vm.desktopSelectedIds = [];
			vm.desktopLastSelectedIndex = -1;
			const items: any[] = [];
			if (vm.hasDesktopFolder) {
				items.push({ id: 'new-folder', label: vm.t('webtop.contextMenu.newFolder', undefined, 'New Folder'), icon: 'bi-folder-plus' });
				if (newFileTypesOf(window.Webtop.apps).length > 0) {
					items.push({ id: 'new-file', label: vm.t('webtop.contextMenu.newFile', undefined, 'New File'), icon: 'bi-file-earmark-plus' });
				}
				items.push({ type: 'separator', id: '', label: '' });
				if (vm._getDesktopClipboard().mode) {
					items.push(vm.desktopPasteMenuItem(), { type: 'separator', id: '', label: '' });
				}
			}
			items.push({ id: 'refresh', label: vm.t('webtop.contextMenu.refresh', undefined, 'Refresh'), icon: 'bi-arrow-clockwise' });
			if (vm.hasDesktopFolder) {
				const manual = vm.desktopLayoutMode === 'manual';
				items.push(
					{ type: 'separator', id: '', label: '' },
					{ id: 'arrange-auto', label: vm.t('webtop.contextMenu.autoArrangeIcons', undefined, 'Auto arrange icons'), icon: 'bi-grid-3x3-gap', selected: !manual },
					{ id: 'arrange-manual', label: vm.t('webtop.contextMenu.arrangeIconsManually', undefined, 'Arrange icons manually'), icon: 'bi-arrows-move', selected: manual },
				);
				if (manual) {
					items.push({ id: 'sort-icons-by-name', label: vm.t('webtop.contextMenu.sortIconsByName', undefined, 'Sort icons by name'), icon: 'bi-sort-alpha-down' });
				}
			}
			items.push(
				{ type: 'separator', id: '', label: '' },
				{ id: 'open-content-browser', label: vm.t('webtop.contextMenu.openInContentBrowser', undefined, 'Open in Content Browser'), icon: 'bi-folder2-open' },
			);
			if (widgetStore) {
				items.push(
					{ type: 'separator', id: '', label: '' },
					{ id: 'add-widget', label: vm.t('webtop.contextMenu.addWidget', undefined, 'Add Widget…'), icon: 'bi-grid-1x2' },
				);
			}
			const clickX = event.clientX;
			const clickY = event.clientY;
			vm.showContextMenu({
				x: clickX, y: clickY, items,
				onAction: (id: string) => {
					if (id === 'add-widget') {
						vm.openWidgetPicker(clickX, clickY);
						return;
					}
					vm.onDesktopContextAction(id, []);
				},
			});
		},
		async onDesktopContextAction(action: string, items: any[]) {
			const vm = this as any;
			if (DesktopIconMenu.isAction(action)) {
				await desktopIconMenu?.run(action, items, vm.desktopFolderPath);
				return;
			}
			switch (action) {
				case 'copy':
				case 'cut':
					vm.desktopClipboardSelected(action);
					return;
				case 'paste':
					await vm.desktopClipboardPaste();
					return;
				case 'refresh':
					document.dispatchEvent(new CustomEvent('webtop-desktop-reload'));
					return;
				case 'new-folder':
					vm.showDesktopNewFolderDialog();
					return;
				case 'new-file':
					vm.showDesktopNewFileDialog();
					return;
				case 'arrange-auto':
					document.dispatchEvent(new CustomEvent('webtop-desktop-layout-mode', { detail: { mode: 'auto' } }));
					return;
				case 'arrange-manual':
					document.dispatchEvent(new CustomEvent('webtop-desktop-layout-mode', { detail: { mode: 'manual' } }));
					return;
				case 'sort-icons-by-name':
					document.dispatchEvent(new CustomEvent('webtop-desktop-arrange'));
					return;
				case 'open-content-browser':
					vm.openAppWithOptions({ appId: CONTENT_BROWSER_APP_ID, options: { initialPath: vm.desktopFolderPath } });
					return;
				case 'open':
					if (items.length === 1) await vm.openDesktopItem(items[0]);
					return;
				case 'download':
					// As in the Content Browser: a single file is streamed as it
					// is; a folder or several items come as one ZIP, since a
					// browser takes only one of several downloads started at once.
					if (items.length === 1 && !items[0].isCollection && items[0].downloadURL) {
						vm._downloadDesktopFile(items[0].downloadURL, items[0].name);
					} else if (items.length > 0) {
						await vm.startDesktopZipDownload(items);
					}
					return;
				case 'rename':
					if (items.length === 1) vm.showDesktopRenameDialog(items[0]);
					return;
				case 'delete': {
					if (items.length === 0) return;
					vm.desktopDeleteDialog.items = items.slice();
					vm.desktopDeleteDialog.visible = true;
					return;
				}
				default:
					await vm.runDesktopFileAction(action, items);
			}
		},
		showDesktopRenameDialog(item: any) {
			const vm = this as any;
			vm.desktopRenameDialog.item = item;
			vm.desktopRenameDialog.newName = item.name;
			vm.desktopRenameDialog.errorMessage = '';
			vm.desktopRenameDialog.isLoading = false;
			vm.desktopRenameDialog.visible = true;
			vm.$nextTick(() => {
				const input = vm.$refs.desktopRenameInput as HTMLInputElement | undefined;
				if (!input) return;
				input.focus();
				// Select filename without extension for files; full name for folders.
				const lastDot = item.name.lastIndexOf('.');
				if (lastDot > 0 && !item.isCollection) {
					input.setSelectionRange(0, lastDot);
				} else {
					input.select();
				}
			});
		},
		closeDesktopRenameDialog() {
			const vm = this as any;
			vm.desktopRenameDialog.visible = false;
			vm.desktopRenameDialog.item = null;
			vm.desktopRenameDialog.newName = '';
			vm.desktopRenameDialog.errorMessage = '';
			vm.desktopRenameDialog.isLoading = false;
		},
		async submitDesktopRename() {
			const vm = this as any;
			const item = vm.desktopRenameDialog.item;
			if (!item) return;

			const newName = vm.desktopRenameDialog.newName.trim();
			if (!newName) {
				vm.desktopRenameDialog.errorMessage = 'Name cannot be empty';
				return;
			}
			if (newName === item.name) {
				vm.closeDesktopRenameDialog();
				return;
			}

			vm.desktopRenameDialog.isLoading = true;
			vm.desktopRenameDialog.errorMessage = '';
			try {
				await window.Webtop.api.content.renameNode(item.path, newName);
				vm.closeDesktopRenameDialog();
				// An icon keyed by its path gets a new id from the rename; tell
				// the icon layer so the icon keeps its cell in the manual layout.
				if (item.id === item.path) {
					const slash = item.path.lastIndexOf('/');
					const newPath = item.path.substring(0, slash + 1) + newName;
					document.dispatchEvent(new CustomEvent('webtop-desktop-rekey', { detail: { from: item.id, to: newPath } }));
				}
				document.dispatchEvent(new CustomEvent('webtop-desktop-reload'));
			} catch (err: any) {
				vm.desktopRenameDialog.errorMessage = err?.message || 'Failed to rename';
			} finally {
				vm.desktopRenameDialog.isLoading = false;
			}
		},
		onDesktopRenameKeydown(event: KeyboardEvent) {
			const vm = this as any;
			if (event.key === 'Enter') {
				event.preventDefault();
				vm.submitDesktopRename();
			} else if (event.key === 'Escape') {
				event.preventDefault();
				vm.closeDesktopRenameDialog();
			}
		},
		showDesktopNewFolderDialog() {
			const vm = this as any;
			vm.desktopNewFolderDialog.name = '';
			vm.desktopNewFolderDialog.errorMessage = '';
			vm.desktopNewFolderDialog.isLoading = false;
			vm.desktopNewFolderDialog.visible = true;
			vm.$nextTick(() => {
				(vm.$refs.desktopNewFolderInput as HTMLInputElement | undefined)?.focus();
			});
		},
		closeDesktopNewFolderDialog() {
			const vm = this as any;
			vm.desktopNewFolderDialog.visible = false;
			vm.desktopNewFolderDialog.name = '';
			vm.desktopNewFolderDialog.errorMessage = '';
			vm.desktopNewFolderDialog.isLoading = false;
		},
		async submitDesktopNewFolder() {
			const vm = this as any;
			const name = vm.desktopNewFolderDialog.name.trim();
			if (!name) {
				vm.desktopNewFolderDialog.errorMessage = vm.t('webtop.newFolder.nameEmpty', undefined, 'Folder name cannot be empty');
				return;
			}
			vm.desktopNewFolderDialog.isLoading = true;
			vm.desktopNewFolderDialog.errorMessage = '';
			try {
				await window.Webtop.api.content.createFolder(vm.desktopFolderPath, name);
				vm.closeDesktopNewFolderDialog();
				document.dispatchEvent(new CustomEvent('webtop-desktop-reload'));
			} catch (err: any) {
				vm.desktopNewFolderDialog.errorMessage = err?.message || vm.t('webtop.newFolder.failed', undefined, 'Failed to create folder');
			} finally {
				vm.desktopNewFolderDialog.isLoading = false;
			}
		},
		onDesktopNewFolderKeydown(event: KeyboardEvent) {
			const vm = this as any;
			if (event.key === 'Enter') {
				event.preventDefault();
				if (vm.desktopNewFolderDialog.name.trim() && !vm.desktopNewFolderNameExists) {
					vm.submitDesktopNewFolder();
				}
			} else if (event.key === 'Escape') {
				event.preventDefault();
				vm.closeDesktopNewFolderDialog();
			}
		},
		showDesktopNewFileDialog() {
			const vm = this as any;
			vm.desktopNewFileDialog.name = '';
			vm.desktopNewFileDialog.types = newFileTypesOf(window.Webtop.apps);
			vm.desktopNewFileDialog.fileType = vm.desktopNewFileDialog.types[0]?.id || '';
			vm.desktopNewFileDialog.errorMessage = '';
			vm.desktopNewFileDialog.isLoading = false;
			vm.desktopNewFileDialog.visible = true;
			vm.$nextTick(() => {
				(vm.$refs.desktopNewFileInput as HTMLInputElement | undefined)?.focus();
			});
		},
		closeDesktopNewFileDialog() {
			const vm = this as any;
			vm.desktopNewFileDialog.visible = false;
			vm.desktopNewFileDialog.name = '';
			vm.desktopNewFileDialog.errorMessage = '';
			vm.desktopNewFileDialog.isLoading = false;
		},
		desktopNewFileType(): NewFileType | undefined {
			const dialog = (this as any).desktopNewFileDialog;
			return dialog.types.find((o: NewFileType) => o.id === dialog.fileType);
		},
		// "Label (.ext)", the label from the bundle of the app that declares the type.
		desktopFileTypeLabel(o: NewFileType | undefined): string {
			if (!o) return '';
			return `${translate((this as any).localization, window.Webtop, newFileTitleKey(o), undefined, o.title, o.relPath)} (${o.extension})`;
		},
		// The type selector's list, opened under the trigger. The dialog sits
		// in the shell, so the shell's own menu serves as the dropdown.
		openDesktopNewFileTypeMenu(event: MouseEvent) {
			const vm = this as any;
			if (vm.desktopNewFileDialog.isLoading) return;
			const trigger = event.currentTarget as HTMLElement | null;
			if (!trigger) return;
			const rect = trigger.getBoundingClientRect();
			vm.showContextMenu({
				x: rect.left,
				y: rect.bottom + 4,
				items: vm.desktopNewFileDialog.types.map((o: NewFileType) => ({
					id: o.id,
					label: vm.desktopFileTypeLabel(o),
					selected: o.id === vm.desktopNewFileDialog.fileType,
				})),
				overDialog: true,
				onAction: (id: string) => {
					vm.desktopNewFileDialog.fileType = id;
					(vm.$refs.desktopNewFileInput as HTMLInputElement | undefined)?.focus();
				},
			});
		},
		async submitDesktopNewFile() {
			const vm = this as any;
			const entered = vm.desktopNewFileDialog.name.trim();
			if (!entered) {
				vm.desktopNewFileDialog.errorMessage = vm.t('webtop.newFile.nameEmpty', undefined, 'File name cannot be empty');
				return;
			}
			const fileType = vm.desktopNewFileType();
			if (!fileType) return;
			const name = withExtension(entered, fileType);
			vm.desktopNewFileDialog.isLoading = true;
			vm.desktopNewFileDialog.errorMessage = '';
			try {
				const folder = vm.desktopFolderPath;
				// The app that declares the type makes the content.
				const content = await newFileContent(fileType, { name, folder }, {
					rootUrl: new URL('./', document.baseURI).href,
					api: window.Webtop.api,
					userId: window.Webtop.currentUser?.id || null,
					locale: vm.localization.locale || null,
				});
				const created = await window.Webtop.api.content.createFile(folder, name, fileType.mimeType, content);
				void window.Webtop.api.history.recordSaved({ location: created?.path, name, mimeType: fileType.mimeType });
				vm.closeDesktopNewFileDialog();
				document.dispatchEvent(new CustomEvent('webtop-desktop-reload'));
			} catch (err: any) {
				vm.desktopNewFileDialog.errorMessage = err?.message || vm.t('webtop.newFile.failed', undefined, 'Failed to create file');
			} finally {
				vm.desktopNewFileDialog.isLoading = false;
			}
		},
		onDesktopNewFileKeydown(event: KeyboardEvent) {
			const vm = this as any;
			if (event.key === 'Enter') {
				event.preventDefault();
				if (vm.desktopNewFileDialog.name.trim() && !vm.desktopNewFileNameExists) {
					vm.submitDesktopNewFile();
				}
			} else if (event.key === 'Escape') {
				event.preventDefault();
				vm.closeDesktopNewFileDialog();
			}
		},
		closeDesktopDeleteDialog() {
			const vm = this as any;
			vm.desktopDeleteDialog.visible = false;
			vm.desktopDeleteDialog.items = [];
		},
		async submitDesktopDelete() {
			const vm = this as any;
			const items: any[] = vm.desktopDeleteDialog.items.slice();
			vm.desktopDeleteDialog.visible = false;
			vm.desktopDeleteDialog.items = [];
			if (items.length === 0) return;

			const contentService = window.Webtop.api.content;
			const eventHub = window.Webtop.api.eventHub;

			try {
				const result = await deleteContentItems(
					contentService,
					eventHub,
					items.map((it: any) => ({
						path: it.path,
						isCollection: it.isCollection,
						hasChildren: it.hasChildren,
					})),
					{
						onStart: (handle: DeleteJobHandle) => {
							vm.desktopDeleteMonitor = {
								jobId: handle.jobId,
								handle,
								itemsTotal: items.length,
								itemsProcessed: 0,
								itemsDeleted: 0,
								currentPath: '',
								status: 'init' as JobStatus,
								errorMessage: '',
								isFinished: false,
								isAborting: false,
							};
						},
						onProgress: (progress: DeleteJobProgress) => {
							vm.handleDesktopDeleteProgress(progress);
						},
					},
				);

				if (result.sync) {
					vm.desktopSelectedIds = [];
					document.dispatchEvent(new CustomEvent('webtop-desktop-reload'));
				}
			} catch (err: any) {
				const msg = err?.message || String(err) || vm.t('webtop.delete.failed', undefined, 'Failed to delete');
				if (vm.desktopDeleteMonitor) {
					vm.desktopDeleteMonitor.errorMessage = msg;
					vm.desktopDeleteMonitor.isFinished = true;
				} else {
					vm.desktopAlert = { visible: true, title: vm.t('webtop.delete.failedTitle', undefined, 'Delete failed'), message: msg };
				}
			}
		},
		handleDesktopDeleteProgress(progress: DeleteJobProgress) {
			const vm = this as any;
			const m = vm.desktopDeleteMonitor;
			if (!m || m.jobId !== progress.jobId) return;
			m.status = progress.status;
			m.itemsTotal = progress.itemsTotal;
			m.itemsProcessed = progress.itemsProcessed;
			m.itemsDeleted = progress.itemsDeleted;
			if (progress.currentPath) m.currentPath = progress.currentPath;
			if (progress.errorMessage) m.errorMessage = progress.errorMessage;
			if (progress.status === 'aborting') m.isAborting = true;

			if (progress.status === 'completed' || progress.status === 'aborted' || progress.status === 'failed') {
				m.isFinished = true;
				m.isAborting = false;
				// Refresh desktop icons so deleted items disappear.
				document.dispatchEvent(new CustomEvent('webtop-desktop-reload'));
				// Auto-close on success/abort. Failures stay open so the user
				// can read errorMessage.
				if (progress.status !== 'failed') {
					const closingJobId = m.jobId;
					setTimeout(() => {
						if (vm.desktopDeleteMonitor && vm.desktopDeleteMonitor.jobId === closingJobId) {
							vm.closeDesktopDeleteMonitor();
						}
					}, 1500);
				}
			}
		},
		requestDesktopDeleteAbort() {
			const vm = this as any;
			const m = vm.desktopDeleteMonitor;
			if (!m || m.isFinished || m.isAborting) return;
			m.isAborting = true;
			m.handle.abort();
		},
		closeDesktopDeleteMonitor() {
			const vm = this as any;
			if (vm.desktopDeleteMonitor) {
				try { vm.desktopDeleteMonitor.handle.release(); } catch { /* noop */ }
			}
			vm.desktopDeleteMonitor = null;
			vm.desktopSelectedIds = [];
		},
		async startDesktopZipDownload(items: any[]) {
			const vm = this as any;
			if (vm.desktopArchiveMonitor) return;
			const filename = zipFilenameFor(items[0]);
			try {
				await downloadContentAsZip(
					window.Webtop.api.content,
					window.Webtop.api.eventHub,
					items.map((it: any) => ({ path: it.path })),
					filename,
					{
						includeMetadata: false,
						basePath: vm.desktopFolderPath,
						onStart: (handle: ArchiveJobHandle) => {
							vm.desktopArchiveMonitor = {
								jobId: handle.jobId,
								handle,
								filename,
								itemsTotal: items.length,
								itemsProcessed: 0,
								itemsArchived: 0,
								currentFile: '',
								status: 'init' as JobStatus,
								errorMessage: '',
								isFinished: false,
								isAborting: false,
							};
						},
						onProgress: (progress: ArchiveJobProgress) => {
							vm.handleDesktopArchiveProgress(progress);
						},
					},
				);
			} catch (err: any) {
				const msg = err?.message || vm.t('webtop.download.failed', undefined, 'Failed to create archive');
				if (vm.desktopArchiveMonitor) {
					vm.desktopArchiveMonitor.status = 'failed';
					vm.desktopArchiveMonitor.errorMessage = msg;
					vm.desktopArchiveMonitor.isFinished = true;
				} else {
					vm.desktopAlert = { visible: true, title: vm.t('webtop.download.failedTitle', undefined, 'Download failed'), message: msg };
				}
			}
		},
		handleDesktopArchiveProgress(progress: ArchiveJobProgress) {
			const vm = this as any;
			const m = vm.desktopArchiveMonitor;
			// A late answer to the start of the job must not reopen a finished one.
			if (!m || m.jobId !== progress.jobId || m.isFinished) return;
			m.status = progress.status;
			m.itemsTotal = progress.itemsTotal;
			m.itemsProcessed = progress.itemsProcessed;
			m.itemsArchived = progress.itemsArchived;
			if (progress.currentPath) m.currentFile = progress.currentPath.slice(progress.currentPath.lastIndexOf('/') + 1);
			if (progress.errorMessage) m.errorMessage = progress.errorMessage;
			if (progress.status === 'aborting') m.isAborting = true;

			if (progress.status === 'completed' || progress.status === 'aborted' || progress.status === 'failed') {
				m.isFinished = true;
				m.isAborting = false;
				if (progress.status === 'completed' && progress.downloadUrl) {
					vm._downloadDesktopFile(progress.downloadUrl, m.filename);
				}
				// Auto-close on success/abort. Failures stay open so the user
				// can read errorMessage.
				if (progress.status !== 'failed') {
					const closingJobId = m.jobId;
					setTimeout(() => {
						if (vm.desktopArchiveMonitor && vm.desktopArchiveMonitor.jobId === closingJobId) {
							vm.closeDesktopArchiveMonitor();
						}
					}, 1500);
				}
			}
		},
		requestDesktopArchiveAbort() {
			const vm = this as any;
			const m = vm.desktopArchiveMonitor;
			if (!m || m.isFinished || m.isAborting) return;
			m.isAborting = true;
			m.handle.abort();
		},
		closeDesktopArchiveMonitor() {
			const vm = this as any;
			if (vm.desktopArchiveMonitor) {
				try { vm.desktopArchiveMonitor.handle.release(); } catch { /* noop */ }
			}
			vm.desktopArchiveMonitor = null;
		},
		_downloadDesktopFile(url: string, filename: string) {
			const a = document.createElement('a');
			a.href = url;
			a.download = filename;
			document.body.appendChild(a);
			a.click();
			document.body.removeChild(a);
		},
		// =====================================================================
		// Desktop widgets (components/wt-widget.ts, services/widget-store.ts)
		// =====================================================================
		measureDesktop() {
			const vm = this as any;
			const area = vm.$refs.desktopArea as HTMLElement | undefined;
			if (!area) return;
			const width = area.clientWidth;
			const height = area.clientHeight;
			if (vm.desktopSize.width !== width || vm.desktopSize.height !== height) {
				vm.desktopSize = { width, height };
			}
		},
		async loadWidgets() {
			const vm = this as any;
			const user = window.Webtop.currentUser;
			if (!user?.id || user.isAnonymous) return;
			// The store is handed out only once the saved list is in: a widget
			// added while it loads would be dropped by the reconcile below, so
			// until then addWidget answers null, as before sign-in.
			const store = new WidgetStore(window.Webtop.api, user.id);
			const list = await store.load();
			widgetStore = store;
			vm.reconcileWidgets(list);
		},
		/**
		 * Bring the shown placements in line with a stored list. In place:
		 * rows that stay are updated, not replaced, so their iframes keep
		 * running (see the note on widgetPlacements).
		 */
		reconcileWidgets(list: WidgetPlacement[]) {
			const vm = this as any;
			const incoming = new Map(list.map((p) => [p.id, p]));
			for (let i = vm.widgetPlacements.length - 1; i >= 0; i--) {
				if (!incoming.has(vm.widgetPlacements[i].id)) {
					vm.widgetPlacements.splice(i, 1);
				}
			}
			const z = { ...vm.widgetZ };
			for (const p of list) {
				const current = vm.widgetPlacements.find((c: WidgetPlacement) => c.id === p.id);
				if (!current) {
					vm.widgetPlacements.push({ ...p });
					z[p.id] = ++widgetZSeed;
					continue;
				}
				const layerChanged = current.layer !== p.layer;
				for (const key of ['layer', 'anchor', 'dx', 'dy', 'width', 'height', 'arrange'] as const) {
					if (current[key] !== p[key]) (current as any)[key] = p[key];
				}
				if (JSON.stringify(current.cell ?? null) !== JSON.stringify(p.cell ?? null)) {
					current.cell = p.cell ? { ...p.cell } : null;
				}
				if (layerChanged) vm.applyWidgetLayer(p.id, p.layer);
			}
			for (const id of Object.keys(z)) {
				if (!incoming.has(id)) delete z[id];
			}
			vm.widgetZ = z;
			if (vm.revealedWidgetID && !incoming.has(vm.revealedWidgetID)) vm.revealedWidgetID = null;
			vm.notifyWidgetsChanged();
		},
		/**
		 * Placements changed in another tab or browser. While this one has a
		 * save waiting or on its way the change may already be stale, so the
		 * stored list is read again once this one's writes are done.
		 */
		onWidgetsChanged(data: Record<string, unknown>) {
			const vm = this as any;
			if (!widgetStore || widgetStore.isOwnWrite(data.widgetPlacements)) return;
			if (widgetStore.busy) {
				vm.scheduleWidgetResync();
				return;
			}
			vm.reconcileWidgets(parsePlacements(data.widgetPlacements));
		},
		scheduleWidgetResync() {
			const vm = this as any;
			if (widgetResyncTimer) return;
			widgetResyncTimer = setTimeout(async () => {
				widgetResyncTimer = null;
				if (!widgetStore) return;
				if (widgetStore.busy) {
					vm.scheduleWidgetResync();
					return;
				}
				const list = await widgetStore.load();
				// Changed again meanwhile: this one's save is the newer word.
				if (widgetStore.busy) return;
				vm.reconcileWidgets(list);
			}, WIDGET_RESYNC_MS);
		},
		saveWidgets() {
			widgetStore?.save((this as any).widgetPlacements);
			(this as any).notifyWidgetsChanged();
		},
		/** Tell apps that placements changed (ApplicationInstance.onWidgetsChanged). */
		notifyWidgetsChanged() {
			document.dispatchEvent(new CustomEvent('widget-placements-changed'));
		},
		revealWidget(appId: string, id: string) {
			const vm = this as any;
			const placement = vm.widgetPlacements.find((p: WidgetPlacement) => p.id === id);
			if (!placement || placement.appId !== appId) return;
			vm.setWidgetVisible(appId, id, true);
			vm.revealedWidgetID = id;
			vm.highlightWidget(id);
		},
		/** Hide a placement while the window of its app is open, or show it again. */
		setWidgetVisible(appId: string, id: string, visible: boolean, windowId?: string) {
			const vm = this as any;
			if (visible) {
				if (!vm.hiddenWidgets[id]) return;
				const next = { ...vm.hiddenWidgets };
				delete next[id];
				vm.hiddenWidgets = next;
				return;
			}
			const placement = vm.widgetPlacements.find((p: WidgetPlacement) => p.id === id);
			if (!placement || placement.appId !== appId) return;
			if (!vm.appInstances.some((i: ApplicationInstance) => i.id === windowId)) return;
			vm.hiddenWidgets = { ...vm.hiddenWidgets, [id]: windowId };
		},
		/** The window is gone: what was hidden for it shows again. */
		showWidgetsHiddenFor(windowId: string) {
			const vm = this as any;
			const kept = Object.entries(vm.hiddenWidgets).filter(([, w]) => w !== windowId);
			if (kept.length !== Object.keys(vm.hiddenWidgets).length) vm.hiddenWidgets = Object.fromEntries(kept);
		},
		/**
		 * Place a widget. `at` is a point in #desktop-area coordinates (the
		 * right-click of "Add Widget"); without it the widget goes to the
		 * top-right corner, stepping down past placements already there.
		 * `arrange` (else the widget's declaration) puts it on the grid: at
		 * the free cells nearest that place, clear of the icons when there is
		 * room, else moving them aside.
		 */
		async addWidget(appId: string, widgetId: string, options?: { layer?: WidgetLayer; arrange?: WidgetArrange; at?: { x: number; y: number } | null }): Promise<string | null> {
			const vm = this as any;
			const app: Application | undefined = (window.Webtop.apps || []).find((a: Application) => a.id === appId);
			const def = app?.widgets.find((w) => w.identifier === widgetId);
			if (!app || !def || !widgetStore) return null;
			if (!def.multiple) {
				const existing = vm.widgetPlacements.find((p: WidgetPlacement) => p.appId === appId && p.widget === widgetId);
				if (existing) {
					vm.setWidgetVisible(appId, existing.id, true);
					vm.highlightWidget(existing.id);
					return existing.id;
				}
			}
			if (vm.widgetPlacements.length >= MAX_WIDGET_PLACEMENTS) {
				vm.showWidgetLimitAlert();
				return null;
			}
			vm.measureDesktop();
			const areaW = vm.desktopSize.width;
			const areaH = vm.desktopSize.height;
			const arrange: WidgetArrange = options?.arrange === 'cell' || options?.arrange === 'free' ? options.arrange : def.arrange;
			const rem = remPixels();
			const grid = gridFor(areaW, areaH, rem);
			// On the grid: the declared size in cells, cut to the grid.
			let cellSize: { cols: number; rows: number } | null = null;
			if (arrange === 'cell' && grid.measured) {
				const range = widgetCellRange(def, rem);
				cellSize = { cols: Math.min(range.width, grid.cols), rows: Math.min(range.height, grid.rows) };
			}
			const box = cellSize ? cellAreaRect({ col: 0, row: 0, ...cellSize }, rem) : null;
			const width = Math.min(box ? box.width : def.width, areaW);
			const height = Math.min(box ? box.height : def.height, areaH);
			const rect: WidgetRect = options?.at
				? {
					x: Math.max(0, Math.min(options.at.x, areaW - width)),
					y: Math.max(0, Math.min(options.at.y, areaH - height)),
					width,
					height,
				}
				: vm.defaultWidgetRect(width, height);
			const placement: WidgetPlacement = {
				id: crypto.randomUUID(),
				appId,
				widget: widgetId,
				layer: options?.layer === 'pinned' || options?.layer === 'desktop' ? options.layer : def.layer,
				...anchorRect(rect, areaW, areaH),
				width,
				height,
				arrange: 'free',
			};
			let area: CellArea | null = null;
			if (cellSize) {
				const wanted = options?.at ? vm.cellUnder(options.at.x, options.at.y) : vm.cellNear(rect.x, rect.y);
				const blocked = new Set<string>(vm.widgetCellLayout.blocked);
				const clear = new Set<string>([...blocked, ...vm.desktopIconCells()]);
				area = nearestFreeArea(wanted, cellSize.cols, cellSize.rows, clear, grid)
					|| nearestFreeArea(wanted, cellSize.cols, cellSize.rows, blocked, grid)
					|| clampArea({ ...wanted, ...cellSize }, grid);
				Object.assign(placement, cellPlacementFields(area, grid, areaW, areaH, rem));
			}
			vm.widgetPlacements.push(placement);
			vm.widgetZ = { ...vm.widgetZ, [placement.id]: ++widgetZSeed };
			if (area) vm.evictIconsFrom(area);
			vm.saveWidgets();
			return placement.id;
		},
		// ---- Widgets on the grid ----------------------------------------
		/** The cell whose top-left corner is nearest to a point (#desktop-area pixels). */
		cellNear(x: number, y: number): { col: number; row: number } {
			const g = DESKTOP_GRID;
			const rem = remPixels();
			return {
				col: Math.max(0, Math.round((x / rem - g.padding) / g.cellWidth)),
				row: Math.max(0, Math.round((y / rem - g.padding) / g.cellHeight)),
			};
		},
		/** The cell a point lies in. */
		cellUnder(x: number, y: number): { col: number; row: number } {
			const g = DESKTOP_GRID;
			const rem = remPixels();
			return {
				col: Math.max(0, Math.floor((x / rem - g.padding) / g.cellWidth)),
				row: Math.max(0, Math.floor((y / rem - g.padding) / g.cellHeight)),
			};
		},
		/** The cells the desktop icons are shown in now (wt-desktop-icons answers). */
		desktopIconCells(): string[] {
			const detail = { cells: [] as string[] };
			document.dispatchEvent(new CustomEvent('webtop-desktop-icon-cells', { detail }));
			return detail.cells;
		},
		/** The cells the other widgets on the grid are shown in. */
		cellsTakenByOthers(id: string): Set<string> {
			const vm = this as any;
			const areas: Record<string, CellArea> = vm.widgetCellLayout.areas;
			const taken = new Set<string>();
			for (const other of Object.keys(areas)) {
				if (other !== id) for (const k of areaCells(areas[other])) taken.add(k);
			}
			return taken;
		},
		/**
		 * The cells a widget on the grid lands in for a rectangle it was moved
		 * or resized to. A move goes to the free place nearest the
		 * rectangle's top-left; a resize keeps the top-left cell and takes the
		 * largest size, up to the rectangle's, within the widget's range and
		 * the grid that covers no other widget. Null when the placement is not
		 * on the grid (or the desktop has no size).
		 */
		cellTargetFor(id: string, rect: WidgetRect, gesture: 'move' | 'resize'): CellArea | null {
			const vm = this as any;
			const placement = vm.widgetPlacements.find((p: WidgetPlacement) => p.id === id);
			if (!placement || placement.arrange !== 'cell' || !rect) return null;
			const grid: DesktopGrid = vm.desktopGrid;
			const current: CellArea | undefined = vm.widgetCellLayout.areas[id];
			if (!grid.measured || !current) return null;
			const taken = vm.cellsTakenByOthers(id);
			if (gesture === 'resize') {
				const rem = remPixels();
				const def = vm.widgetDefinition(placement);
				const range = def ? widgetCellRange(def, rem) : widgetCellRange({ width: rect.width, height: rect.height, cells: null }, rem);
				const want = clampCells(cellsForPixels(rect.width, rem), cellsForPixels(rect.height, rem), range);
				let best: CellArea | null = null;
				for (let cols = Math.min(want.cols, grid.cols - current.col); cols >= range.minWidth; cols--) {
					for (let rows = Math.min(want.rows, grid.rows - current.row); rows >= range.minHeight; rows--) {
						const a = { col: current.col, row: current.row, cols, rows };
						if (best && cols * rows <= best.cols * best.rows) continue;
						if (areaFree(a, taken)) best = a;
					}
				}
				return best || current;
			}
			const wanted = vm.cellNear(rect.x, rect.y);
			return nearestFreeArea(wanted, current.cols, current.rows, taken, grid) || current;
		},
		widgetDefinition(placement: WidgetPlacement): AppWidget | undefined {
			const app = (window.Webtop.apps || []).find((a: Application) => a.id === placement.appId);
			return app?.widgets.find((w: AppWidget) => w.identifier === placement.widget);
		},
		onWidgetCellPreview(id: string, rect: WidgetRect, gesture: 'move' | 'resize') {
			const vm = this as any;
			const area = vm.cellTargetFor(id, rect, gesture === 'resize' ? 'resize' : 'move');
			vm.widgetCellTarget = area ? { id, rect: cellAreaRect(area, remPixels()) } : null;
		},
		/** Put a placement at cells, as the user's choice: icons there move aside. */
		putWidgetInCells(placement: WidgetPlacement, area: CellArea) {
			const vm = this as any;
			const grid: DesktopGrid = vm.desktopGrid;
			Object.assign(placement, cellPlacementFields(area, grid, vm.desktopSize.width, vm.desktopSize.height, remPixels()));
			vm.evictIconsFrom(area);
		},
		/**
		 * Ask the desktop icons stored in these cells to move to free ones
		 * (wt-desktop-icons). `blocked` is every cell the widgets on the grid
		 * use, this area's included.
		 */
		evictIconsFrom(area: CellArea) {
			const vm = this as any;
			const cells = areaCells(area);
			const blocked = new Set<string>(resolveCellPlacements(vm.visibleWidgetPlacements, vm.desktopGrid).blocked);
			for (const k of cells) blocked.add(k);
			document.dispatchEvent(new CustomEvent('webtop-desktop-evict', { detail: { cells, blocked: [...blocked] } }));
		},
		/**
		 * Switch a placement between the grid and free placing, without moving
		 * it: to the grid it goes to the free cells nearest its box, at the
		 * size its box rounds to (within the widget's range); to free it keeps
		 * the box of the cells it is shown in.
		 */
		setWidgetArrange(id: string, arrange: WidgetArrange) {
			const vm = this as any;
			const placement = vm.widgetPlacements.find((p: WidgetPlacement) => p.id === id);
			if (!placement || placement.arrange === arrange) return;
			const areaW = vm.desktopSize.width;
			const areaH = vm.desktopSize.height;
			if (arrange === 'free') {
				const box: WidgetRect = vm.widgetCellRects[id] || placementRect(placement, areaW, areaH);
				const rect = { x: Math.round(box.x), y: Math.round(box.y), width: Math.round(box.width), height: Math.round(box.height) };
				Object.assign(placement, anchorRect(rect, areaW, areaH), { width: rect.width, height: rect.height, arrange: 'free', cell: null });
			} else {
				const grid: DesktopGrid = vm.desktopGrid;
				if (!grid.measured) return;
				const rem = remPixels();
				const box = placementRect(placement, areaW, areaH);
				const def = vm.widgetDefinition(placement);
				const range = def ? widgetCellRange(def, rem) : widgetCellRange({ width: box.width, height: box.height, cells: null }, rem);
				const size = clampCells(cellsForPixels(box.width, rem), cellsForPixels(box.height, rem), range);
				size.cols = Math.min(size.cols, grid.cols);
				size.rows = Math.min(size.rows, grid.rows);
				const wanted = vm.cellNear(box.x, box.y);
				const area = nearestFreeArea(wanted, size.cols, size.rows, vm.cellsTakenByOthers(id), grid)
					|| clampArea({ ...wanted, ...size }, grid);
				vm.putWidgetInCells(placement, area);
			}
			vm.raiseWidget(id);
			vm.saveWidgets();
		},
		defaultWidgetRect(width: number, height: number): WidgetRect {
			const vm = this as any;
			const MARGIN_X = 24, MARGIN_Y = 16, STEP = 24;
			const areaW = vm.desktopSize.width;
			const areaH = vm.desktopSize.height;
			const taken = new Set(vm.widgetPlacements.map((p: WidgetPlacement) => {
				const r = placementRect(p, areaW, areaH);
				return `${r.x},${r.y}`;
			}));
			const x = Math.max(0, areaW - width - MARGIN_X);
			let y = MARGIN_Y;
			while (taken.has(`${x},${y}`) && y + STEP + height <= areaH) {
				y += STEP;
			}
			return { x, y, width, height };
		},
		onWidgetMoved(id: string, rect: WidgetRect, gesture?: 'move' | 'resize') {
			const vm = this as any;
			vm.widgetCellTarget = null;
			const placement = vm.widgetPlacements.find((p: WidgetPlacement) => p.id === id);
			if (!placement || !rect) return;
			if (placement.arrange === 'cell') {
				const area = vm.cellTargetFor(id, rect, gesture === 'resize' ? 'resize' : 'move');
				if (area) {
					vm.putWidgetInCells(placement, area);
					vm.saveWidgets();
					return;
				}
			}
			const { anchor, dx, dy } = anchorRect(rect, vm.desktopSize.width, vm.desktopSize.height);
			placement.anchor = anchor;
			placement.dx = dx;
			placement.dy = dy;
			placement.width = rect.width;
			placement.height = rect.height;
			vm.saveWidgets();
		},
		raiseWidget(id: string) {
			const vm = this as any;
			if (!id || vm.widgetZ[id] === widgetZSeed) return;
			vm.widgetZ = { ...vm.widgetZ, [id]: ++widgetZSeed };
		},
		highlightWidget(id: string) {
			const vm = this as any;
			vm.raiseWidget(id);
			vm.highlightedWidgetID = id;
			if (widgetHighlightTimer) clearTimeout(widgetHighlightTimer);
			widgetHighlightTimer = setTimeout(() => {
				widgetHighlightTimer = null;
				vm.highlightedWidgetID = null;
			}, WIDGET_HIGHLIGHT_MS);
		},
		/** Ask the placement's widget first (its beforeRemove callback); wt-widget answers with widget-removed. */
		requestRemoveWidget(id: string) {
			document.dispatchEvent(new CustomEvent('widget-remove-request', { detail: { id } }));
		},
		removeWidgetPlacement(id: string) {
			const vm = this as any;
			const index = vm.widgetPlacements.findIndex((p: WidgetPlacement) => p.id === id);
			if (index === -1) return;
			vm.widgetPlacements.splice(index, 1);
			const z = { ...vm.widgetZ };
			delete z[id];
			vm.widgetZ = z;
			if (vm.revealedWidgetID === id) vm.revealedWidgetID = null;
			vm.saveWidgets();
		},
		setWidgetLayer(id: string, layer: WidgetLayer) {
			const vm = this as any;
			const placement = vm.widgetPlacements.find((p: WidgetPlacement) => p.id === id);
			if (!placement || placement.layer === layer) return;
			placement.layer = layer;
			vm.raiseWidget(id);
			vm.applyWidgetLayer(id, layer);
			vm.saveWidgets();
		},
		applyWidgetLayer(id: string, layer: WidgetLayer) {
			document.dispatchEvent(new CustomEvent('widget-layer-applied', { detail: { id, layer } }));
		},
		showWidgetMenu(id: string, x: number, y: number) {
			const vm = this as any;
			const placement = vm.widgetPlacements.find((p: WidgetPlacement) => p.id === id);
			if (!placement) return;
			const pinned = placement.layer === 'pinned';
			// An app of widgets alone (no index.html) has no window to open.
			const app = (window.Webtop.apps || []).find((a: Application) => a.id === placement.appId);
			const items: any[] = [
				pinned
					? { id: 'unpin', label: vm.t('webtop.widget.unpin', undefined, 'Put on Desktop'), icon: 'bi-pin' }
					: { id: 'pin', label: vm.t('webtop.widget.pin', undefined, 'Keep on Top'), icon: 'bi-pin-angle' },
				placement.arrange === 'cell'
					? { id: 'arrange-free', label: vm.t('webtop.widget.arrangeFree', undefined, 'Place Freely'), icon: 'bi-arrows-move' }
					: { id: 'arrange-cell', label: vm.t('webtop.widget.arrangeCell', undefined, 'Snap to Grid'), icon: 'bi-grid-3x3' },
				...(app?.hasWindow ? [{ id: 'open-app', label: vm.t('webtop.widget.openApp', undefined, 'Open App'), icon: 'bi-box-arrow-up-right' }] : []),
				{ type: 'separator', id: '', label: '' },
				{ id: 'remove', label: vm.t('webtop.widget.remove', undefined, 'Remove from Desktop'), icon: 'bi-x-lg', danger: true },
			];
			vm.showContextMenu({
				x, y, items,
				onAction: (action: string) => {
					switch (action) {
						case 'pin': vm.setWidgetLayer(id, 'pinned'); break;
						case 'unpin': vm.setWidgetLayer(id, 'desktop'); break;
						case 'arrange-cell': vm.setWidgetArrange(id, 'cell'); break;
						case 'arrange-free': vm.setWidgetArrange(id, 'free'); break;
						case 'open-app': vm.openAppWithOptions({ appId: placement.appId }); break;
						case 'remove': vm.requestRemoveWidget(id); break;
					}
				},
			});
		},
		openWidgetPicker(clientX: number, clientY: number) {
			const vm = this as any;
			if (vm.widgetPlacements.length >= MAX_WIDGET_PLACEMENTS) {
				vm.showWidgetLimitAlert();
				return;
			}
			const area = vm.$refs.desktopArea as HTMLElement | undefined;
			const r = area?.getBoundingClientRect();
			const entries: { key: string; app: Application; widget: AppWidget; placed: boolean }[] = [];
			for (const app of (window.Webtop.apps || []) as Application[]) {
				for (const widget of app.widgets) {
					entries.push({
						key: `${app.id}/${widget.identifier}`,
						app: vm.$markRaw(app),
						widget,
						placed: !widget.multiple && vm.widgetPlacements.some((p: WidgetPlacement) => p.appId === app.id && p.widget === widget.identifier),
					});
				}
			}
			vm.widgetPicker = {
				visible: true,
				at: r ? { x: clientX - r.left, y: clientY - r.top } : null,
				entries,
			};
		},
		closeWidgetPicker() {
			const vm = this as any;
			vm.widgetPicker = { visible: false, at: null, entries: [] };
		},
		pickWidget(entry: { app: Application; widget: AppWidget; placed: boolean }) {
			const vm = this as any;
			if (entry.placed) return;
			const at = vm.widgetPicker.at;
			vm.closeWidgetPicker();
			vm.addWidget(entry.app.id, entry.widget.identifier, { at });
		},
		widgetTitle(app: Application, widget: AppWidget): string {
			const vm = this as any;
			const literal = widget.title || app.title || widget.identifier;
			return translate(vm.localization, window.Webtop,
				`app.${app.relPath}.widget.${widget.identifier}.title`, undefined, literal, app.relPath);
		},
		showWidgetLimitAlert() {
			const vm = this as any;
			vm.desktopAlert.title = vm.t('webtop.widget.limit.title');
			vm.desktopAlert.message = vm.t('webtop.widget.limit.message', { max: MAX_WIDGET_PLACEMENTS });
			vm.desktopAlert.visible = true;
		},
		showMissingDesktopAlert() {
			const vm = this as any;
			vm.desktopAlert = {
				visible: true,
				title: vm.t('webtop.alert.missingDesktop.title', undefined, 'Desktop folder not available'),
				message: vm.t('webtop.alert.missingDesktop.message', undefined, 'Your Desktop folder is not set up. Please ask your administrator to provision it, then sign out and sign in again.'),
			};
		},
		closeDesktopAlert() {
			const vm = this as any;
			vm.desktopAlert = { ...vm.desktopAlert, visible: false };
		},
		// Shows the sign-in overlay while the shell waits for the user to sign
		// in again, and checks the sign-in when it may have changed: the popup
		// (or another tab) reports a sign-in, or the user comes back to the
		// window, e.g. after the computer slept past the token's lifetime.
		watchSignIn() {
			const vm = this as any;
			document.addEventListener('webtop-auth-required', () => {
				vm.reauth = { visible: true, blocked: false };
			});
			document.addEventListener('webtop-auth-restored', () => {
				vm.reauth = { visible: false, blocked: false };
			});
			try {
				const channel = new BroadcastChannel(SIGN_IN_CHANNEL);
				channel.onmessage = () => { void window.Webtop.checkSignIn(); };
			} catch {
				// No BroadcastChannel: the checks below still notice the sign-in.
			}
			let lastCheck = Date.now();
			const check = () => {
				if (document.visibilityState !== 'visible') return;
				const gap = window.Webtop.reauthPending ? 2000 : 60000;
				if (Date.now() - lastCheck < gap) return;
				lastCheck = Date.now();
				void window.Webtop.checkSignIn();
			};
			document.addEventListener('visibilitychange', check);
			window.addEventListener('focus', check);
			if (window.Webtop.reauthPending) {
				vm.reauth = { visible: true, blocked: false };
			}
		},
		// Opens the sign-in in a popup, so the desktop and its open apps stay.
		// The popup ends on signed-in.html, which reports on SIGN_IN_CHANNEL.
		signInAgain() {
			const vm = this as any;
			// Beside index.gsp, at the URL the desktop itself is served from.
			const done = new URL('./signed-in.html', window.location.href).href;
			const popup = window.open('/bin/auth.cgi/saml2/login?RelayState=' + encodeURIComponent(done),
				'webtop-sign-in', 'popup=yes,width=560,height=720');
			if (!popup) {
				vm.reauth = { visible: true, blocked: true };
				return;
			}
			vm.reauth = { visible: true, blocked: false };
			const watch = setInterval(() => {
				if (popup.closed) {
					clearInterval(watch);
					void window.Webtop.checkSignIn();
				}
			}, 500);
		},
	},
};

/** Where signed-in.html reports that a sign-in has completed. */
const SIGN_IN_CHANNEL = 'webtop-auth';

export class Webtop implements WebtopContext {
	#api: WebtopAPI;
	#util: WebtopUtil;
	#urlInfo: UrlInfo;
	#rootPath: string;
	#resourcePaths: Record<string, string>; // リソースID -> リソースパス（相対パス）
	#currentUser: User;
	#apps: Application[];
	#metadataDefinitions: MetadataDefinitionCache | null = null;
	#i18n: I18nService | null = null;
	#reauth: { promise: Promise<boolean>; resolve: (ok: boolean) => void } | null = null;

	constructor() {
		// webtop.js は webtop ルートに配置されるため、自身の配信位置からルートを導出する
		this.#urlInfo = UrlUtils.getUrlInfo(new URL('./', import.meta.url));
		this.#rootPath = this.#urlInfo.webtopRootPath;
		this.#resourcePaths = {
			// アセットを廃止
			// 'asset:logo:light': 'assets/icons/logo_light.svg',
			// 'asset:logo:dark': 'assets/icons/logo_dark.svg',
		};
		this.#api = new WebtopAPI(this);
		this.#util = new WebtopUtil();
		this.#currentUser = null;

		console.log('[Webtop] Initialized with rootPath:', this.#rootPath);
	}

	get api(): WebtopAPI { return this.#api; }

	get util(): WebtopUtil { return this.#util; }

	get resourcePaths(): Record<string, string> { return this.#resourcePaths; }

	get urlInfo(): UrlInfo { return this.#urlInfo; }

	get rootPath(): string { return this.#rootPath; }

	get currentUser(): User { return this.#currentUser; }

	set currentUser(user: User) { this.#currentUser = user; }

	get apps(): Application[] { return this.#apps; }

	set apps(apps: Application[]) { this.#apps = apps; }

	get metadataDefinitions(): MetadataDefinitionCache | null { return this.#metadataDefinitions; }

	get i18n(): I18nService | null { return this.#i18n; }

	/**
	 * Initialize metadata definitions cache.
	 * Call after API and EventHub are ready.
	 */
	async initMetadataDefinitions(): Promise<void> {
		if (this.#metadataDefinitions) return;
		this.#metadataDefinitions = new MetadataDefinitionCache(
			this.#api.content,
			this.#api.eventHub,
		);
		await this.#metadataDefinitions.initialize();
		console.log('[Webtop] Metadata definitions cache initialized');
	}

	/**
	 * Initialize i18n bundles cache.
	 * Call after API and EventHub are ready.
	 */
	async initI18n(): Promise<void> {
		if (this.#i18n) return;
		this.#i18n = new I18nService(
			this.#api.content,
			this.#api.eventHub,
			this.#rootPath,
		);
		await this.#i18n.initialize();
		console.log('[Webtop] I18n bundles cache initialized');
	}

	// Enabled start-menu apps (start-menu opt-out honored; an app with no
	// window has nothing to open there). The apps whose app.yml names roles
	// the user does not hold never reach listApps(): the server leaves them out.
	#startMenuApps(): Application[] {
		return (window.Webtop?.apps || []).filter(app => {
			if (!app.hasWindow) return false;
			return app.enableStartMenu === undefined || app.enableStartMenu;
		});
	}

	// Uncategorized apps, shown as a flat list at the top of the start menu.
	get sortedApps(): Application[] {
		return this.#startMenuApps()
			.filter(app => !app.category)
			.sort((a, b) => (a.title || '').localeCompare(b.title || ''));
	}

	// Categorized apps grouped by category id. Each group's apps are sorted by
	// title; group ordering (by localized label) and expand/collapse are handled
	// reactively in the view-model so they follow language changes.
	get startMenuCategoryGroups(): { id: string; apps: Application[] }[] {
		const byCategory = new Map<string, Application[]>();
		for (const app of this.#startMenuApps()) {
			const category = app.category;
			if (!category) continue;
			let list = byCategory.get(category);
			if (!list) {
				list = [];
				byCategory.set(category, list);
			}
			list.push(app);
		}
		return Array.from(byCategory.entries()).map(([id, apps]) => ({
			id,
			apps: apps.sort((a, b) => (a.title || '').localeCompare(b.title || '')),
		}));
	}

	/** Whether calls are waiting for the user to sign in again. */
	get reauthPending(): boolean { return this.#reauth !== null; }

	/**
	 * Called when a call found the sign-in gone (graphql/auth.ts). Shows the
	 * sign-in overlay and resolves true once the same user is signed in again;
	 * every caller that asks meanwhile waits for the same answer.
	 */
	reauthenticate(): Promise<boolean> {
		if (!this.#reauth) {
			let resolve!: (ok: boolean) => void;
			const promise = new Promise<boolean>(r => { resolve = r; });
			this.#reauth = { promise, resolve };
			document.dispatchEvent(new CustomEvent('webtop-auth-required'));
		}
		return this.#reauth.promise;
	}

	/**
	 * Compares who is signed in now with the user of this desktop: asks for a
	 * sign-in when nobody is, releases the waiting calls when it is the same
	 * user again, and reloads when it is someone else, whose desktop this is
	 * not. Does nothing when the server cannot be asked.
	 */
	async checkSignIn(): Promise<void> {
		const expected = this.#currentUser;
		if (!expected || expected.isAnonymous) return;
		const username = await this.#signedInUsername();
		if (username === undefined) return;
		if (username === null) {
			void this.reauthenticate();
			return;
		}
		if (username !== expected.id) {
			window.location.reload();
			return;
		}
		if (this.#reauth) {
			const waiting = this.#reauth;
			this.#reauth = null;
			waiting.resolve(true);
			document.dispatchEvent(new CustomEvent('webtop-auth-restored'));
		}
	}

	/**
	 * The signed-in user, null for a guest, undefined when the server did not
	 * answer. Asked without the header of graphql/auth.ts, so a guest gets the
	 * ordinary answer and not a 401.
	 */
	async #signedInUsername(): Promise<string | null | undefined> {
		try {
			const response = await fetch('/bin/graphql.cgi/system', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
				credentials: 'include',
				cache: 'no-store',
				body: JSON.stringify({ query: 'query { me { username } }' }),
			});
			if (!response.ok) return undefined;
			const result = await response.json();
			if (!result || (result.data === undefined && !result.errors)) return undefined;
			return result.data?.me?.username ?? null;
		} catch {
			return undefined;
		}
	}

	getFullPath(relPath: string): string {
		relPath = relPath.startsWith('/') ? relPath : '/' + relPath;
		return `${this.#rootPath}${relPath}`;
	}

	async launch(): Promise<void> {
		// Load the wt-window template before mounting so that the custom element's
		// connectedCallback (triggered by v-for instantiation) can find it.
		await loadComponent('wt-window.html');
		await loadComponent('wt-desktop-icons.html');
		await loadComponent('wt-widget.html');

		const app = VDOM.createApp(WtDesktop);
		app.mount('#webtop');
	}
};
