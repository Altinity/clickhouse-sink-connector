package com.altinity.clickhouse.sink.connector.converters;

import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.metadata.DataTypeRange;
import com.clickhouse.data.ClickHouseDataType;
import com.clickhouse.data.format.BinaryStreamUtils;
import io.debezium.time.Date;
import io.debezium.time.Timestamp;
import org.apache.kafka.connect.data.Schema;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 07.03 section 3.3: by default ({@code clamp.out.of.range=true}) a
 * value outside the ClickHouse type's range is saturated to the bound and
 * logged at DEBUG only -- never at WARN, which flooded the log on bitemporal
 * schemas (one line per row, then one per column per minute, both measured
 * in production); with {@code clamp.out.of.range=false} the batch fails with
 * an error naming the column, the value and the bounds.
 *
 * <p>Before this, {@code DATETIME '9999-12-31 23:59:59'} -- the customary
 * open-ended sentinel -- was written as {@code 2299-12-31 23:59:59} with no
 * log line and a successful batch.</p>
 */
public class DebeziumConverterRangePolicyTest {

    private static final ZoneId UTC = ZoneId.of("UTC");

    /** Debezium encodes DATETIME digits as a UTC epoch; this is that encoding. */
    private static long datetimeMillis(LocalDateTime digits) {
        return digits.toInstant(ZoneOffset.UTC).toEpochMilli();
    }

    /** The same encoding at the microsecond precision a MySQL {@code DATETIME(6)} carries. */
    private static long datetimeMicros(LocalDateTime digits) {
        Instant instant = digits.toInstant(ZoneOffset.UTC);
        return instant.getEpochSecond() * 1_000_000L + instant.getNano() / 1_000L;
    }

    /** The DateTime64 digits a {@code MicroTimestamp} conversion binds: 8 fraction digits. */
    private static final DateTimeFormatter EIGHT_DIGITS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSSSS");

    /**
     * The instant an epoch-text bind names, {@code <seconds>.<6 fraction digits>}.
     * Seconds and fraction are taken apart before scaling: the 2299 boundary is
     * 1.04e10 seconds, and multiplying that by 1e9 overflows a {@code long}.
     */
    private static Instant epochTextInstant(String bound) {
        BigDecimal[] parts = new BigDecimal(bound).divideAndRemainder(BigDecimal.ONE);
        return Instant.ofEpochSecond(parts[0].longValueExact(),
                parts[1].movePointRight(9).longValueExact());
    }

    /** A configuration that sets {@code clamp.out.of.range} explicitly. */
    // database.connectionTimeZone is pinned to UTC so these tests exercise the range rule alone. An unset
    // value now means the default zone America/Chicago (spec 07.03 section 3.1.6), which shifts the
    // 9999-12-31 23:59:59 sentinel to year 10000 UTC and changes the instant the messages name.
    private static ClickHouseSinkConnectorConfig config(boolean clamp) {
        Map<String, String> props = new HashMap<>();
        props.put("clamp.out.of.range", Boolean.toString(clamp));
        props.put("database.connectionTimeZone", "UTC");
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    /** A configuration that leaves {@code clamp.out.of.range} to its default. */
    private static ClickHouseSinkConnectorConfig defaultConfig() {
        Map<String, String> props = new HashMap<>();
        props.put("database.connectionTimeZone", "UTC");
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    /** Records whatever the mapper binds (setString / setDate / setObject). */
    private static PreparedStatement recording(AtomicReference<Object> bound) {
        InvocationHandler h = (proxy, method, args) -> {
            switch (method.getName()) {
                case "setString":
                case "setDate":
                case "setObject":
                case "setBigDecimal":
                    bound.set(args[1]);
                    return null;
                case "toString":
                    return "RecordingPreparedStatement";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return null;
            }
        };
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class}, h);
    }

    private static Object bindDatetime(ClickHouseSinkConnectorConfig config, LocalDateTime digits,
                                       ClickHouseDataType target) throws Exception {
        AtomicReference<Object> bound = new AtomicReference<>();
        ClickHouseDataTypeMapper.convert(Schema.Type.INT64, Timestamp.SCHEMA_NAME,
                datetimeMillis(digits), 1, recording(bound), config, target, UTC);
        return bound.get();
    }

    private static Object bindDate(ClickHouseSinkConnectorConfig config, LocalDate date,
                                   ClickHouseDataType target) throws Exception {
        AtomicReference<Object> bound = new AtomicReference<>();
        ClickHouseDataTypeMapper.convert(Schema.Type.INT32, Date.SCHEMA_NAME,
                (int) date.toEpochDay(), 1, recording(bound), config, target, UTC);
        return bound.get();
    }

