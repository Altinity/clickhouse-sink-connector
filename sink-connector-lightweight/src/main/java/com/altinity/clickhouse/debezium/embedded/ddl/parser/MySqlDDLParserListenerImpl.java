package com.altinity.clickhouse.debezium.embedded.ddl.parser;

import com.altinity.clickhouse.debezium.embedded.cdc.DDLReplicationException;
import com.altinity.clickhouse.debezium.embedded.cdc.DebeziumChangeEventCapture;
import com.altinity.clickhouse.debezium.embedded.config.SinkConnectorLightWeightConfig;
import com.altinity.clickhouse.debezium.embedded.ddl.DdlColumnFilter;
import com.altinity.clickhouse.debezium.embedded.parser.DataTypeConverter;

import static com.altinity.clickhouse.sink.connector.config.DefaultColumnDataTypeMappingConfig.loadDefaultColumnDataTypeMapping;
import static com.altinity.clickhouse.sink.connector.db.ClickHouseDbConstants.*;
import static org.apache.commons.lang3.StringUtils.containsIgnoreCase;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.common.TimeZoneResolver;
import com.altinity.clickhouse.sink.connector.common.Utils;
import com.altinity.clickhouse.sink.connector.config.ColumnTypeOverrideConfig;
import com.altinity.clickhouse.sink.connector.config.SchemaOverrideConfig;
import com.altinity.clickhouse.sink.connector.converters.ClickHouseConverter;
import com.altinity.clickhouse.sink.connector.db.BaseDbWriter;
import com.altinity.clickhouse.sink.connector.db.DBMetadata;
import com.altinity.clickhouse.sink.connector.metadata.DataTypeRange;
import com.clickhouse.data.ClickHouseDataType;
import io.debezium.ddl.parser.mysql.generated.MySqlParser;
import io.debezium.ddl.parser.mysql.generated.MySqlParser.AlterByAddColumnContext;
import io.debezium.ddl.parser.mysql.generated.MySqlParser.TableNameContext;
import io.debezium.relational.ddl.DataType;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNodeImpl;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * This class is an implementation of the MySQL DDL parser listener. It overrides specific methods from the generated
 * parser to transform and customize the SQL queries for ClickHouse.
 */
public class MySqlDDLParserListenerImpl extends MySQLDDLParserBaseListener {

    /**
     * Logger instance for logging purposes.
     * This logger is used throughout the class to log messages related to DDL operations.
     */
    private static final Logger log = LogManager.getLogger(MySqlDDLParserListenerImpl.class);

    /**
     * A MySQL character-set introducer immediately preceding a string
     * literal, e.g. the {@code _utf8mb4} in {@code _utf8mb4' '}.
     * <p>
     * MySQL emits one whenever a literal's character set differs from the
     * connection's. It is valid MySQL and meaningless to ClickHouse, which
     * rejects the expression outright with a syntax error. Anchored on the
     * quote so it can only ever match an introducer that actually
     * introduces a literal -- an identifier such as {@code _utf8mb4_col}
     * is left alone. The leading boundary keeps it from biting into the
     * tail of a longer identifier (e.g. {@code my_utf8mb4'x'}).
     */
    private static final Pattern CHARSET_INTRODUCER =
            Pattern.compile("(?<![A-Za-z0-9_$])_[A-Za-z0-9]+(?=['\"])");

    /**
     * An identifier in a generated partition-key expression: a backtick-quoted
     * name or a bare one. Used to find the source columns a translated
     * partition clause refers to, so a nullable one can be told apart from a
     * NOT NULL one. Function names also match and are harmless: they are not
     * columns, so the membership test in
     * {@link #namesNullableColumn} skips them.
     */
    private static final Pattern PARTITION_KEY_IDENTIFIER =
            Pattern.compile("`([^`]+)`|([A-Za-z_][A-Za-z0-9_$]*)");

    /**
     * Removes MySQL character-set introducers from a generated-column
     * expression so the result is valid ClickHouse.
     * <p>
     * {@code concat(`a`,_utf8mb4' ',`b`)} becomes
     * {@code concat(`a`,' ',`b`)}. The literal itself, and everything
     * else in the expression, is preserved untouched.
     *
     * @param expression the raw expression text from the MySQL parse tree.
     * @return the expression with any charset introducers stripped.
     */
    static String stripCharsetIntroducers(String expression) {
        if (expression == null || expression.indexOf('_') < 0) {
            return expression;
        }
        return CHARSET_INTRODUCER.matcher(expression).replaceAll("");
    }

    /**
     * Extracts the generation expression text from a
     * {@code GENERATED ALWAYS AS (expr)} clause, with MySQL charset introducers
     * stripped so the result is valid ClickHouse.
     * <p>
     * Shared by the CREATE TABLE and ALTER TABLE column paths so the two cannot
     * diverge: a generated column's expression must become a {@code DEFAULT}
     * expression, and must NEVER be mistaken for the column's data type. The
     * {@code IsNullPredicateContext} branch mirrors the grammar quirk the CREATE
     * path handles for expressions such as {@code (a IS NULL)}. MySQL bit
     * operators, which ClickHouse does not have, are translated to its bit
     * functions by {@link GeneratedExpressionBitOperators}; every other token
     * is copied as before (Spec 06.06 section 3.4).
     *
     * @param ctx the {@code GeneratedColumnConstraintContext} parse node.
     * @return the expression text (charset introducers stripped), or "" if none.
     */
    static String extractGeneratedExpression(MySqlParser.GeneratedColumnConstraintContext ctx) {
        String expr = "";
        for (ParseTree child : ctx.children) {
            if (child instanceof MySqlParser.ExpressionContext) {
                for (ParseTree exprChild : ((MySqlParser.ExpressionContext) child).children) {
                    if (exprChild instanceof MySqlParser.IsNullPredicateContext) {
                        for (ParseTree inner : ((MySqlParser.IsNullPredicateContext) exprChild).children) {
                            if (inner instanceof MySqlParser.ExpressionAtomPredicateContext) {
                                expr = GeneratedExpressionBitOperators.render(inner);
                            }
                        }
                    } else {
                        expr = GeneratedExpressionBitOperators.render(exprChild);
                    }
                }
            }
        }
        return stripCharsetIntroducers(expr);
    }

    /**
     * The query string that will be transformed.
     */
    StringBuffer query;

    /**
     * The name of the table that is part of the DDL operation.
     */
    String tableName;

    /**
     * The configuration object that contains connector settings for ClickHouse.
     */
    ClickHouseSinkConnectorConfig config;

    /**
     * The time zone provided by the user for handling time-related operations.
     */
    ZoneId userProvidedTimeZone;

    /**
     * A map that holds source to destination database mappings.
     */
    Map<String, String> sourceToDestinationMap = new HashMap<>();

    /**
     * The name of the database in the DDL operation.
     */
    String databaseName;

    /**
     * Writer used for database operations.
     */
    BaseDbWriter writer;

    /**
     * Database metadata used for operations.
     */
    DBMetadata dbMetadata;

    /**
     * The original SQL string for regex fallback parsing.
     */
    String originalSql;

    /**
     * Names of the columns the CREATE TABLE being parsed declares NOT NULL.
     *
     * <p>Used to decide whether a UNIQUE key is safe to adopt as the sorting
     * key. Cleared at the start of each CREATE TABLE so a listener reused
     * across statements cannot leak nullability from a previous table.</p>
     */
    private final Set<String> notNullColumnNames = new HashSet<>();

    /**
     * Clean table name (backticks and database prefix stripped). Set from the
     * name the caller passes and RE-COMPUTED in {@code enterAlterTable} from the
     * table named in the statement, because the production caller passes ""
     * (Spec 06.03 §3.3).
     */
    String cleanTableName;

    /**
     * How the existing ClickHouse schema of an ALTER's target table is read.
     * Null until first needed; then the injected lookup or the
     * DBMetadata-backed default (Spec 06.03 §3.4).
     */
    private TargetSchemaLookup targetSchemaLookup;

    /**
     * Per-statement cache of the target table's column nullability, filled
     * lazily from {@link #targetSchemaLookup}; reset in {@code enterAlterTable}.
     */
    private Map<String, Boolean> targetColumnNullability;

    /**
     * Per-statement cache of the target table's sorting-key column types,
     * filled lazily from {@link #targetSchemaLookup}; reset in
     * {@code enterAlterTable}.
     */
    private Map<String, String> targetSortingKeyTypes;

    /**
     * Columns named by a table-level {@code PRIMARY KEY (...)} of the CREATE
     * TABLE being parsed (lower-cased, backticks stripped). MySQL makes them
     * NOT NULL implicitly, so the translator must too (Spec 06.05 §3.3).
     */
    private final Set<String> tableLevelPrimaryKeyColumns = new HashSet<>();

    /**
     * Columns named by a table-level {@code UNIQUE KEY (...)} of the CREATE
     * TABLE being parsed (lower-cased, backticks stripped). The first one is
     * adopted as the sorting key when the table declares no PRIMARY KEY, so a
     * column list must not remove it either (Spec 06.04 §3.6).
     */
    private final Set<String> tableLevelUniqueKeyColumns = new HashSet<>();

    /**
     * Columns the emitted {@code PARTITION BY} of the CREATE TABLE being parsed
     * names (lower-cased, backticks stripped). They are kept by the column
     * filter for the same reason as the key columns -- the emitted statement
     * would otherwise partition by a column it never declares (Code: 47) -- but
     * they are deliberately a SEPARATE set: a partition-key column is not a key
     * column, so it must not be forced NOT NULL the way a
     * {@code PRIMARY KEY} member is (Spec 06.05 §3.3).
     */
    private final Set<String> partitionKeyColumnNames = new HashSet<>();

    /**
     * Set for a CREATE TABLE whose every column the configured column list
     * excludes, so the filter is not applied to that statement at all. A list
     * is a projection of the replicated tables: Debezium never captures a
     * table it matches nothing in, and a CREATE with an empty column set
     * cannot be translated (the sorting-key policy refuses it with a terminal
     * exception that halts every table on the host). Reset per statement.
     */
    private boolean columnFilterBypassedForCreate;

    /**
     * Whether the ALTER TABLE being walked carries a {@code DROP PRIMARY KEY}
     * clause; reset per statement (Spec 06.07 §3.1).
     */
    private boolean statementDropsPrimaryKey;

    /**
     * The column list of the LAST primary-key declaration of the ALTER TABLE
     * being walked ({@code ADD PRIMARY KEY (...)} or a column-level
     * {@code PRIMARY KEY}); null when none; reset per statement.
     */
    private List<String> statementPrimaryKey;

    /**
     * Columns ADDED by the ALTER TABLE being walked: clean name -> whether the
     * column is {@code AUTO_INCREMENT} (Spec 06.09 §3.1 provenance); reset per
     * statement.
     */
    private final Map<String, Boolean> statementAddedColumns = new LinkedHashMap<>();

    /**
     * Clean names of the columns DROPPED by the ALTER TABLE being walked
     * (Spec 06.09 §3.1, the keyless all-columns fallback); reset per statement.
     */
    private final Set<String> statementDroppedColumns = new LinkedHashSet<>();

    /**
     * Every column the ALTER TABLE being walked renames, clean old name ->
     * clean new name (key and non-key alike), so a key derived from the
     * pre-statement column list names the post-statement columns; reset per
     * statement.
     */
    private final Map<String, String> statementRenamedColumns = new LinkedHashMap<>();

    /**
     * ClickHouse ALTER clauses on OLD-key columns the walked statement carries
     * (DROP, rename, widening/non-comparable MODIFY) that are not emitted
     * against the current table -- ClickHouse rejects them with Code: 524 --
     * but deferred to the rebuilt table (Spec 06.09 §3.1.1); reset per
     * statement. Kept in application order: DROP, then RENAME, then MODIFY.
     */
    private final List<String> deferredDropClauses = new ArrayList<>();
    private final List<String> deferredRenameClauses = new ArrayList<>();
    private final List<String> deferredModifyClauses = new ArrayList<>();

    /** Clean old name -> clean new name of the renamed old-key columns (Spec 06.09 §3.1.1). */
    private final Map<String, String> deferredRenamedColumns = new LinkedHashMap<>();

    /** Clean (new) name -> translated ClickHouse type of the re-typed old-key columns. */
    private final Map<String, String> deferredRetypedColumns = new LinkedHashMap<>();

    /**
     * Clean name on the rebuilt table -> FIRST / AFTER c of every deferred
     * MODIFY/CHANGE of an old-key column that carries a position; the rebuild
     * restates the column with it on the empty rebuilt table (Spec 06.09 §3.1.1).
     */
    private final Map<String, String> deferredColumnPositions = new LinkedHashMap<>();

    /** Clean names of the old-key columns the statement drops (deferred to the rebuilt table). */
    private final Set<String> deferredDroppedColumns = new LinkedHashSet<>();

    /**
     * The rebuild the walked ALTER TABLE requires because it changed the
     * table's row identity (Spec 06.09 §3.1); null when none; reset per
     * statement.
     */
    private PrimaryKeyRebuildPlan primaryKeyRebuildPlan;

    /**
     * Statement time of the DDL event being translated ({@code source.ts_ms},
     * epoch milliseconds); 0 when unknown. An {@code ADD COLUMN ... DEFAULT
     * CURRENT_TIMESTAMP} is back-filled on the source with this instant
     * (Spec 06.04 §3.2.2).
     */
    private long ddlEventTimestampMs;

    /**
     * Decides which source columns this statement translates, from
     * {@code column.include.list} / {@code column.exclude.list}; keeps every
     * column when no list is configured (Spec 06.04 §3.6).
     */
    private DdlColumnFilter columnFilter = DdlColumnFilter.NONE;

    /**
     * The SOURCE database of the statement, which the column filter matches
     * on; {@code null} when the record carries none. Deliberately not
     * {@link #databaseName}, which is the DESTINATION name.
     */
    private String columnFilterDatabase;

    /**
     * Whether the statement being walked is, at STATEMENT level, a
     * {@code DROP TABLE}, {@code TRUNCATE TABLE} or {@code DROP DATABASE}
     * (spec 06.08 §3.3). Set by the corresponding {@code enter*} callbacks;
     * an {@code ALTER TABLE ... DROP COLUMN}, {@code DROP INDEX} or
     * {@code ALTER COLUMN ... DROP DEFAULT} does NOT set it. This is what
     // DESTRUCTIVE: statement text is only parsed/classified/logged here; nothing is executed against any database.
     * {@code disable.drop.truncate} is scoped to.
     */
    private boolean dropOrTruncateStatement;

    /**
     * One table a history-mode {@code TRUNCATE-TABLE} / {@code DROP-TABLE}
     * names (Spec 12.03 section 3.4). In history mode the SCD2 table is never
     * truncated and never dropped: the engine applies each request as a BULK
     * CLOSE ({@code ReplicationHistoryHandler.executeHistoryBulkClose}) --
     * every open row is closed at the event time and a delete marker is
     * written per open row, and the closed versions survive. The marker's
     * {@code _operation} is {@code 'T'} for a TRUNCATE-TABLE and {@code 'D'}
     * for a DROP-TABLE (Spec 12.03 section 3.7).
     */
    public static final class HistoryBulkClose {
        final String database;
        final String table;
        final ClickHouseConverter.CDC_OPERATION op;

        HistoryBulkClose(String database, String table, ClickHouseConverter.CDC_OPERATION op) {
            this.database = database;
            this.table = table;
            this.op = op;
        }

        /** The ClickHouse database of the SCD2 table (the history database). */
        public String database() {
            return database;
        }

        /** The SCD2 table's name, without backticks. */
        public String table() {
            return table;
        }

        /** {@code TRUNCATE} for a TRUNCATE-TABLE, {@code DELETE} for a DROP-TABLE. */
        public ClickHouseConverter.CDC_OPERATION op() {
            return op;
        }

        @Override
        public String toString() {
            return op + " `" + database + "`.`" + table + "`";
        }
    }

    /**
     * The bulk closes the walked statement requires in history mode (Spec
     * 12.03 section 3.4); empty in standard mode and for every other statement.
     */
    private final List<HistoryBulkClose> historyBulkCloses = new ArrayList<>();

    /**
     * @return the rebuild the walked ALTER TABLE requires on the replica
     *         (Spec 06.09 §3.1), or null when it changed no row identity.
     */
    public PrimaryKeyRebuildPlan primaryKeyRebuildPlan() {
        return primaryKeyRebuildPlan;
    }

    /**
     * @return the SCD2 tables the walked {@code TRUNCATE-TABLE} / {@code DROP
     *         TABLE} must bulk-close in history mode (Spec 12.03 section 3.4),
     *         one request per table named; empty in standard mode.
     */
    public List<HistoryBulkClose> historyBulkCloses() {
        return Collections.unmodifiableList(historyBulkCloses);
    }

    /**
     * Records the history-mode replacement of a TRUNCATE-TABLE / DROP-TABLE of
     * one table (Spec 12.03 section 3.4). The database is the listener's
     * {@link #databaseName} -- the history database in history mode -- exactly
     * as the standard-mode translation resolves a {@code db.table} reference.
     */
    private void recordHistoryBulkClose(String table, ClickHouseConverter.CDC_OPERATION op) {
        HistoryBulkClose request = new HistoryBulkClose(this.databaseName, table, op);
        this.historyBulkCloses.add(request);
        log.info("replication.history.enable=true: source {} of {} is applied as a bulk close of the SCD2 "
                        + "table -- every open row is closed and marked, nothing is truncated or dropped "
                        + "(Spec 12.03 section 3.4)",
                op == ClickHouseConverter.CDC_OPERATION.TRUNCATE ? "TRUNCATE-TABLE" : "DROP-TABLE", request);
    }

    /** @return whether the walked statement drops or truncates a table or database. */
    public boolean isDropOrTruncateStatement() {
        // DESTRUCTIVE: statement text is only parsed/classified/logged here; nothing is executed against any database.
        return dropOrTruncateStatement;
    }

    /**
     * Overrides how the target table's existing schema is read. Null selects
     * the DBMetadata-backed default.
     *
     * @param targetSchemaLookup the lookup to use, or null.
     */
    public void setTargetSchemaLookup(TargetSchemaLookup targetSchemaLookup) {
        this.targetSchemaLookup = targetSchemaLookup;
    }

    /**
     * @param ddlEventTimestampMs statement time of the DDL event, epoch
     *                            milliseconds; 0 when unknown.
     */
    public void setDdlEventTimestampMs(long ddlEventTimestampMs) {
        this.ddlEventTimestampMs = ddlEventTimestampMs;
    }

    /**
     * @param columnFilter   the column filter to apply to this statement;
     *                       {@link DdlColumnFilter#NONE} keeps every column.
     * @param sourceDatabase the SOURCE database of the statement (the lists
     *                       are written against source names).
     */
    public void setColumnFilter(DdlColumnFilter columnFilter, String sourceDatabase) {
        this.columnFilter = columnFilter == null ? DdlColumnFilter.NONE : columnFilter;
        this.columnFilterDatabase = sourceDatabase;
    }

    /**
     * Whether a CREATE TABLE must translate the given column.
     *
     * <p>Always true for a column the new table's identity is built from: the
     * names {@link #tableLevelPrimaryKeyColumns} collected before the columns
     * are emitted or, only when the table declares no PRIMARY KEY, those in
     * {@link #tableLevelUniqueKeyColumns}. Those go into {@code ORDER BY}, so
     * filtering one out leaves the CREATE referring to a column it never
     * declares (Code: 47) -- or, once the keyless fallback picks the remaining
     * columns, silently changes which source rows ClickHouse collapses into
     * one. Such a column is kept and reported: the lists are a projection, not
     * a re-keying of the table.</p>
     *
     * <p>Also always true for a column the emitted {@code PARTITION BY} names
     * ({@link #partitionKeyColumnNames}). That is a separate set because a
     * partition column is not a key column: keeping it must not make it NOT
     * NULL, so only this filter consults it.</p>
     *
     * @param columnName the column name as written in the statement.
     * @return true when the column is replicated and must be emitted.
     */
    private boolean keepsCreateColumn(String columnName) {
        if (this.columnFilter.isDisabled() || this.columnFilterBypassedForCreate) {
            return true;
        }
        String clean = stripBackticks(columnName);
        // keepsColumn answers before the key sets are consulted when the name
        // is unknown, so the lookups below never see a null.
        if (clean == null || clean.isEmpty()) {
            return true;
        }
        // A UNIQUE key is the sorting key only when there is no PRIMARY KEY
        // (ReplacingMergeTreeKeyPolicy.resolveSortingKey).
        Set<String> sortingKeyColumns = tableLevelPrimaryKeyColumns.isEmpty()
                ? tableLevelUniqueKeyColumns : tableLevelPrimaryKeyColumns;
        return keepsColumn(clean, sortingKeyColumns.contains(clean.toLowerCase())
                || partitionKeyColumnNames.contains(clean.toLowerCase()));
    }

    /**
     * Whether an ALTER TABLE must translate the given column.
     *
     * <p>Always true for a column of the target table's sorting key: ClickHouse
     * cannot re-key a table in place, so an ALTER that dropped or renamed one
     * would change the row identity the replica was built with (the key policy
     * below handles those clauses and is left to it).</p>
     *
     * @param columnName the column name as written in the statement.
     * @return true when the column is replicated and must be emitted.
     */
    private boolean keepsAlterColumn(String columnName) {
        if (this.columnFilter.isDisabled()) {
            // Guarded before the lookup: with no column list configured this
            // must cost nothing, and targetSortingKeyTypes() reads the target
            // schema.
            return true;
        }
        String clean = stripBackticks(columnName);
        return keepsColumn(clean, targetSortingKeyTypes().containsKey(clean));
    }

