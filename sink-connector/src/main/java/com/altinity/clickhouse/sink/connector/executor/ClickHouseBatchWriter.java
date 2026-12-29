package com.altinity.clickhouse.sink.connector.executor;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.common.Metrics;
import com.altinity.clickhouse.sink.connector.common.MissingTargetTableException;
import com.altinity.clickhouse.sink.connector.common.TimeZoneResolver;
import com.altinity.clickhouse.sink.connector.common.Utils;
import com.altinity.clickhouse.sink.connector.db.BaseDbWriter;
import com.altinity.clickhouse.sink.connector.db.CacheInvalidationManager;
import com.altinity.clickhouse.sink.connector.db.DBMetadata;
import com.altinity.clickhouse.sink.connector.db.DbKafkaOffsetWriter;
import com.altinity.clickhouse.sink.connector.db.DbWriter;
import com.altinity.clickhouse.sink.connector.db.batch.GroupInsertQueryWithBatchRecords;
import com.altinity.clickhouse.sink.connector.db.batch.PreparedStatementExecutor;
import com.altinity.clickhouse.sink.connector.history.BinLogHistory;
import com.altinity.clickhouse.sink.connector.model.BlockMetaData;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import com.altinity.clickhouse.sink.connector.model.DBCredentials;
import com.google.common.annotations.VisibleForTesting;
import org.apache.commons.lang3.tuple.MutablePair;
import org.apache.kafka.common.TopicPartition;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ClickHouseBatchWriter is responsible for persisting records to
 * ClickHouse in batch mode.
 *
 * <p>This class manages connections to ClickHouse, maps topics to
 * tables, and processes record batches, including grouping records
 * by topic, flushing them to ClickHouse, and handling Kafka offsets.
 */
public class ClickHouseBatchWriter implements AutoCloseable {

    /**
     * Connector configuration.
     */
    private final ClickHouseSinkConnectorConfig config;

    /**
     * Connection that will be used to create the debezium storage
     * database.
     */
    private Connection systemConnection;

    /**
     * For insert batch the database connection has to be the same.
     * Create a map of database name to ClickHouseConnection.
     */
    private Map<String, Connection> databaseToConnectionMap = new HashMap<>();

    /**
     * Logger instance for the ClickHouseBatchRunnable class.
     */
    private static final Logger log = LogManager.getLogger(
            ClickHouseBatchWriter.class);

    /**
     * Map of topic names to table names.
     */
    private final Map<String, String> topic2TableMap;

    /**
     * Map of topic name to CLickHouseConnection instance (DbWriter).
     */
    private Map<String, DbWriter> topicToDbWriterMap;

    /**
     * Database credentials.
     */
    private DBCredentials dbCredentials;

    /**
     * Map for overriding database names from source to destination.
     */
    private Map<String, String> databaseOverrideMap = new HashMap<>();

    /**
     * Sleep time after an error occurs (in milliseconds).
     */
    private static final long ERROR_SLEEP_TIME_MS = 10000;

    /**
     * Constructs a ClickHouseBatchWriter.
     *
     * @param config the connector configuration
     * @param topic2TableMap a map of topic names to table names
     */
    public ClickHouseBatchWriter(
            ClickHouseSinkConnectorConfig config,
            Map<String, String> topic2TableMap) {
        this.config = config;
        if (topic2TableMap == null) {
            this.topic2TableMap = new HashMap();
        } else {
            this.topic2TableMap = topic2TableMap;
        }
        //this.queryToRecordsMap = new HashMap<>();
        this.topicToDbWriterMap = new HashMap<>();
        //this.topicToRecordsMap = new HashMap<>();
        this.dbCredentials = parseDBConfiguration();
        this.systemConnection = createConnection(BaseDbWriter.SYSTEM_DB);
        try {
            this.databaseOverrideMap = Utils.parseSourceToDestinationDatabaseMap(
                    this.config.getString(
                            ClickHouseSinkConnectorConfigVariables.
                                    CLICKHOUSE_DATABASE_OVERRIDE_MAP
                                    .toString()));
        } catch (Exception e) {
            log.error("Error parsing database override map" + e);
        }
    }

    /**
     * Creates a connection to the specified database.
     *
     * @param database the database name
     * @return a Connection object to the given database
     */
    private Connection createConnection(String database) {
        String jdbcUrl = BaseDbWriter.getConnectionString(
                this.dbCredentials.getHostName(),
                this.dbCredentials.getPort(), "system");
        return openConnection(jdbcUrl, "Sink Connector Lightweight", database);
    }

