package com.altinity.clickhouse.debezium.embedded.cdc;

import com.altinity.clickhouse.debezium.embedded.ZoneFixtures;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The durable version high-water mark (spec 02.02 §3.5, 09.03 §3.4): the table
 * next to the offset table, the write-ahead horizon, the startup read, and the
 * clock seed of a start that has no mark -- which must never read a target table
 * (Invariant I14, spec 10.06).
 *
 * <p>JDBC is stood in for by JDK proxies that record every statement and answer
 * scripted result sets (Mockito is not on this module's test classpath; the same
 * technique as VersionFallbackWithoutGtidTest). No ClickHouse is required.</p>
 */
public class VersionHighWaterMarkTest {

    private static final long M = 1_000_000L;
    /** The connector clock in every test: 2026-08-25T00:00:00Z. */
    private static final long NOW = 1_787_616_000_000L;
    /** A source millisecond slightly behind the connector clock. */
    private static final long T = NOW - 30_000;

    /** Scripted ClickHouse: records SQL + bound parameters, answers by SQL substring. */
    static final class FakeClickHouse {
        // Synchronized: cover() runs from several threads at once, and the SQL and its
        // parameters must be recorded as ONE entry so the two lists stay index-aligned.
        final List<String> executed = Collections.synchronizedList(new ArrayList<>());
        final List<List<Object>> boundParameters = Collections.synchronizedList(new ArrayList<>());
        final Map<String, List<Object[]>> rowsBySqlFragment = new LinkedHashMap<>();
        volatile int failingInsertsRemaining = 0;
        /**
         * Runs before a SELECT returns its row value, so a test can interleave another
         * operation between the read and the point load() makes the value its horizon.
         */
        volatile java.util.function.Consumer<String> beforeRowRead = sql -> { };

        void answer(String sqlFragment, Object[]... rows) {
            rowsBySqlFragment.put(sqlFragment, Arrays.asList(rows));
        }

        /** Records one statement and its parameters atomically, so the lists stay aligned. */
        void record(String sql, List<Object> params) {
            synchronized (this) {
                executed.add(sql);
                boundParameters.add(new ArrayList<>(params));
            }
        }

