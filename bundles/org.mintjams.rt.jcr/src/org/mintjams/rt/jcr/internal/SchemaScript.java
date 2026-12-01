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

package org.mintjams.rt.jcr.internal;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.mintjams.rt.jcr.internal.sql.DatabaseDialect;
import org.mintjams.rt.jcr.internal.sql.DatabaseDialect.IndexState;

/**
 * Brings the schema of a workspace's database up to what a script of
 * {@code CREATE ... IF NOT EXISTS} statements describes, touching only what
 * is missing.
 *
 * <p>Such a script runs at every start of every node, against a database
 * the other nodes of a cluster are working on. Run as it is written, it
 * would take a table lock per statement even though nothing is created
 * (stating an index that already exists still locks its table against
 * writes) and, in one transaction, would hold them all to the end: a
 * running node that writes two of those tables in the other order then
 * deadlocks with the node that is starting, and one of the two fails.
 *
 * <p>So the statements are not simply run:
 * <ul>
 * <li>a statement whose table, index or column is already there (or, for a
 * {@code DROP}, already gone) is not run at all, which leaves an ordinary
 * start with no lock on any table.</li>
 * <li>a statement that is run is committed by itself, so that an upgrade
 * holds one table at a time and can wait for a running node, but not in a
 * circle with it.</li>
 * </ul>
 *
 * <p>How long a statement that is run may take depends on whom it holds
 * off meanwhile:
 * <ul>
 * <li>On a database no other node works on (a standalone server) it holds
 * nobody off, and is given whatever time it needs: the start lasts as long
 * as building an index on a large table does.</li>
 * <li>On a shared database an index is built while the table goes on being
 * written, where the database can ({@link
 * DatabaseDialect#buildIndexOnline(String)}), and is given whatever time
 * that needs as well. A build that is cut short leaves an index that is
 * listed but unusable; it is found at the next start, removed and built
 * again, and one that another node is building at that moment is waited
 * for.</li>
 * <li>Every other statement on a shared database (adding a column, dropping
 * an index) takes its table for an instant, but waits for the transactions
 * that are writing the table first, and holds off the ones that come after
 * it meanwhile. It is given {@value #HELD_OFF_SECONDS} seconds, and the
 * start fails when that is not enough.</li>
 * </ul>
 *
 * <p>The forms it tells apart are {@code CREATE TABLE IF NOT EXISTS},
 * {@code CREATE [UNIQUE] INDEX IF NOT EXISTS ... ON}, {@code ALTER TABLE ...
 * ADD COLUMN IF NOT EXISTS}, {@code DROP TABLE IF EXISTS} and {@code DROP
 * INDEX IF EXISTS} (of an index on a table the script creates). Anything
 * else is run every time, in a transaction of its own.
 */
public final class SchemaScript {

	private static final Pattern COMMENT_LINE = Pattern.compile("(?m)^\\s*--.*$");
	private static final Pattern CREATE_TABLE = Pattern.compile(
			"^CREATE\\s+TABLE\\s+IF\\s+NOT\\s+EXISTS\\s+(\\w+)", Pattern.CASE_INSENSITIVE);
	private static final Pattern CREATE_INDEX = Pattern.compile(
			"^CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+IF\\s+NOT\\s+EXISTS\\s+(\\w+)\\s+ON\\s+(\\w+)", Pattern.CASE_INSENSITIVE);
	private static final Pattern ADD_COLUMN = Pattern.compile(
			"^ALTER\\s+TABLE\\s+(\\w+)\\s+ADD\\s+COLUMN\\s+IF\\s+NOT\\s+EXISTS\\s+(\\w+)", Pattern.CASE_INSENSITIVE);
	private static final Pattern DROP_TABLE = Pattern.compile(
			"^DROP\\s+TABLE\\s+IF\\s+EXISTS\\s+(\\w+)", Pattern.CASE_INSENSITIVE);
	private static final Pattern DROP_INDEX = Pattern.compile(
			"^DROP\\s+INDEX\\s+IF\\s+EXISTS\\s+(\\w+)", Pattern.CASE_INSENSITIVE);

	/**
	 * The seconds given to a statement that holds the running nodes off its
	 * table, waiting and working together.
	 */
	private static final int HELD_OFF_SECONDS = 30;
	/** No limit: for a statement that holds nobody off. */
	private static final int UNLIMITED = 0;
	/** How often a statement without a limit, or a wait for another node's build, is reported in the log. */
	private static final long REPORT_MILLIS = 30000L;
	/** How often an index that another node is building is looked at again. */
	private static final long BUILDING_POLL_MILLIS = 2000L;
	/** How many times one index is removed or built before the start gives up on it. */
	private static final int MAX_ATTEMPTS = 4;

