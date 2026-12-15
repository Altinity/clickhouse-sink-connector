# Spec 08.04: Column Writability Enforcement & MATERIALIZED to DEFAULT Alteration

## 1. Executive Summary & Purpose
Specifies what the writer does when the incoming record carries a source column
that the ClickHouse table cannot currently store: a `MATERIALIZED` column is
converted to `DEFAULT`; a column that is simply **absent** is added (schema
evolution on) or fails the batch loudly (schema evolution off). Only an `ALIAS`
column is ever ignored.

---

## 2. Codebase Mapping on 2.11.0
- **Primary Source**: `sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/batch/GroupInsertQueryWithBatchRecords.java`
- **Methods**: `refreshIfRecordHasUnknownColumn(...)`, `boolean enforceSourceColumnIsWritable(...)`
- **Catalog probes (strict)**: `DBMetadata#getColumnDefaultKindOrThrow`, `DBMetadata#getColumnTypeOrThrow`, `DBMetadata#getColumnDefaultExpressionOrThrow` — each returns `null` only when `system.columns` answered with no row, and throws `SQLException` when it could not answer. The lenient `getColumnDefaultKind` / `getColumnType` / `getColumnDefaultExpression` remain for diagnostic callers and delegate to them.
- **Remediation**: `DBMetadata#makeColumnWritableOrThrow` (strict) and `DBMetadata#makeColumnWritable` (lenient, reports every failure as `false`). The MATERIALIZED conversion and the schema-evolution `ADD COLUMN` (`db/operations/ClickHouseAlterTable.alterTable(...)`) both submit their DDL through `DBMetadata#executeSystemQueryOrThrow`, which reports a retry-exhausted statement instead of returning normally (spec 08.01 FM-08.01-6).
- **Failure types**: `db/batch/MissingTargetColumnException` (unchecked, terminal — registered in `ClickHouseErrorClassifier.TERMINAL_EXCEPTION_TYPES`) and `db/batch/StaleSchemaCacheException` (unchecked, retriable — an inconclusive catalog read).
- **Config knob**: `schema.evolution` (`ENABLE_SCHEMA_EVOLUTION`, default `false`)

---

## 3. Operational Specification

### 3.1 Classification of a column the record carries but the writable map lacks
After a fresh metadata read still does not produce column $C$, its
`system.columns.default_kind` decides. The kind is read with
`getColumnDefaultKindOrThrow`, so an ANSWERED probe and a probe that could not
answer are different inputs to the decision, never the same one:

