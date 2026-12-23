import { WebtopDatabase } from './webtop-database.js';
import { SYSTEM_WORKSPACE } from './workspace-preferences.js';

const WALLPAPER_CURRENT_KEY = 'wallpaper.current';
const DEFAULT_ID = 'default';
/** How many wallpapers of a folder are listed at most. */
const MAX_WALLPAPERS = 200;

/** A wallpaper to choose from. */
export interface WallpaperEntry {
	id: string;
	url: string;
	timestamp: number;
	/** Kept in the system workspace: offered here, but not removed from here. */
	shared: boolean;
}

/**
 * The wallpaper of the desktop, a setting of the workspace. The user's own
 * pictures are files in `/home/users/<user>/wallpapers` of the workspace;
 * those of the system workspace are offered in every workspace as well, since
 * one of them is the wallpaper until another is chosen here.
 *
 * The browser's database holds the setting and where the pictures are, per
 * workspace.
 */
export class WallpaperManager {
	#api;
	#userID;

	/** @param {WebtopAPI} api */
	constructor(api) {
		this.#api = api;
		this.#userID = this.#getUserID();
	}

	#getUserID() {
		return this.#api.context?.currentUser?.id || '*';
	}

	get #scope(): string {
		return WebtopDatabase.workspaceScope(this.#api.workspace);
	}

	get #folder(): string {
		return `/home/users/${this.#userID}/wallpapers`;
	}

	#key(id: string, userID = this.#userID): string {
		return WebtopDatabase.buildKey(userID, this.#scope, id);
	}

	async getCurrentWallpaperID() {
		return await this.#api.db.getUserSetting(this.#userID, this.#scope, WALLPAPER_CURRENT_KEY);
	}

	async setCurrentWallpaperID(id) {
		await this.#api.db.setUserSetting(this.#userID, this.#scope, WALLPAPER_CURRENT_KEY, id);
	}

	async getWallpaperByID(id) {
		return await this.#api.db.get('wallpapers', this.#key(id))
			// Fallback to shared wallpaper
			|| await this.#api.db.get('wallpapers', this.#key(id, '*'));
	}

	/** The chosen wallpaper; the default one when that is gone. */
	async getCurrentWallpaper() {
		const id = await this.getCurrentWallpaperID();
		if (!id) {
			return null;
		}
		return await this.getWallpaperByID(id) || await this.getWallpaperByID(DEFAULT_ID);
	}

	/** Every wallpaper the user can choose here, as the server has them now: the default one first. */
	async listWallpapers(): Promise<WallpaperEntry[]> {
		if (this.#userID !== '*') {
			await this.#syncUserWallpapers();
		}
		const entries: WallpaperEntry[] = [];
		const fallback = await this.#api.db.get('wallpapers', this.#key(DEFAULT_ID, '*'));
		if (fallback?.url) {
			entries.push({ id: DEFAULT_ID, url: fallback.url, timestamp: fallback.timestamp, shared: true });
		}
		for (const { id, record } of await this.#localWallpapers()) {
			if (record.url) entries.push({ id, url: record.url, timestamp: record.timestamp, shared: !!record.shared });
		}
		return entries;
	}

	/**
	 * Ensure a wallpaper is registered in IndexedDB.
	 * If not present, fetches node info from the server and saves it.
	 * Used by the preferences subscription handler when a wallpaper uploaded on
	 * another device arrives via SSE.
	 */
	async ensureWallpaperRegistered(filename: string): Promise<void> {
		if (filename === DEFAULT_ID) return;
		const existing = await this.#api.db.get('wallpapers', this.#key(filename));
		if (existing?.url) return;

		const sources = this.#api.workspace === SYSTEM_WORKSPACE
			? [{ content: this.#api.content, shared: false }]
			: [{ content: this.#api.content, shared: false }, { content: this.#api.systemContent, shared: true }];
		for (const { content, shared } of sources) {
			let node: any = null;
			try {
				node = await content.getNode(`${this.#folder}/${filename}`);
			} catch {
				// Not there; the next one may have it.
			}
			if (node?.downloadUrl) {
				await this.#register(filename, node, shared);
				return;
			}
		}
	}

	async removeWallpaper(id: string): Promise<void> {
		// Delete from server
		try {
			await this.#api.content.deleteNode(`${this.#folder}/${id}`);
		} catch {
			// Node may already be gone; proceed with local removal
		}
		await this.forgetWallpaper(id);
	}

	/** The picture is gone from the server. */
	async forgetWallpaper(id: string): Promise<void> {
		await this.#api.db.delete('wallpapers', this.#key(id));
	}

	/** Uploads a picture to the workspace and makes it the wallpaper. Returns its id. */
	async uploadWallpaper(file: File): Promise<string | null> {
		const content = this.#api.content;
		// In UTC, like every date in a name in the repository: wallpaper_20261223091825964
		const filename = `wallpaper_${new Date().toISOString().replace(/\D/g, '')}`;
		const upload = await content.initiateMultipartUpload();
		await content.appendMultipartUploadData(upload.uploadId, file);
		await content.completeMultipartUpload(upload.uploadId, this.#folder, filename, file.type, true);

		const node = await content.getNode(`${this.#folder}/${filename}`);
		if (!node?.downloadUrl) return null;
		await this.#register(filename, node, false);
		await this.setCurrentWallpaperID(filename);
		await this.applyWallpaper();
		return filename;
	}

	async applyWallpaper(): Promise<void> {
		const wallpaper = await this.getCurrentWallpaper();
		if (!wallpaper?.url) {
			document.body.style.backgroundImage = '';
			return;
		}

		document.body.style.backgroundImage = `url("${wallpaper.url}?t=${wallpaper.timestamp}")`;
		document.body.style.backgroundSize = 'cover';
		document.body.style.backgroundPosition = 'center';
	}

	/** @param setting The wallpaper the server has for this workspace, if any. */
	async init(setting?: string) {
		this.#userID = this.#getUserID();

		// Re-resolve the default wallpaper on every boot. Its download URL is
		// bound to the workspace the webtop is served from, and the record is
		// shared by every user of this browser ('*'). A URL recorded on an
		// earlier boot may point at a workspace the current user cannot read,
		// or one that no longer carries the webtop, so it must not be reused.
		await this.#registerDefaultWallpaper();

		const local = await this.getCurrentWallpaperID();
		const id = setting || local || DEFAULT_ID;
		if (id !== local) {
			await this.setCurrentWallpaperID(id);
		}

		// Sync user wallpapers with server (add new, update changed, remove deleted)
		if (this.#userID !== '*') {
			await this.#syncUserWallpapers();
		}

		await this.applyWallpaper();
	}

	async #register(filename: string, node: any, shared: boolean): Promise<void> {
		await this.#api.db.put('wallpapers', {
			id: this.#key(filename),
			userID: this.#userID,
			url: node.downloadUrl,
			timestamp: node.modified ? new Date(node.modified).getTime() : Date.now(),
			shared,
		});
	}

	/** The user's wallpapers this browser knows of in this workspace, by name. */
	async #localWallpapers(): Promise<{ id: string; record: any }[]> {
		const prefix = this.#key('');
		const all: any[] = await this.#api.db.getAll('wallpapers');
		return all
			.filter((record) => String(record.id).startsWith(prefix))
			.map((record) => ({ id: String(record.id).substring(prefix.length), record }));
	}

	/** The pictures of a workspace, or null when they cannot be listed (the folder may not exist yet). */
	async #serverWallpapers(content: any): Promise<any[] | null> {
		try {
			const connection = await content.listChildren(this.#folder, { first: MAX_WALLPAPERS });
			return connection?.edges?.map((e: any) => e.node).filter((n: any) => n?.name && n.downloadUrl) ?? [];
		} catch {
			return null;
		}
	}

	/**
	 * Full sync of user wallpapers from the server.
	 * - Removes local entries that no longer exist on the server.
	 * - Adds entries that exist on the server but not locally.
	 * - Updates entries whose server-side modified timestamp is newer.
	 */
	async #syncUserWallpapers(): Promise<void> {
		const [own, shared] = await Promise.all([
			this.#serverWallpapers(this.#api.content),
			this.#api.workspace === SYSTEM_WORKSPACE ? [] : this.#serverWallpapers(this.#api.systemContent),
		]);

		// filename -> node; the workspace's own picture goes before a shared one of its name
		const server = new Map<string, { node: any; shared: boolean }>();
		for (const node of shared ?? []) server.set(node.name, { node, shared: true });
		for (const node of own ?? []) server.set(node.name, { node, shared: false });

		const local = new Map((await this.#localWallpapers()).map(({ id, record }) => [id, record]));
		for (const [filename, record] of local) {
			const listed = record.shared ? shared : own;
			if (listed && !server.has(filename)) {
				await this.forgetWallpaper(filename);
			}
		}
		for (const [filename, entry] of server) {
			const record = local.get(filename);
			const modified = entry.node.modified ? new Date(entry.node.modified).getTime() : 0;
			if (!record || record.timestamp !== modified || !!record.shared !== entry.shared || record.url !== entry.node.downloadUrl) {
				await this.#register(filename, entry.node, entry.shared);
			}
		}
	}

	/**
	 * Resolve the default wallpaper and (re)write its shared record.
	 * Looks in the workspace the webtop is served from first — the user is
	 * already reading the webtop there, so that URL is known to be readable —
	 * and falls back to the system workspace. When neither has it, a stale
	 * record is removed rather than left pointing at a dead URL.
	 */
	async #registerDefaultWallpaper() {
		const fullPath = this.#api.context.getFullPath('/assets/wallpapers/wallpaper-default.jpg');
		const key = this.#key(DEFAULT_ID, '*');

		let node: any = null;
		for (const contentService of [this.#api.content, this.#api.systemContent]) {
			try {
				node = await contentService.getNode(fullPath);
			} catch {
				node = null;
			}
			if (node?.downloadUrl) break;
		}

		if (!node?.downloadUrl) {
			console.warn('Default wallpaper not found:', fullPath);
			await this.#api.db.delete('wallpapers', key);
			return;
		}

		const timestamp = node.modified ? new Date(node.modified).getTime() : Date.now();
		await this.#api.db.put('wallpapers', {
			id: key,
			userID: '*',
			url: node.downloadUrl,
			timestamp,
		});
	}
}
