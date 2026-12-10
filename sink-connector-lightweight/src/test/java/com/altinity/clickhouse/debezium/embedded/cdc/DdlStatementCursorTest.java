package com.altinity.clickhouse.debezium.embedded.cdc;

import com.altinity.clickhouse.debezium.embedded.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.db.BaseDbWriter;
import com.altinity.clickhouse.sink.connector.db.DBMetadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code executeDDL} records a statement as executed only after it RAN
 * (spec 08.01 FM-08.01-6, Invariant I9).
 *
 * <p><b>Why this exists.</b> {@code DdlExecutionProgress.executedStatements} is
 * the cursor that makes a {@code ddl.retry} attempt repeat only what has not
 * completed. It was advanced right after a LENIENT
 * {@code DBMetadata.executeSystemQuery}, which spends its retry budget on a
 * retryable ClickHouse error (busy server, read timeout, lost connection,
 * {@code 159} on an {@code ON CLUSTER} statement) and then RETURNS NORMALLY. The
 * statement was therefore recorded as run although ClickHouse never applied it,
 * the retry loop skipped it ({@code if (!ddlExecuted)}), the DDL's offset was
 * acknowledged and every later step -- cache invalidation, history bulk close,
 * key swap, audit row -- proceeded against a schema that never changed: silent
 * DDL loss with matching row counts.</p>
 *
 * <p>The stub below is a JDBC proxy, not a ClickHouse server, so the test is
 * about the CURSOR, not about how a driver reports an error. Two properties are
 * pinned: a statement that throws is not recorded as executed, and the next
 * attempt re-executes exactly that statement (and not the one before it). With
 * the lenient call restored the first assertion fails -- the throw never
 * happens, because the lenient form returns normally once its budget is
 * spent.</p>
 *
 * <p>The statements the translator emitted are preceded by one
 * {@code CREATE DATABASE IF NOT EXISTS} for a {@code CREATE TABLE}'s destination
 * database (spec 06.08 §3.2 item 8). That ensure is issued OUTSIDE the cursor:
 * it is idempotent, so a retry may repeat it, while the translated statements
 * themselves are still recorded and replayed exactly as before.</p>
 */
public class DdlStatementCursorTest {

    /** Two statements, neither of them an ALTER, so no visibility poll is involved. */
    private static final String CREATE_STATEMENT =
            "CREATE TABLE IF NOT EXISTS `db`.`t` (`a` Int32) ENGINE = MergeTree ORDER BY a";
    private static final String RENAME_STATEMENT = "RENAME TABLE `db`.`t` TO `db`.`t2`";
    private static final String TWO_STATEMENTS = CREATE_STATEMENT + "\n" + RENAME_STATEMENT;

    /**
     * The destination database the {@link #CREATE_STATEMENT} names is ensured
     * before it, so a CREATE TABLE for a database ClickHouse does not have yet
     * does not fail with {@code Code: 81 UNKNOWN_DATABASE} (spec 06.08 §3.2
     * item 8). Statement, not table: the cursor still counts only the
     * statements the translator emitted.
     */
    private static final String ENSURE_DATABASE_STATEMENT = "CREATE DATABASE IF NOT EXISTS `db`";

    /** The statements this test refused with a retryable ClickHouse code. */
    private static final String REFUSED_STATEMENT = "RENAME TABLE";

    private int savedMaxRetries;

    @BeforeEach
    public void shortenTheRetryBudget() {
        // One attempt, so a retryable refusal does not sleep out the real budget
        // (the linear backoff is 0+1+...+9 s at the default of 10 attempts).
        savedMaxRetries = 10;
        DBMetadata.setMaxRetries(1);
    }

    @AfterEach
    public void restoreTheRetryBudget() {
        DBMetadata.setMaxRetries(savedMaxRetries);
    }

