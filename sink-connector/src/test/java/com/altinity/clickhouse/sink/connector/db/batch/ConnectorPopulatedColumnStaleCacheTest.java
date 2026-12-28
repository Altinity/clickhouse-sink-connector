package com.altinity.clickhouse.sink.connector.db.batch;

import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.db.DBMetadata;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import com.altinity.clickhouse.sink.connector.model.KafkaMetaData;
import org.apache.commons.lang3.tuple.MutablePair;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.PreparedStatement;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 04.03 section 3.6: a column the CONNECTOR populates is not a stale cache.
 *
 * <p>{@code PreparedStatementFieldMapper.insertPreparedStatement} walks the
 * statement's column map and, for a column the record's schema lacks, throws
 * {@code StaleSchemaCacheException} — the defence that stops a dropped source
 * value being NULL-filled with a successful batch. That branch ran before the
 * handlers that fill the connector's OWN columns, and it did not know about
 * them, so with {@code store.kafka.metadata=true} the first class-N/D batch
 * against a table carrying the Kafka metadata columns of
 * {@code doc/Kafka_metadata.md} failed forever: the schema was re-read
 * (11 columns including {@code _timestamp}, {@code _timestamp_ms},
 * {@code _ts_ms}), the INSERT reserved a placeholder for each, and the guard
 * threw before {@code handleKafkaMetadata} could bind it. {@code store.raw.data}
 * had the identical defect.</p>
 *
 * <p>The exemption must not weaken the guard. Only a column an ENABLED path
 * provably binds is exempt: the Kafka metadata columns of the
 * {@link KafkaMetaData} enum with {@code store.kafka.metadata=true}, and the
 * configured {@code store.raw.data.column} of a {@code String} type with
 * {@code store.raw.data=true}. A genuine stale cache — an arbitrary dropped
 * column, or a {@code _timestamp} column while {@code store.kafka.metadata} is
 * off — still throws.</p>
 */
public class ConnectorPopulatedColumnStaleCacheTest {

    private static final String DB = "sb2";
    private static final String TABLE = "t_ts";

    /** The record's own columns; none of the metadata columns below is in it. */
    private static final Schema ROW_SCHEMA = SchemaBuilder.struct()
            .field("id", Schema.INT32_SCHEMA)
            .field("v", Schema.OPTIONAL_STRING_SCHEMA)
            .build();

    /** 2024-11-03T09:00:00Z — a plain instant, no DST fold involved. */
    private static final long TIMESTAMP_MS = 1_730_620_200_000L;

    private static final long TS_MS = 1_730_620_200_123L;

    private static ClickHouseSinkConnectorConfig config(boolean kafkaMetadata, boolean rawData,
                                                        String rawDataColumn) {
        Map<String, String> props = new HashMap<>();
        props.put(ClickHouseSinkConnectorConfigVariables.STORE_KAFKA_METADATA.toString(),
                Boolean.toString(kafkaMetadata));
        props.put(ClickHouseSinkConnectorConfigVariables.STORE_RAW_DATA.toString(),
                Boolean.toString(rawData));
        if (rawDataColumn != null) {
            props.put(ClickHouseSinkConnectorConfigVariables.STORE_RAW_DATA_COLUMN.toString(),
                    rawDataColumn);
        }
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    /** A table carrying every Kafka metadata column of doc/Kafka_metadata.md. */
    private static Map<String, String> tableWithKafkaMetadataColumns() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", "Int32");
        m.put("v", "Nullable(String)");
        m.put("_topic", "Nullable(String)");
        m.put("_key", "Nullable(String)");
        m.put("_offset", "Nullable(UInt64)");
        m.put("_timestamp", "Nullable(DateTime)");
        m.put("_timestamp_ms", "Nullable(DateTime64(3))");
        m.put("_ts_ms", "Nullable(DateTime)");
        m.put("_partition", "Nullable(UInt64)");
        m.put("_server_id", "Nullable(Int32)");
        m.put("_gtid", "Nullable(Int32)");
        m.put("_binlog_file", "Nullable(String)");
        m.put("_binlog_pos", "Nullable(Int32)");
        m.put("_binlog_row", "Nullable(Int32)");
        m.put("_server_thread", "Nullable(Int32)");
        return m;
    }

