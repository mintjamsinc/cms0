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

package org.mintjams.cms.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.function.Function;

/**
 * The settings of the installation: the framework properties, which are the
 * lines of Felix's {@code conf/config.properties} (and {@code -D} flags on the
 * command line). This bundle runs without an OSGi context as well — in the
 * command-line tools — so it does not ask the framework itself: the first
 * runtime bundle that starts hands its bundle context's lookup over with
 * {@link #setSource(Function)}, and until then, or in a tool, the system
 * properties are read. A tool makes {@code config.properties} visible there
 * with {@link #loadConfigProperties(Path)}.
 */
public final class FrameworkProperties {

	private static volatile Function<String, String> fSource;

	private FrameworkProperties() {}

	/**
	 * Sets where the properties are read: a bundle context's
	 * {@code getProperty}, which falls back to the system properties itself.
	 * {@code null} reads the system properties again.
	 */
	public static void setSource(Function<String, String> source) {
		fSource = source;
	}

	/** The value of the property, trimmed, or {@code null} when it is unset or blank. */
	public static String get(String name) {
		Function<String, String> source = fSource;
		String value = (source != null) ? source.apply(name) : System.getProperty(name);
		if (value == null || value.isBlank()) {
			return null;
		}
		return value.trim();
	}

	/**
	 * Copies the properties of a Felix {@code config.properties} into the
	 * system properties, for a command-line tool that has to see the
	 * installation's settings the way the server does. A property already
	 * set (a {@code -D} flag) wins. {@code ${...}} references between
	 * properties are not expanded. Nothing happens when the file does not
	 * exist.
	 */
	public static void loadConfigProperties(Path file) throws IOException {
		if (file == null || !Files.isRegularFile(file)) {
			return;
		}
		Properties properties = new Properties();
		try (InputStream in = Files.newInputStream(file)) {
			properties.load(in);
		}
		for (String name : properties.stringPropertyNames()) {
			if (System.getProperty(name) == null) {
				System.setProperty(name, properties.getProperty(name).trim());
			}
		}
	}

}
