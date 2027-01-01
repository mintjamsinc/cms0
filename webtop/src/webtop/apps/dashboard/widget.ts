/**
 * Dashboard — the "My day" card on the desktop, the `my-day` widget.
 *
 * The same snapshot as the card in the window, made by the same provider and
 * pushed the same way (see app.ts), but of this one card: a widget stays open
 * all day, and the other cards are not to be made for it.
 *
 * The page does not know its size. What is shown, and how it is laid out,
 * follows the size of the widget in widget.css, also while it is being
 * resized.
 */

import { VDOM } from '@mintjamsinc/ichigojs';
import { initUi } from '../../ui/index.js';
import { openApp } from '../../lib/open-file.js';
import type { Application, WidgetInstance } from '../../services/webtop-service.js';
import UrlUtils from './url.js';
import { SnapshotReader, type CardLink } from './snapshot-reader.js';
import {
	createLocalizationSnapshot,
	refreshLocalization,
	handleLocalizationMessage,
	translate,
} from '../../composables/use-localization.js';

/** The app that declares the card, by its folder, and the card. */
const APP = 'dashboard';
const CARD = `${APP}/my-day`;

/** Where the heading's button leads: the Tasks app, on the reader's own tasks. */
const TASKS = { app: 'tasks', options: { scope: 'assigned' } };

const MyDay = {
	data() {
		return {
			widget: null as WidgetInstance | null,
			localization: createLocalizationSnapshot(),
			isReady: false,
			errorMessage: '',
			/** Whether the stream the snapshot comes by is open. */
			connected: false,
			/** Whether a snapshot has arrived. */
			loaded: false,

			// What is drawn, every text resolved (rebuild()).
			title: '',
			tasksLink: null as CardLink | null,
			kpis: [] as any[],
			list: null as any,

			_snapshot: null as any,
			_timeZone: '',
			_unsubscribe: null as null | (() => void),
			_unwatchConnection: null as null | (() => void),
			_messageListener: null as ((event: MessageEvent) => void) | null,
			_pageHideListener: null as (() => void) | null,
		};
	},

	methods: {
		t(messageId: string, params?: Record<string, any>, fallback?: string): string {
			return translate(this.localization, this.widget, messageId, params, fallback);
		},

		onMounted() {
			const vm = this;

			vm._messageListener = (event: MessageEvent) => {
				if (event.origin !== window.location.origin || event.source !== window.parent) return;
				const { type, ...payload } = event.data || {};
				if (handleLocalizationMessage(type, vm.localization, vm.widget)) {
					// A new time zone changes what "due today" counts.
					if ((vm.localization.timeZone || '') !== vm._timeZone) vm.subscribe();
					vm.rebuild();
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
				refreshLocalization(vm.localization, vm.widget);
				document.documentElement.dataset.theme = widget.api.theme.currentTheme || 'light';

				// Before the gated markup is compiled, as in app.ts.
				try {
					await initUi();
				} catch (e) {
					console.warn('[Dashboard] Failed to load component templates:', e);
				}
				vm.rebuild();
				vm.isReady = true;

				vm.connect();
				// Ages and "due" pills are relative to now.
				widget.onClockTick(() => vm.rebuild());
				vm.$nextTick(() => widget.notifyLaunched());
			};
		},

		onUnmount() {
			if (this._messageListener) window.removeEventListener('message', this._messageListener);
			if (this._pageHideListener) window.removeEventListener('pagehide', this._pageHideListener);
			this.disconnect();
		},

		// ---- The feed --------------------------------------------------------
		connect() {
			const hub = this.widget?.api?.eventHub;
			if (!hub) {
				this.errorMessage = this.t('app.dashboard.error.feedUnavailable', undefined, 'Live updates are unavailable.');
				return;
			}
			this.subscribe();
			this._unwatchConnection = hub.watchConnection((connected: boolean) => { this.connected = connected; });
		},

		subscribe() {
			const hub = this.widget?.api?.eventHub;
			if (!hub) return;
			const previous = this._unsubscribe;
			this._timeZone = this.localization.timeZone || '';
			const path = UrlUtils.getAppsPath(this.widget.api.context.rootPath);
			const zone = this._timeZone ? `, timeZone: ${JSON.stringify(this._timeZone)}` : '';
			this._unsubscribe = hub.subscribe(
				`subscription { dashboardCards(path: ${JSON.stringify(path)}${zone}, cards: [${JSON.stringify(CARD)}]) { card version at data } }`,
				(snapshot: any) => this.onSnapshot(snapshot));
			previous?.();
		},

		disconnect() {
			this._unsubscribe?.();
			this._unsubscribe = null;
			this._unwatchConnection?.();
			this._unwatchConnection = null;
		},

		onSnapshot(snapshot: any) {
			if (snapshot?.card !== CARD || !snapshot.data || typeof snapshot.data !== 'object') return;
			this._snapshot = this.$markRaw(snapshot);
			this.loaded = true;
			this.rebuild();
		},

		// ---- Drawing ---------------------------------------------------------
		rebuild() {
			const now = Date.now();
			// The apps the user is offered now: one may have come or gone since.
			const appIds: Record<string, string> = {};
			for (const app of (window.parent.Webtop?.apps || []) as Application[]) appIds[app.relPath] = app.id;
			const reader = new SnapshotReader(this.localization, this.widget, appIds);

			this.title = this.t('app.dashboard.dashboard.my-day.title', undefined, 'My day');
			this.tasksLink = this.$markRaw(reader.linkOf(TASKS, APP));
			const blocks = Array.isArray(this._snapshot?.data?.blocks) ? this._snapshot.data.blocks : [];
			const views = blocks.map((block: any) => block && reader.blockView(block, APP, now)).filter(Boolean);
			this.kpis = this.$markRaw(views.find((view: any) => view.type === 'kpis')?.items || []);
			this.list = this.$markRaw(views.find((view: any) => view.type === 'list') || null);
		},

		// A running Tasks window is brought to the front and given the options.
		open(link: CardLink | null) {
			if (link) void openApp(link.appId, link.options);
		},
	},
};

VDOM.createApp(MyDay).mount('#my-day');
