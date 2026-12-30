package com.altinity.clickhouse.debezium.embedded;

import com.altinity.clickhouse.debezium.embedded.api.DebeziumEmbeddedRestApi;
import com.altinity.clickhouse.debezium.embedded.cdc.DebeziumChangeEventCapture;
import com.altinity.clickhouse.debezium.embedded.cdc.DebeziumJdbcStorageOperations;
import com.altinity.clickhouse.debezium.embedded.cdc.ReplicationStatusSingleton;
import com.altinity.clickhouse.debezium.embedded.common.PropertiesHelper;
import com.altinity.clickhouse.debezium.embedded.config.ConfigKeyCheck;
import com.altinity.clickhouse.debezium.embedded.config.ConfigLoader;
import com.altinity.clickhouse.debezium.embedded.config.ConfigurationService;
import com.altinity.clickhouse.debezium.embedded.config.TableFilterConfig;
import io.debezium.relational.RelationalDatabaseConnectorConfig;
import com.altinity.clickhouse.debezium.embedded.parser.DebeziumRecordParserService;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.db.BaseDbWriter;
import com.google.inject.Guice;
import com.google.inject.Injector;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.jul.Log4jBridgeHandler;

import java.io.IOException;
import java.sql.Connection;
import java.util.Map;
import java.util.Properties;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;

import static com.altinity.clickhouse.sink.connector.db.BaseDbWriter.SYSTEM_DB;

/**
 * ClickHouseDebeziumEmbeddedApplication is the main entry point
 * for the Debezium Embedded engine, managing event capture,
 * REST API, and scheduled monitoring tasks.
 *
 * <p>It initializes logging, loads configuration files,
 * and starts the Debezium engine to listen for change
 * events from the source database, which are then processed
 * and written to ClickHouse.
 */
public class ClickHouseDebeziumEmbeddedApplication {

    /**
     * Named constant to avoid magic numbers: number of milliseconds
     * to sleep before restarting the event loop.
     */
    private static final long THREAD_SLEEP_RESTART_MS = 3000L;

    /**
     * Named constant to avoid magic numbers: number of milliseconds
     * to sleep before forcing the start of the event loop.
     */
    private static final long THREAD_SLEEP_FORCE_START_MS = 500L;

    /**
     * Logger for the ClickHouseDebeziumEmbeddedApplication class.
     */
    private static final Logger log = LogManager.getLogger(
            ClickHouseDebeziumEmbeddedApplication.class
    );

    /**
     * The singleton instance of ClickHouseDebeziumEmbeddedApplication
     * used to manage the Debezium engine lifecycle.
     */
    private static ClickHouseDebeziumEmbeddedApplication embeddedApplication;

    /**
     * The DebeziumChangeEventCapture instance that captures and
     * processes change events from the source database.
     */
    // Replaced by every start() (REST pool and monitor threads) and read by REST
    // handler threads, so it is volatile for safe publication.
    private static volatile DebeziumChangeEventCapture debeziumChangeEventCapture;

    /**
     * A Properties object used to hold additional user-defined
     * properties.
     */
    private static Properties userProperties = new Properties();

    /**
     * The Guice Injector used for dependency injection
     * throughout the application.
     */
    private static Injector injector;

    /**
     * The main properties object that contains combined
     * configuration settings for Debezium and related
     * components.
     */
    private static Properties props;

    /**
     * A Timer object that schedules and executes monitoring tasks
     * at fixed intervals.
     */
    private static Timer monitoringTimer;

    /**
     * The task executed by the monitoringTimer to observe
     * replication status and potentially restart the event loop.
     */
    private static TimerTask monitoringTimerTask;

