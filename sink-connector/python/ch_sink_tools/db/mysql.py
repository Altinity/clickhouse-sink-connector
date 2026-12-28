from sqlalchemy import create_engine, event, text
from urllib.parse import quote_plus
import functools
import logging
import warnings
import os
import configparser
import pymysql
import pymysql as mysql
import pandas as pd

# MySQL ER_UNKNOWN_SYSTEM_VARIABLE: the server does not know a session
# variable, so the setting cannot be applied (MariaDB, MySQL before 5.7.8).
ER_UNKNOWN_SYSTEM_VARIABLE = 1193

binary_datatypes = ('blob', 'tinyblob', 'mediumblob', 'longblob', 'varbinary', 'binary', 'bit',
                    'point', 'geometry', 'linestring', 'geomcollection', 'geometrycollection',
                    'multilinestring', 'multipolygon', 'multipoint', 'polygon')


def is_binary_datatype(datatype):
    """True when the MySQL type keyword denotes bytes (spec 11.02 section 3.3).

    Accepts either information_schema DATA_TYPE ('varbinary') or a declared
    type ('varbinary(16)', 'bit(1)'): the length and attributes are stripped and
    the bare keyword is matched exactly. It must never substring-match: the
    labels of an enum('bit','blob') are user text, not a type.
    """
    base = datatype.lower().split('(', 1)[0].strip()
    return base in binary_datatypes


# The driver passes this literal word as the key column of a table that has no
# integer primary key; it is not a column name and must never be quoted as one.
NO_PRIMARY_KEY = 'NULL'


def quote_identifier(name):
    """``name`` as a MySQL backtick-quoted identifier; a backtick inside it is doubled."""
    return "`" + str(name).replace("`", "``") + "`"


def sql_literal(value):
    """``value`` as a single-quoted MySQL string literal.

    A quote is doubled rather than backslash-escaped: doubling is the one form that
    quotes correctly under both the default mode and NO_BACKSLASH_ESCAPES, where a
    backslash escapes nothing and a value holding a quote could break out of the
    literal. The backslash is doubled for the default mode (harmless under
    NO_BACKSLASH_ESCAPES, where it is a literal backslash either way)."""
    return "'" + str(value).replace("\\", "\\\\").replace("'", "''") + "'"


def mysql_error_code(exc):
    """The numeric MySQL error code of a driver exception, or None when it
    carries none.

    pymysql carries the code as ``args[0]``; SQLAlchemy wraps the original
    driver exception under ``.orig``."""
    for candidate in (exc, getattr(exc, "orig", None)):
        if candidate is None:
            continue
        args = getattr(candidate, "args", None)
        if args and isinstance(args[0], int):
            return args[0]
    return None


def validated_max_execution_time(max_execution_time):
    """``max_execution_time`` as whole milliseconds, or None to leave the
    session's value alone.

    ``0`` (the default) means unlimited, and the statement is still sent: a
    server-side global statement timeout the session inherited is cleared, so a
    long checksum query is not interrupted (MySQL error 3024). A negative value
    is refused."""
    if max_execution_time is None:
        return None
    value = int(max_execution_time)
    if value < 0:
        raise ValueError(f"max_execution_time must be 0 (unlimited) or more milliseconds, "
                         f"got {max_execution_time!r}")
    return value


def apply_max_execution_time(dbapi_connection, max_execution_time):
    """``SET SESSION max_execution_time = <N>`` on a raw DB-API connection.

    A server that does not know the variable (errno 1193, ER_UNKNOWN_SYSTEM_VARIABLE:
    MariaDB, MySQL before 5.7.8) keeps its own statement timeout; that one case
    is logged at DEBUG and the connection is used as it is. Every other error
    propagates: a real failure (a timeout such as 3024, an access error such as
    1045, a lost connection such as 2006) must never be hidden."""
    value = validated_max_execution_time(max_execution_time)
    if value is None:
        return
    cursor = dbapi_connection.cursor()
    try:
        cursor.execute(f"SET SESSION max_execution_time = {value}")
    except Exception as e:
        if mysql_error_code(e) != ER_UNKNOWN_SYSTEM_VARIABLE:
            raise
        logging.debug(f"MySQL server does not support max_execution_time (errno "
                      f"{ER_UNKNOWN_SYSTEM_VARIABLE}); the session keeps the server's statement timeout")
    finally:
        try:
            cursor.close()
        except Exception:
            # The statement's own error, if any, is already propagating: a close
            # failure on a dead connection must not replace it.
            logging.debug("could not close the cursor that applied max_execution_time", exc_info=True)


