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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A translated {@code CREATE TABLE} must not fail because its destination
 * database does not exist yet (spec 06.08 section 3.2 item 8).
 *
 * <p><b>The defect.</b> The translator qualifies the table with its
 * destination database ({@code CREATE TABLE IF NOT EXISTS `ra2`.cross_t ...}),
 * and ClickHouse answers a missing database with {@code Code: 81
 * UNKNOWN_DATABASE} -- in the error classifier's NON-retryable set, so it is
 * thrown at once and {@code ddl.retry} cannot help. The DDL path executes on
 * the process-wide {@code BaseDbWriter}, which is built on the {@code system}
 * database, and the ensure-once guard that would have created the database
 * lives in {@code ClickHouseBatchRunnable} and fires only when a worker opens a
 * connection for a database that already has rows to write. A source
 * {@code CREATE TABLE} for a database created moments earlier on the source had
 * neither, so one absent database halted replication for every table on the
 * host.</p>
 *
 * <p><b>The fix.</b> {@code executeDDL} ensures the destination database with
 * {@code CREATE DATABASE IF NOT EXISTS} (plus {@code ON CLUSTER} when
 * {@code auto.create.tables.replicated} is set) before it runs a
 * {@code CREATE TABLE}, and only for that statement kind. The statement is
 * issued strictly, so a refusal fails the DDL instead of being recorded as run
 * and skipped by the retry loop. The tests drive {@code executeDDL}
 * reflectively through a recording JDBC proxy: no ClickHouse, MySQL or
 * Debezium engine is required.</p>
 */
public class DdlCreatesDestinationDatabaseTest {

    /** Backticked qualifier, exactly the shape the translator emits. */
    private static final String BACKTICKED =
            "CREATE TABLE IF NOT EXISTS `ra2`.`cross_t` (`id` Int32) ENGINE = ReplacingMergeTree ORDER BY id";
    /** Plain qualifier, no backticks. */
    private static final String PLAIN_QUALIFIED =
            "CREATE TABLE IF NOT EXISTS ra2.cross_t (id Int32) ENGINE = ReplacingMergeTree ORDER BY id";
    /** Unqualified: the destination is the DDL's default database. */
    private static final String UNQUALIFIED =
            "CREATE TABLE IF NOT EXISTS cross_t (id Int32) ENGINE = ReplacingMergeTree ORDER BY id";
    /** The clause order the translation actually produces, and the replacement form. */
    private static final String IF_NOT_EXISTS_AFTER_NAME =
            "CREATE TABLE if not exists `ra2`.cross_t(id Int32) Engine=ReplacingMergeTree ORDER BY id";
    private static final String OR_REPLACE =
            "CREATE OR REPLACE TABLE `ra3`.`cross_t` (`id` Int32) ENGINE = MergeTree ORDER BY id";

    private int savedMaxRetries;

    @BeforeEach
    public void shortenTheRetryBudget() {
        // One attempt, so a refused database does not sleep out the real
        // budget (the linear backoff is 0+1+...+9 s at the default of 10).
        savedMaxRetries = 10;
        DBMetadata.setMaxRetries(1);
    }

    @AfterEach
    public void restoreTheRetryBudget() {
        DBMetadata.setMaxRetries(savedMaxRetries);
    }

    // ------------------------------------------------------------ fakes

