# python db_load/clickhouse_myloader.py --clickhouse_host localhost  --clickhouse_schema world --dump_dir $HOME/dbdumps/world --db_user root --db_password root --threads 16 --ch_module clickhouse-client-22.5.1.2079 --mysql_source_schema world
from subprocess import Popen, PIPE
import shlex
from ch_sink_tools.db.mysql import is_binary_datatype
from ch_sink_tools.db.checksum_common import DATETIME_MIN, datetime64_max_text, get_unix_timezone_from_mysql_timezone, \
    check_source_timezone_flag
import argparse
import sys
import logging
import concurrent.futures
import json
import re
import gzip
import os
import sys
import time
import glob
import subprocess
from multiprocessing import Pool
from pathlib import Path
import time
import datetime
import zoneinfo
from ch_sink_tools.db.clickhouse import (
    clickhouse_connection,
    clickhouse_execute_conn,
    resolve_credentials_from_config,
)
from ch_sink_tools.db_load.mysql_parser.mysql_parser import convert_to_clickhouse_table_antlr, UnsafeTableDefinitionError


def run_command(cmd):
    """
    # -- ======================================================================
    # -- run the command that is passed as cmd and return True or False
    # -- ======================================================================
    """
    logging.debug("cmd " + redact_password(cmd))
    process = subprocess.Popen(cmd,
                               stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT,
                               shell=True)
    for line in process.stdout:
        logging.info(line.decode().strip())
        time.sleep(0.02)
    rc = str(process.poll())
    logging.debug("return code = " + str(rc))
    return rc


def run_quick_command(cmd):
    logging.debug("cmd " + redact_password(cmd))
    # bash -o pipefail: a pipeline's status is that of its LAST failing stage, so a decompressor (zstd/gunzip) or sed
    # that fails makes the load fail. Under plain /bin/sh only clickhouse-client's status counted, and a truncated or
    # missing chunk loaded partially or not at all with status 0 (Spec 13.04 section 3.10).
    process = subprocess.Popen(['bash', '-o', 'pipefail', '-c', cmd],
                               stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT)
    stdout, stderr = process.communicate()
    rc = str(process.poll())
    if stdout:
        logging.info(str(stdout).strip())
    logging.debug("return code = " + rc)
    if rc != "0":
        logging.error("command failed : terminating")
    return rc, stdout


def get_connection(args, clickhouse_user, clickhouse_password, database='default'):
    conn = clickhouse_connection(args.clickhouse_host, database=database,
                                 user=clickhouse_user, password=clickhouse_password, port=args.clickhouse_port, secure=args.clickhouse_secure)
    return conn


def parse_schema_path(path):
    p = Path(path)
    name = p.name
    name = name.replace('-schema.sql.gz', '')
    db_table = name
    table = db_table.split('.')[1]
    db = db_table.split('.')[0]
    return (db, table)


def parse_schema_path_mysqlshell(path):
    p = Path(path)
    name = p.name
    name = name.replace('.sql', '')
    db_table = name
    table = db_table.split('@')[1]
    db = db_table.split('@')[0]
    return (db, table)


def find_primary_key(source):
    pattern = r'primary[\s]+key.*\((.*?)\).*'
    regex = re.compile(pattern, re.IGNORECASE)
    for match in regex.finditer(source):
        logging.info("PK :"+match.group(1))
        return match.group(1)
    return None

# you may dump from a machine with a different TZ
# this is essential to dump timestamps


def find_dump_timezone(source):
    pattern = r'SET TIME_ZONE=\'(.*?)\''
    regex = re.compile(pattern, re.IGNORECASE)
    for match in regex.finditer(source):
        logging.info(match.group(1))
        return match.group(1)
    return None


def find_create_table(source):
    pattern = r'CREATE TABLE'
    regex = re.compile(pattern, re.IGNORECASE)
    for match in regex.finditer(source):
        return True
    return False


def find_partitioning_options(source):
    # initial support for partitioning by range columns
    pattern = r'PARTITION\s+BY\s+RANGE\s+COLUMNS\((.*?)\)'
    regex = re.compile(pattern, re.IGNORECASE)
    partitioning_keys = None
    for match in regex.finditer(source):
        partitioning_keys = match.group(1)
        logging.info("Partitioning key :"+partitioning_keys)
        break
    partitioning_options = ""
    if partitioning_keys:
        partitioning_options = f"PARTITION BY {partitioning_keys}"
    return partitioning_options


