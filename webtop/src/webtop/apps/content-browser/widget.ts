/**
 * Content Browser — "Recent Items" on the desktop, the `recent` widget.
 *
 * Shows one of the lists of the usage history the shell keeps in this browser
 * (`api.history`, services/usage-history.ts): the apps used, the files
 * opened, the files saved; or nothing at all (`hidden`), for a screen others
 * can see. What a placement shows is kept per placement, in the browser, as
 * the history is.
 *
 * While it is hidden the page holds nothing of the history and asks the
 * server nothing. A repository file is shown only once it has been read: one
 * that is gone, or that the user may not read any more, is left out.
 */

import { VDOM } from '@mintjamsinc/ichigojs';
import { initUi } from '../../ui/index.js';
import { openUrlOf } from '../../lib/open-file.js';
import { isCloudPath, parseCloudPath } from '../../lib/cloud-location.js';
import { getFileIcon, getFileIconClass } from '../../lib/inspector-utils.js';
import { appIconQuery } from '../../utils/build-version.js';
import type { Application, WidgetInstance } from '../../services/webtop-service.js';
import type { HistoryKind, UsedApp, UsedFile } from '../../services/usage-history.js';
import {
	createLocalizationSnapshot,
	refreshLocalization,
	handleLocalizationMessage,
	translate,
	formatDate,
	webtopAppTitle,
} from '../../composables/use-localization.js';

type Mode = 'hidden' | HistoryKind;

const MODES: { mode: Mode; icon: string; label: string }[] = [
	{ mode: 'hidden', icon: 'bi-eye-slash', label: 'Hidden' },
	{ mode: 'apps', icon: 'bi-grid', label: 'Recent Apps' },
	{ mode: 'opened', icon: 'bi-clock-history', label: 'Recently Opened Files' },
	{ mode: 'saved', icon: 'bi-floppy', label: 'Recently Saved Files' },
];

/** What a widget just placed shows. */
const FIRST_MODE: Mode = 'opened';

/** The app id the Content Browser keeps its settings under. */
const SETTINGS = 'content-browser';

/** The files are looked up this many at a time. */
const LOOKUPS = 6;

/** How long what a lookup found is used. */
const LOOKUP_TTL = 5 * 60 * 1000;

/** A file as it was last found: null when it is not there, or not for the user to read. */
interface Lookup {
	at: number;
	node: { name: string; mimeType: string } | null;
}

/** An entry as it is drawn. */
interface Item {
	key: string;
	name: string;
	appId: string | null;
	iconUrl?: string;
	iconClass?: string;
	sub?: string;
	hint?: string;
	location?: string;
	mimeType?: string;
}

