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

package org.mintjams.rt.jcr.internal.sql;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Map;

/**
 * Absorbs the differences between the database products that can host a JCR
 * workspace. The workspace schema itself ({@code workspace-prepare.sql}) is
 * written in the portable subset of SQL that every supported product accepts;
 * everything that cannot be expressed portably goes through this interface.
 *
 * <p>A dialect is selected from the configured JDBC URL via
 * {@link Dialects#of(String)}. Adding support for another database means
 * adding an implementation of this interface and registering it in
 * {@link Dialects}.
 */
public interface DatabaseDialect {

	/**
	 * Returns the symbolic name of this dialect (e.g. {@code "h2"},
	 * {@code "postgresql"}).
	 */
	String getName();

	/**
	 * Returns an SQL fragment that evaluates to true when the array column
	 * {@code arrayExpression} contains the value produced by
	 * {@code valueExpression}. Both arguments are inserted verbatim, so the
	 * value expression is usually a bind-variable placeholder.
	 */
	String arrayContains(String arrayExpression, String valueExpression);

	/**
	 * Returns whether a statement failure aborts the surrounding transaction
	 * until it is rolled back (PostgreSQL semantics). Callers that want to
	 * recover from an expected statement failure inside a transaction must
	 * guard the statement with a savepoint when this returns {@code true}.
	 */
	boolean isTransactionAbortedOnError();

	/**
	 * Returns whether the given exception reports a unique-constraint (or
	 * unique-index) violation. Used to translate a losing concurrent insert of an
	 * already-taken node path into an {@code ItemExistsException} rather than a
	 * generic failure.
	 */
	boolean isUniqueConstraintViolation(SQLException ex);

	/**
	 * Returns whether the given exception reports that a lock could not be
	 * acquired because another transaction holds it — a lock (or lock-wait)
	 * timeout or a deadlock. Used by maintenance work that competes with user
	 * transactions (the blob cleaner) to skip the contended row and retry it
	 * on a later run instead of failing the whole pass.
	 */
	boolean isLockContention(SQLException ex);

	/**
	 * Returns whether {@code ex}, or any exception reachable from it through the
	 * {@link Throwable#getCause() cause} chain or the
	 * {@link SQLException#getNextException() SQL exception} chain, carries the
	 * given {@code SQLSTATE}. Helper for {@link #isUniqueConstraintViolation}
	 * and {@link #isLockContention}.
	 */
	static boolean hasSqlState(SQLException ex, String sqlState) {
		for (Throwable t = ex; t != null; t = t.getCause()) {
			if (t instanceof SQLException) {
				for (SQLException e = (SQLException) t; e != null; e = e.getNextException()) {
					if (sqlState.equals(e.getSQLState())) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/** What has become of an index that the database lists. */
	enum IndexState {
		/** Complete, and used by queries. */
		READY,
		/** Another session is building it at this moment. */
		BUILDING,
		/**
		 * What an online build that was cut short left behind: listed, kept up
		 * to date by every write, and used by no query.
		 */
		BROKEN
	}

	/**
	 * Rewrites a {@code CREATE [UNIQUE] INDEX} statement so that the index is
	 * built while the table goes on being written, or returns {@code null}
	 * where the database has no such way of building one (the statement then
	 * holds writes to the table off until the index is there).
	 *
	 * <p>The statement returned cannot be run inside a transaction, and does
	 * not undo itself: when it fails, or its session ends before it is done,
	 * the index stays behind as {@link IndexState#BROKEN} and has to be
	 * dropped with {@link #dropUnfinishedIndex(String)} before it is built
	 * again.
	 */
	default String buildIndexOnline(String createIndexStatement) {
		return null;
	}

	/**
	 * Returns the indexes of the connection's schema that are listed but not
	 * {@link IndexState#READY}, by their lower-case names. Empty where an
	 * index is never left unfinished, which is the case wherever
	 * {@link #buildIndexOnline(String)} returns {@code null}.
	 */
	default Map<String, IndexState> getUnfinishedIndexes(Connection connection) throws SQLException {
		return Collections.emptyMap();
	}

	/**
	 * Returns the statement that removes a {@link IndexState#BROKEN} index
	 * without holding writes to its table off. Like the statement of
	 * {@link #buildIndexOnline(String)}, it cannot be run inside a
	 * transaction.
	 */
	default String dropUnfinishedIndex(String indexName) {
		return "DROP INDEX IF EXISTS " + indexName;
	}

	/**
	 * Returns what the database knows the connection's session by, to ask
	 * about it through another connection with
	 * {@link #isSessionWorking(Connection, long)}, or {@code null} where a
	 * session cannot be asked about from outside.
	 */
	default Long getSessionId(Connection connection) throws SQLException {
		return null;
	}

	/**
	 * Returns whether the session is carrying out a statement at this
	 * moment, as far as the database knows. This tells a statement the
	 * database is taking long over from one whose session is gone while the
	 * client still waits for the answer.
	 *
	 * @param connection another connection than the session's own
	 */
	default boolean isSessionWorking(Connection connection, long sessionId) throws SQLException {
		return true;
	}

	/**
	 * Returns how many connections the database server takes from ordinary
	 * users altogether, or {@code null} where there is no such limit or it
	 * cannot be told.
	 */
	default Integer getAvailableConnections(Connection connection) throws SQLException {
		return null;
	}

	/**
	 * Wraps a physical connection with whatever JDBC-level adaptation this
	 * dialect needs (e.g. translating Java arrays to {@code java.sql.Array}
	 * values and back). Dialects that need no adaptation return the
	 * connection unchanged.
	 */
	Connection wrap(Connection connection) throws SQLException;

}
