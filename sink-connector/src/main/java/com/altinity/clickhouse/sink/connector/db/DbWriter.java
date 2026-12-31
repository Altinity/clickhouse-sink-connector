package com.altinity.clickhouse.sink.connector.db;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.common.ConnectorType;
import com.altinity.clickhouse.sink.connector.common.MissingTargetTableException;
import com.altinity.clickhouse.sink.connector.common.TimeZoneResolver;
import com.altinity.clickhouse.sink.connector.common.UnversionedReplacingMergeTreeException;
import com.altinity.clickhouse.sink.connector.db.operations.ClickHouseAutoCreateTable;
import com.altinity.clickhouse.sink.connector.db.operations.ColumnTypeOverrideMismatchException;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import com.google.common.annotations.VisibleForTesting;
import io.debezium.storage.jdbc.offset.JdbcOffsetBackingStoreConfig;
import lombok.Getter;
import lombok.Setter;
import org.apache.commons.lang3.tuple.MutablePair;
import org.apache.kafka.connect.data.Field;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.debezium.storage.jdbc.offset.JdbcOffsetBackingStoreConfig.OFFSET_STORAGE_PREFIX;

/**
 * Class that abstracts all functionality related to interacting
 * with a ClickHouse database. It provides methods to create
 * a destination database, retrieve table metadata, and auto-create
 * tables if needed.
 */
public class DbWriter extends BaseDbWriter {

    /**
     * Logger for this class, handling logs and error messages.
     */
    private static final Logger log = LogManager.getLogger(
            DbWriter.class
    );

    /**
     * The target table name in ClickHouse.
     */
    private final String tableName;

    /**
     * A map holding column names and their respective data types.
     */
    private Map<String, String> columnNameToDataTypeMap = new LinkedHashMap<>();

    /**
     * The cache invalidation version this writer was built at. Compared against
     * {@link com.altinity.clickhouse.sink.connector.db.CacheInvalidationManager}
     * to detect when the writer is stale and must be rebuilt after a DDL.
     */
    @Getter
    @Setter
    private long cacheInvalidationVersion = 0;

    /**
     * The engine type of the target table in ClickHouse (e.g., MergeTree,
     * ReplacingMergeTree, CollapsingMergeTree).
     */
    @Getter
    @Setter
    private DBMetadata.TABLE_ENGINE engine;

    /**
     * The connector configuration.
     */
    private final ClickHouseSinkConnectorConfig config;

    /**
     * Sign column used if the engine is CollapsingMergeTree.
     */
    @Getter
    @Setter
    private String signColumn = null;

    /**
     * Version column used if the engine is ReplacingMergeTree.
     */
    @Getter
    @Setter
    private String versionColumn = null;

    /**
     * Delete column for ReplacingMergeTree (if engine is ReplacingMergeTree).
     */
    @Getter
    @Setter
    private String replacingMergeTreeDeleteColumn = null;

    /**
     * Indicates whether the ReplacingMergeTree engine supports
     * the is_deleted column (i.e., new ReplacingMergeTree).
     */
    @Getter
    @Setter
    private boolean replacingMergeTreeWithIsDeletedColumn = false;

    /**
     * Reusable DBMetadata instance for database operations.
     */
    private final DBMetadata dbMetadata;

    /**
     * Cached table engine response containing engine type and column info.
     */
    private MutablePair<DBMetadata.TABLE_ENGINE, String> tableEngineResponse;

    /**
     * The target table's sorting-key columns, in key order.
     *
     * <p>Cached alongside the engine because it is consulted on every UPDATE to
     * decide whether the row lands on a different sorting key and therefore
     * needs its previous position tombstoned. Empty when the table has an empty
     * sorting key ({@code ORDER BY tuple()}).</p>
     */
    @Getter
    private List<String> sortingKeyColumns = new ArrayList<>();

