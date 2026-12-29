"""Regression tests for CWE-78 shell quoting and CWE-532 password redaction.

Covers issues #1291 and #1293 in the Python snapshot dump/load tools:

* postgres_dumper command builders, psql-copy helpers and command logging
* mysql_dumper mysqlsh command quoting
* clickhouse_loader load_data / load_data_mysqlshell command quoting

All checks are offline.  No PostgreSQL, MySQL, ClickHouse, shell payload or
command generated from hostile input is ever executed: generated commands are
only tokenised with shlex, scanned for unquoted shell expansion, and checked
with ``/bin/bash -n`` (syntax parse only).  ``pg8000`` and the ANTLR parser
runtime are stubbed only when absent, following
``db_load/tests/test_loader_failure_modes.py``.

Run from sink-connector/python:
    python3 -m pytest db_dump/tests/test_shell_quoting_and_redaction.py
    python3 -m unittest db_dump.tests.test_shell_quoting_and_redaction
"""
import importlib
import io
import os
import shlex
import subprocess
import sys
import tempfile
import types
import unittest
from argparse import Namespace
from pathlib import Path
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))  # sink-connector/python
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)


def _import_postgres_dumper():
    """Import the packaged postgres dumper, stubbing pg8000 only if missing."""
    module_name = "ch_sink_tools.db_dump.postgres_dumper"
    if module_name in sys.modules:
        return sys.modules[module_name]
    stub = None
    try:
        importlib.import_module("pg8000.dbapi")
    except ModuleNotFoundError:
        package = types.ModuleType("pg8000")
        dbapi = types.ModuleType("pg8000.dbapi")
        dbapi.connect = lambda *a, **k: None
        dbapi.ProgrammingError = type("ProgrammingError", (Exception,), {})
        package.dbapi = dbapi
        sys.modules["pg8000"] = package
        sys.modules["pg8000.dbapi"] = dbapi
        stub = (package, dbapi)
    try:
        return importlib.import_module(module_name)
    finally:
        if stub is not None:
            if sys.modules.get("pg8000") is stub[0]:
                del sys.modules["pg8000"]
            if sys.modules.get("pg8000.dbapi") is stub[1]:
                del sys.modules["pg8000.dbapi"]


def _import_loader():
    """Import the packaged ClickHouse loader, stubbing the ANTLR parser if missing."""
    module_name = "ch_sink_tools.db_load.clickhouse_loader"
    if module_name in sys.modules:
        return sys.modules[module_name]
    parser_name = "ch_sink_tools.db_load.mysql_parser.mysql_parser"
    stub = None
    try:
        importlib.import_module(parser_name)
    except ModuleNotFoundError:
        stub = types.ModuleType(parser_name)
        stub.convert_to_clickhouse_table_antlr = lambda *a, **k: ("", [])
        stub.UnsafeTableDefinitionError = type("UnsafeTableDefinitionError", (ValueError,), {})
        sys.modules[parser_name] = stub
    try:
        return importlib.import_module(module_name)
    finally:
        if stub is not None and sys.modules.get(parser_name) is stub:
            del sys.modules[parser_name]


pd = _import_postgres_dumper()
md = importlib.import_module("ch_sink_tools.db_dump.mysql_dumper")
loader = _import_loader()


HOSTILE_PW = "pa'ss $(touch x) \"q\" `id` `id`"
HOSTILE_HOST = "h'ost;$(touch x) `id` \"q\" space"
HOSTILE_PORT = "5432;$(touch x) 'q' \"z\""
HOSTILE_USER = "u'ser $(touch x) `id` \"q\""
HOSTILE_SCHEMA = "pu'blic $(touch x) \"q\""
HOSTILE_TABLE = "t'bl $(touch x) \"q\" `id` "
HOSTILE_DATABASE = "da'tabase $(touch x) `id` \"q\""
HOSTILE_CH_PW = "ch'ss $(id) \"q\" `id` `id`"
HOSTILE_CH_CONFIG = "/fake/c onfig'$(touch x)\"q`.xml"
HOSTILE_CH_HOST = "ch'host;$(id) `id` \"q\""
HOSTILE_CH_PORT = "9000;$(id) 'q'"
HOSTILE_CH_USER = "ch'user $(id) `id` \"q\""
HOSTILE_QFILE = "/fake/dir with space/ch'q\"`id`$(touch x).sql"
HOSTILE_CSV = "/fake/dump dir/table'$(touch x)\"q`.csv.gz"

