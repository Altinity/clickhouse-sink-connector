// spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/batch/GroupInsertQueryWithBatchRecords.java::refreshIfRecordHasUnknownColumn
// spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/DBMetadata.java::getColumnDefaultKindOrThrow
// spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/DBMetadata.java::getColumnDefaultKind
// spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/DBMetadata.java::makeColumnWritableOrThrow
// spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/DBMetadata.java::executeSystemQueryOrThrow
// spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/operations/ClickHouseAlterTable.java::alterTable
// spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/batch/MissingTargetColumnException.java::MissingTargetColumnException
// spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/common/ClickHouseErrorClassifier.java::classify
// spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/executor/ClickHouseBatchRunnable.java::processRecordsByTopic
// spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/executor/ClickHouseBatchWriter.java::persistRecords
// spec-for: sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/cdc/DebeziumChangeEventCapture.java::enqueueWithWorkerLivenessCheck
// request: separate "the column is positively absent" from "the catalog could not answer", so a schema defect stops once and a metadata blip keeps retrying
// spec: specs/08-schema-catalog/04-column-writability-enforcement.md, sections 3.1-3.4
// spec: specs/10-resilience-monitoring/01-error-classifier-taxonomy.md, section 3.1
// spec: specs/01-cdc-engine/05-batch-buffering-handoff.md, FM-01.05-4
//
// The property in words. A source column the writable map lacks is produced by four
// states of the world: it is ALIAS, it is MATERIALIZED, it is plainly absent, or the
// catalog could not be read. Only the third can never settle by retrying, and a
// `default_kind` of null does not say which one happened. So the strict probe answers
// three values, and both collapse directions are wrong: reporting absence for an
// unreadable catalog stops a healthy connector on a blip, and reporting "could not
// answer" as presence restores the unbounded retry this change removes.
//
// The new exception carries no `Code: NNN`, so code extraction alone files it UNKNOWN
// and UNKNOWN is retried. Registering the type makes it FATAL, and the registration
// must reach it through the wrapper the single-threaded engine adds without widening
// into "every batch failure stops the connector". The enqueue that carries a group to
// a worker must also look at that worker, because a dead worker can never drain its
// queue.
//
// Same model as specs/lean/MissingTargetColumn.lean.
// Run: dafny verify MissingTargetColumn.dfy

datatype Kind = Alias | Materialized | Writable | Absent | Unreadable
datatype Probe = Answered(kind: string) | NoRow | Threw

/// The two outcomes the lenient probe collapses. Spelled out locally rather
/// than as a built-in Option, so the model needs no library import.
datatype OptStr = NoneS | SomeS(value: string)
datatype Evidence =
  BoundColumn
  | IgnoredAlias
  | EmptyMap
  | TransientFailure
  | UnreadableProbe
  | Refused
datatype Verdict = Missing | Stale | Bound | Ignored | Omitted
datatype Conversion = Converted | EmptyReRead | TransientProbe | DeterministicRefusal
datatype AddColumn = Added | AddEmptyReRead | TransientAlter | RefusedAlter
datatype Thrown =
  MissingColumn
  | StaleCache
  | WithCode(code: int)
  | NoCode
  | Wrapper(inner: Thrown)
datatype Category = RetriableF | FatalF | UnknownF
datatype Reaction = Stopped | Retried
datatype WorkerState = Alive | Dead
datatype QueueState = HasRoom | Full
datatype Enqueue = Enqueued | Failed | Waiting | Hung

// DBMetadata.getColumnDefaultKindOrThrow: a null kind means the query SUCCEEDED
// with no row; a query that threw is a different answer.
function StrictProbe(k: Kind): Probe
{
  match k
  case Alias => Answered("ALIAS")
  case Materialized => Answered("MATERIALIZED")
  case Writable => Answered("DEFAULT")
  case Absent => NoRow
  case Unreadable => Threw
}

