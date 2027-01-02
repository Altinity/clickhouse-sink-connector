package com.altinity.clickhouse.debezium.embedded.api;

import com.altinity.clickhouse.debezium.embedded.ClickHouseDebeziumEmbeddedApplication;
import com.altinity.clickhouse.debezium.embedded.cdc.DebeziumChangeEventCapture;
import com.altinity.clickhouse.debezium.embedded.cdc.DebeziumJdbcStorageOperations;
import com.altinity.clickhouse.debezium.embedded.cdc.ReplicationStatusSingleton;
import com.altinity.clickhouse.debezium.embedded.common.PropertiesHelper;
import com.altinity.clickhouse.debezium.embedded.config.SinkConnectorLightWeightConfig;
import com.altinity.clickhouse.debezium.embedded.ddl.parser.DDLParserFactory;
import com.altinity.clickhouse.debezium.embedded.ddl.parser.DDLParserService;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.common.Utils;
import com.altinity.clickhouse.sink.connector.db.BaseDbWriter;
import com.google.inject.Injector;
import io.javalin.Javalin;
import io.javalin.http.HttpStatus;
import io.javalin.http.UnauthorizedResponse;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.JSONValue;
import org.json.simple.parser.JSONParser;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.sql.Connection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.altinity.clickhouse.debezium.embedded.cdc.DebeziumOffsetStorage.*;
import static com.altinity.clickhouse.debezium.embedded.cdc.DebeziumOffsetStorage.LSN;
import static com.altinity.clickhouse.sink.connector.db.BaseDbWriter.SYSTEM_DB;

/**
 * DebeziumEmbeddedRestApi provides a REST API for managing
 * the Debezium change event capture and related functionalities.
 * <p>
 * It uses the Javalin framework to expose endpoints for starting,
 * stopping, and querying the status of the replication process,
 * as well as updating binlog, offsets, and schema history.
 * </p>
 */
public class DebeziumEmbeddedRestApi {

    private static final Logger log = LogManager.getLogger(
            DebeziumEmbeddedRestApi.class);

    static Javalin app;

    /**
     * Gets a database connection using BaseDbWriter.createConnection.
     * 
     * @param props The connector properties containing ClickHouse connection details
     * @return Connection to the database
     * @throws Exception if connection cannot be established
     */
    private static Connection getDatabaseConnection(Properties props) throws Exception {
        String clickhouseUrl = props.getProperty("clickhouse.server.url");
        String clickhousePort = props.getProperty("clickhouse.server.port");
        String clickhouseUser = props.getProperty("clickhouse.server.user");
        String clickhousePassword = props.getProperty("clickhouse.server.password");
        
        String jdbcUrl = BaseDbWriter.getConnectionString(clickhouseUrl, Integer.parseInt(clickhousePort), SYSTEM_DB);
        return BaseDbWriter.createConnection(jdbcUrl, BaseDbWriter.DATABASE_CLIENT_NAME, 
                clickhouseUser, clickhousePassword, SYSTEM_DB, 
                new ClickHouseSinkConnectorConfig(PropertiesHelper.toMap(props)));
    }

    /**
     * Starts the REST API server with the given properties and injector,
     * and sets up various endpoints for controlling replication.
     *
     * @param props                   The connector properties.
     * @param injector                The Guice injector.
     * @param debeziumChangeEventCapture The Debezium event capture instance.
     * @param userProperties          User-specified properties.
     */
    /**
     * The engine that is running now (spec 01.01 section 3.4). {@code /start},
     * {@code /restart} and the monitoring thread replace the engine with a new
     * instance, while this server is started once per JVM: the instance passed to
     * {@link #startRestApi} goes stale at the first restart. {@code /flush} must
     * pause the engine that is writing, never a stopped one -- pausing a stopped
     * engine pauses nothing and would report success while writes continue.
     *
     * @param startedWith the instance passed to {@link #startRestApi}, used only
     *                    when the application holds no engine (unit tests that
     *                    drive the server without the application)
     * @return the live engine
     * @throws IllegalStateException if no engine is running
     */
    static DebeziumChangeEventCapture liveEngine(DebeziumChangeEventCapture startedWith) {
        DebeziumChangeEventCapture current = ClickHouseDebeziumEmbeddedApplication.currentEventCapture();
        DebeziumChangeEventCapture engine = current != null ? current : startedWith;
        if (engine == null) {
            throw new IllegalStateException("No replication engine is running");
        }
        return engine;
    }