def convert_to_clickhouse_table_regexp(user_name, table_name, source, rmt_delete_support, datetime_timezone):

    # do we have a table in the source

    if not find_create_table(source):
        return ('', [])

    primary_key = find_primary_key(source)
    if primary_key is None:
        # ORDER BY tuple() would make ReplacingMergeTree collapse the table into one row. This fallback translator
        # cannot derive the streaming connector's keyless sorting key (Spec 13.04 section 3.12), so refuse loudly.
        raise UnsafeTableDefinitionError(
            f"Table {table_name} has no PRIMARY KEY and the ANTLR translator failed on its DDL; the regexp fallback "
            f"cannot derive a sorting key that keeps distinct rows distinct. Refusing ORDER BY tuple().")
    if re.search(r'\bGENERATED\s+ALWAYS\b', source, flags=re.IGNORECASE):
        # This fallback deletes generated-column lines, so the replica would silently lack those MySQL columns
        # (Spec 13.04 D-13.04-33). Only the ANTLR translator can translate their expressions.
        raise UnsafeTableDefinitionError(
            f"Table {table_name} has generated columns and the ANTLR translator failed on its DDL; the regexp "
            f"fallback cannot translate generation expressions and would drop those columns. Refusing.")

    settings = "index_granularity = 8192"

    # partitioning
    partitioning_options = find_partitioning_options(source)
    src = source
    # create table if not exists
    src = re.sub(r'CREATE TABLE', 'CREATE TABLE IF NOT EXISTS ', src)
    # get rid of SQL comments
    src = re.sub(r'\/\*(.*?)\*\/;', '', src)
    src = re.sub(r'\/\*(.*?)\*\/', '', src)
    # no autoincrement in ClickHouse
    src = re.sub(r'\bAUTO_INCREMENT\b', '', src)
    # -- ===========================================================================
    src = re.sub(r'\stime\s', ' String ', src)
    src = re.sub(r'\stime(.*?)\s', ' String ', src)
    src = re.sub(r'\sjson\s', ' String ', src)
    # Date32 may be a better alternative as Date range are close to MySQL
    src = re.sub(r'\sdate\s', ' Date32 ', src)
    src = re.sub(r'\sdatetime\s', ' DateTime64(3) ', src)
    src = re.sub(r'\sdatetime(.*?)\s', ' DateTime64\\1 ', src)
    src = re.sub(r'\stimestamp\s', ' DateTime64(3) ', src)
    src = re.sub(r'\stimestamp(.*?)\s', ' DateTime64\\1 ', src)
    src = re.sub(r'\spoint\s', ' Point ', src)
    # src = re.sub(r'\sdouble\s', ' Decimal(38,10) ', src)
    src = re.sub(r'\sgeometry\s', ' Geometry ', src)
    # dangerous
    src = re.sub(r'\bDEFAULT\b.*,', ',', src)
    src = re.sub(r'\sCOLLATE\s(.*?)([\s,])', ' \\2', src, )
    src = re.sub(r'\sCHARACTER\sSET\s(.*?)([\s,])', ' \\2', src)
    # it is a challenge to convert MySQL expression in generated columns
    src = re.sub(r'.*GENERATED ALWAYS AS.*', ' ', src)
    src = re.sub(r'\bVIRTUAL\b', ' ', src)
    # ClickHouse does not support constraints, indices, primary and unique keys
    src = re.sub(r'.*\bCONSTRAINT\b.*', '', src)
    src = re.sub(r'.*\bPRIMARY KEY\b.*\(.*', '', src)
    # primary key on the column itself
    src = re.sub(r'\bPRIMARY KEY\b', '', src)
    src = re.sub(r'.*\bUNIQUE\b.*', '', src)
    src = re.sub(r'.*\bKEY\b.*', '', src)
    src = re.sub(r'.*\bforeign\b.*', '', src)
    src = re.sub(r'', '', src)
    # adding virtual columns ver and sign
    virtual_columns = "`_sign` Int8 DEFAULT 1,\n  `_version` UInt64 DEFAULT 0\n"
    if rmt_delete_support:
        virtual_columns = "`is_deleted` UInt8 DEFAULT 0,\n  `_version` UInt64 DEFAULT 0\n"

    src = re.sub(r'\) ENGINE',
                 '  '+virtual_columns+') ENGINE', src)

    rmt_engine = "ENGINE = ReplacingMergeTree(_version) "
    if rmt_delete_support:
        rmt_engine = "ENGINE = ReplacingMergeTree(_version, is_deleted) "

    src = re.sub(r'ENGINE=InnoDB[^;]*', rmt_engine +
                 partitioning_options + ' ORDER BY ('+primary_key+') SETTINGS '+settings, src)

    lines = src.splitlines()
    res = ""

    columns_pattern = r'^\s*(`.*?`)\s+(.*?)\s+'

    # crude implementation, it should be possible to use DESCRIBE file, potentially add CH bugs
    columns = []
    for line in lines:
        altered_line = line
        # column without nullable info are default nullable in MySQL, while they are not null in ClickHouse
        if ("NULL" not in line and "DEFAULT" not in line):
            altered_line = re.sub(r',$', ' DEFAULT NULL,', altered_line)

        match = re.match(columns_pattern, altered_line)
        if match:
            column_name = match.group(1)
            datatype = match.group(2)
            nullable = False if "NOT NULL" in line else True
            logging.info(f"{column_name} {datatype}")
            columns.append({'column_name': column_name,
                           'datatype': datatype, 'nullable': nullable})

            # tables with no PK miss commas
            if altered_line.strip() != "" and not altered_line.endswith(',') and not altered_line.endswith(';'):
                altered_line += ","

        res += altered_line + '\n'

    # convert binary types to String until CH support GIS binary : https://dev.mysql.com/doc/refman/8.0/en/gis-data-formats.html#gis-wkb-format
    res = re.sub(r'\sPoint\s', ' String ', res)
    res = re.sub(r'\sGeometry\s', ' String ', res)
    res = re.sub(r'\sgeomcollection\s', ' String ', res)
    res = re.sub(r'\slinestring\s', ' String ', res)
    res = re.sub(r'\smultilinestring\s', ' String ', res)
    res = re.sub(r'\smultipoint\s', ' String ', res)
    res = re.sub(r'\smultipolygon\s', ' String ', res)
    res = re.sub(r'\spolygon\s', ' String ', res)
    res = re.sub(r'\sbit\s', ' String ', res)
    res = re.sub(r'\sbit(.*?)\s', ' String ', res)
    res = re.sub(r'\sbinary\s', ' String ', res)
    res = re.sub(r'\sbinary(.*?)\s', ' String ', res)
    res = re.sub(r'\sset\([^\)]*?\)', ' String ', res)
    res = res.replace(" `_version` UInt64 DEFAULT 0,",
                      " `_version` UInt64 DEFAULT 0")
    return (res, columns)


def convert_to_clickhouse_table(user_name, table_name, source, rmt_delete_support, use_regexp_parser, datetime_timezone):
    # do we have a table in the source
    if not find_create_table(source):
        return ('', [])

    src = source
    # if use_regexp_parser == True:
    #   return convert_to_clickhouse_table_regexp(user_name, table_name, source, rmt_delete_support, datetime_timezone)
    # the progressive grammar trims the comment
    partition_options = find_partitioning_options(source)

    try:
        return convert_to_clickhouse_table_antlr(src, rmt_delete_support, partition_options, datetime_timezone)
    except UnsafeTableDefinitionError:
        # a refusal, not a parse failure: the regexp translator must not paper over it
        raise
    except Exception as ex:
        logging.info(f"Use regexp DDL converter")
        logging.info(f"{ex}")
        return convert_to_clickhouse_table_regexp(user_name, table_name, source, rmt_delete_support, datetime_timezone)


def find_mysqlshell_dump_timezone(dump_dir):
    """MySQL time_zone of the TIMESTAMP text of a MySQL Shell dump, read from <dump_dir>/@.json, or None.

    MySQL Shell's dump option tzUtc (default true) runs SET TIME_ZONE = '+00:00' on every dump session, so TIMESTAMP
    values are written in UTC, and records the option as "tzUtc" in @.json. The per-table .sql files carry no
    SET TIME_ZONE. With tzUtc false the dump session's zone is recorded nowhere, so the load is refused.
    """
    path = os.path.join(dump_dir, '@.json')
    if not os.path.isfile(path):
        logging.warning(f"{path} not found: the time zone of the dump's TIMESTAMP values cannot be determined")
        return None
    with open(path) as metadata_file:
        tz_utc = json.load(metadata_file).get('tzUtc')
    if tz_utc is True:
        return '+00:00'
    if tz_utc is False:
        raise ValueError(
            f"{path}: the dump was taken with tzUtc: false, so its TIMESTAMP values are in the dump session's time "
            f"zone, which MySQL Shell does not record. Re-dump with tzUtc: true (the MySQL Shell default).")
    logging.warning(f"{path} has no boolean tzUtc entry (got {tz_utc!r}): the time zone of the dump's TIMESTAMP "
                    f"values cannot be determined")
    return None


