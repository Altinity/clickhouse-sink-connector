# Spec 03.01: Scheduled Batch Executor & Worker Thread Pool

## 1. Executive Summary & Purpose
Specifies the thread scheduling, worker concurrency pool, and thread-safe pause/quiescence monitor in `ClickHouseBatchExecutor`.

---

## 2. Codebase Mapping on 2.11.0
- **Primary Source**: `sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/executor/ClickHouseBatchExecutor.java`
- **Superclass**: `java.util.concurrent.ScheduledThreadPoolExecutor`
- **Scheduling & liveness**: `sink-connector-lightweight/.../cdc/DebeziumChangeEventCapture.java`
  — `setupProcessingThread` (schedules one `ClickHouseBatchRunnable` per thread
  with `scheduleAtFixedRate(…, 0, buffer.flush.time.ms)` and keeps every
  `ScheduledFuture` in `workerFutures`), `failIfWorkerDied()` (called first
  thing in `handleChangeEventBatch`), `hasDeadWorker()` (the same predicate,
  read by `handleEngineCompletion` before a retry — spec 10.04 §3.5 rule 6).
- **Kafka Connect mode**: `sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/ClickHouseSinkTask.java`
  — `start` keeps the runnable's `ScheduledFuture` in `runnableFuture`;
  `failIfRunnableDied()` is called first thing in `put` and `preCommit`.
  Error-logger guard: `ClickHouseBatchRunnable.sourceRecordOrNull`.
- **Fields**:
  - `private final Object gate = new Object()`
  - `volatile boolean isPaused = false` (package-private and `volatile` — written by the Debezium event thread in `pause()`/`resume()`, read by every pool thread in `beforeExecute`; the `volatile` supplies the happens-before edge)
  - `private final AtomicInteger activeBatches = new AtomicInteger()`
  - `private static final long POLLING_INTERVAL_MS = 100`

---

## 3. Operational Specification

### 3.1 Worker Lifecycle Hooks
- `beforeExecute(Thread t, Runnable r)`:
  1. Acquires `synchronized (gate)`.
  2. While `isPaused`: `gate.wait(POLLING_INTERVAL_MS)` (waiting on the monitor releases the lock while parked, so `pause()`/`resume()`/`awaitQuiescent()` are never blocked by a parked worker; an `InterruptedException` re-interrupts the thread and returns).
  3. Still inside the same critical section, `activeBatches.incrementAndGet()` — so if the increment happens, `isPaused` was false and `awaitQuiescent()` is guaranteed to observe this batch.
- `afterExecute(Runnable r, Throwable t)`:
  1. Under `synchronized (gate)`: `activeBatches.decrementAndGet()` and `gate.notifyAll()`.
  2. `super.afterExecute(r, t)`.

### 3.2 Barrier Control Primitives
- `pause()`: under `gate`, sets `isPaused = true` and calls `gate.notifyAll()`; stops NEW tasks from entering their body. A batch already running keeps going.
- `resume()`: under `gate`, sets `isPaused = false` and calls `gate.notifyAll()` to wake parked workers.
- `awaitQuiescent(long timeoutMs)`: under `gate`, loops while `activeBatches.get() > 0`, waiting on the gate for `min(remaining, POLLING_INTERVAL_MS)`; returns `true` when the count reaches zero, `false` on timeout or interruption (the interrupt flag is restored).

The DDL path (spec 06.01) calls `pause()` then `awaitQuiescent()` so that a record read under the pre-ALTER schema reaches ClickHouse before the ALTER is applied, and `resume()` in a `finally` (spec 01.03).

### 3.3 Worker liveness: a dead worker is a loud engine stop
`ScheduledThreadPoolExecutor` cancels a periodic task whose run throws: the
task's future completes exceptionally and the task is never scheduled again,
but nothing else happens — no log line from the executor, no callback. A worker
that rethrows a FATAL classification (spec 10.01) therefore died silently: its
batch stayed outstanding (so no control-record offset could ever be committed
again), every later unit stayed parked in the FIFO, its queue filled to
`sink.connector.max.queue.size`, and the Debezium thread finally blocked in
`put` — replication stopped with nothing to say why.

Contract:
1. `setupProcessingThread` retains every `ScheduledFuture` in `workerFutures`.
2. `handleChangeEventBatch` calls `failIfWorkerDied()` BEFORE doing anything
   else with the batch (including the empty-batch early return). For every
   future with `isDone()`: obtain its cause with `get()` (an
   `ExecutionException` wraps the worker's throwable; a cancelled or normally
   completed future has no cause but is equally dead) and throw a
   `RuntimeException` naming the worker and carrying the cause.