    /**
     * Constructor that sets up the DbWriter by initializing the database
     * connection, retrieving or creating tables, and determining the
     * engine type of the target table.
     *
     * @param hostName   The hostname of the ClickHouse server.
     * @param port       The port number of the ClickHouse server.
     * @param database   The name of the ClickHouse database.
     * @param tableName  The target table name.
     * @param userName   The username for authentication.
     * @param password   The password for authentication.
     * @param config     The sink connector configuration.
     * @param record     A {@link ClickHouseStruct} record object containing
     *                   schema information.
     * @param connection An existing connection to the ClickHouse server.
     */
    public DbWriter(
            String hostName,
            Integer port,
            String database,
            String tableName,
            String userName,
            String password,
            ClickHouseSinkConnectorConfig config,
            ClickHouseStruct record,
            Connection connection
    ) {
        super(hostName, port, database, userName, password, config, connection);
        this.tableName = tableName;
        this.config = config;
        this.dbMetadata = new DBMetadata(config);

        try {
            initializeColumnMetadata();
            ensureDatabasesExist();
            initializeTableEngine(hostName, record);
            reconcileEngineAndColumnsAfterConcurrentDdl();
            configureEngineSpecificColumns();
        } catch (ColumnTypeOverrideMismatchException e) {
            // A configured column type override that contradicts the existing
            // table must halt the connector (spec 08.05 section 3.3); logging
            // it here would let rows be written against the wrong type.
            throw e;
        } catch (IllegalStateException e) {
            // An engine whose version / delete column the connector cannot
            // bind (Spec 08.01 section 3.2) is not a transient metadata
            // failure to retry silently: every row written to such a table
            // would be versioned 0 or never deleted. Let the batch fail with
            // the reason.
            log.error("***** DBWriter refused table {}.{} ****", database, tableName, e);
            throw e;
        } catch (ColumnMetadataUnavailableException e) {
            // The column list could not be read (Spec 08.06 section 3.5). A writer
            // built without it has no column map, no engine-specific columns and
            // no sorting key; returning it would let the caller cache it. Let the
            // batch fail, so the next lookup builds the writer again.
            throw e;
        } catch (SQLException e) {
            // A catalog read (engine or sorting key) failed before or after the
            // column read. Returning a half-built writer would let the caller
            // cache it without an engine or column map (Spec 08.06 section 3.5).
            throw new ColumnMetadataUnavailableException(
                    "Failed to read table metadata for " + database + "." + tableName, e);
        } catch (TimeZoneResolver.InvalidTimeZoneException e) {
            // An unusable zone property is a configuration contradiction, not a
            // transient initialisation failure: it must reach the operator with
            // the property name, not disappear into a log line.
            throw e;
        } catch (Exception e) {
            log.error("***** DBWriter error initializing ****", e);
        }
    }

    private void autoCreateTable(long taskId, String hostName,
                                 String database,
                                 String tableName,
                                 ClickHouseStruct record,
                                 boolean isNewReplacingMergeTreeEngine,
                                 boolean useOnCluster) {
        log.info(String.format(
                "**** Task(%s), AUTO CREATE TABLE (%s) Database(%s) *** ",
                taskId, tableName, database));

        ClickHouseAutoCreateTable act = new ClickHouseAutoCreateTable();
        try {
            Field[] fields = null;
            if (record.getAfterStruct() != null) {
                fields = record.getAfterStruct().schema().fields()
                        .toArray(new Field[0]);
            } else if (record.getBeforeStruct() != null) {
                fields = record.getBeforeStruct().schema().fields()
                        .toArray(new Field[0]);
            }

            String rmtDeleteColumn = this.config.getString(
                    ClickHouseSinkConnectorConfigVariables
                            .REPLACING_MERGE_TREE_DELETE_COLUMN
                            .toString());

            // Create a new table using the schema from record
            act.createNewTable(
                    record.getPrimaryKey(),
                    tableName,
                    database,
                    fields,
                    this.conn,
                    isNewReplacingMergeTreeEngine,
                    useOnCluster,
                    rmtDeleteColumn,
                    this.config
            );


        } catch (ColumnTypeOverrideMismatchException e) {
            // Propagate: ClickHouseAutoCreateTable raised it precisely so the
            // connector halts (spec 08.05 section 3.3).
            throw e;
        } catch (TimeZoneResolver.InvalidTimeZoneException e) {
            // Propagate: createNewTable raised it because a zone property is
            // unusable, and swallowing it here left the table uncreated. The
            // batch then failed with MissingTargetTableException -- "Create the
            // table, or enable auto.create.tables" -- although auto-create WAS
            // enabled and the real cause was the timezone.
            throw e;
        } catch (Exception e) {
            log.error(String.format(
                            "**** Error creating table(%s), database(%s) ***",
                            tableName, database),
                    e
            );
        }
    }

    /**
     * Initializes the column name to data type mapping for the table.
     * This retrieves metadata about existing columns if the table exists.
     */
    private void initializeColumnMetadata() {
        if (this.conn != null) {
            this.columnNameToDataTypeMap = dbMetadata.getColumnsDataTypesForTable(
                    tableName, this.conn, database);
        }
    }