	private final DatabaseDialect fDialect;
	private final boolean fShared;
	private final String fWorkspaceName;
	/** Told that the script is getting on, while a statement without a limit runs; may be {@code null}. */
	private Runnable fProgress;
	/** Where the connections to ask the database about such a statement come from; may be {@code null}. */
	private Connections fProbes;

	private SchemaScript(DatabaseDialect dialect, boolean shared, String workspaceName) {
		fDialect = dialect;
		fShared = shared;
		fWorkspaceName = workspaceName;
	}

	/**
	 * @param shared        whether other nodes work on the database meanwhile
	 *                      (a cluster)
	 * @param workspaceName the workspace the database belongs to, for the log
	 */
	public static SchemaScript create(DatabaseDialect dialect, boolean shared, String workspaceName) {
		return new SchemaScript(dialect, shared, workspaceName);
	}

	/** Supplies a connection other than the one the script runs on. */
	public interface Connections {
		Connection open() throws SQLException;
	}

	/**
	 * Has the script say that it is getting on while it waits for a statement
	 * without a limit. To whoever watches the thread, such a wait looks like a
	 * standstill: the thread sits in one read for as long as the database
	 * builds the index. The script therefore says so itself, every
	 * {@value #REPORT_MILLIS} milliseconds, as long as the database, asked
	 * through another connection, still shows the statement being carried out
	 * (where it can be asked: {@link DatabaseDialect#isSessionWorking}). A
	 * statement whose session is gone while the client goes on waiting is
	 * thus not taken for work.
	 *
	 * @param progress what to run as the sign of life
	 * @param probes   where the other connections come from
	 */
	public SchemaScript watch(Runnable progress, Connections probes) {
		fProgress = progress;
		fProbes = probes;
		return this;
	}

	/**
	 * Runs the statements of the script that still have something to do.
	 * The statements are separated by semicolons, so neither a statement nor
	 * a comment may contain one.
	 *
	 * @param connection a connection with auto-commit disabled and no work
	 *                   pending: every statement that is run is committed by
	 *                   itself, and what the connection has read before is let
	 *                   go of first
	 * @return the number of statements that were run
	 */
	public int apply(Connection connection, String script) throws SQLException {
		Catalog catalog = new Catalog(connection, fDialect);
		// The tables the script creates: where an index it drops is looked for.
		List<String> tables = new ArrayList<>();
		// A statement that locks a table the running nodes use.
		int heldOff = fShared ? HELD_OFF_SECONDS : UNLIMITED;
		int applied = 0;
		for (String statement : script.split(";")) {
			String sql = COMMENT_LINE.matcher(statement).replaceAll("").trim();
			if (sql.isEmpty()) {
				continue;
			}

			Matcher m;
			if ((m = CREATE_INDEX.matcher(sql)).find()) {
				if (createIndex(connection, catalog, sql, m.group(2), m.group(1))) {
					applied++;
				}
				continue;
			}

			boolean needed;
			if ((m = CREATE_TABLE.matcher(sql)).find()) {
				tables.add(m.group(1));
				needed = !catalog.hasTable(m.group(1));
			} else if ((m = ADD_COLUMN.matcher(sql)).find()) {
				needed = !catalog.hasColumn(m.group(1), m.group(2));
			} else if ((m = DROP_TABLE.matcher(sql)).find()) {
				needed = catalog.hasTable(m.group(1));
			} else if ((m = DROP_INDEX.matcher(sql)).find()) {
				needed = false;
				for (String table : tables) {
					if (catalog.hasIndex(table, m.group(1))) {
						needed = true;
						break;
					}
				}
			} else {
				needed = true;
			}
			if (!needed) {
				continue;
			}

			run(connection, sql, true, heldOff);
			applied++;
			catalog.forget();
		}
		connection.rollback();
		return applied;
	}

