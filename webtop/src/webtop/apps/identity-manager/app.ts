/**
 * Identity Manager Application
 *
 * Management UI for IdP users, groups, and roles.
 * Two-pane layout: list pane on the left, detail pane on the right.
 * The active section (users / groups / roles) is selected from the
 * top toolbar, which also hosts New / Refresh actions and window controls.
 */

import { ApplicationInstance } from "../../services/webtop-service.js";
import { initUi } from "../../ui/index.js";
import { createShellPopupAdapter } from "../../ui/shell-popup-adapter.js";
import { IdpServiceGraphQL } from "../../services/idp-service-graphql.js";
import { SecurityServiceGraphQL } from "../../services/security-service-graphql.js";
import type { SignInPolicy } from "../../graphql/types.js";
import {
	createLocalizationSnapshot,
	refreshLocalization,
	handleLocalizationMessage,
	translate,
	formatDate,
} from "../../composables/use-localization.js";
import type {
	IdpUser,
	IdpRole,
	IdpRoleTreeNode,
	IdpGroup,
	IdpGroupTreeNode,
	IdpMutationError,
	Passkey,
	UserSecurity,
} from "../../graphql/types.js";

type SectionName = 'users' | 'groups' | 'roles';
type UserSubTab = 'profile' | 'security' | 'membership';
type GroupSubTab = 'info' | 'members';

interface DialogState {
	type: string;
	data: Record<string, unknown>;
}

interface FlatGroupNode {
	groupId: string;
	name: string;
	displayName: string | null;
	hasChildren: boolean;
	depth: number;
	matched?: boolean;
}

interface FlatRoleNode {
	roleId: string;
	name: string;
	displayName: string | null;
	hasChildren: boolean;
	depth: number;
	matched?: boolean;
}

const USER_FETCH_PAGE_SIZE = 500;
const USER_FETCH_LIMIT = 1000;

