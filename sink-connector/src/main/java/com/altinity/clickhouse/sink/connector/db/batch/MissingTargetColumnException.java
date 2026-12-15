package com.altinity.clickhouse.sink.connector.db.batch;

/**
 * Raised when the incoming record carries a source column that the ClickHouse
 * table cannot store, and every automatic remedy has been exhausted: the
 * column is absent and the connector is not permitted to add it
 * ({@code schema.evolution=false}) or the attempt to add it did not produce a
 * writable column, or the column is {@code MATERIALIZED} and converting it to
 * {@code DEFAULT} was refused.
 *
 * <p>The column is never {@code ALIAS} (nothing stored, nothing to diverge).
 * Writing the row without it would succeed with matching row counts while the
 * value the source holds is lost -- the exact shape of divergence that only a
 * value-level checksum finds. Failing the batch keeps the offset from advancing
 * past the row until the replica can store it, and names the column and the
 * remedy so the operator can act.</p>
 *
 * <p><b>This is a terminal failure.</b> The condition is deterministic: the
 * source column and the ClickHouse definition are both unchanged on every
 * attempt, so retrying the same batch can never succeed without a human
 * changing one of them. It is registered in
 * {@code ClickHouseErrorClassifier.TERMINAL_EXCEPTION_TYPES}, mirroring
 * {@code MissingTargetTableException}, so {@code classify} answers
 * {@code FATAL} even though the throw carries no ClickHouse error code --
 * without that registration it classified {@code UNKNOWN} and its worker
 * retried it forever. Raising it therefore requires POSITIVE evidence of
 * absence: the catalog answered with no row, or a remediation failed
 * deterministically. A catalog probe that threw is an unknown outcome and must
 * surface as the retriable {@link StaleSchemaCacheException} instead (spec
 * 08.04 section 3.1).</p>
 *
 * <p>Unchecked so it propagates through the batch path without widening
 * signatures, like {@link StaleSchemaCacheException}.</p>
 */
public class MissingTargetColumnException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * @param message description naming the database, table, column and the
     *                configuration or remediation that governs it.
     */
    public MissingTargetColumnException(String message) {
        super(message);
    }

    /**
     * @param message description naming the database, table, column and the
     *                remediation that failed.
     * @param cause   the deterministic failure behind the remediation (for
     *                example the server's refusal of the {@code ALTER}), kept
     *                so the operator sees the ClickHouse error that explains
     *                it.
     */
    public MissingTargetColumnException(String message, Throwable cause) {
        super(message, cause);
    }
}
