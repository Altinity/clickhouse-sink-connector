package com.altinity.clickhouse.debezium.embedded.cdc;

import com.altinity.clickhouse.sink.connector.db.DBMetadata;
import io.debezium.storage.jdbc.offset.JdbcOffsetBackingStoreConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for SQL injection protection in {@link DebeziumOffsetStorage}:
 * offset keys and server identifiers are bound via {@link PreparedStatement}
 * parameters (or escaped when returned as raw SQL by {@code offsetValueQuery}),
 * and table identifiers are strictly validated and quoted when needed.
 */
public class DebeziumOffsetStorageSqlSafetyTest {

    private static final String INJECTION_KEY = "test' OR 1=1; --";
    private static final String BACKSLASH_INJECTION_KEY = "test\\' OR 1=1; --";

    private static Properties props(String tableName, String connectorName) {
        Properties props = new Properties();
        props.setProperty(
                JdbcOffsetBackingStoreConfig.OFFSET_STORAGE_PREFIX
                        + JdbcOffsetBackingStoreConfig.PROP_TABLE_NAME.name(),
                tableName);
        props.setProperty("name", connectorName);
        props.setProperty("clickhouse.datetime.timezone", "UTC");
        props.setProperty("database.connectionTimeZone", "UTC");
        return props;
    }

    @Test
    @DisplayName("deleteOffsetStorageRow binds offset_key as a PreparedStatement parameter")
    void deleteOffsetStorageRowBindsOffsetKey() throws SQLException {
        VersionHighWaterMarkTest.FakeClickHouse fake = new VersionHighWaterMarkTest.FakeClickHouse();

        new DebeziumOffsetStorage().deleteOffsetStorageRow(
                INJECTION_KEY, props("db1.replica_source_info", "orders"), fake.connection());

        assertEquals(1, fake.executed.size());
        String sql = fake.executed.get(0);
        assertTrue(sql.startsWith("delete "), "unexpected statement verb: " + sql);
        assertEquals("from db1.replica_source_info where offset_key=?", sql.substring(7));
        assertFalse(sql.contains(INJECTION_KEY), "SQL text must not inline offsetKey: " + sql);
        assertEquals(List.of(INJECTION_KEY), fake.boundParameters.get(0));
    }

    @Test
    @DisplayName("deleteSchemaHistoryTable binds server key and formats qualified tables without wrapping the dot")
    void deleteSchemaHistoryTableBindsServerKeyAndFormatsTable() throws SQLException {
        VersionHighWaterMarkTest.FakeClickHouse fake = new VersionHighWaterMarkTest.FakeClickHouse();

        new DebeziumOffsetStorage().deleteSchemaHistoryTable(
                INJECTION_KEY, "db1.schema_history", fake.connection(),
                props("db1.replica_source_info", "orders"));

        assertEquals(1, fake.executed.size());
        String sql = fake.executed.get(0);
        assertTrue(sql.startsWith("delete "), "unexpected statement verb: " + sql);
        assertEquals(
                "from db1.schema_history where JSONExtractRaw(JSONExtractRaw(history_data,'source'), 'server')=?",
                sql.substring(7));
        assertFalse(sql.contains(INJECTION_KEY), "SQL text must not inline offsetKey: " + sql);
        assertEquals(List.of(INJECTION_KEY), fake.boundParameters.get(0));
    }

    @Test
    @DisplayName("getDebeziumStorageStatusQuery binds offset_key as a parameter and preserves FINAL / KeeperMap semantics")
    void getDebeziumStorageStatusQueryBindsOffsetKey() throws SQLException {
        VersionHighWaterMarkTest.FakeClickHouse fake = new VersionHighWaterMarkTest.FakeClickHouse();
        Properties p = props("db1.replica_source_info", INJECTION_KEY);
        DebeziumOffsetStorage storage = new DebeziumOffsetStorage();

        storage.getDebeziumStorageStatusQuery(p, fake.connection());

        assertEquals(1, fake.executed.size());
        String sql = fake.executed.get(0);
        assertEquals(
                "select offset_val from db1.replica_source_info FINAL where offset_key=? "
                        + "order by record_insert_ts desc, record_insert_seq desc limit 1",
                sql);
        assertFalse(sql.contains(INJECTION_KEY), "SQL text must not inline connector name: " + sql);
        assertEquals(List.of(storage.getOffsetKey(p)), fake.boundParameters.get(0));

        p.setProperty(
                JdbcOffsetBackingStoreConfig.OFFSET_STORAGE_PREFIX
                        + JdbcOffsetBackingStoreConfig.PROP_TABLE_DDL.name(),
                "CREATE TABLE %s (`id` String) ENGINE = KeeperMap('/k', 1) PRIMARY KEY id");
        storage.getDebeziumStorageStatusQuery(p, fake.connection());

        assertEquals(2, fake.executed.size());
        assertFalse(fake.executed.get(1).toUpperCase().contains(" FINAL"),
                "KeeperMap query must omit FINAL: " + fake.executed.get(1));
        assertEquals(List.of(storage.getOffsetKey(p)), fake.boundParameters.get(1));
    }

    @Test
    @DisplayName("offsetValueQuery escapes single quotes and backslashes in offset_key")
    void offsetValueQueryEscapesSqlLiteralCharacters() {
        Properties p = props("db1.replica_source_info", BACKSLASH_INJECTION_KEY);
        String sql = new DebeziumOffsetStorage().offsetValueQuery(p);

        assertFalse(sql.contains("test\\' OR"), "raw backslash+quote must be escaped: " + sql);
        assertTrue(sql.contains("test\\\\'' OR 1=1; --"),
                "backslash and single quote must both be escaped: " + sql);
    }

