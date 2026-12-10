# Spec 01.03: CDC Event Batch Dispatch & Triage Loop

## 1. Executive Summary & Purpose
Specifies the central event dispatch loop invoked by Debezium's `ChangeConsumer`. The loop assigns a version to every incoming change event, categorizes events into DDL, DML, or control records, enforces the DDL barrier, hands row batches to the writers and commits control-record offsets when the pipeline is quiescent.

---

## 2. Codebase Mapping on 2.11.0
- **Primary Source**: `sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/cdc/DebeziumChangeEventCapture.java`
- **Key Methods**:
  - `void handleChangeEventBatch(List<ChangeEvent<SourceRecord, SourceRecord>> list, ...)` (package-private; the per-batch loop)
  - `static synchronized VersionSequencer.VersionAssignment nextVersionAssignment(long recordTs, SourcePosition position)` (spec 02.01–02.03; `nextSequenceNumber` is its `sequenceNumber`-only wrapper)
  - `ClickHouseStruct processEveryChangeRecord(Properties props, ChangeEvent record, DebeziumRecordParserService parser, ClickHouseSinkConnectorConfig config, RecordCommitter committer, boolean lastRecordInBatch, VersionSequencer.VersionAssignment assignment)` — returns the parsed row, or `null` for DDL and control records; the assignment is `null` for a control record, and the version is computed by the caller, never here
  - `boolean isDDLRecord(ChangeEvent record)` — locates the `DDL` field case-insensitively and then reads it back by the matched field name (`Struct.get` is case-sensitive), so an uppercase `DDL` stream is recognised and a non-String value is never DDL
  - `static void rejectUnrepresentableValue(ChangeEvent record)` — before any triage, a value that is neither a Struct nor `null` throws `RecordReplicationException`
  - `private void drainBeforeDDL()` / `private void performDDLOperation(String DDL, Properties props, SourceRecord sr, ClickHouseSinkConnectorConfig config, RecordCommitter committer, ChangeEvent record, boolean lastRecordInBatch, ClickHouseStruct ddlStruct)`
  - `static void markTerminalRecord(List<ClickHouseStruct> batch)`
  - `void commitControlRecordOffset(ChangeEvent lastControlRecord, RecordCommitter committer, boolean handedOffRows)` (spec 01.06 / 09.04)

---

## 3. Dispatch & Triage Algorithm

