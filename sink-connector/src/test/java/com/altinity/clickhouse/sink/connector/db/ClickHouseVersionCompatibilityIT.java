package com.altinity.clickhouse.sink.connector.db;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseDataTypeMapper;
import com.altinity.clickhouse.sink.connector.converters.DebeziumConverter;
import com.altinity.clickhouse.sink.connector.db.batch.GroupInsertQueryWithBatchRecords;
import com.altinity.clickhouse.sink.connector.db.batch.PreparedStatementExecutor;
import com.altinity.clickhouse.sink.connector.db.operations.ClickHouseAutoCreateTable;
import com.altinity.clickhouse.sink.connector.db.operations.ClickHouseCreateDatabase;
import com.altinity.clickhouse.sink.connector.model.BlockMetaData;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import com.clickhouse.data.ClickHouseDataType;
import io.debezium.time.Date;
import io.debezium.time.ZonedTimestamp;
import org.apache.commons.lang3.tuple.MutablePair;
import org.apache.kafka.connect.data.Field;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.clickhouse.ClickHouseContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ClickHouse version compatibility integration test suite covering ClickHouse
 * 24.8 through 26.12+ breaking changes and core sink-connector code paths.
 *
 * <p>Supports two execution modes:
 * <ol>
 *   <li>External ClickHouse server: set {@code CLICKHOUSE_COMPAT_HOST} (env var or
 *       system property) along with {@code CLICKHOUSE_COMPAT_PORT} (HTTP port, default
 *       8123), {@code CLICKHOUSE_COMPAT_USER} (default {@code default}),
 *       {@code CLICKHOUSE_COMPAT_PASSWORD} (default empty), and optionally
 *       {@code CLICKHOUSE_COMPAT_DATABASE}.</li>
 *   <li>Testcontainers fallback: when {@code CLICKHOUSE_COMPAT_HOST} is unset, starts a
 *       {@link ClickHouseContainer} using {@code CLICKHOUSE_DOCKER_IMAGE}
 *       (default {@code clickhouse/clickhouse-server:24.8.8}) with an explicit
 *       password so ClickHouse 26.12+ accepts non-loopback connections.</li>
 * </ol>
 */
