/**
 * The file types of "New File", in the Content Browser and on the desktop.
 *
 * The Webtop has none of its own: an app declares the types it makes in its
 * app.yml, and both places offer those of every installed app.
 *
 *   extensions:
 *     new-file:
 *       sheet:
 *         title: Sheet
 *         extension: .sheet
 *         mimeType: application/vnd.mintjams.cms.sheet+json
 *         order: 30              # place in the list, lower first
 *         module: new-file.js    # makes the content; without one the file is empty
 *
 * The app decides what a new file holds. Its module is loaded when a file is
 * created, and its default export answers with the function that makes the
 * content:
 *
 *   export default function (ctx) {
 *     return {
 *       async create(file) {},   // -> string (UTF-8), Blob, ArrayBuffer or typed array
 *     };
 *   }
 *
 * `file` is { type, name, folder, mimeType }: the name of the type in
 * app.yml, the full name and the folder of the file about to be created.
 * `ctx` is { api, userId, locale, t(id, params, fallback) }, `t` reading the
 * app's own messages.
 *
 * The module runs in the frame the dialog is in. The desktop's is the shell,
 * which has no import map: a module must be self-contained and cannot import
 * from `@webtop/runtime/`.
 *
 * No file is created when the module fails: an error it throws is shown in
 * the dialog, which stays open.
 */

/** How long a module may take before the creation is given up. */
const CREATE_TIMEOUT_MS = 30000;

export interface NewFileType {
	/** `<app relPath>/<identifier>`. */
	id: string;
	/** The app's folder under apps/, the scope of its messages. */
	relPath: string;
	/** The name of the type in app.yml. */
	name: string;
	title: string;
	/** Appended to the entered name unless it already ends with it. */
	extension: string;
	mimeType: string;
	order: number;
	/** The address of the module from the Webtop's root; '' for an empty file. */
	module: string;
}

/** What the page showing the dialog lends to a module. */
export interface NewFileHost {
	/** The Webtop's root, as seen from this page. */
	rootUrl: string;
	api: any;
	userId: string | null;
	locale: string | null;
}

/**
 * Kept so that a Text Editor or Content Browser package built for an earlier
 * Webtop still loads: the types are declared by the apps now.
 */
export const NEW_FILE_TYPES: any[] = [];

/** The types the installed apps declare, in the order of the list. */
export function newFileTypesOf(apps: any[] | null | undefined): NewFileType[] {
	const types: NewFileType[] = [];
	for (const app of apps || []) {
		for (const declared of app.newFiles || []) {
			const version = app.modified ? `?v=${encodeURIComponent(String(app.modified))}` : '';
			types.push({
				id: `${app.relPath}/${declared.identifier}`,
				relPath: String(app.relPath),
				name: declared.identifier,
				title: declared.title || declared.identifier,
				extension: declared.extension,
				mimeType: declared.mimeType,
				order: declared.order,
				module: declared.module ? `apps/${app.relPath}/${declared.module}${version}` : '',
			});
		}
	}
	return types.sort((a, b) => a.order - b.order || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
}

/** The message id of a type's name, in the bundle of its app; `title` is the fallback. */
export function newFileTitleKey(type: NewFileType): string {
	return `app.${type.relPath}.new-file.${type.name}.title`;
}

/**
 * The content of a new file, as base64 for `createFile`: made by the app that
 * declares the type, or empty when it names no module. An error the app threw
 * is passed on; for any other failure the error has no message (the console
 * has the cause) and the caller says that the file could not be created.
 */
export async function newFileContent(type: NewFileType, file: { name: string; folder: string }, host: NewFileHost): Promise<string> {
	if (!type.module) return '';

	let create: (file: Record<string, string>) => unknown;
	try {
		const module = await withTimeout(import(/* @vite-ignore */ new URL(type.module, host.rootUrl).href));
		const hooks = await withTimeout(Promise.resolve(module.default({
			api: host.api,
			userId: host.userId,
			locale: host.locale,
			t: (id: string, params?: Record<string, unknown>, fallback?: string) =>
				host.api?.i18n?.format(id, params || undefined, fallback, host.locale || undefined, type.relPath) ?? fallback ?? id,
		})));
		if (typeof hooks?.create !== 'function') throw new Error('the module returned no create()');
		create = hooks.create.bind(hooks);
	} catch (error) {
		console.error(`[new-file] The module of ${type.id} could not be loaded:`, error);
		throw new Error('');
	}

	const content = await withTimeout(Promise.resolve(create({ type: type.name, name: file.name, folder: file.folder, mimeType: type.mimeType })));
	const bytes = await bytesOf(content);
	if (!bytes) {
		console.error(`[new-file] ${type.id}: create() returned neither text nor bytes:`, content);
		throw new Error('');
	}
	return base64Of(bytes);
}

/** The entered name with the type's extension appended unless already present. */
export function withExtension(name: string, type: NewFileType): string {
	return name.toLowerCase().endsWith(type.extension.toLowerCase()) ? name : name + type.extension;
}

/**
 * The type of a file as the Webtop knows it. A cloud storage works out a
 * file's type from its name and reports the ones it does not know (a .memo,
 * a .sheet) as plain bytes, which no app opens; for such a file the name
 * decides, by the extensions of the types the apps declare. A type the
 * storage does report is kept.
 */
export function mimeTypeByName(name: string, reported: string | null | undefined): string {
	if (reported && reported !== 'application/octet-stream') return reported;
	const lower = (name || '').toLowerCase();
	// The longest extension first (.min.js before .js); of types with the same
	// one, the first in the list: .xml is an XML document, not a route.
	const type = newFileTypesOf(installedApps())
		.sort((a, b) => b.extension.length - a.extension.length)
		.find((t) => lower.endsWith(t.extension.toLowerCase()));
	return type ? type.mimeType : (reported || 'application/octet-stream');
}

/** The apps the shell lists, from the shell itself or a frame at any depth in it. */
function installedApps(): any[] {
	try {
		for (let w: any = window; ; w = w.parent) {
			if (w.Webtop?.apps) return w.Webtop.apps;
			if (w.parent === w) return [];
		}
	} catch {
		// A page of another origin around this one.
		return [];
	}
}

function withTimeout<T>(promise: Promise<T>): Promise<T> {
	return new Promise<T>((resolve, reject) => {
		const timer = window.setTimeout(() => {
			console.error('[new-file] The module took too long.');
			reject(new Error(''));
		}, CREATE_TIMEOUT_MS);
		promise.then(resolve, reject).finally(() => window.clearTimeout(timer));
	});
}

/** Text or bytes as bytes; null for anything else. Told by kind, not by class: a value may come from another frame. */
async function bytesOf(content: unknown): Promise<Uint8Array | null> {
	if (typeof content === 'string') return new TextEncoder().encode(content);
	if (ArrayBuffer.isView(content)) return new Uint8Array(content.buffer, content.byteOffset, content.byteLength);
	const kind = Object.prototype.toString.call(content);
	if (kind === '[object ArrayBuffer]') return new Uint8Array(content as ArrayBuffer);
	if (kind === '[object Blob]' || kind === '[object File]') return new Uint8Array(await (content as Blob).arrayBuffer());
	return null;
}

function base64Of(bytes: Uint8Array): string {
	let binary = '';
	const CHUNK = 0x8000;
	for (let i = 0; i < bytes.length; i += CHUNK) {
		binary += String.fromCharCode(...bytes.subarray(i, i + CHUNK));
	}
	return btoa(binary);
}