For every incoming batch emitted by Debezium:
1. Initialize `List<ClickHouseStruct> batch = new ArrayList<>()`, `ChangeEvent lastControlRecord = null`, `boolean handedOffRows = false`.
2. For each `ChangeEvent record` (index `i`; `lastRecordInBatch = (i == list.size() - 1)`):
   - Extract the source timestamp: `long recordTs = ClickHouseStruct.getSourceTsFromChangeEvent(record)` (`source.ts_ms` for streaming rows; the envelope `ts_ms` for snapshot rows and for records without a source struct).
   - **Reject a value no record can represent**: `rejectUnrepresentableValue(record)` runs before triage; a value that is neither a Struct nor `null` throws `RecordReplicationException` before the version sequence is touched (spec 01.06 §3.1).
   - `boolean ddlRecord = isDDLRecord(record)`.
   - **Compute the version only for DDL and rows**: `ddlRecord || !isControlRecord(record.value())` guards the call to `VersionSequencer.nextVersionAssignment(recordTs, ClickHouseStruct.getSourcePositionFromChangeEvent(record))`, which returns a `VersionSequencer.VersionAssignment` (or leaves `assignment` null for a control record). Heartbeats and transaction-metadata records are **not** versioned: their only timestamp is the envelope `ts_ms` — the connector's wall clock — so running them through the sequence pinned the floor to that clock and made the restart window lag-sized (spec 02.02 §3.2). For a row the assignment also covers the durable version horizon (`coverAssignedVersion`) and the resume-replay report; a DDL is versioned but, being no row, does neither.
   - **If DDL (`ddlRecord`) and `batch` is non-empty**: `markTerminalRecord(batch)`; `appendToRecords(new ArrayList<>(batch), config)`; `batch.clear()`; `handedOffRows = true`. Rows read before the DDL in the same Debezium batch are handed to the writers first so the schema change lands at its true stream position.
   - `ClickHouseStruct chStruct = processEveryChangeRecord(props, record, parser, config, committer, lastRecordInBatch, assignment)`:
     - **DDL path** (inside `processEveryChangeRecord`, detected by a schema field whose name matches `DDL` **case-insensitively**): the statement is read by the field name that actually matched (`matchingDDLField.name()`), because `Struct.get` is case-sensitive — reading a hard-coded `"ddl"` threw `DataException` on an uppercase-`DDL` stream and the catch-all then dropped the statement. A DDL value that is not a `String` throws `DDLReplicationException`: it cannot be read, so it can neither be applied nor ignored. Inside a `try` — `drainBeforeDDL()` (spec 06.01: wait for the handoff queue to empty, pause the executor, await quiescence), build a `ddlStruct` carrying the current sequence number, then `performDDLOperation(...)`, which translates and executes the DDL (with the configured retry policy), invalidates schema caches (`CacheInvalidationManager.invalidateTable(tableKey)` for every resolved table, or `invalidateAll()` when the affected table cannot be determined) and **acknowledges the DDL's offset itself** via `DebeziumOffsetManagement.acknowledgeRecords(committer, ddlStruct, lastRecordInBatch)`. Every failure on this path — reading or classifying the field, evaluating the ignore rules, the drain, the apply — is wrapped in `DDLReplicationException` by an outer guard and re-thrown ahead of the method's catch-all (spec 10.04 §3.3). The executor is resumed in a **`finally`** block (`this.executor.resume()` when the executor is not `null`), so a failed DDL never leaves the pool paused. Returns `null`.
     - **DML path**: parses the record, sets the version from `assignment` (`sequenceNumber` and `effectiveTs`), returns the `ClickHouseStruct`. If the parser throws, or returns `null` for a record whose value carries an `op` field, the record is a row that was NOT converted: `RecordReplicationException` is raised and re-thrown ahead of the catch-all (spec 01.06 §3.1, spec 10.04 §3.3). A value that is neither a Struct nor `null` is rejected the same way before the version is computed.
     - **Control / heartbeat path** (a Struct value with no `op`, or a `null` value — a tombstone): returns `null`.
   - If `chStruct != null`: `batch.add(chStruct)`. Else if `!ddlRecord`: the record may become `lastControlRecord` **only if** `isControlRecord(record.value())`; otherwise `RecordReplicationException` is thrown here too (second line of defence). DDL acknowledges itself and is never treated as a control record.
3. Post-loop:
   - If `batch` is non-empty: `markTerminalRecord(batch)` (the last handed-off row carries `isLastRecordInBatch = true` even when the Debezium batch ended with a control record), `appendToRecords(batch, config)`, `handedOffRows = true`.
   - `commitControlRecordOffset(lastControlRecord, committer, handedOffRows)` is always called; it commits the newest control record's offset only when no rows from this batch were handed off (and the pipeline is otherwise quiescent — spec 09.04).

---

## 4. Invariants Preserved
- **Invariant I5 (DDL Barrier Quiescence)**: rows preceding a DDL in the same batch are handed off before the drain; the drain and pause complete before the DDL executes; caches are invalidated before the executor resumes.
- **Invariant I12 (Control-record offset progress)**: every handed-off batch carries a terminal marker, so its offset is flushed once written regardless of where control records fall in the Debezium batch.
- **Loud DDL failure (I9)**: a DDL that cannot be applied stops the engine rather than being skipped.

---

## 5. Verification Criteria
- `DebeziumChangeEventCaptureTest.shouldRecogniseDDLRecord()`, `DebeziumChangeEventCaptureTest.shouldNotTreatRowChangeAsDDL()`, `DebeziumChangeEventCaptureTest.shouldNotTreatEmptyDDLAsDDL()` — the triage predicate.
- `SnapshotOffsetProgressTest` — `markTerminalRecord` marks exactly the last handed-off row.
- `ControlRecordOffsetCommitTest` — control records are retained as `lastControlRecord` and committed only when nothing was handed off.
- `UnparseableRowRecordIsTerminalTest` — a row record that produced no struct is never retained as `lastControlRecord`: `RecordReplicationException` leaves `handleChangeEventBatch` and nothing is acknowledged.
- `DebeziumChangeEventCaptureTest.unexpectedFailureOnNonControlRecordIsTerminalWithItsCause()` — §6 catch-all: an unexpected failure (a Struct reporting no schema) on a record that is not a control record throws `RecordReplicationException` out of `processEveryChangeRecord` with the original failure as cause; nothing is logged and skipped, and nothing is acknowledged (pre-fix: the catch-all absorbed it and returned `null`, which the caller treated as a control record).
- `DebeziumChangeEventCaptureTest.postParseFailureIsTerminalInsteadOfReturningAnUnversionedRow()` — §6 catch-all: the same rule after the row was parsed (a `coverAssignedVersion` failure) throws instead of returning the parsed-but-unversioned `ClickHouseStruct`, so the writers never receive an unordered row.
- `DdlFailureLoudTest.ddlFailurePropagatesInsteadOfBeingSwallowed()` — the DDL path escapes the catch-all; `DdlDrainDeadlockTest` — the drain does not deadlock.
- Verification: an end-to-end test of interleaved DML and DDL asserting exact execution ordering is not yet covered by an automated test (gap).

