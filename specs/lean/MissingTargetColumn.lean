/-!
spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/batch/GroupInsertQueryWithBatchRecords.java::refreshIfRecordHasUnknownColumn
spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/DBMetadata.java::getColumnDefaultKindOrThrow
spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/DBMetadata.java::getColumnDefaultKind
spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/DBMetadata.java::makeColumnWritableOrThrow
spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/DBMetadata.java::executeSystemQueryOrThrow
spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/operations/ClickHouseAlterTable.java::alterTable
spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/batch/MissingTargetColumnException.java::MissingTargetColumnException
spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/common/ClickHouseErrorClassifier.java::classify
spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/executor/ClickHouseBatchRunnable.java::processRecordsByTopic
spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/executor/ClickHouseBatchWriter.java::persistRecords
spec-for: sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/cdc/DebeziumChangeEventCapture.java::enqueueWithWorkerLivenessCheck
request: separate "the column is positively absent" from "the catalog could not answer", so a schema defect stops once and a metadata blip keeps retrying
spec: specs/08-schema-catalog/04-column-writability-enforcement.md, sections 3.1-3.4
spec: specs/10-resilience-monitoring/01-error-classifier-taxonomy.md, section 3.1
spec: specs/01-cdc-engine/05-batch-buffering-handoff.md, FM-01.05-4

The property in words. Two decisions were conflated, and separating them is the fix.

First, the probe. A source column the writable map lacks is produced by four
different states of the world: it is ALIAS, it is MATERIALIZED, it is plainly
absent, or the catalog could not be read. Only the third can never settle by
retrying, and a `default_kind` of null does not say which one happened. So the
strict probe answers three values, and both collapse directions are wrong:
reporting absence for an unreadable catalog stops a healthy connector on a
blip, and reporting "could not answer" as presence restores the unbounded retry
this change removes.

Second, the classification. The new exception carries no `Code: NNN` -- there
is no server response behind it -- so code extraction alone files it UNKNOWN,
and UNKNOWN is retried. Registering the type makes it FATAL, and the
registration must reach it through the wrapper the single-threaded engine adds,
without widening into "every batch failure stops the connector".

Third, the handoff. The enqueue that carries a group to a worker cannot block
without looking at that worker: a worker whose scheduled task has died can
never drain its queue, so an unbounded `put` on a full queue is the silent,
permanent stall this change removes.

Model. The catalog is a five-valued state; the probe and the decision are pure
functions of it; the thrown value is a cause chain. Only Lean core is used and
every proof is kernel-checked (`rfl`, `simp`, `decide`). Run:
`lean MissingTargetColumn.lean`.
-/

namespace MissingTargetColumn

/-! ## What the catalog says about the column, and what the probe answers -/

/-- `system.columns.default_kind` for one column, as the STRICT probe
`DBMetadata.getColumnDefaultKindOrThrow` reports it. `absent` is a query that
succeeded and returned no row; `unreadable` is a query that threw, or a null
connection, which says nothing about the column at all. -/
inductive Kind where
  | alias
  | materialized
  | writable
  | absent
  | unreadable
  deriving DecidableEq, Repr

/-- `getColumnDefaultKindOrThrow`: `answered` carries the kind string,
`noRow` is the single "positive absence" answer, `threw` is a read that never
answered. -/
inductive Probe where
  | answered (kind : String)
  | noRow
  | threw
  deriving DecidableEq, Repr

/-- The strict probe. `noRow` and `threw` are DIFFERENT answers, which is the
whole point of the division (spec 08.04 section 3.1). -/
def strictProbe : Kind → Probe
  | .alias => .answered "ALIAS"
  | .materialized => .answered "MATERIALIZED"
  | .writable => .answered "DEFAULT"
  | .absent => .noRow
  | .unreadable => .threw

/-- The lenient `getColumnDefaultKind`, kept for diagnostic callers: an
unreadable catalog and an absent column share one answer, `none`. -/
def lenientProbe : Kind → Option String
  | .alias => some "ALIAS"
  | .materialized => some "MATERIALIZED"
  | .writable => some "DEFAULT"
  | .absent => none
  | .unreadable => none

