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

package org.mintjams.rt.jcr.internal.query;

import java.io.IOException;
import java.math.BigDecimal;
import java.security.Principal;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.jcr.AccessDeniedException;
import javax.jcr.ItemNotFoundException;
import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.RepositoryException;
import javax.jcr.Value;
import javax.jcr.query.QueryResult;
import javax.jcr.query.Row;
import javax.jcr.query.RowIterator;

import org.mintjams.jcr.security.EveryonePrincipal;
import org.mintjams.rt.jcr.internal.JcrNode;
import org.mintjams.rt.jcr.internal.JcrRepository;
import org.mintjams.rt.jcr.internal.JcrSession;
import org.mintjams.rt.jcr.internal.WorkspaceQuery;
import org.mintjams.searchindex.SearchIndex;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;
import org.mintjams.tools.collections.AdaptableMap;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.sql.Query;

public class JcrXPathQueryResult implements QueryResult, Adaptable {

	private final JcrXPathQuery fQuery;

	public JcrXPathQueryResult(JcrXPathQuery query) throws IOException {
		fQuery = query;
	}

	@Override
	public String[] getColumnNames() throws RepositoryException {
		return new String[0];
	}

	@Override
	public NodeIterator getNodes() throws RepositoryException {
		return new NodeIteratorImpl();
	}

	@Override
	public RowIterator getRows() throws RepositoryException {
		return new NodeIteratorImpl();
	}

