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
import org.apache.lucene.document.SortedNumericDocValuesField;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.facet.FacetField;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.NumericUtils;
import org.apache.tika.Tika;
import org.apache.tika.exception.ZeroByteFileException;
import org.apache.tika.metadata.Metadata;
import org.mintjams.searchindex.SearchIndex;
import org.mintjams.tools.collections.AdaptableList;
import org.mintjams.tools.lang.Strings;

public class IndexableDocument implements SearchIndex.Document {

	// A Tika instance is thread-safe and reusable; constructing one per document
	// (as the rebuild once did, thousands of times) needlessly reloaded the
	// parser/detector registry every time. Share a single instance instead.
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
	private boolean fStored;
	private final List<String> fAuthorized = new ArrayList<>();
	private String fReadEntries;
	private final List<String> fMultiValuedDimensions = new ArrayList<>();

	private IndexableDocument() {}

	public static IndexableDocument create(UnaryOperator<SearchIndex.Document> op) {
		return (IndexableDocument) op.apply(new IndexableDocument());
	}

	@Override
	public SearchIndex.Document setIdentifier(String identifier) {
		if (identifier == null) {
			throw new IllegalArgumentException("Identifier must not be null.");
		}
		fIdentifier = identifier;
		return this;
	}

	@Override
	public SearchIndex.Document setPath(String path) {
		fPath = path;
		if (Strings.isEmpty(fPath) || fPath.equals("/")) {
			fName = "";
		} else {
			fName = fPath.substring(fPath.lastIndexOf("/") + 1);
		}
		return this;
	}

	@Override
	public SearchIndex.Document setMimeType(String mimeType) {
		fMimeType = mimeType;
		return this;
	}

	@Override
	public SearchIndex.Document setEncoding(String encoding) {
		fEncoding = encoding;
		return this;
	}

	@Override
	public SearchIndex.Document setSize(long size) {
		if (size < 0) {
			throw new IllegalArgumentException("Invalid document size: " + size);
		}

		fSize = size;
		return this;
	}

	@Override
	public SearchIndex.Document setCreated(Date created) {
		fCreated = created;
		return this;
	}

	@Override
	public SearchIndex.Document setCreatedBy(String createdBy) {
		fCreatedBy = createdBy;
		return this;
	}

	@Override
	public SearchIndex.Document setLastModified(Date lastModified) {
		fLastModified = lastModified;
		return this;
	}

	@Override
	public SearchIndex.Document setLastModifiedBy(String lastModifiedBy) {
		fLastModifiedBy = lastModifiedBy;
		return this;
	}

	@Override
	public SearchIndex.Document setContent(String text) {
		fContent = text;
		return this;
	}

	@Override
	public SearchIndex.Document setContent(Path path) {
		fContent = path;
		return this;
	}

	@Override
	public SearchIndex.Document setContent(InputStream stream) {
		fContent = stream;
		return this;
	}

	@Override
	public SearchIndex.Document addProperty(String name, String value) {
		property(name, value);
		return this;
	}

	@Override
	public SearchIndex.Document addProperty(String name, BigDecimal value) {
		property(name, value);
		return this;
	}

	@Override
	public SearchIndex.Document addProperty(String name, Date value) {
		property(name, value);
		return this;
	}

	@Override
	public SearchIndex.Document addProperty(String name, Calendar value) {
		property(name, value);
		return this;
	}

	@Override
	public SearchIndex.Document addProperty(String name, boolean value) {
		property(name, value);
		return this;
	}

	@Override
	public SearchIndex.Document removeProperty(String name) {
		fProperties.remove(name);
		return this;
	}

	@Override
	public SearchIndex.Document setStored(boolean stored) {
		fStored = stored;
		return this;
	}