const Recent = {
	data() {
		return {
			widget: null as WidgetInstance | null,
			localization: createLocalizationSnapshot(),
			isReady: false,
			/** Hidden until the kept choice is known. */
			mode: 'hidden' as Mode,
			loaded: false,
			items: [] as Item[],
			errorMessage: '',

			_lookups: null as Map<string, Lookup> | null,
			/** The latest reading; an older one that ends later is dropped. */
			_sequence: 0,
			_unwatch: null as null | (() => void),
			_messageListener: null as ((event: MessageEvent) => void) | null,
			_pageHideListener: null as (() => void) | null,
		};
	},

	computed: {
		modeIcon(): string {
			return MODES.find((m) => m.mode === (this as any).mode)!.icon;
		},
		modeLabel(): string {
			const vm = this as any;
			// Hidden, the heading names the widget, not a list.
			return vm.mode === 'hidden' ? vm.text('title', 'Recent Items') : vm.labelOf(vm.mode);
		},
		emptyText(): string {
			const vm = this as any;
			return vm.text(`empty.${vm.mode}`, '');
		},
		removeTitle(): string {
			return (this as any).text('deleteItem', 'Delete from history');
		},
	},

	methods: {
		t(messageId: string, params?: Record<string, any>, fallback?: string): string {
			return translate(this.localization, this.widget, messageId, params, fallback);
		},
		text(id: string, fallback: string, params?: Record<string, any>): string {
			return this.t(`app.content-browser.widget.recent.${id}`, params, fallback);
		},
		labelOf(mode: Mode): string {
			return this.text(`mode.${mode}`, MODES.find((m) => m.mode === mode)!.label);
		},

		onMounted() {
			const vm = this;

			vm._messageListener = (event: MessageEvent) => {
				if (event.origin !== window.location.origin || event.source !== window.parent) return;
				const { type, ...payload } = event.data || {};
				if (handleLocalizationMessage(type, vm.localization, vm.widget)) {
					void vm.refresh();
					return;
				}
				if (type === 'theme-changed' && payload.theme) {
					document.documentElement.dataset.theme = payload.theme;
				}
			};
			window.addEventListener('message', vm._messageListener);
			// The page also goes without being unmounted: the widget removed.
			vm._pageHideListener = () => { vm.disconnect(); };
			window.addEventListener('pagehide', vm._pageHideListener);

			window.widgetLaunch = async (widget: WidgetInstance) => {
				vm.widget = vm.$markRaw(widget);
				vm._lookups = vm.$markRaw(new Map());
				refreshLocalization(vm.localization, vm.widget);
				document.documentElement.dataset.theme = widget.api.theme.currentTheme || 'light';

				try {
					await initUi();
				} catch (e) {
					console.warn('[Recent Items] Failed to load component templates:', e);
				}
				vm.mode = await vm.keptMode();
				vm.isReady = true;

				// Its choice goes with the placement.
				widget.setBeforeRemoveCallback(async () => {
					const { user, scope, key } = vm.modeSetting();
					await widget.api.db.deleteUserSetting(user, scope, key)
						.catch((e: unknown) => console.warn('[Recent Items] The setting was not deleted:', e));
					return true;
				});
				vm._unwatch = widget.api.history.watch(() => { void vm.refresh(); });
				// How long ago it was, the apps the user is offered, and files that have come or gone.
				widget.onClockTick(() => { void vm.refresh(); });
				void vm.refresh();
				vm.$nextTick(() => widget.notifyLaunched());
			};
		},

		onUnmount() {
			if (this._messageListener) window.removeEventListener('message', this._messageListener);
			if (this._pageHideListener) window.removeEventListener('pagehide', this._pageHideListener);
			this.disconnect();
		},

		disconnect() {
			this._unwatch?.();
			this._unwatch = null;
		},

		// ---- What is shown ---------------------------------------------------
		modeSetting() {
			const widget = this.widget as WidgetInstance;
			return {
				user: widget.currentUser.id,
				scope: widget.api.preferences.localScope(SETTINGS),
				key: `widget.recent.${widget.id}`,
			};
		},

		/** The choice kept for this placement; hidden when it cannot be read. */
		async keptMode(): Promise<Mode> {
			const { user, scope, key } = this.modeSetting();
			try {
				const kept = await this.widget!.api.db.getUserSetting(user, scope, key);
				return MODES.some((m) => m.mode === kept) ? kept : FIRST_MODE;
			} catch (e) {
				console.warn('[Recent Items] The setting could not be read:', e);
				return 'hidden';
			}
		},

		async setMode(mode: Mode) {
			if (mode === this.mode) return;
			this.mode = mode;
			this.items = [];
			this.loaded = false;
			this.errorMessage = '';
			void this.refresh();
			const { user, scope, key } = this.modeSetting();
			try {
				await this.widget!.api.db.setUserSetting(user, scope, key, mode);
			} catch (e) {
				console.warn('[Recent Items] The setting was not kept:', e);
			}
		},

		async chooseMode(event: MouseEvent) {
			const picked = await this.widget!.popup.open({
				anchor: (event.currentTarget as HTMLElement).getBoundingClientRect(),
				items: MODES.map(({ mode, icon }) => ({ id: mode, label: this.labelOf(mode), icon: `bi ${icon}`, selected: mode === this.mode })),
			}).result;
			if (picked) await this.setMode(picked as Mode);
		},

		// ---- The list ----------------------------------------------------------
		async refresh() {
			const sequence = ++this._sequence;
			const mode = this.mode as Mode;
			if (mode === 'hidden') return;
			const current = () => sequence === this._sequence;
			let items: Item[];
			try {
				if (mode === 'apps') {
					items = this.appItems(await this.widget!.api.history.list('apps'));
				} else {
					const files = await this.widget!.api.history.list(mode);
					await this.lookUp(files, current);
					items = this.fileItems(files);
				}
			} catch (e) {
				console.warn('[Recent Items] The history could not be read:', e);
				if (!current()) return;
				this.errorMessage = this.text('error.read', 'The history could not be read.');
				this.loaded = true;
				return;
			}
			if (!current()) return;
			this.items = items;
			this.loaded = true;
		},

		appItems(entries: UsedApp[]): Item[] {
			const apps = (window.parent.Webtop?.apps || []) as Application[];
			const items: Item[] = [];
			for (const entry of entries) {
				// An app that was taken away, or that the user is no longer offered.
				const app = apps.find((a) => a.id === entry.appId);
				if (!app || !app.hasWindow) continue;
				items.push({
					key: app.id,
					appId: app.id,
					name: webtopAppTitle(this.localization, this.widget, app.relPath),
					iconUrl: app.icon ? `../${app.relPath}/${app.icon}${appIconQuery(app)}` : '',
				});
			}
			return items;
		},

		fileItems(entries: UsedFile[]): Item[] {
			const items: Item[] = [];
			for (const entry of entries) {
				const found = this._lookups!.get(entry.location);
				if (found && !found.node) continue;
				const file = found?.node || entry;
				const mimeType = file.mimeType || entry.mimeType;
				const look = { mimeType, isCollection: false } as any;
				const place = this.placeOf(entry.location);
				items.push({
					key: entry.location,
					location: entry.location,
					appId: entry.appId,
					name: file.name,
					mimeType,
					iconClass: `${getFileIcon(look)} ${getFileIconClass(look)}`,
					sub: `${this.ago(entry.at)} · ${place}`,
					hint: isCloudPath(entry.location) ? `${file.name} — ${place}` : entry.location,
				});
			}
			return items;
		},

		/** The folder of a repository file; the storage of a cloud file. */
		placeOf(location: string): string {
			const cloud = parseCloudPath(location);
			if (!cloud) return location.slice(0, location.lastIndexOf('/')) || '/';
			if (cloud.provider === 'google') return this.t('app.content-browser.cloud.providerGoogle', undefined, 'Google Drive');
			if (cloud.provider === 'microsoft') return this.t('app.content-browser.cloud.providerMicrosoft', undefined, 'OneDrive');
			return cloud.provider;
		},

		ago(at: number): string {
			const minutes = Math.floor((Date.now() - at) / 60000);
			if (minutes < 1) return this.t('app.content-browser.dategroup.justNow', undefined, 'Just now');
			if (minutes < 60) return this.t('app.content-browser.dategroup.minAgo', { count: minutes }, `${minutes} min ago`);
			const hours = Math.floor(minutes / 60);
			if (hours < 24) return this.t('app.content-browser.dategroup.hourAgo', { count: hours }, `${hours} hours ago`);
			const days = Math.floor(hours / 24);
			if (days < 7) return this.t('app.content-browser.dategroup.dayAgo', { count: days }, `${days} days ago`);
			return formatDate(this.localization, new Date(at), { format: 'date' });
		},

		/**
		 * Reads the repository files not read lately. One that could not be
		 * asked about (the connection) is shown as it was recorded; a cloud
		 * file is not asked about, which would be a request to its provider.
		 */
		async lookUp(files: UsedFile[], current: () => boolean) {
			const lookups = this._lookups!;
			const now = Date.now();
			const listed = new Set(files.map((f) => f.location));
			for (const location of [...lookups.keys()]) {
				if (!listed.has(location)) lookups.delete(location);
			}
			// One used since it was read may have been made anew.
			const due = files.filter(({ location, at }) => {
				const found = lookups.get(location);
				return !isCloudPath(location) && !(found && found.at > at && now - found.at < LOOKUP_TTL);
			}).map((f) => f.location);
			let next = 0;
			const worker = async () => {
				while (next < due.length && current()) {
					const location = due[next++];
					try {
						const node = await this.widget!.api.content.getNode(location);
						lookups.set(location, { at: now, node: node ? { name: node.name, mimeType: node.mimeType || '' } : null });
					} catch (e: any) {
						// The server's answer is that it is not for this user.
						if (e?.errors?.length) lookups.set(location, { at: now, node: null });
						else lookups.delete(location);
					}
				}
			};
			await Promise.all(Array.from({ length: Math.min(LOOKUPS, due.length) }, worker));
		},

		// ---- Opening -----------------------------------------------------------
		async open(item: Item) {
			const widget = this.widget!;
			this.errorMessage = '';
			try {
				if (!item.location) {
					await widget.open({ appId: item.appId! });
					return;
				}
				const request = {
					path: openUrlOf(item.location),
					...(isCloudPath(item.location) && item.mimeType ? { mimeType: item.mimeType } : {}),
				};
				// In the app it was used in; in the one the shell picks when that is gone.
				let result = await widget.open({ ...request, ...(item.appId ? { appId: item.appId } : {}) });
				if (!result.opened && result.reason === 'unknown-app') result = await widget.open(request);
				if (result.opened || result.reason === 'cancelled') return;
				if (result.reason === 'not-found') {
					this.errorMessage = this.text('error.gone', '{name} could not be found.', { name: item.name });
					this._lookups!.delete(item.location);
					void this.refresh();
					return;
				}
			} catch (e) {
				console.warn('[Recent Items] Not opened:', e);
			}
			this.errorMessage = this.text('error.open', '{name} could not be opened.', { name: item.name });
		},

		// ---- Deleting ----------------------------------------------------------
		async removeItem(item: Item) {
			await this.deleting(() => this.widget!.api.history.remove(this.mode as HistoryKind, item.key));
		},

		async chooseDelete(event: MouseEvent) {
			const picked = await this.widget!.popup.open({
				anchor: (event.currentTarget as HTMLElement).getBoundingClientRect(),
				placement: 'bottom-end',
				items: [
					{ id: 'apps', label: this.text('delete.apps', 'Delete History of Apps'), icon: 'bi bi-grid' },
					{ id: 'opened', label: this.text('delete.opened', 'Delete History of Opened Files'), icon: 'bi bi-clock-history' },
					{ id: 'saved', label: this.text('delete.saved', 'Delete History of Saved Files'), icon: 'bi bi-floppy' },
					{ type: 'separator' },
					{ id: 'all', label: this.text('delete.all', 'Delete All History'), icon: 'bi bi-trash', danger: true },
				],
			}).result;
			if (!picked) return;
			await this.deleting(() => this.widget!.api.history.clear(picked === 'all' ? undefined : [picked as HistoryKind]));
		},

		/** The list follows by itself: the history tells that it changed. */
		async deleting(action: () => Promise<void>) {
			this.errorMessage = '';
			try {
				await action();
			} catch (e) {
				console.warn('[Recent Items] Not deleted:', e);
				this.errorMessage = this.text('error.delete', 'The history could not be deleted.');
			}
		},
	},
};

VDOM.createApp(Recent).mount('#recent');