    /**
     * Ensures that required databases exist in ClickHouse.
     * Creates the offset storage database (for non-Kafka connectors) and
     * the destination database if they don't exist.
     */
    private void ensureDatabasesExist() {
        boolean useOnCluster = this.config.getBoolean(
                ClickHouseSinkConnectorConfigVariables.AUTO_CREATE_TABLES_REPLICATED.toString());

        // For DBs that are not Kafka, create offset storage database if needed.
        if (ConnectorType.getConnectorType(config, log) != ConnectorType.KAFKA) {
            String offsetStorageDatabaseName = getOffsetStorageDatabaseName();
            if (offsetStorageDatabaseName != null) {
                createDestinationDatabase(offsetStorageDatabaseName, useOnCluster, this.config);
            }
        }
        // Create destination database if it doesn't exist
        createDestinationDatabase(database, useOnCluster, this.config);
    }

    /**
     * Initializes the table engine information.
     * If the table doesn't exist and auto-create is enabled, creates it.
     * Updates column metadata after table creation.
     *
     * @param hostName The hostname for logging purposes.
     * @param record   The record containing schema information for table creation.
     */
    private void initializeTableEngine(String hostName, ClickHouseStruct record) throws SQLException {
        // Retrieve table engine details
        this.tableEngineResponse = dbMetadata.getTableEngine(this.conn, database, tableName);
        this.engine = tableEngineResponse.getLeft();

        // If engine is null, the table does not exist yet
        if (this.engine == null) {
            boolean useOnCluster = this.config.getBoolean(
                    ClickHouseSinkConnectorConfigVariables.AUTO_CREATE_TABLES_REPLICATED.toString());

            if (this.config.getBoolean(
                    ClickHouseSinkConnectorConfigVariables.AUTO_CREATE_TABLES.toString())) {
                long taskId = this.config.getLong(
                        ClickHouseSinkConnectorConfigVariables.TASK_ID.toString());
                boolean isNewRMT = isNewReplacingMergeTreeEngine();

                autoCreateTable(taskId, hostName, database, tableName,
                        record, isNewRMT, useOnCluster);
            } else {
                log.error("********* AUTO CREATE DISABLED, Table does not "
                        + "exist, please enable it by setting "
                        + "auto.create.tables=true");
            }

            // Re-read the table engine after auto-create; column metadata is
            // loaded immediately after initializeTableEngine() returns so
            // columns are never read before the table exists.
            this.tableEngineResponse = dbMetadata.getTableEngine(this.conn, database, tableName);
            this.engine = tableEngineResponse.getLeft();
        }

        // Read the sorting key once, here, rather than per batch on the write path.
        this.sortingKeyColumns = dbMetadata.getSortingKeyColumns(this.conn, database, tableName);
    }

    /**
     * Reconciles a single-step race between {@code getTableEngine} and
     * {@code getColumnsDataTypesForTable}:
     * <ul>
     *   <li>If another worker created the table between an empty engine read
     *       and a non-empty column read, re-read the engine so this pass
     *       resolves both consistently.</li>
     *   <li>If the table was dropped between a non-null engine read and an
     *       empty column read, re-read the engine so a dropped table leaves
     *       {@code engine == null} instead of failing
     *       {@link #configureEngineSpecificColumns()} with an empty column map.</li>
     * </ul>
     */
    private void reconcileEngineAndColumnsAfterConcurrentDdl() throws SQLException {
        boolean hasColumns = this.columnNameToDataTypeMap != null
                && !this.columnNameToDataTypeMap.isEmpty();
        if (this.engine != null && !hasColumns) {
            // Either this worker auto-created the table, another worker created
            // it between the initial column read and the engine read, or the
            // table was dropped between the engine read and the column read.
            // Re-read columns first; if still empty, re-read the engine so a
            // dropped table leaves engine == null instead of failing
            // configureEngineSpecificColumns() with an empty column map.
            initializeColumnMetadata();
            hasColumns = this.columnNameToDataTypeMap != null
                    && !this.columnNameToDataTypeMap.isEmpty();
            if (!hasColumns) {
                this.tableEngineResponse = dbMetadata.getTableEngine(this.conn, database, tableName);
                this.engine = tableEngineResponse.getLeft();
            }
        } else if (this.engine == null && hasColumns) {
            this.tableEngineResponse = dbMetadata.getTableEngine(this.conn, database, tableName);
            this.engine = tableEngineResponse.getLeft();
        }
        if (this.engine != null && hasColumns
                && (this.sortingKeyColumns == null || this.sortingKeyColumns.isEmpty())) {
            this.sortingKeyColumns = dbMetadata.getSortingKeyColumns(
                    this.conn, database, tableName);
        }
    }