export const App = {
	data() {
		return {
			// Readiness gate for the whole screen (see the <template v-if> in
			// index.html). Flipped by appLaunch() once the component templates
			// are present, so no component element is connected before its
			// <template> exists.
			isReady: false,
			instance: null as ApplicationInstance | null,
			currentUserId: '' as string,
			idp: null as IdpServiceGraphQL | null,
			messageListener: null as ((event: MessageEvent) => void) | null,
			// Reactive Localization snapshot — see composables/use-localization.ts.
			localization: createLocalizationSnapshot(),

			// General state
			isLoading: false,
			errorMessage: '',
			activeSection: 'users' as SectionName,

			// Users
			userList: [] as IdpUser[],
			selectedUser: null as IdpUser | null,
			userSearch: '',
			userSubTab: 'profile' as UserSubTab,
			editForm: {
				sn: '',
				givenName: '',
				displayName: '',
				mail: '',
				// Save the address as confirmed on the administrator's word.
				mailVerified: false,
				enabled: true,
			},
			passwordForm: {
				newPassword: '',
			},
			// Second factors of the selected user (null when not loaded / not visible)
			securityService: null as SecurityServiceGraphQL | null,
			userSecurity: null as UserSecurity | null,
			securityLoading: false,
			// What the IdP offers: when passwords are off, users without a
			// confirmed email address are flagged (they cannot get a sign-in code).
			signInPolicy: { password: 'AVAILABLE', emailCode: 'UNAVAILABLE', passkey: 'UNAVAILABLE', mailVerification: false } as SignInPolicy,
			pendingRoleChanges: {} as Record<string, boolean>,

			// Groups
			groupTree: [] as IdpGroupTreeNode[],
			flatGroupTree: [] as FlatGroupNode[],
			filteredGroupTree: [] as FlatGroupNode[],
			expandedGroups: {} as Record<string, boolean>,
			selectedGroup: null as IdpGroup | null,
			groupSearch: '',
			groupSubTab: 'info' as GroupSubTab,
			groupEditForm: {
				displayName: '',
				description: '',
			},
			groupMembers: [] as IdpUser[],
			memberSearchQuery: '',
			memberCandidates: [] as (IdpUser & { alreadyMember?: boolean; staged?: boolean })[],
			memberHighlightIndex: -1,
			stagedMembers: [] as IdpUser[],
			memberSearchTimer: null as ReturnType<typeof setTimeout> | null,

			// Roles
			roleTree: [] as IdpRoleTreeNode[],
			flatRoleTree: [] as FlatRoleNode[],
			filteredRoleTree: [] as FlatRoleNode[],
			allRolesFlat: [] as FlatRoleNode[],
			expandedRoles: {} as Record<string, boolean>,
			selectedRole: null as IdpRole | null,
			roleSearch: '',
			roleEditForm: {
				displayName: '',
				description: '',
			},

			// Sidebar
			sidebarPanelVisible: true,
			sidebarPanelWidth: 280,

			// Dialog
			dialog: {
				type: '',
				data: {} as Record<string, unknown>,
			} as DialogState,
			// True while a create request is in flight: the dialog stays as it
			// is, with its buttons disabled, until the result is known.
			dialogBusy: false,
			// Why a create request was refused. Shown at the top of the create
			// dialog's body, so the input stays in view while it is corrected.
			dialogError: '',
		};
	},

	computed: {
		// Placeholder text for the search input in the left pane
		searchPlaceholder(): string {
			if (this.activeSection === 'users') return this.t('app.identity-manager.search.users', undefined, 'Search users...');
			if (this.activeSection === 'groups') return this.t('app.identity-manager.search.groups', undefined, 'Search groups...');
			return this.t('app.identity-manager.search.roles', undefined, 'Search roles...');
		},

		// Tooltip for the [+] (New) button
		newActionTitle(): string {
			if (this.activeSection === 'users') return this.t('app.identity-manager.action.newUser', undefined, 'New User');
			if (this.activeSection === 'groups') return this.t('app.identity-manager.action.newGroup', undefined, 'New Group');
			return this.t('app.identity-manager.action.newRole', undefined, 'New Role');
		},

		// Two-way binding for the search input — routed to the active section
		currentSearchQuery: {
			get(): string {
				if (this.activeSection === 'users') return this.userSearch;
				if (this.activeSection === 'groups') return this.groupSearch;
				return this.roleSearch;
			},
			set(v: string) {
				if (this.activeSection === 'users') this.userSearch = v;
				else if (this.activeSection === 'groups') this.groupSearch = v;
				else this.roleSearch = v;
			},
		},

		// Item lists for the create-group / create-role parent pickers.
		// '' encodes root level; depth is indicated by indentation (as before).
		parentGroupItems(): any[] {
			return [
				{ value: '', label: this.t('app.identity-manager.dialog.rootLevel', undefined, '(Root level)') },
				...(this.flatGroupTree as FlatGroupNode[]).map((g) => ({
					value: g.groupId,
					label: '  '.repeat(g.depth) + (g.displayName || g.name),
				})),
			];
		},

		parentRoleItems(): any[] {
			return [
				{ value: '', label: this.t('app.identity-manager.dialog.rootLevel', undefined, '(Root level)') },
				...(this.allRolesFlat as FlatRoleNode[]).map((r) => ({
					value: r.roleId,
					label: '  '.repeat(r.depth) + (r.displayName || r.name),
				})),
			];
		},

		// Sub-tab definitions for the detail pane
		userTabItems(): any[] {
			return [
				{ key: 'profile', label: this.t('app.identity-manager.user.tab.profile', undefined, 'Profile'), icon: 'bi-person' },
				{ key: 'security', label: this.t('app.identity-manager.user.tab.security', undefined, 'Security'), icon: 'bi-shield-lock' },
				{ key: 'membership', label: this.t('app.identity-manager.user.tab.membership', undefined, 'Membership'), icon: 'bi-diagram-3' },
			];
		},

		groupTabItems(): any[] {
			return [
				{ key: 'info', label: this.t('app.identity-manager.group.tab.info', undefined, 'Information'), icon: 'bi-info-circle' },
				{ key: 'members', label: this.t('app.identity-manager.group.tab.members', undefined, 'Members'), icon: 'bi-people' },
			];
		},

		roleTabItems(): any[] {
			return [
				{ key: 'info', label: this.t('app.identity-manager.role.tab.info', undefined, 'Information'), icon: 'bi-info-circle' },
			];
		},

		// Client-side filtered user list
		displayedUsers(): IdpUser[] {
			const q = this.userSearch.trim().toLowerCase();
			if (!q) return this.userList;
			return (this.userList as IdpUser[]).filter((u) =>
				u.username.toLowerCase().includes(q) ||
				(u.displayName && u.displayName.toLowerCase().includes(q)) ||
				(u.mail && u.mail.toLowerCase().includes(q)) ||
				(u.sn && u.sn.toLowerCase().includes(q)) ||
				(u.givenName && u.givenName.toLowerCase().includes(q))
			);
		},

		// Status bar text for the active section
		listStatusText(): string {
			if (this.activeSection === 'users') {
				const total = this.userList.length;
				if (this.userSearch.trim()) {
					return this.t('app.identity-manager.status.usersFiltered', { shown: this.displayedUsers.length, total }, `${this.displayedUsers.length} of ${total} user(s)`);
				}
				return this.t('app.identity-manager.status.users', { count: total }, `${total} user(s)`);
			}
			if (this.activeSection === 'groups') {
				const total = this.flatGroupTree.length;
				if (this.groupSearch.trim()) {
					const matched = (this.filteredGroupTree as FlatGroupNode[])
						.filter((n) => n.matched).length;
					return this.t('app.identity-manager.status.groupsFiltered', { shown: matched, total }, `${matched} of ${total} group(s)`);
				}
				return this.t('app.identity-manager.status.groups', { count: total }, `${total} group(s)`);
			}
			const total = this.flatRoleTree.length;
			if (this.roleSearch.trim()) {
				const matched = (this.filteredRoleTree as FlatRoleNode[])
					.filter((n) => n.matched).length;
				return this.t('app.identity-manager.status.rolesFiltered', { shown: matched, total }, `${matched} of ${total} role(s)`);
			}
			return this.t('app.identity-manager.status.roles', { count: total }, `${total} role(s)`);
		},

		// True when the selected user is a built-in principal that cannot be deleted
		// (currently the "anonymous" user).
		isProtectedSelectedUser(): boolean {
			if (!this.selectedUser) return false;
			return this.selectedUser.username === 'anonymous';
		},

		// True when the selected group is a built-in principal that cannot be deleted
		// (currently the "everyone" group).
		isProtectedSelectedGroup(): boolean {
			if (!this.selectedGroup) return false;
			return this.selectedGroup.groupId === 'everyone';
		},

		// True when the selected user is the signed-in user. You cannot edit your
		// own account here: disabling it or changing its roles is a self-lockout
		// (also rejected server-side). Edit your own profile via account settings.
		isSelf(): boolean {
			return !!this.selectedUser && !!this.currentUserId
				&& this.selectedUser.username === this.currentUserId;
		},
		passwordDisabled(): boolean {
			return this.signInPolicy.password === 'DISABLED';
		},
	},

	methods: {
		// =====================================================================
		// Localization
		// =====================================================================

		t(messageId: string, params?: Record<string, any>, fallback?: string): string {
			return translate(this.localization, this.instance, messageId, params, fallback);
		},

		/**
		 * The message for the in-band errors of an IdP mutation, in the user's
		 * language. The server sends English text with a code; the messages
		 * this application can meet are mapped here, anything else is shown
		 * as the server sent it.
		 */
		errorText(errors: IdpMutationError[] | null | undefined): string {
			return (errors || []).map((e) => this.localizeError(e)).join('\n');
		},

		localizeError(error: IdpMutationError): string {
			const message = error?.message || '';
			const p = 'app.identity-manager.error.';
			const kinds: Record<string, [string, string]> = {
				user: ['app.identity-manager.kind.user', 'user'],
				group: ['app.identity-manager.kind.group', 'group'],
				role: ['app.identity-manager.kind.role', 'role'],
			};
			let m: RegExpMatchArray | null;
			if ((m = message.match(/^A (user|group|role) with the same id already exists: (.*)$/))) {
				const kind = this.t(kinds[m[1]][0], undefined, kinds[m[1]][1]);
				return this.t(p + 'idExists', { kind, id: m[2] }, `A ${kind} with the same ID already exists: ${m[2]}`);
			}
			if (message === 'Role already exists') {
				return this.t(p + 'roleExists', undefined, 'A role with the same ID already exists.');
			}
			const named: [RegExp, string, string][] = [
				[/^User not found: (.*)$/, 'userNotFound', 'User not found: {name}'],
				[/^Group not found: (.*)$/, 'groupNotFound', 'Group not found: {name}'],
				[/^Role not found: (.*)$/, 'roleNotFound', 'Role not found: {name}'],
				[/^(?:New parent|Parent) group not found: (.*)$/, 'parentGroupNotFound', 'Parent group not found: {name}'],
				[/^Parent role not found: (.*)$/, 'parentRoleNotFound', 'Parent role not found: {name}'],
				[/^Invalid username: (.*)$/, 'invalidUsername', 'This username cannot be used: {name}'],
				[/^Invalid group name: (.*)$/, 'invalidGroupName', 'This group name cannot be used: {name}'],
				[/^Invalid role name: (.*)$/, 'invalidRoleName', 'This role name cannot be used: {name}'],
			];
			for (const [pattern, key, fallback] of named) {
				if ((m = message.match(pattern))) {
					return this.t(p + key, { name: m[1] }, fallback.replace('{name}', m[1]));
				}
			}
			const fixed: Record<string, [string, string]> = {
				'username is required': ['usernameRequired', 'Enter a username.'],
				'password is required': ['passwordRequired', 'Enter a password.'],
				'name is required': ['nameRequired', 'Enter a name.'],
				'Invalid email address': ['invalidEmail', 'Enter a valid email address.'],
				'Only an administrator can reset a password': ['resetPasswordDenied', 'Only an administrator can reset a password.'],
				'Second factors are not available on this server': ['secondFactorsUnavailable', 'Second factors are not available on this server.'],
			};
			if (fixed[message]) {
				return this.t(p + fixed[message][0], undefined, fixed[message][1]);
			}
			const byCode: Record<string, [string, string]> = {
				SELF_MODIFICATION_FORBIDDEN: ['selfEdit', 'You cannot edit your own account here.'],
				PERMISSION_DENIED: ['permissionDenied', 'You do not have permission for this operation.'],
				HAS_CHILDREN: ['hasChildren', 'It has children and cannot be deleted.'],
				PASSWORD_TOO_WEAK: ['passwordTooWeak', 'The password is too weak.'],
			};
			const entry = byCode[error?.code as string];
			if (entry) {
				return this.t(p + entry[0], undefined, entry[1]);
			}
			return message || this.t(p + 'unknown', undefined, 'The operation failed.');
		},

		// =====================================================================
		// Lifecycle
		// =====================================================================

		async onMounted() {
			const vm = this;

			vm.messageListener = (event: MessageEvent) => {
				if (event.origin !== window.location.origin || event.source !== window.parent) return;
				const { type, ...payload } = event.data || {};
				if (type === 'theme-changed') {
					document.documentElement.dataset.theme = payload.theme;
				}
				if (handleLocalizationMessage(type, vm.localization, vm.instance)) return;
			};
			window.addEventListener('message', vm.messageListener);

			window.appLaunch = async (instance: ApplicationInstance) => {
				vm.instance = vm.$markRaw(instance);
				vm.currentUserId = instance.currentUser?.id || '';
				vm.idp = vm.$markRaw(new IdpServiceGraphQL());
				vm.securityService = vm.$markRaw(new SecurityServiceGraphQL());
				vm.securityService.getSignInPolicy()
					.then((policy: SignInPolicy) => { vm.signInPolicy = policy; })
					.catch((e: unknown) => console.warn('[IdentityManager] Failed to load the sign-in policy:', e));

				const theme = vm.instance.api.theme.currentTheme || 'light';
				document.documentElement.dataset.theme = theme;
				vm.instance.windowTitle = vm.t('app.identity-manager.title', undefined, 'Identity Manager');

				refreshLocalization(vm.localization, vm.instance);

				// --- Readiness gate ---
				// Load the component templates BEFORE the gated markup is
				// compiled, so each <wt-*> element finds its <template> on the
				// single connectedCallback it gets. The popup adapter is passed
				// here as well: wt-select menus escape the window through the
				// shell popup API.
				try {
					await initUi({ popupAdapter: createShellPopupAdapter(instance) });
				} catch (e) {
					console.warn('[IdentityManager] Failed to load component templates:', e);
				}
				vm.isReady = true;
				await new Promise<void>((resolve) => vm.$nextTick(() => resolve()));

				await vm.loadInitialData();

				vm.$nextTick(() => {
					instance.notifyLaunched();
				});
			};
		},

		async onUnmount() {
			const vm = this;
			if (vm.messageListener) {
				window.removeEventListener('message', vm.messageListener);
				vm.messageListener = null;
			}
		},

		async loadInitialData() {
			try {
				this.isLoading = true;
				await Promise.all([
					this.loadUsers(),
					this.loadRoleTree(),
					this.loadGroupTree(),
				]);
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			} finally {
				this.isLoading = false;
			}
		},

		async refresh() {
			try {
				this.errorMessage = '';
				this.isLoading = true;
				if (this.activeSection === 'users') {
					await Promise.all([this.loadUsers(), this.loadRoleTree()]);
				} else if (this.activeSection === 'groups') {
					await this.loadGroupTree();
				} else if (this.activeSection === 'roles') {
					await this.loadRoleTree();
				}
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			} finally {
				this.isLoading = false;
			}
		},

		// =====================================================================
		// Window controls
		// =====================================================================

		onMinimizeWindow() {
			this.instance?.minimize();
		},
		onToggleMaximizeWindow() {
			this.instance?.toggleMaximize();
		},
		onCloseWindow() {
			this.instance?.requestClose();
		},

		toggleSidebarPanel() {
			this.sidebarPanelVisible = !this.sidebarPanelVisible;
		},

		// =====================================================================
		// Section switching / search
		// =====================================================================

		async switchSection(section: SectionName) {
			this.activeSection = section;
			this.errorMessage = '';
			if (section === 'users' && this.userList.length === 0) {
				await this.loadUsers();
			} else if (section === 'groups' && this.flatGroupTree.length === 0) {
				await this.loadGroupTree();
			} else if (section === 'roles' && this.flatRoleTree.length === 0) {
				await this.loadRoleTree();
			}
		},

		onSearchInput() {
			if (this.activeSection === 'groups') {
				this.applyGroupFilter();
			} else if (this.activeSection === 'roles') {
				this.applyRoleFilter();
			}
			// Users: filtered reactively via the displayedUsers computed.
		},

		clearMemberSearch() {
			this.memberSearchQuery = '';
			this.memberCandidates = [];
			this.memberHighlightIndex = -1;
		},

		// =====================================================================
		// User operations
		// =====================================================================

		async loadUsers() {
			try {
				const all: IdpUser[] = [];
				let after: string | undefined = undefined;
				while (all.length < USER_FETCH_LIMIT) {
					const remaining = USER_FETCH_LIMIT - all.length;
					const conn = await this.idp!.listUsers({
						first: Math.min(USER_FETCH_PAGE_SIZE, remaining),
						after,
					});
					for (const e of conn.edges as { node: IdpUser }[]) all.push(e.node);
					if (!conn.pageInfo.hasNextPage || !conn.pageInfo.endCursor) break;
					after = conn.pageInfo.endCursor;
				}
				this.userList = all;
			} catch (err) {
				this.errorMessage = this.t('app.identity-manager.error.loadUsers', { error: err instanceof Error ? err.message : String(err) }, 'Failed to load users: ' + (err instanceof Error ? err.message : String(err)));
			}
		},

		async selectUser(user: IdpUser) {
			try {
				const fullUser = await this.idp!.getUser(user.username);
				if (!fullUser) return;
				this.selectedUser = fullUser;
				this.userSubTab = 'profile';
				this.resetProfileForm();
				this.passwordForm.newPassword = '';
				this.pendingRoleChanges = {};
				await this.loadUserSecurity();
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			}
		},

		/** Fills the Profile form from the selected user as saved. */
		resetProfileForm() {
			const user = this.selectedUser as IdpUser | null;
			if (!user) return;
			this.editForm = {
				sn: user.sn || '',
				givenName: user.givenName || '',
				displayName: user.displayName || '',
				mail: user.mail || '',
				mailVerified: false,
				enabled: user.enabled,
			};
		},

		/**
		 * Reloads the selected user after a save on one tab. The open tab and
		 * the other tabs' unsaved edits stay as they are; only the part that
		 * was just saved is taken back from the server.
		 */
		async reloadSelectedUser(saved: { profile?: boolean; roles?: boolean }) {
			if (!this.selectedUser) return;
			const fullUser = await this.idp!.getUser(this.selectedUser.username);
			if (!fullUser) return;
			this.selectedUser = fullUser;
			if (saved.profile) this.resetProfileForm();
			if (saved.roles) this.pendingRoleChanges = {};
		},

		/** Takes back an address that waits for the user's confirmation. */
		async withdrawPendingMail() {
			if (!this.selectedUser || this.isSelf) return;
			this.editForm.mail = this.selectedUser.mail || '';
			this.editForm.mailVerified = false;
			await this.saveUser();
		},

		userHasRole(roleId: string): boolean {
			if (!this.selectedUser) return false;
			if (roleId in this.pendingRoleChanges) return this.pendingRoleChanges[roleId];
			return this.selectedUser.roles.some((r: IdpRole) => r.roleId === roleId);
		},

		toggleUserRole(roleId: string, checked: boolean) {
			this.pendingRoleChanges[roleId] = checked;
		},

		async saveUser() {
			if (!this.selectedUser) return;
			// Guard: editing your own account here is blocked (the UI also disables the
			// controls, and the server rejects self-disable / self-role changes).
			if (this.isSelf) {
				this.errorMessage = this.t('app.identity-manager.error.selfEdit', undefined,
					'You cannot edit your own account here.');
				return;
			}
			try {
				this.errorMessage = '';
				const username = this.selectedUser.username;

				const result = await this.idp!.updateUser({
					username,
					sn: this.editForm.sn || undefined,
					givenName: this.editForm.givenName || undefined,
					displayName: this.editForm.displayName || undefined,
					// The address as entered: a cleared field clears it, the current
					// one withdraws a pending address, a new one waits for the user.
					mail: this.editForm.mail.trim(),
					mailVerified: this.editForm.mailVerified || undefined,
					enabled: this.editForm.enabled,
				});
				if (result.errors) {
					this.errorMessage = this.errorText(result.errors);
					return;
				}

				await this.reloadSelectedUser({ profile: true });
				await this.loadUsers();
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			}
		},

		/**
		 * Saves the role checkboxes of the Security tab. Only the roles are
		 * sent: an unsaved edit on the Profile tab is neither saved nor
		 * checked here.
		 */
		async saveUserRoles() {
			if (!this.selectedUser) return;
			if (this.isSelf) {
				this.errorMessage = this.t('app.identity-manager.error.selfEdit', undefined,
					'You cannot edit your own account here.');
				return;
			}
			try {
				this.errorMessage = '';
				const username = this.selectedUser.username;
				const rolesToAssign: string[] = [];
				const rolesToRevoke: string[] = [];
				for (const [roleId, checked] of Object.entries(this.pendingRoleChanges)) {
					const hasNow = this.selectedUser.roles.some((r: IdpRole) => r.roleId === roleId);
					if (checked && !hasNow) rolesToAssign.push(roleId);
					if (!checked && hasNow) rolesToRevoke.push(roleId);
				}
				const errors: string[] = [];
				if (rolesToAssign.length > 0) {
					const result = await this.idp!.assignRoles({ username, roles: rolesToAssign });
					if (result.errors) errors.push(...result.errors.map((e: IdpMutationError) => this.errorText([e])));
				}
				if (rolesToRevoke.length > 0) {
					const result = await this.idp!.revokeRoles({ username, roles: rolesToRevoke });
					if (result.errors) errors.push(...result.errors.map((e: IdpMutationError) => this.errorText([e])));
				}
				if (errors.length > 0) {
					this.errorMessage = errors.join('\n');
					// Show what was saved; the checkboxes that failed stay pending.
					await this.reloadSelectedUser({});
					return;
				}

				await this.reloadSelectedUser({ roles: true });
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			}
		},

		async resetUserPassword() {
			if (!this.selectedUser || !this.passwordForm.newPassword) return;
			try {
				this.errorMessage = '';
				const result = await this.idp!.resetPassword({
					username: this.selectedUser.username,
					newPassword: this.passwordForm.newPassword,
				});
				if (result.errors) {
					this.errorMessage = this.errorText(result.errors);
					return;
				}
				this.passwordForm.newPassword = '';
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			}
		},

		async removeUserFromGroup(groupId: string) {
			if (!this.selectedUser) return;
			try {
				this.errorMessage = '';
				const result = await this.idp!.removeGroupMembers({
					groupId,
					usernames: [this.selectedUser.username],
				});
				if (result.errors) {
					this.errorMessage = this.errorText(result.errors);
					return;
				}
				await this.reloadSelectedUser({});
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			}
		},

		// ---- second factors (recovery) ----

		async loadUserSecurity() {
			this.userSecurity = null;
			if (!this.selectedUser || this.selectedUser.isService || this.isSelf || !this.securityService) return;
			this.securityLoading = true;
			try {
				this.userSecurity = await this.securityService.getUserSecurity(this.selectedUser.username);
			} catch (err) {
				console.warn('[IdentityManager] security load failed:', err);
			} finally {
				this.securityLoading = false;
			}
		},

		confirmDisableTotp() {
			if (!this.selectedUser) return;
			this.dialog = {
				type: 'confirmDelete',
				data: {
					message: this.t('app.identity-manager.dialog.disableTotpConfirm', { name: this.selectedUser.username }, `Turn off two-step verification for "${this.selectedUser.username}"? Their authenticator app entry and backup codes stop working.`),
					target: 'totp',
					id: this.selectedUser.username,
				},
			};
		},

		confirmDeletePasskey(passkey: Passkey) {
			if (!this.selectedUser) return;
			const name = passkey.displayName || this.t('app.identity-manager.user.passkeyUnnamed', undefined, 'Passkey');
			this.dialog = {
				type: 'confirmDelete',
				data: {
					message: this.t('app.identity-manager.dialog.deletePasskeyConfirm', { name, user: this.selectedUser.username }, `Delete the passkey "${name}" of "${this.selectedUser.username}"? It will no longer sign them in.`),
					target: 'passkey',
					id: this.selectedUser.username,
					passkeyId: passkey.id,
				},
			};
		},

		confirmDeleteUser() {
			if (!this.selectedUser) return;
			this.dialog = {
				type: 'confirmDelete',
				data: {
					message: this.t('app.identity-manager.dialog.deleteUserConfirm', { name: this.selectedUser.username }, `Delete user "${this.selectedUser.username}"? Their access permissions are removed as well. This action cannot be undone.`),
					target: 'user',
					id: this.selectedUser.username,
				},
			};
		},

		// =====================================================================
		// Group operations
		// =====================================================================

		async loadGroupTree() {
			try {
				this.groupTree = await this.idp!.getGroupTree({ maxDepth: 20 });
				this.rebuildFlatGroupTree();
			} catch (err) {
				this.errorMessage = this.t('app.identity-manager.error.loadGroups', { error: err instanceof Error ? err.message : String(err) }, 'Failed to load groups: ' + (err instanceof Error ? err.message : String(err)));
			}
		},

		rebuildFlatGroupTree() {
			// flatGroupTree always contains every node (regardless of expansion or
			// search), so it can serve as the "total" count and back the parent
			// picker dropdown.
			const flat: FlatGroupNode[] = [];
			const walkAll = (nodes: IdpGroupTreeNode[]) => {
				for (const node of nodes) {
					flat.push({
						groupId: node.groupId,
						name: node.name,
						displayName: node.displayName,
						hasChildren: node.hasChildren,
						depth: node.depth,
					});
					if (node.children) walkAll(node.children);
				}
			};
			walkAll(this.groupTree);
			this.flatGroupTree = flat;
			this.applyGroupFilter();
		},

		applyGroupFilter() {
			const q = this.groupSearch.trim().toLowerCase();

			if (!q) {
				// No search: respect manual expansion state.
				const result: FlatGroupNode[] = [];
				const walk = (nodes: IdpGroupTreeNode[]) => {
					for (const node of nodes) {
						result.push({
							groupId: node.groupId,
							name: node.name,
							displayName: node.displayName,
							hasChildren: node.hasChildren,
							depth: node.depth,
							matched: false,
						});
						if (this.expandedGroups[node.groupId] && node.children) {
							walk(node.children);
						}
					}
				};
				walk(this.groupTree);
				this.filteredGroupTree = result;
				return;
			}

			// Search mode: include matching nodes plus their ancestors. Children
			// of matches are hidden. Branches containing a match are auto-expanded.
			const matches = new Set<string>();
			const visible = new Set<string>();
			const walkCollect = (nodes: IdpGroupTreeNode[], ancestors: string[]) => {
				for (const node of nodes) {
					const hit =
						node.name.toLowerCase().includes(q) ||
						(node.displayName !== null && node.displayName.toLowerCase().includes(q)) ||
						node.groupId.toLowerCase().includes(q);
					if (hit) {
						matches.add(node.groupId);
						visible.add(node.groupId);
						for (const a of ancestors) visible.add(a);
					}
					if (node.children) {
						ancestors.push(node.groupId);
						walkCollect(node.children, ancestors);
						ancestors.pop();
					}
				}
			};
			walkCollect(this.groupTree, []);

			const result: FlatGroupNode[] = [];
			const walkVisible = (nodes: IdpGroupTreeNode[]) => {
				for (const node of nodes) {
					if (!visible.has(node.groupId)) continue;
					const isMatch = matches.has(node.groupId);
					result.push({
						groupId: node.groupId,
						name: node.name,
						displayName: node.displayName,
						hasChildren: node.hasChildren,
						depth: node.depth,
						matched: isMatch,
					});
					// Hide children of matched nodes; descend only through ancestors.
					if (!isMatch && node.children) walkVisible(node.children);
				}
			};
			walkVisible(this.groupTree);
			this.filteredGroupTree = result;
		},

		toggleGroupExpand(node: FlatGroupNode) {
			if (!node.hasChildren) return;
			// Manual expansion only applies when not searching.
			if (this.groupSearch.trim()) return;
			this.expandedGroups[node.groupId] = !this.expandedGroups[node.groupId];
			this.applyGroupFilter();
		},

		async selectGroup(node: FlatGroupNode) {
			try {
				const group = await this.idp!.getGroup(node.groupId);
				if (!group) return;
				this.selectedGroup = group;
				this.groupSubTab = 'info';
				this.groupEditForm = {
					displayName: group.displayName || '',
					description: group.description || '',
				};
				this.groupMembers = [];
				this.memberSearchQuery = '';
				this.memberCandidates = [];
				this.memberHighlightIndex = -1;
				this.stagedMembers = [];
				await this.loadGroupMembers();
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			}
		},

		async loadGroupMembers() {
			if (!this.selectedGroup) return;
			try {
				const conn = await this.idp!.listUsers({
					first: 500,
					groupId: this.selectedGroup.groupId,
				});
				this.groupMembers = conn.edges.map((e: { node: IdpUser }) => e.node);
			} catch {
				this.groupMembers = [];
			}
		},

		async saveGroup() {
			if (!this.selectedGroup) return;
			try {
				this.errorMessage = '';
				const result = await this.idp!.updateGroup({
					groupId: this.selectedGroup.groupId,
					displayName: this.groupEditForm.displayName || undefined,
					description: this.groupEditForm.description || undefined,
				});
				if (result.errors) {
					this.errorMessage = this.errorText(result.errors);
					return;
				}
				await this.loadGroupTree();
				if (result.group) {
					this.selectedGroup = result.group;
				}
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			}
		},

		searchMemberCandidates() {
			if (this.memberSearchTimer) {
				clearTimeout(this.memberSearchTimer);
			}
			const query = this.memberSearchQuery.trim();
			if (!query || query.length < 1) {
				this.memberCandidates = [];
				this.memberHighlightIndex = -1;
				return;
			}
			this.memberSearchTimer = setTimeout(async () => {
				try {
					const conn = await this.idp!.listUsers({
						first: 20,
						query,
					});
					const candidates = conn.edges.map((e: { node: IdpUser }) => e.node);
					const memberUsernames = new Set(this.groupMembers.map((m: IdpUser) => m.username));
					const stagedUsernames = new Set(this.stagedMembers.map((s: IdpUser) => s.username));
					this.memberCandidates = candidates.map((u: IdpUser) => ({
						...u,
						alreadyMember: memberUsernames.has(u.username),
						staged: stagedUsernames.has(u.username),
					}));
					this.memberHighlightIndex = -1;
				} catch {
					this.memberCandidates = [];
				}
			}, 200);
		},

		handleMemberSearchKeydown(event: KeyboardEvent) {
			const len = this.memberCandidates.length;
			if (len === 0) return;

			if (event.key === 'ArrowDown') {
				event.preventDefault();
				this.memberHighlightIndex = (this.memberHighlightIndex + 1) % len;
			} else if (event.key === 'ArrowUp') {
				event.preventDefault();
				this.memberHighlightIndex = (this.memberHighlightIndex - 1 + len) % len;
			} else if (event.key === 'Enter') {
				event.preventDefault();
				if (this.memberHighlightIndex >= 0 && this.memberHighlightIndex < len) {
					this.stageCandidate(this.memberCandidates[this.memberHighlightIndex]);
				}
			} else if (event.key === 'Escape') {
				this.memberCandidates = [];
				this.memberHighlightIndex = -1;
			}
		},

		stageCandidate(candidate: IdpUser & { alreadyMember?: boolean; staged?: boolean }) {
			if (candidate.alreadyMember || candidate.staged) return;
			this.stagedMembers.push({
				username: candidate.username,
				displayName: candidate.displayName,
				mail: candidate.mail,
			} as IdpUser);
			const idx = this.memberCandidates.findIndex(
				(c: IdpUser) => c.username === candidate.username
			);
			if (idx >= 0) {
				this.memberCandidates[idx] = { ...this.memberCandidates[idx], staged: true };
			}
			this.memberSearchQuery = '';
			this.memberCandidates = [];
			this.memberHighlightIndex = -1;
		},

		unstageCandidate(user: IdpUser) {
			this.stagedMembers = this.stagedMembers.filter(
				(s: IdpUser) => s.username !== user.username
			);
		},

		async addStagedMembers() {
			if (!this.selectedGroup || this.stagedMembers.length === 0) return;
			try {
				this.errorMessage = '';
				const usernames = this.stagedMembers.map((s: IdpUser) => s.username);
				const result = await this.idp!.addGroupMembers({
					groupId: this.selectedGroup.groupId,
					usernames,
				});
				if (result.errors) {
					this.errorMessage = this.errorText(result.errors);
					return;
				}
				this.stagedMembers = [];
				this.memberSearchQuery = '';
				this.memberCandidates = [];
				await this.loadGroupMembers();
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			}
		},

		async removeGroupMember(username: string) {
			if (!this.selectedGroup) return;
			try {
				this.errorMessage = '';
				const result = await this.idp!.removeGroupMembers({
					groupId: this.selectedGroup.groupId,
					usernames: [username],
				});
				if (result.errors) {
					this.errorMessage = this.errorText(result.errors);
					return;
				}
				await this.loadGroupMembers();
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			}
		},

		confirmDeleteGroup() {
			if (!this.selectedGroup) return;
			this.dialog = {
				type: 'confirmDelete',
				data: {
					message: this.t('app.identity-manager.dialog.deleteGroupConfirm', { name: this.selectedGroup.groupId }, `Delete group "${this.selectedGroup.groupId}"? This will also delete all child groups, and the access permissions granted to them are removed.`),
					target: 'group',
					id: this.selectedGroup.groupId,
				},
			};
		},

		// =====================================================================
		// Role operations
		// =====================================================================

		async loadRoleTree() {
			try {
				this.roleTree = await this.idp!.getRoleTree({ maxDepth: 20 });
				this.rebuildFlatRoleTree();
			} catch (err) {
				this.errorMessage = this.t('app.identity-manager.error.loadRoles', { error: err instanceof Error ? err.message : String(err) }, 'Failed to load roles: ' + (err instanceof Error ? err.message : String(err)));
			}
		},

		rebuildFlatRoleTree() {
			// flatRoleTree / allRolesFlat hold every node (regardless of expansion
			// or search). They drive the total count, the role checklist on the
			// user Security tab, and the parent role picker.
			const allFlat: FlatRoleNode[] = [];
			const walkAll = (nodes: IdpRoleTreeNode[]) => {
				for (const node of nodes) {
					allFlat.push({
						roleId: node.roleId,
						name: node.name,
						displayName: node.displayName,
						hasChildren: node.hasChildren,
						depth: node.depth,
					});
					if (node.children) walkAll(node.children);
				}
			};
			walkAll(this.roleTree);
			this.allRolesFlat = allFlat;
			this.flatRoleTree = allFlat.slice();
			this.applyRoleFilter();
		},

		applyRoleFilter() {
			const q = this.roleSearch.trim().toLowerCase();

			if (!q) {
				const result: FlatRoleNode[] = [];
				const walk = (nodes: IdpRoleTreeNode[]) => {
					for (const node of nodes) {
						result.push({
							roleId: node.roleId,
							name: node.name,
							displayName: node.displayName,
							hasChildren: node.hasChildren,
							depth: node.depth,
							matched: false,
						});
						if (this.expandedRoles[node.roleId] && node.children) {
							walk(node.children);
						}
					}
				};
				walk(this.roleTree);
				this.filteredRoleTree = result;
				return;
			}

			const matches = new Set<string>();
			const visible = new Set<string>();
			const walkCollect = (nodes: IdpRoleTreeNode[], ancestors: string[]) => {
				for (const node of nodes) {
					const hit =
						node.name.toLowerCase().includes(q) ||
						(node.displayName !== null && node.displayName.toLowerCase().includes(q)) ||
						node.roleId.toLowerCase().includes(q);
					if (hit) {
						matches.add(node.roleId);
						visible.add(node.roleId);
						for (const a of ancestors) visible.add(a);
					}
					if (node.children) {
						ancestors.push(node.roleId);
						walkCollect(node.children, ancestors);
						ancestors.pop();
					}
				}
			};
			walkCollect(this.roleTree, []);

			const result: FlatRoleNode[] = [];
			const walkVisible = (nodes: IdpRoleTreeNode[]) => {
				for (const node of nodes) {
					if (!visible.has(node.roleId)) continue;
					const isMatch = matches.has(node.roleId);
					result.push({
						roleId: node.roleId,
						name: node.name,
						displayName: node.displayName,
						hasChildren: node.hasChildren,
						depth: node.depth,
						matched: isMatch,
					});
					if (!isMatch && node.children) walkVisible(node.children);
				}
			};
			walkVisible(this.roleTree);
			this.filteredRoleTree = result;
		},

		toggleRoleExpand(node: FlatRoleNode) {
			if (!node.hasChildren) return;
			if (this.roleSearch.trim()) return;
			this.expandedRoles[node.roleId] = !this.expandedRoles[node.roleId];
			this.applyRoleFilter();
		},

		async selectRole(node: FlatRoleNode) {
			try {
				const fullRole = await this.idp!.getRole(node.roleId);
				if (!fullRole) return;
				this.selectedRole = fullRole;
				this.roleEditForm = {
					displayName: fullRole.displayName || '',
					description: fullRole.description || '',
				};
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			}
		},

		async saveRole() {
			if (!this.selectedRole) return;
			try {
				this.errorMessage = '';
				const result = await this.idp!.updateRole({
					roleId: this.selectedRole.roleId,
					displayName: this.roleEditForm.displayName || undefined,
					description: this.roleEditForm.description || undefined,
				});
				if (result.errors) {
					this.errorMessage = this.errorText(result.errors);
					return;
				}
				await this.loadRoleTree();
				if (result.role) {
					this.selectedRole = result.role;
				}
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			}
		},

		confirmDeleteRole() {
			if (!this.selectedRole) return;
			this.dialog = {
				type: 'confirmDelete',
				data: {
					message: this.t('app.identity-manager.dialog.deleteRoleConfirm', { name: this.selectedRole.roleId }, `Delete role "${this.selectedRole.roleId}"? This will also delete all child roles, remove it from all users, and remove the access permissions granted to them.`),
					target: 'role',
					id: this.selectedRole.roleId,
				},
			};
		},

		// =====================================================================
		// Create dialogs (with shell-rendered popups for parent pickers)
		// =====================================================================

		showCreateDialog() {
			this.dialogError = '';
			if (this.activeSection === 'users') {
				this.dialog = {
					type: 'createUser',
					data: { username: '', password: '', displayName: '', mail: '', mailVerified: false, service: false },
				};
			} else if (this.activeSection === 'groups') {
				this.dialog = {
					type: 'createGroup',
					data: {
						name: '',
						parentGroupId: this.selectedGroup ? this.selectedGroup.groupId : '',
						displayName: '',
					},
				};
			} else if (this.activeSection === 'roles') {
				this.dialog = {
					type: 'createRole',
					data: {
						name: '',
						parentRoleId: this.selectedRole ? this.selectedRole.roleId : '',
						displayName: '',
						description: '',
					},
				};
			}
		},

		closeDialog() {
			this.dialog = { type: '', data: {} };
			this.dialogError = '';
		},

		/**
		 * Cancel, ✕ and Escape of a create dialog. Ignored while the request
		 * is in flight, and while a notice is shown on top of the dialog (the
		 * notice is what Escape closes then).
		 */
		dismissDialog() {
			if (this.dialogBusy || this.errorMessage) return;
			this.closeDialog();
		},

		/**
		 * Create button of the New User dialog. An id in use is refused here,
		 * before anything else is asked. An id that a deleted user held leads
		 * to what that user left (chat history, application data), so it is
		 * confirmed first in the confirmUsedId dialog.
		 */
		async createUser() {
			if (this.dialogBusy) return;
			const d = this.dialog.data;
			const username = ((d.username as string) || '').trim();
			d.username = username;
			await this.checkIdAndCreate('user', username, d,
				() => this.idp!.getUser(username),
				async () => {
					const used = await this.idp!.getUsedUserId(username);
					return used ? { lastDeleted: used.lastDeleted, lastRenamed: null } : null;
				});
		},

		/**
		 * Create button of the New Group dialog: the same checks as for a user,
		 * on the group's hierarchical id (a group that was moved or renamed
		 * away also leaves its id behind).
		 */
		async createGroup() {
			if (this.dialogBusy) return;
			const d = this.dialog.data;
			const name = ((d.name as string) || '').trim();
			d.name = name;
			const groupId = d.parentGroupId ? `${d.parentGroupId}/${name}` : name;
			await this.checkIdAndCreate('group', groupId, d,
				() => this.idp!.getGroup(groupId),
				async () => {
					const used = await this.idp!.getUsedGroupId(groupId);
					return used ? { lastDeleted: used.lastDeleted, lastRenamed: used.lastRenamed } : null;
				});
		},

		/** Create button of the New Role dialog: the same checks as for a user, on the role's hierarchical id. */
		async createRole() {
			if (this.dialogBusy) return;
			const d = this.dialog.data;
			const name = ((d.name as string) || '').trim();
			d.name = name;
			const roleId = d.parentRoleId ? `${d.parentRoleId}/${name}` : name;
			await this.checkIdAndCreate('role', roleId, d,
				() => this.idp!.getRole(roleId),
				async () => {
					const used = await this.idp!.getUsedRoleId(roleId);
					return used ? { lastDeleted: used.lastDeleted, lastRenamed: null } : null;
				});
		},

		/**
		 * Refuses an id that a user, group or role of the kind holds now, asks
		 * the confirmUsedId dialog when the id history knows it, and creates
		 * otherwise.
		 */
		async checkIdAndCreate(
			kind: 'user' | 'group' | 'role',
			id: string,
			form: Record<string, unknown>,
			findExisting: () => Promise<unknown>,
			findUsed: () => Promise<{ lastDeleted: string | null; lastRenamed: string | null } | null>,
		) {
			this.dialogBusy = true;
			try {
				this.dialogError = '';
				// The id history also lists the ids held now, so look for a
				// holder first: it gets the notice, not the re-creation warning.
				let existing: unknown = null;
				try {
					existing = await findExisting();
				} catch (err) {
					// Left to the server, which refuses an id in use.
					console.warn(`Failed to look for an existing ${kind}`, err);
				}
				if (existing) {
					this.dialogError = this.localizeError({
						field: null,
						message: `A ${kind} with the same id already exists: ${id}`,
						code: 'ALREADY_EXISTS',
					});
					return;
				}
				try {
					const used = await findUsed();
					if (used) {
						this.dialog = {
							type: 'confirmUsedId',
							data: { kind, form: { ...form }, lastDeleted: used.lastDeleted, lastRenamed: used.lastRenamed },
						};
						return;
					}
				} catch (err) {
					// The history only adds a warning: it never stops the creation.
					console.warn(`Failed to read the ${kind} id history`, err);
				}
				await this.submitCreate(kind, form);
			} finally {
				this.dialogBusy = false;
			}
		},

		/** Creates a user, group or role; false when it failed (dialogError says why). */
		async submitCreate(kind: 'user' | 'group' | 'role', d: Record<string, unknown>): Promise<boolean> {
			if (kind === 'group') return this.submitCreateGroup(d);
			if (kind === 'role') return this.submitCreateRole(d);
			return this.submitCreateUser(d);
		},

		/**
		 * Creates the user, group or role after the administrator confirmed the
		 * used id. The confirmation stays open while it is created; only a
		 * failure leads back to the form, with the input kept and the reason
		 * shown in it.
		 */
		async confirmUsedId() {
			if (this.dialogBusy) return;
			const kind = this.dialog.data.kind as 'user' | 'group' | 'role';
			const form = this.dialog.data.form as Record<string, unknown>;
			this.dialogBusy = true;
			try {
				const created = await this.submitCreate(kind, form);
				if (!created) {
					this.dialog = { type: this.createDialogType(kind), data: form };
				}
			} finally {
				this.dialogBusy = false;
			}
		},

		/** Cancel of the used-id confirmation: back to the form with the input kept. */
		cancelUsedId() {
			if (this.dialogBusy || this.dialog.type !== 'confirmUsedId') return;
			this.dialog = {
				type: this.createDialogType(this.dialog.data.kind as 'user' | 'group' | 'role'),
				data: this.dialog.data.form as Record<string, unknown>,
			};
		},

		createDialogType(kind: 'user' | 'group' | 'role'): string {
			return kind === 'group' ? 'createGroup' : kind === 'role' ? 'createRole' : 'createUser';
		},

		/** Title, lead and detail of the used-id confirmation, for the kind it asks about. */
		usedIdText(part: 'Title' | 'Lead' | 'Detail'): string {
			const kind = this.dialog.data.kind as 'user' | 'group' | 'role';
			const fallbacks: Record<string, Record<string, string>> = {
				user: {
					Title: 'Confirm User ID',
					Lead: 'This user ID has been used before.',
					Detail: 'If you re-create a user with this ID, past chat history and the history and data of each app may carry over and become visible to the new user. Make sure the re-creation is intended, and take care with the data that carries over.',
				},
				group: {
					Title: 'Confirm Group ID',
					Lead: 'This group ID has been used before.',
					Detail: 'If you re-create a group with this ID, the history and data of each app and the settings that name this ID may carry over and become visible to the members of the new group. Make sure the re-creation is intended, and take care with the data that carries over.',
				},
				role: {
					Title: 'Confirm Role ID',
					Lead: 'This role ID has been used before.',
					Detail: 'If you re-create a role with this ID, the history and data of each app and the settings that name this ID may carry over and become visible to the users who hold the new role. Make sure the re-creation is intended, and take care with the data that carries over.',
				},
			};
			const key = kind === 'group' ? 'usedGroupId' : kind === 'role' ? 'usedRoleId' : 'usedUserId';
			return this.t(`app.identity-manager.dialog.${key}${part}`, undefined, (fallbacks[kind] || fallbacks.user)[part]);
		},

		/** Creates the user; false when it failed (dialogError says why). */
		async submitCreateUser(d: Record<string, unknown>): Promise<boolean> {
			try {
				this.dialogError = '';
				const service = !!d.service;
				const result = await this.idp!.createUser({
					username: d.username as string,
					// Service accounts have no password and can never sign in.
					password: service ? undefined : (d.password as string),
					displayName: (d.displayName as string) || undefined,
					mail: service ? undefined : (d.mail as string) || undefined,
					mailVerified: !service && d.mail && d.mailVerified ? true : undefined,
					service: service || undefined,
				});
				if (result.errors) {
					this.dialogError = this.errorText(result.errors);
					return false;
				}
				this.closeDialog();
				await this.loadUsers();
				if (result.user) {
					await this.selectUser(result.user);
				}
				return true;
			} catch (err) {
				this.dialogError = err instanceof Error ? err.message : String(err);
				return false;
			}
		},

		/** Creates the group; false when it failed (dialogError says why). */
		async submitCreateGroup(d: Record<string, unknown>): Promise<boolean> {
			try {
				this.dialogError = '';
				const result = await this.idp!.createGroup({
					name: d.name as string,
					parentGroupId: (d.parentGroupId as string) || undefined,
					displayName: (d.displayName as string) || undefined,
				});
				if (result.errors) {
					this.dialogError = this.errorText(result.errors);
					return false;
				}
				this.closeDialog();
				if (d.parentGroupId) {
					this.expandedGroups[d.parentGroupId as string] = true;
				}
				await this.loadGroupTree();
				if (result.group) {
					await this.selectGroup({
						groupId: result.group.groupId,
						name: result.group.name,
						displayName: result.group.displayName,
						hasChildren: false,
						depth: result.group.depth,
					});
				}
				return true;
			} catch (err) {
				this.dialogError = err instanceof Error ? err.message : String(err);
				return false;
			}
		},

		/** Creates the role; false when it failed (dialogError says why). */
		async submitCreateRole(d: Record<string, unknown>): Promise<boolean> {
			try {
				this.dialogError = '';
				const result = await this.idp!.createRole({
					name: d.name as string,
					parentRoleId: (d.parentRoleId as string) || undefined,
					displayName: (d.displayName as string) || undefined,
					description: (d.description as string) || undefined,
				});
				if (result.errors) {
					this.dialogError = this.errorText(result.errors);
					return false;
				}
				this.closeDialog();
				if (d.parentRoleId) {
					this.expandedRoles[d.parentRoleId as string] = true;
				}
				await this.loadRoleTree();
				if (result.role) {
					await this.selectRole({
						roleId: result.role.roleId,
						name: result.role.name,
						displayName: result.role.displayName,
						hasChildren: false,
						depth: result.role.depth,
					});
				}
				return true;
			} catch (err) {
				this.dialogError = err instanceof Error ? err.message : String(err);
				return false;
			}
		},

		// =====================================================================
		// Delete execution
		// =====================================================================

		async executeDelete() {
			const { target, id, passkeyId } = this.dialog.data;
			this.closeDialog();

			try {
				this.errorMessage = '';
				if (target === 'user') {
					const result = await this.idp!.deleteUser({ username: id as string });
					if (result.errors) {
						this.errorMessage = this.errorText(result.errors);
						return;
					}
					this.selectedUser = null;
					await this.loadUsers();
				} else if (target === 'group') {
					const result = await this.idp!.deleteGroup({ groupId: id as string, recursive: true });
					if (result.errors) {
						this.errorMessage = this.errorText(result.errors);
						return;
					}
					this.selectedGroup = null;
					await this.loadGroupTree();
				} else if (target === 'role') {
					const result = await this.idp!.deleteRole({ roleId: id as string, removeFromUsers: true, recursive: true });
					if (result.errors) {
						this.errorMessage = this.errorText(result.errors);
						return;
					}
					this.selectedRole = null;
					await this.loadRoleTree();
				} else if (target === 'totp') {
					const result = await this.securityService!.disableTotp({ username: id as string });
					if (result.errors) {
						this.errorMessage = this.errorText(result.errors);
						return;
					}
					this.userSecurity = result.security;
				} else if (target === 'passkey') {
					const result = await this.securityService!.deletePasskey({ username: id as string, id: passkeyId as string });
					if (result.errors) {
						this.errorMessage = this.errorText(result.errors);
						return;
					}
					this.userSecurity = result.security;
				}
			} catch (err) {
				this.errorMessage = err instanceof Error ? err.message : String(err);
			}
		},

		// =====================================================================
		// Utilities
		// =====================================================================

		formatDate(isoString: string | null): string {
			if (!isoString) return '';
			return formatDate(this.localization, isoString, { format: 'datetime' }) || isoString;
		},
	},
};

// Mount immediately. The screen itself is behind the readiness gate
// (<template v-if="isReady"> in index.html), which appLaunch opens once the
// component templates are loaded — so mounting no longer has to wait on a
// fetch, and window.appLaunch is defined the moment the iframe finishes
// loading.
import { VDOM } from '@mintjamsinc/ichigojs';
VDOM.createApp(App).mount('#app');