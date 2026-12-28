# Spec 12.04: Binlog History Audit Table (`<history database>.<history table>`)

## 1. Executive Summary & Purpose
Whenever `replication.history.enable=true` (modes 2 and 3, spec 12.01) the
connector keeps a second kind of history that is unrelated to the SCD2 data
tables of 12.02/12.03: **one append-only audit table for the whole connector**,
holding one row per source DML record and one row per replayed DDL, with the
before/after images as JSON, the raw Debezium payload, and the binlog
coordinates. It is the data behind binlog analytics, lag measurement and
audit, and in mode 3 it is the **only** thing written. This spec fixes its
schema, its row contents per column, who writes it and when, and its
retention.

---

## 2. Codebase Mapping on 2.11.0
- **Schema and row values**: `sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/history/BinLogHistory.java` — `HISTORY_COLUMNS`, `createHistoryTableSyntax`, `addRecordsToHistoryTable`, `executeInsertWithStructs`, `getValueFromStruct`.
- **Creation at startup**: `sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/operations/ClickHouseAutoCreateTable.java` — `createHistoryDatabase`, `createHistoryTable` (server timezone resolution); called from `connectorStarted` in `sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/cdc/DebeziumChangeEventCapture.java`.
- **DML rows**: `sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/executor/ClickHouseBatchRunnable.java` and `sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/executor/ClickHouseBatchWriter.java` — `addRecordsToHistoryTable` (first step of `processBatch` / `persistRecords`).
- **DDL rows**: `DebeziumChangeEventCapture.performDDLOperation` (after translation and execution, before acknowledgement, outside the `replication_log_only` gate, through the history connection; a failure propagates like a failed `executeDDL`).
- **Insert statement**: `sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/QueryFormatter.java` — `getInsertQueryUsingInputFunction` (the `input()`-function INSERT over `HISTORY_COLUMNS`).
- **Formal model**: `formal_specs/lean/Replication/History.lean` — `historyWrites` (which batches reach this table per mode).

---

## 3. Operational Specification

### 3.1 DDL
Created once at engine start (`connectorStarted`, when `enable=true`) as
`CREATE DATABASE IF NOT EXISTS <replication.history.database.name>` followed
by (golden text from `BinLogHistoryTest.testCreateHistoryTableSyntax()`, with
`ttl = replication.history.ttl` and `tz` = `clickhouse.datetime.timezone`, which
is mandatory with no server-zone fallback (Spec 07.03 §3.1.2)):

```
CREATE TABLE IF NOT EXISTS `<db>`.`<table>`(
  `gtid` String, `database` LowCardinality(String), `table` LowCardinality(String), `ddl` String,
  `before` String, `after` String, `_raw` String,
  `_time` DateTime64(9, '<tz>'),
  `is_deleted` UInt8, `_operation` LowCardinality(String), `_version` UInt64,
  `host` LowCardinality(String), `logfile` LowCardinality(String), `position` UInt64,
  `primary_host` LowCardinality(String), `server_id` UInt32, `row` UInt32, `sequence` UInt64,
  `db_time` DateTime MATERIALIZED now())
ENGINE = ReplacingMergeTree(_version, is_deleted)
ORDER BY (server_id, logfile, position, sequence, _time)
PARTITION BY toDate(`_time`)
TTL toDate(`_time`) + toIntervalDay(<ttl>);
```

Nineteen columns. `db_time` is `MATERIALIZED now()` — the ClickHouse
ingestion time. This is a connector-owned table, so a MATERIALIZED column
here does not conflict with Invariant I6 (no source column of that name
exists); `end-to-end lag = db_time - _time` is the intended use. A
`ttl_only_drop_parts` setting is present only as a comment and is **not**
emitted.

### 3.2 Row identity and engine
Sorting key `(server_id, logfile, position, sequence, _time)`:
- `sequence` is the lightweight engine's per-record sequence number when one
  was assigned, else the record's **row index within its event**
  (`ClickHouseStruct.getRow()`) — the Kafka Connect path assigns no sequence
  number, and binding its `-1` sentinel made every row of a multi-row
  statement share one key and collapse (02.01 §3.5 d,
  `BinLogHistoryTest.kafkaPathUsesRowIndexAsSequence()`).
