/**
 * The receiving side of a save drag (`application/x-webtop-save`): a file
 * dropped on a folder to be saved there as a new file. The Content Browser
 * (a folder of the repository or of a drive) and the Desktop take it the
 * same way through this module.
 *
 * A drag carries one or more items. Each has a source:
 *
 * - `blob`: bytes in the browser. They go up in chunks to the server's
 *   staging, then into the folder (`completeMultipartUpload`) or to the
 *   drive (`startExportCloudUpload`, a job).
 * - `node`: a file of the repository, which the server copies itself:
 *   `copyNode` into a folder, `startExportCloudFile` (a job) to a drive.
 *   Nothing passes through the browser.
 * - `lazy`: a function that makes a `blob` or a `node` source when the item
 *   is dropped, for what the sender cannot or would rather not make up front.
 *
 * An item may also carry `saveTo`: functions of the sender that write the
 * item on the server themselves (`repository`, `cloud`). Where the
 * destination's kind has one, it is called instead of reading the source,
 * and its failure is the item's failure: the source is not tried as well.
 *
 * Live objects (Blobs, `provide`, `saveTo`) can only travel on the top
 * window's `__webtopDragData.save`; the drag data holds what serialises. An
 * editor's chip `{name, mimeType, content}` is read too (the text as one
 * `blob`).
 */
import type { ContentServiceGraphQL } from '../services/content-service-graphql.js';
import type { CloudServiceGraphQL } from '../services/cloud-service-graphql.js';
import { cloudEntryOfJob } from '../services/cloud-service-graphql.js';
import type { EventHub } from '../realtime/event-hub.js';
import type { CloudConflict, CloudEntry, Node } from '../graphql/types.js';
import { isFolderNode } from '../graphql/types.js';
import { waitForJob } from '../services/job-watch.js';
import { cloudPath } from './cloud-location.js';

/** The drag type of a save chip and of every save drag. */
export const SAVE_DRAG_TYPE = 'application/x-webtop-save';

/** Items written at the same time. */
const CONCURRENT_ITEMS = 2;
/** How often a wait on a drive job looks at the cancel button. */
const CANCEL_CHECK_MILLIS = 500;

export type SaveSource =
	| { kind: 'blob'; blob: Blob }
	| { kind: 'node'; path: string }
	| { kind: 'lazy'; provide: () => Promise<SaveSource> };

/** Where `saveTo.repository` writes, as the receiver decided it. */
export interface RepositorySaveTarget {
	/** The folder. */
	path: string;
	name: string;
	/** A file of that name is there, and the user chose to replace its content. */
	overwrite: boolean;
}

/** Where `saveTo.cloud` writes, as the receiver decided it. */
export interface CloudSaveTarget {
	provider: string;
	driveId: string;
	/** Null for the drive's root. */
	folderId: string | null;
	name: string;
	convert: boolean;
	conflict: 'fail' | 'replace' | 'rename';
}

/** The sender's own ways to write an item on the server. */
export interface SaveTo {
	/** Writes into a folder of the repository; answers the written file's path. */
	repository?(target: RepositorySaveTarget): Promise<{ path: string }>;
	/** Starts a job that writes to a drive; the receiver waits for it through jobProgress. */
	cloud?(target: CloudSaveTarget): Promise<{ jobId: string }>;
}

export interface SaveItem {
	name: string;
	mimeType: string;
	/** Bytes, when the sender knows. */
	size?: number | null;
	/** Null when only the drag data was readable and the source was a live object. */
	source: SaveSource | null;
	saveTo?: SaveTo | null;
}

export interface SaveDrag {
	/** Empty during dragover when the items cannot be read yet (an older chip). */
	items: SaveItem[];
	/** Where the drag may go (`repository`, `cloud:google`, ...); null for anywhere. */
	targets: string[] | null;
	/** `google-document`: the drive converts the file. */
	convert: string | null;
	/** Answered on the `webtop-save-as` channel once saved. */
	saveAsToken: string | null;
}

export type SaveTarget =
	| { kind: 'repository'; path: string }
	| {
		kind: 'cloud';
		provider: string;
		driveId: string;
		/** Null for the drive's root. */
		folderId: string | null;
		/** Whether the folder is known to hold a file of the name: asked about first. */
		hasName?(name: string): boolean;
	};

