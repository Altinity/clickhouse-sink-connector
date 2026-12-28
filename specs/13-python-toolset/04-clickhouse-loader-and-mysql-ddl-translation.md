# Spec 13.04: ClickHouse Snapshot Loader and MySQL-to-ClickHouse DDL Translation

## 1. Executive Summary & Purpose

`clickhouse_loader` is the **snapshot load** step of the non-streaming toolset. It runs after the dump (Spec
13.03) and before the streaming connector takes over. It reads a MySQL Shell dump (`--mysqlshell`, the only
layout the in-tree dumper produces) or a mydumper dump. For every table it translates the MySQL
`CREATE TABLE` text into a ClickHouse `ReplacingMergeTree` DDL, creates the database and tables through
`clickhouse_driver`, and pipes every data chunk through a shell pipeline
(`zstd -d | clickhouse-client --query "INSERT ... SELECT ... FROM input(...) FORMAT TSV"`, or
`gunzip | sed | sed | clickhouse-client ... FORMAT CSV` for mydumper). `ch-mysql-resync` (Spec 11.04) drives
the same program once per table with `--mysqlshell --data_only --rmt_delete_support`.

The DDL translator has two implementations. The ANTLR translator (`convert_to_clickhouse_table_antlr`, a
hand-written listener over the generated MySQL grammar) is always tried first. The regexp translator is
used only when ANTLR raises. The `--use_regexp_parser` flag is ignored.

This spec records the behaviour as built in both copies (legacy `db_load/` and packaged `ch_sink_tools/`).
It also covers the column type override configuration and reconciler under `ch_sink_tools/config/`, which
only the PostgreSQL dumper consumes today. The most consequential findings:

- **Keyless tables (S1, fixed).** A table without a `PRIMARY KEY` used to be created as
  `ReplacingMergeTree ... ORDER BY tuple()`, which merges and `FINAL` collapse to one row. The ANTLR
  translator now derives the sorting key exactly as the streaming DDL path does: the first `UNIQUE` key when
  all its columns are `NOT NULL`, otherwise every stored column, with `allow_nullable_key=1` when one of them
  is nullable (§3.12). The regexp fallback refuses a keyless table.
- **Dump time zone (S1, fixed).** The packaged copy used to pick a random zone from an unsorted set (a
  January `'+00:00'` gave a DST zone for 4 of 10 hash seeds). Both copies now map a MySQL zone value
  deterministically (`UTC`, a fixed-offset `Etc/GMT±N` zone or a named zone), and the MySQL Shell zone comes
  from the dump's `@.json` `tzUtc` flag. Every run requires `--source_timezone` (exit 2 without it); a dump zone that cannot be determined is refused unless the flag names it; nothing falls back to UTC (§3.9).
- **Binary values (S1, fixed).** The decode transform used to test the translated type (`String`) and never
  ran, so binary, BIT and spatial columns received MySQL Shell's base64 text. The loader now renders them in
  the connector's representation, selected by `--binary_handling_mode` and `--persist_raw_bytes` (both default
  to the connector's defaults: base64 text) and decoded as the dump's per-table metadata says (§3.7.1).
- **Pipeline failures (S1, fixed).** Load pipelines now run under `bash -o pipefail`, so a failing
  decompressor or `sed` stage fails the load with a non-zero exit (§3.10). The loader still never compares
  loaded row counts with the dump (D-13.04-19).
- **Other S1 defects (fixed).** A `-` in a mydumper `--dump_dir` no longer hides the data files. A source
  column named `_sign` or `_is_deleted` is loaded, and a source column that collides with an appended
  bookkeeping column is refused loudly. A lower-case `null` modifier is recorded as nullable.
- **Generated columns (S1, fixed).** The MySQL expression used to be copied verbatim as `MATERIALIZED`, so a
  bit operator (`&`, `<<`, which ClickHouse lacks) failed the CREATE and the whole load (`Code: 62`, observed
  on a real schema). A generated column is now `DEFAULT <expression>` (as in the streaming DDL path). The
  expression is passed through as written, except the constructs ClickHouse rejects, which are translated on the
  parse tree with MySQL's value: charset introducers, the bit operators (with MySQL precedence),
  `CONVERT(... USING ...)` and `IFNULL`/`COALESCE` of a string and a number or date. Where ClickHouse would
  compute a different value (a bit operator on a non-integer operand, CONVERT/IFNULL text of a floating-point
  column) the table is refused loudly (D-13.04-33, §3.16).
- **Divergence from the streaming connector (S2).** ENUM becomes `Enum8` (the stream uses `String`), and
  DATETIME/TIMESTAMP carry no zone (the stream uses `'UTC'`). BIT(1) became `String` (the stream uses
  `Bool`); that part is fixed.
- **Destructive and credential defects (S2).** `--truncate_tables` truncates
  `<mysql_source_database>.<table>`, not the target database. Credentials leak in three ways: the packaged
  copy logs the password and breaks on a quote in it (FM-11.05-1), the legacy copy puts it in the failure
  exception (FM-11.05-2), and the legacy copy puts a config-file password on the `clickhouse-client` argv.

Snapshot version semantics are correct. Every loaded row gets `_version = 0` from the column `DEFAULT`, and
`is_deleted = 0` (or `_sign = 1`). Every streamed version is strictly positive (Spec 02.01), so streamed
rows always outrank snapshot rows, and a snapshot row never ties a streamed one. The same property means a
re-load into a table that already holds streamed rows cannot repair them (§3.11).

---

## 2. Codebase Mapping on 2.11.0

| Concern | Legacy copy | Packaged copy |
|---|---|---|
| Loader CLI, schema phase, data phase | `sink-connector/python/db_load/clickhouse_loader.py` (655 lines) | `sink-connector/python/ch_sink_tools/db_load/clickhouse_loader.py` (623 lines) |
| ANTLR entry point (`convert_to_clickhouse_table_antlr`, `MyErrorListener`) | `sink-connector/python/db_load/mysql_parser/mysql_parser.py` | `sink-connector/python/ch_sink_tools/db_load/mysql_parser/mysql_parser.py` |
| Hand-written translator listener (type mapping, engine, keys) | `sink-connector/python/db_load/mysql_parser/CreateTableMySQLParserListener.py` | `sink-connector/python/ch_sink_tools/db_load/mysql_parser/CreateTableMySQLParserListener.py` |
| Generated parser (public entry `MySqlParser.sqlStatements`, out of scope) | `sink-connector/python/db_load/mysql_parser/MySqlParser.py`, `sink-connector/python/db_load/mysql_parser/MySqlLexer.py`, `sink-connector/python/db_load/mysql_parser/MySqlParserListener.py` | byte-identical copies under `sink-connector/python/ch_sink_tools/db_load/mysql_parser/` |
| Grammar sources and generator | `sink-connector/python/antlr_grammars/mysql/MySqlParser.g4`, `sink-connector/python/antlr_grammars/mysql/MySqlLexer.g4`, `sink-connector/python/build_grammars.sh` (writes the legacy directory only) | same grammar |
| Binary-type predicate `is_binary_datatype` | `sink-connector/python/db/mysql.py:11-25` | `sink-connector/python/ch_sink_tools/db/mysql.py:10-17` (substring-based, diverges) |
| Driver connection, statement execution, credential file | `sink-connector/python/db/clickhouse.py:9-72` | `sink-connector/python/ch_sink_tools/db/clickhouse.py:9-69` |
| Column type override model | none | `sink-connector/python/ch_sink_tools/config/column_type_overrides.py` |
| Override reconciler | none | `sink-connector/python/ch_sink_tools/config/override_reconciler.py` |
| Override consumer (PostgreSQL only) | none | `sink-connector/python/ch_sink_tools/db_dump/postgres_dumper.py`, `sink-connector/python/ch_sink_tools/db_load/postgres_type_mapper.py` |
| Programmatic caller | `sink-connector/python/db_load/mysql_resync.py` | `sink-connector/python/ch_sink_tools/db_load/mysql_resync.py` (`loader_command`, `run_loader`) |
| Unit tests | `sink-connector/python/db_load/tests/test_clickhouse_loader_unit.py` (legacy only), `sink-connector/python/db_load/tests/test_loader_failure_modes.py` (both copies), `sink-connector/python/db_load/tests/test_loader_d2_fixes.py` (both import names; D-13.04-38..42) | none |
| Entry points | `sink-connector/python/test_db.sh` (`python db_load/clickhouse_loader.py`) | `ch-mysql-load` in `sink-connector/python/pyproject.toml:49` |
| Docker image (does not contain the loader) | `sink-connector/python/Dockerfile_db_load` | n/a |
| Streaming DDL path used for comparison | `sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/parser/DataTypeConverter.java`, `sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/ddl/parser/MySqlDDLParserListenerImpl.java` | |
| Streaming auto-create used for comparison | `sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/operations/ClickHouseAutoCreateTable.java` | |

Line anchors used throughout. L means the legacy loader, P the packaged loader, and LS the listener. The
listener is identical in both copies except for the import lines 2-4. The anchors refer to the 2.11.0 sources,
before the fixes of D-13.04-1 to D-13.04-7 and D-13.04-28. Code added by those fixes is cited by function
name: in `checksum_common.py` `get_unix_timezone_from_mysql_timezone` (moved there by FM-13.04-27), in the loader `find_mysqlshell_dump_timezone`,
`is_loaded_column`, `mysqlshell_binary_kind`, `read_mysqlshell_decode_columns` and
`mysqlshell_column_expression`; in the listener `UnsafeTableDefinitionError`, `index_column_names`,
`exitUniqueKeyTableConstraint` and `sorting_key`.

| Function | Legacy (L) | Packaged (P) |
|---|---|---|
| `run_command` (dead) | L28-44 | P28-44 |
| `run_quick_command` | L47-60 | P47-60 |
| `get_connection` | L63-66 | P63-66 |
| `parse_schema_path`, `parse_schema_path_mysqlshell` | L69-86 | P69-86 |
| `find_primary_key`, `find_dump_timezone`, `find_create_table`, `find_partitioning_options` | L89-130 | P89-130 |
| `convert_to_clickhouse_table_regexp` | L133-246 | P133-246 |
| `convert_to_clickhouse_table` (selector) | L249-265 | P249-265 |
| `get_unix_timezone_from_mysql_timezone` (moved to `checksum_common.py`, FM-13.04-27) | L268-284 | P268-285 |
| `load_schema` / `load_schema_mysqlshell` | L287-330 / L333-377 | P288-331 / P334-378 |
| `get_column_list` | L380-405 | P381-406 |
| `load_data` (mydumper data path) | L408-441 | P409-441 |
| `register_secret`, `redact_password` | L444-472 | absent |
| `execute_load` | L475-483 | P444-452 |
| `load_data_mysqlshell` | L486-554 | P455-522 |
| `check_program_exists` | L557-560 | P525-528 |
| `main` | L563-650 | P531-618 |

---

## 3. Contract (Behaviour as Built)

### 3.1 Entry points and which copy runs where

| Invocation | Copy | Notes |
|---|---|---|
| `ch-mysql-load ...` (installed wheel) | packaged | `pyproject.toml:49` → `ch_sink_tools.db_load.clickhouse_loader:main` |
| `ch-mysql-resync patch` | packaged by default | `mysql_resync.loader_command` runs `python -m ch_sink_tools.db_load.clickhouse_loader` unless `--loader-cmd` is given. Fixed arguments: `--mysqlshell --data_only --rmt_delete_support --clickhouse_host H --clickhouse_port P --clickhouse_database <restore db> --mysql_source_database <schema> --dump_dir <per-table hard-link dir> --threads N --clickhouse_config_file <cfg>`. `--truncate_tables` is deliberately never passed (11.04 §3, because of D-13.04-8). |
| `python db_load/clickhouse_loader.py ...` | legacy | `test_db.sh`, and `--loader-cmd` overrides |
| Unit tests | legacy (except one packaged redaction test, which is skipped) | §5.1 |
| `Dockerfile_db_load` | none | The image installs `clickhouse-client` and `mysql-shell` with entrypoint `mysqlsh`. No Python and no loader are included. |

`main()` is also the import-time contract: `execute_load` reads the module global `args` (L477/P446). That
global is set only by `main()` (`global args`, L619/P587). Calling `load_data*` from another module without
setting `module.args` raises `NameError`. The unit tests set it by hand.

### 3.2 Command-line interface (identical flag set in both copies, L581-618 / P549-586)

| Flag | Type | Default | Effect | Honoured? |
|---|---|---|---|---|
| `--clickhouse_host` | str | required | `-h` for clickhouse-client, `host=` for the driver | yes |
| `--clickhouse_user` | str | `None` | User. Must be set when `--clickhouse_password` is given (an `assert`, L631/P599). Otherwise the user comes from the config file. | yes |
| `--clickhouse_password` | str | `None` | Password. When given, the config file is **not** parsed for credentials. A warning is logged. | yes (D-13.04-11/12) |
| `--clickhouse_config_file` | str | `'./clickhouse-client.xml'` | (a) Without `--clickhouse_password`, `resolve_credentials_from_config` reads `<user>`/`<password>` (XML root children) or `config.user`/`config.password` (YAML). (b) It is **always** passed to every clickhouse-client as `--config-file`, because the default is never `None` (L423-424/P423-424). | yes; the default always applies |
| `--clickhouse_port` | int | `9000` | driver `port=`, clickhouse-client `--port` | yes |
| `--clickhouse_secure` | **str** (no `type`/`action`) | `False` | Truthiness of the string: any non-empty value, including `False`, enables `--secure` and `secure=True` | partly (D-13.04-21) |
| `--clickhouse_database` | str | required | Target database. Used for the driver connection that creates tables, and in `INSERT INTO <db>.<table>`. With `--mysqlshell` it is the database created. | yes, except mydumper `CREATE DATABASE` and `--truncate_tables` (D-13.04-8/20) |
| `--mysql_source_database` | str | required | Source schema. Builds the schema-file globs (`<db>@*.sql`, `<db>-schema-create.sql.gz`). Also the database in `truncate table <db>.<t>`. | yes |
| `--dump_dir` | str | required | Dump directory. Concatenated into globs and into shell commands without quoting. | yes |
| `--threads` | int | `8` | `ThreadPoolExecutor(max_workers=threads)` for mysqlshell chunks. The mydumper data path is sequential and ignores it. | yes |
| `--debug` | flag | False | Parsed, never read. The root logger is fixed at INFO. | no |
| `--schema_only` | flag | False | Skip the data phase | yes |
| `--data_only` | flag | False | Skip schema creation. The schema is still re-parsed with `dry_run=True` to build the column map (L645-647). | yes |
| `--use_regexp_parser` | flag | False | Passed to `convert_to_clickhouse_table`, whose use of it is commented out (L255-256) | no |
| `--truncate_tables` | flag | False | mysqlshell only: ``TRUNCATE TABLE `<clickhouse_database>`.`<table>` `` before loading each table (`truncate_table_statement`; both names backtick-quoted, never the MySQL source schema) | yes (D-13.04-8 fixed, D-13.04-38) |
| `--dry_run` | flag | False | Schema SQL is not executed and clickhouse-client commands are logged but not run. Database/table creation is skipped. | yes |
| `--virtual_columns` | list (`nargs='+'`) | `` `_sign` `_version` `is_deleted` `_is_deleted` `` (backticked) | Names excluded from the INSERT column list and the input structure. The match is on the backticked spelling. It applies only to column dicts not marked `source_column`, i.e. the bookkeeping columns the regexp translator lists; a MySQL column from the ANTLR translator is always loaded (§3.7.1). | only for regexp-translated tables |
| `--mysqlshell` | flag | False | Selects the MySQL Shell layout. Without it the mydumper layout is used. | yes; mydumper mode fails the zstd assertion (D-13.04-14) |
| `--rmt_delete_support` | flag | False | `ReplacingMergeTree(_version, is_deleted)` plus an `is_deleted UInt8 DEFAULT 0` column. Without the flag: `ReplacingMergeTree(_version)` plus `_sign Int8 DEFAULT 1`. | yes |
| `--clickhouse_datetime_timezone` | str | `None` | Appends `,'<tz>'` to every `DateTime64(p)` from DATETIME/TIMESTAMP (ANTLR only). Not used by the `--data_only` re-parse. **Target column type only**: it never decides the zone `input()` parses the dump's `TIMESTAMP` text in — that zone is the dump's own (§3.9, D-13.04-43). | schema phase only |
| `--source_timezone` | str | `None` | IANA region name (`Area/Location`, or `UTC`) of the zone the source MySQL server stored the dump's `TIMESTAMP` text in, i.e. the connector's `database.connectionTimeZone`. Checked by `validate_timezone`, the rule the checksum tools' `--source_timezone` uses. Required on every run (exit 2 without it, §3.9); when the dump records a zone, the flag must name the same zone or the load is refused. | both layouts; resolved before any DDL |
| `--binary_handling_mode` | `bytes`/`base64`/`hex` | `base64` | Mirror of the streaming connector's `binary.handling.mode`; set it to the value of the connector that streams into the tables when that connector runs a non-default mode. Selects how binary/varbinary/blob values of a MySQL Shell dump are rendered: base64 text, lower-case hex or upper-case hex. BIT and spatial values are hex under every mode (§3.7.1). The default is the connector's own default (base64, Spec 07.05 §3.2) and the checksum tools' default (Spec 11.02 §3.6), so a dump, the stream into the same tables and a checksum of them agree with no flags. | mysqlshell path |
| `--persist_raw_bytes` | flag | False | Mirror of the connector's `persist.raw.bytes`: load the decoded bytes instead of lower-case hex (binary types only under `--binary_handling_mode bytes`; BIT and spatial always) | mysqlshell path |

There are no environment variables. `TZ` is **set** inside every shell command (§3.9), never read.

### 3.3 Credentials (`main`, L628-634 / P596-602; `db/clickhouse.py`)

1. If `--clickhouse_password` is given, user and password come from the CLI.
2. Otherwise `resolve_credentials_from_config(--clickhouse_config_file)` runs. It asserts that the file
   exists and has extension `.xml`/`.yml`/`.yaml`. For XML it reads `root.findtext('user')` and
   `root.findtext('password')`, the direct children of the root element (the clickhouse-client XML shape).
   For YAML it reads `['config']['user']` and `['config']['password']`. That is **not** the clickhouse-client
   YAML shape, whose keys are top level, so a working client YAML raises `KeyError: 'config'`. The packaged
   copy logs the password at DEBUG (`ch_sink_tools/db/clickhouse.py:68`). The loader's handler is INFO, so
   this is not emitted by the loader.
3. The driver gets `user`/`password` (L63-66). The packaged `clickhouse_connection` maps a `None` password
   to `""`.
4. clickhouse-client gets the credentials in three different ways:
   - Legacy, both data paths: `-u<user> --password <shlex.quote(resolved password)>`. This is done **even
     when the password came from the config file**, so it appears on the process argv (D-13.04-13). The
     legacy copy registers the secret so that logged commands are masked (L420, L497, L459-472).
   - Packaged mydumper path (`load_data`): `--password '<resolved password>'`, single-quoted without
     escaping (P421).
   - Packaged mysqlshell path: `--password '<args.clickhouse_password>'` (P463-466), CLI password only. With
     config-file credentials no `--password` is emitted and clickhouse-client reads the `--config-file`.
     `-u<user>` is still emitted.

### 3.4 Dump layouts, discovery and name parsing

**MySQL Shell layout (`--mysqlshell`)**, as written by `util.dumpTables` (Spec 13.03 §3.9):

- Schema files: `glob(<dump_dir>/<mysql_source_database>@*.sql)` (L349-351/P350-352). A file is kept only if
  `re.search(r'@[^.]+\.sql', path)` matches (L357/P358), which excludes `<db>@<t>.triggers.sql`. The name is
  parsed by `parse_schema_path_mysqlshell`: strip `.sql`, then `db = split('@')[0]` and
  `table = split('@')[1]`. Percent-encoded identifiers (MySQL Shell encodes special characters) are **not**
  decoded, so the ClickHouse table name is the encoded file name.
- Data files per table: `glob(<dump_dir>/<db>@<table>@*.tsv.zst) + glob(<dump_dir>/<db>@<table>.tsv.zst)`
  (L511-512/P479-480). This covers chunked (`@0`, `@@N` last chunk), partitioned (`@<partition>@N`) and
  unchunked dumps. `.tsv.gz` or uncompressed `.tsv` dumps match nothing, so zero rows are loaded silently
  (D-13.04-19).
- If no schema file is found, `load_schema_mysqlshell` raises `FileNotFoundError` naming the wildcard it
  searched (`<dump_dir>/<mysql_source_database>@*.sql`). It used to log `Cannot find schema files` and return
  `None`, so `main` failed on tuple unpacking with `TypeError: cannot unpack non-iterable NoneType object`
  (D-13.04-19, fixed by D-13.04-41).

**mydumper layout (no `--mysqlshell`)**:

- Database file: `<dump_dir>/<mysql_source_database>-schema-create.sql.gz` (L296-297), executed verbatim.
- Schema files: `glob(<dump_dir>/*-schema.sql.gz)` for **all** databases in the directory, not only
  `--mysql_source_database`. `parse_schema_path` takes the file name and strips `-schema.sql.gz`. Then
  `db = split('.')[0]` and `table = split('.')[1]`, so dots in names truncate the table name.
- Data files: the schema file path minus its `-schema.sql.gz` suffix, glob-escaped, plus `.*dat.gz`, i.e.
  `<dump_dir>/<db>.<table>.*dat.gz`. A `-` (or a glob metacharacter) in `--dump_dir` or in a table name no
  longer matters. Before the fix the whole path was split on `-`, so `dump-mydumper/` gave 0 commands and
  exit 0 (D-13.04-5, fixed).

Glob results are unsorted, in filesystem order, so table and chunk order are not deterministic.

### 3.5 Phase order (`main`, L563-650 / P531-618)

