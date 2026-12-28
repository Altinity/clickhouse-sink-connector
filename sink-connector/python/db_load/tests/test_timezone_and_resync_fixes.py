"""Regression tests for the dump/load path (spec 13.04, 13.08).

Covers:

* ``--source_timezone`` names the CONNECTOR's zone, while a MySQL Shell dump with
  ``tzUtc: true`` (the default) always records ``+00:00``. A non-UTC connector
  against such a dump is the normal case and must load.
* The ``tzUtc`` helpers must not call each other (they did, and every MySQL Shell
  load died with RecursionError) and the data phase must use the CONNECTOR's zone
  for the load session (it referenced an undefined name and every load died with
  NameError).
* A canary comparison lets a table without ``_version`` be compared.

Offline: driver connections are mocked, no database and no network.

Run from sink-connector/python:
    python -m pytest db_load/tests/test_timezone_and_resync_fixes.py
"""
import importlib
import json
import os
import sys
import tempfile
import unittest
from argparse import Namespace
from pathlib import Path
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, ROOT)

loader = importlib.import_module("ch_sink_tools.db_load.clickhouse_loader")
resync = importlib.import_module("ch_sink_tools.db_load.mysql_resync")
checksum_common = importlib.import_module("ch_sink_tools.db.checksum_common")


def mysqlshell_dump(directory, tz_utc):
    """A MySQL Shell dump directory recording ``tzUtc``, with one table's DDL."""
    directory.mkdir(parents=True, exist_ok=True)
    (directory / "@.json").write_text(json.dumps({"dumper": "mysqlsh", "tzUtc": tz_utc}))
    (directory / "db1@t1.sql").write_text(
        "CREATE TABLE `t1` (\n  `id` int NOT NULL,\n  `ts` timestamp NULL DEFAULT NULL,\n"
        "  PRIMARY KEY (`id`)\n) ENGINE=InnoDB;\n")
    return directory


class TestDumpTimezoneHelpersAreNotMutuallyRecursive(unittest.TestCase):
    """The two helpers called each other, so any MySQL Shell dump raised RecursionError."""

    def test_public_helper_returns_the_recorded_zone(self):
        with tempfile.TemporaryDirectory() as name:
            dump = mysqlshell_dump(Path(name), True)
            self.assertEqual(loader.find_mysqlshell_dump_timezone(str(dump)), "+00:00")

    def test_dump_kind_returns_the_zone_and_the_flag(self):
        with tempfile.TemporaryDirectory() as name:
            dump = mysqlshell_dump(Path(name), True)
            self.assertEqual(loader.dump_timezone_and_kind(str(dump)), ("+00:00", True))

    def test_tz_utc_false_records_no_zone(self):
        with tempfile.TemporaryDirectory() as name:
            dump = mysqlshell_dump(Path(name), False)
            self.assertEqual(loader.dump_timezone_and_kind(str(dump)), (None, False))

    def test_a_missing_metadata_file_records_no_zone(self):
        with tempfile.TemporaryDirectory() as name:
            self.assertEqual(loader.dump_timezone_and_kind(name), (None, False))


class TestNonUtcConnectorAgainstAUtcDump(unittest.TestCase):
    """tzUtc:true + America/Chicago must load; the dump zone wins for TIMESTAMP."""

    def test_tz_utc_dump_with_a_region_connector_zone_is_accepted(self):
        zone = checksum_common.get_unix_timezone_from_mysql_timezone("+00:00", "America/Chicago", True)
        self.assertEqual(zone, "UTC")

    def test_tz_utc_dump_with_utc_connector_zone_is_accepted(self):
        zone = checksum_common.get_unix_timezone_from_mysql_timezone("+00:00", "UTC", True)
        self.assertEqual(zone, "UTC")

    def test_a_recorded_zone_that_contradicts_the_flag_is_still_refused(self):
        # mydumper records the zone it used; dump_utc is False there, so a
        # disagreeing flag means one of the two is wrong.
        with self.assertRaises(ValueError):
            checksum_common.get_unix_timezone_from_mysql_timezone("+00:00", "America/Chicago", False)

    def test_tz_utc_false_dump_uses_the_connector_zone(self):
        # The dump records nothing, so the flag is the only evidence of the zone.
        zone = checksum_common.get_unix_timezone_from_mysql_timezone(None, "America/Chicago", False)
        self.assertEqual(zone, "America/Chicago")


class TestLoadSessionUsesTheConnectorZone(unittest.TestCase):
    """The data phase referenced an undefined name, so every load raised NameError."""

    def test_load_timezone_prefers_the_connector_flag(self):
        args = Namespace(source_timezone="America/Chicago", dump_dir="unused")
        self.assertEqual(loader.load_timezone(args, "UTC"), "America/Chicago")

    def test_load_timezone_falls_back_to_the_resolved_dump_zone(self):
        args = Namespace(source_timezone=None, dump_dir="unused")
        self.assertEqual(loader.load_timezone(args, "UTC"), "UTC")

    def test_the_mydumper_and_mysqlshell_commands_both_carry_the_session_zone(self):
        from pathlib import Path
        source = Path(loader.__file__).read_text()
        build_statements = [line for line in source.splitlines() if "export TZ=" in line]
        self.assertTrue(build_statements)
        for line in build_statements:
            self.assertIn("export TZ={session_zone}", line)


