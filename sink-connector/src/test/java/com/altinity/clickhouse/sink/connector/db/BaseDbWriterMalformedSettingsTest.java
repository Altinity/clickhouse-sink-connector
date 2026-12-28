package com.altinity.clickhouse.sink.connector.db;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 08.01 section 3.5: {@code clickhouse.jdbc.settings} and
 * {@code clickhouse.jdbc.params} are two parsers of the same
 * {@code key=value,...} shape, and they must agree on what is malformed.
 *
 * <p>Defects these tests pin:</p>
 * <ul>
 *   <li>{@code parseSettingsList} mapped an entry without {@code =} to a null
 *       value, and {@code customSettings} re-emitted it as a bare key --
 *       {@code custom_settings=async_insert,input_format_null_as_default=0,...} --
 *       which the ClickHouse JDBC driver rejects as a malformed setting. The
 *       old code used the user's string verbatim there, so this was a NEW
 *       failure.</li>
 *   <li>{@code splitJdbcProperties} threw with the KEY in the message, so a
 *       trailing-comma config aborted the connector with a message that did not
 *       show the offending property.</li>
 * </ul>
 */
public class BaseDbWriterMalformedSettingsTest {

    @Test
    @DisplayName("A bare setting key in clickhouse.jdbc.settings is refused, naming the entry")
    public void bareSettingKeyIsRefused() {
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> BaseDbWriter.customSettings("async_insert"),
                "emitting a bare key produces a custom_settings string the JDBC driver rejects, so "
                        + "the connector could not connect at all; failing here names the cause");

        assertTrue(thrown.getMessage().contains("async_insert"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("key=value"), thrown.getMessage());
    }

    @Test
    @DisplayName("A bare key among valid entries is refused too, not silently dropped")
    public void bareKeyAmongValidEntriesIsRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> BaseDbWriter.customSettings("async_insert=1,log_comment"),
                "silently dropping the entry would hide the operator's setting; emitting it would "
                        + "break the connection; refusing names it");
    }

    @Test
    @DisplayName("An empty key is refused as well")
    public void emptyKeyIsRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> BaseDbWriter.customSettings("=1"));
    }

    @Test
    @DisplayName("The refusal keeps the raw entry so the operator can find it")
    public void refusalNamesTheRawEntry() {
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> BaseDbWriter.customSettings(" async_insert = 1 , log_comment "));

        assertTrue(thrown.getMessage().contains("log_comment"), thrown.getMessage());
    }

    @Test
    @DisplayName("Valid settings are still merged with the connector defaults")
    public void validSettingsStillMerge() {
        String merged = assertDoesNotThrow(() -> BaseDbWriter.customSettings("async_insert=1"));

        assertTrue(merged.contains("async_insert=1"), merged);
        assertTrue(merged.contains("input_format_null_as_default=0"), merged);
        assertTrue(merged.contains("insert_allow_materialized_columns=1"), merged);
        assertFalse(merged.contains(",,"), merged);
    }

    @Test
    @DisplayName("A null or blank settings list is the default list, not a refusal")
    public void blankListIsTheDefault() {
        org.junit.jupiter.api.Assertions.assertEquals(BaseDbWriter.DEFAULT_CUSTOM_SETTINGS,
                BaseDbWriter.customSettings(null));
        org.junit.jupiter.api.Assertions.assertEquals(BaseDbWriter.DEFAULT_CUSTOM_SETTINGS,
                BaseDbWriter.customSettings("   "));
    }

    @Test
    @DisplayName("splitJdbcProperties quotes the RAW property, not just its key")
    public void splitJdbcPropertiesNamesTheRawProperty() {
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> BaseDbWriter.splitJdbcProperties("ssl=true,oops"));

        assertTrue(thrown.getMessage().contains("oops"), thrown.getMessage());
        assertFalse(thrown.getMessage().contains("ssl=true"),
                "the message quotes the offending entry, not the whole list: " + thrown.getMessage());
    }

    @Test
    @DisplayName("A trailing comma is still skipped, not reported as a malformed entry")
    public void trailingCommaIsSkipped() {
        assertTrue(BaseDbWriter.splitJdbcProperties("ssl=true,").containsKey("ssl"));
        assertDoesNotThrow(() -> BaseDbWriter.customSettings("async_insert=1,"));
    }

    @Test
    @DisplayName("splitJdbcProperties names a stray '=' entry by its raw text")
    public void strayEqualsIsNamedByItsRawText() {
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> BaseDbWriter.splitJdbcProperties("ssl=true,=oops"));

        assertTrue(thrown.getMessage().contains("=oops"), thrown.getMessage());
    }

    /**
     * The refusal must escape {@code createConnection}, not be logged as a generic
     * connection failure.
     *
     * <p>{@code customSettings} is called inside {@code createConnection}'s
     * {@code try}, whose handler reported a bare "Error creating ClickHouse
     * connection" (and, with string concatenation rather than the exception object,
     * without a stack trace). A typo in {@code clickhouse.jdbc.settings} then read
     * as an unreachable server. The validation now runs before the connection
     * attempt, so the message naming the offending entry reaches the operator.</p>
     */
    @Test
    @DisplayName("a malformed clickhouse.jdbc.settings escapes createConnection as IllegalArgumentException")
    public void malformedSettingsEscapeCreateConnection() {
        java.util.Map<String, String> props = new java.util.HashMap<>();
        props.put("clickhouse.server.url", "127.0.0.1");
        props.put("clickhouse.server.port", "1");
        props.put("clickhouse.server.user", "default");
        props.put("clickhouse.server.password", "");
        props.put("clickhouse.server.database", "default");
        props.put("connection.pool.disable", "true");
        props.put("database.connectionTimeZone", "UTC");
        props.put("clickhouse.datetime.timezone", "UTC");
        props.put("clickhouse.jdbc.settings", "async_insert");
        com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig config =
                new com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig(
                        com.altinity.clickhouse.sink.connector.ZoneFixtures.withZones(props));

        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> BaseDbWriter.createConnection("127.0.0.1", BaseDbWriter.DATABASE_CLIENT_NAME,
                        "default", "", BaseDbWriter.SYSTEM_DB, config),
                "the malformed entry must surface as a configuration error, not as a "
                        + "swallowed connection failure returning null");

        assertTrue(thrown.getMessage().contains("async_insert"), thrown.getMessage());
    }
}
