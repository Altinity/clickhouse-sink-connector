package com.altinity.clickhouse.sink.connector.db;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import org.junit.Assert;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Regression tests for error-table name resolution and quoting: the DDL path
 * used to pass a null name straight into the INSERT (targeting system.`null`),
 * and callers outside this package need the exact same quoting helper so
 * {@code /show-slave-status} reads the table {@link ErrorLogger} creates and
 * populates.
 */
public class ErrorLoggerTableNameTest {

    @Test
    public void nullNameFallsBackToDefault() {
        Assert.assertEquals(ErrorLogger.DEFAULT_ERROR_TABLE,
                ErrorLogger.resolveErrorTableName(null));
    }

    @Test
    public void emptyNameFallsBackToDefault() {
        Assert.assertEquals(ErrorLogger.DEFAULT_ERROR_TABLE,
                ErrorLogger.resolveErrorTableName(""));
    }

    @Test
    public void whitespaceNameFallsBackToDefault() {
        Assert.assertEquals(ErrorLogger.DEFAULT_ERROR_TABLE,
                ErrorLogger.resolveErrorTableName("   "));
    }

    @Test
    public void literalNullStringFallsBackToDefault() {
        // props.getProperty stringification can surface the literal "null".
        Assert.assertEquals(ErrorLogger.DEFAULT_ERROR_TABLE,
                ErrorLogger.resolveErrorTableName("null"));
        Assert.assertEquals(ErrorLogger.DEFAULT_ERROR_TABLE,
                ErrorLogger.resolveErrorTableName("NULL"));
        Assert.assertEquals(ErrorLogger.DEFAULT_ERROR_TABLE,
                ErrorLogger.resolveErrorTableName(" null "));
    }

    @Test
    public void configuredNameIsHonoredAndTrimmed() {
        Assert.assertEquals("my_error_table",
                ErrorLogger.resolveErrorTableName("my_error_table"));
        Assert.assertEquals("my_error_table",
                ErrorLogger.resolveErrorTableName("  my_error_table  "));
    }

    @Test
    public void qualifiedErrorTableUsesSystemDbAndEscapesBackticks() {
        Assert.assertEquals("`system`.`replica_source_error`",
                ErrorLogger.qualifiedErrorTable(null));
        Assert.assertEquals("`system`.`my``error`",
                ErrorLogger.qualifiedErrorTable("my`error"));
    }

    @Test
    public void createAndLogUseSameQualifiedEscapedTable() throws Exception {
        List<String> executedSql = new ArrayList<>();
        Statement stmt = (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[]{Statement.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("execute".equals(name) && args != null && args.length == 1) {
                        executedSql.add(String.valueOf(args[0]));
                        return false;
                    }
                    if ("toString".equals(name)) {
                        return "StubStatement";
                    }
                    return defaultValue(method.getReturnType());
                });
        PreparedStatement pstmt = (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("execute".equals(name)) {
                        return false;
                    }
                    if ("toString".equals(name)) {
                        return "StubPreparedStatement";
                    }
                    return defaultValue(method.getReturnType());
                });
        Connection conn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("createStatement".equals(name)) {
                        return stmt;
                    }
                    if ("prepareStatement".equals(name) && args != null && args.length >= 1) {
                        executedSql.add(String.valueOf(args[0]));
                        return pstmt;
                    }
                    if ("toString".equals(name)) {
                        return "StubConnection";
                    }
                    return defaultValue(method.getReturnType());
                });

        Map<String, String> props = ZoneFixtures.withZones(new HashMap<>());
        props.put("default.error.table", "my`error");
        ClickHouseSinkConnectorConfig config = new ClickHouseSinkConnectorConfig(props);

        ErrorLogger.createErrorTable(conn, config);
        ErrorLogger.logError(conn, "boom", null, "db", "SELECT 1", "conn-1", "my`error");

        Assert.assertEquals(2, executedSql.size());
        Assert.assertTrue("CREATE must target escaped system table: " + executedSql.get(0),
                executedSql.get(0).contains("CREATE TABLE IF NOT EXISTS `system`.`my``error`"));
        Assert.assertTrue("INSERT must target escaped system table: " + executedSql.get(1),
                executedSql.get(1).startsWith("INSERT INTO `system`.`my``error`"));
    }

    private static Object defaultValue(Class<?> returnType) {
        if (!returnType.isPrimitive() || returnType == void.class) {
            return null;
        }
        if (returnType == boolean.class) {
            return false;
        }
        if (returnType == byte.class) {
            return (byte) 0;
        }
        if (returnType == short.class) {
            return (short) 0;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == long.class) {
            return 0L;
        }
        if (returnType == float.class) {
            return 0.0f;
        }
        if (returnType == double.class) {
            return 0.0d;
        }
        if (returnType == char.class) {
            return '\0';
        }
        return null;
    }
}
