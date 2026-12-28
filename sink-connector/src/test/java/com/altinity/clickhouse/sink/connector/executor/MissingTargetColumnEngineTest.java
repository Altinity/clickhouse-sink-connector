package com.altinity.clickhouse.sink.connector.executor;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.common.ClickHouseErrorClassifier;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.db.CacheInvalidationManager;
import com.altinity.clickhouse.sink.connector.db.DBMetadata;
import com.altinity.clickhouse.sink.connector.db.HikariDbSource;
import com.altinity.clickhouse.sink.connector.db.batch.MissingTargetColumnException;
import com.altinity.clickhouse.sink.connector.db.batch.StaleSchemaCacheException;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import com.altinity.clickhouse.sink.connector.model.RoutedBatch;
import io.debezium.engine.ChangeEvent;
import io.debezium.engine.DebeziumEngine;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.source.SourceRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.SocketTimeoutException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 08.04 sections 3.1 and 3.3: a source column the target cannot store is
 * terminal when -- and only when -- the catalog positively says so.
 *
 * <p><b>Two failures that used to look identical.</b> A column the ClickHouse
 * table positively lacks can only be fixed by changing that table, so retrying
 * the batch is pointless: the offset must not advance, the error must name the
 * column and the remedy, and the engine must stop once. A catalog that could
 * not answer says nothing about the column at all: the same batch may succeed a
 * moment later, so it must be retried with its cause attached. Treating the
 * second as the first stops replication on a busy server; treating the first as
 * the second retries a schema defect forever.</p>
 *
 * <p><b>What must hold.</b> A positively absent column raises
 * {@link MissingTargetColumnException}, which
 * {@code ClickHouseErrorClassifier} files as
 * {@code ErrorCategory#FATAL}. An inconclusive catalog probe, or a remediation
 * that failed with a non-fatal error, raises {@link StaleSchemaCacheException},
 * which stays retriable. Neither acknowledges an offset: the routing worker
 * rethrows {@code "Fatal ClickHouse error, stopping task"} for the terminal
 * case and retries (returns normally, batch retained) for the other, and the
 * single-threaded writer wraps the reason in
 * {@code ClickHouseBatchWriter.BatchPersistenceException}.</p>
 *
 * <p>The tests drive both engines against an in-memory ClickHouse catalog (JDK
 * dynamic proxies, no mocking framework on this classpath), so no server is
 * required and every query the metadata code issues is observable.</p>
 */
public class MissingTargetColumnEngineTest {

    /** A port nothing listens on, so any real connection attempt fails fast. */
    private static final int UNREACHABLE_PORT = 1;

    /** {@code DBMetadata}'s declared default, restored so this test leaks no state. */
    private static final int DEFAULT_MAX_RETRIES = 10;

    private static final AtomicLong UNIQUE = new AtomicLong(System.nanoTime());

    /** The source column under test. */
    private static final String COLUMN = "note";

    private static final Schema ROW_SCHEMA = SchemaBuilder.struct()
            .field("id", Schema.INT32_SCHEMA)
            .field(COLUMN, Schema.OPTIONAL_STRING_SCHEMA)
            .build();

    @BeforeEach
    public void setUp() {
        // Every metadata helper retries MAX_RETRIES times per query. One attempt
        // reaches the same verdict and keeps the tests quick.
        DBMetadata.setMaxRetries(1);
        HikariDbSource.close();
        CacheInvalidationManager.getInstance().clearAll();
    }

    @AfterEach
    public void tearDown() {
        DBMetadata.setMaxRetries(DEFAULT_MAX_RETRIES);
        HikariDbSource.close();
        CacheInvalidationManager.getInstance().clearAll();
    }

    /**
     * An in-memory ClickHouse catalog for one table.
     *
     * <p>{@code columns} holds {@code {name, type, default_kind}} rows as
     * {@code system.columns} reports them. A MATERIALIZED or ALIAS row stays in
     * that listing but is filtered out of the writable column map, exactly as
     * {@code getColumnsDataTypesForTable} does against a real server.</p>
     *
     * <p>{@code kindProbeFailure}, {@code listingEmptiesFrom} and
     * {@code alterFailure} inject the failures that are NOT a missing column: a
     * catalog read that could not answer, a listing that came back empty, and
     * an {@code ALTER TABLE} that did not answer. They are the point of the
     * test -- the first two must stay retriable, and only a deterministic
     * refusal may become terminal.</p>
     */
    private static final class Catalog {

        private final String database;
        /** rows of (name, type, default_kind) */
        private final List<String[]> columns = new ArrayList<>();
        private final List<String> queries = Collections.synchronizedList(new ArrayList<>());
        private final List<String> ddl = Collections.synchronizedList(new ArrayList<>());
        /** When set, a {@code default_kind} probe at or after {@link #kindProbeFailsFrom} throws this. */
        private SQLException kindProbeFailure;
        private int kindProbeFailsFrom = Integer.MAX_VALUE;
        private final AtomicInteger kindProbes = new AtomicInteger();
        /** When set, the column listing from the Nth call on answers no rows. */
        private int listingEmptiesFrom = Integer.MAX_VALUE;
        private final AtomicInteger listings = new AtomicInteger();
        /** When set, every {@code ALTER TABLE} throws this. */
        private SQLException alterFailure;
        /**
         * When positive, only this many {@code ALTER TABLE} calls throw
         * {@link #alterFailure}; the ones after it are applied normally. A
         * server that refuses once and then accepts the same statement is the
         * transient case the retry exists for.
         */
        private int alterFailuresRemaining = Integer.MAX_VALUE;
        /** When true, an accepted {@code MODIFY COLUMN} leaves the kind unchanged. */
        private boolean modifyHasNoEffect;
        /** The column the last parameter of a prepared metadata read named. */
        private volatile String boundColumn;

        Catalog(String database) {
            this.database = database;
            columns.add(new String[]{"id", "Int32", ""});
            columns.add(new String[]{COLUMN, "Nullable(String)", ""});
            columns.add(new String[]{"_version", "UInt64", ""});
            columns.add(new String[]{"is_deleted", "UInt8", ""});
        }

        synchronized void column(String name, String type, String kind) {
            for (String[] c : columns) {
                if (c[0].equalsIgnoreCase(name)) {
                    c[1] = type;
                    c[2] = kind;
                    return;
                }
            }
            columns.add(new String[]{name, type, kind});
        }

        synchronized void remove(String name) {
            columns.removeIf(c -> c[0].equalsIgnoreCase(name));
        }

        /** The {@code default_kind} the catalog currently reports for {@code name}. */
        synchronized String columnKind(String name) {
            String[] c = find(name);
            return c == null ? null : c[2];
        }

        private String[] find(String name) {
            for (String[] c : columns) {
                if (c[0].equalsIgnoreCase(name)) {
                    return c;
                }
            }
            return null;
        }

        private static String interpolatedName(String sql) {
            int start = sql.indexOf("lower('") + "lower('".length();
            return sql.substring(start, sql.indexOf("')", start));
        }

        private synchronized List<String[]> answer(String sql) throws SQLException {
            queries.add(sql);
            String normalized = sql.toLowerCase(Locale.ROOT);
            if (normalized.contains("is_in_sorting_key")) {
                return Collections.emptyList();
            }
            if (normalized.contains("system.databases")) {
                return Collections.singletonList(new String[]{this.database});
            }
            if (normalized.contains("engine_full")) {
                return Collections.singletonList(
                        new String[]{"ReplacingMergeTree(_version, is_deleted)"});
            }
            if (normalized.contains("system.tables") && normalized.contains("count()")) {
                return Collections.singletonList(new String[]{"1"});
            }
            if (normalized.startsWith("select name, type, default_kind from system.columns")) {
                if (listings.incrementAndGet() >= listingEmptiesFrom) {
                    return Collections.emptyList();
                }
                return new ArrayList<>(columns);
            }
            if (normalized.startsWith("select type from system.columns")) {
                String[] c = find(interpolatedName(sql));
                return c == null ? Collections.emptyList()
                        : Collections.singletonList(new String[]{c[1]});
            }
            if (normalized.startsWith("select default_expression from system.columns")) {
                String[] c = find(boundColumn);
                if (c == null || c[2] == null || c[2].isEmpty()) {
                    return Collections.emptyList();
                }
                return Collections.singletonList(new String[]{"lower(id)"});
            }
            if (normalized.startsWith("select default_kind from system.columns")) {
                if (kindProbes.incrementAndGet() >= kindProbeFailsFrom && kindProbeFailure != null) {
                    throw kindProbeFailure;
                }
                String[] c = find(interpolatedName(sql));
                return c == null ? Collections.emptyList()
                        : Collections.singletonList(new String[]{c[2]});
            }
            throw new SQLException("The catalog fake has no answer for: " + sql);
        }

        private void alter(String sql) throws SQLException {
            ddl.add(sql);
            if (alterFailure != null && this.alterFailuresRemaining > 0) {
                this.alterFailuresRemaining--;
                throw alterFailure;
            }
            String upper = sql.toUpperCase(Locale.ROOT);
            if (upper.contains("MODIFY COLUMN `") && !modifyHasNoEffect) {
                String name = sql.substring(
                        upper.indexOf("MODIFY COLUMN `") + "MODIFY COLUMN `".length());
                String[] c = find(name.substring(0, name.indexOf('`')));
                if (c != null) {
                    c[2] = "DEFAULT";
                }
            }
        }

        Connection connection() {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "createStatement":
                                return statement(null);
                            case "prepareStatement":
                                return statement((String) args[0]);
                            case "isClosed":
                                return false;
                            case "isValid":
                                return true;
                            case "close":
                                return null;
                            case "getAutoCommit":
                                return true;
                            case "setAutoCommit":
                            case "commit":
                            case "rollback":
                                return null;
                            case "toString":
                                return "catalog-connection";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }

        /**
         * A statement handler. A prepared statement carries the SQL it was
         * prepared with, because {@code PreparedStatement.execute()} and
         * {@code executeQuery()} take no argument -- the JDBC contract the
         * production code relies on.
         *
         * @param sql the SQL the statement was prepared with, or null for a
         *            plain {@link Statement}, whose calls pass it as an argument.
         */
        private Object statement(String sql) {
            InvocationHandler handler = (proxy, method, args) -> {
                switch (method.getName()) {
                    case "executeQuery": {
                        String text = sql != null ? sql : (String) args[0];
                        return resultSet(answer(text));
                    }
                    case "setString":
                        // The expression lookup binds its identifiers, so the
                        // column name arrives as a parameter, not in the SQL.
                        if (args != null && args.length > 1 && args[1] instanceof String) {
                            this.boundColumn = (String) args[1];
                        }
                        return null;
                    case "execute":
                        if (sql != null) {
                            alter(sql);
                        } else if (args != null && args.length == 1 && args[0] instanceof String) {
                            alter((String) args[0]);
                        }
                        return false;
                    case "getResultSet":
                        return null;
                    case "close":
                        return null;
                    case "toString":
                        return "catalog-statement";
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    default:
                        return defaultValue(method.getReturnType());
                }
            };
            Class<?> type = sql != null ? PreparedStatement.class : Statement.class;
            return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
        }

        private static ResultSet resultSet(List<String[]> rows) {
            final int[] cursor = {-1};
            final String[] header = {"name", "type", "default_kind"};
            InvocationHandler handler = (proxy, method, args) -> {
                switch (method.getName()) {
                    case "next":
                        return ++cursor[0] < rows.size();
                    case "getString":
                        String[] row = rows.get(cursor[0]);
                        if (args[0] instanceof Integer) {
                            return row[(Integer) args[0] - 1];
                        }
                        for (int i = 0; i < header.length; i++) {
                            if (header[i].equals(args[0])) {
                                return row[i];
                            }
                        }
                        return null;
                    case "getLong":
                        return Long.parseLong(rows.get(cursor[0])[0]);
                    case "close":
                        return null;
                    case "toString":
                        return "catalog-result-set";
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    default:
                        return defaultValue(method.getReturnType());
                }
            };
            return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class}, handler);
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == char.class) {
            return (char) 0;
        }
        return null;
    }

    /**
     * A routing worker whose every connection is one in-memory catalog.
     *
     * <p>{@code openConnection} is the runnable's single connection seam: the
     * constructor's system connection, the {@code CREATE DATABASE} bootstrap
     * and the per-database connection all come through it. The constructor runs
     * before the field below is assigned, so that one attempt gets {@code null}
     * -- which is what an unreachable server produces and is never used here.</p>
     */
    private static final class CatalogWorker extends ClickHouseBatchRunnable {

        private final Connection connection;

        CatalogWorker(LinkedBlockingQueue<RoutedBatch> queue, ClickHouseSinkConnectorConfig config,
                      Connection connection) {
            super(queue, 0, config, new HashMap<>());
            this.connection = connection;
        }

        @Override
        Connection openConnection(String jdbcUrl, String databaseName) {
            return this.connection;
        }
    }

    /** Counts what the connector told Debezium about the batch. */
    private static final class CountingCommitter implements DebeziumEngine.RecordCommitter {

        private final AtomicInteger processed = new AtomicInteger();
        private final AtomicInteger batchesFinished = new AtomicInteger();

        @Override
        public void markProcessed(Object record) {
            this.processed.incrementAndGet();
        }

        @Override
        public void markBatchFinished() {
            this.batchesFinished.incrementAndGet();
        }

        @Override
        public void markProcessed(Object record, DebeziumEngine.Offsets offsets) {
            this.processed.incrementAndGet();
        }

        @Override
        public DebeziumEngine.Offsets buildOffsets() {
            return null;
        }
    }

    private static ClickHouseSinkConnectorConfig config(boolean schemaEvolution) {
        Map<String, String> props = new HashMap<>();
        props.put("clickhouse.server.url", "127.0.0.1");
        props.put("clickhouse.server.port", String.valueOf(UNREACHABLE_PORT));
        props.put("clickhouse.server.user", "default");
        props.put("clickhouse.server.password", "");
        props.put("clickhouse.server.database", "testdb");
        // The scenario behind the defect: the user manages their own schemas, so
        // a column missing from ClickHouse is never created for them.
        props.put("auto.create.tables", "false");
        props.put("single.threaded", "true");
        props.put("connection.pool.disable", "true");
        props.put("errors.max.retries", "1");
        props.put("buffer.flush.time.ms", "1");
        props.put("batch.retry.backoff.initial.ms", "1");
        props.put("batch.retry.backoff.max.ms", "2");
        props.put("schema.evolution", Boolean.toString(schemaEvolution));
        // Naming the sink connector class makes ConnectorType answer KAFKA, so
        // the offset-storage database is not created on this no-server config.
        props.put("connector.class",
                "com.altinity.clickhouse.sink.connector.ClickHouseSinkConnector");
        ClickHouseSinkConnectorConfig.setDefaultValues(props);
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    private static ClickHouseSinkConnectorConfig config() {
        return config(false);
    }

    /** A database name no other test (or earlier run in this JVM) has used. */
    private static String uniqueDatabase(String tag) {
        return "mtc_" + tag + "_" + Long.toUnsignedString(UNIQUE.incrementAndGet());
    }

    private static String topic(String database) {
        return "SERVER5432." + database + ".orders";
    }

    private static ClickHouseStruct record(String topicName, String database, long offset,
                                           CountingCommitter committer, boolean lastInBatch) {
        Struct row = new Struct(ROW_SCHEMA)
                .put("id", (int) offset)
                .put(COLUMN, "row" + offset);
        ClickHouseStruct chStruct = new ClickHouseStruct(offset, topicName, null, 0,
                System.currentTimeMillis(), null, row, null,
                ClickHouseConverter.CDC_OPERATION.CREATE);
        chStruct.setDatabase(database);
        chStruct.setCommitter(committer);
        chStruct.setSourceRecord((ChangeEvent<SourceRecord, SourceRecord>) null);
        chStruct.setLastRecordInBatch(lastInBatch);
        return chStruct;
    }

    private static List<ClickHouseStruct> batchOf(String topicName, String database,
                                                  CountingCommitter committer) {
        List<ClickHouseStruct> batch = new ArrayList<>();
        batch.add(record(topicName, database, 1L, committer, false));
        batch.add(record(topicName, database, 2L, committer, true));
        return batch;
    }

    /** A routing worker holding one queued group, ready for {@code run()}. */
    private static ClickHouseBatchRunnable worker(ClickHouseSinkConnectorConfig config,
                                                  Connection connection,
                                                  List<ClickHouseStruct> batch) {
        LinkedBlockingQueue<RoutedBatch> queue = new LinkedBlockingQueue<>();
        queue.add(new RoutedBatch(batch, 0, "orders", 1L));
        return new CatalogWorker(queue, config, connection);
    }

    /**
     * A batch as one scheduled tick of the routing worker sees it: the worker
     * takes the group off its queue, writes it, and stops on a fatal
     * classification.
     */
    private static Throwable runWorker(ClickHouseSinkConnectorConfig config,
                                       Connection connection,
                                       List<ClickHouseStruct> batch) {
        Throwable thrown = null;
        try {
            worker(config, connection, batch).run();
        } catch (Throwable e) {
            thrown = e;
        }
        return thrown;
    }

    /** Whether {@code expected} appears in {@code failure}'s cause chain, by identity. */
    private static boolean causedBy(Throwable failure, Throwable expected) {
        List<Throwable> seen = new ArrayList<>();
        for (Throwable t = failure; t != null && !seen.contains(t); t = t.getCause()) {
            if (t == expected) {
                return true;
            }
            seen.add(t);
        }
        return false;
    }

    /** The first cause of {@code failure} that is an instance of {@code type}, or null. */
    private static Throwable causeOf(Throwable failure, Class<? extends Throwable> type) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return t;
            }
        }
        return null;
    }

    /**
     * {@code ClickHouseBatchWriter} keeps its per-database connections private
     * and takes no connection argument, so the only way to hand it one without
     * a server is its connection map.
     */
    private static void injectConnection(ClickHouseBatchWriter writer, String database,
                                         Connection connection) throws Exception {
        Field field = ClickHouseBatchWriter.class.getDeclaredField("databaseToConnectionMap");
        field.setAccessible(true);
        Map<String, Connection> connections = new HashMap<>();
        connections.put(database, connection);
        field.set(writer, connections);
    }

    // ---- Positively absent column: terminal on both engines ----

    @Test
    @DisplayName("The routing worker stops with a fatal error when the catalog reports the column absent")
    public void runnableStopsTheWorkerWhenTheCatalogReportsTheColumnAbsent() {
        String database = uniqueDatabase("routing");
        String topicName = topic(database);
        Catalog catalog = new Catalog(database);
        // The table genuinely lacks the column: no system.columns row at all.
        catalog.remove(COLUMN);
        CountingCommitter committer = new CountingCommitter();

        Throwable thrown = runWorker(config(), catalog.connection(),
                batchOf(topicName, database, committer));

        assertNotNull(thrown,
                "a batch whose target column the catalog reports absent must fail loudly; a retry "
                        + "rewrites nothing and the offset never advances");
        Throwable cause = causeOf(thrown, MissingTargetColumnException.class);
        assertNotNull(cause, "expected MissingTargetColumnException in the cause chain, got "
                + thrown.getClass().getName() + ": " + thrown.getMessage());
        String message = cause.getMessage();
        assertTrue(message.contains(COLUMN), "the failure must name the column, got: " + message);
        assertTrue(message.contains(database + ".orders"),
                "the failure must name the table, got: " + message);
        assertTrue(message.contains("schema.evolution"),
                "the failure must name the remedy, got: " + message);
        assertEquals("Fatal ClickHouse error, stopping task", thrown.getMessage(),
                "the worker must classify the cause FATAL and rethrow with its own marker");
        assertEquals(ClickHouseErrorClassifier.ErrorCategory.FATAL,
                ClickHouseErrorClassifier.classify((Exception) cause),
                "a positively absent column carries no ClickHouse error code; without the terminal "
                        + "type registration it classifies UNKNOWN and the task retries it forever");
        assertEquals(0, committer.processed.get(),
                "no record may be acknowledged when the batch was never written");
        assertEquals(0, committer.batchesFinished.get(),
                "the batch must not be marked finished, or a later batch commits past its records");
    }

    @Test
    @DisplayName("The single-threaded writer carries the absent column as the cause of the batch failure")
    public void writerCarriesTheAbsentColumnAsTheCauseOfTheBatchFailure() throws Exception {
        String database = uniqueDatabase("writer");
        String topicName = topic(database);
        Catalog catalog = new Catalog(database);
        catalog.remove(COLUMN);
        ClickHouseBatchWriter writer = new ClickHouseBatchWriter(config(), new HashMap<>());
        injectConnection(writer, database, catalog.connection());
        CountingCommitter committer = new CountingCommitter();

        Throwable thrown = null;
        try {
            writer.persistRecords(batchOf(topicName, database, committer));
        } catch (RuntimeException e) {
            thrown = e;
        }

        assertNotNull(thrown,
                "persistRecords returned normally for a batch it never wrote: the caller cannot "
                        + "tell, so the offset advances past records that never reached ClickHouse");
        assertTrue(thrown instanceof ClickHouseBatchWriter.BatchPersistenceException,
                "the failure must be reported as a batch persistence failure, got "
                        + thrown.getClass().getName());
        Throwable cause = causeOf(thrown, MissingTargetColumnException.class);
        assertNotNull(cause, "the batch failure must keep the absent column as a cause; the "
                + "classifier reads the cause chain and without it the column is invisible");
        assertEquals(ClickHouseErrorClassifier.ErrorCategory.FATAL,
                ClickHouseErrorClassifier.classify((Exception) thrown),
                "the terminal type must be found through the wrapper");
        assertEquals(0, committer.processed.get(),
                "no record may be acknowledged when the batch was never written");
        assertEquals(0, committer.batchesFinished.get(),
                "the batch must not be marked finished when it was never written");
    }

    // ---- An inconclusive catalog read: retriable on both engines ----

    @Test
    @DisplayName("A catalog probe refused with a retriable code stays retriable and does not stop the worker")
    public void refusedCatalogProbeStaysRetriable() throws Exception {
        String database = uniqueDatabase("probe202");
        String topicName = topic(database);
        Catalog catalog = new Catalog(database);
        catalog.remove(COLUMN);
        catalog.kindProbeFailsFrom = 1;
        catalog.kindProbeFailure = new SQLException(
                "Code: 202. DB::Exception: Too many simultaneous queries for user");
        CountingCommitter committer = new CountingCommitter();
        List<ClickHouseStruct> batch = batchOf(topicName, database, committer);

        Exception direct = null;
        try {
            worker(config(), catalog.connection(), batch)
                    .processRecordsByTopic(topicName, batch);
        } catch (Exception e) {
            direct = e;
        }
        assertNotNull(direct, "the batch must fail, never continue on a stale column map");
        assertNull(causeOf(direct, MissingTargetColumnException.class),
                "a catalog that could not answer must never be reported as a column only a "
                        + "schema change can fix: " + direct);
        assertNotNull(causeOf(direct, StaleSchemaCacheException.class),
                "expected StaleSchemaCacheException, got " + direct.getClass().getName());
        assertFalse(ClickHouseErrorClassifier.classify(direct)
                        == ClickHouseErrorClassifier.ErrorCategory.FATAL,
                "a refused metadata read clears on its own; classifying it FATAL would stop a "
                        + "healthy connector on a busy server");

        // The engine must retry, not stop: run() classifies, backs off and
        // returns, leaving the batch outstanding for the next tick.
        Throwable stopped = runWorker(config(), catalog.connection(),
                batchOf(topicName, database, committer));
        assertNull(stopped,
                "a retriable classification must not stop the worker, got: " + stopped);
        assertEquals(0, committer.processed.get(), "nothing may be acknowledged");
        assertEquals(0, committer.batchesFinished.get(), "no offset may flush past the batch");
    }

    @Test
    @DisplayName("A catalog probe that times out stays retriable, keeping the socket failure as its cause")
    public void timedOutCatalogProbeStaysRetriable() {
        String database = uniqueDatabase("probeTimeout");
        String topicName = topic(database);
        Catalog catalog = new Catalog(database);
        catalog.remove(COLUMN);
        catalog.kindProbeFailsFrom = 1;
        catalog.kindProbeFailure = new SQLException("metadata read timed out",
                new SocketTimeoutException("Read timed out"));
        CountingCommitter committer = new CountingCommitter();
        List<ClickHouseStruct> batch = batchOf(topicName, database, committer);

        Throwable thrown = null;
        try {
            worker(config(), catalog.connection(), batch)
                    .processRecordsByTopic(topicName, batch);
        } catch (Exception e) {
            thrown = e;
        }

        assertNotNull(thrown, "the batch must fail, never continue on a stale column map");
        assertNull(causeOf(thrown, MissingTargetColumnException.class),
                "a socket timeout says nothing about the column: " + thrown);
        assertNotNull(causeOf(thrown, StaleSchemaCacheException.class),
                "expected StaleSchemaCacheException, got " + thrown.getClass().getName());
        assertNotNull(causeOf(thrown, SocketTimeoutException.class),
                "the socket failure must survive as a cause so the retry is attributable");
        assertEquals(0, committer.processed.get(), "nothing may be acknowledged");
    }

    // ---- schema.evolution=true: the automatic ADD COLUMN ----

    @Test
    @DisplayName("schema.evolution with a timed-out ADD COLUMN stays retriable")
    public void timedOutSchemaEvolutionStaysRetriable() {
        String database = uniqueDatabase("evolveTimeout");
        String topicName = topic(database);
        Catalog catalog = new Catalog(database);
        catalog.remove(COLUMN);
        SQLException timeout = new SQLException(
                "Code: 159. DB::Exception: Timeout exceeded: elapsed 180 seconds");
        catalog.alterFailure = timeout;
        CountingCommitter committer = new CountingCommitter();
        List<ClickHouseStruct> batch = batchOf(topicName, database, committer);

        Throwable thrown = null;
        try {
            worker(config(true), catalog.connection(), batch)
                    .processRecordsByTopic(topicName, batch);
        } catch (Exception e) {
            thrown = e;
        }

        assertNotNull(thrown, "the batch must fail when the column is still absent");
        assertFalse(catalog.ddl.isEmpty(), "the automatic ADD COLUMN must have been attempted");
        assertNull(causeOf(thrown, MissingTargetColumnException.class),
                "a timed-out ALTER may well succeed on the next attempt: " + thrown);
        Throwable stale = causeOf(thrown, StaleSchemaCacheException.class);
        assertNotNull(stale, "expected StaleSchemaCacheException, got " + thrown.getClass().getName());
        assertTrue(causedBy(stale, timeout),
                "the timed-out ALTER must be preserved in the cause chain so the operator sees "
                        + "the server error behind the retry, got: " + stale.getCause());
        assertEquals(ClickHouseErrorClassifier.ErrorCategory.RETRIABLE,
                ClickHouseErrorClassifier.classify((Exception) thrown),
                "code 159 is retriable; the retry must be allowed to clear it");
        assertEquals(0, committer.processed.get(), "nothing may be acknowledged");
    }

    @Test
    @DisplayName("schema.evolution with a denied ADD COLUMN fails terminally, keeping the server's refusal")
    public void deniedSchemaEvolutionIsTerminal() {
        String database = uniqueDatabase("evolveDenied");
        String topicName = topic(database);
        Catalog catalog = new Catalog(database);
        catalog.remove(COLUMN);
        SQLException denied = new SQLException(
                "Code: 497. DB::Exception: Not enough privileges. To execute this query, it's "
                        + "necessary to have the grant ALTER ADD COLUMN ON db.orders. "
                        + "(ACCESS_DENIED)");
        catalog.alterFailure = denied;
        CountingCommitter committer = new CountingCommitter();
        List<ClickHouseStruct> batch = batchOf(topicName, database, committer);

        Throwable thrown = null;
        try {
            worker(config(true), catalog.connection(), batch)
                    .processRecordsByTopic(topicName, batch);
        } catch (Exception e) {
            thrown = e;
        }

        assertNotNull(thrown, "the batch must fail loudly");
        Throwable cause = causeOf(thrown, MissingTargetColumnException.class);
        assertNotNull(cause, "an ACCESS_DENIED cannot clear without an operator: expected "
                + "MissingTargetColumnException, got " + thrown);
        assertEquals(denied, cause.getCause(),
                "the server's refusal must be preserved so the operator sees the missing grant");
        assertEquals(ClickHouseErrorClassifier.ErrorCategory.FATAL,
                ClickHouseErrorClassifier.classify((Exception) thrown),
                "a denied ADD COLUMN needs a grant, not another attempt");
        assertEquals(0, committer.processed.get(), "nothing may be acknowledged");
    }

    @Test
    @DisplayName("schema.evolution with an empty re-read after the ADD COLUMN stays retriable")
    public void emptyReReadAfterSchemaEvolutionStaysRetriable() {
        String database = uniqueDatabase("evolveEmpty");
        String topicName = topic(database);
        Catalog catalog = new Catalog(database);
        catalog.remove(COLUMN);
        // The staleness re-read answers; the read after the ALTER returns no
        // rows at all, so the ALTER's effect cannot be confirmed.
        catalog.listingEmptiesFrom = 2;
        CountingCommitter committer = new CountingCommitter();
        List<ClickHouseStruct> batch = batchOf(topicName, database, committer);

        Throwable thrown = null;
        try {
            worker(config(true), catalog.connection(), batch)
                    .processRecordsByTopic(topicName, batch);
        } catch (Exception e) {
            thrown = e;
        }

        assertNotNull(thrown, "the batch must fail when the column list cannot confirm the ALTER");
        assertNull(causeOf(thrown, MissingTargetColumnException.class),
                "an empty listing is not evidence that the column is absent: " + thrown);
        assertNotNull(causeOf(thrown, StaleSchemaCacheException.class),
                "expected StaleSchemaCacheException, got " + thrown.getClass().getName());
        assertFalse(ClickHouseErrorClassifier.classify((Exception) thrown)
                        == ClickHouseErrorClassifier.ErrorCategory.FATAL,
                "an unread catalog must not stop the worker");
        assertEquals(0, committer.processed.get(), "nothing may be acknowledged");
    }

    // ---- MATERIALIZED: the conversion to DEFAULT ----

    @Test
    @DisplayName("A MATERIALIZED column whose conversion probe timed out stays retriable")
    public void timedOutMaterializedConversionStaysRetriable() {
        String database = uniqueDatabase("matTimeout");
        String topicName = topic(database);
        Catalog catalog = new Catalog(database);
        catalog.column(COLUMN, "String", "MATERIALIZED");
        // The caller's own kind read answers MATERIALIZED; enforcement's
        // re-read is the one the fake refuses.
        catalog.kindProbeFailsFrom = 2;
        catalog.kindProbeFailure = new SQLException(
                "Code: 159. DB::Exception: Timeout exceeded: elapsed 180 seconds");
        CountingCommitter committer = new CountingCommitter();
        List<ClickHouseStruct> batch = batchOf(topicName, database, committer);

        Throwable thrown = null;
        try {
            worker(config(), catalog.connection(), batch)
                    .processRecordsByTopic(topicName, batch);
        } catch (Exception e) {
            thrown = e;
        }

        assertNotNull(thrown, "the batch must fail while the column shadows the source value");
        assertNull(causeOf(thrown, MissingTargetColumnException.class),
                "a probe that did not answer says nothing about the column: " + thrown);
        assertNotNull(causeOf(thrown, StaleSchemaCacheException.class),
                "expected StaleSchemaCacheException, got " + thrown.getClass().getName());
        assertEquals(0, committer.processed.get(), "nothing may be acknowledged");
    }

    @Test
    @DisplayName("A MATERIALIZED column whose conversion was denied fails terminally")
    public void deniedMaterializedConversionIsTerminal() {
        String database = uniqueDatabase("matDenied");
        String topicName = topic(database);
        Catalog catalog = new Catalog(database);
        catalog.column(COLUMN, "String", "MATERIALIZED");
        catalog.alterFailure = new SQLException(
                "Code: 497. DB::Exception: Not enough privileges. To execute this query, it's "
                        + "necessary to have the grant ALTER MODIFY COLUMN ON db.orders. "
                        + "(ACCESS_DENIED)");
        CountingCommitter committer = new CountingCommitter();
        List<ClickHouseStruct> batch = batchOf(topicName, database, committer);

        Throwable thrown = null;
        try {
            worker(config(), catalog.connection(), batch)
                    .processRecordsByTopic(topicName, batch);
        } catch (Exception e) {
            thrown = e;
        }

        assertNotNull(thrown, "the batch must fail loudly");
        Throwable cause = causeOf(thrown, MissingTargetColumnException.class);
        assertNotNull(cause, "expected MissingTargetColumnException, got " + thrown);
        assertTrue(cause.getMessage().contains("MATERIALIZED"), cause.getMessage());
        assertTrue(cause.getMessage().contains("MODIFY COLUMN"), cause.getMessage());
        assertEquals(ClickHouseErrorClassifier.ErrorCategory.FATAL,
                ClickHouseErrorClassifier.classify((Exception) thrown),
                "a denied MODIFY COLUMN needs a grant, not another attempt");
        assertEquals(0, committer.processed.get(), "nothing may be acknowledged");
    }

    // ---- A transient refusal that clears on the retry ----

    /**
     * The strict statement reports the OUTCOME, not the history: a refusal the
     * retry recovered from must not be thrown once the retry succeeded.
     */
    @Test
    @DisplayName("A strict statement that fails once with a retryable code and succeeds on the retry returns cleanly")
    public void strictStatementThatRecoversOnARetryReturnsCleanly() throws Exception {
        String database = uniqueDatabase("retry");
        Catalog catalog = new Catalog(database);
        String alter = "ALTER TABLE `" + database + "`.`orders` ADD COLUMN c Int32";
        catalog.alterFailure = new SQLException(
                "Code: 202. DB::Exception: Too many simultaneous queries for user");
        catalog.alterFailuresRemaining = 1;
        DBMetadata metadata = new DBMetadata(config());
        DBMetadata.setMaxRetries(2);

        String result = null;
        try {
            result = metadata.executeSystemQueryOrThrow(catalog.connection(), alter);
        } catch (SQLException e) {
            throw new AssertionError("the statement ran on its second attempt, so the failure "
                    + "the first one reported is not its outcome; executeSystemQueryOrThrow "
                    + "reported the abandoned attempt instead: " + e, e);
        }
        assertNull(result, "a DDL returns no rows");
        assertEquals(2, catalog.ddl.size(),
                "the statement must have been attempted twice: " + catalog.ddl);
    }

    /**
     * The conversion the strict statement exists for: the ALTER is refused once
     * by a busy server, accepted on the retry, and the column reads back as
     * DEFAULT. The batch must be written, not failed as an unconvertible column.
     */
    @Test
    @DisplayName("A conversion whose ALTER clears on the retry confirms DEFAULT and reports the column writable")
    public void conversionWhoseAlterClearsOnTheRetryIsConfirmedAndWritable() throws Exception {
        String database = uniqueDatabase("retryConvert");
        Catalog catalog = new Catalog(database);
        catalog.column(COLUMN, "String", "MATERIALIZED");
        catalog.alterFailure = new SQLException(
                "Code: 202. DB::Exception: Too many simultaneous queries for user");
        catalog.alterFailuresRemaining = 1;
        DBMetadata metadata = new DBMetadata(config());
        DBMetadata.setMaxRetries(2);

        boolean writable;
        try {
            writable = metadata.makeColumnWritableOrThrow("orders", database, COLUMN,
                    "String", catalog.connection());
        } catch (SQLException e) {
            throw new AssertionError("the ALTER recovered on its second attempt, so the column "
                    + "is writable; the conversion reported the abandoned attempt instead: " + e, e);
        }

        assertTrue(writable,
                "the conversion took effect: the retry was accepted and default_kind reads "
                        + "back DEFAULT");
        assertEquals(2, catalog.ddl.size(),
                "one refused attempt and one accepted one: " + catalog.ddl);
        assertEquals("DEFAULT", catalog.columnKind(COLUMN),
                "the column must be stored, not computed");
    }

    @Test
    @DisplayName("A MATERIALIZED column that reads back unchanged after the conversion fails terminally")
    public void ineffectiveMaterializedConversionIsTerminal() {
        String database = uniqueDatabase("matNoEffect");
        String topicName = topic(database);
        Catalog catalog = new Catalog(database);
        catalog.column(COLUMN, "String", "MATERIALIZED");
        catalog.modifyHasNoEffect = true;
        CountingCommitter committer = new CountingCommitter();
        List<ClickHouseStruct> batch = batchOf(topicName, database, committer);

        Throwable thrown = null;
        try {
            worker(config(), catalog.connection(), batch)
                    .processRecordsByTopic(topicName, batch);
        } catch (Exception e) {
            thrown = e;
        }

        assertNotNull(thrown, "the batch must fail while the column shadows the source value");
        Throwable cause = causeOf(thrown, MissingTargetColumnException.class);
        assertNotNull(cause, "an ALTER that changed nothing is a deterministic refusal: "
                + "expected MissingTargetColumnException, got " + thrown);
        assertEquals(ClickHouseErrorClassifier.ErrorCategory.FATAL,
                ClickHouseErrorClassifier.classify((Exception) thrown),
                "retrying an ALTER with no effect repeats it forever");
        assertEquals(0, committer.processed.get(), "nothing may be acknowledged");
    }
}
