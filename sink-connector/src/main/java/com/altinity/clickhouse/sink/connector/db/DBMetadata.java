package com.altinity.clickhouse.sink.connector.db;

import static com.altinity.clickhouse.sink.connector.db.BaseDbWriter.SYSTEM_DB;
import static com.altinity.clickhouse.sink.connector.db.ClickHouseDbConstants.CHECK_DB_EXISTS_SQL;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.common.ClickHouseErrorClassifier;
import com.altinity.clickhouse.sink.connector.common.ServerTimeZoneUnavailableException;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.MutablePair;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.maven.artifact.versioning.DefaultArtifactVersion;

import java.sql.*;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.*;

/**
 * This class handles metadata-related operations for interacting with ClickHouse databases,
 * such as retrieving the engine type for tables, checking if databases exist, and extracting
 * specific columns for different table engines.
 */
public class DBMetadata {

    /**
     * Logger instance for logging messages related to DBMetadata operations.
     */
    private static final Logger log = LogManager.getLogger(DBMetadata.class);

    /**
     * The maximum number of retry attempts for database operations.
     * Defaults to 10 retries. Can be configured via errors.max.retries.
     */
    static int MAX_RETRIES = 10;

    /**
     * Configuration for the ClickHouse sink connector.
     */
    private final ClickHouseSinkConnectorConfig config;

    /**
     * Constructor for DBMetadata.
     *
     * @param config The configuration for the ClickHouse sink connector.
     */
    public DBMetadata(ClickHouseSinkConnectorConfig config) {
        this.config = config;
    }

    public DBMetadata(Properties props) {
        // Create HashMap from Properties
        Map<String, String> propsMap = new HashMap<>();
        for (Map.Entry<Object, Object> entry : props.entrySet()) {
            propsMap.put(entry.getKey().toString(), entry.getValue().toString());
        }
        this.config = new ClickHouseSinkConnectorConfig(propsMap);
    }

    /**
     * Gets the configuration for the ClickHouse sink connector.
     *
     * @return The configuration object.
     */
    public ClickHouseSinkConnectorConfig getConfig() {
        return config;
    }

    /**
     * Sets the maximum number of retries for database operations.
     *
     * @param maxRetries The maximum number of retries to attempt for database operations.
     */
    public static void setMaxRetries(int maxRetries) {
        MAX_RETRIES = maxRetries;
    }

    /**
     * Enum representing the different table engine types used in ClickHouse.
     * Each engine type corresponds to a specific table engine available in ClickHouse.
     */
    public enum TABLE_ENGINE {
        /**
         * CollapsingMergeTree engine for ClickHouse tables.
         * Used for tables with collapsing versions of data.
         */
        COLLAPSING_MERGE_TREE("CollapsingMergeTree"),

        /**
         * ReplacingMergeTree engine for ClickHouse tables.
         * Used for tables with versions of data that can be replaced by newer versions.
         */
        REPLACING_MERGE_TREE("ReplacingMergeTree"),

        /**
         * ReplicatedReplacingMergeTree engine for ClickHouse tables.
         * A replicated version of the ReplacingMergeTree engine.
         */
        REPLICATED_REPLACING_MERGE_TREE("ReplicatedReplacingMergeTree"),

        /**
         * MergeTree engine for ClickHouse tables.
         * The most commonly used engine for tables with sorted data.
         */
        MERGE_TREE("MergeTree"),

        /**
         * Default engine for ClickHouse tables.
         * Represents a generic or unspecified engine type.
         */
        DEFAULT("default");

        private final String engine;

        /**
         * Gets the name of the table engine.
         *
         * @return The engine name as a string.
         */
        public String getEngine() {
            return engine;
        }

        /**
         * Constructor for the TABLE_ENGINE enum.
         *
         * @param engine The engine name associated with the enum constant.
         */
        TABLE_ENGINE(String engine) {
            this.engine = engine;
        }
    }

    /**
     * Wrapper function to get the engine type and specific column details for the table.
     * @param conn The database connection.
     * @param databaseName The name of the database.
     * @param tableName The name of the table.
     * @return A MutablePair containing the table engine type and the associated column information.
     */
    public MutablePair<TABLE_ENGINE, String> getTableEngine(Connection conn, String databaseName, String tableName) throws SQLException {
        MutablePair<TABLE_ENGINE, String> result;
        try {
            result = getTableEngineUsingSystemTables(conn, databaseName, tableName);
        } catch(SQLException sq) {
            result = getTableEngineUsingShowTable(conn, databaseName, tableName);
        }

        return result;
    }

    /**
     * Function to check if database exists by querying the information schema tables.
     * @param conn
     * @param databaseName
     * @return
     */
    public boolean checkIfDatabaseExists(Connection conn, String databaseName) throws SQLException {

        int retryCount = 0;
        boolean result = false;

        while (!result && retryCount < MAX_RETRIES) {
            try {
                retryCount++;
                if (retryCount > 1) {
                    // A "Retrying" line means a retry happened (spec 08.03 section 3.3):
                    // the first attempt is not a retry and stays silent at INFO. Logged
                    // before every attempt, this line was 218 lines per 20 minutes of
                    // steady-state noise on a healthy deployment.
                    log.info("Retrying checkIfDatabaseExists for database {}, attempt {} of {}",
                            databaseName, retryCount, MAX_RETRIES);
                }
                try (Statement retryStmt = conn.createStatement()) {
                    String showSchemaQuery = String.format(CHECK_DB_EXISTS_SQL, databaseName);
                    ResultSet retryRs = retryStmt.executeQuery(showSchemaQuery);
                    if (retryRs != null && retryRs.next()) {
                        String response = retryRs.getString(1);
                        if (response.equalsIgnoreCase(databaseName)) {
                            result = true;
                        }
                    }
                    retryRs.close();
                }
            } catch (Exception retryException) {
                log.error("Retry attempt ({}/{}) failed", retryCount,MAX_RETRIES, retryException);
                // if config disable thread pool is false, then initiate new connection
                conn = reconnectIfPooled(conn, databaseName);
            }
        }

        return result;
    }

    /**
     * Function to return Engine type for table.
     * This function calls the "show create table" SQL
     * to get the schema of the table and determines its engine type.
     *
     * @param conn The database connection.
     * @param databaseName The name of the database.
     * @param tableName The name of the table.
     * @return A MutablePair containing the engine type of the table and
     *         additional column information if applicable.
     */
    public MutablePair<TABLE_ENGINE, String> getTableEngineUsingShowTable(Connection conn, String databaseName,
                                                                          String tableName) {
        MutablePair<TABLE_ENGINE, String> result = new MutablePair<>();

        // Retry logic for handling transient failures.
        int retryCount = 0;

        while (retryCount < MAX_RETRIES) {
            try (Statement stmt = conn.createStatement()) {
                String showSchemaQuery = String.format("show create table %s.`%s`", databaseName, tableName);
                ResultSet rs = stmt.executeQuery(showSchemaQuery);
                if (rs != null && rs.next()) {
                    String response = rs.getString(1);
                    // Determine table engine type based on the response.
                    result = getEngineFromResponse(response);
                }
                rs.close();
                stmt.close();
                log.info("getTableEngineUsingShowTable ResultSet: " + rs);
                break;
            } catch (Exception e) {
                try {
                    if (conn == null || conn.isClosed()) {
                        conn = reconnectIfPooled(conn, databaseName);
                    }
                } catch (SQLException sqlException) {
                    log.error("Retry attempt ({}/{}) failed", retryCount, MAX_RETRIES,sqlException);
                }
                retryCount++;
                log.info("getTableEngineUsingShowTable exception", e);
            }
        }

        return result;
    }



    /**
     * Constant prefix for the sign column in the CollapsingMergeTree engine.
     * This prefix is used to identify the sign column in the table schema.
     */
    public static final String COLLAPSING_MERGE_TREE_SIGN_PREFIX = "CollapsingMergeTree(";

    /**
     * Constant prefix for the version column in the ReplacingMergeTree engine.
     * This prefix is used to identify the version column in the table schema.
     */
    public static final String REPLACING_MERGE_TREE_VER_PREFIX = "ReplacingMergeTree(";

    /**
     * Constant value for the version of the ReplacingMergeTree engine with an "is_deleted" column.
     * This represents the version where the "is_deleted" column is present.
     */
    public static final String REPLACING_MERGE_TREE_VERSION_WITH_IS_DELETED = "23.2";

    /**
     * Constant prefix for the version column in the ReplicatedReplacingMergeTree engine.
     * This prefix is used to identify the version column in the table schema for the
     * ReplicatedReplacingMergeTree engine.
     * */
    public static final String REPLICATED_REPLACING_MERGE_TREE_VER_PREFIX = "ReplicatedReplacingMergeTree(";

    /**
     * Engine name of the Replicated variant of CollapsingMergeTree. It resolves to
     * {@link TABLE_ENGINE#COLLAPSING_MERGE_TREE} and is matched as a whole
     * identifier so that {@code VersionedCollapsingMergeTree} is never mistaken
     * for it.
     */
    private static final String REPLICATED_COLLAPSING_MERGE_TREE_ENGINE = "ReplicatedCollapsingMergeTree";