1. A root logger handler is set up (INFO, stdout, format
   `%(asctime)s - %(name)s - %(threadName)s - %(levelname)s - %(message)s`). Arguments are parsed.
2. Credentials (§3.3).
3. Dependency checks (`check_dependencies`), explicit `RuntimeError`s, never `assert`s:
   - `check_program_exists('clickhouse-client')` (runs `/usr/bin/which`).
   - `zstd` is checked only when `--mysqlshell` is set. The old
     `assert args.mysqlshell and check_program_exists('zstd')` was false whenever `--mysqlshell` was absent, so
     the mydumper mode always stopped with `AssertionError: zstd should be in the PATH for util.dumpSchemas load`
     (D-13.04-14, fixed by D-13.04-39).
   `assert` was itself the defect: an assertion is stripped under `python -O`, so the run continued and failed
   later, inside the pipeline, with an error that named no missing program. The same rule the sibling
   `mysql_dumper.py` states ("explicit checks, not assert").
4. If not `--data_only`: `load_schema(dry_run=--dry_run, datetime_timezone=--clickhouse_datetime_timezone)`
   returns `(unix_tz, schema_map)`.
5. If not `--schema_only`: if the schema phase was skipped, `load_schema(..., dry_run=True)` re-parses the
   schema files to rebuild `schema_map`, without the datetime zone. Then `load_data(...)` runs.
6. `logging.info("Finished")` runs only under `__main__`. The process exits 0 if no exception escaped.

`schema_map` maps `"<db>.<table>"` to the list of column dicts returned by the translator (§3.14).

### 3.6 Schema phase

**mysqlshell** (`load_schema_mysqlshell`, L333-377 / P334-378):

```
-- driver connection, database='default'
create database if not exists <clickhouse_database>        -- unquoted; any exception is logged at ERROR and swallowed
-- driver connection, database=<clickhouse_database>
<translated CREATE TABLE ...>                              -- one statement per schema file, sequential, same connection
```

The dump zone is read from `<dump_dir>/@.json` by `find_mysqlshell_dump_timezone` before any table is created
(§3.9), before the database is created, so a refused zone leaves nothing behind. Statements run through `clickhouse_execute_conn`
(`cursor.execute` + `fetchall`). The first failing `CREATE TABLE` raises out of `main`, so later tables are
not created and the process exits 1.

**mydumper** (`load_schema`, L287-330 / P288-331):

```
-- driver connection, database='default'
<contents of <src_db>-schema-create.sql.gz verbatim>        -- e.g. CREATE DATABASE /*!32312 IF NOT EXISTS*/ `mydb` /*!40100 ... */;
-- driver connection, database=<clickhouse_database>
<translated CREATE TABLE ...>
```

The database created is the **source** name from the dump, not `--clickhouse_database`. The `IF NOT EXISTS`
sits inside a MySQL version comment, which ClickHouse treats as a comment. Re-runs therefore fail on the
database, and on every table, because the ANTLR DDL has no `IF NOT EXISTS` (D-13.04-20). The time zone is
read from every schema file (`SET TIME_ZONE='...'`, `find_mydumper_dump_timezone`) and resolved under §3.9 before the database is created, so a refused zone leaves nothing behind. Files without the statement are ignored; two files
naming different zones raise `ValueError` (no glob-order winner).

The translated statement is unqualified unless the source DDL was qualified. ANTLR copies `tableName` text
verbatim, so `` CREATE TABLE `mydb`.`qt` `` stays qualified with the source schema (reproduced). Tables
otherwise land in the connection's database, `--clickhouse_database`.

### 3.7 Data phase, MySQL Shell layout (`load_data_mysqlshell`, L486-554 / P455-522)

Per schema file (glob order), the main thread:

1. reads the table's MySQL Shell metadata `<db>@<table>.json` (`read_mysqlshell_decode_columns`:
   `options.decodeColumns`, the decode function per encoded column; `None` when the file is absent, which
   logs a WARNING if the table has binary, BIT or spatial columns), then builds `columns` =
   `get_column_list(transform=False)` and `transformed_columns` =
   `get_column_list(transform=True, mysqlshell=True, decode_columns=..., binary_handling_mode=..., persist_raw_bytes=...)`;
2. with `--truncate_tables` and not `--dry_run`, opens a new driver connection and executes
   ``TRUNCATE TABLE `<clickhouse_database>`.`<table_name>` `` (`truncate_table_statement`). It used to execute
   `truncate table <schema>.<table_name>` with the **source** schema parsed from the file name, which emptied
   the wrong ClickHouse database when the source and target names differed (reproduced `truncate table mydb.t1`
   while the target was `mydb_ch`). D-13.04-8, fixed by D-13.04-38.
3. For every data file it builds the input structure. For each column of `schema_map[db.table]` that is not
   filtered out (filter in §3.7.1), it adds `` \`name\` <type> ``. `<type>` is `Nullable(<translated type>)`
   or `<translated type>` when the **MySQL** type contains `timestamp`. Every other column gets
   `Nullable(String)` or `String`, by the column's `nullable` flag. `'` in a type is escaped as `\'`.
4. It submits the command below to the pool.

```
export TZ=<unix_tz>; zstd -d --stdout <data_file>  | clickhouse-client <--config-file F> --use_client_time_zone 1 \
  --throw_if_no_data_to_insert=0  --max_partitions_per_insert_block=1000 -h <host> --port <port> <--secure> \
  --query="INSERT INTO <clickhouse_database>.<table>(<columns>)  SELECT <transformed_columns> FROM input('<structure>') FORMAT TSV" \
  -u<user> <--password ...> -mn
```

Reproduced (legacy, password `pa'ss word`; before the D-13.04-2 fix the zone was `Africa/Abidjan`, now it
is `UTC` for a `tzUtc` dump). The string is run as `bash -o pipefail -c '<cmd>'` (§3.10):

```
export TZ=UTC; zstd -d --stdout /backups/dump/mydb@t1@@1.tsv.zst  | clickhouse-client --config-file ./clickhouse-client.xml
 --use_client_time_zone 1 --throw_if_no_data_to_insert=0  --max_partitions_per_insert_block=1000 -h ch-host --port 9000
 --query="INSERT INTO mydb_ch.t1(\`id\`,\`ts\`,\`payload\`,\`note\`)  SELECT \`id\`,\`ts\`,\`payload\`,\`note\` FROM
 input(' \`id\`  String,  \`ts\`  Nullable( DateTime64(0)),  \`payload\`  Nullable(String),  \`note\`  Nullable(String)') FORMAT TSV"
 -uloader --password 'pa'"'"'ss word' -mn
```

The packaged copy emits `--password 'pa'ss word'`. The quote is unbalanced, so the shell command breaks.
Different password text can inject shell syntax (D-13.04-11).

A `TIMESTAMP` field of that table declares its zone in the structure, e.g.
`\`ts\`  Nullable( DateTime64(0, 'UTC'))` for a `tzUtc` dump (§3.9, D-13.04-37).

Every value except `TIMESTAMP` columns is parsed as `String` and converted by ClickHouse during the
`INSERT ... SELECT` to the column type (integers, `Decimal`, `Date32`, `DateTime64`, `Enum`).
`TIMESTAMP` columns are declared as `DateTime64(p, '<resolved zone>')`, the zone the loader resolved from the
dump metadata or `--source_timezone` pinned in the declared type, so the parsed instant does not follow the
ambient zone of the load (`TZ`, `use_client_time_zone`) — §3.9.

#### 3.7.1 Column list (`get_column_list`, `is_loaded_column`, `mysqlshell_column_expression`)

- When the table is missing from `schema_map`, the result is `*`, a broken statement in both paths.
- A column is kept when `is_loaded_column`: `(source_column or name not in virtual_columns) and not generated`.
  Every ANTLR column dict carries `source_column: True`, because the ANTLR translator's `columns_map` holds
  only MySQL columns (the bookkeeping columns are appended to the DDL, never to the map). So:
  - Generated columns are always excluded: the MySQL Shell dump carries no generated values. The target
    declares them `DEFAULT <translated expression>` (§3.16), so each loaded row gets the value computed from
    its columns.
  - The bookkeeping columns `_version`, `is_deleted`/`_is_deleted` and `_sign` are never in the INSERT, so
    the target defaults apply (§3.11).
  - A **source** column is always loaded whatever its name: `is_deleted`, `_sign` (with
    `--rmt_delete_support`) and `_is_deleted` (when the bookkeeping column is `is_deleted`) are data. A source
    column whose name equals a bookkeeping column the translator appends is refused at translation (§3.11), so
    it can neither be dropped nor land in the bookkeeping column (D-13.04-6, fixed).
  - `--virtual_columns` still filters the regexp translator's dicts, which list the bookkeeping columns and
    carry no `source_column` key (those dicts then fail on `generated`, D-13.04-18).
- **DATETIME columns (mysqlshell, `transform=True`).** MySQL DATETIME spans 1000-01-01 .. 9999-12-31 (open-ended
  rows often hold `9999-12-31 23:59:59`); the streaming connector saturates a value outside ClickHouse's
  DateTime64 range to the instants 1900-01-01 00:00:00 and 2299-12-31 23:59:59 UTC (`DataTypeRange.DATETIME64_MIN`
  / `DATETIME64_MAX`, `clamp.out.of.range`, Spec 07.03), and the checksum tools clamp to the same bounds
  (`db/checksum_common.py` `DATETIME_MIN`/`DATETIME_MAX`). `datetime_clamp_expression` gives the dump's text the
  same treatment: `multiIf(col >= high, CAST(toDateTime64(high, p, 'UTC') AS T),
  col < '1900-01-01 00:00:00.000001', CAST(toDateTime64('1900-01-01 00:00:00', p, 'UTC') AS T), CAST(col AS T))`
  with `T` the target table's own column type, read from `system.columns` before the INSERT
  (`target_column_types`; the loader's translation only when it is unknown). **`high` is the highest text a
  `DateTime64(p)` parse accepts, and it is not the same at every precision** (`datetime64_max_text(p)`):
  `2299-12-31 23:59:59` for p in 0..8, and `2262-04-11 23:47:16.854775807` for p = 9, whose Int64 nanosecond
  representation ends there. Parsing the 2299 text at precision 9 raises `Code: 407 Decimal math overflow` and
  `parseDateTime64BestEffortOrNull(..., 9, 'UTC')` returns NULL, so a scale-9 load used to fail outright; the
  PostgreSQL source mapper (`postgres_type_mapper.py` `_datetime64_expr`, spec 13.05 §3.8 and §3.9.2) carries the
  same per-precision bound and an extra `col >= high` saturation branch at p = 9, where the year test alone cannot
  catch a 2263 value. A `--data_only` load into a table
  created elsewhere (the connector's `DateTime64(6, 'UTC')`, or ch-mysql-resync's scratch table `CREATE TABLE ... AS`
  the live table, loaded without `--clickhouse_datetime_timezone`) must convert exactly as the implicit INSERT
  conversion into that table did: a first version cast to the zone-less translation, and an end-to-end resync under
  a America/Chicago server stored `03:04:05` as `09:04:05` UTC. The bounds are instants, so neither
  `--clickhouse_datetime_timezone` nor the server zone moves them; a value equal to a bound takes the bound;
  every other value is cast as the INSERT cast it before. Before the fix ClickHouse saturated on its own
  (`9999-12-31 23:59:59.999999` → `2299-12-31 23:59:59.999999`; parsed in another zone, another instant, e.g.
  `05:59`), so such rows never verified equal (D-13.04-34, fixed). TIMESTAMP needs no clamp (MySQL's TIMESTAMP
  range, 1970 .. 2038, lies inside); the mydumper layout is unchanged.
- **TIME columns (mysqlshell, `transform=True`).** The connector writes a TIME into its String column as
  `[-]HH:MM:SS.ffffff` (`MicroTimeConverter.convert`, `%s%02d:%02d:%02d.%06d`, sign kept, hours unbounded, Spec 07.03
  §3.2), and the checksum tools' MySQL side renders TIME the same way; MySQL Shell dumps TIME(p) with p fraction
  digits (`01:15:00`, `12:00:00.500`). `time_text_expression` pads the fraction to six digits:
  `if(position(col, '.') > 0, concat(substring(col, 1, position(col, '.')), rightPad(substring(col, position(col,
  '.') + 1), 6, '0')), concat(col, '.000000'))`; the sign and the hour digits are MySQL's already, NULL stays NULL.
  A target column that is not a String (read from `system.columns`) is left to the INSERT conversion. Before the fix
  the dump text was stored as is, so every row of a snapshot-loaded table with a TIME column differed from MySQL and
  from the rows streamed after it (`01:15:00` against `01:15:00.000000`, D-13.04-35, fixed).
- Identifiers are rendered as `` \`name\` ``. The backticks of the parsed name are escaped for the
  double-quoted shell string. No other escaping is done: `$`, `"` or `\` in a name are interpreted by the
  shell.
- **Binary, BIT and spatial columns (mysqlshell, `transform=True`).** MySQL Shell writes every column whose
  `DATA_TYPE` ends in `binary` or `blob`, every `BIT` and every spatial column with `TO_BASE64(col)` (its
  default `useBase64: true`) or `HEX(col)`, and records the inverse (`FROM_BASE64`/`UNHEX`) per column in the
  table's `<db>@<table>.json` under `options.decodeColumns` (MySQL Shell `instance_cache.cc` `csv_unsafe`,
  `dumper.cc` `encoding_type`/`decode_column`; the MySQL Shell manual's dump utility page states that columns
  not safe to store as text, such as `BLOB`, are converted to Base64). `mysqlshell_binary_kind` classifies the column from its
  **MySQL** type (`mysql_datatype`: `bit`, a spatial type, or a keyword ending in `binary`/`blob`), and
  `mysqlshell_column_expression` builds the SELECT expression:

  | Step | Expression |
  |---|---|
  | decode `FROM_BASE64` (also assumed when the metadata file is absent) | `raw = base64Decode(replaceAll(col, char(10), ''))`. MySQL's `TO_BASE64` breaks lines every 76 characters, and ClickHouse's `base64Decode` rejects the newline (measured with `clickhouse local` 24.8). |
  | decode `UNHEX` | `raw = unhex(col)` |
  | not encoded per the metadata | `raw = col` |
  | spatial | `raw = substring(raw, 5)`: MySQL's internal value is a 4-byte SRID followed by the WKB; the connector stores the WKB only (Spec 07.06 §3.2, POINT(1 2) = `0101000000000000000000f03f0000000000000040`) |
  | binary type, `--binary_handling_mode base64` (the default) | `base64Encode(raw)` (no line breaks, like the connector's base64 text) |
  | binary type, `--binary_handling_mode hex` | `hex(raw)` (upper case, as Debezium's hex mode, Spec 07.05 §3.2) |
  | otherwise, `--persist_raw_bytes` | `raw` |
  | otherwise | `lower(hex(raw))`, the connector's rendering under `--binary_handling_mode bytes` |

  BIT(n) and spatial values reach the connector as bytes under every `binary.handling.mode` (Spec 07.05 §3.2,
  Spec 07.06 §3.2), so they ignore `--binary_handling_mode`. A NULL needs no special case: the input
  structure declares a nullable column `Nullable(String)` and every function propagates NULL. A column the
  metadata lists as encoded whose MySQL type has no rule (e.g. `VECTOR`) raises `ValueError`. BIT(1) is
  declared `Bool` and loaded as `(<decoded byte>) != char(0)` (true/false) under every mode, as the stream
  stores it. Before the fix it was loaded as hex (`01`/`00`) into a `String` column, so the production
  checksum job reported every snapshot table with a BIT(1) column DIFFERENT (BIT(1) part of D-13.04-10, found
  end to end). The values of the default rendering
  (varbinary, a 60-byte blob with a wrapped base64 line, BIT(16), POINT, NULL) are checked with
  `clickhouse local` in `test_loader_s1_fixes.py::TestBinaryRepresentation::test_values_match_the_connector_rendering`.
- **mydumper (`transform=True`, `mysqlshell=False`)**: unchanged. `is_binary_datatype(datatype)` tests the
  translated type, so `lower(hex(col))` never applies. mydumper's binary rendering was not verified.

#### 3.7.2 Concurrency and ordering

- One `ThreadPoolExecutor(max_workers=--threads)` covers all chunks of all tables. Each task runs one shell
  pipeline, so at most `--threads` concurrent `clickhouse-client` INSERTs run. Each is a separate client
  process and server session.
- The submission order is glob order (tables), then chunk glob order. Completion order is arbitrary. The
  per-table `truncate` runs synchronously in the main thread before that table's chunks are submitted, while
  earlier tables' chunks may still be loading.
- No lock and no shared state exist, except the module-level `_REGISTERED_SECRETS` set (legacy). It is
  written in the main thread before any task starts.
- Errors: after every submission, `wait_for_loads(futures)` iterates `as_completed`; on the first failure (in
  **completion** order) it calls `cancel()` on every future and raises that exception. Loads still queued never
  start; loads already running finish when the `with` block calls `shutdown(wait=True)`. Then the exception
  propagates and the process exits 1 with a traceback. Before D-13.04-42 every queued chunk still ran to
  completion before the error surfaced (chunk `@@1` failed, and all 3 commands were still executed).
  Chunks already loaded stay loaded (FM-11.05-6). There is no retry, rollback, or per-table status.

### 3.8 Data phase, mydumper layout (`load_data`, L408-441 / P409-441)

1. When `--mysqlshell` is set, `load_data` calls `load_data_mysqlshell` and **returns its result**. It used to
   fall through into the mydumper loop below over `*-schema.sql.gz`: that loop is empty for a MySQL Shell dump,
   so the first caller shape was harmless, but a directory holding both layouts loaded every table twice. The
   loader now dispatches to exactly one layout.
2. The loop is sequential (no threads). For each schema file it prints the file path to **stdout** with
   `print`, then for each `.dat.gz` file:

```
export TZ=<unix_tz>; gunzip --stdout <data_file>  | <python> -c '<mydumper escape filter>' | clickhouse-client <--config-file F> \
  --use_client_time_zone 1 -h <host> --port <port> <--secure> \
  --query="INSERT INTO <clickhouse_database>.<table>(<columns>)  SELECT <transformed_columns> FROM input('<structure>') FORMAT CSV" \
  -u<user> <--password ...> -mn
```

The structure is `columns.replace(",", " Nullable(String),") + " Nullable(String)"`, so every column is
`Nullable(String)`. The two `sed` passes rewrite mydumper's `\"` to CSV's `""` and `\'` to `'`. Other
backslash escapes (`\\`, `\n`, `\t`, `\0`) pass through literally (CSV has no backslash escapes), so values
holding them are stored with the escape text, not the character. This is code-read. mydumper's escaping is
vendor behaviour that was not reproduced here. Unlike the mysqlshell path, there is no
`--throw_if_no_data_to_insert=0` and no `--max_partitions_per_insert_block` override (the server default
of 100 applies).

### 3.9 Time zones

- **Dump zone, MySQL Shell** (`find_mysqlshell_dump_timezone`). MySQL Shell's dump option `tzUtc` (default
  `true`: `Ddl_dumper_options::m_timezone_utc = true` in `modules/util/dump/ddl_dumper_options.h`) makes every
  dump session run `SET TIME_ZONE = '+00:00'` (`Dumper::on_init_thread_session` in
  `modules/util/dump/dumper.cc`), so `TIMESTAMP` values are written in UTC, and records the option as
  `"tzUtc"` in the dump's `@.json`. The per-table `.sql` files carry no `SET TIME_ZONE` (the schema dumper's
  `write_header`, which writes it for mysqldump-style output, is not called for them). Vendor documentation:
  the `tzUtc` option of `util.dumpInstance()`/`dumpSchemas()`/`dumpTables()` in the MySQL Shell manual
  (https://dev.mysql.com/doc/mysql-shell/8.0/en/mysql-shell-utilities-dump-instance-schema.html). Hence:
  - `@.json` with `"tzUtc": true`: `'+00:00'`, mapped to `UTC`.
  - `"tzUtc": false`: `ValueError`. The values are in the dump session's zone, which the dump does not
    record, and loading them as UTC would shift every `TIMESTAMP`.
  - `@.json` missing (WARNING) or without a boolean `tzUtc` (WARNING): `None`, no zone recorded (see Resolution below).
    A malformed `@.json` raises.
  `ch-mysql-resync` hard-links `@.json` into each per-table directory (`isolate_table_dir`), so its loads
  read the flag. The in-tree dumpers never set `tzUtc`, so their dumps are UTC.
- **Dump zone, mydumper**: `find_dump_timezone(schema text)` (`SET TIME_ZONE='(.*?)'`, case-insensitive,
  first match) per schema file, collected by `find_mydumper_dump_timezone` before any DDL; conflicting files raise
  (§3.6); `None` when no file sets it (see Resolution below).
- **MySQL zone value to IANA name** (`get_unix_timezone_from_mysql_timezone` in `ch_sink_tools/db/checksum_common.py`, one copy used by both loaders):
  - `'+00:00'`/`'-00:00'` → `UTC`.
  - Another whole-hour offset within MySQL's range (±14:00) → the fixed-offset zone `Etc/GMT∓N` (POSIX sign:
    `+05:00` → `Etc/GMT-5`), when zoneinfo knows it. Never a regional zone whose offset merely equals the value
    today: a DST zone would shift the other half of the year.
  - A valid offset that no fixed-offset IANA zone represents (`+05:30`, `+05:45`, `-13:00`) → `ValueError`
    asking for a UTC re-dump. No zone choice would be correct.
  - A named zone known to zoneinfo (e.g. `Europe/Paris`) → itself.
  - `None`, empty or `SYSTEM` (no zone recorded) → no zone; the flag decides (Resolution below). Out of range,
    malformed or an unknown name → `ValueError`, whatever the flag says. Nothing maps to `UTC` by default.
  - The result does not depend on `PYTHONHASHSEED` or on the date of the run.
  `Etc/GMT-5`, `Etc/GMT+12` and `Etc/GMT-14` are listed in ClickHouse's `system.time_zones` (24.8), and
  `TZ=Etc/GMT-5 clickhouse local --use_client_time_zone 1` parses `2026-07-01 12:00:00` as 07:00:00 UTC.
