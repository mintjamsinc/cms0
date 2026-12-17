// Lists of choices that many memos share: files named `<name>.choices.yml`,
// anywhere in the repository.
//
//   title: Progress          # optional; the file's name otherwise
//   choices:
//     - Not started          # a value that is its own label
//     - { value: doing, label: In progress, color: peacock }
//
// A dropdown names the file by its node id, so the file can be moved and
// renamed, and keeps a copy of the list as it last read it (memo-dropdown.ts).
// Here the file is read once for all the dropdowns that name it, and again
// when it changes. Who may read and change a list is the access control of
// its file.
import { dump, load } from 'js-yaml';
import { MAX_DROPDOWN_CHOICES, readDropdownChoices, type DropdownChoice, type SharedChoiceLists } from './memo-dropdown.js';

/** The end of the name of a shared list, without the first dot. */
export const CHOICES_EXTENSION = 'choices.yml';
export const CHOICES_MIME = 'application/yaml';

/** The most files a search for shared lists answers. */
const MAX_FOUND = 200;

export interface SharedList {
	id: string;
	path: string;
	title: string;
	choices: DropdownChoice[];
	/** Whether the signed-in user may change the list here. */
	writable: boolean;
	/** When the file was last changed, for telling a change made meanwhile. */
	modified: string;
}

export interface SharedListFile {
	id: string;
	path: string;
	name: string;
}

/** The list was changed by someone else after it was read: nothing was written. */
export class SharedListChangedError extends Error {}

interface Entry {
	list: SharedList | null;
	loading: Promise<SharedList | null> | null;
	listeners: Set<() => void>;
	watched: string;
	unwatch: (() => void) | null;
}

/** The name of a shared list from its file's name. */
export function sharedListName(fileName: string): string {
	return fileName.replace(/\.choices\.yml$/i, '');
}

/** The text of a file holding the choices. */
export function choicesFileText(choices: DropdownChoice[], rest: Record<string, unknown> = {}): string {
	return dump({
		...rest,
		choices: choices.map((c) => ({
			value: c.value,
			...(c.label !== c.value ? { label: c.label } : {}),
			...(c.color ? { color: c.color } : {}),
		})),
	}, { lineWidth: -1 });
}

function scalar(value: unknown): string {
	return value == null || typeof value === 'object' ? '' : String(value);
}

/** The choices written in a file; null when there is no list in it. */
function choicesOf(document: any): unknown[] | null {
	if (!document || typeof document !== 'object' || !Array.isArray(document.choices)) return null;
	return document.choices.map((item: any) => (item && typeof item === 'object'
		? { value: scalar(item.value), label: scalar(item.label), color: scalar(item.color) }
		: { value: scalar(item), label: '', color: '' }));
}

export class SharedChoices implements SharedChoiceLists {
	private entries = new Map<string, Entry>();

	constructor(private api: () => any) {}

	/** The list as far as it is known; null before it is read and when it cannot be. */
	choices(source: string): DropdownChoice[] | null {
		return this.entries.get(source)?.list?.choices || null;
	}

	/** Calls back when the list is read and each time it changes, until the returned function is called. */
	watch(source: string, callback: () => void): () => void {
		const entry = this.entry(source);
		entry.listeners.add(callback);
		if (!entry.list) void this.read(source);
		return () => {
			entry.listeners.delete(callback);
			if (entry.listeners.size || this.entries.get(source) !== entry) return;
			entry.unwatch?.();
			this.entries.delete(source);
		};
	}

	/** The list, read when it is not known yet; null when it cannot be read. */
	async read(source: string, again = false): Promise<SharedList | null> {
		const entry = this.entry(source);
		if (entry.list && !again) return entry.list;
		// A change during a read is read after it.
		if (entry.loading) {
			const list = await entry.loading;
			if (!again) return list;
		}
		entry.loading = this.fetchList(source).then((list) => list, (error) => {
			console.warn('[Memo] A shared list could not be read:', source, error);
			return null;
		});
		const list = await entry.loading;
		entry.loading = null;
		const changed = JSON.stringify(entry.list?.choices) !== JSON.stringify(list?.choices);
		entry.list = list;
		this.follow(source, entry);
		if (changed) for (const listener of Array.from(entry.listeners)) listener();
		return list;
	}

