package com.altinity.clickhouse.sink.connector.model;

import com.altinity.clickhouse.sink.connector.common.SnowFlakeId;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.debezium.engine.ChangeEvent;
import io.debezium.engine.DebeziumEngine;
import org.apache.kafka.connect.source.SourceRecord;
import lombok.Getter;
import lombok.Setter;
import org.apache.kafka.connect.data.Field;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.Struct;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.*;

import static com.altinity.clickhouse.sink.connector.model.SinkRecordColumns.*;

/**
 * Class that wraps the Kafka Connect {@link Struct} with extra Kafka-related
 * metadata. (Mostly from SinkRecord.)
 * <p>
 * This class holds various fields that capture both before and after states
 * of a database record, along with metadata such as offsets, timestamps,
 * thread, and GTID information.
 * </p>
 */
public class ClickHouseStruct {

    /**
     * Logger for this class.
     */
    private static final Logger log = LogManager.getLogger(
            ClickHouseStruct.class);

    /**
     * Default value for positions set to zero.
     */
    private static final long DEFAULT_POS_VALUE = 0L;

    /**
     * Default sentinel value for uninitialized fields set to -1.
     */
    private static final long UNINITIALIZED_VALUE = -1L;

    /**
     * Minimum number of colon-separated segments of a MySQL GTID: {@code uuid:n}
     * (classic) or {@code uuid:tag:n} (tagged, MySQL 8.3+). The transaction
     * number is always the LAST segment (spec 02.01 section 3.1).
     */
    private static final int MIN_GTID_SEGMENTS = 2;

    /** Set once the first malformed {@code source.gtid} has been logged. */
    private static final java.util.concurrent.atomic.AtomicBoolean MALFORMED_GTID_WARNED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * Shared ObjectMapper for JSON serialization. Thread-safe for read/serialization operations.
     */
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    /**
     * Offset in Kafka. Matches the SinkRecord offset.
     */
    @Getter
    @Setter
    private long kafkaOffset;

    /**
     * Topic name for the record.
     */
    @Getter
    @Setter
    private String topic;

    /**
     * Partition number within the topic.
     */
    @Getter
    @Setter
    private Integer kafkaPartition;

    /**
     * Timestamp of the record, usually from the SinkRecord.
     */
    @Getter
    @Setter
    private Long timestamp;

    /**
     * Key for the record, usually from SinkRecord key.
     */
    @Getter
    @Setter
    private String key;

    /**
     * A list of primary key field names extracted from the key {@link Struct}.
     */
    @Getter
    @Setter
    private ArrayList<String> primaryKey;

    /**
     * Timestamp (in ms) when the change occurred in the database.
     */
    @Getter
    @Setter
    private long ts_ms;

    /**
     * Timestamp (in ms) when Debezium processed the record.
     */
    @Getter
    @Setter
    private long debezium_ts_ms;

    /**
     * Whether the record is part of a snapshot or not.
     */
    @Getter
    @Setter
    private boolean snapshot;

    /**
     * Server ID of the database server that produced this record.
     */
    @Getter
    @Setter
    private Long serverId;

    /**
     * Binlog file name (for MySQL) or WAL file (for other databases).
     */
    @Getter
    @Setter
    private String file = "";

    /**
     * Binlog position in the file.
     */
    @Getter
    @Setter
    private Long pos = DEFAULT_POS_VALUE;

    /**
     * Row number within the binlog file event.
     */
    @Getter
    @Setter
    private int row;

    /**
     * Database server thread identifier.
     */
    @Getter
    @Setter
    private int thread;

    /**
     * Global Transaction ID value, if available.
     */
    @Getter
    @Setter
    private long gtid = UNINITIALIZED_VALUE;

    /**
     * Name of the database the record belongs to.
     */
    @Getter
    @Setter
    private String database;

    /**
     * Name of the source table the record belongs to.
     */
    @Getter
    @Setter
    private String table;

    /**
     * Sequence number for the record, if applicable.
     */
    @Getter
    @Setter
    private long sequenceNumber = UNINITIALIZED_VALUE;

    /**
     * Handoff sequence of the unit this record was handed off in, stamped by
     * {@code DebeziumOffsetManagement.registerHandoff} on the producer thread;
     * {@code UNINITIALIZED_VALUE} for a record that was never handed off (the
     * Kafka Connect sink path). Lets a worker that reports a written batch
     * after an in-process engine restart tell a RETIRED unit -- handed off by
     * an engine that has since stopped, whose offset store is closed -- from a
     * producer bug (spec 09.01 section 3.8 item 5).
     */
    @Getter
    @Setter
    private long handoffSequence = UNINITIALIZED_VALUE;

    /**
     * Log Sequence Number (LSN) offset for some databases, if applicable.
     */
    @Getter
    @Setter
    private long lsn = UNINITIALIZED_VALUE;

    /**
     * Timestamp in seconds from sourceOffset (ts_sec).
     *
     * <p>Only the Debezium-engine constructor populates it (from
     * {@code source.ts_sec}); the Kafka Connect path builds structs with the
     * 9-argument constructor and fills {@code ts_ms} instead. Read it through
     * {@link #effectiveEventTimestampSeconds()} rather than directly.</p>
     */
    @Getter
    @Setter
    private long tsSec = UNINITIALIZED_VALUE;

