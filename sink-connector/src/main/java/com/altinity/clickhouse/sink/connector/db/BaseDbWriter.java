package com.altinity.clickhouse.sink.connector.db;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.db.operations.ClickHouseCreateDatabase;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * BaseDbWriter is a base class for writing data to a ClickHouse
 * database. It provides methods for connection handling, creating
 * destination databases, and utility functions such as splitting
 * JDBC properties.
 */
public class BaseDbWriter {

    /**
     * Base delay in milliseconds used for retry attempts. The actual delay
     * for a retry is computed as <code>maxRetries * RETRY_DELAY_MS</code>.
     */
    private static final int RETRY_DELAY_MS = 5000;

    /**
     * The name of the database client.
     */
    public static final String DATABASE_CLIENT_NAME = "Sink_Connector";

    /**
     * The system database name.
     */
    public static final String SYSTEM_DB = "system";

    /**
     * The active database connection.
     */
    protected Connection conn;

    /**
     * The hostname of the database server.
     */
    private String hostName;

    /**
     * The port number of the database server.
     */
    private Integer port;

    /**
     * The name of the database.
     */
    protected String database;

    /**
     * The username for the database connection.
     */
    private String userName;

    /**
     * The password for the database connection.
     */
    private String password;

    /**
     * The ClickHouse sink connector configuration.
     */
    private ClickHouseSinkConnectorConfig config;

    /**
     * Logger instance for BaseDbWriter.
     */
    private static final Logger log =
            LogManager.getLogger(BaseDbWriter.class);

    /**
     * Constructs a BaseDbWriter instance with the provided parameters.
     *
     * @param hostName the host name of the database server
     * @param port the port number of the database server
     * @param database the name of the database
     * @param userName the username for the database connection
     * @param password the password for the database connection
     * @param config the ClickHouse sink connector configuration
     * @param conn an existing Connection object; if null, a new one may be
     *             created later
     */
    public BaseDbWriter(String hostName, Integer port, String database,
                        String userName, String password,
                        ClickHouseSinkConnectorConfig config, Connection conn) {
        this.hostName = hostName;
        this.port = port;
        this.database = database;
        this.userName = userName;
        this.password = password;
        this.config = config;
        this.conn = conn;
        // No server time zone is read here. The value was write-only (never read by this class or
        // its subclasses), and reading it eagerly made construction throw when no connection was
        // available (B2: no silent UTC, so the throw is the loud answer). Consumers that need the
        // zone call DBMetadata.getServerTimeZone at the point of use.
    }

    /**
     * Creates the destination database if it does not already exist.
     *
     * @param databaseName the name of the destination database to create
     * @param useOnCluster whether to execute the operation on the cluster
     * @throws RuntimeException if the database creation fails after the
     *         maximum number of retries
     */
    protected void createDestinationDatabase(String databaseName, Boolean useOnCluster, ClickHouseSinkConnectorConfig config) {
        DBMetadata metadata = new DBMetadata(config);
        try {
            if (!metadata.checkIfDatabaseExists(this.conn, databaseName)) {
                new ClickHouseCreateDatabase()
                        .createNewDatabase(this.conn, databaseName, useOnCluster, this.config);
            }
        } catch (Exception e) {
            int maxRetries = 0;
            // Get max retries from configuration, default to 10
            int MAX_RETRIES = 10;
            try {
                if (config.getInt(ClickHouseSinkConnectorConfigVariables.ERRORS_MAX_RETRIES.toString()) != null) {
                    MAX_RETRIES = config.getInt(ClickHouseSinkConnectorConfigVariables.ERRORS_MAX_RETRIES.toString());
                }
            } catch (Exception ex) {
                log.warn("Error retrieving errors.max.retries configuration, using default: " + MAX_RETRIES);
            }
            
            log.error("Error creating Database: " + databaseName);

            // Retry creating the database until max retries is reached.
            boolean createDatabaseFailed = false;
            while (maxRetries++ < MAX_RETRIES) {
                try {
                    Thread.sleep(maxRetries * RETRY_DELAY_MS);
                    if (!metadata.checkIfDatabaseExists(this.conn,
                            databaseName)) {
                        new ClickHouseCreateDatabase()
                                .createNewDatabase(this.conn, databaseName, useOnCluster, this.config);
                        createDatabaseFailed = true;
                        break;
                    }
                } catch (Exception ex) {
                    log.error("Retry Number: " + maxRetries + " of "
                            + MAX_RETRIES + "  Error creating Database: "
                            + databaseName);
                }
            }
            // If database creation still fails, throw a runtime exception.
            if (!createDatabaseFailed) {
                throw new RuntimeException("Error creating Database: "
                        + databaseName, e);
            }
        }
    }

