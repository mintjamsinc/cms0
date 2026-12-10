// Extension block: a block of a memo that another app draws.
//
// An app declares the blocks it adds to memos in its app.yml, each a module
// of the app:
//
//   extensions:
//     memo:
//       table:
//         title: Sheet                  # the name in the slash menu
//         icon: bi-table
//         module: memo/table.js         # inside the app directory
//
// The slash menu lists the blocks of the installed apps. The module is loaded
// into this frame the first time one of its blocks is shown or inserted. Its
// default export is called once with a context, and answers with:
//
//   export default function (ctx) {
//     return {
//       // Chosen in the slash menu: the attributes of the new block, or null
//       // to insert nothing. Optional; without it a block starts with {}.
//       async insert(block) {},
//       // Draws a block into `container`. What it returns is optional, and so
//       // is each of its members.
//       render(container, attrs, block) {
//         return {
//           update(attrs) {},     // the attributes changed, or the memo did (its first save)
//           destroy() {},         // the block is gone
//           menu() {},            // -> [{ id, label, icon, danger }] for the block's menu, synchronous
//           run(id) {},           // a menu item was chosen
//           drop(items) {},       // Content Browser items dropped on the block; true when taken, synchronous
//         };
//       },
//     };
//   }
//
// `ctx`: `api` (the Memo's `instance.api`), `userId`, `locale`,
// `t(id, params, fallback)` (a message of the declaring app's own bundles),
// `openApp(options)` (opens the declaring app) and `openFile(path, mimeType)`
// (opens a repository file in its editor).
//
// `block`: `setAttrs(attrs)` (replaces the block's attributes; an edit of the
// memo like any other, so it can be undone), `readOnly`, and `memo`
// (`path` and `id` of the memo the block is in; '' until it is saved).
//
// The memo stores a reference only: the name of the extension and the
// attributes the extension chose, never what the block shows and never where
// the module is. Who can write a memo cannot choose the code another reader
// runs: only an installed app's declaration names a module.
//
//   <div data-extension-block="sheet/table" data-attrs='{"file":"…"}'></div>
//
// One node type serves every extension, so a memo's format does not change
// as extensions come and go. A block whose app is not installed (any more)
// shows a note with the extension's name and keeps its attributes; so does
// the embeddable editor (ui/memo-editor.ts).
//
// The memo owns the node (selection, moving, deleting, copying, undo), the
// frame around the block and its menu button. The extension owns what is
// inside `container`, and nothing outside it: that is an agreement, not
// something enforced, on the same footing as the extensions of the Content
// Browser (only an administrator installs an app). A module that cannot be
// loaded, or a render that throws, turns that one block into a note; the
// memo opens all the same.

import { Node as TiptapNode, type Editor } from '@tiptap/core';
import type { Node as PMNode } from '@tiptap/pm/model';
import type { NodeView } from '@tiptap/pm/view';
import { openFileInEditor, openApp } from '../../lib/open-file.js';

export const EXTENSION_BLOCK_NODE = 'extensionBlock';
/** What is extended: the key under `extensions` in app.yml. */
const KIND = 'memo';
// Marks the block's root so the memo's drop handler can hand Content Browser
// items to the block instead of opening them (see handleDropEvent in app.ts).
export const EXTENSION_DROP_HANDLER = '__extensionDrop';
const MAX_MENU_ITEMS = 8;
const ICON_PATTERN = /^bi-[a-z0-9-]+$/;
const DEFAULT_ICON = 'bi-puzzle';

export interface ExtensionBlockHost {
	/** The Memo's `instance.api`; null until the app has launched. */
	api: () => any;
	popup: () => any;
	t: (key: string, params?: Record<string, any>, fallback?: string) => string;
	locale: () => string;
	userId: () => string;
	/** The installed apps, as the shell lists them. */
	apps: () => any[];
	/** The memo this editor shows: its path and identifier, '' while it was never saved. */
	memo: () => { path: string; id: string };
}

/** A block an installed app declares, as the slash menu lists it. */
export interface DeclaredBlock {
	/** `<app relPath>/<name>`: what a memo stores. */
	use: string;
	title: string;
	description: string;
	icon: string;
}

