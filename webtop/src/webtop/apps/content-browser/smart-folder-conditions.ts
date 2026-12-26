// The conditions of a smart folder. A folder saved now holds them as
// `propertyConditions` (lib/property-conditions.ts). One saved earlier holds
// `conditions`, all on properties of the one schema `schemaKey` names; it is
// read into the same model and finds what it found before.

import { Dates } from '../../utils/dates.js';
import type { PropertyCondition, PropertyGroup, PropertyRange } from '../../lib/property-conditions.js';

export function conditionsOfSmartFolder(folder: any, schemas: PropertyGroup[], timeZone?: string): PropertyCondition[] {
	if (Array.isArray(folder.propertyConditions)) {
		return folder.propertyConditions;
	}
	// Without a schema the conditions were hidden, and not applied.
	if (!folder.schemaKey) {
		return [];
	}
	const schema = schemas.find((s) => s.key === folder.schemaKey);
	const conditions: PropertyCondition[] = [];
	for (const saved of folder.conditions || []) {
		const definition = schema?.properties.find((p) => p.key === saved.propertyKey);
		// A condition left over from a schema chosen before was not applied.
		if (!saved.propertyKey || (schema && !definition)) {
			continue;
		}
		conditions.push(conditionOf(saved, String(definition?.type || saved.type || 'STRING').toUpperCase(), timeZone));
	}
	return conditions;
}

function conditionOf(saved: any, type: string, timeZone?: string): PropertyCondition {
	const condition: PropertyCondition = { property: saved.propertyKey, type };
	const isText = ['STRING', 'NAME', 'PATH', 'URI'].includes(type);
	if (saved.selectedChoices?.length) {
		if (isText) {
			condition.match = 'equals';
		}
		condition.values = saved.selectedChoices.slice();
	} else if (isText) {
		const text = (saved.stringValue || '').trim();
		// With nothing entered the choices of the property stay on offer.
		condition.match = text ? 'contains' : 'equals';
		if (text) {
			condition.values = [text];
		}
	} else if (type === 'BOOLEAN') {
		condition.values = saved.booleanValue ? [saved.booleanValue] : [];
	} else if (type !== 'DATE') {
		condition.ranges = [range(saved.numberFrom, saved.numberTo, saved.numberFromInclusive, saved.numberToInclusive)];
	} else if (saved.dateMode === 'today') {
		condition.sinceDaysAgo = 0;
	} else if (saved.dateMode === 'pastN') {
		condition.sinceDaysAgo = Number(saved.datePastN) || 0;
	} else if (saved.dateMode === 'range') {
		const instant = (value: string) => Dates.fromZonedInputValue(value, timeZone)?.toISOString();
		condition.ranges = [range(instant(saved.dateFrom), instant(saved.dateTo), saved.dateFromInclusive, saved.dateToInclusive)];
	}
	return condition;
}

function range(from: unknown, to: unknown, fromInclusive: unknown, toInclusive: unknown): PropertyRange {
	const text = (value: unknown) => String(value ?? '').trim();
	return {
		...(text(from) ? { from: text(from) } : {}),
		...(text(to) ? { to: text(to) } : {}),
		...(fromInclusive === false ? { fromExclusive: true } : {}),
		...(toInclusive === false ? { toExclusive: true } : {}),
	};
}
