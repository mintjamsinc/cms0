import { avatarURL } from './avatars.js';
import type { IdpUser, IdpGroup } from '../graphql/types.js';

export class User {
	#data: IdpUser | null;

	constructor(data: IdpUser | null) {
		this.#data = data;
	}

	get id(): string {
		return this.#data?.username ?? '';
	}

	get isAnonymous(): boolean {
		return this.#data === null;
	}

	get isGroup(): boolean {
		return false;
	}

	get isAdmin(): boolean {
		// Role ids are hierarchical ("site/editor"): the holder of administrator, or of
		// a role below it, is an administrator, as the server decides. A role named
		// "administrator" below another role ("site/administrator") is not.
		return !!this.#data?.roles?.some(
			r => r.roleId === 'administrator' || (r.roleId || '').startsWith('administrator/')
		);
	}

	get fullName(): string {
		return this.#data?.displayName ?? this.#data?.username ?? '';
	}

	get mail(): string {
		return this.#data?.mail ?? '';
	}

	get groups(): IdpGroup[] {
		return this.#data?.effectiveGroups ?? [];
	}

	get lastModified(): Date {
		return this.#data?.lastModified ? new Date(this.#data.lastModified) : new Date();
	}

	/** The user's picture: the photo set in Preferences, or an identicon (see services/avatars.ts). */
	getPhotoURL(): Promise<string> {
		return avatarURL(this.id);
	}
}