    /**
     * Extracts the sign column name for the CollapsingMergeTree engine from the
     * CREATE DML statement.
     *
     * @param createDML The CREATE DML statement of the table.
     * @return The sign column name, {@code null} when the engine clause has no
     *         usable sign column argument, or {@code "sign"} when the table does
     *         not use a CollapsingMergeTree engine.
     */
    public String getSignColumnForCollapsingMergeTree(String createDML) {
        EngineClause engine = parseEngineClause(createDML);
        if (isCollapsingMergeTreeEngine(engine.name())) {
            return parseCollapsingSignColumn(engine);
        }
        log.error("Error: Trying to retrieve sign from table that is not CollapsingMergeTree");
        return "sign";
    }

    /**
     * Engine name and comma-separated arguments read from a table definition.
     *
     * @param name      The engine name as a whole identifier, or null when absent.
     * @param arguments The engine arguments; empty when the engine has none or its
     *                  argument list is unterminated.
     */
    private record EngineClause(String name, List<String> arguments) {

        private static final EngineClause NONE = new EngineClause(null, Collections.emptyList());
    }

    /**
     * Reads a table's engine clause: the engine name and its arguments, taken from
     * a {@code SHOW CREATE TABLE} response (the text after {@code ENGINE =},
     * case-insensitive) or from a {@code system.tables.engine_full} value, which
     * starts with the engine name.
     *
     * @param response The table definition, may be null.
     * @return The parsed engine clause; the name is null when none is present.
     */
    private static EngineClause parseEngineClause(String response) {
        if (response == null) {
            return EngineClause.NONE;
        }
        String sql = response.trim();
        String clause = engineClause(sql);
        int nameEnd = 0;
        while (nameEnd < clause.length() && isIdentifierPart(clause.charAt(nameEnd))) {
            nameEnd++;
        }
        if (nameEnd == 0) {
            return EngineClause.NONE;
        }
        return new EngineClause(clause.substring(0, nameEnd), engineArguments(clause, nameEnd));
    }

