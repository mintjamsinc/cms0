import { WebtopContext } from '../global.js';
import type { WebtopAPI } from './webtop-api.js';
import { parseOpenPath, type OpenRequest, type OpenResult } from '../lib/open-request.js';
import { cloudPath } from '../lib/cloud-location.js';
import { connectBackgroundPage, WIDGET_ENDED_EVENT } from './background-pages.js';

export type { OpenRequest, OpenResult } from '../lib/open-request.js';

/**
 * Asks the shell to open an app or a file (`instance.open`, `widget.open`):
 * the request goes to the shell as a CustomEvent on its document, and the
 * shell's answer settles the Promise. A request that names nothing, or a
 * `path` that is not a URL the shell knows, is a mistake of the app and
 * rejects with a TypeError before it reaches the shell.
 */
function requestOpen(request: OpenRequest, source: { kind: 'window' | 'widget'; id: string }): Promise<OpenResult> {
	if (!request || typeof request !== 'object') {
		return Promise.reject(new TypeError('open: the request must be an object.'));
	}
	if (!request.appId && !request.path) {
		return Promise.reject(new TypeError('open: give appId or path.'));
	}
	let copy: OpenRequest;
	try {
		if (request.path) parseOpenPath(request.path);
		// A copy made in the shell's realm: the launch options reach another
		// app's window and must outlive the window that asked.
		copy = structuredClone(request);
	} catch (error) {
		return Promise.reject(error instanceof TypeError ? error : new TypeError(`open: ${(error as Error)?.message || error}`));
	}
	return new Promise((resolve, reject) => {
		document.dispatchEvent(new CustomEvent('webtop-open', {
			detail: { request: copy, source, resolve, reject },
		}));
	});
}

// A desktop widget declared in app.yml (`extensions.widgets`): a page of the
// app the shell places on the desktop outside any window. See WidgetInstance.
// An extension declared in app.yml (`extensions.content-browser`, say): a
// module of the app that another app loads where a folder's .extensions.yml
// names it.
export interface AppExtension {
	/** What is extended, e.g. `content-browser`. */
	kind: string;
	/** The name within the app: `.extensions.yml` says `<relPath>/<identifier>`. */
	identifier: string;
	title?: string | null;
	/** A class of the icon font (`bi-*`), where the extended app shows one. */
	icon?: string | null;
	/** ES module inside the app directory, relative to it. */
	module: string;
}

export interface AppWidget {
	identifier: string;
	title?: string | null;
	entry: string;                 // page inside the app directory
	width: number;
	height: number;
	minWidth?: number | null;
	minHeight?: number | null;
	resizable: boolean;
	multiple: boolean;             // may be placed more than once
	layer: WidgetLayer;            // layer a new placement starts on
	arrange: WidgetArrange;        // how a new placement is put
	cells?: AppWidgetCells | null; // size on the desktop grid; null when not declared
}

// A widget's size on the desktop grid, in cells (1 to 8 each way), with the
// range it may be resized within.
export interface AppWidgetCells {
	width: number;
	height: number;
	minWidth: number;
	minHeight: number;
	maxWidth: number;
	maxHeight: number;
}

// desktop: above the wallpaper and icons, under every window.
// pinned: above every window, under the Dock, menus and toasts.
export type WidgetLayer = 'desktop' | 'pinned';

// free: anywhere on the desktop, sized in pixels.
// cell: on the desktop grid the icons use, sized in cells.
export type WidgetArrange = 'free' | 'cell';

// A file type the app adds to "New File" (`extensions.new-file` in app.yml).
// See lib/new-file-types.ts.
export interface AppNewFile {
	identifier: string;
	title?: string | null;
	extension: string;             // with its leading dot
	mimeType: string;
	order: number;
	module?: string | null;        // makes the content; null for an empty file
}

export class Application {
	#data;

	constructor(data) {
		this.#data = data || {};
	}

	// For backward compatibility
	get identifier() { return this.id; }

