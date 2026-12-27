package com.altinity.clickhouse.sink.connector.converters;

import com.altinity.clickhouse.sink.connector.converters.DebeziumConverter.DateConverter;
import com.altinity.clickhouse.sink.connector.converters.DebeziumConverter.RangePolicy;
import com.altinity.clickhouse.sink.connector.converters.DebeziumConverter.TimestampConverter;
import com.altinity.clickhouse.sink.connector.converters.DebeziumConverter.ZonedTimestampConverter;
import com.altinity.clickhouse.sink.connector.metadata.DataTypeRange;
import com.altinity.clickhouse.sink.connector.metadata.TableMetaDataWriter;
import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import com.clickhouse.data.ClickHouseDataType;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Zone x instant matrix for the converter layer (explicit time zones).
 *
 * <p>Nine zones, chosen to cover each offset and transition shape: UTC; America/Chicago (the
 * fall-back overlap of 2026-11-01); America/New_York; Europe/London; Asia/Kolkata (+05:30, no DST);
 * Pacific/Apia (skipped local midnight 2011-12-30); Australia/Lord_Howe (30-minute DST);
 * Pacific/Kiritimati (+14:00); America/St_Johns (-03:30).
 *
 * <p>Every zone is an explicit argument; the JVM default zone never enters any assertion. The
 * expected values are computed independently of the production helpers (BigDecimal FLOOR, LocalDate
 * arithmetic, java.time atZone), so a regression in either side fails the matrix.
 */
class TimeZoneMatrixTest {

    static final List<ZoneId> ZONES = List.of(
            ZoneId.of("UTC"),
            ZoneId.of("America/Chicago"),
            ZoneId.of("America/New_York"),
            ZoneId.of("Europe/London"),
            ZoneId.of("Asia/Kolkata"),
            ZoneId.of("Pacific/Apia"),
            ZoneId.of("Australia/Lord_Howe"),
            ZoneId.of("Pacific/Kiritimati"),
            ZoneId.of("America/St_Johns"));

    /**
     * Epoch milliseconds: the epoch; the second before it (digits path, -0.5 s is not the unbindable
     * second, -1.0 s is); sub-second negatives; the Chicago fall-back overlap (first pass 06:30Z,
     * transition 07:00Z, second pass 07:30Z on 2026-11-01); the 2100 open-row sentinel; and the last
     * millisecond of DateTime64 (2299-12-31T23:59:59.999Z).
     */
    static final List<Long> INSTANTS_MS = List.of(
            0L,
            -500L,
            -1_000L,
            -1_500L,
            -1_000_001L,
            1_793_514_600_000L,
            1_793_516_400_000L,
            1_793_518_200_000L,
            4_102_444_800_000L,
            10_413_791_999_999L);

    static final DateTimeFormatter MILLIS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    /** Independent reference for the epoch bind: whole micros, floored, non-negative integer part zero-padded to 10 digits. */
    static String referenceEpochText(long epochMillis) {
        String plain = new BigDecimal(epochMillis).movePointLeft(3).setScale(6, RoundingMode.FLOOR).toPlainString();
        if (!plain.startsWith("-")) {
            int dot = plain.indexOf('.');
            int intLen = dot >= 0 ? dot : plain.length();
            if (intLen < 10) {
                plain = "0".repeat(10 - intLen) + plain;
            }
        }
        return plain;
    }

    @Test
    void epochBindIsTheFloorToMicrosInEveryZone() {
        for (ZoneId zone : ZONES) {
            for (long ms : INSTANTS_MS) {
                Instant instant = Instant.ofEpochMilli(ms);
                String text = TimestampConverter.instantEpochText(ms, zone);
                if (DebeziumConverter.bindsAsEpochText(ClickHouseDataType.DateTime64, instant)) {
                    assertEquals(referenceEpochText(ms), text, "zone=" + zone + " ms=" + ms);
                } else {
                    // The unbindable second: wall digits in the column zone, as before.
                    assertEquals(instant.atZone(zone).format(MILLIS), text, "zone=" + zone + " ms=" + ms);
                }
            }
        }
    }

    @Test
    void epochBindIsZoneFreeSoEveryZoneWritesTheSameText() {
        for (long ms : INSTANTS_MS) {
            if (!DebeziumConverter.bindsAsEpochText(ClickHouseDataType.DateTime64, Instant.ofEpochMilli(ms))) {
                continue;
            }
            String first = TimestampConverter.instantEpochText(ms, ZONES.get(0));
            for (ZoneId zone : ZONES) {
                assertEquals(first, TimestampConverter.instantEpochText(ms, zone), "zone=" + zone + " ms=" + ms);
            }
        }
    }