    /**
     * A connection that records every statement it is asked to prepare, and
     * optionally refuses the statements containing {@code refuseContaining}.
     * A refusal carries a ClickHouse code so the classifier sees what the
     * driver would report.
     */
    private static Connection connection(String refuseContaining, String refusalCode, List<String> executed) {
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
                                throw new SQLException(refusalCode
                                        + ". DB::Exception: Not enough privileges. (ACCESS_DENIED)");
                            }
                            return statement();
                        case "createStatement":
                            // The schema-visibility poll of an executed ALTER.
                            return queryStatement();
                        case "toString":
                            return "ddl-creates-destination-database-connection";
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
                            return "ddl-creates-destination-database-statement";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    /**
     * A Statement serving the schema-visibility poll of an executed ALTER
     * ({@code SELECT name FROM system.columns WHERE database = ... AND table = ...}):
     * the added column {@code v} is reported PRESENT, so the waiter returns
     * instead of failing the DDL on a metadata read this stub cannot answer.
     */
    private static java.sql.Statement queryStatement() {
        return (java.sql.Statement) Proxy.newProxyInstance(java.sql.Statement.class.getClassLoader(),
                new Class<?>[]{java.sql.Statement.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "executeQuery":
                            return resultSet("v");
                        case "close":
                            return null;
                        case "toString":
                            return "ddl-creates-destination-database-query-statement";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    /** A ResultSet of one row with one column. */
    private static ResultSet resultSet(String value) {
        boolean[] consumed = {false};
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "next":
                            if (consumed[0]) {
                                return false;
                            }
                            consumed[0] = true;
                            return true;
                        case "getString":
                            return value;
                        case "wasNull":
                            return false;
                        case "close":
                            return null;
                        case "toString":
                            return "ddl-creates-destination-database-result-set";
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

    private static ClickHouseSinkConnectorConfig config(boolean replicated) {
        Map<String, String> props = new HashMap<>();
        ClickHouseSinkConnectorConfig.setDefaultValues(props);
        // No Hikari pool: a refused statement must not try to open a real connection.
        props.put(ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_DISABLE.toString(), "true");
        props.put(ClickHouseSinkConnectorConfigVariables.DDL_SCHEMA_CHANGE_TIMEOUT_MS.toString(), "200");
        props.put(ClickHouseSinkConnectorConfigVariables.DDL_SCHEMA_CHANGE_POLL_INTERVAL_MS.toString(), "1");
        props.put(ClickHouseSinkConnectorConfigVariables.AUTO_CREATE_TABLES_REPLICATED.toString(),
                Boolean.toString(replicated));
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    private static void executeDdl(String ddl, Connection connection, String defaultDatabase,
                                   ClickHouseSinkConnectorConfig config,
                                   DebeziumChangeEventCapture.DdlExecutionProgress progress) throws Exception {
        DebeziumChangeEventCapture capture = new DebeziumChangeEventCapture();
        BaseDbWriter writer = new BaseDbWriter("localhost", 8123, defaultDatabase, "default", "",
                config, connection);
        Method m = DebeziumChangeEventCapture.class.getDeclaredMethod("executeDDL",
                String.class, BaseDbWriter.class, ClickHouseSinkConnectorConfig.class,
                String.class, DebeziumChangeEventCapture.DdlExecutionProgress.class);
        m.setAccessible(true);
        try {
            m.invoke(capture, ddl, writer, config, defaultDatabase,
                    new DebeziumChangeEventCapture.DdlExecutionProgress());
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw ite;
        }
    }

    private static void executeDdl(String ddl, Connection connection, String defaultDatabase,
                                   boolean replicated) throws Exception {
        executeDdl(ddl, connection, defaultDatabase, config(replicated),
                new DebeziumChangeEventCapture.DdlExecutionProgress());
    }

    // ------------------------------------------------------------ the fix

    @Test
    @DisplayName("a backticked CREATE TABLE ensures its qualified database first, exactly once")
    public void qualifiedCreateTableCreatesTheDatabaseOnce() throws Exception {
        List<String> executed = Collections.synchronizedList(new ArrayList<>());

        executeDdl(BACKTICKED, connection(null, null, executed), "db", false);

        assertEquals(List.of("CREATE DATABASE IF NOT EXISTS `ra2`", BACKTICKED), executed,
                "the database of the table the statement names must be ensured BEFORE the "
                        + "CREATE TABLE runs, once, on the DDL writer's connection: " + executed);
    }

    @Test
    @DisplayName("CREATE TABLE IF NOT EXISTS without backticks ensures the qualified database")
    public void unquotedQualifiedCreateTableCreatesTheDatabase() throws Exception {
        List<String> executed = Collections.synchronizedList(new ArrayList<>());

        executeDdl(PLAIN_QUALIFIED, connection(null, null, executed), "db", false);

        assertEquals(List.of("CREATE DATABASE IF NOT EXISTS `ra2`", PLAIN_QUALIFIED), executed,
                "an unquoted db.table qualifier is the same destination database: " + executed);
    }

    @Test
    @DisplayName("IF NOT EXISTS after the table name (the translator's spelling) is still a CREATE TABLE")
    public void createTableWithIfNotExistsAfterTheNameCreatesTheDatabase() throws Exception {
        List<String> executed = Collections.synchronizedList(new ArrayList<>());

        executeDdl(IF_NOT_EXISTS_AFTER_NAME, connection(null, null, executed), "db", false);

        assertEquals(List.of("CREATE DATABASE IF NOT EXISTS `ra2`", IF_NOT_EXISTS_AFTER_NAME), executed,
                "the emitted form is `CREATE TABLE if not exists `ra2`.cross_t(...)`: " + executed);
    }

    @Test
    @DisplayName("CREATE OR REPLACE TABLE ensures the database it names")
    public void createOrReplaceTableCreatesTheDatabase() throws Exception {
        List<String> executed = Collections.synchronizedList(new ArrayList<>());

        executeDdl(OR_REPLACE, connection(null, null, executed), "db", false);

        assertEquals(List.of("CREATE DATABASE IF NOT EXISTS `ra3`", OR_REPLACE), executed,
                "the replacement form names a database exactly like CREATE TABLE IF NOT EXISTS: " + executed);
    }

    @Test
    @DisplayName("an unqualified CREATE TABLE falls back to the DDL's destination database")
    public void unqualifiedCreateTableFallsBackToTheDefaultDatabase() throws Exception {
        List<String> executed = Collections.synchronizedList(new ArrayList<>());

        executeDdl(UNQUALIFIED, connection(null, null, executed), "ra2", false);

        assertEquals(List.of("CREATE DATABASE IF NOT EXISTS `ra2`", UNQUALIFIED), executed,
                "an unqualified table lives in the database the DDL resolves to (prefix, schema "
                        + "suffix, override map and history database already applied): " + executed);
    }

    @Test
    @DisplayName("ON CLUSTER is emitted when auto.create.tables.replicated is set")
    public void onClusterIsEmittedWhenAutoCreateTablesReplicated() throws Exception {
        List<String> executed = Collections.synchronizedList(new ArrayList<>());

        executeDdl(BACKTICKED, connection(null, null, executed), "db", true);

        assertEquals("CREATE DATABASE IF NOT EXISTS `ra2` ON CLUSTER `{cluster}`", executed.get(0),
                "the same auto.create.tables.replicated switch the translator and the worker use: " + executed);
    }

    @Test
    @DisplayName("no database is ensured when the DDL names none, or names the system database")
    public void noDatabaseIsEnsuredWithoutOne() throws Exception {
        List<String> unqualifiedWithoutDefault = Collections.synchronizedList(new ArrayList<>());
        executeDdl(UNQUALIFIED, connection(null, null, unqualifiedWithoutDefault), null, false);
        assertEquals(List.of(UNQUALIFIED), unqualifiedWithoutDefault,
                "with no destination database known there is nothing to ensure, and the statement "
                        + "still runs: " + unqualifiedWithoutDefault);

        List<String> system = Collections.synchronizedList(new ArrayList<>());
        executeDdl("CREATE TABLE IF NOT EXISTS `system`.`t` (`a` Int32) ENGINE = Log",
                connection(null, null, system), "db", false);
        assertEquals(List.of("CREATE TABLE IF NOT EXISTS `system`.`t` (`a` Int32) ENGINE = Log"), system,
                "the system database always exists and is never created by the connector: " + system);
    }

    // ------------------------------------------------------------ scope

    @Test
    @DisplayName("ALTER TABLE, DROP TABLE and RENAME TABLE never ensure a database")
    public void alterDropAndRenameDoNotCreateADatabase() throws Exception {
        String alter = "ALTER TABLE `ra2`.`cross_t` ADD COLUMN `v` Nullable(String)";
        List<String> alterExecuted = Collections.synchronizedList(new ArrayList<>());
        executeDdl(alter, connection(null, null, alterExecuted), "db", false);
        assertEquals(List.of(alter), alterExecuted,
                "an ALTER against a missing database must stay loud: auto-creating it would let a "
                        + "mis-scoped capture filter provision the database and then fail on the "
                        + "table, masking the configuration error: " + alterExecuted);

        String drop = "DROP TABLE IF EXISTS `ra2`.`cross_t`";
        List<String> dropExecuted = Collections.synchronizedList(new ArrayList<>());
        executeDdl(drop, connection(null, null, dropExecuted), "db", false);
        assertEquals(List.of(drop), dropExecuted,
                "re-creating a database as a side effect of a DROP would resurrect a removed "
                        + "object: " + dropExecuted);

        String rename = "RENAME TABLE `ra2`.`cross_t` TO `ra2`.`cross_t2`";
        List<String> renameExecuted = Collections.synchronizedList(new ArrayList<>());
        executeDdl(rename, connection(null, null, renameExecuted), "db", false);
        assertEquals(List.of(rename), renameExecuted, "a RENAME provisions nothing: " + renameExecuted);
    }

    @Test
    @DisplayName("a disabled literal keyword is never mistaken for the database to create")
    public void truncatedCreateTableNamesNoDatabase() throws Exception {
        assertNull(DdlTableNames.createdTableDatabase("CREATE TABLE IF NOT EXISTS", "db"),
                "a CREATE TABLE whose name is missing must not offer a keyword as a database");
        assertNull(DdlTableNames.createdTableDatabase("CREATE OR ALTER TABLE t (id INT)", "db"),
                "MariaDB's CREATE OR ALTER TABLE is a different statement, never a CREATE TABLE");
        assertNull(DdlTableNames.createdTableDatabase("CREATE TABLE t (id INT)", null),
                "no qualifier and no destination database means nothing to ensure");
        assertNull(DdlTableNames.createdTableDatabase("CREATE TABLE t LIKE db2.o", "db"),
                "`CREATE TABLE n LIKE o` copies an EXISTING table: the source database is never "
                        + "provisioned, and the only database that could be missing is db2's, which "
                        + "the source already has");
        assertEquals("db", DdlTableNames.createdTableDatabase("CREATE TABLE `t` (`id` Int32)", "db"),
                "a column-list body is not a LIKE clause; the destination database still applies");
    }

    // ------------------------------------------------------------ failure

    @Test
    @DisplayName("a refused CREATE DATABASE propagates loudly and the CREATE TABLE is never issued")
    public void databaseCreationRefusalFailsTheDdl() throws Exception {
        List<String> executed = Collections.synchronizedList(new ArrayList<>());
        // 497 ACCESS_DENIED is non-retryable: the refusal is thrown at once
        // rather than spending the budget, exactly as ClickHouse reports a
        // user that may not create databases.
        Connection connection = connection("CREATE DATABASE", "Code: 497", executed);

        SQLException thrown = assertThrows(SQLException.class,
                () -> executeDdl(BACKTICKED, connection, "db", false),
                "a CREATE DATABASE the server refuses must fail the DDL, not be swallowed and "
                        + "recorded as done");

        assertTrue(thrown.getMessage() != null && thrown.getMessage().contains("Code: 497"),
                "the driver's refusal reaches the caller: " + thrown.getMessage());
        assertEquals(List.of("CREATE DATABASE IF NOT EXISTS `ra2`"), executed,
                "the guarded CREATE TABLE must not run once its database could not be ensured: "
                        + executed);
        assertFalse(executed.contains(BACKTICKED), "the CREATE TABLE must not be executed: " + executed);
    }
}