    /**
     * Checks if the ClickHouse server supports the new ReplacingMergeTree
     * engine with the is_deleted column.
     *
     * @return true if new ReplacingMergeTree is supported, false otherwise.
     */
    private boolean isNewReplacingMergeTreeEngine() throws SQLException {
        return isNewReplacingMergeTreeEngine(dbMetadata, this.conn);
    }

    /**
     * Whether the server supports {@code ReplacingMergeTree(ver, is_deleted)}.
     *
     * @param dbMetadata the metadata reader
     * @param conn       the connection to read the version with
     * @return true when the server version supports the is_deleted argument
     * @throws SQLException when the version cannot be read
     */
    @VisibleForTesting
    static boolean isNewReplacingMergeTreeEngine(DBMetadata dbMetadata, Connection conn) throws SQLException {
        // A failure to read the version PROPAGATES. Returning false here
        // decided the engine on a transient metadata failure and created the
        // table with the legacy ReplacingMergeTree(_version) + _sign layout
        // permanently (Spec 08.05 section 3.1.1); the caller's initialisation
        // fails loudly instead and the batch is retried against a rebuilt writer.
        String clickHouseVersion = dbMetadata.getClickHouseVersion(conn);
        return dbMetadata.checkIfNewReplacingMergeTree(clickHouseVersion);
    }

    /**
     * Configures engine-specific columns (version, sign, delete columns)
     * based on the table engine type.
     */
    private void configureEngineSpecificColumns() {
        if (this.engine == null || this.tableEngineResponse == null) {
            return;
        }

        // Re-derived from scratch on every call: this also runs on a metadata
        // refresh, where a table dropped and recreated with another engine must
        // not keep the previous engine's version / sign / delete columns.
        this.signColumn = null;
        this.versionColumn = null;
        this.replacingMergeTreeDeleteColumn = null;
        this.replacingMergeTreeWithIsDeletedColumn = false;

        String engineName = this.engine.getEngine();

        if (isReplacingMergeTreeEngine(engineName)) {
            configureReplacingMergeTreeColumns(tableEngineResponse.getRight());
            requireReplacingMergeTreeColumns(database, tableName, this.versionColumn,
                    this.replacingMergeTreeDeleteColumn, this.columnNameToDataTypeMap,
                    this.config.getBoolean(ClickHouseSinkConnectorConfigVariables.IGNORE_DELETE.toString()));
        } else if (isCollapsingMergeTreeEngine(engineName)) {
            this.signColumn = tableEngineResponse.getRight();
        }
    }