/-- The strict probe keeps the two apart, which a null-returning probe could not
do (spec 08.04 section 3.1). -/
theorem strictProbeKeepsUnknownDistinct :
    strictProbe .absent ≠ strictProbe .unreadable := by decide

/-- A positively absent column is never reported as a value. -/
theorem strictProbeAbsentIsNoRow : strictProbe .absent = .noRow := rfl

/-- The pre-fix probe collapsed a failed read into absence: this is the defect
the strict probe removes, pinned as a theorem so the collapse cannot come back
unnoticed. -/
theorem lenientProbeCollapsedFailureIntoAbsence :
    lenientProbe .unreadable = lenientProbe .absent := rfl

/-- ... and the strict probe is what makes them separable. -/
theorem strictProbeSeparatesWhatLenientCollapsed :
    strictProbe .unreadable = .threw ∧ strictProbe .absent = .noRow :=
  ⟨rfl, rfl⟩

/-! ## The evidence the writer has when it decides -/

/-- The evidence `refreshIfRecordHasUnknownColumn` has produced by the time it
decides, one constructor per throw site it can reach. The decision below is a
pure function of this value, exactly as the Java's is. -/
inductive Evidence where
  /-- the column is in the fresh map and this batch binds it -/
  | boundColumn
  /-- the kind is ALIAS: nothing is stored, so nothing can diverge -/
  | ignoredAlias
  /-- the column listing answered with no columns at all -/
  | emptyMap
  /-- a probe threw, or an ALTER failed with a non-fatal code -/
  | transientFailure
  /-- the `default_kind` probe itself threw -/
  | unreadableProbe
  /-- positively absent, or a deterministic refusal, with the column still missing -/
  | refused
  deriving DecidableEq, Repr

/-- What the batch does with the evidence. `missing` raises
`MissingTargetColumnException`, `stale` raises `StaleSchemaCacheException`,
`bound` builds the INSERT with the column, `ignored` proceeds without binding it,
`omitted` is the pre-fix outcome (write the row without the column). -/
inductive Verdict where
  | missing
  | stale
  | bound
  | ignored
  | omitted
  deriving DecidableEq, Repr

/-- `GroupInsertQueryWithBatchRecords.refreshIfRecordHasUnknownColumn`, reduced
to its decision. Two rules, and they are the whole change: a positive refusal is
terminal, and everything that merely failed to answer is retriable. -/
def decide : Evidence → Verdict
  | .boundColumn => .bound
  | .ignoredAlias => .ignored
  | .emptyMap => .stale
  | .transientFailure => .stale
  | .unreadableProbe => .stale
  | .refused => .missing

/-- The pre-fix decision: a column the re-read still lacked was omitted from the
INSERT, and the row was written with the source value silently lost. -/
def decideBefore : Evidence → Verdict
  | .refused => .omitted
  | e => decide e

/-! ## Section 3.3: a positive refusal is terminal, and nothing else is -/

/-- A positively absent column fails the batch (spec 08.04 section 3.3). -/
theorem refusedIsTerminal : decide .refused = .missing := rfl

/-- ALIAS is ignored: not terminal, and not retried as a missing column. -/
theorem aliasIsIgnored : decide .ignoredAlias = .ignored := rfl

/-- A probe that threw says nothing about the column, so the batch is retried
(spec 08.04 section 3.1, last row of the table). -/
theorem unreadableProbeIsRetried : decide .unreadableProbe = .stale := rfl

/-- An empty listing is not an answer, so it is not a missing column. -/
theorem emptyMapIsRetried : decide .emptyMap = .stale := rfl

/-- A transient failure -- a timed-out ALTER, a busy server -- may clear on the
next attempt, so it is retried rather than reported as unfixable. -/
theorem transientFailureIsRetried : decide .transientFailure = .stale := rfl

/-- The whole decision in one statement, and the "only" half with it: the batch
fails if and only if the catalog positively refused the column. -/
theorem failsIffRefused (e : Evidence) : decide e = .missing ↔ e = .refused := by
  cases e <;> decide

/-! ## Section 3.3: the automatic remedies, and how each ends -/

