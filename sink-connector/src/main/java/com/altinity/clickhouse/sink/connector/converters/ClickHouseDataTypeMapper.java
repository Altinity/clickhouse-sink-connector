package com.altinity.clickhouse.sink.connector.converters;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.metadata.DataTypeRange;
import com.altinity.clickhouse.sink.connector.common.TimeZoneResolver;
import com.clickhouse.data.ClickHouseColumn;
import com.clickhouse.data.ClickHouseDataType;
import com.clickhouse.data.value.ClickHouseDoubleValue;
import com.clickhouse.data.value.ClickHouseGeoPointValue;
import com.clickhouse.data.value.ClickHouseGeoPolygonValue;
import com.altinity.clickhouse.sink.connector.db.batch.SpillingInsertStatement;
import com.google.common.io.BaseEncoding;
import io.debezium.data.*;
import io.debezium.data.Enum;
import io.debezium.data.EnumSet;
import io.debezium.data.geometry.Geometry;
import io.debezium.data.geometry.Point;
import io.debezium.time.*;
import io.debezium.time.Date;
import org.apache.commons.lang3.tuple.MutablePair;
import org.apache.kafka.connect.data.Decimal;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.Struct;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.io.ParseException;
import org.locationtech.jts.io.WKBReader;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ClickHouseDataTypeMapper provides functions to map Debezium or
 * Kafka Connect data types to ClickHouse data types, as well as
 * to convert values for insertion into a ClickHouse database.
 *
 * <p>The mappings are defined in a static map, correlating
 * {@code Schema.Type} and logical names to ClickHouseDataType
 * enumerations. The conversion method supports various Debezium
 * logical types (e.g., date/time, geometry, decimal).
 */
public class ClickHouseDataTypeMapper {

    private static final Logger log = LogManager.getLogger(ClickHouseDataTypeMapper.class);

    /**
     * Schema parameter key populated by Debezium (when source-type
     * propagation is enabled) with the original MySQL column type,
     * e.g. {@code "INT UNSIGNED"} or {@code "SMALLINT UNSIGNED"}.
     */
    public static final String DEBEZIUM_SOURCE_COLUMN_TYPE_PARAM =
            "__debezium.source.column.type";

    /**
     * Schema parameter populated by Debezium (with source-type propagation)
     * with the declared length of the source column -- for
     * {@code DATETIME(p)} / {@code TIMESTAMP(p)} the fractional-second
     * precision {@code p}; absent when the column declares none.
     */
    public static final String DEBEZIUM_SOURCE_COLUMN_LENGTH_PARAM =
            "__debezium.source.column.length";

    /** Kafka Connect {@code Decimal} schema parameter carrying the scale. */
    public static final String CONNECT_DECIMAL_SCALE_PARAM = "scale";

    /** Debezium's {@code Decimal} schema parameter carrying the precision. */
    public static final String CONNECT_DECIMAL_PRECISION_PARAM = "connect.decimal.precision";

    /** MySQL's own default precision for a dimensionless {@code DECIMAL}. */
    public static final int DEFAULT_DECIMAL_PRECISION = 10;

    /** Matches a parenthesised dimension such as the {@code (3)} in {@code datetime(3)}. */
    private static final Pattern DIMENSION = Pattern.compile("\\((\\d+)\\)");

    /**
     * The ClickHouse type for a propagated MySQL <em>signed</em> {@code TINYINT}
     * source type: {@code Int8}, as the DDL path declares. Debezium delivers
     * {@code TINYINT} as {@code INT16}, so without the source type the record
     * path can only declare {@code Int16} (Spec 08.05 section 3.1.1).
     *
     * @param mysqlSourceColumnType the value of {@link #DEBEZIUM_SOURCE_COLUMN_TYPE_PARAM}, may be null
     * @return {@code "Int8"} for a signed TINYINT, else null
     */
    public static String getSignedTinyIntType(String mysqlSourceColumnType) {
        if (mysqlSourceColumnType == null) {
            return null;
        }
        String normalized = mysqlSourceColumnType.trim().toLowerCase();
        if (normalized.contains("unsigned")) {
            return null;
        }
        return normalized.startsWith("tinyint") ? ClickHouseDataType.Int8.name() : null;
    }

    /**
     * The ClickHouse {@code Decimal(p, s)} for a Kafka Connect {@code Decimal}
     * field: {@code p} from {@code connect.decimal.precision}, {@code s} from
     * {@code scale}; a missing precision is {@code max(10, s)} and a missing
     * scale is {@code 0}, so a dimensionless MySQL {@code DECIMAL} is
     * {@code Decimal(10,0)} -- what MySQL defines and what the DDL path
     * declares (Spec 08.05 section 3.1.1).
     *
     * @param params the field schema parameters, may be null
     * @return the ClickHouse type string
     */
    public static String decimalType(Map<String, String> params) {
        int scale = 0;
        if (params != null && params.containsKey(CONNECT_DECIMAL_SCALE_PARAM)) {
            scale = parseIntSafe(params.get(CONNECT_DECIMAL_SCALE_PARAM), 0);
        }
        int precision = Math.max(DEFAULT_DECIMAL_PRECISION, scale);
        if (params != null && params.containsKey(CONNECT_DECIMAL_PRECISION_PARAM)) {
            precision = parseIntSafe(params.get(CONNECT_DECIMAL_PRECISION_PARAM), precision);
        }
        if (precision < scale) {
            precision = scale;
        }
        return "Decimal(" + precision + "," + scale + ")";
    }

    /**
     * The fractional-second precision to declare for a {@code DateTime64}
     * column from the record schema. With a propagated {@code DATETIME} /
     * {@code TIMESTAMP} source type the precision is the propagated column
     * length (0..6), or the {@code (p)} in the type text, or {@code 0} when
     * neither is present (a plain {@code DATETIME}); without a propagated
     * source type it is {@code defaultPrecision}, the widest the logical type
     * carries (Spec 08.05 section 3.1.1).
     *
     * @param params           the field schema parameters, may be null
     * @param defaultPrecision the precision to use without a propagated source type
     * @return the precision, 0..9
     */
    public static int temporalPrecision(Map<String, String> params, int defaultPrecision) {
        if (params == null) {
            return defaultPrecision;
        }
        String sourceType = params.get(DEBEZIUM_SOURCE_COLUMN_TYPE_PARAM);
        if (sourceType == null) {
            return defaultPrecision;
        }
        String normalized = sourceType.trim().toLowerCase();
        if (!(normalized.startsWith("datetime") || normalized.startsWith("timestamp"))) {
            return defaultPrecision;
        }
        String length = params.get(DEBEZIUM_SOURCE_COLUMN_LENGTH_PARAM);
        if (length != null) {
            int p = parseIntSafe(length, -1);
            return (p >= 0 && p <= 6) ? p : defaultPrecision;
        }
        Matcher dimension = DIMENSION.matcher(normalized);
        if (dimension.find()) {
            int p = Integer.parseInt(dimension.group(1));
            return p <= 6 ? p : defaultPrecision;
        }
        return 0;
    }

    /**
     * Resolves the source (MySQL) zone used to interpret DATETIME digits (spec 07.03 section 3.1.2).
     *
     * <p>{@code database.connectionTimeZone} is mandatory. The config constructor refuses an unset value before
     * any mapper is built; this method refuses it again, so no caller can reach a default.</p>
     *
     * @param config the connector configuration
     * @return the source zone; never null
     * @throws IllegalArgumentException when the zone is unset or not accepted by {@link TimeZoneResolver}
     *         (no silent fallback)
     */
    public static ZoneId resolveSourceTimeZone(ClickHouseSinkConnectorConfig config) {
        return TimeZoneResolver.resolve(TimeZoneResolver.SOURCE_CONNECTION_TIMEZONE,
                config.getString(ClickHouseSinkConnectorConfigVariables.SOURCE_DATETIME_TIMEZONE.toString()),
                TimeZoneResolver.Kind.SOURCE);
    }

