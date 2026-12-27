package com.altinity.clickhouse.sink.connector.db;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for the concurrent auto-create / concurrent drop metadata
 * races in {@link DbWriter} construction and
 * {@link DbWriter#updateColumnNameToDataTypeMap()}.
 *
 * <p>When multiple worker threads construct {@link DbWriter} for a brand-new
 * auto-created table concurrently, reading {@code system.columns} before
 * {@code system.tables.engine_full} allowed a thread to observe an empty column
 * map before another thread created the table, then observe the newly created
 * {@code ReplacingMergeTree(_version, _sign)} engine and throw
 * {@code UnversionedReplacingMergeTreeException (table columns: [])}.</p>
 */
public class DbWriterConcurrentAutoCreateRaceTest {

    private static final String DATABASE = "public";
    private static final String TABLE = "tm";

    private static final String[][] TABLE_COLUMNS = new String[][]{
            new String[]{"id", "UUID"},
            new String[]{"_version", "UInt64"},
            new String[]{"_sign", "UInt8"}
    };

    @BeforeEach
    public void setUp() {
        DBMetadata.setMaxRetries(1);
        HikariDbSource.close();
        CacheInvalidationManager.getInstance().clearAll();
    }

    @AfterEach
    public void tearDown() {
        DBMetadata.setMaxRetries(10);
        HikariDbSource.close();
        CacheInvalidationManager.getInstance().clearAll();
    }

    private static ClickHouseSinkConnectorConfig config(boolean autoCreate) {
        Map<String, String> props = new HashMap<>();
        props.put("clickhouse.server.url", "127.0.0.1");
        props.put("clickhouse.server.port", "1");
        props.put("clickhouse.server.user", "default");
        props.put("clickhouse.server.password", "");
        props.put("clickhouse.server.database", DATABASE);
        props.put("auto.create.tables", String.valueOf(autoCreate));
        props.put("auto.create.tables.replicated", "false");
        props.put("single.threaded", "true");
        props.put("connection.pool.disable", "true");
        props.put("errors.max.retries", "1");
        props.put("connector.class",
                "com.altinity.clickhouse.sink.connector.ClickHouseSinkConnector");
        ClickHouseSinkConnectorConfig.setDefaultValues(props);
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    private static final class RacingCatalog {

        private volatile boolean tableExists;
        private volatile Runnable onFirstPresenceProbe;
        private volatile Runnable onFirstEngineRead;
        private final AtomicBoolean presenceHookFired = new AtomicBoolean(false);
        private final AtomicBoolean engineHookFired = new AtomicBoolean(false);

        void setTableExists(boolean exists) {
            this.tableExists = exists;
        }

        void onFirstPresenceProbe(Runnable hook) {
            this.onFirstPresenceProbe = hook;
            this.presenceHookFired.set(false);
        }

        void onFirstEngineRead(Runnable hook) {
            this.onFirstEngineRead = hook;
            this.engineHookFired.set(false);
        }

        ResultSet answer(String sql) throws SQLException {
            String normalized = sql.toLowerCase(Locale.ROOT);
            if (normalized.contains("is_in_sorting_key")) {
                return tableExists ? rows(new String[]{"id"}) : rows();
            }
            if (normalized.contains("system.databases")) {
                return rows(new String[]{DATABASE});
            }
            if (normalized.contains("engine_full")) {
                boolean existsNow = tableExists;
                Runnable hook = onFirstEngineRead;
                if (hook != null && engineHookFired.compareAndSet(false, true)) {
                    hook.run();
                }
                return existsNow
                        ? rows(new String[]{"ReplacingMergeTree(_version, _sign)"})
                        : rows();
            }
            if (normalized.contains("count()")) {
                boolean existsNow = tableExists;
                Runnable hook = onFirstPresenceProbe;
                if (hook != null && presenceHookFired.compareAndSet(false, true)) {
                    hook.run();
                }
                return rows(new String[]{existsNow ? "1" : "0"});
            }
            if (normalized.contains("system.columns")) {
                return tableExists ? rows(TABLE_COLUMNS) : rows();
            }
            throw new SQLException("Unexpected catalog query: " + sql);
        }

        Connection connection() {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "createStatement":
                                return statement();
                            case "isClosed":
                                return false;
                            case "isValid":
                                return true;
                            case "getAutoCommit":
                                return true;
                            case "toString":
                                return "racing-catalog-connection";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }

        private Statement statement() {
            InvocationHandler handler = (proxy, method, args) -> {
                switch (method.getName()) {
                    case "executeQuery":
                        return answer((String) args[0]);
                    case "toString":
                        return "racing-catalog-statement";
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    default:
                        return defaultValue(method.getReturnType());
                }
            };
            return (Statement) Proxy.newProxyInstance(
                    Statement.class.getClassLoader(), new Class<?>[]{Statement.class}, handler);
        }

        private static ResultSet rows(String[]... rows) {
            int[] cursor = {-1};
            return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "next":
                                return ++cursor[0] < rows.length;
                            case "getString":
                                if (args[0] instanceof Integer) {
                                    return rows[cursor[0]][(Integer) args[0] - 1];
                                }
                                if ("name".equals(args[0])) {
                                    return rows[cursor[0]][0];
                                }
                                if ("type".equals(args[0])) {
                                    return rows[cursor[0]][1];
                                }
                                return "";
                            case "getLong":
                                return Long.parseLong(rows[cursor[0]][0]);
                            case "close":
                                return null;
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }

        private static Object defaultValue(Class<?> returnType) {
            if (!returnType.isPrimitive()) {
                return null;
            }
            if (returnType == boolean.class) {
                return false;
            }
            if (returnType == int.class) {
                return 0;
            }
            if (returnType == long.class) {
                return 0L;
            }
            return 0;
        }
    }

    @Test
    @DisplayName("Constructor succeeds when another worker creates the table between metadata reads")
    public void constructorSurvivesConcurrentAutoCreateBetweenReads() {
        // Interleaving 1 (exact production crash): table does not exist during
        // getColumnsDataTypesForTable() (system.columns empty, system.tables count=0),
        // then another worker creates it right before getTableEngine().
        // Before the fix, DbWriter.<init> threw UnversionedReplacingMergeTreeException
        // with "table columns: []".
        RacingCatalog columnsFirstCatalog = new RacingCatalog();
        columnsFirstCatalog.setTableExists(false);
        columnsFirstCatalog.onFirstPresenceProbe(() -> columnsFirstCatalog.setTableExists(true));

        DbWriter writer1 = new DbWriter("127.0.0.1", 1, DATABASE, TABLE, "default", "",
                config(false), null, columnsFirstCatalog.connection());
        assertEquals(DBMetadata.TABLE_ENGINE.REPLACING_MERGE_TREE, writer1.getEngine());
        assertEquals("_version", writer1.getVersionColumn(),
                "must reconcile columns when another worker creates the table before engine read");
        assertTrue(writer1.getColumnNameToDataTypeMap().containsKey("_version"));
        assertTrue(writer1.getColumnNameToDataTypeMap().containsKey("_sign"));

        // Interleaving 2: table appears right after the initial getTableEngine()
        // read (e.g. another worker finishes auto-create concurrently).
        RacingCatalog engineFirstCatalog = new RacingCatalog();
        engineFirstCatalog.setTableExists(false);
        engineFirstCatalog.onFirstEngineRead(() -> engineFirstCatalog.setTableExists(true));

        DbWriter writer2 = new DbWriter("127.0.0.1", 1, DATABASE, TABLE, "default", "",
                config(false), null, engineFirstCatalog.connection());
        assertEquals(DBMetadata.TABLE_ENGINE.REPLACING_MERGE_TREE, writer2.getEngine());
        assertEquals("_version", writer2.getVersionColumn());
        assertTrue(writer2.getColumnNameToDataTypeMap().containsKey("_version"));
        assertTrue(writer2.getColumnNameToDataTypeMap().containsKey("_sign"));
    }

    @Test
    @DisplayName("updateColumnNameToDataTypeMap survives concurrent table creation between reads")
    public void refreshSurvivesConcurrentCreateBetweenReads() throws SQLException {
        RacingCatalog catalog = new RacingCatalog();
        catalog.setTableExists(false);

        DbWriter writer = new DbWriter("127.0.0.1", 1, DATABASE, TABLE, "default", "",
                config(false), null, catalog.connection());
        assertNull(writer.getEngine());

        // Table appears right after the first metadata probe during refresh.
        // Before the fix, columns were read first (empty) and engine second
        // (ReplacingMergeTree), throwing UnversionedReplacingMergeTreeException.
        catalog.onFirstPresenceProbe(() -> catalog.setTableExists(true));
        catalog.onFirstEngineRead(() -> catalog.setTableExists(true));

        writer.updateColumnNameToDataTypeMap();

        assertEquals(DBMetadata.TABLE_ENGINE.REPLACING_MERGE_TREE, writer.getEngine());
        assertEquals("_version", writer.getVersionColumn());
        assertTrue(writer.getColumnNameToDataTypeMap().containsKey("_version"));
        assertTrue(writer.getColumnNameToDataTypeMap().containsKey("_sign"));
    }

    @Test
    @DisplayName("updateColumnNameToDataTypeMap survives concurrent table drop between engine and column reads")
    public void refreshSurvivesConcurrentDropBetweenEngineAndColumnReads() throws SQLException {
        RacingCatalog catalog = new RacingCatalog();
        catalog.setTableExists(true);

        DbWriter writer = new DbWriter("127.0.0.1", 1, DATABASE, TABLE, "default", "",
                config(false), null, catalog.connection());
        assertEquals(DBMetadata.TABLE_ENGINE.REPLACING_MERGE_TREE, writer.getEngine());
        assertEquals("_version", writer.getVersionColumn());

        // Table exists during engine_full read, then is dropped before system.columns read.
        catalog.onFirstEngineRead(() -> catalog.setTableExists(false));

        writer.updateColumnNameToDataTypeMap();

        assertNull(writer.getEngine(),
                "a table dropped between engine and column reads must leave engine null");
        assertNull(writer.getVersionColumn());
        assertTrue(writer.getColumnNameToDataTypeMap().isEmpty());
    }
}
