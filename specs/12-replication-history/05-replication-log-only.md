# Spec 12.05: Replication-Log-Only Mode

## 1. Executive Summary & Purpose
Mode 3 (`replication.history.enable=true` **and**
`replication.history.replication_log_only=true`, spec 12.01) turns the
connector into a **binlog recorder**: every source DML record and every
captured DDL is appended to the audit table of spec 12.04, the source
offset advances exactly as in the other modes, and **no data table is
written and no DDL is executed**. It is the configuration behind binlog
analytics and lag measurement, and the mode in which the audit table is the
replica. Before this spec the mode existed only as a config doc string, an
integration test and two commented lines in the sample configs. This spec
states what is and is not done on each path, what the durable offset
certifies, and that the two execution engines behave identically (the
parity defect of the previous revision is resolved and kept as an `old_`
witness).

---

## 2. Codebase Mapping on 2.11.0
- **Data-table skip (multi-threaded)**: `sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/executor/ClickHouseBatchRunnable.java` — `processBatch`: `if (replicationLogOnly && replicationHistoryEnabled) { log.debug("Replication log only mode is enabled, skipping the processing of records"); } else { processRecordsByTopic ... }`.
- **Data-table skip (single-threaded)**: `sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/executor/ClickHouseBatchWriter.java` — `persistRecords` (the same branch and DEBUG log as the multi-threaded engine); `resolveDatabaseName` (routes to the history database on `enable` alone).
- **DDL gate**: `sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/cdc/DebeziumChangeEventCapture.java` — `performDDLOperation`: `if (!REPLICATION_HISTORY_REPLICATION_LOG_ONLY) { cancelPrimaryKeyBackfillsSupersededBy ...; executeDDL(...); <primary-key rebuild swap> }`; the DDL audit insert and the offset acknowledgement follow outside the gate.
- **Audit write**: spec 12.04 (`addRecordsToHistoryTable` on both executors; DDL rows in `performDDLOperation`).
- **Config**: `sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/ClickHouseSinkConnectorConfig.java` — `replication.history.replication_log_only`, boolean, default `false`, "If enabled together with replication.history.enable, only the replication-history audit table is written (every DML record and every captured DDL); regular tables are not written and DDL is not executed. Binlog position tracking continues."
- **Database-level DDL**: `sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/ddl/parser/MySqlDDLParserListenerImpl.java` — `enterCreateDatabase`, `enterDropDatabase` (ignored when `enable=true`, 12.01 §3.3).
- **Sample configs**: `sink-connector-lightweight/docker/config.yml`, `sink-connector-lightweight/docker/config_local.yml` (`#replication.history.replication_log_only: "true"`, commented).
- **Formal model**: `formal_specs/lean/Replication/History.lean` — `logOnlyMode`, `runnableDataWrites`, `writerDataWrites`, `historyWrites`, `runnableDatabase`, `writerDatabase`, `ddlApplied`; old behaviour as `oldWriterDataWrites`, `oldWriterDatabase`.

---

## 3. Operational Specification

### 3.1 Per-batch behaviour (multi-threaded engine, `thread.pool.size ≥ 1`, `single.threaded=false`)
For each dequeued batch, `ClickHouseBatchRunnable.processBatch`:
1. `addRecordsToHistoryTable(batch)` — every record inserted into the audit
   table (12.04 §3.4), gated on `enable`.
2. Data-table processing **skipped** because both flags are true: no
   `DbWriter` is obtained for any data table, no table is auto-created, no
   INSERT is bound, no SCD2 statement runs. `result` stays `true`.
3. `mergeDurablyInsertedOffsets(batch)` records the batch's highest offset
   per `TopicPartition` in `ClickHouseBatchRunnable.durablyInsertedOffsets`,
   the same map the regular write path advances. Only then is the batch handed
   to the offset FIFO as written (`DebeziumOffsetManagement.checkIfBatchCanBeCommitted`,
   09.01 §3.2) and acknowledged in handoff order.

