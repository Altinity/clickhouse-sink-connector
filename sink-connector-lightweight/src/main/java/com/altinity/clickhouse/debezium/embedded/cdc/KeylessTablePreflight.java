package com.altinity.clickhouse.debezium.embedded.cdc;

import com.altinity.clickhouse.debezium.embedded.ddl.DdlCaptureFilter;
import com.altinity.clickhouse.sink.connector.db.KeylessTableWarning;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Reports, loudly, every source table whose rows cannot be identified --
 * reading the source, never writing to it, and never blocking startup.
 *
 * <p>A table with no PRIMARY KEY and no non-null UNIQUE key has no row
 * identity in the logical schema. InnoDB does give such a table an internal
 * 6-byte {@code DB_ROW_ID} inside its {@code GEN_CLUST_INDEX}, but that value
 * is NOT a column, is NOT written to the binlog, and is assigned from a
 * server-local counter, so it differs between source and replica. Verified on
 * MySQL 8.0.36: {@code SELECT DB_ROW_ID} fails with
 * {@code ERROR 1054 Unknown column}, and {@code information_schema.innodb_columns}
 * lists only the declared columns for such a table while
 * {@code innodb_indexes} shows the {@code GEN_CLUST_INDEX}. Nothing downstream
 * can recover it.</p>
 *
 * <p>That leaves only one honest source of identity: MySQL's <b>generated
 * invisible primary key</b> (GIPK, MySQL 8.0.30+). With
 * {@code sql_generate_invisible_primary_key=ON} a keyless InnoDB table is
 * created with a real
 * {@code my_row_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT INVISIBLE PRIMARY KEY}
 * column. Being part of the table definition, it is carried by the binlogged
 * DDL and by every row image, so the connector sees an ordinary keyed table and
 * needs no invented identity at all. Verified on 8.0.36: the binlog DDL carries
 * {@code `my_row_id` bigint unsigned NOT NULL AUTO_INCREMENT /*!80023 INVISIBLE *&#47;},
 * {@code information_schema} reports it {@code PRI}, and it is selectable.</p>
 *
 * <p>Deriving an identity downstream instead -- hashing the row's values into a
 * generated ClickHouse column -- was tried and rejected. It cannot survive the
 * schema changing: a column the identity depends on cannot be dropped, and a
 * column added later is absent from it, so two rows differing only in the new
 * column collapse into one. An identity has to come from the source of truth.</p>
 *
 * <p>So this check, run once at startup:</p>
 * <ol>
 *   <li>lists the keyless tables that ALREADY exist, naming each one and the
 *       single {@code ALTER TABLE} that fixes it;</li>
 *   <li>says so explicitly below MySQL 8.0.30, where GIPK does not exist, so
 *       adding a key by hand is the only remedy available;</li>
 *   <li>reports whether {@code sql_generate_invisible_primary_key} is ON, so
 *       the operator knows whether a keyless table created tomorrow will get
 *       an identity -- and prints the statements to turn it on if not.</li>
 * </ol>
 *
 * <p><b>It never refuses to start.</b> Whether a keyless table is worth
 * replicating imperfectly is the operator's call, not the connector's: the
 * table may be a migration-bookkeeping row nobody reads, or a key may be
 * scheduled for a maintenance window that has not arrived yet. Blocking
 * startup would take the whole pipeline -- every correctly-keyed table on the
 * same source -- down for one such table. So the connector replicates what it
 * was asked to replicate and makes the consequence impossible to miss: the
 * banner is emitted at ERROR at startup, at table creation, and periodically
 * while replication runs. An operator who wants a keyless table left alone
 * entirely can name it in {@code table.exclude.list}.</p>
 *
 * <p><b>It does not turn GIPK on itself.</b> The connector is a replication
 * CONSUMER and must not change the server it reads from. That is not a style
 * preference here: an earlier version of this class ran
 * {@code SET GLOBAL sql_generate_invisible_primary_key = ON}, after which
 * MySQL rejected every keyless {@code CREATE TABLE ... PARTITION BY} on the
 * whole server (ERROR 1235) -- an outage on the source, caused by its own
 * consumer, outliving the connector that caused it. Enabling GIPK affects
 * every application on that server, so it is the operator's call, made with
 * knowledge of what else uses it.</p>
 *
 * <p>Read-only is enforced, not merely intended: the connection is opened
 * {@link java.sql.Connection#setReadOnly(boolean) read-only} so the SERVER
 * rejects a write, every statement passes {@link #assertReadOnlySql}, and a
 * test fails the build if a mutating keyword appears in this file.</p>
 *
 * <p>Being unmissable is the point. Replicating a keyless table produces a
 * ClickHouse table that disagrees with its source, and a checksum job reports
 * it as a mismatch long after the data is wrong -- so the operator has to be
 * told which tables those are, by name, every time.</p>
 */
public class KeylessTablePreflight {

    private static final Logger log = LogManager.getLogger(KeylessTablePreflight.class);

    /** MySQL release that introduced the generated invisible primary key. */
    static final int GIPK_MAJOR = 8;
    static final int GIPK_MINOR = 0;
    static final int GIPK_PATCH = 30;

    /** Escape hatch, for a source the operator knows is safe. */
    static final String SKIP_PROPERTY = "keyless.table.check.skip";

    /**
     * The connector's TLS settings, read with Debezium's own MySQL field names. The
     * truststore is forwarded to Connector/J as {@code trustCertificateKeyStoreUrl} /
     * {@code trustCertificateKeyStorePassword}, which have no {@code database.}-prefixed
     * equivalent in Debezium 3.1.3.
     */
    static final String SSL_MODE = "database.ssl.mode";
    static final String SSL_TRUSTSTORE = "database.ssl.truststore";
    static final String SSL_TRUSTSTORE_PASSWORD = "database.ssl.truststore.password";

    /** Matches the rule used by {@link KeylessTableWarning} so banners align. */
    private static final String BANNER_RULE =
            "========================================================================";

    /**
     * A literal MySQL schema name: anything else in {@code database.include.list}
     * is a Debezium regex and cannot be compared with SQL {@code IN}.
     */
    private static final java.util.regex.Pattern LITERAL_SCHEMA_NAME =
            java.util.regex.Pattern.compile("[A-Za-z0-9_$]+");

    private KeylessTablePreflight() {
    }

    /**
     * Runs the check against the configured MySQL source.
     *
     * <p>Only MySQL is checked; other connectors pass through untouched. This
     * method NEVER throws and never prevents startup: a keyless table is
     * reported, loudly and repeatedly, and replication proceeds. A connection
     * or permission failure is likewise logged and allowed through.</p>
     *
     * @param props the connector properties.
     */
    public static void check(Properties props) {
        if (Boolean.parseBoolean(props.getProperty(SKIP_PROPERTY, "false"))) {
            // Loud on purpose: the override silences a correctness warning, so
            // it must not itself be quiet.
            log.warn("\n{}\n  !!  {}=true -- KEYLESS-TABLE CHECK DISABLED  !!\n{}\n"
                            + "  A source table with no PRIMARY KEY and no non-null UNIQUE key has NO\n"
                            + "  ROW IDENTITY IN THE BINLOG. Any such table WILL silently diverge from\n"
                            + "  MySQL: rows collapse, and UPDATE/DELETE cannot be matched to one row.\n"
                            + "  With this set you will not even be told which tables those are.\n{}",
                    BANNER_RULE, SKIP_PROPERTY, BANNER_RULE, BANNER_RULE);
            return;
        }
        String connector = props.getProperty("connector.class", "");
        if (!connector.toLowerCase().contains("mysql")) {
            return;
        }

        String host = props.getProperty("database.hostname");
        String port = props.getProperty("database.port", "3306");
        String user = props.getProperty("database.user");
        String password = props.getProperty("database.password");
        if (host == null || user == null) {
            log.warn("Keyless-table check skipped: no MySQL host/user in the configuration.");
            return;
        }

        String url = jdbcUrl(host, port, props);
        try (Connection conn = DriverManager.getConnection(url, user, password)) {
            // Before anything is executed: the connector must not change the
            // server it replicates from.
            makeReadOnly(conn, props);
            String version = scalar(conn, "SELECT VERSION()");
            boolean gipkSupported = supportsGipk(version);

            // A table the connector is not replicating cannot be replicated
            // incorrectly, so it must not block startup. Without this, the only
            // way past a keyless table was to add a key to it or disable the
            // check entirely -- even when the operator had already excluded it.
            List<String> keyless = withoutExcluded(
                    keylessTables(conn, databaseFilter(props)), props);

            if (!gipkSupported) {
                if (keyless.isEmpty()) {
                    log.info("MySQL {} predates the generated invisible primary key ({}.{}.{}), but the "
                                    + "source declares no keyless tables. Every table has a usable row identity.",
                            version, GIPK_MAJOR, GIPK_MINOR, GIPK_PATCH);
                    return;
                }
                log.error(warningTooOld(version, keyless));
                return;
            }

            // Read once and reused: the banner advice depends on whether GIPK is
            // actually ON, so the real value is passed rather than assumed.
            boolean gipk = gipkEnabledGlobally(conn, props);
            if (!keyless.isEmpty()) {
                log.error(warningPreExisting(keyless, gipk));
                return;
            }
            if (gipk) {
                log.info("Keyless-table check passed: no table without a PRIMARY KEY or UNIQUE key, and "
                        + "sql_generate_invisible_primary_key is ON so any created from now on will "
                        + "receive one from MySQL.");
            } else {
                log.warn("Keyless-table check passed: every table currently has a row identity. But "
                        + "sql_generate_invisible_primary_key is OFF on this server, so a table created "
                        + "from now on WITHOUT a PRIMARY KEY will have no row identity in the binlog and "
                        + "will be reported as keyless at the next restart. To have MySQL supply one "
                        + "automatically:\n"
                        + "    SET GLOBAL sql_generate_invisible_primary_key = ON;\n"
                        + "    # and in my.cnf so it survives a restart:\n"
                        + "    sql_generate_invisible_primary_key = ON\n"
                        + "Note this makes MySQL REJECT keyless CREATE TABLE ... PARTITION BY, so it is "
                        + "the server owner's call -- the connector does not set it.");
            }
        } catch (Exception e) {
            // Never block a healthy pipeline on this check itself. The driver can echo the
            // connection URL inside its own message, and the URL carries the truststore
            // password (Connector/J has no other way to receive it), so it is redacted here.
            log.warn("Keyless-table check could not run ({}). Continuing. If the source holds a table "
                    + "with no PRIMARY KEY and no UNIQUE key, its ClickHouse copy may silently "
                    + "disagree with MySQL.", redactSecrets(e.toString(), props));
        }
    }

    /**
     * Removes the configured truststore password from text about to be logged.
     *
     * <p>Connector/J accepts {@code trustCertificateKeyStorePassword} only as a connection
     * property, so the preflight URL carries it and any driver message that quotes the URL
     * would carry it too. This class therefore never logs that URL directly, and EVERY message
     * it logs from a caught exception is passed through this method -- including the
     * read-only request of {@code makeReadOnly} and the {@code @@GLOBAL} read, which run on
     * the very connection whose URL carries the password.</p>
     *
     * @param text  the text about to be logged.
     * @param props the connector properties, read for the truststore password.
     * @return the text with every occurrence of the password replaced.
     */
    static String redactSecrets(String text, Properties props) {
        if (text == null) {
            return null;
        }
        String secret = props == null ? null : props.getProperty(SSL_TRUSTSTORE_PASSWORD);
        if (secret == null || secret.isEmpty()) {
            return text;
        }
        return text.replace(secret, "<redacted>");
    }

    /**
     * The preflight's JDBC URL, honouring the connector's own TLS setting.
     *
     * <p>Hard-coding {@code useSSL=false} would make this check fail on any
     * server enforcing TLS ({@code require_secure_transport=ON}, the default on
     * RDS and most managed MySQL). That failure is caught and the pipeline
     * continues, so the check would be SILENTLY BYPASSED for exactly the
     * deployments most likely to matter -- and Debezium, using its own
     * configured SSL properties, would then happily replicate the keyless
     * tables this exists to refuse. It also needlessly downgrades the
     * authentication exchange where TLS is available.</p>
     *
     * <p>So {@code database.ssl.mode} drives it, with Debezium's own default of
     * {@code preferred} when unset: TLS when the server offers it, plaintext
     * when it does not, and no silent bypass either way.
     * {@code verify_ca} and {@code verify_identity} stay DISTINCT, because
     * Connector/J verifies the hostname only under
     * {@code sslMode=VERIFY_IDENTITY}; {@code allowPublicKeyRetrieval} is set only
     * for {@code disabled}, the one mode whose credential exchange is necessarily
     * unencrypted.</p>
     *
     * @param host the MySQL host.
     * @param port the MySQL port.
     * @param props the connector properties, read for {@code database.ssl.mode} and the
     *              truststore settings.
     * @return a JDBC URL whose transport security matches the connector's.
     */
    static String jdbcUrl(String host, String port, Properties props) {
        String sslMode = props.getProperty("database.ssl.mode", "preferred").trim().toLowerCase();
        StringBuilder url = new StringBuilder("jdbc:mysql://").append(host).append(":").append(port)
                .append("/?connectTimeout=10000&socketTimeout=30000");
        switch (sslMode) {
            case "disabled":
                // Explicitly plaintext: public key retrieval is then required
                // for caching_sha2_password to authenticate at all.
                url.append("&useSSL=false&allowPublicKeyRetrieval=true");
                break;
            case "required":
                url.append("&useSSL=true&requireSSL=true&verifyServerCertificate=false");
                break;
            case "verify_ca":
                // sslMode is the property that decides verification. The legacy
                // useSSL/requireSSL pair is ignored by Connector/J once sslMode is
                // set explicitly (Connector/J manual, "Security"); it is kept so the
                // URL still reads as TLS-only to an operator. VERIFY_CA checks the
                // chain and NOT the hostname.
                url.append("&useSSL=true&requireSSL=true&sslMode=VERIFY_CA");
                appendTrustStore(url, props);
                break;
            case "verify_identity":
                // VERIFY_IDENTITY is the only mode that verifies the hostname.
                // Emitting verifyServerCertificate=true, as this did, validated the
                // chain only, so a valid certificate for ANY host was accepted.
                url.append("&useSSL=true&requireSSL=true&sslMode=VERIFY_IDENTITY");
                appendTrustStore(url, props);
                break;
            case "preferred":
            default:
                // Debezium's default: TLS if the server offers it, plaintext if
                // not. allowPublicKeyRetrieval is NOT set here: a plaintext
                // fallback is not a reason to allow the RSA public-key exchange a
                // man in the middle can abuse for caching_sha2_password.
                url.append("&useSSL=true&requireSSL=false&verifyServerCertificate=false");
                break;
        }
        return url.toString();
    }

    /**
     * Appends the configured truststore, in Connector/J's own property names.
     *
     * <p>Only the verifying modes call this: in {@code required} or {@code preferred}
     * mode the certificate chain is not checked, so a truststore would have no effect,
     * and in {@code disabled} mode there is no TLS at all. Both values are URL-encoded
     * so a path or password containing {@code &}, {@code =} or {@code +} survives.</p>
     *
     * @param url   the URL being built.
     * @param props the connector properties.
     */
    private static void appendTrustStore(StringBuilder url, Properties props) {
        // Read through the constants, so the keys this class forwards are exactly the
        // keys ConfigKeyCheck registers: ConfigKeyCheckTest scans the property reads of
        // this module and fails on an argument it cannot resolve to a key.
        String path = blankToNull(props.getProperty(SSL_TRUSTSTORE));
        if (path != null) {
            // database.ssl.truststore is a file path: Debezium forwards it to Connector/J
            // as "file:" + path (BinlogConnectionConfiguration), and so does this probe.
            url.append("&trustCertificateKeyStoreUrl=").append(urlEncode("file:" + path));
        }
        String password = blankToNull(props.getProperty(SSL_TRUSTSTORE_PASSWORD));
        if (password != null) {
            // Never logged: jdbcUrl's result is only handed to DriverManager, and
            // every message this class logs is passed through redactSecrets.
            url.append("&trustCertificateKeyStorePassword=").append(urlEncode(password));
        }
    }

    /**
     * A configured value with its surrounding whitespace removed.
     *
     * @param value the value, or null.
     * @return the trimmed value, or null when it was absent or blank.
     */
    private static String blankToNull(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        return value.trim();
    }

    private static String urlEncode(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            // UTF-8 is guaranteed by the JVM specification.
            throw new IllegalStateException("UTF-8 is not supported", e);
        }
    }

    /**
     * Opens the preflight's connection to the source in read-only mode.
     *
     * <p>The connector is a replication CONSUMER: it must never change the
     * server it reads from. That is enforced here rather than left to review,
     * on three levels, because an earlier version of this class did exactly
     * what this now prevents -- it ran
     * {@code SET GLOBAL sql_generate_invisible_primary_key = ON}, after which
     * MySQL rejected every keyless {@code CREATE TABLE ... PARTITION BY} on
     * the whole server (ERROR 1235). A consumer caused an outage on its own
     * source, and it outlived the connector.</p>
     *
     * <ol>
     *   <li>{@link Connection#setReadOnly(boolean)} -- the MySQL driver sends
     *       {@code SET SESSION TRANSACTION READ ONLY}, so the SERVER rejects a
     *       write on this connection even if new code asks for one. This is
     *       the only layer that does not depend on the connector behaving.</li>
     *   <li>{@link #assertReadOnlySql} on every statement this class runs, so
     *       a write is refused before it is sent, with a message naming the
     *       rule rather than a driver error.</li>
     *   <li>{@code testPreflightIssuesNoWritesToTheSource}, which fails the
     *       build if a mutating keyword is ever added to this file.</li>
     * </ol>
     *
     * <p>Read-only is requested and then VERIFIED: a driver that silently
     * ignored the request would leave the guarantee resting on the other two
     * layers without saying so, and a failure to obtain it is worth a warning.
     * Note this is a session property of the preflight's own short-lived
     * connection -- it changes nothing for any other client, which is exactly
     * the distinction the old {@code SET GLOBAL} got wrong.</p>
     *
     * @param conn the freshly opened connection to the source.
     * @param props the connector properties, read for the truststore password to redact.
     */
    private static void makeReadOnly(Connection conn, Properties props) {
        try {
            conn.setReadOnly(true);
            if (!conn.isReadOnly()) {
                log.warn("The MySQL driver did not honour the read-only request on the "
                        + "keyless-table check's connection. The check still issues only SELECTs "
                        + "(enforced by assertReadOnlySql), but the server-side guarantee is absent.");
            }
        } catch (Exception e) {
            log.warn("Could not set the keyless-table check's connection read-only ({}). The check "
                    + "still issues only SELECTs, enforced client-side.",
                    redactSecrets(e.toString(), props));
        }
    }

    /**
     * Refuses any statement that is not a plain read, before it is sent.
     *
     * <p>Belt to {@link #makeReadOnly}'s braces, and the layer that produces a
     * comprehensible message: a future edit adding a write to this class fails
     * here naming the rule, rather than surfacing as a driver error from
     * whatever the server said.</p>
     *
     * <p>Deliberately an ALLOWLIST. A denylist of mutating keywords is the
     * wrong shape for a safety check: every statement MySQL gains in a future
     * version defaults to permitted, and the one that matters here --
     * {@code SET} -- is easy to forget precisely because it does not read like
     * a write. Only {@code SELECT} is allowed, which is all this class needs.
     * Leading comments are stripped first so a commented statement cannot slip
     * past the prefix test.</p>
     *
     * @param sql the statement about to be executed against the source.
     * @throws IllegalStateException when it is anything but a SELECT.
     */
    static void assertReadOnlySql(String sql) {
        String bare = sql == null ? "" : sql.trim();
        // Strip leading /* */ and -- comments so the check sees the real verb.
        while (true) {
            if (bare.startsWith("/*")) {
                int end = bare.indexOf("*/");
                if (end < 0) {
                    break;
                }
                bare = bare.substring(end + 2).trim();
            } else if (bare.startsWith("--") || bare.startsWith("#")) {
                int end = bare.indexOf('\n');
                if (end < 0) {
                    bare = "";
                    break;
                }
                bare = bare.substring(end + 1).trim();
            } else {
                break;
            }
        }
        if (!bare.regionMatches(true, 0, "SELECT", 0, "SELECT".length())) {
            throw new IllegalStateException(
                    "the connector is read-only against its MySQL source: the keyless-table check "
                            + "may only issue SELECT, refusing to execute: " + sql);
        }
    }

    /**
     * Whether the server will give newly created keyless tables a key.
     *
     * @param conn an open connection to the source.
     * @param props the connector properties, read for the truststore password to redact.
     * @return true when the global {@code sql_generate_invisible_primary_key}
     *         is ON. Unreadable is reported as false: the advice that follows
     *         is then merely redundant, never wrongly reassuring.
     */
    private static boolean gipkEnabledGlobally(Connection conn, Properties props) {
        try {
            // One round trip: MySQL renders this as 1/0 or ON/OFF depending on
            // version and client, so both spellings are accepted.
            String value = scalar(conn, "SELECT @@GLOBAL.sql_generate_invisible_primary_key");
            return "ON".equalsIgnoreCase(value) || "1".equals(value);
        } catch (Exception e) {
            log.debug("Could not read @@GLOBAL.sql_generate_invisible_primary_key: {}",
                    redactSecrets(e.toString(), props));
            return false;
        }
    }

    /**
     * Whether this MySQL supports the generated invisible primary key.
     *
     * @param version the raw {@code VERSION()} string, e.g. {@code 8.0.36-log}.
     * @return true from 8.0.30 onward. An unparseable version is treated as
     *         supported: the pre-existing-table check still runs, and a wrong
     *         guess there fails loudly rather than silently.
     */
    static boolean supportsGipk(String version) {
        if (version == null) {
            return true;
        }
        // MariaDB reports MySQL-like versions but has no GIPK. It is not a
        // supported source for a keyless table either way; treat it as old so
        // the report names the real reason.
        if (version.toLowerCase().contains("mariadb")) {
            return false;
        }
        String[] parts = version.split("[.\\-+~]");
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            int patch = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
            if (major != GIPK_MAJOR) {
                return major > GIPK_MAJOR;
            }
            if (minor != GIPK_MINOR) {
                return minor > GIPK_MINOR;
            }
            return patch >= GIPK_PATCH;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    /**
     * Lists base tables with no PRIMARY KEY and no non-null UNIQUE key.
     *
     * <p>A UNIQUE index counts as a row identity only when EVERY one of its
     * columns is {@code NOT NULL}. MySQL does not treat NULLs as equal for
     * uniqueness, so a single nullable member makes the whole index permissive:
     * {@code UNIQUE(a, b)} with {@code b} nullable accepts {@code (1, NULL)}
     * twice. Testing "any column of the index is NOT NULL" would pass such a
     * table as keyed while it has no identity at all -- the exact silent
     * collapse this check exists to prevent -- so the test is per index, with
     * {@code GROUP BY s.index_name} and a {@code HAVING} that requires zero
     * nullable members.</p>
     *
     * <p>A UNIQUE index is also disqualified unless it covers a WHOLE column.
     * {@code information_schema.statistics} reports a prefix index as
     * {@code sub_part = N}, and two rows whose values agree in their first N
     * characters collide on it; an expression (functional) index reports
     * {@code column_name = NULL} with the expression beside it, so its
     * "columns" are not columns of the row at all. Neither is a row identity,
     * so both are excluded from the candidate set and only a {@code NOT NULL}
     * index over whole, real columns counts.</p>
     */
    static String keylessTablesQuery(String databaseFilter) {
        return
                "SELECT t.table_schema, t.table_name "
                        + "FROM information_schema.tables t "
                        + "WHERE t.table_type = 'BASE TABLE' "
                        + "  AND t.table_schema NOT IN "
                        + "      ('mysql','information_schema','performance_schema','sys') "
                        + (databaseFilter == null ? "" : "  AND t.table_schema IN (" + databaseFilter + ") ")
                        + "  AND NOT EXISTS ("
                        + "      SELECT 1 FROM information_schema.statistics s "
                        + "      JOIN information_schema.columns c "
                        + "        ON c.table_schema = s.table_schema "
                        + "       AND c.table_name = s.table_name "
                        + "       AND c.column_name = s.column_name "
                        + "      WHERE s.table_schema = t.table_schema "
                        + "        AND s.table_name = t.table_name "
                        + "        AND s.non_unique = 0 "
                        + "        AND s.sub_part IS NULL "
                        + "        AND s.column_name IS NOT NULL "
                        + "      GROUP BY s.index_name "
                        + "      HAVING SUM(CASE WHEN c.is_nullable = 'YES' THEN 1 ELSE 0 END) = 0) "
                        + "ORDER BY t.table_schema, t.table_name";
    }

    private static List<String> keylessTables(Connection conn, String databaseFilter) throws Exception {
        List<String> tables = new ArrayList<>();
        String sql = keylessTablesQuery(databaseFilter);
        assertReadOnlySql(sql);
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                tables.add(rs.getString(1) + "." + rs.getString(2));
            }
        }
        return tables;
    }

    /**
     * The connector's {@code database.include.list} as a quoted SQL list, so
     * the check reports only databases actually being replicated.
     *
     * <p>Debezium matches that list as REGULAR EXPRESSIONS, so a pattern entry
     * such as {@code app.*} names no schema literally. Turning it into
     * {@code IN ('app.*')} would match nothing and the check would report a
     * clean source while the replicated schemas go uninspected -- a false PASS,
     * the one outcome worse than a false report. So any entry that is not a
     * plain literal makes this return null, which widens the scan to ALL
     * non-system schemas. Over-scanning can only surface a table that is
     * genuinely keyless; it can never hide one.</p>
     */
    /**
     * Drops tables the connector is not actually replicating.
     *
     * <p>A table that is excluded is never read from the binlog, so it cannot
     * be replicated incorrectly and there is nothing to report. Reporting it
     * anyway would train operators to ignore the banner, which is the one way
     * a loud warning stops working.</p>
     *
     * <p>Both Debezium list properties are honoured, with its own semantics:
     * entries are REGULAR EXPRESSIONS matched against the fully-qualified
     * {@code db.table}, and {@code table.include.list} — when set — means
     * anything NOT listed is excluded. The scan is deliberately conservative in
     * the same direction as {@code databaseFilter}: if a pattern cannot be
     * compiled it is ignored rather than treated as a match, so a malformed
     * exclude can only leave a keyless table reported (a false report), never
     * silently drop one from the check (a false pass).</p>
     *
     * @param keyless fully-qualified {@code db.table} names found keyless.
     * @param props the connector properties.
     * @return those still in scope for replication.
     */
    static List<String> withoutExcluded(List<String> keyless, Properties props) {
        List<java.util.regex.Pattern> excludes =
                compilePatterns(props.getProperty(DdlCaptureFilter.TABLE_EXCLUDE_LIST), props);
        List<java.util.regex.Pattern> includes =
                compilePatterns(props.getProperty(DdlCaptureFilter.TABLE_INCLUDE_LIST), props);

        List<java.util.regex.Pattern> databaseExcludes =
                compilePatterns(props.getProperty(DdlCaptureFilter.DATABASE_EXCLUDE_LIST), props);

        List<String> inScope = new ArrayList<>();
        for (String table : keyless) {
            // The schema is everything before the first dot of the fully-qualified name.
            int dot = table.indexOf('.');
            String database = dot < 0 ? table : table.substring(0, dot);
            if (matchesAny(databaseExcludes, database)) {
                log.info("Keyless table {} is in a database excluded by database.exclude.list, so "
                        + "it is not replicated and is not reported.", table);
                continue;
            }
            if (matchesAny(excludes, table)) {
                log.info("Keyless table {} is excluded by table.exclude.list, so it is not "
                        + "replicated and is not reported.", table);
                continue;
            }
            if (!includes.isEmpty() && !matchesAny(includes, table)) {
                log.info("Keyless table {} is outside table.include.list, so it is not "
                        + "replicated and is not reported.", table);
                continue;
            }
            inScope.add(table);
        }
        return inScope;
    }

    /**
     * Compiles a Debezium comma-separated regex list, skipping what will not
     * compile.
     *
     * <p>An uncompilable pattern is dropped rather than propagated, because
     * this list can only ever REMOVE tables from the reported set: treating a
     * broken pattern as matching would silently exclude a genuinely keyless
     * table from the check.</p>
     *
     * @param csv   the configured list.
     * @param props the connector properties, read for the truststore password to redact.
     */
    private static List<java.util.regex.Pattern> compilePatterns(String csv, Properties props) {
        List<java.util.regex.Pattern> patterns = new ArrayList<>();
        if (csv == null || csv.trim().isEmpty()) {
            return patterns;
        }
        for (String raw : csv.split(",")) {
            String pattern = raw.trim();
            if (pattern.isEmpty()) {
                continue;
            }
            try {
                // Case-insensitive, like Debezium's own table filters and DdlCaptureFilter:
                // MySQL names are case-insensitive on lower_case_table_names=1/2 servers, so
                // a list written in another case must still match the name the scan returns.
                patterns.add(java.util.regex.Pattern.compile(pattern,
                        java.util.regex.Pattern.CASE_INSENSITIVE));
            } catch (java.util.regex.PatternSyntaxException e) {
                log.warn("Ignoring unparseable table list pattern '{}' when deciding whether a "
                        + "keyless table blocks startup: {}", pattern,
                        redactSecrets(e.getMessage(), props));
            }
        }
        return patterns;
    }

    /**
     * Whether any pattern matches the fully-qualified name, Debezium-style.
     *
     * <p>Debezium anchors these patterns (a full match, not a substring), so
     * {@code aerion.trade} must not be excluded by a pattern written for
     * {@code aerion.trade_history}.</p>
     */
    private static boolean matchesAny(List<java.util.regex.Pattern> patterns, String table) {
        for (java.util.regex.Pattern p : patterns) {
            if (p.matcher(table).matches()) {
                return true;
            }
        }
        return false;
    }

    static String databaseFilter(Properties props) {
        String include = props.getProperty(DdlCaptureFilter.DATABASE_INCLUDE_LIST);
        if (include == null || include.trim().isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (String db : include.split(",")) {
            String name = db.trim();
            if (name.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(",");
            }
            // A regex metacharacter means this entry is a pattern, not a name.
            // information_schema names cannot contain a quote either. In both
            // cases fall back to scanning everything rather than building a
            // predicate that silently matches nothing.
            if (!LITERAL_SCHEMA_NAME.matcher(name).matches()) {
                log.info("database.include.list entry '{}' is a pattern, not a literal schema "
                        + "name, so the keyless-table check scans every non-system schema "
                        + "instead of guessing which ones it matches.", name);
                return null;
            }
            sb.append("'").append(name).append("'");
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static String scalar(Connection conn, String sql) throws Exception {
        assertReadOnlySql(sql);
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    static String warningTooOld(String version, List<String> keyless) {
        return KeylessTableWarning.banner(keyless, false)
                + "\nREPLICATING ANYWAY -- THESE TABLES WILL DIVERGE. MySQL " + version + " is older "
                + "than " + GIPK_MAJOR + "." + GIPK_MINOR + "." + GIPK_PATCH + ", where the generated "
                + "invisible primary key was introduced, so MySQL cannot supply an identity for these "
                + "tables either. Until a primary key is added to each -- or the server is upgraded to "
                + "MySQL " + GIPK_MAJOR + "." + GIPK_MINOR + "." + GIPK_PATCH + "+ and each table "
                + "altered -- their ClickHouse copies are NOT trustworthy: rows collapse and "
                + "UPDATE/DELETE cannot be matched to one row.\n"
                + "Set " + SKIP_PROPERTY + "=true to stop reporting them (the divergence remains).";
    }

    /**
     * @param keyless fully-qualified {@code db.table} names found keyless.
     * @param gipkEnabled whether {@code sql_generate_invisible_primary_key} is
     *                    actually ON; the banner's advice differs, and claiming
     *                    ON when it is OFF would tell the operator that new
     *                    tables are safe when they are not.
     */
    static String warningPreExisting(List<String> keyless, boolean gipkEnabled) {
        return KeylessTableWarning.banner(keyless, gipkEnabled)
                + "\nREPLICATING ANYWAY -- THESE TABLES WILL DIVERGE until each one above has a "
                + "primary key. Their ClickHouse copies are NOT trustworthy in the meantime: rows "
                + "MySQL considers distinct collapse into one, and an UPDATE or DELETE cannot be "
                + "matched to a single row. Every other table on this source is unaffected.\n"
                + "Set " + SKIP_PROPERTY + "=true to stop reporting them (the divergence remains).";
    }
}
