#!/usr/bin/env python3
"""The session statement timeout of the MySQL side (spec 13.02 section 3.2).

A server can carry a global statement timeout (MySQL ``max_execution_time``,
MariaDB ``max_statement_time``). A checksum query over a large table then dies
with MySQL error 3024 ``ER_QUERY_TIMEOUT`` before it returns, so the tool sets
the session's own value. ``0`` is unlimited and is the default, ``None`` leaves
the server's value alone, and an unknown variable (error 1193, MariaDB and
MySQL before 5.7.8) is the one error that is tolerated -- every other database
error must still fail loudly.

Offline: no connection is opened. The SQLAlchemy engine, the DB-API
connection and the statement runner are stubs; one test builds a real
SQLAlchemy engine over SQLite only to prove the ``connect`` event registration
is the documented form.

Run from sink-connector/python:

    python3 -m pytest db_compare/tests/test_checksum_statement_timeout.py
"""
import argparse
import functools
import os
import sys
import unittest
from unittest.mock import MagicMock, patch

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', '..'))

from ch_sink_tools.db import mysql as db_mysql  # noqa: E402
from ch_sink_tools.db_compare import mysql_table_checksum as my  # noqa: E402
from ch_sink_tools.db_compare import top_level_table_checksum as tl  # noqa: E402


class DriverError(Exception):
    """A driver exception carrying a MySQL errno in ``args[0]``."""

    def __init__(self, code, message="driver error"):
        super().__init__(code, message)
        self.code = code
        self.message = message


class FakeCursor:
    """A DB-API cursor that records its statements and can raise one error."""

    def __init__(self, error=None, close_error=None):
        self.error = error
        self.close_error = close_error
        self.statements = []
        self.closed = False

    def execute(self, statement):
        if self.error is not None:
            raise self.error
        self.statements.append(statement)

    def close(self):
        self.closed = True
        if self.close_error is not None:
            raise self.close_error


class FakeDbapiConnection:
    def __init__(self, cursor):
        self._cursor = cursor
        self.cursor_calls = 0

    def cursor(self):
        self.cursor_calls += 1
        return self._cursor


