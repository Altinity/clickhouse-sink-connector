package com.altinity.clickhouse.sink.connector.db.batch;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.common.ClickHouseErrorClassifier;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.db.CacheInvalidationManager;
import com.altinity.clickhouse.sink.connector.db.DBMetadata;
import com.altinity.clickhouse.sink.connector.db.QueryFormatter;
import com.altinity.clickhouse.sink.connector.db.operations.ClickHouseAlterTable;
import com.altinity.clickhouse.sink.connector.model.CdcRecordState;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import com.clickhouse.jdbc.ClickHouseConnection;
import org.apache.commons.lang3.tuple.MutablePair;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.connect.data.Field;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.Struct;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static com.altinity.clickhouse.sink.connector.db.batch.CdcOperation
        .getCdcSectionBasedOnOperation;

/**
 * This class groups insert queries with their batch records.
 * <p>
 * It processes a list of ClickHouseStruct records to create a mapping
 * between an insert query template and the corresponding batch of records.
 * It also updates the topic-partition offset map with the latest offsets.
 * </p>
 */
public class GroupInsertQueryWithBatchRecords {

    private static final Logger log =
            LogManager.getLogger(GroupInsertQueryWithBatchRecords.class);

    /**
     * {@code table.column} keys already reported as ALIAS namesakes by
     * {@link #warnAliasNamesake}, per TABLE, with the
     * {@link CacheInvalidationManager} version they were reported at.
     *
     * <p>Versioning the entries is what makes a dropped-and-recreated table (a
     * normal replicated-DDL event), or a column that stops being an ALIAS and
     * later becomes one again, RE-ARM the WARN instead of suppressing it for the
     * rest of the JVM's life. Each table's recorded COLUMN SET is therefore
     * version-scoped: a newer table version replaces it, so a column that is
     * re-created as an ALIAS is reported again. The outer map itself is keyed by
     * every table name this process has seen and is never evicted; its size is
     * bounded by the table count, not by the number of table versions. Compare
     * {@code CacheInvalidationManager.columnsProvenAbsent}, which versions its
     * entries for the same re-arming reason.</p>
     */
    private static final ConcurrentHashMap<String, AliasNamesakesReported> ALIAS_NAMESAKES_REPORTED =
            new ConcurrentHashMap<>();

    /** The columns already reported for one table, and the table version they were reported at. */
    private static final class AliasNamesakesReported {
        private final long version;
        private final Set<String> columns = ConcurrentHashMap.newKeySet();

        AliasNamesakesReported(long version) {
            this.version = version;
        }
    }

    /** See {@link #enforcementLock(String)}. */
    private static final ConcurrentHashMap<String, Object> ENFORCEMENT_LOCKS =
            new ConcurrentHashMap<>();

    /**
     * The target table's resolved ReplacingMergeTree version column
     * ({@code DbWriter.getVersionColumn()}), or null when unknown.
     */
    private final String versionColumn;

    /**
     * The target table's resolved CollapsingMergeTree sign column
     * ({@code DbWriter.getSignColumn()}), or null when unknown.
     */
    private final String signColumn;

    /**
     * The target table's resolved ReplacingMergeTree delete column
     * ({@code DbWriter.getReplacingMergeTreeDeleteColumn()}), or null to fall
     * back to the configured {@code replacingmergetree.delete.column}.
     */
    private final String deleteColumn;

    /**
     * The inputs that decide one INSERT template (Spec 04.06 section 3.1): the
     * record's membership field list, the ClickHouse column map and the source
     * database name. The list and the map are compared by IDENTITY -- a
     * refreshed column map or a record built from a different Connect schema
     * is a different key, so a memoised template can never be reused across
     * the metadata it was built from. Records of one table within one batch
     * share their Connect schema object, so the template is built once per
     * schema per batch instead of once per row.
     */
    private static final class TemplateKey {
        final List<Field> membershipFields;
        final Map<String, String> columnNameToDataTypeMap;
        /**
         * The column map's CONTENT fingerprint ({@code Map.hashCode()}: every
         * name and declared type), taken when the key is built. The map is
         * compared by identity AND by fingerprint, so a map that were ever
         * refreshed in place -- a DDL landing between two records -- reads as a
         * different key and the template is rebuilt (Spec 04.06 section 3.5).
         * The connector replaces the map rather than mutating it, so this is a
         * guard, not the mechanism; it costs one pass over the entries per
         * record.
         */
        final int columnMapFingerprint;
        final String databaseName;