    /**
     * Stores the configuration file path so that it can be
     * refreshed on restart.
     */
    // Store the configuration file so that it can be
    // refreshed on restart.
    private static String configurationFile;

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
     * Main entry method for the application.
     *
     * @param args command-line arguments (may include a config file path)
     * @throws Exception if any error occurs
     */
    public static void main(String[] args) throws Exception {
        Log4jBridgeHandler.install(false, "", true);
        System.setProperty(
                "java.util.logging.manager",
                "org.apache.logging.log4j.jul.LogManager"
        );
        System.setProperty(
                "log4j.configurationFile", "resources/log4j2.xml"
        );

        Class.forName("com.clickhouse.jdbc.ClickHouseDriver");

        embeddedApplication = new ClickHouseDebeziumEmbeddedApplication();
        String loggingLevel = System.getenv("LOGGING_LEVEL");
        if (loggingLevel != null) {
            // If user passes a wrong level, default is DEBUG
            LogManager.getRootLogger().atLevel(Level.toLevel(loggingLevel));
        } else {
            LogManager.getRootLogger().atLevel(Level.INFO);
        }

        injector = Guice.createInjector(new AppInjector());

        printDockerInfo();
        props = new Properties();
        if (args.length > 0) {
            log.info(String.format(
                    "****** CONFIGURATION FILE: %s ********", args[0]
            ));
            try {
                configurationFile = args[0];
                embeddedApplication.loadPropertiesFile(configurationFile);
            } catch (Exception e) {
                log.error("Error parsing configuration file, USAGE: "
                        + "java -jar <jar_file> <yaml_config_file>:\n"
                        + e.toString());
                System.exit(-1);
            }
        } else {
            props = injector.getInstance(
                    ConfigurationService.class).parse();
            // The file path checks the file it parsed (loadPropertiesFile). This path has
            // no file: the configuration is the shipped defaults plus the environment, and
            // without this call config.keys.strict=true silently did nothing for a
            // file-less deployment. The check runs exactly once, here -- loadPropertiesFile
            // is only reached from this same else's sibling branch.
            checkEnvironmentConfiguration(props);
        }

        setupMonitoringThread(
                new ClickHouseSinkConnectorConfig(
                        PropertiesHelper.toMap(props)
                ),
                props
        );

        embeddedApplication.start(
                injector.getInstance(DebeziumRecordParserService.class),
                props,
                false
        );

        try {
            DebeziumEmbeddedRestApi.startRestApi(
                    props, injector, debeziumChangeEventCapture, userProperties
            );
        } catch (Exception e) {
            log.error("Error starting REST API server", e);
        }
    }

    /**
     * Prints Docker-related info from environment variables, if any.
     */
    private static void printDockerInfo() {
        try {
            String dockerTag = System.getenv("DOCKER_TAG");
            if (dockerTag != null) {
                log.info("***** Sink Connector Release version: *** "
                        + dockerTag);
            }
        } catch (Exception e) {
            log.error("Error printing docker info", e);
        }
    }

    /**
     * Runs the configuration key check over the properties a file-less start built
     * ({@code ConfigurationService.parse()}), so {@code config.keys.strict=true} is
     * enforced on that path exactly as it is on the file path
     * ({@link #loadPropertiesFile}, which checks the file it parsed).
     *
     * @param parsed the properties {@code ConfigurationService.parse()} returned.
     * @throws IllegalArgumentException when the strict value is invalid, or a finding
     *                                  is fatal under strict.
     */
    static void checkEnvironmentConfiguration(Properties parsed) throws Exception {
        ConfigKeyCheck.check(operatorKeys(parsed));
    }

    /**
     * The keys of a file-less configuration that the operator actually supplied.
     *
     * <p>{@code EnvironmentConfigurationService.parse()} merges the shipped
     * {@code config.properties} with <b>every</b> process environment variable, so
     * the parsed set also holds {@code PATH}, {@code JAVA_HOME} and the rest. Judging
     * those as configuration keys would report every one of them as UNKNOWN and, under
     * {@code config.keys.strict=true}, refuse the start for keys the connector never
     * reads. A connector key always contains a dot (a Debezium field, a JDBC store key,
     * a converter or transform option, a sink key), while a shell environment variable
     * cannot; the few dotless connector keys ({@code name}) are recognized through the
     * shipped defaults.</p>
     *
     * @param parsed the properties {@code ConfigurationService.parse()} returned.
     * @return a copy holding only the keys that can be configuration.
     * @throws Exception when the shipped defaults cannot be loaded.
     */
    static Properties operatorKeys(Properties parsed) throws Exception {
        Properties shipped = PropertiesHelper.getProperties("config.properties");
        Properties keys = new Properties();
        // Copied entry by entry rather than key by key, so no value is ever looked up
        // by a variable name (the module's read scan cannot resolve one).
        for (Map.Entry<Object, Object> entry : parsed.entrySet()) {
            String propertyName = String.valueOf(entry.getKey());
            if (propertyName.indexOf('.') >= 0 || shipped.containsKey(propertyName)) {
                keys.put(propertyName, entry.getValue());
            }
        }
        return keys;
    }

