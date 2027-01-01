import { WebtopDatabase } from './webtop-database.js';
import { ThemeManager } from './theme-manager.js';
import { LocalizationManager } from './localization-manager.js';
import { WallpaperManager } from './wallpaper-manager.js';
import { SessionManager } from './session-manager.js';
import { WorkspacePreferences } from './workspace-preferences.js';
import { UsageHistory } from './usage-history.js';
import { ResourceManager, ResourceResolver } from './resource-manager.js';
import { WebtopServiceGraphQL } from './webtop-service-graphql.js';

// GraphQL-based services
import { GraphQLClient, createGraphQLClient } from '../graphql/client.js';
import { ContentServiceGraphQL } from './content-service-graphql.js';
import { BpmServiceGraphQL } from './bpm-service-graphql.js';
import { EipServiceGraphQL } from './eip-service-graphql.js';
import { NoticeServiceGraphQL } from './notice-service-graphql.js';
import { EventHub, createEventHub } from '../realtime/event-hub.js';
import { IdpServiceGraphQL } from './idp-service-graphql.js';
import { ConnectionsServiceGraphQL } from './connections-service-graphql.js';
import { CloudServiceGraphQL } from './cloud-service-graphql.js';
import { User } from './user-service.js';
import type { PreferenceChangeEvent, WallpaperChangeEvent, AvatarChangeEvent } from '../graphql/types.js';
import { broadcastToFrames, notifyShell } from './frame-broadcast.js';

export class WebtopAPI {
	#context;
	#workspace: string;

	#db: WebtopDatabase;
	#theme: ThemeManager;
	#localization: LocalizationManager;
	#wallpaper: WallpaperManager;
	#session: SessionManager;
	#preferences: WorkspacePreferences;
	#history: UsageHistory;
	#resourceResolver: ResourceResolver;
	#resource: ResourceManager;

	// GraphQL-based services
	#graphqlClient: GraphQLClient;
	#contentGraphQL: ContentServiceGraphQL;
	#bpmGraphQL: BpmServiceGraphQL;
	#eipGraphQL: EipServiceGraphQL;
	#webtopGraphQL: WebtopServiceGraphQL;
	#noticeGraphQL: NoticeServiceGraphQL;
	#idpGraphQL: IdpServiceGraphQL;
	#connectionsGraphQL: ConnectionsServiceGraphQL;
	#cloudGraphQL: CloudServiceGraphQL;
	#eventHub: EventHub;

	// System workspace services (for what belongs to the user, not to a workspace: profile, avatar, language)
	#systemGraphQLClient: GraphQLClient;
	#systemContentGraphQL: ContentServiceGraphQL;
	#systemCloudGraphQL: CloudServiceGraphQL;
	#systemEventHub: EventHub;
	#preferenceUnsubscribers: Array<() => void> = [];

