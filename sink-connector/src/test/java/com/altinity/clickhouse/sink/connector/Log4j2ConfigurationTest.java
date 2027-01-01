package com.altinity.clickhouse.sink.connector;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.ConfigurationSource;
import org.apache.logging.log4j.core.config.xml.XmlConfiguration;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Renders one event through the Console pattern of the shipped {@code src/main/resources/log4j2.xml}.
 *
 * <p>Issue #105: the pattern carried {@code %taskId}, which the Log4j2 pattern parser reads as the
 * thread converter {@code %t} followed by the literal {@code askId}, so every line came out as
 * {@code [Task: Sink Connector thread-pool-0askId]}. The layout must print the thread name without
 * the trailing literal.
 */
class Log4j2ConfigurationTest {

    private static final String THREAD_NAME = "Sink Connector thread-pool-0";

    /**
     * The config file in the source tree. Maven passes the module directory as the {@code basedir}
     * property, so the lookup does not depend on the directory the build was started from; the
     * relative paths cover a run from the module directory or from the repo root.
     */
    static Path log4j2Xml() {
        String basedir = System.getProperty("basedir");
        List<String> candidates = basedir == null
                ? List.of("src/main/resources/log4j2.xml", "sink-connector/src/main/resources/log4j2.xml")
                : List.of(Paths.get(basedir, "src/main/resources/log4j2.xml").toString(),
                        "src/main/resources/log4j2.xml", "sink-connector/src/main/resources/log4j2.xml");
        for (String candidate : candidates) {
            Path path = Paths.get(candidate);
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        throw new IllegalStateException("log4j2.xml not found from " + Paths.get("").toAbsolutePath());
    }

    private static String renderOneEvent() throws Exception {
        Path file = log4j2Xml();
        try (InputStream in = Files.newInputStream(file)) {
            ConfigurationSource source = new ConfigurationSource(in, file);
            XmlConfiguration configuration =
                    new XmlConfiguration(new LoggerContext("Log4j2ConfigurationTest"), source);
            configuration.start();
            try {
                Appender console = configuration.getAppenders().get("console");
                assertNotNull(console, "log4j2.xml declares no appender named console");
                PatternLayout layout = assertInstanceOf(PatternLayout.class, console.getLayout(),
                        "the console appender must keep a PatternLayout");
                LogEvent event = Log4jLogEvent.newBuilder()
                        .setLoggerName("com.altinity.clickhouse.sink.connector.SomeLogger")
                        .setLevel(Level.INFO)
                        .setMessage(new SimpleMessage("rendered line"))
                        .setThreadName(THREAD_NAME)
                        .setTimeMillis(0L)
                        .build();
                return layout.toSerializable(event);
            } finally {
                configuration.stop();
            }
        }
    }

    @Test
    @DisplayName("Console pattern prints the thread name and no trailing askId from %taskId")
    public void consolePatternRendersThreadNameWithoutTaskIdArtifact() throws Exception {
        String line = renderOneEvent();

        assertFalse(line.contains("askId"),
                "the pattern must not render the literal askId left over from the broken %taskId: " + line);
        assertFalse(line.contains("%taskId"),
                "the pattern must not leave %taskId unexpanded: " + line);
        assertTrue(line.contains(THREAD_NAME),
                "the pattern must print the thread name: " + line);
        assertTrue(line.contains("rendered line"),
                "the pattern must print the message: " + line);
    }
}
