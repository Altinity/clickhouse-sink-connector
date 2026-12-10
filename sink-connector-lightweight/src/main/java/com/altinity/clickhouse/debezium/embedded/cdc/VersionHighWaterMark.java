package com.altinity.clickhouse.debezium.embedded.cdc;

import com.altinity.clickhouse.debezium.embedded.ddl.DdlCaptureFilter;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import com.altinity.clickhouse.sink.connector.common.SnowFlakeId;
import com.altinity.clickhouse.sink.connector.common.Utils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Durable high-water mark of the {@code _version} values this connector has handed
 * to the writers, kept in {@value #TABLE_NAME} next to the offset table (spec 09.03
 * section 3.4), and the source of the version floor a new run is seeded with
 * (spec 02.02 section 3.5).
 *
 * <p><b>Why it exists.</b> The version sequence's floor ({@code sequenceMaxSourceTs})
 * is a process-local static. Without a seed a restart put it back at {@code 0}, so
 * the first rows of the new run were versioned in their own source second -- on a
 * lagging source, BELOW the second the previous run had been clamped to -- and rows
 * the previous run had written for the same keys kept winning under {@code FINAL}.
 * Seeding the floor from a value at or above every version the previous run
 * assigned closes that window regardless of lag, seeds or clock skew
 * ({@code Replication.VersionFloor.restart_boundary}).</p>
 *
 * <p><b>Write-ahead horizon.</b> {@link #cover(long)} is called on the dispatch
 * thread for every version assigned to a row, BEFORE the row is handed off. It
 * keeps a persisted horizon {@code H} with the invariant "every version ever handed
 * off is {@code <= H}": when a version exceeds the horizon, the horizon is moved
 * {@value #HORIZON_HEADROOM_MS} ms of source time ahead of it and written
 * synchronously; otherwise nothing is written. Under load that is one tiny insert
 * per ~5 s of source time; on an idle source, none. The mark is written ahead of
 * handoff rather than on acknowledgement because a unit a worker has already
 * written can still be parked behind an older unacknowledged sequence (spec 09.01):
 * its rows are in ClickHouse before any acknowledgement exists, so an
 * acknowledgement-time mark would not cover them. A horizon that cannot be made
 * durable fails the batch loudly rather than handing off rows the next start could
 * not order. Moves are reported at INFO once per {@value #HORIZON_LOG_INTERVAL_MS} ms
 * (the first at once) and at DEBUG individually; the horizon is a monotonic counter
 * and a line per move said nothing new.</p>
 *
 * <p><b>Startup without a mark.</b> On the first start after an upgrade (or on a
 * ClickHouse replica that never saw this connector) there is no mark row.
 * {@link #seedFloor()} then seeds the floor from the <b>connector clock</b> plus
 * {@value #CLOCK_SEED_HEADROOM_MS} ms (spec 02.02 section 3.5 (2)). Every version
 * a previous run assigned decodes to an instant of the past -- a source statement
 * time, an envelope time or a heartbeat-pinned connector clock, each at most one
 * second of counter carry above its wall-clock instant -- so a floor a few seconds
 * past the present is at or above all of them; a too-high floor only delays the
 * source clock catching up, a too-low one is the defect, so the higher choice is
 * the safe one. The seed is a function of the mark table and the clock ONLY: it
 * never reads a target table. The previous design read {@code max(_version)} over
 * every replicated table instead; on a production replica that was thousands of
 * full-column scans of 30-billion-row tables per hour, re-run by every engine
 * retry on the event thread, and it stalled replication (Invariant I14, spec
 * 10.06).</p>
 */
public final class VersionHighWaterMark {

    private static final Logger log = LogManager.getLogger(VersionHighWaterMark.class);

    /** The table, created in the offset database. */
    static final String TABLE_NAME = "replica_version_high_water";

    /** Multiplier of the shipped version formula ({@code ts_ms * 1_000_000 + counter}). */
    static final long VERSION_MULTIPLIER = 1_000_000L;

    /** How far ahead (source-time ms) the persisted horizon is moved when exceeded. */
    static final long HORIZON_HEADROOM_MS = 5_000L;

    /** A decoded floor before this instant (2015-01-01T00:00:00Z) is not this connector's. */
    static final long PLAUSIBLE_FLOOR_MIN_MS = 1_420_070_400_000L;

    /** A decoded floor more than this far past the connector clock is not a timestamp. */
    static final long PLAUSIBLE_FUTURE_MS = 24L * 60 * 60 * 1000;

    /**
     * How far past the connector clock a decoded floor is still taken for a clock step
     * and seeded as is (FM-02.02-4). Beyond it the value is not a sequence-domain
     * timestamp: either a snowflake-domain mark (spec 02.02 section 3.5.1) -- in 2026
     * a snowflake value decodes about seven years ahead as a sequence value, and the
     * gap grows each year -- or a sentinel.
     */
    static final long MAX_FUTURE_MARK_MS = 365L * 24 * 60 * 60 * 1000;

    /** Attempts and delay for persisting the horizon before failing loudly. */
    static final int DEFAULT_WRITE_ATTEMPTS = 30;
    static final long DEFAULT_WRITE_RETRY_MS = 2_000L;

    /**
     * Wall-clock spacing of the INFO line that reports horizon moves (spec 09.03
     * section 3.4, "Logging"). The horizon moves once per ~5 s of source time under
     * load and once per heartbeat on an idle source; one line per move was 9-17
     * thousand INFO lines a day per connector, each reporting a monotonic counter.
     * The first move of a run is reported at once; after that one INFO summary per
     * this interval while the horizon keeps moving, and every move at DEBUG.
     */
    static final long HORIZON_LOG_INTERVAL_MS = 300_000L;

    /**
     * Head-room (ms) added to the connector clock when a start has no mark row to
     * seed from: covers the up-to-one-second counter carry of the shipped formula
     * (spec 02.01 section 3.3) and ordinary clock skew between the source host and
     * the connector host. Same magnitude as {@link #HORIZON_HEADROOM_MS}.
     */
    static final long CLOCK_SEED_HEADROOM_MS = HORIZON_HEADROOM_MS;

    private static final Pattern LITERAL_DATABASE_NAME = Pattern.compile("[A-Za-z0-9_$]+");

    private final Supplier<Connection> connections;
    private final String offsetTable;
    private final LongSupplier clock;
    private final int writeAttempts;
    private final long writeRetryMs;

    /**
     * The database the mark table lives in: the qualifier of the configured offset
     * table name, or -- for an unqualified name -- the database the ClickHouse
     * connection is current in (resolved once, lazily). Never guessed.
     */
    private volatile String database;

    /**
     * Guards the mutable state below. A {@link java.util.concurrent.locks.ReentrantLock}
     * rather than {@code synchronized} so that the retry delay in {@link #cover} can be
     * taken OUTSIDE it: {@code cover} runs on the dispatch thread, and holding the same
     * monitor across a {@link Thread#sleep} blocked {@link #load} and {@link #seedFloor}
     * -- and so a re-setup after an engine retry -- for the whole retry budget.
     */
    private final java.util.concurrent.locks.ReentrantLock lock =
            new java.util.concurrent.locks.ReentrantLock();

    /** The horizon in force: every version handed off so far is {@code <= horizon}. */
    private long horizon = 0L;

    /** Connector-clock instant of the last INFO horizon line; {@code 0} before the first move. */
    private long lastHorizonLineMs = 0L;

    /** Horizon moves since the last INFO horizon line (reported by the next one). */
    private long horizonMovesSinceLine = 0L;

    VersionHighWaterMark(Supplier<Connection> connections, String offsetTable, LongSupplier clock,
                         int writeAttempts, long writeRetryMs) {
        if (offsetTable == null || offsetTable.isBlank()) {
            throw new IllegalArgumentException("the offset table name is required to place the "
                    + TABLE_NAME + " table next to it");
        }
        this.connections = connections;
        this.offsetTable = offsetTable.replace("\"", "").replace("`", "");
        int dot = this.offsetTable.indexOf('.');
        // An unqualified name is resolved against the connection's current database
        // when it is first needed. It is NOT defaulted to "system": that database is
        // read-only in ClickHouse, so the CREATE failed and the start was refused with
        // a message that named neither the property nor the required form.
        this.database = dot > 0 ? this.offsetTable.substring(0, dot) : null;
        this.clock = clock;
        this.writeAttempts = writeAttempts;
        this.writeRetryMs = writeRetryMs;
    }

    /**
     * The mark for the connector whose offset table is {@code offsetTable}
     * ({@code offset.storage.jdbc.table.name}, e.g. {@code db.replica_source_info}).
     *
     * @param connections supplies the ClickHouse connection to use for each statement.
     * @param offsetTable the offset table name; a {@code database.table} form is
     *                    preferred, an unqualified one is resolved against the
     *                    connection's current database.
     * @return the mark, with production retry settings.
     */
    static VersionHighWaterMark forOffsetTable(Supplier<Connection> connections, String offsetTable) {
        return new VersionHighWaterMark(connections, offsetTable, System::currentTimeMillis,
                DEFAULT_WRITE_ATTEMPTS, DEFAULT_WRITE_RETRY_MS);
    }

    /**
     * The database holding the mark table.
     *
     * @return the qualifier of the offset table name, or the connection's current
     *         database when the name is unqualified.
     * @throws IllegalStateException when an unqualified name cannot be resolved to a
     *                               writable database; the message names the property.
     */
    String database() {
        if (database != null) {
            return database;
        }
        String current;
        try {
            current = currentDatabase();
        } catch (SQLException e) {
            throw unresolved(e.toString());
        }
        if (current == null || current.isBlank() || "system".equalsIgnoreCase(current)) {
            throw unresolved("the connection's current database is " + current);
        }
        database = current;
        return database;
    }

    /**
     * Reads {@code currentDatabase()} on the supplied connection: the database an
     * unqualified table name in a statement resolves against, which is exactly the
     * rule Debezium's JDBC offset store applies (it interpolates the configured name
     * into its statement unchanged).
     */
    private String currentDatabase() throws SQLException {
        try (PreparedStatement ps = connection().prepareStatement("SELECT currentDatabase()");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private IllegalStateException unresolved(String detail) {
        return new IllegalStateException("The version high-water table needs a writable database: the "
                + "offset table name '" + offsetTable + "' carries no database qualifier and ClickHouse "
                + "cannot resolve one (" + detail + "). Set "
                + "offset.storage.jdbc.table.name in the database.table form, for example "
                + "'altinity_sink_connector.replica_source_info'.");
    }

    String qualifiedTableName() {
        return "`" + database() + "`.`" + TABLE_NAME + "`";
    }

    /** The persisted horizon in force ({@code 0} before {@link #load} / the first write). */
    long horizon() {
        lock.lock();
        try {
            return horizon;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Creates the table if it does not exist (spec 09.03 section 3.4).
     *
     * @throws SQLException if ClickHouse rejects the statement.
     */
    void ensureTable() throws SQLException {
        String ddl = "CREATE TABLE IF NOT EXISTS " + qualifiedTableName()
                + " (`offset_table` String, `high_water_version` UInt64,"
                + " `updated_at` DateTime64(3) DEFAULT now64(3))"
                + " ENGINE = ReplacingMergeTree(high_water_version) ORDER BY offset_table";
        try (PreparedStatement ps = connection().prepareStatement(ddl)) {
            ps.execute();
        }
        log.info("Version high-water table {} is in place for offset table {}", qualifiedTableName(),
                offsetTable);
    }

    /**
     * Reads the highest persisted mark for this connector and makes it the horizon in
     * force.
     *
     * @return the persisted high-water version, or {@code 0} when there is none.
     * @throws SQLException if the read fails.
     */
    long load() throws SQLException {
        // I14-scan-allowed: the connector-owned mark table (spec 09.03 section 3.4),
        // one row per ~5 s of source time, filtered on its ORDER BY key.
        // The statement runs OUTSIDE the lock: load() is called at a start and from
        // seedFloor(), and holding the lock across a round trip would block cover().
        String sql = "SELECT max(`high_water_version`) FROM " + qualifiedTableName()
                + " WHERE `offset_table` = ?";
        long persisted = 0L;
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, offsetTable);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    persisted = readUInt64(rs.getString(1));
                }
            }
        }
        // The statement above runs OUTSIDE the lock: load() is called at a start and from
        // seedFloor(), and holding the lock across a round trip would block cover().
        // The field update is under the lock and monotonic: a cover() that made a higher
        // horizon durable while this read was in flight must not be lowered by a value this
        // load() read before that write landed.
        if (persisted > 0L) {
            lock.lock();
            try {
                if (persisted > horizon) {
                    horizon = persisted;
                }
            } finally {
                lock.unlock();
            }
        }
        return persisted;
    }

    /**
     * Makes sure a durable horizon at or above {@code version} exists BEFORE the
     * caller hands the row carrying it to the writers.
     *
     * @param version the sequence-domain version just assigned to a row.
     * @throws IllegalStateException if the horizon had to move and could not be
     *                               persisted after every attempt; the caller must
     *                               not hand the row off.
     */
    void cover(long version) {
        lock.lock();
        try {
            if (version <= horizon) {
                return;
            }
        } finally {
            lock.unlock();
        }
        long next = version + HORIZON_HEADROOM_MS * VERSION_MULTIPLIER;
        SQLException last = null;
        for (int attempt = 1; attempt <= writeAttempts; attempt++) {
            // The monitor is taken for the check-and-commit of the horizon only, never
            // across the persist or the delay: the INSERT is a network round trip and the
            // delay between attempts is up to DEFAULT_WRITE_RETRY_MS, so holding either
            // under the lock stalled every other reader of this mark (load, seedFloor, a
            // re-setup after an engine retry) for the whole retry budget.
            lock.lock();
            try {
                if (horizon >= next) {
                    // Another caller made a horizon at or above this one durable while
                    // this one was retrying: its write already covers this version.
                    return;
                }
            } finally {
                lock.unlock();
            }
            try {
                persist(next);
                lock.lock();
                try {
                    if (next > horizon) {
                        horizon = next;
                        logHorizonMove(next);
                    }
                } finally {
                    lock.unlock();
                }
                return;
            } catch (SQLException e) {
                last = e;
                log.error("Could not persist the version high-water horizon {} to {} (attempt {}/{}); "
                        + "rows are held back until it is durable", next, qualifiedTableName(), attempt,
                        writeAttempts, e);
                if (attempt < writeAttempts && writeRetryMs > 0) {
                    try {
                        Thread.sleep(writeRetryMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        throw new IllegalStateException("The version high-water horizon " + next + " could not be "
                + "persisted to " + qualifiedTableName() + " after " + writeAttempts + " attempts; "
                + "refusing to hand off rows whose versions the next start could not order above. "
                + "Restore ClickHouse write access to the offset database and restart.", last);
    }

    /**
     * Reports a persisted horizon move: the first move of a run at INFO at once,
     * then one INFO summary per {@link #HORIZON_LOG_INTERVAL_MS} of the connector
     * clock carrying the number of moves since the previous line, and every move
     * at DEBUG (spec 09.03 section 3.4, "Logging"; the paced form of spec 01.05
     * section 3.4 item 6). Called under the {@link #cover} monitor.
     *
     * @param next the horizon just made durable.
     */
    private void logHorizonMove(long next) {
        horizonMovesSinceLine++;
        long now = clock.getAsLong();
        if (now < lastHorizonLineMs) {
            // The connector clock stepped back: measure the next interval from here
            // rather than waiting for it to pass the old instant again.
            lastHorizonLineMs = now;
        }
        if (lastHorizonLineMs != 0L && now - lastHorizonLineMs < HORIZON_LOG_INTERVAL_MS) {
            log.debug("Version high-water horizon moved to {} (floor slot {} ms) for offset table {}",
                    next, sequenceFloor(next), offsetTable);
            return;
        }
        if (lastHorizonLineMs == 0L) {
            log.info("Version high-water horizon moved to {} (floor slot {} ms) for offset table {}; "
                    + "further moves are logged at DEBUG, with one INFO summary per {} s while the "
                    + "horizon keeps moving", next, sequenceFloor(next), offsetTable,
                    HORIZON_LOG_INTERVAL_MS / 1000);
        } else {
            log.info("Version high-water horizon moved to {} (floor slot {} ms) for offset table {}: "
                    + "{} move(s) in the {} s since the previous line", next, sequenceFloor(next),
                    offsetTable, horizonMovesSinceLine, (now - lastHorizonLineMs) / 1000);
        }
        lastHorizonLineMs = now;
        horizonMovesSinceLine = 0L;
    }

    private void persist(long value) throws SQLException {
        String sql = "INSERT INTO " + qualifiedTableName()
                + " (`offset_table`, `high_water_version`) VALUES (?, ?)";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, offsetTable);
            ps.setLong(2, value);
            ps.execute();
        }
    }

    /**
     * The floor a start is seeded with, and where it came from (spec 02.02 section 3.5 (2)).
     */
    static final class Seed {
        /** The floor in ms: every first delivery of the run is versioned at least {@code floorMs * 1e6 + 1}. */
        final long floorMs;
        /** {@code true} when the floor came from a persisted mark, {@code false} when from the clock. */
        final boolean fromMark;
        /** Human-readable origin for the startup log line. */
        final String source;

        Seed(long floorMs, boolean fromMark, String source) {
            this.floorMs = floorMs;
            this.fromMark = fromMark;
            this.source = source;
        }
    }

    /**
     * The seed for this start: {@code floorDiv(V_max, 1e6) + 1} when a mark row decodes
     * to a timestamp no more than {@value #MAX_FUTURE_MARK_MS} ms past the connector
     * clock (a mark ahead of the clock after a clock step is still the seed: the floor
     * never drops below rows already written, FM-02.02-4); the snowflake decoding of
     * a mark in the snowflake domain, which also becomes the sequence's version floor
     * (spec 02.02 section 3.5.1); otherwise the connector clock plus
     * {@value #CLOCK_SEED_HEADROOM_MS} ms.
     *
     * <p>Exactly two statements are issued, both against {@value #TABLE_NAME}:
     * {@link #ensureTable()} and {@link #load()}. No target table is read -- a
     * connector's bookkeeping must never depend on a scan of the data it replicates
     * (Invariant I14, spec 10.06): such a scan is unbounded in the size of the
     * targets, it ran on the event thread ahead of the first delivery, and an engine
     * retry re-ran it, so one poison event turned it into a permanent load on the
     * ClickHouse side while replication stood still.</p>
     *
     * @return the seed; never {@code null}.
     * @throws SQLException if the mark table cannot be created or read.
     */
    Seed seedFloor() throws SQLException {
        // A start-time operation, so it may hold the lock across its two statements: no
        // row is being dispatched yet. It takes the same lock as cover() so a re-setup
        // after an engine retry cannot interleave with a horizon move.
        lock.lock();
        try {
            return seedFloorLocked();
        } finally {
            lock.unlock();
        }
    }

    private Seed seedFloorLocked() throws SQLException {
        ensureTable();
        long persisted = load();
        long now = clock.getAsLong();
        if (persisted > 0) {
            long candidate = sequenceFloor(persisted);
            if (isPlausibleFloor(candidate, now)) {
                return new Seed(candidate, true, "the persisted high-water version " + persisted);
            }
            if (candidate >= PLAUSIBLE_FLOOR_MIN_MS && candidate <= now + MAX_FUTURE_MARK_MS) {
                // A clock step: the previous run versioned rows (and moved the horizon)
                // ahead of this clock. Those rows are in ClickHouse at or below the
                // mark, so a lower floor would leave them winning under FINAL; a
                // too-high floor only clamps the first rows until the source clock
                // catches up (FM-02.02-4, spec 02.02 section 3.5 (2)).
                log.error("The persisted high-water version {} in {} decodes to floor {} ms, {} ms ahead of "
                        + "the connector clock (a clock step on the source or connector host). Seeding the "
                        + "floor from it anyway: rows are clamped to it until the source clock passes it, "
                        + "which keeps every row already written below the new run. Check NTP on both hosts.",
                        persisted, qualifiedTableName(), candidate, candidate - now);
                return new Seed(candidate, true, "the persisted high-water version " + persisted
                        + " (" + (candidate - now) + " ms ahead of the connector clock)");
            }
            long snowflakeFloor = SnowFlakeId.floorAbove(persisted);
            if (candidate > now + MAX_FUTURE_MARK_MS && isPlausibleFloor(snowflakeFloor, now)) {
                // The mark lies in the snowflake domain: the previous run carried rows
                // without a GTID above GTID versions and covered them (spec 02.02
                // section 3.5.1). Decoded as a sequence value it is years ahead, and
                // seeding that as a millisecond floor would push every GTID version
                // years ahead in turn. Seed the millisecond floor from its snowflake
                // decoding (above every GTID version it covers) and hand the mark
                // itself to the sequence as a version floor (above every row).
                VersionSequencer.raiseSeededVersionFloor(persisted);
                log.warn("The persisted high-water version {} in {} lies in the snowflake (GTID) version "
                        + "domain; seeding the floor to {} ms from its snowflake timestamp and versioning "
                        + "every first delivery above {} (spec 02.02 section 3.5.1)", persisted,
                        qualifiedTableName(), snowflakeFloor, persisted);
                return new Seed(snowflakeFloor, true, "the persisted high-water version " + persisted
                        + " (snowflake domain)");
            }
            log.error("The persisted high-water version {} in {} decodes to floor {} ms, which is "
                    + "not a plausible timestamp; ignoring it and seeding from the connector clock",
                    persisted, qualifiedTableName(), candidate);
        }
        return new Seed(now + CLOCK_SEED_HEADROOM_MS, false, "the connector clock + "
                + CLOCK_SEED_HEADROOM_MS + " ms (no usable row in " + qualifiedTableName() + ")");
    }

    /**
     * The ClickHouse databases the connector writes to, as the primary-key backfill
     * resume needs them (spec 06.09 section 3.3.2): the literal entries of
     * {@code database.include.list}, mapped through
     * {@code clickhouse.database.override.map} and the common database prefix. A
     * pattern entry cannot be resolved without guessing and yields an empty list.
     *
     * @param props  the Debezium properties.
     * @param config the connector configuration.
     * @return the target database names, possibly empty.
     */
    static List<String> targetDatabases(Properties props, ClickHouseSinkConnectorConfig config) {
        String include = props == null ? null : props.getProperty(DdlCaptureFilter.DATABASE_INCLUDE_LIST);
        if (include == null || include.trim().isEmpty()) {
            log.warn("database.include.list is not set; the ClickHouse target databases cannot be "
                    + "resolved from it");
            return Collections.emptyList();
        }
        Map<String, String> overrides = null;
        String overrideConfig = config == null ? null : config.getString(
                ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATABASE_OVERRIDE_MAP.toString());
        if (overrideConfig != null && !overrideConfig.trim().isEmpty()) {
            try {
                overrides = Utils.parseSourceToDestinationDatabaseMap(overrideConfig);
            } catch (Exception e) {
                log.error("Invalid {} while resolving the ClickHouse target databases",
                        ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATABASE_OVERRIDE_MAP, e);
            }
        }
        String prefix = config == null ? null : config.getString(
                ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_COMMON_DATABASE_PREFIX.toString());
        List<String> out = new ArrayList<>();
        for (String entry : include.split(",")) {
            String name = entry.trim();
            if (name.isEmpty()) {
                continue;
            }
            if (!LITERAL_DATABASE_NAME.matcher(name).matches()) {
                log.warn("database.include.list entry '{}' is a pattern, not a literal database name; "
                        + "its ClickHouse target databases cannot be resolved without guessing", name);
                return Collections.emptyList();
            }
            String target = name;
            if (overrides != null && overrides.containsKey(name)) {
                target = overrides.get(name);
            }
            target = Utils.applyDatabasePrefix(target, prefix);
            if (!out.contains(target)) {
                out.add(target);
            }
        }
        return out;
    }

    /**
     * The floor slot strictly above a sequence-domain version: {@code floorDiv(v, 1e6) + 1}.
     *
     * @param version a version in the {@code ts_ms * 1_000_000 + counter} domain.
     * @return the first whole millisecond whose versions all exceed {@code version}.
     */
    static long sequenceFloor(long version) {
        return Math.floorDiv(version, VERSION_MULTIPLIER) + 1;
    }

    /**
     * Whether a floor (ms) is a credible timestamp for this connector: not before
     * {@link #PLAUSIBLE_FLOOR_MIN_MS} and not more than {@link #PLAUSIBLE_FUTURE_MS}
     * past the connector clock.
     */
    static boolean isPlausibleFloor(long floorMs, long nowMs) {
        return floorMs >= PLAUSIBLE_FLOOR_MIN_MS && floorMs <= nowMs + PLAUSIBLE_FUTURE_MS;
    }

    /** A UInt64 read as text; values above {@code Long.MAX_VALUE} (sentinels) map to it. */
    private static long readUInt64(String raw) {
        if (raw == null || raw.isEmpty()) {
            return 0L;
        }
        BigInteger value = new BigInteger(raw.trim());
        if (value.signum() <= 0) {
            return 0L;
        }
        return value.bitLength() > 63 ? Long.MAX_VALUE : value.longValue();
    }

    private Connection connection() throws SQLException {
        Connection conn = connections.get();
        if (conn == null) {
            // The table name is deliberately NOT resolved here: for an unqualified offset
            // table that resolution reads currentDatabase() through this very method, so
            // naming the table in the failure would recurse until the stack ran out --
            // and it would replace the actionable "no connection" cause with a
            // StackOverflowError. The caller's statement text carries the table name.
            throw new SQLException("no ClickHouse connection is available for the " + TABLE_NAME
                    + " table of offset table " + offsetTable);
        }
        return conn;
    }
}