Step 3 used to be missing: the log-only branch published metrics and
returned, so the map stayed empty for every partition and
`ClickHouseSinkTask.preCommit()` fell through to "trust the offset Connect
gives us". Connect could then commit past queued batches whose audit rows
were still unwritten — silent loss of audit rows on a restart, which in this
mode is loss of the replica itself. The merge runs only
after `addRecordsToHistoryTable` returned without throwing (step 1 is the
first statement of `processBatch`), so a failed audit write never advances
the watermark.

Formal: `Replication.History.log_only_runnable_writes_no_data_rows`,
`Replication.History.log_only_history_still_written`.

The skip requires **both** flags: `log_only=true` with `enable=false` is the
degenerate combination of 12.01 §3.4 — data tables are written as in mode 1
(`Replication.History.log_only_flag_alone_is_standard_on_runnable`).

### 3.2 What the durable offset certifies
In mode 3 a batch is "written" (09.01) when its audit rows are durably in
the audit table. Invariant I8 therefore reads: **the committed source
offset never passes a DML record that is not in the audit table** — the
no-loss guarantee of 10.06 holds for the recording, and restarts redeliver
audit rows at least once, which the coordinate sorting key of 12.04 §3.2
collapses under `FINAL`. Nothing is certified about data tables: none exist
for this connector unless another connector writes them.

### 3.3 Single-threaded engine — parity holds
`ClickHouseBatchWriter.persistRecords` carries the same mode-3 branch as
`ClickHouseBatchRunnable.processBatch`: after the audit write, when both
flags are true, no `processRecordsByTopic` call is made, no data table is
auto-created or routed, and `result` stays `true` so the batch is
acknowledged on the strength of its audit rows (§3.2). A mode-3 connector
behaves identically with `single.threaded=true` and `false`
(`Replication.History.both_engines_skip_data_in_log_only`,
`Replication.History.both_engines_route_alike`; spec 03.02 parity). The
previous revision's writer had no such branch and replicated data into
`<history database>.<table>` as SCD2 tables — resolved Gap G-12.05-1, kept
as `Replication.History.old_writer_path_ignored_log_only`.

### 3.4 DDL
`performDDLOperation` in mode 3:
- the DDL is parsed and translated as usual (parser errors behave as in
  06.03/06.08 — an unparseable DDL is still loud), with the database
  override of 12.01 §3.3; database-level DDL (`CREATE DATABASE`, `DROP
  DATABASE`) translates to nothing in history mode (12.01 §3.3,
  `Replication.History.database_ddl_ignored_in_history_mode`) — it would not
  be executed here anyway, but the translation is empty on both history
  modes alike;
- **not executed**: `executeDDL`, the superseded-backfill cancellation and
  the primary-key rebuild swap are all inside `if (!log_only)`; the mode-2
  refusal of a key change (06.09 §3.2 item 1) is therefore never reached;
- schema-cache invalidation still runs (harmless: no cached data tables);
- the DDL audit row is inserted (12.04 §3.3) **before** the offset is
  acknowledged; its failure fails the DDL attempt (12.04 §3.4) — in this
  mode the audit table is the only output, so a swallowed audit failure
  was a silent loss.
Consequence: `binlog_history.history` holds the DDL text of every captured
DDL, and no ClickHouse table changes shape.

### 3.5 Snapshots
`snapshot.mode` is honoured as in the other modes: with `initial` the
snapshot rows (`op = r`) are recorded in the audit table like streamed rows
(`_operation = READ`); with `schema_only` / `no_data` only the stream is
recorded. The snapshot-completion control record commits under the
quiescence rule of 09.04 / I12 unchanged.

### 3.6 Startup
Identical to mode 2 (12.01 §3.5): history connection, `CREATE DATABASE IF
NOT EXISTS`, audit-table creation (loud on failure: the engine does not
start without the audit table), and the banner, whose second line reads
`"replication-log-only: only the audit table will be written"` in this
mode.