    /**
     * Refuses a ReplacingMergeTree target the connector cannot version, and
     * warns about one that cannot carry a delete marker (Spec 08.01 §3.2).
     *
     * <p>The version column decides which row survives a merge and the delete
     * column is the only way a DELETE reaches a ReplacingMergeTree. A table
     * whose engine clause names no version column (a bare
     * {@code ReplacingMergeTree()}), or names one the table does not have, or
     * has no recognisable delete column (the resolved one for the new-style
     * engine, else {@code replacingmergetree.delete.column}) cannot be
     * replicated correctly: rows would be versioned by insertion order and
     * every DELETE would insert its before image as a LIVE row with a higher
     * version, resurrecting it. Both used to be silently skipped at bind time.
     * Package-private and static so it can be tested without a connection.</p>
     *
     * @param database      the target database, for the message.
     * @param tableName     the target table, for the message.
     * @param versionColumn the resolved version column (null / empty when the engine clause has none).
     * @param deleteColumn  the resolved or configured delete column.
     * @param columns       the table's writable column map.
     * @param ignoreDelete  {@code ignore_delete}: when true the delete column is not required.
     * @throws UnversionedReplacingMergeTreeException when the table cannot be versioned. It extends
     *         {@link IllegalStateException} and is registered terminal, so the batch stops naming
     *         the table instead of being retried forever. A missing delete column is logged here;
     *         the field mapper refuses, row by row, the delete-marker rows the table cannot carry.
     */
    static void requireReplacingMergeTreeColumns(String database, String tableName,
                                                 String versionColumn, String deleteColumn,
                                                 Map<String, String> columns, boolean ignoreDelete) {
        if (versionColumn == null || versionColumn.isEmpty() || !hasColumn(columns, versionColumn)) {
            throw new UnversionedReplacingMergeTreeException(String.format(
                    "ReplacingMergeTree table %s.%s has no usable version column (engine clause "
                            + "resolves to '%s'; table columns: %s). Without a version column the "
                            + "connector cannot order rows: a redelivered or out-of-order row would "
                            + "silently replace the current one. Declare the table as "
                            + "ReplacingMergeTree(<version column>, <delete column>) with both "
                            + "columns present. Refusing to write to it.",
                    database, tableName, versionColumn, columns == null ? null : columns.keySet()));
        }
        if (!ignoreDelete && (deleteColumn == null || deleteColumn.isEmpty())) {
            // A bare ReplacingMergeTree(ver) names no delete column, so the
            // engine never removes a row for a delete. No flag is written:
            // live rows keep the column DEFAULT, and the first DELETE is
            // refused with the rebuild (PreparedStatementFieldMapper.requireDeleteColumn).
            //
            // A sorting-key-relocating UPDATE needs the same tombstone at the
            // OLD sorting key, so it is refused identically -- and the refusal
            // is REQUIRED, not an oversight: without the tombstone the old
            // version stays visible at the old key next to the new one, which is
            // a silent duplicate row. The message therefore names both refusals;
            // promising that every UPDATE replicates would send an operator
            // looking for a data bug that is not there.
            log.warn("ReplacingMergeTree table {}.{} has no delete argument in its engine clause "
                            + "(ENGINE = ReplacingMergeTree(<version column>)). replacingmergetree.delete.column "
                            + "is not consulted for it and no flag is written. INSERT replicates as a plain row, "
                            + "and so does an in-place UPDATE (one that leaves the sorting key unchanged). A "
                            + "DELETE, and an UPDATE that MOVES the row to another sorting key, each fail their "
                            + "batch and are refused with the rebuild DDL: both need a delete marker, and the "
                            + "engine clause that would carry one cannot be changed by ALTER (table columns: "
                            + "{}). The relocation refusal is deliberate -- without the tombstone the row would "
                            + "stay visible at its old sorting key as a duplicate. Set ignore_delete=true if "
                            + "deletes must not be replicated.",
                    database, tableName, columns == null ? null : columns.keySet());
        } else if (!ignoreDelete && !hasColumn(columns, deleteColumn)) {
            // Not a refusal: an INSERT and an in-place UPDATE to such a table
            // replicate correctly. Only a delete-marker row cannot be applied,
            // and that is where the connector stops -- loudly, at the row that
            // would otherwise resurrect the key
            // (PreparedStatementFieldMapper.requireDeleteColumn, Spec 08.01
            // section 3.2).
            log.warn("ReplacingMergeTree table {}.{} has no delete column '{}' (table columns: {}). "
                            + "INSERT and an in-place UPDATE replicate; the first delete-marker row (a DELETE "
                            + "record or a sorting-key relocation tombstone) fails its batch instead of being "
                            + "inserted as a LIVE row. Add the column "
                            + "(or point replacingmergetree.delete.column at the existing one), or set "
                            + "ignore_delete=true if deletes must not be replicated.",
                    database, tableName, deleteColumn, columns == null ? null : columns.keySet());
        }
    }

