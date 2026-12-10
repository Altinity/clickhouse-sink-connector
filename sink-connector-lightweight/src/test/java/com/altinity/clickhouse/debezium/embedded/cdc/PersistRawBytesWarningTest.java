package com.altinity.clickhouse.debezium.embedded.cdc;

import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code persist.raw.bytes=true} is inert unless {@code binary.handling.mode} is
 * {@code bytes}, and the connector says so at start (spec 07.05 section 3.2).
 *
 * <p><b>Why.</b> The connector makes {@code base64} the default mode, so a
 * deployment that set {@code persist.raw.bytes=true} and relied on Debezium's
 * own {@code bytes} default now runs a mode in which Debezium has already
 * rendered binary values to TEXT. The raw-bytes branch of the value mapper is
 * selected by the config flag, not by the carrier type, so the flag stays set
 * and does nothing -- and nothing else in the connector pairs the two settings.
 * An upgrade therefore changes how binary columns are stored without a word to
 * the operator. The warning is that word.</p>
 */
public class PersistRawBytesWarningTest {

    private static final String PERSIST_RAW_BYTES =
            ClickHouseSinkConnectorConfigVariables.PERSIST_RAW_BYTES.toString();

    /** Collects the WARN lines {@link DebeziumChangeEventCapture} logs during one test. */
    private static final class CapturingAppender extends AbstractAppender {
        private final List<LogEvent> events = Collections.synchronizedList(new ArrayList<>());

        CapturingAppender() {
            super("capture-persist-raw-bytes", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            events.add(event.toImmutable());
        }

        List<String> warnings() {
            List<String> out = new ArrayList<>();
            synchronized (events) {
                for (LogEvent e : events) {
                    if (e.getLevel() == Level.WARN) {
                        out.add(e.getMessage().getFormattedMessage());
                    }
                }
            }
            return out;
        }
    }

    /** Runs {@code body} while capturing DebeziumChangeEventCapture's log output. */
    private static CapturingAppender capturing(Runnable body) {
        Logger logger = (Logger) LogManager.getLogger(DebeziumChangeEventCapture.class);
        Level previous = logger.getLevel();
        CapturingAppender appender = new CapturingAppender();
        appender.start();
        Configurator.setLevel(DebeziumChangeEventCapture.class.getName(), Level.WARN);
        logger.addAppender(appender);
        try {
            body.run();
        } finally {
            logger.removeAppender(appender);
            appender.stop();
            Configurator.setLevel(DebeziumChangeEventCapture.class.getName(), previous);
        }
        return appender;
    }

    /** The properties a start builds: the user's keys, then the connector's defaults and warning. */
    private static CapturingAppender start(String binaryHandlingMode, String persistRawBytes) {
        return capturing(() -> {
            Properties props = new Properties();
            if (binaryHandlingMode != null) {
                props.setProperty(DebeziumChangeEventCapture.BINARY_HANDLING_MODE, binaryHandlingMode);
            }
            if (persistRawBytes != null) {
                props.setProperty(PERSIST_RAW_BYTES, persistRawBytes);
            }
            // The order the start uses: the mode is defaulted first, so the warning
            // judges the EFFECTIVE mode rather than the operator's absent key.
            DebeziumChangeEventCapture.ensureBinaryHandlingMode(props);
            DebeziumChangeEventCapture.warnIfPersistRawBytesHasNoEffect(props);
        });
    }

    private static List<String> warningsAbout(String binaryHandlingMode, String persistRawBytes) {
        List<String> all = start(binaryHandlingMode, persistRawBytes).warnings();
        List<String> matching = new ArrayList<>();
        for (String line : all) {
            if (line.contains(PERSIST_RAW_BYTES)) {
                matching.add(line);
            }
        }
        return matching;
    }

    @Test
    @DisplayName("persist.raw.bytes=true with the defaulted base64 mode warns, naming the key to set")
    public void rawBytesWithTheDefaultBase64ModeWarns() {
        List<String> warnings = warningsAbout(null, "true");

        assertEquals(1, warnings.size(), warnings.toString());
        String line = warnings.get(0);
        assertTrue(line.contains("NO EFFECT"), line);
        // The mode in force, and the one the flag needs.
        assertTrue(line.contains("base64"), "the warning names the effective mode: " + line);
        assertTrue(line.contains("bytes"), "the warning names the mode that makes the flag work: " + line);
    }

    @Test
    @DisplayName("an explicit hex mode warns too: it renders text, so there are no raw bytes left")
    public void rawBytesWithHexModeWarns() {
        assertEquals(1, warningsAbout("hex", "true").size());
    }

    @Test
    @DisplayName("persist.raw.bytes=true with binary.handling.mode=bytes does NOT warn")
    public void rawBytesWithBytesModeIsQuiet() {
        assertTrue(warningsAbout("bytes", "true").isEmpty(),
                "the flag takes effect in this combination, so there is nothing to report");
        assertTrue(warningsAbout("BYTES", "true").isEmpty(), "the mode is matched in any case");
        assertTrue(warningsAbout(" bytes ", "true").isEmpty(), "and after trimming");
    }

    @Test
    @DisplayName("persist.raw.bytes unset or false never warns, whatever the mode")
    public void rawBytesOffIsQuiet() {
        for (String mode : new String[]{null, "base64", "hex", "bytes"}) {
            assertTrue(warningsAbout(mode, null).isEmpty(), "unset, mode=" + mode);
            assertTrue(warningsAbout(mode, "false").isEmpty(), "false, mode=" + mode);
            assertTrue(warningsAbout(mode, "FALSE").isEmpty(), "FALSE, mode=" + mode);
        }
    }

    @Test
    @DisplayName("a null Properties is tolerated, so a caller cannot trip over the warning")
    public void nullPropertiesIsTolerated() {
        DebeziumChangeEventCapture.warnIfPersistRawBytesHasNoEffect(null);
    }

    @Test
    @DisplayName("the warning is a WARN and names both keys, so it is actionable from the log alone")
    public void warningNamesBothKeys() {
        List<String> warnings = warningsAbout(null, "true");
        assertEquals(1, warnings.size());
        String line = warnings.get(0);
        assertTrue(line.contains(DebeziumChangeEventCapture.BINARY_HANDLING_MODE), line);
        assertFalse(line.isEmpty());
    }
}