    public static void startRestApi(Properties props, Injector injector,
                                    DebeziumChangeEventCapture debeziumChangeEventCapture,
                                    Properties userProperties) {
        String cliPort = props.getProperty(
                SinkConnectorLightWeightConfig.CLI_PORT);
        // The parser reads the configured zones, and both are mandatory: an empty map here refuses every start
        // and the REST API never comes up, so the parser gets the running configuration.
        DDLParserService sqlddlParserService = DDLParserFactory.getParser(
                props,
                null,
                new ClickHouseSinkConnectorConfig(PropertiesHelper.toMap(props)),
                "employees");
        if (cliPort == null || cliPort.isEmpty()) {
            cliPort = "7000";
        }

        boolean authEnabled = Boolean.parseBoolean(
                props.getProperty(SinkConnectorLightWeightConfig.REST_API_AUTH_ENABLED, "false"));
        String authUsername = props.getProperty(SinkConnectorLightWeightConfig.REST_API_AUTH_USERNAME, "");
        String authPassword = props.getProperty(SinkConnectorLightWeightConfig.REST_API_AUTH_PASSWORD, "");

        if (authEnabled && (authUsername.isEmpty() || authPassword.isEmpty())) {
            log.warn("REST API auth is enabled but username or password is not configured. "
                    + "Set rest.api.auth.username and rest.api.auth.password.");
        }

        // `app` is static, so a second startRestApi() in the same JVM would call
        // Javalin.start() again on the same port and throw
        // JavalinBindException("Port already in use"). That is exactly what
        // happens in the integration suite, where several tests each bring up
        // the embedded application in one forked JVM: the first bind wins and
        // every later one dies in a pool thread, failing the job on a port
        // collision rather than on anything the test was asserting. Reuse the
        // already-running server instead of racing it.
        if (app != null) {
            log.info("REST API already running on port {}; reusing the existing "
                    + "server instead of binding again", cliPort);
            return;
        }
        app = Javalin.create().start(Integer.parseInt(cliPort));

        if (authEnabled) {
            app.before(ctx -> {
                String authHeader = ctx.header("Authorization");
                if (authHeader == null || !authHeader.startsWith("Basic ")) {
                    ctx.header("WWW-Authenticate", "Basic realm=\"Sink Connector API\"");
                    throw new UnauthorizedResponse("Authentication required");
                }

                String base64Credentials = authHeader.substring("Basic ".length());
                String credentials = new String(Base64.getDecoder().decode(base64Credentials), StandardCharsets.UTF_8);
                int separatorIndex = credentials.indexOf(':');
                if (separatorIndex < 0) {
                    throw new UnauthorizedResponse("Invalid credentials format");
                }

                String providedUser = credentials.substring(0, separatorIndex);
                String providedPass = credentials.substring(separatorIndex + 1);
                if (!authUsername.equals(providedUser) || !authPassword.equals(providedPass)) {
                    throw new UnauthorizedResponse("Invalid credentials");
                }
            });
            log.info("REST API Basic Auth is enabled");
        } else {
            log.info("REST API authentication is disabled");
        }
        app.get("/", ctx -> {
            ctx.result("Hello World");
        });
        app.get("/stop", ctx -> {
            ClickHouseDebeziumEmbeddedApplication.stop();
        });
        Properties finalProps1 = props;
        app.get("/status", ctx -> {
            ClickHouseSinkConnectorConfig config =
                    new ClickHouseSinkConnectorConfig(
                            PropertiesHelper.toMap(finalProps1));
            String response = "";

            try {
                DebeziumJdbcStorageOperations debeziumJdbcStorageOperations =
                        new DebeziumJdbcStorageOperations();
                try (Connection connection = getDatabaseConnection(finalProps1)) {
                    response = debeziumJdbcStorageOperations.getDebeziumStorageStatus(
                            connection, config, finalProps1);
                }
            } catch (Exception e) {
                log.error("Client - Error getting status", e);
                // Create JSON response
                JSONObject jsonObject = new JSONObject();
                jsonObject.put("error", e.toString());
                response = jsonObject.toJSONString();
                ctx.result(response);
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
                return;
            }
            ctx.result(response);
        });

        // Delete offsets
        app.delete("/offsets", ctx -> {
            ClickHouseSinkConnectorConfig config =
                    new ClickHouseSinkConnectorConfig(
                            PropertiesHelper.toMap(finalProps1));
            String response = "";

            try {
                DebeziumJdbcStorageOperations debeziumJdbcStorageOperations =
                        new DebeziumJdbcStorageOperations();
                try (Connection connection = getDatabaseConnection(finalProps1)) {
                    debeziumJdbcStorageOperations.deleteOffsets(connection, finalProps1);
                }
            } catch (Exception e) {
                log.error("Client - Error deleting offsets", e);
                ctx.result(e.toString());
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
                return;
            }
            ctx.result(response);
        });

        app.post("/binlog", ctx -> {
            if (ReplicationStatusSingleton.getInstance().isReplicationRunning()) {
                ctx.status(HttpStatus.BAD_REQUEST);
                ctx.result("{\"error\":\"replication is running; stop it before editing the offset\"}");
                return;
            }
            String body = ctx.body();
            JSONObject jsonObject = (JSONObject) new JSONParser().parse(body);
            // Accept numbers as well as strings for the position: the edit is
            // validated and stored as a number by DebeziumOffsetStorage
            // (spec 09.03 section 3.4).
            String binlogFile = Utils.stringOrNull(jsonObject.get(BINLOG_FILE));
            String binlogPosition = Utils.stringOrNull(jsonObject.get(BINLOG_POS));
            String gtid = Utils.stringOrNull(jsonObject.get(GTID));

            String sourceHost = (String) jsonObject.get(SOURCE_HOST);
            String sourcePort = (String) jsonObject.get(SOURCE_PORT);
            String sourceUser = (String) jsonObject.get(SOURCE_USER);
            String sourcePassword = (String) jsonObject.get(SOURCE_PASSWORD);

            ClickHouseSinkConnectorConfig config =
                    new ClickHouseSinkConnectorConfig(
                            PropertiesHelper.toMap(finalProps1));

            if (sourceHost != null && !sourceHost.isEmpty()) {
                userProperties.setProperty("database.hostname", sourceHost);
            }
            if (sourcePort != null && !sourcePort.isEmpty()) {
                userProperties.setProperty("database.port", sourcePort);
            }
            if (sourceUser != null && !sourceUser.isEmpty()) {
                userProperties.setProperty("database.user", sourceUser);
            }
            if (sourcePassword != null && !sourcePassword.isEmpty()) {
                userProperties.setProperty("database.password", sourcePassword);
            }
            if (userProperties.size() > 0) {
                log.info("User Overridden properties: " + redactProperties(userProperties));
            }

            DebeziumJdbcStorageOperations debeziumJdbcStorageOperations =
                    new DebeziumJdbcStorageOperations();
            try (Connection connection = getDatabaseConnection(finalProps1)) {
                debeziumJdbcStorageOperations.updateDebeziumStorageStatus(connection, config,
                        finalProps1, binlogFile, binlogPosition, gtid);
            } catch (IllegalArgumentException invalid) {
                // A malformed edit is the caller's error, not a server fault:
                // say what is wrong instead of writing it into the offset store
                // for Debezium to choke on at the next start.
                log.warn("Rejected update-binlog request: {} ({})", redactRequestBody(body), invalid.getMessage());
                ctx.status(HttpStatus.BAD_REQUEST);
                ctx.result("{\"error\":\"" + invalid.getMessage().replace("\"", "'") + "\"}");
                return;
            }
            log.info("Received update-binlog request: " + redactRequestBody(body));
        });

        // Delete offsets
        app.delete("/schema-history", ctx -> {
            ClickHouseSinkConnectorConfig config =
                    new ClickHouseSinkConnectorConfig(
                            PropertiesHelper.toMap(finalProps1));
            String response = "";

            try {
                DebeziumJdbcStorageOperations debeziumJdbcStorageOperations =
                        new DebeziumJdbcStorageOperations();
                try (Connection connection = getDatabaseConnection(finalProps1)) {
                    debeziumJdbcStorageOperations.deleteSchemaHistory(connection, config, finalProps1);
                }
            } catch (Exception e) {
                log.error("Client - Error deleting schema history", e);
                ctx.result(e.toString());
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
                return;
            }
            ctx.result(response);
        });

        app.get("/show-slave-status", ctx -> {
            String response = "";
            try {
            ClickHouseSinkConnectorConfig config =
                    new ClickHouseSinkConnectorConfig(
                            PropertiesHelper.toMap(finalProps1));
            DebeziumJdbcStorageOperations debeziumJdbcStorageOperations =
                    new DebeziumJdbcStorageOperations();
                try (Connection connection = getDatabaseConnection(finalProps1)) {
                    response = debeziumJdbcStorageOperations.getErrorTableStatus(connection, finalProps1);
                }
            } catch (Exception e) {
                log.error("Client - Error getting error table status", e);      
                ctx.result(e.toString());
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
                return;
            }
            ctx.result(response);
        });
                    
        app.post("/lsn", ctx -> {
            if (ReplicationStatusSingleton.getInstance().isReplicationRunning()) {
                ctx.status(HttpStatus.BAD_REQUEST);
                ctx.result("{\"error\":\"replication is running; stop it before editing the offset\"}");
                return;
            }
            String body = ctx.body();
            JSONObject jsonObject = (JSONObject) new JSONParser().parse(body);
            String lsn = Utils.stringOrNull(jsonObject.get(LSN));

            ClickHouseSinkConnectorConfig config =
                    new ClickHouseSinkConnectorConfig(
                            PropertiesHelper.toMap(finalProps1));

            DebeziumJdbcStorageOperations debeziumJdbcStorageOperations =
                    new DebeziumJdbcStorageOperations();
            try (Connection connection = getDatabaseConnection(finalProps1)) {
                debeziumJdbcStorageOperations.updateDebeziumStorageStatus(connection, config,
                        finalProps1, lsn);
            } catch (IllegalArgumentException invalid) {
                log.warn("Rejected update-lsn request: {} ({})", redactRequestBody(body), invalid.getMessage());
                ctx.status(HttpStatus.BAD_REQUEST);
                ctx.result("{\"error\":\"" + invalid.getMessage().replace("\"", "'") + "\"}");
                return;
            }
            log.info("Received update-lsn request: " + redactRequestBody(body));
        });

        Properties finalProps = props;
        app.get("/start", ctx -> {
            finalProps.putAll(userProperties);
            CompletableFuture<String> cf =
                    ClickHouseDebeziumEmbeddedApplication.startDebeziumEventLoop(injector, finalProps);
            ctx.result("Started Replication...., this might take 60 seconds....");
        });

        app.get("/restart", ctx -> {
            log.info("Restarting sink connector");
            ClickHouseDebeziumEmbeddedApplication.stop();

            finalProps.putAll(userProperties);
            CompletableFuture<String> cf =
                    ClickHouseDebeziumEmbeddedApplication.startDebeziumEventLoop(injector, finalProps);
            ctx.result("Started Replication....");
        });

        // --- Flush: drain buffered records and pause writes to ClickHouse ---
        app.get("/flush", ctx -> {
            try {
                log.info("REST /flush: flushing and pausing batch executor");
                liveEngine(debeziumChangeEventCapture).flushAndPause();
                ctx.result("{\"status\":\"flushed\"}");
            } catch (Exception e) {
                log.error("REST /flush: error", e);
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
                ctx.result("{\"error\":\"" + e.getMessage() + "\"}");
            }
        });

        // --- Resume: resume writes to ClickHouse after a flush ---
        app.get("/resume", ctx -> {
            try {
                log.info("REST /resume: resuming batch executor");
                liveEngine(debeziumChangeEventCapture).resumeAfterFlush();
                ctx.result("{\"status\":\"resumed\"}");
            } catch (Exception e) {
                log.error("REST /resume: error", e);
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
                ctx.result("{\"error\":\"" + e.getMessage() + "\"}");
            }
        });

        DDLParserService finalSqlddlParserService = sqlddlParserService;
        app.post("/ddl-translate", ctx -> {
            String ddl = ctx.body();
            log.info(String.format("Received DDL for translation %s", redactRequestBody(ddl)));
            // get the ddl value from JSON.
            JSONObject jsonObject = (JSONObject) new JSONParser().parse(ddl);
            String ddlValue = (String) jsonObject.get("ddl");
            StringBuffer clickHouseQuery = new StringBuffer();
            finalSqlddlParserService.parseSql(ddlValue, "employees", clickHouseQuery);
            ctx.result(clickHouseQuery.toString());
        });
    }