    /**
     * The production default through the mapper: the MySQL sentinel
     * 9999-12-31 23:59:59 does not fit DateTime64 and is stored as the bound,
     * 2299-12-31 23:59:59 -- the value every earlier release stored, so an
     * upgrade never stops replication on it -- and it is not a WARN.
     * An absent configuration means the default too.
     */
    @Test
    @DisplayName("Default: an out-of-range DATETIME is saturated at the mapper, with one WARN")
    public void defaultPolicySaturatesOutOfRangeDatetimeAtTheMapper() throws Exception {
        LossyConversionReporter.resetForTests();
        CapturingAppender appender = captureReporter();
        try {
            LocalDateTime sentinel = LocalDateTime.of(9999, 12, 31, 23, 59, 59);
            assertTrue(DebeziumConverter.RangePolicy.of(defaultConfig(), "db.orders.expires_at").clamps(),
                    "an empty configuration saturates");
            assertTrue(DebeziumConverter.RangePolicy.of(null, "db.orders.expires_at").clamps(),
                    "no configuration at all saturates");

            assertEquals("2299-12-31 23:59:59.000",
                    bindDatetime(defaultConfig(), sentinel, ClickHouseDataType.DateTime64),
                    "the default stores the fixed saturation value the loader and pre-2.11.1 store");
            List<String> warnings = appender.warnings();
            assertEquals(1, warnings.size(), "a saturation under the default is one WARN per column: " + warnings);
            assertTrue(warnings.get(0).contains("9999-12-31T23:59:59Z"), warnings.get(0));

            // In range: unchanged, and no further WARN.
            assertEquals("2024-05-06 07:08:09.000",
                    bindDatetime(defaultConfig(), LocalDateTime.of(2024, 5, 6, 7, 8, 9), ClickHouseDataType.DateTime64));
            assertEquals(1, appender.warnings().size(), "an in-range value is not reported");
        } finally {
            releaseReporter(appender);
        }
    }

    @Test
    @DisplayName("Default: an out-of-range DATE is saturated at the mapper")
    public void defaultPolicySaturatesOutOfRangeDateAtTheMapper() throws Exception {
        assertEquals("2149-06-06",
                bindDate(defaultConfig(), LocalDate.of(9999, 12, 31), ClickHouseDataType.Date),
                "9999-12-31 exceeds Date (max 2149-06-06) and is stored as the bound");
        assertEquals("1900-01-01",
                bindDate(defaultConfig(), LocalDate.of(1000, 1, 1), ClickHouseDataType.Date32),
                "1000-01-01 precedes Date32 (min 1900-01-01) and is stored as the bound");
        assertEquals("2024-05-06",
                bindDate(defaultConfig(), LocalDate.of(2024, 5, 6), ClickHouseDataType.Date));
    }

    /**
     * Rule 1, opted into: with clamp.out.of.range=false the sentinel must fail
     * the batch, not become 2299-12-31 23:59:59.
     */
    @Test
    @DisplayName("clamp.out.of.range=false: an out-of-range DATETIME fails at the mapper instead of being saturated")
    public void strictSettingRejectsOutOfRangeDatetimeAtTheMapper() throws Exception {
        LocalDateTime sentinel = LocalDateTime.of(9999, 12, 31, 23, 59, 59);
        AtomicReference<Object> bound = new AtomicReference<>();

        RuntimeException e = assertThrows(RuntimeException.class, () -> ClickHouseDataTypeMapper.convert(
                Schema.Type.INT64, Timestamp.SCHEMA_NAME, datetimeMillis(sentinel), 1,
                recording(bound), config(false), ClickHouseDataType.DateTime64, UTC),
                "9999-12-31 23:59:59 exceeds DateTime64 (max 2299-12-31 23:59:59); writing the bound "
                        + "stores a value MySQL never held");
        assertTrue(e.getMessage().contains("9999-12-31"), e.getMessage());
        assertTrue(e.getMessage().contains("2299-12-31"), e.getMessage());
        assertTrue(e.getMessage().contains("clamp.out.of.range"), e.getMessage());
        assertNull(bound.get(), "nothing may be bound for a rejected value");

        // In range: unchanged.
        assertEquals("2024-05-06 07:08:09.000",
                bindDatetime(config(false), LocalDateTime.of(2024, 5, 6, 7, 8, 9), ClickHouseDataType.DateTime64));
    }

    @Test
    @DisplayName("clamp.out.of.range=false: an out-of-range DATE fails at the mapper instead of being saturated")
    public void strictSettingRejectsOutOfRangeDateAtTheMapper() throws Exception {
        assertThrows(RuntimeException.class,
                () -> bindDate(config(false), LocalDate.of(9999, 12, 31), ClickHouseDataType.Date),
                "9999-12-31 exceeds Date (max 2149-06-06)");
        assertThrows(RuntimeException.class,
                () -> bindDate(config(false), LocalDate.of(1000, 1, 1), ClickHouseDataType.Date32),
                "1000-01-01 precedes Date32 (min 1900-01-01)");

        assertEquals("2024-05-06",
                bindDate(config(false), LocalDate.of(2024, 5, 6), ClickHouseDataType.Date));
    }

    /** Collects everything DebeziumConverter logs during one call. */
    private static final class CapturingAppender extends AbstractAppender {
        private final List<LogEvent> events = Collections.synchronizedList(new ArrayList<>());

        CapturingAppender() {
            super("capture-range-policy", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            events.add(event.toImmutable());
        }

        List<String> warnings() {
            return atLevel(Level.WARN);
        }

        List<String> atLevel(Level level) {
            List<String> out = new ArrayList<>();
            for (LogEvent e : events) {
                if (e.getLevel() == level) {
                    out.add(e.getMessage().getFormattedMessage());
                }
            }
            return out;
        }
    }