    /**
     * The single place this writer obtains a JDBC connection. Every
     * connection the writer uses -- system and per-database -- comes through
     * here, so a test can substitute recording connections without a
     * ClickHouse server.
     *
     * @param jdbcUrl    the server URL to connect to
     * @param clientName the client name reported to the server
     * @param database   the database the connection is for
     * @return a connection
     */
    @VisibleForTesting
    Connection openConnection(String jdbcUrl, String clientName, String database) {
        return BaseDbWriter.createConnection(jdbcUrl,
                clientName,
                this.dbCredentials.getUserName(),
                this.dbCredentials.getPassword(),
                database, config);
    }

    /**
     * Retrieves the ClickHouse connection for the specified database.
     *
     * <p>If no connection exists, a new one is created and stored.
     *
     * @param databaseName the target database name
     * @return a Connection to the specified database
     */
    Connection getClickHouseConnection(String databaseName) {
        if (this.databaseToConnectionMap.containsKey(databaseName)) {
            return this.databaseToConnectionMap.get(databaseName);
        }
        String jdbcUrl = BaseDbWriter.getConnectionString(
                this.dbCredentials.getHostName(),
                this.dbCredentials.getPort(), databaseName);
        Connection conn = openConnection(jdbcUrl,
                BaseDbWriter.DATABASE_CLIENT_NAME, databaseName);
        this.databaseToConnectionMap.put(databaseName, conn);
        return conn;
    }

    /**
     * Closes every connection this writer holds -- the per-database
     * connections, the system connection, and the connection each cached
     * table writer holds -- and forgets them. Called when the engine stops
     * (the writer is discarded with its engine); without this its
     * connections were never closed. Mirrors
     * {@link ClickHouseBatchRunnable#closeConnections()}. Safe to call more
     * than once; a connection that fails to close is logged and skipped,
     * never rethrown.
     */
    public synchronized void closeConnections() {
        for (Map.Entry<String, Connection> entry : this.databaseToConnectionMap.entrySet()) {
            closeQuietly(entry.getValue(), entry.getKey());
        }
        if (this.topicToDbWriterMap != null) {
            for (Map.Entry<String, DbWriter> entry : this.topicToDbWriterMap.entrySet()) {
                DbWriter writer = entry.getValue();
                if (writer == null) {
                    continue;
                }
                Connection held = writer.heldConnection();
                // Already closed above when it is one of the per-database
                // connections; only a re-acquired handle is new here.
                if (held != null && !this.databaseToConnectionMap.containsValue(held)) {
                    closeQuietly(held, entry.getKey());
                }
            }
            this.topicToDbWriterMap.clear();
        }
        this.databaseToConnectionMap.clear();
        closeQuietly(this.systemConnection, BaseDbWriter.SYSTEM_DB);
        this.systemConnection = null;
    }

    /** Number of per-database connections currently held. Package-private for the test. */
    int openDatabaseConnections() {
        return this.databaseToConnectionMap.size();
    }

    private void closeQuietly(Connection conn, String databaseName) {
        if (conn == null) {
            return;
        }
        try {
            if (!conn.isClosed()) {
                conn.close();
            }
        } catch (SQLException e) {
            log.warn("Could not close the connection to `{}`: {}", databaseName, e.toString());
        }
    }

    @Override
    public void close() {
        closeConnections();
    }

    /**
     * Parses the database configuration from the connector config.
     *
     * @return a DBCredentials object with the parsed settings
     */
    private DBCredentials parseDBConfiguration() {
        DBCredentials dbCredentials = new DBCredentials();
        dbCredentials.setHostName(config.getString(
                ClickHouseSinkConnectorConfigVariables.
                        CLICKHOUSE_URL.toString()));
        dbCredentials.setPort(config.getInt(
                ClickHouseSinkConnectorConfigVariables.
                        CLICKHOUSE_PORT.toString()));
        dbCredentials.setUserName(config.getString(
                ClickHouseSinkConnectorConfigVariables.
                        CLICKHOUSE_USER.toString()));
        dbCredentials.setPassword(config.getString(
                ClickHouseSinkConnectorConfigVariables.
                        CLICKHOUSE_PASS.toString()));
        return dbCredentials;
    }