/** The progress overlay's monitor (the same shape the upload overlays use). */
export interface SaveMonitor {
	isCanceled: boolean;
	target: { currentFile: string; progressPercent: number };
	cancel(): void;
}

export type ConflictAction = 'overwrite' | 'overwriteAll' | 'skip' | 'skipAll' | 'cancel' | string;
export type CheckoutAction = 'checkout' | 'checkoutCheckin' | 'skip' | 'skipAll' | string;

export interface SaveDropUi {
	content: ContentServiceGraphQL;
	cloud?: CloudServiceGraphQL | null;
	eventHub?: EventHub | null;
	monitor: SaveMonitor;
	/** A name already taken: overwrite, skip (each with an "all" form), or cancel. */
	askConflict(name: string): Promise<ConflictAction>;
	/** A checked-in file to be overwritten; without it the server refuses the write. */
	askCheckout?(name: string, baseVersionName: string): Promise<CheckoutAction>;
	/** Told what was written, also when another item failed. */
	saved?(entries: SavedEntry[]): void;
}

export interface SavedEntry {
	/** The repository path, or the `cloud://` path of a drive's file. */
	path: string;
	name: string;
	mimeType: string;
	cloud?: CloudEntry;
}

/** A file name the repository and the drives accept: no path separators or control characters. */
function safeName(name: unknown, fallback: string): string {
	const clean = String(name ?? '').replace(/[\\/\u0000-\u001F\u007F]/g, '_').trim();
	return clean && clean !== '.' && clean !== '..' ? clean : fallback;
}

function topWindow(): any {
	try {
		return window.top || window;
	} catch {
		return window;
	}
}

function topDragData(): any {
	try {
		return topWindow().__webtopDragData || null;
	} catch {
		return null;
	}
}

/** Whether a drag is a save drag; readable during dragover. */
export function isSaveDrag(event: DragEvent): boolean {
	const types = event.dataTransfer ? Array.from(event.dataTransfer.types || []) : [];
	return types.includes(SAVE_DRAG_TYPE);
}

function normaliseSource(source: any): SaveSource | null {
	if (!source || typeof source !== 'object') return null;
	if (source.kind === 'blob' && source.blob instanceof Blob) return { kind: 'blob', blob: source.blob };
	if (source.kind === 'blob' && source.blob && typeof source.blob.slice === 'function') return { kind: 'blob', blob: source.blob };
	if (source.kind === 'node' && typeof source.path === 'string' && source.path.startsWith('/')) return { kind: 'node', path: source.path };
	if (source.kind === 'lazy' && typeof source.provide === 'function') return { kind: 'lazy', provide: source.provide };
	return null;
}

function normaliseItem(raw: any, index: number): SaveItem | null {
	if (!raw || typeof raw !== 'object') return null;
	const saveTo = raw.saveTo && typeof raw.saveTo === 'object' && !Array.isArray(raw.saveTo)
		? {
			repository: typeof raw.saveTo.repository === 'function' ? raw.saveTo.repository : undefined,
			cloud: typeof raw.saveTo.cloud === 'function' ? raw.saveTo.cloud : undefined,
		}
		: null;
	return {
		name: safeName(raw.name, `file-${index + 1}`),
		mimeType: typeof raw.mimeType === 'string' && raw.mimeType ? raw.mimeType : 'application/octet-stream',
		size: typeof raw.size === 'number' && raw.size >= 0 ? raw.size : null,
		source: normaliseSource(raw.source),
		saveTo,
	};
}

function readJson(dataTransfer: DataTransfer | null, type: string): any {
	if (!dataTransfer) return null;
	let raw = '';
	try {
		raw = dataTransfer.getData(type);
	} catch {
		return null;
	}
	if (!raw) return null;
	try {
		return JSON.parse(raw);
	} catch {
		return null;
	}
}

function stringList(value: unknown): string[] | null {
	return Array.isArray(value) ? value.filter((v) => typeof v === 'string') : null;
}

/**
 * The save drag of an event, or null for any other drag. During dragover
 * only what the top window holds is readable (the drag data is not), so the
 * items of an older chip are empty there; on drop everything is. Read it in
 * the drop event itself, before anything is awaited: the drag data and the
 * top window's objects are gone afterwards.
 */
