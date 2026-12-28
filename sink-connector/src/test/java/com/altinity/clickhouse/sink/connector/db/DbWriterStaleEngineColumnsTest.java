package com.altinity.clickhouse.sink.connector.db;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 08.01 section 3.2: a metadata REFRESH whose engine read
 * comes back empty must not leave the PREVIOUS engine's version / sign / delete
 * columns bound into the cached writer.
 *
 * <p>{@code configureEngineSpecificColumns()} nulls the four fields at its
 * start, but returns early when the engine is null -- so the reset only ran
 * after a successful engine read. Trace: a table cached as
 * {@code ReplacingMergeTree(_version, is_deleted)} is dropped between the column
 * read and the engine read of one refresh; the refresh sets {@code engine = null}
 * and the four fields kept the dropped table's values. They now reset at the TOP
 * of {@code updateColumnNameToDataTypeMap()}, before any read, so every exit
 * leaves them consistent with the engine actually resolved.</p>
 */
public class DbWriterStaleEngineColumnsTest {

    private static final String DATABASE = "testdb";
    private static final String TABLE = "orders";

    private static final Schema ROW_SCHEMA = SchemaBuilder.struct()
            .field("id", Schema.INT32_SCHEMA)
            .build();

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

    /**
     * A catalog whose engine read can be made to fail WITHOUT throwing, the way
     * {@code getTableEngineUsingShowTable} returns an empty pair on exhaustion.
     */
    private static final class Catalog {

        private volatile String[][] columns = new String[0][];
        /** When true the engine query answers no rows at all (the empty-pair case). */
        private volatile boolean engineUnreadable;

        void define(String[]... columns) {
            this.columns = columns;
        }

        void makeEngineUnreadable() {
            this.engineUnreadable = true;
        }

        ResultSet answer(String sql) throws SQLException {
            String normalized = sql.toLowerCase(Locale.ROOT);
            if (normalized.contains("is_in_sorting_key")) {
                return rows();
            }
            if (normalized.contains("system.databases")) {
                return rows(new String[]{DATABASE});
            }
            if (normalized.contains("engine_full")) {
                return engineUnreadable ? rows() : rows(new String[]{"ReplacingMergeTree(_version, is_deleted)"});
            }
            if (normalized.contains("count()")) {
                // The table still exists: this is the "metadata unreadable" case.
                return rows(new String[]{"1"});
            }
            if (normalized.contains("system.columns")) {
                return rows(columns);
            }
            throw new SQLException("The catalog fake has no answer for: " + sql);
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
                                return "catalog-connection";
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
                        return "catalog-statement";
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    default:
                        return defaultValue(method.getReturnType());
                }
            };
            return (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(),
                    new Class<?>[]{Statement.class}, handler);
        }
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
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == char.class) {
            return (char) 0;
        }
        return null;
    }

    private static ClickHouseSinkConnectorConfig config() {
        Map<String, String> props = new HashMap<>();
        props.put("clickhouse.server.url", "127.0.0.1");
        props.put("clickhouse.server.port", "1");
        props.put("clickhouse.server.user", "default");
        props.put("clickhouse.server.password", "");
        props.put("clickhouse.server.database", DATABASE);
        props.put("auto.create.tables", "false");
        props.put("single.threaded", "true");
        props.put("connection.pool.disable", "true");
        props.put("errors.max.retries", "1");
        props.put("connector.class",
                "com.altinity.clickhouse.sink.connector.ClickHouseSinkConnector");
        ClickHouseSinkConnectorConfig.setDefaultValues(props);
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    @Test
    @DisplayName("An engine read that comes back empty clears the previous engine's columns")
    public void emptyEngineReadClearsThePreviousEngineColumns() throws SQLException {
        Catalog catalog = new Catalog();
        catalog.define(new String[]{"id", "Int32"},
                new String[]{"_version", "UInt64"},
                new String[]{"is_deleted", "UInt8"});
        DbWriter writer = new DbWriter("127.0.0.1", 1, DATABASE, TABLE, "default", "",
                config(), null, catalog.connection());

        assertEquals("_version", writer.getVersionColumn(), "precondition: resolved from the engine");
        assertEquals("is_deleted", writer.getReplacingMergeTreeDeleteColumn());
        assertTrue(writer.isReplacingMergeTreeWithIsDeletedColumn());

        // The engine read now answers nothing at all -- no exception.
        catalog.makeEngineUnreadable();
        try {
            writer.updateColumnNameToDataTypeMap();
        } catch (RuntimeException expected) {
            // The refresh reports the unresolved metadata; what matters is the
            // state it leaves behind.
        }

        assertNull(writer.getVersionColumn(),
                "the previous engine's version column must not survive a refresh that resolved no "
                        + "engine: a later INSERT would bind it against a table that no longer has it");
        assertNull(writer.getReplacingMergeTreeDeleteColumn(),
                "a stale delete column makes the connector write a flag the current engine ignores");
        assertFalse(writer.isReplacingMergeTreeWithIsDeletedColumn());
        assertNull(writer.getSignColumn());
        assertFalse(writer.wasTableMetaDataRetrieved(),
                "an unresolved engine is not retrieved metadata");
    }

    @Test
    @DisplayName("A refresh that finds the table gone also clears the engine columns")
    public void tableDropClearsTheEngineColumns() throws SQLException {
        Catalog catalog = new Catalog();
        catalog.define(new String[]{"id", "Int32"},
                new String[]{"_version", "UInt64"},
                new String[]{"is_deleted", "UInt8"});
        DbWriter writer = new DbWriter("127.0.0.1", 1, DATABASE, TABLE, "default", "",
                config(), null, catalog.connection());
        assertEquals("_version", writer.getVersionColumn());

        // The table is dropped: no columns, no engine, and the presence probe says absent.
        catalog.define();
        catalog.makeEngineUnreadable();
        boolean threw = false;
        try {
            writer.updateColumnNameToDataTypeMap();
        } catch (RuntimeException e) {
            threw = true;
        }
        assertTrue(threw, "an unresolved writer is reported, not silently returned");

        assertNull(writer.getVersionColumn(),
                "a dropped table's version column must not stay bound to the cached writer");
        assertNull(writer.getReplacingMergeTreeDeleteColumn());
        assertFalse(writer.isReplacingMergeTreeWithIsDeletedColumn());
    }
}
