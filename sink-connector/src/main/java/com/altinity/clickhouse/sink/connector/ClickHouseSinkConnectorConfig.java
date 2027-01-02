package com.altinity.clickhouse.sink.connector;


import com.altinity.clickhouse.sink.connector.deduplicator.DeDuplicationPolicy;
import com.altinity.clickhouse.sink.connector.deduplicator.DeDuplicationPolicyValidator;
import com.altinity.clickhouse.sink.connector.validators.DatabaseOverrideValidator;
import com.altinity.clickhouse.sink.connector.common.TimeZoneResolver;
import com.altinity.clickhouse.sink.connector.validators.JdbcV1DriverValidator;
import com.altinity.clickhouse.sink.connector.validators.KafkaProviderValidator;
import com.altinity.clickhouse.sink.connector.validators.TimeZoneValidator;
import com.altinity.clickhouse.sink.connector.validators.TopicToTableValidator;
import org.apache.kafka.common.config.AbstractConfig;
import org.apache.kafka.common.config.ConfigDef;
import org.apache.kafka.common.config.ConfigDef.Importance;
import org.apache.kafka.common.config.ConfigDef.Type;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Map;
import java.util.Set;

import static com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables.ERROR_TABLE_NAME;

/**
 * Connector configuration definition.
 * <p>
 * https://www.confluent.io/blog/write-a-kafka-connect-connector-with-configuration-handling/?_ga=2.60332132.837662403.1644687538-770780523.1642652755
 */
public class ClickHouseSinkConnectorConfig extends AbstractConfig {

    /**
     * Default buffer count value.
     */
    public static final long BUFFER_COUNT_DEFAULT = 100L;

    /**
     * Default port for ClickHouse.
     */
    private static final int DEFAULT_CLICKHOUSE_PORT = 8123;

    /**
     * Default endpoint port for metrics.
     */
    private static final int DEFAULT_METRICS_ENDPOINT_PORT = 8084;

    /**
     * Default buffer flush time (seconds).
     */
    private static final long DEFAULT_BUFFER_FLUSH_TIME = 30L;

    /**
     * Default buffer flush timeout (milliseconds).
     */
    private static final long DEFAULT_BUFFER_FLUSH_TIMEOUT = 1000L;

    /**
     * Default maximum records in the buffer before flush.
     */
    private static final long DEFAULT_BUFFER_MAX_RECORDS = 100000L;

    /**
     * Default thread pool size.
     */
    private static final int DEFAULT_THREAD_POOL_SIZE = 10;

    /**
     * Default for routing.by.primary.key: route by (table + primary-key
     * identity) so different rows of one hot table spread across writer threads
     * while every occurrence of the same row stays on one worker in binlog
     * order (spec 03.07). Set false to restore exact table-level routing.
     */
    private static final boolean DEFAULT_ROUTING_BY_PRIMARY_KEY = true;

    /**
     * Default maximum size of the queue, in batches. Public so the embedded
     * path applies the same bound to its single-threaded queue when the
     * property is absent (spec 01.05 section 3.6) instead of an unbounded one.
     */
    public static final int DEFAULT_MAX_QUEUE_SIZE = 500000;

    /**
     * Default hard cap on the ESTIMATED BYTES handed to the writers and not yet
     * acknowledged (spec 01.05 section 3.4 item 7): one quarter of the maximum
     * heap. The row cap is blind to row width; this one is not.
     */
    public static final long DEFAULT_HANDOFF_MAX_OUTSTANDING_BYTES = defaultHandoffBytes(Runtime.getRuntime().maxMemory());

    /**
     * Default most estimated bytes per JDBC INSERT chunk (spec 03.06 section
     * 3.1): 256 MiB. The driver holds a chunk as rendered SQL text, twice,
     * before it is sent, once per worker thread.
     */
    public static final long DEFAULT_BUFFER_MAX_BYTES = 256L << 20;

    /**
     * Default {@code insert.spill.threshold.bytes} (spec 03.06 section 3.4):
     * a chunk whose rendered size bound reaches 32 MiB is streamed to a spill
     * file and sent from disk instead of being rendered in memory.
     */
    public static final long DEFAULT_INSERT_SPILL_THRESHOLD_BYTES = 32L << 20;

    /**
     * Default {@code coalesce.max.wait.ms}: a worker writes what is queued at
     * once and never waits for more (spec 03.03 section 3.1.1 step 6).
     */
    public static final long DEFAULT_COALESCE_MAX_WAIT_MS = 0L;

    /**
     * Default {@code binlog.transaction.compression.check}: probe the MySQL
     * source and self-test the Transaction_payload decoder, warn on what cannot
     * be verified, refuse only what would certainly break (spec 01.08). The
     * lightweight preflight reads the raw property against this same default.
     */
    public static final String DEFAULT_BINLOG_TRANSACTION_COMPRESSION_CHECK = "auto";

    /** One quarter of the given maximum heap; a floor of 256 MiB when the heap is unknown or unlimited. */
    static long defaultHandoffBytes(long maxHeapBytes) {
        if (maxHeapBytes <= 0 || maxHeapBytes == Long.MAX_VALUE) {
            return 256L << 20;
        }
        return Math.max(256L << 20, maxHeapBytes / 4);
    }