| `default_kind` | Meaning | Action |
|---|---|---|
| `ALIAS` | not stored: ClickHouse computes it, so the source's value for it is **not replicated** (a real divergence, not a stale cache) | WARN once per table and column, naming the expression (`warnAliasNamesake`); the record's value is ignored; `markColumnProvenAbsent` so the probe is not repeated per record |
| `MATERIALIZED` | stored, ClickHouse-computed; shadows the source value | §3.2 convert to `DEFAULT`, re-read, bind the source value. A **deterministic** refusal (declared type or expression positively absent, `ALTER` refused with a `FATAL`-class code, `ALTER` without effect, or a non-empty re-read that still lacks the column) **fails the batch** with `MissingTargetColumnException` naming the failed remediation (§3.3). An **inconclusive** outcome (a catalog probe that threw, or a non-fatal `ALTER` failure) raises `StaleSchemaCacheException` and the batch is retried. Never continue without the source value |
| `DEFAULT` or `""` (a stored column the connector can write) | the writable map read raced a concurrent change (typically another worker's §3.2 conversion) | §3.4: re-read the writable map once; if it now has $C$, bump the version and bind it. A NULL OR EMPTY re-read is not an answer and raises `StaleSchemaCacheException` (retriable); only a non-empty re-read that still lacks $C$ reaches §3.3 |
| `null` (the query SUCCEEDED and returned no `system.columns` row: the column is positively absent) | the replica is incomplete | §3.3 |
| `SQLException` (the query could not answer) | unknown — it says nothing about the column | `refreshIfRecordHasUnknownColumn` lets it propagate to its outer `catch (Exception e)`, which invalidates the table's cache and raises `StaleSchemaCacheException` with the read failure as its cause (spec 08.06 §3.5). The batch is retried; the column is **never** reported missing on this evidence. Never proven-absent. |

**Why the two outcomes are separated.** `MissingTargetColumnException` is a
terminal failure (§6, spec 10.01 §3.1): a column the replica lacks can never
appear by retrying. `StaleSchemaCacheException` is retriable by design:
inconclusive metadata may settle on the next attempt. Collapsing them into one
"column unavailable" answer stops replication on a busy catalog, or retries a
schema defect forever — the two errors this split exists to keep apart.

A non-`ALIAS` miss is **never** recorded as proven-absent — not a missing
column, and not a `MATERIALIZED` column whose conversion failed. Doing so made
the writer drop the column's value on every subsequent record after a single
WARN, i.e. it treated the column like an `ALIAS` forever while the offset
advanced past rows written without the source value. `markColumnProvenAbsent`
is reserved strictly for `ALIAS`.

### 3.2 MATERIALIZED: Automated Schema Remediation
`enforceSourceColumnIsWritable()` constructs and executes:
```sql
ALTER TABLE `db`.`table` MODIFY COLUMN `col` type DEFAULT (default_expression)
```
- Modifies column kind in ClickHouse metadata without rewriting existing data parts.
- Invalidates local schema cache: `CacheInvalidationManager.getInstance().invalidateTable(tableKey)`.
- Subsequent `INSERT` statements now successfully bind MySQL values directly into the column, starting with the batch that triggered the conversion: that batch's INSERT is built from the post-DDL re-read and bound with the same map, not with the writer's cached map (spec 04.03 §3.5).

### 3.3 Absent column: add it, or fail the batch
The prime directive: "If a column exists in MySQL but not usefully in
ClickHouse, the ClickHouse side is wrong or incomplete. Fix the ClickHouse
side; never a log line only."

1. **`schema.evolution=true`**: run `ClickHouseAlterTable.alterTable()` for the
   record's schema (it issues `ALTER TABLE ... ADD COLUMN` for every field the
   writable map lacks, typed by `getColumnNameToCHDataTypeMapping`), keeping its
   `Exception` as `alterFailure`, then re-read the column map with
   `getColumnsDataTypesForTable`:
   - the re-read contains $C$: bump the table version (`invalidateTable`) and
     build the INSERT from the fresh map so **this** batch binds the value;
   - the re-read is null or empty: the read did not answer, so throw
     `StaleSchemaCacheException` (retriable). It is no evidence that the
     `ADD COLUMN` failed;
   - `alterFailure` is non-null and classifies as anything other than
     `ClickHouseErrorClassifier.ErrorCategory.FATAL` (a timeout, a busy
     server): throw `StaleSchemaCacheException` with it as the cause
     (retriable). The same statement may succeed on the next attempt;
   - otherwise (the re-read answered, the column is still absent, and the
     `ALTER` succeeded or was refused deterministically): throw
     `MissingTargetColumnException` with `alterFailure` as the cause when
     non-null.
2. **`schema.evolution=false`**: the kind probe answered with no
   `system.columns` row, so the column is positively absent. Throw
   `MissingTargetColumnException` naming the database, table, column and the
   `schema.evolution` knob. Nothing is written with the column silently
   omitted, and rows are never dropped or written incomplete.
3. **`MATERIALIZED` whose §3.2 conversion was refused deterministically**
   (declared type or expression positively absent, `ALTER` refused with a
   `FATAL`-class code, `ALTER` accepted but the column still reads back as
   something other than `DEFAULT`, or a non-empty re-read still lacking the
   column): throw `MissingTargetColumnException` naming the database, table,
   column and the remediation that failed
   (`ALTER TABLE ... MODIFY COLUMN ... DEFAULT <expr>`), so the operator
   applies it by hand or grants the privilege. Reporting is the fallback when
   enforcement fails, but reporting **and continuing** is not: the batch must
   not be written with the source value replaced by ClickHouse's computed one.