HOSTILE_MY_HOST = "my'host;$(id) `id` \"q\" space"
HOSTILE_MY_USER = "my'user $(id) `id` \"q\""
HOSTILE_MY_PORT = "3306;$(id) 'q' \"z\""
HOSTILE_MY_DEFAULTS = "/fake/my defaults'$(id)\"q`.cnf"
HOSTILE_MY_SCRIPT = "/fake/dir with space/s'cript$(id)`id`.js"

HOSTILE_CH_DB = "src'db $(id) `id` \"q\""
HOSTILE_L_TABLE = "tbl' $(id) `id` \"q\""
HOSTILE_L_CH_SCHEMA = "ch'schema $(id) `id` \"q\""


class _FakeTempFile:
    def __init__(self, name):
        self.name = name
        self.content = []

    def write(self, data):
        self.content.append(data)

    def flush(self):
        pass

    def close(self):
        pass


def _col(name, pg_type="integer", ch_type="Int32"):
    return {"column_name": name, "pg_type": pg_type, "ch_type": ch_type,
            "udt_name": pg_type, "nullable": ch_type.startswith("Nullable"),
            "ordinal_position": 1}


def _value_after(tokens, flag):
    return tokens[tokens.index(flag) + 1]


def _assert_bash_syntax(test, cmd):
    syntax = subprocess.run(["/bin/bash", "-n", "-c", cmd], capture_output=True, text=True)
    test.assertEqual(syntax.returncode, 0, syntax.stderr)


def _assert_no_shell_expansion(test, command):
    """No unquoted $ or backtick may be expanded by the shell."""
    quote = None
    index = 0
    while index < len(command):
        char = command[index]
        if quote == "'":
            if char == "'":
                quote = None
        elif quote == '"':
            if char == "\\":
                index += 2
                continue
            if char == '"':
                quote = None
            elif char in "$`":
                test.fail("shell expansion inside double quotes: %r" % command)
        else:
            if char == "'":
                quote = "'"
            elif char == '"':
                quote = '"'
            elif char in "$`":
                test.fail("unquoted shell expansion: %r" % command)
        index += 1
    test.assertIsNone(quote)


class _SecretStateMixin:
    def setUp(self):
        super().setUp()
        self._modules = (pd, md, loader)
        self._saved_secrets = {}
        for module in self._modules:
            if hasattr(module, "_REGISTERED_SECRETS"):
                self._saved_secrets[module] = set(module._REGISTERED_SECRETS)
                module._REGISTERED_SECRETS.clear()
        self.addCleanup(self._restore_secrets)

    def _restore_secrets(self):
        for module, secrets in self._saved_secrets.items():
            module._REGISTERED_SECRETS.clear()
            module._REGISTERED_SECRETS.update(secrets)