    /**
     * The event's source time in epoch seconds, from whichever timestamp the
     * record actually carries.
     *
     * <p>{@link #tsSec} is populated only by the Debezium engine, from
     * {@code source.ts_sec}. On the Kafka Connect path it stays at the
     * {@link #UNINITIALIZED_VALUE} sentinel while {@link #ts_ms} IS populated
     * ({@link #setAdditionalMetaData} reads it from the source struct), so
     * reading {@code getTsSec()} there and clamping the negative sentinel to
     * zero wrote every SCD2 validity boundary as epoch 0 -- 1970-01-01 -- with
     * no error: zero-length history intervals, one 1970 partition, and a TTL
     * that expired closed versions immediately (spec 12.03 section 3.6).</p>
     *
     * <p>Falls back in the order the lightweight engine already uses
     * ({@code DebeziumChangeEventCapture.tsSec}): {@code ts_sec}, then the
     * source commit time {@code ts_ms}, then the envelope time
     * {@code debezium_ts_ms}. Returns 0, the {@code DateTime} floor, only when
     * the record carries no time at all.</p>
     *
     * @return the event's source time in epoch seconds, or 0 when the record
     *         carries none
     */
    public long effectiveEventTimestampSeconds() {
        if (this.tsSec > 0) {
            return this.tsSec;
        }
        if (this.ts_ms > 0) {
            return this.ts_ms / 1000L;
        }
        if (this.debezium_ts_ms > 0) {
            return this.debezium_ts_ms / 1000L;
        }
        return 0L;
    }

    /**
     * Version number for ReplacingMergeTree engines.
     * This is calculated based on gtid, sequenceNumber, or lsn.
     */
    @Getter
    @Setter
    private long version = UNINITIALIZED_VALUE;

    /**
     * Timestamp (ms) that feeds the timestamp field of a GTID (snowflake) version:
     * the commit-order-floored {@code effectiveTs} of the lightweight version
     * sequence, set by the dispatch loop next to {@link #sequenceNumber} (spec
     * 02.01 section 3.1). {@code 0} when unset -- the Kafka Connect path never sets
     * it -- in which case {@link #calculateVersion} uses {@link #ts_ms} as before.
     */
    @Getter
    @Setter
    private long versionTs = 0L;

    // Inheritance doesn't work because of different package
    // error, composition.

    /**
     * Struct representing the state of the record before the change.
     */
    @Getter
    @Setter
    Struct beforeStruct;

    /**
     * Struct representing the state of the record after the change.
     */
    @Getter
    @Setter
    Struct afterStruct;

    /**
     * List of {@link Field} objects in the {@code beforeStruct} that
     * were modified.
     */
    @Getter
    @Setter
    List<Field> beforeModifiedFields;

    /**
     * List of {@link Field} objects in the {@code afterStruct} that
     * were modified.
     */
    @Getter
    @Setter
    List<Field> afterModifiedFields;

    /**
     * Represents the CDC operation (CREATE, UPDATE, DELETE, etc.).
     */
    @Getter
    @Setter
    ClickHouseConverter.CDC_OPERATION cdcOperation;

    /**
     * The raw Debezium envelope operation ({@code op}: {@code "c"}, {@code "u"},
     * {@code "d"}, {@code "r"}, {@code "t"}), or {@code null} when the record
     * carries none (a hand-built record, a non-Debezium producer, a schema-less
     * envelope).
     *
     * <p>It is kept beside {@link #cdcOperation} because the two are not
     * interchangeable: {@code ClickHouseConverter} maps both {@code op = c} and
     * {@code op = r} to {@link ClickHouseConverter.CDC_OPERATION#CREATE} --
     * section selection, batch grouping and {@code CdcOperation} all depend on
     * that -- so the CDC operation alone cannot tell a snapshot READ from a
     * streamed insert. Only the replication-history {@code _operation} column
     * needs the distinction (Spec 12.03 sections 3.1 and 3.7: a snapshot row
     * stores {@code 'r'}), and it reads it from here.</p>
     */
    @Getter
    @Setter
    String sourceOperation;

    /**
     * Debezium record committer instance.
     */
    @Getter
    @Setter
    DebeziumEngine.RecordCommitter<ChangeEvent<SourceRecord, SourceRecord>>
            committer;

    /**
     * The underlying change event from Debezium.
     */
    @Getter
    @Setter
    ChangeEvent<SourceRecord, SourceRecord> sourceRecord;

    /**
     * Indicator if this is the last record in a batch.
     */
    @Getter
    @Setter
    boolean lastRecordInBatch;

    /**
     * Estimated retained heap of this row (spec 01.05 §3.4 item 7), stamped at
     * handoff by {@code RecordSizeEstimator.estimateGroup}; {@code 0} until
     * then. Read by the handoff byte cap and by the INSERT chunker.
     */
    @Getter
    @Setter
    long estimatedBytes;

    /**
     * Whether ClickHouse has already acknowledged this row: its chunk's
     * {@code executeBatch()}, its flush ahead of an inline replication-history
     * statement, its own inline history statement, or (for the one-record
     * TRUNCATE/bulk-close group) the truncation itself, returned without
     * throwing (spec 03.06 section 3.5). {@code false} until then.
     *
     * <p>Set in place on this same instance -- records are carried by
     * reference, never cloned, from the retained handoff/retry list through
     * every regrouping (spec 04.01) -- so a chunk-level or statement-level
     * failure that fails only part of a larger unit leaves the
     * already-acknowledged rows marked, and the in-process retry that
     * re-groups the SAME list (spec 09.01 section 3.2, spec 10.02) skips
     * them instead of sending them again. Never read or written across a
     * process/engine restart: redelivered rows are fresh instances and
     * start {@code false} (spec 09.01 section 3.8, spec 02.04).</p>
     */
    @Getter
    @Setter
    boolean appliedToClickHouse;