export function readSaveDrag(event: DragEvent): SaveDrag | null {
	const dataTransfer = event.dataTransfer;
	const types = dataTransfer ? Array.from(dataTransfer.types || []) : [];
	if (!types.includes(SAVE_DRAG_TYPE)) return null;

	const top = topDragData();
	const raw = readJson(dataTransfer, SAVE_DRAG_TYPE);
	const save = top && top.save && typeof top.save === 'object' ? top.save : null;
	let items: SaveItem[] = [];
	if (save && Array.isArray(save.items)) {
		// The live items: Blobs, provide() and saveTo are only here.
		items = save.items.map(normaliseItem).filter(Boolean) as SaveItem[];
	} else if (raw && Array.isArray(raw.items)) {
		// The serialisable half only: a node survives, a blob or lazy source does not.
		items = raw.items.map(normaliseItem).filter(Boolean) as SaveItem[];
	} else if (raw && typeof raw.content === 'string') {
		// An editor's chip: the text as one blob.
		const mimeType = typeof raw.mimeType === 'string' && raw.mimeType ? raw.mimeType : 'text/plain';
		const blob = new Blob([raw.content], { type: mimeType });
		items = [{
			name: safeName(raw.name, 'untitled'),
			mimeType,
			size: blob.size,
			source: { kind: 'blob', blob },
			saveTo: null,
		}];
	}
	return {
		items,
		targets: stringList(save?.targets) ?? stringList(raw?.targets),
		convert: (save?.convert ?? raw?.convert ?? null) || null,
		saveAsToken: (raw?.saveAsToken ?? save?.saveAsToken ?? null) || null,
	};
}

/** Forgets the top window's save drag once it has been taken (a sender gone by dragend leaves it). */
export function clearSaveDrag(): void {
	try {
		const top = topWindow();
		const data = top.__webtopDragData;
		if (data && data.save) top.__webtopDragData = null;
	} catch { /* cross-origin safety */ }
}

/** Whether the drag may land on the target: the sender may name where it can go. */
export function saveDropAllowedAt(drag: SaveDrag, target: SaveTarget): boolean {
	if (!drag.targets) return true;
	return drag.targets.includes(target.kind === 'cloud' ? `cloud:${target.provider}` : 'repository');
}

function childPath(folder: string, name: string): string {
	return folder === '/' ? `/${name}` : `${folder}/${name}`;
}

/** An item whose source could not be had (a lazy source failed, or only half the drag was readable). */
export class SaveSourceError extends Error {
	readonly itemName: string;
	readonly detail: string;
	constructor(itemName: string, detail: string) {
		super(detail ? `${itemName}: the file could not be read from where it was dragged (${detail}).` : `${itemName}: the file could not be read from where it was dragged.`);
		this.name = 'SaveSourceError';
		this.itemName = itemName;
		this.detail = detail;
	}
}

class SaveCanceled extends Error {
	constructor() {
		super('canceled');
		this.name = 'SaveCanceled';
	}
}

interface Planned {
	item: SaveItem;
	/** Through the sender's saveTo, not the source. */
	viaSaveTo: boolean;
	/** The source, a lazy one already asked for. */
	source: Promise<SaveSource | null>;
	/** Repository: a file of the name is there and gets its content replaced. */
	overwrite: boolean;
	/** Repository: check the file out first (and in again after, when asked). */
	checkout: boolean;
	checkinAfter: boolean;
	/** Drive: what a taken name does. */
	conflict: CloudConflict;
	/** 0..1 */
	progress: number;
}

/**
 * Writes the items of a save drag into the target, two at a time, and
 * answers what was written (skipped and canceled items are left out). A
 * name the folder already has is asked about first, item by item. When the
 * drag came from a Save As chip, the sender is told on the `webtop-save-as`
 * channel.
 *
 * Call it in the drop event before anything is awaited: a `lazy` source is
 * asked for at once, while the sender's frame is surely still there.
 */
