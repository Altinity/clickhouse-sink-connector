package com.altinity.clickhouse.sink.connector.validators;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import org.apache.kafka.common.config.ConfigException;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link TopicToTableValidator}: verifies dotted and special-character
 * topic names are accepted, and malformed or duplicate mappings fail loudly with
 * {@link ConfigException} instead of being swallowed.
 */
public class TopicToTableValidatorTest {

    private static final String KEY = "clickhouse.topic2table.map";

    private static Map<String, String> props(String topic2TableMap) {
        Map<String, String> props = new HashMap<>();
        props.put(KEY, topic2TableMap);
        return props;
    }

    @Test
    public void testAcceptsEmptyAndNull() {
        TopicToTableValidator validator = new TopicToTableValidator();
        assertDoesNotThrow(() -> validator.ensureValid(KEY, null));
        assertDoesNotThrow(() -> validator.ensureValid(KEY, ""));
    }

    @Test
    public void testAcceptsDottedAndSpecialCharacterTopics() {
        String validMap = "prod.us-east.db_1.orders_v2:orders_v2, srv-1.app.item$1:item_1";
        TopicToTableValidator validator = new TopicToTableValidator();
        assertDoesNotThrow(() -> validator.ensureValid(KEY, validMap));
        assertDoesNotThrow(() -> new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props(validMap))));
    }

    @Test
    public void testRejectsMalformedFormat() {
        TopicToTableValidator validator = new TopicToTableValidator();
        String[] malformed = {
                "cluster1.topic1",
                "cluster1.topic1:",
                ":table1",
                "a:b:c"
        };
        for (String value : malformed) {
            ConfigException ex = assertThrows(ConfigException.class,
                    () -> validator.ensureValid(KEY, value),
                    () -> "Expected ConfigException for malformed value: " + value);
            assertTrue(ex.getMessage().contains(KEY));
            assertThrows(ConfigException.class,
                    () -> new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props(value))),
                    () -> "Expected ConfigException on config load for malformed value: " + value);
        }
        // Whitespace-only is rejected when passed directly; ConfigDef trims Type.STRING to "" before validation.
        ConfigException ex = assertThrows(ConfigException.class,
                () -> validator.ensureValid(KEY, "   "));
        assertTrue(ex.getMessage().contains(KEY));
    }

    @Test
    public void testRejectsDuplicateTopicOrTable() {
        TopicToTableValidator validator = new TopicToTableValidator();
        String[] duplicates = {
                "cluster1.topic1:table1, cluster1.topic1:table2",
                "cluster1.topic1:table1, cluster2.topic2:table1"
        };
        for (String value : duplicates) {
            ConfigException ex = assertThrows(ConfigException.class,
                    () -> validator.ensureValid(KEY, value),
                    () -> "Expected ConfigException for duplicate value: " + value);
            assertTrue(ex.getMessage().contains(KEY));
            assertThrows(ConfigException.class,
                    () -> new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(props(value))),
                    () -> "Expected ConfigException on config load for duplicate value: " + value);
        }
    }
}