    /**
     * Stops the Javalin REST API server.
     */
    public static void stop() {
        if (app != null) {
            app.stop();
            // Clear the reference so a later startRestApi() binds a fresh
            // server. Leaving a stopped instance here would make the
            // already-running check above short-circuit and silently skip the
            // restart, leaving the REST API dead after any stop/start cycle.
            app = null;
        }
    }

    /**
     * Returns the Javalin app instance.
     *
     * @return the Javalin application.
     */
    public static Javalin app() {
        return app;
    }

    /** Replacement written in place of a secret value in a log line. */
    static final String REDACTED = "<redacted>";

    private static final String[] SECRET_KEY_WORDS = {
            "password", "secret", "token", "credential", "passwd"
    };

    /**
     * A quoted JSON string (or a quoted string inside a doubly escaped body,
     * hence the optional leading/trailing backslashes) followed by a colon.
     * Greedy value matching keeps an escaped quote inside a secret
     * ({@code "pa\"ss"}) inside the value so no tail of it is left visible.
     * The closing quote is optional so a body truncated mid-value still
     * matches and its secret is masked instead of logged in clear.
     */
    private static final Pattern QUOTED_VALUE = Pattern.compile(
            "(?i)(\\\\*\"(?:\\\\.|[^\"\\\\])*\\\\*\")(\\s*:\\s*)(\\\\*\")((?:\\\\.|[^\"\\\\])*)(\\\\*\")?");

