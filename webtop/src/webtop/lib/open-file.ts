/**
 * Opening apps and files from inside an app, for the code that has no
 * `instance` at hand (the UI components, the modules of an app): the same
 * request as `instance.open` (lib/open-request.ts), made for the window or
 * widget whose frame the code runs in. The shell picks the app for a type,
 * shows the list to choose from over that window, opens a folder in the
 * Content Browser, and answers with an OpenResult. Code that has its
 * instance may call `instance.open` instead; both end in the same place.
 */

import { parseOpenPath, JCR_SCHEME, type OpenRequest, type OpenResult } from './open-request.js';
import { isCloudPath } from './cloud-location.js';

export type { OpenRequest, OpenResult } from './open-request.js';

/** The Content Browser's app id. Its launch options: `initialPath` (the folder shown), `select` (a path selected in it). */
export const CONTENT_BROWSER_APP_ID = '2468cf47-1a30-4053-b80a-9c5486954b08';

/** The Chat app's id. Its launch options: `channelId` or `fileId` (the conversation shown). */
export const CHAT_APP_ID = '32acb962-c97a-41cd-8e9f-7ae0b2e2e85a';

/**
 * The URL `open` takes for a place: a repository path becomes `jcr:///…`
 * (percent-encoded where a URL needs it); a `cloud://` location and a URL
 * stay as they are.
 */
export function openUrlOf(path: string): string {
	if (!path) return path;
	if (path.startsWith(JCR_SCHEME) || isCloudPath(path) || /^https?:\/\//i.test(path)) return path;
	const absolute = path.startsWith('/') ? path : '/' + path;
	return JCR_SCHEME + encodeURI(absolute).replace(/[?#]/g, encodeURIComponent);
}

/** The window or widget whose frame this code runs in, as the shell names it; null in the shell itself. */
function sourceOfFrame(): { kind: 'window' | 'widget'; id: string } | null {
	let frame: HTMLElement | null = null;
	try { frame = window.frameElement as HTMLElement | null; } catch { frame = null; }
	const id = frame?.dataset?.appId;
	if (!frame || !id) return null;
	return { kind: frame.classList.contains('widget-frame') ? 'widget' : 'window', id };
}

/**
 * Asks the shell to open an app or a file, as `instance.open` does, for the
 * window or widget this code runs in. A request that names nothing, or a
 * `path` that is not a URL, rejects with a TypeError.
 */
export function open(request: OpenRequest): Promise<OpenResult> {
	if (!request || (!request.appId && !request.path)) {
		return Promise.reject(new TypeError('open: give appId or path.'));
	}
	// The shell is this window's parent for an app's window or widget, this
	// window itself for the shell's own components. A frame nested in an
	// app's page is neither: what is opened is opened for a window.
	const source = sourceOfFrame();
	if (!source && window.parent !== window) {
		return Promise.reject(new Error('open: only the page of a window or a widget can open apps.'));
	}
	const shell = window.parent as Window & typeof globalThis;
	let copy: OpenRequest;
	try {
		if (request.path) parseOpenPath(request.path);
		// A copy in the shell's realm: the options reach another app's window.
		copy = shell.structuredClone(request);
	} catch (error) {
		return Promise.reject(error instanceof TypeError ? error : new TypeError(`open: ${(error as Error)?.message || error}`));
	}
	return new Promise((resolve, reject) => {
		shell.document.dispatchEvent(new shell.CustomEvent('webtop-open', {
			detail: { request: copy, source, resolve, reject },
		}));
	});
}

/** Whether the result says it opened; a request the shell refused counts as not opened (and is logged). */
async function opened(request: OpenRequest): Promise<boolean> {
	try {
		const result = await open(request);
		return result.opened;
	} catch (error) {
		console.warn('[open-file] The request was refused:', error);
		return false;
	}
}

/**
 * Opens the file in the app for its type (the shell picks it). False when no
 * app opens the type, or when nothing is there. `file` (a FileRef of
 * lib/file-handle.ts) is handed to the app as it is, so an app need not look
 * up a cloud file again.
 */
export function openFileInEditor(path: string | null, mimeType: string | null | undefined, file?: Record<string, unknown> | null): Promise<boolean> {
	if (!path) return Promise.resolve(false);
	return opened({
		path: openUrlOf(path),
		mimeType: mimeType || null,
		...(file ? { options: { file } } : {}),
	});
}

/**
 * Opens the file in the app given by its id: the app gets `path`, `mimeType`
 * (and `file`) as launch options. A singleton app already running is brought
 * to the front and given the file. False when there is no such app.
 */
export function openFileWithApp(appId: string, path: string, mimeType?: string | null, file?: Record<string, unknown> | null): Promise<boolean> {
	return opened({
		appId,
		path: openUrlOf(path),
		mimeType: mimeType || null,
		...(file ? { options: { file } } : {}),
	});
}

/**
 * Opens a Content Browser on the folder the item lies in, with the item
 * selected; a folder is opened itself. False when there is nothing there.
 */
export function revealInContentBrowser(path: string): Promise<boolean> {
	return opened({ appId: CONTENT_BROWSER_APP_ID, path: openUrlOf(path) });
}

/**
 * Opens a conversation in the Chat app: `{ channelId }` or `{ fileId }`. The
 * app is a single window, which is brought to the front and shown the
 * conversation. False when there is no Chat app.
 */
export function openConversationInChat(ref: { channelId?: string; fileId?: string }): Promise<boolean> {
	return openApp(CHAT_APP_ID, ref.channelId ? { channelId: ref.channelId } : { fileId: ref.fileId });
}

/**
 * Launches an app of the Webtop by its id with launch options, which reach
 * its appLaunch, or, for a singleton already running, its window as an
 * `app-reopen` message. False when there is no such app.
 */
export function openApp(appId: string, options?: Record<string, unknown>): Promise<boolean> {
	return opened({ appId, options: options || {} });
}

/**
 * The id of the app in the folder apps/<relPath>, for an API that names an
 * app by its folder (the buttons of a chat card); null when there is none.
 */
export function appIdOf(relPath: string): string | null {
	const apps = ((window.parent as any)?.Webtop?.apps || []) as { id: string; relPath?: string }[];
	return apps.find((a) => a.relPath === relPath)?.id ?? null;
}

/** The address a repository file is served from. */
export function downloadUrl(workspace: string, path: string, attachment = false): string {
	const encoded = path.split('/').map(encodeURIComponent).join('/');
	return `/bin/download.cgi/${encodeURIComponent(workspace)}${encoded}${attachment ? '?attachment' : ''}`;
}
