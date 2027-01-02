# Spec 06.08: DDL Execution, Cache Invalidation & Pipeline Resumption

## 1. Executive Summary & Purpose
Specifies the final phase of DDL replication: executing the translated DDL on ClickHouse, invalidating metadata caches, committing the DDL offset, and unparking worker threads.

---

## 2. Codebase Mapping on 2.11.0
- **Primary Source**: `sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/cdc/DebeziumChangeEventCapture.java`
- **Methods**: `performDDLOperation()`, `processEveryChangeRecord()` (DDL branch), `drainBeforeDDL()`, `checkIfDDLNeedsToBeIgnored()`, `sourceDatabaseName()`, `isDropOrTruncateDisabled()`
- **Capture filter**: `sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/ddl/DdlCaptureFilter.java` (`isCaptured(database, table, props)`; the list property names are its `DATABASE_INCLUDE_LIST` / `DATABASE_EXCLUDE_LIST` / `TABLE_INCLUDE_LIST` / `TABLE_EXCLUDE_LIST` constants, read from Debezium's `RelationalDatabaseConnectorConfig`)
- **Statement kind**: `MySqlDDLParserListenerImpl.isDropOrTruncateStatement()` (set by `enterDropTable`, `enterTruncateTable`, `enterDropDatabase`), `MySQLDDLParserService.isDropOrTruncateStatement(CommonTokenStream)`, `PostgreSQLDDLParserService.isDropOrTruncateStatement(CommonTokenStream)`
- **Failure type**: `DDLReplicationException` (same package)
- **Helpers**: `DebeziumChangeEventCapture.isSnapshotOffsetValue()`, `splitStatements()`, `recordDdlMetrics()`, `resolveErrorTableName()`, `retainCapturedRenamePairs()`, `compiledIgnoreRule()`, `ensureCreatedTableDatabase()`; `sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/cdc/DdlTableNames.java` (`qualifiedName()`, `renamePairs()`, `affectedQualified()`, `createdTableDatabase()`); `sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/operations/ClickHouseCreateDatabase.java` (`createNewDatabase()`, `createNewDatabaseStrict()`)

---

## 3. Operational Specification

When DDL translation yields one or more ClickHouse SQL statements:
1. **Execution**:
   The statement is executed via `systemDbConnection.createStatement().execute(clickHouseQuery)`.
2. **Table Key Resolution**:
   Resolves affected table names from the AST or source event topic.
3. **Cache Invalidation**:
   - `CacheInvalidationManager.getInstance().invalidateTable(tableKey)` increments the table version counter.
   - Clears proven-absent column sets for the affected table.
   - If table resolution is ambiguous, calls `invalidateAll()` to bump `globalEpoch`.
4. **Offset Acknowledgment**:
   `committer.markProcessed(record)` acknowledges the DDL event offset.
5. **Worker Resumption**:
   Calls `executor.resume()`, setting `isPaused = false` and waking parked workers.
   The resume runs in a `finally` and is **guarded** by `executor != null`: in
   single-threaded mode there is no pool, so the guard prevents an NPE.
6. Post-DDL records now proceed against the newly altered table schema.

### 3.1 DDL Failure Is Terminal and Loud (not swallowed)

A DDL that cannot be applied must STOP the pipeline, never be skipped while the
row stream continues — continuing past an unapplied schema change writes every
later row against a ClickHouse schema that no longer matches MySQL, a silent,
count-clean divergence (violates the Prime Directive and Invariant I9).

1. **Wrapping**: The DDL branch of `processEveryChangeRecord()` wraps
   `drainBeforeDDL()` + `performDDLOperation()`. Any failure — a drain abort
   (`IllegalStateException`), or a failed DDL execution in
   `performDDLOperation()` (first attempt when `ddl.retry` is off, retry
   exhaustion when it is on; see §3.2) — is raised as `DDLReplicationException`.
2. **Non-swallowing**: `processEveryChangeRecord()` catches
   `DDLReplicationException` **ahead of** its generic `catch (Exception e)`
   catch-all (which exists only to keep one malformed DML record from killing
   the stream) and re-throws it. The exception therefore leaves
   `handleChangeEventBatch()` / the Debezium `handleBatch` consumer and halts
   the engine.
3. **Recoverable retry**: Because the engine halts before the DDL offset is
   committed, a restart re-delivers the DDL from the last committed position.
   This is the genuine retry the drain abort was always intended to enable; the
   prior behaviour logged the abort and let the row stream advance, which was
   neither a retry nor safe.
4. **Single-threaded mode**: `drainBeforeDDL()` returns immediately when
   `executor == null` (no worker pool; rows are persisted inline before the DDL
   record is handled), so the first DDL is applied rather than dropped by an NPE.
5. **The DDL field is located case-insensitively and read by the matched name.**
   Debezium spells the statement field `ddl` on most MySQL streams but `DDL` on
   others. The branch finds the field by `equalsIgnoreCase` and then reads it
   back as `matchingDDLField.name()`, because `Struct.get` is case-sensitive: the
   pre-fix hard-coded `"ddl"` threw `DataException` for every uppercase event, the
   catch-all logged and dropped the statement, and the row stream kept advancing
   past a schema change nothing had applied, ignored or barred. A DDL value that
   is present but not a `String` throws `DDLReplicationException` naming the
   field: it cannot be read, so it can be neither applied nor ignored. The whole
   DDL branch — extract, classify, ignore-rule evaluation, drain, apply — sits
   inside a guard that turns every failure that is not already a
   `DDLReplicationException` into one (keeping the original as cause), ahead of
   the catch-all, so nothing on this path is ever skipped as a control record.

### 3.2 `ddl.retry` decides whether to RETRY, never whether a failure is loud

`performDDLOperation()` executes the translated statement(s) inside a bounded
retry loop (`MAX_RETRIES` attempts, `DebeziumChangeEventCapture.ddlRetryBackoffMs` = 10 s apart). The `ddl.retry` property
(`SinkConnectorLightWeightConfig.DDL_RETRY`, default unset = `false`) controls
only whether further attempts are made after a failure. It never permits the
loop to be left normally after a failure.

1. **Error record first.** Every failed attempt is logged and written to the
   error table (`ErrorLogger.createErrorTable` + `ErrorLogger.logError`) BEFORE
   the retry decision, so the record exists whether or not the pipeline halts.
2. **`ddl.retry` unset / `false` (the default): terminal on the first attempt.**
   `DDLReplicationException` is thrown immediately, carrying the underlying
   exception as its cause. Leaving the retry loop normally is forbidden: it
   acknowledges the DDL offset and lets the row stream continue against a
   ClickHouse schema that no longer matches MySQL. This was observed in a
   production deployment — an `ALTER TABLE` rejected by ClickHouse was logged
   and skipped, the table stayed without the new column, and later rows were
   written count-clean against the stale schema.
3. **`ddl.retry=true`: bounded retries, then terminal.** After `MAX_RETRIES`
   failed attempts `DDLReplicationException` is thrown, carrying the LAST
   failure as its cause.
4. In both cases the exception leaves through §3.1 (re-thrown ahead of the
   catch-all, engine halts, offset not advanced, restart re-delivers the DDL).
5. **An interrupt during the wait between attempts ends the loop.** The
   interrupt flag is restored and `DDLReplicationException` ("Interrupted while
   waiting to retry DDL; it was not applied") is thrown at once, leaving
   through §3.1 like any terminal failure. Swallowing the interrupt (the
   previous behaviour: log and continue) kept a stopping engine retrying for
   up to `MAX_RETRIES` x 10 s with the stop request lost.
6. **A DDL that succeeded is never executed again.** `MAX_RETRIES` is the
   number of ATTEMPTS, and at least one is always made: `errors.max.retries=0`
   used to skip the loop, so the DDL was never executed yet was acknowledged.
   Within one record, each step carries a done-flag (the ClickHouse statements,
   the replication-history bulk closes, the primary-key rebuild, the
   back-fill task, the audit row). A failure of a step AFTER the statements
   succeeded retries only the steps that have not completed; re-running a
   succeeded `DROP COLUMN` or `RENAME` is not safe to rely on being a no-op.
7. **Statements are split outside quotes.** The translated text is one
   statement per line, but a newline inside a quoted literal or identifier (a
   multi-line `COMMENT '...'`) is part of that statement. `splitStatements`
   splits on newlines outside single quotes, double quotes and backticks
   (honouring backslash escapes) and skips blank statements; each statement is
   executed and its schema visibility awaited (spec 06.01 FM-06.01-5).
8. **A translated `CREATE TABLE` ensures its destination database first.** The
   translator qualifies the table with its destination database (it emits
   `CREATE TABLE IF NOT EXISTS` followed by the backticked destination
   `db`.`table`), and ClickHouse answers a database it does not have with
   `Code: 81 UNKNOWN_DATABASE` — in the classifier's NON-retryable set, so it is
   thrown at once and `ddl.retry` cannot help. The DDL path executes on the
   process-wide `BaseDbWriter`, built on the `system` database, and the worker's
   ensure-once guard fires only when a worker opens a connection for a database
   that already has rows to write, so a source `CREATE TABLE` for a newly
   created database had nothing to create it and halted replication for every
   table on the host.
   - **Which statement.** Only `CREATE [OR REPLACE] TABLE [IF NOT EXISTS]` with a
     table reference. The database is the table's own qualifier; an unqualified
     reference resolves to the DDL's destination database, which already carries
     `clickhouse.common.database.prefix`, the `clickhouse.database.schema.suffix`
     template, `clickhouse.database.override.map` and, with
     `replication.history.enable=true`, the history database — the same value the
     translator qualified the statement with (`DdlTableNames.createdTableDatabase`).
   - **What is issued.** `CREATE DATABASE IF NOT EXISTS` for that database,
     through `ClickHouseCreateDatabase`, with an `ON CLUSTER` clause when
     `auto.create.tables.replicated` is set — the switch the translator and the
     worker already use — so an existing database is a no-op. It runs before the
     `CREATE TABLE` that names it, on the DDL writer's connection.
   - **Strictly.** Through `ClickHouseCreateDatabase.createNewDatabaseStrict`
     (`DBMetadata.executeSystemQueryOrThrow`), so a refused `CREATE DATABASE`
     fails the DDL rather than returning normally and being recorded as executed
     and skipped by the retry loop (spec 08.01 FM-08.01-6).
   - **Nothing else.** `ALTER`, `DROP` and `RENAME` never ensure a database. An
     `ALTER` against a missing target stays loud, because auto-creating the
     database would let a mis-scoped filter provision it and then fail on the
     table, masking the configuration error that filter exists to surface (§3.3
     item 3: the `ALTER` on an uncaptured table fails `Code: 60` and is
     terminal); recreating a database as a side effect of a suppressed
     destructive statement would resurrect a removed object.
   - **Not conditional on `auto.create.tables`.** A database is a container, not
     a table: creating it does not create the table, and a missing database is
     what turns a terminal DDL into a crash.
9. **Error table and metric.** The failure record goes to
   `default.error.table`, read through the connector config so its default
   (`replica_source_error`, the table `ErrorLogger` writes to) applies; the
   property is never read raw (it is null when unset). The DDL is counted in
   `clickhouse.sink.ddl` with `fail=false` on success and `fail=true` on
   failure, by the milliseconds measured from before its execution.

---

### 3.3 Which DDL is ignored before execution (`checkIfDDLNeedsToBeIgnored`)
The DDL string handed to `checkIfDDLNeedsToBeIgnored` is read from the field
name that matched case-insensitively, so the ignore rules apply identically on a
stream that spells the field `DDL` and on one that spells it `ddl` (§3.1 item 5).
Before the pre-DDL drain and before translation, the DDL branch of
`processEveryChangeRecord` drops a DDL — logging it once at INFO from the rule
that rejects it (the line names the rule; the branch itself adds only a DEBUG
line, so a multi-KB statement is never written twice) and setting
`lastIgnoredDDL`, draining nothing (spec 06.01 §3.5), executing nothing and
committing nothing for it (the next acknowledged record covers its offset) —
when any of the following holds, in this order:

1. `disable.ddl=true` — no DDL is replicated at all.
2. The statement matches an entry of `ignore.ddl.regex` (a `||`-separated list
   of regular expressions, `find` semantics) or one of the bundled patterns
   (`IgnoreDDLRegexLoader`). An entry that does not compile, or a blank entry
   (which would match every DDL), refuses the start (`IgnoreDdlRegexPreflight.check`).
   An entry that still fails when it is evaluated throws `DDLReplicationException`
   and halts the pipeline; it is never logged and skipped (spec 01.03 FM-01.03-2).
3. **The DDL belongs to a table the connector does not capture.** The source
   database is read from the schema-change record (`sourceDatabaseName`: the
   key's `databaseName`/`db`, else the value's `source.db`; never the
   destination name, which may be prefixed/overridden) and the tables from
   `tableChanges[].id` / `source.table` plus both sides of a rename. Each
   `db.table` is judged by `DdlCaptureFilter.isCaptured` with Debezium's
   semantics: `database.include.list` / `database.exclude.list` and
   `table.include.list` / `table.exclude.list` are comma-separated regular
   expressions matched **in full and case-insensitively**; an include list,
   when set, is the whole rule and the exclude list is ignored. The four
   property names are never restated as literals in the sink: every reader
   (`DdlCaptureFilter`, `KeylessTablePreflight`, `VersionHighWaterMark`, the
   backfill resumption scan) takes them from Debezium's
   `RelationalDatabaseConnectorConfig` field definitions through the
   `DdlCaptureFilter` constants, so a rename on the Debezium side surfaces at
   the dependency bump instead of silently turning the filter into a no-op
   (`DdlCaptureFilterTest.propertyNamesComeFromDebezium`). A multi-table
   DDL is kept when ANY of its tables is captured; a table-less DDL
   (`CREATE DATABASE`) is judged by the database lists only; an unknown
   database is never filtered; an uncompilable exclude pattern is ignored
   rather than treated as a match (conservative: never drop a DDL by guessing).
   **Why:** Debezium emits a schema-change event for every table of the
   captured databases unless
   `schema.history.internal.store.only.captured.tables.ddl=true`, and the sink
   applied every one of them — a `CREATE TABLE` outside `table.include.list`
   created a spurious ClickHouse table, and an `ALTER` on such a table failed
   on the missing target (`Code: 60`) and, being terminal (§3.1), halted the
   whole pipeline for a table nobody asked to replicate. Rows of such a table
   never reach the sink, so neither may its schema. Operators should still set
   `schema.history.internal.store.only.captured.tables.ddl=true` (and
   `...captured.databases.ddl=true`): it keeps Debezium's schema history and
   startup small; this filter is the sink-side guarantee for configurations
   that do not.
4. The DDL was emitted during the snapshot and `enable.snapshot.ddl` is not
   `true`.

Then, **after** `parseSql` (which is what computes the statement kind):

5. `disable.drop.truncate=true` and the statement is, at statement level, a
   `DROP TABLE`, `TRUNCATE [TABLE]` or `DROP DATABASE` (MySQL: decided by the
   parse tree via `MySqlDDLParserListenerImpl.enterDropTable` /
   `enterTruncateTable` / `enterDropDatabase`; the token helpers in both parser
   services test the first significant tokens). `ALTER TABLE ... DROP COLUMN`,
   `DROP INDEX` and `ALTER COLUMN ... DROP DEFAULT` are schema evolution and
   are never caught. A skipped `TRUNCATE` is logged at ERROR; a skipped `DROP TABLE`
   or `DROP DATABASE` is logged at WARN. Both are skipped, never executed. The
   TRUNCATE ERROR names the table, the binlog position of the event (`file:pos` from
   its source offset, or `not available` when the event carries none) and the
   consequence: ClickHouse keeps the rows the source truncated, so the table no
   longer matches MySQL until it is resynced (`ch-mysql-resync`, spec 11.04).
   The same switch guards the CDC row path (`op = t` on the Kafka Connect
   engine, spec 04.05 §3.3): the TRUNCATE / history bulk close is skipped,
   logged at ERROR with the same wording, and the event is marked applied.

   **Snapshot-phase DDL is exempt.** The suppression applies only to streaming
   DDL (`isSnapshotDDL(sr)` is false). With `enable.snapshot.ddl=true` Debezium
   bootstraps the target schema by emitting `DROP TABLE IF EXISTS` +
   `CREATE TABLE` for each captured table; that `DROP` is schema initialisation,
   not a source-initiated data drop during replication. Suppressing it would
   leave a stale target table (e.g. a pre-created one with a narrower column
   type) that the following `CREATE ... IF NOT EXISTS` cannot replace, so the
   replica would no longer match MySQL — the opposite of the option's purpose.
   `disable.drop.truncate` freezes drops seen WHILE STREAMING, never the
   snapshot schema.

   **Snapshot classification.** The source offset's `snapshot` entry is a
   `Boolean` for some connector versions and a String for others. It is a
   snapshot when it is `true` or one of `TRUE`, `INITIAL`, `LAST`, `BLOCKING`,
   `INITIAL_ONLY` (case-insensitive, trimmed); `false`, `FALSE`, an absent
   offset, an empty value or any other type is streaming. A blind cast to
   `Boolean` or `String` threw `ClassCastException` for the other form.
   Snapshot DDL is ignored unless `enable.snapshot.ddl=true`.

   **Qualifiers and RENAME pairs.** Each table a DDL affects is matched in ITS
   database: the qualifier of its `tableChanges` id, or of its rename side, is
   kept (MySQL sources; PostgreSQL's `schema.table` is not a database), and only
   an unqualified table is matched in the record's own database. A multi-table
   `RENAME TABLE a TO b, c TO d` is narrowed to the pairs where either side is
   captured (renamed into or out of the replicated set); an all-captured
   statement is unchanged and one with no captured pair is ignored, so an
   excluded table is never renamed on ClickHouse. The ignore-rule regexes
   (`ignore.ddl.regex` and the bundled patterns) are compiled once and cached.

   **A rename target is pulled in only by an INCLUDE rule that names it, not by
   an include list merely being non-empty.**
   `DdlCaptureFilter.isRenameTargetPulledIntoInclude(targetDatabase, targetTable, props)`
   matches the target against `table.include.list`, and against
   `database.include.list` for the target's database; only an include rule
   counts, because being outside an exclude list is not the same as being asked
   for. So with `table.include.list=db\.a`, the pair `RENAME TABLE db.b TO db.c`
   is dropped — no include rule names `db.c`, and keeping it created a
   ClickHouse table Debezium's row filter never fills — while
   `RENAME TABLE db.b TO db.a` is kept, because the rename is how the captured
   table is created. The target is judged in ITS database (its own qualifier on a
   MySQL source), never in the pair source's. An uncompilable include pattern
   matches nothing, so it pulls nothing in. `retainCapturedRenamePairs` — the
   production call site — calls the three-argument form with the pair's rename
   TARGET; the deprecated two-argument
   `isRenameTargetPulledIntoInclude(sourceDatabase, props)` answers only the
   "is an include rule in force" half, is retained for source compatibility, and
   is not called by the connector. Tests:
   `DdlCaptureFilterTest.renameTargetMustMatchTheTableIncludeList`,
   `.renameTargetOutsideEveryIncludeIsDropped`, `.uncompilableIncludePullsNothingIn`,
   and the production path in
   `DdlRenameAndQualifierFilteringTest.renameTargetOutsideTheIncludeListIsDropped`,
   `.renameTargetIsJudgedInItsOwnDatabase`.

   **Deliberate, operator-chosen divergence.** With `disable.drop.truncate=true`
   ClickHouse keeps rows and tables the source removed, so the replica is no
   longer equal to MySQL; the option exists for targets that must retain
   history and is off by default. Before this revision the option was dead: it
   was tested BEFORE `parseSql` set the flag it reads (always false), and the
   flag was raised by ANY `DROP` token, so had it worked it would also have
   swallowed column drops and index drops. Each skipped TRUNCATE is logged at
   ERROR (item 5) because a silent skip leaves the replica divergent with no
   operator-visible sign.

   The WARN names what was kept and the setting that kept it, in the same form as
   the other `disable.drop.truncate` WARNs: `DROP of [<tables>] kept because
   disable.drop.truncate=true: ...` (a skipped DROP TABLE or DROP DATABASE; the
   TRUNCATE of item 5 has its own ERROR line).

   **Partition DROP and TRUNCATE are always ignored.** `ALTER TABLE t DROP PARTITION p`
   and `ALTER TABLE t TRUNCATE PARTITION p` are ignored by the bundled rules whatever
   `disable.drop.truncate` is set to. The source removes the partition's rows and
   ClickHouse keeps them: a deliberate divergence. It is ignored, not refused, so that
   routine partition rotation does not halt a replica. For a captured table the
   connector logs one WARN naming the table and the partition
   (`Ignoring DROP PARTITION p of table t: ...`). A partition operation on an
   uncaptured table is silent, like any uncaptured DDL.
   Limitation (open): the bundled rules match anywhere in the statement, so a
   multi-clause `ALTER` that contains a partition DROP or TRUNCATE is ignored as a
   whole, including its other clauses. Splitting the clauses is not done in this revision.

---

## 4. Invariants Preserved
- **Invariant I5 (DDL Barrier Quiescence)**: Cache invalidation takes effect before any post-DDL rows begin query formulation.
- **Capture parity (Prime Directive)**: the sink applies DDL for exactly the tables whose rows it replicates (§3.3 rule 3).
- **Invariant I9 (Loud Failure)**: A DDL that cannot be applied halts the pipeline instead of being swallowed while offsets advance past it.
- **Invariant I5/I9 (At-most-once execution per attempt budget)**: a DDL whose ClickHouse statements succeeded is not executed again by the retry loop, and a retry budget of zero still makes one attempt (§3.2 item 6).
- **Capture parity (Prime Directive)**: a table is matched against `table.include.list` / `table.exclude.list` in its own database, and a multi-table RENAME applies only the pairs touching a captured table (§3.3).

---

## 5. Verification Criteria
- `DdlFailureModesTest.interruptBetweenDdlRetriesHaltsAndKeepsTheFlag` — §3.2 item 5: with `ddl.retry=true` and the thread interrupted, the refused DDL throws `DDLReplicationException` naming the interrupt in under 9 s, the interrupt flag is still set and the offset is not acknowledged (pre-fix: the loop slept out the remaining attempts and cleared the flag).
- `DdlCaptureFilterTest` — §3.3 rule 3: include/exclude table lists, database lists, include-over-exclude, full case-insensitive match, unknown database kept, uncompilable patterns; §3.3 rename targets `renameTargetMustMatchTheTableIncludeList`, `renameTargetOutsideEveryIncludeIsDropped`, `uncompilableIncludePullsNothingIn`.
- `DdlIgnoreRulesTest.ddlOutsideIncludeListIsIgnored`, `DdlIgnoreRulesTest.excludeAndDatabaseListsApply`, `DdlIgnoreRulesTest.multiTableAndNoLists` — §3.3 rule 3 through `checkIfDDLNeedsToBeIgnored` with schema-change records carrying `databaseName` and `tableChanges`.
- `DdlIgnoreRulesTest.mysqlFlagIsStatementKind`, `DdlIgnoreRulesTest.postgresFlagIsStatementKind` — §3.3 rule 5: `DROP TABLE`/`TRUNCATE`/`DROP DATABASE|SCHEMA` set the flag; `DROP COLUMN`, `DROP INDEX`, `DROP DEFAULT` do not (pre-fix: any `DROP` token).
- `DdlIgnoreRulesTest.disableDropTruncateIsScopedAndLive` — §3.5 through `processEveryChangeRecord`: with `disable.drop.truncate=true` a STREAMING `DROP TABLE`/`TRUNCATE` returns without executing and is recorded as `lastIgnoredDDL`; a `DROP COLUMN` still reaches execution; without the property the `DROP TABLE` reaches execution (pre-fix: the property was dead).
- `DdlIgnoreRulesTest.skippedTruncateLogsAtErrorNamingTableAndPosition` — §3.3 item 5: a streaming `TRUNCATE TABLE` skipped under `disable.drop.truncate=true` is logged at ERROR, naming the table, the binlog `file:pos` of the event and the resync requirement, and is not executed.
- `DdlIgnoreRulesTest.skippedTruncateWithoutPositionSaysSo` — §3.3 item 5: a skipped TRUNCATE whose event carries no source offset says the position is `not available`, it is not guessed.
- `DdlIgnoreRulesTest.skippedDropTableStaysAtWarn` — §3.3 item 5: a skipped `DROP TABLE` stays at WARN (only TRUNCATE is raised).
- `DdlIgnoreRulesTest.disableDropTruncateExemptsSnapshotDdl` — §3.5 snapshot exemption: a snapshot `DROP TABLE` (source offset `snapshot=INITIAL`, `enable.snapshot.ddl=true`) reaches execution despite `disable.drop.truncate=true`, so the snapshot schema bootstrap is not frozen.
- `DebeziumChangeEventCaptureTest.uppercaseDdlFieldIsIgnoredByItsMatchingRule()` — §3.1 item 5: a schema-change record whose field is spelled `DDL` is read by the matched name, the `ignore.ddl.regex` rule sees the statement and records it in `lastIgnoredDDL`, and only the trailing heartbeat's offset is committed (pre-fix: the statement could not be read, was logged and dropped).
- `DebeziumChangeEventCaptureTest.uppercaseDdlFieldThatIsNotIgnoredIsLoud()` — §3.1 item 5: the same uppercase field with no ignore rule reaches the apply path, whose failure escapes as `DDLReplicationException` naming the statement, with no offset staged.
- `DebeziumChangeEventCaptureTest.validIgnoreRuleOnLowercaseFieldSkipsWithoutADrain()` — §3.3 control: a lowercase field matching a valid ignore rule is skipped with no drain taken and no offset of its own.
- `DebeziumChangeEventCaptureTest.malformedIgnoreRuleHaltsThePipelineEvenWithATrailingHeartbeat()` — §3.3 rule 2: an `ignore.ddl.regex` that does not compile halts the pipeline with the `PatternSyntaxException` as cause, and the trailing heartbeat commits nothing past the refused DDL.
- `DebeziumChangeEventCaptureTest.nonStringDdlValueIsLoudAndCommitsNothing()` — §3.1 item 5: a DDL field whose value is not a `String` throws `DDLReplicationException` naming the field, and nothing is acknowledged.
- `DebeziumChangeEventCaptureTest.classificationFailureIsWrappedAndHalts()` — §3.1 item 5: a failure while classifying the DDL (reading its source offset) is wrapped in `DDLReplicationException` with the original `IllegalStateException` as cause, ahead of the catch-all.
- `DdlFailureLoudTest.ddlFailurePropagatesInsteadOfBeingSwallowed()` — a DDL whose drain aborts throws `DDLReplicationException` out of `processEveryChangeRecord` rather than returning null.
- `DdlFailureLoudTest.drainIsNoOpWhenExecutorIsNull()` — single-threaded mode drains as a no-op instead of an NPE.
- `DdlFailureLoudTest.ddlExecutionFailureWithoutRetryIsLoud()` — `ddl.retry`
  unset, single-threaded (`executor == null`), a writer whose connection rejects
  the statement with a non-retryable ClickHouse error: `processEveryChangeRecord`
  throws `DDLReplicationException` whose cause is that `SQLException`. Fails on
  the pre-fix code, which left the retry loop normally and returned null.
- `DdlFailureLoudTest.ddlExecutionFailureAfterRetriesExhaustedIsLoud()` —
  `ddl.retry=true` with the retry budget exhausted: `DDLReplicationException`
  carrying the last failure as its cause.
- `DdlSnapshotOffsetTest` — §3.3 snapshot classification: `snapshotOffsetValuesAreClassified`, `snapshotDdlIsIgnoredUnlessEnabled`, `streamingDdlIsNotSnapshotDdl`, `streamingDropIsStillSuppressedByDisableDropTruncate` (Boolean and String offsets, no `ClassCastException`; a streaming `DROP TABLE` with a Boolean `snapshot=false` is still suppressed).
- `DdlRetryAndMetricsTest` — §3.2 items 6-8: `postDdlFailureDoesNotReExecuteTheDdl`, `zeroMaxRetriesStillAttemptsOnce`, `splitStatementsKeepsMultiLineLiteralsWhole`, `splitStatementsSeparatesOnTopLevelNewlines`, `splitStatementsHonoursEveryQuoteKind`, `multiLineCommentIsExecutedOnce`, `alterWithRenameRunsTwoStatements`, `errorTableDefaultsToReplicaSourceError`, `configuredErrorTableIsUsed`, `successfulDdlIsCountedAsNotFailed`, `failedDdlIsCountedAsFailed`.
- `DdlCreatesDestinationDatabaseTest` — §3.2 item 8: `qualifiedCreateTableCreatesTheDatabaseOnce` (a `CREATE TABLE IF NOT EXISTS` on a backticked `ra2.cross_t` issues exactly one `CREATE DATABASE IF NOT EXISTS` for `ra2` immediately before it, on the DDL writer's connection), `unquotedQualifiedCreateTableCreatesTheDatabase` (the unquoted `ra2.cross_t` qualifier), `createTableWithIfNotExistsAfterTheNameCreatesTheDatabase` (the `CREATE TABLE if not exists` spelling the translator emits), `createOrReplaceTableCreatesTheDatabase`, `unqualifiedCreateTableFallsBackToTheDefaultDatabase` (the DDL's destination database carries the prefix, schema suffix, override map and history database), `onClusterIsEmittedWhenAutoCreateTablesReplicated` (`auto.create.tables.replicated=true` adds the `ON CLUSTER` clause), `noDatabaseIsEnsuredWithoutOne` (no qualifier and no destination database, or the `system` database, ensures nothing), `alterDropAndRenameDoNotCreateADatabase` (§3.2 item 8 scope: zero `CREATE DATABASE` statements for `ALTER TABLE` / `DROP TABLE` / `RENAME TABLE`), `truncatedCreateTableNamesNoDatabase` (`DdlTableNames.createdTableDatabase` refuses a missing name, `CREATE OR ALTER TABLE`, and the `LIKE` source), `databaseCreationRefusalFailsTheDdl` (a `Code: 497` refusal of the `CREATE DATABASE` propagates as `SQLException` and the `CREATE TABLE` is never issued).
- `ErrorTableDefaultConfigTest` — `unsetErrorTableDefaultsToReplicaSourceError`, `configuredErrorTableIsHonoured`, `configDefaultMatchesDeclaredConstant`: the config default of `default.error.table` is `replica_source_error`, not the option's own key.
- `DdlRenameAndQualifierFilteringTest` — §3.3 qualifiers and RENAME pairs: `onlyTheCapturedRenamePairIsKept`, `pairRenamedIntoTheCapturedSetIsKept`, `noneOrAllCapturedPairs`, `singlePairAndOtherStatementsAreUnchanged`, `renamePairsAreMatchedInTheirOwnDatabase`, `nonMySqlSourceIgnoresTheQualifier`, `tableChangesIdQualifierIsRespected`, `renameOutsideTheListsIsIgnored`, `qualifiedNameRespectsQuotes`, `renamePairsParsesQuotedPairs`, `affectedQualifiedHonoursKeepQualifiers`, `mySqlSourceDetection`, `ignoreRulesAreCompiledOnce`, `cachedIgnoreRuleStaysCorrect`.
- `DdlDrainDeadlockTest` — the drain still aborts a genuinely undrainable queue and stays quiescent+paused when it returns (spec 06.01).
- Mutation check: restoring `if (retryDDLProperty == false) { break; }` turns
  `ddlExecutionFailureWithoutRetryIsLoud` red.

---

## 6. Failure Modes & Recovery
The contract of this spec is binary: a DDL is either applied on ClickHouse and then acknowledged, or it halts the pipeline with its offset unacknowledged so a restart re-delivers it. Recovery from a halt is always the same shape: read the statement from the log, make ClickHouse match MySQL (fix the cause, or apply the DDL by hand and let the connector past it with `ignore.ddl.regex`), restart. The main defect below (FM-06.08-2) breaks the contract itself for every ClickHouse error outside a ten-code list.

- **FM-06.08-1 ClickHouse refuses the DDL with a non-retryable code**
  - **Trigger**: the translated statement fails with a code in `DBMetadata.NON_RETRYABLE_ERROR_CODES` (15, 44, 47, 57, 60, 62, 81, 82, 487, 497): syntax error, unknown identifier, table already exists, unknown table, access denied.
  - **Behaviour**: `DBMetadata.executeSystemQuery()` rethrows at once; `performDDLOperation()` records it in the error table (`ErrorLogger.logError`) and, with `ddl.retry` unset (default), throws `DDLReplicationException`; `processEveryChangeRecord()` rethrows it ahead of its catch-all; the engine stops with the offset unacknowledged. Codes 60, 81 and 497 are FATAL for `ClickHouseErrorClassifier`, so the stop is terminal at once; the others restart the engine `errors.max.retries` (10) times, 10 s apart, before the terminal stop.
  - **Detection**: ERROR `Non-retryable error executing query, giving up: <stmt>`, `Error executing DDL`, then `DDL failed and ddl.retry is not enabled, so it is not retried; halting the pipeline rather than skipping the schema change: [<DDL>]`; a row in the error table; FATAL `Replication is STOPPED...`; exit code 3 (immediately for FATAL codes, after about 10 x 15-20 s otherwise).
  - **Blast radius**: all replication stops at the DDL; nothing lost or duplicated.
  - **Recovery**: fix the cause if it is on ClickHouse (grant the privilege, create the missing database) and restart; otherwise apply the correct ClickHouse DDL by hand, add an `ignore.ddl.regex` entry matching exactly this statement, restart (`sink-connector-client restart` reloads the configuration), check `show_replica_status` moved past it, remove the entry.
  - **RTO**: operator time + one restart; unmeasured.
  - **Test**: `DdlFailureLoudTest.ddlExecutionFailureWithoutRetryIsLoud()`, `DdlFailureModesTest.ddlRejectedWithNonRetryableCodeIsNotAcknowledged()`, `DBMetadataExecuteSystemQueryExhaustionTest.nonRetryableRefusalIsRethrownAtOnce()`.

- **FM-06.08-2 ClickHouse refuses the DDL with any other code, or is unreachable: the DDL is acknowledged as applied**
  - **Trigger**: the statement fails with a code outside that list: `ALTER_OF_COLUMN_IS_FORBIDDEN` (524), `BAD_ARGUMENTS` (36, e.g. a `{uuid}` path outside `ON CLUSTER`), 10 (`MODIFY` of a missing column), `CANNOT_CONVERT_TYPE` (70), `UNKNOWN_FUNCTION` (46), `TIMEOUT_EXCEEDED` (159, `ON CLUSTER` queue), `TABLE_IS_READ_ONLY` (242, Keeper loss), a Keeper error; or ClickHouse is down or restarting when the DDL arrives (on a quiet stream the drain returns at once, so nothing proves ClickHouse is up).
  - **Behaviour**: `DBMetadata.executeSystemQuery()` treats every such error as retryable, retries `MAX_RETRIES` (10) times with a linear sleep (0+1+...+9 s = 45 s), then leaves its loop and RETURNS NORMALLY. `executeDDL()` therefore returns, `performDDLOperation()` never reaches its catch, invalidates the caches and calls `DebeziumOffsetManagement.acknowledgeRecords()`: the DDL offset is committed and the stream continues against the unchanged schema. The same happens when `writer.getConnection()` is null and no pool can supply one (the `break` in the same method). `ddl.retry` does not help: no exception reaches its loop.
  - **Detection**: ERROR `Error executing query: Retrying (n/10)` ten times, then INFO/WARN as if applied; for an `ADD COLUMN` the schema waiter adds WARN `Timeout (30000ms) waiting for columns to appear in <db>.<t>: [...]. Proceeding anyway -- data loss may occur for these columns...`. No error-table row, no stop. Consequences surface later or never: a missing ADD COLUMN or RENAME COLUMN fails the first row carrying the column (`MissingTargetColumnException`, spec 08.04); a missing CREATE fails with `UNKNOWN_TABLE`; a missing MODIFY (widening), TRUNCATE, DROP COLUMN or DROP TABLE is never detected.
  - **Blast radius**: silent schema divergence of the table; for TRUNCATE the replica keeps rows the source deleted; for a widening MODIFY later values may not fit the old type (spec 07); a PRIMARY KEY rebuild plan still runs its swap afterwards (spec 06.09), so for those the swap's own failure is loud.
  - **Recovery**: from the retry ERRORs, identify the statement; compare the table with `SHOW CREATE TABLE` on MySQL and apply the missing change by hand (ON CLUSTER in replicated mode); if rows were affected (TRUNCATE, widening, rename) re-synchronise the table with `ch-mysql-resync` (spec 11.04), which also rewinds the connector to the captured binlog position.
  - **RTO**: operator time + table re-synchronisation; detection itself is unbounded; unmeasured.
  - **Test**: `DdlFailureModesTest.ddlRejectedWithRetryableCodeIsLoudAndNotAcknowledged()` and `DBMetadataExecuteSystemQueryExhaustionTest.retryableRefusalIsRethrownAfterRetries()` (both disabled; both fail on 2.11.0), `DBMetadataExecuteSystemQueryExhaustionTest.retryableRefusalReturnsNormallyToday()`.
  - **DEFECT**: `executeSystemQuery` returns normally after exhausting its retries, so any ClickHouse refusal outside ten error codes, and any ClickHouse outage longer than about 45 s at DDL time, silently skips the DDL and commits its offset (violates §3.1, Invariant I9 and I15).

- **FM-06.08-3 `ddl.retry=true` holds the barrier for minutes**
  - **Trigger**: `ddl.retry=true` and a DDL that fails with an exception (non-retryable code, or a translator/rebuild exception thrown inside the loop).
  - **Behaviour**: the loop in `performDDLOperation()` retries `MAX_RETRIES` (`errors.max.retries`, 10) times, sleeping 10 s (`SLEEP_TIME`) between attempts, with the worker pool paused, then throws `DDLReplicationException("Max retries exceeded applying DDL to ClickHouse: [...]")`. An interrupt during the sleep is logged (`Error sleeping`) and swallowed, so a shutdown does not cut the loop short. `DDLReplicationException`s from the rebuild are not retried by this loop.
  - **Detection**: ERROR `Error executing DDL` per attempt, error-table rows, then the terminal message; about 100 s after the first failure.
  - **Blast radius**: every table stops for the whole retry sequence (about 100 s per DDL), then the pipeline halts; nothing lost.
  - **Recovery**: as FM-06.08-1. Prefer `ddl.retry` unset: a deterministic refusal gains nothing from ten attempts.
  - **RTO**: about 100 s of retries + FM-06.08-1 recovery; unmeasured.
  - **Test**: `DdlFailureLoudTest.ddlExecutionFailureAfterRetriesExhaustedIsLoud()`.

- **FM-06.08-4 Long-running DDL on ClickHouse**
  - **Trigger**: a DDL whose ClickHouse execution takes long: a type-changing `MODIFY COLUMN` on a large table, an `ON CLUSTER` statement waiting in the distributed DDL queue (`distributed_ddl_task_timeout`), a `Replicated*` ALTER waiting on Keeper or a lagging replica.
  - **Behaviour**: `executeDDL()` blocks the Debezium thread inside `executeSystemQuery()` with the pool paused (spec 06.01); no table replicates until the statement returns. If the JDBC socket timeout fires first, the resulting exception carries no non-retryable code: the statement is re-sent (possibly queuing a second identical change) and after the budget FM-06.08-2 applies. Whether ClickHouse returns before the data rewrite of a `MODIFY` completes depends on its `mutations_sync`/`alter_sync` settings (not verified here).
  - **Detection**: INFO `ClickHouse DDL: <stmt>` and then silence; replication lag grows; no WARN or metric while the statement runs.
  - **Blast radius**: all tables stall for the duration; possible silent skip via FM-06.08-2.
  - **Recovery**: watch `system.processes` / `system.mutations` / `system.distributed_ddl_queue` on ClickHouse; let it finish; when it was swallowed, verify the table against MySQL and apply by hand.
  - **RTO**: the ClickHouse execution time of the statement, unbounded by the connector; unmeasured.
  - **Test**: GAP: a unit test with a connection whose execute blocks, asserting the DDL path logs a periodic WARN/ERROR naming the statement and does not re-send it after a socket timeout.
  - **DEFECT**: a slow DDL stalls every table with no signal at all, and a timeout turns into a re-send and then the silent skip of FM-06.08-2.

- **FM-06.08-5 Unlogged source schema change (schema reload with `sql_log_bin=0`)**
  - **Trigger**: a DBA drops and recreates a schema or table and reloads it with `SET sql_log_bin=0`, restores a dump, or alters a table on a replica that becomes the source after a failover.
  - **Behaviour**: no DDL event exists, so nothing in this spec runs; the ClickHouse table keeps the old definition and the old rows. Row events that follow carry the new table shape; how Debezium reacts to a row image that disagrees with its schema history is Debezium behaviour (not verified here). New columns fail the first row that carries them (`MissingTargetColumnException`, spec 08.04); dropped or re-typed columns and the reloaded rows are not detected.
  - **Detection**: none from the DDL path; the value-level checksum (spec 11.02) is the detector.
  - **Blast radius**: the reloaded tables diverge in schema and rows, count-clean in the worst case.
  - **Recovery**: apply the new definition on ClickHouse by hand (`SHOW CREATE TABLE` on MySQL, translated with `sink-connector-client ddl_translate`), then `ch-mysql-resync` (spec 11.04) for every reloaded table: it captures the binlog position first, reloads with count reconciliation and rewinds the connector.
  - **RTO**: proportional to the size of the reloaded tables; unmeasured.
  - **Test**: GAP: an integration test that reloads a table with `sql_log_bin=0` (added column + changed rows) and asserts the connector stops or reports the drift within a stated time instead of continuing.
  - **DEFECT**: an unlogged schema reload is invisible to the connector; nothing detects it except an external checksum.

- **FM-06.08-6 A needed DDL is dropped by an ignore rule or the capture filter**
  - **Trigger**: an over-broad `ignore.ddl.regex` (or a bundled pattern), `disable.ddl=true`, `disable.drop.truncate=true`, or capture lists that exclude a table whose rows are nevertheless replicated.
  - **Behaviour**: `checkIfDDLNeedsToBeIgnored()` drops the statement before the drain (§3.3), records it in `lastIgnoredDDL`, commits nothing for it (the next acknowledged record covers its offset).
  - **Detection**: one INFO naming the rule (for `disable.drop.truncate`, ERROR `Ignoring TRUNCATE of table <t> because disable.drop.truncate=true; ...` with the binlog position and the resync requirement (§3.3 item 5), and WARN `DROP of [...] kept because disable.drop.truncate=true...` for a dropped table or database; WARN for a partition DROP or TRUNCATE on a captured table: `Ignoring DROP PARTITION p of table t...`). Later rows fail loudly only for a missing column (spec 08.04).
  - **Blast radius**: silent schema divergence of the affected tables (deliberate for `disable.drop.truncate`).
  - **Recovery**: narrow the rule, restart, apply the dropped DDL by hand on ClickHouse, re-synchronise the table if rows were affected (spec 11.04).
  - **RTO**: operator time; unmeasured.
  - **Test**: `DdlIgnoreRulesTest.ignoredDdlIsLoggedOnce()`, `DdlIgnoreRulesTest.disableDropTruncateIsScopedAndLive()`.

- **FM-06.08-7 Shadow-table cut-over with table-level capture lists (gh-ost, pt-online-schema-change)**
  - **Trigger**: `table.include.list` names `db.t` only; the tool creates `_t_gho`/`_t_new`, alters and fills it (none of it captured), then cuts over with `RENAME TABLE t TO _t_del, _t_gho TO t`.
  - **Behaviour**: rule 3 keeps a multi-table DDL when ANY of its tables is captured (`DdlCaptureFilter.isCaptured`), so the rename is applied: `RENAME TABLE IF EXISTS db.t to db._t_del, db._t_gho to db.t`; the shadow table never existed on ClickHouse, so (under `IF EXISTS`, ClickHouse behaviour not measured) `t` is moved to `_t_del` and no `t` remains. The migration's ALTER was applied to the uncaptured shadow table and is lost.
  - **Detection**: the next row of `t` fails with `UNKNOWN_TABLE` (Code 60, FATAL, exit code 3), unless the record-schema auto-create of spec 08.05 creates an empty `t`, in which case the pre-cut-over rows are silently orphaned in `_t_del`.
  - **Blast radius**: replication stops at the next row of `t` (or `t` silently loses its history).
  - **Recovery**: on ClickHouse `RENAME TABLE db._t_del TO db.t` (dropping an auto-created empty `t` first), apply the migration's ALTER by hand to match `SHOW CREATE TABLE` on MySQL, restart; verify with spec 11.02. Preventive: capture the shadow-table names too (`table.include.list` regex `db\.(_?t(_gho|_new|_del|_old)?)`), or use database-level lists.
  - **RTO**: operator time + restart; unmeasured.
  - **Test**: GAP: a DdlIgnoreRulesTest-style unit test for a rename whose target is captured and whose source is not, asserting the connector refuses it loudly with the remedy instead of applying it.
  - **DEFECT**: a rename that moves an uncaptured table onto a captured name is applied half-way and breaks the table's replication.

- **FM-06.08-8 A step after the DDL fails (history close, key rebuild, audit row, acknowledgement)**
  - **Trigger**: the ClickHouse statements succeeded, then a later step of the same record throws (ClickHouse refuses the bookkeeping write, the offset commit fails).
  - **Behaviour**: with `ddl.retry=true` the loop retries only the steps not yet done; the ClickHouse statements are not executed again (§3.2 item 6). Without `ddl.retry`, or after `MAX_RETRIES` attempts, `DDLReplicationException` is thrown and the offset is not advanced, so a restart re-delivers the DDL, whose statements are replay-safe (spec 06.04 §4).
  - **Detection**: ERROR `Error executing DDL` with the failing step's cause, a row in the error table, `clickhouse.sink.ddl{fail="true"}`.
  - **Blast radius**: replication stops at this DDL; no loss.
  - **Recovery**: fix the failing step's cause (ClickHouse availability, permissions on the history/error tables) and restart; the DDL is re-delivered.
  - **RTO**: `MAX_RETRIES` x `ddlRetryBackoffMs` (10 s) with `ddl.retry=true`, otherwise immediate, plus the operator's repair time.
  - **Test**: `DdlRetryAndMetricsTest.postDdlFailureDoesNotReExecuteTheDdl`.

- **FM-06.08-9 An unreadable or non-String DDL field cannot be applied, ignored or acknowledged (fixed)**
  - **Trigger**: a schema-change record whose statement field is spelled `DDL` rather than `ddl` (Debezium does on some streams), or whose statement field holds a value that is not a `String` (a numeric or binary column bound to the same name).
  - **Behaviour**: the branch finds the field case-insensitively and reads it back by the matched name, so an uppercase field is applied or ignored exactly like a lowercase one (§3.1 item 5); a non-String value throws `DDLReplicationException` naming the field. Every extract/classify/ignore-rule failure is wrapped in `DDLReplicationException` ahead of the catch-all, so the DDL can never fall through as a control record. Before the fix the hard-coded `"ddl"` read threw `DataException`, the catch-all logged it, the method returned `null`, and the caller committed the record's offset as if it were a heartbeat — the statement was applied nowhere, ignored nowhere and its position was durably passed.
  - **Detection**: ERROR `DDL replication failed for [<ddl>]; ...` or `Failed to process DDL record: ...` at the DDL, then `Engine stopped with an error:`; for a non-String value, the message names the field (`DDL field '<name>' holds a <class>, not a String`). Pre-fix: ERROR `Exception processing record` once per DDL with the pipeline reporting healthy.
  - **Blast radius**: all tables stop at the DDL; no loss; the durable offset stays behind the refused statement, so a restart re-delivers it. Pre-fix it was silent schema divergence — every later row was written against a ClickHouse schema that no longer matched MySQL, count-clean.
  - **Recovery**: the redelivered DDL is applied once its cause is fixed, or skipped deliberately with a matching `ignore.ddl.regex` entry after aligning the ClickHouse schema by hand (§3.3); restart per FM-06.08-1.
  - **RTO**: after the fix, one restart plus redelivery of the batch holding the DDL; unmeasured.
  - **Test**: `DebeziumChangeEventCaptureTest.uppercaseDdlFieldIsIgnoredByItsMatchingRule()`, `DebeziumChangeEventCaptureTest.uppercaseDdlFieldThatIsNotIgnoredIsLoud()`, `DebeziumChangeEventCaptureTest.nonStringDdlValueIsLoudAndCommitsNothing()`, `DebeziumChangeEventCaptureTest.classificationFailureIsWrappedAndHalts()`.

Summary: 9 failure modes, 4 DEFECT, 3 GAP.
