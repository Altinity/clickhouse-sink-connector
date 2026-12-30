package com.altinity.clickhouse.sink.connector;

public enum ClickHouseSinkConnectorConfigVariables {

    IGNORE_DELETE("ignore_delete"),
    THREAD_POOL_SIZE("thread.pool.size"),
    ROUTING_BY_PRIMARY_KEY("routing.by.primary.key"),
    BUFFER_COUNT("buffer.count"),
    DEDUPLICATION_POLICY("deduplication.policy"),

    CLICKHOUSE_TOPICS_TABLES_MAP("clickhouse.topic2table.map"),
    CLICKHOUSE_DATABASE_OVERRIDE_MAP("clickhouse.database.override.map"),

    CLICKHOUSE_URL("clickhouse.server.url"),
    CLICKHOUSE_USER("clickhouse.server.user"),
    CLICKHOUSE_PASS("clickhouse.server.password"),
    CLICKHOUSE_PORT("clickhouse.server.port"),

    PROVIDER_CONFIG( "provider"),
    TASK_ID("task_id"),

    // Flag thats configurable by the user to store kafka metadata information
    // in clickhouse tables.
    STORE_KAFKA_METADATA( "store.kafka.metadata"),

    // Flag to store the raw data as JSON string in clickhouse.
    STORE_RAW_DATA("store.raw.data"),

    ENABLE_KAFKA_OFFSET("enable.kafka.offset"),
    KAFKA_OFFSET_METADATA_TABLE("kafka.offset.metadata.table"),

    // Column to store the raw data.
    STORE_RAW_DATA_COLUMN( "store.raw.data.column"),

    // Buffer flush time in milliseconds.
    BUFFER_FLUSH_TIME( "buffer.flush.time.ms"),

    // Maximum size of buffer before its flushed.
    BUFFER_MAX_RECORDS("buffer.max.records"),

    // Flush timeout(in milliseconds) if max records is not reached.
    BUFFER_FLUSH_TIMEOUT( "buffer.flush.timeout.ms"),

    // Flag to enable prometheus metrics and to start a prometheus scrape server endpoint.
    ENABLE_METRICS("metrics.enable"),

    // Defines the port in which the metrics endpoint will be started
    // for prometheus to scrape metrics.
    METRICS_ENDPOINT_PORT("metrics.port"),

    REPLACING_MERGE_TREE_DELETE_COLUMN("replacingmergetree.delete.column"),

    //Config variable for auto creating tables if they dont exist.
    AUTO_CREATE_TABLES("auto.create.tables"),

    // Config variable for auto creating ReplicatedReplacingMergeTree
    AUTO_CREATE_TABLES_REPLICATED("auto.create.tables.replicated"),

    // Config variable when set to true, columns will be added.
    ENABLE_SCHEMA_EVOLUTION("schema.evolution"),

    SNOWFLAKE_ID("snowflake.id"),

    PERSIST_RAW_BYTES("persist.raw.bytes"),

    SOURCE_DATETIME_TIMEZONE("database.connectionTimeZone"),
    CLICKHOUSE_DATETIME_TIMEZONE("clickhouse.datetime.timezone"),

    // When false (default) a DATE/DATETIME/TIMESTAMP/decimal value outside the
    // ClickHouse type's range fails the batch; when true it is saturated to
    // the bound with a WARN naming the column (spec 07.03 section 3.3).
    CLAMP_OUT_OF_RANGE("clamp.out.of.range"),

    SKIP_REPLICA_START("skip_replica_start"),

    RESTART_EVENT_LOOP("restart.event.loop"),

    RESTART_EVENT_LOOP_TIMEOUT_PERIOD("restart.event.loop.timeout.period.secs"),
    JDBC_PARAMETERS("clickhouse.jdbc.params"),
    JDBC_SETTINGS("clickhouse.jdbc.settings"),
    JDBC_V1_DRIVER("clickhouse.jdbc.v1"),
    REPLICA_STATUS_VIEW("replica.status.view"),
    MAX_QUEUE_SIZE("sink.connector.max.queue.size"),

    // Hard cap on the reader's lead over the writers, in rows handed off and
    // not yet acknowledged, and the longest the reader may wait at it before
    // the engine stops loudly (spec 01.05 section 3.4).
    HANDOFF_MAX_OUTSTANDING_RECORDS("sink.connector.handoff.max.outstanding.records"),
    HANDOFF_WAIT_TIMEOUT_MS("sink.connector.handoff.wait.timeout.ms"),
    // The same cap in estimated BYTES (spec 01.05 section 3.4 item 7): a row
    // count means something different for every table width, the heap does not.
    HANDOFF_MAX_OUTSTANDING_BYTES("sink.connector.handoff.max.outstanding.bytes"),
    // The most estimated bytes one JDBC INSERT chunk may hold (spec 03.06
    // section 3.1); the driver renders a chunk as SQL text in memory twice.
    BUFFER_MAX_BYTES("buffer.max.bytes"),
    // A chunk whose rendered size bound reaches this many bytes is written through
    // the spill-to-disk INSERT path instead of being rendered in memory by the
    // driver (spec 03.06 section 3.4). 0 = every chunk, negative = never.
    INSERT_SPILL_THRESHOLD_BYTES("insert.spill.threshold.bytes"),
    // Directory of the spill files (spec 03.06 section 3.4); a per-process
    // subdirectory <pid> is created under it.
    INSERT_SPILL_DIRECTORY("insert.spill.directory"),
    // How long a routing-mode worker may wait for more queued batches before it
    // writes a coalesced batch that is still under buffer.max.records /
    // buffer.max.bytes (spec 03.03 section 3.1.1 step 6). 0 = write at once.
    COALESCE_MAX_WAIT_MS("coalesce.max.wait.ms"),

