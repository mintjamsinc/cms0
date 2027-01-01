// Background pages: a page of an app that runs without being shown, for work
// that must go on while the app's windows and widgets come and go (the Radio
// app plays from one). See ApplicationInstance.connectBackground.
//
// The shell keeps at most one frame per app and page. It is opened by the
// first window or widget that connects and ends when the last of them is
// gone; before the frame is taken away, the page is asked to finish
// (BackgroundInstance.setBeforeEndCallback).
//
// Shell-only: the windows and widgets reach it through their instance, whose
// code runs in the shell.

import type { Application, BackgroundInstance } from './webtop-service.js';

/** Dispatched by wt-widget on the shell's document when a widget is gone, however it went. */
export const WIDGET_ENDED_EVENT = 'widget-ended';

const LAUNCH_RETRIES = 100;
const LAUNCH_RETRY_MS = 100;
/** How long a page may take to finish before its frame is taken away. */
const END_TIMEOUT_MS = 5000;

interface BackgroundPage {
	key: string;
	frame: HTMLIFrameElement;
	instance: BackgroundInstance;
	/** The ids of the windows and widgets connected. */
	holders: Set<string>;
	/** What the page's backgroundLaunch returned. */
	value: Promise<unknown>;
}

const pages = new Map<string, BackgroundPage>();
// Pages finishing; one opened again waits for the one before it.
const ending = new Map<string, Promise<void>>();

/** Whether the entry names a page inside the app's folder. */
function isEntry(entry: unknown): entry is string {
	return typeof entry === 'string' && /^[\w-][\w.-]*(\/[\w-][\w.-]*)*$/.test(entry);
}

/**
 * Connects a window or widget to a background page of its app, opening the
 * page when it is not running. Resolves to what the page's
 * `backgroundLaunch` returned. `endEvent` names the holder when it is gone.
 */
export async function connectBackgroundPage(app: Application, entry: string, holder: { id: string; endEvent: string },
	createInstance: () => BackgroundInstance): Promise<unknown> {
	if (!isEntry(entry)) {
		throw new TypeError('connectBackground: give the path of a page inside the app.');
	}
	const key = `${app.id}/${entry}`;
	let gone = false;
	const onEnd = (e: Event) => {
		if ((e as CustomEvent).detail?.id !== holder.id) return;
		document.removeEventListener(holder.endEvent, onEnd);
		gone = true;
		release(key, holder.id);
	};
	document.addEventListener(holder.endEvent, onEnd);

	while (ending.has(key)) await ending.get(key);
	if (gone) throw new Error('connectBackground: the window or widget was closed.');

	let page = pages.get(key);
	if (!page) {
		page = open(app, entry, key, createInstance());
		pages.set(key, page);
	}
	page.holders.add(holder.id);
	try {
		return await page.value;
	} catch (error) {
		// It did not start: the next one to connect tries anew.
		document.removeEventListener(holder.endEvent, onEnd);
		if (pages.get(key) === page) {
			pages.delete(key);
			page.frame.remove();
		}
		throw error;
	}
}

function open(app: Application, entry: string, key: string, instance: BackgroundInstance): BackgroundPage {
	const frame = document.createElement('iframe');
	frame.className = 'background-page';
	frame.hidden = true;
	frame.setAttribute('aria-hidden', 'true');
	frame.setAttribute('allow', 'autoplay');
	frame.src = `./apps/${app.relPath}/${entry}`;
	const value = new Promise<unknown>((resolve, reject) => {
		frame.addEventListener('load', () => {
			let retries = LAUNCH_RETRIES;
			const launch = () => {
				if (!frame.isConnected) {
					reject(new Error(`The background page was closed: ${key}`));
					return;
				}
				const func = frame.contentWindow?.backgroundLaunch;
				if (typeof func !== 'function') {
					if (--retries <= 0) {
						reject(new Error(`backgroundLaunch not found: ${key}`));
						return;
					}
					setTimeout(launch, LAUNCH_RETRY_MS);
					return;
				}
				try {
					Promise.resolve(func(instance)).then(resolve, reject);
				} catch (error) {
					reject(error);
				}
			};
			launch();
		}, { once: true });
	});
	document.body.appendChild(frame);
	return { key, frame, instance, holders: new Set(), value };
}

function release(key: string, holderId: string): void {
	const page = pages.get(key);
	if (!page || !page.holders.delete(holderId) || page.holders.size > 0) return;
	pages.delete(key);
	const finished = Promise.race([
		page.instance.finish(),
		new Promise<void>((resolve) => { setTimeout(resolve, END_TIMEOUT_MS); }),
	]).then(() => {
		page.frame.remove();
		ending.delete(key);
	});
	ending.set(key, finished);
}
