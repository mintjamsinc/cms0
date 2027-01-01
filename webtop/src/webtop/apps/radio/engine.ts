/**
 * The Radio app without a screen: what is playing, and the user's library.
 *
 * It lives in the app's background page (background.ts), one per desktop. The
 * window (app.ts) and the mini player (mini.ts) are two screens of it: they
 * show the state it tells them and call its methods, so either can come and
 * go while a station plays on.
 *
 * The state is told in pieces (`subscribe`): first everything, then the items
 * that changed. Objects handed over belong to the one who made them: the
 * engine copies what it is given, and a screen copies what it is told
 * (copyState), since a screen's reactive data must not reach into the engine.
 */

import { RadioPlayer, isHlsStation, type PlayerErrorKind, type PlayerState, type PlayerStateDetail } from './player.js';
import { RadioBrowserClient } from './radio-browser.js';
import { emptyLibrary, pushRecent, type Library, type LibraryStore, type Station } from './library.js';

/** The background page the engine runs in, for `connectBackground`. */
export const BACKGROUND_PAGE = 'background.html';
/** The widget that is the mini player (app.yml). */
export const MINI_WIDGET = 'mini';

/** What a screen is: the window, or the mini player. */
export type ScreenKind = 'window' | 'mini';

export interface RadioState {
	library: Library;
	current: Station | null;
	player: { state: PlayerState; error: PlayerErrorKind | ''; analyser: boolean };
	/** What the stream says about itself (ICY metadata); empty when it does not. */
	now: { title: string; name: string; genre: string; bitrate: string };
	/** When the station began to play (epoch ms), or 0. */
	playingSince: number;
	/** 0 to 100. */
	volume: number;
	muted: boolean;
	/** The sleep timer: the minutes chosen (0: off) and when it stops the station (epoch ms). */
	sleep: { minutes: number; until: number };
}

export type RadioStateListener = (changed: Partial<RadioState>) => void;

/** A copy of plain data, made in the caller's own page. */
export function copyState<T>(value: T): T {
	return JSON.parse(JSON.stringify(value)) as T;
}

interface Screen {
	kind: ScreenKind;
	listener: RadioStateListener;
}

const ICY_INTERVAL_MS = 15000;
const RELOAD_DELAY_MS = 1000;

const NOTHING_TOLD = { title: '', name: '', genre: '', bitrate: '' };