    /**
     * The column names a partition-key expression can refer to: every
     * identifier-shaped token that is not a function call.
     *
     * <p>The expression is the connector's own translation of the source
     * {@code PARTITION BY} clause, so its identifiers are source column names
     * wrapped in the ClickHouse functions the translator emits
     * ({@code toYear(d)}, {@code cityHash64(h)}). A token immediately followed
     * by {@code (} is a function and is dropped; every other one is a candidate
     * column, and {@code keepsCreateColumn} only consults the answer for a name
     * the statement actually declares, which is what makes an operator-supplied
     * {@code partition_by} carrying an arbitrary expression harmless.</p>
     *
     * @param expression the emitted partition key, or null
     * @return the candidate column names, backticks stripped
     */
    static Set<String> partitionKeyColumns(String expression) {
        Set<String> columns = new LinkedHashSet<>();
        if (expression == null || expression.isEmpty()) {
            return columns;
        }
        Matcher identifier = PARTITION_KEY_IDENTIFIER.matcher(expression);
        while (identifier.find()) {
            int next = identifier.end();
            while (next < expression.length() && Character.isWhitespace(expression.charAt(next))) {
                next++;
            }
            if (next < expression.length() && expression.charAt(next) == '(') {
                continue;
            }
            columns.add(stripBackticks(identifier.group()));
        }
        return columns;
    }