### 3.7 Configuration contract
A mode-3 connector sets exactly:
```
replication.history.enable: "true"
replication.history.replication_log_only: "true"
replication.history.database.name: "<audit database>"   # default binlog_history
replication.history.table.name: "<audit table>"         # default history
replication.history.ttl: "<days>"                        # default 30
```
`single.threaded` may take either value (§3.3). `auto.create.tables`,
`clickhouse.database.override.map`, prefix and suffix settings have no
effect in this mode on either engine: nothing is routed.

---

## 4. Invariants Preserved
- **Invariant I8 (Durable Offset Quiescence)**: preserved with the audit
  table as the written target (§3.2); the handoff FIFO of 09.01 and the
  control-record gating of 09.04 are unchanged.
- **Invariant I9 (Loud Failure)**: a DML audit insert failure fails the
  batch loudly and a DDL audit insert failure fails the DDL attempt (12.04
  §3.4); the startup creation failure fails the engine start (§3.6) — all
  three matter most in this mode, because the audit table is the only
  output.
- **Invariant I12 (Snapshot Completion)**: unchanged.
- **Spec 03.02 parity contract**: holds (§3.3).
- **Spec 10.06 (no-loss is parameter-independent)**: applies to the audit
  rows: no flush/buffer/pool/retry parameter can move the committed offset
  past an un-audited record.

---

## 5. Verification Criteria
- `ReplicationLogOnlyIT.testReplicationLogOnlyWritesToBinlogHistoryOnly()` — §3.1 with `snapshot.mode=initial`: `employees.log_only_test` holds zero rows, `binlog_history.history` exists and holds rows, and no `binlog_history.log_only_test` table was created; the assertion messages name the table each query counts (resolved Gap G-12.05-3).
- The end-to-end history suite (single-threaded variants) — §3.3: on the single-threaded engine in mode 3 the audit database holds only the audit table; `processRecordsByTopic` is never reached (no unit test can observe the skip without a live audit-table connection).
- `ReplicationLogOnlyDurableWatermarkTest.logOnlySuccessAdvancesTheWatermark()` — §3.1 step 3: a successful log-only batch records the highest offset of every partition in the durable map.
- `ReplicationLogOnlyDurableWatermarkTest.logOnlyFailureDoesNotAdvanceTheWatermark()` — §3.1 step 3 / §3.2: a batch whose audit write throws records nothing, so `preCommit` cannot commit past rows that are not in ClickHouse.
- `ReplicationLogOnlyDurableWatermarkTest.redeliveryDoesNotLowerTheWatermark()`, `ReplicationLogOnlyDurableWatermarkTest.mergeHelperToleratesEmptyInput()`, `ReplicationLogOnlyDurableWatermarkTest.mergeHelperSkipsRecordsWithoutCoordinates()` — §3.1 step 3: the merge is max-per-partition and inert on a null, empty or coordinate-less batch.
- `ClickHouseBatchWriterDatabaseResolutionTest.testResolveDatabaseNameReplicationHistoryProtected()`, `ClickHouseBatchWriterDatabaseResolutionTest.testResolveDatabaseNameLogOnlyAloneIsStandard()` — the single-threaded routing predicate: `enable` routes to the history database; `log_only` alone does not (12.01 §3.4).
- `MySqlDDLParserListenerImplTest.testReplicationHistorySkipsDatabaseLevelDdl()` — §3.4: database-level DDL translates to nothing in history mode.
- The end-to-end history suite (three connectors side by side, kill -9 restart, single-threaded variants, degenerate combination) — a mode-3 connector on each engine writes only the audit table, executes no DDL, and resumes after a kill -9 with its offset behind no un-audited record.
- Lean: `Replication.History.log_only_runnable_writes_no_data_rows`, `Replication.History.log_only_history_still_written`, `Replication.History.log_only_flag_alone_is_standard_on_runnable`, `Replication.History.both_engines_skip_data_in_log_only`, `Replication.History.both_engines_route_alike`, `Replication.History.database_ddl_ignored_in_history_mode`; old-behaviour witnesses `Replication.History.old_writer_path_ignored_log_only`, `Replication.History.old_routing_diverged_on_log_only_alone`.
- **Coverage gaps**: no unit test asserts the DDL audit row in mode 3 or checks offset progress after a restart in mode 3 outside the end-to-end suite.