    /**
     * Constructs a ClickHouseStruct with commit info.
     *
     * @param kafkaOffset  Offset in Kafka.
     * @param topic        Topic name.
     * @param key          Struct representing the key.
     * @param kafkaPartition Partition number within the topic.
     * @param timestamp    Timestamp of the record.
     * @param beforeStruct Struct state before the change.
     * @param afterStruct  Struct state after the change.
     * @param metadata     Map with additional metadata fields.
     * @param operation    The CDC operation.
     * @param sourceRecord Debezium change event record.
     * @param committer    Debezium record committer.
     * @param lastRecordInBatch Boolean indicating if this is the last record
     *                          in the batch.
     */
    public ClickHouseStruct(
            long kafkaOffset,
            String topic,
            Struct key,
            Integer kafkaPartition,
            Long timestamp,
            Struct beforeStruct,
            Struct afterStruct,
            Map<String, Object> metadata,
            ClickHouseConverter.CDC_OPERATION operation,
            ChangeEvent<SourceRecord, SourceRecord> sourceRecord,
            DebeziumEngine.RecordCommitter<ChangeEvent<SourceRecord, SourceRecord>>
                    committer,
            boolean lastRecordInBatch
    ) {
        this(
                kafkaOffset,
                topic,
                key,
                kafkaPartition,
                timestamp,
                beforeStruct,
                afterStruct,
                metadata,
                operation
        );
        this.setCommitter(committer);
        this.setSourceRecord(sourceRecord);
        this.setLastRecordInBatch(lastRecordInBatch);
        parseSourceOffset(sourceRecord);
    }

    public ClickHouseStruct(){

    }

    /**
     * Constructs a ClickHouseStruct without commit info.
     *
     * @param kafkaOffset   Offset in Kafka.
     * @param topic         Topic name.
     * @param key           Struct representing the key.
     * @param kafkaPartition Partition number within the topic.
     * @param timestamp     Timestamp of the record.
     * @param beforeStruct  Struct state before the change.
     * @param afterStruct   Struct state after the change.
     * @param metadata      Map with additional metadata fields.
     * @param operation     The CDC operation.
     */
    public ClickHouseStruct(
            long kafkaOffset,
            String topic,
            Struct key,
            Integer kafkaPartition,
            Long timestamp,
            Struct beforeStruct,
            Struct afterStruct,
            Map<String, Object> metadata,
            ClickHouseConverter.CDC_OPERATION operation
    ) {
        this.kafkaOffset = kafkaOffset;
        this.topic = topic;
        this.kafkaPartition = kafkaPartition;
        this.timestamp = timestamp;
        if (key != null) {
            this.key = key.toString();
            Schema pkSchema = key.schema();
            if (pkSchema != null) {
                List<Field> fields = pkSchema.fields();
                if (fields != null && !fields.isEmpty()) {
                    this.primaryKey = new ArrayList<>();
                    for (Field f : fields) {
                        if (f.name() != null) {
                            this.primaryKey.add(f.name());
                        }
                    }
                }
            }
        }
        setBeforeStruct(beforeStruct);
        setAfterStruct(afterStruct);
        this.setAdditionalMetaData(metadata);
        this.cdcOperation = operation;

        // Read the raw Debezium op ("c", "u", "d", "r", "t") before anything
        // derives the CDC operation from it. cdcOperation maps BOTH "c" and
        // "r" to CREATE (section selection depends on that), so the snapshot
        // marker is lost here and is only recoverable from the envelope. A
        // non-String or empty value leaves it unset: the reader then falls
        // back to the CDC operation (Spec 12.03 sections 3.1, 3.7).
        if (metadata != null) {
            Object rawOperation = metadata.get(OPERATION);
            if (rawOperation instanceof String && !((String) rawOperation).isEmpty()) {
                this.sourceOperation = (String) rawOperation;
            }
        }
    }

    /**
     * Sets the {@code beforeStruct} and identifies the fields
     * that were modified (i.e. not null).
     *
     * @param s The struct representing the state before the change.
     */
    public void setBeforeStruct(Struct s) {
        this.beforeStruct = s;
        if (s != null) {
            List<Field> schemaFields = s.schema().fields();
            this.beforeModifiedFields = new ArrayList<>();
            for (Field f : schemaFields) {
                // Identify the list of columns that were modified.
                // Schema.fields() will give the list of columns in the schema.
                // getWithoutDefault: Struct.get() answers the Connect-schema
                // default (the MySQL column DEFAULT, via Debezium) for a null
                // field, which would classify a source NULL as "modified to
                // the default" (Spec 07.07 section 3.1).
                if (s.getWithoutDefault(f.name()) != null) {
                    this.beforeModifiedFields.add(f);
                }
            }
        }
    }

    /**
     * Sets the {@code afterStruct} and identifies the fields
     * that were modified (i.e. not null).
     *
     * @param s The struct representing the state after the change.
     */
    public void setAfterStruct(Struct s) {
        this.afterStruct = s;
        if (s != null) {
            List<Field> schemaFields = s.schema().fields();
            this.afterModifiedFields = new ArrayList<>();
            for (Field f : schemaFields) {
                // Identify the list of columns that were modified.
                // Schema.fields() will give the list of columns in the schema.
                // getWithoutDefault: see setBeforeStruct.
                if (s.getWithoutDefault(f.name()) != null) {
                    this.afterModifiedFields.add(f);
                }
            }
        }
    }