/-- What the MATERIALIZED -> DEFAULT conversion of
`DBMetadata.makeColumnWritableOrThrow` produced. -/
inductive Conversion where
  /-- the ALTER was accepted and the column reads back as DEFAULT -/
  | converted
  /-- the column list came back empty right after the ALTER -/
  | emptyReRead
  /-- the expression or the post-ALTER kind could not be read, or the ALTER
  failed with a non-fatal code -/
  | transientProbe
  /-- the declared type or expression is positively absent, the ALTER was
  refused with a FATAL-class code, or the column read back unchanged -/
  | deterministicRefusal
  deriving DecidableEq, Repr

def materializedEvidence : Conversion → Evidence
  | .converted => .boundColumn
  | .emptyReRead => .emptyMap
  | .transientProbe => .transientFailure
  | .deterministicRefusal => .refused

/-- A conversion that took effect binds the source value in this batch. -/
theorem materializedConvertedIsBound :
    decide (materializedEvidence .converted) = .bound := rfl

/-- A MATERIALIZED column whose conversion probe or ALTER did not answer is
retriable: it is not evidence that the column can never be stored. -/
theorem materializedTransientIsRetried :
    decide (materializedEvidence .transientProbe) = .stale := rfl

/-- A MATERIALIZED column whose conversion was refused deterministically is
terminal, and names the remediation that failed. -/
theorem materializedRefusalIsTerminal :
    decide (materializedEvidence .deterministicRefusal) = .missing := rfl

/-- An empty re-read after the conversion is inconclusive, not a refusal. -/
theorem materializedEmptyReReadIsRetried :
    decide (materializedEvidence .emptyReRead) = .stale := rfl

/-- What the automatic `ADD COLUMN` of `ClickHouseAlterTable.alterTable`
produced, when `schema.evolution=true` allows it. -/
inductive AddColumn where
  | added
  | emptyReRead
  /-- the ALTER failed with a code `classify` does not call FATAL -/
  | transientAlter
  /-- a FATAL-class refusal, or an ALTER that left the column absent -/
  | refusedAlter
  deriving DecidableEq, Repr

def absentEvidence : AddColumn → Evidence
  | .added => .boundColumn
  | .emptyReRead => .emptyMap
  | .transientAlter => .transientFailure
  | .refusedAlter => .refused

/-- `schema.evolution` changes the REMEDY ATTEMPTED and never the verdict: with
the knob off the absent column is refused without an ALTER, and with it on the
same verdict is reached when the automatic ADD COLUMN does not produce the
column. -/
theorem schemaEvolutionChangesTheRemedyNotTheVerdict :
    decide (absentEvidence .refusedAlter) = .missing := rfl

/-- The successful remedy binds the column in the batch that triggered it. -/
theorem schemaEvolutionAddedIsBound :
    decide (absentEvidence .added) = .bound := rfl

/-- A timed-out ADD COLUMN is retriable: the same statement may succeed next. -/
theorem schemaEvolutionTimeoutIsRetried :
    decide (absentEvidence .transientAlter) = .stale := rfl

/-- An empty re-read after the ADD COLUMN is inconclusive. -/
theorem schemaEvolutionEmptyReReadIsRetried :
    decide (absentEvidence .emptyReRead) = .stale := rfl

/-! ## Sections 3.1/3.3: the ALIAS and MATERIALIZED asymmetry -/

/-- `default_kind` decides which remedy exists, and ALIAS is the one kind with
no stored value: it is ignored whatever else the catalog said. -/
def evidenceForKind (k : Kind) (conv : Conversion) : Evidence :=
  match k with
  | .alias => .ignoredAlias
  | .materialized => materializedEvidence conv
  | .writable => match conv with
                 | .converted => .boundColumn
                 | .emptyReRead => .emptyMap
                 | _ => .refused
  | .absent => .refused
  | .unreadable => .unreadableProbe

/-- ALIAS is never terminal, and never retried as a missing column. -/
theorem aliasIsNeverTerminalNorRetried (conv : Conversion) :
    decide (evidenceForKind .alias conv) = .ignored := by
  cases conv <;> rfl

/-- ALIAS and MATERIALIZED are NOT interchangeable even though the writable column
map excludes both: one is ignored, the other is enforced. -/
theorem aliasAndMaterializedDiffer :
    decide (evidenceForKind .alias .deterministicRefusal)
      ≠ decide (evidenceForKind .materialized .deterministicRefusal) := by
  decide

