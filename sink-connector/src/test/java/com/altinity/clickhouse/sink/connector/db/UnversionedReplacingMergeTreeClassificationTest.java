package com.altinity.clickhouse.sink.connector.db;

import com.altinity.clickhouse.sink.connector.common.ClickHouseErrorClassifier;
import com.altinity.clickhouse.sink.connector.common.UnversionedReplacingMergeTreeException;
import com.altinity.clickhouse.sink.connector.executor.ClickHouseBatchWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 08.01 section 3.2 / spec 08.07 section 3.1: a ReplacingMergeTree target
 * with no usable version column is a condition no retry can settle -- the
 * engine clause decides it and ALTER cannot change it -- so its refusal must be
 * a registered {@code TERMINAL} type.
 *
 * <p>The defect these tests pin: the refusal was a
 * plain {@link IllegalStateException}, which carries no ClickHouse error code.
 * {@code ClickHouseErrorClassifier} therefore filed it under {@code UNKNOWN},
 * the worker retried it with backoff forever, and the worker's queue filled
 * until the handoff hard cap stopped the engine -- naming neither the table nor
 * the cause.</p>
 */
public class UnversionedReplacingMergeTreeClassificationTest {

    private static Map<String, String> columns(String... names) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String n : names) {
            m.put(n, "String");
        }
        return m;
    }

    @Test
    @DisplayName("A bare ReplacingMergeTree() refusal is the typed exception, and it is FATAL")
    public void bareEngineRefusalIsTerminal() {
        Exception thrown = assertThrows(UnversionedReplacingMergeTreeException.class, () ->
                DbWriter.requireReplacingMergeTreeColumns("db1", "orders", "",
                        "is_deleted", columns("id", "is_deleted"), false));

        assertEquals(ClickHouseErrorClassifier.ErrorCategory.FATAL,
                ClickHouseErrorClassifier.classify(thrown),
                "an engine clause no ALTER can change cannot heal by retry; classifying it UNKNOWN "
                        + "is what retried it forever and filled the handoff FIFO");
        assertTrue(thrown.getMessage().contains("db1.orders"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("version column"), thrown.getMessage());
    }

    @Test
    @DisplayName("A version column named in the engine clause but absent from the table is FATAL")
    public void missingVersionColumnRefusalIsTerminal() {
        Exception thrown = assertThrows(UnversionedReplacingMergeTreeException.class, () ->
                DbWriter.requireReplacingMergeTreeColumns("db1", "orders", "ver",
                        "is_deleted", columns("id", "is_deleted"), false));

        assertEquals(ClickHouseErrorClassifier.ErrorCategory.FATAL,
                ClickHouseErrorClassifier.classify(thrown));
    }

    @Test
    @DisplayName("The refusal is still an IllegalStateException, so every existing catch keeps working")
    public void refusalKeepsTheIllegalStateExceptionContract() {
        UnversionedReplacingMergeTreeException thrown = assertThrows(
                UnversionedReplacingMergeTreeException.class, () ->
                        DbWriter.requireReplacingMergeTreeColumns("db1", "orders", "",
                                "is_deleted", columns("id"), false));

        assertTrue(thrown instanceof IllegalStateException,
                "DbWriter's constructor and updateColumnNameToDataTypeMap() both catch "
                        + "IllegalStateException; narrowing the type would silently bypass them");
        // And the plain supertype is still NOT terminal: nothing else was widened.
        assertEquals(ClickHouseErrorClassifier.ErrorCategory.UNKNOWN,
                ClickHouseErrorClassifier.classify(new IllegalStateException(
                        "some other invariant")),
                "only the typed refusal is terminal; a bare IllegalStateException stays UNKNOWN");
    }

    @Test
    @DisplayName("The refusal is found through the wrapper the single-threaded writer adds")
    public void refusalIsTerminalThroughTheBatchPersistenceWrapper() {
        assertEquals(ClickHouseErrorClassifier.ErrorCategory.FATAL,
                ClickHouseErrorClassifier.classify(new ClickHouseBatchWriter.BatchPersistenceException(
                        "Failed to persist a batch of records to ClickHouse (topics: s.db.t)",
                        new UnversionedReplacingMergeTreeException(
                                "ReplacingMergeTree table db.t has no usable version column"))),
                "hasTerminalCause walks the cause chain, so the wrapper must not hide the reason");
    }

    @Test
    @DisplayName("A config whose delete column is not required is still accepted at open")
    public void ignoreDeleteStillAcceptsTheTable() {
        DbWriter.requireReplacingMergeTreeColumns("db1", "orders", "_version",
                "is_deleted", columns("id", "_version"), true);
    }

    /**
     * The classification is a property of the TYPE, not of the message: the
     * classifier reads error codes from messages, and this refusal carries none.
     */
    @Test
    @DisplayName("No ClickHouse error code is needed for the classification")
    public void classificationDoesNotDependOnAMessageCode() {
        UnversionedReplacingMergeTreeException thrown = new UnversionedReplacingMergeTreeException(
                "ReplacingMergeTree table db.t has no usable version column");
        assertEquals(-1, ClickHouseErrorClassifier.extractErrorCode(thrown),
                "precondition: the message carries no 'Code: NNN'");
        assertEquals(ClickHouseErrorClassifier.ErrorCategory.FATAL,
                ClickHouseErrorClassifier.classify(thrown),
                "without the type registration this exact exception classified UNKNOWN");
    }

    /** The class the tests above name must be the one DbWriter actually throws. */
    @Test
    @DisplayName("DbWriter.requireReplacingMergeTreeColumns is the only producer of the typed refusal")
    public void dbWriterIsTheProducer() {
        assertThrows(UnversionedReplacingMergeTreeException.class, () ->
                DbWriter.requireReplacingMergeTreeColumns("db1", "orders", null,
                        null, null, false));
    }

}