4. **`MATERIALIZED` whose §3.2 conversion was inconclusive** (a catalog probe
   threw, or the `ALTER` failed with a non-fatal error on EVERY attempt): the
   `SQLException` escapes `enforceSourceColumnIsWritable` and becomes a
   retriable `StaleSchemaCacheException` at the outer handler. It is not a
   refused conversion, and reporting it as one would stop a healthy connector.
   A non-fatal error that a RETRY cleared is neither inconclusive nor refused:
   `executeSystemQueryOrThrow` reports the statement's outcome, not its
   history, so an `ALTER` refused once and accepted on the next attempt
   returns normally, the post-`ALTER` read confirms `DEFAULT`, and the column
   is writable.

### 3.4 Concurrent conversion of the same column
Several workers routinely see the same `MATERIALIZED` column at once (one
table, several threads, one batch each). The column map read, the
`default_kind` read and enforcement's own `default_kind` re-read are separate
catalog queries, and another worker's `ALTER` can land between any two of
them. Two interleavings used to fail a batch that should have been written:

- the map was read while the column was still `MATERIALIZED` (so the writable
  map lacks it), then the kind was read as `DEFAULT`: the column was treated as
  absent and the batch failed with a misleading "does not exist in ClickHouse
  ... set schema.evolution" message;
- the caller read `MATERIALIZED`, then enforcement re-read `DEFAULT`: it
  returned "no longer MATERIALIZED" and the batch failed naming a conversion
  that had in fact succeeded.

Rules:
1. **A writable kind is never "absent".** When the kind reads `DEFAULT` or
   `""` (an ordinary stored column) but the writable map lacked $C$,
   `refreshIfRecordHasUnknownColumn` re-reads the map once; if it now contains
   $C$ it bumps the table version (`invalidateTable`) and builds the INSERT from
   it, exactly as the §3.2 success path does. Only if the re-read still lacks
   $C$ does §3.3 apply.
2. **Already converted is success.** When `enforceSourceColumnIsWritable`
   re-reads a writable kind, another worker converted the column; it issues no
   `ALTER` and reports the column writable, and the caller re-reads the map as
   after its own conversion (still-missing keeps the §3.3 item 3 failure).
3. **One conversion per table at a time.** `enforceSourceColumnIsWritable` runs
   under a per-table lock (`GroupInsertQueryWithBatchRecords.enforcementLock`,
   one object per fully qualified table name, never shared between tables).
   Workers that read `MATERIALIZED` together wait for the first; each re-reads
   the kind under the lock, so one `ALTER` is issued per table instead of one
   per worker. The lock is held only around the kind re-read and the `ALTER`
   of that table.

---

## 4. Invariants Preserved
- **Invariant I6 (Column Authority & Shadowing Prohibition)**: ClickHouse computed expressions never discard or shadow values supplied by MySQL; a missing replica column is added, not ignored.
- **Invariant I9 (Loud Failure)**: when the replica cannot be corrected automatically the batch fails; it does not succeed with a dropped column.

---

## 5. Verification Criteria
- `GroupInsertQueryWithBatchRecordsTest.missingPlainColumnFailsBatch()` —
  cached map lacks `note`, `default_kind` reads `""`, `schema.evolution` off:
  `MissingTargetColumnException` (pre-fix code omits the column and marks it
  proven-absent).
- `GroupInsertQueryWithBatchRecordsTest.missingPlainColumnIsAddedWhenSchemaEvolutionEnabled()`
  — same setup with `schema.evolution=true`: an `ALTER TABLE ... ADD COLUMN
  \`note\`` is issued and the INSERT built for the batch contains `note`.
- `GroupInsertQueryWithBatchRecordsTest.aliasColumnIsStillIgnoredAndProvenAbsent()`
  — `default_kind == ALIAS` keeps the pre-existing behaviour.