export function writeSaveDrop(drag: SaveDrag, target: SaveTarget, ui: SaveDropUi): Promise<SavedEntry[]> {
	const planned: Planned[] = drag.items.map((item) => {
		const viaSaveTo = !!(item.saveTo && item.saveTo[target.kind]);
		let source: Promise<SaveSource | null>;
		if (viaSaveTo || !item.source) {
			source = Promise.resolve(item.source);
		} else if (item.source.kind === 'lazy') {
			try {
				source = Promise.resolve(item.source.provide());
			} catch (error) {
				source = Promise.reject(error);
			}
		} else {
			source = Promise.resolve(item.source);
		}
		source.catch(() => { /* reported when the item is written */ });
		return { item, viaSaveTo, source, overwrite: false, checkout: false, checkinAfter: false, conflict: 'RENAME', progress: 0 };
	});
	return run(drag, planned, target, ui);
}

async function run(drag: SaveDrag, planned: Planned[], target: SaveTarget, ui: SaveDropUi): Promise<SavedEntry[]> {
	const { monitor } = ui;
	const chosen = await plan(planned, target, ui);
	const entries: (SavedEntry | null)[] = new Array(chosen.length).fill(null);
	const showProgress = () => {
		const sum = chosen.reduce((total, p) => total + p.progress, 0);
		monitor.target.progressPercent = chosen.length ? Math.min(100, Math.floor((sum / chosen.length) * 100)) : 100;
	};

	let failure: unknown = null;
	let next = 0;
	const worker = async () => {
		while (next < chosen.length && !failure && !monitor.isCanceled) {
			const index = next++;
			const p = chosen[index];
			monitor.target.currentFile = p.item.name;
			try {
				entries[index] = await writeOne(drag, p, target, ui, showProgress);
				p.progress = 1;
				showProgress();
			} catch (error) {
				if (!(error instanceof SaveCanceled) && !failure) failure = error;
			}
		}
	};
	await Promise.all(Array.from({ length: Math.min(CONCURRENT_ITEMS, chosen.length) }, worker));

	const saved = entries.filter(Boolean) as SavedEntry[];
	if (drag.saveAsToken && saved.length) announceSaved(drag.saveAsToken, saved);
	if (saved.length) ui.saved?.(saved);
	if (failure) throw failure;
	return saved;
}

/** Asks about taken names, item by item; answers the items to write. */
async function plan(planned: Planned[], target: SaveTarget, ui: SaveDropUi): Promise<Planned[]> {
	const chosen: Planned[] = [];
	let overwriteAll = false;
	let skipAll = false;
	let skipAllCheckout = false;
	for (const p of planned) {
		if (ui.monitor.isCanceled) break;
		const name = p.item.name;
		ui.monitor.target.currentFile = name;
		let existing: Node | null = null;
		if (target.kind === 'repository') {
			existing = await ui.content.getNode(childPath(target.path, name)).catch(() => null);
		} else if (!target.hasName?.(name)) {
			chosen.push(p);
			continue;
		}
		if (target.kind === 'repository' && !existing) {
			chosen.push(p);
			continue;
		}
		let action = overwriteAll ? 'overwrite' : skipAll ? 'skip' : await ui.askConflict(name);
		if (action === 'overwriteAll') { overwriteAll = true; action = 'overwrite'; }
		if (action === 'skipAll') { skipAll = true; action = 'skip'; }
		if (action === 'cancel') { ui.monitor.cancel(); break; }
		if (action !== 'overwrite') continue;
		if (target.kind === 'cloud') {
			p.conflict = 'REPLACE';
		} else {
			p.overwrite = true;
			if (existing && !isFolderNode(existing) && existing.isVersionable && !existing.isCheckedOut && ui.askCheckout) {
				if (skipAllCheckout) continue;
				const answer = await ui.askCheckout(name, existing.baseVersionName || '');
				if (answer === 'skipAll') { skipAllCheckout = true; continue; }
				if (answer !== 'checkout' && answer !== 'checkoutCheckin') continue;
				p.checkout = true;
				p.checkinAfter = answer === 'checkoutCheckin';
			}
		}
		chosen.push(p);
	}
	return chosen;
}