---

## 6. Failure Modes & Recovery
The dispatch loop's posture is "a record that cannot be handled leaves `handleChangeEventBatch` as an exception": the engine stops, nothing past the record is acknowledged, and the restart redelivers it (spec 01.01 FM-01.01-1). The unconvertible row is spec 01.06 FM-01.06-1; the loop's own failure modes are below. The catch-all at the bottom of `processEveryChangeRecord` is now narrow: it checks `chStruct != null || !isControlRecord(sr)` first, so only an unexpected failure on a genuine control record — which carries no row by contract — falls through to the `Exception processing record` log. Any failure with a non-null `chStruct` (parsed but not versioned) or on a record that is not a control record throws `RecordReplicationException` preserving the original exception as its cause; a parsed-but-unversioned row is never returned to the writers, and a refused record's offset is never acknowledged as if it were a heartbeat.

- **FM-01.03-1 A DDL that cannot be applied**
  - **Trigger**: ClickHouse rejects the translated statement (unknown table, type mismatch, access denied, read-only replica), its retries are exhausted, or the pre-DDL drain aborts on a dead worker.
  - **Behaviour**: `processEveryChangeRecord` wraps `drainBeforeDDL()` and `performDDLOperation(...)` and raises `DDLReplicationException`, re-thrown ahead of the catch-all; the executor is resumed in `finally`; the DDL acknowledges its own offset only on success. The engine stops; a ClickHouse code in `FATAL_ERROR_CODES` (e.g. 16, 50, 60, 81, 497) is terminal at once (exit 3), anything else draws on the retry budget. **A retryable error that exhausts its budget is included**: `executeDDL` submits each statement through `DBMetadata.executeSystemQueryOrThrow`, so a busy server, a read timeout, a lost connection or a `159` on an `ON CLUSTER` statement reaches the `ddl.retry` loop as a failure instead of returning normally, and `executedStatements` is advanced only after the statement returned (spec 08.01 FM-08.01-6, `DdlStatementCursorTest`). A later `ddl.retry` attempt therefore re-executes the statement ClickHouse did not apply, rather than skipping it as already run.
  - **Detection**: ERROR `DDL replication failed for [<ddl>]; stopping the pipeline rather than advancing offsets past an unapplied schema change and silently diverging from MySQL.`, then `Engine stopped with an error:` — at the DDL.
  - **Blast radius**: all tables stop at the DDL's position; no loss; rows before the DDL were handed off and are written first (§3 step 2).
  - **Recovery**: fix the target (apply the equivalent change by hand, grant the privilege, restore the table) and restart; if the statement must not be replicated, add a matching `ignore.ddl.regex` entry (entries separated by `||`) and restart — the ignored DDL is then committed as a no-row record — and align the ClickHouse schema by hand.
  - **RTO**: after the fix, 30 s (systemd) or ≤ 10 s (retry) + start + redelivery of the batch holding the DDL; unmeasured.
  - **Test**: `DdlFailureLoudTest.ddlFailurePropagatesInsteadOfBeingSwallowed()`, `TerminalFailureExitTest.fatalErrorCodeIsNotRetried()`, `DdlStatementCursorTest.refusedStatementIsNotRecordedExecutedAndIsRetried()`.

