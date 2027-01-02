package com.altinity.clickhouse.debezium.embedded.api;

import com.altinity.clickhouse.debezium.embedded.ZoneFixtures;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The REST handlers for offset edits logged the request body and the
 * user-overridden properties verbatim (INFO and WARN), so a caller who sent
 * {@code source_password} put the database password in the log in clear.
 *
 * <p>The redaction contract: {@code redactProperties(Properties)} and
 * {@code redactRequestBody(String)} mask any field whose lowercase name
 * contains password, secret, token, credential or passwd, leave every other
 * field readable, never mutate the caller's {@code Properties}, and handle
 * rejected/malformed bodies (which are exactly the ones the WARN path logs)
 * through a regex fallback that also covers escaped quotes.</p>
 */
public class DebeziumEmbeddedRestApiLogRedactionTest {

    private static final String SAMPLE_INPUT = "sample-input-for-redaction-test";
    private static final String REDACTED = "<redacted>";

    private static final class CapturingAppender extends AbstractAppender {

        private final List<LogEvent> events = Collections.synchronizedList(new ArrayList<>());

        CapturingAppender() {
            super("capture-rest-api-log-redaction", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            events.add(event.toImmutable());
        }
    }

    @AfterEach
    public void tearDown() {
        DebeziumEmbeddedRestApi.stop();
    }

