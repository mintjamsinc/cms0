// <wt-property-conditions> — conditions on properties: which one, and what
// its value may be.
//
//     <wt-property-conditions v-model="conditions" :groups="propertyGroups"
//         :time-zone="localization.timeZone" default-match="contains" relative-dates
//         :labels="conditionLabels"></wt-property-conditions>
//
// `v-model` is a list of PropertyCondition (lib/property-conditions.ts): plain
// data that can be saved as it is. It is replaced on every change, never
// changed in place. A condition being entered has empty values; those ask for
// nothing (conditionHasValue).
//
// `groups` is what can be chosen, a heading per group: standardPropertyGroup()
// and schemaPropertyGroups(). The field at the bottom narrows it by the
// heading, the label and the key as the user types. A property is offered
// once; one that two schemas define with different types is shown, but cannot
// be chosen.
//
// Strings are compared in one of four ways, chosen from the button before the
// input, and take several values; numbers and dates take several ranges. Dates
// are kept in UTC and entered in `time-zone`. `relative-dates` adds "today"
// and "past N days", for a search; a saved rule should not move with the day.
//
// `labels` keys (all optional, English fallbacks): add, noMatch, typeConflict,
// remove, removeValue, removeRange, clear, or, equals, startsWith, endsWith, contains, gte,
// gt, lte, lt, min, max, any, true, false, anyTime, today, pastNDays,
// dateRange, days.
//
// Events: 'change' (detail = the new list), after the v-model update.

import { defineComponent } from '@mintjamsinc/ichigojs';
import { Dates } from '../utils/dates.js';
import {
	conditionKind,
	conflictingProperties,
	findProperty,
	newCondition,
	PROPERTY_MATCHES,
	PropertyCondition,
	PropertyGroup,
	PropertyMatch,
	PropertyRange,
	rangeHasValue,
} from '../lib/property-conditions.js';
import { getUiOptions } from './ui-config.js';
import type { WtAutocompleteItem } from './wt-autocomplete.js';

const MATCH_SYMBOLS: Record<PropertyMatch, string> = {
	equals: '=',
	startsWith: 'A…',
	endsWith: '…A',
	contains: '…A…',
};

const MATCH_NAMES: Record<PropertyMatch, string> = {
	equals: 'Equals',
	startsWith: 'Starts with',
	endsWith: 'Ends with',
	contains: 'Contains',
};

const DEFAULT_PAST_DAYS = 7;

type DateMode = 'none' | 'today' | 'pastN' | 'range';
type RangeEnd = 'from' | 'to';