/-- An unreadable catalog outranks the kind: a probe that threw is retried
whatever the kind would have been. -/
theorem unreadableCatalogIsAlwaysRetried (conv : Conversion) :
    decide (evidenceForKind .unreadable conv) = .stale := by
  cases conv <;> rfl

/-! ## What the batch and both engines do with the verdict -/

/-- The exception a failing verdict raises; `bound` and `ignored` raise none. -/
inductive Thrown where
  | missingColumn
  | staleCache
  | withCode (code : Int)
  | noCode
  | wrapper (inner : Thrown)
  deriving DecidableEq, Repr

def hasTerminalCause : Thrown → Bool
  | .missingColumn => true
  | .staleCache => false
  | .withCode _ => false
  | .noCode => false
  | .wrapper inner => hasTerminalCause inner

/-- Before the registration: `MissingTargetColumnException` was not a terminal
type, so it fell through to code extraction. -/
def hasTerminalCauseBefore : Thrown → Bool
  | .missingColumn => false
  | .staleCache => false
  | .withCode _ => false
  | .noCode => false
  | .wrapper inner => hasTerminalCauseBefore inner

/-- `extractErrorCode`: the first parseable code in the chain, `-1` when none. -/
def codeOf : Thrown → Int
  | .withCode c => c
  | .wrapper inner => codeOf inner
  | _ => -1

/-- `FATAL_ERROR_CODES`, as `classify` uses it. -/
def inFatalSet (c : Int) : Bool :=
  c == 516 || c == 497 || c == 50 || c == 53 || c == 60 || c == 81 || c == 16 ||
  c == 396 || c == 27 || c == 33 || c == 69 || c == 349

/-- `ClickHouseErrorClassifier.ErrorCategory`. -/
inductive Category where
  | retriable
  | fatal
  | unknown
  deriving DecidableEq, Repr

/-- `ClickHouseErrorClassifier.classify`: a terminal type anywhere in the chain
wins, then a missing code is UNKNOWN, then the code set, else RETRIABLE. -/
def classifyWith (terminal : Thrown → Bool) (t : Thrown) : Category :=
  if terminal t then .fatal
  else if codeOf t < 0 then .unknown
  else if inFatalSet (codeOf t) then .fatal
  else .retriable

def classify : Thrown → Category := classifyWith hasTerminalCause
def classifyBefore : Thrown → Category := classifyWith hasTerminalCauseBefore

/-- The bare throw from the multi-threaded engine is terminal. -/
theorem missingColumnIsFatal : classify .missingColumn = .fatal := rfl

/-- The single-threaded engine wraps it; the wrapper must not hide the reason. -/
theorem wrapperDoesNotHideTheReason :
    classify (.wrapper .missingColumn) = .fatal := rfl

/-- Nesting does not hide it either: the walk goes to the root. -/
theorem nestedWrappersDoNotHideTheReason :
    classify (.wrapper (.wrapper (.wrapper .missingColumn))) = .fatal := rfl

/-- The wrapper the single-threaded writer adds is transparent: it changes
neither the terminal-cause walk nor the code, so the two engines classify the
same failure identically. -/
theorem wrapperIsTransparent (t : Thrown) : classify (.wrapper t) = classify t := by
  cases t <;> rfl

/-- `StaleSchemaCacheException` is retriable BY DESIGN: it means the metadata was
inconclusive, not that the target is wrong, so it is never FATAL. -/
theorem staleCacheIsNotFatal : classify .staleCache ≠ .fatal := by decide

/-- Non-widening: a wrapper with no terminal cause and no code is still UNKNOWN,
so a transient failure keeps its retry. -/
theorem plainWrapperStaysUnknown : classify (.wrapper .noCode) = .unknown := rfl

/-- ... and an ordinary server code is classified by the code, exactly as before. -/
theorem ordinaryCodeIsUnchanged : classify (.wrapper (.withCode 202)) = .retriable := rfl

/-- The pre-fix classifier filed the missing column under UNKNOWN: this is the
second defect the registration removes. -/
theorem beforeClassifiedMissingColumnUnknown :
    classifyBefore .missingColumn = .unknown := rfl

/-- ... so the pre-fix worker retried a condition only a schema change can settle. -/
theorem beforeRetriedAProvenRefusal :
    (if classifyBefore .missingColumn = .fatal then "stop" else "retry") = "retry" := rfl

