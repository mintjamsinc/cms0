/*
 * Copyright (c) 2022 MintJams Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package org.mintjams.rt.jcr.internal.observation;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.spi.FileTypeDetector;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import javax.jcr.ItemNotFoundException;
import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.PathNotFoundException;
import javax.jcr.Property;
import javax.jcr.PropertyIterator;
import javax.jcr.PropertyType;
import javax.jcr.RepositoryException;
import javax.jcr.Value;
import javax.jcr.ValueFormatException;
import javax.jcr.Workspace;
import javax.jcr.nodetype.NodeType;
import javax.jcr.security.AccessControlEntry;
import javax.jcr.security.AccessControlPolicy;
import javax.jcr.security.Privilege;

import org.mintjams.jcr.JcrPath;
import org.mintjams.jcr.observation.Event;
import org.mintjams.jcr.security.EveryonePrincipal;
import org.mintjams.jcr.security.GroupPrincipal;
import org.mintjams.jcr.security.RolePrincipal;
import org.mintjams.jcr.security.UnknownPrincipal;
import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.jcr.internal.AccessControlStore;
import org.mintjams.rt.jcr.internal.Activator;
import org.mintjams.rt.jcr.internal.JcrNode;
import org.mintjams.rt.jcr.internal.JcrRepository;
import org.mintjams.rt.jcr.internal.JcrRepositoryConfiguration;
import org.mintjams.rt.jcr.internal.NodeCache;
import org.mintjams.rt.jcr.internal.JcrProperty;
import org.mintjams.rt.jcr.internal.JcrValue;
import org.mintjams.rt.jcr.internal.JcrWorkspace;
import org.mintjams.rt.jcr.internal.JcrWorkspaceProvider;
import org.mintjams.rt.jcr.internal.WorkspaceQuery;
import org.mintjams.rt.jcr.internal.cluster.ClusterController;
import org.mintjams.rt.jcr.internal.cluster.ClusterJournal;
import org.mintjams.rt.jcr.internal.security.JcrAccessControlEntry;
import org.mintjams.rt.jcr.internal.security.JcrAccessControlList;
import org.mintjams.rt.jcr.internal.security.JcrAccessControlManager;
import org.mintjams.rt.jcr.internal.security.JcrPrivilege;
import org.mintjams.rt.jcr.internal.security.SystemPrincipal;
import org.mintjams.searchindex.SearchIndex;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;
import org.mintjams.tools.collections.AdaptableMap;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;
import org.mintjams.tools.sql.Query;

public class JournalObserver implements Adaptable, Closeable {

	private final JcrWorkspaceProvider fWorkspaceProvider;
	/** How long close() waits for each thread to end. */
	private static final long CLOSE_TIMEOUT_MILLIS = 10000L;

	private Thread fThread;
	private Thread fRemoteThread;
	// Set once by close() and never cleared: a closed observer is not opened
	// again (a workspace that is opened again gets a new provider, and with it
	// a new observer), and a thread that outlives close() must keep seeing it.
	private volatile boolean fCloseRequested;
	// Set by close() when the pipeline is still applying the transactions
	// committed before the close once the wait is over, and by dropPending():
	// it stops after the one it is applying.
	private volatile boolean fStopRequested;
	// Set by dropPending(): the workspace is about to be removed, and what the
	// pipeline has not applied yet is dropped rather than waited for.
	private volatile boolean fDropRequested;
	private final List<String> fTransactionIdentifiers = new ArrayList<>();
	private final Object fRemoteLock = new Object();
	// Set by wake(), cleared when the poller starts a read; guarded by fRemoteLock.
	private boolean fWakeRequested;

	// Serializes the commit pipeline (local Task + cluster RemotePoller, read
	// side) against the final catch-up and swap of a staged rebuild (write
	// side): the swap must not run while a transaction is being applied to the
	// live index, and nothing may change between the final catch-up and the
	// swap.
	private final ReentrantReadWriteLock fPipelineLock = new ReentrantReadWriteLock();

	// Set while a staged rebuild is running. The commit pipeline records every
	// item it touches here; the rebuild's catch-up replays them against the
	// staging index so the swapped-in index misses nothing that changed during
	// the traversal.
	private volatile RebuildContext fRebuildContext;

	private JournalObserver(JcrWorkspaceProvider workspaceProvider) {
		fWorkspaceProvider = workspaceProvider;
	}

	public static JournalObserver create(JcrWorkspaceProvider workspaceProvider) {
		return new JournalObserver(workspaceProvider);
	}

	public synchronized JournalObserver open() {
		if (fCloseRequested) {
			throw new IllegalStateException("The journal observer of workspace '" +
					fWorkspaceProvider.getWorkspaceName() + "' has been closed; it cannot be opened again.");
		}
		if (fThread != null) {
			return this;
		}

		fThread = new Thread(new Task(), "jcr-journal-" + fWorkspaceProvider.getWorkspaceName());
		fThread.setDaemon(true);
		fThread.start();

		ClusterController clusterController = adaptTo(ClusterController.class);
		if (clusterController != null && clusterController.isClusterEnabled()) {
			fRemoteThread = new Thread(new RemotePoller(),
					"jcr-cluster-journal-" + fWorkspaceProvider.getWorkspaceName());
			fRemoteThread.setDaemon(true);
			fRemoteThread.start();
		}

		return this;
	}

	public boolean isLive() {
		return (fThread != null && !fCloseRequested);
	}

	public JournalObserver comitted(String id) {
		synchronized (fTransactionIdentifiers) {
			fTransactionIdentifiers.add(id);
			fTransactionIdentifiers.notifyAll();
		}

		return this;
	}

	/**
	 * Asks the cluster poller to read the journal now: another node has just
	 * committed a transaction on this workspace. The poller still never reads
	 * more often than its floor interval, so a burst of wake-ups (or forged
	 * ones) cannot make it poll faster; a wake-up that arrives within the
	 * floor is kept and served when the floor has passed.
	 */
	public void wake() {
		synchronized (fRemoteLock) {
			fWakeRequested = true;
			fRemoteLock.notifyAll();
		}
	}

	@Override
	public synchronized void close() throws IOException {
		if (fCloseRequested) {
			return;
		}

		// The threads are told, not interrupted. A thread interrupted while it
		// reads or writes a file makes the JDK close that file for everyone
		// using it: an interrupt that reached a search index commit left the
		// index writer unusable, and what the transaction had written was lost
		// with it. The pipeline applies what was committed before the close and
		// ends; the cluster poller ends after the transaction it is replaying,
		// and the rest is replayed when the workspace is opened again.
		fCloseRequested = true;
		synchronized (fTransactionIdentifiers) {
			fTransactionIdentifiers.notifyAll();
		}
		synchronized (fRemoteLock) {
			fRemoteLock.notifyAll();
		}
		if (fThread != null) {
			try {
				fThread.join(CLOSE_TIMEOUT_MILLIS);
			} catch (InterruptedException ignore) {}
			if (fThread.isAlive()) {
				fStopRequested = true;
				Activator.getDefault().getLogger(JournalObserver.class).warn("The thread '" + fThread.getName() +
						"' did not finish applying the transactions committed on workspace '" +
						fWorkspaceProvider.getWorkspaceName() + "' within " + (CLOSE_TIMEOUT_MILLIS / 1000) +
						" seconds; it stops after the transaction it is applying.");
			}
		}
		if (fRemoteThread != null) {
			try {
				fRemoteThread.join(CLOSE_TIMEOUT_MILLIS);
			} catch (InterruptedException ignore) {}
			if (fRemoteThread.isAlive()) {
				Activator.getDefault().getLogger(JournalObserver.class).warn("The thread '" + fRemoteThread.getName() +
						"' did not stop within " + (CLOSE_TIMEOUT_MILLIS / 1000) + " seconds on workspace '" +
						fWorkspaceProvider.getWorkspaceName() + "'; it stops after the transaction it is replaying.");
			}
		}
	}

	/**
	 * Gives up the transactions not yet applied, ahead of a close that is
	 * followed by the removal of the workspace: its search index goes with it,
	 * so the pipeline stops after the transaction it is applying instead of
	 * applying the rest first.
	 */
	public void dropPending() {
		fDropRequested = true;
		fStopRequested = true;
		synchronized (fTransactionIdentifiers) {
			fTransactionIdentifiers.notifyAll();
		}
	}

	/**
	 * Describes a failure in one line, with the causes it wraps, for the log
	 * of a close: what failed there needs no stack trace.
	 */
	private static String describe(Throwable ex) {
		StringBuilder buf = new StringBuilder();
		for (Throwable t = ex; t != null; t = (t.getCause() == t) ? null : t.getCause()) {
			if (buf.length() > 0) {
				buf.append(" <- ");
			}
			buf.append(t.getClass().getName());
			if (t.getMessage() != null) {
				buf.append(": ").append(t.getMessage());
			}
		}
		return buf.toString();
	}

	/**
	 * Waits for the given time on the given monitor, or until the observer is
	 * closed. Waking it up for anything else does not shorten it.
	 */
	private void pause(Object monitor, long millis) {
		long deadline = System.currentTimeMillis() + millis;
		synchronized (monitor) {
			while (!fCloseRequested) {
				long remaining = deadline - System.currentTimeMillis();
				if (remaining <= 0) {
					break;
				}
				try {
					monitor.wait(remaining);
				} catch (InterruptedException ignore) {}
			}
		}
	}

	private void buildSearchIndex(Node item, SearchIndex.UpdateMonitor monitor, IndexWriters writers)
			throws RepositoryException, IOException {
		if (monitor != null) {
			if (monitor.isCancelled()) {
				return;
			}
		}

		String path = item.getPath();
		if (JCRs.isSystemPath(path)) {
			return;
		}

		NodeType type = item.getPrimaryNodeType();
		if (type.isNodeType(NodeType.NT_FOLDER)) {
			for (NodeIterator i = item.getNodes(); i.hasNext();) {
				buildSearchIndex(i.nextNode(), monitor, writers);
			}
			return;
		}

		try {
			updateSearchIndex(item, writers);
			// Count only the nodes actually indexed (nt:file), so the reported
			// total matches the parallel rebuild's producer, which enqueues only
			// nt:file nodes. updateSearchIndex is a no-op for anything else.
			if (type.isNodeType(NodeType.NT_FILE)) {
				Optional.ofNullable(monitor.getPathConsumer()).ifPresent(consumer -> consumer.accept(path));
			}
		} catch (Throwable ex) {
			Activator.getDefault().getLogger(getClass()).error("An error occurred while building the index: " + path, ex);
		}
	}

	/**
	 * Counts the indexable items ({@code nt:file} nodes outside the system
	 * space) by walking the content tree — deliberately without consulting the
	 * search index, whose completeness is exactly what a rebuild questions.
	 */
	public long countIndexableItems() throws RepositoryException, IOException {
		long[] count = new long[1];
		try (JcrWorkspace workspace = fWorkspaceProvider.createSession(new SystemPrincipal())) {
			for (NodeIterator i = workspace.getSession().getRootNode().getNodes(); i.hasNext();) {
				countIndexableItems(i.nextNode(), count);
			}
		}
		return count[0];
	}

	private void countIndexableItems(Node item, long[] count) throws RepositoryException {
		if (JCRs.isSystemPath(item.getPath())) {
			return;
		}

		NodeType type = item.getPrimaryNodeType();
		if (type.isNodeType(NodeType.NT_FOLDER)) {
			for (NodeIterator i = item.getNodes(); i.hasNext();) {
				countIndexableItems(i.nextNode(), count);
			}
			return;
		}

		if (type.isNodeType(NodeType.NT_FILE)) {
			count[0]++;
		}
	}

	/**
	 * Rebuilds the whole search index from the repository content. This is the
	 * path taken on startup when the index directory is missing, and it is the
	 * hot spot the rebuild optimisation targets.
	 * <p>
	 * Two things make a from-scratch rebuild slow: extracting the full text of
	 * every binary (Tika) is CPU/IO bound, and committing the Lucene index once
	 * per node forces a fsync per document. This method addresses both. The
	 * commit is deferred until every node has been written (Lucene still flushes
	 * segments to disk on its own as its RAM buffer fills, so heap use stays
	 * bounded), and, when more than one worker is configured, the file nodes are
	 * fanned out across a pool of worker threads that each extract text and write
	 * to the (thread-safe) shared Lucene writers in parallel.
	 * <p>
	 * The number of workers is {@code org.mintjams.jcr.searchindex.rebuildThreads}
	 * (default: one per available processor, capped so the session pool is not
	 * exhausted). Set it to {@code 1} to fall back to a single-threaded rebuild.
	 */
	public void rebuildSearchIndex(SearchIndex.UpdateMonitor monitor) throws RepositoryException, IOException {
		// Warm the lazily-initialised, unsynchronised suggestion-key cache once
		// on this thread so the worker threads never race to initialise it.
		fWorkspaceProvider.getConfiguration().getSuggestionPropertyKeys();

		// The whole rebuild is written into a staging index; the live index
		// keeps serving queries and incremental updates until the staged one is
		// complete and caught up, then the two are swapped. Every write below
		// is uncommitted until the session's single commit — no per-node fsync.
		SearchIndex.RebuildSession session = adaptTo(SearchIndex.class).createRebuildSession();
		RebuildContext context = new RebuildContext();
		IndexWriters stagingWriters = new IndexWriters() {
			@Override
			public SearchIndex.DocumentWriter getDocumentWriter() throws IOException {
				return session.getDocumentWriter();
			}

			@Override
			public SearchIndex.SuggestionWriter getSuggestionWriter() throws IOException {
				return session.getSuggestionWriter();
			}
		};

		boolean committed = false;
		fRebuildContext = context;
		try {
			int threads = adaptTo(JcrRepository.class).getConfiguration().getSearchIndexRebuildThreads();
			if (threads <= 1) {
				rebuildSearchIndexSequential(monitor, stagingWriters);
			} else {
				rebuildSearchIndexParallel(monitor, threads, stagingWriters);
			}
			if (monitor != null && monitor.isCancelled()) {
				return;
			}

			try (JcrWorkspace workspace = fWorkspaceProvider.createSession(new SystemPrincipal())) {
				notifyPhase(monitor, "catchingUp");
				// Catch up on what the commit pipeline applied to the live index
				// while the traversal ran. The pipeline keeps running during
				// these rounds; each round drains the backlog recorded so far,
				// so it shrinks toward empty.
				for (int round = 0; round < CATCHUP_MAX_ROUNDS; round++) {
					if (monitor != null && monitor.isCancelled()) {
						return;
					}
					if (!applyCatchUp(workspace, context, stagingWriters, monitor)) {
						break;
					}
				}

				// The final catch-up and the swap run with the commit pipeline
				// paused, so nothing can land in the live index between them.
				// Pipeline transactions queue up briefly and resume against the
				// swapped-in index.
				fPipelineLock.writeLock().lock();
				try {
					if (monitor != null && monitor.isCancelled()) {
						return;
					}
					applyCatchUp(workspace, context, stagingWriters, null);
					fRebuildContext = null;
					notifyPhase(monitor, "swapping");
					session.commit();
					committed = true;
				} finally {
					fPipelineLock.writeLock().unlock();
				}
			}
		} finally {
			fRebuildContext = null;
			if (!committed) {
				try {
					session.close();
				} catch (Throwable ignore) {}
			}
		}
	}

	private static void notifyPhase(SearchIndex.UpdateMonitor monitor, String phase) {
		if (monitor == null) {
			return;
		}
		java.util.function.Consumer<String> consumer = monitor.getPhaseConsumer();
		if (consumer != null) {
			try {
				consumer.accept(phase);
			} catch (Throwable ignore) {}
		}
	}

	/**
	 * How many pipeline-concurrent catch-up rounds may run before the rebuild
	 * stops chasing a moving target and takes the exclusive final round. Under
	 * sustained write load the backlog may never drain to empty; the bound
	 * keeps the exclusive pause short without letting the chase run forever.
	 */
	private static final int CATCHUP_MAX_ROUNDS = 8;

	/**
	 * Replays one round of the changes the commit pipeline recorded against
	 * the staging index: recorded removals are deleted, recorded updates are
	 * re-read from the repository (indexed when present, deleted when gone —
	 * the current state wins, which also settles any stale write a traversal
	 * worker lost a race over). Returns false when there was nothing to replay.
	 */
	private boolean applyCatchUp(JcrWorkspace workspace, RebuildContext context, IndexWriters writers,
			SearchIndex.UpdateMonitor monitor) throws RepositoryException, IOException {
		List<String> removedIds = context.drainRemoved();
		List<String> touchedIds = context.drainTouched();
		if (removedIds.isEmpty() && touchedIds.isEmpty()) {
			return false;
		}

		// See the newest committed state, not the session's cached view.
		workspace.getSession().refresh(false);

		if (!removedIds.isEmpty()) {
			writers.getDocumentWriter().delete(removedIds.toArray(String[]::new));
			writers.getSuggestionWriter().delete(removedIds.toArray(String[]::new));
		}

		int sinceRefresh = 0;
		for (String id : touchedIds) {
			if (monitor != null && monitor.isCancelled()) {
				break;
			}
			try {
				Node item = workspace.getSession().getNodeByIdentifier(id);
				updateSearchIndex(item, writers);
			} catch (ItemNotFoundException gone) {
				writers.getDocumentWriter().delete(id);
				writers.getSuggestionWriter().delete(id);
			} catch (Throwable ex) {
				// Same policy as the rebuild workers: skip the offending node,
				// never roll back the shared staging writers.
				Activator.getDefault().getLogger(getClass())
						.error("An error occurred while catching up the index: " + id, ex);
			}
			if (++sinceRefresh >= 256) {
				sinceRefresh = 0;
				try {
					workspace.getSession().refresh(false);
				} catch (Throwable ignore) {}
			}
		}
		return true;
	}

	private void rebuildSearchIndexSequential(SearchIndex.UpdateMonitor monitor, IndexWriters writers)
			throws RepositoryException, IOException {
		try (JcrWorkspace workspace = fWorkspaceProvider.createSession(new SystemPrincipal())) {
			for (NodeIterator i = workspace.getSession().getRootNode().getNodes(); i.hasNext();) {
				buildSearchIndex(i.nextNode(), monitor, writers);
			}
		}
	}

	private void rebuildSearchIndexParallel(SearchIndex.UpdateMonitor monitor, int threads, IndexWriters writers)
			throws RepositoryException, IOException {
		// A bounded queue gives back-pressure: the traversal producer blocks once
		// the workers fall behind, so at most a bounded number of node ids are
		// held in memory at any time regardless of repository size.
		final BlockingQueue<String> queue = new ArrayBlockingQueue<>(Math.max(threads * 64, 256));
		final AtomicReference<Throwable> failure = new AtomicReference<>();

		List<Thread> workers = new ArrayList<>(threads);
		for (int t = 0; t < threads; t++) {
			Thread worker = new Thread(new RebuildWorker(queue, monitor, failure, writers),
					"searchindex-rebuild-" + fWorkspaceProvider.getWorkspaceName() + "-" + t);
			worker.setDaemon(true);
			worker.start();
			workers.add(worker);
		}

		boolean interrupted = false;
		try (JcrWorkspace workspace = fWorkspaceProvider.createSession(new SystemPrincipal())) {
			for (NodeIterator i = workspace.getSession().getRootNode().getNodes(); i.hasNext();) {
				enqueueIndexableIds(i.nextNode(), queue, monitor);
			}
		} catch (InterruptedException ex) {
			interrupted = true;
			failure.compareAndSet(null, ex);
		} catch (Throwable ex) {
			failure.compareAndSet(null, ex);
		} finally {
			// Deliver one poison pill per worker no matter what. The queue is FIFO,
			// so every real node id enqueued above is consumed before any worker
			// sees a pill; even if the traversal failed part way, the pills still
			// release every worker. Clear any interrupt first so the interruptible
			// put() calls actually run (a set interrupt makes put() throw
			// immediately, which would strand the pills and leave workers blocked
			// forever on take(), leaking their sessions); retry through spurious
			// interrupts, then restore the interrupt at the end.
			if (Thread.interrupted()) {
				interrupted = true;
			}
			for (int t = 0; t < threads; t++) {
				while (true) {
					try {
						queue.put(REBUILD_POISON);
						break;
					} catch (InterruptedException ex) {
						interrupted = true;
					}
				}
			}
			if (interrupted) {
				Thread.currentThread().interrupt();
			}
		}

		for (Thread worker : workers) {
			try {
				worker.join();
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		}

		Throwable ex = failure.get();
		if (ex != null) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	private void enqueueIndexableIds(Node item, BlockingQueue<String> queue, SearchIndex.UpdateMonitor monitor)
			throws RepositoryException, InterruptedException {
		if (monitor != null && monitor.isCancelled()) {
			return;
		}

		if (JCRs.isSystemPath(item.getPath())) {
			return;
		}

		NodeType type = item.getPrimaryNodeType();
		if (type.isNodeType(NodeType.NT_FOLDER)) {
			for (NodeIterator i = item.getNodes(); i.hasNext();) {
				enqueueIndexableIds(i.nextNode(), queue, monitor);
			}
			return;
		}

		// Only nt:file nodes carry indexable content; updateSearchIndex skips
		// everything else, so there is no point queueing (and re-fetching) it.
		if (type.isNodeType(NodeType.NT_FILE)) {
			queue.put(item.getIdentifier());
		}
	}

	/**
	 * The pair of index writers a search index write goes to — either the live
	 * index or a rebuild session's staging index. The writers are re-acquired
	 * per call (never cached) so a live write always lands in the writer that
	 * is current after a swap.
	 */
	private interface IndexWriters {
		SearchIndex.DocumentWriter getDocumentWriter() throws IOException;

		SearchIndex.SuggestionWriter getSuggestionWriter() throws IOException;
	}

	private final IndexWriters fLiveWriters = new IndexWriters() {
		@Override
		public SearchIndex.DocumentWriter getDocumentWriter() throws IOException {
			return adaptTo(SearchIndex.class).getDocumentWriter();
		}

		@Override
		public SearchIndex.SuggestionWriter getSuggestionWriter() throws IOException {
			return adaptTo(SearchIndex.class).getSuggestionWriter();
		}
	};

	/**
	 * What the commit pipeline touched while a staged rebuild was running.
	 * Updates and removals are only recorded here; the rebuild's catch-up
	 * replays them against the staging index by re-reading the current
	 * repository state, so recording is cheap and ordering races between the
	 * pipeline and the traversal workers resolve themselves.
	 */
	private static class RebuildContext {
		private final Set<String> fTouchedIds = ConcurrentHashMap.newKeySet();
		private final Set<String> fRemovedIds = ConcurrentHashMap.newKeySet();

		void recordTouched(String id) {
			fTouchedIds.add(id);
		}

		void recordRemoved(Collection<String> ids) {
			fRemovedIds.addAll(ids);
		}

		List<String> drainTouched() {
			List<String> drained = new ArrayList<>(fTouchedIds);
			fTouchedIds.removeAll(drained);
			return drained;
		}

		List<String> drainRemoved() {
			List<String> drained = new ArrayList<>(fRemovedIds);
			fRemovedIds.removeAll(drained);
			return drained;
		}
	}

	/**
	 * Reference-identity sentinel that signals a rebuild worker to stop. A fresh
	 * {@code String} instance is used deliberately so it can never be equal by
	 * reference to a real node identifier drawn from the queue.
	 */
	private static final String REBUILD_POISON = new String("__searchindex_rebuild_poison__");

	private class RebuildWorker implements Runnable {
		private final BlockingQueue<String> fQueue;
		private final SearchIndex.UpdateMonitor fMonitor;
		private final AtomicReference<Throwable> fFailure;
		private final IndexWriters fWriters;

		private RebuildWorker(BlockingQueue<String> queue, SearchIndex.UpdateMonitor monitor,
				AtomicReference<Throwable> failure, IndexWriters writers) {
			fQueue = queue;
			fMonitor = monitor;
			fFailure = failure;
			fWriters = writers;
		}

		@Override
		public void run() {
			JcrWorkspace workspace = null;
			try {
				workspace = fWorkspaceProvider.createSession(new SystemPrincipal());
			} catch (Throwable ex) {
				// Record the failure but still drain the queue below so the
				// producer never blocks waiting for a consumer that died.
				fFailure.compareAndSet(null, ex);
			}

			try {
				int sinceRefresh = 0;
				while (true) {
					String id;
					try {
						id = fQueue.take();
					} catch (InterruptedException ex) {
						Thread.currentThread().interrupt();
						break;
					}
					if (id == REBUILD_POISON) {
						break;
					}
					if (workspace == null) {
						continue;
					}
					// A cancelled rebuild keeps draining the queue (so the
					// producer and the poison pills are never stranded) but
					// stops paying for Tika extraction and index writes.
					if (fMonitor != null && fMonitor.isCancelled()) {
						continue;
					}

					try {
						Node item = workspace.getSession().getNodeByIdentifier(id);
						updateSearchIndex(item, fWriters);
						if (fMonitor != null && fMonitor.getPathConsumer() != null) {
							fMonitor.getPathConsumer().accept(item.getPath());
						}
					} catch (ItemNotFoundException ignore) {
						// The node was removed after it was enumerated; nothing to index.
					} catch (Throwable ex) {
						Activator.getDefault().getLogger(JournalObserver.class)
								.error("An error occurred while building the index: " + id, ex);
					}

					// Drop the per-session read caches periodically so a large
					// rebuild does not accumulate transient state without bound.
					if (++sinceRefresh >= 256) {
						sinceRefresh = 0;
						try {
							workspace.getSession().refresh(false);
						} catch (Throwable ignore) {}
					}
				}
			} finally {
				if (workspace != null) {
					try {
						workspace.close();
					} catch (Throwable ignore) {}
				}
			}
		}
	}

	/**
	 * Posts an item-level event of a transaction to the OSGi event bus.
	 *
	 * @param nodeId the identifier of the cluster node that committed the
	 *               transaction ({@code org.mintjams.jcr.cluster.nodeId}),
	 *               posted as {@code node_id}
	 */
	private void postEvent(AdaptableMap<String, Object> event, String nodeId) throws RepositoryException {
		String modifier;
		switch (event.getInteger("event_type")) {
		case Event.NODE_ADDED:
			modifier = "ADDED";
			break;
		case Event.NODE_MOVED:
			modifier = "MOVED";
			break;
		case Event.NODE_REMOVED:
			modifier = "REMOVED";
			break;
		default:
			modifier = "CHANGED";
		}

		AdaptableMap<String, Object> p = AdaptableMap.<String, Object>newBuilder()
				.put("identifier", event.getString("item_id"))
				.put("path", event.getString("item_path"))
				.put("type", event.getString("primary_type"))
				.put("workspace", fWorkspaceProvider.getWorkspaceName())
				.put("user_id", event.getString("user_id"))
				.build();
		if (Strings.isNotEmpty(nodeId)) {
			p.put("node_id", nodeId);
		}
		if (event.containsKey("properties")) {
			@SuppressWarnings("unchecked")
			List<String> properties = (List<String>) event.get("properties");
			p.put("properties", properties.toArray(String[]::new));
		}
		if (event.containsKey("source_path")) {
			p.put("source_path", event.getString("source_path"));
		}

		Activator.getDefault().postEvent(Node.class.getName().replace(".", "/") + "/" + modifier, p);
	}

	private void updateSearchIndex(Node item) throws RepositoryException, IOException {
		// Uncommitted: processTransactionLocked commits once for the whole
		// transaction (commitSearchIndex).
		updateSearchIndex(item, fLiveWriters);
		// While a staged rebuild runs, remember every item the live pipeline
		// (re)indexed; the rebuild's catch-up re-reads them and indexes their
		// then-current state into the staging index, so nothing that changed
		// during the traversal is missing after the swap.
		RebuildContext context = fRebuildContext;
		if (context != null && item.getPrimaryNodeType().isNodeType(NodeType.NT_FILE)) {
			context.recordTouched(item.getIdentifier());
		}
	}

	/**
	 * Writes {@code item} to the given index writers, uncommitted: the live
	 * pipeline commits once per transaction (commitSearchIndex), a bulk rebuild
	 * once at its end. A failure leaves the writers as they are and is the
	 * caller's to handle: rolling them back would discard everything else
	 * written since the last commit, and Lucene's rollback closes the writer,
	 * after which nothing could be written any more.
	 */
	private void updateSearchIndex(Node item, IndexWriters writers) throws RepositoryException, IOException {
		NodeType type = item.getPrimaryNodeType();
		if (!type.isNodeType(NodeType.NT_FILE)) {
			return;
		}

		String itemId = item.getIdentifier();
		Node contentNode = getContentNode(item);
		if (contentNode == null) {
			return;
		}

		WorkspaceQuery workspaceQuery = Adaptables.getAdapter(item, WorkspaceQuery.class);
		Map<String, Boolean> entries = getReadEntries(item);
		String[] authorized = entries.entrySet().stream().filter(Map.Entry::getValue).map(Map.Entry::getKey).toArray(String[]::new);
		String[] readEntries = entries.entrySet().stream().map(e -> (e.getValue() ? "+" : "-") + e.getKey()).toArray(String[]::new);

		SearchIndex.DocumentWriter documentWriter = writers.getDocumentWriter();
		try {
			documentWriter.update(document -> {
				try {
					document.setIdentifier(itemId).setPath(item.getPath());

					String mimeType = null;
					try {
						if (contentNode.hasProperty(JcrProperty.JCR_MIMETYPE)) {
							mimeType = contentNode.getProperty(JcrProperty.JCR_MIMETYPE).getString();
						}
						if (Strings.isEmpty(mimeType)) {
							mimeType = adaptTo(FileTypeDetector.class).probeContentType(Path.of(item.getName()));
						}
						if (Strings.isEmpty(mimeType)) {
							mimeType = JcrProperty.DEFAULT_MIMETYPE;
						}
						document.setMimeType(mimeType);
					} catch (PathNotFoundException ignore) {
						mimeType = JcrProperty.DEFAULT_MIMETYPE;
						document.setMimeType(mimeType);
					}

					String encoding = null;
					try {
						if (mimeType.startsWith("text/")) {
							if (contentNode.hasProperty(JcrProperty.JCR_ENCODING)) {
								encoding = contentNode.getProperty(JcrProperty.JCR_ENCODING).getString();
							}
							if (Strings.isEmpty(encoding)) {
								encoding = StandardCharsets.UTF_8.name();
							}
							document.setEncoding(encoding);
						}
					} catch (PathNotFoundException ignore) {
						document.setEncoding(null);
					}

					try {
						Property dataProperty = contentNode.getProperty(JcrProperty.JCR_DATA);
						// Feed the content from its backing file rather than reading
						// the whole resource into a String first: a large text
						// resource (for example a minified bundle) would otherwise be
						// fully materialised in memory here, then copied again while
						// indexing. The search index reads a bounded prefix instead,
						// decoding text/* with the encoding declared above.
						document.setSize(dataProperty.getLength());
						document.setContent(Adaptables.getAdapter(dataProperty.getValue(), Path.class));
					} catch (PathNotFoundException ignore) {
						document.setSize(0);
						document.setContent("");
					}

					List<String> primaryTypes = new ArrayList<>();
					primaryTypes.addAll(getPrimaryTypes(item));
					for (String name : getPrimaryTypes(contentNode)) {
						if (!primaryTypes.contains(name)) {
							primaryTypes.add(name);
						}
					}
					for (String name : primaryTypes) {
						addProperty(document, JcrProperty.JCR_PRIMARY_TYPE_NAME,
								JcrValue.create(name, PropertyType.STRING));
					}

					List<String> mixinTypes = new ArrayList<>();
					mixinTypes.addAll(getMixinTypes(item));
					for (String name : getMixinTypes(contentNode)) {
						if (!mixinTypes.contains(name)) {
							mixinTypes.add(name);
						}
					}
					for (String name : mixinTypes) {
						addProperty(document, JcrProperty.JCR_MIXIN_TYPES_NAME,
								JcrValue.create(name, PropertyType.STRING));
					}

					document.setCreated(item.getProperty(JcrProperty.JCR_CREATED_NAME).getDate().getTime());
					document.setCreatedBy(item.getProperty(JcrProperty.JCR_CREATED_BY_NAME).getString());
					document.setLastModified(contentNode.getProperty(JcrProperty.JCR_LAST_MODIFIED_NAME).getDate().getTime());
					document.setLastModifiedBy(contentNode.getProperty(JcrProperty.JCR_LAST_MODIFIED_BY_NAME).getString());

					for (Node node : new Node[] { item, contentNode }) {
						for (PropertyIterator i = node.getProperties(); i.hasNext();) {
							Property property = i.nextProperty();
							if (property.getName().equals(JcrProperty.JCR_PRIMARY_TYPE_NAME)
									|| property.getName().equals(JcrProperty.JCR_MIXIN_TYPES_NAME)
									|| property.getName().equals(JcrProperty.JCR_DATA_NAME)
									|| property.getName().equals(JcrProperty.JCR_CREATED_NAME)
									|| property.getName().equals(JcrProperty.JCR_CREATED_BY_NAME)
									|| property.getName().equals(JcrProperty.JCR_LAST_MODIFIED_NAME)
									|| property.getName().equals(JcrProperty.JCR_LAST_MODIFIED_BY_NAME)) {
								continue;
							}
							if (property.getName().startsWith("_")) {
								// The search index keeps the names that begin
								// with an underscore for its own fields.
								Activator.getDefault().getLogger(getClass()).warn("The property '" + property.getName() + "' of " +
										item.getPath() + " is not indexed: a name that begins with '_' is reserved by the search index.");
								continue;
							}

							if (property.isMultiple()) {
								for (Value value : property.getValues()) {
									addProperty(document, property.getName(), value);
								}
							} else {
								addProperty(document, property.getName(), property.getValue());
							}
						}
					}

					document.addAuthorized(authorized);
					document.setReadEntries(readEntries);

					return document;
				} catch (Throwable ex) {
					// A missing item/property usually means the node vanished while it
					// was being indexed (see processTransaction, which verifies and
					// handles that case); keep the log quiet for it.
					if (!isCausedByMissingItem(ex)) {
						Activator.getDefault().getLogger(getClass()).error("An error occurred while creating the index: " + itemId, ex);
					}
					throw Cause.create(ex).wrap(IllegalStateException.class);
				}
			});
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}

		SearchIndex.SuggestionWriter suggestionWriter = writers.getSuggestionWriter();
		try {
			suggestionWriter.delete(itemId);
			List<String> suggestions = new ArrayList<>();
			for (String key : fWorkspaceProvider.getConfiguration().getSuggestionPropertyKeys()) {
				key = workspaceQuery.getResolved(key);
				if (!contentNode.hasProperty(key)) {
					continue;
				}

				Property p = contentNode.getProperty(key);
				if (!p.isMultiple()) {
					for (String v : p.getString().split("\r?\n|\r")) {
						if (Strings.isEmpty(v)) {
							continue;
						}
						suggestions.add(v);
					}
				} else {
					for (Value v : p.getValues()) {
						String s = v.getString();
						if (Strings.isEmpty(s)) {
							continue;
						}
						suggestions.add(s);
					}
				}
			}
			if (!suggestions.isEmpty()) {
				for (String suggestionText : suggestions) {
					suggestionWriter.update(suggestion -> {
						try {
							suggestion.setIdentifier(itemId).setPath(item.getPath());

							String mimeType = null;
							try {
								if (contentNode.hasProperty(JcrProperty.JCR_MIMETYPE)) {
									mimeType = contentNode.getProperty(JcrProperty.JCR_MIMETYPE).getString();
								}
								if (Strings.isEmpty(mimeType)) {
									mimeType = adaptTo(FileTypeDetector.class).probeContentType(Path.of(item.getName()));
								}
								if (Strings.isEmpty(mimeType)) {
									mimeType = JcrProperty.DEFAULT_MIMETYPE;
								}
								suggestion.setMimeType(mimeType);
							} catch (PathNotFoundException ignore) {
								mimeType = JcrProperty.DEFAULT_MIMETYPE;
								suggestion.setMimeType(mimeType);
							}

							String encoding = null;
							try {
								if (mimeType.startsWith("text/")) {
									if (contentNode.hasProperty(JcrProperty.JCR_ENCODING)) {
										encoding = contentNode.getProperty(JcrProperty.JCR_ENCODING).getString();
									}
									if (Strings.isEmpty(encoding)) {
										encoding = StandardCharsets.UTF_8.name();
									}
									suggestion.setEncoding(encoding);
								}
							} catch (PathNotFoundException ignore) {
								suggestion.setEncoding(null);
							}

							try {
								Property dataProperty = contentNode.getProperty(JcrProperty.JCR_DATA);
								// Feed the content from its backing file rather than
								// reading the whole resource into a String first, so a
								// large text resource is not fully materialised in
								// memory here. The search index reads a bounded prefix,
								// decoding text/* with the encoding declared above.
								suggestion.setSize(dataProperty.getLength());
								suggestion.setContent(Adaptables.getAdapter(dataProperty.getValue(), Path.class));
							} catch (PathNotFoundException ignore) {
								suggestion.setSize(0);
								suggestion.setContent("");
							}

							List<String> primaryTypes = new ArrayList<>();
							primaryTypes.addAll(getPrimaryTypes(item));
							for (String name : getPrimaryTypes(contentNode)) {
								if (!primaryTypes.contains(name)) {
									primaryTypes.add(name);
								}
							}
							for (String name : primaryTypes) {
								addProperty(suggestion, JcrProperty.JCR_PRIMARY_TYPE_NAME,
										JcrValue.create(name, PropertyType.STRING));
							}

							List<String> mixinTypes = new ArrayList<>();
							mixinTypes.addAll(getMixinTypes(item));
							for (String name : getMixinTypes(contentNode)) {
								if (!mixinTypes.contains(name)) {
									mixinTypes.add(name);
								}
							}
							for (String name : mixinTypes) {
								addProperty(suggestion, JcrProperty.JCR_MIXIN_TYPES_NAME,
										JcrValue.create(name, PropertyType.STRING));
							}

							suggestion.setCreated(item.getProperty(JcrProperty.JCR_CREATED_NAME).getDate().getTime());
							suggestion.setCreatedBy(item.getProperty(JcrProperty.JCR_CREATED_BY_NAME).getString());
							suggestion.setLastModified(contentNode.getProperty(JcrProperty.JCR_LAST_MODIFIED_NAME).getDate().getTime());
							suggestion.setLastModifiedBy(contentNode.getProperty(JcrProperty.JCR_LAST_MODIFIED_BY_NAME).getString());

							for (Node node : new Node[] { item, contentNode }) {
								for (PropertyIterator i = node.getProperties(); i.hasNext();) {
									Property property = i.nextProperty();
									if (property.getName().equals(JcrProperty.JCR_PRIMARY_TYPE_NAME)
											|| property.getName().equals(JcrProperty.JCR_MIXIN_TYPES_NAME)
											|| property.getName().equals(JcrProperty.JCR_DATA_NAME)
											|| property.getName().equals(JcrProperty.JCR_CREATED_NAME)
											|| property.getName().equals(JcrProperty.JCR_CREATED_BY_NAME)
											|| property.getName().equals(JcrProperty.JCR_LAST_MODIFIED_NAME)
											|| property.getName().equals(JcrProperty.JCR_LAST_MODIFIED_BY_NAME)) {
										continue;
									}
									if (property.getName().startsWith("_")) {
										continue;
									}

									if (property.isMultiple()) {
										for (Value value : property.getValues()) {
											addProperty(suggestion, property.getName(), value);
										}
									} else {
										addProperty(suggestion, property.getName(), property.getValue());
									}
								}
							}

							suggestion.setSuggestion(suggestionText);

							suggestion.addAuthorized(authorized);
							suggestion.setReadEntries(readEntries);

							return suggestion;
						} catch (Throwable ex) {
							Activator.getDefault().getLogger(getClass()).error("An error occurred while creating the index: " + itemId, ex);
							throw Cause.create(ex).wrap(IllegalStateException.class);
						}
					});
				}
			}
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	private void updateSearchIndex(AdaptableMap<String, Object> eventData, Node item) throws RepositoryException, IOException {
		NodeType type = item.getPrimaryNodeType();

		if (type.isNodeType(NodeType.NT_FOLDER)) {
			if (eventData.containsKey("path") || eventData.containsKey("acl")) {
				for (NodeIterator i = item.getNodes(); i.hasNext();) {
					Node childItem = i.nextNode();
					AdaptableMap<String, Object> childEvent = AdaptableMap.<String, Object>newBuilder()
							.put("item_id", childItem.getIdentifier())
							.put("item_path", childItem.getPath())
							.put("primary_type", childItem.getPrimaryNodeType().getName())
							.put("event_type", eventData.getInteger("event_type"))
							.build();
					if (eventData.containsKey("path")) {
						childEvent.put("path", eventData.get("path"));
					}
					if (eventData.containsKey("acl")) {
						childEvent.put("acl", eventData.get("acl"));
					}
					updateSearchIndex(childEvent, childItem);
				}
			}
			return;
		}

		updateSearchIndex(item);
	}

	private Node getContentNode(Node item) throws RepositoryException {
		try {
			return item.getNode(JcrNode.JCR_CONTENT_NAME);
		} catch (PathNotFoundException ignore) {
			if (item.hasProperty(JcrNode.JCR_CONTENT_NAME)) {
				Property p = item.getProperty(JcrNode.JCR_CONTENT_NAME);
				if (p.getType() == PropertyType.REFERENCE) {
					return p.getNode();
				}
			}
		}
		return null;
	}

	private void addProperty(SearchIndex.Document document, String name, Value value) throws ValueFormatException, RepositoryException {
		int type = value.getType();
		if (type == PropertyType.BINARY || type == PropertyType.NAME || type == PropertyType.PATH
				|| type == PropertyType.URI || type == PropertyType.REFERENCE || type == PropertyType.WEAKREFERENCE) {
			document.addProperty(name, "");
			return;
		}

		if (type == PropertyType.BOOLEAN) {
			document.addProperty(name, value.getBoolean());
			return;
		}

		if (type == PropertyType.DATE) {
			document.addProperty(name, value.getDate());
			return;
		}

		if (type == PropertyType.DECIMAL || type == PropertyType.DOUBLE || type == PropertyType.LONG) {
			document.addProperty(name, value.getDecimal());
			return;
		}

		document.addProperty(name, value.getString());
	}

	private void addProperty(SearchIndex.Suggestion suggestion, String name, Value value) throws ValueFormatException, RepositoryException {
		int type = value.getType();
		if (type == PropertyType.BINARY || type == PropertyType.NAME || type == PropertyType.PATH
				|| type == PropertyType.URI || type == PropertyType.REFERENCE || type == PropertyType.WEAKREFERENCE) {
			suggestion.addProperty(name, "");
			return;
		}

		if (type == PropertyType.BOOLEAN) {
			suggestion.addProperty(name, value.getBoolean());
			return;
		}

		if (type == PropertyType.DATE) {
			suggestion.addProperty(name, value.getDate());
			return;
		}

		if (type == PropertyType.DECIMAL || type == PropertyType.DOUBLE || type == PropertyType.LONG) {
			suggestion.addProperty(name, value.getDecimal());
			return;
		}

		suggestion.addProperty(name, value.getString());
	}

	private List<String> getPrimaryTypes(Node item) throws RepositoryException {
		List<String> l = new ArrayList<>();
		NodeType primaryType = item.getPrimaryNodeType();
		l.add(primaryType.getName());
		for (NodeType superType : primaryType.getSupertypes()) {
			if (!superType.isMixin()) {
				l.add(superType.getName());
			}
		}
		return l;
	}

	private List<String> getMixinTypes(Node item) throws RepositoryException {
		List<String> l = new ArrayList<>();
		for (NodeType mixinType : item.getMixinNodeTypes()) {
			if (l.contains(mixinType.getName())) {
				continue;
			}
			l.add(mixinType.getName());
			for (NodeType e : mixinType.getSupertypes()) {
				if (!l.contains(e.getName())) {
					l.add(e.getName());
				}
			}
		}
		return l;
	}

	/**
	 * The read entries that decide who may read the item, in the order they are
	 * applied (root first), as the principal's name with its kind and whether the
	 * entry allows. For a reader the last entry that names one of its principals
	 * decides, so of several entries for one principal only the last is kept,
	 * and an entry for everyone replaces all entries before it.
	 */
	private Map<String, Boolean> getReadEntries(Node item) throws RepositoryException {
		Map<String, Boolean> entries = new LinkedHashMap<>();
		Privilege read = Adaptables.getAdapter(item, JcrAccessControlManager.class).privilegeFromName(Privilege.JCR_READ);
		AccessControlPolicy[] policies = item.getSession().getAccessControlManager().getEffectivePolicies(item.getPath());
		Collections.reverse(Arrays.asList(policies));
		for (AccessControlPolicy acp : policies) {
			for (AccessControlEntry ace : ((JcrAccessControlList) acp).getAccessControlEntries()) {
				for (Privilege p : ace.getPrivileges()) {
					if (!(p.equals(read) || ((JcrPrivilege) p).contains(read))) {
						continue;
					}

					String[] kinds;
					if (ace.getPrincipal() instanceof GroupPrincipal) {
						kinds = new String[] { "@group" };
					} else if (ace.getPrincipal() instanceof RolePrincipal) {
						kinds = new String[] { "@role" };
					} else if (ace.getPrincipal() instanceof UnknownPrincipal) {
						// An index built at startup is written before the identity
						// store can be asked, so the name may be of any kind. The
						// access check goes by the name alone, too.
						kinds = new String[] { "@user", "@group", "@role" };
					} else {
						kinds = new String[] { "@user" };
					}

					if (ace.getPrincipal().getName().equals(EveryonePrincipal.NAME)) {
						entries.clear();
					}
					for (String kind : kinds) {
						String grantee = ace.getPrincipal().getName() + kind;
						// Removed first: a map keeps the place of a name it already has.
						entries.remove(grantee);
						entries.put(grantee, ((JcrAccessControlEntry) ace).isAllow());
					}
				}
			}
		}
		return entries;
	}

	private boolean isFolderType(String primaryType, Workspace workspace) throws IOException {
		try {
			return workspace.getNodeTypeManager().getNodeType(primaryType).isNodeType(NodeType.NT_FOLDER);
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	/**
	 * Whether the failure's cause chain contains a missing-item error
	 * ({@code PathNotFoundException} / {@code ItemNotFoundException}) — the
	 * signature of a node that vanished while it was being indexed. The chain
	 * is walked because the indexing lambda and the writer wrap the original
	 * exception on the way out.
	 */
	/**
	 * How often the index entry of an item is written before a read that fails
	 * for a missing item counts as a failure. Each further attempt reads what
	 * is committed by then; an item that keeps changing under the attempts is
	 * one for the replay of its later transactions.
	 */
	private static final int INDEX_ATTEMPTS = 3;

	/**
	 * Brings the search index up to what is committed of the event's item, and
	 * returns {@code false} when the item no longer exists (its entries are then
	 * the caller's to remove).
	 *
	 * <p>A node can vanish BETWEEN the identifier lookup and the index write: a
	 * short-lived node (a queue marker, a file that is created and removed at
	 * once) is created in this transaction and removed by a later one that
	 * commits while this one is being indexed. The lookup then succeeds and the
	 * property reads fail with PathNotFoundException. That is not a failure of
	 * the transaction — failing it would drop the OTHER nodes' index updates,
	 * and in a cluster hold up the replay of everything after it — so the item
	 * is read once more and, when it is really gone, reported as gone.
	 *
	 * <p>"Read once more" has to be a read of the database. The node cache holds
	 * what was committed when an item was read, and gives an item up when a
	 * transaction that changed it commits on this node, or when such a
	 * transaction of another cluster node is replayed here — which, for the
	 * transaction that removed the item, comes after the one being replayed
	 * now. Until then the cache still answers "it is there", by identifier and
	 * by path, while the item's properties, read from the database, are gone.
	 * So the item and what is cached below it are taken out of the cache
	 * before it is looked up again. When it is still there after all, what
	 * failed was a picture of it that was partly out of date (a child that was
	 * replaced meanwhile), and the index is written again from what is
	 * committed now. Anything else stays a genuine failure.
	 */
	private boolean updateSearchIndex(JcrWorkspace workspace, AdaptableMap<String, Object> event)
			throws RepositoryException, IOException {
		String id = event.getString("item_id");
		for (int attempt = 1;; attempt++) {
			Node item;
			try {
				item = workspace.getSession().getNodeByIdentifier(id);
			} catch (ItemNotFoundException gone) {
				return false;
			}

			try {
				updateSearchIndex(event, item);
				return true;
			} catch (ItemNotFoundException gone) {
				return false;
			} catch (RepositoryException | IOException | RuntimeException ex) {
				if (!isCausedByMissingItem(ex)) {
					throw ex;
				}
				forget(id, item.getPath(), event.getString("item_path"));
				if (attempt >= INDEX_ATTEMPTS) {
					// The last attempt: a failure, unless the item went during it.
					try {
						workspace.getSession().getNodeByIdentifier(id);
					} catch (ItemNotFoundException gone) {
						return false;
					}
					throw ex;
				}
			}
		}
	}

	/**
	 * Takes the item, and everything cached at and below the given paths, out
	 * of the node cache, so that the next read of them is a read of what is
	 * committed.
	 */
	private void forget(String id, String... paths) {
		NodeCache nodeCache = adaptTo(NodeCache.class);
		nodeCache.invalidate(Collections.singleton(id));
		for (String path : paths) {
			if (path != null) {
				nodeCache.invalidateDescendants(path);
			}
		}
	}

	private static boolean isCausedByMissingItem(Throwable ex) {
		for (Throwable t = ex; t != null; t = t.getCause()) {
			if (t instanceof PathNotFoundException || t instanceof ItemNotFoundException) {
				return true;
			}
			if (t.getCause() == t) {
				break;
			}
		}
		return false;
	}

	/**
	 * Removes the index entries of the given removed items — the documents and
	 * suggestions of the plain items, plus, for each removed folder, everything
	 * the index still holds under the folder's path. Nothing is committed here:
	 * the removals are committed with the rest of the transaction
	 * (commitSearchIndex). The path-prefix expansion reads the index through
	 * its near-real-time reader, which sees the deletes made so far, and also
	 * harvests the matched documents' identifiers so the suggestions of a
	 * removed folder's descendants are cleaned up as well.
	 */
	private void removeSearchIndexBatch(List<AdaptableMap<String, Object>> folderEvents, List<String> itemIds)
			throws IOException {
		if (folderEvents.isEmpty() && itemIds.isEmpty()) {
			return;
		}

		Set<String> suggestionIds = new LinkedHashSet<>(itemIds);
		SearchIndex.DocumentWriter documentWriter = adaptTo(SearchIndex.class).getDocumentWriter();
		try {
			if (!itemIds.isEmpty()) {
				documentWriter.delete(itemIds.toArray(String[]::new));
			}
			for (AdaptableMap<String, Object> eventData : folderEvents) {
				suggestionIds.add(eventData.getString("item_id"));
				StringBuilder stmt = new StringBuilder("/jcr:root").append(eventData.getString("item_path")).append("//*");
				for (;;) {
					SearchIndex.QueryResult.Row[] rows = adaptTo(SearchIndex.class)
							.createQuery(stmt.toString(), "jcr:xpath").setOffset(0).setLimit(100).execute().toArray();
					if (rows.length == 0) {
						break;
					}

					String[] ids = Arrays.stream(rows).map(e -> e.getIdentifier()).toArray(String[]::new);
					documentWriter.delete(ids);
					suggestionIds.addAll(Arrays.asList(ids));
				}
			}
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}

		// While a staged rebuild runs, the staging index needs these removals
		// too. The path-prefix expansion above already harvested the removed
		// folders' descendants from the live index, so recording the harvested
		// ids covers them — the staging index itself never needs to be queried.
		RebuildContext context = fRebuildContext;
		if (context != null) {
			context.recordRemoved(suggestionIds);
		}

		SearchIndex.SuggestionWriter suggestionWriter = adaptTo(SearchIndex.class).getSuggestionWriter();
		try {
			suggestionWriter.delete(suggestionIds.toArray(String[]::new));
		} catch (Throwable ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	/**
	 * Commits what has been written to the live search index: once per
	 * transaction, after its updates and removals and before its events. A
	 * commit costs an fsync of every index it writes (the documents, their
	 * taxonomy, the suggestions), so a transaction of many files pays it once
	 * rather than once per file. The search itself does not wait for it: it
	 * reads through the writers' near-real-time readers, which see what is
	 * written before it is committed.
	 */
	private void commitSearchIndex() throws IOException {
		SearchIndex searchIndex = adaptTo(SearchIndex.class);
		SearchIndex.DocumentWriter documentWriter = searchIndex.getDocumentWriter();
		if (documentWriter.hasChanges()) {
			documentWriter.commit();
		}
		SearchIndex.SuggestionWriter suggestionWriter = searchIndex.getSuggestionWriter();
		if (suggestionWriter.hasChanges()) {
			suggestionWriter.commit();
		}
	}

	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		return Adaptables.getAdapter(fWorkspaceProvider, adapterType);
	}

	/**
	 * Applies one committed transaction to this node: aggregates its journal
	 * entries into item-level events, updates this node's search index, and
	 * posts the events to the OSGi event bus. Shared by the local commit
	 * pipeline and, in a cluster, the remote commit poller.
	 *
	 * <p>The search index comes first, all of it, and the events after it:
	 * whoever is told of a change and looks the item up in the index finds
	 * the index up to it. The index is committed once for the transaction,
	 * when everything it changed has been written.
	 *
	 * <p>An item whose index entry cannot be written stops the transaction
	 * there: nothing more is written for it, nothing is committed for it and
	 * no event is posted, and the caller tries the whole transaction again
	 * after a pause, for as long as it takes. What the stopped attempt wrote
	 * stays in the writers, and the next attempt writes it again (an entry is
	 * replaced by its identifier). Nothing in an item's own content stops it
	 * for good: what the search index cannot take of a property is left out
	 * of its entry and logged. What remains is trouble with the disk, the
	 * database or the memory, which passes, or which an administrator puts
	 * right; then the transaction goes through, and those after it follow.
	 *
	 * @param nodeId the identifier of the cluster node that committed the
	 *               transaction, posted with each event as {@code node_id}
	 */
	private void processTransaction(JcrWorkspace workspace, String transactionId, String nodeId)
			throws IOException, SQLException, RepositoryException {
		// Read side of the pipeline lock: a staged rebuild's final catch-up and
		// swap (the write side) wait for the transaction being applied here and
		// briefly hold back the next one.
		fPipelineLock.readLock().lock();
		try {
			processTransactionLocked(workspace, transactionId, nodeId);
		} finally {
			fPipelineLock.readLock().unlock();
		}
	}

	/**
	 * The pause before a transaction that failed is tried again: it doubles
	 * from the first to the longest, and stays there. The transactions after
	 * it wait meanwhile, by the pipeline of this node's own commits and by the
	 * replay of the other nodes'; none is passed over, as one that is would
	 * lack its events and index entries for good.
	 */
	private static final long RETRY_PAUSE_MILLIS = 5000L;
	private static final long RETRY_PAUSE_MAX_MILLIS = 60000L;

	/** A transaction of another cluster node that could not be replayed. */
	private static final class ReplayException extends IOException {
		private static final long serialVersionUID = 1L;

		private final String fTransactionId;

		private ReplayException(String transactionId, String message, Throwable cause) {
			super(message, cause);
			fTransactionId = transactionId;
		}
	}

	/** The pause after the given number of failed attempts in a row. */
	private static long retryPause(int attempts) {
		long pause = RETRY_PAUSE_MILLIS;
		for (int i = 1; i < attempts && pause < RETRY_PAUSE_MAX_MILLIS; i++) {
			pause *= 2;
		}
		return Math.min(pause, RETRY_PAUSE_MAX_MILLIS);
	}

	private void processTransactionLocked(JcrWorkspace workspace, String transactionId, String nodeId)
			throws IOException, SQLException, RepositoryException {
		WorkspaceQuery workspaceQuery = Adaptables.getAdapter(workspace, WorkspaceQuery.class);
		try (Query.Result result = workspaceQuery.journal().listJournal(transactionId)) {
			Map<String, AdaptableMap<String, Object>> events = new LinkedHashMap<>();
			for (AdaptableMap<String, Object> r : result) {
				String id = r.getString("item_id");
				String path = r.getString("item_path");
				int eventType = r.getInteger("event_type");
				String primaryType = r.getString("primary_type");
				String userID = r.getString("user_id");

				if (path.equals("/" + JcrNode.JCR_SYSTEM_NAME) || path.startsWith("/" + JcrNode.JCR_SYSTEM_NAME + "/")) {
					continue;
				}

				if (eventType == Event.NODE_ADDED) {
					do {
						if (path.endsWith(JcrNode.JCR_CONTENT_NAME)) {
							break;
						}

						events.put(id, AdaptableMap.<String, Object>newBuilder()
								.put("item_id", id)
								.put("item_path", path)
								.put("primary_type", primaryType)
								.put("event_type", eventType)
								.put("user_id", userID)
								.build());
					} while (false);
					continue;
				}

				if (eventType == Event.NODE_MOVED) {
					do {
						if (path.endsWith(JcrNode.JCR_CONTENT_NAME)) {
							break;
						}

						AdaptableMap<String, Object> event = events.get(id);
						Map<String, Object> eventInfo = Activator.getDefault().parseJSON(r.getString("event_info"));
						if (event == null) {
							events.put(id, AdaptableMap.<String, Object>newBuilder()
									.put("item_id", id)
									.put("item_path", path)
									.put("primary_type", primaryType)
									.put("event_type", eventType)
									.put("source_path", eventInfo.get("source_path"))
									.put("path", true)
									.put("user_id", userID)
									.build());
						} else {
							event.put("item_path", path);
							if (event.getInteger("event_type") != Event.NODE_ADDED) {
								event.put("event_type", Event.NODE_MOVED);
							}
							if (!event.containsKey("source_path")) {
								event.put("source_path", eventInfo.get("source_path"));
							}
							event.put("path", true);
						}
					} while (false);
					continue;
				}

				if (eventType == Event.NODE_REMOVED) {
					do {
						if (path.endsWith(JcrNode.JCR_CONTENT_NAME)) {
							break;
						}

						AdaptableMap<String, Object> event = events.get(id);
						if (event == null) {
							events.put(id, AdaptableMap.<String, Object>newBuilder()
									.put("item_id", id)
									.put("item_path", path)
									.put("primary_type", primaryType)
									.put("event_type", eventType)
									.put("user_id", userID)
									.build());
						} else {
							if (event.getInteger("event_type") == Event.NODE_ADDED) {
								events.remove(event.getString("item_id"));
								break;
							}

							event.put("event_type", eventType);
						}
					} while (false);
					continue;
				}

				if (eventType == Event.PROPERTY_ADDED
						|| eventType == Event.PROPERTY_CHANGED
						|| eventType == Event.PROPERTY_REMOVED) {
					JcrPath itemPath = JcrPath.valueOf(path);
					if (itemPath.getName().toString().equals(JcrNode.JCR_CONTENT_NAME)) {
						itemPath = itemPath.getParent();
					}

					Node item = null;
					try {
						item = workspace.getSession().getNode(itemPath.toString());

						AdaptableMap<String, Object> event = events.get(item.getIdentifier());
						if (event == null) {
							List<String> properties = new ArrayList<>();
							properties.add(r.getString("property_name"));
							events.put(item.getIdentifier(), AdaptableMap.<String, Object>newBuilder()
									.put("item_id", item.getIdentifier())
									.put("item_path", itemPath.toString())
									.put("primary_type", item.getPrimaryNodeType().getName())
									.put("event_type", eventType)
									.put("properties", properties)
									.put("user_id", userID)
									.build());
						} else {
							@SuppressWarnings("unchecked")
							List<String> properties = (List<String>) event.get("properties");
							if (properties == null) {
								properties = new ArrayList<>();
								event.put("properties", properties);
							}
							properties.add(r.getString("property_name"));
						}
					} catch (PathNotFoundException | ItemNotFoundException ignore) {
						// The node carrying this property no longer exists. When the
						// remote commit poller replays a historical transaction, the
						// node it touched may already have been removed by a later
						// committed transaction; a path lookup then fails with
						// PathNotFoundException (an id lookup with ItemNotFoundException).
						// Either way the item is gone, so there is nothing to index or
						// notify for it here: skip the event, consistent with the
						// id-based lookup below.
						// The lookup may also have been answered from the node cache,
						// which holds the node until its removal is replayed here; it
						// is then the node's type, read from the database, that is
						// missing. The cache gives the node up, so that the next
						// lookup does not find it there again.
						if (item != null) {
							forget(item.getIdentifier(), itemPath.toString());
						}
					}
					continue;
				}

				if (eventType == Event.ACCESS_CONTROL_POLICY_CHANGED
						|| eventType == Event.ACCESS_CONTROL_POLICY_REMOVED) {
					do {
						if (path.endsWith(JcrNode.JCR_CONTENT_NAME)) {
							break;
						}

						AdaptableMap<String, Object> event = events.get(id);
						if (event == null) {
							events.put(id, AdaptableMap.<String, Object>newBuilder()
									.put("item_id", id)
									.put("item_path", path)
									.put("primary_type", primaryType)
									.put("event_type", eventType)
									.put("acl", true)
									.put("user_id", userID)
									.build());
						} else {
							event.put("acl", true);
						}
					} while (false);
					continue;
				}
			}

			// The search index first, then the events. The index is brought up
			// to the whole transaction before the first event is posted, rather
			// than item by item: the removals reach the index as one batch after
			// the loop (an index commit is expensive (fsync), and a delete
			// transaction can carry many removal events, so committing per event
			// made large deletes hammer the index writer), and the events are to
			// go out in the order of the journal, those of removed items among
			// the others.
			List<String> removedDocumentIds = new ArrayList<>();
			List<AdaptableMap<String, Object>> removedFolderEvents = new ArrayList<>();
			for (String id : events.keySet()) {
				AdaptableMap<String, Object> event = events.get(id);
				try {
					if (!updateSearchIndex(workspace, event)) {
						// Gone: its entries leave the index with the batch below.
						if (isFolderType(event.getString("primary_type"), workspace)) {
							removedFolderEvents.add(event);
						} else {
							removedDocumentIds.add(event.getString("item_id"));
						}
					}
				} catch (Throwable ex) {
					// Stop the transaction here; it is tried again from its
					// start after a pause.
					throw new IOException("The search index entry of " + event.getString("item_path") +
							" could not be written; the transaction '" + transactionId + "' on workspace '" +
							fWorkspaceProvider.getWorkspaceName() + "' is stopped there and tried again.", ex);
				}
				workspace.getSession().refresh(true);
			}
			removeSearchIndexBatch(removedFolderEvents, removedDocumentIds);
			// One commit for the whole transaction.
			try {
				commitSearchIndex();
			} catch (Throwable ex) {
				throw new IOException("The search index changes of the transaction '" + transactionId +
						"' on workspace '" + fWorkspaceProvider.getWorkspaceName() +
						"' could not be committed; the transaction is tried again.", ex);
			}

			// The index has all of the transaction: the events go out, once.
			// One that cannot be posted is logged; the transaction is applied
			// all the same, as trying it again would post the others twice.
			for (AdaptableMap<String, Object> event : events.values()) {
				try {
					postEvent(event, nodeId);
				} catch (Throwable ex) {
					Activator.getDefault().getLogger(getClass()).error("The event of " + event.getString("item_path") +
							" in the transaction '" + transactionId + "' could not be posted.", ex);
				}
			}
		}
	}

	private class Task implements Runnable {
		@Override
		public void run() {
			try {
				// A transaction stays first in the list until it is applied, so
				// that one the close leaves behind is counted with the rest.
				while (!fStopRequested) {
					String transactionId;
					synchronized (fTransactionIdentifiers) {
						while (fTransactionIdentifiers.isEmpty() && !fCloseRequested && !fStopRequested) {
							try {
								fTransactionIdentifiers.wait();
							} catch (InterruptedException ignore) {}
						}
						if (fTransactionIdentifiers.isEmpty()) {
							// Closed, and everything committed before is applied.
							break;
						}
						transactionId = fTransactionIdentifiers.get(0);
					}

					if (!apply(transactionId)) {
						break;
					}
					synchronized (fTransactionIdentifiers) {
						fTransactionIdentifiers.remove(0);
					}
				}
			} finally {
				int left;
				synchronized (fTransactionIdentifiers) {
					left = fTransactionIdentifiers.size();
					fTransactionIdentifiers.clear();
				}
				if (left > 0 && fDropRequested) {
					Activator.getDefault().getLogger(JournalObserver.class).info(left + " transaction(s) committed on workspace '" +
							fWorkspaceProvider.getWorkspaceName() + "' were dropped without being applied to its search index: " +
							"the workspace is being removed.");
				} else if (left > 0) {
					Activator.getDefault().getLogger(JournalObserver.class).warn(left + " transaction(s) committed on workspace '" +
							fWorkspaceProvider.getWorkspaceName() + "' were not applied to its search index, and their events " +
							"were not posted: the workspace was closed first.");
				}
			}
		}

		/**
		 * Brings the search index up to a transaction this node committed, and
		 * posts its events. A failure is tried again after a pause, like the
		 * replay of another node's transaction, until the transaction goes
		 * through: the transactions after it wait for it, so that none of them
		 * is applied without its events and index entries. Each failure is
		 * logged, with the item it stopped at. Once the observer is closed, a
		 * failure is not tried again.
		 *
		 * @return whether the transaction was applied
		 */
		private boolean apply(String transactionId) {
			int attempts = 0;
			String nodeId = adaptTo(JcrRepository.class).getConfiguration().getClusterNodeId();
			while (!fStopRequested) {
				boolean applied = false;
				try (JcrWorkspace workspace = fWorkspaceProvider.createSession(new SystemPrincipal())) {
					processTransaction(workspace, transactionId, nodeId);
					applied = true;
				} catch (Throwable ex) {
					if (applied) {
						// Only the session failed to close.
						Activator.getDefault().getLogger(JournalObserver.class).error("An error occurred while writing the journal: " + transactionId, ex);
						return true;
					}
					attempts++;
					if (fCloseRequested || fStopRequested) {
						// What the close takes away (the search index, the
						// database) is the likely cause: no stack trace.
						Activator.getDefault().getLogger(JournalObserver.class).warn("The transaction '" + transactionId +
								"' could not be applied on workspace '" + fWorkspaceProvider.getWorkspaceName() +
								"' while it was being closed; it is not tried again (" + describe(ex) + ").");
						return false;
					}
					long pause = retryPause(attempts);
					Activator.getDefault().getLogger(JournalObserver.class).error("The transaction '" + transactionId +
							"' could not be applied on workspace '" + fWorkspaceProvider.getWorkspaceName() +
							"' (attempt " + attempts + "); it is tried again in " + (pause / 1000) + " seconds.", ex);
					// Cut short by the close, which leaves one more attempt.
					pause(fTransactionIdentifiers, pause);
					continue;
				}
				if (attempts > 0) {
					Activator.getDefault().getLogger(JournalObserver.class).info("The transaction '" + transactionId +
							"' was applied on workspace '" + fWorkspaceProvider.getWorkspaceName() + "' at attempt " +
							(attempts + 1) + ".");
				}
				return true;
			}
			return false;
		}
	}

	/**
	 * Consumes the cluster commit log: transactions committed by other nodes
	 * are replayed against this node's caches and search index, and their
	 * events are posted locally, so a clustered node behaves as if the
	 * remote commits had happened here. The consumed position is persisted
	 * per node; a marker is only consumed past once it is old enough that no
	 * concurrently committing transaction can still surface behind it, which
	 * assumes the cluster nodes run with synchronized clocks.
	 */
	private class RemotePoller implements Runnable {
		// Poll cadence is adaptive and configurable; see
		// JcrRepositoryConfiguration#getClusterPollIntervalMillis (floor) and
		// #getClusterPollMaxIntervalMillis (idle ceiling).
		private static final long STABILITY_GRACE_MILLIS = 10000L;
		private static final int BATCH_LIMIT = 200;
		private static final int PROCESSED_CACHE_SIZE = 4096;

		private final Set<String> fProcessed = new LinkedHashSet<>();
		/** The transaction the replay stopped at, and how many times in a row. */
		private String fFailedTransactionId;
		private int fFailedAttempts;

		@Override
		public void run() {
			String nodeId = adaptTo(ClusterController.class).getNodeId();
			long consumed = -1;
			long pollInterval = -1;
			long lastRead = 0L;
			boolean appliedRemoteChange = false;
			while (!fCloseRequested) {
				// Adaptive cadence, read live each cycle so it retunes without a
				// restart: poll at the floor while remote commits keep arriving and
				// back off geometrically toward the ceiling while idle, so a quiet
				// cluster costs little while a busy one stays sub-second. The
				// previous cycle's outcome chooses this cycle's wait.
				JcrRepositoryConfiguration config = adaptTo(JcrRepository.class).getConfiguration();
				long floor = config.getClusterPollIntervalMillis();
				long ceiling = config.getClusterPollMaxIntervalMillis();
				if (pollInterval < 0 || appliedRemoteChange) {
					pollInterval = floor;
				} else if (pollInterval < ceiling) {
					pollInterval = Math.min(ceiling, pollInterval * 2);
				}
				if (pollInterval < floor) {
					pollInterval = floor;
				} else if (pollInterval > ceiling) {
					pollInterval = ceiling;
				}
				appliedRemoteChange = false;

				// Wait for the interval, or until another node's wake-up — but
				// never read sooner than the floor after the previous read.
				synchronized (fRemoteLock) {
					long deadline = System.currentTimeMillis() + pollInterval;
					try {
						while (!fCloseRequested) {
							long now = System.currentTimeMillis();
							long due = fWakeRequested ? Math.min(deadline, Math.max(now, lastRead + floor)) : deadline;
							if (now >= due) {
								break;
							}
							fRemoteLock.wait(due - now);
						}
					} catch (InterruptedException ignore) {}
					// This read covers every wake-up received so far; one that
					// arrives while it runs is served by the next.
					fWakeRequested = false;
				}
				lastRead = System.currentTimeMillis();

				if (fCloseRequested) {
					continue;
				}

				try (JcrWorkspace workspace = fWorkspaceProvider.createSession(new SystemPrincipal())) {
					Connection connection = Adaptables.getAdapter(workspace, Connection.class);

					if (consumed < 0) {
						consumed = ClusterJournal.getConsumedSeq(connection, nodeId);
						if (consumed < 0) {
							// A node that has never consumed the journal starts at
							// the current head: the history before it is covered
							// by the node's initial search index build.
							consumed = ClusterJournal.getMaxCommitSeq(connection);
							ClusterJournal.setConsumedSeq(connection, nodeId, consumed);
							connection.commit();
						}
					}

					List<AdaptableMap<String, Object>> markers = new ArrayList<>();
					try (Query.Result result = ClusterJournal.listCommittedTransactions(connection, consumed,
							nodeId, BATCH_LIMIT)) {
						for (AdaptableMap<String, Object> r : result) {
							markers.add(r);
						}
					}
					if (markers.isEmpty()) {
						continue;
					}

					// Replaying reads the current committed state, which already
					// includes the later transactions of this batch. Drop what all
					// of them touched before replaying any: otherwise a node that a
					// later transaction removed is still served from the cache while
					// its properties are gone, and the replay fails on it.
					for (AdaptableMap<String, Object> marker : markers) {
						String transactionId = marker.getString("transaction_id");
						if (fProcessed.contains(transactionId)) {
							continue;
						}
						try {
							invalidate(workspace, transactionId);
						} catch (Throwable ex) {
							throw new ReplayException(transactionId, "The journal of the transaction '" + transactionId +
									"' of another cluster node could not be read on workspace '" +
									fWorkspaceProvider.getWorkspaceName() + "'", ex);
						}
					}

					long stableCutoff = System.currentTimeMillis() - STABILITY_GRACE_MILLIS;
					long newConsumed = consumed;
					boolean stable = true;
					for (AdaptableMap<String, Object> marker : markers) {
						if (fCloseRequested) {
							break;
						}

						String transactionId = marker.getString("transaction_id");
						if (!fProcessed.contains(transactionId)) {
							try {
								processTransaction(workspace, transactionId, marker.getString("node_id"));
							} catch (Throwable ex) {
								throw new ReplayException(transactionId, "The transaction '" + transactionId +
										"' of another cluster node could not be replayed on workspace '" +
										fWorkspaceProvider.getWorkspaceName() + "'", ex);
							}
							setProcessed(transactionId);
							if (transactionId.equals(fFailedTransactionId)) {
								Activator.getDefault().getLogger(JournalObserver.class).info("The transaction '" +
										transactionId + "' of another cluster node was replayed on workspace '" +
										fWorkspaceProvider.getWorkspaceName() + "' at attempt " + (fFailedAttempts + 1) + ".");
								fFailedTransactionId = null;
								fFailedAttempts = 0;
							}
							// Real remote activity this cycle: keep polling at the floor.
							appliedRemoteChange = true;
						}

						// Markers become visible when their transaction commits,
						// which can be after later sequence numbers are already
						// visible. Only consume past a marker once nothing can
						// still surface behind it; until then, the processed set
						// keeps re-reads from replaying the same transaction.
						if (stable && marker.getLong("committed") <= stableCutoff) {
							newConsumed = marker.getLong("commit_seq");
						} else {
							stable = false;
						}
					}

					if (newConsumed != consumed) {
						ClusterJournal.setConsumedSeq(connection, nodeId, newConsumed);
						connection.commit();
						consumed = newConsumed;
					}
				} catch (Throwable ex) {
					// The replay stops where it failed, and comes back to it
					// after a pause, for as long as it takes: the transactions
					// after it wait, so that none is replayed without the one
					// before it.
					String transactionId = (ex instanceof ReplayException) ? ((ReplayException) ex).fTransactionId : null;
					if (transactionId == null || !transactionId.equals(fFailedTransactionId)) {
						fFailedTransactionId = transactionId;
						fFailedAttempts = 0;
					}
					fFailedAttempts++;
					long pause = retryPause(fFailedAttempts);
					String message = (ex instanceof ReplayException) ? ex.getMessage() :
							"An error occurred while consuming the cluster journal on workspace '" +
									fWorkspaceProvider.getWorkspaceName() + "'";
					if (fCloseRequested) {
						// Replayed again when the workspace is opened again; what
						// the close takes away is the likely cause: no stack trace.
						Activator.getDefault().getLogger(JournalObserver.class).warn(message +
								" while the workspace was being closed; it is replayed when the workspace is opened again (" +
								describe((ex instanceof ReplayException) ? ex.getCause() : ex) + ").");
						continue;
					}
					Activator.getDefault().getLogger(JournalObserver.class).error(message + " (attempt " + fFailedAttempts +
							"); it is tried again in " + (pause / 1000) + " seconds.",
							(ex instanceof ReplayException) ? ex.getCause() : ex);
					pause(fRemoteLock, pause);
					continue;
				}
			}
		}

		private void setProcessed(String transactionId) {
			fProcessed.add(transactionId);
			while (fProcessed.size() > PROCESSED_CACHE_SIZE) {
				Iterator<String> i = fProcessed.iterator();
				i.next();
				i.remove();
			}
		}

		/**
		 * Drops everything the remote transaction touched from this node's
		 * caches before its journal entries are replayed, so that the replay
		 * and all subsequent reads see the committed state.
		 */
		private void invalidate(JcrWorkspace workspace, String transactionId)
				throws IOException, SQLException, RepositoryException {
			WorkspaceQuery workspaceQuery = Adaptables.getAdapter(workspace, WorkspaceQuery.class);

			Set<String> ids = new HashSet<>();
			Set<String> subtreePaths = new HashSet<>();
			boolean accessControlAffected = false;
			try (Query.Result result = workspaceQuery.journal().listJournal(transactionId)) {
				for (AdaptableMap<String, Object> r : result) {
					ids.add(r.getString("item_id"));

					int eventType = r.getInteger("event_type");
					if (eventType == Event.NODE_MOVED || eventType == Event.NODE_REMOVED) {
						// The journal carries only the subtree root; the cached
						// paths of all of its descendants are affected.
						subtreePaths.add(r.getString("item_path"));
						if (eventType == Event.NODE_MOVED) {
							Map<String, Object> eventInfo = Activator.getDefault().parseJSON(r.getString("event_info"));
							Object sourcePath = (eventInfo == null) ? null : eventInfo.get("source_path");
							if (sourcePath != null) {
								subtreePaths.add(sourcePath.toString());
							}
						}
						continue;
					}

					if (eventType == Event.ACCESS_CONTROL_POLICY_CHANGED
							|| eventType == Event.ACCESS_CONTROL_POLICY_REMOVED) {
						accessControlAffected = true;
					}
				}
			}

			NodeCache nodeCache = adaptTo(NodeCache.class);
			nodeCache.invalidate(ids);

			AccessControlStore accessControlStore = adaptTo(AccessControlStore.class);
			for (String path : subtreePaths) {
				nodeCache.invalidateDescendants(path);
				// Moved or removed subtrees invalidate the path-keyed access
				// control view when they carried entries.
				if (!accessControlAffected
						&& (accessControlStore.hasEntriesAt(path) || accessControlStore.hasEntriesUnder(path))) {
					accessControlAffected = true;
				}
			}

			if (accessControlAffected) {
				accessControlStore.markStale();
			}
		}
	}

}