    @Test
    void aliasedAndEqualZonesAreTheSameZoneAndDistinctRulesAreNot() {
        for (ZoneId a : ZONES) {
            assertTrue(DebeziumConverter.sameZone(a, a), "reflexive: " + a);
            for (ZoneId b : ZONES) {
                if (DebeziumConverter.sameZone(a, b)) {
                    for (long ms : INSTANTS_MS) {
                        Instant instant = Instant.ofEpochMilli(ms);
                        assertEquals(a.getRules().getOffset(instant), b.getRules().getOffset(instant),
                                "sameZone must imply equal offsets: " + a + " vs " + b + " at " + ms);
                    }
                }
            }
        }
        // P1: Kolkata and Calcutta are two identifiers for one rules value.
        assertTrue(DebeziumConverter.sameZone(ZoneId.of("Asia/Kolkata"), ZoneId.of("Asia/Calcutta")));
        assertFalse(DebeziumConverter.sameZone(ZoneId.of("America/Chicago"), ZoneId.of("UTC")));
    }

    @Test
    void dateTextKeepsTheDayEvenWhereLocalMidnightIsSkipped() {
        // 2011-12-30 is 15338 days after the epoch; Pacific/Apia skipped its local midnight that day.
        int skippedMidnightDay = 15338;
        assertEquals(LocalDate.of(2011, 12, 30),
                DateConverter.convert(skippedMidnightDay, ClickHouseDataType.Date32, RangePolicy.CLAMP));
        for (int day : List.of(-1, 0, 1, 19_000, skippedMidnightDay)) {
            assertEquals(LocalDate.ofEpochDay(day), DateConverter.convert(day, ClickHouseDataType.Date32, RangePolicy.CLAMP));
        }
    }