    private static CapturingAppender capture() {
        CapturingAppender appender = new CapturingAppender();
        appender.start();
        ((Logger) LogManager.getLogger(DebeziumConverter.class)).addAppender(appender);
        return appender;
    }

    private static void release(CapturingAppender appender) {
        ((Logger) LogManager.getLogger(DebeziumConverter.class)).removeAppender(appender);
        appender.stop();
    }

    /** Collects what the lossy-conversion reporter logs during one call. */
    private static CapturingAppender captureReporter() {
        CapturingAppender appender = new CapturingAppender();
        appender.start();
        ((Logger) LogManager.getLogger(LossyConversionReporter.class)).addAppender(appender);
        return appender;
    }

    private static void releaseReporter(CapturingAppender appender) {
        ((Logger) LogManager.getLogger(LossyConversionReporter.class)).removeAppender(appender);
        appender.stop();
    }

    /**
     * Rule 2 (spec 07.03 section 3.1.14): a saturation is stored as the bound and
     * is loud, not silent. A column whose every row carries the open-ended
     * sentinel (1,000 saturations here), plus a second column, write exactly one
     * WARN each, naming the column and both values; every saturation is counted
     * under kind range_clamp. The earlier revision (WARN silent, detail at DEBUG)
     * hid a lossy conversion from production logs.
     */
    @Test
    @DisplayName("clamp.out.of.range=true saturates loudly: one WARN per column, every saturation counted")
    public void clampSettingSaturatesLoudlyOncePerColumn() throws Exception {
        LossyConversionReporter.resetForTests();
        CapturingAppender appender = captureReporter();
        try {
            DebeziumConverter.RangePolicy policy = DebeziumConverter.RangePolicy.of(config(true), "db.trades.valid_to");
            assertTrue(policy.clamps());
            long sentinel = datetimeMillis(LocalDateTime.of(9999, 12, 31, 23, 59, 59));
            for (int i = 0; i < 1000; i++) {
                assertEquals("2299-12-31 23:59:59.000", DebeziumConverter.TimestampConverter.convert(
                        sentinel, ClickHouseDataType.DateTime64, UTC, UTC, null, policy));
            }
            DebeziumConverter.RangePolicy other = DebeziumConverter.RangePolicy.of(config(true), "db.orders.expires_at");
            LocalDate date = DebeziumConverter.DateConverter.convert(
                    (int) LocalDate.of(9999, 12, 31).toEpochDay(), ClickHouseDataType.Date32, other);
            assertEquals(LocalDate.parse("2299-12-31"), date);

            assertEquals(1001L, LossyConversionReporter.count(LossyConversionReporter.Kind.RANGE_CLAMP),
                    "every saturation is counted");
            List<String> warns = appender.warnings();
            assertEquals(2, warns.size(), "one WARN per column: " + warns);
            assertTrue(warns.get(0).contains("db.trades.valid_to"), warns.get(0));
            assertTrue(warns.get(0).contains("9999-12-31T23:59:59Z"), warns.get(0));
            assertTrue(warns.get(0).contains("2299-12-31 23:59:59"), warns.get(0));
            assertTrue(warns.get(1).contains("db.orders.expires_at"), warns.get(1));

            // The mapper honours the setting too.
            assertEquals("2299-12-31 23:59:59.000",
                    bindDatetime(config(true), LocalDateTime.of(9999, 12, 31, 23, 59, 59), ClickHouseDataType.DateTime64));
        } finally {
            releaseReporter(appender);
        }
    }