	@Override
	public String[] getSelectorNames() throws RepositoryException {
		return new String[0];
	}

	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		return Adaptables.getAdapter(fQuery, adapterType);
	}

	private class NodeIteratorImpl implements NodeIterator, RowIterator {
		private int fOffset;
		/** {@link #fLimit} when the query asked for no limit: fetch until exhausted. */
		private static final int UNBOUNDED = -1;

		private int fLimit;
		private final List<Principal> fAuthorizables = new ArrayList<>();
		private long fPosition;
		private long fTotalHits = -1;
		private final List<SearchIndex.QueryResult.Row> fFetchList = new ArrayList<>();
		private Map<String, AdaptableMap<String, Object>> fFetchItems;
		private Node fNextNode;
		private SearchIndex.QueryResult.Row fNextRow;
		private Node fCurrentNode;
		private SearchIndex.QueryResult.Row fCurrentRow;
		private boolean fFetchMore = true;
		private int fFetchSize;
		private long fFetchRevision;

		private NodeIteratorImpl() {
			if (fQuery.getOffset() != -1) {
				fOffset = Math.toIntExact(fQuery.getOffset());
			}
			// A query that sets no limit returns everything it matches.
			//
			// This used to default to 100, which is not a limit anyone asked for and
			// not one anyone could see: the caller received a hundred rows and had
			// no way to tell "that is all of them" from "that is the first hundred".
			// Retention pruning fell an hour behind per store per run, a GDPR
			// erasure covered its first hundred nodes and reported success, and a
			// purge preview offered to delete exactly as many as it could count.
			// JSR-283 puts no such cap on QueryResult; callers that want one call
			// setLimit.
			fLimit = (fQuery.getLimit() != -1) ? Math.toIntExact(fQuery.getLimit()) : UNBOUNDED;
			JcrSession session = adaptTo(JcrSession.class);
			if (!session.isSystem() && !session.isService() && !session.isAdmin()) {
				fAuthorizables.add(new EveryonePrincipal());
				if (!session.isGuest()) {
					fAuthorizables.addAll(session.getGroups());
					fAuthorizables.addAll(session.getRoles());
				}
				// A guest too: entries can name the anonymous user.
				fAuthorizables.add(session.getUserPrincipal());
			}
			int cacheSize = adaptTo(JcrRepository.class).getConfiguration().getNodeCacheSize();
			// At least one: the fetch size now bounds what is asked of the index, so
			// a tiny node cache would otherwise turn every query into no results.
			fFetchSize = Math.max(1,
					BigDecimal.valueOf(cacheSize).multiply(BigDecimal.valueOf(0.5)).intValue());
			readNext();
		}

		@Override
		public long getPosition() {
			return fPosition;
		}

		@Override
		public long getSize() {
			// Exact match count, computed lazily on first call. The hit count
			// reported by the fetch's TopDocs is collected with a bounded
			// threshold and degrades to a lower-bound approximation on large
			// result sets, so callers that surface totals (GraphQL totalCount,
			// script Query.getTotal(), ...) would silently under-report. The
			// dedicated count query fetches no documents, so it stays cheap
			// regardless of how many documents match.
			if (fTotalHits == -1) {
				try {
					SearchIndex.Query indexQuery = adaptTo(SearchIndex.class).createQuery(fQuery.getStatement(), "jcr:xpath");
					if (!fAuthorizables.isEmpty()) {
						indexQuery.setAuthorizables(fAuthorizables.toArray(Principal[]::new));
					}
					fTotalHits = indexQuery.count();
				} catch (IOException ex) {
					// JCR RangeIterator contract: -1 when the size is unknown.
					return -1;
				}
			}
			return fTotalHits;
		}

		@Override
		public void skip(long skipNum) {
			if (skipNum < 0 || Integer.MAX_VALUE < skipNum) {
				throw new IllegalArgumentException("Invalid skip number: " + skipNum);
			}

			for (long i = 0; i < skipNum; i++) {
				if (!hasNext()) {
					break;
				}
				nextNode();
			}
		}

		@Override
		public boolean hasNext() {
			return (fNextNode != null);
		}

		@Override
		public Object next() {
			return nextNode();
		}

		@Override
		public Node nextNode() {
			fCurrentNode = null;
			fCurrentRow = null;
			if (!hasNext()) {
				throw new IllegalStateException("No more items.");
			}

			fCurrentNode = fNextNode;
			fCurrentRow = fNextRow;
			fPosition++;
			readNext();
			return fCurrentNode;
		}

		@Override
		public Row nextRow() {
			nextNode();
			return new RowImpl(fCurrentNode, fCurrentRow);
		}

		private void readNext() {
			fNextNode = null;
			fNextRow = null;
			while (fNextNode == null) {
				if (fFetchList.isEmpty() && fFetchMore) {
					fetch();
				}
				if (fFetchList.isEmpty()) {
					return;
				}

				try {
					SearchIndex.QueryResult.Row row = fFetchList.remove(0);
					AdaptableMap<String, Object> itemData = fFetchItems.remove(row.getIdentifier());
					if (itemData == null) {
						// The search index is eventually consistent and can still
						// list a node that no longer exists in the repository (e.g.
						// one just deleted). Skip the stale hit instead of NPE-ing
						// on it, matching how inaccessible rows are skipped below.
						continue;
					}
					adaptTo(WorkspaceQuery.class).cacheNode(itemData, fFetchRevision);
					AdaptableMap<String, Object> contentItemData = fFetchItems.remove(itemData.getString("item_id") + "/" + JcrNode.JCR_CONTENT_NAME);
					if (contentItemData != null) {
						adaptTo(WorkspaceQuery.class).cacheNode(contentItemData, fFetchRevision);
					}
					Node node = adaptTo(JcrSession.class).getNodeByIdentifier(itemData.getString("item_id"));
					fNextNode = node;
					fNextRow = row;
				} catch (AccessDeniedException ignore) {
				} catch (RepositoryException ex) {
					throw Cause.create(ex).wrap(IllegalStateException.class);
				}
			}
		}

		private void fetch() {
			fFetchMore = false;
			fFetchRevision = adaptTo(WorkspaceQuery.class).getNodeCacheRevision();
			List<String> identifiers = new ArrayList<>();
			try {
				// Ask the index for no more than this pass will consume. An unbounded
				// query is still fetched incrementally - it is unbounded in total,
				// not in how much is materialised at once.
				int fetchLimit = (fLimit == UNBOUNDED) ? fFetchSize : Math.min(fLimit, fFetchSize);
				SearchIndex.Query indexQuery = adaptTo(SearchIndex.class).createQuery(fQuery.getStatement(), "jcr:xpath")
						.setOffset(fOffset).setLimit(fetchLimit);
				if (!fAuthorizables.isEmpty()) {
					indexQuery.setAuthorizables(fAuthorizables.toArray(Principal[]::new));
				}
				SearchIndex.QueryResult result = indexQuery.execute();
				for (SearchIndex.QueryResult.Row row : result) {
					fFetchList.add(row);
					identifiers.add(row.getIdentifier());
					fOffset++;
					if (fLimit != UNBOUNDED) {
						fLimit--;
						if (fLimit <= 0) {
							break;
						}
					}
					if (fFetchList.size() >= fFetchSize) {
						fFetchMore = true;
						break;
					}
				}
			} catch (IOException ex) {
				throw Cause.create(ex).wrap(IllegalStateException.class);
			}

			fFetchItems = new HashMap<>();
			if (!identifiers.isEmpty()) {
				try (Query.Result result = adaptTo(WorkspaceQuery.class).items().collectNodesByIdentifier(identifiers.toArray(String[]::new))) {
					for (AdaptableMap<String, Object> itemData : result) {
						if (itemData.getString("item_name").equals(JcrNode.JCR_CONTENT_NAME)) {
							fFetchItems.put(itemData.getString("parent_item_id") + "/" + JcrNode.JCR_CONTENT_NAME, itemData);
						} else {
							fFetchItems.put(itemData.getString("item_id"), itemData);
						}
					}
				} catch (IOException | SQLException ex) {
					throw Cause.create(ex).wrap(IllegalStateException.class);
				}
			}
		}
	}

	private class RowImpl implements Row {
		private final Node fNode;
		private final SearchIndex.QueryResult.Row fRow;

		private RowImpl(Node node, SearchIndex.QueryResult.Row row) {
			fNode = node;
			fRow = row;
		}

		@Override
		public Node getNode() throws RepositoryException {
			return fNode;
		}

		@Override
		public Node getNode(String selectorName) throws RepositoryException {
			return null;
		}

		@Override
		public String getPath() throws RepositoryException {
			return getNode().getPath();
		}

		@Override
		public String getPath(String selectorName) throws RepositoryException {
			return null;
		}

		@Override
		public double getScore() throws RepositoryException {
			return fRow.getScore();
		}

		@Override
		public double getScore(String selectorName) throws RepositoryException {
			return 0;
		}

		@Override
		public Value getValue(String columnName) throws ItemNotFoundException, RepositoryException {
			return null;
		}

		@Override
		public Value[] getValues() throws RepositoryException {
			return new Value[0];
		}
	}

}
