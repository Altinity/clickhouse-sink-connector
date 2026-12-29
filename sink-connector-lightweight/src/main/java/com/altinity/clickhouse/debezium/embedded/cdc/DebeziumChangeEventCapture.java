package com.altinity.clickhouse.debezium.embedded.cdc;

import com.altinity.clickhouse.debezium.embedded.common.PropertiesHelper;
import com.altinity.clickhouse.debezium.embedded.config.SinkConnectorLightWeightConfig;
import com.altinity.clickhouse.debezium.embedded.ddl.DdlCaptureFilter;
import com.altinity.clickhouse.debezium.embedded.ddl.DdlColumnFilter;
import com.altinity.clickhouse.debezium.embedded.ddl.parser.DDLParserFactory;
import com.altinity.clickhouse.debezium.embedded.ddl.parser.DDLParserService;
import com.altinity.clickhouse.debezium.embedded.ddl.parser.MySqlDDLParserListenerImpl;
import com.altinity.clickhouse.debezium.embedded.ddl.parser.PrimaryKeyRebuildPlan;
import com.altinity.clickhouse.debezium.embedded.parser.DebeziumRecordParserService;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.common.ClickHouseErrorClassifier;
import com.altinity.clickhouse.sink.connector.common.Metrics;
import com.altinity.clickhouse.sink.connector.common.StartupZonePolicy;
import com.altinity.clickhouse.sink.connector.common.TimeZoneResolver;
import com.altinity.clickhouse.sink.connector.common.Utils;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.db.BaseDbWriter;
import com.altinity.clickhouse.sink.connector.db.CacheInvalidationManager;
import com.altinity.clickhouse.sink.connector.db.ClickHouseZoneCrossCheck;
import com.altinity.clickhouse.sink.connector.db.DDLSchemaChangeWaiter;
import com.altinity.clickhouse.sink.connector.db.DBMetadata;
import com.altinity.clickhouse.sink.connector.db.ErrorLogger;
import com.altinity.clickhouse.sink.connector.db.batch.ReplicationHistoryHandler;
import com.altinity.clickhouse.sink.connector.db.operations.ClickHouseAlterTable;
import com.altinity.clickhouse.sink.connector.db.operations.ClickHouseAutoCreateTable;
import com.altinity.clickhouse.sink.connector.db.operations.ClickHouseCreateDatabase;
import com.altinity.clickhouse.sink.connector.executor.ClickHouseBatchExecutor;
import com.altinity.clickhouse.sink.connector.executor.ClickHouseBatchRunnable;
import com.altinity.clickhouse.sink.connector.executor.ClickHouseBatchWriter;
import com.altinity.clickhouse.sink.connector.executor.DebeziumOffsetManagement;
import com.altinity.clickhouse.sink.connector.history.BinLogHistory;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import com.altinity.clickhouse.sink.connector.model.DBCredentials;
import com.altinity.clickhouse.sink.connector.model.RoutedBatch;
import com.altinity.clickhouse.sink.connector.model.SinkRecordColumns;
import com.altinity.clickhouse.sink.connector.model.SourcePosition;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import io.debezium.embedded.Connect;
import io.debezium.engine.ChangeEvent;
import io.debezium.engine.DebeziumEngine;
import io.debezium.engine.spi.OffsetCommitPolicy;
import lombok.Getter;
import lombok.Setter;
import org.apache.kafka.connect.data.Field;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.source.SourceRecord;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;

import javax.xml.transform.Source;
import java.io.IOException;
import java.sql.Connection;
import java.util.function.Supplier;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.altinity.clickhouse.sink.connector.db.ClickHouseDbConstants.*;

/**
 * Sets up Debezium engine with the configuration passed by the user,
 * and creates a separate thread pool to read the records that are
 * inserted from the setup function.
 */
public class DebeziumChangeEventCapture {

    /**
     * Logger for DebeziumChangeEventCapture class.
     */
    private static final Logger log = LogManager.getLogger(
            DebeziumChangeEventCapture.class);

    /**
     * Executor for scheduling batch tasks.
     */
    private ClickHouseBatchExecutor executor;

    /**
     * The engine most recently started in this process by {@link #setup},
     * cleared by its {@link #stop()} (spec 09.01 section 3.8).
     * <p>
     * {@code DebeziumOffsetManagement}'s FIFO is static, so the next
     * {@code setup()} in the same JVM must know WHOSE unacknowledged units it
     * finds there: a LIVE predecessor's pool can still write and acknowledge
     * them, so a second engine is refused (it would park behind them forever);
     * a predecessor that terminated WITHOUT {@code stop()} -- its pool taken
     * down by a FATAL worker, a test that never stopped its engine -- can never
     * acknowledge anything again, so its leftovers are abandoned loudly instead
     * of refusing every later engine in the process.
     * </p>
     */
    private static volatile DebeziumChangeEventCapture activeEngine;

    /** A failed producer stop must not permit a replacement version epoch. */
    private volatile IOException producerStopFailure;

    private void requireStoppedPredecessor() {
        if (this.producerStopFailure != null) {
            throw new IllegalStateException("Refusing to restart the engine after its producer stop failed",
                    this.producerStopFailure);
        }
        DebeziumChangeEventCapture previous = activeEngine;
        if (previous != null && previous != this
                && (previous.producerStopFailure != null
                    || (previous.engine != null
                        && !previous.singleThreadDebeziumEventExecutor.isTerminated()))) {
            throw new IllegalStateException("Refusing to start the engine: the previous Debezium "
                    + "producer has not terminated; complete stop() before replacing its version epoch",
                    previous.producerStopFailure);
        }
    }

    /**
     * Whether this engine can still write and acknowledge what it handed off:
     * its worker pool exists and has not terminated AND its Debezium event
     * thread's executor has not been shut down (the two things {@link #stop()}
     * tears down). Single-threaded mode has no pool and hands nothing off, so
     * it never counts as alive here.
     *
     * @return true while this engine's workers can still finish its units.
     */
    @VisibleForTesting
    boolean isAlive() {
        ClickHouseBatchExecutor pool = this.executor;
        if (pool == null || pool.isTerminated()
                || this.singleThreadDebeziumEventExecutor == null
                || this.singleThreadDebeziumEventExecutor.isShutdown()) {
            return false;
        }
        // A pool whose every periodic worker has terminated (a FATAL rethrow,
        // spec 03.01 §3.3) can never write or acknowledge a unit again: it is
        // dead for the purpose of the FIFO even though the pool object is not
        // shut down. Without this, a test (or a REST restart) after such a
        // failure would be refused forever unless it called stop() first.
        java.util.List<java.util.concurrent.ScheduledFuture<?>> futures = this.workerFutures;
        if (futures == null || futures.isEmpty()) {
            return true;
        }
        for (java.util.concurrent.ScheduledFuture<?> future : futures) {
            if (!future.isDone()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Queue to hold records grouped by topic.
     * Records grouped by Topic Name (used in legacy mode)
     */
    private LinkedBlockingQueue<List<ClickHouseStruct>> records;

    /**
     * How long one enqueue may block before the producer checks that the
     * worker owning the queue is still alive (spec 01.05 section 3.3). Short
     * enough that a dead worker is reported promptly, long enough that a
     * healthy, busy queue costs one wakeup per second per group.
     */
    private static final long ENQUEUE_POLL_INTERVAL_MS = 1000L;

    /**
     * One routed queue PER worker thread (index == thread id). Hash-based
     * routing sends every batch for a given table to a single thread's queue,
     * and that thread drains only its own queue in FIFO order, so same-table
     * batches are applied in source order.
     * <p>
     * This is deliberately a per-thread queue, not one shared queue. A single
     * shared queue that workers filter by thread id (putting non-matching
     * batches back at the tail) reorders same-table batches under contention:
     * a worker that polls a sibling's batch and re-enqueues it moves it behind
     * later batches for the same table. Per-thread queues remove that race
     * entirely.
     */
    private java.util.List<LinkedBlockingQueue<RoutedBatch>> routedQueues;

    /**
     * The scheduled future of every worker task (spec 03.01 section 3.3).
     * <p>
     * ScheduledThreadPoolExecutor cancels a periodic task whose run throws and
     * tells nobody. A worker that rethrows a FATAL classification therefore
     * used to die silently: its batch stayed outstanding, every later unit
     * stayed parked, its queue filled, and the Debezium thread eventually
     * blocked in put -- a stall with no error after the first one. These
     * futures are inspected at the top of every handleChangeEventBatch so a
     * dead worker stops the engine loudly instead.
     * </p>
     */
    final java.util.List<java.util.concurrent.ScheduledFuture<?>> workerFutures =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * The worker runnables behind {@link #workerFutures}, kept so {@code stop()}
     * can close the connections each one holds once the pool has terminated
     * (spec 01.01 §3.3 step 4a). Discarding a pool without this leaked every
     * worker's per-database connections on every engine restart.
     */
    final java.util.List<ClickHouseBatchRunnable> workerRunnables =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Number of threads in the thread pool (for hash-based routing).
     */

    private int threadPoolSize;

    /**
     * Whether records route by (table + primary-key identity) rather than by
     * table alone (spec 03.07). Captured once from
     * {@code routing.by.primary.key} in {@link #setupProcessingThread} the same
     * way {@link #threadPoolSize} is, so the routing path can read it without a
     * config handle. Default true; the config default is also true.
     */
    private volatile boolean keyRoutingEnabled = true;

    /**
     * Flag indicating if a new replacing merge tree engine is used.
     */
    static public boolean isNewReplacingMergeTreeEngine = true;

    /**
     * Executor service for single-thread Debezium event processing.
     */
    final ExecutorService singleThreadDebeziumEventExecutor;

    /**
     * Debezium engine for capturing change events.
     */
    DebeziumEngine<ChangeEvent<SourceRecord, SourceRecord>> engine;

    /**
     * Writer for single-threaded batch processing.
     */
    ClickHouseBatchWriter singleThreadedWriter;

    /**
     * JDBC storage operations for Debezium.
     */
    DebeziumJdbcStorageOperations debeziumJdbcStorageOperations;

    /**
     * Database writer instance.
     */
    BaseDbWriter writer;

    /**
     * PostgreSQL-specific configuration and state (schema change detection,
     * schema prefix, database suffix, etc.).  Initialised in
     * {@link #setup} from the connector properties.
     */
    private PostgresConnectorConfig pgConfig;

    /**
     * Connection to the system database.
     */
    Connection systemDbConnection;

    /**
     * Durable high-water mark of the versions handed to the writers (spec 02.02
     * section 3.5, 09.03 section 3.4). Created in {@link #setupDebeziumEventCapture}
     * once the offset database exists; every version the dispatch loop assigns to a
     * row is covered by it BEFORE the row is handed off, and a new run seeds its
     * version floor from it. Null only in unit tests that drive
     * {@link #handleChangeEventBatch} directly, which is logged once.
     */
    VersionHighWaterMark versionHighWaterMark;

    /** One WARN per JVM when rows are versioned without a durable high-water mark. */
    private static final java.util.concurrent.atomic.AtomicBoolean UNSEEDED_WARNED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Connection to the replication history database.
     */
    Connection replicationHistoryDbConnection;

    /**
     * The online primary-key backfill runner (Spec 06.09 §3.3.2): one
     * {@code pk-rebuild-backfill} daemon thread per engine, created on first
     * use by {@link #primaryKeyBackfill}, fed by {@link #performDDLOperation}
     * after a swap and by {@link #resumePendingPrimaryKeyBackfills} at start,
     * shut down by {@link #stop()}.
     */
    private PrimaryKeyBackfill primaryKeyBackfill;

    /**
     * Last ignored DDL statement.
     */
    @Getter
    @Setter
    private String lastIgnoredDDL;

    /**
     * Constructor. Initializes the DebeziumChangeEventCapture by creating
     * a single thread executor and initializing JDBC storage operations.
     */
    public DebeziumChangeEventCapture() {
        singleThreadDebeziumEventExecutor = Executors.newFixedThreadPool(1);
        this.debeziumJdbcStorageOperations = new DebeziumJdbcStorageOperations();
    }

    /**
     * Maximum number of retries for Debezium setup and other operations.
     * Default value, can be overridden by errors.max.retries configuration.
     */
    public static int MAX_RETRIES = 10;

    /**
     * Sleep time (in milliseconds) between retries.
     */
    public static int SLEEP_TIME = 10000;

    /**
     * This field tracks how many times an operation has been retried.
     */
    public int numRetries = 0;

    /**
     * Sets up the Debezium event capture engine using the provided properties,
     * Debezium record parser service, and connector configuration.
     *
     * @param props                       The connector properties.
     * @param debeziumRecordParserService The service to parse change records.
     * @param config                      The ClickHouse sink connector config.
     * @throws IOException            If an I/O error occurs.
     * @throws ClassNotFoundException If a required class is not found.
     */
    public void setupDebeziumEventCapture(Properties props,
                                          DebeziumRecordParserService debeziumRecordParserService,
                                          ClickHouseSinkConnectorConfig config)
            throws IOException, ClassNotFoundException {

        DBCredentials dbCredentials = parseDBConfiguration(config);
        systemDbConnection = setSystemDbConnection(dbCredentials, config);
        pgConfig.initSchemaChangeDetector(props, config, writer);
        if(config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString())){
            replicationHistoryDbConnection = setReplicationHistoryDbConnection(dbCredentials, config);
        }

        try {
            this.debeziumJdbcStorageOperations.createDatabaseForDebeziumStorage(systemDbConnection, props);
        } catch (SQLException e) {
            log.error("Error creating Debezium storage database", e);
        }
        // The version floor must be seeded BEFORE the engine delivers its first
        // record: every first delivery of this run must rank above every version
        // the previous run handed off (spec 02.02 section 3.5).
        seedVersionFloorFromDurableMark(props, config);
        try {
            DBMetadata dbMetadata = new DBMetadata(config);
            String clickHouseVersion = dbMetadata.getClickHouseVersion(systemDbConnection);
            isNewReplacingMergeTreeEngine = new DBMetadata(config).checkIfNewReplacingMergeTree(clickHouseVersion);
        } catch (Exception e) {
            log.error("Error retrieving version", e);
        }

        // A primary-key rebuild whose swap happened but whose online backfill
        // did not complete before the last stop is resumed from the retired
        // tables themselves, before the engine delivers its first batch
        // (Spec 06.09 §3.3.2 step 6). Never fails the start.
        resumePendingPrimaryKeyBackfills(props, config);

        // This is required for Debezium JDBC storage to identify the clickhouse driver.
        // when it's bundled as a shaded JAR.
        Class.forName("com.clickhouse.jdbc.ClickHouseDriver");

        // Ensure ClickHouse JDBC URLs used by Debezium storage have
        // jdbc_ignore_unsupported_values=true so that setAutoCommit(false)
        // calls from Debezium's RetriableConnection don't throw
        // SQLFeatureNotSupportedException (ClickHouse has no transactions).
        // When the legacy V1 driver is requested (clickhouse.jdbc.v1=true),
        // tag the URLs with the V1 marker instead — the V1 driver ignores
        // those calls natively and does not know the V2-only flag.
        boolean useV1Driver = config.getBoolean(
                ClickHouseSinkConnectorConfigVariables.JDBC_V1_DRIVER.toString());
        if (useV1Driver) {
            ensureUrlParam(props, "offset.storage.jdbc.url", V1_DRIVER_MARKER + "=true");
            ensureUrlParam(props, "schema.history.internal.jdbc.url", V1_DRIVER_MARKER + "=true");
        } else {
            ensureIgnoreUnsupportedValuesParam(props, "offset.storage.jdbc.url");
            ensureIgnoreUnsupportedValuesParam(props, "schema.history.internal.jdbc.url");
            // Only the V2 driver needs this. It returns a lazily-connected
            // object for an unreachable server, which keeps Debezium's
            // RetriableConnection on its UNBOUNDED statement-failure branch
            // instead of its bounded reconnect branch, spinning without a
            // delay. Route the two Debezium storage URLs through a driver
            // that validates the connection before returning it, restoring
            // the fail-fast behaviour the V1 driver has. The sink's own data
            // path is deliberately left alone.
            useValidatingDriver(props, "offset.storage.jdbc.url");
            useValidatingDriver(props, "schema.history.internal.jdbc.url");
        }

        // Guarantee that end-of-snapshot state can actually reach the offset
        // store. See ensureHeartbeatInterval for why this is not optional.
        ensureHeartbeatInterval(props);

        // Best effort, never throws and never refuses the start: when the offset table has (or can get) an
        // extra_info column, the offset insert statement is extended to write the connector's static facts
        // there (spec 09.05). It runs after the JDBC URL rewrites above, so it reads the offset table
        // through the endpoint Debezium will use, and before the engine is built, so the statement
        // Debezium reads is final.
        OffsetExtraInfo.prepare(props, systemDbConnection, config);

        try {
            DebeziumEngine.Builder<ChangeEvent<SourceRecord, SourceRecord>> changeEventBuilder =
                    DebeziumEngine.create(Connect.class);

            // Propagate the original MySQL column type (e.g. "INT UNSIGNED")
            // as a schema parameter (__debezium.source.column.type) so the
            // record-schema auto-create path can map unsigned integers to the
            // correct ClickHouse UInt types. Only set a default when the user
            // has not configured propagation themselves.
            if (props.getProperty("column.propagate.source.type") == null) {
                props.setProperty("column.propagate.source.type", ".*");
            }
            // Debezium's default remaps years below 100 (0001-01-01 arrives as
            // 2001-01-01). Off unless the user set it (spec 07.03 section 3.4).
            ensureTimeAdjusterDisabled(props);
            // One binary text across the connector, the loader and the checksum tools:
            // base64 unless the user chose a mode (spec 07.05 section 3.2).
            ensureBinaryHandlingMode(props);
            // persist.raw.bytes is inert unless the mode is bytes; say so before the
            // engine starts, while the operator can still change the configuration.
            warnIfPersistRawBytesHasNoEffect(props);
            // latin1 text: Debezium decodes the five bytes MySQL keeps as C1 controls into U+FFFD.
            // Spec 07.08 section 3.3.
            com.altinity.clickhouse.debezium.embedded.converters.Latin1TextConverter.ensureRegistered(props);

            changeEventBuilder.using(props);
            changeEventBuilder.notifying(new DebeziumEngine.ChangeConsumer<ChangeEvent<SourceRecord, SourceRecord>>() {
                @Override
                public void handleBatch(List<ChangeEvent<SourceRecord, SourceRecord>> list,
                                        DebeziumEngine.RecordCommitter<ChangeEvent<SourceRecord, SourceRecord>> recordCommitter)
                        throws InterruptedException {
                    handleChangeEventBatch(list, recordCommitter, props,
                            debeziumRecordParserService, config);
                }
            });
            this.engine = changeEventBuilder
                    .using(new DebeziumConnectorCallback())
                    .using(new DebeziumEngine.CompletionCallback() {
                        @Override
                        public void handle(boolean success, String message, Throwable throwable) {
                            handleEngineCompletion(success, message, throwable, props, () -> {
                                try {
                                    setupDebeziumEventCapture(props, debeziumRecordParserService, config);
                                } catch (IOException | ClassNotFoundException e) {
                                    log.error("Error setting up debezium event capture", e);
                                    throw new RuntimeException(e);
                                }
                            });
                        }
                    })
                    .using(new DebeziumEngine.ConnectorCallback() {
                        @Override
                        public void connectorStarted() {
                            markEngineStarted();
                            log.debug("Connector started");
                            // Create view.
                            try {
                                DebeziumJdbcStorageOperations debeziumJdbcStorageOperations = new DebeziumJdbcStorageOperations();
                                debeziumJdbcStorageOperations.createViewForShowReplicaStatus(systemDbConnection, config, props);
                            } catch (Exception e) {
                                log.error("Error creating view for replica status", e);
                            }
                            try {
                                DebeziumJdbcStorageOperations debeziumJdbcStorageOperations = new DebeziumJdbcStorageOperations();
                                debeziumJdbcStorageOperations.createSchemaHistoryTable(systemDbConnection, props);
                            } catch (Exception e) {
                                log.error("Error creating schema history table", e);
                            }
                            // If replication history is enabled, create the history table.
                            if(config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString())){
                                String binlogHistoryTable = props.getProperty(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_TABLE_NAME.toString(), "history");
                                String binlogHistoryDatabase = props.getProperty(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_DATABASE_NAME.toString(), "binlog_history");
                                try {
                                    ClickHouseAutoCreateTable clickHouseAutoCreateTable = new ClickHouseAutoCreateTable();
                                    clickHouseAutoCreateTable.createHistoryDatabase(binlogHistoryDatabase, systemDbConnection, config);
                                    clickHouseAutoCreateTable.createHistoryTable(binlogHistoryTable, binlogHistoryDatabase, systemDbConnection, config);
                                } catch (Exception e) {
                                    // NOT swallowed (Invariant I9; Spec 12.01
                                    // section 3.5, Gap G-12.01-2). Logged and
                                    // rethrown with its cause, like the restart
                                    // path of the CompletionCallback above:
                                    // thrown out of this callback the failure
                                    // ends engine.run() and reaches
                                    // handleEngineCompletion as the engine's
                                    // error, so the start fails loudly instead
                                    // of running without the audit table and
                                    // failing on the first audit insert -- in
                                    // replication-log-only mode the audit table
                                    // is the only output.
                                    log.error("Error creating history database or audit table", e);
                                    throw new RuntimeException(String.format(
                                            "replication.history.enable=true: could not create the history database "
                                                    + "%s or its audit table %s.%s; the engine must not start without "
                                                    + "the audit table (Invariant I9)",
                                            binlogHistoryDatabase, binlogHistoryDatabase, binlogHistoryTable), e);
                                }
                            }
                        }

                        @Override
                        public void connectorStopped() {
                            onConnectorStopped();
                        }
                    })
                    .using(OffsetCommitPolicy.always())
                    .build();
            singleThreadDebeziumEventExecutor.submit(() -> {
                Thread.currentThread().setName("Sink connector Debezium Event Thread");
                try {
                    Class.forName("com.clickhouse.jdbc.ClickHouseDriver");
                    engine.run();
                } catch (Exception e) {
                    log.error("Debezium event thread: engine.run() threw exception", e);
                }
            });
        } catch (Exception e) {
            log.error("Exception", e);
            if (this.engine != null) {
                this.engine.close();
            }
        }
    }

    /** Exit code used when the engine has exhausted its retry budget. */
    static final int TERMINAL_FAILURE_EXIT_CODE = 3;

    /**
     * What a terminal failure does to the process: {@code System.exit} in
     * production, replaced by tests.
     */
    static volatile java.util.function.IntConsumer terminalFailureHook = System::exit;

    /**
     * {@link DebeziumOffsetManagement#acknowledgements()} as read at the
     * previous engine failure. A later reading that differs proves the engine
     * committed an offset in between -- it had recovered -- and refills the
     * retry budget (spec 10.04 §3.5).
     */
    private long acknowledgementsAtLastFailure = DebeziumOffsetManagement.acknowledgements();

    /**
     * Called from the engine's {@code connectorStarted} callback: the engine is
     * up and replication is reported as running.
     *
     * <p>Starting does NOT refill the retry budget. A start is not a recovery:
     * an engine that dies on a deterministic error -- an unrepresentable value
     * in the first batch after the committed offset, a target table that no
     * longer exists -- starts cleanly every time, streams to the same record,
     * and stops again. Counting each of those starts as a recovery made
     * {@code numRetries} read {@code 1 of MAX_RETRIES} on every failure, so the
     * budget was never spent, the terminal path never ran, and the connector
     * restarted its engine every {@code SLEEP_TIME} forever with replication
     * stopped and {@code /status} reporting it running. The budget refills on
     * PROGRESS instead -- an offset acknowledged since the previous failure
     * (see {@link #handleEngineCompletion}) -- which is what a connector that
     * recovered from a transient failure demonstrates and a looping one never
     * does (spec 10.04 §3.5).</p>
     */
    void markEngineStarted() {
        ReplicationStatusSingleton.getInstance().setIsReplicationRunning(true);
    }

    /**
     * Retires every unit the stopped engine handed off (spec 09.01 §3.8
     * item 5): {@link DebeziumOffsetManagement#reset()} abandons what is still
     * outstanding and marks every sequence assigned so far as retired, so a
     * worker that writes one of those batches later is answered "not
     * acknowledged, redelivered" instead of calling the stopped engine's
     * committer.
     *
     * <p>Why it cannot be left to the pool. The completion-callback retry keeps
     * this instance's worker pool, and the pool keeps the stopped engine's
     * batches. The engine's offset store closes with the engine, so the first
     * batch a worker finished after the stop was acknowledged through a
     * committer whose store was gone: {@code JdbcOffsetBackingStore.set} threw
     * {@code NullPointerException} ("this.executor is null") inside
     * {@code OffsetStorageWriter.doFlush}, which leaks the writer's
     * flush-in-progress state for good; the worker's next acknowledgement met
     * "OffsetStorageWriter is already flushing", the worker died on it (spec
     * 03.01 §3.3), and every recreated engine then failed on "Sink worker 1
     * of 10 is dead" until the process exited. Observed twice in one day on
     * one deployment, each time after a source connection dropped
     * mid-transaction.</p>
     *
     * <p>Called from {@link #onConnectorStopped()} (Debezium's
     * {@code connectorStopped}, which precedes the store's shutdown in the
     * engine's completion sequence), again at the top of
     * {@link #handleEngineCompletion} and again in {@link #stop()} step 5 —
     * idempotent: a second call with nothing outstanding retires nothing and
     * logs nothing.</p>
     *
     * @param why the caller, for the log line.
     * @return the number of units retired.
     */
    @VisibleForTesting
    int retireHandoffsOfStoppedEngine(String why) {
        int retired = DebeziumOffsetManagement.reset();
        if (retired > 0) {
            log.warn("{}: {} handed-off batch(es) of the stopped engine were still unacknowledged and "
                    + "have been retired. Its offset store closed with it, so none of them could be "
                    + "acknowledged any more (a committer call would throw from the closed store and "
                    + "poison the OffsetStorageWriter); their offsets were never committed, so the "
                    + "next engine redelivers them from the last committed position.", why, retired);
        }
        return retired;
    }

    /**
     * The engine's {@code connectorStopped} callback: replication is no longer
     * running, and every unit this engine handed off is retired (spec 09.01
     * §3.8 item 5).
     */
    @VisibleForTesting
    void onConnectorStopped() {
        ReplicationStatusSingleton.getInstance().setIsReplicationRunning(false);
        log.debug("Connector stopped");
        retireHandoffsOfStoppedEngine("connectorStopped()");
    }

    /**
     * The engine's completion callback body (spec 10.04 §3.5).
     *
     * <p>A failed engine is recreated up to {@code MAX_RETRIES}
     * ({@code errors.max.retries}) times in a row, {@code SLEEP_TIME} apart.
     * "In a row" means without progress in between: when
     * {@link DebeziumOffsetManagement#acknowledgements()} has advanced since
     * the previous failure the engine committed an offset -- it had recovered
     * -- and the count restarts from zero. A start that commits nothing before
     * failing again is one more failure in the same row, however cleanly it
     * came up. When the budget is spent the failure is TERMINAL: previously
     * nothing happened at that point -- the JVM stayed up with replication
     * stopped, the REST API answering and the metrics port open, and no
     * process-level signal for a supervisor or a liveness probe to act on. Now
     * replication is marked not running, the failure is logged at FATAL, and
     * unless {@code exit.on.terminal.failure=false} the process exits through
     * {@link #terminalFailureHook} with {@link #TERMINAL_FAILURE_EXIT_CODE}.</p>
     *
     * <p>Two failure shapes never draw on the budget, because a recreated
     * engine cannot end differently: a FATAL classification
     * ({@link #isDeterministicFailure}, rule 4), and a dead sink worker
     * ({@link #hasDeadWorker}, rule 6) -- the retry keeps this instance's
     * worker pool, so {@link #failIfWorkerDied} stops the recreated engine on
     * its first batch.</p>
     *
     * @param success       whether the engine completed normally.
     * @param message       the engine's completion message.
     * @param throwable     the failure, if any.
     * @param props         the connector properties.
     * @param restartEngine recreates the engine (a retry).
     */
    @VisibleForTesting
    void handleEngineCompletion(boolean success, String message, Throwable throwable,
                                Properties props, Runnable restartEngine) {
        // The engine has completed, cleanly or not: its offset store closed
        // with it, so nothing it handed off can be acknowledged any more.
        // Retire it all FIRST -- before the sleep, before the retry decision --
        // so no worker that finishes one of its batches in the meantime calls
        // a committer whose store is closed (spec 09.01 section 3.8 item 5).
        retireHandoffsOfStoppedEngine("engine completion");
        Throwable stop = BinlogEventAudit.unreplicable();
        if (stop != null) {
            // A partial update event stopped the engine (spec 01.10 section 3.1). A recreated engine
            // would read the same event and stop at it again, so the stop is terminal, not retried.
            log.error("Engine stopped at a binlog event the connector cannot replicate; not retrying: a "
                    + "recreated engine would read the same event and stop at it again.");
            onTerminalFailure(stop, props);
            return;
        }
        if (success) {
            log.debug("Completion callback");
            return;
        }
        log.error("Engine stopped with an error: " + throwable + " Message: " + message);
        if (throwable != null && throwable.getCause() != null
                && throwable.getCause().getLocalizedMessage() != null) {
            log.error("Engine stopped with an error: cause: "
                    + throwable.getCause().getLocalizedMessage());
        }
        // A purged binlog (error 1236, "Could not find first log file name ..."): one ERROR per attempt naming
        // the stored file, the lost range and the resync (spec 01.07 FM-01.07-5). The retry decision is unchanged.
        noteBinlogPurge(throwable, props);
        // Error 1236 (same server_uuid/server_id): one ERROR naming the key to change; the lines above stay.
        BinlogServerIdPolicy.noteCollision(throwable);
        if (isDeterministicFailure(throwable)) {
            // A FATAL failure (spec 10.01 section 3.1) is the same on every
            // attempt: the value, the column type, the table, the privilege
            // are unchanged, so a recreated engine redelivers the same batch
            // to the same outcome. Retrying it would be an unbounded restart
            // loop, each turn re-reading the schema history from the target
            // and re-logging every skipped row event. Terminal now (spec 10.04
            // section 3.5 rule 4).
            log.error("Engine stopped with a FATAL (deterministic) failure; not retrying: "
                    + "a recreated engine would redeliver the same batch to the same outcome.");
            onTerminalFailure(throwable, props);
            return;
        }
        if (hasDeadWorker()) {
            // The retry recreates the ENGINE on this same instance; it does not
            // rebuild the sink worker pool (spec 09.01 section 3.8 item 4). A
            // worker whose scheduled task has terminated stays dead across
            // every retry, and failIfWorkerDied stops the recreated engine on
            // its first batch -- before a row is written or an offset
            // acknowledged, so the budget can never refill either. Each retry
            // is therefore one more full engine start for nothing: the schema
            // history re-read from the target, a new binlog dump from the
            // source, every skipped row event re-logged with its full row
            // image. Measured: ten identical "Sink worker 1 of 10 is dead"
            // failures 13-19 s apart, ~0.5 GB of replay log, then the terminal
            // exit that should have happened at the first one. Terminal now
            // (spec 10.04 section 3.5 rule 6): the supervisor's restart is the
            // only thing that gives a fresh pool, and it resumes from the last
            // committed offset.
            log.error("Engine stopped while a sink worker is dead; not retrying: a retry recreates "
                    + "the engine but keeps this worker pool, so the recreated engine would stop on "
                    + "its first batch the same way, having written and acknowledged nothing. A "
                    + "process restart (a fresh pool) resumes from the last committed offset.");
            onTerminalFailure(throwable, props);
            return;
        }
        // Every other failure draws on the budget, which refills on PROGRESS
        // (an offset acknowledged since the previous failure), never on a bare
        // start -- so a failure the classifier cannot recognise that recurs on
        // every start is still bounded by MAX_RETRIES (spec 10.04 section 3.5
        // rule 5).
        long acknowledged = DebeziumOffsetManagement.acknowledgements();
        if (numRetries > 0 && acknowledged != acknowledgementsAtLastFailure) {
            log.info("The engine acknowledged {} offset(s) since its previous failure, so it had "
                            + "recovered: the retry budget starts whole again (was {} of {})",
                    acknowledged - acknowledgementsAtLastFailure, numRetries, MAX_RETRIES);
            numRetries = 0;
        }
        acknowledgementsAtLastFailure = acknowledged;
        if (numRetries < MAX_RETRIES) {
            numRetries++;
            log.error("Restarting the engine - retry {} of {}", numRetries, MAX_RETRIES);
            try {
                Thread.sleep(SLEEP_TIME);
            } catch (InterruptedException e) {
                log.error("Error sleeping", e);
                throw new RuntimeException(e);
            }
            try {
                // The source's row format is checked again before the engine is recreated (spec 01.10 section
                // 3.1, spec 10.04 section 3.6): a source changed since start must not be replicated from.
                BinlogRowImagePreflight.check(props);
            } catch (BinlogRowImagePreflight.Unreadable unreadable) {
                // Could not be asked: a failed attempt, which draws on the budget like any other.
                handleEngineCompletion(false, "binlog_row_image could not be read before the restart",
                        unreadable, props, restartEngine);
                return;
            } catch (IllegalStateException refused) {
                // Refused: the same verdict on every attempt, so terminal.
                log.error("Engine not restarted: the source's row format is refused: {}", refused.getMessage());
                onTerminalFailure(refused, props);
                return;
            }
            try {
                restartEngine.run();
            } catch (RuntimeException failure) {
                // A refused seed is a stopped replica, not a successful retry.
                log.error("Engine recreation failed before startup completed", failure);
                onTerminalFailure(failure, props);
            }
            return;
        }
        onTerminalFailure(throwable, props);
    }

    /**
     * Whether an engine failure is FATAL by the error classifier (spec 10.01
     * section 3.1): a terminal exception type anywhere in the cause chain
     * (an unrepresentable value), or a ClickHouse error code in
     * {@code FATAL_ERROR_CODES} (unknown table or column, type mismatch,
     * access denied, ...). Such a failure can never succeed on retry without
     * an external change, so the retry budget -- which exists for transient
     * failures -- does not apply to it (spec 10.04 section 3.5).
     *
     * <p>Only {@link Exception}s are classified; an {@link Error} (OOM,
     * linkage) is not a replication verdict and keeps the retry path.</p>
     */
    static boolean isDeterministicFailure(Throwable throwable) {
        return throwable instanceof Exception
                && ClickHouseErrorClassifier.classify((Exception) throwable)
                        == ClickHouseErrorClassifier.ErrorCategory.FATAL;
    }

    /**
     * The retry budget is spent, or the failure is FATAL by classification:
     * replication is STOPPED for good in this process. Say so at FATAL, mark
     * it for {@code /status}, and exit unless the operator chose to keep the
     * process up.
     */
    private void onTerminalFailure(Throwable throwable, Properties props) {
        ReplicationStatusSingleton.getInstance().setIsReplicationRunning(false);
        boolean exit = props == null
                || !"false".equalsIgnoreCase(props.getProperty(
                        SinkConnectorLightWeightConfig.EXIT_ON_TERMINAL_FAILURE, "true").trim());
        log.fatal("Replication is STOPPED: the engine failed {} time(s) in a row "
                + "(errors.max.retries={}) and will not be restarted. Last failure: {}. "
                + "Offsets were not committed past the failing point; fix the cause and restart. {}",
                MAX_RETRIES, MAX_RETRIES, String.valueOf(throwable),
                exit ? "Exiting with code " + TERMINAL_FAILURE_EXIT_CODE + " ("
                        + SinkConnectorLightWeightConfig.EXIT_ON_TERMINAL_FAILURE + "=true)."
                        : "The process stays up with replication stopped ("
                        + SinkConnectorLightWeightConfig.EXIT_ON_TERMINAL_FAILURE + "=false); "
                        + "/status reports Replica_Running=false.", throwable);
        if (exit) {
            terminalFailureHook.accept(TERMINAL_FAILURE_EXIT_CODE);
        }
    }

    /**
     * Sets up the Debezium engine and processing thread.
     *
     * @param props                       The connector properties.
     * @param debeziumRecordParserService The service to parse change events.
     * @param forceStart                  If true, forces the engine to start.
     * @throws IOException            If an I/O error occurs.
     * @throws ClassNotFoundException If a required class is not found.
     */
    public void setup(Properties props,
                      DebeziumRecordParserService debeziumRecordParserService,
                      boolean forceStart)
            throws IOException, ClassNotFoundException {

        requireStoppedPredecessor();
        // A new engine on a FIFO that still holds unacknowledged units would park
        // every one of its own units behind them forever (spec 09.01 §3.8).
        // Whose units they are decides what to do. A LIVE previous engine's pool
        // can still write and acknowledge them: stop() abandons them; refuse to
        // start until it has. A previous engine that terminated WITHOUT stop()
        // (a FATAL worker took its pool down, a test never stopped its engine)
        // can never acknowledge anything again: left in place its leftovers
        // would refuse every later engine in this process, so they are
        // abandoned here, loudly, exactly as stop() step 5 does.
        if (DebeziumOffsetManagement.hasUnwrittenBatches()) {
            DebeziumChangeEventCapture previous = activeEngine;
            if (previous != null && previous != this && previous.isAlive()) {
                throw new IllegalStateException(String.format(
                        "Refusing to start the engine: %d handed-off batch(es) from a previous engine "
                                + "in this process are still unacknowledged (queued, in flight or "
                                + "parked). Call stop() first; it abandons them so the next engine "
                                + "redelivers them from the last committed offset.",
                        DebeziumOffsetManagement.outstandingCount()));
            }
            int abandoned = DebeziumOffsetManagement.reset();
            log.warn("setup(): the previous engine in this process terminated without stop(); "
                    + "abandoning {} handed-off batch(es) so this engine starts from a quiescent "
                    + "FIFO; their offsets were never committed, so they are redelivered from the "
                    + "last committed position.", abandoned);
        }

        // The single-threaded queue is bounded either way: by the operator's
        // value, or by the same default the routed queues get from the
        // ConfigDef. It used to be unbounded when the property was absent --
        // the ConfigDef default never reached this line (spec 01.05 §3.6).
        if (props.getProperty(ClickHouseSinkConnectorConfigVariables.MAX_QUEUE_SIZE.toString()) != null) {
            int maxQueueSize = Integer.parseInt(props.getProperty(ClickHouseSinkConnectorConfigVariables.MAX_QUEUE_SIZE.toString()));
            this.records = new LinkedBlockingQueue<>(maxQueueSize);
        } else {
            this.records = new LinkedBlockingQueue<>(ClickHouseSinkConnectorConfig.DEFAULT_MAX_QUEUE_SIZE);
        }

        try {
            if (props.getProperty(ClickHouseSinkConnectorConfigVariables.ERRORS_MAX_RETRIES.toString()) != null) {
                Integer maxRetries = Integer.parseInt(props.getProperty(ClickHouseSinkConnectorConfigVariables.ERRORS_MAX_RETRIES.toString()));
                DBMetadata.setMaxRetries(maxRetries);
                MAX_RETRIES = maxRetries;  // Update the static MAX_RETRIES for Debezium setup and DDL operations
            }
        } catch (Exception e) {
            log.error("Error retrieving max retries", e);
        }
        // The MySQL JDBC driver is GPL-licensed and is supplied at run time,
        // not bundled in this Apache-licensed jar. Every MySQL preflight below
        // and Debezium's MySQL connector itself need it: refuse once, naming
        // how to supply it, instead of failing inside the retry loop.
        MySqlJdbcDriver.check(props);
        // The source may still be coming up (the container's MySQL runs its init script with the network
        // off; a host restarted with its replica). Wait for it within the retry budget the engine itself
        // gets, so the refusals below do not end a start the old retry loop used to ride out. When the
        // budget is spent this returns and the preflights read the source and decide (spec 01.01 3.2).
        MySqlSourceWait.await(props, MAX_RETRIES, SLEEP_TIME);
        // A source table with no PRIMARY KEY and no non-null UNIQUE key has no
        // row identity in the binlog, so nothing downstream can keep its
        // ClickHouse copy correct. Name every such table here, with the ALTER
        // that fixes it, and carry on replicating: whether to accept that
        // divergence until a key is added is the operator's call, and refusing
        // would take every correctly-keyed table on the same source down with
        // it. This call never throws.
        KeylessTablePreflight.check(props);
        // A cascading foreign key on a captured child table is not binlogged by MySQL before 9.6, so
        // that child table diverges silently. This call names those tables and carries on: it never throws
        // (spec 01.10 section 3.4).
        ForeignKeyCascadePreflight.check(props);
        // binlog_row_image, by contrast, is all-or-nothing: anything but FULL
        // makes EVERY update of EVERY table diverge (untouched columns arrive
        // as NULL), and nothing downstream can recover what the source never
        // logged. This call refuses to start (spec 01.01 section 3.2).
        BinlogRowImagePreflight.check(props);
        // binlog_transaction_compression=ON (MySQL 8.0.20+) wraps each source
        // transaction in one zstd-compressed Transaction_payload event. The
        // binlog client decodes it through zstd-jni; verify that decoder on a
        // synthetic payload and read the source's setting. Refuse only when the
        // source is ON and the decoder does not work -- every transaction would
        // then fail to deserialize; warn on what cannot be verified (spec 01.08).
        // database.server.id must be a MySQL server_id (1..4294967295) before the binlog client presents it,
        // and its effective value is logged once at start (BinlogServerIdPolicy).
        BinlogServerIdPolicy.check(props);
        // ignore.ddl.regex must compile and must not hold a blank rule (a blank rule matches every DDL).
        // Checked here so a typo refuses the start, instead of halting at the first DDL the rule is
        // evaluated against (spec 01.03 section 7, spec 06.08 section 3.3). Refuses the start on a bad entry.
        IgnoreDdlRegexPreflight.check(props);
        BinlogTransactionCompressionPreflight.check(props);
        // Both zone settings are mandatory (spec 07.03 section 3.1.2). An unset, blank or SERVER value
        // refuses the start here, before any connection to the source or to ClickHouse: there is no default
        // zone and no session zone is read.
        ConnectionTimeZonePreflight.check(props);
        // The binlog client's keep-alive auto-reconnect resumes from its own
        // last-read byte offset -- inside a transaction, past the statement's
        // TABLE_MAP -- and Debezium then skips the rest of that statement at
        // DEBUG. Off unless the operator asked for it: a lost connection stops
        // the engine, and the restart resumes from the durable offset, which is
        // a transaction boundary (spec 01.07). Same Properties object the
        // completion-callback restart rebuilds the engine from.
        BinlogKeepAlivePreflight.apply(props);
        // With the keep-alive thread off, two ways a binlog connection dies go
        // unnoticed and replication stands still while the engine reports
        // running: the source closes it (mysqld killed, a failover) -- the
        // client treats end of stream as a normal end -- or it dies silently
        // behind a partition -- the socket has no read timeout. The guarded
        // socket turns both into a communication failure, so the engine
        // restarts from the durable offset (spec 01.09).
        BinlogConnectionGuard.configure(props);
        BinlogConnectionGuard.shadowActive(props);
        // Debezium's own change-event queue is bounded in events only unless
        // max.queue.size.in.bytes is set; its default is 0 (off). On a
        // wide-row source that is gigabytes held in front of every bound the
        // sink applies, on the same fixed heap. Bound it in bytes too, unless
        // the operator chose a value (spec 01.05 section 3.4 item 8).
        DebeziumQueueBytesPreflight.apply(props);
        // Every start resumes from the durable offset and Debezium re-reads the
        // resumed transaction from BEGIN, logging each already-delivered event
        // at INFO with its full row image. The rows are never logged: the
        // filter counts the skipped events by operation and reports one line
        // per resume (spec 01.07 section 3.5). Idempotent per process.
        ResumeReplayLogSummary.install();

        ClickHouseSinkConnectorConfig config = new ClickHouseSinkConnectorConfig(PropertiesHelper.toMap(props));
        logEffectiveTimeZones(config);

        // snowflake.id=false versions GTID rows with the raw transaction number,
        // which ranks below every snapshot row; say so loudly before the engine
        // starts (spec 02.06 section 3.2.1). Not refused: an existing config must
        // keep starting after an upgrade (Invariant I11).
        warnIfRawGtidVersioningWithDataSnapshot(props, config);

        // The configured ClickHouse zone against the server's timezone() and the zones of existing
        // DateTime columns (spec 07.03 section 3.1.6). One WARN per mismatched column; never refuses.
        checkClickHouseZonesAtStartup(config);

        // Initialize PostgreSQL-specific configuration from properties.
        this.pgConfig = new PostgresConnectorConfig(props);

        // Log if replication history mode is enabled
        // The second line names the mode (Spec 12.01 section 1): mode 3 writes
        // only the audit table, mode 2 writes the SCD2 data tables as well.
        // "only history will be tracked" used to be printed for both and was
        // wrong for mode 2 (Gap G-12.01-3).
        if(config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString())){
            log.info("************** HISTORY MODE ENABLED **************");
            if (config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_REPLICATION_LOG_ONLY.toString())) {
                log.info("************** replication-log-only: only the audit table will be written **************");
            } else {
                log.info("************** SCD2 history: data tables and the audit table will be written **************");
            }
        }
        
        Metrics.initialize(props.getProperty(ClickHouseSinkConnectorConfigVariables.ENABLE_METRICS.toString()),
                props.getProperty(ClickHouseSinkConnectorConfigVariables.METRICS_ENDPOINT_PORT.toString()));

        // Start Debezium event loop if it is requested from REST API.
        if (!config.getBoolean(ClickHouseSinkConnectorConfigVariables.SKIP_REPLICA_START.toString())
                || forceStart) {
            this.setupProcessingThread(config);
            setupDebeziumEventCapture(props, debeziumRecordParserService, config);
        } else {
            log.info(ClickHouseSinkConnectorConfigVariables.SKIP_REPLICA_START.toString() +
                    " variable set to true, Replication is skipped, use sink-connector-client to start replication");
        }
        // This engine now owns whatever it hands off; the next setup() in this
        // process asks it (isAlive) before touching the FIFO (spec 09.01 §3.8).
        activeEngine = this;
    }

