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

package org.mintjams.rt.searchindex.internal.query;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.Lock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.facet.Facets;
import org.apache.lucene.facet.FacetsCollector;
import org.apache.lucene.facet.FacetsCollectorManager;
import org.apache.lucene.facet.range.DoubleRange;
import org.apache.lucene.facet.range.DoubleRangeFacetCounts;
import org.apache.lucene.facet.range.LongRange;
import org.apache.lucene.facet.range.LongRangeFacetCounts;
import org.apache.lucene.facet.range.Range;
import org.apache.lucene.facet.taxonomy.FastTaxonomyFacetCounts;
import org.apache.lucene.facet.taxonomy.TaxonomyReader;
import org.apache.lucene.index.IndexNotFoundException;
import org.apache.lucene.queryparser.flexible.core.QueryNodeException;
import org.apache.lucene.queryparser.flexible.standard.StandardQueryParser;
import org.apache.lucene.queryparser.flexible.standard.config.PointsConfig;
import org.apache.lucene.search.FieldDoc;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.Sort;
import org.apache.lucene.search.SortField;
import org.apache.lucene.search.SortedNumericSortField;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.TopFieldCollector;
import org.apache.lucene.search.TopFieldCollectorManager;
import org.mintjams.rt.searchindex.internal.Activator;
import org.mintjams.rt.searchindex.internal.SearchIndexImpl;
import org.mintjams.searchindex.SearchIndex;
import org.mintjams.searchindex.query.InvalidQuerySyntaxException;
import org.mintjams.searchindex.query.QueryStatements;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;
import org.mintjams.tools.collections.AdaptableList;
import org.mintjams.tools.collections.AdaptableMap;
import org.mintjams.tools.lang.Cause;
import org.mintjams.tools.lang.Strings;

public class JcrXPathQuery extends SearchIndexQuery {

	public static final String JCR_ROOT_PATH = "/jcr:root";
	private static final Map<String, String> JCR_FIELDS = AdaptableMap.<String, String>newBuilder()
			.put("jcr:identifier", "_identifier")
			.put("jcr:path", "_path")
			.put("jcr:name", "_name")
			.put("jcr:depth", "_depth")
			.put("jcr:mimeType", "_mimeType")
			.put("jcr:encoding", "_encoding")
			.put("jcr:primaryType", "jcr:primaryType")
			.put("jcr:contentLength", "_size")
			.put("jcr:created", "_created")
			.put("jcr:createdBy", "_createdBy")
			.put("jcr:lastModified", "_lastModified")
			.put("jcr:lastModifiedBy", "_lastModifiedBy")
			.put("jcr:score", "_score")
			.build();
	/**
	 * Resolves a field reference as written in a query statement to the name the
	 * field is actually indexed under.
	 *
	 * <p>The leading {@code @} of an XPath attribute reference is decoration
	 * only: {@code @jcr:created} and {@code jcr:created} mean the same field.
	 * A name listed in {@link #JCR_FIELDS} always resolves to the internal field
	 * that carries it ({@code _created}, {@code _size}, ...), because that is
	 * where the indexer puts it: the built-in properties are kept out of the
	 * generic property loop (see {@code JournalObserver}) and only ever reach the
	 * index through their internal field. Every other name, including a
	 * {@code jcr:} name with no built-in mapping such as {@code jcr:mixinTypes},
	 * is an ordinary property name and is used as written.
	 *
	 * <p>Every clause resolves through this one method, so the same reference
	 * means the same field in a predicate, in {@code order by} and in either
	 * facet syntax.
	 */
	private static String resolveFieldName(String field) {
		field = field.trim();
		if (field.startsWith("@")) {
			field = field.substring(1);
		}
		String resolved = JCR_FIELDS.get(field);
		return (resolved != null) ? resolved : field;
	}

	/**
	 * The point type each internal numeric field is indexed with (see
	 * {@code IndexableDocument}: they are all {@code LongPoint}s). For these
	 * fields the field decides the type, not the literal the statement happens
	 * to carry, so {@code @jcr:contentLength > 1024} builds a long range even
	 * though {@code 1024} parses as a decimal. Asking for a double range over a
	 * {@code LongPoint} field matches nothing at all.
	 */
	private static final Map<String, Class<? extends Number>> INTERNAL_POINT_TYPES = AdaptableMap.<String, Class<? extends Number>>newBuilder()
			.put("_depth", Long.class)
			.put("_size", Long.class)
			.put("_created", Long.class)
			.put("_lastModified", Long.class)
			.build();

	/**
	 * The point type a field of the given value domain is indexed with (see
	 * {@code IndexableDocument}): numeric property values are
	 * {@code DoublePoint}s, dates and booleans are {@code LongPoint}s and
	 * {@code IntPoint}s. A string field has no point field and gets no entry, so
	 * the parser builds an ordinary term query for it.
	 *
	 * <p>{@code BigDecimal} is what the {@link SearchIndex.FieldTypeProvider}
	 * reports for a declared numeric facet, {@code Number} is the fallback
	 * derived from the literal, and both name the same {@code DoublePoint}
	 * field.
	 */
	private static Class<? extends Number> toPointType(Class<?> fieldType) {
		if (fieldType.equals(Number.class) || fieldType.equals(BigDecimal.class)) {
			return Double.class;
		}
		if (fieldType.equals(java.util.Date.class)) {
			return Long.class;
		}
		if (fieldType.equals(Boolean.class)) {
			return Integer.class;
		}
		return null;
	}

	private static final Map<String, SortField.Type> SORT_TYPES = AdaptableMap.<String, SortField.Type>newBuilder()
			.put("_identifier", SortField.Type.STRING)
			.put("_path", SortField.Type.STRING)
			.put("_name", SortField.Type.STRING)
			.put("_depth", SortField.Type.LONG)
			.put("_mimeType", SortField.Type.STRING)
			.put("_encoding", SortField.Type.STRING)
			.put("jcr:primaryType", SortField.Type.STRING)
			.put("_size", SortField.Type.LONG)
			.put("_created", SortField.Type.LONG)
			.put("_createdBy", SortField.Type.STRING)
			.put("_lastModified", SortField.Type.LONG)
			.put("_lastModifiedBy", SortField.Type.STRING)
			.put("_score", SortField.Type.SCORE)
			.build();
	// The xs: type-cast functions accepted in query statements, grouped by the
	// value domain they map to. Both the literal parsing (Clause.toJavaValue)
	// and the order-by handling (OrderByClause) consult these arrays, so a type
	// added here is supported everywhere at once.
	// All numeric casts share one group: every numeric property is indexed as a
	// DoublePoint with double-encoded doc values (see IndexableDocument), so
	// xs:long and friends cannot get their own LONG-typed index representation
	// and are parsed/sorted through the same BigDecimal/DOUBLE path as
	// xs:decimal.
	private static final String[] XS_NUMERIC_FUNCTIONS = {
			"xs:decimal(", "xs:float(", "xs:double(", "xs:long(", "xs:int(", "xs:integer(" };
	// The integer-valued subset of XS_NUMERIC_FUNCTIONS; literals cast with
	// these must be whole numbers within the range of a Java long.
	private static final String[] XS_INTEGER_FUNCTIONS = { "xs:long(", "xs:int(", "xs:integer(" };
	private static final String[] XS_DATETIME_FUNCTIONS = { "xs:dateTime(", "xs:date(" };
	private static final String[] XS_BOOLEAN_FUNCTIONS = { "xs:boolean(" };
	private static final String[] XS_STRING_FUNCTIONS = { "xs:string(" };

