"""Property tests for the column-writability decision, its classification and the
worker-liveness handoff.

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

The property in words. A source column the writable map lacks is produced by four
states of the world: it is ALIAS, it is MATERIALIZED, it is plainly absent, or the
catalog could not be read. Only the third can never settle by retrying, and a
`default_kind` of null does not say which one happened. So the strict probe answers
three values; both collapse directions are wrong -- absence for an unreadable catalog
stops a healthy connector on a blip, and "could not answer" read as presence restores
the unbounded retry this change removes.

The new exception carries no `Code: NNN`, so code extraction alone files it UNKNOWN
and UNKNOWN is retried. Registering the type makes it FATAL, and the registration must
reach it through the wrapper the single-threaded engine adds without widening into
"every batch failure stops the connector". The enqueue that hands a group to a worker
must also look at that worker: `LinkedBlockingQueue.put` has no timeout, so a full
queue owned by a worker whose scheduled task died is a permanent, silent stall.

This is a MODEL of the three decisions, not the Java artifact itself: that artifact is
a JVM build needing a Maven toolchain and the ClickHouse client jar, so the properties
run against a faithful Python transcription of the Java logic rather than against the
compiled connector. The model is pinned to the Java three ways -- by
`test_vectors_asserted_by_the_java_unit_tests`, which repeats the exact tuples
`ClickHouseErrorClassifierFailureModesTest` and `MissingTargetColumnEngineTest` assert
against the real code; by `FATAL_ERROR_CODES`, copied verbatim from
`ClickHouseErrorClassifier`; and by `TERMINAL_EXCEPTION_TYPES`, copied from the same
class. The `test_the_modelled_java_sources_still_exist` check fails loudly if one of
the modelled sources is renamed or deleted.

Run: `pytest specs/hypothesis/test_missing_target_column.py`
"""

from __future__ import annotations

from dataclasses import dataclass
from enum import Enum
from pathlib import Path

from hypothesis import given, settings
from hypothesis import strategies as st

# One pinned profile for every property: derandomized and stateless, so a
# counterexample is reproducible and a run writes nothing into the source tree.
PROFILE = settings(derandomize=True, database=None, deadline=None, max_examples=150)

# The Java this model mirrors. `spec_binding` wants the path in code, not in the
# docstring above, and naming it here lets the check below fail loudly if one of
# these sources is renamed or deleted out from under the model.
JAVA_SOURCES = (
    "sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/batch/GroupInsertQueryWithBatchRecords.java",
    "sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/DBMetadata.java",
    "sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/operations/ClickHouseAlterTable.java",
    "sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/batch/MissingTargetColumnException.java",
    "sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/common/ClickHouseErrorClassifier.java",
    "sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/executor/ClickHouseBatchRunnable.java",
    "sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/executor/ClickHouseBatchWriter.java",
    "sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/cdc/DebeziumChangeEventCapture.java",
)


def test_the_modelled_java_sources_still_exist() -> None:
    """The model's subject: a rename here owes this spec an update."""
    root = Path(__file__).resolve().parents[2]
    missing = [p for p in JAVA_SOURCES if not (root / p).is_file()]
    assert not missing, f"modelled Java source(s) missing: {missing}"


# ---------------------------------------------------------------- the probe


class Kind(Enum):
    """`system.columns.default_kind` for one column, as the strict probe sees it."""

    ALIAS = "ALIAS"
    MATERIALIZED = "MATERIALIZED"
    WRITABLE = "DEFAULT"
    ABSENT = "absent"
    UNREADABLE = "unreadable"


class Probe(Enum):
    """DBMetadata.getColumnDefaultKindOrThrow: an answered kind, no row, or a throw."""

    ANSWERED = "answered"
    NO_ROW = "noRow"
    THREW = "threw"


def strict_probe(kind: Kind) -> Probe:
    """getColumnDefaultKindOrThrow. NO_ROW is the ONLY positive-absence answer."""
    if kind is Kind.ABSENT:
        return Probe.NO_ROW
    if kind is Kind.UNREADABLE:
        return Probe.THREW
    return Probe.ANSWERED


