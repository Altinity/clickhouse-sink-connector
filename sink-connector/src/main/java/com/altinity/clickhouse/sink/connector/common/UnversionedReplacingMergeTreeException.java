package com.altinity.clickhouse.sink.connector.common;

/**
 * Thrown when a ReplacingMergeTree target names no usable version column, for
 * example a bare {@code ReplacingMergeTree()} or an engine clause naming a
 * column the table does not have. The engine clause decides which row survives
 * a merge, and ALTER cannot change it, so no retry can succeed: the table must
 * be recreated. {@link ClickHouseErrorClassifier} lists this type as terminal,
 * so the batch is classified FATAL and stops the task instead of being retried
 * forever.
 *
 * <p>Before this type the refusal was a plain {@link IllegalStateException},
 * which carries no ClickHouse error code; the classifier therefore filed it
 * under {@code UNKNOWN} and its worker retried it indefinitely, filling the
 * handoff FIFO until the hard cap stopped the engine (spec 08.01 section 3.2,
 * spec 08.07 section 3.1).</p>
 *
 * <p>Extends {@link IllegalStateException} so every existing caller that
 * catches the old type keeps working unchanged.</p>
 */
public class UnversionedReplacingMergeTreeException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    public UnversionedReplacingMergeTreeException(String message) {
        super(message);
    }
}
