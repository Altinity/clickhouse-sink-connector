package com.altinity.clickhouse.sink.connector.executor;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.common.ClickHouseErrorClassifier;
import com.altinity.clickhouse.sink.connector.common.Metrics;
import com.altinity.clickhouse.sink.connector.common.MissingTargetTableException;
import com.altinity.clickhouse.sink.connector.common.TimeZoneResolver;
import com.altinity.clickhouse.sink.connector.common.Utils;
import com.altinity.clickhouse.sink.connector.db.*;
import com.altinity.clickhouse.sink.connector.db.batch.GroupInsertQueryWithBatchRecords;
import com.altinity.clickhouse.sink.connector.db.batch.PreparedStatementExecutor;
import com.altinity.clickhouse.sink.connector.db.operations.ClickHouseCreateDatabase;
import com.altinity.clickhouse.sink.connector.history.BinLogHistory;
import com.altinity.clickhouse.sink.connector.model.BlockMetaData;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import com.altinity.clickhouse.sink.connector.model.DBCredentials;
import com.altinity.clickhouse.sink.connector.model.RoutedBatch;
import com.google.common.annotations.VisibleForTesting;
import org.apache.commons.lang3.tuple.MutablePair;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.connect.source.SourceRecord;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Runnable object that will be called on a schedule to perform the
 * batch insert of records to ClickHouse.
 */
public class ClickHouseBatchRunnable implements Runnable {

    /**
     * Logger instance for the ClickHouseBatchRunnable class.
     */
    private static final Logger log = LogManager.getLogger(
            ClickHouseBatchRunnable.class);

    /**
     * Queue containing batches of ClickHouseStruct records.
     */
    private final LinkedBlockingQueue<List<ClickHouseStruct>> records;

    /**
     * Queue containing routed batches (for hash-based routing).
     */
    private final LinkedBlockingQueue<RoutedBatch> routedRecords;

    /**
     * Thread ID for this runnable (used for hash-based routing).
     * -1 means no hash-based routing (legacy mode).
     */
    private final int threadId;

    /**
     * Connector configuration.
     */
    private final ClickHouseSinkConnectorConfig config;

    /**
     * Connection used to create the Debezium storage database.
     */
    private Connection systemConnection;

    /**
     * Map of database name to ClickHouse Connection.
     */
    private Map<String, Connection> databaseToConnectionMap =
            new HashMap<>();

