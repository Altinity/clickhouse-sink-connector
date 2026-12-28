package com.altinity.clickhouse.sink.connector.history;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 12.04 / spec 03.06 section 3.2 (FM-03.06-4): the audit-table write must
 * inspect the driver's {@code executeBatch()} answer.
 *
 * <p>The defect these tests pin: {@code BinLogHistory}
 * discarded the returned array. The JDBC contract lets a driver report a failed
 * statement in that array instead of throwing, so the caller marked
 * {@code auditRowWritten = true} and acknowledged the DDL offset past a row that
 * was never written. In {@code replication_log_only} mode the audit table is the
 * ONLY output, so that is total silent loss of the DDL record.</p>
 */
public class BinLogHistoryBatchResultTest {

    private static ClickHouseSinkConnectorConfig config() {
        Map<String, String> props = new HashMap<>();
        ClickHouseSinkConnectorConfig.setDefaultValues(props);
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    /** A connection whose {@code executeBatch()} answers with {@code batchResult}. */
    private static Connection connectionAnsweringWith(int[] batchResult) {
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                BinLogHistoryBatchResultTest.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    if ("executeBatch".equals(method.getName())) {
                        return batchResult;
                    }
                    return null;
                });
        return (Connection) Proxy.newProxyInstance(
                BinLogHistoryBatchResultTest.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> "prepareStatement".equals(method.getName()) ? ps : null);
    }

    private static ClickHouseStruct row() {
        ClickHouseStruct struct = new ClickHouseStruct();
        struct.setTs_ms(1_709_290_200_123L);
        return struct;
    }

    private static void insert(Connection connection) throws SQLException {
        new BinLogHistory().executeInsertWithStructs(config(), connection,
                "INSERT INTO h.history", "", Collections.singletonList(row()), "UTC", "UTC");
    }

    @Test
    @DisplayName("A statement the driver marked EXECUTE_FAILED fails the audit write")
    public void executeFailedEntryThrows() {
        SQLException thrown = assertThrows(SQLException.class,
                () -> insert(connectionAnsweringWith(new int[]{Statement.EXECUTE_FAILED})),
                "an unchecked answer acknowledges the DDL offset past an audit row that is not "
                        + "in ClickHouse; in replication_log_only mode that is the only output");

        assertTrue(thrown.getMessage().contains("EXECUTE_FAILED"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("INSERT INTO h.history"),
                "the failure names the statement it could not write: " + thrown.getMessage());
    }

    @Test
    @DisplayName("One EXECUTE_FAILED among successes still fails the audit write")
    public void oneFailedEntryAmongSuccessesThrows() {
        assertThrows(SQLException.class,
                () -> insert(connectionAnsweringWith(new int[]{1, Statement.EXECUTE_FAILED, 1})),
                "every entry of the batch is checked, not only the first");
    }

    @Test
    @DisplayName("An all-success answer completes normally")
    public void allSuccessCompletes() throws Exception {
        insert(connectionAnsweringWith(new int[]{1, 1}));
    }

    @Test
    @DisplayName("A null answer is nothing to check and completes normally")
    public void nullAnswerCompletes() throws Exception {
        insert(connectionAnsweringWith(null));
    }

    @Test
    @DisplayName("The message counts how many statements failed, not just that one did")
    public void messageCountsTheFailures() {
        SQLException thrown = assertThrows(SQLException.class,
                () -> insert(connectionAnsweringWith(new int[]{
                        Statement.EXECUTE_FAILED, Statement.EXECUTE_FAILED, 1})));

        assertTrue(thrown.getMessage().contains("2 of 3"),
                "a bare 'a statement failed' hides whether the whole chunk or one row was lost: "
                        + thrown.getMessage());
    }
}