        TemplateKey(List<Field> membershipFields, Map<String, String> columnNameToDataTypeMap,
                    String databaseName) {
            this.membershipFields = membershipFields;
            this.columnNameToDataTypeMap = columnNameToDataTypeMap;
            this.columnMapFingerprint = columnNameToDataTypeMap == null ? 0 : columnNameToDataTypeMap.hashCode();
            this.databaseName = databaseName;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof TemplateKey)) {
                return false;
            }
            TemplateKey k = (TemplateKey) o;
            return k.membershipFields == membershipFields
                    && k.columnNameToDataTypeMap == columnNameToDataTypeMap
                    && k.columnMapFingerprint == columnMapFingerprint
                    && Objects.equals(k.databaseName, databaseName);
        }

        @Override
        public int hashCode() {
            return ((System.identityHashCode(membershipFields) * 31
                    + System.identityHashCode(columnNameToDataTypeMap)) * 31
                    + columnMapFingerprint) * 31
                    + Objects.hashCode(databaseName);
        }
    }

    /**
     * The column map a schema was verified against (Spec 04.06 section 3.1):
     * its identity and its content fingerprint at the time of the check.
     */
    private static final class VerifiedAgainst {
        final Map<String, String> columnNameToDataTypeMap;
        final int columnMapFingerprint;

        VerifiedAgainst(Map<String, String> columnNameToDataTypeMap) {
            this.columnNameToDataTypeMap = columnNameToDataTypeMap;
            this.columnMapFingerprint = columnNameToDataTypeMap == null ? 0 : columnNameToDataTypeMap.hashCode();
        }

        boolean covers(Map<String, String> map) {
            return map == columnNameToDataTypeMap
                    && (map == null ? 0 : map.hashCode()) == columnMapFingerprint;
        }
    }

    /**
     * A segment key for an INSERT template: the SQL text and the parameter
     * index map (equality is unchanged, inherited from {@code Pair}: text
     * and index map), plus the ClickHouse column map the template was built
     * from (Spec 04.03 section 3.5).
     *
     * <p>The executor must bind a template with the map it was built from.
     * The grouper may replace its column map mid-batch -- a stale-cache
     * re-read, a MATERIALIZED column converted to DEFAULT, schema evolution --
     * while the caller still holds the writer's cached map. Binding with the
     * cached map walks a column set that lacks the new column, so its
     * placeholder is never bound and the driver's {@code addBatch()} fails
     * on the null parameter. Two keys that are equal (same text, same index
     * map) name the same column list, so the map of the key that opened the
     * bucket binds every record in it.</p>
     */
    static final class InsertTemplate extends MutablePair<String, Map<String, Integer>> {
        private static final long serialVersionUID = 1L;

        /** The column map the template was built from; never serialised. */
        private final transient Map<String, String> columnNameToDataTypeMap;

        InsertTemplate(String insertQuery, Map<String, Integer> parameterIndexMap,
                       Map<String, String> columnNameToDataTypeMap) {
            super(insertQuery, parameterIndexMap);
            this.columnNameToDataTypeMap = columnNameToDataTypeMap;
        }
    }

    /**
     * The column map a segment key must be bound with: the map its template
     * was built from when the key was produced by this grouper, otherwise
     * {@code fallback} (a key built elsewhere carries no map).
     *
     * @param template the segment key.
     * @param fallback the map to use for a key that carries none.
     * @return the map to bind the key's records with.
     */
    static Map<String, String> bindingColumnMap(MutablePair<String, Map<String, Integer>> template,
                                                Map<String, String> fallback) {
        if (template instanceof InsertTemplate
                && ((InsertTemplate) template).columnNameToDataTypeMap != null) {
            return ((InsertTemplate) template).columnNameToDataTypeMap;
        }
        return fallback;
    }

    /**
     * Templates built during this grouper's life (one batch: a grouper is
     * created per {@code processRecordsByTopic} call), keyed by
     * {@link TemplateKey}. Values are exactly what
     * {@code QueryFormatter.getInsertQueryUsingInputFunction} returned for that
     * key; a memo hit yields the same SQL text and the same parameter-index
     * map, so equality-keyed bucketing is unchanged (Spec 04.06 section 3.1).
     */
    private final Map<TemplateKey, MutablePair<String, Map<String, Integer>>> templateMemo =
            new HashMap<>();

    /**
     * Connect schemas already checked against the column map they are mapped
     * to by {@code refreshIfRecordHasUnknownColumn} and found consistent
     * (Spec 04.06 section 3.1). Keyed by schema identity; the value is the map
     * instance the check ran against, so a refreshed map re-runs the check.
     */
    private final IdentityHashMap<Schema, VerifiedAgainst> verifiedSchemas =
            new IdentityHashMap<>();

    /**
     * A grouper that knows only the connector's default engine-column names.
     * The INSERT it builds retains {@code _version} / {@code is_deleted} /
     * {@code _sign} and the configured delete column, but not an engine
     * column with any other name -- use the resolved-column constructor on
     * every production path.
     */
    public GroupInsertQueryWithBatchRecords() {
        this(null, null, null);
    }

    /**
     * A grouper that builds INSERTs for a table whose engine columns have
     * been resolved from its engine clause (Spec 08.01 §3.1). The resolved
     * names are treated as connector-managed columns: always in the INSERT
     * column list, always bind parameters, whatever they are called.
     *
     * @param versionColumn the resolved version column, may be null.
     * @param signColumn    the resolved sign column, may be null.
     * @param deleteColumn  the resolved delete column, may be null.
     */
    public GroupInsertQueryWithBatchRecords(String versionColumn, String signColumn,
                                            String deleteColumn) {
        this.versionColumn = versionColumn;
        this.signColumn = signColumn;
        this.deleteColumn = deleteColumn;
    }

    /**
     * Groups records by their insert query template and updates the
     * topic-partition offset map.
     * <p>
     * This function processes records to build a mapping between an
     * insert query (and its associated column-to-index map) and a list of
     * records that share that query. It also updates the partition-to-offset
     * map with the highest offset per topic partition.
     * </p>
     *
     * <p>The output is an ORDERED list of segments (Spec 04.05 §3). Within a
     * segment, records are keyed by their INSERT template and the executor
     * may run the templates in any order; a replicated truncation event ends
     * the current segment, occupies a segment of its own, and a new segment
     * begins after it. A single map cannot express this: its iteration order
     * is hash order, so a truncation landed before or after the INSERTs of the
     * same batch depending on the table name, and two TRUNCATEs in one batch
     * collapsed onto one key.</p>
     *
     * @param records              list of ClickHouseStruct records, in binlog order.
     * @param querySegments        receives the ordered segments; each is a map
     *                             of query template to list of records.
     * @param partitionToOffsetMap map of TopicPartition to latest offset.
     * @param config               connector configuration.
     * @param tableName            target table name.
     * @param databaseName         target database name.
     * @param connection           JDBC connection.
     * @param columnNameToDataTypeMap map of column names to their data types.
     * @throws IllegalStateException when a record cannot be grouped (no image
     *         for its operation, no column metadata, no template). Every
     *         record is grouped or the batch fails: a skipped record is
     *         written nowhere while the offset advances past it, so there is
     *         deliberately no boolean status to report one (Spec 04.01
     *         section 3.3).
     */
    public void groupQueryWithRecords(
            List<ClickHouseStruct> records,
            List<Map<MutablePair<String, Map<String, Integer>>,
                    List<ClickHouseStruct>>> querySegments,
            Map<TopicPartition, Long> partitionToOffsetMap,
            ClickHouseSinkConnectorConfig config,
            String tableName, String databaseName, Connection connection,
            Map<String, String> columnNameToDataTypeMap) {

        // The segment currently being filled. It is appended to querySegments
        // the first time a record lands in it, and replaced by a fresh map
        // after every TRUNCATE.
        Map<MutablePair<String, Map<String, Integer>>, List<ClickHouseStruct>> queryToRecordsMap =
                new HashMap<>();

        // Co4 = {ClickHouseStruct@9220} de block to create a Map of Query ->
        // list of records so that all records belonging to the same query
        // can be inserted as a batch.
        Iterator iterator = records.iterator();
        while (iterator.hasNext()) {
            ClickHouseStruct record = (ClickHouseStruct) iterator.next();
            if (record != null && record.getKafkaPartition() != null &&
                    record.getTopic() != null) {
                updatePartitionOffsetMap(partitionToOffsetMap,
                        record.getKafkaPartition(), record.getTopic(),
                        record.getKafkaOffset());
            }
            // Already acknowledged by ClickHouse on an earlier attempt within
            // this same retry cycle -- a prior chunk's executeBatch(), a
            // flushStagedRows() ahead of an inline history statement, the
            // inline history statement itself, or (for its own one-record
            // segment) a TRUNCATE/bulk-close (spec 03.06 section 3.5). Its
            // offset is still folded into partitionToOffsetMap above so the
            // watermark reflects everything actually durable, but it must not
            // be grouped into any segment again: that would resend a write
            // ClickHouse already has.
            if (record != null && record.isAppliedToClickHouse()) {
                continue;
            }
            boolean enableSchemaEvolution = config.getBoolean(
                    ClickHouseSinkConnectorConfigVariables.ENABLE_SCHEMA_EVOLUTION
                            .toString());

            // GUARANTEE THE CACHE MATCHES THE SOURCE BEFORE USING IT.
            //
            // columnNameToDataTypeMap is a cached view of the ClickHouse table.
            // It is refreshed when a DDL event is parsed and matched to this
            // table, which covers the common path but is not a guarantee: the
            // refresh depends on the DDL being recognised and its table name
            // resolved, and any DDL that arrives on another connector instance,
            // is applied out of band, or whose table name does not resolve
            // leaves this map describing a table that no longer exists in that
            // shape.
            //
            // The record itself is the cheapest available witness of the source
            // metadata. If it carries a column the cached map does not know
            // about, the cache is provably behind the source and must not be
            // used to build an INSERT -- doing so drops that column's value
            // silently, with row counts intact.
            //
            // Re-reading costs one metadata query and only happens on an actual
            // mismatch, so the steady state is unaffected.
            //
            // The check is a pure function of (record schema, column map) --
            // within one batch no DDL can land between two records (the DDL
            // barrier drains the writers first, spec 06.01) -- so it runs once
            // per Connect schema per column-map instance, not once per row
            // (Spec 04.06 section 3.1). A refreshed map is a new instance and
            // is checked again; only a consistent verdict is memoised.
            Struct witness = record.getAfterStruct() != null
                    ? record.getAfterStruct() : record.getBeforeStruct();
            Schema witnessSchema = witness == null ? null : witness.schema();
            VerifiedAgainst previously = witnessSchema == null ? null : verifiedSchemas.get(witnessSchema);
            if (previously == null || !previously.covers(columnNameToDataTypeMap)) {
                // Each refresh resolves one unknown field. Verify the SAME
                // record again: recovering its first field says nothing about
                // a second field still missing from the target (spec 04.06).
                int checksRemaining = witnessSchema == null ? 1 : witnessSchema.fields().size() + 1;
                while (true) {
                    if (checksRemaining-- == 0) {
                        throw new StaleSchemaCacheException(String.format(
                                "Schema of %s.%s did not stabilize while verifying all source columns; "
                                        + "refusing to build an INSERT from partially verified metadata.",
                                databaseName, tableName));
                    }
                    Map<String, String> verified = refreshIfRecordHasUnknownColumn(
                            record, columnNameToDataTypeMap, tableName, databaseName,
                            connection, config);
                    if (verified == null) {
                        if (witnessSchema != null) {
                            verifiedSchemas.put(witnessSchema, new VerifiedAgainst(columnNameToDataTypeMap));
                        }
                        break;
                    }
                    columnNameToDataTypeMap = verified;
                }
            }

            // A replicated truncation (MySQL's own TRUNCATE, delivered as a
            // change event) must run at its binlog position: rows before it
            // belong to the pre-truncation state and must reach ClickHouse
            // first, rows after it are the new state and must survive. It
            // closes the current segment, takes a segment of its own, and a
            // new segment starts behind it (Spec 04.05 section 3).
            if (isTruncate(record)) {
                Map<MutablePair<String, Map<String, Integer>>, List<ClickHouseStruct>> truncateSegment =
                        new HashMap<>();
                updateQueryToRecordsMap(record, null, truncateSegment, tableName, config,
                        columnNameToDataTypeMap);
                querySegments.add(truncateSegment);
                queryToRecordsMap = new HashMap<>();
                continue;
            }

            if (CdcRecordState.CDC_RECORD_STATE_BEFORE ==
                    getCdcSectionBasedOnOperation(record.getCdcOperation())) {
                updateQueryToRecordsMap(record,
                        record.getBeforeModifiedFields(), queryToRecordsMap,
                        tableName, config, columnNameToDataTypeMap);
            } else if (CdcRecordState.CDC_RECORD_STATE_AFTER ==
                    getCdcSectionBasedOnOperation(record.getCdcOperation())) {
                if (enableSchemaEvolution) {
                    try {
                        new ClickHouseAlterTable().alterTable(
                                record.getAfterStruct().schema().fields(),
                                tableName, connection, columnNameToDataTypeMap, config);
                    } catch (Exception e) {
                        log.error("**** ERROR ALTER TABLE: " + tableName, e);
                    }
                    // The re-read stays outside the catch above. A column read
                    // that fails must fail the batch (ColumnMetadataUnavailableException,
                    // Spec 08.06 section 3.5); keeping the pre-ALTER map here would
                    // build the INSERT without the columns the record carries.
                    columnNameToDataTypeMap = new DBMetadata(config)
                            .getColumnsDataTypesForTable(tableName,
                                    connection, databaseName);
                }
                // columnNameToDataTypeMap = new DBMetadata().getColumnsDataTypesForTable(
                // tableName, connection, databaseName, config );
                updateQueryToRecordsMap(record,
                        record.getAfterModifiedFields(), queryToRecordsMap,
                        tableName, config, columnNameToDataTypeMap);
            }
            // UPDATE: the record carries a before and an after image. It is
            // grouped ONCE, under the template built from the after image;
            // PreparedStatementExecutor binds whichever images the engine
            // needs (the before image shares the schema, so it resolves to the
            // same template and the same parameter map). Grouping it once per
            // image -- the previous behaviour -- appended the SAME record twice
            // to the same list, so every UPDATE was bound and written twice:
            // 2x write amplification on ReplacingMergeTree, and two +1 rows
            // with no -1 row on CollapsingMergeTree (Spec 04.01 section 3.2,
            // 04.04 section 3.1).
            else if (CdcRecordState.CDC_RECORD_STATE_BOTH ==
                    getCdcSectionBasedOnOperation(record.getCdcOperation())) {
                // In history mode the handler builds its own SCD Type 2
                // statement from the after image; the standard flow binds
                // both images from the one entry. Either way: one entry.
                //
                // No early `return` here: returning from inside the per-record
                // loop abandoned every remaining record in the batch the moment
                // the first UPDATE was seen -- silently, with no error and no
                // metric, while the offset still advanced past the discarded
                // rows. A single MySQL statement touching N rows emits N
                // records in one batch, so all but the first were lost.
                updateQueryToRecordsMap(record,
                        record.getAfterModifiedFields(), queryToRecordsMap,
                        tableName, config, columnNameToDataTypeMap);
            } else {
                // Not reachable today (getCdcSectionBasedOnOperation defaults
                // to AFTER), but a record that is neither BEFORE, AFTER nor
                // BOTH must never be logged and forgotten: it would be written
                // nowhere while the batch's offset advanced past it.
                throw new IllegalStateException(String.format(
                        "%s on table %s has no recognised CDC record state and cannot be "
                                + "grouped into a statement. Refusing to drop it (Spec 04.01 "
                                + "section 3.3).",
                        describe(record), tableName));
            }
            // The record landed in the current segment; publish the segment
            // the first time that happens (identity check: the same map is
            // never appended twice).
            if (querySegments.isEmpty()
                    || querySegments.get(querySegments.size() - 1) != queryToRecordsMap) {
                querySegments.add(queryToRecordsMap);
            }
        }
    }

    /** Whether the record is a replicated truncation event ({@code op = t}, MySQL TRUNCATE). */
    static boolean isTruncate(ClickHouseStruct record) {
        return record.getCdcOperation() != null
                && record.getCdcOperation().getOperation() != null
                && record.getCdcOperation().getOperation().equalsIgnoreCase(
                        ClickHouseConverter.CDC_OPERATION.TRUNCATE.getOperation());
    }

    /**
     * Identifies a record in an error message: operation, topic, partition
     * and offset. Never throws for a sparsely populated record.
     */
    private static String describe(ClickHouseStruct record) {
        return String.format("Record(operation=%s, topic=%s, partition=%s, offset=%s)",
                record.getCdcOperation() == null ? null : record.getCdcOperation().getOperation(),
                record.getTopic(), record.getKafkaPartition(), record.getKafkaOffset());
    }

    /**
     * Updates the mapping of query template to records.
     * <p>
     * For a given record, this function builds the insert query template
     * (using a prepared statement) and updates the mapping from that
     * template (and its column index map) to the list of records.
     * If the operation is TRUNCATE, a TRUNCATE TABLE command is added.
     * </p>
     *
     * @param record             a ClickHouseStruct record.
     * @param modifiedFields     list of modified fields.
     * @param queryToRecordsMap  the segment being filled: map from query
     *                           template to list of records.
     * @param tableName          target table name.
     * @param config             connector configuration.
     * @param columnNameToDataTypeMap map of column names to data types.
     * @throws IllegalStateException when the record carries no image for the
     *         section its operation binds, when no column metadata is
     *         available, or when no template can be built. The record is
     *         never skipped (Spec 04.01 section 3.3).
     */
    public void updateQueryToRecordsMap(
            ClickHouseStruct record, List<Field> modifiedFields,
            Map<MutablePair<String, Map<String, Integer>>,
                    List<ClickHouseStruct>> queryToRecordsMap,
            String tableName, ClickHouseSinkConnectorConfig config,
            Map<String, String> columnNameToDataTypeMap) {

        // Step 1: If its a TRUNCATE OPERATION, add a TRUNCATE TABLE command.
        // The key is a marker only: the executor recognises the group by the
        // record's operation and issues the qualified statement itself,
        // against ITS database (the resolved target), never this text.
        if (isTruncate(record)) {
            MutablePair<String, Map<String, Integer>> mp = new MutablePair<>();
            // DESTRUCTIVE: marker text for a replicated MySQL TRUNCATE event;
            // it is never executed as SQL (see PreparedStatementExecutor).
            mp.setLeft(String.format("TRUNCATE TABLE `%s`", tableName));
            mp.setRight(new HashMap<String, Integer>());
            ArrayList<ClickHouseStruct> records = new ArrayList<>();
            records.add(record);
            queryToRecordsMap.put(mp, records);
            return;
        }

        if (columnNameToDataTypeMap == null || columnNameToDataTypeMap.isEmpty()) {
            throw new IllegalStateException(String.format(
                    "No ClickHouse column metadata is available for table %s while grouping %s, "
                            + "so no INSERT can be built for it. Skipping the record would drop it "
                            + "while the batch's offset advances past it; failing the batch instead "
                            + "(Spec 04.01 section 3.3).",
                    tableName, describe(record)));
        }

        // A record whose operation binds an image it does not carry cannot
        // be grouped. Returning false here (the previous behaviour) dropped
        // the record silently -- and an UPDATE without its after image was
        // grouped by its BEFORE image alone, i.e. written as a live row
        // holding the pre-update values.
        if (modifiedFields == null && schemaFieldsFor(record, modifiedFields) == null) {
            boolean bindsBefore = CdcRecordState.CDC_RECORD_STATE_BEFORE
                    == getCdcSectionBasedOnOperation(record.getCdcOperation());
            throw new IllegalStateException(String.format(
                    "%s on table %s carries no %s image, so its row cannot be built. A %s event "
                            + "must carry the %s image (MySQL binlog_row_image=FULL). Refusing to "
                            + "drop the record (Spec 04.01 section 3.3).",
                    describe(record), tableName, bindsBefore ? "before" : "after",
                    bindsBefore ? "DELETE" : "row", bindsBefore ? "before" : "after"));
        }

        // Step 2: Create the Prepared Statement Query.
        //
        // `modifiedFields` is value-filtered: ClickHouseStruct#setAfterStruct
        // keeps only the fields whose value is != null, so a column that is
        // genuinely NULL in the source row is missing from it. Deciding INSERT
        // membership from that list drops the column from the statement and
        // ClickHouse substitutes the column DEFAULT (0 / '' / 1970-01-01)
        // instead of NULL -- silent divergence with matching row counts.
        //
        // The record's unfiltered SCHEMA is the correct authority for
        // membership, so it is passed alongside. A column absent from the
        // SCHEMA is genuinely not in this record (the pre-ALTER case, #1389)
        // and is still omitted.
        List<Field> schemaFields = schemaFieldsFor(record, modifiedFields);

        // The template is a function of the membership field list, the column
        // map and the database name (everything else is this grouper's own
        // state or the connector configuration), so it is built once per such
        // key per batch and reused -- the same SQL text and the same
        // parameter-index map object -- for every later record with that key
        // (Spec 04.06 section 3.1). Building it per row was half of the whole
        // grouping cost of a 10,000-row batch.
        TemplateKey templateKey = new TemplateKey(
                schemaFields != null ? schemaFields : modifiedFields,
                columnNameToDataTypeMap, record.getDatabase());
        MutablePair<String, Map<String, Integer>> response = templateMemo.get(templateKey);
        if (response == null) {
            // A bare ReplacingMergeTree(ver) has a resolved version column
            // and no delete column. The engine never reads is_deleted or _sign,
            // so those names are plain columns for it: they are not
            // connector-managed, and the configured default is not adopted as
            // its delete column. Replication history keeps the historical
            // behaviour (its own tables are ReplacingMergeTree(_version, is_deleted)).
            boolean replicationHistory = config.getBoolean(
                    ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString());
            boolean bareReplacingMergeTree = versionColumn != null && deleteColumn == null;
            boolean nameGuessedFlagsManaged = replicationHistory || !bareReplacingMergeTree;
            // The table's resolved delete column when the writer knows it
            // (new-style RMT: read from the engine clause), else the configured
            // name where the historical behaviour applies, else none.
            String effectiveDeleteColumn = deleteColumn != null && !deleteColumn.isEmpty()
                    ? deleteColumn
                    : nameGuessedFlagsManaged
                    ? config.getString(
                            ClickHouseSinkConnectorConfigVariables
                                    .REPLACING_MERGE_TREE_DELETE_COLUMN.toString())
                    : null;
            response = new QueryFormatter().getInsertQueryUsingInputFunction(
                        tableName, modifiedFields, columnNameToDataTypeMap,
                        config.getBoolean(
                                ClickHouseSinkConnectorConfigVariables.STORE_KAFKA_METADATA
                                        .toString()),
                        config.getBoolean(
                                ClickHouseSinkConnectorConfigVariables.STORE_RAW_DATA
                                        .toString()),
                        config.getString(
                                ClickHouseSinkConnectorConfigVariables.STORE_RAW_DATA_COLUMN
                                        .toString()),
                        record.getDatabase(),
                        effectiveDeleteColumn,
                        schemaFields, versionColumn, signColumn, nameGuessedFlagsManaged);
            if (response != null && response.getKey() != null && response.getValue() != null) {
                templateMemo.put(templateKey, response);
            }
        }

        if (response == null || response.getKey() == null || response.getValue() == null) {
            throw new IllegalStateException(String.format(
                    "No INSERT template could be built for %s on table %s (query or parameter "
                            + "map empty). Refusing to drop the record (Spec 04.01 section 3.3).",
                    describe(record), tableName));
        }
        String insertQueryTemplate = response.getKey();

        // The key carries the column map the template was built from, so the
        // executor binds the segment with THAT map (Spec 04.03 section 3.5).
        // It may differ from the writer's cached map the caller passed in:
        // refreshIfRecordHasUnknownColumn or schema evolution can replace the
        // map mid-batch, and binding a template built from the fresh map with
        // the stale one leaves the new column's placeholder unbound.
        MutablePair<String, Map<String, Integer>> mp = new InsertTemplate(
                insertQueryTemplate, response.getValue(), columnNameToDataTypeMap);

        if (!queryToRecordsMap.containsKey(mp)) {
            List<ClickHouseStruct> newList = new ArrayList<>();
            newList.add(record);
            queryToRecordsMap.put(mp, newList);
        } else {
            List<ClickHouseStruct> recordsList = queryToRecordsMap.get(mp);
            recordsList.add(record);
            queryToRecordsMap.put(mp, recordsList);
        }
    }

    /**
     * Reports a source column that ClickHouse defines as ALIAS (spec 08.04 section 3.1).
     * ClickHouse computes such a column and never stores it, so the source's value for it is
     * not replicated. This is a real divergence, not a stale cache, so it is WARNed once per
     * table, column and table version (a DDL re-arms it), and the WARN names the expression
     * ClickHouse computes.
     *
     * @param fullyQualifiedTableName the database-qualified table.
     * @param column                  the ALIAS column the source carries.
     * @param expression              the ALIAS expression, or null when it could not be read.
     * @return true when this call wrote the WARN, false when the namesake was already reported.
     */
    static boolean warnAliasNamesake(String fullyQualifiedTableName, String column, String expression) {
        // Reported once per table, column AND table version: a DDL that
        // invalidates the table replaces the entry, so the WARN re-arms for the
        // new shape while the column set stays scoped to the current version.
        long version = CacheInvalidationManager.getInstance().getVersion(fullyQualifiedTableName);
        AliasNamesakesReported reported = ALIAS_NAMESAKES_REPORTED.compute(fullyQualifiedTableName,
                (table, previous) -> previous != null && previous.version == version
                        ? previous
                        : new AliasNamesakesReported(version));
        if (!reported.columns.add(column)) {
            return false;
        }
        log.warn("Column '{}' of {} is an ALIAS in ClickHouse ({}), so ClickHouse computes it and the "
                        + "source's value for it is NOT replicated: the record's value is ignored. "
                        + "Logged once per table and column.",
                column, fullyQualifiedTableName, expression != null ? expression : "expression unknown");
        return true;
    }

    /**
     * Re-reads the table's column map from ClickHouse when the incoming record
     * carries a column the cached map does not contain.
     *
     * <p>The record's schema is a witness of the source table's shape at the
     * moment the event was captured. A column present there but missing from
     * the cached ClickHouse column map means the cache predates a schema change
     * -- the DDL either has not been seen by this instance, was applied out of
     * band, or was seen but not matched to this table. Whatever the reason, the
     * cache is behind the source and building an INSERT from it drops that
     * column's value with no error and no row-count change.</p>
     *
     * <p>Only connector-managed columns are excluded from the comparison; they
     * are populated by the connector and never appear in the ClickHouse table
     * under a source-record name.</p>
     *
     * <p>Returns {@code null} when no unknown field remains (the common case,
     * costing one set lookup per column). A fresh map resolves one field;
     * the caller must recheck every remaining field before building an INSERT.
     * An unreadable catalog throws {@code StaleSchemaCacheException}; a source
     * column that cannot be stored throws {@code MissingTargetColumnException}.
     * Neither failure may be memoised as a consistent schema.</p>
     *
     * @param record           the CDC record whose schema is the witness.
     * @param cached           the currently cached column-to-type map.
     * @param tableName        the ClickHouse table name.
     * @param databaseName     the ClickHouse database name.
     * @param connection       the ClickHouse connection to re-read with.
     * @param config           the connector configuration.
     * @return a freshly read column map, or null to keep the cached one.
     */
    private Map<String, String> refreshIfRecordHasUnknownColumn(
            ClickHouseStruct record, Map<String, String> cached,
            String tableName, String databaseName, Connection connection,
            ClickHouseSinkConnectorConfig config) {

        if (cached == null || cached.isEmpty() || connection == null) {
            return null;
        }

        Struct struct = record.getAfterStruct() != null
                ? record.getAfterStruct() : record.getBeforeStruct();
        if (struct == null || struct.schema() == null) {
            return null;
        }

        Set<String> known = new HashSet<>();
        for (String column : cached.keySet()) {
            if (column != null) {
                known.add(column.toLowerCase());
            }
        }

        String fullyQualifiedTableName = databaseName + "." + tableName;
        CacheInvalidationManager invalidation = CacheInvalidationManager.getInstance();

        String unknown = null;
        for (Field field : struct.schema().fields()) {
            if (field == null || field.name() == null) {
                continue;
            }
            if (known.contains(field.name().toLowerCase())) {
                continue;
            }
            // A column already proven absent by a fresh read is not evidence of
            // staleness: ClickHouse owns it (MATERIALIZED / ALIAS) and no
            // re-read will ever produce it. Skipping it here is what keeps the
            // probe at one metadata query per column per DDL generation rather
            // than one per record.
            if (invalidation.isColumnProvenAbsent(
                    fullyQualifiedTableName, field.name())) {
                continue;
            }
            unknown = field.name();
            break;
        }
        if (unknown == null) {
            return null;
        }

        // DEBUG, not WARN: the probe only asks whether the cache is stale. The re-read decides it, and
        // an ALIAS or MATERIALIZED column is a legitimate miss that the re-read reports as such.
        log.debug("Cached schema for {}.{} does not contain column '{}' carried by the "
                        + "incoming record. Re-reading table metadata before building the INSERT.",
                databaseName, tableName, unknown);
        try {
            Map<String, String> fresh = new DBMetadata(config)
                    .getColumnsDataTypesForTable(tableName, connection, databaseName);
            if (fresh != null && !fresh.isEmpty()) {
                if (containsColumn(fresh, unknown)) {
                    // The re-read resolved the staleness. Bump the shared
                    // version so every other cached writer for this table
                    // rebuilds too, rather than each one rediscovering the
                    // staleness independently on its own next batch.
                    log.info("Column '{}' of {} was missing from the cached schema and is present in "
                                    + "ClickHouse; the cached schema for the table is refreshed.",
                            unknown, fullyQualifiedTableName);
                    invalidation.invalidateTable(fullyQualifiedTableName);
                    return fresh;
                }
                // The re-read did NOT produce the column. Either ClickHouse
                // owns it (ALIAS / MATERIALIZED -- getColumnsDataTypesForTable
                // excludes both, because binding either makes ClickHouse
                // reject the INSERT), or the replica simply does not have it.
                // Its default_kind tells the three cases apart, and they are
                // NOT equivalent (Spec 08.04 section 3.1).
                //
                // The STRICT probe: a kind of null means the catalog answered
                // "no such column". A catalog that could not answer throws, and
                // that throw is not a missing column -- it is caught below and
                // turned into a retriable StaleSchemaCacheException, so a
                // metadata outage can never be reported as a permanent,
                // operator-owned defect (Spec 08.04 section 3.1).
                String kind = new DBMetadata(config).getColumnDefaultKindOrThrow(
                        tableName, databaseName, unknown, connection);

                if ("ALIAS".equalsIgnoreCase(kind)) {
                    // Not stored at all: computed at query time from other
                    // columns, so there is no stored value that can disagree
                    // with the source and nothing to enforce. Record the proof
                    // so the metadata read is not repeated for EVERY record --
                    // without it the invalidateTable() above would make every
                    // cached writer rebuild on its next batch, producing an
                    // unbounded system.columns query storm for as long as the
                    // table keeps receiving traffic. This is the ONLY kind
                    // that is ever proven absent.
                    // The source's value is not replicated, so the divergence is reported (loud), once per
                    // table and column; nothing is enforced because no stored value exists.
                    String expression = new DBMetadata(config).getColumnDefaultExpression(
                            tableName, databaseName, unknown, connection);
                    warnAliasNamesake(fullyQualifiedTableName, unknown, expression);
                    invalidation.markColumnProvenAbsent(fullyQualifiedTableName, unknown);
                    return fresh;
                }

                if ("MATERIALIZED".equalsIgnoreCase(kind)) {
                    // Stored, computed by ClickHouse: when the source also
                    // supplies the column the replica silently holds
                    // ClickHouse's derived value instead of the source's. That
                    // is a real divergence, and the ClickHouse definition is
                    // what is wrong -- so it is corrected here rather than
                    // merely reported.
                    //
                    // One conversion per table at a time: workers that saw the
                    // same MATERIALIZED column wait here, and each re-reads
                    // the kind under the lock, so only the first issues the
                    // ALTER and the rest find the column already writable
                    // (Spec 08.04 section 3.4).
                    //
                    // The enforcement is transient-aware: a catalog probe or an
                    // ALTER that did not answer throws SQLException out of it,
                    // and the outer catch turns that into a retriable
                    // StaleSchemaCacheException. Only a positive, deterministic
                    // refusal returns false (Spec 08.04 section 3.3).
                    boolean writable = false;
                    synchronized (enforcementLock(fullyQualifiedTableName)) {
                        writable = enforceSourceColumnIsWritable(unknown, tableName,
                                databaseName, fullyQualifiedTableName, connection,
                                config);
                    }
                    if (writable) {
                        // The column is writable now. Re-read so this batch
                        // binds the source value, and bump the version so
                        // every other cached writer picks up the corrected
                        // schema. Do NOT record a proven-absent entry: the
                        // column is no longer absent, and caching that would
                        // suppress the very write the enforcement just enabled.
                        Map<String, String> enforced = new DBMetadata(config)
                                .getColumnsDataTypesForTable(tableName, connection,
                                        databaseName);
                        if (enforced != null && containsColumn(enforced, unknown)) {
                            invalidation.invalidateTable(fullyQualifiedTableName);
                            return enforced;
                        }
                        if (enforced == null || enforced.isEmpty()) {
                            // No column list at all: the read did not answer,
                            // so whether the conversion took effect is unknown.
                            // Failing as a missing column would claim a
                            // deterministic defect on no evidence.
                            throw new StaleSchemaCacheException(String.format(
                                    "The column list of %s.%s came back empty right after "
                                            + "converting column '%s' to DEFAULT, so the effect of "
                                            + "the conversion cannot be confirmed. The batch is "
                                            + "failed and retried against freshly read metadata.",
                                    databaseName, tableName, unknown));
                        }
                    }
                    // The conversion was refused deterministically -- the
                    // declared type or expression is positively absent, the
                    // DDL failed with a FATAL error, or the column read back
                    // as something other than DEFAULT -- or the non-empty
                    // re-read still lacks the column. Reporting is the
                    // fallback when enforcement fails, but reporting AND
                    // continuing is not: building the INSERT from the stale
                    // map writes the row with ClickHouse's computed value in
                    // place of the source's and advances the offset past it --
                    // the same silent divergence as a missing column, and
                    // marking it proven-absent would repeat that for every
                    // later record. Fail the batch instead, naming the
                    // remediation (Spec 08.04 section 3.3).
                    throw new MissingTargetColumnException(String.format(
                            "Column '%s' is carried by the source record but is MATERIALIZED "
                                    + "in ClickHouse table %s.%s, so the source value cannot be "
                                    + "stored, and the automatic conversion (ALTER TABLE `%s`.`%s` "
                                    + "MODIFY COLUMN `%s` <type> DEFAULT <expression>) did not "
                                    + "make it writable. Redefine the column as DEFAULT over the "
                                    + "same expression, or grant the connector ALTER TABLE on "
                                    + "this table. Writing the row without the source value would "
                                    + "silently diverge with row counts intact; failing the batch "
                                    + "instead.",
                            unknown, databaseName, tableName, databaseName, tableName, unknown));
                }

                if (isWritableKind(kind)) {
                    // A stored column the connector can write (DEFAULT, or an
                    // ordinary column), yet the writable map read a moment ago
                    // lacked it: that read raced a concurrent change -- most
                    // often another worker converting the same MATERIALIZED
                    // column to DEFAULT between the map read and this kind
                    // read. The column is not absent, so re-read the map once
                    // and use it, exactly as the conversion's success path
                    // does. Only if it is still missing does the loud failure
                    // below apply (Spec 08.04 section 3.4).
                    Map<String, String> reread = new DBMetadata(config)
                            .getColumnsDataTypesForTable(tableName, connection, databaseName);
                    if (reread != null && containsColumn(reread, unknown)) {
                        log.info("Column '{}' on {} is writable (default_kind '{}') but was missing "
                                        + "from the column map read just before; the table changed "
                                        + "concurrently. Using the re-read column map.",
                                unknown, fullyQualifiedTableName, kind);
                        invalidation.invalidateTable(fullyQualifiedTableName);
                        return reread;
                    }
                    if (reread == null || reread.isEmpty()) {
                        // An empty re-read is not an answer: it does not show
                        // that the column is absent. Failing as a missing
                        // column here would name a deterministic defect on no
                        // evidence, so the batch is retried instead.
                        invalidation.invalidateTable(fullyQualifiedTableName);
                        throw new StaleSchemaCacheException(String.format(
                                "Column '%s' of %s.%s reads as writable (default_kind '%s') but "
                                        + "the re-read column list came back empty, so whether the "
                                        + "column is present cannot be determined. The batch is "
                                        + "failed and retried against freshly read metadata.",
                                unknown, databaseName, tableName, kind));
                    }
                }

                // Neither ALIAS nor MATERIALIZED: the column does not exist in
                // the replica (no system.columns row, or a row the writable
                // map still lacks). A column that exists in the source but not
                // in ClickHouse means the ClickHouse side is incomplete, and
                // the fix is on the ClickHouse side -- never a log line only.
                // Omitting it from the INSERT writes the row with the source
                // value silently lost, row counts intact, and marking it
                // proven-absent repeats that for every later record. Neither
                // is acceptable: add the column when allowed, otherwise fail
                // the batch loudly (Spec 08.04 section 3.3).
                boolean evolve = config.getBoolean(
                        ClickHouseSinkConnectorConfigVariables.ENABLE_SCHEMA_EVOLUTION.toString());
                if (evolve) {
                    log.warn("Column '{}' carried by the record does not exist in {} "
                                    + "(default_kind {}). schema.evolution is enabled, so it is "
                                    + "being added with ALTER TABLE ... ADD COLUMN before this "
                                    + "batch is written.",
                            unknown, fullyQualifiedTableName,
                            kind == null ? "not found" : "'" + kind + "'");
                    // The failure -- if any -- is kept for the verdict below:
                    // a timeout or a busy server may leave the column in place
                    // on a later attempt, while an ACCESS_DENIED will not.
                    Exception alterFailure = null;
                    try {
                        new ClickHouseAlterTable().alterTable(struct.schema().fields(),
                                tableName, connection, fresh, config);
                    } catch (Exception e) {
                        alterFailure = e;
                        log.error("ALTER TABLE ... ADD COLUMN for '{}' on {} failed",
                                unknown, fullyQualifiedTableName, e);
                    }
                    // The re-read is outside the catch above. A read that fails is
                    // a metadata failure (Spec 08.06 section 3.5), not evidence that
                    // the ADD COLUMN did not take: it must not be reported as a
                    // missing column. The outer handler of this method turns it
                    // into a retriable StaleSchemaCacheException.
                    Map<String, String> added = new DBMetadata(config)
                            .getColumnsDataTypesForTable(tableName, connection,
                                    databaseName);
                    if (added != null && containsColumn(added, unknown)) {
                        invalidation.invalidateTable(fullyQualifiedTableName);
                        return added;
                    }
                    if (added == null || added.isEmpty()) {
                        // No column list at all: the read did not answer, so it
                        // is no evidence about the column or about the ALTER.
                        throw new StaleSchemaCacheException(String.format(
                                "The column list of %s.%s came back empty after the automatic "
                                        + "ALTER TABLE ... ADD COLUMN for column '%s', so whether "
                                        + "the column now exists cannot be determined. The batch "
                                        + "is failed and retried against freshly read metadata.",
                                databaseName, tableName, unknown));
                    }
                    if (alterFailure != null
                            && ClickHouseErrorClassifier.classify(alterFailure)
                            != ClickHouseErrorClassifier.ErrorCategory.FATAL) {
                        // The ALTER did not answer and the column is still
                        // missing. A transient cause (a timeout, a busy server,
                        // a dropped connection) may well let the same statement
                        // through on the next attempt, so the batch is retried
                        // rather than reported as an unfixable column.
                        invalidation.invalidateTable(fullyQualifiedTableName);
                        throw new StaleSchemaCacheException(String.format(
                                "The automatic ALTER TABLE ... ADD COLUMN for column '%s' of %s.%s "
                                        + "failed with a non-fatal error, so whether the column now "
                                        + "exists is unknown. The batch is failed and retried "
                                        + "against freshly read metadata.",
                                unknown, databaseName, tableName), alterFailure);
                    }
                    // The re-read answered, the column is still absent, and the
                    // ALTER either succeeded or was refused deterministically:
                    // no further attempt of this batch can change the outcome.
                    throw new MissingTargetColumnException(String.format(
                            "Column '%s' is carried by the source record but does not exist in "
                                    + "ClickHouse table %s.%s (default_kind %s). Writing the row "
                                    + "without it would silently drop the source value with row "
                                    + "counts intact. The automatic ALTER TABLE ... ADD COLUMN "
                                    + "did not produce a writable column; add it to the ClickHouse "
                                    + "table. Failing the batch instead.",
                            unknown, databaseName, tableName,
                            kind == null ? "not found" : "'" + kind + "'"), alterFailure);
                }
                // schema.evolution is off, and the kind read positively answered
                // that the column is not there (no system.columns row, or a
                // writable kind whose re-read above still lacked it).
                throw new MissingTargetColumnException(String.format(
                        "Column '%s' is carried by the source record but does not exist in "
                                + "ClickHouse table %s.%s (default_kind %s). Writing the row without "
                                + "it would silently drop the source value with row counts intact. %s "
                                + "Failing the batch instead.",
                        unknown, databaseName, tableName,
                        kind == null ? "not found" : "'" + kind + "'",
                        "Set " + ClickHouseSinkConnectorConfigVariables
                                .ENABLE_SCHEMA_EVOLUTION + "=true to let the connector add "
                                + "it, or add the column to the ClickHouse table."));
            }
            // An empty re-read is not an answer: it does not show that the
            // column is absent or present. Keeping the cached map here would
            // let the verdict be memoised against a map nothing confirmed.
            // Invalidate and fail the batch with a retriable cause (spec 04.06
            // and spec 08.06 section 3.1).
            invalidation.invalidateTable(fullyQualifiedTableName);
            throw new StaleSchemaCacheException(String.format(
                    "Re-read of %s.%s returned no columns while the record carries column '%s', "
                            + "which the cached schema lacks. The batch is failed and retried "
                            + "against freshly read metadata.",
                    databaseName, tableName, unknown));
        } catch (MissingTargetColumnException e) {
            // Deliberately loud: this is the outcome, not a metadata failure.
            throw e;
        } catch (StaleSchemaCacheException e) {
            throw e;
        } catch (Exception e) {
            // The read or the classification failed, so the cached map is
            // neither confirmed nor refuted. Invalidate and fail the batch with
            // a retriable cause attached, rather than binding from the stale map.
            invalidation.invalidateTable(fullyQualifiedTableName);
            throw new StaleSchemaCacheException(String.format(
                    "Could not re-read the column list of %s.%s to bind column '%s', which the "
                            + "cached schema lacks. The batch is failed and retried against "
                            + "freshly read metadata.",
                    databaseName, tableName, unknown), e);
        }
    }

    /**
     * Makes ClickHouse able to store a source column that its current
     * definition refuses, and reports when it cannot.
     *
     * <p>The connector replicates a source database into ClickHouse: the
     * source is the authority on what the data is, and this connector is what
     * ENFORCES that on the replica. So when the ClickHouse side is in a shape
     * that prevents the source value from being stored, the answer is to
     * change the ClickHouse side -- not to note the problem and move on.</p>
     *
     * <p>Called only for a column whose {@code default_kind} the caller has
     * already read as MATERIALIZED (an ALIAS is ignored by the caller, and a
     * column that does not exist is added or fails the batch there). The kind
     * is re-read here so the DDL is never issued against a definition that
     * changed in between.</p>
     *
     * <ul>
     *   <li><b>ALIAS</b> -- not stored at all. The column is computed at
     *       query time from other columns, so there is no stored value that
     *       can disagree with the source and nothing to enforce. Logged at
     *       debug; returns false.</li>
     *   <li><b>MATERIALIZED</b> -- stored, and computed by ClickHouse. The
     *       source sends a value and the replica keeps a DIFFERENT one,
     *       silently: no error, no failed batch, identical row counts, so
     *       only a value-level checksum would ever reveal it. The
     *       MATERIALIZED definition is what is wrong, so the column is
     *       converted to DEFAULT over the same expression with
     *       {@code ALTER TABLE ... MODIFY COLUMN <col> <type> DEFAULT
     *       <expr>}. The source value now lands as sent, and the replica
     *       still derives the column whenever the connector omits it.
     *       Returns true on success.</li>
     *   <li><b>unknown</b> -- the catalog could not answer, so there is nothing
     *       safe to alter. The {@link SQLException} propagates: the outcome is
     *       undetermined, and the caller retries the batch rather than
     *       reporting a column it never proved missing.</li>
     * </ul>
     *
     * <p><b>Enforcement fixes the write path forward, not history.</b> Rows
     * written while the column was MATERIALIZED still hold ClickHouse's
     * computed values. Those are reconciled by a backfill of the affected
     * range, and the log says so explicitly so the remaining work is visible
     * rather than assumed done.</p>
     *
     * <p>The DDL is metadata-only: {@code MODIFY COLUMN} restating the same
     * type does not rewrite existing parts, so it neither blocks nor costs
     * I/O. It runs on the same path and privilege the connector already uses
     * for schema evolution ({@code ClickHouseAlterTable}).</p>
     *
     * <p>Converting to DEFAULT rather than to a bare column is what keeps
     * the change safe to apply automatically. A bare column would stop the
     * replica deriving the value at all, so any row the connector writes
     * without that column would store a type zero -- trading a divergence
     * for a data-loss path. DEFAULT preserves the derivation and merely
     * lets the source override it.</p>
     *
     * @param columnName              the source column that cannot be written.
     * @param tableName               the ClickHouse table name.
     * @param databaseName            the ClickHouse database name.
     * @param fullyQualifiedTableName "database.table", for log messages.
     * @param connection              connection used to read metadata and
     *                                issue the DDL.
     * @param config                  the connector configuration.
     * <p>A kind that is already writable ({@code DEFAULT} or an ordinary
     * column) means another worker converted the column after the caller read
     * MATERIALIZED; no ALTER is issued and true is returned so the caller
     * re-reads the map. The caller holds {@link #enforcementLock} for the
     * table around this call.</p>
     *
     * @return true when the column is now writable and the caller should
     *         re-read the schema; false when the conversion was refused
     *         deterministically and the caller must fail the batch.
     * @throws SQLException when an outcome is undetermined -- a catalog probe
     *         failed, or the ALTER failed with a non-fatal error. The caller
     *         retries the batch against fresh metadata; the column is NOT
     *         reported as missing on this evidence.
     */
    private boolean enforceSourceColumnIsWritable(
            String columnName, String tableName, String databaseName,
            String fullyQualifiedTableName, Connection connection,
            ClickHouseSinkConnectorConfig config) throws SQLException {

        DBMetadata metadata = new DBMetadata(config);
        String kind = metadata.getColumnDefaultKindOrThrow(
                tableName, databaseName, columnName, connection);

        if ("ALIAS".equalsIgnoreCase(kind)) {
            log.debug("Column '{}' is an ALIAS on {} and is not stored, so no stored "
                            + "value can disagree with the source and there is nothing "
                            + "to enforce. The record's value for it is ignored.",
                    columnName, fullyQualifiedTableName);
            return false;
        }

        if ("MATERIALIZED".equalsIgnoreCase(kind)) {
            String columnType = metadata.getColumnTypeOrThrow(
                    tableName, databaseName, columnName, connection);
            if (columnType == null || columnType.isEmpty()) {
                // The catalog answered: the column has no readable declared
                // type, so no faithful MODIFY COLUMN can be built from it.
                log.warn("SOURCE VALUE SHADOWED: {} defines column '{}' as MATERIALIZED, "
                                + "so ClickHouse stores its own computed value and the "
                                + "source's value is never written -- but the column's "
                                + "declared type could not be read, so the definition "
                                + "cannot be corrected automatically. Redefine '{}' as "
                                + "DEFAULT over the same expression so the replicated "
                                + "value is stored.",
                        fullyQualifiedTableName, columnName, columnName);
                return false;
            }

            log.warn("SOURCE VALUE SHADOWED: {} defines column '{}' as MATERIALIZED, so "
                            + "ClickHouse has been storing its own computed value instead "
                            + "of the source's. The source is the authority for replicated "
                            + "data, so the ClickHouse definition is being corrected: "
                            + "converting '{}' ({}) from MATERIALIZED to DEFAULT over the "
                            + "same expression, so the replicated value is stored from now "
                            + "on and the column is still derived when the connector omits "
                            + "it.",
                    fullyQualifiedTableName, columnName, columnName, columnType);

            if (metadata.makeColumnWritableOrThrow(tableName, databaseName, columnName,
                    columnType, connection)) {
                log.warn("ENFORCED: '{}' on {} now stores the source value. Rows written "
                                + "BEFORE this point still hold ClickHouse's computed "
                                + "values -- backfill the affected range to bring the "
                                + "existing data into agreement with the source.",
                        columnName, fullyQualifiedTableName);
                return true;
            }
            return false;
        }

        if (isWritableKind(kind)) {
            // Converted (or redefined as an ordinary column) since the caller
            // read MATERIALIZED -- typically by another worker that held the
            // enforcement lock first. The column is writable: tell the caller
            // to re-read the map rather than issue a second, identical ALTER.
            log.info("Column '{}' on {} is already writable (default_kind '{}'); it was "
                            + "converted concurrently, so no ALTER is issued here.",
                    columnName, fullyQualifiedTableName, kind);
            return true;
        }

        log.warn("Column '{}' on {} is no longer MATERIALIZED (default_kind now {}); nothing "
                        + "to convert. The caller decides how a missing column is handled.",
                columnName, fullyQualifiedTableName, kind == null ? "absent" : kind);
        return false;
    }

    /**
     * Whether a {@code default_kind} names a stored column the connector can
     * write: {@code DEFAULT}, or an ordinary column (empty kind). Null -- no
     * row, or the kind could not be read -- is not writable.
     */
    private static boolean isWritableKind(String kind) {
        return kind != null && (kind.isEmpty() || "DEFAULT".equalsIgnoreCase(kind));
    }

    /**
     * Per-table lock serialising the MATERIALIZED to DEFAULT conversion
     * (Spec 08.04 section 3.4), so N workers that see the same column at once
     * issue one ALTER instead of N. One lock object per fully qualified table
     * name, never shared between tables; the map is bounded by the number of
     * replicated tables, like the writer cache.
     */
    private static Object enforcementLock(String fullyQualifiedTableName) {
        return ENFORCEMENT_LOCKS.computeIfAbsent(fullyQualifiedTableName, k -> new Object());
    }

    /**
     * Case-insensitive membership test against a column map's key set.
     *
     * <p>The cached map is compared case-insensitively everywhere else in this
     * class, so the post-re-read check must be too -- otherwise a column whose
     * ClickHouse casing differs from the source's would be judged still-missing
     * and marked proven-absent even though the re-read did resolve it.</p>
     *
     * @param columns    the column map to search.
     * @param columnName the column name to look for.
     * @return true when the map contains the column under any casing.
     */
    private boolean containsColumn(Map<String, String> columns, String columnName) {
        if (columns == null || columnName == null) {
            return false;
        }
        for (String column : columns.keySet()) {
            if (column != null && column.equalsIgnoreCase(columnName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the unfiltered schema fields of whichever image
     * {@code modifiedFields} was derived from.
     *
     * <p>The caller passes either {@code getBeforeModifiedFields()} or
     * {@code getAfterModifiedFields()}, both of which are value-filtered copies
     * of their struct's schema. Identity comparison picks the matching struct,
     * so the before-image is never resolved against the after-image's schema
     * (they differ for an UPDATE that changes which columns are NULL).</p>
     *
     * <p>Returns null when the originating struct cannot be identified, which
     * makes {@code getInsertQueryUsingInputFunction} fall back to the
     * value-filtered list -- the previous behaviour.</p>
     *
     * @param record         the CDC record carrying the before/after structs.
     * @param modifiedFields the value-filtered list handed to this call.
     * @return the corresponding struct's full schema fields, or null.
     */
    private List<Field> schemaFieldsFor(ClickHouseStruct record,
                                        List<Field> modifiedFields) {
        if (record == null || modifiedFields == null) {
            return null;
        }
        if (modifiedFields == record.getAfterModifiedFields()
                && record.getAfterStruct() != null) {
            return record.getAfterStruct().schema().fields();
        }
        if (modifiedFields == record.getBeforeModifiedFields()
                && record.getBeforeStruct() != null) {
            return record.getBeforeStruct().schema().fields();
        }
        return null;
    }

    /**
     * Updates the map of TopicPartition to offset (max).
     * <p>
     * This function updates the offset map with the highest offset for a given
     * topic and partition.
     * </p>
     *
     * @param offsetToPartitionMap map from TopicPartition to offset.
     * @param partition            partition number.
     * @param topic                topic name.
     * @param offset               current record offset.
     */
    private void updatePartitionOffsetMap(
            Map<TopicPartition, Long> offsetToPartitionMap, int partition,
            String topic, long offset) {

        TopicPartition tp = new TopicPartition(topic, partition);

        // Check if record exists.
        if (!offsetToPartitionMap.containsKey(tp)) {
            // Record does not exist.
            offsetToPartitionMap.put(tp, offset);
        } else {
            // Record exists. Update only if the current offset
            // is greater than the offset stored.
            long storedOffset = offsetToPartitionMap.get(tp);
            if (offset > storedOffset) {
                offsetToPartitionMap.put(tp, offset);
            }
        }
    }
}