- `GroupInsertQueryWithBatchRecordsTest.materializedColumnWhoseConversionFailsFailsBatch()`
  — `default_kind == MATERIALIZED`, declared type unreadable (enforcement
  returns false): `MissingTargetColumnException`, no proven-absent entry
  (pre-fix code marks it proven-absent and omits the value).
- `GroupInsertQueryWithBatchRecordsTest.materializedColumnStillMissingAfterConversionFailsBatch()`
  — the `MODIFY COLUMN` reads back as `DEFAULT` but the re-read column map
  still lacks the column: same exception, no proven-absent entry.
- `GroupInsertQueryWithBatchRecordsTest.materializedColumnConvertedIsBoundInSameBatch()`
  — the successful conversion path binds the column in the same batch.
- `StaleCacheBindingMapTest.materializedColumnConvertedMidBatchIsBoundInTheSameBatch()`
  — the converted column is bound, through the executor, in the batch that
  triggered the conversion: every placeholder set, the source value written
  (pre-fix code builds the INSERT from the re-read map but binds with the
  cached one, leaving the column's parameter unset).
- `StaleCacheBindingMapTest.conversionLandingBetweenMapReadAndKindReadIsReReadAndBound()`
  — §3.4 rule 1: another worker's conversion lands between this worker's map
  read and kind read; the map is re-read, no `ALTER` is issued and the column
  is bound (pre-fix code throws "does not exist in ClickHouse ... default_kind
  'DEFAULT'").
- `StaleCacheBindingMapTest.enforcementFindingTheColumnAlreadyConvertedReReadsAndBinds()`
  — §3.4 rule 2: the conversion lands between the caller's kind read and
  enforcement's; no `ALTER`, the column is bound (pre-fix code fails the batch
  after "no longer MATERIALIZED").
- `StaleCacheBindingMapTest.concurrentWorkersIssueOneConversionAndAllSucceed()`
  — §3.4 rule 3: five workers see the column at once; exactly one `ALTER` is
  issued and every worker's INSERT binds the column (pre-fix code issues one
  `ALTER` per worker).
- `UnwritableColumnReportingTest` — MATERIALIZED → DEFAULT conversion DDL, and the
  lenient/strict split: `testMetadataFailureYieldsNullRatherThanThrowing()` pins
  `getColumnDefaultKind` degrading to null, while
  `makeColumnWritable` keeps reporting every failure as `false`
  (`testEnforcementFailureIsReportedNotThrown()`,
  `testSilentlyIneffectiveAlterIsNotReportedAsSuccess()`).
- `MissingTargetColumnEngineTest.runnableStopsTheWorkerWhenTheCatalogReportsTheColumnAbsent()`
  — §3.1 / §3.3 item 2 and spec 08.07 parity: both engines against a catalog
  that answers "no such column". The routing worker's `run()` rethrows
  `"Fatal ClickHouse error, stopping task"` with `MissingTargetColumnException`
  in the cause chain, `classify` is `FATAL`, and no offset is acknowledged.
- `MissingTargetColumnEngineTest.writerCarriesTheAbsentColumnAsTheCauseOfTheBatchFailure()`
  — the same condition through `ClickHouseBatchWriter.persistRecords`:
  `BatchPersistenceException` with `MissingTargetColumnException` as its cause
  and `classify == FATAL` through the wrapper.
- `MissingTargetColumnEngineTest.refusedCatalogProbeStaysRetriable()` /
  `MissingTargetColumnEngineTest.timedOutCatalogProbeStaysRetriable()`
  — §3.1 last row: a `default_kind` probe refused with Code 202, or failing on
  a `SocketTimeoutException`, raises `StaleSchemaCacheException` (NEVER
  `MissingTargetColumnException`), `classify` is not `FATAL`, `run()` returns
  instead of stopping the worker, and the socket failure survives as a cause.
- `MissingTargetColumnEngineTest.timedOutSchemaEvolutionStaysRetriable()`
  — §3.3 item 1, third bullet: the automatic `ADD COLUMN` fails with Code 159;
  `StaleSchemaCacheException` (retriable) with the timed-out `ALTER` in its
  cause chain, not `MissingTargetColumnException`.