    /**
     * Longest time {@link #stop()} lets the still-running worker pool drain
     * handed-off work before shutting it down. Package-private and mutable so
     * tests do not wait a minute; production keeps the default.
     */
    static volatile long stopDrainTimeoutMs = 60_000;

    /**
     * Longest time {@link #stop()} waits for the batch worker pool to terminate
     * after shutting it down. Only a terminated pool may have its connections
     * closed and its FIFO units reset, so a pool still running after this bound
     * keeps both. Package-private and mutable so tests do not wait a minute;
     * production keeps the default.
     */
    static volatile long stopPoolTerminationTimeoutMs = 60_000;

    /** Bound on producer termination; mutable only for isolated lifecycle tests. */
    static volatile long stopEventTerminationTimeoutMs = 60_000;

    /**
     * Wait between two attempts of a failed DDL when {@code ddl.retry=true}
     * (Spec 06.08 section 3.2 item 3). Package-private and mutable so tests do
     * not wait out the real back-off; production keeps the default.
     */
    static volatile long ddlRetryBackoffMs = 10_000;

    /**
     * Stops the engine and shuts the worker pool down, in the only order that
     * neither drops queued work needlessly nor poisons the offset FIFO for the
     * next engine in this process (spec 01.01 §3.3, spec 09.01 §3.8).
     *
     * <p>The bookkeeping in {@code DebeziumOffsetManagement} is static, but the
     * engine is restarted INSIDE the process (REST {@code /restart},
     * {@code /start} after {@code /stop}, the restart monitor): a new instance
     * of this class on the same FIFO. The previous order -- shut the pool down
     * first, close the engine last, never touch the FIFO -- abandoned every
     * queued batch and left its sequence outstanding forever: the next engine's
     * units all parked behind that ghost, no offset was ever acknowledged
     * again, {@code hasUnwrittenBatches()} stayed true (no control-record
     * commit, every DDL drain timed out into a restart loop), rows kept being
     * inserted while the durable offset froze, and the parked units leaked.</p>
     *
     * <ol>
     *   <li>close the engine -- the producer -- so nothing more is handed off;</li>
     *   <li>stop the Debezium event thread;</li>
     *   <li>let the pool, still running, drain what is queued or in flight,
     *       bounded by {@link #stopDrainTimeoutMs};</li>
     *   <li>shut the pool down and await its termination, bounded by
     *       {@link #stopPoolTerminationTimeoutMs}. The result decides the rest:</li>
     *   <li>if the pool terminated, close the workers' connections. Reset the
     *       FIFO only after the producer stopped successfully and this instance
     *       still owns it: whatever is still outstanding is abandoned. It was never
     *       acknowledged, so the next engine redelivers it from the last
     *       committed offset -- redelivery, never loss or a rolled-back offset
     *       ({@code Replication.OffsetFifo.acked_never_rolled_back}). The active
     *       engine is then cleared;</li>
     *   <li>if the pool did not terminate, a worker is still inside a write, a
     *       retry or a backoff. Its connections and the FIFO are left as they
     *       are, the active engine is kept, the stop is logged at ERROR, and a
     *       daemon thread closes the connections once the pool terminates. The
     *       next engine's {@code setup()} abandons the pending units.</li>
     * </ol>
     *
     * @return the number of handed-off units abandoned by this call: the FIFO
     *         reset count when the pool terminated, 0 when it did not.
     * @throws IOException if producer shutdown fails or does not complete in time.
     */
    public int stop() throws IOException {
        // 1. Producer first. While the pool is still alive, anything the
        //    closing engine has already handed off can still be written.
        IOException producerFailure = null;
        try {
            if (this.engine != null) {
                this.engine.close();
            }
        } catch (Exception e) {
            producerFailure = new IOException("Could not close the Debezium producer", e);
            log.error("Error stopping debezium engine", e);
        }

        // 2. Continue safe resource cleanup on timeout, but never declare this
        //    producer quiescent or allow a replacement epoch to start.
        boolean eventThreadStopped = false;
        try {
            this.singleThreadDebeziumEventExecutor.shutdown();
            eventThreadStopped = this.singleThreadDebeziumEventExecutor.awaitTermination(
                    stopEventTerminationTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            producerFailure = new IOException("Interrupted while stopping the Debezium producer", e);
        } catch (Exception e) {
            producerFailure = new IOException("Could not stop the Debezium event executor", e);
        }
        if (!eventThreadStopped && producerFailure == null) {
            producerFailure = new IOException("Debezium producer did not terminate within "
                    + stopEventTerminationTimeoutMs + " ms; replacement startup is refused");
        }
        this.producerStopFailure = producerFailure;
        if (producerFailure != null) {
            log.error("Producer stop failed; retaining engine ownership while cleaning up workers", producerFailure);
        }

        // 3. Drain through the still-running pool; nothing new can arrive now.
        drainBeforeStop();

        // 4. Only now stop the workers. The result of the await decides whether
        //    the steps that touch worker-owned state (4a, 5, 6) may run.
        ClickHouseBatchExecutor pool = this.executor;
        boolean poolTerminated = true;
        try {
            if (pool != null) {
                pool.shutdown();
                poolTerminated = pool.awaitTermination(stopPoolTerminationTimeoutMs, TimeUnit.MILLISECONDS);
            }
        } catch (Exception e) {
            log.error("Error stopping executor", e);
            poolTerminated = false;
        }

        // 4a. The pool has terminated: no worker can touch its connections
        //     again, so close them now (spec 01.01 §3.3 step 4a). Every engine
        //     restart discards this pool and builds a new one; without this
        //     the discarded workers' per-database connections were never
        //     closed, thread.pool.size x databases of them per restart. If the
        //     pool did not terminate, its workers still use the connections:
        //     they stay open and a daemon thread closes them once the pool
        //     does terminate.
        List<ClickHouseBatchRunnable> workers = new ArrayList<>(this.workerRunnables);
        this.workerRunnables.clear();
        if (poolTerminated) {
            closeWorkerConnections(workers);
        } else {
            log.error("stop(): the batch worker pool did not terminate within {} ms; {} worker thread(s) "
                    + "still running. Their pending batches are abandoned and redelivered from the last "
                    + "committed offset on the next start. Their connections stay open until the pool "
                    + "terminates, and the offset FIFO and the active engine are left unchanged.",
                    stopPoolTerminationTimeoutMs, pool.getActiveCount());
            deferWorkerConnectionClose(pool, workers);
        }

        // 4a'. Single-threaded mode has no pool: the writer lives in
        //      singleThreadedWriter and is used only by the Debezium event
        //      thread. Close it once that thread has stopped; while it is
        //      still running its connections stay open and a daemon thread
        //      closes them once the event executor terminates.
        ClickHouseBatchWriter singleWriter = this.singleThreadedWriter;
        if (singleWriter != null) {
            if (eventThreadStopped) {
                closeSingleThreadedWriter(singleWriter);
                this.singleThreadedWriter = null;
            } else {
                log.error("stop(): the Debezium event thread did not terminate within {} ms; the "
                        + "single-threaded writer's connections stay open until it terminates.",
                        stopEventTerminationTimeoutMs);
                deferSingleThreadedWriterConnectionClose(this.singleThreadDebeziumEventExecutor, singleWriter);
            }
        }

        // 4b. The online primary-key backfill thread: interrupted and waited
        //     for a few seconds at most; an interrupted copy re-runs at the
        //     next start (idempotent, Spec 06.09 §3.3.2 step 6).
        try {
            PrimaryKeyBackfill backfill;
            synchronized (this) {
                backfill = this.primaryKeyBackfill;
            }
            if (backfill != null) {
                backfill.shutdown();
            }
        } catch (Exception e) {
            log.error("Error stopping the primary-key backfill thread", e);
        }

        // 4c. A resume replay that was still being counted when the engine
        //     stopped is reported now rather than lost (spec 01.07 section 3.5).
        ResumeReplayLogSummary.flushInstalled("engine stop");

        // 5. Nobody can write or acknowledge anything registered so far: abandon
        //    it so the next engine in this process starts from a quiescent FIFO.
        //    Only once the pool has terminated: reset() requires that no worker
        //    can still report a write. Otherwise the FIFO keeps its units, and
        //    the next setup() abandons them (step 4).
        int abandoned = 0;
        if (poolTerminated && producerFailure == null
                && (activeEngine == null || activeEngine == this)) {
            abandoned = DebeziumOffsetManagement.reset();
            if (abandoned > 0) {
                log.warn("stop(): {} handed-off batch(es) were still unacknowledged when the worker "
                        + "pool terminated and have been abandoned. Their offsets were never "
                        + "committed, so the next start redelivers them from the last committed "
                        + "position.", abandoned);
            }
            // 6. This engine no longer owns anything in the FIFO. Only its own
            //    registration is released: a late stop() of an older instance must
            //    not un-register the engine that replaced it.
            if (activeEngine == this) {
                activeEngine = null;
            }
        }

        Metrics.stop();
        if (producerFailure != null) {
            throw producerFailure;
        }
        return abandoned;
    }

    /**
     * Closes the connections of every worker runnable. A failure on one is
     * logged and the rest are still closed. Call only once the worker's pool
     * has terminated.
     */
    private static void closeWorkerConnections(List<ClickHouseBatchRunnable> workers) {
        for (ClickHouseBatchRunnable worker : workers) {
            try {
                worker.closeConnections();
            } catch (Exception e) {
                log.error("Error closing a worker's connections", e);
            }
        }
    }

    /**
     * Closes the connections of workers that were still running when
     * {@link #stop()} gave up on their pool. A daemon thread waits for the pool
     * to terminate and then closes them, so the timed-out stop does not leak
     * them. The thread waits as long as the pool needs: a worker stuck forever
     * keeps the daemon waiting, and the JVM does not wait for it.
     */
    private static void deferWorkerConnectionClose(ClickHouseBatchExecutor pool,
                                                   List<ClickHouseBatchRunnable> workers) {
        Thread closer = new Thread(() -> {
            try {
                while (!pool.awaitTermination(1, TimeUnit.MINUTES)) {
                    // Still draining; keep waiting for termination.
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.warn("stop(): interrupted while waiting to close the connections of {} worker(s); "
                        + "they stay open.", workers.size());
                return;
            }
            closeWorkerConnections(workers);
        }, "debezium-stop-connection-close");
        closer.setDaemon(true);
        closer.start();
    }

    /**
     * Closes the single-threaded writer's connections. A failure is logged
     * and never rethrown.
     */
    private static void closeSingleThreadedWriter(ClickHouseBatchWriter writer) {
        try {
            writer.closeConnections();
        } catch (Exception e) {
            log.error("Error closing the single-threaded writer's connections", e);
        }
    }

    /**
     * Closes the single-threaded writer's connections once the Debezium event
     * executor has terminated. A daemon thread waits for termination, so a
     * timed-out stop does not leak them and the event thread keeps using its
     * writer undisturbed until it stops.
     */
    private static void deferSingleThreadedWriterConnectionClose(ExecutorService eventExecutor,
                                                                 ClickHouseBatchWriter writer) {
        Thread closer = new Thread(() -> {
            try {
                while (!eventExecutor.awaitTermination(1, TimeUnit.MINUTES)) {
                    // Still running; keep waiting for termination.
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.warn("stop(): interrupted while waiting to close the single-threaded writer's "
                        + "connections; they stay open.");
                return;
            }
            closeSingleThreadedWriter(writer);
        }, "debezium-stop-single-writer-close");
        closer.setDaemon(true);
        closer.start();
    }

    /**
     * Waits, bounded by {@link #stopDrainTimeoutMs}, for the still-running pool
     * to write and acknowledge everything handed off before the engine was
     * closed. A timeout is logged and tolerated: whatever remains is abandoned
     * by {@link #stop()} and redelivered on the next start. Skipped when there
     * is no pool (single-threaded mode) or it is already shut down.
     */
    private void drainBeforeStop() {
        if (this.executor == null || this.executor.isShutdown()) {
            return;
        }
        long deadline = System.currentTimeMillis() + stopDrainTimeoutMs;
        while (!isPipelineQuiescent()) {
            if (System.currentTimeMillis() >= deadline) {
                log.warn("stop(): {} still pending after {} ms; shutting the pool down anyway. "
                        + "The pending batches are abandoned and redelivered on the next start.",
                        describePendingHandoff(), stopDrainTimeoutMs);
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.warn("stop(): interrupted while draining; {} still pending and abandoned.",
                        describePendingHandoff());
                return;
            }
        }
    }

    /**
     * JDBC driver property key — tells ClickHouse JDBC 0.9.x to silently
     * ignore unsupported calls (setAutoCommit, commit, rollback).
     * Keep in sync with SinkConnectorDataSource.IGNORE_UNSUPPORTED_KEY.
     */
    private static final String IGNORE_UNSUPPORTED_KEY = "jdbc_ignore_unsupported_values";

    /**
     * URL marker understood by com.clickhouse.jdbc.ClickHouseDriver (0.7+):
     * selects the legacy V1 driver implementation for this URL.
     * Keep in sync with SinkConnectorDataSource.V1_DRIVER_MARKER.
     */
    static final String V1_DRIVER_MARKER = "clickhouse.jdbc.v1";

    /** Debezium's heartbeat interval property. Defaults to 0 (disabled). */
    static final String HEARTBEAT_INTERVAL_MS = "heartbeat.interval.ms";

    /**
     * Default heartbeat interval applied when the user has not set one.
     *
     * <p>Short enough that a snapshot of a small, idle database reaches its
     * committed end-of-snapshot state within seconds rather than never; long
     * enough to be irrelevant to a busy source, where rows are flowing and
     * the heartbeat path is not what advances the offset.</p>
     */
    static final String DEFAULT_HEARTBEAT_INTERVAL_MS = "5000";

    /**
     * Ensures Debezium emits heartbeats, because the connector's
     * end-of-snapshot state depends on them.
     *
     * <p><b>Why this is not optional (issue #1379, "Initial Snapshot never
     * finishes").</b> Debezium marks a snapshot complete only AFTER the last
     * snapshot row is emitted, so every snapshot ROW still carries
     * {@code snapshot=INITIAL, snapshot_completed=false}. The completed state
     * rides exclusively on records emitted after the snapshot. On a source
     * that is idle once the snapshot ends -- which is the normal case for the
     * small test databases people first try the connector on -- there are no
     * such records except heartbeats.</p>
     *
     * <p>Committing the offset from those control records is what
     * {@code commitControlRecordOffset} exists to do. But that machinery can
     * only act on a heartbeat that is actually emitted, and Debezium's
     * {@code heartbeat.interval.ms} defaults to 0, which disables heartbeats
     * entirely. The connector never set it. So on an idle source the fix had
     * nothing to fire on and the offset stayed at
     * {@code snapshot_completed=false} forever.</p>
     *
     * <p><b>Why that is destructive rather than cosmetic.</b> On restart
     * Debezium reads the persisted offset, sees a snapshot that never
     * completed, and re-runs the whole snapshot from the beginning
     * ({@code InitialSnapshotter#shouldSnapshotData} keys off exactly this
     * state). Every restart re-snapshots, so the connector can never make
     * forward progress past its first snapshot and the target is rewritten
     * from scratch each time.</p>
     *
     * <p>A user-supplied value always wins: this only fills in a default when
     * the property is absent or blank. Setting it to {@code 0} explicitly is
     * honoured, which keeps the escape hatch for anyone who has a reason to
     * disable heartbeats and accepts the consequence.</p>
     *
     * @param props the Debezium properties, mutated in place.
     */
    /** Debezium's two-digit-year adjuster property. Defaults to true in Debezium. */
    static final String ENABLE_TIME_ADJUSTER = "enable.time.adjuster";

    /**
     * Forces {@code enable.time.adjuster=false} unless the user set it
     * (spec 07.03 §3.4).
     *
     * <p>Debezium's default is {@code true}: a two-digit year — and, on the
     * MySQL connector, any year below 100 — is remapped into 1970–2069, so a
     * source value of {@code 0001-01-01} arrives as {@code 2001-01-01}. That is
     * a value-level divergence with row counts intact, and it is not something
     * the connector may decide on the source's behalf. Only the Ansible
     * deployment template disabled it; the JAR, the Docker configurations and
     * every hand-written configuration ran with the adjuster on. A blank value
     * counts as unset; an explicit value, even {@code true}, is the operator's
     * call and is left alone.</p>
     *
     * @param props the Debezium properties, mutated in place.
     */
    static void ensureTimeAdjusterDisabled(Properties props) {
        if (props == null) {
            return;
        }
        String configured = props.getProperty(ENABLE_TIME_ADJUSTER);
        if (configured != null && !configured.trim().isEmpty()) {
            if (Boolean.parseBoolean(configured.trim())) {
                log.warn("{}={} is set by configuration: Debezium will remap years below 100 into "
                        + "1970-2069 (e.g. 0001-01-01 -> 2001-01-01), so such source values will not "
                        + "match in ClickHouse.", ENABLE_TIME_ADJUSTER, configured);
            }
            return;
        }
        props.setProperty(ENABLE_TIME_ADJUSTER, "false");
        log.info("{} not set; defaulting it to false so years below 100 are replicated as the source "
                + "holds them.", ENABLE_TIME_ADJUSTER);
    }

    static void ensureHeartbeatInterval(Properties props) {
        if (props == null) {
            return;
        }
        String configured = props.getProperty(HEARTBEAT_INTERVAL_MS);
        if (configured != null && !configured.trim().isEmpty()) {
            log.info("Heartbeat interval is set to {}ms by configuration; leaving it "
                            + "unchanged. Note that a value of 0 disables heartbeats, and "
                            + "on a source that goes idle after the initial snapshot the "
                            + "snapshot's completed state will then never be committed "
                            + "(issue #1379).",
                    configured);
            return;
        }
        props.setProperty(HEARTBEAT_INTERVAL_MS, DEFAULT_HEARTBEAT_INTERVAL_MS);
        log.info("No {} configured; defaulting to {}ms. Heartbeats are what carry the "
                        + "end-of-snapshot state to the offset store on an idle source, so "
                        + "leaving them disabled would make the initial snapshot re-run on "
                        + "every restart (issue #1379).",
                HEARTBEAT_INTERVAL_MS, DEFAULT_HEARTBEAT_INTERVAL_MS);
    }

    /** Debezium's binary handling mode property. Debezium's own default is {@code bytes}. */
    static final String BINARY_HANDLING_MODE = "binary.handling.mode";

    /**
     * The binary handling mode applied when the user has not set one.
     *
     * <p>Base64 is the mode the shipped deployment templates, the sample
     * configurations, the Python loader, the checksum tools and the e2e
     * suite all use, so it is the connector's default too: one mode across
     * every component means a snapshot and the streamed rows it is joined by
     * carry the same text, and a checksum compares like with like without
     * being told which mode each side ran.</p>
     */
    static final String DEFAULT_BINARY_HANDLING_MODE = "base64";

    /**
     * Ensures {@code binary.handling.mode} is set, defaulting it to
     * {@code base64} when the user has not chosen a mode.
     *
     * <p>The mode decides what lands in a {@code String} column that holds a
     * binary value: Debezium's default {@code bytes} delivers a BYTES value
     * that this connector renders as lower-case hex, {@code base64} delivers
     * the base64 text, and {@code hex} delivers upper-case hex (spec 07.05
     * section 3.2). The default has to match the other components that read
     * or write the same tables — a loader that renders base64 text into a
     * column the stream fills with hex text makes every binary column differ
     * with the row counts intact.</p>
     *
     * <p>A user-supplied value always wins: this only fills in a default when
     * the property is absent or blank, which is what an existing deployment
     * that relies on Debezium's default looks like on the wire.</p>
     *
     * @param props the Debezium properties, mutated in place.
     */
    static void ensureBinaryHandlingMode(Properties props) {
        if (props == null) {
            return;
        }
        String configured = props.getProperty(BINARY_HANDLING_MODE);
        if (configured != null && !configured.trim().isEmpty()) {
            log.info("{}={} by configuration; leaving it unchanged.", BINARY_HANDLING_MODE, configured.trim());
            return;
        }
        props.setProperty(BINARY_HANDLING_MODE, DEFAULT_BINARY_HANDLING_MODE);
        log.info("No {} configured; defaulting to {} so binary values are stored in the same text the "
                        + "loader and the checksum tools use (spec 07.05 section 3.2).",
                BINARY_HANDLING_MODE, DEFAULT_BINARY_HANDLING_MODE);
    }

    /**
     * Warns when {@code persist.raw.bytes=true} cannot take effect because the
     * effective {@code binary.handling.mode} is not {@code bytes}.
     *
     * <p>The raw-bytes branch in the value mapper is selected by the CONFIG FLAG
     * ({@code ClickHouseDataTypeMapper}), not by the carrier type
     * (spec 07.05 section 3.2). Under {@code base64} — which this connector makes
     * the default, so a deployment that never set the key now runs it — Debezium
     * has already rendered a binary value to base64 TEXT, so there are no bytes
     * left to persist raw and the flag silently does nothing. Under {@code hex}
     * the same. The upgrade therefore changes how binary columns are stored for a
     * deployment that relied on Debezium's own {@code bytes} default while still
     * setting {@code persist.raw.bytes=true}, and nothing else pairs the two
     * settings, so this is the only place the operator is told.</p>
     *
     * <p>Must run AFTER {@link #ensureBinaryHandlingMode}, so the mode read here
     * is the effective one rather than the operator's absent key.</p>
     *
     * @param props the Debezium properties, after the mode has been defaulted.
     */
    static void warnIfPersistRawBytesHasNoEffect(Properties props) {
        if (props == null) {
            return;
        }
        String rawBytes = props.getProperty(
                ClickHouseSinkConnectorConfigVariables.PERSIST_RAW_BYTES.toString());
        if (rawBytes == null || !Boolean.parseBoolean(rawBytes.trim())) {
            return;
        }
        String mode = props.getProperty(BINARY_HANDLING_MODE);
        if ("bytes".equalsIgnoreCase(mode == null ? "" : mode.trim())) {
            return;
        }
        log.warn("{}=true has NO EFFECT while {}=\"{}\": Debezium has already rendered binary values to "
                        + "text, so there are no raw bytes left to persist and the column holds that text "
                        + "instead. Set {}=\"bytes\" to keep raw bytes (and pass the matching binary mode to "
                        + "the loader and the checksum tools: spec 07.05 section 3.2), or remove "
                        + "{}=true to make the intended text encoding explicit.",
                ClickHouseSinkConnectorConfigVariables.PERSIST_RAW_BYTES, BINARY_HANDLING_MODE,
                mode == null ? "" : mode.trim(), BINARY_HANDLING_MODE,
                ClickHouseSinkConnectorConfigVariables.PERSIST_RAW_BYTES);
    }

    /**
     * Ensures the ClickHouse JDBC URL in the given property key has the
     * {@code jdbc_ignore_unsupported_values=true} parameter, which prevents
     * the driver from throwing SQLFeatureNotSupportedException on calls
     * like setAutoCommit(false) that ClickHouse does not support.
     */
    static void ensureIgnoreUnsupportedValuesParam(Properties props, String key) {
        ensureUrlParam(props, key, IGNORE_UNSUPPORTED_KEY + "=true");
    }

    /**
     * Ensures the ClickHouse JDBC URL stored under the given property key
     * carries the given {@code key=value} URL parameter (no-op if the
     * parameter key is already present or the URL is not a ClickHouse one).
     */
    static void ensureUrlParam(Properties props, String propKey, String param) {
        String url = props.getProperty(propKey);
        if (url == null || !url.startsWith("jdbc:clickhouse:")) {
            return;
        }
        String paramKey = param.substring(0, param.indexOf('='));
        if (url.contains(paramKey)) {
            return;
        }
        String separator = url.contains("?") ? "&" : "?";
        props.setProperty(propKey, url + separator + param);
    }

    /**
     * Routes the ClickHouse JDBC URL under the given property key through
     * {@link ValidatingClickHouseDriver}, so that a connection is only handed
     * to Debezium once the server has been proven reachable.
     * <p>
     * Without this, the V2 driver's lazily-connected object keeps Debezium's
     * {@code RetriableConnection} on its unbounded, sleepless
     * statement-failure branch: it never reaches the reconnect branch that
     * honours {@code retry.max.attempts} / {@code wait.retry.delay.ms}.
     * <p>
     * No-op when the URL is absent or is not a ClickHouse URL.
     *
     * @param props   the Debezium properties, modified in place.
     * @param propKey the property holding the JDBC URL.
     */
    static void useValidatingDriver(Properties props, String propKey) {
        String url = props.getProperty(propKey);
        String checked = ValidatingClickHouseDriver.toCheckedUrl(url);
        if (checked == null || checked.equals(url)) {
            return;
        }
        try {
            ValidatingClickHouseDriver.register();
        } catch (SQLException e) {
            // Leave the URL on the stock driver rather than producing one no
            // registered driver accepts.
            log.error("Could not register the validating ClickHouse driver; "
                    + "leaving {} on the default driver", propKey, e);
            return;
        }
        props.setProperty(propKey, checked);
    }

    /**
     * Flushes all buffered records and pauses the batch executor so that
     * no further writes reach ClickHouse until {@link #resumeAfterFlush()}
     * is called.
     *
     * <p>This is used by the checksum tool to quiesce the connector without
     * fully stopping it:
     * <ol>
     *   <li>Set the executor's pause flag — any currently executing batch
     *       finishes, but no new batch starts.</li>
     *   <li>Wait for the in-flight batch to drain (up to 30 seconds).</li>
     * </ol>
     *
     * <p>After this method returns the connector is still running (Debezium
     * still captures WAL events into the internal queue), but nothing is
     * written to ClickHouse.
     *
     * @throws IllegalStateException if the executor is not initialised.
     */
    public void flushAndPause() {
        ClickHouseBatchExecutor pool = this.executor;
        if (pool == null || pool.isShutdown()) {
            // A stopped engine's pool runs nothing: pausing it pauses nothing,
            // and reporting success would tell the checksum tool writes have
            // stopped while the live engine keeps writing (spec 01.01 section 3.4).
            throw new IllegalStateException("The batch executor is "
                    + (pool == null ? "not initialised" : "shut down (engine stopped)")
                    + " -- cannot flush");
        }
        log.info("FLUSH: Pausing batch executor (drain buffered records)...");
        pool.pause();

        // Wait briefly for any in-flight batch to complete.
        // The pause flag is checked in beforeExecute(), so the currently running
        // task will finish normally; we just need to give it time.
        try {
            TimeUnit.SECONDS.sleep(5);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log.info("FLUSH: Batch executor paused — no new writes will reach ClickHouse");
    }

    /**
     * Resumes the batch executor after a previous {@link #flushAndPause()}.
     *
     * @throws IllegalStateException if the executor is not initialised.
     */
    public void resumeAfterFlush() {
        ClickHouseBatchExecutor pool = this.executor;
        if (pool == null || pool.isShutdown()) {
            throw new IllegalStateException("The batch executor is "
                    + (pool == null ? "not initialised" : "shut down (engine stopped)")
                    + " -- cannot resume");
        }
        log.info("FLUSH: Resuming batch executor — writes to ClickHouse will restart");
        pool.resume();
    }

    /**
     * Parses the database configuration from the connector configuration.
     *
     * @param config The ClickHouse sink connector configuration.
     * @return A DBCredentials object with the database connection details.
     */
    DBCredentials parseDBConfiguration(ClickHouseSinkConnectorConfig config) {
        DBCredentials dbCredentials = new DBCredentials();

        dbCredentials.setHostName(config.getString(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_URL.toString()));
        dbCredentials.setPort(config.getInt(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_PORT.toString()));
        dbCredentials.setUserName(config.getString(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_USER.toString()));
        dbCredentials.setPassword(config.getString(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_PASS.toString()));
        dbCredentials.setDatabase("system");

        return dbCredentials;
    }

    /**
     * Function to perform DDL operation on the main thread.
     *
     * @param DDL             The DDL statement to be executed.
     * @param props           The connector properties.
     * @param sr              The source record.
     * @param config          The connector configuration.
     * @param recordCommitter The record committer for offset management.
     * @param cdcRecord       The CDC change event record.
     * @param lastRecordInBatch True if this is the last record in the batch.
     */
    /**
     * How often the DDL drain logs the backlog it is still waiting on. NOT a
     * timeout: the drain waits as long as the workers are alive (spec 06.01
     * §3.2). Package-private and mutable for tests.
     */
    static volatile long ddlDrainWarnIntervalMs = 60_000;

    /**
     * Brings the writer to a standstill before a DDL is applied.
     *
     * <p>Three steps, in order: let the queued records be picked up and written
     * while the pool is still running -- on EVERY handoff path: the legacy
     * queue, every per-thread routed queue, and the batches a worker has
     * already dequeued but not yet acknowledged; stop new batches from
     * starting; then wait for the batches still inside a task body to finish.
     * Only then is every record that was read under the pre-ALTER schema
     * actually in ClickHouse.</p>
     *
     * <p>The wait is bounded by LIVENESS, not by time. A backlog that is slow to
     * drain -- a worker retrying a transient ClickHouse error such as
     * {@code TOO_MANY_PARTS}, or a reconnect -- is waited for, with a WARN
     * naming the backlog every {@link #ddlDrainWarnIntervalMs}; a fixed timeout
     * used to turn that into a {@link DDLReplicationException}, an engine
     * restart, the same drain again, and after {@code errors.max.retries} a
     * permanent stop -- for a condition that would have cleared. The only
     * backlog that can NEVER drain is one whose worker is dead
     * ({@link #failIfWorkerDied}); that, and an interrupt (the engine being
     * closed), abort the attempt with an {@link IllegalStateException} naming
     * the backlog; the caller raises it as a {@link DDLReplicationException}.
     * Applying the DDL over pending rows would write them against the altered
     * table with matching row counts -- silent corruption -- so the DDL is never
     * applied until the backlog is gone.</p>
     */
    private void drainBeforeDDL() {
        // Single-threaded mode has no worker pool and no async handoff queue:
        // singleThreadedWriter.persistRecords() runs inline on this same
        // Debezium thread, so every row read before this DDL is already in
        // ClickHouse and there is nothing to drain. `this.executor` is never
        // created in that mode (setupProcessingThread returns early), so the
        // pause()/awaitQuiescent() below would NPE and drop the DDL. Treat the
        // absence of a pool as "already quiescent".
        if (this.executor == null) {
            return;
        }

        // Step 1: drain everything already queued before touching the schema.
        // Extracted as awaitPipelineQuiescent() so a TRUNCATE row-event can
        // reuse the same cross-shard barrier under key-aware routing (spec 03.07).
        awaitPipelineQuiescent();

        long started = System.currentTimeMillis();

        // Step 2: no new batches may start.
        this.executor.pause();

        // Step 3: wait out the batches already inside a task body.
        //
        // pause() + awaitQuiescent() together are what make the writer
        // genuinely quiescent, and the check-then-act window between them is
        // already closed inside ClickHouseBatchExecutor (the pause test and
        // the in-flight increment share one monitor). A batch that slipped
        // onto a thread just before the pause is therefore counted, and waited
        // out here, rather than racing the ALTER.
        //
        // A batch retrying a transient error stays inside its task body for
        // the whole retry sequence, so this wait is bounded by liveness too.
        while (!this.executor.awaitQuiescent(ddlDrainWarnIntervalMs)) {
            failIfWorkerDiedDuringDrain();
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException(
                        "DDL drain interrupted while a batch was in flight; aborting this DDL "
                                + "attempt rather than applying it over in-flight writes.");
            }
            log.warn("DDL drain: a batch is still inside a worker after {} ms; waiting for it to "
                    + "finish before the DDL is applied.", System.currentTimeMillis() - started);
        }
    }

    /**
     * Blocks until the whole write pipeline is quiescent: the legacy {@code
     * records} queue is empty, every routed queue is empty, and no handed-off
     * batch is still unacknowledged ({@link #isPipelineQuiescent()}). This is
     * step 1 of {@link #drainBeforeDDL()}, extracted so a TRUNCATE row-event
     * can reuse the same drain as a cross-shard barrier (spec 03.07): under
     * key-aware routing a table's rows are spread over several worker queues,
     * so a TRUNCATE (which routes to the table's base shard) must wait for
     * every one of them to flush before AND after it is applied, or a keyed
     * row on another queue could be applied out of order around the truncate.
     * The pool stays RUNNING (no pause), so the queues can drain; a dead
     * worker or an interrupt aborts rather than waiting forever.
     */
    private void awaitPipelineQuiescent() {
        // Single-threaded mode writes inline on this thread; nothing is ever
        // queued or outstanding, so the pipeline is quiescent by construction.
        if (this.executor == null) {
            return;
        }
        long started = System.currentTimeMillis();
        long warnAt = started + ddlDrainWarnIntervalMs;
        while (!isPipelineQuiescent()) {
            // A backlog whose worker is dead can never drain: abort now with the
            // worker's cause. A slow or retrying batch is not terminal.
            failIfWorkerDiedDuringDrain();
            long now = System.currentTimeMillis();
            if (now >= warnAt) {
                log.warn("Pipeline drain: {} still pending after {} ms; the writers are alive, "
                        + "so the backlog is a slow or retrying batch, not a dead one.",
                        describePendingHandoff(), now - started);
                warnAt = now + ddlDrainWarnIntervalMs;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(
                        "Pipeline drain interrupted before the writer was quiescent.");
            }
        }
    }

    /**
     * Whether the converted batch contains a TRUNCATE row-event. Used to
     * bracket the handoff with {@link #awaitPipelineQuiescent()} under
     * key-aware routing (spec 03.07 section 3): a single linear pass, no
     * allocation.
     */
    private static boolean containsTruncate(List<ClickHouseStruct> records) {
        for (ClickHouseStruct r : records) {
            if (r != null && r.getCdcOperation()
                    == com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter.CDC_OPERATION.TRUNCATE) {
                return true;
            }
        }
        return false;
    }

    /**
     * Splits a poll batch into ordered segments at each TRUNCATE row-event:
     * every TRUNCATE becomes its own singleton segment, the runs of DML between
     * truncates are their own segments, and the source order of the whole batch
     * is preserved across the segments (spec 03.07 section 3.4). Pure and
     * package-private so the segmentation can be unit-tested without a running
     * pool. Mirrors the Lean model Replication.KeyRouting.appliedWithBarrier
     * (pre ++ t :: post).
     */
    static List<List<ClickHouseStruct>> splitAtTruncate(List<ClickHouseStruct> records) {
        List<List<ClickHouseStruct>> segments = new ArrayList<>();
        List<ClickHouseStruct> current = new ArrayList<>();
        for (ClickHouseStruct r : records) {
            boolean isTruncate = r != null && r.getCdcOperation()
                    == com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter.CDC_OPERATION.TRUNCATE;
            if (isTruncate) {
                if (!current.isEmpty()) {
                    segments.add(current);
                    current = new ArrayList<>();
                }
                List<ClickHouseStruct> truncateSegment = new ArrayList<>();
                truncateSegment.add(r);
                segments.add(truncateSegment);
            } else {
                current.add(r);
            }
        }
        if (!current.isEmpty()) {
            segments.add(current);
        }
        return segments;
    }

    /**
     * Hands off a poll batch that contains a TRUNCATE row-event under key-aware
     * routing, one segment at a time (spec 03.07 section 3.4). Each truncate
     * segment is bracketed by a full pipeline drain: everything before the
     * truncate is flushed and drained, the truncate is handed off alone (to the
     * table base shard) and drained, then the records after it continue. This
     * totally orders the truncate against every shard AND against the DML of the
     * same poll batch, which a single whole-batch bracket did not (it left the
     * truncate group and the same-batch DML groups visible to different workers
     * concurrently). Non-truncate segments are handed off as ordinary units.
     * The terminal record of the whole batch carries the Debezium committer, so
     * the offset commits only once every segment has been acknowledged, in
     * handoff (binlog) order.
     */
    private void appendSegmentedAtTruncate(List<ClickHouseStruct> convertedRecords)
            throws InterruptedException {
        for (List<ClickHouseStruct> segment : splitAtTruncate(convertedRecords)) {
            boolean isTruncateSegment = segment.size() == 1
                    && segment.get(0) != null
                    && segment.get(0).getCdcOperation()
                        == com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter.CDC_OPERATION.TRUNCATE;
            if (isTruncateSegment) {
                // Drain everything queued before the truncate, apply the
                // truncate alone, then drain it before anything after it.
                awaitPipelineQuiescent();
                appendToRecordsWithHashRouting(segment);
                awaitPipelineQuiescent();
            } else {
                appendToRecordsWithHashRouting(segment);
            }
        }
    }

    /**
     * The drain's liveness check: a dead worker makes the pending backlog
     * undrainable, so the DDL attempt is aborted -- naming the backlog and
     * carrying the worker's cause -- instead of waiting forever.
     */
    private void failIfWorkerDiedDuringDrain() {
        try {
            failIfWorkerDied();
        } catch (RuntimeException dead) {
            throw new IllegalStateException(String.format(
                    "DDL drain: a worker died while %s; that backlog can never drain and applying "
                            + "the DDL over it would write records captured under the previous "
                            + "schema against the altered table. Aborting this DDL attempt.",
                    describePendingHandoff()), dead);
        }
    }

    /**
     * Applies one source DDL and records its outcome in the DDL metrics: the
     * elapsed time of the whole application (parse, execution, retries,
     * acknowledgement) is counted under {@code fail=false} when it completed
     * and under {@code fail=true} when it threw. A DDL that was ignored (by
     * rule, filter or {@code disable.drop.truncate}) was never applied and is
     * not counted.
     */
    private void performDDLOperation(String DDL, Properties props, SourceRecord sr,
                                     ClickHouseSinkConnectorConfig config,
                                     DebeziumEngine.RecordCommitter<ChangeEvent<SourceRecord, SourceRecord>> recordCommitter,
                                     ChangeEvent<SourceRecord, SourceRecord> cdcRecord,
                                     boolean lastRecordInBatch, ClickHouseStruct chStruct) {
        final long ddlStartTimeMs = System.currentTimeMillis();
        boolean applied = false;
        try {
            applied = applyDDL(DDL, props, sr, config, recordCommitter, cdcRecord, lastRecordInBatch, chStruct);
        } catch (RuntimeException | Error failure) {
            recordDdlMetrics(DDL, ddlStartTimeMs, false);
            throw failure;
        }
        if (applied) {
            recordDdlMetrics(DDL, ddlStartTimeMs, true);
        }
    }

    /**
     * Records one applied DDL in {@link Metrics}. {@code failed} is the
     * negation of success: the counter used to receive the success flag as its
     * {@code failed} argument, tagging every successful DDL {@code fail="true"},
     * and was incremented by a duration measured after the work was done.
     *
     * @param ddl         the source statement
     * @param startTimeMs {@code System.currentTimeMillis()} taken BEFORE the statement was applied
     * @param succeeded   whether the statement was applied
     */
    static void recordDdlMetrics(String ddl, long startTimeMs, boolean succeeded) {
        long elapsedMs = Math.max(0L, System.currentTimeMillis() - startTimeMs);
        Metrics.updateDdlMetrics(ddl, startTimeMs, elapsedMs, !succeeded);
    }

    /**
     * The error table the DDL path records failures in: the connector's
     * {@code default.error.table}, read through the config so its default
     * applies, never straight from the properties (which is null when the key
     * is not set, so the failure was written to a table that does not exist).
     */
    static String resolveErrorTableName(ClickHouseSinkConnectorConfig config) {
        String configured = config.getString(ClickHouseSinkConnectorConfigVariables.ERROR_TABLE_NAME.toString());
        if (configured == null || configured.trim().isEmpty() || configured.equalsIgnoreCase("null")) {
            return DEFAULT_ERROR_TABLE_NAME;
        }
        return configured;
    }

    /** The table the error path falls back to when none is configured. */
    static final String DEFAULT_ERROR_TABLE_NAME = "replica_source_error";

    /**
     * @return true when the DDL was applied and acknowledged; false when it
     *         was ignored (nothing was applied)
     */
    private boolean applyDDL(String DDL, Properties props, SourceRecord sr,
                             ClickHouseSinkConnectorConfig config,
                             DebeziumEngine.RecordCommitter<ChangeEvent<SourceRecord, SourceRecord>> recordCommitter,
                             ChangeEvent<SourceRecord, SourceRecord> cdcRecord,
                             boolean lastRecordInBatch, ClickHouseStruct chStruct) {
        String databaseName = getDatabaseName(sr);
        // Get source timezone from config
        String sourceTimeZone = config.getString(ClickHouseSinkConnectorConfigVariables.SOURCE_DATETIME_TIMEZONE.toString());
        // The ClickHouse zone for history statements (spec 07.03 section 3.1.2): the configured zone, which is
        // mandatory. Resolved lazily so that only the history-table paths below pay for it; it throws when unresolvable.
        final String configuredServerTimeZone = config.getString(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATETIME_TIMEZONE.toString());
        java.util.function.Supplier<String> serverTimeZone =
                () -> resolveHistoryServerTimeZone(config, configuredServerTimeZone).getId();
        // If replication histry is enabled, set database name to the replication history database name
        if(config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString())){
            databaseName = config.getString(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_DATABASE_NAME.toString());
        }

        StringBuffer clickHouseQuery = new StringBuffer();
        AtomicBoolean isDropOrTruncate = new AtomicBoolean(false);

        if (checkIfDDLNeedsToBeIgnored(DDL, props, sr, isDropOrTruncate)) {
            log.info("Ignored Source DB DDL: " + DDL + " Snapshot:" + isSnapshotDDL(sr));
            return false;
        }

        // A multi-table RENAME TABLE a TO b, c TO d is translated for the captured pairs only: forwarding
        // an excluded pair would rename a table the connector does not replicate.
        final String translatedDDL = retainCapturedRenamePairs(DDL, sr, props);
        if (translatedDDL == null) {
            lastIgnoredDDL = DDL;
            log.info("Ignoring DDL: no pair of the RENAME TABLE is inside the database/table include/exclude "
                    + "lists. DDL: {}", DDL);
            return false;
        }

        DDLParserService ddlParserService = DDLParserFactory.getParser(props, writer, config, databaseName);
        // The statement time of this DDL event: an ADD COLUMN ... DEFAULT
        // CURRENT_TIMESTAMP is back-filled on the source with this instant,
        // so the translator needs it to emit the same value (Spec 06.04 §3.2.2).
        ddlParserService.setDdlEventTimestampMs(chStruct.getTs_ms());
        // The columns this statement may translate are the ones the record path
        // itself replicates: an excluded column must not be created either, or
        // the two paths disagree about the same table and a column the lists
        // keep out of the analytics database shows up empty (Spec 06.04 §3.6).
        // The lists name SOURCE tables, so the filter is matched against the
        // source database, not the destination one above.
        ddlParserService.setColumnFilter(DdlColumnFilter.from(props), sourceDatabaseName(sr));
        ddlParserService.parseSql(translatedDDL, "", clickHouseQuery, isDropOrTruncate);

        // DESTRUCTIVE: statement text is only parsed/classified/logged here; nothing is executed against any database.
        // disable.drop.truncate is decided AFTER the parse, on the statement
        // kind the parser found (DROP TABLE / TRUNCATE TABLE / DROP DATABASE).
        // It used to be tested BEFORE parseSql computed the flag, so it was
        // dead: a false flag, every time (spec 06.08 section 3.3).
        //
        // Snapshot-phase DDL is EXEMPT: with enable.snapshot.ddl=true Debezium
        // bootstraps the schema by emitting DROP TABLE IF EXISTS + CREATE TABLE
        // for every captured table, and that DROP is schema initialisation, not
        // a source-initiated data drop during streaming. Suppressing it leaves
        // a stale target table (e.g. a pre-created one with a narrower column
        // type) that the CREATE ... IF NOT EXISTS then cannot replace, so the
        // replica no longer matches MySQL. disable.drop.truncate exists to keep
        // rows the source removed WHILE REPLICATING, not to freeze the snapshot
        // schema (spec 06.08 section 3.5).
        if (isDropOrTruncateDisabled(props) && isDropOrTruncate.get() && !isSnapshotDDL(sr)) {
            lastIgnoredDDL = DDL;
            // DESTRUCTIVE: statement text is only parsed/classified/logged here; nothing is executed against any database.
            if (TRUNCATE_KEYWORD.matcher(DDL).find()) {
                logIgnoredTruncate(DDL, sr);
            } else {
                // Same wording as the other disable.drop.truncate WARNs (PrimaryKeyRebuild, PrimaryKeyBackfill): what is
                // kept, and the setting that keeps it. The targets name the table(s) the statement drops.
                // DESTRUCTIVE: a WARN log line only; the statement stays ignored and nothing is dropped here.
                log.warn("DROP of {} kept because {}=true: ClickHouse keeps the rows the source removed "
                        + "(a deliberate, operator-chosen divergence). DDL: {}",
                        DdlTableNames.affected(sr, DDL), SinkConnectorLightWeightConfig.DISABLE_DROP_TRUNCATE, DDL);
            }
            // The suppressed statement still supersedes a pending primary-key
            // backfill of the table: the operator keeps the rows already in
            // the table, not the retired pre-DDL ones (Spec 06.09 §3.3.2 step 7).
            cancelPrimaryKeyBackfillsSupersededBy(DDL, sr, props, config, databaseName, clickHouseQuery.toString());
            return false;
        }


        log.info("Executed Source DB DDL: " + DDL + " Snapshot:" + isSnapshotDDL(sr));
        // Use the configured MAX_RETRIES value for DDL operations. It is the number of ATTEMPTS, and at
        // least one: errors.max.retries=0 means "do not retry", not "do not run the DDL" -- a zero here
        // skipped the loop, executed nothing, acknowledged nothing and reported success.
        int MAX_DDL_RETRIES = Math.max(1, MAX_RETRIES);
        int ddlAttempts = 0;

        // Which steps of this DDL have already completed. A retry repeats only what has not: re-running
        // a statement that succeeded (because a LATER step or visibility poll failed) is not idempotent
        // for every DDL, and a repeated bulk close, key swap or audit row would be a duplicate.
        boolean ddlBackfillsCancelled = false;
        DdlExecutionProgress ddlProgress = new DdlExecutionProgress();
        boolean ddlExecuted = false;
        boolean historyBulkClosesApplied = false;
        boolean primaryKeyRebuilt = false;
        PrimaryKeyBackfill.Task pendingBackfillTask = null;
        boolean auditRowWritten = false;

        // Check if configuration is set to retry DDL
        String retryDDL = props.getProperty(SinkConnectorLightWeightConfig.DDL_RETRY.toString());
        String errorTableName = resolveErrorTableName(config);
        boolean retryDDLProperty = false;
        if (retryDDL != null && retryDDL.equalsIgnoreCase("true")) {
            retryDDLProperty = true;
        }

        // The most recent failure, carried as the cause of the terminal
        // exception so the operator sees the actual ClickHouse error.
        Exception lastFailure = null;

        while (ddlAttempts < MAX_DDL_RETRIES) {
            try {

                if(!config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_REPLICATION_LOG_ONLY.toString())) {
                    if (!ddlExecuted) {
                        // DESTRUCTIVE: statement text is only classified here; the drop of the retired copy it triggers is bounded to rebuild scratch tables.
                        if (!ddlBackfillsCancelled && isDropOrTruncate.get()) {
                            // A DROP TABLE / TRUNCATE TABLE / DROP DATABASE makes the
                            // pre-DDL rows of the table obsolete: cancel its pending
                            // primary-key backfill and drop the retired copy BEFORE
                            // the statement runs, so no later copy statement can
                            // resurrect the removed rows (Spec 06.09 §3.3.2 step 7).
                            cancelPrimaryKeyBackfillsSupersededBy(DDL, sr, props, config, databaseName,
                                    clickHouseQuery.toString());
                            ddlBackfillsCancelled = true;
                        }
                        executeDDL(clickHouseQuery.toString(), writer, config, databaseName, ddlProgress);
                        // From here a failure of a LATER step must not re-run the statement.
                        ddlExecuted = true;
                    }

                    // History mode (Spec 12.03 section 3.4): a source TRUNCATE
                    // TABLE / DROP-TABLE is translated to NO DDL text (so the
                    // executeDDL above ran nothing) and to one bulk-close
                    // request per named table, applied here in its place:
                    // every open row of the SCD2 table is closed at the event
                    // time and a delete marker is written per open row -- only
                    // INSERTs, the closed versions survive. This is the path a
                    // MySQL truncation actually arrives on (Debezium skips the
                    // op=t row event by default), and the E2E run saw the
                    // history erased by a TRUNCATE-TABLE here. A failure is
                    // deliberately NOT caught: it propagates exactly as a
                    // failed executeDDL does (error table, ddl.retry, terminal
                    // DDLReplicationException, offset never acknowledged).
                    List<MySqlDDLParserListenerImpl.HistoryBulkClose> historyBulkCloses =
                            ddlParserService.historyBulkCloses();
                    if (config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString())
                            && !historyBulkCloses.isEmpty() && !historyBulkClosesApplied) {
                        if (isSnapshotDDL(sr)) {
                            // Debezium's schema snapshot replays `DROP-TABLE IF EXISTS`
                            // before every `CREATE TABLE`. That is a bootstrap
                            // statement, not a source event: on a re-snapshot into an
                            // existing history database it would close every open row
                            // with a 'D' marker only for the snapshot to re-open them
                            // (Spec 12.03 section 3.4). Snapshot-phase TRUNCATE/DROP
                            // therefore close nothing; the audit row below still
                            // records the statement.
                            log.info("History mode: snapshot-phase {} closes no rows (Spec 12.03 section 3.4): {}",
                                    historyBulkCloses.get(0).op(), DDL);
                        } else {
                            executeHistoryBulkCloses(historyBulkCloses, chStruct, config, serverTimeZone.get(), DDL);
                        }
                        historyBulkClosesApplied = true;
                    }

                    // The statement changed the source table's row identity:
                    // swap in the empty table keyed by the new identity, here
                    // inside the DDL barrier and before the cache invalidation
                    // below (Spec 06.09 §3.3.1) -- metadata only -- and hand
                    // the copy of the rows to the online backfill thread
                    // (§3.3.2), so no table's replication waits on the copy. A
                    // swap failure is a DDLReplicationException and escapes
                    // this loop unretried.
                    PrimaryKeyRebuildPlan plan = ddlParserService.primaryKeyRebuildPlan();
                    if (plan != null && !primaryKeyRebuilt) {
                        pendingBackfillTask = PrimaryKeyRebuild.swap(plan, writer.getConnection(), props,
                                config, sourceDatabaseName(sr), System.currentTimeMillis());
                        primaryKeyRebuilt = true;
                    }
                    if (pendingBackfillTask != null) {
                        // Submitted exactly once, and retried alone if the submission itself fails:
                        // the swap above is done and must not be repeated.
                        primaryKeyBackfill(props, config).submit(pendingBackfillTask);
                        pendingBackfillTask = null;
                    }
                }

                // Invalidate cached DbWriter for the affected table(s) so that subsequent
                // inserts use the updated schema after DDL changes (e.g., ADD/DROP COLUMN).
                // The invalidation key must match the key the batch consumers use when
                // they look up the writer's cache version. Those consumers
                // (ClickHouseBatchRunnable/ClickHouseBatchWriter) apply
                // clickhouse.database.override.map to the source database name before
                // building the "database.table" key, so we must apply the same override
                // here. We start from the real source-mapped database
                // (getDatabaseName(sr)) -- except in replication-history mode, where
                // the consumers route EVERY table to replication.history.database.name
                // (ClickHouseBatchRunnable.resolveDatabaseName, Spec 12.01 section 3.2)
                // and key their cache by it: invalidating the source-named key left the
                // history table's column map stale after an ADD COLUMN, the first batch
                // bound the record against the old map, skipped the new column and left
                // its placeholder unbound, and the driver failed the batch with a
                // NullPointerException until the retry re-read the schema
                // (Spec 12.02 section 3.6).
                try {
                    String invalidationDatabaseName = getDatabaseName(sr);
                    boolean historyRouting = config.getBoolean(
                            ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString());
                    if (historyRouting) {
                        // The consumers' key is the history database verbatim: no
                        // prefix, schema suffix or override map is applied to it
                        // (ClickHouseBatchRunnable.resolveDatabaseName), so none is
                        // applied here either.
                        invalidationDatabaseName = config.getString(
                                ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_DATABASE_NAME.toString());
                    }
                    String rawDb = invalidationDatabaseName;
                    String overrideMapConfig = config.getString(
                            ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATABASE_OVERRIDE_MAP.toString());
                    Map<String, String> databaseOverrideMap = null;
                    if (overrideMapConfig != null && !historyRouting) {
                        databaseOverrideMap =
                                Utils.parseSourceToDestinationDatabaseMap(overrideMapConfig);
                    }
                    if (invalidationDatabaseName != null && !historyRouting) {
                        String dbPrefix = config.getString(
                                ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_COMMON_DATABASE_PREFIX.toString());
                        invalidationDatabaseName = Utils.applyDatabasePrefix(invalidationDatabaseName, dbPrefix);
                    }
                    if (invalidationDatabaseName != null && !historyRouting && config.getBoolean(
                            ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATABASE_SCHEMA_SUFFIX.toString())) {
                        String schemaTemplate = config.getString(
                                ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_COMMON_SCHEMA_TEMPLATE.toString());
                        if (schemaTemplate != null && !schemaTemplate.isEmpty()) {
                            String topic = sr != null ? sr.topic() : null;
                            String schema = Utils.extractSchemaFromTopic(topic);
                            invalidationDatabaseName = Utils.applyDatabaseSchemaSuffix(invalidationDatabaseName, schemaTemplate, schema);
                        }
                    }
                    if (databaseOverrideMap != null) {
                        if (databaseOverrideMap.containsKey(invalidationDatabaseName)) {
                            invalidationDatabaseName = databaseOverrideMap.get(invalidationDatabaseName);
                        } else if (rawDb != null && databaseOverrideMap.containsKey(rawDb)) {
                            invalidationDatabaseName = databaseOverrideMap.get(rawDb);
                        }
                    }
                    List<String> affected = DdlTableNames.affected(sr, DDL);
                    if (affected == null || affected.isEmpty()) {
                        // A PostgreSQL schema-change event may name no table in its
                        // tableChanges array, yet the topic still identifies it
                        // unambiguously. Resolve that before falling back, so the
                        // common Postgres DDL does not trigger a fleet-wide sweep.
                        String topicTable = Utils.getTableNameFromTopic(
                                sr.topic(), pgConfig.isSchemaPrefixEnabled(),
                                pgConfig.getCommonSchemaTemplate());
                        if (topicTable != null) {
                            affected = Collections.singletonList(topicTable);
                        }
                    }
                    if (affected == null || affected.isEmpty()) {
                        // The DDL changed something, but which table could not be
                        // resolved from the event, the statement text, or the topic.
                        // Leaving every cache in place would let writers keep binding
                        // against a schema this DDL just changed -- exactly the
                        // staleness that drops column values silently.
                        //
                        // Invalidate EVERYTHING instead. The cost is one metadata
                        // re-read per active table on its next batch; the cost of
                        // guessing wrong is undetectable data corruption.
                        log.warn("Could not resolve any table name for DDL [{}]; invalidating "
                                + "every cached schema rather than risk writing against a "
                                + "stale one.", DDL);
                        CacheInvalidationManager.getInstance().invalidateAll();
                    } else {
                        for (String tableName : affected) {
                            String tableKey = invalidationDatabaseName + "." + tableName;
                            CacheInvalidationManager.getInstance().invalidateTable(tableKey);
                            // Also invalidate the schema-drift detector cache so the next DML event
                            // re-fetches the updated ClickHouse schema immediately, without waiting
                            // for the TTL to expire.
                            if (pgConfig.getSchemaChangeDetector() != null) {
                                pgConfig.getSchemaChangeDetector().invalidateCache(tableKey);
                                log.debug("Schema-drift cache invalidated for {} after DDL: {}", tableKey, DDL);
                            }
                        }
                    }
                } catch (Exception e) {
                    // Same reasoning: a failure to work out WHAT to invalidate must
                    // never leave stale caches in service after a DDL.
                    log.warn("Error invalidating cache for DDL [{}]; invalidating every "
                            + "cached schema as a fail-safe.", DDL, e);
                    try {
                        CacheInvalidationManager.getInstance().invalidateAll();
                    } catch (Exception inner) {
                        log.error("Fail-safe cache invalidation also failed after DDL [{}]. "
                                + "Cached schemas may be stale; the bind-time check will fail "
                                + "affected batches rather than write dropped columns.", DDL, inner);
                    }
                }

                // If replication history is enabled, add the DDL row to the
                // audit table (Spec 12.04 section 3.3): AFTER execution and
                // BEFORE acknowledgement, and deliberately NOT caught here. A
                // failed audit insert propagates exactly as a failed
                // executeDDL does -- into the catch below: recorded in the
                // error table, retried under ddl.retry, terminal
                // (DDLReplicationException) when the budget is spent, and the
                // offset never acknowledged. It used to be logged and
                // swallowed, and the DDL's offset was acknowledged with the
                // audit row missing (Gap G-12.04-1, Invariant I9) -- in
                // replication-log-only mode the audit table is the only
                // output, so that was a silent loss.
                if (config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString())
                        && !auditRowWritten) {
                    String historyTableName = config.getString(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_TABLE_NAME.toString());
                    String replicationHistoryDatabaseName = config.getString(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_DATABASE_NAME.toString());
                    BinLogHistory binLogHistory = new BinLogHistory();
                    // Add the chStruct to the list
                    List<ClickHouseStruct> currentBatch = new ArrayList<>();
                    currentBatch.add(chStruct);
                    binLogHistory.addRecordsToHistoryTable(config, historyTableName, replicationHistoryDbConnection, DDL,
                            currentBatch, sourceTimeZone, serverTimeZone.get());
                    auditRowWritten = true;
                }

                DebeziumOffsetManagement.acknowledgeRecords(recordCommitter, cdcRecord, lastRecordInBatch);
                break;
            } catch (DDLReplicationException rebuildFailure) {
                // A primary-key rebuild that refused or failed (Spec 06.09):
                // already the loud, terminal type. It must NOT be retried by
                // this loop -- a repeated INSERT ... SELECT could double the
                // rows -- so it is recorded and re-thrown as is.
                log.error("Error executing DDL", rebuildFailure);
                try {
                    ErrorLogger.createErrorTable(systemDbConnection, config);
                    ErrorLogger.logError(systemDbConnection, rebuildFailure.getMessage(),
                        sr, databaseName, clickHouseQuery.toString(), props.getProperty("name"), errorTableName);
                } catch (SQLException ex) {
                    log.error("Failed to log DDL error to ClickHouse", ex);
                }
                throw rebuildFailure;
            } catch (Exception e) {
                lastFailure = e;
                log.error("Error executing DDL", e);
                // insert data into the error table -- BEFORE the retry
                // decision, so the record exists whether or not we halt.
                try {
                    ErrorLogger.createErrorTable(systemDbConnection, config);
                    ErrorLogger.logError(systemDbConnection, e.getMessage(),
                        sr, databaseName, clickHouseQuery.toString(), props.getProperty("name"), errorTableName);
                } catch (SQLException ex) {
                    log.error("Failed to log DDL error to ClickHouse", ex);
                }
                if (retryDDLProperty == false) {
                    // ddl.retry decides only whether to try AGAIN; it never
                    // makes a failed DDL survivable. Leaving the loop normally
                    // here (the previous behaviour) acknowledged the DDL offset
                    // and let the row stream continue against a schema that no
                    // longer matched MySQL: the table stayed without the column
                    // while rows kept flowing, count-clean. Terminal and loud
                    // instead -- see DDLReplicationException and the catch in
                    // processEveryChangeRecord.
                    throw new DDLReplicationException(
                            "DDL failed and ddl.retry is not enabled, so it is not retried; "
                                    + "halting the pipeline rather than skipping the schema "
                                    + "change: [" + DDL + "]", e);
                }
                try {
                    Thread.sleep(ddlRetryBackoffMs);
                } catch (InterruptedException ex) {
                    // Stop asked this thread to finish: keep the flag and halt
                    // loudly instead of retrying a schema change nobody waits
                    // for any more (spec 06.08 section 3.2 item 5).
                    Thread.currentThread().interrupt();
                    throw new DDLReplicationException(
                            "Interrupted while waiting to retry DDL; it was not applied: ["
                                    + DDL + "]", ex);
                }
                ddlAttempts++;
            }
            if (ddlAttempts >= MAX_DDL_RETRIES) {
                // Terminal DDL failure. Raise the loud, non-swallowed type so
                // the pipeline halts here instead of advancing past a schema
                // change that never reached ClickHouse. See
                // DDLReplicationException and the catch in
                // processEveryChangeRecord.
                throw new DDLReplicationException(
                        "Max retries exceeded applying DDL to ClickHouse: [" + DDL + "]", lastFailure);
            }
        }
        return true;
    }

    /**
     * Sets up the system database connection using the provided database
     * credentials and connector configuration.
     *
     * @param dbCredentials The database credentials.
     * @param config        The ClickHouse sink connector configuration.
     * @return The system database {@link Connection}.
     */
    private Connection setSystemDbConnection(DBCredentials dbCredentials, ClickHouseSinkConnectorConfig config) {
        String jdbcUrl = BaseDbWriter.getConnectionString(dbCredentials.getHostName(),
                dbCredentials.getPort(), BaseDbWriter.SYSTEM_DB);

        Connection conn = SystemDbConnectionRetry.createSystemDbConnectionWithRetry(jdbcUrl, dbCredentials, config);
        writer = new BaseDbWriter(dbCredentials.getHostName(), dbCredentials.getPort(),
                BaseDbWriter.SYSTEM_DB, dbCredentials.getUserName(), dbCredentials.getPassword(),
                config, conn);
        return conn;
    }


    /**
     * Logs the effective zones once per JVM (spec 07.03 section 3.1.2). Both are explicit: the config
     * constructor has already refused an unset value.
     */
    private static void logEffectiveTimeZones(ClickHouseSinkConnectorConfig config) {
        String clickHouseZone = TimeZoneResolver.clickHouseZone(
                config.getString(TimeZoneResolver.CLICKHOUSE_DATETIME_TIMEZONE)).getId();
        String sourceZone = TimeZoneResolver.resolve(TimeZoneResolver.SOURCE_CONNECTION_TIMEZONE,
                config.getString(ClickHouseSinkConnectorConfigVariables.SOURCE_DATETIME_TIMEZONE.toString()),
                TimeZoneResolver.Kind.SOURCE).getId();
        StartupZonePolicy.logEffective(clickHouseZone, sourceZone);
    }

    /**
     * Runs the zone cross-check on a short-lived ClickHouse connection. A mismatch is a WARN per column; any failure
     * to run the check (no connection, query error, unreadable server zone) is also a WARN. Startup continues.
     */
    private void checkClickHouseZonesAtStartup(ClickHouseSinkConnectorConfig config) {
        DBCredentials dbCredentials = parseDBConfiguration(config);
        String jdbcUrl = BaseDbWriter.getConnectionString(dbCredentials.getHostName(),
                dbCredentials.getPort(), BaseDbWriter.SYSTEM_DB);
        // The resolved zone, not the raw value. The config constructor has already refused an unset value.
        String zone = TimeZoneResolver.clickHouseZone(config.getString(TimeZoneResolver.CLICKHOUSE_DATETIME_TIMEZONE)).getId();
        Supplier<Connection> connections = () -> BaseDbWriter.createConnection(jdbcUrl,
                BaseDbWriter.DATABASE_CLIENT_NAME, dbCredentials.getUserName(), dbCredentials.getPassword(),
                BaseDbWriter.SYSTEM_DB, config);
        ClickHouseZoneCrossCheck.checkAtStartup(zone, connections);
    }

    /**
     * Sets up the replication history database connection using the provided database
     * credentials and connector configuration.
     *
     * @param dbCredentials The database credentials.
     * @param config        The ClickHouse sink connector configuration.
     * @return The replication history database {@link Connection}.
     */
    private Connection setReplicationHistoryDbConnection(DBCredentials dbCredentials, ClickHouseSinkConnectorConfig config) {
        String jdbcUrl = BaseDbWriter.getConnectionString(dbCredentials.getHostName(),
                dbCredentials.getPort(), config.getString(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_DATABASE_NAME.toString()));
        return BaseDbWriter.createConnection(jdbcUrl, BaseDbWriter.DATABASE_CLIENT_NAME,
                dbCredentials.getUserName(), dbCredentials.getPassword(), 
                config.getString(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_DATABASE_NAME.toString()), config);
    }

    /**
     * Function to get the database name from the SourceRecord.
     * <p>
     * If the database name is not present in the SourceRecord, then the
     * database name is set to "system". Also, if a database is overridden
     * in the configuration, then the database name is set to the overridden
     * database name.
     * </p>
     *
     * @param sr The source record.
     * @return The database name.
     */
    private String getDatabaseName(SourceRecord sr) {
        String dbName = "system";
        if (sr != null && sr.key() instanceof Struct) {
            Struct keyStruct = (Struct) sr.key();
            String recordDbName = null;
            // Try "databaseName" first (MySQL DDL key struct)
            if (keyStruct.schema().field("databaseName") != null) {
                recordDbName = (String) keyStruct.get("databaseName");
            }
            // Fall back to "db" (PostgreSQL key struct)
            if ((recordDbName == null || recordDbName.isEmpty()) && keyStruct.schema().field("db") != null) {
                recordDbName = (String) keyStruct.get("db");
            }
            if (recordDbName != null && !recordDbName.isEmpty()) {
                dbName = recordDbName;
            }
        }
        // Apply database prefix if configured (before suffix)
        dbName = Utils.applyDatabasePrefix(dbName, pgConfig.getCommonDatabasePrefix());
        // Apply database schema suffix if configured
        if (pgConfig.isDatabaseSchemaSuffix() && pgConfig.getCommonSchemaTemplate() != null
                && !pgConfig.getCommonSchemaTemplate().isEmpty()) {
            String topic = sr != null ? sr.topic() : null;
            String schema = Utils.extractSchemaFromTopic(topic);
            dbName = Utils.applyDatabaseSchemaSuffix(dbName, pgConfig.getCommonSchemaTemplate(), schema);
        }
        return dbName;
    }

    /**
     * Function to get the table name from the SourceRecord.
     *
     * @param sr The source record.
     * @return The table name, or null if not found.
     */
    private String getTableName(SourceRecord sr) {
        if (sr != null && sr.key() instanceof Struct) {
            try {
                String tableName = (String) ((Struct) sr.key()).get("tableName");
                if (tableName != null && !tableName.isEmpty()) {
                    return Utils.getTableNameForSchemaPrefix(
                            tableName, sr.topic(), pgConfig.isSchemaPrefixEnabled(), pgConfig.getCommonSchemaTemplate());
                }
            } catch (Exception e) {
                // tableName field may not exist in the struct
                log.debug("tableName field not found in source record key");
            }
        }
        return null;
    }

    /**
     * Extracts the table name from a Debezium DML topic.
     *
     * <p>For PostgreSQL, the topic format is:
     * {@code {topic.prefix}.{schema}.{table}}
     * The table name is the last dot-separated segment.
     *
     * @param topic Kafka topic string from a {@link SourceRecord}
     * @return the table name, or {@code null} if the topic is null/empty
     */
    private static String extractTableNameFromTopic(String topic) {
        return extractTableNameFromTopic(topic, false);
    }

    /**
     * Extracts the table name from a Debezium DML topic.
     *
     * <p>When {@code schemaPrefix} is true, returns {@code __<schema>__<table>}
     * using the second-to-last and last dot-separated segments.
     *
     * @param topic        Kafka topic string from a {@link SourceRecord}
     * @param schemaPrefix when true, prepend the schema segment
     * @return the table name, or {@code null} if the topic is null/empty
     */
    private static String extractTableNameFromTopic(String topic,
                                                     boolean schemaPrefix) {
        return extractTableNameFromTopic(topic, schemaPrefix, null);
    }

    /**
     * Extracts the table name from a Debezium DML topic with template support.
     *
     * <p>When {@code schemaPrefix} is true and {@code schemaTemplate} is
     * non-empty, the template is resolved and prepended.  Otherwise falls
     * back to the hardcoded {@code __<schema>__<table>} format.
     *
     * @param topic          Kafka topic string from a {@link SourceRecord}
     * @param schemaPrefix   when true, prepend the schema segment
     * @param schemaTemplate the shared template ({@code clickhouse.common.schema.template})
     * @return the table name, or {@code null} if the topic is null/empty
     */
    private static String extractTableNameFromTopic(String topic,
                                                     boolean schemaPrefix,
                                                     String schemaTemplate) {
        if (topic == null || topic.isEmpty()) {
            return null;
        }
        if (schemaPrefix) {
            // Delegate to the shared utility that handles schema prefix extraction
            return Utils.getTableNameFromTopic(topic, true, schemaTemplate);
        }
        int lastDot = topic.lastIndexOf('.');
        if (lastDot < 0 || lastDot == topic.length() - 1) {
            return topic; // no dot → the whole topic is treated as the table name
        }
        return topic.substring(lastDot + 1);
    }

    /**
     * Extracts the ClickHouse target database name from a DML {@link SourceRecord}.
     *
     * <p>The database name is read from the {@code source} struct embedded in the
     * record value.  For PostgreSQL the relevant field is {@code db}.
     * Falls back to the existing {@link #getDatabaseName(SourceRecord)} logic
     * (which reads from the key struct – used for DDL records).
     *
     * @param sr the DML source record
     * @return the database name, or {@code null} if it cannot be determined
     */
    private String extractDatabaseNameFromRecord(SourceRecord sr) {
        return extractDatabaseNameFromRecord(sr, null);
    }

    private String extractDatabaseNameFromRecord(SourceRecord sr, ClickHouseSinkConnectorConfig config) {
        String dbName = null;
        // Try to read from the value's 'source' struct (standard Debezium envelope).
        try {
            if (sr.value() instanceof Struct) {
                Struct valueStruct = (Struct) sr.value();
                Object sourceObj = valueStruct.get("source");
                if (sourceObj instanceof Struct) {
                    Struct sourceStruct = (Struct) sourceObj;
                    // PostgreSQL uses "db" field; MySQL uses "db" as well.
                    try {
                        String db = (String) sourceStruct.get("db");
                        if (db != null && !db.isEmpty()) {
                            dbName = db;
                        }
                    } catch (Exception e) {
                        log.trace("'db' field not present in source struct: {}", e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Could not extract database name from source struct: {}", e.getMessage());
        }
        // Fall back to key-based extraction (used by DDL path).
        if (dbName == null) {
            String fallback = getDatabaseName(sr);
            dbName = "system".equals(fallback) ? null : fallback;
        }
        String rawDbName = dbName;
        // Apply database prefix if configured (before suffix)
        if (dbName != null && pgConfig != null) {
            dbName = Utils.applyDatabasePrefix(dbName, pgConfig.getCommonDatabasePrefix());
        }
        // Apply database schema suffix if configured
        if (dbName != null && pgConfig != null && pgConfig.isDatabaseSchemaSuffix()
                && pgConfig.getCommonSchemaTemplate() != null
                && !pgConfig.getCommonSchemaTemplate().isEmpty()) {
            String topic = sr != null ? sr.topic() : null;
            String schema = Utils.extractSchemaFromTopic(topic);
            dbName = Utils.applyDatabaseSchemaSuffix(dbName, pgConfig.getCommonSchemaTemplate(), schema);
        }
        // Apply database override map if configured
        if (config != null && dbName != null) {
            String overrideMapConfig = config.getString(
                    ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATABASE_OVERRIDE_MAP.toString());
            if (overrideMapConfig != null && !overrideMapConfig.isEmpty()) {
                try {
                    Map<String, String> databaseOverrideMap =
                            Utils.parseSourceToDestinationDatabaseMap(overrideMapConfig);
                    if (databaseOverrideMap.containsKey(dbName)) {
                        dbName = databaseOverrideMap.get(dbName);
                    } else if (rawDbName != null && databaseOverrideMap.containsKey(rawDbName)) {
                        dbName = databaseOverrideMap.get(rawDbName);
                    }
                } catch (Exception e) {
                    log.error("Error parsing database override map in extractDatabaseNameFromRecord: {}", e.getMessage());
                }
            }
        }
        return dbName;
    }

    /**
     * Tracks per-statement execution and schema-visibility progress across {@code ddl.retry}
     * attempts so a visibility timeout or a failure on a later statement never re-executes a
     * statement ClickHouse has already applied.
     */
    static final class DdlExecutionProgress {
        int executedStatements;
        int visibleStatements;
    }

    /**
     * Executes the given DDL query by splitting it into individual queries
     * and executing each one.
     *
     * @param clickHouseQuery The DDL query string.
     * @param writer          The {@link BaseDbWriter} used to execute the query.
     * @param defaultDatabase The database an unqualified {@code ALTER TABLE tbl} refers to.
     * @param progress        Per-statement execution and visibility cursor shared across retries.
     * @throws SQLException If a database access error occurs.
     * @throws DDLSchemaChangeWaiter.SchemaVisibilityTimeoutException when an executed ALTER's column
     *         change does not become visible in time: the DDL is failed rather than letting rows be
     *         written against a stale schema.
     */
    private void executeDDL(String clickHouseQuery, BaseDbWriter writer, ClickHouseSinkConnectorConfig config,
                            String defaultDatabase, DdlExecutionProgress progress) throws SQLException {
        DBMetadata dbMetadata = new DBMetadata(config);
        long schemaChangeTimeoutMs = config.getLong(
                ClickHouseSinkConnectorConfigVariables.DDL_SCHEMA_CHANGE_TIMEOUT_MS.toString());
        long schemaChangePollIntervalMs = config.getLong(
                ClickHouseSinkConnectorConfigVariables.DDL_SCHEMA_CHANGE_POLL_INTERVAL_MS.toString());
        DDLSchemaChangeWaiter schemaWaiter = new DDLSchemaChangeWaiter(schemaChangeTimeoutMs, schemaChangePollIntervalMs);
        List<String> statements = splitStatements(clickHouseQuery.replaceAll(",$", ""));
        for (int i = progress.visibleStatements; i < statements.size(); i++) {
            String query = statements.get(i);
            if (i >= progress.executedStatements) {
                log.info("ClickHouse DDL: " + query);
                // STRICT form on purpose: `progress.executedStatements` below records that the
                // statement RAN, and a statement recorded as run is never re-executed. The lenient
                // `executeSystemQuery` spends its retry budget on a retryable error (busy server, read
                // timeout, lost connection, 159 on an ON CLUSTER statement) and then RETURNS NORMALLY
                // (spec 08.01 FM-08.01-6), which would advance the cursor past a statement ClickHouse
                // never applied: the `ddl.retry` loop skips it (`if (!ddlExecuted)`) and ack's the
                // offset. `executeSystemQueryOrThrow` reports the failure so the loop retries the SAME
                // statement, and a non-retryable code is thrown at once (the loop already handles it).
                ensureCreatedTableDatabase(dbMetadata, writer.getConnection(), query, defaultDatabase, config);
                dbMetadata.executeSystemQueryOrThrow(writer.getConnection(), query);
                progress.executedStatements = i + 1;
            } else {
                log.info("ClickHouse DDL already executed; re-checking schema visibility: " + query);
            }
            // Wait for schema change to become visible in system.columns
            // before cache invalidation proceeds. Without this, the batch
            // insert thread may rebuild its column metadata cache before
            // the ALTER TABLE has propagated, silently dropping values
            // for newly added columns. See GitHub issue #1222. A change that
            // never becomes visible throws: carrying on would write rows
            // against the stale schema.
            schemaWaiter.awaitSchemaVisibility(writer.getConnection(), query, defaultDatabase);
            progress.visibleStatements = i + 1;
        }
    }

    /**
     * Ensures the destination database of a translated {@code CREATE TABLE}
     * exists before the statement runs.
     *
     * <p><b>Why.</b> The translator qualifies the table with its destination
     * database ({@code CREATE TABLE IF NOT EXISTS `ra2`.cross_t ...}), and
     * ClickHouse answers a database it does not have with {@code Code: 81
     * UNKNOWN_DATABASE} -- which the error classifier treats as
     * NON-retryable. A source {@code CREATE TABLE} naming a database that has
     * not been created in ClickHouse yet therefore halted replication for
     * every table on the host. Nothing else on the DDL path creates it: the
     * ensure-once guard is in {@code ClickHouseBatchRunnable}, populated only
     * when a worker opens a connection for a database that has rows to write,
     * and a table with no records yet never gets one.</p>
     *
     * <p>The statement is {@code CREATE DATABASE IF NOT EXISTS} (through
     * {@code ClickHouseCreateDatabase}, {@code ON CLUSTER} when
     * {@code auto.create.tables.replicated} is set -- the same switch the
     * translator and the worker use), so a database that already exists is a
     * no-op. It is issued STRICTLY: a refused {@code CREATE DATABASE} must
     * fail the DDL, never be recorded as done and skipped by the
     * {@code ddl.retry} loop (spec 08.01 FM-08.01-6).</p>
     *
     * <p>Only a {@code CREATE TABLE} does this. An {@code ALTER} or
     * {@code DROP} against a missing target stays loud: auto-creating the
     * database would let a mis-scoped capture filter provision it and then fail
     * on the table, masking the configuration error that filter exists to
     * surface (spec 06.08 section 3.3 item 3), and a re-created database as a
     * side effect of a suppressed destructive statement would resurrect a
     * removed object.</p>
     *
     * @param dbMetadata      the metadata helper the statement is executed through
     * @param conn            the DDL connection (the process-wide writer's, on the
     *                        {@code system} database)
     * @param query           one translated statement of the DDL group
     * @param defaultDatabase the destination database an unqualified reference
     *                        resolves to; already carries the prefix, the schema
     *                        suffix, the override map and, in history mode, the
     *                        history database
     * @param config          the connector configuration
     * @throws SQLException when the database creation is refused; the DDL is
     *                      then not executed and the failure reaches the
     *                      {@code ddl.retry} loop
     */
    private void ensureCreatedTableDatabase(DBMetadata dbMetadata, Connection conn, String query,
                                            String defaultDatabase, ClickHouseSinkConnectorConfig config)
            throws SQLException {
        String database = DdlTableNames.createdTableDatabase(query, defaultDatabase);
        if (database == null || BaseDbWriter.SYSTEM_DB.equals(database)) {
            // Unqualified with no known session database, or the system
            // database: nothing to ensure and nothing ClickHouse will refuse.
            return;
        }
        boolean useOnCluster = config.getBoolean(
                ClickHouseSinkConnectorConfigVariables.AUTO_CREATE_TABLES_REPLICATED.toString());
        log.info("Ensuring destination database of the DDL exists: " + database);
        new ClickHouseCreateDatabase().createNewDatabaseStrict(conn, database, useOnCluster, config);
    }

    /**
     * Splits translated DDL into the statements to execute one by one. The
     * translator separates statements with a newline (an ALTER body and the
     * RENAME TABLE that follows it); a newline INSIDE a quoted string or a
     * quoted identifier -- a multi-line {@code COMMENT '...'}, a default value
     * -- is part of its statement and is kept. Quotes are single, double or
     * backtick; a backslash escapes the next character inside a quote, and a
     * doubled quote character is two quotes (it toggles twice).
     *
     * @param ddl the translated statements; may be empty
     * @return the non-blank statements, in order
     */
    static List<String> splitStatements(String ddl) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < ddl.length(); i++) {
            char c = ddl.charAt(i);
            if (quote != 0) {
                current.append(c);
                if (c == '\\' && i + 1 < ddl.length()) {
                    current.append(ddl.charAt(++i));
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"' || c == '`') {
                quote = c;
                current.append(c);
            } else if (c == '\n') {
                addStatement(statements, current);
            } else {
                current.append(c);
            }
        }
        addStatement(statements, current);
        return statements;
    }

    private static void addStatement(List<String> statements, StringBuilder current) {
        if (current.toString().trim().length() > 0) {
            statements.add(current.toString());
        }
        current.setLength(0);
    }

    /**
     * Applies the bulk closes a history-mode {@code TRUNCATE-TABLE} / {@code DROP
     * TABLE} translated to (Spec 12.03 section 3.4) with
     * {@link ReplicationHistoryHandler#executeHistoryBulkClose}, one per named
     * table. Every row of the event carries the ONE version of the DDL record
     * (Spec 12.03 section 3.5) and is closed at its source time; the statement
     * timezone is the one the record path uses for the same SCD2 table (Spec
     * 12.03 section 3.6).
     *
     * <p>A table that does not exist in ClickHouse has nothing to close and is
     * skipped -- Debezium's snapshot replays {@code DROP-TABLE IF EXISTS} for
     * every captured table before its {@code CREATE TABLE}, and a bulk close
     * of a missing table would otherwise halt the pipeline on the first
     * snapshot. Anything else that cannot be established -- the event time,
     * the version, the table's columns -- is refused loudly rather than
     * guessed: a bulk close at a wrong instant or version silently corrupts
     * every version of the table.</p>
     *
     * <p>Nothing here truncates or drops: the statements only INSERT.</p>
     *
     * @param historyBulkCloses the requests of the statement, one per table
     * @param chStruct          the DDL record (source time, version coordinates)
     * @param config            the connector configuration
     * @param configuredServerTimeZone {@code clickhouse.datetime.timezone}; empty when unset
     * @param ddl               the source statement, for diagnostics
     * @throws Exception when the event time or version cannot be derived, the
     *                   table's columns cannot be read, or ClickHouse refuses a statement
     */
    private void executeHistoryBulkCloses(List<MySqlDDLParserListenerImpl.HistoryBulkClose> historyBulkCloses,
                                          ClickHouseStruct chStruct, ClickHouseSinkConnectorConfig config,
                                          String configuredServerTimeZone, String ddl) throws Exception {
        // Event time in epoch seconds: the record's ts_sec (source offset) when
        // present, else source.ts_ms -- the same instant the audit row stores.
        long tsSec = chStruct.getTsSec() > 0 ? chStruct.getTsSec() : chStruct.getTs_ms() / 1000;
        if (tsSec <= 0) {
            throw new IllegalStateException(String.format(
                    "History bulk close for [%s] refused: the DDL record carries no source time "
                            + "(ts_sec=%d, ts_ms=%d), so the open rows cannot be closed at the event "
                            + "instant (Spec 12.03 section 3.4)", ddl, chStruct.getTsSec(), chStruct.getTs_ms()));
        }
        // The event's version, derived lazily the way ReplicationHistoryHandler
        // .resolveVersion and the INSERT path derive it -- same snowflake.id
        // flag -- and refused when underivable (Spec 12.03 section 3.5, Spec
        // 02.05 section 3.2): bound as -1 it would win every merge forever.
        if (chStruct.getVersion() == -1) {
            chStruct.calculateVersion(config.getBoolean(ClickHouseSinkConnectorConfigVariables.SNOWFLAKE_ID.toString()));
        }
        if (chStruct.getVersion() <= 0) {
            throw new IllegalStateException(String.format(
                    "History bulk close for [%s] refused: version %d is not a derivable event version "
                            + "(Spec 02.05 section 3.2)", ddl, chStruct.getVersion()));
        }
        // The history version domain (Spec 12.03 section 3.5.1): the bulk-close rows
        // and markers must outrank the open rows whichever release wrote them.
        long version = ReplicationHistoryHandler.historyVersion(chStruct);
        ZoneId serverTimeZone = resolveHistoryServerTimeZone(config, configuredServerTimeZone);

        DBMetadata dbMetadata = new DBMetadata(config);
        ReplicationHistoryHandler historyHandler = new ReplicationHistoryHandler(config, serverTimeZone, dbMetadata);
        Connection conn = writer.getConnection();
        for (MySqlDDLParserListenerImpl.HistoryBulkClose request : historyBulkCloses) {
            // Existence first (throws on a failed read, empty when absent), so
            // an empty column map below is a failure, never "no table".
            if (dbMetadata.getTableEngineUsingSystemTables(conn, request.database(), request.table()).getLeft() == null) {
                log.info("History bulk close ({}) skipped for `{}`.`{}`: the table does not exist in ClickHouse, "
                                + "so there are no open rows to close. DDL: {}",
                        request.op(), request.database(), request.table(), ddl);
                continue;
            }
            Map<String, String> columns = dbMetadata.getColumnsDataTypesForTable(conn, request.table(), request.database());
            if (columns.isEmpty()) {
                throw new IllegalStateException(String.format(
                        "History bulk close (%s) for `%s`.`%s` refused: the table's columns could not be read, "
                                + "so whether it carries `%s` is unknown (Spec 12.03 section 3.4). DDL: %s",
                        request.op(), request.database(), request.table(), IS_DELETED_COLUMN, ddl));
            }
            log.info("Applying history bulk close ({}) to `{}`.`{}` at ts_sec={} version={} in place of the "
                            + "source statement (Spec 12.03 section 3.4). DDL: {}",
                    request.op(), request.database(), request.table(), tsSec, version, ddl);
            // getInsertQueryForBulkClose quotes `database`.`table` itself from
            // the dotted form, exactly as the op=t record path passes it.
            historyHandler.executeHistoryBulkClose(conn, request.database() + "." + request.table(),
                    columns.containsKey(IS_DELETED_COLUMN), tsSec, version, request.op());
        }
    }

    /**
     * The timezone the history statements render their {@code DateTime}
     * literals in: {@code clickhouse.datetime.timezone}, which is mandatory
     * (Spec 07.03 section 3.1.2). The record path resolves the same
     * key ({@code ClickHouseBatchRunnable.getServerTimeZone}), so both paths write
     * one SCD2 table with one statement timezone (Spec 12.03 section 3.6).
     * An unset value is refused at construction, never defaulted.
     */
    private ZoneId resolveHistoryServerTimeZone(ClickHouseSinkConnectorConfig config, String configuredServerTimeZone) {
        return TimeZoneResolver.clickHouseZone(configuredServerTimeZone);
    }


    /**
     * Handles one batch of change events delivered by the Debezium engine.
     * <p>
     * Extracted from the {@code ChangeConsumer} passed to
     * {@link #setupDebeziumEventCapture} so the batch semantics -- in
     * particular which records get their offset acknowledged -- can be
     * exercised without standing up an engine. The consumer is now a single
     * delegation to this method.
     * </p>
     *
     * @param list                        The batch of change events.
     * @param recordCommitter             The record committer for offset management.
     * @param props                       The connector properties.
     * @param debeziumRecordParserService The service to parse change events.
     * @param config                      The connector configuration.
     * @throws InterruptedException if acknowledging the offset is interrupted.
     */
    @VisibleForTesting
    void handleChangeEventBatch(List<ChangeEvent<SourceRecord, SourceRecord>> list,
                                DebeziumEngine.RecordCommitter<ChangeEvent<SourceRecord, SourceRecord>> recordCommitter,
                                Properties props,
                                DebeziumRecordParserService debeziumRecordParserService,
                                ClickHouseSinkConnectorConfig config)
            throws InterruptedException {

        // A dead worker must stop the engine, not stall it (spec 03.01
        // section 3.3). Checked before anything else, including the empty-batch
        // return, so the failure surfaces on the very next source batch.
        failIfWorkerDied();

        if (list.isEmpty()) {
            return;
        }


        // The newest record in this batch that produced no row, and is not a
        // DDL (the DDL path acknowledges itself). Heartbeats and
        // transaction-boundary events land here. See
        // commitControlRecordOffset for why the newest one is enough.
        ChangeEvent<SourceRecord, SourceRecord> lastControlRecord = null;
        // Whether any row from this batch was handed to the writers. Rows
        // handed off are acknowledged by the writer once they are in
        // ClickHouse, and until then no control-record offset may be
        // committed past them.
        boolean handedOffRows = false;

        List<ClickHouseStruct> batch = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            ChangeEvent<SourceRecord, SourceRecord> record = list.get(i);
            boolean lastRecordInBatch = false;
            if (i == list.size() - 1) {
                lastRecordInBatch = true;
            }
            boolean ddlRecord = isDDLRecord(record);

            // A value that is neither a Struct nor null is not a row and not a
            // control record: nothing downstream can represent it, so it is
            // terminal here, before the version sequence is touched (spec
            // 01.06 section 3.1).
            rejectUnrepresentableValue(record);

            // Only rows and DDL enter the version sequence. A control record
            // (heartbeat, transaction metadata) produces no row and needs no
            // version; its only timestamp is the envelope ts_ms - the connector's
            // wall clock - and running it through the sequence pinned the floor
            // to that clock, which on a lagging source pushed every later row's
            // version into the connector's second and made the restart window
            // lag-sized (spec 02.02 section 3.2).
            VersionSequencer.VersionAssignment assignment = null;
            if (ddlRecord || !isControlRecord(record.value())) {
                // Anchor the version to the SOURCE commit timestamp (source.ts_ms),
                // not the envelope/processing timestamp. The source timestamp is
                // identical on every Debezium re-delivery, so a re-delivered DELETE
                // keeps its original (lower) _version and can no longer out-rank a
                // later re-INSERT (issue #1346). The emitted formula is unchanged
                // from 2.8.0 (ts_ms * 1_000_000 + counter), so values stay in the
                // same numeric domain: upgrades AND downgrades remain safe.
                long recordTs = ClickHouseStruct.getSourceTsFromChangeEvent(record);

                // The intra-second counter is keyed on the source commit clock and its
                // anchor is global (survives batch boundaries and binlog rotations)
                // and never moves backward. The log position decides whether this
                // record is a FIRST delivery - which must rank above everything
                // already versioned, however old its statement timestamp is - or a
                // redelivery, which keeps its #1346 redelivery-stable version. See
                // VersionSequencer.nextVersionAssignment. The clamped effectiveTs travels with the
                // record so the GTID version is floored the same way.
                assignment = VersionSequencer.nextVersionAssignment(recordTs,
                        ClickHouseStruct.getSourcePositionFromChangeEvent(record));
                if (!ddlRecord) {
                    // Make the durable horizon cover this version BEFORE the row
                    // can reach the writers: the next start seeds its floor from
                    // that horizon, so no row may be in ClickHouse above it.
                    coverAssignedVersion(assignment.sequenceNumber);
                    // A row is past the resume point by construction -- Debezium
                    // never delivers the rows it skips -- so the first one after a
                    // resume ends the replay and reports its summary (spec 01.07
                    // section 3.5). Rows only: Debezium dispatches a heartbeat
                    // after every binlog event, skipped ones included, so the
                    // control records above prove nothing about the replay.
                    ResumeReplayLogSummary.rowDelivered();
                }
            }

            // A DDL inside this loop is applied to ClickHouse synchronously,
            // while the rows read before it in the same Debezium batch are
            // still sitting in the local `batch` list -- they are not handed
            // to the consumers until after the loop finishes. Those rows were
            // captured against the PRE-DDL schema but would reach ClickHouse
            // strictly AFTER the schema change, which inverts their order with
            // respect to the source. The inversion is guaranteed by control
            // flow, not a thread race, so it reproduces on every such batch.
            //
            // Hand the pending rows over BEFORE the DDL is applied, so the
            // schema change lands at its true position in the stream.
            if (ddlRecord && batch.size() > 0) {
                // Every handed-off batch MUST carry a terminal marker so the
                // writer path calls markBatchFinished() and flushes this batch's
                // offset. The Debezium-list index cannot supply it here (the DDL,
                // not a row, is the current record), so flag the last row of this
                // sub-batch explicitly. See markTerminalRecord (#1379 offset
                // progress).
                markTerminalRecord(batch);
                appendToRecords(new ArrayList<>(batch), config);
                batch.clear();
                handedOffRows = true;
            }

            ClickHouseStruct chStruct = processEveryChangeRecord(props, record,
                    debeziumRecordParserService, config, recordCommitter, lastRecordInBatch, assignment);
            if (chStruct != null) {
                batch.add(chStruct);
            } else if (!ddlRecord) {
                // Only a record that carries no row BY CONTRACT (heartbeat,
                // transaction marker, tombstone) may have its offset committed
                // as a control record. A row record that produced no struct is
                // a dropped row; committing its offset would move the durable
                // position past data that is not in ClickHouse (spec 01.06
                // section 3.1). processEveryChangeRecord already raises this
                // case; the guard here is the second line, so no future path
                // through that method can turn a lost row into a heartbeat.
                if (!isControlRecord(record.value())) {
                    throw new RecordReplicationException(String.format(
                            "Row record produced no ClickHouse row and is not a control record; "
                                    + "refusing to acknowledge its offset. Record(%s)", record));
                }
                lastControlRecord = record;
            }
        }
        // Add sequence number.
        //VersionSequencer.addVersion(batch);

        if (batch.size() > 0) {
            // Guarantee a terminal marker on the handed-off batch even when the
            // Debezium batch ended with a control record (heartbeat / tx
            // boundary): otherwise no row carries isLastRecordInBatch, the writer
            // never calls markBatchFinished(), and this batch's offset would only
            // be committed later by a heartbeat. See markTerminalRecord (#1379).
            markTerminalRecord(batch);
            appendToRecords(batch, config);
            handedOffRows = true;
        }

        commitControlRecordOffset(lastControlRecord, recordCommitter, handedOffRows);
    }

    /**
     * Stops the engine loudly if any worker's scheduled task has terminated.
     * <p>
     * {@code ScheduledThreadPoolExecutor} cancels a periodic task whose run
     * throws; the task's future completes exceptionally and nothing else
     * happens. The worker's batch stays outstanding (correct: no offset may
     * pass it) but the process stays alive with one queue filling until the
     * source reader blocks in {@code put} -- a silent stall. Re-raising the
     * worker's cause from the Debezium thread leaves the {@code ChangeConsumer},
     * so the engine stops through its completion callback with the worker's
     * stack trace in the log; a restart resumes from the last committed offset.
     * </p>
     *
     * @throws RuntimeException carrying the dead worker's cause.
     */
    @VisibleForTesting
    void failIfWorkerDied() {
        for (int i = 0; i < this.workerFutures.size(); i++) {
            java.util.concurrent.ScheduledFuture<?> future = this.workerFutures.get(i);
            if (future == null || !future.isDone()) {
                continue;
            }
            Throwable cause = null;
            try {
                future.get();
            } catch (java.util.concurrent.ExecutionException e) {
                cause = e.getCause() != null ? e.getCause() : e;
            } catch (java.util.concurrent.CancellationException e) {
                cause = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cause = e;
            }
            String message = String.format("Sink worker %d of %d is dead: its scheduled task "
                    + "has terminated%s. Batches queued for it can never be written, offsets can "
                    + "never advance past them, and its queue would fill until the source reader "
                    + "blocks. Stopping the engine so the failure is visible; a restart resumes "
                    + "from the last committed offset.", i, this.workerFutures.size(),
                    cause == null ? " normally (a worker task must run for the life of the engine)"
                            : "");
            log.error(message, cause);
            throw new RuntimeException(message, cause);
        }
    }

    /**
     * Whether any sink worker's scheduled task has terminated (spec 03.01
     * section 3.3) -- the condition under which {@link #failIfWorkerDied}
     * would throw. Read by the completion callback before it recreates the
     * engine: the retry keeps this instance's pool, so a dead worker makes
     * the recreated engine stop on its first batch, and the failure is
     * terminal instead (spec 10.04 section 3.5 rule 6). Only inspects
     * {@code isDone()}; the cause is left for {@code failIfWorkerDied} to
     * report.
     *
     * @return true when at least one worker future is done; false when the
     *         pool is whole or there is no pool (single-threaded mode).
     */
    @VisibleForTesting
    boolean hasDeadWorker() {
        for (java.util.concurrent.ScheduledFuture<?> future : this.workerFutures) {
            if (future != null && future.isDone()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Flags the last record of a batch about to be handed to the writers as the
     * batch terminal, so {@code DebeziumOffsetManagement.acknowledgeRecords} calls

     * {@code markBatchFinished()} and this handoff unit's offset is flushed once
     * its rows are written.
     * <p>
     * {@code handleChangeEventBatch} otherwise sets {@code lastRecordInBatch} from
     * the record's index in the Debezium batch. When that batch ends with a
     * control record (a heartbeat or transaction boundary, which produces no
     * {@link ClickHouseStruct}), or is split ahead of a DDL, the last HANDED-OFF
     * row is not the last Debezium record and carries {@code false}. The handoff
     * then has no terminal record, {@code markBatchFinished()} is never called for
     * it, and its offset commit is deferred to a later heartbeat -- delaying
     * (on an idle source, stranding) snapshot-completion progress (issue #1379).
     * Marking the last handed-off row here makes offset progress independent of
     * where control records fall in the Debezium batch.
     * </p>
     *
     * @param batch the non-empty batch about to be handed off.
     */
    static void markTerminalRecord(List<ClickHouseStruct> batch) {
        if (batch != null && !batch.isEmpty()) {
            batch.get(batch.size() - 1).setLastRecordInBatch(true);
        }
    }

    /**
     * Commits the offset carried by a record that produced no row, when it is
     * safe to do so.
     * <p><b>Why this exists (issue #1379, "Initial Snapshot never finishes").</b>
     * A Debezium batch carries more than row changes. Heartbeats and
     * transaction-boundary events have a Struct value and no {@code op}
     * field, so the parser returns null for them -- that null is contract,
     * not failure. Such a record was then dropped outright: never
     * {@code markProcessed}, never {@code markBatchFinished}. Only records
     * that became a row were ever acknowledged.</p>
     *
     * <p>That silently strands the end-of-snapshot state. Debezium marks the
     * snapshot complete AFTER the last snapshot row is emitted
     * ({@code preSnapshotCompletion} / {@code postSnapshotCompletion} in
     * {@code RelationalSnapshotChangeEventSource#createDataEvents}), so every
     * snapshot ROW still carries {@code snapshot=INITIAL,
     * snapshot_completed=false}. The completed state rides only on records
     * emitted after the snapshot -- and on an idle source those are
     * exclusively heartbeats. Dropping them left
     * {@code replica_source_info} pinned at
     * {@code snapshot=INITIAL, snapshot_completed=false} forever, which is
     * both halves of the report: the status view never shows the snapshot
     * finishing, and on restart
     * {@code InitialSnapshotter#shouldSnapshotData} reads
     * {@code snapshotInProgress=true} and re-runs the whole snapshot.</p>
     *
     * <p>Committing the newest such record is sufficient: the engine's
     * committer stages offsets into an {@code OffsetStorageWriter} keyed by
     * source partition, so the newest offset supersedes the older ones in the
     * same batch.</p>
     *
     * <p><b>Ordering safety.</b> A heartbeat carries the connector's CURRENT
     * position, which is at or after every row already read. Committing it
     * while any row is still unwritten would move the committed offset past
     * that row and lose it on a crash -- the failure mode of issue #1285.
     * The offset is therefore committed only when nothing is in flight: no
     * row from this batch was handed off, both handoff queues are empty, and
     * no batch is awaiting persistence. On a busy pipeline that check fails
     * and the behaviour is exactly as before -- no regression -- because a
     * busy pipeline commits its offsets through the rows themselves. It is
     * precisely the idle case, where no row is coming, that needed this.</p>
     *
     * <p><b>An abandoned unit withholds the commit too</b> (spec 09.01 section
     * 3.6, spec 09.04 FM-09.04-4). A {@code reset()} that abandoned units left
     * rows unwritten, so the FIFO's emptiness is not proof that this position
     * is safe: the latch stays armed until a unit assigned after the reset is
     * acknowledged. The latch is read HERE and nowhere else -- the drains and
     * {@code setup()} must keep treating an abandoned FIFO as empty, or the
     * recovery from the abandonment would be the thing that hangs.</p>
     *
     * @param controlRecord   The newest record that produced no row; may be null.
     * @param recordCommitter The record committer for offset management.
     * @param handedOffRows   True if any row from this batch was handed to the writers.
     * @return true if the offset was committed.
     * @throws InterruptedException if acknowledging the offset is interrupted.
     */
    @VisibleForTesting
    boolean commitControlRecordOffset(ChangeEvent<SourceRecord, SourceRecord> controlRecord,
                                      DebeziumEngine.RecordCommitter<ChangeEvent<SourceRecord, SourceRecord>> recordCommitter,
                                      boolean handedOffRows)
            throws InterruptedException {
        if (controlRecord == null || recordCommitter == null) {
            return false;
        }
        if (handedOffRows
                || DebeziumOffsetManagement.hasUnprovenAbandonment()
                || !isPipelineQuiescent()) {
            return false;
        }
        DebeziumOffsetManagement.acknowledgeRecords(recordCommitter, controlRecord, true);
        log.debug("Committed the offset of a record that produced no row; "
                + "nothing was in flight. Record({})", controlRecord);
        return true;
    }

    /**
     * Reports whether nothing the connector has read is still waiting to be
     * written to ClickHouse.
     * <p>
     * Covers all three handoff paths: the legacy queue, the hash-routing
     * queue, and the batches the consumers have picked up but not yet
     * acknowledged. In single-threaded mode the writer runs inline on the
     * Debezium thread, so both queues stay empty and nothing is registered
     * in flight -- the predicate is trivially true, which is correct,
     * because by then the rows are already written.
     * </p>
     *
     * <p><b>The abandonment latch is deliberately NOT a term here</b> (spec
     * 09.01 section 3.6). An abandoned unit leaves the FIFO without ever being
     * acknowledged, so an armed latch says "the current position is not proven
     * safe to claim" -- a rule about the CONTROL-RECORD COMMIT only
     * ({@link #commitControlRecordOffset}) -- not "rows are still on their way".
     * Folding it in here made every drain treat the abandonment as live work:
     * {@code drainBeforeStop()} burned its whole {@link #stopDrainTimeoutMs}
     * and {@link #awaitPipelineQuiescent()} -- hence {@code drainBeforeDDL()}
     * and the truncation barrier -- never returned while the writers were alive,
     * aborting DDL with "DDL drain". None of those consumers can release a
     * latch: only an acknowledged post-reset unit can, and that is a write.
     * </p>
     *
     * @return true if no record is awaiting persistence.
     */
    private boolean isPipelineQuiescent() {
        if (this.records != null && !this.records.isEmpty()) {
            return false;
        }
        if (this.routedQueues != null) {
            for (LinkedBlockingQueue<RoutedBatch> queue : this.routedQueues) {
                if (!queue.isEmpty()) {
                    return false;
                }
            }
        }
        return !DebeziumOffsetManagement.hasUnwrittenBatches();
    }

    /**
     * Names what {@link #isPipelineQuiescent()} is still waiting on, for the
     * DDL drain abort message: batches on the legacy queue, batches across the
     * routed queues, and whether handed-off batches are still unacknowledged.
     *
     * @return a human-readable summary of the pending handoff backlog.
     */
    private String describePendingHandoff() {
        int legacy = this.records == null ? 0 : this.records.size();
        int routed = 0;
        if (this.routedQueues != null) {
            for (LinkedBlockingQueue<RoutedBatch> queue : this.routedQueues) {
                routed += queue.size();
            }
        }
        return String.format(
                "%d legacy queue batch(es), %d routed queue batch(es), "
                        + "unacknowledged handed-off batches: %s",
                legacy, routed, DebeziumOffsetManagement.hasUnwrittenBatches() ? "yes" : "no");
    }

    /**
     * Processes every change event record as received from Debezium.
     * <p>
     * If the record contains a DDL field, the DDL is processed; otherwise,
     * the record is parsed into a {@link ClickHouseStruct}. Also updates replication
     * status metrics.
     * </p>
     *
     * @param props                       The connector properties.
     * @param record                      The change event record.
     * @param debeziumRecordParserService The service to parse change events.
     * @param config                      The connector configuration.
     * @param recordCommitter             The record committer for offset management.
     * @param lastRecordInBatch           True if this is the last record in the batch.
     * @param assignment                  The version assignment of the record (sequence
     *                                    number and clamped timestamp); null for a
     *                                    control record, which produces no row.
     * @return A {@link ClickHouseStruct} representing the processed record,
     *         or null if the record is invalid.
     */
    private ClickHouseStruct processEveryChangeRecord(Properties props,
                                                      ChangeEvent<SourceRecord, SourceRecord> record,
                                                      DebeziumRecordParserService debeziumRecordParserService,
                                                      ClickHouseSinkConnectorConfig config,
                                                      DebeziumEngine.RecordCommitter<ChangeEvent<SourceRecord, SourceRecord>> recordCommitter,
                                                      boolean lastRecordInBatch,
                                                      VersionSequencer.VersionAssignment assignment) {
        ClickHouseStruct chStruct = null;
        // Declared before the try so the catch-all below can tell a control
        // record from a row record when an unexpected failure arrives.
        SourceRecord sr = null;

        try {
            sr = record.value();
            rejectUnrepresentableValue(record);
            Struct struct = sr == null ? null : (Struct) sr.value();

            if (struct == null) {
                // A Debezium tombstone (key, null value; follows a DELETE when
                // tombstones.on.delete=true): no row by contract, a control
                // record for offset purposes. See isControlRecord.
                log.debug(String.format("Tombstone (null value) - no row to write; its offset is "
                        + "committed once the pipeline is quiescent. Record(%s)", record));
                return null;
            }
            if (struct.schema() == null) {
                log.error("SCHEMA EMPTY");
            }

            java.util.List<Field> schemaFields = struct.schema().fields();
            if (schemaFields == null) {
                return null;
            }
            Field matchingDDLField = schemaFields.stream()
                    .filter(f -> "DDL".equalsIgnoreCase(f.name()))
                    .findAny()
                    .orElse(null);
            if (matchingDDLField != null) {
                // Everything that classifies a DDL lives inside a guard that turns
                // any failure into DDLReplicationException: a statement that cannot
                // even be read or classified has to stop the pipeline just as loudly
                // as one that failed to apply, because the caller would otherwise
                // treat the DDL as handled and let the next committed position pass
                // it. The inner try/finally below still covers only the barrier and
                // the apply, so the pool is resumed exactly when it was paused.
                try {
                    // Struct.get is case-SENSITIVE: read the field by the name
                    // that matched, not a hard-coded spelling.
                    Object rawDdl = struct.get(matchingDDLField.name());
                    if (rawDdl != null && !(rawDdl instanceof String)) {
                        throw new DDLReplicationException(String.format(
                                "DDL field '%s' holds a %s, not a String: the schema-change "
                                        + "statement cannot be read, so it cannot be applied "
                                        + "or ignored; stopping the pipeline rather than "
                                        + "acknowledging its offset. Record(%s)",
                                matchingDDLField.name(), rawDdl.getClass().getName(), record),
                                null);
                    }
                    String DDL = (String) rawDdl;
                    log.debug("Source DB DDL: " + DDL);

                    if (DDL != null && !DDL.isEmpty()) {
                        // A DDL the connector will not apply takes no barrier (spec
                        // 06.01 section 3.5, spec 06.08 section 3.3). The drain below
                        // exists so that every row read BEFORE the DDL is written
                        // under the pre-DDL schema before that schema changes; a
                        // statement that is ignored changes nothing, so there is
                        // nothing for the barrier to protect. Deciding this FIRST
                        // matters: the ignore rules cost regexes and list lookups,
                        // the drain costs the whole queued backlog -- measured at
                        // 6 min 28 s for one CREATE OR REPLACE ... SQL SECURITY
                        // DEFINER VIEW that matched ignore.ddl.regex while 1,356
                        // batches were queued, long enough for the binlog client's
                        // keepalive to declare the source connection lost and
                        // reconnect (a re-delivery), all of it spent deciding to do
                        // nothing. The record's offset is still committed only once
                        // the pipeline is quiescent, like any record that produces
                        // no row (spec 09.04).
                        if (checkIfDDLNeedsToBeIgnored(DDL, props, sr, new AtomicBoolean(false))) {
                            // The rule that rejected the statement has already logged
                            // it once at INFO, naming the rule (spec 06.08 section
                            // 3.3). A second INFO copy here would repeat the whole
                            // statement -- a multi-KB view definition, several times
                            // an hour on a deployment whose application re-creates
                            // its views -- so this line is DEBUG.
                            log.debug("Ignored source DDL (no drain taken: nothing is applied): {} Snapshot: {}",
                                    DDL, isSnapshotDDL(sr));
                            return null;
                        }
                        log.info("***** DDL received, Flush all existing records");
                        // pause() stops NEW batches from starting; it does not drain
                        // what is already queued or already running. Records read
                        // under the pre-ALTER schema were therefore still being
                        // written AFTER the ALTER had been applied to ClickHouse.
                        //
                        // For an ALTER TABLE ... CHANGE COLUMN (rename) that is
                        // silent corruption: the buffered record still carries the
                        // OLD field name while the ClickHouse table now has the NEW
                        // column, so the writer finds no value for it and binds
                        // NULL over the real one. Row counts are unaffected, so
                        // count-based checksums report the table clean.
                        //
                        // Drain first, then apply the DDL.
                        //
                        // The resume MUST be in a finally: drainBeforeDDL() and
                        // performDDLOperation() can both throw (a drain that does
                        // not reach quiescence now aborts rather than applying the
                        // DDL over in-flight writes), and on that path the pool
                        // would stay paused forever -- replication stops dead with
                        // no error after the first one. Resuming unconditionally
                        // keeps a failed DDL a retryable event instead of a stall.
                        //
                        // A DDL failure must escape this method LOUDLY. The
                        // catch-all at the bottom of processEveryChangeRecord
                        // exists to stop one bad DML record from killing the
                        // stream; a DDL failure is the opposite case -- skipping
                        // the schema change but continuing the stream writes every
                        // later row against a schema that no longer matches MySQL,
                        // a silent count-clean divergence. So any failure here is
                        // wrapped in DDLReplicationException, which is re-thrown
                        // ahead of that catch-all (see below) and halts the engine:
                        // offsets are not committed past the unapplied DDL, and on
                        // restart Debezium re-delivers it from the last committed
                        // position -- the genuine retry the drain abort was always
                        // meant to enable.
                        //
                        // In single-threaded mode there is no worker pool: rows are
                        // persisted inline by singleThreadedWriter before this DDL
                        // record is ever handled, so there is nothing to drain and
                        // no executor to pause/resume. Guard both against the null
                        // executor -- dereferencing it here dropped the FIRST DDL in
                        // that mode with an NPE straight into the catch-all.
                        try {
                            drainBeforeDDL();

                            Map<String, Object> sourceObjStruct = new ClickHouseConverter().convertValue(sr);

                            ClickHouseStruct ddlStruct = new ClickHouseStruct();
                            ddlStruct.setAdditionalMetaData(sourceObjStruct);
                            if (assignment != null) {
                                ddlStruct.setSequenceNumber(assignment.sequenceNumber);
                                ddlStruct.setVersionTs(assignment.effectiveTs);
                            }
                            performDDLOperation(DDL, props, sr, config, recordCommitter, record, lastRecordInBatch, ddlStruct);
                        } catch (DDLReplicationException dre) {
                            // Already the loud, terminal type -- do not re-wrap.
                            throw dre;
                        } catch (Exception ddlEx) {
                            throw new DDLReplicationException(
                                    "DDL replication failed for [" + DDL + "]; stopping the pipeline "
                                            + "rather than advancing offsets past an unapplied schema "
                                            + "change and silently diverging from MySQL.", ddlEx);
                        } finally {
                            if (this.executor != null) {
                                this.executor.resume();
                            }
                        }
                    }
                } catch (DDLReplicationException ddlEx) {
                    // Already the loud, terminal type -- do not re-wrap.
                    throw ddlEx;
                } catch (Exception ddlEx) {
                    throw new DDLReplicationException(
                            "Failed to process DDL record: " + ddlEx.getMessage(), ddlEx);
                }
            } else {
                // Schema drift detection: check before writing to ClickHouse so that
                // any newly-added PostgreSQL columns are present in ClickHouse first.
                //
                // pgConfig is assigned in setup(); it is null on any path that
                // reaches record processing without it (notably MySQL-only unit
                // tests driving handleChangeEventBatch directly). Dereferencing
                // it unguarded threw an NPE BEFORE parse() was reached, which
                // re-broke the #1379 contract this branch is meant to preserve:
                // the record was dropped without being acknowledged. Schema
                // drift detection is PostgreSQL-only and optional, so its
                // absence must skip the check, never fail the record.
                if (pgConfig != null && pgConfig.getSchemaChangeDetector() != null) {
                    try {
                        String dmlTopic = sr.topic();
                        String dmlTable = Utils.getTableNameFromTopic(dmlTopic, pgConfig.isSchemaPrefixEnabled(), pgConfig.getCommonSchemaTemplate());
                        String dmlDatabase = extractDatabaseNameFromRecord(sr, config);
                        if (dmlTable != null && dmlDatabase != null) {
                            pgConfig.getSchemaChangeDetector().checkAndReconcile(sr, dmlTable, dmlDatabase);
                        }
                    } catch (Exception schemaEx) {
                        // A genuine schema-drift failure (the row's own schema could
                        // not be read, the ClickHouse schema fetch failed, or a
                        // reconciliation ADD COLUMN failed for a column the source
                        // has) means a source column may not exist in ClickHouse:
                        // writing this row now would store it without that column,
                        // a silent divergence. Halt the same way an unconvertible
                        // row does a few lines below (Spec 10.04 section 3.9,
                        // section 3.3), rather than logging and continuing.
                        throw new RecordReplicationException(String.format(
                                "PostgreSQL schema-drift check failed for a row record; stopping the "
                                        + "pipeline rather than writing it with a column possibly missing "
                                        + "from ClickHouse. Topic(%s)", sr.topic()), schemaEx);
                    }
                }
                // A parser that THROWS on a row record is terminal. The generic
                // catch-all below used to absorb it, return null, and the
                // caller then acknowledged the record's offset as if it were a
                // heartbeat: a lost row with the durable position moved past
                // it (spec 01.06 section 3.1, spec 10.04 section 3.3).
                try {
                    chStruct = debeziumRecordParserService.parse(record, recordCommitter, lastRecordInBatch);
                } catch (Exception parseEx) {
                    throw new RecordReplicationException(String.format(
                            "Record could not be converted to a ClickHouse row (parser threw); "
                                    + "stopping the pipeline rather than acknowledging its offset and "
                                    + "silently dropping it. Record(%s)", record), parseEx);
                }
                // NOTE: do NOT early-return on a null chStruct here. A null is
                // contract for a CONTROL record (heartbeat / transaction
                    // boundary), and the caller -- handleChangeEventBatch -- must
                    // still see this record so commitControlRecordOffset can
                    // acknowledge its offset. That acknowledgement is the whole of
                    // the #1379 fix (#1428): on an idle source the post-snapshot
                    // state rides exclusively on heartbeats, so returning early
                    // here strands snapshot_completed=false forever and
                    // re-snapshots on restart.
                    if (chStruct == null) {
                        if (isControlRecord(sr)) {
                        // A heartbeat or transaction-metadata record: it has no
                        // `op` field, so parse() returns null BY CONTRACT --
                        // there is no row to write. Its offset is still
                        // committed by commitControlRecordOffset once the
                        // pipeline is quiescent (#1379). Logging this at WARN
                        // produced one warning per heartbeat interval for the
                        // life of the process and buried the warnings that
                        // matter.
                        log.debug("Control record (heartbeat/transaction metadata) - no row to "
                                + "write; its offset is committed once the pipeline is quiescent. "
                                + "Record({})", record);
                    } else {
                        // A record that DOES carry an `op` field is a row. A null
                        // here means the row was not converted -- a missing
                        // before/after section, an unknown op, a converter gap.
                        // It must NOT be skipped: skipping it and letting the
                        // batch loop acknowledge its offset as a control record
                        // loses the row permanently (a restart never redelivers
                        // past a committed offset). Halt instead; the offset
                        // stays behind the record and a restart redelivers it.
                        throw new RecordReplicationException(String.format(
                                "Row record (op present) could not be converted to a ClickHouse "
                                        + "row; stopping the pipeline rather than acknowledging its "
                                        + "offset and silently dropping it. Topic(%s) Record(%s)",
                                sr.topic(), record));
                    }
                } else {
                    if (assignment == null) {
                        // Cannot happen by construction (a parsed row carries an
                        // `op`, so it is not a control record); if it ever does,
                        // version the row now rather than hand it off unordered.
                        // Kept out of the metrics try/catch below so the durable
                        // horizon is never swallowed.
                        log.error("Row record reached the writer path without a version "
                                + "assignment; assigning one now. Record({})", record);
                        assignment = VersionSequencer.nextVersionAssignment(
                                ClickHouseStruct.getSourceTsFromChangeEvent(record),
                                ClickHouseStruct.getSourcePositionFromChangeEvent(record));
                        coverAssignedVersion(assignment.sequenceNumber);
                    }
                    try {
                        chStruct.setSequenceNumber(assignment.sequenceNumber);
                        chStruct.setVersionTs(assignment.effectiveTs);
                        ReplicationStatusSingleton rss = ReplicationStatusSingleton.getInstance();
                        rss.setReplicationLag(chStruct.getReplicationLag());
                        rss.setLastRecordTimestamp(chStruct.getTs_ms());
                        rss.setBinLogFile(chStruct.getFile());
                        rss.setBinLogPosition(String.valueOf(chStruct.getPos()));
                        rss.setGtid(String.valueOf(chStruct.getGtid()));
                    } catch (Exception e) {
                        log.error("Error retrieving status metrics: Exception" + e.toString());
                    }
                }
            }
        } catch (RecordReplicationException rre) {
            // A row that could not be converted must NOT be swallowed and then
            // acknowledged as a heartbeat by the caller. Re-throw so it leaves
            // handleBatch and halts the engine with the offset still behind the
            // record. Kept ahead of the catch-all below, which would otherwise
            // absorb it (spec 10.04 section 3.3).
            throw rre;
        } catch (DDLReplicationException dre) {
            // A DDL that could not be applied must NOT be swallowed like a bad
            // DML record. Re-throw so it leaves handleBatch and halts the
            // engine; continuing here would advance offsets past an unapplied
            // schema change and silently diverge from MySQL. Kept ahead of the
            // catch-all below, which would otherwise absorb it.
            throw dre;
        } catch (Exception e) {
            if (chStruct != null || !isControlRecord(sr)) {
                // Never turn a row-processing failure into a silent skip or an
                // unversioned write: a non-null chStruct here was parsed and not
                // versioned (returning it would hand the writers an unordered
                // row), and a non-control record here is a row that produced
                // nothing, whose offset the caller would commit as if it were a
                // heartbeat. Both are terminal; the original failure is kept as
                // the cause. Only unexpected failures on control records (which
                // carry no row by contract) fall through to the log below.
                throw new RecordReplicationException(String.format(
                        "Unexpected exception processing record; refusing to skip or emit "
                                + "unversioned row. Record(%s)", record), e);
            }
            log.error("Exception processing record", e);
        }

        return chStruct;
    }

    /** Prefix of the topic Debezium emits heartbeat records on. */
    static final String HEARTBEAT_TOPIC_PREFIX = "__debezium-heartbeat";

    /**
     * Reports whether a record is a control record -- one that carries no row
     * by contract, so {@code parse()} returning null for it is expected: a
     * heartbeat (recognised by its topic) or any Struct-valued record whose
     * schema has no {@code op} field (heartbeat payloads carry only
     * {@code ts_ms}; transaction metadata carries {@code status}/{@code id}/
     * {@code event_count}).
     * <p>
     * A record with a NULL value is a Debezium tombstone (emitted after a
     * DELETE when {@code tombstones.on.delete=true}, the MySQL connector
     * default): it carries no row by contract and is a control record. A
     * non-null value that is not a Struct is NOT a control record: nothing can
     * represent it, so a null parse result for such a record is a dropped
     * record and is terminal ({@link RecordReplicationException}).
     * </p>
     *
     * <p>This classification decides whether a record that produced no
     * {@code ClickHouseStruct} may have its offset committed
     * ({@code commitControlRecordOffset}) or must halt the engine: a
     * {@code true} here is the ONLY way a no-row record becomes the batch's
     * {@code lastControlRecord} (spec 01.06 section 3.1).</p>
     *
     * @param sr the source record; may be null.
     * @return true if the record is a heartbeat, transaction-metadata record or
     *         tombstone.
     */
    @VisibleForTesting
    static boolean isControlRecord(SourceRecord sr) {
        if (sr == null) {
            return false;
        }
        String topic = sr.topic();
        if (topic != null && topic.startsWith(HEARTBEAT_TOPIC_PREFIX)) {
            return true;
        }
        Object value = sr.value();
        if (value == null) {
            return true;
        }
        if (!(value instanceof Struct)) {
            return false;
        }
        Struct struct = (Struct) value;
        return struct.schema() != null
                && struct.schema().field(SinkRecordColumns.OPERATION) == null;
    }

    /**
     * Refuses a record whose value is neither a Struct nor null.
     * <p>
     * Every record Debezium emits is either a Struct-valued envelope / control
     * record or a null-valued tombstone. Anything else cannot be turned into a
     * row, is not a control record, and previously died in a
     * {@code ClassCastException} whose message named nothing. It is terminal
     * (spec 01.06 section 3.1); the offset stays behind it.
     * </p>
     *
     * @param record the change event to check.
     * @throws RecordReplicationException if the value is non-null and not a Struct.
     */
    private static void rejectUnrepresentableValue(ChangeEvent<SourceRecord, SourceRecord> record) {
        SourceRecord sr = record == null ? null : record.value();
        Object value = sr == null ? null : sr.value();
        if (value != null && !(value instanceof Struct)) {
            throw new RecordReplicationException(String.format(
                    "Record value is a %s, not a Struct: it is neither a row nor a control record and "
                            + "cannot be replicated; stopping the pipeline rather than acknowledging "
                            + "its offset. Topic(%s) Record(%s)",
                    value.getClass().getName(), sr.topic(), record));
        }
    }

    /**
     * Sets the writer for testing purposes.
     *
     * @param writer The {@link BaseDbWriter} to be set.
     */
    @VisibleForTesting
    void setWriter(BaseDbWriter writer) {
        this.writer = writer;
    }

    /**
     * Reports whether a change event carries a DDL statement.
     * <p>
     * Uses the same test as the DDL branch of
     * {@link #processEveryChangeRecord}: a schema-change event has a
     * {@code DDL} field in its value schema holding a non-empty statement.
     * Side-effect free, so it is safe to call while iterating a batch.
     *
     * @param record The change event to inspect.
     * @return true if the record carries a non-empty DDL statement.
     */
    boolean isDDLRecord(ChangeEvent<SourceRecord, SourceRecord> record) {
        try {
            if (record == null || record.value() == null) {
                return false;
            }
            Object value = record.value().value();
            if (!(value instanceof Struct)) {
                return false;
            }
            Struct struct = (Struct) value;
            if (struct.schema() == null || struct.schema().fields() == null) {
                return false;
            }
            // Match the field name case-insensitively, as the DDL branch does,
            // but read it back by the name that actually matched: Struct.get is
            // case-SENSITIVE and throws if handed a different spelling.
            Field ddlField = struct.schema().fields().stream()
                    .filter(f -> "DDL".equalsIgnoreCase(f.name()))
                    .findAny()
                    .orElse(null);
            if (ddlField == null) {
                return false;
            }
            Object ddl = struct.get(ddlField.name());
            return ddl instanceof String && !((String) ddl).isEmpty();
        } catch (Exception e) {
            // Never let this check break the batch loop. Treating an
            // unreadable record as non-DDL preserves the previous behaviour.
            log.debug("Could not determine whether the record carries DDL", e);
            return false;
        }
    }

    /**
     * Determines whether the given SourceRecord represents a snapshot DDL.
     *
     * @param sr The source record.
     * @return true if the record is a snapshot DDL; false otherwise.
     */
    private boolean isSnapshotDDL(SourceRecord sr) {
        return sr != null && isSnapshotOffsetValue(
                sr.sourceOffset() == null ? null : sr.sourceOffset().get("snapshot"));
    }

    /**
     * Classifies the {@code snapshot} entry of a source offset. Debezium stores
     * it as a {@link Boolean} in some paths and as the snapshot-state name in
     * others; a blind {@code (String)} cast threw {@link ClassCastException}
     * for the Boolean form, which the record loop swallowed -- dropping the
     * DDL as if it were a control record.
     *
     * @param snapshot the raw offset value: {@code Boolean}, a state name
     *                 ({@code TRUE}, {@code INITIAL}, {@code LAST},
     *                 {@code BLOCKING}, {@code INITIAL_ONLY}; any case), or null
     * @return true for a snapshot-phase value; false for null, {@code false},
     *         {@code FALSE}, or any other value
     */
    static boolean isSnapshotOffsetValue(Object snapshot) {
        if (snapshot == null) {
            return false;
        }
        if (snapshot instanceof Boolean) {
            return (Boolean) snapshot;
        }
        switch (snapshot.toString().trim().toUpperCase(java.util.Locale.ROOT)) {
            case "TRUE":
            case "INITIAL":
            case "LAST":
            case "BLOCKING":
            case "INITIAL_ONLY":
                return true;
            default:
                return false;
        }
    }

    // DESTRUCTIVE: javadoc of a partition DROP or TRUNCATE that stays ignored; this code executes no SQL.
    /** A partition-level drop or truncation: the table and the partition as written. */
    static final Pattern PARTITION_DATA_OPERATION = Pattern.compile(
            "(?i)^\\s*ALTER\\s+TABLE\\s+(\\S+)\\s+(DROP|TRUNCATE)\\s+PARTITION\\s+([^\\s,;]+)");

    /**
     * Partition DROP and TRUNCATE are ignored by the bundled rules (spec 06.08 section 3.3): the source removes
     * the rows, and ClickHouse keeps them. That divergence is deliberate, so for a captured table it is logged at
     * WARN naming the table and the partition. A partition operation on an uncaptured table is silent, as every
     * other uncaptured DDL is.
     *
     * @return true when the statement is a partition DROP/TRUNCATE on a captured table and the WARN was logged
     */
    private boolean warnIfPartitionDataIgnored(String DDL, SourceRecord sr, Properties props) {
        Matcher m = PARTITION_DATA_OPERATION.matcher(DDL);
        if (!m.find()) {
            return false;
        }
        if (!anyAffectedTableCaptured(sr, DDL, props)) {
            return false;
        }
        log.warn("Ignoring {} PARTITION {} of table {}: the rows the source removed stay in ClickHouse (a deliberate, "
                + "operator-visible divergence; spec 06.08 section 3.3). DDL: {}", m.group(2), m.group(3), m.group(1), DDL);
        return true;
    }

    /**
     * Compiled ignore-rule regexes, by their source text: a rule is compiled once, not once per DDL
     * event. A rule that does not compile throws and is never cached.
     */
    private static final java.util.concurrent.ConcurrentMap<String, Pattern> COMPILED_IGNORE_RULES =
            new java.util.concurrent.ConcurrentHashMap<>();

    static Pattern compiledIgnoreRule(String regex) {
        return COMPILED_IGNORE_RULES.computeIfAbsent(regex, IgnoreDdlRegexPreflight::compile);
    }

    /** Whether the connector's source is MySQL, whose two-part table names are {@code database.table}. */
    static boolean isMySqlSource(Properties props) {
        String connectorClass = props == null ? null : props.getProperty("connector.class");
        return connectorClass != null && connectorClass.toLowerCase(java.util.Locale.ROOT).contains("mysql");
    }

    /**
     * Whether any table the DDL affects is inside the capture lists. Each table is matched in ITS database --
     * the qualifier of its {@code tableChanges} id or of its rename side -- and only a table with no qualifier
     * is matched in the record's own database: stripping every qualifier judged
     * {@code table.include.list=db2\.t} entries against the wrong database.
     */
    private boolean anyAffectedTableCaptured(SourceRecord sr, String ddl, Properties props) {
        String sourceDb = sourceDatabaseName(sr);
        List<DdlTableNames.QualifiedName> tables = DdlTableNames.affectedQualified(sr, ddl, isMySqlSource(props));
        return tables.isEmpty()
                ? DdlCaptureFilter.isCaptured(sourceDb, null, props)
                : tables.stream().anyMatch(t -> DdlCaptureFilter.isCaptured(t.databaseOr(sourceDb), t.table, props));
    }

    /**
     * Narrows a multi-table {@code RENAME TABLE a TO b, c TO d} to the pairs inside the capture lists. A pair is
     * kept when either side is captured (the table is renamed into or out of the replicated set); a pair with
     * neither side captured is dropped, so an excluded table is never renamed in ClickHouse.
     *
     * @return the statement to translate: {@code ddl} itself when it is not a multi-pair RENAME TABLE (or cannot
     *         be parsed as one) or every pair is captured; the statement of the kept pairs otherwise; null when
     *         no pair is captured
     */
    String retainCapturedRenamePairs(String ddl, SourceRecord sr, Properties props) {
        List<DdlTableNames.RenamePair> pairs = DdlTableNames.renamePairs(ddl);
        if (pairs == null || pairs.size() < 2) {
            return ddl;
        }
        String sourceDb = sourceDatabaseName(sr);
        boolean keepQualifiers = isMySqlSource(props);
        List<String> kept = new ArrayList<>();
        for (DdlTableNames.RenamePair pair : pairs) {
            String pairSourceDb = keepQualifiers ? pair.source.databaseOr(sourceDb) : sourceDb;
            String pairTargetDb = renameSideDatabase(pair.target, sourceDb, keepQualifiers);
            boolean sourceCaptured = DdlCaptureFilter.isCaptured(pairSourceDb, pair.source.table, props);
            // The include test is on the rename TARGET, never the source: a pair is pulled in
            // only when an include rule names the table the rename CREATES, so a target no
            // include rule names is not created in ClickHouse (spec 06.08 section 3.3).
            boolean captured = sourceCaptured
                    || (isRenameSideCaptured(pair.target, sourceDb, keepQualifiers, props)
                    && DdlCaptureFilter.isRenameTargetPulledIntoInclude(pairTargetDb, pair.target.table, props));
            if (captured) {
                kept.add(pair.text);
            } else {
                log.info("RENAME TABLE pair [{}] is outside the database/table include/exclude lists; it is not "
                        + "applied.", pair.text);
            }
        }
        if (kept.size() == pairs.size()) {
            return ddl;
        }
        return kept.isEmpty() ? null : "RENAME TABLE " + String.join(", ", kept);
    }

    private static boolean isRenameSideCaptured(DdlTableNames.QualifiedName side, String sourceDb,
                                                boolean keepQualifiers, Properties props) {
        return DdlCaptureFilter.isCaptured(renameSideDatabase(side, sourceDb, keepQualifiers),
                side.table, props);
    }

    /**
     * The database a rename side belongs to: its own qualifier for a source whose two-part names are
     * {@code database.table} (MySQL), else the record's database.
     *
     * @param side           the rename source or target.
     * @param sourceDb       the database of the DDL's record.
     * @param keepQualifiers whether the source's two-part names are {@code database.table}.
     * @return the database the side is matched in.
     */
    private static String renameSideDatabase(DdlTableNames.QualifiedName side, String sourceDb,
                                             boolean keepQualifiers) {
        return keepQualifiers ? side.databaseOr(sourceDb) : sourceDb;
    }

    public boolean checkDDLAgainstRegexPatterns(String DDL) {
        IgnoreDDLRegexLoader ignoreDDLRegexLoader = new IgnoreDDLRegexLoader();
        List<String> ignoreDDLRegexList = ignoreDDLRegexLoader.loadRegexPatterns();
        for (String regex : ignoreDDLRegexList) {
            Pattern p = compiledIgnoreRule(regex);
            Matcher m = p.matcher(DDL);
            if (m.find()) {
                return true;
            }
        }
        return false;
    }

    private boolean checkIfDDLNeedsToBeIgnored(String DDL, Properties props, SourceRecord sr, AtomicBoolean isDropOrTruncate) {
        String disableDDLProperty = props.getProperty(SinkConnectorLightWeightConfig.DISABLE_DDL);
        if (disableDDLProperty != null && disableDDLProperty.equalsIgnoreCase("true")) {
            log.debug("Ignoring DDL");
            return true;
        }

        boolean isSnapshotDDL = isSnapshotDDL(sr);

        String enableSnapshotDDLProperty = props.getProperty(SinkConnectorLightWeightConfig.ENABLE_SNAPSHOT_DDL);
        boolean enableSnapshotDDLPropertyFlag = false;
        if (enableSnapshotDDLProperty != null && enableSnapshotDDLProperty.equalsIgnoreCase("true")) {
            enableSnapshotDDLPropertyFlag = true;
        }

        // Also if the DDL matches the regex, then ignore it.
        String ignoreDDLRegexProperty = props.getProperty(SinkConnectorLightWeightConfig.IGNORE_DDL_REGEX);
        // The IGNORE_DDL_REGEX will be a list of regex separated by 2 pipes (||).
        // Example: ^ALTER TABLE .* ADD COLUMN .*||^ALTER TABLE .* DROP COLUMN .*||^ALTER TABLE .* MODIFY COLUMN .*
        // Separate the list. Each entry was validated at start (IgnoreDdlRegexPreflight.check); an entry that
        // still does not compile throws DDLReplicationException and halts the engine (spec 01.03 section 7).
        if (ignoreDDLRegexProperty != null && !ignoreDDLRegexProperty.isEmpty()) {
            String[] separatedIgnoreDDLRegexList = ignoreDDLRegexProperty.split(IgnoreDdlRegexPreflight.SEPARATOR_REGEX);
            for (String regex : separatedIgnoreDDLRegexList) {
                Pattern p = compiledIgnoreRule(regex);
                Matcher m = p.matcher(DDL);
                if (m.find()) {
                    lastIgnoredDDL = DDL;
                    log.info("Ignoring DDL: " + DDL + " as it matches the regex: " + regex);
                    return true;
                }
            }
        }

        // Check DDL against regex patterns from IgnoreDDLRegexLoader. Like every
        // other rule here, a match is logged once at INFO, naming the rule, and
        // recorded in lastIgnoredDDL (spec 06.08 section 3.3); the caller adds
        // nothing above DEBUG.
        if (checkDDLAgainstRegexPatterns(DDL)) {
            lastIgnoredDDL = DDL;
            if (!warnIfPartitionDataIgnored(DDL, sr, props)) {
                log.info("Ignoring DDL: " + DDL + " as it matches a bundled ignore pattern");
            }
            return true;
        }

        // A DDL for a table the connector does not capture is not replicated:
        // its rows never reach the sink, so neither may its schema (spec 06.08
        // section 3.3). Debezium only pre-filters these when
        // store.only.captured.tables.ddl=true.
        String sourceDb = sourceDatabaseName(sr);
        if (!anyAffectedTableCaptured(sr, DDL, props)) {
            lastIgnoredDDL = DDL;
            log.info("Ignoring DDL for {}.{}: outside database/table include/exclude lists, so the "
                    + "table is not replicated. DDL: {}", sourceDb,
                    DdlTableNames.affectedQualified(sr, DDL, isMySqlSource(props)), DDL);
            return true;
        }

        if (isSnapshotDDL == true && enableSnapshotDDLPropertyFlag == false) {
            // User wants to ignore snapshot
            return true;
        } else {
            return false;
        }
    }

    /** The text MySQL reports (error 1236) when the binlog a dump starts from has been purged. */
    static final String BINLOG_PURGED_TEXT = "Could not find first log file name in binary log index file";

    /** True when the failure or any cause reports a purged binlog. */
    static boolean isBinlogPurged(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (message != null && message.contains(BINLOG_PURGED_TEXT)) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /**
     * Logs the purged-binlog notice (spec 01.07 FM-01.07-5) for a failure that reports a purged binlog. The
     * file and position come from the stored offset in the ClickHouse offset store; when that read fails the
     * file is reported as unknown, with the reason. The retry decision is not changed here.
     */
    private void noteBinlogPurge(Throwable failure, Properties props) {
        if (!isBinlogPurged(failure)) {
            return;
        }
        String stored;
        try {
            stored = storedBinlogFile(readStoredOffsetJson(props));
        } catch (Exception e) {
            stored = "unknown (the stored offset could not be read: " + e + ")";
        }
        log.error("Binlog purged on the source: the stored offset names binlog file {}, and the source no longer "
                + "has it (MySQL error 1236: {}). Data from the stored position up to the source's current position "
                + "is lost and cannot be replayed from the binlog. A resync of every replicated table is required "
                + "(ch-mysql-resync, spec 11.04). The engine is retried, but a retry cannot succeed while the stored "
                + "offset points into the purged binlog.", stored, BINLOG_PURGED_TEXT);
    }

    /** The stored offset's binlog file and position, read from the ClickHouse offset store (spec 09.03). */
    private String readStoredOffsetJson(Properties props) throws SQLException {
        Connection ch = systemConnection();
        if (ch == null) {
            throw new SQLException("no ClickHouse connection to read the offset store");
        }
        return new DebeziumOffsetStorage().getDebeziumStorageStatusQuery(props, ch);
    }

    /** {@code 'mysql-bin.000123' at position 4567} from the stored offset's top-level file and pos keys. */
    private static String storedBinlogFile(String offsetJson) throws ParseException {
        if (offsetJson == null) {
            throw new IllegalStateException("no stored offset row");
        }
        JSONObject offset = (JSONObject) new JSONParser().parse(offsetJson);
        Object file = offset.get("file");
        if (file == null) {
            throw new IllegalStateException("the stored offset has no binlog file");
        }
        Object pos = offset.get("pos");
        return "'" + file + "'" + (pos == null ? "" : " at position " + pos);
    }

    /** A statement that starts with TRUNCATE. */
    private static final Pattern TRUNCATE_KEYWORD = Pattern.compile("^\\s*TRUNCATE\\b", Pattern.CASE_INSENSITIVE);

    // DESTRUCTIVE: nothing is destroyed; this helper only reads the table name out of a TRUNCATE statement text.
/** The table a table-level truncation statement names, optionally schema-qualified. */
    private static final Pattern TRUNCATE_TARGET = Pattern.compile(
            "^\\s*TRUNCATE\\s+(?:TABLE\\s+)?((?:`[^`]+`|[\\w$]+)(?:\\s*\\.\\s*(?:`[^`]+`|[\\w$]+))?)",
            Pattern.CASE_INSENSITIVE);

    /**
     * The ERROR for a TRUNCATE skipped under {@code disable.drop.truncate} (spec 06.08 section 3.3 item 5):
     * the table, the binlog position of the event, and the consequence. Nothing is executed here.
     */
    // DESTRUCTIVE: nothing is destroyed; this method reads the table name and logs an ERROR for a skipped TRUNCATE.
    private void logIgnoredTruncate(String ddl, SourceRecord sr) {
        String table = "unknown table";
        Matcher target = TRUNCATE_TARGET.matcher(ddl);
        if (target.find()) {
            String name = target.group(1);
            String database = getDatabaseName(sr);
            table = name.contains(".") || database == null ? name : database + "." + name;
        }
        String position = "not available in the event";
        Map<String, ?> offset = sr.sourceOffset();
        if (offset != null && offset.get("file") != null && offset.get("pos") != null) {
            position = offset.get("file") + ":" + offset.get("pos");
        }
        // DESTRUCTIVE: the message quotes the statement; nothing is executed against any database.
        log.error("Ignoring TRUNCATE of table {} because {}=true; ClickHouse keeps the rows the source truncated, "
                + "so the table no longer matches MySQL until it is resynced (ch-mysql-resync). "
                + "Binlog position: {}. DDL: {}",
                table, SinkConnectorLightWeightConfig.DISABLE_DROP_TRUNCATE, position, ddl);
    }

    /** Whether {@code disable.drop.truncate} is set. */
    // DESTRUCTIVE: statement text is only parsed/classified/logged here; nothing is executed against any database.
    private static boolean isDropOrTruncateDisabled(Properties props) {
        String value = props.getProperty(SinkConnectorLightWeightConfig.DISABLE_DROP_TRUNCATE);
        return value != null && value.trim().equalsIgnoreCase("true");
    }

    /**
     * The SOURCE database of a schema-change record: the key's
     * {@code databaseName} (MySQL) or {@code db} (PostgreSQL), else the value's
     * {@code source.db}. Unlike {@link #getDatabaseName} this applies no
     * destination prefix/suffix/override: capture lists are written against
     * source names.
     *
     * @return the source database, or {@code null} when the record carries none.
     */
    private static String sourceDatabaseName(SourceRecord sr) {
        if (sr == null) {
            return null;
        }
        try {
            if (sr.key() instanceof Struct) {
                Struct key = (Struct) sr.key();
                for (String field : new String[] {"databaseName", "db"}) {
                    if (key.schema().field(field) != null) {
                        Object v = key.get(field);
                        if (v instanceof String && !((String) v).isEmpty()) {
                            return (String) v;
                        }
                    }
                }
            }
            if (sr.value() instanceof Struct) {
                Struct value = (Struct) sr.value();
                if (value.schema().field("source") != null && value.get("source") instanceof Struct) {
                    Struct source = (Struct) value.get("source");
                    if (source.schema().field("db") != null) {
                        Object v = source.get("db");
                        if (v instanceof String && !((String) v).isEmpty()) {
                            return (String) v;
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Could not read the source database of a schema-change record", e);
        }
        return null;
    }

    /**
     * Sets up a separate processing thread or thread pool based on the connector configuration.
     *
     * @param config The ClickHouse sink connector configuration.
     */
    private void setupProcessingThread(ClickHouseSinkConnectorConfig config) {
        if (config.getBoolean(ClickHouseSinkConnectorConfigVariables.SINGLE_THREADED.toString())) {
            log.info("********* Running in Single Threaded mode *********");
            singleThreadedWriter = new ClickHouseBatchWriter(config, new HashMap<>());
            return;
        }
        
        ThreadFactory namedThreadFactory = new ThreadFactoryBuilder().setNameFormat("Sink Connector thread-pool-%d").build();
        this.threadPoolSize = config.getInt(ClickHouseSinkConnectorConfigVariables.THREAD_POOL_SIZE.toString());
        this.keyRoutingEnabled = config.getBoolean(ClickHouseSinkConnectorConfigVariables.ROUTING_BY_PRIMARY_KEY.toString());
        this.executor = new ClickHouseBatchExecutor(this.threadPoolSize, namedThreadFactory);
        
        // Use hash-based routing if we have multiple threads
        if (this.threadPoolSize > 1) {
            log.info("********* Using hash-based routing with {} threads *********", this.threadPoolSize);
            int maxQueueSize = config.getInt(ClickHouseSinkConnectorConfigVariables.MAX_QUEUE_SIZE.toString());
            // One queue per thread; each runnable drains ONLY its own queue, so
            // all batches for a table (routed to one thread) stay in FIFO order.
            this.routedQueues = new ArrayList<>(this.threadPoolSize);
            for (int i = 0; i < this.threadPoolSize; i++) {
                this.routedQueues.add(new LinkedBlockingQueue<>(maxQueueSize));
            }
            for (int i = 0; i < this.threadPoolSize; i++) {
                ClickHouseBatchRunnable worker = new ClickHouseBatchRunnable(this.routedQueues.get(i), i, config, new HashMap<>());
                this.workerRunnables.add(worker);
                this.workerFutures.add(this.executor.scheduleAtFixedRate(
                        worker,
                        0,
                        config.getLong(ClickHouseSinkConnectorConfigVariables.BUFFER_FLUSH_TIME.toString()),
                        TimeUnit.MILLISECONDS));
            }

        } else {
            // Single thread - use legacy mode
            log.info("********* Using legacy mode with single thread *********");
            for (int i = 0; i < this.threadPoolSize; i++) {
                ClickHouseBatchRunnable worker = new ClickHouseBatchRunnable(this.records, config, new HashMap<>());
                this.workerRunnables.add(worker);
                this.workerFutures.add(this.executor.scheduleAtFixedRate(
                        worker,
                        0,
                        config.getLong(ClickHouseSinkConnectorConfigVariables.BUFFER_FLUSH_TIME.toString()),
                        TimeUnit.MILLISECONDS));
            }

        }
    }

    /**
     * Hands the given records to the writers (spec 01.05).
     *
     * @param convertedRecords The list of {@link ClickHouseStruct} records, in
     *                         binlog order, terminal marker on the last row.
     * @param config           The connector configuration.
     * @throws InterruptedException if the handoff is interrupted; the unit's
     *                              registration is deliberately kept, so no
     *                              offset can pass rows that never reached a
     *                              queue, and the engine stops loudly.
     */
    private void appendToRecords(List<ClickHouseStruct> convertedRecords, ClickHouseSinkConnectorConfig config)
            throws InterruptedException {
        // If config is set to single threaded.
        if (config.getBoolean(ClickHouseSinkConnectorConfigVariables.SINGLE_THREADED.toString())) {
            // Runs inline on this thread, so the rows are written (or have
            // thrown) before control returns. Nothing is ever outstanding
            // across a quiescence check, so no handoff sequence is involved.
            singleThreadedWriter.persistRecords(convertedRecords);
            return;
        }

        // Asynchronous handoff from here on. The unit is registered with its
        // handoff sequence BEFORE it becomes visible to any consumer: the
        // sequence is what orders its offset acknowledgement against every
        // other outstanding batch (binlog order, spec 09.01), and the
        // registration is what makes the batch read as unwritten from this
        // instant -- including the window between a worker's poll() and its
        // write -- see DebeziumOffsetManagement#hasUnwrittenBatches.
        //
        // Before that, the hard cap on the reader's lead over the writers
        // (spec 01.05 section 3.4). Every handed-off row stays on the heap
        // until its unit is acknowledged, and the per-queue capacity below is
        // counted in batches of any size, so a reader that outran stalled
        // writers used to hand off rows until the heap was full: on one
        // deployment the writers stopped acknowledging, the reader handed off
        // 1.4M more rows in the next nineteen minutes, and the JVM spent the
        // rest of its life in back-to-back full garbage collections -- a stall
        // with no error line, which the source then ended by aborting the
        // binlog dump nobody was reading. Pausing here bounds the heap and
        // lets Debezium's own bounded queue push the backpressure to the
        // binlog client. The dead-worker check runs between slices: a dead
        // worker can never acknowledge, so it must stop the engine, not be
        // waited on.
        // The cap is in rows AND in estimated bytes (spec 01.05 section 3.4
        // item 7): a row count means something different for every table
        // width, and a source of megabyte BLOB rows fills the heap long before
        // the row cap is met. The reader pauses when either bound is met.
        DebeziumOffsetManagement.awaitHandoffCapacity(
                config.getLong(ClickHouseSinkConnectorConfigVariables.HANDOFF_MAX_OUTSTANDING_RECORDS.toString()),
                config.getLong(ClickHouseSinkConnectorConfigVariables.HANDOFF_MAX_OUTSTANDING_BYTES.toString()),
                config.getLong(ClickHouseSinkConnectorConfigVariables.HANDOFF_WAIT_TIMEOUT_MS.toString()),
                this::failIfWorkerDied);

        if (this.threadPoolSize > 1 && this.routedQueues != null) {
            // Hash-based routing mode: group records by shard key and route to
            // per-worker queues. Under key-aware routing a table's rows are
            // spread across queues, so a TRUNCATE row-event (which routes to the
            // table base shard) must be ordered against the DML of the SAME poll
            // batch as well as against other batches: split the batch into
            // ordered segments at each TRUNCATE and drain the pipeline around
            // every truncate segment (spec 03.07 section 3.4), so no keyed DML
            // on another shard can be applied on the wrong side of the truncate.
            // A batch with no TRUNCATE is one handoff unit as before. A TRUNCATE
            // arriving as a DDL statement is already handled by drainBeforeDDL().
            if (this.keyRoutingEnabled && containsTruncate(convertedRecords)) {
                appendSegmentedAtTruncate(convertedRecords);
            } else {
                appendToRecordsWithHashRouting(convertedRecords);
            }
        } else {
            // Legacy mode: single queue; the unit is its own single group. The
            // handoff goes through the same liveness-checked enqueue as the
            // routed path (spec 01.05 section 3.2): there is one consumer here
            // too, its scheduled task dies of the same FATAL classifications,
            // and an unbounded put on a full queue would wait on that dead
            // consumer forever -- the stall the routed path already closed.
            long sequence = DebeziumOffsetManagement.registerHandoff(convertedRecords,
                    java.util.Collections.singletonList(convertedRecords));
            enqueueWithWorkerLivenessCheck(this.records, convertedRecords, "Queue",
                    ENQUEUE_POLL_INTERVAL_MS);
            log.debug("Handed off {} records as sequence {}", convertedRecords.size(), sequence);
        }
    }

    /**
     * Hands records to the writers using hash-based routing (spec 01.05 section 3.3).
     * Groups records by table and enqueues each group on its owning thread's
     * queue. The whole list is ONE handoff unit with ONE sequence: its offset
     * is acknowledged as a whole, in binlog order, once every group is written
     * and every earlier unit is acknowledged (spec 09.01 section 3.3).
     *
     * @param convertedRecords The list of {@link ClickHouseStruct} records.
     * @throws InterruptedException if enqueueing a group is interrupted.
     */
    private void appendToRecordsWithHashRouting(List<ClickHouseStruct> convertedRecords)
            throws InterruptedException {
        // Group records by (table, target worker), preserving each group's
        // binlog order. A record's worker is
        // floorMod(hash(createShardKey(record)), poolSize): under key routing the
        // shard key is db.table + primary-key identity, else db.table (spec
        // 03.07). So different rows of one hot table spread across workers while
        // every occurrence of the same row maps to one worker in FIFO / binlog
        // order. We group by (table, worker) rather than by the full shard key so
        // there is ONE batched INSERT per table per worker per poll: grouping by
        // the full key would emit one tiny group per distinct row (thousands of
        // single-row INSERTs on a snapshot) and collapse throughput. Each group
        // is still single-table (the write path and RoutedBatch.tableName rely on
        // that) and still routed to the row's key-determined worker.
        // Insertion-ordered so enqueueing is deterministic.
        Map<String, List<ClickHouseStruct>> routingGroups = new java.util.LinkedHashMap<>();
        Map<String, Integer> groupThreadId = new java.util.HashMap<>();
        Map<String, String> groupTableName = new java.util.HashMap<>();

        for (ClickHouseStruct record : convertedRecords) {
            String shardKey = RoutedBatch.createShardKey(record, this.keyRoutingEnabled);
            int threadId = RoutedBatch.calculateThreadId(shardKey, this.threadPoolSize);
            // Batch by table AND worker: all of a table's rows that route to one
            // worker share a group (one INSERT), while a table split across
            // workers by key yields at most poolSize groups for that table.
            String groupKey = RoutedBatch.createRoutingKey(record.getTopic()) + "#" + threadId;
            routingGroups.computeIfAbsent(groupKey, k -> new ArrayList<>()).add(record);
            groupThreadId.putIfAbsent(groupKey, threadId);
            groupTableName.putIfAbsent(groupKey, RoutedBatch.extractTableName(record.getTopic()));
        }

        // Register the unit with ALL its groups BEFORE any group is visible to
        // a worker: an idle worker can finish its group before a busy worker
        // has dequeued its sibling, and the unit must already exist -- with the
        // sibling counted as unwritten -- when that happens.
        long sequence = DebeziumOffsetManagement.registerHandoff(convertedRecords,
                new ArrayList<>(routingGroups.values()));

        // Enqueue each group on its OWNING thread's queue.
        for (Map.Entry<String, List<ClickHouseStruct>> entry : routingGroups.entrySet()) {
            String groupKey = entry.getKey();
            List<ClickHouseStruct> batch = entry.getValue();

            // The worker this (table, worker) group was routed to. Same shard key
            // -> same worker, so a row's whole history drains in FIFO order.
            int threadId = groupThreadId.get(groupKey);
            String tableName = groupTableName.get(groupKey);
            LinkedBlockingQueue<RoutedBatch> queue = this.routedQueues.get(threadId);

            // A failure here (InterruptedException) propagates: the unit
            // stays outstanding, nothing is acknowledged, the engine stops,
            // and a restart redelivers from the last committed offset.
            enqueueWithWorkerLivenessCheck(queue,
                    new RoutedBatch(batch, threadId, tableName, sequence),
                    threadId, ENQUEUE_POLL_INTERVAL_MS);
            log.debug("Routed {} records for table {} to thread {} as sequence {}",
                    batch.size(), tableName, threadId, sequence);
        }
    }

    /**
     * Waits for room on a handoff queue and enqueues one item there, checking
     * between waits that the worker which drains it is still alive (spec 01.05
     * sections 3.2 and 3.7).
     *
     * <p><b>The stall this closes.</b> {@code LinkedBlockingQueue.put} has no
     * timeout, so a producer blocked on a full queue waits for a consumer. The
     * consumer is the worker's scheduled task, and
     * {@code ScheduledThreadPoolExecutor} cancels a periodic task whose run
     * throws: a worker that rethrows a FATAL classification (an absent target
     * column or table, a value that cannot be stored) is dead for good. Its
     * queue then has no reader at all, the producer waits in {@code put}
     * forever, and because the dead-worker check runs only at the top of the
     * next source batch, nothing ever reports it -- replication is over with
     * one ERROR line, while the process stays up and {@code /status} reports
     * the replica running.</p>
     *
     * <p>Bounded waits fix it: {@link java.util.concurrent.BlockingQueue#offer}
     * with a timeout returns, the liveness check runs, and the dead worker's
     * own cause -- the fatal exception its task died of -- ends the handoff.
     * The wait itself is the same backpressure as before: the producer pauses
     * until the consumer has room.</p>
     *
     * <p>Both handoff paths use this method. The routed path passes one group
     * per worker queue ({@link #enqueueWithWorkerLivenessCheck(LinkedBlockingQueue,
     * RoutedBatch, int, long)}); the legacy single-queue path
     * ({@code thread.pool.size == 1}) passes the whole batch, because its one
     * consumer's scheduled task dies of exactly the same classifications and
     * its queue would otherwise be the one place where a dead consumer is
     * waited on forever.</p>
     *
     * <p>{@code LinkedBlockingQueue} is thread-safe, so no external lock is
     * needed around the capacity reads or the enqueue. The 90% and full
     * warnings below are logged once, BEFORE the bounded offer loop is
     * entered, from the capacity read taken at that moment: they describe the
     * queue as this handoff found it, and the loop that follows waits for a
     * slot without logging again.</p>
     *
     * @param <T>            the element type of the queue.
     * @param queue          the queue owned by the consumer; never null.
     * @param item           the item to enqueue.
     * @param queueLabel     how the queue is named in the capacity warnings,
     *                       e.g. {@code "Routed queue 3"} or {@code "Queue"}.
     * @param pollIntervalMs how long one wait may block before the worker is
     *                       checked again; must be positive.
     * @throws InterruptedException   if the handoff is interrupted while waiting.
     * @throws IllegalArgumentException when {@code pollIntervalMs} is not positive:
     *                       a non-positive timeout would make the bounded
     *                       {@code offer} return immediately without ever
     *                       waiting, turning backpressure into a busy spin.
     * @throws RuntimeException       carrying a dead worker's cause when the
     *                                worker that owns {@code queue} has terminated.
     */
    @VisibleForTesting
    <T> void enqueueWithWorkerLivenessCheck(LinkedBlockingQueue<T> queue, T item,
                                            String queueLabel, long pollIntervalMs)
            throws InterruptedException {
        if (pollIntervalMs <= 0) {
            throw new IllegalArgumentException(
                    "pollIntervalMs must be positive: " + pollIntervalMs);
        }
        int remainingCapacity = queue.remainingCapacity();
        int currentSize = queue.size();
        int totalCapacity = remainingCapacity + currentSize;
        if (totalCapacity > 0 && currentSize >= (0.9 * totalCapacity)) {
            log.warn("{} is at 90% capacity! Current size: {}, Total capacity: {}",
                    queueLabel, currentSize, totalCapacity);
        }
        if (remainingCapacity == 0) {
            log.warn("{} is full! Current size: {}, Total capacity: {}",
                    queueLabel, currentSize, totalCapacity);
        }
        // A dead worker can never drain its queue, so waiting on one is the
        // permanent stall this check exists to prevent. Checked before the
        // first wait as well: if the worker died earlier, the queue may never
        // free a slot at all.
        failIfWorkerDied();
        while (!queue.offer(item, pollIntervalMs, TimeUnit.MILLISECONDS)) {
            failIfWorkerDied();
        }
    }

    /**
     * The routed path's enqueue: one group, on its owning worker's queue, with
     * that worker's identity in the capacity warnings (spec 01.05 section 3.3).
     *
     * @param queue          the owning worker's queue; never null.
     * @param routedBatch    the group to enqueue.
     * @param threadId       the worker the group is routed to, for messages.
     * @param pollIntervalMs how long one wait may block before the worker is
     *                       checked again; must be positive.
     * @throws InterruptedException   if the handoff is interrupted while waiting.
     * @throws IllegalArgumentException when {@code pollIntervalMs} is not positive.
     * @throws RuntimeException       carrying a dead worker's cause when the
     *                                worker that owns {@code queue} has terminated.
     */
    @VisibleForTesting
    void enqueueWithWorkerLivenessCheck(LinkedBlockingQueue<RoutedBatch> queue,
                                        RoutedBatch routedBatch, int threadId,
                                        long pollIntervalMs) throws InterruptedException {
        enqueueWithWorkerLivenessCheck(queue, routedBatch, "Routed queue " + threadId,
                pollIntervalMs);
    }


    /**
     * Establishes the durable high-water mark for this connector and seeds the
     * version floor from it -- or, when no mark exists yet (first start after an
     * upgrade, a ClickHouse replica that never saw this connector), from the
     * connector clock plus a few seconds of head-room (spec 02.02 section 3.5).
     * The seed reads the mark table only: it never scans a target table, and
     * a re-setup after an engine retry costs the same two statements again
     * (Invariant I14, spec 10.06). Starts a new version epoch only after the seed
     * succeeds; a failed seed refuses startup before any record is dispatched.
     *
     * @param props  the Debezium properties (offset table name)
     * @param config the connector configuration
     */
    void seedVersionFloorFromDurableMark(Properties props, ClickHouseSinkConnectorConfig config) {
        requireStoppedPredecessor();
        String offsetTable = props.getProperty(
                ClickHouseSinkConnectorConfigVariables.OFFSET_STORAGE_TABLE_NAME.toString());
        if (offsetTable == null || offsetTable.isBlank()) {
            throw new IllegalStateException(ClickHouseSinkConnectorConfigVariables.OFFSET_STORAGE_TABLE_NAME
                    + " is required to seed the version floor; refusing to start an unseeded engine");
        }
        VersionHighWaterMark mark = VersionHighWaterMark.forOffsetTable(this::systemConnection, offsetTable);
        this.versionHighWaterMark = mark;
        try {
            VersionHighWaterMark.Seed seed = mark.seedFloor();
            long floor = VersionSequencer.beginEngineRun(seed.floorMs);
            if (seed.fromMark) {
                log.info("Version floor seeded to {} ms from {}", floor, seed.source);
            } else {
                log.warn("Version floor seeded to {} ms from {}: the first rows of this run are clamped to "
                        + "it until the source clock passes it (spec 02.02 section 3.5 (2)); the mark is "
                        + "written from the first handoff on", floor, seed.source);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Could not establish the version high-water mark in "
                    + mark.qualifiedTableName() + "; refusing to start an unseeded engine", e);
        }
    }

    private Connection systemConnection() {
        return this.writer != null ? this.writer.getConnection() : this.systemDbConnection;
    }

    /**
     * The engine's online primary-key backfill runner (Spec 06.09 §3.3.2),
     * created on first use. Every attempt opens a NEW ClickHouse connection
     * built exactly as {@link #setSystemDbConnection} builds the writer's, so
     * the backfill never shares the writer's connection; failed attempts are
     * recorded in the error table when {@code error.logging.enable} is set,
     * with the same pieces the DDL error path uses.
     */
    synchronized PrimaryKeyBackfill primaryKeyBackfill(Properties props, ClickHouseSinkConnectorConfig config) {
        if (this.primaryKeyBackfill == null || this.primaryKeyBackfill.isShutdown()) {
            final DBCredentials dbCredentials = parseDBConfiguration(config);
            final String jdbcUrl = BaseDbWriter.getConnectionString(dbCredentials.getHostName(),
                    dbCredentials.getPort(), BaseDbWriter.SYSTEM_DB);
            java.util.function.Supplier<Connection> connections = () -> BaseDbWriter.createConnection(
                    jdbcUrl, BaseDbWriter.DATABASE_CLIENT_NAME, dbCredentials.getUserName(),
                    dbCredentials.getPassword(), BaseDbWriter.SYSTEM_DB, config);
            final String errorTableName = resolveErrorTableName(config);
            final String connectorName = props.getProperty("name");
            PrimaryKeyBackfill.FailureReporter reporter = (ch, task, step, statement, cause) -> {
                if (!config.getBoolean(ClickHouseSinkConnectorConfigVariables.ERROR_LOGGING_ENABLE.toString())) {
                    return;
                }
                if (ch == null) {
                    log.error("Primary-key backfill of {}: no ClickHouse connection, so the failure is not "
                            + "recorded in the error table", task);
                    return;
                }
                try {
                    ErrorLogger.createErrorTable(ch, config);
                    ErrorLogger.logError(ch, "Primary-key backfill of " + task.database() + "." + task.table()
                                    + " from " + task.database() + "." + task.retired() + " failed at " + step + ": "
                                    + cause.getMessage(), null, task.database(),
                            statement == null ? task.plan().sourceSql() : statement, connectorName, errorTableName);
                } catch (SQLException ex) {
                    log.error("Failed to log the primary-key backfill error to ClickHouse", ex);
                }
            };
            this.primaryKeyBackfill = new PrimaryKeyBackfill(connections, props, reporter);
        }
        return this.primaryKeyBackfill;
    }

    /**
     * DESTRUCTIVE: the statements named below are the SOURCE's own, replicated ones; what this method drops is
     * DESTRUCTIVE: bounded to the connector-owned retired copy / key map of a pending rebuild of the named table(s).
     * Spec 06.09 §3.3.2 step 7: a replicated DROP TABLE / TRUNCATE TABLE (or
     * DROP DATABASE) makes the pre-DDL rows of the named table(s) obsolete,
     * so the pending or running primary-key backfill of each is cancelled and
     * its retired copy and key map are dropped on the DDL path's own
     * connection, BEFORE the statement's effect is applied -- also when
     * DESTRUCTIVE: the setting named next only suppresses the source's statement; the drop here stays bounded as above.
     * {@code disable.drop.truncate} suppresses the statement, since the
     * operator then keeps the rows already in the table, not the retired
     * ones. The tables are the ones the DDL names (as resolved for the cache
     * invalidation); the database is the destination the rebuild named the
     * retired copy in (the source database after
     * {@code clickhouse.database.override.map}, as the DDL translator maps
     * it). A failure escapes as the DDL's failure (loud, Invariant I9): the
     * statement must not run while a copy could still follow it.
     */
    private void cancelPrimaryKeyBackfillsSupersededBy(String ddl, SourceRecord sr, Properties props,
                                                        ClickHouseSinkConnectorConfig config, String databaseName,
                                                        String clickHouseQuery) {
        Connection ch = systemConnection();
        if (ch == null) {
            // No connection: nothing could have been swapped or resumed in this
            // process either, unless a runner already holds pending tasks --
            // then the retired rows cannot be dropped and the statement must
            // not proceed silently.
            PrimaryKeyBackfill runner;
            synchronized (this) {
                runner = this.primaryKeyBackfill;
            }
            if (runner != null && runner.pending() > 0) {
                throw new IllegalStateException("no ClickHouse connection to cancel the " + runner.pending()
                        + " pending primary-key backfill(s) superseded by [" + ddl + "] (Spec 06.09 §3.3.2 step 7)");
            }
            log.debug("Superseding DDL [{}]: no ClickHouse connection and no primary-key backfill pending in this "
                    + "process; nothing to cancel", ddl);
            return;
        }
        String destination = destinationDatabaseOf(databaseName, config);
        PrimaryKeyBackfill backfill = primaryKeyBackfill(props, config);
        String query = clickHouseQuery == null ? "" : clickHouseQuery.trim();
        // DESTRUCTIVE: only classifies the translated statement's kind; the statement itself is executed by the
        // caller, and what is cancelled/dropped here are the connector's own pending rebuild scratch tables.
        if (query.regionMatches(true, 0, "DROP DATABASE", 0, "DROP DATABASE".length())) {
            int cancelled = backfill.cancelAllFor(ch, destination);
            log.info("Superseding DDL [{}]: {} pending primary-key backfill(s) of database {} cancelled and their "
                    + "retired copies dropped (Spec 06.09 §3.3.2 step 7)", ddl, cancelled, destination);
            return;
        }
        List<String> affected = DdlTableNames.affected(sr, ddl);
        if (affected.isEmpty()) {
            log.warn("Superseding DDL [{}]: no table name could be resolved from the event or the statement, so no "
                    + "pending primary-key backfill is cancelled for it; a backfill of that table, if any, fails "
                    + "loudly at its next statement once the retired copy is gone", ddl);
            return;
        }
        for (String table : affected) {
            int cancelled = backfill.cancelFor(ch, destination, table);
            log.info("Superseding DDL [{}]: {} pending primary-key backfill(s) of {}.{} cancelled and the retired "
                    + "copy dropped, if any (Spec 06.09 §3.3.2 step 7)", ddl, cancelled, destination, table);
        }
    }

    /**
     * The destination database a source database's tables are mirrored in:
     * the name without backticks, mapped through
     * {@code clickhouse.database.override.map} exactly as the DDL translator
     * maps it when it names a rebuild's tables ({@code MySqlDDLParserListenerImpl}).
     */
    private static String destinationDatabaseOf(String databaseName, ClickHouseSinkConnectorConfig config) {
        String name = databaseName == null ? "" : databaseName.replace("`", "");
        try {
            String overrideMap = config.getString(
                    ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATABASE_OVERRIDE_MAP.toString());
            if (overrideMap != null && !overrideMap.isEmpty()) {
                Map<String, String> map = Utils.parseSourceToDestinationDatabaseMap(overrideMap);
                if (map.containsKey(name)) {
                    return map.get(name);
                }
            }
        } catch (Exception e) {
            log.warn("Could not apply the database override map to {} ({}); using the name as is", name, e.toString());
        }
        return name;
    }

    /**
     * Schedules again every primary-key backfill whose retired table is still
     * present in the destination database(s) (Spec 06.09 §3.3.2 step 6). The
     * databases are those {@code database.include.list} maps to, as
     * {@link VersionHighWaterMark#targetDatabases} resolves them; when that
     * list is not knowable, every non-system database is scanned. Never throws.
     */
    private void resumePendingPrimaryKeyBackfills(Properties props, ClickHouseSinkConnectorConfig config) {
        try {
            Connection ch = systemConnection();
            if (ch == null) {
                log.warn("No ClickHouse connection at start; pending primary-key backfills (if any) are resumed at "
                        + "the next start");
                return;
            }
            String include = props.getProperty(DdlCaptureFilter.DATABASE_INCLUDE_LIST);
            List<String> databases = include == null || include.trim().isEmpty()
                    ? Collections.emptyList()
                    : VersionHighWaterMark.targetDatabases(props, config);
            if (databases.isEmpty()) {
                databases = PrimaryKeyBackfill.nonSystemDatabases(ch);
            }
            List<PrimaryKeyBackfill.Task> tasks = new ArrayList<>();
            for (String database : databases) {
                tasks.addAll(PrimaryKeyBackfill.resumePending(ch, props, config, database));
            }
            if (!tasks.isEmpty()) {
                int accepted = primaryKeyBackfill(props, config).submitAll(tasks);
                log.warn("{} pending primary-key backfill(s) found at start, {} scheduled on the {} thread",
                        tasks.size(), accepted, PrimaryKeyBackfill.THREAD_NAME);
            }
        } catch (Exception e) {
            log.error("Could not scan for pending primary-key backfills at start; any pending backfill is resumed "
                    + "at the next start", e);
        }
    }

    /** Debezium's snapshot mode property; unset means the default {@code initial}. */
    static final String SNAPSHOT_MODE = "snapshot.mode";

    /**
     * Snapshot modes that read NO data rows. Every other mode ({@code initial},
     * {@code initial_only}, {@code always}, {@code when_needed}, and
     * {@code configuration_based} / {@code custom} when they snapshot data) writes
     * snapshot rows versioned on the sequence path.
     */
    static final Set<String> NO_DATA_SNAPSHOT_MODES = new HashSet<>(Arrays.asList(
            "never", "no_data", "schema_only", "recovery", "schema_only_recovery"));

    /**
     * Whether {@code snowflake.id=false} is combined with a snapshot mode that reads
     * data (spec 02.06 section 3.2.1). With the raw GTID transaction number as the
     * version (order 1e6-1e10) and snapshot rows on the sequence path (order 1.7e18),
     * every streamed change of a snapshotted key loses to the snapshot row,
     * permanently.
     *
     * @param props  the Debezium properties ({@code snapshot.mode}).
     * @param config the connector configuration ({@code snowflake.id}).
     * @return true if the combination is present.
     */
    static boolean rawGtidVersioningWithDataSnapshot(Properties props, ClickHouseSinkConnectorConfig config) {
        if (config == null || config.getBoolean(ClickHouseSinkConnectorConfigVariables.SNOWFLAKE_ID.toString())) {
            return false;
        }
        String mode = props == null ? null : props.getProperty(SNAPSHOT_MODE);
        if (mode == null || mode.trim().isEmpty()) {
            return true; // Debezium's default is `initial`: a data snapshot.
        }
        return !NO_DATA_SNAPSHOT_MODES.contains(mode.trim().toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * Logs {@link #rawGtidVersioningWithDataSnapshot} at ERROR, naming both keys, the
     * consequence and the remediation. Never throws: under Invariant I11 an existing
     * configuration must keep starting after an upgrade.
     *
     * @param props  the Debezium properties.
     * @param config the connector configuration.
     */
    static void warnIfRawGtidVersioningWithDataSnapshot(Properties props, ClickHouseSinkConnectorConfig config) {
        if (!rawGtidVersioningWithDataSnapshot(props, config)) {
            return;
        }
        String mode = props == null ? null : props.getProperty(SNAPSHOT_MODE);
        log.error("{}=false with {}={} versions streamed GTID rows with the raw transaction number, "
                + "which ranks BELOW every snapshot row's sequence version: after the snapshot, every "
                + "UPDATE and DELETE of a snapshotted key is discarded by ReplacingMergeTree, with row "
                + "counts still matching. Set {}=true (the default) or use a no-data snapshot mode ({}). "
                + "Continuing because an existing configuration must keep starting (spec 02.06 "
                + "section 3.2.1).",
                ClickHouseSinkConnectorConfigVariables.SNOWFLAKE_ID, SNAPSHOT_MODE,
                mode == null ? "<unset, default initial>" : mode,
                ClickHouseSinkConnectorConfigVariables.SNOWFLAKE_ID, NO_DATA_SNAPSHOT_MODES);
    }

    /**
     * Makes the durable horizon cover a version just assigned to a row, before the
     * row is handed to the writers. Without a mark (unit tests driving the batch
     * handler directly) this is logged once and skipped.
     *
     * @param sequenceVersion the sequence-domain version assigned to the row
     * @throws IllegalStateException if the horizon could not be persisted; the batch
     *                               fails and the engine stops rather than hand off
     *                               a row the next start could not order above
     */
    private void coverAssignedVersion(long sequenceVersion) {
        VersionHighWaterMark mark = this.versionHighWaterMark;
        if (mark == null) {
            if (UNSEEDED_WARNED.compareAndSet(false, true)) {
                log.warn("Versioning rows without a durable high-water mark (no setup ran); a restart "
                        + "of this process will not be seeded (spec 02.02 section 3.5)");
            }
            return;
        }
        mark.cover(sequenceVersion);
    }
}