    /**
     * Persists a batch of records to ClickHouse.
     *
     * <p>This method groups records by topic, processes each group, and
     * acknowledges the records if processing is successful.
     *
     * <p>A batch that cannot be written raises
     * {@link BatchPersistenceException} rather than returning quietly, so the
     * Debezium engine stops instead of committing an offset past records that
     * never reached ClickHouse.
     *
     * @param records a list of ClickHouseStruct records to persist
     * @throws BatchPersistenceException if any topic in the batch could not be
     *         persisted
     */
    public void persistRecords(List<ClickHouseStruct> records) {
        // Per-batch progress line: INFO by design (spec 03.06 section 3.3) --
        // operators read the connector's progress from the log.
        log.info("****** Thread: " +
                Thread.currentThread().getName() +
                " Batch Size: " + records.size() +
                " ******");
        // Group records by topic name.
        // Create a new map of topic name to list of records.
        try {
            // If replication history is enabled, add the records to the history table.
            String sourceTimeZone = config.getString(ClickHouseSinkConnectorConfigVariables.SOURCE_DATETIME_TIMEZONE.toString());
            addRecordsToHistoryTable(records, sourceTimeZone);

            Map<String, List<ClickHouseStruct>> topicToRecordsMap =
                    new ConcurrentHashMap<>();
            records.forEach(record -> {
                String topicName = record.getTopic();
                // If the topic name is not present, create a new list and add
                // the record.
                if (topicToRecordsMap.containsKey(topicName) == false) {
                    List<ClickHouseStruct> recordsList =
                            new ArrayList<>();
                    recordsList.add(record);
                    topicToRecordsMap.put(topicName, recordsList);
                } else {
                    // If the topic name is present, add the record to the list.
                    List<ClickHouseStruct> recordsList =
                            topicToRecordsMap.get(topicName);
                    recordsList.add(record);
                    topicToRecordsMap.put(topicName, recordsList);
                }
            });
            boolean result = true;
            // For each topic, process the records.
            // topic name syntax is server.database.table
            boolean replicationHistoryEnabled = config.getBoolean(
                    ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString());
            boolean replicationLogOnly = config.getBoolean(
                    ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_REPLICATION_LOG_ONLY.toString());
            if (replicationLogOnly && replicationHistoryEnabled) {
                // Replication-log-only mode: the audit rows written above ARE
                // the replica; no data table is written, auto-created or
                // routed. Mirrors ClickHouseBatchRunnable.processBatch so the
                // two execution engines behave identically (Spec 12.05
                // section 3.1 and 3.3, Gap G-12.05-1; Spec 03.02 parity).
                // result stays true: the batch is acknowledged on the strength
                // of its audit rows (Spec 12.05 section 3.2).
                log.debug("Replication log only mode is enabled, skipping the processing of records");
            } else {
                for (Map.Entry<String, List<ClickHouseStruct>> entry :
                        topicToRecordsMap.entrySet()) {
                    result = processRecordsByTopic(entry.getKey(),
                            entry.getValue());
                    if (result == false) {
                        // Do NOT break and fall out of this method normally. A
                        // normal return tells the caller the batch was handled:
                        // the acknowledgement block below is skipped, so this
                        // batch is never committed, but the engine goes straight
                        // on to the NEXT batch and commits ITS offsets -- which
                        // are higher. The unwritten records are then behind the
                        // committed offset and are never replayed. That is the
                        // silent loss in issue #1285.
                        throw new BatchPersistenceException(String.format(
                                "Failed to persist %d record(s) for topic %s to "
                                + "ClickHouse. The most common cause is that the "
                                + "target table does not exist and "
                                + "auto.create.tables is disabled (see the "
                                + "TABLE METADATA not retrieved errors above). "
                                + "Failing the batch so its offset is not "
                                + "committed; the records are replayed from the "
                                + "last committed offset once the table exists.",
                                entry.getValue().size(), entry.getKey()));
                    }
                }
            }
            // acknowledge the records.
            if (result) {
                log.info("****** Acknowledging records ******");
                // Route through DebeziumOffsetManagement so this path uses the
                // SAME OFFSET_COMMIT_LOCK as the batch-runnable path. Calling
                // markProcessed()/markBatchFinished() directly here bypassed
                // the serialization entirely: markProcessed() mutates the
                // OffsetStorageWriter's pending-offset map, which is exactly
                // the state beginFlush() snapshots, so an unserialized
                // markProcessed() racing another thread's flush is what drives
                // "OffsetStorageWriter is already flushing".
                for (ClickHouseStruct record : records) {
                    if (record.getCommitter() == null
                            || record.getSourceRecord() == null) {
                        continue;
                    }
                    try {
                        DebeziumOffsetManagement.acknowledgeRecord(
                                record.getCommitter(),
                                record.getSourceRecord(),
                                record.isLastRecordInBatch());
                    } catch (InterruptedException e) {
                        // Preserve the interrupt and stop acknowledging:
                        // silently continuing would advance offsets for
                        // records whose commit never completed.
                        Thread.currentThread().interrupt();
                        log.error("Interrupted while acknowledging records", e);
                        throw new RuntimeException(e);
                    }
                    // NOTE: markBatchFinished() is deliberately NOT re-invoked
                    // here. acknowledgeRecord() above already performs it,
                    // under the shared OFFSET_COMMIT_LOCK, when
                    // isLastRecordInBatch() is true. Calling it again outside
                    // that lock is the unserialized second flush path that
                    // produced the stuck writer. It must stay removed.
                }
            }
        } catch (Exception e) {
            if (isOffsetWriterPoisoned(e)) {
                // Once the flush semaphore is leaked, offsets can never be
                // committed again in this JVM. Logging and returning normally
                // would let ClickHouse writes continue against a frozen binlog
                // position -- silent divergence, which is how
                // txnrepo-sink-staging ran ~8h behind while every batch
                // reported success. Propagate so the task stops.
                log.error("FATAL: the Debezium OffsetStorageWriter is stuck in "
                        + "the 'already flushing' state. Offsets can no longer "
                        + "be committed, so replication would keep writing rows "
                        + "while the binlog position stays frozen. Propagating "
                        + "to stop processing and prevent silent data "
                        + "divergence.");
                throw new BatchPersistenceException(
                        "OffsetStorageWriter is permanently stuck flushing; "
                                + "stopping to prevent silent data divergence",
                        e);
            }
            if (isInterrupt(e)) {
                // A normal return lets the inline caller continue to later
                // rows or DDL and commit past this unsuccessful batch. Preserve
                // cancellation, but propagate failure so replay remains possible.
                Thread.currentThread().interrupt();
                throw new BatchPersistenceException(
                        "Interrupted while persisting or acknowledging a batch of records to ClickHouse"
                                + topicsSuffix(records), e);
            }
            // Anything else means the batch did not reach ClickHouse.
            // Swallowing it here has exactly the same effect as the break
            // above: the batch is dropped, the engine moves on, and a later
            // batch commits an offset past these records. Unlike
            // ClickHouseBatchRunnable -- which keeps currentBatch non-null and
            // re-polls the SAME batch, so a failure there is retried -- this
            // writer is called once per batch and has no retry loop. The only
            // way for it to avoid losing data is to fail loudly.
            log.error("Error persisting records to ClickHouse", e);
            throw e instanceof BatchPersistenceException
                    ? (BatchPersistenceException) e
                    : new BatchPersistenceException(
                            "Failed to persist a batch of records to ClickHouse" + topicsSuffix(records), e);
        }
    }