    /**
     * Loads properties from a user-provided configuration file.
     *
     * @param filePath the path to the user-provided file
     * @throws Exception if an error occurs while loading the file
     */
    private static void loadPropertiesFile(String filePath)
            throws Exception {
        props.clear();
        Properties defaultProperties =
                PropertiesHelper.getProperties("config.properties");
        props.putAll(defaultProperties);
        Properties fileProps = new ConfigLoader().loadFromFile(filePath);
        ConfigKeyCheck.check(fileProps);
        props.putAll(fileProps);
    }

    /**
     * Force-starts replication from the REST API.
     *
     * @param injector Guice injector instance
     * @param props   the application properties
     * @return a CompletableFuture that signals completion
     * @throws InterruptedException if the thread is interrupted
     */
    public static CompletableFuture<String> startDebeziumEventLoop(
            Injector injector, Properties props) throws InterruptedException {
        CompletableFuture<String> cf = new CompletableFuture<>();
        Executors.newCachedThreadPool().submit(() -> {
            debeziumChangeEventCapture.stop();
            Thread.sleep(THREAD_SLEEP_FORCE_START_MS);
            embeddedApplication.start(
                    injector.getInstance(DebeziumRecordParserService.class),
                    props,
                    true
            );
            return null;
        });
        return cf;
    }

    /**
     * Starts the Debezium event capture loop.
     *
     * @param recordParserService the parser service for incoming events
     * @param props the properties controlling Debezium
     * @param forceStart if true, reloads the config file
     * @throws Exception if an error occurs starting Debezium
     */
    public static void start(
            DebeziumRecordParserService recordParserService,
            Properties props,
            boolean forceStart
    ) throws Exception {
        if (forceStart) {
            log.info(String.format(
                    "******* Reloading configuration file (%s) from "
                            + "disk ******",
                    configurationFile
            ));
            loadPropertiesFile(configurationFile);
        }

        if (TableFilterConfig.removeRedundantInclude(props,
                RelationalDatabaseConnectorConfig.TABLE_INCLUDE_LIST.name(),
                RelationalDatabaseConnectorConfig.TABLE_EXCLUDE_LIST.name())) {
            log.warn("Removed redundant table.include.list=.* so table.exclude.list takes effect; "
                    + "excluded tables will not be captured (spec 10.08).");
        }
        debeziumChangeEventCapture = new DebeziumChangeEventCapture();
        debeziumChangeEventCapture.setup(
                props, recordParserService, forceStart
        );
    }

    /**
     * Stops the Debezium event capture loop.
     *
     * @throws IOException if an error occurs stopping the engine
     */
    public static void stop() throws IOException {
        debeziumChangeEventCapture.stop();
        //Stop Rest API
        //DebeziumEmbeddedRestApi.stop();
    }

