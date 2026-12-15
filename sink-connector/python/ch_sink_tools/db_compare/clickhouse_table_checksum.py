"""
#r/ -- ============================================================================
# -- FileName     : clickhouse_table_checksum
# -- Date         :
# -- Summary      : calculate a checksum for a clickhouse table
# -- Credits      : https://www.sisense.com/blog/hashing-tables-to-ensure-consistency-in-postgres-redshift-and-mysql/
# --
"""
import logging
import argparse
import traceback
import sys
from sys import argv
import datetime
import warnings
import re
import os
import json
import concurrent.futures
from ch_sink_tools.db_compare._sql_text import (
    clickhouse_identifier, clickhouse_literal, clickhouse_table_reference, substitute_partition_expression,
)
from ch_sink_tools.db.clickhouse import (
    clickhouse_connection,
    execute_sql,
    get_table_partition_key,
    resolve_credentials_from_config,
)
from ch_sink_tools.db.checksum_common import (checksum_from_aggregate, DATETIME_MIN, DATETIME_MAX, datetime_bounds,
                                clamp_datetime_expression, clamped_datetime_flag, clamped_count_expression,
                                validate_timezone, resolve_source_zone, check_source_timezone_flag, shift_datetime_bounds, saturation_floor,
                                parse_column_list, warn_not_compared,
                                parse_exclude_columns, clickhouse_escape_piece_sql, clickhouse_decimal_text,
                                clickhouse_pad_space_text)

runTime = datetime.datetime.now().strftime("%Y.%m.%d-%H.%M.%S")


def get_connection(clickhouse_user, clickhouse_password):

    conn = clickhouse_connection(args.clickhouse_host, database=args.clickhouse_database,
                                 user=clickhouse_user, password=clickhouse_password,
                                 port=args.clickhouse_port,
                                 secure=args.secure)
    return conn


def compute_checksum(table, clickhouse_user, clickhouse_password, statements):
    conn = get_connection(clickhouse_user, clickhouse_password)
    debug_out = None
    if args.debug_output:
        out_file = f"out.{table}.ch.txt"
        #logging.info(f"Debug output to {out_file}")
        debug_out = open(out_file, 'w')
    else:
        logging.info("Skipping writing to file")
    try:
        # statements[0] is the aggregate; with --debug_output the per-row
        # query follows it, so the checksum line is printed as well as the
        # debug file (spec 13.06 D-13.06-27).
        for position, sql in enumerate(statements):
            (result, rowcount) = execute_sql(conn, sql)
            if rowcount != -1:
                logging.debug("Rows affected "+str(rowcount))
            if result != None and rowcount > 0:
                x = [element for tupl in result for element in tupl]

                if position > 0:
                    for line in x:
                        if isinstance(line, bytes):
                            debug_out.write(line.decode('utf-8'))
                        else:
                            debug_out.write(line)
                        debug_out.write('\n')
                else:
                    logging.debug(str(x))
                    (cnt, a, b, c, d) = x[0:5]
                    clamped = x[5] if len(x) > 5 else 0
                    null_hashes = x[6] if len(x) > 6 else 0
                    if null_hashes:
                        # A NULL row hash is counted by count(*) but skipped by sum(),
                        # so the row would silently contribute 0 to a..d. Both sides
                        # guard every piece against NULL (spec 11.02 section 3.5); one
                        # that still appears must stop the checksum, never be summed.
                        raise ValueError(f"{null_hashes} row hash(es) are NULL in {args.clickhouse_database}.{table}: "
                                         "the row string of those rows is NULL, so they cannot be compared; no checksum computed")
                    checksum = checksum_from_aggregate(cnt, a, b, c, d)
                    if clamped > 0:
                        (min_datetime_value, max_datetime_value) = datetime_bounds(args)
                        logging.warning(f"{clamped} out-of-range datetime values clamped to [{min_datetime_value}, {max_datetime_value}] in table {args.clickhouse_database}.{table}")
                    logging.info("Checksum for table "+args.clickhouse_database +
                                 "."+table+" = "+checksum + " count "+str(cnt))

        if args.debug_output:
            debug_out.close()
    finally:
        conn.close()


def get_primary_key_columns(conn, table_schema, table_name):
    sql = """
    SELECT
    name
    FROM system.columns
    WHERE (database = {table_schema}) AND (table = {table_name}) AND (is_in_primary_key = 1)
    ORDER BY position ASC
""".format(table_schema=clickhouse_literal(table_schema), table_name=clickhouse_literal(table_name))
    (rowset, count) = execute_sql(conn, sql)
    res = []
    for row in rowset:
        if row[0] is not None:
            res.append(row[0])
    return res


# Metadata columns managed by the sink connector itself. The un-exclusion rule in
# get_table_checksum_query() exists only for these (e.g. the is_deleted/_is_deleted
# pair): a user-supplied excluded column must never be silently re-added just
# because an unrelated underscore-prefixed column happens to share its name.
SINK_METADATA_COLUMNS = frozenset(
    {"_sign", "_version", "is_deleted", "_is_deleted", "__is_deleted"}
)

