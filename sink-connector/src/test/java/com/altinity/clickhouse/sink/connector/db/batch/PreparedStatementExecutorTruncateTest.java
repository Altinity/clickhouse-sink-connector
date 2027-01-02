package com.altinity.clickhouse.sink.connector.db.batch;

import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.db.DBMetadata;
import com.altinity.clickhouse.sink.connector.model.BlockMetaData;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import org.apache.commons.lang3.tuple.MutablePair;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A replicated MySQL TRUNCATE (change event {@code op = t}) grouped with DML
 * in one batch (spec 04.05).
 *
 * <p>The TRUNCATE here is never the connector's own decision: it is MySQL's
 * statement, already executed at the source, arriving as a binlog change
 * event that the replica must follow.</p>
 *
 * <p><b>The ordering defect.</b> The grouping stage put the truncation under
 * its own key in the SAME {@code HashMap} as the INSERT template, and the
 * executor iterated that map. Whether the truncation ran before or after the
 * inserts of the same batch therefore depended on the hash of the table name:
 * for one order {@code [INSERT r1, TRUNCATE, INSERT r2]} resurrected r1, for
 * the other it lost r2. Two TRUNCATEs in one batch collapsed onto one key. And
 * the statement was issued against the SOURCE database name carried by the
 * record, which under {@code clickhouse.database.override.map} is not the
 * table's database at all.</p>
 */
public class PreparedStatementExecutorTruncateTest {

    private static final String SOURCE_DB = "db1";
    private static final String TARGET_DB = "db1_replica";
    /** Raw key, so the pre-fix config (which does not define it yet) still compiles and fails behaviourally. */
    private static final String DISABLE_DROP_TRUNCATE = "disable.drop.truncate";

    /** Collects the executor's ERROR lines and restores the logger on close. */
    private static final class ExecutorLogCapture extends AbstractAppender implements AutoCloseable {
        private final List<LogEvent> events = Collections.synchronizedList(new ArrayList<>());
        private final Logger logger;
        private final Level savedLevel;

        ExecutorLogCapture() {
            super("capture-truncate-skip-log", null, null, true, Property.EMPTY_ARRAY);
            this.logger = (Logger) LogManager.getLogger(PreparedStatementExecutor.class);
            this.savedLevel = logger.getLevel();
            start();
            logger.addAppender(this);
            Configurator.setLevel(logger.getName(), Level.ERROR);
        }

        @Override
        public void append(LogEvent event) {
            events.add(event.toImmutable());
        }

        List<LogEvent> errors() {
            List<LogEvent> out = new ArrayList<>();
            for (LogEvent e : events) {
                if (e.getLevel().isMoreSpecificThan(Level.WARN)) {
                    out.add(e);
                }
            }
            return out;
        }

        List<String> errorMessages() {
            List<String> out = new ArrayList<>();
            for (LogEvent e : errors()) {
                out.add(e.getMessage().getFormattedMessage());
            }
            return out;
        }

        @Override
        public void close() {
            logger.removeAppender(this);
            stop();
            Configurator.setLevel(logger.getName(), savedLevel);
        }
    }

    private static final Schema ROW_SCHEMA = SchemaBuilder.struct()
            .field("id", Schema.INT32_SCHEMA)
            .build();

