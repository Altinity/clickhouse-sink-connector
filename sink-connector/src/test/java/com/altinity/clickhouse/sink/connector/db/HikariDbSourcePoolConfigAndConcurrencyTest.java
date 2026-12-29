package com.altinity.clickhouse.sink.connector.db;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 03.05 FM-03.05-7 and FM-03.05-5:
 * <ul>
 *   <li>FM-03.05-7: {@code connection.pool.min.idle} is read by
 *       {@code createConnectionPool} but was never applied, so HikariCP defaulted
 *       {@code minimumIdle} to {@code maximumPoolSize} (500). Every pool then
 *       kept up to 500 idle connections and cycled them every
 *       {@code connection.pool.max.lifetime}.</li>
 *   <li>FM-03.05-5: the static pool registry (plain {@code HashMap} /
 *       {@code HashSet}) was accessed without synchronization, so concurrent
 *       first-time {@code getInstance} calls for one key could each construct a
 *       {@code HikariDataSource} and overwrite the map entry, leaking the loser
 *       pool and its housekeeper thread; concurrent iteration in
 *       {@code printConnectionInfo} / {@code close} could throw
 *       {@code ConcurrentModificationException}.</li>
 * </ul>
 * All pools are built against an in-memory stub {@link SinkConnectorDataSource}
 * returning proxy {@link Connection} objects so nothing touches the network.
 */
public class HikariDbSourcePoolConfigAndConcurrencyTest {

    private static final String DB = "system";
    private static final String URL = "jdbc:clickhouse://127.0.0.1:8123/" + DB;

    private static class StubSinkConnectorDataSource extends SinkConnectorDataSource {
        private final long openDelayNanos;

        StubSinkConnectorDataSource(String url, long openDelayNanos) throws SQLException {
            super(url, defaultProps());
            this.openDelayNanos = openDelayNanos;
        }

        private static Properties defaultProps() {
            Properties p = new Properties();
            p.setProperty("user", "default");
            return p;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return newStubConnection();
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return newStubConnection();
        }

