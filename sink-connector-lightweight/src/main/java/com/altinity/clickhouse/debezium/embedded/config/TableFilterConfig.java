package com.altinity.clickhouse.debezium.embedded.config;

import java.util.Properties;

/** Preserves an explicit exclusion when the include is redundant (spec 10.08). */
public final class TableFilterConfig {

    /**
     * The include values that match EVERY table, in the spellings an operator
     * actually writes.
     *
     * <p>The universal include is not always the bare {@code .*}. A YAML file may
     * carry surrounding whitespace, and the fully-qualified form {@code .*\..*}
     * is common because the filter is matched against {@code database.table}. An
     * inline case flag ({@code (?i).*}) and the anchored forms ({@code ^.*$},
     * {@code ^.*\..*$}) are the same pattern spelled differently. Recognizing
     * only the bare {@code .*} left every other spelling in place, and Debezium
     * then refuses the start for the include/exclude conflict, so the operator's
     * exclusion could not be used at all.</p>
     *
     * <p>Only these exact spellings are recognized, after trimming and ignoring
     * an inline case flag: anything else keeps BOTH properties. The normaliser
     * narrows the configured capture scope, so it must never do that by guessing
     * at a pattern that is merely close to a universal one.</p>
     */
    private static final String[] UNIVERSAL_INCLUDES = {
            // HARDCODED-OK: these exact regexes are the universal includes being normalized.
            ".*",
            ".*\\..*",
            "^.*$",
            "^.*\\..*$",
    };

    private TableFilterConfig() {
    }

    /**
     * Whether an include value matches every table, whether it is anchored, carries an
     * inline flag at the front, or is written in the {@code database.table} shape.
     *
     * <p>Leading inline groups are consumed one at a time and the rest is matched
     * against {@link #UNIVERSAL_INCLUDES} exactly, so a flag in the MIDDLE of a pattern
     * is never stripped ({@code ^.*$(?i)} is not universal). Two rules keep the
     * normaliser from recognizing something that is not universal:</p>
     *
     * <p>{@code (?i)} (case folding) and {@code (?s)} (dot matches line terminators) are
     * both no-ops for the universal bodies in {@link #UNIVERSAL_INCLUDES}: case folding
     * cannot widen `.`, and a {@code database.table} identifier carries no line
     * terminator, so the include matched exactly the names the exclusion alone would.
     * A flag in the middle of a pattern is never stripped, so {@code ^.*$(?i)} is not
     * universal.</p>
     *
     * @param include the configured {@code table.include.list} value, or null.
     * @return true when the value is one of the recognized universal includes.
     */
    static boolean isUniversalInclude(String include) {
        if (include == null) {
            return false;
        }
        String normalized = include.trim();
        while (normalized.startsWith("(?i)") || normalized.startsWith("(?s)")) {
            normalized = normalized.startsWith("(?i)")
                    ? normalized.substring("(?i)".length()).trim()
                    : normalized.substring("(?s)".length()).trim();
        }
        for (String universal : UNIVERSAL_INCLUDES) {
            if (universal.equals(normalized)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Removes a universal include paired with a non-blank exclusion.
     * Property names come from the caller's Debezium fields, so the decision
     * has no dependency on an engine or driver and can be tested independently.
     *
     * @param props      the connector properties.
     * @param includeKey {@code table.include.list}, as Debezium names it.
     * @param excludeKey {@code table.exclude.list}, as Debezium names it.
     * @return true only when the redundant include was removed
     */
    public static boolean removeRedundantInclude(Properties props, String includeKey, String excludeKey) {
        String include = props.getProperty(includeKey);
        String exclude = props.getProperty(excludeKey);
        if (isUniversalInclude(include) && exclude != null && !exclude.isBlank()) {
            props.remove(includeKey);
            return true;
        }
        return false;
    }
}
