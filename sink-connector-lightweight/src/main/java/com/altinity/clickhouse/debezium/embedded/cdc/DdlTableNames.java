package com.altinity.clickhouse.debezium.embedded.cdc;

import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.source.SourceRecord;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves the tables a DDL/schema-change event affects (Spec 08.02 section 3.4):
 * the names in the event's {@code tableChanges} (falling back to
 * {@code source.table}) plus BOTH sides of every rename in the statement text.
 * The caller discards the cached writer of every returned name.
 *
 * <p>Stateless and side-effect free; extracted from
 * {@link DebeziumChangeEventCapture} so it is owned and tested on its own.</p>
 */
final class DdlTableNames {

    /** One identifier part: backticked, double-quoted, or a bare word. */
    private static final String ID_PART = "(?:`(?:[^`]|``)+`|\"(?:[^\"]|\"\")+\"|[^\\s`\".,;]+)";

    /**
     * A possibly-quoted, possibly database-qualified table identifier: one or
     * two {@link #ID_PART}s joined by a dot that is OUTSIDE any quote.
     * <p>
     * The parts are quote-aware rather than {@code [A-Za-z0-9_$]+}, so a
     * quoted name may itself contain dots: {@code `my.db`.`a.1`} is the
     * database {@code my.db} and the table {@code a.1}, not four pieces. The
     * language began emitting these names when a quoted table or database is
     * mirrored, and a dotted one used to be cut at the inner dot, invalidating
     * a cache key ({@code db1.1}) no writer ever uses.
     */
    private static final String QUALIFIED_NAME =
            ID_PART + "(?:\\." + ID_PART + ")?";

    /**
     * The character that must NOT precede a rename side: an identifier
     * character, so a match cannot begin in the middle of a word
     * ({@code RENAME} must not yield {@code ENAME}).
     * <p>
     * A {@code \b} cannot do this job: it is a boundary between a word and a
     * non-word character, and a BACKTICK is a non-word character, so
     * {@code \b(`shop`.`orders`)} never matches -- every quoted rename went
     * unparsed and neither side of it invalidated its cache key.
     */
    private static final String ID_BOUNDARY = "(?<![A-Za-z0-9_$])";

    /**
     * Matches {@code RENAME TABLE a TO b, c TO d}, capturing one source and
     * destination pair per match.
     * <p>
     * The source is anchored on {@link #ID_BOUNDARY} and must not be a bare
     * SQL keyword, so this pattern cannot mis-fire on the
     * {@code ALTER TABLE ... RENAME TO} form -- where the token preceding
     * {@code TO} is the keyword rather than a table name -- nor match a
     * suffix of one. That form is handled by {@link #ALTER_RENAME} instead.
     */
    private static final Pattern RENAME_PAIR = Pattern.compile(
            ID_BOUNDARY + "(?!(?:RENAME|TABLE|ALTER)\\b)(" + QUALIFIED_NAME + ")\\s+TO\\s+("
                    + QUALIFIED_NAME + ")",
            Pattern.CASE_INSENSITIVE);

    /**
     * Matches {@code ALTER TABLE a RENAME [TO|AS] b}, capturing the source table
     * (which precedes the {@code RENAME} keyword) and the destination.
     */
    private static final Pattern ALTER_RENAME = Pattern.compile(
            "ALTER\\s+TABLE\\s+(" + QUALIFIED_NAME + ")\\s+RENAME\\s+(?:TO\\s+|AS\\s+)?("
                    + QUALIFIED_NAME + ")",
            Pattern.CASE_INSENSITIVE);

    private DdlTableNames() {
    }

    /**
     * A table named by a DDL: its table name and, when the event or the
     * statement qualified it, its database. Capture filtering matches
     * {@code database.table} against {@code table.include.list} /
     * {@code table.exclude.list}, so the qualifier must survive until then;
     * {@link #bareName} discards it.
     */
    static final class QualifiedName {
        /** The explicit database qualifier, or null when none was given. */
        final String database;
        /** The table name, unquoted. */
        final String table;

