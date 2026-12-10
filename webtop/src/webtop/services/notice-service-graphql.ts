/**
 * Notice service: the notices of the notification center, kept per user on
 * the server through the notices GraphQL schema (/etc/graphql/webtop/notices),
 * so that the center shows the same list on every desktop the user opens
 * and a notice read or dismissed on one is read or dismissed on all.
 *
 * There is no subscription of its own: a client watches `watchPath` with
 * the platform's nodeChanged and reads the list again when something under
 * it changes (see "Notices" in index.ts).
 *
 * An app publishes to its own user with `publish`, now or at a later time
 * (`at`), and takes notices back with `withdraw`. An app reaches this as
 * `instance.api.notices`, which names the app on what it publishes unless
 * the notice names another (see `forApp`).
 */

import type { GraphQLClient } from '../graphql/client.js';
import type { NoticeAction, NoticeSound, NoticeText } from '../lib/notifications.js';

/** A notice as the server keeps it; the texts are resolved for the reader by the shell. */
export interface WebtopNotice {
	id: string;
	title: string | NoticeText;
	body: string | NoticeText | null;
	/** The app (its folder name under apps/) a click opens; the i18n scope of the texts. */
	app: string | null;
	icon: string | null;
	options: Record<string, unknown> | null;
	context: string | null;
	key: string | null;
	/** Buttons that open the app with launch options of their own. */
	actions: NoticeAction[] | null;
	/** Past this time (ISO 8601) the toast goes and the buttons are no longer offered. */
	until: string | null;
	/** Whether the toast stays until `until`, or until the notice is read or taken back. */
	persistent: boolean;
	sound: NoticeSound | null;
	read: boolean;
	/** When it was published (ISO 8601). */
	at: string;
}

/** A button of a notice an app publishes; without options it opens the app as it is. */
export interface NoticeActionInput {
	label: string | NoticeText;
	options?: Record<string, unknown>;
	style?: 'primary' | 'danger';
}

/**
 * A notice an app publishes for its user. The server checks it as any other
 * notice: a title is required, at most three actions, and what is malformed
 * is dropped.
 */
export interface WebtopNoticeInput {
	title: string | NoticeText;
	body?: string | NoticeText | null;
	/** The app (its folder name under apps/) a click opens; the calling app when left out. */
	app?: string | null;
	/** A Bootstrap icon class, shown when the app has no icon. */
	icon?: string | null;
	/** Launch options for the app. */
	options?: Record<string, unknown> | null;
	/** What the notice is about, e.g. `calendar:event:<id>`. */
	context?: string | null;
	/** Notices with the same key supersede one another, held or published. */
	key?: string | null;
	actions?: NoticeActionInput[] | null;
	/** Past this time the toast goes and the buttons are no longer offered. */
	until?: string | Date | null;
	/** Whether the toast stays until `until`, or until the notice is read or taken back. */
	persistent?: boolean | null;
	sound?: NoticeSound | null;
	/**
	 * When to publish it, at most a year ahead; now when left out or past. A
	 * notice for a later time is held until then (at most a hundred per user)
	 * and shows within about a minute of it, even with no desktop open.
	 */
	at?: string | Date | null;
}

const NOTICE_FIELDS = 'id title body app icon options context key actions until persistent sound read at';

/** A time for a DateTime input: ISO 8601 with an offset. */
function dateTime(value: string | Date | null | undefined): string | null | undefined {
	return value instanceof Date ? value.toISOString() : value;
}

export class NoticeServiceGraphQL {
	#client: GraphQLClient;
	#app: string | null;

	/** `app`: the app named on what `publish` sends when the notice names none. */
	constructor(client: GraphQLClient, app: string | null = null) {
		this.#client = client;
		this.#app = app;
	}

	/** The same service for an app (its folder name under apps/): `publish` names it unless the notice names another. */
	forApp(app: string | null | undefined): NoticeServiceGraphQL {
		return new NoticeServiceGraphQL(this.#client, app || null);
	}

	/**
	 * Keeps a notice for the caller: shown now, or held until `at`. Returns it
	 * as the list will show it (`at` the time it is or will be published).
	 */
	async publish(notice: WebtopNoticeInput): Promise<WebtopNotice> {
		const input = {
			...notice,
			app: notice.app || this.#app || undefined,
			until: dateTime(notice.until),
			at: dateTime(notice.at),
		};
		const data = await this.#client.mutation<{ webtopNoticePublish: WebtopNotice }>(
			`mutation ($notice: WebtopNoticeInput!) { webtopNoticePublish(notice: $notice) { ${NOTICE_FIELDS} } }`, { notice: input });
		return data.webtopNoticePublish;
	}

	/** Takes back the caller's notices with the key, held or published. False when there was none. */
	async withdraw(key: string): Promise<boolean> {
		const data = await this.#client.mutation<{ webtopNoticeWithdraw: boolean }>(
			'mutation ($key: String!) { webtopNoticeWithdraw(key: $key) }', { key });
		return data.webtopNoticeWithdraw;
	}

	/** The caller's notices, newest first. */
	async list(): Promise<WebtopNotice[]> {
		const data = await this.#client.query<{ webtopNotices: WebtopNotice[] }>(
			`query { webtopNotices { ${NOTICE_FIELDS} } }`);
		return data.webtopNotices;
	}

	/** The folder to watch with nodeChanged for changes to the caller's list. */
	async watchPath(): Promise<string> {
		const data = await this.#client.query<{ webtopNoticeWatchPath: string }>('query { webtopNoticeWatchPath }');
		return data.webtopNoticeWatchPath;
	}

	async markRead(id: string): Promise<boolean> {
		const data = await this.#client.mutation<{ webtopNoticeRead: boolean }>(
			'mutation ($id: ID!) { webtopNoticeRead(id: $id) }', { id });
		return data.webtopNoticeRead;
	}

	async markAllRead(): Promise<boolean> {
		const data = await this.#client.mutation<{ webtopNoticesReadAll: boolean }>('mutation { webtopNoticesReadAll }');
		return data.webtopNoticesReadAll;
	}

	async remove(id: string): Promise<boolean> {
		const data = await this.#client.mutation<{ webtopNoticeRemove: boolean }>(
			'mutation ($id: ID!) { webtopNoticeRemove(id: $id) }', { id });
		return data.webtopNoticeRemove;
	}

	async clear(): Promise<boolean> {
		const data = await this.#client.mutation<{ webtopNoticesClear: boolean }>('mutation { webtopNoticesClear }');
		return data.webtopNoticesClear;
	}
}