interface BlockHandle {
	update?: (attrs: Record<string, unknown>) => unknown;
	destroy?: () => unknown;
	menu?: () => unknown;
	run?: (id: string) => unknown;
	drop?: (items: unknown[]) => unknown;
}

interface Hooks {
	insert?: (block: BlockApi) => unknown;
	render?: (container: HTMLElement, attrs: Record<string, unknown>, block: BlockApi) => unknown;
}

interface BlockApi {
	setAttrs(attrs: Record<string, unknown>): void;
	readonly readOnly: boolean;
	readonly memo: { readonly path: string; readonly id: string };
}

function declaredIn(apps: any[], use: string): { app: any; declared: any } | null {
	// <app relPath>/<name>: the app's folder may itself be nested.
	const slash = use.lastIndexOf('/');
	if (slash <= 0) return null;
	const relPath = use.substring(0, slash);
	const name = use.substring(slash + 1);
	const app = apps.find((a: any) => a.relPath === relPath);
	const declared = app && (app.extensions || []).find((e: any) => e.kind === KIND && e.identifier === name);
	return declared ? { app, declared } : null;
}

function iconOf(declared: any): string {
	return typeof declared?.icon === 'string' && ICON_PATTERN.test(declared.icon) ? declared.icon : DEFAULT_ICON;
}

/** The attributes of a block as plain data; anything else is an empty object. */
function plainAttrs(value: unknown): Record<string, unknown> {
	if (!value || typeof value !== 'object' || Array.isArray(value)) return {};
	try {
		return JSON.parse(JSON.stringify(value));
	} catch {
		return {};
	}
}

// The modules, loaded once per window whatever the number of tabs and blocks.
const loaded = new Map<string, Promise<Hooks | null>>();

function titleOf(host: ExtensionBlockHost, use: string, declared: any, part: 'title' | 'description'): string {
	const slash = use.lastIndexOf('/');
	const relPath = use.substring(0, slash);
	const fallback = part === 'title' ? String(declared.title || declared.identifier) : '';
	const i18n = host.api()?.i18n;
	if (!i18n || typeof i18n.format !== 'function') return fallback;
	// The declaring app's own bundle: app.<relPath>.memo.<name>.title / .description.
	try {
		return i18n.format(`app.${relPath}.memo.${declared.identifier}.${part}`, undefined, fallback, undefined, relPath);
	} catch {
		return fallback;
	}
}

/** The blocks the installed apps declare, in the order of the apps. */
export function declaredBlocks(host: ExtensionBlockHost): DeclaredBlock[] {
	const out: DeclaredBlock[] = [];
	for (const app of host.apps()) {
		for (const declared of (app.extensions || []) as any[]) {
			if (declared.kind !== KIND) continue;
			const use = `${app.relPath}/${declared.identifier}`;
			out.push({
				use,
				title: titleOf(host, use, declared, 'title'),
				description: titleOf(host, use, declared, 'description'),
				icon: iconOf(declared),
			});
		}
	}
	return out;
}

/** The hooks of an extension; null when no installed app declares it or its module fails. */
function load(host: ExtensionBlockHost, use: string): Promise<Hooks | null> {
	const found = declaredIn(host.apps(), use);
	if (!found) return Promise.resolve(null);
	const { app, declared } = found;
	// A new version of the app is a new module.
	const key = `${use}@${app.modified || ''}`;
	let promise = loaded.get(key);
	if (!promise) {
		promise = (async () => {
			const relPath = String(app.relPath);
			const version = app.modified ? `?v=${encodeURIComponent(String(app.modified))}` : '';
			const url = new URL(`../${relPath}/${declared.module}${version}`, document.baseURI).href;
			const module = await import(/* @vite-ignore */ url);
			if (typeof module.default !== 'function') throw new Error('the module has no default function');
			const hooks = await module.default({
				get api() { return host.api(); },
				get userId() { return host.userId(); },
				get locale() { return host.locale(); },
				t: (id: string, params?: Record<string, unknown>, fallback?: string) => {
					const i18n = host.api()?.i18n;
					if (!i18n || typeof i18n.format !== 'function') return fallback ?? id;
					return i18n.format(id, params || undefined, fallback, undefined, relPath);
				},
				openApp: (options?: Record<string, unknown>) => openApp(String(app.id), options || {}),
				openFile: (path: string, mimeType?: string) => openFileInEditor(String(path), mimeType || null),
			});
			if (!hooks || typeof hooks !== 'object') throw new Error('the module returned no hooks');
			return hooks as Hooks;
		})().catch((error) => {
			console.warn(`[Memo] The block extension ${use} could not be loaded:`, error);
			return null;
		});
		loaded.set(key, promise);
	}
	return promise;
}