// The lenient getColumnDefaultKind, kept for diagnostic callers.
function LenientProbe(k: Kind): OptStr
{
  match k
  case Alias => SomeS("ALIAS")
  case Materialized => SomeS("MATERIALIZED")
  case Writable => SomeS("DEFAULT")
  case Absent => NoneS
  case Unreadable => NoneS
}

// The strict probe keeps "absent" and "could not answer" apart.
lemma StrictProbeKeepsUnknownDistinct()
  ensures StrictProbe(Absent) != StrictProbe(Unreadable)
{}

lemma StrictProbeAbsentIsNoRow()
  ensures StrictProbe(Absent) == NoRow
{}

// The pre-fix collapse this change removes, pinned so it cannot return unnoticed.
lemma LenientProbeCollapsedFailureIntoAbsence()
  ensures LenientProbe(Unreadable) == LenientProbe(Absent)
{}

// GroupInsertQueryWithBatchRecords.refreshIfRecordHasUnknownColumn, reduced to its
// decision: a positive refusal is terminal, everything inconclusive is retriable.
function Decide(e: Evidence): Verdict
{
  match e
  case BoundColumn => Bound
  case IgnoredAlias => Ignored
  case EmptyMap => Stale
  case TransientFailure => Stale
  case UnreadableProbe => Stale
  case Refused => Missing
}

// The pre-fix decision: a column the re-read still lacked was omitted from the INSERT.
function DecideBefore(e: Evidence): Verdict
{
  match e
  case Refused => Omitted
  case _ => Decide(e)
}

lemma RefusedIsTerminal()
  ensures Decide(Refused) == Missing
{}

lemma AliasIsIgnored()
  ensures Decide(IgnoredAlias) == Ignored
{}

lemma UnreadableProbeIsRetried()
  ensures Decide(UnreadableProbe) == Stale
{}

lemma EmptyMapIsRetried()
  ensures Decide(EmptyMap) == Stale
{}

lemma TransientFailureIsRetried()
  ensures Decide(TransientFailure) == Stale
{}

// The whole decision: the batch fails iff the catalog positively refused the column.
lemma FailsIffRefused(e: Evidence)
  ensures (Decide(e) == Missing) <==> (e == Refused)
{
  match e {
    case BoundColumn => {}
    case IgnoredAlias => {}
    case EmptyMap => {}
    case TransientFailure => {}
    case UnreadableProbe => {}
    case Refused => {}
  }
}

// The MATERIALIZED -> DEFAULT conversion.
function MaterializedEvidence(c: Conversion): Evidence
{
  match c
  case Converted => BoundColumn
  case EmptyReRead => EmptyMap
  case TransientProbe => TransientFailure
  case DeterministicRefusal => Refused
}

lemma MaterializedConvertedIsBound()
  ensures Decide(MaterializedEvidence(Converted)) == Bound
{}

lemma MaterializedTransientIsRetried()
  ensures Decide(MaterializedEvidence(TransientProbe)) == Stale
{}

lemma MaterializedRefusalIsTerminal()
  ensures Decide(MaterializedEvidence(DeterministicRefusal)) == Missing
{}

lemma MaterializedEmptyReReadIsRetried()
  ensures Decide(MaterializedEvidence(EmptyReRead)) == Stale
{}

// The automatic ADD COLUMN, when schema.evolution=true allows it.
function AbsentEvidence(a: AddColumn): Evidence
{
  match a
  case Added => BoundColumn
  case AddEmptyReRead => EmptyMap
  case TransientAlter => TransientFailure
  case RefusedAlter => Refused
}

// schema.evolution changes the remedy ATTEMPTED, never the verdict.
lemma SchemaEvolutionChangesTheRemedyNotTheVerdict()
  ensures Decide(AbsentEvidence(RefusedAlter)) == Missing
{}

lemma SchemaEvolutionAddedIsBound()
  ensures Decide(AbsentEvidence(Added)) == Bound
{}

lemma SchemaEvolutionTimeoutIsRetried()
  ensures Decide(AbsentEvidence(TransientAlter)) == Stale
{}

