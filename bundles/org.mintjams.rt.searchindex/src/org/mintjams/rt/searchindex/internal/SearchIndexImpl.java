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

package org.mintjams.rt.searchindex.internal;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import org.apache.lucene.facet.FacetsConfig;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.MMapDirectory;
import org.mintjams.rt.searchindex.internal.query.JcrXPathQuery;
import org.mintjams.searchindex.SearchIndex;
import org.mintjams.searchindex.SearchIndexConfiguration;
import org.mintjams.searchindex.query.InvalidQuerySyntaxException;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.io.IOs;

public class SearchIndexImpl implements SearchIndex, Adaptable {

	// A move of an index directory is tried this often: on Windows a virus
	// scanner or an indexing service can hold one of its files for a moment.
	private static final int MOVE_ATTEMPTS = 10;
	private static final long MOVE_RETRY_MILLIS = 200;

	private final SearchIndexConfigurationImpl fConfig;

	// The live core. Replaced as a unit by a rebuild swap: every field is
	// assigned in openCore() under the swap write lock (or the constructor)
	// and read either under the read lock or from within the core itself.
	private volatile Directory fDocumentIndexDirectory;
	private volatile Directory fDocumentTaxonomyDirectory;
	private volatile Directory fSuggestionIndexDirectory;
	private volatile FacetsConfig fFacetsConfig;
	private volatile DocumentWriterImpl fDocumentWriter;
	private volatile SuggestionWriterImpl fSuggestionWriter;
	private volatile DocumentReader fDocumentReader;
	private volatile SuggestionReader fSuggestionReader;
	private volatile List<String> fMultiValuedDimensions;

	// Serializes queries and incremental writes (read side) against the swap
	// of a rebuilt index (write side): a swap waits for in-flight operations
	// and blocks new ones for its (short) duration.
	private final ReentrantReadWriteLock fSwapLock = new ReentrantReadWriteLock();
	private final Object fMultiValuedLock = new Object();
	private volatile RebuildSessionImpl fRebuildSession;
	private FieldTypeProvider fFieldTypeProvider;
	private boolean fHasMultiValuedDimensionsChanges;
	private volatile boolean fCloseRequested;

	private SearchIndexImpl(SearchIndexConfigurationImpl config) throws IOException {
		fConfig = config;
		repairAtOpen();
		openCore();
	}

	public static SearchIndexImpl create(SearchIndexConfigurationImpl config) throws IOException {
		return new SearchIndexImpl(config);
	}

	/**
	 * Finishes what an interrupted rebuild left behind before the index opens.
	 * A present swap.state means a commit was interrupted after the staged
	 * index was complete: the swap is rolled forward (never rolled back).
	 * Anything else under rebuild/ or *.old is a leftover of an interrupted
	 * rebuild or cleanup and is discarded — the live directories are
	 * authoritative.
	 */
	private void repairAtOpen() throws IOException {
		if (Files.exists(fConfig.getSwapStatePath())) {
			Activator.getLogger(getClass()).warn("Rolling an interrupted search index swap forward: " + fConfig.getDataPath());
			completeSwapMoves();
		}
		try {
			IOs.deleteIfExists(fConfig.getRebuildPath());
			IOs.deleteIfExists(fConfig.getDocumentBackupPath());
			IOs.deleteIfExists(fConfig.getSuggestionBackupPath());
			Files.deleteIfExists(fConfig.getSwapStatePath());
		} catch (Throwable ex) {
			Activator.getLogger(getClass()).warn("Could not clean up search index leftovers: " + fConfig.getDataPath(), ex);
		}
	}

