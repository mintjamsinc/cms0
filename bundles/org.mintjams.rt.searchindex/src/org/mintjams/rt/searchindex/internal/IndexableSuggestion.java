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
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import org.apache.lucene.document.Document;
import org.apache.lucene.document.DoublePoint;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.IntPoint;
import org.apache.lucene.document.LongPoint;
import org.apache.lucene.document.SortedDocValuesField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.util.BytesRef;
import org.apache.tika.Tika;
import org.apache.tika.exception.ZeroByteFileException;
import org.apache.tika.metadata.Metadata;
import org.mintjams.searchindex.SearchIndex;
import org.mintjams.tools.collections.AdaptableList;
import org.mintjams.tools.lang.Strings;

public class IndexableSuggestion implements SearchIndex.Suggestion {

	// A Tika instance is thread-safe and reusable; share a single instance
	// instead of constructing one per suggestion during a bulk rebuild.
	private static final Tika TIKA = new Tika();

	private String fIdentifier;
	private String fPath;
	private String fName;
	private String fMimeType;
	private String fEncoding;
	private Long fSize;
	private java.util.Date fCreated;
	private String fCreatedBy;
	private java.util.Date fLastModified;
	private String fLastModifiedBy;
	private Object fContent;
	private final Map<String, List<Object>> fProperties = new HashMap<>();
	private String fSuggestion;
	private final List<String> fAuthorized = new ArrayList<>();
	private String fReadEntries;

	private IndexableSuggestion() {}

	public static IndexableSuggestion create(UnaryOperator<SearchIndex.Suggestion> op) {
		return (IndexableSuggestion) op.apply(new IndexableSuggestion());
	}

	@Override
	public SearchIndex.Suggestion setIdentifier(String identifier) {
		if (identifier == null) {
			throw new IllegalArgumentException("Identifier must not be null.");
		}
		fIdentifier = identifier;
		return this;
	}

	@Override
	public SearchIndex.Suggestion setPath(String path) {
		fPath = path;
		if (Strings.isEmpty(fPath) || fPath.equals("/")) {
			fName = "";
		} else {
			fName = fPath.substring(fPath.lastIndexOf("/") + 1);
		}
		return this;
	}

	@Override
	public SearchIndex.Suggestion setMimeType(String mimeType) {
		fMimeType = mimeType;
		return this;
	}

	@Override
	public SearchIndex.Suggestion setEncoding(String encoding) {
		fEncoding = encoding;
		return this;
	}

	@Override
	public SearchIndex.Suggestion setSize(long size) {
		if (size < 0) {
			throw new IllegalArgumentException("Invalid document size: " + size);
		}

		fSize = size;
		return this;
	}

	@Override
	public SearchIndex.Suggestion setCreated(Date created) {
		fCreated = created;
		return this;
	}

	@Override
	public SearchIndex.Suggestion setCreatedBy(String createdBy) {
		fCreatedBy = createdBy;
		return this;
	}

	@Override
	public SearchIndex.Suggestion setLastModified(Date lastModified) {
		fLastModified = lastModified;
		return this;
	}

	@Override
	public SearchIndex.Suggestion setLastModifiedBy(String lastModifiedBy) {
		fLastModifiedBy = lastModifiedBy;
		return this;
	}

	@Override
	public SearchIndex.Suggestion setContent(String text) {
		fContent = text;
		return this;
	}

	@Override
	public SearchIndex.Suggestion setContent(Path path) {
		fContent = path;
		return this;
	}

	@Override
	public SearchIndex.Suggestion setContent(InputStream stream) {
		fContent = stream;
		return this;
	}

	@Override
	public SearchIndex.Suggestion addProperty(String name, String value) {
		property(name, value);
		return this;
	}

	@Override
	public SearchIndex.Suggestion addProperty(String name, BigDecimal value) {
		property(name, value);
		return this;
	}

	@Override
	public SearchIndex.Suggestion addProperty(String name, Date value) {
		property(name, value);
		return this;
	}

	@Override
	public SearchIndex.Suggestion addProperty(String name, Calendar value) {
		property(name, value);
		return this;
	}

	@Override
	public SearchIndex.Suggestion addProperty(String name, boolean value) {
		property(name, value);
		return this;
	}

	@Override
	public SearchIndex.Suggestion removeProperty(String name) {
		fProperties.remove(name);
		return this;
	}

	@Override
	public SearchIndex.Suggestion setSuggestion(String suggestion) {
		if (Strings.isEmpty(suggestion)) {
			throw new IllegalArgumentException("Suggestion must not be null or empty.");
		}
		fSuggestion = suggestion;
		return this;
	}