    /**
     * Names the distinct source topics of a batch, so a batch failure says which topics it could
     * not persist. At most 10 names are listed; the rest are counted.
     */
    static String topicsSuffix(List<ClickHouseStruct> records) {
        java.util.Set<String> topics = new java.util.LinkedHashSet<>();
        if (records != null) {
            for (ClickHouseStruct record : records) {
                if (record != null && record.getTopic() != null) {
                    topics.add(record.getTopic());
                }
            }
        }
        if (topics.isEmpty()) {
            return "";
        }
        java.util.List<String> names = new ArrayList<>(topics);
        String listed = String.join(", ", names.subList(0, Math.min(10, names.size())));
        int more = names.size() - Math.min(10, names.size());
        return " (topics: " + listed + (more > 0 ? ", and " + more + " more" : "") + ")";
    }

    /**
     * Detects the unrecoverable "OffsetStorageWriter is already flushing"
     * condition.
     * <p>
     * {@code EmbeddedEngine.commitOffsets} returns early when {@code doFlush}
     * returns null WITHOUT calling {@code cancelFlush}, leaking the
     * OffsetStorageWriter's {@code flushInProgress} semaphore permanently.
     * Every subsequent {@code beginFlush()} in this JVM then throws. Because
     * the offset store writes asynchronously, ClickHouse inserts keep
     * succeeding while the committed binlog position never advances.
     * </p>
     *
     * @param e the exception thrown while persisting or acknowledging records.
     * @return true when offset commits can no longer succeed in this JVM.
     */
    private static boolean isOffsetWriterPoisoned(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (message != null
                    && message.contains(
                            "OffsetStorageWriter is already flushing")) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /**
     * Whether cancellation appears in this failure or the thread's state.
     *
     * @param e the exception to inspect
     * @return true when an InterruptedException appears in the cause chain or
     *         the current thread is interrupted
     */
    private static boolean isInterrupt(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof InterruptedException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return Thread.currentThread().isInterrupted();
    }

    /**
     * Signals that a batch could not be written to ClickHouse.
     *
     * <p>Thrown so the failure reaches the Debezium engine instead of being
     * logged and forgotten. The engine stops and restarts from the last
     * committed offset, which replays the records this batch failed to write.
     * The alternative -- returning normally -- leaves those records behind an
     * offset that a later batch commits, and they are lost for good.
     *
     * <p>See issue #1285.
     */
    public static class BatchPersistenceException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        public BatchPersistenceException(String message) {
            super(message);
        }

        public BatchPersistenceException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Function to persist records to binlog history table when replication history mode is enabled.
     * The ClickHouse zone is resolved only when replication history is enabled (spec 07.03 section 3.1.2):
     * the configured {@code clickhouse.datetime.timezone}, which is mandatory; an unresolvable one throws.
     * @param records
     * @param sourceTimeZone
     * @throws SQLException
     */
    private void addRecordsToHistoryTable(List<ClickHouseStruct> records, String sourceTimeZone) throws SQLException {
        if (config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString()) && records != null && !records.isEmpty()) {
            String databaseName = config.getString(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_DATABASE_NAME.toString());
            String tableName = config.getString(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_TABLE_NAME.toString());
            Connection databaseConn = getClickHouseConnection(databaseName);
            DbWriter writer = getDbWriterForTable(databaseName + "." + tableName, tableName, databaseName,
                    records.get(0), databaseConn);

            String serverTimeZone = getServerTimeZone(config).getId();
            BinLogHistory binLogHistory = new BinLogHistory();
            binLogHistory.addRecordsToHistoryTable(config, tableName, writer.getConnection(), "", records, sourceTimeZone, serverTimeZone);
        }
    }