---

## 6. Gaps resolved in this change
| Id | Where | Old behaviour | New behaviour | New-property theorem | Old witness |
|---|---|---|---|---|---|
| G-12.05-1 | `ClickHouseBatchWriter.persistRecords` | no `log_only` skip on the single-threaded path: a mode-3 connector with `single.threaded=true` replicated data as SCD2 tables into the history database | the same skip as the multi-threaded engine (§3.3) | `Replication.History.both_engines_skip_data_in_log_only` | `Replication.History.old_writer_path_ignored_log_only` |
| G-12.05-2 | `ClickHouseSinkConnectorConfig` doc strings | "only track binlog position without inserting data" omitted the audit table; `enable` described "history tables" without saying which | both doc strings state the modes of 12.01 §1 (§2) | — | — |
| G-12.05-3 | `ReplicationLogOnlyIT` | assertion message named `binlog_history.log_only_test` while the query counted `binlog_history.history`; no assertion that no data table was created | messages name the counted table; asserts the absence of `binlog_history.log_only_test` (§5) | — | — |

---

## 7. Failure Modes & Recovery
In mode 3 the audit table is the replica. Every audit-table failure mode of 12.04 §7 applies with the blast radius of a replica failure, and it is referenced rather than repeated here. What is specific to this mode is that the connector still parses and translates every DDL it will never execute, so a translator limitation stops a recorder that did not need the translation. Leaving the mode also has no data tables to fall back on.

- **FM-12.05-1 A DDL the translator cannot parse halts the recorder**
  - **Trigger**: a captured DDL that the ANTLR grammar rejects, or an `ALTER TABLE` clause the translator does not know.
  - **Behaviour**: `performDDLOperation` calls `ddlParserService.parseSql` **before** the `replication_log_only` gate (§3.4). `ErrorListenerImpl.syntaxError` throws `RuntimeException("Error parsing DDL")`, and `MySqlDDLParserListenerImpl` throws `DDLReplicationException("ALTER TABLE clause not supported by the DDL translator: ...")`. The DDL call site wraps any failure in `DDLReplicationException("DDL replication failed for [<DDL>]; stopping the pipeline ...")` and the engine halts. The failure comes before the audit insert, so the statement is not even recorded. After a restart it is redelivered and fails again.
  - **Detection**: loud. ERROR `Error parsing`, then the `DDL replication failed for [...]` exception, at the DDL. Repeated restarts end in the terminal exit of spec 10.04 (code 3).
  - **Blast radius**: all recording stops at that statement. Nothing is lost while the offset holds and the binlog is retained.
  - **Recovery**: none by configuration. With the connector stopped, move past that one DDL event with `sink-connector-client update_binlog --binlog_file <f> --binlog_position <next event>` (or `--gtid` including its transaction). Then insert the statement's audit row by hand, from the source binlog (`ddl` = the raw text, coordinates of the event). That satisfies Invariant I15 item 2 for mode 3: the only target the event touched is its audit row.
  - **RTO**: a restart (about 20 s) plus the manual audit insert. Operator-dependent.
  - **Test**: GAP: a unit test driving `performDDLOperation` in mode 3 with an unparseable DDL and asserting that the raw DDL is audited and acknowledged without translation.
  - **DEFECT**: in replication-log-only mode a translation that is never used can stop the recording.

