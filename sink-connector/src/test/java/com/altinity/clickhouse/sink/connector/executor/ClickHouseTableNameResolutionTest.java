package com.altinity.clickhouse.sink.connector.executor;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.db.DbWriter;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import com.altinity.clickhouse.sink.connector.model.SinkRecordColumns;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that table names containing spaces (which Debezium sanitizes to
 * underscores in topic names) resolve to the exact source.table name across
 * ClickHouseStruct, ClickHouseBatchRunnable, and ClickHouseBatchWriter, while
 * keeping explicit topic2table overrides authoritative and preventing
 * writer-cache or batch-run collisions between tables that share a topic.
 */
public class ClickHouseTableNameResolutionTest {

    private static final String TOPIC = "embedded.shop_db.order_items";
    private static final String DB_NAME = "shop_db";
    private static final String SPACED_TABLE = "order items";
    private static final String UNDERSCORE_TABLE = "order_items";

    private static ClickHouseSinkConnectorConfig createConfig(Map<String, String> customProps) {
        Map<String, String> props = new HashMap<>();
        props.put("clickhouse.server.url", "127.0.0.1");
        props.put("clickhouse.server.port", "8123");
        props.put("clickhouse.server.user", "default");
        props.put("clickhouse.server.password", "");
        props.put("clickhouse.server.database", "default");
        props.put("errors.max.retries", "0");
        if (customProps != null) {
            props.putAll(customProps);
        }
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    private static Map<String, Object> createMetadataWithSource(String db, String table) {
        Schema sourceSchema = SchemaBuilder.struct()
                .field(SinkRecordColumns.DATABASE, Schema.OPTIONAL_STRING_SCHEMA)
                .field(SinkRecordColumns.TABLE, Schema.OPTIONAL_STRING_SCHEMA)
                .field(SinkRecordColumns.TS_MS, Schema.OPTIONAL_INT64_SCHEMA)
                .build();
        Struct source = new Struct(sourceSchema)
                .put(SinkRecordColumns.DATABASE, db)
                .put(SinkRecordColumns.TABLE, table)
                .put(SinkRecordColumns.TS_MS, 1000L);
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(SinkRecordColumns.SOURCE, source);
        metadata.put(SinkRecordColumns.OPERATION, "c");
        return metadata;
    }

    private static ClickHouseStruct structFor(String db, String table, long offset, boolean applied) {
        ClickHouseStruct s = new ClickHouseStruct(
                offset, TOPIC, null, 0, System.currentTimeMillis(), null, null,
                createMetadataWithSource(db, table), ClickHouseConverter.CDC_OPERATION.CREATE);
        s.setAppliedToClickHouse(applied);
        return s;
    }

    private static Object defaultValue(Class<?> returnType) {
        if (returnType == boolean.class) {
            return false;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == long.class) {
            return 0L;
        }
        return null;
    }

    private static Connection emptyStubConnection() {
        ResultSet emptyRs = (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> defaultValue(method.getReturnType()));
        Statement stmt = (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[]{Statement.class},
                (proxy, method, args) -> {
                    if ("executeQuery".equals(method.getName())) {
                        return emptyRs;
                    }
                    return defaultValue(method.getReturnType());
                });
        InvocationHandler handler = (proxy, method, args) -> {
            if ("createStatement".equals(method.getName())) {
                return stmt;
            }
            if ("isClosed".equals(method.getName())) {
                return false;
            }
            if ("toString".equals(method.getName())) {
                return "stub-connection";
            }
            if ("hashCode".equals(method.getName())) {
                return System.identityHashCode(proxy);
            }
            if ("equals".equals(method.getName())) {
                return proxy == args[0];
            }
            return defaultValue(method.getReturnType());
        };
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                handler);
    }