	/**
	 * Sees to it that the index is there and usable.
	 *
	 * @return whether the index was built
	 */
	private boolean createIndex(Connection connection, Catalog catalog, String sql, String table, String index)
			throws SQLException {
		// While the table goes on being written, where other nodes write it
		// and the database can.
		String online = fShared ? fDialect.buildIndexOnline(sql) : null;
		boolean built = false;
		int attempts = 0;
		long waitReported = 0;
		for (;;) {
			IndexState state = catalog.hasIndex(table, index) ? catalog.getIndexState(index) : null;
			if (state == IndexState.READY) {
				return built;
			}

			if (state == IndexState.BUILDING) {
				// Not this node's to build, and not to remove either: when
				// the other node is done, the index is simply there.
				long now = System.currentTimeMillis();
				if (now - waitReported >= REPORT_MILLIS) {
					waitReported = now;
					Activator.getDefault().getLogger(SchemaScript.class).info("Waiting for the index '" + index +
							"' of the workspace '" + fWorkspaceName + "', which another node is building.");
				}
				connection.rollback();
				try {
					Thread.sleep(BUILDING_POLL_MILLIS);
				} catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					throw new SQLException("Interrupted while waiting for the index '" + index + "'.");
				}
				catalog.forget();
				continue;
			}

			if (attempts >= MAX_ATTEMPTS) {
				throw new SQLException("The database schema could not be updated: the index '" + index +
						"' is still not usable after it was built.");
			}
			attempts++;

			if (state == IndexState.BROKEN) {
				Activator.getDefault().getLogger(SchemaScript.class).info("Removing the index '" + index +
						"' of the workspace '" + fWorkspaceName + "', which an earlier build left unfinished.");
				run(connection, fDialect.dropUnfinishedIndex(index), false, UNLIMITED);
				catalog.forget();
				continue;
			}

			if (online == null) {
				run(connection, sql, true, UNLIMITED);
			} else {
				try {
					run(connection, online, false, UNLIMITED);
				} catch (SQLException ex) {
					// What the build left behind would otherwise be kept up
					// to date by every write until the next start.
					try {
						run(connection, fDialect.dropUnfinishedIndex(index), false, HELD_OFF_SECONDS);
					} catch (Throwable ignore) {}
					throw ex;
				}
			}
			built = true;
			// Looked at once more: the statement also returns, with nothing
			// built, when another node began on the same index just before.
			catalog.forget();
		}
	}

	/**
	 * Runs one statement by itself.
	 *
	 * @param transactional {@code false} for a statement that cannot be run
	 *                      inside a transaction
	 * @param seconds       the time the statement is given, or
	 *                      {@link #UNLIMITED}
	 */
	private void run(Connection connection, String sql, boolean transactional, int seconds) throws SQLException {
		String line = sql.split("\\R", 2)[0].trim();
		Thread reporter = null;
		try {
			// Ends the transaction the look at the catalog (and whatever the
			// caller read before) is in, so that this statement waits for its
			// table while holding nothing else.
			connection.rollback();
			if (seconds == UNLIMITED) {
				reporter = report(line, sessionOf(connection));
			}
			if (transactional) {
				execute(connection, sql, seconds);
				connection.commit();
			} else {
				connection.setAutoCommit(true);
				try {
					execute(connection, sql, seconds);
				} finally {
					connection.setAutoCommit(false);
				}
			}
		} catch (Throwable ex) {
			try {
				connection.rollback();
			} catch (Throwable ignore) {}
			// Names the statement: the database's own message ("canceling
			// statement", when the wait for a table a running node is
			// writing outlasts the time the statement is given) does not.
			throw new SQLException("The database schema could not be updated (" + line + "): " + ex.getMessage(),
					(ex instanceof SQLException) ? ((SQLException) ex).getSQLState() : null, ex);
		} finally {
			if (reporter != null) {
				reporter.interrupt();
			}
		}
	}

	private void execute(Connection connection, String sql, int seconds) throws SQLException {
		try (Statement statement = connection.createStatement()) {
			statement.setQueryTimeout(seconds);
			statement.execute(sql);
		}
	}

	/** What the database knows the connection's session by, or {@code null} when it is not needed or cannot be told. */
	private Long sessionOf(Connection connection) {
		if (fProgress == null || fProbes == null) {
			return null;
		}
		try {
			return fDialect.getSessionId(connection);
		} catch (Throwable ex) {
			return null;
		} finally {
			try {
				connection.rollback();
			} catch (Throwable ignore) {}
		}
	}

	/**
	 * Whether the database still shows the session carrying out its
	 * statement. A database that cannot be asked counts as working, one that
	 * cannot be reached does not.
	 */
	private boolean isWorking(Long session) {
		if (session == null) {
			return true;
		}
		try (Connection probe = fProbes.open()) {
			try {
				return fDialect.isSessionWorking(probe, session);
			} finally {
				probe.rollback();
			}
		} catch (Throwable ex) {
			return false;
		}
	}

	/**
	 * Says in the log, for as long as the statement lasts, that the start is
	 * at it: a statement without a limit may take minutes on a large table,
	 * and the start shows nothing else meanwhile.
	 *
	 * @return the thread to interrupt when the statement is over
	 */
	private Thread report(String line, Long session) {
		long started = System.currentTimeMillis();
		Thread reporter = new Thread(() -> {
			try {
				for (;;) {
					Thread.sleep(REPORT_MILLIS);
					Activator.getDefault().getLogger(SchemaScript.class).info("Still updating the database schema of the workspace '" +
							fWorkspaceName + "' after " + ((System.currentTimeMillis() - started) / 1000) + " seconds: " + line);
					if (fProgress != null && isWorking(session)) {
						fProgress.run();
					}
				}
			} catch (InterruptedException over) {
				// The statement is over.
			} catch (Throwable ignore) {}
		}, "SchemaScript-Report");
		reporter.setDaemon(true);
		reporter.start();
		return reporter;
	}

	/**
	 * What the database has, as far as the script asks. Names are compared
	 * without regard to case, since the databases differ in the case they
	 * keep an unquoted name in.
	 */
	private static final class Catalog {
		private final Connection fConnection;
		private final DatabaseDialect fDialect;
		private final DatabaseMetaData fMetaData;
		private final String fSchema;
		/** The name each table is kept under, by its lower-case name; {@code null} when there is no such table. */
		private final Map<String, String> fTables = new HashMap<>();
		private final Map<String, Set<String>> fIndexes = new HashMap<>();
		private final Map<String, Set<String>> fColumns = new HashMap<>();
		/** The indexes that are listed but not usable; {@code null} until asked for. */
		private Map<String, IndexState> fUnfinished;

		private Catalog(Connection connection, DatabaseDialect dialect) throws SQLException {
			fConnection = connection;
			fDialect = dialect;
			fMetaData = connection.getMetaData();
			String schema;
			try {
				schema = connection.getSchema();
			} catch (Throwable ex) {
				// Not told: look in every schema the connection reaches.
				schema = null;
			}
			fSchema = schema;
		}

		private void forget() {
			fTables.clear();
			fIndexes.clear();
			fColumns.clear();
			fUnfinished = null;
		}

		private String tableName(String table) throws SQLException {
			String key = table.toLowerCase(Locale.ROOT);
			if (fTables.containsKey(key)) {
				return fTables.get(key);
			}

			String found = null;
			Set<String> patterns = new HashSet<>(List.of(key, table.toUpperCase(Locale.ROOT), table));
			for (String pattern : patterns) {
				try (ResultSet rs = fMetaData.getTables(null, fSchema, pattern, new String[] { "TABLE" })) {
					// The pattern's underscores stand for any character, so
					// the names that come back are compared once more.
					while (found == null && rs.next()) {
						String name = rs.getString("TABLE_NAME");
						if (table.equalsIgnoreCase(name)) {
							found = name;
						}
					}
				}
				if (found != null) {
					break;
				}
			}
			fTables.put(key, found);
			return found;
		}

		private boolean hasTable(String table) throws SQLException {
			return (tableName(table) != null);
		}

		private boolean hasIndex(String table, String index) throws SQLException {
			String name = tableName(table);
			if (name == null) {
				return false;
			}

			Set<String> indexes = fIndexes.get(name);
			if (indexes == null) {
				indexes = new HashSet<>();
				try (ResultSet rs = fMetaData.getIndexInfo(null, fSchema, name, false, true)) {
					while (rs.next()) {
						String indexName = rs.getString("INDEX_NAME");
						if (indexName != null) {
							indexes.add(indexName.toLowerCase(Locale.ROOT));
						}
					}
				}
				fIndexes.put(name, indexes);
			}
			return indexes.contains(index.toLowerCase(Locale.ROOT));
		}

		/** What has become of an index that is listed. */
		private IndexState getIndexState(String index) throws SQLException {
			if (fUnfinished == null) {
				fUnfinished = fDialect.getUnfinishedIndexes(fConnection);
			}
			IndexState state = fUnfinished.get(index.toLowerCase(Locale.ROOT));
			return (state == null) ? IndexState.READY : state;
		}

		private boolean hasColumn(String table, String column) throws SQLException {
			String name = tableName(table);
			if (name == null) {
				return false;
			}

			Set<String> columns = fColumns.get(name);
			if (columns == null) {
				columns = new HashSet<>();
				try (ResultSet rs = fMetaData.getColumns(null, fSchema, name, "%")) {
					while (rs.next()) {
						if (name.equalsIgnoreCase(rs.getString("TABLE_NAME"))) {
							columns.add(rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
						}
					}
				}
				fColumns.put(name, columns);
			}
			return columns.contains(column.toLowerCase(Locale.ROOT));
		}
	}

}
