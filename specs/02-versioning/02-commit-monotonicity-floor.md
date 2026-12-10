# Spec 02.02: Commit Monotonicity Floor & Late-Commit Inversion Prevention

## 1. Executive Summary & Purpose
Specifies the high-water floor (`sequenceMaxSourceTs`) that gives events committing later in the MySQL binary log a timestamp component no lower than earlier commits, even when MySQL statement timestamps are non-monotonic: within one connector run by clamping, and **across a restart** by seeding the floor from a durable high-water mark of the versions already handed to the writers. It also states which records may touch the sequence state (rows and DDL — never heartbeats or transaction metadata) and the boundaries of the guarantee as implemented on 2.11.0.

---

## 2. Codebase Mapping on 2.11.0
- **Primary Source**: `sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/cdc/VersionSequencer.java` — package-private, extracted from `DebeziumChangeEventCapture`; `seedVersionFloorFromDurableMark` and `handleChangeEventBatch` stay on `DebeziumChangeEventCapture` and call into `VersionSequencer`.
- **Methods**:
  - `static synchronized long nextSequenceNumber(long recordTs, SourcePosition position)` — the assignment (§3); delegates to `nextVersionAssignment`, which also returns the clamped `effectiveTs` for the GTID path (spec 02.01 §3.1).
  - `static synchronized long seedVersionFloor(long highWaterVersion)` — restart seeding from a high-water version (§3.5); raises `sequenceMaxSourceTs` to `Math.floorDiv(highWaterVersion, 1_000_000L) + 1`, never lowers it, ignores `<= 0`, returns the floor in force.
  - `DebeziumChangeEventCapture.seedVersionFloorFromDurableMark(Properties, ClickHouseSinkConnectorConfig)` — engine-start seeding (§3.5 (2)): `VersionHighWaterMark.seedFloor()` then `VersionSequencer.raiseVersionFloor(seed.floorMs)`. Exactly two statements, both on the mark table; no target table is read (Invariant I14, spec 10.06).
  - `handleChangeEventBatch` — decides which records enter the sequence (§3.2): DDL and row records do, control records (`isControlRecord`) do not.
- **Durable high-water mark**: `sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/cdc/VersionHighWaterMark.java` — table `replica_version_high_water` in the offset database (spec 09.03 §3.4), written ahead of handoff (§3.5), read at engine start by `seedFloor()`; a start without a mark is seeded from the connector clock plus `CLOCK_SEED_HEADROOM_MS` (5 000 ms) — never from a scan of the targets (Invariant I14, spec 10.06).
- **Fields** (all `public static`, process-wide; the floor is re-established from the durable mark at engine start, the other three start empty):
  - `public static long sequenceMaxSourceTs = 0L`
  - `public static SourcePosition sequenceHighWaterPosition = null`
  - `public static long sequenceAnchorTs = 0L`
  - `public static long sequenceNumber = SEQUENCE_START`

---

## 3. The Algorithm as Implemented

```
nextSequenceNumber(recordTs, position):
  if sequenceAnchorTs == 0:                       # first call after start/resume
      sequenceAnchorTs = recordTs
      sequenceNumber   = SEQUENCE_START_INITIAL   # 500m seed (spec 02.04)
  effectiveTs = recordTs
  restOfMarkedEvent = position != null and sequenceHighWaterPosition != null
                      and position.sameLogPosition(sequenceHighWaterPosition)   # same file + pos, ANY row (§3.1.2, spec 01.02 §3.3)
  incompatibleCoordinates = position != null and sequenceHighWaterPosition != null
                            and position.sameLog(sequenceHighWaterPosition)
                            and not position.sameCoordinateKind(sequenceHighWaterPosition)
  if incompatibleCoordinates: warn and retain mark, using raw source time
  if position != null and not incompatibleCoordinates and not restOfMarkedEvent
     and (sequenceHighWaterPosition == null
          or not position.sameLog(sequenceHighWaterPosition)   # log basename changed (spec 01.02 §3.1.1)
          or position > sequenceHighWaterPosition):
      sequenceHighWaterPosition = position        # first delivery
      if effectiveTs < sequenceMaxSourceTs:
          effectiveTs = sequenceMaxSourceTs       # clamp up to the floor
      sequenceHighWaterEffectiveTs = effectiveTs  # what the event's first row got (§3.1.2)
  elif restOfMarkedEvent:                         # the rest of that event (§3.1.2)
      if effectiveTs < sequenceHighWaterEffectiveTs:
          effectiveTs = sequenceHighWaterEffectiveTs
  if effectiveTs > sequenceMaxSourceTs:
      sequenceMaxSourceTs = effectiveTs           # raised by every record that enters
  diff = (int)((effectiveTs - sequenceAnchorTs) / 1000)
  if diff > 1:                                    # >= 2000 ms past the anchor (spec 02.03)
      sequenceNumber   = SEQUENCE_START
      sequenceAnchorTs = effectiveTs
  else:
      sequenceNumber += 1
  return effectiveTs * 1_000_000 + sequenceNumber
```

The formula, the seeds and the multiplier are the 2.8.0 contract and are unchanged (§5). What this specification governs is what feeds the formula: which records enter it (§3.2) and where the floor starts after a restart (§3.5).

### 3.1 Who is clamped
Only a **first delivery** — a record with a position strictly above `sequenceHighWaterPosition`, or whose position belongs to a differently named binary log than the mark (`!position.sameLog(mark)`: the log basename changed, spec 01.02 §3.1.1, so the two positions are not comparable and the mark is reset to the new log) — has its timestamp clamped up to the floor. A record at or below the mark (redelivery) or a row without a position (a source without log coordinates) keeps `effectiveTs = recordTs`. After a restart the mark is empty, so the first positioned record of the run — and, in log order, every record after it — is a first delivery and is clamped (spec 02.04 §3.2).