	@Override
	public SearchIndex.Suggestion addAuthorized(String... names) {
		if (names == null) {
			return this;
		}

		for (String name : names) {
			if (!fAuthorized.contains(name)) {
				fAuthorized.add(name);
			}
		}
		return this;
	}

	@Override
	public SearchIndex.Suggestion removeAuthorized(String name) {
		fAuthorized.remove(name);
		return this;
	}

	@Override
	public SearchIndex.Suggestion setReadEntries(String... entries) {
		fReadEntries = ReadEntries.toTerm(entries);
		return this;
	}

	/**
	 * Builds the Lucene document, or returns {@code null} when the suggestion
	 * is too long to be one term.
	 *
	 * @param schema the kinds of the fields the index already has
	 * @param kinds  receives the kind of each property the document indexes,
	 *               to be recorded in the schema once the writer took it
	 */
	public org.apache.lucene.document.Document asLuceneDocument(FieldSchema schema, Map<String, FieldSchema.Kind> kinds) throws IOException {
		if (!FieldSchema.fitsTerm(fSuggestion)) {
			Activator.getLogger(getClass()).warn("A suggestion of " + fPath + " (" + fIdentifier + ") is longer than "
					+ IndexWriter.MAX_TERM_LENGTH + " bytes, and is left out.");
			return null;
		}

		Document doc = new Document();
		StringBuilder fulltext = new StringBuilder();
		final int maxLength = Activator.getMaxContentLength();
		doc.add(new StringField("_identifier", fIdentifier, Field.Store.YES));

		appendBounded(fulltext, getContentAsString(), maxLength);

		List<String> leftOut = new ArrayList<>();
		for (Map.Entry<String, List<Object>> e : fProperties.entrySet()) {
			String name = e.getKey();
			addField(doc, name, e.getValue(), fulltext, maxLength, schema, kinds, leftOut);
			doc.add(new StringField("_properties", name, Field.Store.NO));
		}
		if (!leftOut.isEmpty()) {
			Activator.getLogger(getClass()).warn("Not all of the properties of a suggestion of " + fPath + " (" + fIdentifier
					+ ") could be indexed as they are: " + String.join("; ", leftOut) + ".");
		}

		if (fPath != null) {
			doc.add(new StringField("_path", fPath, Field.Store.NO));
			fulltext.append("\n").append(fPath);

			if (Strings.isNotEmpty(fPath) && !fPath.equals("/")) {
				String parentPath = fPath;
				int idx = parentPath.lastIndexOf("/");
				if (idx >= 0) {
					parentPath = parentPath.substring(0, idx);
				} else {
					parentPath = "";
				}
				doc.add(new StringField("_parentPath", parentPath, Field.Store.NO));
			}

			if (Strings.isEmpty(fPath) || fPath.equals("/")) {
				doc.add(new LongPoint("_depth", 0));
			} else {
				long depth = fPath.split("\\/").length - 1;
				doc.add(new LongPoint("_depth", depth));
			}
		}

		if (fName != null) {
			doc.add(new StringField("_name", fName, Field.Store.NO));
			fulltext.append("\n").append(fName);
		}

		if (fMimeType != null) {
			String mimeType = Strings.defaultIfEmpty(fMimeType, "application/octet-stream");
			doc.add(new StringField("_mimeType", mimeType, Field.Store.NO));
			fulltext.append("\n").append(mimeType);
		}

		if (fEncoding != null) {
			doc.add(new StringField("_encoding", fEncoding, Field.Store.NO));
			fulltext.append("\n").append(Strings.defaultIfEmpty(fEncoding, StandardCharsets.UTF_8.toString()));
		}

		if (fSize != null) {
			long value = fSize.longValue();
			doc.add(new LongPoint("_size", value));
		}

		if (fCreated != null) {
			long value = fCreated.getTime();
			doc.add(new LongPoint("_created", value));
		}

		if (fCreatedBy != null) {
			doc.add(new StringField("_createdBy", fCreatedBy, Field.Store.NO));
			fulltext.append("\n").append(Strings.defaultIfEmpty(fCreatedBy, StandardCharsets.UTF_8.toString()));
		}

		if (fLastModified != null) {
			long value = fLastModified.getTime();
			doc.add(new LongPoint("_lastModified", value));
		}

		if (fLastModifiedBy != null) {
			doc.add(new StringField("_lastModifiedBy", fLastModifiedBy, Field.Store.NO));
			fulltext.append("\n").append(Strings.defaultIfEmpty(fLastModifiedBy, StandardCharsets.UTF_8.toString()));
		}

		doc.add(new TextField("_fulltext", fulltext.toString(), Field.Store.NO));

		doc.add(new StringField("_suggestion", fSuggestion, Field.Store.YES));
		doc.add(new SortedDocValuesField("_suggestion", new BytesRef(fSuggestion)));
		for (String s : fSuggestion.split("\\s")) {
			if (Strings.isEmpty(s)) {
				continue;
			}
			doc.add(new TextField("_completion", s.trim(), Field.Store.NO));
		}

		for (String e : fAuthorized) {
			doc.add(new StringField("_authorized", e, Field.Store.NO));
		}
		if (fReadEntries != null) {
			doc.add(new StringField(ReadEntries.FIELD, fReadEntries, Field.Store.NO));
		}

		return doc;
	}

