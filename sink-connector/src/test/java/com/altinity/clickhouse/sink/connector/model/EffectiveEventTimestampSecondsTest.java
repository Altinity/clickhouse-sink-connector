package com.altinity.clickhouse.sink.connector.model;

import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 12.03 section 3.6: the SCD2 validity boundaries are the event's source
 * time. {@code ClickHouseStruct.tsSec} is populated only by the Debezium engine
 * (from {@code source.ts_sec}); the Kafka Connect path fills {@code ts_ms}, so
 * {@link ClickHouseStruct#effectiveEventTimestampSeconds()} resolves the
 * timestamp from whichever field the record actually carries.
 *
 * <p>The defect these tests pin: the history and
 * field-mapper call sites read {@code getTsSec()} directly and clamped the
 * {@code -1} uninitialized sentinel to {@code 0}, so every SCD2 row on the
 * Kafka Connect engine got {@code _valid_from = 1970-01-01} and every closed
 * version {@code _valid_to = 1970-01-01}. No error, no failed batch, row counts
 * intact -- zero-length intervals, one 1970 partition, and a TTL that expired
 * closed versions immediately.</p>
 */
public class EffectiveEventTimestampSecondsTest {

    private static final Schema SOURCE_SCHEMA = SchemaBuilder.struct()
            .field("ts_ms", Schema.INT64_SCHEMA)
            .build();
    private static Map<String, Object> envelopeWithSource(Long tsMs) {
        Struct source = new Struct(SOURCE_SCHEMA).put("ts_ms", tsMs);
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(SinkRecordColumns.SOURCE, source);
        return metadata;
    }

    @Test
    @DisplayName("ts_sec wins when it is populated (the Debezium engine path)")
    public void tsSecWinsWhenPopulated() {
        ClickHouseStruct record = new ClickHouseStruct();
        record.setTsSec(1_709_290_200L);
        record.setTs_ms(1_709_290_200_123L);
        record.setDebezium_ts_ms(1_709_290_999_000L);

        assertEquals(1_709_290_200L, record.effectiveEventTimestampSeconds(),
                "ts_sec is the exact source second and must win over the millisecond fallbacks");
    }

    @Test
    @DisplayName("Kafka Connect structs (tsSec == -1) use source.ts_ms / 1000, never 0")
    public void kafkaConnectStructWithNoTsSecUsesTsMs() {
        ClickHouseStruct record = new ClickHouseStruct();
        // The Kafka Connect path's 9-argument constructor leaves tsSec at the sentinel.
        record.setTs_ms(1_709_290_200_123L);
        record.setDebezium_ts_ms(1_709_290_999_000L);

        assertEquals(-1L, record.getTsSec(), "precondition: the Kafka Connect path never sets ts_sec");
        assertEquals(1_709_290_200L, record.effectiveEventTimestampSeconds(),
                "the fallback is source.ts_ms / 1000 -- the real event second, NOT the 0 that "
                        + "Math.max(0L, -1) produced (1970-01-01)");
        assertTrue(record.effectiveEventTimestampSeconds() > 0L,
                "a 1970 timestamp is a legal DateTime, so the wrong value was indistinguishable from "
                        + "a real one downstream");
    }

    @Test
    @DisplayName("A struct built by the Kafka Connect converter reports its real event second")
    public void recordBuiltThroughSetAdditionalMetaDataUsesItsRealSecond() {
        ClickHouseStruct record = new ClickHouseStruct();
        record.setAdditionalMetaData(envelopeWithSource(1_709_290_200_123L));

        assertEquals(1_709_290_200_123L, record.getTs_ms(),
                "precondition: setAdditionalMetaData reads source.ts_ms");
        assertEquals(-1L, record.getTsSec(),
                "precondition: source.ts_sec is absent, so tsSec stays at the sentinel");
        assertEquals(1_709_290_200L, record.effectiveEventTimestampSeconds(),
                "the struct the Kafka Connect engine actually produces must resolve its real second");
    }

    @Test
    @DisplayName("debezium_ts_ms is the last resort when the source commit time is absent")
    public void debeziumEnvelopeTimeIsTheLastResort() {
        ClickHouseStruct record = new ClickHouseStruct();
        record.setDebezium_ts_ms(1_709_290_999_000L);

        assertEquals(-1L, record.getTsSec());
        assertEquals(0L, record.getTs_ms());
        assertEquals(1_709_290_999L, record.effectiveEventTimestampSeconds(),
                "a record with only the envelope time still names a real second");
    }

    @Test
    @DisplayName("A second-resolution ts_sec of 0 does not masquerade as set")
    public void zeroTsSecFallsThroughToTheMillisecondFields() {
        ClickHouseStruct record = new ClickHouseStruct();
        record.setTsSec(0L);
        record.setTs_ms(1_709_290_200_123L);

        assertEquals(1_709_290_200L, record.effectiveEventTimestampSeconds(),
                "only a POSITIVE ts_sec is accepted; 0 is the DateTime floor, not a timestamp");
    }

    @Test
    @DisplayName("A record carrying no time at all resolves to 0, the DateTime floor")
    public void recordWithoutAnyTimeIsTheDateTimeFloor() {
        ClickHouseStruct record = new ClickHouseStruct();
        record.setTsSec(0L);
        record.setTs_ms(0L);
        record.setDebezium_ts_ms(0L);

        assertEquals(0L, record.effectiveEventTimestampSeconds(),
                "0 is the only honest answer when the record carries no time; it is the DateTime "
                        + "UInt32 floor and must never be a negative value");
    }

    @Test
    @DisplayName("A negative ts_ms cannot produce a negative epoch second")
    public void negativeMillisecondsNeverProduceANegativeSecond() {
        ClickHouseStruct record = new ClickHouseStruct();
        record.setTsSec(-1L);
        record.setTs_ms(-1_000L);
        record.setDebezium_ts_ms(-1_000L);

        assertEquals(0L, record.effectiveEventTimestampSeconds(),
                "DateTime has no negative instants; a negative field must not pass through");
    }

    @Test
    @DisplayName("source.ts_sec is read from the source struct when the connector publishes it")
    public void sourceTsSecIsReadWhenPresent() {
        Schema withTsSec = SchemaBuilder.struct()
                .field("ts_ms", Schema.INT64_SCHEMA)
                .field(SinkRecordColumns.TS_SEC, Schema.INT64_SCHEMA)
                .build();
        Struct source = new Struct(withTsSec)
                .put("ts_ms", 1_709_290_200_999L)
                .put(SinkRecordColumns.TS_SEC, 1_709_290_200L);
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(SinkRecordColumns.SOURCE, source);

        ClickHouseStruct record = new ClickHouseStruct();
        record.setAdditionalMetaData(metadata);

        assertEquals(1_709_290_200L, record.getTsSec(),
                "a connector that publishes source.ts_sec must have it read");
        assertEquals(1_709_290_200L, record.effectiveEventTimestampSeconds());
    }
}