#### 3.1.1 A log that restarted lower under the same basename
A positioned record in a **lower-numbered file of the same log** as the mark (`SourcePosition.inEarlierFileOfSameLog`: same basename, both names numerically suffixed, lower file sequence — `mysql-bin.000020` against `mysql-bin.000500`) is also a first delivery, and the mark moves to it (WARN `Binary log restarted lower: high-water position ... is replaced by ... from an earlier-numbered file of the same log (failover or RESET MASTER); ...`). Inside one engine run Debezium reads the log forward, so a lower file number means the log itself restarted lower: a GTID-mode failover where the binlog client reconnects to a new primary whose log is also called `mysql-bin` but numbered lower, or `RESET MASTER`. Every engine start clears the mark before replay (§3.5 rule 3), so an offset rewind never reaches this rule. Before it, the new primary's events compared below the mark, were taken for redeliveries and kept their raw statement time until the new log passed the old mark (FM-02.02-6). A position earlier in the **same** file is still a redelivery (`CrossDomainVersionTest.eventsAfterALogRestartAreFirstDeliveries`); a log that restarts lower **within the same file number** (a failover to a new primary at the same file number, or `RESET MASTER` with no rotation since) is indistinguishable from an in-run redelivery and stays the residual of FM-02.02-6. Lean: `Replication.VersionFloor.Domains.lower_file_is_first`, `same_file_earlier_is_redelivery`.

#### 3.1.2 The rest of the marked event: same file and position as the mark, any row index
Debezium stamps every row of a binlog event with the event's position
(`source.pos`), and the row index (`source.row`) restarts at 0 in every rows
event. The rows that follow the first row of the event that set the high-water
mark are therefore neither above the mark nor a redelivery: they are **the rest
of the same event**, recognised by `SourcePosition.sameLogPosition` — same log,
same file, same byte position, whatever the row index (spec 01.02 §3.3) — and
that test is made BEFORE the above/below comparison. They are floored at the
effective timestamp the event's first row received
(`sequenceHighWaterEffectiveTs`; the floor itself may already be higher, but the
event's own clamp is what keeps its rows together), and the mark stays at the
row that set it.

Why "any row index" is essential: under `binlog_transaction_compression` a
whole transaction is ONE `Transaction_payload_event`, and every row of every
statement inside it is delivered at that event's position (spec 01.08 §3.2). The
second statement's rows arrive at `(F, P, 0)` when the mark is `(F, P, a)` from
the first statement's last row — **below** the mark by `compareTo`. A comparison
that included the row index classified them as redeliveries and left them at
their raw statement time while the first statement's rows had been floored, so
a transaction that inserted, updated and deleted one key versioned its INSERT
**above** its UPDATE and DELETE and the deleted row stayed live on the replica
(found end-to-end on the fixed build's harness, spec 01.08 §5: a kill -9 with
the transaction written before the restart, under the seeded floor of §3.5).
One large multi-row statement is by itself several rows events with restarting
row indexes, so a bulk `INSERT … VALUES` followed by an `UPDATE` in the same
transaction is enough to trigger it. Before that, with single-row statements,
the rows compared **equal** to the mark and the rule already held.

A redelivery of the same event — engine retry without a restart — lands on the
same mark and takes the same clamp, so the assignment stays redelivery-stable
(spec 02.04 §3.3); a redelivery from an earlier event keeps the un-floored
assignment whatever its row index; after a restart the mark is empty and every
row is a first delivery under the seeded floor (§3.5). Formal:
`Replication.VersionFloor` models positions as the event's position (no row
index) and the same-event continuation as written
(`Replication.VersionFloor.same_event_rows_share_floor`); the executed scenario
`Replication.VersionFloor.compressed_transaction_example` versions an INSERT,
UPDATE and DELETE at one position strictly increasing after a newer commit, and
`Replication.VersionFloor.compressed_transaction_inverts_without_same_event_rule`
shows the inversion of the pre-rule classification. Pinned by
`CommitOrderVersionClampTest.rowsOfOneTransactionShareTheFirstRowsFloor()`,
`CommitOrderVersionClampTest.laterStatementsOfACompressedTransactionShareTheFirstStatementsFloor()`
and `CommitOrderVersionClampTest.chunksOfOneLargeStatementShareTheFloor()`.

#### 3.1.3 Restart-cursor event identity

When binlog restart offsets are available, the position compared above is
`(offset.file, offset.pos, offset.event, offset.row)`, not the wrapping
`source.pos` (spec 01.02 §3.4). `sameLogPosition` requires equal event ordinals
as well as file and anchor, so an earlier event in the same transaction is
replay after a later event has advanced the mark. Rows inside one event still
share its effective-time floor; every delivery still increments the counter,
including compressed-payload statements whose offset row resets. No version
is cached or reused by cursor equality. Cross-transaction order follows the
next BEGIN anchor when that anchor has not itself wrapped. A process restart
reconstructs the same cursor from the persisted raw Debezium offset, clears
the in-memory mark and seeds the existing durable version floor (§3.5); no
wrap counter or new persisted representation is introduced.

### 3.2 Who enters the sequence, and who raises the floor
`handleChangeEventBatch` calls `nextSequenceNumber` for **row records and DDL records only**. A **control record** — a heartbeat or a transaction-metadata record, recognised by `isControlRecord` (spec 01.06 §3.1) — produces no ClickHouse row, needs no `_version`, and is **not** run through the sequence: it leaves `sequenceMaxSourceTs`, `sequenceHighWaterPosition`, `sequenceAnchorTs` and `sequenceNumber` exactly as they were.

The reason is the timestamp such records carry. A heartbeat's only timestamp is the envelope `ts_ms` — the **connector's wall clock**, not a source commit time. Before this rule every heartbeat went through `nextSequenceNumber(envelopeTs, null)` and raised the floor to the connector clock: on a source lagging by $L$ seconds every following row was clamped $L$ seconds into the future of the source clock. Within one run that was harmless; across a restart it was the largest part of the inversion window (§3.5), and it also made the emitted versions depend on the connector host's clock (spec 01.04 §3.2, clock skew).

Among the records that do enter the sequence, **every** one raises `sequenceMaxSourceTs` when its `effectiveTs` exceeds it — first delivery, redelivery or positionless row. A record that moves the anchor and resets the counter must move the floor with it, otherwise the next late first delivery would again be versioned in its own older second. A redelivery cannot lower the floor; a redelivery whose timestamp exceeds the floor raises it.