    /**
     * Default hard cap on rows handed to the writers and not yet acknowledged
     * (spec 01.05 section 3.4). Rows, not batches: a Debezium batch can hold
     * one row or ten thousand, so a batch count bounds nothing in bytes.
     */
    private static final long DEFAULT_HANDOFF_MAX_OUTSTANDING_RECORDS = 500000L;

    /**
     * Default longest wait at the handoff hard cap before the engine stops
     * loudly (spec 01.05 section 3.4): ten minutes.
     */
    private static final long DEFAULT_HANDOFF_WAIT_TIMEOUT_MS = 600000L;

    /**
     * Default delay before the first retry of a batch that failed to write to
     * ClickHouse for a retriable reason (spec 10.02).
     */
    private static final long DEFAULT_BATCH_RETRY_BACKOFF_INITIAL_MS = 500L;

    /**
     * Default cap on the retry delay; the delay doubles per consecutive
     * failure of the same batch until it reaches this value (spec 10.02).
     */
    private static final long DEFAULT_BATCH_RETRY_BACKOFF_MAX_MS = 30000L;

    /**
     * Default timeout period for restarting the event loop (milliseconds).
     */
    private static final long DEFAULT_RESTART_EVENT_LOOP_TIMEOUT_PERIOD = 3000L;

    /**
     * Default maximum size for the connection pool.
     */
    private static final int DEFAULT_CONNECTION_POOL_MAX_SIZE = 500;

    /**
     * Default connection pool timeout (milliseconds).
     */
    private static final long DEFAULT_CONNECTION_POOL_TIMEOUT = 50000L;

    /**
     * Default minimum idle connections in the pool.
     */
    private static final int DEFAULT_CONNECTION_POOL_MIN_IDLE = 10;

    /**
     * Default maximum lifetime for connections in the pool (milliseconds).
     */
    private static final long DEFAULT_CONNECTION_POOL_MAX_LIFETIME = 300000L;

    /**
     * Default maximum number of retries for errors.
     */
    private static final int DEFAULT_ERRORS_MAX_RETRIES = 10;

    /**
     * Default error table name: the table {@code ErrorLogger} writes failed records and DDL to.
     * It was once the unused literal {@code error_table}, and the {@code default.error.table}
     * definition used its own KEY as the default, so an unset key resolved to the string
     * {@code default.error.table}.
     */
    static final String DEFAULT_ERROR_TABLE = "replica_source_error";

    /**
     * Order index for config definitions, used for grouping/ordering.
     */
    private static final int ORDER_0 = 0;
    private static final int ORDER_1 = 1;
    private static final int ORDER_2 = 2;
    private static final int ORDER_3 = 3;
    private static final int ORDER_5 = 5;
    private static final int ORDER_6 = 6;
    private static final int ORDER_7 = 7;
    private static final int ORDER_15 = 15;

    /**
     * Logger for this class.
     */
    private static final Logger log = LogManager.getLogger(
            ClickHouseSinkConnectorConfig.class);

    // Configuration groups
    /**
     * Configuration group for ClickHouse login info.
     */
    private static final String CONFIG_GROUP_CLICKHOUSE_LOGIN_INFO =
            "ClickHouse Login Info";

    /**
     * Configuration group for connector config.
     */
    private static final String CONFIG_GROUP_CONNECTOR_CONFIG =
            "Connector Config";

    /**
     * Configuration group for de-duplicator config.
     */
    private static final String CONFIG_GROUP_DE_DUPLICATOR_CONFIG =
            "DeDuplicator Config";

    /**
     * Configuration group for task config.
     */
    private static final String CONFIG_GROUP_TASK_CONFIG = "Task Config";

    /**
     * Constructor with properties map.
     *
     * @param properties The map of config properties.
     */
    public ClickHouseSinkConnectorConfig(Map<String, String> properties) {
        this(newConfigDef(), properties);
    }

    /**
     * Constructor that takes a ConfigDef and properties map.
     *
     * @param config     The ConfigDef used by this configuration.
     * @param properties The map of config properties.
     */
    public ClickHouseSinkConnectorConfig(ConfigDef config,
                                         Map<String, String> properties) {
        super(config, checkedProperties(properties), false);
        warnIfNonDefaultValueDisabled(properties);
        warnIfIgnoreDelete(properties);
    }

    /**
     * Refuses an unset, misspelled or untrimmed zone key before Kafka parses the map, so the refusal names the key and
     * a suggested value (spec 07.03 section 3.1.2). Returns the map unchanged.
     */
    private static Map<String, String> checkedProperties(Map<String, String> properties) {
        TimeZoneValidator.validateRawProperties(properties);
        return properties;
    }

    /** Emitted at most once per JVM. */
    private static final java.util.concurrent.atomic.AtomicBoolean IGNORE_DELETE_WARNED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * {@code ignore_delete=true} is loss by design: the writer never binds the
     * delete marker, so rows the source deleted stay visible in ClickHouse
     * forever and the replica stops being equal to the source (Spec 10.04
     * section 3.7). It is an operator's explicit choice, so it is honoured, but
     * it is announced once at startup so nobody mistakes the divergence for a
     * bug later.
     *
     * @param properties the raw properties; {@code null} is tolerated.
     * @return whether the warning applies (exposed for tests).
     */
    static boolean isIgnoreDeleteEnabled(Map<String, String> properties) {
        if (properties == null) {
            return false;
        }
        String value = properties.get(ClickHouseSinkConnectorConfigVariables.IGNORE_DELETE.toString());
        return value != null && "true".equalsIgnoreCase(value.trim());
    }