lemma SchemaEvolutionEmptyReReadIsRetried()
  ensures Decide(AbsentEvidence(AddEmptyReRead)) == Stale
{}

// A writable kind whose map still lacked the column: the re-read's outcome.
function WritableEvidence(c: Conversion): Evidence
{
  match c
  case Converted => BoundColumn
  case EmptyReRead => EmptyMap
  case _ => Refused
}

// default_kind decides which remedy exists; ALIAS is the one kind with no stored value.
function EvidenceForKind(k: Kind, c: Conversion): Evidence
{
  match k
  case Alias => IgnoredAlias
  case Materialized => MaterializedEvidence(c)
  case Writable => WritableEvidence(c)
  case Absent => Refused
  case Unreadable => UnreadableProbe
}

lemma AliasIsNeverTerminalNorRetried(c: Conversion)
  ensures Decide(EvidenceForKind(Alias, c)) == Ignored
{
  match c {
    case Converted => {}
    case EmptyReRead => {}
    case TransientProbe => {}
    case DeterministicRefusal => {}
  }
}

// ALIAS and MATERIALIZED are not interchangeable even though the writable map
// excludes both: one is ignored, the other is enforced.
lemma AliasAndMaterializedDiffer()
  ensures Decide(EvidenceForKind(Alias, DeterministicRefusal))
        != Decide(EvidenceForKind(Materialized, DeterministicRefusal))
{}

lemma UnreadableCatalogIsAlwaysRetried(c: Conversion)
  ensures Decide(EvidenceForKind(Unreadable, c)) == Stale
{
  match c {
    case Converted => {}
    case EmptyReRead => {}
    case TransientProbe => {}
    case DeterministicRefusal => {}
  }
}

// ---------------------------------------------------------------------------
// The classification, over a cause chain.
// ---------------------------------------------------------------------------

// ClickHouseErrorClassifier.hasTerminalCause, after the registration.
function HasTerminalCause(t: Thrown): bool
{
  match t
  case MissingColumn => true
  case StaleCache => false
  case WithCode(_) => false
  case NoCode => false
  case Wrapper(inner) => HasTerminalCause(inner)
}

// ... and before it, when the missing column was not a registered terminal type.
function HasTerminalCauseBefore(t: Thrown): bool
{
  match t
  case MissingColumn => false
  case StaleCache => false
  case WithCode(_) => false
  case NoCode => false
  case Wrapper(inner) => HasTerminalCauseBefore(inner)
}

// extractErrorCode: the first parseable code in the chain, -1 when there is none.
function CodeOf(t: Thrown): int
{
  match t
  case WithCode(c) => c
  case Wrapper(inner) => CodeOf(inner)
  case _ => -1
}

// FATAL_ERROR_CODES, as classify uses it.
function InFatalSet(c: int): bool
{
  c == 516 || c == 497 || c == 50 || c == 53 || c == 60 || c == 81 || c == 16 ||
  c == 396 || c == 27 || c == 33 || c == 69 || c == 349
}

// classify: a terminal type anywhere wins, then a missing code is UNKNOWN, then the
// code set, else RETRIABLE.
function ClassifyWith(terminal: bool, code: int): Category
{
  if terminal then FatalF
  else if code < 0 then UnknownF
  else if InFatalSet(code) then FatalF
  else RetriableF
}

function Classify(t: Thrown): Category
{
  ClassifyWith(HasTerminalCause(t), CodeOf(t))
}

function ClassifyBefore(t: Thrown): Category
{
  ClassifyWith(HasTerminalCauseBefore(t), CodeOf(t))
}

lemma MissingColumnIsFatal()
  ensures Classify(MissingColumn) == FatalF
{}

lemma WrapperDoesNotHideTheReason()
  ensures Classify(Wrapper(MissingColumn)) == FatalF
{}

lemma NestedWrappersDoNotHideTheReason()
  ensures Classify(Wrapper(Wrapper(Wrapper(MissingColumn)))) == FatalF
{}

