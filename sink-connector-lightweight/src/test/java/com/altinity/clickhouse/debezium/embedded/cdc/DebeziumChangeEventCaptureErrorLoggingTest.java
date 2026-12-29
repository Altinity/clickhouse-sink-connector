package com.altinity.clickhouse.debezium.embedded.cdc;

import com.altinity.clickhouse.debezium.embedded.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that engine-level failures handled in
 * {@link DebeziumChangeEventCapture#handleEngineCompletion} are recorded in
 * the ClickHouse error table when {@code error.logging.enable=true} so
 * {@code show_slave_status} reflects them.
 */
public class DebeziumChangeEventCaptureErrorLoggingTest {

    private static final class RecordingConnection {
        final List<String> statements = new ArrayList<>();
        final List<Map<Integer, Object>> insertParams = new ArrayList<>();
        final Connection connection;

        RecordingConnection(SQLException failure) {
            Statement stmt = (Statement) Proxy.newProxyInstance(
                    Statement.class.getClassLoader(),
                    new Class<?>[]{Statement.class},
                    (proxy, method, args) -> {
                        if ("execute".equals(method.getName()) && args != null && args.length == 1) {
                            if (failure != null) {
                                throw failure;
                            }
                            statements.add(String.valueOf(args[0]));
                            return false;
                        }
                        if ("toString".equals(method.getName())) {
                            return "RecordingStatement";
                        }
                        return defaultValue(method.getReturnType());
                    });

            this.connection = (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if ("createStatement".equals(method.getName())) {
                            return stmt;
                        }
                        if ("prepareStatement".equals(method.getName()) && args != null && args.length >= 1) {
                            if (failure != null) {
                                throw failure;
                            }
                            String sql = String.valueOf(args[0]);
                            statements.add(sql);
                            Map<Integer, Object> params = new HashMap<>();
                            return Proxy.newProxyInstance(
                                    PreparedStatement.class.getClassLoader(),
                                    new Class<?>[]{PreparedStatement.class},
                                    (pProxy, pMethod, pArgs) -> {
                                        String m = pMethod.getName();
                                        if (("setString".equals(m) || "setLong".equals(m))
                                                && pArgs != null && pArgs.length == 2) {
                                            params.put((Integer) pArgs[0], pArgs[1]);
                                            return null;
                                        }
                                        if ("execute".equals(m)) {
                                            insertParams.add(params);
                                            return false;
                                        }
                                        if ("toString".equals(m)) {
                                            return "RecordingPreparedStatement";
                                        }
                                        return defaultValue(pMethod.getReturnType());
                                    });
                        }
                        if ("toString".equals(method.getName())) {
                            return "RecordingConnection";
                        }
                        return defaultValue(method.getReturnType());
                    });
        }
    }

    private int savedMaxRetries;
    private int savedSleep;
    private IntConsumer savedHook;
    private final List<Integer> exitCodes = new ArrayList<>();

    @BeforeEach
    void arm() {
        savedMaxRetries = DebeziumChangeEventCapture.MAX_RETRIES;
        savedSleep = DebeziumChangeEventCapture.SLEEP_TIME;
        savedHook = DebeziumChangeEventCapture.terminalFailureHook;
        DebeziumChangeEventCapture.MAX_RETRIES = 1;
        DebeziumChangeEventCapture.SLEEP_TIME = 0;
        DebeziumChangeEventCapture.terminalFailureHook = exitCodes::add;
    }

    @AfterEach
    void disarm() {
        DebeziumChangeEventCapture.MAX_RETRIES = savedMaxRetries;
        DebeziumChangeEventCapture.SLEEP_TIME = savedSleep;
        DebeziumChangeEventCapture.terminalFailureHook = savedHook;
    }

    private static Properties baseProps(boolean errorLoggingEnabled, String tableName) {
        Properties props = ZoneFixtures.withZones(new Properties());
        props.setProperty("name", "test-connector");
        props.setProperty(ClickHouseSinkConnectorConfigVariables.ERROR_LOGGING_ENABLE.toString(),
                String.valueOf(errorLoggingEnabled));
        if (tableName != null) {
            props.setProperty(ClickHouseSinkConnectorConfigVariables.ERROR_TABLE_NAME.toString(), tableName);
        }
        return props;
    }

    @Test
    @DisplayName("Fatal engine failure is logged to default error table with offset_key when error.logging.enable=true")
    void logsFatalEngineFailureWhenEnabled() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        RecordingConnection recorder = new RecordingConnection(null);
        capture.systemDbConnection = recorder.connection;

        RuntimeException fatal = new RuntimeException("Code: 60. DB::Exception: Table db.t does not exist. (UNKNOWN_TABLE)");
        capture.handleEngineCompletion(false, "engine stopped", fatal, baseProps(true, null), () -> { });

        assertEquals(2, recorder.statements.size(), "Expected CREATE TABLE and INSERT INTO error table");
        assertTrue(recorder.statements.get(0).contains("CREATE TABLE IF NOT EXISTS `system`.`replica_source_error`"));
        assertTrue(recorder.statements.get(1).startsWith("INSERT INTO `system`.`replica_source_error`"));
        assertEquals(1, recorder.insertParams.size());
        Map<Integer, Object> row = recorder.insertParams.get(0);
        assertTrue(String.valueOf(row.get(1)).contains("UNKNOWN_TABLE"),
                "Logged error must contain failure message: " + row.get(1));
        assertEquals("test-connector", row.get(2));
        assertEquals(Collections.singletonList(DebeziumChangeEventCapture.TERMINAL_FAILURE_EXIT_CODE), exitCodes);
    }

    @Test
    @DisplayName("Engine failure does not touch the error table when error.logging.enable=false")
    void skipsErrorTableWhenDisabled() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        RecordingConnection recorder = new RecordingConnection(null);
        capture.systemDbConnection = recorder.connection;

        RuntimeException fatal = new RuntimeException("Code: 60. (UNKNOWN_TABLE)");
        capture.handleEngineCompletion(false, "engine stopped", fatal, baseProps(false, null), () -> { });

        assertTrue(recorder.statements.isEmpty(), "Must not write error table when disabled");
        assertEquals(Collections.singletonList(DebeziumChangeEventCapture.TERMINAL_FAILURE_EXIT_CODE), exitCodes);
    }

    @Test
    @DisplayName("Error-table write failure never masks terminal failure handling")
    void errorTableFailureDoesNotBlockTerminalExit() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        RecordingConnection recorder = new RecordingConnection(new SQLException("clickhouse unavailable"));
        capture.systemDbConnection = recorder.connection;
        ReplicationStatusSingleton.getInstance().setIsReplicationRunning(true);

        RuntimeException fatal = new RuntimeException("Code: 60. (UNKNOWN_TABLE)");
        capture.handleEngineCompletion(false, "engine stopped", fatal, baseProps(true, "custom_errors"), () -> { });

        assertFalse(ReplicationStatusSingleton.getInstance().isReplicationRunning());
        assertEquals(Collections.singletonList(DebeziumChangeEventCapture.TERMINAL_FAILURE_EXIT_CODE), exitCodes);
    }

    @Test
    @DisplayName("Engine recreation failure before startup is recorded in the error table")
    void logsRestartRecreationFailure() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        RecordingConnection recorder = new RecordingConnection(null);
        capture.systemDbConnection = recorder.connection;

        Properties props = baseProps(true, "custom_errors");
        props.setProperty("binlog.row.image.check.skip", "true");
        // Use a fatal-free transient failure with MAX_RETRIES=1 so restartEngine executes.
        RuntimeException transientErr = new RuntimeException("temporary disconnect");
        capture.handleEngineCompletion(false, "engine stopped", transientErr, props, () -> {
            throw new RuntimeException("seed rejected");
        });

        assertEquals(2, recorder.insertParams.size(),
                "Expected both the engine failure and the recreation failure to be recorded");
        assertTrue(String.valueOf(recorder.insertParams.get(0).get(1)).contains("temporary disconnect"),
                "First error must record original failure: " + recorder.insertParams.get(0).get(1));
        assertTrue(String.valueOf(recorder.insertParams.get(1).get(1)).contains("seed rejected"),
                "Second error must record recreation failure: " + recorder.insertParams.get(1).get(1));
        assertTrue(recorder.statements.get(0).contains("`system`.`custom_errors`"));
        assertEquals(Collections.singletonList(DebeziumChangeEventCapture.TERMINAL_FAILURE_EXIT_CODE), exitCodes);
    }

    @Test
    @DisplayName("Null systemDbConnection is skipped safely without blocking terminal failure handling")
    void nullSystemDbConnectionIsSkippedSafely() {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        capture.systemDbConnection = null;

        RuntimeException fatal = new RuntimeException("Code: 60. (UNKNOWN_TABLE)");
        capture.handleEngineCompletion(false, "engine stopped", fatal, baseProps(true, null), () -> { });

        assertEquals(Collections.singletonList(DebeziumChangeEventCapture.TERMINAL_FAILURE_EXIT_CODE), exitCodes);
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