# (database, table, kind) already reported as not compared (spec 11.02 section 3.9).
warned_tables = set()


_TYPE_WRAPPER = re.compile(r"(?:Nullable|LowCardinality)\((.*)\)\Z", re.DOTALL)


def base_type(data_type):
    """The ClickHouse type with its outer ``Nullable(...)`` / ``LowCardinality(...)``
    wrappers removed: ``LowCardinality(Nullable(String))`` gives ``String``.

    Classification must read this and never search the whole type string: an
    Enum8('Float' = 1, 'JSON' = 2) carries user text (member labels) inside the
    type, and ``'Float' in data_type`` would take that column for a Float
    (spec 11.02 section 3.3)."""
    text = (data_type or "").strip()
    while True:
        match = _TYPE_WRAPPER.match(text)
        if not match:
            return text
        text = match.group(1).strip()


def _type_name(data_type):
    """The bare type keyword of ``base_type``: ``Decimal(10, 2)`` gives ``Decimal``."""
    return base_type(data_type).split("(", 1)[0].strip()


def is_enum_type(data_type):
    """Enum8 / Enum16 (and their Nullable / LowCardinality forms): a string column."""
    return _type_name(data_type) in ("Enum", "Enum8", "Enum16")


def is_float_type(data_type):
    """Float32, Float64, BFloat16."""
    return _type_name(data_type) in ("Float32", "Float64", "BFloat16")


def is_json_type(data_type):
    """The native JSON type and the legacy Object('json') type."""
    return _type_name(data_type) in ("JSON", "Object")


def is_bool_type(data_type):
    return _type_name(data_type) == "Bool"


def is_decimal_type(data_type):
    """Decimal(P, S) and Decimal32 / 64 / 128 / 256 (S)."""
    return _type_name(data_type) in ("Decimal", "Decimal32", "Decimal64", "Decimal128", "Decimal256")


def is_string_type(data_type):
    """String and FixedString(N); not an Enum, whose labels are not the stored bytes."""
    return _type_name(data_type) in ("String", "FixedString")


def is_datetime_type(data_type):
    """DateTime, DateTime32, DateTime64 and their Nullable / time-zoned forms."""
    return _type_name(data_type) in ("DateTime", "DateTime32", "DateTime64")


def decimal_scale(data_type, numeric_scale):
    """The scale of a Decimal column. ``system.columns.numeric_scale`` is NULL for
    ``Nullable(Decimal(...))``; the scale is then read from the type text:
    ``Decimal(P, S)`` or ``DecimalNN(S)``. A scale that can be found nowhere
    raises: ``toDecimalString(col, None)`` is not a statement."""
    if numeric_scale is not None:
        return int(numeric_scale)
    base = base_type(data_type)
    match = re.match(r"Decimal\(\s*\d+\s*,\s*(\d+)\s*\)\Z", base) or re.match(r"Decimal(?:32|64|128|256)\(\s*(\d+)\s*\)\Z", base)
    if not match:
        raise ValueError(f"Cannot determine the scale of the Decimal column type {data_type!r}")
    return int(match.group(1))


def clickhouse_datetime_rendering(column_name, zone):
    """Canonical text of a DateTime / DateTime64 column (spec 11.02 section 3.4):
    'YYYY-MM-DD HH:MM:SS.ffffff', six digits whatever the column's scale, the
    stored instant rendered in ``zone`` -- 'UTC' for a MySQL TIMESTAMP (an
    instant), the source zone for a MySQL DATETIME (a wall clock)."""
    return f"toString(toDateTime64({column_name}, 6), '{zone}')"


def clickhouse_column_expression(column_name, data_type, numeric_scale, options, bounds=(DATETIME_MIN, DATETIME_MAX), zone='UTC', raw_bytes=False,
                                 saturate_from=None):
    """Text rendering of one ClickHouse column (spec 11.02 section 3.3).

    ``column_name`` is already double-quoted. ``options`` is the parsed argument
    namespace (only its rendering options are read). ``bounds`` are the
    canonical (min, max) datetime clamp bounds in ``zone`` and
    ``saturate_from`` the start of the saturated last day in ``zone``
    (``saturation_floor()``). ``raw_bytes`` marks
    a String column that holds raw bytes (persist.raw.bytes=true, spec 11.02
    section 3.6): it is rendered as lowercase hex like the MySQL side.
    """
    # The type is classified by its base name, never by a substring search of the
    # whole type text. An Enum is a string column whose member labels may be any
    # text ('Float', 'JSON', 'Bool', ...), so it is decided first.
    if is_enum_type(data_type):
        return "toString(" + column_name + ")"
    if is_bool_type(data_type):
        # Bool and Nullable(Bool); MySQL renders bit(1) / tinyint as 1 / 0,
        # toString(Bool) would give true / false.
        return "toString(toUInt8(" + column_name + "))"
    if is_decimal_type(data_type):
        # toString() drops trailing zeros; MySQL prints the declared scale. Both sides then drop the
        # trailing zeros, so the same value at a different declared scale compares equal (spec 11.02 section 3.3).
        return clickhouse_decimal_text("toDecimalString(" + column_name + "," + str(decimal_scale(data_type, numeric_scale)) + ")")
    if is_datetime_type(data_type):
        return clamp_datetime_expression(clickhouse_datetime_rendering(column_name, zone), bounds[0], bounds[1], 'clickhouse',
                                         saturate_from)
    if raw_bytes and is_string_type(data_type):
        # Lower case hex, like the MySQL side's lower(hex(...)): HEX() is upper
        # case in MySQL and hex() upper case in ClickHouse, so both are lowered
        # (spec 11.02 section 3.6).
        return "lower(hex(" + column_name + "))"
    return "toString(" + column_name + ")"


