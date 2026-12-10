package com.altinity.clickhouse.debezium.embedded;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Properties;

/**
 * {@code config.keys.strict=true} is enforced on the file-less start too
 * (spec 10.07 section 3.2).
 *
 * <p><b>The gap this closes.</b> {@code ConfigKeyCheck.check} ran only inside
 * {@code loadPropertiesFile}, which is reached only when the process is given a
 * configuration file. A deployment started without one builds its configuration
 * from {@code ConfigurationService.parse()} (the shipped {@code config.properties}
 * plus the process environment) and never checked a key at all, so
 * {@code config.keys.strict=true} was silently a no-op there: a misspelt key
 * started with the default in place, exactly the outcome the check exists to
 * prevent.</p>
 *
 * <p><b>Why the operator's keys are filtered first.</b>
 * {@code EnvironmentConfigurationService.parse()} merges EVERY environment
 * variable into the result, so the parsed set also holds {@code PATH} and
 * {@code JAVA_HOME}. Passing those to the check would report them all as
 * UNKNOWN and, under strict, refuse a start for variables the connector never
 * reads. {@code operatorKeys} keeps the keys that can be configuration -- a
 * connector key has a dot, a shell variable cannot -- and the shipped dotless
 * keys. {@code ConfigKeyCheckTest.everyKeyReadByTheModuleIsKnown} remains the
 * guard that the real key set stays registered.</p>
 */
public class EnvironmentConfigKeyCheckTest {

    /**
     * {@code STRICT_KEY}: the key is package-private in the
     * {@code config} package and this test lives next to the application class
     * whose file-less path it exercises. The literal is the same one
     * {@code ConfigKeyCheckTest.strictKeyIsKnown} pins as known.
     */
    private static final String STRICT_KEY = "config.keys.strict";

    private static Properties env(String... keyValues) {
        Properties p = new Properties();
        for (int i = 0; i < keyValues.length; i += 2) {
            p.setProperty(keyValues[i], keyValues[i + 1]);
        }
        return p;
    }

    /**
     * A file-less start's parsed configuration: a shipped default, a legitimate
     * environment-sourced connector key, and environment noise.
     */
    private static Properties parsedConfiguration(String... extra) {
        Properties p = env(
                // A shipped default with no dot in its name: configuration, not environment.
                "name", "engine",
                "offset.storage.jdbc.table.name", "altinity_sink_connector.replica_source_info",
                "database.hostname", "mysql",
                "TOPIC_PREFIX", "embeddedconnector",
                // Environment noise a file-less start also picks up.
                "PATH", "/usr/local/bin:/usr/bin",
                "JAVA_HOME", "/usr/lib/jvm/java-17",
                "HOSTNAME", "connector-0");
        for (int i = 0; i < extra.length; i += 2) {
            p.setProperty(extra[i], extra[i + 1]);
        }
        return p;
    }

    @Test
    @DisplayName("config.keys.strict=true is enforced on the ConfigurationService.parse() path")
    public void strictIsEnforcedOnTheEnvironmentPath() {
        Properties strict = parsedConfiguration(STRICT_KEY, "true",
                // A misspelt key: the finding the check exists for.
                "offset.table.name", "altinity_sink_connector.replica_source_info");

        IllegalArgumentException e = Assertions.assertThrows(IllegalArgumentException.class,
                () -> ClickHouseDebeziumEmbeddedApplication.checkEnvironmentConfiguration(strict),
                "a file-less start must refuse a misspelt key under config.keys.strict=true");
        Assertions.assertTrue(e.getMessage().contains("offset.table.name"), e.getMessage());
        Assertions.assertTrue(e.getMessage().contains(STRICT_KEY), e.getMessage());
    }

    @Test
    @DisplayName("without strict the same misspelt key only warns, and the start proceeds")
    public void defaultModeWarnsAndProceeds() {
        Properties lenient = parsedConfiguration("offset.table.name", "x");

        Assertions.assertDoesNotThrow(
                () -> ClickHouseDebeziumEmbeddedApplication.checkEnvironmentConfiguration(lenient));
    }

    @Test
    @DisplayName("environment noise (PATH, JAVA_HOME, HOSTNAME) is never judged as a configuration key")
    public void environmentNoiseIsNotChecked() throws Exception {
        Properties keys = ClickHouseDebeziumEmbeddedApplication.operatorKeys(parsedConfiguration());

        Assertions.assertFalse(keys.containsKey("PATH"), keys.toString());
        Assertions.assertFalse(keys.containsKey("JAVA_HOME"), keys.toString());
        Assertions.assertFalse(keys.containsKey("HOSTNAME"), keys.toString());
        // A dotless variable the connector does not ship is environment noise too, even
        // when its name looks connector-ish: a shell cannot export a dot, so it can never
        // be a Debezium, JDBC-store, converter or sink key, and classifying it could only
        // refuse a strict start for a name nothing reads.
        Assertions.assertFalse(keys.containsKey("TOPIC_PREFIX"), keys.toString());
        // The connector keys a file-less start really uses survive: the JDBC store key and
        // the Debezium field, both dotted.
        Assertions.assertEquals("altinity_sink_connector.replica_source_info",
                keys.getProperty("offset.storage.jdbc.table.name"));
        Assertions.assertEquals("mysql", keys.getProperty("database.hostname"));
        // A shipped dotless key (`name`) is configuration even without a dot.
        Assertions.assertEquals("engine", keys.getProperty("name"));
    }

    @Test
    @DisplayName("a strict start whose only non-shipped keys are environment noise is not refused")
    public void strictIsNotTrippedByEnvironmentNoise() {
        Properties strict = parsedConfiguration(STRICT_KEY, "true");

        Assertions.assertDoesNotThrow(
                () -> ClickHouseDebeziumEmbeddedApplication.checkEnvironmentConfiguration(strict),
                "PATH/JAVA_HOME/HOSTNAME must not refuse a strict file-less start");
    }

    @Test
    @DisplayName("an invalid config.keys.strict value refuses the file-less start in every mode")
    public void invalidStrictValueRefusesTheEnvironmentPath() {
        Properties invalid = parsedConfiguration(STRICT_KEY, "yes");

        IllegalArgumentException e = Assertions.assertThrows(IllegalArgumentException.class,
                () -> ClickHouseDebeziumEmbeddedApplication.checkEnvironmentConfiguration(invalid));
        Assertions.assertTrue(e.getMessage().contains(STRICT_KEY), e.getMessage());
    }
}