- **FM-12.05-2 The audit write fails: the only output stops**
  - **Trigger**: see 12.04 §7 FM-12.04-1 (ClickHouse down or read-only, part or memory limits, a dropped audit table, missing grants).
  - **Behaviour**: the batch fails before anything is acknowledged. After the audit insert there is no other write in this mode, so the offset certifies exactly the audit rows (§3.2).
  - **Detection**: as 12.04 §7 FM-12.04-1: `ClickHouseBatchRunnable exception - Task(...)` followed by the retriable or FATAL line.
  - **Blast radius**: all recording stops. Nothing is lost.
  - **Recovery**: as 12.04 §7 FM-12.04-1.
  - **RTO**: the backoff delay after the cause is removed (spec 10.02), or a restart of about 20 s.
  - **Test**: `ReplicationLogOnlyIT.testReplicationLogOnlyWritesToBinlogHistoryOnly()` pins the healthy path.

- **FM-12.05-3 The recording duplicates, empties or expires events**
  - **Trigger**: a restart during unacknowledged batches (12.04 §7 FM-12.04-2), an unserialisable value (FM-12.04-5), or an outage longer than `replication.history.ttl` (FM-12.04-6).
  - **Behaviour**: as referenced. In this mode each of them is a defect of the replica itself.
  - **Detection**: as referenced. None for duplicates and TTL expiry. The ERROR `Error serializing ... to JSON` for empty images.
  - **Blast radius**: consumers that count, time or replay events from the recording get double counts, empty images or gaps.
  - **Recovery**: as referenced: the per-day de-duplication, a manual re-insert from the binlog, or `MODIFY TTL` before catch-up.
  - **RTO**: as referenced (per affected day, or manual).
  - **Test**: `BinLogHistoryRedeliveryTest.redeliveryAfterRestartBindsTheSameSortingKeyAndVersion()` (disabled, DEFECT, see 12.04).
  - **DEFECT**: see 12.04 §7 FM-12.04-2, -5 and -6. In this mode they corrupt the replica.

- **FM-12.05-4 Leaving mode 3 finds no data to continue from**
  - **Trigger**: the operator switches `replication_log_only` to `false`, keeping the offset, to start writing data tables.
  - **Behaviour**: no data table exists (§3.1). From the next batch, mode 2 creates SCD2 tables that hold only keys changed after the switch, with the consequences of 12.01 §7 FM-12.01-2.
  - **Detection**: none (12.01 §7 FM-12.01-2).
  - **Blast radius**: every data table is incomplete from the start.
  - **Recovery**: a new snapshot, not a switch: stop, `sink-connector-client delete_offsets` and `delete_schema_history`, `snapshot.mode=initial`, then start. Or run a separate mode-2 connector beside the recorder.
  - **RTO**: a full snapshot (hours on large sources).
  - **Test**: GAP (as 12.01 §7 FM-12.01-2).
  - **DEFECT**: the switch is accepted silently (12.01 §7 FM-12.01-2).

- **FM-12.05-5 DDL that is ignored is also not recorded**
  - **Trigger**: `disable.drop.truncate=true`, or DDL filtered by `checkIfDDLNeedsToBeIgnored` (not captured, snapshot DDL without `enable.snapshot.ddl`), on a recorder.
  - **Behaviour**: `performDDLOperation` returns before the audit insert (12.04 §3.4). The recording has no row for the statement.
  - **Detection**: ERROR `Ignoring TRUNCATE of table <t> because disable.drop.truncate=true; ...` for a skipped TRUNCATE (spec 06.08 §3.3 item 5), WARN `DROP of [<tables>] kept because disable.drop.truncate=true: ...` for a skipped DROP TABLE or DROP DATABASE, or INFO `Ignored Source DB DDL: ...`, per statement.
  - **Blast radius**: the recording silently lacks those statements, although in this mode nothing would have been executed anyway.
  - **Recovery**: do not set `disable.drop.truncate` on a mode-3 connector. Statements already missed can be re-read from the source binlog while it is retained.
  - **RTO**: a restart (about 20 s) for the configuration. Missed statements are manual.
  - **Test**: GAP: a unit test asserting that a mode-3 connector audits a DDL that `disable.drop.truncate` suppresses.

Summary: 5 failure modes, 3 DEFECT, 3 GAP.