	private void openCore() throws IOException {
		try {
			List<String> multiValuedDimensions;
			if (Files.exists(fConfig.getMultiValuedPath())) {
				multiValuedDimensions = new ArrayList<>(Files.readAllLines(fConfig.getMultiValuedPath(), StandardCharsets.UTF_8));
			} else {
				multiValuedDimensions = new ArrayList<>();
			}
			FacetsConfig facetsConfig = new FacetsConfig();
			for (String dimension : multiValuedDimensions) {
				facetsConfig.setMultiValued(dimension, true);
			}
			synchronized (fMultiValuedLock) {
				fMultiValuedDimensions = multiValuedDimensions;
				fFacetsConfig = facetsConfig;
				fHasMultiValuedDimensionsChanges = false;
			}

			fDocumentIndexDirectory = MMapDirectory.open(fConfig.getDocumentIndexPath());
			fDocumentTaxonomyDirectory = MMapDirectory.open(fConfig.getDocumentTaxonomyPath());
			fSuggestionIndexDirectory = MMapDirectory.open(fConfig.getSuggestionIndexPath());

			fDocumentWriter = new DocumentWriterImpl(this);
			fSuggestionWriter = new SuggestionWriterImpl(this);
			fDocumentReader = new DocumentReader(this);
			fSuggestionReader = new SuggestionReader(this);
		} catch (Throwable ex) {
			closeCoreQuietly();
			if (ex instanceof IOException) {
				throw (IOException) ex;
			}
			throw new IOException(ex);
		}
	}

	/** Closes whatever part of the core is open — readers first, then writers, then directories. */
	private void closeCoreQuietly() {
		for (Closeable closeable : new Closeable[] {
				fDocumentReader, fSuggestionReader, fDocumentWriter, fSuggestionWriter,
				fDocumentIndexDirectory, fDocumentTaxonomyDirectory, fSuggestionIndexDirectory }) {
			if (closeable == null) {
				continue;
			}
			try {
				closeable.close();
			} catch (Throwable ignore) {}
		}
		fDocumentReader = null;
		fSuggestionReader = null;
		fDocumentWriter = null;
		fSuggestionWriter = null;
		fDocumentIndexDirectory = null;
		fDocumentTaxonomyDirectory = null;
		fSuggestionIndexDirectory = null;
	}

	@Override
	public SearchIndex.Query createQuery(String statement, String language) throws IOException {
		if ("jcr:xpath".equals(language)) {
			if (!(statement.startsWith(JcrXPathQuery.JCR_ROOT_PATH + "/") || statement.startsWith("//"))) {
				throw new InvalidQuerySyntaxException(statement);
			}
			return new JcrXPathQuery(statement, this);
		}

		if ("native".equals(language)) {
			if (!statement.startsWith("[")) {
				throw new InvalidQuerySyntaxException(statement);
			}
			return new JcrXPathQuery("//*" + statement, this);
		}

		throw new IllegalArgumentException("Unsupported query language: " + language);
	}

	@Override
	public DocumentWriter getDocumentWriter() throws IOException {
		Lock lock = fSwapLock.readLock();
		lock.lock();
		try {
			if (fCloseRequested) {
				throw new IOException("SearchIndex has been closed.");
			}
			return fDocumentWriter;
		} finally {
			lock.unlock();
		}
	}

	@Override
	public SuggestionWriter getSuggestionWriter() throws IOException {
		Lock lock = fSwapLock.readLock();
		lock.lock();
		try {
			if (fCloseRequested) {
				throw new IOException("SearchIndex has been closed.");
			}
			return fSuggestionWriter;
		} finally {
			lock.unlock();
		}
	}

	@Override
	public SearchIndex with(FieldTypeProvider fieldTypeProvider) throws IOException {
		fFieldTypeProvider = fieldTypeProvider;
		return this;
	}

	@Override
	public RebuildSession createRebuildSession() throws IOException {
		synchronized (this) {
			if (fCloseRequested) {
				throw new IOException("SearchIndex has been closed.");
			}
			if (fRebuildSession != null) {
				throw new IOException("A rebuild session is already in progress.");
			}
			// Discard the staging area of a previously interrupted rebuild.
			IOs.deleteIfExists(fConfig.getRebuildPath());

			// The staging index is a full SearchIndexImpl of its own, rooted at
			// rebuild/ and sharing the live index's configuration (analyzers,
			// dictionaries), so a rebuild produces exactly what a fresh open
			// would.
			SearchIndexConfigurationImpl stagingConfig = new SearchIndexConfigurationImpl();
			stagingConfig.setDataPath(fConfig.getRebuildPath());
			stagingConfig.setConfigPath(fConfig.getConfigPath());
			SearchIndexImpl staging = (SearchIndexImpl) stagingConfig.createSearchIndex();
			fRebuildSession = new RebuildSessionImpl(this, staging);
			return fRebuildSession;
		}
	}