3. That exception leaves the Debezium `ChangeConsumer`, so the engine stops
   through its `CompletionCallback` path with the worker's stack trace in the
   log. Offsets are not committed past the dead worker's batch (its unit is
   still outstanding), so a restart redelivers from the last committed offset.
4. The worker does NOT clear `currentBatch` before rethrowing: the batch must
   remain registered so quiescence stays false until the process stops.
5. The engine's completion callback reads the same futures (`hasDeadWorker()`:
   any `isDone()`) BEFORE it recreates the engine. The retry keeps this
   instance's pool, so a dead worker would make the recreated engine stop at
   step 2 on its first batch, having written and acknowledged nothing; the
   failure is therefore terminal without a retry (spec 10.04 §3.5 rule 6) and
   the supervisor's process restart supplies the fresh pool.

### 3.4 Kafka Connect mode: the sink task checks its runnable too
In Kafka Connect mode the same runnable is scheduled by `ClickHouseSinkTask`
on its own `ClickHouseBatchExecutor`, and the same silent death applied:
after a FATAL rethrow nothing drained the queue, but `put()` kept enqueueing
until `sink.connector.max.queue.size` blocked the Connect worker thread, and
`preCommit()` kept answering from the frozen `durablyInsertedOffsets`
watermark. The task never failed and Kafka Connect never restarted it.