    /**
     * Function to retrieve table name from topic name.
     *
     * @param topicName the topic name
     * @return Table Name
     */
    public String getTableFromTopic(String topicName) {
        String tableName = null;
        if (this.topic2TableMap.containsKey(topicName) == false) {
            boolean schemaPrefix = this.config != null &&
                    this.config.getBoolean(
                            ClickHouseSinkConnectorConfigVariables
                                    .CLICKHOUSE_TABLE_SCHEMA_PREFIX.toString());
            String schemaTemplate = this.config != null
                    ? this.config.getString(
                            ClickHouseSinkConnectorConfigVariables
                                    .CLICKHOUSE_COMMON_SCHEMA_TEMPLATE.toString())
                    : null;
            tableName = Utils.getTableNameFromTopic(topicName, schemaPrefix, schemaTemplate);
            this.topic2TableMap.put(topicName, tableName);
        } else {
            tableName = this.topic2TableMap.get(topicName);
        }
        return tableName;
    }

    /**
     * Returns a DbWriter for the specified topic, table, and database.
     *
     * @param topicName    the topic name
     * @param tableName    the table name
     * @param databaseName the database name
     * @param record       a ClickHouseStruct record for metadata
     * @param connection   the JDBC Connection to the database
     * @return a DbWriter instance for the given parameters
     */
    public DbWriter getDbWriterForTable(String topicName, String tableName,
                                        String databaseName,
                                        ClickHouseStruct record,
                                        Connection connection) {
        // Compare the cached writer's build version against the shared, monotonic
        // table version. A mismatch means a DDL invalidated this table after the
        // writer was built, so it must be rebuilt with the fresh schema.
        String fullyQualifiedTableName = databaseName + "." + tableName;
        long currentVersion = CacheInvalidationManager.getInstance()
                .getVersion(fullyQualifiedTableName);
        DbWriter writer = this.topicToDbWriterMap.get(topicName);
        boolean invalidated = false;
        if (writer != null) {
            if (writer.getCacheInvalidationVersion() == currentVersion) {
                return writer;
            }
            log.info("Invalidating cached DbWriter for {} after DDL (version {} -> {})",
                    topicName, writer.getCacheInvalidationVersion(), currentVersion);
            this.topicToDbWriterMap.remove(topicName);
            invalidated = true;
        }
        writer = new DbWriter(this.dbCredentials.getHostName(),
                this.dbCredentials.getPort(), databaseName, tableName,
                this.dbCredentials.getUserName(),
                this.dbCredentials.getPassword(), this.config, record,
                connection);
        writer.setCacheInvalidationVersion(currentVersion);
        this.topicToDbWriterMap.put(topicName, writer);
        // Log the resolved schema whenever this table has seen a DDL (version > 0).
        // This covers both rebuilding a stale writer and building a fresh writer at
        // the current version after a burst of DDLs, so the post-DDL schema is always
        // observable regardless of which thread ends up owning the writer.
        if (invalidated || currentVersion > 0) {
            logRefreshedColumns(topicName, writer, invalidated);
        }
        return writer;
    }

