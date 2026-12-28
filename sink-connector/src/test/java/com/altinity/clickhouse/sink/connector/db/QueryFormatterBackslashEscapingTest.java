package com.altinity.clickhouse.sink.connector.db;

import org.apache.commons.lang3.tuple.MutablePair;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 02.01 section 3.5 e / spec 12.03: the value rendered into a history
 * close predicate must denote the value stored in the column.
 *
 * <p>The defect these tests pin:
 * {@code QueryFormatter.formatValueForSql} doubled {@code '} but passed
 * {@code \} through unchanged. A backslash is ClickHouse's escape introducer
 * (<a href="https://clickhouse.com/docs/en/sql-reference/syntax">syntax</a>:
 * "you need to escape at least {@code '} and {@code \}"), so a source primary key
 * of {@code a\'} rendered as {@code 'a\'''}, which ClickHouse reads as an escaped
 * quote: the predicate matches nothing, the previous open row is never closed,
 * and a DELETE writes no row. Source data would also be shaping the statement.</p>
 */
public class QueryFormatterBackslashEscapingTest {

    private static final long SENTINEL = 4102444800L;
    private static final String EVENT = "1793518200";
    private static final long VERSION = 7L;

    /** The rendered predicate fragment for one source primary-key value. */
    private static String deleteSqlWithKey(Object keyValue, String dataType) {
        Map<String, String> columns = Collections.singletonMap("pk", dataType);
        MutablePair<String, Map<String, Integer>> query =
                new QueryFormatter().getInsertQueryForDelete("h.items", columns, "pk", keyValue,
                        String.valueOf(SENTINEL), EVENT, VERSION, "UTC");
        return query.getLeft();
    }

    @Test
    @DisplayName("A backslash in a key value is doubled before the quote is doubled")
    public void backslashIsDoubled() {
        String sql = deleteSqlWithKey("a\\b", "String");

        assertTrue(sql.contains("'a\\\\b'"),
                "ClickHouse reads a single backslash as its escape introducer, so the literal must "
                        + "carry two: " + sql);
        assertFalse(sql.contains("'a\\b'"),
                "a single backslash would escape the next character: " + sql);
    }

    @Test
    @DisplayName("A trailing backslash does not escape the closing quote")
    public void trailingBackslashIsEscaped() {
        String sql = deleteSqlWithKey("foo\\", "String");

        assertTrue(sql.contains("'foo\\\\'"),
                "with one backslash the closing quote would be escaped and the statement would be "
                        + "malformed: " + sql);
    }

    @Test
    @DisplayName("A value with both a backslash and a quote keeps both escapes, backslash first")
    public void backslashAndQuoteTogether() {
        String sql = deleteSqlWithKey("a\\b'c", "String");

        // a\b'c  ->  a\\b''c
        assertTrue(sql.contains("'a\\\\b''c'"),
                "the backslash must be doubled FIRST, then the quote; the other order re-escapes "
                        + "the backslashes it just added: " + sql);
    }

    @Test
    @DisplayName("A value that ends with a backslash and contains a quote stays a single literal")
    public void trailingBackslashAndQuote() {
        String sql = deleteSqlWithKey("a\\'", "String");

        // a\'  ->  a\\''  (escaped backslash, then the doubled quote)
        assertTrue(sql.contains("'a\\\\'''"),
                "the old rendering produced 'a\\''', where \\' was read as an escaped quote and "
                        + "the literal no longer denoted the key: " + sql);
    }

    @Test
    @DisplayName("An injection payload shaped by source data cannot leave the predicate")
    public void injectionPayloadStaysInsideTheLiteral() {
        String sql = deleteSqlWithKey("a\\' OR 1=1 OR \\'", "String");

        // a\' OR 1=1 OR \'  ->  a\\'' OR 1=1 OR \\''
        assertTrue(sql.contains("'a\\\\'' OR 1=1 OR \\\\''"),
                "the payload's quotes are doubled and its backslashes are doubled, so the whole "
                        + "payload is one string literal of source data, not SQL: " + sql);
        // The doubled quotes are what keeps the literal closed exactly once.
        assertFalse(sql.contains("\\' OR 1=1 OR \\'"),
                "the old rendering left \\' sequences that terminate the literal early: " + sql);
    }

    @Test
    @DisplayName("Numeric keys are still rendered unquoted")
    public void numericKeysAreUnquoted() {
        String sql = deleteSqlWithKey(42, "Int32");

        assertTrue(sql.contains("`pk`=42"), "a numeric key stays an unquoted number: " + sql);
        assertFalse(sql.contains("'42'"), sql);
    }

    @Test
    @DisplayName("A plain string key is unchanged by the new escaping")
    public void plainStringKeyIsUnchanged() {
        String sql = deleteSqlWithKey("abc", "String");

        assertTrue(sql.contains("'abc'"), sql);
    }

    @Test
    @DisplayName("A quote-only value is doubled exactly as before")
    public void quoteOnlyValueIsUnchanged() {
        String sql = deleteSqlWithKey("a'b", "String");

        assertTrue(sql.contains("'a''b'"), sql);
    }
}
