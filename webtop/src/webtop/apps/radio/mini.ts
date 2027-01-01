/**
 * Radio — the mini player, the `mini` widget.
 *
 * A small screen of the engine (engine.ts) on the desktop: what is playing,
 * play / stop, the favorites before and after, the volume, and the button
 * that switches to the window. The window hides this widget while it is open
 * and the shell shows it again after, so the two take turns; the station
 * plays on through the switch.
 */

import { VDOM } from '@mintjamsinc/ichigojs';
import type { WidgetInstance } from '../../services/webtop-service.js';
import {
	createLocalizationSnapshot,
	refreshLocalization,
	handleLocalizationMessage,
	translate,
} from '../../composables/use-localization.js';
import { BACKGROUND_PAGE, copyState, type RadioEngine, type RadioState } from './engine.js';
import type { Station } from './library.js';

// Outside reactive data, as in app.ts.
let engine: RadioEngine | null = null;
let unsubscribe: (() => void) | null = null;

const Mini = {
	data() {
		return {
			widget: null as WidgetInstance | null,
			messageListener: null as ((event: MessageEvent) => void) | null,
			pageHideListener: null as (() => void) | null,
			localization: createLocalizationSnapshot(),
			isReady: false,
			current: null as Station | null,
			player: { state: 'idle', error: '', analyser: false } as RadioState['player'],
			now: { title: '', name: '', genre: '', bitrate: '' } as RadioState['now'],
			volume: 80,
			muted: false,
			favoriteIds: [] as string[],
			/** The station whose icon could not be loaded. */
			brokenIcon: '',
		};
	},
	computed: {
		isActive(): boolean {
			return this.player.state === 'playing' || this.player.state === 'loading';
		},
		stateLabel(): string {
			switch (this.player.state) {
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
		/** The track, or what kind of station it is when that is not known. */
		detail(): string {
			return this.now.title || (this.current?.tags || []).slice(0, 3).join(' · ');
		},
		/** Whether there is another favorite to go to. */
		canStep(): boolean {
			return this.favoriteIds.some((id: string) => id !== this.current?.id);
		},
	},
	methods: {
		t(messageId: string, params?: Record<string, any>, fallback?: string): string {
			return translate(this.localization, this.widget, messageId, params, fallback);
		},

		onMounted() {
			const vm = this;

			vm.messageListener = (event: MessageEvent) => {
				if (event.origin !== window.location.origin || event.source !== window.parent) return;
				const { type, ...payload } = event.data || {};
				if (handleLocalizationMessage(type, vm.localization, vm.widget)) return;
				if (type === 'theme-changed') {
					document.documentElement.dataset.theme = payload.theme;
				}
			};
			window.addEventListener('message', vm.messageListener);
			vm.pageHideListener = () => { vm.disconnect(); };
			window.addEventListener('pagehide', vm.pageHideListener);

			window.widgetLaunch = async (widget: WidgetInstance) => {
				vm.widget = this.$markRaw(widget);
				refreshLocalization(vm.localization, vm.widget);
				document.documentElement.dataset.theme = widget.api.theme.currentTheme || 'light';

				engine = await widget.connectBackground<RadioEngine>(BACKGROUND_PAGE);
				unsubscribe = engine.subscribe('mini', (changed) => vm.onEngineState(changed));
				vm.isReady = true;
				vm.$nextTick(() => widget.notifyLaunched());
			};
		},
		onUnmount() {
			if (this.messageListener) window.removeEventListener('message', this.messageListener);
			if (this.pageHideListener) window.removeEventListener('pagehide', this.pageHideListener);
			this.disconnect();
		},
		disconnect() {
			unsubscribe?.();
			unsubscribe = null;
			engine = null;
		},

		onEngineState(changed: Partial<RadioState>) {
			if (changed.current !== undefined) this.current = copyState(changed.current);
			if (changed.player) this.player = copyState(changed.player);
			if (changed.now) this.now = copyState(changed.now);
			if (changed.volume !== undefined) this.volume = changed.volume;
			if (changed.muted !== undefined) this.muted = changed.muted;
			if (changed.library) this.favoriteIds = changed.library.favorites.map((s) => s.id);
		},

		// What could not be saved is in the console (engine.ts); there is no
		// room to say so here, and the station plays all the same.
		togglePlay() {
			engine?.toggle().catch(() => { /* logged */ });
		},
		step(by: 1 | -1) {
			engine?.playFavorite(by).catch(() => { /* logged */ });
		},
		toggleMute() {
			engine?.toggleMute().catch(() => { /* logged */ });
		},
		onVolumeInput(event: Event) {
			engine?.setVolume(Number((event.target as HTMLInputElement).value)).catch(() => { /* logged */ });
		},

		/** Opens the window, which hides this widget once it is there. */
		openFull() {
			this.widget?.openApp({ switchFrom: 'mini' });
		},
	},
};

VDOM.createApp(Mini).mount('#mini');
