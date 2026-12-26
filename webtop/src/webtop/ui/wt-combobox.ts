// <wt-combobox> — a value that is clicked to change it: the field becomes a
// text input whose matches open in a dropdown, with a button that takes the
// new value and one that leaves the old (the MIME type of the Inspector).
//
//     <!-- Any text may be taken; the matches only help -->
//     <wt-combobox v-model="mimeType" :search="findMimeTypes"></wt-combobox>
//
//     <!-- Only one of the matches may be taken -->
//     <wt-combobox v-model="zone" :label="zoneLabel" :search="findZones" strict allow-empty
//         :placeholder="t('zone.default')" :empty-text="t('zone.none')"
//         @change="applyZone($event.detail)"></wt-combobox>
//
// `search(keyword)` answers the matches, `{ value, label, description?,
// icon?, disabled?, group? }`, at once or as a promise; matches that follow
// each other with the same `group` stand under that heading. It is called with '' when the
// field is opened and when it is emptied (answer the first choices, or
// nothing), and `delay` milliseconds after the user stops typing: 250 by
// default, for a search on the server; 0 for a list held in the page. A reply
// older than the latest keyword is dropped.
//
// A match that is clicked, or taken with Enter from the list, only fills the
// input; the value changes when the check button or Enter confirms it. What
// may be confirmed:
//
// - without `strict`, the text as it stands (the value is the text), or the
//   value of the match it was filled from;
// - with `strict`, only a match: the one the input was filled from, or the
//   one whose label or value the typed text equals. Any other text marks the
//   field invalid and stays in the input.
//
// An empty input is confirmed only with `allow-empty`, as the value ''.
// Escape and the × leave the value as it was.
//
// The field shows `label` for the current value, or the label of the match
// the value was taken from, or else the value itself; with no value, the
// placeholder. Give `label` when the value is not what a person reads (a time
// zone id, a user id).
//
// Events: 'change' (detail = the new value), after the v-model update.
//
// The dropdown opens through the configured popupAdapter, like those of
// wt-select and wt-autocomplete, so it can escape the window or the frame the
// field is in; otherwise an inline .wt-select-menu is rendered.

import { defineComponent } from '@mintjamsinc/ichigojs';
import { getUiOptions, UiSuggestionPopupHandle, UiSuggestionPopupItem } from './ui-config.js';

export interface WtComboboxItem {
	value: any;
	label: string;
	description?: string;
	icon?: string;
	disabled?: boolean;
	/** The heading the match stands under. */
	group?: string;
}

// A focus that leaves the input closes the inline menu after this long, so a
// click on one of its rows is not lost.
const BLUR_DELAY_MS = 200;

function sameText(a: unknown, b: string): boolean {
	return String(a ?? '').trim().toLowerCase() === b.trim().toLowerCase();
}