def lenient_probe(kind: Kind):
    """getColumnDefaultKind, kept for diagnostic callers: null for two outcomes."""
    if kind in (Kind.UNREADABLE, Kind.ABSENT):
        return None
    return kind.value


# --------------------------------------------------------- the batch decision


class Evidence(Enum):
    """One constructor per throw site `refreshIfRecordHasUnknownColumn` reaches."""

    BOUND_COLUMN = "boundColumn"
    IGNORED_ALIAS = "ignoredAlias"
    EMPTY_MAP = "emptyMap"
    TRANSIENT_FAILURE = "transientFailure"
    UNREADABLE_PROBE = "unreadableProbe"
    REFUSED = "refused"


class Verdict(Enum):
    MISSING = "missing"
    STALE = "stale"
    BOUND = "bound"
    IGNORED = "ignored"
    OMITTED = "omitted"


def decide(evidence: Evidence) -> Verdict:
    """refreshIfRecordHasUnknownColumn: a positive refusal is terminal, nothing else is."""
    return {
        Evidence.BOUND_COLUMN: Verdict.BOUND,
        Evidence.IGNORED_ALIAS: Verdict.IGNORED,
        Evidence.EMPTY_MAP: Verdict.STALE,
        Evidence.TRANSIENT_FAILURE: Verdict.STALE,
        Evidence.UNREADABLE_PROBE: Verdict.STALE,
        Evidence.REFUSED: Verdict.MISSING,
    }[evidence]


def decide_before(evidence: Evidence) -> Verdict:
    """The pre-fix decision: a still-missing column was omitted and the row written."""
    if evidence is Evidence.REFUSED:
        return Verdict.OMITTED
    return decide(evidence)


def written(evidence: Evidence) -> bool:
    """Whether the attempt wrote the row, and therefore whether it may acknowledge."""
    return decide(evidence) in (Verdict.BOUND, Verdict.IGNORED)


def written_before(evidence: Evidence) -> bool:
    """Whether the PRE-FIX code wrote the row.

    It did so in every state, because it never stopped. For a refused column that
    is the defect: the column was dropped from the INSERT while the row and its
    offset still went through, so the replica diverged with matching row counts.
    """
    if evidence is Evidence.REFUSED:
        return True
    return written(evidence)


class Conversion(Enum):
    """What `DBMetadata.makeColumnWritableOrThrow` produced."""

    CONVERTED = "converted"
    EMPTY_REREAD = "emptyReRead"
    TRANSIENT = "transientProbe"
    REFUSED = "deterministicRefusal"


class AddColumn(Enum):
    """What the automatic `ALTER TABLE ... ADD COLUMN` produced."""

    ADDED = "added"
    EMPTY_REREAD = "addEmptyReRead"
    TRANSIENT = "transientAlter"
    REFUSED = "refusedAlter"


MATERIALIZED_EVIDENCE = {
    Conversion.CONVERTED: Evidence.BOUND_COLUMN,
    Conversion.EMPTY_REREAD: Evidence.EMPTY_MAP,
    Conversion.TRANSIENT: Evidence.TRANSIENT_FAILURE,
    Conversion.REFUSED: Evidence.REFUSED,
}

ABSENT_EVIDENCE = {
    AddColumn.ADDED: Evidence.BOUND_COLUMN,
    AddColumn.EMPTY_REREAD: Evidence.EMPTY_MAP,
    AddColumn.TRANSIENT: Evidence.TRANSIENT_FAILURE,
    AddColumn.REFUSED: Evidence.REFUSED,
}


