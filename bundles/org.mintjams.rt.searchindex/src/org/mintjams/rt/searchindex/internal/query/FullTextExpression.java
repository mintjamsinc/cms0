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
import java.util.ArrayList;
import java.util.List;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;

/**
 * The search text of {@code jcr:contains(., '...')}, read in the full-text
 * syntax of JCR 2.0 (6.7.19) and written as a Lucene query on one field.
 *
 * <ul>
 * <li>Terms separated by white space must all be in the document:
 * {@code invoice 2026} finds the documents that hold both.</li>
 * <li>{@code OR} (upper case, between two terms) takes either side; it binds
 * more loosely than the space: {@code a b OR c} is (a and b) or c.</li>
 * <li>A leading {@code -} excludes a term: {@code invoice -draft}.</li>
 * <li>Double quotes keep words together as a phrase: {@code "Web design"}.</li>
 * <li>A backslash takes the next character as it is: {@code \-1}, {@code \"}.</li>
 * </ul>
 *
 * <p>Every term is searched as a phrase of the tokens the analyzer makes of
 * it. A term the analyzer splits (書き直した, 社内VPN証明書, cms:lock) is found
 * where its parts stand together, as the person wrote it, rather than wherever
 * any one of its parts appears.
 *
 * <p>A term the analyzer drops entirely (a stop word such as これ, a lone
 * punctuation mark) is left out, as the query parser leaves it out: it asks
 * nothing of the document, so 規則 について finds what 規則 finds. A group left
 * with nothing drops out of the OR, and a text left with nothing becomes an
 * empty phrase, which the parser drops from the clause around it; the statement
 * decides what a search with no word at all finds (see JcrXPathQuery).
 *
 * <p>{@code OR} where it has no term on one side (at the start, at the end,
 * twice in a row) is the word "OR".
 */
final class FullTextExpression {

	private FullTextExpression() {
	}

	private static final class Term {
		final String text;
		final boolean excluded;
		final boolean operator;

		Term(String text, boolean excluded, boolean operator) {
			this.text = text;
			this.excluded = excluded;
			this.operator = operator;
		}
	}

	/** A search text written as a Lucene query. */
	static final class Compiled {
		/** The query (StandardQueryParser syntax), in parentheses. */
		final String query;
		/** Whether any term of the text has a word in it. */
		final boolean searchable;

		Compiled(String query, boolean searchable) {
			this.query = query;
			this.searchable = searchable;
		}
	}

	/**
	 * The Lucene query on {@code field} for the search text; null when the text
	 * holds no term. The analyzer is the one the query is parsed with; terms it
	 * makes no token of are left out. Without one (null) every term is kept.
	 */
	static Compiled toLucene(String field, String text, Analyzer analyzer) {
		List<List<Term>> groups = group(read(text));
		if (groups.isEmpty()) {
			return null;
		}

		List<String> alternatives = new ArrayList<>();
		for (List<Term> terms : groups) {
			List<String> required = new ArrayList<>();
			List<String> excluded = new ArrayList<>();
			for (Term term : terms) {
				if (analyzer != null && !hasTokens(analyzer, field, term.text)) {
					continue;
				}
				String clause = field + ":" + phrase(term.text);
				if (term.excluded) {
					excluded.add(clause);
				} else {
					required.add(clause);
				}
			}

			if (required.isEmpty() && excluded.isEmpty()) {
				continue;
			}

			StringBuilder buf = new StringBuilder("(");
			if (required.isEmpty()) {
				// A group of exclusions alone matches nothing in Lucene; anchor it
				// on every document, as not(...) is.
				buf.append("*:*");
			} else {
				buf.append(String.join(" AND ", required));
			}
			for (String clause : excluded) {
				buf.append(" AND NOT(").append(clause).append(")");
			}
			buf.append(")");
			alternatives.add(buf.toString());
		}

		if (alternatives.isEmpty()) {
			return new Compiled("(" + field + ":\"\")", false);
		}
		if (alternatives.size() == 1) {
			return new Compiled(alternatives.get(0), true);
		}
		return new Compiled("(" + String.join(" OR ", alternatives) + ")", true);
	}

	/** The terms and OR operators of the text, in order. */
	private static List<Term> read(String text) {
		List<Term> terms = new ArrayList<>();
		char[] chars = text.toCharArray();
		int i = 0;
		while (i < chars.length) {
			if (Character.isWhitespace(chars[i])) {
				i++;
				continue;
			}

			boolean excluded = false;
			if (chars[i] == '-' && i + 1 < chars.length && !Character.isWhitespace(chars[i + 1])) {
				excluded = true;
				i++;
			}

			StringBuilder word = new StringBuilder();
			boolean literal = false;
			if (chars[i] == '"') {
				// A phrase: to the next unescaped quote, or to the end.
				literal = true;
				for (i++; i < chars.length; i++) {
					char c = chars[i];
					if (c == '\\' && i + 1 < chars.length) {
						word.append(chars[++i]);
						continue;
					}
					if (c == '"') {
						i++;
						break;
					}
					word.append(c);
				}
			} else {
				for (; i < chars.length && !Character.isWhitespace(chars[i]); i++) {
					char c = chars[i];
					if (c == '\\' && i + 1 < chars.length) {
						word.append(chars[++i]);
						literal = true;
						continue;
					}
					word.append(c);
				}
			}

			String value = word.toString();
			if (value.trim().isEmpty()) {
				continue;
			}
			boolean operator = !literal && !excluded && value.equals("OR");
			terms.add(new Term(value, excluded, operator));
		}
		return terms;
	}

	/**
	 * Splits the terms at the OR operators. An OR without a term on both sides
	 * is taken as the word.
	 */
	private static List<List<Term>> group(List<Term> terms) {
		List<List<Term>> groups = new ArrayList<>();
		List<Term> current = new ArrayList<>();
		for (int i = 0; i < terms.size(); i++) {
			Term term = terms.get(i);
			if (term.operator) {
				boolean termBefore = !current.isEmpty();
				boolean termAfter = i + 1 < terms.size() && !terms.get(i + 1).operator;
				if (termBefore && termAfter) {
					groups.add(current);
					current = new ArrayList<>();
					continue;
				}
				term = new Term(term.text, false, false);
			}
			current.add(term);
		}
		if (!current.isEmpty()) {
			groups.add(current);
		}
		return groups;
	}

	/** Whether the analyzer makes at least one token of the text. */
	private static boolean hasTokens(Analyzer analyzer, String field, String text) {
		try (TokenStream stream = analyzer.tokenStream(field, text)) {
			stream.reset();
			boolean found = false;
			while (stream.incrementToken()) {
				found = true;
			}
			stream.end();
			return found;
		} catch (IOException ex) {
			// Keep the term: the parser analyzes it again and reports the failure.
			return true;
		}
	}

	/** A phrase of the query syntax: the text in double quotes, its quotes and backslashes escaped. */
	private static String phrase(String text) {
		StringBuilder buf = new StringBuilder("\"");
		for (char c : text.toCharArray()) {
			if (c == '"' || c == '\\') {
				buf.append('\\');
			}
			buf.append(c);
		}
		return buf.append('"').toString();
	}

}