    /**
     * Function to get additional kafka metadata not stored in SinkRecord.
     *
     * @param convertedValue Map of metadata fields extracted from
     *                       the Debezium record.
     */
    public void setAdditionalMetaData(Map<String, Object> convertedValue) {
        if (convertedValue == null
                || false == convertedValue.containsKey(SOURCE)) {
            return;
        }
        Struct source = (Struct) convertedValue.get(SOURCE);
        List<Field> fields = source.schema().fields();
        HashSet<String> fieldNames = new HashSet<>();
        for (Field f : fields) {
            fieldNames.add(f.name());
        }
        try {
            if (fieldNames.contains(TS_MS)
                    && source.get(TS_MS) != null
                    && source.get(TS_MS) instanceof Long) {
                // indicates the time that the change was made in the database.
                this.setTs_ms((Long) source.get(TS_MS));
            }
            if (fieldNames.contains(TS_SEC)
                    && source.get(TS_SEC) instanceof Long) {
                // Some PostgreSQL / Oracle connectors publish source.ts_sec
                // alongside source.ts_ms. When it is there it is the exact
                // second the event was captured at, so it is preferred over the
                // ms/1000 fallback that effectiveEventTimestampSeconds()
                // otherwise uses.
                this.setTsSec((Long) source.get(TS_SEC));
            }
            if (convertedValue.get(TS_MS) instanceof Long) {
                this.setDebezium_ts_ms((Long) convertedValue.get(TS_MS));
            }
            if (fieldNames.contains(SNAPSHOT)
                    && source.get(SNAPSHOT) != null
                    && source.get(SNAPSHOT) instanceof String) {
                // Debezium emits the snapshot marker as an enum string, not a plain boolean:
                // "true", "first", "first_in_data_collection", "last",
                // "last_in_data_collection" and "incremental" all denote a snapshot record,
                // while "false" denotes streaming. Boolean.parseBoolean would incorrectly
                // classify "first"/"last"/etc. as streaming records.
                this.setSnapshot(!"false".equalsIgnoreCase((String) source.get(SNAPSHOT)));
            }
            if (fieldNames.contains(SERVER_ID)
                    && source.get(SERVER_ID) != null
                    && source.get(SERVER_ID) instanceof Long) {
                this.setServerId((Long) source.get(SERVER_ID));
            }
            if (fieldNames.contains(BINLOG_FILE)
                    && source.get(BINLOG_FILE) != null
                    && source.get(BINLOG_FILE) instanceof String) {
                this.setFile((String) source.get(BINLOG_FILE));
            }
            if (fieldNames.contains(BINLOG_POS)
                    && source.get(BINLOG_POS) != null
                    && source.get(BINLOG_POS) instanceof Long) {
                this.setPos((Long) source.get(BINLOG_POS));
            }
            if (fieldNames.contains(ROW)
                    && source.get(ROW) != null
                    && source.get(ROW) instanceof Integer) {
                this.setRow((Integer) source.get(ROW));
            }
            if (fieldNames.contains(SERVER_THREAD)
                    && source.get(SERVER_THREAD) != null
                    && source.get(SERVER_THREAD) instanceof Integer) {
                // Read the value that was type-checked: the thread id lives in the
                // source struct. Reading it from the envelope map (which has no
                // such key) unboxed null, threw, and the catch below then skipped
                // GTID, LSN and database parsing for the record.
                this.setThread((Integer) source.get(SERVER_THREAD));
            }
            if (fieldNames.contains(GTID)
                    && source.get(GTID) != null
                    && source.get(GTID) instanceof String) {
                // uuid:n (classic) or uuid:tag:n (MySQL 8.3+ tagged GTID): the
                // transaction number is the LAST segment. A malformed value leaves
                // gtid unset instead of aborting the remaining fields
                // (parseGtidTransaction, spec 02.01 section 3.1).
                long transaction = parseGtidTransaction((String) source.get(GTID));
                if (transaction >= 0) {
                    this.setGtid(transaction);
                }
            }
            if (fieldNames.contains(LSN)
                    && source.get(LSN) != null
                    && source.get(LSN) instanceof Long) {
                this.setLsn((Long) source.get(LSN));
            }
            if (fieldNames.contains(DATABASE)
                    && source.get(DATABASE) != null
                    && source.get(DATABASE) instanceof String) {
                this.setDatabase((String) source.get(DATABASE));
            }
            if (fieldNames.contains(TABLE)
                    && source.get(TABLE) != null
                    && source.get(TABLE) instanceof String) {
                this.setTable((String) source.get(TABLE));
            }
        } catch (Exception e) {
            log.error("setAdditionalMetadata exception", e);
        }
    }

    /**
     * The transaction number of a single MySQL GTID: the LAST {@code :}-separated
     * segment of {@code uuid:n} (classic) or {@code uuid:tag:n} (tagged, MySQL 8.3+),
     * which must be a non-negative decimal integer (spec 02.01 section 3.1).
     *
     * <p>Never throws. A value with fewer than {@link #MIN_GTID_SEGMENTS} segments
     * (MariaDB {@code domain-server-seq}), an empty or non-numeric last segment (a
     * GTID set range {@code uuid:1-5}, a malformed or truncated value) or one that
     * overflows a {@code long} yields {@code -1}: the record keeps {@code gtid}
     * unset and every other source field is still read. Before this method
     * {@code Long.parseLong} threw out of {@link #setAdditionalMetaData}, whose
     * catch-all then skipped the LSN and database fields of the record. A
     * colon-separated value that is not numeric is logged once per process at
     * WARN.</p>
     *
     * @param gtid the {@code source.gtid} text, may be {@code null}
     * @return the transaction number, or {@code -1} when there is none
     */
    public static long parseGtidTransaction(String gtid) {
        if (gtid == null) {
            return UNINITIALIZED_VALUE;
        }
        String[] segments = gtid.split(":", -1);
        if (segments.length < MIN_GTID_SEGMENTS) {
            return UNINITIALIZED_VALUE;
        }
        String last = segments[segments.length - 1].trim();
        boolean numeric = !last.isEmpty();
        for (int i = 0; numeric && i < last.length(); i++) {
            char c = last.charAt(i);
            numeric = c >= '0' && c <= '9';
        }
        if (numeric) {
            try {
                return Long.parseLong(last);
            } catch (NumberFormatException overflow) {
                numeric = false;
            }
        }
        if (MALFORMED_GTID_WARNED.compareAndSet(false, true)) {
            log.warn("source.gtid '{}' has no numeric transaction number in its last ':' segment; the "
                    + "record keeps gtid unset and is versioned without it (spec 02.01 section 3.1). "
                    + "Further malformed GTIDs are not logged.", gtid);
        }
        return UNINITIALIZED_VALUE;
    }

