package com.altinity.clickhouse.sink.connector.executor;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.db.CacheInvalidationManager;
import com.altinity.clickhouse.sink.connector.db.DBMetadata;
import com.altinity.clickhouse.sink.connector.db.DbWriter;
import com.altinity.clickhouse.sink.connector.db.HikariDbSource;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies both batch engines ({@link ClickHouseBatchRunnable} and
 * {@link ClickHouseBatchWriter}) auto-create a positively missing target table
 * and refresh writer metadata when a cached {@link DbWriter} is unresolved and
 * {@code auto.create.tables=true} (for example during an incremental snapshot).
 */
public class IncrementalSnapshotAutoCreateBatchTest {

    private static final AtomicLong UNIQUE = new AtomicLong();

    private static final Schema ROW_SCHEMA = SchemaBuilder.struct()
            .field("id", Schema.INT32_SCHEMA)
            .field("val", Schema.STRING_SCHEMA)
            .build();

    private static final Schema KEY_SCHEMA = SchemaBuilder.struct()
            .field("id", Schema.INT32_SCHEMA)
            .build();

    private static final String[][] TABLE_COLUMNS = new String[][]{
            new String[]{"id", "Int32"},
            new String[]{"val", "String"},
            new String[]{"_version", "UInt64"},
            new String[]{"is_deleted", "UInt8"}
    };

    @BeforeEach
    public void setUp() {
        DBMetadata.setMaxRetries(1);
        HikariDbSource.close();
        CacheInvalidationManager.getInstance().clearAll();
    }

    @AfterEach
    public void tearDown() {
        DBMetadata.setMaxRetries(10);
        HikariDbSource.close();
        CacheInvalidationManager.getInstance().clearAll();
    }

    private static String uniqueDatabase(String tag) {
        return "inc_auto_" + tag + "_" + Long.toUnsignedString(UNIQUE.incrementAndGet());
    }

