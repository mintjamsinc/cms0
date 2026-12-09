/**
 * Event Hub
 *
 * Central hub for managing real-time events and subscriptions.
 * Integrates graphql-sse subscriptions with application stores.
 */

import { SubscriptionClient, createSubscriptionClient } from './subscription-client.js';
import type {
  NodeChangeEvent,
  PreferenceChangeEvent,
  WallpaperChangeEvent,
  AvatarChangeEvent,
  TaskEvent,
  ProcessEvent,
  RouteStateEvent,
  JobProgressEvent,
  WorkspaceChangeEvent,
  ContentLengthEvent,
  TopicMessageEvent,
} from '../graphql/types.js';

export type EventHandler<T = unknown> = (data: T) => void;

// ---------------------------------------------------------------------------
// Subscription selection sets.
//
// In graphql-sse the client sends the full subscription document, so it owns the
// selection set for each event type (these mirror the event-type fields in
// graphql/types.ts). Keep them in sync with the server schema's event types.
// ---------------------------------------------------------------------------
const SELECTIONS = {
  node: 'eventType path identifier nodeType sourcePath userId nodeId timestamp',
  preference: 'category data userId timestamp',
  wallpaper: 'userId action filename timestamp',
  avatar: 'userId timestamp',
  workspace: 'workspace timestamp',
  contentLength: 'path size fileCount',
  job:
    'jobId status itemsTotal itemsProcessed itemsDeleted itemsArchived itemsImported ' +
    'itemsNew itemsOverwritten itemsSkipped itemsError errorSamples dryRunHasErrors ' +
    'dryRunNodeCount dryRunBinaryCount dryRunDetail currentPath errorMessage phase ' +
    'targetWorkspace downloadUrl resultDetail timestamp',
  task: 'eventType task { id name assignee taskDefinitionKey processInstanceId processDefinitionId processInstance { definitionKey } } timestamp',
  process: 'eventType processInstance { id definitionId definitionKey businessKey } timestamp',
  route: 'routeId previousState currentState timestamp error',
  topic: 'topic payload userId messageId timestamp',
} as const;

/** Quote and escape a value for inlining as a GraphQL String argument. */
function gqlString(value: string): string {
  return `"${value.replace(/\\/g, '\\\\').replace(/"/g, '\\"')}"`;
}

/** Wrap a `field(args)` clause and its selection into a subscription document. */
function subscriptionDoc(fieldWithArgs: string, selection: string): string {
  return `subscription { ${fieldWithArgs} { ${selection} } }`;
}

/**
 * Event Hub for centralized event management
 */
export class EventHub {
  #client: SubscriptionClient;
  #unsubscribers: Array<() => void> = [];
  #connectionHandlers = new Set<(connected: boolean) => void>();
  #reconnectHandlers = new Set<() => void>();
  #workspace: string;