    private static String freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return String.valueOf(socket.getLocalPort());
        }
    }

    /**
     * Starts the REST API on an ephemeral port with a capturing appender on
     * the class logger, and runs the request bodies through {@link
     * #sendPost}. The server has no ClickHouse, so the edit is rejected with
     * 400 and the rejected-path WARN line is exercised too.
     */
    private static List<String> startAndPost(String path, String body) throws Exception {
        String port = freePort();
        Properties props = ZoneFixtures.withZones(new Properties());
        props.setProperty("cli.port", port);

        Logger coreLogger = (Logger) LogManager.getLogger(DebeziumEmbeddedRestApi.class);
        Level savedLevel = coreLogger.getLevel();
        CapturingAppender appender = new CapturingAppender();
        appender.start();
        coreLogger.addAppender(appender);
        Configurator.setLevel(coreLogger.getName(), Level.DEBUG);
        try {
            DebeziumEmbeddedRestApi.startRestApi(props, null, null, new Properties());

            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = HttpClient.newHttpClient()
                    .send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(400, response.statusCode(),
                    "without ClickHouse connection settings the edit is rejected; "
                            + "response was: " + response.body());

            List<String> lines = new ArrayList<>();
            for (LogEvent event : new ArrayList<>(appender.events)) {
                lines.add(event.getLevel() + " " + event.getMessage().getFormattedMessage());
            }
            return lines;
        } finally {
            Configurator.setLevel(coreLogger.getName(), savedLevel);
            coreLogger.removeAppender(appender);
            appender.stop();
        }
    }

    @Test
    public void postBinlogNeverLogsTheSourcePasswordInClear() throws Exception {
        String body = "{\"binlog_file\":\"binlog.000001\",\"binlog_position\":197,"
                + "\"source_host\":\"mysql-1\",\"source_port\":\"3306\","
                + "\"source_user\":\"repl\",\"source_password\":\"" + SAMPLE_INPUT + "\"}";

        List<String> lines = startAndPost("/binlog", body);

        for (String line : lines) {
            assertFalse(line.contains(SAMPLE_INPUT),
                    "the plaintext source_password must never reach the log: " + line);
        }
        assertTrue(lines.stream().anyMatch(l -> l.contains("User Overridden properties")),
                "the user-overridden properties log line must still be emitted: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.contains("Rejected update-binlog request")),
                "the rejected update-binlog log line must still be emitted: " + lines);
    }

    @Test
    public void postLsnNeverLogsASourcePasswordInClear() throws Exception {
        String body = "{\"lsn\":\"123\",\"source_password\":\"" + SAMPLE_INPUT + "\"}";

        List<String> lines = startAndPost("/lsn", body);

        for (String line : lines) {
            assertFalse(line.contains(SAMPLE_INPUT),
                    "the plaintext source_password must never reach the log: " + line);
        }
        assertTrue(lines.stream().anyMatch(l -> l.contains("Rejected update-lsn request")),
                "the rejected update-lsn log line must still be emitted: " + lines);
    }

    @Test
    public void redactPropertiesMasksSecretKeysAndLeavesTheCallerUntouched() {
        Properties original = new Properties();
        original.setProperty("database.hostname", "mysql-1");
        original.setProperty("database.user", "repl");
        original.setProperty("database.password", SAMPLE_INPUT);
        original.setProperty("ssl.truststore.password", "trust-" + SAMPLE_INPUT);
        original.setProperty("api_token", "tok-" + SAMPLE_INPUT);
        original.setProperty("database.credential", "cred-" + SAMPLE_INPUT);
        original.setProperty("database.passwd", "pw-" + SAMPLE_INPUT);
        original.setProperty("database.secret", "sec-" + SAMPLE_INPUT);

        String logged = DebeziumEmbeddedRestApi.redactProperties(original).toString();

        assertFalse(logged.contains(SAMPLE_INPUT), "no secret may survive redaction: " + logged);
        assertTrue(logged.contains("database.hostname=mysql-1"), logged);
        assertTrue(logged.contains("database.user=repl"), logged);
        assertTrue(logged.contains("database.password=" + REDACTED), logged);
        assertTrue(logged.contains("ssl.truststore.password=" + REDACTED), logged);
        assertTrue(logged.contains("api_token=" + REDACTED), logged);
        assertTrue(logged.contains("database.credential=" + REDACTED), logged);
        assertTrue(logged.contains("database.passwd=" + REDACTED), logged);
        assertTrue(logged.contains("database.secret=" + REDACTED), logged);

        assertEquals(SAMPLE_INPUT, original.getProperty("database.password"),
                "the caller's Properties must not be mutated: the real password still reaches the connector");
        assertEquals("mysql-1", original.getProperty("database.hostname"),
                "non-secret properties must not be mutated either");
        assertEquals(8, original.size(), "redaction must not add or remove keys");
    }

    @Test
    public void redactPropertiesHandlesNull() {
        Properties redacted = DebeziumEmbeddedRestApi.redactProperties(null);
        assertNotNull(redacted);
        assertTrue(redacted.isEmpty());
    }

    @Test
    public void redactRequestBodyMasksValidJsonSecretFields() {
        String body = "{ \"binlog_file\" : \"binlog.000001\", \"binlog_position\" : 197,"
                + " \"gtid\" : \"3e11fa47-71ca-11e1-9e33-c80aa9429562:1-5\","
                + " \"source_password\" : \"" + SAMPLE_INPUT + "\","
                + " \"source_password_escaped\" : \"pa\\\"ss-" + SAMPLE_INPUT + "\","
                + " \"nested\" : { \"api_token\" : \"" + SAMPLE_INPUT + "\" },"
                + " \"list\" : [ { \"database.secret\" : \"" + SAMPLE_INPUT + "\" } ] }";

        String redacted = DebeziumEmbeddedRestApi.redactRequestBody(body);

        assertFalse(redacted.contains(SAMPLE_INPUT), "no secret may survive redaction: " + redacted);
        assertFalse(redacted.contains("pa\\\""), "an escaped-quote value must be replaced whole: " + redacted);
        assertTrue(redacted.contains("\"source_password\":\"" + REDACTED + "\""), redacted);
        assertTrue(redacted.contains("\"binlog_file\":\"binlog.000001\""), redacted);
        assertTrue(redacted.contains("\"binlog_position\":197"), redacted);
        assertTrue(redacted.contains("\"gtid\":\"3e11fa47-71ca-11e1-9e33-c80aa9429562:1-5\""), redacted);
        assertTrue(redacted.contains("\"api_token\":\"" + REDACTED + "\""), redacted);
        assertTrue(redacted.contains("\"database.secret\":\"" + REDACTED + "\""), redacted);
        assertTrue(redacted.contains("\"source_password_escaped\":\"" + REDACTED + "\""), redacted);
    }

    @Test
    public void redactRequestBodyMasksMalformedJson() {
        String missingBrace = "{\"source_password\": \"" + SAMPLE_INPUT + "\", \"binlog_file\": \"binlog.000001\"";
        String unquoted = "{\"source_password\": " + SAMPLE_INPUT + ", }";
        String escapedBody = "\"{\\\"source_password\\\":\\\"" + SAMPLE_INPUT + "\\\"}\"";

        for (String body : new String[]{missingBrace, unquoted, escapedBody}) {
            String redacted = DebeziumEmbeddedRestApi.redactRequestBody(body);
            assertFalse(redacted.contains(SAMPLE_INPUT),
                    "a rejected/malformed body must not leak the password. Input: " + body
                            + " -> " + redacted);
        }
        assertTrue(DebeziumEmbeddedRestApi.redactRequestBody(missingBrace)
                .contains("\"binlog_file\": \"binlog.000001\""),
                "non-secret fields of a malformed body stay readable");
        assertFalse(DebeziumEmbeddedRestApi.redactRequestBody(unquoted).contains(SAMPLE_INPUT));
    }

    /**
     * A body cut off inside the secret value has no closing quote, which used
     * to skip both regexes and log the password in clear on the rejected path.
     */
    @Test
    public void redactRequestBodyMasksABodyTruncatedMidSecretValue() {
        String truncated = "{\"source_password\": \"" + SAMPLE_INPUT;
        String truncatedEscaped = "{\"source_password\": \"pa\\\"ss-" + SAMPLE_INPUT;

        String redacted = DebeziumEmbeddedRestApi.redactRequestBody(truncated);
        assertFalse(redacted.contains(SAMPLE_INPUT),
                "a body truncated inside the secret value must not leak it: " + redacted);

        String redactedEscaped = DebeziumEmbeddedRestApi.redactRequestBody(truncatedEscaped);
        assertFalse(redactedEscaped.contains(SAMPLE_INPUT),
                "a truncated value with an escaped quote must not leak its tail: " + redactedEscaped);
        assertTrue(redactedEscaped.contains("\"source_password\": \"" + REDACTED), redactedEscaped);
    }

    @Test
    public void redactRequestBodyHandlesNonStringAndEmptyValues() {
        String nonString = "{\"source_password\": 12345, \"binlog_file\":\"binlog.000001\"}";
        String empty = "{\"source_password\": \"\", \"binlog_file\":\"binlog.000001\"}";
        String boolValue = "{\"source_password\": true}";

        String redactedNonString = DebeziumEmbeddedRestApi.redactRequestBody(nonString);
        assertFalse(redactedNonString.contains("12345"), redactedNonString);
        assertTrue(redactedNonString.contains("\"source_password\":\"" + REDACTED + "\""), redactedNonString);
        assertTrue(redactedNonString.contains("\"binlog_file\":\"binlog.000001\""), redactedNonString);

        String redactedEmpty = DebeziumEmbeddedRestApi.redactRequestBody(empty);
        assertTrue(redactedEmpty.contains("\"source_password\":\"" + REDACTED + "\""), redactedEmpty);
        assertTrue(redactedEmpty.contains("\"binlog_file\":\"binlog.000001\""), redactedEmpty);

        String redactedBool = DebeziumEmbeddedRestApi.redactRequestBody(boolValue);
        assertTrue(redactedBool.contains("\"source_password\":\"" + REDACTED + "\""), redactedBool);
    }

    @Test
    public void redactRequestBodyHandlesNullAndBlank() {
        assertNull(DebeziumEmbeddedRestApi.redactRequestBody(null));
        assertEquals("", DebeziumEmbeddedRestApi.redactRequestBody(""));
        assertEquals("   ", DebeziumEmbeddedRestApi.redactRequestBody("   "));
    }

    @Test
    public void redactRequestBodyLeavesBodiesWithoutSecretsUnchanged() {
        String body = "{\"binlog_file\":\"binlog.000001\",\"binlog_position\":197,"
                + "\"source_host\":\"mysql-1\",\"source_port\":\"3306\",\"source_user\":\"repl\"}";
        assertEquals(body, DebeziumEmbeddedRestApi.redactRequestBody(body));
        assertEquals("not json at all", DebeziumEmbeddedRestApi.redactRequestBody("not json at all"));
    }
}