def _set_max_execution_time_on_connect(dbapi_connection, connection_record, max_execution_time):
    """SQLAlchemy ``connect`` listener: apply_max_execution_time() on the raw
    connection, before any statement of the caller runs on it."""
    apply_max_execution_time(dbapi_connection, max_execution_time)


def get_mysql_connection(mysql_host, mysql_user, mysql_passwd, mysql_port, mysql_database, max_execution_time=0):
    """A connected SQLAlchemy connection to MySQL.

    ``max_execution_time`` is the session statement timeout in milliseconds:
    ``0`` (the default) is unlimited, ``None`` leaves the server's own setting
    in place, and a negative value raises ValueError. The value is applied with
    ``SET SESSION max_execution_time`` on the connect event, so a server with a
    global statement timeout cannot interrupt a checksum query with error 3024
    (spec 13.02 section 3.2)."""
    max_execution_time = validated_max_execution_time(max_execution_time)
    url = 'mysql+pymysql://{user}:{passwd}@{host}:{port}/{db}?charset=utf8mb4'.format(
        host=mysql_host, user=quote_plus(mysql_user), passwd=quote_plus(mysql_passwd), port=int(mysql_port), db=mysql_database)
    # One statement only: pymysql connects with MULTI_STATEMENTS off, so a
    # second statement in init_command would not run at all. wait_timeout is
    # large enough for long-running flushes.
    engine = create_engine(url, connect_args={"init_command": "SET SESSION wait_timeout=28000"})
    if max_execution_time is not None:
        event.listen(engine, "connect", functools.partial(
            _set_max_execution_time_on_connect, max_execution_time=max_execution_time))
    conn = engine.connect()
    return conn

  
def get_tables_from_regex_sql(conn, no_wc,  mysql_database, include_tables_regex, exclude_tables_regex=None, non_partitioned_tables_only=False, include_partitions_regex=None):
    schema = mysql_database
    exclude_regex_clause = ""
    if exclude_tables_regex is not None:
         exclude_regex_clause = f"and table_name not rlike '{exclude_tables_regex}'"
    non_partitioned_tables_clause = ""
    if non_partitioned_tables_only:
        # information_schema.partitions holds one row with a NULL partition_name for a
        # table that is not partitioned, and one row per partition otherwise: a table
        # with a single partition has one row too, so count(*) = 1 let it through.
        # count(partition_name) skips NULLs, so it is 0 only for an unpartitioned table.
        non_partitioned_tables_clause = f" and (table_schema, table_name) in (select table_schema, table_name from information_schema.partitions where table_schema = '{schema}' group by table_schema, table_name having count(partition_name) = 0 )"
    partitioned_tables_clause = ''
    if include_partitions_regex is not None:
        partitioned_tables_clause = f" and (table_schema, table_name) in (select table_schema, table_name from information_schema.partitions where table_schema = '{schema}' and partition_name rlike '{include_partitions_regex}' group by table_schema, table_name having count(*) > 0 )"
        
    strCommand = f"select TABLE_SCHEMA as table_schema, TABLE_NAME as table_name from information_schema.tables where table_type='BASE TABLE' and table_schema = '{schema}' and table_name rlike '{include_tables_regex}' {exclude_regex_clause} {non_partitioned_tables_clause} {partitioned_tables_clause} order by 1"
    return strCommand


def get_tables_from_regex(conn, no_wc,  mysql_database, include_tables_regex, exclude_tables_regex=None, non_partitioned_tables_only=False,include_partitions_regex=None):
    if no_wc:
        return [[include_tables_regex]]
       
    strCommand = get_tables_from_regex_sql(conn, no_wc,  mysql_database, include_tables_regex, exclude_tables_regex=exclude_tables_regex, non_partitioned_tables_only=non_partitioned_tables_only, include_partitions_regex=include_partitions_regex)
    
    (rowset, rowcount) = execute_mysql(conn, strCommand)
    x = rowset

    return x