	constructor(context, workspace?: string) {
		this.#context = context;
		// Default to the workspace the webtop is served from
		this.#workspace = workspace ?? context.urlInfo.workspace;

		this.#db = new WebtopDatabase();
		this.#theme = new ThemeManager(this);
		this.#localization = new LocalizationManager(this);
		this.#wallpaper = new WallpaperManager(this);
		this.#session = new SessionManager(this);
		this.#resourceResolver = new ResourceResolver(context);
		this.#resource = new ResourceManager(this);
		// GraphQL services
		this.#graphqlClient = createGraphQLClient(this.#workspace, {
			onError: (error) => {
				console.error('[GraphQL Error]', error.message, error.code);
			},
		});
		this.#contentGraphQL = new ContentServiceGraphQL(this.#graphqlClient);
		this.#bpmGraphQL = new BpmServiceGraphQL(this.#graphqlClient);
		this.#eipGraphQL = new EipServiceGraphQL(this.#graphqlClient);
		this.#webtopGraphQL = new WebtopServiceGraphQL(this.#graphqlClient, { rootPath: this.#context.rootPath });
		this.#noticeGraphQL = new NoticeServiceGraphQL(this.#graphqlClient);
		this.#idpGraphQL = new IdpServiceGraphQL();
		this.#cloudGraphQL = new CloudServiceGraphQL(this.#graphqlClient);
		this.#eventHub = createEventHub(this.#workspace);
		this.#systemGraphQLClient = createGraphQLClient('system');
		this.#systemContentGraphQL = new ContentServiceGraphQL(this.#systemGraphQLClient);
		// Linked accounts live in the user's home in the system workspace.
		this.#connectionsGraphQL = new ConnectionsServiceGraphQL(this.#systemGraphQLClient);
		this.#systemCloudGraphQL = new CloudServiceGraphQL(this.#systemGraphQLClient);
		this.#systemEventHub = createEventHub('system');
		this.#preferences = new WorkspacePreferences({
			workspace: this.#workspace,
			content: this.#contentGraphQL,
			systemContent: this.#systemContentGraphQL,
			idp: new IdpServiceGraphQL(this.#graphqlClient),
		});
		this.#history = new UsageHistory({
			db: this.#db,
			scope: this.#preferences.localScope('webtop'),
			userId: () => {
				const user = this.#context.currentUser;
				return user && !user.isAnonymous ? user.id : null;
			},
		});

		console.log('[WebtopAPI] Initialized with workspace:', this.#workspace);
	}

	// Context
	get context() { return this.#context; }
	get workspace() { return this.#workspace; }

	get db() { return this.#db; }
	get theme() { return this.#theme; }
	get localization() { return this.#localization; }
	/**
	 * The shell's i18n message-bundle service. Owned by the Webtop context and
	 * surfaced here so apps reach it the same way as every other service
	 * (`instance.api.i18n`). `null` until `Webtop.initI18n()` has completed.
	 */
	get i18n() { return this.#context.i18n; }
	get wallpaper() { return this.#wallpaper; }
	get session() { return this.#session; }
	/** The user's preferences of this workspace: appearance, desktop icons, widgets, favorites of the Content Browser. */
	get preferences() { return this.#preferences; }
	/** The apps the user started and the files the user opened and saved lately, kept in this browser. */
	get history() { return this.#history; }
	get resourceResolver() { return this.#resourceResolver; }
	get resource() { return this.#resource; }
	// GraphQL services (new API)
	get graphql() { return this.#graphqlClient; }
	get content() { return this.#contentGraphQL; }
	get processes() { return this.#bpmGraphQL; }
	get routes() { return this.#eipGraphQL; }
	get webtop() { return this.#webtopGraphQL; }
	/** The notices of the notification center, kept per user on the server. */
	get notices() { return this.#noticeGraphQL; }
	get idp() { return this.#idpGraphQL; }
	/** The user's linked Google / Microsoft accounts, and the grant popup (ensure). */
	get connections() { return this.#connectionsGraphQL; }
	/** The user's Google Drive / OneDrive, and copies between it and this workspace (the files bundle). */
	get cloud() { return this.#cloudGraphQL; }
	get eventHub() { return this.#eventHub; }
	/** Change events of the system workspace (e.g. files an app keeps in the user's home there). */
	get systemEventHub() { return this.#systemEventHub; }
	/** Content service for the system workspace (user home, preferences, etc.) */
	get systemContent() { return this.#systemContentGraphQL; }
	/** Cloud files copied into or out of the system workspace (not used by the bundled apps; Mail works in the current workspace). */
	get systemCloud() { return this.#systemCloudGraphQL; }

	async initialize() {
		await this.#db.open();
		this.#context.currentUser = await this.#loadCurrentUser();

		// 匿名ユーザーはこの後ログイン画面へリダイレクトされるため、
		// 認証必須リソースの読み込みはスキップする
		if (this.#context.currentUser.isAnonymous) {
			return;
		}

		let appearance: Record<string, string> = {};
		try {
			appearance = await this.#preferences.load(this.#context.currentUser.id, 'appearance');
		} catch (e) {
			// The browser's copy of the last one is used.
			console.warn('[WebtopAPI] The appearance could not be read:', e);
		}
		await this.#theme.init(appearance['theme']);
		await this.#localization.init();
		await this.#wallpaper.init(appearance['wallpaper']);

		// コンテンツを取得する
		for (const id in this.#context.resourcePaths) {
			this.#resource.getResource(id, false);
		}

		// Initialize real-time event hub
		const userId = this.#context.currentUser.id;
		const groups = this.#context.currentUser.groups.map(g => g.groupId);
		this.#eventHub.initialize(userId, groups);

		// Subscribe to preference / wallpaper / avatar changes for cross-browser/tab sync
		this.#setupPreferencesSubscription(userId);
		this.#setupWallpaperSubscription(userId);
		this.#setupAvatarSubscription(userId);
	}

	/**
	 * Fetch the current user via the GraphQL `me` query. GraphQL rejects
	 * unauthenticated callers with an error, which we translate into an
	 * anonymous User so the shell can redirect to the login flow.
	 */
	async #loadCurrentUser(): Promise<User> {
		try {
			const me = await this.#idpGraphQL.getMe();
			return new User(me);
		} catch {
			return new User(null);
		}
	}

	async logout() {
		await fetch('/idp/api/logout', { method: 'POST', credentials: 'include' });
		this.#context.currentUser = new User(null);
		this.#preferenceUnsubscribers.forEach(f => f());
		this.#preferenceUnsubscribers = [];
		this.#systemEventHub?.dispose();
		this.#eventHub?.dispose();
	}

	// =========================================================================
	// Preferences sync (cross-browser/tab via GraphQL subscription)
	// =========================================================================

	/**
	 * Subscribe to the dedicated preferenceChanged subscription, of the system
	 * workspace for what belongs to the user and of this one for what is set
	 * per workspace.
	 * The server reads the JCR node properties and delivers them directly in the
	 * SSE payload — no follow-up query required on the client (steps 6–9).
	 */
	#setupPreferencesSubscription(userId: string): void {
		const failed = (e: unknown) => console.warn('[WebtopAPI] Preferences sync error:', e);
		this.#preferenceUnsubscribers.push(
			this.#systemEventHub.watchPreferences(userId, (event: PreferenceChangeEvent) => {
				this.#onUserPreferenceChanged(event).catch(failed);
			}),
			this.#eventHub.watchPreferences(userId, (event: PreferenceChangeEvent) => {
				this.#onWorkspacePreferenceChanged(event).catch(failed);
			}),
		);
	}

	#setupAvatarSubscription(userId: string): void {
		const unsub = this.#systemEventHub.watchAvatar(
			userId,
			(event: AvatarChangeEvent) => {
				this.#onAvatarChanged(event).catch(e => {
					console.warn('[WebtopAPI] Avatar sync error:', e);
				});
			}
		);
		this.#preferenceUnsubscribers.push(unsub);
	}

	// The shell's own photo in the menubar. An app that shows the user's
	// photo watches avatarChanged itself (systemEventHub.watchAvatar).
	async #onAvatarChanged(_event: AvatarChangeEvent): Promise<void> {
		notifyShell({ type: 'avatar-changed' });
	}

	#setupWallpaperSubscription(userId: string): void {
		const unsub = this.#eventHub.watchWallpapers(
			userId,
			(event: WallpaperChangeEvent) => {
				this.#onWallpaperChanged(event).catch(e => {
					console.warn('[WebtopAPI] Wallpaper sync error:', e);
				});
			}
		);
		this.#preferenceUnsubscribers.push(unsub);
	}

	async #onWallpaperChanged(event: WallpaperChangeEvent): Promise<void> {
		const { action, filename } = event;

		if (action === 'deleted') {
			const currentID = await this.#wallpaper.getCurrentWallpaperID();
			await this.#wallpaper.forgetWallpaper(filename);
			if (currentID === filename) {
				await this.#wallpaper.setCurrentWallpaperID('default');
				await this.#wallpaper.applyWallpaper();
			}
		} else {
			// added or updated — ensure the local record reflects the server state
			await this.#wallpaper.ensureWallpaperRegistered(filename);
		}

		broadcastToFrames({ type: 'wallpaper-catalog-changed' });
	}

	/**
	 * Called when a preferenceChanged event of the system workspace arrives.
	 * The event already contains the updated property values, so no extra
	 * query is needed.
	 */
	async #onUserPreferenceChanged(event: PreferenceChangeEvent): Promise<void> {
		if (event.category === 'profile') {
			// The shell's own name in the menubar. An app that shows the
			// profile watches preferenceChanged itself (systemEventHub).
			notifyShell({
				type: 'profile-changed',
				displayName: event.data['displayName'] as string | undefined,
				mail: event.data['mail'] as string | undefined,
			});
			return;
		}

		if (event.category === 'localization') {
			const patch = {
				locale: event.data['locale'] as string | undefined,
				timezone: event.data['timezone'] as string | undefined,
				numberFormat: event.data['numberFormat'] as string | undefined,
				currency: event.data['currency'] as string | undefined,
			};
			// applyRemote tells every window (localization-changed) when a setting changed.
			const changed = await this.#localization.applyRemote(patch);
			if (changed) {
				broadcastToFrames({ type: 'preferences-changed-remotely' });
			}
			return;
		}
	}

	/** Called when a preferenceChanged event of this workspace arrives. */
	async #onWorkspacePreferenceChanged(event: PreferenceChangeEvent): Promise<void> {
		if (event.category === 'widgets') {
			// Desktop widget placements changed in another tab or browser
			// (or this one's own save echoing back); the shell reconciles.
			document.dispatchEvent(new CustomEvent('webtop-widgets-changed', { detail: event.data }));
			return;
		}

		if (event.category === 'desktop') {
			// Desktop icon layout changed in another tab or browser (or this
			// one's own save echoing back); wt-desktop-icons reconciles.
			document.dispatchEvent(new CustomEvent('webtop-desktop-layout-remote', { detail: event.data }));
			return;
		}

		if (event.category === 'content-browser') {
			// Forward content-browser preferences to app instances via postMessage
			broadcastToFrames({
				type: 'content-browser-preferences-changed',
				data: event.data,
			});
			return;
		}

		if (event.category !== 'appearance') return;

		let changed = false;

		// Theme sync
		const serverTheme = event.data['theme'] as string | undefined;
		if (serverTheme) {
			const localTheme = await this.#theme.getThemeSetting();
			if (serverTheme !== localTheme) {
				await this.#theme.setThemeSetting(serverTheme);
				await this.#theme.applyTheme();
				changed = true;
			}
		}

		// Wallpaper sync
		const serverWallpaper = event.data['wallpaper'] as string | undefined;
		if (serverWallpaper) {
			const localWallpaper = await this.#wallpaper.getCurrentWallpaperID();
			if (serverWallpaper !== localWallpaper) {
				await this.#wallpaper.ensureWallpaperRegistered(serverWallpaper);
				await this.#wallpaper.setCurrentWallpaperID(serverWallpaper);
				await this.#wallpaper.applyWallpaper();
				changed = true;
			}
		}

		if (changed) {
			broadcastToFrames({ type: 'preferences-changed-remotely' });
		}
	}

	/**
	 * Switch to a different workspace
	 */
	switchWorkspace(workspace: string): void {
		this.#workspace = workspace;
		// Endpoint cutover (#7b): /bin/graphql.cgi is served by the platform
		// (graphql-java) engine. Rollback = point this at /bin/graphql-legacy.cgi
		// (the retired handmade engine) and redeploy.
		this.#graphqlClient.setEndpoint(`/bin/graphql.cgi/${workspace}`);
		this.#eventHub.dispose();
		this.#eventHub = createEventHub(workspace);

		if (!this.#context.currentUser.isAnonymous) {
			const userId = this.#context.currentUser.id;
			const groups = this.#context.currentUser.groups.map(g => g.groupId);
			this.#eventHub.initialize(userId, groups);
		}
	}
}
