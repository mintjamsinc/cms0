// Drawing a card's snapshot, shared by the Dashboard's window (app.ts) and its
// "My day" widget (widget.ts).
//
// A snapshot is a list of blocks of a few fixed kinds (kpis, metric, rows,
// list, matrix, note), see documents/webtop-dashboard.md. SnapshotReader turns
// them into what the markup shows: every text resolved in the reader's
// language, numbers and ages formatted, and links to the apps the reader is
// offered.

import { translate, formatNumber, type LocalizationSnapshot } from '../../composables/use-localization.js';

/** Where a card, a number or a row leads: an app and its launch options. */
export interface CardLink {
	appId: string;
	options: Record<string, any>;
}

function formatLatency(ms: number | undefined | null): string {
	const n = Number(ms);
	if (!Number.isFinite(n) || n <= 0) return '—';
	if (n < 1000) return `${Math.round(n)} ms`;
	return `${(n / 1000).toFixed(1)} s`;
}

// The distance between two moments, coarsely: "5m", "3h", "2d".
function ageLabel(a: number, b: number): string {
	const ms = Math.abs(b - a);
	const min = Math.floor(ms / 60000);
	if (min < 60) return `${min}m`;
	const hr = Math.floor(min / 60);
	if (hr < 24) return `${hr}h`;
	return `${Math.floor(hr / 24)}d`;
}

function toneClass(tone: string | undefined): string {
	return tone === 'danger' ? 'dash-value-danger' : tone === 'warning' ? 'dash-value-warn' : '';
}

function badgeTone(tone: string | undefined): string {
	return tone === 'danger' || tone === 'warning' || tone === 'success' ? tone : 'neutral';
}

export class SnapshotReader {
	/**
	 * `instance` is the window's or the widget's, for its messages;
	 * `appIds` gives the ids of the apps the reader is offered by their
	 * folder (relPath).
	 */
	constructor(
		private readonly localization: LocalizationSnapshot,
		private readonly instance: any,
		private readonly appIds: Record<string, string>,
	) {}

	private t(messageId: string, params?: Record<string, any>, fallback?: string): string {
		return translate(this.localization, this.instance, messageId, params, fallback);
	}

	fmtNum(n: number): string {
		if (!Number.isFinite(n)) return '0';
		return formatNumber(this.localization, n, { maximumFractionDigits: 0 });
	}

	// Compact count for the big numbers (1234 -> 1.2k / 1.2万), locale-aware.
	fmtCompact(n: number): string {
		if (!Number.isFinite(n)) return '0';
		if (Math.abs(n) >= 1000) return formatNumber(this.localization, n, { notation: 'compact', maximumFractionDigits: 1 });
		return String(n);
	}

	// The link of an `open` value ({ app, options }): `app` is the folder of
	// the target app, the card's own app when absent. No link when the user
	// is not offered that app, so that nothing leads to a dead end.
	linkOf(open: any, ownApp: string): CardLink | null {
		if (!open || typeof open !== 'object') return null;
		const appId = this.appIds[typeof open.app === 'string' && open.app ? open.app : ownApp];
		if (!appId) return null;
		return { appId, options: (open.options && typeof open.options === 'object') ? open.options : {} };
	}