  constructor(workspace: string) {
    this.#workspace = workspace;
    this.#client = createSubscriptionClient(workspace, {
      onConnect: () => this.#onConnect(),
      onDisconnect: () => this.#onDisconnect(),
      onError: (error) => this.#onError(error),
      onResubscribe: () => this.#onResubscribe(),
    });
  }

  /** Workspace name */
  get workspace(): string {
    return this.#workspace;
  }

  /** Whether connected to the subscription stream */
  get isConnected(): boolean {
    return this.#client.isConnected;
  }

  // =========================================================================
  // Lifecycle
  // =========================================================================

  /**
   * Called once the user is known. Nothing is subscribed up front: whoever
   * shows something subscribes to it (the Dashboard to its cards, the shell
   * to the user's notices), so a desktop holds no stream nobody reads.
   */
  initialize(_userId: string, _groups: string[] = []): void {
  }

  // =========================================================================
  // Manual Subscriptions
  // =========================================================================

  /**
   * Subscribe to node changes at a path
   */
  watchNode(
    path: string,
    handler: EventHandler<NodeChangeEvent>,
    deep = false
  ): () => void {
    return this.#client.subscribe(
      subscriptionDoc(`nodeChanged(path: ${gqlString(path)}, deep: ${deep})`, SELECTIONS.node),
      handler
    );
  }

  /**
   * Subscribe to preference changes for a user.
   * The server reads /home/users/{userId}/preferences/{category}/jcr:content
   * and delivers the properties directly in the event payload — no follow-up
   * query needed on the client side. (The userId argument is accepted for
   * wire-compat but resolved server-side from the session.)
   */
  watchPreferences(
    userId: string,
    handler: EventHandler<PreferenceChangeEvent>
  ): () => void {
    return this.#client.subscribe(
      subscriptionDoc(`preferenceChanged(userId: ${gqlString(userId)})`, SELECTIONS.preference),
      handler
    );
  }

  /**
   * Subscribe to wallpaper changes for a specific user.
   */
  watchWallpapers(
    userId: string,
    handler: EventHandler<WallpaperChangeEvent>
  ): () => void {
    return this.#client.subscribe(
      subscriptionDoc(`wallpaperChanged(userId: ${gqlString(userId)})`, SELECTIONS.wallpaper),
      handler
    );
  }

  /**
   * Subscribe to avatar changes for a specific user.
   */
  watchAvatar(
    userId: string,
    handler: EventHandler<AvatarChangeEvent>
  ): () => void {
    return this.#client.subscribe(
      subscriptionDoc(`avatarChanged(userId: ${gqlString(userId)})`, SELECTIONS.avatar),
      handler
    );
  }

  /**
   * Subscribe to progress updates for a background job.
   *
   * The server emits one event each time the job's persisted record
   * changes — the worker batches writes (every 100 nodes deleted or 500ms,
   * whichever comes first) so callers don't see one event per leaf.
   */
  watchJobProgress(
    jobId: string,
    handler: EventHandler<JobProgressEvent>
  ): () => void {
    return this.#client.subscribe(
      subscriptionDoc(`jobProgress(jobId: ${gqlString(jobId)})`, SELECTIONS.job),
      handler
    );
  }

  /**
   * Subscribe to workspace runtime-state changes across the repository.
   *
   * Fires whenever any workspace's services start or stop, so the desktop's
   * workspace switcher can stay in sync. The handler should re-read the
   * workspace list rather than trust the event payload, which only names the
   * workspace that changed.
   */
  watchWorkspaces(handler: EventHandler<WorkspaceChangeEvent>): () => void {
    return this.#client.subscribe(
      subscriptionDoc('workspaceChanged', SELECTIONS.workspace),
      handler
    );
  }

  /**
   * Subscribe to process events
   */
  watchProcess(
    definitionKey: string,
    handler: EventHandler<ProcessEvent>
  ): () => void {
    return this.#client.subscribe(
      subscriptionDoc(`processStarted(definitionKey: ${gqlString(definitionKey)})`, SELECTIONS.process),
      handler
    );
  }

  /**
   * Subscribe to route state changes
   */
  watchRoute(
    routeId: string,
    handler: EventHandler<RouteStateEvent>
  ): () => void {
    return this.#client.subscribe(
      subscriptionDoc(`routeStateChanged(routeId: ${gqlString(routeId)})`, SELECTIONS.route),
      handler
    );
  }

  /**
   * Subscribe to all route state changes
   */
  watchAllRoutes(handler: EventHandler<RouteStateEvent>): () => void {
    return this.#client.subscribe(
      subscriptionDoc('routeStateChanged', SELECTIONS.route),
      handler
    );
  }

  /**
   * Subscribe to task events for a process instance
   */
  watchProcessTasks(
    processInstanceId: string,
    handler: EventHandler<TaskEvent>
  ): () => void {
    return this.#client.subscribe(
      subscriptionDoc(`taskCompleted(processInstanceId: ${gqlString(processInstanceId)})`, SELECTIONS.task),
      handler
    );
  }

  /**
   * Subscribe to changes on a specific task
   */
  watchTask(
    taskId: string,
    handler: EventHandler<TaskEvent>
  ): () => void {
    return this.#client.subscribe(
      subscriptionDoc(`taskUpdated(taskId: ${gqlString(taskId)})`, SELECTIONS.task),
      handler
    );
  }

  /**
   * Subscribe to every task lifecycle event of the workspace (created,
   * assigned, completed, updated, deleted). A signal to re-query: the payload
   * is the engine's partial view of the task, and the subscriber's own query
   * decides what it may see.
   */
  watchTasks(handler: EventHandler<TaskEvent>): () => void {
    return this.#client.subscribe(
      subscriptionDoc('taskUpdated', SELECTIONS.task),
      handler
    );
  }

  /**
   * Subscribe to process instances starting and ending, of one process
   * definition key or (null) of every process. A signal to re-query.
   */
  watchProcessLifecycle(
    definitionKey: string | null,
    handler: EventHandler<ProcessEvent>
  ): () => void {
    const arg = definitionKey ? `(definitionKey: ${gqlString(definitionKey)})` : '';
    const offStarted = this.#client.subscribe(
      subscriptionDoc(`processStarted${arg}`, SELECTIONS.process),
      handler
    );
    const offEnded = this.#client.subscribe(
      subscriptionDoc(`processEnded${arg}`, SELECTIONS.process),
      handler
    );
    return () => {
      offStarted();
      offEnded();
    };
  }

  /**
   * Subscribe to task assignment events for a user
   */
  watchTaskAssignment(
    userId: string,
    handler: EventHandler<TaskEvent>
  ): () => void {
    return this.#client.subscribe(
      subscriptionDoc(`taskAssigned(assignee: ${gqlString(userId)})`, SELECTIONS.task),
      handler
    );
  }

  /**
   * Request the total content size of each folder (its files at any depth) or
   * file (the file itself). The server computes them one at a time and emits
   * one event per path, then completes (`onComplete`); unsubscribing before
   * then drops the paths not yet computed. At most 1000 paths per call.
   */
  watchContentLengths(
    paths: string[],
    handler: EventHandler<ContentLengthEvent>,
    onComplete?: () => void
  ): () => void {
    return this.#client.subscribe(
      subscriptionDoc(`contentLengths(paths: [${paths.map(gqlString).join(', ')}])`, SELECTIONS.contentLength),
      handler,
      onComplete
    );
  }

  /**
   * Subscribe to the topic messages the signed-in user is in the audience of
   * (Mutation.publish / EventAdminAPI.publish). `topic` is one topic, a topic
   * followed by `/*` (that topic and everything under it), or `*`.
   */
  watchTopic(
    topic: string,
    handler: EventHandler<TopicMessageEvent>
  ): () => void {
    return this.#client.subscribe(
      subscriptionDoc(`topicMessage(topic: ${gqlString(topic)})`, SELECTIONS.topic),
      handler
    );
  }

  /**
   * Generic subscription — pass a full `subscription { … }` document.
   */
  subscribe<T>(document: string, handler: EventHandler<T>): () => void {
    return this.#client.subscribe(document, handler);
  }

  // =========================================================================
  // Connection Events
  // =========================================================================

  /**
   * Follow whether the stream is open: the handler is called now, then each
   * time the stream opens or closes. The stream is open only while something
   * is subscribed, and it reconnects by itself after it was lost.
   */
  watchConnection(handler: (connected: boolean) => void): () => void {
    this.#connectionHandlers.add(handler);
    handler(this.isConnected);
    return () => {
      this.#connectionHandlers.delete(handler);
    };
  }

  /**
   * Follow the stream coming back: the handler is called each time the stream
   * was lost and is open again with every subscription running on it. A
   * subscription tells of a change only while the stream is open — what
   * changed while it was lost (the network gone for a moment, the computer
   * asleep, the server restarted) is never told — so whoever shows something
   * it follows by events reads it again here.
   */
  watchReconnect(handler: () => void): () => void {
    this.#reconnectHandlers.add(handler);
    return () => {
      this.#reconnectHandlers.delete(handler);
    };
  }

  #onResubscribe(): void {
    for (const handler of [...this.#reconnectHandlers]) {
      try {
        handler();
      } catch (error) {
        console.warn('[EventHub] A reconnect handler failed:', error);
      }
    }
  }

  #notifyConnection(connected: boolean): void {
    for (const handler of [...this.#connectionHandlers]) {
      try {
        handler(connected);
      } catch (error) {
        console.warn('[EventHub] A connection handler failed:', error);
      }
    }
  }

  #onConnect(): void {
    console.log(`[EventHub] Connected to ${this.#workspace}`);
    this.#notifyConnection(true);
  }

  #onDisconnect(): void {
    console.log(`[EventHub] Disconnected from ${this.#workspace}`);
    this.#notifyConnection(false);
  }

  #onError(error: Event): void {
    console.error(`[EventHub] Connection error:`, error);
  }

  // =========================================================================
  // Cleanup
  // =========================================================================

  /**
   * Dispose all subscriptions and disconnect
   */
  dispose(): void {
    this.#unsubscribers.forEach(unsub => unsub());
    this.#unsubscribers = [];
    this.#client.disconnect();
    this.#connectionHandlers.clear();
    this.#reconnectHandlers.clear();
  }

  /**
   * Reconnect to the subscription stream
   */
  reconnect(): void {
    this.#client.reconnect();
  }
}

/**
 * Create an event hub for a workspace
 */
export function createEventHub(workspace: string): EventHub {
  return new EventHub(workspace);
}