- `MissingTargetColumnEngineTest.deniedSchemaEvolutionIsTerminal()`
  — §3.3 item 1, fourth bullet: the `ADD COLUMN` fails with Code 497;
  `MissingTargetColumnException` (`FATAL`) with the server's refusal preserved
  as its cause.
- `MissingTargetColumnEngineTest.emptyReReadAfterSchemaEvolutionStaysRetriable()`
  — §3.3 item 1, second bullet: the listing after the `ALTER` is empty, so
  the read did not answer; `StaleSchemaCacheException`, not a missing column.
- `MissingTargetColumnEngineTest.timedOutMaterializedConversionStaysRetriable()`
  — §3.3 item 4: enforcement's own kind re-read times out; the batch is
  retried (`StaleSchemaCacheException`), not reported as an unconvertible column.
- `MissingTargetColumnEngineTest.deniedMaterializedConversionIsTerminal()` /
  `MissingTargetColumnEngineTest.ineffectiveMaterializedConversionIsTerminal()`
  — §3.3 item 3: a `MODIFY COLUMN` denied with Code 497, and one accepted but
  leaving `default_kind` unchanged, both raise `MissingTargetColumnException`
  (`FATAL`), the first preserving the server refusal as its cause.

---

## 6. Failure Modes & Recovery
Every non-ALIAS miss fails the batch rather than dropping the value. A
DETERMINISTIC miss (a positively absent column, or a remediation ClickHouse
refused) is terminal: `MissingTargetColumnException` is registered in
`ClickHouseErrorClassifier.TERMINAL_EXCEPTION_TYPES`, so the worker rethrows
`"Fatal ClickHouse error, stopping task"` and the engine stops once with the
column and the remedy named, instead of retrying a condition that cannot
change. An INCONCLUSIVE read (a catalog probe that threw, or a non-fatal
`ALTER` failure) stays retriable: `StaleSchemaCacheException` is retried with
backoff (spec 10.02) and the fix is picked up without a restart.

- **FM-08.04-1 The source adds a column that ClickHouse lacks, schema evolution off**
  - **Trigger**: a source `ADD COLUMN` whose replicated DDL did not reach ClickHouse (unrecognised by the parser, a schema reload under `sql_log_bin=0`, spec 08.01 FM-08.01-6), or a table created by hand without the column; `schema.evolution=false` (the default).
  - **Behaviour**: `refreshIfRecordHasUnknownColumn` re-reads, reads `default_kind` with `getColumnDefaultKindOrThrow`, and gets no `system.columns` row: the catalog positively answered that the column is absent, so it throws `MissingTargetColumnException`. That type is terminal, so the classifier returns FATAL (no code is needed) and the worker stops once instead of retrying. Nothing is proven absent in the cache, so a retry against a fixed table re-probes.
  - **Detection**: ERROR `FATAL ClickHouse error (Code: -1) -- this batch will never succeed. Stopping this worker; ...` carrying `Column '<c>' is carried by the source record but does not exist in ClickHouse table <db>.<t> (default_kind not found). ... Set schema.evolution=true to let the connector add it, or add the column to the ClickHouse table. Failing the batch instead.`, then ERROR `Sink worker ... is dead: ...` when the capture loop checks the futures, then ERROR `Engine stopped with a FATAL (deterministic) failure; not retrying: ...` and exit code 3. `clickhouse_sink_topics_error_records_total` does not move (the batch fails before any INSERT).
  - **Blast radius**: every table hashed to the worker stops with it; nothing is committed past the failing batch. No loss: the records replay from the last committed offset once the column exists.
  - **Recovery**: `ALTER TABLE <db>.<t> ADD COLUMN <c> <type>` in ClickHouse with the type the DDL path would declare (`sink-connector-client ddl_translate` on the source DDL), or set `schema.evolution=true` and restart. The next attempt binds the column in the same batch.
  - **RTO**: one engine restart + redelivery after the column exists; unmeasured.
  - **Test**: `GroupInsertQueryWithBatchRecordsTest.missingPlainColumnFailsBatch()`, `SchemaCacheFailureModesTest.missingColumnFailsTheBatchAfterOneProbe()` (heals when the column is added), `ClickHouseErrorClassifierFailureModesTest.missingTargetColumnIsFatal()`, `ClickHouseErrorClassifierFailureModesTest.missingTargetColumnWrappedInBatchFailureIsFatal()`, `MissingTargetColumnEngineTest.runnableStopsTheWorkerWhenTheCatalogReportsTheColumnAbsent()`, `MissingTargetColumnEngineTest.writerCarriesTheAbsentColumnAsTheCauseOfTheBatchFailure()`.

