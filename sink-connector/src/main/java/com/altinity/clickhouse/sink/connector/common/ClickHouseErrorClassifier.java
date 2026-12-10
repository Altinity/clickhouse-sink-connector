package com.altinity.clickhouse.sink.connector.common;

import com.altinity.clickhouse.sink.connector.converters.DebeziumConverter;
import com.altinity.clickhouse.sink.connector.db.batch.MissingTargetColumnException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Classifies ClickHouse errors as retriable or fatal based on error codes
 * extracted from exception messages.
 *
 * Fatal errors are deterministic — retrying the same batch will never succeed
 * without external intervention (config change, schema fix, etc.).
 * The connector should stop the task on fatal errors instead of retrying
 * indefinitely, which blocks binlog advancement and causes silent data loss
 * across all tables.
 *
 * @see <a href="https://github.com/Altinity/clickhouse-sink-connector/issues/1310">Issue #1310</a>
 */
public class ClickHouseErrorClassifier {

    private static final Logger log = LogManager.getLogger(ClickHouseErrorClassifier.class);

    /**
     * Pattern to extract ClickHouse error codes from exception messages.
     * ClickHouse errors follow the format: "Code: NNN. DB::Exception: ..."
     */
    private static final Pattern ERROR_CODE_PATTERN = Pattern.compile("Code:\\s*(\\d+)");

    /**
     * ClickHouse error codes that are fatal — retrying will never succeed.
     *
     * Sources:
     * - https://github.com/ClickHouse/ClickHouse/blob/master/src/Common/ErrorCodes.cpp
     */
    private static final Set<Integer> FATAL_ERROR_CODES = new HashSet<>();

    static {
        // Authentication / authorization
        FATAL_ERROR_CODES.add(516);  // AUTHENTICATION_FAILED
        FATAL_ERROR_CODES.add(497);  // ACCESS_DENIED

        // Schema / type mismatches
        FATAL_ERROR_CODES.add(50);   // NUMBER_OF_COLUMNS_DOESNT_MATCH
        FATAL_ERROR_CODES.add(53);   // TYPE_MISMATCH
        FATAL_ERROR_CODES.add(60);   // UNKNOWN_TABLE
        FATAL_ERROR_CODES.add(81);   // UNKNOWN_DATABASE
        FATAL_ERROR_CODES.add(16);   // NO_SUCH_COLUMN_IN_TABLE

        // Configuration / resource limits (deterministic for a given batch)
        //
        // NOTE: 252 TOO_MANY_PARTS is deliberately NOT here. It is ClickHouse's
        // insert backpressure signal (active parts above parts_to_throw_insert)
        // and clears on its own as background merges catch up -- the SAME batch
        // succeeds on retry once the part count falls. Classifying it FATAL
        // stopped the whole connector (every table) on a transient, self-healing
        // condition and required a manual restart. It is left to the RETRIABLE
        // default so the batch is retried with backoff; offsets never advance
        // past an unwritten batch, so retrying is safe (no divergence).
        //
        // 241 MEMORY_LIMIT_EXCEEDED is NOT here either. The limit that trips is
        // the per-query / per-user / server memory budget under CONCURRENT load
        // (merges, other inserts, other queries); the same batch succeeds once
        // that pressure passes, so it is retried with backoff. The genuinely
        // deterministic case -- one batch larger than the budget -- shows up as
        // an unbounded, logged retry of one batch (lower buffer.max.records),
        // never as silence.
        FATAL_ERROR_CODES.add(396);  // TOO_MANY_PARTITIONS

        // Data format errors
        FATAL_ERROR_CODES.add(27);   // CANNOT_PARSE_TEXT
        FATAL_ERROR_CODES.add(33);   // CANNOT_READ_ALL_DATA
        FATAL_ERROR_CODES.add(69);   // ARGUMENT_OUT_OF_BOUND
        FATAL_ERROR_CODES.add(349);  // INVALID_PARTITION_VALUE
    }

