package com.altinity.clickhouse.sink.connector.db;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.common.MissingTargetTableException;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import org.apache.commons.lang3.tuple.MutablePair;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for incremental snapshot auto-creation on a cached
 * {@link DbWriter} whose table metadata is unresolved, and for
 * {@link DBMetadata#getTableEngineUsingShowTable} handling of
 * {@code Code: 390 CANNOT_GET_CREATE_TABLE_QUERY} and
 * {@code ReplicatedReplacingMergeTree}.
 */
public class DbWriterIncrementalSnapshotAutoCreateTest {

    private static final String DATABASE = "testdb";
    private static final String TABLE = "orders";

    private static final Schema ROW_SCHEMA = SchemaBuilder.struct()
            .field("id", Schema.INT32_SCHEMA)
            .field("val", Schema.STRING_SCHEMA)
            .build();

    private static final Schema KEY_SCHEMA = SchemaBuilder.struct()
            .field("id", Schema.INT32_SCHEMA)
            .build();

    private static final String[][] TABLE_COLUMNS = new String[][]{
            new String[]{"id", "Int32"},
            new String[]{"val", "String"},
            new String[]{"_version", "UInt64"},
            new String[]{"is_deleted", "UInt8"}
    };

    @BeforeEach
    public void setUp() {
        DBMetadata.setMaxRetries(3);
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

    private static ClickHouseStruct snapshotRecord() {
        Struct key = new Struct(KEY_SCHEMA).put("id", 1);
        Struct after = new Struct(ROW_SCHEMA).put("id", 1).put("val", "snap");
        ClickHouseStruct record = new ClickHouseStruct(
                10L, "SERVER5432." + DATABASE + "." + TABLE, key, 0,
                1760000000000L, null, after, null,
                ClickHouseConverter.CDC_OPERATION.READ);
        record.setPrimaryKey(new ArrayList<>(Collections.singletonList("id")));
        return record;
    }

    private static ClickHouseStruct emptyRecord() {
        return new ClickHouseStruct(
                11L, "SERVER5432." + DATABASE + "." + TABLE, null, 0,
                1760000000000L, null, null, null,
                ClickHouseConverter.CDC_OPERATION.READ);
    }

    private static final class FakeCatalog {
        volatile boolean tableExists;
        volatile boolean createTableFails;
        volatile boolean probeThrows;
        volatile String engineFull = "ReplacingMergeTree(_version, is_deleted)";
        volatile String showCreateResponse;
        volatile SQLException showCreateFailure;
        final AtomicInteger createTableAttempts = new AtomicInteger();
        final AtomicInteger presenceProbeCount = new AtomicInteger();
        final AtomicInteger showCreateAttempts = new AtomicInteger();
        final List<String> createdStatements = Collections.synchronizedList(new ArrayList<>());

        ResultSet executeQuery(String sql) throws SQLException {
            String normalized = sql.toLowerCase(Locale.ROOT);
            if (normalized.startsWith("show create table")) {
                showCreateAttempts.incrementAndGet();
                if (showCreateFailure != null) {
                    throw showCreateFailure;
                }
                if (showCreateResponse != null) {
                    return rows(new String[]{showCreateResponse});
                }
                throw new SQLException("Code: 390. DB::Exception: Table `" + TABLE
                        + "` doesn't exist. (CANNOT_GET_CREATE_TABLE_QUERY) (version 25.6.5.41 (official build))");
            }
            if (normalized.contains("version()")) {
                return rows(new String[]{"25.6.5.41"});
            }
            if (normalized.contains("is_in_sorting_key")) {
                return tableExists ? rows(new String[]{"id"}) : rows();
            }
            if (normalized.contains("system.databases")) {
                return rows(new String[]{DATABASE});
            }
            if (normalized.contains("engine_full")) {
                return tableExists ? rows(new String[]{engineFull}) : rows();
            }
            if (normalized.contains("count()")) {
                presenceProbeCount.incrementAndGet();
                if (probeThrows) {
                    throw new SQLException("Code: 210. DB::NetException: Connection refused");
                }
                return rows(new String[]{tableExists ? "1" : "0"});
            }
            if (normalized.contains("system.columns")) {
                return tableExists ? rows(TABLE_COLUMNS) : rows();
            }
            if (normalized.startsWith("create table")) {
                handleCreateTable(sql);
                return null;
            }
            if (normalized.startsWith("create database")) {
                return null;
            }
            return rows();
        }

        boolean handleExecute(String sql) throws SQLException {
            String normalized = sql.toLowerCase(Locale.ROOT);
            if (normalized.startsWith("create table")) {
                handleCreateTable(sql);
                return false;
            }
            if (normalized.startsWith("create database")) {
                return false;
            }
            return false;
        }

        private void handleCreateTable(String sql) throws SQLException {
            createTableAttempts.incrementAndGet();
            createdStatements.add(sql);
            if (createTableFails) {
                throw new SQLException("Code: 497. DB::Exception: Access denied (ACCESS_DENIED)");
            }
            tableExists = true;
        }

        Connection connection() {
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "createStatement":
                                return statement(null);
                            case "prepareStatement":
                                return statement((String) args[0]);
                            case "isClosed":
                                return false;
                            case "isValid":
                                return true;
                            case "getAutoCommit":
                                return true;
                            case "toString":
                                return "fake-catalog-connection";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }

        private Statement statement(String boundSql) {
            ResultSet[] lastResult = new ResultSet[1];
            InvocationHandler handler = (proxy, method, args) -> {
                switch (method.getName()) {
                    case "executeQuery":
                        lastResult[0] = executeQuery(args != null && args.length > 0 ? (String) args[0] : boundSql);
                        return lastResult[0];
                    case "execute": {
                        String sql = args != null && args.length > 0 ? (String) args[0] : boundSql;
                        String normalized = sql == null ? "" : sql.trim().toLowerCase(Locale.ROOT);
                        if (normalized.startsWith("select") || normalized.startsWith("show")) {
                            lastResult[0] = executeQuery(sql);
                            return true;
                        }
                        lastResult[0] = null;
                        return handleExecute(sql);
                    }
                    case "getResultSet":
                        return lastResult[0];
                    case "executeUpdate":
                        handleExecute(args != null && args.length > 0 ? (String) args[0] : boundSql);
                        return 0;
                    case "toString":
                        return "fake-catalog-statement";
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    default:
                        return defaultValue(method.getReturnType());
                }
            };
            Class<?> type = boundSql != null ? PreparedStatement.class : Statement.class;
            return (Statement) Proxy.newProxyInstance(
                    type.getClassLoader(),
                    new Class<?>[]{type},
                    handler);
        }

        private static ResultSet rows(String[]... data) {
            int[] cursor = {-1};
            return (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "next":
                                return ++cursor[0] < data.length;
                            case "getString":
                                if (args[0] instanceof Integer) {
                                    return data[cursor[0]][(Integer) args[0] - 1];
                                }
                                if ("name".equals(args[0])) {
                                    return data[cursor[0]][0];
                                }
                                if ("type".equals(args[0])) {
                                    return data[cursor[0]][1];
                                }
                                return "";
                            case "getLong":
                                return Long.parseLong(data[cursor[0]][0]);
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

    private static DbWriter unresolvedWriter(FakeCatalog catalog, boolean autoCreate) {
        DbWriter writer = new DbWriter(
                "127.0.0.1", 1, DATABASE, TABLE, "default", "",
                config(autoCreate), null, catalog.connection());
        assertFalse(writer.wasTableMetaDataRetrieved(), "precondition: writer starts unresolved");
        assertNull(writer.getEngine(), "precondition: engine starts null");
        return writer;
    }

    @Test
    @DisplayName("getTableEngineUsingShowTable stops immediately on Code 390 CANNOT_GET_CREATE_TABLE_QUERY")
    public void showTableStopsOnCode390WithoutRetrying() {
        FakeCatalog catalog = new FakeCatalog();
        catalog.showCreateFailure = new SQLException(
                "Code: 390. DB::Exception: Table `orders` doesn't exist. "
                        + "(CANNOT_GET_CREATE_TABLE_QUERY) (version 25.6.5.41 (official build))");

        DBMetadata metadata = new DBMetadata(config(true));
        MutablePair<DBMetadata.TABLE_ENGINE, String> result =
                metadata.getTableEngineUsingShowTable(catalog.connection(), DATABASE, TABLE);

        assertEquals(1, catalog.showCreateAttempts.get(),
                "Code 390 is deterministic and must not consume the retry budget");
        assertNull(result.getLeft(), "missing table must yield null engine");
    }

    @Test
    @DisplayName("getTableEngineUsingShowTable keeps retrying transient errors")
    public void showTableRetriesTransientError() {
        FakeCatalog catalog = new FakeCatalog();
        catalog.showCreateFailure = new SQLException(
                "Code: 210. DB::NetException: Connection refused");

        DBMetadata metadata = new DBMetadata(config(true));
        MutablePair<DBMetadata.TABLE_ENGINE, String> result =
                metadata.getTableEngineUsingShowTable(catalog.connection(), DATABASE, TABLE);

        assertEquals(3, catalog.showCreateAttempts.get(),
                "transient errors must still use MAX_RETRIES");
        assertNull(result.getLeft());
    }

    @Test
    @DisplayName("getTableEngineUsingShowTable parses ReplicatedReplacingMergeTree via shared parser")
    public void showTableParsesReplicatedReplacingMergeTree() {
        FakeCatalog catalog = new FakeCatalog();
        catalog.showCreateResponse =
                "CREATE TABLE testdb.orders (id Int32, _version UInt64, is_deleted UInt8) "
                        + "ENGINE = ReplicatedReplacingMergeTree('/clickhouse/tables/{shard}/testdb/orders', '{replica}', _version, is_deleted) ORDER BY id";

        DBMetadata metadata = new DBMetadata(config(true));
        MutablePair<DBMetadata.TABLE_ENGINE, String> result =
                metadata.getTableEngineUsingShowTable(catalog.connection(), DATABASE, TABLE);

        assertEquals(DBMetadata.TABLE_ENGINE.REPLICATED_REPLACING_MERGE_TREE, result.getLeft());
        assertEquals("_version,is_deleted", result.getRight());
    }

    @Test
    @DisplayName("autoCreateIfMissingAndRefresh creates missing table on incremental snapshot record and refreshes metadata")
    public void autoCreatesMissingTableDuringIncrementalSnapshotAndRefreshesMetadata() throws SQLException {
        FakeCatalog catalog = new FakeCatalog();
        DbWriter writer = unresolvedWriter(catalog, true);

        writer.updateColumnNameToDataTypeMap();
        assertFalse(writer.wasTableMetaDataRetrieved());

        writer.autoCreateIfMissingAndRefresh(snapshotRecord());

        assertEquals(1, catalog.createTableAttempts.get(),
                "missing table must be auto-created when auto.create.tables=true");
        assertTrue(catalog.createdStatements.get(0).toUpperCase(Locale.ROOT).contains("CREATE TABLE"));
        assertTrue(writer.wasTableMetaDataRetrieved(),
                "writer metadata must be resolved after auto-creation");
        assertEquals(DBMetadata.TABLE_ENGINE.REPLACING_MERGE_TREE, writer.getEngine());
        assertEquals("_version", writer.getVersionColumn());
        assertEquals("is_deleted", writer.getReplacingMergeTreeDeleteColumn());
        assertEquals(Collections.singletonList("id"), writer.getSortingKeyColumns());
        assertNotNull(writer.getColumnNameToDataTypeMap().get("id"));
        assertNotNull(writer.getColumnNameToDataTypeMap().get("val"));
    }

    @Test
    @DisplayName("autoCreateIfMissingAndRefresh is a no-op when auto.create.tables is false")
    public void autoCreateDoesNothingWhenDisabled() throws SQLException {
        FakeCatalog catalog = new FakeCatalog();
        DbWriter writer = unresolvedWriter(catalog, false);
        catalog.presenceProbeCount.set(0);

        writer.autoCreateIfMissingAndRefresh(snapshotRecord());

        assertEquals(0, catalog.createTableAttempts.get());
        assertEquals(0, catalog.presenceProbeCount.get(),
                "disabled auto-create must not issue an extra system.tables probe");
        assertFalse(writer.wasTableMetaDataRetrieved());
    }

    @Test
    @DisplayName("autoCreateIfMissingAndRefresh does not create when table exists or probe is inconclusive")
    public void autoCreateDoesNothingWhenTableExistsOrProbeInconclusive() throws SQLException {
        FakeCatalog existing = new FakeCatalog();
        DbWriter writerForExisting = unresolvedWriter(existing, true);
        existing.tableExists = true;
        writerForExisting.autoCreateIfMissingAndRefresh(snapshotRecord());
        assertEquals(0, existing.createTableAttempts.get(),
                "must not run CREATE TABLE when catalog reports table exists");

        FakeCatalog unreachable = new FakeCatalog();
        DbWriter writerForUnreachable = unresolvedWriter(unreachable, true);
        unreachable.probeThrows = true;
        writerForUnreachable.autoCreateIfMissingAndRefresh(snapshotRecord());
        assertEquals(0, unreachable.createTableAttempts.get(),
                "must not run CREATE TABLE when catalog probe is inconclusive");
    }

    @Test
    @DisplayName("autoCreateIfMissingAndRefresh does nothing when record has no schema")
    public void autoCreateDoesNothingWithoutRecordSchema() throws SQLException {
        FakeCatalog catalog = new FakeCatalog();
        DbWriter writer = unresolvedWriter(catalog, true);

        writer.autoCreateIfMissingAndRefresh(emptyRecord());

        assertEquals(0, catalog.createTableAttempts.get());
        assertFalse(writer.wasTableMetaDataRetrieved());
    }

    @Test
    @DisplayName("autoCreateIfMissingAndRefresh leaves writer unresolved when CREATE TABLE fails")
    public void autoCreateLeavesWriterUnresolvedWhenCreateFails() throws SQLException {
        FakeCatalog catalog = new FakeCatalog();
        catalog.createTableFails = true;
        DbWriter writer = unresolvedWriter(catalog, true);

        writer.autoCreateIfMissingAndRefresh(snapshotRecord());

        assertEquals(1, catalog.createTableAttempts.get());
        assertFalse(writer.wasTableMetaDataRetrieved());
        assertNull(writer.getEngine());
        assertThrows(MissingTargetTableException.class,
                () -> DbWriter.classifyUnresolvedWriter(writer, DATABASE + "." + TABLE));
    }
}
