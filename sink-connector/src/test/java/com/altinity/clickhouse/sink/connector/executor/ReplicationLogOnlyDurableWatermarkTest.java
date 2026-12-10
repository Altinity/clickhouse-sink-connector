package com.altinity.clickhouse.sink.connector.executor;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 12.05 sections 3.1, 3.2 and 3.3 / spec 09.01 section 3.2:
 * {@code replication_log_only} skips the data-table write, so the audit rows in
 * {@code binlog_history} are the replica and the batch may be acknowledged on the
 * strength of them.
 *
 * <p>The defect these tests pin: the log-only branch published
 * metrics but never merged into {@code durablyInsertedOffsets}, which only the
 * regular write path did. That map stayed empty for every partition, so
 * {@code ClickHouseSinkTask.preCommit()} fell through to "trust the offset
 * Connect gives us" and could commit past queued batches whose
 * {@code binlog_history} rows were never written -- silent loss of audit rows on
 * a restart.</p>
 *
 * <p>The history write needs a ClickHouse connection, so it is overridden here;
 * what is exercised is the merge (and its absence on failure), which is the
 * whole invariant.</p>
 */
public class ReplicationLogOnlyDurableWatermarkTest {

    private static final String TOPIC = "SERVER5432.testdb.orders";

    private static final Schema ROW_SCHEMA = SchemaBuilder.struct()
            .field("id", Schema.INT32_SCHEMA)
            .build();

    /**
     * A worker whose history write succeeds or throws on demand, and which never
     * opens a real connection.
     */
    private static final class HistoryWorker extends ClickHouseBatchRunnable {

        private final SQLException historyFailure;
        private int historyWrites = 0;

        HistoryWorker(ClickHouseSinkConnectorConfig config,
                      Map<TopicPartition, Long> watermark,
                      SQLException historyFailure) {
            super(new LinkedBlockingQueue<List<ClickHouseStruct>>(), config, new HashMap<>(), watermark);
            this.historyFailure = historyFailure;
        }

        @Override
        Connection openConnection(String jdbcUrl, String databaseName) {
            return null;
        }

        @Override
        void addRecordsToHistoryTable(List<ClickHouseStruct> records, String sourceTimeZone,
                                      String serverTimeZone) throws SQLException {
            historyWrites++;
            if (historyFailure != null) {
                throw historyFailure;
            }
        }

        int historyWrites() {
            return historyWrites;
        }
    }