// The blocks on the page, so the app can tell them when a memo gets its path
// and identifier (its first save).
const views = new Set<ExtensionNodeView>();

/** Has every extension block look at its memo again. */
export function refreshExtensionBlocks(): void {
	for (const view of views) view.refresh();
}

/**
 * Inserts a block of an extension at the selection: asks the extension for the
 * new block's attributes first (its `insert`), and inserts nothing when it
 * answers null or cannot be loaded.
 */
export async function insertExtensionBlock(host: ExtensionBlockHost, editor: Editor, use: string): Promise<boolean> {
	const hooks = await load(host, use);
	if (!hooks) return false;
	let attrs: unknown = {};
	if (typeof hooks.insert === 'function') {
		try {
			attrs = await hooks.insert({
				setAttrs() { /* not in the memo yet */ },
				get readOnly() { return !editor.isEditable; },
				memo: { get path() { return host.memo().path; }, get id() { return host.memo().id; } },
			});
		} catch (error) {
			console.warn(`[Memo] The block extension ${use} failed to make a block:`, error);
			return false;
		}
		if (attrs == null) return false;
	}
	if (editor.isDestroyed) return false;
	return editor.chain().focus().insertContent({ type: EXTENSION_BLOCK_NODE, attrs: { use, attrs: plainAttrs(attrs) } }).run();
}

export function createExtensionBlockExtension(host: ExtensionBlockHost) {
	return TiptapNode.create({
		name: EXTENSION_BLOCK_NODE,
		group: 'block',
		atom: true,
		// Moved with the editor's drag handle, as the other working blocks are.
		draggable: false,
		selectable: true,

		addAttributes() {
			return {
				use: { default: '', rendered: false },
				attrs: { default: {}, rendered: false },
			};
		},

		parseHTML() {
			return [{
				tag: 'div[data-extension-block]',
				getAttrs: (element) => {
					const el = element as HTMLElement;
					let attrs: unknown = {};
					try { attrs = JSON.parse(el.getAttribute('data-attrs') || '{}'); } catch { /* kept empty */ }
					return { use: el.getAttribute('data-extension-block') || '', attrs: plainAttrs(attrs) };
				},
			}];
		},

		// The reference only: what the block shows is never written into the memo.
		renderHTML({ node }) {
			return ['div', {
				'data-extension-block': String(node.attrs.use || ''),
				'data-attrs': JSON.stringify(plainAttrs(node.attrs.attrs)),
			}];
		},

		addNodeView() {
			return ({ node, getPos, editor }) => new ExtensionNodeView(host, editor as Editor, node, getPos as () => number | undefined);
		},
	});
}

function el<K extends keyof HTMLElementTagNameMap>(tag: K, className?: string, text?: string): HTMLElementTagNameMap[K] {
	const e = document.createElement(tag);
	if (className) e.className = className;
	if (text != null) e.textContent = text;
	return e;
}

class ExtensionNodeView implements NodeView {
	dom: HTMLElement;

	private node: PMNode;
	private readonly head: HTMLElement;
	private readonly icon: HTMLElement;
	private readonly title: HTMLElement;
	private readonly body: HTMLElement;
	private handle: BlockHandle | null = null;
	// What the block shows: the extension's name and its attributes, as text.
	private shownUse = '';
	private shownAttrs = '';
	// Counts the renders, so a module that arrives late is not drawn over a newer one.
	private generation = 0;
	private destroyed = false;
	private readonly block: BlockApi;