    private static void warnIfIgnoreDelete(Map<String, String> properties) {
        if (isIgnoreDeleteEnabled(properties) && IGNORE_DELETE_WARNED.compareAndSet(false, true)) {
            log.warn("{}=true: source row removals are NOT replicated. Rows removed at the source stay "
                            + "visible in ClickHouse and the replica will no longer equal the source. "
                            + "This is loss by design; unset it unless that divergence is intended.",
                    ClickHouseSinkConnectorConfigVariables.IGNORE_DELETE.toString());
        }
    }

    /** Emitted at most once per JVM; the key is a no-op either way. */
    private static final java.util.concurrent.atomic.AtomicBoolean NON_DEFAULT_VALUE_WARNED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * {@code non.default.value=false} used to make the writer bind the
     * Connect-schema default (the MySQL column DEFAULT, via Debezium) in place
     * of a source NULL -- and {@code false} was the hardcoded default. The
     * source value is the only value there is to bind (Spec 07.07 section
     * 3.3), so the key no longer does anything; say so once when an operator
     * has explicitly asked for the old behaviour.
     */
    private static void warnIfNonDefaultValueDisabled(Map<String, String> properties) {
        if (properties == null) {
            return;
        }
        String key = ClickHouseSinkConnectorConfigVariables.NON_DEFAULT_VALUE.toString();
        String value = properties.get(key);
        if (value != null && "false".equalsIgnoreCase(value.trim())
                && NON_DEFAULT_VALUE_WARNED.compareAndSet(false, true)) {
            log.warn("{}=false is deprecated and ignored: the connector always binds the source "
                            + "value, including NULL, and never substitutes a column DEFAULT for it.",
                    key);
        }
    }

    /**
     * Sets default values for the config if they are not already specified.
     *
     * @param config The configuration map.
     */
    public static void setDefaultValues(Map<String, String> config) {
        setFieldToDefaultValue(config,
                ClickHouseSinkConnectorConfigVariables.BUFFER_COUNT.toString(),
                BUFFER_COUNT_DEFAULT);
    }

    /**
     * Sets one default value if it is not already in the config.
     *
     * @param config The configuration map.
     * @param key    The key to set.
     * @param value  The default value if key is not present.
     */
    static void setFieldToDefaultValue(Map<String, String> config, String key,
                                       Long value) {
        if (config.containsKey(key)) {
            // Value already specified
            return;
        }
        // No value specified, set default one
        config.put(key, "" + value);
        log.info("setFieldToDefaultValues(){}={}", key, value);
    }

    /**
     * Retrieves a property from the config map.
     *
     * @param config The configuration map.
     * @param key    The key to look up.
     * @return The value if present and not empty; null otherwise.
     */
    public static String getProperty(final Map<String, String> config,
                                     final String key) {
        if (config.containsKey(key) && !config.get(key).isEmpty()) {
            return config.get(key);
        } else {
            return null;
        }
    }

    /**
     * The names defined by the connector configuration, from the same {@link ConfigDef} that the
     * connector parses (spec 10.07 section 3.1).
     *
     * @return the defined configuration key names
     */
    public static Set<String> definedKeys() {
        return newConfigDef().names();
    }

