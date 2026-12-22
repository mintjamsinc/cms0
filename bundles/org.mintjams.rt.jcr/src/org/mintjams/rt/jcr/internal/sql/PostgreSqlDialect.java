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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dialect for PostgreSQL, the recommended database for clustered
 * deployments. PostgreSQL's JDBC driver neither accepts plain Java arrays
 * for array columns nor returns them when reading, so connections are
 * wrapped with {@link JdbcArrayAdapter} to translate in both directions.
 */
public class PostgreSqlDialect implements DatabaseDialect {

	public static final String NAME = "postgresql";

	private static final Pattern CREATE_INDEX = Pattern.compile("^\\s*CREATE\\s+(UNIQUE\\s+)?INDEX\\s+",
			Pattern.CASE_INSENSITIVE);

	@Override
	public String getName() {
		return NAME;
	}

	@Override
	public String arrayContains(String arrayExpression, String valueExpression) {
		return "(" + valueExpression + " = ANY(" + arrayExpression + "))";
	}

	@Override
	public boolean isTransactionAbortedOnError() {
		return true;
	}

	@Override
	public boolean isUniqueConstraintViolation(SQLException ex) {
		// PostgreSQL reports unique_violation as SQLSTATE 23505.
		return DatabaseDialect.hasSqlState(ex, "23505");
	}

	@Override
	public boolean isLockContention(SQLException ex) {
		// PostgreSQL reports lock_not_available as SQLSTATE 55P03 (lock_timeout
		// or NOWAIT/SKIP LOCKED), deadlock_detected as 40P01, and
		// serialization_failure as 40001.
		return DatabaseDialect.hasSqlState(ex, "55P03") || DatabaseDialect.hasSqlState(ex, "40P01")
				|| DatabaseDialect.hasSqlState(ex, "40001");
	}

	@Override
	public String buildIndexOnline(String createIndexStatement) {
		Matcher m = CREATE_INDEX.matcher(createIndexStatement);
		if (!m.find()) {
			return null;
		}
		return m.replaceFirst("CREATE $1INDEX CONCURRENTLY ");
	}

	@Override
	public Map<String, IndexState> getUnfinishedIndexes(Connection connection) throws SQLException {
		// An index that is listed but not valid is either being built by a
		// session (which the progress view shows) or what a build that
		// failed, or whose session ended, left behind.
		String invalid = " FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid" +
				" JOIN pg_namespace n ON n.oid = c.relnamespace" +
				" WHERE NOT i.indisvalid AND n.nspname = current_schema()";
		try {
			return unfinishedIndexes(connection, "SELECT c.relname, EXISTS (SELECT 1 FROM pg_stat_progress_create_index p" +
					" WHERE p.index_relid = i.indexrelid)" + invalid);
		} catch (SQLException ex) {
			if (!DatabaseDialect.hasSqlState(ex, "42P01")) {
				throw ex;
			}
			// A server without the progress view (before version 12): which
			// session builds what cannot be told there.
			connection.rollback();
			return unfinishedIndexes(connection, "SELECT c.relname, FALSE" + invalid);
		}
	}

	private Map<String, IndexState> unfinishedIndexes(Connection connection, String query) throws SQLException {
		Map<String, IndexState> indexes = new HashMap<>();
		try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(query)) {
			while (rs.next()) {
				indexes.put(rs.getString(1).toLowerCase(Locale.ROOT),
						rs.getBoolean(2) ? IndexState.BUILDING : IndexState.BROKEN);
			}
		}
		return indexes;
	}

	@Override
	public String dropUnfinishedIndex(String indexName) {
		return "DROP INDEX CONCURRENTLY IF EXISTS " + indexName;
	}

	@Override
	public Long getSessionId(Connection connection) throws SQLException {
		try (Statement statement = connection.createStatement();
				ResultSet rs = statement.executeQuery("SELECT pg_backend_pid()")) {
			return rs.next() ? Long.valueOf(rs.getLong(1)) : null;
		}
	}

	@Override
	public boolean isSessionWorking(Connection connection, long sessionId) throws SQLException {
		try (Statement statement = connection.createStatement();
				ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM pg_stat_activity" +
						" WHERE pid = " + sessionId + " AND state = 'active'")) {
			return rs.next() && rs.getLong(1) > 0;
		}
	}

	@Override
	public Integer getAvailableConnections(Connection connection) throws SQLException {
		// reserved_connections exists from version 16 on.
		try (Statement statement = connection.createStatement();
				ResultSet rs = statement.executeQuery("SELECT current_setting('max_connections')::int" +
						" - current_setting('superuser_reserved_connections')::int" +
						" - COALESCE(current_setting('reserved_connections', true)::int, 0)")) {
			return rs.next() ? Integer.valueOf(rs.getInt(1)) : null;
		}
	}

	@Override
	public Connection wrap(Connection connection) throws SQLException {
		return JdbcArrayAdapter.wrap(connection);
	}

}