class TestPostgresQuoting(_SecretStateMixin, unittest.TestCase):
    def test_build_psql_base_cmd_quotes_hostile_arguments(self):
        cmd = pd.build_psql_base_cmd(
            HOSTILE_HOST, HOSTILE_PORT, HOSTILE_USER, HOSTILE_PW, HOSTILE_DATABASE)
        _assert_bash_syntax(self, cmd)
        tokens = shlex.split(cmd)
        self.assertEqual(tokens[0], "PGPASSWORD=" + HOSTILE_PW)
        self.assertEqual(tokens[1], "PGTZ=UTC")
        self.assertEqual(_value_after(tokens, "-h"), HOSTILE_HOST)
        self.assertEqual(_value_after(tokens, "-p"), HOSTILE_PORT)
        self.assertEqual(_value_after(tokens, "-U"), HOSTILE_USER)
        self.assertEqual(_value_after(tokens, "-d"), HOSTILE_DATABASE)
        self.assertIn("PGPASSWORD=" + shlex.quote(HOSTILE_PW), cmd)

    def test_build_ch_insert_cmd_quotes_hostile_arguments_and_qfile(self):
        with mock.patch("tempfile.NamedTemporaryFile",
                        new=lambda **kw: _FakeTempFile(HOSTILE_QFILE)):
            cmd, path = pd.build_ch_insert_cmd(
                HOSTILE_CH_HOST, HOSTILE_CH_PORT, HOSTILE_CH_USER, HOSTILE_CH_PW,
                HOSTILE_DATABASE, HOSTILE_TABLE, ["id"], [_col("id")],
                ch_config_file=HOSTILE_CH_CONFIG, ch_secure=True)
        self.assertEqual(path, HOSTILE_QFILE)
        _assert_bash_syntax(self, cmd)
        tokens = shlex.split(cmd)
        self.assertEqual(tokens[0], "clickhouse-client")
        self.assertEqual(_value_after(tokens, "--config-file"), HOSTILE_CH_CONFIG)
        self.assertEqual(_value_after(tokens, "-h"), HOSTILE_CH_HOST)
        self.assertEqual(_value_after(tokens, "--port"), HOSTILE_CH_PORT)
        self.assertEqual(_value_after(tokens, "-u"), HOSTILE_CH_USER)
        self.assertEqual(_value_after(tokens, "--password"), HOSTILE_CH_PW)
        self.assertIn("--secure", tokens)
        self.assertEqual(_value_after(tokens, "--queries-file"), HOSTILE_QFILE)

    def test_build_ch_insert_cmd_keeps_empty_and_none_password_absent(self):
        for password in (None, ""):
            with mock.patch("tempfile.NamedTemporaryFile",
                            new=lambda **kw: _FakeTempFile(HOSTILE_QFILE)):
                cmd, path = pd.build_ch_insert_cmd(
                    "ch-host", 9000, "default", password, "app", "t1", ["id"],
                    [_col("id")])
            tokens = shlex.split(cmd)
            self.assertNotIn("--password", tokens)
            self.assertEqual(path, HOSTILE_QFILE)

    def test_build_psql_copy_cmd_quotes_qfile_name(self):
        with mock.patch("tempfile.NamedTemporaryFile",
                        new=lambda **kw: _FakeTempFile(HOSTILE_QFILE)):
            cmd, path = pd.build_psql_copy_cmd(
                HOSTILE_HOST, HOSTILE_PORT, HOSTILE_USER, HOSTILE_PW,
                HOSTILE_DATABASE, HOSTILE_SCHEMA, HOSTILE_TABLE, ["id"])
        self.assertEqual(path, HOSTILE_QFILE)
        _assert_bash_syntax(self, cmd)
        tokens = shlex.split(cmd)
        self.assertEqual(tokens[0], "PGPASSWORD=" + HOSTILE_PW)
        self.assertEqual(_value_after(tokens, "-h"), HOSTILE_HOST)
        self.assertEqual(_value_after(tokens, "-p"), HOSTILE_PORT)
        self.assertEqual(_value_after(tokens, "-U"), HOSTILE_USER)
        self.assertEqual(_value_after(tokens, "-d"), HOSTILE_DATABASE)
        self.assertEqual(_value_after(tokens, "-f"), HOSTILE_QFILE)

    def test_psqlcopy_dump_table_quotes_qfile_and_redirect_target(self):
        captured = {}

        class FakePopen:
            def __init__(self, cmd, **kw):
                captured["cmd"] = cmd
                self.stdout = []
                self.returncode = 0

            def wait(self):
                return 0

        with tempfile.TemporaryDirectory() as base:
            dump_dir = os.path.join(base, "dump dir'$(touch x)\"q `id` ")
            os.mkdir(dump_dir)
            with mock.patch("tempfile.NamedTemporaryFile",
                            new=lambda **kw: _FakeTempFile(HOSTILE_QFILE)), \
                    mock.patch.object(pd.subprocess, "Popen", new=FakePopen):
                csv_path, _ = pd.psqlcopy_dump_table(
                    HOSTILE_TABLE, ["id"], HOSTILE_HOST, HOSTILE_PORT, HOSTILE_USER,
                    HOSTILE_PW, HOSTILE_DATABASE, HOSTILE_SCHEMA, dump_dir)
        cmd = captured["cmd"]
        _assert_bash_syntax(self, cmd)
        tokens = shlex.split(cmd)
        self.assertEqual(tokens[0:3], ["set", "-o", "pipefail;"])
        self.assertEqual(tokens[3], "PGPASSWORD=" + HOSTILE_PW)
        self.assertEqual(_value_after(tokens, "-f"), HOSTILE_QFILE)
        self.assertEqual(tokens[tokens.index(">") + 1], csv_path)
        self.assertEqual(csv_path, os.path.join(dump_dir, HOSTILE_TABLE + ".csv.gz"))

    def test_psqlcopy_load_table_quotes_csv_file_and_ch_arguments(self):
        captured = {}

        def fake_run_command(cmd):
            captured["cmd"] = cmd
            return "0"

        with mock.patch("tempfile.NamedTemporaryFile",
                        new=lambda **kw: _FakeTempFile(HOSTILE_QFILE)), \
                mock.patch.object(pd, "run_command", new=fake_run_command):
            result = pd.psqlcopy_load_table(
                HOSTILE_TABLE, HOSTILE_CSV, HOSTILE_CH_HOST, HOSTILE_CH_PORT,
                HOSTILE_CH_USER, HOSTILE_CH_PW, HOSTILE_DATABASE, HOSTILE_TABLE,
                ["id"], [_col("id")], ch_config_file=HOSTILE_CH_CONFIG, ch_secure=True)
        self.assertTrue(result[3])
        cmd = captured["cmd"]
        _assert_bash_syntax(self, cmd)
        tokens = shlex.split(cmd)
        self.assertEqual(tokens[0:3], ["set", "-o", "pipefail;"])
        self.assertEqual(tokens[tokens.index("gunzip") + 2], HOSTILE_CSV)
        self.assertEqual(_value_after(tokens, "--config-file"), HOSTILE_CH_CONFIG)
        self.assertEqual(_value_after(tokens, "-h"), HOSTILE_CH_HOST)
        self.assertEqual(_value_after(tokens, "--port"), HOSTILE_CH_PORT)
        self.assertEqual(_value_after(tokens, "-u"), HOSTILE_CH_USER)
        self.assertEqual(_value_after(tokens, "--password"), HOSTILE_CH_PW)
        self.assertEqual(_value_after(tokens, "--queries-file"), HOSTILE_QFILE)