def dump_timezone_and_kind(dump_dir):
    """``(recorded_zone, is_utc_dump)`` of a dump directory, for either dump layout.

    ``is_utc_dump`` is True only for a MySQL Shell dump whose ``@.json`` says ``tzUtc: true``: MySQL Shell forces
    ``SET TIME_ZONE = '+00:00'`` on its dump sessions, so such a dump's TIMESTAMP text is UTC whatever the
    connector's own zone is (``--source_timezone``). A mydumper dump records the zone it used in its schema files
    (``SET TIME_ZONE``), which is the same zone the source server stored the values in, and is not forced to UTC.

    Both layouts are decided before any statement runs (Spec 13.04 section 3.9).
    """
    mydumper_zone = find_mydumper_dump_timezone(dump_dir)
    if mydumper_zone is not None:
        return (mydumper_zone, False)
    return (_mysqlshell_recorded_zone(dump_dir), _mysqlshell_dump_is_utc(dump_dir))


def _mysqlshell_recorded_zone(dump_dir):
    """The zone MySQL Shell's ``@.json`` records, '+00:00' for ``tzUtc: true``, or None.

    Kept apart from ``find_mysqlshell_dump_timezone`` (its public, single-value form):
    ``dump_timezone_and_kind`` reads the same file for the zone AND the tzUtc flag, and
    calling the public form from it made the two functions call each other forever.
    """
    zone = _mysqlshell_tz_utc(dump_dir)
    return '+00:00' if zone is True else None


def _mysqlshell_tz_utc(dump_dir):
    """The ``tzUtc`` entry of <dump_dir>/@.json: True, False, or None when the file or the entry is absent."""
    path = os.path.join(dump_dir, '@.json')
    if not os.path.isfile(path):
        logging.warning(f"{path} not found: the time zone of the dump's TIMESTAMP values cannot be determined")
        return None
    try:
        with open(path) as metadata_file:
            tz_utc = json.load(metadata_file).get('tzUtc')
    except (OSError, ValueError):
        return None
    if not isinstance(tz_utc, bool):
        logging.warning(f"{path} has no boolean tzUtc entry (got {tz_utc!r}): the time zone of the dump's TIMESTAMP "
                        f"values cannot be determined")
        return None
    return tz_utc


def _mysqlshell_dump_is_utc(dump_dir):
    """True when <dump_dir>/@.json records ``tzUtc: true``, the MySQL Shell dump that forces UTC TIMESTAMP text."""
    return _mysqlshell_tz_utc(dump_dir) is True


def find_mydumper_dump_timezone(dump_dir):
    """MySQL time_zone of a mydumper dump, from the SET TIME_ZONE statements of its schema files, or None.

    One dump has one zone: two schema files that record different zones raise, so glob order never picks between them.
    """
    timezone = None
    for file in glob.glob(dump_dir + '/*-schema.sql.gz'):
        with gzip.open(file, "r") as schema_file:
            file_timezone = find_dump_timezone(schema_file.read().decode('UTF-8'))
        if file_timezone is not None:
            if timezone is not None and file_timezone != timezone:
                raise ValueError(f"{file} sets TIME_ZONE='{file_timezone}' but an earlier schema file "
                                 f"set '{timezone}'; the dump's TIMESTAMP zone is ambiguous")
            timezone = file_timezone
    return timezone


def load_schema(args, clickhouse_user=None, clickhouse_password=None,  dry_run=False, datetime_timezone=None):

    if args.mysqlshell:
        return load_schema_mysqlshell(args,   clickhouse_user=clickhouse_user, clickhouse_password=clickhouse_password, dry_run=dry_run, datetime_timezone=datetime_timezone)

    schema_map = {}
    # the zone is decided before any statement runs (Spec 13.04 section 3.9)
    (recorded, dump_utc) = dump_timezone_and_kind(args.dump_dir)
    tz = get_unix_timezone_from_mysql_timezone(recorded, args.source_timezone, dump_utc)
    logging.info(f"Timezone {tz}")
    # create database
    with get_connection(args, clickhouse_user, clickhouse_password) as conn:

        database_file = args.dump_dir + \
            f"/{args.mysql_source_database}-schema-create.sql.gz"

        with gzip.open(database_file, "r") as db_file:
            source = db_file.read().decode('UTF-8')
            logging.info(source)
            if not dry_run:
                clickhouse_execute_conn(conn, source)

    # create tables
    with get_connection(args, clickhouse_user, clickhouse_password, args.clickhouse_database) as conn:

        schema_file = args.dump_dir + '/*-schema.sql.gz'

        for file in glob.glob(schema_file):
            (db, table) = parse_schema_path(file)
            logging.info(f"{file} {db}.{table}")
            with gzip.open(file, "r") as schema_file:
                source = schema_file.read().decode('UTF-8')
                logging.info(source)
                (table_source, columns) = convert_to_clickhouse_table(
                    db, table, source, args.rmt_delete_support, args.use_regexp_parser, datetime_timezone)
                logging.info(table_source)

                if table_source != '':
                    schema_map[f"{db}.{table}"] = columns
                    if not dry_run:
                        clickhouse_execute_conn(conn, table_source)

    return (tz, schema_map)


def load_schema_mysqlshell(args, clickhouse_user, clickhouse_password, dry_run=False, datetime_timezone=None):

    # the zone is decided before any statement runs (Spec 13.04 section 3.9)
    (recorded, dump_utc) = dump_timezone_and_kind(args.dump_dir)
    tz = get_unix_timezone_from_mysql_timezone(recorded, args.source_timezone, dump_utc)
    logging.info(f"Timezone {tz}")
    schema_map = {}
    # create database
    with get_connection(args, clickhouse_user, clickhouse_password) as conn:

        source = f"create database if not exists {args.clickhouse_database}"
        if not dry_run:
            try:
                clickhouse_execute_conn(conn, source)
            except Exception as e:
                logging.error(f"Database create error: {e}")
    # create tables
    with get_connection(args, clickhouse_user, clickhouse_password, args.clickhouse_database) as conn:

        schema_file_wildcard = args.dump_dir + \
            f"/{args.mysql_source_database}@*.sql"
        schema_files = glob.glob(schema_file_wildcard)
        if len(schema_files) == 0:
            # callers unpack (timezone, schema_map): returning None crashed them with an unrelated TypeError
            raise FileNotFoundError(f"Cannot find MySQL Shell schema files matching {schema_file_wildcard}: check "
                                    f"--dump_dir and --mysql_source_database")

        for file in schema_files:
            if not re.search(r'@[^.]+\.sql', file):
                continue

            (db, table) = parse_schema_path_mysqlshell(file)
            logging.info(f"{file} {db}.{table}")
            with open(file, "r") as schema_file:
                source = schema_file.read()
                logging.info(source)
                (table_source, columns) = convert_to_clickhouse_table(
                    db, table, source, args.rmt_delete_support, args.use_regexp_parser, datetime_timezone)
                logging.info(table_source)
                if table_source != '':
                    schema_map[f"{db}.{table}"] = columns
                    if not dry_run:
                        clickhouse_execute_conn(conn, table_source)

    return (tz, schema_map)


