package com.altinity.clickhouse.sink.connector.db.operations;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.common.TimeZoneResolver;
import com.altinity.clickhouse.sink.connector.config.ColumnTypeOverrideConfig;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseDataTypeMapper;
import com.clickhouse.data.ClickHouseDataType;
import io.debezium.data.VariableScaleDecimal;
import io.debezium.data.geometry.Geometry;
import io.debezium.time.MicroTimestamp;
import io.debezium.time.NanoTimestamp;
import io.debezium.time.Timestamp;
import io.debezium.time.ZonedTimestamp;
import org.apache.kafka.connect.data.Field;
import org.apache.kafka.connect.data.Schema;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static com.altinity.clickhouse.sink.connector.db.ClickHouseDbConstants.VERSION_COLUMN;
import static com.altinity.clickhouse.sink.connector.db.ClickHouseDbConstants.SIGN_COLUMN;

import static com.altinity.clickhouse.sink.connector.config.DefaultColumnDataTypeMappingConfig.loadDefaultColumnDataTypeMapping;

/**
 * Provides base operations to handle ClickHouse table creation and data-type
 * mapping. This class contains logic to map Kafka Connect {@link Schema}
 * fields to ClickHouse data types.
 */
public class ClickHouseTableOperationsBase {

    /**
     * The schema parameter key for scale.
     */
    public static final String SCALE = ClickHouseDataTypeMapper.CONNECT_DECIMAL_SCALE_PARAM;

    /**
     * The schema parameter key for precision in decimal types.
     */
    public static final String PRECISION = ClickHouseDataTypeMapper.CONNECT_DECIMAL_PRECISION_PARAM;

    /**
     * String constant for Decimal(64,18) type used by variable scale decimals.
     */
    private static final String DECIMAL_64_18 = "Decimal(64,18)";

    /**
     * The zone an auto-created DateTime64 column declares: the configured clickhouse.datetime.timezone, which is
     * mandatory and has no default. The connector writes instants, so the declared zone sets how the column
     * displays them. Existing columns keep the zone they declare; the startup cross-check logs a WARN for each one
     * that differs from the configured zone and never refuses startup for them.
     */
    static String declaredDateTime64Zone(ClickHouseSinkConnectorConfig config) {
        return TimeZoneResolver.clickHouseZone(config.getString(TimeZoneResolver.CLICKHOUSE_DATETIME_TIMEZONE)).getId();
    }

    /** DateTime64 precision declared for io.debezium.time.Timestamp without a propagated source type. */
    private static final int TIMESTAMP_DEFAULT_PRECISION = 3;

    /** DateTime64 precision declared for MicroTimestamp / ZonedTimestamp without a propagated source type. */
    private static final int MICRO_TIMESTAMP_DEFAULT_PRECISION = 6;

    /**
     * DateTime64 precision declared for NanoTimestamp without a propagated source type. The bind
     * renders nine fraction digits (Spec 07.10) and the DDL path declares
     * {@code DateTime64(9, ...)}, so a bare {@code DateTime64} (scale 3) here would drop six digits
     * silently -- and the range policy would then believe the column accepts scale 6.
     */
    private static final int NANO_TIMESTAMP_DEFAULT_PRECISION = 9;

    /**
     * Logger for this class.
     */
    private static final Logger log = LogManager.getLogger(
            ClickHouseTableOperationsBase.class.getName());

    /**
     * Tables already reported for an INT64 field without a propagated source
     * type (Spec 07.01 section 3.2): one ERROR per table per JVM.
     */
    static final Set<String> REPORTED_UNTYPED_INT64_TABLES = ConcurrentHashMap.newKeySet();

    /**
     * Default constructor.
     */
    public ClickHouseTableOperationsBase() {
        // No initialization needed here.
    }

