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

package org.mintjams.rt.cms.internal.bpm;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import org.operaton.bpm.engine.ProcessEngineException;
import org.operaton.bpm.engine.impl.cfg.AbstractProcessEnginePlugin;
import org.operaton.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl;

/**
 * Refuses a database that an older process engine created. Such a database
 * lacks tables and columns this engine uses, and the engine does not upgrade
 * it: it would start and then fail on the first query. A workspace upgraded
 * from a version with the older engine is installed anew instead.
 *
 * <p>Runs after the engine has opened its data source and before it creates
 * or checks any table. An empty database passes, and the engine creates its
 * tables in it. A database with the engine's tables passes when the latest
 * version in its schema log is at least {@link #REQUIRED_SCHEMA_VERSION};
 * otherwise the engine is not started, and the workspace runs without it.
 */
public class WorkspaceSchemaCheckPlugin extends AbstractProcessEnginePlugin {

	/** The schema version the bundled engine creates. */
	static final String REQUIRED_SCHEMA_VERSION = "7.25.0";

	private final String fWorkspaceName;

	public WorkspaceSchemaCheckPlugin(String workspaceName) {
		fWorkspaceName = workspaceName;
	}

	@Override
	public void postInit(ProcessEngineConfigurationImpl configuration) {
		DataSource dataSource = configuration.getDataSource();
		if (dataSource == null) {
			return;
		}
		String found;
		try (Connection connection = dataSource.getConnection()) {
			DatabaseMetaData metaData = connection.getMetaData();
			if (!tableExists(metaData, "ACT_GE_PROPERTY")) {
				return;
			}
			found = tableExists(metaData, "ACT_GE_SCHEMA_LOG") ? latestVersion(connection) : null;
		} catch (SQLException ex) {
			throw new ProcessEngineException("The process engine database of the workspace " + fWorkspaceName
					+ " could not be checked: " + ex.getMessage(), ex);
		}
		if (found == null || compareVersions(found, REQUIRED_SCHEMA_VERSION) < 0) {
			throw new ProcessEngineException("The process engine database of the workspace " + fWorkspaceName
					+ " was created by an older process engine (schema " + (found == null ? "unknown" : found)
					+ ", this version needs " + REQUIRED_SCHEMA_VERSION + " or later)."
					+ " The process engine is not started. Install this version anew: see Upgrading in the README.");
		}
	}

	private static boolean tableExists(DatabaseMetaData metaData, String name) throws SQLException {
		// H2 keeps unquoted names in upper case, PostgreSQL in lower case.
		for (String candidate : new String[] { name, name.toLowerCase() }) {
			try (ResultSet rs = metaData.getTables(null, null, candidate, new String[] { "TABLE" })) {
				if (rs.next()) {
					return true;
				}
			}
		}
		return false;
	}

	private static String latestVersion(Connection connection) throws SQLException {
		String latest = null;
		try (Statement statement = connection.createStatement();
				ResultSet rs = statement.executeQuery("select VERSION_ from ACT_GE_SCHEMA_LOG")) {
			while (rs.next()) {
				String version = rs.getString(1);
				if (version != null && (latest == null || compareVersions(version, latest) > 0)) {
					latest = version;
				}
			}
		}
		return latest;
	}

	/** Compares dotted versions number by number; a part that is not a number counts as 0. */
	static int compareVersions(String a, String b) {
		String[] x = a.trim().split("\\.");
		String[] y = b.trim().split("\\.");
		for (int i = 0; i < Math.max(x.length, y.length); i++) {
			int d = Integer.compare(part(x, i), part(y, i));
			if (d != 0) {
				return d;
			}
		}
		return 0;
	}

	private static int part(String[] parts, int i) {
		if (i >= parts.length) {
			return 0;
		}
		try {
			return Integer.parseInt(parts[i].replaceAll("[^0-9].*$", ""));
		} catch (NumberFormatException ex) {
			return 0;
		}
	}

}