    @Test
    void zonedTextWithoutAnOffsetIsReadInTheExplicitServerZone() {
        // Debezium emits an offset; the zone-less pattern is a fallback. It must use the explicit
        // server zone argument, never the JVM default, so the result equals java.time in that zone.
        LocalDateTime wall = LocalDateTime.of(2026, 6, 1, 12, 0, 0);
        for (ZoneId zone : ZONES) {
            RangePolicy policy = RangePolicy.of(null, "db.t.ts", 6);
            Instant bound = ZonedTimestampConverter.boundedInstant(wall.format(
                    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")), zone, policy);
            assertEquals(wall.atZone(zone).toInstant(), bound, "zone=" + zone);
        }
    }

    @Test
    void infinitySaturatesToTheFixedValueAndScaleNineToItsOwnBound() {
        // infinity is an out-of-range value, so it saturates like any other: the fixed historical value
        // at every scale up to 8 (ONE stored value per source value across releases), and the scale-9
        // bound only where the representation forces it.
        RangePolicy scale6 = RangePolicy.of(null, "db.t.ts", 6);
        assertEquals(DataTypeRange.DATETIME64_SATURATION_MAX,
                ZonedTimestampConverter.boundedInstant("infinity", ZoneId.of("America/Chicago"), scale6));
        RangePolicy scale9 = RangePolicy.of(null, "db.t.ts", 9);
        assertEquals(Instant.ofEpochSecond(9_223_372_036L, 854_775_807L),
                ZonedTimestampConverter.boundedInstant("infinity", ZoneId.of("Pacific/Kiritimati"), scale9));
        assertNotEquals(DataTypeRange.DATETIME64_SATURATION_MAX, DataTypeRange.dateTime64Max(9));
        assertEquals(DataTypeRange.CLICKHOUSE_MIN_SUPPORTED_DATETIME64,
                ZonedTimestampConverter.boundedInstant("-infinity", ZoneId.of("UTC"), scale6));
    }

    @Test
    @SuppressWarnings("deprecation") // pins the retired helper's scale-6 behaviour so it cannot drift back into use
    void outOfRangeDateTime64TextReadsBackAsTheFixedSaturationValueInEveryServerZone() {
        // A value past the last DateTime64(6) value saturates to the fixed historical value, 2299-12-31 23:59:59
        // with no fraction, at every scale -- not to the per-scale bound (.999999 at scale 6), which is only the
        // acceptance range. The text is wall time in the server zone, so reading it back in that zone is the same
        // instant, which is also what keeps the value a stable ReplacingMergeTree sorting key.
        long beyondMax = 10_413_791_999_999L + 60_000L;
        for (ZoneId zone : ZONES) {
            String text = TimestampConverter.convertWithoutTimeZoneAdjustment(
                    beyondMax, ClickHouseDataType.DateTime64, zone, zone);
            Instant read = LocalDateTime.parse(text, MILLIS).atZone(zone).toInstant();
            assertEquals(10_413_791_999L, read.getEpochSecond(), "zone=" + zone + " text=" + text);
            assertEquals(0, read.getNano() / 1_000_000, "zone=" + zone + " text=" + text);
        }
    }

    @Test
    void kafkaTimestampEpochSecondNamesTheSameInstantInEveryZone() {
        // _timestamp is Nullable(DateTime): a String is parsed in the column's zone (or the server's
        // when the column declares none), so wall-clock text rendered in the CONFIGURED zone stored a
        // shifted instant whenever the configured and server zones differed. The numeric epoch second
        // is the same instant in every zone and reads back the same in every zone (Spec 07.03 3.1.9).
        long instantMs = 1_780_315_200_000L; // 2026-06-01T12:00:00Z
        assertEquals(1_780_315_200L, TableMetaDataWriter.kafkaTimestampEpochSecond(instantMs));
        for (ZoneId zone : ZONES) {
            // Independent reference: render the wall clock in the zone, read it back in that same zone.
            long readBack = LocalDateTime.ofInstant(Instant.ofEpochMilli(instantMs), zone)
                    .atZone(zone).toInstant().getEpochSecond();
            assertEquals(1_780_315_200L, readBack, "zone=" + zone);
        }
    }

    @Test
    void kafkaTimestampEpochSecondDistinguishesTheDstFallBackFold() {
        // America/Chicago on 2024-11-03: 06:30Z is CDT, 07:30Z is CST, and BOTH are 01:30 local.
        // The old wall-clock text rendered one string for both, so ClickHouse stored one instant; the
        // epoch seconds differ by exactly the hour the fold repeats.
        ZoneId chicago = ZoneId.of("America/Chicago");
        long firstMs = 1_730_615_400_000L;  // 2024-11-03T06:30:00Z, first 01:30
        long secondMs = 1_730_619_000_000L; // 2024-11-03T07:30:00Z, second 01:30
        assertEquals(LocalDateTime.ofInstant(Instant.ofEpochMilli(firstMs), chicago),
                LocalDateTime.ofInstant(Instant.ofEpochMilli(secondMs), chicago),
                "precondition: the two instants share one Chicago wall clock");
        assertEquals(3_600L, TableMetaDataWriter.kafkaTimestampEpochSecond(secondMs)
                - TableMetaDataWriter.kafkaTimestampEpochSecond(firstMs),
                "the fold's second pass must not collapse onto the first");
    }

    @Test
    void kafkaTimestampEpochSecondFloorsPreEpochMillis() {
        // Truncating toward zero would name a LATER instant for a negative value; DateTime stores
        // seconds, and the earlier second is the one that contains the instant.
        assertEquals(0L, TableMetaDataWriter.kafkaTimestampEpochSecond(500L));
        assertEquals(-1L, TableMetaDataWriter.kafkaTimestampEpochSecond(-1L));
        assertEquals(-1L, TableMetaDataWriter.kafkaTimestampEpochSecond(-500L));
        assertEquals(-2L, TableMetaDataWriter.kafkaTimestampEpochSecond(-1_001L));
    }

    @Test
    void kafkaTimestampIsBoundAsANumberNotWallClockText() throws Exception {
        // The regression this pins: a String bound to _timestamp Nullable(DateTime) is parsed in the
        // column/server zone (five hours off for a configured!=server zone) and two distinct Kafka
        // timestamps in a DST fall-back fold render to one string. setLong is zone-free.
        AtomicReference<String> setter = new AtomicReference<>();
        AtomicReference<Object> bound = new AtomicReference<>();
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                TimeZoneMatrixTest.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    if ("setLong".equals(method.getName())) {
                        setter.set("setLong");
                        bound.set(args[1]);
                        return null;
                    }
                    if (method.getName().startsWith("set") && args != null && args.length == 2 && args[0] instanceof Integer
                            && ((Integer) args[0]) == 1) {
                        setter.set(method.getName());
                        bound.set(args[1]);
                    }
                    return null;
                });

        ClickHouseStruct record = new ClickHouseStruct();
        record.setTimestamp(1_730_620_200_000L); // 2024-11-03T09:00:00Z
        TableMetaDataWriter.addKafkaMetaData("_timestamp", record, 1, ps);

        assertEquals("setLong", setter.get(), "a String bind is re-parsed in the column's zone");
        assertEquals(1_730_620_200L, bound.get(), "the epoch second of the record timestamp");
    }
}