    /**
     * Generates a mapping from column names to ClickHouse data types based on
     * a provided array of Kafka Connect {@link Field} objects. Handles special
     * cases like Decimal, DateTime64, and arrays.
     *
     * <p>This is the original method signature preserved for backward
     * compatibility. It delegates to the overloaded variant without
     * schema/table context, meaning {@link ColumnTypeOverrideConfig} direct
     * overrides will not be applied (they require table-qualified lookups).
     *
     * @param fields An array of {@link Field} representing schema fields.
     * @param config The connector configuration.
     * @return A map where the key is the column name and the value is the
     *         corresponding ClickHouse data type as a String.
     */
    public Map<String, String> getColumnNameToCHDataTypeMapping(Field[] fields, ClickHouseSinkConnectorConfig config) {
        return getColumnNameToCHDataTypeMapping(fields, config, null, null);
    }

    /**
     * Generates a mapping from column names to ClickHouse data types based on
     * a provided array of Kafka Connect {@link Field} objects. Handles special
     * cases like Decimal, DateTime64, and arrays.
     *
     * <p>When {@code schemaName} and {@code tableName} are provided, this
     * method also applies {@link ColumnTypeOverrideConfig} direct overrides
     * after the existing {@code default_column_datatype_mapping} logic. The
     * new {@code column_type_override.direct.*} config takes precedence over
     * the old {@code default_column_datatype_mapping.*} config.
     *
     * @param fields     An array of {@link Field} representing schema fields.
     * @param config     The connector configuration.
     * @param schemaName The source schema name (e.g. "public") for
     *                   table-qualified override lookups. May be null.
     * @param tableName  The source table name for table-qualified override
     *                   lookups. May be null.
     * @return A map where the key is the column name and the value is the
     *         corresponding ClickHouse data type as a String.
     */
    public Map<String, String> getColumnNameToCHDataTypeMapping(Field[] fields,
                                                                ClickHouseSinkConnectorConfig config,
                                                                String schemaName,
                                                                String tableName) {
        ClickHouseDataTypeMapper mapper = new ClickHouseDataTypeMapper();
        Map<String, String> columnToDataTypesMap = new HashMap<>();
        // INT64 fields with no logical name and no propagated source type: a
        // signed BIGINT and a BIGINT UNSIGNED are indistinguishable here, and
        // the latter's values >= 2^63 would be stored negative in the Int64
        // this path has to declare (Spec 07.01 section 3.2).
        List<String> untypedInt64Columns = new ArrayList<>();

        for (Field f : fields) {
            String colName = f.name();
            Schema.Type type = f.schema().type();
            String fieldSchemaName = f.schema().name();
            boolean isOptional = f.schema().isOptional();
            if (type == Schema.Type.INT64 && fieldSchemaName == null
                    && (f.schema().parameters() == null || !f.schema().parameters()
                    .containsKey(ClickHouseDataTypeMapper.DEBEZIUM_SOURCE_COLUMN_TYPE_PARAM))) {
                untypedInt64Columns.add(colName);
            }

            if (type == Schema.Type.ARRAY) {
                fieldSchemaName = f.schema().valueSchema().type().name();
                ClickHouseDataType dt = mapper.getClickHouseDataType(
                        f.schema().valueSchema().type(), null);
                columnToDataTypesMap.put(
                        colName,
                        "Array(" + dt.name() + ")"
                );
                continue;
            }

            // MySQL unsigned integers are promoted by Debezium to a signed
            // Kafka Connect type (e.g. INT UNSIGNED -> INT64, SMALLINT UNSIGNED
            // -> INT32), which loses the unsigned range and is ambiguous. When
            // the original source column type is propagated, map it to the
            // matching ClickHouse UInt type so this path agrees with the DDL
            // parser path. Falls back to the signed mapping when the source
            // type is not available.
            if (f.schema().parameters() != null) {
                String sourceColumnType = f.schema().parameters().get(
                        ClickHouseDataTypeMapper.DEBEZIUM_SOURCE_COLUMN_TYPE_PARAM);
                String unsignedType = ClickHouseDataTypeMapper
                        .getUnsignedClickHouseType(sourceColumnType);
                if (unsignedType != null) {
                    // Nullable when optional: this branch used to skip the
                    // wrap below, so ADD COLUMN declared a non-Nullable
                    // unsigned column for a nullable source column and the
                    // first NULL failed the batch (Spec 08.05 section 3.1.1).
                    columnToDataTypesMap.put(colName, isOptional
                            ? "Nullable(" + unsignedType + ")" : unsignedType);
                    continue;
                }
                // A signed TINYINT arrives as INT16; the DDL path declares Int8.
                String tinyIntType = ClickHouseDataTypeMapper.getSignedTinyIntType(sourceColumnType);
                if (tinyIntType != null) {
                    columnToDataTypesMap.put(colName, isOptional
                            ? "Nullable(" + tinyIntType + ")" : tinyIntType);
                    continue;
                }
                // The Debezium Geometry logical type covers every spatial type
                // except POINT, but ClickHouse Polygon holds only a polygon. A
                // LINESTRING / MULTI* / GEOMETRY column is typed String and
                // stored as WKB hex (Spec 07.06 section 3.1). Constant first, so an
                // unnamed schema does not dereference a null name.
                if (Geometry.LOGICAL_NAME.equalsIgnoreCase(fieldSchemaName)
                        && ClickHouseDataTypeMapper.isNonPolygonSpatialType(sourceColumnType)) {
                    columnToDataTypesMap.put(colName, isOptional
                            ? "Nullable(" + ClickHouseDataType.String.name() + ")"
                            : ClickHouseDataType.String.name());
                    continue;
                }
            }
            // Input:
            ClickHouseDataType dataType =
                    mapper.getClickHouseDataType(type, fieldSchemaName);

            if (dataType != null) {
                String chType;
                if (dataType == ClickHouseDataType.Decimal) {
                    // Get Scale, precision from parameters.
                    Map<String, String> params = f.schema().parameters();

                    // Postgres numeric data type has no scale/precision.
                    if (fieldSchemaName.equalsIgnoreCase(
                            VariableScaleDecimal.LOGICAL_NAME)) {
                        chType = DECIMAL_64_18;
                    } else {
                        // Decimal(p, s) from the parameters; a dimensionless
                        // DECIMAL is Decimal(10,0), as on the DDL path
                        // (Spec 08.05 section 3.1.1).
                        chType = ClickHouseDataTypeMapper.decimalType(params);
                    }
                } else if (dataType == ClickHouseDataType.DateTime64) {
                    // DATETIME(0..3) arrives as Timestamp, DATETIME(4..6) as
                    // MicroTimestamp, TIMESTAMP(p) as ZonedTimestamp. The
                    // declared precision is the source column's when the
                    // source type is propagated, else the widest the logical
                    // type carries (Spec 08.05 section 3.1.1).
                    int defaultPrecision = -1;
                    // Constant.equalsIgnoreCase(schema name), never the reverse: an
                    // INT64 field whose schema carries no logical name would throw NPE
                    // on the dereference.
                    if (f.schema().type() == Schema.INT64_SCHEMA.type()
                            && Timestamp.SCHEMA_NAME.equalsIgnoreCase(f.schema().name())) {
                        defaultPrecision = TIMESTAMP_DEFAULT_PRECISION;
                    } else if (
                            (f.schema().type() == Schema.INT64_SCHEMA.type()
                                    && MicroTimestamp.SCHEMA_NAME.equalsIgnoreCase(f.schema().name()))
                                    || (f.schema().type() == Schema.STRING_SCHEMA.type()
                                    && ZonedTimestamp.SCHEMA_NAME.equalsIgnoreCase(f.schema().name()))
                    ) {
                        defaultPrecision = MICRO_TIMESTAMP_DEFAULT_PRECISION;
                    } else if (f.schema().type() == Schema.INT64_SCHEMA.type()
                            && NanoTimestamp.SCHEMA_NAME.equalsIgnoreCase(f.schema().name())) {
                        defaultPrecision = NANO_TIMESTAMP_DEFAULT_PRECISION;
                    }
                    if (defaultPrecision < 0) {
                        chType = dataType.name();
                    } else {
                        int precision = ClickHouseDataTypeMapper.temporalPrecision(
                                f.schema().parameters(), defaultPrecision);
                        chType = "DateTime64(" + precision + ", '" + declaredDateTime64Zone(config) + "')";
                    }
                } else {
                    chType = dataType.name();
                }

                // Wrap the type in Nullable() if the source schema marks the
                // field as optional (i.e. nullable in PostgreSQL/MySQL) so that
                // auto-created tables and ALTER TABLE statements use the correct
                // Nullable type and can accept NULL values from CDC events.
                // ClickHouse does NOT support Nullable() around composite types
                // such as Array, Map, Tuple or the geo types (Point, Polygon,
                // ...), so those must be left as-is (canBeNullable).
                // System/engine columns (_version, _sign) must stay
                // non-nullable because ClickHouse requires them as bare integer
                // types for ReplacingMergeTree / CollapsingMergeTree engines.
                // A SOURCE column named is_deleted is an ordinary column (the
                // engine column is renamed _is_deleted by createTableSyntax,
                // Spec 08.05 section 3.1.1), so it is wrapped like any other.
                if (isOptional && ClickHouseDataTypeMapper.canBeNullable(chType)
                        && !colName.equals(VERSION_COLUMN)
                        && !colName.equals(SIGN_COLUMN)) {
                    chType = "Nullable(" + chType + ")";
                }
                columnToDataTypesMap.put(colName, chType);
            } else {
                log.error(" **** DATA TYPE MAPPING not found: TYPE:"
                        + type.getName() + "SCHEMA NAME:" + fieldSchemaName);
            }
        }

        if (!untypedInt64Columns.isEmpty()) {
            String tableLabel = (schemaName == null ? "" : schemaName + ".")
                    + (tableName == null ? "<unknown table>" : tableName);
            if (REPORTED_UNTYPED_INT64_TABLES.add(tableLabel)) {
                log.error("Table {}: column(s) {} arrive as INT64 without the source column type and are "
                                + "declared Int64. If any of them is a MySQL BIGINT UNSIGNED, values at or "
                                + "above 2^63 will be stored as NEGATIVE numbers. Set "
                                + "column.propagate.source.type=.* on the source connector so the column "
                                + "can be declared UInt64, or create the ClickHouse table by hand "
                                + "(Spec 07.01 section 3.2). Reported once per table.",
                        tableLabel, untypedInt64Columns);
            }
        }

        // Call the method to load the default column data type mapping.
        Map<String, String> defaultColumnDataTypeMap = loadDefaultColumnDataTypeMapping(config.originalsStrings());

        // Iterate over columnToDataTypesMap using entrySet for efficient access to keys and values
        for (Map.Entry<String, String> entry : columnToDataTypesMap.entrySet()) {
            String key = entry.getKey();  // Get the current key from columnToDataTypesMap
            // Check if defaultColumnDataTypeMap contains the key
            if (defaultColumnDataTypeMap.containsKey(key)) {
                // If defaultColumnDataTypeMap contains the key, update columnToDataTypesMap's value
                // with the corresponding value from defaultColumnDataTypeMap
                entry.setValue(defaultColumnDataTypeMap.get(key));
            }
        }

        // Apply column_type_override.direct.* overrides.
        // These take precedence over both the default mapper and
        // default_column_datatype_mapping.* when a match is found.
        if (schemaName != null && tableName != null) {
            ColumnTypeOverrideConfig overrideConfig =
                    ColumnTypeOverrideConfig.fromProperties(config.originalsStrings());
            if (overrideConfig.hasOverrides()) {
                for (Map.Entry<String, String> entry : columnToDataTypesMap.entrySet()) {
                    String columnName = entry.getKey();
                    Optional<String> directOverride =
                            overrideConfig.getDirectOverride(schemaName, tableName, columnName);
                    directOverride.ifPresent(overriddenType -> {
                        log.info("Applying column type override for {}.{}.{}: {} -> {}",
                                schemaName, tableName, columnName, entry.getValue(), overriddenType);
                        entry.setValue(overriddenType);
                    });
                }
            }
        }

        // Print the columnToDataTypesMap entries to verify the changes
        /*log.info("Updated columnToDataTypesMap:");
        for (Map.Entry<String, String> entry : columnToDataTypesMap.entrySet()) {
            log.info("Key: {}, Value: {}",entry.getKey(),entry.getValue());
        }*/

        return columnToDataTypesMap;
    }
}