        private Connection newStubConnection() {
            if (openDelayNanos > 0) {
                LockSupport.parkNanos(openDelayNanos);
            }
            AtomicBoolean closed = new AtomicBoolean(false);
            InvocationHandler handler = (proxy, method, args) -> {
                switch (method.getName()) {
                    case "close":
                        closed.set(true);
                        return null;
                    case "isClosed":
                        return closed.get();
                    case "isValid":
                        return !closed.get();
                    case "getAutoCommit":
                        return true;
                    case "setAutoCommit":
                        return null;
                    case "getTransactionIsolation":
                        return Connection.TRANSACTION_READ_COMMITTED;
                    case "setTransactionIsolation":
                        return null;
                    case "getReadOnly":
                        return false;
                    case "setReadOnly":
                        return null;
                    case "getNetworkTimeout":
                        return 0;
                    case "setNetworkTimeout":
                        return null;
                    case "getHoldability":
                        return java.sql.ResultSet.HOLD_CURSORS_OVER_COMMIT;
                    case "isWrapperFor":
                        return false;
                    case "unwrap":
                        throw new SQLException("Stub connection does not wrap requested type");
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    case "toString":
                        return "StubConnection";
                    default:
                        Class<?> rt = method.getReturnType();
                        if (rt == boolean.class) return false;
                        if (rt == int.class) return 0;
                        if (rt == long.class) return 0L;
                        return null;
                }
            };
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    handler);
        }
    }

    private static ClickHouseSinkConnectorConfig config(Map<String, String> overrides) {
        Map<String, String> props = new HashMap<>(overrides);
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    private static ClickHouseSinkConnectorConfig smallPoolConfig() {
        Map<String, String> props = new HashMap<>();
        props.put("connection.pool.max.size", "2");
        props.put("connection.pool.min.idle", "0");
        return config(props);
    }

    private static SinkConnectorDataSource dataSource(String url) throws SQLException {
        return new StubSinkConnectorDataSource(url, 0L);
    }

    private static SinkConnectorDataSource slowDataSource(String url, long delayMs) throws SQLException {
        return new StubSinkConnectorDataSource(url, TimeUnit.MILLISECONDS.toNanos(delayMs));
    }

    @SuppressWarnings("unchecked")
    private static <T> T staticField(String name) throws Exception {
        Field f = HikariDbSource.class.getDeclaredField(name);
        f.setAccessible(true);
        return (T) f.get(null);
    }

    private static void invokeDropPool(String key) throws Exception {
        Method m = HikariDbSource.class.getDeclaredMethod("dropPool", String.class);
        m.setAccessible(true);
        m.invoke(null, key);
    }

    @BeforeEach
    public void setUp() {
        HikariDbSource.close();
    }

    @AfterEach
    public void tearDown() {
        HikariDbSource.close();
    }

    @Test
    @DisplayName("FM-03.05-7: configured connection.pool.min.idle is applied to the pool")
    public void configuredMinIdleIsApplied() throws Exception {
        Map<String, String> props = new HashMap<>();
        props.put("connection.pool.min.idle", "2");
        HikariDataSource pool = HikariDbSource.getInstance(
                dataSource(URL), DB, config(props), "default", "");

        assertEquals(2, pool.getMinimumIdle(),
                "connection.pool.min.idle=2 must be passed to HikariConfig.setMinimumIdle");
        assertEquals(500, pool.getMaximumPoolSize(),
                "the default maximum pool size remains 500");
    }

    @Test
    @DisplayName("FM-03.05-7: default min.idle is 10, not maximumPoolSize=500")
    public void defaultMinIdleIsTenNotMaxPoolSize() throws Exception {
        HikariDataSource pool = HikariDbSource.getInstance(
                dataSource(URL), DB, config(new HashMap<>()), "default", "");

        assertEquals(10, pool.getMinimumIdle(),
                "the default connection.pool.min.idle (10) must be applied, not "
                        + "HikariCP's maximumPoolSize fallback (500)");
        assertEquals(500, pool.getMaximumPoolSize());
    }

    @Test
    @DisplayName("FM-03.05-7: min.idle above max pool size is clamped by HikariCP, not fatal")
    public void minIdleAboveMaxPoolSizeIsClamped() throws Exception {
        Map<String, String> props = new HashMap<>();
        props.put("connection.pool.min.idle", "100");
        props.put("connection.pool.max.size", "5");

        HikariDataSource pool = HikariDbSource.getInstance(
                dataSource(URL), DB, config(props), "default", "");

        assertEquals(5, pool.getMinimumIdle(),
                "HikariCP validates minIdle <= maxPoolSize and clamps it down");
        assertEquals(5, pool.getMaximumPoolSize());
    }

    @Test
    @DisplayName("FM-03.05-7: min.idle=0 is applied as zero idle connections")
    public void zeroMinIdleIsApplied() throws Exception {
        Map<String, String> props = new HashMap<>();
        props.put("connection.pool.min.idle", "0");

        HikariDataSource pool = HikariDbSource.getInstance(
                dataSource(URL), DB, config(props), "default", "");

        assertEquals(0, pool.getMinimumIdle());
    }

    @Test
    @DisplayName("FM-03.05-7: a negative min.idle must not abort pool creation")
    public void negativeMinIdleDoesNotBreakPoolCreation() throws Exception {
        // HikariConfig.setMinimumIdle throws IllegalArgumentException on a
        // negative value; the pool must still be created with a valid
        // minimumIdle rather than failing connector startup.
        Map<String, String> props = new HashMap<>();
        props.put("connection.pool.min.idle", "-1");

        HikariDataSource pool = HikariDbSource.getInstance(
                dataSource(URL), DB, config(props), "default", "");
        try {
            assertNotNull(pool);
            assertTrue(pool.getMinimumIdle() >= 0,
                    "minimumIdle must remain valid, got " + pool.getMinimumIdle());
        } finally {
            pool.close();
        }
    }

    @Test
    @DisplayName("FM-03.05-5: concurrent getInstance for one key creates exactly one pool")
    public void concurrentGetInstanceCreatesOnePool() throws Exception {
        final int threads = 16;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<HikariDataSource> results = new CopyOnWriteArrayList<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    try {
                        ready.countDown();
                        start.await(10, TimeUnit.SECONDS);
                        results.add(HikariDbSource.getInstance(
                                slowDataSource(URL, 20L), DB, smallPoolConfig(),
                                "default", ""));
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS), "all tasks ready");
            start.countDown();
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertTrue(errors.isEmpty(), "no task may throw: " + errors);
        assertEquals(threads, results.size());
        HikariDataSource first = results.get(0);
        assertNotNull(first);
        for (HikariDataSource s : results) {
            assertSame(first, s,
                    "every concurrent getInstance for the same key must return "
                            + "the same pool instance");
        }

        Map<String, HikariDataSource> registry = staticField("instance");
        String key = HikariDbSource.poolKey(URL, DB);
        assertSame(first, registry.get(key),
                "the registry must hold the single surviving pool");
        int livePools = 0;
        for (HikariDataSource p : registry.values()) {
            if (!p.isClosed()) {
                livePools++;
            }
        }
        assertEquals(1, livePools,
                "no duplicate pool may be left open after the race");
    }

    @Test
    @DisplayName("FM-03.05-5: no ConcurrentModificationException under concurrent access")
    public void concurrentRegistryAccessDoesNotThrowConcurrentModificationException() throws Exception {
        final int threads = 8;
        final int iterations = 50;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int id = i;
                futures.add(executor.submit(() -> {
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        for (int j = 0; j < iterations; j++) {
                            switch ((id + j) % 4) {
                                case 0:
                                    HikariDbSource.getInstance(dataSource(URL), DB,
                                            smallPoolConfig(), "default", "");
                                    break;
                                case 1:
                                    HikariDbSource.printConnectionInfo();
                                    break;
                                case 2:
                                    invokeDropPool(HikariDbSource.poolKey(URL, DB));
                                    break;
                                default:
                                    HikariDbSource.getInstance(DB);
                                    break;
                            }
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        for (Throwable t : errors) {
            assertFalse(t instanceof java.util.ConcurrentModificationException,
                    "concurrent registry access threw: " + t);
        }
        assertTrue(errors.isEmpty(), "no concurrent access may throw: " + errors);
    }

    @Test
    @DisplayName("FM-03.05-5: concurrent getInstance + printConnectionInfo does not CME")
    public void concurrentGetInstanceAndPrintConnectionInfoDoesNotThrow() throws Exception {
        HikariDbSource.getInstance(dataSource(URL), DB, smallPoolConfig(),
                "default", "");
        final int iterations = 20;
        ExecutorService executor = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        try {
            Future<?> writer = executor.submit(() -> {
                try {
                    start.await(10, TimeUnit.SECONDS);
                    for (int j = 0; j < iterations; j++) {
                        String otherUrl = URL + "?iter=" + j;
                        HikariDbSource.getInstance(dataSource(otherUrl), "db" + j,
                                smallPoolConfig(), "default", "");
                    }
                } catch (Throwable t) {
                    errors.add(t);
                }
            });
            Future<?> reader = executor.submit(() -> {
                try {
                    start.await(10, TimeUnit.SECONDS);
                    for (int j = 0; j < iterations; j++) {
                        HikariDbSource.printConnectionInfo();
                    }
                } catch (Throwable t) {
                    errors.add(t);
                }
            });
            start.countDown();
            writer.get(60, TimeUnit.SECONDS);
            reader.get(60, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        assertTrue(errors.isEmpty(),
                "printConnectionInfo concurrent with getInstance must not throw: " + errors);
    }

    @Test
    @DisplayName("FM-03.05-5: dropPool closes the removed pool and clears its per-database pointer")
    public void dropPoolClosesAndRemovesPool() throws Exception {
        HikariDataSource pool = HikariDbSource.getInstance(
                dataSource(URL), DB, smallPoolConfig(), "default", "");
        String key = HikariDbSource.poolKey(URL, DB);
        Map<String, HikariDataSource> registry = staticField("instance");
        assertSame(pool, registry.get(key));

        HikariDataSource beforeClose = registry.get(key);
        invokeDropPool(key);

        assertTrue(beforeClose.isClosed(), "dropPool must close the removed pool");
        assertNull(registry.get(key));
        assertNull(HikariDbSource.getInstance(DB),
                "the database name pointer must be cleared");
    }

    @Test
    @DisplayName("FM-03.05-5: close() closes every pool and clears all registry state")
    public void closeClosesAllPoolsAndClearsRegistry() throws Exception {
        HikariDataSource a = HikariDbSource.getInstance(
                dataSource(URL), DB, smallPoolConfig(), "default", "");
        HikariDataSource b = HikariDbSource.getInstance(
                dataSource(URL), "other_db", smallPoolConfig(), "default", "");

        HikariDbSource.close();

        assertTrue(a.isClosed(), "first pool must be closed");
        assertTrue(b.isClosed(), "second pool must be closed");
        assertTrue(((Map<?, ?>) staticField("instance")).isEmpty());
        assertTrue(((Map<?, ?>) staticField("currentKey")).isEmpty());
        assertTrue(((Set<?>) staticField("liveEndpoints")).isEmpty());
        assertTrue(((Set<?>) staticField("deadEndpoints")).isEmpty());
    }

    @Test
    @DisplayName("FM-03.05-5: close() concurrent with getInstance does not leak or throw")
    public void closeConcurrentWithGetInstanceDoesNotThrow() throws Exception {
        final int threads = 8;
        final int iterations = 20;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int id = i;
                futures.add(executor.submit(() -> {
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        for (int j = 0; j < iterations; j++) {
                            if (id == 0) {
                                HikariDbSource.close();
                            } else {
                                HikariDbSource.getInstance(dataSource(URL), DB,
                                        smallPoolConfig(), "default", "");
                            }
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertTrue(errors.isEmpty(),
                "close concurrent with getInstance must not throw: " + errors);
    }
}