	constructor(
		private readonly host: ExtensionBlockHost,
		private readonly editor: Editor,
		node: PMNode,
		private readonly getPos: () => number | undefined,
	) {
		this.node = node;
		this.dom = el('div', 'memo-ext');
		this.dom.setAttribute('data-extension-block', String(node.attrs.use || ''));
		this.dom.contentEditable = 'false';

		// The heading floats over the block's corner while the pointer is on the
		// block or the block is selected, so the block itself keeps its place.
		this.head = el('div', 'memo-ext-head');
		this.icon = el('i');
		this.title = el('span', 'memo-ext-title');
		const menu = el('button', 'btn-icon');
		menu.type = 'button';
		menu.title = this.t('app.memo.extension.menu', undefined, 'Block menu');
		menu.appendChild(el('i', 'bi bi-three-dots'));
		menu.addEventListener('click', () => { void this.openMenu(menu); });
		this.head.append(this.icon, this.title, menu);

		this.body = el('div', 'memo-ext-body');
		this.dom.append(this.head, this.body);

		(this.dom as any)[EXTENSION_DROP_HANDLER] = (items: unknown[]) => this.onDropItems(items);

		const view = this;
		this.block = {
			setAttrs(attrs: Record<string, unknown>) { view.setAttrs(attrs); },
			get readOnly() { return !view.editor.isEditable; },
			memo: {
				get path() { return view.host.memo().path; },
				get id() { return view.host.memo().id; },
			},
		};

		views.add(this);
		void this.render();
	}

	private t(key: string, params?: Record<string, any>, fallback?: string): string {
		return this.host.t(key, params, fallback);
	}

	private get use(): string {
		return String(this.node.attrs.use || '');
	}

	private get attrs(): Record<string, unknown> {
		return plainAttrs(this.node.attrs.attrs);
	}

	private setAttrs(attrs: Record<string, unknown>): void {
		if (!this.editor.isEditable) return;
		const pos = this.getPos();
		if (pos == null) return;
		this.editor.view.dispatch(this.editor.view.state.tr.setNodeMarkup(pos, undefined, { use: this.use, attrs: plainAttrs(attrs) }));
	}

	private removeBlock(): void {
		const pos = this.getPos();
		if (pos == null) return;
		this.editor.view.dispatch(this.editor.view.state.tr.delete(pos, pos + this.node.nodeSize));
		this.editor.commands.focus();
	}

	private release(): void {
		const handle = this.handle;
		this.handle = null;
		if (handle && typeof handle.destroy === 'function') {
			try { handle.destroy(); } catch (error) { console.warn(`[Memo] The block extension ${this.shownUse} failed to clean up:`, error); }
		}
	}

	/** A note in place of the block: the extension's name, and why nothing else shows. */
	private note(text: string): void {
		const note = el('div', 'memo-ext-note');
		note.append(el('i', 'bi bi-puzzle'), el('span', undefined, text));
		this.body.replaceChildren(note);
	}

	/** Draws the block the node names, loading its module the first time. */
	private async render(): Promise<void> {
		const use = this.use;
		const generation = ++this.generation;
		this.release();
		this.shownUse = use;
		this.shownAttrs = JSON.stringify(this.attrs);
		this.dom.setAttribute('data-extension-block', use);

		const found = declaredIn(this.host.apps(), use);
		this.icon.className = 'bi ' + iconOf(found?.declared);
		this.title.textContent = found ? titleOf(this.host, use, found.declared, 'title') : use;
		if (!found) {
			this.dom.classList.add('is-missing');
			this.note(this.t('app.memo.extension.missing', { name: use }, `This block is drawn by an app that is not installed (${use}). It is kept as it is.`));
			return;
		}
		this.dom.classList.remove('is-missing');
		const hooks = await load(this.host, use);
		if (this.destroyed || generation !== this.generation) return;
		if (!hooks || typeof hooks.render !== 'function') {
			this.note(this.t('app.memo.extension.failed', { name: use }, `This block could not be shown (${use}).`));
			return;
		}
		const container = el('div', 'memo-ext-container');
		this.body.replaceChildren(container);
		try {
			const handle = await hooks.render(container, this.attrs, this.block);
			if (this.destroyed || generation !== this.generation) {
				if (handle && typeof (handle as BlockHandle).destroy === 'function') (handle as BlockHandle).destroy!();
				return;
			}
			this.handle = handle && typeof handle === 'object' ? handle as BlockHandle : null;
		} catch (error) {
			console.warn(`[Memo] The block extension ${use} failed to draw its block:`, error);
			this.note(this.t('app.memo.extension.failed', { name: use }, `This block could not be shown (${use}).`));
		}
	}