    private static Map<String, String> columns() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", "Int32");
        return m;
    }

    private static ClickHouseSinkConnectorConfig config() {
        return config(new HashMap<>());
    }

    private static ClickHouseSinkConnectorConfig config(Map<String, String> overrides) {
        Map<String, String> props = new HashMap<>();
        props.put(ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_DISABLE.toString(), "true");
        props.putAll(overrides);
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    private static ClickHouseStruct insert(int id, long offset) {
        ClickHouseStruct record = new ClickHouseStruct(offset, "topic", null, 0,
                System.currentTimeMillis(), null, new Struct(ROW_SCHEMA).put("id", id), null,
                ClickHouseConverter.CDC_OPERATION.CREATE);
        record.setDatabase(SOURCE_DB);
        return record;
    }

    /**
     * The replicated MySQL TRUNCATE change event: no row images.
     * DESTRUCTIVE: a test fixture record only; it reaches a recording JDBC
     * proxy, so no table is ever truncated.
     */
    private static ClickHouseStruct truncateEvent(long offset) {
        ClickHouseStruct record = new ClickHouseStruct(offset, "topic", null, 0,
                System.currentTimeMillis(), null, null, null,
                ClickHouseConverter.CDC_OPERATION.TRUNCATE);
        record.setDatabase(SOURCE_DB);
        return record;
    }

    /** Groups {@code records} for {@code table} and executes them against {@code jdbc}. */
    private static boolean run(String table, List<ClickHouseStruct> records, RecordingJdbc jdbc)
            throws Exception {
        return run(table, records, jdbc, config());
    }

    private static boolean run(String table, List<ClickHouseStruct> records, RecordingJdbc jdbc,
                               ClickHouseSinkConnectorConfig config) throws Exception {
        List<Map<MutablePair<String, Map<String, Integer>>, List<ClickHouseStruct>>> segments =
                new ArrayList<>();
        new GroupInsertQueryWithBatchRecords().groupQueryWithRecords(
                records, segments, new HashMap<>(), config, table, TARGET_DB, null, columns());
        PreparedStatementExecutor executor = new PreparedStatementExecutor(
                null, false, null, null, TARGET_DB, ZoneId.of("UTC"));
        return executor.addToPreparedStatementBatch("topic", segments, new BlockMetaData(), config,
                jdbc.connection(), table, columns(), DBMetadata.TABLE_ENGINE.MERGE_TREE);
    }

    /** A compact trace: {@code INSERT(id)} per staged row, {@code FLUSH}, {@code EXECUTE <sql>}. */
    private static List<String> trace(RecordingJdbc jdbc) {
        List<String> out = new ArrayList<>();
        for (RecordingJdbc.Event e : jdbc.events) {
            switch (e.kind) {
                case RecordingJdbc.ADD_BATCH:
                    out.add("INSERT(" + e.params.get(1) + ")");
                    break;
                case RecordingJdbc.EXECUTE_BATCH:
                    out.add("FLUSH");
                    break;
                case RecordingJdbc.EXECUTE:
                    out.add("EXECUTE " + e.sql);
                    break;
                default:
                    break;
            }
        }
        return out;
    }

    /**
     * Reproduces the pre-fix keying -- INSERT template pair and truncation marker
     * pair in one {@code HashMap} -- and reports whether the truncation entry
     * iterated FIRST for this table name. Used to pick two table names that
     * cover both hash orders, so the ordering assertion cannot pass by luck.
     */
    private static boolean truncateIteratedFirstUnderOldKeying(String table) {
        Map<String, Integer> insertIndexes = new HashMap<>();
        insertIndexes.put("id", 1);
        MutablePair<String, Map<String, Integer>> insertKey = new MutablePair<>(
                "INSERT INTO `" + table + "`(`id`) VALUES (?)", insertIndexes);
        // DESTRUCTIVE: marker text only, mirroring the old grouping key; it is
        // used to compute a HashMap iteration order and is never executed.
        MutablePair<String, Map<String, Integer>> truncateKey = new MutablePair<>(
                "TRUNCATE TABLE `" + table + "`", new HashMap<>());
        Map<MutablePair<String, Map<String, Integer>>, String> asTheOldCodeKeyedIt = new HashMap<>();
        asTheOldCodeKeyedIt.put(insertKey, "insert");
        asTheOldCodeKeyedIt.put(truncateKey, "truncate");
        return "truncate".equals(asTheOldCodeKeyedIt.values().iterator().next());
    }

    /** Two table names whose old-keying hash orders differ: [truncate-first, truncate-last]. */
    private static String[] tablesCoveringBothHashOrders() {
        String truncateFirst = null;
        String truncateLast = null;
        for (int i = 0; i < 10_000 && (truncateFirst == null || truncateLast == null); i++) {
            String table = "orders_" + i;
            if (truncateIteratedFirstUnderOldKeying(table)) {
                truncateFirst = truncateFirst == null ? table : truncateFirst;
            } else {
                truncateLast = truncateLast == null ? table : truncateLast;
            }
        }
        assertNotNull(truncateFirst, "precondition: a table name whose TRUNCATE hashed first");
        assertNotNull(truncateLast, "precondition: a table name whose TRUNCATE hashed last");
        return new String[]{truncateFirst, truncateLast};
    }

    // DESTRUCTIVE: the tests below drive replicated TRUNCATE events into a
    // recording JDBC proxy; nothing is executed against any database.
    @Test
    @DisplayName("INSERT(r1) -> TRUNCATE -> INSERT(r2) is applied in binlog order for both hash orders")
    public void truncateIsAppliedAtItsBinlogPositionForBothHashOrders() throws Exception {
        for (String table : tablesCoveringBothHashOrders()) {
            RecordingJdbc jdbc = new RecordingJdbc();

            boolean result = run(table, new ArrayList<>(Arrays.asList(
                    insert(1, 1), truncateEvent(2), insert(2, 3))), jdbc);

            assertTrue(result, "the batch is written");
            // DESTRUCTIVE: expected-trace text; asserts the recorded ORDER of a
            // replicated TRUNCATE relative to the rows around it.
            assertEquals(Arrays.asList(
                            "INSERT(1)", "FLUSH",
                            "EXECUTE TRUNCATE TABLE `" + TARGET_DB + "`.`" + table + "`",
                            "INSERT(2)", "FLUSH"),
                    trace(jdbc),
                    "table " + table + ": r1 must reach ClickHouse before the truncation and r2 after it; "
                            + "events: " + jdbc.events);
        }
    }

    @Test
    @DisplayName("The truncation targets the executor's (resolved target) database, not the source database")
    public void truncateTargetsTheExecutorDatabaseNotTheSourceDatabase() throws Exception {
        RecordingJdbc jdbc = new RecordingJdbc();

        run("orders", new ArrayList<>(Arrays.asList(insert(1, 1), truncateEvent(2))), jdbc);

        List<RecordingJdbc.Event> executed = jdbc.ofKind(RecordingJdbc.EXECUTE);
        assertEquals(1, executed.size(), "exactly one truncate: " + jdbc.events);
        // DESTRUCTIVE: expected statement text; under a database override map
        // the record's source database is not the table's database at all.
        assertEquals("TRUNCATE TABLE `" + TARGET_DB + "`.`orders`", executed.get(0).sql,
                "the record carries the SOURCE database (" + SOURCE_DB + "); the statement must "
                        + "name the executor's target database");
    }

    @Test
    @DisplayName("Two TRUNCATEs in one batch are two segments; both run, in order")
    public void twoTruncatesInOneBatchAreBothApplied() throws Exception {
        RecordingJdbc jdbc = new RecordingJdbc();

        run("orders", new ArrayList<>(Arrays.asList(
                insert(1, 1), truncateEvent(2), insert(2, 3), truncateEvent(4), insert(3, 5))), jdbc);

        String truncate = "EXECUTE TRUNCATE TABLE `" + TARGET_DB + "`.`orders`";
        // DESTRUCTIVE: expected-trace text only (recording proxy).
        assertEquals(Arrays.asList(
                        "INSERT(1)", "FLUSH", truncate, "INSERT(2)", "FLUSH", truncate, "INSERT(3)", "FLUSH"),
                trace(jdbc),
                "two equal TRUNCATE keys must not collapse onto one; events: " + jdbc.events);
    }

    /**
     * Spec 04.05 section 3 step 2: a TRUNCATE that ClickHouse keeps refusing
     * fails the batch. Previously {@code truncateTable} swallowed the final
     * failure, the batch continued, {@code addToPreparedStatementBatch}
     * answered {@code true} and the batch was acknowledged -- with the
     * pre-truncate rows still in ClickHouse.
     */
    // DESTRUCTIVE: the test below drives a replicated TRUNCATE event into a
    // recording JDBC proxy that REFUSES it; nothing is executed anywhere.
    @Test
    @DisplayName("A truncation that ClickHouse refuses fails the batch; the result is never true")
    public void truncateRefusedByClickHouseFailsTheBatch() {
        RecordingJdbc jdbc = new RecordingJdbc();
        // Refuse only the qualified TRUNCATE statement itself (marker: the
        // `.`table` part); no data operation is performed by the recorder.
        jdbc.failPrepareContaining = "`.`orders`";

        boolean[] result = {false};
        // DESTRUCTIVE: assertion only -- the recorder throws on prepare, so
        // no table is truncated; we assert the batch FAILS as a consequence.
        RuntimeException e = assertThrows(RuntimeException.class, () -> {
            result[0] = run("orders", new ArrayList<>(Arrays.asList(
                    insert(1, 1), truncateEvent(2), insert(2, 3))), jdbc);
        }, "a refused TRUNCATE must fail the batch, never let it be acknowledged");

        assertTrue(!result[0], "the batch must never be reported as written");
        // DESTRUCTIVE: assertion text only; counts refused prepare attempts.
        assertTrue(jdbc.prepareFailures >= 1, "the TRUNCATE must have been attempted");
        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        assertTrue(String.valueOf(root.getMessage()).contains("refused to prepare"),
                "the ClickHouse refusal must be the root cause; was: " + root);
        assertTrue(jdbc.ofKind(RecordingJdbc.ADD_BATCH).size() == 1,
                "r1 was staged and flushed before the truncate; r2 must NOT have been written: "
                        + jdbc.events);
    }

    /**
     * Spec 03.06 section 3.5 / FM-04.05-4: a TRUNCATE that ClickHouse already
     * applied is marked so a retry of the batch (spec 09.01 section 3.2)
     * excludes it from the regrouping instead of running it again. Before the
     * fix the retry re-grouped the SAME record list unconditionally, so every
     * retry re-issued a TRUNCATE that had already succeeded.
     */
    // DESTRUCTIVE: the test below drives a TRUNCATE and an INSERT into a
    // recording JDBC proxy across two simulated attempts; nothing is executed
    // against any database.
    @Test
    @DisplayName("A TRUNCATE segment followed by a failing insert segment is not re-run when the batch retries")
    public void aTruncateSegmentIsNotReRunWhenTheFollowingInsertSegmentFailsThenRetries() throws Exception {
        List<ClickHouseStruct> records = new ArrayList<>(Arrays.asList(
                truncateEvent(1), insert(1, 2)));

        // Attempt 1: the TRUNCATE's own EXECUTE returns (it is durable); the
        // INSERT segment's PreparedStatement is refused by ClickHouse, so the
        // batch fails before any row of it reaches the server.
        RecordingJdbc attempt1 = new RecordingJdbc();
        attempt1.failPrepareContaining = "INSERT INTO";

        assertThrows(RuntimeException.class, () -> run("orders", records, attempt1),
                "the refused INSERT must fail the batch");

        // DESTRUCTIVE: assertion text only, mentioning TRUNCATE for a readable
        // failure message; nothing below executes against a real database (see
        // the class-level note above this test method).
        assertEquals(1, attempt1.ofKind(RecordingJdbc.EXECUTE).size(),
                "the TRUNCATE ran exactly once in attempt 1: " + attempt1.events);
        assertTrue(records.get(0).isAppliedToClickHouse(),
                "the TRUNCATE's EXECUTE returned without throwing: it is durable");
        assertFalse(records.get(1).isAppliedToClickHouse(),
                "the insert's statement was refused before any row reached ClickHouse");

        // Attempt 2 (the retry): the caller keeps the SAME records list (spec
        // 09.01 section 3.2) and regroups it again. The TRUNCATE must be
        // excluded from the regrouping and therefore never re-run; only the
        // still-unapplied insert is sent.
        RecordingJdbc attempt2 = new RecordingJdbc();
        boolean result = run("orders", records, attempt2);

        assertTrue(result, "the retry succeeds");
        // DESTRUCTIVE: assertion text only, mentioning TRUNCATE for a readable
        // failure message; nothing below executes against a real database (see
        // the class-level note above this test method).
        assertEquals(0, attempt2.ofKind(RecordingJdbc.EXECUTE).size(),
                "the already-applied TRUNCATE must not be re-run on retry: " + attempt2.events);
        // DESTRUCTIVE: assertion text only, as above; still nothing executes
        // against a real database.
        assertEquals(Arrays.asList("INSERT(1)", "FLUSH"), trace(attempt2),
                "the retry sends only the still-unapplied insert, never the TRUNCATE again");
        assertTrue(records.get(1).isAppliedToClickHouse(), "the insert is now marked applied too");
    }

    // ---- disable.drop.truncate on the CDC row path (Spec 04.05 section 3.3) ----

    @Test
    @DisplayName("disable.drop.truncate=true skips the replicated TRUNCATE on the CDC row path and logs ERROR")
    public void truncateEventIsSkippedWhenDisableDropTruncateIsTrue() throws Exception {
        Map<String, String> overrides = new HashMap<>();
        overrides.put(DISABLE_DROP_TRUNCATE, "true");
        ClickHouseSinkConnectorConfig config = config(overrides);
        RecordingJdbc jdbc = new RecordingJdbc();
        List<ClickHouseStruct> records = new ArrayList<>(Arrays.asList(
                insert(1, 1), truncateEvent(2), insert(2, 3)));

        boolean result;
        List<String> errors;
        try (ExecutorLogCapture logs = new ExecutorLogCapture()) {
            result = run("orders", records, jdbc, config);
            errors = logs.errorMessages();
        }

        assertTrue(result, "the batch is still written: the rows around the skipped truncation are kept");
        // DESTRUCTIVE: expected-trace text over a recording JDBC proxy; no TRUNCATE statement is executed anywhere.
        assertEquals(Arrays.asList("INSERT(1)", "FLUSH", "INSERT(2)", "FLUSH"), trace(jdbc),
                "the truncate is skipped, so only the rows around it are staged: " + jdbc.events);
        assertEquals(0, jdbc.ofKind(RecordingJdbc.EXECUTE).size(),
                "no TRUNCATE statement reaches ClickHouse: " + jdbc.events);
        assertTrue(records.get(1).isAppliedToClickHouse(),
                "the skipped truncate is marked applied so a batch retry does not re-log or re-skip it");

        assertTrue(errors.stream().anyMatch(m -> m.contains(DISABLE_DROP_TRUNCATE + "=true")),
                "an ERROR names the setting: " + errors);
        assertTrue(errors.stream().anyMatch(m -> m.contains("orders")),
                "an ERROR names the table (database.table): " + errors);
        // DESTRUCTIVE: message text only; asserts a field is named when the event carries binlog coordinates.
        assertTrue(errors.stream().anyMatch(m -> m.contains("Binlog position: not available")),
                "an ERROR says the binlog position is not available when the event carries none: " + errors);
    }

    @Test
    @DisplayName("disable.drop.truncate=true logs the binlog file:pos when the truncate event carries one")
    public void skippedTruncateLogsBinlogPositionWhenPresent() throws Exception {
        Map<String, String> overrides = new HashMap<>();
        overrides.put(DISABLE_DROP_TRUNCATE, "true");
        ClickHouseSinkConnectorConfig config = config(overrides);
        RecordingJdbc jdbc = new RecordingJdbc();
        ClickHouseStruct truncate = truncateEvent(2);
        truncate.setFile("mysql-bin.000042");
        truncate.setPos(4096L);

        List<String> errors;
        try (ExecutorLogCapture logs = new ExecutorLogCapture()) {
            run("orders", new ArrayList<>(Arrays.asList(insert(1, 1), truncate)), jdbc, config);
            errors = logs.errorMessages();
        }

        assertTrue(errors.stream().anyMatch(m -> m.contains("mysql-bin.000042:4096")),
                "an ERROR names the binlog position file:pos: " + errors);
    }

    @Test
    @DisplayName("disable.drop.truncate=false still applies the replicated TRUNCATE at its binlog position")
    public void truncateIsStillAppliedWhenDisableDropTruncateIsFalse() throws Exception {
        Map<String, String> overrides = new HashMap<>();
        overrides.put(DISABLE_DROP_TRUNCATE, "false");
        RecordingJdbc jdbc = new RecordingJdbc();

        boolean result = run("orders", new ArrayList<>(Arrays.asList(
                insert(1, 1), truncateEvent(2), insert(2, 3))), jdbc, config(overrides));

        assertTrue(result, "the batch is written");
        // DESTRUCTIVE: expected-trace text over a recording JDBC proxy; asserts the TRUNCATE runs as before.
        assertEquals(Arrays.asList(
                        "INSERT(1)", "FLUSH",
                        "EXECUTE TRUNCATE TABLE `" + TARGET_DB + "`.`orders`",
                        "INSERT(2)", "FLUSH"),
                trace(jdbc), "with the flag off the replicated truncate is applied at its position: " + jdbc.events);
    }

    @Test
    @DisplayName("An unset disable.drop.truncate defaults to false and applies the replicated TRUNCATE")
    public void unsetDisableDropTruncateDefaultsToFalseAndAppliesTruncate() throws Exception {
        RecordingJdbc jdbc = new RecordingJdbc();

        boolean result = run("orders", new ArrayList<>(Arrays.asList(insert(1, 1), truncateEvent(2))), jdbc);

        assertTrue(result, "the batch is written");
        List<RecordingJdbc.Event> executed = jdbc.ofKind(RecordingJdbc.EXECUTE);
        assertEquals(1, executed.size(), "the replicated truncate runs by default: " + jdbc.events);
        // DESTRUCTIVE: expected statement text over a recording JDBC proxy; nothing executes against a database.
        assertEquals("TRUNCATE TABLE `" + TARGET_DB + "`.`orders`", executed.get(0).sql);
    }

    @Test
    @DisplayName("disable.drop.truncate defaults to false in ClickHouseSinkConnectorConfig and honours an override")
    public void configDefinesDisableDropTruncateWithFalseDefault() {
        assertFalse(config().getBoolean(DISABLE_DROP_TRUNCATE),
                "the connector config defaults disable.drop.truncate to false");
        Map<String, String> overrides = new HashMap<>();
        overrides.put(DISABLE_DROP_TRUNCATE, "true");
        assertTrue(config(overrides).getBoolean(DISABLE_DROP_TRUNCATE),
                "the connector config honours disable.drop.truncate=true");
    }

    @Test
    @DisplayName("History mode: disable.drop.truncate=true skips the bulk close too, matching the DDL path")
    public void disableDropTruncateSkipsTheHistoryBulkCloseLikeTheDdlPath() throws Exception {
        Map<String, String> overrides = new HashMap<>();
        overrides.put(DISABLE_DROP_TRUNCATE, "true");
        overrides.put(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString(), "true");
        ClickHouseSinkConnectorConfig config = config(overrides);
        RecordingJdbc jdbc = new RecordingJdbc();
        ClickHouseStruct truncate = truncateEvent(2);
        truncate.setTs_ms(1709290200000L);
        truncate.setGtid(777L);

        boolean result;
        List<String> errors;
        try (ExecutorLogCapture logs = new ExecutorLogCapture()) {
            result = run("orders", new ArrayList<>(Collections.singletonList(truncate)), jdbc, config);
            errors = logs.errorMessages();
        }

        assertTrue(result, "the batch is acknowledged: the skipped truncate is applied as a no-op");
        assertEquals(0, jdbc.ofKind(RecordingJdbc.PREPARE).size(),
                "no bulk-close statement is prepared: " + jdbc.events);
        assertEquals(0, jdbc.ofKind(RecordingJdbc.EXECUTE).size(),
                "no statement is executed: " + jdbc.events);
        assertTrue(truncate.isAppliedToClickHouse(), "the skipped event is marked applied");
        assertTrue(errors.stream().anyMatch(m -> m.contains(DISABLE_DROP_TRUNCATE + "=true")),
                "the skip is logged at ERROR: " + errors);
    }

    @Test
    @DisplayName("History mode: with disable.drop.truncate off the INSERT-only bulk close still runs")
    public void historyBulkCloseStillRunsWhenDisableDropTruncateIsOff() throws Exception {
        Map<String, String> overrides = new HashMap<>();
        overrides.put(DISABLE_DROP_TRUNCATE, "false");
        overrides.put(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString(), "true");
        ClickHouseSinkConnectorConfig config = config(overrides);
        RecordingJdbc jdbc = new RecordingJdbc();
        ClickHouseStruct truncate = truncateEvent(2);
        truncate.setTs_ms(1709290200000L);
        truncate.setGtid(777L);

        boolean result = run("orders", new ArrayList<>(Collections.singletonList(truncate)), jdbc, config);

        assertTrue(result, "the batch is written");
        assertEquals(1, jdbc.ofKind(RecordingJdbc.PREPARE).size(),
                "the history bulk close prepares one INSERT-only statement: " + jdbc.events);
        String sql = jdbc.ofKind(RecordingJdbc.PREPARE).get(0).sql;
        assertTrue(sql.startsWith("INSERT INTO `" + TARGET_DB + "`.`orders`"),
                "the bulk close only INSERTs: " + sql);
        assertTrue(sql.contains("UNION ALL"), "the SCD2 bulk close shape: " + sql);
        List<RecordingJdbc.Event> executed = jdbc.ofKind(RecordingJdbc.EXECUTE);
        assertEquals(1, executed.size(),
                "the history bulk close executes its single INSERT-only statement once: " + jdbc.events);
        assertEquals(sql, executed.get(0).sql,
                "the executed statement is the prepared bulk close: " + jdbc.events);
        assertFalse(executed.get(0).sql.toUpperCase().contains("TRUNCATE"),
                "nothing is truncated; the history bulk close inserts only: " + executed.get(0).sql);
        assertTrue(truncate.isAppliedToClickHouse(), "the bulk close is marked applied");
    }
}