    /**
     * ClickHouse setting that, at its server default of {@code 1}, silently
     * replaces a NULL inserted into a non-Nullable column with the column's
     * DEFAULT expression. The connector binds source NULLs explicitly (Spec
     * 07.07 section 3.2), which protects nothing if the server then swaps in
     * the DEFAULT and reports success; measured with clickhouse local 24.8.14
     * on {@code v Int32 DEFAULT 7}: the row stored {@code 7}. With the setting
     * at {@code 0} the same insert is rejected (Code 53 TYPE_MISMATCH), so the
     * batch fails loudly and the ClickHouse column can be corrected.
     */
    static final String NULL_AS_DEFAULT_SETTING = "input_format_null_as_default";

    /**
     * The ClickHouse session settings every connection is opened with when
     * {@code clickhouse.jdbc.settings} is not configured (Spec 07.07 section 3.2.1).
     */
    static final String DEFAULT_CUSTOM_SETTINGS = NULL_AS_DEFAULT_SETTING + "=0,"
            + "allow_experimental_object_type=1,insert_allow_materialized_columns=1";

    /**
     * Resolves the {@code custom_settings} JDBC property from the user's
     * {@code clickhouse.jdbc.settings} value.
     *
     * <p>The user's list is MERGED with {@link #DEFAULT_CUSTOM_SETTINGS}: every
     * user entry is kept, in the user's order, and every default key the user
     * did not mention is appended. A user entry therefore overrides the default
     * for that one key only; configuring an unrelated session setting must not
     * silently drop {@code insert_allow_materialized_columns=1} or
     * {@code allow_experimental_object_type=1}, nor re-enable DEFAULT
     * substitution by omitting {@code input_format_null_as_default=0}. A user
     * who sets a default key explicitly, to either value, is honoured -- the
     * choice is then visible in the configuration rather than silent.</p>
     *
     * <p>Entries are split with {@code split("=", 2)} and trimmed, so a value
     * may itself contain {@code =}; empty entries are skipped.</p>
     *
     * @param userJdbcSettings the configured {@code clickhouse.jdbc.settings},
     *                         may be null or empty
     * @return the comma-separated settings list to open connections with
     */
    static String customSettings(String userJdbcSettings) {
        if (userJdbcSettings == null || userJdbcSettings.trim().isEmpty()) {
            return DEFAULT_CUSTOM_SETTINGS;
        }
        Map<String, String> merged = parseSettingsList(userJdbcSettings);
        if (!merged.containsKey(NULL_AS_DEFAULT_SETTING)) {
            log.info("{} does not set {}; appending {}=0 so a source NULL bound for a "
                            + "non-Nullable column is rejected rather than replaced by the column DEFAULT",
                    ClickHouseSinkConnectorConfigVariables.JDBC_SETTINGS, NULL_AS_DEFAULT_SETTING,
                    NULL_AS_DEFAULT_SETTING);
        }
        parseSettingsList(DEFAULT_CUSTOM_SETTINGS).forEach(merged::putIfAbsent);
        StringBuilder out = new StringBuilder();
        // Every value is non-null: parseSettingsList refuses a bare key, so the
        // emitted list can never carry one.
        merged.forEach((key, value) -> {
            if (out.length() > 0) {
                out.append(',');
            }
            out.append(key).append('=').append(value);
        });
        return out.toString();
    }