	private SearchIndex.Suggestion property(String name, Object value) {
		validate(name, value);
		List<Object> values = fProperties.get(name);
		if (values == null) {
			values = new ArrayList<>();
			fProperties.put(name, values);
		}
		values.add(value);
		return this;
	}

	private void validate(String name, Object value) {
		if (name == null) {
			throw new IllegalArgumentException("Name must not be null.");
		}
		if (name.startsWith("_")) {
			throw new IllegalArgumentException("Reserved property name: " + name);
		}
		if (value == null) {
			throw new IllegalArgumentException("Value must not be null.");
		}
	}

	String _contentString;
	private String getContentAsString() throws IOException {
		if (_contentString == null) {
			_contentString = "";
			final int maxLength = Activator.getMaxContentLength();
			try {
				do {
					if (fContent == null) {
						break;
					}

					String mimeType = Strings.defaultString(fMimeType).toLowerCase();
					if (mimeType.startsWith("image/") || mimeType.startsWith("video/") || mimeType.startsWith("audio/")) {
						break;
					}

					// A String is already in memory; just bound how much of it is
					// indexed so an oversized value cannot dominate the heap.
					if (fContent instanceof String) {
						_contentString = truncate((String) fContent, maxLength);
						break;
					}

					// text/* resources are decoded directly with their declared
					// charset; everything else is handed to Tika for text
					// extraction. Both are bounded to maxLength characters so a
					// single huge resource (a minified bundle, a source map, a large
					// log) is never fully materialised in memory.
					if (fContent instanceof Path) {
						Path path = (Path) fContent;
						try {
							if (Files.size(path) == 0) {
								break;
							}

							if (mimeType.startsWith("text/")) {
								try (Reader reader = newContentReader(Files.newInputStream(path))) {
									_contentString = readBounded(reader, maxLength);
								}
							} else {
								try (InputStream in = Files.newInputStream(path)) {
									_contentString = Strings.defaultString(TIKA.parseToString(in, new Metadata(), maxLength));
								}
							}
						} catch (ZeroByteFileException ex) {
							_contentString = "";
						} catch (Throwable ex) {
							warnExtractionFailed(ex);
						}
						break;
					}

					if (fContent instanceof InputStream) {
						try {
							if (mimeType.startsWith("text/")) {
								try (Reader reader = newContentReader((InputStream) fContent)) {
									_contentString = readBounded(reader, maxLength);
								}
							} else {
								try (InputStream in = (InputStream) fContent) {
									_contentString = Strings.defaultString(TIKA.parseToString(in, new Metadata(), maxLength));
								}
							}
						} catch (ZeroByteFileException ex) {
							_contentString = "";
						} catch (Throwable ex) {
							warnExtractionFailed(ex);
						}
						break;
					}
				} while (false);
			} finally {
				// Release the (possibly large) content source now that the bounded
				// text has been extracted, so it is not kept reachable for the whole
				// lifetime of this suggestion while the Lucene document is built.
				fContent = null;
			}
		}

		return _contentString;
	}

	// A failed extraction leaves only the text empty: the document is indexed
	// with every other field, and the indexing goes on.
	private void warnExtractionFailed(Throwable ex) {
		Activator.getLogger(getClass()).warn("The text of " + fPath + " (" + fIdentifier + ", " + fMimeType
				+ ") could not be extracted; it is indexed without its text.", ex);
	}

	private Charset charset() {
		if (Strings.isNotEmpty(fEncoding)) {
			try {
				return Charset.forName(fEncoding);
			} catch (Throwable ignore) {}
		}
		return StandardCharsets.UTF_8;
	}

