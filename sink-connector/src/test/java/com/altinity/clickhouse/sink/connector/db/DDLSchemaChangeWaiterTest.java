package com.altinity.clickhouse.sink.connector.db;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link DDLSchemaChangeWaiter}.
 * Tests the DDL parsing and column name extraction logic.
 */
class DDLSchemaChangeWaiterTest {

    @Test
    void testExtractAddColumnNames() {
        String ddl = "ALTER TABLE `test_db`.`test_table` ADD COLUMN `new_col1` String, ADD COLUMN `new_col2` Int32";
        List<String> columns = DDLSchemaChangeWaiter.extractColumnNames(ddl,
                Pattern.compile("ADD\\s+COLUMN\\s+`?([^`\\s]+)`?", Pattern.CASE_INSENSITIVE));
        assertEquals(2, columns.size());
        assertTrue(columns.contains("new_col1"));
        assertTrue(columns.contains("new_col2"));
    }

    @Test
    void testExtractDropColumnNames() {
        String ddl = "ALTER TABLE `test_db`.`test_table` DROP COLUMN `old_col`";
        List<String> columns = DDLSchemaChangeWaiter.extractColumnNames(ddl,
                Pattern.compile("DROP\\s+COLUMN\\s+`?([^`\\s]+)`?", Pattern.CASE_INSENSITIVE));
        assertEquals(1, columns.size());
        assertEquals("old_col", columns.get(0));
    }

    @Test
    void testExtractUnquotedColumnNames() {
        String ddl = "ALTER TABLE test_db.test_table ADD COLUMN new_col String";
        List<String> columns = DDLSchemaChangeWaiter.extractColumnNames(ddl,
                Pattern.compile("ADD\\s+COLUMN\\s+`?([^`\\s]+)`?", Pattern.CASE_INSENSITIVE));
        assertEquals(1, columns.size());
        assertEquals("new_col", columns.get(0));
    }

    @Test
    void testExtractNoMatchReturnsEmpty() {
        String ddl = "ALTER TABLE test_db.test_table MODIFY COLUMN col1 String";
        List<String> columns = DDLSchemaChangeWaiter.extractColumnNames(ddl,
                Pattern.compile("ADD\\s+COLUMN\\s+`?([^`\\s]+)`?", Pattern.CASE_INSENSITIVE));
        assertTrue(columns.isEmpty());
    }

    @Test
    void testExtractMultipleAddColumns() {
        String ddl = "ALTER TABLE `db`.`tbl` ADD COLUMN `a` Int8, ADD COLUMN `b` String, ADD COLUMN `c` Float64";
        List<String> columns = DDLSchemaChangeWaiter.extractColumnNames(ddl,
                Pattern.compile("ADD\\s+COLUMN\\s+`?([^`\\s]+)`?", Pattern.CASE_INSENSITIVE));
        assertEquals(3, columns.size());
        assertEquals("a", columns.get(0));
        assertEquals("b", columns.get(1));
        assertEquals("c", columns.get(2));
    }

    @Test
    void testWaitForSchemaVisibilityNullInputs() {
        DDLSchemaChangeWaiter waiter = new DDLSchemaChangeWaiter(100, 10);
        // Should not throw on null connection or DDL
        assertDoesNotThrow(() -> waiter.waitForSchemaVisibility(null, "ALTER TABLE db.tbl ADD COLUMN x Int32"));
        assertDoesNotThrow(() -> waiter.waitForSchemaVisibility(null, null));
        assertDoesNotThrow(() -> waiter.waitForSchemaVisibility(null, ""));
    }

    @Test
    void testWaitForSchemaVisibilityNonAlterTable() {
        DDLSchemaChangeWaiter waiter = new DDLSchemaChangeWaiter(100, 10);
        // Non-ALTER TABLE DDL should return immediately (no table matcher match)
        assertDoesNotThrow(() -> waiter.waitForSchemaVisibility(null, "CREATE TABLE db.tbl (id Int32) ENGINE = MergeTree()"));
    }

    @Test
    void testConstructorDefaults() {
        DDLSchemaChangeWaiter waiter = new DDLSchemaChangeWaiter();
        assertEquals(30_000, DDLSchemaChangeWaiter.DEFAULT_TIMEOUT_MS);
        assertEquals(100, DDLSchemaChangeWaiter.DEFAULT_POLL_INTERVAL_MS);
    }