def build_clickhouse_row_expression(columns_metadata, options):
    """Build the canonical row expression from ``system.columns`` rows.

    ``columns_metadata`` rows are ``(name, type, is_nullable, numeric_scale)`` in
    position order, already filtered of excluded columns. Returns
    ``(select, nullables, columns, data_types, clamped_expression)`` where
    ``select`` is the pieces joined by ``||'#'||`` and ``clamped_expression``
    the per-row count of datetime values the clamp changed.

    The pieces are collected in a list and joined, never built by appending a
    separator after each column: a column skipped by type (floating point,
    JSON) must contribute neither a value nor a separator, otherwise a table
    whose last column is a skipped Float64 hashes ``1#bob#`` here against
    ``1#bob`` from MySQL's concat_ws (spec 11.02 section 3.3).

    The null flags are one trailing part with one flag per compared column,
    Nullable or not (a non-Nullable column yields '0'), so a column declared
    nullable on MySQL and non-Nullable here gives the same flags for equal
    values (spec 13.06 D-13.06-40). ``nullables`` lists the compared columns
    declared Nullable (the ones whose value has the NULL guard).
    """
    parts = []
    nullables = []
    compared = []
    columns = []
    data_types = {}
    clamped_flags = []
    # TIMESTAMP-origin columns compare as UTC instants; every other datetime
    # column as the wall clock of the source zone (spec 11.02 section 3.4).
    utc_bounds = datetime_bounds(options)
    source_zone = options.source_timezone
    wall_clock_bounds = shift_datetime_bounds(utc_bounds, source_zone)
    # The last day of the range is saturated on both sides (spec 11.02 section 3.4).
    utc_floor = saturation_floor(utc_bounds, 'UTC')
    wall_clock_floor = saturation_floor(utc_bounds, source_zone)
    timestamp_columns = parse_column_list(options.timestamp_columns)
    # --hex_columns names the String columns that hold raw bytes; with hex or
    # base64 the replica already holds encoded text (spec 11.02 section 3.6).
    hex_columns = parse_column_list(",".join(options.hex_columns))
    if hex_columns and options.binary_encoding != 'raw':
        raise ValueError("--hex_columns names columns that hold raw bytes and requires --binary_encoding raw; "
                         f"with --binary_encoding {options.binary_encoding} the replica already holds encoded text")
    # String columns that replicate a MySQL JSON column; the catalog cannot
    # tell them from any other String (spec 11.02 section 3.9).
    json_columns = parse_column_list(options.json_columns)
    # String columns whose MySQL type is CHAR: trailing spaces are not significant (PAD SPACE, spec 11.02 section 3.3).
    char_columns = parse_column_list(getattr(options, "char_columns", ""))
    skipped = {"floating point": [], "JSON": []}
    for row in columns_metadata:
        column_name = clickhouse_identifier(row[0])
        data_type = row[1]
        is_nullable = row[2]
        numeric_scale = row[3]
        columns.append(row[0])
        data_types[row[0]] = data_type
        if row[0] in timestamp_columns:
            (zone, bounds, floor) = ('UTC', utc_bounds, utc_floor)
        else:
            (zone, bounds, floor) = (source_zone, wall_clock_bounds, wall_clock_floor)
        if not options.include_floating_point_columns and is_float_type(data_type):
            skipped["floating point"].append(row[0])
            continue
        if not options.include_json_columns and (is_json_type(data_type) or row[0] in json_columns):
            skipped["JSON"].append(row[0])
            continue
        expression = clickhouse_column_expression(column_name, data_type, numeric_scale, options, bounds, zone,
                                                  raw_bytes=(row[0] in hex_columns), saturate_from=floor)
        if row[0] in char_columns and is_string_type(data_type) and row[0] not in hex_columns:
            expression = clickhouse_pad_space_text(expression)
        if is_datetime_type(data_type):
            clamped_flags.append(clamped_datetime_flag(clickhouse_datetime_rendering(column_name, zone), bounds[0], bounds[1],
                                                       floor))
        if is_nullable == 1:
            nullables.append(column_name)
            expression = "case when " + column_name + " is null then '' else " + expression + " end"
        parts.append(clickhouse_escape_piece_sql(expression))
        compared.append(column_name)
    logging.debug(str(nullables))
    if len(compared) > 0:
        parts.append(" || ".join(
            "case when " + compared_column + " is null then '1' else '0' end" for compared_column in compared))
    select = "||'#'||".join(parts)
    return (select, nullables, columns, data_types, clamped_count_expression(clamped_flags), skipped)


