package com.altinity.clickhouse.sink.connector.db.operations;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.db.DBMetadata;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * ClickHouseCreateDatabase provides functionality for creating a new
 * ClickHouse database if it does not already exist.
 *
 * <p>It extends {@code ClickHouseTableOperationsBase}, leveraging common
 * behaviors for ClickHouse table operations.
 */
public class ClickHouseCreateDatabase extends ClickHouseTableOperationsBase {

    /**
     * Creates a new ClickHouse database if it does not already exist.
     *
     * @param conn   the active {@link Connection} to the ClickHouse server
     * @param dbName the name of the database to create
     * @param useOnCluster whether to execute the operation on the cluster
     * @throws SQLException if an SQL error occurs during database creation
     */
    public void createNewDatabase(Connection conn, String dbName, Boolean useOnCluster, ClickHouseSinkConnectorConfig config)
            throws SQLException {
        DBMetadata metadata = new DBMetadata(config);
        metadata.executeSystemQuery(conn, createDatabaseStatement(dbName, useOnCluster));
    }

    /**
     * Creates a new ClickHouse database if it does not already exist, and
     * reports a refusal to the caller instead of returning normally.
     *
     * <p>The LENIENT {@link #createNewDatabase} spends its retry budget on a
     * retryable error and then returns normally (spec 08.01 FM-08.01-6), which
     * reads exactly like a database that was created -- and for a caller whose
     * next statement needs that database, a database that is still missing.
     * The DDL path uses this form because it records the {@code CREATE TABLE}
     * it guards as executed only after it returned, and a missing database is
     * a non-retryable {@code Code: 81 UNKNOWN_DATABASE} that would halt the
     * pipeline anyway (spec 06.08 section 3.2 item 8).</p>
     *
     * @param conn          the active {@link Connection} to the ClickHouse server
     * @param dbName        the name of the database to create
     * @param useOnCluster  whether to execute the operation on the cluster
     * @throws SQLException when the statement failed: immediately for a
     *                      non-retryable error, and after the retry budget for
     *                      a retryable one. The driver's failure is the cause.
     */
    public void createNewDatabaseStrict(Connection conn, String dbName, Boolean useOnCluster,
                                        ClickHouseSinkConnectorConfig config) throws SQLException {
        DBMetadata metadata = new DBMetadata(config);
        metadata.executeSystemQueryOrThrow(conn, createDatabaseStatement(dbName, useOnCluster));
    }

    /**
     * Quotes a ClickHouse identifier with backticks, escaping backslashes and
     * embedded backticks to match {@code MySqlDDLParserListenerImpl.quoteIdentifier}.
     *
     * @param identifier the raw database or table identifier
     * @return the backtick-quoted identifier
     */
    public static String quoteIdentifier(String identifier) {
        return "`" + identifier.replace("\\", "\\\\").replace("`", "``") + "`";
    }

    /**
     * The statement both callers issue, so the lenient and the strict path can
     * never drift apart.
     *
     * @param dbName       the database to create
     * @param useOnCluster whether to add the {@code ON CLUSTER} clause
     * @return {@code CREATE DATABASE IF NOT EXISTS `db`} plus the cluster clause
     */
    static String createDatabaseStatement(String dbName, Boolean useOnCluster) {
        String onCluster = useOnCluster != null && useOnCluster ? " ON CLUSTER `{cluster}`" : "";
        return String.format("CREATE DATABASE IF NOT EXISTS %s%s", quoteIdentifier(dbName), onCluster);
    }
}