defineComponent('wt-property-conditions', {
	template: '#wt-property-conditions',
	props: {
		/** The conditions (v-model). */
		modelValue: { type: Array, default: () => [] },
		/** PropertyGroup[]: the properties to choose from. */
		groups: { type: Array, default: () => [] },
		/** IANA time zone dates are entered in; that of the system when empty. */
		timeZone: { type: String, default: '' },
		/** How a new condition compares a string. */
		defaultMatch: { type: String, default: 'equals' },
		/** Offers "today" and "past N days" for dates. */
		relativeDates: { type: Boolean, default: false },
		/** I18n labels (see the key list above). */
		labels: { type: Object, default: () => ({}) },
	},
	emits: ['change'],
	data() {
		return {
			// The condition whose inline menu of the four ways is open.
			menu: null as string | null,
		};
	},
	computed: {
		matches(this: any): { value: PropertyMatch; label: string }[] {
			return PROPERTY_MATCHES.map((m) => ({ value: m, label: `${MATCH_SYMBOLS[m]}\u2003${this.text(m, MATCH_NAMES[m])}` }));
		},
		booleans(this: any): { value: string; label: string }[] {
			return [
				{ value: '', label: this.text('any', 'Any') },
				{ value: 'true', label: this.text('true', 'True') },
				{ value: 'false', label: this.text('false', 'False') },
			];
		},
		dateModes(this: any): { value: DateMode; label: string }[] {
			return [
				{ value: 'none', label: this.text('anyTime', 'Any time') },
				{ value: 'today', label: this.text('today', 'Today') },
				{ value: 'pastN', label: this.text('pastNDays', 'Past N days') },
				{ value: 'range', label: this.text('dateRange', 'Date range') },
			];
		},
		rows(this: any): any[] {
			const seen = new Map<string, number>();
			return (this.modelValue as PropertyCondition[] || []).map((condition, index) => {
				const times = seen.get(condition.property) || 0;
				seen.set(condition.property, times + 1);
				const definition = findProperty(this.groups as PropertyGroup[], condition.property);
				const kind = conditionKind(condition, definition);
				const texts = kind !== 'text' ? [] : condition.values?.length ? condition.values : [''];
				const dateMode = kind === 'date' ? this.dateModeOf(condition) : '';
				const ranges = kind === 'number' || dateMode === 'range' ? this.rangesOf(condition) : [];
				const match = condition.match || 'equals';
				return {
					key: `${condition.property} ${times}`,
					index,
					property: condition.property,
					label: definition?.label || condition.property,
					kind,
					match,
					symbol: MATCH_SYMBOLS[match],
					matchName: this.text(match, MATCH_NAMES[match]),
					texts,
					boolean: condition.values?.[0] || '',
					choices: kind === 'choices' ? this.choicesOf(definition, condition.values || []) : [],
					dateMode,
					days: condition.sinceDaysAgo,
					ranges: ranges.map((range: PropertyRange) => [
						this.boundOf(kind, range, 'from'),
						this.boundOf(kind, range, 'to'),
					]),
					canAdd: kind === 'text' ? texts.every((v) => v.trim() !== '') :
						ranges.length > 0 && ranges.every(rangeHasValue),
				};
			});
		},
	},
	methods: {
		text(this: any, key: string, fallback: string): string {
			return (this.labels && this.labels[key]) || fallback;
		},

		// ---- What the rows show ----

		dateModeOf(this: any, condition: PropertyCondition): DateMode {
			if (condition.sinceDaysAgo !== undefined) {
				return condition.sinceDaysAgo === 0 ? 'today' : 'pastN';
			}
			return condition.ranges?.length || !this.relativeDates ? 'range' : 'none';
		},
		rangesOf(condition: PropertyCondition): PropertyRange[] {
			return condition.ranges?.length ? condition.ranges : [{}];
		},
		/** The choices of the property, then the chosen values that are not among them. */
		choicesOf(definition: any, values: string[]): { value: string; label: string; checked: boolean }[] {
			const choices = definition.choices.map((c: any) => ({
				value: c.value,
				label: c.label || c.value,
				checked: values.includes(c.value),
			}));
			for (const value of values) {
				if (!choices.some((c: any) => c.value === value)) {
					choices.push({ value, label: value, checked: true });
				}
			}
			return choices;
		},
		boundOf(this: any, kind: string, range: PropertyRange, end: RangeEnd): any {
			const isFrom = end === 'from';
			const exclusive = !!(isFrom ? range.fromExclusive : range.toExclusive);
			const value = range[end] || '';
			const operatorName = isFrom ?
				(exclusive ? this.text('gt', 'Greater than') : this.text('gte', 'Greater than or equal')) :
				(exclusive ? this.text('lt', 'Less than') : this.text('lte', 'Less than or equal'));
			return {
				end,
				operator: isFrom ? (exclusive ? '>' : '\u2265') : (exclusive ? '<' : '\u2264'),
				operatorName,
				value: kind === 'date' && value ? Dates.toZonedInputValue(value, this.timeZone || undefined) : value,
				placeholder: isFrom ? this.text('min', 'Min') : this.text('max', 'Max'),
				clearable: kind === 'date' && value !== '',
			};
		},

		// ---- Changes ----

		/** Replaces the condition at the index; `change` edits a copy of it. */
		update(this: any, index: number, change: (condition: PropertyCondition) => void): void {
			const next = JSON.parse(JSON.stringify(this.modelValue)) as PropertyCondition[];
			change(next[index]);
			this.commit(next);
		},
		commit(this: any, next: PropertyCondition[]): void {
			this.$emit('update:modelValue', next);
			this.$emit('change', next);
		},
		remove(this: any, index: number): void {
			this.commit((this.modelValue as PropertyCondition[]).filter((_, i) => i !== index));
		},
		setValue(this: any, index: number, i: number, value: string): void {
			this.update(index, (c: PropertyCondition) => {
				c.values = c.values?.length ? c.values : [''];
				c.values[i] = value;
			});
		},
		removeValue(this: any, index: number, i: number): void {
			this.update(index, (c: PropertyCondition) => { c.values?.splice(i, 1); });
		},
		removeRange(this: any, index: number, i: number): void {
			this.update(index, (c: PropertyCondition) => { c.ranges?.splice(i, 1); });
		},
		/** One more value, or range: another the property may have. */
		addValue(this: any, index: number): void {
			this.update(index, (c: PropertyCondition) => {
				if (c.ranges) {
					c.ranges.push({});
				} else {
					c.values = [...(c.values || []), ''];
				}
			});
		},
		toggleChoice(this: any, index: number, value: string): void {
			this.update(index, (c: PropertyCondition) => {
				const values = c.values || [];
				c.values = values.includes(value) ? values.filter((v) => v !== value) : [...values, value];
			});
		},
		setBoolean(this: any, index: number, value: string): void {
			this.update(index, (c: PropertyCondition) => { c.values = value ? [value] : []; });
		},
		setMatch(this: any, index: number, match: PropertyMatch): void {
			this.menu = null;
			this.update(index, (c: PropertyCondition) => { c.match = match; });
		},
		openMatches(this: any, row: any, event: Event): void {
			const adapter = getUiOptions().popupAdapter;
			if (!adapter) {
				this.menu = this.menu === row.key ? null : row.key;
				return;
			}
			adapter.openSelect({
				anchor: event.currentTarget as HTMLElement,
				options: this.matches,
				value: row.match,
				onSelect: (match: PropertyMatch) => this.setMatch(row.index, match),
			});
		},
		setDateMode(this: any, index: number, mode: DateMode): void {
			this.update(index, (c: PropertyCondition) => {
				delete c.ranges;
				delete c.sinceDaysAgo;
				if (mode === 'range') {
					c.ranges = [{}];
				} else if (mode !== 'none') {
					c.sinceDaysAgo = mode === 'today' ? 0 : DEFAULT_PAST_DAYS;
				}
			});
		},
		setDays(this: any, index: number, input: HTMLInputElement): void {
			const days = Math.floor(Number(input.value));
			// 0 days would turn the row into "today" while the number is typed.
			if (input.value !== '' && days >= 1) {
				this.update(index, (c: PropertyCondition) => { c.sinceDaysAgo = days; });
			}
		},
		setBound(this: any, index: number, i: number, end: RangeEnd, input: HTMLInputElement): void {
			// A number or a date typed halfway reads as '': wait for the rest,
			// or the input would be emptied under the user's hands.
			if (input.validity.badInput) {
				return;
			}
			let value = input.value;
			if (value && input.type === 'datetime-local') {
				value = Dates.fromZonedInputValue(value, this.timeZone || undefined)?.toISOString() || '';
			}
			this.setBoundValue(index, i, end, value);
		},
		setBoundValue(this: any, index: number, i: number, end: RangeEnd, value: string): void {
			this.update(index, (c: PropertyCondition) => {
				c.ranges = c.ranges?.length ? c.ranges : [{}];
				if (value) {
					c.ranges[i][end] = value;
				} else {
					delete c.ranges[i][end];
				}
			});
		},
		clearBound(this: any, index: number, i: number, end: RangeEnd): void {
			this.setBoundValue(index, i, end, '');
		},
		toggleBound(this: any, index: number, i: number, end: RangeEnd): void {
			this.update(index, (c: PropertyCondition) => {
				c.ranges = c.ranges?.length ? c.ranges : [{}];
				const key = end === 'from' ? 'fromExclusive' : 'toExclusive';
				if (c.ranges[i][key]) {
					delete c.ranges[i][key];
				} else {
					c.ranges[i][key] = true;
				}
			});
		},

		// ---- Adding ----

		/** The properties the text fits, by group, without those already used. */
		findProperties(this: any, keyword: string): WtAutocompleteItem[] {
			const groups = this.groups as PropertyGroup[];
			const used = (this.modelValue as PropertyCondition[]).map((c) => c.property);
			const conflicts = conflictingProperties(groups);
			const needle = keyword.trim().toLowerCase();
			const has = (text: string) => text.toLowerCase().includes(needle);
			return groups.flatMap((group) => group.properties
				.filter((p) => !used.includes(p.key) && (has(group.label) || has(p.label) || has(p.key)))
				.map((p) => {
					const conflict = conflicts.includes(p.key);
					return {
						value: p.key,
						label: p.label,
						description: conflict ? this.text('typeConflict', 'Schemas define it with different types.') : p.key,
						disabled: conflict,
						group: group.label,
					};
				}));
		},
		add(this: any, key: string): void {
			const definition = findProperty(this.groups as PropertyGroup[], key);
			if (definition) {
				this.commit([...(this.modelValue as PropertyCondition[]), newCondition(definition, this.defaultMatch)]);
			}
		},
	},
});