    /**
     * Calculates replication lag by comparing the current system time
     * with the {@code ts_ms} field from the source event.
     *
     * @return The replication lag in milliseconds, or 0 if {@code ts_ms}
     *         is not set.
     */
    public long getReplicationLag() {
        if (this.getTs_ms() > 0) {
            return System.currentTimeMillis() - this.getTs_ms();
        }
        return 0;
    }

    /**
     * Returns a string representation of the {@link ClickHouseStruct},
     * including Kafka offset, topic, partition, binlog file,
     * and other relevant metadata.
     *
     * @return String describing the current instance.
     */
    @Override
    public String toString() {
        return new StringBuffer()
                .append(" offset:").append(kafkaOffset)
                .append(" topic:").append(topic)
                .append(" partition:").append(kafkaPartition)
                .append(" key:").append(key)
                .append(" ts_ms:").append(ts_ms)
                .append(" ts_sec:").append(tsSec)
                .append(" snapshot:").append(snapshot)
                .append(" server_id").append(serverId)
                .append(" binlog_file").append(file)
                .append(" binlog_pos").append(pos)
                .append(" row").append(row)
                .append(" server_thread").append(thread)
                .toString();
    }


    /**
     * Gets the Debezium timestamp from the change event.   
     * @param changeEvent The change event.
     * @return The Debezium timestamp, or 0 if the change event is null or the value is null.
     */
    public static Long getDebeziumTsFromChangeEvent(ChangeEvent<SourceRecord, SourceRecord> changeEvent) {
        if (changeEvent == null || changeEvent.value() == null) {
            return 0L;
        }
        SourceRecord srd = changeEvent.value();
        Struct kafkaStruct = (Struct) srd.value();
        if(kafkaStruct == null) {
            return 0L;
        }
        return (Long) kafkaStruct.get(SinkRecordColumns.TS_MS);
    }

    /**
     * Gets the SOURCE commit timestamp ({@code source.ts_ms}) from the change event.
     *
     * <p>Unlike {@link #getDebeziumTsFromChangeEvent} (which returns the envelope/processing
     * timestamp assigned when the connector reads the event), this returns the time the change
     * was committed at the source database. That value is identical every time Debezium
     * re-delivers an event, so anchoring the ReplacingMergeTree {@code _version} sequence to it
     * keeps the effective ordering stable across at-least-once redelivery: a re-delivered
     * DELETE keeps its original (lower) version and can no longer out-rank a later,
     * un-redelivered re-INSERT (issue #1346).</p>
     *
     * @param changeEvent The change event.
     * @return the source commit timestamp in ms; falls back to the envelope {@code ts_ms}
     *         (and finally 0) when the nested {@code source} struct or field is unavailable
     *         (e.g. some snapshot or heartbeat records).
     */
    public static Long getSourceTsFromChangeEvent(ChangeEvent<SourceRecord, SourceRecord> changeEvent) {
        if (changeEvent == null || changeEvent.value() == null) {
            return 0L;
        }
        SourceRecord srd = changeEvent.value();
        Struct kafkaStruct = (Struct) srd.value();
        if (kafkaStruct == null) {
            return 0L;
        }
        if (kafkaStruct.schema() != null
                && kafkaStruct.schema().field(SinkRecordColumns.SOURCE) != null) {
            Object sourceObj = kafkaStruct.get(SinkRecordColumns.SOURCE);
            if (sourceObj instanceof Struct) {
                Struct source = (Struct) sourceObj;
                // Snapshot records do not carry a binlog commit timestamp - their
                // source.ts_ms is the snapshot read time, whose clock semantics differ
                // between connector versions/configurations. Keep the envelope
                // (processing) timestamp for snapshots - identical to the historical
                // behavior, and snapshots are not subject to the #1346 redelivery
                // inversion (they are re-read, not re-delivered from an offset rewind).
                boolean isSnapshot = false;
                if (source.schema() != null
                        && source.schema().field(SinkRecordColumns.SNAPSHOT) != null) {
                    Object snap = source.get(SinkRecordColumns.SNAPSHOT);
                    if (snap instanceof String) {
                        isSnapshot = !"false".equalsIgnoreCase((String) snap);
                    }
                }
                if (!isSnapshot
                        && source.schema() != null
                        && source.schema().field(SinkRecordColumns.TS_MS) != null) {
                    Object sourceTs = source.get(SinkRecordColumns.TS_MS);
                    if (sourceTs instanceof Long && (Long) sourceTs > 0) {
                        return (Long) sourceTs;
                    }
                }
            }
        }
        // Fall back to the envelope timestamp when the source struct/field is absent.
        Object envelopeTs = kafkaStruct.get(SinkRecordColumns.TS_MS);
        return envelopeTs instanceof Long ? (Long) envelopeTs : 0L;
    }

