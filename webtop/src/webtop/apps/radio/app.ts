/**
 * Radio Application
 *
 * Internet radio player: the window, where stations are found and kept.
 * Stations come from the Radio Browser directory (radio-browser.ts) or are
 * added by hand. What plays, and the user's library, belong to the engine
 * (engine.ts) in the app's background page, which this window shares with the
 * mini player (mini.ts): the window shows the engine's state and calls its
 * methods, and the station plays on when the user switches between the two.
 */

import { VDOM } from '@mintjamsinc/ichigojs';
import { ApplicationInstance } from "../../services/webtop-service.js";
import { initUi } from "../../ui/index.js";
import { createShellPopupAdapter } from "../../ui/shell-popup-adapter.js";
import {
	createLocalizationSnapshot,
	refreshLocalization,
	handleLocalizationMessage,
	translate,
} from "../../composables/use-localization.js";
import { RadioBrowserClient, type DirectoryFacet, type StationOrder } from './radio-browser.js';
import { emptyLibrary, newCustomStationId, type Library, type Station } from './library.js';
import { BACKGROUND_PAGE, MINI_WIDGET, copyState, type RadioEngine, type RadioState } from './engine.js';
import { SpectrumView } from './spectrum-view.js';
import type { PlayerErrorKind, PlayerState } from './player.js';

type View = 'discover' | 'favorites' | 'recent' | 'mine';

// The engine, the directory client and the spectrum live OUTSIDE reactive
// data: ichigo.js wraps stored objects in deep Proxies.
let engine: RadioEngine | null = null;
let unsubscribe: (() => void) | null = null;
let directory: RadioBrowserClient | null = null;
const spectrum = new SpectrumView();

// Repaints what goes by the clock: the time played, the sleep timer.
let clockTimer: ReturnType<typeof setInterval> | null = null;
let statusTimer: ReturnType<typeof setTimeout> | null = null;
// Pending confirmation action; a function is kept out of reactive data.
let confirmAction: (() => void) | null = null;
// Sequence number of the latest directory query; older replies are dropped.
let querySeq = 0;

/** How long a mini player just placed may take to start before the window stays. */
const MINI_START_MS = 10000;
const SLEEP_OPTIONS = [0, 15, 30, 60, 90];
// Facet rows shown before "Show more".
const FACET_PREVIEW = { country: 8, language: 6, tag: 16 };