class _FakePopenDebug:
    def __init__(self, cmd, **kw):
        self.stdout = []
        self.returncode = 0

    def wait(self):
        return 0

    def communicate(self):
        return b"", None

    def poll(self):
        return 0


class TestPostgresRedaction(_SecretStateMixin, unittest.TestCase):
    def test_redact_password_masks_registered_secret_raw_and_shlex_quoted_forms(self):
        secret = "a'b secret $(touch x) \"q\""
        pd.register_secret(secret)
        quoted = shlex.quote(secret)
        for cmd in (
            "PGPASSWORD=" + secret + " PGTZ=UTC psql",
            "PGPASSWORD=" + quoted + " PGTZ=UTC psql",
            "psql --password " + quoted,
            "psql --password=" + quoted,
            "PGPASSWORD='a'\"'\"'b' secret$(touch x)",
        ):
            redacted = pd.redact_password(cmd)
            self.assertNotIn(secret, redacted)
            self.assertNotIn(quoted, redacted)
            self.assertIn("****", redacted)
        pd.register_secret("a'b")
        quoted_multi = shlex.quote("a'b")
        self.assertEqual(quoted_multi, "'a'\"'\"'b'")
        redacted = pd.redact_password("PGPASSWORD=" + quoted_multi + " PGTZ=UTC psql")
        self.assertNotIn(quoted_multi, redacted)
        self.assertNotIn("a'b", redacted)
        self.assertIn("****", redacted)

    def test_redact_password_masks_unregistered_password_options(self):
        for cmd, secret in (
            ("PGPASSWORD='never registered pw' PGTZ=UTC psql", "never registered pw"),
            ("PGPASSWORD=" + shlex.quote("x y'z") + " PGTZ=UTC psql", "x y'z"),
            ("psql --password 'neverRegistered123' -h h", "neverRegistered123"),
            ("psql --password=" + shlex.quote("unreg'pw x") + " -h h", "unreg'pw x"),
        ):
            redacted = pd.redact_password(cmd)
            self.assertNotIn(secret, redacted)
            self.assertNotIn(shlex.quote(secret), redacted)
            self.assertIn("****", redacted)

    def test_run_command_debug_log_redacts_password(self):
        pd.register_secret(HOSTILE_PW)
        pd.register_secret(HOSTILE_CH_PW)
        cmd = (f"PGPASSWORD={shlex.quote(HOSTILE_PW)} PGTZ=UTC psql | "
               f"clickhouse-client --password {shlex.quote(HOSTILE_CH_PW)} -h h")
        with mock.patch.object(pd.subprocess, "Popen", new=_FakePopenDebug):
            with self.assertLogs(level="DEBUG") as logs:
                rc = pd.run_command(cmd)
        self.assertEqual(rc, "0")
        output = "\n".join(logs.output)
        for secret in (HOSTILE_PW, HOSTILE_CH_PW, shlex.quote(HOSTILE_PW),
                       shlex.quote(HOSTILE_CH_PW)):
            self.assertNotIn(secret, output)
        self.assertIn("****", output)

    def test_run_quick_command_debug_log_redacts_password(self):
        pd.register_secret(HOSTILE_PW)
        pd.register_secret(HOSTILE_CH_PW)
        cmd = (f"PGPASSWORD={shlex.quote(HOSTILE_PW)} psql | "
               f"clickhouse-client --password {shlex.quote(HOSTILE_CH_PW)}")
        with mock.patch.object(pd.subprocess, "Popen", new=_FakePopenDebug):
            with self.assertLogs(level="DEBUG") as logs:
                rc, _ = pd.run_quick_command(cmd)
        self.assertEqual(rc, "0")
        output = "\n".join(logs.output)
        for secret in (HOSTILE_PW, HOSTILE_CH_PW, shlex.quote(HOSTILE_PW),
                       shlex.quote(HOSTILE_CH_PW)):
            self.assertNotIn(secret, output)
        self.assertIn("****", output)

    def test_load_table_debug_log_redacts_both_passwords(self):
        def fake_run_command(cmd):
            return "0"

        named = iter(["/fake/pg_copy_x.sql", "/fake/ch_insert_x.sql"])
        with mock.patch.object(pd, "get_postgres_connection", new=lambda *a, **k: mock.MagicMock()), \
                mock.patch.object(pd, "get_table_columns", new=lambda *a, **k: [_col("id")]), \
                mock.patch.object(pd, "get_table_pk", new=lambda *a: ["id"]), \
                mock.patch.object(pd, "get_table_row_count", new=lambda *a: 1), \
                mock.patch.object(pd, "run_command", new=fake_run_command), \
                mock.patch("tempfile.NamedTemporaryFile",
                           new=lambda **kw: _FakeTempFile(next(named))):
            with self.assertLogs(level="DEBUG") as logs:
                result = pd.load_table(
                    "t1", HOSTILE_HOST, HOSTILE_PORT, HOSTILE_USER, HOSTILE_PW,
                    HOSTILE_DATABASE, "public", HOSTILE_CH_HOST, HOSTILE_CH_PORT,
                    HOSTILE_CH_USER, HOSTILE_CH_PW, HOSTILE_DATABASE)
        self.assertTrue(result[3])
        output = "\n".join(logs.output)
        for secret in (HOSTILE_PW, HOSTILE_CH_PW, shlex.quote(HOSTILE_PW),
                       shlex.quote(HOSTILE_CH_PW)):
            self.assertNotIn(secret, output)
        self.assertIn("****", output)

    def test_psqlcopy_dump_table_debug_log_redacts_password(self):
        with tempfile.TemporaryDirectory() as dump_dir, \
                mock.patch("tempfile.NamedTemporaryFile",
                           new=lambda **kw: _FakeTempFile(HOSTILE_QFILE)), \
                mock.patch.object(pd.subprocess, "Popen", new=_FakePopenDebug):
            with self.assertLogs(level="DEBUG") as logs:
                pd.psqlcopy_dump_table(
                    HOSTILE_TABLE, ["id"], HOSTILE_HOST, HOSTILE_PORT, HOSTILE_USER,
                    HOSTILE_PW, HOSTILE_DATABASE, HOSTILE_SCHEMA, dump_dir)
        output = "\n".join(logs.output)
        for secret in (HOSTILE_PW, shlex.quote(HOSTILE_PW)):
            self.assertNotIn(secret, output)
        self.assertIn("****", output)

    def test_psqlcopy_load_table_debug_log_redacts_password(self):
        def fake_run_command(cmd):
            return "0"

        with mock.patch("tempfile.NamedTemporaryFile",
                        new=lambda **kw: _FakeTempFile(HOSTILE_QFILE)), \
                mock.patch.object(pd, "run_command", new=fake_run_command):
            with self.assertLogs(level="DEBUG") as logs:
                pd.psqlcopy_load_table(
                    HOSTILE_TABLE, HOSTILE_CSV, HOSTILE_CH_HOST, HOSTILE_CH_PORT,
                    HOSTILE_CH_USER, HOSTILE_CH_PW, HOSTILE_DATABASE, HOSTILE_TABLE,
                    ["id"], [_col("id")], ch_config_file=HOSTILE_CH_CONFIG)
        output = "\n".join(logs.output)
        for secret in (HOSTILE_CH_PW, shlex.quote(HOSTILE_CH_PW)):
            self.assertNotIn(secret, output)
        self.assertIn("****", output)