	// Decodes bytes leniently (malformed or unmappable input is replaced rather
	// than throwing) so indexing a text resource never fails on a stray byte,
	// matching the tolerance of the previous String/Tika based extraction.
	private Reader newContentReader(InputStream in) {
		CharsetDecoder decoder = charset().newDecoder()
				.onMalformedInput(CodingErrorAction.REPLACE)
				.onUnmappableCharacter(CodingErrorAction.REPLACE);
		return new InputStreamReader(in, decoder);
	}

	private static String truncate(String value, int maxLength) {
		if (value == null) {
			return "";
		}
		if (value.length() <= maxLength) {
			return value;
		}
		return value.substring(0, maxLength);
	}

	private static String readBounded(Reader reader, int maxLength) throws IOException {
		int chunk = Math.min(maxLength, 8192);
		char[] buffer = new char[chunk];
		StringBuilder sb = new StringBuilder(chunk);
		int remaining = maxLength;
		while (remaining > 0) {
			int n = reader.read(buffer, 0, Math.min(buffer.length, remaining));
			if (n < 0) {
				break;
			}
			sb.append(buffer, 0, n);
			remaining -= n;
		}
		return sb.toString();
	}

	// Appends text to the shared _fulltext buffer without letting it grow past
	// maxLength characters, so neither the document body nor an oversized property
	// value can inflate the buffer (and the Lucene field built from it) without
	// bound. Once the budget is spent further appends are no-ops.
	private static void appendBounded(StringBuilder fulltext, String text, int maxLength) {
		if (text == null || text.isEmpty()) {
			return;
		}
		int remaining = maxLength - fulltext.length();
		if (remaining <= 0) {
			return;
		}
		fulltext.append(text, 0, Math.min(text.length(), remaining));
	}

	/**
	 * Adds the values of one property. A value whose kind is not the one the
	 * index has for the name is left out, and so is the exact-match term of a
	 * string too long for it (the string is still in the full text): Lucene
	 * would refuse the whole document, every time it is written. What is left
	 * out is added to {@code leftOut} for the log.
	 */
	private void addField(org.apache.lucene.document.Document doc, String name, List<Object> values, StringBuilder fulltext,
			int maxLength, FieldSchema schema, Map<String, FieldSchema.Kind> kinds, List<String> leftOut) {
		boolean refused = false;
		boolean tooLongForTerm = false;
		for (int i = 0; i < values.size(); i++) {
			Object value = values.get(i);
			AdaptableList<Object> v = AdaptableList.<Object>newBuilder().add(value).build();

			FieldSchema.Kind kind = kindOf(value);
			if (kind == null) {
				continue;
			}
			FieldSchema.Kind expected = kinds.get(name);
			if (expected == null) {
				expected = schema.get(name);
			}
			if (expected != null && expected != kind) {
				if (!refused) {
					leftOut.add("'" + name + "' is " + kind + " here and " + expected + " in the search index, and is left out");
					refused = true;
				}
				if (kind == FieldSchema.Kind.STRING) {
					appendBounded(fulltext, "\n", maxLength);
					appendBounded(fulltext, v.getString(0), maxLength);
				}
				continue;
			}

			if (value instanceof String) {
				appendBounded(fulltext, "\n", maxLength);
				appendBounded(fulltext, v.getString(0), maxLength);
				if (!FieldSchema.fitsTerm(v.getString(0))) {
					tooLongForTerm = true;
					continue;
				}
				kinds.putIfAbsent(name, kind);
				doc.add(new StringField(name, v.getString(0), Field.Store.NO));
				continue;
			}

			kinds.putIfAbsent(name, kind);

			if (value instanceof BigDecimal) {
				doc.add(new DoublePoint(name, v.getDouble(0)));
				continue;
			}

			if (value instanceof java.util.Date || value instanceof Calendar) {
				doc.add(new LongPoint(name, v.getDate(0).getTime()));
				continue;
			}

			if (value instanceof Boolean) {
				doc.add(new IntPoint(name, v.getBoolean(0) ? 1 : 0));
				continue;
			}
		}
		if (tooLongForTerm) {
			leftOut.add("a value of '" + name + "' is longer than " + IndexWriter.MAX_TERM_LENGTH
					+ " bytes, and is searchable as text only");
		}
	}

	private static FieldSchema.Kind kindOf(Object value) {
		if (value instanceof String) {
			return FieldSchema.Kind.STRING;
		}
		if (value instanceof BigDecimal || value instanceof java.util.Date || value instanceof Calendar) {
			return FieldSchema.Kind.NUMBER;
		}
		if (value instanceof Boolean) {
			return FieldSchema.Kind.BOOLEAN;
		}
		return null;
	}

}
