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

package org.mintjams.rt.cms.internal.localservice;

import java.lang.management.ManagementFactory;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.management.ObjectName;

/**
 * The memory the local services may take on this node.
 *
 * <p>The services the CMS runs share the node — a container, usually — with
 * the CMS's own JVM, and the JVM's share is fixed when it starts. What is
 * left is theirs:
 *
 * <pre>
 * the node's memory        the container's limit, else the machine's
 * - the JVM's share        its maximum heap, plus a quarter of it (at least
 *                          384 MB) for what a JVM takes beside the heap
 * </pre>
 *
 * <p>The framework property {@value #PROPERTY} (a line of the node's
 * {@code config.properties}) states the figure instead (a number of
 * bytes, or with a suffix: {@code 1536m}, {@code 2g}). Nothing is worked out
 * where the node's memory cannot be read: the services are then not limited.
 *
 * <p>The figure belongs to the node, not to the installation: the nodes of a
 * cluster may differ in size, and each works out its own.
 */
public final class LocalServiceMemory {

	/** The framework property that states the figure instead of having it worked out. */
	public static final String PROPERTY = "org.mintjams.cms.localServices.memory";

	private static final long MB = 1024L * 1024L;
	private static final long MIN_JVM_OVERHEAD = 384 * MB;
	private static final Pattern SIZE = Pattern.compile("(\\d+)\\s*([kmg]?)b?");

	private static volatile LocalServiceMemory fInstance;

	private final long fNode;
	private final long fJvm;
	private final long fTotal;
	private final boolean fConfigured;

	private LocalServiceMemory(long node, long jvm, long total, boolean configured) {
		fNode = node;
		fJvm = jvm;
		fTotal = total;
		fConfigured = configured;
	}

	/** The figures of this node; they do not change while the JVM runs. */
	public static LocalServiceMemory get() {
		LocalServiceMemory instance = fInstance;
		if (instance == null) {
			instance = read(org.mintjams.cms.config.FrameworkProperties.get(PROPERTY));
			fInstance = instance;
		}
		return instance;
	}

	static LocalServiceMemory read(String configured) {
		long node = nodeMemory();
		long heap = Runtime.getRuntime().maxMemory();
		long jvm = (heap == Long.MAX_VALUE) ? -1 : heap + Math.max(MIN_JVM_OVERHEAD, heap / 4);
		if (configured != null && !configured.isBlank()) {
			long bytes = parse(configured);
			if (bytes >= 0) {
				return new LocalServiceMemory(node, jvm, bytes, true);
			}
			LocalServiceSupervisor.Log.warn("{}={} is not a size (a number of bytes, or 1536m, 2g); it is worked out instead.",
					PROPERTY, configured);
		}
		long total = (node <= 0 || jvm < 0) ? -1 : Math.max(0, node - jvm);
		return new LocalServiceMemory(node, jvm, total, false);
	}

	/** A size in bytes: digits, optionally followed by k, m or g; -1 for anything else. */
	static long parse(String value) {
		Matcher m = SIZE.matcher(value.trim().toLowerCase(Locale.ROOT));
		if (!m.matches()) {
			return -1;
		}
		try {
			long number = Long.parseLong(m.group(1));
			switch (m.group(2)) {
				case "k":
					return Math.multiplyExact(number, 1024L);
				case "m":
					return Math.multiplyExact(number, MB);
				case "g":
					return Math.multiplyExact(number, 1024L * MB);
				default:
					return number;
			}
		} catch (ArithmeticException | NumberFormatException ex) {
			return -1;
		}
	}

	/**
	 * The memory of this node in bytes — a container's limit where one is set,
	 * as the JVM itself sees it — or -1 where it cannot be read.
	 */
	private static long nodeMemory() {
		for (String attribute : new String[] { "TotalMemorySize", "TotalPhysicalMemorySize" }) {
			try {
				Object value = ManagementFactory.getPlatformMBeanServer()
						.getAttribute(new ObjectName("java.lang:type=OperatingSystem"), attribute);
				if (value instanceof Number && ((Number) value).longValue() > 0) {
					return ((Number) value).longValue();
				}
			} catch (Throwable ignore) {
			}
		}
		return -1;
	}

	/** The memory of this node in bytes, or -1 where it cannot be read. */
	public long getNode() {
		return fNode;
	}

	/** What the JVM is counted as, in bytes, or -1 where its maximum heap is not known. */
	public long getJvm() {
		return fJvm;
	}

	/** What the local services may take together, in bytes, or -1 when they are not limited. */
	public long getTotal() {
		return fTotal;
	}

	/** Whether the figure was stated on the node instead of worked out. */
	public boolean isConfigured() {
		return fConfigured;
	}

	/** One of {@code services} equal shares of the figure, or -1 when they are not limited. */
	public long share(int services) {
		return (fTotal < 0) ? -1 : fTotal / Math.max(1, services);
	}

	@Override
	public String toString() {
		if (fTotal < 0) {
			return "not limited (the node's memory cannot be read)";
		}
		if (fConfigured) {
			return (fTotal / MB) + " MB (" + PROPERTY + ")";
		}
		return (fTotal / MB) + " MB (the node's " + (fNode / MB) + " MB less " + (fJvm / MB) + " MB for the JVM)";
	}

}
