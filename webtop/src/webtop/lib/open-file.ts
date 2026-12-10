/**
 * Opening apps and files from inside an app: an app by its id (the UUID of
 * its app.yml `identifier`), a repository file in the editor registered for
 * its type, a folder in the Content Browser. All go through the shell, which
 * owns the windows, with the `open-app` and `open-file-with-app` messages; this
 * module is the one place that writes them.
 */

interface ShellApp {
	id: string;
	relPath?: string;
	editor?: boolean;
	contentTypes?: string[];
	/** The app opens files through lib/file-handle.ts: cloud files and URL files too. */
	fileHandles?: boolean;
}

/** The Content Browser's app id. Its launch options: `initialPath` (the folder shown), `select` (a path selected in it). */
export const CONTENT_BROWSER_APP_ID = '2468cf47-1a30-4053-b80a-9c5486954b08';

/** The Chat app's id. Its launch options: `channelId` or `fileId` (the conversation shown). */
export const CHAT_APP_ID = '32acb962-c97a-41cd-8e9f-7ae0b2e2e85a';

function shellApps(): ShellApp[] {
	return ((window.parent as any)?.Webtop?.apps || []) as ShellApp[];
}

/** The editor registered for the type ("text/*" matches any text type), or null. */
export function findEditorForMimeType(mimeType: string | null | undefined): ShellApp | null {
	const type = mimeType || '';
	for (const app of shellApps()) {
		if (!app.editor) continue;
		for (const pattern of app.contentTypes || []) {
			if (pattern.endsWith('/*') ? type.startsWith(pattern.slice(0, -1)) : pattern === type) {
				return app;
			}
		}
	}
	return null;
}

/**
 * Opens the file in its editor. False when no editor is registered for its
 * type. `file` (a FileRef of lib/file-handle.ts) names a cloud file or a URL
 * file; only an editor with `fileHandles` takes one, and false is returned
 * when the editor found has none.
 */
export function openFileInEditor(path: string | null, mimeType: string | null | undefined, file?: Record<string, unknown> | null): boolean {
	const editor = findEditorForMimeType(mimeType);
	if (!editor) return false;
	if (file && !editor.fileHandles) return false;
	return openFileWithApp(editor.id, path, mimeType, file);
}

/**
 * Opens the file in the app given by its id: the app gets `path`, `mimeType`
 * and `file` as launch options. `file` (a FileRef of lib/file-handle.ts) names
 * a cloud file or a URL file instead of a repository path. A singleton app
 * already running is brought to the front and given the file. False when
 * there is no such app.
 */
export function openFileWithApp(appId: string, path: string | null, mimeType: string | null | undefined, file?: Record<string, unknown> | null): boolean {
	if (!shellApps().some((a) => a.id === appId)) return false;
	window.parent.postMessage({
		type: 'open-file-with-app',
		appId,
		filePath: path,
		mimeType: mimeType || '',
		...(file ? { file } : {}),
	}, window.location.origin);
	return true;
}

/**
 * Opens a Content Browser on the folder the item lies in, with the item
 * selected; a folder is opened itself. False when there is no Content Browser.
 */
export function revealInContentBrowser(path: string, isCollection = false): boolean {
	const index = path.lastIndexOf('/');
	const parent = index > 0 ? path.substring(0, index) : '/';
	return openApp(CONTENT_BROWSER_APP_ID, isCollection ? { initialPath: path } : { initialPath: parent, select: path });
}

/**
 * Opens a conversation in the Chat app: `{ channelId }` or `{ fileId }`. The
 * app is a single window, which is brought to the front and shown the
 * conversation. False when there is no Chat app.
 */
export function openConversationInChat(ref: { channelId?: string; fileId?: string }): boolean {
	return openApp(CHAT_APP_ID, ref.channelId ? { channelId: ref.channelId } : { fileId: ref.fileId });
}

/**
 * Launches an app of the Webtop by its id with launch options, which reach
 * its appLaunch, or, for a singleton already running, its window as an
 * `app-reopen` message. False when there is no such app.
 */
export function openApp(appId: string, options?: Record<string, unknown>): boolean {
	if (!shellApps().some((a) => a.id === appId)) return false;
	window.parent.postMessage({ type: 'open-app', appId, options: options || {} }, window.location.origin);
	return true;
}

/** The id of the app in the folder apps/<relPath>, for an API that names an app by its folder; null when there is none. */
export function appIdOf(relPath: string): string | null {
	return shellApps().find((a) => a.relPath === relPath)?.id ?? null;
}

/** The address a repository file is served from. */
export function downloadUrl(workspace: string, path: string, attachment = false): string {
	const encoded = path.split('/').map(encodeURIComponent).join('/');
	return `/bin/download.cgi/${encodeURIComponent(workspace)}${encoded}${attachment ? '?attachment' : ''}`;
}