const App = {
	data() {
		return {
			instance: null as ApplicationInstance | null,
			messageListener: null as ((event: MessageEvent) => void) | null,
			// Reactive Localization snapshot — see composables/use-localization.ts.
			localization: createLocalizationSnapshot(),
			isReady: false,

			view: 'discover' as View,

			// Directory query: the search text, the left-pane filters and the
			// order combine into one directory search (see runQuery).
			searchText: '',
			searchQuery: '',
			filters: { country: '', language: '', tag: '' },
			order: 'votes' as StationOrder,
			results: [] as Station[],
			isResultsLoading: false,

			// Left-pane facets
			countries: [] as DirectoryFacet[],
			languages: [] as DirectoryFacet[],
			tags: [] as DirectoryFacet[],
			facetFilter: { country: '', language: '' },
			expanded: { country: false, language: false, tag: false },

			directoryError: false,

			// Per-user library
			library: emptyLibrary() as Library,

			// Playback
			current: null as Station | null,
			player: { state: 'idle' as PlayerState, error: '' as PlayerErrorKind | '', analyser: false },
			now: { title: '', name: '', genre: '', bitrate: '' },
			playingSince: 0,
			clock: Date.now(),
			volume: 80,
			muted: false,
			sleepMinutes: 0,
			sleepUntil: 0,

			// Whether the window is on its way to become the mini player.
			isSwitching: false,

			// Favicons that failed to load; shown as the placeholder glyph.
			brokenIcons: {} as Record<string, boolean>,

			stationDialog: {
				visible: false,
				id: '',
				name: '',
				url: '',
				homepage: '',
				tags: '',
				errors: { name: '', url: '' },
			},
			confirmDialog: {
				visible: false,
				title: '',
				message: '',
			},
			statusMessage: '',
		};
	},
	computed: {
		viewTabs(): { key: View; icon: string; label: string }[] {
			return [
				{ key: 'discover', icon: 'bi-compass', label: this.t('app.radio.nav.discover', undefined, 'Discover') },
				{ key: 'favorites', icon: 'bi-heart', label: this.t('app.radio.nav.favorites', undefined, 'Favorites') },
				{ key: 'recent', icon: 'bi-clock-history', label: this.t('app.radio.nav.recent', undefined, 'Recently played') },
				{ key: 'mine', icon: 'bi-collection', label: this.t('app.radio.nav.mine', undefined, 'My stations') },
			];
		},
		isActive(): boolean {
			return this.player.state === 'playing' || this.player.state === 'loading';
		},
		listStations(): Station[] {
			switch (this.view as View) {
				case 'favorites':
					return this.library.favorites;
				case 'recent':
					return this.library.recents.map((r: { station: Station }) => r.station);
				case 'mine':
					return this.library.custom;
				default:
					return this.results;
			}
		},
		isListLoading(): boolean {
			return this.view === 'discover' && this.isResultsLoading;
		},
		hasQuery(): boolean {
			const f = this.filters;
			return !!(this.searchQuery || f.country || f.language || f.tag);
		},
		listTitle(): string {
			switch (this.view as View) {
				case 'favorites':
					return this.t('app.radio.nav.favorites', undefined, 'Favorites');
				case 'recent':
					return this.t('app.radio.nav.recent', undefined, 'Recently played');
				case 'mine':
					return this.t('app.radio.nav.mine', undefined, 'My stations');
				default:
					if (this.hasQuery) {
						return this.t('app.radio.discover.filtered', undefined, 'Filtered stations');
					}
					return this.order === 'votes'
						? this.t('app.radio.discover.topVoted', undefined, 'Popular stations')
						: this.t('app.radio.discover.topClicked', undefined, 'Most played stations');
			}
		},
		/** Chips for the conditions in effect, each removable on its own. */
		activeConditions(): { key: string; icon: string; label: string }[] {
			const out: { key: string; icon: string; label: string }[] = [];
			if (this.searchQuery) {
				out.push({ key: 'name', icon: 'bi-search', label: this.searchQuery });
			}
			if (this.filters.country) {
				const code = this.filters.country;
				out.push({ key: 'country', icon: 'bi-geo-alt', label: this.countryLabel(code, code) });
			}
			if (this.filters.language) {
				const lang = this.languages.find((l: DirectoryFacet) => l.value === this.filters.language);
				out.push({ key: 'language', icon: 'bi-translate', label: this.languageLabel(this.filters.language, lang?.code || '') });
			}
			if (this.filters.tag) {
				out.push({ key: 'tag', icon: 'bi-hash', label: this.filters.tag });
			}
			return out;
		},
		orderItems(): { key: StationOrder; icon: string; label: string }[] {
			return [
				{ key: 'votes', icon: 'bi-hand-thumbs-up', label: this.t('app.radio.order.votes', undefined, 'Popular') },
				{ key: 'clickcount', icon: 'bi-fire', label: this.t('app.radio.order.clicks', undefined, 'Most played') },
			];
		},
		visibleCountries(): DirectoryFacet[] {
			return this.facetList('country', this.countries);
		},
		visibleLanguages(): DirectoryFacet[] {
			return this.facetList('language', this.languages);
		},
		visibleTags(): DirectoryFacet[] {
			return this.facetList('tag', this.tags);
		},
		listEmptyMessage(): string {
			switch (this.view as View) {
				case 'favorites':
					return this.t('app.radio.favorites.empty', undefined, 'No favorites yet.');
				case 'recent':
					return this.t('app.radio.recent.empty', undefined, 'Stations you play show up here.');
				case 'mine':
					return this.t('app.radio.mine.empty', undefined, 'Add a station by its stream URL to listen to it here.');
				default:
					if (this.directoryError) {
						return this.t('app.radio.discover.unavailable', undefined, 'The station directory could not be reached.');
					}
					return this.t('app.radio.discover.none', undefined, 'No stations match these conditions.');
			}
		},
		stateLabel(): string {
			switch (this.player.state as PlayerState) {
				case 'playing':
					return this.t('app.radio.now.live', undefined, 'LIVE');
				case 'loading':
					return this.t('app.radio.now.loading', undefined, 'Connecting…');
				case 'error':
					return this.t('app.radio.error.title', undefined, 'Playback failed');
				default:
					return this.t('app.radio.now.stopped', undefined, 'Stopped');
			}
		},
		errorMessage(): string {
			const kind = this.player.error as PlayerErrorKind | '';
			const fallbacks: Record<string, string> = {
				network: 'The station did not respond.',
				unsupported: 'This browser cannot decode the stream format.',
				mixedContent: 'This station streams HLS over plain http and the desktop is served over https, so the browser blocks it.',
				hls: 'This browser cannot play HLS streams.',
				hlsNetwork: 'The HLS stream could not be loaded. The station may be off the air, or it does not allow the browser to fetch the stream.',
			};
			const key = kind && fallbacks[kind] ? kind : 'generic';
			return this.t(`app.radio.error.${key}`, undefined, fallbacks[key] || 'The stream could not be played.');
		},
		/** How long the station has been playing, as "mm:ss" or "h:mm:ss". */
		elapsed(): string {
			if (!this.playingSince) return '';
			const total = Math.max(0, Math.floor((this.clock - this.playingSince) / 1000));
			const h = Math.floor(total / 3600);
			const mm = String(Math.floor((total % 3600) / 60)).padStart(2, '0');
			const ss = String(total % 60).padStart(2, '0');
			return h ? `${h}:${mm}:${ss}` : `${mm}:${ss}`;
		},
		/** The minutes left on the sleep timer, 0 when it is off. */
		sleepRemaining(): number {
			return this.sleepUntil ? Math.max(1, Math.ceil((this.sleepUntil - this.clock) / 60000)) : 0;
		},
		/** Widgets are for signed-in users. */
		canSwitchToMini(): boolean {
			return !!this.instance?.currentUser?.id && !this.instance.currentUser.isAnonymous;
		},
		nowBitrate(): string {
			return this.now.bitrate || (this.current?.bitrate ? String(this.current.bitrate) : '');
		},
		sleepItems(): { value: number; label: string }[] {
			return SLEEP_OPTIONS.map((m) => ({
				value: m,
				label: m
					? this.t('app.radio.sleep.minutes', { minutes: m }, `${m} min`)
					: this.t('app.radio.sleep.off', undefined, 'Off'),
			}));
		},
	},
	methods: {
		/** Reactive i18n lookup; repaints on language change. */
		t(messageId: string, params?: Record<string, any>, fallback?: string): string {
			return translate(this.localization, this.instance, messageId, params, fallback);
		},

		onMounted() {
			const vm = this;

			vm.messageListener = (event: MessageEvent) => {
				if (event.origin !== window.location.origin || event.source !== window.parent) return;
				const { type, ...payload } = event.data || {};
				if (handleLocalizationMessage(type, vm.localization, vm.instance)) {
					return;
				}
				if (type === 'theme-changed') {
					document.documentElement.dataset.theme = payload.theme;
				} else if (type === 'app-reopen' && payload.options?.switchFrom === MINI_WIDGET) {
					vm.hideMini();
				}
			};
			window.addEventListener('message', vm.messageListener);

			window.appLaunch = async (instance: ApplicationInstance) => {
				vm.instance = this.$markRaw(instance);
				refreshLocalization(vm.localization, vm.instance);

				const theme = vm.instance.api.theme.currentTheme || 'light';
				document.documentElement.dataset.theme = theme;

				// --- Readiness gate --- (see index.html)
				try {
					await initUi({ popupAdapter: createShellPopupAdapter(instance) });
				} catch (e) {
					console.warn('[Radio] Failed to load component templates:', e);
				}

				directory = new RadioBrowserClient();
				engine = await instance.connectBackground<RadioEngine>(BACKGROUND_PAGE);
				unsubscribe = engine.subscribe('window', (changed) => vm.onEngineState(changed));
				clockTimer = setInterval(() => { vm.clock = Date.now(); }, 1000);

				instance.setBeforeCloseCallback(async () => {
					// The station plays on only where a mini player is left to stop it with.
					const widgets = await instance.listWidgets();
					if (!widgets.some((w) => w.widget === MINI_WIDGET && w.visible)) engine?.stop();
					vm.disconnect();
					return true;
				});

				vm.isReady = true;
				await new Promise<void>((resolve) => vm.$nextTick(() => resolve()));

				this.$nextTick(() => {
					instance.notifyLaunched();
				});
				vm.hideMini();

				vm.loadDirectory();
			};
		},
		onUnmount() {
			if (this.messageListener) {
				window.removeEventListener('message', this.messageListener);
			}
			this.disconnect();
		},
		/** Lets go of the engine; the window is closing. */
		disconnect() {
			unsubscribe?.();
			unsubscribe = null;
			spectrum.stop();
			if (clockTimer) clearInterval(clockTimer);
			clockTimer = null;
		},

		/** Takes up what the engine says has changed. */
		onEngineState(changed: Partial<RadioState>) {
			if (changed.library) this.library = copyState(changed.library);
			if (changed.current !== undefined) this.current = copyState(changed.current);
			if (changed.player) this.player = copyState(changed.player);
			if (changed.now) this.now = copyState(changed.now);
			if (changed.playingSince !== undefined) {
				this.playingSince = changed.playingSince;
				this.clock = Date.now();
			}
			if (changed.volume !== undefined) this.volume = changed.volume;
			if (changed.muted !== undefined) this.muted = changed.muted;
			if (changed.sleep) {
				this.sleepMinutes = changed.sleep.minutes;
				this.sleepUntil = changed.sleep.until;
				this.clock = Date.now();
			}
		},

		// =====================================================================
		// Mini player
		// =====================================================================

		/** Hides the mini player while this window is open; the shell shows it again when the window closes. */
		async hideMini() {
			const { instance } = this;
			if (!instance) return;
			for (const w of await instance.listWidgets()) {
				if (w.widget === MINI_WIDGET) instance.setWidgetVisible(w.id, false);
			}
		},

		/**
		 * Puts the mini player in the window's place: shows the one on the
		 * desktop, or places one and waits for it to be there. The window stays
		 * when that fails (the shell says so when the desktop is full).
		 */
		async switchToMini() {
			const vm = this;
			const { instance } = vm;
			if (!instance || !engine || vm.isSwitching) return;
			vm.isSwitching = true;
			try {
				const placed = (await instance.listWidgets()).find((w: { widget: string }) => w.widget === MINI_WIDGET);
				if (placed) {
					instance.revealWidget(placed.id);
				} else if (!(await instance.addWidget(MINI_WIDGET))) {
					return;
				}
				if (await engine.waitForScreen('mini', MINI_START_MS)) instance.requestClose();
			} finally {
				vm.isSwitching = false;
			}
		},

		// =====================================================================
		// Window controls
		// =====================================================================

		onMinimizeWindow() {
			this.instance?.minimize();
		},
		onToggleMaximizeWindow() {
			this.instance?.toggleMaximize();
		},
		onCloseWindow() {
			this.instance?.requestClose();
		},

		// =====================================================================
		// Views, search and directory
		// =====================================================================

		selectView(view: View) {
			this.view = view;
		},

		/** Loads the left-pane facets and the first station list. */
		async loadDirectory() {
			const vm = this;
			if (!directory) return;
			vm.runQuery();
			try {
				const [countries, languages, tags] = await Promise.all([
					directory.countries(),
					directory.languages(60),
					directory.tags(40),
				]);
				vm.countries = countries;
				vm.languages = languages;
				vm.tags = tags;
			} catch (e) {
				console.warn('[Radio] Directory facets unavailable:', e);
			}
		},

		/**
		 * Asks the directory for the stations matching the search text and
		 * every selected filter, in the selected order. Replies that arrive
		 * after a newer query was started are dropped.
		 */
		async runQuery() {
			const vm = this;
			if (!directory) return;
			const seq = ++querySeq;
			vm.isResultsLoading = true;
			try {
				const results = await directory.searchStations({
					name: vm.searchQuery,
					countryCode: vm.filters.country,
					language: vm.filters.language,
					tag: vm.filters.tag,
					order: vm.order,
					limit: 80,
				});
				if (seq !== querySeq) return;
				vm.results = results;
				vm.directoryError = false;
			} catch (e) {
				if (seq !== querySeq) return;
				console.warn('[Radio] Station directory unavailable:', e);
				vm.results = [];
				vm.directoryError = true;
			} finally {
				if (seq === querySeq) vm.isResultsLoading = false;
			}
		},

		// ---- Search box ----
		// wt-search-box emits its value as event.detail; the template passes
		// the bound searchText instead of the event.

		onSearch(text: string) {
			const q = (text || '').trim();
			this.view = 'discover';
			if (q === this.searchQuery) return;
			this.searchQuery = q;
			this.runQuery();
		},
		onSearchInput(text: string) {
			// Emptying the box by hand drops the name condition like the x button.
			if (!(text || '').trim() && this.searchQuery) {
				this.onSearchClear();
			}
		},
		onSearchClear() {
			this.searchText = '';
			if (!this.searchQuery) return;
			this.searchQuery = '';
			this.runQuery();
		},

		// ---- Left-pane filters ----

		setOrder(order: StationOrder) {
			this.view = 'discover';
			if (this.order === order) return;
			this.order = order;
			this.runQuery();
		},
		/** Selects a facet value, or clears it when it is already selected. */
		toggleFilter(kind: 'country' | 'language' | 'tag', value: string) {
			this.view = 'discover';
			this.filters[kind] = this.filters[kind] === value ? '' : value;
			this.runQuery();
		},
		removeCondition(key: string) {
			if (key === 'name') {
				this.onSearchClear();
				return;
			}
			if (key === 'country' || key === 'language' || key === 'tag') {
				this.filters[key] = '';
				this.runQuery();
			}
		},
		clearConditions() {
			this.searchText = '';
			this.searchQuery = '';
			this.filters = { country: '', language: '', tag: '' };
			this.runQuery();
		},
		toggleExpanded(kind: 'country' | 'language' | 'tag') {
			this.expanded[kind] = !this.expanded[kind];
		},

		/**
		 * Rows shown for a facet: the preview (plus the selected value when it
		 * is further down), everything when expanded, or the rows matching the
		 * narrowing text typed above the list.
		 */
		facetList(kind: 'country' | 'language' | 'tag', list: DirectoryFacet[]): DirectoryFacet[] {
			const text = (kind === 'tag' ? '' : this.facetFilter[kind] || '').trim().toLowerCase();
			if (text) {
				return list.filter((f) => {
					const label = kind === 'country' ? this.countryLabel(f.code, f.name)
						: this.languageLabel(f.value, f.code);
					return label.toLowerCase().includes(text) || f.name.toLowerCase().includes(text) ||
						f.code.toLowerCase() === text;
				});
			}
			if (this.expanded[kind]) return list;
			const head = list.slice(0, FACET_PREVIEW[kind]);
			const selected = this.filters[kind];
			if (selected && !head.some((f) => f.value === selected)) {
				const hit = list.find((f) => f.value === selected);
				if (hit) head.push(hit);
			}
			return head;
		},
		facetHasMore(kind: 'country' | 'language' | 'tag', list: DirectoryFacet[]): boolean {
			const text = kind === 'tag' ? '' : (this.facetFilter[kind] || '').trim();
			return !text && list.length > FACET_PREVIEW[kind];
		},

		/** Country name in the user's display language, from its ISO code. */
		countryLabel(code: string, fallback: string): string {
			try {
				const names = new Intl.DisplayNames([this.displayLocale()], { type: 'region' });
				const name = code ? names.of(code.toUpperCase()) : '';
				if (name && name !== code.toUpperCase()) return name;
			} catch { /* fall through */ }
			return fallback || code;
		},
		/** Language name in the user's display language when the directory gives an ISO code. */
		languageLabel(name: string, code: string): string {
			if (code) {
				try {
					const names = new Intl.DisplayNames([this.displayLocale()], { type: 'language' });
					const label = names.of(code);
					if (label && label !== code) return label;
				} catch { /* fall through */ }
			}
			return name ? name.charAt(0).toUpperCase() + name.slice(1) : '';
		},
		displayLocale(): string {
			return this.localization.locale || navigator.language || 'en';
		},
		formatCount(n: number): string {
			try {
				return new Intl.NumberFormat(this.displayLocale(), { notation: 'compact', maximumFractionDigits: 1 }).format(n || 0);
			} catch {
				return String(n || 0);
			}
		},

		// =====================================================================
		// Playback
		// =====================================================================

		isCurrent(station: Station): boolean {
			return !!this.current && this.current.id === station.id;
		},

		playStation(station: Station) {
			this.reportSave(engine?.play(station));
		},
		togglePlayStation(station: Station) {
			if (this.isCurrent(station) && this.isActive) {
				this.stopPlayback();
			} else {
				this.playStation(station);
			}
		},
		togglePlay() {
			this.reportSave(engine?.toggle(), true);
		},
		stopPlayback() {
			engine?.stop();
		},

		onSpectrumMounted($ctx: { element: HTMLCanvasElement }) {
			if (engine) spectrum.start($ctx.element, engine);
		},
		onSpectrumUnmount() {
			spectrum.stop();
		},

		// ---- Volume ----

		onVolumeInput(event: Event) {
			this.reportSave(engine?.setVolume(Number((event.target as HTMLInputElement).value)), true);
		},
		toggleMute() {
			this.reportSave(engine?.toggleMute(), true);
		},

		// ---- Sleep timer ----

		onSleepChange(minutes: number) {
			engine?.setSleep(Number(minutes) || 0);
		},

		// =====================================================================
		// Library: favorites, history, own stations
		// =====================================================================

		isFavorite(id: string): boolean {
			return this.library.favorites.some((s: Station) => s.id === id);
		},
		toggleFavorite(station: Station) {
			this.reportSave(engine?.toggleFavorite(station));
		},

		clearRecents() {
			const vm = this;
			vm.openConfirm(
				vm.t('app.radio.recent.clear', undefined, 'Clear history'),
				vm.t('app.radio.recent.empty', undefined, 'Stations you play show up here.'),
				() => vm.reportSave(engine?.clearRecents()),
			);
		},

		openAddStation() {
			this.stationDialog = {
				visible: true,
				id: '',
				name: '',
				url: '',
				homepage: '',
				tags: '',
				errors: { name: '', url: '' },
			};
		},
		openEditStation(station: Station) {
			this.stationDialog = {
				visible: true,
				id: station.id,
				name: station.name,
				url: station.url,
				homepage: station.homepage,
				tags: (station.tags || []).join(', '),
				errors: { name: '', url: '' },
			};
		},
		closeStationDialog() {
			this.stationDialog.visible = false;
		},
		saveStationDialog() {
			const vm = this;
			const d = vm.stationDialog;
			const name = d.name.trim();
			const url = d.url.trim();
			d.errors.name = name ? '' : vm.t('app.radio.station.nameRequired', undefined, 'Enter a name.');
			d.errors.url = /^https?:\/\/\S+$/i.test(url) ? '' : vm.t('app.radio.station.invalidUrl', undefined, 'Enter an http(s) URL.');
			if (d.errors.name || d.errors.url) return;

			const existing = d.id ? vm.library.custom.find((s: Station) => s.id === d.id) : null;
			const station: Station = {
				id: existing ? existing.id : newCustomStationId(),
				name,
				url,
				homepage: d.homepage.trim(),
				favicon: existing?.favicon || '',
				tags: d.tags.split(',').map((t: string) => t.trim()).filter(Boolean).slice(0, 8),
				country: existing?.country || '',
				countryCode: existing?.countryCode || '',
				codec: existing?.codec || '',
				bitrate: existing?.bitrate || 0,
				hls: /\.m3u8(\?|$)/i.test(url),
				source: 'custom',
			};

			vm.reportSave(engine?.saveCustomStation(station));
			vm.view = 'mine';
			d.visible = false;
		},
		removeCustomStation(station: Station) {
			const vm = this;
			vm.openConfirm(
				vm.t('app.radio.mine.remove', undefined, 'Remove station'),
				vm.t('app.radio.mine.removeConfirm', { name: station.name }, `Remove "${station.name}" from your stations?`),
				() => vm.reportSave(engine?.removeCustomStation(station.id)),
			);
		},

		/** Says how a save the engine has begun ended; `quiet` only when it failed. */
		reportSave(saved: Promise<void> | undefined, quiet = false) {
			const vm = this;
			saved?.then(() => {
				if (!quiet) vm.showStatus(vm.t('app.radio.status.saved', undefined, 'Library saved'));
			}, () => {
				vm.showStatus(vm.t('app.radio.status.saveFailed', undefined, 'Library could not be saved to the server'));
			});
		},

		// =====================================================================
		// Presentation helpers
		// =====================================================================

		stationSubtitle(station: Station): string {
			const parts: string[] = [];
			if (station.countryCode || station.country) {
				parts.push(this.countryLabel(station.countryCode, station.country));
			}
			parts.push(...(station.tags || []).slice(0, 3));
			return parts.join(' · ');
		},
		/** The figure the list is sorted by, for directory rows in Discover. */
		stationMetric(station: Station): { icon: string; value: string; title: string } | null {
			if (this.view !== 'discover' || station.source !== 'directory') return null;
			if (this.order === 'votes') {
				return {
					icon: 'bi-hand-thumbs-up',
					value: this.formatCount(station.votes || 0),
					title: this.t('app.radio.order.votesCount', { count: station.votes || 0 }, `${station.votes || 0} votes`),
				};
			}
			return {
				icon: 'bi-fire',
				value: this.formatCount(station.clicks || 0),
				title: this.t('app.radio.order.clicksCount', { count: station.clicks || 0 }, `${station.clicks || 0} plays`),
			};
		},
		onIconError(station: Station) {
			this.brokenIcons = { ...this.brokenIcons, [station.id]: true };
		},
		openHomepage(station: Station) {
			if (!/^https?:\/\//i.test(station.homepage)) return;
			window.open(station.homepage, '_blank', 'noopener');
		},
		showStatus(message: string) {
			this.statusMessage = message;
			if (statusTimer) clearTimeout(statusTimer);
			statusTimer = setTimeout(() => {
				this.statusMessage = '';
				statusTimer = null;
			}, 4000);
		},

		openConfirm(title: string, message: string, onAccept: () => void) {
			confirmAction = onAccept;
			this.confirmDialog = { visible: true, title, message };
		},
		closeConfirmDialog() {
			this.confirmDialog.visible = false;
			confirmAction = null;
		},
		acceptConfirmDialog() {
			const fn = confirmAction;
			this.closeConfirmDialog();
			if (fn) fn();
		},
	},
};

VDOM.createApp(App).mount('#app');