# The engines whose MergeTree mode makes FINAL legal. MergeTreeData::supportsFinal()
# (ClickHouse 24.8, src/Storages/MergeTree/MergeTreeData.cpp:533-541) returns true for
# exactly the Collapsing, Summing, Aggregating, Replacing, Graphite and
# VersionedCollapsing modes; plain MergeTree and ReplicatedMergeTree are mode Ordinary
# there, so the server answers Code 181 ILLEGAL_FINAL
# (src/Interpreters/InterpreterSelectQuery.cpp:950-955). The Replicated* and Shared*
# variants keep their mode, so the name alone decides.
_FINAL_ENGINE_RE = re.compile(
    r"^\s*(?:Replicated|Shared)?"
    r"(?:VersionedCollapsing|Collapsing|Replacing|Aggregating|Summing|Graphite)MergeTree\s*(?:\(|\s|$)",
    re.IGNORECASE)


def engine_supports_final(engine_full: str) -> bool:
    """True when ``engine_full`` names an engine that accepts the FINAL modifier.

    ``engine_full`` is ``system.tables.engine_full``: the engine name followed by its
    arguments and clauses, e.g. ``ReplacingMergeTree(_version, is_deleted) ORDER BY id``
    or ``ReplicatedMergeTree('/clickhouse/tables/{shard}/t', '{replica}') ORDER BY id``.
    Only the name is read, anchored at the start, and the name must end before its
    arguments, so ``ReplacingMergeTreeBackup`` is not taken for ``ReplacingMergeTree``.

    An empty or unrecognised engine answers False. That is the safe direction: a
    statement without FINAL runs on every engine, while FINAL on a plain MergeTree is
    Code 181 ILLEGAL_FINAL, and an empty ``engine_full`` (the catalog has no row, the
    table is a View, or the read failed) must not turn a count into a crash.
    ``CoalescingMergeTree`` is deliberately absent: it does not exist in ClickHouse
    24.8, the version these tools run against (spec 11.02 section 3.7).
    """
    if not isinstance(engine_full, str):
        # Whatever the catalog read handed back is not an engine name; never a
        # reason to fail the statement.
        return False
    return bool(_FINAL_ENGINE_RE.match(engine_full))


def sign_column_from_engine(engine_full):
    """The row filter column implied by the engine (spec 11.02 section 3.8):
    the sign of CollapsingMergeTree / VersionedCollapsingMergeTree (and their
    Replicated variants, whose first two arguments are the quoted ZooKeeper
    path and replica name); '' for every other engine -- ReplacingMergeTree
    (_version, is_deleted) drops deleted rows under FINAL by itself."""
    match = re.match(r"\s*(?:Replicated|Shared)?(?:Versioned)?CollapsingMergeTree\s*\((.*?)\)", engine_full or "")
    if not match:
        return ''
    arguments = [argument.strip() for argument in match.group(1).split(',')]
    unquoted = [argument for argument in arguments if argument and not argument.startswith(("'", '"'))]
    return unquoted[0] if unquoted else ''


def get_engine_full(conn, database, table):
    sql = f"select engine_full from system.tables where database = {clickhouse_literal(database)} and name = {clickhouse_literal(table)}"
    (rowset, count) = execute_sql(conn, sql)
    return rowset[0][0] if rowset else ''


def partition_key_within_sorting_key(columns_metadata):
    """True when the table has a partition key and every partition-key column
    is a sorting-key column, so a row cannot change partition without changing
    its sorting key and per-partition FINAL is exact (spec 11.02 section 3.7).
    Rows are (name, type, is_nullable, numeric_scale, is_in_partition_key,
    is_in_sorting_key)."""
    partition_columns = [row for row in columns_metadata if row[4] == 1]
    return len(partition_columns) > 0 and all(row[5] == 1 for row in partition_columns)


def parse_source_columns(text, ordered=False):
    """The names given to ``--source_columns``: a JSON list of strings (what the
    driver passes, so a name holding a comma or a space survives), or, typed by
    hand, a comma separated list. By default return a set for existing callers;
    ``ordered=True`` returns the source's ordinal list. Empty gives an empty
    collection. A malformed JSON list raises ValueError: guessing would compare
    the wrong columns."""
    text = (text or "").strip()
    if not text.startswith("["):
        if ordered:
            return [name.strip() for name in text.split(",") if name.strip()]
        return parse_column_list(text)
    names = json.loads(text)
    if not isinstance(names, list) or not all(isinstance(name, str) for name in names):
        raise ValueError(f"--source_columns must be a JSON list of column names, got {text!r}")
    return names if ordered else set(names)