    /**
     * Gets the position of the change event in the source transaction log
     * ({@code source.file}/{@code source.pos}/{@code source.row} for MySQL and
     * MariaDB, {@code source.lsn} for PostgreSQL).
     *
     * <p>The source timestamp returned by {@link #getSourceTsFromChangeEvent} is NOT
     * monotonic in commit order on MySQL: a row event carries the timestamp of the
     * statement that produced it, and a transaction commits - and reaches the binlog -
     * after every transaction that committed while it was open. The log position IS
     * commit order, so the version sequence uses it to recognise a first delivery
     * (position beyond the high-water mark) and enforce commit ordering on it, while a
     * redelivery (position at or below the mark) keeps its source-timestamp anchored,
     * redelivery-stable version.</p>
     *
     * @param changeEvent The change event.
     * @return the position, or {@code null} when the record carries no usable position
     *         (heartbeats, transaction markers, MongoDB, records without a
     *         {@code source} struct)
     */
    public static SourcePosition getSourcePositionFromChangeEvent(ChangeEvent<SourceRecord, SourceRecord> changeEvent) {
        if (changeEvent == null || changeEvent.value() == null) {
            return null;
        }
        SourceRecord srd = changeEvent.value();
        Object value = srd.value();
        if (!(value instanceof Struct)) {
            return null;
        }
        Struct kafkaStruct = (Struct) value;
        if (kafkaStruct.schema() == null
                || kafkaStruct.schema().field(SinkRecordColumns.SOURCE) == null) {
            return null;
        }
        Object sourceObj = kafkaStruct.get(SinkRecordColumns.SOURCE);
        if (!(sourceObj instanceof Struct)) {
            return null;
        }
        Struct source = (Struct) sourceObj;
        SourcePosition position = null;
        if (source.schema().field(BINLOG_FILE) != null && source.schema().field(BINLOG_POS) != null) {
            position = SourcePosition.ofBinlogOffset(srd.sourceOffset());
        }
        if (position == null) {
            position = sourcePositionOf(source);
        }
        return position == null ? null : position.withGtidTransaction(gtidTransactionOf(source));
    }

    /**
     * The GTID transaction number in a Debezium {@code source} struct (see
     * {@link #parseGtidTransaction}), or {@code -1} when it has none. It travels with
     * the record's {@link SourcePosition} into the version sequence (spec 02.01
     * section 3.1.2).
     *
     * @param source the {@code source} struct of a change event
     * @return the transaction number, or {@code -1}
     */
    static long gtidTransactionOf(Struct source) {
        if (source.schema() == null || source.schema().field(GTID) == null) {
            return UNINITIALIZED_VALUE;
        }
        Object gtid = source.get(GTID);
        return gtid instanceof String ? parseGtidTransaction((String) gtid) : UNINITIALIZED_VALUE;
    }

    /**
     * Reads the log position out of a Debezium {@code source} struct.
     *
     * @param source the {@code source} struct of a change event
     * @return the position, or {@code null} when the struct carries none
     */
    static SourcePosition sourcePositionOf(Struct source) {
        Schema schema = source.schema();
        if (schema == null) {
            return null;
        }
        if (schema.field(BINLOG_FILE) != null && schema.field(BINLOG_POS) != null) {
            Object binlogFile = source.get(BINLOG_FILE);
            Object binlogPos = source.get(BINLOG_POS);
            Object binlogRow = schema.field(ROW) != null ? source.get(ROW) : null;
            if (binlogFile instanceof String && binlogPos instanceof Long) {
                return SourcePosition.ofBinlog((String) binlogFile, (Long) binlogPos,
                        binlogRow instanceof Integer ? (Integer) binlogRow : null);
            }
        }
        if (schema.field(LSN) != null) {
            Object walLsn = source.get(LSN);
            if (walLsn instanceof Long) {
                return SourcePosition.ofLsn((Long) walLsn);
            }
        }
        return null;
    }

    /**
     * The position of this record in the source transaction log. MySQL/MariaDB
     * prefer the original record's restart cursor (spec 01.02 section 3.4), then
     * fall back to captured {@code file}/{@code pos}/{@code row}. PostgreSQL keeps
     * its captured {@code lsn}. The position carries the record's GTID transaction
     * number, if any ({@link SourcePosition#withGtidTransaction}).
     *
     * @return the position, or {@code null} when the record carries none
     */
    public SourcePosition getSourcePosition() {
        SourcePosition position = null;
        if (file != null && !file.isEmpty() && sourceRecord != null && sourceRecord.value() != null) {
            position = SourcePosition.ofBinlogOffset(sourceRecord.value().sourceOffset());
        }
        if (position == null) {
            position = SourcePosition.ofBinlog(file, pos, row);
        }
        if (position == null) {
            position = SourcePosition.ofLsn(lsn);
        }
        return position == null ? null : position.withGtidTransaction(gtid);
    }

    /**
     * Converts a Kafka Connect Struct to a Map for JSON serialization.
     *
     * @param struct The Kafka Connect Struct to convert
     * @return A Map representation of the Struct, or null if struct is null
     */
    private Map<String, Object> structToMap(Struct struct) {
        if (struct == null) {
            return null;
        }
        
        Map<String, Object> map = new HashMap<>();
        for (Field field : struct.schema().fields()) {
            try {
                Object value = struct.get(field);
                if (value instanceof Struct) {
                    map.put(field.name(), structToMap((Struct) value));
                } else {
                    map.put(field.name(), value);
                }
            } catch (Exception e) {
                log.debug("Could not get value for field: " + field.name(), e);
            }
        }
        return map;
    }

