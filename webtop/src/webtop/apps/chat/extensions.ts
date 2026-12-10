/**
 * What other apps add to Chat: buttons in the header of a conversation.
 *
 * An app declares them in its app.yml, each a module of the app:
 *
 *     extensions:
 *       chat:
 *         call:
 *           title: Video call            # for the person who reads app.yml
 *           module: chat-extension.js    # inside the app directory
 *
 * The server hands the declaration to the shell with the app
 * (`App.extensions`: kind `chat`, identifier, title, module). Chat loads each
 * module once and calls its default export with a context; it answers with
 * hooks, both optional:
 *
 *     export default function (ctx) {
 *         return {
 *             // [{ id, label, icon }] for the conversation shown; synchronous
 *             actions(conversation) { … },
 *             // a button was pressed
 *             async run(id, conversation) { … },
 *         };
 *     }
 *
 * `conversation` is what Chat shows: `kind` (public, private, dm, file),
 * `channelId` or `fileId`, `title`, `peerId` (the other user of a dm) and
 * `archived`. The context (`ctx`) carries `api` (the app's `instance.api`),
 * `userId`, `locale`, `t(id, params, fallback)` — a message of the declaring
 * app's own bundles — and `openApp(options)`, which opens the declaring app
 * with launch options.
 *
 * Hooks hand back data; Chat draws it. A button's icon is a Bootstrap icon
 * class (`bi-*`); an extension shows at most MAX_ACTIONS buttons. A module
 * that cannot be loaded, or a hook that throws, is logged and left out: Chat
 * works the same without it.
 */

export interface ChatExtensionConversation {
	kind: 'public' | 'private' | 'dm' | 'file';
	channelId?: string;
	fileId?: string;
	title: string;
	peerId?: string | null;
	archived: boolean;
}

/** A button an extension shows in the header of a conversation. */
export interface ChatExtensionAction {
	/** The extension: `<app relPath>/<name>`. */
	key: string;
	/** The button within the extension. */
	id: string;
	label: string;
	icon: string;
}

interface Hooks {
	actions?: (conversation: ChatExtensionConversation) => unknown;
	run?: (id: string, conversation: ChatExtensionConversation) => unknown;
}

interface Loaded {
	key: string;
	hooks: Hooks;
}

export interface ChatExtensionDeps {
	/** The installed apps, as the shell lists them. */
	apps: () => any[];
	api: any;
	userId: string;
	locale: () => string;
	/** Opens an app by its id with launch options. */
	openApp: (appId: string, options: Record<string, unknown>) => void;
}

const KIND = 'chat';
const MAX_ACTIONS = 3;

export class ChatExtensions {
	#deps: ChatExtensionDeps;
	#loaded: Loaded[] = [];

	constructor(deps: ChatExtensionDeps) {
		this.#deps = deps;
	}

	/** Loads the modules of every installed app that declares a Chat extension. */
	async load(): Promise<void> {
		const loaded: Loaded[] = [];
		for (const app of this.#deps.apps()) {
			for (const declared of (app.extensions || []) as any[]) {
				if (declared.kind !== KIND) continue;
				const key = `${app.relPath}/${declared.identifier}`;
				try {
					const hooks = await this.#instantiate(app, declared);
					if (hooks) loaded.push({ key, hooks });
				} catch (e) {
					console.warn(`[Chat] The extension ${key} could not be loaded:`, e);
				}
			}
		}
		this.#loaded = loaded;
	}

	async #instantiate(app: any, declared: any): Promise<Hooks | null> {
		const relPath = String(app.relPath);
		const version = app.modified ? `?v=${encodeURIComponent(String(app.modified))}` : '';
		const url = new URL(`../${relPath}/${declared.module}${version}`, document.baseURI).href;
		const module = await import(/* @vite-ignore */ url);
		if (typeof module.default !== 'function') {
			throw new Error('the module has no default function');
		}
		const deps = this.#deps;
		const hooks = await module.default({
			api: deps.api,
			userId: deps.userId,
			get locale() { return deps.locale(); },
			t: (id: string, params?: Record<string, unknown>, fallback?: string) => {
				const i18n = deps.api?.i18n;
				if (!i18n || typeof i18n.format !== 'function') return fallback ?? id;
				return i18n.format(id, params || undefined, fallback, undefined, relPath);
			},
			openApp: (options?: Record<string, unknown>) => deps.openApp(String(app.id), options || {}),
		});
		return hooks && typeof hooks === 'object' ? hooks as Hooks : null;
	}

	/** The buttons the extensions show for the conversation. */
	actions(conversation: ChatExtensionConversation | null): ChatExtensionAction[] {
		if (!conversation) return [];
		const out: ChatExtensionAction[] = [];
		for (const { key, hooks } of this.#loaded) {
			if (typeof hooks.actions !== 'function') continue;
			let given: unknown;
			try {
				given = hooks.actions({ ...conversation });
			} catch (e) {
				console.warn(`[Chat] The extension ${key} failed to list its buttons:`, e);
				continue;
			}
			if (!Array.isArray(given)) continue;
			for (const a of given.slice(0, MAX_ACTIONS)) {
				if (!a || typeof a !== 'object' || typeof a.id !== 'string' || !a.id || typeof a.label !== 'string') continue;
				const icon = typeof a.icon === 'string' && /^bi-[a-z0-9-]+$/.test(a.icon) ? a.icon : 'bi-puzzle';
				out.push({ key, id: a.id, label: a.label, icon });
			}
		}
		return out;
	}

	/** A button was pressed. */
	async run(action: ChatExtensionAction, conversation: ChatExtensionConversation): Promise<void> {
		const loaded = this.#loaded.find((l) => l.key === action.key);
		if (!loaded || typeof loaded.hooks.run !== 'function') return;
		try {
			await loaded.hooks.run(action.id, { ...conversation });
		} catch (e) {
			console.warn(`[Chat] The extension ${action.key} failed:`, e);
		}
	}
}