    /**
     * Logs the refreshed column name and type map of a DbWriter that was rebuilt
     * after a DDL cache invalidation.
     *
     * @param topicName the topic whose writer was rebuilt
     * @param writer    the freshly constructed DbWriter
     */
    private void logRefreshedColumns(String topicName, DbWriter writer, boolean rebuilt) {
        Map<String, String> cols = writer.getColumnNameToDataTypeMap();
        if (cols != null) {
            log.info("{} DbWriter schema for {} at cache version {} ({} columns): {}",
                    rebuilt ? "Rebuilt" : "Built", topicName,
                    writer.getCacheInvalidationVersion(), cols.size(), cols);
        }
    }

    /**
     * Returns the ClickHouse-side zone the sink writes DateTime values in: the configured
     * {@code clickhouse.datetime.timezone}, which is mandatory (Spec 07.03 section 3.1.2). The config
     * constructor refuses an unset value, and an unresolvable one throws here. The server's zone is never read.
     *
     * @param config the connector configuration
     * @return the configured ClickHouse zone
     */
    public ZoneId getServerTimeZone(
            ClickHouseSinkConnectorConfig config) {
        String userProvidedTimeZone = config.getString(
                ClickHouseSinkConnectorConfigVariables.
                        CLICKHOUSE_DATETIME_TIMEZONE.toString());
        return TimeZoneResolver.clickHouseZone(userProvidedTimeZone);
    }

    /**
     * Returns a usable connection to the system database, replacing the cached
     * one when it has been closed.
     * <p>
     * Same lifetime problem as in {@code ClickHouseBatchRunnable}: the
     * connection is opened once in the constructor and held for the life of the
     * task, but a pooled connection is returned, evicted or idle-reaped long
     * before then, after which every use throws
     * {@code SQLException: Connection is closed}. Fixed in both places so the
     * two executors do not diverge.
     *
     * @return a usable system-database connection, or null when one cannot be
     *         obtained (callers already handle a null connection).
     */
    private Connection systemConnection() {
        if (BaseDbWriter.isUnusable(this.systemConnection)) {
            closeQuietly(this.systemConnection, BaseDbWriter.SYSTEM_DB);
            this.systemConnection = createConnection(BaseDbWriter.SYSTEM_DB);
        }
        return this.systemConnection;
    }

    /**
     * Resolves the target ClickHouse database name for a topic and first record.
     * Applies replication history override, database prefix, schema template suffix,
     * and database override mapping.
     *
     * @param topicName   the Kafka/Debezium topic name
     * @param firstRecord the first record in the batch
     * @return the resolved ClickHouse database name
     */
    String resolveDatabaseName(String topicName, ClickHouseStruct firstRecord) {
        String databaseName = firstRecord != null ? firstRecord.getDatabase() : null;

        // Replication history routes every data table to the history database
        // (Spec 12.01 section 3.3). Gated on enable ALONE, exactly as
        // ClickHouseBatchRunnable.resolveDatabaseName is: log_only without
        // enable is the degenerate combination of Spec 12.01 section 3.4 and
        // must resolve like standard mode on both engines (Gap G-12.01-1,
        // Spec 03.02 parity).
        boolean replicationHistoryEnabled = config.getBoolean(
                ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString());

        if (replicationHistoryEnabled) {
            return config.getString(
                    ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_DATABASE_NAME.toString());
        }

        // Apply database prefix if configured (mirrors DebeziumChangeEventCapture and ClickHouseBatchRunnable)
        if (databaseName != null && this.config != null) {
            String dbPrefix = this.config.getString(
                    ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_COMMON_DATABASE_PREFIX.toString());
            databaseName = Utils.applyDatabasePrefix(databaseName, dbPrefix);
        }

        // Apply database schema suffix if configured (mirrors DebeziumChangeEventCapture and ClickHouseBatchRunnable)
        if (databaseName != null && this.config != null) {
            boolean dbSchemaSuffix = this.config.getBoolean(
                    ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATABASE_SCHEMA_SUFFIX.toString());
            String schemaTemplate = this.config.getString(
                    ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_COMMON_SCHEMA_TEMPLATE.toString());
            if (dbSchemaSuffix && schemaTemplate != null && !schemaTemplate.isEmpty()) {
                String schema = Utils.extractSchemaFromTopic(topicName);
                databaseName = Utils.applyDatabaseSchemaSuffix(databaseName, schemaTemplate, schema);
            }
        }

        // Check if user has overridden the database name (check both post-transform and pre-transform raw db)
        if (this.databaseOverrideMap.containsKey(databaseName)) {
            databaseName = this.databaseOverrideMap.get(databaseName);
        } else if (firstRecord != null && firstRecord.getDatabase() != null
                && this.databaseOverrideMap.containsKey(firstRecord.getDatabase())) {
            databaseName = this.databaseOverrideMap.get(firstRecord.getDatabase());
        }

        return databaseName;
    }

