package com.altinity.clickhouse.sink.connector.metadata;

import com.altinity.clickhouse.sink.connector.model.ClickHouseStruct;
import com.altinity.clickhouse.sink.connector.model.KafkaMetaData;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.connect.data.Field;
import org.apache.kafka.connect.data.Struct;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;

/**
 * The TableMetaDataWriter class performs operations related to adding metadata
 * to ClickHouse tables. This includes adding Kafka metadata columns and raw
 * data to the prepared statements used for writing to ClickHouse.
 */
public class TableMetaDataWriter {

    /**
     * Renders the Kafka {@code _timestamp} value as the epoch second ClickHouse reads as an instant.
     *
     * <p>The {@code _timestamp} column is {@code Nullable(DateTime)} (doc/Kafka_metadata.md), which
     * declares no zone, so a quoted string is parsed in the COLUMN's zone or, with none declared, the
     * SERVER's ({@code ClickHouseAutoCreateTable}: "a quoted string is parsed in the column's zone ...
     * The numeric epoch is the same instant in every zone"). Rendering wall-clock text in the
     * CONFIGURED zone therefore stored a value five hours off whenever the configured zone differed
     * from the server's, and a DST fall-back fold made the text non-injective (two Kafka timestamps,
     * one stored instant). Epoch text is not an option either: {@code DateTime} rejects it and stores
     * NULL (Spec 07.03 section 3.1.4, measured). The numeric epoch second is exact in every zone and is
     * what {@code toDateTime(<seconds>)} does on the history path (Spec 07.03 section 3.1.9).
     *
     * <p>The sub-second part is dropped: the column is second-precision, and {@code _timestamp_ms}
     * carries the full value.
     *
     * @param epochMillis the record timestamp, epoch milliseconds
     * @return the epoch second, truncated toward the earlier instant
     */
    public static long kafkaTimestampEpochSecond(long epochMillis) {
        // floorDiv, not /: a pre-epoch millisecond truncates toward zero and would name a LATER
        // instant for a negative value (-1 ms is 1969-12-31 23:59:59.999, i.e. second -1).
        return Math.floorDiv(epochMillis, 1000L);
    }

    /**
     * Renders the Kafka {@code _timestamp} value as {@code yyyy-MM-dd HH:mm:ss} wall-clock text
     * in {@code serverTimeZone}.
     *
     * <p><b>Retained for binary / source compatibility only.</b> Production does not call this:
     * the connector binds {@code _timestamp} with {@link #kafkaTimestampEpochSecond(long)}
     * (see the comment on that method). Wall-clock text is ambiguous in two ways a numeric epoch
     * is not: {@code Nullable(DateTime)} declares no zone, so the text is parsed in the COLUMN's
     * zone or the server's rather than the zone it was rendered in, and a DST fall-back fold
     * renders two distinct instants to the same string. Do not introduce new callers.</p>
     *
     * @param epochMillis    the record timestamp, epoch milliseconds
     * @param serverTimeZone the zone the text is rendered in (required, not null)
     * @return the wall-clock text in {@code serverTimeZone}
     * @deprecated use {@link #kafkaTimestampEpochSecond(long)}; this method exists only so
     *         external callers of the shipped artifact keep compiling.
     */
    @Deprecated
    public static String kafkaTimestampText(long epochMillis, ZoneId serverTimeZone) {
        java.time.LocalDateTime date = java.time.LocalDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(epochMillis),
                java.util.Objects.requireNonNull(serverTimeZone, "serverTimeZone"));
        return date.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    /**
     * Adds Kafka metadata columns to the prepared statement.
     * <p>
     * This method checks the column name and adds the appropriate Kafka
     * metadata to the prepared statement, including offset, topic, partition,
     * timestamp, key, server ID, binlog file, and other related information.
     * </p>
     *
     * @param colName the column name to add to the prepared statement.
     * @param record the ClickHouseStruct containing the record data.
     * @param index the index of the parameter to be set in the prepared statement.
     * @param ps the PreparedStatement object to which the values will be set.
     * @return true if the column was updated, false otherwise.
     * @throws SQLException if an SQL error occurs while setting the value.
     */
    public static boolean addKafkaMetaData(String colName, ClickHouseStruct record, int index, PreparedStatement ps)
            throws SQLException {
        boolean columnUpdated = true;

        // Set Kafka metadata columns
        if (colName.equalsIgnoreCase(KafkaMetaData.OFFSET.getColumn())) {
            ps.setLong(index, record.getKafkaOffset());
        } else if (colName.equalsIgnoreCase(KafkaMetaData.TOPIC.getColumn())) {
            ps.setString(index, record.getTopic());
        } else if (colName.equalsIgnoreCase(KafkaMetaData.PARTITION.getColumn())) {
            // Nullable(Integer) -> Nullable(UInt64); a null partition is bound as
            // SQL NULL, not unboxed (setInt(int, Integer) throws an NPE on null).
            if (record.getKafkaPartition() == null) {
                ps.setNull(index, java.sql.Types.OTHER);
            } else {
                ps.setInt(index, record.getKafkaPartition());
            }
        } else if (colName.equalsIgnoreCase(KafkaMetaData.TIMESTAMP_MS.getColumn())) {
            setNullableLong(record.getTimestamp(), index, ps);
        } else if (colName.equalsIgnoreCase(KafkaMetaData.TIMESTAMP.getColumn())) {
            // Bound as a numeric epoch second, never as wall-clock text (see kafkaTimestampEpochSecond).
            if (record.getTimestamp() == null) {
                ps.setNull(index, java.sql.Types.OTHER);
            } else {
                ps.setLong(index, kafkaTimestampEpochSecond(record.getTimestamp()));
            }

        } else if (colName.equalsIgnoreCase(KafkaMetaData.KEY.getColumn())) {
            if (record.getKey() != null) {
                ps.setString(index, record.getKey());
            }
        } else if (colName.equalsIgnoreCase(KafkaMetaData.TS_MS.getColumn())) {
            ps.setLong(index, record.getTs_ms());
        } else if (colName.equalsIgnoreCase(KafkaMetaData.SERVER_ID.getColumn())) {
            setNullableLong(record.getServerId(), index, ps);
        } else if (colName.equalsIgnoreCase(KafkaMetaData.GTID.getColumn())) {
            ps.setLong(index, record.getGtid());
        } else if (colName.equalsIgnoreCase(KafkaMetaData.BINLOG_FILE.getColumn())) {
            ps.setString(index, record.getFile());
        } else if (colName.equalsIgnoreCase(KafkaMetaData.BINLOG_POSITION.getColumn())) {
            ps.setLong(index, record.getPos());
        } else if (colName.equalsIgnoreCase(KafkaMetaData.BINLOG_ROW.getColumn())) {
            ps.setInt(index, record.getRow());
        } else if (colName.equalsIgnoreCase(KafkaMetaData.SERVER_THREAD.getColumn())) {
            ps.setInt(index, record.getThread());
        } else {
            columnUpdated = false;
        }

        return columnUpdated;
    }