    /**
     * Collects the ClickHouse {@code PARTITION BY} expression of a CREATE TABLE
     * from the statement's {@code PartitionDefinitionsContext} children.
     *
     * <p>Run BEFORE the columns are emitted, never inside the emission loop:
     * {@link #keepsCreateColumn} has to already know which columns the emitted
     * partition key names, or a column the column lists exclude is dropped from
     * the CREATE and the surviving {@code PARTITION BY} then names a column the
     * statement never declares (Code: 47 UNKNOWN_IDENTIFIER). The CREATE never
     * lands and every later event for the table fails.</p>
     *
     * @param definitions the statement's top-level parse children
     * @param partitionByColumns receives the emitted partition-key expression
     */
    private void collectPartitionByColumns(List<ParseTree> definitions, StringBuilder partitionByColumns) {
        for (ParseTree tree : definitions) {
            if (!(tree instanceof MySqlParser.PartitionDefinitionsContext)) {
                continue;
            }
            for (ParseTree partitionTree : ((MySqlParser.PartitionDefinitionsContext) tree).children) {
                if (partitionTree instanceof MySqlParser.PartitionFunctionKeyContext) {
                    for (ParseTree partitionKeyTree : ((MySqlParser.PartitionFunctionKeyContext) partitionTree).children) {
                        if (partitionKeyTree instanceof MySqlParser.UidListContext) {
                            partitionByColumns.append(partitionKeyTree.getText());
                        }
                    }
                } else if (partitionTree instanceof MySqlParser.PartitionFunctionHashContext) {
                    // PARTITION BY HASH(expr) -- the column list is an
                    // expression here, not a uid list. MySQL hashes the
                    // expression's value; ClickHouse has no plain "hash"
                    // function (Code: 46 UNKNOWN_FUNCTION), so the
                    // expression is wrapped in cityHash64, which is the
                    // same idea. A bare column keeps a stable, evenly
                    // spread partition key.
                    MySqlParser.ExpressionContext expression =
                            ((MySqlParser.PartitionFunctionHashContext) partitionTree).expression();
                    if (expression != null) {
                        String hashed = expression.getText();
                        log.info("Found partition hash expression: " + hashed);
                        partitionByColumns.append("cityHash64(").append(hashed).append(")");
                    }
                } else if (partitionTree instanceof MySqlParser.PartitionFunctionListContext) {
                    // PARTITION BY LIST COLUMNS(a, b) -- same uid list
                    // shape as KEY. LIST(expr) carries a bare expression
                    // with no column list and is left alone: it has no
                    // ClickHouse equivalent to translate to.
                    MySqlParser.UidListContext listColumns =
                            ((MySqlParser.PartitionFunctionListContext) partitionTree).uidList();
                    if (listColumns != null) {
                        partitionByColumns.append(listColumns.getText());
                    }
                } else if (partitionTree instanceof MySqlParser.PartitionFunctionRangeContext) {
                    for (ParseTree partitionFunctionRangeTree : ((MySqlParser.PartitionFunctionRangeContext) partitionTree).children) {
                        if (partitionFunctionRangeTree instanceof MySqlParser.UidListContext) {
                            partitionByColumns.append("(").append(partitionFunctionRangeTree.getText()).append(")");
                        } else if (partitionFunctionRangeTree instanceof MySqlParser.PredicateExpressionContext) {
                            // Handle function-based partitioning like PARTITION BY RANGE( YEAR(order_date) )
                            String functionExpression = partitionFunctionRangeTree.getText();
                            log.info("Found partition function expression: " + functionExpression);
                            // Convert MySQL function to ClickHouse equivalent
                            String clickhousePartition = convertMySQLPartitionFunctionToClickHouse(functionExpression);
                            if (clickhousePartition != null && !clickhousePartition.isEmpty()) {
                                partitionByColumns.append(clickhousePartition);
                                log.info("Converted partition to ClickHouse format: " + clickhousePartition);
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * @param clean       the column name, backticks stripped.
     * @param isKeyColumn whether the emitted statement names it from a key
     *                    clause ({@code ORDER BY} or {@code PARTITION BY}), so
     *                    it cannot be removed without making that clause
     *                    invalid.
     * @return true when the column is replicated and must be emitted.
     */
    private boolean keepsColumn(String clean, boolean isKeyColumn) {
        if (this.columnFilter.isDisabled() || clean == null || clean.isEmpty()) {
            return true;
        }
        boolean kept = this.columnFilter.keeps(this.columnFilterDatabase, this.cleanTableName, clean);
        if (!kept && isKeyColumn) {
            log.warn("Column {}.{}.{} is named by the table's ORDER BY or PARTITION BY, so it is replicated "
                            + "even though {} excludes it: filtering it out would either reference a "
                            + "missing column or change which source rows collapse into one. Source DDL: [{}]",
                    this.columnFilterDatabase, this.cleanTableName, clean,
                    DdlColumnFilter.COLUMN_INCLUDE_LIST + " / " + DdlColumnFilter.COLUMN_EXCLUDE_LIST,
                    this.originalSql);
            return true;
        }
        return kept;
    }

    /**
     * Constructor for initializing the MySqlDDLParserListenerImpl instance.
     *
     * @param writer         The database writer instance.
     * @param transformedQuery The transformed SQL query.
     * @param tableName      The name of the table involved in the operation.
     * @param databaseName   The name of the database.
     * @param config         The configuration object containing connector settings.
     * @param originalSql    The original SQL string for regex fallback parsing.
     */
    public MySqlDDLParserListenerImpl(BaseDbWriter writer, StringBuffer transformedQuery, String tableName,
                                      String databaseName, ClickHouseSinkConnectorConfig config, String originalSql) {
        this.config = config;
        try {
            if (this.config.getString(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATABASE_OVERRIDE_MAP.toString()) != null)
                sourceToDestinationMap = Utils.parseSourceToDestinationDatabaseMap(this.config.
                        getString(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATABASE_OVERRIDE_MAP.toString()));
        } catch(Exception e) {
            log.error("enterCreateDatabase: Error parsing source to destination database map:" + e.toString());
        }

        // Override the database name based on the provided configuration.
        this.databaseName = overrideDatabaseName(databaseName);

        this.query = transformedQuery;
        this.tableName = tableName;

        this.config = config;
        this.dbMetadata = new DBMetadata(config);
        this.writer = writer;
        this.userProvidedTimeZone = parseTimeZone();
        this.originalSql = originalSql;
        this.cleanTableName = Utils.extractPlainTableName(tableName);
    }

    /**
     * Function to override the database name based on the source-to-destination map.
     *
     * @param databaseName The original database name from the DDL operation.
     * @return The overridden database name if present in the source-to-destination map.
     */
    private String overrideDatabaseName(String databaseName) {
        // Remove backticks from the database name if present.
        if(databaseName.contains("`")) {
            databaseName = databaseName.replace("`", "");
        }

        // If the source database name is present in the map, override it.
        if(sourceToDestinationMap.containsKey(databaseName)) {
            return sourceToDestinationMap.get(databaseName);
        }
        return databaseName;
    }

    /**
     * Parse the user-provided time zone string and return a ZoneId object.
     *
     * <p>Spec 07.03 section 3.1.6 (B3): a configured value that {@link TimeZoneResolver} refuses throws
     * rather than being logged and dropped (which silently changed the DDL column type).</p>
     *
     * @return The ZoneId object representing the user-provided time zone, or null if not provided.
     * @throws IllegalArgumentException when the configured zone is set but not accepted.
     */
    public ZoneId parseTimeZone() {
        String userProvidedTimeZone = config.getString(ClickHouseSinkConnectorConfigVariables
                .CLICKHOUSE_DATETIME_TIMEZONE.toString());
        return TimeZoneResolver.resolve(TimeZoneResolver.CLICKHOUSE_DATETIME_TIMEZONE, userProvidedTimeZone,
                TimeZoneResolver.Kind.CLICKHOUSE);
    }



    /**
     * Override the enterCreateDatabase method from the parser listener to handle CREATE DATABASE statements.
     * This method transforms the original CREATE DATABASE query.
     *
     * @param createDatabaseContext The context for the CREATE DATABASE statement.
     */
    @Override
    public void enterCreateDatabase(MySqlParser.CreateDatabaseContext createDatabaseContext) {
        for (ParseTree tree : createDatabaseContext.children) {
            if (tree instanceof MySqlParser.UidContext) {
                String databaseName = tree.getText();
                if (isReplicationHistoryEnabled()) {
                    // History mode: every table lives in the history database,
                    // which is fixed by configuration and never derived from
                    // the source (Spec 12.01 section 3.3). A source CREATE
                    // DATABASE therefore names nothing in ClickHouse; nothing
                    // is emitted and performDDLOperation executes nothing for
                    // an empty translation.
                    log.info("replication.history.enable=true: skipping source CREATE DATABASE {}; the history "
                            + "database is fixed by configuration (Spec 12.01 section 3.3)", databaseName);
                    return;
                }
                if(!databaseName.isEmpty()) {
                    String overrideDatabaseName = overrideDatabaseName(tree.getText());
                    this.query.append(String.format(Constants.CREATE_DATABASE, overrideDatabaseName));

                    boolean isReplicatedReplacingMergeTree = config.getBoolean(ClickHouseSinkConnectorConfigVariables
                            .AUTO_CREATE_TABLES_REPLICATED.toString());
                    if(isReplicatedReplacingMergeTree) {
                        this.query.append(" ON CLUSTER `{cluster}`");
                    }
                }
            }
        }
    }

    /**
     * Override the enterDropDatabase method from the parser listener to handle DROP DATABASE statements.
     * This method transforms the original DROP DATABASE query.
     *
     * @param dropDatabaseContext The context for the DROP DATABASE statement.
     */
    @Override
    public void enterDropDatabase(MySqlParser.DropDatabaseContext dropDatabaseContext) {
        // DESTRUCTIVE: statement text is only parsed/classified/logged here; nothing is executed against any database.
        if (isReplicationHistoryEnabled()) {
            // History mode: the history database is fixed by configuration
            // (Spec 12.01 section 3.3), so a source DROP-DATABASE names
            // nothing of this connector's in ClickHouse -- and translated
            // verbatim it is dangerous: Debezium's initial snapshot replays
            // DROP-DATABASE IF EXISTS <src> + CREATE DATABASE <src> for every
            // captured database, and that DROP removed a database a standard
            // connector on the same ClickHouse was replicating into. Nothing
            // is emitted. The statement is not classified as a drop either:
            // nothing is applied, so there is nothing for
            // disable.drop.truncate: nothing to suppress, and no retired rebuild copy
            // to cancel; the DDL row is still audited (Spec 12.04 section 3.4).
            log.info("replication.history.enable=true: skipping source DROP-DATABASE {}; the history "
                    + "database is fixed by configuration and is never dropped by a source statement "
                    + "(Spec 12.01 section 3.3)", databaseNameOf(dropDatabaseContext));
            return;
        }
        this.dropOrTruncateStatement = true;
        for (ParseTree child : dropDatabaseContext.children) {
            if (child instanceof MySqlParser.UidContext) {
                String databaseName = child.getText();
                String overrideDatabaseName = overrideDatabaseName(databaseName);
                this.query.append(String.format(Constants.DROP_DATABASE, overrideDatabaseName));
            }
        }
    }

    /** The database named by a DROP-DATABASE statement, for logging; empty if none was parsed. */
    private static String databaseNameOf(MySqlParser.DropDatabaseContext dropDatabaseContext) {
        for (ParseTree child : dropDatabaseContext.children) {
            if (child instanceof MySqlParser.UidContext) {
                return child.getText();
            }
        }
        return "";
    }

    private boolean isReplicationHistoryEnabled() {
        return config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString());
    }

    /**
     * Override the enterCopyCreateTable method from the parser listener to handle CREATE TABLE LIKE statements.
     * This method transforms the original CREATE TABLE LIKE query.
     *
     * @param copyCreateTableContext The context for the CREATE TABLE LIKE statement.
     */
    @Override
    public void enterCopyCreateTable(MySqlParser.CopyCreateTableContext copyCreateTableContext) {
        // Both forms -- `CREATE TABLE n LIKE o` and `CREATE TABLE n (LIKE o)` --
        // name the NEW table first and the source table second.
        List<String> tables = new ArrayList<>();
        for (ParseTree tree : copyCreateTableContext.children) {
            if (tree instanceof MySqlParser.TableNameContext) {
                tables.add(tree.getText());
            }
        }
        if (tables.size() < 2) {
            return;
        }
        // IF NOT EXISTS for the same reason as the column CREATE: a replay
        // after a restart must be a no-op, not Code: 57 TABLE_ALREADY_EXISTS.
        // BOTH operands are re-qualified with the destination database; a
        // source database prefix on either (`CREATE TABLE n LIKE db2.o`) is
        // not a ClickHouse database and used to yield `db`.db2.o.
        this.query.append(Constants.CREATE_TABLE).append(" ").append(Constants.IF_NOT_EXISTS)
                .append(qualifyWithDestinationDatabase(tables.get(0))).append(" ")
                .append(Constants.AS).append(" ")
                .append(qualifyWithDestinationDatabase(tables.get(1)));
    }

    /**
     * Qualifies a source table identifier with the destination database,
     * dropping any source database prefix: {@code db2.o} and {@code o} both
     * become {@code `db`.o}.
     */
    private String qualifyWithDestinationDatabase(String sourceTableName) {
        String table = sourceTableName;
        if (table.contains(".")) {
            table = table.split("\\.")[1];
        }
        return "`" + this.databaseName + "`." + table;
    }

    /**
     * Override the enterColumnCreateTable method from the parser listener to handle column definitions
     * for CREATE TABLE statements. It also handles the engine type and versioning for ReplacingMergeTree.
     *
     * @param columnCreateTableContext The context for the column definitions in CREATE TABLE.
     */
    @Override
    public void enterColumnCreateTable(MySqlParser.ColumnCreateTableContext columnCreateTableContext) {
        StringBuilder orderByColumns = new StringBuilder();
        StringBuilder partitionByColumn = new StringBuilder();
        StringBuilder uniqueKeyColumns = new StringBuilder();
        List<String> orderedColumnNames = new ArrayList<>();
        notNullColumnNames.clear();
        Set<String> columnNames = parseCreateTable(columnCreateTableContext, orderByColumns, partitionByColumn,
                uniqueKeyColumns, orderedColumnNames);

        // The schema-override primary_key is the operator's escape hatch and
        // wins over every derived key on both creation paths; when it is set
        // the sorting-key fallback (and its allow_nullable_key) must not run.
        SchemaOverrideConfig.Table tableConfig = SchemaOverrideConfig.getTableConfig(this.databaseName,
                this.tableName, this.config.originalsStrings());
        boolean overridePrimaryKey = tableConfig.getPrimaryKey() != null && !tableConfig.getPrimaryKey().isEmpty();

        // Sorting key derivation -- declared PRIMARY KEY, then a NOT NULL
        // UNIQUE key, then every stored column as a last resort -- and
        // whether that key can name a nullable column (Spec 06.05 section
        // 3.6). See ReplacingMergeTreeKeyPolicy for the full rationale.
        boolean nullableSortingKey = ReplacingMergeTreeKeyPolicy.resolveSortingKey(orderByColumns, uniqueKeyColumns,
                orderedColumnNames, notNullColumnNames, this.databaseName, this.tableName, overridePrimaryKey,
                this.originalSql);

        // The is_deleted column name for the engine clause, renamed
        // _is_deleted on a collision with a source column.
        String isDeletedColumn = ReplacingMergeTreeKeyPolicy.resolveIsDeletedColumnName(columnNames);

        // Check if the destination is ReplicatedReplacingMergeTree.
        boolean isReplicatedReplacingMergeTree = config.getBoolean(ClickHouseSinkConnectorConfigVariables
                .AUTO_CREATE_TABLES_REPLICATED.toString());

        String chDataTypeWithTimeZone = DataTypeConverter.addTimeZoneToDateTimeType(ClickHouseDataType.DateTime, 0, userProvidedTimeZone);
        // append this to the chDataTypeWithTimeZone
        // Epoch-exact DEFAULT (Spec 07.03 section 3.1.12): a quoted string is read in the column zone.
        chDataTypeWithTimeZone = chDataTypeWithTimeZone + " DEFAULT " + DataTypeRange.DATETIME32_MAX_TTL;
        // If Replication history is enabled, add the
        // deleted_time DateTime DEFAULT '2149-06-06',
        if (config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString())) {

            this.query.append("`").append(DELETED_FROM_TIME_COLUMN)
                    .append("` ").append(chDataTypeWithTimeZone)
                    .append(",");

            this.query.append("`").append(DELETED_TIME_COLUMN)
                    .append("` ").append(chDataTypeWithTimeZone)
                    .append(",");

            this.query.append("`").append(OPERATION_COLUMN)
                    .append("` ").append(OPERATION_COLUMN_DATA_TYPE)
                    .append(",");
        }


        // ALIAS columns from column_type_override.alias.*
        if (this.config != null) {
            ColumnTypeOverrideConfig overrideConfig =
                    ColumnTypeOverrideConfig.fromProperties(this.config.originalsStrings());
            if (overrideConfig.hasOverrides()) {
                String cleanTableName = this.cleanTableName;
                List<ColumnTypeOverrideConfig.AliasOverrideEntry> aliasOverrides =
                        overrideConfig.getAliasOverrides(this.databaseName, cleanTableName);
                for (ColumnTypeOverrideConfig.AliasOverrideEntry entry : aliasOverrides) {
                    this.query.append("`").append(entry.getAliasColumnName()).append("` ")
                            .append(entry.getAliasType())
                            .append(" ALIAS ").append(entry.getExpression()).append(",");
                }
            }
        }

        if (DebeziumChangeEventCapture.isNewReplacingMergeTreeEngine) {
            this.query.append("`").append(VERSION_COLUMN).append("` ").append(VERSION_COLUMN_DATA_TYPE).append(",");
            this.query.append("`").append(isDeletedColumn).append("` ").append(IS_DELETED_COLUMN_DATA_TYPE);
        } else {
            this.query.append("`").append(SIGN_COLUMN).append("` ").append(SIGN_COLUMN_DATA_TYPE).append(",");
            this.query.append("`").append(VERSION_COLUMN).append("` ").append(VERSION_COLUMN_DATA_TYPE);
        }

        this.query.append(")");

        // Add engine type based on table configuration.
        this.query.append(ReplacingMergeTreeKeyPolicy.engineClause(DebeziumChangeEventCapture.isNewReplacingMergeTreeEngine,
                isReplicatedReplacingMergeTree, VERSION_COLUMN, isDeletedColumn));

        // Append partitioning and ordering clauses, using values from tableConfig if they exist.
        // Constants.PARTITION_BY already carries its trailing space, so nothing
        // is appended between it and the key.
        String emittedPartitionKey = null;
        if (config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString())) {
            emittedPartitionKey = String.format(DELETED_TIME_COLUMN_TO_DATE, DELETED_TIME_COLUMN);
        } else if (tableConfig.getPartitionBy() != null && !tableConfig.getPartitionBy().isEmpty()) {
            // Use the partition_by from tableConfig if it exists. It is an
            // operator-written ClickHouse expression, emitted verbatim.
            emittedPartitionKey = tableConfig.getPartitionBy();
        } else if (partitionByColumn.length() > 0) {
            // Fallback to partitionByColumn if tableConfig does not provide a partition_by value
            emittedPartitionKey = parenIfCommaList(partitionByColumn.toString());
        }
        if (emittedPartitionKey != null) {
            this.query.append(Constants.PARTITION_BY).append(emittedPartitionKey);
        }

        // A nullable column in the PARTITION key needs allow_nullable_key just
        // as a nullable sorting key does: ClickHouse rejects it with Code: 44
        // whether or not the sorting key is nullable. Measured on 24.8.8.17 --
        // CREATE TABLE s5 (id Int32 NOT NULL, d Nullable(Date)) ENGINE =
        // ReplacingMergeTree ORDER BY id PARTITION BY (d) fails with "Partition
        // key contains nullable columns, but merge tree setting
        // `allow_nullable_key` is disabled"; the same statement with SETTINGS
        // allow_nullable_key = 1 is accepted. A source PRIMARY KEY makes the
        // sorting key NOT NULL, so nullableSortingKey is false for exactly the
        // tables where the partition column is the only nullable one: without
        // this the CREATE TABLE never lands and every later event for the table
        // fails.
        boolean nullablePartitionKey = !isReplicationHistoryEnabled()
                && namesNullableColumn(emittedPartitionKey, orderedColumnNames, notNullColumnNames);

        // Every branch goes through appendOrderBy, which appends _valid_to in
        // history mode (Spec 12.02 section 3.4, Gap G-12.02-3).
        if (overridePrimaryKey) {
            // Use the primary_key from tableConfig if it exists
            appendOrderBy(tableConfig.getPrimaryKey());
        } else {
            // orderByColumns is never empty here: a declared PRIMARY KEY, an
            // adopted UNIQUE key or the all-columns fallback filled it above,
            // so ORDER BY tuple() is never emitted (Spec 06.05 §3.6).
            // Clean up any invalid column suffix (e.g. id_registro(10)) before
            // appending the ORDER BY clause.
            appendOrderBy(ReplacingMergeTreeKeyPolicy.sanitizeOrderBy(orderByColumns.toString()));
        }

        if(config.getBoolean(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_ENABLE.toString())) {
            this.query.append(" TTL `").append(DELETED_TIME_COLUMN)
                      .append("` + toIntervalDay(").append(config.getInt(ClickHouseSinkConnectorConfigVariables.REPLICATION_HISTORY_TTL.toString()))
                      .append(")");
        }
        

        // The all-columns fallback sorting key necessarily includes every
        // nullable column of the source table, and ClickHouse rejects a nullable
        // sorting key outright (Code: 44 ILLEGAL_COLUMN) unless
        // allow_nullable_key is enabled.
        //
        // The other two paths never need it, and must not get it: a PRIMARY KEY
        // is NOT NULL by MySQL's own rule, and a UNIQUE key is adopted above only
        // when every one of its columns is NOT NULL.
        //
        // Append to any user-supplied settings rather than replacing them.
        String tableSettings = tableConfig.getSettings();
        boolean hasUserSettings = tableSettings != null && !tableSettings.isEmpty();
        if ((nullableSortingKey || nullablePartitionKey)
                && !containsIgnoreCase(hasUserSettings ? tableSettings : "", ALLOW_NULLABLE_KEY)) {
            this.query.append(Constants.SETTINGS);
            if (hasUserSettings) {
                this.query.append(tableSettings).append(",");
            }
            this.query.append(ALLOW_NULLABLE_KEY).append("=1");
        } else if (hasUserSettings) {
            // Use the settings from tableConfig if it exists
            this.query.append(Constants.SETTINGS).append(tableSettings);
        }
    }

    /**
     * Appends the sorting key of a CREATE TABLE.
     *
     * <p>Standard mode emits the column list exactly as it arrived. History
     * mode appends {@code _valid_to} on EVERY branch -- declared key,
     * schema-override {@code primary_key} and the {@code name(N)} clean-up
     * alike (Spec 12.02 section 3.4, Gap G-12.02-3): without it every version
     * of a key collapses under ReplacingMergeTree and the table is not an SCD2
     * table. The result is a FLAT tuple: a composite key arrives already
     * parenthesised ({@code (a,b)}), and wrapping that again produced the
     * nested tuple {@code ((a,b),`_valid_to`)} -- sorting_key
     * {@code (a,b),_valid_to} on the server -- so exactly one enclosing pair
     * is stripped first: {@code ORDER BY (a,b,`_valid_to`)}.</p>
     *
     * @param columns the sorting-key column list, with or without enclosing
     *                parentheses.
     */
    private void appendOrderBy(String columns) {
        if (!isReplicationHistoryEnabled()) {
            this.query.append(Constants.ORDER_BY).append(columns);
            return;
        }
        this.query.append(Constants.ORDER_BY).append("(")
                .append(stripEnclosingParentheses(columns))
                .append(",`").append(DELETED_TIME_COLUMN).append("`)");
    }

    /**
     * {@code (a,b)} becomes {@code a,b}. A list that is not enclosed as a
     * whole -- {@code a}, {@code `id`} or {@code (a),(b)} -- is returned
     * unchanged (trimmed): only a pair that wraps the ENTIRE list is removed.
     */
    static String stripEnclosingParentheses(String columns) {
        String trimmed = columns == null ? "" : columns.trim();
        if (trimmed.length() < 2 || trimmed.charAt(0) != '(' || trimmed.charAt(trimmed.length() - 1) != ')') {
            return trimmed;
        }
        int depth = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            }
            if (depth == 0 && i < trimmed.length() - 1) {
                // The opening parenthesis closes before the end of the list:
                // it does not enclose the whole list.
                return trimmed;
            }
        }
        return trimmed.substring(1, trimmed.length() - 1);
    }

    /**
     * Finds partitioning options using regex when ANTLR parser fails to identify partitions.
     * This method provides a fallback mechanism to extract partition columns from the raw DDL text.
     *
     * @param source The raw DDL source string to search for partitioning patterns.
     * @return The partitioning options string, or empty string if no partitioning is found.
     */
    private String findPartitioningOptions(String source) {
        // First try to match PARTITION BY RANGE COLUMNS(...)
        Pattern pattern = Pattern.compile("PARTITION\\s+BY\\s+RANGE\\s+COLUMNS\\((.*?)\\)", Pattern.CASE_INSENSITIVE);
        Matcher matcher = pattern.matcher(source);
        String partitioningKeys = null;
        if (matcher.find()) {
            partitioningKeys = matcher.group(1);
            log.info("Partitioning key (RANGE COLUMNS): " + partitioningKeys);
        }

        // If not found, try to match function-based partitioning like PARTITION BY RANGE( YEAR(...) )
        if (partitioningKeys == null) {
            // Match PARTITION BY RANGE( <function_or_expression> ) but stop before the partition definitions
            Pattern functionPattern = Pattern.compile("PARTITION\\s+BY\\s+RANGE\\s*\\(\\s*([^)]+)\\s*\\)\\s*\\(", Pattern.CASE_INSENSITIVE);
            Matcher functionMatcher = functionPattern.matcher(source);
            if (functionMatcher.find()) {
                String functionExpression = functionMatcher.group(1).trim();
                log.info("Found function-based partitioning: " + functionExpression);
                // Convert MySQL function to ClickHouse equivalent
                partitioningKeys = convertMySQLPartitionFunctionToClickHouse(functionExpression);
                if (partitioningKeys != null) {
                    log.info("Converted to ClickHouse partition: " + partitioningKeys);
                }
            }
        }

        String partitioningOptions = "";
        if (partitioningKeys != null) {
            partitioningOptions = "PARTITION BY " + partitioningKeys;
        }
        return partitioningOptions;
    }

    /**
     * True when a partition-key expression names a column that the source
     * declares nullable.
     *
     * <p>The expression is the connector's own translation of the source
     * partition clause, so its identifiers are source column names wrapped in
     * the ClickHouse functions the translator emits ({@code toYear(d)}). Every
     * identifier-shaped token is therefore looked up: one that is not a known
     * column is ignored, which makes an unrecognised function name harmless.</p>
     *
     * <p>Function names are deliberately not excluded by a list. Excluding
     * them would need a list to be maintained against the translator and
     * {@code toYear}/{@code toMonth}/{@code toDayOfMonth}/{@code toUnixTimestamp}
     * are not columns, so they simply fail the
     * {@code orderedColumnNames} membership test and are skipped.</p>
     *
     * @param expression        the emitted partition-key expression.
     * @param orderedColumnNames every stored column, in declaration order.
     * @param notNullColumnNames the subset of those declared NOT NULL.
     * @return true when at least one identifier in the expression is a column
     *         outside {@code notNullColumnNames}.
     */
    static boolean namesNullableColumn(String expression, List<String> orderedColumnNames,
                                       Set<String> notNullColumnNames) {
        if (expression == null || expression.isEmpty() || orderedColumnNames == null
                || orderedColumnNames.isEmpty()) {
            return false;
        }
        // Column names without quoting, matched case-insensitively: MySQL
        // column names are case-insensitive and the parser preserves whatever
        // quoting the DDL used.
        Set<String> nullable = new HashSet<>();
        for (String column : orderedColumnNames) {
            String bare = stripBackticks(column).toLowerCase();
            if (!notNullColumnNames.contains(stripBackticks(column))) {
                nullable.add(bare);
            }
        }
        if (nullable.isEmpty()) {
            return false;
        }
        Matcher identifier = PARTITION_KEY_IDENTIFIER.matcher(expression);
        while (identifier.find()) {
            String name = identifier.group(1) != null ? identifier.group(1) : identifier.group(2);
            if (nullable.contains(name.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The partition-key expression for a column list derived from the source
     * DDL, as ClickHouse needs it.
     *
     * <p>A multi-column MySQL partition key ({@code PARTITION BY KEY(a,b)},
     * {@code RANGE COLUMNS(a,b)}) is collected as the bare comma list
     * {@code a,b}. ClickHouse has no such form -- the partition key is a
     * SINGLE expression and a multi-column key is a tuple -- so the emitted
     * {@code PARTITION BY a, b} fails with {@code Code: 62} (syntax error at
     * the comma) and the CREATE TABLE never lands, which makes every later
     * event for that table fail too. Measured on 24.8.8.17: the bare list is
     * rejected, {@code PARTITION BY (a, b)} is accepted.</p>
     *
     * <p>Only a bare comma list is changed. A single column, a function call
     * ({@code toYear(d)}) and a list that is already parenthesised
     * ({@code (a,d,c)}, built by the RANGE COLUMNS branch) are returned as
     * they are -- wrapping those again would nest the tuple.</p>
     *
     * <p>This is for DDL-derived keys only. An operator-supplied
     * {@code partition_by} is a ClickHouse expression the operator wrote, and
     * is emitted verbatim.</p>
     *
     * @param columns the partition key as collected from the source DDL.
     * @return the same key, parenthesised when it is a bare comma list.
     */
    static String parenIfCommaList(String columns) {
        if (columns == null) {
            return null;
        }
        String keys = columns.trim();
        if (keys.isEmpty()
                || (keys.charAt(0) == '(' && keys.charAt(keys.length() - 1) == ')')
                || !hasTopLevelComma(keys)) {
            return keys;
        }
        return "(" + keys + ")";
    }

    /**
     * True when a comma occurs outside every parenthesis, which is what makes a
     * string a LIST of expressions rather than one expression that happens to
     * carry a comma in its arguments ({@code cityHash64(a, b)}).
     */
    private static boolean hasTopLevelComma(String expression) {
        int depth = 0;
        for (int i = 0; i < expression.length(); i++) {
            char c = expression.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (c == ',' && depth == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Convert MySQL partition function expressions to ClickHouse equivalents
     * @param mysqlFunction MySQL partition function expression (e.g., "YEAR(order_date)")
     * @return ClickHouse partition expression or null if conversion not supported
     */
    private String convertMySQLPartitionFunctionToClickHouse(String mysqlFunction) {
        if (mysqlFunction == null || mysqlFunction.isEmpty()) {
            return null;
        }

        // Extract column name from function like YEAR(column_name) or TO_DAYS(column_name)
        Pattern columnPattern = Pattern.compile("(\\w+)\\s*\\(\\s*([\\w`]+)\\s*\\)", Pattern.CASE_INSENSITIVE);
        Matcher columnMatcher = columnPattern.matcher(mysqlFunction);

        if (columnMatcher.find()) {
            String function = columnMatcher.group(1).toUpperCase();
            String columnName = columnMatcher.group(2).replaceAll("`", "");

            // Convert MySQL functions to ClickHouse equivalents
            switch (function) {
                case "YEAR":
                    return "toYear(" + columnName + ")";
                case "MONTH":
                    return "toMonth(" + columnName + ")";
                case "DAY":
                case "DAYOFMONTH":
                    return "toDayOfMonth(" + columnName + ")";
                case "TO_DAYS":
                    // ClickHouse doesn't have exact TO_DAYS equivalent, use date directly
                    return columnName;
                case "UNIX_TIMESTAMP":
                    return "toUnixTimestamp(" + columnName + ")";
                default:
                    log.warn("Unsupported MySQL partition function: " + function + ". Using column directly.");
                    return columnName;
            }
        }

        // If no function pattern matches, return the expression as-is
        log.info("Could not parse partition function, using expression as-is: " + mysqlFunction);
        return mysqlFunction;
    }

    /**
     * This function parses the CREATE TABLE statement and processes the columns,
     * order by clauses, and partitioning specifications.
     *
     * @param ctx The context of the CREATE TABLE statement.
     * @param orderByColumns A StringBuilder to store the ORDER BY columns.
     * @param partitionByColumns A StringBuilder to store the PARTITION BY columns.
     * @return A set of column names defined in the CREATE TABLE statement.
     */
    private Set<String> parseCreateTable(MySqlParser.CreateTableContext ctx, StringBuilder orderByColumns,
                                         StringBuilder partitionByColumns) {
        return parseCreateTable(ctx, orderByColumns, partitionByColumns, new StringBuilder());
    }

    /**
     * Overload that additionally collects the first UNIQUE key of the table.
     *
     * <p>A MySQL table may declare a UNIQUE key but no PRIMARY KEY. Such a
     * table was previously created as
     * {@code ReplacingMergeTree(...) ORDER BY tuple()}: with an empty sorting
     * key every row compares equal, so ReplacingMergeTree collapses the entire
     * table down to a single row. The UNIQUE key is the source's stable row
     * identity, which is exactly what the sorting key must be, so it is used
     * as the fallback when no PRIMARY KEY is present.</p>
     *
     * @param ctx The context of the CREATE TABLE statement.
     * @param orderByColumns A StringBuilder to store the PRIMARY KEY columns.
     * @param partitionByColumns A StringBuilder to store the PARTITION BY columns.
     * @param uniqueKeyColumns A StringBuilder receiving the first UNIQUE key
     *                         declared, used only when no PRIMARY KEY exists.
     * @return A set of column names defined in the CREATE TABLE statement.
     */
    private Set<String> parseCreateTable(MySqlParser.CreateTableContext ctx, StringBuilder orderByColumns,
                                         StringBuilder partitionByColumns, StringBuilder uniqueKeyColumns) {
        return parseCreateTable(ctx, orderByColumns, partitionByColumns, uniqueKeyColumns, new ArrayList<>());
    }

    /**
     * Overload that additionally records the declared columns <em>in DDL order</em>.
     *
     * <p>{@code columnNames} is a {@link HashSet} and therefore unordered. That
     * is fine for the membership test it exists for, but unusable as a sorting
     * key: {@code ORDER BY} must be deterministic, or two connectors replicating
     * the same source would build tables whose sorting keys differ purely by
     * hash iteration order. This overload preserves declaration order so the
     * all-columns fallback sorting key is stable and reproducible.</p>
     *
     * @param ctx The context of the CREATE TABLE statement.
     * @param orderByColumns A StringBuilder to store the PRIMARY KEY columns.
     * @param partitionByColumns A StringBuilder to store the PARTITION BY columns.
     * @param uniqueKeyColumns A StringBuilder receiving the first UNIQUE key.
     * @param orderedColumnNames A list receiving the sortable columns in
     *                           declaration order. Generated columns are
     *                           excluded: they are a pure function of the stored
     *                           columns and so add nothing to row identity, and
     *                           they are absent from the CDC record payload.
     * @return A set of column names defined in the CREATE TABLE statement.
     */
    private Set<String> parseCreateTable(MySqlParser.CreateTableContext ctx, StringBuilder orderByColumns,
                                         StringBuilder partitionByColumns, StringBuilder uniqueKeyColumns,
                                         List<String> orderedColumnNames) {
        List<ParseTree> pt = ctx.children;
        Set<String> columnNames = new HashSet<>();

        // MySQL makes the columns of a table-level PRIMARY KEY (id, ...) NOT
        // NULL implicitly, whether or not the column itself is written so. The
        // key is declared AFTER the columns, so collect it before the columns
        // are emitted; otherwise a `id INT, PRIMARY KEY (id)` table gets a
        // Nullable sorting key, which ClickHouse rejects with Code: 44
        // (Spec 06.05 §3.3).
        tableLevelPrimaryKeyColumns.clear();
        tableLevelUniqueKeyColumns.clear();
        this.columnFilterBypassedForCreate = false;
        for (ParseTree tree : pt) {
            if (tree instanceof MySqlParser.CreateDefinitionsContext) {
                for (ParseTree subtree : ((MySqlParser.CreateDefinitionsContext) tree).children) {
                    if (subtree instanceof MySqlParser.ColumnDeclarationContext) {
                        // A column-level key puts the column in ORDER BY just as
                        // a table-level one does (`id INT PRIMARY KEY`), so it
                        // is collected here for the same reason: before the
                        // columns are emitted, so the column filter cannot
                        // remove the column the identity is built from.
                        collectColumnLevelKeys(subtree, tableLevelPrimaryKeyColumns, tableLevelUniqueKeyColumns);
                    } else if (subtree instanceof MySqlParser.ConstraintDeclarationContext) {
                        for (ParseTree constraintTree : ((MySqlParser.ConstraintDeclarationContext) subtree).children) {
                            if (constraintTree instanceof MySqlParser.PrimaryKeyTableConstraintContext) {
                                for (ParseTree primaryKeyTree : ((MySqlParser.PrimaryKeyTableConstraintContext) constraintTree).children) {
                                    if (primaryKeyTree instanceof MySqlParser.IndexColumnNamesContext) {
                                        for (String column : indexColumnNames((MySqlParser.IndexColumnNamesContext) primaryKeyTree)) {
                                            tableLevelPrimaryKeyColumns.add(stripBackticks(column).toLowerCase());
                                        }
                                    }
                                }
                            } else if (constraintTree instanceof MySqlParser.UniqueKeyTableConstraintContext) {
                                // Same pre-collection as the PRIMARY KEY: the
                                // first UNIQUE key becomes the ClickHouse
                                // sorting key on a table without a PRIMARY KEY,
                                // so the column filter must not remove one of
                                // its columns (Spec 06.04 §3.6).
                                for (ParseTree uniqueKeyTree : ((MySqlParser.UniqueKeyTableConstraintContext) constraintTree).children) {
                                    if (uniqueKeyTree instanceof MySqlParser.IndexColumnNamesContext) {
                                        for (String column : indexColumnNames((MySqlParser.IndexColumnNamesContext) uniqueKeyTree)) {
                                            tableLevelUniqueKeyColumns.add(stripBackticks(column).toLowerCase());
                                        }
                                        break;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // The emitted PARTITION BY is resolved BEFORE the columns are emitted,
        // and every column it names joins the key sets so the column filter
        // cannot remove it. A CREATE that emits PARTITION BY naming a column it
        // never declares is rejected with Code: 47 UNKNOWN_IDENTIFIER, the
        // table never lands, and every later event for it fails. The source DDL
        // is the authority here: MySQL itself requires the columns of its own
        // partition key to exist in the table.
        collectPartitionByColumns(pt, partitionByColumns);
        if (partitionByColumns.length() == 0 && originalSql != null) {
            try {
                // Use the original DDL text for regex parsing (handles MySQL comments)
                String regexPartitioning = findPartitioningOptions(originalSql);
                if (!regexPartitioning.isEmpty()) {
                    // Extract only the partition columns part (remove "PARTITION BY " prefix)
                    String partitionColumns = regexPartitioning.substring("PARTITION BY ".length());
                    partitionByColumns.append(partitionColumns);
                    log.info("Regex fallback found partitioning: " + partitionColumns);
                }
            } catch (Exception e) {
                log.warn("Regex fallback for partition parsing failed: " + e.getMessage());
            }
        }
        partitionKeyColumnNames.clear();
        for (String partitionColumn : partitionKeyColumns(partitionByColumns.toString())) {
            partitionKeyColumnNames.add(partitionColumn.toLowerCase());
        }

        // Always emit CREATE TABLE IF NOT EXISTS. The ClickHouse side is a
        // replica of the source table, so a CREATE for a table that is already
        // present is a no-op by definition. A bare CREATE TABLE made replay of
        // a snapshot/binlog CREATE fail with Code: 57 TABLE_ALREADY_EXISTS,
        // which DBMetadata.executeSystemQuery treats as retryable: it blocks
        // the CDC thread for the whole errors.max.retries budget (linear
        // backoff) and every event arriving in that window is lost.
        this.query.append(Constants.CREATE_TABLE).append(" ").append(Constants.IF_NOT_EXISTS);
        for (ParseTree tree : pt) {

            if (tree instanceof TableNameContext) {
                this.tableName = tree.getText();
                // The SAME clean-name extraction as enterAlterTable: splitting on
                // every dot gave `1` for the table `t.1` of `` `db`.`t.1` ``, so
                // the column filter decided one thing on CREATE and another on
                // the ALTER that followed it.
                this.cleanTableName = parseTableRef(this.tableName).table;
                // A column list that matches NO column of this table would
                // leave a CREATE with an empty column set, which cannot be
                // translated at all: the sorting-key policy refuses it, and a
                // DDL failure is terminal for every table on the host. The
                // same include list governs capture, so Debezium replicates no
                // row of such a table either; the statement is therefore
                // translated unfiltered, which keeps the source schema and
                // cannot hide a table that is replicating.
                this.columnFilterBypassedForCreate =
                        !this.columnFilter.isDisabled() && !declaresAnyKeptColumn(pt);
                if (this.columnFilterBypassedForCreate) {
                    log.warn("Neither {} nor {} matches any column of {}.{}: creating the table with every "
                                    + "source column, because a CREATE with no columns cannot be translated. "
                                    + "Source DDL: [{}]",
                            DdlColumnFilter.COLUMN_INCLUDE_LIST, DdlColumnFilter.COLUMN_EXCLUDE_LIST,
                            this.columnFilterDatabase, this.cleanTableName, this.originalSql);
                }
                // The table's OWN qualifier wins over the session database, the
                // same way ALTER/DROP/TRUNCATE/RENAME already resolve it
                // (Spec 06.04 section 3.4): `CREATE TABLE db2.t` created db1.t
                // while the following `ALTER TABLE db2.t` targeted db2.t, so the
                // ALTER failed with Code: 60 UNKNOWN_TABLE and stopped the
                // stream. The qualifier also goes through the destination chain
                // (prefix / schema suffix / override map) so a prefixed target
                // database is not named as `db2`.
                TableRef created = parseTableRef(this.tableName);
                this.query.append(qualified(targetDatabase(created.database), created, true));

                // If it's ReplicatedReplacingMergeTree, add ON CLUSTER {cluster} to the query.
                boolean isReplicatedReplacingMergeTree = config.getBoolean(ClickHouseSinkConnectorConfigVariables
                        .AUTO_CREATE_TABLES_REPLICATED.toString());
                if (isReplicatedReplacingMergeTree) {
                    this.query.append(" ON CLUSTER `{cluster}`");
                }
                this.query.append("(");
            } else if (tree instanceof MySqlParser.IfNotExistsContext) {
                // Already emitted unconditionally above; swallow the source
                // clause so the guard is not duplicated in the output.
            } else if (tree instanceof MySqlParser.CreateDefinitionsContext) {
                for (ParseTree subtree : ((MySqlParser.CreateDefinitionsContext) tree).children) {
                    if (subtree instanceof TerminalNodeImpl) {
                        // Do nothing for TerminalNodeImpl, just skip it
                    } else if (subtree instanceof MySqlParser.ColumnDeclarationContext) {
                        // Parse column definitions
                        parseColumnDefinitions(subtree, orderByColumns, columnNames, uniqueKeyColumns,
                                orderedColumnNames);
                    } else if(subtree instanceof MySqlParser.ConstraintDeclarationContext) {
                        for (ParseTree constraintTree: ((MySqlParser.ConstraintDeclarationContext) subtree).children) {
                            if (constraintTree instanceof MySqlParser.PrimaryKeyTableConstraintContext) {
                                for (ParseTree primaryKeyTree: ((MySqlParser.PrimaryKeyTableConstraintContext) constraintTree).children) {
                                    if (primaryKeyTree instanceof MySqlParser.IndexColumnNamesContext) {
                                        // Bare column names from the parse tree, never the
                                        // flattened text: `PRIMARY KEY (id ASC)` would
                                        // otherwise become ORDER BY (idASC) (Code: 47).
                                        List<String> primaryKeyColumns =
                                                indexColumnNames((MySqlParser.IndexColumnNamesContext) primaryKeyTree);
                                        if (!primaryKeyColumns.isEmpty()) {
                                            orderByColumns.append("(").append(String.join(",", primaryKeyColumns)).append(")");
                                        }
                                    }
                                }
                            } else if (constraintTree instanceof MySqlParser.UniqueKeyTableConstraintContext) {
                                // Table-level: UNIQUE KEY (col, ...). Only the FIRST unique
                                // key is retained; it is used as the sorting key when the
                                // table declares no PRIMARY KEY.
                                if (uniqueKeyColumns.length() == 0) {
                                    for (ParseTree uniqueKeyTree: ((MySqlParser.UniqueKeyTableConstraintContext) constraintTree).children) {
                                        if (uniqueKeyTree instanceof MySqlParser.IndexColumnNamesContext) {
                                            List<String> uniqueColumns =
                                                    indexColumnNames((MySqlParser.IndexColumnNamesContext) uniqueKeyTree);
                                            if (!uniqueColumns.isEmpty()) {
                                                uniqueKeyColumns.append("(").append(String.join(",", uniqueColumns)).append(")");
                                            }
                                            break;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        return columnNames;
    }

    /**
     * Function to parse the column definitions in a CREATE TABLE statement.
     * It processes column names, data types, and constraints like NOT NULL, PRIMARY KEY, and GENERATED columns.
     *
     * @param subtree The subtree representing the column definition in the DDL.
     * @param orderByColumns A StringBuilder to append order by columns for indexing.
     * @param columnNames A set to hold the column names parsed from the statement.
     */
    private void parseColumnDefinitions(ParseTree subtree, StringBuilder orderByColumns, Set<String> columnNames) {
        parseColumnDefinitions(subtree, orderByColumns, columnNames, new StringBuilder());
    }

    /**
     * Overload that additionally records a column-level {@code UNIQUE}
     * constraint (for example {@code uk INT NOT NULL UNIQUE}) so that a table
     * without a PRIMARY KEY can still be given a real sorting key.
     *
     * @param subtree The parse subtree of the column declaration.
     * @param orderByColumns A StringBuilder to append PRIMARY KEY columns to.
     * @param columnNames A set to hold the column names parsed from the statement.
     * @param uniqueKeyColumns A StringBuilder receiving the first UNIQUE column,
     *                         used only when no PRIMARY KEY exists.
     */
    private void parseColumnDefinitions(ParseTree subtree, StringBuilder orderByColumns, Set<String> columnNames,
                                        StringBuilder uniqueKeyColumns) {
        parseColumnDefinitions(subtree, orderByColumns, columnNames, uniqueKeyColumns, new ArrayList<>());
    }

    /**
     * Overload that additionally records the column in declaration order, for
     * use as an all-columns fallback sorting key.
     *
     * @param subtree The parse subtree of the column declaration.
     * @param orderByColumns A StringBuilder to append PRIMARY KEY columns to.
     * @param columnNames A set to hold the column names parsed from the statement.
     * @param uniqueKeyColumns A StringBuilder receiving the first UNIQUE column.
     * @param orderedColumnNames A list receiving sortable columns in declaration
     *                           order. Generated columns are skipped.
     */
    private void parseColumnDefinitions(ParseTree subtree, StringBuilder orderByColumns, Set<String> columnNames,
                                        StringBuilder uniqueKeyColumns, List<String> orderedColumnNames) {
        // A column the record path does not replicate is not created either:
        // Debezium applies column.include.list / column.exclude.list to the
        // record schema, so the writer would never send a value for it, and
        // the table would carry an empty column the source does not (and that
        // the record-schema creation path never adds). Judged BEFORE anything
        // is appended, so the skip leaves no stray comma or type behind.
        if (!keepsCreateColumn(columnDeclarationName(subtree))) {
            return;
        }

        String columnName = null;
        String colDataType = null;
        boolean isNullColumn = true;
        boolean isGeneratedColumn = false;
        String generatedColumn = "";
        MySqlParser.DefaultColumnConstraintContext defaultConstraint = null;

        for (ParseTree colDefTree : ((MySqlParser.ColumnDeclarationContext) subtree).children) {
            if (colDefTree instanceof MySqlParser.FullColumnNameContext) {
                columnName = colDefTree.getText();
                this.query.append(columnName).append(" ");
            } else if (colDefTree instanceof MySqlParser.ColumnDefinitionContext) {
                String colDataTypeDefinition = colDefTree.getText();

                // Get the corresponding ClickHouse data type for the column.
                colDataType = getClickHouseDataType(colDataTypeDefinition, colDefTree, columnName);

                // SERIAL is BIGINT UNSIGNED NOT NULL AUTO_INCREMENT UNIQUE
                // (Spec 07.01 §3.2 rule 5): NOT NULL, and the identity of a
                // table that declares no PRIMARY KEY.
                if (isSerial(((MySqlParser.ColumnDefinitionContext) colDefTree).dataType())) {
                    isNullColumn = false;
                    if (uniqueKeyColumns.length() == 0 && columnName != null) {
                        uniqueKeyColumns.append(columnName);
                    }
                }

                // Handle constraints such as NOT NULL, PRIMARY KEY, and GENERATED column.
                for (ParseTree colDefinitionChildTree: ((MySqlParser.ColumnDefinitionContext) colDefTree).children) {
                    if (colDefinitionChildTree instanceof MySqlParser.NullColumnConstraintContext) {
                        if (colDefinitionChildTree.getText().equalsIgnoreCase(Constants.NOT_NULL)) {
                            isNullColumn = false;
                        }
                    } else if (colDefinitionChildTree instanceof MySqlParser.PrimaryKeyColumnConstraintContext) {
                        for (ParseTree primaryKeyTree: ((MySqlParser.PrimaryKeyColumnConstraintContext) colDefinitionChildTree).children) {
                            isNullColumn = false;
                            orderByColumns.append(columnName);
                            break;
                        }
                    } else if (isAutoIncrement(colDefinitionChildTree)) {
                        // MySQL forbids a nullable AUTO_INCREMENT column, so the
                        // constraint implies NOT NULL whether or not it is written
                        // (Spec 06.05 §3.6 rule 3). Matters for the UNIQUE-key and
                        // all-columns sorting keys below.
                        isNullColumn = false;
                    } else if (colDefinitionChildTree instanceof MySqlParser.UniqueKeyColumnConstraintContext) {
                        // Column-level: `uk INT NOT NULL UNIQUE`. Retained only as a
                        // fallback sorting key for tables that declare no PRIMARY KEY.
                        // Unlike PRIMARY KEY this does NOT force the column NOT NULL:
                        // MySQL permits NULLs in a UNIQUE column, so the ClickHouse
                        // column nullability must keep following the source DDL.
                        if (uniqueKeyColumns.length() == 0 && columnName != null) {
                            uniqueKeyColumns.append(columnName);
                        }
                    } else if (colDefinitionChildTree instanceof MySqlParser.DefaultColumnConstraintContext) {
                        // Resolved after the type and nullability are known,
                        // the same way the ALTER path does it: the DEFAULT is a
                        // clause of the column, not part of its type.
                        defaultConstraint = (MySqlParser.DefaultColumnConstraintContext) colDefinitionChildTree;
                    } else if (colDefinitionChildTree instanceof MySqlParser.GeneratedColumnConstraintContext) {
                        // The shared helper, as on the ALTER path (Spec 06.06
                        // section 2): the two paths cannot translate the same
                        // expression differently.
                        MySqlParser.GeneratedColumnConstraintContext generated =
                                (MySqlParser.GeneratedColumnConstraintContext) colDefinitionChildTree;
                        if (generated.expression() != null) {
                            isGeneratedColumn = true;
                            generatedColumn = extractGeneratedExpression(generated);
                        }
                    }
                }

                // A column of a table-level PRIMARY KEY is NOT NULL in MySQL
                // whether or not it is written so (Spec 06.05 §3.3).
                if (columnName != null
                        && tableLevelPrimaryKeyColumns.contains(stripBackticks(columnName).toLowerCase())) {
                    isNullColumn = false;
                }

                if (isGeneratedColumn) {
                    // For generated columns, handle NULL and NOT NULL constraints.
                    if (isNullColumn) {
                        this.query.append(Constants.NULLABLE).append("(").append(colDataType).append(")");
                    } else {
                        this.query.append(colDataType);
                    }

                    // DEFAULT, not MATERIALIZED. A MATERIALIZED column REJECTS
                    // an INSERT that names it (Code: 44 ILLEGAL_COLUMN), and
                    // Debezium carries generated columns in the row image --
                    // so the value MySQL computed can never be replicated, and
                    // the replica silently keeps its own locally-derived answer
                    // whenever the two expressions disagree. DEFAULT keeps the
                    // same derive-when-omitted behaviour while accepting the
                    // binlog value, so the source stays authoritative.
                    this.query.append(" ").append(Constants.GENERATED_COLUMN_KIND)
                            .append(" ").append(generatedColumn).append(",");
                    continue;
                }

                // DEFAULT (Spec 06.04 §3.2): carried on CREATE too. It used to
                // be dropped here, so a source table declaring `a INT DEFAULT
                // 7` reached ClickHouse as a bare Nullable(Int32) and every
                // row that omitted the column took 0 instead of 7.
                String defaultModifier = resolveDefault(ColumnClause.CREATE, defaultConstraint, columnName,
                        colDataType, (MySqlParser.ColumnDefinitionContext) colDefTree, isNullColumn);

                // For non-generated columns, apply nullable constraints if applicable.
                // (Spatial types are String now -- Spec 07.06 §3.2 -- so no type
                // is exempt from Nullable any more.)
                if (isNullColumn) {
                    this.query.append(Constants.NULLABLE).append("(").append(colDataType)
                            .append(")");
                } else {
                    this.query.append(colDataType).append(" ").append(Constants.NOT_NULLABLE).append(" ");
                }
                if (defaultModifier != null) {
                    this.query.append(" ").append(defaultModifier);
                }
                this.query.append(",");

                // Add column name to the set of column names.
                columnNames.add(columnName);
                // Record it in declaration order too. Only reached for
                // non-generated columns -- the generated-column branch above
                // exits via `continue`, which is deliberate: a generated column
                // is a pure function of the stored columns, so it adds nothing
                // to row identity, and it is not carried in the CDC payload for
                // the writer to compare.
                if (columnName != null) {
                    orderedColumnNames.add(columnName);
                    if (!isNullColumn) {
                        notNullColumnNames.add(stripBackticks(columnName));
                    }
                }
            }
        }
    }

    /**
     * Whether the configured column list keeps at least one column this CREATE
     * declares.
     *
     * @param definitions the statement's top-level parse children.
     * @return true when at least one column would be emitted, or when the
     *         statement declares no column at all.
     */
    private boolean declaresAnyKeptColumn(List<ParseTree> definitions) {
        boolean sawColumn = false;
        for (ParseTree tree : definitions) {
            if (!(tree instanceof MySqlParser.CreateDefinitionsContext)) {
                continue;
            }
            for (ParseTree subtree : ((MySqlParser.CreateDefinitionsContext) tree).children) {
                if (!(subtree instanceof MySqlParser.ColumnDeclarationContext)) {
                    continue;
                }
                sawColumn = true;
                String clean = stripBackticks(columnDeclarationName(subtree));
                if (clean != null && !clean.isEmpty()
                        && this.columnFilter.keeps(this.columnFilterDatabase, this.cleanTableName, clean)) {
                    return true;
                }
            }
        }
        return !sawColumn;
    }

    /**
     * Records a column-level key constraint ({@code c INT PRIMARY KEY},
     * {@code c INT NOT NULL UNIQUE}, {@code c SERIAL}) in the key sets.
     *
     * <p>Both sets feed {@link #keepsCreateColumn}, so a column the configured
     * column list excludes is still created when the table's ORDER BY names
     * it. Only the collection happens here; which constraint does what to
     * nullability and to the sorting key stays in
     * {@link #parseColumnDefinitions}.</p>
     *
     * @param subtree the parse subtree of the column declaration.
     * @param primaryKeyColumns receives a column-level PRIMARY KEY column.
     * @param uniqueKeyColumns receives a column-level UNIQUE / SERIAL column,
     *                         the fallback identity of a table with no
     *                         PRIMARY KEY.
     */
    private static void collectColumnLevelKeys(ParseTree subtree, Set<String> primaryKeyColumns,
                                               Set<String> uniqueKeyColumns) {
        String name = stripBackticks(columnDeclarationName(subtree));
        if (name == null || name.isEmpty()) {
            return;
        }
        String lower = name.toLowerCase();
        for (ParseTree child : ((MySqlParser.ColumnDeclarationContext) subtree).children) {
            if (!(child instanceof MySqlParser.ColumnDefinitionContext)) {
                continue;
            }
            MySqlParser.ColumnDefinitionContext definition = (MySqlParser.ColumnDefinitionContext) child;
            if (isSerial(definition.dataType())) {
                uniqueKeyColumns.add(lower);
            }
            for (ParseTree constraint : definition.children) {
                if (constraint instanceof MySqlParser.PrimaryKeyColumnConstraintContext) {
                    primaryKeyColumns.add(lower);
                } else if (constraint instanceof MySqlParser.UniqueKeyColumnConstraintContext) {
                    uniqueKeyColumns.add(lower);
                }
            }
        }
    }

    /**
     * The column name a column declaration declares, without emitting
     * anything.
     *
     * @param subtree the parse subtree of the column declaration.
     * @return the name as written, or null when the subtree carries none.
     */
    private static String columnDeclarationName(ParseTree subtree) {
        for (ParseTree child : ((MySqlParser.ColumnDeclarationContext) subtree).children) {
            if (child instanceof MySqlParser.FullColumnNameContext) {
                return child.getText();
            }
        }
        return null;
    }

    /**
     * True for an {@code AUTO_INCREMENT} column constraint. The grammar puts
     * {@code AUTO_INCREMENT} and {@code ON UPDATE CURRENT_TIMESTAMP} in the
     * same alternative, so the token itself has to be checked.
     */
    private static boolean isAutoIncrement(ParseTree constraint) {
        return constraint instanceof MySqlParser.AutoIncrementColumnConstraintContext
                && ((MySqlParser.AutoIncrementColumnConstraintContext) constraint).AUTO_INCREMENT() != null;
    }

    /** True for the {@code SERIAL} pseudo-type (Spec 07.01 §3.2 rule 5). */
    private static boolean isSerial(MySqlParser.DataTypeContext dataType) {
        return dataType instanceof MySqlParser.SimpleDataTypeContext
                && ((MySqlParser.SimpleDataTypeContext) dataType).SERIAL() != null;
    }

    /**
     * Strips backticks so a column name from the parse tree can be compared
     * with one taken from an index-column list, which may quote differently.
     *
     * <p>Package-private: also called from {@link ReplacingMergeTreeKeyPolicy}.</p>
     *
     * @param name a column name, possibly backtick-quoted.
     * @return the name without backticks, or null if the input was null.
     */
    static String stripBackticks(String name) {
        return name == null ? null : name.replace("`", "");
    }

    /** An identifier ClickHouse accepts without quoting. */
    private static final Pattern SIMPLE_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /**
     * A table reference of a statement, split on the dots that are NOT inside
     * backticks, with the outer backticks of each part removed.
     *
     * <p>{@code `my.db`.`t.1`} is the database {@code my.db} and the table
     * {@code t.1}; a plain {@code split("\\.")} would cut it in four.</p>
     */
    static final class TableRef {
        /** The explicit database qualifier, or null when the reference is unqualified. */
        final String database;
        /** The table name without outer backticks. */
        final String table;
        /** Whether the table was written in backticks (kept quoted in the output). */
        final boolean tableQuoted;

        TableRef(String database, String table, boolean tableQuoted) {
            this.database = database;
            this.table = table;
            this.tableQuoted = tableQuoted;
        }
    }

    /**
     * Splits {@code [db.]table} (as {@code getText()} returns it, so without
     * whitespace) into its parts, respecting backticks. A doubled backtick
     * inside a quoted part is one literal backtick.
     *
     * @param text the table reference as written, e.g. {@code `db`.`t`}
     * @return the parts; {@link TableRef#database} is null when unqualified
     */
    static TableRef parseTableRef(String text) {
        List<String> parts = new ArrayList<>();
        List<Boolean> quoted = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuote = false;
        boolean currentQuoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '`') {
                if (inQuote && i + 1 < text.length() && text.charAt(i + 1) == '`') {
                    current.append('`');
                    i++;
                } else {
                    inQuote = !inQuote;
                    currentQuoted = true;
                }
            } else if (c == '.' && !inQuote) {
                parts.add(current.toString());
                quoted.add(currentQuoted);
                current.setLength(0);
                currentQuoted = false;
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        quoted.add(currentQuoted);
        int last = parts.size() - 1;
        String database = last >= 1 ? parts.get(last - 1) : null;
        return new TableRef(database, parts.get(last), quoted.get(last));
    }

    /**
     * Renders an identifier for ClickHouse: backtick-quoted (with {@code `}
     * and {@code \} escaped) when {@code force} is set or when it is not a
     * plain identifier, bare otherwise.
     */
    static String quoteIdentifier(String name, boolean force) {
        if (!force && SIMPLE_IDENTIFIER.matcher(name).matches()) {
            return name;
        }
        return "`" + name.replace("\\", "\\\\").replace("`", "``") + "`";
    }

    /**
     * The destination database a statement's table lives in: the table's
     * explicit database qualifier, resolved through the SAME chain the record
     * path resolves a table's database with
     * ({@link #destinationDatabase(String)}) -- the session
     * {@link #databaseName} ONLY when the reference is unqualified. In
     * replication-history mode every table lives in the configured history
     * database, so the qualifier is ignored there.
     */
    private String targetDatabase(String explicitDatabase) {
        if (explicitDatabase == null || explicitDatabase.isEmpty() || isReplicationHistoryEnabled()) {
            return this.databaseName;
        }
        return destinationDatabase(explicitDatabase);
    }

    /**
     * Maps a SOURCE database name to the database its tables are mirrored in,
     * applying the same chain the record path applies
     * ({@code ClickHouseBatchWriter.resolveDatabaseName} and
     * {@code DebeziumChangeEventCapture.getDatabaseName}):
     * {@code clickhouse.common.database.prefix}, then the
     * {@code clickhouse.database.schema.suffix} template, then
     * {@code clickhouse.database.override.map} -- checked against the fully
     * transformed name first and the raw source name second, exactly as the
     * writer does.
     *
     * <p>Without this, a statement naming its own database
     * ({@code ALTER TABLE db2.t ...}) emitted {@code db2.t} while the record
     * path wrote that same table into {@code pre_db2}, so the ALTER failed
     * with Code: 81 UNKNOWN_DATABASE and, being non-retryable, stopped
     * replication for every table on the host.</p>
     *
     * @param sourceDatabase a database name as the SOURCE wrote it
     * @return the destination database name
     */
    String destinationDatabase(String sourceDatabase) {
        if (sourceDatabase == null || sourceDatabase.isEmpty()) {
            return this.databaseName;
        }
        if (isReplicationHistoryEnabled()) {
            return this.databaseName;
        }
        String source = stripBackticks(sourceDatabase);
        if (source == null || source.isEmpty()) {
            return this.databaseName;
        }
        String prefix = this.config == null ? null : this.config.getString(
                ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_COMMON_DATABASE_PREFIX.toString());
        String name = Utils.applyDatabasePrefix(source, prefix);
        name = name + resolvedDatabaseSchemaSuffix(source);
        if (sourceToDestinationMap != null) {
            // The writer checks the fully transformed name first, then the raw
            // source name (ClickHouseBatchWriter.resolveDatabaseName).
            if (sourceToDestinationMap.containsKey(name)) {
                return sourceToDestinationMap.get(name);
            }
            if (sourceToDestinationMap.containsKey(source)) {
                return sourceToDestinationMap.get(source);
            }
        }
        return name;
    }

    /**
     * The {@code clickhouse.database.schema.suffix} the record path appends to
     * a database name, with the template's {@code {{ schema }}} resolved.
     *
     * <p>{@code DebeziumChangeEventCapture.getDatabaseName} resolves the
     * placeholder from {@code Utils.extractSchemaFromTopic(topic)}, and the
     * MySQL topic format is {@code {topic.prefix}.{database}.{table}}, so for
     * this MySQL listener the schema IS the source database name. The suffix is
     * therefore a pure function of the configuration and the source database,
     * which is why an explicitly qualified table can be resolved per name.</p>
     *
     * @param sourceDatabase the database name as the SOURCE wrote it
     * @return the resolved suffix, or {@code ""} when the option is off
     */
    private String resolvedDatabaseSchemaSuffix(String sourceDatabase) {
        if (this.config == null
                || !this.config.getBoolean(ClickHouseSinkConnectorConfigVariables
                        .CLICKHOUSE_DATABASE_SCHEMA_SUFFIX.toString())) {
            return "";
        }
        String template = this.config.getString(ClickHouseSinkConnectorConfigVariables
                .CLICKHOUSE_COMMON_SCHEMA_TEMPLATE.toString());
        return Utils.resolveSchemaTemplate(template, sourceDatabase);
    }

    /** {@code database.table} for ClickHouse; the table keeps the quoting it was written with. */
    private static String qualified(String database, TableRef table, boolean forceDatabaseQuote) {
        return quoteIdentifier(database, forceDatabaseQuote) + "." + quoteIdentifier(table.table, table.tableQuoted);
    }

    /**
     * Reads the column names of an index column list from the parse tree.
     *
     * <p>{@code getText()} on the list flattens every token together, so
     * {@code PRIMARY KEY (id ASC, name(10) DESC)} would yield
     * {@code (idASC,name(10)DESC)}. Only the column identifier of each entry
     * is taken; the sort direction and the prefix length narrow the MySQL
     * index and play no part in the ClickHouse sorting key.</p>
     *
     * @param ctx the index column list.
     * @return the column names (quoting preserved) in declaration order.
     */
    private static List<String> indexColumnNames(MySqlParser.IndexColumnNamesContext ctx) {
        List<String> columns = new ArrayList<>();
        for (ParseTree child : ctx.children) {
            if (child instanceof MySqlParser.IndexColumnNameContext) {
                MySqlParser.IndexColumnNameContext entry = (MySqlParser.IndexColumnNameContext) child;
                String name = null;
                for (ParseTree part : entry.children) {
                    if (part instanceof MySqlParser.UidContext) {
                        name = part.getText();
                        break;
                    }
                    if (part instanceof TerminalNodeImpl
                            && ((TerminalNodeImpl) part).symbol.getType() == MySqlParser.STRING_LITERAL) {
                        name = part.getText();
                        break;
                    }
                }
                columns.add(name != null ? name : entry.getText());
            }
        }
        return columns;
    }

    /**
     * Function to get the ClickHouse data type based on the MySQL data type in the CREATE TABLE statement.
     * It handles precision and scale for data types such as numeric and datetime.
     *
     * @param parsedDataType The parsed data type from the MySQL statement.
     * @param colDefTree The column definition context for retrieving the data type.
     * @param columnName The name of the column.
     * @return The corresponding ClickHouse data type as a string.
     */
    private String getClickHouseDataType(String parsedDataType, ParseTree colDefTree, String columnName) {
        int precision = 0;
        int scale = 0;

        String chDataType = null;
        MySqlParser.DataTypeContext dtc = ((MySqlParser.ColumnDefinitionContext) colDefTree).dataType();
        DataType dt = DataTypeConverter.getDataType(dtc);

        if (dtc instanceof MySqlParser.CollectionDataTypeContext) {
            // Skip precision and scale for ENUM and SET types. The check is on
            // the parse-tree class, not on dt.name(): the resolver reports the
            // JDBC name CHAR for both, so the old name test never matched and
            // ENUM/SET fell through to the (precision, scale) branch below,
            // which read the value list as numbers and logged an error for
            // every such column.
        } else if (parsedDataType.contains("(") && parsedDataType.contains(")") && parsedDataType.contains(",")) {
            String sanitizedDataType = parsedDataType.split("COMMENT")[0].trim();
            try {
                precision = Integer.parseInt(sanitizedDataType.substring(sanitizedDataType.indexOf("(") + 1, sanitizedDataType.indexOf(",")));
                scale = Integer.parseInt(sanitizedDataType.substring(sanitizedDataType.indexOf(",") + 1, sanitizedDataType.indexOf(")")));
            } catch (Exception e) {
                log.error("Error parsing precision, scale : columnName" + columnName);
            }
        } else if (parsedDataType.contains("(") && parsedDataType.contains(")") &&
                (containsIgnoreCase(parsedDataType, "datetime") || containsIgnoreCase(parsedDataType, "timestamp"))) {
            try {
                precision = Integer.parseInt(parsedDataType.substring(parsedDataType.indexOf("(") + 1, parsedDataType.indexOf(")")));
            } catch (Exception e) {
                log.error("Error parsing precision:ColumnName:" + columnName);
            }
        } else if (parsedDataType.contains("(") && parsedDataType.contains(")")
                && (dt.jdbcType() == java.sql.Types.DECIMAL || dt.jdbcType() == java.sql.Types.NUMERIC)) {
            // DECIMAL(M) / DEC / NUMERIC / FIXED with a precision but no scale
            // means DECIMAL(M, 0) in MySQL. Emitting a bare `Decimal` here made
            // it Decimal(10, 0) in ClickHouse, which rejects any value with more
            // than ten digits (Code: 69). The declared dimension is parsed from
            // the text; the resolver's length() is only a fallback because it
            // reports the DECIMAL default (10) for a one-dimension declaration
            // (Spec 06.04 §3.5).
            Matcher dimension = Pattern.compile("\\((\\d+)\\)").matcher(parsedDataType);
            if (dimension.find()) {
                precision = Integer.parseInt(dimension.group(1));
            } else if (dt.length() > 0) {
                precision = (int) dt.length();
            }
            scale = 0;
        }

        // Convert MySQL data type to the equivalent ClickHouse data type.
        chDataType = DataTypeConverter.convertToString(this.config, columnName,
                scale, precision, dtc, this.userProvidedTimeZone);

        Map<String, String> defaultColumnDataTypeMap = loadDefaultColumnDataTypeMapping(this.config.originalsStrings());

        // Use a single null check with optional.
        if (defaultColumnDataTypeMap != null) {
            chDataType = defaultColumnDataTypeMap.getOrDefault(columnName, chDataType);
        }

        // column_type_override.direct.* takes highest priority (over default_column_datatype_mapping)
        if (this.config != null) {
            ColumnTypeOverrideConfig overrideConfig =
                    ColumnTypeOverrideConfig.fromProperties(this.config.originalsStrings());
            if (overrideConfig.hasOverrides()) {
                String cleanColumnName = columnName != null ? columnName.replace("`", "") : columnName;
                String cleanTableName = this.cleanTableName;
                Optional<String> directOverride =
                        overrideConfig.getDirectOverride(this.databaseName, cleanTableName, cleanColumnName);
                if (directOverride.isPresent()) {
                    chDataType = directOverride.get();
                }
            }
        }

        return chDataType;
    }

    /**
     * This function handles the renaming of a column in the ALTER TABLE statement.
     * It appends the new column name to the query.
     *
     * @param tree The parse tree representing the ALTER TABLE RENAME COLUMN clause.
     */
    private void parseRenameColumn(ParseTree tree) {
        ListIterator<ParseTree> it = ((MySqlParser.AlterSpecificationContext) tree).children.listIterator();
        // this.query.append(" ").append(Constants.RENAME_COLUMN);
        // This path echoes the source tokens verbatim (RENAME, COLUMN, the two
        // names), so the existence guard has to be injected as the COLUMN
        // keyword goes past -- it cannot come from the RENAME_COLUMN constant
        // the way the other clauses get it.
        //
        // Without it, replaying an already-applied rename fails: the old name
        // no longer exists, so ClickHouse returns Code: 10
        // NOT_FOUND_COLUMN_IN_BLOCK "Cannot find column `x` to rename"
        // (measured on 24.8.14). DDL is retried indefinitely, so that single
        // failure stalls the ENTIRE replication stream. Debezium flushes
        // offsets periodically, so any restart can re-deliver DDL already
        // applied downstream.
        // The OLD name must exist in ClickHouse: resolve MySQL's
        // case-insensitive spelling to the case-sensitive one (Spec 06.03
        // §3.3). A sorting-key column cannot be renamed on the existing
        // table (Code: 524, Spec 06.05 §3.4): with the rebuild enabled the
        // rename is deferred to the rebuilt table (Spec 06.09 §3.1.1) and
        // nothing is emitted for the clause; with it disabled, loud.
        String oldName = null;
        String newName = null;
        for (ParseTree child : ((MySqlParser.AlterSpecificationContext) tree).children) {
            if (child instanceof MySqlParser.UidContext) {
                if (oldName == null) {
                    oldName = resolveExistingColumnName(child.getText());
                } else if (newName == null) {
                    newName = child.getText();
                }
            }
        }
        if (oldName != null && !keepsAlterColumn(oldName) && (newName == null || !keepsAlterColumn(newName))) {
            // Neither name is replicated: the ClickHouse table has no such
            // column to rename, and the record path never carries it. Emitting
            // RENAME COLUMN IF EXISTS would be a no-op statement, so the clause
            // is dropped and the separator it followed cleaned up.
            log.info("Not renaming column {}.{}.{} to {}: neither name is replicated ({} excludes it)",
                    this.columnFilterDatabase, this.cleanTableName, stripBackticks(oldName),
                    stripBackticks(newName),
                    DdlColumnFilter.COLUMN_INCLUDE_LIST + " / " + DdlColumnFilter.COLUMN_EXCLUDE_LIST);
            removeTrailingComma();
            return;
        }
        if (oldName != null && newName != null) {
            this.statementRenamedColumns.put(stripBackticks(oldName), stripBackticks(newName));
            String keyType = targetSortingKeyTypes().get(stripBackticks(oldName));
            if (keyType != null) {
                if (!primaryKeyRebuildEnabled()) {
                    throw keyColumnNotRepresentable(oldName, keyType, null,
                            "cannot be renamed (ALTER RENAME of a key column)");
                }
                deferKeyColumnRename(oldName, newName, keyType, null);
                removeTrailingComma();
                return;
            }
        }
        boolean guardEmitted = false;
        boolean oldNameSeen = false;
        while (it.hasNext()) {
            ParseTree child = it.next();
            if (child instanceof MySqlParser.UidContext) {
                String name = child.getText();
                if (!oldNameSeen) {
                    oldNameSeen = true;
                    name = oldName != null ? oldName : resolveExistingColumnName(name);
                }
                // Append the column name to the query
                this.query.append(" ").append(name);
            } else if (child instanceof TerminalNodeImpl) {
                // Append the terminal node text to the query
                this.query.append(" ").append(child.getText());
                if (!guardEmitted && "COLUMN".equalsIgnoreCase(child.getText())) {
                    this.query.append(" ").append(Constants.IF_EXISTS.trim());
                    guardEmitted = true;
                }
            }
        }
    }

    /**
     * Which clause is being translated. {@code CREATE} is a column of a new
     * table: nothing pre-exists, so its DEFAULT describes only the value
     * ClickHouse derives for a row that omits the column -- it back-fills
     * nothing and is carried whenever it is reproducible.
     */
    private enum ColumnClause { CREATE, ADD, MODIFY, CHANGE }

    /**
     * Translates one ADD COLUMN / MODIFY COLUMN / CHANGE COLUMN clause: gathers
     * the column name(s), the column definition and the FIRST/AFTER position
     * from the clause's children and hands them to
     * {@link #translateColumnClause}.
     *
     * @param tree The parse tree representing the ALTER TABLE clause.
     */
    private void parseAlterTable(ParseTree tree) {
        ColumnClause clause;
        if (tree instanceof AlterByAddColumnContext) {
            clause = ColumnClause.ADD;
        } else if (tree instanceof MySqlParser.AlterByModifyColumnContext) {
            clause = ColumnClause.MODIFY;
        } else if (tree instanceof MySqlParser.AlterByChangeColumnContext) {
            clause = ColumnClause.CHANGE;
        } else {
            return;
        }

        String columnName = null;
        String newColumnName = null;
        MySqlParser.ColumnDefinitionContext columnDefinition = null;
        StringBuilder columnPositionModifier = new StringBuilder();

        ListIterator<ParseTree> it = ((MySqlParser.AlterSpecificationContext) tree).children.listIterator();
        while (it.hasNext()) {
            ParseTree columnChild = it.next();
            if (columnChild instanceof MySqlParser.UidContext) {
                columnName = columnChild.getText();
                if (clause == ColumnClause.CHANGE) {
                    // Change column comes in this format ALTER TABLE change column oldcol newcol.
                    newColumnName = it.next().getText();
                }
            } else if (columnChild instanceof MySqlParser.ColumnDefinitionContext) {
                columnDefinition = (MySqlParser.ColumnDefinitionContext) columnChild;
            } else if (columnChild instanceof TerminalNodeImpl) {
                String columnPosition = columnChild.getText();
                if (columnPosition.equalsIgnoreCase(Constants.AFTER)) {
                    if (it.hasNext()) {
                        columnPositionModifier.append(columnPosition).append(" ").append(it.next().getText());
                    }
                } else if (columnPosition.equalsIgnoreCase(Constants.FIRST)) {
                    columnPositionModifier.append(columnPosition);
                }
            }
        }

        if (columnName == null || columnDefinition == null) {
            return;
        }
        if (!keepsAlterColumn(columnName)) {
            // The record path does not replicate this column, so the table
            // does not have it (or must not gain it): emitting the clause
            // would either add a column nothing writes or fail on one that is
            // not there.
            return;
        }
        translateColumnClause(clause, columnName, newColumnName, columnDefinition, columnPositionModifier.toString());
    }

    /**
     * {@code ADD COLUMN (a INT, b INT)}: every {@code (uid, columnDefinition)}
     * pair goes through the single ADD COLUMN logic (Spec 06.04 §3.1).
     *
     * @param ctx       the parenthesised ADD COLUMN list.
     * @param headerEnd index at which the "ALTER TABLE <table>" header ends.
     */
    private void parseAddColumns(MySqlParser.AlterByAddColumnsContext ctx, int headerEnd) {
        List<MySqlParser.UidContext> names = ctx.uid();
        List<MySqlParser.ColumnDefinitionContext> definitions = ctx.columnDefinition();
        for (int i = 0; i < names.size() && i < definitions.size(); i++) {
            if (!keepsAlterColumn(names.get(i).getText())) {
                continue;
            }
            if (i > 0) {
                appendClauseSeparator(headerEnd);
            }
            translateColumnClause(ColumnClause.ADD, names.get(i).getText(), null, definitions.get(i), "");
        }
    }

    /**
     * {@code ADD (a INT, INDEX idx (a), ...)}: the column declarations go
     * through the single ADD COLUMN logic; index and constraint declarations
     * have no ClickHouse equivalent and are skipped (Spec 06.03 §3.2).
     *
     * @param ctx       the parenthesised definition list.
     * @param headerEnd index at which the "ALTER TABLE <table>" header ends.
     */
    private void parseAddDefinitions(MySqlParser.AlterByAddDefinitionsContext ctx, int headerEnd) {
        boolean first = true;
        for (MySqlParser.CreateDefinitionContext definition : ctx.createDefinition()) {
            if (definition instanceof MySqlParser.ColumnDeclarationContext) {
                MySqlParser.ColumnDeclarationContext column = (MySqlParser.ColumnDeclarationContext) definition;
                if (!keepsAlterColumn(column.fullColumnName().getText())) {
                    // Not replicated: the table must not gain the column
                    // either, and no separator is left behind for it.
                    continue;
                }
                if (!first) {
                    appendClauseSeparator(headerEnd);
                }
                first = false;
                translateColumnClause(ColumnClause.ADD, column.fullColumnName().getText(), null,
                        column.columnDefinition(), "");
            } else {
                log.info("ALTER TABLE ADD (...) definition [{}] is an index or constraint, which is not "
                        + "representable in ClickHouse; skipping it", definition.getText());
            }
        }
    }

    /**
     * Translates one column clause into the ClickHouse ALTER body: type,
     * nullability (Spec 06.05), DEFAULT (Spec 06.04 §3.2), position, the
     * sorting-key policy (Spec 06.05 §3.4) and, for CHANGE, the separate
     * RENAME statement (Spec 06.04 §3.1).
     *
     * @param clause                 which clause this is.
     * @param columnName             the (old) column name as written in MySQL.
     * @param newColumnName          the new name for CHANGE, else null.
     * @param columnDefinition       the column definition (type and constraints).
     * @param columnPositionModifier "FIRST" / "AFTER x" or "".
     */
    private void translateColumnClause(ColumnClause clause, String columnName, String newColumnName,
                                       MySqlParser.ColumnDefinitionContext columnDefinition,
                                       String columnPositionModifier) {
        boolean isAlterChangeColumn = clause == ColumnClause.CHANGE;
        if (clause != ColumnClause.ADD) {
            // The column already exists in ClickHouse: emit its ClickHouse
            // spelling, not MySQL's case-insensitive one (Spec 06.03 §3.3).
            columnName = resolveExistingColumnName(columnName);
        }
        // CHANGE COLUMN c c <type> is a MODIFY: a self-rename is rejected by
        // ClickHouse with Code: 15 DUPLICATE_COLUMN.
        boolean renames = isAlterChangeColumn && newColumnName != null
                && !stripBackticks(columnName).equals(stripBackticks(newColumnName));

        String modifier;
        String modifierWithNull;
        // In MySQL, ADD/MODIFY/CHANGE COLUMN without an explicit NULL/NOT NULL
        // constraint makes the column nullable, so default to Nullable when the
        // current schema cannot be retrieved from ClickHouse.
        boolean isNullColumn = true;
        switch (clause) {
            case ADD:
                modifier = Constants.ADD_COLUMN;
                modifierWithNull = Constants.ADD_COLUMN_NULLABLE;
                break;
            case CHANGE:
                if (renames) {
                    // The MODIFY half names the OLD column, which is gone once
                    // the RENAME half has been applied, so a replay would fail
                    // with Code: 10 without the guard (Spec 06.04 §3.1).
                    modifier = Constants.MODIFY_COLUMN_IF_EXISTS;
                    modifierWithNull = Constants.MODIFY_COLUMN_IF_EXISTS_NULLABLE;
                } else {
                    modifier = Constants.MODIFY_COLUMN;
                    modifierWithNull = Constants.MODIFY_COLUMN_NULLABLE;
                }
                break;
            default:
                modifier = Constants.MODIFY_COLUMN;
                modifierWithNull = Constants.MODIFY_COLUMN_NULLABLE;
                break;
        }

        String columnType = null;
        String defaultModifier = null;
        MySqlParser.DefaultColumnConstraintContext defaultConstraint = null;
        boolean nullExplicitlySet = false;

        if (clause == ColumnClause.ADD) {
            // Recorded for the rebuild plan's provenance (Spec 06.09 §3.1):
            // an added column is ADDED_DEFAULTED unless AUTO_INCREMENT below
            // marks it SOURCE_VALUED.
            this.statementAddedColumns.put(stripBackticks(columnName), Boolean.FALSE);
        }

        for (ParseTree columnDefChild : columnDefinition.children) {
            if (columnDefChild instanceof MySqlParser.DataTypeContext) {
                // The type comes from the data-type node only. Deriving it
                // again from every later constraint (AUTO_INCREMENT, ON UPDATE
                // CURRENT_TIMESTAMP, COLLATE, ...) lost the declared precision:
                // DATETIME(6) ... ON UPDATE CURRENT_TIMESTAMP(6) came out as
                // DateTime64(0, 0).
                String chDataType = getClickHouseDataType(columnDefChild.getText(), columnDefinition, columnName);
                columnType = chDataType != null ? chDataType : columnDefChild.getText();
                if (clause == ColumnClause.ADD && isSerial((MySqlParser.DataTypeContext) columnDefChild)) {
                    // SERIAL implies NOT NULL (Spec 07.01 §3.2 rule 5).
                    nullExplicitlySet = true;
                    isNullColumn = false;
                }
            } else if (columnDefChild instanceof MySqlParser.NullColumnConstraintContext) {
                nullExplicitlySet = true;
                if (columnDefChild.getText().equalsIgnoreCase(Constants.NULL))
                    isNullColumn = true;
                else if(columnDefChild.getText().equalsIgnoreCase(Constants.NOT_NULL)) {
                    // ADD COLUMN: honoured. A brand-new column has no
                    // existing rows to violate the constraint, so
                    // ClickHouse accepts a non-Nullable ADD.
                    //
                    // MODIFY/CHANGE COLUMN: the column KEEPS its existing
                    // ClickHouse nullability (Spec 06.05 §3.2 rule 2).
                    // Converting an existing Nullable column to
                    // non-Nullable requires a DEFAULT expression or
                    // ClickHouse rejects it with
                    //   Code: 36 BAD_ARGUMENTS "Cannot convert column
                    //   '<c>' from nullable type ... to non-nullable
                    //   type ... Please specify DEFAULT expression in
                    //   ALTER MODIFY COLUMN statement" (measured on
                    //   24.8.14), and a retried DDL stalls the stream;
                    // Nullable(T) loses no source value. An existing
                    // NON-Nullable column, however, must stay non-Nullable:
                    // widening it to Nullable (the previous rule) is not
                    // what the source says and turns a restatement into a
                    // real type change ClickHouse has to apply. Unknown
                    // schema -> Nullable, which holds every value.
                    if (clause == ColumnClause.ADD) {
                        isNullColumn = false;
                    } else {
                        Boolean existingNullable = targetColumnNullability().get(stripBackticks(columnName));
                        isNullColumn = existingNullable == null || existingNullable;
                    }
                }
            } else if (isAutoIncrement(columnDefChild) && clause == ColumnClause.ADD) {
                // AUTO_INCREMENT implies NOT NULL (Spec 06.05 §3.6 rule 3); a
                // brand-new column has no existing rows to violate it.
                nullExplicitlySet = true;
                isNullColumn = false;
                // Its values are generated by the source: SOURCE_VALUED if it
                // becomes part of the new key (Spec 06.09 §3.1).
                this.statementAddedColumns.put(stripBackticks(columnName), Boolean.TRUE);
            } else if (columnDefChild instanceof MySqlParser.PrimaryKeyColumnConstraintContext) {
                // A column-level PRIMARY KEY declares the statement's identity
                // (judged in enforcePrimaryKeyPolicy, Spec 06.07 §3.1) and,
                // like every MySQL key column, implies NOT NULL on ADD.
                this.statementPrimaryKey = new ArrayList<>(Collections.singletonList(columnName));
                if (clause == ColumnClause.ADD) {
                    nullExplicitlySet = true;
                    isNullColumn = false;
                }
            } else if (columnDefChild instanceof MySqlParser.DefaultColumnConstraintContext) {
                // Resolved below, once the type and nullability are known
                // (Spec 06.04 §3.2).
                defaultConstraint = (MySqlParser.DefaultColumnConstraintContext) columnDefChild;
            } else if (columnDefChild instanceof MySqlParser.CommentColumnConstraintContext) {
                // Ignore comment for now.
            } else if (columnDefChild instanceof MySqlParser.GeneratedColumnConstraintContext) {
                // GENERATED ALWAYS AS (expr) on an ALTER: map the
                // generation expression to a DEFAULT expression, NOT to
                // the column type. Without this branch the clause fell
                // into the catch-all `else` below and OVERWROTE
                // columnType with the raw expression text, producing
                // malformed DDL like "ADD COLUMN c AS(a+b)" instead of
                // "ADD COLUMN c Int32 DEFAULT a+b". This mirrors the
                // CREATE TABLE path (Constants.GENERATED_COLUMN_KIND =
                // DEFAULT): the column keeps its declared type, and the
                // source value still wins because Debezium carries the
                // generated column's value in the row image (a
                // MATERIALIZED column would reject that INSERT, Code 44).
                String genExpr = extractGeneratedExpression(
                        (MySqlParser.GeneratedColumnConstraintContext) columnDefChild);
                if (!genExpr.isEmpty()) {
                    defaultModifier = Constants.GENERATED_COLUMN_KIND + " " + genExpr;
                }
            }
            // Every other column constraint (AUTO_INCREMENT, ON UPDATE,
            // COLLATE, UNIQUE, PRIMARY KEY, CHECK, VISIBLE, ...) has no
            // ClickHouse column equivalent and is ignored.
        }

        // If null is not explicitly set, the column's current nullability in
        // ClickHouse decides (clean identifiers, Spec 06.03 §3.3). Unknown ->
        // Nullable, which holds every source value.
        if (!nullExplicitlySet) {
            Boolean existingNullable = targetColumnNullability().get(stripBackticks(columnName));
            isNullColumn = existingNullable == null || existingNullable;
        }

        // DEFAULT (Spec 06.04 §3.2): a generated column's expression has
        // already set the modifier; otherwise resolve the declared default --
        // or, on ADD COLUMN, the implicit one MySQL back-filled with.
        if (defaultModifier == null) {
            defaultModifier = resolveDefault(clause, defaultConstraint, columnName, columnType,
                    columnDefinition, isNullColumn);
        }

        if (renames) {
            this.statementRenamedColumns.put(stripBackticks(columnName), stripBackticks(newColumnName));
        }

        // Sorting-key policy (Spec 06.05 §3.4): ClickHouse rejects EVERY type
        // change and every rename of a sorting-key column with Code: 524, so a
        // MODIFY/CHANGE of one is never emitted against the existing table.
        // Skip it when the existing column already holds every value of the
        // requested type (rule 2); a widening, non-comparable or renaming
        // change is what MySQL rebuilds its clustered index for, and so does
        // the replica: deferred to the rebuilt table (rule 3, Spec 06.09
        // §3.1.1) -- or, with ddl.primary.key.rebuild=false, loud rather than
        // a statement that fails on every retry and takes the neighbouring
        // clauses down with it.
        if (clause != ColumnClause.ADD) {
            String existingKeyType = targetSortingKeyTypes().get(stripBackticks(columnName));
            if (existingKeyType != null) {
                KeyColumnTypeChange.Verdict verdict = KeyColumnTypeChange.compare(existingKeyType, columnType);
                boolean positioned = columnPositionModifier != null && !columnPositionModifier.isEmpty();
                if (!renames && verdict == KeyColumnTypeChange.Verdict.SAME_OR_NARROWER) {
                    if (!positioned) {
                        log.warn("Sorting-key column {}.{}.{}: key column type change to {} is not representable "
                                        + "in ClickHouse (Code: 524, the sorting key is fixed at CREATE); keeping {} "
                                        + "which holds every value of the source type. Clause skipped.",
                                this.databaseName, this.cleanTableName, stripBackticks(columnName), columnType,
                                existingKeyType);
                        removeTrailingComma();
                        return;
                    }
                    // The clause moves the column (Spec 06.05 §3.4 rule 2): a
                    // MODIFY that restates the IDENTICAL type with FIRST/AFTER
                    // is accepted on a sorting-key column as a metadata-only
                    // reorder (measured on 24.8.14), so the position is kept
                    // and the existing type -- never the requested one -- is
                    // restated. Loss-free: the column and its values are
                    // untouched.
                    log.warn("Sorting-key column {}.{}.{}: key column type change to {} is not representable "
                                    + "in ClickHouse (Code: 524); keeping {} which holds every value of the "
                                    + "source type, and restating it with the requested position [{}].",
                            this.databaseName, this.cleanTableName, stripBackticks(columnName), columnType,
                            existingKeyType, columnPositionModifier);
                    columnType = existingKeyType;
                    isNullColumn = false;
                    defaultModifier = null;
                } else {
                    if (!primaryKeyRebuildEnabled()) {
                        if (renames) {
                            throw keyColumnNotRepresentable(columnName, existingKeyType, columnType,
                                    "cannot be renamed to " + newColumnName + " (ALTER RENAME of a key column)");
                        }
                        throw keyColumnNotRepresentable(columnName, existingKeyType, columnType,
                                verdict == KeyColumnTypeChange.Verdict.WIDER
                                        ? "the requested type is wider than the existing column"
                                        : "the requested type is not comparable with the existing column");
                    }
                    // The translated type, under the nullability rules of Spec
                    // 06.05 §3.2 (a key column keeps its existing, non-Nullable,
                    // nullability); the DEFAULT and position of the clause do not
                    // carry over to the rebuilt table.
                    String deferredType = columnType == null ? existingKeyType
                            : isNullColumn ? "Nullable(" + columnType + ")" : columnType;
                    if (renames) {
                        deferKeyColumnRename(columnName, newColumnName, existingKeyType,
                                verdict == KeyColumnTypeChange.Verdict.SAME_OR_NARROWER ? null : deferredType);
                    } else {
                        deferKeyColumnModify(columnName, columnName, existingKeyType, deferredType, verdict);
                    }
                    if (positioned) {
                        // The position travels with the deferred clause: the
                        // rebuild restates the column with it on the empty
                        // rebuilt table (Spec 06.09 §3.1.1 / §3.3 step 3b).
                        String nameOnRebuilt = stripBackticks(renames ? newColumnName : columnName);
                        this.deferredColumnPositions.put(nameOnRebuilt, columnPositionModifier);
                        log.warn("Sorting-key column {}.{}.{}: position [{}] deferred to the rebuilt table as a "
                                        + "restatement of {} (Spec 06.09 §3.1.1)",
                                this.databaseName, this.cleanTableName, stripBackticks(columnName),
                                columnPositionModifier, nameOnRebuilt);
                    }
                    removeTrailingComma();
                    return;
                }
            }
        }

        // If column name and column type are defined, append them to the query.
        if (columnName != null && columnType != null)
            if (isNullColumn) {
                this.query.append(" ").append(String.format(modifierWithNull, columnName, columnType)).append(" ");
            }
            else {
                this.query.append(" ").append(String.format(modifier, columnName, columnType));
            }

        if (defaultModifier != null && defaultModifier.isEmpty() == false) {
            this.query.append(" ").append(defaultModifier);
        }

        if (columnPositionModifier != null && !columnPositionModifier.isEmpty()) {
            this.query.append(" ").append(columnPositionModifier);
        }

        if (renames) {
            postProcessModifyColumn(columnName, newColumnName);
        }

        // Check for ALIAS companion column for ADD operations
        if (clause == ColumnClause.ADD && this.config != null) {
            ColumnTypeOverrideConfig overrideConfig =
                    ColumnTypeOverrideConfig.fromProperties(this.config.originalsStrings());
            if (overrideConfig.hasOverrides()) {
                String cleanTableName = this.cleanTableName;
                String cleanColumnName = columnName != null ? columnName.replace("`", "") : "";
                List<ColumnTypeOverrideConfig.AliasOverrideEntry> aliasOverrides =
                        overrideConfig.getAliasOverrides(this.databaseName, cleanTableName);
                for (ColumnTypeOverrideConfig.AliasOverrideEntry entry : aliasOverrides) {
                    if (entry.getColumn().equalsIgnoreCase(cleanColumnName)) {
                        // Append companion ALIAS column as additional ALTER TABLE statement
                        this.query.append("\n")
                                .append("ALTER TABLE ").append(this.tableName)
                                .append(" ADD COLUMN `").append(entry.getAliasColumnName()).append("` ")
                                .append(entry.getAliasType())
                                .append(" ALIAS ").append(entry.getExpression());
                    }
                }
            }
        }

        String trimmedQuery = this.query.toString().trim();
        this.query.delete(0, this.query.toString().length()).append(trimmedQuery);
    }

    /** The scale of a {@code DateTime64(p[, tz])} column type. */
    private static final Pattern DATETIME64_SCALE = Pattern.compile("^DateTime64\\((\\d+)");

    /** UTC wall clock to the second, for the CURRENT_TIMESTAMP back-fill literal. */
    private static final DateTimeFormatter UTC_SECONDS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    /**
     * Resolves the {@code DEFAULT} of one column clause (Spec 06.04 §3.2).
     *
     * <p>A ClickHouse DEFAULT never changes a replicated value -- every row
     * image carries the source value -- but it IS the value ClickHouse
     * back-fills into the rows that pre-date an {@code ADD COLUMN}, while
     * MySQL back-filled those same rows with the column's declared or
     * implicit default at the moment of the ALTER. The two must agree, or
     * every pre-existing row of the column diverges, count-clean and for
     * good.</p>
     *
     * <ul>
     *   <li>A literal default is carried on every clause, rewritten to
     *       ClickHouse literal syntax ({@link DefaultLiteralTranslator#literalDefault}).</li>
     *   <li>On {@code CREATE TABLE} nothing pre-exists, so no row can be
     *       diverged by the default: it is carried when it is a literal, and
     *       a {@code CURRENT_TIMESTAMP}/{@code NOW()} default is carried as
     *       ClickHouse's own equivalent. Any other expression is MySQL's
     *       parenthesized form, dropped at INFO -- a CREATE back-fills no row,
     *       so the source value always wins from the first replicated insert.</li>
     *   <li>On {@code ADD COLUMN}: {@code CURRENT_TIMESTAMP}/{@code NOW()}
     *       becomes the DDL event's own instant; an {@code ENUM ... NOT NULL}
     *       without a default gets MySQL's implicit default, the first
     *       member; any other non-literal default is a per-row (or one-shot)
     *       source computation the replica cannot reproduce and is refused
     *       loudly rather than silently zero-filled.</li>
     *   <li>On {@code MODIFY}/{@code CHANGE} nothing is back-filled, so a
     *       non-literal default is dropped at INFO.</li>
     * </ul>
     *
     * @param clause           which clause this is.
     * @param ctx              the DEFAULT constraint, or null when none is declared.
     * @param columnName       the column, for messages.
     * @param columnType       the ClickHouse type (unwrapped) the column gets.
     * @param columnDefinition the column definition (for the ENUM members).
     * @param isNullColumn     whether the ClickHouse column is Nullable.
     * @return {@code "DEFAULT <expr>"}, or null when no DEFAULT is emitted.
     */
    private String resolveDefault(ColumnClause clause, MySqlParser.DefaultColumnConstraintContext ctx,
                                  String columnName, String columnType,
                                  MySqlParser.ColumnDefinitionContext columnDefinition, boolean isNullColumn) {
        if (ctx == null) {
            // Implicit default (Spec 06.04 §3.2.2 rule 2). MySQL's implicit
            // defaults coincide with ClickHouse's zero values (0, '') except
            // for ENUM NOT NULL, whose implicit default is the first member
            // while the String column's zero value is '' -- not a member.
            if (clause != ColumnClause.MODIFY && clause != ColumnClause.CHANGE && !isNullColumn) {
                String firstMember = DefaultLiteralTranslator.firstEnumMember(columnDefinition.dataType());
                if (firstMember != null) {
                    return "DEFAULT " + firstMember;
                }
            }
            return null;
        }
        if (ctx.getChildCount() < 2 || !(ctx.getChild(1) instanceof MySqlParser.DefaultValueContext)) {
            return null;
        }
        MySqlParser.DefaultValueContext defaultValue = (MySqlParser.DefaultValueContext) ctx.getChild(1);
        boolean persistRawBytes = this.config != null
                && this.config.getBoolean(ClickHouseSinkConnectorConfigVariables.PERSIST_RAW_BYTES.toString());
        String literal = DefaultLiteralTranslator.literalDefault(defaultValue, columnType, persistRawBytes);
        if (literal != null) {
            // A `NULL` literal default is never emitted (Spec 06.04 §3.2.3).
            //
            // On a Nullable column it is implied by the type and changes no
            // stored value -- an insert that omits the column stores NULL with
            // or without it -- but ClickHouse validates a default expression on
            // every later ALTER, so keeping it turns an ordinary `MODIFY COLUMN
            // c String` into Code: 70 CANNOT_CONVERT_TYPE. MySQL renders a
            // nullable column without a default as `DEFAULT NULL` in SHOW
            // CREATE TABLE, so this shape reaches the parser constantly.
            //
            // On a non-Nullable (NOT NULL) column ClickHouse cannot represent
            // it at all: `DEFAULT NULL` there is rejected outright with Code:
            // 70 CANNOT_CONVERT_TYPE ("Cannot convert NULL to a non-nullable
            // type"), measured on 24.8.8.17 for both the CREATE and the ADD
            // COLUMN form, so emitting it produced a statement that fails on
            // every retry and stalls the stream. A NOT NULL column can hold no
            // NULL either way, so dropping it loses nothing.
            if ("NULL".equals(literal)) {
                return null;
            }
            return "DEFAULT " + literal;
        }
        if (clause == ColumnClause.CREATE) {
            // Nothing pre-exists, so no row can be diverged by this DEFAULT.
            // CURRENT_TIMESTAMP is the one non-literal a CREATE can carry
            // exactly: ClickHouse derives the insert time the same way.
            if (DefaultLiteralTranslator.isCurrentTimestampDefault(defaultValue)) {
                return "DEFAULT " + derivedNowLiteral(columnType);
            }
            log.info("Column {}: DEFAULT {} is an expression; a CREATE TABLE back-fills no row, so it is "
                            + "dropped and every replicated row carries the source value",
                    columnName, defaultValue.getText());
            return null;
        }
        if (clause != ColumnClause.ADD) {
            log.info("Column {}: DEFAULT {} is a function or expression; a MODIFY/CHANGE back-fills nothing, "
                            + "so the DEFAULT is dropped (replicated rows carry the source value)",
                    columnName, defaultValue.getText());
            return null;
        }
        if (DefaultLiteralTranslator.isCurrentTimestampDefault(defaultValue)) {
            return "DEFAULT " + eventInstantLiteral(columnName, columnType, defaultValue.getText());
        }
        throw backfillNotReproducible(columnName, defaultValue.getText(),
                "it is a value MySQL computed on the source (per row, or once at the ALTER) that the replica "
                        + "cannot reproduce for the rows that already exist");
    }

    /**
     * A CREATE TABLE {@code DEFAULT CURRENT_TIMESTAMP} as ClickHouse's own
     * derive-on-insert equivalent (Spec 06.04 §3.2). Nothing pre-exists on a
     * CREATE, so the source instant is not known and is not needed: every row
     * arrives with the value MySQL computed for it in the row image, and this
     * expression only decides what an insert that omits the column gets.
     *
     * @param columnType the ClickHouse column type.
     * @return the ClickHouse expression that derives the current instant.
     */
    private static String derivedNowLiteral(String columnType) {
        String type = columnType == null ? "" : columnType;
        if (type.startsWith("DateTime64")) {
            Matcher scaleMatcher = DATETIME64_SCALE.matcher(type);
            int scale = scaleMatcher.find() ? Integer.parseInt(scaleMatcher.group(1)) : 3;
            return "now64(" + scale + ")";
        }
        return "now()";
    }

    /**
     * The instant MySQL back-filled an {@code ADD COLUMN ... DEFAULT
     * CURRENT_TIMESTAMP} with -- the statement time, {@code source.ts_ms} of
     * the DDL event -- as a ClickHouse literal that names its zone, so the
     * stored instant does not depend on the server zone (Spec 06.04 §3.2.2
     * rule 1). Millisecond precision is what the event carries; the
     * fraction is cut to the column's scale.
     */
    private String eventInstantLiteral(String columnName, String columnType, String defaultText) {
        if (this.ddlEventTimestampMs <= 0) {
            throw backfillNotReproducible(columnName, defaultText,
                    "the DDL event carries no source.ts_ms, so the statement instant MySQL back-filled is unknown");
        }
        Instant instant = Instant.ofEpochMilli(this.ddlEventTimestampMs);
        String seconds = UTC_SECONDS.format(instant);
        String type = columnType == null ? "" : columnType;
        if (type.startsWith("DateTime64")) {
            Matcher scaleMatcher = DATETIME64_SCALE.matcher(type);
            int scale = scaleMatcher.find() ? Integer.parseInt(scaleMatcher.group(1)) : 3;
            String wallClock = seconds;
            if (scale > 0) {
                String millis = String.format("%03d", this.ddlEventTimestampMs % 1000);
                wallClock = seconds + "." + millis.substring(0, Math.min(scale, 3));
            }
            return "toDateTime64('" + wallClock + "', " + scale + ", 'UTC')";
        }
        if (type.startsWith("DateTime")) {
            return "toDateTime('" + seconds + "', 'UTC')";
        }
        throw backfillNotReproducible(columnName, defaultText,
                "a CURRENT_TIMESTAMP default on a column of ClickHouse type " + type + " has no back-fill literal");
    }

    /**
     * The loud outcome for an {@code ADD COLUMN} whose back-fill the replica
     * cannot reproduce (Spec 06.04 §3.2.2 rule 3, Invariant I9). Applying the
     * ALTER without it would leave every pre-existing row of the column
     * diverged, count-clean; nothing is emitted for the statement.
     */
    private DDLReplicationException backfillNotReproducible(String columnName, String defaultText, String why) {
        String message = String.format(
                "ADD COLUMN %s.%s.%s DEFAULT %s cannot be replicated: %s. MySQL back-filled the rows that "
                        + "pre-date the column with that value; creating the column without it would leave every "
                        + "such row diverged from the source (count-clean). Not retried. Remedy: add the column on "
                        + "ClickHouse by hand with the values the source holds (or re-snapshot the table), then "
                        + "skip this statement with ignore.ddl.regex. Source DDL: [%s]",
                this.databaseName, this.cleanTableName, stripBackticks(columnName), defaultText, why,
                this.originalSql);
        log.error(message);
        return new DDLReplicationException(message, null);
    }

    /**
     * Function to create the RENAME COLUMN statement of a translated CHANGE
     * COLUMN, as a separate statement after the MODIFY.
     *
     * @param oldCol The old column name (already resolved against ClickHouse).
     * @param newCol The new column name.
     */
    private void postProcessModifyColumn(String oldCol, String newCol) {
        this.query.append("\n");
        // IF EXISTS, so replaying an already-applied rename is a no-op rather
        // than a stream-stalling failure. Debezium flushes offsets
        // periodically, so a restart re-delivers every DDL event committed
        // since the last flush; a rename is not self-idempotent, because once
        // applied the old name is gone. Measured on 24.8.14, the replay fails
        // with Code: 10 NOT_FOUND_COLUMN_IN_BLOCK "Cannot find column `x` to
        // rename", and since DDL is retried indefinitely that stalls the
        // ENTIRE replication stream, not just this table.
        //
        // Targets the DESTINATION database like the MODIFY half; the source
        // database name of a qualified identifier is not a ClickHouse database.
        String rename = "ALTER TABLE %s " + Constants.RENAME_COLUMN + " %s to %s";
        this.query.append(String.format(rename, qualifiedTargetTable(), oldCol, newCol));
    }

    /**
     * Defers the rename of an old-key column to the rebuilt table (Spec 06.09
     * §3.1.1): records {@code RENAME COLUMN old TO new} and, when the clause
     * also changes the type, {@code MODIFY COLUMN new <type>}.
     *
     * @param oldName      the column's ClickHouse spelling, as written (may be backticked).
     * @param newName      the new name, as written.
     * @param existingType the column's existing ClickHouse type.
     * @param newType      the translated new type, or null when the type does not change.
     */
    private void deferKeyColumnRename(String oldName, String newName, String existingType, String newType) {
        String rename = "RENAME COLUMN " + oldName + " TO " + newName;
        this.deferredRenameClauses.add(rename);
        this.deferredRenamedColumns.put(stripBackticks(oldName), stripBackticks(newName));
        log.warn("Sorting-key column {}.{}.{}: rename to {} cannot be applied to the existing table (Code: 524); "
                        + "deferred to the rebuilt table as [{}] (Spec 06.09 §3.1.1)",
                this.databaseName, this.cleanTableName, stripBackticks(oldName), stripBackticks(newName), rename);
        if (newType != null) {
            deferKeyColumnModify(oldName, newName, existingType, newType, null);
        }
    }

    /**
     * Defers the re-typing of an old-key column to the rebuilt table (Spec
     * 06.09 §3.1.1 / Spec 06.05 §3.4 rule 3): records
     * {@code MODIFY COLUMN <name> <type>}, where the name is the column's NEW
     * name when the same statement renames it.
     *
     * @param oldName      the column's ClickHouse spelling, as written.
     * @param name         the name the column carries on the rebuilt table, as written.
     * @param existingType the column's existing ClickHouse type.
     * @param newType      the translated new type.
     * @param verdict      the width comparison, or null when the clause also renames.
     */
    private void deferKeyColumnModify(String oldName, String name, String existingType, String newType,
                                      KeyColumnTypeChange.Verdict verdict) {
        String modify = String.format(Constants.MODIFY_COLUMN, name, newType);
        this.deferredModifyClauses.add(modify);
        this.deferredRetypedColumns.put(stripBackticks(name), newType);
        log.warn("Sorting-key column {}.{}.{}: type change from {} to {} ({}) cannot be applied to the existing "
                        + "table (Code: 524); deferred to the rebuilt table as [{}] (Spec 06.09 §3.1.1)",
                this.databaseName, this.cleanTableName, stripBackticks(oldName), existingType, newType,
                verdict == null ? "with the rename" : verdict == KeyColumnTypeChange.Verdict.WIDER
                        ? "wider than the existing column" : "not comparable with the existing column", modify);
    }

    /** Whether the walked statement deferred any clause on an old-key column (Spec 06.09 §3.1.1). */
    private boolean hasDeferredKeyClauses() {
        return !this.deferredDropClauses.isEmpty() || !this.deferredRenameClauses.isEmpty()
                || !this.deferredModifyClauses.isEmpty();
    }

    /** The deferred clauses in application order: DROP, then RENAME, then MODIFY (Spec 06.09 §3.3 step 3b). */
    private List<String> deferredClauses() {
        List<String> all = new ArrayList<>(this.deferredDropClauses);
        all.addAll(this.deferredRenameClauses);
        all.addAll(this.deferredModifyClauses);
        return all;
    }

    /**
     * The ALTER target as ClickHouse must see it: the destination database
     * (backticked) and the table part of the source identifier, with any
     * source database prefix dropped.
     */
    private String qualifiedTargetTable() {
        return qualified(this.databaseName, parseTableRef(this.tableName), true);
    }

    /**
     * Translates an ALTER TABLE against the table's OWN database: an explicit
     * {@code db2.t} qualifier wins over the session database (through the
     * database override map), and the session database is used only for an
     * unqualified {@code t}. {@link #databaseName} is switched for the
     * statement so every lookup and emitted name below agrees, and restored
     * afterwards so a following statement is not affected.
     */
    @Override
    public void enterAlterTable(MySqlParser.AlterTableContext alterTableContext) {
        String sessionDatabase = this.databaseName;
        for (ParseTree child : alterTableContext.children) {
            if (child instanceof TableNameContext) {
                this.databaseName = targetDatabase(parseTableRef(child.getText()).database);
                break;
            }
        }
        try {
            translateAlterTable(alterTableContext);
        } finally {
            this.databaseName = sessionDatabase;
        }
    }

    private void translateAlterTable(MySqlParser.AlterTableContext alterTableContext) {
        List<ParseTree> pt = alterTableContext.children;
        // Index in this.query where the "ALTER TABLE <table>" header ends and the
        // clause list begins. Separators and the empty-statement check below are
        // measured against this so a clause that emits nothing (an index, a key,
        // ALGORITHM/LOCK hints, a suppressed key-column MODIFY) cannot leave a
        // stray comma or a bare header.
        int headerEnd = -1;
        // A RENAME TO clause becomes its own statement AFTER the ALTER body, so
        // "ADD COLUMN c INT, RENAME TO t2" keeps the ADD (Spec 06.04 §3.4).
        String renameTarget = null;
        // The target table's existing schema is read at most once per statement.
        this.targetColumnNullability = null;
        this.targetSortingKeyTypes = null;
        this.statementDropsPrimaryKey = false;
        this.statementPrimaryKey = null;
        this.statementAddedColumns.clear();
        this.statementDroppedColumns.clear();
        this.statementRenamedColumns.clear();
        this.deferredDropClauses.clear();
        this.deferredRenameClauses.clear();
        this.deferredModifyClauses.clear();
        this.deferredRenamedColumns.clear();
        this.deferredRetypedColumns.clear();
        this.deferredColumnPositions.clear();
        this.deferredDroppedColumns.clear();
        this.primaryKeyRebuildPlan = null;
        for (ParseTree tree : pt) {

            if (tree instanceof TableNameContext) {
                this.tableName = tree.getText();
                // The caller passes "" as the table name; every system.columns
                // lookup below needs the clean name of the table named HERE.
                this.cleanTableName = parseTableRef(this.tableName).table;
                this.query.append(String.format(Constants.ALTER_TABLE, qualifiedTargetTable()));
                headerEnd = this.query.length();
            } else if (tree instanceof AlterByAddColumnContext
                    || tree instanceof MySqlParser.AlterByModifyColumnContext
                    || tree instanceof MySqlParser.AlterByChangeColumnContext) {
                parseAlterTable(tree);
            } else if (tree instanceof MySqlParser.AlterByAddColumnsContext) {
                parseAddColumns((MySqlParser.AlterByAddColumnsContext) tree, headerEnd);
            } else if (tree instanceof MySqlParser.AlterByAddDefinitionsContext) {
                parseAddDefinitions((MySqlParser.AlterByAddDefinitionsContext) tree, headerEnd);
            } else if (tree instanceof MySqlParser.AlterByDropColumnContext) {
                // Drop Column.
                // DESTRUCTIVE: renders the column drop the SOURCE database
                // already performed and Debezium is replicating; the connector
                // never originates a drop. Blast radius is the single named
                // column of the single mirrored table; IF EXISTS makes a
                // replay a no-op.
                StringBuilder dropClause = new StringBuilder();
                for (ParseTree dropColumnTree : ((MySqlParser.AlterByDropColumnContext) (tree)).children) {
                    if (dropColumnTree instanceof MySqlParser.UidContext) {
                        String droppedColumn = resolveExistingColumnName(dropColumnTree.getText());
                        String cleanDropped = stripBackticks(droppedColumn);
                        if (!keepsAlterColumn(droppedColumn)) {
                            // Never created in ClickHouse: nothing to drop,
                            // and recording it as dropped would put it into
                            // the rebuild plan as a column of the old table.
                            log.info("Not dropping column {}.{}.{}: it is not replicated ({} excludes "
                                            + "it), so the ClickHouse table never had it",
                                    this.columnFilterDatabase, this.cleanTableName, cleanDropped,
                                    DdlColumnFilter.COLUMN_INCLUDE_LIST + " / "
                                            + DdlColumnFilter.COLUMN_EXCLUDE_LIST);
                            continue;
                        }
                        // Leaves the keyless all-columns identity (Spec 06.09 §3.1).
                        this.statementDroppedColumns.add(cleanDropped);
                        if (targetSortingKeyTypes().containsKey(cleanDropped) && primaryKeyRebuildEnabled()) {
                            // A sorting-key column cannot be dropped from the
                            // existing table (Code: 524); MySQL drops it inside
                            // its clustered-index rebuild, and so does the
                            // replica: deferred to the rebuilt table (Spec
                            // 06.09 §3.1.1), nothing emitted here.
                            String deferred = String.format(Constants.DROP_COLUMN, droppedColumn);
                            this.deferredDropClauses.add(deferred);
                            this.deferredDroppedColumns.add(cleanDropped);
                            // DESTRUCTIVE: statement text is only translated/logged here; nothing is executed against any database.
                            log.warn("Sorting-key column {}.{}.{}: DROP COLUMN cannot be applied to the existing "
                                            + "table (Code: 524); deferred to the rebuilt table as [{}] (Spec 06.09 "
                                            + "§3.1.1)", this.databaseName, this.cleanTableName, cleanDropped, deferred);
                        } else {
                            if (dropClause.length() > 0) {
                                dropClause.append(",");
                            }
                            dropClause.append(String.format(Constants.DROP_COLUMN, droppedColumn));
                        }

                        // Check for ALIAS column companion drops
                        if (this.config != null) {
                            ColumnTypeOverrideConfig overrideConfig =
                                    ColumnTypeOverrideConfig.fromProperties(this.config.originalsStrings());
                            if (overrideConfig.hasOverrides()) {
                                String cleanTableName = this.cleanTableName;
                                String droppedColName = stripBackticks(droppedColumn);
                                List<ColumnTypeOverrideConfig.AliasOverrideEntry> aliasOverrides =
                                        overrideConfig.getAliasOverrides(this.databaseName, cleanTableName);
                                for (ColumnTypeOverrideConfig.AliasOverrideEntry entry : aliasOverrides) {
                                    if (entry.getColumn().equalsIgnoreCase(droppedColName)) {
                                        if (dropClause.length() > 0) {
                                            dropClause.append(",");
                                        }
                                        dropClause.append(String.format(Constants.DROP_COLUMN,
                                                entry.getAliasColumnName()));
                                    }
                                }
                            }
                        }
                    }
                }
                if (dropClause.length() > 0) {
                    this.query.append(" ").append(dropClause);
                } else {
                    // Every drop of this clause was deferred: leave no separator
                    // behind (Spec 06.07 §3.4, no bare ALTER).
                    removeTrailingComma();
                }
            } else if (tree instanceof MySqlParser.AlterByRenameColumnContext) {
                parseRenameColumn(tree);
            } else if (tree instanceof MySqlParser.AlterByRenameContext) {
                renameTarget = renameTargetTable((MySqlParser.AlterByRenameContext) tree);
            } else if (tree instanceof MySqlParser.AlterByAddPrimaryKeyContext) {
                // No ClickHouse equivalent (the sorting key is fixed at CREATE);
                // recorded and judged against the target key once the whole
                // statement is known (Spec 06.07 §3.1).
                MySqlParser.IndexColumnNamesContext keyColumns =
                        ((MySqlParser.AlterByAddPrimaryKeyContext) tree).indexColumnNames();
                this.statementPrimaryKey = keyColumns == null ? new ArrayList<>() : indexColumnNames(keyColumns);
                log.info("ALTER TABLE clause [{}] declares the primary key; nothing is emitted for it, the "
                        + "identity is checked against the target sorting key", tree.getText());
                removeTrailingComma();
            } else if (tree instanceof MySqlParser.AlterByDropPrimaryKeyContext) {
                this.statementDropsPrimaryKey = true;
                log.info("ALTER TABLE clause [{}] drops the primary key; nothing is emitted for it, the "
                        + "identity is checked against the target sorting key", tree.getText());
                removeTrailingComma();
            } else if (isDataChangingSpecification(tree)) {
                // A clause that rewrites the stored values of rows MySQL already holds
                // (CONVERT TO CHARACTER SET re-encodes every string column with no row
                // events; EXCHANGE/IMPORT/DISCARD TABLESPACE move whole partitions in or
                // out) cannot be skipped: ClickHouse would keep the old values and the
                // count-clean compare would not show it. Refuse loudly instead (Spec 06.03
                // section 3.2 and Spec 06.08 section 3.1).
                throw new DDLReplicationException("ALTER TABLE clause [" + tree.getText()
                        + "] rewrites the stored values of existing rows and cannot be replicated; refusing to "
                        + "skip it silently. DDL: [" + this.originalSql + "]", null);
            } else if (isNoOpSpecification(tree)) {
                // Indexes, keys, foreign keys, DROP PRIMARY KEY, column
                // DEFAULT changes, charset/collation, table options,
                // ALGORITHM/LOCK hints and partition operations have no
                // ClickHouse equivalent and nothing is lost by skipping them
                // (Spec 06.03 §3.2). Emitting nothing but leaving the
                // separators behind produced "ALTER TABLE t, MODIFY ..." or a
                // bare "ALTER TABLE t" -- both Code: 62 -- so drop the
                // separator this clause was preceded by; the trailing cleanup
                // at the end removes any that followed it.
                log.info("ALTER TABLE clause [{}] is not representable in ClickHouse; skipping clause",
                        tree.getText());
                removeTrailingComma();
            } else if (tree instanceof TerminalNodeImpl) {
                if (((TerminalNodeImpl) tree).symbol.getType() == MySqlParser.COMMA) {
                    // Emit a separator only when a clause has already produced
                    // output after the header and the query does not already end
                    // in one. Appending eagerly let a no-op clause leave a
                    // leading "ALTER TABLE t," or a doubled comma (Code: 62).
                    appendClauseSeparator(headerEnd);
                }
            } else if (tree instanceof MySqlParser.AlterSpecificationContext) {
                // Every alterSpecification alternative of the grammar is either
                // translated above or classified as a no-op; reaching this
                // branch means the grammar gained a clause this translator
                // does not know. Stop loudly rather than emit a bare or partial
                // ALTER (Invariant I9).
                throw new DDLReplicationException("ALTER TABLE clause not supported by the DDL translator: ["
                        + tree.getText() + "] (" + tree.getClass().getSimpleName() + ") in ["
                        + this.originalSql + "]", null);
            }
        }
        // A skipped clause in trailing position leaves the separator that
        // preceded it dangling once the clause itself emits nothing.
        removeTrailingComma();
        // The statement's net row identity versus the replica's (Spec 06.07
        // §3.1): a change is rebuilt at the DDL barrier (Spec 06.09) -- or,
        // with the rebuild disabled, loud and nothing emitted.
        enforcePrimaryKeyPolicy();
        // Every clause emitted nothing (e.g. a lone ADD PRIMARY KEY): the query
        // is just "ALTER TABLE t", which ClickHouse rejects with Code: 62. Clear
        // it so executeDDL's `!query.isEmpty()` guard skips it instead of
        // stalling the stream on an un-representable, retried-forever statement.
        if (headerEnd >= 0 && this.query.length() <= headerEnd) {
            this.query.setLength(0);
        }
        if (renameTarget != null) {
            if (this.query.length() > 0) {
                this.query.append("\n");
            }
            // An unqualified new name stays in the table's own database (MySQL
            // semantics); a qualified one moves the table to that database.
            TableRef renamed = parseTableRef(renameTarget);
            this.query.append(String.format(Constants.ALTER_RENAME_TABLE, qualifiedTargetTable(),
                    qualified(targetDatabase(renamed.database), renamed, true)));
        }
    }

    /**
     * Judges the statement's net row identity against the replica's sorting
     * key (Spec 06.07 §3.1) once every clause has been walked.
     *
     * <ul>
     *   <li>Key unknown (no lookup, table not found, or {@code ORDER BY
     *       tuple()}): nothing can be checked; the key clauses stay skipped.</li>
     *   <li>Restatement (the declared key's column set equals the sorting
     *       key's): skipped at INFO.</li>
     *   <li>Otherwise -- a different key, or {@code DROP PRIMARY KEY} with no
     *       replacement -- the source no longer identifies rows the way the
     *       replica does. ClickHouse cannot re-key a table in place and keeping
     *       the old key collapses rows the source keeps distinct, so the
     *       replica is rebuilt under the new key at the DDL barrier (Spec
     *       06.09): a {@link PrimaryKeyRebuildPlan} is recorded and the
     *       statement's other clauses are emitted as usual. With
     *       {@code ddl.primary.key.rebuild=false} the statement is refused
     *       loudly instead, naming the manual rebuild (Invariant I9).</li>
     * </ul>
     */
    private void enforcePrimaryKeyPolicy() {
        boolean deferred = hasDeferredKeyClauses();
        if (!this.statementDropsPrimaryKey && this.statementPrimaryKey == null && !deferred) {
            return;
        }
        Set<String> existingKey = new LinkedHashSet<>();
        for (String keyColumn : targetSortingKeyTypes().keySet()) {
            if (!isConnectorColumn(keyColumn)) {
                existingKey.add(keyColumn.toLowerCase());
            }
        }
        if (existingKey.isEmpty()) {
            log.info("Table {}.{}: sorting key unknown to the DDL translator; ADD/DROP PRIMARY KEY skipped "
                    + "(Spec 06.07 §3.1 rule 1)", this.databaseName, this.cleanTableName);
            return;
        }
        String existing = "(" + String.join(",", existingKey) + ")";
        if (this.statementPrimaryKey != null) {
            Set<String> requestedKey = new LinkedHashSet<>();
            for (String column : this.statementPrimaryKey) {
                requestedKey.add(stripBackticks(column).toLowerCase());
            }
            if (requestedKey.equals(existingKey) && !deferred) {
                log.info("Table {}.{}: PRIMARY KEY {} restates the ClickHouse sorting key; nothing to do",
                        this.databaseName, this.cleanTableName, existing);
                return;
            }
            String requested = "(" + String.join(",", requestedKey) + ")";
            if (!primaryKeyRebuildEnabled()) {
                throw identityChangeNotRepresentable(requested, existing);
            }
            List<String> newKey = new ArrayList<>();
            for (String column : this.statementPrimaryKey) {
                newKey.add(stripBackticks(column));
            }
            this.primaryKeyRebuildPlan = planRebuild(existingKey, newKey, false, requested, existing);
            return;
        }
        if (!this.statementDropsPrimaryKey) {
            // Only a deferred DROP/MODIFY/CHANGE/RENAME of a key column: a
            // rebuild under the SAME identity -- the current key with the
            // renames applied and the dropped columns removed (Spec 06.09
            // §3.1.2), as MySQL rebuilds its clustered index for such a
            // change. Every key column dropped falls through to the keyless
            // identity below, as a DROP PRIMARY KEY would.
            List<String> newKey = new ArrayList<>();
            for (String keyColumn : targetSortingKeyTypes().keySet()) {
                if (!isConnectorColumn(keyColumn) && !anyEqualsIgnoreCase(this.deferredDroppedColumns, keyColumn)) {
                    newKey.add(renamedName(keyColumn));
                }
            }
            if (!newKey.isEmpty()) {
                // A keyless table's identity is every stored column (Spec
                // 06.05 §3.6), possibly Nullable under allow_nullable_key = 1;
                // a same-identity rebuild of it stays keyless, so the rebuilt
                // table keeps every key column's nullability (Spec 06.09
                // §3.1.2). Planned as a declared key, the rebuild stripped the
                // Nullable from every key column the statement did not touch.
                boolean keyless = isKeylessIdentity(existingKey);
                this.primaryKeyRebuildPlan = planRebuild(existingKey, newKey, keyless,
                        "(" + String.join(",", newKey) + ") (the same identity; a key column is re-typed, renamed "
                                + "or dropped" + (keyless ? "; keyless all-columns identity" : "") + ")", existing);
                return;
            }
        }
        String requested = this.statementDropsPrimaryKey ? "none (DROP PRIMARY KEY without a replacement)"
                : "none (every key column dropped)";
        if (!primaryKeyRebuildEnabled()) {
            throw identityChangeNotRepresentable(requested, existing);
        }
        // The identity a keyless table has on this replica: every stored
        // non-connector column after the statement, in position order (Spec
        // 06.05 §3.6 / Spec 06.09 §3.1), under the names it carries after
        // the statement.
        List<String> newKey = new ArrayList<>();
        for (String column : targetColumnNullability().keySet()) {
            if (!isConnectorColumn(column) && !anyEqualsIgnoreCase(this.statementDroppedColumns, column)
                    && !anyEqualsIgnoreCase(this.statementAddedColumns.keySet(), column)) {
                newKey.add(renamedName(column));
            }
        }
        newKey.addAll(this.statementAddedColumns.keySet());
        if (newKey.isEmpty()) {
            throw identityChangeNotRepresentable(requested, existing,
                    "the replica's columns are unknown to the DDL translator, so the keyless all-columns "
                            + "identity cannot be derived");
        }
        this.primaryKeyRebuildPlan = planRebuild(existingKey, newKey, true,
                "(" + String.join(",", newKey) + ") (keyless all-columns identity)", existing);
    }

    /**
     * Whether the replica's current sorting key is the keyless all-columns
     * identity of Spec 06.05 §3.6: every stored non-connector column is a key
     * column. Such a key may hold {@code Nullable} columns (the table carries
     * {@code allow_nullable_key = 1}); a declared {@code PRIMARY KEY} never does
     * (Spec 06.05 §3.3). Unknown columns (no lookup) answer false, which keeps
     * the declared-key rebuild of Spec 06.09 §3.3.1 step 3.
     *
     * @param existingKey the replica's sorting key, connector columns removed, lower-cased.
     */
    private boolean isKeylessIdentity(Set<String> existingKey) {
        Set<String> stored = new LinkedHashSet<>();
        for (String column : targetColumnNullability().keySet()) {
            if (!isConnectorColumn(column)) {
                stored.add(column.toLowerCase());
            }
        }
        return !stored.isEmpty() && stored.equals(existingKey);
    }

    /**
     * Whether {@code ddl.primary.key.rebuild} is on (default true, Spec 06.09
     * §2): a change of row identity is then rebuilt at the DDL barrier
     * instead of refused.
     */
    private boolean primaryKeyRebuildEnabled() {
        if (this.config == null) {
            return true;
        }
        String value = this.config.originalsStrings().get(SinkConnectorLightWeightConfig.DDL_PRIMARY_KEY_REBUILD);
        return value == null || value.trim().isEmpty() || Boolean.parseBoolean(value.trim());
    }

    /**
     * Builds the rebuild plan for an identity change (Spec 06.09 §3.1),
     * classifying every new-key column by provenance; a column the statement
     * neither adds nor the replica has is loud.
     *
     * @param existingKey     the replica's sorting key, connector columns removed, lower-cased.
     * @param newKey          the new key, clean names in order.
     * @param keylessFallback whether {@code newKey} is the keyless all-columns identity.
     * @param requested       the requested key as rendered for the log / refusal message.
     * @param existing        the existing key as rendered for the log / refusal message.
     */
    private PrimaryKeyRebuildPlan planRebuild(Set<String> existingKey, List<String> newKey, boolean keylessFallback,
                                              String requested, String existing) {
        Map<String, PrimaryKeyRebuildPlan.Provenance> provenance = new LinkedHashMap<>();
        for (String column : newKey) {
            Boolean autoIncrement = getIgnoreCase(this.statementAddedColumns, column);
            if (autoIncrement != null) {
                provenance.put(column, autoIncrement
                        ? PrimaryKeyRebuildPlan.Provenance.SOURCE_VALUED
                        : PrimaryKeyRebuildPlan.Provenance.ADDED_DEFAULTED);
            } else if (anyEqualsIgnoreCase(targetColumnNullability().keySet(), column)
                    || anyEqualsIgnoreCase(targetSortingKeyTypes().keySet(), column)
                    || anyEqualsIgnoreCase(this.deferredRenamedColumns.values(), column)) {
                // An existing column, possibly under the new name a deferred
                // rename gives it on the rebuilt table (Spec 06.09 §3.1.1).
                provenance.put(column, PrimaryKeyRebuildPlan.Provenance.EXISTING);
            } else {
                throw identityChangeNotRepresentable(requested, existing, "key column " + column
                        + " is unknown to the replica: the statement does not add it and the ClickHouse table "
                        + "has no such column, so the new identity cannot be represented");
            }
        }
        List<String> deferred = deferredClauses();
        PrimaryKeyRebuildPlan plan = new PrimaryKeyRebuildPlan(this.databaseName, this.cleanTableName,
                new ArrayList<>(existingKey), newKey, keylessFallback, provenance, this.originalSql, deferred,
                this.deferredRenamedColumns, this.deferredRetypedColumns, this.deferredColumnPositions);
        log.warn("Table {}.{}: the source changes its PRIMARY KEY from {} to {} (provenance {}); the ClickHouse "
                        + "sorting key is fixed at CREATE TABLE (Code: 524), so the table is rebuilt under the new key -- "
                        + "rebuild scheduled at the DDL barrier (Spec 06.09).{} Source DDL: [{}]",
                this.databaseName, this.cleanTableName, existing, requested, provenance,
                deferred.isEmpty() ? "" : " Clauses on old-key columns deferred to the rebuilt table (Spec 06.09 "
                        + "§3.1.1): " + deferred + ".", this.originalSql);
        return plan;
    }

    /** The name {@code column} carries after the walked statement (Spec 06.09 §3.1.1), else itself. */
    private String renamedName(String column) {
        String renamed = getIgnoreCase(this.statementRenamedColumns, column);
        return renamed != null ? renamed : column;
    }

    private static boolean anyEqualsIgnoreCase(Collection<String> names, String name) {
        for (String candidate : names) {
            if (candidate.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    private static <V> V getIgnoreCase(Map<String, V> map, String key) {
        for (Map.Entry<String, V> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    /** A column the connector manages itself, never part of the source identity. */
    private static boolean isConnectorColumn(String column) {
        return column.equalsIgnoreCase(VERSION_COLUMN)
                || column.equalsIgnoreCase(SIGN_COLUMN)
                || column.equalsIgnoreCase(IS_DELETED_COLUMN)
                || column.equalsIgnoreCase("_" + IS_DELETED_COLUMN)
                || column.equalsIgnoreCase(DELETED_TIME_COLUMN)
                || column.equalsIgnoreCase(DELETED_FROM_TIME_COLUMN)
                || column.equalsIgnoreCase(OPERATION_COLUMN);
    }

    /**
     * The loud outcome for a change of row identity the replica cannot follow
     * (Spec 06.07 §3.1 rule 3, Invariant I9).
     */
    private DDLReplicationException identityChangeNotRepresentable(String requestedKey, String existingKey) {
        return identityChangeNotRepresentable(requestedKey, existingKey, null);
    }

    /**
     * As {@link #identityChangeNotRepresentable(String, String)}, naming in
     * addition why the automatic rebuild (Spec 06.09) cannot plan the change.
     */
    private DDLReplicationException identityChangeNotRepresentable(String requestedKey, String existingKey,
                                                                   String reason) {
        String message = String.format(
                "Table %s.%s: the source changes its PRIMARY KEY to %s but the ClickHouse sorting key is %s. "
                        + "ClickHouse fixes the sorting key at CREATE TABLE (Code: 524), and keeping the old key "
                        + "would collapse rows the source keeps distinct, so this cannot be applied by ALTER and is "
                        + "not retried.%s Manual rebuild required: re-create `%s`.%s with ORDER BY matching the new "
                        + "key and re-snapshot the table. Source DDL: [%s]",
                this.databaseName, this.cleanTableName, requestedKey, existingKey,
                reason == null ? "" : " " + reason + ".", this.databaseName,
                this.cleanTableName, this.originalSql);
        log.error(message);
        return new DDLReplicationException(message, null);
    }

    /**
     * The clauses that change the stored values of rows MySQL already holds:
     * CONVERT TO CHARACTER SET, DISCARD and IMPORT TABLESPACE, and the
     * partition operations that move rows in or out (EXCHANGE, DISCARD and
     * IMPORT PARTITION). Every other no-op clause, including DROP and TRUNCATE
     * PARTITION (ignored under disable.drop.truncate, Spec 06.08 §3.3), leaves
     * the rows as they are. Spec 06.03 §3.2.
     */
    private static boolean isDataChangingSpecification(ParseTree tree) {
        if (tree instanceof MySqlParser.AlterByConvertCharsetContext
                || tree instanceof MySqlParser.AlterByDiscardTablespaceContext
                || tree instanceof MySqlParser.AlterByImportTablespaceContext) {
            return true;
        }
        if (tree instanceof MySqlParser.AlterPartitionContext) {
            // getText() concatenates the tokens, so the keywords are adjacent.
            String text = tree.getText().toUpperCase(Locale.ROOT);
            return text.startsWith("EXCHANGEPARTITION")
                    || text.startsWith("DISCARDPARTITION")
                    || text.startsWith("IMPORTPARTITION");
        }
        return false;
    }

    /**
     * Returns true for an ALTER specification this translator deliberately
     * drops because ClickHouse has no equivalent and nothing is lost by
     * skipping it (Spec 06.03 §3.2): indexes and keys of every kind
     * ({@code ADD}/{@code DROP PRIMARY KEY} are recorded first and judged by
     * {@link #enforcePrimaryKeyPolicy}), foreign keys, column DEFAULT changes,
     * CHECK constraints, DEFAULT CHARACTER SET, table options,
     * {@code ALGORITHM}/{@code LOCK} hints, key enable/disable, physical
     * ORDER BY, and every partition operation that moves no rows. The
     * data-changing clauses are checked first and refused by
     * {@link #isDataChangingSpecification}.
     *
     * <p>CHECK constraints (Spec 06.04 §3.1): a CHECK holds no data and MySQL
     * has already validated every replicated row against it. Echoed, an
     * unnamed CHECK, a {@code NOT ENFORCED} clause or a MySQL-only function is
     * rejected by ClickHouse and the whole statement is retried forever; and
     * when ClickHouse accepts it, it re-enforces on INSERT what the source
     * admitted. {@code DROP CONSTRAINT|CHECK} has nothing to drop because no
     * CHECK is ever created on the replica.</p>
     */
    private static boolean isNoOpSpecification(ParseTree tree) {
        return tree instanceof MySqlParser.AlterByAddCheckTableConstraintContext
                || tree instanceof MySqlParser.AlterByDropConstraintCheckContext
                || tree instanceof MySqlParser.AlterByAddIndexContext
                || tree instanceof MySqlParser.AlterByAddUniqueKeyContext
                || tree instanceof MySqlParser.AlterByAddSpecialIndexContext
                || tree instanceof MySqlParser.AlterByAddForeignKeyContext
                || tree instanceof MySqlParser.AlterByDropIndexContext
                || tree instanceof MySqlParser.AlterByDropForeignKeyContext
                || tree instanceof MySqlParser.AlterByRenameIndexContext
                || tree instanceof MySqlParser.AlterByAlterIndexVisibilityContext
                || tree instanceof MySqlParser.AlterByChangeDefaultContext
                || tree instanceof MySqlParser.AlterByAlterColumnDefaultContext
                || tree instanceof MySqlParser.AlterByAlterCheckTableConstraintContext
                || tree instanceof MySqlParser.AlterByDefaultCharsetContext
                || tree instanceof MySqlParser.AlterByTableOptionContext
                || tree instanceof MySqlParser.AlterBySetAlgorithmContext
                || tree instanceof MySqlParser.AlterByLockContext
                || tree instanceof MySqlParser.AlterByDisableKeysContext
                || tree instanceof MySqlParser.AlterByEnableKeysContext
                || tree instanceof MySqlParser.AlterByOrderContext
                || tree instanceof MySqlParser.AlterByForceContext
                || tree instanceof MySqlParser.AlterByValidateContext
                // Every partition operation (ADD/DROP/DISCARD/IMPORT/TRUNCATE/
                // COALESCE/REORGANIZE/EXCHANGE/ANALYZE/CHECK/OPTIMIZE/REBUILD/
                // REPAIR PARTITION, REMOVE/UPGRADE PARTITIONING) arrives wrapped
                // in this one alterSpecification alternative.
                || tree instanceof MySqlParser.AlterPartitionContext;
    }

    /**
     * Appends a clause separator comma only when it is safe to do so: at least
     * one clause has already emitted output past the ALTER TABLE header, and the
     * query does not already end in a comma. This prevents a leading comma
     * ("ALTER TABLE t, ...") or a doubled comma when a preceding ALTER clause
     * emits nothing (ADD PRIMARY KEY, ALGORITHM/LOCK hints).
     *
     * @param headerEnd index at which the "ALTER TABLE <table>" header ends.
     */
    private void appendClauseSeparator(int headerEnd) {
        if (headerEnd < 0) {
            this.query.append(",");
            return;
        }
        int end = this.query.length();
        while (end > 0 && Character.isWhitespace(this.query.charAt(end - 1))) {
            end--;
        }
        if (end <= headerEnd) {
            // No clause content emitted yet after the header.
            return;
        }
        if (this.query.charAt(end - 1) == ',') {
            // Already separated.
            return;
        }
        this.query.append(",");
    }

    /**
     * Drops a single trailing comma from the generated query, if present.
     * <p>
     * Separators are emitted eagerly as the ALTER clause list is walked, so a
     * clause that turns out to emit nothing (an ALGORITHM or LOCK hint) leaves
     * a dangling comma behind. No-op when the query is empty.
     */
    private void removeTrailingComma() {
        int length = this.query.length();
        if (length > 0 && this.query.charAt(length - 1) == ',') {
            this.query.deleteCharAt(length - 1);
        }
    }

    /**
     * Extracts the new table name of an {@code ALTER TABLE ... RENAME [TO|AS]}
     * clause. A qualified target ({@code RENAME TO db2.t2}) is returned as
     * written; the caller splits it with {@link #parseTableRef} and keeps its
     * explicit database, so the table is moved to {@code db2} rather than
     * silently kept in the session database (Spec 06.04 §3.4).
     *
     * @param tree The parse tree representing the RENAME clause.
     * @return the new table reference as written, or null if none was found.
     */
    private static String renameTargetTable(MySqlParser.AlterByRenameContext tree) {
        String newTableName = null;
        for (ParseTree alterByRenameChildren : tree.children) {
            if (alterByRenameChildren instanceof MySqlParser.UidContext
                    || alterByRenameChildren instanceof MySqlParser.FullIdContext) {
                newTableName = alterByRenameChildren.getText();
            }
        }
        return newTableName;
    }

    // ------------------------------------------------------------------
    // Target-schema access (Spec 06.03 §3.3 / §3.4)
    // ------------------------------------------------------------------

    /** The injected lookup, or the DBMetadata-backed default. */
    private TargetSchemaLookup targetSchemaLookup() {
        if (this.targetSchemaLookup == null) {
            this.targetSchemaLookup = new MetadataTargetSchemaLookup();
        }
        return this.targetSchemaLookup;
    }

    /** Column name -> Nullable? of the ALTER target, read once per statement. */
    private Map<String, Boolean> targetColumnNullability() {
        if (this.targetColumnNullability == null) {
            this.targetColumnNullability = targetSchemaLookup().columnNullability(this.databaseName, this.cleanTableName);
            if (this.targetColumnNullability == null) {
                this.targetColumnNullability = Collections.emptyMap();
            }
        }
        return this.targetColumnNullability;
    }

    /** Sorting-key column -> ClickHouse type of the ALTER target, read once per statement. */
    private Map<String, String> targetSortingKeyTypes() {
        if (this.targetSortingKeyTypes == null) {
            this.targetSortingKeyTypes = targetSchemaLookup().sortingKeyTypes(this.databaseName, this.cleanTableName);
            if (this.targetSortingKeyTypes == null) {
                this.targetSortingKeyTypes = Collections.emptyMap();
            }
        }
        return this.targetSortingKeyTypes;
    }

    /**
     * Resolves the name of an EXISTING column against the ClickHouse table.
     * MySQL column names are case-insensitive, ClickHouse's are not, so
     * {@code MODIFY COLUMN customername} must address {@code CustomerName}.
     * The original quoting is kept. Unchanged when the schema is unknown or
     * the name already matches exactly.
     *
     * @param rawName the column name as written in the source DDL.
     * @return the name to emit.
     */
    private String resolveExistingColumnName(String rawName) {
        if (rawName == null) {
            return null;
        }
        String plain = stripBackticks(rawName);
        Map<String, Boolean> columns = targetColumnNullability();
        if (columns.isEmpty() || columns.containsKey(plain)) {
            return rawName;
        }
        for (String actual : columns.keySet()) {
            if (actual.equalsIgnoreCase(plain)) {
                log.info("Column {} of {}.{} is spelled {} in ClickHouse; using the ClickHouse spelling",
                        plain, this.databaseName, this.cleanTableName, actual);
                return rawName.startsWith("`") ? "`" + actual + "`" : actual;
            }
        }
        return rawName;
    }

    /**
     * The loud outcome for a sorting-key column change ClickHouse cannot apply
     * (Spec 06.05 §3.4 rule 3, Invariant I9): logged and returned as a
     * {@link DDLReplicationException} that names the required manual rebuild.
     */
    private DDLReplicationException keyColumnNotRepresentable(String columnName, String existingType,
                                                              String requestedType, String reason) {
        String message = String.format(
                "Sorting-key column %s.%s.%s %s (existing ClickHouse type %s, requested %s). ClickHouse fixes "
                        + "the sorting key at CREATE TABLE and rejects this with Code: 524, so it cannot be "
                        + "applied by ALTER and is not retried. Manual rebuild required: re-create `%s`.%s with "
                        + "the new key definition and re-snapshot the table. Source DDL: [%s]",
                this.databaseName, this.cleanTableName, stripBackticks(columnName), reason, existingType,
                requestedType == null ? "n/a" : requestedType, this.databaseName, this.cleanTableName,
                this.originalSql);
        log.error(message);
        return new DDLReplicationException(message, null);
    }

    /**
     * Production {@link TargetSchemaLookup}: reads {@code system.columns}
     * through {@link DBMetadata} on the writer's connection. Answers
     * "unknown" (empty) without a connection or on a failed query, which
     * restores the pre-lookup behaviour (Nullable, no key handling); a MODIFY
     * that ClickHouse then rejects still surfaces through the DDL retry path.
     */
    private final class MetadataTargetSchemaLookup implements TargetSchemaLookup {
        @Override
        public Map<String, Boolean> columnNullability(String database, String table) {
            if (writer == null) {
                log.debug("No ClickHouse connection; schema of {}.{} is unknown to the DDL translator",
                        database, table);
                return Collections.emptyMap();
            }
            try {
                return dbMetadata.getColumnsIsNullableForTable(table, writer.getConnection(), database);
            } catch (Exception e) {
                log.error("Error retrieving NULL column schema of {}.{} from ClickHouse", database, table, e);
                return Collections.emptyMap();
            }
        }

        @Override
        public Map<String, String> sortingKeyTypes(String database, String table) {
            if (writer == null) {
                return Collections.emptyMap();
            }
            try {
                java.sql.Connection conn = writer.getConnection();
                List<String> keyColumns = dbMetadata.getSortingKeyColumns(conn, database, table);
                if (keyColumns.isEmpty()) {
                    return Collections.emptyMap();
                }
                Map<String, String> types = dbMetadata.getColumnsDataTypesForTable(table, conn, database);
                Map<String, String> keyTypes = new LinkedHashMap<>();
                for (String keyColumn : keyColumns) {
                    keyTypes.put(keyColumn, types.get(keyColumn));
                }
                return keyTypes;
            } catch (Exception e) {
                log.error("Error retrieving sorting key of {}.{} from ClickHouse", database, table, e);
                return Collections.emptyMap();
            }
        }
    }

    /**
     * This function processes the DROP TABLE statement.
     * It appends the necessary SQL query to drop the specified table.
     *
     * @param dropTableContext The context representing the DROP TABLE clause.
     */
    @Override
    public void enterDropTable(MySqlParser.DropTableContext dropTableContext) {
        log.debug("DROP TABLE enter");
        // DESTRUCTIVE: statement text is only parsed/classified/logged here; nothing is executed against any database.
        // The statement is classified as a drop in BOTH modes, so
        // disable.drop.truncate keeps its meaning (spec 06.08 section 3.3,
        // Spec 12.03 section 3.4).
        this.dropOrTruncateStatement = true;
        // History mode (Spec 12.03 section 3.4): the SCD2 table is never
        // dropped -- dropping it would erase the closed versions with it. No
        // DDL text is emitted; every named table is recorded as a bulk-close
        // request (marker 'D') that performDDLOperation applies in place of
        // the statement: only INSERTs, nothing is destroyed.
        boolean historyBulkClose = isReplicationHistoryEnabled();
        // Always IF EXISTS, regardless of the source statement: MySQL binlogs a
        // server-generated drop as `DROP TABLE db.t /* generated by server */`
        // WITHOUT the guard the user may have typed, and a replay of the bare
        // form after a restart fails and stalls the stream. Dropping a table
        // that is already gone is exactly the intended end state.
        //
        // DESTRUCTIVE: renders the table drop the SOURCE database already
        // performed and Debezium is replicating; the connector never
        // originates a drop. Blast radius is the named mirrored table(s), and
        // IF EXISTS only narrows it by making a repeat a no-op.
        if (!historyBulkClose) {
            this.query.append(Constants.DROP_TABLE).append(" ").append(Constants.IF_EXISTS);
        }
        for (ParseTree child : dropTableContext.children) {
            if (child instanceof MySqlParser.TablesContext) {
                for (ParseTree tableNameChild : ((MySqlParser.TablesContext) child).children) {
                    if (tableNameChild instanceof MySqlParser.TableNameContext) {
                        // A qualified `db2.t` drops db2's table: the explicit
                        // database wins, the session database is only the
                        // fallback for an unqualified name.
                        TableRef table = parseTableRef(tableNameChild.getText());
                        if (historyBulkClose) {
                            recordHistoryBulkClose(table.table, ClickHouseConverter.CDC_OPERATION.DELETE);
                        } else {
                            this.query.append(qualified(targetDatabase(table.database), table, false));
                        }
                    } else if (tableNameChild instanceof TerminalNodeImpl && !historyBulkClose) {
                        this.query.append(tableNameChild.getText());
                    }
                }
            } else if (child instanceof MySqlParser.IfExistsContext) {
                // Already emitted unconditionally above.
            }
        }
    }

    /**
     * This function processes the RENAME TABLE statement.
     * It appends the corresponding SQL query to rename the table.
     *
     * @param renameTableContext The context representing the RENAME TABLE clause.
     */
    @Override
    public void enterRenameTable(MySqlParser.RenameTableContext renameTableContext) {
        // IF EXISTS (accepted by ClickHouse 24.8, applies to every clause of
        // the statement): a rename is not self-idempotent, so a replay after a
        // restart must be a no-op rather than a stream-stalling failure.
        this.query.append(Constants.RENAME_TABLE).append(" ").append(Constants.IF_EXISTS);
        String originalTableName = null;
        String newTableName = null;
        for (ParseTree child : renameTableContext.children) {
            if (child instanceof MySqlParser.RenameTableClauseContext) {
                List<ParseTree> renameTableContextChildren = ((MySqlParser.RenameTableClauseContext) child).children;

                if (renameTableContextChildren.size() >= 3) {
                    originalTableName = renameTableContextChildren.get(0).getText();
                    newTableName = renameTableContextChildren.get(2).getText();
                    // A qualified side keeps its own database: RENAME TABLE a.t TO b.t moves the
                    // table across databases, so each side is mapped through the override map, not
                    // both rewritten to the listener's database. An unqualified side is in the DDL's
                    // database. Spec 06.04 section 3.4.
                    this.query.append(renameSideQualifiedName(originalTableName)).append(" to ")
                            .append(renameSideQualifiedName(newTableName));
                }
            } else if(child instanceof TerminalNodeImpl) {
                if (((TerminalNodeImpl) child).symbol.getType() == MySqlParser.COMMA) {
                    this.query.append(",");
                }
            }
        }
    }

    /**
     * One side of a RENAME TABLE, qualified for ClickHouse. A qualified side ({@code db.t}) names its own
     * database, mapped through the override map as the DDL's database is; an unqualified side ({@code t}) is in
     * the DDL's database. The table part is kept as written.
     *
     * @param sourceName the side as written in the statement, e.g. {@code `src`.t} or {@code t}
     * @return the ClickHouse name, e.g. {@code src.t} or {@code dst.t}
     */
    private String renameSideQualifiedName(String sourceName) {
        TableRef side = parseTableRef(sourceName);
        String database = side.database == null ? this.databaseName : targetDatabase(side.database);
        return qualified(database, side, false);
    }

    /**
     * This function processes the TRUNCATE TABLE statement.
     * It appends the necessary SQL query to truncate the specified table.
     *
     * @param truncateTableContext The context representing the TRUNCATE TABLE clause.
     */
    @Override
    public void enterTruncateTable(MySqlParser.TruncateTableContext truncateTableContext) {
        // DESTRUCTIVE: statement text is only parsed/classified/logged here; nothing is executed against any database.
        // The statement is classified as a truncate in BOTH modes, so
        // disable.drop.truncate keeps its meaning (spec 06.08 section 3.3,
        // Spec 12.03 section 3.4).
        this.dropOrTruncateStatement = true;
        for (ParseTree child : truncateTableContext.children) {
            if (child instanceof MySqlParser.TableNameContext) {
                // A qualified `db2.t` truncates db2's table: the explicit
                // database wins, the session database is only the fallback
                // for an unqualified name.
                TableRef table = parseTableRef(child.getText());
                if (isReplicationHistoryEnabled()) {
                    // History mode (Spec 12.03 section 3.4): the SCD2 table is
                    // never truncated -- that erased the history (the E2E run
                    // saw TRUNCATE-TABLE executed against it). No DDL text is
                    // emitted; the table is recorded as a bulk-close request
                    // (marker 'T') that performDDLOperation applies in place
                    // of the statement: only INSERTs, nothing is destroyed.
                    recordHistoryBulkClose(table.table, ClickHouseConverter.CDC_OPERATION.TRUNCATE);
                    continue;
                }
                // DESTRUCTIVE: standard mode only -- the text of a TRUNCATE MySQL
                // already executed, applied by performDDLOperation to the mirrored
                // table; the connector never originates a truncation.
                this.query.append(String.format(Constants.TRUNCATE_TABLE,
                        qualified(targetDatabase(table.database), table, true)));
            }
        }
    }
}
