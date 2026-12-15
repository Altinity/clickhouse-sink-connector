package com.altinity.clickhouse.debezium.embedded.cdc;

import com.altinity.clickhouse.sink.connector.common.MissingTargetTableException;
import com.altinity.clickhouse.sink.connector.db.batch.MissingTargetColumnException;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import com.altinity.clickhouse.sink.connector.model.RoutedBatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 01.05 section 3.3, FM-01.05-4: a producer waiting to hand a group to a
 * worker must notice when that worker is gone.
 *
 * <p><b>The stall this pins.</b> The queue that carries groups to a worker is
 * bounded in batches, and {@code LinkedBlockingQueue.put} waits for a consumer
 * with no timeout. The only consumer is the worker's scheduled task, and
 * {@code ScheduledThreadPoolExecutor} cancels a periodic task whose run throws:
 * a worker that rethrows a FATAL classification is dead for good. Its queue
 * then has no reader at all, so the producer waits forever -- and because the
 * dead-worker check historically ran only at the top of the next source batch,
 * nothing ever said so. Replication stopped with one ERROR line in the log and
 * a running process.</p>
 *
 * <p>{@code enqueueWithWorkerLivenessCheck} closes it: bounded waits, with the
 * liveness check before the first wait and between every later one, so the
 * dead worker's own fatal exception ends the handoff instead. The same method
 * serves the legacy single-queue path (the whole batch, one consumer of the
 * same kind), which is covered here through its generic form, and it refuses a
 * non-positive poll interval rather than turning backpressure into a spin.</p>
 *
 * <p>Synchronisation is deterministic throughout: a terminated worker is
 * awaited on its own future, and the producer's entry into its bounded offer is
 * observed at the call, never inferred from a sleep.</p>
 */
public class EnqueueWorkerLivenessTest {

    private static final AtomicLong UNIQUE = new AtomicLong(System.nanoTime());

    /** Short enough that the test proves promptness rather than patience. */
    private static final long POLL_MS = 20L;

    private final ScheduledThreadPoolExecutor workers = new ScheduledThreadPoolExecutor(1);

    @AfterEach
    public void shutdown() {
        workers.shutdownNow();
        Thread.interrupted();
    }

    /** A group for a table, with the handoff sequence the caller assigned. */
    private static RoutedBatch group(String table, int threadId) {
        return new RoutedBatch(Collections.emptyList(), threadId, table,
                UNIQUE.incrementAndGet());
    }

    /** A worker whose scheduled task has terminated with {@code cause}. */
    private ScheduledFuture<?> deadWorker(Throwable cause) throws Exception {
        java.util.concurrent.CountDownLatch ticked = new java.util.concurrent.CountDownLatch(1);
        ScheduledFuture<?> future = workers.scheduleAtFixedRate(() -> {
            ticked.countDown();
            throw new RuntimeException("worker failed", cause);
        }, 0, 10, TimeUnit.MILLISECONDS);
        assertTrue(ticked.await(10, TimeUnit.SECONDS), "the worker task must have started");
        // Waiting on the future is the deterministic form of "wait until the
        // task has terminated": get() returns only once it is done, and the
        // ExecutionException it raises IS the termination this test needs. A
        // sleep-then-check loop would only make the same wait slower and its
        // outcome a matter of timing.
        try {
            future.get(10, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException expected) {
            // the worker task terminated by throwing, which is the state under test
        }
        assertTrue(future.isDone(), "the worker task must have terminated");
        return future;
    }

    @Test
    @DisplayName("A group handed to a dead worker's full queue fails at once with the worker's fatal cause")
    public void deadWorkerWithAFullQueueFailsPromptly() throws Exception {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        MissingTargetColumnException fatal = new MissingTargetColumnException(
                        "Column 'note' is carried by the source record but does not exist in "
                                + "ClickHouse table db.orders.");
        capture.workerFutures.add(deadWorker(fatal));

        // Capacity 1, already holding one group: no consumer will ever free a slot.
        LinkedBlockingQueue<RoutedBatch> queue = new LinkedBlockingQueue<>(1);
        assertTrue(queue.offer(group("orders", 0)), "precondition: the slot is taken");
        long startedAt = System.nanoTime();

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> capture.enqueueWithWorkerLivenessCheck(queue, group("orders", 0), 0, POLL_MS),
                "the producer must stop instead of waiting for a consumer that no longer exists");

        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        assertTrue(elapsedMs < 1000L,
                "the handoff must fail promptly, not after a long wait; took " + elapsedMs + " ms");
        assertTrue(hasCause(thrown, fatal),
                "the worker's own fatal failure must end the handoff, got: " + thrown);
        assertTrue(String.valueOf(thrown.getMessage()).contains("dead"),
                "the failure must say the worker is dead, got: " + thrown.getMessage());
        assertTrue(queue.size() == 1,
                "the group must not have been enqueued on top of the full queue");
    }