### 3.3 What holds within one run
Let $E_1$ precede $E_2$ in the binlog and both be first deliveries in the same process lifetime. When $E_1$ is versioned the floor becomes $T_1 \ge \text{ts}(E_1)$; $E_2$ gets $T_2 = \max(\text{ts}(E_2), \text{floor}) \ge T_1$. If $T_2 = T_1$ the counter has only incremented, so $V(E_2) > V(E_1)$. If a reset happens between them ($T_2 \ge \text{anchor} + 2000$, and the anchor is never above $T_1$) then $T_2 \ge T_1 + 1$ and $V(E_2) - V(E_1) \ge 1{,}000{,}000 + 1{,}000{,}000{,}000 - c_1$, where $c_1$ is $E_1$'s counter. This is positive as long as fewer than $1{,}000{,}000$ records were versioned in $E_1$'s counter window (counters start at $10^9$, or $5 \cdot 10^8$ after a start, and grow by one per record); a window of two source seconds holding a million rows is beyond the connector's throughput, but the bound is stated because it is the only condition. First deliveries therefore receive strictly increasing versions within one run.

### 3.4 What does not hold within one run
- **On the GTID path before 2.11.0**: `ClickHouseStruct.calculateVersion` preferred the raw `source.ts_ms`; the floor did not apply there. 2.11.0 feeds the clamped `effectiveTs` into the GTID version instead (spec 02.01 §3.1), so the floor governs both paths.
- **In-run redeliveries** (engine retry without a restart) are deliberately not clamped (§3.1); they carry the same data as the stored copy they lose to (spec 02.04 §3.3).

### 3.5 Across a restart: the floor is seeded from a durable high-water mark
The four statics are process-local, so without help a restart put the floor back at `0`: the first rows of the new run were versioned in their own source second, which on a lagging source lies **below** the second the previous run had been clamped to. Rows the previous run wrote for the same keys then kept winning under `FINAL` until a later update arrived — silent, with matching row counts. The window was not the ~1 ms of spec 02.01 §4's arithmetic example but **the replication lag plus the seed carry** (about 0.5 s): with a 30 s lag and the floor pinned by heartbeats at the connector clock $W$, the last pre-restart row carried $W \cdot 10^6 + 10^9 + k$ while the first post-restart row carried $(W - 25000) \cdot 10^6 + 5 \cdot 10^8 + 1$.

2.11.0 closes the window with two rules:

1. **Write-ahead high-water mark.** `VersionHighWaterMark.cover(v)` is called on the dispatch thread for every version the sequence assigns to a row, **before** that row is handed to the writers. It keeps a persisted **horizon** $H$ — a version such that every version ever handed off is $\le H$ — in the table `replica_version_high_water` next to the offset table (spec 09.03 §3.4). When an assigned version exceeds the horizon, the horizon is moved to `v + 5_000 * 1_000_000` (five source seconds ahead) and written synchronously before the row proceeds; while versions stay below the horizon nothing is written, so the table receives at most one row per ~5 s of source time under load and none on an idle source. A write that fails is retried, and if it cannot be made durable the batch fails loudly and the engine stops (I9): no row is ever handed off with a version above the durable horizon. The mark is written **ahead of handoff, not on acknowledgement**, because a unit that a worker has already written can still be parked behind an older unacknowledged sequence (spec 09.01) — its rows are in ClickHouse before any acknowledgement exists, so an acknowledgement-time mark would not cover them.
2. **Seeding at engine start.** `setupDebeziumEventCapture` reads the mark ($V_{max}$) and calls `seedVersionFloor(V_max)`, which sets `sequenceMaxSourceTs = floorDiv(V_max, 10^6) + 1` (never lowering it). Because $V_{max} < (\lfloor V_{max}/10^6 \rfloor + 1) \cdot 10^6$ and every first delivery is versioned at least `floor * 1_000_000 + 1`, **every first delivery of the new run ranks strictly above every version the previous run assigned** — whatever the lag, the seeds, or the clock skew between MySQL and the connector host (spec 01.04 §3.2). The anchor and counter are left to their start-of-run rules (spec 02.04 §3.1); they are not needed for the bound.
   When no mark exists yet — the first start after an upgrade from 2.8.0 / 2.9.1 / 2.10.x, or a ClickHouse replica that never saw this connector's writes — the seed is the **connector clock plus `CLOCK_SEED_HEADROOM_MS` (5 000 ms)**: `sequenceMaxSourceTs = now + 5000`. Every version a previous run assigned decodes to an instant of the past: the timestamp field of `ts * 10^6 + counter` is a source statement time, an envelope (processing) time or a heartbeat-pinned connector clock — each a wall-clock instant at or before the restart — plus at most one second of counter carry (spec 02.01 §3.3); the snowflake domain likewise carries a past millisecond in its timestamp field. A floor five seconds past the present is therefore at or above all of them (`Replication.VersionFloor.below_clock_seed`, `clock_restart_boundary`), and the same theorem as for the mark applies. This is the one seed whose guarantee has a precondition: the connector host's clock must not be more than the head-room behind the clock that stamped the previous run's versions (the source host's, or the previous connector host's). NTP keeps that skew at milliseconds; a host that is seconds behind would let a pre-restart row stamped within the skew window keep winning under `FINAL` for the same key, so the seed is logged at WARN with the floor it chose and the operator can compare it with the source clock. The head-room is not a substitute for a mark: the mark is written from the first handoff on, so this precondition applies to one start per deployment. A too-high floor only delays the source clock catching up (the first rows are clamped to it), a too-low one is the defect, so the higher choice is the safe side. The seed is logged at WARN because it is the one start whose floor did not come from the mark.
   **The seed never reads a target table** (Invariant I14, spec 10.06). The previous design read `max(_version)` over every `ReplacingMergeTree` table with a `_version` column in the target databases, decoding each value in both version domains. On a production replica that was a full-column scan of every replicated table — tables of 30 billion rows took over 40 s each, past the JDBC read timeout, and the server finished them anyway — issued on the event thread ahead of the first delivery and **re-issued by every engine retry** (rule 3), so a single poison binlog event turned the seed into a permanent load of thousands of scans per hour on the ClickHouse side while replication stood still. A replication engine's bookkeeping must be bounded by the bookkeeping, never by the size of the data it replicates; MySQL replication seeds nothing from a scan of the replica's tables, and neither does this connector.
   **A mark ahead of the clock is still the seed.** `VersionHighWaterMark.seedFloor` seeds `floorDiv(V_max, 10^6) + 1` whenever that slot is at or after `PLAUSIBLE_FLOOR_MIN_MS` (2015-01-01) and no more than `MAX_FUTURE_MARK_MS` (365 days) past the connector clock. A slot more than `PLAUSIBLE_FUTURE_MS` (24 h) ahead is the trace of a clock step — the source host's clock ran ahead while rows were versioned, or the connector host's clock was ahead at a clock-seeded start — and every row the previous run wrote lies at or below the mark, so seeding below it would leave them winning under `FINAL` (FM-02.02-4). It is logged at ERROR (`... decodes to floor <ms> ms, <d> ms ahead of the connector clock (a clock step ...). Seeding the floor from it anyway ...`) and seeded: the first rows are clamped to it until the source clock passes it, the safe side. Only a slot beyond 365 days is not taken for a timestamp: it is either a snowflake-domain mark (§3.5.1) or garbage (the UInt64-max sentinel decodes to the year 2262), which falls back to the clock as before.
