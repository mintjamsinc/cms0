// What other apps do when a file is opened in an editor.
//
// An app declares in its app.yml that it turns some files into text, by the
// editor it adds this to and a name of its own:
//
//   extensions:
//     text-editor:
//       read:
//         title: Transcript
//         module: editor/open.js
//
// It is in force wherever the app is installed; there is nothing to turn on.
// The module is loaded into the editor's frame the first time files are
// dropped on it, or when a launch names it. Its default export is called once
// with a context and answers with two hooks:
//
//   export default function (ctx) {
//     return {
//       async offer(files) {},   // -> { files, message, choiceLabel, choices, start } | null
//       async open(file, { choice, progress, signal }) {},   // -> { name, mimeType, content, note }
//     };
//   }
//
// An extension hands back data only; the editor draws the question, the
// progress and the failures. What is to be read by a person is handed over as
// the id of a message and its values, not as a finished string, so that the
// editor can show it in another language while it is on the screen.
//
// Nothing here may stop the editor: an extension that fails to load, throws or
// does not answer in time is logged and left out of that one question.

import { openFileHandle, type FileHandleApi, type FileRef } from './file-handle.js';

/** How long loading an extension and asking it may take before the editor goes on without it. */
const OFFER_TIMEOUT_MS = 5000;
const MAX_CHOICES = 50;
const MAX_TEXT = 1000;
const MAX_DETAIL = 4000;

/**
 * Words for a person: the id of a message in the extension's own app with its
 * values, or a literal that is the same in every language (a product's name).
 */
export interface OpenActionText {
	/** The app whose messages have the id (its relPath). */
	app: string;
	id: string | null;
	params: Record<string, any> | null;
	/** Shown when no message has the id, and the text itself when there is no id. */
	literal: string;
}

/** A file as an extension sees it. */
export interface OpenActionFile {
	name: string;
	mimeType: string;
	size: number | null;
	/** The repository path; null for a file of cloud storage or of the user's computer. */
	path: string | null;
	/** The bytes, wherever the file lies. */
	blob(): Promise<Blob>;
}

export interface OpenActionChoice {
	/** Null when the extension left nothing to choose. */
	id: string | null;
	label: OpenActionText;
	selected: boolean;
}

/** What one extension offers to do with the files of a group. */
export interface OpenActionOffer {
	/** `<app relPath>/<name>`. */
	use: string;
	title: OpenActionText;
	message: OpenActionText | null;
	choiceLabel: OpenActionText | null;
	start: OpenActionText | null;
	choices: OpenActionChoice[];
}

/** Files that the same extensions take, and so are asked about together. */
export interface OpenActionGroup {
	files: OpenActionFile[];
	offers: OpenActionOffer[];
}

export interface OpenActionProgress {
	message: OpenActionText | null;
	/** 0 to 1, or null when the extension cannot tell. */
	ratio: number | null;
}

export interface OpenActionResult {
	name: string;
	/** Empty when the extension gave none: the editor goes by the name. */
	mimeType: string;
	content: string;
	/** What the person has to know of a file that was opened, such as a part that is missing. */
	note: { display: OpenActionText; detail: string } | null;
}

/** What a launch asks for (`options.openAction`): files to open with an extension, without a question. */
export interface OpenActionLaunch {
	use: string;
	choice?: string | null;
	/** `path` is a URL, `jcr:///…` or `cloud://…`, as in `instance.open`. */
	files: { path: string; name?: string | null; mimeType?: string | null }[];
}

/** An extension could not open a file. */
export class OpenActionError extends Error {
	/** The reason as the extension words it; null when it gave none. */
	readonly display: OpenActionText | null;
	/** What only the one who looks into it can use, as the extension gave it. */
	readonly detail: string;
	constructor(message: string, display: OpenActionText | null, detail: string) {
		super(message);
		this.name = 'OpenActionError';
		this.display = display;
		this.detail = detail;
	}
}