    // Pacing of retries for a batch that failed to write to ClickHouse for a
    // retriable reason: initial delay, doubling per consecutive failure of the
    // same batch, capped at the max (spec 10.02).
    BATCH_RETRY_BACKOFF_INITIAL_MS("batch.retry.backoff.initial.ms"),
    BATCH_RETRY_BACKOFF_MAX_MS("batch.retry.backoff.max.ms"),

    SINGLE_THREADED("single.threaded"),

    CONNECTION_POOL_MAX_SIZE("connection.pool.max.size"),
    CONNECTION_POOL_TIMEOUT("connection.pool.timeout"),
    CONNECTION_POOL_MIN_IDLE("connection.pool.min.idle"),
    CONNECTION_POOL_MAX_LIFETIME("connection.pool.max.lifetime"),

    CONNECTION_POOL_DISABLE("connection.pool.disable"),

    OFFSET_STORAGE_TABLE_NAME("offset.storage.jdbc.table.name"),

    ERRORS_MAX_RETRIES("errors.max.retries"),

    CONNECTOR_CLASS("connector.class"),

    NON_DEFAULT_VALUE("non.default.value"),

    ERROR_TABLE_NAME("default.error.table"),

    ERROR_LOGGING_ENABLE("error.logging.enable"),

    REPLICATION_HISTORY_ENABLE("replication.history.enable"),

    REPLICATION_HISTORY_TABLE_NAME("replication.history.table.name"),

    REPLICATION_HISTORY_DATABASE_NAME("replication.history.database.name"),

    REPLICATION_HISTORY_TTL("replication.history.ttl"),

    REPLICATION_HISTORY_REPLICATION_LOG_ONLY("replication.history.replication_log_only"),

    DDL_SCHEMA_CHANGE_TIMEOUT_MS("ddl.schema.change.timeout.ms"),

    DDL_SCHEMA_CHANGE_POLL_INTERVAL_MS("ddl.schema.change.poll.interval.ms"),

    DATABASE_HOSTNAME("database.hostname"),

    // Start-up check of the MySQL source's binlog_transaction_compression and of
    // the Transaction_payload zstd decoder: auto (default), require or skip (spec 01.08).
    BINLOG_TRANSACTION_COMPRESSION_CHECK("binlog.transaction.compression.check"),
    /**
     * Prefix for direct column type override properties.
     * Format: column_type_override.direct.<schema>.<table>.<column>=<CHType>
     */
    COLUMN_TYPE_OVERRIDE_DIRECT_PREFIX("column_type_override.direct."),

    /**
     * Prefix for alias column type override properties.
     * Format: column_type_override.alias.<schema>.<table>.<column>=<CHType>|<expression>
     */
    COLUMN_TYPE_OVERRIDE_ALIAS_PREFIX("column_type_override.alias."),

    /**
     * When true, ClickHouse table names include the PostgreSQL schema as a
     * prefix: __<schema>__<table>.  Default: false.
     */
    CLICKHOUSE_TABLE_SCHEMA_PREFIX("clickhouse.table.schema.prefix"),

    /**
     * When true, appends the resolved {@code clickhouse.common.schema.template}
     * to the ClickHouse database name.  Default: false.
     */
    CLICKHOUSE_DATABASE_SCHEMA_SUFFIX("clickhouse.database.schema.suffix"),

    /**
     * Shared template string with a {@code {{ schema }}} placeholder.
     * Used by both {@code clickhouse.table.schema.prefix} and
     * {@code clickhouse.database.schema.suffix} when they are enabled.
     * Example: {@code "__{{ schema }}__"} resolves to {@code "__public__"}.
     * When non-empty, overrides the hardcoded {@code __<schema>__} format
     * used by {@code clickhouse.table.schema.prefix}.
     * Empty string (default) means the hardcoded format is used for table
     * prefix and no suffix is applied to the database name.
     */
    CLICKHOUSE_COMMON_SCHEMA_TEMPLATE("clickhouse.common.schema.template"),

    /**
     * Static string prefix prepended to the ClickHouse database name.
     * Only alphanumeric characters and underscores are allowed.
     * Used to differentiate when multiple sink-connectors write to the
     * same ClickHouse instance.  Empty string (default) disables this feature.
     */
    CLICKHOUSE_COMMON_DATABASE_PREFIX("clickhouse.common.database.prefix"),

    // When true, replicated DROP/TRUNCATE statements and CDC TRUNCATE events are
    // skipped and logged at ERROR (ClickHouse keeps rows MySQL truncated until resynced).
    DISABLE_DROP_TRUNCATE("disable.drop.truncate");



    private String label;

    ClickHouseSinkConnectorConfigVariables(String s) {
        this.label = s;
    }

    @Override
    public String toString() {
        return this.label;
    }
}