    /**
     * Returns the text starting at the engine name: after {@code ENGINE =} in a
     * {@code SHOW CREATE TABLE} statement (case-insensitive), or the whole trimmed
     * definition when there is no such keyword. The keyword is ignored inside
     * quoted strings and identifiers.
     *
     * @param sql The table definition.
     * @return The engine clause; the whole definition when no ENGINE keyword is found.
     */
    private static String engineClause(String sql) {
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (isQuote(c)) {
                i = skipQuoted(sql, i);
                continue;
            }
            if (isKeywordAt(sql, i, "ENGINE")) {
                int j = i + 6;
                while (j < sql.length() && Character.isWhitespace(sql.charAt(j))) {
                    j++;
                }
                if (j < sql.length() && sql.charAt(j) == '=') {
                    return sql.substring(j + 1).trim();
                }
            }
            i++;
        }
        return sql;
    }

    /**
     * Checks whether a keyword appears at an index as a whole word.
     *
     * @param text    The text to scan.
     * @param start   The index to test.
     * @param keyword The keyword to look for, compared case-insensitively.
     * @return true when the keyword starts at the index and is not part of a
     *         longer identifier.
     */
    private static boolean isKeywordAt(String text, int start, String keyword) {
        int end = start + keyword.length();
        return text.regionMatches(true, start, keyword, 0, keyword.length())
                && (start == 0 || !isIdentifierPart(text.charAt(start - 1)))
                && (end >= text.length() || !isIdentifierPart(text.charAt(end)));
    }

    /**
     * Splits the argument list of the engine call whose name ends at nameEnd.
     * Commas inside quoted strings or identifiers and inside nested parentheses do
     * not split an argument, so a comma in a ZooKeeper path stays in its argument.
     *
     * @param clause  The engine clause starting at the engine name.
     * @param nameEnd The index just past the engine name.
     * @return The raw argument segments; empty when the engine has no argument
     *         list or the list is unterminated.
     */
    private static List<String> engineArguments(String clause, int nameEnd) {
        int i = nameEnd;
        while (i < clause.length() && Character.isWhitespace(clause.charAt(i))) {
            i++;
        }
        if (i >= clause.length() || clause.charAt(i) != '(') {
            return Collections.emptyList();
        }
        List<String> arguments = new ArrayList<>();
        int start = i + 1;
        int depth = 0;
        while (i < clause.length()) {
            char c = clause.charAt(i);
            if (isQuote(c)) {
                i = skipQuoted(clause, i);
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    arguments.add(clause.substring(start, i));
                    return arguments;
                }
            } else if (c == ',' && depth == 1) {
                arguments.add(clause.substring(start, i));
                start = i + 1;
            }
            i++;
        }
        return Collections.emptyList();
    }

    /**
     * Checks whether an engine name is CollapsingMergeTree or its Replicated
     * variant, compared as a whole identifier.
     *
     * @param engineName The engine name, may be null.
     * @return true for CollapsingMergeTree and ReplicatedCollapsingMergeTree.
     */
    private static boolean isCollapsingMergeTreeEngine(String engineName) {
        return TABLE_ENGINE.COLLAPSING_MERGE_TREE.getEngine().equalsIgnoreCase(engineName)
                || REPLICATED_COLLAPSING_MERGE_TREE_ENGINE.equalsIgnoreCase(engineName);
    }

    /**
     * Reads the sign column argument of a CollapsingMergeTree engine clause.
     * CollapsingMergeTree takes one argument (the sign column);
     * ReplicatedCollapsingMergeTree takes three (path, replica, sign) or the
     * one-argument sign column shorthand. Any other arity, a blank argument or a
     * missing argument list is logged and returns null rather than guessing a
     * column name from the other arguments.
     *
     * @param engine The parsed engine clause.
     * @return The sign column name, or null when the clause names no valid one.
     */
    private static String parseCollapsingSignColumn(EngineClause engine) {
        List<String> args = engine.arguments();
        boolean replicated = REPLICATED_COLLAPSING_MERGE_TREE_ENGINE.equalsIgnoreCase(engine.name());
        String signColumn = null;
        if (replicated && args.size() == 3) {
            signColumn = args.get(2).trim();
        } else if (args.size() == 1) {
            signColumn = args.get(0).trim();
        }
        if (signColumn == null || signColumn.isEmpty()) {
            log.error("Error: Could not read the sign column from engine clause '{}'", engine);
            return null;
        }
        return signColumn;
    }

    /**
     * Whether a character opens a quoted string or identifier.
     *
     * @param c The character to test.
     * @return true for a single quote, double quote or backtick.
     */
    private static boolean isQuote(char c) {
        return c == '\'' || c == '"' || c == '`';
    }

    /**
     * Whether a character can be part of an SQL identifier.
     *
     * @param c The character to test.
     * @return true for a letter, digit or underscore.
     */
    private static boolean isIdentifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    /**
     * Skips a quoted string or identifier, honoring doubled quotes and backslash
     * escapes, and returns the index after its closing quote.
     *
     * @param text  The text to scan.
     * @param start The index of the opening quote.
     * @return The index after the closing quote, or the text length when
     *         unterminated.
     */
    private static int skipQuoted(String text, int start) {
        char quote = text.charAt(start);
        int i = start + 1;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\\' && quote != '`') {
                i += 2;
                continue;
            }
            if (c == quote) {
                if (i + 1 < text.length() && text.charAt(i + 1) == quote) {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return text.length();
    }

    /**
     * Extracts the version column name for the ReplacingMergeTree engine from the
     * CREATE DML statement.
     *
     * @param createDML The CREATE DML statement of the table.
     * @return The version column name.
     */
    public String getVersionColumnForReplacingMergeTree(String createDML) {
        String versionColumn = "ver";

        if (createDML.contains(TABLE_ENGINE.REPLICATED_REPLACING_MERGE_TREE.getEngine())) {
            String parameters = StringUtils.substringBetween(createDML, REPLICATED_REPLACING_MERGE_TREE_VER_PREFIX, ")");
            if (parameters != null) {
                String[] parameterArray = parameters.split(",");
                if (parameterArray.length == 3) {
                    versionColumn = parameterArray[2].trim();
                } else if (parameterArray.length == 4) {
                    versionColumn = parameterArray[2].trim() + "," + parameterArray[3].trim();
                }
            }
        } else if (createDML.contains(TABLE_ENGINE.REPLACING_MERGE_TREE.getEngine())) {
            if (createDML != null && createDML.indexOf("(") != -1 && createDML.indexOf(")") != -1) {
                String subString = StringUtils.substringBetween(createDML, REPLACING_MERGE_TREE_VER_PREFIX, ")");
                if (subString != null) {
                    versionColumn = subString.trim();
                }
            }
        } else {
            log.error("Error: Trying to retrieve ver from table that is not ReplacingMergeTree");
        }

        return versionColumn;
    }

    /**
     * Returns the columns that make up the table's sorting key, in key order.
     *
     * <p>Used to decide whether an UPDATE moves a row to a different sorting
     * key. When it does, the row's previous position must be tombstoned or the
     * stale row survives forever alongside the updated one.</p>
     *
     * @param conn ClickHouse Connection.
     * @param database The database name where the table is located.
     * @param tableName The name of the table.
     * @return The sorting-key columns in key order; empty when the table has an
     *         empty sorting key ({@code ORDER BY tuple()}), is not found, or
     *         cannot be queried.
     */
    public List<String> getSortingKeyColumns(final Connection conn, final String database,
                                             final String tableName) {
        List<String> sortingKeyColumns = new ArrayList<>();
        if (conn == null) {
            log.error("Error with DB connection, cannot read sorting key for {}.{}", database, tableName);
            return sortingKeyColumns;
        }
        // sorting_key is the rendered ORDER BY expression, which may contain
        // functions. Reading the column list from system.columns via
        // is_in_sorting_key avoids having to parse it.
        String query = String.format(
                "SELECT name FROM system.columns WHERE database = '%s' AND table = '%s' "
                        + "AND is_in_sorting_key = 1 ORDER BY position", database, tableName);
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(query)) {
            while (rs.next()) {
                sortingKeyColumns.add(rs.getString("name"));
            }
        } catch (Exception e) {
            // Never fail the write path on this. An empty result makes the
            // caller skip the tombstone, i.e. fall back to the previous
            // behaviour rather than emitting a possibly wrong tombstone.
            log.error("Error retrieving sorting key columns for {}.{}", database, tableName, e);
        }
        return sortingKeyColumns;
    }

    /**
     * Retrieves the table engine using system tables in ClickHouse.
     * This function queries the `system.tables` system table to determine the engine.
     *
     * @param conn ClickHouse Connection.
     * @param database The database name where the table is located.
     * @param tableName The name of the table.
     * @return A pair containing the engine type and associated column information.
     */
    public MutablePair<TABLE_ENGINE, String> getTableEngineUsingSystemTables(final Connection conn, final String database,
                                                                             final String tableName) throws SQLException {
        MutablePair<TABLE_ENGINE, String> result = new MutablePair<>();

        try {
            if (conn == null) {
                log.error("Error with DB connection");
                return result;
            }
            try (Statement stmt = conn.createStatement()) {
                String showSchemaQuery = String.format("select engine_full from system.tables where name='%s' and database='%s'",
                        tableName, database);
                ResultSet rs = stmt.executeQuery(showSchemaQuery);
                if (rs != null && rs.next()) {
                    String response = rs.getString(1);
                    result = getEngineFromResponse(response);
                } else {
                    log.debug("Error: Table not found in system tables: " + tableName + " Database: " + database);
                }
                rs.close();
                stmt.close();
            }
        } catch (Exception e) {
            log.debug("getTableEngineUsingSystemTables exception", e);
            throw e;
        }

        return result;
    }

    /**
     * Extracts the engine type from the response of the `SHOW CREATE TABLE` query
     * or from `system.tables.engine_full`. The engine name is matched as an exact
     * identifier, so a versioned or unrelated engine whose name merely contains
     * another engine's name is never treated as that engine.
     *
     * @param response The response string containing the table schema or engine clause.
     * @return A pair containing the engine type and associated column information.
     */
    public MutablePair<TABLE_ENGINE, String> getEngineFromResponse(String response) {
        MutablePair<TABLE_ENGINE, String> result = new MutablePair<>();
        EngineClause engine = parseEngineClause(response);

        if (isCollapsingMergeTreeEngine(engine.name())) {
            result.left = TABLE_ENGINE.COLLAPSING_MERGE_TREE;
            result.right = parseCollapsingSignColumn(engine);
        } else if (TABLE_ENGINE.REPLICATED_REPLACING_MERGE_TREE.getEngine().equalsIgnoreCase(engine.name())) {
            result.left = TABLE_ENGINE.REPLICATED_REPLACING_MERGE_TREE;
            result.right = getVersionColumnForReplacingMergeTree(response);
        } else if (TABLE_ENGINE.REPLACING_MERGE_TREE.getEngine().equalsIgnoreCase(engine.name())) {
            result.left = TABLE_ENGINE.REPLACING_MERGE_TREE;
            result.right = getVersionColumnForReplacingMergeTree(response);
        } else if (isMergeTreeEngine(engine.name())) {
            result.left = TABLE_ENGINE.MERGE_TREE;
        } else {
            result.left = TABLE_ENGINE.DEFAULT;
        }

        return result;
    }

    /**
     * Whether the engine name belongs to the merge tree family, i.e. ends with
     * the {@code MergeTree} suffix. The collapsing engines are matched exactly
     * before this check, so a {@code VersionedCollapsingMergeTree} resolves to
     * {@link TABLE_ENGINE#MERGE_TREE} with no sign column rather than being
     * treated as a {@code CollapsingMergeTree}.
     *
     * @param engineName The engine name, may be null.
     * @return true for MergeTree and the other merge tree family engines.
     */
    private static boolean isMergeTreeEngine(String engineName) {
        String mergeTree = TABLE_ENGINE.MERGE_TREE.getEngine();
        return engineName != null
                && engineName.length() >= mergeTree.length()
                && engineName.regionMatches(true, engineName.length() - mergeTree.length(),
                        mergeTree, 0, mergeTree.length());
    }

    /**
     * Checks if the ReplacingMergeTree engine with the version column and "is_deleted"
     * column is supported based on the current ClickHouse version.
     *
     * @param currentClickHouseVersion The current version of ClickHouse.
     * @return true if the ReplacingMergeTree engine is supported, false otherwise.
     * @throws SQLException if there is an issue with the database connection.
     */
    public boolean checkIfNewReplacingMergeTree(String currentClickHouseVersion) throws SQLException {
        boolean result = true;

        DefaultArtifactVersion supportedVersion = new DefaultArtifactVersion(REPLACING_MERGE_TREE_VERSION_WITH_IS_DELETED);
        DefaultArtifactVersion currentVersion = new DefaultArtifactVersion(currentClickHouseVersion);

        if (currentVersion.compareTo(supportedVersion) < 0) {
            result = false;
        }

        return result;
    }

    /**
     * Retrieves the ClickHouse version by executing a query to the `VERSION()` function.
     *
     * @param connection The database connection.
     * @return The version of the ClickHouse database.
     * @throws SQLException if there is an issue with the database connection.
     */
    public String getClickHouseVersion(Connection connection) throws SQLException {
        return this.executeSystemQuery(connection, "SELECT VERSION()");
    }

    /**
     * Retrieves the column names and their nullable status for a given table.
     * This function queries the `system.columns` table to get the column names and
     * whether they are nullable.
     *
     * @param tableName The name of the table.
     * @param conn The database connection.
     * @param database The database name.
     * @return A map containing the column names as keys and their nullable status as values.
     * @throws SQLException if there is an issue with the database connection.
     */
    public Map<String, Boolean> getColumnsIsNullableForTable(String tableName, Connection conn, String database) throws SQLException {
        Map<String, Boolean> columnsIsNullable = new HashMap<>();

        // Execute the query to get column name and nullable status.
        String query = String.format("SELECT name AS column_name, type LIKE 'Nullable(%%' AS is_nullable " +
                "FROM system.columns WHERE (table = '%s') AND (database = '%s')", tableName, database);

        try (Statement stmt = conn.createStatement()) {
            ResultSet rs = stmt.executeQuery(query);
            while (rs.next()) {
                String columnName = rs.getString("column_name");
                boolean isNullable = rs.getBoolean("is_nullable");
                columnsIsNullable.put(columnName, isNullable);
            }
        }

        return columnsIsNullable;
    }

    /**
     * Retrieves the column names and their data types for a given table.
     * This function queries the database metadata to get the column data types.
     *
     * @param tableName The name of the table.
     * @param conn The database connection.
     * @param database The database name.
     * @param config The configuration for the ClickHouse sink connector.
     * @return A map containing the column names as keys and their data types as values. Empty only when the
     *         table does not exist.
     * @throws ColumnMetadataUnavailableException when the column list cannot be read after MAX_RETRIES
     *         attempts. A failed read is never returned as an empty map, including a listing with no rows
     *         for a table that system.tables lists.
     */
    public Map<String, String> getColumnsDataTypesForTable(String tableName, Connection conn, String database) {
        // One listing supplies the columns and their default_kind, so ALIAS and
        // MATERIALIZED columns are dropped here without a second query (spec 08.06 section 3.2).
        // A read that cannot complete is raised, never returned as an empty map (spec 08.06 section 3.1).
        int retryCount = 0;
        Connection current = conn;
        Exception lastFailure = null;
        while (retryCount < MAX_RETRIES) {
            try {
                String query = String.format(
                        "SELECT name, type, default_kind FROM system.columns WHERE database = '%s' AND table = '%s' ORDER BY position",
                        database, tableName);
                LinkedHashMap<String, String> result = new LinkedHashMap<>();
                try (Statement statement = current.createStatement();
                     ResultSet columns = statement.executeQuery(query)) {
                    while (columns.next()) {
                        String columnName = columns.getString("name");
                        String typeName = columns.getString("type");
                        String defaultKind = columns.getString("default_kind");

                        if ("ALIAS".equals(defaultKind) || "MATERIALIZED".equals(defaultKind)) {
                            continue;
                        }
                        result.put(columnName, typeName);
                    }
                }
                if (result.isEmpty() && tableExists(current, database, tableName)) {
                    // An existing table always has at least one column, so a successful listing with no rows
                    // means the rows were hidden or lost (for example by a row policy on system.columns).
                    // Retry it like a failed read; an empty map here would make the writer build with no columns.
                    throw new SQLException(String.format(
                            "system.columns returned no rows for %s.%s, although system.tables lists it",
                            database, tableName));
                }
                return result;
            } catch (Exception e) {
                lastFailure = e;
                log.error("Exception retrieving Column Metadata, retrying ({}/{}), use error.max.retries to configure",
                        retryCount, MAX_RETRIES, e);
                try {
                    current = reconnectIfPooled(current, database);
                } catch (SQLException e1) {
                    log.error("Error initiating new connection, retrying ({}/{})", retryCount, MAX_RETRIES, e1);
                }
                retryCount++;
            }
        }
        throw new ColumnMetadataUnavailableException(String.format(
                "Could not read the column list of %s.%s after %d attempts", database, tableName, MAX_RETRIES),
                lastFailure);
    }

    /**
     * Whether the target table is positively absent, as a tri-state answer.
     *
     * <p>{@link #getColumnsDataTypesForTable} answers an absent table with an
     * empty map, and so it also answers a read whose rows were hidden. The
     * write path needs to tell those apart to decide between retrying and
     * failing, and an empty map alone cannot do it (spec 08.07 section 3.2).
     * This probe asks the catalog directly.</p>
     *
     * @return {@link Boolean#TRUE} when the catalog answered that the table does
     *         not exist, {@link Boolean#FALSE} when it answered that it does, and
     *         {@code null} when the probe could not answer -- no connection or a
     *         failed query. A caller must treat {@code null} as unresolved and
     *         retry, never as absence: reporting an unreachable server as a
     *         dropped table would name the wrong cause and the wrong remedy.
     */
    public Boolean isTableAbsent(Connection conn, String databaseName, String tableName) {
        if (conn == null) {
            log.error("Cannot determine whether {}.{} exists: no database connection",
                    databaseName, tableName);
            return null;
        }
        try {
            return !tableExists(conn, databaseName, tableName);
        } catch (Exception e) {
            log.error(String.format("Could not determine whether %s.%s exists", databaseName, tableName), e);
            return null;
        }
    }

    /**
     * Returns true when system.tables lists the table. Called only after system.columns returned no rows, to tell
     * a table that does not exist (an empty column map is correct) from a column list that could not be read.
     */
    private boolean tableExists(Connection conn, String database, String tableName) throws SQLException {
        String query = String.format(
                "SELECT count() FROM system.tables WHERE database = '%s' AND name = '%s'", database, tableName);
        try (Statement statement = conn.createStatement();
             ResultSet tables = statement.executeQuery(query)) {
            return tables.next() && tables.getLong(1) > 0;
        }
    }

    /**
     * Retrieves the ClickHouse server's timezone ({@code SELECT timezone()}).
     *
     * <p>Fails loudly (spec 07.03 §3.1.2, B2): there is no UTC fallback. A missing connection, a failed
     * query, an empty result, or a zone this JVM cannot resolve throws
     * {@link ServerTimeZoneUnavailableException}, so the caller's batch or start fails instead of writing
     * DateTime values in a zone nobody configured.</p>
     *
     * @param conn The database connection.
     * @return The server's timezone.
     * @throws ServerTimeZoneUnavailableException when the server zone cannot be read or resolved.
     */
    public ZoneId getServerTimeZone(Connection conn) {
        if (conn == null) {
            throw new ServerTimeZoneUnavailableException(
                    "No ClickHouse connection to read the server timezone (SELECT timezone())");
        }
        String serverTimeZone;
        try (PreparedStatement ps = conn.prepareStatement("SELECT timezone()");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new ServerTimeZoneUnavailableException("SELECT timezone() returned no row");
            }
            serverTimeZone = rs.getString(1);
        } catch (SQLException e) {
            throw new ServerTimeZoneUnavailableException("SELECT timezone() failed: " + e.getMessage(), e);
        }
        if (serverTimeZone == null || serverTimeZone.trim().isEmpty()) {
            throw new ServerTimeZoneUnavailableException("SELECT timezone() returned an empty zone");
        }
        try {
            return ZoneId.of(serverTimeZone);
        } catch (DateTimeException e) {
            throw new ServerTimeZoneUnavailableException("ClickHouse reports server timezone '" + serverTimeZone
                    + "', which this JVM cannot resolve to a zone (abbreviations such as EST are not zone ids here)",
                    e);
        }
    }

    /**
     * Returns the declared type of a single column, or null when the column
     * does not exist in ClickHouse or cannot be read.
     *
     * <p>Needed to rewrite a column definition: {@code MODIFY COLUMN} must
     * restate the type, and restating it from anywhere other than
     * {@code system.columns} risks changing it by accident.</p>
     *
     * <p>Diagnostic lookups only: an unreadable catalog and an absent column
     * share one answer here. The write path uses
     * {@link #getColumnTypeOrThrow}, which tells them apart.</p>
     *
     * @param tableName    the ClickHouse table name.
     * @param databaseName the ClickHouse database name.
     * @param columnName   the column to look up; matched case-insensitively.
     * @param conn         the connection to read metadata with.
     * @return the column's declared type, or null.
     */
    public String getColumnType(String tableName, String databaseName,
                                String columnName, Connection conn) {
        if (tableName == null || databaseName == null || columnName == null
                || conn == null) {
            return null;
        }
        try {
            return getColumnTypeOrThrow(tableName, databaseName, columnName, conn);
        } catch (Exception e) {
            log.warn("Could not read the declared type of {}.{}.{}",
                    databaseName, tableName, columnName, e);
            return null;
        }
    }

    /**
     * Returns the declared type of a single column, and distinguishes the two
     * outcomes {@link #getColumnType} conflates.
     *
     * <p>A caller that must decide between retrying and failing needs to know
     * whether the catalog ANSWERED that the column is not there or never
     * answered at all. Returning null for both made a transient metadata
     * outage look exactly like an absent column, i.e. like a permanent,
     * operator-owned defect (spec 08.04 section 3.3).</p>
     *
     * @param tableName    the ClickHouse table name.
     * @param databaseName the ClickHouse database name.
     * @param columnName   the column to look up; matched case-insensitively.
     * @param conn         the connection to read metadata with.
     * @return the column's declared type when {@code system.columns} has a row
     *         for it; null ONLY when the query succeeded and returned no row,
     *         i.e. the column is positively absent.
     * @throws SQLException when an argument is missing, no connection is
     *         available, or the metadata query fails. A failed read is never
     *         reported as an absent column.
     */
    public String getColumnTypeOrThrow(String tableName, String databaseName,
                                       String columnName, Connection conn) throws SQLException {
        requireColumnProbeArguments(tableName, databaseName, columnName, conn,
                "type");
        // The identifiers are replicated names, and a single quote inside one
        // would otherwise close the literal and make the query malformed --
        // which reads back as a probe that could not answer (the retriable
        // branch) rather than as the column it was asked about.
        String query = String.format(
                "SELECT type FROM system.columns WHERE database = '%s' "
                        + "AND table = '%s' AND lower(name) = lower('%s')",
                DDLSchemaChangeWaiter.escapeSqlLiteral(databaseName),
                DDLSchemaChangeWaiter.escapeSqlLiteral(tableName),
                DDLSchemaChangeWaiter.escapeSqlLiteral(columnName));
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(query)) {
            if (rs == null) {
                throw new SQLException(String.format(
                        "Reading the declared type of %s.%s.%s returned no result set",
                        databaseName, tableName, columnName));
            }
            if (rs.next()) {
                return rs.getString(1);
            }
        }
        return null;
    }

    /**
     * Rejects the inputs a single-column catalog probe cannot work with.
     *
     * @param tableName    the ClickHouse table name.
     * @param databaseName the ClickHouse database name.
     * @param columnName   the column to look up.
     * @param conn         the connection to read metadata with.
     * @param what         the value being read, for the error message.
     * @throws SQLException naming the missing input.
     */
    private static void requireColumnProbeArguments(String tableName, String databaseName,
                                                    String columnName, Connection conn,
                                                    String what) throws SQLException {
        if (tableName == null || databaseName == null || columnName == null) {
            throw new SQLException(String.format(
                    "Cannot read the %s of a column without a table, database and column name "
                            + "(table %s, database %s, column %s)",
                    what, tableName, databaseName, columnName));
        }
        if (conn == null) {
            throw new SQLException(String.format(
                    "Cannot read the %s of %s.%s.%s: no database connection",
                    what, databaseName, tableName, columnName));
        }
    }

    /**
     * Returns the {@code default_expression} of a single column, or null when
     * the column has none or it cannot be read.
     *
     * <p>Read for the same reason as {@link #getColumnType}: converting a
     * MATERIALIZED column to DEFAULT has to restate the expression, and the
     * only faithful source for it is {@code system.columns}. Reconstructing
     * it from the source DDL would translate it a second time and could
     * produce a different expression than the one already in place.</p>
     *
     * <p>The names are bound as parameters rather than interpolated. They are
     * replicated identifiers, so a single quote in one would otherwise make
     * the query malformed -- and the failure would be invisible, because it
     * is caught below and reported as "no expression", which the caller reads
     * as "abandon the conversion".</p>
     *
     * <p>Diagnostic lookups only: an unreadable catalog, an absent column and
     * a blank expression share one answer here. The write path uses
     * {@link #getColumnDefaultExpressionOrThrow}, which tells them apart.</p>
     *
     * @param tableName    the ClickHouse table name.
     * @param databaseName the ClickHouse database name.
     * @param columnName   the column to look up; matched case-insensitively.
     * @param conn         the connection to read metadata with.
     * @return the column's default expression, or null when absent/unreadable.
     */
    public String getColumnDefaultExpression(String tableName,
                                             String databaseName,
                                             String columnName,
                                             Connection conn) {
        if (tableName == null || databaseName == null || columnName == null
                || conn == null) {
            return null;
        }
        try {
            return getColumnDefaultExpressionOrThrow(tableName, databaseName,
                    columnName, conn);
        } catch (Exception e) {
            log.warn("Could not read the default expression of {}.{}.{}",
                    databaseName, tableName, columnName, e);
            return null;
        }
    }

    /**
     * Returns the {@code default_expression} of a single column, and
     * distinguishes an absent/blank expression from an unreadable catalog.
     *
     * <p>The identifiers are bound as parameters rather than interpolated,
     * exactly as {@link #getColumnDefaultExpression} documents: they are
     * replicated names, and one containing a single quote would otherwise
     * make the query malformed.</p>
     *
     * @param tableName    the ClickHouse table name.
     * @param databaseName the ClickHouse database name.
     * @param columnName   the column to look up; matched case-insensitively.
     * @param conn         the connection to read metadata with.
     * @return the column's default expression when {@code system.columns} has
     *         a non-blank one; null when the query succeeded and the column
     *         has no row or no expression, i.e. positively nothing to restate.
     * @throws SQLException when an argument is missing, no connection is
     *         available, or the metadata query fails.
     */
    public String getColumnDefaultExpressionOrThrow(String tableName,
                                                   String databaseName,
                                                   String columnName,
                                                   Connection conn) throws SQLException {
        requireColumnProbeArguments(tableName, databaseName, columnName, conn,
                "default expression");
        String query = "SELECT default_expression FROM system.columns WHERE "
                + "database = ? AND table = ? AND lower(name) = lower(?)";
        try (PreparedStatement ps = conn.prepareStatement(query)) {
            ps.setString(1, databaseName);
            ps.setString(2, tableName);
            ps.setString(3, columnName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs == null) {
                    throw new SQLException(String.format(
                            "Reading the default expression of %s.%s.%s returned no result set",
                            databaseName, tableName, columnName));
                }
                if (rs.next()) {
                    String expression = rs.getString(1);
                    if (expression != null && !expression.trim().isEmpty()) {
                        return expression;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Converts a MATERIALIZED column into a DEFAULT column so the connector
     * can write the source's value into it, and returns whether the column is
     * now writable.
     *
     * <p>This is the enforcement half of the replication contract. The source
     * database is the authority on what the data is, and this connector is
     * what makes ClickHouse agree with it. A column defined MATERIALIZED on
     * the ClickHouse side breaks that: ClickHouse computes and stores its own
     * value, the source's value for the same column is never written, and the
     * two sides disagree silently -- no error, no failed batch, identical row
     * counts. Reporting that is not enough. The ClickHouse definition is the
     * thing that is wrong, so the connector corrects it.</p>
     *
     * <p><b>The conversion is to DEFAULT, not to an ordinary column.</b>
     * The two differ in what happens when the connector does NOT send the
     * column, which is the common case for a table whose source declares it
     * generated: DEFAULT re-derives the value from the same expression,
     * exactly as MATERIALIZED did, whereas a bare column would store a type
     * zero. DEFAULT additionally accepts an explicit value, so the binlog
     * value lands as sent. That is the whole property being bought here --
     * the source becomes authoritative without the replica losing its
     * ability to derive the column on its own.</p>
     *
     * <p>Restating the column without any default clause does NOT achieve
     * this, and is not merely a weaker form of it. ClickHouse reads an
     * omitted default clause as "leave the existing default alone", so
     * {@code MODIFY COLUMN <col> <type>} against a MATERIALIZED column is
     * accepted, returns no error, and leaves {@code default_kind} exactly as
     * it was. Verified on 24.8.14, 25.8.12 and 26.1.6:</p>
     *
     * <pre>
     *   ALTER TABLE t MODIFY COLUMN c Nullable(Int64)
     *       -&gt; default_kind: MATERIALIZED   (unchanged, no error)
     *   ALTER TABLE t MODIFY COLUMN c Nullable(Int64) DEFAULT ifNull(base,0)*2
     *       -&gt; default_kind: DEFAULT
     * </pre>
     *
     * <p>The expression is read back from {@code system.columns} and restated
     * verbatim rather than reconstructed, so the replica keeps deriving
     * precisely what it derived before. CODEC, COMMENT and column TTL are
     * carried across by ClickHouse itself and do not need restating --
     * verified on the same builds by comparing {@code create_table_query}
     * either side of the conversion.</p>
     *
     * <p>When the expression cannot be read the conversion is abandoned
     * rather than attempted without it. Emitting {@code MODIFY COLUMN <col>
     * <type>} in that situation is the silent no-op above, and any statement
     * that did take effect would strip the replica's ability to derive the
     * column at all -- a worse state than the divergence being corrected.</p>
     *
     * <p>It is a metadata-only change: existing parts are not rewritten, so
     * it is cheap and does not block.</p>
     *
     * <p><b>It fixes the write path forward, not history.</b> Rows written
     * while the column was MATERIALIZED still hold ClickHouse's computed
     * values; reconciling those is a backfill, and the caller is told so.</p>
     *
     * <p>Diagnostic callers only: every failure is reported as false here.
     * The write path uses {@link #makeColumnWritableOrThrow}, which separates a
     * deterministic refusal from a failure that a retry may clear.</p>
     *
     * @param tableName    the ClickHouse table name.
     * @param databaseName the ClickHouse database name.
     * @param columnName   the column being converted to DEFAULT.
     * @param columnType   the column's declared type, restated verbatim.
     * @param conn         the connection to issue the DDL on.
     * @return true when the column was successfully made writable.
     */
    public boolean makeColumnWritable(String tableName, String databaseName,
                                      String columnName, String columnType,
                                      Connection conn) {
        try {
            return makeColumnWritableOrThrow(tableName, databaseName, columnName,
                    columnType, conn);
        } catch (Exception e) {
            log.warn("Could not make {}.{}.{} writable; the source value for "
                            + "this column cannot be stored until the "
                            + "ClickHouse definition is corrected.",
                    databaseName, tableName, columnName, e);
            return false;
        }
    }

    /**
     * Converts a MATERIALIZED column into a DEFAULT column, telling a
     * deterministic refusal apart from a failure that can clear by retrying.
     *
     * <p>{@link #makeColumnWritable} answers every failure with false, which
     * is enough for a report and not enough for a decision: a reader cannot
     * tell "ClickHouse refuses this conversion, a human must act" from "the
     * catalog or the ALTER did not answer, try again". Treating the second as
     * the first stops replication on a condition that would have cleared;
     * treating the first as the second retries forever a definition only an
     * operator can change (spec 08.04 section 3.3).</p>
     *
     * @param tableName    the ClickHouse table name.
     * @param databaseName the ClickHouse database name.
     * @param columnName   the column being converted to DEFAULT.
     * @param columnType   the column's declared type, restated verbatim.
     * @param conn         the connection to issue the DDL on.
     * @return true when the column was made writable.
     * @throws SQLException when the outcome is not yet known: the expression
     *         or the post-ALTER kind could not be read, or the ALTER failed
     *         with a non-fatal error. The batch must be retried against fresh
     *         metadata, not failed as a missing column.
     */
    public boolean makeColumnWritableOrThrow(String tableName, String databaseName,
                                             String columnName, String columnType,
                                             Connection conn) throws SQLException {
        if (tableName == null || databaseName == null || columnName == null
                || columnType == null || columnType.isEmpty() || conn == null) {
            return false;
        }

        // The existing expression, restated verbatim. Without it the DDL
        // below degenerates into the silent no-op described above, so the
        // conversion is abandoned rather than issued blind. A read that THROWS
        // is not that case: the expression may well exist, so the outcome is
        // unknown and the exception propagates.
        String defaultExpression = getColumnDefaultExpressionOrThrow(
                tableName, databaseName, columnName, conn);
        if (defaultExpression == null) {
            log.warn("Could not read the expression behind {}.{}.{}, so it "
                            + "cannot be converted to DEFAULT. Restating the "
                            + "column without one would not remove "
                            + "MATERIALIZED anyway -- ClickHouse treats an "
                            + "omitted default clause as 'leave it alone'. "
                            + "Redefine the column by hand as "
                            + "DEFAULT <expression> so the replicated value "
                            + "is stored.",
                    databaseName, tableName, columnName);
            return false;
        }

        // Backticks, not plain identifiers: replicated table and column names
        // routinely contain characters ClickHouse would otherwise parse.
        String ddl = String.format(
                "ALTER TABLE `%s`.`%s` MODIFY COLUMN `%s` %s DEFAULT %s",
                databaseName, tableName, columnName, columnType,
                defaultExpression);
        try {
            log.info("Enforcing source conformance on {}.{}: {}",
                    databaseName, tableName, ddl);
            // Strict: a retry-exhausted ALTER must reach the catch below. The
            // lenient form returns normally after the retry budget, which is
            // indistinguishable from a statement that ran and changed nothing.
            executeSystemQueryOrThrow(conn, ddl);
        } catch (Exception e) {
            log.warn("Could not make {}.{}.{} writable; the source value for "
                            + "this column cannot be stored until the "
                            + "ClickHouse definition is corrected.",
                    databaseName, tableName, columnName, e);
            if (ClickHouseErrorClassifier.classify(e)
                    != ClickHouseErrorClassifier.ErrorCategory.FATAL) {
                // A timeout, a busy server, a lost connection: the same ALTER
                // may succeed on the next attempt, so the caller must retry
                // rather than report an unfixable column.
                throw new SQLException(String.format(
                        "ALTER TABLE `%s`.`%s` MODIFY COLUMN `%s` %s DEFAULT ... failed with a "
                                + "non-fatal error, so whether the column is now writable is "
                                + "unknown; the batch is retried against fresh metadata.",
                        databaseName, tableName, columnName, columnType), e);
            }
            return false;
        }

        // Confirm the enforcement actually took effect rather than trusting
        // the absence of an exception. executeSystemQueryOrThrow reports a
        // retry-exhausted statement to its caller, so a rejected ALTER
        // (missing privilege, unsupported change) reaches the catch above;
        // this re-read is what tells an ALTER that was ACCEPTED but changed
        // nothing from one that took effect. Reporting success there would be
        // the worst possible outcome: the caller would believe the replica
        // had been corrected and stop warning, while the source value
        // continued to be silently discarded.
        //
        // Asserted positively: the column must now read back as DEFAULT.
        // A negative check ("no longer MATERIALIZED") would also accept an
        // ordinary column with no default at all, which is the outcome this
        // change exists to avoid -- the replica would stop deriving the
        // column and store a type zero whenever the connector omits it.
        String kindAfter = getColumnDefaultKindOrThrow(tableName, databaseName,
                columnName, conn);
        if (!"DEFAULT".equalsIgnoreCase(kindAfter)) {
            log.warn("Conversion did not take effect on {}.{}.{}: its "
                            + "default_kind is '{}' after the ALTER, not "
                            + "DEFAULT. The source value for this column is "
                            + "still not being stored -- redefine the column "
                            + "by hand as DEFAULT <expression>, or grant the "
                            + "connector ALTER TABLE on this table.",
                    databaseName, tableName, columnName,
                    kindAfter == null ? "unreadable" : kindAfter);
            return false;
        }
        return true;
    }

    /**
     * Returns the {@code default_kind} of a single column, or null when the
     * column does not exist in ClickHouse.
     *
     * <p>The connector replicates a source database into ClickHouse, so the
     * source is the authority on what the data is. That makes ALIAS and
     * MATERIALIZED two very different situations, even though
     * {@link #getColumnsDataTypesForTable} excludes both from the writable
     * column map:</p>
     *
     * <ul>
     *   <li><b>ALIAS</b> is not stored at all. There is nothing to diverge,
     *       so a source column that is ALIAS here is simply ignored.</li>
     *   <li><b>MATERIALIZED</b> IS stored, and ClickHouse computes it. If the
     *       source also supplies that column, the stored value is whatever
     *       ClickHouse derived rather than what the source sent -- the
     *       replica silently disagrees with its source, with no error and
     *       matching row counts.</li>
     * </ul>
     *
     * <p>Distinguishing the two is what lets the caller stay silent about the
     * former and report the latter.</p>
     *
     * <p>Diagnostic lookups only: an absent column and an unreadable catalog
     * share one answer here. The write path uses
     * {@link #getColumnDefaultKindOrThrow}, which tells them apart.</p>
     *
     * @param tableName    the ClickHouse table name.
     * @param databaseName the ClickHouse database name.
     * @param columnName   the column to look up; matched case-insensitively.
     * @param conn         the connection to read metadata with.
     * @return the column's {@code default_kind} (possibly an empty string for
     *         an ordinary column), or null when it cannot be determined.
     */
    public String getColumnDefaultKind(String tableName, String databaseName,
                                       String columnName, Connection conn) {
        if (tableName == null || databaseName == null || columnName == null
                || conn == null) {
            return null;
        }
        try {
            return getColumnDefaultKindOrThrow(tableName, databaseName, columnName, conn);
        } catch (Exception e) {
            log.warn("Could not read default_kind for {}.{}.{}", databaseName,
                    tableName, columnName, e);
            return null;
        }
    }

    /**
     * Returns the {@code default_kind} of a single column, and distinguishes
     * the two outcomes {@link #getColumnDefaultKind} conflates.
     *
     * <p>The distinction decides the batch's fate. A null kind from a read
     * that FAILED says nothing about the column, so the batch must be retried
     * against fresh metadata; a null kind from a read that SUCCEEDED with no
     * row means the column is positively absent, so the replica is incomplete
     * and the failure is real (spec 08.04 section 3.1 and section 3.3).</p>
     *
     * @param tableName    the ClickHouse table name.
     * @param databaseName the ClickHouse database name.
     * @param columnName   the column to look up; matched case-insensitively.
     * @param conn         the connection to read metadata with.
     * @return the column's {@code default_kind} (possibly an empty string for
     *         an ordinary column), or null ONLY when the query succeeded and
     *         returned no row, i.e. the column is positively absent.
     * @throws SQLException when an argument is missing, no connection is
     *         available, or the metadata query fails.
     */
    public String getColumnDefaultKindOrThrow(String tableName, String databaseName,
                                              String columnName, Connection conn) throws SQLException {
        requireColumnProbeArguments(tableName, databaseName, columnName, conn,
                "default_kind");
        // Escaped for the same reason as getColumnTypeOrThrow: a single quote
        // in a replicated name would break the literal and turn a question
        // about one column into a query that could not answer at all.
        String query = String.format(
                "SELECT default_kind FROM system.columns WHERE database = '%s' "
                        + "AND table = '%s' AND lower(name) = lower('%s')",
                DDLSchemaChangeWaiter.escapeSqlLiteral(databaseName),
                DDLSchemaChangeWaiter.escapeSqlLiteral(tableName),
                DDLSchemaChangeWaiter.escapeSqlLiteral(columnName));
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(query)) {
            if (rs == null) {
                throw new SQLException(String.format(
                        "Reading default_kind for %s.%s.%s returned no result set",
                        databaseName, tableName, columnName));
            }
            if (rs.next()) {
                String kind = rs.getString(1);
                return kind == null ? "" : kind;
            }
        }
        return null;
    }

    /**
     * Retrieves the set of column names that are aliases or materialized columns
     * for a given table and database.
     *
     * @param tableName The name of the table.
     * @param databaseName The name of the database.
     * @param conn The database connection.
     * @return A set of column names that are aliases or materialized.
     * @throws ColumnMetadataUnavailableException when the listing cannot be read after MAX_RETRIES attempts.
     *         A failed read is never returned as an empty set.
     */
    public Set<String> getAliasAndMaterializedColumnsForTableAndDatabase(String tableName, String databaseName,
                                                                         Connection conn) throws SQLException {
        // Add retry logic.
        int retryCount = 0;
        Connection current = conn;
        Exception lastFailure = null;
        while (retryCount < MAX_RETRIES) {
            try {
                String query = "SELECT name FROM system.columns WHERE (table = '%s') AND (database = '%s') and " +
                        "(default_kind='ALIAS' or default_kind='MATERIALIZED')";
                String formattedQuery = String.format(query, tableName, databaseName);

                Set<String> aliasColumns = new HashSet<>();
                try (Statement statement = current.createStatement();
                     ResultSet rs = statement.executeQuery(formattedQuery)) {
                    while (rs.next()) {
                        aliasColumns.add(rs.getString(1));
                    }
                }
                return aliasColumns;
            } catch (Exception e) {
                lastFailure = e;
                log.error("Error getting alias columns, retrying ({}/{})", retryCount, MAX_RETRIES, e);
                try {
                    current = reconnectIfPooled(current, databaseName);
                } catch (SQLException e1) {
                    log.error("Error initiating new connection, retrying ({}/{})", retryCount, MAX_RETRIES, e1);
                }
                retryCount++;
            }
        }
        throw new ColumnMetadataUnavailableException(String.format(
                "Could not read the alias and materialized columns of %s.%s after %d attempts",
                databaseName, tableName, MAX_RETRIES), lastFailure);
    }

    /**
     * Executes a SQL query and returns the ResultSet.
     *
     * @param sql The SQL query to be executed.
     * @param conn The database connection.
     * @return The result set obtained from executing the query.
     * @throws SQLException if an error occurs while executing the query.
     */
    public ResultSet executeQueryWithResultSet(String sql, Connection conn) throws SQLException {
        // Add retry logic.
        int retryCount = 0;
        ResultSet rs = null;
        while (retryCount < MAX_RETRIES) {
            try {
                rs = conn.prepareStatement(sql).executeQuery();
                break;
            } catch(Exception e) {
                log.error("Error executing query, retrying ({}/{})", retryCount,MAX_RETRIES,e);
                conn = reconnectIfPooled(conn, SYSTEM_DB);
                retryCount++;
            }
        }
        return rs;
    }

    /**
     * Checks whether the connection pool is able to hand out a connection for
     * the system database.
     *
     * @return true if pooling is enabled and a pool exists.
     */
    /**
     * The connection to retry with after a failed attempt: with pooling enabled,
     * the pool's connection for {@code database}, reopened if it was closed (on
     * the same server as {@code conn}); with pooling disabled, {@code conn}
     * itself. The single place the retry paths of this class reconnect.
     */
    private Connection reconnectIfPooled(Connection conn, String database) throws SQLException {
        if (config.getBoolean(String.valueOf(ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_DISABLE))) {
            return conn;
        }
        return HikariDbSource.initiateNewConnectionIfClosed(database, HikariDbSource.urlOf(conn));
    }

    private boolean canReconnectFromPool() {
        try {
            if (config.getBoolean(String.valueOf(ClickHouseSinkConnectorConfigVariables.CONNECTION_POOL_DISABLE))) {
                return false;
            }
            return HikariDbSource.getInstance(SYSTEM_DB) != null;
        } catch (Exception e) {
            log.error("Error checking the connection pool state", e);
            return false;
        }
    }

    /**
     * Executes a system query that returns a string result.
     *
     * @param conn The database connection.
     * @param sql The SQL query to execute.
     * @return The result string from the query.
     * @throws SQLException if an error occurs while executing the query.
     */
    /**
     * ClickHouse server error codes that describe a permanent, deterministic
     * condition. Retrying them cannot change the outcome, so they must not
     * consume the retry budget.
     *
     * <p>57 = TABLE_ALREADY_EXISTS, 82 = DATABASE_ALREADY_EXISTS,
     * 44 = ILLEGAL_COLUMN, 47 = UNKNOWN_IDENTIFIER, 60 = UNKNOWN_TABLE,
     * 62 = SYNTAX_ERROR, 81 = UNKNOWN_DATABASE, already-exists variants for
     * dictionaries (487) and columns (44/15).</p>
     */
    private static final Set<Integer> NON_RETRYABLE_ERROR_CODES = Collections.unmodifiableSet(
            // 497 ACCESS_DENIED is deterministic in exactly the same way as
            // the rest: a privilege the connector does not hold will not be
            // granted by sleeping. It matters most for the enforcement path
            // (ALTER TABLE ... MODIFY COLUMN), where retrying a denied ALTER
            // blocks the CDC/DDL thread for the whole retry budget and still
            // fails.
            new HashSet<>(Arrays.asList(15, 44, 47, 57, 60, 62, 81, 82, 487, 497)));

    /**
     * Decides whether a failed statement can plausibly succeed on a retry.
     *
     * <p>Before this classification every SQLException was retried with a
     * linear backoff. A deterministic failure such as
     * {@code Code: 57 TABLE_ALREADY_EXISTS} therefore blocked the calling
     * thread for the entire {@code errors.max.retries} budget. In history
     * mode that thread is the CDC/DDL thread, so the change events arriving
     * during the sleep were dropped -- silent data loss whose only symptom is
     * a burst of "Error executing query: Retrying" lines.</p>
     *
     * @param sqle the exception raised by the driver
     * @return true when a retry may succeed, false for a permanent condition
     */
    static boolean isRetryable(SQLException sqle) {
        if (sqle == null) {
            return false;
        }
        for (Throwable t = sqle; t != null; t = t.getCause()) {
            Integer code = parseClickHouseErrorCode(t.getMessage());
            if (code != null && NON_RETRYABLE_ERROR_CODES.contains(code)) {
                return false;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return true;
    }

    /**
     * Extracts the numeric error code from a ClickHouse error message of the
     * form {@code "Code: 57. DB::Exception: ..."}.
     *
     * @param message the exception message, may be null
     * @return the code, or null when the message carries none
     */
    static Integer parseClickHouseErrorCode(String message) {
        if (message == null) {
            return null;
        }
        java.util.regex.Matcher m = CLICKHOUSE_ERROR_CODE.matcher(message);
        if (!m.find()) {
            return null;
        }
        try {
            return Integer.valueOf(m.group(1));
        } catch (NumberFormatException nfe) {
            return null;
        }
    }

    /**
     * Matches the {@code Code: NN} that ClickHouse puts at the START of an
     * error message.
     *
     * <p>Anchored deliberately. An unanchored search would also match the
     * text inside a failing statement -- a transient read timeout whose
     * message quotes a query containing {@code COMMENT 'Code: 57'} would be
     * misread as permanent and lose its retries, which is the exact failure
     * this classification exists to prevent. Drivers wrap the server message,
     * so a bounded prefix is allowed before the code, but it must not appear
     * arbitrarily deep in user data.</p>
     */
    private static final java.util.regex.Pattern CLICKHOUSE_ERROR_CODE =
            java.util.regex.Pattern.compile("^[^:]{0,64}?\\bCode:\\s*(\\d+)");

    public String executeSystemQuery(Connection conn, String sql) throws SQLException {
        return executeSystemQuery(conn, sql, false);
    }

    /**
     * Executes a statement and reports a retry-exhausted failure to the caller
     * instead of returning normally.
     *
     * <p>For callers whose NEXT STEP depends on whether the statement ran: the
     * MATERIALIZED to DEFAULT conversion and the schema-evolution
     * {@code ADD COLUMN} both have to tell "ClickHouse refused this" from "this
     * never got an answer". {@link #executeSystemQuery} cannot: on a retryable
     * error it spends the retry budget and then RETURNS NORMALLY (spec 08.01
     * FM-08.01-6), which reads exactly like a statement that succeeded and
     * changed nothing -- and the two demand opposite responses, a retry
     * against fresh metadata versus a terminal failure (spec 08.04 section
     * 3.3).</p>
     *
     * @param conn the connection to issue the statement on.
     * @param sql  the statement.
     * @return the first column of the first row when the statement returns a
     *         result set, else null.
     * @throws SQLException when the statement failed: immediately for a
     *         non-retryable error, and after the retry budget for a retryable
     *         one. The last driver failure is the cause.
     */
    public String executeSystemQueryOrThrow(Connection conn, String sql) throws SQLException {
        return executeSystemQuery(conn, sql, true);
    }

    /**
     * Runs one statement with the class's shared retry policy.
     *
     * @param conn              the connection to issue the statement on.
     * @param sql               the statement.
     * @param throwOnExhaustion whether a retry-exhausted failure is thrown
     *                          (strict) or swallowed (the historical
     *                          behaviour of {@link #executeSystemQuery}).
     * @return the first column of the first row, or null.
     * @throws SQLException when the statement failed and the caller asked to
     *         hear about it.
     */
    private String executeSystemQuery(Connection conn, String sql,
                                      boolean throwOnExhaustion) throws SQLException {
        // A budget of zero (or below) means "do not retry", never "never
        // execute": a strict caller whose next step depends on whether the
        // statement ran must still make one attempt, or every CREATE, ALTER
        // and replicated DDL it issues is silently skipped and reported as
        // done. The lenient form keeps its historical contract, where a zero
        // budget leaves the loop before the first attempt.
        int maxAttempts = throwOnExhaustion ? Math.max(1, MAX_RETRIES) : MAX_RETRIES;
        int attempts = 0;
        String result = null;
        ResultSet rs = null;
        SQLException lastFailure = null;
        boolean succeeded = false;
        while (attempts < maxAttempts) {
            attempts++;
            try {
                if (conn == null) {
                    // createConnection() returns null when ClickHouse is
                    // unreachable. Report it as a SQLException so that the
                    // retry below is applied and callers that already handle
                    // SQLException are not hit by a NullPointerException.
                    throw new SQLException(
                            "ClickHouse connection is not available for query: "
                                    + sql);
                }
                PreparedStatement ps = conn.prepareStatement(sql);
                // Use execute() so DDL/DML statements (e.g. CREATE DATABASE, CREATE TABLE,
                // INSERT, SYSTEM ...) that do not produce a ResultSet are supported by
                // strict JDBC drivers (clickhouse-jdbc >= 0.9.x, which rejects executeQuery()
                // for statements that do not return a ResultSet).
                if (ps.execute()) {
                    rs = ps.getResultSet();
                }
                // The statement ran. Clear the failure carried by an earlier
                // attempt: without this, a statement that recovered on a retry
                // is still reported to a strict caller as "failed on all
                // attempts", which is the opposite of what happened.
                succeeded = true;
                lastFailure = null;
                break;
            } catch (SQLException sqle) {
                lastFailure = sqle;
                // A missing connection can only be recovered from the pool. If
                // no pool can supply one, the initial connection never
                // succeeded and retrying would just sleep out the whole retry
                // budget, so fail immediately instead.
                if (conn == null && !canReconnectFromPool()) {
                    log.error("ClickHouse connection is not available and no "
                            + "connection pool can provide one, giving up on "
                            + "query: {}", sql, sqle);
                    if (throwOnExhaustion) {
                        throw sqle;
                    }
                    break;
                }
                if (!isRetryable(sqle)) {
                    // Permanent, deterministic failure. Retrying it would
                    // block this thread for the whole retry budget while the
                    // outcome cannot change; in history mode that thread is
                    // the CDC/DDL thread and the events arriving during the
                    // sleep are lost. Surface it to the caller instead.
                    log.error("Non-retryable error executing query, giving up: {}", sql, sqle);
                    throw sqle;
                }
                try {
                    log.error("Error executing query: Retrying ({}/{})",
                            attempts, maxAttempts, sqle);
                    Thread.sleep(1000L * (attempts - 1));
                    // Get a new connection from pool.
                    conn = reconnectIfPooled(conn, SYSTEM_DB);
                } catch (Exception e) {
                    log.error("Error initiating DB connection, retrying ({}/{})",
                            attempts, maxAttempts, e);
                }
            }
        }

        if (throwOnExhaustion && !succeeded && lastFailure != null) {
            // Every attempt failed and the caller needs to know: the statement
            // may not have run at all. `attempts` is what was actually tried,
            // which is not the configured budget when it was clamped to one.
            throw new SQLException(String.format(
                    "Statement failed on all %d attempts; whether it took effect is unknown: %s",
                    attempts, sql), lastFailure);
        }

        if (rs != null) {
            while(rs.next()) {
                result = rs.getString(1);
            }
        }
        return result;
    }

    /**
     * Retrieves the column names and their data types for a given table.
     *
     * @param conn The database connection.
     * @param tableName The name of the table.
     * @param database The name of the database.
     * @return A map of column names to their data types. Empty only when the table has no columns.
     * @throws ColumnMetadataUnavailableException when there is no connection, or when the column list
     *         cannot be read after MAX_RETRIES attempts. A failed read is never returned as an empty map.
     */
    public Map<String, String> getColumnsDataTypesForTable(Connection conn, String tableName, String database) {
        if (conn == null) {
            throw new ColumnMetadataUnavailableException(String.format(
                    "No connection to read the column list of %s.%s", database, tableName), null);
        }
        // Add retry logic.
        int retryCount = 0;
        Exception lastFailure = null;
        while (retryCount < MAX_RETRIES) {
            try {
                // Query system.columns directly instead of
                // DatabaseMetaData.getColumns(null, database, tableName, null).
                //
                // getColumns() treats its schemaPattern/tableNamePattern
                // arguments as JDBC LIKE patterns, in which '_' matches ANY
                // single character and '%' matches any sequence. A table whose
                // name contains an underscore therefore also matches sibling
                // tables: for `under_score_t`, getColumns() additionally
                // returned the columns of `underXscore_t`, silently merging
                // two schemas into one column map. Verified live against
                // ClickHouse 24.8.8 with clickhouse-jdbc 0.9.8 on BOTH driver
                // generations (V1 and V2), so this is a latent defect in the
                // original code rather than a driver-migration regression.
                // Underscores are extremely common in replicated MySQL table
                // names, and a wrong column map produces wrong INSERT column
                // lists — i.e. data corruption.
                //
                // system.columns uses exact equality, is driver-independent,
                // and matches how the sibling metadata methods in this class
                // already read column metadata.
                String query = String.format(
                        "SELECT name, type FROM system.columns WHERE database = '%s' AND table = '%s' ORDER BY position",
                        database, tableName);
                LinkedHashMap<String, String> result = new LinkedHashMap<>();
                try (Statement statement = conn.createStatement();
                     ResultSet columns = statement.executeQuery(query)) {
                    while (columns.next()) {
                        String columnName = columns.getString("name");
                        String typeName = columns.getString("type");

                        result.put(columnName, typeName);
                    }
                }
                if (result.isEmpty() && tableExists(conn, database, tableName)) {
                    // Same rule as the other overload: an existing table always has a column, so an empty
                    // listing for it is a read that lost its rows, and is retried rather than returned.
                    throw new SQLException(String.format(
                            "system.columns returned no rows for %s.%s, although system.tables lists it",
                            database, tableName));
                }
                return result;
            } catch (Exception sq) {
                lastFailure = sq;
                log.error("Exception retrieving Column Metadata, retrying ({}/{}),use error.max.retries to configure",
                        retryCount,MAX_RETRIES,sq);
                try {
                    conn = reconnectIfPooled(conn, database);
                } catch (SQLException e1) {
                    log.error("Error initiating new connection, retrying ({}/{})",retryCount,MAX_RETRIES,e1);
                }

                retryCount++;
            }
        }
        throw new ColumnMetadataUnavailableException(String.format(
                "Could not read the column list of %s.%s after %d attempts", database, tableName, MAX_RETRIES),
                lastFailure);
    }

    /**
     * Truncates a table in the specified database.
     *
     * @param conn The database connection.
     * @param databaseName The name of the database.
     * @param tableName The name of the table to be truncated.
     * @throws SQLException if an error occurs while executing the truncate operation.
     */
    public void truncateTable(Connection conn, String databaseName, String tableName) throws SQLException {
        int retryCount = 0;
        SQLException lastFailure = null;
        while(retryCount < MAX_RETRIES) {
            // DESTRUCTIVE: applies a TRUNCATE that MySQL already executed and
            // that arrived as a replicated binlog change event (op = t); the
            // replica must follow the source. Safe because it is never issued
            // on the connector's own initiative -- only for a source event.
            try (PreparedStatement ps = conn.prepareStatement(
                    "TRUNCATE TABLE `" + databaseName + "`.`" + tableName + "`")) {
                ps.execute();
                return;
            } catch (SQLException e) {
                lastFailure = e;
                log.error("*** Error: Truncate table statement error, retry attempt ({}/{}) failed" ,retryCount,MAX_RETRIES, e);
                conn = reconnectIfPooled(conn, databaseName);
                retryCount++;
            }
        }
        // Every attempt failed. Returning normally here -- the previous
        // behaviour -- let the caller treat the truncate as applied: the batch
        // continued, reported success and was acknowledged, so the
        // pre-truncate rows survived in ClickHouse while MySQL had emptied the
        // table (Spec 04.05 section 3 step 2).
        // DESTRUCTIVE: message text only -- names the TRUNCATE that was NOT
        // applied; nothing is executed here.
        throw new SQLException(String.format(
                "TRUNCATE TABLE `%s`.`%s` failed on all %d attempts; the replicated TRUNCATE was "
                        + "NOT applied and this batch must not be acknowledged.",
                databaseName, tableName, MAX_RETRIES), lastFailure);
    }

    /**
     * Retrieves a prepared statement from the database connection.
     *
     * @param conn The database connection.
     * @param sql The SQL query to prepare.
     * @return A prepared statement for the given SQL query.
     * @throws SQLException if an error occurs while preparing the statement.
     */
    public PreparedStatement getPreparedStatement(Connection conn, String sql) throws SQLException {
        int retryCount = 0;
        SQLException lastFailure = null;
        while (retryCount < MAX_RETRIES) {
            try {
                return conn.prepareStatement(sql);
            } catch (SQLException e) {
                lastFailure = e;
                log.error("Error getting prepared statement, retry attempt ({}/{}) failed",retryCount,MAX_RETRIES, e);
                conn = reconnectIfPooled(conn, SYSTEM_DB);
                retryCount++;
            }
        }
        // Returning null here handed the caller a statement it could only
        // dereference into a NullPointerException, far from the cause. The
        // last refusal is the cause; say so.
        throw new SQLException(String.format(
                "Could not prepare statement after %d attempts: %s", MAX_RETRIES, sql), lastFailure);
    }
}