/** What the editor lends the host. */
export interface OpenActionHostDeps {
	/** instance.api of the editor's window. */
	api: any;
	userId: string | null;
	locale: () => string | null;
	/** The installed apps (window.parent.Webtop.apps). */
	apps: () => any[];
}

interface Hooks {
	offer?: (files: OpenActionFile[]) => any;
	open?: (file: OpenActionFile, context: { choice: string | null; progress: (value: any) => void; signal: AbortSignal }) => any;
}

interface Declared {
	use: string;
	app: any;
	module: string;
	title: OpenActionText;
}

function timeout<T>(promise: Promise<T>, ms: number): Promise<T> {
	return new Promise<T>((resolve, reject) => {
		const timer = window.setTimeout(() => reject(new Error('timed out')), ms);
		promise.then(
			(value) => { window.clearTimeout(timer); resolve(value); },
			(error) => { window.clearTimeout(timer); reject(error); },
		);
	});
}

/** The values of a message: only what a message can format, so that nothing of the extension's stays referenced. */
function paramsOf(value: any): Record<string, any> | null {
	if (!value || typeof value !== 'object') return null;
	const params: Record<string, any> = {};
	for (const [key, v] of Object.entries(value)) {
		if (typeof v === 'number' || typeof v === 'boolean') params[key] = v;
		else if (typeof v === 'string') params[key] = v.substring(0, MAX_TEXT);
	}
	return params;
}

/** A text as an extension gives it (`{ id, params, fallback }`, or a string); null when it is none. */
function textOf(value: any, app: string): OpenActionText | null {
	if (typeof value === 'string') {
		return value ? { app, id: null, params: null, literal: value.substring(0, MAX_TEXT) } : null;
	}
	if (!value || typeof value !== 'object' || typeof value.id !== 'string' || !value.id) return null;
	return {
		app,
		id: value.id,
		params: paramsOf(value.params),
		literal: typeof value.fallback === 'string' ? value.fallback.substring(0, MAX_TEXT) : value.id,
	};
}

/** What an extension says of a file it opened, in the shape of its errors (`{ display, detail }`). */
function noteOf(value: any, app: string): OpenActionResult['note'] {
	const display = textOf(value?.display, app);
	return display ? { display, detail: typeof value.detail === 'string' ? value.detail.substring(0, MAX_DETAIL) : '' } : null;
}

/** A name as a file can have it: without what would make it a path. */
function plainName(value: unknown): string {
	return typeof value === 'string' ? value.replace(/[\\/]/g, '_').trim() : '';
}

/** A file of the repository or of cloud storage, as an extension sees it. */
export function openActionFileOfRef(api: FileHandleApi, ref: FileRef, mimeType: string): OpenActionFile {
	const location = ref.location || '';
	return {
		name: ref.name || location.substring(location.lastIndexOf('/') + 1),
		mimeType,
		size: ref.size ?? null,
		path: ref.kind === 'repository' ? location : null,
		async blob() {
			const handle = await openFileHandle(api, { path: location, file: ref });
			const response = await handle.read();
			if (!response.ok) throw new Error(`HTTP ${response.status}`);
			return response.blob();
		},
	};
}

/** A file of the user's computer, as an extension sees it. */
export function openActionFileOfLocal(file: File, mimeType: string): OpenActionFile {
	return { name: file.name, mimeType, size: file.size, path: null, blob: () => Promise.resolve(file) };
}

export class OpenActionHost {
	private kind: string;
	private deps: OpenActionHostDeps;
	/** use -> its hooks. One that could not be loaded is not kept, so it is tried again. */
	private loaded = new Map<string, Promise<Hooks>>();

	/** `kind` is the editor's key under `extensions` in app.yml, such as `text-editor`. */
	constructor(kind: string, deps: OpenActionHostDeps) {
		this.kind = kind;
		this.deps = deps;
	}

	/** Whether any installed app declares something for this editor. */
	get available(): boolean {
		return this.declared().length > 0;
	}

