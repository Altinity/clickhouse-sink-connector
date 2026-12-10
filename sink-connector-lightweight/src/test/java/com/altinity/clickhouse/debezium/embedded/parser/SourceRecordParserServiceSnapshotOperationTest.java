package com.altinity.clickhouse.debezium.embedded.parser;

import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import io.debezium.engine.ChangeEvent;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.source.SourceRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The lightweight path must classify a snapshot record exactly as the Kafka
 * Connect path does: {@code cdcOperation = CREATE} (after-image selection and
 * batch grouping require it) and {@code sourceOperation = "r"} (the SCD2
 * {@code _operation} code, Spec 12.03 sections 3.1 and 3.7).
 *
 * <p>{@code SourceRecordParserService} builds the {@code ClickHouseStruct} from
 * the envelope map it converts itself, so this is the test that proves the raw
 * {@code op} survives the real Debezium record shape rather than only a
 * hand-built map.</p>
 */
public class SourceRecordParserServiceSnapshotOperationTest {

    /**
     * The row image schema the envelope declares for {@code before} /
     * {@code after}. It is OPTIONAL, as Debezium's is: a snapshot read or an
     * INSERT has no before image and a DELETE has no after image, so the value
     * is legitimately null. A required schema refuses that null before the
     * parser ever sees it.
     */
    private static final Schema ROW_SCHEMA = SchemaBuilder.struct()
            .optional()
            .field("id", Schema.INT32_SCHEMA)
            .build();

    /** The envelope's {@code source} struct: the fields this parser reads. */
    private static final Schema SOURCE_SCHEMA = SchemaBuilder.struct()
            .field("ts_ms", Schema.INT64_SCHEMA)
            .field("snapshot", Schema.STRING_SCHEMA)
            .field("db", Schema.STRING_SCHEMA)
            .field("table", Schema.STRING_SCHEMA)
            .build();

    /** One row image on {@link #ROW_SCHEMA}. */
    private static Struct row() {
        return new Struct(ROW_SCHEMA).put("id", 1);
    }

    private static Struct source(String snapshotMarker) {
        return new Struct(SOURCE_SCHEMA)
                .put("ts_ms", 1767225600000L)
                .put("snapshot", snapshotMarker)
                .put("db", "shop")
                .put("table", "orders");
    }

    private static ChangeEvent<SourceRecord, SourceRecord> changeEvent(SourceRecord sr) {
        return new ChangeEvent<SourceRecord, SourceRecord>() {
            @Override public SourceRecord key() { return null; }
            @Override public SourceRecord value() { return sr; }
            @Override public String destination() { return null; }
            @Override public Integer partition() { return null; }
        };
    }

    /**
     * A Debezium MySQL envelope value, exactly the shape the engine emits:
     * {@code before}, {@code after}, {@code source} and {@code op} at the top
     * level.
     *
     * <p>Only the section the operation actually carries is populated, as
     * Debezium does: a snapshot read, INSERT or UPDATE has an after image, a
     * DELETE has a before image and no after image.</p>
     *
     * @param rawOperation the envelope {@code op}
     * @param snapshotMarker {@code source.snapshot}
     */
    private static SourceRecord envelope(String rawOperation, String snapshotMarker) {
        Schema valueSchema = SchemaBuilder.struct()
                .field("before", ROW_SCHEMA)
                .field("after", ROW_SCHEMA)
                .field("source", SOURCE_SCHEMA)
                .field("op", Schema.STRING_SCHEMA)
                .build();
        boolean delete = "d".equalsIgnoreCase(rawOperation);
        Struct value = new Struct(valueSchema)
                .put("before", delete ? row() : null)
                .put("after", delete ? null : row())
                .put("source", source(snapshotMarker))
                .put("op", rawOperation);

        return new SourceRecord(Collections.emptyMap(), Collections.emptyMap(),
                "server1.shop.orders", null, valueSchema, value);
    }

    private static SourceRecord snapshotEnvelope(String rawOperation) {
        return envelope(rawOperation, "last_in_data_collection");
    }

    private static SourceRecord streamedEnvelope(String rawOperation) {
        return envelope(rawOperation, "false");
    }

    @Test
    @DisplayName("Snapshot record (op = r): CREATE for dispatch, 'r' for _operation")
    public void snapshotRecordCarriesBothOperations() {
        ClickHouseStruct parsed = new SourceRecordParserService()
                .parse(changeEvent(snapshotEnvelope("r")), null, false);

        assertNotNull(parsed, "a snapshot envelope must parse");
        assertEquals(ClickHouseConverter.CDC_OPERATION.CREATE, parsed.getCdcOperation(),
                "dialect: a snapshot row is written through the after-image CREATE path");
        assertEquals("r", parsed.getSourceOperation(),
                "the SCD2 _operation column needs the real op, not the derived CREATE");
        assertTrue(parsed.isSnapshot(), "precondition: the envelope also marks the record as a snapshot");
    }

    @Test
    @DisplayName("Streamed record (op = c): CREATE and 'c', so the two remain distinguishable")
    public void streamedCreateCarriesItsOwnRawOperation() {
        ClickHouseStruct parsed = new SourceRecordParserService()
                .parse(changeEvent(streamedEnvelope("c")), null, false);

        assertNotNull(parsed);
        assertEquals(ClickHouseConverter.CDC_OPERATION.CREATE, parsed.getCdcOperation(),
                "both ops map to CREATE -- which is exactly why the raw op is needed");
        assertEquals("c", parsed.getSourceOperation());
        assertFalse(parsed.isSnapshot(), "precondition: source.snapshot = false is a streamed row");
    }

    @Test
    @DisplayName("Streamed update (op = u) and delete (op = d) keep their own raw operations")
    public void streamedUpdateAndDeleteCarryTheirOwnRawOperations() {
        ClickHouseStruct update = new SourceRecordParserService()
                .parse(changeEvent(streamedEnvelope("u")), null, false);
        assertNotNull(update);
        assertEquals(ClickHouseConverter.CDC_OPERATION.UPDATE, update.getCdcOperation());
        assertEquals("u", update.getSourceOperation());

        ClickHouseStruct delete = new SourceRecordParserService()
                .parse(changeEvent(streamedEnvelope("d")), null, false);
        assertNotNull(delete, "a DELETE carries its image in the before section");
        assertEquals(ClickHouseConverter.CDC_OPERATION.DELETE, delete.getCdcOperation());
        assertEquals("d", delete.getSourceOperation());
    }

    @Test
    @DisplayName("An envelope with no op yields no struct, so no row can be misclassified")
    public void envelopeWithoutOperationParsesToNothing() {
        Schema valueSchema = SchemaBuilder.struct()
                .field("after", ROW_SCHEMA)
                .field("source", SOURCE_SCHEMA)
                .build();
        Struct value = new Struct(valueSchema)
                .put("after", row())
                .put("source", source("false"));
        SourceRecord noOp = new SourceRecord(Collections.emptyMap(), Collections.emptyMap(),
                "server1.shop.orders", null, valueSchema, value);

        assertNull(new SourceRecordParserService().parse(changeEvent(noOp), null, false),
                "no op means no CDC operation to dispatch on; the record must not be written");
    }
}