def is_loaded_column(column, virtual_columns):
    """True for a column the INSERT names (Spec 13.04 section 3.7.1).

    A dict the ANTLR translator marks source_column is a MySQL column and is loaded whatever its name: a source
    column called _sign or _is_deleted is data, not bookkeeping (a real collision is refused by the translator).
    --virtual_columns only removes the bookkeeping columns the regexp translator lists among its dicts. Generated
    columns are never inserted."""
    return (column.get('source_column', False) or column['column_name'] not in virtual_columns) \
        and not column['generated']


BIT1_MYSQL_DATATYPE = re.compile(r"bit\s*(\(\s*1\s*\))?$", re.IGNORECASE)
SPATIAL_DATATYPES = ('geometry', 'point', 'linestring', 'polygon', 'multipoint', 'multilinestring', 'multipolygon',
                     'geometrycollection', 'geomcollection')


def mysqlshell_binary_kind(mysql_datatype):
    """'bit', 'spatial' or 'binary' for the MySQL types MySQL Shell encodes in its TSV dump (DATA_TYPE ending in
    binary or blob, BIT, every spatial type), else None."""
    keyword = re.split(r'[\s(]', (mysql_datatype or '').strip().lower(), maxsplit=1)[0]
    if keyword == 'bit':
        return 'bit'
    if keyword in SPATIAL_DATATYPES:
        return 'spatial'
    if keyword.endswith('binary') or keyword.endswith('blob'):
        return 'binary'
    return None


MYSQL_DATETIME_DATATYPE = re.compile(r"\s*datetime\b", re.IGNORECASE)
DATETIME64_PRECISION = re.compile(r"DateTime64\(\s*(\d+)")


MYSQL_TIME_DATATYPE = re.compile(r"\s*time\b", re.IGNORECASE)


def time_text_expression(column, column_name, target_types=None):
    """A MySQL TIME field of the dump as the streaming connector writes it into the String column
    (MicroTimeConverter.convert: '%s%02d:%02d:%02d.%06d', sign kept, hours unbounded; Spec 07.03 section 3.2), so
    loaded and streamed rows hold the same text (Spec 13.04 D-13.04-35). MySQL prints TIME(p) with at least two
    hour digits and p fraction digits ('01:15:00', '-838:59:59', '12:00:00.500'); the fraction is padded to six
    digits. NULL stays NULL. A target column that is not a String is left to the INSERT conversion."""
    target = (target_types or {}).get(column['column_name'].replace('`', ''))
    if target is not None and 'String' not in target:
        return column_name
    return (f"if(position({column_name}, '.') > 0, concat(substring({column_name}, 1, position({column_name}, '.')), "
            f"rightPad(substring({column_name}, position({column_name}, '.') + 1), 6, '0')), "
            f"concat({column_name}, '.000000'))")


def target_column_types(args, clickhouse_user, clickhouse_password, database, table):
    """{column: ClickHouse type} of the target table as it exists (system.columns). A --data_only load (the
    ch-mysql-resync scratch table is CREATE TABLE ... AS the live table) or a table created by the connector can
    differ from the loader's own translation, e.g. DateTime64(6, 'UTC') against DateTime64(6)."""
    quote = lambda name: name.replace("\\", "\\\\").replace("'", "\\'")  # noqa: E731
    with get_connection(args, clickhouse_user, clickhouse_password) as conn:
        rows = clickhouse_execute_conn(conn, f"SELECT name, type FROM system.columns WHERE database = "
                                             f"'{quote(database)}' AND table = '{quote(table)}'")
    return {name: column_type for (name, column_type) in rows}


def datetime_clamp_expression(column, column_name, target_types=None):
    """A MySQL DATETIME field of the dump (text, input() declares it String), saturated as the streaming connector
    saturates it (Spec 13.04 D-13.04-34): at or above the high bound the instant of that bound, below
    1900-01-01 00:00:00 the instant 1900-01-01 00:00:00 UTC (DataTypeRange.DATETIME64_SATURATION_MAX,
    CLICKHOUSE_MIN_SUPPORTED_DATETIME64; clamp.out.of.range; the checksum tools' DATETIME_MIN/DATETIME_MAX). The
    bounds are instants, so the column or server zone cannot move them; ClickHouse left alone keeps the fraction
    (2299-12-31 23:59:59.999999) or, parsing in another zone, stores another instant. A value equal to a bound
    takes the bound too (the same instant, whatever the zone); any other value is cast to the column type
    exactly as the INSERT cast it before. The dump writes 'YYYY-MM-DD HH:MM:SS[.ffffff]', so text order is time
    order: '>= max' catches the bound and anything later, '< min + 1 microsecond' the bound written with or
    without a fraction and anything earlier.

    The high bound TEXT is per precision: 2299-12-31 23:59:59 for scales 0..8, and 2262-04-11 23:47:16.854775807
    for scale 9, whose Int64 nanosecond representation ends there (``datetime64_max_text``). Parsing the 2299 text
    at precision 9 raises ``Code: 407 Decimal math overflow``, so a scale-9 load used to fail outright.

    The type cast to is the target table's own column type (``target_types``, from system.columns), so an
    in-range value is converted in the target column's zone as the implicit INSERT conversion did; the loader's
    own translation (``datatype``) is used only when the target type is not known."""
    bare_name = column['column_name'].replace('`', '')
    target = (target_types or {}).get(bare_name)
    if target is None:
        target = column['datatype'].strip()
        if column.get('nullable'):
            target = f"Nullable({target})"
    precision = DATETIME64_PRECISION.search(target)
    precision = precision.group(1) if precision else '6'
    (low, high) = (DATETIME_MIN[:19], datetime64_max_text(precision))
    return (f"multiIf({column_name} >= '{high}', CAST(toDateTime64('{high}', {precision}, 'UTC') AS {target}), "
            f"{column_name} < '{low}.000001', CAST(toDateTime64('{low}', {precision}, 'UTC') AS {target}), "
            f"CAST({column_name} AS {target}))")


def read_mysqlshell_decode_columns(table_metadata_path):
    """{column: 'FROM_BASE64' | 'UNHEX'} from MySQL Shell's per-table metadata <db>@<table>.json
    (options.decodeColumns: how each encoded column must be decoded), {} when no column is encoded, None when the
    metadata file is absent."""
    if not os.path.isfile(table_metadata_path):
        return None
    with open(table_metadata_path) as metadata_file:
        metadata = json.load(metadata_file)
    return dict(metadata.get('options', {}).get('decodeColumns', {}))


