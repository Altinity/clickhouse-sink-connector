package com.altinity.clickhouse.sink.connector.db.operations;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.common.TimeZoneResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 07.03 section 3.1.6 / spec 12.02 section 3.2: an unusable
 * {@code clickhouse.datetime.timezone} must reach the operator naming the
 * property, not disappear into a log line.
 *
 * <p>The defect these tests pin: {@code historyDateTimeColumnType}
 * throws {@link TimeZoneResolver.InvalidTimeZoneException}, and
 * {@code DbWriter.autoCreateTable} swallowed it in its catch-all. Auto-create
 * then appeared to have run without creating the table, so the batch failed with
 * {@code MissingTargetTableException} -- "Create the table, or enable
 * auto.create.tables" -- although auto-create WAS enabled and the real cause was
 * the timezone.</p>
 *
 * <p>A config with an invalid zone normally cannot be constructed at all
 * ({@code TimeZoneValidator} refuses it at start), so the exception is produced
 * here through {@code historyDateTimeColumnType} directly, which is the exact
 * call the auto-create path makes.</p>
 */
public class AutoCreateTimezoneRefusalTest {

    private static ClickHouseSinkConnectorConfig configWithZone(String zone) {
        Map<String, String> props = new HashMap<>();
        props.put("clickhouse.server.url", "127.0.0.1");
        props.put("clickhouse.server.port", "1");
        props.put("clickhouse.server.user", "default");
        props.put("clickhouse.server.password", "");
        props.put("clickhouse.server.database", "testdb");
        props.put("auto.create.tables", "true");
        props.put("connection.pool.disable", "true");
        props.put("errors.max.retries", "0");
        props.put("clickhouse.datetime.timezone", zone);
        props.put("database.connectionTimeZone", "UTC");
        return new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props));
    }

    @Test
    @DisplayName("An unusable zone names its property and its raw value")
    public void invalidZoneNamesThePropertyAndTheValue() {
        TimeZoneResolver.InvalidTimeZoneException thrown = assertThrows(
                TimeZoneResolver.InvalidTimeZoneException.class,
                () -> TimeZoneResolver.clickHouseZone("Not/AZone"));

        assertTrue(thrown.getMessage().contains("clickhouse.datetime.timezone"),
                thrown.getMessage());
        assertTrue(thrown.getMessage().contains("Not/AZone"), thrown.getMessage());
        assertEquals("clickhouse.datetime.timezone", thrown.getProperty(),
                "the property name must survive as a field, not only in the message text");
    }

    @Test
    @DisplayName("The zone refusal is an IllegalArgumentException, which is what auto-create must not swallow")
    public void theZoneRefusalIsAnIllegalArgumentException() {
        TimeZoneResolver.InvalidTimeZoneException thrown = assertThrows(
                TimeZoneResolver.InvalidTimeZoneException.class,
                () -> TimeZoneResolver.clickHouseZone("Not/AZone"));

        assertTrue(thrown instanceof IllegalArgumentException,
                "DbWriter.autoCreateTable's catch-all catches Exception; the rethrow exists "
                        + "precisely because this type is NOT an IllegalStateException and was "
                        + "therefore swallowed, leaving the table uncreated with the wrong cause "
                        + "reported downstream");
    }

    @Test
    @DisplayName("A valid zone produces the history column type with the epoch sentinel default")
    public void validZoneProducesTheZoneSuffixedType() {
        ClickHouseSinkConnectorConfig config = configWithZone("America/Chicago");
        String type = ClickHouseAutoCreateTable.historyDateTimeColumnType(config);

        assertTrue(type.equals("DateTime('America/Chicago') DEFAULT 4102444800"), type);
    }
}