def restrict_to_source_columns(database, table, columns_metadata, source_columns_text, excluded_columns, warned):
    """The rows of ``columns_metadata`` whose column the source table also has
    (spec 11.02 section 3.3, column set). ``source_columns_text`` is the
    driver's ``--source_columns``: the source table's column names as a JSON
    list (``parse_source_columns()``). Empty means "unknown" and keeps every
    row, as before.

    A replica column with no source column of the same name (compared without
    regard to case, as MySQL names columns) holds no replicated value, so
    hashing it can only make the two sides differ: it is out of parity scope
    (Invariant I6, ``specs/CONSTITUTION.md``) and tolerated. It is left out of
    the row string and named in one ``Replica-only columns in table
    <db>.<table>:`` INFO line per table. The driver parses that line
    (``record_replica_only()``) and always reports it at INFO as tolerated,
    whatever ``--allow_replica_only_columns`` is set to: that flag is kept
    for drop-in compatibility (Invariant I11) but is a no-op (spec 11.02
    section 3.9). A source column the replica lacks cannot be left out
    here (the source side hashes it), so the run still reports DIFFERENT; the
    WARNING names the missing column so the difference explains itself."""
    source_columns = parse_source_columns(source_columns_text, ordered=True)
    if not source_columns:
        return columns_metadata
    source_order = {name.lower(): ordinal for ordinal, name in enumerate(source_columns)}
    source_lower = set(source_order)
    replica_lower = {row[0].lower() for row in columns_metadata}
    excluded_lower = {name.lower() for name in excluded_columns} | SINK_METADATA_COLUMNS
    # Row text identifies columns by position, not by name. Match source order
    # so swapped values cannot hide behind the replica's physical column order.
    kept = sorted((row for row in columns_metadata if row[0].lower() in source_lower),
                  key=lambda row: source_order[row[0].lower()])
    replica_only = [row[0] for row in columns_metadata if row[0].lower() not in source_lower]
    missing = sorted(name for name in source_columns
                     if name.lower() not in replica_lower and name.lower() not in excluded_lower)
    if replica_only and (database, table, "replica-only") not in warned:
        warned.add((database, table, "replica-only"))
        logging.info(f"Replica-only columns in table {database}.{table}: {replica_only} "
                    "(present on the ClickHouse destination, absent from the source table; tolerated, not compared)")
    if missing and (database, table, "missing") not in warned:
        warned.add((database, table, "missing"))
        logging.warning(f"Source columns missing in table {database}.{table} on the replica: {missing} "
                        "(the source side hashes them and this side cannot, so the table reports DIFFERENT "
                        "until the replica has them; a column the source side skips by type, floating point "
                        "or JSON by default, does not differ)")
    return kept


def get_table_checksum_query(conn, table):
    # 'a b' (space-separated words) and 'a,b' name the same columns, as on the
    # MySQL side (spec 13.06 D-13.06-17).
    excluded_columns = parse_exclude_columns(args.exclude_columns)
    logging.info(f"Excluded columns, {excluded_columns}")
    # Nullable is read from the start of the type text: match(type,'Nullable')
    # also hit an Enum8('Nullable' = 1) (spec 11.02 section 3.3).
    checksum_query=("select name, type, if(startsWith(type,'Nullable(') or startsWith(type,'LowCardinality(Nullable('),1,0) is_nullable, "
                    "numeric_scale, is_in_partition_key, is_in_sorting_key from system.columns where database=" + clickhouse_literal(args.clickhouse_database)
                    + " and table = " + clickhouse_literal(table) + " order by position")
    (rowset, rowcount) = execute_sql(conn, checksum_query)

    columns_metadata  = []
    for row in rowset:
        columns_metadata.append(row)
    columns_metadata_map = { r[0]: r for r in columns_metadata }
    # sometimes we have excluded columns like is_deleted and _is_deleted, we would exclude the one prefixed with _
    filtered_columns_metadata = []
    for row in columns_metadata:
        prefixed_column = "_"+row[0]
        if (row[0] in excluded_columns
                and prefixed_column in columns_metadata_map
                and row[0] in SINK_METADATA_COLUMNS):
            logging.info(f"Not excluding column {row[0]} as {prefixed_column} is also excluded")
        elif row[0] in excluded_columns:
            logging.info(f"Excluding column {row[0]}")
            continue
        filtered_columns_metadata.append(row)
    filtered_columns_metadata = restrict_to_source_columns(
        args.clickhouse_database, table, filtered_columns_metadata, getattr(args, "source_columns", ""),
        excluded_columns, warned_tables)

    (select, nullables, columns, data_types, clamped_expression, skipped) = build_clickhouse_row_expression(filtered_columns_metadata, args)
    warn_not_compared(args.clickhouse_database, table, skipped, warned_tables)
    if not select:
        # Every column excluded or skipped by type: MD5() of nothing is not valid
        # SQL, and a checksum of nothing must not be reported as a match.
        raise ValueError(f"No comparable column in {args.clickhouse_database}.{table}: every column is excluded "
                         "or skipped by type, or the table does not exist; no checksum computed")
    final_per_partition = partition_key_within_sorting_key(columns_metadata)
    partition_columns = [row[0] for row in columns_metadata if row[4] == 1]
    logging.info(f"FINAL per partition: {final_per_partition} (partition key columns {partition_columns}; "
                 "per-partition FINAL is used only when all of them are in the sorting key)")

    primary_key_columns = get_primary_key_columns(conn,
        args.clickhouse_database, table)
    logging.debug(str(primary_key_columns))
    order_by_columns = ""
    if len(primary_key_columns) > 0:
        order_by_columns = ','.join(primary_key_columns)
    else:
        order_by_columns = ','.join(columns)

    query = "select "+select+"||','  as query from " + \
        clickhouse_table_reference(args.clickhouse_database, table)

    if len(primary_key_columns) > 0:
        query += " order by " + order_by_columns

    # Was built from data_types[<key column>], which raised KeyError for a key
    # column that is excluded or absent from the source; nothing reads it, the
    # empty string is kept for the callers' tuple shape.
    external_column_types = ""

    logging.debug("order by columns "+order_by_columns)
    return (query, select, order_by_columns, external_column_types, clamped_expression, final_per_partition)