def get_partitions_from_regex(conn, mysql_database, include_tables_regex, exclude_tables_regex=None, include_partitions_regex=None, non_partitioned_tables_only=False, limit=None):
    
    table_sql =  get_tables_from_regex_sql(conn, False,  mysql_database, include_tables_regex, exclude_tables_regex=exclude_tables_regex, non_partitioned_tables_only=non_partitioned_tables_only)
    
    include_regex_clause = ""
    if include_partitions_regex is not None:
         include_regex_clause = f"and partition_name rlike '{include_partitions_regex}'"
    
    limit_clause = ""
    if limit:
        limit_clause = f"limit {limit}"
    strCommand = f"select TABLE_SCHEMA as table_schema, TABLE_NAME as table_name, PARTITION_NAME as partition_name, PARTITION_EXPRESSION as partition_expression from information_schema.partitions where table_schema = '{mysql_database}' {include_regex_clause} and (table_schema, table_name) IN ({table_sql}) order by 1,2,3 {limit_clause}"
    (rowset, rowcount) = execute_mysql(conn, strCommand)
    x = rowset

    return x


def get_table_partition_key(conn, database, table):
    partitions = get_partitions_from_regex(conn,  database, '^'+table+'$', limit=1)
    # by column name through mappings() (SQLAlchemy 2.x rows are tuples, spec 13.06 D-13.06-9)
    partitions = partitions.mappings().fetchall()
    if len(partitions) > 0:
        for partition in partitions:
            partition_name = partition['partition_name']
            partition_expression = partition['partition_expression']
            if partition_name is not None:
                return partition_expression
    return None
            

def mysql_execute_df(conn, sql):
    logging.debug(sql)
    cursor = conn.connection.cursor()
    try:
        cursor.execute( sql )
        names = [ x[0] for x in cursor.description]
        rows = cursor.fetchall()
        return pd.DataFrame( rows, columns=names)
    finally:
        if cursor is not None:
            cursor.close()


def execute_mysql(conn, strSql):
    """
    # -- =======================================================================
    # -- Connect to the SQL server and execute the command
    # -- =======================================================================
    """
    logging.debug("SQL="+strSql)
    rowset = None
    with warnings.catch_warnings(record=True) as w:
        warnings.simplefilter('always')
        rowset = conn.execute(text(strSql))
        rowcount = -1
    if len(w) > 0:
        logging.warning("SQL warnings : "+str(len(w)))
        logging.warning("first warning : "+str(w[0].message))

    return (rowset, rowcount)


def resolve_credentials_from_config(config_file):
    assert config_file is not None, "A config file --default_file must be passed if --password is not specified"
    config_file = os.path.expanduser(config_file)
    assert os.path.isfile(config_file), f"Path {config_file} must exist"
    assert config_file.endswith(".cnf"), f"Supported configuration extensions .cnf"
    # ini file read
    config = configparser.ConfigParser()
    config.read(config_file)
    assert  'client' in config, f"Expected a [client] section in f{config_file}"
    mysql_user = config['client']['user']
    mysql_password = config['client']['password']
    logging.debug(f"mysql_user {mysql_user} mysql_password ****")
    return (mysql_user, mysql_password)


def estimate_table_count(conn, mysql_table, where, pk, min_pk, max_pk):
    sql = (f"explain select * from {quote_identifier(mysql_table)} where ({where}) "
           f"and {quote_identifier(pk)} between {int(min_pk)} and {int(max_pk)}")
    df = mysql_execute_df(conn, sql)
    head = df.head(1)
    count = int(head['rows'].iloc[0])
    return count


def get_min_max_pk_value(conn, mysql_table, pk, where):
    if not pk or pk == NO_PRIMARY_KEY:
        return (None, None)
    sql = (f"select min({quote_identifier(pk)}) as min_pk, max({quote_identifier(pk)}) as max_pk "
           f"from {quote_identifier(mysql_table)} where {where}")
    df = mysql_execute_df(conn, sql)
    head = df.head(1)
    if head['max_pk'].isnull().values.any():
        return (None, None)
    min_pk = int(head['min_pk'].iloc[0])
    max_pk = int(head['max_pk'].iloc[0])
    return (min_pk, max_pk)