	blockView(block: any, app: string, now: number): any {
		const title = block.title ? this.text(block.title, app, now) : '';
		switch (block.type) {
			case 'kpis':
				return {
					type: 'kpis',
					title,
					items: (Array.isArray(block.items) ? block.items : []).map((item: any) => ({
						label: this.text(item.label, app, now),
						hint: item.hint ? this.text(item.hint, app, now) : '',
						...this.valueView(item, app, now),
						link: this.linkOf(item.open, app),
					})),
				};
			case 'metric':
				return { type: 'metric', title, unit: this.text(block.unit, app, now), ...this.valueView(block, app, now) };
			case 'rows':
				return {
					type: 'rows',
					title,
					items: (Array.isArray(block.items) ? block.items : []).map((row: any) => ({
						label: this.text(row.label, app, now),
						icon: typeof row.icon === 'string' ? row.icon : '',
						hint: row.hint ? this.text(row.hint, app, now) : '',
						...this.valueView(row, app, now),
					})),
				};
			case 'list':
				return {
					type: 'list',
					title,
					empty: block.empty ? this.text(block.empty, app, now) : '',
					items: (Array.isArray(block.items) ? block.items : []).map((row: any, i: number) => {
						const badges = (Array.isArray(row.badges) ? row.badges : []).map((b: any) => ({
							text: this.text(b.text, app, now),
							tone: badgeTone(b.tone),
							hint: b.hint ? this.text(b.hint, app, now) : '',
						}));
						const due = this.dueBadge(row.due, now);
						if (due) badges.push(due);
						return {
							rank: block.ranked ? String(i + 1) : '',
							icon: typeof row.icon === 'string' ? row.icon : '',
							title: this.text(row.title, app, now),
							tags: (Array.isArray(row.tags) ? row.tags : []).map((tag: any) => this.text(tag, app, now)),
							sub: row.sub ? this.text(row.sub, app, now) : '',
							hint: row.hint ? this.text(row.hint, app, now) : '',
							value: row.value == null ? '' : this.valueView(row, app, now).value,
							valueClass: toneClass(row.tone),
							badges,
							link: row.static ? null : this.linkOf(row.open, app),
						};
					}),
				};
			case 'matrix':
				return {
					type: 'matrix',
					title,
					caption: block.caption ? this.text(block.caption, app, now) : '',
					columns: (Array.isArray(block.columns) ? block.columns : []).map(String),
					rows: (Array.isArray(block.rows) ? block.rows : []).map((row: any) => ({
						label: String(row.label ?? ''),
						cells: (Array.isArray(row.cells) ? row.cells : []).map(String),
					})),
				};
			case 'note':
				return { type: 'note', title, text: this.text(block.text, app, now) };
			default:
				// A kind this Dashboard does not know is left out; the rest of the card is drawn.
				return null;
		}
	}

	// The value of a kpi, a metric or a row: a number (formatted here) or a
	// text, with an optional "of" part, a tone, and whether it is a badge.
	valueView(item: any, app: string, now: number): any {
		const format = (n: number) => item.format === 'compact' ? this.fmtCompact(n) : this.fmtNum(n);
		const value = (typeof item.value === 'number') ? format(item.value)
			: (item.text != null) ? this.text(item.text, app, now)
				: (item.value != null) ? String(item.value) : '';
		return {
			value,
			denom: (typeof item.denom === 'number') ? this.fmtNum(item.denom) : '',
			badge: !!item.badge,
			tone: badgeTone(item.tone),
			valueClass: toneClass(item.tone),
		};
	}

	// When a task is due, as a badge: overdue, today, or how far ahead.
	dueBadge(due: any, now: number): any {
		const at = (typeof due === 'string') ? Date.parse(due) : NaN;
		if (!Number.isFinite(at)) return null;
		if (at < now) return { text: this.t('app.dashboard.pill.overdue', undefined, 'Overdue'), tone: 'danger', hint: '' };
		if (at - now < 24 * 3600 * 1000) return { text: this.t('app.dashboard.pill.today', undefined, 'Today'), tone: 'warning', hint: '' };
		const age = ageLabel(now, at);
		return { text: this.t('app.dashboard.pill.dueIn', { age }, `in ${age}`), tone: 'neutral', hint: '' };
	}

	// A text of a snapshot: a string, or a message reference
	// { id, params, fallback } resolved in the reader's language, in the
	// scope of the card's app first. A parameter is a text again,
	// { age: <ISO time> } or { duration: <ms> }.
	text(value: any, app: string, now: number, depth = 0): string {
		if (value == null) return '';
		if (typeof value === 'string') return value;
		if (typeof value === 'number') return this.fmtNum(value);
		if (typeof value !== 'object' || depth > 4) return '';
		if (typeof value.age === 'string') {
			const at = Date.parse(value.age);
			return Number.isFinite(at) ? ageLabel(at, now) : '—';
		}
		if (value.duration != null) return formatLatency(Number(value.duration));
		if (typeof value.id !== 'string' || !value.id) return '';
		const params: Record<string, string> = {};
		if (value.params && typeof value.params === 'object') {
			for (const name of Object.keys(value.params)) {
				params[name] = this.text(value.params[name], app, now, depth + 1);
			}
		}
		// The fallback is a pattern too: fill it in, for a bundle that lacks the id.
		const pattern = (typeof value.fallback === 'string') ? value.fallback : '';
		const fallback = pattern.replace(/\{([A-Za-z0-9_]+)\}/g, (whole: string, name: string) => (name in params) ? params[name] : whole);
		return translate(this.localization, this.instance, value.id, params, fallback, app);
	}
}
