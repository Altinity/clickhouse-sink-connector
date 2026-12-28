package com.altinity.clickhouse.debezium.embedded;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Unit tests for {@link ITCommon#waitForRowCountEquals} and its contrast with
 * {@link ITCommon#waitForRowCount} when waiting for a row count to drop to zero
 * after rows are removed.
 */
class ITCommonWaitForRowCountTest {

    private static Connection stubCountConnection(long[] sequence, AtomicInteger calls) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        return stubPreparedStatement(sequence, calls);
                    }
                    return null;
                }
        );
    }

    private static PreparedStatement stubPreparedStatement(long[] sequence, AtomicInteger calls) {
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    if ("executeQuery".equals(method.getName())) {
                        int idx = Math.min(calls.getAndIncrement(), sequence.length - 1);
                        return stubResultSet(sequence[idx]);
                    }
                    return null;
                }
        );
    }

    private static ResultSet stubResultSet(long value) {
        return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> {
                    if ("next".equals(method.getName())) {
                        return true;
                    }
                    if ("getLong".equals(method.getName())) {
                        return value;
                    }
                    return null;
                }
        );
    }

    @Test
    void waitForRowCountWithZeroFloorReturnsImmediatelyBeforeTableEmpty() {
        AtomicInteger calls = new AtomicInteger();
        Connection conn = stubCountConnection(new long[]{2L, 0L}, calls);

        long count = ITCommon.waitForRowCount(conn, "select count(*) from public.tm", 0, 5_000, 10);

        assertEquals(2L, count);
        assertEquals(1, calls.get());
    }

    @Test
    void waitForRowCountEqualsPollsUntilCountDropsToZero() {
        AtomicInteger calls = new AtomicInteger();
        Connection conn = stubCountConnection(new long[]{2L, 2L, 0L}, calls);

        long count = ITCommon.waitForRowCountEquals(conn, "select count(*) from public.tm", 0, 5_000, 10);

        assertEquals(0L, count);
        assertEquals(3, calls.get());
    }

    @Test
    void waitForRowCountEqualsReturnsLastObservedCountOnTimeout() {
        AtomicInteger calls = new AtomicInteger();
        Connection conn = stubCountConnection(new long[]{2L}, calls);

        long count = ITCommon.waitForRowCountEquals(conn, "select count(*) from public.tm", 0, 50, 10);

        assertEquals(2L, count);
    }
}