    /**
     * Processes records for the specified topic.
     *
     * <p>This function groups records by topic, retrieves the
     * corresponding table name and DbWriter, and processes the batch
     * by grouping records into insert queries and flushing them to
     * ClickHouse.
     *
     * @param topicName the topic name
     * @param records   a list of ClickHouseStruct records for the topic
     * @return true if processing succeeds; false otherwise
     * @throws Exception if an error occurs during processing
     */
    private boolean processRecordsByTopic(String topicName,
                                          List<ClickHouseStruct> records)
            throws Exception {
        boolean result = false;
        // Every record in this topic's retained list was already durably
        // written to ClickHouse on an earlier attempt within this retry
        // cycle (a prior chunk's executeBatch(), a flushStagedRows() flush,
        // an inline history statement, or a TRUNCATE/bulk-close; spec 03.06
        // section 3.5). There is nothing left to group or send: grouping
        // would skip every record and hand addToPreparedStatementBatch an
        // empty list of segments, which it correctly treats as the
        // unrelated defect of "grouped into nothing" (spec 04.01 section
        // 3.3) and fails loudly. Reaching this trivially-true state is not
        // that defect, so it is short-circuited here instead.
        if (!records.isEmpty() && records.stream().allMatch(ClickHouseStruct::isAppliedToClickHouse)) {
            return true;
        }
        //The user parameter will override the topic mapping to table.
        String tableName = getTableFromTopic(topicName);
        // Note: getting records.get(0) is safe as the topic name is same
        // for all records.
        ClickHouseStruct firstRecord = records.get(0);
        String databaseName = resolveDatabaseName(topicName, firstRecord);

        Connection databaseConn = getClickHouseConnection(databaseName);
        DbWriter writer = getDbWriterForTable(topicName, tableName, databaseName,
                firstRecord, databaseConn);
        if (writer == null || writer.wasTableMetaDataRetrieved() == false) {
            log.error(String.format(
                    "*** TABLE METADATA not retrieved for " +
                            "Database(%s), table(%s) retrying",
                    writer != null ? writer.getDatabaseName() : databaseName,
                    writer != null ? writer.getTableName() : tableName));
            if (writer == null) {
                writer = getDbWriterForTable(topicName, tableName,
                        databaseName, firstRecord, databaseConn);
            }
            if (writer != null && writer.wasTableMetaDataRetrieved() == false)
                writer.updateColumnNameToDataTypeMap();
            if (writer == null ||
                    writer.wasTableMetaDataRetrieved() == false) {
                // Three states produce an unresolved writer and they need
                // opposite responses (spec 08.07 sections 3.1 and 3.3). A table
                // the catalog positively reports missing can never settle by
                // retrying; left as a retry it fills the handoff FIFO and trips
                // the hard cap, which reads as a performance problem and names
                // neither the table nor the cause. A table the catalog reports
                // PRESENT whose engine or column list came back empty is a
                // retriable metadata read -- but the batch must not fall
                // through to the executor either: with engine == null the
                // version / sign / delete columns are unresolved and a DELETE
                // would land as a live row. Only an
                // inconclusive probe stays a plain retry.
                if (writer == null) {
                    log.error(String.format(
                            "*** TABLE METADATA not retrieved for " +
                                    "Database(%s), table(%s), retrying on next " +
                                    "attempt",
                            databaseName, tableName));
                    return false;
                }
                DbWriter.classifyUnresolvedWriter(writer,
                        writer.getDatabaseName() + "." + writer.getTableName());
                log.error(String.format(
                        "*** TABLE METADATA not retrieved for " +
                                "Database(%s), table(%s), retrying on next " +
                                "attempt",
                        writer.getDatabaseName(), writer.getTableName()));
                return false;
            }
        }
        // The executor is built only now, after the metadata-retry block above:
        // the version / sign / delete columns it binds are resolved by
        // DbWriter.updateColumnNameToDataTypeMap(), so a writer first built
        // while the table was missing has none of them until that refresh. An
        // executor built before it captured null and, for a custom
        // ReplacingMergeTree(ver, del), omitted both columns from the INSERT
        // (stored as 0: a delete landed as a live row). Past this point the
        // writer is non-null and its metadata is retrieved.
        final DbWriter resolvedWriter = writer;
        PreparedStatementExecutor preparedStatementExecutor =
                new PreparedStatementExecutor(
                        resolvedWriter.getReplacingMergeTreeDeleteColumn(),
                        resolvedWriter.isReplacingMergeTreeWithIsDeletedColumn(),
                        resolvedWriter.getSignColumn(),
                        resolvedWriter.getVersionColumn(),
                        resolvedWriter.getDatabaseName(),
                        getServerTimeZone(this.config),
                        // A supplier, not a snapshot: the sorting key is read on use.
                        resolvedWriter::getSortingKeyColumns);
        // Step 1: The Batch Insert with preparedStatement in JDBC works by
        // forming the Query and then adding records to the Batch.
        // This step creates an ordered list of segments, each a Map of
        // Query -> Records (List of ClickHouseStruct); a replicated TRUNCATE
        // is a segment of its own (spec 04.05).
        List<Map<MutablePair<String, Map<String, Integer>>,
                List<ClickHouseStruct>>> querySegments = new ArrayList<>();
        Map<TopicPartition, Long> partitionToOffsetMap = new HashMap<>();
        // The resolved engine columns (spec 08.01) must reach query
        // construction: a version / sign / delete column with a
        // non-default name is otherwise omitted from the INSERT and stored
        // as the type default for every row (spec 04.02 section 3.1).
        new GroupInsertQueryWithBatchRecords(writer.getVersionColumn(), writer.getSignColumn(),
                writer.getReplacingMergeTreeDeleteColumn())
                .groupQueryWithRecords(records, querySegments,
                        partitionToOffsetMap, this.config, tableName,
                        writer.getDatabaseName(), writer.getConnection(),
                        writer.getColumnNameToDataTypeMap());
        BlockMetaData bmd = new BlockMetaData();
        long maxBufferSize = this.config.getLong(
                ClickHouseSinkConnectorConfigVariables.
                        BUFFER_MAX_RECORDS.toString());
        // Step 2: Create a PreparedStatement and add the records to the
        // batch. In DbWriter, the query segments are converted to
        // PreparedStatements and added to the batch. The batch is then
        // executed and the records are flushed to ClickHouse.
        result = flushRecordsToClickHouse(topicName, writer, querySegments,
                bmd, maxBufferSize, preparedStatementExecutor);
        if (this.config.getBoolean(
                ClickHouseSinkConnectorConfigVariables.
                        ENABLE_KAFKA_OFFSET.toString())) {
            log.info("***** KAFKA OFFSET MANAGEMENT ENABLED *****");
            DbKafkaOffsetWriter dbKafkaOffsetWriter = new DbKafkaOffsetWriter(
                    dbCredentials.getHostName(), dbCredentials.getPort(),
                    dbCredentials.getDatabase(), "topic_offset_metadata",
                    dbCredentials.getUserName(), dbCredentials.getPassword(),
                    this.config, databaseConn);
            try {
                dbKafkaOffsetWriter.insertTopicOffsetMetadata(
                        partitionToOffsetMap);
            } catch (SQLException e) {
                log.error("Error persisting offsets to CH", e);
            }
        }
        return result;
    }

