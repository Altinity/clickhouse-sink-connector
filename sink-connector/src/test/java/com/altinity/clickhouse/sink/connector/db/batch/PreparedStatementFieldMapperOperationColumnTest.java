package com.altinity.clickhouse.sink.connector.db.batch;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.db.DBMetadata;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.PreparedStatement;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The {@code _operation} code of an SCD2 row (Spec 12.03 sections 3.1 and 3.7).
 *
 * <p>{@code ClickHouseConverter} maps BOTH Debezium {@code op = c} and
 * {@code op = r} to {@link ClickHouseConverter.CDC_OPERATION#CREATE}, because
 * after-image section selection, batch grouping and the executor's dispatch
 * all key on {@code READ -> CREATE}. The binder read
 * {@code record.getCdcOperation().getOperation()} and therefore wrote
 * {@code 'C'} on every snapshot row: the {@code 'r'} the spec requires was
 * unreachable, an operator could not tell a snapshotted row from a replicated
 * insert, and a consumer filtering on {@code 'r'} found none.</p>
 *
 * <p>The fix keeps the CDC operation exactly as it is -- the tests below pin
 * that too -- and takes the code from the raw envelope {@code op}, which
 * {@code ClickHouseStruct.sourceOperation} carries. Every streamed operation
 * must still bind its existing uppercase code, and a record with no raw
 * operation must fall back rather than bind something new.</p>
 */
public class PreparedStatementFieldMapperOperationColumnTest {

    private static final Schema ROW_SCHEMA = SchemaBuilder.struct()
            .field("id", Schema.INT32_SCHEMA)
            .build();

    private static PreparedStatement recordingStatement(Map<Integer, Object> bound) {
        InvocationHandler h = (proxy, method, args) -> {
            String name = method.getName();
            if (name.startsWith("set") && args != null && args.length >= 2 && args[0] instanceof Integer) {
                bound.put((Integer) args[0], "setNull".equals(name) ? null : args[1]);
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

    /**
     * A Debezium envelope converted the way both ingestion paths convert it:
     * the map handed to {@code ClickHouseStruct} as metadata is the converted
     * envelope, so it carries {@code op} itself and a nested {@code source}.
     *
     * @param rawOperation the envelope {@code op}, or null to omit the field
     * @return the converted-value map
     */
    private static Map<String, Object> envelope(String rawOperation) {
        Schema sourceSchema = SchemaBuilder.struct()
                .field("ts_ms", Schema.INT64_SCHEMA)
                .field("snapshot", Schema.STRING_SCHEMA)
                .build();
        Struct source = new Struct(sourceSchema)
                .put("ts_ms", 1767225600000L)
                .put("snapshot", "true");

        Map<String, Object> converted = new HashMap<>();
        converted.put("after", new Struct(ROW_SCHEMA).put("id", 1));
        converted.put("source", source);
        if (rawOperation != null) {
            converted.put("op", rawOperation);
        }
        return converted;
    }

    private static ClickHouseStruct record(String rawOperation,
                                           ClickHouseConverter.CDC_OPERATION cdcOperation) {
        return new ClickHouseStruct(7L, "server1.shop.orders", null, 0, 1767225600000L,
                null, new Struct(ROW_SCHEMA).put("id", 1), envelope(rawOperation), cdcOperation);
    }

    private static ClickHouseSinkConnectorConfig config(boolean historyMode) {
        Map<String, String> props = new HashMap<>();
        props.put(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString(),
                Boolean.toString(historyMode));
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    /** The SCD2 INSERT template of a history table: the data column plus the three metadata columns. */
    private static Map<String, String> historyColumns() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", "Int32");
        m.put("_valid_from", "DateTime");
        m.put("_valid_to", "DateTime");
        m.put("_operation", "LowCardinality(String)");
        return m;
    }

    private static Map<String, Integer> indexes(Map<String, String> columns) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (String c : columns.keySet()) {
            m.put(c, m.size() + 1);
        }
        return m;
    }

    /** Runs the real binder over the real history column set and returns the bound {@code _operation}. */
    private static Object bindOperation(ClickHouseStruct record, ClickHouseSinkConnectorConfig config)
            throws Exception {
        Map<String, String> columns = historyColumns();
        return boundOperation(record, config, columns, indexes(columns));
    }

    /** Runs the real binder over the given column set and returns the bound {@code _operation}. */
    private static Object boundOperation(ClickHouseStruct record, ClickHouseSinkConnectorConfig config,
                                         Map<String, String> columns, Map<String, Integer> indexMap)
            throws Exception {
        Map<Integer, Object> bound = new HashMap<>();

        new PreparedStatementFieldMapper(null, false, null, "_version", "replication_history_db",
                ZoneId.of("UTC"))
                .insertPreparedStatement(indexMap, recordingStatement(bound), ROW_SCHEMA.fields(),
                        record, record.getAfterStruct(), false, config, columns,
                        DBMetadata.TABLE_ENGINE.MERGE_TREE, "orders");

        return bound.get(indexMap.get("_operation"));
    }

    @Test
    @DisplayName("Snapshot row (op = r) binds 'r' to _operation")
    public void snapshotRowBindsLowercaseR() throws Exception {
        ClickHouseStruct record = record("r", ClickHouseConverter.CDC_OPERATION.CREATE);

        assertEquals(ClickHouseConverter.CDC_OPERATION.READ.getOperation(),
                PreparedStatementFieldMapper.historyOperationCode(record));
        assertEquals("r", bindOperation(record, config(true)));
    }

    @Test
    @DisplayName("Snapshot row keeps cdcOperation = CREATE: section selection depends on READ -> CREATE")
    public void snapshotRowLeavesTheCdcOperationUntouched() throws Exception {
        ClickHouseStruct record = record("r", ClickHouseConverter.CDC_OPERATION.CREATE);

        bindOperation(record, config(true));

        assertEquals(ClickHouseConverter.CDC_OPERATION.CREATE, record.getCdcOperation(),
                "the raw op must not be written into cdcOperation: after-image selection, batch "
                        + "grouping and the executor's dispatch all require CREATE");
    }

    @Test
    @DisplayName("Streamed create (op = c) still binds 'C'")
    public void streamedCreateBindsUppercaseC() throws Exception {
        ClickHouseStruct record = record("c", ClickHouseConverter.CDC_OPERATION.CREATE);
        assertEquals("C", bindOperation(record, config(true)));
    }

    @Test
    @DisplayName("Streamed update (op = u) still binds 'U'")
    public void streamedUpdateBindsUppercaseU() throws Exception {
        ClickHouseStruct record = record("u", ClickHouseConverter.CDC_OPERATION.UPDATE);
        assertEquals("U", bindOperation(record, config(true)));
    }

    @Test
    @DisplayName("Streamed delete (op = d) still binds 'D'")
    public void streamedDeleteBindsUppercaseD() throws Exception {
        ClickHouseStruct record = record("d", ClickHouseConverter.CDC_OPERATION.DELETE);
        assertEquals("D", bindOperation(record, config(true)));
    }

    @Test
    @DisplayName("Truncate (op = t) still binds 'T'")
    public void truncateBindsUppercaseT() throws Exception {
        ClickHouseStruct record = record("t", ClickHouseConverter.CDC_OPERATION.TRUNCATE);
        assertEquals("T", bindOperation(record, config(true)));
    }

    @Test
    @DisplayName("A record with no raw op falls back to the CDC operation, never to null")
    public void recordWithoutRawOperationFallsBackToTheCdcOperation() throws Exception {
        ClickHouseStruct record = record(null, ClickHouseConverter.CDC_OPERATION.CREATE);
        assertNull(record.getSourceOperation(), "precondition: no envelope op was carried");
        assertEquals("C", bindOperation(record, config(true)));
    }

    @Test
    @DisplayName("A record whose metadata map is null falls back to the CDC operation")
    public void recordWithNullMetadataFallsBackToTheCdcOperation() throws Exception {
        ClickHouseStruct record = new ClickHouseStruct(7L, "server1.shop.orders", null, 0,
                1767225600000L, null, new Struct(ROW_SCHEMA).put("id", 1), null,
                ClickHouseConverter.CDC_OPERATION.UPDATE);
        assertNull(record.getSourceOperation());
        assertEquals("U", bindOperation(record, config(true)));
    }

    @Test
    @DisplayName("An unrecognised raw op keeps the CDC code instead of inventing one")
    public void unrecognisedRawOperationKeepsTheCdcCode() throws Exception {
        ClickHouseStruct record = record("x", ClickHouseConverter.CDC_OPERATION.CREATE);
        assertEquals("C", bindOperation(record, config(true)));
    }

    @Test
    @DisplayName("The raw op is matched case-insensitively, as every other op comparison is")
    public void uppercaseRawReadStillBindsLowercaseR() throws Exception {
        ClickHouseStruct record = record("R", ClickHouseConverter.CDC_OPERATION.CREATE);
        assertEquals("r", bindOperation(record, config(true)));
    }

    @Test
    @DisplayName("A raw op that is not a non-empty String is ignored, not bound as-is")
    public void nonStringOrEmptyRawOperationIsIgnored() throws Exception {
        // op is a STRING field in a Debezium envelope; a producer that puts
        // something else there must not reach setString with a foreign value.
        Map<String, Object> withInteger = envelope(null);
        withInteger.put("op", 1);
        ClickHouseStruct wrongType = new ClickHouseStruct(7L, "server1.shop.orders", null, 0,
                1767225600000L, null, new Struct(ROW_SCHEMA).put("id", 1), withInteger,
                ClickHouseConverter.CDC_OPERATION.CREATE);
        assertNull(wrongType.getSourceOperation());
        assertEquals("C", bindOperation(wrongType, config(true)));

        ClickHouseStruct empty = record("", ClickHouseConverter.CDC_OPERATION.CREATE);
        assertNull(empty.getSourceOperation());
        assertEquals("C", bindOperation(empty, config(true)));
    }

    @Test
    @DisplayName("History mode off never writes _operation: the column is refused, not silently filled")
    public void historyModeOffRefusesTheOperationColumn() {
        // _operation only exists in history mode: the guard above
        // handleReplicationHistoryColumns returns immediately there. With the
        // mode off the column has no source field and no placeholder binding,
        // and the binder refuses the row loudly rather than writing a code the
        // history protocol does not own.
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("id", "Int32");
        columns.put("_operation", "LowCardinality(String)");

        assertThrows(StaleSchemaCacheException.class,
                () -> boundOperation(record("r", ClickHouseConverter.CDC_OPERATION.CREATE), config(false),
                        columns, indexes(columns)),
                "history mode off must not bind _operation");
    }

    @Test
    @DisplayName("The snapshot row's other bitemporal columns are unchanged by the fix")
    public void snapshotRowStillBindsItsValidityColumns() throws Exception {
        Map<String, String> columns = historyColumns();
        Map<String, Integer> indexMap = indexes(columns);
        Map<Integer, Object> bound = new HashMap<>();
        ClickHouseStruct record = record("r", ClickHouseConverter.CDC_OPERATION.CREATE);

        new PreparedStatementFieldMapper(null, false, null, "_version", "replication_history_db",
                ZoneId.of("UTC"))
                .insertPreparedStatement(indexMap, recordingStatement(bound), ROW_SCHEMA.fields(),
                        record, record.getAfterStruct(), false, config(true), columns,
                        DBMetadata.TABLE_ENGINE.MERGE_TREE, "orders");

        // Only the open-row sentinel is bound as a timestamp here; the exact
        // value is asserted in the history tests. What matters is that the
        // snapshot path still binds a number rather than reaching the
        // DataException branch and leaving the parameter unset.
        assertEquals(Long.class, bound.get(indexMap.get("_valid_to")).getClass());
        assertEquals(1767225600L, bound.get(indexMap.get("_valid_from")));
        assertEquals("r", bound.get(indexMap.get("_operation")));
    }
}