def evidence_for_kind(kind: Kind, conv: Conversion, add: AddColumn,
                      evolution: bool) -> Evidence:
    """`default_kind` picks the remedy; only an unanswered probe decides on its own."""
    if kind is Kind.ALIAS:
        return Evidence.IGNORED_ALIAS
    if kind is Kind.MATERIALIZED:
        return MATERIALIZED_EVIDENCE[conv]
    if kind is Kind.ABSENT:
        # With the knob off the absent column is refused without any ALTER; with
        # it on the ADD COLUMN's own outcome is the evidence.
        return ABSENT_EVIDENCE[add] if evolution else Evidence.REFUSED
    if kind is Kind.UNREADABLE:
        return Evidence.UNREADABLE_PROBE
    # A writable kind whose map still lacked the column: the re-read's outcome.
    if conv is Conversion.CONVERTED:
        return Evidence.BOUND_COLUMN
    if conv is Conversion.EMPTY_REREAD:
        return Evidence.EMPTY_MAP
    return Evidence.REFUSED


# ------------------------------------------------------- the classification


@dataclass(frozen=True)
class Link:
    """One exception in a cause chain: its simple class name and any `Code: NNN`."""

    type_name: str = "RuntimeException"
    code: int = -1


# TERMINAL_EXCEPTION_TYPES in ClickHouseErrorClassifier, by simple class name.
TERMINAL_EXCEPTION_TYPES = frozenset({
    "ValueOutOfRangeException",
    "BareReplacingMergeTreeDeleteRefusedException",
    "MissingTargetTableException",
    "MissingTargetColumnException",
})

MISSING_COLUMN = Link("MissingTargetColumnException")
STALE_CACHE = Link("StaleSchemaCacheException")

# FATAL_ERROR_CODES in ClickHouseErrorClassifier, copied verbatim.
FATAL_ERROR_CODES = frozenset({516, 497, 50, 53, 60, 81, 16, 396, 27, 33, 69, 349})


def classify(chain, terminal_types: frozenset = TERMINAL_EXCEPTION_TYPES) -> str:
    """ClickHouseErrorClassifier.classify over a cause chain (head first, root last).

    A terminal TYPE anywhere in the chain wins; otherwise the first parseable code
    decides; a chain carrying no code at all is UNKNOWN.
    """
    if any(link.type_name in terminal_types for link in chain):
        return "FATAL"
    for link in chain:
        if link.code >= 0:
            return "FATAL" if link.code in FATAL_ERROR_CODES else "RETRIABLE"
    return "UNKNOWN"


class Reaction(Enum):
    STOPPED = "stopped"
    RETRIED = "retried"


def react(category: str) -> Reaction:
    """processRecordsByTopic rethrows a FATAL cause; persistRecords wraps it first and
    the wrapper is transparent, so one function models both engines."""
    return Reaction.STOPPED if category == "FATAL" else Reaction.RETRIED


def thrown_for(evidence: Evidence) -> tuple:
    """The cause chain a verdict raises, or an empty one when the batch proceeds."""
    verdict = decide(evidence)
    if verdict is Verdict.MISSING:
        return (MISSING_COLUMN,)
    if verdict is Verdict.STALE:
        return (STALE_CACHE,)
    return ()


def run_batch(evidence: Evidence) -> dict:
    """One batch through the decision, the classifier and the worker's reaction."""
    return {
        "verdict": decide(evidence),
        "written": written(evidence),
        "acknowledged": 1 if written(evidence) else 0,
        "reaction": react(classify(thrown_for(evidence))),
    }


# ------------------------------------------------------ FM-01.05-4: the handoff


class Worker(Enum):
    ALIVE = "alive"
    DEAD = "dead"


class Queue(Enum):
    ROOM = "room"
    FULL = "full"


class Handoff(Enum):
    ENQUEUED = "enqueued"
    FAILED = "failed"
    WAITING = "waiting"
    HUNG = "hung"


def enqueue_after(worker: Worker, queue: Queue, freed: bool = False) -> Handoff:
    """enqueueWithWorkerLivenessCheck: a liveness check, then a BOUNDED offer."""
    if worker is Worker.DEAD:
        return Handoff.FAILED
    if queue is Queue.ROOM:
        return Handoff.ENQUEUED
    return Handoff.ENQUEUED if freed else Handoff.WAITING