- **Before the fix (D-13.04-2).** The packaged copy iterated an unsorted set, discarded `sorted()`, matched
  offsets at `datetime.now()` and returned the last iterated zone when nothing matched, so the result varied
  with `PYTHONHASHSEED` (a January `'+00:00'` gave `Europe/Dublin`, `WET` or `Antarctica/Troll` for 4 of 10
  seeds; `None` gave `Japan`, `Europe/Lisbon`, ...). The legacy copy sorted and returned the first zone with
  the matching offset today (`Africa/Abidjan` for `+00:00`), else `UTC`: deterministic for `+00:00`, but a
  seasonal choice for other offsets.
- **Resolution with `--source_timezone` (FM-13.04-27).** The zone is decided once, before any DDL, by
  `get_unix_timezone_from_mysql_timezone(timezone, source_timezone)`. Nothing else chooses a zone:
  - The dump records a zone and no flag is given: the recorded zone (`UTC` for `tzUtc: true`).
  - The dump records a zone and the flag names the same zone: that zone.
  - **The dump zone came from `tzUtc: true` and the flag names a different zone: the recorded `UTC` zone, and the
    flag is accepted.** `--source_timezone` is the CONNECTOR's zone (`database.connectionTimeZone`), which is the
    zone a zone-less `DATETIME` wall clock belongs to; it is not the zone of the dump's `TIMESTAMP` text, because
    MySQL Shell forces `SET TIME_ZONE = '+00:00'` on its dump sessions whatever the connector's zone is. A
    non-UTC connector against a `tzUtc` dump is therefore the normal case, not a contradiction
    (`dump_timezone_and_kind` returns `dump_utc=True` and `get_unix_timezone_from_mysql_timezone` skips the
    equality check; `load_timezone` still uses the flag for the load session's `TZ`, which is what a zone-less
    target column parses `DATETIME` text in). Before this, every `ch-mysql-resync patch` of a non-UTC deployment
    was refused, so the tool could not repair any non-UTC table.
    Tests: `db_load/tests/test_timezone_and_resync_fixes.py`.
  - A dump that merely RECORDS a zone (mydumper's `SET TIME_ZONE`) and a flag naming a different zone: refused,
    and the error names both values. One of the two is then wrong, and loading either way shifts every `TIMESTAMP`.
  - The dump records no zone (`@.json` missing or without `tzUtc`; a mydumper dump without `SET TIME_ZONE`; or
    `None`, empty or `SYSTEM`) and the flag is given: the flag's zone, after `validate_timezone` (an IANA region
    name or `UTC`, the checksum tools' rule). This is the only way a zone comes from the flag alone.
  - The dump records no zone and no flag is given: `ValueError` naming `--source_timezone` and suggesting a value
    (the source value is the connector's `database.connectionTimeZone`, e.g. `America/Chicago`). Nothing is created.
  - An invalid flag value is refused whether or not the dump records a zone. A recorded value that is out of
    range, malformed or an unknown name is refused whatever the flag says.
  - **Required on every run (11.02 §3.2 step 1).** `main()` calls `check_source_timezone_flag` after argument
    parsing: a load without `--source_timezone` exits 2 before any connection, whether or not the dump records a
    zone. The message names the flag, suggests `America/Chicago` and says UTC must be passed explicitly. A recorded
    zone is still used and a disagreeing flag is refused (above). `ch-mysql-resync patch` requires the same flag and
    passes it to the loader (`run_loader`). Tests: `db_load/tests/test_loader_zone_flag_required.py`.
  - `tzUtc: false` stays refused, with or without the flag: the dump session's zone is not recorded, so no flag
    can be checked against it.
  - `UTC` is returned only when the dump records `+00:00` or the flag names `UTC`.
  - Tests: `db_load/tests/test_loader_dump_zone_refusal.py` (real loader functions; refusal before any DDL in both
    layouts).
- **Application.** The resolved zone is exported as `TZ` in the shell command and clickhouse-client runs with
  `--use_client_time_zone 1`, but the parse no longer depends on either: the `input()` declaration of a `TIMESTAMP`
  field carries the zone itself. `timestamp_input_datatype(datatype, timezone)` (`clickhouse_loader.py`) turns
  the translator's `DateTime64(p)` into `DateTime64(p, '<timezone>')` — the zone resolved from the dump or
  `--source_timezone`. **A zone the schema translator added from `--clickhouse_datetime_timezone` is a *target*
  decision and is replaced by the dump zone for the parse**; only the precision of the declaration (and a
  `Nullable` wrapper) is carried over, so `DateTime64(6,'America/Chicago')` is parsed as `DateTime64(6, '<dump
  zone>')` and `DateTime('<zone>')` as `DateTime('<dump zone>')`. The flag cannot decide the parse zone: a
  `tzUtc: true` dump writes its `TIMESTAMP` text in UTC whatever the flag says (§3.3), so keeping the flag's zone
  would move every instant by that zone's offset (D-13.04-43). Measured: a zone-less declaration parses the same
  UTC text as UTC+0 under `TZ=UTC`, one hour earlier under `TZ=Europe/London` in summer and one hour later under
  `TZ=America/Chicago`, while the pinned declaration parses it identically under all three (D-13.04-37). This
  closes the §5.2 item 11 gap for `input()` parsing. DATETIME values travel as `String` and are converted by the
  server into a zone-less `DateTime64(p)` column (server zone), or into the
  `--clickhouse_datetime_timezone` zone when one is set.
- **Column zone.** Only with `--clickhouse_datetime_timezone` (ANTLR `add_timezone`, LS28-31) does
  `DateTime64(p)` become `DateTime64(p,'<tz>')`. The regexp translator never adds a zone.

### 3.10 Command execution, logging, exit codes

- `run_quick_command(cmd)` runs `Popen(['bash', '-o', 'pipefail', '-c', cmd], stdout=PIPE, stderr=STDOUT)`
  and `communicate()`, so all output is buffered in memory. The return code is `str(process.poll())`. It logs
  stdout at INFO and `command failed : terminating` at ERROR when `rc != "0"`. `bash` must be on `PATH`
  (otherwise `FileNotFoundError` fails the load).
- **The pipeline's status is that of its last failing stage** (`pipefail`). A failing `zstd`/`gunzip`/`sed`
  makes the command non-zero, `execute_load` raises, and the run exits 1 (§3.7.2). Before the fix the command
  ran under `/bin/sh` without `pipefail`, and with `wc -l` standing in for clickhouse-client a truncated
  `.tsv.zst` gave `rc = 0` with 91 500 of 200 000 rows, a missing file `rc = 0` with 0 rows, and a truncated
  `.dat.gz` `rc = 0` with 49 865 of 100 000 rows (D-13.04-4, fixed). A truncated chunk is now refused even
  when the prefix ends on a row boundary, because the decompressor itself reports the truncation.

  `--throw_if_no_data_to_insert=0` is kept: a valid empty chunk (an empty table) must load. A missing or
  unreadable chunk no longer reaches it, because the decompressor fails first.
- `execute_load(cmd)` (L475-483/P444-452) logs the command at INFO, redacted in the legacy copy and in clear
  text in the packaged one. If `args.dry_run` is set it returns. Otherwise it raises
  `AssertionError("command " + cmd + " failed")` on non-zero rc. The message holds the **unredacted** command,
  password included, in both copies (FM-11.05-2, D-13.04-12).
- `run_command` (L28-44) is never called.
- The ANTLR parser keeps antlr4's default `ConsoleErrorListener` in addition to `MyErrorListener`, so every
  syntax error is also printed to stderr (`line 3:21 no viable alternative at input ...`).
- The translator listener logs every column dict and the final DDL at INFO, and `load_schema*` logs every
  source DDL and translated DDL at INFO. Schema text therefore appears in the logs.

| Outcome | Exit code | Data state |
|---|---|---|
| All statements and pipelines return 0 | 0 | Loaded, but **not verified** against the dump's row counts. Chunk files the glob does not find still exit 0 (D-13.04-19). |
| A decompressor or `sed` stage fails | 1, after all submitted chunks finish | partial table(s) |
| Zone refused: undeterminable dump zone with no `--source_timezone`, flag not matching the dump, invalid flag or recorded zone, `tzUtc: false` dump, unrepresentable offset, conflicting mydumper zones | 1 (`ValueError`), before any DDL | nothing created |
| Bookkeeping-name collision, or a keyless table the translators cannot key | 1 (`ValueError` / `UnsafeTableDefinitionError`) | tables created before the failing one remain |
| `assert` failure (missing clickhouse-client, mydumper mode, password without user, config file missing) | 1 (traceback) | nothing done |
| CREATE DATABASE fails (mysqlshell) | continues | the next CREATE TABLE fails |
| CREATE TABLE / CREATE DATABASE (mydumper) / truncate fails | 1 | tables created so far remain |
| A data pipeline returns non-zero | 1, after all submitted chunks finish | partial table(s) |
| No mysqlshell schema files | 1 (`TypeError`) | database created |

No post-load verification exists. Nothing compares `count()` with the dump (MySQL Shell records chunk row
counts in its metadata, which the loader never reads). `ch-mysql-resync` adds its own exact count check
(11.04).

### 3.11 Engine, bookkeeping columns and version semantics

ANTLR (`exitColumnCreateTable`, LS156-184) appends to the source columns:

| `--rmt_delete_support` | Source has `is_deleted` column | Appended columns | Engine |
|---|---|---|---|
| yes | no | `` `_version` UInt64 DEFAULT 0 ``, `` `is_deleted` UInt8 DEFAULT 0 `` | `engine=ReplacingMergeTree(_version,is_deleted)` |
| yes | yes | `` `_version` UInt64 DEFAULT 0 ``, `` `_is_deleted` UInt8 DEFAULT 0 `` | `engine=ReplacingMergeTree(_version,_is_deleted)` |
| no | any | `` `_version` UInt64 DEFAULT 0 ``, `` `_sign` Int8 DEFAULT 1 `` | `engine=ReplacingMergeTree(_version)` |

**Bookkeeping-name collisions.** Before appending, `exitColumnCreateTable` compares the source column names
(backticks stripped, exact case, as ClickHouse compares) with the two columns it is about to append. A match
raises `UnsafeTableDefinitionError` naming the column: `_version` always; `_sign` without
`--rmt_delete_support` (the message suggests the flag); `_is_deleted` when the source also has `is_deleted`.
Without the check the CREATE carried a duplicate column, and a `--data_only` load would have written the MySQL
values into the bookkeeping column or left them out. The streaming DDL path renames the delete flag to
`_is_deleted` for a source `is_deleted` the same way (`MySqlDDLParserListenerImpl.enterColumnCreateTable`).

The regexp translator (L188-200) appends `` `is_deleted` UInt8 DEFAULT 0, `_version` UInt64 DEFAULT 0 `` (or
`_sign`/`_version`) and `ENGINE = ReplacingMergeTree(_version[, is_deleted]) ... SETTINGS index_granularity = 8192`.
It does **not** rename for a source `is_deleted`, which produces a duplicate column (reproduced).

Neither translator emits `PRIMARY KEY`, `Replicated*` engines, `ON CLUSTER`, TTL or other settings.

**Version value of loaded rows.** `_version`, `is_deleted`/`_is_deleted` and `_sign` are never in the INSERT
column list (§3.7.1), so every snapshot row gets the column defaults: `_version = 0`, `is_deleted = 0`,
`_sign = 1`.

**Comparison with the streaming connector.** On the lightweight path the connector writes `_version` as
`effectiveTs × 10^6 + counter` (≈1.8·10^18). On the GTID path it is a snowflake (≈2·10^18), with
`snowflake.id=false` the raw GTID transaction number (≥ 1), and for PostgreSQL the LSN (Spec 02.01 §3.1).
An underivable version is refused (Spec 02.05). Hence:

- A streamed row always has `_version > 0` and **always outranks** a snapshot row of the same key. A snapshot
  row and a streamed row can **never tie**. This is the intended contract: changes applied after the dump
  point win. A key deleted after the dump gets a streamed `is_deleted = 1` row with a positive version, which
  wins.
- Snapshot rows tie only with each other (all 0). A duplicate load of the same key (re-run without truncate,
  or the double load of §3.8 item 1) keeps whichever part ReplacingMergeTree considers last. The contents are
  identical when both come from one dump.
- A **re-load into a table that already holds streamed rows cannot change them.** Snapshot rows (version 0)
  lose to every streamed row, so `--data_only` over a live table does not repair divergence. That is why
  `ch-mysql-resync` loads into a scratch table and uses `REPLACE PARTITION` (11.04). This is a design
  property, not a defect. The safe use of the loader is an empty target.
- Default divergence: without `--rmt_delete_support` the loader creates the legacy `_sign`/
  `ReplacingMergeTree(_version)` shape. Streaming auto-create on ClickHouse ≥ 23.2 creates
  `_version UInt64, is_deleted UInt8` with `ReplacingMergeTree(_version,is_deleted)` (Spec 08.05 §3.1). The
  Java columns have no `DEFAULT 0`, which makes no difference for named inserts. `ch-mysql-resync` always
  passes `--rmt_delete_support`.

### 3.12 ORDER BY, PRIMARY KEY and PARTITION BY

| Source | ANTLR (LS91-92, LS136-146, LS175-183) | Regexp (L140-149, L199-200) |
|---|---|---|
| Table-level `PRIMARY KEY (a, b)` | `order by (`a`,`b`)`. The raw text of `indexColumnNames`, parentheses included. | `ORDER BY (<text inside the last parentheses on the PRIMARY KEY line>)` |
| Column-level `id int NOT NULL PRIMARY KEY` | `order by `id`` | `ORDER BY (tuple())`, plus a missing comma after the next column, so invalid DDL (reproduced) |
| No primary key, first `UNIQUE` key (table- or column-level) with every column `NOT NULL` | `order by (<unique key columns>)`, identifiers as written, prefix lengths and `ASC`/`DESC` dropped (`index_column_names`) | refused: `UnsafeTableDefinitionError` |
| No primary key, no such `UNIQUE` key | `order by (<every stored column in declaration order>)`, plus ` SETTINGS allow_nullable_key=1` when one of them is nullable. Generated columns are left out. A WARNING names the table and the key. | refused: `UnsafeTableDefinitionError` |
| No primary key and no stored column | refused: `UnsafeTableDefinitionError` (not passed to the regexp fallback) | n/a |

**Parity with the streaming connector (D-13.04-1, fixed).** The listener's `sorting_key` reproduces the table
shape the streaming DDL path creates for the same source table, so a snapshot-created table and a
stream-created table agree:
`sink-connector-lightweight/src/main/java/com/altinity/clickhouse/debezium/embedded/ddl/parser/MySqlDDLParserListenerImpl.java`
lines 652-667 (the first UNIQUE key is adopted only when every column is NOT NULL; table-level keys at
line 1160, column-level at line 1314, column names from `indexColumnNames` at line 1471), lines 704-724 (the
all-columns fallback over the stored, non-generated columns in declaration order, refusing a table with none)
and line 870 (`allow_nullable_key=1` only when the fallback key names a nullable column). The record-schema
path builds the same identity (`sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/db/operations/ClickHouseAutoCreateTable.java`
lines 347 and 466, `keylessSortingKey`). Known residual differences, both for hand-written DDL only: the
Python side takes nullability from the column's own `NOT NULL` modifier, while Java also treats
`AUTO_INCREMENT` and `SERIAL` columns as NOT NULL (`SHOW CREATE TABLE`, which dumps contain, always prints
`NOT NULL` for them); and the Java path honours a schema-override `primary_key`, which the loader has no input
for (D-13.04-27).
| PK with prefix length `PRIMARY KEY (name(10))` | `order by (`name`(10))`, not a valid ClickHouse key (D-13.04-16) | `ORDER BY (10)`, a constant key that collapses all rows (D-13.04-16, latent because ANTLR does not raise) |
| PK with `DESC` | copied verbatim | copied |
| `PRIMARY KEY` clause in ClickHouse DDL | never emitted | never emitted |

**Partitioning.** The listener's `exitPartitionClause` (LS148-154) is bound to the grammar rule
`partitionClause`, which is the **window-function** `PARTITION BY` (`MySqlParser.g4:2541`), not the
CREATE TABLE partition definition (`partitionDefinitions`). It never fires for a table and would raise
`AttributeError` (no `partitionTypeDef`) if it did. The only partition source is the loader's regex
`find_partitioning_options` (L118-130): `PARTITION\s+BY\s+RANGE\s+COLUMNS\((.*?)\)`, applied to the raw text
including MySQL's `/*!50500 ... */` comment. It yields `PARTITION BY <cols>`, passed as `partition_options`
to both translators. Reproduced:

| MySQL partitioning | ClickHouse output |
|---|---|
| `RANGE COLUMNS(d)` (in a version comment or not) | `PARTITION BY d`: one partition per **distinct value** of `d` |
| `RANGE COLUMNS(id,d)` | `PARTITION BY id,d`: not a single expression. ClickHouse is expected to reject it (not verified offline). |
| `RANGE (year(d))`, `LIST`, `HASH`, `KEY`, subpartitions | no partitioning |

A raw DATE or DATETIME partition key makes one partition per day or per second. A load block that touches
more distinct values than `--max_partitions_per_insert_block` (1000 in the mysqlshell path, server default
100 in the mydumper path) fails with *Too many partitions for single INSERT block*. Even under the limit the
table accumulates very many parts (D-13.04-17). The streaming auto-create partitions only from the schema
override `partition_by` (Spec 08.05).

### 3.13 Translator selection (`convert_to_clickhouse_table`, L249-265)

1. If `CREATE TABLE` (case-insensitive) is absent from the text, return `('', [])`. The table is skipped
   silently and is not put in `schema_map`.
2. `partition_options = find_partitioning_options(source)`.
3. `try: return convert_to_clickhouse_table_antlr(source, rmt, partition_options, datetime_timezone)`.
4. `except UnsafeTableDefinitionError`: re-raised. A refusal (keyless table without a stored column,
   bookkeeping-name collision) is not a parse failure and must not be papered over by the regexp translator.
5. `except Exception`: log `Use regexp DDL converter` and the exception at **INFO**, then return the regexp
   translation (FM-11.05-5). Only translator exceptions are caught. ClickHouse rejecting the ANTLR DDL is
   not a translator exception, so the fallback is never used for semantic errors.

ANTLR raises on syntax errors (`MyErrorListener.syntaxError`, `mysql_parser.py:16-17`) and on listener
exceptions. A probe of 19 MySQL 8 constructs found exactly one rejected: `point NOT NULL SRID 4326` written
outside a version comment. MySQL's own `SHOW CREATE TABLE` writes `/*!80003 SRID 4326 */`, which the lexer
hides. Accepted constructs included functional indexes, CHECK constraints, expression defaults,
`/*!80023 INVISIBLE */`, `ON UPDATE CURRENT_TIMESTAMP(3)`, FULLTEXT, foreign keys and
`serial`/`bool`/`int8`/`real`/`national varchar`/`long varchar`. So the regexp path is rarely reached.
When it is, its output cannot be loaded (D-13.04-18).

### 3.14 ANTLR translator internals

`convert_to_clickhouse_table_antlr(source, rmt_delete_support, partition_options='', datetime_timezone=None)`
(`mysql_parser.py:20-35`) builds `InputStream → MySqlLexer → CommonTokenStream → MySqlParser`, adds
`MyErrorListener`, parses `sqlStatements()` and walks the tree with `CreateTableMySQLParserListener`. It
returns `(listener.buffer, listener.columns_map)`. The lexer sends `/*! ... */` to a hidden channel
(`SPEC_MYSQL_COMMENT`), so version-gated clauses (partitioning, SRID, INVISIBLE, `IF NOT EXISTS` in
`CREATE DATABASE`) are invisible to the listener. The module's `main(argv)` translates one file with
`rmt_delete_support=True` and logs the result at DEBUG level.

Listener callbacks that matter for CREATE TABLE:

| Callback | Effect |
|---|---|
| `enterColumnCreateTable` (LS141-146) | resets buffer, columns, `columns_map`, sets `primary_key='tuple()'`, `partition_keys=None` |
| `exitColumnDeclaration` (LS108-134) | appends `<fullColumnName text><translated definition>` to `columns` and a dict to `columns_map` |
| `exitPrimaryKeyTableConstraint` (LS136-139) | `primary_key` = raw `indexColumnNames` text |
| `exitColumnCreateTable` (LS156-184) | assembles `CREATE TABLE <tableName text> (<cols>,\n...) engine=... <partition> order by <pk>` |

The other callbacks are dead or out of scope for the loader. `exitAlterList` (LS189-245) handles a rule
the grammar does not have, and it calls the undefined `translateFieldDefinition`. `exitAlterTable`,
`exitRenameTable`, `exitTruncateTable` and `exitDropTable` (LS247-282) overwrite the buffer with
pass-through text. A dump with such statements does not reach them, because dump files contain one
CREATE TABLE.

Column dict schema (one per declared column, generated columns included):

| Key | Value |
|---|---|
| `column_name` | the identifier as written, backticks included (`` `id` ``) |
| `datatype` | the translated ClickHouse type text (§3.15) |
| `nullable` | bool (§3.16) |
| `mysql_datatype` | the original MySQL type text |
| `generated` | True for `GENERATED ALWAYS AS` |
| `has_is_deleted_column` | the running flag: True from the first column named `is_deleted` on |

The regexp translator returns dicts with only `column_name`, `datatype` and `nullable`, and it includes the
appended bookkeeping columns.

### 3.15 Complete MySQL-to-ClickHouse type mapping as built

ANTLR `convertDataType` (LS33-54) handles types as follows:

1. Strip `CHARACTER SET.*` (case-insensitive).
2. Strip `CHARSET.*`, case-insensitive (`flags=re.IGNORECASE`). Before the fix the flag was passed as the
   positional `count`, so a lower-case `charset latin1` survived into the ClickHouse DDL (D-13.04-28, fixed).
3. `DATE` becomes `Date32`.
4. `DATETIME`/`TIMESTAMP` become `DateTime64(<fsp or 0>)[,'tz']`.
5. `TIME` becomes `String`.
6. `BIT(1)` (also written `BIT`) becomes `Bool`, as on the streaming path (BIT(1) part of D-13.04-10, fixed).
   `JSON`, or any other type for which `is_binary_datatype(text)` holds, becomes `String`.
7. **Everything else is passed through verbatim.** ClickHouse then resolves the MySQL spelling through its
   MySQL-compatibility aliases.

The table lists the as-built output, reproduced by calling both translators. The ClickHouse resolution
column cites the type names present in ClickHouse's `system.data_types` (21.8 to 25.8). Acceptance of the
exact emitted text by a server was **not** verified offline.

| MySQL type (SHOW CREATE TABLE form) | ANTLR output (legacy = packaged unless noted) | Regexp output | ClickHouse resolution of the emitted text | Streaming DDL path (Specs 07.x, 08.05) | Divergence |
|---|---|---|---|---|---|
| `tinyint`, `tinyint(1)` | verbatim | verbatim | `TINYINT` → Int8 (display width tolerated) | `Int8` (Spec 07.01) | none |
| `tinyint unsigned` | verbatim | verbatim | `TINYINT UNSIGNED` → UInt8 | `UInt8` | none |
| `smallint [unsigned]` | verbatim | verbatim | Int16 / UInt16 | same | none |
| `mediumint [unsigned]` | verbatim | verbatim | `MEDIUMINT` → Int32, `MEDIUMINT UNSIGNED` → UInt32 | Int32 / UInt32 | none |
| `int`, `int unsigned`, `int(10) unsigned` | verbatim | verbatim | Int32 / UInt32 (width+modifier combination unverified) | Int32 / UInt32 | none |
| `bigint [unsigned]` | verbatim | verbatim | Int64 / UInt64 | Int64 / UInt64 | none |
| `... zerofill` (`int(10) unsigned zerofill`) | verbatim, `zerofill` kept | verbatim | no alias contains ZEROFILL: CREATE expected to fail | ZEROFILL → unsigned `UInt*` (Spec 07.01 §3.2) | D-13.04-15 |
| `serial`, `int1..int4`, `int8`, `middleint`, `bool` (hand-written DDL only; SHOW CREATE TABLE normalises them) | verbatim | verbatim | `int8` is not an alias (only `INT1`, and `Int8` is case-sensitive). `serial` is unknown. | normalised (Spec 07.01 §3.2) | D-13.04-15 |
| `decimal(p,s)` incl. `decimal(65,30)` | verbatim | verbatim | `Decimal(p,s)`, P ≤ 76 | `Decimal(p,s)` | none |
| `float` | verbatim | verbatim | `FLOAT` → Float32 | `Float32` (Types.FLOAT) | none |
| `float(7,3)`, `double(10,2)` | verbatim, dimensions kept | verbatim | ClickHouse acceptance of dimensions on float types is version-dependent. Spec 07.02 §3.1 records a rejection of `Float64(7,3)`. | dimensions stripped | D-13.04-15 |
| `double`, `double precision`, `real` (shown as `double`) | verbatim | verbatim | Float64 | `Float64` (DOUBLE) / `Float32` (REAL) | none for `double` |
| `date` | `Date32` | `Date32` | Date32 | `Date`/`Date32` (Spec 07.03) | none in practice |
| `datetime` | `DateTime64(0)` | `DateTime64(3)` | zone-less: server zone | `DateTime64(0,'UTC')` (Spec 08.05 §3.1.1) | zone (D-13.04-10); regexp precision |
| `datetime(p)` | `DateTime64(p)` | `DateTime64(p)` | zone-less | `DateTime64(p,'UTC')` | zone (D-13.04-10) |
| `timestamp`, `timestamp(p)` | `DateTime64(0)` / `DateTime64(p)`, `+ ,'tz'` with the option | **`String`**: `\stime(.*?)\s` runs before the timestamp rule | zone-less | `DateTime64(p,'UTC')` | zone (D-13.04-10); regexp type (D-13.04-18) |
| `time`, `time(p)` | `String` | `String` | String | `String`, always 6 fractional digits (Spec 07.03 §3.2) | value text: MySQL Shell writes `12:00:00` for TIME(0) where the stream writes `12:00:00.000000` (D-13.04-10) |
| `year` | verbatim `year` | verbatim | `YEAR` alias (22.5+) → UInt16 | `UInt16`/`Int32` | minor |
| `bit(1)` | `Bool` | `String` | String | `Bool` (Spec 07.04 §3.1) | none in the ANTLR translator since the fix (BIT(1) part of D-13.04-10): declared `Bool`, value loaded as true/false (§3.7.1). Was `String` holding hex `01`/`00`. The regexp fallback still emits `String` |
| `bit(n>1)` | `String` | `String` | String | `String` (hex) | none since the D-13.04-3 fix (§3.7.1) |
| `enum('a','b,c','it''s')` | verbatim | verbatim | `ENUM` → Enum8/Enum16 with auto-numbered values. `''` escaping and commas inside labels survive. | `String` (`Types.CHAR`) | **type** (D-13.04-10) |
| `set('x','y')` | verbatim | `String` | `SET` alias (22.5+) is an integer type: CREATE with string arguments expected to fail | `String` | D-13.04-15 |
| `json` | `String` | `String` | String | `String` | value text: MySQL rendering vs Debezium re-rendering (Spec 07.04 §3.1) |
| `char(n)`, `varchar(n)`, `*text` | verbatim, `CHARACTER SET x` stripped | verbatim, `CHARACTER SET`/`COLLATE` stripped | String aliases | `String` | none |
| `varchar(64) COLLATE utf8mb4_bin` (column collation without charset, MySQL 8's normal form) | `varchar(64) COLLATE utf8mb4_bin` | stripped | a MySQL collation name in a ClickHouse COLLATE clause: CREATE expected to fail (not verified) | `String` | D-13.04-15 |
| `binary(n)`, `varbinary(n)`, `blob`, `tinyblob`, `mediumblob`, `longblob` | `String`. Packaged: upper-case `MEDIUMBLOB`/`VARBINARY(16)` pass through verbatim (still String aliases). | `binary(n)` → String; `blob`/`longblob`/`varbinary(n)` verbatim (String aliases) | String | `String` (base64 text by default, hex under `--binary_handling_mode bytes`) | none since the D-13.04-3 fix, with `--binary_handling_mode`/`--persist_raw_bytes` set like the connector (§3.7.1) |
| `geometry`, `point`, `linestring`, `polygon`, `multi*`, `geomcollection` | `String` | `String` (`multi*` partly verbatim) | String | `String` (WKB hex, Spec 07.06 §3.4) | none since the D-13.04-3 fix (§3.7.1) |
| `geometrycollection` | legacy `String`; packaged **verbatim** (missing from its tuple) | verbatim | unknown to ClickHouse | `String` | D-13.04-22 |
| `enum('bit','byte')` | legacy verbatim enum; packaged **`String`** (`"bit" in datatype`) | verbatim | | `String` | copies diverge (D-13.04-22) |

### 3.16 Column attributes

| Attribute | ANTLR (LS56-106) | Regexp |
|---|---|---|
| `NOT NULL` | appended verbatim. `nullable=False`. | kept. `nullable=False`. |
| `NULL`, any case (`null`, `Null`) | appended verbatim. `nullable=True` (case-insensitive test `text.upper() == "NULL"`). Before the fix only the exact upper-case text matched, and a lower-case `null` fell into the NOT branch with `nullable=False`, so the load structure declared `String` (D-13.04-7, fixed). | kept. `nullable=True`. |
| no modifier | ` NULL` appended. `nullable=True`. MySQL columns are nullable by default; ClickHouse columns are not. | `DEFAULT NULL` appended on lines without `NULL`/`DEFAULT`, but the type is **not** made Nullable |
| `DEFAULT <expr>`, `ON UPDATE`, `AUTO_INCREMENT`, `COMMENT`, `INVISIBLE`, `SRID` | dropped (never copied). The target has no defaults except the bookkeeping columns. | `\bDEFAULT\b.*,` removes up to the **last comma on the line**. `AUTO_INCREMENT` removed. |
| `GENERATED ALWAYS AS (expr) VIRTUAL\|STORED` | `<type> NULL DEFAULT <translated expr>` for VIRTUAL and STORED alike, as the streaming DDL path does (`DEFAULT`, never `MATERIALIZED`, which rejects the values the connector streams). The expression is rendered from the parse tree (`GeneratedExpressionTranslator`, after every column's type is known) token by token with its original spacing, so anything ClickHouse already accepted (functions such as `concat`/`ifnull`/`coalesce`/`if`, CASE, string literals, comparisons, arithmetic, AND/OR/NOT, IS [NOT] NULL) is passed through unchanged; if ClickHouse rejects such an expression, the CREATE fails loudly with ClickHouse's error, as before. Changes, all limited to constructs ClickHouse rejects: charset-introducer tokens (`_utf8mb4'x'` → `'x'`) are dropped; `CONVERT(expr USING charset)` becomes `toString(expr)`, as the streaming connector renders it (ClickHouse strings are bytes; NULL stays NULL), `toDecimalString(col, scale)` for a DECIMAL column (toString drops the trailing zeros MySQL prints: `1.50` → `1.5`), refused for a floating-point column (MySQL writes `1e20`, toString `100000000000000000000`) or a BIT/BINARY/BLOB column; `IFNULL`/`COALESCE` over a string and a column of another type, which MySQL turns into the column's text but ClickHouse rejects (`Code: 386`, no common type for String and a number or date), get that column as `toString(col)` (integer, date, datetime, timestamp) or `toDecimalString(col, scale)` (decimal), refused for a floating-point or BIT(1) (Bool) column; arguments of one kind or of unknown type are passed through; numbers MySQL writes as text (CONCAT and CONCAT_WS arguments, and the whole expression of a string-typed generated column) keep MySQL's text: a DECIMAL-valued expression (decimal and integer columns and literals combined with `+ - * /`) becomes `toDecimalString(<exact decimal value>, <MySQL scale>)` (`+ -` keep the larger scale, `*` adds the scales, `/` has the dividend's scale plus div_precision_increment 4, at most 30, computed with `divideDecimal` and rounded half away from zero, NULL for a zero or NULL divisor: `3/2` → `1.5000` where ClickHouse writes `1.5`), CONCAT_WS with a string-literal separator becomes `arrayStringConcat(arrayFilter(__v -> __v IS NOT NULL, [texts]), sep)` because MySQL skips NULL values where ClickHouse returns NULL; a FLOAT/DOUBLE or BIT(1) column, or a quotient the loader cannot model, written as text loaded before and still loads unchanged, with a WARNING naming the table, the column and the divergence; a DECIMAL-valued expression stored in a DECIMAL(p, s) generated column is computed with the same exact decimal arithmetic and rounded half away from zero to s digits, as MySQL's assignment rounds (`round(<exact value>, s)`): ClickHouse alone computes `/` as a Float64 and the cast to the column truncates (`2/3` into decimal(10,4): `0.6666`, MySQL `0.6667`; `0.15` into one decimal: `0.1`, MySQL `0.2`), and a zero divisor raised `Code: 153` at insert where MySQL gives NULL; integer-only expressions are exact and passed through; and the bit operators ClickHouse lacks are translated: `& \| ^ << >>` as `bitAnd`/`bitOr`/`bitXor`/`bitShiftLeft`/`bitShiftRight` on `toUInt64` operands (MySQL computes bit operations on unsigned 64-bit integers), a shift by 64 or more giving 0 as in MySQL (`if(toUInt64(n) >= 64, bitAnd(toUInt64(a), 0), ...)`; ClickHouse's own result there depends on the code path), `~a` as `bitNot(toUInt64(a))`. A bit/arithmetic chain that holds a bit operator is regrouped by MySQL precedence (`^`, then `* / % DIV MOD`, then `+ -`, then `<< >>`, then `&`, then `\|`): the grammar gives every bit operator one level above every arithmetic operator, so its tree cannot be copied; chains without a bit operator are passed through and ClickHouse applies the same precedence. A NULL operand gives NULL as in MySQL. A bit operator on a known non-integer operand (a column of a non-integer type, a decimal, string, hexadecimal or bit literal) raises `UnsafeTableDefinitionError` naming the table and the column: MySQL rounds such an operand to an integer (`2.5 & 3` = 3) where `toUInt64` truncates (`clickhouse local`: `bitAnd(toUInt64(toDecimal64(2.5, 1)), toUInt64(3))` = 2), and evaluates binary strings bytewise; these expressions never loaded before (no `&` in ClickHouse), so the refusal breaks nothing. Before the fix the expression was copied verbatim as `MATERIALIZED <expr>` after a charset-introducer strip that also cut `_`-prefixed identifiers, so `&`/`<<` failed the CREATE with `Code: 62` (D-13.04-33, -9, -23, fixed). | refused: `UnsafeTableDefinitionError` (it deleted the column line, D-13.04-33) |
| `CHARACTER SET` / `COLLATE` | `CHARACTER SET x [COLLATE y]` stripped. A bare `COLLATE y` is kept. | both stripped |
| Indexes, `UNIQUE`, `FOREIGN KEY`, `CHECK`, `CONSTRAINT`, `FULLTEXT` | ignored | lines containing `KEY`, `UNIQUE`, `CONSTRAINT`, `foreign` (case-sensitive words) are deleted. A column line containing upper-case `KEY` is deleted with them. |
| Table options (`ENGINE=InnoDB`, charset, row format, comments) | ignored | `ENGINE=InnoDB[^;]*` is replaced by the ClickHouse engine clause. Other engines (`MyISAM`) are left in. |

### 3.17 Regexp translator internals (`convert_to_clickhouse_table_regexp`, L133-246)

The substitutions are applied in this order to the whole statement text:

1. `CREATE TABLE` → `CREATE TABLE IF NOT EXISTS `.
2. Delete `/* ... */` comments, which drops MySQL's partition comment from the body, so partitioning comes
   only from `partition_options`.
3. `AUTO_INCREMENT` → ``.
4. Type rules: `\stime\s` and `\stime(.*?)\s` → String (this also catches `timestamp`), `\sjson\s` → String,
   `\sdate\s` → Date32, `\sdatetime\s` → DateTime64(3), `\sdatetime(.*?)\s` → DateTime64\1, the
   timestamp rules (unreachable), `\spoint\s` → Point, `\sgeometry\s` → Geometry.
5. `\bDEFAULT\b.*,` → `,`.
6. Strip COLLATE and CHARACTER SET.
7. Delete generated-column lines and `VIRTUAL`. Unreachable since D-13.04-33: a statement with
   `GENERATED ALWAYS` is refused before any substitution, because deleting the line would silently drop a
   MySQL column.
8. Delete CONSTRAINT/PRIMARY KEY/UNIQUE/KEY/foreign lines.
9. Insert the bookkeeping columns before `) ENGINE` and replace `ENGINE=InnoDB...`.
10. Line loop: append ` DEFAULT NULL` to lines lacking NULL/DEFAULT. Match `^\s*(`.*?`)\s+(.*?)\s+` to record
    column dicts. Append missing commas to matched lines.
11. Second pass: Point/Geometry/geomcollection/linestring/multi*/polygon/`bit`/`bit(n)`/`binary`/`binary(n)`/
    `set(...)` → String.
12. Drop the trailing comma after `_version`.

The column dicts lack `generated`/`has_is_deleted_column`, so any data load after a regexp translation
raises `KeyError: 'generated'` in `get_column_list` (reproduced).

### 3.18 Reproduced translations of tricky DDL (ANTLR, `rmt_delete_support=True`)

Each case was produced by calling `convert_to_clickhouse_table_antlr(src, rmt, find_partitioning_options(src), None)`
on both copies. The output is identical in both except where §3.15 notes otherwise.

| Input fragment | Output fragment |
|---|---|
| `` `id` int(10) unsigned NOT NULL AUTO_INCREMENT `` | `` `id` int(10) unsigned NOT NULL `` |
| `` `zf` int(10) unsigned zerofill DEFAULT NULL `` | `` `zf` int(10) unsigned zerofill NULL `` |
| `` `d1` decimal(65,30) DEFAULT NULL `` | `` `d1` decimal(65,30) NULL `` |
| `` `dtt6` datetime(6) DEFAULT NULL `` | `` `dtt6` DateTime64(6) NULL `` |
| `` `ts` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP `` | `` `ts` DateTime64(0) NOT NULL `` (default and ON UPDATE dropped) |
| `` `e` enum('a','b,c','it''s') DEFAULT 'a' `` | `` `e` enum('a','b,c','it''s') NULL `` (default dropped) |
| `` CREATE TABLE `order` (`select` int NOT NULL, `from` varchar(10) NOT NULL, `My Col` int ..., PRIMARY KEY (`select`,`from`)) `` | `` CREATE TABLE `order` (`select` int NOT NULL, `from` varchar(10) NOT NULL, `My Col` int NULL, ... order by (`select`,`from`) ``. Backticks preserved, reserved words and spaces safe. |
| keyless table `a int NOT NULL, msg varchar(20) NOT NULL, UNIQUE KEY u (msg(10),a)` | `... engine=ReplacingMergeTree(_version,is_deleted)  order by (`msg`,`a`)` |
| keyless table `a int DEFAULT NULL, b varchar(10) NOT NULL, g int GENERATED ... VIRTUAL` | `... order by (`a`,`b`) SETTINGS allow_nullable_key=1` |
| `` `b` int GENERATED ALWAYS AS ((`a` * 2)) VIRTUAL `` | `` `b` int NULL DEFAULT (`a` * 2) `` (was `MATERIALIZED (`a` * 2)`) |
| `` `c` varchar(20) GENERATED ALWAYS AS (concat(_utf8mb4'x_', `a`)) STORED `` | `` `c` varchar(20) NULL DEFAULT concat('x_', `a`) `` (was `MATERIALIZED concat('x_', `a`)`) |
| `` `f` int GENERATED ALWAYS AS (((`attrs` & (1 << 2)) > 0)) VIRTUAL `` | `` `f` int NULL DEFAULT ((bitAnd(toUInt64(`attrs`), toUInt64((if(toUInt64(2) >= 64, bitAnd(toUInt64(1), 0), bitShiftLeft(toUInt64(1), toUInt64(2))))))) > 0) `` (was `MATERIALIZED` with `&` and `<<`, `Code: 62`) |
| `` `k` varchar(200) GENERATED ALWAYS AS (concat(`id`,_latin1'-',convert(ifnull(`n`,_utf8mb4'') using latin1),_latin1'-',ifnull(`p`,_latin1''))) STORED `` with `n int`, `p decimal(12,4)` | `` `k` varchar(200) NULL DEFAULT concat(`id`,'-',toString(ifnull(toString(`n`),'')),'-',ifnull(toDecimalString(`p`, 4),'')) `` (was a `Code: 62` at `using`, then `Code: 386`) |
| `` `p` bigint GENERATED ALWAYS AS (`a` + `b` & `c`) VIRTUAL `` | `` `p` bigint NULL DEFAULT bitAnd(toUInt64((`a` + `b`)), toUInt64(`c`)) `` (MySQL precedence: `+` before `&`) |
| `/*!50500 PARTITION BY RANGE COLUMNS(d) (...) */` | `engine=ReplacingMergeTree(_version,is_deleted) PARTITION BY d order by (`id`,`d`)` |
| `/*!50100 PARTITION BY RANGE (year(`d`)) ... */` | no PARTITION BY |
| `PRIMARY KEY (`name`(10))` | `order by (`name`(10))` |
| source column `is_deleted tinyint` | `` `is_deleted` tinyint NULL, `_version` UInt64 DEFAULT 0, `_is_deleted` UInt8 DEFAULT 0 ) engine=ReplacingMergeTree(_version,_is_deleted) `` |
| source column `_version bigint` | `UnsafeTableDefinitionError` naming `_version` (was a duplicate column and a failing CREATE) |
| source column `_sign int` with `rmt_delete_support=True` | `` `_sign` int NULL `` kept as a data column, loaded |
| `CREATE TABLE `mydb`.`qt`` | `CREATE TABLE `mydb`.`qt`` (source schema kept) |

### 3.19 Quoting and escaping summary

| Item | Where | Quoting |
|---|---|---|
| Column identifiers in DDL | ANTLR | as written in the source (backticks kept) |
| Table name in DDL | ANTLR | as written (possibly schema-qualified) |
| Database in `create database if not exists` | mysqlshell | none |
| `INSERT INTO <db>.<table>` | both data paths | none. Names needing quoting (`-`, space, percent-encoded names) break the statement. |
| `truncate table <db>.<table>` | mysqlshell | none |
| Column names in the INSERT list and `input()` structure | both | `` \` `` inside the double-quoted `--query`. `$`, `"`, `\` are not escaped. |
| `--dump_dir`, data file paths | shell | none (spaces and metacharacters break or inject) |
| Password | legacy | `shlex.quote` |
| Password | packaged | `'...'` without escaping |
| `--config-file` | legacy / packaged | `shlex.quote` / `'...'` |
| `TZ` value | shell | none (IANA names are safe) |

### 3.20 Column type overrides (`ch_sink_tools/config/column_type_overrides.py`, packaged only)

Data model:
- `DirectOverride(database, schema, table, column, target_type)` replaces the mapped type at CREATE time.
- `AliasOverride(column, alias_type, expression, database='*', schema='*', table='*')` adds a companion
  `ALIAS` column named `alias_column_name = f"{column}_{normalize_type_name(alias_type)}"`.
  `normalize_type_name` lower-cases the type, maps non-alphanumerics to `_`, collapses runs, and ends with
  exactly one `_` (`DateTime64(3)` → `datetime64_3_`).

**Consumers.** Only the PostgreSQL dumper (`postgres_dumper.py:1815-1953`, `postgres_type_mapper.build_column_defs`).
**The MySQL loader does not read overrides at all.** The streaming MySQL DDL path applies
`column_type_override.direct.*` and `.alias.*` (`MySqlDDLParserListenerImpl.java` around lines 765 and
1557), so a table created by this loader lacks configured override types and alias columns (D-13.04-27).

Configuration sources (`from_cli_args`: file takes precedence over string, neither gives `None`):

1. YAML (`from_yaml`, `yaml.safe_load`). The top-level key `column_type_overrides` is optional (the whole
   document is used otherwise):
   ```yaml
   column_type_overrides:
     direct:
       - table: "mydb.public.events"     # db.schema.table | schema.table | table | "*"
         column: "created_at"
         target_type: "DateTime64(3)"
     alias:
       - table: "mydb.public.events"
         column: "created_at"
         alias_type: "DateTime64(3)"
         expression: "parseDateTime64BestEffort(created_at)"
   ```
   The table spec is split by `_split_table_spec`: three or more parts give `(p0, p1, '.'.join(rest))`, two
   parts give `('*', schema, table)`, one part gives `('*','*',table)`, `'*'` gives all wildcards. Entries
   missing `column`/`target_type` (or `alias_type`/`expression`) are skipped with a WARNING.
2. CLI string (`from_cli_string`): comma-separated `direct:<qualified col>=<type>` and
   `alias:<qualified col>=<type>|<expr>`. The qualified column is split by `_split_qualified_column` (four
   or more, three, two or one parts). The string is split on **every comma**, so `Decimal(18,2)`,
   `DateTime64(3,'UTC')` and multi-argument expressions are cut. Reproduced:
   `direct:public.t.amount=Decimal(18,2)` gives target type `Decimal(18` plus a warning
   `unknown entry prefix in '2)'` (D-13.04-24).
3. Connector properties (`from_connector_properties`): keys `column_type_override.direct.<db>.<schema>.<table>.<col>`
   (four parts, or three with db `*`), values `<type>` or `<type>|<expr>`. Other part counts are skipped with
   a WARNING. Returns `None` when nothing is found. The PostgreSQL dumper uses it when no file or string was
   given.

Lookups. Every comparison is case-insensitive, except that a wildcard on an entry is only recognised as the
literal `'*'`.

- `get_direct_override(db, schema, table, col)` returns, in priority order: an exact match;
  `*.schema.table.col`; `*.*.table.col`; `*.*.*.col`. Within one priority level the last entry wins. **Any
  other wildcard shape never matches** (e.g. `mydb.*.events`, or `*.public.*`). Reproduced: entry
  `('mydb','*','events','ts')` gives `None` (D-13.04-25).
- `get_direct_overrides(db, schema, table)` and `get_alias_overrides(db, schema, table)` match each part
  exactly or by `'*'` **independently**, so `mydb.*.events` does match there. The reconciler uses these
  plural forms while CREATE uses the singular form, so the two disagree about which entries apply.

### 3.21 Override reconciler (`ch_sink_tools/config/override_reconciler.py`, packaged only)

`reconcile_overrides_with_existing_table(ch_conn, ch_database, table_name, schema, override_config, logger_override=None, database='*')`
is called by the PostgreSQL dumper when the target table already exists and overrides are configured. It
runs these steps:

1. Return if there are no overrides. Query
   `SELECT name, type, default_kind, default_expression FROM system.columns WHERE database = '<db>' AND table = '<t>'`
   (values interpolated into single quotes without escaping). Return if no rows come back.
2. **Direct.** For each `get_direct_overrides(database, schema, table)` entry, look up the CH column by
   **exact, case-sensitive** name. When the column is absent, log at DEBUG "will be created" and skip,
   although nothing creates a column in an existing table. When present, compare
   `_strip_nullable(existing) == _strip_nullable(configured)` as **exact strings**. On mismatch, log at ERROR
   and raise `ColumnTypeOverrideMismatchError`. The message lists four remedies: DROP TABLE, ALTER MODIFY,
   change the config, or remove the override. The reconciler itself never alters a direct-override column.
3. **Alias.** For each `get_alias_overrides` entry:
   - If the alias column is missing, run
     `` ALTER TABLE `db`.`t` ADD COLUMN `<alias>` <type> ALIAS <expr> ``.
   - If it exists and its type, expression or `default_kind` differs from the configuration (exact string
     compares), run `` ALTER TABLE `db`.`t` MODIFY COLUMN `<alias>` <type> ALIAS <expr> ``.
   ALTERs run immediately on the passed connection. There is no dry run.

ClickHouse reports types in normalised form (`Decimal(18, 2)`, `DateTime64(3, 'UTC')`) and expressions as
formatted ASTs. With the reconciler as built:
- a configured `Decimal(18,2)` against an existing `Nullable(Decimal(18, 2))` raises a false mismatch
  (reproduced with a mocked `system.columns` row);
- an alias expression `parseDateTime64BestEffort(ts,3)` is re-ALTERed on every run against CH's
  `parseDateTime64BestEffort(ts, 3)` (reproduced);
- an override for `ts` misses the CH column `Ts`, and no mismatch is raised (reproduced).

The Java reconciler compares types with `equalsIgnoreCase` and trims expressions (`ColumnTypeOverrideReconciler.java:164-214`).
This is D-13.04-26.

### 3.22 Legacy-vs-packaged differences (behaviour)

| Function / area | Legacy | Packaged | Effect |
|---|---|---|---|
| Imports | `from db.clickhouse import *`. `sys.path` is appended **after** the imports that need it (L21-25), so it only works with `PYTHONPATH` set to `sink-connector/python`. | explicit package imports | packaging only |
| `get_unix_timezone_from_mysql_timezone` (one copy, in `checksum_common.py`), `find_mysqlshell_dump_timezone` | identical (§3.9) | identical | none (D-13.04-2 fixed in both) |
| Listener fixes (D-13.04-1/6/7/28), `get_column_list`/`mysqlshell_column_expression` (D-13.04-3), `run_quick_command` (D-13.04-4), mydumper data glob (D-13.04-5) | identical | identical | none |
| Password quoting | `shlex.quote` | `'...'` | D-13.04-11 |
| Log redaction | `register_secret` + `redact_password` | none: full command at INFO | D-13.04-11 (FM-11.05-1) |
| Failure exception text | unredacted command | unredacted command | D-13.04-12 (both) |
| Password source, mysqlshell path | resolved password (CLI or config file) on argv | CLI `--clickhouse_password` only; config-file creds stay in the config file | D-13.04-13 (legacy) |
| Password source, mydumper path | resolved password | resolved password | D-13.04-13 (both) |
| `load_data` → `load_data_mysqlshell` | passes `dry_run` | passes `dry_run=False`; ignored anyway (`execute_load` reads `args.dry_run`) | none |
| `is_binary_datatype` (`db/mysql.py` vs `ch_sink_tools/db/mysql.py`) | keyword before `(`, lower-cased, exact match against 16 names | substring test (`blob`, `binary`, `varbinary`, `bit`, case-sensitive), then exact lower-case match against 12 names | D-13.04-22: `enum('bit')` and `char(10) binary` become String in packaged; `geometrycollection`, `MEDIUMBLOB` and `VARBINARY(16)` stay verbatim in packaged |
| `clickhouse_execute_conn` | closes the cursor in `finally` | does not close | resource only |
| `resolve_credentials_from_config` | `yaml.safe_load`, password masked in DEBUG | `yaml.FullLoader`, password in clear in DEBUG | not emitted by the loader (INFO) |
| Listener, `mysql_parser.py`, generated parser | identical (imports only) | identical | none |

### 3.23 Relationship with neighbouring specs

- Spec 13.03 produces the MySQL Shell dump this loader reads. The loader does not read `@.json` metadata,
  binlog position, chunk row counts or `@.done.json` completeness, so an incomplete dump is loaded silently
  (D-13.04-19). The position hand-off gap was D-13.03-1, now fixed in the dumper: it verifies the dump and
  writes `snapshot_position.json` into the dump directory (Spec 13.03, 3.8). The loader still does not read it.
- Spec 11.04 (`ch-mysql-resync`) wraps the packaged loader per table, adds exact count reconciliation and an
  optional canary, and avoids `--truncate_tables`. FM-11.04-8 is the downstream effect of the rendering
  differences recorded here (D-13.04-10; D-13.04-3 is fixed, and since the default is base64 on both sides
  `ch-mysql-resync` needs no flag for a default-configured connector — a connector explicitly set to
  `binary.handling.mode=bytes` passes `--binary_handling_mode bytes` through `--loader-cmd`).
- Spec 11.05 owns the unit-test contract. FM-11.05-1, -2, -4, -5 and -6 are restated here with their full
  control flow.

---

## 4. Invariants Preserved

| ID | Invariant | Status as built |
|---|---|---|
| INV-13.04-1 | Every loaded row carries `_version = 0` and `is_deleted = 0` (or `_sign = 1`), strictly below every streamed version, so streaming changes after the dump point always win and never tie. | **Holds** (§3.11) |
| INV-13.04-2 | A table is created as `ReplacingMergeTree` keyed so that distinct source rows stay distinct. | **Holds** for keyless tables (keyed like the stream, §3.12; rows identical in every column still collapse, as on the stream). **Violated** for prefix PKs (D-13.04-16) |
| INV-13.04-3 | Column types equal the types the streaming DDL path would declare for the same source column. | **Violated** for ENUM, DATETIME/TIMESTAMP zone, overrides (D-13.04-10/27). BIT(1) holds since the fix (`Bool`); generated columns are `DEFAULT` like the streaming path since D-13.04-33 (the expression is translated, where the streaming path copies it) |
| INV-13.04-4 | Values are stored in the same canonical rendering the streaming writer stores. | **Holds** for binary/BIT(n>1)/spatial when `--binary_handling_mode`/`--persist_raw_bytes` match the connector (§3.7.1). **Holds** for BIT(1) since the fix. **Violated** for TIME(0) (D-13.04-10). TIMESTAMP and DATETIME(6) values of a MySQL Shell dump loaded with `--clickhouse_datetime_timezone UTC` equal the streamed values (verified end to end, connector `database.connectionTimeZone: UTC`); other zones unverified. |
| INV-13.04-5 | Every source row in the dump is loaded, or the loader exits non-zero. | **Violated** only by chunk files the glob does not find and the absent count check (D-13.04-19). D-13.04-4/5/6 are fixed. |
| INV-13.04-6 | A failed chunk makes the run fail (non-zero exit). | **Holds** (clickhouse-client, decompressor and `sed` failures, §3.10) |
| INV-13.04-7 | Generated columns are not inserted. | **Holds** (§3.7.1) |
| INV-13.04-8 | The loader writes only to `--clickhouse_database`. | **Holds** for `--truncate_tables` since D-13.04-38 (`tests/test_loader_d2_fixes.py::TestTruncateTargetsClickHouseDatabase`). **Violated** by the mydumper `CREATE DATABASE` (D-13.04-20) |
| INV-13.04-9 | Credentials appear neither in logs nor on process argv. | **Violated** (D-13.04-11/12/13) |
| INV-13.04-10 | The translation is deterministic (same dump gives same DDL and same load). | **Holds** for DDL and the time zone (D-13.04-2 fixed). Load order is glob order. |

---

## 5. Verification Criteria

### 5.1 Existing tests (offline) and results

Run from `sink-connector/python` with the toolset venv Python:

- D-13.04-38..42 suites: `pytest -q -p no:cacheprovider db_load/tests/test_loader_d2_fixes.py` covers the
  `--truncate_tables` target, the `zstd` check, the mydumper escape filter (run through the shell), the empty-dump
  error and the first-failure cancellation, against both import names. With `test_mysql_resync_d2.py`,
  `test_mysql_resync.py` and `db_dump/tests` it gave **258 passed**.
- Loader suites: `pytest -q -p no:cacheprovider db_load/tests/test_clickhouse_loader_unit.py db_load/tests/test_loader_failure_modes.py`
  gave **22 passed, 2 skipped**. The skips are the declared defects FM-11.05-1 and FM-11.05-2.
- Full offline baseline (`db_compare/tests db_load/tests db_dump/tests tests`): **227 passed, 5 skipped** on
  2.11.0. With the S1 fixes and `db_load/tests/test_loader_s1_fixes.py` (83 tests, every one parametrised over
  both copies): **310 passed, 5 skipped**.

What the existing tests pin (all legacy unless noted):

- `sink-connector/python/db_load/tests/test_clickhouse_loader_unit.py::TestSchemaPathParsing::test_parse_schema_path_mydumper`, `::TestSchemaPathParsing::test_parse_schema_path_mysqlshell`, `::TestSchemaPathParsing::test_mysqlshell_table_with_special_chars`: file-name parsing (§3.4).
- `sink-connector/python/db_load/tests/test_clickhouse_loader_unit.py::TestDumpTimezone::test_finds_set_time_zone`, `::TestDumpTimezone::test_case_insensitive`, `::TestDumpTimezone::test_absent_returns_none`: `find_dump_timezone`.
- `sink-connector/python/db_load/tests/test_clickhouse_loader_unit.py::TestUnixTimezoneFromMysqlTimezone::test_utc_offset_resolves_to_a_zero_offset_zone`, `::TestUnixTimezoneFromMysqlTimezone::test_unknown_offset_is_refused` (was `test_unknown_offset_falls_back_to_utc`, which asserted the UTC fallback that FM-13.04-27 removed): legacy mapping only; both pass after the D-13.04-2 and FM-13.04-27 changes.
- `sink-connector/python/db_load/tests/test_clickhouse_loader_unit.py::TestSourceIntrospection::test_find_primary_key`, `::TestSourceIntrospection::test_find_partitioning_options_range_columns` and the related absent/true/false cases: regex helpers.
- `sink-connector/python/db_load/tests/test_clickhouse_loader_unit.py::TestDdlConversionAntlr::test_returns_ddl_and_columns`, `::TestDdlConversionAntlr::test_datetime_maps_to_datetime64`, `::TestDdlConversionAntlr::test_decimal_precision_preserved`, `::TestDdlConversionAntlr::test_replacing_merge_tree_engine`, `::TestDdlConversionAntlr::test_order_by_primary_key`, `::TestDdlConversionAntlr::test_datetime_timezone_applied_when_configured`, `::TestDdlConversionAntlr::test_no_create_table_returns_empty`: structural ANTLR contract.
- `sink-connector/python/db_load/tests/test_loader_failure_modes.py::TestLegacyLoaderFailurePath::test_logged_command_is_redacted`: legacy log redaction, and a failing load raises.
- `sink-connector/python/db_load/tests/test_loader_failure_modes.py::TestLegacyLoaderFailurePath::test_failure_message_is_redacted`: skipped, DEFECT D-13.04-12.
- `sink-connector/python/db_load/tests/test_loader_failure_modes.py::TestPackagedLoaderRedaction::test_logged_command_is_redacted`: packaged, skipped, DEFECT D-13.04-11.

`sink-connector/python/db_load/tests/test_loader_s1_fixes.py` covers both copies (offline; data pipelines run
with a stand-in `clickhouse-client` script, binary values are checked with `clickhouse local`, skipped when
it is not installed):

- `TestDumpTimezoneMapping`, `TestMysqlShellDumpTimezone`: D-13.04-2 (UTC, `Etc/GMT±N`, named zones,
  refusal when the zone is undeterminable and no flag names it (the flag supplies it when the dump records none,
  FM-13.04-27), refusal of `+05:30` and of `tzUtc: false`, identical result for
  `PYTHONHASHSEED` 0-5, `@.json` read by `load_schema`).
- `TestKeylessSortingKey`: D-13.04-1 (all-columns key with `allow_nullable_key`, NOT NULL UNIQUE key
  table- and column-level, nullable UNIQUE fallback, PK unchanged, refusals not passed to the regexp fallback,
  regexp refusal).
- `TestSourceColumnsNamedLikeBookkeeping`: D-13.04-6. `TestColumnModifiers`: D-13.04-7, D-13.04-28.
- `TestBinaryRepresentation`: D-13.04-3 (expressions per mode and per decode function, values via
  `clickhouse local`).
- `TestPipelineFailure`: D-13.04-4 (`false | cat`, a truncated `.tsv.zst` through `load_data_mysqlshell`, a
  truncated `.dat.gz` through `load_data`, both with `execute_load` raising).
- `TestMydumperDataFileDiscovery`: D-13.04-5. `test_resync_isolated_table_dir_carries_the_dump_metadata`:
  the `@.json` hand-off to `ch-mysql-resync` loads.

`sink-connector/python/db_load/tests/test_loader_generated_columns.py` covers generated columns in both copies
(D-13.04-33, -9, -23; the value checks run the translated DDL in `clickhouse local`, skipped when it is not
installed; with it the offline suites give 653 passed, 4 skipped):

- `TestBitFlagColumns`: the real-schema columns `((attrs & (1 << n)) > 0)` (two VIRTUAL, one STORED) become
  `DEFAULT` expressions, stay out of the INSERT, and give MySQL's values for 5, NULL, 16, -1 and 0.
- `TestPrecedenceAndOperators`: unparenthesised chains regrouped by MySQL precedence, values equal to a model of
  MySQL's unsigned 64-bit bit operations for ten expressions over six rows, a shift by 64 or more giving 0 on
  both ClickHouse code paths, `_`-prefixed identifiers kept.
- `TestPassThrough`: expressions ClickHouse already accepted (IS [NOT] NULL, CASE, arithmetic, `/`, AND,
  `coalesce`, `ifnull`, `concat`, `if`, string comparisons) are emitted exactly as before except `DEFAULT` for
  `MATERIALIZED`, and load in `clickhouse local` (they also loaded with the pre-fix loader); a STORED
  `concat(id,'-',ifnull(account,''),'-',ifnull(book,''))` key loads with MySQL's values; `concat(_code,'x')`
  keeps `_code` (D-13.01-3).
- `TestNonIntegerBitOperands`: a bit operator on a decimal, floating-point or string column or a decimal literal
  raises `UnsafeTableDefinitionError` naming the table and the column, with the `clickhouse local` evidence that
  `toUInt64` truncates where MySQL rounds.
- `TestConvertUsingAndMixedIfnull`: a STORED key with `CONVERT(... USING latin1)` and `IFNULL` of an integer, a
  date and a decimal with `''` loads with MySQL's values (NULL propagation of CONVERT and CONCAT included);
  `COALESCE` of a number and a string; same-kind `IFNULL`/`COALESCE` unchanged; CONVERT/IFNULL over a
  floating-point, binary or BIT(1) column refused, with the `clickhouse local` texts that differ from MySQL's.
- `TestNumbersWrittenAsText`: a decimal column in CONCAT, quotients and decimal sums and products in string-typed
  columns, and CONCAT_WS give MySQL's text for six rows (negative, zero divisor, NULL, empty string) against a
  model of MySQL's precision rules; a numeric column is untouched; FLOAT/DOUBLE and BIT(1) in CONCAT and an
  unmodelled quotient still load, with a WARNING naming the table, the column and the divergence.
- `TestDecimalColumns`: quotients, a decimal product, a quotient plus a decimal and an integer product stored in
  DECIMAL generated columns of other scales give MySQL's values for seven rows (2/3 → 0.6667, negative halves,
  zero and NULL divisors) against a Python `Decimal` model of MySQL's scale and rounding rules, with the
  `clickhouse local` evidence that the untranslated cast truncates.
- `TestRegexpFallback`: the regexp fallback refuses generated columns.

A throwaway sweep (outside the repository) translated, the way the loader does, every table with generated
columns in the DDL of a MySQL schema that uses them (5 distinct tables, 12 generated columns, 9 distinct
expressions: bit flags `((x & (1 << n)) > 0)`, an `IS NOT NULL ... AND ...` chain, and one concatenated key with
19 `CONVERT ... USING`, 32 `IFNULL` and 64 charset introducers) and executed each CREATE plus an INSERT in
`clickhouse local`: 2.11.0 creates 3 of 5 (`Code: 62` at `&` and at `using`), the fix creates 5 of 5.

`sink-connector/python/db_load/tests/test_loader_datetime_clamp.py` covers out-of-range DATETIME values in both
copies (D-13.04-34; with it the offline suites give 672 passed, 4 skipped): the INSERT `load_data_mysqlshell`
builds is executed in `clickhouse local` (rows through `format(TSV, ...)` instead of `input()`) with
`--clickhouse_datetime_timezone` UTC and none, under the server zones UTC and America/Chicago; `9999-12-31
23:59:59.999999`, `2299-12-31 23:59:59.000001`, `1000-01-01`, `1899-12-31 23:59:59`, MySQL's zero date and both
bounds store the connector's bound instants, NULL stays NULL, an in-range value is converted as before, also
in a `--data_only` load into a `DateTime64(.., 'UTC')` table the loader did not create
(`::test_data_only_load_into_a_table_created_elsewhere`; the version that cast to the translation failed it, and
end to end `tests_e2e/mysql/test_mysql_04_resync.py::test_unlogged_change_is_reported_then_repaired_by_resync`).

`sink-connector/python/db_load/tests/test_loader_time_text.py` covers TIME columns in both copies (D-13.04-35; with
it the offline suites give 677 passed, 4 skipped): the loader's own INSERT, executed in `clickhouse local`, stores
TIME, TIME(3) and TIME(6) values (negative, above 24 h, with and without a fraction, NULL) exactly as a model of the
connector's `MicroTimeConverter.convert` formats them; a non-String target and TIMESTAMP are untouched. End to end,
`pyops.ledger` carries a TIME and a TIME(3) column, so
`tests_e2e/mysql/test_mysql_03_snapshot.py::test_loaded_values_equal_the_streamed_values[ledger]` and
`::test_production_job_matches_the_loaded_snapshot` compare the loaded TIME text with the streamed text and with
MySQL.

No test covers the type mapping table, overrides or the reconciler. BIT(1) is covered by
`sink-connector/python/db_load/tests/test_loader_bit1_bool.py` (both copies: `Bool` declared, true/false
loaded under every binary mode, values checked with `clickhouse local`).

End to end, `sink-connector/python/tests_e2e/mysql` (CI job `python-toolset-e2e-mysql`) loads a real
consistent MySQL Shell dump (`db_dump/mysql_dumper.py`) into a fresh database with `db_load/clickhouse_loader.py
--mysqlshell --rmt_delete_support --binary_handling_mode base64 --clickhouse_datetime_timezone UTC` (the
flags are written out; base64 is also the default on both sides), the
settings of the connector that streams the same tables, and verifies it with the production checksum job:
- `sink-connector/python/tests_e2e/mysql/test_mysql_03_snapshot.py::test_loader_fills_a_fresh_database`
- `sink-connector/python/tests_e2e/mysql/test_mysql_03_snapshot.py::test_production_job_matches_the_loaded_snapshot`
  (every table MATCH; BIT(1) part of D-13.04-10)
- `sink-connector/python/tests_e2e/mysql/test_mysql_03_snapshot.py::test_keyless_table_keeps_every_row_after_optimize_final` (D-13.04-1)
- `sink-connector/python/tests_e2e/mysql/test_mysql_03_snapshot.py::test_loaded_values_equal_the_streamed_values`
  (TIMESTAMP(6), DATETIME(6), BINARY/VARBINARY/BLOB, BIT(1), BIT(16) equal to the streamed rows; D-13.04-2, -3)
- `sink-connector/python/tests_e2e/mysql/test_mysql_03_snapshot.py::test_loader_fails_loudly_on_a_corrupt_dump_chunk` (D-13.04-4)
- `sink-connector/python/tests_e2e/mysql/test_mysql_05_justification.py::test_loader_loads_a_table_with_a_dollar_in_its_name`
  (strict xfail, D-13.04-32)
- `sink-connector/python/tests_e2e/mysql/test_mysql_03_snapshot.py::test_loader_computes_generated_bit_flag_columns`
  and `::test_production_job_matches_the_loaded_generated_columns` (D-13.04-33: a table with VIRTUAL and STORED
  bit-flag columns in a database the connector does not replicate, dumped and loaded, values equal to MySQL's,
  the production job MATCH)
- the packaged loader through `ch-mysql-resync patch` (Spec 13.08):
  `sink-connector/python/tests_e2e/mysql/test_mysql_04_resync.py::test_unlogged_change_is_reported_then_repaired_by_resync`

Not reachable end to end with MySQL Shell dumps: D-13.04-5 (mydumper layout) and D-13.04-7 (`SHOW CREATE TABLE`
writes `DEFAULT NULL` in upper case, so a lower-case `null` never reaches the loader).

### 5.2 Acceptance criteria (each is a test to add; GAP until added)

1. Keyless DDL never yields `order by tuple()` (both translators, both copies). **Covered** (§5.1).
2. `get_unix_timezone_from_mysql_timezone` is deterministic across `PYTHONHASHSEED` values, refuses unknown offsets
   and, for `None`, requires `--source_timezone` (FM-13.04-27), and never returns a DST zone for a fixed offset (packaged). **Covered**.
3. For a MySQL Shell dump with a `varbinary` and a `bit(1)` column, the rendered INSERT applies the binary
   transform that matches the configured connector rendering. **Covered**, BIT(1) included
   (`sink-connector/python/db_load/tests/test_loader_bit1_bool.py::test_bit1_values_are_true_false_under_every_binary_mode`).
4. A data pipeline whose decompressor fails makes the loader exit non-zero (`set -o pipefail` or equivalent).
   **Covered**. An empty chunk is refused unless the dump metadata says the chunk is empty: GAP (D-13.04-19).
5. The mydumper data glob is independent of `-` in `--dump_dir`. **Covered**.
6. `--truncate_tables` targets `--clickhouse_database`, with both names backtick-quoted. **Covered**
   (`sink-connector/python/db_load/tests/test_loader_d2_fixes.py::TestTruncateTargetsClickHouseDatabase`, D-13.04-38).
7. Generated columns are emitted as `DEFAULT (expr)`, matching Spec 06.06. **Covered** (D-13.04-33, §5.1), with
   the expression translated rather than copied.
8. The type mapping in §3.15 equals the streaming DDL path's mapping for every row marked as divergent.
9. After loading, `count()` per table equals the dump's row count, or the loader exits non-zero.
10. The packaged loader redacts credentials in logs and exceptions, and quotes them with `shlex.quote`.
11. A server-backed integration test confirms the ClickHouse acceptance of every emitted type spelling in
    §3.15, and the zone used to parse `TIMESTAMP` text in `input()` under `--use_client_time_zone 1`. Both
    are unverified here because no database may be contacted. **Partially covered offline**: the `input()`
    half is now measured with `clickhouse local` — the emitted declaration parses the same UTC text to the same
    instant under `TZ=UTC`, `America/Chicago` and `Europe/London`, and a zone-less declaration does not —
    `db_load/tests/test_loader_timestamp_input_zone.py::TestParsedInstant` (D-13.04-37). The type-spelling
    acceptance half stays a GAP.
12. Overrides: the CLI string accepts commas inside parentheses. Singular and plural lookups agree. The
    reconciler compares normalised types and expressions case-insensitively.

### 5.3 Offline reproduction scripts used by this spec

All scripts live in the throwaway repro directory (not part of the repo) and were run with the toolset venv
Python. No database was contacted: driver connections, `clickhouse-client` and `which` were mocked, and
`wc -l` stood in for clickhouse-client.

| Script | What it checks |
|---|---|
| `r1_translate.py` | both translators on 15 DDL cases (§3.15, §3.18) |
| `r2_flow.py` | `main()` end to end with mocks: SQL issued, command templates, truncate target, chunk failure, mydumper assertion, `-` in path, config-file password on argv, `--clickhouse_secure False` |
| `r3_overrides.py` | override parsing and lookups, reconciler with a mocked `system.columns` |
| `r4_pure.py` | time-zone mapping, dead binary transform, regexp metadata `KeyError`, virtual-column collisions, `is_binary_datatype` copies, CHARSET flag, generated-expression strip |
| `r5_dst.py` | the zone each copy picks for `+00:00` in January, across hash seeds |
| `r6_grammar.py` | which MySQL 8 constructs make ANTLR raise |
| `r7_pipefail.py` / `r8_zstd.py` | pipeline exit status with truncated or missing gzip/zstd chunks |

---

## 6. Failure Modes & Recovery

- **FM-13.04-1 Keyless source table collapses to one row**
  - **Trigger**: a MySQL table without `PRIMARY KEY` (with or without UNIQUE keys) is loaded.
  - **Behaviour**: both translators emit `ORDER BY tuple()` with `ReplacingMergeTree` (`CreateTableMySQLParserListener.py:145,182-183`, `clickhouse_loader.py:140-144`). Every row has the same sorting key, so background merges and `FINAL` keep one row (Spec 08.05 §3.2, measured there with clickhouse local).
  - **Detection**: `SELECT count() FROM t FINAL` falls far below the MySQL count. The checksum job (11.02) reports a mismatch. Nothing at load time.
  - **Blast radius**: all rows of every keyless table, silently, after the first merge.
  - **Recovery**: drop and recreate the table with a sorting key of all columns (as the connector does) or a declared identity, then reload.
  - **RTO**: unmeasured (no server). The time to recreate and reload the table.
  - **Test**: `sink-connector/python/db_load/tests/test_loader_s1_fixes.py::TestKeylessSortingKey::test_no_key_uses_every_stored_column_and_allows_nullable_key`;
    end to end `sink-connector/python/tests_e2e/mysql/test_mysql_03_snapshot.py::test_keyless_table_keeps_every_row_after_optimize_final`
  - **FIXED**: D-13.04-1. The listener keys a keyless table like the streaming DDL path (NOT NULL UNIQUE key, else all stored columns with `allow_nullable_key=1` when needed, §3.12); the regexp fallback refuses it.

- **FM-13.04-2 Packaged loader interprets TIMESTAMP text in a random zone**
  - **Trigger**: `ch-mysql-load` or `ch-mysql-resync` (packaged) on any MySQL Shell dump, or a mydumper dump without `SET TIME_ZONE`.
  - **Behaviour**: `get_unix_timezone_from_mysql_timezone` iterates an unsorted set, keeps the last iterated zone when nothing matches, and matches offsets at `now()` (`ch_sink_tools/db_load/clickhouse_loader.py:268-285`). The zone is exported as `TZ` for `clickhouse-client --use_client_time_zone 1`. Reproduced: `None` gives `Japan`, `Europe/Lisbon` or `Europe/San_Marino` by seed, and a January run gives `Europe/Dublin`, `WET` or `Antarctica/Troll` for `+00:00` in 4 of 10 seeds.
  - **Detection**: the TIMESTAMP columns differ from MySQL by whole hours in a value-level checksum. Each loader log line shows `export TZ=<zone>`.
  - **Blast radius**: every TIMESTAMP value of every table in the run (all, or only DST-period values).
  - **Recovery**: re-run the load with the legacy copy (`--loader-cmd`) or with `PYTHONHASHSEED` pinned to a seed known to pick a UTC-equivalent zone, until fixed. Reload the affected tables.
  - **RTO**: unmeasured (no server). The time to reload the affected tables.
  - **Test**: `sink-connector/python/db_load/tests/test_loader_s1_fixes.py::TestDumpTimezoneMapping::test_deterministic_across_hash_seeds`
  - **FIXED**: D-13.04-2. Both copies map the zone deterministically (`UTC`, `Etc/GMT±N` or a named zone; an undeterminable zone is refused unless `--source_timezone` names it, D-13.04-36) and take the MySQL Shell zone from `@.json` `tzUtc` (§3.9).

- **FM-13.04-3 Binary, BIT and spatial values loaded as base64 text**
  - **Trigger**: a MySQL Shell dump of a table with `binary`/`varbinary`/`blob`/`bit`/spatial columns.
  - **Behaviour**: `get_column_list(transform=True)` tests `is_binary_datatype` on the **translated** type `String` (`clickhouse_loader.py:398`, `CreateTableMySQLParserListener.py:127-130`). The decode transform never runs, so the dump's base64 text is stored verbatim. The connector stores base64 text by default, lower-case hex under `binary.handling.mode=bytes` (raw bytes with `persist.raw.bytes`) or upper-case hex under `binary.handling.mode=hex` (Spec 07.05 §3.2).
  - **Detection**: a value checksum reports mismatches on binary columns. `ch-mysql-resync`'s canary fails (FM-11.04-8).
  - **Blast radius**: every binary-family value in snapshot rows. Rows streamed later use the connector's rendering, so one column mixes two renderings.
  - **Recovery**: transform in place with `ALTER TABLE ... UPDATE col = lower(hex(base64Decode(col)))` on snapshot rows (`_version = 0`), or reload after a fix.
  - **RTO**: unmeasured (no server). The duration of one mutation per affected table.
  - **Test**: `sink-connector/python/db_load/tests/test_loader_s1_fixes.py::TestBinaryRepresentation::test_values_match_the_connector_rendering`;
    end to end (connector `binary.handling.mode: base64`, loader `--binary_handling_mode base64`)
    `sink-connector/python/tests_e2e/mysql/test_mysql_03_snapshot.py::test_loaded_values_equal_the_streamed_values`
  - **FIXED**: D-13.04-3. The transform classifies by the MySQL type, decodes as the dump metadata says, and renders per `--binary_handling_mode`/`--persist_raw_bytes` (both default to the connector's own default, base64, §3.7.1).

- **FM-13.04-4 Decompressor failure is invisible and the chunk is loaded partially or not at all**
  - **Trigger**: a truncated, corrupt, unreadable or vanished `.tsv.zst` or `.dat.gz` chunk.
  - **Behaviour**: the pipeline status is clickhouse-client's (`/bin/sh` without pipefail, `clickhouse_loader.py:47-60,549` and P517). `--throw_if_no_data_to_insert=0` accepts empty input. Reproduced: truncated zst gives rc 0 with 91 500 of 200 000 rows, missing file gives rc 0 with 0 rows, truncated gz gives rc 0 with 49 865 of 100 000 rows.
  - **Detection**: only the INFO log line with zstd's message (`premature end`, `can't stat`). A later count check (11.04 does one) or checksum catches it.
  - **Blast radius**: the rows of the affected chunk. Exit code 0.
  - **Recovery**: re-dump or repair the chunk. Truncate the target table and reload it.
  - **RTO**: unmeasured (no server). Reload time of one table.
  - **Test**: `sink-connector/python/db_load/tests/test_loader_s1_fixes.py::TestPipelineFailure::test_truncated_mysqlshell_chunk_fails_the_load`;
    end to end (a real dump with a chunk zstd cannot decode)
    `sink-connector/python/tests_e2e/mysql/test_mysql_03_snapshot.py::test_loader_fails_loudly_on_a_corrupt_dump_chunk`
  - **FIXED**: D-13.04-4. Pipelines run under `bash -o pipefail`, so a failing decompressor or `sed` fails the load (exit 1, §3.10).

- **FM-13.04-5 mydumper dump directory containing `-` loads nothing**
  - **Trigger**: mydumper layout with a `-` anywhere in `--dump_dir` or in a table name. This requires first getting past D-13.04-14.
  - **Behaviour**: `files.split("-")[0]` truncates the full path, and the `.dat.gz` glob is empty (`clickhouse_loader.py:428-430`). Reproduced: `dump-mydumper/` gives 0 commands, exit 0.
  - **Detection**: empty tables after a successful run.
  - **Blast radius**: every table of the dump.
  - **Recovery**: move or rename the dump directory without `-`, then re-run `--data_only`.
  - **RTO**: unmeasured (no server). The rename plus a full data load.
  - **Test**: `sink-connector/python/db_load/tests/test_loader_s1_fixes.py::TestMydumperDataFileDiscovery::test_dash_in_dump_dir_still_finds_data`
  - **FIXED**: D-13.04-5. The data glob strips only the `-schema.sql.gz` suffix and glob-escapes the prefix (§3.4).

- **FM-13.04-6 Source column named like a bookkeeping column is not loaded**
  - **Trigger**: a source column `_sign` (with `--rmt_delete_support`), `_is_deleted`, or `_version`.
  - **Behaviour**: the virtual-column filter drops the column from the INSERT (`clickhouse_loader.py:388,528`). `_sign` stays NULL silently (reproduced: load list `` \`id\` `` only). `_version` produces a duplicate column and CREATE fails.
  - **Detection**: the column is entirely NULL, and a checksum mismatch appears.
  - **Blast radius**: one column of the affected tables.
  - **Recovery**: pass `--virtual_columns` without the colliding name, or rename at the source, then reload.
  - **RTO**: unmeasured (no server). Reload time of the table.
  - **Test**: `sink-connector/python/db_load/tests/test_loader_s1_fixes.py::TestSourceColumnsNamedLikeBookkeeping::test_source_sign_and_is_deleted_lookalikes_are_loaded`
  - **FIXED**: D-13.04-6. Every ANTLR source column is loaded whatever its name; a collision with an appended bookkeeping column raises `UnsafeTableDefinitionError` (§3.7.1, §3.11).

- **FM-13.04-7 Lower-case `null` turns NULL into empty string**
  - **Trigger**: hand-written DDL with a lower-case `null` modifier (`SHOW CREATE TABLE` writes `NULL`).
  - **Behaviour**: `nullable=False` (`CreateTableMySQLParserListener.py:65,77-86`) while the column is Nullable, so the input structure declares `String` and the TSV `\N` cannot be NULL. Reproduced metadata `nullable False` for `` `a` varchar(10) null ``. The conversion of `\N` to `''` follows ClickHouse's `input_format_null_as_default`, not verified offline.
  - **Detection**: count of NULLs differs in a checksum.
  - **Blast radius**: NULLs of the affected columns.
  - **Recovery**: `ALTER TABLE ... UPDATE col = NULL WHERE col = ''` only if `''` never occurs at the source. Otherwise reload.
  - **RTO**: unmeasured (no server). One mutation or one reload.
  - **Test**: `sink-connector/python/db_load/tests/test_loader_s1_fixes.py::TestColumnModifiers::test_lower_case_null_is_nullable`
  - **FIXED**: D-13.04-7. The NULL modifier test is case-insensitive (§3.16).

- **FM-13.04-8 `--truncate_tables` truncates a table in the source-named database**
  - **Trigger**: `--mysqlshell --truncate_tables` where a ClickHouse database named like the MySQL schema exists (typically the live replica, while `--clickhouse_database` is a scratch database).
  - **Behaviour**: `truncate table <mysql_source_database>.<table>` (`clickhouse_loader.py:518-521`, P486-489). Reproduced: `truncate table mydb.t1` with target `mydb_ch`. When the source-named database does not exist, the statement fails and the run aborts. The target table is never truncated.
  - **Detection**: the live replica table is suddenly empty. Spec 11.04 documents the hazard and never passes the flag.
  - **Blast radius**: one full live table per loaded table.
  - **Recovery**: restore the live table (resync per 11.04, or reload from a dump while streaming continues). Rows streamed after the truncate are newer and survive a re-load.
  - **RTO**: unmeasured (no server). A full table reload.
  - **Test**: GAP.
  - **DEFECT**: D-13.04-8.

- **FM-13.04-9 Generated columns break the load or the stream**
  - **Trigger**: a table with `GENERATED ALWAYS AS` columns is created by the loader, and then streamed.
  - **Behaviour** (before the fix): `<type> NULL MATERIALIZED <mysql expr>`, the MySQL expression copied verbatim. An operator ClickHouse lacks (`&`, `|`, `^`, `<<`, `>>`, `~`) or a MySQL-only function fails the CREATE (`Code: 62` at `&` on a real schema with bit-flag columns), so the table, and with it the load, fails (loader exit 1). A valid expression gives a MATERIALIZED column, which rejects the values the connector streams (Code 44, Spec 06.06 §3.1).
  - **Detection**: a CREATE error at load (loud); connector insert errors and growing lag on the table.
  - **Blast radius**: every table with such a column; the batch it shares with the connector.
  - **Recovery**: create the table by hand with `DEFAULT <ClickHouse expression>` columns, then run `--data_only`.
  - **RTO**: unmeasured. Manual DDL time.
  - **Test**: `sink-connector/python/db_load/tests/test_loader_generated_columns.py::TestBitFlagColumns::test_loaded_rows_get_mysql_values`;
    end to end `sink-connector/python/tests_e2e/mysql/test_mysql_03_snapshot.py::test_loader_computes_generated_bit_flag_columns`.
  - **FIXED**: D-13.04-33, D-13.04-9. `DEFAULT <expression>`, passed through except for charset introducers and the translated bit operators; a bit operator on a non-integer operand refuses the table with `UnsafeTableDefinitionError` naming it.

- **FM-13.04-10 Snapshot types or renderings differ from the stream's**
  - **Trigger**: ENUM, BIT(1), SET, DATETIME/TIMESTAMP, TIME(0) or JSON columns.
  - **Behaviour**: as tabulated in §3.15. ENUM becomes `Enum8` (a later MySQL label, or MySQL's invalid `''`, then fails to insert). BIT(1) becomes `String` (the stream writes Bool renderings into it). DATETIME/TIMESTAMP have no zone. TIME(0) text lacks `.000000`.
  - **Detection**: value checksum mismatches and connector insert errors on Enum columns.
  - **Blast radius**: affected columns of affected tables. ENUM failures stall replication.
  - **Recovery**: `ALTER TABLE ... MODIFY COLUMN` to the streaming type, then fix the renderings by mutation or reload.
  - **RTO**: unmeasured (no server). ALTER and mutation duration.
  - **Test**: BIT(1): `sink-connector/python/db_load/tests/test_loader_bit1_bool.py::test_bit1_columns_are_declared_bool`
    and, end to end, `sink-connector/python/tests_e2e/mysql/test_mysql_03_snapshot.py::test_production_job_matches_the_loaded_snapshot`.
    ENUM, SET, TIME(0), zones: GAP.
  - **DEFECT**: D-13.04-10 (its BIT(1) part is fixed: `Bool`, loaded as true/false).

- **FM-13.04-26 A table whose name MySQL Shell percent-encodes aborts the whole load**
  - **Trigger**: a MySQL Shell dump of a table whose name contains a character MySQL Shell encodes in file
    names, for example `$` (`temp_fx$rates` is written as `pyops@temp_fx%24rates@@0.tsv.zst`).
  - **Behaviour**: the data phase takes the table name from the data file name without decoding it and pastes
    it unquoted into `INSERT INTO <db>.temp_fx%24rates`; ClickHouse rejects the statement (Code 62, syntax
    error at `%`), `execute_load` raises and the loader exits 1 after the other chunks finished.
  - **Detection**: loud (exit 1, `command ... failed`).
  - **Blast radius**: no snapshot of the database that holds such a table (the other tables may be loaded
    partially).
  - **Recovery**: dump such tables apart (`--exclude_tables_regex` for the main dump) and load them by hand.
  - **RTO**: unmeasured.
  - **Test**: `sink-connector/python/tests_e2e/mysql/test_mysql_05_justification.py::test_loader_loads_a_table_with_a_dollar_in_its_name`
    (strict xfail pinning the defect).
  - **DEFECT**: D-13.04-32.

- **FM-13.04-11 Credentials exposed**
  - **Trigger**: a run with `--clickhouse_password` (packaged), a failing load (legacy), or any legacy run with config-file credentials.
  - **Behaviour**: the packaged copy logs `--password '<pw>'` at INFO and builds a broken or injectable shell string for passwords with quotes (P421,466,445). Both copies raise `AssertionError` containing the full command. The legacy copy puts `--password <pw>` from the config file on the clickhouse-client argv (L418-421,494-498). All of this was reproduced.
  - **Detection**: grep the logs, or `ps` during a load.
  - **Blast radius**: the ClickHouse loader account.
  - **Recovery**: rotate the password, scrub the logs, and run with `--clickhouse_config_file` (packaged mysqlshell path) until fixed.
  - **RTO**: unmeasured (no server). The time to rotate the credential.
  - **Test**: `sink-connector/python/db_load/tests/test_loader_failure_modes.py::TestPackagedLoaderRedaction::test_logged_command_is_redacted` and `sink-connector/python/db_load/tests/test_loader_failure_modes.py::TestLegacyLoaderFailurePath::test_failure_message_is_redacted` (both skipped as defects). The argv exposure is a GAP.
  - **DEFECT**: D-13.04-11, D-13.04-12, D-13.04-13.

- **FM-13.04-12 One chunk fails to load**
  - **Trigger**: clickhouse-client returns non-zero (parse error, server down, too many partitions).
  - **Behaviour**: `execute_load` raises. `wait_for_loads` re-raises the first failure and cancels every chunk that has not started (D-13.04-42; running chunks finish at `shutdown(wait=True)`). Before the fix 3 of 3 commands ran after the failure. The exit code is 1. Partial data remains, with no retry or cleanup (FM-11.05-6).
  - **Detection**: non-zero exit and a traceback with `command ... failed`.
  - **Blast radius**: the failed table is partial. Other tables in the run are complete or partial.
  - **Recovery**: fix the cause, truncate the affected target tables, and re-run `--data_only`. Snapshot rows tie at version 0, so a re-run without truncation is idempotent in content but doubles parts until merged.
  - **RTO**: unmeasured (no server). Reload of the affected tables.
  - **Test**: `sink-connector/python/db_load/tests/test_loader_failure_modes.py::TestLegacyLoaderFailurePath::test_logged_command_is_redacted` (a failing load raises).

- **FM-13.04-13 mydumper mode cannot run**
  - **Trigger**: any run without `--mysqlshell`.
  - **Behaviour**: `assert args.mysqlshell and check_program_exists('zstd')` fails (`clickhouse_loader.py:639-640`, P607-608). Reproduced: `AssertionError: zstd should be in the PATH for util.dumpSchemas load`. Under `python -O` all asserts vanish and the checks are skipped.
  - **Detection**: immediate traceback.
  - **Blast radius**: the mydumper workflow (no data touched).
  - **Recovery**: none without a code change. Use a MySQL Shell dump.
  - **RTO**: unmeasured (no server). Immediate failure.
  - **Test**: GAP.
  - **DEFECT**: D-13.04-14.

- **FM-13.04-14 Emitted DDL is rejected by ClickHouse**
  - **Trigger**: ZEROFILL, SET, a column-level COLLATE, float dimensions, prefix-length PK, multi-column RANGE COLUMNS. (A generated expression with `_`-prefixed identifiers was one; generated expressions are translated or refused since D-13.04-33.)
  - **Behaviour**: the text is passed verbatim (§3.15, §3.12). The first rejected CREATE aborts the schema phase (exit 1). Later tables are not created.
  - **Detection**: an exception from the driver at CREATE TABLE.
  - **Blast radius**: the schema phase stops at the first bad table.
  - **Recovery**: create the offending tables by hand with corrected DDL, then run `--data_only`.
  - **RTO**: unmeasured (no server). Manual DDL time.
  - **Test**: GAP (needs a server-backed test, §5.2 item 11).
  - **DEFECT**: D-13.04-15, D-13.04-16, D-13.04-17. (D-13.04-23 is fixed.)

- **FM-13.04-15 Raw partition key creates too many partitions**
  - **Trigger**: MySQL `PARTITION BY RANGE COLUMNS(<date or datetime column>)`.
  - **Behaviour**: `PARTITION BY <col>` gives one partition per distinct value (`clickhouse_loader.py:118-130`). Blocks spanning more than 1000 (mysqlshell) or 100 (mydumper) values fail, and otherwise parts accumulate.
  - **Detection**: `Too many partitions for single INSERT block`, or a high `system.parts` count.
  - **Blast radius**: one table. Merge pressure affects the server.
  - **Recovery**: recreate with `PARTITION BY toYYYYMM(col)` (or none) and reload.
  - **RTO**: unmeasured (no server). The time to recreate and reload.
  - **Test**: GAP.
  - **DEFECT**: D-13.04-17.

- **FM-13.04-16 Regexp fallback produces unusable output**
  - **Trigger**: ANTLR raises on the DDL, e.g. a plain `SRID 4326`.
  - **Behaviour**: INFO log `Use regexp DDL converter` (`clickhouse_loader.py:262-265`). Then TIMESTAMP becomes `String`, a source `is_deleted` is duplicated, a column-level PK is lost, and `DEFAULT NULL` lands on non-Nullable columns. Any data load raises `KeyError: 'generated'` (reproduced). This is FM-11.05-5.
  - **Detection**: the INFO line, a CREATE error or the `KeyError` traceback.
  - **Blast radius**: the table, or the whole data phase (the `KeyError` aborts the run).
  - **Recovery**: create the table by hand and run `--data_only` (the re-parse falls back again and fails). In practice, edit the DDL in the dump so ANTLR accepts it.
  - **RTO**: unmeasured (no server). Manual DDL time.
  - **Test**: GAP.
  - **DEFECT**: D-13.04-18.

- **FM-13.04-17 Incomplete dump loaded as complete**
  - **Trigger**: missing chunk files, a non-zstd MySQL Shell dump, or a dump still in progress.
  - **Behaviour**: data files are taken from globs only, `@.done.json` and chunk metadata are never read, and there is no `count()` check (§3.10). The table loads with fewer or zero rows and exit 0.
  - **Detection**: an external count or checksum (11.02, 11.04).
  - **Blast radius**: any table of the dump.
  - **Recovery**: complete the dump, truncate, reload.
  - **RTO**: unmeasured (no server). Reload time.
  - **Test**: GAP.
  - **DEFECT**: D-13.04-19.

- **FM-13.04-18 Schema phase cannot be re-run, or creates the wrong database**
  - **Trigger**: re-running without `--data_only`, or a mydumper dump with `--clickhouse_database` different from the source name.
  - **Behaviour**: the ANTLR DDL has no `IF NOT EXISTS`, so CREATE fails. mydumper runs the dump's `CREATE DATABASE <source>` verbatim (reproduced). mysqlshell swallows a database-creation error (`clickhouse_loader.py:339-344`).
  - **Detection**: `Table ... already exists` or `Database ... doesn't exist` exceptions.
  - **Blast radius**: the run aborts. Nothing is overwritten.
  - **Recovery**: use `--data_only` for re-runs, and pre-create the target database.
  - **RTO**: unmeasured (no server). Minutes of operator time.
  - **Test**: GAP.
  - **DEFECT**: D-13.04-20.

- **FM-13.04-19 `--clickhouse_secure False` enables TLS**
  - **Trigger**: passing any value to `--clickhouse_secure`.
  - **Behaviour**: string truthiness (L589-590): `'False'` gives `--secure` and `secure=True` (reproduced).
  - **Detection**: connection errors against a plain-text port.
  - **Blast radius**: the run cannot connect.
  - **Recovery**: omit the flag for plain text.
  - **RTO**: unmeasured (no server). Immediate.
  - **Test**: GAP.
  - **DEFECT**: D-13.04-21.

- **FM-13.04-20 Snapshot re-loaded over streamed rows has no effect**
  - **Trigger**: `--data_only` into a table that already holds streamed rows, expecting it to repair divergence.
  - **Behaviour**: snapshot rows carry `_version = 0` and lose to every streamed row (§3.11). Only keys absent from the table appear. This is the designed precedence.
  - **Detection**: the checksum still fails after the "repair".
  - **Blast radius**: none beyond the unrepaired divergence.
  - **Recovery**: use `ch-mysql-resync` (scratch table plus `REPLACE PARTITION`, 11.04).
  - **RTO**: unmeasured (no server). One resync run.
  - **Test**: GAP: a unit test asserting that `_version` and `is_deleted` are never in the INSERT column list.

- **FM-13.04-21 Packaged binary predicate diverges from the legacy one**
  - **Trigger**: the packaged loader on `enum('bit',...)`, `char(n) binary`, `geometrycollection` or upper-case binary types.
  - **Behaviour**: substring and case-sensitive matching (`ch_sink_tools/db/mysql.py:13-17`). Reproduced: `enum('bit','byte')` becomes `String` in packaged but stays an Enum in legacy, and `geometrycollection` is passed verbatim in packaged.
  - **Detection**: different DDL from the two copies.
  - **Blast radius**: the affected columns (type, and CREATE failure for `geometrycollection`).
  - **Recovery**: ALTER the column type, or create the table by hand.
  - **RTO**: unmeasured (no server). One ALTER.
  - **Test**: GAP.
  - **DEFECT**: D-13.04-22.

- **FM-13.04-22 Override CLI string cut at commas**
  - **Trigger**: `--column_type_overrides "direct:s.t.c=Decimal(18,2)"` (PostgreSQL dumper).
  - **Behaviour**: `s.split(',')` (`column_type_overrides.py:254`) gives target type `Decimal(18`. CREATE then fails, or alias expressions are truncated (reproduced).
  - **Detection**: WARNING `unknown entry prefix`, then a DDL error.
  - **Blast radius**: the dumper run.
  - **Recovery**: use the YAML file form.
  - **RTO**: unmeasured (no server). Immediate.
  - **Test**: GAP.
  - **DEFECT**: D-13.04-24.

- **FM-13.04-23 Override applies in reconciliation but not at CREATE**
  - **Trigger**: an override entry with a specific database and a wildcard schema (or wildcard table), e.g. `mydb.*.events`.
  - **Behaviour**: `get_direct_override` ignores it, so CREATE uses the default type. `get_direct_overrides` matches it, so the next run raises `ColumnTypeOverrideMismatchError` (`column_type_overrides.py:138-155` vs `:191-196`, reproduced).
  - **Detection**: the mismatch error on the second run.
  - **Blast radius**: the dumper is blocked for the table.
  - **Recovery**: spell the entry as one of the four supported shapes.
  - **RTO**: unmeasured (no server). Config edit.
  - **Test**: GAP.
  - **DEFECT**: D-13.04-25.

- **FM-13.04-24 Reconciler false mismatch or missed mismatch**
  - **Trigger**: a configured type spelled differently from ClickHouse's normalised form, or different column-name case.
  - **Behaviour**: exact-string compares (`override_reconciler.py:153,161,178,258,265`). Reproduced: `Decimal(18,2)` vs `Nullable(Decimal(18, 2))` raises, `ts` vs `Ts` passes silently, and the alias is re-ALTERed on every run.
  - **Detection**: the mismatch error, or ALTER log lines on every run.
  - **Blast radius**: the dumper is blocked for the table, or the mismatch goes unnoticed.
  - **Recovery**: copy ClickHouse's exact spelling into the config.
  - **RTO**: unmeasured (no server). Config edit.
  - **Test**: GAP.
  - **DEFECT**: D-13.04-26.

- **FM-13.04-25 MySQL snapshot ignores configured column type overrides**
  - **Trigger**: `column_type_override.*` set for MySQL tables in the connector config, with tables created by the loader.
  - **Behaviour**: the loader has no override input (§3.20). The streaming DDL path would apply the overrides (`MySqlDDLParserListenerImpl.java` around line 1557).
  - **Detection**: column types and alias columns differ from the configuration.
  - **Blast radius**: overridden columns.
  - **Recovery**: ALTER the columns, or add the alias columns by hand.
  - **RTO**: unmeasured (no server). ALTER duration.
  - **Test**: GAP.
  - **DEFECT**: D-13.04-27.

- **FM-13.04-27 Undeterminable dump zone loaded as UTC**
  - **Trigger**: a dump whose zone cannot be read (MySQL Shell `@.json` missing or without `tzUtc`; a mydumper dump
    without `SET TIME_ZONE`; `SYSTEM` or empty), or a `--source_timezone` that disagrees with the zone the dump records.
  - **Behaviour**: before the fix the loader logged a WARNING and loaded every `TIMESTAMP` as `UTC`, which shifts each
    value by the source offset when the source server stored local time. After the fix the load is refused before any
    DDL: an error naming `--source_timezone` when no zone is known, or naming both values on a mismatch. The flag
    supplies the zone only when the dump records none. Invalid zones, `tzUtc: false` and unrepresentable offsets are
    refused as before (§3.9, Resolution).
  - **Detection**: exit code 1 and the error text; no table is created.
  - **Blast radius**: none on refusal. Before the fix, every `TIMESTAMP` column of the loaded tables. `ch-mysql-resync`
    passes no zone flag, so a table whose dump records no zone is reported LOAD_FAILED (Spec 13.08).
  - **Recovery**: re-run the loader with `--source_timezone` set to the connector's `database.connectionTimeZone`;
    on a mismatch, correct the flag or re-dump with `tzUtc` true.
  - **RTO**: one re-run.
  - **Test**: `db_load/tests/test_loader_dump_zone_refusal.py` and the
    updated `TestDumpTimezoneMapping`, `TestMysqlShellDumpTimezone`.
  - **FIXED**: D-13.04-36 (this change).

- **FM-13.04-41 `TIMESTAMP` text parsed in the ambient zone of the load**
  - **Trigger**: a MySQL Shell dump (`tzUtc: true`, so the `TIMESTAMP` text is UTC) loaded while the ambient zone of
    the load is not UTC — a `clickhouse-client` whose client zone is the host's, a loader invoked outside the
    generated shell command, any future change to how `TZ` reaches the client.
  - **Behaviour**: the `input()` structure declared a `TIMESTAMP` field as a zone-less `DateTime64(p)`, and such a
    declaration parses the text in the ambient zone of the process that reads it. Under a DST zone every value in
    that zone's summer months moves by the offset difference: a dump of one table loaded with `Europe/London`
    ambient stored its whole summer half one hour early and its winter half correctly, with row counts and row-level
    hashes both matching.
  - **Detection**: a value-level comparison against the MySQL source (row counts and `FINAL` hashes both pass); the
    per-row instant differs by a whole number of hours, in a pattern that follows the ambient zone's DST calendar.
  - **Blast radius**: every non-NULL `TIMESTAMP` column of every table loaded by that run. `DATETIME` columns are
    unaffected (they travel as `String`).
  - **Recovery**: reload the affected tables with this fix, from a dump whose zone is known, and compare against the
    source at value level (a per-row column comparison, not row counts).
  - **RTO**: one reload per table.
  - **Test**: `db_load/tests/test_loader_timestamp_input_zone.py` — the emitted structure names the resolved zone,
    and `clickhouse local` stores the same instant under `TZ=UTC`, `America/Chicago` and `Europe/London`, while a
    zone-less declaration does not.
  - **FIXED**: D-13.04-37 (this change). A related failure mode, where the *target* column's zone leaked into the
    declaration instead of the ambient zone, is D-13.04-43.

Summary: 28 failure modes, 16 DEFECT, 17 GAP (FM-13.04-9 fixed by D-13.04-33; FM-13.04-27 fixed by D-13.04-36; FM-13.04-41 fixed by D-13.04-37).

---

## 7. Defect Register

| ID | Severity | Copy (legacy/packaged/both) | Location | Evidence | Summary |
|---|---|---|---|---|---|
| D-13.04-1 | S1 | both | `db_load/mysql_parser/CreateTableMySQLParserListener.py:145,182-183`; `db_load/clickhouse_loader.py:140-144,195-200` (same lines in `ch_sink_tools/`) | reproduced (`r1_translate.py no_pk`: `order by tuple()` / `ORDER BY (tuple())`); collapse semantics measured in Spec 08.05 §3.2 | FIXED: keyed like the streaming DDL path (`MySqlDDLParserListenerImpl.java` 652-724, 870): NOT NULL UNIQUE key, else every stored column with `allow_nullable_key=1` when needed; the regexp fallback refuses. Test `test_loader_s1_fixes.py::TestKeylessSortingKey`. Was: keyless tables created as `ReplacingMergeTree ORDER BY tuple()`, collapsed to one row by merges and `FINAL`. |
| D-13.04-2 | S1 | packaged | `ch_sink_tools/db_load/clickhouse_loader.py:268-285` | reproduced (`r4_pure.py`, `r5_dst.py`: `None` gives `Japan`/`Europe/Lisbon`; a January `+00:00` gives `Europe/Dublin`/`WET`/`Antarctica/Troll` in 4/10 seeds) | FIXED (both copies converged): deterministic mapping (`UTC`, `Etc/GMT±N`, named zone; an undeterminable zone is refused unless `--source_timezone` names it, D-13.04-36; refusal of unrepresentable offsets) and the MySQL Shell zone read from `@.json` `tzUtc`. Tests `test_loader_s1_fixes.py::TestDumpTimezoneMapping`, `::TestMysqlShellDumpTimezone`. Was: non-deterministic mapping falling back to the last iterated zone, possibly a DST zone. |
| D-13.04-3 | S1 | both | `db_load/clickhouse_loader.py:398-402` (P399-403); `CreateTableMySQLParserListener.py:51-52,127-130` | reproduced (`r4_pure.py` B: transformed list equals plain list) | FIXED: classified by the MySQL type, decoded per `<db>@<table>.json` `decodeColumns`, rendered per the new `--binary_handling_mode` (default `base64`) and `--persist_raw_bytes` flags, mirroring the connector settings. Test `test_loader_s1_fixes.py::TestBinaryRepresentation`. Was: the transform tested the translated type `String`, never fired, and base64 text was stored. |
| D-13.04-4 | S1 | both | `db_load/clickhouse_loader.py:47-60,440,549`; `ch_sink_tools/db_load/clickhouse_loader.py:47-60,440,517` | reproduced (`r7_pipefail.py`, `r8_zstd.py`: rc 0 with 91 500/200 000, 49 865/100 000 and 0 rows) | FIXED: commands run under `bash -o pipefail`; a failing decompressor or `sed` fails the load with exit 1. Test `test_loader_s1_fixes.py::TestPipelineFailure`. Was: the pipeline status hid decompressor failures, so truncated or missing chunks loaded partially or not at all with exit 0. (`--throw_if_no_data_to_insert=0` stays for valid empty chunks.) |
| D-13.04-5 | S1 | both | `db_load/clickhouse_loader.py:428-430`; `ch_sink_tools/db_load/clickhouse_loader.py:428-430` | reproduced (`r2_flow.py mydumper_noassert dump-mydumper`: 0 commands, exit 0) | FIXED: the data glob strips only the `-schema.sql.gz` suffix and glob-escapes the prefix. Test `test_loader_s1_fixes.py::TestMydumperDataFileDiscovery`. Was: `path.split("-")[0]`, so a `-` in the dump path or table name loaded zero rows silently. |
| D-13.04-6 | S1 | both | `db_load/clickhouse_loader.py:388,528,612` (P389,496,580); `CreateTableMySQLParserListener.py:159-167` | reproduced (`r4_pure.py` D: `_sign` dropped from the load list; `_version` duplicated in DDL) | FIXED: every ANTLR source column is loaded (`source_column`); a collision with an appended bookkeeping column (`_version`; `_sign` without `--rmt_delete_support`; `_is_deleted` next to a source `is_deleted`) raises `UnsafeTableDefinitionError`. Test `test_loader_s1_fixes.py::TestSourceColumnsNamedLikeBookkeeping`. Was: such columns silently excluded (NULL), `_version` duplicated. |
| D-13.04-7 | S1 | both | `CreateTableMySQLParserListener.py:64-89` | reproduced (`r1_translate.py lower_null`: `` `a` varchar(10) null `` gives `nullable False`) | FIXED: case-insensitive `NULL` test. Test `test_loader_s1_fixes.py::TestColumnModifiers::test_lower_case_null_is_nullable`. Was: a lower-case `null` was recorded as NOT NULL, so the load structure declared `String` and NULLs became `''`. |
| D-13.04-8 | S2 | both | `db_load/clickhouse_loader.py:518-521`; `ch_sink_tools/db_load/clickhouse_loader.py:486-489` | reproduced (`r2_flow.py mysqlsh`: `truncate table mydb.t1`, target `mydb_ch`) | `--truncate_tables` truncates `<mysql_source_database>.<table>`, potentially the live replica, never the target. |
| D-13.04-9 | S2 | both | `CreateTableMySQLParserListener.py:93-105` | reproduced (DDL `MATERIALIZED (`a` * 2)`); stream rejection per Spec 06.06 §3.1 (code-read) | FIXED with D-13.04-33: generated columns are `DEFAULT <translated expression>`, as in the streaming DDL path. Test `test_loader_generated_columns.py::TestBitFlagColumns::test_repro_columns_become_default_expressions`. Was: `MATERIALIZED <MySQL expr>`, into which the connector's inserts fail (Code 44). |
| D-13.04-10 | S2 | both | `CreateTableMySQLParserListener.py:33-54`; `db_load/clickhouse_loader.py:159-167` | reproduced (DDL in §3.15); streaming types from Specs 07.03/07.04/08.05 and `DataTypeConverter.java` (code-read) | Type/rendering divergence from the streaming path: ENUM to Enum8, zone-less DateTime64, TIME(0) text, legacy `_sign` engine by default. Enum inserts of new labels fail, and other values compare unequal. BIT(1) part FIXED (found end to end: the production job reported every snapshot table with a BIT(1) column DIFFERENT): the ANTLR translator declares `Bool` and the MySQL Shell path loads true/false. Test: `test_loader_bit1_bool.py::test_bit1_columns_are_declared_bool`; e2e `tests_e2e/mysql/test_mysql_03_snapshot.py::test_production_job_matches_the_loaded_snapshot`. Was: BIT(1) to `String` holding `01`/`00`. |
| D-13.04-11 | S2 | packaged | `ch_sink_tools/db_load/clickhouse_loader.py:421,424,445,466,469` | reproduced (`r2_flow.py packaged mysqlsh`: password in log output True; `--password 'pa'ss word'`) | The password is logged in clear text, and single-quote wrapping without escaping breaks or injects into the shell command (FM-11.05-1). |
| D-13.04-12 | S2 | both | `db_load/clickhouse_loader.py:482-483`; `ch_sink_tools/db_load/clickhouse_loader.py:451-452` | reproduced (`r2_flow.py legacy mysqlsh_fail`: exception contains `--password 'pa'"'"'ss`) | A failed load raises `AssertionError` with the unredacted command, so the password reaches the traceback (FM-11.05-2). |
| D-13.04-13 | S2 | both (legacy: both paths; packaged: mydumper path) | `db_load/clickhouse_loader.py:418-421,494-498`; `ch_sink_tools/db_load/clickhouse_loader.py:418-421` | reproduced (`r2_flow.py legacy cfg`: `-uloader --password cfgsecret`) | A password read from the config file is put on the `clickhouse-client` argv (visible via `ps`/`/proc`), defeating the config-file option. |
| D-13.04-14 | S3 | both | `db_load/clickhouse_loader.py:637-640`; `ch_sink_tools/db_load/clickhouse_loader.py:605-608` | reproduced (`r2_flow.py mydumper`: `AssertionError: zstd should be in the PATH...`) | `assert args.mysqlshell and ...` makes the mydumper mode unusable. All prerequisite checks are `assert`s, so they vanish under `-O`. |
| D-13.04-15 | S3 | both | `CreateTableMySQLParserListener.py:33-54` | reproduced (output keeps `zerofill`, `set('x','y')`, `COLLATE utf8mb4_bin`, `float(7,3)`); ClickHouse rejection not verified offline | Unsupported MySQL type text is passed verbatim, so CREATE TABLE is expected to fail. The streaming path normalises these. |
| D-13.04-16 | S3 | both | `CreateTableMySQLParserListener.py:136-139`; `db_load/clickhouse_loader.py:89-95` | reproduced (`order by (`name`(10))`; regexp `ORDER BY (10)`) | A prefix-length PK yields an invalid sorting key (ANTLR) or a constant key that collapses all rows (regexp, latent). |
| D-13.04-17 | S3 | both | `db_load/clickhouse_loader.py:118-130`; `CreateTableMySQLParserListener.py:148-154,175-177` | reproduced (`PARTITION BY d`, `PARTITION BY id,d`, nothing for `RANGE(year(d))`) | Partitioning: only RANGE COLUMNS is recognised. Multi-column keys emit invalid syntax, and raw columns create one partition per value (too many partitions). The listener hook is bound to the window-function rule and is dead. |
| D-13.04-18 | S3 | both | `db_load/clickhouse_loader.py:133-246,260-265,380-405` | reproduced (`r4_pure.py` C: `KeyError: 'generated'`; `r1_translate.py`: TIMESTAMP→String, duplicate `is_deleted`, missing comma) | The regexp fallback produces wrong DDL and metadata that crashes the data phase. The fallback is logged only at INFO (FM-11.05-5). |
| D-13.04-19 | S3 | both | `db_load/clickhouse_loader.py:349-354,408-441,486-554` (P350-355,409-441,455-522) | reproduced (`r2_flow.py nofiles`: `TypeError`); absence of any count check (code-read) | No post-load verification and no use of dump metadata: missing or non-zstd chunks load zero rows with exit 0. No schema files gives a `TypeError` instead of a clear error. |
| D-13.04-20 | S3 | both | `db_load/clickhouse_loader.py:296-303,339-344`; `CreateTableMySQLParserListener.py:158` | reproduced (`r2_flow.py`: `CREATE DATABASE ... `mydb`` with target `mydb_ch`; ANTLR DDL lacks `IF NOT EXISTS`) | The schema phase is not idempotent. mydumper creates the source-named database. A mysqlshell database-create error is swallowed. |
| D-13.04-21 | S3 | both | `db_load/clickhouse_loader.py:589-590`; `ch_sink_tools/db_load/clickhouse_loader.py:557-558` | reproduced (`--clickhouse_secure False` gives `'False'`, then `--secure`) | `--clickhouse_secure` is an untyped string. Any value, including `False`, enables TLS. |
| D-13.04-22 | S3 | packaged | `ch_sink_tools/db/mysql.py:10-17` | reproduced (`r4_pure.py` E/F: `enum('bit','byte')` gives `String`; `geometrycollection` verbatim) | The packaged `is_binary_datatype` uses substring and case-sensitive matching, so the packaged DDL differs from the legacy DDL. |
| D-13.04-23 | S3 | both | `CreateTableMySQLParserListener.py:98` | reproduced (`r4_pure.py` H: `` if((`'pos','neg') ``) | FIXED with D-13.04-33: the expression is translated on the parse tree, with no text substitution. Test `test_loader_generated_columns.py::TestPrecedenceAndOperators::test_underscore_identifiers_are_kept`. Was: the charset-introducer strip `\b_.*?'` deleted text in generated expressions that reference `_`-prefixed identifiers. |
| D-13.04-24 | S3 | packaged | `ch_sink_tools/config/column_type_overrides.py:254` | reproduced (`r3_overrides.py` 1: `Decimal(18`) | The CLI override string is split on every comma, so parameterised types and expressions are cut. |
| D-13.04-25 | S3 | packaged | `ch_sink_tools/config/column_type_overrides.py:138-155,186-197` | reproduced (`r3_overrides.py` 2: singular `None`, plural match) | `get_direct_override` ignores db-specific/schema-wildcard (and similar) entries that `get_direct_overrides` matches, so CREATE and reconciliation disagree. |
| D-13.04-26 | S3 | packaged | `ch_sink_tools/config/override_reconciler.py:153-183,258-279` | reproduced with mocked `system.columns` (`r3_overrides.py` 5-7) | The reconciler compares type/expression strings exactly and column names case-sensitively: false mismatches, missed mismatches, and a needless ALTER on every run. |
| D-13.04-27 | S3 | both | `db_load/clickhouse_loader.py` (no override input; whole file); contrast `MySqlDDLParserListenerImpl.java` around line 1557 | code-read | The MySQL snapshot loader ignores `column_type_override.*`. Snapshot tables lack override types and alias columns that the streaming path would create. |
| D-13.04-28 | S4 | both | `CreateTableMySQLParserListener.py:37` | reproduced (`'varchar(5) charset latin1'` unchanged) | FIXED: `flags=re.IGNORECASE`. Test `test_loader_s1_fixes.py::TestColumnModifiers::test_lower_case_charset_is_stripped`. Was: `re.sub("CHARSET.*", '', t, re.IGNORECASE)` passed the flag as `count`, so the strip was case-sensitive. |
| D-13.04-29 | S4 | both | `CreateTableMySQLParserListener.py:148-154,189-282`; `db_load/clickhouse_loader.py:28-44`; `mysql_parser.py:26` | code-read (grammar rule `partitionClause` is the window clause; `translateFieldDefinition` undefined); stderr noise reproduced | Dead code: `exitPartitionClause`, `exitAlterList` (calls an undefined method), `run_command`. antlr4's default console error listener stays installed. |
| D-13.04-30 | S4 | both | `db_load/clickhouse_loader.py:255-256,410-411,597-600,605-606` (P similar) | code-read | Flags declared but ignored or mis-declared: `--use_regexp_parser`, `--debug`, the `load_data` `dry_run` parameter. `load_data` falls through after the mysqlshell load. `--threads` was declared `required=True` with a default of `8`, so the default could never take effect; FIXED: `required=True` removed, the declared default now applies. |
| D-13.04-31 | S4 | both | `db_load/clickhouse_loader.py:1`; `ch_sink_tools/db_load/postgres_type_mapper.py:8`; `ch_sink_tools/config/column_type_overrides.py:17-18`; `Dockerfile_db_load` | code-read | Doc drift. The usage header names a nonexistent script and flags. The PostgreSQL mapper claims a `--source postgres` loader flag. The override docstring uses dashed flag names (the dumper uses underscores). The `db_load` image contains no loader. Unit tests cover the legacy copy only. |
| D-13.04-32 | S3 | both | `db_load/clickhouse_loader.py` (`load_data_mysqlshell`: table name from the data file name, unquoted `INSERT INTO {ch_schema}.{table_name}`); packaged equivalent | reproduced end to end (`temp_fx$rates` dumped as `pyops@temp_fx%24rates@@0.tsv.zst`; `INSERT INTO pyops_snapshot.temp_fx%24rates(...)` → Code 62 syntax error at `%`, loader exit 1) | A table name MySQL Shell percent-encodes in file names (`$` and similar) is used encoded and unquoted in the data phase, so the load of the whole dump fails. Pinned by the strict xfail `tests_e2e/mysql/test_mysql_05_justification.py::test_loader_loads_a_table_with_a_dollar_in_its_name`. |
| D-13.04-33 | S1 | both | `db_load/mysql_parser/CreateTableMySQLParserListener.py` (`translateColumnDefinition`, generated branch); `db_load/clickhouse_loader.py` (`convert_to_clickhouse_table_regexp`, generated-column deletion); same files in `ch_sink_tools/` | reproduced end to end (`mysql_dumper` then `clickhouse_loader --mysqlshell --binary_handling_mode base64` on a schema with `int GENERATED ALWAYS AS (((attrs & (1 << 0)) > 0)) VIRTUAL` columns: `Code: 62` syntax error at `&`, loader exit 1, on 2.11.0 and on the 2.11.1 base); offline `Code: 62` from `clickhouse local` on the translated DDL | FIXED: a generated column becomes `<type> NULL DEFAULT <expression>`. The expression is passed through as written (every expression ClickHouse accepted before loads unchanged), except for the constructs ClickHouse rejects, translated on the parse tree: charset introducers dropped; the bit operators as `bitAnd`/`bitOr`/`bitXor`/`bitShiftLeft`/`bitShiftRight`/`bitNot` on unsigned 64-bit operands (a shift by 64 or more giving 0, MySQL precedence for chains that hold a bit operator, NULL propagated); `CONVERT(expr USING cs)` as `toString(expr)` (`toDecimalString` for a decimal column); `IFNULL`/`COALESCE` of a string and a number, date or decimal column with that column as text (a second schema: `Code: 62` at `using`, then `Code: 386` no common type). Numbers written as text (CONCAT/CONCAT_WS arguments, string-typed columns) keep MySQL's text: decimals with their scale, `/` with MySQL's result scale, CONCAT_WS skipping NULL values; a FLOAT/DOUBLE or BIT(1) column or an unmodelled quotient written as text keeps loading with a WARNING. A decimal result stored in a DECIMAL generated column is computed exactly and rounded half away from zero to the column's scale, as MySQL stores it (ClickHouse alone truncates a Float64 quotient: 2/3 → 0.6666 instead of 0.6667). Where ClickHouse would compute a different value it refuses with `UnsafeTableDefinitionError` naming the table and the column (a bit operator on a non-integer operand; CONVERT or a mixed IFNULL over a floating-point, binary or BIT(1) column); none of these ever loaded. The regexp fallback refuses generated columns instead of deleting them (§3.16, §3.17). A sweep of every generated column in that schema's DDL creates 5 of 5 tables in `clickhouse local` (2.11.0: 3 of 5) (§5.1). Tests: `test_loader_generated_columns.py::TestBitFlagColumns`, `::TestPrecedenceAndOperators`, `::TestPassThrough`, `::TestNonIntegerBitOperands`, `::TestConvertUsingAndMixedIfnull`, `::TestRegexpFallback` (both copies, values via `clickhouse local`); e2e `tests_e2e/mysql/test_mysql_03_snapshot.py::test_loader_computes_generated_bit_flag_columns`, `::test_production_job_matches_the_loaded_generated_columns`. Was: the MySQL expression was copied verbatim as `MATERIALIZED <expr>`, so a bit operator (no `&`/`<<` in ClickHouse) failed the CREATE and with it the whole load, and the regexp fallback silently dropped generated columns. The streaming connector copies generated expressions verbatim as well (outside the Python tools). |
| D-13.04-34 | S1 | both | `db_load/clickhouse_loader.py` (`mysqlshell_column_expression`, `datetime_clamp_expression`); same in `ch_sink_tools/db_load/clickhouse_loader.py` | reproduced end to end (a snapshot verified by the checksum driver: two tables differed only in a DATETIME(6) column holding `9999-12-31 23:59:59` style open-ended values, loaded as `2299-12-31 00:00:00.000000` and, with a zone shift, `2299-12-31 05:59:00.000000`, while the connector's replicas of the same tables matched); offline `clickhouse local` 24.8 keeps `2299-12-31 23:59:59.999999` and moves below-range values parsed in America/Chicago to `1900-01-01 06:00:00` UTC | FIXED: a DATETIME field of the dump is saturated as the connector saturates it: at or above `2299-12-31 23:59:59` the instant `2299-12-31 23:59:59` UTC, below `1900-01-01 00:00:00.000001` the instant `1900-01-01 00:00:00` UTC (the connector's `DataTypeRange.DATETIME64_MIN/MAX`, the checksum tools' `DATETIME_MIN/DATETIME_MAX`), cast to the target table's own column type (read from `system.columns`) so neither `--clickhouse_datetime_timezone` nor the server zone moves the instant; in-range values are cast as before (§3.7.1). (The first version cast to the loader's own translation; for a `--data_only` load into a table created elsewhere, such as the resync scratch table, that moved in-range values by the server zone, caught end to end by `tests_e2e/mysql/test_mysql_04_resync.py::test_unlogged_change_is_reported_then_repaired_by_resync`.) Test: `test_loader_datetime_clamp.py` (both copies; the loader's own INSERT executed in `clickhouse local` under UTC and America/Chicago, with and without a column zone). Was: the text went to ClickHouse, which saturated to another value, so a loaded table could never verify equal to MySQL for such rows and differed from what streaming writes. |
| D-13.04-35 | S1 | both | `db_load/clickhouse_loader.py` (`mysqlshell_column_expression`, `time_text_expression`); same in `ch_sink_tools/db_load/clickhouse_loader.py` | observed on a real replica: one TIME column held 2.69 M rows `01:15:00` from the initial load and 97 K rows `01:15:00.000000` streamed afterwards, and the snapshot verified by the job driver reported every row of such a table DIFFERENT; offline the loader stored the MySQL Shell text unchanged | FIXED: a TIME field of the dump is written into its String column as the connector's `MicroTimeConverter.convert` formats it (`[-]HH:MM:SS.ffffff`, six fraction digits, sign kept, hours unbounded): the fraction is padded to six digits, NULL stays NULL, a non-String target is left alone (§3.7.1). The checksum tools and the connector are unchanged. Tests: `test_loader_time_text.py` (both copies, the loader's INSERT in `clickhouse local`); e2e `tests_e2e/mysql/test_mysql_03_snapshot.py::test_loaded_values_equal_the_streamed_values[ledger]`, `::test_production_job_matches_the_loaded_snapshot`. Was: the dump text (`01:15:00`, `12:00:00.500`) was stored as is. |
| D-13.04-36 | S3 | both | `ch_sink_tools/db/checksum_common.py` (`get_unix_timezone_from_mysql_timezone`); `db_load/clickhouse_loader.py` (`load_schema`, `load_schema_mysqlshell`, `main`); same in `ch_sink_tools/db_load/clickhouse_loader.py` | code-read: the undeterminable branch logged a WARNING and returned `UTC`, so a dump with no recorded zone loaded `TIMESTAMP` as UTC whatever the source server stored | FIXED: no implicit zone. A recorded zone is used and must match `--source_timezone` when one is given; an undeterminable zone is refused before any DDL unless `--source_timezone` names it (FM-13.04-27, §3.9). Tests: `test_loader_dump_zone_refusal.py`, `test_loader_s1_fixes.py::TestDumpTimezoneMapping`, `::TestMysqlShellDumpTimezone`. Was: `UTC` fallback. |
| D-13.04-37 | S1 | both | `db_load/clickhouse_loader.py` (`load_data_mysqlshell` structure build, `timestamp_input_datatype`); same in `ch_sink_tools/db_load/clickhouse_loader.py` | reproduced with `clickhouse local` on the UTC text `2018-04-05 20:44:35.772929` (April) and `2018-12-01 00:18:03.545683` (December): the zone-less declaration `\`ts\`  Nullable( DateTime64(6))` stores `1522961075772929`/`1543623483545683` under `TZ=UTC`, `1522957475772929`/`1543623483545683` under `TZ=Europe/London` (April one hour early, December exact) and `1522979075772929`/`1543645083545683` under `TZ=America/Chicago` (five and six hours late); the pinned `DateTime64(6, 'UTC')` stores `1522961075772929`/`1543623483545683` under all three | FIXED: a `TIMESTAMP` field is declared with the zone the loader resolved from the dump or `--source_timezone` (`DateTime64(p, '<zone>')`), so the parsed instant no longer follows the ambient zone of the load. (The first version kept a declaration that already named a zone — `--clickhouse_datetime_timezone` — which let the TARGET column's zone decide the parse; fixed by D-13.04-43.) Test `test_loader_timestamp_input_zone.py` (structure + `clickhouse local` values under three ambient zones; mutation-checked — reverting the fix fails 28 of its 45 tests). Was: zone-less `DateTime64(p)`, so every `TIMESTAMP` of a load followed the load's ambient zone (FM-13.04-41). |
| D-13.04-38 | S1 | both | `ch_sink_tools/db_load/clickhouse_loader.py` (`load_data_mysqlshell`, `truncate_table_statement`); same through `db_load/clickhouse_loader.py` | reproduced offline (`truncate table <mysql source schema>.<table>` with a differently named target database) | FIXED: `--truncate_tables` runs ``TRUNCATE TABLE `<clickhouse_database>`.`<table>` `` and never names the MySQL source schema. Tests: `sink-connector/python/db_load/tests/test_loader_d2_fixes.py::TestTruncateTargetsClickHouseDatabase`. |
| D-13.04-39 | S2 | both | `ch_sink_tools/db_load/clickhouse_loader.py` (`check_dependencies`) | reproduced offline (`assert args.mysqlshell and check_program_exists('zstd')` is false for every mydumper run) | FIXED: `zstd` is required only with `--mysqlshell`. Tests: `sink-connector/python/db_load/tests/test_loader_d2_fixes.py::TestCheckDependencies`. |
| D-13.04-40 | S1 | both | `ch_sink_tools/db_load/clickhouse_loader.py` (`mydumper_csv_unescape_filter`, `load_data`) | reproduced offline (a field ending in an escaped backslash, then the closing quote, was rewritten by the old `sed` into a doubled quote) | FIXED: the mydumper escapes are read as backslash pairs from left to right, so an escaped backslash followed by a quote keeps its closing quote; an escaped quote becomes a doubled quote and an escaped apostrophe becomes an apostrophe only when its backslash is not itself escaped. Tests: `sink-connector/python/db_load/tests/test_loader_d2_fixes.py::TestMydumperCsvUnescape`. |
| D-13.04-41 | S3 | both | `ch_sink_tools/db_load/clickhouse_loader.py` (`load_schema_mysqlshell`) | reproduced offline (empty dump directory: `TypeError: cannot unpack non-iterable NoneType object`) | FIXED: raises `FileNotFoundError` naming the searched wildcard. Tests: `sink-connector/python/db_load/tests/test_loader_d2_fixes.py::TestNoSchemaFiles`. |
| D-13.04-42 | S3 | both | `ch_sink_tools/db_load/clickhouse_loader.py` (`wait_for_loads`, `load_data_mysqlshell`) | reproduced offline (all queued chunks still ran after the first failure) | FIXED: the first failure cancels every queued load and is raised at once; running loads finish. Tests: `sink-connector/python/db_load/tests/test_loader_d2_fixes.py::TestWaitForLoads`. |
| D-13.04-43 | S1 | both | `ch_sink_tools/db_load/clickhouse_loader.py` (`timestamp_input_datatype`) | reproduced end to end: a `tzUtc: true` MySQL Shell dump loaded with `--clickhouse_datetime_timezone America/Chicago` loaded 0 of 8 `TIMESTAMP` values equal to their `DATETIME` twin, while the same load without the flag matched 8 of 8; offline `clickhouse local` 24.8.14 stores the UTC text `2026-03-08 07:59:59` as `1772974799` under a `DateTime64(0,'America/Chicago')` declaration instead of `1772956799` (18 000 s = 5 h late) | FIXED: `--clickhouse_datetime_timezone` is a *target* column decision only. The `input()` declaration is parsed in the zone the loader resolved from the dump or `--source_timezone`, so a zone the schema translator stamped onto the declaration (`DateTime64(p, '<flag zone>')`, `DateTime('<flag zone>')`, `Nullable(...)` around either) is replaced by that zone; the precision `p` and the `Nullable` wrapper are preserved. `DATETIME` columns never passed through this function — their text travels as `String` and is cast into the target column — which is why the `DATETIME` side of the same load was correct. Tests: `test_loader_timestamp_input_zone.py` (declaration table over every shape, the `tzUtc` dump structure, and `clickhouse local` values under three ambient zones), `specs/hypothesis/test_timestamp_input_zone.py`. Was: `timestamp_input_datatype` returned any declaration that already named a zone unchanged, so the target column's zone was used to parse the dump's text and every `TIMESTAMP` instant moved by the CST/CDT offset. |
