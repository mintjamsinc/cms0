import { WebtopContext } from '../global.js';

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
}

// desktop: above the wallpaper and icons, under every window.
// pinned: above every window, under the Dock, menus and toasts.
export type WidgetLayer = 'desktop' | 'pinned';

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
	get widgets(): AppWidget[] { return this.#data.widgets || []; }
	// The modules the app adds to other apps (`extensions` in app.yml, except
	// `dashboard` and `widgets`, which have getters of their own), e.g. to the
	// Content Browser. A folder's .extensions.yml turns one on by
	// `<relPath>/<identifier>`; the extended app loads `module` from this
	// app's directory.
	get extensions(): AppExtension[] { return this.#data.extensions || []; }
}

// =============================================================================
// Popup service — lets an iframe-hosted app render a dropdown / menu / picker
// in the shell's DOM (above all iframes), bypassing iframe overflow boundaries.
// Used for SELECT-replacement dropdowns, autocomplete suggestions, action menus,
// etc. Items are described declaratively; the shell handles rendering and
// posts the selected id back via postMessage.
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
	icon?: string;                 // bootstrap icon class (e.g. 'bi bi-folder')
	iconSvg?: string;              // SVG sprite reference '/path/icons.svg#id' (alt to icon)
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

export type PopupContent = PopupItem[] | PopupGroup[];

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
		// via CustomEvent on document — same pattern as window-control /
		// app-instance-closed. Avoids postMessage realm pitfalls.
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

export class ApplicationInstance {
	#app;
	#id: string;
	#windowTitle: string;
	#context: WebtopContext;
	#beforeCloseCallback: (() => Promise<boolean> | boolean) | null = null;
	#popup: PopupService;
	appState: (() => Record<string, unknown>) | undefined = undefined;

	constructor(app: Application, context: WebtopContext) {
		this.#app = app;
		this.#context = context;
		this.#id = crypto.randomUUID();
		this.#windowTitle = this.#app?.title || '';
		this.#popup = new PopupService(this.#id);
	}

	get id() { return this.#id; }
	get app() { return this.#app; }
	get currentUser() { return this.#context.currentUser; }
	get api() { return this.#context.api; }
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
	 * Place one of this app's widgets on the desktop (e.g. a "Put on desktop"
	 * button). Resolves to the placement id, or null when the widget is not
	 * declared or the desktop is full. A widget that is not `multiple` and is
	 * already placed is not placed again: the existing placement is
	 * highlighted and its id returned.
	 */
	addWidget(widgetId: string, options?: { layer?: WidgetLayer }): Promise<string | null> {
		return new Promise((resolve) => {
			document.dispatchEvent(new CustomEvent('widget-add', {
				detail: { appId: this.#app?.id, widgetId, layer: options?.layer, resolve },
			}));
		});
	}

	/** This app's placements on the desktop, oldest first. */
	listWidgets(): Promise<{ id: string; widget: string; layer: WidgetLayer }[]> {
		return new Promise((resolve) => {
			document.dispatchEvent(new CustomEvent('widget-list', {
				detail: { appId: this.#app?.id, resolve },
			}));
		});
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
	 * @param callback The callback function to call before closing
	 */
	setBeforeCloseCallback(callback: (() => Promise<boolean> | boolean) | null): void {
		this.#beforeCloseCallback = callback;
	}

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
 * One widget placed on the desktop, handed to the widget page's
 * `window.widgetLaunch(widget)`. The id is the placement's: it stays the same
 * across reloads and browsers, so a widget keys its own data by it (e.g. the
 * text of a sticky note). The shell keeps only where the placement is.
 */
export class WidgetInstance {
	#app: Application;
	#widget: AppWidget;
	#id: string;
	#layer: WidgetLayer;
	#context: WebtopContext;
	#beforeRemoveCallback: (() => Promise<boolean> | boolean) | null = null;
	#popup: PopupService;

	constructor(app: Application, widget: AppWidget, id: string, layer: WidgetLayer, context: WebtopContext) {
		this.#app = app;
		this.#widget = widget;
		this.#id = id;
		this.#layer = layer;
		this.#context = context;
		this.#popup = new PopupService(this.#id);
	}

	get id() { return this.#id; }
	get app() { return this.#app; }
	get widget() { return this.#widget; }
	get currentUser() { return this.#context.currentUser; }
	get api() { return this.#context.api; }
	get util() { return this.#context.util; }
	get popup() { return this.#popup; }

	/** The layer the placement is on. A change is also posted to the page as `{ type: 'widget-layer-changed', layer }`. */
	get layer(): WidgetLayer { return this.#layer; }

	/** Called by the shell when the user moves the placement to another layer. */
	applyLayer(layer: WidgetLayer): void {
		this.#layer = layer;
	}

	notifyLaunched(): void {
		document.dispatchEvent(new CustomEvent('widget-launched', { detail: { id: this.#id } }));
	}

	/** Open the app's window (a singleton app's running window is brought to the front). */
	openApp(options?: Record<string, unknown>): void {
		window.postMessage({ type: 'open-app', appId: this.#app.id, options }, window.location.origin);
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
