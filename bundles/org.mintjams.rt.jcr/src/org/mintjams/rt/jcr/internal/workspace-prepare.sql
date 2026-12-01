-- The schema of a workspace's database. SchemaScript goes through this file
-- at every start of every node, and runs only the statements whose table,
-- index or column is missing, each in a transaction of its own: the other
-- nodes of a cluster are at work on these tables meanwhile. A statement is
-- therefore written in one of the forms SchemaScript tells apart (the
-- IF NOT EXISTS and IF EXISTS forms below), since anything else is run, and
-- takes its locks, at every start.
-- (The file is split on semicolons, so comments must not contain any.)
CREATE TABLE IF NOT EXISTS jcr_items (
	item_id VARCHAR NOT NULL,
	item_name VARCHAR NOT NULL,
	item_path VARCHAR,
	parent_item_id VARCHAR,
	is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
	is_system BOOLEAN NOT NULL DEFAULT FALSE,
	-- Mirrors item_path while the node is live, and is NULL once the node is
	-- removed (is_deleted = TRUE). A UNIQUE index on this column makes "no two
	-- live nodes share a path" a hard, concurrency-safe guarantee instead of a
	-- best-effort check, while letting a removed node and its same-path
	-- replacement coexist within a transaction (both NULL / one NULL).
	-- The unique index itself is created by the migration step in
	-- JcrWorkspaceProvider#prepareInitialData so that it is added only after the
	-- column exists on databases created before this column was introduced.
	active_path VARCHAR,
	PRIMARY KEY (item_id)
);
CREATE INDEX IF NOT EXISTS jcr_items_index1 ON jcr_items (parent_item_id, item_name);
CREATE INDEX IF NOT EXISTS jcr_items_index2 ON jcr_items (item_path);
CREATE INDEX IF NOT EXISTS jcr_items_index3 ON jcr_items (is_deleted);

CREATE TABLE IF NOT EXISTS jcr_properties (
	item_id VARCHAR NOT NULL,
	item_name VARCHAR NOT NULL,
	parent_item_id VARCHAR NOT NULL,
	property_type INTEGER NOT NULL,
	property_value VARCHAR ARRAY NOT NULL,
	is_multiple BOOLEAN NOT NULL,
	is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
	PRIMARY KEY (item_id)
);
CREATE INDEX IF NOT EXISTS jcr_properties_index1 ON jcr_properties (parent_item_id, item_name);
-- jcr_properties_index2 used to cover (property_type, property_value). The
-- whole value array went into the index key, which PostgreSQL rejects once a
-- row passes its index row size limit (long text, or a property with many
-- values), and no query ever searched by value. It is dropped on workspaces
-- created before this change and replaced by an index on the type alone.
DROP INDEX IF EXISTS jcr_properties_index2;
CREATE INDEX IF NOT EXISTS jcr_properties_index4 ON jcr_properties (property_type);
CREATE INDEX IF NOT EXISTS jcr_properties_index3 ON jcr_properties (is_deleted);

-- Normalized index of reference-typed property values. One row per live
-- (property row, distinct target) pair, maintained in the same transaction as
-- every jcr_properties write. Reference lookups (referential integrity on
-- save, getReferences/getWeakReferences) resolve over the target_item_id
-- index instead of scanning every property row: array containment cannot be
-- answered from an index, so any check against jcr_properties alone must
-- pass over all live rows, which made removing a single node O(workspace).
-- Rows are hard-deleted when the property row is soft-deleted, and a
-- transactional rollback restores them together with the property row.
CREATE TABLE IF NOT EXISTS jcr_references (
	item_id VARCHAR NOT NULL,
	parent_item_id VARCHAR NOT NULL,
	property_type INTEGER NOT NULL,
	target_item_id VARCHAR NOT NULL,
	PRIMARY KEY (item_id, target_item_id)
);
CREATE INDEX IF NOT EXISTS jcr_references_index1 ON jcr_references (target_item_id, property_type);
CREATE INDEX IF NOT EXISTS jcr_references_index2 ON jcr_references (parent_item_id);

CREATE TABLE IF NOT EXISTS jcr_files (
	file_id VARCHAR NOT NULL,
	file_size BIGINT NOT NULL,
	is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
	-- When the row was marked deleted (epoch milliseconds), so that the blob
	-- can be kept for a while after that. Rows marked before the column
	-- existed have no time and count as due.
	deleted_at BIGINT,
	PRIMARY KEY (file_id)
);
-- For a workspace created before the column existed.
ALTER TABLE jcr_files ADD COLUMN IF NOT EXISTS deleted_at BIGINT;
CREATE INDEX IF NOT EXISTS jcr_files_index1 ON jcr_files (is_deleted);

CREATE TABLE IF NOT EXISTS jcr_locks (
	item_id VARCHAR NOT NULL,
	is_deep BOOLEAN NOT NULL,
	session_id VARCHAR,
	timeout_hint BIGINT NOT NULL,
	owner_info VARCHAR,
	principal_name VARCHAR NOT NULL,
	lock_created BIGINT NOT NULL,
	lock_token VARCHAR NOT NULL,
	PRIMARY KEY (item_id)
);
CREATE INDEX IF NOT EXISTS jcr_locks_index1 ON jcr_locks (session_id);
CREATE INDEX IF NOT EXISTS jcr_locks_index2 ON jcr_locks (principal_name);

CREATE TABLE IF NOT EXISTS jcr_aces (
	item_id VARCHAR NOT NULL,
	row_no INTEGER NOT NULL,
	principal_name VARCHAR NOT NULL,
	is_group BOOLEAN NOT NULL,
	privilege_names VARCHAR ARRAY NOT NULL,
	is_allow BOOLEAN NOT NULL,
	PRIMARY KEY (item_id, row_no)
);

CREATE TABLE IF NOT EXISTS jcr_namespaces (
	namespace_prefix VARCHAR NOT NULL,
	namespace_uri VARCHAR NOT NULL,
	PRIMARY KEY (namespace_prefix)
);
CREATE INDEX IF NOT EXISTS jcr_namespaces_index1 ON jcr_namespaces (namespace_uri);

CREATE TABLE IF NOT EXISTS jcr_journal (
	journal_id VARCHAR NOT NULL,
	transaction_id VARCHAR NOT NULL,
	session_id VARCHAR NOT NULL,
	event_occurred BIGINT NOT NULL,
	event_type INTEGER NOT NULL,
	item_id VARCHAR NOT NULL,
	item_path VARCHAR NOT NULL,
	primary_type VARCHAR NOT NULL,
	property_name VARCHAR,
	user_id VARCHAR NOT NULL,
	user_data VARCHAR,
	event_info VARCHAR,
	PRIMARY KEY (journal_id)
);
CREATE INDEX IF NOT EXISTS jcr_journal_index1 ON jcr_journal (transaction_id, item_id, event_type);
CREATE INDEX IF NOT EXISTS jcr_journal_index2 ON jcr_journal (transaction_id, item_id, property_name, event_type);
CREATE INDEX IF NOT EXISTS jcr_journal_index3 ON jcr_journal (event_occurred);

-- When each recurring maintenance task of the workspace last ran to its end
-- (epoch milliseconds). Kept here rather than in memory so that a restart
-- does not start the wait for the next run over, and so that the nodes of a
-- cluster, which share this database, follow one schedule.
CREATE TABLE IF NOT EXISTS jcr_maintenance (
	task_name VARCHAR NOT NULL,
	last_completed BIGINT NOT NULL,
	PRIMARY KEY (task_name)
);