- **FM-01.03-2 A DDL silently dropped when its ignore rules cannot be evaluated**
  - **Trigger**: an exception inside `checkIfDDLNeedsToBeIgnored` — typically an `ignore.ddl.regex` entry that does not compile (`Pattern.compile` throws `PatternSyntaxException` for every DDL), or a failure in table-name extraction / `DdlCaptureFilter.isCaptured`.
  - **Behaviour**: that call sits BEFORE the `try` that raises `DDLReplicationException`, so the exception reaches the catch-all `catch (Exception e) { log.error("Exception processing record", e); }`; the method returns `null`; `handleChangeEventBatch` treats a DDL record as self-acknowledging (`else if (!ddlRecord)` is false) and throws nothing, and the next written rows move the durable offset past a schema change ClickHouse never received.
  - **Detection (2.11.0)**: ERROR `Exception processing record` with the stack trace, once per DDL; the pipeline keeps running and reports healthy.
  - **Blast radius (2.11.0)**: every DDL of the process (for a bad regex) is lost: silent schema divergence, later rows written against the old ClickHouse schema (NULL or default for new columns, failures on dropped ones).
  - **Recovery (2.11.0)**: fix `ignore.ddl.regex` and restart; the dropped DDLs are NOT redelivered (their offsets are behind the durable position), so compare `SHOW CREATE TABLE` on MySQL with ClickHouse for every table altered since the bad setting, apply the missing changes by hand, and `ch-mysql-resync` (spec 11.04) the tables whose rows were written against the wrong schema.
  - **RTO (2.11.0)**: unbounded — nothing announces the divergence; repair is per table.
  - **Fixed**: an `ignore.ddl.regex` entry that does not compile, or a blank entry (which would match every DDL), refuses the start (`IgnoreDdlRegexPreflight.check`, naming the entry). An entry that still fails at evaluation throws `DDLReplicationException` from `checkIfDDLNeedsToBeIgnored` (via `IgnoreDdlRegexPreflight.compile`); the DDL branch wraps every other extract/classify/ignore-rule failure in `DDLReplicationException` too, and `processEveryChangeRecord` rethrows that ahead of the catch-all, so the engine halts and the DDL is redelivered after the fix. No exception on the DDL path is left for the catch-all, and the catch-all's remaining scope is an unexpected failure on a genuine control record only (§6 intro).
  - **Test**: `DdlIgnoreRuleFailureIsLoudTest.invalidIgnoreRegexDoesNotSilentlySkipTheDdl()` (fails on 2.11.0: nothing is thrown); `IgnoreDdlRegexPreflightTest` (start refusal, blank entries, runtime throw); `DebeziumChangeEventCaptureTest.malformedIgnoreRuleHaltsThePipelineEvenWithATrailingHeartbeat()` (the `PatternSyntaxException` stays the cause and the trailing heartbeat commits nothing); `DebeziumChangeEventCaptureTest.classificationFailureIsWrappedAndHalts()` (a failure while classifying the DDL is wrapped with its cause and halts).
  - **DEFECT (fixed in this revision)**: an exception in the DDL ignore-rule evaluation dropped the DDL and let the offset pass it; an invalid `ignore.ddl.regex` was not validated at startup.

- **FM-01.03-3 The pre-DDL drain holds the reader behind a live but failing writer**
  - **Trigger**: a DDL arrives while a worker retries a transient ClickHouse error (server down, `TOO_MANY_PARTS`, `MEMORY_LIMIT_EXCEEDED`) — retried without limit by `ClickHouseBatchRunnable.run`.
  - **Behaviour**: `drainBeforeDDL` → `awaitPipelineQuiescent` waits while the pipeline is not quiescent, bounded only by worker liveness (`failIfWorkerDiedDuringDrain`), not by time — unlike the 600 s limit at the hard cap (spec 01.05). The Debezium thread is held; the source aborts the undrained dump after `net_write_timeout`; when the drain completes the DDL is applied and the next read fails, which is spec 01.07 FM-01.07-1. Detail in spec 06.01 §6.
  - **Detection**: WARN `Pipeline drain: <backlog> still pending after <ms> ms; the writers are alive, so the backlog is a slow or retrying batch, not a dead one.` every 60 s (`ddlDrainWarnIntervalMs`), plus the worker's WARN `Retriable ClickHouse error (Code: <c>, Category: <cat>) -- the same batch will be retried in <ms> ms`.
  - **Blast radius**: all tables stop until ClickHouse accepts the batch; no loss.
  - **Recovery**: self-heals when ClickHouse recovers; otherwise fix ClickHouse (parts, memory, availability).
  - **RTO**: ClickHouse recovery + worker backoff (≤ `batch.retry.backoff.max.ms`, 30 s) + one engine restart (FM-01.07-1) + redelivery; unmeasured.
  - **Test**: `DdlDrainDeadlockTest.testUndrainableQueueWithLiveWorkersKeepsWaiting()`, `DdlDrainDeadlockTest.testStuckQueueWithDeadWorkerAborts()`.