// The wrapper the single-threaded writer adds is transparent, so the two engines
// classify the same failure identically.
lemma WrapperIsTransparent(t: Thrown)
  ensures Classify(Wrapper(t)) == Classify(t)
{
  match t {
    case MissingColumn => {}
    case StaleCache => {}
    case WithCode(c) => {}
    case NoCode => {}
    case Wrapper(_) => {}
  }
}

// StaleSchemaCacheException is retriable BY DESIGN: it means the metadata was
// inconclusive, not that the target is wrong.
lemma StaleCacheIsNotFatal()
  ensures Classify(StaleCache) != FatalF
{}

// Non-widening: a wrapper with no terminal cause and no code is still UNKNOWN.
lemma PlainWrapperStaysUnknown()
  ensures Classify(Wrapper(NoCode)) == UnknownF
{}

// An ordinary server code is classified by the code, exactly as before.
lemma OrdinaryCodeIsUnchanged()
  ensures Classify(Wrapper(WithCode(202))) == RetriableF
{}

// The pre-fix classifier filed the missing column under UNKNOWN, so its worker
// retried a condition only a schema change can settle.
lemma BeforeClassifiedMissingColumnUnknown()
  ensures ClassifyBefore(MissingColumn) == UnknownF
{}

function React(c: Category): Reaction
{
  if c == FatalF then Stopped else Retried
}

function ReactRouting(t: Thrown): Reaction
{
  React(Classify(t))
}

function ReactSingleThreaded(t: Thrown): Reaction
{
  React(Classify(Wrapper(t)))
}

// The engine's wrapping does not change whether the task stops.
lemma EngineDoesNotChangeTheVerdict(t: Thrown)
  ensures ReactRouting(t) == ReactSingleThreaded(t)
{
  WrapperIsTransparent(t);
}

lemma RoutingStopsOnAMissingColumn()
  ensures ReactRouting(MissingColumn) == Stopped
{}

lemma SingleThreadedStopsOnAMissingColumn()
  ensures ReactSingleThreaded(MissingColumn) == Stopped
{}

// A retriable failure never stops a worker, so a metadata blip cannot falsely
// terminate a healthy connector.
lemma StaleCacheNeverStopsAWorker()
  ensures ReactRouting(StaleCache) == Retried
  ensures ReactSingleThreaded(StaleCache) == Retried
{}

// The whole batch outcome, at the granularity offsets care about.
datatype Outcome = Outcome(verdict: Verdict, written: bool, reaction: Reaction, acknowledged: nat)

function Run(e: Evidence): Outcome
{
  match Decide(e)
  case Missing => Outcome(Missing, false, Stopped, 0)
  case Stale => Outcome(Stale, false, Retried, 0)
  case Bound => Outcome(Bound, true, Retried, 1)
  case Ignored => Outcome(Ignored, true, Retried, 1)
  case Omitted => Outcome(Omitted, true, Retried, 1)
}

lemma RefusedStopsAndAcknowledgesNothing()
  ensures Run(Refused).reaction == Stopped
  ensures Run(Refused).written == false
  ensures Run(Refused).acknowledged == 0
{}

lemma TransientRetriesAndAcknowledgesNothing()
  ensures Run(TransientFailure).reaction == Retried
  ensures Run(TransientFailure).written == false
  ensures Run(TransientFailure).acknowledged == 0
{}

// Nothing that failed is ever acknowledged: the offset never leads the writes.
lemma FailuresAcknowledgeNothing(e: Evidence)
  requires Decide(e) != Bound && Decide(e) != Ignored
  ensures Run(e).acknowledged == 0
{
  match e {
    case BoundColumn => {}
    case IgnoredAlias => {}
    case EmptyMap => {}
    case TransientFailure => {}
    case UnreadableProbe => {}
    case Refused => {}
  }
}

// ---------------------------------------------------------------------------
// No partial-shard split-brain.
// ---------------------------------------------------------------------------

// One shard's reaction: the only inputs are the catalog evidence and the
// classifier's verdict, so nothing about the shard enters the decision.
function ShardReaction(shardIndex: nat, e: Evidence): Reaction
{
  Run(e).reaction
}