def mysqlshell_column_expression(column, column_name, decode_columns, binary_handling_mode='base64',
                                 persist_raw_bytes=False, target_types=None):
    """SELECT expression that turns a MySQL Shell TSV field into the text the streaming connector stores.

    Spec 07.05 section 3.2 and Spec 07.06 section 3.2. MySQL Shell writes binary, BIT and spatial columns as
    TO_BASE64 text (default useBase64: true; MySQL inserts a newline every 76 characters) or HEX text. The connector
    stores binary/varbinary/blob as base64 text (binary.handling.mode=base64: the default since 2.11.1), lower-case
    hex (binary.handling.mode=bytes, persist.raw.bytes=false), the raw bytes (persist.raw.bytes=true) or upper-case
    hex (binary.handling.mode=hex). BIT(n) and spatial values reach the connector as bytes under every
    binary.handling.mode, so they are lower-case hex, or raw with persist.raw.bytes. A spatial value is MySQL's
    internal format (4-byte SRID, then WKB); the connector stores the WKB only, so the SRID prefix is dropped.
    NULL needs no special case: the input() structure declares a nullable column Nullable(String)."""
    bare_name = column['column_name'].replace('`', '')
    mysql_datatype = column.get('mysql_datatype', '')
    kind = mysqlshell_binary_kind(mysql_datatype)
    if decode_columns is None:
        encoding = 'FROM_BASE64' if kind else None
    else:
        encoding = decode_columns.get(bare_name)
    if kind is None:
        if encoding is None:
            if MYSQL_DATETIME_DATATYPE.match(mysql_datatype or ''):
                return datetime_clamp_expression(column, column_name, target_types)
            if MYSQL_TIME_DATATYPE.match(mysql_datatype or ''):
                return time_text_expression(column, column_name, target_types)
            return column_name
        raise ValueError(f"Column {bare_name} ({mysql_datatype}) is encoded in the dump ({encoding}) but the loader "
                         f"has no rule for the representation the connector stores for that type")
    if encoding == 'FROM_BASE64':
        raw = f"base64Decode(replaceAll({column_name}, char(10), ''))"
    elif encoding == 'UNHEX':
        raw = f"unhex({column_name})"
    elif encoding is None:
        raw = column_name
    else:
        raise ValueError(f"Column {bare_name}: unknown MySQL Shell decode function {encoding}")
    if kind == 'spatial':
        raw = f"substring({raw}, 5)"
    if kind == 'bit' and BIT1_MYSQL_DATATYPE.match((mysql_datatype or '').strip()):
        # BIT(1) is a Bool column, as on the streaming path (Debezium emits BOOLEAN): its one byte as
        # true/false, under every binary mode (spec 13.04 D-13.04-10).
        return f"({raw}) != char(0)"
    if kind == 'binary' and binary_handling_mode == 'base64':
        if persist_raw_bytes:
            # --persist_raw_bytes is inert under this mode; say so instead of loading base64 text that the
            # connector (persist.raw.bytes=true) will compare as raw bytes.
            logging.warning(f"Column {bare_name}: --persist_raw_bytes is ignored with "
                            f"--binary_handling_mode {binary_handling_mode} (it applies only to 'bytes'); "
                            f"the value is loaded as {binary_handling_mode} text")
        return f"base64Encode({raw})"
    if kind == 'binary' and binary_handling_mode == 'hex':
        return f"hex({raw})"
    if binary_handling_mode not in ('bytes', 'base64', 'hex'):
        raise ValueError(f"unknown binary_handling_mode {binary_handling_mode}")
    if persist_raw_bytes:
        return raw
    return f"lower(hex({raw}))"


def get_column_list(schema_map, schema, table, virtual_columns, transform=False, mysqlshell=False,
                    decode_columns=None, binary_handling_mode='base64', persist_raw_bytes=False, target_types=None):
    key = f"{schema}.{table}"
    column_list = "*"
    if key in schema_map:
        columns = schema_map[key]
        column_list = ""
        first = True
        for column in columns:
            if is_loaded_column(column, virtual_columns):
                datatype = column['datatype']
                column_name = column['column_name'].replace('`', '\\`')

                if first:
                    first = False
                else:
                    column_list += ","
                # binary data is escaped
                logging.debug(f"{table} {column_name} {datatype}")
                if transform and mysqlshell:
                    column_list += mysqlshell_column_expression(column, column_name, decode_columns,
                                                                binary_handling_mode, persist_raw_bytes, target_types)
                elif transform and is_binary_datatype(datatype):
                    # mydumper layout: unchanged (its binary rendering is unverified, Spec 13.04 section 3.8)
                    column_list += "lower(hex("+column_name+"))"
                else:
                    column_list += column_name
    return column_list


MYDUMPER_ESCAPE_FILTER = r"""import re, sys
escape = re.compile(rb'\\(.)')
unescaped = {b'"': b'""', b"'": b"'"}
write = sys.stdout.buffer.write
for line in sys.stdin.buffer:
    write(escape.sub(lambda m: unescaped.get(m.group(1), m.group(0)), line))
"""


def mydumper_csv_unescape_filter():
    """Shell word(s) of the filter that turns mydumper's backslash escapes into ClickHouse CSV quoting: \\" becomes
    "" and \\' becomes '. The text is read as backslash pairs from left to right, so an escaped backslash (\\\\) is
    one unit that stays as written and a quote after it is a real quote: "abc\\\\",x keeps its closing quote. The old
    ``sed 's/\\\\"/""/g'`` took the backslash of that pair as an escape for the quote and corrupted the field."""
    return f"{shlex.quote(sys.executable)} -c {shlex.quote(MYDUMPER_ESCAPE_FILTER)}"


def load_timezone(args, timezone):
    """The zone the ``clickhouse-client`` load session runs in (``export TZ`` + ``--use_client_time_zone 1``).

    It is the CONNECTOR's zone (``--source_timezone``, its ``database.connectionTimeZone``), not the zone of the
    dump's TIMESTAMP text: a zone-less ``DateTime64`` target column parses its DATETIME text in the session zone,
    and that text is the MySQL DATETIME wall clock, which the connector interpreted in its own zone (Spec 13.04
    section 3.9). A MySQL Shell dump forced ``SET TIME_ZONE = '+00:00'`` on its dump sessions (``tzUtc: true``)
    whatever the connector's zone was, so the dump zone and the connector zone are different values and only the
    latter belongs here. ``timezone`` (the resolved dump zone) is the fallback for a caller that passes no flag."""
    return getattr(args, "source_timezone", None) or timezone