defineComponent('wt-combobox', {
	template: '#wt-combobox',
	props: {
		/** The value (v-model). */
		modelValue: { default: '' },
		/** What the field shows for the value, when that is not the value itself. */
		label: { type: String, default: '' },
		/** keyword => the matches, at once or as a promise. */
		search: { type: Function, default: null },
		/** Only a match may be confirmed, not any text. */
		strict: { type: Boolean, default: false },
		/** An empty input may be confirmed, as the value ''. */
		allowEmpty: { type: Boolean, default: false },
		/** Shown in the field with no value, and in the empty input. */
		placeholder: { type: String, default: '' },
		/** Shown in the dropdown when nothing matches (strict only). */
		emptyText: { type: String, default: 'No match.' },
		/** Milliseconds between the last keystroke and the search. */
		delay: { type: Number, default: 250 },
		disabled: { type: Boolean, default: false },
		confirmTitle: { type: String, default: 'Confirm' },
		cancelTitle: { type: String, default: 'Cancel' },
	},
	emits: ['change'],
	data(this: any) {
		return {
			editing: false,
			text: '',
			items: [] as WtComboboxItem[],
			// The match the keyboard is on, or -1.
			highlight: -1,
			loading: false,
			invalid: false,
			inlineOpen: false,
			// The match the current value was taken from, for its label.
			known: null as { value: any; label: string } | null,
			// Not reactive: the popup handle's closures must not be proxied.
			runtime: this.$markRaw({
				timer: null as ReturnType<typeof setTimeout> | null,
				seq: 0,
				handle: null as UiSuggestionPopupHandle | null,
				// The match the input was last filled from.
				filled: null as WtComboboxItem | null,
				// The input's text when the field was opened.
				initial: '',
			}),
		};
	},
	computed: {
		hasValue(this: any): boolean {
			return this.modelValue != null && this.modelValue !== '';
		},
		displayLabel(this: any): string {
			if (!this.hasValue) {
				return this.placeholder;
			}
			if (this.label) {
				return this.label;
			}
			if (this.known && this.known.value === this.modelValue) {
				return this.known.label;
			}
			return String(this.modelValue);
		},
		canConfirm(this: any): boolean {
			return !this.loading && (this.allowEmpty || !!this.text.trim());
		},
		rows(this: any): UiSuggestionPopupItem[] {
			if (!this.items.length) {
				return [{ label: this.emptyText, disabled: true }];
			}
			return (this.items as WtComboboxItem[]).map((item, index) => ({
				label: String(item.label),
				description: item.description,
				icon: item.icon,
				disabled: !!item.disabled,
				highlighted: index === this.highlight,
				group: item.group,
			}));
		},
	},
	methods: {
		/** The heading of an inline row: that of the first row of a group. */
		headingAt(this: any, index: number): string {
			const group = this.rows[index]?.group || '';
			return index === 0 || group !== (this.rows[index - 1]?.group || '') ? group : '';
		},
		onUnmount(this: any): void {
			this.cancelSearch();
			this.runtime.seq++;
			this.closeDropdown();
		},
		startEdit(this: any): void {
			if (this.disabled || this.editing) {
				return;
			}
			this.text = this.hasValue ? this.displayLabel : '';
			this.runtime.initial = this.text;
			this.runtime.filled = null;
			this.items = [];
			this.highlight = -1;
			this.invalid = false;
			this.editing = true;
			this.$nextTick(() => {
				const input = this.$refs.input as HTMLInputElement | undefined;
				if (input) {
					input.focus();
					input.select();
				}
				// The first choices, before anything is typed.
				this.runSearch('');
			});
		},
		finishEdit(this: any): void {
			this.cancelSearch();
			this.runtime.seq++;
			this.closeDropdown();
			this.editing = false;
			this.loading = false;
			this.invalid = false;
			this.items = [];
			this.highlight = -1;
			this.runtime.filled = null;
			this.$nextTick(() => (this.$refs.trigger as HTMLElement | undefined)?.focus());
		},
		cancel(this: any): void {
			if (this.editing) {
				this.finishEdit();
			}
		},
		onInput(this: any, value: string): void {
			this.text = value;
			this.highlight = -1;
			this.invalid = false;
			this.runtime.filled = null;
			this.cancelSearch();
			const keyword = value.trim();
			if (!keyword || this.delay <= 0) {
				this.runSearch(keyword);
				return;
			}
			this.runtime.timer = setTimeout(() => {
				this.runtime.timer = null;
				this.runSearch(keyword);
			}, this.delay);
		},
		cancelSearch(this: any): void {
			if (this.runtime.timer) {
				clearTimeout(this.runtime.timer);
				this.runtime.timer = null;
			}
		},
		// The matches of a keyword; a reply older than the latest is dropped
		// (null).
		async find(this: any, keyword: string): Promise<WtComboboxItem[] | null> {
			const seq = ++this.runtime.seq;
			if (typeof this.search !== 'function') {
				return [];
			}
			let found: unknown;
			try {
				found = this.search(keyword);
				if (found && typeof (found as Promise<unknown>).then === 'function') {
					this.loading = true;
					found = await found;
				}
			} catch (e) {
				console.warn('[wt-combobox] search failed:', e);
				found = [];
			}
			if (seq !== this.runtime.seq) {
				return null;
			}
			this.loading = false;
			return Array.isArray(found) ? found as WtComboboxItem[] : [];
		},
		async runSearch(this: any, keyword: string): Promise<void> {
			const found = await this.find(keyword);
			if (found === null || !this.editing) {
				return;
			}
			this.items = found;
			this.highlight = -1;
			// "No match" is worth saying only where a match is required, and
			// only about something typed.
			if (found.length || (this.strict && keyword)) {
				this.showDropdown();
			} else {
				this.closeDropdown();
			}
		},
		isOpen(this: any): boolean {
			return !!this.runtime.handle || this.inlineOpen;
		},
		showDropdown(this: any): void {
			const input = this.$refs.input as HTMLInputElement | undefined;
			// The user has moved on while the search ran.
			if (!input || input.ownerDocument.activeElement !== input) {
				return;
			}
			if (this.runtime.handle) {
				this.runtime.handle.update(this.rows);
				return;
			}
			if (this.inlineOpen) {
				return;
			}
			const adapter = getUiOptions().popupAdapter;
			const handle = adapter?.openSuggestions({
				// As wide as the whole field, its buttons included.
				anchor: (this.$refs.group as HTMLElement | undefined) ?? input,
				items: this.rows,
				onPick: (index: number) => {
					this.runtime.handle = null;
					this.pick(index);
				},
				onDismiss: () => {
					this.runtime.handle = null;
				},
			});
			if (handle) {
				this.runtime.handle = handle;
			} else {
				this.inlineOpen = true;
			}
		},
		closeDropdown(this: any): void {
			if (this.runtime.handle) {
				const handle = this.runtime.handle;
				this.runtime.handle = null;
				handle.close();
			}
			this.inlineOpen = false;
		},
		moveHighlight(this: any, offset: number): void {
			const count = this.items.length;
			if (!count) return;
			this.highlight = Math.max(-1, Math.min(count - 1, this.highlight + offset));
			if (this.isOpen()) {
				this.runtime.handle?.update(this.rows);
			} else {
				this.showDropdown();
			}
		},
		// Fills the input from a match; the value changes on confirm().
		pick(this: any, index: number): void {
			const item = (this.items as WtComboboxItem[])[index];
			if (!item || item.disabled) return;
			this.closeDropdown();
			this.cancelSearch();
			this.runtime.seq++;
			this.loading = false;
			this.text = String(item.label);
			this.runtime.filled = item;
			this.items = [];
			this.highlight = -1;
			this.invalid = false;
			// A click on the shell popup took the focus out of the window.
			this.$nextTick(() => (this.$refs.input as HTMLInputElement | undefined)?.focus());
		},
		async confirm(this: any): Promise<void> {
			if (!this.editing || !this.canConfirm) {
				return;
			}
			const text = this.text.trim();
			const filled = this.runtime.filled as WtComboboxItem | null;
			if (filled) {
				this.commit(filled.value, filled);
				return;
			}
			// Nothing was changed.
			if (text === this.runtime.initial.trim()) {
				this.cancel();
				return;
			}
			if (!text) {
				this.commit('', null);
				return;
			}
			if (!this.strict) {
				this.commit(text, null);
				return;
			}
			const exact = (list: WtComboboxItem[]) =>
				list.find((item) => !item.disabled && (sameText(item.label, text) || sameText(item.value, text)));
			this.cancelSearch();
			let match = exact(this.items);
			if (!match) {
				// The matches shown may be those of an earlier keyword.
				const found = await this.find(text);
				if (found === null || !this.editing) {
					return;
				}
				match = exact(found);
			}
			if (match) {
				this.commit(match.value, match);
				return;
			}
			this.invalid = true;
			(this.$refs.input as HTMLInputElement | undefined)?.focus();
		},
		commit(this: any, value: any, item: WtComboboxItem | null): void {
			const changed = value !== this.modelValue;
			this.known = item ? { value: item.value, label: String(item.label) } : null;
			this.finishEdit();
			if (changed) {
				this.$emit('update:modelValue', value);
				this.$emit('change', value);
			}
		},
		onKeydown(this: any, event: KeyboardEvent): void {
			if (event.key === 'ArrowDown') {
				event.preventDefault();
				this.moveHighlight(1);
			} else if (event.key === 'ArrowUp') {
				event.preventDefault();
				this.moveHighlight(-1);
			} else if (event.key === 'Enter') {
				event.preventDefault();
				if (this.isOpen() && this.highlight >= 0) {
					this.pick(this.highlight);
				} else {
					this.closeDropdown();
					this.confirm();
				}
			} else if (event.key === 'Escape') {
				// The shell popup takes Escape itself; this is the inline menu,
				// or no menu at all.
				event.preventDefault();
				event.stopPropagation();
				if (this.inlineOpen) {
					this.inlineOpen = false;
					return;
				}
				this.cancel();
			}
		},
		onFocusout(this: any): void {
			if (!this.inlineOpen) return;
			setTimeout(() => {
				const input = this.$refs.input as HTMLInputElement | undefined;
				if (input && input.ownerDocument.activeElement !== input) {
					this.inlineOpen = false;
				}
			}, BLUR_DELAY_MS);
		},
	},
});