	@Override
	public SearchIndex.Document addAuthorized(String... names) {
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
	public SearchIndex.Document removeAuthorized(String name) {
		fAuthorized.remove(name);
		return this;
	}

	@Override
	public SearchIndex.Document setReadEntries(String... entries) {
		fReadEntries = ReadEntries.toTerm(entries);
		return this;
	}

	/**
	 * Builds the Lucene document.
	 *
	 * @param schema the kinds of the fields the index already has
	 * @param kinds  receives the kind of each property the document indexes,
	 *               to be recorded in the schema once the writer took it
	 */
	public org.apache.lucene.document.Document asLuceneDocument(FieldSchema schema, Map<String, FieldSchema.Kind> kinds) throws IOException {
		Document doc = new Document();
		StringBuilder fulltext = new StringBuilder();
		final int maxLength = Activator.getMaxContentLength();
		doc.add(new StringField("_identifier", fIdentifier, Field.Store.YES));
		doc.add(new SortedDocValuesField("_identifier", new BytesRef(fIdentifier)));

		appendBounded(fulltext, getContentAsString(), maxLength);

		List<String> leftOut = new ArrayList<>();
		for (Map.Entry<String, List<Object>> e : fProperties.entrySet()) {
			String name = e.getKey();
			addField(doc, name, e.getValue(), fulltext, maxLength, schema, kinds, leftOut);
			doc.add(new StringField("_properties", name, Field.Store.NO));
		}
		if (!leftOut.isEmpty()) {
			Activator.getLogger(getClass()).warn("Not all of the properties of " + fPath + " (" + fIdentifier
					+ ") could be indexed as they are: " + String.join("; ", leftOut) + ".");
		}

		if (fPath != null) {
			doc.add(new StringField("_path", fPath, Field.Store.NO));
			doc.add(new SortedDocValuesField("_path", new BytesRef(fPath)));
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
				doc.add(new SortedNumericDocValuesField("_depth", 0));
			} else {
				long depth = fPath.split("\\/").length - 1;
				doc.add(new LongPoint("_depth", depth));
				doc.add(new SortedNumericDocValuesField("_depth", depth));
			}
		}

		if (fName != null) {
			doc.add(new StringField("_name", fName, Field.Store.NO));
			doc.add(new SortedDocValuesField("_name", new BytesRef(fName)));
			fulltext.append("\n").append(fName);
		}

		// The string-valued internal fields carry a FacetField as well, so a count
		// facet works on a built-in property exactly as it does on an ordinary
		// string property: a query resolves jcr:mimeType (with or without the
		// leading "@") to _mimeType, and for jcr:createdBy and jcr:lastModifiedBy
		// these fields are the only place the value is indexed at all, since
		// JournalObserver keeps them out of the generic property loop. The
		// high-cardinality fields (_path, _name, _identifier) deliberately get
		// none: a facet over them would be a taxonomy the size of the repository.
		if (fMimeType != null) {
			String mimeType = Strings.defaultIfEmpty(fMimeType, "application/octet-stream");
			doc.add(new StringField("_mimeType", mimeType, Field.Store.NO));
			doc.add(new SortedDocValuesField("_mimeType", new BytesRef(mimeType)));
			doc.add(new FacetField("_mimeType", mimeType));
			fulltext.append("\n").append(mimeType);
		}

		if (fEncoding != null) {
			doc.add(new StringField("_encoding", fEncoding, Field.Store.NO));
			doc.add(new SortedDocValuesField("_encoding", new BytesRef(fEncoding)));
			if (Strings.isNotEmpty(fEncoding)) {
				doc.add(new FacetField("_encoding", fEncoding));
			}
			fulltext.append("\n").append(Strings.defaultIfEmpty(fEncoding, StandardCharsets.UTF_8.toString()));
		}

		if (fSize != null) {
			long value = fSize.longValue();
			doc.add(new LongPoint("_size", value));
			doc.add(new SortedNumericDocValuesField("_size", value));
		}

		if (fCreated != null) {
			long value = fCreated.getTime();
			doc.add(new LongPoint("_created", value));
			doc.add(new SortedNumericDocValuesField("_created", value));
		}

		if (fCreatedBy != null) {
			doc.add(new StringField("_createdBy", fCreatedBy, Field.Store.NO));
			doc.add(new SortedDocValuesField("_createdBy", new BytesRef(fCreatedBy)));
			if (Strings.isNotEmpty(fCreatedBy)) {
				doc.add(new FacetField("_createdBy", fCreatedBy));
			}
			fulltext.append("\n").append(Strings.defaultIfEmpty(fCreatedBy, StandardCharsets.UTF_8.toString()));
		}

		if (fLastModified != null) {
			long value = fLastModified.getTime();
			doc.add(new LongPoint("_lastModified", value));
			doc.add(new SortedNumericDocValuesField("_lastModified", value));
		}

		if (fLastModifiedBy != null) {
			doc.add(new StringField("_lastModifiedBy", fLastModifiedBy, Field.Store.NO));
			doc.add(new SortedDocValuesField("_lastModifiedBy", new BytesRef(fLastModifiedBy)));
			if (Strings.isNotEmpty(fLastModifiedBy)) {
				doc.add(new FacetField("_lastModifiedBy", fLastModifiedBy));
			}
			fulltext.append("\n").append(Strings.defaultIfEmpty(fLastModifiedBy, StandardCharsets.UTF_8.toString()));
		}

		doc.add(new TextField("_fulltext", fulltext.toString(), Field.Store.NO));

		for (String e : fAuthorized) {
			doc.add(new StringField("_authorized", e, Field.Store.NO));
		}
		if (fReadEntries != null) {
			doc.add(new StringField(ReadEntries.FIELD, fReadEntries, Field.Store.NO));
		}

		return doc;
	}