    private static boolean hasColumn(Map<String, String> columns, String column) {
        if (columns == null) {
            return false;
        }
        for (String name : columns.keySet()) {
            if (name != null && name.equalsIgnoreCase(column)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks if the engine is a ReplacingMergeTree variant.
     */
    private boolean isReplacingMergeTreeEngine(String engineName) {
        return engineName.equalsIgnoreCase(
                DBMetadata.TABLE_ENGINE.REPLACING_MERGE_TREE.getEngine())
                || engineName.equalsIgnoreCase(
                DBMetadata.TABLE_ENGINE.REPLICATED_REPLACING_MERGE_TREE.getEngine());
    }

    /**
     * Checks if the engine is a CollapsingMergeTree variant.
     */
    private boolean isCollapsingMergeTreeEngine(String engineName) {
        return engineName.equalsIgnoreCase(
                DBMetadata.TABLE_ENGINE.COLLAPSING_MERGE_TREE.getEngine());
    }

    /**
     * Resolves the delete column of a ReplacingMergeTree from its engine clause
     * alone. Writing a sign-style value into a column the engine does not read
     * as a delete marker corrupts the table silently.
     *
     * <p>The second engine argument, {@code ReplacingMergeTree(ver, del)} (23.2+),
     * is the only delete column the engine reads. A bare
     * {@code ReplacingMergeTree(ver)} has none: the engine never reads
     * {@code is_deleted} or {@code _sign}, so naming one here would make the
     * connector write a flag the engine ignores. The configured
     * {@code replacingmergetree.delete.column} is a default for tables the
     * connector creates, so it is deliberately not an input.</p>
     *
     * @param rmtColumns the engine's column specification, e.g. {@code "_version, is_deleted"}
     *                   or {@code "_version"}.
     * @return the delete column, or null when the engine clause names none.
     */
    static String resolveReplacingMergeTreeDeleteColumn(String rmtColumns) {
        if (rmtColumns != null && rmtColumns.contains(",")) {
            String[] parts = rmtColumns.split(",");
            if (parts.length >= 2 && !parts[1].trim().isEmpty()) {
                return parts[1].trim();
            }
        }
        return null;
    }

    /**
     * Configures the version and delete columns for ReplacingMergeTree engines.
     *
     * @param rmtColumns The column specification from table engine response.
     */
    private void configureReplacingMergeTreeColumns(String rmtColumns) {
        this.versionColumn = rmtColumns != null && rmtColumns.contains(",")
                ? rmtColumns.split(",")[0].trim()
                : rmtColumns;
        this.replacingMergeTreeDeleteColumn = resolveReplacingMergeTreeDeleteColumn(rmtColumns);
        this.replacingMergeTreeWithIsDeletedColumn = this.replacingMergeTreeDeleteColumn != null;
    }

    /**
     * Retrieves the offset storage database name from the connector
     * configuration, if it exists.
     *
     * <p>The property is a qualified table name, {@code database.table} --
     * exactly two parts. Every sample config in this repository ships
     * {@code altinity_sink_connector.replica_source_info}, and
     * {@link DebeziumJdbcStorageOperations} parses the same value with the
     * same two-part shape.</p>
     *
     * @return the offset storage database name, or {@code null} when the
     *         property is unset or is not a qualified {@code database.table}.
     */
    public String getOffsetStorageDatabaseName() {
        String offsetStorageTable = null;
        try {
            offsetStorageTable = config.getString(
                    OFFSET_STORAGE_PREFIX
                            + JdbcOffsetBackingStoreConfig.PROP_TABLE_NAME.name()
            );
        } catch (Exception e) {
            log.error("***** Error retrieving offset store configuration ****",
                    e);
        }
        return databaseOfOffsetTable(offsetStorageTable);
    }

    /**
     * Extracts the database from a qualified offset table name.
     *
     * <p>Package-private and static so the parsing can be tested without
     * standing up a ClickHouse connection -- {@link DbWriter}'s constructor
     * opens one, so a test that builds a writer just to read a config string
     * spends the full connection-retry budget first.</p>
     *
     * @param offsetStorageTable the configured {@code database.table} value.
     * @return the database segment, or {@code null} when the value is unset
     *         or carries no database.
     */
    static String databaseOfOffsetTable(String offsetStorageTable) {
        String propName = OFFSET_STORAGE_PREFIX
                + JdbcOffsetBackingStoreConfig.PROP_TABLE_NAME.name();
        if (offsetStorageTable == null || offsetStorageTable.isEmpty()) {
            log.warn("Skipping the offset storage database: '{}' is not set "
                    + "in the configuration.", propName);
            return null;
        }
        String[] parts = offsetStorageTable.split("\\.");
        // Two parts, not three. A correctly configured
        // 'altinity_sink_connector.replica_source_info' splits into exactly
        // two, so the previous '<= 2' rejected every valid value and this
        // method always returned null -- the offset storage database was
        // never created from here, and the operator was told the "query was
        // not provided" when it had been. Reported as #1379, where the
        // resulting WARN sent the reporter looking for a schema-history
        // misconfiguration that does not exist on the PostgreSQL path.
        if (parts.length < 2) {
            log.warn("Skipping the offset storage database: '{}' is '{}', "
                            + "which is not a qualified database.table name.",
                    propName, offsetStorageTable);
            return null;
        }

        return parts[0];
    }

    /**
     * Updates the column name to data type map for the table,
     * typically after the schema has changed or the table was
     * newly created. Also updates the table engine details, the sorting key
     * and the engine-specific version / sign / delete columns.
     *
     * @throws SQLException If a database access error occurs.
     * @throws IllegalStateException If the refreshed table is a ReplacingMergeTree
     *         the connector cannot version (see
     *         {@link #requireReplacingMergeTreeColumns}); the writer then reports
     *         its metadata as not retrieved.
     */
    public void updateColumnNameToDataTypeMap() throws SQLException {
        // Reset the engine-specific columns BEFORE any metadata read. The four
        // fields below are derived from the engine and are nulled at the start
        // of configureEngineSpecificColumns() -- but that method returns early
        // when the engine read yields null, which leaves the PREVIOUS engine's
        // columns bound into a cached writer. Trace: a table cached as
        // ReplacingMergeTree(_version, is_deleted) is dropped between the
        // column read and the engine read below; this refresh sets
        // engine = null, configureEngineSpecificColumns() early-returns, and
        // the writer keeps versionColumn=_version / deleteColumn=is_deleted.
        // Hoisting the reset here means every exit from this method -- the
        // early return, an empty column map, a refusal -- leaves the fields
        // consistent with the engine it actually resolved.
        this.signColumn = null;
        this.versionColumn = null;
        this.replacingMergeTreeDeleteColumn = null;
        this.replacingMergeTreeWithIsDeletedColumn = false;

        this.tableEngineResponse = dbMetadata.getTableEngine(this.conn, database, tableName);
        this.engine = tableEngineResponse.getLeft();
        this.columnNameToDataTypeMap = dbMetadata.getColumnsDataTypesForTable(
                tableName, this.conn, database);
        reconcileEngineAndColumnsAfterConcurrentDdl();
        // Refresh the sorting key alongside the rest of the metadata. This is
        // the path taken when the table is created by a replicated DDL rather
        // than by auto-create, so leaving it stale here means the writer sees
        // an empty sorting key and silently skips the UPDATE tombstone.
        this.sortingKeyColumns = dbMetadata.getSortingKeyColumns(this.conn, database, tableName);
        // The version / sign / delete columns derive from the engine, so they
        // must be refreshed with it. A writer built while the table was missing
        // (or its catalog read failed) has an unresolved engine and so no such
        // columns; without this a retry resolved the engine but left them unset,
        // and a custom ReplacingMergeTree(ver, del) then had both omitted from
        // the INSERT and stored as 0 -- a delete landing as a live row.
        try {
            configureEngineSpecificColumns();
        } catch (IllegalStateException e) {
            // The constructor refuses such a table by throwing before any
            // caller can cache the writer. Here the writer is already cached,
            // so also make it report unresolved metadata: the next batch then
            // refreshes (and refuses) again instead of writing with columns it
            // cannot bind.
            this.engine = null;
            throw e;
        }
    }

    /**
     * Attempts to auto-create a positively missing target table on a cached
     * writer's retry path and refreshes columns, sorting key, and
     * engine-specific columns once the table exists.
     *
     * <p>Covers tables whose cached {@code DbWriter} has no resolved metadata
     * (for example during an incremental snapshot targeting a table that does
     * not yet exist in ClickHouse) when {@code auto.create.tables=true}. Does
     * nothing when auto-create is disabled, the writer already has an engine,
     * the record carries no schema, or the catalog does not positively report
     * the table absent.</p>
     *
     * @param record incoming record carrying schema information for creation
     * @throws SQLException if a database error occurs during refresh
     */
    public void autoCreateIfMissingAndRefresh(ClickHouseStruct record) throws SQLException {
        if (this.engine != null
                || record == null
                || (record.getAfterStruct() == null && record.getBeforeStruct() == null)
                || !this.config.getBoolean(
                        ClickHouseSinkConnectorConfigVariables.AUTO_CREATE_TABLES.toString())) {
            return;
        }
        if (!Boolean.TRUE.equals(targetTablePresence())) {
            return;
        }
        ensureDatabasesExist();
        initializeTableEngine(getHostName(), record);
        if (this.engine == null) {
            return;
        }
        this.columnNameToDataTypeMap = dbMetadata.getColumnsDataTypesForTable(
                tableName, this.conn, database);
        reconcileEngineAndColumnsAfterConcurrentDdl();
        this.sortingKeyColumns = dbMetadata.getSortingKeyColumns(
                this.conn, database, tableName);
        try {
            configureEngineSpecificColumns();
        } catch (IllegalStateException e) {
            this.engine = null;
            throw e;
        }
    }

    /**
     * Whether the target table exists, as a tri-state answer so the caller can
     * tell "positively absent" from "could not be determined".
     *
     * <p>{@link #isTargetTableAbsent()} collapses both to {@code false}, which
     * is right for its own reader but not for the batch path: a table the
     * catalog positively reports PRESENT, whose engine or columns could not be
     * read, is a retriable metadata failure, while an answered "absent" is a
     * permanent one (spec 08.07 sections 3.1 and 3.3).</p>
     *
     * @return {@code TRUE} when the catalog reported the table missing,
     *         {@code FALSE} when it reported it present, {@code null} when the
     *         probe could not answer.
     */
    public Boolean targetTablePresence() {
        return dbMetadata.isTableAbsent(this.conn, database, tableName);
    }

    /**
     * Classifies a writer whose metadata could not be retrieved, for the batch
     * path, and throws the terminal or retriable failure that fits.
     *
     * <p>Three states produce an unresolved writer and they need opposite
     * responses (spec 08.07 section 3.3):</p>
     * <ul>
     *   <li>the catalog positively reports the table missing -- permanent,
     *       {@link MissingTargetTableException} (terminal);</li>
     *   <li>the catalog positively reports the table present, but its engine or
     *       column list came back empty -- a retriable metadata read,
     *       {@link ColumnMetadataUnavailableException} (the
     *       writer must not fall through to the executor with
     *       {@code engine == null}, because a DELETE would then land as a live
     *       row);</li>
     *   <li>the probe could not answer -- retriable, left to the caller's
     *       normal retry with backoff, because an unreachable server says
     *       nothing about whether the table exists.</li>
     * </ul>
     *
     * @param writer     the unresolved writer, never null
     * @param tableLabel the {@code database.table} to name in a failure
     * @return true when the caller must retry (an inconclusive probe)
     * @throws MissingTargetTableException       when the table is positively absent
     * @throws ColumnMetadataUnavailableException when it is present but unreadable
     */
    public static boolean classifyUnresolvedWriter(DbWriter writer, String tableLabel) {
        Boolean absent = writer.targetTablePresence();
        if (Boolean.TRUE.equals(absent)) {
            throw new MissingTargetTableException(String.format(
                    "Target table %s does not exist in ClickHouse. Create the table, "
                            + "or enable auto.create.tables, to resume replication. Failed the "
                            + "batch so its offset is not committed; the records replay from "
                            + "the last committed offset.", tableLabel));
        }
        if (Boolean.FALSE.equals(absent)) {
            throw new ColumnMetadataUnavailableException(String.format(
                    "ClickHouse reports table %s exists but returned no usable engine or column "
                            + "list for it, so the version / sign / delete columns cannot be "
                            + "resolved and no INSERT can be built. Retrying on the next attempt.",
                    tableLabel), null);
        }
        return true;
    }

    /**
     * Checks if table metadata (engine type and columns) was properly retrieved.
     *
     * @return true if metadata is retrieved; false otherwise.
     */
    public boolean wasTableMetaDataRetrieved() {
        boolean result = true;

        if (this.engine == null
                || this.columnNameToDataTypeMap == null
                || this.columnNameToDataTypeMap.isEmpty()) {
            result = false;
        }
        return result;
    }

    /**
     * Whether this writer's target table is positively absent from ClickHouse.
     *
     * <p>Answers the question {@link #wasTableMetaDataRetrieved()} cannot. An
     * unresolved writer is produced by three different states -- the table does
     * not exist, the connection was never established, and the catalog read
     * threw -- and they need opposite responses: only the first is permanent.
     * Neither the empty column map nor a {@code null} engine separates them
     * (spec 08.07 section 3.3), so this asks the catalog directly through
     * {@link DBMetadata#isTableAbsent}.</p>
     *
     * @return true only when the catalog positively reported the table missing;
     *         false when it exists or the probe could not answer.
     */
    public boolean isTargetTableAbsent() {
        return Boolean.TRUE.equals(dbMetadata.isTableAbsent(this.conn, database, tableName));
    }

    /**
     * Returns the map of column names to their data types.
     *
     * @return A map of column name to data type.
     */
    public Map<String, String> getColumnNameToDataTypeMap() {
        return this.columnNameToDataTypeMap;
    }

    /**
     * Gets the table name used by this writer.
     *
     * @return The table name as a String.
     */
    public String getTableName() {
        return this.tableName;
    }

    /**
     * Gets the database name used by this writer.
     *
     * @return The database name as a String.
     */
    public String getDatabaseName() {
        return this.database;
    }
}
