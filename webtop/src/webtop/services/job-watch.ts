/**
 * Following a background job until it ends.
 *
 * Progress arrives on two redundant channels feeding one guarded funnel: the
 * `jobProgress(jobId)` subscription (low latency) and a poll of the
 * `jobProgress(jobId)` query every 1.5 s (reads the job's committed record
 * directly, so it survives a lost SSE event, the journal observer lagging
 * behind a bulk commit, and a job that moved on before the subscription was
 * open). The first terminal status wins and closes both channels.
 *
 * `watchJob` is the building block (the delete helper feeds its start
 * mutation's answer through it); `waitForJob` is the plain form for a job
 * that is already running: it resolves with the terminal event.
 */
import type { EventHub } from '../realtime/event-hub.js';
import type { JobProgressEvent, JobStatus } from '../graphql/types.js';

export const TERMINAL_JOB_STATUSES: ReadonlySet<JobStatus> = new Set([
	'completed', 'aborted', 'failed',
]);

/** Poll cadence for the fallback jobProgress query while a job is live. */
const POLL_INTERVAL_MILLIS = 1500;

/** Where the poll reads the job's record (the content service has it). */
export interface JobProgressSource {
	getJobProgress(jobId: string): Promise<JobProgressEvent | null>;
}

export interface JobWatch {
	/** Feeds an event obtained elsewhere (a start mutation's answer) through the same funnel. */
	push(event: JobProgressEvent): void;
	/** Starts the fallback poll; no-op once the job has ended. */
	poll(): void;
	/** Stops both channels. Called on the terminal status; idempotent. */
	release(): void;
	/** Whether a terminal status has been seen. */
	readonly finished: boolean;
}

/**
 * Subscribes to the job at once (when an event hub is given) and forwards
 * every event that moves it forward to `onEvent`, the terminal one included.
 * A non-terminal event that arrives out of order (an in-flight poll response
 * losing to a fresher subscription event) is dropped, so counters never run
 * backwards. Call `poll()` to start the fallback poll.
 */
export function watchJob(
	jobId: string,
	source: JobProgressSource,
	eventHub: EventHub | null | undefined,
	onEvent: (event: JobProgressEvent) => void,
): JobWatch {
	let unsubscribe: null | (() => void) = null;
	let pollTimer: ReturnType<typeof setTimeout> | null = null;
	let finished = false;
	let lastItemsProcessed = -1;
	let lastItemsDeleted = -1;

	const release = () => {
		if (pollTimer !== null) {
			clearTimeout(pollTimer);
			pollTimer = null;
		}
		if (unsubscribe) {
			try { unsubscribe(); } catch { /* noop */ }
			unsubscribe = null;
		}
	};

	const forward = (event: JobProgressEvent) => {
		if (finished || !event.status) return;
		const itemsProcessed = typeof event.itemsProcessed === 'number' ? event.itemsProcessed : 0;
		const itemsDeleted = typeof event.itemsDeleted === 'number' ? event.itemsDeleted : 0;
		const isTerminal = TERMINAL_JOB_STATUSES.has(event.status);
		if (!isTerminal
			&& (itemsProcessed < lastItemsProcessed
				|| (itemsProcessed === lastItemsProcessed && itemsDeleted < lastItemsDeleted))) {
			return;
		}
		lastItemsProcessed = itemsProcessed;
		lastItemsDeleted = itemsDeleted;
		if (isTerminal) {
			finished = true;
			release();
		}
		onEvent(event);
	};

	// Poll errors are transient by assumption — the next tick retries.
	const schedulePoll = () => {
		if (finished || pollTimer !== null) return;
		pollTimer = setTimeout(async () => {
			pollTimer = null;
			try {
				const snapshot = await source.getJobProgress(jobId);
				if (snapshot) forward(snapshot);
			} catch { /* retried on the next tick */ }
			schedulePoll();
		}, POLL_INTERVAL_MILLIS);
	};

	if (eventHub) {
		unsubscribe = eventHub.watchJobProgress(jobId, forward);
	}

	return {
		push: forward,
		poll: schedulePoll,
		release,
		get finished() { return finished; },
	};
}

export interface WaitForJobOptions {
	/** Every event that moves the job forward, the terminal one included. */
	onProgress?: (event: JobProgressEvent) => void;
	/** Stops waiting (the job goes on); the promise rejects with the signal's reason. */
	signal?: AbortSignal;
}

/**
 * Waits for a job that is already queued or running, and resolves with its
 * terminal event (`completed`, `failed` or `aborted`: look at `status`). The
 * record keeps the last state, so a job that ended before the wait began is
 * still seen, by the first poll.
 */
export function waitForJob(
	jobId: string,
	source: JobProgressSource,
	eventHub: EventHub | null | undefined,
	options: WaitForJobOptions = {},
): Promise<JobProgressEvent> {
	return new Promise((resolve, reject) => {
		const { signal } = options;
		if (signal?.aborted) {
			reject(signal.reason);
			return;
		}
		const onAbort = () => {
			watch.release();
			reject(signal?.reason);
		};
		const watch = watchJob(jobId, source, eventHub, (event) => {
			options.onProgress?.(event);
			if (TERMINAL_JOB_STATUSES.has(event.status)) {
				signal?.removeEventListener('abort', onAbort);
				resolve(event);
			}
		});
		signal?.addEventListener('abort', onAbort, { once: true });
		watch.poll();
	});
}