class TestMysqlQuoting(_SecretStateMixin, unittest.TestCase):
    def _build(self, defaults_file=HOSTILE_MY_DEFAULTS, password=HOSTILE_PW):
        script = io.StringIO()
        script.name = HOSTILE_MY_SCRIPT
        return md.generate_mysqlsh_command(
            "/dumps/d", False, HOSTILE_MY_HOST, HOSTILE_MY_USER, password,
            HOSTILE_MY_PORT, defaults_file, "appdb", ["orders"], False, False,
            None, None, 2, "64M", script)

    def test_generate_mysqlsh_command_quotes_every_hostile_argument(self):
        cmd = self._build()
        _assert_bash_syntax(self, cmd)
        tokens = shlex.split(cmd)
        self.assertEqual(tokens[0], "mysqlsh")
        self.assertEqual(tokens[1], "--defaults-file=" + HOSTILE_MY_DEFAULTS)
        self.assertEqual(_value_after(tokens, "-h"), HOSTILE_MY_HOST)
        self.assertEqual(_value_after(tokens, "--user"), HOSTILE_MY_USER)
        self.assertEqual(_value_after(tokens, "--password"), HOSTILE_PW)
        self.assertEqual(_value_after(tokens, "--port"), HOSTILE_MY_PORT)
        self.assertEqual(_value_after(tokens, "-f"), HOSTILE_MY_SCRIPT)
        self.assertIn(shlex.quote(HOSTILE_PW), cmd)

    def test_generate_mysqlsh_command_optional_values_stay_absent(self):
        cmd = self._build(defaults_file=None, password=None)
        tokens = shlex.split(cmd)
        self.assertFalse(any(t.startswith("--defaults-file") for t in tokens), tokens)
        self.assertNotIn("--password", tokens)
        self.assertEqual(_value_after(tokens, "-h"), HOSTILE_MY_HOST)
        self.assertEqual(_value_after(tokens, "--user"), HOSTILE_MY_USER)
        self.assertEqual(_value_after(tokens, "--port"), HOSTILE_MY_PORT)
        self.assertEqual(_value_after(tokens, "-f"), HOSTILE_MY_SCRIPT)