@Tag("IntegrationTest")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class ClickHouseVersionCompatibilityIT {

    private static final String DEFAULT_DOCKER_IMAGE = "clickhouse/clickhouse-server:24.8.8";
    private static final String CONTAINER_PASSWORD = "compat_test_password";

    private static ClickHouseContainer managedContainer;
    private static String host;
    private static int port;
    private static String user;
    private static String password;
    private static String testDatabase;
    private static String runSuffix;

    private static ClickHouseSinkConnectorConfig config;
    private static Connection sharedConn;

    private static String envOrProp(String key, String defaultValue) {
        String prop = System.getProperty(key);
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        return defaultValue;
    }

    @BeforeAll
    public static void setUpAll() throws Exception {
        runSuffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String externalHost = envOrProp("CLICKHOUSE_COMPAT_HOST", null);
        if (externalHost != null) {
            host = externalHost;
            port = Integer.parseInt(envOrProp("CLICKHOUSE_COMPAT_PORT", "8123"));
            user = envOrProp("CLICKHOUSE_COMPAT_USER", "default");
            password = envOrProp("CLICKHOUSE_COMPAT_PASSWORD", "");
            String configuredDb = envOrProp("CLICKHOUSE_COMPAT_DATABASE", "");
            testDatabase = configuredDb.isEmpty() || "default".equals(configuredDb)
                    ? "clickhouse_compat_it_" + runSuffix
                    : configuredDb;
        } else {
            String image = envOrProp("CLICKHOUSE_DOCKER_IMAGE", DEFAULT_DOCKER_IMAGE);
            managedContainer = new ClickHouseContainer(
                    DockerImageName.parse(image)
                            .asCompatibleSubstituteFor("clickhouse/clickhouse-server"))
                    .withUsername("default")
                    .withPassword(CONTAINER_PASSWORD);
            managedContainer.start();
            host = managedContainer.getHost();
            port = managedContainer.getFirstMappedPort();
            user = managedContainer.getUsername();
            password = managedContainer.getPassword();
            testDatabase = "clickhouse_compat_it_" + runSuffix;
        }

        Map<String, String> raw = new HashMap<>();
        raw.put("connector.class", "io.debezium.connector.mysql.MySqlConnector");
        raw.put(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_URL.toString(), host);
        raw.put(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_PORT.toString(), String.valueOf(port));
        raw.put(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_USER.toString(), user);
        raw.put(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_PASS.toString(), password);
        raw.put(ClickHouseSinkConnectorConfigVariables.AUTO_CREATE_TABLES.toString(), "true");
        raw.put(ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_DISABLE.toString(), "true");
        raw.put(ClickHouseSinkConnectorConfigVariables.STORE_RAW_DATA.toString(), "false");
        raw.put(ClickHouseSinkConnectorConfigVariables.REPLACING_MERGE_TREE_DELETE_COLUMN.toString(), "is_deleted");
        raw.put(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATETIME_TIMEZONE.toString(), "UTC");
        raw.put(ClickHouseSinkConnectorConfigVariables.SOURCE_DATETIME_TIMEZONE.toString(), "UTC");
        config = new ClickHouseSinkConnectorConfig(raw);

        String systemUrl = BaseDbWriter.getConnectionString(host, port, BaseDbWriter.SYSTEM_DB);
        sharedConn = BaseDbWriter.createConnection(
                systemUrl, BaseDbWriter.DATABASE_CLIENT_NAME, user, password, BaseDbWriter.SYSTEM_DB, config);
        assertNotNull(sharedConn, "Failed to connect to ClickHouse at " + host + ":" + port);

        new ClickHouseCreateDatabase().createNewDatabase(sharedConn, testDatabase, false, config);
    }

    @AfterAll
    public static void tearDownAll() {
        try {
            if (sharedConn != null && !sharedConn.isClosed()) {
                sharedConn.close();
            }
        } catch (SQLException ignored) {
            // best-effort cleanup
        }
        HikariDbSource.close();
        if (managedContainer != null) {
            managedContainer.stop();
        }
    }

    private Connection openDbConnection(boolean pooled) throws SQLException {
        Map<String, String> raw = new HashMap<>(config.originalsStrings());
        raw.put(ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_DISABLE.toString(),
                String.valueOf(!pooled));
        ClickHouseSinkConnectorConfig cfg = new ClickHouseSinkConnectorConfig(raw);
        String jdbcUrl = BaseDbWriter.getConnectionString(host, port, testDatabase);
        Connection conn = BaseDbWriter.createConnection(
                jdbcUrl, BaseDbWriter.DATABASE_CLIENT_NAME, user, password, testDatabase, cfg);
        assertNotNull(conn, "Connection must not be null (pooled=" + pooled + ")");
        return conn;
    }

    private String uniqueTable(String prefix) {
        return prefix + "_" + runSuffix;
    }

    private String qualified(String table) {
        return "`" + testDatabase + "`.`" + table + "`";
    }

    // -------------------------------------------------------------------------
    // 1. Connection, startup, version, compression, and replica_version_high_water
    // -------------------------------------------------------------------------

    @Test
    @Order(1)
    @DisplayName("1. Connection, SELECT version(), HTTP compression, and replica_version_high_water")
    public void testConnectionVersionCompressionAndHighWaterMark() throws Exception {
        DBMetadata metadata = new DBMetadata(config);

        String metaVersion = metadata.getClickHouseVersion(sharedConn);
        assertNotNull(metaVersion, "DBMetadata.getClickHouseVersion() must return version");
        assertFalse(metaVersion.isBlank(), "ClickHouse version must be non-blank");

        String sqlVersion;
        try (Statement st = sharedConn.createStatement();
             ResultSet rs = st.executeQuery("SELECT version()")) {
            assertTrue(rs.next());
            sqlVersion = rs.getString(1);
        }
        assertEquals(sqlVersion, metaVersion, "DBMetadata version must match SELECT version()");

        // Verify SinkConnectorDataSource direct connection with default HTTP compression
        // (ZSTD on 26.9+, LZ4 on <=26.8) handles multi-KB compressed payload round-trip.
        String jdbcUrl = BaseDbWriter.getConnectionString(host, port, testDatabase);
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", password);
        SinkConnectorDataSource ds = new SinkConnectorDataSource(jdbcUrl, props, false);
        try (Connection directConn = ds.getConnection(user, password);
             Statement st = directConn.createStatement();
             ResultSet rs = st.executeQuery("SELECT length(repeat('z', 16384))")) {
            assertTrue(rs.next());
            assertEquals(16384, rs.getInt(1));
        }

        // Verify pooled connection via HikariCP works cleanly.
        try (Connection pooledConn = openDbConnection(true);
             Statement st = pooledConn.createStatement();
             ResultSet rs = st.executeQuery("SELECT 1")) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
        }

        // Exercise the exact replica_version_high_water DDL & query contract used by
        // VersionHighWaterMark.seedFloor() / cover() / load().
        String hwmTable = uniqueTable("replica_version_high_water");
        String ddl = "CREATE TABLE IF NOT EXISTS " + qualified(hwmTable)
                + " (`offset_table` String, `high_water_version` UInt64)"
                + " ENGINE = ReplacingMergeTree(high_water_version) ORDER BY offset_table";
        try (PreparedStatement ps = sharedConn.prepareStatement(ddl)) {
            ps.execute();
        }
        String offsetKey = testDatabase + ".replica_source_info";
        long v1 = 1_750_000_000_000L * 1_000_000L;
        long v2 = v1 + 5_000L * 1_000_000L;
        try (PreparedStatement ps = sharedConn.prepareStatement(
                "INSERT INTO " + qualified(hwmTable)
                        + " (`offset_table`, `high_water_version`) VALUES (?, ?)")) {
            ps.setString(1, offsetKey);
            ps.setLong(2, v1);
            ps.execute();
            ps.setString(1, offsetKey);
            ps.setLong(2, v2);
            ps.execute();
        }
        try (PreparedStatement ps = sharedConn.prepareStatement(
                "SELECT max(`high_water_version`) FROM " + qualified(hwmTable)
                        + " WHERE `offset_table` = ?")) {
            ps.setString(1, offsetKey);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(String.valueOf(v2), rs.getString(1));
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. Metadata introspection (26.11 #117448)
    // -------------------------------------------------------------------------

    @Test
    @Order(2)
    @DisplayName("2. Metadata introspection: ordinary, Nullable, DEFAULT, MATERIALIZED, ALIAS columns")
    public void testMetadataIntrospection() throws Exception {
        DBMetadata metadata = new DBMetadata(config);

        assertTrue(metadata.checkIfDatabaseExists(sharedConn, testDatabase));
        assertFalse(metadata.checkIfDatabaseExists(sharedConn, "nonexistent_db_" + runSuffix));

        String table = uniqueTable("meta_introspect");
        String siblingTable = uniqueTable("metaXintrospect");
        try (Statement st = sharedConn.createStatement()) {
            st.execute("CREATE TABLE " + qualified(table) + " ("
                    + "id Int32, "
                    + "opt_name Nullable(String), "
                    + "status String DEFAULT 'active', "
                    + "mat_len UInt64 MATERIALIZED length(status), "
                    + "alias_upper String ALIAS upper(status), "
                    + "`_version` UInt64, "
                    + "`is_deleted` UInt8"
                    + ") ENGINE = ReplacingMergeTree(_version, is_deleted) ORDER BY id");

            // Underscore-wildcard sibling to ensure system.columns exact-match isolation.
            st.execute("CREATE TABLE " + qualified(siblingTable) + " ("
                    + "id Int32, sibling_only String"
                    + ") ENGINE = MergeTree ORDER BY id");
        }

        // Table engine detection
        MutablePair<DBMetadata.TABLE_ENGINE, String> enginePair =
                metadata.getTableEngine(sharedConn, testDatabase, table);
        assertEquals(DBMetadata.TABLE_ENGINE.REPLACING_MERGE_TREE, enginePair.getLeft());
        assertEquals(Collections.singletonList("id"),
                metadata.getSortingKeyColumns(sharedConn, testDatabase, table));

        // Writable column map (excludes MATERIALIZED and ALIAS)
        Map<String, String> writableCols =
                metadata.getColumnsDataTypesForTable(table, sharedConn, testDatabase);
        assertTrue(writableCols.containsKey("id"));
        assertTrue(writableCols.containsKey("opt_name"));
        assertTrue(writableCols.containsKey("status"));
        assertTrue(writableCols.containsKey("_version"));
        assertTrue(writableCols.containsKey("is_deleted"));
        assertFalse(writableCols.containsKey("mat_len"), "MATERIALIZED column must be excluded from writable map");
        assertFalse(writableCols.containsKey("alias_upper"), "ALIAS column must be excluded from writable map");
        assertFalse(writableCols.containsKey("sibling_only"), "Underscore sibling columns must not leak");

        // Full column map (includes all columns from system.columns)
        Map<String, String> allCols =
                metadata.getColumnsDataTypesForTable(sharedConn, table, testDatabase);
        assertTrue(allCols.containsKey("mat_len"));
        assertTrue(allCols.containsKey("alias_upper"));
        assertFalse(allCols.containsKey("sibling_only"));
    }

    // -------------------------------------------------------------------------
    // 3. Auto-create ReplacingMergeTree + CDC lifecycle (25.12 #91569, 26.3 #97590)
    // -------------------------------------------------------------------------

    @Test
    @Order(3)
    @DisplayName("3. Auto-create ReplacingMergeTree (single PK, composite PK, no-PK) and CDC lifecycle")
    public void testAutoCreateAndCdcLifecycle() throws Exception {
        ClickHouseAutoCreateTable autoCreate = new ClickHouseAutoCreateTable();

        Schema rowSchema = SchemaBuilder.struct()
                .field("id", Schema.INT32_SCHEMA)
                .field("sub_id", Schema.INT32_SCHEMA)
                .field("val", Schema.OPTIONAL_STRING_SCHEMA)
                .build();
        Field[] fields = rowSchema.fields().toArray(new Field[0]);

        // 3a. Single PK auto-create
        String singlePkTable = uniqueTable("rmt_single_pk");
        ArrayList<String> singlePk = new ArrayList<>(Collections.singletonList("id"));
        autoCreate.createNewTable(singlePk, singlePkTable, testDatabase, fields,
                sharedConn, true, false, "is_deleted", config);

        // 3b. Composite PK auto-create
        String compositePkTable = uniqueTable("rmt_composite_pk");
        ArrayList<String> compositePk = new ArrayList<>(Arrays.asList("id", "sub_id"));
        autoCreate.createNewTable(compositePk, compositePkTable, testDatabase, fields,
                sharedConn, true, false, "is_deleted", config);

        // 3c. No-PK table: auto-create path AND explicit ORDER BY tuple() (25.12 #91569)
        String noPkAutoTable = uniqueTable("rmt_no_pk_auto");
        autoCreate.createNewTable(new ArrayList<>(), noPkAutoTable, testDatabase, fields,
                sharedConn, true, false, "is_deleted", config);

        String tupleOrderTable = uniqueTable("rmt_order_tuple");
        try (Statement st = sharedConn.createStatement()) {
            st.execute("CREATE TABLE " + qualified(tupleOrderTable)
                    + " (id Int32, val String, `_version` UInt64, `is_deleted` UInt8)"
                    + " ENGINE = ReplacingMergeTree(_version, is_deleted) ORDER BY tuple()");
            st.execute("INSERT INTO " + qualified(tupleOrderTable)
                    + " (id, val, `_version`, `is_deleted`) VALUES (1, 'ok', 1, 0)");
            try (ResultSet rs = st.executeQuery("SELECT count() FROM " + qualified(tupleOrderTable) + " FINAL")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
        }

        // 3d. Full CDC lifecycle through DbWriter + GroupInsertQueryWithBatchRecords + PreparedStatementExecutor
        try (Connection dbConn = openDbConnection(false)) {
            DbWriter writer = new DbWriter(
                    host, port, testDatabase, singlePkTable, user, password, config, null, dbConn);
            assertEquals(DBMetadata.TABLE_ENGINE.REPLACING_MERGE_TREE, writer.getEngine());
            assertTrue(writer.isReplacingMergeTreeWithIsDeletedColumn());

            PreparedStatementExecutor executor = new PreparedStatementExecutor(
                    writer.getReplacingMergeTreeDeleteColumn(),
                    writer.isReplacingMergeTreeWithIsDeletedColumn(),
                    writer.getSignColumn(),
                    writer.getVersionColumn(),
                    testDatabase,
                    new DBMetadata(config).getServerTimeZone(dbConn),
                    writer::getSortingKeyColumns);
            GroupInsertQueryWithBatchRecords grouper = new GroupInsertQueryWithBatchRecords();

            // INSERT v=100
            executeCdcRecords(grouper, executor, writer, dbConn, singlePkTable, Collections.singletonList(
                    cdcRecord(rowSchema, 1, 10, "initial", 100L, ClickHouseConverter.CDC_OPERATION.CREATE)));
            // Immediate visibility under server-default async_insert (26.3 #97590)
            assertFinalRow(dbConn, singlePkTable, 1, "initial", 0);

            // UPDATE v=200
            executeCdcRecords(grouper, executor, writer, dbConn, singlePkTable, Collections.singletonList(
                    cdcRecord(rowSchema, 1, 10, "updated", 200L, ClickHouseConverter.CDC_OPERATION.UPDATE)));
            assertFinalRow(dbConn, singlePkTable, 1, "updated", 0);

            // IDEMPOTENT REPLAY same v=200
            executeCdcRecords(grouper, executor, writer, dbConn, singlePkTable, Collections.singletonList(
                    cdcRecord(rowSchema, 1, 10, "updated", 200L, ClickHouseConverter.CDC_OPERATION.UPDATE)));
            assertFinalRow(dbConn, singlePkTable, 1, "updated", 0);

            // DELETE v=300 (is_deleted=1):
            // ReplacingMergeTree(_version, is_deleted) drops deleted rows under FINAL,
            // while the underlying tombstone row (is_deleted=1, _version=300) remains
            // visible in raw table reads until background merge cleanup.
            executeCdcRecords(grouper, executor, writer, dbConn, singlePkTable, Collections.singletonList(
                    cdcRecord(rowSchema, 1, 10, "updated", 300L, ClickHouseConverter.CDC_OPERATION.DELETE)));
            try (Statement st = dbConn.createStatement()) {
                try (ResultSet rs = st.executeQuery(
                        "SELECT count() FROM " + qualified(singlePkTable) + " FINAL WHERE id = 1")) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1),
                            "ReplacingMergeTree(_version, is_deleted) FINAL must hide deleted row id=1");
                }
                try (ResultSet rs = st.executeQuery(
                        "SELECT val, is_deleted, `_version` FROM " + qualified(singlePkTable)
                                + " WHERE id = 1 ORDER BY `_version` DESC LIMIT 1")) {
                    assertTrue(rs.next(), "Expected persisted tombstone row for id=1");
                    assertEquals("updated", rs.getString(1));
                    assertEquals(1, rs.getInt(2));
                    assertEquals(300L, rs.getLong(3));
                }
            }
        }
    }

    private ClickHouseStruct cdcRecord(Schema schema, int id, int subId, String val,
                                       long version, ClickHouseConverter.CDC_OPERATION op) {
        Struct struct = new Struct(schema).put("id", id).put("sub_id", subId).put("val", val);
        Struct before = (op == ClickHouseConverter.CDC_OPERATION.DELETE
                || op == ClickHouseConverter.CDC_OPERATION.UPDATE) ? struct : null;
        Struct after = (op == ClickHouseConverter.CDC_OPERATION.DELETE) ? null : struct;
        ClickHouseStruct rec = new ClickHouseStruct(
                0L, "compat-topic", null, 0, System.currentTimeMillis(),
                before, after, null, op);
        rec.setDatabase(testDatabase);
        rec.setSequenceNumber(version);
        rec.setTsSec(version / 1000L);
        return rec;
    }

    private void executeCdcRecords(GroupInsertQueryWithBatchRecords grouper,
                                   PreparedStatementExecutor executor,
                                   DbWriter writer,
                                   Connection conn,
                                   String table,
                                   List<ClickHouseStruct> records) throws Exception {
        List<Map<MutablePair<String, Map<String, Integer>>, List<ClickHouseStruct>>> segments = new ArrayList<>();
        grouper.groupQueryWithRecords(
                records, segments, new HashMap<>(), config, table, testDatabase,
                conn, writer.getColumnNameToDataTypeMap());
        assertFalse(segments.isEmpty(), "Records must group into at least one query segment");
        boolean ok = executor.addToPreparedStatementBatch(
                "compat-topic", segments, new BlockMetaData(), config, conn,
                table, writer.getColumnNameToDataTypeMap(), writer.getEngine());
        assertTrue(ok, "PreparedStatementExecutor batch must succeed");
    }

    private void assertFinalRow(Connection conn, String table, int id, String expectedVal, int expectedDeleted)
            throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT val, is_deleted FROM " + qualified(table)
                             + " FINAL WHERE id = " + id)) {
            assertTrue(rs.next(), "Expected row for id=" + id);
            assertEquals(expectedVal, rs.getString(1));
            assertEquals(expectedDeleted, rs.getInt(2));
        }
    }

    // -------------------------------------------------------------------------
    // 4. Temporal types full matrix (#1599, 26.8 #108091, DST fall-back overlap)
    // -------------------------------------------------------------------------

    @Test
    @Order(4)
    @DisplayName("4. Temporal types full matrix (#1599, 26.8 #108091, DST overlap, pre-1970, Date/Date32)")
    public void testTemporalTypesMatrix() throws Exception {
        String table = uniqueTable("temporal_matrix");
        try (Statement st = sharedConn.createStatement()) {
            st.execute("CREATE TABLE " + qualified(table) + " ("
                    + "id Int32, "
                    + "dt64_0 DateTime64(0, 'UTC'), "
                    + "dt64_3 DateTime64(3, 'UTC'), "
                    + "dt64_6 DateTime64(6, 'UTC'), "
                    + "dt64_null Nullable(DateTime64(6, 'UTC')), "
                    + "dt64_chi DateTime64(6, 'America/Chicago'), "
                    + "dt32 DateTime('UTC'), "
                    + "d16 Date, "
                    + "d32 Date32, "
                    + "`_timestamp` Nullable(DateTime)"
                    + ") ENGINE = MergeTree ORDER BY id");
        }

        ZoneId utc = ZoneOffset.UTC;
        ZoneId chicago = ZoneId.of("America/Chicago");
        DebeziumConverter.RangePolicy clamp = DebeziumConverter.RangePolicy.CLAMP;

        // Every required instant from the compatibility matrix:
        String[] instants = {
                "1970-01-01T00:00:00Z",
                "1970-01-01T00:00:01.500Z",
                "1973-03-03T09:46:39Z",
                "1973-03-03T09:46:40Z",
                "2024-11-03T06:30:00Z",   // America/Chicago DST fall-back occurrence 1 (CDT)
                "2024-11-03T07:30:00Z",   // America/Chicago DST fall-back occurrence 2 (CST)
                "1969-12-31T23:59:59.500Z",
                "1969-12-31T00:00:00Z",
                "1900-01-01T00:00:00Z",
                "2299-12-31T23:59:59Z",
                "2286-11-20T17:46:39Z",   // 10-digit epoch upper bound (9_999_999_999)
                "2286-11-20T17:46:40Z"    // 11-digit epoch threshold (10_000_000_000 -> digits)
        };

        String insertSql = "INSERT INTO " + qualified(table)
                + " (id, dt64_0, dt64_3, dt64_6, dt64_null, dt64_chi, dt32, d16, d32, `_timestamp`)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        // DateTime64(6, 'America/Chicago') lower bound in ClickHouse <=26.3 DateLUT is
        // 1900-01-01 00:00:00 local time (= 1900-01-01T06:00:00Z); 1900-01-01T00:00:00Z
        // formats as 1899-12-31 18:00:00 in America/Chicago, which <=26.3 wraps by +1 day.
        Instant chiMinInstant = Instant.parse("1900-01-01T06:00:00Z");

        try (PreparedStatement ps = sharedConn.prepareStatement(insertSql)) {
            for (int i = 0; i < instants.length; i++) {
                String iso = instants[i];
                Instant inst = Instant.parse(iso);
                String boundUtc = DebeziumConverter.ZonedTimestampConverter.convert(
                        iso, utc, ClickHouseDataType.DateTime64, clamp);
                Instant chiInst = inst.isBefore(chiMinInstant) ? chiMinInstant : inst;
                String boundChi = DebeziumConverter.ZonedTimestampConverter.convert(
                        chiInst.toString(), chicago, ClickHouseDataType.DateTime64, clamp);
                // DateTime32 range is [1970-01-01 .. 2106-02-07]; clamp safely for dt32 column
                long dt32Sec = Math.max(0L, Math.min(4_294_967_295L, inst.getEpochSecond()));
                String boundDt32 = DebeziumConverter.ZonedTimestampConverter.convert(
                        Instant.ofEpochSecond(dt32Sec).toString(), utc, ClickHouseDataType.DateTime, clamp);

                LocalDate d16Val = LocalDate.of(2024, 6, 15);
                LocalDate d32Val = (i == 8) ? LocalDate.of(1900, 1, 1)
                        : (i == 9) ? LocalDate.of(2200, 1, 1) : LocalDate.of(2024, 6, 15);

                ps.setInt(1, i);
                ps.setString(2, boundUtc);
                ps.setString(3, boundUtc);
                ps.setString(4, boundUtc);
                if (i == 0) {
                    ps.setNull(5, Types.OTHER);
                } else {
                    ps.setString(5, boundUtc);
                }
                ps.setString(6, boundChi);
                ps.setString(7, boundDt32);
                ps.setString(8, DebeziumConverter.DateConverter.convert((int) d16Val.toEpochDay(), ClickHouseDataType.Date).toString());
                ps.setString(9, DebeziumConverter.DateConverter.convert((int) d32Val.toEpochDay(), ClickHouseDataType.Date32).toString());
                ps.setLong(10, 1_700_000_000L + i);
                ps.addBatch();
            }
            ps.executeBatch();
        }

        // Verify exact readback in microseconds / milliseconds / seconds
        Map<Integer, Long> chiMicrosById = new HashMap<>();
        try (Statement st = sharedConn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT id, toUnixTimestamp64Second(dt64_0), toUnixTimestamp64Milli(dt64_3), "
                             + "toUnixTimestamp64Micro(dt64_6), dt64_null IS NULL, "
                             + "toUnixTimestamp64Micro(dt64_chi), toUnixTimestamp(dt32), "
                             + "toString(d16), toString(d32), toUnixTimestamp(`_timestamp`) "
                             + "FROM " + qualified(table) + " ORDER BY id")) {
            int rowCount = 0;
            while (rs.next()) {
                int id = rs.getInt(1);
                Instant expected = Instant.parse(instants[id]);
                long expectedSec = expected.getEpochSecond();
                long expectedMilli = expected.toEpochMilli();
                long expectedMicro = expected.getEpochSecond() * 1_000_000L + (expected.getNano() / 1_000L);

                assertEquals(expectedSec, rs.getLong(2), "dt64_0 mismatch for " + instants[id]);
                assertEquals(expectedMilli, rs.getLong(3), "dt64_3 mismatch for " + instants[id]);
                assertEquals(expectedMicro, rs.getLong(4), "dt64_6 mismatch for " + instants[id]);
                assertEquals(id == 0 ? 1 : 0, rs.getInt(5), "dt64_null IS NULL mismatch for id=" + id);
                Instant expectedChi = expected.isBefore(chiMinInstant) ? chiMinInstant : expected;
                long expectedChiMicro = expectedChi.getEpochSecond() * 1_000_000L + (expectedChi.getNano() / 1_000L);
                long chiMicro = rs.getLong(6);
                assertEquals(expectedChiMicro, chiMicro, "dt64_chi mismatch for " + instants[id]);
                chiMicrosById.put(id, chiMicro);

                long expectedDt32 = Math.max(0L, Math.min(4_294_967_295L, expectedSec));
                assertEquals(expectedDt32, rs.getLong(7), "dt32 mismatch for " + instants[id]);
                assertEquals("2024-06-15", rs.getString(8));
                if (id == 8) {
                    assertEquals("1900-01-01", rs.getString(9));
                } else if (id == 9) {
                    assertEquals("2200-01-01", rs.getString(9));
                }
                assertEquals(1_700_000_000L + id, rs.getLong(10), "_timestamp mismatch for id=" + id);
                rowCount++;
            }
            assertEquals(instants.length, rowCount);
        }

        // Explicitly verify DST fall-back overlap hours stored two distinct instants 1 hour apart
        assertEquals(3_600_000_000L, chiMicrosById.get(5) - chiMicrosById.get(4),
                "DST fall-back overlap instants must differ by exactly 1 hour");
    }

    // -------------------------------------------------------------------------
    // 5. All scalar & complex types + input_format_null_as_default=0 (26.10 #122137)
    // -------------------------------------------------------------------------

    @Test
    @Order(5)
    @DisplayName("5. Scalar & complex types round-trip and Nullable explicit NULL preservation")
    public void testAllTypesAndNullPreservation() throws Exception {
        String table = uniqueTable("all_types");
        try (Statement st = sharedConn.createStatement()) {
            st.execute("CREATE TABLE " + qualified(table) + " ("
                    + "id Int32, "
                    + "c_i8 Int8, c_i16 Int16, c_i32 Int32, c_i64 Int64, "
                    + "c_u8 UInt8, c_u16 UInt16, c_u32 UInt32, c_u64 UInt64, "
                    + "c_f32 Float32, c_f64 Float64, "
                    + "c_dec10 Decimal(10, 2), c_dec38 Decimal(38, 10), "
                    + "c_str String, c_fstr FixedString(8), "
                    + "c_uuid UUID, c_bool Bool, "
                    + "c_enum Enum8('alpha' = 1, 'beta' = 2), "
                    + "c_lc LowCardinality(String), "
                    + "c_arr Array(String), "
                    + "c_map Map(String, String), "
                    + "c_null_int Nullable(Int32) DEFAULT 42, "
                    + "c_null_str Nullable(String) DEFAULT 'fallback'"
                    + ") ENGINE = MergeTree ORDER BY id");
        }

        // Verify ClickHouseDataTypeMapper resolves core schemas cleanly
        assertEquals(ClickHouseDataType.Int32,
                ClickHouseDataTypeMapper.getClickHouseDataType(Schema.Type.INT32, null));
        assertEquals(ClickHouseDataType.String,
                ClickHouseDataTypeMapper.getClickHouseDataType(Schema.Type.STRING, null));
        assertEquals(ClickHouseDataType.Date32,
                ClickHouseDataTypeMapper.getClickHouseDataType(Schema.Type.INT32, Date.SCHEMA_NAME));
        assertEquals(ClickHouseDataType.DateTime64,
                ClickHouseDataTypeMapper.getClickHouseDataType(Schema.Type.STRING, ZonedTimestamp.SCHEMA_NAME));

        String trickyStr = "utf8-日本語-🚀-'single'-\"double\"-\\slash\\-\nnewline";
        UUID sampleUuid = UUID.fromString("12345678-1234-5678-1234-567812345678");
        BigDecimal dec10 = new BigDecimal("12345678.95");
        BigDecimal dec38 = new BigDecimal("99999999999999999999999999.1234567890");

        String insertSql = "INSERT INTO " + qualified(table)
                + " (id, c_i8, c_i16, c_i32, c_i64, c_u8, c_u16, c_u32, c_u64, "
                + "c_f32, c_f64, c_dec10, c_dec38, c_str, c_fstr, c_uuid, c_bool, "
                + "c_enum, c_lc, c_arr, c_map, c_null_int, c_null_str) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        try (PreparedStatement ps = sharedConn.prepareStatement(insertSql)) {
            // Row 1: full populated values + explicit NULLs for Nullable DEFAULT columns
            ps.setInt(1, 1);
            ps.setByte(2, (byte) -128);
            ps.setShort(3, (short) -32768);
            ps.setInt(4, -2_147_483_648);
            ps.setLong(5, -9_000_000_000_000L);
            ps.setInt(6, 255);
            ps.setInt(7, 65535);
            ps.setLong(8, 4_294_967_295L);
            ps.setBigDecimal(9, new BigDecimal("18446744073709551615"));
            ps.setFloat(10, 3.25f);
            ps.setDouble(11, 2.718281828459045);
            ps.setBigDecimal(12, dec10);
            ps.setBigDecimal(13, dec38);
            ps.setString(14, trickyStr);
            ps.setString(15, "fixed123");
            ps.setObject(16, sampleUuid);
            ps.setBoolean(17, true);
            ps.setString(18, "beta");
            ps.setString(19, "low-card-val");
            ps.setObject(20, new String[]{"one", "two", "three"});
            Map<String, String> mapVal = new LinkedHashMap<>();
            mapVal.put("k1", "v1");
            mapVal.put("k2", "v2");
            ps.setObject(21, mapVal);
            ps.setObject(22, null);
            ps.setObject(23, null);
            ps.addBatch();

            // Row 2: empty string + non-null Nullable values
            ps.setInt(1, 2);
            ps.setByte(2, (byte) 127);
            ps.setShort(3, (short) 32767);
            ps.setInt(4, 2_147_483_647);
            ps.setLong(5, 9_000_000_000_000L);
            ps.setInt(6, 0);
            ps.setInt(7, 0);
            ps.setLong(8, 0L);
            ps.setBigDecimal(9, BigDecimal.ZERO);
            ps.setFloat(10, 0.0f);
            ps.setDouble(11, 0.0);
            ps.setBigDecimal(12, new BigDecimal("0.00"));
            ps.setBigDecimal(13, new BigDecimal("0.0000000000"));
            ps.setString(14, "");
            ps.setString(15, "abcdefgh");
            ps.setObject(16, sampleUuid);
            ps.setBoolean(17, false);
            ps.setString(18, "alpha");
            ps.setString(19, "");
            ps.setObject(20, new String[]{});
            ps.setObject(21, Collections.emptyMap());
            ps.setInt(22, 99);
            ps.setString(23, "present");
            ps.addBatch();

            ps.executeBatch();
        }

        try (Statement st = sharedConn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT id, c_i8, c_i16, c_i32, c_i64, c_u8, c_u16, c_u32, toString(c_u64), "
                             + "c_f32, c_f64, toString(c_dec10), toString(c_dec38), c_str, toString(c_fstr), "
                             + "toString(c_uuid), c_bool, toString(c_enum), c_lc, length(c_arr), "
                             + "c_map['k1'], c_null_int IS NULL, c_null_str IS NULL, c_null_int, c_null_str "
                             + "FROM " + qualified(table) + " ORDER BY id")) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
            assertEquals(-128, rs.getByte(2));
            assertEquals(-32768, rs.getShort(3));
            assertEquals(-2_147_483_648, rs.getInt(4));
            assertEquals(-9_000_000_000_000L, rs.getLong(5));
            assertEquals(255, rs.getInt(6));
            assertEquals(65535, rs.getInt(7));
            assertEquals(4_294_967_295L, rs.getLong(8));
            assertEquals("18446744073709551615", rs.getString(9));
            assertEquals(3.25f, rs.getFloat(10), 0.0001f);
            assertEquals(2.718281828459045, rs.getDouble(11), 1e-12);
            assertEquals(0, dec10.compareTo(new BigDecimal(rs.getString(12))),
                    "Decimal(10,2) mismatch: " + rs.getString(12));
            assertEquals(0, dec38.compareTo(new BigDecimal(rs.getString(13))),
                    "Decimal(38,10) mismatch: " + rs.getString(13));
            assertEquals(trickyStr, rs.getString(14));
            assertEquals("fixed123", rs.getString(15));
            assertEquals(sampleUuid.toString(), rs.getString(16));
            assertTrue(rs.getBoolean(17));
            assertEquals("beta", rs.getString(18));
            assertEquals("low-card-val", rs.getString(19));
            assertEquals(3, rs.getInt(20));
            assertEquals("v1", rs.getString(21));
            // input_format_null_as_default=0: explicit NULL must NOT become 42 / 'fallback'
            assertEquals(1, rs.getInt(22), "Nullable(Int32) DEFAULT 42 must stay NULL");
            assertEquals(1, rs.getInt(23), "Nullable(String) DEFAULT 'fallback' must stay NULL");
            assertNull(rs.getObject(24));
            assertNull(rs.getObject(25));

            assertTrue(rs.next());
            assertEquals(2, rs.getInt(1));
            assertEquals("", rs.getString(14));
            assertEquals(0, rs.getInt(22));
            assertEquals(0, rs.getInt(23));
            assertEquals(99, rs.getInt(24));
            assertEquals("present", rs.getString(25));
            assertFalse(rs.next());
        }
    }

    // -------------------------------------------------------------------------
    // 6. Schema evolution / DDL replication (25.12 #84770, 26.10 #124597)
    // -------------------------------------------------------------------------

    @Test
    @Order(6)
    @DisplayName("6. Schema evolution: ADD, MODIFY Nullable->T DEFAULT, RENAME, DROP + metadata refresh")
    public void testSchemaEvolutionAndMetadataRefresh() throws Exception {
        String table = uniqueTable("schema_evol");
        try (Statement st = sharedConn.createStatement()) {
            st.execute("CREATE TABLE " + qualified(table)
                    + " (id Int32, name String, `_version` UInt64, `is_deleted` UInt8)"
                    + " ENGINE = ReplacingMergeTree(_version, is_deleted) ORDER BY id");
        }

        try (Connection dbConn = openDbConnection(false)) {
            DbWriter writer = new DbWriter(
                    host, port, testDatabase, table, user, password, config, null, dbConn);
            assertEquals(4, writer.getColumnNameToDataTypeMap().size());

            // 1) ADD COLUMN Nullable(String)
            try (Statement st = dbConn.createStatement()) {
                st.execute("ALTER TABLE " + qualified(table) + " ADD COLUMN extra Nullable(String)");
            }
            writer.updateColumnNameToDataTypeMap();
            assertEquals("Nullable(String)", writer.getColumnNameToDataTypeMap().get("extra"));

            try (PreparedStatement ps = dbConn.prepareStatement(
                    "INSERT INTO " + qualified(table) + " (id, name, extra, `_version`, `is_deleted`) VALUES (?, ?, ?, ?, ?)")) {
                ps.setInt(1, 1);
                ps.setString(2, "row1");
                ps.setString(3, "v1");
                ps.setLong(4, 1L);
                ps.setInt(5, 0);
                ps.execute();
            }

            // 2) MODIFY COLUMN Nullable(String) -> String DEFAULT 'def' (25.12 #84770, 26.10 #124597)
            try (Statement st = dbConn.createStatement()) {
                st.execute("ALTER TABLE " + qualified(table)
                        + " MODIFY COLUMN extra String DEFAULT 'def'");
            }
            writer.updateColumnNameToDataTypeMap();
            assertEquals("String", writer.getColumnNameToDataTypeMap().get("extra"));

            // 3) RENAME COLUMN extra -> extra_renamed
            try (Statement st = dbConn.createStatement()) {
                st.execute("ALTER TABLE " + qualified(table)
                        + " RENAME COLUMN extra TO extra_renamed");
            }
            writer.updateColumnNameToDataTypeMap();
            assertFalse(writer.getColumnNameToDataTypeMap().containsKey("extra"));
            assertEquals("String", writer.getColumnNameToDataTypeMap().get("extra_renamed"));

            try (PreparedStatement ps = dbConn.prepareStatement(
                    "INSERT INTO " + qualified(table)
                            + " (id, name, extra_renamed, `_version`, `is_deleted`) VALUES (?, ?, ?, ?, ?)")) {
                ps.setInt(1, 2);
                ps.setString(2, "row2");
                ps.setString(3, "after-rename");
                ps.setLong(4, 2L);
                ps.setInt(5, 0);
                ps.execute();
            }

            // 4) DROP COLUMN extra_renamed
            try (Statement st = dbConn.createStatement()) {
                st.execute("ALTER TABLE " + qualified(table) + " DROP COLUMN extra_renamed");
            }
            writer.updateColumnNameToDataTypeMap();
            assertFalse(writer.getColumnNameToDataTypeMap().containsKey("extra_renamed"));

            try (PreparedStatement ps = dbConn.prepareStatement(
                    "INSERT INTO " + qualified(table)
                            + " (id, name, `_version`, `is_deleted`) VALUES (?, ?, ?, ?)")) {
                ps.setInt(1, 3);
                ps.setString(2, "row3");
                ps.setLong(3, 3L);
                ps.setInt(4, 0);
                ps.execute();
            }

            try (Statement st = dbConn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT count() FROM " + qualified(table) + " FINAL")) {
                assertTrue(rs.next());
                assertEquals(3, rs.getInt(1));
            }
        }
    }

    // -------------------------------------------------------------------------
    // 7. Large batch (26.12 #130326), quoted identifiers (clickhouse-java#3775),
    //    and wide table (26.4 #103285)
    // -------------------------------------------------------------------------

    @Test
    @Order(7)
    @DisplayName("7. Large batch (5,000 rows / multi-MiB), quoted dotted/reserved identifiers, and wide table (55 cols)")
    public void testLargeBatchQuotedIdentifiersAndWideTable() throws Exception {
        // 7a. Large batch (5,000 rows * ~512B payload = ~2.5 MiB compressed HTTP request)
        String largeTable = uniqueTable("large_batch");
        try (Statement st = sharedConn.createStatement()) {
            st.execute("CREATE TABLE " + qualified(largeTable)
                    + " (id Int32, payload String) ENGINE = MergeTree ORDER BY id");
        }
        StringBuilder padBuilder = new StringBuilder(512);
        for (int i = 0; i < 64; i++) {
            padBuilder.append("01234567");
        }
        String payloadPrefix = padBuilder.toString();

        int batchRows = 5_000;
        long expectedIdSum = (long) batchRows * (batchRows + 1) / 2;
        try (PreparedStatement ps = sharedConn.prepareStatement(
                "INSERT INTO " + qualified(largeTable) + " (id, payload) VALUES (?, ?)")) {
            for (int i = 1; i <= batchRows; i++) {
                ps.setInt(1, i);
                ps.setString(2, payloadPrefix + "-" + i);
                ps.addBatch();
            }
            ps.executeBatch();
        }
        try (Statement st = sharedConn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT count(), sum(toInt64(id)), min(length(payload)) FROM " + qualified(largeTable))) {
            assertTrue(rs.next());
            assertEquals(batchRows, rs.getInt(1));
            assertEquals(expectedIdSum, rs.getLong(2));
            assertTrue(rs.getInt(3) > 512);
        }

        // 7b. Backtick-quoted dotted & reserved identifiers (clickhouse-java#3775)
        String quotedTable = uniqueTable("quoted_ids");
        try (Statement st = sharedConn.createStatement()) {
            st.execute("CREATE TABLE " + qualified(quotedTable)
                    + " (`order.id` Int32, `select` String, `from.table` String)"
                    + " ENGINE = MergeTree ORDER BY `order.id`");
        }
        try (PreparedStatement ps = sharedConn.prepareStatement(
                "INSERT INTO " + qualified(quotedTable)
                        + " (`order.id`, `select`, `from.table`) VALUES (?, ?, ?)")) {
            ps.setInt(1, 77);
            ps.setString(2, "reserved-col-val");
            ps.setString(3, "dotted-col-val");
            ps.execute();
        }
        try (Statement st = sharedConn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT `order.id`, `select`, `from.table` FROM " + qualified(quotedTable))) {
            assertTrue(rs.next());
            assertEquals(77, rs.getInt(1));
            assertEquals("reserved-col-val", rs.getString(2));
            assertEquals("dotted-col-val", rs.getString(3));
        }

        // 7c. Wide table (55 columns — 26.4 #103285)
        String wideTable = uniqueTable("wide_table");
        int numCols = 55;
        StringBuilder ddl = new StringBuilder("CREATE TABLE ").append(qualified(wideTable)).append(" (id Int32");
        StringBuilder colList = new StringBuilder("id");
        StringBuilder placeholders = new StringBuilder("?");
        for (int c = 1; c < numCols; c++) {
            String colName = "col_" + c;
            String colType;
            if (c % 3 == 0) {
                colType = "Nullable(Float64)";
            } else if (c % 3 == 1) {
                colType = "String";
            } else {
                colType = "Int64";
            }
            ddl.append(", ").append(colName).append(" ").append(colType);
            colList.append(", ").append(colName);
            placeholders.append(", ?");
        }
        ddl.append(") ENGINE = MergeTree ORDER BY id");

        try (Statement st = sharedConn.createStatement()) {
            st.execute(ddl.toString());
        }
        try (PreparedStatement ps = sharedConn.prepareStatement(
                "INSERT INTO " + qualified(wideTable) + " (" + colList + ") VALUES (" + placeholders + ")")) {
            ps.setInt(1, 1);
            for (int c = 1; c < numCols; c++) {
                if (c % 3 == 0) {
                    ps.setDouble(c + 1, c * 1.25);
                } else if (c % 3 == 1) {
                    ps.setString(c + 1, "val-" + c);
                } else {
                    ps.setLong(c + 1, c * 1000L);
                }
            }
            ps.execute();
        }
        try (Statement st = sharedConn.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM " + qualified(wideTable) + " WHERE id = 1")) {
            assertTrue(rs.next());
            assertEquals(numCols, rs.getMetaData().getColumnCount());
            assertEquals(1, rs.getInt(1));
            assertEquals("val-1", rs.getString("col_1"));
            assertEquals(2000L, rs.getLong("col_2"));
            assertEquals(3.75, rs.getDouble("col_3"), 0.0001);
            assertNotEquals("", rs.getString("col_52"));
            assertEquals(54 * 1.25, rs.getDouble("col_54"), 0.0001);
        }
    }

    // -------------------------------------------------------------------------
    // 8. JDBC transport, BaseDbWriter.DEFAULT_CUSTOM_SETTINGS, and async_insert
    //    immediate visibility (clickhouse-jdbc 0.11.3 + ClickHouse 26.3+ #97590)
    // -------------------------------------------------------------------------

    @Test
    @Order(8)
    @DisplayName("8. JDBC transport, BaseDbWriter.DEFAULT_CUSTOM_SETTINGS, and immediate visibility after executeBatch()")
    public void testJdbcTransportAndCustomSettings() throws Exception {
        // 8a. Verify BaseDbWriter.DEFAULT_CUSTOM_SETTINGS contract and live session settings
        assertTrue(BaseDbWriter.DEFAULT_CUSTOM_SETTINGS.contains("input_format_null_as_default=0"),
                "DEFAULT_CUSTOM_SETTINGS must enforce input_format_null_as_default=0");
        assertTrue(BaseDbWriter.DEFAULT_CUSTOM_SETTINGS.contains("allow_experimental_object_type=1"),
                "DEFAULT_CUSTOM_SETTINGS must include allow_experimental_object_type=1");
        assertTrue(BaseDbWriter.DEFAULT_CUSTOM_SETTINGS.contains("insert_allow_materialized_columns=1"),
                "DEFAULT_CUSTOM_SETTINGS must include insert_allow_materialized_columns=1");

        try (Connection conn = openDbConnection(false);
             Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT getSetting('input_format_null_as_default')")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1),
                        "Live session must enforce input_format_null_as_default=0 from DEFAULT_CUSTOM_SETTINGS");
            }
            try (ResultSet rs = st.executeQuery("SELECT getSetting('insert_allow_materialized_columns')")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1),
                        "Live session must enforce insert_allow_materialized_columns=1 from DEFAULT_CUSTOM_SETTINGS");
            }

            // 8b. Verify immediate row visibility after executeBatch() on all ClickHouse versions
            // (including 26.3+ where clickhouse-jdbc 0.11.3 defers to server-default async_insert=1
            // with wait_for_async_insert=1).
            String visTable = uniqueTable("batch_visibility");
            st.execute("CREATE TABLE " + qualified(visTable)
                    + " (id Int32, val String) ENGINE = MergeTree ORDER BY id");

            int rows = 50;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO " + qualified(visTable) + " (id, val) VALUES (?, ?)")) {
                for (int i = 1; i <= rows; i++) {
                    ps.setInt(1, i);
                    ps.setString(2, "row-" + i);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            // Query immediately with zero sleep: all rows must already be visible.
            try (ResultSet rs = st.executeQuery(
                    "SELECT count(), sum(toInt64(id)) FROM " + qualified(visTable))) {
                assertTrue(rs.next());
                assertEquals(rows, rs.getInt(1), "All rows must be immediately visible after executeBatch()");
                assertEquals((long) rows * (rows + 1) / 2, rs.getLong(2));
            }
        }

        // 8c. Verify user clickhouse.jdbc.settings (e.g. async_insert=0) is honoured while
        // BaseDbWriter still appends input_format_null_as_default=0.
        Map<String, String> customRaw = new HashMap<>(config.originalsStrings());
        customRaw.put(ClickHouseSinkConnectorConfigVariables.JDBC_SETTINGS.toString(), "async_insert=0");
        ClickHouseSinkConnectorConfig customCfg = new ClickHouseSinkConnectorConfig(customRaw);
        String jdbcUrl = BaseDbWriter.getConnectionString(host, port, testDatabase);
        try (Connection customConn = BaseDbWriter.createConnection(
                jdbcUrl, BaseDbWriter.DATABASE_CLIENT_NAME, user, password, testDatabase, customCfg);
             Statement st = customConn.createStatement()) {
            assertNotNull(customConn);
            try (ResultSet rs = st.executeQuery(
                    "SELECT getSetting('async_insert'), getSetting('input_format_null_as_default')")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "Explicit clickhouse.jdbc.settings async_insert=0 must take effect");
                assertEquals(0, rs.getInt(2), "input_format_null_as_default=0 must remain enforced");
            }
        }
    }
}