	private SearchIndex.Document property(String name, Object value) {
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
				// lifetime of this document while the Lucene document is built.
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
	 * index has for the name is left out, and so is the exact-match term or the
	 * facet of a string too long for it (the string is still in the full
	 * text): Lucene would refuse the whole document, every time it is written.
	 * What is left out is added to {@code leftOut} for the log.
	 */
	private void addField(org.apache.lucene.document.Document doc, String name, List<Object> values, StringBuilder fulltext,
			int maxLength, FieldSchema schema, Map<String, FieldSchema.Kind> kinds, List<String> leftOut) {
		boolean sorted = false;
		boolean faceted = false;
		boolean refused = false;
		boolean tooLongForTerm = false;
		boolean tooLongForFacet = false;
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

			if (kind == FieldSchema.Kind.STRING) {
				String text = v.getString(0);
				appendBounded(fulltext, "\n", maxLength);
				appendBounded(fulltext, text, maxLength);
				if (!FieldSchema.fitsTerm(text)) {
					tooLongForTerm = true;
					continue;
				}
				kinds.putIfAbsent(name, kind);
				doc.add(new StringField(name, text, fStored ? Field.Store.YES : Field.Store.NO));
				// One sorted doc value per document, from the first value
				// that is indexed: every document that has the field must
				// have it.
				if (!sorted) {
					doc.add(new SortedDocValuesField(name, new BytesRef(text)));
					sorted = true;
				}
				if (Strings.isNotEmpty(text)) {
					if (!FieldSchema.fitsFacet(name, text)) {
						tooLongForFacet = true;
						continue;
					}
					doc.add(new FacetField(name, text));
					if (faceted) {
						fMultiValuedDimensions.add(name);
					}
					faceted = true;
				}
				continue;
			}

			kinds.putIfAbsent(name, kind);

			// Numeric, date and boolean values all index every value into the
			// field's SortedNumericDocValues (the field type supports multiple
			// values per document), so range facets, sorting and the statistical
			// aggregations see the complete value set of a multi-valued
			// property, consistent with the point fields used for searching.
			// Sorting on a multi-valued property uses the minimum value
			// (SortedNumericSortField's default selector). Documents indexed
			// before this change carry only their first value; re-index to
			// pick up the rest.
			if (value instanceof Number) {
				doc.add(new DoublePoint(name, v.getDouble(0)));
				doc.add(new SortedNumericDocValuesField(name, NumericUtils.doubleToSortableLong(v.getDouble(0))));
				if (fStored) {
					doc.add(new StoredField(name, v.getString(0)));
				}
				continue;
			}

			if (value instanceof java.util.Date || value instanceof Calendar) {
				doc.add(new LongPoint(name, v.getDate(0).getTime()));
				doc.add(new SortedNumericDocValuesField(name, v.getDate(0).getTime()));
				if (fStored) {
					doc.add(new StoredField(name, v.getString(0)));
				}
				continue;
			}

			if (value instanceof Boolean) {
				doc.add(new IntPoint(name, v.getBoolean(0) ? 1 : 0));
				doc.add(new SortedNumericDocValuesField(name, v.getBoolean(0) ? 1 : 0));
				if (fStored) {
					doc.add(new StoredField(name, v.getString(0)));
				}
				continue;
			}
		}
		if (tooLongForTerm) {
			leftOut.add("a value of '" + name + "' is longer than " + IndexWriter.MAX_TERM_LENGTH
					+ " bytes, and is searchable as text only");
		} else if (tooLongForFacet) {
			leftOut.add("a value of '" + name + "' is too long for a facet, and is left out of the facets");
		}
	}

	private static FieldSchema.Kind kindOf(Object value) {
		if (value instanceof String) {
			return FieldSchema.Kind.STRING;
		}
		if (value instanceof Number || value instanceof java.util.Date || value instanceof Calendar) {
			return FieldSchema.Kind.NUMBER;
		}
		if (value instanceof Boolean) {
			return FieldSchema.Kind.BOOLEAN;
		}
		return null;
	}

	public String[] getMultiValuedDimensions() {
		return fMultiValuedDimensions.toArray(String[]::new);
	}

}