3. **A re-setup in the same JVM** (the engine's completion-callback retry) establishes the seed again, then `beginEngineRun` atomically raises the floor and clears `sequenceHighWaterPosition` plus `sequenceHighWaterEffectiveTs`. The counter, anchor and assigned-version maximum are retained. Keeping the old position gate would classify an ordered replay suffix as isolated redelivery and bypass the new floor. Missing offset-table configuration or a failed seed read refuses startup; the missing-row clock fallback is unchanged.

**The retry delay is taken outside the lock.** `VersionHighWaterMark` guards the horizon with a `ReentrantLock`, not `synchronized`, precisely so that `cover` does not hold it across its persistence attempt or the `DEFAULT_WRITE_RETRY_MS` delay between attempts. `cover` runs on the dispatch thread: holding the same monitor across a sleep blocked `load()` and `seedFloor()` — and so a re-setup after an engine retry — for the whole retry budget, turning one unreachable offset database into a start-up stall on top of the stop the batch was already going to cause. The monitor is taken for the check-and-commit of the horizon only (`if (horizon >= next) return;` before an attempt, and the compare-and-publish after a successful write), and a concurrent `cover` that finds the horizon already at or above its target returns without writing, so two dispatch threads never lower it.

**The mark table's database is resolved, never guessed.** The database is the qualifier of `offset.storage.jdbc.table.name` (`db.replica_source_info` → `db`). For an UNQUALIFIED name it is the connection's `currentDatabase()`, read once and cached: that is the database Debezium's own JDBC offset store interpolates an unqualified table name into, so the mark lands where the offset table actually is. It was previously defaulted to `system`, which made `CREATE TABLE` fail on a read-only database and refused the start with a message naming neither the property nor the required form; a current database that is empty or `system` now raises the same refusal as an unusable name, and its message names `offset.storage.jdbc.table.name` and the `database.table` form (`VersionHighWaterMarkTest.unqualifiedOffsetTableResolvesAgainstTheConnection()`, `.unresolvableUnqualifiedOffsetTableIsLoud()`). The SQL is the analogue of `OffsetExtraInfo.splitTableName`, which resolves the offset table the same way.

### 3.5.1 A mark in the snowflake domain
Once the sequence has carried a row without a GTID above a GTID version (spec 02.01 §3.1.2), the sequence values it hands to `cover` — and so the horizon — lie in the snowflake domain (~2·10^18). Decoded as a sequence value such a mark lies years ahead (about seven years in 2026; the gap grows by about three years per year). Seeding that as a millisecond floor would be monotone but self-amplifying: GTID rows would take a timestamp field years ahead, the next carry would sit above those, and a few restarts would overflow the 41-bit timestamp field of the snowflake. `seedFloor` therefore recognises it: when the sequence decoding is more than `MAX_FUTURE_MARK_MS` ahead and the snowflake decoding `SnowFlakeId.floorAbove(V_max) = floorDiv(V_max, 2^22) + epoch + 1` is a plausible timestamp, it

- seeds the millisecond floor from the snowflake decoding: every GTID version the mark covers has its timestamp below it (`Replication.VersionFloor.Domains.below_snowflake_floor`) and every GTID version at the floor exceeds the mark (`above_snowflake_floor`);
- calls `VersionSequencer.raiseSeededVersionFloor(V_max)`: every first delivery of the run, with or without a GTID, is versioned above the mark (spec 02.01 §3.1.2), and the run keeps its sequence values at or above its GTID versions, so the next mark again covers both domains;
- logs WARN `The persisted high-water version ... lies in the snowflake (GTID) version domain; seeding the floor to ... ms from its snowflake timestamp and versioning every first delivery above ...`.

The seeded version floor survives the counter initialization of the process's first record and is only ever raised. A mark that fits neither decoding (the sentinel) still falls back to the clock (`VersionHighWaterMarkTest.implausiblePersistedMarkFallsBackToTheClock`).

**Bound.** The classification relies on the two decodings being far apart: a sequence-domain mark from a forward clock step of more than 365 days, or a snowflake-domain mark whose rows without a GTID kept carrying for years after the last GTID row (the carry then stops advancing in snowflake time while the clock does), is misread. Both are outside any supported operation and are logged at start.

What seeding does to the domain: nothing. The emitted value is still `effectiveTs * 1_000_000 + counter` with the 2.8.0 seeds; only the floor's starting value differs, exactly as §5's constraint allows. The first rows after a restart are clamped to $\lfloor V_{max}/10^6 \rfloor + 1$ — about one second above the last pre-restart source second, plus up to five seconds when the horizon was recently moved — and track the source clock again as soon as it passes the floor. After a clock seed the clamp is to the connector clock plus five seconds: on a source lagging by $L$ seconds at that start, $L$ seconds' worth of rows are versioned in that one slot, ordered by the counter — which never resets while the clamp holds, because `diff` is measured on `effectiveTs` (§3) — so within-run monotonicity (§3.3) is unaffected, and the mark written from the first handoff on makes every later start a mark seed again.

---

## 4. Invariants Preserved
- **Invariant I2 (Deterministic Version Monotonicity)**: binlog commit order dominates statement timestamps for first deliveries within one run (§3.3) and across a restart (§3.5) on the sequence-number path, and — through the clamped `effectiveTs` — on the GTID path (spec 02.01 §3.1).
- **Invariant I11 (Drop-in Upgrade Safety)**: the seed establishes the "continues ABOVE the last version the old version wrote" clause across an upgrade restart (spec 02.06 §3.1, §6.1).
- **Invariant I9 (Loud Failure)**: a horizon that cannot be made durable stops the engine instead of handing off rows the next start could not order.

---

## 5. Inherited behaviour (2.8.0 formula, preserved for upgrade/downgrade compatibility)

> **Compatibility constraint (governing rule).** The emitted `_version` domain — `ts_ms × 1_000_000 + counter` with the 2.8.0 seeds — is the contract shared with 2.8.0, 2.9.1 and 2.10.x. It MUST NOT change: a version written by any of those releases must rank consistently against one written by 2.11.0 in BOTH directions (upgrade and downgrade). The restart carry described here is therefore inherited 2.8.0 behaviour that is preserved deliberately; any improvement is confined to WHERE the restart floor starts (a persisted last-emitted version — or, on a start that has none, the connector clock; never a scan of the targets, Invariant I14 / spec 10.06) and must ship with an explicit upgrade/downgrade matrix against 2.8.0, 2.9.1 and 2.10.x.

The carry itself is unchanged: the ten-digit seeds still add ~1000 ms (`SEQUENCE_START`) or ~500 ms (`SEQUENCE_START_INITIAL`) to the timestamp field (spec 02.01 §3.3), and `SequenceSeedOverflowTest` still pins that arithmetic. What §3.5 changes is that the carry can no longer produce a cross-restart inversion, because the new run starts above the old run's highest version rather than at its own raw source second. The upgrade/downgrade matrix is in spec 02.06 §6.1.

### 5.1 Lean status
`Replication.VersionFloor` models the four statics and the algorithm of §3 as written, and proves: `version_ge_floor` (a first delivery is versioned at least `floor * 1_000_000 + 1`), `floor_mono` (the floor never decreases), `seed_floor_gt` (`v < (v / 1_000_000 + 1) * 1_000_000`), `restart_boundary` (every first delivery of a run seeded from a high-water mark at or above all previous versions exceeds every one of them), `dispatch_control_preserves_state` (a control record leaves the state unchanged) with the pre-fix `old_dispatch_control_moves_floor` counterexample, and the executable scenario `seeded_restart_example` / `unseeded_restart_inverts`. For the clock seed of §3.5 (2): `clockSeed` models `seedFloor()` without a mark, `below_clock_seed` (a version `ts * M + c` with `ts ≤ clock` and `c < headroom * M` lies below the seeded slot), `clock_restart_boundary` (every first delivery of a clock-seeded run exceeds every such pre-restart version) and the executable `clock_seed_example` (a row still five hours behind the clock out-ranks the pre-restart row). `Replication.VersionFloor.Domains` adds the cross-domain rules (spec 02.01 §3.1.2) and the snowflake-domain seed of §3.5.1: `below_snowflake_floor`, `above_snowflake_floor`, the GTID timestamp move (`bumpTs_reaches`, `bumpTs_least`, `bumpTs_strict_of_new_low`, `same_transaction_no_bump`), the carry (`carry_gt`), the Kafka Connect composition (`compose_strict_mono`) and the in-run lower-file rule of §3.1.1 (`lower_file_is_first`, `same_file_earlier_is_redelivery`). The honoured future mark of §3.5 (2) is the seed of `restart_boundary` itself, whose hypothesis (`∀ u ∈ pre, u ≤ v`) holds for any mark the previous run wrote, whatever the clock says. Within-run strict monotonicity of the shipped formula (§3.3, with its counter bound) is stated here but not yet machine-checked; `Replication.Proofs.version_strictly_monotonic` remains a theorem about the coordinate encoding only.

---

## 6. Verification Criteria
- `CommitOrderVersionClampTest.lateCommitWithOlderStatementTimestampRanksAboveEarlierWrite()`, `CommitOrderVersionClampTest.lateDeleteRanksAboveEarlierWrite()` — clamping of first deliveries (§3.1).
- `CommitOrderVersionClampTest.rowsOfOneTransactionShareTheFirstRowsFloor()`, `CommitOrderVersionClampTest.rowsOfOneTransactionKeepANewerTimestamp()` — the rows of one transaction (one binlog position) are floored like its first row and stay strictly increasing; a transaction newer than the floor keeps its own timestamp (§3.1.2).
- `CommitOrderVersionClampTest.laterStatementsOfACompressedTransactionShareTheFirstStatementsFloor()`, `CommitOrderVersionClampTest.chunksOfOneLargeStatementShareTheFloor()` — §3.1.2 with a restarting row index: the rows of a later statement, and of a later rows-event chunk of one statement, at the mark's position are floored like the first row and out-rank it (pre-rule: classified as redeliveries, versioned in their raw second, below the floored INSERT); `CommitOrderVersionClampTest.redeliveryFromAnEarlierPositionIsStillNotClamped()` — an earlier event redelivered with any row index is still a redelivery; `SourcePositionTest.sameLogPositionIgnoresTheRowIndex()` — the predicate itself. Lean: `Replication.VersionFloor.same_event_rows_share_floor`, `Replication.VersionFloor.compressed_transaction_example`, `Replication.VersionFloor.compressed_transaction_inverts_without_same_event_rule`.
- `CommitOrderVersionClampTest.unpositionedCounterResetRaisesTheFloor()` — a positionless **row** that resets the counter raises the floor (§3.2, second paragraph).
- `DebeziumChangeEventCaptureTest.heartbeatAndTransactionMetadataDoNotTouchTheSequenceState()` — a heartbeat-only and a transaction-metadata-only batch through the real `handleChangeEventBatch` leave all four statics unchanged (§3.2); fails on the pre-fix loop, which raised the floor to the heartbeat's envelope timestamp.
- `CommitOrderVersionClampTest.redeliveryKeepsRedeliveryStableVersion()`, `CommitOrderVersionClampTest.redeliveryDoesNotDisturbTheFloor()` — redeliveries are not clamped and cannot lower the floor.
- `CommitOrderVersionClampTest.floorAppliesWithinOneBatch()`, `CommitOrderVersionClampTest.rotationIsAFirstDelivery()`, `CommitOrderVersionClampTest.rowsWithinOneEventAreFirstDeliveries()`, `CommitOrderVersionClampTest.postgresLsnIsAPosition()`.
- `CommitOrderVersionClampTest.binlogBasenameChangeResetsTheHighWaterMark()` — a positioned record of a differently named binary log is a first delivery: clamped to the floor, and the mark moves to the new log (§3.1; pre-fix it compared below the mark and was never clamped).
- `LateCommitVersionOrderIT` — end to end with `gtid_mode=OFF`.
- `DebeziumChangeEventCaptureTest.newerEventAfterSeededRestartRanksAboveOlderPreRestartEvent()` — §3.5 through the real statics: `nextSequenceNumber(W-40000, p400)`, a heartbeat at the connector clock `W` through `handleChangeEventBatch`, `v1 = nextSequenceNumber(W-30000, p500)`, reset of the statics, `seedVersionFloor(v1)`, `v2 = nextSequenceNumber(W-25000, p600)`, `v2 > v1`. Fails on the pre-fix code (`v2 < v1`).
- `DebeziumChangeEventCaptureTest.newerEventOneMillisecondAfterSeededRestartRanksAboveOlderPreRestartEvent()` — the seed carry window (spec 02.01 §4): an older event in the 1000m counter domain, a restart, and a newer event 1 ms later; with the seeded floor the newer event is clamped to `T + 1001` and wins. This is the former known-defect pin flipped into the guarantee; the control-record exclusion alone does not make it pass.
- `DebeziumChangeEventCaptureTest.seedVersionFloorRaisesButNeverLowersTheFloor()` — the seed is `floorDiv(v, 1e6) + 1`, a lower seed is ignored, `<= 0` is ignored.
- `VersionHighWaterMarkTest.horizonIsWrittenAheadOfHandoffAndReusedUntilExceeded()`, `VersionHighWaterMarkTest.loadReadsTheHighestPersistedMark()`, `VersionHighWaterMarkTest.horizonWriteFailureIsLoud()` — the write-ahead horizon of §3.5 (1).
- `VersionHighWaterMarkTest.seedFloorUsesThePersistedMark()`, `VersionHighWaterMarkTest.seedFloorWithoutAMarkUsesTheClockAndReadsNoTargetTable()`, `VersionHighWaterMarkTest.implausiblePersistedMarkFallsBackToTheClock()` — the seed of §3.5 (2): the mark when plausible, the clock plus head-room otherwise, and in every case exactly two statements, both on the mark table (Invariant I14; the second test goes red the moment a discovery or target read is added back).
- Lean: `Replication.VersionFloor.restart_boundary`, `Replication.VersionFloor.version_ge_floor`, `Replication.VersionFloor.floor_mono`, `Replication.VersionFloor.seed_floor_gt`, `Replication.VersionFloor.dispatch_control_preserves_state`, `Replication.VersionFloor.old_dispatch_control_moves_floor`, `Replication.VersionFloor.seeded_restart_example`, `Replication.VersionFloor.unseeded_restart_inverts`, `Replication.VersionFloor.clockSeed`, `Replication.VersionFloor.below_clock_seed`, `Replication.VersionFloor.clock_restart_boundary`, `Replication.VersionFloor.clock_seed_example` (§5.1); `Replication.Proofs.version_strictly_monotonic` (coordinate encoding only).
- `VersionHighWaterMarkClockStepTest.futureMarkBeyondThePlausibilityWindowDoesNotLowerTheFloor()` (formerly disabled; enabled), `VersionHighWaterMarkClockStepTest.markWithinTheFutureWindowIsStillTheSeed()` — §3.5 (2): a mark 72 h and 23 h ahead of the clock is the seed; both also run in `OrderingReproductionScenarios`.
- `CrossDomainVersionTest.snowflakeDomainMarkSeedsBothFloors()`, `CrossDomainVersionTest.sequenceDomainMarkSetsNoVersionFloor()` — §3.5.1: a snowflake-domain mark seeds the snowflake millisecond and the version floor, the first rows of both domains rank above it and the GTID timestamp stays near the clock; an ordinary mark sets no version floor.
- `InRunRedeliveryVersionTest.failoverToALowerNumberedLogOfTheSameNameIsAFirstDelivery()` (formerly disabled; enabled), `CrossDomainVersionTest.eventsAfterALogRestartAreFirstDeliveries()`, `ClickHouseStructGtidSafetyTest.earlierFileOfTheSameLog()` — §3.1.1.
- Verification: a crash-restart integration test that kills the connector mid-stream on a lagging source and checks the first post-restart updates win under `FINAL` is not yet covered by an automated test (gap).

---

## 7. Failure Modes & Recovery
The floor's recovery posture is fail-closed on both sides. A horizon that cannot be persisted holds every row back and stops the engine (§3.5 (1)); a mark that cannot be read, or a configuration that cannot place one, now REFUSES the start (§3.5 rule 3, FM-02.02-2/-3), so no run can begin with a floor that could rank the first deliveries of the restart window below rows the previous run wrote. Two cases still start from a weaker seed, and both are stated rather than silent: a mark TABLE that exists but holds no row for this connector seeds from the connector clock + 5 000 ms (§3.5 (2), the precondition is FM-02.02-5), and a mark that decodes to no plausible timestamp is ignored in favour of that clock seed (FM-02.02-4). Within one run the floor protects only records it classifies as first deliveries; the in-process restart case is FM-02.04-2 (spec 02.04 §7), and the counter carry at the exit of a long clamp is FM-02.03-1 (spec 02.03 §6).

- **FM-02.02-1 High-water horizon cannot be persisted**
  - **Trigger**: the offset database is unreachable, read-only (disk full, a `readonly` user), refuses the insert (`TOO_MANY_PARTS`, `ACCESS_DENIED`), or the connection is half-open.
  - **Behaviour**: `VersionHighWaterMark.cover`, on the dispatch thread before the row is handed off, retries the INSERT `DEFAULT_WRITE_ATTEMPTS` = 30 times, `DEFAULT_WRITE_RETRY_MS` = 2 000 ms apart, each attempt bounded by the JDBC `socket_timeout` of `clickhouse.jdbc.params` (30 000 ms in the shipped `docker/config.yml`); then throws `IllegalStateException`, which leaves `handleChangeEventBatch` and stops the engine; `handleEngineCompletion` retries (`errors.max.retries`, default 10, `SLEEP_TIME` 10 s) unless the ClickHouse code is FATAL (`ACCESS_DENIED` 497: terminal at once, exit code 3).
  - **Detection**: ERROR `Could not persist the version high-water horizon <v> to <table> (attempt n/30); rows are held back until it is durable` on every attempt — within one attempt of the trigger (≤ 30 s); then `The version high-water horizon ... could not be persisted ... Restore ClickHouse write access to the offset database and restart.`; FATAL `Replication is STOPPED: ...` when the budget is spent.
  - **Blast radius**: every table stops (the dispatch thread is held); no row is written above the durable horizon, nothing is lost, nothing diverges.
  - **Recovery**: self-heals: restore write access to the offset database; the next attempt (≤ 2 s) or the next engine retry (≤ 10 s) proceeds. After a terminal exit, restart the service.
  - **RTO**: cause removed → ≤ 2 s inside the retry loop, or 10 s + engine start + replay of the unacknowledged units (≤ `sink.connector.handoff.max.outstanding.records`, spec 09.01) after an engine retry; unmeasured end to end.
  - **Test**: `VersionHighWaterMarkTest.horizonWriteFailureIsLoud()`.

- **FM-02.02-2 Start with an unreadable mark is REFUSED (no unseeded run)**
  - **Trigger**: at engine start `VersionHighWaterMark.seedFloor` fails (the `CREATE TABLE IF NOT EXISTS` or the `SELECT max(...)` is refused or times out) — a transient ClickHouse error or timeout, or a user without `CREATE TABLE` on the offset database (whether ClickHouse checks that grant for `IF NOT EXISTS` on an existing table is not verified here).
  - **Behaviour (fail-closed)**: `DebeziumChangeEventCapture.seedVersionFloorFromDurableMark` runs BEFORE the engine is constructed and rethrows the failure as `IllegalStateException("Could not establish the version high-water mark in <table>; refusing to start an unseeded engine", cause)`. `VersionSequencer.beginEngineRun` is never reached, so no row is dispatched and no offset is acknowledged. The completion-callback retry re-runs the seed; a transient outage therefore costs `errors.max.retries` attempts and then a terminal stop.
  - **Detection**: start-up `IllegalStateException` naming the mark table and the seed cause, once per attempt; no metric.
  - **Blast radius**: the connector does not start; nothing is written, so the restart window (replication lag + ≤ 0.5 s counter carry + ≤ 5 s horizon head-room of the previous run) cannot open and no row can rank below the previous run's.
  - **Recovery**: restore read (and, on a first start, `CREATE TABLE`) access to `<offset db>.replica_version_high_water` and restart; INFO `Version floor seeded to <ms> ms from <source>` confirms it. No resync is needed for the refused run itself, because it wrote nothing.
  - **RTO**: target and grant restored → one restart (seconds); unbounded if the grant cannot be obtained.
  - **Test**: `VersionHighWaterMarkTest.horizonWriteFailureIsLoud()` (write side), `EngineEpochVersionTest` (a start that cannot seed is refused), `VersionHighWaterMarkTest.unresolvableUnqualifiedOffsetTableIsLoud()`.
  - **FIXED**: the run refuses to start unseeded, and the message now states what actually happens instead of promising a re-read that never existed.

- **FM-02.02-3 No offset table name: the start is REFUSED**
  - **Trigger**: `offset.storage.jdbc.table.name` is not set (Debezium's own default is `debezium_offset_storage`).
  - **Behaviour (fail-closed)**: `seedVersionFloorFromDurableMark` throws at once, before the engine is constructed: `<property> is required to seed the version floor; refusing to start an unseeded engine`. The mark cannot be placed (`VersionHighWaterMark` needs the offset table to key and locate it), so a configuration that can never be seeded is refused rather than accepted with a log line.
  - **Detection**: start-up `IllegalStateException` naming `offset.storage.jdbc.table.name`.
  - **Blast radius**: the connector does not start; no write, no offset acknowledgement.
  - **Recovery**: set `offset.storage.jdbc.table.name` in the `database.table` form (for example `altinity_sink_connector.replica_source_info`) and restart.
  - **RTO**: one restart after the configuration fix (seconds).
  - **Test**: `EngineEpochVersionTest` (the refusal), `VersionHighWaterMarkTest.unqualifiedOffsetTableResolvesAgainstTheConnection()` and `.unresolvableUnqualifiedOffsetTableIsLoud()` (the database resolution the refusal depends on).
  - **FIXED**: the mark is no longer silently disabled for the life of the deployment.

- **FM-02.02-4 Clock step leaves a mark more than 24 h in the future**
  - **Trigger**: the source host's clock stepped forward (rows versioned there, the horizon followed them), or the connector host's clock was wrong at a clock-seeded start (every row clamped to it and the horizon written there), then corrected by more than `PLAUSIBLE_FUTURE_MS` = 24 h. Also: the connector host's clock is more than 24 h BEHIND at start (RTC reset before NTP sync), which makes a valid mark look implausible.
  - **Behaviour (2.11.0)**: `VersionHighWaterMark.seedFloor` rejected a decoded floor above `now + PLAUSIBLE_FUTURE_MS` (`isPlausibleFloor`) and seeded from the connector clock + 5 000 ms — below every version the previous run wrote.
  - **Behaviour (fixed)**: a decoded floor up to `MAX_FUTURE_MARK_MS` (365 days) ahead is the seed (§3.5 (2)); the first rows are clamped to it until the source clock passes it (see FM-02.03-1 for the clamp exit). Beyond 365 days the mark is read as a snowflake-domain mark (§3.5.1) or, if that decoding is implausible too, ignored for the clock seed.
  - **Detection**: ERROR `The persisted high-water version <v> in <table> decodes to floor <ms> ms, <d> ms ahead of the connector clock (a clock step on the source or connector host). Seeding the floor from it anyway ...` at start, followed by the INFO `Version floor seeded to ... from the persisted high-water version ... (<d> ms ahead of the connector clock)`.
  - **Blast radius**: none for ordering. The rows of the first `d` ms of source time after the restart share the seeded slot and are ordered by the counter; the history and lag views show the clamped instant.
  - **Recovery**: fix the clock (NTP on both hosts); nothing to repair. A step of more than 365 days still takes the clock fallback (logged at ERROR `... which is not a plausible timestamp; ignoring it ...`); for that, run the value checksum (spec 11.02) and `ch-mysql-resync` (spec 11.04) on every table written since the step.
  - **RTO**: none for steps up to 365 days; otherwise unbounded (resync), unmeasured.
  - **Test**: `VersionHighWaterMarkClockStepTest.futureMarkBeyondThePlausibilityWindowDoesNotLowerTheFloor()` (failed on 2.11.0; enabled), `VersionHighWaterMarkClockStepTest.markWithinTheFutureWindowIsStillTheSeed()`, `VersionHighWaterMarkTest.implausiblePersistedMarkFallsBackToTheClock()`.
  - **FIXED**: the floor no longer drops below a mark the previous run wrote within 365 days of the clock; a too-high floor is the safe side (§3.5).

- **FM-02.02-5 Clock seed without its precondition**
  - **Trigger**: a start with no mark row — the first start after an upgrade from 2.8.0/2.9.1/2.10.x, a connector pointed at another ClickHouse replica (the mark table is a plain `ReplacingMergeTree`, not replicated, spec 09.03 §3.4), a dropped mark table, or a renamed `offset.storage.jdbc.table.name` (the mark is keyed by that name) — while the connector host's clock is more than `CLOCK_SEED_HEADROOM_MS` = 5 000 ms behind the clock that stamped the previous run's versions.
  - **Behaviour**: `seedFloor` seeds `now + 5000` (§3.5 (2)); versions stamped within the skew window stay above the new run's first rows.
  - **Detection**: WARN `Version floor seeded to <ms> ms from the connector clock + 5000 ms (...)` at every clock-seeded start — the same line whether the precondition holds or not; nothing compares it with the source clock.
  - **Blast radius**: keys written in the last (skew − 5 s) of the previous run keep stale values until rewritten.
  - **Recovery**: before an upgrade or a replica move, check NTP on the connector host (`chronyc tracking`) against the source; if the WARN's floor is behind the source's `NOW()`, run the checksum and resync the tables written in that window.
  - **RTO**: unbounded (resync); unmeasured.
  - **Test**: `VersionHighWaterMarkTest.seedFloorWithoutAMarkUsesTheClockAndReadsNoTargetTable()` (the seed); GAP: a test that a clock seed below the newest source timestamp seen at start is refused or raised.
  - **DEFECT**: a violated precondition is silent.

- **FM-02.02-6 In-run failover to a log with the same basename and a lower sequence**
  - **Trigger**: inside one engine run the source's log restarts lower under the same basename: a GTID-mode failover where Debezium's binlog client reconnects to the new primary (both logs named `mysql-bin`, the new one at a lower number), or `RESET MASTER`.
  - **Behaviour (2.11.0)**: `SourcePosition.sameLog` compares the basename only, so `nextVersionAssignment` found the new positions below `sequenceHighWaterPosition` and treated them as redeliveries: no clamp, raw statement time, until the new log passed the old mark (possibly never).
  - **Behaviour (fixed)**: a position in a lower-numbered file of the same log is a first delivery and moves the mark (§3.1.1): the new primary's events are clamped to the floor and the new log's later events compare against the new mark.
  - **Detection**: WARN `Binary log restarted lower: high-water position ... is replaced by ... from an earlier-numbered file of the same log (failover or RESET MASTER); ...` at the first event of the new log.
  - **Blast radius**: none for a lower file number. **Residual**: a log that restarts lower at the SAME file number (`RESET MASTER` without rotation since the last one, or a new primary that happens to be at the same file number) is indistinguishable from an in-run redelivery and keeps the 2.11.0 behaviour until the new log passes the old mark.
  - **Recovery**: none needed for a lower file number. For the residual: restart the connector PROCESS after a failover (an empty mark and a seeded floor make every record a first delivery), then checksum and resync (spec 11.04) the tables written between the failover and the restart.
  - **RTO**: none; residual restart ~20 s + resync, unmeasured.
  - **Test**: `InRunRedeliveryVersionTest.failoverToALowerNumberedLogOfTheSameNameIsAFirstDelivery()` (failed on 2.11.0; enabled), `CrossDomainVersionTest.eventsAfterALogRestartAreFirstDeliveries()`; `CommitOrderVersionClampTest.binlogBasenameChangeResetsTheHighWaterMark()` pins the renamed-log case.
  - **FIXED** for a lower file number; same-number residual stated above.

Summary: 6 failure modes, 1 DEFECT (FM-02.02-5), 4 FIXED (FM-02.02-2, -3, -4, -6; -6 with a stated residual), 2 GAP.