def _loader_args(dump_dir, **overrides):
    values = dict(
        clickhouse_host=HOSTILE_CH_HOST, clickhouse_port=HOSTILE_CH_PORT,
        clickhouse_secure=False, clickhouse_database=HOSTILE_L_CH_SCHEMA,
        clickhouse_config_file=HOSTILE_CH_CONFIG, clickhouse_user=HOSTILE_CH_USER,
        clickhouse_password=HOSTILE_CH_PW, mysql_source_database=HOSTILE_CH_DB,
        dump_dir=str(dump_dir), threads=1, truncate_tables=False, dry_run=False,
        mysqlshell=False, rmt_delete_support=True, use_regexp_parser=False,
        virtual_columns=['`_sign`', '`_version`', '`is_deleted`', '`_is_deleted`'],
        binary_handling_mode="bytes", persist_raw_bytes=False, source_timezone="UTC",
    )
    values.update(overrides)
    return Namespace(**values)


def _loader_columns():
    return [
        {"column_name": "`id $(id) `inner` \"q\"`", "datatype": "int",
         "mysql_datatype": "int", "nullable": False, "generated": False,
         "source_column": True},
        {"column_name": "`name' $(id) `id` \"q\"`", "datatype": "varchar(32)",
         "mysql_datatype": "varchar", "nullable": True, "generated": False,
         "source_column": True},
    ]