	private static boolean startsWithAny(String value, String[]... prefixGroups) {
		for (String[] prefixes : prefixGroups) {
			for (String prefix : prefixes) {
				if (value.startsWith(prefix)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Returns the index of the quote that closes the literal opened at
	 * {@code chars[openIndex]}, or -1 when the statement ends first. A
	 * backslash takes the next character with it, so neither {@code \'} nor
	 * {@code \\} closes the literal.
	 */
	private static int closingQuoteIndex(char[] chars, int openIndex) {
		char quote = chars[openIndex];
		for (int i = openIndex + 1; i < chars.length; i++) {
			char c = chars[i];
			if (c == quote) {
				return i;
			}
			if (c == '\\') {
				i++;
			}
		}
		return -1;
	}

	/**
	 * Returns the text of a quoted literal, quotes included in {@code literal}.
	 * {@code \\} reads as one backslash and a backslash before the literal's own
	 * quote as that quote; any other backslash is an ordinary character, so
	 * {@code 'C:\temp'} reads as {@code C:\temp}.
	 */
	private static String unquote(String literal) {
		char quote = literal.charAt(0);
		StringBuilder buf = new StringBuilder(literal.length());
		int end = literal.length() - 1;
		for (int i = 1; i < end; i++) {
			char c = literal.charAt(i);
			if (c == '\\' && i + 1 < end) {
				char next = literal.charAt(i + 1);
				if (next == '\\' || next == quote) {
					buf.append(next);
					i++;
					continue;
				}
			}
			buf.append(c);
		}
		return buf.toString();
	}

	private final String fStatement;
	// One clause list per union branch (the statement split at top-level '|'),
	// in statement order. Path and constraint clauses restrict their own
	// branch; the trailing order by / facet accumulate / auto complete clauses
	// apply to the whole query and are only accepted after the last branch.
	private List<List<Clause>> fBranches;
	private String fCompiled;
	private final FullTextWords fFullTextWords = new FullTextWords();
	private OrderByClause fOrderByClause;
	private FacetAccumulateClause fFacetAccumulateClause;
	private AutoCompleteClause fAutoCompleteClause;

	public JcrXPathQuery(String statement, SearchIndexImpl searchIndex) {
		super(searchIndex);

		if (Strings.isEmpty(statement)) {
			throw new InvalidQuerySyntaxException("Query statement must not be null or empty.");
		}

		fStatement = statement.trim();
	}

	@Override
	public SearchIndex.QueryResult execute() throws IOException {
		long startTime = System.currentTimeMillis();
		SearchIndexQueryResult result = SearchIndexQueryResult.create(this);
		// Held for the whole run: a rebuild swap must not close this index's
		// readers under a running search.
		Lock lock = fSearchIndex.getQueryLock();
		lock.lock();
		try {
			IndexSearcher documentSearcher = fSearchIndex.getDocumentReader().getIndexSearcher();
			getCompiled(); // compile

			Query luceneQuery = withoutDenied(getDocumentQuery(), documentSearcher.getIndexReader());

			if (getLimit() > 0) {
				Sort luceneSort = getSort();
				FieldDoc after = null;
				if (getOffset() > 0) {
					int numForwards = getOffset();
					while (numForwards > 0) {
						int numHits = 200;
						if (numHits > numForwards) {
							numHits = numForwards;
						}

						TopFieldCollector collector = new TopFieldCollectorManager(luceneSort, numHits, after, 2000).newCollector();

						documentSearcher.search(luceneQuery, collector);
						ScoreDoc[] scoreDocs = collector.topDocs().scoreDocs;
						numForwards -= scoreDocs.length;
						after = (FieldDoc) scoreDocs[scoreDocs.length - 1];
						if (scoreDocs.length < numHits) {
							break;
						}
					}
				}

				int numHits = 100;
				if (numHits > getLimit()) {
					numHits = getLimit();
				}
				TopFieldCollector collector = new TopFieldCollectorManager(luceneSort, numHits, after, 2000).newCollector();
				documentSearcher.search(luceneQuery, collector);
				TopDocs topDocs = collector.topDocs();
				fillScores(luceneSort, topDocs);
				result.with(topDocs, documentSearcher);
			}

			List<FacetAccumulateClause.Facet> facetList = listFacets();
			if (!facetList.isEmpty()) {
				FacetsCollector collector = documentSearcher.search(luceneQuery, new FacetsCollectorManager());
				TaxonomyReader taxonomyReader = fSearchIndex.getDocumentReader().getDirectoryTaxonomyReader();
				List<FacetStatistics.Params> statsList = new ArrayList<>();
				Map<String, List<FacetStatistics.RangeBucket>> rangeBuckets = new HashMap<>();
				for (FacetAccumulateClause.Facet facet : facetList) {
					if (facet.isStats()) {
						statsList.add(facet.getStatsParams());
						continue;
					}

					if (!facet.isRange()) {
						FacetAccumulateClause.TopFacetParams params = facet.getTopFacetParams();
						Facets facets = new FastTaxonomyFacetCounts(taxonomyReader, fSearchIndex.getFacetsConfig(), collector);
						result.addFacetResult(withDimension(facets.getTopChildren(params.getLimit(), params.getFieldName()), facet.getDisplayName()));
						continue;
					}

					// A statistic grouped by this property buckets by these same
					// ranges (in the double/epoch-millisecond domain its doc
					// values decode to).
					List<FacetStatistics.RangeBucket> statsBuckets = new ArrayList<>();
					for (FacetAccumulateClause.RangeFacetParams params : facet.listRangeFacetParams()) {
						statsBuckets.add(new FacetStatistics.RangeBucket(params.getLabel(),
								((Number) params.getMinValue()).doubleValue(), params.isMinInclusive(),
								((Number) params.getMaxValue()).doubleValue(), params.isMaxInclusive()));
					}
					rangeBuckets.put(facet.getFieldName(), statsBuckets);

					List<Range> ranges = new ArrayList<>();
					for (FacetAccumulateClause.RangeFacetParams params : facet.listRangeFacetParams()) {
						if (params.getFieldType().equals(BigDecimal.class)) {
							ranges.add(new DoubleRange(params.getLabel(),
									((BigDecimal) params.getMinValue()).doubleValue(), params.isMinInclusive(),
									((BigDecimal) params.getMaxValue()).doubleValue(), params.isMaxInclusive()));
							continue;
						}

						if (params.getFieldType().equals(Long.class)) {
							ranges.add(new LongRange(params.getLabel(),
									((Long) params.getMinValue()).longValue(), params.isMinInclusive(),
									((Long) params.getMaxValue()).longValue(), params.isMaxInclusive()));
							continue;
						}
					}
					if (ranges.get(0).getClass().equals(DoubleRange.class)) {
						Facets facets = new DoubleRangeFacetCounts(facet.getFieldName(), collector, ranges.toArray(DoubleRange[]::new));
						result.addFacetResult(withDimension(facets.getAllChildren(facet.getFieldName()), facet.getDisplayName()));
					} else {
						Facets facets = new LongRangeFacetCounts(facet.getFieldName(), collector, ranges.toArray(LongRange[]::new));
						result.addFacetResult(withDimension(facets.getAllChildren(facet.getFieldName()), facet.getDisplayName()));
					}
				}

				if (!statsList.isEmpty()) {
					// All statistics share the facet collector's matching docs; a
					// single pass computes every expression at once.
					List<org.apache.lucene.facet.FacetResult> statsResults = FacetStatistics.compute(
							statsList, collector, taxonomyReader, fSearchIndex.getFacetsConfig(),
							Adaptables.getAdapter(fSearchIndex, SearchIndex.FieldTypeProvider.class),
							rangeBuckets);
					for (org.apache.lucene.facet.FacetResult statsResult : statsResults) {
						result.addFacetResult(statsResult);
					}
				}
			}

			if (hasAutoCompleteQuery()) {
				IndexSearcher suggestionSearcher = fSearchIndex.getSuggestionReader().getIndexSearcher();
				List<String> suggestions = new ArrayList<>();
				int numHits = 10;
				for (AutoComplete autoComplete = getAutoComplete(suggestions);
						suggestions.size() < autoComplete.getLimit();
						autoComplete = getAutoComplete(suggestions)) {
					Sort luceneSort = autoComplete.getSort();
					TopFieldCollector collector = new TopFieldCollectorManager(luceneSort, numHits, null, numHits).newCollector();

					suggestionSearcher.search(withoutDenied(autoComplete.getQuery(), suggestionSearcher.getIndexReader()), collector);
					ScoreDoc[] scoreDocs = collector.topDocs().scoreDocs;
					if (scoreDocs.length == 0) {
						break;
					}

					for (ScoreDoc socreDoc : scoreDocs) {
						Document doc = suggestionSearcher.storedFields().document(socreDoc.doc);
						String suggestion = doc.get("_suggestion");
						result.addSuggestion(suggestion);
						suggestions.add(suggestion);
						if (suggestions.size() >= autoComplete.getLimit()) {
							break;
						}
					}

					if (scoreDocs.length < numHits) {
						break;
					}
				}
			}

			Activator.getLogger(getClass()).debug("Execute jcr:xpath query (" + (System.currentTimeMillis() - startTime) + "ms): " + fStatement);
		} catch (IndexNotFoundException ignore) {
		} finally {
			lock.unlock();
		}
		return result;
	}

	@Override
	public long count() throws IOException {
		long startTime = System.currentTimeMillis();
		// Same swap read lock as execute(): see there.
		Lock lock = fSearchIndex.getQueryLock();
		lock.lock();
		try {
			IndexSearcher documentSearcher = fSearchIndex.getDocumentReader().getIndexSearcher();
			getCompiled(); // compile
			long count = documentSearcher.count(withoutDenied(getDocumentQuery(), documentSearcher.getIndexReader()));
			Activator.getLogger(getClass()).debug("Count jcr:xpath query (" + (System.currentTimeMillis() - startTime) + "ms): " + fStatement);
			return count;
		} catch (IndexNotFoundException ignore) {
			return 0;
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Gives each hit the score it was sorted by. A sorted search leaves
	 * {@link ScoreDoc#score} NaN and keeps the score only among the sort
	 * values. A query that is not ordered by jcr:score computes no scores, and
	 * its hits stay without one.
	 */
	private static void fillScores(Sort sort, TopDocs topDocs) {
		SortField[] sortFields = sort.getSort();
		for (int i = 0; i < sortFields.length; i++) {
			if (sortFields[i].getType() != SortField.Type.SCORE) {
				continue;
			}
			for (ScoreDoc scoreDoc : topDocs.scoreDocs) {
				scoreDoc.score = ((Number) ((FieldDoc) scoreDoc).fields[i]).floatValue();
			}
			return;
		}
	}

	private org.apache.lucene.search.Query getDocumentQuery() throws IOException {
		try {
			String compiled = getCompiled();
			if (fFullTextWords.nothingToSearch()) {
				return new MatchNoDocsQuery();
			}
			StandardQueryParser parser = new StandardQueryParser(fSearchIndex.getDocumentReader().getAnalyzer());
			parser.setPointsConfigMap(getPointsConfigMap());
			parser.setAllowLeadingWildcard(true);
			return parser.parse(compiled, "_identifier");
		} catch (QueryNodeException ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	private String getCompiled() {
		if (fCompiled == null) {
			if (fBranches == null) {
				fBranches = new ArrayList<>();
				List<String> branches = splitUnion(fStatement);
				for (int b = 0; b < branches.size(); b++) {
					List<Clause> clauses = new ArrayList<>();
					String branch = branches.get(b).trim();
					if (branch.isEmpty()) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					for (String stmt = branch; !Strings.isBlank(stmt);) {
						boolean matches = false;
						for (ClauseExtractor clause : ClauseExtractor.values()) {
							if (clause.match(stmt)) {
								matches = true;
								stmt = clause.extract(stmt, clauses, this);
								break;
							}
						}
						if (matches) {
							continue;
						}

						throw new InvalidQuerySyntaxException(fStatement);
					}

					if (b < branches.size() - 1) {
						// Trailing clauses belong to the query as a whole, so
						// "/a order by @x | /b" is rejected rather than silently
						// ordering only one branch.
						for (Clause e : clauses) {
							if (!(e instanceof PathClause || e instanceof ConstraintClause)) {
								throw new InvalidQuerySyntaxException(fStatement);
							}
						}
					}
					fBranches.add(clauses);
				}
			}

			List<String> branches = new ArrayList<>();
			for (List<Clause> clauses : fBranches) {
				StringBuilder buf = new StringBuilder();
				for (Clause e : clauses) {
					String q = e.compile();
					if (e instanceof OrderByClause) {
						fOrderByClause = (OrderByClause) e;
						continue;
					}
					if (e instanceof FacetAccumulateClause) {
						fFacetAccumulateClause = (FacetAccumulateClause) e;
						continue;
					}
					if (e instanceof AutoCompleteClause) {
						fAutoCompleteClause = (AutoCompleteClause) e;
						continue;
					}

					if (Strings.isEmpty(q)) {
						continue;
					}

					if (buf.length() > 0) {
						buf.append(" AND ");
					}
					buf.append(q);
				}
				branches.add(buf.toString());
			}

			StringBuilder stmt = new StringBuilder();
			stmt.append(getAuthorizablesStatement());
			String union = toUnion(branches);
			if (Strings.isNotEmpty(union)) {
				if (stmt.length() > 0) {
					stmt.append(" AND ");
				}
				stmt.append(union);
			}
			fCompiled = stmt.toString();
		}
		return fCompiled;
	}

	// Splits the statement at every '|' (the XPath union operator) that is not
	// escaped with a backslash or inside a quoted literal, a predicate, a
	// function call or a brace group.
	// A statement without a union comes back as its single branch, so this is
	// a no-op for every query written before the operator was supported.
	private List<String> splitUnion(String statement) {
		List<String> branches = new ArrayList<>();
		char[] chars = statement.toCharArray();
		int nest = 0;
		int beginIndex = 0;
		for (int i = 0; i < chars.length; i++) {
			char c = chars[i];

			if (c == '"' || c == '\'') {
				char quart = c;
				for (i++;; i++) {
					if (i >= chars.length) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					c = chars[i];
					if (c == quart) {
						break;
					}
					if (c == '\\') {
						i++;
						continue;
					}
				}
				continue;
			}

			if (c == '\\') {
				i++;
				continue;
			}

			if (c == '(' || c == '[' || c == '{') {
				nest++;
				continue;
			}
			if (c == ')' || c == ']' || c == '}') {
				if (nest > 0) {
					nest--;
				}
				continue;
			}

			if (c == '|' && nest == 0) {
				branches.add(statement.substring(beginIndex, i));
				beginIndex = i + 1;
			}
		}
		branches.add(statement.substring(beginIndex));
		return branches;
	}

	// Joins the compiled branches with OR. A branch that compiled to nothing
	// (e.g. an empty predicate) or to the match-all query places no restriction
	// on its part of the union, so the whole union matches everything. A single
	// branch is returned as it is, which keeps the compiled form of a query
	// without a union unchanged.
	private String toUnion(List<String> branches) {
		if (branches.size() == 1) {
			return branches.get(0);
		}

		StringBuilder buf = new StringBuilder();
		for (String q : branches) {
			if (Strings.isEmpty(q) || q.equals("*:*")) {
				return "*:*";
			}
			if (buf.length() > 0) {
				buf.append(" OR ");
			}
			buf.append("(").append(q).append(")");
		}
		return "(" + buf + ")";
	}

	private Map<String, PointsConfig> getPointsConfigMap() {
		Map<String, PointsConfig> map = new HashMap<>();
		for (List<Clause> clauses : fBranches) {
			for (Clause e : clauses) {
				if (e instanceof PathClause) {
					map.putAll(((PathClause) e).getPointsConfigMap());
					continue;
				}
				if (e instanceof ConstraintClause) {
					map.putAll(((ConstraintClause) e).getPointsConfigMap());
				}
			}
		}
		return map;
	}

	private Sort getSort() {
		if (fOrderByClause != null) {
			return fOrderByClause.getSort();
		}
		return new Sort(new SortField("_path", SortField.Type.STRING));
	}

	private List<FacetAccumulateClause.Facet> listFacets() {
		if (fFacetAccumulateClause != null) {
			return fFacetAccumulateClause.listFacets();
		}
		return new ArrayList<>();
	}

	/**
	 * Reports a facet under the name the statement wrote. Lucene labels the
	 * result with the field it was collected from, which for a built-in
	 * property is an internal field ({@code _mimeType} for {@code @jcr:mimeType});
	 * a reader asked for {@code jcr:mimeType} and finds it under that name.
	 */
	private static org.apache.lucene.facet.FacetResult withDimension(org.apache.lucene.facet.FacetResult facetResult, String dimension) {
		if (facetResult == null) {
			// Lucene answers null for a dimension no matching document carries,
			// and for one the index has never seen. The statement asked for the
			// dimension, so it is reported with no labels rather than left out:
			// a reader then tells "nothing counted" from "no such facet".
			return new org.apache.lucene.facet.FacetResult(dimension, new String[0], 0,
					new org.apache.lucene.facet.LabelAndValue[0], 0);
		}
		if (dimension == null || dimension.equals(facetResult.dim)) {
			return facetResult;
		}
		return new org.apache.lucene.facet.FacetResult(dimension, facetResult.path, facetResult.value,
				facetResult.labelValues, facetResult.childCount);
	}

	private boolean hasAutoCompleteQuery() {
		return (fAutoCompleteClause != null);
	}

	private AutoComplete getAutoComplete(List<String> excludes) throws IOException {
		StringBuilder stmt = new StringBuilder();
		stmt.append(getCompiled());

		for (String s : excludes) {
			if (stmt.length() > 0) {
				stmt.append(" AND ");
			}

			stmt.append("NOT(").append(QueryStatements.escape("_suggestion")).append(":").append(QueryStatements.escape(s)).append(")");
		}

		String[] s = fAutoCompleteClause.getText().split("\\s");
		for (int i = 0; i < s.length; i++) {
			if (stmt.length() > 0) {
				stmt.append(" AND ");
			}

			stmt.append(QueryStatements.escape("_completion")).append(":").append(QueryStatements.escape(s[i]));
			if (i == s.length - 1) {
				stmt.append("*");
			}
		}

		StandardQueryParser parser = new StandardQueryParser(fSearchIndex.getSuggestionReader().getAnalyzer());
		parser.setPointsConfigMap(getPointsConfigMap());
		parser.setAllowLeadingWildcard(true);
		try {
			return new AutoComplete().setQuery(parser.parse(stmt.toString(), "_suggestion"))
					.setLimit(fAutoCompleteClause.getLimit()).setSort(fAutoCompleteClause.getSort());
		} catch (QueryNodeException ex) {
			throw Cause.create(ex).wrap(IOException.class);
		}
	}

	@SuppressWarnings("unchecked")
	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		if (adapterType.equals(FullTextWords.class)) {
			return (AdapterType) fFullTextWords;
		}
		if (adapterType.equals(Analyzer.class)) {
			// The analyzer the statement is parsed with (getDocumentQuery).
			if (fSearchIndex == null) {
				return null;
			}
			try {
				return (AdapterType) fSearchIndex.getDocumentReader().getAnalyzer();
			} catch (IOException ex) {
				throw new UncheckedIOException(ex);
			}
		}
		return Adaptables.getAdapter(fSearchIndex, adapterType);
	}

	/**
	 * Whether the statement's full-text searches have a word to search for. A
	 * search text the analyzer makes nothing of (stop words, punctuation) is
	 * left out of the clause around it, so 規則 and a separate search for
	 * について find what 規則 finds; but when every full-text search of the
	 * statement is left out, the statement finds nothing rather than
	 * everything under its path.
	 */
	static final class FullTextWords {
		private boolean fAsked;
		private boolean fFound;

		void add(boolean searchable) {
			fAsked = true;
			fFound |= searchable;
		}

		boolean nothingToSearch() {
			return fAsked && !fFound;
		}
	}

	private enum ClauseExtractor {
		PATH("/") {
			@Override
			protected String extract(String stmt, List<Clause> clauses, Adaptable adaptable) {
				char[] chars = stmt.toCharArray();
				int endIndex = -1;
				for (int i = 0; i < chars.length; i++) {
					char c = chars[i];

					if (c == '"' || c == '\'') {
						i = closingQuoteIndex(chars, i);
						if (i == -1) {
							throw new InvalidQuerySyntaxException(stmt);
						}
						continue;
					}

					if (c == '\\') {
						i++;
						continue;
					}

					if (isNextClause(stmt.substring(i))) {
						endIndex = i;
						break;
					}
				}

				if (endIndex == -1) {
					clauses.add(new PathClause(stmt.substring(0).trim(), adaptable));
					return "";
				}

				clauses.add(new PathClause(stmt.substring(0, endIndex).trim(), adaptable));
				return stmt.substring(endIndex).trim();
			}
		},
		CONSTRAINT("[") {
			@Override
			protected String extract(String stmt, List<Clause> clauses, Adaptable adaptable) {
				char[] chars = stmt.toCharArray();
				int endIndex = -1;
				for (int i = 0; i < chars.length; i++) {
					char c = chars[i];

					if (c == '"' || c == '\'') {
						i = closingQuoteIndex(chars, i);
						if (i == -1) {
							throw new InvalidQuerySyntaxException(stmt);
						}
						continue;
					}

					if (c == ']') {
						endIndex = i + 1;
						break;
					}
				}

				if (endIndex == -1) {
					clauses.add(new ConstraintClause(stmt.substring(0).trim(), adaptable));
					return "";
				}

				clauses.add(new ConstraintClause(stmt.substring(0, endIndex).trim(), adaptable));
				return stmt.substring(endIndex).trim();
			}
		},
		ORDER_BY("order by") {
			@Override
			protected boolean match(String stmt) {
				if (Strings.isEmpty(stmt)) {
					return false;
				}
				return stmt.toLowerCase().startsWith(fClause) && (" \t\r\n".indexOf(stmt.charAt(fClause.length())) != -1);
			}

			@Override
			protected String extract(String stmt, List<Clause> clauses, Adaptable adaptable) {
				char[] chars = stmt.toCharArray();
				int endIndex = -1;
				for (int i = 0; i < chars.length; i++) {
					char c = chars[i];

					if (c == '"' || c == '\'') {
						i = closingQuoteIndex(chars, i);
						if (i == -1) {
							throw new InvalidQuerySyntaxException(stmt);
						}
						continue;
					}

					if (String.valueOf(c).trim().isEmpty() && isNextClause(stmt.substring(i + 1))) {
						endIndex = i + 1;
						break;
					}
				}

				if (endIndex == -1) {
					clauses.add(new OrderByClause(stmt.substring(0).trim(), adaptable));
					return "";
				}

				clauses.add(new OrderByClause(stmt.substring(0, endIndex).trim(), adaptable));
				return stmt.substring(endIndex).trim();
			}
		},
		FACET_ACCUMULATE("facet accumulate") {
			@Override
			protected boolean match(String stmt) {
				if (Strings.isEmpty(stmt)) {
					return false;
				}
				return stmt.toLowerCase().startsWith(fClause) && (" \t\r\n".indexOf(stmt.charAt(fClause.length())) != -1);
			}

			@Override
			protected String extract(String stmt, List<Clause> clauses, Adaptable adaptable) {
				char[] chars = stmt.toCharArray();
				int endIndex = -1;
				for (int i = 0; i < chars.length; i++) {
					char c = chars[i];

					if (c == '"' || c == '\'') {
						i = closingQuoteIndex(chars, i);
						if (i == -1) {
							throw new InvalidQuerySyntaxException(stmt);
						}
						continue;
					}

					if (String.valueOf(c).trim().isEmpty() && isNextClause(stmt.substring(i + 1))) {
						endIndex = i + 1;
						break;
					}
				}

				if (endIndex == -1) {
					clauses.add(new FacetAccumulateClause(stmt.substring(0).trim(), adaptable));
					return "";
				}

				clauses.add(new FacetAccumulateClause(stmt.substring(0, endIndex).trim(), adaptable));
				return stmt.substring(endIndex).trim();
			}
		},
		AUTO_COMPLETE("auto complete") {
			@Override
			protected boolean match(String stmt) {
				if (Strings.isEmpty(stmt)) {
					return false;
				}
				return stmt.toLowerCase().startsWith(fClause) && (" \t\r\n".indexOf(stmt.charAt(fClause.length())) != -1);
			}

			@Override
			protected String extract(String stmt, List<Clause> clauses, Adaptable adaptable) {
				char[] chars = stmt.toCharArray();
				int endIndex = -1;
				for (int i = 0; i < chars.length; i++) {
					char c = chars[i];

					if (c == '"' || c == '\'') {
						i = closingQuoteIndex(chars, i);
						if (i == -1) {
							throw new InvalidQuerySyntaxException(stmt);
						}
						continue;
					}

					if (String.valueOf(c).trim().isEmpty() && isNextClause(stmt.substring(i + 1))) {
						endIndex = i + 1;
						break;
					}
				}

				if (endIndex == -1) {
					clauses.add(new AutoCompleteClause(stmt.substring(0).trim(), adaptable));
					return "";
				}

				clauses.add(new AutoCompleteClause(stmt.substring(0, endIndex).trim(), adaptable));
				return stmt.substring(endIndex).trim();
			}
		};

		protected final String fClause;

		private ClauseExtractor(String clause) {
			fClause = clause;
		}

		protected String getClause() {
			return fClause;
		}

		protected boolean match(String stmt) {
			if (Strings.isEmpty(stmt)) {
				return false;
			}
			if (stmt.length() < fClause.length()) {
				return false;
			}
			return stmt.substring(0, fClause.length()).equalsIgnoreCase(fClause);
		}

		protected boolean isNextClause(String stmt) {
			for (ClauseExtractor clause : ClauseExtractor.values()) {
				if (clause.compareTo(this) <= 0) {
					continue;
				}
				if (clause.match(stmt)) {
					return true;
				}
			}
			return false;
		}

		protected abstract String extract(String stmt, List<Clause> clauses, Adaptable adaptable);
	}

	private static abstract class Clause {
		protected final String fStatement;
		protected final Adaptable fAdaptable;

		protected Clause(String statement, Adaptable adaptable) {
			fStatement = statement.trim();
			fAdaptable = adaptable;
		}

		protected abstract String compile();

		protected String escape(String value, String... excludes) {
			return QueryStatements.escape(value, excludes);
		}

		protected String getFieldName(String field) {
			return resolveFieldName(field);
		}

		protected List<String> parseArguments(String argsString) {
			List<String> args = new ArrayList<>();
			StringBuilder argString = new StringBuilder();
			char[] a = argsString.toCharArray();
			int nest = 0;
			for (int i = 0; i < a.length; i++) {
				char c = a[i];

				if (c == '"' || c == '\'') {
					argString.append(c);
					char quart = c;
					for (i++;; i++) {
						if (i >= a.length) {
							throw new InvalidQuerySyntaxException(fStatement);
						}

						c = a[i];

						if (c == '\\') {
							if ((i + 1) >= a.length) {
								throw new InvalidQuerySyntaxException(fStatement);
							}

							argString.append(c).append(a[++i]);
							continue;
						}

						argString.append(c);
						if (c == quart) {
							break;
						}
					}
					continue;
				}

				// Track parenthesis depth so that a comma inside a nested call,
				// e.g. top(sum(@price, @category), 10), does not split the outer
				// argument list.
				if (c == '(') {
					nest++;
				} else if (c == ')') {
					nest--;
				}

				if (c == ',' && nest == 0) {
					args.add(argString.toString().trim());
					argString = new StringBuilder();
					continue;
				}

				argString.append(c);
			}
			if (argString.length() > 0) {
				args.add(argString.toString().trim());
			}
			return args;
		}

		// Extracts the quoted literal from an xs: cast such as
		// xs:decimal('123'), validating the surrounding syntax.
		private String toFunctionArgument(String value) {
			if (!value.endsWith(")")) {
				throw new InvalidQuerySyntaxException(fStatement);
			}

			value = value.substring(value.indexOf("(") + 1, value.length() - 1).trim();

			if (isQuotedLiteral(value)) {
				return unquote(value);
			}
			throw new InvalidQuerySyntaxException(fStatement);
		}

		// True when the whole value is one quoted literal: it opens with a quote
		// and the quote that closes it is its last character.
		private boolean isQuotedLiteral(String value) {
			if (!value.startsWith("\"") && !value.startsWith("'")) {
				return false;
			}
			return closingQuoteIndex(value.toCharArray(), 0) == value.length() - 1;
		}

		protected Object toJavaValue(String value) {
			if (startsWithAny(value, XS_NUMERIC_FUNCTIONS)) {
				boolean integral = startsWithAny(value, XS_INTEGER_FUNCTIONS);
				String argument = toFunctionArgument(value);

				BigDecimal decimalValue;
				try {
					decimalValue = AdaptableList.<Object>newBuilder().add(argument).build().adapt(0, BigDecimal.class).getValue();
				} catch (Throwable ex) {
					throw Cause.create(ex).wrap(InvalidQuerySyntaxException.class);
				}

				if (integral) {
					try {
						decimalValue.longValueExact();
					} catch (ArithmeticException ex) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
				}

				return decimalValue;
			}

			if (startsWithAny(value, XS_DATETIME_FUNCTIONS)) {
				String argument = toFunctionArgument(value);

				java.util.Date dateValue;
				try {
					dateValue = AdaptableList.<Object>newBuilder().add(argument).build().adapt(0, java.util.Date.class).getValue();
				} catch (Throwable ex) {
					throw Cause.create(ex).wrap(InvalidQuerySyntaxException.class);
				}

				return dateValue;
			}

			if (startsWithAny(value, XS_BOOLEAN_FUNCTIONS)) {
				String argument = toFunctionArgument(value).trim();
				if (argument.equals("true") || argument.equals("1")) {
					return Boolean.TRUE;
				} else if (argument.equals("false") || argument.equals("0")) {
					return Boolean.FALSE;
				}

				throw new InvalidQuerySyntaxException(fStatement);
			}

			if (startsWithAny(value, XS_STRING_FUNCTIONS)) {
				return toFunctionArgument(value);
			}

			if (value.matches("^true(.*)$")) {
				return Boolean.TRUE;
			}

			if (value.matches("^false(.*)$")) {
				return Boolean.FALSE;
			}

			if (value.startsWith("\"") || value.startsWith("'")) {
				if (isQuotedLiteral(value)) {
					return unquote(value);
				}
				throw new InvalidQuerySyntaxException(fStatement);
			}

			if (value.matches("^.+\\(.*\\)$")) {
				throw new InvalidQuerySyntaxException(fStatement);
			}

			try {
				return new BigDecimal(value);
			} catch (Throwable ignore) {}

			throw new InvalidQuerySyntaxException(fStatement);
		}

		@Override
		public String toString() {
			return fStatement;
		}
	}

	private static class PathClause extends Clause {
		// Upper bound on the number of paths one clause may expand to; brace
		// groups multiply (each group's alternatives times every other group's),
		// so an unbounded expansion could be used to blow up the query.
		private static final int BRACE_EXPANSION_LIMIT = 256;

		private final Map<String, PointsConfig> fPointsConfigMap = new HashMap<>();

		protected PathClause(String statement, Adaptable adaptable) {
			super(statement, adaptable);
		}

		@Override
		protected String compile() {
			List<String> statements = expandBraces(fStatement);
			if (statements.size() == 1) {
				return compilePath(statements.get(0));
			}

			StringBuilder buf = new StringBuilder();
			for (String statement : statements) {
				String q = compilePath(statement);
				if (q.equals("*:*")) {
					// One alternative matches everything, so the whole clause does.
					return q;
				}
				if (buf.length() > 0) {
					buf.append(" OR ");
				}
				buf.append(q);
			}
			return "(" + buf + ")";
		}

		// Expands shell-style brace alternatives, e.g.
		// /dir1/{dir3,dir4}/dir6 -> /dir1/dir3/dir6, /dir1/dir4/dir6.
		// Bash semantics: a group needs a matching '}' and at least one
		// top-level comma; anything else (unmatched or comma-less braces) is
		// left as literal text. Groups may nest, and multiple groups produce
		// the cross product of their alternatives.
		private List<String> expandBraces(String statement) {
			List<String> results = new ArrayList<>();
			expandBraces(statement, results);
			return results;
		}

		private void expandBraces(String statement, List<String> results) {
			char[] chars = statement.toCharArray();
			for (int i = 0; i < chars.length; i++) {
				char c = chars[i];

				if (c == '"' || c == '\'') {
					char quart = c;
					for (i++; i < chars.length; i++) {
						c = chars[i];
						if (c == quart) {
							break;
						}
						if (c == '\\') {
							i++;
							continue;
						}
					}
					continue;
				}

				if (c == '\\') {
					i++;
					continue;
				}

				if (c != '{') {
					continue;
				}

				int nest = 0;
				int endIndex = -1;
				List<Integer> commaIndexes = new ArrayList<>();
				for (int j = i; j < chars.length; j++) {
					char cj = chars[j];

					if (cj == '"' || cj == '\'') {
						char quart = cj;
						for (j++; j < chars.length; j++) {
							cj = chars[j];
							if (cj == quart) {
								break;
							}
							if (cj == '\\') {
								j++;
								continue;
							}
						}
						continue;
					}

					if (cj == '\\') {
						j++;
						continue;
					}

					if (cj == '{') {
						nest++;
						continue;
					}
					if (cj == '}') {
						nest--;
						if (nest == 0) {
							endIndex = j;
							break;
						}
						continue;
					}
					if (cj == ',' && nest == 1) {
						commaIndexes.add(j);
					}
				}

				if (endIndex == -1 || commaIndexes.isEmpty()) {
					continue;
				}

				String prefix = statement.substring(0, i);
				String suffix = statement.substring(endIndex + 1);
				int beginIndex = i + 1;
				for (int commaIndex : commaIndexes) {
					expandBraces(prefix + statement.substring(beginIndex, commaIndex) + suffix, results);
					beginIndex = commaIndex + 1;
				}
				expandBraces(prefix + statement.substring(beginIndex, endIndex) + suffix, results);
				return;
			}

			if (results.size() >= BRACE_EXPANSION_LIMIT) {
				throw new InvalidQuerySyntaxException(fStatement);
			}
			results.add(statement);
		}

		private String compilePath(String statement) {
			String query = statement;
			String filename = null;
			String nodeType = null;
			int depth = -1;

			if (query.startsWith(JCR_ROOT_PATH + "/")) {
				query = query.substring(JCR_ROOT_PATH.length());
			}

			if (query.indexOf("///") != -1) {
				throw new InvalidQuerySyntaxException(fStatement);
			}
			for (int i = query.indexOf("//*/"); i != -1; i = query.indexOf("//*/")) {
				query = query.substring(0, i) + "//" + query.substring(i + 4);
			}
			for (int i = query.indexOf("/*//"); i != -1; i = query.indexOf("/*//")) {
				query = query.substring(0, i) + "//" + query.substring(i + 4);
			}
			for (int i = query.indexOf("///"); i != -1; i = query.indexOf("///")) {
				query = query.substring(0, i) + "//" + query.substring(i + 3);
			}
			if (query.endsWith("///*")) {
				query = query.substring(0, query.length() - 2) + "*";
			}

			Matcher regex = Pattern.compile("\\/element\\(.+\\)$").matcher(query);
			if (regex.find()) {
				String s = regex.group();
				s = s.substring(s.indexOf("(") + 1, s.indexOf(")"));
				if (s.trim().equals("*")) {
					query = regex.replaceFirst("/*");
				} else if (s.indexOf(",") == -1) {
					if (query.indexOf("//element(") != -1) {
						query = regex.replaceFirst("/*");
						filename = s.trim();
					} else {
						query = regex.replaceFirst("/" + s.trim());
					}
				} else {
					String[] args = s.split(",");
					if (query.indexOf("//element(") != -1) {
						query = regex.replaceFirst("/*");
						filename = args[0].trim();
					} else {
						query = regex.replaceFirst("/" + args[0].trim());
					}
					nodeType = args[1].trim();
				}
			}

			if (query.endsWith("/**")) {
				query = query.substring(0, query.length() - 1);
			}

			if (query.indexOf("/*/") != -1 || (query.endsWith("/*") && !query.endsWith("//*"))) {
				if (filename == null) {
					depth = query.split("\\/").length - 1;
				}
			}

			StringBuilder buf = new StringBuilder();
			if (Strings.isNotEmpty(query) && !query.equals("/*") && !query.equals("//*")) {
				if (query.startsWith("//")) {
					query = "*" + query.substring(1);
				}

				if (query.indexOf("//") != -1 && !query.endsWith("//*")) {
					String[] paths = query.split("\\/\\/");
					if (paths.length != 2) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					if (paths[1].indexOf("/") == -1) {
						paths[0] = "_path:" + toLucenePath(paths[0] + "/*");
						paths[1] = "_name:" + escapeName(paths[1]);
						buf.append("(").append(paths[0]).append(" AND ").append(paths[1]).append(")");
					} else {
						String path0 = paths[0] + "/" + paths[1];
						String path1 = paths[0] + "/*/" + paths[1];
						paths[0] = "_path:" + toLucenePath(path0);
						paths[1] = "_path:" + toLucenePath(path1);
						buf.append("(").append(paths[0]).append(" OR ").append(paths[1]).append(")");
					}
				} else {
					buf.append("_path:").append(toLucenePath(query));
				}
			}
			if (Strings.isNotEmpty(filename) && !filename.equals("*")) {
				if (buf.length() > 0) {
					buf.append(" AND ");
				}
				buf.append("_name:").append(escapeName(filename));
			}
			if (Strings.isNotEmpty(nodeType)) {
				if (buf.length() > 0) {
					buf.append(" AND ");
				}
				buf.append("(");
				buf.append(escape("jcr:primaryType")).append(":").append(escape(nodeType));
				buf.append(" OR ");
				buf.append(escape("jcr:mixinTypes")).append(":").append(escape(nodeType));
				buf.append(")");
			}
			if (depth != -1) {
				if (buf.length() > 0) {
					buf.append(" AND ");
				}
				buf.append("_depth").append(":").append("" + depth);
				fPointsConfigMap.put("_depth", new PointsConfig(new DecimalFormat(), Long.class));
			}
			if (buf.length() > 0) {
				buf.insert(0, "(");
				buf.append(")");
			}

			String stmt = buf.toString();
			if (Strings.isEmpty(stmt)) {
				stmt = "*:*";
			}
			return stmt;
		}

		private String toLucenePath(String path) {
			StringBuilder buf = new StringBuilder();
			String[] pathNames = path.split("\\/");
			for (int i = 0; i < pathNames.length; i++) {
				String e = pathNames[i];
				if (Strings.isEmpty(e)) {
					continue;
				}

				if (e.equals("*")) {
					if (i > 0) {
						buf.append("\\/");
					}
					buf.append("*");
					continue;
				}

				buf.append("\\/").append(escapeName(e));
			}
			return buf.toString();
		}

		// A backslash in a path step escapes the next character, e.g. \{ or \,
		// keeps it out of brace expansion. The backslash itself is not part of
		// the name, so it is dropped before the name is escaped for Lucene.
		private String escapeName(String name) {
			if (name.indexOf('\\') == -1) {
				return escape(name);
			}

			StringBuilder buf = new StringBuilder();
			char[] chars = name.toCharArray();
			for (int i = 0; i < chars.length; i++) {
				char c = chars[i];
				if (c == '\\' && (i + 1) < chars.length) {
					c = chars[++i];
				}
				buf.append(c);
			}
			return escape(buf.toString());
		}

		protected Map<String, PointsConfig> getPointsConfigMap() {
			return fPointsConfigMap;
		}
	}

	private static class ConstraintClause extends Clause {
		private Map<String, PointsConfig> fPointsConfigMap = new HashMap<>();

		protected ConstraintClause(String statement, Adaptable adaptable) {
			super(statement, adaptable);
		}

		@Override
		protected String compile() {
			Condition cnd = new Condition(fStatement.substring(1, fStatement.length() - 1).trim(), fAdaptable);
			String stmt = cnd.compile();
			if (Strings.isEmpty(stmt)) {
				return null;
			}
			// The predicate is ANDed with the path clause (and with the other
			// union branches' text), and the Lucene query parser applies no
			// precedence between AND and OR: "path AND a OR b" makes a required
			// and b optional. Wrapping keeps a top-level "or" inside the
			// predicate, e.g. [@a='x' or @b='y'], scoped to the predicate.
			return "(" + stmt + ")";
		}

		protected Map<String, PointsConfig> getPointsConfigMap() {
			return fPointsConfigMap;
		}

		private class Condition extends Clause {
			protected Condition(String statement, Adaptable adaptable) {
				super(statement, adaptable);
			}

			@Override
			protected String compile() {
				StringBuilder buf = new StringBuilder();
				for (String stmt = fStatement; !Strings.isBlank(stmt);) {
					if (stmt.startsWith("(")) {
						int nest = 0;
						char[] chars = stmt.toCharArray();
						int endIndex = -1;
						for (int i = 0; i < chars.length; i++) {
							char c = chars[i];

							if (c == '"' || c == '\'') {
								i = closingQuoteIndex(chars, i);
								if (i == -1) {
									throw new InvalidQuerySyntaxException(fStatement);
								}
								continue;
							}

							if (c == '(') {
								nest++;
								continue;
							}

							if (c == ')') {
								if (nest > 0) {
									nest--;
								}
								if (nest == 0) {
									endIndex = i + 1;
									break;
								}
								continue;
							}
						}

						if (endIndex == -1) {
							throw new InvalidQuerySyntaxException(fStatement);
						}

						buf.append("(").append(new Condition(stmt.substring(1, endIndex - 1).trim(), fAdaptable).compile()).append(")");
						stmt = stmt.substring(endIndex).trim();
						continue;
					}

					if (stmt.length() > 4 && stmt.substring(0, 3).equalsIgnoreCase("and")
							&& (" \t\r\n(".indexOf(stmt.charAt(3)) != -1)) {
						buf.append(" AND ");
						stmt = stmt.substring(3).trim();
						continue;
					}

					if (stmt.length() > 3 && stmt.substring(0, 2).equalsIgnoreCase("or")
							&& (" \t\r\n(".indexOf(stmt.charAt(2)) != -1)) {
						buf.append(" OR ");
						stmt = stmt.substring(2).trim();
						continue;
					}

					if (stmt.length() > 4 && stmt.substring(0, 4).equalsIgnoreCase("not(")) {
						int nest = 0;
						char[] chars = stmt.toCharArray();
						int endIndex = -1;
						for (int i = 3; i < chars.length; i++) {
							char c = chars[i];

							if (c == '"' || c == '\'') {
								i = closingQuoteIndex(chars, i);
								if (i == -1) {
									throw new InvalidQuerySyntaxException(fStatement);
								}
								continue;
							}

							if (c == '(') {
								nest++;
								continue;
							}

							if (c == ')') {
								if (nest > 0) {
									nest--;
								}
								if (nest == 0) {
									endIndex = i + 1;
									break;
								}
								continue;
							}
						}

						if (endIndex == -1) {
							throw new InvalidQuerySyntaxException(fStatement);
						}

						// A Lucene boolean clause made of prohibitions alone matches
						// nothing: "NOT(a) AND NOT(b)" as a group, or a predicate that
						// is only "not(...)", finds no document at all. Anchoring the
						// negation on every document ("*:* AND NOT(...)") gives the
						// group a positive clause, so a predicate such as
						// [not(jcr:like(@jcr:mimeType, 'image/%'))] means what it says.
						buf.append("(*:* AND NOT(").append(new Condition(stmt.substring(4, endIndex - 1).trim(), fAdaptable).compile()).append("))");
						stmt = stmt.substring(endIndex).trim();
						continue;
					}

					{
						char[] chars = stmt.toCharArray();
						int endIndex = -1;
						for (int i = 0; i < chars.length; i++) {
							char c = chars[i];

							if (c == '"' || c == '\'') {
								i = closingQuoteIndex(chars, i);
								if (i == -1) {
									throw new InvalidQuerySyntaxException(fStatement);
								}
								continue;
							}

							if (i < chars.length - 5 && (" \t\r\n)".indexOf(stmt.charAt(i)) != -1)
									&& stmt.substring(i + 1, i + 4).equalsIgnoreCase("and")
									&& (" \t\r\n(".indexOf(stmt.charAt(i + 4)) != -1)) {
								endIndex = i + 1;
								break;
							}
							if (i < chars.length - 4 && (" \t\r\n)".indexOf(stmt.charAt(i)) != -1)
									&& stmt.substring(i + 1, i + 3).equalsIgnoreCase("or")
									&& (" \t\r\n(".indexOf(stmt.charAt(i + 3)) != -1)) {
								endIndex = i + 1;
								break;
							}
						}

						String cnd;
						if (endIndex == -1) {
							cnd = stmt.trim();
							stmt = "";
						} else {
							cnd = stmt.substring(0, endIndex).trim();
							stmt = stmt.substring(endIndex).trim();
						}

						int opIndex = -1;
						String operator = null;
						chars = cnd.toCharArray();
						for (int i = 0; i < chars.length; i++) {
							char c = chars[i];

							if (c == '"' || c == '\'') {
								i = closingQuoteIndex(chars, i);
								if (i == -1) {
									throw new InvalidQuerySyntaxException(fStatement);
								}
								continue;
							}

							for (String op : new String[] { "<=", ">=", "<", ">", "!=", "=", "like ", "in " }) {
								if (i < chars.length - op.length() && cnd.substring(i, i + op.length()).equalsIgnoreCase(op)) {
									opIndex = i;
									operator = op.toLowerCase().trim();
									break;
								}
							}
							if (opIndex != -1) {
								break;
							}
						}

						if (opIndex != -1) {
							String left = cnd.substring(0, opIndex).trim();
							String right = cnd.substring(opIndex + operator.length()).trim();
							String name, value;
							if (left.startsWith("@") || left.startsWith("jcr:")) {
								name = getFieldName(left);
								value = right;
							} else if (right.startsWith("@") || right.startsWith("jcr:")) {
								if (operator.equals("like")) {
									throw new InvalidQuerySyntaxException(fStatement);
								}

								name = getFieldName(right);
								switch (operator) {
								case "<":
									operator = ">";
									break;
								case "<=":
									operator = ">=";
									break;
								case ">=":
									operator = "<=";
									break;
								case ">":
									operator = "<";
									break;
								}
								value = left;
							} else {
								throw new InvalidQuerySyntaxException(fStatement);
							}

							Object javaValue;
							List<Object> values = null;
							if (operator.equals("in")) {
								if (!value.startsWith("(") || !value.endsWith(")")) {
									throw new InvalidQuerySyntaxException(fStatement);
								}

								values = new ArrayList<>();
								StringBuilder valueString = new StringBuilder();
								char[] a = value.toCharArray();
								for (int i = 0; i < a.length; i++) {
									char c = a[i];

									if (c == '"' || c == '\'') {
										int closeIndex = closingQuoteIndex(a, i);
										if (closeIndex == -1) {
											throw new InvalidQuerySyntaxException(fStatement);
										}
										valueString.append(a, i, closeIndex - i + 1);
										i = closeIndex;
										continue;
									}

									if (c == ',' || c == ')') {
										values.add(toJavaValue(valueString.toString().trim()));
										valueString = new StringBuilder();
										continue;
									}
								}
								if (values.isEmpty()) {
									throw new InvalidQuerySyntaxException(fStatement);
								}

								javaValue = null;
								for (Object o : values) {
									if (o instanceof String) {
										javaValue = o;
										break;
									}
									if (o instanceof BigDecimal) {
										javaValue = o;
										continue;
									}
									if (o instanceof java.util.Date) {
										if (javaValue == null || !(javaValue instanceof BigDecimal)) {
											javaValue = o;
										}
										continue;
									}
									if (o instanceof Boolean) {
										if (javaValue == null || !(javaValue instanceof BigDecimal || javaValue instanceof java.util.Date)) {
											javaValue = o;
										}
										continue;
									}
								}
							} else {
								javaValue = toJavaValue(value);
							}

							// The point type is settled before the query text is built,
							// because the open end of a one-sided comparison has to be
							// the widest value of THAT type: Double.MAX_VALUE written
							// into a long range would not parse back.
							Class<? extends Number> pointType = INTERNAL_POINT_TYPES.get(name);
							if (pointType == null) {
								Class<?> fieldType = null;
								if (fAdaptable != null) {
									SearchIndex.FieldTypeProvider fieldTypeProvider = Adaptables.getAdapter(fAdaptable, SearchIndex.FieldTypeProvider.class);
									if (fieldTypeProvider != null) {
										fieldType = fieldTypeProvider.getFieldType(name);
									}
								}
								if (fieldType == null) {
									if (javaValue instanceof Number) {
										fieldType = Number.class;
									} else if (javaValue instanceof java.util.Date) {
										fieldType = java.util.Date.class;
									} else if (javaValue instanceof Boolean) {
										fieldType = Boolean.class;
									} else {
										fieldType = String.class;
									}
								}
								pointType = toPointType(fieldType);
							}

							switch (operator) {
							case "like":
								buf.append(escape(name)).append(":").append(escape(javaValue.toString(), "*"));
								break;
							case "in":
								buf.append("(");
								for (int i = 0; i < values.size(); i++) {
									Object o = values.get(i);
									if (i > 0) {
										buf.append(" OR ");
									}
									buf.append(escape(name)).append(":");
									if (o instanceof String) {
										buf.append(toLuceneValue(o));
									} else {
										buf.append(toLuceneRangedValue(o));
									}
								}
								buf.append(")");
								break;
							case "=":
								buf.append(escape(name)).append(":").append(toLuceneRangedValue(javaValue));
								break;
							case "!=":
								buf.append("NOT(").append(escape(name)).append(":").append(toLuceneRangedValue(javaValue)).append(")");
								break;
							case "<":
								buf.append(escape(name)).append(":[").append(toLuceneMinValue(pointType)).append(" TO ").append(toLuceneValue(javaValue)).append("}");
								break;
							case "<=":
								buf.append(escape(name)).append(":[").append(toLuceneMinValue(pointType)).append(" TO ").append(toLuceneValue(javaValue)).append("]");
								break;
							case ">=":
								buf.append(escape(name)).append(":").append("[").append(toLuceneValue(javaValue)).append(" TO ").append(toLuceneMaxValue(pointType)).append("]");
								break;
							case ">":
								buf.append(escape(name)).append(":").append("{").append(toLuceneValue(javaValue)).append(" TO ").append(toLuceneMaxValue(pointType)).append("]");
								break;
							}

							if (pointType != null) {
								fPointsConfigMap.put(name, new PointsConfig(new DecimalFormat(), pointType));
							}
						} else {
							do {
								if (cnd.startsWith("@")) {
									buf.append("_properties:").append(escape(cnd.substring(1)));
									break;
								}

								String fn = toFunction(cnd);
								if (fn != null) {
									buf.append(fn);
									break;
								}

								throw new InvalidQuerySyntaxException(fStatement);
							} while (false);
						}
						continue;
					}
				}

				String stmt = buf.toString();
				for (Map.Entry<String, PointsConfig> e : fPointsConfigMap.entrySet()) {
					String find = escape(e.getKey()) + ":*";
					String replacement = escape(e.getKey()) + ":" + toLuceneExistsValue(e.getValue().getType());
					for (int i = stmt.indexOf(find); i != -1; i = stmt.indexOf(find)) {
						stmt = stmt.substring(0, i) + replacement + stmt.substring(i + find.length());
					}
				}

				return stmt;
			}

			private String toLuceneValue(Object value) {
				if (value instanceof BigDecimal) {
					return escape(((BigDecimal) value).toPlainString());
				}

				if (value instanceof java.util.Date) {
					return escape("" + ((java.util.Date) value).getTime());
				}

				if (value instanceof Boolean) {
					return escape(((Boolean) value) ? "1" : "0");
				}

				return escape(value.toString());
			}

			private String toLuceneRangedValue(Object value) {
				if (value instanceof BigDecimal) {
					String v = toLuceneValue(value);
					return "[" + v + " TO " + v + "]";
				}

				if (value instanceof java.util.Date) {
					String v = toLuceneValue(value);
					return "[" + v + " TO " + v + "]";
				}

				if (value instanceof Boolean) {
					String v = toLuceneValue(value);
					return "[" + v + " TO " + v + "]";
				}

				return toLuceneValue(value);
			}

			/**
			 * The open lower bound of a one-sided comparison, in the domain of
			 * the point type the field is indexed with. It follows the field, not
			 * the literal: a long field gets {@code Long.MIN_VALUE} even when the
			 * statement compared it against a decimal, because the parser reads
			 * this bound back with that field's {@code PointsConfig}.
			 */
			private String toLuceneMinValue(Class<? extends Number> pointType) {
				if (pointType == null) {
					// String properties are indexed as exact, untokenized terms
					// (StringField + SortedDocValues), so a one-sided inequality
					// maps to a half-open lexicographic TermRangeQuery. The open
					// lower bound is the parser's '*' sentinel (must stay
					// unescaped so it is not treated as a literal asterisk).
					return "*";
				}

				if (pointType.equals(Double.class)) {
					return escape(BigDecimal.valueOf(-Double.MAX_VALUE).toPlainString());
				}

				if (pointType.equals(Long.class)) {
					return escape(BigDecimal.valueOf(Long.MIN_VALUE).toPlainString());
				}

				if (pointType.equals(Integer.class)) {
					return escape("0");
				}

				throw new IllegalArgumentException("Could not get minimum value of " + pointType.getName() + ".");
			}

			/** See {@link #toLuceneMinValue}: the open upper bound. */
			private String toLuceneMaxValue(Class<? extends Number> pointType) {
				if (pointType == null) {
					return "*";
				}

				if (pointType.equals(Double.class)) {
					return escape(BigDecimal.valueOf(Double.MAX_VALUE).toPlainString());
				}

				if (pointType.equals(Long.class)) {
					return escape(BigDecimal.valueOf(Long.MAX_VALUE).toPlainString());
				}

				if (pointType.equals(Integer.class)) {
					return escape("1");
				}

				throw new IllegalArgumentException("Could not get maximum value of " + pointType.getName() + ".");
			}

			private String toLuceneExistsValue(Class<?> type) {
				if (type.equals(Double.class)) {
					return "[" + escape(BigDecimal.valueOf(-Double.MAX_VALUE).toPlainString()) + " TO " + escape(BigDecimal.valueOf(Double.MAX_VALUE).toPlainString()) + "]";
				}

				if (type.equals(Long.class)) {
					return "[" + escape(BigDecimal.valueOf(Long.MIN_VALUE).toPlainString()) + " TO " + escape(BigDecimal.valueOf(Long.MAX_VALUE).toPlainString()) + "]";
				}

				if (type.equals(Integer.class)) {
					return "[" + escape("0") + " TO " + escape("1") + "]";
				}

				throw new IllegalArgumentException("Could not create statement of " + type.getName() + ".");
			}

			private String toFunction(String value) {
				if (value.startsWith("fn:contains(") || value.startsWith("jcr:contains(")) {
					if (!value.endsWith(")")) {
						throw new InvalidQuerySyntaxException(fStatement);
					}

					String argsString = value.substring(value.indexOf("(") + 1, value.length() - 1).trim();
					List<String> args = parseArguments(argsString);
					if (args.size() != 2) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					Object arg0 = args.get(0);
					Object arg1 = toJavaValue(args.get(1));
					if (!(arg1 instanceof String)) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					if (Strings.isEmpty(arg1.toString())) {
						throw new InvalidQuerySyntaxException(fStatement);
					}

					String propertyName = arg0.toString();

					if (propertyName.equals(".")) {
						// The search text in JCR's full-text syntax: every term
						// required, OR, -exclusion, "phrases" (FullTextExpression).
						FullTextExpression.Compiled expression = FullTextExpression.toLucene("_fulltext", arg1.toString(),
								Adaptables.getAdapter(fAdaptable, Analyzer.class));
						if (expression == null) {
							throw new InvalidQuerySyntaxException(fStatement);
						}
						FullTextWords words = Adaptables.getAdapter(fAdaptable, FullTextWords.class);
						if (words != null) {
							words.add(expression.searchable);
						}
						return expression.query;
					}

					if (propertyName.startsWith("@")) {
						return escape(getFieldName(propertyName)) + ":*" + escapeInWildcard(arg1.toString()) + "*";
					}

					return null;
				}

				if (value.startsWith("jcr:like(")) {
					if (!value.endsWith(")")) {
						throw new InvalidQuerySyntaxException(fStatement);
					}

					String argsString = value.substring(value.indexOf("(") + 1, value.length() - 1).trim();
					List<String> args = parseArguments(argsString);
					if (args.size() != 2) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					String propertyName = args.get(0);
					// jcr:like tests a single property against a pattern, so unlike
					// jcr:contains the first argument cannot be "." (the node itself).
					if (!(propertyName.startsWith("@") || propertyName.startsWith("jcr:"))) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					Object arg1 = toJavaValue(args.get(1));
					if (!(arg1 instanceof String)) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					if (Strings.isEmpty(arg1.toString())) {
						throw new InvalidQuerySyntaxException(fStatement);
					}

					return escape(getFieldName(propertyName)) + ":" + toLuceneWildcard(arg1.toString());
				}

				if (value.startsWith("fn:starts-with(") || value.startsWith("starts-with(")) {
					if (!value.endsWith(")")) {
						throw new InvalidQuerySyntaxException(fStatement);
					}

					String argsString = value.substring(value.indexOf("(") + 1, value.length() - 1).trim();
					List<String> args = parseArguments(argsString);
					if (args.size() != 2) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					String propertyName = args.get(0);
					// Like jcr:like, starts-with tests a single property, so the
					// first argument must name one (typically jcr:path).
					if (!(propertyName.startsWith("@") || propertyName.startsWith("jcr:"))) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					Object arg1 = toJavaValue(args.get(1));
					if (!(arg1 instanceof String)) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					if (Strings.isEmpty(arg1.toString())) {
						throw new InvalidQuerySyntaxException(fStatement);
					}

					// String properties are exact, untokenized terms (StringField),
					// so a prefix followed by an unescaped '*' matches over the
					// whole stored value (see toPrefix).
					// Note that the test is plain string semantics, as in XPath:
					// starts-with(jcr:path, '/content') also matches /content2; end
					// the prefix with '/' to restrict it to one subtree.
					return escape(getFieldName(propertyName)) + ":" + toPrefix(arg1.toString());
				}

				return null;
			}

			// Translates a jcr:like pattern into a Lucene wildcard term. JCR (and
			// SQL) spell the wildcards '%' (any run of characters, including none)
			// and '_' (exactly one character), with '\' escaping the next character
			// so a literal '%', '_' or '\' can be matched. Lucene spells the same two
			// wildcards '*' and '?', so the translation is one character at a time:
			// the two wildcards are swapped for their Lucene counterparts and every
			// other character is escaped for the query parser, which keeps a literal
			// '*' or '?' in the pattern from being read as a wildcard.
			//
			// String properties are indexed as exact, untokenized terms
			// (StringField), so the resulting WildcardQuery matches against the whole
			// stored value exactly as the JCR function specifies, and a pattern
			// without wildcards degenerates into an exact term match. The query
			// parser is configured to allow a leading wildcard, which a pattern such
			// as '%text%' needs.
			private String toLuceneWildcard(String pattern) {
				// The runs of ordinary characters, with the wildcards between them.
				List<String> literals = new ArrayList<>();
				StringBuilder wildcards = new StringBuilder();
				StringBuilder literal = new StringBuilder();
				char[] chars = pattern.toCharArray();
				for (int i = 0; i < chars.length; i++) {
					char c = chars[i];

					if (c == '\\') {
						// A trailing escape character escapes nothing; refuse it
						// rather than guess whether a literal backslash was meant.
						if (i + 1 >= chars.length) {
							throw new InvalidQuerySyntaxException(fStatement);
						}
						literal.append(chars[++i]);
						continue;
					}

					if (c == '%' || c == '_') {
						literals.add(literal.toString());
						literal.setLength(0);
						wildcards.append(c == '%' ? '*' : '?');
						continue;
					}

					literal.append(c);
				}
				literals.add(literal.toString());

				if (wildcards.length() == 0) {
					return escape(literals.get(0));
				}
				if (wildcards.toString().equals("*") && literals.get(1).isEmpty()) {
					return toPrefix(literals.get(0));
				}
				StringBuilder buf = new StringBuilder(escapeInWildcard(literals.get(0)));
				for (int i = 0; i < wildcards.length(); i++) {
					buf.append(wildcards.charAt(i)).append(escapeInWildcard(literals.get(i + 1)));
				}
				return buf.toString();
			}

			// The term for the values that begin with the text. The parser makes a
			// PrefixQuery of a text with one '*' at its end, which reads the text as
			// it is, but takes a literal '*' or '?' in it for a wildcard; such a text
			// is written as a pattern, and the second '*' keeps it one.
			private String toPrefix(String text) {
				if (text.indexOf('*') < 0 && text.indexOf('?') < 0) {
					return escape(text) + "*";
				}
				return escapeInWildcard(text) + "**";
			}

			// Escapes text that stands beside a wildcard in a pattern. Such a term is
			// read twice: the query parser takes its escapes off, and what is left
			// becomes the pattern of a WildcardQuery, in which '*', '?' and '\' mean
			// something again. They are therefore escaped for the pattern first, and
			// the result for the parser.
			private String escapeInWildcard(String text) {
				StringBuilder buf = new StringBuilder();
				for (char c : text.toCharArray()) {
					if (c == '*' || c == '?' || c == '\\') {
						buf.append('\\');
					}
					buf.append(c);
				}
				return escape(buf.toString());
			}
		}
	}

	private static class OrderByClause extends Clause {
		private Sort fSort;

		protected OrderByClause(String statement, Adaptable adaptable) {
			super(statement, adaptable);
		}

		@Override
		protected String compile() {
			String stmt = fStatement;
			if (stmt.toLowerCase().startsWith(ClauseExtractor.ORDER_BY.getClause().toLowerCase())) {
				stmt = stmt.substring(ClauseExtractor.ORDER_BY.getClause().length()).trim();
			}

			String[] cnds = stmt.split("\\s*,\\s*");

			List<SortField> l = new ArrayList<>();
			for (String cnd : cnds) {
				String[] fieldAndDirection = cnd.split("\\s+");
				boolean ascending = true;
				if (fieldAndDirection.length > 1) {
					String direction = fieldAndDirection[1].trim().toLowerCase();
					if (direction.equals("ascending") || direction.equals("asc")) {
						ascending = true;
					} else if (direction.equals("descending") || direction.equals("desc")) {
						ascending = false;
					} else {
						throw new InvalidQuerySyntaxException(fStatement);
					}
				}
				String fieldName = getFieldName(fieldAndDirection[0]);
				// Relevance score (jcr:score -> _score via JCR_FIELDS) is computed per
				// query and has no doc-values field, so it cannot use the SortField /
				// SortedNumericSortField paths below. Use the dedicated SCORE sort, which
				// is highest-first by default: "descending" maps to FIELD_SCORE and
				// "ascending" reverses it.
				if ("_score".equals(fieldName)) {
					SortField.Type sortType = getFieldType(fieldAndDirection[0], fieldName);
					// SortField.FIELD_SCORE is a singleton, so we can use it for descending order
					// instead of creating a new SortField instance. For ascending order, we create
					// a new SortField with the ascending flag set to true.
					l.add(ascending ? new SortField(null, sortType, ascending) : SortField.FIELD_SCORE);
					continue;
				}
				// Sort/doc-values field names are literal Lucene field names and must
				// NOT be escaped. escape() is only for embedding a name in the query
				// STRING (where ':' etc. are syntax). Escaping here produced names
				// like "mi\:createdAt" that match no indexed field, so the sort
				// silently found no doc-values, tied every document, and fell back to
				// index (insertion) order. Built-in fields (e.g. jcr:created ->
				// "_created") have no special chars and were unaffected, masking this.
				SortField.Type sortType = getFieldType(fieldAndDirection[0], fieldName);
				if (sortType.equals(SortField.Type.STRING)) {
					l.add(new SortField(fieldName, sortType, !ascending));
				} else {
					l.add(new SortedNumericSortField(fieldName, sortType, !ascending));
				}
			}
			if (l.isEmpty()) {
				l.add(new SortField("_identifier", SortField.Type.STRING));
			}
			fSort = new Sort(l.toArray(SortField[]::new));

			return null;
		}

		public Sort getSort() {
			return fSort;
		}

		protected String getFieldName(String field) {
			field = field.trim();
			if (startsWithAny(field, XS_NUMERIC_FUNCTIONS, XS_DATETIME_FUNCTIONS, XS_BOOLEAN_FUNCTIONS, XS_STRING_FUNCTIONS)) {
				if (field.endsWith(")")) {
					field = field.substring(field.indexOf("(") + 1, field.length() - 1);
				}
			}
			return super.getFieldName(field);
		}

		private SortField.Type getFieldType(String field, String name) {
			// All numeric casts — including the integer ones such as xs:long —
			// sort as DOUBLE: numeric doc values are stored double-encoded
			// (NumericUtils.doubleToSortableLong, see IndexableDocument), so
			// SortField.Type.LONG would misinterpret them.
			if (startsWithAny(field, XS_NUMERIC_FUNCTIONS)) {
				return SortField.Type.DOUBLE;
			}
			if (startsWithAny(field, XS_DATETIME_FUNCTIONS)) {
				return SortField.Type.LONG;
			}
			if (startsWithAny(field, XS_BOOLEAN_FUNCTIONS)) {
				return SortField.Type.INT;
			}
			if (startsWithAny(field, XS_STRING_FUNCTIONS)) {
				return SortField.Type.STRING;
			}

			if (SORT_TYPES.containsKey(name)) {
				return SORT_TYPES.get(name);
			}

			Class<?> fieldType = null;
			if (fAdaptable != null) {
				SearchIndex.FieldTypeProvider fieldTypeProvider = Adaptables.getAdapter(fAdaptable, SearchIndex.FieldTypeProvider.class);
				if (fieldTypeProvider != null) {
					fieldType = fieldTypeProvider.getFieldType(name);
				}
			}
			if (fieldType != null) {
				if (fieldType.equals(BigDecimal.class)) {
					return SortField.Type.DOUBLE;
				}
				if (fieldType.equals(java.util.Date.class)) {
					return SortField.Type.LONG;
				}
				if (fieldType.equals(Boolean.class)) {
					return SortField.Type.INT;
				}
			}
			return SortField.Type.STRING;
		}
	}

	private static class FacetAccumulateClause extends Clause {
		// The statistical aggregate functions of the facet accumulate clause.
		// top( and range( are handled by their own branches and must not match.
		private static final Pattern AGGREGATE_PATTERN = Pattern.compile(
				"^(sum|avg|min|max|count|missing|variance|stddev|stats|percentile|median)\\((.*)\\)$",
				Pattern.DOTALL);

		private List<Facet> fFacets;

		protected FacetAccumulateClause(String statement, Adaptable adaptable) {
			super(statement, adaptable);
		}

		@Override
		protected String compile() {
			String stmt = fStatement;
			if (stmt.toLowerCase().startsWith(ClauseExtractor.FACET_ACCUMULATE.getClause().toLowerCase())) {
				stmt = stmt.substring(ClauseExtractor.FACET_ACCUMULATE.getClause().length()).trim();
			}

			List<String> cnds = new ArrayList<>();
			while (!Strings.isBlank(stmt)) {
				char[] chars = stmt.toCharArray();
				int nest = 0;
				int endIndex = -1;

				for (int i = 0; i < chars.length; i++) {
					char c = chars[i];

					if (c == '"' || c == '\'') {
						i = closingQuoteIndex(chars, i);
						if (i == -1) {
							throw new InvalidQuerySyntaxException(fStatement);
						}
						continue;
					}

					if (c == '(') {
						nest++;
						continue;
					}

					if (c == ')') {
						nest--;
						if (nest < 0) {
							throw new InvalidQuerySyntaxException(fStatement);
						}
						continue;
					}

					if (c == ',') {
						if (nest == 0) {
							endIndex = i;
							break;
						}
						continue;
					}
				}

				if (endIndex == -1) {
					cnds.add(stmt.trim());
					stmt = "";
				} else {
					cnds.add(stmt.substring(0, endIndex).trim());
					stmt = stmt.substring(endIndex + 1).trim();
				}
			}

			Map<String, Facet> l = new HashMap<>();
			for (String cnd : cnds) {
				// A bare field reference, with or without the leading "@". The
				// aggregate, top( and range( syntaxes below all start with a
				// function name, so they cannot be mistaken for one.
				if (cnd.startsWith("@") || cnd.startsWith("jcr:")) {
					TopFacetParams f = new TopFacetParams(getFieldName(cnd), toDisplayName(cnd));
					if (l.containsKey(f.getFieldName())) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					l.put(f.getFieldName(), new Facet(f));
					continue;
				}

				if (cnd.startsWith("top(") && cnd.endsWith(")")) {
					String argsString = cnd.substring(cnd.indexOf("(") + 1, cnd.length() - 1).trim();
					List<String> args = parseArguments(argsString);
					if (args.size() != 2) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					Object arg1 = toJavaValue(args.get(1));
					if (!(arg1 instanceof BigDecimal)) {
						throw new InvalidQuerySyntaxException(fStatement);
					}

					String fieldName = args.get(0);
					int limit = ((BigDecimal) arg1).intValue();
					FacetStatistics.Params statsParams = toStatsParams(fieldName);
					if (statsParams != null) {
						// top(aggregate, n): keep the n buckets with the largest
						// aggregated value. Only grouped aggregates have buckets
						// to rank.
						if (!statsParams.isGrouped()) {
							throw new InvalidQuerySyntaxException(fStatement);
						}
						if (limit < 1) {
							throw new InvalidQuerySyntaxException(fStatement);
						}
						statsParams.setLimit(limit);
						if (l.containsKey(statsParams.getDimension())) {
							throw new InvalidQuerySyntaxException(fStatement);
						}
						l.put(statsParams.getDimension(), new Facet(statsParams));
						continue;
					}
					if (fieldName.startsWith("@") || fieldName.startsWith("jcr:")) {
						TopFacetParams f = new TopFacetParams(getFieldName(fieldName), toDisplayName(fieldName), limit);
						if (l.containsKey(f.getFieldName())) {
							throw new InvalidQuerySyntaxException(fStatement);
						}
						l.put(f.getFieldName(), new Facet(f));
						continue;
					}
					throw new InvalidQuerySyntaxException(fStatement);
				}

				if (cnd.startsWith("range(") && cnd.endsWith(")")) {
					String argsString = cnd.substring(cnd.indexOf("(") + 1, cnd.length() - 1).trim();
					List<String> args = parseArguments(argsString);
					if (args.size() != 2) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					Object arg0 = toJavaValue(args.get(0));
					if (!(arg0 instanceof String)) {
						throw new InvalidQuerySyntaxException(fStatement);
					}

					String label = (String) arg0;
					String expression = args.get(1);
					List<String> exps = new ArrayList<>();
					for (;;) {
						int i = -1;
						for (String op : new String[] { "<", ">" }) {
							int p = expression.indexOf(op);
							if (p != -1) {
								if (i == -1 || i > p) {
									i = p;
								}
							}
						}
						if (i == -1) {
							if (!expression.isEmpty()) {
								exps.add(expression);
							}
							break;
						}

						exps.add(expression.substring(0, i).trim());
						expression = expression.substring(i).trim();
						if (expression.charAt(1) == '=') {
							exps.add(expression.substring(0, 2));
							expression = expression.substring(2).trim();
						} else {
							exps.add(expression.substring(0, 1));
							expression = expression.substring(1).trim();
						}
					}
					if (exps.size() == 5) {
						Object minValue, maxValue;
						boolean minInclusive, maxInclusive;
						String left = exps.get(0);
						String lop = exps.get(1);
						String field = exps.get(2);
						String rop = exps.get(3);
						String right = exps.get(4);
						if (lop.equals("<") || lop.equals("<=")) {
							if (!(rop.equals("<") || rop.equals("<="))) {
								throw new InvalidQuerySyntaxException(fStatement);
							}
							minValue = toJavaValue(left);
							maxValue = toJavaValue(right);
							minInclusive = lop.endsWith("=");
							maxInclusive = rop.endsWith("=");
						} else if (lop.equals(">") || lop.equals(">=")) {
							if (!(rop.equals(">") || rop.equals(">="))) {
								throw new InvalidQuerySyntaxException(fStatement);
							}
							minValue = toJavaValue(right);
							maxValue = toJavaValue(left);
							minInclusive = rop.endsWith("=");
							maxInclusive = lop.endsWith("=");
						} else {
							throw new InvalidQuerySyntaxException(fStatement);
						}
						if (!minValue.getClass().equals(maxValue.getClass())) {
							throw new InvalidQuerySyntaxException(fStatement);
						}

						if (!(minValue instanceof BigDecimal || minValue instanceof java.util.Date)) {
							throw new InvalidQuerySyntaxException(fStatement);
						}
						if (!(maxValue instanceof BigDecimal || maxValue instanceof java.util.Date)) {
							throw new InvalidQuerySyntaxException(fStatement);
						}

						RangeFacetParams f = new RangeFacetParams(label, getFieldName(field), toDisplayName(field), minValue, minInclusive, maxValue, maxInclusive);
						Facet facet = l.get(f.getFieldName());
						if (facet == null) {
							facet = new Facet();
							l.put(f.getFieldName(), facet);
						}
						facet.add(f);
						continue;
					}
					if (exps.size() == 3) {
						Object minValue, maxValue;
						boolean minInclusive, maxInclusive;
						String left = exps.get(0);
						String op = exps.get(1);
						String right = exps.get(2);
						String field;
						if (left.startsWith("@") || left.startsWith("jcr:")) {
							field = left;
							if (op.equals("<") || op.equals("<=")) {
								minValue = null;
								maxValue = toJavaValue(right);
								minInclusive = false;
								maxInclusive = op.endsWith("=");
							} else if (op.equals(">") || op.equals(">=")) {
								minValue = toJavaValue(right);
								maxValue = null;
								minInclusive = op.endsWith("=");
								maxInclusive = false;
							} else {
								throw new InvalidQuerySyntaxException(fStatement);
							}
						} else if (right.startsWith("@") || right.startsWith("jcr:")) {
							field = right;
							if (op.equals("<") || op.equals("<=")) {
								minValue = toJavaValue(left);
								maxValue = null;
								minInclusive = op.endsWith("=");
								maxInclusive = false;
							} else if (op.equals(">") || op.equals(">=")) {
								minValue = null;
								maxValue = toJavaValue(left);
								minInclusive = false;
								maxInclusive = op.endsWith("=");
							} else {
								throw new InvalidQuerySyntaxException(fStatement);
							}
						} else {
							throw new InvalidQuerySyntaxException(fStatement);
						}

						if (minValue != null) {
							if (!(minValue instanceof BigDecimal || minValue instanceof java.util.Date)) {
								throw new InvalidQuerySyntaxException(fStatement);
							}
						}
						if (maxValue != null) {
							if (!(maxValue instanceof BigDecimal || maxValue instanceof java.util.Date)) {
								throw new InvalidQuerySyntaxException(fStatement);
							}
						}

						RangeFacetParams f = new RangeFacetParams(label, getFieldName(field), toDisplayName(field), minValue, minInclusive, maxValue, maxInclusive);
						Facet facet = l.get(f.getFieldName());
						if (facet == null) {
							facet = new Facet();
							l.put(f.getFieldName(), facet);
						}
						facet.add(f);
						continue;
					}
					throw new InvalidQuerySyntaxException(fStatement);
				}

				{
					FacetStatistics.Params statsParams = toStatsParams(cnd);
					if (statsParams != null) {
						if (l.containsKey(statsParams.getDimension())) {
							throw new InvalidQuerySyntaxException(fStatement);
						}
						l.put(statsParams.getDimension(), new Facet(statsParams));
						continue;
					}
				}

				throw new InvalidQuerySyntaxException(fStatement);
			}
			fFacets = new ArrayList<>(l.values());

			return null;
		}

		/**
		 * Parses one aggregate expression of the {@code facet accumulate} clause,
		 * e.g. {@code sum(@price)}, {@code avg(@price, @category)},
		 * {@code percentile(@price, 50, 95)} or {@code stats(@price)}. Returns
		 * null when the expression is not an aggregate at all (so the caller can
		 * fall through to its other syntaxes) and throws when it is an aggregate
		 * with invalid arguments.
		 * <p>
		 * Argument grammar: the first argument is the property whose values are
		 * aggregated — optionally wrapped in an {@code xs:} cast, e.g.
		 * {@code sum(xs:boolean(@flag))}, the same syntax the order-by clause
		 * accepts, which names the stored value encoding IN the query (boolean /
		 * date doc values are raw longs, numbers are sortable-double encoded) so
		 * the aggregator needs no out-of-band field-type registry; an optional
		 * last argument names a string property to group the statistic by;
		 * {@code percentile} takes one or more percentile ranks in between
		 * (exactly one when grouped, since a grouped result carries one number
		 * per bucket). The result dimension uses the UNWRAPPED property name, so
		 * a cast does not change how the result is addressed.
		 */
		private FacetStatistics.Params toStatsParams(String cnd) {
			Matcher matcher = AGGREGATE_PATTERN.matcher(cnd);
			if (!matcher.matches()) {
				return null;
			}

			String function = matcher.group(1);
			List<String> args = parseArguments(matcher.group(2).trim());
			if (args.isEmpty()) {
				throw new InvalidQuerySyntaxException(fStatement);
			}

			String fieldArg = args.get(0);
			Class<?> fieldType = null;
			if (startsWithAny(fieldArg, XS_NUMERIC_FUNCTIONS, XS_DATETIME_FUNCTIONS, XS_BOOLEAN_FUNCTIONS,
					XS_STRING_FUNCTIONS)) {
				if (!fieldArg.endsWith(")")) {
					throw new InvalidQuerySyntaxException(fStatement);
				}
				if (startsWithAny(fieldArg, XS_BOOLEAN_FUNCTIONS)) {
					fieldType = Boolean.class;
				} else if (startsWithAny(fieldArg, XS_DATETIME_FUNCTIONS)) {
					fieldType = java.util.Date.class;
				} else if (startsWithAny(fieldArg, XS_STRING_FUNCTIONS)) {
					fieldType = String.class;
				} else {
					fieldType = BigDecimal.class;
				}
				fieldArg = fieldArg.substring(fieldArg.indexOf("(") + 1, fieldArg.length() - 1).trim();
			}
			if (!(fieldArg.startsWith("@") || fieldArg.startsWith("jcr:"))) {
				throw new InvalidQuerySyntaxException(fStatement);
			}
			String fieldName = getFieldName(fieldArg);
			String fieldDisplayName = fieldArg.startsWith("@") ? fieldArg.substring(1) : fieldArg;

			String groupArg = null;
			Class<?> groupFieldType = null;
			List<BigDecimal> numbers = new ArrayList<>();
			for (int i = 1; i < args.size(); i++) {
				String arg = args.get(i);
				// The grouping property may be a bare reference (@p / jcr:p) or a
				// reference wrapped in an xs: cast that names its value domain, e.g.
				// sum(@amount, xs:dateTime(@occurred_at)). The cast is what lets the
				// engine decode a date/boolean grouping property from its raw doc
				// values; an xs: cast over a QUOTED literal is a percentile argument,
				// not a grouping reference, so groupCastType returns null for those.
				Class<?> castType = groupCastType(arg);
				if (arg.startsWith("@") || arg.startsWith("jcr:") || castType != null) {
					// The grouping property must be the last argument.
					if (i != args.size() - 1) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
					groupArg = arg;
					groupFieldType = castType;
					continue;
				}
				Object value = toJavaValue(arg);
				if (!(value instanceof BigDecimal)) {
					throw new InvalidQuerySyntaxException(fStatement);
				}
				numbers.add((BigDecimal) value);
			}

			if (function.equals("percentile")) {
				if (numbers.isEmpty()) {
					throw new InvalidQuerySyntaxException(fStatement);
				}
				if (groupArg != null && numbers.size() != 1) {
					throw new InvalidQuerySyntaxException(fStatement);
				}
				for (BigDecimal p : numbers) {
					if (p.compareTo(BigDecimal.ZERO) <= 0 || p.compareTo(new BigDecimal("100")) > 0) {
						throw new InvalidQuerySyntaxException(fStatement);
					}
				}
			} else {
				if (!numbers.isEmpty()) {
					throw new InvalidQuerySyntaxException(fStatement);
				}
				if (function.equals("stats") && groupArg != null) {
					// A grouped stats() would need two label levels (bucket x
					// statistic); use the individual functions instead.
					throw new InvalidQuerySyntaxException(fStatement);
				}
			}

			String groupFieldName = null;
			String groupDisplayName = null;
			if (groupArg != null) {
				// Unwrap an xs: cast on the grouping reference to its bare field: the
				// cast only names the decode type (captured in groupFieldType); the
				// field name and the dimension identity are cast-free, so sum(@a, @d)
				// and sum(@a, xs:dateTime(@d)) resolve to the same field and the same
				// dimension, and readers keyed on the uncast name are unaffected.
				String groupRef = groupArg;
				if (groupFieldType != null) {
					groupRef = groupArg.substring(groupArg.indexOf("(") + 1, groupArg.length() - 1).trim();
				}
				groupFieldName = getFieldName(groupRef);
				groupDisplayName = groupRef.startsWith("@") ? groupRef.substring(1) : groupRef;
			}

			// The result dimension is the canonical text of the expression, so a
			// count facet and any number of statistics can coexist on one
			// property without colliding in the per-dimension result map.
			StringBuilder dimension = new StringBuilder(function).append("(").append(fieldDisplayName);
			double[] percentiles = null;
			String[] percentileLabels = null;
			if (function.equals("percentile")) {
				percentiles = new double[numbers.size()];
				percentileLabels = new String[numbers.size()];
				for (int i = 0; i < numbers.size(); i++) {
					percentiles[i] = numbers.get(i).doubleValue();
					percentileLabels[i] = FacetStatistics.formatPercentile(numbers.get(i));
					dimension.append(",").append(percentileLabels[i]);
				}
			} else if (function.equals("median")) {
				percentiles = new double[] { 50d };
				percentileLabels = new String[] { "value" };
			}
			if (groupDisplayName != null) {
				dimension.append(",").append(groupDisplayName);
			}
			dimension.append(")");

			return new FacetStatistics.Params(dimension.toString(),
					FacetStatistics.Function.valueOf(function.toUpperCase()),
					fieldName, fieldType, groupFieldName, groupFieldType, percentiles, percentileLabels);
		}

		// The value domain named by an xs: cast that wraps a grouping FIELD
		// reference (@p / jcr:p), or null when arg is not such a cast. A cast over a
		// quoted literal (e.g. xs:decimal('50') as a percentile argument) is NOT a
		// grouping reference and returns null here; only a field-wrapping cast names
		// a grouping property's decode type. Mirrors the first-argument cast mapping.
		private Class<?> groupCastType(String arg) {
			if (!startsWithAny(arg, XS_NUMERIC_FUNCTIONS, XS_DATETIME_FUNCTIONS, XS_BOOLEAN_FUNCTIONS,
					XS_STRING_FUNCTIONS)) {
				return null;
			}
			if (!arg.endsWith(")")) {
				throw new InvalidQuerySyntaxException(fStatement);
			}
			String inner = arg.substring(arg.indexOf("(") + 1, arg.length() - 1).trim();
			if (!(inner.startsWith("@") || inner.startsWith("jcr:"))) {
				return null;
			}
			if (startsWithAny(arg, XS_BOOLEAN_FUNCTIONS)) {
				return Boolean.class;
			}
			if (startsWithAny(arg, XS_DATETIME_FUNCTIONS)) {
				return java.util.Date.class;
			}
			if (startsWithAny(arg, XS_STRING_FUNCTIONS)) {
				return String.class;
			}
			return BigDecimal.class;
		}

		public List<Facet> listFacets() {
			return fFacets;
		}

		private static class Facet {
			private final List<FacetParams> fFacetParams = new ArrayList<>();
			private final FacetStatistics.Params fStatsParams;

			public Facet() {
				fStatsParams = null;
			}

			public Facet(FacetParams params) {
				fFacetParams.add(params);
				fStatsParams = null;
			}

			public Facet(FacetStatistics.Params statsParams) {
				fStatsParams = statsParams;
			}

			public boolean add(FacetParams params) {
				if (fFacetParams.isEmpty()) {
					fFacetParams.add(params);
					return true;
				}

				if (fFacetParams.get(0) instanceof TopFacetParams) {
					return false;
				}
				if (params instanceof TopFacetParams) {
					return false;
				}

				RangeFacetParams f0 = (RangeFacetParams) fFacetParams.get(0);
				RangeFacetParams f1 = (RangeFacetParams) params;

				if (!f0.getFieldName().equals(f1.getFieldName())) {
					return false;
				}
				if (!f0.getFieldType().equals(f1.getFieldType())) {
					return false;
				}

				fFacetParams.add(params);
				return true;
			}

			public String getFieldName() {
				return fFacetParams.get(0).getFieldName();
			}

			/**
			 * The dimension the facet is reported under: the property name as the
			 * statement wrote it (without the leading {@code @}), not the internal
			 * field it resolved to. A count facet over {@code @jcr:mimeType} is
			 * collected from {@code _mimeType} but comes back as {@code jcr:mimeType},
			 * so a reader looks it up by the name it asked for.
			 */
			public String getDisplayName() {
				return fFacetParams.get(0).getDisplayName();
			}

			public boolean isRange() {
				return (fFacetParams.get(0) instanceof RangeFacetParams);
			}

			public boolean isStats() {
				return (fStatsParams != null);
			}

			public FacetStatistics.Params getStatsParams() {
				return fStatsParams;
			}

			public TopFacetParams getTopFacetParams() {
				return (TopFacetParams) fFacetParams.get(0);
			}

			public List<RangeFacetParams> listRangeFacetParams() {
				return Collections.unmodifiableList(fFacetParams.stream().map(e -> (RangeFacetParams) e).collect(Collectors.toList()));
			}
		}

		/**
		 * The name a facet is reported under: the reference as written, trimmed
		 * and without the leading {@code @}. Distinct from the resolved field
		 * name, which for a built-in property is an internal field.
		 */
		private static String toDisplayName(String field) {
			field = field.trim();
			if (field.startsWith("@")) {
				field = field.substring(1);
			}
			return field;
		}

		private static abstract class FacetParams {
			private final String fFieldName;
			private final String fDisplayName;

			public FacetParams(String fieldName, String displayName) {
				fFieldName = fieldName;
				fDisplayName = displayName;
			}

			public String getFieldName() {
				return fFieldName;
			}

			public String getDisplayName() {
				return fDisplayName;
			}
		}

		private static class TopFacetParams extends FacetParams {
			private final int fLimit;

			public TopFacetParams(String fieldName, String displayName) {
				this(fieldName, displayName, Integer.MAX_VALUE);
			}

			public TopFacetParams(String fieldName, String displayName, int limit) {
				super(fieldName, displayName);
				fLimit = limit;
			}

			public int getLimit() {
				return fLimit;
			}
		}

		private static class RangeFacetParams extends FacetParams {
			private final String fLabel;
			private final Object fMinValue;
			private final boolean fMinInclusive;
			private final Object fMaxValue;
			private final boolean fMaxInclusive;

			public RangeFacetParams(String label, String fieldName, String displayName, Object minValue, boolean minInclusive, Object maxValue, boolean maxInclusive) {
				super(fieldName, displayName);
				fLabel = label;
				fMinValue = minValue;
				fMinInclusive = minInclusive;
				fMaxValue = maxValue;
				fMaxInclusive = maxInclusive;
			}

			public String getLabel() {
				return fLabel;
			}

			public Class<?> getValueType() {
				return (fMinValue != null) ? fMinValue.getClass() : fMaxValue.getClass();
			}

			public Class<?> getFieldType() {
				Class<?> valueType = getValueType();
				if (valueType.equals(BigDecimal.class)) {
					// _size and friends store the value itself rather than the
					// double-encoded form, so a numeric range over them has to be
					// counted as a long range: a DoubleRangeFacetCounts would compare
					// the stored 1024 against the bit pattern of 1024.0 and match
					// nothing.
					return FacetStatistics.isRawLongField(getFieldName()) ? Long.class : BigDecimal.class;
				}
				if (valueType.equals(java.util.Date.class)) {
					return Long.class;
				}
				if (valueType.equals(Boolean.class)) {
					return Integer.class;
				}
				throw new IllegalStateException("Invalid value type: " + valueType.getName());
			}

			public Object getMinValue() {
				Class<?> valueType = getValueType();
				if (fMinValue == null) {
					if (valueType.equals(BigDecimal.class)) {
						return getFieldType().equals(Long.class) ? Long.valueOf(0) : new BigDecimal("0");
					}
					if (valueType.equals(java.util.Date.class)) {
						return Long.parseLong("0");
					}
					if (valueType.equals(Boolean.class)) {
						return Integer.parseInt("0");
					}
					throw new IllegalStateException("Invalid value type: " + valueType.getName());
				}

				if (valueType.equals(BigDecimal.class)) {
					return getFieldType().equals(Long.class) ? Long.valueOf(((BigDecimal) fMinValue).longValue()) : fMinValue;
				}
				if (valueType.equals(java.util.Date.class)) {
					return Long.valueOf(((java.util.Date) fMinValue).getTime());
				}
				if (valueType.equals(Boolean.class)) {
					return Integer.valueOf(((Boolean) fMinValue) ? 1 : 0);
				}
				throw new IllegalStateException("Invalid value type: " + valueType.getName());
			}

			public boolean isMinInclusive() {
				return fMinInclusive;
			}

			public Object getMaxValue() {
				Class<?> valueType = getValueType();
				if (fMaxValue == null) {
					if (valueType.equals(BigDecimal.class)) {
						return getFieldType().equals(Long.class) ? Long.valueOf(Long.MAX_VALUE) : BigDecimal.valueOf(Double.MAX_VALUE);
					}
					if (valueType.equals(java.util.Date.class)) {
						return Long.valueOf(Long.MAX_VALUE);
					}
					if (valueType.equals(Boolean.class)) {
						return Integer.valueOf(Integer.MAX_VALUE);
					}
					throw new IllegalStateException("Invalid value type: " + valueType.getName());
				}

				if (valueType.equals(BigDecimal.class)) {
					return getFieldType().equals(Long.class) ? Long.valueOf(((BigDecimal) fMaxValue).longValue()) : fMaxValue;
				}
				if (valueType.equals(java.util.Date.class)) {
					return Long.valueOf(((java.util.Date) fMaxValue).getTime());
				}
				if (valueType.equals(Boolean.class)) {
					return Integer.valueOf(((Boolean) fMaxValue) ? 1 : 0);
				}
				throw new IllegalStateException("Invalid value type: " + valueType.getName());
			}

			public boolean isMaxInclusive() {
				return fMaxInclusive;
			}
		}
	}

	private static class AutoCompleteClause extends Clause {
		private String fText;
		private int fLimit;

		protected AutoCompleteClause(String statement, Adaptable adaptable) {
			super(statement, adaptable);
		}

		@Override
		protected String compile() {
			String stmt = fStatement;
			if (stmt.toLowerCase().startsWith(ClauseExtractor.AUTO_COMPLETE.getClause().toLowerCase())) {
				stmt = stmt.substring(ClauseExtractor.AUTO_COMPLETE.getClause().length()).trim();
			}

			String cnd = stmt;
			if (cnd.startsWith("top(") && cnd.endsWith(")")) {
				String argsString = cnd.substring(cnd.indexOf("(") + 1, cnd.length() - 1).trim();

				List<String> args = parseArguments(argsString);
				if (args.size() != 2) {
					throw new InvalidQuerySyntaxException(fStatement);
				}
				Object arg0 = toJavaValue(args.get(0));
				Object arg1 = toJavaValue(args.get(1));
				if (!(arg0 instanceof String) || !(arg1 instanceof BigDecimal)) {
					throw new InvalidQuerySyntaxException(fStatement);
				}
				if (Strings.isEmpty(arg0.toString())) {
					throw new InvalidQuerySyntaxException(fStatement);
				}

				fText = arg0.toString();
				fLimit = ((BigDecimal) arg1).intValue();

				return null;
			}

			throw new InvalidQuerySyntaxException(fStatement);
		}

		public String getText() {
			return fText;
		}

		public int getLimit() {
			return fLimit;
		}

		public Sort getSort() {
			return new Sort(new SortField("_suggestion", SortField.Type.STRING));
		}
	}

	private static class AutoComplete {
		private Query fQuery;
		private int fLimit;
		private Sort fSort;

		private AutoComplete setQuery(Query query) {
			fQuery = query;
			return this;
		}

		private AutoComplete setLimit(int limit) {
			fLimit = limit;
			return this;
		}

		private AutoComplete setSort(Sort sort) {
			fSort = sort;
			return this;
		}

		public Query getQuery() {
			return fQuery;
		}

		public int getLimit() {
			return fLimit;
		}

		public Sort getSort() {
			return fSort;
		}
	}

}