def fstr(template, partition_expression):
        # Safe substitution: only replace {partition_expression} placeholder
        # instead of eval() which allows arbitrary code execution
        if partition_expression is not None:
            return template.replace('{partition_expression}', str(partition_expression))
        return template

def select_table_statements(table, query, select_query, order_by, external_column_types, _where, clamped_expression="0", final_per_partition=False, sign_column="", supports_final=True):
    statements = []
    limit = ""
    if args.debug_limit:
        # int(): the value is interpolated into the statement.
        limit = " limit " + str(int(args.debug_limit))
    where = "1=1"
    if _where:
       # the user text is one operand: parenthesised before the sign filter is
       # ANDed onto it (spec 11.02 section 3.11)
       where = f"({_where})" if sign_column else _where
    source_table = clickhouse_table_reference(args.clickhouse_database, table)
    # skip deleted rows of a Collapsing engine; a ReplacingMergeTree with
    # is_deleted needs no filter, FINAL drops them (spec 11.02 section 3.8)
    if sign_column:
        where += f" and {sign_column} > 0 "

    # FINAL only where the engine accepts it (engine_supports_final): on a plain
    # MergeTree the server answers Code 181 ILLEGAL_FINAL and the whole run dies
    # (spec 11.02 section 3.7).
    final = " final" if supports_final else ""
    # do_not_merge_across_partitions_select_final only when the partition key
    # is a function of the sorting key (spec 11.02 section 3.7); otherwise an
    # UPDATE that moved a row to another partition would leave its old
    # version visible and the table would look DIFFERENT while equal. It is a
    # modifier OF FINAL, so it goes with it.
    settings = []
    if final_per_partition and supports_final:
        settings.append("do_not_merge_across_partitions_select_final=1")
    max_memory_usage = args.max_memory_usage
    if max_memory_usage:
        settings.append(f"max_memory_usage = {max_memory_usage}")
    settings_clause = (" settings " + ", ".join(settings)) if settings else ""

    # Each word is 0 .. 2^32-1. The sum is taken as UInt128, so it is exact
    # whatever the row count: sum() of an Int64 / UInt64 wraps silently (at about
    # 2.1 billion rows for Int64), and the MySQL side sums into DECIMAL(65,0).
    sql = f"""select
      count(*) as "cnt",
      coalesce(sum(toUInt128(reinterpretAsUInt64(reverse(unhex(substring(hash, 1, 8)))))),0) as "a",
      coalesce(sum(toUInt128(reinterpretAsUInt64(reverse(unhex(substring(hash, 9, 8)))))),0) as "b",
      coalesce(sum(toUInt128(reinterpretAsUInt64(reverse(unhex(substring(hash, 17, 8)))))),0) as "c",
      coalesce(sum(toUInt128(reinterpretAsUInt64(reverse(unhex(substring(hash, 25, 8)))))),0) as "d",
      coalesce(sum(clamped),0) as "clamped",
      countIf(hash is null) as "null_hashes"
    from (
     select hex(MD5(

       {select_query}

      )) as "hash",
      {clamped_expression} as clamped

      from {source_table}{final} where {where} /*order by {order_by}*/ {limit}

	  ) as t{settings_clause}"""
    statements.append(sql)
    if args.debug_output:
        # The per-row strings, written to out.<table>.ch.txt by
        # compute_checksum after the aggregate (spec 13.06 D-13.06-27).
        statements.append(f"""select  {select_query}  as "hash"   from {source_table}{final} where  {where} {limit}{settings_clause}""")
    return statements