def load_data(args, timezone,schema_map, clickhouse_user=None, clickhouse_password=None, dry_run=False):

    if args.mysqlshell:
        return load_data_mysqlshell(args, timezone, schema_map, clickhouse_user=clickhouse_user, clickhouse_password=clickhouse_password, dry_run=dry_run)

    clickhouse_host = args.clickhouse_host
    clickhouse_port = args.clickhouse_port
    clickhouse_secure = args.clickhouse_secure
    ch_schema = args.clickhouse_database
    password = clickhouse_password
    password_option = shell_password_arg(password)
    config_file_option = shell_config_file_arg(args.clickhouse_config_file)
    session_zone = shlex.quote(str(load_timezone(args, timezone)))
    schema_file = args.dump_dir + '/*-schema.sql.gz'
    for files in glob.glob(schema_file):
        (schema, table_name) = parse_schema_path(files)
        # <db>.<table>-schema.sql.gz -> <db>.<table>.*dat.gz: strip the suffix only. Splitting the whole path on '-'
        # cut any directory or table name containing one, and the glob then found no data file (Spec 13.04 3.4).
        dfile = files[:-len('-schema.sql.gz')]
        print(f"{files}")
        data_files = glob.glob(glob.escape(dfile) + ".*dat.gz")
        columns = get_column_list(
            schema_map, schema, table_name, args.virtual_columns, transform=False)
        transformed_columns = get_column_list(
            schema_map, schema, table_name, args.virtual_columns, transform=True)
        for data_file in data_files:
            # double quote escape logic https://github.com/ClickHouse/ClickHouse/issues/10624
            structure = columns.replace(
                ",", " Nullable(String),")+" Nullable(String)"
            secure_option = "--secure" if clickhouse_secure else ""
            query_sql = (
                f"INSERT INTO {ch_schema}.{table_name}({columns})  "
                f"SELECT {transformed_columns} FROM input('{structure}') FORMAT CSV"
            ).replace("\\`", "`")
            cmd = (
                f"export TZ={session_zone}; gunzip --stdout {shlex.quote(str(data_file))}  | "
                f"{mydumper_csv_unescape_filter()} | clickhouse-client {config_file_option} "
                f"--use_client_time_zone 1 -h {shlex.quote(str(clickhouse_host))} "
                f"--port {shlex.quote(str(clickhouse_port))} {secure_option} "
                f"--query={shlex.quote(query_sql)} -u{shlex.quote(str(clickhouse_user))} "
                f"{password_option} -mn "
            )
            execute_load(cmd)


def shell_password_arg(password):
    """The clickhouse-client --password argument for a command run by bash: one shell word however the password
    is spelled (it was spliced as --password '<pw>', so a quote in it ended the word and the rest ran as shell
    syntax), and registered so every logged or raised copy of the command is redacted. Empty when None."""
    if password is None:
        return ""
    register_secret(password)
    return f"--password {shlex.quote(password)}"


def shell_config_file_arg(path):
    """The clickhouse-client --config-file argument as one shell word. Empty when None."""
    return "" if path is None else f"--config-file {shlex.quote(path)}"


_REGISTERED_SECRETS = set()


def register_secret(secret):
    """Register a secret so redact_password() can mask it by exact value.

    Redacting by parsing shell syntax is not reliable: shlex.quote() renders a
    password containing a single quote as a CONCATENATION of quoted segments
    (my'secret -> 'my'"'"'secret'), and one containing whitespace splits across
    tokens. Masking the known literal is exact however the shell quoted it.
    """
    if secret:
        _REGISTERED_SECRETS.add(str(secret))


def redact_password(cmd):
    """Return cmd with any registered secret and any --password value masked."""
    redacted = cmd
    # Longest first, so a secret containing another is masked whole.
    for secret in sorted(_REGISTERED_SECRETS, key=len, reverse=True):
        redacted = redacted.replace(secret, "****")
    # Fallback for values never registered: consume the whole shell word, which
    # may be several adjacent quoted/bare segments emitted by shlex.quote().
    redacted = re.sub(
        r"""(--password[=\s]+)((?:'[^']*'|"[^"]*"|[^\s'"]+)+)""",
        r"\1'****'",
        redacted,
    )
    return redacted


def execute_load(cmd):
    logging.info(redact_password(cmd))
    if args.dry_run:
        logging.info("dry-run not executing")
        return 
    (rc, result) = run_quick_command(cmd)
    logging.debug(result)
    if rc != '0':
        raise AssertionError("command " + redact_password(cmd) + " failed")


# A date-time declaration as the DDL translator emits it, and the Nullable wrapper the loader may be handed around
# one. ``DateTime64(p)``/``DateTime64(p, '<zone>')`` carry a precision; ``DateTime``/``DateTime('<zone>')`` do not.
NULLABLE_DECLARATION = re.compile(r"^Nullable\s*\((.*)\)$", re.IGNORECASE | re.DOTALL)
DATETIME64_DECLARATION = re.compile(r"^DateTime64\s*\(\s*(\d+)\s*(?:,\s*'[^']*'\s*)?\)$", re.IGNORECASE)
DATETIME_DECLARATION = re.compile(r"^DateTime\s*(?:\(\s*(?:'[^']*')?\s*\))?$", re.IGNORECASE)


def timestamp_input_datatype(datatype, timezone):
    """The input() declaration of a MySQL TIMESTAMP field, with the zone of the dump's text pinned in the type.

    A zone-less ``DateTime64(p)`` parses the dump's text in the ambient zone of the load -- the client zone
    (``use_client_time_zone``) or the server's when it is not set -- so the instant it stores moves when that zone
    changes, and a dump whose TIMESTAMP text is in one zone loads hours off in another. Declaring
    ``DateTime64(p, '<zone>')`` parses the text in ``<zone>``, the zone the loader resolved from the dump or from
    ``--source_timezone``, whatever the ambient zone is; the INSERT then converts that instant to the target
    column's own type, which keeps it (Spec 13.04 section 3.9).

    Only the zone of the TEXT is decided here, so a zone the schema translator already put on the declaration from
    ``--clickhouse_datetime_timezone`` is replaced, never kept: that flag decides the TARGET column's zone, and a
    ``tzUtc: true`` dump writes its TIMESTAMP text in UTC whatever the flag says (Spec 13.04 section 3.9). Only the
    precision of ``DateTime64(p)`` and a ``Nullable`` wrapper are carried over. A ``DATETIME`` column never reaches
    this function: its text travels as ``String`` and the server casts it into the target column.
    """
    text = (datatype or '').strip()
    if timezone is None or not str(timezone).strip():
        return text
    wrapper = NULLABLE_DECLARATION.match(text)
    declaration = wrapper.group(1).strip() if wrapper else text
    # an empty bracket (``Nullable()``) names no type: leave the declaration exactly as it was
    pinned = None if (wrapper is not None and not declaration) else _input_datatype_in_zone(declaration, timezone)
    if pinned is None:
        return text
    return f"Nullable({pinned})" if wrapper else pinned