    /**
     * Builds a new {@link ConfigDef} object, defining various connector
     * parameters.
     *
     * @return A new ConfigDef with all connector configuration definitions.
     */
    static ConfigDef newConfigDef() {
        return new ConfigDef()

                // Config Group "Connector config"
                .define(
                        ClickHouseSinkConnectorConfigVariables.CONNECTOR_CLASS
                                .toString(),
                        Type.STRING,
                        "",
                        null,
                        Importance.HIGH,
                        "Connector class"
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables
                                .CLICKHOUSE_TOPICS_TABLES_MAP.toString(),
                        Type.STRING,
                        "",
                        new TopicToTableValidator(),
                        Importance.LOW,
                        "Map of topics to tables (optional). Format : comma-separated "
                                + "tuples, e.g. <topic-1>:<table-1>,<topic-2>:<table-2>,...",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        ORDER_0,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables
                                .CLICKHOUSE_TOPICS_TABLES_MAP.toString()
                )
                // Define overrides map for ClickHouse Database
                .define(
                        ClickHouseSinkConnectorConfigVariables
                                .CLICKHOUSE_DATABASE_OVERRIDE_MAP.toString(),
                        Type.STRING,
                        "",
                        new DatabaseOverrideValidator(),
                        Importance.LOW,
                        "Map of source to destination database(override) (optional). "
                                + "Format : comma-separated tuples, e.g. "
                                + "<src_database-1>:<dest_database-1>,"
                                + "<src_database-2>:<dest_database-2>,...",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        ORDER_0,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables
                                .CLICKHOUSE_DATABASE_OVERRIDE_MAP.toString()
                )

                // Config Group "DeDuplicator Config"
                .define(
                        ClickHouseSinkConnectorConfigVariables.BUFFER_COUNT
                                .toString(),
                        Type.LONG,
                        BUFFER_COUNT_DEFAULT,
                        ConfigDef.Range.atLeast(1),
                        Importance.LOW,
                        "BufCount",
                        CONFIG_GROUP_DE_DUPLICATOR_CONFIG,
                        ORDER_1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.BUFFER_COUNT
                                .toString()
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables
                                .DEDUPLICATION_POLICY.toString(),
                        Type.STRING,
                        DeDuplicationPolicy.OFF.name(),
                        new DeDuplicationPolicyValidator(),
                        Importance.LOW,
                        "What de-duplication policy to use",
                        CONFIG_GROUP_DE_DUPLICATOR_CONFIG,
                        ORDER_2,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables
                                .DEDUPLICATION_POLICY.toString()
                )

                // Config Group "Task Config"
                .define(
                        ClickHouseSinkConnectorConfigVariables.TASK_ID.toString(),
                        Type.LONG,
                        0,
                        ConfigDef.Range.atLeast(0),
                        Importance.LOW,
                        "TaskId",
                        CONFIG_GROUP_TASK_CONFIG,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.TASK_ID.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.PROVIDER_CONFIG.toString(),
                        Type.STRING,
                        KafkaProvider.UNKNOWN.name(),
                        new KafkaProviderValidator(),
                        Importance.LOW,
                        "Whether kafka is running on Confluent code, self hosted or other managed service",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        2,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.PROVIDER_CONFIG.toString())

                // Config Group "ClickHouse login info"
                .define(
                        ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_URL.toString(),
                        Type.STRING,
                        "localhost",
                        new ConfigDef.NonEmptyString(),
                        Importance.HIGH,
                        "ClickHouse Host Name",
                        CONFIG_GROUP_CLICKHOUSE_LOGIN_INFO,
                        0,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_URL.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_USER.toString(),
                        Type.STRING,
                        null,
                        new ConfigDef.NonEmptyString(),
                        Importance.HIGH,
                        "ClickHouse user name",
                        CONFIG_GROUP_CLICKHOUSE_LOGIN_INFO,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_USER.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_PASS.toString(),
                        Type.STRING,
                        null,
                        Importance.HIGH,
                        "ClickHouse password",
                        CONFIG_GROUP_CLICKHOUSE_LOGIN_INFO,
                        2,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_PASS.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_PORT.toString(),
                        Type.INT,
                        8123,
                        ConfigDef.Range.atLeast(1),
                        Importance.HIGH,
                        "ClickHouse database port number",
                        CONFIG_GROUP_CLICKHOUSE_LOGIN_INFO,
                        3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_PORT.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.STORE_KAFKA_METADATA.toString(),
                        Type.BOOLEAN,
                        "false",
                        Importance.LOW,
                        "True, if the kafka metadata needs to be stored in Clickhouse tables, false otherwise",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.STORE_KAFKA_METADATA.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.ENABLE_METRICS.toString(),
                        Type.BOOLEAN,
                        "true",
                        Importance.LOW,
                        "True, if the metrics endpoint has to be enabled, false otherwise",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.ENABLE_METRICS.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.METRICS_ENDPOINT_PORT.toString(),
                        Type.INT,
                        8084,
                        Importance.LOW,
                        "Metrics endpoint Port",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.METRICS_ENDPOINT_PORT.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.STORE_RAW_DATA.toString(),
                        Type.BOOLEAN,
                        "false",
                        Importance.LOW,
                        "True, if the raw data has to be stored in JSON form, false otherwise",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.STORE_RAW_DATA.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.STORE_RAW_DATA_COLUMN.toString(),
                        Type.STRING,
                        "",
                        Importance.LOW,
                        "Column name to store the raw data(JSON form), only applicable if STORE_RAW_DATA is set to True",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.STORE_RAW_DATA_COLUMN.toString())
                .define(
                    ClickHouseSinkConnectorConfigVariables.REPLACING_MERGE_TREE_DELETE_COLUMN.toString(),
                    Type.STRING,
                    "sign",
                    Importance.LOW,
                    "Column thats used to store the sign value when the engine is ReplacingMergeTree, when a " +
                            "delete CDC record is received, this column is set to -1, 1 otherwise",
                    CONFIG_GROUP_CONNECTOR_CONFIG,
                    1,
                    ConfigDef.Width.NONE,
                    ClickHouseSinkConnectorConfigVariables.REPLACING_MERGE_TREE_DELETE_COLUMN.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.ENABLE_KAFKA_OFFSET.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.HIGH,
                        "If enabled, topic offsets are stored in CH, if false topic offsets are managed in kafka topics",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.ENABLE_KAFKA_OFFSET.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.AUTO_CREATE_TABLES.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.HIGH,
                        "If enabled, tables are created in ClickHouse",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.AUTO_CREATE_TABLES.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.AUTO_CREATE_TABLES_REPLICATED.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.HIGH,
                        "If enabled, ReplicatedReplacingMergeTree tables are created in ClickHouse",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.AUTO_CREATE_TABLES_REPLICATED.toString())

                .define(
                        ClickHouseSinkConnectorConfigVariables.ENABLE_SCHEMA_EVOLUTION.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.HIGH,
                        "If enabled, schema changes will be applied in ClickHouse",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.ENABLE_SCHEMA_EVOLUTION.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.SNOWFLAKE_ID.toString(),
                        Type.BOOLEAN,
                        true,
                        Importance.HIGH,
                        "If enabled, snowflake id will be used for version columns",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.SNOWFLAKE_ID.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.BINLOG_TRANSACTION_COMPRESSION_CHECK.toString(),
                        Type.STRING,
                        DEFAULT_BINLOG_TRANSACTION_COMPRESSION_CHECK,
                        ConfigDef.ValidString.in("auto", "require", "skip"),
                        Importance.MEDIUM,
                        "Start-up check of the MySQL source's binlog_transaction_compression (MySQL 8.0.20+; "
                                + "each transaction is then one zstd-compressed Transaction_payload event) and of "
                                + "the connector's own Transaction_payload decoder. auto (default): read the "
                                + "variable, self-test the decoder, refuse to start only when the source is ON "
                                + "and the decoder does not work; require: refuse unless the source is ON and "
                                + "the decoder works; skip: no query, no self-test. Ignored for non-MySQL sources.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.BINLOG_TRANSACTION_COMPRESSION_CHECK.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.KAFKA_OFFSET_METADATA_TABLE.toString(),
                        Type.STRING,
                        "topic_offset_metadata",
                        Importance.HIGH,
                        "Table name where the kafka offsets are stored",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.KAFKA_OFFSET_METADATA_TABLE.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.BUFFER_FLUSH_TIME.toString(),
                        Type.LONG,
                        30,
                        Importance.LOW,
                        "The time in seconds to flush cached data",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.BUFFER_FLUSH_TIME.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.BUFFER_FLUSH_TIMEOUT.toString(),
                        Type.LONG,
                        1000,
                        Importance.LOW,
                        "Timeout period for flushing records to ClickHouse",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.BUFFER_FLUSH_TIMEOUT.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.BUFFER_MAX_RECORDS.toString(),
                        Type.LONG,
                        100000,
                        Importance.LOW,
                        "Maximum records in the buffer before its flushed",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.BUFFER_MAX_RECORDS.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.THREAD_POOL_SIZE.toString(),
                        Type.INT,
                        10,
                        Importance.HIGH,
                        "Number of threads in the Sink Task Thread pool",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.THREAD_POOL_SIZE.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.ROUTING_BY_PRIMARY_KEY.toString(),
                        Type.BOOLEAN,
                        DEFAULT_ROUTING_BY_PRIMARY_KEY,
                        Importance.HIGH,
                        "If enabled (default), records route to writer threads by table + primary-key "
                                + "identity so a hot table's rows spread across workers; the same row "
                                + "always stays on one worker in binlog order (spec 03.07). "
                                + "Set false to restore table-level routing.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.ROUTING_BY_PRIMARY_KEY.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.IGNORE_DELETE.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.HIGH,
                        "If true, Deletes are ignored are not persisted to ClickHouse.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.IGNORE_DELETE.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.DISABLE_DROP_TRUNCATE.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.HIGH,
                        // DESTRUCTIVE: config description text only -- names the replicated
                        // DROP/TRUNCATE this switch suppresses; nothing is executed here.
                        "If true, replicated DROP/TRUNCATE statements and CDC TRUNCATE events are skipped and logged at ERROR.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.DISABLE_DROP_TRUNCATE.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.PERSIST_RAW_BYTES.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.HIGH,
                        "If true, the bytes value is not converted to a String value, its written as raw Bytes",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.PERSIST_RAW_BYTES.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.CLAMP_OUT_OF_RANGE.toString(),
                        Type.BOOLEAN,
                        true,
                        Importance.HIGH,
                        "If true (default), a value stored as something other than the source held "
                                + "(a DATE/DATETIME/TIMESTAMP or decimal value outside the ClickHouse column "
                                + "range, a DATETIME in a DST gap or overlap, a Bool value other than 0 or 1, "
                                + "an integer that wraps into a narrower column) is stored as described, "
                                + "counted in clickhouse_sink_lossy_conversions_total{kind}, and logged at "
                                + "WARN once per column with a summary at most every 5 minutes. If false, "
                                + "such a value fails the batch with an error naming the column and the "
                                + "value; that failure is terminal for the batch.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.CLAMP_OUT_OF_RANGE.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATETIME_TIMEZONE.toString(),
                        Type.STRING,
                        // No default: Kafka validates a default at define() time, and both zone keys are mandatory
                        // (spec 07.03 section 3.1.2). The constructor refuses an unset key with a suggested value.
                        ConfigDef.NO_DEFAULT_VALUE,
                        new TimeZoneValidator(TimeZoneResolver.Kind.CLICKHOUSE),
                        Importance.HIGH,
                        "Mandatory IANA region id for DateTime columns in ClickHouse (for example UTC or America/Chicago)",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATETIME_TIMEZONE.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.SOURCE_DATETIME_TIMEZONE.toString(),
                        Type.STRING,
                        ConfigDef.NO_DEFAULT_VALUE,
                        new TimeZoneValidator(TimeZoneResolver.Kind.SOURCE),
                        Importance.HIGH,
                        "Mandatory timezone of the source (MySQL/Postgres) DATETIME values: an IANA region id or [+-]HH:MM",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.SOURCE_DATETIME_TIMEZONE.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.SKIP_REPLICA_START.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.HIGH,
                        "If set to true, replication is not started, the user is expected to start replication with the sink-connector-client program",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.SKIP_REPLICA_START.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.RESTART_EVENT_LOOP.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.HIGH,
                        "If set to true, the event loop will be restarted after this timeout",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        5,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.RESTART_EVENT_LOOP.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.RESTART_EVENT_LOOP_TIMEOUT_PERIOD.toString(),
                        Type.LONG,
                        3000,
                        Importance.HIGH,
                        "Defines the time period for timeout, if the time from the last packet received from the source DB is longer than this timeout, the event loop is restarted",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        5,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.RESTART_EVENT_LOOP_TIMEOUT_PERIOD.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.JDBC_PARAMETERS.toString(),
                        Type.STRING,
                        "",
                        Importance.HIGH,
                        "JDBC connection parameters, the parameters should be in this format socket_timeout=10000,connection_timeout=100, delimited by comma",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.JDBC_PARAMETERS.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.JDBC_SETTINGS.toString(),
                        Type.STRING,
                        "",
                        Importance.HIGH,
                        "JDBC clickhouse settings, the settings should be in this format input_format_null_as_default=1,input_format_orc_allow_missing_columns=1, delimited by comma",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.JDBC_SETTINGS.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.JDBC_V1_DRIVER.toString(),
                        Type.BOOLEAN,
                        false,
                        new JdbcV1DriverValidator(),
                        Importance.HIGH,
                        "Must be false (default). The legacy ClickHouse JDBC V1 driver cannot bind "
                                + "the datetime values the connector writes, so true is refused at "
                                + "start with a ConfigException (spec 03.08). The V2 driver is used.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.JDBC_V1_DRIVER.toString())
                // Define the max queue size.
                .define(
                        ClickHouseSinkConnectorConfigVariables.MAX_QUEUE_SIZE.toString(),
                        Type.INT,
                        DEFAULT_MAX_QUEUE_SIZE,
                        ConfigDef.Range.atLeast(1),
                        Importance.HIGH,
                        "The maximum size of the queue",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.MAX_QUEUE_SIZE.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.HANDOFF_MAX_OUTSTANDING_RECORDS.toString(),
                        Type.LONG,
                        DEFAULT_HANDOFF_MAX_OUTSTANDING_RECORDS,
                        ConfigDef.Range.atLeast(0),
                        Importance.HIGH,
                        "Hard cap on the rows handed to the writers and not yet acknowledged "
                                + "(queued, in flight, or written but parked behind an older batch). "
                                + "At or above it the Debezium thread pauses before the next handoff "
                                + "until the writers acknowledge the head of the FIFO, so the heap the "
                                + "reader's lead can occupy is bounded (the per-queue capacity, "
                                + "sink.connector.max.queue.size, is counted in batches of any size "
                                + "and bounds nothing in bytes). Size it so this many rows of the "
                                + "widest replicated tables fit the heap with room for the writers: "
                                + "0 disables the cap.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.HANDOFF_MAX_OUTSTANDING_RECORDS.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.HANDOFF_MAX_OUTSTANDING_BYTES.toString(),
                        Type.LONG,
                        DEFAULT_HANDOFF_MAX_OUTSTANDING_BYTES,
                        ConfigDef.Range.atLeast(0),
                        Importance.HIGH,
                        "Hard cap on the ESTIMATED BYTES of rows handed to the writers and not yet "
                                + "acknowledged, applied together with the row cap: the reader pauses "
                                + "when either is met. The estimate is the Debezium envelope walked "
                                + "field by field and scaled for retained-heap overhead, sampled once "
                                + "per table per batch. Default: one quarter of the maximum heap "
                                + "(-Xmx); 0 disables the byte cap.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.HANDOFF_MAX_OUTSTANDING_BYTES.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.BUFFER_MAX_BYTES.toString(),
                        Type.LONG,
                        DEFAULT_BUFFER_MAX_BYTES,
                        ConfigDef.Range.atLeast(0),
                        Importance.MEDIUM,
                        "The most estimated bytes one JDBC INSERT chunk may hold, applied together "
                                + "with buffer.max.records: a chunk closes when either is reached. The "
                                + "driver renders a chunk as SQL text in memory before sending it, once "
                                + "per worker thread, so this bounds that text on wide-row tables. "
                                + "Default 256 MiB; 0 disables the byte limit.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.BUFFER_MAX_BYTES.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.INSERT_SPILL_THRESHOLD_BYTES.toString(),
                        Type.LONG,
                        DEFAULT_INSERT_SPILL_THRESHOLD_BYTES,
                        Importance.MEDIUM,
                        "A JDBC INSERT chunk whose rendered size bound (strings at their length, "
                                + "binary values at twice theirs) reaches this many bytes is written to a "
                                + "spill file under insert.spill.directory and sent from disk, instead of "
                                + "being rendered as SQL text in memory by the driver; a value of 64 KiB or "
                                + "more is then streamed from the row itself. Default 32 MiB; 0 spills every "
                                + "chunk; a negative value disables the spill path.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.INSERT_SPILL_THRESHOLD_BYTES.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.INSERT_SPILL_DIRECTORY.toString(),
                        Type.STRING,
                        "",
                        Importance.LOW,
                        "Directory of the spill files of the spill-to-disk INSERT path; the connector "
                                + "creates a <pid> subdirectory under it and removes the files of dead "
                                + "processes from its siblings. Needs free space for one rendered chunk per "
                                + "worker thread. Default: <java.io.tmpdir>/clickhouse-sink-connector-spill.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.INSERT_SPILL_DIRECTORY.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.COALESCE_MAX_WAIT_MS.toString(),
                        Type.LONG,
                        DEFAULT_COALESCE_MAX_WAIT_MS,
                        ConfigDef.Range.atLeast(0),
                        Importance.MEDIUM,
                        "How long (ms) a routing-mode worker may wait for more queued batches "
                                + "before writing a coalesced batch that is still under "
                                + "buffer.max.records / buffer.max.bytes. Every INSERT is one "
                                + "ClickHouse part per partition it touches, so a worker that writes "
                                + "each poll as it arrives creates parts of a few thousand rows at "
                                + "the source's poll rate; waiting up to this long lets a worker "
                                + "accumulate a full buffer.max.records batch and bounds the parts "
                                + "it creates to at most one write per wait per partition, at the "
                                + "cost of that much latency on a trickle. 0 (default) writes at once.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.COALESCE_MAX_WAIT_MS.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.HANDOFF_WAIT_TIMEOUT_MS.toString(),
                        Type.LONG,
                        DEFAULT_HANDOFF_WAIT_TIMEOUT_MS,
                        ConfigDef.Range.atLeast(1),
                        Importance.LOW,
                        "Longest the Debezium thread waits at the handoff hard cap, in "
                                + "milliseconds, before the engine stops with an error. Writers that "
                                + "have not acknowledged the head of the FIFO in this long are "
                                + "stalled, not slow; stopping loudly beats holding the source "
                                + "connection open on a reader that cannot make progress.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.HANDOFF_WAIT_TIMEOUT_MS.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.BATCH_RETRY_BACKOFF_INITIAL_MS.toString(),
                        Type.LONG,
                        DEFAULT_BATCH_RETRY_BACKOFF_INITIAL_MS,
                        ConfigDef.Range.atLeast(1),
                        Importance.LOW,
                        "Delay in milliseconds before the first retry of a batch that failed to "
                                + "write to ClickHouse for a retriable reason (e.g. TOO_MANY_PARTS); "
                                + "doubles on every consecutive failure of the same batch",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.BATCH_RETRY_BACKOFF_INITIAL_MS.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.BATCH_RETRY_BACKOFF_MAX_MS.toString(),
                        Type.LONG,
                        DEFAULT_BATCH_RETRY_BACKOFF_MAX_MS,
                        ConfigDef.Range.atLeast(1),
                        Importance.LOW,
                        "Upper bound in milliseconds for the retry delay of a failing batch",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.BATCH_RETRY_BACKOFF_MAX_MS.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.SINGLE_THREADED.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.HIGH,
                        "Single threaded mode",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.SINGLE_THREADED.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.REPLICA_STATUS_VIEW.toString(),
                        Type.STRING,
                        "CREATE OR REPLACE VIEW %s.show_replica_status " +
                                "(`seconds_behind_source` Int32, `duration_behind_source` String, `utc_time` DateTime('UTC'), " +
                                "`local_time` DateTime, `id` String, `offset_key` String, `offset_val` String, " +
                                "`record_insert_ts` DateTime, `record_insert_seq` UInt64) AS SELECT * FROM " +
                                "(SELECT now() - fromUnixTimestamp(" +
                                "if(JSONHas(offset_val, 'ts_sec'), JSONExtractUInt(offset_val, 'ts_sec'), " +
                                "intDiv(JSONExtractUInt(offset_val, 'ts_usec'), 1000000))) AS seconds_behind_source, " +
                                "formatReadableTimeDelta(seconds_behind_source) AS duration_behind_source, " +
                                "toDateTime(fromUnixTimestamp(" +
                                "if(JSONHas(offset_val, 'ts_sec'), JSONExtractUInt(offset_val, 'ts_sec'), " +
                                "intDiv(JSONExtractUInt(offset_val, 'ts_usec'), 1000000))), 'UTC') AS utc_time, " +
                                "fromUnixTimestamp(" +
                                "if(JSONHas(offset_val, 'ts_sec'), JSONExtractUInt(offset_val, 'ts_sec'), " +
                                "intDiv(JSONExtractUInt(offset_val, 'ts_usec'), 1000000))) AS local_time, * FROM " +
                                "%s FINAL) AS U ORDER BY offset_key ASC",
                        Importance.HIGH,
                        "SQL query to get replica status, lag etc.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.REPLICA_STATUS_VIEW.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_MAX_SIZE.toString(),
                        Type.INT,
                        500,
                        Importance.HIGH,
                        "The maximum size of the connection pool",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_MAX_SIZE.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_TIMEOUT.toString(),
                        Type.LONG,
                        50000,
                        Importance.HIGH,
                        "The timeout for the connection pool",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_TIMEOUT.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_MIN_IDLE.toString(),
                        Type.INT,
                        10,
                        Importance.HIGH,
                        "The minimum number of idle connections in the connection pool",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_MIN_IDLE.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_MAX_LIFETIME.toString(),
                        Type.LONG,
                        300000,
                        Importance.HIGH,
                        "The maximum lifetime of the connection pool",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_MAX_LIFETIME.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_DISABLE.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.HIGH,
                        "If set to true, the connection pool is disabled",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        6,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_DISABLE.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.OFFSET_STORAGE_TABLE_NAME.toString(),
                        Type.STRING,
                        "altinity_sink_connector",
                        Importance.HIGH,
                        "The name of the offset storage table",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        7,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.OFFSET_STORAGE_TABLE_NAME.toString())
                .define(
                        ClickHouseSinkConnectorConfigVariables.NON_DEFAULT_VALUE.toString(),
                        Type.BOOLEAN,
                        true,
                        Importance.LOW,
                        "DEPRECATED, no effect: the connector always binds the source value, "
                                + "including NULL, and never substitutes the column DEFAULT "
                                + "(Spec 07.07). Kept so existing configurations still validate.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        7,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.NON_DEFAULT_VALUE.toString())
                        // Define errors.max.retries
                .define(
                        ClickHouseSinkConnectorConfigVariables.ERRORS_MAX_RETRIES.toString(),
                        Type.INT,
                        DEFAULT_ERRORS_MAX_RETRIES,
                        Importance.HIGH,
                        "The maximum number of retries for ClickHouse operations (database creation, DDL, metadata queries, etc.)",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        15,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.ERRORS_MAX_RETRIES.toString())
                .define(
                        ERROR_TABLE_NAME.toString(),
                        Type.STRING,
                        DEFAULT_ERROR_TABLE,
                        Importance.LOW,
                        "Default table name for storing error records",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        ORDER_0,
                        ConfigDef.Width.NONE,
                        ERROR_TABLE_NAME.toString()
                )
                // Add ERROR_LOGGING_ENABLE boolean (false by default)
                .define(
                        ClickHouseSinkConnectorConfigVariables.ERROR_LOGGING_ENABLE.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.HIGH,
                        "If enabled, error logging is enabled",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        ORDER_0,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.ERROR_LOGGING_ENABLE.toString()
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_TABLE_NAME.toString(),
                        Type.STRING,
                        "history",
                        Importance.MEDIUM,
                        "Table name for replication history tables",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        ORDER_1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_TABLE_NAME.toString()
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.HIGH,
                        "If enabled, replication history is kept: every table is written as an SCD Type 2 history table in replication.history.database.name and every record is appended to the audit table replication.history.table.name",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        ORDER_1,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString()
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_DATABASE_NAME.toString(),
                        Type.STRING,
                        "binlog_history",
                        Importance.MEDIUM,
                        "Database name for replication history tables",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        ORDER_2,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_DATABASE_NAME.toString()
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_TTL.toString(),
                        Type.INT,
                        30,
                        Importance.MEDIUM,
                        "TTL for replication history tables",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        ORDER_3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_TTL.toString()
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_REPLICATION_LOG_ONLY.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.MEDIUM,
                        "If enabled together with replication.history.enable, only the replication-history audit table is written (every DML record and every captured DDL); regular tables are not written and DDL is not executed. Binlog position tracking continues.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        ORDER_3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_REPLICATION_LOG_ONLY.toString()
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables.DDL_SCHEMA_CHANGE_TIMEOUT_MS.toString(),
                        Type.LONG,
                        30000L,
                        Importance.LOW,
                        "Maximum time in milliseconds to wait for ALTER TABLE schema changes to become visible in system.columns before proceeding. Prevents race conditions where the batch insert thread reads stale column metadata after DDL execution.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        ORDER_3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.DDL_SCHEMA_CHANGE_TIMEOUT_MS.toString()
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables.DDL_SCHEMA_CHANGE_POLL_INTERVAL_MS.toString(),
                        Type.LONG,
                        100L,
                        Importance.LOW,
                        "Polling interval in milliseconds between checks of system.columns when waiting for ALTER TABLE schema changes to become visible.",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        ORDER_3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.DDL_SCHEMA_CHANGE_POLL_INTERVAL_MS.toString()
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables.DATABASE_HOSTNAME.toString(),
                        Type.STRING,
                        "",
                        Importance.MEDIUM,
                        "Hostname of the database",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        ORDER_3,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables.DATABASE_HOSTNAME.toString()
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables
                                .CLICKHOUSE_TABLE_SCHEMA_PREFIX.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.LOW,
                        "When true, ClickHouse table names include the PostgreSQL "
                                + "schema as a prefix: __<schema>__<table>",
                        CONFIG_GROUP_CONNECTOR_CONFIG,
                        ORDER_0,
                        ConfigDef.Width.NONE,
                        ClickHouseSinkConnectorConfigVariables
                                .CLICKHOUSE_TABLE_SCHEMA_PREFIX.toString()
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables
                                .CLICKHOUSE_DATABASE_SCHEMA_SUFFIX.toString(),
                        Type.BOOLEAN,
                        false,
                        Importance.LOW,
                        "When true, appends the resolved "
                                + "clickhouse.common.schema.template to the ClickHouse "
                                + "database name. Requires "
                                + "clickhouse.common.schema.template to be set."
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables
                                .CLICKHOUSE_COMMON_SCHEMA_TEMPLATE.toString(),
                        Type.STRING,
                        "",
                        Importance.LOW,
                        "Shared template with {{ schema }} placeholder. "
                                + "Used by clickhouse.table.schema.prefix (overrides "
                                + "the hardcoded __<schema>__ format) and "
                                + "clickhouse.database.schema.suffix. "
                                + "Example: '__{{ schema }}__' resolves to '__public__'. "
                                + "Empty string (default) means the hardcoded format is "
                                + "used for table prefix."
                )
                .define(
                        ClickHouseSinkConnectorConfigVariables
                                .CLICKHOUSE_COMMON_DATABASE_PREFIX.toString(),
                        Type.STRING,
                        "",
                        Importance.LOW,
                        "Static prefix prepended to the ClickHouse database "
                                + "name. Only alphanumeric characters and underscores "
                                + "are allowed. Used to differentiate when multiple "
                                + "sink-connectors write to the same ClickHouse "
                                + "instance. Example: 'litellm_dev_' turns database "
                                + "'app' into 'litellm_dev_app'. Empty string "
                                + "(default) disables this feature."
                );
    }
}