    /** Same key/value shape for a malformed body whose value is not quoted. */
    private static final Pattern UNQUOTED_VALUE = Pattern.compile(
            "(?i)(\\\\*\"(?:\\\\.|[^\"\\\\])*\\\\*\")(\\s*:\\s*)([^\"\\\\\\s,}\\]]+)");

    /**
     * Returns a copy of {@code props} with every key whose lowercase name
     * contains a credential word (password, secret, token, credential,
     * passwd) mapped to {@link #REDACTED}. The caller's properties are never
     * modified, so the real values still reach the connector.
     *
     * @param props properties to mask; {@code null} yields an empty copy
     * @return a new, log-safe Properties
     */
    static Properties redactProperties(Properties props) {
        Properties redacted = new Properties();
        if (props == null) {
            return redacted;
        }
        for (Map.Entry<Object, Object> entry : props.entrySet()) {
            if (isSecretKey(String.valueOf(entry.getKey()))) {
                redacted.put(entry.getKey(), REDACTED);
            } else {
                redacted.put(entry.getKey(), entry.getValue());
            }
        }
        return redacted;
    }

    /**
     * Returns {@code body} with the value of every secret JSON field masked,
     * for safe logging of a raw REST request body. A well-formed JSON object
     * or array is parsed and masked structurally; any other text (rejected or
     * truncated JSON, doubly escaped JSON) goes through a regex fallback that
     * also handles escaped quotes, so a malformed body never leaks a password.
     * A body with no secret field is returned unchanged.
     *
     * @param body raw request body; {@code null} and blank are returned as is
     * @return the body with secret values replaced by {@link #REDACTED}
     */
    static String redactRequestBody(String body) {
        if (body == null || body.trim().isEmpty()) {
            return body;
        }
        try {
            Object parsed = new JSONParser().parse(body);
            if (parsed instanceof Map || parsed instanceof List) {
                Object masked = maskSecrets(parsed);
                if (masked != null) {
                    return JSONValue.toJSONString(masked);
                }
            }
        } catch (Exception malformed) {
            // Not valid JSON: the regex fallback below still masks the secrets.
        }
        return redactUnquotedValues(redactQuotedValues(body));
    }