        QualifiedName(String database, String table) {
            this.database = database;
            this.table = table;
        }

        /** The database to match this table in: its own qualifier, else {@code fallbackDatabase}. */
        String databaseOr(String fallbackDatabase) {
            return database != null && !database.isEmpty() ? database : fallbackDatabase;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof QualifiedName)) {
                return false;
            }
            QualifiedName other = (QualifiedName) o;
            return java.util.Objects.equals(database, other.database) && table.equals(other.table);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(database, table);
        }

        @Override
        public String toString() {
            return database == null ? table : database + "." + table;
        }
    }

    /** One {@code source TO target} pair of a {@code RENAME TABLE} statement, as written and as parsed. */
    static final class RenamePair {
        /** The pair's text exactly as written, e.g. {@code `a` TO db2.b}. */
        final String text;
        final QualifiedName source;
        final QualifiedName target;

        RenamePair(String text, QualifiedName source, QualifiedName target) {
            this.text = text;
            this.source = source;
            this.target = target;
        }
    }

    private static final Pattern RENAME_STATEMENT = Pattern.compile(
            "^\\s*RENAME\\s+TABLE\\s+(.*?)\\s*;?\\s*$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern RENAME_PAIR_TEXT = Pattern.compile(
            "^\\s*(" + ID_PART + "(?:\\." + ID_PART + ")?)\\s+TO\\s+(" + ID_PART + "(?:\\." + ID_PART + ")?)\\s*$",
            Pattern.CASE_INSENSITIVE);

    /**
     * Splits a table reference on the dots outside quotes and removes the
     * quotes of each part: {@code `my.db`.`t.1`} is database {@code my.db},
     * table {@code t.1}; {@code t} has no database.
     */
    static QualifiedName qualifiedName(String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (quote != 0) {
                if (c == quote && i + 1 < id.length() && id.charAt(i + 1) == quote) {
                    current.append(c);
                    i++;
                } else if (c == quote) {
                    quote = 0;
                } else {
                    current.append(c);
                }
            } else if (c == '`' || c == '"') {
                quote = c;
            } else if (c == '.') {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        String table = parts.get(parts.size() - 1);
        if (table.isEmpty()) {
            return null;
        }
        String database = parts.size() >= 2 ? parts.get(parts.size() - 2) : null;
        return new QualifiedName(database == null || database.isEmpty() ? null : database, table);
    }

    /**
     * The pairs of a {@code RENAME TABLE a TO b, c TO d} statement.
     *
     * @return the pairs in statement order, or null when the text is not a
     *         RENAME TABLE whose every part parses as {@code ref TO ref} (the
     *         caller then leaves the statement as it is)
     */
    static List<RenamePair> renamePairs(String ddl) {
        if (ddl == null) {
            return null;
        }
        Matcher statement = RENAME_STATEMENT.matcher(ddl);
        if (!statement.matches()) {
            return null;
        }
        String list = statement.group(1);
        List<RenamePair> pairs = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i <= list.length(); i++) {
            char c = i < list.length() ? list.charAt(i) : ',';
            if (quote != 0) {
                current.append(c);
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '`' || c == '"') {
                quote = c;
                current.append(c);
            } else if (c == ',') {
                Matcher pair = RENAME_PAIR_TEXT.matcher(current);
                if (!pair.matches()) {
                    return null;
                }
                QualifiedName source = qualifiedName(pair.group(1));
                QualifiedName target = qualifiedName(pair.group(2));
                if (source == null || target == null) {
                    return null;
                }
                pairs.add(new RenamePair(current.toString().trim(), source, target));
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        return pairs;
    }

    /**
     * Like {@link #affected} but keeping each table's database qualifier: the
     * database of a {@code tableChanges} id, and of a rename side written as
     * {@code db.table}.
     *
     * @param keepQualifiers false for a source whose two-part names are not
     *                       {@code database.table} (PostgreSQL's
     *                       {@code schema.table}): every database is then null
     */
    static List<QualifiedName> affectedQualified(SourceRecord sr, String ddl, boolean keepQualifiers) {
        LinkedHashSet<QualifiedName> tables = new LinkedHashSet<>();
        for (String id : idsFromRecord(sr)) {
            QualifiedName name = qualifiedName(id);
            if (name != null) {
                tables.add(keepQualifiers ? name : new QualifiedName(null, name.table));
            }
        }
        if (tables.isEmpty()) {
            for (String table : fromRecord(sr)) {
                tables.add(new QualifiedName(null, table));
            }
        }
        for (String side : renamedRaw(ddl)) {
            QualifiedName name = qualifiedName(side);
            if (name != null) {
                tables.add(keepQualifiers ? name : new QualifiedName(null, name.table));
            }
        }
        return new ArrayList<>(tables);
    }

    /** The raw {@code tableChanges[].id} values of the event, in order. */
    private static List<String> idsFromRecord(SourceRecord sr) {
        List<String> ids = new ArrayList<>();
        if (sr != null && sr.value() instanceof Struct) {
            try {
                List<Object> tableChanges = ((Struct) sr.value()).getArray("tableChanges");
                if (tableChanges != null) {
                    for (Object change : tableChanges) {
                        if (change instanceof Struct) {
                            Object id = ((Struct) change).get("id");
                            if (id instanceof String && !((String) id).isEmpty()) {
                                ids.add((String) id);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // tableChanges field may not exist
            }
        }
        return ids;
    }

    /** Every rename side of the statement as written (qualified or not). */
    private static List<String> renamedRaw(String ddl) {
        List<String> sides = new ArrayList<>();
        if (ddl == null || ddl.isEmpty()) {
            return sides;
        }
        Matcher alterMatcher = ALTER_RENAME.matcher(ddl);
        while (alterMatcher.find()) {
            sides.add(alterMatcher.group(1));
            sides.add(alterMatcher.group(2));
        }
        Matcher renameMatcher = RENAME_PAIR.matcher(ddl);
        while (renameMatcher.find()) {
            sides.add(renameMatcher.group(1));
            sides.add(renameMatcher.group(2));
        }
        return sides;
    }

    /**
     * {@code CREATE [OR REPLACE] TABLE [IF NOT EXISTS] [db.]table} needs its
     * destination database to exist, and ClickHouse answers a missing one with
     * {@code Code: 81 UNKNOWN_DATABASE} -- which the classifier treats as
     * non-retryable, so one absent database halted replication for every table
     * on the host. This names it, so the destination database can be ensured
     * before the statement runs (Spec 06.08 section 3.2 item 8).
     *
     * <p>Only a {@code CREATE TABLE} qualifies: an {@code ALTER} against a
     * missing database is meant to be loud (a mis-scoped capture filter is the
     * operator's signal, spec 06.08 section 3.3 item 3), and re-creating a
     * database as a side effect of a {@code DROP TABLE} would resurrect an
     * object the operator removed.</p>
     *
     * @param statement       one translated statement of the DDL group
     * @param defaultDatabase the destination database an unqualified reference
     *                        resolves to (already through the prefix / schema
     *                        suffix / override map, and the history database
     *                        when {@code replication.history.enable=true})
     * @return the destination database, or null when the statement does not
     *         create a table or names no database at all
     */
    static String createdTableDatabase(String statement, String defaultDatabase) {
        // CREATE [OR REPLACE] TABLE [IF NOT EXISTS] <name>, then the column list or body.
        List<String> tokens = leadingTokens(statement, 8);
        if (tokens.isEmpty() || !"CREATE".equalsIgnoreCase(tokens.get(0))) {
            return null;
        }
        int i = 1;
        if (i < tokens.size() && "OR".equalsIgnoreCase(tokens.get(i))) {
            // ClickHouse spells the replacement form CREATE OR REPLACE TABLE.
            // `CREATE OR ALTER TABLE` (MariaDB) is a different statement with
            // its own production: leave it to that handler, never guess.
            if (i + 1 >= tokens.size() || !"REPLACE".equalsIgnoreCase(tokens.get(i + 1))) {
                return null;
            }
            i += 2;
        }
        if (i >= tokens.size() || !"TABLE".equalsIgnoreCase(tokens.get(i))) {
            return null;
        }
        i++;
        // The `IF NOT EXISTS` guard precedes the name. When the head stops
        // right here the statement named no table, so there is no database to
        // ensure -- and the keywords must never be read as one.
        if (i + 3 <= tokens.size()
                && "IF".equalsIgnoreCase(tokens.get(i))
                && "NOT".equalsIgnoreCase(tokens.get(i + 1))
                && "EXISTS".equalsIgnoreCase(tokens.get(i + 2))) {
            i += 3;
        }
        if (i >= tokens.size()) {
            return null;
        }
        String reference = tokens.get(i);
        if (isKeyword(reference)) {
            return null;
        }
        QualifiedName name = qualifiedName(reference);
        if (name == null) {
            return null;
        }
        // `CREATE TABLE n LIKE o` names the CREATED table first and the source
        // second; the source is a table that already exists, never a database
        // to provision.
        if (i + 1 < tokens.size() && "LIKE".equalsIgnoreCase(tokens.get(i + 1))) {
            return null;
        }
        String database = name.database == null || name.database.isEmpty()
                ? defaultDatabase : name.database;
        return database == null || database.isEmpty() ? null : database;
    }

    /** The keywords that may appear where a created table's name belongs. */
    private static boolean isKeyword(String token) {
        return "IF".equalsIgnoreCase(token)
                || "NOT".equalsIgnoreCase(token)
                || "EXISTS".equalsIgnoreCase(token)
                || "TABLE".equalsIgnoreCase(token)
                || "LIKE".equalsIgnoreCase(token);
    }

    /**
     * The first {@code limit} tokens of a statement: runs of characters
     * between whitespace, with a quoted identifier kept whole (so
     * {@code `my db`.`t`} stays one token) and the statement cut at
     * {@code ;} or at the {@code (} that opens the column list.
     *
     * <p>Only the head of the statement is read, so a {@code CREATE TABLE}
     * body is never tokenised.</p>
     *
     * @param statement the statement; may be null
     * @param limit     the maximum number of tokens to return
     * @return the tokens, in order
     */
    private static List<String> leadingTokens(String statement, int limit) {
        List<String> tokens = new ArrayList<>();
        if (statement == null) {
            return tokens;
        }
        StringBuilder current = new StringBuilder();
        char quote = 0;
        int i = 0;
        while (i < statement.length() && tokens.size() < limit) {
            char c = statement.charAt(i++);
            if (quote != 0) {
                current.append(c);
                if (c == quote) {
                    if (i < statement.length() && statement.charAt(i) == quote) {
                        current.append(statement.charAt(i++));
                    } else {
                        quote = 0;
                    }
                }
            } else if (c == '`' || c == '"') {
                quote = c;
                current.append(c);
            } else if (c == ';') {
                break;
            } else if (c == '(' || c == ',' || Character.isWhitespace(c)) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0 && tokens.size() < limit) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /**
     * The distinct table names affected by a DDL: those the record names, then
     * every rename participant in {@code ddl} not already listed.
     * <p>
     * For a {@code RENAME TABLE a TO b} the {@code tableChanges} entry identifies
     * the table by its NEW name, so resolving from {@code tableChanges} alone
     * would leave the OLD name's cached writer inserting into a table that no
     * longer exists.
     *
     * @param sr  the source record (may be null)
     * @param ddl the raw DDL statement, used to recover rename sources
     * @return the affected table names, or an empty list
     */
    static List<String> affected(SourceRecord sr, String ddl) {
        List<String> tables = fromRecord(sr);
        for (String renamed : renamed(ddl)) {
            if (!tables.contains(renamed)) {
                tables.add(renamed);
            }
        }
        return tables;
    }

    /**
     * Every table name participating in a rename, from either
     * {@code RENAME TABLE a TO b, c TO d} or {@code ALTER TABLE a RENAME TO b}.
     * Both sides are returned: the source's cached writer points at a table that
     * is gone, and a writer may already be cached for a previous table carrying
     * the destination name.
     *
     * <p>Each name is a BARE table name, never a qualified one: every caller
     * prefixes it with the destination database it already resolved
     * ({@code CacheInvalidationManager}'s {@code database.table} key, and
     * {@code PrimaryKeyBackfill.cancelFor(connection, database, table)}), so a
     * qualified return value would be concatenated twice.</p>
     *
     * <p>The qualifier is removed with {@link #qualifiedName}, never with a
     * {@code lastIndexOf('.')}, so a quoted name that itself contains a dot
     * keeps it: {@code RENAME TABLE `my.db`.`a.1` TO db3.`b.2`} yields
     * {@code a.1} and {@code b.2}. The old split cut both at the inner dot and
     * produced {@code 1} and {@code b}, neither of which is the table half of
     * the cache key any writer uses, so after such a rename the cached writer
     * kept the pre-rename column map.</p>
     *
     * @param ddl the raw DDL statement; may be null
     * @return the bare table names involved in a rename, or an empty list
     */
    static List<String> renamed(String ddl) {
        List<String> names = new ArrayList<>();
        if (ddl == null || ddl.isEmpty()) {
            return names;
        }
        // ALTER TABLE a RENAME TO b -- the source precedes the RENAME keyword.
        Matcher alterMatcher = ALTER_RENAME.matcher(ddl);
        while (alterMatcher.find()) {
            collectNames(alterMatcher.group(1), alterMatcher.group(2), names);
        }
        // RENAME TABLE a TO b, c TO d -- one match per pair.
        Matcher renameMatcher = RENAME_PAIR.matcher(ddl);
        while (renameMatcher.find()) {
            collectNames(renameMatcher.group(1), renameMatcher.group(2), names);
        }
        return names;
    }

    /**
     * Adds both sides of a rename to {@code names} as bare table names, split
     * with {@link #qualifiedName}, skipping blanks and duplicates. A side that
     * does not parse contributes nothing; the caller still has the other side.
     */
    private static void collectNames(String source, String target, List<String> names) {
        for (String side : new String[]{source, target}) {
            QualifiedName name = qualifiedName(side);
            if (name == null) {
                continue;
            }
            String bare = name.table;
            if (!bare.isEmpty() && !names.contains(bare)) {
                names.add(bare);
            }
        }
    }

    /**
     * The tables the event value names: each {@code tableChanges[].id} (a fully
     * qualified name such as {@code "employees"."race_test"}), else
     * {@code source.table}. The record key carries only {@code databaseName}.
     */
    static List<String> fromRecord(SourceRecord sr) {
        LinkedHashSet<String> tables = new LinkedHashSet<>();
        if (sr != null && sr.value() instanceof Struct) {
            Struct value = (Struct) sr.value();
            try {
                List<Object> tableChanges = value.getArray("tableChanges");
                if (tableChanges != null) {
                    for (Object change : tableChanges) {
                        if (change instanceof Struct) {
                            String t = bareName((String) ((Struct) change).get("id"));
                            if (t != null) {
                                tables.add(t);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // tableChanges field may not exist; fall back to source.table below
            }
            if (tables.isEmpty()) {
                try {
                    Struct source = (Struct) value.get("source");
                    String t = source != null ? (String) source.get("table") : null;
                    if (t != null && !t.isEmpty()) {
                        tables.add(t);
                    }
                } catch (Exception ignored) {
                    // source.table may not exist
                }
            }
        }
        return new ArrayList<>(tables);
    }

    /**
     * The bare table name of a fully qualified id such as
     * {@code "employees"."race_test"} or {@code `employees`.`race_test`}.
     *
     * <p>Split with {@link #qualifiedName}, which respects quotes, so a quoted
     * name that itself contains a dot survives:
     * {@code `my.db`.`a.1`} is the table {@code a.1}. Stripping every quote
     * first and taking the text after the last dot cut that to {@code 1}.</p>
     *
     * @return the bare name, or null if the id is empty
     */
    static String bareName(String id) {
        QualifiedName name = qualifiedName(id);
        return name == null ? null : name.table;
    }
}
