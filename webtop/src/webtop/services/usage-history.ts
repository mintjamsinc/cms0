// What the user used lately: the apps started, the files opened and the
// files saved, newest first.
//
// It is kept in this browser only (IndexedDB), per user and workspace, and
// never on the server: what somebody looked at is theirs. The shell records
// most of it by itself, where apps are started (index.ts) and in the API it
// hands to the apps that edit files (webtop-service.ts). The "Recent Items"
// widget of the Content Browser shows it.
//
// Recording never fails what is being recorded: a history that cannot be
// written is a warning in the console.
import { isCloudPath } from '../lib/cloud-location.js';
import type { WebtopDatabase } from './webtop-database.js';

/** The apps started, the files opened, the files saved. */
export type HistoryKind = 'apps' | 'opened' | 'saved';

export const HISTORY_KINDS: readonly HistoryKind[] = ['apps', 'opened', 'saved'];

/** How many entries of each kind are kept. */
export const MAX_HISTORY_ENTRIES = 50;

export interface UsedApp {
	appId: string;
	/** When, in epoch milliseconds. */
	at: number;
}

export interface UsedFile {
	/** The repository path, or the `cloud://` location. */
	location: string;
	name: string;
	mimeType: string;
	/** The app it was opened or saved in, when one is known. */
	appId: string | null;
	/** When, in epoch milliseconds. */
	at: number;
}

/** A file to record. Without a name, a repository path gives its last segment. */
export interface UsedFileInput {
	location: string;
	name?: string | null;
	mimeType?: string | null;
	appId?: string | null;
}

/** What `list` answers for a kind. */
export type HistoryEntry<K extends HistoryKind> = K extends 'apps' ? UsedApp : UsedFile;

export interface UsageHistoryServices {
	db: WebtopDatabase;
	/** The app id the settings of this workspace are kept under. */
	scope: string;
	/** The signed-in user; null while there is none. */
	userId: () => string | null;
}

const CHANNEL = 'webtop-usage-history';

function keyOf(entry: UsedApp | UsedFile): string {
	return 'location' in entry ? entry.location : entry.appId;
}

/** The entries of one user and workspace, shared by the views `forApp` makes. */
class HistoryStore {
	#services: UsageHistoryServices;
	#listeners = new Set<() => void>();
	#channel: BroadcastChannel | null = null;

	constructor(services: UsageHistoryServices) {
		this.#services = services;
		if (typeof BroadcastChannel === 'function') {
			this.#channel = new BroadcastChannel(CHANNEL);
			// Changed in another tab. Which user and workspace it was is not told;
			// reading the list again shows the right one either way.
			this.#channel.onmessage = () => this.#notify();
		}
	}

	async list(kind: HistoryKind): Promise<(UsedApp | UsedFile)[]> {
		const userId = this.#services.userId();
		if (!userId) return [];
		const entries = await this.#services.db.getUserSetting(userId, this.#services.scope, `history.${kind}`);
		return Array.isArray(entries) ? entries : [];
	}

	async add(kind: HistoryKind, entry: UsedApp | UsedFile): Promise<void> {
		const key = keyOf(entry);
		await this.#update([kind], (entries) => [entry, ...entries.filter((e) => keyOf(e) !== key)].slice(0, MAX_HISTORY_ENTRIES));
	}

	async remove(kind: HistoryKind, key: string): Promise<void> {
		await this.#update([kind], (entries) => entries.filter((e) => keyOf(e) !== key));
	}

	async clear(kinds: readonly HistoryKind[]): Promise<void> {
		await this.#update(kinds, () => null);
	}

	watch(listener: () => void): () => void {
		this.#listeners.add(listener);
		return () => { this.#listeners.delete(listener); };
	}

	async #update(kinds: readonly HistoryKind[], change: (entries: (UsedApp | UsedFile)[]) => (UsedApp | UsedFile)[] | null): Promise<void> {
		const userId = this.#services.userId();
		if (!userId) return;
		for (const kind of kinds) {
			await this.#services.db.updateUserSetting(userId, this.#services.scope, `history.${kind}`,
				(value: any) => change(Array.isArray(value) ? value : []));
		}
		this.#notify();
		this.#channel?.postMessage(null);
	}

	#notify(): void {
		for (const listener of [...this.#listeners]) {
			try {
				listener();
			} catch (error) {
				console.error('[Webtop] A listener of the usage history failed:', error);
			}
		}
	}
}

/** `api.history`. An app's own names the app on the files it records. */
export class UsageHistory {
	#store: HistoryStore;
	#appId: string | null;

	constructor(services: UsageHistoryServices | HistoryStore, appId: string | null = null) {
		this.#store = services instanceof HistoryStore ? services : new HistoryStore(services);
		this.#appId = appId;
	}

	/** The same history for an app: `recordOpened` and `recordSaved` name it unless the file names another. */
	forApp(appId: string | null | undefined): UsageHistory {
		return new UsageHistory(this.#store, appId || null);
	}

	/** The entries of a kind, newest first. Throws when they cannot be read. */
	list<K extends HistoryKind>(kind: K): Promise<HistoryEntry<K>[]> {
		return this.#store.list(kind) as Promise<HistoryEntry<K>[]>;
	}

	/** An app was started. The shell does this. */
	recordApp(appId: string): Promise<void> {
		return this.#record('apps', { appId, at: Date.now() });
	}

	/**
	 * A file was opened. The shell records the files it opens in an app; an
	 * app records those it opens by itself (dropped onto its window).
	 */
	recordOpened(file: UsedFileInput): Promise<void> {
		return this.#recordFile('opened', file);
	}

	/**
	 * A file was saved or made. What an app with `editor: true` writes
	 * through `api.content` and `api.cloud` is recorded by the shell.
	 */
	recordSaved(file: UsedFileInput): Promise<void> {
		return this.#recordFile('saved', file);
	}

	/** Takes one entry out: an app by its id, a file by its location. */
	remove(kind: HistoryKind, key: string): Promise<void> {
		return this.#store.remove(kind, key);
	}

	/** Deletes the entries of the kinds; all of them when none is given. */
	clear(kinds: readonly HistoryKind[] = HISTORY_KINDS): Promise<void> {
		return this.#store.clear(kinds);
	}

	/** Calls back whenever an entry came or went, in any tab of this browser; returns the function that ends it. */
	watch(listener: () => void): () => void {
		return this.#store.watch(listener);
	}

	#recordFile(kind: 'opened' | 'saved', file: UsedFileInput): Promise<void> {
		const location = typeof file?.location === 'string' ? file.location : '';
		const repository = location.startsWith('/');
		const name = file?.name || (repository ? location.slice(location.lastIndexOf('/') + 1) : '');
		// Nothing that could be opened again, or be told from another.
		if ((!repository && !isCloudPath(location)) || !name) return Promise.resolve();
		return this.#record(kind, {
			location,
			name: String(name),
			mimeType: String(file.mimeType || ''),
			appId: file.appId || this.#appId,
			at: Date.now(),
		});
	}

	async #record(kind: HistoryKind, entry: UsedApp | UsedFile): Promise<void> {
		try {
			await this.#store.add(kind, entry);
		} catch (error) {
			console.warn('[Webtop] The usage history could not be written:', error);
		}
	}
}