    /**
     * Parses a {@code key=value,key=value} list into an insertion-ordered map.
     * Keys and values are trimmed, the value is everything after the FIRST
     * {@code =}, and empty entries are skipped. A repeated key keeps its last
     * value.
     *
     * <p>An entry with no {@code =} (for example the user wrote
     * {@code clickhouse.jdbc.settings=async_insert}) or with an empty key is
     * REFUSED, with the raw entry in the message. Emitting it would produce
     * {@code custom_settings=async_insert,input_format_null_as_default=0,...},
     * which the ClickHouse JDBC driver rejects as a malformed setting; and the
     * sibling {@link #splitJdbcProperties} already refuses the same input, so
     * the two parsers now agree instead of disagreeing.</p>
     *
     * @param list the configured list; null yields an empty map
     * @return the parsed settings, in the user's order
     * @throws IllegalArgumentException when an entry is not {@code key=value}
     */
    private static Map<String, String> parseSettingsList(String list) {
        Map<String, String> result = new LinkedHashMap<>();
        if (list == null) {
            return result;
        }
        for (String entry : list.split(",")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] keyValue = trimmed.split("=", 2);
            String key = keyValue[0].trim();
            if (keyValue.length < 2 || key.isEmpty()) {
                throw new IllegalArgumentException(
                        "Malformed ClickHouse session setting (expected key=value): '" + trimmed
                                + "'. A bare setting key cannot be emitted in custom_settings: the "
                                + "ClickHouse JDBC driver rejects the whole connection property.");
            }
            result.put(key, keyValue[1].trim());
        }
        return result;
    }

    /**
     * Splits a JDBC properties string into a Properties object.
     * The input string should be in the format:
     * "key1=value1,key2=value2,..."
     *
     * <p>Each entry is split on the FIRST {@code =} only, so a value may
     * contain {@code =} (base64 padding, custom settings such as
     * {@code a=b}); key and value are trimmed; empty entries (for example a
     * trailing comma) are skipped.</p>
     *
     * @param jdbcProperties the JDBC properties string; null yields no properties
     * @return a Properties object populated with the key-value pairs from
     *         the input string
     * @throws IllegalArgumentException when a non-empty entry has no
     *         {@code =} or an empty key
     */
    public static Properties splitJdbcProperties(String jdbcProperties) {
        Properties properties = new Properties();
        if (jdbcProperties == null) {
            return properties;
        }
        for (String property : jdbcProperties.split(",")) {
            if (property.trim().isEmpty()) {
                continue;
            }
            String[] keyValue = property.split("=", 2);
            String key = keyValue[0].trim();
            if (keyValue.length < 2 || key.isEmpty()) {
                // Quote the RAW entry, not just the key: a trailing comma or a
                // stray '=' is invisible when the message shows the key alone,
                // and the caller has no other way to find the offending value.
                throw new IllegalArgumentException(
                        "Malformed JDBC property entry (expected key=value): '" + property
                                + "' (key '" + key + "')");
            }
            properties.setProperty(key, keyValue[1].trim());
        }
        return properties;
    }

    /**
     * Connection properties that the ClickHouse V2 driver (clickhouse-jdbc
     * 0.9.8) does not map, and therefore rejects when they are present.
     * <p>
     * The V2 client validates the whole property set up front and throws
     * {@code ClientMisconfigurationException: Unknown and unmapped config
     * properties: [...]} for any key it does not map, unless
     * {@code ignore_unknown_config_key} is set. {@code createConnection()}
     * surfaces that as "Failed to create connection". These values arrive
     * from the {@code clickhouse.jdbc.params} setting, so a deployment that
     * carries them would fail to connect until it edited its configuration.
     * <p>
     * The driver bytecode was checked for both keys: neither name is a V2
     * property, and no V2 property with the same meaning was verified. The
     * connector therefore removes them. {@code socket_timeout},
     * {@code connection_timeout} and {@code http_keep_alive_timeout} are V2
     * properties and are passed through unchanged. The mapping, with the
     * javap citations, is in {@code doc/jdbc-property-mapping.md}.
     */
    static final String[] V1_ONLY_PROPERTIES = {
            "keepalive.timeout",
            "max_buffer_size",
    };

    /**
     * Property keys whose removal has already been reported at WARN in this
     * JVM. {@link #dropV1OnlyProperties} runs on EVERY {@code createConnection()}
     * call -- with a worker pool, several times a minute for the life of the
     * process -- and one WARN per call is noise that hides real warnings. The
     * property is still removed every time; only the first report is a WARN.
     */
    private static final java.util.Set<String> WARNED_V1_ONLY_PROPERTIES =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Removes V1-only connection properties when the V2 driver is in use, so
     * that a configuration written for the legacy driver keeps working instead
     * of failing the connection outright. Each removal is logged: at WARN the
     * first time a key is seen in this process, at DEBUG afterwards.
     * <p>
     * The V1 branch in {@code createConnection()} is not reached from
     * configuration: {@code clickhouse.jdbc.v1=true} is refused at parse time
     * (spec 03.08), so this filter applies to every connection the connector
     * opens.
     *
     * @param properties the connection properties, modified in place.
     * @return the number of properties removed.
     */
    static int dropV1OnlyProperties(Properties properties) {
        int removed = 0;
        for (String key : V1_ONLY_PROPERTIES) {
            if (properties.remove(key) != null) {
                removed++;
                if (WARNED_V1_ONLY_PROPERTIES.add(key)) {
                    log.warn("Ignoring JDBC property '{}': the ClickHouse V2 driver does not "
                            + "recognise it and rejects the connection when it is present. "
                            + "Remove it from clickhouse.jdbc.params "
                            + "(see doc/jdbc-property-mapping.md).", key);
                } else {
                    log.debug("Ignoring JDBC property '{}' (V1-only; already reported once "
                            + "for this process).", key);
                }
            }
        }
        return removed;
    }

    /**
     * Retrieves the current database connection, replacing it when it is null
     * or has been closed.
     * <p>
     * Checking only for null was not enough: a pooled connection that has been
     * closed (returned to / evicted by the pool, or reaped after an idle
     * period) is a non-null object whose every subsequent use throws
     * {@code SQLException: Connection is closed}. Callers hold the writer for
     * the lifetime of the task and re-fetch through this method precisely so
     * that a stale handle gets replaced, so the closed case has to be handled
     * here too.
     *
     * @return a Connection object representing the current database
     *         connection
     */
    public Connection getConnection() {
        HikariDbSource.printConnectionInfo();
        if (isUnusable(this.conn)) {
            try {
                // Pass this writer's own server, not just the database name: a
                // name is not unique across concurrently addressed servers, so
                // resolving by name alone can return another writer's pool.
                this.conn = HikariDbSource.initiateNewConnectionIfClosed(
                        this.database, this.jdbcUrl());
            } catch (Exception e) {
                // Callers re-fetch through this method and tolerate a stale or null handle
                // (they fail on first use), so the contract stays "return this.conn"; the
                // cause and target are logged so the failure is attributable.
                log.error("Error retrieving new connection in getConnection for database '{}' (url {}): {}",
                        this.database, this.jdbcUrl(), e.toString(), e);
            }
        }
        return this.conn;
    }

    /**
     * The connection this writer holds RIGHT NOW, without re-acquiring one:
     * {@code null} or a closed handle is returned as-is.
     * <p>
     * For the owner's cleanup only. {@link #getConnection()} replaces an
     * unusable handle with a fresh pool checkout, which is the wrong thing to
     * do while shutting a worker down: it would open a connection in order to
     * close it, and against a pool that is already gone it would log an error
     * for nothing. The handle returned here may be one {@link #getConnection()}
     * re-acquired after the original became unusable, which the worker's
     * per-database map never saw -- that is exactly the one the owner has to
     * close (spec 01.01 §3.3 step 4a).
     *
     * @return the current connection, possibly null or closed.
     */
    public Connection heldConnection() {
        return this.conn;
    }

    /**
     * Returns the JDBC URL identifying the server this writer targets, or null
     * when the host and port are unknown.
     *
     * @return the JDBC URL, or null.
     */
    String jdbcUrl() {
        if (this.hostName == null || this.port == null) {
            return null;
        }
        return getConnectionString(this.hostName, this.port, this.database);
    }

    /**
     * Returns the hostname of the ClickHouse server this writer targets.
     *
     * @return the server hostname.
     */
    protected String getHostName() {
        return this.hostName;
    }

    /**
     * Returns true when the supplied connection cannot be used for a new
     * statement, i.e. it is null or already closed. A driver that throws while
     * answering {@link Connection#isClosed()} is treated as unusable as well,
     * since nothing can be done with such a handle either.
     *
     * @param connection the connection to inspect; may be null.
     * @return true when a replacement connection should be obtained.
     */
    public static boolean isUnusable(Connection connection) {
        if (connection == null) {
            return true;
        }
        try {
            return connection.isClosed();
        } catch (SQLException e) {
            log.warn("Could not determine connection state, treating it as closed", e);
            return true;
        }
    }

    /**
     * Constructs a JDBC connection string using the provided host, port, and
     * database.
     *
     * @param hostName the host or IP address of the database server
     * @param port the port number of the database server
     * @param database the name of the database
     * @return a JDBC connection string in the format
     *         "jdbc:clickhouse://host:port/database"
     */
    public static String getConnectionString(String hostName, Integer port,
                                             String database) {
        return String.format("jdbc:clickhouse://%s:%s/%s", hostName, port,
                database);
    }

    /**
     * Creates a new connection to ClickHouse using the given JDBC URL,
     * client name, username, password, and database name. Additional JDBC
     * parameters are merged from the configuration.
     *
     * @param url the JDBC URL (e.g., jdbc:clickhouse://host/database)
     * @param clientName the name of the client
     * @param userName the username for the database connection
     * @param password the password for the database connection
     * @param databaseName the name of the database
     * @param config the ClickHouse sink connector configuration
     * @return a Connection object to ClickHouse, or null if an error occurs
     * @throws IllegalArgumentException when {@code clickhouse.jdbc.settings} is malformed.
     *         A configuration error is not a connection failure: reporting it as one
     *         (with no stack trace) buried the offending entry behind a generic
     *         "Error creating ClickHouse connection" line.
     */
    public static Connection createConnection(String url, String clientName,
                                              String userName, String password,
                                              String databaseName,
                                              ClickHouseSinkConnectorConfig config) {
        String jdbcParams = "";
        String jdbcSettings = "";

        Connection conn = null;

        if(config != null) {
            jdbcParams = config.getString(ClickHouseSinkConnectorConfigVariables.JDBC_PARAMETERS.toString());
            jdbcSettings = config.getString(ClickHouseSinkConnectorConfigVariables.JDBC_SETTINGS.toString());
        }
        // Refused BEFORE the connection attempt and outside the catch below: an invalid
        // setting is a configuration contradiction the operator must see verbatim.
        String customSettings = customSettings(jdbcSettings);
        try {
            Properties properties = new Properties();
            properties.setProperty("client_name", clientName);
            properties.setProperty("custom_settings", customSettings);
            boolean connectionPoolDisable = config.getBoolean(ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_DISABLE.toString());
            // Set the http connection provider to HTTP_URL_CONNECTION if connection pool is enabled.
            if(!connectionPoolDisable) {
                properties.setProperty("http_connection_provider", "HTTP_URL_CONNECTION");
            }
            if (jdbcParams != null && !jdbcParams.isEmpty()) {
                log.info("**** JDBC PARAMS from configuration:" + jdbcParams);
                Properties userProps = splitJdbcProperties(jdbcParams);
                properties.putAll(userProps);
            }

            boolean useV1Driver = config.getBoolean(
                    ClickHouseSinkConnectorConfigVariables.JDBC_V1_DRIVER.toString());
            if (useV1Driver) {
                log.info("clickhouse.jdbc.v1=true — using legacy ClickHouse JDBC V1 driver");
            } else {
                dropV1OnlyProperties(properties);
            }
            SinkConnectorDataSource dataSource =
                    new SinkConnectorDataSource(url, properties, useV1Driver);

            if (connectionPoolDisable) {
                log.info("Connection pool is disabled, creating a new connection");
                conn = dataSource.getConnection(userName, password);
            } else {
                HikariDataSource hikariDbSource = HikariDbSource.getInstance(
                        dataSource, databaseName, config, userName, password);
                conn = hikariDbSource.getConnection();
            }
        } catch (Exception e) {
            // The exception OBJECT, not string concatenation: the concatenated form
            // printed only toString() and lost the stack trace.
            log.error("Error creating ClickHouse connection", e);
        }
        return conn;
    }
}