export class RadioEngine {
	#store: LibraryStore;
	#player: RadioPlayer;
	#directory = new RadioBrowserClient();
	#screens = new Set<Screen>();
	#screenWaiters: { kind: ScreenKind; resolve: (shown: boolean) => void }[] = [];
	#icyTimer: ReturnType<typeof setInterval> | null = null;
	#sleepTimer: ReturnType<typeof setTimeout> | null = null;
	#reloadTimer: ReturnType<typeof setTimeout> | null = null;
	#unwatch: (() => void) | null = null;
	#state: RadioState = {
		library: emptyLibrary(),
		current: null,
		player: { state: 'idle', error: '', analyser: false },
		now: { ...NOTHING_TOLD },
		playingSince: 0,
		volume: 80,
		muted: false,
		sleep: { minutes: 0, until: 0 },
	};

	constructor(store: LibraryStore) {
		this.#store = store;
		this.#player = new RadioPlayer({
			onState: (state, detail) => this.#onPlayerState(state, detail),
		});
	}

	/** Reads the library and takes up the settings in it. */
	async start(): Promise<void> {
		const s = this.#state;
		try {
			s.library = await this.#store.load();
		} catch (e) {
			console.warn('[Radio] Library could not be loaded:', e);
		}
		s.volume = Math.round((s.library.settings.volume ?? 0.8) * 100);
		s.muted = !!s.library.settings.muted;
		s.current = s.library.settings.lastStation || null;
		this.#player.setVolume(s.volume / 100);
		this.#player.setMuted(s.muted);
		try {
			this.#unwatch = this.#store.watch(() => this.#scheduleReload());
		} catch (e) {
			console.warn('[Radio] Changes from other browsers cannot be watched:', e);
		}
	}

	/** Stops and saves; the page is about to end. */
	async end(): Promise<void> {
		this.#unwatch?.();
		this.#unwatch = null;
		if (this.#reloadTimer) clearTimeout(this.#reloadTimer);
		this.#clearSleep();
		this.#stopIcyPolling();
		this.#player.destroy();
		await this.#store.flush();
	}

	// =====================================================================
	// Screens
	// =====================================================================

	/**
	 * Tells a screen the state: all of it at once, then what changes. Returns
	 * the function that ends it.
	 */
	subscribe(kind: ScreenKind, listener: RadioStateListener): () => void {
		const screen: Screen = { kind, listener };
		this.#screens.add(screen);
		listener(this.#state);
		this.#screenWaiters = this.#screenWaiters.filter((w) => {
			if (w.kind !== kind) return true;
			w.resolve(true);
			return false;
		});
		return () => { this.#screens.delete(screen); };
	}

	/** Resolves once a screen of the kind is connected; false when none is after `timeout` ms. */
	waitForScreen(kind: ScreenKind, timeout: number): Promise<boolean> {
		if ([...this.#screens].some((s) => s.kind === kind)) return Promise.resolve(true);
		return new Promise((resolve) => {
			const waiter = { kind, resolve };
			this.#screenWaiters.push(waiter);
			setTimeout(() => {
				this.#screenWaiters = this.#screenWaiters.filter((w) => w !== waiter);
				resolve(false);
			}, timeout);
		});
	}

	#tell(...keys: (keyof RadioState)[]): void {
		const changed: Partial<RadioState> = {};
		for (const key of keys) (changed as Record<string, unknown>)[key] = this.#state[key];
		for (const screen of [...this.#screens]) {
			try {
				screen.listener(changed);
			} catch (e) {
				console.warn('[Radio] A screen could not be updated:', e);
			}
		}
	}

	// =====================================================================
	// Playback
	// =====================================================================

	get #isActive(): boolean {
		const state = this.#state.player.state;
		return state === 'playing' || state === 'loading';
	}

	/** Plays a station. Resolves once it is saved as the last one played. */
	play(station: Station): Promise<void> {
		const s = this.#state;
		const copy = copyState(station);
		s.current = copy;
		s.now = { ...NOTHING_TOLD };
		s.playingSince = 0;
		this.#stopIcyPolling();
		pushRecent(s.library, copy);
		s.library.settings.lastStation = copy;
		this.#tell('current', 'now', 'playingSince', 'library');

		void this.#player.play(copy);
		if (copy.source === 'directory') this.#directory.countClick(copy.id);
		return this.#save();
	}

	stop(): void {
		this.#player.stop();
	}

	/** Stops what plays, or plays the current station again. */
	toggle(): Promise<void> {
		if (this.#isActive) {
			this.stop();
		} else if (this.#state.current) {
			return this.play(this.#state.current);
		}
		return Promise.resolve();
	}

	/**
	 * Plays the favorite after (1) or before (-1) the current station, going
	 * round at the ends; from a station that is no favorite, the first or the
	 * last one.
	 */
	playFavorite(step: 1 | -1): Promise<void> {
		const { current, library: { favorites } } = this.#state;
		if (!favorites.length) return Promise.resolve();
		const index = favorites.findIndex((s) => s.id === current?.id);
		const next = index === -1 ? (step === 1 ? 0 : favorites.length - 1) : (index + step + favorites.length) % favorites.length;
		if (next === index) return Promise.resolve();
		return this.play(favorites[next]);
	}

	#onPlayerState(state: PlayerState, detail: PlayerStateDetail): void {
		const s = this.#state;
		s.player = { state, error: detail.error || '', analyser: detail.analyser };
		if (state === 'playing') {
			if (!s.playingSince) s.playingSince = Date.now();
			this.#tell('player', 'playingSince');
			this.#startIcyPolling();
		} else if (state === 'loading') {
			this.#tell('player');
		} else {
			s.playingSince = 0;
			this.#stopIcyPolling();
			this.#clearSleep();
			this.#tell('player', 'playingSince', 'sleep');
		}
	}

	/** The spectrum of this moment, or null when there is none to show. Read it before the next call. */
	readSpectrum(): Uint8Array | null {
		return this.#player.readSpectrum();
	}

	// ---- Volume (0 to 100) ----

	setVolume(volume: number): Promise<void> {
		const s = this.#state;
		s.volume = Math.min(100, Math.max(0, Math.round(Number(volume) || 0)));
		this.#player.setVolume(s.volume / 100);
		if (s.muted && s.volume > 0) {
			s.muted = false;
			this.#player.setMuted(false);
		}
		return this.#saveVolume();
	}

	toggleMute(): Promise<void> {
		this.#state.muted = !this.#state.muted;
		this.#player.setMuted(this.#state.muted);
		return this.#saveVolume();
	}

	#saveVolume(): Promise<void> {
		const s = this.#state;
		s.library.settings.volume = s.volume / 100;
		s.library.settings.muted = s.muted;
		this.#tell('volume', 'muted');
		return this.#save();
	}

	// ---- Sleep timer ----

	/** Stops the station after the minutes given; 0 turns the timer off. */
	setSleep(minutes: number): void {
		this.#clearSleep();
		if (minutes > 0) {
			this.#state.sleep = { minutes, until: Date.now() + minutes * 60000 };
			this.#sleepTimer = setTimeout(() => this.stop(), minutes * 60000);
		}
		this.#tell('sleep');
	}

	#clearSleep(): void {
		if (this.#sleepTimer) {
			clearTimeout(this.#sleepTimer);
			this.#sleepTimer = null;
		}
		this.#state.sleep = { minutes: 0, until: 0 };
	}

	// ---- Track title (ICY metadata via icy.groovy) ----

	#startIcyPolling(): void {
		this.#stopIcyPolling();
		// HLS carries no ICY metadata: the playlist is plain HTTP.
		if (this.#state.current && isHlsStation(this.#state.current)) return;
		void this.#pollIcy();
		this.#icyTimer = setInterval(() => this.#pollIcy(), ICY_INTERVAL_MS);
	}

	#stopIcyPolling(): void {
		if (this.#icyTimer) {
			clearInterval(this.#icyTimer);
			this.#icyTimer = null;
		}
	}

	async #pollIcy(): Promise<void> {
		const s = this.#state;
		const station = s.current;
		if (!station || s.player.state !== 'playing') return;
		try {
			const res = await fetch(`icy.groovy?url=${encodeURIComponent(station.url)}`, { cache: 'no-store' });
			if (!res.ok) return;
			const meta = await res.json();
			if (!meta?.ok || s.current?.id !== station.id) return;
			const title = (meta.title || '').trim();
			if (title !== s.now.title) this.#player.setNowPlaying(title);
			s.now = {
				title,
				name: meta.name || '',
				genre: meta.genre || '',
				bitrate: meta.bitrate ? String(meta.bitrate) : '',
			};
			this.#tell('now');
		} catch {
			// The title is decoration; playback is unaffected.
		}
	}

	// =====================================================================
	// Library: favorites, history, own stations
	// =====================================================================

	toggleFavorite(station: Station): Promise<void> {
		const { library } = this.#state;
		if (library.favorites.some((s) => s.id === station.id)) {
			library.favorites = library.favorites.filter((s) => s.id !== station.id);
		} else {
			library.favorites = [...library.favorites, copyState(station)];
		}
		return this.#saveLibrary();
	}

	clearRecents(): Promise<void> {
		this.#state.library.recents = [];
		return this.#saveLibrary();
	}

	/** Adds a station of the user's own, or replaces the one with its id. */
	saveCustomStation(given: Station): Promise<void> {
		const s = this.#state;
		const station = copyState(given);
		const replace = (list: Station[]) => list.map((c) => c.id === station.id ? station : c);
		if (s.library.custom.some((c) => c.id === station.id)) {
			s.library.custom = replace(s.library.custom);
			s.library.favorites = replace(s.library.favorites);
			if (s.current?.id === station.id) {
				s.current = station;
				this.#tell('current');
			}
		} else {
			s.library.custom = [...s.library.custom, station];
		}
		return this.#saveLibrary();
	}

	removeCustomStation(id: string): Promise<void> {
		const { library, current } = this.#state;
		if (current?.id === id && this.#isActive) this.stop();
		library.custom = library.custom.filter((s) => s.id !== id);
		library.favorites = library.favorites.filter((s) => s.id !== id);
		library.recents = library.recents.filter((r) => r.station.id !== id);
		return this.#saveLibrary();
	}

	#saveLibrary(): Promise<void> {
		this.#tell('library');
		return this.#save();
	}

	#save(): Promise<void> {
		const saved = this.#store.save(this.#state.library);
		saved.catch((e: unknown) => console.warn('[Radio] Library could not be saved:', e));
		return saved;
	}

	/**
	 * The library was saved by another browser: takes up its lists, so that
	 * the next save here does not put old ones back. What this desktop plays,
	 * and how loud, stays its own.
	 */
	#scheduleReload(): void {
		if (this.#reloadTimer) clearTimeout(this.#reloadTimer);
		this.#reloadTimer = setTimeout(async () => {
			this.#reloadTimer = null;
			if (this.#store.busy) {
				this.#scheduleReload();
				return;
			}
			const before = this.#state.library;
			const saved = await this.#store.loadSaved();
			if (!saved || this.#store.busy || saved.updatedAt <= before.updatedAt) return;
			this.#state.library = { ...saved, settings: before.settings };
			this.#tell('library');
		}, RELOAD_DELAY_MS);
	}
}