    /**
     * Function that flushes records to ClickHouse if there are minimum
     * records or if the flush timeout has reached.
     *
     * <p>This method creates a PreparedStatement batch from the grouped
     * queries and executes it, then updates metrics.
     *
     * @param topicName the topic name
     * @param writer the DbWriter for the table
     * @param querySegments the ordered segments of insert queries to records
     * @param bmd block metadata used for metrics
     * @param maxBufferSize the maximum buffer size before flushing
     * @param preparedStatementExecutor the executor to add batches
     * @return true if the flush succeeds; false otherwise
     * @throws Exception if an error occurs during batch execution
     */
    private boolean flushRecordsToClickHouse(String topicName, DbWriter writer,
                                             List<Map<MutablePair<String, Map<String, Integer>>,
                                                     List<ClickHouseStruct>>> querySegments, BlockMetaData bmd,
                                             long maxBufferSize,
                                             PreparedStatementExecutor preparedStatementExecutor)
            throws Exception {
        boolean result = false;
        synchronized (querySegments) {
            result = preparedStatementExecutor.addToPreparedStatementBatch(
                    topicName, querySegments, bmd, config,
                    writer.getConnection(), writer.getTableName(),
                    writer.getColumnNameToDataTypeMap(), writer.getEngine());
        }
        try {
            Metrics.updateMetrics(bmd);
        } catch (Exception e) {
            log.error("****** Error updating Metrics ******");
        }
        return result;
    }
}