    private static ClickHouseSinkConnectorConfig config(String database) {
        Map<String, String> props = new HashMap<>();
        props.put("clickhouse.server.url", "127.0.0.1");
        props.put("clickhouse.server.port", "1");
        props.put("clickhouse.server.user", "default");
        props.put("clickhouse.server.password", "");
        props.put("clickhouse.server.database", database);
        props.put("auto.create.tables", "true");
        props.put("auto.create.tables.replicated", "false");
        props.put("single.threaded", "true");
        props.put("connection.pool.disable", "true");
        props.put("errors.max.retries", "1");
        props.put("connector.class",
                "com.altinity.clickhouse.sink.connector.ClickHouseSinkConnector");
        ClickHouseSinkConnectorConfig.setDefaultValues(props);
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    private static ClickHouseStruct snapshotRecord(String topic, String database,
                                                   CountingCommitter committer) {
        Struct key = new Struct(KEY_SCHEMA).put("id", 1);
        Struct after = new Struct(ROW_SCHEMA).put("id", 1).put("val", "snap");
        ClickHouseStruct record = new ClickHouseStruct(
                1L, topic, key, 0, 1760000000000L, null, after, null,
                ClickHouseConverter.CDC_OPERATION.READ);
        record.setDatabase(database);
        record.setPrimaryKey(new ArrayList<>(Collections.singletonList("id")));
        record.setSequenceNumber(100L);
        record.calculateVersion(false);
        record.setCommitter(committer);
        record.setSourceRecord((ChangeEvent<SourceRecord, SourceRecord>) null);
        record.setLastRecordInBatch(true);
        return record;
    }

    private static final class FakeCatalog {
        private final String database;
        volatile boolean tableExists;
        final AtomicInteger createTableAttempts = new AtomicInteger();
        final AtomicInteger executeBatchCalls = new AtomicInteger();

        FakeCatalog(String database) {
            this.database = database;
        }

        private ResultSet answer(String sql) throws SQLException {
            String normalized = sql.toLowerCase(Locale.ROOT);
            if (normalized.contains("version()")) {
                return rows(new String[]{"25.6.5.41"});
            }
            if (normalized.contains("is_in_sorting_key")) {
                return tableExists ? rows(new String[]{"id"}) : rows();
            }
            if (normalized.contains("system.databases")) {
                return rows(new String[]{database});
            }
            if (normalized.contains("engine_full")) {
                return tableExists ? rows(new String[]{"ReplacingMergeTree(_version, is_deleted)"}) : rows();
            }
            if (normalized.contains("count()")) {
                return rows(new String[]{tableExists ? "1" : "0"});
            }
            if (normalized.contains("system.columns")) {
                return tableExists ? rows(TABLE_COLUMNS) : rows();
            }
            if (normalized.startsWith("show create table")) {
                if (!tableExists) {
                    throw new SQLException(
                            "Code: 390. DB::Exception: Table doesn't exist. (CANNOT_GET_CREATE_TABLE_QUERY)");
                }
                return rows(new String[]{"CREATE TABLE " + database
                        + ".orders (id Int32, val String, _version UInt64, is_deleted UInt8) "
                        + "ENGINE = ReplacingMergeTree(_version, is_deleted) ORDER BY id"});
            }
            return rows();
        }

        private boolean handleExecute(String sql) {
            if (sql != null && sql.toLowerCase(Locale.ROOT).startsWith("create table")) {
                createTableAttempts.incrementAndGet();
                tableExists = true;
            }
            return false;
        }

        Connection connection() {
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "createStatement":
                                return statement(false, null);
                            case "prepareStatement":
                                return statement(true, (String) args[0]);
                            case "isClosed":
                                return false;
                            case "isValid":
                                return true;
                            case "getAutoCommit":
                                return true;
                            case "close":
                            case "setAutoCommit":
                            case "commit":
                            case "rollback":
                                return null;
                            case "toString":
                                return "inc-auto-connection";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }

        private Object statement(boolean prepared, String boundSql) {
            ResultSet[] lastResult = new ResultSet[1];
            InvocationHandler handler = (proxy, method, args) -> {
                switch (method.getName()) {
                    case "executeQuery":
                        lastResult[0] = answer(args != null && args.length > 0 ? (String) args[0] : boundSql);
                        return lastResult[0];
                    case "execute": {
                        String sql = args != null && args.length > 0 && args[0] instanceof String
                                ? (String) args[0] : boundSql;
                        String normalized = sql == null ? "" : sql.trim().toLowerCase(Locale.ROOT);
                        if (normalized.startsWith("select") || normalized.startsWith("show")) {
                            lastResult[0] = answer(sql);
                            return true;
                        }
                        lastResult[0] = null;
                        return handleExecute(sql);
                    }
                    case "getResultSet":
                        return lastResult[0];
                    case "executeUpdate":
                        handleExecute(args != null && args.length > 0 && args[0] instanceof String
                                ? (String) args[0] : boundSql);
                        return 0;
                    case "executeBatch":
                        executeBatchCalls.incrementAndGet();
                        return new int[]{1};
                    case "close":
                    case "setObject":
                    case "setInt":
                    case "setLong":
                    case "setString":
                    case "setByte":
                    case "setShort":
                    case "setNull":
                    case "addBatch":
                    case "clearBatch":
                        return null;
                    case "toString":
                        return "inc-auto-statement";
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    default:
                        return defaultValue(method.getReturnType());
                }
            };
            Class<?> type = prepared ? PreparedStatement.class : Statement.class;
            return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
        }

        private static ResultSet rows(String[]... data) {
            int[] cursor = {-1};
            return (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "next":
                                return ++cursor[0] < data.length;
                            case "getString":
                                if (args[0] instanceof Integer) {
                                    return data[cursor[0]][(Integer) args[0] - 1];
                                }
                                if ("name".equals(args[0])) {
                                    return data[cursor[0]][0];
                                }
                                if ("type".equals(args[0])) {
                                    return data[cursor[0]][1];
                                }
                                return "";
                            case "getLong":
                                return Long.parseLong(data[cursor[0]][0]);
                            case "getInt":
                                return Integer.parseInt(data[cursor[0]][0]);
                            case "close":
                                return null;
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }

        private static Object defaultValue(Class<?> returnType) {
            if (!returnType.isPrimitive()) {
                return null;
            }
            if (returnType == boolean.class) {
                return false;
            }
            if (returnType == int.class) {
                return 0;
            }
            if (returnType == long.class) {
                return 0L;
            }
            return 0;
        }
    }

    private static final class CatalogWorker extends ClickHouseBatchRunnable {
        private final Connection connection;

        CatalogWorker(ClickHouseSinkConnectorConfig config, Connection connection) {
            super(new LinkedBlockingQueue<>(), config, new HashMap<>());
            this.connection = connection;
        }

        @Override
        Connection openConnection(String jdbcUrl, String databaseName) {
            return this.connection;
        }
    }

    private static final class CountingCommitter implements DebeziumEngine.RecordCommitter {
        final AtomicInteger processed = new AtomicInteger();
        final AtomicInteger batchesFinished = new AtomicInteger();

        @Override
        public void markProcessed(Object record) {
            processed.incrementAndGet();
        }

        @Override
        public void markProcessed(Object record, DebeziumEngine.Offsets sourceOffsets) {
            processed.incrementAndGet();
        }

        @Override
        public void markBatchFinished() {
            batchesFinished.incrementAndGet();
        }

        @Override
        public DebeziumEngine.Offsets buildOffsets() {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static void injectWriter(Object target, Class<?> type, String topic, DbWriter writer)
            throws Exception {
        Field field = type.getDeclaredField("topicToDbWriterMap");
        field.setAccessible(true);
        Map<String, DbWriter> map = (Map<String, DbWriter>) field.get(target);
        map.put(topic, writer);
    }

    private static void injectConnection(ClickHouseBatchWriter target, String database,
                                         Connection connection) throws Exception {
        Field field = ClickHouseBatchWriter.class.getDeclaredField("databaseToConnectionMap");
        field.setAccessible(true);
        Map<String, Connection> connections = new HashMap<>();
        connections.put(database, connection);
        field.set(target, connections);
    }

    @Test
    @DisplayName("ClickHouseBatchRunnable auto-creates a missing table for a cached unresolved writer")
    public void runnableAutoCreatesMissingTableForCachedUnresolvedWriter() throws Exception {
        String database = uniqueDatabase("runnable");
        String table = "orders";
        String topic = "SERVER5432." + database + "." + table;
        ClickHouseSinkConnectorConfig cfg = config(database);
        FakeCatalog catalog = new FakeCatalog(database);
        Connection conn = catalog.connection();

        DbWriter cached = new DbWriter("127.0.0.1", 1, database, table, "default", "", cfg, null, conn);
        assertFalse(cached.wasTableMetaDataRetrieved(), "precondition: cached writer is unresolved");

        CatalogWorker worker = new CatalogWorker(cfg, conn);
        injectWriter(worker, ClickHouseBatchRunnable.class, topic, cached);

        CountingCommitter committer = new CountingCommitter();
        List<ClickHouseStruct> batch = Collections.singletonList(snapshotRecord(topic, database, committer));

        boolean ok = worker.processRecordsByTopic(topic, batch);

        assertTrue(ok, "batch should succeed after auto-creating the missing table");
        assertEquals(1, catalog.createTableAttempts.get(),
                "runnable must auto-create the missing table when auto.create.tables=true");
        assertTrue(cached.wasTableMetaDataRetrieved(),
                "cached writer metadata must be refreshed after auto-create");
        assertEquals(1, catalog.executeBatchCalls.get(),
                "batch insert must execute once the table exists");
    }

    @Test
    @DisplayName("ClickHouseBatchWriter auto-creates a missing table for a cached unresolved writer")
    public void writerAutoCreatesMissingTableForCachedUnresolvedWriter() throws Exception {
        String database = uniqueDatabase("writer");
        String table = "orders";
        String topic = "SERVER5432." + database + "." + table;
        ClickHouseSinkConnectorConfig cfg = config(database);
        FakeCatalog catalog = new FakeCatalog(database);
        Connection conn = catalog.connection();

        DbWriter cached = new DbWriter("127.0.0.1", 1, database, table, "default", "", cfg, null, conn);
        assertFalse(cached.wasTableMetaDataRetrieved(), "precondition: cached writer is unresolved");

        ClickHouseBatchWriter batchWriter = new ClickHouseBatchWriter(cfg, new HashMap<>());
        injectConnection(batchWriter, database, conn);
        injectWriter(batchWriter, ClickHouseBatchWriter.class, topic, cached);

        CountingCommitter committer = new CountingCommitter();
        List<ClickHouseStruct> batch = Collections.singletonList(snapshotRecord(topic, database, committer));

        batchWriter.persistRecords(batch);

        assertEquals(1, catalog.createTableAttempts.get(),
                "single-threaded writer must auto-create the missing table when auto.create.tables=true");
        assertTrue(cached.wasTableMetaDataRetrieved(),
                "cached writer metadata must be refreshed after auto-create");
        assertEquals(1, catalog.executeBatchCalls.get(),
                "batch insert must execute once the table exists");
    }
}