def _input_datatype_in_zone(declaration, timezone):
    """``declaration`` with its zone argument set to ``timezone``, or None when it names no date-time type.

    The precision of ``DateTime64(p)`` survives -- ``DateTime64(6, '<any zone>')`` becomes
    ``DateTime64(6, '<timezone>')`` -- a ``DateTime`` keeps its whole seconds, and a declaration naming no zone at
    all gains one.
    """
    match = DATETIME64_DECLARATION.match(declaration)
    if match is not None:
        # the pattern only accepts the shapes the translator emits; anything else falls through unchanged
        return f"DateTime64({match.group(1)}, '{timezone}')"
    if DATETIME_DECLARATION.match(declaration) is not None:
        return f"DateTime('{timezone}')"
    if declaration == '':
        # the translator emits DateTime64(p) for TIMESTAMP; anything else zone-less is parsed at whole seconds
        return f"DateTime64(0, '{timezone}')"
    return None


def load_data_mysqlshell(args, timezone, schema_map, clickhouse_user=None, clickhouse_password=None, dry_run=False):

    clickhouse_host = args.clickhouse_host
    clickhouse_port = args.clickhouse_port
    clickhouse_secure = args.clickhouse_secure
    ch_schema = args.clickhouse_database

    schema_files = args.dump_dir + f"/{args.mysql_source_database}@*.sql"
    password = clickhouse_password
    password_option = shell_password_arg(password)
    config_file_option = shell_config_file_arg(args.clickhouse_config_file)
    session_zone = shlex.quote(str(load_timezone(args, timezone)))
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.threads) as executor:
        futures = []
        for file in glob.glob(schema_files):
            if not re.search(r'@[^.]+\.sql', file):
                continue

            (schema, table_name) = parse_schema_path_mysqlshell(file)
            dfile = args.dump_dir + '/'
            # sakila@store@@0.tsv.zst
            data_files = glob.glob(
                dfile + f"{schema}@{table_name}@*.tsv.zst") + glob.glob(dfile + f"{schema}@{table_name}.tsv.zst")
            # how MySQL Shell encoded each binary/BIT/spatial column (<db>@<table>.json next to <db>@<table>.sql)
            decode_columns = read_mysqlshell_decode_columns(file[:-len('.sql')] + '.json')
            if decode_columns is None and any(mysqlshell_binary_kind(c.get('mysql_datatype', ''))
                                              for c in schema_map.get(f"{schema}.{table_name}", [])):
                logging.warning(f"{file[:-len('.sql')]}.json not found: assuming MySQL Shell's default base64 "
                                f"encoding (useBase64: true) for the binary, BIT and spatial columns of {table_name}")
            columns = get_column_list(
                schema_map, schema, table_name, args.virtual_columns, transform=False, mysqlshell=args.mysqlshell)
            # DATETIME values are cast to the target table's own column types (datetime_clamp_expression), TIME
            # values are rendered only for a String target (time_text_expression)
            target_types = None
            if any(MYSQL_DATETIME_DATATYPE.match(c.get('mysql_datatype', '') or '')
                   or MYSQL_TIME_DATATYPE.match(c.get('mysql_datatype', '') or '')
                   for c in schema_map.get(f"{schema}.{table_name}", [])):
                target_types = target_column_types(args, clickhouse_user, clickhouse_password, ch_schema, table_name)
            transformed_columns = get_column_list(
                schema_map, schema, table_name, args.virtual_columns, transform=True, mysqlshell=args.mysqlshell,
                decode_columns=decode_columns,
                binary_handling_mode=getattr(args, 'binary_handling_mode', 'base64'),
                persist_raw_bytes=getattr(args, 'persist_raw_bytes', False), target_types=target_types)
            
            if args.truncate_tables:
                if not args.dry_run:
                    with get_connection(args, clickhouse_user, clickhouse_password) as conn:
                        clickhouse_execute_conn(conn, truncate_table_statement(ch_schema, table_name))
            for data_file in data_files:
                # double quote escape logic https://github.com/ClickHouse/ClickHouse/issues/10624
                column_metadata_list = schema_map[schema+"."+table_name]
                structure = ""
                for column in column_metadata_list:
                    logging.info(str(column))
                    if not is_loaded_column(column, args.virtual_columns):
                        continue
                    column_name = column['column_name'].replace('`', '\\`')
                    if structure != "":
                        structure += ", "
                    structure += " "+column_name + " "
                    datatype = column['datatype']
                    mysql_datetype = column['mysql_datatype']
                    if 'timestamp' in mysql_datetype.lower():
                        # the zone of the dump's TIMESTAMP text is pinned in the declared type, so the parsed instant
                        # does not depend on the ambient zone of the load (Spec 13.04 section 3.9)
                        escaped_datatype = f" {timestamp_input_datatype(datatype, timezone)}".replace("'","\\'")
                        if column['nullable'] == True:
                            structure += f" Nullable({escaped_datatype})"
                        else:
                            structure += f" {escaped_datatype}"
                    else:
                        if column['nullable'] == True:
                            structure += " Nullable(String)"
                        else:
                            structure += " String"

                secure_option = "--secure" if clickhouse_secure else ""
                query_sql = (
                    f"INSERT INTO {ch_schema}.{table_name}({columns})  "
                    f"SELECT {transformed_columns} FROM input('{structure}') FORMAT TSV"
                ).replace("\\`", "`")
                cmd = (
                    f"export TZ={session_zone}; zstd -d --stdout {shlex.quote(str(data_file))}  | "
                    f"clickhouse-client {config_file_option} --use_client_time_zone 1 "
                    f"--throw_if_no_data_to_insert=0  --max_partitions_per_insert_block=1000 "
                    f"-h {shlex.quote(str(clickhouse_host))} "
                    f"--port {shlex.quote(str(clickhouse_port))} {secure_option} "
                    f"--query={shlex.quote(query_sql)} -u{shlex.quote(str(clickhouse_user))} "
                    f"{password_option} -mn "
                )
                futures.append(executor.submit(execute_load, cmd))

        wait_for_loads(futures)


def quote_identifier(name):
    """Backtick-quote a ClickHouse identifier."""
    return "`" + name.replace("\\", "\\\\").replace("`", "\\`") + "`"


def truncate_table_statement(clickhouse_database, table_name):
    """TRUNCATE of ``table_name`` in the TARGET ClickHouse database (--clickhouse_database). The MySQL source schema
    name is never used here: it names the database the dump came from, which can be a different, live ClickHouse
    database."""
    # DESTRUCTIVE: --truncate_tables empties the target table before reload; the database is --clickhouse_database
    return f"TRUNCATE TABLE {quote_identifier(clickhouse_database)}.{quote_identifier(table_name)}"