	get id() { return this.#data.identifier; }
	get name() { return this.#data.name; }
	get title() { return this.#data.title; }
	get appHome() { return this.#data.appHome; }
	get relPath() { return this.#data.relPath; }
	get icon() { return this.#data.icon; }
	get modified() {
		return this.#data.modified ? new Date(this.#data.modified) : undefined;
	}
	get enableStartMenu() { return this.#data.enableStartMenu; }
	// Optional app-menu category id. Apps sharing a value are grouped under a
	// collapsible section in the start menu; unset apps stay in the flat list.
	get category() { return this.#data.category; }
	get editor() { return this.#data.editor; }
	get contentTypes(): string[] { return this.#data.contentTypes || []; }
	get actions() { return this.#data.actions; }
	get minimumWidth() { return this.#data.minimumWidth; }
	get minimumHeight() { return this.#data.minimumHeight; }
	// When true, the shell hides the default window control buttons
	// (maximize/minimize/close) and the app renders its own.
	get customWindowControls(): boolean { return !!this.#data.customWindowControls; }
	// When true, only one instance of this app may run at a time. Re-launching
	// from the menu restores and focuses the existing window instead of opening
	// a new one.
	get singleton(): boolean { return !!this.#data.singleton; }
	// When true, the app opens files through lib/file-handle.ts: a cloud file and
	// a file served at a URL (a mail attachment) are handed to it as `file` in its
	// launch options, besides a repository path.
	get fileHandles(): boolean { return !!this.#data.fileHandles; }
	// False when the app has no index.html: it offers only widgets, extensions
	// or Dashboard cards, and the shell never opens a window for it.
	get hasWindow(): boolean { return this.#data.hasWindow !== false; }
	// When true, a silent installation placed the app (the packages bundled
	// with the platform): the shell does not announce that it arrived,
	// changed or went.
	get silent(): boolean { return !!this.#data.silent; }
	get widgets(): AppWidget[] { return this.#data.widgets || []; }
	// The modules the app adds to other apps (`extensions` in app.yml, except
	// `dashboard`, `widgets` and `new-file`, read apart), e.g. to the
	// Content Browser. A folder's .extensions.yml turns one on by
	// `<relPath>/<identifier>`; the extended app loads `module` from this
	// app's directory.
	get extensions(): AppExtension[] { return this.#data.extensions || []; }
	// The file types the app adds to "New File" of the Content Browser and
	// the desktop.
	get newFiles(): AppNewFile[] { return this.#data.newFiles || []; }
}

// =============================================================================
// Popup service — lets an iframe-hosted app render a dropdown / menu / picker
// in the shell's DOM (above all iframes), bypassing iframe overflow boundaries.
// Used for SELECT-replacement dropdowns, autocomplete suggestions, action menus,
// context menus, colour pickers, etc. Items are described declaratively; the
// shell renders them and the chosen id comes back through `result`.
// =============================================================================

// Trailing icon button on a popup item. Clicking does NOT dismiss the popup;
// instead the caller's onAction callback fires and may refresh items via
// handle.update(...). Use for pin/unpin/delete affordances on a row.
export interface PopupItemAction {
	id: string;                    // passed to onAction callback
	icon?: string;                 // bootstrap icon class (e.g. 'bi bi-trash')
	iconSvg?: string;              // SVG sprite reference '/path/icons.svg#id' (alt to icon)
	title?: string;                // tooltip
	danger?: boolean;
	showOnHover?: boolean;         // hidden until the row is hovered/focused
}

export interface PopupItem {
	id?: string | number;          // returned on selection; falls back to index
	label: string;
	description?: string;          // optional secondary text (two-line item)
	icon?: string;                 // bootstrap icon class ('bi bi-folder' or 'bi-folder')
	iconSvg?: string;              // SVG sprite reference '/path/icons.svg#id' (alt to icon)
	swatch?: string;               // CSS colour: a dot before the label, or the cell in a swatch grid
	selected?: boolean;            // current chosen value (bold + check icon)
	highlighted?: boolean;         // keyboard focus / hover indicator (no check)
	danger?: boolean;
	disabled?: boolean;
	actions?: PopupItemAction[];   // trailing per-row buttons (non-dismissing)
}

// Action button rendered alongside the section header label. Clicking does
// NOT dismiss the popup; fires onGroupAction. Use for "Clear All" etc.
export interface PopupGroupAction {
	id: string;
	icon?: string;
	iconSvg?: string;              // SVG sprite reference (alt to icon)
	label?: string;
	title?: string;
	danger?: boolean;
}

export interface PopupGroup {
	label: string;                 // section header
	icon?: string;                 // optional icon next to label
	iconSvg?: string;              // SVG sprite reference (alt to icon)
	info?: string;                 // optional right-aligned text (e.g. "3 Pinned")
	emptyMessage?: string;         // shown when items.length === 0
	headerAction?: PopupGroupAction;
	items: PopupItem[];
}

// A dividing line between items of a list.
export interface PopupSeparator {
	type: 'separator';
}

export type PopupContent = (PopupItem | PopupSeparator)[] | PopupGroup[];

// An element's box, or a point: with no size (no right/bottom/width/height),
// the popup opens at the point and is kept inside the screen — a context menu
// at the mouse (`{ left: event.clientX, top: event.clientY }`).
export interface PopupAnchor {
	left: number;                  // iframe-local viewport coords
	top: number;
	right?: number;
	bottom?: number;
	width?: number;
	height?: number;
}

export interface PopupOptions {
	anchor: PopupAnchor | DOMRect;
	placement?: 'bottom-start' | 'bottom-end' | 'top-start' | 'top-end';
	items: PopupContent;
	// 'list' (default) or 'swatch-grid': the items as colour cells, `columns`
	// to a row (default 6). An item without `swatch` is a "no colour" cell.
	variant?: 'list' | 'swatch-grid';
	columns?: number;
	minWidth?: number;
	maxHeight?: number;
	// Inline action callbacks. Fire while the popup stays open; the caller
	// is expected to mutate state and call handle.update(...) to redraw.
	onAction?: (itemId: string | number, actionId: string) => void;
	onGroupAction?: (groupLabel: string, actionId: string) => void;
}

export interface PopupHandle {
	update(items: PopupContent): void;     // for live filtering / autocomplete
	close(): void;
	result: Promise<string | number | null>;  // null when dismissed
}

/**
 * A service whose named methods also tell what they returned, once they have
 * succeeded. The caller gets the same result, and is not held up.
 */
function observed<T extends object>(service: T, observers: Record<string, (result: any) => void>): T {
	const bound = new Map<PropertyKey, { value: unknown; fn: unknown }>();
	return new Proxy(service, {
		get(target, prop) {
			const value = Reflect.get(target, prop, target);
			if (typeof value !== 'function') return value;
			const known = bound.get(prop);
			if (known?.value === value) return known.fn;
			const observer = typeof prop === 'string' && Object.hasOwn(observers, prop) ? observers[prop] : null;
			const fn = !observer ? value.bind(target) : async (...args: unknown[]) => {
				const result = await value.apply(target, args);
				try {
					observer(result);
				} catch (error) {
					console.warn('[Webtop] A save could not be recorded:', error);
				}
				return result;
			};
			bound.set(prop, { value, fn });
			return fn;
		},
		set(target, prop, value) {
			return Reflect.set(target, prop, value, target);
		},
	});
}

/**
 * The shell's API as an app's window or widget sees it: the same services,
 * but `notices` names the app on what it publishes (unless the notice names
 * another app), and `history` on the files it records. For an app that edits
 * files (`editor: true`), `content` and `cloud` also record the files it
 * saves. Everything else is the shell's API itself: methods are
 * bound to it, since its private fields are not reachable through a proxy.
 */
class AppScopedApi {
	#app: Application;
	#target: WebtopAPI | null = null;
	#proxy: WebtopAPI | null = null;

	constructor(app: Application) {
		this.#app = app;
	}

	of(api: WebtopAPI): WebtopAPI {
		if (this.#target === api && this.#proxy) return this.#proxy;
		const notices = api.notices.forApp(this.#app?.relPath);
		const history = api.history.forApp(this.#app?.id);
		const bound = new WeakMap<object, unknown>();
		const own = new Map<PropertyKey, unknown>([['notices', notices], ['history', history]]);
		if (this.#app?.editor) {
			const node = (saved: any) => {
				// What an app keeps beside the files (.dataset.yml) is not the user's file.
				if (saved?.path && !saved.name?.startsWith('.')) void history.recordSaved({ location: saved.path, name: saved.name, mimeType: saved.mimeType });
			};
			own.set('content', observed(api.content, { completeMultipartUpload: node, createFile: node }));
			own.set('cloud', observed(api.cloud, {
				writeUpload: (saved: any) => {
					if (saved?.id) void history.recordSaved({ location: cloudPath(saved.provider, saved.driveId, saved.id), name: saved.name, mimeType: saved.mimeType });
				},
			}));
		}
		this.#target = api;
		this.#proxy = new Proxy(api, {
			get(target, prop) {
				if (own.has(prop)) return own.get(prop);
				const value = Reflect.get(target, prop, target);
				if (typeof value !== 'function') return value;
				let fn = bound.get(value);
				if (!fn) {
					fn = value.bind(target);
					bound.set(value, fn);
				}
				return fn;
			},
			set(target, prop, value) {
				return Reflect.set(target, prop, value, target);
			},
		});
		return this.#proxy;
	}
}

interface PopupCallbacks {
	resolve: (id: string | number | null) => void;
	onAction?: (itemId: string | number, actionId: string) => void;
	onGroupAction?: (groupLabel: string, actionId: string) => void;
}

class PopupService {
	#instanceId: string;
	#pending = new Map<string, PopupCallbacks>();

	constructor(instanceId: string) {
		this.#instanceId = instanceId;
		// PopupService methods run in the shell realm (the class is bundled
		// with the shell). Communicate with the shell's WtDesktop component
		// via CustomEvent on document — same pattern as app-instance-closed.
		// Avoids postMessage realm pitfalls.
		document.addEventListener('webtop-popup-result', (e: Event) => {
			const detail = (e as CustomEvent).detail || {};
			const cbs = this.#pending.get(detail.popupId);
			if (!cbs) return;
			this.#pending.delete(detail.popupId);
			cbs.resolve(detail.itemId ?? null);
		});
		document.addEventListener('webtop-popup-action', (e: Event) => {
			const detail = (e as CustomEvent).detail || {};
			const cbs = this.#pending.get(detail.popupId);
			if (!cbs) return;
			if (detail.kind === 'item' && cbs.onAction) {
				cbs.onAction(detail.itemId, detail.actionId);
			} else if (detail.kind === 'group' && cbs.onGroupAction) {
				cbs.onGroupAction(detail.groupLabel, detail.actionId);
			}
		});
	}

	open(options: PopupOptions): PopupHandle {
		const popupId = (typeof crypto !== 'undefined' && crypto.randomUUID)
			? crypto.randomUUID()
			: 'popup-' + Math.random().toString(36).slice(2);

		const anchor = this.#normalizeAnchor(options.anchor);
		const result = new Promise<string | number | null>((resolve) => {
			this.#pending.set(popupId, {
				resolve,
				onAction: options.onAction,
				onGroupAction: options.onGroupAction,
			});
		});

		document.dispatchEvent(new CustomEvent('webtop-popup-show', {
			detail: {
				popupId,
				sourceAppId: this.#instanceId,
				anchor,
				placement: options.placement || 'bottom-start',
				items: options.items,
				variant: options.variant === 'swatch-grid' ? 'swatch-grid' : 'list',
				columns: options.columns && options.columns > 0 ? options.columns : 6,
				minWidth: options.minWidth,
				maxHeight: options.maxHeight,
			},
		}));

		return {
			update: (items: PopupContent) => {
				document.dispatchEvent(new CustomEvent('webtop-popup-update', {
					detail: { popupId, items },
				}));
			},
			close: () => {
				if (this.#pending.has(popupId)) {
					document.dispatchEvent(new CustomEvent('webtop-popup-close', {
						detail: { popupId },
					}));
				}
			},
			result,
		};
	}

	#normalizeAnchor(a: PopupAnchor | DOMRect): PopupAnchor {
		return {
			left: a.left,
			top: a.top,
			right: 'right' in a ? a.right : undefined,
			bottom: 'bottom' in a ? a.bottom : undefined,
			width: 'width' in a ? a.width : undefined,
			height: 'height' in a ? a.height : undefined,
		};
	}
}

/** What the shell's clock tells at each minute: the time, and whether the date changed (in the user's time zone). */
export interface ClockTick {
	now: Date;
	dateChanged: boolean;
}

/** The CustomEvent on the shell's document at each minute, with a ClockTick. */
export const CLOCK_TICK_EVENT = 'webtop-clock-tick';

/**
 * Calls back at each minute with a ClockTick until `unsubscribe` is called
 * or `endEvent` names the instance (`detail.id === id`): the window closed,
 * the widget was removed.
 */
function listenToClock(callback: (tick: ClockTick) => void, endEvent: string, id: string): () => void {
	const onTick = (e: Event) => {
		try { callback((e as CustomEvent<ClockTick>).detail); } catch (error) { console.error('Error in clock callback:', error); }
	};
	const onEnd = (e: Event) => {
		if ((e as CustomEvent).detail?.id === id) unsubscribe();
	};
	const unsubscribe = () => {
		document.removeEventListener(CLOCK_TICK_EVENT, onTick);
		document.removeEventListener(endEvent, onEnd);
	};
	document.addEventListener(CLOCK_TICK_EVENT, onTick);
	document.addEventListener(endEvent, onEnd);
	return unsubscribe;
}

export class ApplicationInstance {
	#app;
	#id: string;
	#windowTitle: string;
	#context: WebtopContext;
	#beforeCloseCallback: (() => Promise<boolean> | boolean) | null = null;
	#confirmsClose = false;
	#popup: PopupService;
	#api: AppScopedApi;
	appState: (() => Record<string, unknown>) | undefined = undefined;

	constructor(app: Application, context: WebtopContext) {
		this.#app = app;
		this.#context = context;
		this.#id = crypto.randomUUID();
		this.#windowTitle = this.#app?.title || '';
		this.#popup = new PopupService(this.#id);
		this.#api = new AppScopedApi(app);
	}

	get id() { return this.#id; }
	get app() { return this.#app; }
	get currentUser() { return this.#context.currentUser; }
	/** The shell's API; `api.notices.publish` names this app on a notice that names none. */
	get api(): WebtopAPI { return this.#api.of(this.#context.api); }
	get util() { return this.#context.util; }
	get popup() { return this.#popup; }

	get windowTitle() { return this.#windowTitle; }
	set windowTitle(windowTitle: string) {
		if (windowTitle == null) {
			this.#windowTitle = this.#app?.title || '';
		} else {
			this.#windowTitle = windowTitle;
		}
	}

	getFullPath(relPath: string): string {
		relPath = relPath.startsWith('/') ? relPath : '/' + relPath;
		return `${this.#app.appHome}${relPath}`;
	}

	notifyLaunched(): void {
		document.dispatchEvent(new CustomEvent('app-launched', { detail: { id: this.#id } }));
	}

	// Push live UI hints to the shell (e.g. Dock hover preview). Apps should
	// call this whenever the relevant state changes (current folder, editing
	// file, etc.). The shell stores the latest value in its own reactive
	// state so updates render correctly without crossing iframe realm
	// boundaries during render.
	setDisplayInfo(info: { subtitle?: string } | null | undefined): void {
		const subtitle = (info && typeof info.subtitle === 'string') ? info.subtitle : '';
		document.dispatchEvent(new CustomEvent('window-display-info-changed', {
			detail: { id: this.#id, info: { subtitle } },
		}));
	}

	close(): void {
		document.dispatchEvent(new CustomEvent('app-instance-closed', { detail: { id: this.#id } }));
	}

	/**
	 * Request the shell to close this window. The beforeClose callback will be
	 * consulted; close is cancelled if it returns false.
	 */
	requestClose(): void {
		document.dispatchEvent(new CustomEvent('window-control', {
			detail: { id: this.#id, action: 'close' },
		}));
	}

	/**
	 * Bring this window to the front (raise it above the others) without
	 * otherwise changing its state. Unlike `restore()`, this does not
	 * un-minimize the window — it only re-stacks an already-visible window.
	 *
	 * Apps embedding their content in a cross-origin / opaque sandboxed iframe
	 * (e.g. user-authored task forms) need this: clicks inside such a frame
	 * never reach the shell, so the shell cannot raise the window on its own.
	 * The framed content forwards the click to its host app, which calls this.
	 */
	activate(): void {
		document.dispatchEvent(new CustomEvent('window-control', {
			detail: { id: this.#id, action: 'activate' },
		}));
	}

	maximize(): void {
		document.dispatchEvent(new CustomEvent('window-control', {
			detail: { id: this.#id, action: 'maximize' },
		}));
	}

	minimize(): void {
		document.dispatchEvent(new CustomEvent('window-control', {
			detail: { id: this.#id, action: 'minimize' },
		}));
	}

	restore(): void {
		document.dispatchEvent(new CustomEvent('window-control', {
			detail: { id: this.#id, action: 'restore' },
		}));
	}

	toggleMaximize(): void {
		document.dispatchEvent(new CustomEvent('window-control', {
			detail: { id: this.#id, action: 'toggle-maximize' },
		}));
	}

	/**
	 * Opens an app, or a file or folder in an app. With `appId`, that app;
	 * without, the shell picks the app for the type (or, with `choose`, the
	 * user picks it from a list centred on this window). `path` is a URL:
	 * `jcr:///…` (this workspace), `cloud://…`, `https://…`. A folder opens in
	 * the Content Browser. Resolves to `{ opened: true, appId }`, or to
	 * `{ opened: false, reason }` (`no-app`, `cancelled`, `not-found`,
	 * `unknown-app`).
	 */
	open(request: OpenRequest): Promise<OpenResult> {
		return requestOpen(request, { kind: 'window', id: this.#id });
	}

	/**
	 * Place one of this app's widgets on the desktop (e.g. a "Put on desktop"
	 * button). Resolves to the placement id, or null when the widget is not
	 * declared or the desktop is full. A widget that is not `multiple` and is
	 * already placed is not placed again: the existing placement is
	 * highlighted and its id returned. `arrange` puts it on the desktop grid
	 * (`cell`) or anywhere (`free`); the widget's declaration decides when
	 * left out.
	 */
	addWidget(widgetId: string, options?: { layer?: WidgetLayer; arrange?: WidgetArrange }): Promise<string | null> {
		return new Promise((resolve) => {
			document.dispatchEvent(new CustomEvent('widget-add', {
				detail: { appId: this.#app?.id, widgetId, layer: options?.layer, arrange: options?.arrange, resolve },
			}));
		});
	}

	/** This app's placements on the desktop, oldest first. `visible` is false for one hidden by setWidgetVisible. */
	listWidgets(): Promise<{ id: string; widget: string; layer: WidgetLayer; arrange: WidgetArrange; visible: boolean }[]> {
		return new Promise((resolve) => {
			document.dispatchEvent(new CustomEvent('widget-list', {
				detail: { appId: this.#app?.id, resolve },
			}));
		});
	}

	/**
	 * Hide one of this app's placements while this window stands in for it
	 * (a player shown in full), or show it again. Only this desktop hides it,
	 * nothing is saved: the placement keeps its place, other browsers go on
	 * showing it, and its page keeps running. It comes back by itself when
	 * this window closes.
	 */
	setWidgetVisible(id: string, visible: boolean): void {
		document.dispatchEvent(new CustomEvent('widget-set-visible', {
			detail: { appId: this.#app?.id, id, visible, windowId: this.#id },
		}));
	}

	/**
	 * Connect to a background page of this app: a page that runs without
	 * being shown, for work that goes on while windows and widgets come and
	 * go. `entry` is the page's path inside the app. The first to connect
	 * opens it, the others share it, and it ends when the last window or
	 * widget connected is gone. Resolves to what the page's
	 * `window.backgroundLaunch(background)` returned.
	 */
	connectBackground<T = unknown>(entry: string): Promise<T> {
		return connectBackgroundPage(this.#app, entry, { id: this.#id, endEvent: 'app-instance-closed' },
			() => new BackgroundInstance(this.#app, this.#context)) as Promise<T>;
	}

	/**
	 * Show one of this app's placements above every window, highlighted,
	 * until a window is used again (e.g. a note hidden under windows, picked
	 * from the app's list).
	 */
	revealWidget(id: string): void {
		document.dispatchEvent(new CustomEvent('widget-reveal', { detail: { appId: this.#app?.id, id } }));
	}

	/** Move one of this app's placements to the desktop or the pinned layer. */
	setWidgetLayer(id: string, layer: WidgetLayer): void {
		document.dispatchEvent(new CustomEvent('widget-set-layer', { detail: { appId: this.#app?.id, id, layer } }));
	}

	/**
	 * Call back whenever placements change: placed, removed, moved, another
	 * layer, or changed in another browser. Returns the unsubscribe; the
	 * subscription also ends when this window closes.
	 */
	/**
	 * Calls back at each minute boundary, with the time and whether the date
	 * changed in the user's time zone: for what shows time going by, such as
	 * "5 minutes ago" or "today". Ends when the window closes; returns a
	 * function that ends it sooner.
	 */
	onClockTick(callback: (tick: ClockTick) => void): () => void {
		return listenToClock(callback, 'app-instance-closed', this.#id);
	}

	onWidgetsChanged(callback: () => void): () => void {
		const onChange = () => {
			try { callback(); } catch (error) { console.error('Error in widgets-changed callback:', error); }
		};
		const unsubscribe = () => {
			document.removeEventListener('widget-placements-changed', onChange);
			document.removeEventListener('app-instance-closed', onClosed);
		};
		const onClosed = (e: Event) => {
			if ((e as CustomEvent).detail?.id === this.#id) unsubscribe();
		};
		document.addEventListener('widget-placements-changed', onChange);
		document.addEventListener('app-instance-closed', onClosed);
		return unsubscribe;
	}

	/**
	 * Set a callback to be called before the window is closed.
	 * If the callback returns false or a Promise that resolves to false, the close will be cancelled.
	 *
	 * `confirms` says that the callback only asks the user (unsaved changes) and
	 * leaves the window as usable as before. When several windows are to be
	 * closed together, such callbacks are asked first, and no window is closed
	 * unless all of them agree. Leave it out for a callback that ends something.
	 * @param callback The callback function to call before closing
	 */
	setBeforeCloseCallback(callback: (() => Promise<boolean> | boolean) | null, options?: { confirms?: boolean }): void {
		this.#beforeCloseCallback = callback;
		this.#confirmsClose = !!callback && options?.confirms === true;
	}

	/** Whether the beforeClose callback only asks the user; see setBeforeCloseCallback. */
	get confirmsClose(): boolean { return this.#confirmsClose; }

	/**
	 * Check if the window can be closed by calling the beforeClose callback.
	 * @returns true if the window can be closed, false otherwise
	 */
	async canClose(): Promise<boolean> {
		if (this.#beforeCloseCallback) {
			try {
				return await this.#beforeCloseCallback();
			} catch (error) {
				console.error('Error in beforeClose callback:', error);
				return true; // Allow close on error
			}
		}
		return true;
	}
}

/**
 * A background page of an app, handed to the page's
 * `window.backgroundLaunch(background)`. What that function returns is what
 * `connectBackground` gives the app's windows and widgets.
 */
export class BackgroundInstance {
	#app: Application;
	#context: WebtopContext;
	#api: AppScopedApi;
	#beforeEndCallback: (() => Promise<void> | void) | null = null;

	constructor(app: Application, context: WebtopContext) {
		this.#app = app;
		this.#context = context;
		this.#api = new AppScopedApi(app);
	}

	get app() { return this.#app; }
	get currentUser() { return this.#context.currentUser; }
	/** The shell's API; `api.notices.publish` names this app on a notice that names none. */
	get api(): WebtopAPI { return this.#api.of(this.#context.api); }
	get util() { return this.#context.util; }

	/**
	 * Set what the page does before it ends, once the last window or widget
	 * connected is gone: stop, save. It cannot keep the page; the shell waits
	 * for it for a few seconds.
	 */
	setBeforeEndCallback(callback: (() => Promise<void> | void) | null): void {
		this.#beforeEndCallback = callback;
	}

	/** Called by the shell before it takes the page away. */
	async finish(): Promise<void> {
		try {
			await this.#beforeEndCallback?.();
		} catch (error) {
			console.error('Error in beforeEnd callback:', error);
		}
	}
}

/**
 * One widget placed on the desktop, handed to the widget page's
 * `window.widgetLaunch(widget)`. The id is the placement's: it stays the same
 * across reloads and browsers, so a widget keys its own data by it (e.g. the
 * text of a sticky note). The shell keeps only where the placement is.
 */
/** How many cells a widget on the desktop grid spans now. */
export interface WidgetCells {
	cols: number;
	rows: number;
}

export class WidgetInstance {
	#app: Application;
	#widget: AppWidget;
	#id: string;
	#layer: WidgetLayer;
	#arrange: WidgetArrange;
	#cells: WidgetCells | null;
	#context: WebtopContext;
	#beforeRemoveCallback: (() => Promise<boolean> | boolean) | null = null;
	#popup: PopupService;
	#api: AppScopedApi;

	constructor(app: Application, widget: AppWidget, id: string, layer: WidgetLayer, context: WebtopContext,
		arrange: WidgetArrange = 'free', cells: WidgetCells | null = null) {
		this.#app = app;
		this.#widget = widget;
		this.#id = id;
		this.#layer = layer;
		this.#arrange = arrange;
		this.#cells = cells ? { ...cells } : null;
		this.#context = context;
		this.#popup = new PopupService(this.#id);
		this.#api = new AppScopedApi(app);
	}

	get id() { return this.#id; }
	get app() { return this.#app; }
	get widget() { return this.#widget; }
	get currentUser() { return this.#context.currentUser; }
	/** The shell's API; `api.notices.publish` names the widget's app on a notice that names none. */
	get api(): WebtopAPI { return this.#api.of(this.#context.api); }
	get util() { return this.#context.util; }

	/**
	 * Calls back at each minute boundary, with the time and whether the date
	 * changed in the user's time zone. Ends when the widget is removed;
	 * returns a function that ends it sooner.
	 */
	onClockTick(callback: (tick: ClockTick) => void): () => void {
		return listenToClock(callback, 'widget-remove-request', this.#id);
	}
	get popup() { return this.#popup; }

	/** The layer the placement is on. A change is also posted to the page as `{ type: 'widget-layer-changed', layer }`. */
	get layer(): WidgetLayer { return this.#layer; }

	/** Called by the shell when the user moves the placement to another layer. */
	applyLayer(layer: WidgetLayer): void {
		this.#layer = layer;
	}

	/**
	 * How the placement is put: `cell` on the desktop grid, `free` anywhere.
	 * A change is also posted to the page as
	 * `{ type: 'widget-cells-changed', arrange, cells }`.
	 */
	get arrange(): WidgetArrange { return this.#arrange; }

	/**
	 * How many cells the placement spans now, as shown (a screen too small
	 * for it shows it smaller); null while it is placed freely. A widget can
	 * draw itself differently at 1 × 1 and at 2 × 2, say.
	 */
	get cells(): WidgetCells | null { return this.#cells ? { ...this.#cells } : null; }

	/** Called by the shell when the placement is switched, resized on the grid, or shown at another size. */
	applyCells(arrange: WidgetArrange, cells: WidgetCells | null): void {
		this.#arrange = arrange;
		this.#cells = cells ? { ...cells } : null;
	}

	notifyLaunched(): void {
		document.dispatchEvent(new CustomEvent('widget-launched', { detail: { id: this.#id } }));
	}

	/** Open the app's window (a singleton app's running window is brought to the front). Does nothing when the app has no window (no index.html). */
	openApp(options?: Record<string, unknown>): void {
		window.postMessage({ type: 'open-app', appId: this.#app.id, options }, window.location.origin);
	}

	/** Opens an app, or a file or folder in an app, as `ApplicationInstance.open` does; a list to choose from is centred on the widget. */
	open(request: OpenRequest): Promise<OpenResult> {
		return requestOpen(request, { kind: 'widget', id: this.#id });
	}

	/** Connect to a background page of this app, as `ApplicationInstance.connectBackground` does. */
	connectBackground<T = unknown>(entry: string): Promise<T> {
		return connectBackgroundPage(this.#app, entry, { id: this.#id, endEvent: WIDGET_ENDED_EVENT },
			() => new BackgroundInstance(this.#app, this.#context)) as Promise<T>;
	}

	/** Ask the shell to take this placement off the desktop; the beforeRemove callback is consulted first. */
	remove(): void {
		document.dispatchEvent(new CustomEvent('widget-remove-request', { detail: { id: this.#id } }));
	}

	/**
	 * Set a callback consulted before the placement is removed: confirm with
	 * the user, delete the widget's own data. Returning false (or a Promise
	 * resolving to false) keeps the placement.
	 */
	setBeforeRemoveCallback(callback: (() => Promise<boolean> | boolean) | null): void {
		this.#beforeRemoveCallback = callback;
	}

	async canRemove(): Promise<boolean> {
		if (this.#beforeRemoveCallback) {
			try {
				return await this.#beforeRemoveCallback();
			} catch (error) {
				console.error('Error in beforeRemove callback:', error);
				return true;
			}
		}
		return true;
	}
}
