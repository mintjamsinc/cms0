import type { ContentServiceGraphQL } from './content-service-graphql.js';
import type { IdpServiceGraphQL } from './idp-service-graphql.js';
import { WebtopDatabase } from './webtop-database.js';

/** The workspace the users belong to, and with them the preferences that follow the user everywhere. */
export const SYSTEM_WORKSPACE = 'system';

export interface WorkspacePreferencesServices {
	workspace: string;
	content: ContentServiceGraphQL;
	systemContent: ContentServiceGraphQL;
	/** The identity service of `workspace`, not of the system workspace. */
	idp: IdpServiceGraphQL;
}

/**
 * The preferences a user has per workspace: the appearance, the desktop icon
 * layout, the widget placements, and the favorites and smart folders of the
 * Content Browser. They are kept in the user's home of the
 * workspace the Webtop is opened in, at `/home/users/<user>/preferences/<category>`.
 *
 * Until a property is set in a workspace, the one of the system workspace is
 * its initial value. Changes arrive through `preferenceChanged` of the
 * workspace (`api.eventHub`).
 *
 * What belongs to the person (language and region, the profile) is kept in
 * the system workspace alone and does not go through here.
 */
export class WorkspacePreferences {
	#services: WorkspacePreferencesServices;

	constructor(services: WorkspacePreferencesServices) {
		this.#services = services;
	}

	/** The string properties of a category. Throws when they cannot be read. */
	async load(userId: string, category: string): Promise<Record<string, string>> {
		const { workspace, content, systemContent } = this.#services;
		const path = `/home/users/${userId}/preferences/${category}`;
		const [own, initial] = await Promise.all([
			this.#read(content, path),
			// Only a starting point: without it the workspace's own values still hold.
			workspace === SYSTEM_WORKSPACE ? {} : this.#read(systemContent, path).catch(() => ({})),
		]);
		return { ...initial, ...own };
	}

	async save(userId: string, category: string, data: Record<string, unknown>): Promise<void> {
		const result = await this.#services.idp.updatePreferences({ username: userId, category, data });
		if (result?.errors?.length) throw new Error(result.errors[0].message);
	}

	/** The appID under which an app keeps the browser's copy of them (`api.db`, *UserSetting). */
	localScope(appID: string): string {
		return WebtopDatabase.workspaceScope(this.#services.workspace, appID);
	}

	async #read(content: ContentServiceGraphQL, path: string): Promise<Record<string, string>> {
		let node: any;
		try {
			node = await content.getNode(path);
		} catch (err: any) {
			if (err?.code === 'NOT_FOUND') return {};
			throw err;
		}
		const values: Record<string, string> = {};
		for (const prop of node?.properties || []) {
			const value = prop?.propertyValue?.value;
			if (typeof value === 'string' && !prop.name.startsWith('jcr:')) values[prop.name] = value;
		}
		return values;
	}
}