Contract:
1. `start` retains the `ScheduledFuture` returned by `scheduleAtFixedRate`.
2. `put` and `preCommit` call `failIfRunnableDied()` BEFORE anything else
   (in `preCommit`, before the `try` that maps exceptions to "commit
   nothing"). A done future — exceptionally, cancelled, or normally — throws
   `org.apache.kafka.connect.errors.ConnectException` naming the task and
   carrying the runnable's cause. Kafka Connect fails the task with that
   cause; a restart resumes from the last committed offset, which only ever
   reflects durably inserted rows.
3. The error logger (`error.logging.enable`) is best-effort diagnostics for
   the exception being classified. It must never replace that exception:
   `ClickHouseBatchRunnable.logErrorToClickHouse` reads the Debezium source
   record through `sourceRecordOrNull` (a Kafka-mode record has none — the
   unguarded `getSourceRecord().value()` threw `NullPointerException`), and a
   runtime failure inside the logger is logged and swallowed so the FATAL
   classification of the original exception still runs.

---

## 4. Invariants Preserved
- **Invariant I5 (DDL Barrier Quiescence)**: the executor can be frozen for new work and drained of running work before DDL execution begins.
- **Invariant I9 (Loud Failure)**: a worker whose periodic task has terminated stops the engine with its cause on the next Debezium batch; it never degrades into a silent stall.

---

## 5. Verification Criteria
- `ClickHouseBatchExecutorQuiescentTest.testAwaitQuiescentWaitsForRunningBatch()`, `ClickHouseBatchExecutorQuiescentTest.testAwaitQuiescentReturnsImmediatelyWhenIdle()`, `ClickHouseBatchExecutorQuiescentTest.testAwaitQuiescentAfterFailedBatch()`, `ClickHouseBatchExecutorQuiescentTest.testPauseStillBlocksNewBatches()`.
- `PauseDrainRaceTest`, `PauseDrainAtomicityTest` — the pause/drain window against concurrent task starts.
- `WorkerDeathIsLoudTest.deadWorkerFailsTheNextBatchLoudly` — a scheduled task that throws on its first tick makes the next `handleChangeEventBatch` throw with that cause.
- `WorkerDeathIsLoudTest.liveWorkersDoNotInterfere` — a running periodic task does not.
- `DeadWorkerRetryIsTerminalTest.deadWorkerIsTerminalAtOnce`, `DeadWorkerRetryIsTerminalTest.liveWorkersKeepTheRetryPath` — §3.3 item 5: a done worker future makes the engine's next failure terminal without a retry; live futures keep the retry path.
- `ClickHouseSinkTaskTest.deadRunnableFailsPut()`, `ClickHouseSinkTaskTest.deadRunnableFailsPreCommit()` — §3.4: a terminated runnable future makes `put` / `preCommit` throw `ConnectException` carrying the runnable's cause, and nothing is enqueued.
- `ClickHouseSinkTaskTest.liveRunnableAcceptsRecords()` — a live runnable: records are enqueued and `preCommit` holds at the durable watermark.
- `ClickHouseBatchRunnableErrorLoggerTest.sourceRecordIsNullForKafkaModeRecord()`, `ClickHouseBatchRunnableErrorLoggerTest.sourceRecordIsUnwrappedWhenPresent()` — §3.4 item 3.

---

## 6. Failure Modes & Recovery

The worker pool's recovery posture is "stop loudly, restart from the committed offset": a worker that can no longer run must turn into an engine stop and a process exit within one Debezium batch, never into a silent stall, and every unit it held stays outstanding so the restart redelivers it. The retry of a batch that keeps failing inside a *live* worker is spec 03.03 §6 FM-03.03-1; a hung JDBC call inside a live worker is spec 03.06 §6 FM-03.06-1.

- **FM-03.01-1 Worker killed by an `Error` (OutOfMemoryError, StackOverflowError, linkage error)**
  - **Trigger**: heap exhaustion while the driver renders a wide chunk (spec 03.06 §3.1 item 2), a deep recursion, a class that fails to load after a bad deploy.
  - **Behaviour**: `ClickHouseBatchRunnable.run` catches `Exception` only, so the `Error` leaves the task; `ScheduledThreadPoolExecutor` completes the periodic future exceptionally and never runs it again; `ClickHouseBatchExecutor.afterExecute` still decrements the in-flight count, so no drain is wedged; `currentBatch` is kept, so its unit stays outstanding. `DebeziumChangeEventCapture.failIfWorkerDied` (first statement of `handleChangeEventBatch`, and between the slices of `DebeziumOffsetManagement.awaitHandoffCapacity` and of the DDL/TRUNCATE drains) throws with the `Error` as cause; `handleEngineCompletion` sees `hasDeadWorker()` and goes terminal without an in-process retry (spec 10.04 §3.5 rule 6); `onTerminalFailure` exits with code 3 unless `exit.on.terminal.failure=false`.
  - **Detection**: the worker itself logs nothing (neither the runnable nor the executor logs an `Error`). ERROR `Sink worker <i> of <n> is dead: its scheduled task has terminated. Batches queued for it can never be written, ...` with the `Error` stack, then ERROR `Engine stopped while a sink worker is dead; not retrying: ...`, FATAL `Replication is STOPPED: ...`, exit code 3. Latency: the next batch Debezium delivers — immediately on a busy source; on an idle one the next heartbeat (`heartbeat.interval.ms`, defaulted to 5000 ms by `DEFAULT_HEARTBEAT_INTERVAL_MS`; that Debezium emits it with no binlog traffic at all is Debezium's behaviour, not verified here). The shipped systemd template sets no `-XX:+ExitOnOutOfMemoryError`, so an OOM that also kills non-worker threads relies on the same engine path.
  - **Blast radius**: all replication stops. No loss: nothing is acknowledged past the dead worker's unit. Units other workers wrote after the last committed offset are redelivered and collapse under ReplacingMergeTree.
  - **Recovery**: the supervisor restarts the process (`Restart=always`, `RestartSec=30` in the ansible-systemd unit template). For an OOM that recurs on the same batch: raise `-Xmx` (`sink_connector_java_opts`) or lower `buffer.max.bytes` / `thread.pool.size`, then restart; otherwise every restart dies on the same redelivered batch.
  - **RTO**: ≤ 5 s detection + 30 s `RestartSec` + JVM/engine start + redelivery of the outstanding units (bounded by `sink.connector.handoff.max.outstanding.records`, 500,000 rows) — unmeasured: no harness kills a worker inside a running connector.
  - **Test**: `WorkerFailureModesTest.anErrorFromAWriteEscapesTheRunnableAndEndsItsPeriodicTask()`, `WorkerErrorDeathIsLoudTest.aWorkerKilledByAnErrorStopsTheEngineOnTheNextHeartbeat()`, `DeadWorkerRetryIsTerminalTest.deadWorkerIsTerminalAtOnce()`.

- **FM-03.01-2 FATAL classification ends the worker**
  - **Trigger**: ClickHouse answers a code in `FATAL_ERROR_CODES` (516, 497, 50, 53, 60, 81, 16, 396, 27, 33, 69, 349) or a `ValueOutOfRangeException` is in the cause chain (spec 10.01).
  - **Behaviour**: `ClickHouseBatchRunnable.run` rethrows `RuntimeException("Fatal ClickHouse error, stopping task", e)` with `currentBatch` retained; from there identical to FM-03.01-1, except that `handleEngineCompletion` goes terminal through `isDeterministicFailure` (rule 4).
  - **Detection**: ERROR `FATAL ClickHouse error (Code: <n>) -- this batch will never succeed. Stopping this worker; ...` at once, then the dead-worker ERROR and exit code 3 on the next batch (≤ 5 s on an idle source).
  - **Blast radius**: all replication stops; no loss, no divergence.
  - **Recovery**: fix the named cause (grant, missing table or column, column type), then restart. If the batch can never be written as the source holds it, moving the offset past it (`sink-connector-client change_replication_source`) is valid only followed by `ch-mysql-resync` of every table the transaction touched (spec 11.04).
  - **RTO**: time to fix + 30 s restart + redelivery; measured: none.
  - **Test**: `WorkerFailureModesTest.aFatalCodeEndsTheWorkerWithTheBatchStillOutstanding()`, `WorkerDeathIsLoudTest.deadWorkerFailsTheNextBatchLoudly()`.

- **FM-03.01-3 Handoff caps disabled: the dead-worker check at the cap is never reached**
  - **Trigger**: an operator sets both `sink.connector.handoff.max.outstanding.records` and `sink.connector.handoff.max.outstanding.bytes` to 0, then a worker dies.
  - **Behaviour**: `awaitHandoffCapacity` returns at once, so the cap's own liveness check never runs. The enqueue's check does: `appendToRecordsWithHashRouting` hands each group to `enqueueWithWorkerLivenessCheck` (spec 01.05 §3.7), which runs `failIfWorkerDied` before the first bounded `offer` and between every later one, so a dead worker's own fatal cause ends the handoff instead of the Debezium thread blocking on a queue nobody drains. Pre-fix the path called `queue.put`, which filled to `max.queue.size` (500,000 batches) and then blocked forever.
  - **Detection**: WARN `Routed queue <i> is at 90% capacity! ...` and `Routed queue <i> is full! ...`, then ERROR `Sink worker <i> of <n> is dead: ...` within one poll interval (1 s).
  - **Blast radius**: replication stops loudly with the process up; no loss.
  - **Recovery**: restart; the batch replays from the last committed offset. Restore the default caps so the heap bound applies too.
  - **RTO**: detection <= the enqueue poll interval (1 s) + one completion callback; restart 30 s + engine start + redelivery after the fix; unmeasured.
  - **Test**: `EnqueueWorkerLivenessTest.deadWorkerWithAFullQueueFailsPromptly()` (a group handed to a dead worker's full queue fails at once with that worker's own cause), `EnqueueWorkerLivenessTest.deadWorkerWithRoomStillFails()`, `EnqueueWorkerLivenessTest.deadWorkerOnTheLegacyQueueFails()`.

- **FM-03.01-4 Pool thread interrupted while parked by `pause()`**
  - **Trigger**: a pool thread waiting in `beforeExecute` during a DDL pause is interrupted (`shutdownNow()`, `Future.cancel(true)`). No 2.11.0 caller does this to the sink pool (`stop()` uses `shutdown()`, which does not interrupt a worker that holds its lock), so the defect is latent.
  - **Behaviour**: `ClickHouseBatchExecutor.beforeExecute` returns without `activeBatches.incrementAndGet()`; `ThreadPoolExecutor.runWorker` still runs the task body (during the pause) and `afterExecute` decrements: the count is -1 and every later `awaitQuiescent` under-counts by one, so a DDL drain can report quiescence while a batch runs.
  - **Detection**: none.
  - **Blast radius**: a record captured under the pre-ALTER schema can be bound against the post-ALTER table (silent column loss, Invariant I5).
  - **Recovery**: restart (the count lives in the executor instance); `ch-mysql-resync` (spec 11.04) of the tables altered while the count was wrong.
  - **RTO**: unbounded (silent).
  - **Test**: `ClickHouseBatchExecutorInterruptTest.interruptWhilePausedDoesNotUnbalanceTheInFlightCount()` (disabled, fails on 2.11.0).
  - **DEFECT**: an interrupted `beforeExecute` must either register the batch or keep the task body from running; today it does neither.

- **FM-03.01-5 Kafka Connect mode: the sink task's runnable dies**
  - **Trigger**: FM-03.01-1 or FM-03.01-2 under `ClickHouseSinkTask`.
  - **Behaviour**: `ClickHouseSinkTask.failIfRunnableDied` (first statement of `put` and `preCommit`) throws `ConnectException` carrying the runnable's cause; Kafka Connect fails the task; `preCommit` never answers past `durablyInsertedOffsets`.
  - **Detection**: task state `FAILED` with the trace in the Connect REST API and worker log, on the next `put` / `preCommit`.
  - **Blast radius**: that task stops; no loss.
  - **Recovery**: fix the cause, restart the task (`POST /connectors/<name>/tasks/<id>/restart`); Kafka Connect does not restart a failed task by itself.
  - **RTO**: depends on the external restarter — unmeasured.
  - **Test**: `ClickHouseSinkTaskTest.deadRunnableFailsPut()`, `ClickHouseSinkTaskTest.deadRunnableFailsPreCommit()`.

Summary: 5 failure modes, 2 DEFECT, 1 GAP.