def get_tables_from_regex(conn):
    if args.no_wc:
        return [[args.tables_regex]]

    schema = args.clickhouse_database
    strCommand = "select name from system.tables where database = {d} and match(name,{t}) order by 1".format(
        d=clickhouse_literal(schema), t=clickhouse_literal(args.tables_regex))
    logging.info(f"REGEX QUERY: {strCommand}")
    (rowset, rowcount) = execute_sql(conn, strCommand)
    x = rowset
    return x


def calculate_checksum(table, clickhouse_user, clickhouse_password, where, partition_key):
    if args.ignore_tables_regex:
        rex_ignore_tables = re.compile(args.ignore_tables_regex, re.IGNORECASE)
        if rex_ignore_tables.match(table):
            logging.info("Ignoring "+table + " due to ignore_regex_tables")
            return
    threads = []
    threadID = 1
    # calculate the current date

    statements = []
    #
    # Create new threads to execute the sync
    # This connection serves the catalog queries; compute_checksum opens its own.
    # It is closed on every path, including an error.
    conn = get_connection(clickhouse_user, clickhouse_password)
    try:
        if where and "{partition_expression}" in where:
            if partition_key is None:
                partition_rows = get_table_partition_key(conn, args.clickhouse_database, table)
                logging.info(partition_rows)
                partition_key = partition_rows[0][0] if len(partition_rows) > 0 else None
            # raises for a table with no partition key: never invalid SQL
            where = substitute_partition_expression(where, partition_key, f"{args.clickhouse_database}.{table}")
        # An empty table goes through the aggregate like any other and prints
        # md5('0#0#0#0#0#') count 0, the same value as the source side (spec 11.02
        # section 3.5); there is no separate count pre-check.
        # generate the file from ClickHouse
        sign_column = getattr(args, "sign_column", "")
        # engine_full decides both the sign filter and whether FINAL is legal
        # (engine_supports_final), so it is read once, here, for both.
        engine_full = get_engine_full(conn, args.clickhouse_database, table)
        supports_final = engine_supports_final(engine_full)
        if not sign_column:
            sign_column = sign_column_from_engine(engine_full)
        logging.info(f"Row filter for {args.clickhouse_database}.{table}: sign column '{sign_column}' derived from engine "
                     f"{engine_full}; FINAL {'applied' if supports_final else 'not applied, the engine does not support it'}")
        (query, select_query, distributed_by,
         external_table_types, clamped_expression, final_per_partition) = get_table_checksum_query(conn, table)
        statements = select_table_statements(
            table, query, select_query, distributed_by, external_table_types, where, clamped_expression, final_per_partition,
            sign_column, supports_final)
    finally:
        conn.close()
    compute_checksum(table, clickhouse_user, clickhouse_password, statements)


# hack to add the user to the logger, which needs it apparently
old_factory = logging.getLogRecordFactory()


def record_factory(*args, **kwargs):
    record = old_factory(*args, **kwargs)
    record.user = "me"
    return record


logging.setLogRecordFactory(record_factory)