    @Test
    @DisplayName("ClickHouseStruct extracts source.table with spaces and leaves it null when absent")
    public void testClickHouseStructExtractsSourceTable() {
        ClickHouseStruct withSpace = structFor(DB_NAME, SPACED_TABLE, 1L, false);
        assertEquals(DB_NAME, withSpace.getDatabase());
        assertEquals(SPACED_TABLE, withSpace.getTable());

        ClickHouseStruct withNullTable = structFor(DB_NAME, null, 2L, false);
        assertEquals(DB_NAME, withNullTable.getDatabase());
        assertNull(withNullTable.getTable());

        Schema sourceWithoutTable = SchemaBuilder.struct()
                .field(SinkRecordColumns.DATABASE, Schema.OPTIONAL_STRING_SCHEMA)
                .build();
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(SinkRecordColumns.SOURCE, new Struct(sourceWithoutTable)
                .put(SinkRecordColumns.DATABASE, DB_NAME));
        ClickHouseStruct withoutField = new ClickHouseStruct(
                3L, TOPIC, null, 0, System.currentTimeMillis(), null, null,
                metadata, ClickHouseConverter.CDC_OPERATION.CREATE);
        assertNull(withoutField.getTable());
    }

    @Test
    @DisplayName("ClickHouseBatchRunnable.resolveTableName preserves source.table spaces even after getTableFromTopic caches derived name")
    public void testRunnableResolveTableNamePrefersSourceTable() {
        ClickHouseBatchRunnable runnable = new ClickHouseBatchRunnable(
                new LinkedBlockingQueue<>(), createConfig(null), new HashMap<>());
        // Prime the derived topic cache first; it must not shadow source.table.
        assertEquals(UNDERSCORE_TABLE, runnable.getTableFromTopic(TOPIC));

        ClickHouseStruct spaced = structFor(DB_NAME, SPACED_TABLE, 1L, false);
        assertEquals(SPACED_TABLE, runnable.resolveTableName(TOPIC, spaced));

        ClickHouseStruct noTable = structFor(DB_NAME, null, 2L, false);
        assertEquals(UNDERSCORE_TABLE, runnable.resolveTableName(TOPIC, noTable));

        ClickHouseStruct emptyTable = structFor(DB_NAME, "", 3L, false);
        assertEquals(UNDERSCORE_TABLE, runnable.resolveTableName(TOPIC, emptyTable));
    }

    @Test
    @DisplayName("ClickHouseBatchWriter.resolveTableName preserves source.table spaces even after getTableFromTopic caches derived name")
    public void testWriterResolveTableNamePrefersSourceTable() {
        ClickHouseBatchWriter writer = new ClickHouseBatchWriter(createConfig(null), new HashMap<>());
        assertEquals(UNDERSCORE_TABLE, writer.getTableFromTopic(TOPIC));

        ClickHouseStruct spaced = structFor(DB_NAME, SPACED_TABLE, 1L, false);
        assertEquals(SPACED_TABLE, writer.resolveTableName(TOPIC, spaced));

        ClickHouseStruct noTable = structFor(DB_NAME, null, 2L, false);
        assertEquals(UNDERSCORE_TABLE, writer.resolveTableName(TOPIC, noTable));
    }

    @Test
    @DisplayName("resolveTableName applies schema prefix and template to source.table")
    public void testResolveTableNameWithSchemaPrefix() {
        Map<String, String> defaultPrefix = new HashMap<>();
        defaultPrefix.put("clickhouse.table.schema.prefix", "true");

        ClickHouseBatchRunnable runnable = new ClickHouseBatchRunnable(
                new LinkedBlockingQueue<>(), createConfig(defaultPrefix), new HashMap<>());
        ClickHouseBatchWriter writer = new ClickHouseBatchWriter(
                createConfig(defaultPrefix), new HashMap<>());
        ClickHouseStruct spaced = structFor(DB_NAME, SPACED_TABLE, 1L, false);

        assertEquals("__" + DB_NAME + "__" + SPACED_TABLE, runnable.resolveTableName(TOPIC, spaced));
        assertEquals("__" + DB_NAME + "__" + SPACED_TABLE, writer.resolveTableName(TOPIC, spaced));

        Map<String, String> templated = new HashMap<>();
        templated.put("clickhouse.table.schema.prefix", "true");
        templated.put("clickhouse.common.schema.template", "{{ schema }}_");

        ClickHouseBatchRunnable templatedRunnable = new ClickHouseBatchRunnable(
                new LinkedBlockingQueue<>(), createConfig(templated), new HashMap<>());
        ClickHouseBatchWriter templatedWriter = new ClickHouseBatchWriter(
                createConfig(templated), new HashMap<>());

        assertEquals(DB_NAME + "_" + SPACED_TABLE, templatedRunnable.resolveTableName(TOPIC, spaced));
        assertEquals(DB_NAME + "_" + SPACED_TABLE, templatedWriter.resolveTableName(TOPIC, spaced));
    }

