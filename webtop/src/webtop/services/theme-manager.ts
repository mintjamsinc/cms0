import { WebtopAPI } from './webtop-api.js';
import { broadcastToFrames } from './frame-broadcast.js';
import { WebtopDatabase } from './webtop-database.js';

const THEME_KEY = 'theme.mode';

/**
 * The theme of the Webtop, a setting of the workspace. The browser's database
 * holds a copy, for when the server cannot be asked.
 */
export class ThemeManager {
	#api: WebtopAPI;
	#mode: string;
	#userID: string;

	constructor(api: WebtopAPI) {
		this.#api = api;
		this.#userID = this.#getUserID;
	}

	get currentTheme(): string {
		return document.documentElement.dataset.theme;
	}

	get #getUserID(): string {
		return this.#api.context?.currentUser?.id || '*';
	}

	get #scope(): string {
		return WebtopDatabase.workspaceScope(this.#api.workspace);
	}

	async getThemeSetting(): Promise<string> {
		const value = await this.#api.db.getUserSetting(this.#userID, this.#scope, THEME_KEY);
		return value || 'auto';
	}

	async setThemeSetting(mode: string): Promise<void> {
		mode = mode || 'auto';
		await this.#api.db.setUserSetting(this.#userID, this.#scope, THEME_KEY, mode);
		this.#mode = mode;
	}

	async applyTheme(): Promise<void> {
		let newTheme;
		if (this.#mode === 'auto') {
			const hour = new Date().getHours();
			newTheme = (hour >= 19 || hour < 6) ? 'dark' : 'light';
		} else {
			newTheme = this.#mode;
		}

		if (this.currentTheme != newTheme) {
			document.documentElement.dataset.theme = newTheme;
			document.dispatchEvent(new CustomEvent('theme-changed', { detail: { theme: newTheme } }));
			broadcastToFrames({ type: 'theme-changed', theme: newTheme });
		}
	}

	/** @param setting The theme the server has for this workspace, if any. */
	async init(setting?: string) {
		this.#userID = this.#getUserID;
		if (setting) {
			await this.setThemeSetting(setting);
		} else {
			this.#mode = await this.getThemeSetting();
		}
		this.applyTheme();
	}
}