    @Test
    @DisplayName("A group handed to a dead worker's queue with room fails at once, not silently")
    public void deadWorkerWithRoomStillFails() throws Exception {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        MissingTargetTableException fatal = new MissingTargetTableException(
                        "Target table db.orders does not exist in ClickHouse.");
        capture.workerFutures.add(deadWorker(fatal));

        LinkedBlockingQueue<RoutedBatch> queue = new LinkedBlockingQueue<>(4);

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> capture.enqueueWithWorkerLivenessCheck(queue, group("orders", 0), 0, POLL_MS),
                "a group handed to a worker that can never write it must not be accepted");

        assertTrue(hasCause(thrown, fatal),
                "the worker's own fatal failure must end the handoff, got: " + thrown);
        assertTrue(queue.isEmpty(),
                "nothing may be queued for a worker that can never drain it");
    }

    @Test
    @DisplayName("A live worker whose slot frees up mid-wait receives the group cleanly")
    public void liveWorkerThatDrainsTheSlotReceivesTheGroup() throws Exception {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        // A worker task that keeps running: only a terminated task counts as dead.
        ScheduledFuture<?> alive = workers.scheduleAtFixedRate(() -> { }, 0, 10, TimeUnit.MILLISECONDS);
        capture.workerFutures.add(alive);

        // Fires the instant the producer enters its bounded offer: that is the
        // "producer is now waiting" signal, observed at the call itself rather
        // than guessed at with a sleep.
        java.util.concurrent.CountDownLatch producerIsWaiting = new java.util.concurrent.CountDownLatch(1);
        LinkedBlockingQueue<RoutedBatch> queue = new LinkedBlockingQueue<>(1) {
            @Override
            public boolean offer(RoutedBatch batch, long timeout, TimeUnit unit)
                    throws InterruptedException {
                producerIsWaiting.countDown();
                return super.offer(batch, timeout, unit);
            }
        };
        RoutedBatch occupying = group("orders", 0);
        assertTrue(queue.offer(occupying), "precondition: the slot is taken");

        RoutedBatch next = group("orders", 0);
        ExecutorService handoff = Executors.newSingleThreadExecutor();
        ExecutorService drainer = Executors.newSingleThreadExecutor();
        try {
            Future<?> enqueued = handoff.submit(() -> {
                capture.enqueueWithWorkerLivenessCheck(queue, next, 0, POLL_MS);
                return null;
            });

            assertTrue(producerIsWaiting.await(10, TimeUnit.SECONDS),
                    "the producer must reach the bounded offer on the full queue");
            assertFalse(enqueued.isDone(),
                    "the offer must be waiting, not have accepted the group onto a full queue");

            Future<?> drained = drainer.submit(() -> queue.poll(5, TimeUnit.SECONDS));
            assertNotNull(drained.get(10, TimeUnit.SECONDS), "the occupying group is consumed");
            enqueued.get(10, TimeUnit.SECONDS);
        } finally {
            handoff.shutdownNow();
            drainer.shutdownNow();
        }
        assertTrue(queue.contains(next),
                "the group must be enqueued once the consumer frees a slot");
        assertTrue(queue.size() == 1, "exactly the new group is queued");
    }

    @Test
    @DisplayName("A non-positive poll interval is refused: a zero wait would spin, not apply backpressure")
    public void nonPositivePollIntervalIsRefused() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        LinkedBlockingQueue<RoutedBatch> queue = new LinkedBlockingQueue<>(4);

        IllegalArgumentException zero = assertThrows(IllegalArgumentException.class,
                () -> capture.enqueueWithWorkerLivenessCheck(queue, group("orders", 0), 0, 0L));
        assertTrue(zero.getMessage().contains("pollIntervalMs must be positive"),
                "the refusal must name the parameter, got: " + zero.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> capture.enqueueWithWorkerLivenessCheck(queue, group("orders", 0), 0, -1L));
        assertTrue(queue.isEmpty(), "nothing may be queued when the interval is refused");
    }

    @Test
    @DisplayName("A group handed to a dead worker's legacy queue fails at once, not silently")
    public void deadWorkerOnTheLegacyQueueFails() throws Exception {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        MissingTargetColumnException fatal = new MissingTargetColumnException(
                "Column 'note' is carried by the source record but does not exist in "
                        + "ClickHouse table db.orders.");
        capture.workerFutures.add(deadWorker(fatal));

        // The legacy queue carries whole batches, not routed groups; the
        // liveness check must not depend on the element type.
        LinkedBlockingQueue<List<ClickHouseStruct>> queue = new LinkedBlockingQueue<>(1);

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> capture.enqueueWithWorkerLivenessCheck(queue, Collections.emptyList(),
                        "Queue", POLL_MS),
                "the single consumer of the legacy queue dies of the same FATAL "
                        + "classifications, so its producer must stop too");

        assertTrue(hasCause(thrown, fatal),
                "the worker's own fatal failure must end the handoff, got: " + thrown);
        assertTrue(queue.isEmpty(), "nothing may be queued for a worker that can never drain it");
    }

    /** Whether {@code cause} (or one of its causes) is {@code expected}, by identity. */
    private static boolean hasCause(Throwable thrown, Throwable expected) {
        List<Throwable> seen = new ArrayList<>();
        for (Throwable t = thrown; t != null && !seen.contains(t); t = t.getCause()) {
            if (t == expected) {
                return true;
            }
            seen.add(t);
        }
        return false;
    }
}