    @Test
    @DisplayName("formatTableIdentifier normalizes valid names and quotes hyphenated or digit-prefixed names")
    void formatTableIdentifierAcceptsValidNames() {
        assertEquals("db1.replica_source_info",
                DebeziumOffsetStorage.formatTableIdentifier("db1.replica_source_info"));
        assertEquals("schema_history",
                DebeziumOffsetStorage.formatTableIdentifier("schema_history"));
        assertEquals("db1.replica_source_info",
                DebeziumOffsetStorage.formatTableIdentifier("`db1`.`replica_source_info`"));
        assertEquals("`my-db`.`2026-offsets`",
                DebeziumOffsetStorage.formatTableIdentifier("my-db.2026-offsets"));
        assertEquals("`my-db`.offset_table",
                DebeziumOffsetStorage.formatTableIdentifier("`my-db`.`offset_table`"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "db1.tbl; SELECT 1; --",
            "db1.tbl' OR 1=1 --",
            "db1.a.b",
            ".tbl",
            "db1.",
            "`unclosed",
            "db1.tb\nl",
            "db1.tb\0l",
            "db1.tbl with spaces",
            "`db1`.`tbl` extra"
    })
    @DisplayName("Invalid or injected table identifiers are rejected loudly before executing SQL")
    void invalidTableIdentifiersAreRejected(String badTable) {
        VersionHighWaterMarkTest.FakeClickHouse fake = new VersionHighWaterMarkTest.FakeClickHouse();
        Properties p = props(badTable, "orders");
        DebeziumOffsetStorage storage = new DebeziumOffsetStorage();

        assertThrows(IllegalArgumentException.class,
                () -> storage.deleteOffsetStorageRow("k", p, fake.connection()));
        assertThrows(IllegalArgumentException.class,
                () -> storage.deleteSchemaHistoryTable("k", badTable, fake.connection(), p));
        assertThrows(IllegalArgumentException.class,
                () -> storage.getDebeziumLatestRecordTimestamp(p, fake.connection()));
        assertThrows(IllegalArgumentException.class,
                () -> storage.getDebeziumStorageStatusQuery(p, fake.connection()));
        assertThrows(IllegalArgumentException.class,
                () -> storage.offsetValueQuery(p));
        assertThrows(IllegalArgumentException.class,
                () -> storage.updateDebeziumStorageRow(fake.connection(), badTable, "k", "{}", 1000L));
        assertEquals(0, fake.executed.size(), "no SQL may execute for invalid table name: " + badTable);
    }

    @Test
    @DisplayName("updateDebeziumStorageRow quotes hyphenated table identifiers while keeping binds")
    void updateDebeziumStorageRowQuotesHyphenatedTable() throws SQLException {
        VersionHighWaterMarkTest.FakeClickHouse fake = new VersionHighWaterMarkTest.FakeClickHouse();
        new DebeziumOffsetStorage().updateDebeziumStorageRow(
                fake.connection(), "my-db.offset-table", INJECTION_KEY, "{}", 5000L);

        assertEquals(1, fake.executed.size());
        assertTrue(fake.executed.get(0).contains("`my-db`.`offset-table`"),
                "expected backtick-quoted table in INSERT: " + fake.executed.get(0));
        assertEquals(INJECTION_KEY, fake.boundParameters.get(0).get(1));
    }

    @Test
    @DisplayName("DBMetadata.executeSystemQueryOrThrow re-binds parameters on retry attempts")
    void executeSystemQueryRebindsParametersOnRetry() throws SQLException {
        AtomicInteger attempts = new AtomicInteger();
        List<List<String>> boundPerAttempt = new ArrayList<>();
        Connection conn = (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{Connection.class},
                (p, m, a) -> {
                    if ("prepareStatement".equals(m.getName())) {
                        List<String> bound = new ArrayList<>();
                        return Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[]{PreparedStatement.class},
                                (ps, pm, pa) -> {
                                    if ("setString".equals(pm.getName())) {
                                        bound.add((String) pa[1]);
                                        return null;
                                    }
                                    if ("execute".equals(pm.getName())) {
                                        boundPerAttempt.add(new ArrayList<>(bound));
                                        if (attempts.incrementAndGet() == 1) {
                                            throw new SQLException("Read timed out (simulated)");
                                        }
                                        return Boolean.FALSE;
                                    }
                                    return defaultValue(pm.getReturnType());
                                });
                    }
                    return defaultValue(m.getReturnType());
                });

        Properties cfg = new Properties();
        cfg.setProperty("clickhouse.server.url", "localhost");
        cfg.setProperty("clickhouse.datetime.timezone", "UTC");
        cfg.setProperty("database.connectionTimeZone", "UTC");
        new DBMetadata(cfg).executeSystemQueryOrThrow(
                conn, "select offset_val from db1.replica_source_info where offset_key=?", INJECTION_KEY);

        assertEquals(2, attempts.get());
        assertEquals(List.of(List.of(INJECTION_KEY), List.of(INJECTION_KEY)), boundPerAttempt);
    }

    private static Object defaultValue(Class<?> returnType) {
        if (!returnType.isPrimitive()) {
            return null;
        }
        if (returnType == boolean.class) {
            return Boolean.FALSE;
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