	/**
	 * Asks every extension about files and sorts the files by who takes them.
	 * Files that no extension takes are in none of the groups.
	 */
	async offers(files: OpenActionFile[]): Promise<OpenActionGroup[]> {
		const answers = await this.ask(this.declared(), files);
		if (answers.length === 0) return [];
		const groups = new Map<string, { files: OpenActionFile[]; takers: Declared[] }>();
		for (const file of files) {
			const takers = answers.filter((a) => a.files.includes(file)).map((a) => a.declared);
			if (takers.length === 0) continue;
			const key = takers.map((t) => t.use).join(' ');
			const group = groups.get(key);
			if (group) group.files.push(file); else groups.set(key, { files: [file], takers });
		}
		const result: OpenActionGroup[] = [];
		for (const group of groups.values()) {
			// An extension words its question for the files it takes ("3 pictures").
			// Where another one took some of them only, the group is smaller than
			// that, and the extensions are asked again about the group alone.
			const whole = answers.filter((a) => group.takers.includes(a.declared));
			const fits = whole.every((a) => a.files.length === group.files.length);
			const offers = fits ? whole : await this.ask(group.takers, group.files);
			if (offers.length > 0) result.push({ files: group.files, offers: offers.map((a) => a.offer) });
		}
		return result;
	}

	/** What the title of an extension is, for a launch that asks no question; null when no installed app declares it. */
	titleOf(use: string): OpenActionText | null {
		return this.declared().find((d) => d.use === use)?.title || null;
	}

	/**
	 * Has an extension open one file. Rejects with an OpenActionError when it
	 * cannot, and with the signal's reason as soon as the signal is aborted,
	 * whether or not the extension stops for it.
	 */
	async open(use: string, file: OpenActionFile, options: {
		choice: string | null;
		signal: AbortSignal;
		progress: (progress: OpenActionProgress) => void;
	}): Promise<OpenActionResult> {
		const { signal } = options;
		signal.throwIfAborted();
		const declared = this.declared().find((d) => d.use === use);
		if (!declared) throw new OpenActionError(`No installed app declares ${use}.`, null, '');
		const relPath = declared.app.relPath;
		let stop = () => { /* set below */ };
		const aborted = new Promise<never>((_resolve, reject) => {
			stop = () => reject(signal.reason);
			signal.addEventListener('abort', stop, { once: true });
		});
		let settled = false;
		try {
			const work = (async () => {
				const hooks = await this.hooksOf(declared);
				if (typeof hooks.open !== 'function') throw new Error('the extension has no open()');
				return hooks.open(file, {
					choice: options.choice,
					signal,
					progress: (value: any) => {
						// What a call that is over still reports belongs to no dialog.
						if (settled || signal.aborted) return;
						const ratio = typeof value?.ratio === 'number' && Number.isFinite(value.ratio) ?
							Math.min(1, Math.max(0, value.ratio)) :
							null;
						options.progress({ message: textOf(value?.message, relPath), ratio });
					},
				});
			})();
			const result = await Promise.race([work, aborted]);
			if (!result || typeof result.content !== 'string') {
				throw new Error('open() returned no content');
			}
			return {
				name: plainName(result.name) || file.name.replace(/\.[^.]+$/, '') + '.txt',
				mimeType: typeof result.mimeType === 'string' ? result.mimeType : '',
				content: result.content,
				note: noteOf(result.note, relPath),
			};
		} catch (error: any) {
			if (signal.aborted) throw signal.reason;
			const display = textOf(error?.display, relPath);
			const detail = typeof error?.detail === 'string' ? error.detail : '';
			const message = String(error?.message || error || '');
			// What an extension words itself is an answer; anything else is a fault of its.
			if (!display) console.warn(`[${this.kind}] extension ${use}: open failed`, error);
			throw new OpenActionError(message, display, (detail || (display ? '' : message)).substring(0, MAX_DETAIL));
		} finally {
			settled = true;
			signal.removeEventListener('abort', stop);
		}
	}