    /**
     * MySQL spatial column types that the Debezium {@code Geometry} logical
     * type delivers but that ClickHouse's {@code Polygon} cannot hold; they are
     * typed as {@code String} and stored as WKB hex (Spec 07.06 section 3.1).
     * {@code POINT} has its own logical type and {@code POLYGON} is the one
     * shape {@code Polygon} represents, so neither is listed.
     */
    private static final Set<String> NON_POLYGON_SPATIAL_TYPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("geometry", "linestring", "multipoint", "multilinestring",
                    "multipolygon", "geometrycollection", "geomcollection")));

    /**
     * Whether a propagated MySQL source column type names a spatial type that
     * is not {@code POLYGON} (and not {@code POINT}).
     *
     * @param mysqlSourceColumnType the value of {@link #DEBEZIUM_SOURCE_COLUMN_TYPE_PARAM}, may be null
     * @return true for LINESTRING, MULTI*, GEOMETRYCOLLECTION / GEOMCOLLECTION and GEOMETRY
     */
    public static boolean isNonPolygonSpatialType(String mysqlSourceColumnType) {
        if (mysqlSourceColumnType == null) {
            return false;
        }
        String normalized = mysqlSourceColumnType.trim().toLowerCase().replaceAll("\\(.*\\)", "").trim();
        return NON_POLYGON_SPATIAL_TYPES.contains(normalized);
    }

    /**
     * Whether a ClickHouse type string may be wrapped in {@code Nullable(...)}.
     * Composite types -- {@code Array}, {@code Map}, {@code Tuple},
     * {@code Nested} and the geo types ({@code Point}, {@code Ring},
     * {@code Polygon}, {@code MultiPolygon}, {@code LineString},
     * {@code MultiLineString}), which are tuples and arrays underneath -- are
     * rejected by ClickHouse inside {@code Nullable}; an already-wrapped type
     * must not be wrapped twice.
     *
     * @param chType the ClickHouse type string
     * @return true when {@code Nullable(chType)} is a valid ClickHouse type
     */
    public static boolean canBeNullable(String chType) {
        if (chType == null) {
            return false;
        }
        String t = chType.trim();
        if (t.startsWith("Nullable(") || t.startsWith("Array(") || t.startsWith("Map(")
                || t.startsWith("Tuple(") || t.startsWith("Nested(")) {
            return false;
        }
        return !(t.equals(ClickHouseDataType.Point.name()) || t.equals(ClickHouseDataType.Ring.name())
                || t.equals(ClickHouseDataType.Polygon.name()) || t.equals(ClickHouseDataType.MultiPolygon.name())
                || t.equals("LineString") || t.equals("MultiLineString"));
    }

    /**
     * The zone a ClickHouse column type declares, e.g. {@code UTC} for
     * {@code Nullable(DateTime64(3, 'UTC'))}, or null when the type declares
     * none (ClickHouse then parses literals in the session zone).
     *
     * @param columnType the ClickHouse column type string, may be null
     * @return the declared zone, or null
     */
    public static ZoneId columnTimeZone(String columnType) {
        if (columnType == null || columnType.isEmpty()) {
            return null;
        }
        try {
            return columnTimeZoneOf(ClickHouseColumn.of("c", columnType));
        } catch (Exception e) {
            log.debug("Cannot parse column type '{}' for its time zone", columnType, e);
            return null;
        }
    }

    /**
     * The zone a parsed ClickHouse column declares, or null.
     *
     * @param column the parsed column, may be null
     * @return the declared zone, or null
     */
    public static ZoneId columnTimeZoneOf(ClickHouseColumn column) {
        if (column == null) {
            return null;
        }
        TimeZone tz = column.getTimeZone();
        return tz == null ? null : tz.toZoneId();
    }

    private static final Pattern DATETIME64_SCALE = Pattern.compile("DateTime64\\(\\s*(\\d+)");

    private static final Pattern DECIMAL_TYPE = Pattern.compile("Decimal\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");

    private static final Pattern DECIMAL_FIXED_WIDTH = Pattern.compile("Decimal(32|64|128|256)\\(\\s*(\\d+)\\s*\\)");

    /**
     * The {@code Decimal(precision, scale)} a declared ClickHouse type
     * carries, e.g. {@code {12, 6}} for
     * {@code Nullable(Decimal(12, 6))}, so an out-of-range decimal saturates to
     * the bound of the column it is bound into (Spec 07.02 section 3.2.1).
     *
     * <p>Returns {@code null} when the type is not a {@code Decimal(p, s)}:
     * the fixed-width ClickHouse spellings ({@code Decimal32(s)},
     * {@code Decimal64(s)}, {@code Decimal128(s)}, {@code Decimal256(s)}) and
     * a type this expression does not match leave the bound to the caller's
     * default.</p>
     *
     * @param columnType the ClickHouse column type string, may be null
     * @return {precision, scale}, or null when the declaration is unknown
     */
    public static int[] decimalPrecisionScale(String columnType) {
        if (columnType == null) {
            return null;
        }
        Matcher m = DECIMAL_TYPE.matcher(columnType);
        if (!m.find()) {
            // The fixed-width spellings carry the SAME bound with fewer digits of
            // precision: Decimal32 is Decimal(9, s), Decimal64 is Decimal(18, s),
            // Decimal128 is Decimal(38, s), Decimal256 is Decimal(76, s).
            Matcher fixed = DECIMAL_FIXED_WIDTH.matcher(columnType);
            if (!fixed.find()) {
                return null;
            }
            int scale;
            try {
                scale = Integer.parseInt(fixed.group(2));
            } catch (NumberFormatException e) {
                return null;
            }
            int bits = Integer.parseInt(fixed.group(1));
            int width = bits == 32 ? 9 : bits == 64 ? 18 : bits == 128 ? DataTypeRange.DECIMAL128_MAX_PRECISION
                    : DataTypeRange.DECIMAL_MAX_PRECISION;
            return scale < 0 || scale > width ? null : new int[]{width, scale};
        }
        int precision;
        int scale;
        try {
            precision = Integer.parseInt(m.group(1));
            scale = Integer.parseInt(m.group(2));
        } catch (NumberFormatException e) {
            return null;
        }
        if (precision < 1 || precision > DataTypeRange.DECIMAL_MAX_PRECISION || scale < 0 || scale > precision) {
            return null;
        }
        return new int[]{precision, scale};
    }

    /**
     * The fractional-digit scale a declared DateTime64 type carries, e.g. 3 for
     * {@code Nullable(DateTime64(3, 'UTC'))}. The upper bound of the column
     * depends on it (Spec 07.03 section 3.1.8). A type that is not DateTime64,
     * or is null, has no scale of its own and yields the default 6.
     *
     * @param columnType the ClickHouse column type string, may be null
     * @return the scale, 0..9
     * @throws IllegalArgumentException when the declared scale is above 9
     */
    public static int dateTime64Scale(String columnType) {
        if (columnType == null) {
            return DataTypeRange.DATETIME64_DEFAULT_SCALE;
        }
        Matcher m = DATETIME64_SCALE.matcher(columnType);
        if (!m.find()) {
            return DataTypeRange.DATETIME64_DEFAULT_SCALE;
        }
        String digits = m.group(1);
        if (digits.length() > 2 || Integer.parseInt(digits) > 9) {
            throw new IllegalArgumentException("DateTime64 scale must be 0..9 in '" + columnType + "'");
        }
        return Integer.parseInt(digits);
    }

    /**
     * Mapping of MySQL unsigned integer types (lower-cased) to the
     * appropriate unsigned ClickHouse type.
     *
     * <p>MySQL unsigned integers cannot be represented faithfully by the
     * signed Kafka Connect schema type that Debezium promotes them to
     * (e.g. {@code INT UNSIGNED} arrives as {@code INT64}, {@code SMALLINT
     * UNSIGNED} as {@code INT32}), and the promotion is ambiguous
     * ({@code SMALLINT UNSIGNED} and {@code MEDIUMINT} both become
     * {@code INT32}). Callers that have access to the MySQL source column
     * type should therefore use this mapping to preserve unsignedness.
     */
    public static final Map<String, String> UNSIGNED_MYSQL_TO_CLICKHOUSE_TYPE;

    static {
        Map<String, String> unsignedMap = new HashMap<>();
        unsignedMap.put("tinyint unsigned", "UInt8");
        unsignedMap.put("smallint unsigned", "UInt16");
        unsignedMap.put("mediumint unsigned", "UInt32");
        unsignedMap.put("int unsigned", "UInt32");
        unsignedMap.put("integer unsigned", "UInt32");
        unsignedMap.put("bigint unsigned", "UInt64");
        UNSIGNED_MYSQL_TO_CLICKHOUSE_TYPE =
                Collections.unmodifiableMap(unsignedMap);
    }

    /**
     * A map linking pairs of Kafka Connect schema type and schema name
     * to a corresponding ClickHouseDataType.
     */
    static Map<MutablePair<Schema.Type, String>, ClickHouseDataType> dataTypesMap;

    static {
        dataTypesMap = new HashMap<>();

        // Integer
        dataTypesMap.put(
                new MutablePair<>(Schema.INT16_SCHEMA.type(), null),
                ClickHouseDataType.Int16);
        dataTypesMap.put(
                new MutablePair<>(Schema.INT8_SCHEMA.type(), null),
                ClickHouseDataType.Int8);
        dataTypesMap.put(
                new MutablePair<>(Schema.INT32_SCHEMA.type(), null),
                ClickHouseDataType.Int32);
        dataTypesMap.put(
                new MutablePair<>(Schema.INT64_SCHEMA.type(), null),
                ClickHouseDataType.Int64);

        // Float
        dataTypesMap.put(
                new MutablePair<>(Schema.FLOAT32_SCHEMA.type(), null),
                ClickHouseDataType.Float32);
        // FLOAT64 (MySQL DOUBLE) must be Float64, not Float32. This map
        // types the columns of auto-created tables, so mapping it to
        // Float32 truncated every replicated DOUBLE from ~15 significant
        // decimal digits to ~7 at CREATE TABLE time -- silently, with row
        // counts still matching. Unlike REAL (see DataTypeConverter), the
        // value arrives from Debezium at full double width, so the
        // precision is genuinely there to keep.
        dataTypesMap.put(
                new MutablePair<>(Schema.FLOAT64_SCHEMA.type(), null),
                ClickHouseDataType.Float64);

        // String
        dataTypesMap.put(
                new MutablePair<>(Schema.STRING_SCHEMA.type(), null),
                ClickHouseDataType.String);

        // BLOB -> String
        dataTypesMap.put(
                new MutablePair<>(Schema.BYTES_SCHEMA.type(),
                        Decimal.LOGICAL_NAME),
                ClickHouseDataType.Decimal);

        // DATE
        dataTypesMap.put(
                new MutablePair<>(Schema.INT32_SCHEMA.type(),
                        Date.SCHEMA_NAME),
                ClickHouseDataType.Date32);

        // TIME
        dataTypesMap.put(
                new MutablePair<>(Schema.INT32_SCHEMA.type(),
                        Time.SCHEMA_NAME),
                ClickHouseDataType.String);

        // Debezium.time.MicroTime -> String
        dataTypesMap.put(
                new MutablePair<>(Schema.INT64_SCHEMA.type(),
                        MicroTime.SCHEMA_NAME),
                ClickHouseDataType.String);

        // Timestamp -> DateTime
        dataTypesMap.put(
                new MutablePair<>(Schema.INT64_SCHEMA.type(),
                        Timestamp.SCHEMA_NAME),
                ClickHouseDataType.DateTime64);

        // Datetime with microseconds precision
        dataTypesMap.put(
                new MutablePair<>(Schema.INT64_SCHEMA.type(),
                        MicroTimestamp.SCHEMA_NAME),
                ClickHouseDataType.DateTime64);

        // Datetime with nanoseconds precision
        dataTypesMap.put(
                new MutablePair<>(Schema.INT64_SCHEMA.type(),
                        NanoTimestamp.SCHEMA_NAME),
                ClickHouseDataType.DateTime64);

        // BLOB -> String
        dataTypesMap.put(
                new MutablePair<>(Schema.Type.BYTES, null),
                ClickHouseDataType.String);

        // BYTES, BIT
        dataTypesMap.put(
                new MutablePair<>(Schema.Type.BYTES, Bits.LOGICAL_NAME),
                ClickHouseDataType.String);

        // Boolean -> Boolean
        dataTypesMap.put(
                new MutablePair<>(Schema.Type.BOOLEAN, null),
                ClickHouseDataType.Bool);

        // Timestamp -> ZonedTimeStamp -> DateTime

       dataTypesMap.put(
                new MutablePair<>(Schema.Type.STRING,
                        ZonedTimestamp.SCHEMA_NAME),
                ClickHouseDataType.DateTime64);
      
        dataTypesMap.put(new MutablePair<>(Schema.Type.STRING, 
                 ZonedTime.SCHEMA_NAME.toLowerCase()), 
                         ClickHouseDataType.String);
 
        dataTypesMap.put(
                new MutablePair<>(Schema.Type.STRING,
                        Enum.LOGICAL_NAME),
                ClickHouseDataType.String);

        dataTypesMap.put(
                new MutablePair<>(Schema.Type.STRING,
                        Json.LOGICAL_NAME),
                ClickHouseDataType.String);

        dataTypesMap.put(
                new MutablePair<>(Schema.INT32_SCHEMA.type(),
                        Year.SCHEMA_NAME),
                ClickHouseDataType.Int32);

        // EnumSet -> String
        dataTypesMap.put(
                new MutablePair<>(Schema.STRING_SCHEMA.type(),
                        EnumSet.LOGICAL_NAME),
                ClickHouseDataType.String);

        // Geometry -> Geometry
        dataTypesMap.put(
                new MutablePair<>(Schema.Type.STRUCT,
                        Geometry.LOGICAL_NAME),
                ClickHouseDataType.Polygon);

        // Point -> Point
        dataTypesMap.put(
                new MutablePair<>(Schema.Type.STRUCT,
                        Point.LOGICAL_NAME),
                ClickHouseDataType.Point);

        // PostgreSQL UUID -> UUID
        dataTypesMap.put(
                new MutablePair<>(Schema.Type.STRING,
                        Uuid.LOGICAL_NAME),
                ClickHouseDataType.UUID);

        dataTypesMap.put(
                new MutablePair<>(Schema.Type.STRUCT,
                        VariableScaleDecimal.LOGICAL_NAME),
                ClickHouseDataType.Decimal);

        dataTypesMap.put(
                new MutablePair<>(Schema.Type.ARRAY,
                        Schema.Type.STRING.name()),
                ClickHouseDataType.Array);
    }

    /**
     * Converts a given value into the appropriate ClickHouse type
     * based on the Kafka Connect schema type and logical name.
     *
     * @param type the schema type of the value
     * @param schemaName the logical name, if present
     * @param value the actual value to convert
     * @param index the parameter index in the PreparedStatement
     * @param ps the PreparedStatement to which the converted value is
     *           bound
     * @param config the ClickHouse sink connector configuration
     * @param clickHouseDataType the determined ClickHouseDataType
     * @param serverTimeZone the server time zone for date/time conversions
     * @return true if the conversion was successful, false otherwise
     * @throws SQLException if an SQL error occurs while setting the
     *                     parameter
     */
    public static boolean convert(Schema.Type type, String schemaName,
                                  Object value, int index, PreparedStatement ps,
                                  ClickHouseSinkConnectorConfig config,
                                  ClickHouseDataType clickHouseDataType, ZoneId serverTimeZone)
            throws SQLException {
        return convert(type, schemaName, value, index, ps, config, clickHouseDataType, serverTimeZone, null);
    }

    /**
     * As {@link #convert(Schema.Type, String, Object, int, PreparedStatement,
     * ClickHouseSinkConnectorConfig, ClickHouseDataType, ZoneId)}, rendering
     * temporal instants in the zone the target column declares.
     *
     * @param columnTimeZone the zone declared by the target column type
     *                       ({@link #columnTimeZone(String)}); null when the
     *                       column declares none, in which case the session
     *                       zone ({@code serverTimeZone}) is used (Spec 07.03
     *                       section 3.1.3)
     */
    public static boolean convert(Schema.Type type, String schemaName,
                                  Object value, int index, PreparedStatement ps,
                                  ClickHouseSinkConnectorConfig config,
                                  ClickHouseDataType clickHouseDataType, ZoneId serverTimeZone,
                                  ZoneId columnTimeZone)
            throws SQLException {
        return convert(type, schemaName, value, index, ps, config, clickHouseDataType, serverTimeZone,
                columnTimeZone, DebeziumConverter.RangePolicy.of(config, null));
    }

    /**
     * As {@link #convert(Schema.Type, String, Object, int, PreparedStatement,
     * ClickHouseSinkConnectorConfig, ClickHouseDataType, ZoneId, ZoneId)}, with
     * an explicit out-of-range policy carrying the bound column's name.
     *
     * @param rangePolicy what to do with a value outside the ClickHouse
     *                    type's range (Spec 07.03 section 3.3); built per
     *                    column with {@code RangePolicy.of(config, "db.table.column")}
     */
    public static boolean convert(Schema.Type type, String schemaName,
                                  Object value, int index, PreparedStatement ps,
                                  ClickHouseSinkConnectorConfig config,
                                  ClickHouseDataType clickHouseDataType, ZoneId serverTimeZone,
                                  ZoneId columnTimeZone, DebeziumConverter.RangePolicy rangePolicy)
            throws SQLException {
        return convert(type, schemaName, value, index, ps, config, clickHouseDataType, serverTimeZone,
                columnTimeZone, rangePolicy, null);
    }

    /**
     * As {@link #convert(Schema.Type, String, Object, int, PreparedStatement,
     * ClickHouseSinkConnectorConfig, ClickHouseDataType, ZoneId, ZoneId,
     * DebeziumConverter.RangePolicy)}, with the field's schema parameters, which
     * carry the propagated source column type. The propagated type lets a
     * {@code BIGINT UNSIGNED} value at or above 2^63 be reported (Spec 07.11).
     *
     * @param schemaParameters the field schema parameters, may be null
     */
    public static boolean convert(Schema.Type type, String schemaName,
                                  Object value, int index, PreparedStatement ps,
                                  ClickHouseSinkConnectorConfig config,
                                  ClickHouseDataType clickHouseDataType, ZoneId serverTimeZone,
                                  ZoneId columnTimeZone, DebeziumConverter.RangePolicy rangePolicy,
                                  Map<String, String> schemaParameters)
            throws SQLException {

        boolean result = true;
        // ClickHouse parses a DateTime literal in the COLUMN's zone, so an
        // instant must be rendered in that zone; the session zone applies only
        // when the column declares none.
        ZoneId instantFormatZone = columnTimeZone == null ? serverTimeZone : columnTimeZone;
        //TinyINT -> INT16 -> TinyInt
        boolean isFieldTinyInt = (type == Schema.INT16_SCHEMA.type());
        boolean isFieldTypeInt = (type == Schema.INT8_SCHEMA.type())
                || (type == Schema.INT32_SCHEMA.type());
        boolean isFieldTypeFloat = (type == Schema.FLOAT32_SCHEMA.type())
                || (type == Schema.FLOAT64_SCHEMA.type());

        // MySQL BigInt -> INT64
        boolean isFieldTypeBigInt = false;
        boolean isFieldTime = false;
        boolean isFieldDateTime = false;
        boolean isFieldTypeDecimal = false;

        // Decimal -> BigDecimal (JDBC)
        if (type == Schema.BYTES_SCHEMA.type()
                && (schemaName != null
                && schemaName.equalsIgnoreCase(Decimal.LOGICAL_NAME))) {
            isFieldTypeDecimal = true;
        }

        if (type == Schema.INT64_SCHEMA.type()) {
            // Time -> INT64 + io.debezium.time.MicroTime
            if (schemaName != null
                    && schemaName.equalsIgnoreCase(MicroTime.SCHEMA_NAME)) {
                isFieldTime = true;
            } else if ((schemaName != null
                    && schemaName.equalsIgnoreCase(Timestamp.SCHEMA_NAME))
                    || (schemaName != null
                    && schemaName.equalsIgnoreCase(MicroTimestamp.SCHEMA_NAME))
                    || (schemaName != null
                    && schemaName.equalsIgnoreCase(NanoTimestamp.SCHEMA_NAME))) {
                // DateTime -> INT64 + Timestamp (Debezium)
                // MicroTimestamp ("yyyy-MM-dd HH:mm:ss")
                // NanoTimestamp: the DDL maps it to DateTime64(9, 'UTC'), so the value is
                // converted here rather than bound as a raw Long (NEW-J7).
                isFieldDateTime = true;
            } else {
                isFieldTypeBigInt = true;
            }
        }

        // Text columns
        if (type == Schema.Type.STRING) {
            if (schemaName != null
                    && schemaName.equalsIgnoreCase(ZonedTimestamp.SCHEMA_NAME)) {
                // MySQL(Timestamp) -> String, name(ZonedTimestamp) ->
                // ClickHouse(DateTime64): the instant is bound as epoch text,
                // exact in any column zone (Spec 07.03 section 3.1.4); a
                // DateTime or String target keeps the digits in the column zone.
                // The propagated source type tells a MySQL TIMESTAMP, whose epoch instant is the zero
                // TIMESTAMP, from a PostgreSQL timestamptz, for which the epoch is a real value (Spec 07.03
                // section 3.1.15).
                ps.setString(
                        index,
                        DebeziumConverter.ZonedTimestampConverter
                                .convert(value, instantFormatZone, clickHouseDataType, rangePolicy,
                                        isMysqlTimestampSource(schemaParameters)));
            } else if (schemaName != null
                    && schemaName.equalsIgnoreCase(Json.LOGICAL_NAME)) {
                // if the column is JSON,
                // it should be written as String or JSON in CH
                ps.setObject(index, value);
            } else if (schemaName != null
                    && schemaName.equalsIgnoreCase(Enum.LOGICAL_NAME)) {
                // Debezium (MySQL) passes the ENUM option through as its MySQL literal body, so each
                // backslash of the label arrives doubled, and it writes each comma as a backslash and
                // a comma (MySqlAntlrDdlParser.escapeOption). Undo the comma escape, then collapse
                // each doubled backslash. Spec 07.04 section 3.2.
                ps.setString(index, ((String) value).replace("\\,", ",").replace("\\\\", "\\"));
            } else {
                ps.setString(index, (String) value);
            }
        } else if (isFieldTypeInt) {
            if (schemaName != null
                    && schemaName.equalsIgnoreCase(Year.SCHEMA_NAME)) {
                // The binlog stream delivers the MySQL zero year 0000 as 1900; MySQL holds the number 0
                // (Spec 07.01 section 3.4). The mapped value takes the integer bind below.
                value = zeroYearValue(value);
            }
            if (schemaName != null
                    && schemaName.equalsIgnoreCase(Date.SCHEMA_NAME)) {
                // Date field arrives as INT32 with schema name
                // set to io.debezium.time.Date
                // A DATE is a calendar day: its yyyy-MM-dd text is parsed by ClickHouse
                // with no zone. java.sql.Date would carry a JVM-zone instant (Spec 07.03 section 3.1.7).
                ps.setString(index,
                        DebeziumConverter.DateConverter.convert(
                                value, clickHouseDataType, rangePolicy).toString());
            } else if (schemaName != null
                    && schemaName.equalsIgnoreCase(Timestamp.SCHEMA_NAME)) {
                // Spec 07.03 section 3.1.2: bind with an explicit Calendar in the ClickHouse zone that the
                // column interprets, never the JVM default zone.
                ps.setTimestamp(index, (java.sql.Timestamp) value,
                        java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone(TimeZoneResolver.clickHouseZone(
                                config.getString(TimeZoneResolver.CLICKHOUSE_DATETIME_TIMEZONE)))));
            } else if (isWiderIntegerTarget(clickHouseDataType)) {
                // Debezium schema may lag after ALTER (e.g. INT32) while CH column is UInt64
                ps.setObject(index, value);
            } else {
                // INT8 and INT32 share this branch, but an INT8 schema
                // delivers a Byte, which is not an Integer -- the cast that
                // used to be here threw ClassCastException and failed the
                // whole batch for any table with a TINYINT column. The
                // isWiderIntegerTarget hatch above does not cover it: an INT8
                // column maps to ClickHouse Int8/UInt8, not Int32/Int64.
                // Read the value as a Number so the boxed type is irrelevant;
                // intValue() on an Integer is the identity, so the INT32 case
                // is unchanged. See issue #385.
                reportIntegerNarrowing(((Number) value).longValue(), clickHouseDataType, rangePolicy);
                ps.setInt(index, ((Number) value).intValue());
            }
        } else if (isFieldTypeFloat) {
            if (value instanceof Float) {
                ps.setFloat(index, (Float) value);
            } else if (value instanceof Double) {
                ps.setObject(index,
                        ClickHouseDoubleValue.of((Double) value)
                                .asBigDecimal());
            }
        } else if (type == Schema.BOOLEAN_SCHEMA.type()) {
            ps.setBoolean(index, (Boolean) value);
        } else if (isFieldTypeBigInt || isFieldTinyInt) {
            if (isFieldTypeBigInt
                    && clickHouseDataType == ClickHouseDataType.UInt64
                    && value instanceof Long
                    && (Long) value < 0) {
                // BIGINT UNSIGNED under Debezium's default
                // bigint.unsigned.handling.mode=long arrives as INT64, so a
                // MySQL value in [2^63, 2^64) wraps to a negative long
                // (18446744073709551615 arrives as -1). Restore the unsigned
                // magnitude so the exact MySQL value is stored in the UInt64
                // column (Spec 07.01 section 3.1). A negative long bound for a
                // signed Int64 target is a genuine negative BIGINT and is left
                // alone.
                ps.setObject(index, new BigInteger(Long.toUnsignedString((Long) value)));
            } else {
                // Spec 07.11: a BIGINT UNSIGNED value at or above 2^63 is reported once, with
                // its unsigned text. It is not also reported as a narrowing (the return is
                // non-null only when the unsigned report was made).
                String unsignedStored = isFieldTypeBigInt
                        ? reportUnsignedBigintWrap(value, schemaParameters, clickHouseDataType, rangePolicy)
                        : null;
                if (unsignedStored == null && value instanceof Number) {
                    reportIntegerNarrowing(((Number) value).longValue(), clickHouseDataType, rangePolicy);
                }
                ps.setObject(index, value);
            }
        } else if (isFieldDateTime || isFieldTime) {
            if (isFieldDateTime) {
                // database.connectionTimeZone is mandatory (Spec 07.03 section 3.1.2): an unset value is refused.
                ZoneId sourceTimeZone = resolveSourceTimeZone(config);
                if  (schemaName != null && schemaName.equalsIgnoreCase(MicroTimestamp.SCHEMA_NAME)) {
                    // DATETIME(4), DATETIME(5), DATETIME(6)

                    ps.setString(index, DebeziumConverter.MicroTimestampConverter.convert(value, sourceTimeZone,
                            serverTimeZone, clickHouseDataType, columnTimeZone, rangePolicy));
                }
                else if (schemaName != null && schemaName.equalsIgnoreCase(NanoTimestamp.SCHEMA_NAME)) {
                    // DATETIME(7), DATETIME(8), DATETIME(9) sources: nanoseconds past the epoch, zone-less
                    ps.setString(index, nanoTimestampText(value, sourceTimeZone, instantFormatZone,
                            rangePolicy == null ? DebeziumConverter.RangePolicy.CLAMP : rangePolicy));
                }
                else if (value instanceof Long) {
                    // DATETIME(0), DATETIME(1), DATETIME(2), DATETIME(3)
                    ps.setString(index, DebeziumConverter.TimestampConverter.convert(value, clickHouseDataType,
                        sourceTimeZone, serverTimeZone, columnTimeZone, rangePolicy));
                }
            } else if (isFieldTime) {
                ps.setString(index, DebeziumConverter.MicroTimeConverter.convert(value));
            }
            // Convert this to string.
            // ps.setString(index, String.valueOf(value));
        } else if (isFieldTypeDecimal) {
            ps.setBigDecimal(index, (BigDecimal) value);
        } else if (type == Schema.Type.BYTES) {
            // Blob storage.
            //
            // Both carriers of a BYTES value (byte[] and ByteBuffer) must be
            // handled identically. Decoding a byte[] with `new String(bytes)`
            // applies the platform default charset, and any byte >= 0x80 is
            // not a valid single-byte UTF-8 sequence, so it is replaced with
            // U+FFFD. MySQL BIT(n) reaches this branch as a raw byte[]: 0x80,
            // 0xAA and 0xFF all collapsed to the same replacement character,
            // silently and irreversibly, while row counts still matched.
            byte[] rawBytes = null;
            if (value instanceof byte[]) {
                rawBytes = (byte[]) value;
            } else if (value instanceof ByteBuffer) {
                // The value is position..limit, not the whole backing array.
                // Read a duplicate so retries see the same bytes (spec 07.05).
                ByteBuffer payload = ((ByteBuffer) value).duplicate();
                rawBytes = new byte[payload.remaining()];
                payload.get(rawBytes);
            }
            if (rawBytes != null) {
                // Debezium delivers MySQL BIT(n) (io.debezium.data.Bits) as a
                // LITTLE-ENDIAN byte[] -- least significant byte first -- while
                // MySQL itself presents the value big-endian (HEX(b) prints the
                // most significant byte first). Encoding the array as received
                // therefore stores every multi-byte BIT byte-reversed: a MySQL
                // BIT(64) of 0x0102030405060708 arrived as 0807060504030201.
                // The reversal is silent and, for a non-palindromic value,
                // wrong in a way no row count can detect.
                //
                // This applies to BIT only. BLOB/BINARY/VARBINARY arrive as a
                // ByteBuffer already in source order and round-trip exactly,
                // so reversing every BYTES value would corrupt them instead.
                if (Bits.LOGICAL_NAME.equals(schemaName) && rawBytes.length > 1) {
                    byte[] bigEndian = new byte[rawBytes.length];
                    for (int i = 0; i < rawBytes.length; i++) {
                        bigEndian[i] = rawBytes[rawBytes.length - 1 - i];
                    }
                    rawBytes = bigEndian;
                }
                // On the spill path a large binary value is streamed from the array
                // into the spill file with the same text the two binds below
                // produce, instead of being turned into a hex String twice its
                // size (spec 03.06 section 3.4 item 3); offer* returns false
                // everywhere else and the binds run exactly as before.
                if (config.getBoolean(
                        ClickHouseSinkConnectorConfigVariables.PERSIST_RAW_BYTES.toString())) {
                    if (!SpillingInsertStatement.offerUnhex(ps, index, rawBytes)) {
                        ps.setBytes(index, rawBytes);
                    }
                } else if (!SpillingInsertStatement.offerHexText(ps, index, rawBytes)) {
                    ps.setString(index, BaseEncoding.base16().lowerCase().encode(rawBytes));
                }
            }

        }  else if (type == Schema.Type.STRUCT && schemaName.equalsIgnoreCase(Geometry.LOGICAL_NAME)) {
            // A spatial value is stored faithfully or the batch fails. Every
            // branch below that used to bind an EMPTY polygon in place of a
            // value it could not represent (non-Struct carrier, missing WKB,
            // unparseable WKB, non-Polygon geometry) fabricated a value the
            // source never held, with the batch reported successful
            // (Spec 07.06 section 3.2).
            String where = rangePolicy.column() == null ? "" : " for column " + rangePolicy.column();
            if (!(value instanceof Struct)) {
                throw new IllegalArgumentException(String.format(
                        "Geometry value%s is a %s, not a Struct; refusing to store an empty polygon in its place",
                        where, value.getClass().getName()));
            }
            Struct geometryValue = (Struct) value;
            Object wkbValue = geometryValue.get("wkb");

            byte[] wkbBytes;
            if (wkbValue instanceof byte[]) {
                wkbBytes = (byte[]) wkbValue;
            } else if (wkbValue instanceof ByteBuffer) {
                // duplicate(): read through a view so the shared buffer's position and
                // limit are never moved (rewind() reset a non-zero position to 0).
                ByteBuffer byteBuffer = ((ByteBuffer) wkbValue).duplicate();
                wkbBytes = new byte[byteBuffer.remaining()];
                byteBuffer.get(wkbBytes);
            } else {
                throw new IllegalArgumentException(String.format(
                        "Geometry value%s carries no WKB payload (wkb is %s); refusing to store an empty polygon in its place",
                        where, wkbValue == null ? "null" : wkbValue.getClass().getName()));
            }
            if (clickHouseDataType == ClickHouseDataType.String) {
                // A String column holds any spatial type as its exact WKB bytes
                // (LOWER(HEX(ST_AsWKB(col))) on MySQL), the representation the
                // record-schema mapping chooses for every non-POLYGON spatial
                // type (Spec 07.06 section 3.1). Same encoding as BYTES.
                if (config.getBoolean(
                        ClickHouseSinkConnectorConfigVariables.PERSIST_RAW_BYTES.toString())) {
                    ps.setBytes(index, wkbBytes);
                } else {
                    ps.setString(index, BaseEncoding.base16().lowerCase().encode(wkbBytes));
                }
                return true;
            }
            WKBReader wkbReader = new WKBReader();
            org.locationtech.jts.geom.Geometry geometry;
            try {
                geometry = wkbReader.read(wkbBytes);
            } catch (ParseException e) {
                throw new IllegalArgumentException(String.format(
                        "WKB payload%s (%d bytes) cannot be parsed; refusing to store an empty polygon in its place",
                        where, wkbBytes.length), e);
            }
            if (!(geometry instanceof Polygon)) {
                throw new IllegalArgumentException(String.format(
                        "Geometry%s is a %s, not a Polygon, and the ClickHouse column is %s; refusing to store "
                                + "an empty polygon in its place. Declare the column as String to store the "
                                + "WKB (hex) of any spatial type.",
                        where, geometry.getGeometryType(), clickHouseDataType));
            }
            {
                Polygon polygon = (Polygon) geometry;
                    List<double[][]> rings = new ArrayList<>();
                    org.locationtech.jts.geom.Coordinate[] exteriorCoords =
                            polygon.getExteriorRing().getCoordinates();
                    double[][] exteriorPoints =
                            new double[exteriorCoords.length][2];
                    for (int i = 0; i < exteriorCoords.length; i++) {
                        exteriorPoints[i][0] =
                                exteriorCoords[i].getX();
                        exteriorPoints[i][1] =
                                exteriorCoords[i].getY();
                    }
                    rings.add(exteriorPoints);
                    int numInteriorRings = polygon.getNumInteriorRing();
                    for (int i = 0; i < numInteriorRings; i++) {
                        org.locationtech.jts.geom.Coordinate[] interiorCoords =
                                polygon.getInteriorRingN(i).getCoordinates();
                        double[][] interiorPoints =
                                new double[interiorCoords.length][2];
                        for (int j = 0; j < interiorCoords.length; j++) {
                            interiorPoints[j][0] =
                                    interiorCoords[j].getX();
                            interiorPoints[j][1] =
                                    interiorCoords[j].getY();
                        }
                        rings.add(interiorPoints);
                    }
                    double[][][] polygonCoordinates =
                            rings.toArray(new double[rings.size()][][]);
                    ClickHouseGeoPolygonValue geoPolygonValue =
                            ClickHouseGeoPolygonValue.of(polygonCoordinates);
                    setGeoValue(ps, index, geoPolygonValue);
            }
        } else if (type == Schema.Type.STRUCT
                && schemaName.equalsIgnoreCase(Point.LOGICAL_NAME)) {
            // Handle Point type (ClickHouse expects (longitude, latitude))
            if (!(value instanceof Struct)) {
                // Previously bound as the origin (0,0): a fabricated coordinate.
                throw new IllegalArgumentException(String.format(
                        "Point value%s is a %s, not a Struct; refusing to store the origin in its place",
                        rangePolicy.column() == null ? "" : " for column " + rangePolicy.column(),
                        value.getClass().getName()));
            }
            Struct pointValue = (Struct) value;
            if (clickHouseDataType == ClickHouseDataType.String) {
                // The DDL path declares every spatial column -- POINT included --
                // as String holding the exact WKB bytes (Spec 07.06 section 3.1),
                // and the Geometry branch above writes LINESTRING / POLYGON /
                // GEOMETRY that way. A POINT arrives as Debezium's Point struct
                // (x, y AND the same wkb payload); binding it as a geo point
                // into a String column stored the tuple text "(1.0,2.0)" while
                // the source holds the WKB -- a value-level divergence on every
                // POINT column of a DDL-created table. Same encoding as the
                // Geometry branch and as BYTES.
                Object wkbValue = pointValue.get("wkb");
                byte[] wkbBytes;
                if (wkbValue instanceof byte[]) {
                    wkbBytes = (byte[]) wkbValue;
                } else if (wkbValue instanceof ByteBuffer) {
                    ByteBuffer byteBuffer = ((ByteBuffer) wkbValue).duplicate();
                    wkbBytes = new byte[byteBuffer.remaining()];
                    byteBuffer.get(wkbBytes);
                } else {
                    throw new IllegalArgumentException(String.format(
                            "Point value%s carries no WKB payload (wkb is %s) and the ClickHouse column is String; "
                                    + "refusing to store a fabricated value in its place",
                            rangePolicy.column() == null ? "" : " for column " + rangePolicy.column(),
                            wkbValue == null ? "null" : wkbValue.getClass().getName()));
                }
                if (config.getBoolean(
                        ClickHouseSinkConnectorConfigVariables.PERSIST_RAW_BYTES.toString())) {
                    ps.setBytes(index, wkbBytes);
                } else {
                    ps.setString(index, BaseEncoding.base16().lowerCase().encode(wkbBytes));
                }
                return true;
            }
            Object xValue = pointValue.get("x");
            Object yValue = pointValue.get("y");
            double[] point = {(Double) xValue, (Double) yValue};
            setGeoValue(ps, index, ClickHouseGeoPointValue.of(point));
        } else if (type == Schema.Type.STRUCT
                && schemaName.equalsIgnoreCase(
                VariableScaleDecimal.LOGICAL_NAME)) {
            if (value instanceof Struct) {
                Struct decimalValue = (Struct) value;
                Object scale = decimalValue.get("scale");
                Object unscaledValueObject = decimalValue.get("value");
                byte[] unscaledValueBytes;
                if (unscaledValueObject instanceof ByteBuffer) {
                    ByteBuffer unscaledByteBuffer =
                            ((ByteBuffer) unscaledValueObject).duplicate();
                    unscaledValueBytes =
                            new byte[unscaledByteBuffer.remaining()];
                    unscaledByteBuffer.get(unscaledValueBytes);
                } else if (unscaledValueObject instanceof byte[]) {
                    unscaledValueBytes =
                            (byte[]) unscaledValueObject;
                } else {
                    // Handle unexpected type
                    throw new IllegalArgumentException(
                            "Unexpected type for unscaled value");
                }
                BigDecimal bigDecimal = new BigDecimal(
                        new BigInteger(unscaledValueBytes),
                        (Integer) scale);
                BigDecimal truncated =
                        new DebeziumConverter.BigDecimalConverter()
                                .truncate(bigDecimal, rangePolicy);
                ps.setBigDecimal(index, truncated);
            } else {
                // Previously bound as 0: a fabricated value.
                throw new IllegalArgumentException(String.format(
                        "Variable-scale decimal value%s is a %s, not a Struct; refusing to store 0 in its place",
                        rangePolicy.column() == null ? "" : " for column " + rangePolicy.column(),
                        value.getClass().getName()));
            }
        } else if (type == Schema.Type.ARRAY) {
            ClickHouseDataType dt = getClickHouseDataType(
                    Schema.Type.valueOf(schemaName), null);
            // Kafka Connect delivers an ARRAY field as a java.util.List, and
            // not necessarily an ArrayList: an empty array arrives as
            // Collections.emptyList(), and immutable/Arrays.asList forms are
            // equally legal. Bind through Collection so every implementation
            // works; toArray() produces the identical Object[] an ArrayList
            // did. See issue #749.
            ps.setArray(index, ps.getConnection().createArrayOf(
                    dt.name(), ((Collection<?>) value).toArray()));
        } else {
            result = false;
        }
        return result;
    }

    /**
     * Renders an {@code io.debezium.time.NanoTimestamp} value as a
     * {@code yyyy-MM-dd HH:mm:ss.SSSSSSSSS} literal in the column's zone.
     * The value is the number of nanoseconds past the epoch and carries no zone:
     * its digits are the source wall time, read as UTC (the same encoding as
     * {@code MicroTimestamp}). A wall time in the source zone is converted to
     * the instant it names, then rendered in {@code formatZone}; with equal
     * zones the digits pass through unchanged. A value outside the DateTime64
     * range is bounded by the range policy.
     */
    static String nanoTimestampText(Object value, ZoneId sourceTimeZone, ZoneId formatZone,
                                    DebeziumConverter.RangePolicy policy) {
        long epochNanos = ((Number) value).longValue();
        LocalDateTime wall = LocalDateTime.ofInstant(
                Instant.ofEpochSecond(Math.floorDiv(epochNanos, 1_000_000_000L),
                        Math.floorMod(epochNanos, 1_000_000_000L)),
                ZoneOffset.UTC);
        Instant instant = wall.atZone(sourceTimeZone).toInstant();
        boolean[] rangeExceeded = new boolean[1];
        Instant bounded = policy.boundDateTime(instant, ClickHouseDataType.DateTime64, rangeExceeded);
        ZoneId zone = rangeExceeded[0] ? ZoneOffset.UTC : formatZone;
        return bounded.atZone(zone).format(DebeziumConverter.NANOS_FORMAT);
    }

    /**
     * Determines the corresponding ClickHouseDataType for a given
     * Kafka Connect type and optional schemaName.
     *
     * @param kafkaConnectType the Kafka Connect schema type
     * @param schemaName       the logical schema name, if any
     * @return the matching ClickHouseDataType, or null if not found
     */
    public static ClickHouseDataType getClickHouseDataType(
            Schema.Type kafkaConnectType, String schemaName) {
        ClickHouseDataType matchingDataType = null;
        for (Map.Entry<MutablePair<Schema.Type, String>,
                ClickHouseDataType> entry : dataTypesMap.entrySet()) {
            MutablePair<Schema.Type, String> mp = entry.getKey();
            if ((schemaName == null && mp.right == null
                    && kafkaConnectType == mp.left)
                    || (kafkaConnectType == mp.left && schemaName != null
                    && schemaName.equalsIgnoreCase(mp.right))) {
                matchingDataType = entry.getValue();
            }
        }
        return matchingDataType;
    }

    /**
     * Resolves the unsigned ClickHouse type for a MySQL source column type
     * such as {@code "SMALLINT UNSIGNED"} (optionally with a {@code ZEROFILL}
     * suffix or a display width, e.g. {@code "int(10) unsigned"}).
     *
     * @param mysqlSourceColumnType the raw MySQL column type, typically the
     *                              value of the {@link #DEBEZIUM_SOURCE_COLUMN_TYPE_PARAM}
     *                              schema parameter
     * @return the corresponding ClickHouse unsigned type string
     *         (e.g. {@code "UInt16"}), or {@code null} when the type is not a
     *         recognized unsigned integer
     */
    public static String getUnsignedClickHouseType(String mysqlSourceColumnType) {
        if (mysqlSourceColumnType == null) {
            return null;
        }
        String normalized = mysqlSourceColumnType.trim().toLowerCase();
        if (!normalized.contains("unsigned")) {
            return null;
        }
        // Strip any display width, e.g. "int(10) unsigned" -> "int unsigned".
        normalized = normalized.replaceAll("\\(.*?\\)", "");
        // Collapse whitespace introduced by removing the width.
        normalized = normalized.replaceAll("\\s+", " ").trim();

        String direct = UNSIGNED_MYSQL_TO_CLICKHOUSE_TYPE.get(normalized);
        if (direct != null) {
            return direct;
        }
        // Fall back to a prefix match to tolerate suffixes such as ZEROFILL.
        if (normalized.startsWith("tinyint")) {
            return "UInt8";
        } else if (normalized.startsWith("smallint")) {
            return "UInt16";
        } else if (normalized.startsWith("mediumint")) {
            return "UInt32";
        } else if (normalized.startsWith("bigint")) {
            return "UInt64";
        } else if (normalized.startsWith("integer")
                || normalized.startsWith("int")) {
            return "UInt32";
        }
        return null;
    }

    /**
     * True when the ClickHouse column is wider than a narrow Debezium integer schema
     * (e.g. INT32 after ALTER to BIGINT UNSIGNED / UInt64).
     */
    private static boolean isWiderIntegerTarget(ClickHouseDataType chType) {
        if (chType == null) {
            return false;
        }
        return chType == ClickHouseDataType.Int64
                || chType == ClickHouseDataType.UInt64
                || chType == ClickHouseDataType.UInt32
                || chType == ClickHouseDataType.Int32;
    }

    /**
     * Reports an integer that the target column cannot hold exactly (Spec
     * 07.03 section 3.1.14): a value other than 0 or 1 into a {@code Bool}
     * column (stored as true), or a value outside a narrower integer column
     * (stored truncated to the column width, as ClickHouse converts it). The
     * bind itself is unchanged; the report names what ClickHouse will store.
     * Int64 and UInt64 targets take every long value a narrowing applies to
     * here: a negative value into UInt64 is the BIGINT UNSIGNED case handled by
     * the caller.
     */
    static void reportIntegerNarrowing(long value, ClickHouseDataType target,
                                       DebeziumConverter.RangePolicy policy) {
        if (target == null) {
            return;
        }
        if (target == ClickHouseDataType.Bool) {
            if (value != 0L && value != 1L) {
                policy.lossy(LossyConversionReporter.Kind.BOOL_COLLAPSE, Long.toString(value), "true");
            }
            return;
        }
        String wrapped = wrappedText(value, target);
        if (wrapped != null) {
            policy.lossy(LossyConversionReporter.Kind.INT_WRAP, Long.toString(value), wrapped);
        }
    }

    /**
     * Reports a decimal with more fractional digits than the bound Decimal column
     * (Spec 07.09 section 3.1). The bind is unchanged: ClickHouse keeps the
     * column scale and truncates toward zero, and this names that value.
     *
     * @param value  the Connect decimal value about to be bound (null or a
     *               non-BigDecimal is not checked)
     * @param column the parsed declared column; null when the type is unknown
     * @param policy the range policy that names the column and the mode
     * @return the value ClickHouse stores when it differs from {@code value},
     *         otherwise null
     * @throws DebeziumConverter.ValueOutOfRangeException under strict mode
     */
    public static BigDecimal reportDecimalScaleNarrowing(Object value, ClickHouseColumn column,
                                                  DebeziumConverter.RangePolicy policy) {
        if (!(value instanceof BigDecimal) || column == null || !isDecimalType(column.getDataType())) {
            return null;
        }
        BigDecimal source = (BigDecimal) value;
        BigDecimal stored = source.setScale(column.getScale(), RoundingMode.DOWN);
        if (stored.compareTo(source) == 0) {
            return null;
        }
        policy.lossy(LossyConversionReporter.Kind.DECIMAL_TRUNCATE, source.toPlainString(), stored.toPlainString());
        return stored;
    }

    /**
     * Reports a text value whose last byte is NUL when it is bound into a FixedString(N) column (Spec 07.12).
     * ClickHouse pads a FixedString with NUL bytes and reads it back without them, so a trailing NUL of the source
     * cannot be told apart from the padding. A value that does not end in NUL is the FixedString contract and is not
     * reported. A value longer than N bytes is refused by ClickHouse (Code 131) and is not reported here.
     *
     * @param value  the value about to be bound; only a {@link String} is checked
     * @param column the parsed declared column; null when the type is unknown
     * @param policy the range policy that names the column and the mode
     * @return the value without its trailing NUL bytes, as ClickHouse reads it back, when it is reported;
     *         otherwise null
     * @throws DebeziumConverter.ValueOutOfRangeException under strict mode
     */
    public static String reportFixedStringNul(Object value, ClickHouseColumn column,
                                              DebeziumConverter.RangePolicy policy) {
        if (!(value instanceof String) || column == null || column.getDataType() != ClickHouseDataType.FixedString) {
            return null;
        }
        String source = (String) value;
        if (source.isEmpty() || source.charAt(source.length() - 1) != '\0') {
            return null;
        }
        // getPrecision() is N for FixedString(N) and Nullable(FixedString(N)); getEstimatedLength() is 1 for the Nullable form.
        if (source.getBytes(StandardCharsets.UTF_8).length > column.getPrecision()) {
            return null;
        }
        int end = source.length();
        while (end > 0 && source.charAt(end - 1) == '\0') {
            end--;
        }
        String stored = source.substring(0, end);
        policy.lossy(LossyConversionReporter.Kind.FIXEDSTRING_NUL, escapeNul(source), escapeNul(stored));
        return stored;
    }

    /** Makes NUL bytes visible in a log line. */
    private static String escapeNul(String text) {
        return text.replace("\0", "\\0");
    }

    /**
     * Whether the propagated source column type names a MySQL {@code TIMESTAMP} (Spec 07.03 section 3.1.15).
     * The type is the whole word {@code TIMESTAMP}, with or without a {@code (n)} suffix, in any case. A
     * PostgreSQL {@code timestamptz} is also delivered as {@code io.debezium.time.ZonedTimestamp} but names
     * {@code timestamptz}, so it does not match; without a propagated type nothing matches.
     *
     * @param schemaParameters the field schema parameters, may be null
     */
    public static boolean isMysqlTimestampSource(Map<String, String> schemaParameters) {
        if (schemaParameters == null) {
            return false;
        }
        String sourceType = schemaParameters.get(DEBEZIUM_SOURCE_COLUMN_TYPE_PARAM);
        if (sourceType == null) {
            return false;
        }
        int paren = sourceType.indexOf('(');
        String word = (paren < 0 ? sourceType : sourceType.substring(0, paren)).trim();
        return "TIMESTAMP".equalsIgnoreCase(word);
    }

    /**
     * The value the binlog stream delivers for the MySQL zero year {@code 0000}. The binlog row decoder
     * adds 1900 to the stored byte, and the stored byte of {@code 0000} is 0, so the stream carries 1900.
     * MySQL's real years run from 1901, so 1900 can come only from {@code 0000}.
     */
    public static final int STREAM_ZERO_YEAR = 1900;

    /**
     * Maps a {@code YEAR} value of the binlog stream to the number MySQL holds (Spec 07.01 section 3.4):
     * the stream value 1900 is the zero year {@code 0000}, whose numeric value is 0; every other value is
     * returned unchanged. Only a field whose schema is {@code io.debezium.time.Year} is passed in.
     *
     * @param value the Connect value of the field
     * @return {@code Integer 0} for the stream value 1900, else {@code value} itself
     */
    public static Object zeroYearValue(Object value) {
        if (value instanceof Number && ((Number) value).longValue() == STREAM_ZERO_YEAR) {
            return 0;
        }
        return value;
    }

    /**
     * Reports a DATETIME fraction with more digits than the bound DateTime,
     * DateTime32 or DateTime64 column keeps (Spec 07.10 section 3.1). ClickHouse
     * keeps the leading digits of the fraction and drops the rest. The value is
     * bound unchanged. Under strict mode the policy refuses the value before the bind.
     *
     * @param value      the bound value; only a {@link Long} micro or milli count is checked
     * @param schemaName the Debezium logical type name of the field
     * @param column     the parsed target column; its scale is the kept fraction width
     * @param policy     the range policy that names the column
     * @return the fraction digits ClickHouse keeps (empty for a DateTime with no
     *         fraction), or null when no digit is dropped or the value is not checked
     * @throws DebeziumConverter.ValueOutOfRangeException under strict mode
     */
    public static String reportFractionTruncation(Object value, String schemaName, ClickHouseColumn column,
                                                  DebeziumConverter.RangePolicy policy) {
        if (!(value instanceof Long) || schemaName == null || column == null) {
            return null;
        }
        int sourceScale;
        if (MicroTimestamp.SCHEMA_NAME.equalsIgnoreCase(schemaName)) {
            sourceScale = 6;
        } else if (Timestamp.SCHEMA_NAME.equalsIgnoreCase(schemaName)) {
            sourceScale = 3;
        } else {
            return null;
        }
        ClickHouseDataType type = column.getDataType();
        if (type != ClickHouseDataType.DateTime && type != ClickHouseDataType.DateTime32
                && type != ClickHouseDataType.DateTime64) {
            return null;
        }
        int targetScale = column.getScale();
        if (targetScale >= sourceScale) {
            return null;
        }
        long fractionUnits = powerOfTen(sourceScale);
        long keptUnits = powerOfTen(sourceScale - targetScale);
        long fraction = Math.floorMod((Long) value, fractionUnits);
        if (fraction % keptUnits == 0) {
            return null;
        }
        // Locale.ROOT: the default locale renders non-ASCII digits under ar-EG/fa-IR, so the
        // report text would not be the digits the operator must compare (Spec 07.10).
        String sourceDigits = String.format(Locale.ROOT, "%0" + sourceScale + "d", fraction);
        String storedDigits = targetScale == 0
                ? ""
                : String.format(Locale.ROOT, "%0" + targetScale + "d", fraction / keptUnits);
        policy.lossy(LossyConversionReporter.Kind.FRACTION_TRUNCATE, sourceDigits, storedDigits);
        return storedDigits;
    }

    /**
     * Reports a BIGINT UNSIGNED value at or above 2^63 bound into a column that
     * cannot hold it (Spec 07.11 section 3.1). Debezium's default
     * {@code bigint.unsigned.handling.mode=long} delivers such a value as a negative
     * long. The bind is unchanged: an {@code Int64} column stores the negative
     * number, a narrower integer column stores its low bits, and a {@code Bool}
     * column stores {@code true}. The report names the unsigned value MySQL held
     * and the value stored. It needs the propagated source type
     * ({@link #DEBEZIUM_SOURCE_COLUMN_TYPE_PARAM}): without it a signed negative
     * BIGINT cannot be told apart. A {@code UInt64} target is restored exactly and
     * is not reported; other targets are outside Spec 07.11 and are not reported.
     *
     * @param value            the bound value; only a negative {@link Long} is checked
     * @param schemaParameters the field schema parameters, may be null
     * @param target           the parsed target ClickHouse type
     * @param policy           the range policy that names the column and the mode
     * @return the text ClickHouse stores when the value is reported, otherwise null
     * @throws DebeziumConverter.ValueOutOfRangeException under strict mode
     */
    public static String reportUnsignedBigintWrap(Object value, Map<String, String> schemaParameters,
                                                  ClickHouseDataType target, DebeziumConverter.RangePolicy policy) {
        if (!(value instanceof Long) || (Long) value >= 0L || schemaParameters == null || target == null) {
            return null;
        }
        if (!"UInt64".equals(getUnsignedClickHouseType(schemaParameters.get(DEBEZIUM_SOURCE_COLUMN_TYPE_PARAM)))) {
            return null;
        }
        long source = (Long) value;
        String sourceText = Long.toUnsignedString(source);
        String stored;
        switch (target) {
            case Bool:
                policy.lossy(LossyConversionReporter.Kind.BOOL_COLLAPSE, sourceText, "true");
                return "true";
            case Int64:
                stored = Long.toString(source);
                break;
            case Int8:
            case Int16:
            case Int32:
            case UInt8:
            case UInt16:
            case UInt32:
                // A negative long fits a signed target only when it is in range; the
                // unsigned targets always take the low bits.
                stored = wrappedText(source, target);
                if (stored == null) {
                    stored = Long.toString(source);
                }
                break;
            default:
                return null;
        }
        policy.lossy(LossyConversionReporter.Kind.INT_WRAP, sourceText, stored);
        return stored;
    }

    private static long powerOfTen(int exponent) {
        long result = 1L;
        for (int i = 0; i < exponent; i++) {
            result *= 10L;
        }
        return result;
    }

    private static boolean isDecimalType(ClickHouseDataType type) {
        return type == ClickHouseDataType.Decimal
                || type == ClickHouseDataType.Decimal32
                || type == ClickHouseDataType.Decimal64
                || type == ClickHouseDataType.Decimal128
                || type == ClickHouseDataType.Decimal256;
    }

    /**
     * The decimal text ClickHouse stores for {@code value} in the narrower
     * integer {@code target} (the low bits, read in the target's signedness), or
     * null when the value fits.
     */
    static String wrappedText(long value, ClickHouseDataType target) {
        switch (target) {
            case Int8:
                return value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE ? null : Long.toString((byte) value);
            case UInt8:
                return value >= 0 && value <= 0xFFL ? null : Long.toString(value & 0xFFL);
            case Int16:
                return value >= Short.MIN_VALUE && value <= Short.MAX_VALUE ? null : Long.toString((short) value);
            case UInt16:
                return value >= 0 && value <= 0xFFFFL ? null : Long.toString(value & 0xFFFFL);
            case Int32:
                return value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE ? null : Long.toString((int) value);
            case UInt32:
                return value >= 0 && value <= 0xFFFFFFFFL ? null : Long.toString(value & 0xFFFFFFFFL);
            default:
                return null;
        }
    }

    /**
     * Binds a ClickHouse geo value (Point/Polygon) in the representation the
     * active JDBC driver understands. The legacy V1 driver accepts the
     * ClickHouseValue object itself but rejects the string form ("Converting
     * [String] to [Point] is not supported"); the V2 driver (0.9.x default)
     * does not know ClickHouseValue objects — it serializes them with
     * toString() into a VALUES clause, producing invalid SQL like
     * "ClickHouseGeoPointValue[(1.,2.)]" — but parses the plain string form
     * "(1.0,2.0)" / "[[(0,0),...]]" natively. Both were verified against a
     * live ClickHouse 24.8 server with clickhouse-jdbc 0.9.8.
     *
     * @param ps the prepared statement.
     * @param index the parameter index.
     * @param geoValue the geo value (ClickHouseGeoPointValue or
     *                 ClickHouseGeoPolygonValue).
     * @throws SQLException if binding fails.
     */
    private static void setGeoValue(PreparedStatement ps, int index,
                                    com.clickhouse.data.ClickHouseValue geoValue)
            throws SQLException {
        boolean v1Driver;
        try {
            // Only the V1 driver's statements implement/wrap the legacy
            // ClickHousePreparedStatement interface.
            v1Driver = ps.isWrapperFor(
                    com.clickhouse.jdbc.ClickHousePreparedStatement.class);
        } catch (SQLException e) {
            v1Driver = false;
        }
        if (v1Driver) {
            ps.setObject(index, geoValue);
        } else {
            ps.setString(index, geoValue.asString());
        }
    }

    // -----------------------------------------------------------------------
    // DDL-string mapping (used by schema reconciliation / ALTER TABLE)
    // -----------------------------------------------------------------------

    /**
     * Maps a Debezium {@link Schema} (Kafka Connect type + optional logical name)
     * to a ClickHouse column DDL type string, always wrapped in {@code Nullable(…)}.
     *
     * <p>This is the centralized DDL-type mapping used by both MySQL DDL parsing
     * (via {@code DataTypeConverter}) and PostgreSQL schema reconciliation
     * (via {@code PostgresSchemaReconciler}). Unlike {@link #getClickHouseDataType}
     * which returns a bare {@link ClickHouseDataType} enum for row-level value
     * conversion, this method returns fully-qualified DDL strings including
     * {@code Nullable(…)} wrapping, precision/scale parameters, and timezone info.
     *
     * <p>Mapping table:
     * <table border="1">
     *   <tr><th>Debezium / Kafka Connect type</th><th>ClickHouse DDL type</th></tr>
     *   <tr><td>INT8</td><td>Nullable(Int8)</td></tr>
     *   <tr><td>INT16</td><td>Nullable(Int16)</td></tr>
     *   <tr><td>INT32</td><td>Nullable(Int32)</td></tr>
     *   <tr><td>INT64</td><td>Nullable(Int64)</td></tr>
     *   <tr><td>FLOAT32</td><td>Nullable(Float32)</td></tr>
     *   <tr><td>FLOAT64</td><td>Nullable(Float64)</td></tr>
     *   <tr><td>BOOLEAN</td><td>Nullable(UInt8)</td></tr>
     *   <tr><td>STRING</td><td>Nullable(String)</td></tr>
     *   <tr><td>BYTES</td><td>Nullable(String)</td></tr>
     *   <tr><td>io.debezium.time.MicroTimestamp</td><td>Nullable(DateTime64(6, 'UTC'))</td></tr>
     *   <tr><td>io.debezium.time.Timestamp</td><td>Nullable(DateTime64(3, 'UTC'))</td></tr>
     *   <tr><td>io.debezium.time.NanoTimestamp</td><td>Nullable(DateTime64(9, 'UTC'))</td></tr>
     *   <tr><td>io.debezium.time.ZonedTimestamp</td><td>Nullable(DateTime64(6, 'UTC'))</td></tr>
     *   <tr><td>io.debezium.time.Date</td><td>Nullable(Date32)</td></tr>
     *   <tr><td>io.debezium.time.MicroTime</td><td>Nullable(String)</td></tr>
     *   <tr><td>org.apache.kafka.connect.data.Decimal</td><td>Nullable(Decimal(p, s))</td></tr>
     *   <tr><td>io.debezium.data.Uuid</td><td>Nullable(UUID)</td></tr>
     *   <tr><td>(unknown / default)</td><td>Nullable(String)</td></tr>
     * </table>
     *
     * @param fieldSchema the Debezium/Kafka-Connect field schema (may be null)
     * @return the ClickHouse column type DDL string (always wrapped in {@code Nullable(…)})
     */
    public static String mapDebeziumSchemaToDDL(Schema fieldSchema) {
        if (fieldSchema == null) {
            return "Nullable(String)";
        }

        // Check the logical type (schema name) first – more specific than the base type
        String logicalType = fieldSchema.name();
        if (logicalType != null) {
            switch (logicalType) {
                case MicroTimestamp.SCHEMA_NAME:       // "io.debezium.time.MicroTimestamp"
                    return "Nullable(DateTime64(6, 'UTC'))";
                case Timestamp.SCHEMA_NAME:            // "io.debezium.time.Timestamp"
                    return "Nullable(DateTime64(3, 'UTC'))";
                case NanoTimestamp.SCHEMA_NAME:         // "io.debezium.time.NanoTimestamp"
                    return "Nullable(DateTime64(9, 'UTC'))";
                case ZonedTimestamp.SCHEMA_NAME:        // "io.debezium.time.ZonedTimestamp"
                    return "Nullable(DateTime64(6, 'UTC'))";
                case Date.SCHEMA_NAME:                 // "io.debezium.time.Date"
                    return "Nullable(Date32)";
                case MicroTime.SCHEMA_NAME:            // "io.debezium.time.MicroTime"
                    // Bound as the formatted text [-]HH:mm:ss.ffffff by
                    // MicroTimeConverter (Spec 07.03 section 3.2), so the
                    // declared type must be String. Declaring Int64 here made
                    // every insert into a reconciled TIME column fail to parse.
                    return "Nullable(String)";
                case Uuid.LOGICAL_NAME:                // "io.debezium.data.Uuid"
                    return "Nullable(UUID)";
                case Json.LOGICAL_NAME:                // "io.debezium.data.Json"
                    return "Nullable(String)";
                case Enum.LOGICAL_NAME:                // "io.debezium.data.Enum"
                    return "Nullable(String)";
                case Bits.LOGICAL_NAME:                // "io.debezium.data.Bits"
                    return "Nullable(String)";
                default:
                    // Fall through to handle Decimal and other logical types below
                    break;
            }

            // Kafka Connect Decimal logical type (used for NUMERIC/DECIMAL columns)
            if (Decimal.LOGICAL_NAME.equals(logicalType)) {
                // Extract precision and scale from schema parameters
                String scaleStr = fieldSchema.parameters() != null
                        ? fieldSchema.parameters().get("scale") : null;
                String precisionStr = fieldSchema.parameters() != null
                        ? fieldSchema.parameters().get("connect.decimal.precision") : null;

                int scale = (scaleStr != null) ? parseIntSafe(scaleStr, 9) : 9;
                int precision = (precisionStr != null) ? parseIntSafe(precisionStr, 38) : 38;

                // ClickHouse Decimal(p, s): p must be >= s and in [1..76]
                if (precision < scale) precision = scale + 1;
                if (precision < 1) precision = 38;

                return String.format("Nullable(Decimal(%d, %d))", precision, scale);
            }
        }

        // Fall back to base Kafka Connect Schema.Type
        Schema.Type baseType = fieldSchema.type();
        if (baseType == null) {
            return "Nullable(String)";
        }

        switch (baseType) {
            case INT8:
                return "Nullable(Int8)";
            case INT16:
                return "Nullable(Int16)";
            case INT32:
                return "Nullable(Int32)";
            case INT64:
                return "Nullable(Int64)";
            case FLOAT32:
                return "Nullable(Float32)";
            case FLOAT64:
                return "Nullable(Float64)";
            case BOOLEAN:
                return "Nullable(UInt8)";
            case STRING:
                return "Nullable(String)";
            case BYTES:
                // BYTES covers BYTEA and Debezium Decimal (already handled above)
                return "Nullable(String)";
            case ARRAY:
                return "Nullable(String)";
            case MAP:
                return "Nullable(String)";
            case STRUCT:
                // Nested structs → JSON string
                return "Nullable(String)";
            default:
                log.warn("mapDebeziumSchemaToDDL: unknown Schema.Type '{}', defaulting to Nullable(String)",
                        baseType);
                return "Nullable(String)";
        }
    }

    /**
     * Parses an integer from a string, returning a default value on failure.
     *
     * @param s            the string to parse
     * @param defaultValue the value to return if parsing fails
     * @return the parsed integer, or {@code defaultValue} on {@link NumberFormatException}
     */
    private static int parseIntSafe(String s, int defaultValue) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
