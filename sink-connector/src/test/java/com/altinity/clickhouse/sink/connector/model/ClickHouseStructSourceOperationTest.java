package com.altinity.clickhouse.sink.connector.model;

import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import io.debezium.engine.ChangeEvent;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.source.SourceRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@code ClickHouseStruct.sourceOperation}: the raw Debezium envelope
 * {@code op}, kept beside the derived {@code cdcOperation}
 * (Spec 12.03 sections 3.1 and 3.7).
 *
 * <p>The two are not interchangeable. {@code ClickHouseConverter} maps both
 * {@code op = c} and {@code op = r} to {@code CDC_OPERATION.CREATE} -- section
 * selection, batch grouping and the executor's dispatch all require it -- so
 * the CDC operation alone cannot say whether a row was read by the initial
 * snapshot. The {@code _operation} column must, and this field is where the
 * binder gets the answer.</p>
 */
public class ClickHouseStructSourceOperationTest {

    private static final Schema ROW_SCHEMA = SchemaBuilder.struct()
            .field("id", Schema.INT32_SCHEMA)
            .build();

    private static Struct row() {
        return new Struct(ROW_SCHEMA).put("id", 1);
    }

    /** The converted envelope the connector really hands to the constructor. */
    private static Map<String, Object> envelope(Object rawOperation) {
        Map<String, Object> converted = new HashMap<>();
        converted.put("after", row());
        if (rawOperation != null) {
            converted.put("op", rawOperation);
        }
        return converted;
    }

    @Test
    @DisplayName("The Kafka Connect constructor (metadata, operation) keeps the raw op")
    public void connectConstructorKeepsTheRawOperation() {
        ClickHouseStruct record = new ClickHouseStruct(1L, "server1.shop.orders", null, 0, 1L,
                null, row(), envelope("r"), ClickHouseConverter.CDC_OPERATION.CREATE);

        assertEquals("r", record.getSourceOperation());
        assertEquals(ClickHouseConverter.CDC_OPERATION.CREATE, record.getCdcOperation(),
                "the snapshot op must not change the CDC operation");
    }

    @Test
    @DisplayName("The lightweight constructor (with the ChangeEvent) delegates and keeps the raw op too")
    public void lightweightConstructorKeepsTheRawOperation() {
        Schema valueSchema = SchemaBuilder.struct()
                .field("after", ROW_SCHEMA)
                .field("op", Schema.STRING_SCHEMA)
                .build();
        SourceRecord sourceRecord = new SourceRecord(
                Collections.emptyMap(), Collections.emptyMap(),
                "server1.shop.orders", null, valueSchema,
                new Struct(valueSchema).put("after", row()).put("op", "r"));

        ClickHouseStruct record = new ClickHouseStruct(1L, "server1.shop.orders", null, 0, 1L,
                null, row(), envelope("r"), ClickHouseConverter.CDC_OPERATION.CREATE,
                changeEvent(sourceRecord), null, true);

        assertEquals("r", record.getSourceOperation(),
                "both ingestion paths must populate sourceOperation identically");
        assertEquals(ClickHouseConverter.CDC_OPERATION.CREATE, record.getCdcOperation());
    }

    @Test
    @DisplayName("Every streamed op is kept verbatim for the binder to interpret")
    public void everyRawOperationIsKeptVerbatim() {
        for (String raw : new String[]{"c", "u", "d", "t", "r"}) {
            ClickHouseStruct record = new ClickHouseStruct(1L, "t", null, 0, 1L, null, row(),
                    envelope(raw), ClickHouseConverter.CDC_OPERATION.CREATE);
            assertEquals(raw, record.getSourceOperation());
        }
    }

    @Test
    @DisplayName("No op in the metadata leaves sourceOperation unset rather than empty")
    public void absentOperationLeavesTheFieldUnset() {
        ClickHouseStruct record = new ClickHouseStruct(1L, "t", null, 0, 1L, null, row(),
                envelope(null), ClickHouseConverter.CDC_OPERATION.UPDATE);
        assertNull(record.getSourceOperation(),
                "null means 'no raw op', which the binder resolves from the CDC operation");
    }

    @Test
    @DisplayName("A null metadata map does not throw and leaves sourceOperation unset")
    public void nullMetadataIsSafe() {
        ClickHouseStruct record = new ClickHouseStruct(1L, "t", null, 0, 1L, null, row(), null,
                ClickHouseConverter.CDC_OPERATION.DELETE);
        assertNull(record.getSourceOperation());
        assertEquals(ClickHouseConverter.CDC_OPERATION.DELETE, record.getCdcOperation());
    }

    @Test
    @DisplayName("A non-String or empty op is ignored: the field holds only real operation codes")
    public void nonStringOrEmptyOperationIsIgnored() {
        ClickHouseStruct integerOp = new ClickHouseStruct(1L, "t", null, 0, 1L, null, row(),
                envelope(1), ClickHouseConverter.CDC_OPERATION.CREATE);
        assertNull(integerOp.getSourceOperation(), "a foreign carrier type is not an operation code");

        ClickHouseStruct emptyOp = new ClickHouseStruct(1L, "t", null, 0, 1L, null, row(),
                envelope(""), ClickHouseConverter.CDC_OPERATION.CREATE);
        assertNull(emptyOp.getSourceOperation(), "an empty op is as good as absent");
    }

    @Test
    @DisplayName("The no-argument constructor leaves sourceOperation unset until a setter fills it")
    public void defaultConstructorStartsUnset() {
        ClickHouseStruct record = new ClickHouseStruct();
        assertNull(record.getSourceOperation());
        record.setSourceOperation("r");
        assertEquals("r", record.getSourceOperation());
    }

    private static ChangeEvent<SourceRecord, SourceRecord> changeEvent(SourceRecord record) {
        return new ChangeEvent<SourceRecord, SourceRecord>() {
            @Override public SourceRecord key() { return null; }
            @Override public SourceRecord value() { return record; }
            @Override public String destination() { return null; }
            @Override public Integer partition() { return null; }
        };
    }
}