- **FM-01.03-4 A dead worker is only noticed on the next source batch**
  - **Trigger**: a worker's scheduled task terminates (FATAL ClickHouse code, `OutOfMemoryError`, poisoned offset writer).
  - **Behaviour**: `failIfWorkerDied` runs first in every `handleChangeEventBatch` and between hard-cap slices; on an idle MySQL source the next batch is the Debezium heartbeat that follows the next server heartbeat (requested at 0.8 × `connect.keep.alive.interval.ms` = 48 s by default, inferred from `BinlogStreamingChangeEventSource.handleEvent` dispatching a heartbeat after each event). The engine stops; the completion callback makes it terminal (`hasDeadWorker`, exit 3). A reader blocked in an enqueue is covered by the same liveness check between its bounded waits, on both handoff paths (spec 01.05 §3.7, FM-01.05-4).
  - **Detection**: the worker's ERROR (e.g. `FATAL ClickHouse error (Code: 60) -- this batch will never succeed.`) at once; ERROR `Sink worker N of M is dead: its scheduled task has terminated...` within ≤ ~48 s on an idle source, at once on a busy one; exit code 3.
  - **Blast radius**: all tables stop; no loss.
  - **Recovery**: fix the FATAL cause (create the missing table or column, restore the privilege), then let systemd restart the process.
  - **RTO**: 30 s + start after the fix; unmeasured.
  - **Test**: `WorkerDeathIsLoudTest.deadWorkerFailsTheNextBatchLoudly()`, `DeadWorkerRetryIsTerminalTest.deadWorkerIsTerminalAtOnce()`.

- **FM-01.03-5 A DDL field that cannot be read or classified is dropped as if it were a control record**
  - **Trigger**: the schema-change event spells the statement field `DDL` rather than `ddl` (Debezium does on some streams), or its value is present but not a `String`; before the fix the branch found the field case-insensitively and then read a hard-coded `ddl`, so `Struct.get` threw `DataException`, or a non-String value threw `ClassCastException`.
  - **Behaviour**: the branch classifies by the matched field name (`matchingDDLField.name()`), so a correctly spelled uppercase field is applied or ignored exactly like a lowercase one; a non-String value throws `DDLReplicationException` naming the field. Any other extract/classify/ignore-rule failure is wrapped in `DDLReplicationException` by the guard around the whole DDL branch, always ahead of the catch-all; the executor is resumed in `finally` and the DDL's offset is never acknowledged. The engine stops. Pre-fix the exception reached the catch-all, the method returned `null`, and `handleChangeEventBatch` — seeing a record that does not look like DDL either — treated it as a control record and committed its offset, dropping the schema change.
  - **Detection**: ERROR `DDL replication failed for [<ddl>]; ...` or `Failed to process DDL record: ...` at the DDL, then `Engine stopped with an error:`; for a non-String value the message names the field (`DDL field '<name>' holds a <class>, not a String`). Pre-fix: ERROR `Exception processing record` once per DDL with the pipeline reporting healthy.
  - **Blast radius**: all tables stop at the DDL; no loss; the durable offset stays behind the refused statement, so a restart re-delivers it. Pre-fix it was silent schema divergence (later rows written against the old ClickHouse schema, NULL or default for new columns).
  - **Recovery**: fix the cause and restart — the redelivered DDL is then applied; if the statement must not be replicated, add a matching `ignore.ddl.regex` entry (entries separated by `||`) and restart, and align the ClickHouse schema by hand.
  - **RTO**: after the fix, 30 s (systemd) or ≤ 10 s (retry) + start + redelivery of the batch holding the DDL; unmeasured.
  - **Test**: `DebeziumChangeEventCaptureTest.uppercaseDdlFieldIsIgnoredByItsMatchingRule()` (fails on the pre-fix code: the statement is never read, so no ignore rule sees it), `DebeziumChangeEventCaptureTest.uppercaseDdlFieldThatIsNotIgnoredIsLoud()`, `DebeziumChangeEventCaptureTest.nonStringDdlValueIsLoudAndCommitsNothing()`.

Summary: 5 failure modes, 1 DEFECT, 0 GAP.