/-- `ClickHouseBatchRunnable.processRecordsByTopic` rethrows a FATAL cause with
its own marker; `ClickHouseBatchWriter.persistRecords` wraps it in
`BatchPersistenceException`. Both stop. -/
inductive Engine where
  | routing
  | singleThreaded
  deriving DecidableEq, Repr

inductive Reaction where
  | stopped
  | retried
  deriving DecidableEq, Repr

def react : Category → Reaction
  | .fatal => .stopped
  | _ => .retried

def reactRouting (t : Thrown) : Reaction := react (classify t)
def reactSingleThreaded (t : Thrown) : Reaction := react (classify (.wrapper t))

/-- The engine's wrapping does not change whether the task stops. -/
theorem engineDoesNotChangeTheVerdict (t : Thrown) :
    reactRouting t = reactSingleThreaded t := by
  simp only [reactRouting, reactSingleThreaded, wrapperIsTransparent]

/-- The missing column stops the routing worker. -/
theorem routingStopsOnAMissingColumn : reactRouting .missingColumn = .stopped := rfl

/-- ... and the single-threaded writer, through its wrapper. -/
theorem singleThreadedStopsOnAMissingColumn :
    reactSingleThreaded .missingColumn = .stopped := rfl

/-- A retriable failure never stops a worker, so a healthy connector is never
falsely terminated by a metadata blip. -/
theorem staleCacheNeverStopsAWorker :
    reactRouting .staleCache = .retried
      ∧ reactSingleThreaded .staleCache = .retried := by decide

/-- The whole batch outcome, at the granularity offsets care about. -/
structure Outcome where
  verdict : Verdict
  /-- whether the row reached ClickHouse at all -/
  written : Bool
  reaction : Reaction
  /-- how many offsets the batch acknowledged -/
  acknowledged : Nat
  deriving DecidableEq, Repr

def run (e : Evidence) : Outcome :=
  match decide e with
  | .missing =>
      { verdict := .missing, written := false, reaction := .stopped, acknowledged := 0 }
  | .stale =>
      { verdict := .stale, written := false, reaction := .retried, acknowledged := 0 }
  | .bound =>
      { verdict := .bound, written := true, reaction := .retried, acknowledged := 1 }
  | .ignored =>
      { verdict := .ignored, written := true, reaction := .retried, acknowledged := 1 }
  | .omitted =>
      -- Only `decideBefore` produces this, and only for a refused column: the
      -- row WAS written, with the source value dropped, and the offset advanced.
      { verdict := .omitted, written := true, reaction := .retried, acknowledged := 1 }

/-- A positively absent column stops the task, writes nothing and acknowledges
nothing -- in BOTH routing and single-threaded mode, because the wrapper is
transparent. -/
theorem refusedStopsAndAcknowledgesNothing :
    (run .refused).reaction = .stopped
      ∧ (run .refused).written = false
      ∧ (run .refused).acknowledged = 0 := by decide

/-- A transient or indeterminate outcome is retried, writes nothing and
acknowledges nothing: the batch is not lost, it is not advanced past. -/
theorem transientRetriesAndAcknowledgesNothing :
    (run .transientFailure).reaction = .retried
      ∧ (run .transientFailure).written = false
      ∧ (run .transientFailure).acknowledged = 0 := by decide

