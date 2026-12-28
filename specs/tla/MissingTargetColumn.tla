---------------------------- MODULE MissingTargetColumn ----------------------------
(***************************************************************************)
(* spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/batch/GroupInsertQueryWithBatchRecords.java::refreshIfRecordHasUnknownColumn *)
(* spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/DBMetadata.java::getColumnDefaultKindOrThrow *)
(* spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/DBMetadata.java::getColumnDefaultKind *)
(* spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/DBMetadata.java::makeColumnWritableOrThrow *)
(* spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/operations/ClickHouseAlterTable.java::alterTable *)
(* spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/batch/MissingTargetColumnException.java::MissingTargetColumnException *)
(* spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/common/ClickHouseErrorClassifier.java::classify *)
(* spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/executor/ClickHouseBatchRunnable.java::processRecordsByTopic *)
(* spec-for: sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/cdc/DebeziumChangeEventCapture.java::enqueueWithWorkerLivenessCheck *)
(* request: separate "the column is positively absent" from "the catalog *)
(*          could not answer", so a schema defect stops once and a     *)
(*          metadata blip keeps retrying.                              *)
(* spec: specs/08-schema-catalog/04-column-writability-enforcement.md, *)
(*       3.1-3.4                                                       *)
(* spec: specs/01-cdc-engine/05-batch-buffering-handoff.md, FM-01.05-4 *)
(*                                                                         *)
(* The property in words. A source column the writable map lacks is        *)
(* produced by four states: it is ALIAS, it is MATERIALIZED, it is plainly *)
(* absent, or the catalog could not be read. Only the third can never     *)
(* settle by retrying, and a null `default_kind` does not say which one   *)
(* happened. So the strict probe answers three values; both collapse      *)
(* directions are wrong -- absence for an unreadable catalog stops a      *)
(* healthy connector on a blip, and "could not answer" read as presence   *)
(* restores the unbounded retry this change removes.                      *)
(*                                                                         *)
(* This is a BEHAVIOURAL model, the half the pure-function proofs in       *)
(* specs/lean and specs/dafny cannot state: the state is a sequence of     *)
(* batch attempts across a table whose column is absent, ALIAS,           *)
(* MATERIALIZED or unreadable, so it can show that a refusal always       *)
(* stops, that nothing it refuses is ever acknowledged, that every shard  *)
(* reaches the same decision (no partial-shard split-brain), and that the *)
(* handoff to a worker -- which may die mid-wait -- always finishes       *)
(* instead of hanging.                                                    *)
(*                                                                         *)
(* TLC checks it inside the bound Attempts = 4, Shards = 3.               *)
(***************************************************************************)
EXTENDS Integers, Sequences, FiniteSets

CONSTANTS Attempts, Shards

Kinds == {"alias", "materialized", "writable", "absent", "unreadable"}

\* The remedy outcome the catalog reported alongside the kind. For a
\* MATERIALIZED column it is the conversion; for an absent column with
\* schema.evolution it is the ADD COLUMN; for a writable kind it is the
\* re-read of the map.
Outcomes == {"converted", "emptyReRead", "transientProbe", "deterministicRefusal",
             "added", "addEmptyReRead", "transientAlter", "refusedAlter"}

\* One attempt's catalog answer: the kind, the remedy outcome, and whether
\* schema.evolution is enabled for this connector.
Record(k, o, ev) == <<k, o, ev>>

\* DBMetadata.getColumnDefaultKindOrThrow: a null kind means the query
\* SUCCEEDED with no row; a query that threw is a different answer.
Probe(k) == IF k = "absent" THEN "noRow"
            ELSE IF k = "unreadable" THEN "threw"
            ELSE "answered"

\* The strict probe keeps "absent" and "could not answer" apart; the lenient
\* getColumnDefaultKind collapsed both into null, and that collapse is the
\* defect this change removes.
StrictProbeSeparatesUnknown == Probe("absent") # Probe("unreadable")

MatEvidence(o) == CASE o = "converted" -> "boundColumn"
                     [] o = "emptyReRead" -> "emptyMap"
                     [] o = "transientProbe" -> "transientFailure"
                     [] OTHER -> "refused"

AddEvidence(o) == CASE o = "added" -> "boundColumn"
                     [] o = "addEmptyReRead" -> "emptyMap"
                     [] o = "transientAlter" -> "transientFailure"
                     [] OTHER -> "refused"

\* The evidence GroupInsertQueryWithBatchRecords.refreshIfRecordHasUnknownColumn
\* has when it decides. default_kind picks the remedy; ALIAS has none.
Evidence(rec) ==
  LET k == rec[1] o == rec[2] ev == rec[3] IN
  CASE k = "alias" -> "ignoredAlias"
    [] k = "materialized" -> MatEvidence(o)
    [] k = "writable" -> CASE o = "converted" -> "boundColumn"
                            [] o = "emptyReRead" -> "emptyMap"
                            [] OTHER -> "refused"
    [] k = "absent" -> IF ev THEN AddEvidence(o) ELSE "refused"
    [] OTHER -> "unreadableProbe"

\* The batch's decision: a positive refusal is terminal, everything
\* inconclusive is retried.
Decide(e) == IF e = "refused" THEN "stop" ELSE "retry"

\* The pre-fix decision: a column the re-read still lacked was omitted from
\* the INSERT and the row written with the source value silently lost.
DecideBefore(e) == IF e = "refused" THEN "omit" ELSE Decide(e)

\* Whether the attempt wrote the row, and therefore whether it may be
\* acknowledged. `ignored` is an ALIAS: the row is written, no column of the
\* replica stores a value for it, and no divergence is possible.
Written(e) == e \in {"boundColumn", "ignoredAlias"}

\* Whether the PRE-FIX code wrote the row. It never stopped, so it wrote the row
\* in every state; for a refused column the value was dropped from the INSERT
\* while the row and its offset still went through -- the silent divergence.
WrittenBefore(e) == IF e = "refused" THEN TRUE ELSE Written(e)

\* The catalogs explored: a column absent (with evolution off, refused by the
\* ALTER, transient then added, and an empty re-read), ALIAS, MATERIALIZED
\* (converted, refused, transient), an unreadable catalog followed by a
\* writable one, and the all-writable case.
Catalogs ==
  { [i \in 0..Attempts - 1 |-> Record("absent", "converted", FALSE)],
    [i \in 0..Attempts - 1 |-> Record("absent", "refusedAlter", TRUE)],
    [i \in 0..Attempts - 1 |->
        IF i = 0 THEN Record("absent", "transientAlter", TRUE)
        ELSE Record("absent", "added", TRUE)],
    [i \in 0..Attempts - 1 |-> Record("absent", "addEmptyReRead", TRUE)],
    [i \in 0..Attempts - 1 |-> Record("alias", "converted", FALSE)],
    [i \in 0..Attempts - 1 |-> Record("materialized", "converted", FALSE)],
    [i \in 0..Attempts - 1 |-> Record("materialized", "deterministicRefusal", FALSE)],
    [i \in 0..Attempts - 1 |-> Record("materialized", "transientProbe", FALSE)],
    [i \in 0..Attempts - 1 |->
        IF i = 0 THEN Record("unreadable", "converted", FALSE)
        ELSE Record("writable", "converted", FALSE)],
    [i \in 0..Attempts - 1 |-> Record("writable", "emptyReRead", FALSE)],
    [i \in 0..Attempts - 1 |-> Record("writable", "converted", FALSE)] }

\* ---------------------------------------------------------------------------
\* FM-01.05-4 as a pure function pair: the `put` this change replaces, and the
\* bounded enqueue that replaces it.
\* ---------------------------------------------------------------------------

\* `LinkedBlockingQueue.put`: no timeout, and no liveness check of any kind, so
\* a full queue owned by a dead worker is a permanent wait.
PutBefore(w, q) == IF q = "full" THEN "hung" ELSE "enqueued"

\* `DebeziumChangeEventCapture.enqueueWithWorkerLivenessCheck`: the liveness
\* check runs before the first bounded wait and between every later one, so a
\* dead worker is reported instead of waited on.
EnqueueAfter(w, q) == IF w = "dead" THEN "failed"
                      ELSE IF q = "room" THEN "enqueued"
                      ELSE "waiting"

\* The queue state at the moment the producer arrives, and the state of the
\* worker that owns it.
QueueStates == {"room", "full"}
WorkerStates == {"alive", "dead"}

VARIABLES accepted, catalog, acknowledged, worker, slotFree, handoff, queued

vars == <<accepted, catalog, acknowledged, worker, slotFree, handoff, queued>>

\* The batch sequence and its offset. A handoff action never touches them: the
\* two halves of the model are independent, which is what lets the enqueue
\* argument be read on its own -- and naming them here is also what makes every
\* handoff action total, so TLC never sees a variable it cannot assign.
batchVars == <<accepted, acknowledged, catalog>>

Init == /\ accepted = <<>>
        /\ catalog \in Catalogs
        /\ acknowledged = 0
        /\ worker = "alive"
        /\ slotFree \in BOOLEAN
        /\ handoff = "pending"
        /\ queued = FALSE

\* One batch attempt, `i` = the index just consumed. Each entry records the
\* decision and whether the attempt wrote the row.
BatchStep == \E i \in 0..Attempts - 1 :
              /\ Len(accepted) = i
              /\ accepted' =
                   Append(accepted,
                          <<Decide(Evidence(catalog[i])),
                            Written(Evidence(catalog[i]))>>)
              /\ acknowledged' = acknowledged +
                   (IF Written(Evidence(catalog[i])) THEN 1 ELSE 0)
              /\ UNCHANGED <<catalog, worker, slotFree, handoff, queued>>

\* The handoff, one bounded step at a time. A dead worker never receives the
\* group, and a wait exists only while the worker is alive.
HandoffStep ==
  \/ /\ handoff = "pending"
     /\ worker = "dead"
     /\ handoff' = "failed"
     /\ UNCHANGED <<worker, slotFree, queued>>
     /\ UNCHANGED batchVars
  \/ /\ handoff = "pending"
     /\ worker = "alive" /\ slotFree
     /\ handoff' = "enqueued"
     /\ queued' = TRUE
     /\ UNCHANGED <<worker, slotFree>>
     /\ UNCHANGED batchVars
  \/ /\ handoff = "pending"
     /\ worker = "alive" /\ ~slotFree
     /\ handoff' = "waiting"          \* the FIRST bounded wait
     /\ UNCHANGED <<worker, slotFree, queued>>
     /\ UNCHANGED batchVars
  \/ /\ handoff = "waiting"
     /\ worker = "dead"
     /\ handoff' = "failed"           \* the liveness check BETWEEN waits
     /\ UNCHANGED <<worker, slotFree, queued>>
     /\ UNCHANGED batchVars
  \/ /\ handoff = "waiting"
     /\ worker = "alive" /\ slotFree
     /\ handoff' = "enqueued"         \* a later bounded offer succeeded
     /\ queued' = TRUE
     /\ UNCHANGED <<worker, slotFree>>
     /\ UNCHANGED batchVars

\* The environment. A worker may die, and a consumer may free a slot. Both
\* are modelled only while the handoff has not completed: a worker that dies
\* AFTER the group is enqueued is a different failure, caught by the
\* dead-worker check at the next handoff.
Die == /\ worker = "alive"
       /\ handoff \in {"pending", "waiting"}
       /\ worker' = "dead"
       /\ UNCHANGED <<slotFree, handoff, queued>>
       /\ UNCHANGED batchVars

Free == /\ handoff = "waiting"
        /\ ~slotFree
        /\ slotFree' = TRUE
        /\ UNCHANGED <<worker, handoff, queued>>
        /\ UNCHANGED batchVars

Next == \/ BatchStep
        \/ HandoffStep
        \/ Die
        \/ Free
        \/ UNCHANGED vars

\* WF on Free and on HandoffStep is what makes HandoffCompletes non-vacuous: a
\* worker that stays alive has a consumer that eventually frees a slot, and a
\* worker that dies is then observed to have died. There is deliberately NO
\* fairness on Die -- the behaviour in which the worker never dies is the one
\* the fix must also handle, and it ends in the enqueued state.
Spec == Init /\ [][Next]_vars /\ WF_vars(Free) /\ WF_vars(HandoffStep)

\* ---------------------------------------------------------------------------
\* Invariants
\* ---------------------------------------------------------------------------
TypeOK == /\ Len(accepted) \in 0..Attempts
          /\ \A i \in 1..Len(accepted) : accepted[i][1] \in {"stop", "retry"}
          /\ \A i \in 1..Len(accepted) : accepted[i][2] \in BOOLEAN
          /\ acknowledged \in 0..Attempts
          /\ \A i \in 0..Attempts - 1 : catalog[i][1] \in Kinds
          /\ \A i \in 0..Attempts - 1 : catalog[i][2] \in Outcomes
          /\ \A i \in 0..Attempts - 1 : catalog[i][3] \in BOOLEAN
          /\ worker \in WorkerStates
          /\ slotFree \in BOOLEAN
          /\ handoff \in {"pending", "waiting", "enqueued", "failed"}
          /\ queued \in BOOLEAN

\* Section 3.1: the strict probe keeps "no row" and "the query threw" apart,
\* which is what makes the two failure kinds separable at all.
StrictProbeKeepsUnknownDistinct == StrictProbeSeparatesUnknown

\* Section 3.3: a stop happens only on a positive refusal, and a positive
\* refusal always stops. Recorded per attempt as it is consumed.
StopIffRefused == \A i \in 1..Len(accepted) :
    (accepted[i][1] = "stop") <=> (Evidence(catalog[i - 1]) = "refused")

\* ALIAS is never terminal: it has no stored value that can diverge.
AliasNeverStops == \A i \in 0..Attempts - 1 :
    catalog[i][1] = "alias" => Decide(Evidence(catalog[i])) = "retry"

\* A catalog probe that threw says nothing about the column (section 3.1).
UnreadableNeverStops == \A i \in 0..Attempts - 1 :
    catalog[i][1] = "unreadable" => Decide(Evidence(catalog[i])) = "retry"

\* An empty re-read is not an answer, whatever produced it.
EmptyMapNeverStops == \A i \in 0..Attempts - 1 :
    Evidence(catalog[i]) = "emptyMap" => Decide(Evidence(catalog[i])) = "retry"

\* A MATERIALIZED column whose conversion did not answer is retriable.
MaterializedTransientNeverStops == \A i \in 0..Attempts - 1 :
    /\ catalog[i][1] = "materialized"
    /\ catalog[i][2] = "transientProbe"
    => Decide(Evidence(catalog[i])) = "retry"

\* Section 3.3: the offset never leads the writes. Only an attempt that wrote
\* the row is acknowledged, and an attempt never acknowledges more than one
\* unit.
AcknowledgedOnlyWritten ==
    acknowledged = Cardinality({ i \in 0..Len(accepted) - 1 : accepted[i + 1][2] })

\* Nothing a refusal produced is ever acknowledged, and a refusal is never
\* retried: it stops the task instead.
NothingAcknowledgedForARefusal == \A i \in 1..Len(accepted) :
    Evidence(catalog[i - 1]) = "refused" =>
      /\ accepted[i][1] = "stop"
      /\ accepted[i][2] = FALSE

\* The old decision never stopped on any of these catalogs: a refused column
\* was omitted and the row written without the source value.
BeforeNeverStops == \A i \in 0..Attempts - 1 :
    DecideBefore(Evidence(catalog[i])) # "stop"

\* ... and because that omission still WROTE the row, the offset advanced past
\* a source value that was never stored: matching row counts, silent divergence.
BeforeWroteTheOmittedRow == \A i \in 0..Attempts - 1 :
    DecideBefore(Evidence(catalog[i])) = "omit"
      => WrittenBefore(Evidence(catalog[i]))

\* The two decisions differ exactly on a positive refusal, and nowhere else.
ChangeIsExactlyTheRefusal == \A i \in 0..Attempts - 1 :
    (Decide(Evidence(catalog[i])) # DecideBefore(Evidence(catalog[i])))
      = (Evidence(catalog[i]) = "refused")

\* The change removes an acknowledgement: the refused attempt used to advance
\* the offset and no longer does.
ChangeRemovesAnAcknowledgement == \A i \in 0..Attempts - 1 :
    Evidence(catalog[i]) = "refused"
      => WrittenBefore(Evidence(catalog[i])) /\ ~Written(Evidence(catalog[i]))

\* No partial-shard split-brain: one table's shards are decided from the
\* catalog answer alone, so every shard reaches the same decision.
ShardDecide(s, rec) == Decide(Evidence(rec))

ShardsAgree == \A i \in 0..Attempts - 1 : \A s, t \in 0..Shards - 1 :
    ShardDecide(s, catalog[i]) = ShardDecide(t, catalog[i])

\* ... so a positively refused column stops every shard of the table.
EveryShardStopsOnARefusal == \A i \in 0..Attempts - 1 :
    Evidence(catalog[i]) = "refused" =>
      \A s \in 0..Shards - 1 : ShardDecide(s, catalog[i]) = "stop"

\* FM-01.05-4. The group is in the queue exactly when the handoff completed by
\* enqueueing it -- a failed handoff leaves the queue untouched.
QueuedIffEnqueued == queued <=> (handoff = "enqueued")

\* ... and consequently nothing is ever queued for a worker that has died.
NothingQueuedForADeadWorker == worker = "dead" => ~queued

\* The enqueue that replaces `put` never takes the hung state, in ANY state of
\* the worker and the queue.
AfterNeverHangs == \A w \in WorkerStates, q \in QueueStates :
    EnqueueAfter(w, q) # "hung"

\* A dead worker is reported whatever the queue state -- the liveness check is
\* not conditional on the queue being full.
AfterFailsADeadWorkerWhateverTheQueue == \A q \in QueueStates :
    EnqueueAfter("dead", q) = "failed"

\* A live worker is either given the group or waits one more bounded slice;
\* the backpressure itself is unchanged.
LiveWorkerBackpressureUnchanged ==
    /\ EnqueueAfter("alive", "room") = "enqueued"
    /\ EnqueueAfter("alive", "full") = "waiting"

\* The pre-fix `put` hung in exactly the state the fix reports, and silently
\* accepted a group for a dead worker whenever the queue had room.
BeforePutHungOnADeadWorkersFullQueue == PutBefore("dead", "full") = "hung"

BeforePutAcceptedADeadWorkersQueueWithRoom ==
    PutBefore("dead", "room") = "enqueued"

\* ... so the two differ on BOTH queue states, not only the full one.
ChangeCoversBothQueueStates ==
    \A q \in QueueStates : PutBefore("dead", q) # EnqueueAfter("dead", q)

\* ---------------------------------------------------------------------------
\* Liveness (FM-01.05-4): the handoff always finishes
\* ---------------------------------------------------------------------------
HandoffCompletes == (handoff \in {"pending", "waiting"})
                     ~> (handoff \in {"enqueued", "failed"})

=============================================================================