    private static ClickHouseSinkConnectorConfig config() {
        Map<String, String> props = new HashMap<>();
        props.put("clickhouse.server.url", "127.0.0.1");
        props.put("clickhouse.server.port", "1");
        props.put("clickhouse.server.user", "default");
        props.put("clickhouse.server.password", "");
        props.put("clickhouse.server.database", "testdb");
        props.put("auto.create.tables", "false");
        props.put("single.threaded", "true");
        props.put("connection.pool.disable", "true");
        props.put("errors.max.retries", "1");
        props.put("replication.history.enable", "true");
        props.put("replication.history.replication_log_only", "true");
        props.put("connector.class",
                "com.altinity.clickhouse.sink.connector.ClickHouseSinkConnector");
        ClickHouseSinkConnectorConfig.setDefaultValues(props);
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    private static ClickHouseStruct record(int partition, long offset) {
        ClickHouseStruct record = new ClickHouseStruct(offset, TOPIC, null, partition,
                1_709_290_200_123L, null, new Struct(ROW_SCHEMA).put("id", (int) offset), null,
                ClickHouseConverter.CDC_OPERATION.CREATE);
        record.setDatabase("testdb");
        record.setTs_ms(1_709_290_200_123L);
        return record;
    }

    private static List<ClickHouseStruct> batch() {
        List<ClickHouseStruct> batch = new ArrayList<>();
        batch.add(record(0, 5L));
        batch.add(record(0, 7L));
        batch.add(record(1, 3L));
        return batch;
    }

    /** Drives the log-only branch by installing the batch as the worker's current one. */
    private static void runBatch(HistoryWorker worker, List<ClickHouseStruct> batch) throws Exception {
        worker.processBatchForTest(batch, "UTC", "UTC");
    }

    @Test
    @DisplayName("A successful log-only batch advances the durable watermark to its highest offset")
    public void logOnlySuccessAdvancesTheWatermark() throws Exception {
        Map<TopicPartition, Long> watermark = new ConcurrentHashMap<>();
        HistoryWorker worker = new HistoryWorker(config(), watermark, null);

        runBatch(worker, batch());

        assertEquals(1, worker.historyWrites(), "precondition: the audit write ran");
        assertEquals(7L, watermark.get(new TopicPartition(TOPIC, 0)),
                "partition 0's audit rows are durably written, so preCommit may commit up to 7+1; "
                        + "without this merge the map stayed empty and preCommit trusted Connect, "
                        + "committing past queued batches whose audit rows were never written");
        assertEquals(3L, watermark.get(new TopicPartition(TOPIC, 1)),
                "every partition of the batch is recorded, not only the first");
    }

    @Test
    @DisplayName("A failed log-only batch leaves the watermark untouched")
    public void logOnlyFailureDoesNotAdvanceTheWatermark() throws Exception {
        Map<TopicPartition, Long> watermark = new ConcurrentHashMap<>();
        watermark.put(new TopicPartition(TOPIC, 0), 4L);
        HistoryWorker worker = new HistoryWorker(config(), watermark,
                new SQLException("Code: 159. DB::Exception: Timeout exceeded"));

        try {
            runBatch(worker, batch());
        } catch (Exception expected) {
            // The audit write failed, so the batch fails and is retried. What
            // matters is that the watermark did not move.
        }

        assertEquals(4L, watermark.get(new TopicPartition(TOPIC, 0)),
                "a batch whose audit rows are NOT in ClickHouse must not advance the commit "
                        + "watermark: the offset would be committed past rows that were never written");
        assertTrue(watermark.get(new TopicPartition(TOPIC, 1)) == null,
                "no partition may be recorded from a batch whose audit write failed");
    }

    @Test
    @DisplayName("The watermark never moves backwards on a lower-offset redelivery")
    public void redeliveryDoesNotLowerTheWatermark() throws Exception {
        Map<TopicPartition, Long> watermark = new ConcurrentHashMap<>();
        watermark.put(new TopicPartition(TOPIC, 0), 50L);
        HistoryWorker worker = new HistoryWorker(config(), watermark, null);

        runBatch(worker, batch());

        assertEquals(50L, watermark.get(new TopicPartition(TOPIC, 0)),
                "the merge is max-per-partition, so a redelivered lower offset cannot lower it");
    }

    @Test
    @DisplayName("The merge helper is a no-op for a null or empty batch")
    public void mergeHelperToleratesEmptyInput() {
        Map<TopicPartition, Long> watermark = new ConcurrentHashMap<>();
        HistoryWorker worker = new HistoryWorker(config(), watermark, null);

        worker.mergeDurablyInsertedOffsets(null);
        worker.mergeDurablyInsertedOffsets(new ArrayList<>());

        assertTrue(watermark.isEmpty());
    }

    @Test
    @DisplayName("A record without a topic or partition is skipped, not recorded under null")
    public void mergeHelperSkipsRecordsWithoutCoordinates() {
        Map<TopicPartition, Long> watermark = new ConcurrentHashMap<>();
        HistoryWorker worker = new HistoryWorker(config(), watermark, null);

        ClickHouseStruct bare = new ClickHouseStruct();
        bare.setKafkaOffset(9L);
        List<ClickHouseStruct> records = new ArrayList<>();
        records.add(bare);

        worker.mergeDurablyInsertedOffsets(records);

        assertTrue(watermark.isEmpty(), watermark.toString());
    }
}