def wait_for_loads(futures):
    """Raise the first load failure as soon as it happens. The loads still queued are cancelled (only those already
    running finish), so a failed load is not reported after every other table has been loaded."""
    for future in concurrent.futures.as_completed(futures):
        error = future.exception()
        if error is not None:
            for pending in futures:
                pending.cancel()
            raise error


def check_program_exists(name):
    p = Popen(['/usr/bin/which', name], stdout=PIPE, stderr=PIPE)
    p.communicate()
    return p.returncode == 0


def check_dependencies(args):
    """clickhouse-client is always required; zstd only for a util.dumpSchemas (--mysqlshell) load, since a mydumper
    load reads gzip. (``assert args.mysqlshell and ...`` failed every mydumper run.)"""
    # Explicit checks, not assert: assertions are stripped under python -O, and the
    # run would then fail later inside the pipeline with a confusing error.
    if not check_program_exists('clickhouse-client'):
        logging.error("clickhouse-client should be in the PATH")
        sys.exit(1)
    if args.mysqlshell and not check_program_exists('zstd'):
        logging.error("zstd should be in the PATH for util.dumpSchemas load")
        sys.exit(1)


def main():
    root = logging.getLogger()
    root.setLevel(logging.INFO)

    handler = logging.StreamHandler(sys.stdout)
    handler.setLevel(logging.INFO)
    formatter = logging.Formatter(
        '%(asctime)s - %(name)s - %(threadName)s - %(levelname)s - %(message)s')
    handler.setFormatter(formatter)
    root.addHandler(handler)

    parser = argparse.ArgumentParser(description='''
    Load a dump taking by mydumper or util.dumpSchemas to ClickHouse \n
    \n
    clickhouse-client should be in the PATH\n
    for --mysqlshell , zstd should be in the PATH
   ''')

    parser.add_argument('--clickhouse_host', help='CH host', required=True)
    parser.add_argument('--clickhouse_user', help='CH user', required=False)
    parser.add_argument('--clickhouse_password',
                        help='CH password (discouraged option use a configuration file)', required=False, default=None)
    parser.add_argument('--clickhouse_config_file',
                        help='CH config file either xml or yaml, default is ./clickhouse-client.xml', required=False, default='./clickhouse-client.xml')
    parser.add_argument('--clickhouse_port', type=int,
                        default=9000, help='ClickHouse port', required=False)
    parser.add_argument('--clickhouse_secure',
                        default=False, help='Use secure connection to ClickHouse', required=False)
    parser.add_argument('--clickhouse_database',
                        help='Clickhouse database name', required=True)
    parser.add_argument('--mysql_source_database',
                        help='MySQL source schema', required=True)
    parser.add_argument(
        '--dump_dir', help='Location of dump files', required=True)
    parser.add_argument('--threads', type=int, default=8,
                        help='Number of threads')
    parser.add_argument('--debug', dest='debug',
                        action='store_true', default=False)
    parser.add_argument('--schema_only', dest='schema_only',
                        action='store_true', default=False)
    parser.add_argument('--data_only', dest='data_only',
                        action='store_true', default=False)
    parser.add_argument('--use_regexp_parser',
                        action='store_true', default=False)
    parser.add_argument('--truncate_tables', dest='truncate_tables',
                        action='store_true', default=False)
    parser.add_argument('--dry_run', dest='dry_run',
                        action='store_true', default=False)
    parser.add_argument('--virtual_columns', help='bookkeeping columns left out of the INSERT; applies only to '
                        'columns the regexp translator appends, never to MySQL source columns',
                        nargs='+', default=['`_sign`', '`_version`', '`is_deleted`','`_is_deleted`'])
    parser.add_argument('--mysqlshell', help='using a util.dumpSchemas', dest='mysqlshell',
                        action='store_true', default=False)
    parser.add_argument('--rmt_delete_support', help='Use RMT deletes', dest='rmt_delete_support',
                        action='store_true', default=False)
    parser.add_argument('--clickhouse_datetime_timezone',
                        help='Timezone for CH date times', required=False, default=None)
    parser.add_argument('--source_timezone', default=None,
                        help="REQUIRED on every run: IANA region name (Area/Location such as America/Chicago, or UTC) of "
                             "the zone the source MySQL server stored the dump's TIMESTAMP text in: the connector's "
                             "database.connectionTimeZone. There is no default and no server-zone read. When the dump "
                             "records a zone, the flag must name the same zone or the load is refused.")
    parser.add_argument('--binary_handling_mode', choices=['bytes', 'base64', 'hex'], default='base64',
                        help='Set to the binary.handling.mode of the connector that streams into these tables, so '
                             'binary/varbinary/blob values are loaded in the text it stores: base64 = base64 text '
                             '(the connector default), bytes = lower-case hex, hex = upper-case hex. BIT and spatial '
                             'values are hex under every mode.')
    parser.add_argument('--persist_raw_bytes', action='store_true', default=False,
                        help='Set when the connector runs with persist.raw.bytes=true: binary/BIT/spatial values are '
                             'loaded as raw bytes instead of hex (for binary types only with --binary_handling_mode bytes)')
    global args
    args = parser.parse_args()
    # no run without an explicit zone flag: no UTC fallback, no server-zone guess (spec 11.02 section 3.2 step 1)
    check_source_timezone_flag(parser, args.source_timezone)
    schema = not args.data_only
    data = not args.schema_only
    timezone = None
    schema_map = {}
    clickhouse_user = args.clickhouse_user
    clickhouse_password = args.clickhouse_password

    # check parameters
    if args.clickhouse_password:
        logging.warning("Using password on the command line is not secure, please specify a config file ")
        assert args.clickhouse_user is not None, "--clickhouse_user must be specified"
    else:
        config_file = args.clickhouse_config_file
        (clickhouse_user, clickhouse_password) = resolve_credentials_from_config(config_file)

    check_dependencies(args)

    if schema:
        (timezone, schema_map) = load_schema(args,  clickhouse_user=clickhouse_user, clickhouse_password=clickhouse_password, dry_run=args.dry_run,
                                             datetime_timezone=args.clickhouse_datetime_timezone)
    if data:
        if timezone is None:
            (timezone, schema_map) = load_schema(args, clickhouse_user=clickhouse_user, clickhouse_password=clickhouse_password, dry_run=True)

        logging.debug(str(schema_map))
        load_data(args, timezone, schema_map, clickhouse_user=clickhouse_user, clickhouse_password=clickhouse_password,dry_run=args.dry_run)


if __name__ == '__main__':
    main()
    logging.info("Finished")