async function writeOne(drag: SaveDrag, p: Planned, target: SaveTarget, ui: SaveDropUi, showProgress: () => void): Promise<SavedEntry> {
	const item = p.item;
	if (target.kind === 'repository') {
		const path = childPath(target.path, item.name);
		if (p.checkout) await ui.content.checkout(path);
		let written: string;
		if (p.viaSaveTo) {
			written = (await item.saveTo!.repository!({ path: target.path, name: item.name, overwrite: p.overwrite })).path || path;
		} else {
			const source = await sourceOf(p, ui.monitor);
			if (source.kind === 'node') {
				written = (await ui.content.copyNode(source.path, target.path, item.name, { overwrite: p.overwrite })).path || path;
			} else {
				const uploadId = await stage(source.blob, ui, (fraction) => { p.progress = fraction; showProgress(); });
				try {
					written = (await ui.content.completeMultipartUpload(uploadId, target.path, item.name, item.mimeType, p.overwrite)).path || path;
				} catch (error) {
					try { await ui.content.abortMultipartUpload(uploadId); } catch { /* gone with it */ }
					throw error;
				}
			}
		}
		if (p.checkinAfter) await ui.content.checkin(written);
		return { path: written, name: item.name, mimeType: item.mimeType };
	}

	const cloud = ui.cloud;
	if (!cloud) throw new Error('Cloud storage is not available.');
	const convert = !!drag.convert;
	const options = { driveId: target.driveId, folderId: target.folderId, convert, conflict: p.conflict };
	let jobId: string;
	let weight = 1;
	if (p.viaSaveTo) {
		jobId = (await item.saveTo!.cloud!({
			provider: target.provider,
			driveId: target.driveId,
			folderId: target.folderId,
			name: item.name,
			convert,
			conflict: p.conflict.toLowerCase() as CloudSaveTarget['conflict'],
		})).jobId;
	} else {
		const source = await sourceOf(p, ui.monitor);
		if (source.kind === 'node') {
			jobId = (await cloud.startExportFile(target.provider, source.path, { ...options, name: item.name })).jobId;
		} else {
			// Half the bar to stage the bytes, half to send them on.
			weight = 0.5;
			const uploadId = await stage(source.blob, ui, (fraction) => { p.progress = fraction * 0.5; showProgress(); });
			try {
				jobId = (await cloud.startExportUpload(target.provider, uploadId, item.name, item.mimeType, options)).jobId;
			} catch (error) {
				try { await ui.content.abortMultipartUpload(uploadId); } catch { /* gone with it */ }
				throw error;
			}
		}
	}
	const entry = await waitForCloudJob(jobId, ui, (fraction) => { p.progress = (1 - weight) + fraction * weight; showProgress(); });
	return {
		path: cloudPath(entry.provider, entry.driveId, entry.id),
		name: entry.name,
		mimeType: entry.mimeType || item.mimeType,
		cloud: entry,
	};
}

/**
 * The item's source, a lazy one once its sender has made it. The making runs
 * in the sender's frame and stops for good if that frame goes away first, so
 * the wait ends when the progress is stopped.
 */
async function sourceOf(p: Planned, monitor: SaveMonitor): Promise<{ kind: 'blob'; blob: Blob } | { kind: 'node'; path: string }> {
	let provided: SaveSource | null;
	try {
		provided = await untilCanceled(p.source, monitor);
	} catch (error: any) {
		if (error instanceof SaveCanceled) throw error;
		// An Error of the sender's realm is not an instance of this one's.
		throw new SaveSourceError(p.item.name, error && typeof error.message === 'string' ? error.message : String(error));
	}
	const source = normaliseSource(provided);
	if (source && source.kind !== 'lazy') return source;
	throw new SaveSourceError(p.item.name, '');
}

/** The promise, or SaveCanceled once the progress is stopped. */
function untilCanceled<T>(promise: Promise<T>, monitor: SaveMonitor): Promise<T> {
	if (monitor.isCanceled) return Promise.reject(new SaveCanceled());
	return new Promise<T>((resolve, reject) => {
		const timer = setInterval(() => {
			if (!monitor.isCanceled) return;
			clearInterval(timer);
			reject(new SaveCanceled());
		}, CANCEL_CHECK_MILLIS);
		promise.then(
			(value) => { clearInterval(timer); resolve(value); },
			(error) => { clearInterval(timer); reject(error); },
		);
	});
}

/** What sending bytes to a drive needs of the receiver. */
export type CloudUploadUi = Pick<SaveDropUi, 'content' | 'cloud' | 'eventHub' | 'monitor'>;

