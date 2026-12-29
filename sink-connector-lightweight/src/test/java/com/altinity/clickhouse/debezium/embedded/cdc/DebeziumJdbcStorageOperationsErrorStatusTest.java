package com.altinity.clickhouse.debezium.embedded.cdc;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link DebeziumJdbcStorageOperations#getErrorTableStatus(Connection, Properties)}
 * backing {@code GET /show-slave-status} and {@code show_slave_status}.
 */
public class DebeziumJdbcStorageOperationsErrorStatusTest {

    private static final class StubJdbc {
        final List<String> queries = new ArrayList<>();
        final AtomicBoolean stmtClosed = new AtomicBoolean();
        final AtomicBoolean rsClosed = new AtomicBoolean();
        final Connection connection;

        StubJdbc(List<String> columns, List<Object[]> rows, SQLException executeError, SQLException getObjectError) {
            ResultSetMetaData md = (ResultSetMetaData) Proxy.newProxyInstance(
                    ResultSetMetaData.class.getClassLoader(),
                    new Class<?>[]{ResultSetMetaData.class},
                    (proxy, method, args) -> {
                        if ("getColumnCount".equals(method.getName())) {
                            return columns.size();
                        }
                        if ("getColumnName".equals(method.getName())) {
                            return columns.get((Integer) args[0] - 1);
                        }
                        return defaultValue(method.getReturnType());
                    });

            int[] cursor = {-1};
            ResultSet rs = (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "getMetaData":
                                return md;
                            case "next":
                                cursor[0]++;
                                return cursor[0] < rows.size();
                            case "getObject":
                                if (getObjectError != null) {
                                    throw getObjectError;
                                }
                                String colName = String.valueOf(args[0]);
                                int idx = columns.indexOf(colName);
                                return rows.get(cursor[0])[idx];
                            case "close":
                                rsClosed.set(true);
                                return null;
                            case "isClosed":
                                return rsClosed.get();
                            case "toString":
                                return "StubResultSet";
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });

            PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                    PreparedStatement.class.getClassLoader(),
                    new Class<?>[]{PreparedStatement.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "executeQuery":
                                if (executeError != null) {
                                    throw executeError;
                                }
                                return rs;
                            case "close":
                                stmtClosed.set(true);
                                return null;
                            case "isClosed":
                                return stmtClosed.get();
                            case "toString":
                                return "StubPreparedStatement";
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });

