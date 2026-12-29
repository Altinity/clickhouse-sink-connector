package com.altinity.clickhouse.debezium.embedded.cdc;

import com.altinity.clickhouse.debezium.embedded.cdc.DebeziumChangeEventCapture;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.executor.ClickHouseBatchExecutor;
import com.altinity.clickhouse.sink.connector.executor.ClickHouseBatchRunnable;
import com.altinity.clickhouse.sink.connector.executor.ClickHouseBatchWriter;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins what {@code stop()} does with the single-threaded writer.
 *
 * <p>In single-threaded mode there is no worker pool: the writer lives in
 * {@code singleThreadedWriter} and is used by the Debezium event thread. Its
 * connections were never closed, so every restart leaked them. Once the event
 * thread has stopped, stop() must close the writer; while the event thread is
 * still running, the close must be deferred until it terminates.</p>
 */
public class SingleThreadedWriterStopTest {

    private long savedStopDrainTimeout;
    private long savedStopPoolTerminationTimeout;
    private long savedStopEventTerminationTimeout;

    @BeforeEach
    public void saveTimeouts() {
        savedStopDrainTimeout = DebeziumChangeEventCapture.stopDrainTimeoutMs;
        savedStopPoolTerminationTimeout = DebeziumChangeEventCapture.stopPoolTerminationTimeoutMs;
        savedStopEventTerminationTimeout = DebeziumChangeEventCapture.stopEventTerminationTimeoutMs;
    }

    @AfterEach
    public void restoreTimeouts() {
        DebeziumChangeEventCapture.stopDrainTimeoutMs = savedStopDrainTimeout;
        DebeziumChangeEventCapture.stopPoolTerminationTimeoutMs = savedStopPoolTerminationTimeout;
        DebeziumChangeEventCapture.stopEventTerminationTimeoutMs = savedStopEventTerminationTimeout;
    }

    /** A writer that only counts close() calls. */
    private static final class CountingWriter extends ClickHouseBatchWriter {
        final AtomicInteger closeCalls = new AtomicInteger();
        final CountDownLatch closed = new CountDownLatch(1);

        CountingWriter(ClickHouseSinkConnectorConfig config) {
            super(config, new HashMap<>());
        }

        @Override
        public void closeConnections() {
            closeCalls.incrementAndGet();
            closed.countDown();
        }
    }

    private static ClickHouseSinkConnectorConfig config() {
        Map<String, String> props = new HashMap<>();
        ClickHouseSinkConnectorConfig.setDefaultValues(props);
        props.put("database.connectionTimeZone", "UTC");
        props.put("clickhouse.datetime.timezone", "UTC");
        return new ClickHouseSinkConnectorConfig(props);
    }

    @Test
    @DisplayName("stop() closes the single-threaded writer once the event thread has stopped and forgets it")
    public void stopClosesSingleThreadedWriterWhenEventThreadStopped() throws Exception {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        CountingWriter writer = new CountingWriter(config());
        capture.singleThreadedWriter = writer;

        capture.stop();

        assertEquals(1, writer.closeCalls.get(), "the writer's connections are closed by stop()");
        assertNull(capture.singleThreadedWriter, "the writer is forgotten after close");

        // A second stop() is a no-op.
        assertDoesNotThrow(capture::stop);
        assertEquals(1, writer.closeCalls.get(), "a second stop() closes nothing");
    }

    @Test
    @DisplayName("stop() defers closing the single-threaded writer until the event thread terminates")
    public void stopDefersClosingSingleThreadedWriterUntilEventThreadTerminates() throws Exception {
        DebeziumChangeEventCapture.stopEventTerminationTimeoutMs = 100;
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        CountingWriter writer = new CountingWriter(config());
        capture.singleThreadedWriter = writer;

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        capture.singleThreadDebeziumEventExecutor.submit(() -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(entered.await(5, TimeUnit.SECONDS), "sanity: the event thread is running");

        try {
            capture.stop();
        } catch (java.io.IOException expected) {
            // The event thread did not terminate within the timeout; stop()
            // records the producer failure but still defers the close.
        }

        assertEquals(0, writer.closeCalls.get(),
                "the writer is still used by the running event thread, so it stays open");
        assertTrue(capture.singleThreadedWriter == writer,
                "the writer reference is kept until the event thread terminates");

        release.countDown();
        long deadline = System.currentTimeMillis() + 5_000;
        while (writer.closeCalls.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(1, writer.closeCalls.get(),
                "the connections are closed once the event thread terminates");
    }
}