    @Test
    void testCaseInsensitiveExtraction() {
        String ddl = "alter table `DB`.`TBL` add column `MixedCase` String";
        List<String> columns = DDLSchemaChangeWaiter.extractColumnNames(ddl,
                Pattern.compile("ADD\\s+COLUMN\\s+`?([^`\\s]+)`?", Pattern.CASE_INSENSITIVE));
        assertEquals(1, columns.size());
        assertEquals("MixedCase", columns.get(0));
    }

    // ------------------------------------------------------------------
    // Literal- and comment-blind clause matching (the phantom-column defect)
    //
    // A clause keyword phrase inside a COMMENT / DEFAULT literal or inside a
    // SQL comment used to be read as a real clause, so an ADD COLUMN carrying
    // COMMENT 'add column for tracking' expected a column named `for`. No table
    // can ever hold it, so satisfied() stayed false for the whole
    // ddl.schema.change.timeout.ms and the DDL failed TERMINALLY on a change
    // that had in fact been applied.
    // ------------------------------------------------------------------

    @Test
    void singleQuotedCommentDoesNotProduceAPhantomColumn() {
        Map<String, DDLSchemaChangeWaiter.ColumnExpectation> state =
                DDLSchemaChangeWaiter.expectedColumnState(
                        "ALTER TABLE `db1`.`t` ADD COLUMN IF NOT EXISTS c Nullable(String) "
                                + "COMMENT 'add column for tracking'");

        assertEquals(1, state.size(), "only the real column may be expected: " + state);
        assertTrue(state.containsKey("c"), state.toString());
        assertFalse(state.containsKey("for"), "the COMMENT literal is not a clause: " + state);
    }

    @Test
    void singleQuotedCommentWithEscapedQuotesDoesNotProduceAPhantomColumn() {
        // Doubled quote (MySQL '' escape) and backslash-escaped quote.
        Map<String, DDLSchemaChangeWaiter.ColumnExpectation> doubled =
                DDLSchemaChangeWaiter.expectedColumnState(
                        "ALTER TABLE db.t ADD COLUMN x Int32 "
                                + "COMMENT 'it''s fine: drop column ghost, add column phantom'");
        assertEquals(1, doubled.size(), "only x may be expected: " + doubled);
        assertTrue(doubled.containsKey("x"), doubled.toString());

        Map<String, DDLSchemaChangeWaiter.ColumnExpectation> backslash =
                DDLSchemaChangeWaiter.expectedColumnState(
                        "ALTER TABLE db.t ADD COLUMN y Int32 "
                                + "COMMENT 'a \\' drop column ghost'");
        assertEquals(1, backslash.size(), "only y may be expected: " + backslash);
        assertTrue(backslash.containsKey("y"), backslash.toString());
    }

    @Test
    void doubleQuotedCommentDoesNotProduceAPhantomColumn() {
        Map<String, DDLSchemaChangeWaiter.ColumnExpectation> state =
                DDLSchemaChangeWaiter.expectedColumnState(
                        "ALTER TABLE db.t ADD COLUMN x Int32 COMMENT \"drop column ghost\"");

        assertEquals(1, state.size(), "only x may be expected: " + state);
        assertTrue(state.containsKey("x"), state.toString());
    }

    @Test
    void dashDashCommentDoesNotProduceAPhantomColumn() {
        Map<String, DDLSchemaChangeWaiter.ColumnExpectation> state =
                DDLSchemaChangeWaiter.expectedColumnState(
                        "ALTER TABLE db.t ADD COLUMN x Int32 -- drop column ghost, add column phantom\n");

        assertEquals(1, state.size(), "only x may be expected: " + state);
        assertTrue(state.containsKey("x"), state.toString());
        assertFalse(state.containsKey("ghost"), state.toString());
        assertFalse(state.containsKey("phantom"), state.toString());
    }

    @Test
    void hashCommentDoesNotProduceAPhantomColumn() {
        Map<String, DDLSchemaChangeWaiter.ColumnExpectation> state =
                DDLSchemaChangeWaiter.expectedColumnState(
                        "ALTER TABLE db.t ADD COLUMN x Int32 # rename column a to b\n");

        assertEquals(1, state.size(), "only x may be expected: " + state);
        assertTrue(state.containsKey("x"), state.toString());
        assertFalse(state.containsKey("a"), state.toString());
    }