    @Test
    @DisplayName("Explicit clickhouse.topic2table.map override wins over source.table")
    public void testExplicitTopic2TableOverrideWins() {
        Map<String, String> overrides = new HashMap<>();
        overrides.put(TOPIC, "custom_orders");

        ClickHouseBatchRunnable runnable = new ClickHouseBatchRunnable(
                new LinkedBlockingQueue<>(), createConfig(null), new HashMap<>(overrides));
        ClickHouseBatchWriter writer = new ClickHouseBatchWriter(
                createConfig(null), new HashMap<>(overrides));
        ClickHouseStruct spaced = structFor(DB_NAME, SPACED_TABLE, 1L, false);

        assertEquals("custom_orders", runnable.resolveTableName(TOPIC, spaced));
        assertEquals("custom_orders", writer.resolveTableName(TOPIC, spaced));
    }

    @Test
    @DisplayName("ClickHouseBatchRunnable splits contiguous runs on colliding tables and stops on first failure")
    public void testRunnableSplitsCollidingTableRunsAndStopsOnFailure() throws Exception {
        List<String> calls = new ArrayList<>();
        Map<TopicPartition, Long> durable = new ConcurrentHashMap<>();
        ClickHouseBatchRunnable runnable = new ClickHouseBatchRunnable(
                new LinkedBlockingQueue<>(), createConfig(null), new HashMap<>(), durable) {
            @Override
            boolean processBatchRecords(List<ClickHouseStruct> records, String topicName,
                                        String tableName, String databaseName,
                                        ClickHouseStruct firstRecord) {
                calls.add(databaseName + "." + tableName + ":" + records.size());
                return !UNDERSCORE_TABLE.equals(tableName);
            }
        };

        List<ClickHouseStruct> batch = Arrays.asList(
                structFor(DB_NAME, SPACED_TABLE, 10L, true),
                structFor(DB_NAME, UNDERSCORE_TABLE, 11L, false),
                structFor(DB_NAME, SPACED_TABLE, 12L, false)
        );
        boolean ok = runnable.processRecordsByTopic(TOPIC, batch);
        assertFalse(ok, "failure on colliding second run must stop the batch");
        assertEquals(Collections.singletonList(DB_NAME + "." + UNDERSCORE_TABLE + ":1"), calls);
        assertEquals(10L, durable.get(new TopicPartition(TOPIC, 0)));

        calls.clear();
        ClickHouseBatchRunnable allOkRunnable = new ClickHouseBatchRunnable(
                new LinkedBlockingQueue<>(), createConfig(null), new HashMap<>()) {
            @Override
            boolean processBatchRecords(List<ClickHouseStruct> records, String topicName,
                                        String tableName, String databaseName,
                                        ClickHouseStruct firstRecord) {
                calls.add(databaseName + "." + tableName + ":" + records.size());
                return true;
            }
        };
        List<ClickHouseStruct> mixed = Arrays.asList(
                structFor(DB_NAME, SPACED_TABLE, 1L, false),
                structFor(DB_NAME, SPACED_TABLE, 2L, false),
                structFor(DB_NAME, UNDERSCORE_TABLE, 3L, false),
                structFor(DB_NAME, SPACED_TABLE, 4L, false)
        );
        assertTrue(allOkRunnable.processRecordsByTopic(TOPIC, mixed));
        assertEquals(Arrays.asList(
                DB_NAME + "." + SPACED_TABLE + ":2",
                DB_NAME + "." + UNDERSCORE_TABLE + ":1",
                DB_NAME + "." + SPACED_TABLE + ":1"), calls);
    }

