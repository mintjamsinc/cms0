// Conditions on properties: the model behind <wt-property-conditions>, the
// XPath they are searched with, and the properties they can be made on.
//
// A condition names one property and holds what its value may be. It is plain
// data, so the same object is kept in a smart folder, passed as a launch
// option and written to a settings file:
//
//     { property: 'contract:type', type: 'STRING', match: 'equals', values: ['A', 'B'] }
//     { property: 'contract:endDate', type: 'DATE', ranges: [{ to: '2017-01-14T16:00:00Z' }] }
//     { property: 'z:amount', type: 'LONG', ranges: [{ from: '100', fromExclusive: true }] }
//     { property: 'z:closed', type: 'BOOLEAN', values: ['true'] }
//
// Conditions are combined with AND; the values, or the ranges, of one
// condition with OR. A condition without any value asks for nothing. Dates
// are absolute instants (ISO 8601, UTC); the time zone of the user only
// matters where they are entered and shown.

import { Dates } from '../utils/dates.js';

export type PropertyMatch = 'equals' | 'startsWith' | 'endsWith' | 'contains';

export const PROPERTY_MATCHES: PropertyMatch[] = ['equals', 'startsWith', 'endsWith', 'contains'];

export interface PropertyRange {
	/** A number, or an ISO 8601 instant for a date; '' or absent for no bound. */
	from?: string;
	to?: string;
	/** The bound itself is left out. */
	fromExclusive?: boolean;
	toExclusive?: boolean;
}

export interface PropertyCondition {
	property: string;
	/** The property's type, in capitals (STRING, LONG, DATE, …). */
	type: string;
	/** How a string is compared; one way for all the values. */
	match?: PropertyMatch;
	/** Strings and booleans ('true', 'false'), or the values chosen from a list. */
	values?: string[];
	/** Numbers and dates. */
	ranges?: PropertyRange[];
	/** Dates: from the start of the day this many days ago (0 = today), in place of `ranges`. */
	sinceDaysAgo?: number;
}

export interface PropertyDefinition {
	key: string;
	label: string;
	type: string;
	choices?: { value: string; label: string }[];
}

/** Properties shown together: the standard ones, or those of a schema. */
export interface PropertyGroup {
	key: string;
	label: string;
	properties: PropertyDefinition[];
}

/** How the value of a condition is entered. */
export type PropertyConditionKind = 'text' | 'choices' | 'boolean' | 'number' | 'date';