    /**
     * Serializes the sourceRecord to JSON format.
     *
     * @return JSON string representation of the sourceRecord, or null if sourceRecord is null
     */
    public String sourceRecordToJson() {
        if (sourceRecord == null) {
            return null;
        }
        try {
            ObjectNode jsonNode = JSON_MAPPER.createObjectNode();
            SourceRecord record = sourceRecord.value();
            if (record != null) {
                // Add key information
                if (record.key() != null) {
                    if (record.key() instanceof Struct) {
                        jsonNode.set("key", JSON_MAPPER.valueToTree(structToMap((Struct) record.key())));
                    } else {
                        jsonNode.put("key", record.key().toString());
                    }
                }
                // Add value information
                if (record.value() != null) {
                    if (record.value() instanceof Struct) {
                        jsonNode.set("value", JSON_MAPPER.valueToTree(structToMap((Struct) record.value())));
                    } else {
                        jsonNode.put("value", record.value().toString());
                    }
                }
                // Add topic, partition, and offset
                jsonNode.put("topic", record.topic());
                if (record.kafkaPartition() != null) {
                    jsonNode.put("partition", record.kafkaPartition());
                }
                if (record.sourceOffset() != null) {
                    jsonNode.set("sourceOffset", JSON_MAPPER.valueToTree(record.sourceOffset()));
                }
                if (record.sourcePartition() != null) {
                    jsonNode.set("sourcePartition", JSON_MAPPER.valueToTree(record.sourcePartition()));
                }
                if (record.timestamp() != null) {
                    jsonNode.put("timestamp", record.timestamp());
                }
            }
            return JSON_MAPPER.writeValueAsString(jsonNode);
        } catch (Exception e) {
            log.error("Error serializing sourceRecord to JSON", e);
            return null;
        }
    }

    /**
     * Serializes the beforeModifiedFields to JSON format.
     *
     * @return JSON string representation of the beforeModifiedFields, or null if beforeModifiedFields is null
     */
    public String beforeModifiedFieldsToJson() {
        if (beforeModifiedFields == null) {
            return "";
        }
        try {
            ArrayNode jsonArray = JSON_MAPPER.createArrayNode();
            for (Field field : beforeModifiedFields) {
                ObjectNode fieldNode = JSON_MAPPER.createObjectNode();
                fieldNode.put("name", field.name());
                fieldNode.put("index", field.index());
                if (field.schema() != null) {
                    ObjectNode schemaNode = JSON_MAPPER.createObjectNode();
                    schemaNode.put("type", field.schema().type().toString());
                    if (field.schema().name() != null) {
                        schemaNode.put("name", field.schema().name());
                    }
                    schemaNode.put("optional", field.schema().isOptional());
                    fieldNode.set("schema", schemaNode);
                }
                if (beforeStruct != null) {
                    try {
                        Object value = beforeStruct.get(field);
                        if (value != null) {
                            if (value instanceof Struct) {
                                fieldNode.set("value", JSON_MAPPER.valueToTree(structToMap((Struct) value)));
                            } else {
                                fieldNode.set("value", JSON_MAPPER.valueToTree(value));
                            }
                        }
                    } catch (Exception e) {
                        log.debug("Could not get value for field: " + field.name(), e);
                    }
                }
                jsonArray.add(fieldNode);
            }
            return JSON_MAPPER.writeValueAsString(jsonArray);
        } catch (Exception e) {
            log.error("Error serializing beforeModifiedFields to JSON", e);
            return "";
        }
    }

    /**
     * Serializes the afterModifiedFields to JSON format.
     *
     * @return JSON string representation of the afterModifiedFields, or null if afterModifiedFields is null
     */
    public String afterModifiedFieldsToJson() {
        if (afterModifiedFields == null) {
            return "";
        }
        try {
            ArrayNode jsonArray = JSON_MAPPER.createArrayNode();
            for (Field field : afterModifiedFields) {
                ObjectNode fieldNode = JSON_MAPPER.createObjectNode();
                fieldNode.put("name", field.name());
                fieldNode.put("index", field.index());
                if (field.schema() != null) {
                    ObjectNode schemaNode = JSON_MAPPER.createObjectNode();
                    schemaNode.put("type", field.schema().type().toString());
                    if (field.schema().name() != null) {
                        schemaNode.put("name", field.schema().name());
                    }
                    schemaNode.put("optional", field.schema().isOptional());
                    fieldNode.set("schema", schemaNode);
                }
                if (afterStruct != null) {
                    try {
                        Object value = afterStruct.get(field);
                        if (value != null) {
                            if (value instanceof Struct) {
                                fieldNode.set("value", JSON_MAPPER.valueToTree(structToMap((Struct) value)));
                            } else {
                                fieldNode.set("value", JSON_MAPPER.valueToTree(value));
                            }
                        }
                    } catch (Exception e) {
                        log.debug("Could not get value for field: " + field.name(), e);
                    }
                }
                jsonArray.add(fieldNode);
            }
            return JSON_MAPPER.writeValueAsString(jsonArray);
        } catch (Exception e) {
            log.error("Error serializing afterModifiedFields to JSON", e);
            return "";
        }
    }

    /**
     * Parses the sourceOffset map to extract ts_sec value.
     * This method is called during construction with the sourceRecord.
     *
     * @param sourceRecord The change event containing the source record
     */
    private void parseSourceOffset(ChangeEvent<SourceRecord, SourceRecord> sourceRecord) {
        if (sourceRecord == null || sourceRecord.value() == null) {
            return;
        }
        
        try {
            SourceRecord record = sourceRecord.value();
            Map<String, ?> sourceOffset = record.sourceOffset();
            
            if (sourceOffset != null && sourceOffset.containsKey("ts_sec")) {
                Object tsSecValue = sourceOffset.get("ts_sec");
                if (tsSecValue instanceof Long) {
                    this.tsSec = (Long) tsSecValue;
                } else if (tsSecValue instanceof Integer) {
                    this.tsSec = ((Integer) tsSecValue).longValue();
                } else if (tsSecValue instanceof String) {
                    this.tsSec = Long.parseLong((String) tsSecValue);
                }
                log.debug("Parsed ts_sec from sourceOffset: {}", this.tsSec);
            }
        } catch (Exception e) {
            log.error("Error parsing ts_sec from sourceOffset", e);
        }
    }

