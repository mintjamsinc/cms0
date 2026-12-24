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


package org.mintjams.rt.cms.internal.graphql;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.mintjams.rt.cms.internal.extensions.FolderExtensions;

/**
 * Reads the {@code extensions.new-file} map of a Webtop {@code app.yml} into
 * the {@code AppNewFile} list of the {@code App} type: the file types the app
 * adds to "New File" of the Content Browser and the desktop. Shared by
 * {@link QueryExecutor} and the platform wiring, which both build App nodes.
 *
 * <pre>
 * extensions:
 *   new-file:
 *     sheet:
 *       title: Sheet
 *       extension: .sheet
 *       mimeType: application/vnd.mintjams.cms.sheet+json
 *       order: 30              # place in the list; without one, after those with
 *       module: new-file.js    # makes the content; without one the file is empty
 * </pre>
 *
 * An entry without a usable extension or MIME type is dropped. So is one
 * whose {@code module} is not a script inside the app directory: its files
 * would otherwise be made empty, which is not what the app asked for.
 */
public final class AppNewFiles {

	/** The key under {@code extensions} in {@code app.yml}. */
	public static final String KIND = "new-file";

	/** The place of a type that declares no {@code order}. */
	private static final int DEFAULT_ORDER = 1000;

	private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]*");
	/** One or more dotted parts: {@code .sheet}, {@code .min.js}. */
	private static final Pattern EXTENSION_PATTERN = Pattern.compile("(\\.[A-Za-z0-9_-]+)+");
	private static final Pattern MIME_TYPE_PATTERN = Pattern.compile("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+");

	private AppNewFiles() {}

	/** The file types of an {@code app.yml}, read from its {@code extensions.new-file}. */
	@SuppressWarnings("unchecked")
	public static List<Map<String, Object>> forApp(Map<String, Object> descriptor) {
		List<Map<String, Object>> types = new ArrayList<>();
		Object declared = FolderExtensions.declared(descriptor, KIND);
		if (!(declared instanceof Map)) {
			return types;
		}
		for (Map.Entry<?, ?> entry : ((Map<?, ?>) declared).entrySet()) {
			if (!(entry.getKey() instanceof String) || !IDENTIFIER_PATTERN.matcher((String) entry.getKey()).matches()
					|| !(entry.getValue() instanceof Map)) {
				continue;
			}
			Map<String, Object> value = (Map<String, Object>) entry.getValue();
			Object extension = value.get("extension");
			Object mimeType = value.get("mimeType");
			Object module = value.get("module");
			if (!(extension instanceof String) || !EXTENSION_PATTERN.matcher((String) extension).matches()
					|| !(mimeType instanceof String) || !MIME_TYPE_PATTERN.matcher((String) mimeType).matches()
					|| (module != null && !FolderExtensions.isModule(module))) {
				continue;
			}

			Map<String, Object> type = new LinkedHashMap<>();
			type.put("identifier", entry.getKey());
			type.put("title", value.get("title") instanceof String ? value.get("title") : null);
			type.put("extension", extension);
			type.put("mimeType", mimeType);
			type.put("order", value.get("order") instanceof Number ? ((Number) value.get("order")).intValue() : DEFAULT_ORDER);
			type.put("module", module);
			types.add(type);
		}
		return types;
	}

}