	/** The shared lists the user can read, those nearest to `path` first. */
	async find(path: string): Promise<SharedListFile[]> {
		const statement = `/jcr:root//element(*, nt:file)[jcr:like(@jcr:name, '%.${CHOICES_EXTENSION}')]`;
		const found = await this.api().content.xpath(statement, { first: MAX_FOUND });
		const here = path.split('/');
		const near = (other: string) => {
			const there = other.split('/');
			let n = 0;
			while (n < here.length - 1 && n < there.length - 1 && here[n] === there[n]) n++;
			return n;
		};
		return (found?.edges || [])
			.map((edge: any) => edge.node)
			.filter((node: any) => node?.id && node?.path)
			.map((node: any) => ({ id: node.id, path: node.path, name: sharedListName(node.name), near: near(node.path) }))
			.sort((a: any, b: any) => b.near - a.near || a.name.localeCompare(b.name) || a.path.localeCompare(b.path))
			.map(({ id, path, name }: any) => ({ id, path, name }));
	}

	/**
	 * Writes the choices of a list into its file, which keeps what else it
	 * says. `before` is the list they were edited from: when the file has
	 * changed since, nothing is written (SharedListChangedError).
	 */
	async save(before: SharedList, choices: DropdownChoice[]): Promise<void> {
		const content = this.api().content;
		const node = await content.getNodeById(before.id);
		if (!node) throw new Error(`The file is not there any more: ${before.path}`);
		if ((node.modified || '') !== before.modified) {
			void this.read(before.id, true);
			throw new SharedListChangedError();
		}
		const { choices: _, ...rest } = (await this.document(node)) || {};
		const index = node.path.lastIndexOf('/');
		const upload = await content.initiateMultipartUpload();
		try {
			await content.appendMultipartUploadData(upload.uploadId, choicesFileText(choices, rest));
			await content.completeMultipartUpload(upload.uploadId, node.path.slice(0, index) || '/', node.path.slice(index + 1), node.mimeType || CHOICES_MIME, true);
		} catch (e) {
			try { await content.abortMultipartUpload(upload.uploadId); } catch { /* ignore */ }
			throw e;
		}
		await this.read(before.id, true);
	}

	private entry(source: string): Entry {
		let entry = this.entries.get(source);
		if (!entry) {
			entry = { list: null, loading: null, listeners: new Set(), watched: '', unwatch: null };
			this.entries.set(source, entry);
		}
		return entry;
	}

	private async document(node: any): Promise<any> {
		if (!node.downloadUrl) return null;
		const response = await fetch(node.downloadUrl, { credentials: 'same-origin', cache: 'no-store' });
		if (!response.ok) throw new Error(`HTTP ${response.status}`);
		return load(await response.text());
	}

	private async fetchList(source: string): Promise<SharedList | null> {
		const content = this.api()?.content;
		const node = content ? await content.getNodeById(source) : null;
		if (!node) return null;
		const [document, permissions] = await Promise.all([this.document(node), content.getPermissions(node.path)]);
		const written = choicesOf(document);
		if (!written) return null;
		return {
			id: source,
			path: node.path,
			title: scalar(document.title).trim() || sharedListName(node.name),
			choices: readDropdownChoices(written),
			// A longer list is read up to the limit; written back it would lose the rest.
			writable: !!permissions?.write && written.length <= MAX_DROPDOWN_CHOICES,
			modified: node.modified || '',
		};
	}

	/** Watches the file where it is now. */
	private follow(source: string, entry: Entry): void {
		const path = entry.list?.path || entry.watched;
		if (path === entry.watched || this.entries.get(source) !== entry) return;
		entry.unwatch?.();
		entry.unwatch = null;
		entry.watched = path;
		const eventHub = this.api()?.eventHub;
		if (!path || typeof eventHub?.watchNode !== 'function') return;
		entry.unwatch = eventHub.watchNode(path, () => { void this.read(source, true); }, false) || null;
	}
}
