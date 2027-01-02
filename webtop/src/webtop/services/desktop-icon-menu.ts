/**
 * Items an app adds to the context menu of the desktop's icons, declared in
 * its app.yml:
 *
 *   extensions:
 *     desktop-icon-menu:
 *       open:
 *         title: Transcript
 *         module: browser/menu.js
 *
 * The module is written as one for `content-browser-menu`, and may be the same
 * file: menu() and run() are its hooks, and the context is the one of
 * lib/extension-module.ts. The kind is its own, so that an app says for each
 * place whether its items belong there.
 */
import {
	loadExtensionModule, menuItemsOf, toExtensionItem,
	type ExtensionItem, type ExtensionMenuItem, type ExtensionModuleDeps,
} from '../lib/extension-module.js';

const KIND = 'desktop-icon-menu';
const ACTION_PREFIX = 'ext:';

interface Loaded {
	use: string;
	/** When the app was changed last: an updated app's module is loaded again. */
	version: string;
	hooks: {
		menu?: (selection: ExtensionItem[], folder: string | null) => unknown;
		run?: (id: string, selection: ExtensionItem[], folder: string | null) => unknown;
	};
}

export class DesktopIconMenu {
	#deps: ExtensionModuleDeps;
	#loaded: Loaded[] = [];
	#loading = false;

	constructor(deps: ExtensionModuleDeps) {
		this.#deps = deps;
	}

	/**
	 * Loads the modules the installed apps declare, in the order of the apps.
	 * Nothing waits for it: the menu offers the items from when they are there.
	 * Called again, it takes up an app installed or updated meanwhile, leaves
	 * out one that is gone and tries one that failed once more.
	 */
	async load(): Promise<void> {
		if (this.#loading) return;
		this.#loading = true;
		try {
			const wanted: { use: string; version: string }[] = [];
			for (const app of this.#deps.apps()) {
				for (const extension of app?.extensions || []) {
					if (extension?.kind !== KIND) continue;
					wanted.push({ use: `${app.relPath}/${extension.identifier}`, version: String(app.modified || '') });
				}
			}
			const appsURL = new URL('apps/', document.baseURI).href;
			const loaded = await Promise.all(wanted.map(async ({ use, version }) => {
				const kept = this.#loaded.find((l) => l.use === use && l.version === version);
				if (kept) return kept;
				try {
					const hooks = await loadExtensionModule(this.#deps, appsURL, KIND, use, null, null);
					return hooks ? { use, version, hooks } : null;
				} catch (error) {
					console.warn(`[Webtop] extension ${use} could not be loaded`, error);
					return null;
				}
			}));
			this.#loaded = loaded.filter((l) => l !== null);
		} finally {
			this.#loading = false;
		}
	}

	/** The items for a selection of icons. Synchronous: a menu does not wait. */
	items(selection: any[], folder: string | null): ExtensionMenuItem[] {
		const items: ExtensionMenuItem[] = [];
		for (const { use, hooks } of this.#loaded) {
			if (typeof hooks.menu !== 'function') continue;
			try {
				items.push(...menuItemsOf(hooks.menu(selection.map(toExtensionItem), folder), `${ACTION_PREFIX}${use}:`));
			} catch (error) {
				console.warn(`[Webtop] extension ${use}: menu failed`, error);
			}
		}
		return items;
	}

	/** Whether an action of the menu is an extension's. */
	static isAction(action: string): boolean {
		return action.startsWith(ACTION_PREFIX);
	}

	async run(action: string, selection: any[], folder: string | null): Promise<void> {
		const rest = action.substring(ACTION_PREFIX.length);
		const loaded = this.#loaded.find((l) => rest.startsWith(`${l.use}:`));
		if (!loaded || typeof loaded.hooks.run !== 'function') return;
		try {
			await loaded.hooks.run(rest.substring(loaded.use.length + 1), selection.map(toExtensionItem), folder);
		} catch (error) {
			console.warn(`[Webtop] extension ${loaded.use}: run failed`, error);
		}
	}
}
