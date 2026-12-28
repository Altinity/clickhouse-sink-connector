package com.altinity.clickhouse.debezium.embedded.config;

import io.debezium.config.Configuration;
import io.debezium.relational.RelationalDatabaseConnectorConfig;
import io.debezium.relational.TableId;
import io.debezium.connector.mysql.MySqlConnectorConfig;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class TableFilterConfigTest {
    private static final String INCLUDE = RelationalDatabaseConnectorConfig.TABLE_INCLUDE_LIST.name();
    private static final String EXCLUDE = RelationalDatabaseConnectorConfig.TABLE_EXCLUDE_LIST.name();

    private static Properties filters(String include, String exclude) {
        Properties props = new Properties();
        if (include != null) {
            props.setProperty(INCLUDE, include);
        }
        if (exclude != null) {
            props.setProperty(EXCLUDE, exclude);
        }
        return props;
    }

    private static List<String> exclusionErrors(Properties props) {
        List<String> errors = new ArrayList<>();
        RelationalDatabaseConnectorConfig.TABLE_EXCLUDE_LIST.validate(
                Configuration.from(props), (field, value, problem) -> errors.add(problem));
        return errors;
    }

    @Test
    void redundantIncludeNoLongerPreventsTheRequestedExclusion() {
        Properties props = filters(".*", "app\\.blocked");
        assertFalse(exclusionErrors(props).isEmpty(), "pre-fix Debezium configuration must fail");
        assertTrue(TableFilterConfig.removeRedundantInclude(props, INCLUDE, EXCLUDE));
        assertFalse(props.containsKey(INCLUDE));
        assertEquals("app\\.blocked", props.getProperty(EXCLUDE));
        assertTrue(exclusionErrors(props).isEmpty());
        props.setProperty("topic.prefix", "test");
        props.setProperty("database.hostname", "localhost");
        MySqlConnectorConfig config = new MySqlConnectorConfig(Configuration.from(props));
        assertFalse(config.getTableFilters().dataCollectionFilter().isIncluded(new TableId("app", null, "blocked")));
        assertTrue(config.getTableFilters().dataCollectionFilter().isIncluded(new TableId("app", null, "kept")));
    }

    @Test
    void restrictiveIncludeIsNeverSilentlyBroadened() {
        Properties props = filters("app\\.allowed", "app\\.blocked");
        Properties before = (Properties) props.clone();
        assertFalse(TableFilterConfig.removeRedundantInclude(props, INCLUDE, EXCLUDE));
        assertEquals(before, props);
        assertFalse(exclusionErrors(props).isEmpty());
    }

    @Test
    void absentAndBlankExclusionsPreserveTheInclude() {
        for (String exclude : new String[] {null, "", " ", "\t\n"}) {
            Properties props = filters(".*", exclude);
            Properties before = (Properties) props.clone();
            assertFalse(TableFilterConfig.removeRedundantInclude(props, INCLUDE, EXCLUDE));
            assertEquals(before, props);
        }
    }

    @Test
    void absentBlankAndOtherIncludesAreUnchanged() {
        for (String include : new String[] {null, "", " ", "app\\..*", "(?s)app\\..*", ".*,app\\.kept"}) {
            Properties props = filters(include, "app\\.blocked");
            Properties before = (Properties) props.clone();
            assertFalse(TableFilterConfig.removeRedundantInclude(props, INCLUDE, EXCLUDE));
            assertEquals(before, props);
        }
    }

    @Test
    void whitespaceAroundTheUniversalIncludeIsAccepted() {
        Properties props = filters(" \t.*\n", "app\\.blocked");
        assertTrue(TableFilterConfig.removeRedundantInclude(props, INCLUDE, EXCLUDE));
        assertNull(props.getProperty(INCLUDE));
    }

    @Test
    void malformedExclusionStillFailsDebeziumValidation() {
        Properties props = filters(".*", "[");
        assertTrue(TableFilterConfig.removeRedundantInclude(props, INCLUDE, EXCLUDE));
        assertFalse(exclusionErrors(props).isEmpty());
    }

    @Test
    void unrelatedPropertiesArePreservedAndNormalizationIsIdempotent() {
        Properties props = filters(".*", "app\\.blocked");
        props.setProperty("database.include.list", "app");
        props.setProperty("offset.storage", "unchanged");
        assertTrue(TableFilterConfig.removeRedundantInclude(props, INCLUDE, EXCLUDE));
        Properties normalized = (Properties) props.clone();
        assertFalse(TableFilterConfig.removeRedundantInclude(props, INCLUDE, EXCLUDE));
        assertEquals(normalized, props);
        assertEquals("app", props.getProperty("database.include.list"));
        assertEquals("unchanged", props.getProperty("offset.storage"));
    }

    /**
     * The universal include has more than one spelling, and every one of them has
     * to be recognized, or the operator's exclusion cannot be used at all.
     *
     * <p>{@code .*\..*} is the common one: the filter is matched against
     * {@code database.table}, so operators write the qualified form. An inline
     * flag and the anchored forms are the same pattern spelled differently. Before
     * this, only the bare {@code .*} was normalized, so Debezium still refused the
     * start for the include/exclude conflict.</p>
     */
    @Test
    void everyUniversalIncludeSpellingIsNormalized() {
        String[] universal = {
                ".*", " .*\t", "\n.* ", ".*\\..*", " .*\\..* ", "(?i).*", "(?i).*\\..*", "^.*$",
                "^.*\\..*$", "(?i)^.*$", "(?i)^.*\\..*$",
                // Dot-matches-everything and case folding are both no-ops for these bodies.
                "(?s).*", "(?s).*\\..*", "(?s)(?i).*", "(?i)(?s)^.*$",
        };
        for (String include : universal) {
            Properties props = filters(include, "app\\.blocked");
            assertTrue(TableFilterConfig.removeRedundantInclude(props, INCLUDE, EXCLUDE),
                    "universal include must be removed: '" + include + "'");
            assertNull(props.getProperty(INCLUDE), "include removed: '" + include + "'");
            assertEquals("app\\.blocked", props.getProperty(EXCLUDE),
                    "the exclusion is never touched: '" + include + "'");
            assertTrue(exclusionErrors(props).isEmpty(),
                    "Debezium must accept the normalized pair: '" + include + "'");
        }
    }

    /**
     * The no-broadening rule still holds for anything that is not universal: a
     * recognized pattern set is never a licence to drop a restrictive include.
     */
    @Test
    void nonUniversalIncludesAreStillPreserved() {
        String[] restrictive = {
                "app\\..*", ".*\\..*x", "(?i)app\\..*", "^app\\.orders$", "db\\..*,app\\..*",
                "app\\.orders", ".*\\.orders", "app.*", ".*app.*", "(?i)(?!app)\\..*",
                "^.*x$", "a.*\\..*",
                // A flag in the middle of a pattern is never stripped.
                "^.*$(?i)", "(?s)^.*(?-s)$",
        };
        for (String include : restrictive) {
            Properties props = filters(include, "app\\.blocked");
            Properties before = (Properties) props.clone();
            assertFalse(TableFilterConfig.removeRedundantInclude(props, INCLUDE, EXCLUDE),
                    "a restrictive include must never be removed: '" + include + "'");
            assertEquals(before, props, "nothing changed: '" + include + "'");
        }
    }

    /** The bare check, without a Properties round trip. */
    @Test
    void isUniversalIncludeAnswersOnlyForUniversalPatterns() {
        assertTrue(TableFilterConfig.isUniversalInclude(".*"));
        assertTrue(TableFilterConfig.isUniversalInclude(".*\\..*"));
        assertTrue(TableFilterConfig.isUniversalInclude(" (?i).* "));
        assertFalse(TableFilterConfig.isUniversalInclude(null));
        assertFalse(TableFilterConfig.isUniversalInclude(""));
        assertFalse(TableFilterConfig.isUniversalInclude(".*,app\\.kept"));
        assertFalse(TableFilterConfig.isUniversalInclude("app\\..*"));
        assertFalse(TableFilterConfig.isUniversalInclude("["));
    }
}