def enqueue_before(worker: Worker, queue: Queue) -> Handoff:
    """LinkedBlockingQueue.put: no timeout, and no liveness check at all."""
    del worker
    return Handoff.ENQUEUED if queue is Queue.ROOM else Handoff.HUNG


# --------------------------------------------------------------- strategies


# Codes a wrapper may carry. The two sets differ because a code is consulted only
# when no terminal type is in the chain: a 497 wrapper makes an otherwise
# retriable chain FATAL under the pre-existing code rule, which is not what the
# terminal-type properties below are about.
NON_FATAL_CODES = [-1, 202, 159, 241]


@st.composite
def _wrapped(draw, leaf, codes, max_depth: int = 4):
    """0..max_depth plain wrappers around ONE given leaf exception.

    The wrappers carry a non-terminal type and a code from `codes`, so the
    properties below run over chains rather than over single throws.
    """
    depth = draw(st.integers(min_value=0, max_value=max_depth))
    wrappers = draw(st.lists(
        st.builds(Link,
                  type_name=st.just("BatchPersistenceException"),
                  code=st.sampled_from(codes)),
        min_size=depth, max_size=depth))
    return tuple(wrappers) + (leaf,)


@st.composite
def missing_column_chains(draw, max_depth: int = 4):
    """A chain whose leaf IS the missing column, wrapped 0..max_depth times."""
    return draw(_wrapped(MISSING_COLUMN, NON_FATAL_CODES + [497], max_depth))


@st.composite
def stale_cache_chains(draw, max_depth: int = 4):
    """A chain whose leaf IS a stale-cache failure, wrapped 0..max_depth times.

    The wrappers carry only non-fatal codes: a FATAL code anywhere in the chain
    is FATAL by the code rule, independently of the terminal types.
    """
    return draw(_wrapped(STALE_CACHE, NON_FATAL_CODES, max_depth))


# ------------------------------------------------------------------- tests


def test_vectors_asserted_by_the_java_unit_tests() -> None:
    """The exact tuples the Java unit tests assert, restated for the model."""
    # ClickHouseErrorClassifierFailureModesTest.missingTargetColumnIsFatal
    assert classify([MISSING_COLUMN]) == "FATAL"
    # ... .missingTargetColumnWrappedInBatchFailureIsFatal
    assert classify([Link("BatchPersistenceException"), MISSING_COLUMN]) == "FATAL"
    # ... .connectorRefusalsAreUnknownAndRetried: no code, no terminal type
    assert classify([Link("IllegalStateException")]) == "UNKNOWN"
    assert classify([STALE_CACHE]) == "UNKNOWN"
    # ... .selfHealingServerConditionsAreRetriable: 202 is not in the FATAL set
    assert classify([Link("SQLException", 202)]) == "RETRIABLE"
    # ... .privilegeErrorsOutsideTheFatalSetAreRetried: 164 and 291 are not
    assert classify([Link("SQLException", 164)]) == "RETRIABLE"
    assert classify([Link("SQLException", 291)]) == "RETRIABLE"
    # ... and 497 is
    assert classify([Link("SQLException", 497)]) == "FATAL"
    # MissingTargetColumnEngineTest.timedOutSchemaEvolutionStaysRetriable: code 159
    assert classify([STALE_CACHE, Link("SQLException", 159)]) == "RETRIABLE"
    # MissingTargetColumnEngineTest.refusedCatalogProbeStaysRetriable: code 202
    assert classify([STALE_CACHE, Link("SQLException", 202)]) == "RETRIABLE"


@given(kind=st.sampled_from(list(Kind)))
@settings(PROFILE)
def test_an_absent_column_is_the_only_no_row_answer(kind) -> None:
    assert (strict_probe(kind) is Probe.NO_ROW) is (kind is Kind.ABSENT)


def test_the_strict_probe_keeps_absent_and_unknown_apart() -> None:
    """A null-returning probe collapses these two, and both directions are wrong."""
    assert strict_probe(Kind.ABSENT) is not strict_probe(Kind.UNREADABLE)
    assert lenient_probe(Kind.ABSENT) is None
    assert lenient_probe(Kind.UNREADABLE) is None