	synchronized void rebuildSessionClosed(RebuildSessionImpl session) {
		if (fRebuildSession == session) {
			fRebuildSession = null;
		}
	}

	/**
	 * Makes the staged index live. Called by the rebuild session's commit after
	 * the staging writers are committed and every staging file handle is
	 * released. Queries and incremental writes block for the duration. A query
	 * reads its rows within its execution, so once this holds the write lock
	 * nothing uses the old index, and it is closed before its directories are
	 * moved: Windows refuses to rename a directory while a file in it is open.
	 */
	void swapFromRebuild(SearchIndexConfigurationImpl builtWith) throws IOException {
		fSwapLock.writeLock().lock();
		try {
			if (fCloseRequested) {
				throw new IOException("SearchIndex has been closed.");
			}
			Activator.getLogger(getClass()).info("Swapping in the rebuilt search index: " + fConfig.getDataPath());

			// The staged index is complete: from here an interruption (the node
			// stopping) is finished at the next open, never undone.
			Files.writeString(fConfig.getSwapStatePath(), "swap", StandardCharsets.UTF_8);

			closeCoreQuietly();
			try {
				completeSwapMoves();
			} catch (Throwable ex) {
				reopenAfterFailedSwap(builtWith, ex);
				throw ex;
			}
			// The swapped-in index was made with the settings the staging index
			// read when the rebuild began (a changed search.yml among them), so
			// it is searched and written with those, not with the ones this
			// index read when it was opened.
			fConfig.adoptSettings(builtWith);
			openCore();
			Files.deleteIfExists(fConfig.getSwapStatePath());
		} finally {
			fSwapLock.writeLock().unlock();
		}

		// Best-effort cleanup; anything left over is removed at the next open.
		try {
			IOs.deleteIfExists(fConfig.getDocumentBackupPath());
			IOs.deleteIfExists(fConfig.getSuggestionBackupPath());
			IOs.deleteIfExists(fConfig.getRebuildPath());
		} catch (Throwable ex) {
			Activator.getLogger(getClass()).warn("Could not clean up after the search index swap: " + fConfig.getDataPath(), ex);
		}
		Activator.getLogger(getClass()).info("Search index swap completed: " + fConfig.getDataPath());
	}

	/**
	 * The directory dance of a swap, idempotent so an interrupted run can be
	 * repeated at the next open: each step is an atomic same-volume rename,
	 * and a pair whose staged directory is gone has already been swapped.
	 */
	private void completeSwapMoves() throws IOException {
		swapDirectory(fConfig.getDocumentPath(), fConfig.getDocumentBackupPath(), fConfig.getRebuildPath().resolve("documents"));
		swapDirectory(fConfig.getSuggestionPath(), fConfig.getSuggestionBackupPath(), fConfig.getRebuildPath().resolve("suggestions"));
	}

	/**
	 * Opens the index again after its directories could not be moved, so that
	 * searches and updates go on; the rebuild has failed and can be run again.
	 * Each of the two directories is either still the old one or already the
	 * staged one. Both hold the current content, so either serves.
	 */
	private void reopenAfterFailedSwap(SearchIndexConfigurationImpl builtWith, Throwable cause) {
		try {
			boolean documentsSwapped = !Files.exists(fConfig.getRebuildPath().resolve("documents"));
			restoreBackup(fConfig.getDocumentPath(), fConfig.getDocumentBackupPath());
			restoreBackup(fConfig.getSuggestionPath(), fConfig.getSuggestionBackupPath());
			// Updates go to the live index from now on, so the staged one must
			// not be rolled forward at the next open.
			Files.deleteIfExists(fConfig.getSwapStatePath());
			if (documentsSwapped) {
				fConfig.adoptSettings(builtWith);
			}
			openCore();
		} catch (Throwable ex) {
			cause.addSuppressed(ex);
		}
	}

	/** Never leaves the index missing while a parked copy exists. */
	private void restoreBackup(Path live, Path backup) throws IOException {
		if (!Files.exists(live) && Files.exists(backup)) {
			move(backup, live);
		}
	}

