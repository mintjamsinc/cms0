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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.MultiTerms;
import org.apache.lucene.index.Terms;
import org.apache.lucene.index.TermsEnum;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TermInSetQuery;
import org.apache.lucene.util.BytesRef;

/**
 * The read entries of a document as one index term, and the query clause that
 * leaves out the documents they deny to a reader.
 *
 * <p>The {@code _authorized} field names the principals a document is allowed
 * to. That is not enough where a later entry denies one of them by name:
 * a document that everyone but one user may read still matches that user as
 * everyone. Such a document also carries its entries, in the order they are
 * applied, in the field {@link #FIELD}. Few documents need it and many of them
 * share the same entries, so a query reads the distinct terms, decides each of
 * them for its reader and excludes the denied ones.
 */
public final class ReadEntries {

	public static final String FIELD = "_readEntries";

	private static final String SEPARATOR = "\n";
	private static final char ALLOW = '+';
	private static final char DENY = '-';

	private ReadEntries() {}

	/**
	 * Returns the term for the entries, or {@code null} when the document needs
	 * none: no deny follows an allow, so {@code _authorized} says it all.
	 */
	static String toTerm(String... entries) {
		if (entries == null) {
			return null;
		}

		List<String> relevant = new ArrayList<>();
		boolean denied = false;
		for (String entry : entries) {
			if (entry.charAt(0) == DENY) {
				if (relevant.isEmpty()) {
					// Nothing is allowed yet that it could take back.
					continue;
				}
				denied = true;
			}
			relevant.add(entry);
		}
		if (!denied) {
			return null;
		}

		String term = String.join(SEPARATOR, relevant);
		if (term.getBytes(StandardCharsets.UTF_8).length > IndexWriter.MAX_TERM_LENGTH) {
			// Lucene would refuse the whole document. It stays searchable, and
			// the repository still checks each result that is read.
			return null;
		}
		return term;
	}

	/** Whether the last entry that names one of the principals is a deny. */
	static boolean isDenied(String term, Collection<String> principals) {
		boolean denied = false;
		for (String entry : term.split(SEPARATOR)) {
			if (principals.contains(entry.substring(1))) {
				denied = (entry.charAt(0) != ALLOW);
			}
		}
		return denied;
	}

	/**
	 * Restricts the query to the documents whose entries do not deny them to
	 * the principals. The score is left as it is.
	 */
	public static Query restrict(Query query, IndexReader reader, Set<String> principals) throws IOException {
		if (principals.isEmpty()) {
			return query;
		}
		Terms terms = MultiTerms.getTerms(reader, FIELD);
		if (terms == null) {
			return query;
		}

		List<BytesRef> denied = new ArrayList<>();
		TermsEnum e = terms.iterator();
		for (BytesRef term = e.next(); term != null; term = e.next()) {
			if (isDenied(term.utf8ToString(), principals)) {
				denied.add(BytesRef.deepCopyOf(term));
			}
		}
		if (denied.isEmpty()) {
			return query;
		}
		return new BooleanQuery.Builder()
				.add(query, BooleanClause.Occur.MUST)
				.add(new TermInSetQuery(FIELD, denied), BooleanClause.Occur.MUST_NOT)
				.build();
	}

}