// Two shards of one table, given the same catalog answer, react identically.
lemma ShardsNeverDisagree(s: nat, t: nat, e: Evidence)
  ensures ShardReaction(s, e) == ShardReaction(t, e)
{}

// ... so a positively absent column stops EVERY shard, and no shard advances past
// the row.
lemma EveryShardStopsOnAProvenRefusal(s: nat)
  ensures ShardReaction(s, Refused) == Stopped
{}

// Before this change the same evidence produced a written row with the source value
// dropped: matching row counts, silent divergence.
lemma BeforeWroteTheValueItDropped()
  ensures DecideBefore(Refused) == Omitted
{}

// The change is exactly the refusal, and nothing else.
lemma ChangeIsExactlyTheRefusal()
  ensures Decide(Refused) != DecideBefore(Refused)
{}

lemma ChangeTouchesNothingElse(e: Evidence)
  requires e != Refused
  ensures Decide(e) == DecideBefore(e)
{
  match e {
    case BoundColumn => {}
    case IgnoredAlias => {}
    case EmptyMap => {}
    case TransientFailure => {}
    case UnreadableProbe => {}
    case Refused => {}
  }
}

// ---------------------------------------------------------------------------
// FM-01.05-4: the handoff to a worker that has died.
// ---------------------------------------------------------------------------

// DebeziumChangeEventCapture.enqueueWithWorkerLivenessCheck: failIfWorkerDied before
// the first wait, then a bounded offer, then the check again between every wait.
function EnqueueFixed(w: WorkerState, q: QueueState, freed: bool): Enqueue
{
  match w
  case Dead => Failed
  case Alive =>
    match q
    case HasRoom => Enqueued
    case Full => if freed then Enqueued else Waiting
}

// The LinkedBlockingQueue.put this replaces: no timeout, no liveness check.
function EnqueueBefore(w: WorkerState, q: QueueState): Enqueue
{
  match q
  case HasRoom => Enqueued
  case Full => Hung
}

lemma DeadWorkerFullQueueFailsPromptly()
  ensures EnqueueFixed(Dead, Full, false) == Failed
{}

// The put it replaces hangs in exactly that state: the permanent stall of FM-01.05-4.
lemma PutHungOnTheSameState()
  ensures EnqueueBefore(Dead, Full) == Hung
{}

lemma DeadWorkerAlwaysFails(q: QueueState, freed: bool)
  ensures EnqueueFixed(Dead, q, freed) == Failed
{
  match q {
    case HasRoom => {}
    case Full => {}
  }
}

// The fixed handoff never hangs, in any state.
lemma TheFixedHandoffNeverHangs(w: WorkerState, q: QueueState, freed: bool)
  ensures EnqueueFixed(w, q, freed) != Hung
{
  match w {
    case Dead => {}
    case Alive =>
      match q {
        case HasRoom => {}
        case Full => {}
      }
  }
}

// A dead worker's queue WITH room was not a safe handoff either: the old put
// accepted a group for a worker that can never drain it.
lemma DeadWorkerWithRoomWasSilentlyAccepted()
  ensures EnqueueBefore(Dead, HasRoom) == Enqueued
  ensures EnqueueFixed(Dead, HasRoom, false) == Failed
{}

lemma LiveWorkerWithRoomTakesTheGroup()
  ensures EnqueueFixed(Alive, HasRoom, false) == Enqueued
{}

// A live worker whose slot frees during a bounded wait takes the group: the wait is
// the same backpressure as before, not a failure.
lemma LiveWorkerThatDrainsTakesTheGroup()
  ensures EnqueueFixed(Alive, Full, true) == Enqueued
{}

// The only state that keeps waiting is a LIVE worker with a full queue and no free
// slot yet.
lemma OnlyALiveWorkerWaits()
  ensures EnqueueFixed(Alive, Full, false) == Waiting
  ensures EnqueueFixed(Dead, Full, false) != Waiting
{}