@given(kind=st.sampled_from(list(Kind)),
       conv=st.sampled_from(list(Conversion)),
       add=st.sampled_from(list(AddColumn)),
       evolution=st.booleans())
@settings(PROFILE)
def test_only_a_positive_refusal_is_terminal(kind, conv, add, evolution) -> None:
    evidence = evidence_for_kind(kind, conv, add, evolution)
    assert (decide(evidence) is Verdict.MISSING) is (evidence is Evidence.REFUSED)


@given(conv=st.sampled_from(list(Conversion)),
       add=st.sampled_from(list(AddColumn)),
       evolution=st.booleans())
@settings(PROFILE)
def test_an_alias_column_is_never_terminal_and_never_retried_as_missing(
        conv, add, evolution) -> None:
    assert decide(evidence_for_kind(Kind.ALIAS, conv, add, evolution)) is Verdict.IGNORED


@given(conv=st.sampled_from(list(Conversion)))
@settings(PROFILE)
def test_a_materialized_column_splits_on_whether_the_remedy_answered(conv) -> None:
    verdict = decide(MATERIALIZED_EVIDENCE[conv])
    if conv is Conversion.REFUSED:
        assert verdict is Verdict.MISSING
    elif conv is Conversion.CONVERTED:
        assert verdict is Verdict.BOUND
    else:
        assert verdict is Verdict.STALE


@given(conv=st.sampled_from(list(Conversion)),
       add=st.sampled_from(list(AddColumn)))
@settings(PROFILE)
def test_schema_evolution_changes_the_remedy_and_not_the_verdict(conv, add) -> None:
    """Knob off refuses without an ALTER; knob on must reach the same verdict."""
    assert decide(evidence_for_kind(Kind.ABSENT, conv, add, False)) is Verdict.MISSING
    on = decide(evidence_for_kind(Kind.ABSENT, conv, add, True))
    assert (on is Verdict.MISSING) is (add is AddColumn.REFUSED)


@given(conv=st.sampled_from(list(Conversion)),
       add=st.sampled_from(list(AddColumn)))
@settings(PROFILE)
def test_an_unreadable_catalog_outranks_the_kind(conv, add) -> None:
    for evolution in (False, True):
        assert decide(evidence_for_kind(Kind.UNREADABLE, conv, add, evolution)) is (
            Verdict.STALE)


@given(evidence=st.sampled_from(list(Evidence)))
@settings(PROFILE)
def test_the_change_is_exactly_the_refusal(evidence) -> None:
    changed = decide(evidence) is not decide_before(evidence)
    assert changed is (evidence is Evidence.REFUSED)


@given(chain=missing_column_chains())
@settings(PROFILE)
def test_a_missing_column_is_fatal_however_deep_it_is_wrapped(chain) -> None:
    """The wrapper the single-threaded writer adds cannot hide the reason."""
    assert classify(chain) == "FATAL"
    assert react(classify(chain)) is Reaction.STOPPED


@given(chain=stale_cache_chains())
@settings(PROFILE)
def test_a_stale_cache_failure_never_stops_a_worker(chain) -> None:
    assert classify(chain) != "FATAL"
    assert react(classify(chain)) is Reaction.RETRIED


@given(evidence=st.sampled_from([Evidence.EMPTY_MAP, Evidence.TRANSIENT_FAILURE,
                                 Evidence.UNREADABLE_PROBE, Evidence.REFUSED]))
@settings(PROFILE)
def test_a_failed_attempt_writes_and_acknowledges_nothing(evidence) -> None:
    outcome = run_batch(evidence)
    assert outcome["written"] is False
    assert outcome["acknowledged"] == 0


@given(evidence=st.sampled_from([Evidence.EMPTY_MAP, Evidence.TRANSIENT_FAILURE,
                                 Evidence.UNREADABLE_PROBE]))
@settings(PROFILE)
def test_an_inconclusive_outcome_is_retried_rather_than_stopped(evidence) -> None:
    outcome = run_batch(evidence)
    assert outcome["verdict"] is Verdict.STALE
    assert outcome["reaction"] is Reaction.RETRIED