    /**
     * Binds a {@code Nullable} boxed {@code Long} metadata value: the value, or
     * SQL NULL when the record does not carry one. Unboxing a null with
     * {@code setLong(int, Long)} throws an NPE, which is not a value the
     * operator can act on and not a row the source had.
     *
     * @param value the metadata value, may be null
     * @param index the parameter index
     * @param ps    the statement to bind into
     * @throws SQLException if the driver refuses the bind
     */
    private static void setNullableLong(Long value, int index, PreparedStatement ps) throws SQLException {
        if (value == null) {
            ps.setNull(index, java.sql.Types.OTHER);
        } else {
            ps.setLong(index, value);
        }
    }

    /**
     * Adds raw data to the prepared statement.
     * <p>
     * This method converts the given Struct into a JSON representation and
     * adds it to the prepared statement at the specified index.
     * </p>
     *
     * @param s the Struct containing the raw data to be added.
     * @param index the index of the parameter to be set in the prepared statement.
     * @param ps the PreparedStatement object to which the raw data will be added.
     * @throws Exception if an error occurs during the conversion to JSON.
     */
    public static void addRawData(Struct s, int index, PreparedStatement ps) throws Exception {
        String jsonRecord = convertRecordToJSON(s);
        ps.setString(index, jsonRecord);
    }

    /**
     * Converts a Kafka record (Struct) to JSON.
     * <p>
     * This method iterates over the fields of the Struct and converts them
     * into a JSON string, using the Jackson ObjectMapper.
     * </p>
     *
     * @param s the Struct containing the Kafka record.
     * @return the JSON representation of the record.
     * @throws Exception if an error occurs during the conversion to JSON.
     */
    public static String convertRecordToJSON(Struct s) throws Exception {

        List<Field> fields = s.schema().fields();

        HashMap<String, Object> result = new HashMap<String, Object>();
        for (Field f: fields) {
            if (f == null) {
                continue;
            }
            // The STORED value, never the Connect-schema default: Struct.get
            // substitutes schema.defaultValue() (the MySQL column DEFAULT via
            // Debezium) for a source NULL, so the raw copy would show 'new'
            // where the source holds NULL (Spec 07.07 section 3.2.2 rule 3).
            Object value = s.getWithoutDefault(f.name());
            if (value != null) {
                result.put(f.name(), value);
            }
        }

        ObjectMapper mapper = new ObjectMapper();

        return mapper.writeValueAsString(result);
    }
}
