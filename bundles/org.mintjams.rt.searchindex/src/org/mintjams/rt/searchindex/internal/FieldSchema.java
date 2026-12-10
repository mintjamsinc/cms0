/*
 * Copyright (c) 2026 MintJams Inc.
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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.lucene.facet.taxonomy.FacetLabel;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.FieldInfo;
import org.apache.lucene.index.FieldInfos;
import org.apache.lucene.index.IndexOptions;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.util.BytesRef;

/**
 * The kind of Lucene field each property name has in one index, and the
 * limits Lucene puts on a value.
 *
 * <p>Lucene keeps one structure per field name across an index: the first
 * document that has a field decides it, and a document that gives the name
 * another structure is refused, every time it is written. A property is
 * therefore indexed with the kind the index already has for its name, and a
 * value of another kind is left out of the document (with a warning) rather
 * than costing the whole document its entry.
 */
final class FieldSchema {

	/** What a property value becomes in the index. */
	enum Kind {
		/** A string: an exact-match term, with sorted doc values. */
		STRING("a string"),
		/** A number or a date: an eight-byte point, with sorted numeric doc values. */
		NUMBER("a number or a date"),
		/** A boolean: a four-byte point, with sorted numeric doc values. */
		BOOLEAN("a boolean");

		private final String fDescription;

		private Kind(String description) {
			fDescription = description;
		}

		@Override
		public String toString() {
			return fDescription;
		}
	}

	private final Map<String, Kind> fKinds = new ConcurrentHashMap<>();

	private FieldSchema() {}

	/** Reads the kinds of the fields the writer's index already has, its buffered documents included. */
	static FieldSchema of(IndexWriter writer) throws IOException {
		FieldSchema schema = new FieldSchema();
		try (DirectoryReader reader = DirectoryReader.open(writer)) {
			for (FieldInfo info : FieldInfos.getMergedFieldInfos(reader)) {
				Kind kind = kindOf(info);
				if (kind != null) {
					schema.fKinds.put(info.getName(), kind);
				}
			}
		}
		return schema;
	}

	private static Kind kindOf(FieldInfo info) {
		if (info.getIndexOptions() != IndexOptions.NONE) {
			return Kind.STRING;
		}
		if (info.getPointDimensionCount() > 0) {
			return (info.getPointNumBytes() == Integer.BYTES) ? Kind.BOOLEAN : Kind.NUMBER;
		}
		return null;
	}

	/** The kind the index has for the name, or {@code null} when it has none yet. */
	Kind get(String name) {
		return fKinds.get(name);
	}

	/**
	 * Records the kinds of a document that the writer took. The first writer
	 * of a name wins, as it does in the index.
	 */
	void record(Map<String, Kind> kinds) {
		for (Map.Entry<String, Kind> e : kinds.entrySet()) {
			fKinds.putIfAbsent(e.getKey(), e.getValue());
		}
	}

	/** Whether the value fits in one term, or in one sorted doc value. */
	static boolean fitsTerm(String value) {
		return value.length() <= IndexWriter.MAX_TERM_LENGTH / 3
				|| new BytesRef(value).length <= IndexWriter.MAX_TERM_LENGTH;
	}

	/** Whether the value fits in a facet label of the dimension. */
	static boolean fitsFacet(String dimension, String value) {
		try {
			new FacetLabel(dimension, value);
			return true;
		} catch (IllegalArgumentException ex) {
			return false;
		}
	}

}