    /** Rule 1: the exception names the column, the value, the type and its bounds. */
    @Test
    @DisplayName("Strict policy names column, value and bounds for every bounded type")
    public void strictPolicyNamesColumnValueAndBounds() {
        DebeziumConverter.RangePolicy strict = DebeziumConverter.RangePolicy.of(config(false), "db.t.c");
        assertTrue(!strict.clamps(), "clamp.out.of.range=false is strict");

        long farFuture = datetimeMillis(LocalDateTime.of(9999, 12, 31, 23, 59, 59));
        DebeziumConverter.ValueOutOfRangeException dt64 = assertThrows(DebeziumConverter.ValueOutOfRangeException.class,
                () -> DebeziumConverter.TimestampConverter.convert(farFuture, ClickHouseDataType.DateTime64, UTC, UTC, null, strict));
        assertTrue(dt64.getMessage().contains("db.t.c"), dt64.getMessage());
        assertTrue(dt64.getMessage().contains("DateTime64"), dt64.getMessage());
        assertTrue(dt64.getMessage().contains("1900-01-01 00:00:00.000000 .. 2299-12-31 23:59:59.999999"), dt64.getMessage());

        long before1970 = datetimeMillis(LocalDateTime.of(1960, 1, 1, 0, 0, 0));
        DebeziumConverter.ValueOutOfRangeException dt32 = assertThrows(DebeziumConverter.ValueOutOfRangeException.class,
                () -> DebeziumConverter.TimestampConverter.convert(before1970, ClickHouseDataType.DateTime, UTC, UTC, null, strict));
        assertTrue(dt32.getMessage().contains("1970-01-01 00:00:00 .. 2106-02-07 06:28:15"), dt32.getMessage());

        assertThrows(DebeziumConverter.ValueOutOfRangeException.class,
                () -> DebeziumConverter.MicroTimestampConverter.convert(farFuture * 1000L, UTC, UTC,
                        ClickHouseDataType.DateTime64, null, strict));

        DebeziumConverter.ValueOutOfRangeException date = assertThrows(DebeziumConverter.ValueOutOfRangeException.class,
                () -> DebeziumConverter.DateConverter.convert((int) LocalDate.of(2200, 1, 1).toEpochDay(),
                        ClickHouseDataType.Date, strict));
        assertTrue(date.getMessage().contains("2200-01-01"), date.getMessage());
        assertTrue(date.getMessage().contains("1970-01-01 .. 2149-06-06"), date.getMessage());

        DebeziumConverter.ValueOutOfRangeException date32 = assertThrows(DebeziumConverter.ValueOutOfRangeException.class,
                () -> DebeziumConverter.DateConverter.convert((int) LocalDate.of(9999, 12, 31).toEpochDay(),
                        ClickHouseDataType.Date32, strict));
        assertTrue(date32.getMessage().contains("1900-01-01 .. 2299-12-31"), date32.getMessage());

        DebeziumConverter.ValueOutOfRangeException zoned = assertThrows(DebeziumConverter.ValueOutOfRangeException.class,
                () -> DebeziumConverter.ZonedTimestampConverter.convert("2338-01-19T03:14:07.99Z", UTC, strict));
        assertTrue(zoned.getMessage().contains("2338-01-19T03:14:07.990Z"), zoned.getMessage());
        // The DateTime64 (epoch text) overload bounds the instant the same way.
        DebeziumConverter.ValueOutOfRangeException zonedEpoch = assertThrows(DebeziumConverter.ValueOutOfRangeException.class,
                () -> DebeziumConverter.ZonedTimestampConverter.convert("2338-01-19T03:14:07.99Z", UTC,
                        ClickHouseDataType.DateTime64, strict));
        assertTrue(zonedEpoch.getMessage().contains("2338-01-19T03:14:07.990Z"), zonedEpoch.getMessage());

        DebeziumConverter.ValueOutOfRangeException decimal = assertThrows(DebeziumConverter.ValueOutOfRangeException.class,
                () -> new DebeziumConverter.BigDecimalConverter().truncate(
                        BinaryStreamUtils.DECIMAL128_MAX.add(BigDecimal.ONE), strict));
        assertTrue(decimal.getMessage().contains("Decimal(38, 0)"), decimal.getMessage());

        // In-range values pass through every bounded converter untouched.
        assertEquals("2021-12-31 19:01:00.000000",
                DebeziumConverter.ZonedTimestampConverter.convert("2021-12-31T19:01:00Z", UTC, strict));
        assertEquals(BigDecimal.TEN, new DebeziumConverter.BigDecimalConverter().truncate(BigDecimal.TEN, strict));
    }

    /**
     * Rule 3 (spec 07.03 section 3.1.14): the policy-less overloads still saturate, and they
     * report like every other saturation, against the column "(unknown column)".
     * The four conversions below share that label, so one WARN is written.
     */
    @Test
    @DisplayName("Legacy overloads saturate and report as unknown-column saturations: one WARN, all counted")
    public void legacyOverloadsSaturateLoudly() {
        LossyConversionReporter.resetForTests();
        CapturingAppender appender = captureReporter();
        try {
            long farFuture = datetimeMillis(LocalDateTime.of(9999, 12, 31, 23, 59, 59));
            assertEquals("2299-12-31 23:59:59.000",
                    DebeziumConverter.TimestampConverter.convert(farFuture, ClickHouseDataType.DateTime64, UTC, UTC));
            assertEquals(LocalDate.parse("2149-06-06"),
                    DebeziumConverter.DateConverter.convert((int) LocalDate.of(2200, 1, 1).toEpochDay(), ClickHouseDataType.Date));
            assertEquals("2299-12-31 23:59:59.000000",
                    DebeziumConverter.ZonedTimestampConverter.convert("2338-01-19T03:14:07.99Z", UTC));
            assertEquals(DataTypeRange.decimalMax(DataTypeRange.DECIMAL128_MAX_PRECISION, 0),
                    new DebeziumConverter.BigDecimalConverter().truncate(BinaryStreamUtils.DECIMAL128_MAX.add(BigDecimal.ONE)));

            List<String> warnings = appender.warnings();
            assertEquals(1, warnings.size(), "one WARN for the unknown-column saturations: " + warnings);
            assertTrue(warnings.get(0).contains("(unknown column)"), warnings.get(0));
            assertEquals(4L, LossyConversionReporter.count(LossyConversionReporter.Kind.RANGE_CLAMP),
                    "each of the four saturations is counted");
        } finally {
            releaseReporter(appender);
        }
    }

    /** Rule 4: PostgreSQL infinity has no finite value to lose; it keeps its saturation under strict too. */
    @Test
    @DisplayName("PostgreSQL infinity literals keep their documented saturation under the strict policy")
    public void infinityKeepsItsSaturation() {
        DebeziumConverter.RangePolicy strict = DebeziumConverter.RangePolicy.STRICT;
        // PostgreSQL infinity is an out-of-range value, so it saturates to the SAME fixed
        // historical value every other out-of-range value stores (Spec 07.03 section 3.1.8),
        // which is what keeps it one sorting key. It still sorts after every real instant.
        assertEquals("2299-12-31 23:59:59.000000",
                DebeziumConverter.ZonedTimestampConverter.convert("infinity", UTC, strict));
        assertEquals("1900-01-01 00:00:00.000000",
                DebeziumConverter.ZonedTimestampConverter.convert("-infinity", UTC, strict));
    }

