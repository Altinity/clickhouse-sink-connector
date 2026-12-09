package com.altinity.clickhouse.debezium.embedded.cdc;

import com.altinity.clickhouse.debezium.embedded.ZoneFixtures;
import com.altinity.clickhouse.debezium.embedded.config.SinkConnectorLightWeightConfig;
import com.altinity.clickhouse.debezium.embedded.parser.DebeziumRecordParserService;
import com.altinity.clickhouse.debezium.embedded.parser.SourceRecordParserService;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.executor.ClickHouseBatchExecutor;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import com.altinity.clickhouse.sink.connector.model.SourcePosition;
import com.github.shyiko.mysql.binlog.event.Event;
import com.github.shyiko.mysql.binlog.event.EventHeaderV4;
import com.github.shyiko.mysql.binlog.event.EventType;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import io.debezium.engine.ChangeEvent;
import io.debezium.engine.DebeziumEngine;
import org.apache.kafka.connect.source.SourceRecord;
import org.json.simple.parser.ParseException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class DebeziumChangeEventCaptureTest {

    /*
     * Minimal harness to push a control record (heartbeat / transaction
     * metadata) through the REAL handleChangeEventBatch, so the tests below
     * observe what the dispatch loop does to the version-sequence statics -- not
     * a restatement of it. Mirrors ControlRecordLogLevelTest; no ClickHouse,
     * MySQL or Debezium engine is needed.
     */

    /** A committer that only records what it was asked to do. */
    private static final class RecordingCommitter
            implements DebeziumEngine.RecordCommitter<ChangeEvent<SourceRecord, SourceRecord>> {

        private final List<ChangeEvent<SourceRecord, SourceRecord>> processed = new ArrayList<>();
        private int batchesFinished = 0;

        @Override
        public void markProcessed(ChangeEvent<SourceRecord, SourceRecord> record) {
            processed.add(record);
        }

        @Override
        public void markBatchFinished() {
            batchesFinished++;
        }

        @Override
        public void markProcessed(ChangeEvent<SourceRecord, SourceRecord> record,
                                  DebeziumEngine.Offsets sourceOffsets) {
            processed.add(record);
        }

        @Override
        public DebeziumEngine.Offsets buildOffsets() {
            return new DebeziumEngine.Offsets() {
                @Override
                public void set(String key, Object value) {
                }
            };
        }
    }

    private static ChangeEvent<SourceRecord, SourceRecord> changeEvent(SourceRecord record) {
        return new ChangeEvent<SourceRecord, SourceRecord>() {
            @Override
            public SourceRecord key() {
                return null;
            }

            @Override
            public SourceRecord value() {
                return record;
            }

            @Override
            public String destination() {
                return record.topic();
            }

            @Override
            public Integer partition() {
                return null;
            }
        };
    }

    private static Map<String, Object> partition() {
        Map<String, Object> partition = new LinkedHashMap<>();
        partition.put("server", "db1");
        return partition;
    }

    private static Map<String, Object> offset() {
        Map<String, Object> offset = new LinkedHashMap<>();
        offset.put("file", "mysql-bin.000020");
        offset.put("pos", 450L);
        return offset;
    }

    /** A heartbeat exactly as Debezium emits one: envelope {@code ts_ms} only, no {@code op}. */
    private static ChangeEvent<SourceRecord, SourceRecord> heartbeatAt(long connectorClockMs) {
        Schema valueSchema = SchemaBuilder.struct()
                .name("io.debezium.connector.common.Heartbeat")
                .field("ts_ms", Schema.INT64_SCHEMA)
                .build();
        Struct value = new Struct(valueSchema);
        value.put("ts_ms", connectorClockMs);
        return changeEvent(new SourceRecord(partition(), offset(), "__debezium-heartbeat.db1", 0,
                null, null, valueSchema, value));
    }

    /** A transaction-boundary record: regular topic, envelope {@code ts_ms}, no {@code op}. */
    private static ChangeEvent<SourceRecord, SourceRecord> transactionMetadataAt(long connectorClockMs) {
        Schema valueSchema = SchemaBuilder.struct()
                .name("io.debezium.connector.common.TransactionMetadataValue")
                .field("status", Schema.STRING_SCHEMA)
                .field("id", Schema.STRING_SCHEMA)
                .field("event_count", Schema.OPTIONAL_INT64_SCHEMA)
                .field("ts_ms", Schema.INT64_SCHEMA)
                .build();
        Struct value = new Struct(valueSchema);
        value.put("status", "END");
        value.put("id", "file=mysql-bin.000020,pos=450");
        value.put("event_count", 3L);
        value.put("ts_ms", connectorClockMs);
        return changeEvent(new SourceRecord(partition(), offset(), "db1.transaction", 0,
                null, null, valueSchema, value));
    }

    private static ClickHouseSinkConnectorConfig config() {
        Map<String, String> props = new HashMap<>();
        ClickHouseSinkConnectorConfig.setDefaultValues(props);
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    private static void runControlRecordBatch(ChangeEvent<SourceRecord, SourceRecord> record)
            throws InterruptedException {
        new DebeziumChangeEventCapture().handleChangeEventBatch(
                Collections.singletonList(record), new RecordingCommitter(), new Properties(),
                new SourceRecordParserService(), config());
    }

    /** The four statics of the version sequence, captured for comparison. */
    private static List<Object> sequenceState() {
        return Arrays.asList(
                VersionSequencer.sequenceMaxSourceTs,
                VersionSequencer.sequenceAnchorTs,
                VersionSequencer.sequenceNumber,
                VersionSequencer.sequenceHighWaterPosition);
    }

    @Test
    @DisplayName("Unit test to check if the LSN record is created properly")
    public void testUpdateBingLogInformation() throws ParseException {
        // INVERTED expectations (spec 09.03 section 3.4): this test used to
        // pin `"pos":"1222"` (a string, which Debezium fails on when it is not
        // numeric) and the OLD `"row":1,"event":2` skip counters (which skip
        // rows of the first event at the NEW position). A file/position edit
        // now stores the position as a number and resets both counters; the
        // GTID set given alongside is kept.
        String record = "{\"transaction_id\":null,\"ts_sec\":1687278006,\"file\":\"mysql-bin.000003\",\"pos\":1156385,\"gtids\":\"30fd82c7-0f86-11ee-9e3b-0242c0a86002:1-2442\",\"row\":1,\"server_id\":266,\"event\":2}";

        String updatedRecord = new DebeziumOffsetStorage().updateBinLogInformation(record , "mysql-bin.001", "1222", "232232323");

        org.json.simple.JSONObject json = (org.json.simple.JSONObject)
                new org.json.simple.parser.JSONParser().parse(updatedRecord);
        assertEquals("mysql-bin.001", json.get("file"));
        assertEquals(1222L, json.get("pos"));
        assertEquals("232232323", json.get("gtids"));
        assertEquals(0L, json.get("row"));
        assertEquals(0L, json.get("event"));
        assertEquals(266L, json.get("server_id"));
        assertEquals(1687278006L, json.get("ts_sec"));
        assertTrue(json.containsKey("transaction_id"));
    }

    @Test
    @DisplayName("Unit test to check if the LSN record is updated properly when provided in string format and long format")
    public void testUpdateLsn() throws ParseException {
        String record = "{\"transaction_id\":null,\"lsn_proc\":27485360,\"messageType\":\"UPDATE\",\"lsn\":27485360,\"txId\":743,\"ts_usec\":1687876724804733}";

        String updatedRecord = new DebeziumOffsetStorage().updateLsnInformation(record, "0/1A38FA0");

        assertTrue(updatedRecord.equalsIgnoreCase("{\"transaction_id\":null,\"lsn_proc\":27496352,\"messageType\":\"UPDATE\",\"lsn\":27496352,\"txId\":743,\"ts_usec\":1687876724804733}"));

        String updatedRecordLong = new DebeziumOffsetStorage().updateLsnInformation(record, "27496352");
        assertTrue(updatedRecordLong.equalsIgnoreCase("{\"transaction_id\":null,\"lsn_proc\":27496352,\"messageType\":\"UPDATE\",\"lsn\":27496352,\"txId\":743,\"ts_usec\":1687876724804733}"));

    }


    public static Struct getKafkaStruct() {
        Schema kafkaConnectSchema = SchemaBuilder
                .struct()
                .field("first_name", Schema.STRING_SCHEMA)
                .field("last_name", Schema.STRING_SCHEMA)
                .field("quantity", Schema.INT32_SCHEMA)
                .field("amount", Schema.FLOAT64_SCHEMA)
                .field("employed", Schema.BOOLEAN_SCHEMA)
                .build();

        Struct kafkaConnectStruct = new Struct(kafkaConnectSchema);
        kafkaConnectStruct.put("first_name", "John");
        kafkaConnectStruct.put("last_name", "Doe");
        kafkaConnectStruct.put("quantity", 100);
        kafkaConnectStruct.put("amount", 23.223);
        kafkaConnectStruct.put("employed", true);


        return kafkaConnectStruct;
    }

    @Test
    @DisplayName("Should assign unique sequence numbers within the same second")
    public void shouldAssignUniqueSequenceNumbersWithinSameSecond() throws InterruptedException {
        long currentTimestamp = System.currentTimeMillis();
        // Define multiple ClickHouseStructs
        ClickHouseStruct ch1 = new ClickHouseStruct(10, "topic_1", getKafkaStruct(), 2,
                currentTimestamp, null,
                getKafkaStruct(), null, ClickHouseConverter.CDC_OPERATION.CREATE);
        ch1.setTs_ms(currentTimestamp);

        ClickHouseStruct ch2 = new ClickHouseStruct(10, "topic_1", getKafkaStruct(), 2,
                currentTimestamp + 100, null,
                getKafkaStruct(), null, ClickHouseConverter.CDC_OPERATION.CREATE);
        ch2.setTs_ms(currentTimestamp);

        ClickHouseStruct ch3 = new ClickHouseStruct(10, "topic_1", getKafkaStruct(), 2,
                currentTimestamp + 200, null,
                getKafkaStruct(), null, ClickHouseConverter.CDC_OPERATION.CREATE);
        ch3.setTs_ms(currentTimestamp);

        ClickHouseStruct ch4 = new ClickHouseStruct(10, "topic_1", getKafkaStruct(), 2,
                currentTimestamp + 300, null,
                getKafkaStruct(), null, ClickHouseConverter.CDC_OPERATION.CREATE);
        ch4.setTs_ms(currentTimestamp);

        ClickHouseStruct ch5 = new ClickHouseStruct(10, "topic_1", getKafkaStruct(), 2,
                currentTimestamp + 500, null,
                getKafkaStruct(), null, ClickHouseConverter.CDC_OPERATION.CREATE);
        ch5.setTs_ms(currentTimestamp);

        Thread.sleep(1000);
        ClickHouseStruct ch6 = new ClickHouseStruct(10, "topic_1", getKafkaStruct(), 2,
                currentTimestamp + 1000, null,
                getKafkaStruct(), null, ClickHouseConverter.CDC_OPERATION.CREATE);
        ch6.setTs_ms(currentTimestamp);

        // Make a list of ch1, ch2, ch3 and ch4
        List<ClickHouseStruct> clickHouseStructs = Arrays.asList(ch1, ch2, ch3, ch4, ch5);
        VersionSequencer.addVersion(clickHouseStructs);

        Thread.sleep(1000);
        // Add ch5 and ch6
        List<ClickHouseStruct> clickHouseStructs2 = Arrays.asList(ch5, ch6);
        VersionSequencer.addVersion(clickHouseStructs2);

        // Check if the sequence numbers are unique
        assertTrue(clickHouseStructs.get(0).getSequenceNumber() < clickHouseStructs.get(1).getSequenceNumber());
        assertTrue(clickHouseStructs.get(1).getSequenceNumber() < clickHouseStructs.get(2).getSequenceNumber());
        assertTrue(clickHouseStructs.get(2).getSequenceNumber() < clickHouseStructs.get(3).getSequenceNumber());


        // Validate ch5 and ch6
        assertTrue(clickHouseStructs2.get(0).getSequenceNumber() < clickHouseStructs2.get(1).getSequenceNumber());

        assertTrue(clickHouseStructs.get(3).getSequenceNumber() < clickHouseStructs2.get(0).getSequenceNumber());


    }

    /**
     * Puts the static version-sequence state back to what a freshly started
     * JVM has, so a test observes the real start/resume seeding rather than
     * whatever an earlier test left behind. The fields are the production
     * statics themselves (spec 02.02 §2), not copies.
     */
    private static void resetSequenceStateAsAfterRestart() {
        VersionSequencer.sequenceNumber = VersionSequencer.SEQUENCE_START;
        VersionSequencer.sequenceAnchorTs = 0L;
        VersionSequencer.sequenceHighWaterPosition = null;
        VersionSequencer.sequenceHighWaterEffectiveTs = 0L;
        VersionSequencer.sequenceMaxSourceTs = 0L;
    }

    /** Counter component of a version emitted by nextSequenceNumber (spec 02.01 §3.2). */
    private static long counterOf(long version, long effectiveTs) {
        return version - effectiveTs * 1_000_000L;
    }

    /**
     * The reset boundary is NOT one second. nextSequenceNumber computes
     * {@code diff = (int) ((effectiveTs - sequenceAnchorTs) / 1000)} and resets
     * only when {@code diff > 1}, i.e. when the clock has advanced by at least
     * 2000 ms past the anchor (spec 02.03 §3.2). An advance of 1500 ms keeps
     * incrementing; an advance of 2500 ms resets to SEQUENCE_START and moves
     * the anchor.
     */
    @Test
    @DisplayName("Should reset sequence number only once the source clock is 2000 ms past the anchor")
    public void shouldResetSequenceNumberWhenSecondHasPassed() {
        resetSequenceStateAsAfterRestart();
        final long ts = 1_757_900_000_000L;
        SourcePosition p1 = SourcePosition.ofBinlog("mysql-bin.000010", 100L, 0);
        SourcePosition p2 = SourcePosition.ofBinlog("mysql-bin.000010", 200L, 0);
        SourcePosition p3 = SourcePosition.ofBinlog("mysql-bin.000010", 300L, 0);

        long first = VersionSequencer.nextSequenceNumber(ts, p1);
        assertEquals("first record after start seeds the counter at SEQUENCE_START_INITIAL and increments once",
                VersionSequencer.SEQUENCE_START_INITIAL + 1, counterOf(first, ts));
        assertEquals("the anchor is the first record's timestamp",
                ts, VersionSequencer.sequenceAnchorTs);

        long plus1500 = VersionSequencer.nextSequenceNumber(ts + 1500, p2);
        assertEquals("1500 ms past the anchor yields diff == 1, which does NOT reset: the counter keeps incrementing",
                VersionSequencer.SEQUENCE_START_INITIAL + 2, counterOf(plus1500, ts + 1500));
        assertEquals("no reset, so the anchor has not moved",
                ts, VersionSequencer.sequenceAnchorTs);

        long plus2500 = VersionSequencer.nextSequenceNumber(ts + 2500, p3);
        assertEquals("2500 ms past the anchor yields diff == 2, which resets the counter to SEQUENCE_START",
                VersionSequencer.SEQUENCE_START, counterOf(plus2500, ts + 2500));
        assertEquals("the reset re-anchors the window on the resetting record's timestamp",
                ts + 2500, VersionSequencer.sequenceAnchorTs);

        assertTrue("versions stay strictly increasing across the boundary within one run",
                first < plus1500 && plus1500 < plus2500);
    }

    /**
     * The restart boundary (spec 02.02 §3.5, 02.04 §3.2), through the real
     * statics. A source lagging 30 s behind the connector clock {@code W}: the
     * first run versions a row at {@code W-40000}, sees a heartbeat carrying
     * {@code W}, then versions the key's write at {@code W-30000}. The process
     * restarts; the floor is seeded from the high-water mark ({@code v1}, the
     * last version handed off); a genuinely newer write of the key at
     * {@code W-25000} (next binlog position) must out-rank {@code v1}.
     *
     * <p>Before the fix this exact sequence gave {@code v2 < v1}: the heartbeat
     * pinned the floor to {@code W}, so {@code v1} was clamped to
     * {@code W*1e6 + 1e9 + 1}, while the restart put the floor back at 0 and
     * {@code v2 = (W-25000)*1e6 + 5e8 + 1}. The window was the lag plus the
     * seed carry, not the ~1 ms of the arithmetic example in spec 02.01 §4 --
     * which is why this test lags by 25-40 s rather than 1 ms.</p>
     */
    @Test
    @DisplayName("A newer event versioned after a seeded restart ranks above the older pre-restart event")
    public void newerEventAfterSeededRestartRanksAboveOlderPreRestartEvent() throws InterruptedException {
        final long connectorClock = 1_787_635_797_000L; // W
        SourcePosition p400 = SourcePosition.ofBinlog("mysql-bin.000020", 400L, 0);
        SourcePosition p500 = SourcePosition.ofBinlog("mysql-bin.000020", 500L, 0);
        SourcePosition p600 = SourcePosition.ofBinlog("mysql-bin.000020", 600L, 0);

        // Run 1.
        resetSequenceStateAsAfterRestart();
        VersionSequencer.nextSequenceNumber(connectorClock - 40_000, p400);
        runControlRecordBatch(heartbeatAt(connectorClock));
        long v1 = VersionSequencer.nextSequenceNumber(connectorClock - 30_000, p500);

        // Restart: the statics are fresh; the engine seeds the floor from the
        // durable high-water mark, which is at least v1.
        resetSequenceStateAsAfterRestart();
        VersionSequencer.seedVersionFloor(v1);
        long v2 = VersionSequencer.nextSequenceNumber(connectorClock - 25_000, p600);

        assertTrue("the newer post-restart write (" + v2 + ") must out-rank the older pre-restart "
                        + "write (" + v1 + "); ReplacingMergeTree keeps the stale row otherwise",
                v2 > v1);
        assertTrue("the floor was seeded at floorDiv(v1, 1e6) + 1 before the first record",
                VersionSequencer.sequenceMaxSourceTs >= Math.floorDiv(v1, 1_000_000L) + 1);
        assertEquals("the counter still starts in the 500m domain after a start: the seed changes "
                        + "the floor, not the 2.8.0 arithmetic",
                VersionSequencer.SEQUENCE_START_INITIAL + 1,
                counterOf(v2, connectorClock - 25_000));

        resetSequenceStateAsAfterRestart();
    }

    /**
     * The seed carry window (spec 02.01 §4), which the heartbeat exclusion alone
     * does not close: an older event versioned with the steady-state 1000m
     * counter, a restart, and a genuinely newer event 1 ms later (next binlog
     * position) versioned with the 500m start seed. Without the seeded floor
     * {@code (T+1)*1e6 + 5e8 + 1 < T*1e6 + 1e9}; with it the newer event is
     * clamped to {@code T + 1001} and out-ranks the older one. This is the
     * former known-defect pin, flipped into the guarantee.
     */
    @Test
    @DisplayName("A newer event 1 ms after the last pre-restart event ranks above it after a seeded restart")
    public void newerEventOneMillisecondAfterSeededRestartRanksAboveOlderPreRestartEvent() {
        final long olderTs = 1_787_635_797_000L;
        SourcePosition olderPos = SourcePosition.ofBinlog("mysql-bin.000020", 500L, 0);
        SourcePosition newerPos = SourcePosition.ofBinlog("mysql-bin.000020", 600L, 0);

        resetSequenceStateAsAfterRestart();
        VersionSequencer.nextSequenceNumber(olderTs - 10_000, SourcePosition.ofBinlog("mysql-bin.000020", 400L, 0));
        long olderBeforeRestart = VersionSequencer.nextSequenceNumber(olderTs, olderPos);
        assertEquals("precondition: the pre-restart write carries the steady-state seed",
                VersionSequencer.SEQUENCE_START, counterOf(olderBeforeRestart, olderTs));

        resetSequenceStateAsAfterRestart();
        VersionSequencer.seedVersionFloor(olderBeforeRestart);
        long newerAfterRestart = VersionSequencer.nextSequenceNumber(olderTs + 1, newerPos);

        assertTrue("newer(" + newerAfterRestart + ") must out-rank older(" + olderBeforeRestart
                        + "); before the seeded floor it did not", newerAfterRestart > olderBeforeRestart);
        assertEquals("the newer event is clamped to the seeded slot floorDiv(older, 1e6) + 1 = T + 1001",
                olderTs + 1001, VersionSequencer.sequenceMaxSourceTs);
        assertEquals("and still carries the 500m start seed: the arithmetic is the 2.8.0 arithmetic",
                VersionSequencer.SEQUENCE_START_INITIAL + 1,
                counterOf(newerAfterRestart, olderTs + 1001));

        resetSequenceStateAsAfterRestart();
    }

    /**
     * {@code seedVersionFloor} only ever raises the floor: a lower or non-positive
     * seed is ignored, and the floor it establishes is
     * {@code floorDiv(highWater, 1e6) + 1} -- the first whole-millisecond slot
     * strictly above the high-water version (spec 02.02 §3.5).
     */
    @Test
    @DisplayName("seedVersionFloor raises the floor to floorDiv(v, 1e6) + 1 and never lowers it")
    public void seedVersionFloorRaisesButNeverLowersTheFloor() {
        resetSequenceStateAsAfterRestart();
        final long highWater = 1_787_635_797_000L * 1_000_000L + 1_000_000_000L + 7;

        assertEquals(0L, VersionSequencer.seedVersionFloor(0L));
        assertEquals(0L, VersionSequencer.seedVersionFloor(-5L));
        assertEquals("a non-positive high-water mark leaves the floor untouched",
                0L, VersionSequencer.sequenceMaxSourceTs);

        long floor = VersionSequencer.seedVersionFloor(highWater);
        assertEquals(Math.floorDiv(highWater, 1_000_000L) + 1, floor);
        assertEquals(floor, VersionSequencer.sequenceMaxSourceTs);
        assertTrue("the seeded slot lies strictly above the high-water version",
                floor * 1_000_000L > highWater);

        long lower = VersionSequencer.seedVersionFloor(highWater - 5_000L * 1_000_000L);
        assertEquals("a lower seed (e.g. a re-setup in the same JVM) never lowers the floor",
                floor, lower);
        assertEquals(floor, VersionSequencer.sequenceMaxSourceTs);

        assertEquals("the anchor and counter are left to their start-of-run rules",
                0L, VersionSequencer.sequenceAnchorTs);
        assertEquals(null, VersionSequencer.sequenceHighWaterPosition);

        resetSequenceStateAsAfterRestart();
    }

    /**
     * A heartbeat carries the connector's wall clock, not a source commit time,
     * and produces no row; it must not enter the version sequence (spec 02.02
     * §3.2, 01.06 §3.1). Before the fix every control record went through
     * {@code nextSequenceNumber(envelopeTs, null)} and pinned the floor to the
     * connector clock, which is the lag-sized part of the restart window.
     */
    @Test
    @DisplayName("A heartbeat and a transaction-metadata record leave the version-sequence statics unchanged")
    public void heartbeatAndTransactionMetadataDoNotTouchTheSequenceState() throws InterruptedException {
        final long sourceClock = 1_787_635_797_000L - 40_000;
        final long connectorClock = 1_787_635_797_000L;
        resetSequenceStateAsAfterRestart();
        VersionSequencer.nextSequenceNumber(sourceClock,
                SourcePosition.ofBinlog("mysql-bin.000020", 400L, 0));
        List<Object> before = sequenceState();

        runControlRecordBatch(heartbeatAt(connectorClock));
        assertEquals("a heartbeat must not raise the floor, move the anchor, touch the counter or "
                + "the high-water position", before, sequenceState());

        runControlRecordBatch(transactionMetadataAt(connectorClock));
        assertEquals("a transaction-metadata record must not touch the sequence state either",
                before, sequenceState());

        assertEquals("the floor stays at the source clock", sourceClock,
                VersionSequencer.sequenceMaxSourceTs);
        resetSequenceStateAsAfterRestart();
    }

    /**
     * After a restart the high-water position is empty, so the events Debezium
     * re-publishes from the committed offset are first deliveries to the new run:
     * they are clamped to the seeded floor and rank above the old run (spec
     * 02.04 §3.2). This replaces the earlier reading that post-restart
     * redeliveries keep their own (older) timestamps.
     */
    @Test
    @DisplayName("A replayed event after a seeded restart is clamped above the old run's highest version")
    public void replayAfterSeededRestartIsClampedAboveTheOldRun() {
        final long ts = 1_757_900_000_000L;
        SourcePosition p100 = SourcePosition.ofBinlog("mysql-bin.000007", 100L, 0);
        SourcePosition p200 = SourcePosition.ofBinlog("mysql-bin.000007", 200L, 0);
        SourcePosition p300 = SourcePosition.ofBinlog("mysql-bin.000007", 300L, 0);

        resetSequenceStateAsAfterRestart();
        VersionSequencer.nextSequenceNumber(ts, p100);
        long oldRunHighest = VersionSequencer.nextSequenceNumber(ts + 3_000, p200);

        resetSequenceStateAsAfterRestart();
        VersionSequencer.seedVersionFloor(oldRunHighest);
        long replayedFirst = VersionSequencer.nextSequenceNumber(ts, p100);
        long replayedSecond = VersionSequencer.nextSequenceNumber(ts + 3_000, p200);
        long genuinelyNew = VersionSequencer.nextSequenceNumber(ts + 3_100, p300);

        assertTrue("the replayed copy is a first delivery to the new run and ranks above the old run",
                replayedFirst > oldRunHighest);
        assertTrue("the replay stays in log order", replayedSecond > replayedFirst);
        assertTrue("a genuinely new event ranks above the replay and the old run",
                genuinelyNew > replayedSecond);
        resetSequenceStateAsAfterRestart();
    }

    @Test
    @DisplayName("Should ignore DDL statements matching regex patterns")
    public void shouldIgnoreDDLMatchingRegexPatterns() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        String ddlToIgnore = "ALTER TABLE trade_prod.bundle_detail analyze PARTITION p20230106";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnore));

        String ddlNotToIgnore = "ALTER TABLE trade_prod.bundle_detail ADD COLUMN new_column INT";
        assertFalse(capture.checkDDLAgainstRegexPatterns(ddlNotToIgnore));
    }

    @Test
    @DisplayName("Should ignore ADD PARTITION DDL statements")
    public void shouldIgnoreAddPartitionDDL() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        String ddlToIgnore = "ALTER TABLE trade_prod.bundle_detail ADD PARTITION (p20230106)";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnore));

        // Test case insensitivity
        String ddlToIgnoreCaseInsensitive = "alter table trade_prod.bundle_detail add partition (p20230106)";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnoreCaseInsensitive));
    }

    @Test
    @DisplayName("Should ignore DROP PARTITION DDL statements")
    public void shouldIgnoreDropPartitionDDL() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        String ddlToIgnore = "ALTER TABLE trade_prod.bundle_detail DROP PARTITION p20230106";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnore));

        // Test case insensitivity
        String ddlToIgnoreCaseInsensitive = "alter table trade_prod.bundle_detail drop partition p20230106";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnoreCaseInsensitive));
    }

    /**
     * A rename must invalidate the cached writer for the OLD table name as well
     * as the new one. Debezium's tableChanges entry identifies a renamed table
     * by its NEW name only, so the old name has to be recovered from the DDL
     * text -- otherwise a writer keyed to the old name keeps inserting against
     * a table that no longer exists.
     */
    @Test
    @DisplayName("RENAME TABLE yields both the source and the destination table")
    public void shouldExtractBothSidesOfRenameTable() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        List<String> names = DdlTableNames.renamed("RENAME TABLE orders TO orders_archive");

        assertTrue("source table must be invalidated", names.contains("orders"));
        assertTrue("destination table must be invalidated", names.contains("orders_archive"));
    }

    @Test
    @DisplayName("ALTER TABLE ... RENAME TO yields both the source and the destination table")
    public void shouldExtractBothSidesOfAlterTableRename() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        List<String> names = DdlTableNames.renamed("ALTER TABLE orders RENAME TO orders_archive");

        assertTrue("source table must be invalidated", names.contains("orders"));
        assertTrue("destination table must be invalidated", names.contains("orders_archive"));
    }

    /**
     * Guards against a keyword suffix being mistaken for a table name: an
     * unanchored exclusion of the RENAME keyword still lets the scan resume one
     * character in and match "ENAME" as the rename source, which would
     * invalidate a table that does not exist and mask the real one.
     */
    @Test
    @DisplayName("ALTER TABLE ... RENAME TO yields exactly two tables, no keyword fragments")
    public void shouldNotExtractKeywordFragmentsFromAlterTableRename() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        List<String> names = DdlTableNames.renamed("ALTER TABLE orders RENAME TO orders_archive");

        assertEquals("only the two real tables may be returned", 2, names.size());
        assertFalse("a fragment of the RENAME keyword must not be treated as a table",
                names.contains("ENAME"));
    }

    @Test
    @DisplayName("Database qualifiers and quoting are stripped from renamed table names")
    public void shouldStripQualifiersAndQuotingFromRenamedNames() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        List<String> names = DdlTableNames.renamed(
                "RENAME TABLE `shop`.`orders` TO `shop`.`orders_archive`");

        assertTrue("source table must be invalidated", names.contains("orders"));
        assertTrue("destination table must be invalidated", names.contains("orders_archive"));
    }

    @Test
    @DisplayName("A multi-pair RENAME TABLE yields every table involved")
    public void shouldExtractEveryPairOfMultiRename() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        List<String> names = DdlTableNames.renamed("RENAME TABLE a TO b, c TO d");

        assertTrue(names.contains("a"));
        assertTrue(names.contains("b"));
        assertTrue(names.contains("c"));
        assertTrue(names.contains("d"));
    }

    @Test
    @DisplayName("A DDL with no rename yields no table names")
    public void shouldReturnNothingForNonRenameDDL() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();

        assertTrue(DdlTableNames.renamed(
                "ALTER TABLE orders ADD COLUMN total INT").isEmpty());
        assertTrue(DdlTableNames.renamed("").isEmpty());
        assertTrue(DdlTableNames.renamed(null).isEmpty());
    }

    /** Builds a schema-change event carrying the given DDL statement. */
    private static ChangeEvent<SourceRecord, SourceRecord> ddlEvent(String ddl) {
        return ddlEvent(ddl, "DDL");
    }

    /**
     * Builds a schema-change event whose DDL field carries the given name.
     * Debezium spells it differently across connectors, and Struct.get is
     * case-sensitive, so both spellings must resolve.
     */
    private static ChangeEvent<SourceRecord, SourceRecord> ddlEvent(String ddl, String fieldName) {
        // Debezium's envelope always carries ts_ms; the batch loop reads it to
        // anchor the record's version before the DDL branch is reached.
        Schema schema = SchemaBuilder.struct()
                .field(fieldName, Schema.OPTIONAL_STRING_SCHEMA)
                .field("ts_ms", Schema.INT64_SCHEMA)
                .build();
        Struct value = new Struct(schema);
        value.put("ts_ms", 1_758_000_000_000L);
        if (ddl != null) {
            value.put(fieldName, ddl);
        }
        SourceRecord record = new SourceRecord(null, null, "topic", schema, value);
        return new ChangeEvent<SourceRecord, SourceRecord>() {
            @Override
            public SourceRecord key() {
                return null;
            }

            @Override
            public SourceRecord value() {
                return record;
            }

            @Override
            public String destination() {
                return "topic";
            }

            @Override
            public Integer partition() {
                return null;
            }
        };
    }

    /**
     * Builds a row-change event (it carries {@code op}, so it is not a control
     * record) with an envelope {@code ts_ms}, the field every version assignment
     * reads.
     */
    private static ChangeEvent<SourceRecord, SourceRecord> rowEventWithTs(long tsMs) {
        Schema schema = SchemaBuilder.struct()
                .field("op", Schema.STRING_SCHEMA)
                .field("ts_ms", Schema.INT64_SCHEMA)
                .field("id", Schema.INT32_SCHEMA)
                .build();
        Struct value = new Struct(schema);
        value.put("op", "c");
        value.put("ts_ms", tsMs);
        value.put("id", 1);
        SourceRecord record = new SourceRecord(partition(), offset(), "db1.orders", schema, value);
        return changeEvent(record);
    }

    /** Builds a row-change event with no DDL field at all. */
    private static ChangeEvent<SourceRecord, SourceRecord> rowEvent() {
        Struct value = getKafkaStruct();
        SourceRecord record = new SourceRecord(null, null, "topic", value.schema(), value);
        return new ChangeEvent<SourceRecord, SourceRecord>() {
            @Override
            public SourceRecord key() {
                return null;
            }

            @Override
            public SourceRecord value() {
                return record;
            }

            @Override
            public String destination() {
                return "topic";
            }

            @Override
            public Integer partition() {
                return null;
            }
        };
    }

    /**
     * The batch loop uses this predicate to decide when to hand pending rows
     * to the consumers before a DDL is applied. A false negative reintroduces
     * the ordering inversion; a false positive would flush on every row and
     * defeat batching, so both directions are asserted.
     */
    @Test
    @DisplayName("A DDL event is recognised so pending rows can be flushed before it")
    public void shouldRecogniseDDLRecord() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();

        assertTrue("uppercase DDL field must resolve",
                capture.isDDLRecord(ddlEvent("ALTER TABLE orders ADD COLUMN total INT", "DDL")));
        assertTrue("lowercase ddl field must resolve",
                capture.isDDLRecord(ddlEvent("ALTER TABLE orders ADD COLUMN total INT", "ddl")));
    }

    @Test
    @DisplayName("A row-change event is not treated as DDL")
    public void shouldNotTreatRowChangeAsDDL() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();

        assertFalse("a row event must not trigger a pre-DDL flush",
                capture.isDDLRecord(rowEvent()));
    }

    @Test
    @DisplayName("An empty, absent or null DDL statement is not treated as DDL")
    public void shouldNotTreatEmptyDDLAsDDL() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();

        assertFalse(capture.isDDLRecord(ddlEvent("")));
        assertFalse(capture.isDDLRecord(ddlEvent(null)));
        assertFalse(capture.isDDLRecord(null));
    }

    @Test
    @DisplayName("Should ignore REORGANIZE PARTITION DDL statements")
    public void shouldIgnoreReorganizePartitionDDL() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        String ddlToIgnore = "ALTER TABLE trade_prod.bundle_detail REORGANIZE PARTITION p20230106 INTO (p20230106_1, p20230106_2)";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnore));

        // Test case insensitivity
        String ddlToIgnoreCaseInsensitive = "alter table trade_prod.bundle_detail reorganize partition p20230106 into (p20230106_1, p20230106_2)";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnoreCaseInsensitive));
    }

    @Test
    @DisplayName("Should ignore REMOVE PARTITIONING DDL statements")
    public void shouldIgnoreRemovePartitioningDDL() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        String ddlToIgnore = "ALTER TABLE trade_prod.bundle_detail REMOVE PARTITIONING";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnore));

        // Test case insensitivity
        String ddlToIgnoreCaseInsensitive = "alter table trade_prod.bundle_detail remove partitioning";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnoreCaseInsensitive));
    }

    @Test
    @DisplayName("Should ignore TRUNCATE PARTITION DDL statements")
    public void shouldIgnoreTruncatePartitionDDL() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        String ddlToIgnore = "ALTER TABLE trade_prod.bundle_detail TRUNCATE PARTITION p20230106";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnore));

        // Test case insensitivity
        String ddlToIgnoreCaseInsensitive = "alter table trade_prod.bundle_detail truncate partition p20230106";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnoreCaseInsensitive));
    }

    @Test
    @DisplayName("Should ignore ANALYZE PARTITION DDL statements")
    public void shouldIgnoreAnalyzePartitionDDL() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        String ddlToIgnore = "ALTER TABLE trade_prod.bundle_detail ANALYZE PARTITION p20230106";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnore));

        // Test case insensitivity
        String ddlToIgnoreCaseInsensitive = "alter table trade_prod.bundle_detail analyze partition p20230106";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnoreCaseInsensitive));
    }

    @Test
    @DisplayName("Should ignore CHECK PARTITION DDL statements")
    public void shouldIgnoreCheckPartitionDDL() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        String ddlToIgnore = "ALTER TABLE trade_prod.bundle_detail CHECK PARTITION p20230106";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnore));

        // Test case insensitivity
        String ddlToIgnoreCaseInsensitive = "alter table trade_prod.bundle_detail check partition p20230106";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnoreCaseInsensitive));
    }

    @Test
    @DisplayName("Should ignore OPTIMIZE PARTITION DDL statements")
    public void shouldIgnoreOptimizePartitionDDL() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        String ddlToIgnore = "ALTER TABLE trade_prod.bundle_detail OPTIMIZE PARTITION p20230106";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnore));

        // Test case insensitivity
        String ddlToIgnoreCaseInsensitive = "alter table trade_prod.bundle_detail optimize partition p20230106";
        assertTrue(capture.checkDDLAgainstRegexPatterns(ddlToIgnoreCaseInsensitive));
    }

    @Test
    @DisplayName("A partial update event fails the engine terminally: no restart, exit 3 (spec 01.10 section 3.1)")
    public void partialUpdateEventFailsTheEngineWithoutARetry() {
        List<Integer> exitCodes = new ArrayList<>();
        IntConsumer savedHook = DebeziumChangeEventCapture.terminalFailureHook;
        DebeziumChangeEventCapture.terminalFailureHook = exitCodes::add;
        try {
            EventHeaderV4 header = new EventHeaderV4();
            header.setEventType(EventType.PARTIAL_UPDATE_ROWS_EVENT);
            BinlogEventAudit.audit(new Event(header, null));

            Properties props = new Properties();
            props.setProperty("exit.on.terminal.failure", "true");
            AtomicInteger restarts = new AtomicInteger();
            new DebeziumChangeEventCapture().handleEngineCompletion(false, "engine stopped",
                    new IOException("peer closed"), props, () -> restarts.incrementAndGet());

            assertEquals("a recreated engine would read the same partial update and stop at it again", 0, restarts.get());
            assertEquals("the process exits as a terminal failure does",
                    Collections.singletonList(DebeziumChangeEventCapture.TERMINAL_FAILURE_EXIT_CODE), exitCodes);
        } finally {
            DebeziumChangeEventCapture.terminalFailureHook = savedHook;
            BinlogEventAudit.reset();
        }
    }

    @Test
    @DisplayName("A source that cannot be read at restart spends the retry budget, then fails terminally (spec 10.04 section 3.6)")
    public void unreadableSourceAtRestartSpendsARetry() {
        List<Integer> exitCodes = new ArrayList<>();
        IntConsumer savedHook = DebeziumChangeEventCapture.terminalFailureHook;
        int savedMaxRetries = DebeziumChangeEventCapture.MAX_RETRIES;
        int savedSleep = DebeziumChangeEventCapture.SLEEP_TIME;
        DebeziumChangeEventCapture.terminalFailureHook = exitCodes::add;
        DebeziumChangeEventCapture.MAX_RETRIES = 2;
        DebeziumChangeEventCapture.SLEEP_TIME = 0;
        try {
            // 127.0.0.1:1 refuses the connection at once: the source cannot be asked.
            Properties props = new Properties();
            props.setProperty("connector.class", "io.debezium.connector.mysql.MySqlConnector");
            props.setProperty("database.hostname", "127.0.0.1");
            props.setProperty("database.port", "1");
            props.setProperty("database.user", "u");
            props.setProperty("database.password", "p");
            props.setProperty("exit.on.terminal.failure", "true");
            AtomicInteger restarts = new AtomicInteger();
            new DebeziumChangeEventCapture().handleEngineCompletion(false, "engine stopped",
                    new IOException("connection reset"), props, () -> restarts.incrementAndGet());

            assertEquals("the engine is not recreated into a source that cannot be read", 0, restarts.get());
            assertEquals("two retries are spent on the unreadable source, then the failure is terminal",
                    Collections.singletonList(DebeziumChangeEventCapture.TERMINAL_FAILURE_EXIT_CODE), exitCodes);
        } finally {
            DebeziumChangeEventCapture.terminalFailureHook = savedHook;
            DebeziumChangeEventCapture.MAX_RETRIES = savedMaxRetries;
            DebeziumChangeEventCapture.SLEEP_TIME = savedSleep;
        }
    }

    // ------------------------------------------------------------------
    // DDL record handling: the field is read by the name that matched, and a
    // DDL that cannot be read or classified is terminal instead of skipped.
    // ------------------------------------------------------------------

    private static final ThreadFactory DDL_REPORT_FACTORY = r -> {
        Thread t = new Thread(r, "ddl-record-handling-test");
        t.setDaemon(true);
        return t;
    };

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = DebeziumChangeEventCapture.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    /** The executor's pause flag lives in another package. */
    private static boolean isPaused(ClickHouseBatchExecutor executor) throws Exception {
        Field f = ClickHouseBatchExecutor.class.getDeclaredField("isPaused");
        f.setAccessible(true);
        return f.getBoolean(executor);
    }

    private static RecordingCommitter runBatchIn(DebeziumChangeEventCapture capture,
                                                 List<ChangeEvent<SourceRecord, SourceRecord>> batch,
                                                 Properties props) throws InterruptedException {
        RecordingCommitter committer = new RecordingCommitter();
        capture.handleChangeEventBatch(batch, committer, props,
                new SourceRecordParserService(), config());
        return committer;
    }

    /**
     * A DDL event whose DDL field carries a raw value of any type. Struct
     * validates on put, so the field schema is declared to match the value.
     */
    private static ChangeEvent<SourceRecord, SourceRecord> ddlEventWithRawValue(
            String fieldName, Schema fieldSchema, Object value) {
        Schema schema = SchemaBuilder.struct()
                .field(fieldName, fieldSchema)
                .field("ts_ms", Schema.INT64_SCHEMA)
                .build();
        Struct struct = new Struct(schema);
        struct.put("ts_ms", 1_758_000_000_000L);
        struct.put(fieldName, value);
        return changeEvent(new SourceRecord(null, null, "topic", schema, struct));
    }

    /** Drives the real {@code processEveryChangeRecord} with no parser and no config. */
    private static Object invokeProcess(DebeziumChangeEventCapture capture,
                                        ChangeEvent<SourceRecord, SourceRecord> record,
                                        Properties props) throws Exception {
        return invokeProcess(capture, record, props, null);
    }

    private static Object invokeProcess(DebeziumChangeEventCapture capture,
                                        ChangeEvent<SourceRecord, SourceRecord> record,
                                        Properties props,
                                        DebeziumEngine.RecordCommitter<ChangeEvent<SourceRecord, SourceRecord>> committer)
            throws Exception {
        return invokeProcess(capture, record, props, null,
                new VersionSequencer.VersionAssignment(1_000_000_001L, 1_000L), committer);
    }

    private static Object invokeProcess(DebeziumChangeEventCapture capture,
                                        ChangeEvent<SourceRecord, SourceRecord> record,
                                        Properties props,
                                        DebeziumRecordParserService parser,
                                        VersionSequencer.VersionAssignment assignment,
                                        DebeziumEngine.RecordCommitter<ChangeEvent<SourceRecord, SourceRecord>> committer)
            throws Exception {
        Method m = DebeziumChangeEventCapture.class.getDeclaredMethod(
                "processEveryChangeRecord",
                Properties.class,
                ChangeEvent.class,
                DebeziumRecordParserService.class,
                ClickHouseSinkConnectorConfig.class,
                DebeziumEngine.RecordCommitter.class,
                boolean.class,
                VersionSequencer.VersionAssignment.class);
        m.setAccessible(true);
        try {
            return m.invoke(capture, props, record, parser, null, committer, true, assignment);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw ite;
        }
    }

    /**
     * A default-valued config that never opens a ClickHouse pool, so a DDL
     * whose execution fails in a unit test cannot try to reach a real server.
     */
    private static ClickHouseSinkConnectorConfig noPoolConfig() {
        Map<String, String> props = new HashMap<>();
        ClickHouseSinkConnectorConfig.setDefaultValues(props);
        props.put(ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_DISABLE.toString(), "true");
        props.put(ClickHouseSinkConnectorConfigVariables.DDL_SCHEMA_CHANGE_TIMEOUT_MS.toString(), "200");
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    /**
     * Debezium spells the statement field {@code "ddl"} on most MySQL streams
     * but {@code "DDL"} on others. The field is located case-insensitively, so
     * it must then be read back by the name that actually matched: reading the
     * hard-coded {@code "ddl"} threw {@code DataException} for every uppercase
     * event, and the catch-all logged and dropped the statement -- no apply,
     * no ignore, no barrier, and the row stream kept advancing.
     */
    @Test
    @DisplayName("An uppercase DDL field matched by ignore.ddl.regex is ignored, and the stream advances")
    public void uppercaseDdlFieldIsIgnoredByItsMatchingRule() throws Exception {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        String statement = "ALTER TABLE orders ADD COLUMN note VARCHAR(64)";
        Properties props = new Properties();
        props.setProperty(SinkConnectorLightWeightConfig.IGNORE_DDL_REGEX, ".*ADD COLUMN.*");

        RecordingCommitter committer = runBatchIn(capture,
                Arrays.asList(ddlEvent(statement), heartbeatAt(1_758_000_000_000L)), props);

        assertEquals("the ignore rule must be evaluated for an uppercase field; pre-fix the statement "
                        + "could not even be read, so it was logged and dropped",
                statement, capture.getLastIgnoredDDL());
        assertEquals("the trailing heartbeat's offset is committed once nothing is in flight; the DDL "
                        + "itself is ignored, so it applies nothing and takes no barrier",
                1, committer.processed.size());
        assertEquals(1, committer.batchesFinished);
    }

    /**
     * The same uppercase field, with no ignore rule: the statement reaches the
     * apply path, where a failure must escape as {@link DDLReplicationException}
     * and leave the offset behind it. Pre-fix the {@code DataException} from
     * reading the field was swallowed, the method returned null, and the caller
     * treated the DDL as handled.
     */
    @Test
    @DisplayName("An uppercase DDL field that is not ignored halts the pipeline instead of being dropped")
    public void uppercaseDdlFieldThatIsNotIgnoredIsLoud() throws Exception {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        setField(capture, "executor", null);
        setField(capture, "pgConfig", new PostgresConnectorConfig(new Properties()));
        capture.setWriter(new com.altinity.clickhouse.sink.connector.db.BaseDbWriter(
                "localhost", 8123, "system", "default", "", noPoolConfig(),
                rejectingConnection()));
        String statement = "ALTER TABLE orders ADD COLUMN total INT";
        RecordingCommitter committer = new RecordingCommitter();

        DDLReplicationException thrown = assertThrows(DDLReplicationException.class,
                () -> capture.handleChangeEventBatch(Collections.singletonList(ddlEvent(statement)),
                        committer, new Properties(), new SourceRecordParserService(), noPoolConfig()),
                "a DDL that cannot be applied must halt the engine, not be acknowledged and skipped");

        assertTrue("the loud failure names the statement it refused: " + thrown.getMessage(),
                thrown.getMessage().contains(statement));
        assertTrue("no offset may be staged for a DDL that never reached ClickHouse",
                committer.processed.isEmpty());
        assertEquals(0, committer.batchesFinished);
    }

    /**
     * An {@code ignore.ddl.regex} that does not compile makes every DDL
     * unclassifiable: the statement cannot be applied AND cannot be ignored, so
     * skipping it is a silent schema divergence. This is a regression guard,
     * not a bug reproduction -- the rule compiler already raises
     * {@link DDLReplicationException}, which the outer re-throw preserves, so
     * it passed before the fix as well. It pins the two properties the fix
     * must keep: the syntax error stays the cause, and the trailing heartbeat
     * does not commit past the refused DDL.
     */
    @Test
    @DisplayName("An ignore.ddl.regex that does not compile halts the pipeline with its syntax error as cause")
    public void malformedIgnoreRuleHaltsThePipelineEvenWithATrailingHeartbeat() throws Exception {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        String statement = "ALTER TABLE orders ADD COLUMN note VARCHAR(64)";
        Properties props = new Properties();
        props.setProperty(SinkConnectorLightWeightConfig.IGNORE_DDL_REGEX, "[unclosed");
        RecordingCommitter committer = new RecordingCommitter();

        DDLReplicationException thrown = assertThrows(DDLReplicationException.class,
                () -> capture.handleChangeEventBatch(
                        Arrays.asList(ddlEvent(statement, "ddl"), heartbeatAt(1_758_000_000_000L)),
                        committer, props, new SourceRecordParserService(), config()),
                "a DDL that cannot be classified must stop the engine, not be logged and "
                        + "dropped while the trailing heartbeat commits past it");

        assertTrue("the syntax error must be preserved as the cause, so the log names the bad rule",
                thrown.getCause() instanceof java.util.regex.PatternSyntaxException);
        assertTrue("the heartbeat that follows the refused DDL must not commit either",
                committer.processed.isEmpty());
        assertEquals(0, committer.batchesFinished);
    }

    /**
     * A valid rule against a lowercase field is ignored with no barrier at
     * all: the statement changes nothing, so there is nothing for the drain to
     * protect. Its offset is still committed once the pipeline is quiescent.
     */
    @Test
    @DisplayName("A lowercase DDL matched by a valid ignore.ddl.regex is skipped without draining")
    public void validIgnoreRuleOnLowercaseFieldSkipsWithoutADrain() throws Exception {
        String statement = "ALTER TABLE orders ADD COLUMN note VARCHAR(64)";
        Properties props = new Properties();
        props.setProperty(SinkConnectorLightWeightConfig.IGNORE_DDL_REGEX, ".*ADD COLUMN.*");

        ClickHouseBatchExecutor executor = new ClickHouseBatchExecutor(1, DDL_REPORT_FACTORY);
        LinkedBlockingQueue<List<ClickHouseStruct>> records = new LinkedBlockingQueue<>();
        records.put(new ArrayList<>());
        try {
            DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
            setField(capture, "executor", executor);
            setField(capture, "records", records);

            Object result = assertDoesNotThrow(
                    () -> invokeProcess(capture, ddlEvent(statement, "ddl"), props),
                    "an ignored DDL is not applied, so it must not fail either");
            assertNull("an ignored DDL produces no row", result);
            assertEquals(statement, capture.getLastIgnoredDDL());
            assertEquals("the queued batch is left for the writers; an ignored DDL drains nothing",
                    1, records.size());
            assertFalse("the pool must not be paused for a statement that is not applied",
                    isPaused(executor));
        } finally {
            executor.shutdownNow();
        }

        RecordingCommitter committer = runBatchIn(new DebeziumChangeEventCapture(),
                Arrays.asList(ddlEvent(statement, "ddl"), heartbeatAt(1_758_000_000_000L)), props);
        assertEquals("with nothing in flight the ignored DDL's successor commits the position",
                1, committer.processed.size());
        assertEquals(1, committer.batchesFinished);
    }

    /**
     * A statement field that does not hold a String cannot be read as DDL.
     * Pre-fix the {@code ClassCastException} was swallowed; because the value
     * was not a String, the record was not recognised as DDL either, so it fell
     * through to the control-record path and its offset was committed -- the
     * schema change was lost with the durable position moved past it.
     */
    @Test
    @DisplayName("A non-String DDL value halts the pipeline instead of being committed as a control record")
    public void nonStringDdlValueIsLoudAndCommitsNothing() throws Exception {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        ChangeEvent<SourceRecord, SourceRecord> event =
                ddlEventWithRawValue("ddl", Schema.INT32_SCHEMA, 42);
        RecordingCommitter committer = new RecordingCommitter();

        DDLReplicationException thrown = assertThrows(DDLReplicationException.class,
                () -> capture.handleChangeEventBatch(Collections.singletonList(event), committer,
                        new Properties(), new SourceRecordParserService(), config()),
                "a schema-change field that is not a String must stop the engine; pre-fix the "
                        + "record was treated as a control record and its offset committed");

        assertTrue("the failure names the field: " + thrown.getMessage(),
                thrown.getMessage().contains("ddl"));
        assertTrue("no offset may be staged for a record that was never applied",
                committer.processed.isEmpty());
        assertEquals(0, committer.batchesFinished);
    }

    /**
     * Classifying a DDL reads the record's source offset (its {@code snapshot}
     * state) before the barrier and before the apply. A failure there is not a
     * {@link DDLReplicationException} by type, so without a guard around the
     * whole DDL branch it reached the catch-all, was logged, and the method
     * returned null -- the statement was acknowledged and skipped. Every
     * classification failure must reach the caller as
     * {@link DDLReplicationException}, keeping the original cause.
     */
    @Test
    @DisplayName("A failure while classifying a DDL halts the pipeline with its cause instead of dropping it")
    public void classificationFailureIsWrappedAndHalts() throws Exception {
        String statement = "ALTER TABLE orders ADD COLUMN note VARCHAR(64)";
        Schema schema = SchemaBuilder.struct()
                .field("ddl", Schema.OPTIONAL_STRING_SCHEMA)
                .field("ts_ms", Schema.INT64_SCHEMA)
                .build();
        Struct value = new Struct(schema);
        value.put("ddl", statement);
        value.put("ts_ms", 1_758_000_000_000L);
        SourceRecord unreadableOffset = new SourceRecord(partition(), offset(), "db1.orders",
                schema, value) {
            @Override
            public java.util.Map<String, ?> sourceOffset() {
                throw new IllegalStateException("test: the source offset is unreadable");
            }
        };

        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        RecordingCommitter committer = new RecordingCommitter();

        DDLReplicationException thrown = assertThrows(DDLReplicationException.class,
                () -> capture.handleChangeEventBatch(Collections.singletonList(changeEvent(unreadableOffset)),
                        committer, new Properties(), new SourceRecordParserService(), config()),
                "a DDL that cannot be classified must stop the engine, not be acknowledged");

        assertTrue("the original failure must be preserved as the cause: " + thrown.getCause(),
                thrown.getCause() instanceof IllegalStateException);
        assertTrue(committer.processed.isEmpty());
        assertEquals(0, committer.batchesFinished);
    }

    /**
     * A Struct whose schema is not available is not a control record and not a
     * row that can be written. Any unexpected failure on such a record must
     * leave as {@link RecordReplicationException} with the original failure as
     * its cause -- never as a quiet skip (the caller would then acknowledge the
     * offset) and never as an unversioned row returned to the writers.
     */
    @Test
    @DisplayName("An unexpected failure on a non-control record is terminal and keeps its cause")
    public void unexpectedFailureOnNonControlRecordIsTerminalWithItsCause() throws Exception {
        Schema schema = SchemaBuilder.struct()
                .field("op", Schema.STRING_SCHEMA)
                .field("ts_ms", Schema.INT64_SCHEMA)
                .build();
        // Struct validates the schema at construction and every accessor goes
        // through schema(); this stub reports no schema, so the first field read
        // fails with an NPE -- the shape the failing path must handle rather
        // than skip.
        Struct schemaLess = new Struct(schema) {
            @Override
            public Schema schema() {
                return null;
            }
        };
        ChangeEvent<SourceRecord, SourceRecord> event =
                changeEvent(new SourceRecord(partition(), offset(), "db1.orders", schema, schemaLess));

        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        RecordingCommitter committer = new RecordingCommitter();
        Properties props = new Properties();
        VersionSequencer.VersionAssignment assignment =
                new VersionSequencer.VersionAssignment(1_000_000_001L, 1_000L);

        RecordReplicationException thrown = assertThrows(RecordReplicationException.class,
                () -> invokeProcess(capture, event, props, null, assignment, committer),
                "an unexpected failure on a non-control record must not be swallowed and returned as "
                        + "a null row, which the caller acknowledges like a heartbeat");

        assertTrue("the original failure must be preserved as the cause: " + thrown.getCause(),
                thrown.getCause() instanceof NullPointerException);
        assertTrue("no offset may be staged for a record that produced no row",
                committer.processed.isEmpty());
        assertEquals(0, committer.batchesFinished);
    }

    /**
     * The same rule for a failure AFTER the row was parsed: a horizon that
     * cannot be persisted must not leave an unversioned row behind. Pre-fix the
     * failure was logged and the parsed-but-unversioned row was returned to the
     * writers, out of order and without a version.
     */
    @Test
    @DisplayName("A post-parse failure throws instead of returning an unversioned row")
    public void postParseFailureIsTerminalInsteadOfReturningAnUnversionedRow() throws Exception {
        ChangeEvent<SourceRecord, SourceRecord> event = rowEventWithTs(1_000L);
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        // A real horizon with no usable connection: one write attempt, no
        // retries, so persisting fails at once with the connection error.
        setField(capture, "versionHighWaterMark",
                new VersionHighWaterMark(() -> null, "db.replica_source_info",
                        System::currentTimeMillis, 1, 0L));
        RecordingCommitter committer = new RecordingCommitter();

        RecordReplicationException thrown = assertThrows(RecordReplicationException.class,
                () -> invokeProcess(capture, event, new Properties(), parserReturningRow(), null, committer),
                "a parsed row that could not be versioned must not be handed to the writers");

        assertTrue("the original failure must be preserved as the cause: " + thrown.getCause(),
                thrown.getCause() instanceof IllegalStateException);
        assertTrue("the message must say the record was not skipped",
                thrown.getMessage().contains("Unexpected exception processing record"));
        assertTrue(committer.processed.isEmpty());
        assertEquals(0, committer.batchesFinished);
    }

    /** A parser that produces a row for any record, as a successful parse would. */
    private static DebeziumRecordParserService parserReturningRow() {
        return (record, committer, lastRecordInBatch) -> {
            ClickHouseStruct row = new ClickHouseStruct();
            row.setTopic("db1.orders");
            row.setTs_ms(1_000L);
            row.setFile("mysql-bin.000020");
            row.setPos(450L);
            return row;
        };
    }

    /** The JDBC default value for a proxied method that has no behaviour here. */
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
        return null;
    }

    /** A JDBC connection that rejects every statement it is asked to prepare or run. */
    private static java.sql.Connection rejectingConnection() {
        java.lang.reflect.InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "isClosed":
                    return false;
                case "close":
                    return null;
                case "prepareStatement":
                case "createStatement":
                    throw new java.sql.SQLException(
                            "Code: 62. DB::Exception: Syntax error: failed at position 1");
                case "toString":
                    return "rejecting-connection";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return defaultValue(method.getReturnType());
            }
        };
        return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
                java.sql.Connection.class.getClassLoader(),
                new Class<?>[]{java.sql.Connection.class}, handler);
    }
}