            this.connection = (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if ("prepareStatement".equals(method.getName()) && args != null && args.length >= 1) {
                            queries.add(String.valueOf(args[0]));
                            return ps;
                        }
                        if ("toString".equals(method.getName())) {
                            return "StubConnection";
                        }
                        return defaultValue(method.getReturnType());
                    });
        }
    }

    @Test
    @DisplayName("Unset default.error.table queries system.replica_source_error newest-first and closes resources")
    void unsetErrorTableQueriesDefaultSystemTableLatestFirst() throws Exception {
        List<String> cols = List.of("error_timestamp", "error", "offset_key", "binlog_position");
        List<Object[]> rows = Collections.singletonList(new Object[]{
                Timestamp.valueOf("2026-12-29 12:34:56.789"),
                "boom",
                "connector-a",
                BigInteger.valueOf(42L)
        });
        StubJdbc stub = new StubJdbc(cols, rows, null, null);

        String json = new DebeziumJdbcStorageOperations().getErrorTableStatus(stub.connection, new Properties());

        assertEquals(Collections.singletonList(
                "SELECT * FROM `system`.`replica_source_error` ORDER BY error_timestamp DESC LIMIT 1"),
                stub.queries);
        assertTrue(stub.rsClosed.get(), "ResultSet must be closed");
        assertTrue(stub.stmtClosed.get(), "PreparedStatement must be closed");

        JSONArray parsed = (JSONArray) new JSONParser().parse(json);
        assertEquals(1, parsed.size());
        JSONObject row = (JSONObject) parsed.get(0);
        assertEquals("boom", row.get("error"));
        assertEquals("connector-a", row.get("offset_key"));
        assertEquals(42L, row.get("binlog_position"));
        assertEquals("2026-12-29 12:34:56.789", row.get("error_timestamp"));
    }

    @Test
    @DisplayName("Configured error table name is qualified in system and backtick-escaped")
    void customErrorTableWithBacktickIsQuotedAndEscaped() throws Exception {
        StubJdbc stub = new StubJdbc(List.of("error"), Collections.emptyList(), null, null);
        Properties props = new Properties();
        props.setProperty(ClickHouseSinkConnectorConfigVariables.ERROR_TABLE_NAME.toString(), "err`table");

        String json = new DebeziumJdbcStorageOperations().getErrorTableStatus(stub.connection, props);

        assertEquals("[]", json);
        assertEquals(Collections.singletonList(
                "SELECT * FROM `system`.`err``table` ORDER BY error_timestamp DESC LIMIT 1"),
                stub.queries);
        assertTrue(stub.rsClosed.get(), "ResultSet must be closed");
        assertTrue(stub.stmtClosed.get(), "PreparedStatement must be closed");
    }

    @Test
    @DisplayName("Non-primitive values, quotes, nulls, and NaN serialize as valid JSON")
    void nonPrimitiveColumnValuesProduceValidJson() throws Exception {
        List<String> cols = List.of("error_timestamp", "local_ts", "non_finite", "nullable_col", "error", "big_num");
        LocalDateTime localTs = LocalDateTime.of(2026, 12, 29, 12, 34, 56);
        List<Object[]> rows = Collections.singletonList(new Object[]{
                Timestamp.valueOf("2026-12-29 12:34:56.789"),
                localTs,
                Double.NaN,
                null,
                "boom \"quoted\"\nline2",
                new BigInteger("18446744073709551615")
        });
        StubJdbc stub = new StubJdbc(cols, rows, null, null);

        String json = new DebeziumJdbcStorageOperations().getErrorTableStatus(stub.connection, new Properties());

        JSONArray parsed = (JSONArray) new JSONParser().parse(json);
        JSONObject row = (JSONObject) parsed.get(0);
        assertEquals("2026-12-29 12:34:56.789", row.get("error_timestamp"));
        assertEquals(localTs.toString(), row.get("local_ts"));
        assertEquals("NaN", row.get("non_finite"));
        assertNull(row.get("nullable_col"));
        assertEquals("boom \"quoted\"\nline2", row.get("error"));
        assertEquals("18446744073709551615", String.valueOf(row.get("big_num")));
    }

    @Test
    @DisplayName("SQLException reading a column propagates instead of returning partial JSON and still closes resources")
    void getObjectSqlExceptionPropagatesAndClosesResources() {
        List<String> cols = List.of("error");
        List<Object[]> rows = Collections.singletonList(new Object[]{"boom"});
        StubJdbc stub = new StubJdbc(cols, rows, null, new SQLException("column read failed"));

        SQLException ex = assertThrows(SQLException.class,
                () -> new DebeziumJdbcStorageOperations().getErrorTableStatus(stub.connection, new Properties()));

        assertEquals("column read failed", ex.getMessage());
        assertTrue(stub.rsClosed.get(), "ResultSet must be closed on failure");
        assertTrue(stub.stmtClosed.get(), "PreparedStatement must be closed on failure");
    }

    @Test
    @DisplayName("SQLException executing query propagates instead of returning empty string and closes statement")
    void executeQuerySqlExceptionPropagatesAndClosesStatement() {
        StubJdbc stub = new StubJdbc(List.of("error"), Collections.emptyList(),
                new SQLException("UNKNOWN_TABLE"), null);

        SQLException ex = assertThrows(SQLException.class,
                () -> new DebeziumJdbcStorageOperations().getErrorTableStatus(stub.connection, new Properties()));

        assertEquals("UNKNOWN_TABLE", ex.getMessage());
        assertTrue(stub.stmtClosed.get(), "PreparedStatement must be closed on failure");
    }

    @Test
    @DisplayName("Null connection returns empty string without throwing")
    void nullConnectionReturnsEmptyString() throws Exception {
        assertEquals("", new DebeziumJdbcStorageOperations().getErrorTableStatus(null, new Properties()));
    }

    private static Object defaultValue(Class<?> returnType) {
        if (!returnType.isPrimitive() || returnType == void.class) {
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
        if (returnType == double.class) {
            return 0.0d;
        }
        if (returnType == float.class) {
            return 0.0f;
        }
        if (returnType == short.class) {
            return (short) 0;
        }
        if (returnType == byte.class) {
            return (byte) 0;
        }
        if (returnType == char.class) {
            return '\0';
        }
        return null;
    }
}