/-- Nothing that failed is ever acknowledged: the offset never leads the writes. -/
theorem failuresAcknowledgeNothing (e : Evidence) (h : decide e ≠ .bound)
    (h' : decide e ≠ .ignored) :
    (run e).acknowledged = 0 := by
  cases e <;> first | decide | exact absurd rfl h | exact absurd rfl h'

/-! ## No partial-shard split-brain -/

/-- One shard's reaction. The only inputs are the catalog evidence and the
classifier's verdict: nothing about the shard, the table or the worker enters,
which is exactly what makes a key-routed table indivisible. -/
def shardReaction (_shardIndex : Nat) (e : Evidence) : Reaction := (run e).reaction

/-- Two shards of one table, given the same catalog answer, react identically.
A table split across workers therefore stops on all of them or on none. -/
theorem shardsNeverDisagree (s t : Nat) (e : Evidence) :
    shardReaction s e = shardReaction t e := rfl

/-- ... so a positively absent column stops EVERY shard, whatever the shard
count, and no shard advances past the row. -/
theorem everyShardStopsOnAProvenRefusal (s : Nat) :
    shardReaction s .refused = .stopped := rfl

/-- Before this change the same evidence produced a written row with the source
value dropped: matching row counts, silent divergence. -/
theorem beforeWroteTheValueItDropped :
    (decideBefore .refused) = .omitted := rfl

/-- The change is exactly the refusal, and nothing else. -/
theorem changeIsExactlyTheRefusal :
    decide .refused ≠ decideBefore .refused := by decide

theorem changeTouchesNothingElse (e : Evidence) (h : e ≠ .refused) :
    decide e = decideBefore e := by
  cases e <;> first | exact absurd rfl h | rfl

/-! ## FM-01.05-4: the handoff to a worker that has died -/

/-- Whether the owning worker's scheduled task is still running. -/
inductive WorkerState where
  | alive
  | dead
  deriving DecidableEq, Repr

/-- Whether the bounded queue has a free slot when the producer arrives. -/
inductive QueueState where
  | hasRoom
  | full
  deriving DecidableEq, Repr

/-- What one handoff did. `waiting` is the ordinary backpressure state of a LIVE
worker; `hung` is the pre-fix permanent stall. -/
inductive Enqueue where
  | enqueued
  | failed
  | waiting
  | hung
  deriving DecidableEq, Repr

/-- `DebeziumChangeEventCapture.enqueueWithWorkerLivenessCheck`: `failIfWorkerDied`
before the first wait, then a bounded `offer`, then the check again between
every later wait. `freed` says whether a consumer took the occupying group
during a wait. -/
def enqueueFixed (w : WorkerState) (q : QueueState) (freed : Bool) : Enqueue :=
  match w, q with
  | .dead, _ => .failed
  | .alive, .hasRoom => .enqueued
  | .alive, .full => if freed then .enqueued else .waiting

/-- The `LinkedBlockingQueue.put` this replaces: no timeout, and no liveness
check of any kind. -/
def enqueueBefore (_w : WorkerState) (q : QueueState) : Enqueue :=
  match q with
  | .hasRoom => .enqueued
  | .full => .hung

/-- A full queue owned by a dead worker now ends the handoff with that worker's
own fatal cause instead of blocking forever. -/
theorem deadWorkerFullQueueFailsPromptly :
    enqueueFixed .dead .full false = .failed := rfl

/-- The `put` it replaces hangs in exactly that state -- the silent, permanent
stall of FM-01.05-4. -/
theorem putHungOnTheSameState : enqueueBefore .dead .full = .hung := rfl

/-- A dead worker's queue WITH room was not a safe handoff either: the old `put`
accepted a group for a worker that can never drain it. -/
theorem deadWorkerWithRoomWasSilentlyAccepted :
    enqueueBefore .dead .hasRoom = .enqueued
      ∧ enqueueFixed .dead .hasRoom false = .failed := by decide

/-- For a dead worker the fixed handoff fails whatever the queue state and
whatever a wait would have freed: the liveness check is not conditional on the
queue being full. -/
theorem deadWorkerAlwaysFails (q : QueueState) (freed : Bool) :
    enqueueFixed .dead q freed = .failed := by
  cases q <;> rfl

/-- The fixed handoff never hangs, in any state. -/
theorem theFixedHandoffNeverHangs (w : WorkerState) (q : QueueState) (freed : Bool) :
    enqueueFixed w q freed ≠ .hung := by
  cases w <;> cases q <;> cases freed <;> decide

/-- A live worker with room takes the group. -/
theorem liveWorkerWithRoomTakesTheGroup :
    enqueueFixed .alive .hasRoom false = .enqueued := rfl

/-- A live worker whose slot frees during a bounded wait takes the group: the
wait is the same backpressure as before, not a failure. -/
theorem liveWorkerThatDrainsTakesTheGroup :
    enqueueFixed .alive .full true = .enqueued := rfl

/-- The only state that keeps waiting is a LIVE worker with a full queue and no
free slot yet -- the ordinary backpressure the next wait re-checks. -/
theorem onlyALiveWorkerWaits :
    enqueueFixed .alive .full false = .waiting
      ∧ enqueueFixed .dead .full false ≠ .waiting := by decide

end MissingTargetColumn