	// ---------------------------------------------------------------------

	private declared(): Declared[] {
		const found: Declared[] = [];
		for (const app of this.deps.apps()) {
			for (const extension of app?.extensions || []) {
				if (extension?.kind !== this.kind) continue;
				const name = String(extension.identifier);
				found.push({
					use: `${app.relPath}/${name}`,
					app,
					module: String(extension.module),
					title: {
						app: app.relPath,
						id: `app.${app.relPath}.${this.kind}.${name}.title`,
						params: null,
						literal: String(extension.title || app.title || name),
					},
				});
			}
		}
		return found;
	}

	/** Asks extensions about files side by side; those that take none, or do not answer, are left out. */
	private async ask(extensions: Declared[], files: OpenActionFile[]): Promise<{ declared: Declared; files: OpenActionFile[]; offer: OpenActionOffer }[]> {
		const answers = await Promise.all(extensions.map(async (declared) => {
			try {
				return await timeout((async () => {
					const hooks = await this.hooksOf(declared);
					if (typeof hooks.offer !== 'function') return null;
					return this.offerOf(declared, files, await hooks.offer(files.slice()));
				})(), OFFER_TIMEOUT_MS);
			} catch (error) {
				console.warn(`[${this.kind}] extension ${declared.use}: offer failed`, error);
				return null;
			}
		}));
		return answers.filter((a) => a !== null);
	}

	private offerOf(declared: Declared, files: OpenActionFile[], value: any) {
		if (!value || typeof value !== 'object') return null;
		const taken = Array.isArray(value.files) ? files.filter((f) => value.files.includes(f)) : files.slice();
		if (taken.length === 0) return null;
		const relPath = declared.app.relPath;
		const choices: OpenActionChoice[] = [];
		for (const choice of Array.isArray(value.choices) ? value.choices.slice(0, MAX_CHOICES) : []) {
			if (!choice || typeof choice.id !== 'string' || !choice.id) continue;
			choices.push({
				id: choice.id,
				label: textOf(choice.label, relPath) || { app: relPath, id: null, params: null, literal: choice.id },
				selected: choice.selected === true,
			});
		}
		const offer: OpenActionOffer = {
			use: declared.use,
			title: declared.title,
			message: textOf(value.message, relPath),
			choiceLabel: textOf(value.choiceLabel, relPath),
			start: textOf(value.start, relPath),
			choices: choices.length > 0 ? choices : [{ id: null, label: declared.title, selected: true }],
		};
		return { declared, files: taken, offer };
	}

	private hooksOf(declared: Declared): Promise<Hooks> {
		let promise = this.loaded.get(declared.use);
		if (!promise) {
			promise = this.load(declared);
			this.loaded.set(declared.use, promise);
			promise.catch(() => { this.loaded.delete(declared.use); });
		}
		return promise;
	}

	private async load(declared: Declared): Promise<Hooks> {
		const { app } = declared;
		const relPath = app.relPath;
		const version = app.modified ? `?v=${encodeURIComponent(String(app.modified))}` : '';
		const url = new URL(`../${relPath}/${declared.module}${version}`, document.baseURI).href;
		const module = await import(/* @vite-ignore */ url);
		if (typeof module.default !== 'function') throw new Error('the module has no default function');
		const deps = this.deps;
		const hooks = await module.default({
			api: deps.api,
			userId: deps.userId,
			get locale() { return deps.locale(); },
			t: (id: string, params?: Record<string, unknown>, fallback?: string) => {
				const i18n = deps.api?.i18n;
				if (!i18n || typeof i18n.format !== 'function') return fallback ?? id;
				return i18n.format(id, params || undefined, fallback, undefined, relPath);
			},
		});
		if (!hooks || typeof hooks !== 'object') throw new Error('the module returned no hooks');
		return hooks;
	}
}