/** A name that can stand in a statement as it is. */
const PROPERTY_NAME = /^[^\s@/|,=<>!*()[\]'"]+$/;

const TEXT_TYPES = ['STRING', 'NAME', 'PATH', 'URI'];
const NUMBER_TYPES = ['LONG', 'DOUBLE', 'DECIMAL'];

/** The properties every file has, with the key of their label. */
const STANDARD_PROPERTIES: { key: string; type: string; label: string; fallback: string }[] = [
	{ key: 'jcr:created', type: 'DATE', label: 'created', fallback: 'Created' },
	{ key: 'jcr:createdBy', type: 'STRING', label: 'createdBy', fallback: 'Created by' },
	{ key: 'jcr:lastModified', type: 'DATE', label: 'lastModified', fallback: 'Modified' },
	{ key: 'jcr:lastModifiedBy', type: 'STRING', label: 'lastModifiedBy', fallback: 'Modified by' },
	{ key: 'jcr:mimeType', type: 'STRING', label: 'mimeType', fallback: 'Kind (MIME type)' },
	{ key: 'jcr:name', type: 'STRING', label: 'name', fallback: 'Name' },
	{ key: 'jcr:contentLength', type: 'LONG', label: 'contentLength', fallback: 'Size (bytes)' },
];

/**
 * The group of the standard properties. `labels` keys (all optional, English
 * fallbacks): standard, created, createdBy, lastModified, lastModifiedBy,
 * mimeType, name, contentLength.
 */
export function standardPropertyGroup(labels: Record<string, string> = {}): PropertyGroup {
	return {
		key: '',
		label: labels.standard || 'Standard',
		properties: STANDARD_PROPERTIES.map((p) => ({
			key: p.key,
			type: p.type,
			label: labels[p.label] || p.fallback,
		})),
	};
}

/**
 * One group per schema of the Schema Manager, by label. `definitions` is what
 * `Webtop.metadataDefinitions.getAllDefinitions()` answers. A standard
 * property that a schema defines too is listed among the standard ones only,
 * and a type no condition can be made on (binary, reference) not at all.
 */
export function schemaPropertyGroups(definitions: any[]): PropertyGroup[] {
	const groups: PropertyGroup[] = [];
	for (const definition of definitions || []) {
		const properties: PropertyDefinition[] = [];
		for (const p of definition?.properties || []) {
			const type = String(p?.type || 'STRING').toUpperCase();
			if (!p?.key || STANDARD_PROPERTIES.some((s) => s.key === p.key) || !isConditionType(type)) {
				continue;
			}
			const choices = p.constraints?.choices || [];
			properties.push({
				key: p.key,
				label: p.label || p.key,
				type,
				...(choices.length > 0 ? {
					choices: choices.map((c: any) => ({ value: String(c.value ?? ''), label: c.label || '' })),
				} : {}),
			});
		}
		if (properties.length > 0) {
			groups.push({ key: definition.key || '', label: definition.label || definition.key || '', properties });
		}
	}
	return groups.sort((a, b) => a.label.localeCompare(b.label));
}

function isConditionType(type: string): boolean {
	return TEXT_TYPES.includes(type) || NUMBER_TYPES.includes(type) || type === 'BOOLEAN' || type === 'DATE';
}

/** The definition of a property: the first group that has it. */
export function findProperty(groups: PropertyGroup[], key: string): PropertyDefinition | null {
	for (const group of groups || []) {
		const found = group.properties.find((p) => p.key === key);
		if (found) {
			return found;
		}
	}
	return null;
}

/** The keys that schemas define with different types: no literal fits all their values. */
export function conflictingProperties(groups: PropertyGroup[]): string[] {
	const types = new Map<string, string>();
	const conflicts = new Set<string>();
	for (const group of groups || []) {
		for (const p of group.properties) {
			const known = types.get(p.key);
			if (known && known !== p.type) {
				conflicts.add(p.key);
			}
			types.set(p.key, known || p.type);
		}
	}
	return Array.from(conflicts);
}

/** How the value of a condition is entered. */
export function conditionKind(condition: PropertyCondition, definition?: PropertyDefinition | null): PropertyConditionKind {
	if (definition?.choices?.length && !condition.ranges && (condition.match ?? 'equals') === 'equals') {
		return 'choices';
	}
	if (NUMBER_TYPES.includes(condition.type)) {
		return 'number';
	}
	if (condition.type === 'DATE') {
		return 'date';
	}
	return condition.type === 'BOOLEAN' ? 'boolean' : 'text';
}

/** A condition on a property with no value yet. */
export function newCondition(definition: PropertyDefinition, match: PropertyMatch = 'equals'): PropertyCondition {
	const condition: PropertyCondition = { property: definition.key, type: definition.type };
	if (TEXT_TYPES.includes(definition.type)) {
		condition.match = definition.choices?.length ? 'equals' : match;
	}
	return condition;
}

/** The condition without its values; how it compares stays. */
export function clearedCondition(condition: PropertyCondition): PropertyCondition {
	const { property, type, match, ranges } = condition;
	const cleared: PropertyCondition = { property, type };
	if (match) {
		cleared.match = match;
	}
	if (ranges?.length && type !== 'DATE') {
		const { fromExclusive, toExclusive } = ranges[0];
		cleared.ranges = [{ ...(fromExclusive ? { fromExclusive } : {}), ...(toExclusive ? { toExclusive } : {}) }];
	}
	return cleared;
}

export function rangeHasValue(range: PropertyRange): boolean {
	return !!range.from || !!range.to;
}

/** Whether the condition asks for anything. */
export function conditionHasValue(condition: PropertyCondition): boolean {
	return (condition.values || []).some((v) => v.trim() !== '') ||
		(condition.ranges || []).some(rangeHasValue) ||
		condition.sinceDaysAgo !== undefined;
}

/**
 * The conditions of a launch option or a file, checked and completed: the
 * type a condition leaves out is that of the property's definition, or else
 * told from its values. Anything that cannot be read is an error, never
 * skipped: a condition less would find more than was asked for.
 */
export function readConditions(input: unknown, groups: PropertyGroup[]): PropertyCondition[] {
	if (!Array.isArray(input)) {
		throw new Error('The conditions must be a list.');
	}
	return input.map((entry: any) => {
		const property = entry?.property;
		if (typeof property !== 'string' || !PROPERTY_NAME.test(property)) {
			throw new Error('A condition names no property.');
		}
		const fail = (reason: string): never => {
			throw new Error(`Condition on ${property}: ${reason}`);
		};
		const unknown = Object.keys(entry).filter((k) =>
			!['property', 'type', 'match', 'values', 'ranges', 'sinceDaysAgo'].includes(k));
		if (unknown.length > 0) {
			fail(`unknown key "${unknown[0]}".`);
		}
		const { match, values, ranges, sinceDaysAgo } = entry;
		if (values !== undefined && !Array.isArray(values)) {
			fail('"values" must be a list.');
		}
		if (ranges !== undefined && !Array.isArray(ranges)) {
			fail('"ranges" must be a list.');
		}
		const type = String(entry.type || findProperty(groups, property)?.type || typeOf(values, ranges, sinceDaysAgo)).toUpperCase();
		if (!isConditionType(type)) {
			fail(`the type ${type} cannot be searched.`);
		}
		const isText = TEXT_TYPES.includes(type);
		const condition: PropertyCondition = { property, type };
		if (match !== undefined && (!isText || !PROPERTY_MATCHES.includes(match))) {
			fail(`"match" cannot be ${JSON.stringify(match)}.`);
		}
		if (isText) {
			condition.match = match ?? 'equals';
		}
		if (values !== undefined) {
			condition.values = values.map((v: any) => {
				const text = v instanceof Date ? v.toISOString() : String(v ?? '');
				if (text.trim() === '' || (!isText && typedLiteral(type, text) === null)) {
					fail(`${JSON.stringify(v)} is not a value of type ${type}.`);
				}
				return text;
			});
		}
		if (ranges !== undefined) {
			if (isText || type === 'BOOLEAN') {
				fail(`a range cannot be given for the type ${type}.`);
			}
			condition.ranges = ranges.map((r: any) => {
				const range: PropertyRange = {};
				for (const key of Object.keys(r || {})) {
					if (key === 'fromExclusive' || key === 'toExclusive') {
						range[key] = r[key] === true;
					} else if (key === 'from' || key === 'to') {
						const text = r[key] instanceof Date ? r[key].toISOString() : String(r[key] ?? '').trim();
						if (typedLiteral(type, text) === null) {
							fail(`${JSON.stringify(r[key])} is not a value of type ${type}.`);
						}
						range[key] = text;
					} else {
						fail(`unknown key "${key}" in a range.`);
					}
				}
				if (!rangeHasValue(range)) {
					fail('a range needs "from" or "to".');
				}
				return range;
			});
		}
		if (sinceDaysAgo !== undefined) {
			if (type !== 'DATE' || !Number.isInteger(sinceDaysAgo) || sinceDaysAgo < 0) {
				fail(`"sinceDaysAgo" cannot be ${JSON.stringify(sinceDaysAgo)}.`);
			}
			condition.sinceDaysAgo = sinceDaysAgo;
		}
		if ([condition.values?.length, condition.ranges?.length, sinceDaysAgo !== undefined].filter(Boolean).length !== 1) {
			fail('one of "values", "ranges" and "sinceDaysAgo" is needed.');
		}
		return condition;
	});
}

function typeOf(values: any[] | undefined, ranges: any[] | undefined, sinceDaysAgo: unknown): string {
	if (sinceDaysAgo !== undefined) {
		return 'DATE';
	}
	if (ranges) {
		const bound = ranges[0]?.from ?? ranges[0]?.to;
		return bound !== '' && Number.isFinite(Number(bound)) && !(bound instanceof Date) ? 'DECIMAL' : 'DATE';
	}
	const value = values?.[0];
	if (typeof value === 'boolean') {
		return 'BOOLEAN';
	}
	return typeof value === 'number' ? 'DECIMAL' : 'STRING';
}

// ---- XPath ----------------------------------------------------------------

/** An XPath string literal. */
export function xpathString(value: string): string {
	return "'" + value.replace(/\\/g, '\\\\').replace(/'/g, "\\'") + "'";
}

/**
 * The literal a number, boolean or date property is compared with, or null
 * when the text is no value of the type. A quoted string matches no such
 * property, so the literal carries the type (documents/search-queries.md,
 * "Conditions").
 */
function typedLiteral(type: string, value: string): string | null {
	const text = value.trim();
	if (type === 'BOOLEAN') {
		return text === 'true' || text === 'false' ? `xs:boolean('${text}')` : null;
	}
	if (NUMBER_TYPES.includes(type)) {
		return text !== '' && Number.isFinite(Number(text)) ? `xs:decimal('${text}')` : null;
	}
	if (type === 'DATE') {
		const date = new Date(text);
		return text === '' || isNaN(date.getTime()) ? null : `xs:dateTime('${date.toISOString()}')`;
	}
	return null;
}

function anyOf(parts: string[]): string {
	return parts.length === 1 ? parts[0] : `(${parts.join(' or ')})`;
}

function valuePredicate(condition: PropertyCondition, value: string): string {
	const { property, type } = condition;
	if (!TEXT_TYPES.includes(type)) {
		return `@${property}=${typedLiteral(type, value) ?? xpathString(value)}`;
	}
	switch (condition.match) {
	case 'startsWith':
		return `fn:starts-with(@${property}, ${xpathString(value)})`;
	case 'endsWith':
		return `jcr:like(@${property}, ${xpathString('%' + value.replace(/[\\%_]/g, '\\$&'))})`;
	case 'contains':
		return `jcr:contains(@${property}, ${xpathString(value)})`;
	default:
		return `@${property}=${xpathString(value)}`;
	}
}

function rangePredicate(condition: PropertyCondition, range: PropertyRange): string {
	const parts: string[] = [];
	const from = range.from ? typedLiteral(condition.type, range.from) : null;
	const to = range.to ? typedLiteral(condition.type, range.to) : null;
	if (from) {
		parts.push(`@${condition.property} ${range.fromExclusive ? '>' : '>='} ${from}`);
	}
	if (to) {
		parts.push(`@${condition.property} ${range.toExclusive ? '<' : '<='} ${to}`);
	}
	return parts.join(' and ');
}

/**
 * The XPath predicates of the conditions, to be joined with `and`; a
 * condition without a value makes none. `timeZone` is where the days of
 * `sinceDaysAgo` begin.
 */
export function conditionsToXPath(conditions: PropertyCondition[], timeZone?: string): string[] {
	const predicates: string[] = [];
	for (const condition of conditions) {
		if (condition.sinceDaysAgo !== undefined) {
			const start = Dates.startOfDay(timeZone, condition.sinceDaysAgo);
			predicates.push(`@${condition.property} >= xs:dateTime('${start.toISOString()}')`);
			continue;
		}
		const values = (condition.values || []).filter((v) => v.trim() !== '');
		if (values.length > 0) {
			predicates.push(anyOf(values.map((v) => valuePredicate(condition, v))));
			continue;
		}
		const ranges = (condition.ranges || []).map((r) => rangePredicate(condition, r)).filter((p) => p !== '');
		if (ranges.length > 0) {
			predicates.push(anyOf(ranges.map((p) => ranges.length > 1 ? `(${p})` : p)));
		}
	}
	return predicates;
}
