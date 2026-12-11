/**
 * What an app asks of `instance.open` (and a widget of `widget.open`), and
 * how the shell reads it: the URL of what is opened, and the apps that can
 * open a type. The shell does the opening (index.ts `openRequest`); this
 * module is the part that needs no window.
 *
 * `path` is always a URL:
 *
 *     jcr:///content/docs/readme.md     a node of the caller's workspace
 *     cloud://google/me/<id>            a cloud file or folder (lib/cloud-location.ts)
 *     https://host/LICENSE.md           a file served at a URL, always read-only
 */

import { CLOUD_SCHEME, isCloudPath, parseCloudPath, type CloudLocation } from './cloud-location.js';

/** The scheme of a repository path. */
export const JCR_SCHEME = 'jcr://';

export interface OpenRequest {
	/** The app that opens it. Without one, the shell picks the app (or the user does, with `choose`). */
	appId?: string | null;
	/** What is opened: a URL (see above). Needed unless `appId` is given. */
	path?: string | null;
	/** The type of what is opened; looked up when not given. */
	mimeType?: string | null;
	/** The name of a file served at a URL, when the URL does not tell it (a mail attachment). */
	name?: string | null;
	/** Let the user pick the app from a list. Ignored with `appId`. */
	choose?: boolean;
	/**
	 * The launch options of the app that opens it. The shell reads `readOnly`
	 * and `initialWindowState`, and hands every option to the app.
	 */
	options?: Record<string, unknown> | null;
}

export type OpenFailure = 'no-app' | 'cancelled' | 'not-found' | 'unknown-app';

export type OpenResult =
	| { opened: true; appId: string }
	| { opened: false; reason: 'no-app'; mimeType: string }
	| { opened: false; reason: Exclude<OpenFailure, 'no-app'> };

/** What a request's `path` names. */
export type OpenTarget =
	| { kind: 'repository'; path: string }
	| { kind: 'cloud'; location: string; cloud: CloudLocation }
	| { kind: 'url'; url: string };

/**
 * Reads a request's `path`. Throws a TypeError for a path without a scheme
 * or with one the shell does not know: that is a mistake in the app.
 */
export function parseOpenPath(path: string): OpenTarget {
	if (typeof path !== 'string' || !path) throw new TypeError('open: path must be a URL.');
	if (path.startsWith(JCR_SCHEME)) {
		const rest = path.substring(JCR_SCHEME.length);
		if (!rest.startsWith('/')) throw new TypeError(`open: a jcr URL has no host: ${path}`);
		let decoded = rest;
		try { decoded = decodeURIComponent(rest); } catch { /* as written */ }
		const trimmed = decoded.length > 1 ? decoded.replace(/\/+$/, '') : decoded;
		return { kind: 'repository', path: trimmed || '/' };
	}
	if (isCloudPath(path)) {
		const cloud = parseCloudPath(path);
		if (!cloud) throw new TypeError(`open: not a cloud location: ${path}`);
		return { kind: 'cloud', location: path, cloud };
	}
	if (/^https?:\/\//i.test(path)) {
		return { kind: 'url', url: path };
	}
	throw new TypeError(`open: path must be a URL (jcr:///…, ${CLOUD_SCHEME}…, https://…): ${path}`);
}

/**
 * The location the Content Browser (and the other apps) take: a repository
 * path for `jcr:///…`, anything else as it is. Lets a launch option that names
 * a place take the URL form of `path` too.
 */
export function locationOf(value: string): string {
	if (typeof value !== 'string' || !value.startsWith(JCR_SCHEME)) return value;
	try {
		const target = parseOpenPath(value);
		return target.kind === 'repository' ? target.path : value;
	} catch {
		return value;
	}
}

/** The name at the end of a URL's path, decoded; empty when it has none. */
export function nameOfUrl(url: string): string {
	try {
		const u = new URL(url, 'https://localhost/');
		const last = u.pathname.split('/').filter(Boolean).pop() || '';
		return decodeURIComponent(last);
	} catch {
		return '';
	}
}

/** An app as the choosing reads it. */
export interface OpenableApp {
	id: string;
	editor?: boolean;
	contentTypes?: string[];
	fileHandles?: boolean;
}

/** How an app's `contentTypes` match a type: exactly, through a wildcard (`text/*`), or not. */
export function matchOf(app: OpenableApp, mimeType: string): 'exact' | 'wildcard' | null {
	let match: 'exact' | 'wildcard' | null = null;
	const type = (mimeType || '').toLowerCase();
	for (const pattern of app.contentTypes || []) {
		if (typeof pattern !== 'string') continue;
		const p = pattern.toLowerCase();
		if (p === type) return 'exact';
		if (p === '*/*' || (p.endsWith('/*') && type.startsWith(p.slice(0, -1)))) match = 'wildcard';
	}
	return match;
}

export interface Candidates<A extends OpenableApp> {
	/** The apps that open the type, in the order of their names. */
	apps: A[];
	/** The app the shell opens when it picks, and the one a dialog starts on; null when none is. */
	pick: A | null;
	/** The app a dialog starts on: an exact match, or the only candidate. */
	preselect: A | null;
}

/**
 * The apps that open a type: editors whose `contentTypes` match it, only
 * those that open files through lib/file-handle.ts when `fileHandlesOnly`
 * (a read-only file, a cloud file, a URL file). Ordered by name; the pick is
 * the first exact match, or else the first wildcard match; a dialog starts on
 * the exact match, or on the only candidate.
 */
export function candidatesFor<A extends OpenableApp>(
	apps: A[], mimeType: string, fileHandlesOnly: boolean, nameOf: (app: A) => string, locale?: string,
): Candidates<A> {
	const collator = new Intl.Collator(locale || undefined, { sensitivity: 'base', numeric: true });
	const matched: { app: A; match: 'exact' | 'wildcard'; name: string }[] = [];
	for (const app of apps) {
		if (!app || !app.editor) continue;
		if (fileHandlesOnly && !app.fileHandles) continue;
		const match = matchOf(app, mimeType);
		if (match) matched.push({ app, match, name: nameOf(app) || '' });
	}
	matched.sort((a, b) => collator.compare(a.name, b.name));
	const exact = matched.find((m) => m.match === 'exact') || null;
	const pick = exact || matched[0] || null;
	const preselect = exact || (matched.length === 1 ? matched[0] : null);
	return {
		apps: matched.map((m) => m.app),
		pick: pick ? pick.app : null,
		preselect: preselect ? preselect.app : null,
	};
}