class TestValidatedValue(unittest.TestCase):
    """0 is unlimited, None means "leave the server alone", a negative value is refused."""

    def test_zero_one_and_large_values_are_whole_milliseconds(self):
        self.assertEqual(db_mysql.validated_max_execution_time(0), 0)
        self.assertEqual(db_mysql.validated_max_execution_time(1), 1)
        self.assertEqual(db_mysql.validated_max_execution_time(600000), 600000)
        self.assertEqual(db_mysql.validated_max_execution_time("250"), 250)

    def test_none_leaves_the_session_alone(self):
        self.assertIsNone(db_mysql.validated_max_execution_time(None))

    def test_a_negative_value_is_refused(self):
        for value in (-1, -1000, "-5"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                db_mysql.validated_max_execution_time(value)

    def test_the_error_names_the_value_and_the_unit(self):
        with self.assertRaises(ValueError) as raised:
            db_mysql.validated_max_execution_time(-7)
        self.assertIn("-7", str(raised.exception))
        self.assertIn("milliseconds", str(raised.exception))


class TestApplyOnTheRawConnection(unittest.TestCase):
    """apply_max_execution_time() is the one place the statement is sent."""

    def test_the_session_variable_is_set_with_a_plain_integer(self):
        cursor = FakeCursor()
        connection = FakeDbapiConnection(cursor)
        db_mysql.apply_max_execution_time(connection, 0)
        self.assertEqual(cursor.statements, ["SET SESSION max_execution_time = 0"])
        self.assertTrue(cursor.closed)

    def test_a_configured_value_is_sent(self):
        cursor = FakeCursor()
        db_mysql.apply_max_execution_time(FakeDbapiConnection(cursor), 45000)
        self.assertEqual(cursor.statements, ["SET SESSION max_execution_time = 45000"])

    def test_none_leaves_the_server_value_in_place(self):
        cursor = FakeCursor()
        connection = FakeDbapiConnection(cursor)
        db_mysql.apply_max_execution_time(connection, None)
        self.assertEqual(cursor.statements, [])
        self.assertEqual(connection.cursor_calls, 0, "no statement is sent at all")

    def test_a_negative_value_is_refused_before_any_statement(self):
        cursor = FakeCursor()
        connection = FakeDbapiConnection(cursor)
        with self.assertRaises(ValueError):
            db_mysql.apply_max_execution_time(connection, -1)
        self.assertEqual(connection.cursor_calls, 0)
        self.assertEqual(cursor.statements, [])

    def test_unknown_system_variable_is_logged_at_debug_and_tolerated(self):
        """Error 1193 (MariaDB, MySQL before 5.7.8): the server keeps its own
        statement timeout, the connection is usable, and nothing is logged above
        DEBUG -- a scheduled job fails on any WARNING line."""
        cursor = FakeCursor(error=DriverError(db_mysql.ER_UNKNOWN_SYSTEM_VARIABLE))
        connection = FakeDbapiConnection(cursor)
        with self.assertLogs(level="DEBUG") as logs:
            db_mysql.apply_max_execution_time(connection, 0)
        self.assertEqual(len(logs.output), 1, logs.output)
        self.assertTrue(logs.output[0].startswith("DEBUG:"), logs.output)
        self.assertIn("1193", logs.output[0])
        self.assertTrue(cursor.closed, "the cursor is closed on the tolerated path too")

    def test_warning_and_error_levels_stay_silent_on_the_tolerated_path(self):
        cursor = FakeCursor(error=DriverError(db_mysql.ER_UNKNOWN_SYSTEM_VARIABLE))
        with self.assertLogs(level="DEBUG") as logs:
            db_mysql.apply_max_execution_time(FakeDbapiConnection(cursor), 0)
        self.assertEqual([line for line in logs.output
                          if line.startswith("WARNING") or line.startswith("ERROR")], [])

    def test_the_server_side_timeout_error_is_never_swallowed(self):
        """3024 ER_QUERY_TIMEOUT is the failure this setting exists to prevent:
        seeing it means the setting did not apply, and it must be loud."""
        for code in (3024, 1045, 2006, 1064):
            with self.subTest(code=code), self.assertRaises(DriverError) as raised:
                db_mysql.apply_max_execution_time(
                    FakeDbapiConnection(FakeCursor(error=DriverError(code))), 0)
            self.assertEqual(raised.exception.args[0], code)

    def test_an_error_without_a_code_propagates(self):
        with self.assertRaises(RuntimeError):
            db_mysql.apply_max_execution_time(FakeDbapiConnection(FakeCursor(error=RuntimeError("boom"))), 0)

    def test_a_close_failure_does_not_replace_the_statement_error(self):
        cursor = FakeCursor(error=DriverError(3024), close_error=RuntimeError("already gone"))
        with self.assertRaises(DriverError) as raised:
            db_mysql.apply_max_execution_time(FakeDbapiConnection(cursor), 0)
        self.assertEqual(raised.exception.args[0], 3024)


class TestErrorCodeExtraction(unittest.TestCase):

    def test_the_raw_driver_code_is_read(self):
        self.assertEqual(db_mysql.mysql_error_code(DriverError(1193)), 1193)

    def test_a_sqlalchemy_wrapped_error_is_read_through_orig(self):
        wrapped = RuntimeError("(pymysql.err.OperationalError) ...")
        wrapped.orig = DriverError(3024)
        self.assertEqual(db_mysql.mysql_error_code(wrapped), 3024)

    def test_an_exception_without_a_code_has_none(self):
        self.assertIsNone(db_mysql.mysql_error_code(RuntimeError("no code here")))
        self.assertIsNone(db_mysql.mysql_error_code(Exception(None)))
        self.assertIsNone(db_mysql.mysql_error_code(Exception("1193 is only text")))


class TestConnectionFactory(unittest.TestCase):
    """get_mysql_connection(): the init_command stays one statement and the
    timeout is applied through a connect listener."""

    def fake_engine(self):
        return MagicMock(name="engine")

    def test_negative_is_refused_before_any_engine_is_built(self):
        with patch.object(db_mysql, "create_engine") as create:
            with self.assertRaises(ValueError):
                db_mysql.get_mysql_connection("mysql-host", "u", "p", 3306, "shop", max_execution_time=-1)
        create.assert_not_called()

    def test_wait_timeout_stays_a_single_init_command_statement(self):
        with patch.object(db_mysql, "create_engine", return_value=self.fake_engine()) as create, \
                patch.object(db_mysql.event, "listen"):
            db_mysql.get_mysql_connection("mysql-host", "u", "p", 3306, "shop", max_execution_time=0)
        connect_args = create.call_args.kwargs["connect_args"]
        self.assertEqual(connect_args, {"init_command": "SET SESSION wait_timeout=28000"})
        self.assertNotIn(";", connect_args["init_command"],
                         "pymysql connects without MULTI_STATEMENTS: a second statement would never run")

    def test_the_timeout_is_applied_by_a_connect_listener_not_init_command(self):
        engine = self.fake_engine()
        with patch.object(db_mysql, "create_engine", return_value=engine), \
                patch.object(db_mysql.event, "listen") as listen:
            db_mysql.get_mysql_connection("mysql-host", "u", "p", 3306, "shop", max_execution_time=120000)
        self.assertEqual(listen.call_args.args[:2], (engine, "connect"))
        listener = listen.call_args.args[2]
        cursor = FakeCursor()
        listener(FakeDbapiConnection(cursor), MagicMock())
        self.assertEqual(cursor.statements, ["SET SESSION max_execution_time = 120000"])

    def test_the_default_is_unlimited_and_is_still_applied(self):
        with patch.object(db_mysql, "create_engine", return_value=self.fake_engine()), \
                patch.object(db_mysql.event, "listen") as listen:
            db_mysql.get_mysql_connection("mysql-host", "u", "p", 3306, "shop")
        cursor = FakeCursor()
        listen.call_args.args[2](FakeDbapiConnection(cursor), MagicMock())
        self.assertEqual(cursor.statements, ["SET SESSION max_execution_time = 0"])

    def test_none_registers_no_listener_at_all(self):
        with patch.object(db_mysql, "create_engine", return_value=self.fake_engine()), \
                patch.object(db_mysql.event, "listen") as listen:
            db_mysql.get_mysql_connection("mysql-host", "u", "p", 3306, "shop", max_execution_time=None)
        listen.assert_not_called()

    def test_the_connect_event_registration_is_a_real_sqlalchemy_event(self):
        """The registration form is checked against a real engine, so a
        SQLAlchemy version that rejects it fails here, not in production."""
        from sqlalchemy import create_engine, event
        engine = create_engine("sqlite://")
        try:
            event.listen(engine, "connect", functools.partial(
                db_mysql._set_max_execution_time_on_connect, max_execution_time=0))
        finally:
            engine.dispose()


def mysql_args(**overrides):
    """The MySQL side's parsed options, with the same defaults as its parser."""
    values = dict(
        mysql_host="mysql-host", mysql_user="u", mysql_password="p", defaults_file=None, mysql_database="db1",
        mysql_port=3306, tables_regex=".", where=None, order_by=None, ignore_tables_regex=None, no_wc=False,
        debug_output=False, debug_limit=None, binary_encoding="base64", min_date_value="1900-01-01",
        max_date_value="2299-12-31", debug=False, exclude_columns=[], threads_per_table=1, chunk_size=10000,
        threads=1, include_floating_point_columns=False, include_json_columns=False, source_timezone="UTC",
        max_execution_time=0,
    )
    values.update(overrides)
    return argparse.Namespace(**values)


class TestSessionStatement(unittest.TestCase):
    """select_table_statements() names the timeout after the session zone."""

    def statements(self, **overrides):
        my.args = mysql_args(**overrides)
        return my.select_table_statements("t1", "q", "`id`", "", "", "1=1", "0")

    def test_the_first_three_session_statements_are_unchanged(self):
        statements = self.statements()
        self.assertEqual(statements[:3],
                         ['set names utf8mb4', 'set session wait_timeout=28000', "set time_zone = '+00:00'"])

    def test_unlimited_is_the_default_and_is_sent(self):
        statements = self.statements()
        self.assertEqual(statements[3], "set session max_execution_time=0")
        self.assertLess(statements.index("set time_zone = '+00:00'"), statements.index("set session max_execution_time=0"))
        self.assertLess(statements.index("set session max_execution_time=0"), len(statements) - 1,
                        "the timeout is set before the aggregate query")

    def test_a_configured_value_is_sent(self):
        self.assertEqual(self.statements(max_execution_time=90000)[3], "set session max_execution_time=90000")

    def test_an_explicit_argument_wins_over_the_options(self):
        my.args = mysql_args(max_execution_time=1)
        statements = my.select_table_statements("t1", "q", "`id`", "", "", "1=1", "0", max_execution_time=5000)
        self.assertEqual(statements[3], "set session max_execution_time=5000")

    def test_a_namespace_without_the_option_still_works_and_sends_unlimited(self):
        my.args = argparse.Namespace(mysql_database="db1", debug_limit=None, debug_output=False)
        statements = my.select_table_statements("t1", "q", "`id`", "", "", "1=1", "0")
        self.assertEqual(statements[3], "set session max_execution_time=0")

    def test_an_explicit_none_setting_sends_no_statement(self):
        my.args = mysql_args(max_execution_time=None)
        statements = my.select_table_statements("t1", "q", "`id`", "", "", "1=1", "0")
        self.assertFalse(any("max_execution_time" in statement for statement in statements), statements)

    def test_a_negative_value_is_refused_before_any_statement_is_returned(self):
        my.args = mysql_args(max_execution_time=-1)
        with self.assertRaises(ValueError):
            my.select_table_statements("t1", "q", "`id`", "", "", "1=1", "0")


class TestStatementExecution(unittest.TestCase):
    """run_checksum_statement(): only the timeout statement tolerates 1193."""

    SET_STATEMENT = "set session max_execution_time=0"

    def test_the_statement_is_recognised(self):
        self.assertTrue(my.is_max_execution_time_statement(self.SET_STATEMENT))
        self.assertTrue(my.is_max_execution_time_statement("  SET SESSION max_execution_time=30000"))
        self.assertFalse(my.is_max_execution_time_statement("set names utf8mb4"))
        self.assertFalse(my.is_max_execution_time_statement("select 1"))

    def test_unknown_system_variable_is_tolerated_at_debug(self):
        with patch.object(my, "execute_mysql", side_effect=DriverError(1193)), \
                self.assertLogs(level="DEBUG") as logs:
            self.assertEqual(my.run_checksum_statement(MagicMock(), self.SET_STATEMENT), (None, -1))
        self.assertEqual([line for line in logs.output if line.startswith(("WARNING", "ERROR"))], [])
        self.assertIn("1193", logs.output[0])

    def test_3024_on_the_timeout_statement_propagates(self):
        with patch.object(my, "execute_mysql", side_effect=DriverError(3024)):
            with self.assertRaises(DriverError) as raised:
                my.run_checksum_statement(MagicMock(), self.SET_STATEMENT)
        self.assertEqual(raised.exception.args[0], 3024)

    def test_1193_on_any_other_statement_propagates(self):
        """A 1193 on the aggregate query is a real SQL problem, not a missing
        server option, so it is never swallowed."""
        for statement in ("set names utf8mb4", 'select count(*) as "cnt" from t'):
            with self.subTest(statement=statement), self.assertRaises(DriverError):
                with patch.object(my, "execute_mysql", side_effect=DriverError(1193)):
                    my.run_checksum_statement(MagicMock(), statement)

    def test_ordinary_errors_propagate_on_any_statement(self):
        for code in (1045, 2006, 1064):
            with self.subTest(code=code), self.assertRaises(DriverError):
                with patch.object(my, "execute_mysql", side_effect=DriverError(code)):
                    my.run_checksum_statement(MagicMock(), self.SET_STATEMENT)

    def test_a_successful_statement_returns_the_rows_untouched(self):
        rows = MagicMock(name="rows")
        with patch.object(my, "execute_mysql", return_value=(rows, 3)) as execute:
            self.assertEqual(my.run_checksum_statement(MagicMock(), "select 1"), (rows, 3))
        execute.assert_called_once()

    def test_compute_checksum_tolerates_only_the_timeout_statement(self):
        """A server without the variable still checksums; a real error on the
        aggregate query fails the table."""
        aggregate_rows = MagicMock()
        aggregate_rows.returns_rows = True
        aggregate_rows.__iter__.return_value = iter([(1, 2, 3, 4, 5)])

        def execute(conn, statement):
            if my.is_max_execution_time_statement(statement):
                raise DriverError(1193)
            return (aggregate_rows, -1)

        with patch.object(my, "execute_mysql", side_effect=execute), self.assertLogs(level="DEBUG"):
            result = my.compute_checksum("t1", [self.SET_STATEMENT, "select aggregate"], MagicMock())
        self.assertEqual(result, [1, 2, 3, 4, 5])

        def failing_aggregate(conn, statement):
            if my.is_max_execution_time_statement(statement):
                raise DriverError(1193)
            raise DriverError(db_mysql.mysql_error_code(DriverError(3024)))

        with patch.object(my, "execute_mysql", side_effect=failing_aggregate), self.assertLogs(level="DEBUG"):
            with self.assertRaises(DriverError):
                my.compute_checksum("t1", [self.SET_STATEMENT, "select aggregate"], MagicMock())


class TestMysqlSideConnectionsCarryTheTimeout(unittest.TestCase):
    """Every connection the MySQL side opens gets the option's value."""

    def test_the_per_chunk_connection(self):
        my.args = mysql_args(max_execution_time=7000)
        with patch.object(my, "get_mysql_connection", return_value=MagicMock()) as connect, \
                patch.object(my, "calculate_sql_checksum", return_value=None):
            my.calculate_checksum_single_thread("t1", "u", "p", {}, None, None, "", False, False)
        self.assertEqual(connect.call_args.kwargs["max_execution_time"], 7000)

    def test_the_metadata_and_chunk_boundary_connection(self):
        my.args = mysql_args(max_execution_time=7000)
        with patch.object(my, "get_mysql_connection", return_value=MagicMock()) as connect, \
                patch.object(my, "collect_chunk_results", return_value=[[0, 0, 0, 0, 0, 0]]), \
                self.assertLogs(level="INFO"):
            my.calculate_checksum("t1", "u", "p", "", False, False)
        self.assertEqual(connect.call_args.kwargs["max_execution_time"], 7000)

    def test_a_namespace_without_the_option_keeps_the_server_timeout(self):
        my.args = argparse.Namespace(mysql_host="mysql-host", mysql_port=3306, mysql_database="db1")
        with patch.object(my, "get_mysql_connection", return_value=MagicMock()) as connect, \
                patch.object(my, "calculate_sql_checksum", return_value=None):
            my.calculate_checksum_single_thread("t1", "u", "p", {}, None, None, "", False, False)
        self.assertEqual(connect.call_args.kwargs["max_execution_time"], 0)


class TestMysqlSideCli(unittest.TestCase):
    """--max_execution_time is accepted, defaults to 0, and refuses a negative value."""

    def parse(self, extra):
        parser = my.build_argument_parser()
        return parser.parse_args(["--mysql_host", "mysql-host", "--mysql_database", "shop",
                                  "--tables_regex", "t1", "--source_timezone", "UTC"] + extra)

    def test_the_default_is_unlimited(self):
        self.assertEqual(self.parse([]).max_execution_time, 0)

    def test_a_value_is_accepted(self):
        self.assertEqual(self.parse(["--max_execution_time", "60000"]).max_execution_time, 60000)

    def test_a_negative_value_exits_two(self):
        with patch.object(sys, "argv", ["mysql_table_checksum.py", "--mysql_host", "mysql-host",
                                        "--mysql_database", "shop", "--tables_regex", "t1",
                                        "--source_timezone", "UTC", "--max_execution_time", "-1",
                                        "--mysql_user", "u", "--mysql_password", "p"]), \
                self.assertRaises(SystemExit) as raised, patch("sys.stderr", new=MagicMock()):
            my.main()
        self.assertEqual(raised.exception.code, 2)

    def test_a_negative_value_never_reaches_a_connection(self):
        with patch.object(sys, "argv", ["mysql_table_checksum.py", "--mysql_host", "mysql-host",
                                        "--mysql_database", "shop", "--tables_regex", "t1",
                                        "--source_timezone", "UTC", "--max_execution_time", "-5",
                                        "--mysql_user", "u", "--mysql_password", "p"]), \
                self.assertRaises(SystemExit), patch("sys.stderr", new=MagicMock()), \
                patch.object(my, "get_mysql_connection") as connect:
            my.main()
        connect.assert_not_called()


class TestDriverFlagAndForwarding(unittest.TestCase):
    """The driver's --mysql_max_execution_time is forwarded only when non-zero."""

    def driver_args(self, **overrides):
        values = dict(partition_date=None, threads=1, threads_per_table=1, source_timezone="UTC",
                      binary_encoding="base64", include_floating_point_columns=False,
                      include_json_columns=False, min_datetime_value=None, max_datetime_value=None,
                      mysql_port=3306, mysql_max_execution_time=0)
        values.update(overrides)
        return argparse.Namespace(**values)

    def command(self, **overrides):
        tl.args = self.driver_args(**overrides)
        return tl.get_mysql_checksum_command("mysql-host", "shop", "orders", "id", 10, where=None)

    def test_the_default_argv_is_unchanged(self):
        self.assertNotIn("--max_execution_time", self.command())

    def test_a_namespace_without_the_option_forwards_nothing(self):
        tl.args = argparse.Namespace(partition_date=None, threads=1, threads_per_table=1, source_timezone="UTC",
                                     binary_encoding="base64")
        self.assertNotIn("--max_execution_time", tl.get_mysql_checksum_command(
            "mysql-host", "shop", "orders", "id", 10, where=None))

    def test_a_configured_value_is_forwarded(self):
        cmd = self.command(mysql_max_execution_time=60000)
        self.assertEqual(cmd[cmd.index("--max_execution_time") + 1], "60000")

    def test_the_side_script_parses_the_forwarded_argv(self):
        """The forwarded word is a value the side's own parser accepts."""
        cmd = self.command(mysql_max_execution_time=2500)
        side_argv = cmd[cmd.index("-m") + 2:]
        parsed = my.build_argument_parser().parse_args(side_argv)
        self.assertEqual(parsed.max_execution_time, 2500)

    def test_the_flag_refuses_a_negative_value(self):
        self.assertEqual(tl.non_negative_int("0"), 0)
        with self.assertRaises(argparse.ArgumentTypeError):
            tl.non_negative_int("-1")

    def test_the_driver_cli_accepts_the_flag(self):
        with patch.object(sys, "argv", ["top_level_table_checksum.py", "--config_file", "/nonexistent.yaml",
                                        "--source_timezone", "UTC", "--mysql_max_execution_time", "30000"]), \
                patch.object(tl, "parse_config", side_effect=SystemExit(7)):
            with self.assertRaises(SystemExit) as raised:
                tl.main()
        self.assertEqual(raised.exception.code, 7)
        self.assertEqual(tl.args.mysql_max_execution_time, 30000)

    def test_the_driver_connections_carry_the_timeout(self):
        """The driver's own metadata, chunk-bound and binlog-head connections
        run the same long SELECT, so they carry the same session value."""
        tl.args = self.driver_args(mysql_max_execution_time=15000)
        self.assertEqual(tl.mysql_statement_timeout(), 15000)
        tl.args = self.driver_args()
        self.assertEqual(tl.mysql_statement_timeout(), 0)
        tl.args = argparse.Namespace(partition_date=None)
        self.assertIsNone(tl.mysql_statement_timeout(),
                          "a namespace without the option keeps the server's own value")


if __name__ == "__main__":
    unittest.main()
