package com.altinity.clickhouse.sink.connector.db;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 08.01 section 3.2 / spec 08.06 sections 6.1 and 6.5: the WARN a bare
 * {@code ReplacingMergeTree(ver)} target receives must describe what the
 * connector ACTUALLY does.
 *
 * <p>The defect these tests pin: the WARN promised "INSERT and
 * UPDATE replicate as plain rows; a DELETE fails its batch", but
 * {@code PreparedStatementExecutor} emits a relocation tombstone for an UPDATE
 * that changes a sorting-key column, and
 * {@code PreparedStatementFieldMapper.requireDeleteColumn} refuses that tombstone
 * on a table with no delete column. So a sorting-key-relocating UPDATE fails its
 * batch too -- and that refusal is REQUIRED: without the tombstone the old
 * version stays visible at the old sorting key as a silent duplicate row. The
 * message now says so instead of contradicting the code.</p>
 */
public class BareReplacingMergeTreeWarnAccuracyTest {

    private static final String LOGGER_NAME = DbWriter.class.getName();

    private final CapturingAppender appender = new CapturingAppender();
    private Level previousLevel;

    @BeforeEach
    void attach() {
        Logger core = (Logger) LogManager.getLogger(DbWriter.class);
        previousLevel = core.getLevel();
        Configurator.setLevel(LOGGER_NAME, Level.INFO);
        appender.start();
        core.addAppender(appender);
    }

    @AfterEach
    void detach() {
        Logger core = (Logger) LogManager.getLogger(DbWriter.class);
        core.removeAppender(appender);
        appender.stop();
        Configurator.setLevel(LOGGER_NAME, previousLevel);
    }

    private static Map<String, String> columns(String... names) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String n : names) {
            m.put(n, "String");
        }
        return m;
    }

    private List<String> bareEngineWarns() {
        List<String> out = new ArrayList<>();
        for (LogEvent event : appender.events) {
            if (event.getLevel() != Level.WARN) {
                continue;
            }
            String text = event.getMessage().getFormattedMessage();
            if (text.contains("has no delete argument in its engine clause")) {
                out.add(text);
            }
        }
        return out;
    }

    @Test
    @DisplayName("The bare-ReplacingMergeTree WARN states that a relocation UPDATE is refused too")
    public void bareEngineWarnNamesTheRelocationUpdateRefusal() {
        DbWriter.requireReplacingMergeTreeColumns("db1", "orders", "_version",
                null, columns("id", "_version"), false);

        List<String> warns = bareEngineWarns();
        assertEquals(1, warns.size(), "one WARN for the bare engine: " + warns);
        String text = warns.get(0);
        assertTrue(text.contains("MOVES the row to another sorting key"),
                "the WARN must name the sorting-key-relocating UPDATE, which the tombstone path "
                        + "refuses as well: " + text);
        assertTrue(text.contains("DELETE, and an UPDATE that MOVES"),
                "both refusals are named together: " + text);
    }

    @Test
    @DisplayName("The WARN no longer promises that every UPDATE replicates")
    public void bareEngineWarnDoesNotPromiseEveryUpdateReplicates() {
        DbWriter.requireReplacingMergeTreeColumns("db1", "orders", "_version",
                null, columns("id", "_version"), false);

        String text = bareEngineWarns().get(0);
        assertFalse(text.contains("INSERT and UPDATE replicate as plain rows"),
                "that sentence was false: a relocation UPDATE is refused, so the operator would "
                        + "have gone looking for a data bug that is not there: " + text);
        assertTrue(text.contains("in-place UPDATE"),
                "the WARN qualifies which UPDATEs do replicate: " + text);
    }

    @Test
    @DisplayName("The WARN says WHY the relocation refusal is deliberate")
    public void bareEngineWarnExplainsWhyTheRefusalIsRequired() {
        DbWriter.requireReplacingMergeTreeColumns("db1", "orders", "_version",
                null, columns("id", "_version"), false);

        String text = bareEngineWarns().get(0);
        assertTrue(text.contains("duplicate"),
                "the refusal prevents a silent duplicate row; saying so stops the next reader from "
                        + "'fixing' it into silent duplication: " + text);
    }

    @Test
    @DisplayName("A table that HAS a delete column produces no bare-engine WARN")
    public void tableWithDeleteColumnIsNotWarned() {
        DbWriter.requireReplacingMergeTreeColumns("db1", "orders", "_version",
                "is_deleted", columns("id", "_version", "is_deleted"), false);

        assertTrue(bareEngineWarns().isEmpty(),
                "only the bare-engine shape is warned about, and this table is not bare");
    }

    @Test
    @DisplayName("ignore_delete=true suppresses the bare-engine WARN")
    public void ignoreDeleteSuppressesTheWarn() {
        DbWriter.requireReplacingMergeTreeColumns("db1", "orders", "_version",
                null, columns("id", "_version"), true);

        assertTrue(bareEngineWarns().isEmpty(),
                "with deletes ignored the operator has already accepted the limitation");
    }

    private static final class CapturingAppender extends AbstractAppender {
        final List<LogEvent> events = new CopyOnWriteArrayList<>();

        CapturingAppender() {
            super("bare-rmt-warn-capture", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            events.add(event.toImmutable());
        }
    }
}