    /** Recursively copies maps and lists, masking secret keys; null when nothing changed. */
    private static Object maskSecrets(Object value) {
        if (value instanceof Map) {
            Map<?, ?> source = (Map<?, ?>) value;
            JSONObject masked = new JSONObject();
            boolean changed = false;
            for (Map.Entry<?, ?> entry : source.entrySet()) {
                if (isSecretKey(String.valueOf(entry.getKey()))) {
                    masked.put(entry.getKey(), REDACTED);
                    changed = true;
                    continue;
                }
                Object child = maskSecrets(entry.getValue());
                masked.put(entry.getKey(), child != null ? child : entry.getValue());
                changed |= child != null;
            }
            return changed ? masked : null;
        }
        if (value instanceof List) {
            JSONArray masked = new JSONArray();
            boolean changed = false;
            for (Object item : (List<?>) value) {
                Object child = maskSecrets(item);
                masked.add(child != null ? child : item);
                changed |= child != null;
            }
            return changed ? masked : null;
        }
        return null;
    }

    private static String redactQuotedValues(String body) {
        Matcher matcher = QUOTED_VALUE.matcher(body);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (matcher.find()) {
            out.append(body, last, matcher.start());
            if (isSecretKey(matcher.group(1))) {
                out.append(matcher.group(1)).append(matcher.group(2))
                        .append(matcher.group(3)).append(REDACTED)
                        .append(matcher.group(5) != null ? matcher.group(5) : "");
            } else {
                out.append(matcher.group(0));
            }
            last = matcher.end();
        }
        return out.append(body, last, body.length()).toString();
    }

    private static String redactUnquotedValues(String body) {
        Matcher matcher = UNQUOTED_VALUE.matcher(body);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (matcher.find()) {
            out.append(body, last, matcher.start());
            if (isSecretKey(matcher.group(1))) {
                out.append(matcher.group(1)).append(matcher.group(2))
                        .append('"').append(REDACTED).append('"');
            } else {
                out.append(matcher.group(0));
            }
            last = matcher.end();
        }
        return out.append(body, last, body.length()).toString();
    }

    private static boolean isSecretKey(String name) {
        if (name == null) {
            return false;
        }
        String normalized = name.replace("\\", "").replace("\"", "").toLowerCase(Locale.ROOT);
        for (String word : SECRET_KEY_WORDS) {
            if (normalized.contains(word)) {
                return true;
            }
        }
        return false;
    }
}