- `is_deleted` is **always 0** (`getValueFromStruct`): the table is
  append-only and a DELETE event must remain visible under `FINAL`; the
  operation is carried by `_operation`.
- `_version = SnowFlakeId.generate(ts_ms, gtid, false)`; it only matters
  for redelivered duplicates of the same coordinates, which `FINAL`
  collapses.

### 3.3 Row contents per column
| Column | DML row (`addRecordsToHistoryTable(..., DDL="", batch)`) | DDL row (`performDDLOperation`) |
|---|---|---|
| `gtid` | `struct.getGtid()` | same (the DDL record's struct) |
| `database` | `struct.getDatabase()` (source database, **not** the routed one) | same |
| `table` | last dot-separated segment of the topic (`server.db.table` → `table`), `""` if none | same |
| `ddl` | `""` | the raw source DDL text |
| `before` | `beforeModifiedFieldsToJson()` or `""` | `""` |
| `after` | `afterModifiedFieldsToJson()` or `""` | `""` |
| `_raw` | `sourceRecordToJson()` — the full Debezium record | same |
| `_time` | the instant `source.ts_ms`, bound as epoch text `<seconds>.<6 fraction digits>` (`TimestampConverter.instantEpochText`); never reinterpreted through the source timezone. The one second before 1970-01-01 UTC is bound as digits in the server timezone (T1) | same |
| `is_deleted` | `0` | `0` |
| `_operation` | the `CDC_OPERATION` **enum name** (`CREATE`, `UPDATE`, `DELETE`, `READ`, `TRUNCATE`), `""` if unknown | as parsed for the DDL record |
| `_version` | Snowflake of `(ts_ms, gtid)` | same |
| `host`, `primary_host` | `database.hostname` from the configuration (both columns) | same |
| `logfile` | `struct.getFile()` or `""` | same |
| `position` | `struct.getPos()` | same |
| `server_id` | `struct.getServerId()` | same |
| `row` | `struct.getRow()` | same |
| `sequence` | §3.2 | same |

`_operation` spelling differs from the SCD2 tables (12.03 §3.7).

### 3.5 Zones of the history table and the instants it stores
- **History zone** (the `tz` of §3.1, the zone of the `_time` column and the
  zone the history statements render wall digits in) is
  `clickhouse.datetime.timezone`. The key is mandatory (Spec 07.03 §3.1.2), so there
  is no fallback to the ClickHouse server zone (`SELECT timezone()`) and no fallback to UTC.
  This is the single resolution; §3.1 and the `_time` DDL both use it.
- **Source zone** (`database.connectionTimeZone`) does not apply to history
  rows: every history timestamp is an instant (`source.ts_ms`, the record's
  `tsSec`, the sentinel), not zone-less digits, so none of them is reinterpreted
  through the source zone.
- **Every history instant is epoch-exact** (07.03 §3.1.9, §3.1.12): `_time`
  is epoch text; `_valid_from`, `_valid_to`, `deleted_time` and
  `deleted_from_time` are written as `toDateTime(<epoch seconds>)` in the SQL
  statements and bound as a numeric epoch where a bind is used. The wall digits of
  an instant in the history zone are not written, because a second-precision
  column cannot hold the second pass of a fall-back overlap hour in digits.
- **Open-row sentinel**: `_valid_to` open rows are `4102444800`
  (`2100-01-01T00:00:00Z`), the same instant in the bind, the closing predicate
  and the column DEFAULT (07.03 §3.1.12).
- Tests: `BinLogHistoryTest.historyInstantsAreEpochExactInEveryZone()`,
  `QueryFormatterTest.historyInstantLiteralsAreEpochSeconds()`,
  `ReplicationHistoryHandlerTest.openRowSentinelIsOneInstantInEveryPosition()`.

### 3.4 When rows are written
- **DML**: the **first** step of every batch on both executors
  (`ClickHouseBatchRunnable.processBatch`,
  `ClickHouseBatchWriter.persistRecords`), before any data-table write, on a
  `DbWriter` obtained for `<history db>.<history table>` — gated on
  `enable` alone, so in mode 3 as well. The whole batch is inserted with one
  `input()` INSERT and `executeBatch()`. The returned `int[]` is inspected by
  `PreparedStatementExecutor.failOnExecuteFailed` (spec 03.06 §3.2, FM-03.06-4):
  a driver may report a failed statement in that array instead of throwing, and
  a discarded answer let the caller treat the audit row as written. Any
  `Statement.EXECUTE_FAILED` entry throws an `SQLException` naming the failed
  count and the statement. A failure propagates: the batch is
  not acknowledged and is retried (10.02), so **an audit-table failure stops
  data replication in mode 2** — by design of the ordering, and the
  correct behaviour for mode 3 where the audit table is the replica.
- **DDL**: after translation (and in mode 2 after execution) and **before
  acknowledgement**, the DDL record is inserted through the dedicated
  history connection with the raw DDL string. DDL that is **ignored**
  (`checkIfDDLNeedsToBeIgnored`: not in the capture list, snapshot DDL
  without `enable.snapshot.ddl`, `disable.drop.truncate`) is **not
  recorded** — the audit trail contains the DDL the connector acted on, not
  every DDL in the binlog. Database-level DDL that history mode ignores at
  translation (12.01 §3.3) **is** recorded: it passed the capture gate and
  the connector acted on it by deciding to apply nothing. A failure of the
  DDL audit insert is **not caught**: it propagates exactly as a failed
  `executeDDL` does — recorded in the error table, retried under
  `ddl.retry`, terminal (`DDLReplicationException`) when the budget is
  spent, and the offset is never acknowledged (resolved Gap G-12.04-1, I9).
  It used to be logged and swallowed with the offset acknowledged, which in
  mode 3 — where the audit table is the only output — was a silent loss.

### 3.5 Retention
`TTL toDate(_time) + toIntervalDay(replication.history.ttl)` — a sliding
window of `ttl` days of source events (default 30), partitioned per day of
`_time`. The TTL is on the **event time**, so a lagging connector inserting
old events inserts them into partitions that are already close to expiry.

### 3.6 Failure isolation between the two kinds of history
The audit insert and the SCD2 statements of 12.03 are separate statements on
separate connections and are not atomic with each other: a batch whose audit
insert succeeded and whose data write failed is retried in full, so the audit
table receives the same coordinates again — collapsed by `FINAL` (§3.2).

---

## 4. Invariants Preserved
- **Invariant I8 (Durable Offset Quiescence)**: DML audit rows are written
  before the batch can be acknowledged and the DDL audit row before the
  DDL's offset is acknowledged, so in every mode the durable offset never
  passes an un-audited record.
- **Invariant I9 (Loud Failure)**: DML audit failures are loud (batch fails
  and retries); the DDL audit failure fails the DDL attempt (§3.4); the
  startup creation failure fails the engine start (12.01 §3.5).
- **Invariant I6 (Column Authority)**: `db_time MATERIALIZED now()` is on a
  connector-owned table with no source counterpart.
- **Property T1 (`_time` is the instant of `source.ts_ms`)**: for every
  `ts_ms`, every source timezone and every server timezone, the bound `_time`
  text parses in the `DateTime64(9, '<server tz>')` column to exactly the
  instant `ts_ms` milliseconds after the epoch. `source.ts_ms` is a true
  instant (statement execution time, 02.01 §3.5), so it is not a wall time
  in any zone: the zone-less DATETIME rule of `TimestampConverter.convert`
  (digits read as source-zone wall time, or as UTC digits when the zones are
  equal) does not apply to it. Epoch text is zone-independent in the column
  and keeps the second 01:30 of a fall-back hour, which digits cannot store.
  The one second before 1970-01-01 UTC cannot be epoch text (ClickHouse drops
  the sign of `-0.5`, 07.03 §3.1.4 exclusions): it is bound as digits in the
  server timezone, which are exact there (1969-12-31 has no overlap hour).
- **Spec 10.05 / 02.04 (redelivery)**: identical coordinates collapse under
  `ReplacingMergeTree` on the coordinate sorting key; no row-key
  de-duplication is involved.

---

## 5. Verification Criteria
- `BinLogHistoryTest.testCreateHistoryTableSyntax()`, `BinLogHistoryTest.testCreateHistoryTableSyntaxWithDifferentNames()` — §3.1 golden DDL.
- `BinLogHistoryTest.kafkaPathUsesRowIndexAsSequence()` — §3.2 `sequence` fallback.
- `BinLogHistoryTest.timeColumnBindsTheInstantAsEpochTextForEveryZoneCombination()`, `timeColumnKeepsTheSecondOccurrenceOfAnOverlapHour()`, `timeColumnBindsDigitsInTheSecondBeforeTheEpoch()`, `timeColumnIgnoresEmptyZoneNames()` — T1: the bound `_time` is the epoch text of `ts_ms` for equal and different source/server zones, for an overlap-hour instant and for empty zone names.
- `DebeziumConverterTest.instantEpochTextRendersTheInstantUnchanged()`, `instantEpochTextBindsDigitsInTheSecondBeforeTheEpoch()` — T1 helper contract, including the digits fallback in the unbindable second.
- `specs/lean/HistoryTimeInstant.lean`, `specs/dafny/HistoryTimeInstant.dfy`, `specs/tla/HistoryTimeInstant.tla` (with `.cfg`), `specs/hypothesis/test_history_time_instant.py` — T1 checked four ways over one model of `instantEpochText`. Lean and Dafny prove, for every integer `ts_ms`, that the epoch text is read back exactly (six fraction digits hold a millisecond instant without truncation), that the digits fallback fires exactly for `-1000 < ts_ms < 0` and is exact there, that the UTC digits the old code bound are read `offset` late in a zone of fixed offset (18000 s in `America/Chicago` summer, 21600 s in winter), and that the second occurrence of a fall-back hour is not storable as digits but is as epoch text. TLC checks the same invariants exhaustively for every millisecond from -2200 to 2200 and for four zones on a coarse clock (it proves only inside those bounds). The Hypothesis file is a model of the Java, not the Java: it is pinned to the values `DebeziumConverterTest` asserts and takes zone transitions from the system tz database. Run: `lean specs/lean/HistoryTimeInstant.lean`; `dafny verify specs/dafny/HistoryTimeInstant.dfy`; `java -cp tla2tools.jar tlc2.TLC -config specs/tla/HistoryTimeInstant.cfg specs/tla/HistoryTimeInstant.tla`; `pytest specs/hypothesis`. The Lean file uses core only and builds with Lean 4.34.1 (it is not part of `formal_specs/lean`, whose toolchain is pinned separately).
- `BinLogHistoryBatchResultTest.executeFailedEntryThrows()`, `BinLogHistoryBatchResultTest.oneFailedEntryAmongSuccessesThrows()`, `BinLogHistoryBatchResultTest.allSuccessCompletes()`, `BinLogHistoryBatchResultTest.nullAnswerCompletes()`, `BinLogHistoryBatchResultTest.messageCountsTheFailures()` — §3.4: every entry of the driver's `executeBatch()` answer is checked; an `EXECUTE_FAILED` entry throws, naming the count and the statement, and an absent answer is nothing to check.
- `BinLogHistoryIT.testBinLogHistory()` — end to end in mode 2: the table exists with exactly 19 columns of the expected names, `ddl != ''` rows exist for replayed DDL, `_operation = 'DELETE'` rows exist under `FINAL` for a source DELETE (its `_time`-equals-`ts_sec` check is present but not invoked).
- `ReplicationLogOnlyIT.testReplicationLogOnlyWritesToBinlogHistoryOnly()` — §3.4 in mode 3: rows are written to the audit table while the data table stays empty.
- `DBMetadataRetryClassificationTest.testTableAlreadyExistsIsNotRetryable()` — `TABLE_ALREADY_EXISTS` / `DATABASE_ALREADY_EXISTS` on the history database are permanent, not retried.
- Lean: `Replication.History.log_only_history_still_written`, `Replication.History.standard_mode_writes_no_history` — §3.4 gating on `enable`.
- The end-to-end history suite (three connectors side by side, kill -9 restart, single-threaded variants, degenerate combination) — the audit table of a mode-2 and a mode-3 connector holds every DML record and every captured DDL across a restart.
- **Coverage gaps**: no unit test asserts the per-column values of §3.3 (only schema and existence), provokes a DDL audit insert failure, or checks the exclusion of ignored DDL.

---

## 6. Gaps
| Id | Status | Where | Old behaviour | New behaviour / consequence |
|---|---|---|---|---|
| G-12.04-1 | **Resolved** | `DebeziumChangeEventCapture.performDDLOperation` | the DDL audit insert's exception was caught and logged; the offset was acknowledged with the audit row missing | the exception propagates into the DDL failure handling; the DDL attempt fails before acknowledgement (§3.4, I9) |
| G-12.04-2 | Open | `BinLogHistory.getValueFromStruct` | — | `_operation` stored as the enum name; SCD2 tables store the letter code: two spellings across the two history tables (02.01 §3.5 c) |
| G-12.04-3 | Open | `createHistoryTableSyntax` | — | `ttl_only_drop_parts` commented out: TTL expiry is row-level rewriting inside daily partitions instead of part drops |
| G-12.04-4 | **Resolved** | `BinLogHistory.executeInsertWithStructs`, `_time` | `ts_ms` went through `TimestampConverter.convert`, which treats it as zone-less DATETIME digits: with equal source and server zones it bound the instant's UTC digits, which a non-UTC `DateTime64` column read as local time (e.g. 6 h late in `America/Chicago`); with different zones it shifted the instant by the source zone's offset | `_time` is bound as the epoch text of the instant (§3.3, T1) in every zone combination. Rows already written with the shifted `_time` are not repaired by this change |

---

## 7. Failure Modes & Recovery
The audit insert sits in front of every data write and every DDL acknowledgement, so its failures are loud by construction: the batch or the DDL fails, the offset holds, and the retry heals it once ClickHouse accepts writes again. Its weak points are the claims made about duplicates and retention. A redelivered record collapses into its first copy only within one run. The table deletes what it receives late. And an event whose images cannot be serialised is stored with empty images and acknowledged. In mode 3 the audit table is the replica (12.05), so each of these is a replica defect there.

- **FM-12.04-1 The audit insert fails**
  - **Trigger**: ClickHouse is down or read-only, or refuses the insert: `TOO_MANY_PARTS` or `MEMORY_LIMIT_EXCEEDED` on the audit table, a dropped audit table (`UNKNOWN_TABLE` 60), or missing grants (`ACCESS_DENIED` 497).
  - **Behaviour**: `addRecordsToHistoryTable` is the first step of `ClickHouseBatchRunnable.processBatch` and `ClickHouseBatchWriter.persistRecords`. Its `SQLException` propagates to `run()`, which classifies it with `ClickHouseErrorClassifier`.
    - A retriable or unknown error retries the same batch with backoff, and the audit insert is re-executed on every attempt.
    - A FATAL code (60, 81, 497, ...) stops the worker. The capture loop then stops the engine loudly (spec 03.01).
    - In mode 2, data replication on that worker stops with it, by design of the ordering (§3.4).
  - **Detection**: ERROR `ClickHouseBatchRunnable exception - Task(...)`, then either `Retriable ClickHouse error (Code: ..., Category: ...) -- the same batch will be retried in ... ms` or `FATAL ClickHouse error (Code: ...) -- this batch will never succeed`, on the first failing batch.
  - **Blast radius**: the worker's tables wait. Offsets hold, so nothing is lost. In-run re-inserts of the same records collapse under `FINAL`.
  - **Recovery**: a retriable error heals by itself once ClickHouse accepts writes. For a FATAL error, fix it (restore the grant) or, if the table was dropped, restart the service: `connectorStarted` recreates the history database and the audit table (12.01 §3.5), and the batch is redelivered. Audit rows of a dropped table are gone.
  - **RTO**: cause removal plus the backoff delay (spec 10.02), or a restart of about 20 s plus redelivery of the unacknowledged batches.
  - **Test**: `BinLogHistoryRedeliveryTest.inRunRetryOfTheSameRecordBindsTheSameSortingKeyAndVersion()` pins the collapse of in-run re-inserts. GAP: a unit test provoking the audit-insert failure and asserting that the batch is not acknowledged (§5 coverage gap).

- **FM-12.04-2 Records redelivered after a restart get a second, uncollapsible audit row**
  - **Trigger**: `kill -9`, OOM, a host crash or an engine recreation while batches are unacknowledged. Debezium re-publishes them.
  - **Behaviour**: the lightweight dispatch loop assigns the redelivered records new sequence numbers, above the previous run's high-water mark (spec 02.04 §3.2). `getValueFromStruct` binds that per-delivery number as the `sequence` sorting-key column. The redelivered copy therefore lands on a different `(server_id, logfile, position, sequence, _time)` than the first copy, and `FINAL` keeps both. §3.2 and §4 ("identical coordinates collapse") hold only for in-run retries of the same record objects.
  - **Detection**: none. Query: `SELECT server_id, logfile, position, row, gtid, count() AS c FROM <db>.<table> FINAL WHERE _time >= <restart window start> GROUP BY server_id, logfile, position, row, gtid, "table", _operation, before, after HAVING c > 1`.
  - **Blast radius**: every event in the redelivered window is counted twice by analytics and lag reports. In mode 3 the replica holds duplicates.
  - **Recovery**: a bounded de-duplication per daily partition of the window, run on closed days or with the connector stopped:
    1. `CREATE TABLE <db>.<table>_dedup AS <db>.<table>`.
    2. `INSERT INTO <db>.<table>_dedup SELECT * FROM <db>.<table> FINAL WHERE toDate(_time) = '<D>' ORDER BY sequence LIMIT 1 BY server_id, logfile, position, row, gtid, "table", _operation, ddl, before, after`, which keeps the first delivery.
    3. Compare the counts.
    4. `ALTER TABLE <db>.<table> REPLACE PARTITION ID '<YYYYMMDD>' FROM <db>.<table>_dedup`. This atomically replaces the one day. `db_time` is `MATERIALIZED` and is recomputed for that day.
  - **RTO**: one copy and one replace per affected day, proportional to that day's rows (unmeasured).
  - **Test**: `BinLogHistoryRedeliveryTest.redeliveryAfterRestartBindsTheSameSortingKeyAndVersion()` (disabled, DEFECT).
  - **DEFECT**: the audit sorting key includes a per-delivery number, so every restart duplicates the redelivered window.

- **FM-12.04-3 The DDL audit insert fails**
  - **Trigger**: the history connection or ClickHouse fails between the DDL's execution and its audit row.
  - **Behaviour**: the exception propagates into the DDL failure handling of `performDDLOperation`, and a row is written to the error table. With `ddl.retry=true` the whole DDL step is retried: up to `MAX_RETRIES` attempts, `SLEEP_TIME` 10 s apart, re-running the translated DDL (idempotent `IF [NOT] EXISTS` forms) and in mode 2 the bulk close (12.03 §7 FM-12.03-7). After that it throws `Max retries exceeded applying DDL to ClickHouse: [...]`. Without `ddl.retry` it throws `DDL failed and ddl.retry is not enabled, so it is not retried; halting the pipeline ...`. The DDL offset is never acknowledged.
  - **Detection**: ERROR `Error executing DDL` and an error-table row per attempt, then the terminal `DDLReplicationException`.
  - **Blast radius**: the whole pipeline halts at the DDL (barrier). Nothing is lost.
  - **Recovery**: fix ClickHouse and restart. The DDL is redelivered, re-applied idempotently and audited.
  - **RTO**: self-heals within the retry budget (about 100 s by default). Otherwise a restart of about 20 s once the cause is gone.
  - **Test**: GAP: a unit test failing the DDL audit insert and asserting no acknowledgement and the terminal exception (§5 coverage gap).

- **FM-12.04-4 Very large transactions and rows are amplified in the audit table**
  - **Trigger**: a multi-GB transaction, or rows with large `BLOB`/`TEXT`/`JSON` values.
  - **Behaviour**: each record stores `before`, `after` and `_raw`. `_raw` (`sourceRecordToJson`) holds the full Debezium key and value, which contain both images again. Every value is thus rendered about four times as JSON. The whole batch is built in the JVM and sent as one `input()` INSERT (`executeInsertWithStructs`). Memory per batch is bounded by `buffer.max.records` times the row size times that factor, with no cap per row.
  - **Detection**: ClickHouse `MEMORY_LIMIT_EXCEEDED` (241) appears as retried batches (FM-12.04-1). For a JVM heap exhaustion, the outcome depends on the JVM flags (not verified here).
  - **Blast radius**: audit storage grows several times faster than the source data. A single huge row can fail every attempt.
  - **Recovery**: lower `buffer.max.records` and raise the JVM heap, then restart. Size the audit disk for about 4× the replicated volume.
  - **RTO**: a restart plus the retry. Unmeasured.
  - **Test**: GAP: a unit test that measures the audit payload of a record with a 10 MB value and asserts a stated bound.

- **FM-12.04-5 An event whose images cannot be serialised is audited with empty images**
  - **Trigger**: a value Jackson cannot serialise in `sourceRecordToJson`, `beforeModifiedFieldsToJson` or `afterModifiedFieldsToJson` (not reproduced).
  - **Behaviour**: the method catches the exception, logs `Error serializing sourceRecord to JSON` (or `... beforeModifiedFields ...`) at ERROR, and returns `null` or `""`. `getValueFromStruct` stores `""`. The insert succeeds and the batch is acknowledged.
  - **Detection**: the ERROR line only. No metric, and nothing fails.
  - **Blast radius**: that event's content is missing from the audit trail, which in mode 3 is the replica. It cannot be used by the history rebuild of 12.03 §7 FM-12.03-8.
  - **Recovery**: re-read the event from the source binlog while it is still retained (coordinates are in the row), and insert its images by hand.
  - **RTO**: manual, unmeasured.
  - **Test**: GAP: a unit test with an unserialisable value asserting that the batch fails instead of storing empty images.
  - **DEFECT**: the offset passes an audit row whose content was dropped.

- **FM-12.04-6 Events arriving after a long outage are deleted by the TTL; a TTL change never applies**
  - **Trigger**: the connector is down, or lags, for more days than `replication.history.ttl`. Or the operator raises `replication.history.ttl`.
  - **Behaviour**: the TTL is on event time (`toDate(_time) + toIntervalDay(<ttl>)`, §3.5) and is written into the table at creation. Rows inserted during catch-up that are already past it are removed at the next TTL merge. A new `replication.history.ttl` affects only a newly created table, because `CREATE TABLE IF NOT EXISTS` never alters the existing one.
  - **Detection**: none.
  - **Blast radius**: the recording of the outage window is lost after it is written. In mode 3 that is the replica.
  - **Recovery**: before catch-up, or to extend retention, run `ALTER TABLE <db>.<table> MODIFY TTL toDate(_time) + toIntervalDay(<N>)`.
  - **RTO**: one ALTER, metadata plus an optional background rewrite (unmeasured).
  - **Test**: `BinLogHistoryTest.testCreateHistoryTableSyntax()` pins the TTL at creation. GAP: a startup check comparing the table's TTL with the configured value.
  - **DEFECT**: late events are deleted silently, and the retention setting is silently ineffective on an existing table.

Summary: 6 failure modes, 3 DEFECT, 5 GAP.