    @Test
    @DisplayName("A DATE survives a JVM zone whose midnight does not exist: Pacific/Apia skipped 2011-12-30 (Spec 07.03 section 3.1.7)")
    public void dateSurvivesAJvmZoneThatSkipsItsDay() {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Apia"));
            int day = Math.toIntExact(LocalDate.of(2011, 12, 30).toEpochDay());
            assertEquals(LocalDate.of(2011, 12, 30),
                    DebeziumConverter.DateConverter.convert(day, ClickHouseDataType.Date32));
            assertEquals("2011-12-30",
                    DebeziumConverter.DateConverter.convert(day, ClickHouseDataType.Date).toString());
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    @DisplayName("The DateTime64 upper bound is the measured bound of each scale (Spec 07.03 section 3.1.8)")
    public void dateTime64MaxIsTheMeasuredBoundOfEachScale() {
        assertEquals(Instant.ofEpochSecond(DataTypeRange.DATETIME64_MAX, 0), DataTypeRange.dateTime64Max(0));
        assertEquals(Instant.ofEpochSecond(DataTypeRange.DATETIME64_MAX, 999_000_000), DataTypeRange.dateTime64Max(3));
        assertEquals(Instant.ofEpochSecond(DataTypeRange.DATETIME64_MAX, 999_999_000), DataTypeRange.dateTime64Max(6));
        assertEquals(Instant.ofEpochSecond(DataTypeRange.DATETIME64_MAX, 999_999_990), DataTypeRange.dateTime64Max(8));
        // Scale 9 is capped by the Int64 nanosecond count: 2262-04-11 23:47:16.854775807
        assertEquals(Instant.ofEpochSecond(9_223_372_036L, 854_775_807L), DataTypeRange.dateTime64Max(9));
        assertEquals(Long.MAX_VALUE,
                Math.addExact(Math.multiplyExact(9_223_372_036L, 1_000_000_000L), 854_775_807L));
        assertThrows(IllegalArgumentException.class, () -> DataTypeRange.dateTime64Max(10));
        assertThrows(IllegalArgumentException.class, () -> DataTypeRange.dateTime64Max(-1));
    }

    /**
     * The deprecated constant's NAME says "max supported", but its VALUE must stay the historical
     * saturation instant. Pointing it at {@code dateTime64Max(6)} made every caller that still clamps
     * with it store {@code .999999} for one source value while every earlier release stored
     * {@code .000} -- a different ReplacingMergeTree sorting key, the exact regression
     * {@code DATETIME64_SATURATION_MAX} documents (Spec 07.03 section 3.1.8).
     */
    @Test
    @DisplayName("The deprecated max constant is the saturation instant, and both public names agree")
    @SuppressWarnings("deprecation")
    public void deprecatedMaxConstantIsTheSaturationInstant() {
        assertEquals(DataTypeRange.DATETIME64_SATURATION_MAX, DataTypeRange.CLICKHOUSE_MAX_SUPPORTED_DATETIME64,
                "an old caller bound this value for an out-of-range row");
        assertEquals(Instant.ofEpochSecond(DataTypeRange.DATETIME64_MAX, 0),
                DataTypeRange.CLICKHOUSE_MAX_SUPPORTED_DATETIME64,
                "2299-12-31 23:59:59.000 UTC, the value releases before 2.11.1 stored");
        assertEquals(DataTypeRange.DATETIME64_SATURATION_MAX, DataTypeRange.clickHouseMaxSupportedDateTime64(),
                "the method form must not disagree with the field it replaces");
        // The acceptance bound is a different number at scale 6, and that difference is the point.
        assertEquals(Instant.ofEpochSecond(DataTypeRange.DATETIME64_MAX, 999_999_000),
                DataTypeRange.dateTime64Max(6));
        assertNotEquals(DataTypeRange.dateTime64Max(6), DataTypeRange.CLICKHOUSE_MAX_SUPPORTED_DATETIME64,
                "saturation is not acceptance; conflating them splits the sorting key");
    }

    @Test
    @DisplayName("The DateTime64 saturation strings the integration tests compare against are one value at every scale")
    public void dateTime64SaturationStringConstantsAreTheSameAtEveryScale() {
        // A saturated value is stored as the fixed historical value whatever the column's scale, so the strings the
        // integration tests compare against are identical for scales 0..6 -- the per-scale acceptance bound in
        // dateTime64Max(int) is a different rule and must not leak into them.
        String[] constants = {DataTypeRange.DATETIME_MAX, DataTypeRange.DATETIME_1_MAX, DataTypeRange.DATETIME_2_MAX,
                DataTypeRange.DATETIME_3_MAX, DataTypeRange.DATETIME_4_MAX, DataTypeRange.DATETIME_5_MAX,
                DataTypeRange.DATETIME_6_MAX};
        for (int scale = 0; scale < constants.length; scale++) {
            // Timestamp.valueOf(LocalDateTime) and Timestamp#toString do not read the JVM default zone.
            String rendered = java.sql.Timestamp.valueOf(
                    LocalDateTime.ofInstant(DataTypeRange.DATETIME64_SATURATION_MAX, ZoneOffset.UTC)).toString();
            assertEquals(rendered, constants[scale], "scale " + scale);
        }
        assertEquals(DataTypeRange.DATETIME_6_MAX, DataTypeRange.DATETIME64_6_MAX);
        assertEquals(0, DataTypeRange.DATETIME64_SATURATION_MAX.getNano(),
                "the saturation value has no fraction, so no scale truncates it");
    }

    @Test
    @DisplayName("Acceptance is per scale, saturation is the fixed historical value (Spec 07.03 section 3.1.8)")
    public void dateTime64AcceptsPerScaleAndSaturatesToTheFixedValue() throws Exception {
        long sentinel = datetimeMillis(LocalDateTime.of(9999, 12, 31, 23, 59, 59));
        // A value above every scale's range saturates to the same stored value at scales 0, 3 and 6:
        // one source value, one sorting key, so a later tombstone still replaces the row it deletes.
        for (int scale : new int[] {0, 3, 6}) {
            assertEquals("2299-12-31 23:59:59.000", DebeziumConverter.TimestampConverter.convert(sentinel,
                    ClickHouseDataType.DateTime64, UTC, UTC, null,
                    DebeziumConverter.RangePolicy.of(config(true), "db.t.c", scale)), "scale " + scale);
        }

        // Scale 9: the bound is 2262-04-11 23:47:16.854775807. The millisecond rendering
        // truncates it to .854, which is below the bound, so ClickHouse accepts it.
        AtomicReference<Object> bound = new AtomicReference<>();
        ClickHouseDataTypeMapper.convert(Schema.Type.INT64, Timestamp.SCHEMA_NAME, sentinel, 1,
                recording(bound), config(true), ClickHouseDataType.DateTime64, UTC, null,
                DebeziumConverter.RangePolicy.of(config(true), "db.t.c", 9));
        assertEquals("2262-04-11 23:47:16.854", bound.get(),
                "DateTime64(9) must not receive 2299-12-31, which raises DECIMAL_OVERFLOW (code 407)");
    }

    @Test
    @DisplayName("A value inside its scale's range is stored exactly and is not saturated (Spec 07.03 section 3.1.8)")
    public void dateTime64KeepsAValueInsideItsScaleRange() throws Exception {
        // The half of the rule the fixed saturation value must not lose: 2299-12-31 23:59:59.999
        // is representable in DateTime64(3) and must be stored as itself, not pulled to .000.
        long inRange = datetimeMillis(LocalDateTime.of(2299, 12, 31, 23, 59, 59, 999_000_000));
        assertEquals("2299-12-31 23:59:59.999", DebeziumConverter.TimestampConverter.convert(inRange,
                ClickHouseDataType.DateTime64, UTC, UTC, null,
                DebeziumConverter.RangePolicy.of(config(true), "db.t.c", 3)),
                "in range at its own scale, so untouched");

        // And a scale-3 value that IS out of range at scale 3 still saturates to the fixed value.
        assertEquals("2299-12-31 23:59:59.000", DebeziumConverter.TimestampConverter.convert(
                datetimeMillis(LocalDateTime.of(2400, 6, 15, 12, 34, 56)), ClickHouseDataType.DateTime64,
                UTC, UTC, null, DebeziumConverter.RangePolicy.of(config(true), "db.t.c", 3)));
    }

    @Test
    @DisplayName("A DateTime64 instant in the last second of 2299 keeps its fraction; the bound used to zero it (Spec 07.03 section 3.1.8)")
    public void dateTime64BoundIsNotZeroedFraction() {
        // In range at the default scale: kept exactly. The millisecond test with a
        // seconds-only bound stored 23:59:59.000 for every fraction above zero.
        assertEquals("2299-12-31 23:59:59.500000",
                DebeziumConverter.ZonedTimestampConverter.convert("2299-12-31T23:59:59.5Z", UTC));
        assertEquals("2299-12-31 23:59:59.999999",
                DebeziumConverter.ZonedTimestampConverter.convert("2299-12-31T23:59:59.999999Z", UTC));
        // Above the bound: saturated to the fixed historical value, the same one every earlier
        // release and the bulk loader store, so the row stays replaceable across an upgrade.
        assertEquals("2299-12-31 23:59:59.000000",
                DebeziumConverter.ZonedTimestampConverter.convert("2338-01-19T03:14:07.99Z", UTC));
    }

    /**
     * The production shape of the defect this fix removes: a MySQL
     * {@code DATETIME(6)} open-ended sentinel in a
     * {@code DateTime64(6, 'America/Chicago')} column that is part of the
     * table's sorting key.
     *
     * <p>Every release before 2.11.1, and a bulk load that clamps with the same
     * constant, store {@code 2299-12-31 23:59:59} for any out-of-range value.
     * 2.11.1 stored the
     * per-scale bound instead, {@code 2299-12-31 23:59:59.999999}, so one source
     * value had two stored values. Because the column is in the sorting key, a
     * tombstone written after the upgrade no longer replaces the row it deletes
     * and {@code FINAL} returns both -- the extra rows the cross-check reports.</p>
     */
    @Test
    @DisplayName("An out-of-range DateTime64 saturates to the value the loader and every release before 2.11.1 store (Spec 07.03 section 3.1.8)")
    public void outOfRangeSentinelIsTheFixedHistoricalValueAtEveryScale() {
        ZoneId chicago = ZoneId.of("America/Chicago");
        long sentinelMicros = datetimeMicros(LocalDateTime.of(9999, 12, 31, 23, 59, 59));

        // The exact digits the historical clamp substitutes: 2299-12-31 23:59:59, no fraction.
        for (int scale : new int[] {0, 3, 6}) {
            DebeziumConverter.RangePolicy policy =
                    DebeziumConverter.RangePolicy.of(config(true), "db.t.c", scale);
            String digits = DebeziumConverter.MicroTimestampConverter.convert(sentinelMicros, chicago, chicago,
                    ClickHouseDataType.DateTime64, chicago, policy);
            assertTrue(digits.startsWith("2299-12-31 23:59:59.000000"), "scale " + scale + ": " + digits);
        }

        // The value both carriers must agree on, and the value the pre-upgrade rows hold:
        // 10413813599000000 microseconds in an America/Chicago column.
        DebeziumConverter.RangePolicy policy =
                DebeziumConverter.RangePolicy.of(config(true), "db.t.c", 6);
        String digits = DebeziumConverter.MicroTimestampConverter.convert(sentinelMicros, chicago, chicago,
                ClickHouseDataType.DateTime64, chicago, policy);
        // The converter emits six fraction digits; parse exactly what it emitted, so this check fails if the
        // emitted text ever gains a fraction instead of tolerating it.
        Instant stored = LocalDateTime.parse(digits.substring(0, 19) + ".000000",
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS")).atZone(chicago).toInstant();
        assertEquals(10_413_813_599_000_000L,
                Math.addExact(Math.multiplyExact(stored.getEpochSecond(), 1_000_000L),
                        stored.getNano() / 1_000L),
                "the pre-upgrade and bulk-loaded microsecond value in the column's zone");
    }

    /**
     * The digits carrier and the epoch-text carrier must name the same instant,
     * because a column can receive both for the same out-of-range source value
     * (a MySQL {@code DATETIME(6)} arrives as digits, a {@code TIMESTAMP} as a
     * {@code ZonedTimestamp}) and the value is part of the sorting key. They
     * agree only if the saturation instant itself is the fixed constant, not the
     * column's per-scale bound.
     */
    @Test
    @DisplayName("Both carriers of one out-of-range instant saturate to the same instant (Spec 07.03 section 3.1.8)")
    public void bothCarriersSaturateToTheSameInstant() {
        DebeziumConverter.RangePolicy policy =
                DebeziumConverter.RangePolicy.of(config(true), "db.t.c", 6);

        // Digits carrier: the digits 9999-12-31 23:59:59, read in UTC.
        String digits = DebeziumConverter.MicroTimestampConverter.convert(
                datetimeMicros(LocalDateTime.of(9999, 12, 31, 23, 59, 59)), UTC, UTC,
                ClickHouseDataType.DateTime64, UTC, policy);
        // ZonedTimestamp carrier: the same instant, named as ISO-8601 text.
        // Saturated 2299-12-31T23:59:59Z (10413791999 s > MAX_EPOCH_TEXT_SECONDS)
        // falls back to wall-clock digits because ClickHouse 26.8+ rejects 11-digit epoch text.
        String zoned = DebeziumConverter.ZonedTimestampConverter.convert(
                "9999-12-31T23:59:59Z", UTC, ClickHouseDataType.DateTime64, policy);

        assertEquals("2299-12-31 23:59:59.00000000", digits, "digits carrier");
        assertEquals("2299-12-31 23:59:59.000000", zoned, "zoned carrier");
        DateTimeFormatter sixDigits = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS");
        assertEquals(LocalDateTime.parse(digits, EIGHT_DIGITS).toInstant(ZoneOffset.UTC),
                LocalDateTime.parse(zoned, sixDigits).toInstant(ZoneOffset.UTC),
                "one source instant, one stored instant");
    }

    @Test
    @DisplayName("A column's declared DateTime64 scale is read from its type; the default is 6 (Spec 07.03 section 3.1.8)")
    public void dateTime64ScaleIsReadFromTheDeclaredType() {
        assertEquals(3, ClickHouseDataTypeMapper.dateTime64Scale("DateTime64(3)"));
        assertEquals(9, ClickHouseDataTypeMapper.dateTime64Scale("Nullable(DateTime64(9, 'UTC'))"));
        assertEquals(0, ClickHouseDataTypeMapper.dateTime64Scale("DateTime64(0)"));
        assertEquals(6, ClickHouseDataTypeMapper.dateTime64Scale("DateTime64(6)"));
        assertEquals(6, ClickHouseDataTypeMapper.dateTime64Scale("DateTime"));
        assertEquals(6, ClickHouseDataTypeMapper.dateTime64Scale(null));
        assertThrows(IllegalArgumentException.class, () -> ClickHouseDataTypeMapper.dateTime64Scale("DateTime64(10)"));
        assertThrows(IllegalArgumentException.class,
                () -> DebeziumConverter.RangePolicy.of(config(true), "db.t.c", 10));
        assertEquals(9, DebeziumConverter.RangePolicy.of(config(true), "db.t.c", 9).scale());
    }

    @Test
    @DisplayName("A saturated decimal lands on the bound of its own column, which the column can hold (Spec 07.02 section 3.2.1)")
    public void decimalSaturatesToTheBoundOfItsOwnColumn() {
        // ClickHouse accepts at most 38 significant digits for a Decimal128 and rejects the
        // 39-digit Int128 constant in clickhouse-data, so a value saturated to that constant
        // is one the server refuses to store. Measured on 24.8.14:
        //   toDecimal128OrNull('170141183460469231731687303715884105727', 0) -> NULL
        //   toDecimal128OrNull('99999999999999999999999999999999999999',    0) -> the value
        BigDecimal tooWide = new BigDecimal("100000000000000000000000000000000000000");
        assertEquals(new BigDecimal("99999999999999999999999999999999999999"),
                DataTypeRange.decimalMax(38, 0), "38 nines is the largest storable Decimal128");
        assertEquals(DataTypeRange.decimalMax(38, 0),
                new DebeziumConverter.BigDecimalConverter().truncate(tooWide),
                "an unknown column falls back to the widest Decimal128 bound, not the Int128 one");

        // A declared column bounds to ITS precision and scale: Decimal(18, 6) holds
        // 999999999999.999999, twelve integer digits and six fractional ones.
        DebeziumConverter.RangePolicy d18s6 = DebeziumConverter.RangePolicy.of(config(true), "db.t.c", 6, 18, 6);
        assertEquals(new BigDecimal("999999999999.999999"), DataTypeRange.decimalMax(18, 6));
        assertEquals(new BigDecimal("999999999999.999999"),
                new DebeziumConverter.BigDecimalConverter().truncate(new BigDecimal("1234567890123456.5"), d18s6));
        assertEquals(new BigDecimal("-999999999999.999999"),
                new DebeziumConverter.BigDecimalConverter().truncate(new BigDecimal("-1234567890123456.5"), d18s6),
                "the low side is the negation of the same bound");

        // A value the column CAN hold passes through untouched, however many digits it has.
        assertEquals(new BigDecimal("999999999999.999998"),
                new DebeziumConverter.BigDecimalConverter()
                        .truncate(new BigDecimal("999999999999.999998"), d18s6));
        assertEquals(BigDecimal.TEN, new DebeziumConverter.BigDecimalConverter().truncate(BigDecimal.TEN, d18s6));

        // Scale 0 is the whole-number bound, and the fixed-width spellings are the
        // same bounds under another name (measured: Decimal32(2) IS Decimal(9, 2)).
        assertEquals(new BigDecimal("999999999"), DataTypeRange.decimalMax(9, 0));
        assertEquals(new BigDecimal("999999999999999999"), DataTypeRange.decimalMax(18, 0));
        assertThrows(IllegalArgumentException.class, () -> DataTypeRange.decimalMax(0, 0));
        assertThrows(IllegalArgumentException.class, () -> DataTypeRange.decimalMax(77, 0));
        assertThrows(IllegalArgumentException.class, () -> DataTypeRange.decimalMax(10, 11));
        assertThrows(IllegalArgumentException.class, () -> DataTypeRange.decimalMax(10, -1));
    }

    @Test
    @DisplayName("A column's declared Decimal(p, s) is read from its type, so the column decides the bound")
    public void decimalPrecisionScaleIsReadFromTheDeclaredType() {
        assertArrayEquals(new int[]{18, 6}, ClickHouseDataTypeMapper.decimalPrecisionScale("Decimal(18, 6)"));
        assertArrayEquals(new int[]{18, 6}, ClickHouseDataTypeMapper.decimalPrecisionScale("Nullable(Decimal(18, 6))"));
        assertArrayEquals(new int[]{38, 9}, ClickHouseDataTypeMapper.decimalPrecisionScale("Decimal( 38 , 9 )"));
        // The fixed-width spellings carry the same bound: Decimal128(s) is Decimal(38, s).
        assertArrayEquals(new int[]{9, 2}, ClickHouseDataTypeMapper.decimalPrecisionScale("Decimal32(2)"));
        assertArrayEquals(new int[]{18, 3}, ClickHouseDataTypeMapper.decimalPrecisionScale("Decimal64(3)"));
        assertArrayEquals(new int[]{38, 6}, ClickHouseDataTypeMapper.decimalPrecisionScale("Decimal128(6)"));
        assertArrayEquals(new int[]{76, 4}, ClickHouseDataTypeMapper.decimalPrecisionScale("Decimal256(4)"));
        // Not a decimal, or a declaration this reader cannot trust: the caller keeps its default.
        assertNull(ClickHouseDataTypeMapper.decimalPrecisionScale("DateTime64(6, 'UTC')"));
        assertNull(ClickHouseDataTypeMapper.decimalPrecisionScale("String"));
        assertNull(ClickHouseDataTypeMapper.decimalPrecisionScale(null));
        assertNull(ClickHouseDataTypeMapper.decimalPrecisionScale("Decimal(10, 11)"), "scale > precision");
        assertNull(ClickHouseDataTypeMapper.decimalPrecisionScale("Decimal(0, 0)"), "precision 0");
        assertNull(ClickHouseDataTypeMapper.decimalPrecisionScale("Decimal(77, 0)"), "past Decimal256");
    }
}