def build_argument_parser():
    parser = argparse.ArgumentParser(description='''
  Compute the table checksum using the same technique as pt-checksum, md5 algorithm.

          ''')
    # Required
    parser.add_argument('--clickhouse_host',  help='ClickHouse host', required=True)
    parser.add_argument('--clickhouse_user', help='ClickHouse user', required=False)
    parser.add_argument('--clickhouse_password', help='CH password (discouraged option use a configuration file)', required=False, default=None)
    parser.add_argument('--clickhouse_config_file', help='CH config file either xml or yaml, default is ./clickhouse-client.xml', required=False, default='./clickhouse-client.xml')
    parser.add_argument('--clickhouse_database', help='ClickHouse database', required=True)
    parser.add_argument('--clickhouse_port',  help='ClickHouse port', default=9000, required=False)
    parser.add_argument('--secure', help='True or False', default=False, required=False)
    parser.add_argument('--sign_column', help='Column whose value > 0 marks a live row. Default: derived from the engine -- the sign of a (Replicated)(Versioned)CollapsingMergeTree, no filter otherwise (ReplacingMergeTree(ver, is_deleted) drops deleted rows under FINAL)', default='', required=False)
    parser.add_argument('--tables_regex', help='table regexp', required=True)
    parser.add_argument('--where', help='where clause', required=False)
    parser.add_argument('--order_by', help='order by` clause', required=False)
    parser.add_argument('--partition_key', help='partition key', required=False)
    parser.add_argument('--ignore_tables_regex', help='Ignore table regexp', required=False)
    parser.add_argument('--no_wc', action='store_true', default=False, help='Runs wc first to determine the table names from the regex', required=False)
    parser.add_argument('--debug_output', action='store_true', default=False, help='Output the raw format to a file called out.txt', required=False)
    parser.add_argument('--debug_limit', help='Limit the debug output in lines', required=False)
    parser.add_argument('--binary_encoding', choices=['hex', 'base64', 'raw'], default='base64', required=False,
                        help='how the connector wrote binary values: base64 text (the connector default), hex text (binary.handling.mode=bytes or hex) or raw bytes (persist.raw.bytes=true); pass the same value to the MySQL side')
    parser.add_argument('--hex_columns', help='with --binary_encoding raw: the String columns holding raw bytes, rendered as lower(hex(col)); comma or space separated', nargs='+', default=[])
    parser.add_argument('--debug', dest='debug', action='store_true', default=False)
    # TODO change this to standard MaterializedMySQL columns https://github.com/Altinity/clickhouse-sink-connector/issues/78
    parser.add_argument('--exclude_columns', help='columns to exclude (comma or space separated)', nargs='+',
                        default=['_sign,_version,is_deleted,_is_deleted,__is_deleted'])
    parser.add_argument('--threads', type=int, help='number of parallel threads', default=1)
    parser.add_argument('--source_timezone', help='IANA region name the connector interprets MySQL DATETIME values in (its database.connectionTimeZone), for example America/Chicago; DateTime columns not listed in --timestamp_columns are rendered in it. REQUIRED: no default and no server query; pass UTC explicitly when the connector used UTC', default=None, required=False)
    parser.add_argument('--timestamp_columns', help='comma separated names of the columns that replicate a MySQL TIMESTAMP; they are compared as UTC instants', default='', required=False)
    parser.add_argument('--min_datetime_value', help='Lower clamp bound for datetime values (same value on both sides; default is the ClickHouse DateTime64 minimum)', default=DATETIME_MIN, required=False)
    parser.add_argument('--max_datetime_value', help='Upper clamp bound for datetime values (same value on both sides; default is the ClickHouse DateTime64 maximum)', default=DATETIME_MAX, required=False)
    parser.add_argument('--max_memory_usage', help='increase  max_memory_usage', required=False)
    parser.add_argument('--include_floating_point_columns', action='store_true', default=False,
                        help='Floating point data types like float or double can not be compared, we do not include them by default', required=False)
    parser.add_argument('--include_json_columns', action='store_true', default=False,
                        help='JSON columns (native JSON and the String columns named in --json_columns) are not compared by default (each table logs a WARNING naming them); this compares the stored text against the MySQL side\'s best-effort rendering. Pass it to both sides.', required=False)
    parser.add_argument('--json_columns', help='comma separated names of the String columns that replicate a MySQL JSON column', default='', required=False)
    parser.add_argument('--char_columns', help='comma separated names of the String columns whose MySQL type is CHAR: trailing spaces are not compared (MySQL PAD SPACE). Forwarded by the driver; pass it to this side when running it alone.', default='', required=False)
    parser.add_argument('--source_columns', help='the source table\'s column names as a JSON list (the driver passes this) or comma separated; replica columns absent from it are not compared (each table logs a WARNING naming them). Empty: every replica column is compared', default='', required=False)
    return parser


def main():
    parser = build_argument_parser()
    global args
    args = parser.parse_args()

    # The handler goes first: the first logging call made with no handler on the root logger
    # installs a second, stderr one, and every later line is then printed twice.
    root = logging.getLogger()
    root.setLevel(logging.INFO)

    handler = logging.StreamHandler(sys.stdout)
    handler.setLevel(logging.INFO)

    formatter = logging.Formatter(
        '%(asctime)s - %(levelname)s - %(threadName)s - %(message)s')
    handler.setFormatter(formatter)
    root.addHandler(handler)

    if args.debug:
        root.setLevel(logging.DEBUG)
        handler.setLevel(logging.DEBUG)

    check_source_timezone_flag(parser, args.source_timezone)
    (args.min_datetime_value, args.max_datetime_value) = datetime_bounds(args)
    (args.source_timezone, zone_source) = resolve_source_zone(args.source_timezone)
    logging.info(f"source time zone: {args.source_timezone} (source={zone_source})")

    clickhouse_user = args.clickhouse_user
    clickhouse_password = args.clickhouse_password

    # check parameters
    if args.clickhouse_password:
        logging.warning("Using password on the command line is not secure, please specify a config file ")
        assert args.clickhouse_user is not None, "--clickhouse_user must be specified"
    else:
        config_file = args.clickhouse_config_file
        (clickhouse_user, clickhouse_password) = resolve_credentials_from_config(config_file)
    try:
        conn =  get_connection(clickhouse_user, clickhouse_password)
        tables = get_tables_from_regex(conn)

        with concurrent.futures.ThreadPoolExecutor(max_workers=args.threads) as executor:
            futures = []
            for table in tables:
              futures.append(executor.submit(calculate_checksum, table[0], clickhouse_user, clickhouse_password, args.where, args.partition_key))
            for future in concurrent.futures.as_completed(futures):
              if future.exception() is not None:
                raise future.exception()

    except (KeyboardInterrupt, SystemExit):
        logging.info("Received interrupt")
        os._exit(1)
    except Exception as e:
        logging.error("Exception in main thread : " + str(e))
        logging.error(traceback.format_exc())
        sys.exit(1)
    logging.debug("Exiting Main Thread")
    sys.exit(0)


if __name__ == '__main__':
    main()