/**
 * Sends a blob to a drive's folder as a new file: staged in chunks, then
 * written by a background job (`startExportCloudUpload`), half the progress
 * each. A cancel through the monitor stops either step and answers null; a
 * failure rejects with what the server or the provider said.
 */
export async function uploadBlobToCloud(
	blob: Blob,
	target: { provider: string; driveId: string; folderId: string | null },
	name: string,
	mimeType: string,
	conflict: CloudConflict,
	ui: CloudUploadUi,
	onProgress: (fraction: number) => void,
): Promise<CloudEntry | null> {
	const cloud = ui.cloud;
	if (!cloud) throw new Error('Cloud storage is not available.');
	try {
		const uploadId = await stage(blob, ui, (fraction) => onProgress(fraction * 0.5));
		let jobId: string;
		try {
			jobId = (await cloud.startExportUpload(target.provider, uploadId, name, mimeType, {
				driveId: target.driveId,
				folderId: target.folderId,
				conflict,
			})).jobId;
		} catch (error) {
			try { await ui.content.abortMultipartUpload(uploadId); } catch { /* gone with it */ }
			throw error;
		}
		return await waitForCloudJob(jobId, ui, (fraction) => onProgress(0.5 + fraction * 0.5));
	} catch (error) {
		if (error instanceof SaveCanceled) return null;
		throw error;
	}
}

/** Sends a blob to the staging in chunks; answers its upload id. A cancel discards it. */
async function stage(blob: Blob, ui: CloudUploadUi, onProgress: (fraction: number) => void): Promise<string> {
	const { uploadId } = await ui.content.initiateMultipartUpload();
	let appended = false;
	try {
		appended = await ui.content.appendMultipartUploadData(uploadId, blob, {
			onProgress: (sent, total) => onProgress(total > 0 ? sent / total : 1),
			isCanceled: () => ui.monitor.isCanceled,
		});
	} catch (error) {
		try { await ui.content.abortMultipartUpload(uploadId); } catch { /* gone with it */ }
		throw error;
	}
	if (!appended) {
		try { await ui.content.abortMultipartUpload(uploadId); } catch { /* gone with it */ }
		throw new SaveCanceled();
	}
	onProgress(1);
	return uploadId;
}

/** Waits for a job writing to a drive; the cancel button aborts it. Answers the written entry. */
async function waitForCloudJob(jobId: string, ui: CloudUploadUi, onProgress: (fraction: number) => void): Promise<CloudEntry> {
	let aborting = false;
	const timer = setInterval(() => {
		if (!ui.monitor.isCanceled || aborting) return;
		aborting = true;
		ui.cloud?.abortExport(jobId).catch(() => { /* it ends anyway */ });
	}, CANCEL_CHECK_MILLIS);
	try {
		const end = await waitForJob(jobId, ui.content, ui.eventHub, {
			onProgress: (event) => {
				if (event.itemsTotal > 0) onProgress(Math.min(1, event.itemsProcessed / event.itemsTotal));
			},
		});
		if (end.status === 'aborted') throw new SaveCanceled();
		if (end.status === 'failed') throw new Error(end.errorMessage || 'The file could not be saved to the drive.');
		const entry = cloudEntryOfJob(end);
		if (!entry) throw new Error('The drive did not say what was written.');
		return entry;
	} finally {
		clearInterval(timer);
	}
}

/** Tells the sender (a Save As chip) where its file went. The first item is the one older senders read. */
function announceSaved(saveAsToken: string, saved: SavedEntry[]): void {
	const first = saved[0];
	const describe = (entry: SavedEntry) => ({
		path: entry.path,
		name: entry.name,
		mimeType: entry.mimeType,
		...(entry.cloud ? { cloud: cloudReference(entry.cloud) } : {}),
	});
	const message: Record<string, unknown> = { type: 'save-as-complete', saveAsToken, ...describe(first) };
	if (saved.length > 1) message.items = saved.map(describe);
	try {
		const channel = new BroadcastChannel('webtop-save-as');
		channel.postMessage(message);
		channel.close();
	} catch { /* no channel: nothing to tell */ }
}

function cloudReference(entry: CloudEntry) {
	return { provider: entry.provider, driveId: entry.driveId, id: entry.id, etag: entry.etag, webUrl: entry.webUrl, contentUrl: entry.contentUrl };
}
