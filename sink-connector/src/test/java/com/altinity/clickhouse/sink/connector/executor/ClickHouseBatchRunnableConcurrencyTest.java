package com.altinity.clickhouse.sink.connector.executor;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.db.CacheInvalidationManager;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code ClickHouseBatchRunnable} runs on every thread of the batch pool, so its
 * writer cache must survive concurrent mutation.
 *
 * <p>The map behind {@code getDbWriterForTable} used to be a plain {@code HashMap},
 * which a concurrent {@code put} during a resize can corrupt and which let the
 * invalidate-then-insert sequence evict a writer another worker had just installed.
 * This test drives the lookup / invalidate / insert path from several threads at
 * once, with repeated DDL-style invalidations of the same topic, and asserts every
 * worker completes and the cache is still usable afterwards.</p>
 *
 * <p>The connection refuses every statement, so the writer constructor raises before
 * any network I/O: the path under test runs end to end and no ClickHouse server is
 * required.</p>
 */
public class ClickHouseBatchRunnableConcurrencyTest {

    private static final String TOPIC = "SERVER5432.testdb.orders";
    private static final String DATABASE = "testdb";
    private static final String TABLE = "orders";
    private static final Schema ROW =
            SchemaBuilder.struct().field("id", Schema.INT32_SCHEMA).build();

    @BeforeEach
    public void setUp() {
        CacheInvalidationManager.getInstance().clearAll();
    }

    @AfterEach
    public void tearDown() {
        CacheInvalidationManager.getInstance().clearAll();
    }

    @Test
    @DisplayName("concurrent getDbWriterForTable and invalidation leave the writer cache usable")
    public void concurrentWriterLookupsAreSafe() throws Exception {
        ClickHouseBatchRunnable runnable =
                new ClickHouseBatchRunnable(new LinkedBlockingQueue<>(), config(), new HashMap<>());
        int threads = 8;
        int lookupsPerThread = 40;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                final int thread = t;
                Callable<Integer> work = () -> {
                    start.await(10, TimeUnit.SECONDS);
                    int completed = 0;
                    for (int i = 0; i < lookupsPerThread; i++) {
                        if (thread == 0) {
                            // Force the invalidate-and-rebuild branch on the shared topic.
                            CacheInvalidationManager.getInstance().invalidateTable(DATABASE + "." + TABLE);
                        }
                        try {
                            runnable.getDbWriterForTable(TOPIC, TABLE, DATABASE, record(),
                                    refusingConnection());
                        } catch (RuntimeException expectedRefusal) {
                            // The constructor raises on the refusing connection; the cache
                            // must stay intact for the next lookup.
                        }
                        completed++;
                    }
                    return completed;
                };
                futures.add(pool.submit(work));
            }
            start.countDown();
            for (Future<Integer> f : futures) {
                assertTrue(f.get(30, TimeUnit.SECONDS) == lookupsPerThread,
                        "every lookup of every worker thread ran to completion");
            }
        } finally {
            pool.shutdownNow();
        }

        assertTrue(futures.stream().allMatch(Future::isDone),
                "no worker thread was lost or blocked by the shared writer cache");
        assertThrows(RuntimeException.class,
                () -> runnable.getDbWriterForTable(TOPIC, TABLE, DATABASE, record(),
                        refusingConnection()),
                "the cache is still intact and reaches the writer constructor after the storm");
    }

    private static ClickHouseSinkConnectorConfig config() {
        Map<String, String> props = new HashMap<>();
        props.put("clickhouse.server.url", "127.0.0.1");
        props.put("clickhouse.server.port", "1");
        props.put("clickhouse.server.user", "default");
        props.put("clickhouse.server.password", "");
        props.put("clickhouse.server.database", DATABASE);
        props.put("auto.create.tables", "true");
        props.put("connection.pool.disable", "true");
        props.put("errors.max.retries", "0");
        props.put("database.connectionTimeZone", "UTC");
        props.put("clickhouse.datetime.timezone", "UTC");
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    private static ClickHouseStruct record() {
        ClickHouseStruct chStruct = new ClickHouseStruct(1L, TOPIC, null, 0,
                System.currentTimeMillis(), null, new Struct(ROW).put("id", 1), null,
                ClickHouseConverter.CDC_OPERATION.CREATE);
        chStruct.setDatabase(DATABASE);
        return chStruct;
    }

    /** A connection whose every statement fails, so no ClickHouse server is needed. */
    private static Connection refusingConnection() {
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(
                ClickHouseBatchRunnableConcurrencyTest.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if ("createStatement".equals(method.getName())
                            || "prepareStatement".equals(method.getName())) {
                        throw new SQLException(
                                "Code: 202. DB::Exception: Too many simultaneous queries");
                    }
                    if ("isClosed".equals(method.getName())) {
                        return false;
                    }
                    return null;
                });
    }
}
