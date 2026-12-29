package com.altinity.clickhouse.sink.connector.db;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Utility that waits for DDL schema changes (ALTER TABLE ADD/DROP/RENAME/MODIFY COLUMN)
 * to become visible in ClickHouse's {@code system.columns} before returning.
 *
 * <p>This class addresses a race condition (GitHub issue #1222) where the
 * connector executes an ALTER TABLE and then immediately reads column
 * metadata. If the ALTER hasn't propagated yet, the connector builds
 * INSERT statements using a stale column list, silently dropping values
 * for newly added columns.</p>
 *
 * <p>The waiter polls {@code system.columns} in a tight loop with
 * configurable timeout and interval. The strict form
 * ({@link #awaitSchemaVisibility(Connection, String, String)}) FAILS when the
 * change does not become visible: proceeding would write rows against a stale
 * schema.</p>
 */
public class DDLSchemaChangeWaiter {

    private static final Logger log = LogManager.getLogger(DDLSchemaChangeWaiter.class);

    /** Default max wait time (ms) for a schema change to become visible. */
    public static final long DEFAULT_TIMEOUT_MS = 30_000;

    /** Default polling interval (ms) between visibility checks. */
    public static final long DEFAULT_POLL_INTERVAL_MS = 100;

    /**
     * Matches a quoted identifier -- backtick-quoted (doubled backtick = literal) or
     * double-quoted (doubled double quote = literal) -- or an unquoted column name.
     *
     * <p>The double-quoted form is here because {@link #maskStringLiterals(String)} blanks the
     * body of every double-quoted region: a double-quoted COLUMN NAME is still capturable
     * this way (the capture is sliced from the original statement), while a double-quoted
     * string literal in a comment or default can no longer be mistaken for a name.</p>
     */
    private static final String COLUMN_IDENTIFIER_REGEX =
            "(`(?:[^`]|``)+`|\"(?:[^\"]|\"\")+\"|[^`\"\\s,;]+)";

    /**
     * Regex to extract column names from ALTER TABLE ... ADD COLUMN statements.
     * Matches both backtick-quoted (including spaces, commas, or escaped backticks) and unquoted
     * column names.
     *
     * <p>The optional {@code IF NOT EXISTS} is consumed as part of the prefix,
     * not captured as the column name. Without that, the generated DDL
     * {@code ADD COLUMN IF NOT EXISTS ship_spec Nullable(String)} yields the
     * literal column {@code IF}, which never appears in
     * {@code system.columns} -- so the waiter polls a name that cannot exist
     * until it times out, and the real column is never waited for at all.</p>
     *
     * <p>An unquoted name stops before a comma or semicolon, so
     * {@code DROP COLUMN a, DROP COLUMN b} yields {@code a}, not {@code a,}.</p>
     */
    static final Pattern ADD_COLUMN_PATTERN = Pattern.compile(
            "ADD\\s+COLUMN\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?" + COLUMN_IDENTIFIER_REGEX,
            Pattern.CASE_INSENSITIVE
    );

    /**
     * Regex to extract column names from ALTER TABLE ... DROP COLUMN.
     *
     * <p>Consumes the optional {@code IF EXISTS} for the same reason as
     * {@link #ADD_COLUMN_PATTERN}.</p>
     */
    static final Pattern DROP_COLUMN_PATTERN = Pattern.compile(
            "DROP\\s+COLUMN\\s+(?:IF\\s+EXISTS\\s+)?" + COLUMN_IDENTIFIER_REGEX,
            Pattern.CASE_INSENSITIVE
    );

    /**
     * Regex to extract the old and new name of
     * {@code RENAME COLUMN [IF EXISTS] old TO new}.
     */
    static final Pattern RENAME_COLUMN_PATTERN = Pattern.compile(
            "RENAME\\s+COLUMN\\s+(?:IF\\s+EXISTS\\s+)?" + COLUMN_IDENTIFIER_REGEX
                    + "\\s+TO\\s+" + COLUMN_IDENTIFIER_REGEX,
            Pattern.CASE_INSENSITIVE
    );

    /**
     * Regex to extract the column of {@code MODIFY COLUMN [IF EXISTS] name <type> ...}; the
     * type, when there is one, is read from the text that follows the match.
     */
    static final Pattern MODIFY_COLUMN_PATTERN = Pattern.compile(
            "MODIFY\\s+COLUMN\\s+(?:IF\\s+EXISTS\\s+)?" + COLUMN_IDENTIFIER_REGEX,
            Pattern.CASE_INSENSITIVE
    );

    /**
     * Regex to extract the target of {@code ALTER TABLE [IF EXISTS] [db.]table}. Each identifier
     * is backtick-quoted (a doubled backtick is a literal one) or a bare word; the database is
     * optional.
     */
    private static final Pattern ALTER_TABLE_PATTERN = Pattern.compile(
            "ALTER\\s+TABLE\\s+(?:IF\\s+EXISTS\\s+)?(`(?:[^`]|``)+`|[^\\s`.,;]+)"
                    + "(?:\\.(`(?:[^`]|``)+`|[^\\s`.,;]+))?",
            Pattern.CASE_INSENSITIVE
    );

    /** Keywords that can follow a column name in place of a type. */
    private static final Pattern TYPE_STOP_WORD = Pattern.compile(
            "(?:DEFAULT|MATERIALIZED|ALIAS|EPHEMERAL|COMMENT|CODEC|TTL|SETTINGS|AFTER|FIRST|REMOVE|MODIFY)\\b",
            Pattern.CASE_INSENSITIVE
    );

    /** Matches an {@code IF EXISTS} guard inside a RENAME/MODIFY COLUMN clause. */
    private static final Pattern IF_EXISTS_PATTERN = Pattern.compile(
            "\\bIF\\s+EXISTS\\b",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * Every clause pattern above searches the statement for a keyword phrase
     * followed by an identifier. None of them knows what a string literal or a
     * comment is, so a keyword phrase inside {@code COMMENT '...'},
     * {@code DEFAULT '...'}, {@code -- ...}, {@code # ...} or {@code /* ... *}{@code /}
     * matched as if it were a clause: an ADD COLUMN carrying
     * {@code COMMENT 'add column for tracking'} produced the phantom column
     * {@code for}, which no table can ever hold, so {@code satisfied()} stayed
     * false for the whole {@code ddl.schema.change.timeout.ms} and the DDL
     * failed terminally on a schema change that had in fact been applied.
     *
     * <p>The statement is therefore masked first: every character inside a
     * single-quoted literal or a comment is replaced by a space, which is the
     * same length, so a match found in the masked text has the same offsets in
     * the original and the captured name (and the type after it) is sliced from
     * the ORIGINAL text. Masking the original in place would destroy the type
     * of a {@code MODIFY COLUMN e Enum8('add column'=1, 'b'=2)}, whose quoted
     * labels are part of the type {@code normalizeType} compares against
     * {@code system.columns}; slicing keeps them byte for byte.</p>
     *
     * <p>Quoted identifiers are never masked: backticks (and double quotes,
     * which ClickHouse also accepts as identifier quoting) are skipped as a
     * whole, so a quote or a {@code --} inside a column name does not open a
     * literal or a comment, and the column patterns still capture the name.</p>
     */
    private static final char MASK_CHAR = ' ';

    private final long timeoutMs;
    private final long pollIntervalMs;

    /**
     * Thrown when a DDL's schema change is not visible in {@code system.columns} within the
     * timeout (or the wait is interrupted). The connector must not go on writing rows against a
     * ClickHouse schema that does not match the source, so this is fail-closed.
     */
    public static class SchemaVisibilityTimeoutException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public SchemaVisibilityTimeoutException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** What a DDL leaves true of one column once the whole statement has been applied. */
    static final class ColumnExpectation {
        /** True when the column must exist afterwards, false when it must be gone. */
        final boolean present;
        /** The type the column must have afterwards, or null when it is not checked. */
        final String type;
        /**
         * True when the clause carried {@code IF EXISTS}, so ClickHouse treats an absent column
         * (e.g. during replay after a subsequent drop) as a no-op rather than a missing change.
         */
        final boolean ifExists;

        ColumnExpectation(boolean present, String type) {
            this(present, type, false);
        }

        ColumnExpectation(boolean present, String type, boolean ifExists) {
            this.present = present;
            this.type = type;
            this.ifExists = ifExists;
        }

        @Override
        public String toString() {
            if (!present) {
                return "absent";
            }
            String base = "present" + (type == null ? "" : " as " + type);
            return ifExists ? base + " (if exists)" : base;
        }
    }

    /** Creates a waiter with default timeout and poll interval. */
    public DDLSchemaChangeWaiter() {
        this(DEFAULT_TIMEOUT_MS, DEFAULT_POLL_INTERVAL_MS);
    }

    /**
     * Creates a waiter with custom timeout and poll interval.
     *
     * @param timeoutMs      Maximum time to wait for visibility (ms).
     * @param pollIntervalMs Time between polls (ms).
     */
    public DDLSchemaChangeWaiter(long timeoutMs, long pollIntervalMs) {
        this.timeoutMs = timeoutMs;
        this.pollIntervalMs = pollIntervalMs;
    }

    /**
     * Lenient form of {@link #awaitSchemaVisibility(Connection, String, String)}: a timeout is
     * logged and reported as {@code false} instead of thrown. Callers that must not write
     * against a stale schema use the strict form.
     *
     * @param conn An active JDBC connection to the ClickHouse server.
     * @param ddl  The DDL statement that was just executed.
     * @return true when the change is visible (or there is nothing to wait for); false on timeout
     */
    public boolean waitForSchemaVisibility(Connection conn, String ddl) {
        return waitForSchemaVisibility(conn, ddl, null);
    }

    /**
     * Lenient form with a session database for an unqualified table; see
     * {@link #waitForSchemaVisibility(Connection, String)}.
     */
    public boolean waitForSchemaVisibility(Connection conn, String ddl, String defaultDatabase) {
        try {
            awaitSchemaVisibility(conn, ddl, defaultDatabase);
            return true;
        } catch (SchemaVisibilityTimeoutException e) {
            log.warn("{} Proceeding anyway (lenient wait) -- data loss may occur for these columns.",
                    e.getMessage());
            return false;
        }
    }

    /** Strict wait without a session database; see {@link #awaitSchemaVisibility(Connection, String, String)}. */
    public void awaitSchemaVisibility(Connection conn, String ddl) {
        awaitSchemaVisibility(conn, ddl, null);
    }

    /**
     * Waits until the column changes of an {@code ALTER TABLE} are visible in
     * {@code system.columns}, and FAILS when they are not within the timeout.
     *
     * <p>The statement's NET effect per column is awaited: a column added, dropped, renamed
     * (the old name gone, the new one there) or modified (present, with the new type when the
     * statement declares one). A column dropped and re-added by one statement is expected
     * PRESENT, not both absent and present. A DDL with no column clause waits a short fixed
     * delay.</p>
     *
     * @param conn            An active JDBC connection to the ClickHouse server.
     * @param ddl             The DDL statement that was just executed.
     * @param defaultDatabase The database of an unqualified {@code ALTER TABLE tbl}; may be null,
     *                        in which case such a statement cannot be checked and is skipped.
     * @throws SchemaVisibilityTimeoutException when the change is not visible in time, or the wait
     *                                          is interrupted
     */
    public void awaitSchemaVisibility(Connection conn, String ddl, String defaultDatabase) {
        if (conn == null || ddl == null || ddl.isEmpty()) {
            return;
        }

        String[] target = parseAlterTarget(ddl, defaultDatabase);
        if (target == null) {
            return;
        }
        String database = target[0];
        String table = target[1];

        Map<String, ColumnExpectation> expected = expectedColumnState(ddl);
        if (expected.isEmpty()) {
            log.info("DDL does not contain a parseable column change; " +
                    "applying {}ms safety delay for: {}", pollIntervalMs * 5, ddl);
            try {
                Thread.sleep(pollIntervalMs * 5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        awaitColumns(conn, database, table, expected);
    }

    /**
     * The database and table an {@code ALTER TABLE} names, unquoted; an unqualified table's
     * database falls back to {@code defaultDatabase}.
     *
     * @return {database, table}, or null when the statement is not an ALTER TABLE or no
     *         database can be determined
     */
    static String[] parseAlterTarget(String ddl, String defaultDatabase) {
        Matcher m = ALTER_TABLE_PATTERN.matcher(maskStringLiterals(ddl));
        if (!m.find()) {
            return null;
        }
        String first = originalGroup(ddl, m, 1);
        String second = m.group(2) == null ? null : originalGroup(ddl, m, 2);
        first = unquote(first);
        second = second == null ? null : unquote(second);
        String database = second == null ? defaultDatabase : first;
        String table = second == null ? first : second;
        if (database == null || database.isEmpty()) {
            log.warn("ALTER TABLE {} names no database and no session database is known; "
                    + "its schema change cannot be awaited: {}", table, ddl);
            return null;
        }
        return new String[]{database, table};
    }

    /**
     * Removes the quoting of a captured identifier: backticks (a doubled backtick is one
     * literal backtick) or double quotes (a doubled double quote is one literal double quote,
     * ClickHouse accepts both as identifier quoting).
     */
    private static String unquote(String identifier) {
        if (identifier.length() >= 2) {
            if (identifier.startsWith("`") && identifier.endsWith("`")) {
                return identifier.substring(1, identifier.length() - 1).replace("``", "`");
            }
            if (identifier.startsWith("\"") && identifier.endsWith("\"")) {
                return identifier.substring(1, identifier.length() - 1).replace("\"\"", "\"");
            }
        }
        return identifier;
    }

    /**
     * Replaces the body of every string literal and every comment with spaces, keeping the
     * length and every character position, so a pattern match found on the masked text has the
     * same offsets in the original statement.
     *
     * <p>Masked (replaced by {@link #MASK_CHAR}, length preserved):
     * <ul>
     *   <li>single-quoted literals ({@code 'add column x'}) and double-quoted ones
     *       ({@code "drop column y"}), with both MySQL escape forms honoured:
     *       {@code \'} / {@code \"} (a backslash escapes the next character, whatever it
     *       is) and the doubled quote {@code ''} / {@code ""};</li>
     *   <li>{@code -- ...} and {@code # ...} comments, to the end of the line, and
     *       {@code /* ... *}{@code /} comments, exactly as the target server's lexer reads
     *       them.</li>
     * </ul>
     *
     * <p>NOT masked: backticked identifiers. A backticked name is skipped as a whole, so a
     * {@code '}, a {@code --} or a {@code /*} inside it cannot open a literal or a comment,
     * and the column patterns still capture the name they match ({@code ADD COLUMN `my col`},
     * {@code `a--b`}). Masking a name would leave nothing to capture.</p>
     *
     * <p>A literal or comment that is never closed masks to the end of the statement, which
     * is the safe direction: a clause phrase cannot be matched inside text that does not
     * parse as a closure anyway.</p>
     *
     * @param ddl the statement, may be null
     * @return an equal-length copy with every literal body and comment blanked, or null when
     *         {@code ddl} is null
     */
    static String maskStringLiterals(String ddl) {
        if (ddl == null) {
            return null;
        }
        char[] masked = ddl.toCharArray();
        int n = masked.length;
        int i = 0;
        while (i < n) {
            char c = masked[i];
            if (c == '`') {
                // A quoted identifier: skip it whole so its contents are neither masked nor
                // able to open a literal or a comment. A doubled backtick is a literal one.
                i++;
                while (i < n) {
                    if (masked[i] == '`') {
                        if (i + 1 < n && masked[i + 1] == '`') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
            } else if (c == '\'' || c == '"') {
                i = maskQuoted(masked, i, c);
            } else if (c == '-' && i + 1 < n && masked[i + 1] == '-') {
                i = maskToEndOfLine(masked, i);
            } else if (c == '#') {
                i = maskToEndOfLine(masked, i);
            } else if (c == '/' && i + 1 < n && masked[i + 1] == '*') {
                i = maskBlockComment(masked, i);
            } else {
                i++;
            }
        }
        return new String(masked);
    }

    /**
     * Masks one quoted region starting at {@code start} (the opening quote) and returns the
     * index just after its closing quote, or the end of the input when it is never closed.
     *
     * <p>The opening and closing quotes are KEPT and only the body is blanked: ClickHouse
     * accepts a double-quoted identifier as well as a backticked one, and the column
     * patterns must still be able to capture {@code ADD COLUMN "c"} -- the body comes back
     * from the original statement by offset, so {@code "c"} masks to {@code " "} and stays
     * a capturable name, while a double-quoted STRING literal in a {@code COMMENT} or
     * {@code DEFAULT} no longer carries the clause phrase it used to be searched for.</p>
     */
    private static int maskQuoted(char[] masked, int start, char quote) {
        int n = masked.length;
        int i = start + 1;
        while (i < n) {
            char c = masked[i];
            if (c == '\\' && i + 1 < n) {
                masked[i] = MASK_CHAR;
                masked[i + 1] = MASK_CHAR;
                i += 2;
            } else if (c == quote) {
                if (i + 1 < n && masked[i + 1] == quote) {
                    masked[i] = MASK_CHAR;
                    masked[i + 1] = MASK_CHAR;
                    i += 2;
                } else {
                    return i + 1;
                }
            } else {
                masked[i] = MASK_CHAR;
                i++;
            }
        }
        return i;
    }

    /** Masks from {@code start} to (not including) the end of the line. */
    private static int maskToEndOfLine(char[] masked, int start) {
        int i = start;
        while (i < masked.length && masked[i] != '\n' && masked[i] != '\r') {
            masked[i] = MASK_CHAR;
            i++;
        }
        return i;
    }

    /** Masks a {@code /* ... *}{@code /} comment including its markers. */
    private static int maskBlockComment(char[] masked, int start) {
        int n = masked.length;
        int i = start;
        while (i < n) {
            if (masked[i] == '*' && i + 1 < n && masked[i + 1] == '/') {
                masked[i] = MASK_CHAR;
                masked[i + 1] = MASK_CHAR;
                return i + 2;
            }
            masked[i] = MASK_CHAR;
            i++;
        }
        return i;
    }

    /**
     * What the statement leaves true of each column it touches, applying its clauses in the
     * order they were written so that the LAST clause about a column wins.
     *
     * <p>Matching runs on {@link #maskStringLiterals(String) the masked statement} so a clause
     * phrase inside a {@code COMMENT} or {@code DEFAULT} literal cannot become a column; the
     * captured names and the type that follows them are then sliced from the ORIGINAL statement
     * at the same offsets, so quoted type labels ({@code Enum8('a'=1, 'b'=2)}) survive intact.</p>
     */
    static Map<String, ColumnExpectation> expectedColumnState(String ddl) {
        // position in the statement -> the action it performs; ordered by position
        TreeMap<Integer, Runnable> actions = new TreeMap<>();
        Map<String, ColumnExpectation> state = new LinkedHashMap<>();
        if (ddl == null || ddl.isEmpty()) {
            return state;
        }
        String masked = maskStringLiterals(ddl);

        Matcher add = ADD_COLUMN_PATTERN.matcher(masked);
        while (add.find()) {
            String name = unquote(originalGroup(ddl, add, 1));
            actions.put(add.start(), () -> state.put(name, new ColumnExpectation(true, null)));
        }
        Matcher drop = DROP_COLUMN_PATTERN.matcher(masked);
        while (drop.find()) {
            String name = unquote(originalGroup(ddl, drop, 1));
            actions.put(drop.start(), () -> state.put(name, new ColumnExpectation(false, null)));
        }
        Matcher rename = RENAME_COLUMN_PATTERN.matcher(masked);
        while (rename.find()) {
            String oldName = unquote(originalGroup(ddl, rename, 1));
            String newName = unquote(originalGroup(ddl, rename, 2));
            boolean ifExists = IF_EXISTS_PATTERN.matcher(rename.group(0)).find();
            actions.put(rename.start(), () -> {
                state.put(oldName, new ColumnExpectation(false, null));
                // With IF EXISTS, ClickHouse is a no-op if oldName was already renamed or dropped
                // (for example on crash replay). Waiting for oldName to be absent still blocks
                // until an actual rename propagates without timing out on a replay no-op.
                if (!ifExists) {
                    state.put(newName, new ColumnExpectation(true, null));
                }
            });
        }
        Matcher modify = MODIFY_COLUMN_PATTERN.matcher(masked);
        while (modify.find()) {
            String name = unquote(originalGroup(ddl, modify, 1));
            // The type starts right after the name and is read from the ORIGINAL text: its
            // Enum labels are string literals the mask blanks, and normalizeType compares them
            // against system.columns verbatim.
            String type = typeAfter(ddl, modify.end());
            boolean ifExists = IF_EXISTS_PATTERN.matcher(modify.group(0)).find();
            actions.put(modify.start(), () -> state.put(name, new ColumnExpectation(true, type, ifExists)));
        }
        actions.values().forEach(Runnable::run);
        return state;
    }

    /**
     * The text a capture group matched, taken from the original statement so that masking never
     * reaches the result. Offsets are shared because masking is length-preserving.
     */
    private static String originalGroup(String original, Matcher maskedMatcher, int group) {
        int start = maskedMatcher.start(group);
        int end = maskedMatcher.end(group);
        if (start < 0 || end < 0 || end > original.length() || start > end) {
            return "";
        }
        return original.substring(start, end);
    }

    /**
     * The type token that follows a column name, or null when the clause carries none
     * ({@code MODIFY COLUMN c DEFAULT 1}, {@code REMOVE COMMENT}, ...). Parentheses and quotes are
     * kept together, so {@code Nullable(DateTime64(0, 'UTC'))} is one token.
     */
    static String typeAfter(String ddl, int from) {
        int i = from;
        while (i < ddl.length() && Character.isWhitespace(ddl.charAt(i))) {
            i++;
        }
        if (i >= ddl.length() || TYPE_STOP_WORD.matcher(ddl).region(i, ddl.length()).lookingAt()) {
            return null;
        }
        int depth = 0;
        char quote = 0;
        int start = i;
        for (; i < ddl.length(); i++) {
            char c = ddl.charAt(i);
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"' || c == '`') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (depth == 0 && (Character.isWhitespace(c) || c == ',' || c == ';')) {
                break;
            }
        }
        String type = ddl.substring(start, i).trim();
        return type.isEmpty() ? null : type;
    }

    private static final Pattern ALIAS_DATETIME32 = Pattern.compile("\\bdatetime32\\b");
    private static final Pattern ALIAS_DATETIME64_ZERO_TZ = Pattern.compile("\\bdatetime64\\((\\d+),0\\)");
    private static final Pattern ALIAS_BOOLEAN = Pattern.compile("\\bboolean\\b");
    private static final Pattern ALIAS_DECIMAL32 = Pattern.compile("\\bdecimal32\\((\\d+)\\)");
    private static final Pattern ALIAS_DECIMAL64 = Pattern.compile("\\bdecimal64\\((\\d+)\\)");
    private static final Pattern ALIAS_DECIMAL128 = Pattern.compile("\\bdecimal128\\((\\d+)\\)");
    private static final Pattern ALIAS_DECIMAL256 = Pattern.compile("\\bdecimal256\\((\\d+)\\)");
    private static final Pattern ALIAS_DECIMAL_NO_SCALE = Pattern.compile("\\bdecimal\\((\\d+)\\)");

    private static String normalizeUnquotedTypeSegment(String segment) {
        String s = segment.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        s = ALIAS_DATETIME32.matcher(s).replaceAll("datetime");
        s = ALIAS_DATETIME64_ZERO_TZ.matcher(s).replaceAll("datetime64($1)");
        s = ALIAS_BOOLEAN.matcher(s).replaceAll("bool");
        s = ALIAS_DECIMAL32.matcher(s).replaceAll("decimal(9,$1)");
        s = ALIAS_DECIMAL64.matcher(s).replaceAll("decimal(18,$1)");
        s = ALIAS_DECIMAL128.matcher(s).replaceAll("decimal(38,$1)");
        s = ALIAS_DECIMAL256.matcher(s).replaceAll("decimal(76,$1)");
        s = ALIAS_DECIMAL_NO_SCALE.matcher(s).replaceAll("decimal($1,0)");
        return s;
    }

    /**
     * Normalizes a ClickHouse type string for equality against {@code system.columns}:
     * lower-cases, strips whitespace outside quoted literals, and folds ClickHouse type
     * aliases that DDL generators emit but {@code system.columns} renders canonically
     * ({@code DateTime32} -&gt; {@code DateTime}, {@code DateTime64(p, 0)} -&gt;
     * {@code DateTime64(p)}, {@code Boolean} -&gt; {@code Bool}, {@code Decimal(p)}
     * -&gt; {@code Decimal(p,0)}, {@code Decimal{32,64,128,256}(s)} -&gt;
     * {@code Decimal({9,18,38,76},s)}).
     */
    static String normalizeType(String type) {
        StringBuilder out = new StringBuilder(type.length());
        int n = type.length();
        int segStart = 0;
        for (int i = 0; i < n; i++) {
            if (type.charAt(i) == '\'') {
                if (i > segStart) {
                    out.append(normalizeUnquotedTypeSegment(type.substring(segStart, i)));
                }
                int qStart = i;
                i++;
                while (i < n) {
                    char c = type.charAt(i);
                    if (c == '\\' && i + 1 < n) {
                        i += 2;
                        continue;
                    }
                    if (c == '\'') {
                        if (i + 1 < n && type.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        break;
                    }
                    i++;
                }
                int qEnd = Math.min(i + 1, n);
                out.append(type.substring(qStart, qEnd).toLowerCase(Locale.ROOT));
                segStart = qEnd;
            }
        }
        if (segStart < n) {
            out.append(normalizeUnquotedTypeSegment(type.substring(segStart)));
        }
        return out.toString();
    }

    private static boolean satisfied(Map<String, ColumnExpectation> expected, Map<String, String> current) {
        for (Map.Entry<String, ColumnExpectation> e : expected.entrySet()) {
            ColumnExpectation want = e.getValue();
            boolean has = current.containsKey(e.getKey());
            if (want.present && want.ifExists && !has) {
                continue;
            }
            if (want.present != has) {
                return false;
            }
            if (want.present && want.type != null
                    && !normalizeType(want.type).equals(normalizeType(String.valueOf(current.get(e.getKey()))))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Polls {@code system.columns} until every expectation holds.
     *
     * @throws SchemaVisibilityTimeoutException on timeout or interrupt
     */
    private void awaitColumns(Connection conn, String database, String table,
                              Map<String, ColumnExpectation> expected) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        boolean needTypes = expected.values().stream().anyMatch(c -> c.present && c.type != null);
        Exception lastError = null;

        log.info("Waiting for column state in {}.{}: {}", database, table, expected);

        while (System.currentTimeMillis() < deadline) {
            try {
                if (satisfied(expected, queryColumns(conn, database, table, needTypes))) {
                    log.info("Column changes are now visible in {}.{}", database, table);
                    return;
                }
                lastError = null;
                Thread.sleep(pollIntervalMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SchemaVisibilityTimeoutException(String.format(
                        "Interrupted while waiting for the schema change of %s.%s to become visible: %s",
                        database, table, expected), e);
            } catch (Exception e) {
                lastError = e;
                log.warn("Error polling system.columns for {}.{}: {}",
                        database, table, e.getMessage());
                try {
                    Thread.sleep(pollIntervalMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new SchemaVisibilityTimeoutException(String.format(
                            "Interrupted while waiting for the schema change of %s.%s to become visible: %s",
                            database, table, expected), ie);
                }
            }
        }

        throw new SchemaVisibilityTimeoutException(String.format(
                "Timeout (%dms) waiting for the schema change of %s.%s to become visible in "
                        + "system.columns (expected %s). Writing rows now would use a stale ClickHouse "
                        + "schema, so the DDL is failed. If a name here is a SQL keyword such as IF, "
                        + "the DDL was misparsed.",
                timeoutMs, database, table, expected), lastError);
    }

    /** Escapes a value for a single-quoted ClickHouse string literal. */
    public static String escapeSqlLiteral(String value) {
        return value.replace("\\", "\\\\").replace("'", "''");
    }

    /**
     * Reads the table's columns (name to type; the type is null unless requested).
     */
    private Map<String, String> queryColumns(Connection conn, String database, String table,
                                             boolean withTypes) throws Exception {
        Map<String, String> columns = new HashMap<>();
        String sql = String.format(
                "SELECT name%s FROM system.columns WHERE database = '%s' AND table = '%s'",
                withTypes ? ", type" : "", escapeSqlLiteral(database), escapeSqlLiteral(table));

        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                columns.put(rs.getString(1), withTypes ? rs.getString(2) : null);
            }
        }
        return columns;
    }

    /**
     * Extracts column names from a DDL statement using the given pattern.
     */
    static List<String> extractColumnNames(String ddl, Pattern pattern) {
        List<String> columns = new ArrayList<>();
        if (ddl == null || ddl.isEmpty()) {
            return columns;
        }
        // Same literal masking as expectedColumnState: a clause phrase inside a COMMENT or
        // DEFAULT literal is not a column, and the name is sliced from the original text.
        Matcher matcher = pattern.matcher(maskStringLiterals(ddl));
        while (matcher.find()) {
            columns.add(unquote(originalGroup(ddl, matcher, 1)));
        }
        return columns;
    }
}