    @Test
    void blockCommentDoesNotProduceAPhantomColumn() {
        Map<String, DDLSchemaChangeWaiter.ColumnExpectation> state =
                DDLSchemaChangeWaiter.expectedColumnState(
                        "ALTER TABLE db.t ADD COLUMN x Int32 /* drop column ghost */");

        assertEquals(1, state.size(), "only x may be expected: " + state);
        assertTrue(state.containsKey("x"), state.toString());
        assertFalse(state.containsKey("ghost"), state.toString());
    }

    @Test
    void realMultiActionAlterStillYieldsEveryClause() {
        Map<String, DDLSchemaChangeWaiter.ColumnExpectation> state =
                DDLSchemaChangeWaiter.expectedColumnState(
                        "ALTER TABLE db.t ADD COLUMN a String, DROP COLUMN b, "
                                + "RENAME COLUMN c TO d, MODIFY COLUMN e Nullable(Int64)");

        assertEquals(5, state.size(), state.toString());
        assertTrue(state.get("a").present);
        assertFalse(state.get("b").present);
        assertFalse(state.get("c").present);
        assertTrue(state.get("d").present);
        assertTrue(state.get("e").present);
        assertEquals("Nullable(Int64)", state.get("e").type);
    }

    @Test
    void multiActionAlterWithACommentOnEveryClauseYieldsOnlyTheRealColumns() {
        Map<String, DDLSchemaChangeWaiter.ColumnExpectation> state =
                DDLSchemaChangeWaiter.expectedColumnState(
                        "ALTER TABLE db.t ADD COLUMN a String COMMENT 'add column fake1', "
                                + "DROP COLUMN b /* drop column fake2 */, "
                                + "MODIFY COLUMN e Nullable(Int64) COMMENT 'drop column fake3'");

        assertEquals(3, state.size(), "only a, b and e: " + state);
        assertTrue(state.containsKey("a"), state.toString());
        // b is EXPECTED to disappear, so the DROP must be recorded as an
        // "absent" expectation -- dropping the key would lose the check.
        assertFalse(state.get("b").present, "b is dropped, so it must be expected absent: " + state);
        assertTrue(state.containsKey("e"), state.toString());
        assertEquals("Nullable(Int64)", state.get("e").type);
    }

    @Test
    void modifyColumnTypeKeepsEnumLabelsQuotedInTheOriginalText() {
        // The mask blanks the literal bodies, so the type must be sliced from
        // the ORIGINAL statement or the Enum labels compared against
        // system.columns would be lost.
        Map<String, DDLSchemaChangeWaiter.ColumnExpectation> state =
                DDLSchemaChangeWaiter.expectedColumnState(
                        "ALTER TABLE db.t MODIFY COLUMN e Enum8('add column'=1, 'b'=2)");

        assertEquals(1, state.size(), state.toString());
        assertEquals("Enum8('add column'=1, 'b'=2)", state.get("e").type);
    }

    @Test
    void quotedIdentifiersSurviveMasking() {
        Map<String, DDLSchemaChangeWaiter.ColumnExpectation> state =
                DDLSchemaChangeWaiter.expectedColumnState(
                        "ALTER TABLE `db`.`t` ADD COLUMN `my col` Nullable(Int32), "
                                + "ADD COLUMN \"dq\" String, ADD COLUMN `a--b` Int32");

        assertTrue(state.containsKey("my col"), state.toString());
        assertTrue(state.containsKey("dq"), "a double-quoted identifier is still a name: " + state);
        assertTrue(state.containsKey("a--b"), "a `--` inside a name is not a comment: " + state);
    }

    @Test
    void maskingPreservesLengthAndLeavesUnrelatedTextUntouched() {
        String ddl = "ALTER TABLE t ADD COLUMN c String COMMENT 'x'";
        String masked = DDLSchemaChangeWaiter.maskStringLiterals(ddl);

        assertEquals(ddl.length(), masked.length(), "offsets must be preserved");
        assertEquals(ddl.substring(0, ddl.indexOf('\'')), masked.substring(0, masked.indexOf('\'')));
        assertEquals(-1, masked.indexOf('x'), "the literal body is blanked: " + masked);
        assertNull(DDLSchemaChangeWaiter.maskStringLiterals(null));
    }

    @Test
    void extractColumnNamesIgnoresClausePhrasesInsideLiterals() {
        List<String> columns = DDLSchemaChangeWaiter.extractColumnNames(
                "ALTER TABLE db.t ADD COLUMN real_col Int32 COMMENT 'add column fake'",
                DDLSchemaChangeWaiter.ADD_COLUMN_PATTERN);

        assertEquals(List.of("real_col"), columns);
    }
}