	/** The memo changed (its first save gave it a path): the block is told through its update. */
	refresh(): void {
		if (this.handle && typeof this.handle.update === 'function') {
			try { this.handle.update(this.attrs); } catch (error) { console.warn(`[Memo] The block extension ${this.use} failed to update:`, error); }
		}
	}

	private async openMenu(anchor: HTMLElement): Promise<void> {
		const popup = this.host.popup();
		if (!popup) return;
		const own: { id: string; label: string; icon?: string; danger?: boolean }[] = [];
		if (this.handle && typeof this.handle.menu === 'function' && typeof this.handle.run === 'function') {
			try {
				const offered = this.handle.menu();
				for (const item of Array.isArray(offered) ? offered.slice(0, MAX_MENU_ITEMS) : []) {
					if (!item || typeof item.id !== 'string' || !item.id || typeof item.label !== 'string' || !item.label) continue;
					own.push({
						id: `ext:${item.id}`,
						label: item.label,
						icon: typeof item.icon === 'string' && ICON_PATTERN.test(item.icon) ? 'bi ' + item.icon : undefined,
						danger: item.danger === true,
					});
				}
			} catch (error) {
				console.warn(`[Memo] The block extension ${this.use} failed to list its menu:`, error);
			}
		}
		const items: any[] = [...own];
		if (this.editor.isEditable) {
			items.push({ id: 'remove', label: this.t('app.memo.extension.remove', undefined, 'Remove block'), icon: 'bi bi-x-lg' });
		}
		if (items.length === 0) return;
		const rect = anchor.getBoundingClientRect();
		const opened = popup.open({
			anchor: { left: rect.left, top: rect.top, right: rect.right, bottom: rect.bottom, width: rect.width, height: rect.height },
			placement: 'bottom-end',
			minWidth: 200,
			items,
		});
		const picked = await opened.result;
		if (picked === 'remove') {
			this.removeBlock();
		} else if (typeof picked === 'string' && picked.startsWith('ext:') && this.handle && typeof this.handle.run === 'function') {
			try {
				await this.handle.run(picked.slice('ext:'.length));
			} catch (error) {
				console.warn(`[Memo] The block extension ${this.use} failed:`, error);
			}
		}
	}

	/** Content Browser items dropped on the block. Returns whether the block took them. */
	private onDropItems(items: unknown[]): boolean {
		if (!this.editor.isEditable || !this.handle || typeof this.handle.drop !== 'function') return false;
		try {
			return this.handle.drop(items) === true;
		} catch (error) {
			console.warn(`[Memo] The block extension ${this.use} failed to take a drop:`, error);
			return false;
		}
	}

	update(node: PMNode): boolean {
		if (node.type !== this.node.type) return false;
		this.node = node;
		if (this.use !== this.shownUse) {
			void this.render();
			return true;
		}
		const attrs = JSON.stringify(this.attrs);
		if (attrs === this.shownAttrs) return true;
		this.shownAttrs = attrs;
		if (this.handle && typeof this.handle.update === 'function') {
			try {
				this.handle.update(this.attrs);
			} catch (error) {
				console.warn(`[Memo] The block extension ${this.use} failed to update:`, error);
			}
		} else {
			// An extension without update is drawn again.
			void this.render();
		}
		return true;
	}

	// The block's own controls (its buttons and fields, the menu button) work
	// as they are; a press anywhere else on the block selects it, like any
	// other block of the memo.
	stopEvent(event: Event): boolean {
		const target = event.target as HTMLElement | null;
		if (!target || typeof target.closest !== 'function') return false;
		if (this.head.contains(target)) return true;
		// Only a control of the block itself counts: the editor around it is
		// editable too, and would match from anywhere.
		const control = target.closest('input, textarea, select, button, a, [contenteditable="true"]');
		return !!control && this.body.contains(control);
	}

	ignoreMutation(): boolean {
		return true;
	}

	selectNode(): void {
		this.dom.classList.add('is-selected');
	}

	deselectNode(): void {
		this.dom.classList.remove('is-selected');
	}

	destroy(): void {
		this.destroyed = true;
		views.delete(this);
		this.release();
	}
}