- **FM-08.04-2 Schema evolution on, but the ADD COLUMN does not take effect**
  - **Trigger**: `schema.evolution=true` and the connector's `ALTER TABLE ... ADD COLUMN` is denied (497), rejected, or exhausts its retries.
  - **Behaviour**: `ClickHouseAlterTable.alterTable` no longer swallows the failure. It submits the statement through `DBMetadata.executeSystemQueryOrThrow`, so a retry-exhausted `ALTER` THROWS instead of returning normally, and its `Exception` reaches `refreshIfRecordHasUnknownColumn` as `alterFailure`. That method then splits the outcome by `ClickHouseErrorClassifier`: a `FATAL` class code (497 ACCESS_DENIED, 62 SYNTAX_ERROR, 60 UNKNOWN_TABLE, ...) with the column still absent throws `MissingTargetColumnException` (terminal, `alterFailure` preserved as the cause); a non-fatal one (159 TIMEOUT_EXCEEDED, a busy server, a dropped connection) throws `StaleSchemaCacheException` (retriable) so the next attempt may succeed. A re-read that returns no columns at all is inconclusive and also stays retriable.
  - **Detection**: ERROR `**** ALTER TABLE EXCEPTION` and ERROR `ALTER TABLE ... ADD COLUMN for '{}' on {} failed`; then, for a deterministic refusal, the FM-08.04-1 FATAL lines with `The automatic ALTER TABLE ... ADD COLUMN did not produce a writable column; add it to the ClickHouse table.` and the server's refusal as the cause. For a transient one, WARN `Retriable ClickHouse error (Code: 159, Category: RETRIABLE) -- the same batch will be retried in {} ms ...`.
  - **Blast radius**: as FM-08.04-1 when deterministic; a single retried batch when transient.
  - **Recovery**: grant `ALTER` on the table to the connector user, or add the column by hand; then restart (deterministic) or let the next retry proceed (transient).
  - **RTO**: one engine restart + redelivery after the grant or the column; unmeasured.
  - **Test**: `GroupInsertQueryWithBatchRecordsTest.missingPlainColumnIsAddedWhenSchemaEvolutionEnabled()` covers the success path; `MissingTargetColumnEngineTest.deniedSchemaEvolutionIsTerminal()` the denied one; `MissingTargetColumnEngineTest.timedOutSchemaEvolutionStaysRetriable()` the transient one; `MissingTargetColumnEngineTest.emptyReReadAfterSchemaEvolutionStaysRetriable()` the inconclusive re-read.