    /**
     * Closes every connection this worker holds -- the per-database
     * connections, the system connection, and the connection each cached
     * table writer holds -- and forgets them. Called by the engine once the
     * worker pool has terminated (spec 01.01 §3.3 step 4a): a worker is
     * discarded with its pool on every engine restart, and without this call
     * its connections were never returned or closed, so each restart leaked
     * {@code thread.pool.size} x databases of them. Safe to call more than
     * once; a connection that fails to close is logged and skipped, never
     * rethrown.
     *
     * <p>The writers matter because a writer's connection is not always one
     * of this worker's per-database connections: a writer is built on the
     * per-database connection, but {@code BaseDbWriter.getConnection()}
     * replaces a closed or evicted handle with a fresh checkout from the pool,
     * and that checkout is known to the writer alone. Closing only the
     * per-database map returned the stale original (a no-op) and left the
     * replacement checked out of the pool for the life of the process -- one
     * pool slot per reconnected writer per restart, until the pool ran dry.</p>
     */
    public synchronized void closeConnections() {
        for (Map.Entry<String, Connection> entry : this.databaseToConnectionMap.entrySet()) {
            closeQuietly(entry.getValue(), entry.getKey());
        }
        if (this.topicToDbWriterMap != null) {
            for (Map.Entry<String, DbWriter> entry : this.topicToDbWriterMap.entrySet()) {
                Connection held = entry.getValue().heldConnection();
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
            log.warn("Worker {}: could not close the connection to `{}`: {}", this.threadId, databaseName, e.toString());
        }
    }

    /**
     * Map of topic names to table names.
     */
    private final Map<String, String> topic2TableMap;

    /**
     * Topic names explicitly configured via clickhouse.topic2table.map at
     * construction time. Kept separate because getTableFromTopic() caches
     * derived names inside topic2TableMap.
     */
    private final Set<String> userTopicOverrides;

    /**
     * Map of topic name to DbWriter instance.
     *
     * <p>A {@link ConcurrentHashMap}, like the same map in
     * {@link ClickHouseBatchWriter}: this task runs on every thread of the batch
     * pool, and {@link #getDbWriterForTable} looks up, invalidates and inserts
     * on it. A plain {@code HashMap} corrupts under a concurrent resize, and the
     * check-then-act in the invalidation path would lose a writer another worker
     * had just built.</p>
     */
    private Map<String, DbWriter> topicToDbWriterMap;

    /**
     * Database credentials.
     */
    private DBCredentials dbCredentials;

    /**
     * Current batch of records being processed. In routing mode this may be
     * the concatenation, in dequeue order, of several queued handed-off groups
     * written as ONE batch (spec 03.03 section 3.1.1); {@link #currentGroups}
     * then holds the groups themselves for acknowledgement.
     */
    private List<ClickHouseStruct> currentBatch = null;

    /**
     * The handed-off groups behind {@link #currentBatch}, in the order they
     * were dequeued, when the worker coalesced more than one queued batch into
     * the current write; {@code null} when {@code currentBatch} IS the single
     * group (legacy mode, or a queue that held one batch). Each group is
     * reported to the offset FIFO exactly once, in this order, after the write
     * (spec 09.01 section 3.2).
     */
    private List<List<ClickHouseStruct>> currentGroups = null;

    /**
     * A batch taken from this worker's queue during the coalescing wait of the
     * previous write (spec 03.03 section 3.1.1 step 6) that did not fit that
     * write's bounds. It is older than anything still queued, so it opens the
     * next write; {@code null} otherwise. Its unit is outstanding in the offset
     * FIFO from its handoff, exactly like a queued batch.
     */
    private RoutedBatch carriedOver = null;

    /**
     * Shared watermark (owned by ClickHouseSinkTask): highest Kafka offset per
     * TopicPartition durably inserted into ClickHouse. Updated after each
     * successful flush so preCommit() only commits persisted offsets.
     */
    private final Map<TopicPartition, Long> durablyInsertedOffsets;

    /**
     * Map for overriding database names from source to destination.
     */
    private Map<String, String> databaseOverrideMap = new HashMap<>();

    /**
     * Sleep time in milliseconds after an exception occurs.
     */
    private static final long ERROR_SLEEP_TIME_MS = 10000;

    /**
     * Paces the retries of a batch that failed to reach ClickHouse: the delay
     * doubles per consecutive failure of the same batch up to a cap, and is
     * reset by a successful write (spec 10.02). Without it the scheduled tick
     * re-ran a failing batch every buffer.flush.time.ms (30 ms) against a
     * server that had just reported backpressure.
     */
    private final RetryBackoff retryBackoff;

    /**
     * Constructs a ClickHouseBatchRunnable (legacy mode without hash-based routing).
     *
     * <p>Backward-compatible overload for callers that do not track durable
     * offsets: a private (unshared) watermark is used, so the durable-offset
     * gating in {@code ClickHouseSinkTask.preCommit()} is a no-op for this
     * instance (pre-existing behaviour is preserved).</p>
     *
     * @param records        the queue of record batches
     * @param config         the connector configuration
     * @param topic2TableMap a map of topic names to table names
     */
    public ClickHouseBatchRunnable(
            LinkedBlockingQueue<List<ClickHouseStruct>> records,
            ClickHouseSinkConnectorConfig config,
            Map<String, String> topic2TableMap) {
        this(records, null, -1, config, topic2TableMap, new ConcurrentHashMap<>());
    }

    /**
     * Constructs a ClickHouseBatchRunnable (legacy mode without hash-based routing).
     *
     * @param records                the queue of record batches
     * @param config                 the connector configuration
     * @param topic2TableMap         a map of topic names to table names
     * @param durablyInsertedOffsets shared watermark of durably-inserted offsets
     */
    public ClickHouseBatchRunnable(
            LinkedBlockingQueue<List<ClickHouseStruct>> records,
            ClickHouseSinkConnectorConfig config,
            Map<String, String> topic2TableMap,
            Map<TopicPartition, Long> durablyInsertedOffsets) {
        this(records, null, -1, config, topic2TableMap, durablyInsertedOffsets);
    }

    /**
     * Constructs a ClickHouseBatchRunnable with hash-based routing.
     *
     * @param routedRecords  the queue of routed record batches
     * @param threadId       the thread ID for this runnable
     * @param config         the connector configuration
     * @param topic2TableMap a map of topic names to table names
     */
    public ClickHouseBatchRunnable(
            LinkedBlockingQueue<RoutedBatch> routedRecords,
            int threadId,
            ClickHouseSinkConnectorConfig config,
            Map<String, String> topic2TableMap) {
        this(null, routedRecords, threadId, config, topic2TableMap,
                new ConcurrentHashMap<>());
    }

    /**
     * Private constructor that initializes all fields.
     *
     * @param records        the queue of record batches (legacy mode)
     * @param routedRecords  the queue of routed record batches (hash-based routing)
     * @param threadId       the thread ID for this runnable (-1 for legacy mode)
     * @param config         the connector configuration
     * @param topic2TableMap a map of topic names to table names
     */
    private ClickHouseBatchRunnable(
            LinkedBlockingQueue<List<ClickHouseStruct>> records,
            LinkedBlockingQueue<RoutedBatch> routedRecords,
            int threadId,
            ClickHouseSinkConnectorConfig config,
            Map<String, String> topic2TableMap,
            Map<TopicPartition, Long> durablyInsertedOffsets) {
        this.records = records;
        this.routedRecords = routedRecords;
        this.threadId = threadId;
        this.config = config;
        this.durablyInsertedOffsets = durablyInsertedOffsets;
        if (topic2TableMap == null) {
            this.topic2TableMap = new HashMap();
            this.userTopicOverrides = Collections.emptySet();
        } else {
            this.topic2TableMap = topic2TableMap;
            this.userTopicOverrides = new HashSet<>(topic2TableMap.keySet());
        }
        //this.queryToRecordsMap = new HashMap<>();
        // A ConcurrentHashMap: this task runs on every thread of the batch pool
        // (clickhouse.thread.pool.size, default 10), and getDbWriterForTable mutates it.
        this.topicToDbWriterMap = new ConcurrentHashMap<>();
        //this.topicToRecordsMap = new HashMap<>();
        this.retryBackoff = new RetryBackoff(
                this.config.getLong(ClickHouseSinkConnectorConfigVariables
                        .BATCH_RETRY_BACKOFF_INITIAL_MS.toString()),
                this.config.getLong(ClickHouseSinkConnectorConfigVariables
                        .BATCH_RETRY_BACKOFF_MAX_MS.toString()));
        this.dbCredentials = parseDBConfiguration();
        this.systemConnection = createConnection(BaseDbWriter.SYSTEM_DB);
        try {
            this.databaseOverrideMap = Utils.parseSourceToDestinationDatabaseMap(
                    this.config.getString(
                            ClickHouseSinkConnectorConfigVariables.
                                    CLICKHOUSE_DATABASE_OVERRIDE_MAP.toString()));
        } catch (Exception e) {
            log.error("Error parsing database override map" + e);
        }
        
        if (threadId >= 0) {
            log.info("ClickHouseBatchRunnable initialized with thread ID: {}", threadId);
        }
    }

    /**
     * Creates a connection to the specified database.
     *
     * @param databaseName the database name
     * @return a Connection object to the given database
     */
    private Connection createConnection(String databaseName) {
        String jdbcUrl = BaseDbWriter.getConnectionString(
                this.dbCredentials.getHostName(),
                this.dbCredentials.getPort(), "system");
        return openConnection(jdbcUrl, databaseName);
    }

    /**
     * The single place this worker obtains a JDBC connection. Every
     * connection the worker uses -- system, per-database, bootstrap -- comes
     * through here, so a test can substitute recording or null connections
     * without a ClickHouse server.
     *
     * @param jdbcUrl      the server URL to connect to
     * @param databaseName the database the connection is for (pool key)
     * @return a connection, or null when one cannot be obtained
     */
    @VisibleForTesting
    Connection openConnection(String jdbcUrl, String databaseName) {
        return BaseDbWriter.createConnection(jdbcUrl,
                BaseDbWriter.DATABASE_CLIENT_NAME,
                this.dbCredentials.getUserName(),
                this.dbCredentials.getPassword(), databaseName, config);
    }

    /**
     * {@code host:port/database} keys whose {@code CREATE DATABASE IF NOT
     * EXISTS} has succeeded in this process. Shared by every worker: the
     * statement is needed once per database per process, not once per worker
     * per cache miss -- and never again on every batch while a connection to
     * that database cannot be obtained.
     */
    private static final java.util.Set<String> ENSURED_DATABASES =
            ConcurrentHashMap.newKeySet();

    /**
     * Retrieves the ClickHouse connection for the specified database.
     *
     * <p>If no connection is cached, this method ensures the database exists
     * (once per process, see {@link #ensureDatabaseExists}) and opens a new
     * connection. A connection that cannot be obtained is reported at ERROR
     * naming the database and is NOT cached, so the next lookup retries.
     *
     * @param databaseName the target database name
     * @return a Connection to the specified database, or null if none could
     *         be obtained
     */
    @VisibleForTesting
    Connection getClickHouseConnection(String databaseName) {
        if (this.databaseToConnectionMap.containsKey(databaseName)) {
            return this.databaseToConnectionMap.get(databaseName);
        }
        ensureDatabaseExists(databaseName);
        String jdbcUrl = BaseDbWriter.getConnectionString(
                this.dbCredentials.getHostName(),
                this.dbCredentials.getPort(), databaseName);
        Connection conn = openConnection(jdbcUrl, databaseName);
        // Only cache a usable connection. containsKey() above returns true for
        // a key mapped to null, so caching a failed connection would keep
        // returning null for this database until the connector restarts.
        if (conn != null) {
            this.databaseToConnectionMap.put(databaseName, conn);
        } else {
            // Never silent: the caller retries on the next tick, and the
            // operator must be able to see WHICH database cannot be reached.
            log.error("Could not obtain a ClickHouse connection to database `{}` on {}:{}; "
                            + "the batch will be retried on the next tick.",
                    databaseName, this.dbCredentials.getHostName(), this.dbCredentials.getPort());
        }
        return conn;
    }

    /**
     * Issues {@code CREATE DATABASE IF NOT EXISTS} for {@code databaseName}
     * unless this process has already done so successfully.
     *
     * <p>Exactly one statement per database per process. A failure -- no
     * system connection, or a rejected statement -- is reported at ERROR
     * naming the database and is NOT recorded as ensured, so the next cache
     * miss tries again. The caller still attempts the database connection in
     * either case: a user that may write to an existing database but lacks
     * {@code CREATE DATABASE} must not be blocked.
     *
     * @param databaseName the destination database
     */
    private void ensureDatabaseExists(String databaseName) {
        String host = this.dbCredentials.getHostName();
        Integer port = this.dbCredentials.getPort();
        String key = host + ":" + port + "/" + databaseName;
        if (ENSURED_DATABASES.contains(key)) {
            return;
        }
        String systemJdbcUrl = BaseDbWriter.getConnectionString(host, port, "system");
        Connection systemConn = openConnection(systemJdbcUrl, "system");
        if (systemConn == null) {
            log.error("Cannot ensure database `{}` exists on {}:{}: no ClickHouse connection could "
                            + "be obtained (server unreachable or credentials rejected). Will retry "
                            + "on the next lookup.", databaseName, host, port);
            return;
        }
        try {
            boolean useOnCluster = this.config.
                    getBoolean(ClickHouseSinkConnectorConfigVariables.AUTO_CREATE_TABLES_REPLICATED.toString());
            new ClickHouseCreateDatabase().createNewDatabase(systemConn, databaseName, useOnCluster, this.config);
            ENSURED_DATABASES.add(key);
        } catch (Exception e) {
            log.error("Error creating database `{}` on {}:{}: {}", databaseName, host, port,
                    e.toString(), e);
        } finally {
            try {
                systemConn.close();
            } catch (SQLException e) {
                log.error("Error closing connection after ensuring database `{}`: {}",
                        databaseName, e.toString());
            }
        }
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
     * Gets the server name from the topic name.
     * Topic name format is expected to be: server.database.table
     *
     * @param topicName The topic name
     * @return The server name, or null if not found
     */
    private String getServerNameFromTopic(String topicName) {
        if (topicName == null || topicName.isEmpty()) {
            return null;
        }

        String[] parts = topicName.split("\\.");
        if (parts.length >= 3) {
            return parts[0]; // First part is server name
        }
        return null;
    }

    /**
     * Main run loop of the thread, called on a schedule.
     * Default: 100 msecs
     */
    @Override
    public void run() {
        Long taskId = config.getLong(
                ClickHouseSinkConnectorConfigVariables.TASK_ID.toString());
        
        // Get source timezone from config
        String sourceTimeZone = config.getString(ClickHouseSinkConnectorConfigVariables.SOURCE_DATETIME_TIMEZONE.toString());
        // Get server timezone from config
        String serverTimeZone = config.getString(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATETIME_TIMEZONE.toString());
        String errorTableName = config.getString(ClickHouseSinkConnectorConfigVariables.ERROR_TABLE_NAME.toString());

        try {
            // Hash-routing mode (threadId >= 0 with a dedicated routed queue)
            // vs legacy single shared queue. In routing mode this runnable owns
            // exactly one queue and drains it in FIFO order, so same-table
            // batches (all routed to this thread) are applied in source order.
            if (this.routedRecords != null && this.threadId >= 0) {
                runWithHashRouting(taskId, sourceTimeZone, serverTimeZone, errorTableName);
            } else {
                runLegacyMode(taskId, sourceTimeZone, serverTimeZone, errorTableName);
            }
        } catch (Exception e) {
            log.error(String.format(
                            "ClickHouseBatchRunnable exception - Task(%s)", taskId),
                    e);
            if(config.getBoolean(ClickHouseSinkConnectorConfigVariables.ERROR_LOGGING_ENABLE.toString())){
                logErrorToClickHouse(e, taskId, errorTableName);
            }

            // A poisoned OffsetStorageWriter is NOT retriable, and must be
            // checked before the ClickHouse classifier, which sees no
            // ClickHouse error code and defaults it to UNKNOWN/retriable. With
            // errors.max.retries = -1 that means retrying forever, and because
            // the offset store writes asynchronously the ClickHouse inserts
            // keep succeeding while the committed binlog position stays
            // frozen -- replication silently diverges instead of failing.
            // Observed on txnrepo-sink-staging (2026-09-10/11): ~8h of
            // "Retriable ClickHouse error (Code: -1, Category: UNKNOWN)" while
            // the committed offset never moved past its 13:29 event.
            if (isOffsetWriterPoisoned(e)) {
                log.error("FATAL: the Debezium OffsetStorageWriter is stuck in "
                        + "the 'already flushing' state -- Task({}). Offsets "
                        + "can no longer be committed in this JVM, so "
                        + "replication would keep writing rows against a "
                        + "frozen binlog position. Stopping the task to "
                        + "prevent silent data divergence; a restart resumes "
                        + "from the last committed offset.", taskId);
                // currentBatch is deliberately NOT cleared: its handoff unit
                // must stay outstanding so no control-record offset can pass
                // it while the engine is being stopped (spec 03.01 section 3.3).
                throw new RuntimeException(
                        "OffsetStorageWriter is permanently stuck flushing; "
                                + "stopping to prevent silent data divergence",
                        e);
            }

            // An offset-bookkeeping failure (PR #1437 review, Low item 1) is
            // not a ClickHouse error: the rows are already durably written
            // (WRITTEN-ONCE), and ClickHouseErrorClassifier finds no
            // ClickHouse error code in it, so classify(e) below would
            // otherwise default it to "Retriable ClickHouse error (Code: -1,
            // Category: UNKNOWN)" -- indistinguishable from a real ClickHouse
            // outage. Logging it under its own name here means an operator
            // (or an alert keyed on the log line) does not chase a ClickHouse
            // problem that does not exist. The next drain still retries the
            // acknowledgement (see OffsetAcknowledgementFailureTest); this
            // worker just continues its normal retry/backoff loop afterwards.
            if (isOffsetAcknowledgementFailure(e)) {
                log.warn("Offset acknowledgement error -- Task({}): the written rows are durably in "
                        + "ClickHouse, but reporting one or more groups to the handoff FIFO failed "
                        + "({}). Not a ClickHouse error: the next drain -- triggered by any later "
                        + "write -- retries the acknowledgement.", taskId, rootCauseMessage(e));
                long delayMs = retryBackoff.nextDelayMs(currentBatch);
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return;
            }

            // Classify the error to decide whether to retry or stop
            ClickHouseErrorClassifier.ErrorCategory category = ClickHouseErrorClassifier.classify(e);
            int errorCode = ClickHouseErrorClassifier.extractErrorCode(e);

            if (category == ClickHouseErrorClassifier.ErrorCategory.FATAL) {
                log.error("FATAL ClickHouse error (Code: {}) -- this batch will never succeed. " +
                          "Stopping this worker; the engine is stopped on the next source " +
                          "batch (a dead worker is detected by the capture loop). " +
                          "Manual intervention required.", errorCode);
                // currentBatch is deliberately NOT cleared: the batch's handoff
                // unit stays outstanding, so no control-record offset can pass
                // its rows and every younger unit stays parked behind it. The
                // throw ends this scheduled task; DebeziumChangeEventCapture
                // sees the terminated future and stops the engine LOUDLY with
                // this cause (spec 03.01 section 3.3) instead of leaving a
                // silently stalled pipeline behind.
                throw new RuntimeException("Fatal ClickHouse error, stopping task", e);
            } else {
                long delayMs = retryBackoff.nextDelayMs(currentBatch);
                log.warn("Retriable ClickHouse error (Code: {}, Category: {}) -- the same "
                         + "batch will be retried in {} ms (consecutive failures: {}). Every "
                         + "table hashed to this worker waits behind it until it succeeds.",
                         errorCode, category, delayMs, retryBackoff.consecutiveFailures());
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /**
     * Detects the unrecoverable "OffsetStorageWriter is already flushing"
     * condition.
     * <p>
     * {@code EmbeddedEngine.commitOffsets} returns early when {@code doFlush}
     * returns null WITHOUT calling {@code cancelFlush}, leaking the
     * OffsetStorageWriter's {@code flushInProgress} semaphore permanently, so
     * every subsequent {@code beginFlush()} in this JVM throws.
     * </p>
     *
     * @param e the exception thrown while processing a batch.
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
     * Whether {@code e} is (or wraps) an {@link OffsetAcknowledgementException}
     * (PR #1437 review, Low item 1): a failure to report already-written rows
     * to the handoff FIFO, as opposed to a ClickHouse write failure.
     *
     * @param e the exception thrown while processing a batch.
     * @return true when this is an offset-acknowledgement failure, not a
     *         ClickHouse error.
     */
    private static boolean isOffsetAcknowledgementFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof OffsetAcknowledgementException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /**
     * The message of the innermost cause of {@code e}, for a one-line log
     * summary of what actually failed underneath an
     * {@link OffsetAcknowledgementException} wrapper.
     */
    private static String rootCauseMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage();
        return message != null ? message : root.toString();
    }

    /**
     * Run loop for hash-based routing mode.
     * <p>
     * This runnable owns a dedicated queue ({@code routedRecords}) that receives
     * ONLY the batches routed to this thread (all batches for a given table hash
     * to one thread). It therefore drains its own queue in FIFO order and never
     * needs to inspect {@code assignedThreadId} or re-enqueue a sibling's batch.
     * The old shared-queue design (one queue, every thread filtering by id and
     * putting non-matching batches back at the tail) reordered same-table batches
     * under contention; per-thread queues remove that race.
     */
    private void runWithHashRouting(Long taskId, String sourceTimeZone, String serverTimeZone, String errorTableName) throws Exception {
        // Poll from this thread's own queue until it is empty.
        while (routedRecords.size() > 0 || currentBatch != null || carriedOver != null) {
            // If the thread is interrupted, exit.
            if (Thread.currentThread().isInterrupted()) {
                log.info("Thread {} is interrupted, exiting - Java Thread ID: {}",
                        threadId, Thread.currentThread().getId());
                return;
            }

            if (currentBatch == null) {
                // A batch taken from the queue during the previous write's wait
                // that did not fit that write is written first (spec 03.03
                // section 3.1.1 step 6): it is older than anything still queued.
                RoutedBatch routedBatch = carriedOver != null ? carriedOver : routedRecords.poll();
                carriedOver = null;
                if (routedBatch == null) {
                    // No records in the queue.
                    continue;
                }
                log.debug("Thread {} picked up batch for table: {}", threadId, routedBatch.getTableName());
                coalesceQueuedBatches(routedBatch);
            } else {
                log.debug("***** Thread {} RETRYING the same batch again", threadId);
            }

            // Process the batch (rest of the logic stays the same)
            processBatch(sourceTimeZone, serverTimeZone);
        }
    }

    /**
     * Makes {@code first} -- and every batch already queued behind it that fits
     * -- the current write (spec 03.03 section 3.1.1). Groups are taken from the
     * head of this worker's own queue in FIFO order, never split, and never
     * taken past {@code buffer.max.records} rows or {@code buffer.max.bytes}
     * estimated bytes in total (the same bounds one INSERT is chunked to, spec
     * 03.06); a group larger than either bound on its own is still written,
     * alone, as before. Every queued batch is a handed-off group whose unit is
     * already outstanding in the offset FIFO, so writing several of them in one
     * INSERT changes how many round trips and parts they cost, not what is
     * written or in which order: the concatenation preserves dequeue (handoff,
     * i.e. binlog) order, and {@code processBatch} still splits it by table
     * with each table's rows in that order.
     */
    private void coalesceQueuedBatches(RoutedBatch first) throws InterruptedException {
        long maxRows = config.getLong(ClickHouseSinkConnectorConfigVariables.BUFFER_MAX_RECORDS.toString());
        long maxBytes = config.getLong(ClickHouseSinkConnectorConfigVariables.BUFFER_MAX_BYTES.toString());
        long waitMs = config.getLong(ClickHouseSinkConnectorConfigVariables.COALESCE_MAX_WAIT_MS.toString());
        List<List<ClickHouseStruct>> groups = new ArrayList<>();
        groups.add(first.getBatch());
        long rows = first.getBatch().size();
        long bytes = estimatedBytes(first.getBatch());
        RoutedBatch next;
        // Only this worker ever dequeues from its queue, so peek-then-poll
        // cannot lose a batch to another consumer.
        while ((next = routedRecords.peek()) != null) {
            List<ClickHouseStruct> group = next.getBatch();
            long groupRows = group.size();
            long groupBytes = estimatedBytes(group);
            if ((maxRows > 0 && rows + groupRows > maxRows)
                    || (maxBytes > 0 && bytes + groupBytes > maxBytes)) {
                break;
            }
            routedRecords.poll();
            groups.add(group);
            rows += groupRows;
            bytes += groupBytes;
        }
        // Time-bounded coalescing (spec 03.03 section 3.1.1 step 6): while the
        // write is still under both bounds and the queue is empty, wait up to
        // coalesce.max.wait.ms for more batches instead of writing a small one.
        // Each INSERT is one ClickHouse part per partition it touches, so
        // writing every poll as it arrives creates parts of a few thousand rows
        // at the source's poll rate -- ten workers on one hot table multiply
        // that by ten. A batch taken during the wait that does not fit is kept
        // as carriedOver and opens the next write; nothing is ever split or
        // reordered, and every batch is already outstanding in the offset FIFO.
        if (waitMs > 0 && routedRecords.peek() == null
                && (maxRows <= 0 || rows < maxRows) && (maxBytes <= 0 || bytes < maxBytes)) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
            while ((maxRows <= 0 || rows < maxRows) && (maxBytes <= 0 || bytes < maxBytes)) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    break;
                }
                RoutedBatch more = routedRecords.poll(left, TimeUnit.NANOSECONDS);
                if (more == null) {
                    break;
                }
                List<ClickHouseStruct> group = more.getBatch();
                long groupRows = group.size();
                long groupBytes = estimatedBytes(group);
                if ((maxRows > 0 && rows + groupRows > maxRows)
                        || (maxBytes > 0 && bytes + groupBytes > maxBytes)) {
                    carriedOver = more;
                    break;
                }
                groups.add(group);
                rows += groupRows;
                bytes += groupBytes;
                // Take whatever arrived together with it without waiting again.
                while ((next = routedRecords.peek()) != null) {
                    List<ClickHouseStruct> g = next.getBatch();
                    long gr = g.size();
                    long gb = estimatedBytes(g);
                    if ((maxRows > 0 && rows + gr > maxRows) || (maxBytes > 0 && bytes + gb > maxBytes)) {
                        break;
                    }
                    routedRecords.poll();
                    groups.add(g);
                    rows += gr;
                    bytes += gb;
                }
            }
        }
        if (groups.size() == 1) {
            currentBatch = first.getBatch();
            currentGroups = null;
            return;
        }
        List<ClickHouseStruct> merged = new ArrayList<>((int) Math.min(rows, Integer.MAX_VALUE));
        for (List<ClickHouseStruct> group : groups) {
            merged.addAll(group);
        }
        currentBatch = merged;
        currentGroups = groups;
        log.debug("Thread {} coalesced {} queued batches ({} rows) into one write", threadId,
                groups.size(), rows);
    }

    /** The handoff byte estimate of a group (spec 01.05 section 3.4 item 7); 0 when unstamped. */
    private static long estimatedBytes(List<ClickHouseStruct> group) {
        long bytes = 0L;
        for (ClickHouseStruct record : group) {
            if (record != null) {
                bytes += Math.max(0L, record.getEstimatedBytes());
            }
        }
        return bytes;
    }

    /**
     * Run loop for legacy mode (no hash-based routing).
     */
    private void runLegacyMode(Long taskId, String sourceTimeZone, String serverTimeZone, String errorTableName) throws Exception {
        // Poll from Queue until its empty.
        while (records.size() > 0 || currentBatch != null) {
            // If the thread is interrupted, the exit.
            if (Thread.currentThread().isInterrupted()) {
                log.info("Thread is interrupted, exiting - Thread ID: " +
                        Thread.currentThread().getId());
                return;
            }
            if (currentBatch == null) {
                currentBatch = records.poll();
                if (currentBatch == null) {
                    // No records in the queue.
                    continue;
                }
            } else {
                log.debug("***** RETRYING the same batch again");
            }

            // Process the batch (rest of the logic stays the same)
            processBatch(sourceTimeZone, serverTimeZone);
        }
    }

    /**
     * Common batch processing logic used by both hash-based routing and legacy mode.
     * 
     * @param sourceTimeZone Source timezone configuration
     * @param serverTimeZone Server timezone configuration
     * @throws Exception if processing fails
     */
    private void processBatch(String sourceTimeZone, String serverTimeZone) throws Exception {
        // If replication history is enabled, add the records to the history table.
        addRecordsToHistoryTable(currentBatch, sourceTimeZone, serverTimeZone);

        ///// ***** START PROCESSING BATCH **************************
        // The batch was registered with its handoff sequence by the producer
        // before it was enqueued (spec 09.01 section 3.1); there is nothing to
        // register on pick-up.
        // Per-batch progress line: INFO by design (spec 03.06 section 3.3) --
        // operators read the connector's progress from the log.
        log.info("****** Thread: " +
                Thread.currentThread().getName() +
                " Batch Size: " + currentBatch.size() +
                " ******");
        // Group records by topic name.
        // Create a new map of topic name to list of records.
        Map<String, List<ClickHouseStruct>> topicToRecordsMap =
                new ConcurrentHashMap<>();
        currentBatch.forEach(record -> {
            String topicName = record.getTopic();
            // If the topic name is not present, create a new list and
            // add the record.
            if (topicToRecordsMap.containsKey(topicName) == false) {
                List<ClickHouseStruct> recordsList = new ArrayList<>();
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
        if(replicationLogOnly && replicationHistoryEnabled)  { 
            // skip the following for loop and continue to the next step
            log.debug("Replication log only mode is enabled, skipping the processing of records");
            // The records were handed to the history table above, so they are
            // processed as far as this mode goes: report their offsets, lag
            // and binlog position, which are otherwise only updated by the
            // regular write path that this mode skips.
            updateMetricsForBatchWithoutTableWrite(currentBatch);
            // The audit rows ARE the replica in this mode (spec 12.05 sections
            // 3.1 and 3.2), so once addRecordsToHistoryTable returned without
            // throwing they are durable and this batch's offsets may be
            // committed. Without this merge durablyInsertedOffsets stayed empty
            // for every partition, ClickHouseSinkTask.preCommit fell through to
            // "trust Connect's offset", and Connect could commit past queued
            // batches whose binlog_history rows were never written -- silent
            // loss of audit rows on a restart. A throw from
            // addRecordsToHistoryTable skips this block, so a failed audit
            // write never advances the watermark.
            mergeDurablyInsertedOffsets(currentBatch);
        } else {
            for (Map.Entry<String, List<ClickHouseStruct>> entry :
                    topicToRecordsMap.entrySet()) {

                result = processRecordsByTopic(entry.getKey(),
                        entry.getValue());

                if (result == false) {
                    log.error("Error processing records for topic: " +
                            entry.getKey());
                    break;
                }
            }
        }
            
        
        if (result) {
            // WRITTEN-ONCE (spec 09.01 section 3.2). The rows are durably in
            // ClickHouse, so this worker is finished with the batch whatever
            // happens to its offset: drop it BEFORE handing it to the FIFO.
            // Keeping a written batch as currentBatch while its offset waited
            // for older batches made the run loop re-execute it -- and
            // re-insert its rows -- on every tick until it became committable
            // (rows present 3x in non-FINAL reads; write amplification).
            // Whether the offset is acknowledged now (this is the oldest
            // outstanding unit) or later (parked; drained by whichever call
            // acknowledges the head) is the FIFO's concern, not the worker's.
            // A coalesced write (spec 03.03 section 3.1.1) reports every group
            // it contained, once each, in dequeue order; a single-group write
            // reports the group itself.
            List<List<ClickHouseStruct>> writtenGroups = currentGroups != null
                    ? currentGroups : Collections.singletonList(currentBatch);
            currentBatch = null;
            currentGroups = null;
            retryBackoff.reset();
            // Report every group of this write in ONE call (PR #1437 review).
            // Calling checkIfBatchCanBeCommitted once per group in a loop
            // recorded group N's unit only after groups 1..N-1 had already
            // returned, so a drain failure on an early group (a Debezium
            // markBatchFinished() failure, or the FIFO's own corruption
            // checks) left every later group's unit permanently un-recorded:
            // its remainingGroups never reached zero, so it could never be
            // acknowledged (spec 09.01 section 3.2). reportWritten marks
            // every group written BEFORE attempting the one drain this write
            // is allowed, so a drain failure can no longer erase bookkeeping
            // it never reached; it still rethrows (silence is the enemy --
            // Low item #1 classifies this failure as an offset-acknowledgement
            // failure, not a ClickHouse error, in the catch block of run()).
            try {
                DebeziumOffsetManagement.reportWritten(writtenGroups);
            } catch (RuntimeException | InterruptedException e) {
                throw new OffsetAcknowledgementException(
                        "failed to acknowledge one or more written groups of this coalesced batch; "
                                + "the rows are durably in ClickHouse (WRITTEN-ONCE) but their offset(s) "
                                + "could not be reported to the handoff FIFO", e);
            }
        } else {
            // Not written (e.g. table metadata not yet retrievable): keep the
            // batch and retry it, but not every 30 ms (spec 10.02).
            long delayMs = retryBackoff.nextDelayMs(currentBatch);
            log.warn("Batch not written to ClickHouse; retrying the same batch in {} ms "
                    + "(consecutive failures: {})", delayMs, retryBackoff.consecutiveFailures());
            Thread.sleep(delayMs);
        }
        Thread.sleep(config.getLong(
                ClickHouseSinkConnectorConfigVariables.
                        BUFFER_FLUSH_TIME.toString()));
        ///// ***** END PROCESSING BATCH **************************
    }

    /**
     * Runs {@link #processBatch} for one batch, so the branches that need a
     * ClickHouse connection to reach can be driven with that call overridden.
     *
     * @param batch          the batch to process as the worker's current one.
     * @param sourceTimeZone the configured source zone (unused by the log-only branch).
     * @param serverTimeZone the configured server zone (unused by the log-only branch).
     * @throws Exception whatever the batch processing throws.
     */
    @VisibleForTesting
    void processBatchForTest(List<ClickHouseStruct> batch, String sourceTimeZone,
                             String serverTimeZone) throws Exception {
        List<ClickHouseStruct> savedBatch = this.currentBatch;
        List<List<ClickHouseStruct>> savedGroups = this.currentGroups;
        try {
            this.currentBatch = batch;
            this.currentGroups = null;
            processBatch(sourceTimeZone, serverTimeZone);
        } finally {
            // The production instance's coalesced-group bookkeeping is restored even
            // when the batch throws, so this test hook can never leave the worker's
            // current batch / groups nulled behind it.
            this.currentBatch = savedBatch;
            this.currentGroups = savedGroups;
        }
    }

    /**
     * Publishes the batch's metrics (partition offsets, source and Debezium lag,
     * binlog position, GTID) for a batch that never goes through the table write
     * path, as {@code replication_log_only} batches do. Failing to publish never
     * fails the batch, as on the regular write path.
     *
     * @param batch the records of the batch.
     */
    @VisibleForTesting
    void updateMetricsForBatchWithoutTableWrite(List<ClickHouseStruct> batch) {
        BlockMetaData bmd = new BlockMetaData();
        for (ClickHouseStruct record : batch) {
            try {
                bmd.update(record);
            } catch (Exception e) {
                log.error("**** ERROR: updating Prometheus", e);
            }
        }
        try {
            Metrics.updateMetrics(bmd);
        } catch (Exception e) {
            log.error("****** Error updating Metrics ******", e);
        }
    }

    /**
     * Function to persist records to binlog history table when replication history mode is enabled.
     * @param records
     * @param sourceTimeZone
     * @param serverTimeZone
     * @throws SQLException
     */
    @VisibleForTesting
    void addRecordsToHistoryTable(List<ClickHouseStruct> records, String sourceTimeZone, String serverTimeZone) throws SQLException {
        if(config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString())) {
            String databaseName = config.getString(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_DATABASE_NAME.toString());
            String tableName = config.getString(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_TABLE_NAME.toString());
            Connection databaseConn = getClickHouseConnection(databaseName);
            DbWriter writer = getDbWriterForTable(databaseName + "." + tableName, tableName, databaseName,
                    records.get(0), databaseConn);

            BinLogHistory binLogHistory = new BinLogHistory();
            binLogHistory.addRecordsToHistoryTable(config, tableName, writer.getConnection(), "", records, sourceTimeZone, serverTimeZone);
        }
    }

    /**
     * Retrieves the table name from the given topic name.
     *
     * @param topicName the topic name
     * @return the corresponding table name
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
            boolean sameTarget = Objects.equals(databaseName, writer.getDatabaseName())
                    && Objects.equals(tableName, writer.getTableName());
            if (sameTarget && writer.getCacheInvalidationVersion() == currentVersion) {
                return writer;
            }
            if (sameTarget) {
                log.info("Invalidating cached DbWriter for {} after DDL (version {} -> {})",
                        topicName, writer.getCacheInvalidationVersion(), currentVersion);
            } else {
                log.info("Replacing cached DbWriter for {} because target changed ({}.{} -> {}.{})",
                        topicName, writer.getDatabaseName(), writer.getTableName(),
                        databaseName, tableName);
            }
            // Conditional remove: only the stale writer is evicted. A worker that
            // rebuilt this topic concurrently has already put a current writer
            // here, and an unconditional remove would evict THAT one.
            this.topicToDbWriterMap.remove(topicName, writer);
            invalidated = sameTarget;
        }
        writer = new DbWriter(this.dbCredentials.getHostName(),
                this.dbCredentials.getPort(), databaseName, tableName,
                this.dbCredentials.getUserName(),
                this.dbCredentials.getPassword(), this.config, record,
                connection);
        writer.setCacheInvalidationVersion(currentVersion);
        // The last builder of a given cache version wins. A rebuild triggered by a
        // competing invalidation is idempotent -- both writers read the same
        // ClickHouse schema at the same table version -- so no lock is needed
        // around the check-then-act above (and holding one across the DbWriter
        // constructor would serialise every pool worker on a metadata read).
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
    public ZoneId getServerTimeZone(ClickHouseSinkConnectorConfig config) {
        String userProvidedTimeZone = config.getString(
                ClickHouseSinkConnectorConfigVariables.
                        CLICKHOUSE_DATETIME_TIMEZONE.toString());
        return TimeZoneResolver.clickHouseZone(userProvidedTimeZone);
    }

    /**
     * Returns a usable connection to the system database, replacing the cached
     * one when it has been closed.
     * <p>
     * {@code systemConnection} is opened once in the constructor and then held
     * for the lifetime of the task. A pooled connection does not stay open that
     * long: it gets returned to the pool, evicted, or reaped after an idle
     * period, and every later use of the stale handle throws
     * {@code SQLException: Connection is closed}. The only caller
     * ({@link #getServerTimeZone}) runs on every batch, so a single closed
     * handle produced one full stack trace per batch for the rest of the run —
     * 1.17M log lines in CI — while the timezone silently fell back to the
     * default. Re-opening when the handle is unusable keeps the connection
     * valid for the life of the task.
     *
     * @return a usable system-database connection, or null when one cannot be
     *         obtained (callers already handle a null connection).
     */
    private Connection systemConnection() {
        if (BaseDbWriter.isUnusable(this.systemConnection)) {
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

        // If replication history is enabled, set database name to the replication history database name
        if (config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString())) {
            return config.getString(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_DATABASE_NAME.toString());
        }

        // Apply database prefix if configured (mirrors DebeziumChangeEventCapture.extractDatabaseNameFromRecord)
        if (databaseName != null && this.config != null) {
            String dbPrefix = this.config.getString(
                    ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_COMMON_DATABASE_PREFIX.toString());
            databaseName = Utils.applyDatabasePrefix(databaseName, dbPrefix);
        }

        // Apply database schema suffix if configured (mirrors DebeziumChangeEventCapture.extractDatabaseNameFromRecord)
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
     * <p>This function groups records by topic, retrieves the corresponding
     * table name and DbWriter, and processes the batch by grouping records
     * into insert queries and flushing them to ClickHouse.
     *
     * @param topicName the topic name
     * @param records   a list of ClickHouseStruct records for the topic
     * @return true if processing succeeds; false otherwise
     * @throws Exception if an error occurs during processing
     */
    /**
     * Advances the shared durable-offset watermark over every record of a batch
     * that is now durably in ClickHouse (max offset per {@code TopicPartition}).
     *
     * <p>Called only after the rows are durable -- never on a failure path --
     * so {@code ClickHouseSinkTask.preCommit()} can only commit offsets whose
     * rows are actually written (spec 09.01 section 3.2).</p>
     *
     * @param records the records whose rows are durable; null entries and
     *                records without a topic or partition are skipped.
     */
    void mergeDurablyInsertedOffsets(List<ClickHouseStruct> records) {
        if (records == null) {
            return;
        }
        for (ClickHouseStruct record : records) {
            if (record.getKafkaPartition() == null || record.getTopic() == null) {
                continue;
            }
            this.durablyInsertedOffsets.merge(
                    new TopicPartition(record.getTopic(), record.getKafkaPartition()),
                    record.getKafkaOffset(), Math::max);
        }
    }

    boolean processRecordsByTopic(String topicName,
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
        //
        // The short-circuit still advances the durable watermark over these
        // records, exactly as the grouping path folds the offset of an
        // already-applied record into partitionToOffsetMap (spec 03.06
        // section 3.5): the attempt that wrote them may have returned false
        // before reaching the merge below, and the watermark must reflect
        // every row that is actually durable, whichever attempt wrote it.
        if (!records.isEmpty() && records.stream().allMatch(ClickHouseStruct::isAppliedToClickHouse)) {
            mergeDurablyInsertedOffsets(records);
            return true;
        }
        // Explicit user topic-to-table mappings override source metadata;
        // otherwise prefer source.table so Debezium topic sanitization (e.g.
        // spaces replaced with underscores) does not target the wrong table.
        if (records.isEmpty()) {
            return true;
        }
        int runStart = 0;
        ClickHouseStruct runFirst = records.get(0);
        String runDb = resolveDatabaseName(topicName, runFirst);
        String runTable = resolveTableName(topicName, runFirst);
        for (int i = 1; i <= records.size(); i++) {
            boolean atEnd = i == records.size();
            ClickHouseStruct next = atEnd ? null : records.get(i);
            String nextDb = atEnd ? null : resolveDatabaseName(topicName, next);
            String nextTable = atEnd ? null : resolveTableName(topicName, next);
            if (atEnd || !Objects.equals(runDb, nextDb) || !Objects.equals(runTable, nextTable)) {
                List<ClickHouseStruct> run = (runStart == 0 && atEnd)
                        ? records
                        : records.subList(runStart, i);
                if (run.stream().allMatch(ClickHouseStruct::isAppliedToClickHouse)) {
                    mergeDurablyInsertedOffsets(run);
                } else if (!processBatchRecords(run, topicName, runTable, runDb, runFirst)) {
                    return false;
                }
                if (!atEnd) {
                    runStart = i;
                    runFirst = next;
                    runDb = nextDb;
                    runTable = nextTable;
                }
            }
        }
        return true;
    }

    String resolveTableName(String topicName, ClickHouseStruct firstRecord) {
        if (this.userTopicOverrides.contains(topicName)) {
            return this.topic2TableMap.get(topicName);
        }
        String sourceTable = firstRecord != null ? firstRecord.getTable() : null;
        if (sourceTable != null && !sourceTable.isEmpty()) {
            boolean schemaPrefix = this.config != null &&
                    this.config.getBoolean(
                            ClickHouseSinkConnectorConfigVariables
                                    .CLICKHOUSE_TABLE_SCHEMA_PREFIX.toString());
            String schemaTemplate = this.config != null
                    ? this.config.getString(
                            ClickHouseSinkConnectorConfigVariables
                                    .CLICKHOUSE_COMMON_SCHEMA_TEMPLATE.toString())
                    : null;
            return Utils.getTableNameForSchemaPrefix(
                    sourceTable, topicName, schemaPrefix, schemaTemplate);
        }
        return getTableFromTopic(topicName);
    }

    boolean processBatchRecords(List<ClickHouseStruct> records, String topicName,
                                String tableName, String databaseName,
                                ClickHouseStruct firstRecord) throws Exception {
        boolean result = false;

        Connection databaseConn = getClickHouseConnection(databaseName);

        DbWriter writer = getDbWriterForTable(topicName, tableName, databaseName,
                firstRecord, databaseConn);
        if (writer == null || writer.wasTableMetaDataRetrieved() == false) {
            log.error(String.format("*** TABLE METADATA not retrieved for " +
                            "Database(%s), table(%s) retrying",
                    writer != null ? writer.getDatabaseName() : databaseName,
                    writer != null ? writer.getTableName() : tableName));
            if (writer == null) {
                writer = getDbWriterForTable(topicName, tableName, databaseName,
                        firstRecord, databaseConn);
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
                    log.error(String.format("*** TABLE METADATA not retrieved for " +
                            "Database(%s), table(%s), retrying on next attempt",
                            databaseName, tableName));
                    return false;
                }
                DbWriter.classifyUnresolvedWriter(writer,
                        writer.getDatabaseName() + "." + writer.getTableName());
                log.error(String.format("*** TABLE METADATA not retrieved for " +
                                "Database(%s), table(%s), retrying on next attempt",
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
        PreparedStatementExecutor preparedStatementExecutor = new
                PreparedStatementExecutor(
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
        if (result) {
            // Records are now DURABLY in ClickHouse: advance the shared watermark
            // (max offset per TopicPartition) so ClickHouseSinkTask.preCommit()
            // only commits offsets that were actually persisted. Without this the
            // offset advances on consume, and a crash/restart silently loses the
            // records that were consumed but never inserted.
            partitionToOffsetMap.forEach((tp, offset) ->
                    this.durablyInsertedOffsets.merge(tp, offset, Math::max));
        }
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
     * Flushes records to ClickHouse if there are minimum records or if the
     * flush timeout has reached.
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

    /**
     * Logs error information to ClickHouse error table.
     *
     * @param e exception that occurred
     * @param taskId task identifier
     * @param errorTableName name of the error table
     */
    private void logErrorToClickHouse(Exception e, Long taskId, String errorTableName) {
        try {
            Connection dbCon = getClickHouseConnection(DbWriter.SYSTEM_DB);
            // Create error table if it doesn't exist
            ErrorLogger.createErrorTable(dbCon, config);

            // Log the error with the first record from current batch if available
            if (currentBatch != null && !currentBatch.isEmpty()) {
                ClickHouseStruct firstRecord = currentBatch.get(0);
                SourceRecord sourceRecord = sourceRecordOrNull(firstRecord);
                String topicName = firstRecord.getTopic();
                String databaseName = firstRecord.getDatabase();
                String serverName = getServerNameFromTopic(topicName);

                // Get the failure entry index
                int failureIndex = currentBatch.indexOf(firstRecord);

                ErrorLogger.logError(dbCon,
                    String.format("Error processing batch. Task: %s, Server: %s, Database: %s, Failure Index: %d, Error: %s",
                        taskId, serverName, databaseName, failureIndex, e.getMessage()),
                    sourceRecord,
                    databaseName,
                    "", // No query field available
                    "", // No offset key field available
                    errorTableName);
            } else {
                ErrorLogger.logError(dbCon,
                    String.format("Error processing batch. Task: %s, Error: %s", taskId, e.getMessage()),
                    null,
                    "",
                    "", "",
                    errorTableName);
            }

            Thread.sleep(ERROR_SLEEP_TIME_MS);
        } catch (InterruptedException ex) {
            log.error("******* ERROR **** Thread interrupted *********",
                    ex);
            throw new RuntimeException(ex);
        } catch (SQLException | RuntimeException ex) {
            // Best-effort diagnostics only. The exception being logged is
            // classified and handled by the caller right after this; a
            // failure INSIDE the error logger must not replace it, or a FATAL
            // ClickHouse error would surface as an unrelated logger failure
            // and its classification would never run (spec 03.01 section 3.4).
            log.error("******* ERROR **** Failed to log error to ClickHouse *********",
                    ex);
        }
    }

    /**
     * The Debezium {@code SourceRecord} behind a batch record, or null.
     *
     * <p>Only the embedded (lightweight) runtime attaches a source record; a
     * record built from a Kafka {@code SinkRecord} carries none, so reading
     * {@code getSourceRecord().value()} unguarded threw
     * {@code NullPointerException} from inside the error logger in Kafka
     * mode whenever {@code error.logging.enable} was on -- replacing the
     * ClickHouse error that was being reported.</p>
     */
    @VisibleForTesting
    static SourceRecord sourceRecordOrNull(ClickHouseStruct record) {
        if (record == null || record.getSourceRecord() == null) {
            return null;
        }
        return record.getSourceRecord().value();
    }
}
