/**
 * What the places that take extensions share: loading the module an app
 * declares under `extensions` in its app.yml, the context it is given, and the
 * form in which its answers are taken. The Content Browser
 * (apps/content-browser/extensions.ts) and the desktop
 * (services/desktop-icon-menu.ts) use it, so a module written for the one
 * works in the other.
 */
import type { OpenRequest, OpenResult } from './open-request.js';

const TONES = ['neutral', 'info', 'success', 'warning', 'danger'];
const MAX_QUESTION_BUTTONS = 4;
const MAX_TEXT = 1000;
/**
 * Schemes ctx.launch() never hands on: those that would load or run
 * something in this browser instead of starting an app on the computer.
 */
const NOT_LAUNCHED = ['http', 'https', 'javascript', 'data', 'blob', 'file', 'about', 'vbscript', 'filesystem', 'ftp', 'ws', 'wss'];

/** A file or folder as an extension is shown it. */
export interface ExtensionItem {
	path: string;
	name: string;
	isCollection: boolean;
	mimeType: string | null;
	modified: string | null;
	lockOwner: string | null;
	/** The state this extension gave the item last (menu() decides by it). */
	state?: ExtensionState | null;
}

export interface ExtensionState {
	label: string;
	tone: string;
	title?: string;
}

export interface ExtensionMenuItem {
	id: string;
	label: string;
	icon?: string;
	danger?: boolean;
	/** Shown, and cannot be chosen. */
	disabled?: boolean;
}

/** A question an extension asks through ctx.ask(), as the dialog draws it. */
export interface ExtensionQuestion {
	title: string;
	message: string;
	/** A second paragraph, smaller. */
	detail?: string;
	/** A Bootstrap icon class (bi-*) before the title. */
	icon?: string;
	tone: string;
	buttons: ExtensionQuestionButton[];
}

export interface ExtensionQuestionButton {
	id: string;
	label: string;
	primary: boolean;
	danger: boolean;
	disabled: boolean;
}

/** What the place lends the modules it loads. */
export interface ExtensionModuleDeps {
	api: any;
	userId: string | null;
	locale: () => string | null;
	/** The installed apps (Webtop.apps). */
	apps: () => any[];
	/** Opens an app by its id with launch options. */
	openApp: (appId: string, options: Record<string, unknown>) => void;
	/** Opens an app or a file (lib/open-file.ts `open`). */
	open: (request: OpenRequest) => Promise<OpenResult>;
	openFolder: (path: string) => void;
	select: (paths: string[]) => void;
	/** `app` is the app whose extension speaks. */
	notify: (text: string, tone: string, app: any) => void;
	/** Shows a question in a dialog; the id of the button pressed, or null when it was closed. */
	ask: (question: ExtensionQuestion) => Promise<string | null>;
	/** Hands an address to the computer, which starts the app registered for its scheme. */
	launch: (url: string) => void;
	/** Shows the files as they are now. */
	refresh: () => void;
}

export function tone(value: unknown): string {
	return typeof value === 'string' && TONES.includes(value) ? value : 'neutral';
}

function text(value: unknown): string {
	return typeof value === 'string' ? value.substring(0, MAX_TEXT) : '';
}

/** What ctx.ask() was given, as the dialog takes it; null when it asks nothing that can be answered. */
function questionOf(value: any): ExtensionQuestion | null {
	if (!value || typeof value !== 'object') return null;
	const buttons = (Array.isArray(value.buttons) ? value.buttons : [])
		.filter((b: any) => b && typeof b.id === 'string' && b.id && typeof b.label === 'string' && b.label)
		.slice(0, MAX_QUESTION_BUTTONS)
		.map((b: any) => ({
			id: b.id,
			label: text(b.label),
			primary: b.primary === true,
			danger: b.danger === true,
			disabled: b.disabled === true,
		}));
	if (buttons.length === 0) return null;
	const message = text(value.message);
	const title = text(value.title);
	if (!message && !title) return null;
	return {
		title,
		message,
		detail: text(value.detail) || undefined,
		icon: typeof value.icon === 'string' && /^bi-[a-z0-9-]+$/.test(value.icon) ? value.icon : undefined,
		tone: tone(value.tone),
		buttons,
	};
}

/** The address ctx.launch() was given, when it names a scheme of an app on the computer; null otherwise. */
function launchable(value: unknown): string | null {
	if (typeof value !== 'string') return null;
	const match = /^([A-Za-z][A-Za-z0-9+.-]*):/.exec(value);
	if (!match) return null;
	return NOT_LAUNCHED.includes(match[1].toLowerCase()) ? null : value;
}