	private static void move(Path source, Path target) throws IOException {
		for (int attempt = 1;; attempt++) {
			try {
				Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
				return;
			} catch (AccessDeniedException ex) {
				if (attempt >= MOVE_ATTEMPTS) {
					throw ex;
				}
				try {
					Thread.sleep(MOVE_RETRY_MILLIS);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					throw ex;
				}
			}
		}
	}

	private void swapDirectory(Path live, Path backup, Path staged) throws IOException {
		if (!Files.exists(staged)) {
			restoreBackup(live, backup);
			return;
		}
		if (Files.exists(live)) {
			IOs.deleteIfExists(backup);
			move(live, backup);
		}
		move(staged, live);
	}

	/**
	 * The read side of the swap lock. Query execution holds this for its whole
	 * run so a swap never closes an index out from under a running search.
	 */
	public Lock getQueryLock() {
		return fSwapLock.readLock();
	}

	SearchIndexConfigurationImpl getConfiguration() {
		return fConfig;
	}

	public Directory getDocumentIndexDirectory() {
		return fDocumentIndexDirectory;
	}

	public Directory getDocumentTaxonomyDirectory() {
		return fDocumentTaxonomyDirectory;
	}

	public Directory getSuggestionIndexDirectory() {
		return fSuggestionIndexDirectory;
	}

	public FacetsConfig getFacetsConfig() {
		return fFacetsConfig;
	}

	public DocumentReader getDocumentReader() throws IOException {
		Lock lock = fSwapLock.readLock();
		lock.lock();
		try {
			if (fCloseRequested) {
				throw new IOException("SearchIndex has been closed.");
			}
			return fDocumentReader;
		} finally {
			lock.unlock();
		}
	}

	public SuggestionReader getSuggestionReader() throws IOException {
		Lock lock = fSwapLock.readLock();
		lock.lock();
		try {
			if (fCloseRequested) {
				throw new IOException("SearchIndex has been closed.");
			}
			return fSuggestionReader;
		} finally {
			lock.unlock();
		}
	}

	public boolean setMultiValuedDimensions(String dimension, boolean multiValued) {
		synchronized (fMultiValuedLock) {
			boolean updated = false;
			if (multiValued) {
				if (!fMultiValuedDimensions.contains(dimension)) {
					fMultiValuedDimensions.add(dimension);
					fFacetsConfig.setMultiValued(dimension, multiValued);
					updated = true;
				}
			} else {
				if (fMultiValuedDimensions.contains(dimension)) {
					fMultiValuedDimensions.remove(dimension);
					fFacetsConfig.setMultiValued(dimension, multiValued);
					updated = true;
				}
			}

			if (updated) {
				fHasMultiValuedDimensionsChanges = true;
			}

			return updated;
		}
	}

	public void save() throws IOException {
		synchronized (fMultiValuedLock) {
			if (fHasMultiValuedDimensionsChanges) {
				Files.writeString(fConfig.getMultiValuedPath(), String.join("\n", fMultiValuedDimensions), StandardCharsets.UTF_8);
				fHasMultiValuedDimensionsChanges = false;
			}
		}
	}

	public boolean isCloseRequested() {
		return fCloseRequested;
	}

	@Override
	public void close() throws IOException {
		RebuildSessionImpl session = fRebuildSession;
		if (session != null) {
			try {
				session.close();
			} catch (Throwable ignore) {}
		}

		// Only the flag flip happens under the write lock (it fences a
		// concurrent swap and waits out in-flight queries). The actual closing
		// runs after the lock is released: DocumentReader's methods are
		// synchronized and may block on this lock's read side, so closing them
		// while holding the write side could deadlock against a lazy result
		// iteration.
		fSwapLock.writeLock().lock();
		try {
			if (fCloseRequested) {
				return;
			}
			fCloseRequested = true;
		} finally {
			fSwapLock.writeLock().unlock();
		}

		closeCoreQuietly();
	}

	@SuppressWarnings("unchecked")
	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		if (adapterType.equals(FieldTypeProvider.class)) {
			return (AdapterType) fFieldTypeProvider;
		}

		if (adapterType.equals(SearchIndexConfiguration.class) || adapterType.equals(SearchIndexConfigurationImpl.class)) {
			return (AdapterType) fConfig;
		}

		return null;
	}

}