@given(evidence=st.sampled_from([Evidence.BOUND_COLUMN, Evidence.IGNORED_ALIAS]))
@settings(PROFILE)
def test_a_written_row_is_the_only_thing_acknowledged(evidence) -> None:
    outcome = run_batch(evidence)
    assert outcome["written"] is True
    assert outcome["acknowledged"] == 1
    assert outcome["reaction"] is Reaction.RETRIED


@given(shards=st.integers(min_value=1, max_value=16),
       evidence=st.sampled_from(list(Evidence)))
@settings(PROFILE)
def test_every_shard_of_a_table_reaches_the_same_decision(shards, evidence) -> None:
    """No partial-shard split-brain: the decision never sees the shard index."""
    reactions = {run_batch(evidence)["reaction"] for _ in range(shards)}
    assert len(reactions) == 1


@given(worker=st.sampled_from(list(Worker)),
       queue=st.sampled_from(list(Queue)),
       freed=st.booleans())
@settings(PROFILE)
def test_the_bounded_handoff_never_hangs(worker, queue, freed) -> None:
    assert enqueue_after(worker, queue, freed) is not Handoff.HUNG


@given(queue=st.sampled_from(list(Queue)))
@settings(PROFILE)
def test_a_dead_worker_is_reported_whatever_the_queue_state(queue) -> None:
    assert enqueue_after(Worker.DEAD, queue) is Handoff.FAILED


@given(freed=st.booleans())
@settings(PROFILE)
def test_a_live_worker_keeps_its_backpressure(freed) -> None:
    assert enqueue_after(Worker.ALIVE, Queue.ROOM) is Handoff.ENQUEUED
    assert enqueue_after(Worker.ALIVE, Queue.FULL, freed) is (
        Handoff.ENQUEUED if freed else Handoff.WAITING)


# ------------------------------------------- passing witnesses of the old bugs


def test_witness_the_pre_fix_classifier_retried_a_missing_column() -> None:
    """Spec 10.01 section 3.1: without the registration it classified UNKNOWN."""
    without = TERMINAL_EXCEPTION_TYPES - {"MissingTargetColumnException"}
    assert classify([MISSING_COLUMN], without) == "UNKNOWN"
    assert react("UNKNOWN") is Reaction.RETRIED
    assert classify([MISSING_COLUMN]) == "FATAL"
    assert react("FATAL") is Reaction.STOPPED


def test_witness_the_pre_fix_probe_collapsed_a_failure_into_absence() -> None:
    """Spec 08.04 section 3.1: one null answer meant both 'absent' and 'unknown'."""
    assert lenient_probe(Kind.UNREADABLE) is lenient_probe(Kind.ABSENT) is None
    assert strict_probe(Kind.UNREADABLE) is Probe.THREW
    assert strict_probe(Kind.ABSENT) is Probe.NO_ROW


def test_witness_the_pre_fix_batch_wrote_a_row_it_had_dropped_the_value_from() -> None:
    """Spec 08.04 section 3.3: the omission wrote the row and advanced the offset."""
    assert decide_before(Evidence.REFUSED) is Verdict.OMITTED
    assert written_before(Evidence.REFUSED) is True
    assert decide(Evidence.REFUSED) is Verdict.MISSING
    assert written(Evidence.REFUSED) is False


def test_witness_the_pre_fix_put_hung_on_a_dead_workers_full_queue() -> None:
    """FM-01.05-4: unbounded put waited for a consumer that no longer existed."""
    assert enqueue_before(Worker.DEAD, Queue.FULL) is Handoff.HUNG
    assert enqueue_after(Worker.DEAD, Queue.FULL) is Handoff.FAILED
    # The old put also accepted a group for a dead worker with room: a silent
    # handoff to a worker that could never drain it.
    assert enqueue_before(Worker.DEAD, Queue.ROOM) is Handoff.ENQUEUED
    assert enqueue_after(Worker.DEAD, Queue.ROOM) is Handoff.FAILED