    /**
     * Exception types that are terminal for the batch WHATEVER the message
     * says -- they are raised by the connector itself, not by ClickHouse, so
     * they carry no {@code Code: NNN} and code extraction alone would file
     * them under {@link ErrorCategory#UNKNOWN} and retry them forever.
     *
     * <p>{@link DebeziumConverter.ValueOutOfRangeException}: the value the
     * source holds cannot be stored under the current ClickHouse column type
     * (under {@code clamp.out.of.range=false}, spec 07.03 section 3.3).
     * Retrying the same batch can never succeed -- the value and
     * the column type are both unchanged on every attempt -- so it is FATAL
     * exactly like an unknown table: the worker rethrows with the batch
     * retained (no offset can pass its rows) and the Debezium thread turns the
     * dead worker into a loud engine stop (spec 03.01 section 3.3, spec 10.04).
     * Before this rule the batch was retried with backoff indefinitely: the
     * unit stayed outstanding, every DDL drain waited on it, and nothing was
     * ever acknowledged again. Remedy: widen the column, or return to the
     * default {@code clamp.out.of.range=true}.</p>
     *
     * <p>Matched against the exception and every {@code getCause()} down to
     * the root, BEFORE any error code is extracted (spec 10.01 section 3.1).</p>
     */
    // Spec 08.06 section 6.5: a bare-engine DELETE refusal can never succeed, so it is terminal
    // like a value out of range. Without this it was classified UNKNOWN and retried forever.
    // Spec 08.07 section 3.6: so is a proven-missing target table. Its error code is absent
    // (the throw carries none), so without this entry it classified UNKNOWN and the engine
    // restarted into the same wall until the handoff hard cap stopped it.
    // Spec 08.01 section 3.2: a ReplacingMergeTree with no usable version column can never be
    // versioned correctly, and the engine clause decides that, so the refusal is terminal like the
    // bare-engine DELETE refusal. Before this entry it was a plain IllegalStateException: no error
    // code, so it classified UNKNOWN and its worker retried forever.
    // Spec 08.04 section 3.3: so is a source column the ClickHouse table cannot store (absent
    // with schema evolution off, or refused by every automatic remediation). Only a positive
    // catalog answer raises it; a probe that could not answer raises the retriable
    // StaleSchemaCacheException instead, so a metadata outage keeps its retries.
    static final Set<Class<? extends Throwable>> TERMINAL_EXCEPTION_TYPES = Set.of(
            DebeziumConverter.ValueOutOfRangeException.class,
            BareReplacingMergeTreeDeleteRefusedException.class,
            UnversionedReplacingMergeTreeException.class,
            MissingTargetTableException.class,
            MissingTargetColumnException.class);

    public enum ErrorCategory {
        /** Error is transient — retry may succeed (network, timeout, etc.) */
        RETRIABLE,
        /** Error is deterministic — retry will never succeed without intervention */
        FATAL,
        /** Could not determine error category — treat as retriable for safety */
        UNKNOWN
    }

    /**
     * Classify an exception: a {@link #TERMINAL_EXCEPTION_TYPES terminal
     * exception type} anywhere in the cause chain is FATAL regardless of any
     * error code; otherwise by the ClickHouse error code in its message chain.
     *
     * @param e the exception to classify
     * @return the error category
     */
    public static ErrorCategory classify(Exception e) {
        if (e == null) {
            return ErrorCategory.UNKNOWN;
        }

        if (hasTerminalCause(e)) {
            return ErrorCategory.FATAL;
        }

        int errorCode = extractErrorCode(e);
        if (errorCode < 0) {
            // Could not parse error code — treat as retriable to avoid
            // stopping on unexpected exception formats
            return ErrorCategory.UNKNOWN;
        }

        if (FATAL_ERROR_CODES.contains(errorCode)) {
            return ErrorCategory.FATAL;
        }

        return ErrorCategory.RETRIABLE;
    }

    /**
     * Whether the exception or any of its causes (down to the root) is one of
     * the {@link #TERMINAL_EXCEPTION_TYPES}.
     *
     * @param e the exception
     * @return true when a terminal exception type is in the cause chain
     */
    static boolean hasTerminalCause(Throwable e) {
        for (Throwable current = e; current != null; current = current.getCause()) {
            for (Class<? extends Throwable> terminal : TERMINAL_EXCEPTION_TYPES) {
                if (terminal.isInstance(current)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Extract the ClickHouse error code from an exception's message chain.
     * Checks both the exception message and its cause chain.
     *
     * @param e the exception
     * @return the error code, or -1 if not found
     */
    public static int extractErrorCode(Exception e) {
        // Check the exception and its cause chain
        Throwable current = e;
        while (current != null) {
            String message = current.getMessage();
            if (message != null) {
                Matcher matcher = ERROR_CODE_PATTERN.matcher(message);
                if (matcher.find()) {
                    try {
                        return Integer.parseInt(matcher.group(1));
                    } catch (NumberFormatException nfe) {
                        // Should not happen given the regex, but be safe
                    }
                }
            }
            current = current.getCause();
        }
        return -1;
    }

    /**
     * Check if a given ClickHouse error code is classified as fatal.
     *
     * @param errorCode the ClickHouse error code
     * @return true if the error is fatal
     */
    public static boolean isFatal(int errorCode) {
        return FATAL_ERROR_CODES.contains(errorCode);
    }
}
