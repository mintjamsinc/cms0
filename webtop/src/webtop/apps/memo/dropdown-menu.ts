// The list of a dropdown in the Memo app: the shell's popup, the one the slash
// menu and the "…" menus use. Under the choices, "Edit the choices" starts the
// dropdown's editing (dropdown-editing.ts), where the list itself is changed,
// shared and the dropdown removed. The keyboard works while it is open: the
// arrow keys move, Enter chooses, Escape closes.
//
// A dropdown whose list is shared (shared-choices.ts) offers the list as its
// file has it now; when the file cannot be read, the copy in the memo.
import { SWATCH_COLOR_MAP } from '../../lib/color-palette.js';
import type { DropdownAttrs, DropdownTarget } from './memo-dropdown.js';
import type { SharedList } from './shared-choices.js';

export interface DropdownMenuHost {
	popup: () => any;
	t: (key: string, params?: Record<string, any>, fallback?: string) => string;
	/** Starts the editing of the dropdown's list. */
	editChoices: (target: DropdownTarget) => void;
	/** The shared list a dropdown names; null when it cannot be read. */
	readShared: (source: string) => Promise<SharedList | null>;
}

const CHOICE = 'choice:';

export async function openDropdownMenu(host: DropdownMenuHost, target: DropdownTarget): Promise<void> {
	const popup = host.popup();
	if (!popup) return;
	const source = target.attrs.source;
	const shared = source ? await host.readShared(source) : null;
	// The editor may be gone by the time the file has answered.
	if (!target.anchor.isConnected) return;
	const attrs: DropdownAttrs = shared ? { ...target.attrs, choices: shared.choices } : target.attrs;
	const rows: any[] = attrs.choices.map((c, i) => ({
		id: CHOICE + i,
		label: c.label,
		...(c.color ? { swatch: SWATCH_COLOR_MAP[c.color] } : { icon: 'bi bi-circle' }),
		selected: c.value === attrs.value,
	}));
	if (rows.length) rows.push({ type: 'separator', id: '', label: '' });
	if (attrs.value) rows.push({ id: 'clear', label: host.t('app.memo.dropdown.clear', undefined, 'Clear the choice'), icon: 'bi bi-eraser' });
	if (source && !shared) rows.push({ id: 'unreadable', label: host.t('app.memo.dropdown.unreadable', undefined, 'The shared choices cannot be read'), icon: 'bi bi-exclamation-circle', disabled: true });
	rows.push({
		id: 'edit',
		label: host.t('app.memo.dropdown.edit', undefined, 'Edit the choices'),
		...(shared ? { description: shared.title } : {}),
		icon: 'bi bi-pencil',
	});

	let at = attrs.choices.findIndex((c) => c.value === attrs.value);
	const items = () => rows.map((row, i) => (i === at ? { ...row, highlighted: true } : row));
	const r = target.anchor.getBoundingClientRect();
	const handle = popup.open({
		anchor: { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height },
		placement: 'bottom-start',
		minWidth: 180,
		items: items(),
	});

	const finish = (id: string | null) => {
		document.removeEventListener('keydown', onKey, true);
		if (id === 'edit') {
			host.editChoices(target);
			return;
		}
		// With each change the memo's copy of a shared list is brought up to date.
		const copy = shared ? { choices: shared.choices } : {};
		if (id === 'clear') target.set({ value: '', ...copy });
		else if (typeof id === 'string' && id.startsWith(CHOICE)) {
			const choice = attrs.choices[Number(id.slice(CHOICE.length))];
			if (choice && choice.value !== attrs.value) target.set({ value: choice.value, ...copy });
		}
		target.editor.view.focus();
	};
	let picked: string | null = null;
	const onKey = (event: KeyboardEvent) => {
		if (event.isComposing || ['Shift', 'Control', 'Alt', 'Meta'].includes(event.key)) return;
		const step = event.key === 'ArrowDown' ? 1 : event.key === 'ArrowUp' ? -1 : 0;
		if (step) {
			const n = rows.length;
			let next = at < 0 && step < 0 ? 0 : at;
			do { next = (next + step + n) % n; } while (rows[next].type === 'separator' || rows[next].disabled);
			at = next;
			handle.update(items());
		} else if (event.key === 'Enter') {
			if (at < 0) return;
			picked = rows[at].id;
			handle.close();
		} else if (event.key !== 'Escape') {
			// Typing goes on in the text; the list is not in its way.
			handle.close();
			return;
		} else {
			handle.close();
		}
		event.preventDefault();
		event.stopPropagation();
	};
	document.addEventListener('keydown', onKey, true);
	handle.result.then((id: string | null) => finish(id ?? picked));
}