def mysql_columns(conn, mysql_database, mysql_table, pk, ignore_pk=True):
    if ignore_pk:
        not_equal_pk = f"and column_name <> {sql_literal(pk)}"
    else:
        not_equal_pk = ""
    sql = (f"select column_name as COLUMN_NAME from information_schema.columns where table_schema={sql_literal(mysql_database)} "
           f"and table_name = {sql_literal(mysql_table)} {not_equal_pk} order by ORDINAL_POSITION")
    df = mysql_execute_df(conn, sql)
    logging.debug('Columns \n' + df.to_string(index=False))
    list = df['COLUMN_NAME'].to_list()
    return list


def mysql_pk_columns(conn, mysql_database, mysql_table, is_integer=True):
    where_integer = ""
    if is_integer:
        where_integer = " and data_type like '%int%'" 
    sql = (f"select column_name as COLUMN_NAME from information_schema.columns where table_schema={sql_literal(mysql_database)} "
           f"and table_name = {sql_literal(mysql_table)} and column_key='PRI' {where_integer} order by ORDINAL_POSITION")
    df = mysql_execute_df(conn, sql)
    logging.debug('PK columns \n' + df.to_string(index=False))
    list = df['COLUMN_NAME'].to_list()
    return list


def mysql_columns_by_data_type(conn, mysql_database, mysql_table, data_types):
    """Names of the table's columns whose information_schema DATA_TYPE is one of
    ``data_types`` (bare keywords such as 'timestamp'), in ordinal order."""
    quoted = ",".join(sql_literal(data_type) for data_type in data_types)
    sql = (f"select column_name as COLUMN_NAME from information_schema.columns where table_schema={sql_literal(mysql_database)} "
           f"and table_name = {sql_literal(mysql_table)} and data_type in ({quoted}) order by ORDINAL_POSITION")
    df = mysql_execute_df(conn, sql)
    return df['COLUMN_NAME'].to_list()


def mysql_column_names(conn, mysql_database, mysql_table):
    """Names of every column of the table, in ordinal order: the source column
    set the replica side compares against (spec 11.02 section 3.3)."""
    sql = (f"select column_name as COLUMN_NAME from information_schema.columns where table_schema={sql_literal(mysql_database)} "
           f"and table_name = {sql_literal(mysql_table)} order by ORDINAL_POSITION")
    df = mysql_execute_df(conn, sql)
    return df['COLUMN_NAME'].to_list()


def divide_table_into_even_chunks(conn, mysql_table, chunk_size, pk, where):
    if not pk:
         yield {}
         return 
    (min_pk_value, max_pk_value) = get_min_max_pk_value(conn, mysql_table, pk, where)
    if min_pk_value is None:
        logging.debug(f"No data in {mysql_table}")
        return
    table_rowcount = estimate_table_count(conn, mysql_table, where, pk, min_pk_value, max_pk_value)
    lower_bound = int(min_pk_value)

    nb_chunks = int(table_rowcount / chunk_size)+1
    logging.debug(f"nb_chunks = {nb_chunks}")
    logging.debug(f"lower_bound {lower_bound} max_pk_value {max_pk_value}")
    chunk_step = int((max_pk_value - min_pk_value) / nb_chunks)+1

    upper_bound = lower_bound - 1
    logging.debug(f"lower_bound {lower_bound} max_pk_value {max_pk_value} chunk_step {chunk_step}")
 
    while lower_bound <= max_pk_value:
        lower_bound = upper_bound + 1
        upper_bound = lower_bound + chunk_step
        chunk = {}
        chunk['min_pk'] = lower_bound
        chunk['max_pk'] = upper_bound

        # we need to make sure there is data in the chunk, as CH wants data on insert in a pipe
        # we can use that to find a better minimum
        quoted_pk = quote_identifier(pk)
        sql = (f"select {quoted_pk} from {quote_identifier(mysql_table)} where ({where}) "
               f"and {quoted_pk} between {lower_bound} and {upper_bound}  order by {quoted_pk} limit 1")
        df = mysql_execute_df(conn, sql)
        index = df.index
        number_of_rows = len(index)
        if number_of_rows > 0 :
            head = df.head(1)
            chunk['min_pk'] = int(head[pk].iloc[0])
            yield chunk
    logging.debug(f"Estimated table row count {table_rowcount}")