        Connection connection() {
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "prepareStatement":
                                return statement((String) args[0]);
                            case "isClosed":
                                return false;
                            case "close":
                                return null;
                            default:
                                return defaultValue(method);
                        }
                    });
        }

        private PreparedStatement statement(String sql) {
            List<Object> params = new ArrayList<>();
            InvocationHandler handler = (proxy, method, args) -> {
                String name = method.getName();
                if (name.startsWith("set") && args != null && args.length == 2) {
                    params.add(args[1]);
                    return null;
                }
                switch (name) {
                    case "executeQuery":
                        record(sql, params);
                        return resultSet(sql);
                    case "execute":
                    case "executeUpdate":
                        record(sql, params);
                        if (sql.startsWith("INSERT") && failingInsertsRemaining > 0) {
                            failingInsertsRemaining--;
                            throw new SQLException("Code: 210. Connection refused (simulated)");
                        }
                        return name.equals("execute") ? Boolean.FALSE : Integer.valueOf(1);
                    case "close":
                        return null;
                    default:
                        return defaultValue(method);
                }
            };
            return (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, handler);
        }

        private ResultSet resultSet(String sql) {
            List<Object[]> rows = Collections.emptyList();
            for (Map.Entry<String, List<Object[]>> e : rowsBySqlFragment.entrySet()) {
                if (sql.contains(e.getKey())) {
                    rows = e.getValue();
                    break;
                }
            }
            final List<Object[]> data = rows;
            final int[] cursor = {-1};
            final boolean[] wasNull = {false};
            return (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {ResultSet.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "next":
                                cursor[0]++;
                                return cursor[0] < data.size();
                            case "getString": {
                                beforeRowRead.accept(sql);
                                Object v = data.get(cursor[0])[((Integer) args[0]) - 1];
                                wasNull[0] = v == null;
                                return v == null ? null : String.valueOf(v);
                            }
                            case "getLong": {
                                Object v = data.get(cursor[0])[((Integer) args[0]) - 1];
                                wasNull[0] = v == null;
                                return v == null ? 0L : ((Number) v).longValue();
                            }
                            case "wasNull":
                                return wasNull[0];
                            case "close":
                                return null;
                            default:
                                return defaultValue(method);
                        }
                    });
        }

        private static Object defaultValue(Method method) {
            Class<?> r = method.getReturnType();
            if (r == boolean.class) {
                return false;
            }
            if (r == int.class) {
                return 0;
            }
            if (r == long.class) {
                return 0L;
            }
            return null;
        }

        List<String> statementsContaining(String fragment) {
            List<String> out = new ArrayList<>();
            for (String s : executed) {
                if (s.contains(fragment)) {
                    out.add(s);
                }
            }
            return out;
        }
    }

    /**
     * The horizon values the fake was asked to persist, in the order it saw them.
     *
     * <p>Reads both lists under the fake's own lock, so a test that ran covers from
     * several threads sees aligned entries rather than a snapshot of one list taken
     * between another thread's two appends.</p>
     */
    private static List<Long> persistedHorizons(FakeClickHouse fake) {
        List<Long> values = new ArrayList<>();
        synchronized (fake) {
            for (int i = 0; i < fake.executed.size(); i++) {
                if (fake.executed.get(i).startsWith("INSERT INTO")) {
                    values.add((Long) fake.boundParameters.get(i).get(1));
                }
            }
        }
        return values;
    }

    private static VersionHighWaterMark mark(FakeClickHouse fake) {
        return new VersionHighWaterMark(fake::connection, "offsets_db.replica_source_info",
                () -> NOW, 2, 0L);
    }

    @Test
    @DisplayName("the high-water table is created in the offset database and keyed by the offset table name")
    public void tableIsCreatedNextToTheOffsetTable() throws Exception {
        FakeClickHouse fake = new FakeClickHouse();
        VersionHighWaterMark mark = mark(fake);

        mark.ensureTable();
        mark.load();

        List<String> ddl = fake.statementsContaining("CREATE TABLE IF NOT EXISTS");
        assertEquals(1, ddl.size());
        assertTrue(ddl.get(0).contains("`offsets_db`.`replica_version_high_water`"),
                "the table lives next to the offset table, in the offset database: " + ddl.get(0));
        assertTrue(ddl.get(0).contains("ENGINE = ReplacingMergeTree(high_water_version)")
                && ddl.get(0).contains("ORDER BY offset_table"), ddl.get(0));

        List<String> reads = fake.statementsContaining("SELECT max(`high_water_version`)");
        assertEquals(1, reads.size());
        assertEquals(Collections.singletonList("offsets_db.replica_source_info"),
                fake.boundParameters.get(fake.executed.indexOf(reads.get(0))),
                "the row is keyed by the fully qualified offset table name");
    }

    @Test
    @DisplayName("the horizon is written before the first covered version and reused until a version exceeds it")
    public void horizonIsWrittenAheadOfHandoffAndReusedUntilExceeded() throws Exception {
        FakeClickHouse fake = new FakeClickHouse();
        VersionHighWaterMark mark = mark(fake);
        long v1 = T * M + 1_000_000_001L;

        mark.cover(v1);
        List<String> inserts = fake.statementsContaining("INSERT INTO `offsets_db`.`replica_version_high_water`");
        assertEquals(1, inserts.size(), "the first covered version moves the horizon and persists it");
        long horizon1 = v1 + VersionHighWaterMark.HORIZON_HEADROOM_MS * M;
        assertEquals(Arrays.asList("offsets_db.replica_source_info", horizon1),
                fake.boundParameters.get(fake.executed.indexOf(inserts.get(0))));
        assertEquals(horizon1, mark.horizon());

        mark.cover(v1 + 100);
        mark.cover(horizon1);
        assertEquals(1, fake.statementsContaining("INSERT INTO").size(),
                "versions at or below the horizon are already covered: nothing is written");

        mark.cover(horizon1 + 1);
        inserts = fake.statementsContaining("INSERT INTO");
        assertEquals(2, inserts.size(), "the first version above the horizon moves it again");
        assertEquals(horizon1 + 1 + VersionHighWaterMark.HORIZON_HEADROOM_MS * M, mark.horizon());
    }

    @Test
    @DisplayName("load returns the highest persisted mark (0 when absent) and primes the horizon")
    public void loadReadsTheHighestPersistedMark() throws Exception {
        FakeClickHouse empty = new FakeClickHouse();
        empty.answer("SELECT max(`high_water_version`)", new Object[] {null});
        assertEquals(0L, mark(empty).load(), "an absent row reads as 0");

        FakeClickHouse fake = new FakeClickHouse();
        long persisted = T * M + 1_000_000_000L;
        fake.answer("SELECT max(`high_water_version`)", new Object[] {String.valueOf(persisted)});
        VersionHighWaterMark mark = mark(fake);
        assertEquals(persisted, mark.load());
        assertEquals(persisted, mark.horizon(), "the persisted mark is the horizon in force");

        mark.cover(persisted - 1);
        assertTrue(fake.statementsContaining("INSERT INTO").isEmpty(),
                "a version already below the persisted horizon needs no write");
    }

    @Test
    @DisplayName("a horizon that cannot be persisted fails loudly and leaves the horizon unmoved")
    public void horizonWriteFailureIsLoud() {
        FakeClickHouse fake = new FakeClickHouse();
        fake.failingInsertsRemaining = Integer.MAX_VALUE;
        VersionHighWaterMark mark = mark(fake);
        long v1 = T * M + 1_000_000_001L;

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> mark.cover(v1));
        assertTrue(failure.getMessage().contains("replica_version_high_water"), failure.getMessage());
        assertEquals(2, fake.statementsContaining("INSERT INTO").size(), "every configured attempt was made");
        assertEquals(0L, mark.horizon(), "an unpersisted horizon is not in force");
    }

    @Test
    @DisplayName("a persisted mark seeds floorDiv(v, 1e6) + 1 and the seed touches only the mark table")
    public void seedFloorUsesThePersistedMark() throws Exception {
        FakeClickHouse fake = new FakeClickHouse();
        fake.answer("SELECT max(`high_water_version`)", new Object[] {String.valueOf(T * M + 1_000_000_000L + 5)});
        VersionHighWaterMark mark = mark(fake);

        VersionHighWaterMark.Seed seed = mark.seedFloor();

        assertTrue(seed.fromMark, seed.source);
        assertEquals(T + 1001, seed.floorMs, "floorDiv(v, 1e6) + 1: the slot strictly above the mark");
        assertOnlyTheMarkTableWasTouched(fake);
    }

    /**
     * Invariant I14 (spec 10.06): a start without a mark row is seeded from the
     * connector clock, and the seed NEVER reads a target table. The previous
     * design ran {@code SELECT max(_version)} over every replicated table here --
     * thousands of full-column scans per hour on a large replica, re-run by every
     * engine retry on the event thread. This test pins the statement set of the
     * seed: it goes red the moment any discovery or table read is added back.
     */
    @Test
    @DisplayName("without a mark the floor is the connector clock plus head-room, and no target table is read")
    public void seedFloorWithoutAMarkUsesTheClockAndReadsNoTargetTable() throws Exception {
        FakeClickHouse fake = new FakeClickHouse();
        VersionHighWaterMark mark = mark(fake);

        VersionHighWaterMark.Seed seed = mark.seedFloor();

        assertTrue(!seed.fromMark, seed.source);
        assertEquals(NOW + VersionHighWaterMark.CLOCK_SEED_HEADROOM_MS, seed.floorMs,
                "the clock plus head-room; the floor is only ever raised, so higher is the safe side");
        assertTrue(seed.floorMs * M + 1 > T * M + 1_000_000_000L + 5,
                "a first delivery at floor * 1e6 + 1 out-ranks a version the previous run wrote at T");
        assertOnlyTheMarkTableWasTouched(fake);
    }

    @Test
    @DisplayName("an implausible persisted mark is ignored and the clock seed is used instead")
    public void implausiblePersistedMarkFallsBackToTheClock() throws Exception {
        FakeClickHouse fake = new FakeClickHouse();
        fake.answer("SELECT max(`high_water_version`)", new Object[] {"18446744073709551615"});
        VersionHighWaterMark mark = mark(fake);

        VersionHighWaterMark.Seed seed = mark.seedFloor();

        assertTrue(!seed.fromMark, seed.source);
        assertEquals(NOW + VersionHighWaterMark.CLOCK_SEED_HEADROOM_MS, seed.floorMs);
        assertOnlyTheMarkTableWasTouched(fake);
    }

    /** The whole statement set of a seed: CREATE TABLE IF NOT EXISTS + one read, both on the mark table. */
    private static void assertOnlyTheMarkTableWasTouched(FakeClickHouse fake) {
        assertEquals(2, fake.executed.size(), "exactly two statements: " + fake.executed);
        for (String sql : fake.executed) {
            assertTrue(sql.contains("`offsets_db`.`replica_version_high_water`"),
                    "every statement of the seed names the mark table: " + sql);
            assertTrue(!sql.contains("system.columns") && !sql.contains("system.tables"),
                    "the seed does not discover target tables: " + sql);
            assertTrue(!sql.contains("SELECT max(`_version`)") && !sql.contains("max_execution_time"),
                    "the seed does not scan a target table: " + sql);
        }
    }

    @Test
    @DisplayName("target databases come from the literal database.include.list entries mapped through the override map and prefix")
    public void targetDatabasesFollowTheIncludeListAndOverrides() throws Exception {
        Properties props = new Properties();
        props.setProperty("database.include.list", "db1, db2");
        Map<String, String> configMap = new HashMap<>();
        ClickHouseSinkConnectorConfig.setDefaultValues(configMap);
        configMap.put(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATABASE_OVERRIDE_MAP.toString(), "db1:target_db1");
        ClickHouseSinkConnectorConfig config = new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(configMap));

        assertEquals(Arrays.asList("target_db1", "db2"), VersionHighWaterMark.targetDatabases(props, config));

        Properties pattern = new Properties();
        pattern.setProperty("database.include.list", "db.*");
        assertTrue(VersionHighWaterMark.targetDatabases(pattern, config).isEmpty(),
                "a pattern entry cannot be resolved to ClickHouse databases without guessing");

        assertTrue(VersionHighWaterMark.targetDatabases(new Properties(), config).isEmpty());
    }

    /**
     * An unqualified offset table name must NEVER become database {@code system}.
     *
     * <p>{@code offset.storage.jdbc.table.name=replica_source_info} is a legal
     * Debezium spelling, resolved against the connection's default database.
     * Defaulting it to {@code system} put the CREATE in a read-only database, so
     * the start was refused with a message that named neither the property nor
     * the required form.</p>
     */
    @Test
    @DisplayName("an unqualified offset table resolves to the connection's current database, never system")
    public void unqualifiedOffsetTableResolvesAgainstTheConnection() throws Exception {
        FakeClickHouse fake = new FakeClickHouse();
        fake.answer("currentDatabase()", new Object[] {"altinity_sink_connector"});
        VersionHighWaterMark mark = new VersionHighWaterMark(fake::connection, "replica_source_info",
                () -> NOW, 2, 0L);

        assertEquals("altinity_sink_connector", mark.database(),
                "an unqualified name is resolved, not defaulted to system");
        assertTrue(mark.qualifiedTableName().contains("`altinity_sink_connector`.`replica_version_high_water`"),
                mark.qualifiedTableName());
        assertFalse(mark.qualifiedTableName().contains("system"),
                "the read-only system database must never be chosen: " + mark.qualifiedTableName());

        // The qualifier of a qualified name is still taken as written, with no query.
        FakeClickHouse qualified = new FakeClickHouse();
        VersionHighWaterMark explicit = new VersionHighWaterMark(qualified::connection,
                "offsets_db.replica_source_info", () -> NOW, 2, 0L);
        assertEquals("offsets_db", explicit.database());
        assertEquals(0, qualified.executed.size(), "a qualified name needs no resolution query");
    }

    /**
     * When the current database cannot be resolved to something writable, the
     * failure names the property and the required form -- rather than creating a
     * table in {@code system} and failing later with a ClickHouse permissions
     * error the operator cannot act on.
     */
    @Test
    @DisplayName("an unresolvable unqualified offset table fails with a message naming the property")
    public void unresolvableUnqualifiedOffsetTableIsLoud() {
        FakeClickHouse system = new FakeClickHouse();
        system.answer("currentDatabase()", new Object[] {"system"});
        VersionHighWaterMark mark = new VersionHighWaterMark(system::connection, "replica_source_info",
                () -> NOW, 2, 0L);
        IllegalStateException failure = assertThrows(IllegalStateException.class, mark::database);
        assertTrue(failure.getMessage().contains("offset.storage.jdbc.table.name"), failure.getMessage());
        assertTrue(failure.getMessage().contains("database.table"), failure.getMessage());
        assertTrue(failure.getMessage().contains("replica_source_info"), failure.getMessage());

        // No connection answers at all: the same loud, actionable failure.
        VersionHighWaterMark noConnection = new VersionHighWaterMark(() -> null, "replica_source_info",
                () -> NOW, 2, 0L);
        assertThrows(IllegalStateException.class, noConnection::database);
    }

    /**
     * The retry delay must NOT be held under the monitor.
     *
     * <p>{@code cover} runs on the dispatch thread and sleeps between attempts (up
     * to {@code writeAttempts * writeRetryMs}). Holding a monitor across that sleep
     * blocked {@code horizon()}, {@code load()} and {@code seedFloor()} -- and so a
     * re-setup after an engine retry -- for the whole budget. This asserts the
     * property that matters: another thread can read the mark while {@code cover}
     * is sleeping.</p>
     */
    @Test
    @DisplayName("the horizon is readable while cover is sleeping between attempts")
    public void horizonIsReadableWhileCoverRetries() throws Exception {
        FakeClickHouse fake = new FakeClickHouse();
        fake.failingInsertsRemaining = Integer.MAX_VALUE;
        // Long enough that a monitor held across the sleep would be measurable, short
        // enough that the test is not slow: 3 attempts, 200 ms apart.
        VersionHighWaterMark mark = new VersionHighWaterMark(fake::connection,
                "offsets_db.replica_source_info", () -> NOW, 3, 200L);
        long v1 = T * M + 1_000_000_001L;

        java.util.concurrent.atomic.AtomicLong readMillis = new java.util.concurrent.atomic.AtomicLong(-1);
        Thread reader = new Thread(() -> {
            long start = System.nanoTime();
            mark.horizon();
            mark.database();
            readMillis.set((System.nanoTime() - start) / 1_000_000L);
        });
        Thread failing = new Thread(() -> assertThrows(IllegalStateException.class, () -> mark.cover(v1)));

        failing.start();
        // Let cover() get into its retry loop (first insert + first sleep).
        Thread.sleep(60);
        reader.start();
        reader.join(5_000);
        failing.join(10_000);

        assertFalse(reader.isAlive(), "horizon() must not block for the whole retry budget");
        assertTrue(readMillis.get() >= 0, "the reader completed");
        assertTrue(readMillis.get() < 400,
                "horizon() blocked for " + readMillis.get() + " ms: the retry sleep is held under the lock");

        assertEquals(3, fake.statementsContaining("INSERT INTO").size(),
                "every configured attempt was still made");
        assertEquals(0L, mark.horizon(), "an unpersisted horizon is never in force");
    }

    /**
     * Monotonicity survives the reworked retry loop: once a horizon is durable it
     * never moves backwards, and a concurrent cover of a lower version does not
     * replace it.
     */
    @Test
    @DisplayName("concurrent cover calls never lower the horizon")
    public void concurrentCoversNeverLowerTheHorizon() throws Exception {
        FakeClickHouse fake = new FakeClickHouse();
        VersionHighWaterMark mark = new VersionHighWaterMark(fake::connection,
                "offsets_db.replica_source_info", () -> NOW, 2, 0L);

        long base = T * M;
        int threads = 8;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            java.util.List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int offset = t;
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < 20; i++) {
                        mark.cover(base + offset * 1_000_000L + i);
                    }
                }));
            }
            for (java.util.concurrent.Future<?> f : futures) {
                f.get(20, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        long highest = base + (threads - 1) * 1_000_000L + 19;
        assertTrue(mark.horizon() >= highest,
                "the horizon covers the highest version covered: " + mark.horizon() + " vs " + highest);
        // The FIRST cover to move the horizon sets it to its own version + head-room, and a
        // later one returns early while its version is at or below that value. Any thread
        // whose version was already inside the first horizon (base + 5 s here) therefore
        // leaves it where it is: the only true post-condition is "some horizon the run
        // reached", not "the highest version + head-room".
        assertTrue(persistedHorizons(fake).stream().anyMatch(v -> v == mark.horizon()),
                "the horizon in force is one this run durably persisted: " + mark.horizon());
        assertTrue(mark.horizon() >= base + VersionHighWaterMark.HORIZON_HEADROOM_MS * M,
                "the first move still carries its head-room: " + mark.horizon());

        // Every persisted value is one the horizon reached; none regressed.
        List<Long> persisted = persistedHorizons(fake);
        long previous = 0L;
        for (Long value : persisted) {
            assertTrue(value > previous, "persisted horizons only increase: " + persisted);
            previous = value;
        }
    }

    /**
     * {@code load()} must not lower a horizon a concurrent {@code cover()} already made
     * durable.
     *
     * <p>The window: {@code load()} reads {@code max(high_water_version)} outside the lock
     * (deliberately -- the lock is never held across a round trip), so a {@code cover()}
     * that persists a higher horizon between the read and the field update must not be
     * overwritten by the stale value. The fake runs a cover between the ResultSet row
     * read and load()'s assignment, which is exactly that interleaving.</p>
     */
    @Test
    @DisplayName("load() cannot lower the horizon below a concurrent cover() update")
    public void loadCannotLowerAPersistedCover() throws Exception {
        FakeClickHouse fake = new FakeClickHouse();
        long persistedBefore = T * M + 1_000L;
        fake.answer("SELECT max(`high_water_version`)", new Object[]{persistedBefore});
        VersionHighWaterMark mark = mark(fake);

        long coverVersion = persistedBefore + VersionHighWaterMark.HORIZON_HEADROOM_MS * M;
        boolean[] interleaved = {false};
        fake.beforeRowRead = sql -> {
            if (!interleaved[0] && sql.contains("SELECT max(`high_water_version`)")) {
                interleaved[0] = true;
                mark.cover(coverVersion);
            }
        };

        mark.load();

        assertTrue(interleaved[0], "the cover ran inside load()'s read window");
        assertEquals(coverVersion + VersionHighWaterMark.HORIZON_HEADROOM_MS * M, mark.horizon(),
                "load() overwrote the higher horizon cover() had already persisted");
    }

    /** Collects the horizon lines {@link VersionHighWaterMark} logs during one test. */
    private static final class CapturingAppender extends AbstractAppender {
        private final List<LogEvent> events = Collections.synchronizedList(new ArrayList<>());

        CapturingAppender() {
            super("capture-version-high-water", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            events.add(event.toImmutable());
        }

        List<String> horizonLines(Level level) {
            List<String> out = new ArrayList<>();
            synchronized (events) {
                for (LogEvent e : events) {
                    String text = e.getMessage().getFormattedMessage();
                    if (e.getLevel() == level && text.contains("Version high-water horizon moved")) {
                        out.add(text);
                    }
                }
            }
            return out;
        }
    }

    @Test
    @DisplayName("horizon moves are reported at INFO once per interval with their count, and at DEBUG individually")
    public void horizonMovesAreLoggedPacedNotPerMove() throws Exception {
        FakeClickHouse fake = new FakeClickHouse();
        AtomicLong clock = new AtomicLong(NOW);
        VersionHighWaterMark mark = new VersionHighWaterMark(fake::connection,
                "offsets_db.replica_source_info", clock::get, 2, 0L);
        Logger logger = (Logger) LogManager.getLogger(VersionHighWaterMark.class);
        Level savedLevel = logger.getLevel();
        CapturingAppender appender = new CapturingAppender();
        appender.start();
        Configurator.setLevel(VersionHighWaterMark.class.getName(), Level.DEBUG);
        logger.addAppender(appender);
        try {
            // An idle source: one heartbeat row every 10 s, each versioned past the
            // 5 s head-room of the previous horizon, so every call moves the horizon.
            long step = (VersionHighWaterMark.HORIZON_HEADROOM_MS + 1) * M;
            long version = T * M + 1;
            for (int i = 0; i < 12; i++) {
                mark.cover(version);
                version += step;
                clock.addAndGet(10_000);
            }
            assertEquals(12, fake.statementsContaining("INSERT INTO").size(),
                    "pacing the log never skips a persist: every move is still written ahead of handoff");

            List<String> info = appender.horizonLines(Level.INFO);
            assertEquals(1, info.size(), "twelve moves inside one interval: one INFO line, for the "
                    + "first move of the run, not one per move: " + info);
            assertTrue(info.get(0).contains("further moves are logged at DEBUG"),
                    "the first line says what follows: " + info.get(0));
            assertEquals(11, appender.horizonLines(Level.DEBUG).size(),
                    "the other eleven moves are reported at DEBUG, one each");

            clock.addAndGet(VersionHighWaterMark.HORIZON_LOG_INTERVAL_MS);
            mark.cover(version);
            info = appender.horizonLines(Level.INFO);
            assertEquals(2, info.size(), "the first move after the interval is reported at INFO: " + info);
            assertTrue(info.get(1).contains("12 move(s) in the 420 s since the previous line"),
                    "the summary carries the moves since the previous line: " + info.get(1));
            assertTrue(info.get(1).contains("moved to " + mark.horizon() + " "),
                    "and names the horizon in force: " + info.get(1));
            assertEquals(11, appender.horizonLines(Level.DEBUG).size(),
                    "an INFO summary is not also written at DEBUG");
        } finally {
            logger.removeAppender(appender);
            appender.stop();
            Configurator.setLevel(VersionHighWaterMark.class.getName(), savedLevel);
        }
    }
}
