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

/**
 * Reads the {@code extensions.widgets} map of a Webtop {@code app.yml} into
 * the {@code AppWidget} list of the {@code App} type. Shared by
 * {@link QueryExecutor} and the platform wiring, which both build App nodes.
 *
 * <pre>
 * extensions:
 *   widgets:
 *     note:
 *       title: Sticky Note
 *       entry: widget.html
 *       width: 240
 *       height: 220
 *       resizable: true
 *       minWidth: 160
 *       minHeight: 120
 *       multiple: true
 *       layer: desktop
 *       arrange: free      # or cell: put on the desktop grid
 *       cells:             # size on the grid, in cells
 *         width: 2
 *         height: 2
 *         minWidth: 1
 *         minHeight: 1
 *         maxWidth: 4
 *         maxHeight: 4
 * </pre>
 *
 * An entry without a usable {@code entry} page or size is dropped, so a
 * malformed descriptor never hands the shell a widget it cannot place. A
 * widget that declares {@code cells} may leave out the pixel {@code width}
 * and {@code height}: they are then the size of those cells on the grid at a
 * 16px rem, the size the widget gets when placed freely.
 */
public final class AppWidgets {

	/** The key under {@code extensions} in {@code app.yml}. */
	public static final String KIND = "widgets";

	/** A page inside the app directory: relative segments only, ending in .html. */
	private static final Pattern ENTRY_PATTERN = Pattern.compile("([A-Za-z0-9_-][A-Za-z0-9._-]*/)*[A-Za-z0-9_-][A-Za-z0-9._-]*\\.html");
	private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]*");
	private static final int MAX_SIZE = 1200;
	/** The most cells a widget may span either way. */
	private static final int MAX_CELLS = 8;
	/**
	 * The desktop grid in pixels at a 16px rem (webtop
	 * services/desktop-layout-store.ts DESKTOP_GRID): a 6.5rem cell pitch with
	 * a 0.5rem gap, so n cells span {@code n * 104 - 8} pixels.
	 */
	private static final int CELL_PITCH_PX = 104;
	private static final int CELL_GAP_PX = 8;

	private AppWidgets() {}

	/** The widgets of an {@code app.yml}, read from its {@code extensions.widgets}. */
	public static List<Map<String, Object>> forApp(Map<String, Object> descriptor) {
		return fromDescriptor(org.mintjams.rt.cms.internal.extensions.FolderExtensions.declared(descriptor, KIND));
	}

	@SuppressWarnings("unchecked")
	public static List<Map<String, Object>> fromDescriptor(Object widgetsObj) {
		List<Map<String, Object>> widgets = new ArrayList<>();
		if (!(widgetsObj instanceof Map)) {
			return widgets;
		}
		for (Map.Entry<String, Object> entry : ((Map<String, Object>) widgetsObj).entrySet()) {
			if (!(entry.getValue() instanceof Map)) {
				continue;
			}
			String identifier = entry.getKey();
			if (identifier == null || !IDENTIFIER_PATTERN.matcher(identifier).matches()) {
				continue;
			}
			Map<String, Object> value = (Map<String, Object>) entry.getValue();
			Object entryObj = value.get("entry");
			if (!(entryObj instanceof String) || !ENTRY_PATTERN.matcher((String) entryObj).matches()
					|| ((String) entryObj).contains("..")) {
				continue;
			}
			Map<String, Object> cells = asCells(value.get("cells"));
			Integer width = asSize(value.get("width"));
			Integer height = asSize(value.get("height"));
			if (width == null && cells != null) {
				width = cellsToPixels((Integer) cells.get("width"));
			}
			if (height == null && cells != null) {
				height = cellsToPixels((Integer) cells.get("height"));
			}
			if (width == null || height == null) {
				continue;
			}

			Map<String, Object> widget = new LinkedHashMap<>();
			widget.put("identifier", identifier);
			widget.put("title", value.get("title") instanceof String ? value.get("title") : null);
			widget.put("entry", entryObj);
			widget.put("width", width);
			widget.put("height", height);
			widget.put("minWidth", asSize(value.get("minWidth")));
			widget.put("minHeight", asSize(value.get("minHeight")));
			widget.put("resizable", asBoolean(value.get("resizable")));
			widget.put("multiple", asBoolean(value.get("multiple")));
			widget.put("layer", "pinned".equals(value.get("layer")) ? "pinned" : "desktop");
			widget.put("arrange", "cell".equals(value.get("arrange")) ? "cell" : "free");
			widget.put("cells", cells);
			widgets.add(widget);
		}
		return widgets;
	}

	/**
	 * The {@code cells} map with every field filled in, or null when it has
	 * no usable width and height. A range bound that is missing, unusable or
	 * on the wrong side of the size is replaced by the widest range (1 to
	 * {@link #MAX_CELLS}).
	 */
	@SuppressWarnings("unchecked")
	private static Map<String, Object> asCells(Object cellsObj) {
		if (!(cellsObj instanceof Map)) {
			return null;
		}
		Map<String, Object> value = (Map<String, Object>) cellsObj;
		Integer width = asCellCount(value.get("width"));
		Integer height = asCellCount(value.get("height"));
		if (width == null || height == null) {
			return null;
		}
		Map<String, Object> cells = new LinkedHashMap<>();
		cells.put("width", width);
		cells.put("height", height);
		cells.put("minWidth", lowerBound(value.get("minWidth"), width));
		cells.put("minHeight", lowerBound(value.get("minHeight"), height));
		cells.put("maxWidth", upperBound(value.get("maxWidth"), width));
		cells.put("maxHeight", upperBound(value.get("maxHeight"), height));
		return cells;
	}

	private static int lowerBound(Object value, int size) {
		Integer bound = asCellCount(value);
		return bound == null || bound > size ? 1 : bound;
	}

	private static int upperBound(Object value, int size) {
		Integer bound = asCellCount(value);
		return bound == null || bound < size ? MAX_CELLS : bound;
	}

	/** A cell count: a positive integer, at most {@link #MAX_CELLS}. */
	private static Integer asCellCount(Object value) {
		Integer count = asSize(value);
		if (count == null) {
			return null;
		}
		return Math.min(count, MAX_CELLS);
	}

	private static int cellsToPixels(int cells) {
		return cells * CELL_PITCH_PX - CELL_GAP_PX;
	}

	private static Integer asSize(Object value) {
		int size;
		if (value instanceof Number) {
			size = ((Number) value).intValue();
		} else if (value instanceof String) {
			try {
				size = Integer.parseInt(((String) value).trim());
			} catch (NumberFormatException ex) {
				return null;
			}
		} else {
			return null;
		}
		if (size <= 0) {
			return null;
		}
		return Math.min(size, MAX_SIZE);
	}

	private static boolean asBoolean(Object value) {
		if (value instanceof Boolean) {
			return (Boolean) value;
		}
		if (value instanceof String) {
			return Boolean.parseBoolean((String) value);
		}
		return false;
	}

}