    private static ClickHouseStruct record(String key) {
        Struct after = new Struct(ROW_SCHEMA).put("id", 1).put("v", "payload");
        ClickHouseStruct record = new ClickHouseStruct(42L, "srv.sb2.t_ts", null, 3, TIMESTAMP_MS,
                null, after, null, ClickHouseConverter.CDC_OPERATION.CREATE);
        record.setDatabase(DB);
        record.setKey(key);
        record.setTs_ms(TS_MS);
        record.setServerId(11L);
        record.setGtid(7L);
        record.setFile("mysql-bin-000003");
        record.setPos(1234L);
        record.setRow(5);
        record.setThread(99);
        return record;
    }

    /**
     * The parameter-index map {@code QueryFormatter} produces for that table and
     * record: the record's own columns plus one placeholder per connector column,
     * in table order. The real map, not a hand-built subset — the defect is
     * exactly that these placeholders exist and the guard rejected them.
     */
    private static Map<String, Integer> indexMap(Map<String, String> columns) {
        Map<String, Integer> m = new LinkedHashMap<>();
        int i = 1;
        for (String column : columns.keySet()) {
            m.put(column, i++);
        }
        return m;
    }

    /** Every bind, keyed by parameter index, so a bound value can be asserted. */
    private static PreparedStatement recordingStatement(Map<Integer, Object> bound) {
        InvocationHandler h = (proxy, method, args) -> {
            String name = method.getName();
            if (name.startsWith("set") && args != null && args.length >= 2 && args[0] instanceof Integer) {
                bound.put((Integer) args[0], args[1]);
                return null;
            }
            switch (name) {
                case "toString":
                    return "RecordingPreparedStatement";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return null;
            }
        };
        return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class}, h);
    }

    private static void bind(Map<String, String> columns, Map<String, Integer> indexMap,
                             ClickHouseStruct record, ClickHouseSinkConnectorConfig config,
                             Map<Integer, Object> bound) throws Exception {
        new PreparedStatementFieldMapper(null, false, null, null, DB, ZoneId.of("UTC"))
                .insertPreparedStatement(indexMap, recordingStatement(bound),
                        record.getAfterModifiedFields(), record, record.getAfterStruct(), false,
                        config, columns, DBMetadata.TABLE_ENGINE.MERGE_TREE, TABLE);
    }

    @Test
    @DisplayName("store.kafka.metadata=true: a table with _timestamp/_timestamp_ms/_ts_ms binds instead of failing")
    public void kafkaMetadataColumnsAreBoundNotRejected() throws Exception {
        Map<String, String> columns = tableWithKafkaMetadataColumns();
        Map<String, Integer> indexMap = indexMap(columns);
        Map<Integer, Object> bound = new HashMap<>();

        bind(columns, indexMap, record("the-key"), config(true, false, null), bound);

        String[] metadataColumns = {"_topic", "_offset", "_timestamp", "_timestamp_ms", "_ts_ms",
                "_partition", "_server_id", "_gtid", "_binlog_file", "_binlog_pos", "_binlog_row",
                "_server_thread"};
        List<String> unbound = new ArrayList<>();
        for (String column : metadataColumns) {
            if (!bound.containsKey(indexMap.get(column))) {
                unbound.add(column);
            }
        }
        assertTrue(unbound.isEmpty(),
                "every placeholder the INSERT reserved must be bound; unbound: " + unbound
                        + "; bound: " + bound);
    }

    @Test
    @DisplayName("the Kafka metadata columns carry the record's real values, _timestamp in epoch seconds")
    public void kafkaMetadataColumnsBindTheRecordValues() throws Exception {
        Map<String, String> columns = tableWithKafkaMetadataColumns();
        Map<String, Integer> indexMap = indexMap(columns);
        Map<Integer, Object> bound = new HashMap<>();

        bind(columns, indexMap, record("the-key"), config(true, false, null), bound);

        assertEquals("srv.sb2.t_ts", bound.get(indexMap.get("_topic")), "_topic");
        assertEquals(Long.valueOf(42L), bound.get(indexMap.get("_offset")), "_offset");
        assertEquals(Integer.valueOf(3), bound.get(indexMap.get("_partition")), "_partition");
        // _timestamp is Nullable(DateTime): the epoch SECOND, never wall-clock text (Spec 07.03 3.1.9).
        assertEquals(Long.valueOf(TIMESTAMP_MS / 1000L), bound.get(indexMap.get("_timestamp")),
                "_timestamp is an epoch second");
        assertEquals(Long.valueOf(TIMESTAMP_MS), bound.get(indexMap.get("_timestamp_ms")),
                "_timestamp_ms keeps millis");
        assertEquals(Long.valueOf(TS_MS), bound.get(indexMap.get("_ts_ms")),
                "_ts_ms is the source commit time");
        assertEquals(Long.valueOf(11L), bound.get(indexMap.get("_server_id")), "_server_id");
        assertEquals(Long.valueOf(7L), bound.get(indexMap.get("_gtid")), "_gtid");
        assertEquals("mysql-bin-000003", bound.get(indexMap.get("_binlog_file")), "_binlog_file");
        assertEquals(Long.valueOf(1234L), bound.get(indexMap.get("_binlog_pos")), "_binlog_pos");
        assertEquals(Integer.valueOf(5), bound.get(indexMap.get("_binlog_row")), "_binlog_row");
        assertEquals(Integer.valueOf(99), bound.get(indexMap.get("_server_thread")), "_server_thread");
        assertEquals("the-key", bound.get(indexMap.get("_key")), "_key");
    }

    @Test
    @DisplayName("a null record key still leaves _key bound (NULL), so no parameter is left unset")
    public void nullKeyBindsNullRatherThanNothing() throws Exception {
        Map<String, String> columns = tableWithKafkaMetadataColumns();
        Map<String, Integer> indexMap = indexMap(columns);
        Map<Integer, Object> bound = new HashMap<>();

        bind(columns, indexMap, record(null), config(true, false, null), bound);

        assertTrue(bound.containsKey(indexMap.get("_key")),
                "an unset parameter makes addBatch() fail on a null the operator cannot read");
    }

    @Test
    @DisplayName("store.raw.data=true: the configured raw-data column binds without a stale-cache failure")
    public void rawDataColumnIsBoundNotRejected() throws Exception {
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("id", "Int32");
        columns.put("v", "Nullable(String)");
        columns.put("_raw_json", "Nullable(String)");
        Map<String, Integer> indexMap = indexMap(columns);
        Map<Integer, Object> bound = new HashMap<>();

        bind(columns, indexMap, record("k"), config(false, true, "_raw_json"), bound);

        assertTrue(bound.get(indexMap.get("_raw_json")) instanceof String,
                "the raw data column carries the record's JSON; bound: " + bound);
        assertTrue(((String) bound.get(indexMap.get("_raw_json"))).contains("payload"),
                "the JSON must be the record's own values: " + bound.get(indexMap.get("_raw_json")));
    }

    @Test
    @DisplayName("store.kafka.metadata=false: a _timestamp placeholder the binder cannot fill still fails loudly")
    public void kafkaMetadataColumnWithTheFeatureOffIsStillAStaleCache() {
        // Only _timestamp is in the table here: the binder walks the column
        // map in order, so a table full of metadata columns would fail on the
        // first of them (_topic) and never reach the column under test.
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("id", "Int32");
        columns.put("v", "Nullable(String)");
        columns.put("_timestamp", "Nullable(DateTime)");
        Map<String, Integer> indexMap = indexMap(columns);

        StaleSchemaCacheException e = assertThrows(StaleSchemaCacheException.class, () ->
                bind(columns, indexMap, record("k"), config(false, false, null), new HashMap<>()));

        assertTrue(e.getMessage().contains("_timestamp"), e.getMessage());
        assertTrue(e.getMessage().contains(DB), e.getMessage());
        assertTrue(e.getMessage().contains(TABLE), e.getMessage());
        // The exemption is the ONLY thing that changed: with the feature off
        // nothing binds this placeholder, so it must still be refused rather
        // than blanked on every row.
        assertFalse(PreparedStatementFieldMapper.isKafkaMetadataColumn(
                config(false, false, null), "_timestamp", columns));
    }

    @Test
    @DisplayName("with the feature off the real template reserves no _timestamp placeholder (Case B)")
    public void kafkaMetadataColumnWithTheFeatureOffGetsNoPlaceholder() {
        // The path production takes: with store.kafka.metadata=false the grouper
        // neither names the metadata column in the INSERT nor reserves a
        // parameter for it, so it takes Case B (ClickHouse DEFAULT) and the row
        // writes. Binding it here with the real map proves the guard is not the
        // thing that would blank it.
        Map<String, String> columns = tableWithKafkaMetadataColumns();
        Map<MutablePair<String, Map<String, Integer>>, List<ClickHouseStruct>> grouped = new LinkedHashMap<>();

        new GroupInsertQueryWithBatchRecords().updateQueryToRecordsMap(
                record("k"), record("k").getAfterModifiedFields(), grouped, TABLE,
                config(false, false, null), columns);

        assertEquals(1, grouped.size());
        Map<String, Integer> placeholders = grouped.keySet().iterator().next().getRight();
        assertFalse(placeholders.containsKey("_timestamp"),
                "no placeholder may be reserved for an unconfigured metadata column: " + placeholders);
        assertTrue(placeholders.containsKey("id") && placeholders.containsKey("v"),
                "the record's own columns keep their placeholders: " + placeholders);
    }

    @Test
    @DisplayName("a pre-existing load with a null type stays tolerated (unchanged Case B behaviour)")
    public void preAlterRecordStillBindsWithoutError() throws Exception {
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("id", "Int32");
        columns.put("v", "Nullable(String)");
        columns.put("added_later", "Nullable(String)");
        // The record does NOT carry added_later: QueryFormatter omits it, so it
        // reserves no placeholder and the guard is never reached for it.
        Map<String, Integer> indexMap = new LinkedHashMap<>();
        indexMap.put("id", 1);
        indexMap.put("v", 2);
        Map<Integer, Object> bound = new HashMap<>();

        bind(columns, indexMap, record("k"), config(true, false, null), bound);

        assertFalse(bound.containsKey(3), "nothing may be bound at an index no column owns: " + bound);
    }

    @Test
    @DisplayName("an unknown column still fails loudly even with store.kafka.metadata=true")
    public void genuinelyUnknownColumnIsStillAStaleCache() {
        // No metadata column in this table, so the walk reaches the unknown
        // column instead of failing on a metadata column first.
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("id", "Int32");
        columns.put("v", "Nullable(String)");
        columns.put("foo_removed_col", "Nullable(String)");
        // The grouper would omit foo_removed_col (no source field, not
        // connector-managed) -- but a table whose column map and template
        // disagree is exactly the stale cache this guard exists for, so the
        // placeholder is present here as it is on the real defect path.
        Map<String, Integer> indexMap = indexMap(columns);

        StaleSchemaCacheException e = assertThrows(StaleSchemaCacheException.class, () ->
                bind(columns, indexMap, record("k"), config(true, false, null), new HashMap<>()));

        assertTrue(e.getMessage().contains("foo_removed_col"), e.getMessage());
    }

    @Test
    @DisplayName("a Kafka-metadata-named column is exempt only with the feature on, not a stale cache")
    public void kafkaMetadataExemptionRequiresTheFeatureToBeEnabled() {
        ClickHouseSinkConnectorConfig on = config(true, false, null);
        ClickHouseSinkConnectorConfig off = config(false, false, null);
        Map<String, String> columns = tableWithKafkaMetadataColumns();

        assertTrue(PreparedStatementFieldMapper.isKafkaMetadataColumn(on, "_timestamp", columns));
        assertTrue(PreparedStatementFieldMapper.isKafkaMetadataColumn(on, "_binlog_row", columns));
        assertFalse(PreparedStatementFieldMapper.isKafkaMetadataColumn(off, "_timestamp", columns));
        // A column the table does not carry is never a Kafka metadata column.
        assertFalse(PreparedStatementFieldMapper.isKafkaMetadataColumn(on, "_timestamp", new HashMap<>()));
        // A name that is not in the enum is never exempt.
        assertFalse(PreparedStatementFieldMapper.isKafkaMetadataColumn(on, "foo_removed_col", columns));
        // The exemption matches the EXACT spelling handleKafkaMetadata looks up:
        // QueryFormatter's case-insensitive membership would reserve a
        // placeholder for `_TIMESTAMP` that the handler never fills.
        assertFalse(PreparedStatementFieldMapper.isKafkaMetadataColumn(on, "_TIMESTAMP", columns));
    }

    @Test
    @DisplayName("the raw-data exemption follows the configured column and its String type")
    public void rawDataExemptionFollowsConfigurationAndType() {
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("_raw_json", "Nullable(String)");
        columns.put("_raw_num", "Nullable(Int64)");

        assertTrue(PreparedStatementFieldMapper.isRawDataColumn(
                config(false, true, "_raw_json"), "_raw_json", columns));
        // Disabled, misnamed, wrong-typed and empty-default all stay refused.
        assertFalse(PreparedStatementFieldMapper.isRawDataColumn(
                config(false, false, "_raw_json"), "_raw_json", columns));
        assertFalse(PreparedStatementFieldMapper.isRawDataColumn(
                config(false, true, "_raw_json"), "other_col", columns));
        assertFalse(PreparedStatementFieldMapper.isRawDataColumn(
                config(false, true, "_raw_num"), "_raw_num", columns));
        assertFalse(PreparedStatementFieldMapper.isRawDataColumn(
                config(false, true, null), "_raw_json", columns));
    }

    @Test
    @DisplayName("the real generated INSERT for that table has a placeholder for every metadata column")
    public void generatedInsertReservesAPlaceholderPerMetadataColumn() {
        // Pin the premise the exemption rests on: with store.kafka.metadata=true
        // the grouper DOES put every metadata column in the INSERT. If it ever
        // stopped, the exemption would be dead code and a value would be
        // silently dropped instead of bound.
        Map<String, String> columns = tableWithKafkaMetadataColumns();
        Map<MutablePair<String, Map<String, Integer>>, List<ClickHouseStruct>> grouped = new LinkedHashMap<>();

        new GroupInsertQueryWithBatchRecords().updateQueryToRecordsMap(
                record("k"), record("k").getAfterModifiedFields(), grouped, TABLE,
                config(true, false, null), columns);

        assertEquals(1, grouped.size(), "one template for one table");
        Map<String, Integer> placeholders = grouped.keySet().iterator().next().getRight();
        for (KafkaMetaData metaDataColumn : KafkaMetaData.values()) {
            assertTrue(placeholders.containsKey(metaDataColumn.getColumn()),
                    metaDataColumn.getColumn() + " must have a placeholder; query: "
                            + grouped.keySet().iterator().next().getLeft());
        }
    }
}