def _loader_query_from_command(test, command):
    _assert_no_shell_expansion(test, command)
    _assert_bash_syntax(test, command)
    tokens = shlex.split(command)
    queries = [t[len("--query="):] for t in tokens if t.startswith("--query=")]
    test.assertEqual(len(queries), 1, tokens)
    return tokens, queries[0]


def _loader_expected_query(ch_schema, table_name, columns, transformed, structure, fmt):
    query = (f"INSERT INTO {ch_schema}.{table_name}({columns})  "
             f"SELECT {transformed} FROM input('{structure}') FORMAT {fmt}")
    return query.replace("\\`", "`")


class TestLoaderQuoting(_SecretStateMixin, unittest.TestCase):
    def _run_mydumper(self):
        base = tempfile.TemporaryDirectory()
        self.addCleanup(base.cleanup)
        dump_dir = Path(base.name) / "dump dir'$(id) `id` \"q\""
        dump_dir.mkdir()
        schema_name = HOSTILE_CH_DB
        table_name = HOSTILE_L_TABLE
        schema_file = dump_dir / f"{schema_name}.{table_name}-schema.sql.gz"
        schema_file.write_bytes(b"")
        data_file = dump_dir / f"{schema_name}.{table_name}.00000.dat.gz"
        data_file.write_bytes(b"")
        schema_map = {f"{schema_name}.{table_name}": _loader_columns()}
        args = _loader_args(dump_dir, mysqlshell=False)
        commands = []
        with mock.patch.object(loader, "execute_load", commands.append):
            loader.load_data(args, "UTC", schema_map, HOSTILE_CH_USER, HOSTILE_CH_PW)
        self.assertEqual(len(commands), 1, commands)
        return args, schema_name, table_name, str(data_file), commands[0]

    def _run_mysqlshell(self):
        base = tempfile.TemporaryDirectory()
        self.addCleanup(base.cleanup)
        dump_dir = Path(base.name) / "dump dir'$(id) `id` \"q\""
        dump_dir.mkdir()
        schema_name = HOSTILE_CH_DB
        table_name = HOSTILE_L_TABLE
        (dump_dir / f"{schema_name}@{table_name}.sql").write_text(
            f"CREATE TABLE `{table_name.replace('`', '``')}` (`id` int);\n")
        data_file = dump_dir / f"{schema_name}@{table_name}@@0.tsv.zst"
        data_file.write_bytes(b"")
        schema_map = {f"{schema_name}.{table_name}": _loader_columns()}
        args = _loader_args(dump_dir, mysqlshell=True)
        commands = []
        with mock.patch.object(loader, "execute_load", commands.append):
            loader.load_data_mysqlshell(
                args, "UTC", schema_map, HOSTILE_CH_USER, HOSTILE_CH_PW)
        self.assertEqual(len(commands), 1, commands)
        return args, schema_name, table_name, str(data_file), commands[0]

    def test_load_data_quotes_all_arguments_and_query_verbatim(self):
        args, schema_name, table_name, data_file, command = self._run_mydumper()
        tokens, query = _loader_query_from_command(self, command)
        self.assertEqual(tokens[tokens.index("gunzip") + 2], data_file)
        self.assertEqual(_value_after(tokens, "-h"), HOSTILE_CH_HOST)
        self.assertEqual(_value_after(tokens, "--port"), HOSTILE_CH_PORT)
        self.assertEqual(_value_after(tokens, "--password"), HOSTILE_CH_PW)
        self.assertEqual(_value_after(tokens, "--config-file"), HOSTILE_CH_CONFIG)
        user_tokens = [t for t in tokens if t.startswith("-u")]
        self.assertEqual(user_tokens, ["-u" + HOSTILE_CH_USER])
        schema_map = {f"{schema_name}.{table_name}": _loader_columns()}
        columns = loader.get_column_list(
            schema_map, schema_name, table_name, args.virtual_columns, transform=False)
        transformed = loader.get_column_list(
            schema_map, schema_name, table_name, args.virtual_columns, transform=True)
        structure = columns.replace(",", " Nullable(String),") + " Nullable(String)"
        self.assertIn("$(id)", query)
        self.assertIn('"q"', query)
        self.assertIn("`inner`", query)
        self.assertEqual(query, _loader_expected_query(
            HOSTILE_L_CH_SCHEMA, table_name, columns, transformed, structure, "CSV"))

    def test_load_data_mysqlshell_quotes_all_arguments_and_query_verbatim(self):
        args, schema_name, table_name, data_file, command = self._run_mysqlshell()
        tokens, query = _loader_query_from_command(self, command)
        self.assertEqual(tokens[tokens.index("zstd") + 3], data_file)
        self.assertEqual(_value_after(tokens, "-h"), HOSTILE_CH_HOST)
        self.assertEqual(_value_after(tokens, "--port"), HOSTILE_CH_PORT)
        self.assertEqual(_value_after(tokens, "--password"), HOSTILE_CH_PW)
        self.assertEqual(_value_after(tokens, "--config-file"), HOSTILE_CH_CONFIG)
        user_tokens = [t for t in tokens if t.startswith("-u")]
        self.assertEqual(user_tokens, ["-u" + HOSTILE_CH_USER])
        schema_map = {f"{schema_name}.{table_name}": _loader_columns()}
        columns = loader.get_column_list(
            schema_map, schema_name, table_name, args.virtual_columns,
            transform=False, mysqlshell=True)
        transformed = loader.get_column_list(
            schema_map, schema_name, table_name, args.virtual_columns,
            transform=True, mysqlshell=True)
        structure = ""
        for column in _loader_columns():
            if not loader.is_loaded_column(column, args.virtual_columns):
                continue
            column_name = column["column_name"].replace("`", "\\`")
            if structure != "":
                structure += ", "
            structure += " " + column_name + " "
            structure += " Nullable(String)" if column["nullable"] else " String"
        self.assertIn("$(id)", query)
        self.assertIn('"q"', query)
        self.assertIn("`inner`", query)
        self.assertEqual(query, _loader_expected_query(
            HOSTILE_L_CH_SCHEMA, table_name, columns, transformed, structure, "TSV"))


if __name__ == "__main__":
    unittest.main()
