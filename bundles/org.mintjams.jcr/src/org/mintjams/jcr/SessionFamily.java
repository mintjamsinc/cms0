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

package org.mintjams.jcr;

import java.util.TreeMap;

/**
 * The repository sessions one piece of work holds at once: a request, a route's
 * exchange, a background pass. A session joins the family that is current on
 * the thread that opens it, and it is given a depth there: one more than the
 * deepest session the family holds open, or {@code 0} when it holds none.
 * <p>
 * The depth decides how close to the workspace's session limit the session may
 * still open. Sessions opened by a family that already holds one may go nearer
 * the limit than the first session of a family, so a family waiting for its
 * second session always finds room left by the families waiting for their
 * first, and a full workspace does not stall every holder at once.
 * <p>
 * A thread has a family of its own, used unless {@link #run} binds another.
 * Work that moves to another thread while it holds a session (a script context
 * handed on, say) binds its family there before it opens the next session.
 */
public final class SessionFamily {

	private static final ThreadLocal<SessionFamily> BOUND = new ThreadLocal<>();
	private static final ThreadLocal<SessionFamily> OWN = ThreadLocal.withInitial(SessionFamily::new);

	/** Open sessions by depth: depth to count. Guarded by this. */
	private final TreeMap<Integer, Integer> fOpen = new TreeMap<>();

	private SessionFamily() {}

	/**
	 * A new family, for work that is to count its sessions apart from the
	 * thread it starts on.
	 */
	public static SessionFamily create() {
		return new SessionFamily();
	}

	/**
	 * The family a session opened now on this thread joins: the one bound by
	 * {@link #run}, or else the thread's own.
	 */
	public static SessionFamily current() {
		SessionFamily family = BOUND.get();
		if (family != null) {
			return family;
		}
		return OWN.get();
	}

	/**
	 * Runs {@code work} with this family current on the calling thread, so
	 * that the sessions it opens join this family.
	 */
	public <T, E extends Exception> T run(Work<T, E> work) throws E {
		SessionFamily previous = BOUND.get();
		BOUND.set(this);
		try {
			return work.run();
		} finally {
			if (previous == null) {
				BOUND.remove();
			} else {
				BOUND.set(previous);
			}
		}
	}

	/**
	 * The depth a session opened now would have: one more than the deepest
	 * session the family holds open, or {@code 0}.
	 */
	public synchronized int nextDepth() {
		if (fOpen.isEmpty()) {
			return 0;
		}
		return fOpen.lastKey() + 1;
	}

	/**
	 * Records that a session of the given depth has opened. For the repository
	 * that opens the session.
	 */
	public synchronized void opened(int depth) {
		fOpen.merge(depth, 1, Integer::sum);
	}

	/**
	 * Records that a session of the given depth has closed. For the repository
	 * that opened the session.
	 */
	public synchronized void closed(int depth) {
		Integer count = fOpen.get(depth);
		if (count == null) {
			return;
		}
		if (count <= 1) {
			fOpen.remove(depth);
		} else {
			fOpen.put(depth, count - 1);
		}
	}

	@FunctionalInterface
	public interface Work<T, E extends Exception> {
		T run() throws E;
	}

}