    /**
     * Sets up the monitoring thread that periodically checks the
     * replication progress and restarts the event loop if needed.
     *
     * @param config the ClickHouseSinkConnectorConfig
     * @param props  the properties controlling Debezium
     */
    private static void setupMonitoringThread(
            ClickHouseSinkConnectorConfig config,
            Properties props
    ) {
        try {
            boolean restartEventLoop = config.getBoolean(String.valueOf(
                    ClickHouseSinkConnectorConfigVariables
                            .RESTART_EVENT_LOOP
            ));
            if (!restartEventLoop) {
                return;
            }

            long restartEventLoopTimeout = config.getLong(
                    String.valueOf(
                            ClickHouseSinkConnectorConfigVariables
                                    .RESTART_EVENT_LOOP_TIMEOUT_PERIOD
                    )
            );
            if (restartEventLoopTimeout <= 0) {
                log.warn("Ignoring non-positive restart.event.loop.timeout.period.secs: "
                        + restartEventLoopTimeout);
                return;
            }
            long timeoutMillis = Math.multiplyExact(restartEventLoopTimeout, 1000L);

            monitoringTimerTask = new TimerTask() {
                @Override
                public void run() {
                    Thread.currentThread().setName(
                            "Sink connector Monitoring thread"
                    );
                    if (debeziumChangeEventCapture == null) {
                        return;
                    }
                    try {
                        long lastRecordTimestamp =
                                ReplicationStatusSingleton
                                        .getInstance()
                                        .getLastRecordTimestamp();
                        if (lastRecordTimestamp == -1) {
                            DebeziumJdbcStorageOperations ops =
                                    new DebeziumJdbcStorageOperations();
                            long storedOffsetsInTable;
                            try (Connection conn = getDatabaseConnection(props)) {
                                storedOffsetsInTable =
                                        ops.getLatestRecordTimestamp(
                                                conn, props
                                        );
                            }
                            lastRecordTimestamp = effectiveLastRecordTimestamp(
                                    lastRecordTimestamp, storedOffsetsInTable);
                        }
                        long nowMs = System.currentTimeMillis();
                        long deltaInSecs = lastRecordTimestamp <= 0
                                ? -1L
                                : (nowMs - lastRecordTimestamp) / 1000;
                        log.info("Last Record Timestamp: "
                                + lastRecordTimestamp + " Delta: "
                                + deltaInSecs + " Restart Event Loop "
                                + "Timeout: " + restartEventLoopTimeout);
                        if (!shouldRestartEventLoop(
                                lastRecordTimestamp, nowMs, restartEventLoopTimeout)) {
                            return;
                        }
                        log.info("******* Restarting Event Loop ********");
                        debeziumChangeEventCapture.stop();
                        Thread.sleep(THREAD_SLEEP_RESTART_MS);
                        start(
                                injector.getInstance(
                                        DebeziumRecordParserService.class
                                ),
                                props,
                                true
                        );
                    } catch (IOException e) {
                        log.error("**** ERROR: Restarting Event Loop ****", e);
                        throw new RuntimeException(e);
                    } catch (Exception e) {
                        log.error("**** ERROR: Restarting Event Loop ****", e);
                        throw new RuntimeException(e);
                    }
                }
            };

            monitoringTimer = new Timer(true);
            monitoringTimer.schedule(
                    monitoringTimerTask,
                    timeoutMillis,
                    timeoutMillis
            );

        } catch (Exception e) {
            log.error("Error setting up monitoring thread", e);
        }
    }

    /**
     * The timestamp the restart monitor measures idleness from.
     *
     * @param inMemory the newest record timestamp observed by this process
     *                 ({@code -1} when none has been observed yet).
     * @param stored   the newest {@code record_insert_ts} in the offset table
     *                 ({@code -1} when the table is empty or unreadable).
     * @return the timestamp to compare against the clock, or {@code -1} when
     *         neither side knows one.
     */
    static long effectiveLastRecordTimestamp(long inMemory, long stored) {
        // The previous test was `if (stored == -1) lastRecordTimestamp = stored`,
        // which adopted the stored value only when it was the sentinel: a valid
        // stored timestamp was never used, the delta was measured from -1, and
        // the monitor restarted the engine on every tick until the first record
        // arrived -- each restart going through stop() (spec 01.01 §3.2).
        return inMemory != -1 ? inMemory : stored;
    }

    /**
     * Decides whether the restart monitor should restart the event loop.
     *
     * @param lastRecordTimestamp arrival timestamp of the last record or control
     *                            event, or stored offset timestamp ({@code <= 0}
     *                            when unknown).
     * @param nowMs               current wall-clock epoch milliseconds.
     * @param timeoutSecs         configured idleness timeout in seconds.
     * @return {@code true} only when a valid timestamp is known, the timeout is
     *         positive, and elapsed idleness has reached the timeout.
     */
    static boolean shouldRestartEventLoop(
            long lastRecordTimestamp,
            long nowMs,
            long timeoutSecs
    ) {
        if (lastRecordTimestamp <= 0 || timeoutSecs <= 0) {
            return false;
        }
        long deltaInSecs = (nowMs - lastRecordTimestamp) / 1000;
        return deltaInSecs >= timeoutSecs;
    }

    /**
     * Returns the DebeziumChangeEventCapture instance.
     *
     * @return the DebeziumChangeEventCapture
     */
    /**
     * The engine currently owned by the application: every {@code start()}
     * replaces it, so callers that outlive a restart (the REST server) must ask
     * here at use time instead of keeping a reference.
     *
     * @return the current engine, or {@code null} before the first start
     */
    public static DebeziumChangeEventCapture currentEventCapture() {
        return debeziumChangeEventCapture;
    }

    public DebeziumChangeEventCapture getDebeziumEventCapture() {
        return debeziumChangeEventCapture;
    }
}