class TestCanaryFilterNamesOnlyPresentColumns(unittest.TestCase):
    """* EXCEPT (_version) is an error when the live table has no such column."""

    def test_version_is_excluded_when_the_live_table_has_it(self):
        excluded, _where = resync.canary_filter({"_version", "id", "name"})
        self.assertIn("_version", excluded)

    def test_version_is_not_named_when_the_live_table_lacks_it(self):
        excluded, _where = resync.canary_filter({"id", "name"})
        self.assertNotIn("_version", excluded)

    def test_the_delete_marker_still_selects_live_rows(self):
        _excluded, where = resync.canary_filter({"id", "is_deleted"})
        self.assertIn("`is_deleted` = 0", where)


class TestDependencyChecksExitInsteadOfAsserting(unittest.TestCase):
    """assert is stripped under python -O, so a missing tool must exit explicitly."""

    def test_a_missing_clickhouse_client_exits(self):
        with mock.patch.object(loader, "check_program_exists", lambda name: False):
            with self.assertRaises(SystemExit):
                loader.check_dependencies(Namespace(mysqlshell=False))

    def test_a_missing_zstd_exits_only_for_a_mysqlshell_load(self):
        present = lambda name: name == "clickhouse-client"  # noqa: E731
        with mock.patch.object(loader, "check_program_exists", present):
            loader.check_dependencies(Namespace(mysqlshell=False))
            with self.assertRaises(SystemExit):
                loader.check_dependencies(Namespace(mysqlshell=True))


class TestPersistRawBytesWarnsWhenInert(unittest.TestCase):
    """--persist_raw_bytes does nothing under base64/hex and must say so."""

    def column(self):
        return {"column_name": "b", "mysql_datatype": "varbinary(16)"}

    def test_base64_mode_warns_that_the_flag_is_ignored(self):
        with self.assertLogs(level="WARNING") as logs:
            expression = loader.mysqlshell_column_expression(
                self.column(), "`b`", None, binary_handling_mode="base64", persist_raw_bytes=True)
        self.assertIn("base64Encode", expression)
        self.assertTrue(any("persist_raw_bytes" in line for line in logs.output), logs.output)

    def test_bytes_mode_uses_the_raw_value_without_a_warning(self):
        with self.assertNoLogs(level="WARNING"):
            expression = loader.mysqlshell_column_expression(
                self.column(), "`b`", None, binary_handling_mode="bytes", persist_raw_bytes=True)
        # The raw decoded bytes, not the lower-case hex text of the persisted form.
        self.assertNotIn("hex(", expression)
        self.assertIn("base64Decode(", expression)

    def test_no_warning_when_the_flag_is_off(self):
        with self.assertNoLogs(level="WARNING"):
            loader.mysqlshell_column_expression(
                self.column(), "`b`", None, binary_handling_mode="base64", persist_raw_bytes=False)


class TestReportIsWrittenWhenPatchAborts(unittest.TestCase):
    """A query error inside cmd_patch must still leave report_<ts>.tsv and close the log."""

    def test_main_writes_the_report_and_closes_the_log_even_when_the_command_raises(self):
        # main()'s finally, not the happy path, is what flushes the report: a command
        # that dies after collecting rows still leaves the per-table account behind.
        written = {}
        handle = mock.MagicMock()

        def writer():
            written["called"] = True

        def boom(_args):
            raise RuntimeError("clickhouse-client rc=1")

        with mock.patch.object(resync, "REPORT_WRITER", writer), \
                mock.patch.object(resync, "LOG_FILE", handle), \
                mock.patch.object(resync, "cmd_patch", boom):
            with self.assertRaises(RuntimeError):
                resync.main(["patch", "--dump-base", "d", "--schemas", "s", "--ch-host", "h",
                             "--ch-config", "c", "--source_timezone", "UTC"])
            # Inside the patches: mock.patch.object restores the PRE-test value on exit, so
            # asserting outside the with only inspects whatever an earlier test left behind.
            # Here the None is the one main()'s finally assigned over the patched writer.
            self.assertIsNone(resync.REPORT_WRITER)
            self.assertIsNone(resync.LOG_FILE)
        self.assertTrue(written.get("called"), "the report was not written when the command raised")
        handle.close.assert_called_once()

    def test_the_writer_is_armed_before_the_first_statement_in_cmd_patch(self):
        # Armed right after the report rows are created, so a failure in phase 1 (the
        # usual abort) still reaches it; the happy path just calls it once more.
        source = Path(resync.__file__).read_text()
        self.assertIn("REPORT_WRITER = write_report", source)
        self.assertIn("    write_report()\n", source)
        self.assertIn("global REPORT_WRITER, LOG_FILE", source)


if __name__ == "__main__":
    unittest.main()