    @Test
    @DisplayName("ClickHouseBatchWriter splits contiguous runs on colliding tables and stops on first failure")
    public void testWriterSplitsCollidingTableRunsAndStopsOnFailure() throws Exception {
        List<String> calls = new ArrayList<>();
        ClickHouseBatchWriter writer = new ClickHouseBatchWriter(createConfig(null), new HashMap<>()) {
            @Override
            boolean processBatchRecords(List<ClickHouseStruct> records, String topicName,
                                        String tableName, String databaseName,
                                        ClickHouseStruct firstRecord) {
                calls.add(databaseName + "." + tableName + ":" + records.size());
                return !UNDERSCORE_TABLE.equals(tableName);
            }
        };

        List<ClickHouseStruct> batch = Arrays.asList(
                structFor(DB_NAME, SPACED_TABLE, 1L, false),
                structFor(DB_NAME, UNDERSCORE_TABLE, 2L, false),
                structFor(DB_NAME, SPACED_TABLE, 3L, false)
        );
        assertFalse(writer.processRecordsByTopic(TOPIC, batch));
        assertEquals(Arrays.asList(
                DB_NAME + "." + SPACED_TABLE + ":1",
                DB_NAME + "." + UNDERSCORE_TABLE + ":1"), calls);
    }

    @Test
    @DisplayName("getDbWriterForTable does not reuse cached writer when table name differs on same topic")
    public void testWriterCacheChecksTargetDatabaseAndTable() throws Exception {
        ClickHouseSinkConnectorConfig cfg = createConfig(null);
        Connection stubConn = emptyStubConnection();
        ClickHouseStruct spaced = structFor(DB_NAME, SPACED_TABLE, 1L, false);
        DbWriter cached = new DbWriter("127.0.0.1", 8123, DB_NAME, SPACED_TABLE,
                "default", "", cfg, spaced, stubConn);
        cached.setCacheInvalidationVersion(0L);

        ClickHouseBatchRunnable runnable = new ClickHouseBatchRunnable(
                new LinkedBlockingQueue<>(), cfg, new HashMap<>());
        Field runnableCache = ClickHouseBatchRunnable.class.getDeclaredField("topicToDbWriterMap");
        runnableCache.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, DbWriter> rMap = (Map<String, DbWriter>) runnableCache.get(runnable);
        rMap.put(TOPIC, cached);

        assertSame(cached, runnable.getDbWriterForTable(TOPIC, SPACED_TABLE, DB_NAME, spaced, stubConn));

        DbWriter replacement = runnable.getDbWriterForTable(TOPIC, UNDERSCORE_TABLE, DB_NAME, spaced, stubConn);
        assertNotNull(replacement);
        assertNotSame(cached, replacement, "cached writer for 'order items' must not be reused for 'order_items'");
        assertEquals(UNDERSCORE_TABLE, replacement.getTableName());

        ClickHouseBatchWriter writer = new ClickHouseBatchWriter(cfg, new HashMap<>());
        Field writerCache = ClickHouseBatchWriter.class.getDeclaredField("topicToDbWriterMap");
        writerCache.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, DbWriter> wMap = (Map<String, DbWriter>) writerCache.get(writer);
        wMap.put(TOPIC, cached);

        assertSame(cached, writer.getDbWriterForTable(TOPIC, SPACED_TABLE, DB_NAME, spaced, stubConn));

        DbWriter writerReplacement = writer.getDbWriterForTable(TOPIC, UNDERSCORE_TABLE, DB_NAME, spaced, stubConn);
        assertNotNull(writerReplacement);
        assertNotSame(cached, writerReplacement, "cached writer for 'order items' must not be reused for 'order_items'");
        assertEquals(UNDERSCORE_TABLE, writerReplacement.getTableName());
    }
}
