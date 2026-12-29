package com.altinity.clickhouse.sink.connector.executor;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.db.BaseDbWriter;
import com.altinity.clickhouse.sink.connector.db.DbWriter;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The single-threaded ClickHouseBatchWriter closes the connections it holds.
 *
 * <p>The writer is built once per engine and discarded on stop. It keeps a
 * system connection, one connection per target database and the DbWriter for
 * every table; none of them used to be closed, so every engine restart leaked
 * them for the life of the process.</p>
 *
 * <p>The connection seam {@code openConnection} is overridden with in-memory
 * proxies that record whether they were closed, so no ClickHouse is needed.</p>
 */
public class ClickHouseBatchWriterCloseConnectionsTest {

    private static final AtomicLong UNIQUE = new AtomicLong(System.nanoTime());

    /** A connection proxy that remembers whether close() was called and may refuse to close. */
    private static final class Tracked {
        final Connection connection;
        final AtomicBoolean closed = new AtomicBoolean(false);
        final String database;

        Tracked(String database, boolean refuseClose) {
            this.database = database;
            InvocationHandler handler = (proxy, method, args) -> {
                switch (method.getName()) {
                    case "isClosed":
                        return closed.get();
                    case "close":
                        if (refuseClose) {
                            throw new SQLException("simulated close failure");
                        }
                        closed.set(true);
                        return null;
                    case "prepareStatement":
                        return statement(java.sql.PreparedStatement.class);
                    case "createStatement":
                        return statement(java.sql.Statement.class);
                    case "toString":
                        return "tracked-" + database;
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    default:
                        return defaultValue(method.getReturnType());
                }
            };
            this.connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, handler);
        }
    }

    private static Object statement(Class<?> type) {
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "toString":
                    return "recording-statement";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                case "executeQuery":
                    return emptyResultSet();
                default:
                    return defaultValue(method.getReturnType());
            }
        };
        return Proxy.newProxyInstance(type.getClassLoader(),
                new Class<?>[]{type}, handler);
    }

    private static ResultSet emptyResultSet() {
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "toString":
                    return "empty-result-set";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return defaultValue(method.getReturnType());
            }
        };
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class}, handler);
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        return null;
    }

    /**
     * A writer whose every connection is a tracked proxy. The superclass
     * constructor opens the system connection before this class's field
     * initializers run, so the recorder and the refusing name are static and
     * set before construction.
     */
    private static final class TrackingWriter extends ClickHouseBatchWriter {
        static final List<Tracked> OPENED = Collections.synchronizedList(new ArrayList<>());
        static volatile String refuseCloseFor = "";

        TrackingWriter(ClickHouseSinkConnectorConfig config) {
            super(config, new HashMap<>());
        }

        @Override
        Connection openConnection(String jdbcUrl, String clientName, String database) {
            Tracked t = new Tracked(database, database.equals(refuseCloseFor));
            OPENED.add(t);
            return t.connection;
        }
    }

    private static ClickHouseSinkConnectorConfig config() {
        Map<String, String> props = new HashMap<>();
        ClickHouseSinkConnectorConfig.setDefaultValues(props);
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    private static String uniqueDb(String prefix) {
        return prefix + "_" + UNIQUE.incrementAndGet();
    }

    @Test
    @DisplayName("close() closes the per-database and system connections, forgets them, skips one that refuses, and is idempotent")
    public void closeClosesPerDatabaseAndSystemConnectionsSkipsRefusingAndIsIdempotent() throws Exception {
        String stubborn = uniqueDb("stubborn");
        TrackingWriter.OPENED.clear();
        TrackingWriter.refuseCloseFor = stubborn;
        String dbA = uniqueDb("db_a");
        String dbB = uniqueDb("db_b");

        try (TrackingWriter writer = new TrackingWriter(config())) {
            assertNotNull(writer.getClickHouseConnection(dbA));
            assertNotNull(writer.getClickHouseConnection(dbB));
            assertNotNull(writer.getClickHouseConnection(stubborn));
            assertEquals(3, writer.openDatabaseConnections(), "three per-database connections held");
        }

        assertTrue(writerClosedCount(TrackingWriter.OPENED, dbA) == 1, "dbA closed once");
        assertTrue(writerClosedCount(TrackingWriter.OPENED, dbB) == 1, "dbB closed once");
        assertTrue(writerClosedCount(TrackingWriter.OPENED, "system") == 1, "system closed once");
        assertTrue(writerClosedCount(TrackingWriter.OPENED, stubborn) == 0,
                "the refusing connection was skipped, not rethrown");

        // Idempotent: nothing left to close, nothing thrown.
        TrackingWriter writer2 = new TrackingWriter(config());
        writer2.getClickHouseConnection(dbA);
        writer2.close();
        assertEquals(0, writer2.openDatabaseConnections());
        writer2.close();
        assertEquals(0, writer2.openDatabaseConnections());
    }

    private static int writerClosedCount(List<Tracked> opened, String database) {
        int closed = 0;
        for (Tracked t : opened) {
            if (t.database.equals(database) && t.closed.get()) {
                closed++;
            }
        }
        return closed;
    }

    @Test
    @DisplayName("close() also closes the connection a writer re-acquired after its original became unusable")
    public void closeAlsoClosesWriterReacquiredConnection() throws Exception {
        TrackingWriter.OPENED.clear();
        TrackingWriter.refuseCloseFor = "";
        Map<String, String> props = new HashMap<>();
        ClickHouseSinkConnectorConfig.setDefaultValues(props);
        props.put("errors.max.retries", "0");
        TrackingWriter writer = new TrackingWriter(new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props)));
        String dbA = uniqueDb("db_a");
        Connection original = writer.getClickHouseConnection(dbA);
        assertNotNull(original);

        ClickHouseStruct record = new ClickHouseStruct();
        record.setTopic("srv." + dbA + ".t");
        DbWriter dbWriter = writer.getDbWriterForTable(record.getTopic(), "t", dbA, record, original);
        assertNotNull(dbWriter);
        assertTrue(dbWriter.heldConnection() == original, "the writer starts on the per-database connection");

        Tracked reacquired = new Tracked(dbA + "-reacquired", false);
        Field conn = BaseDbWriter.class.getDeclaredField("conn");
        conn.setAccessible(true);
        conn.set(dbWriter, reacquired.connection);
        assertTrue(dbWriter.heldConnection() == reacquired.connection);

        writer.close();

        assertTrue(reacquired.closed.get(), "the re-acquired connection is closed, not leaked");
        boolean originalClosed = false;
        for (Tracked t : TrackingWriter.OPENED) {
            if (t.connection == original) {
                originalClosed = t.closed.get();
            }
        }
        assertTrue(originalClosed, "the per-database connection is still closed");
        assertEquals(0, writer.openDatabaseConnections());

        // Idempotent: the table writer is forgotten, nothing thrown.
        writer.close();
        assertTrue(reacquired.closed.get());
    }

    /**
     * systemConnection() replaces a cached handle that is unusable. Before
     * this, the old handle was overwritten without being closed: if
     * isClosed() threw while the socket was still open (isUnusable returns
     * true on that SQLException), the connection leaked.
     */
    @Test
    @DisplayName("systemConnection() closes an unusable cached handle before replacing it")
    public void systemConnectionClosesUnusableHandleBeforeReplacing() throws Exception {
        AtomicInteger isClosedCalls = new AtomicInteger();
        AtomicBoolean closed = new AtomicBoolean(false);
        Tracked firstCheckThrows = new Tracked("unusable", false);
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getName().equals("isClosed")) {
                if (isClosedCalls.incrementAndGet() == 1) {
                    throw new SQLException("simulated state-check failure");
                }
                return closed.get();
            }
            if (method.getName().equals("close")) {
                closed.set(true);
                return null;
            }
            if (method.getName().equals("toString")) {
                return "unusable";
            }
            if (method.getName().equals("hashCode")) {
                return System.identityHashCode(proxy);
            }
            if (method.getName().equals("equals")) {
                return proxy == args[0];
            }
            return defaultValue(method.getReturnType());
        };
        Connection unusable = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, handler);
        assertNotNull(firstCheckThrows.connection);

        TrackingWriter.OPENED.clear();
        TrackingWriter.refuseCloseFor = "";
        TrackingWriter writer = new TrackingWriter(config());
        setField(writer, "systemConnection", unusable);

        Method systemConnection = ClickHouseBatchWriter.class.getDeclaredMethod("systemConnection");
        systemConnection.setAccessible(true);
        Connection replacement = (Connection) systemConnection.invoke(writer);

        assertNotNull(replacement);
        assertFalse(replacement == unusable, "the unusable handle was replaced");
        assertTrue(closed.get(), "the unusable handle was closed before replacement");
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = ClickHouseBatchWriter.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