    /**
     * A connection that records every statement it is asked to prepare and
     * refuses the ones matching {@code refuseContaining} with a retryable
     * {@code Code: 159}, and lets the rest "run".
     *
     * @param refuseContaining the substring of the statement to refuse.
     * @param executed         collects the statements that were prepared.
     */
    private static Connection connection(String refuseContaining, List<String> executed) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "isClosed":
                            return false;
                        case "close":
                            return null;
                        case "prepareStatement":
                            String sql = String.valueOf(args[0]);
                            executed.add(sql);
                            if (refuseContaining != null && sql.contains(refuseContaining)) {
                                // Retryable: 159 TIMEOUT_EXCEEDED is not in
                                // DBMetadata.NON_RETRYABLE_ERROR_CODES, so both forms
                                // spend the budget; only the strict one then throws.
                                throw new SQLException("Code: 159. DB::Exception: Timeout exceeded");
                            }
                            return statement();
                        case "toString":
                            return "ddl-statement-cursor-connection";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    /** A PreparedStatement that runs successfully and returns no rows. */
    private static PreparedStatement statement() {
        return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "execute":
                            return false;
                        case "getResultSet":
                            return null;
                        case "close":
                            return null;
                        case "toString":
                            return "ddl-statement-cursor-statement";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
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

    private static ClickHouseSinkConnectorConfig config() {
        Map<String, String> props = new HashMap<>();
        ClickHouseSinkConnectorConfig.setDefaultValues(props);
        // No Hikari pool: a refused statement must not try to open a real connection.
        props.put(ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_DISABLE.toString(), "true");
        props.put(ClickHouseSinkConnectorConfigVariables.DDL_SCHEMA_CHANGE_TIMEOUT_MS.toString(), "200");
        props.put(ClickHouseSinkConnectorConfigVariables.DDL_SCHEMA_CHANGE_POLL_INTERVAL_MS.toString(), "1");
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    private static void executeDdl(Connection connection, DebeziumChangeEventCapture.DdlExecutionProgress progress)
            throws Exception {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        ClickHouseSinkConnectorConfig config = config();
        BaseDbWriter writer = new BaseDbWriter("localhost", 8123, "db", "default", "", config, connection);
        Method m = DebeziumChangeEventCapture.class.getDeclaredMethod("executeDDL",
                String.class, BaseDbWriter.class, ClickHouseSinkConnectorConfig.class,
                String.class, DebeziumChangeEventCapture.DdlExecutionProgress.class);
        m.setAccessible(true);
        try {
            m.invoke(capture, TWO_STATEMENTS, writer, config, "db", progress);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw ite;
        }
    }

    @Test
    @DisplayName("a statement that throws is NOT recorded as executed, and the next attempt re-runs it")
    public void refusedStatementIsNotRecordedExecutedAndIsRetried() throws Exception {
        DebeziumChangeEventCapture.DdlExecutionProgress progress =
                new DebeziumChangeEventCapture.DdlExecutionProgress();

        // Attempt 1: the CREATE runs, the RENAME is refused on every attempt.
        List<String> firstAttempt = Collections.synchronizedList(new ArrayList<>());
        SQLException thrown = assertThrows(SQLException.class,
                () -> executeDdl(connection(REFUSED_STATEMENT, firstAttempt), progress),
                "a DDL statement that did not run must throw, not return normally after its retries");
        assertTrue(thrown.getMessage().contains("Statement failed on all"),
                "the strict form reports the exhausted budget: " + thrown.getMessage());
        assertTrue(thrown.getCause() != null && thrown.getCause().getMessage().contains("Code: 159"),
                "the driver's refusal is preserved as the cause");

        assertEquals(1, progress.executedStatements,
                "only the statement that RAN may be recorded; the cursor advanced past a statement "
                        + "ClickHouse never applied, so the retry loop would skip it");
        assertEquals(1, progress.visibleStatements,
                "the refused statement was never awaited for visibility");
        assertTrue(firstAttempt.contains(CREATE_STATEMENT), firstAttempt.toString());
        assertTrue(firstAttempt.contains(RENAME_STATEMENT), firstAttempt.toString());

        // Attempt 2: the same progress object, a connection that now accepts everything.
        // The retry must re-execute the refused statement -- and must NOT re-run the CREATE,
        // which is already applied and is not idempotent for every DDL.
        List<String> secondAttempt = Collections.synchronizedList(new ArrayList<>());
        executeDdl(connection(null, secondAttempt), progress);

        assertEquals(2, progress.executedStatements, "both statements have now run");
        assertEquals(2, progress.visibleStatements);
        assertEquals(List.of(RENAME_STATEMENT), secondAttempt,
                "the retry re-executes the refused statement only: " + secondAttempt);
    }

    @Test
    @DisplayName("a statement group whose statements all run is recorded in order without a retry")
    public void everyStatementRunsInOrder() throws Exception {
        DebeziumChangeEventCapture.DdlExecutionProgress progress =
                new DebeziumChangeEventCapture.DdlExecutionProgress();
        List<String> executed = Collections.synchronizedList(new ArrayList<>());

        executeDdl(connection(null, executed), progress);

        assertEquals(List.of(ENSURE_DATABASE_STATEMENT, CREATE_STATEMENT, RENAME_STATEMENT), executed,
                "the destination database of the CREATE TABLE is ensured first (spec 06.08 §3.2 item 8), "
                        + "then the statements run one by one, in the order the translator emitted them");
        assertEquals(2, progress.executedStatements);
        assertEquals(2, progress.visibleStatements);
    }

    @Test
    @DisplayName("the lenient form still returns normally after its budget: the fix depends on that difference")
    public void theLenientFormSwallowsWhatTheStrictFormThrows() throws Exception {
        // Pins the contract the strict call was chosen for (spec 08.01 FM-08.01-6): if the
        // lenient form ever stops swallowing, this test fails and the reason the cursor is
        // safe becomes visible instead of the fix silently losing its justification.
        List<String> executed = Collections.synchronizedList(new ArrayList<>());
        Connection connection = connection(REFUSED_STATEMENT, executed);

        assertNull(new DBMetadata(config()).executeSystemQuery(connection, RENAME_STATEMENT),
                "the lenient form returns null once its retries are spent");
        assertThrows(SQLException.class,
                () -> new DBMetadata(config()).executeSystemQueryOrThrow(connection, RENAME_STATEMENT),
                "the strict form reports the same refusal");
        assertEquals(2, executed.size(), "each form made its one (clamped) attempt: " + executed);
    }
}
