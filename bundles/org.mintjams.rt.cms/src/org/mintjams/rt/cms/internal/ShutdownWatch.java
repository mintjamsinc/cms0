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

package org.mintjams.rt.cms.internal;

import java.io.PrintStream;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import org.osgi.framework.BundleContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;

/**
 * Records where a shutdown that does not end is waiting.
 *
 * <p>When the JVM is asked to end (SIGTERM, {@code System.exit}), the
 * framework stops every bundle, and the process ends only when that is done.
 * A stop that never returns leaves the process running with nothing in the
 * log to say where. This component notices the request with a JVM shutdown
 * hook and, when the process is still there after
 * {@value #PROPERTY_SECONDS} seconds (default {@value #DEFAULT_SECONDS};
 * {@code 0} turns it off), writes the stack of every thread to
 * {@code shutdown-threads.<time>.txt} in the log directory and to the
 * standard error stream; and once more after the same time again, so that a
 * stop that is slow can be told from one that is stuck.
 *
 * <p>The hook only starts a daemon thread and returns, so a shutdown that
 * ends in time is not held up. The log service may be stopped by then, which
 * is why the stacks go to a file of their own.
 */
@Component(immediate = true)
public class ShutdownWatch {

	/** Framework property: seconds a shutdown may take before the threads are written. */
	public static final String PROPERTY_SECONDS = "org.mintjams.cms.shutdown.threadDumpSeconds";
	public static final int DEFAULT_SECONDS = 60;

	private Thread fHook;

	@Activate
	void activate(BundleContext bc) {
		long seconds = DEFAULT_SECONDS;
		String configured = bc.getProperty(PROPERTY_SECONDS);
		if (configured != null && !configured.isBlank()) {
			try {
				seconds = Long.parseLong(configured.trim());
			} catch (NumberFormatException ignore) {}
		}
		if (seconds <= 0) {
			return;
		}

		String logDir = bc.getProperty("org.mintjams.log.rootdir");
		Watch watch = new Watch(seconds * 1000L, Path.of((logDir == null || logDir.isBlank()) ? "log" : logDir));
		Thread hook = new Thread(() -> {
			Thread thread = new Thread(watch, "shutdown-watch");
			thread.setDaemon(true);
			thread.start();
		}, "shutdown-watch-hook");
		try {
			Runtime.getRuntime().addShutdownHook(hook);
			fHook = hook;
		} catch (Throwable ignore) {
			// The JVM is ending already.
		}
	}

	@Deactivate
	void deactivate() {
		Thread hook = fHook;
		fHook = null;
		if (hook == null) {
			return;
		}
		try {
			// Only the bundle is stopped: the JVM goes on.
			Runtime.getRuntime().removeShutdownHook(hook);
		} catch (Throwable ignore) {
			// The JVM is ending: the hook has run, and the watch stays.
		}
	}

	/** Waits, then writes the threads; twice. Uses no class that is not loaded when the hook is registered. */
	private static final class Watch implements Runnable {
		private final long fMillis;
		private final Path fLogDir;

		private Watch(long millis, Path logDir) {
			fMillis = millis;
			fLogDir = logDir;
		}

		@Override
		public void run() {
			long started = System.currentTimeMillis();
			for (int pass = 1; pass <= 2; pass++) {
				try {
					Thread.sleep(fMillis);
				} catch (InterruptedException ex) {
					return;
				}
				try {
					write(pass, (System.currentTimeMillis() - started) / 1000L);
				} catch (Throwable ex) {
					try {
						System.err.println("The threads of the shutdown could not be written: " + ex);
					} catch (Throwable ignore) {}
				}
			}
		}

		private void write(int pass, long elapsedSeconds) {
			String text = describe(pass, elapsedSeconds);
			String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
			Path file = fLogDir.resolve("shutdown-threads." + time + ".txt");
			String where;
			try {
				Files.createDirectories(fLogDir);
				Files.write(file, text.getBytes(StandardCharsets.UTF_8));
				where = file.toAbsolutePath().toString();
			} catch (Throwable ex) {
				where = "(not written: " + ex + ")";
			}
			PrintStream err = System.err;
			err.println("The shutdown has not ended after " + elapsedSeconds + " seconds. The threads follow; file: " + where);
			err.println(text);
			err.flush();
		}

		private static String describe(int pass, long elapsedSeconds) {
			StringBuilder out = new StringBuilder();
			out.append("Shutdown not ended after ").append(elapsedSeconds).append(" seconds (").append(pass).append(" of 2), ")
					.append(LocalDateTime.now()).append('\n');

			ThreadMXBean threads = ManagementFactory.getThreadMXBean();
			try {
				long[] deadlocked = threads.findDeadlockedThreads();
				if (deadlocked != null && deadlocked.length > 0) {
					out.append("Deadlocked thread ids:");
					for (long id : deadlocked) {
						out.append(' ').append(id);
					}
					out.append('\n');
				} else {
					out.append("No deadlock found.\n");
				}
			} catch (Throwable ex) {
				out.append("Deadlocks could not be looked for: ").append(ex).append('\n');
			}
			out.append('\n');

			ThreadInfo[] infos;
			try {
				infos = threads.dumpAllThreads(threads.isObjectMonitorUsageSupported(), threads.isSynchronizerUsageSupported());
			} catch (Throwable ex) {
				infos = threads.dumpAllThreads(false, false);
			}
			for (ThreadInfo info : infos) {
				if (info != null) {
					append(out, info);
				}
			}
			return out.toString();
		}

		/** As {@link ThreadInfo#toString()}, with the whole stack. */
		private static void append(StringBuilder out, ThreadInfo info) {
			out.append('"').append(info.getThreadName()).append('"')
					.append(info.isDaemon() ? " daemon" : "")
					.append(" id=").append(info.getThreadId())
					.append(' ').append(info.getThreadState());
			if (info.getLockName() != null) {
				out.append(" on ").append(info.getLockName());
			}
			if (info.getLockOwnerName() != null) {
				out.append(" owned by \"").append(info.getLockOwnerName()).append("\" id=").append(info.getLockOwnerId());
			}
			if (info.isInNative()) {
				out.append(" (in native)");
			}
			out.append('\n');

			StackTraceElement[] stack = info.getStackTrace();
			MonitorInfo[] monitors = info.getLockedMonitors();
			for (int i = 0; i < stack.length; i++) {
				out.append("\tat ").append(stack[i]).append('\n');
				for (MonitorInfo monitor : monitors) {
					if (monitor.getLockedStackDepth() == i) {
						out.append("\t-  locked ").append(monitor).append('\n');
					}
				}
			}
			LockInfo[] synchronizers = info.getLockedSynchronizers();
			if (synchronizers.length > 0) {
				out.append("\tLocked synchronizers:\n");
				for (LockInfo synchronizer : synchronizers) {
					out.append("\t- ").append(synchronizer).append('\n');
				}
			}
			out.append('\n');
		}
	}

}