- **FM-08.04-3 A MATERIALIZED column cannot be converted**
  - **Trigger**: a ClickHouse column the source also supplies is MATERIALIZED, and `MODIFY COLUMN ... DEFAULT <expr>` fails: no ALTER privilege, a type or expression that cannot be read, a key column ClickHouse refuses to modify, or a conversion that reads back unchanged.
  - **Behaviour**: a DETERMINISTIC refusal -- the declared type or the expression is positively absent (0 rows or blank), the `ALTER` fails with a `FATAL` class code, the column reads back as something other than `DEFAULT`, or a non-empty re-read still lacks it -- makes `enforceSourceColumnIsWritable` throw `MissingTargetColumnException` naming the remediation, terminal as in FM-08.04-1, with the server's refusal as the cause when there is one. An INCONCLUSIVE outcome -- a catalog probe that threw, or a non-fatal `ALTER` failure -- propagates the `SQLException` and becomes a retriable `StaleSchemaCacheException`, so a busy catalog does not stop a healthy connector. A successful conversion fixes the write path forward only: rows written while the column was MATERIALIZED keep ClickHouse's computed values.
  - **Detection**: WARN `SOURCE VALUE SHADOWED: {} defines column '{}' as MATERIALIZED, ...`, WARN `Could not make {}.{}.{} writable; ...` or `Conversion did not take effect on {}.{}.{}: ...`, then the FM-08.04-1 FATAL lines. When transient, WARN `Retriable ClickHouse error (Code: <c>, Category: RETRIABLE) -- the same batch will be retried in {} ms ...`. After a successful conversion, WARN `ENFORCED: '{}' on {} now stores the source value. Rows written BEFORE this point still hold ClickHouse's computed values -- backfill the affected range ...`.
  - **Blast radius**: stop as FM-08.04-1 when deterministic, one retried batch when transient; after conversion, historical rows keep computed values until backfilled.
  - **Recovery**: grant ALTER, or redefine the column as `DEFAULT` over the same expression by hand, then restart; backfill the historical range with `ch-mysql-resync` (spec 11.04).
  - **RTO**: one engine restart + redelivery after the redefinition for new rows; the backfill is proportional to the table; unmeasured.
  - **Test**: `GroupInsertQueryWithBatchRecordsTest.materializedColumnWhoseConversionFailsFailsBatch()`, `GroupInsertQueryWithBatchRecordsTest.materializedColumnStillMissingAfterConversionFailsBatch()`, `GroupInsertQueryWithBatchRecordsTest.materializedColumnConvertedIsBoundInSameBatch()`, `MissingTargetColumnEngineTest.deniedMaterializedConversionIsTerminal()`, `MissingTargetColumnEngineTest.ineffectiveMaterializedConversionIsTerminal()`, `MissingTargetColumnEngineTest.timedOutMaterializedConversionStaysRetriable()`.

- **FM-08.04-4 Several workers convert the same column at once**
  - **Trigger**: a `MATERIALIZED` column the source supplies, and batches of its table arriving on several workers together (the normal case right after the column first appears in the stream).
  - **Behaviour**: since §3.4 one worker issues the `ALTER` under the table's enforcement lock; the others find the column already writable, re-read the map and write their batches in the same attempt. Before §3.4 every racing worker issued its own `ALTER`, and a worker whose reads straddled another's `ALTER` failed its batch with `MissingTargetColumnException` ("does not exist ... default_kind 'DEFAULT'", or the failed-conversion message); the retry succeeded.
  - **Detection**: INFO `Enforcing source conformance on <db>.<t>: ALTER TABLE ...` once per table, then INFO `Column '<c>' on <db>.<t> is already writable (default_kind 'DEFAULT'); it was converted concurrently, so no ALTER is issued here.` or `... is writable (default_kind '<k>') but was missing from the column map read just before; the table changed concurrently. Using the re-read column map.` from the other workers. If the re-read still lacks the column, the FM-08.04-1 / FM-08.04-3 lines.
  - **Blast radius**: none when the re-read succeeds; otherwise as FM-08.04-1. The racing workers wait on the lock for at most one `ALTER` of that table.
  - **Recovery**: none needed.
  - **RTO**: 0 (same attempt); the lock wait is one metadata-only `ALTER`.
  - **Test**: `StaleCacheBindingMapTest.conversionLandingBetweenMapReadAndKindReadIsReReadAndBound()`, `StaleCacheBindingMapTest.enforcementFindingTheColumnAlreadyConvertedReReadsAndBinds()`, `StaleCacheBindingMapTest.concurrentWorkersIssueOneConversionAndAllSucceed()`.

Summary: 4 failure modes, 1 DEFECT, 1 GAP.