/**
 * Starts an app on the computer (ctx.launch): the address is handed to a
 * hidden frame, so that this page stays where it is, and the browser asks the
 * user whether to open the app. A navigation to another scheme is handed out
 * and never loads, so the frame keeps nothing of the address.
 */
export function handToComputer(url: string): void {
	let frame = document.getElementById('ext-launcher') as HTMLIFrameElement | null;
	if (!frame) {
		frame = document.createElement('iframe');
		frame.id = 'ext-launcher';
		frame.setAttribute('aria-hidden', 'true');
		frame.tabIndex = -1;
		frame.style.display = 'none';
		document.body.appendChild(frame);
	}
	try {
		frame.contentWindow!.location.href = url;
	} catch (_) {
		frame.src = url;
	}
}

/**
 * Loads the module of the extension `use` (`<app relPath>/<name>`) of a kind
 * and calls its default export. Null when no installed app declares it: it is
 * dropped silently. Throws when the module cannot be loaded or answers no
 * hooks.
 *
 * `appsURL` is the address of the Webtop's `apps/` folder.
 */
export async function loadExtensionModule(
	deps: ExtensionModuleDeps, appsURL: string, kind: string, use: string,
	root: string | null, options: Record<string, unknown> | null,
): Promise<any | null> {
	// <app relPath>/<name>: the app's folder may itself be nested.
	const slash = use.lastIndexOf('/');
	const relPath = use.substring(0, slash);
	const name = use.substring(slash + 1);
	const app = deps.apps().find((a: any) => a.relPath === relPath);
	const declared = app && (app.extensions || []).find((e: any) => e.kind === kind && e.identifier === name);
	if (!declared) return null;
	const version = app.modified ? `?v=${encodeURIComponent(String(app.modified))}` : '';
	const url = new URL(`${relPath}/${declared.module}${version}`, appsURL).href;
	const module = await import(/* @vite-ignore */ url);
	if (typeof module.default !== 'function') {
		throw new Error('the module has no default function');
	}
	const hooks = await module.default({
		root,
		options: options || {},
		api: deps.api,
		userId: deps.userId,
		get locale() { return deps.locale(); },
		t: (id: string, params?: Record<string, unknown>, fallback?: string) => {
			const i18n = deps.api?.i18n;
			if (!i18n || typeof i18n.format !== 'function') return fallback ?? id;
			return i18n.format(id, params || undefined, fallback, undefined, relPath);
		},
		openApp: (launch?: Record<string, unknown>) => deps.openApp(String(app.id), launch || {}),
		open: (request: OpenRequest) => deps.open(request),
		openFolder: (path: string) => deps.openFolder(path),
		select: (paths: string[]) => deps.select(paths),
		refresh: () => deps.refresh(),
		notify: (message: string, kind?: string) => deps.notify(String(message), tone(kind), app),
		ask: (question: any) => {
			const asked = questionOf(question);
			if (!asked) return Promise.reject(new Error('ask() needs a title or a message, and at least one button'));
			return deps.ask(asked);
		},
		launch: (address: string) => {
			const launched = launchable(address);
			if (!launched) throw new Error("launch() takes the address of a desktop app's URI scheme");
			deps.launch(launched);
		},
	});
	if (!hooks || typeof hooks !== 'object') {
		throw new Error('the module returned no hooks');
	}
	return hooks;
}

/** What a menu() hook answered, as far as it can be shown; the ids are prefixed with `prefix`. */
export function menuItemsOf(offered: unknown, prefix: string): ExtensionMenuItem[] {
	if (!Array.isArray(offered)) return [];
	return offered
		.filter((item: any) => item && typeof item.id === 'string' && typeof item.label === 'string')
		.map((item: any) => ({
			id: prefix + item.id,
			label: item.label,
			icon: typeof item.icon === 'string' ? item.icon : undefined,
			danger: item.danger === true,
			disabled: item.disabled === true,
		}));
}

/** The fields of a list item an extension is shown. */
export function toExtensionItem(item: any): ExtensionItem {
	return {
		path: item.path,
		name: item.name,
		isCollection: !!item.isCollection,
		mimeType: item.mimeType || null,
		modified: item.lastModified ? String(item.lastModified) : null,
		lockOwner: item.isLocked ? (item.lockInfo?.lockOwner || item.lockOwner || null) : null,
	};
}