    /**
     * Calculates and sets the version based on gtid, sequenceNumber, or lsn.
     * Uses SnowFlakeId algorithm if useSnowflakeId is true and gtid is available.
     *
     * <p>When none of those three ordering keys is present, the version is derived
     * from the source commit timestamp combined with the Kafka offset (issue #1213).
     * A MySQL source with GTID disabled supplies no gtid, and the Kafka Connect path
     * never assigns a sequence number (only the lightweight
     * {@code DebeziumChangeEventCapture} does), so before this fallback existed the
     * method returned with {@code version} still at {@link #UNINITIALIZED_VALUE}.
     * That {@code -1} was then bound with {@code setLong} into the {@code UInt64}
     * {@code _version} column and stored as 18446744073709551615 -- the maximum
     * UInt64, a version no later row can ever supersede, so every subsequent UPDATE
     * and DELETE for that key was silently discarded on ReplacingMergeTree merge.</p>
     *
     * <p>The fallback deliberately reuses the connector's existing SnowFlakeId
     * formula, substituting the Kafka offset for the absent GTID: both are
     * monotonically increasing per source, so the resulting versions order by commit
     * time first and by offset within the same millisecond, exactly as the GTID form
     * does. It is applied regardless of {@code useSnowflakeId}, because with no GTID
     * there is no raw transaction id for the non-snowflake branch to use, and any
     * derived version is strictly better than the corrupt sentinel.</p>
     *
     * <p>The version is left at the sentinel only when even the source timestamp is
     * missing, i.e. when nothing at all can be derived. The bind sites reject such a
     * record rather than write it.</p>
     *
     * <p>On the GTID path the snowflake's timestamp field is {@link #versionTs} when
     * the lightweight dispatch loop set it -- the {@code effectiveTs} of the version
     * sequence, clamped up to the run's commit-order floor -- and the raw
     * {@code source.ts_ms} otherwise. {@code source.ts_ms} is the STATEMENT time on
     * MySQL: a long transaction that commits after a shorter one carries the older
     * timestamp, and because the timestamp dominates the snowflake, versioning it on
     * the raw value ranked the newer commit below the older one and ReplacingMergeTree
     * kept the stale row. With the floored timestamp the late commit shares (at
     * least) the earlier commit's timestamp field and wins on its higher GTID
     * transaction number. The encoding is unchanged (spec 02.01 section 3.1).</p>
     *
     * <p>Without {@code versionTs} -- the Kafka Connect path, where no version
     * sequence runs -- the timestamp field is {@link #versionTimestamp()}: the later of
     * {@code source.ts_ms} and the envelope {@code ts_ms}. The envelope time is when
     * Debezium read the event; Debezium reads the binlog in commit order and the
     * value is fixed in the Kafka record, so it is commit-ordered (up to a clock step
     * on the Debezium host) and identical on every redelivery from Kafka. A long
     * transaction whose statement time is older than an already-committed short one
     * therefore no longer ranks below it (spec 02.01 section 3.1, path 1 and 4).</p>
     *
     * <p>The no-GTID fallback composes the Kafka offset with the timestamp WITHOUT
     * truncating it to the 22-bit field ({@link SnowFlakeId#compose}): identical to
     * {@code SnowFlakeId.generate} below 2^22, and strictly increasing in the offset
     * above it, where the truncation wrapped offset 4194304 below 4194303.</p>
     *
     * @param useSnowflakeId Whether to use SnowFlakeId algorithm for version generation
     */
    public void calculateVersion(boolean useSnowflakeId) {
        if (this.gtid != UNINITIALIZED_VALUE) {
            if (useSnowflakeId) {
                this.version = SnowFlakeId.generate(versionTimestamp(), this.gtid, false);
            } else {
                this.version = this.gtid;
            }
        } else if (this.sequenceNumber != UNINITIALIZED_VALUE) {
            this.version = this.sequenceNumber;
        } else if (this.lsn != UNINITIALIZED_VALUE) {
            this.version = this.lsn;
        } else if (this.ts_ms > 0) {
            // No ordering key from the source (e.g. MySQL with GTID disabled).
            // Fall back to the commit-ordered timestamp plus the Kafka offset.
            long timestamp = versionTimestamp();
            this.version = timestamp >= SnowFlakeId.SNOWFLAKE_EPOCH && this.kafkaOffset >= 0
                    ? SnowFlakeId.compose(timestamp, this.kafkaOffset)
                    // Not a snowflake-encodable instant or offset: the previous formula.
                    : SnowFlakeId.generate(this.ts_ms, this.kafkaOffset, false);
        }
    }

    /**
     * The timestamp (ms) that feeds the timestamp field of a snowflake version: the
     * commit-order-floored {@link #versionTs} set by the lightweight version sequence
     * when present, otherwise the later of {@link #ts_ms} (statement time) and
     * {@link #debezium_ts_ms} (the envelope time Debezium read the event at). Shared
     * by {@link #calculateVersion} and the history version so that they agree (spec
     * 02.01 section 3.1, 3.5 b).
     *
     * @return the timestamp in ms, {@code 0} when the record carries none
     */
    public long versionTimestamp() {
        if (this.versionTs > 0) {
            return this.versionTs;
        }
        return Math.max(this.ts_ms, this.debezium_ts_ms);
    }
}
