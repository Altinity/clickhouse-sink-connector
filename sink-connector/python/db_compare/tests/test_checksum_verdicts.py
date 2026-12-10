#!/usr/bin/env python3
"""Verdicts and exit codes of the legacy db_compare driver (spec 13.06 FM-13.06-1
to -5, -8 and -10).

Offline: database helpers are patched. The side commands are either stubbed or
run against a stand-in ``python`` executable that prints its argv, so no
database, network or real side script is involved. Run from
sink-connector/python:

    python3 -m pytest db_compare/tests/test_checksum_verdicts.py
"""
import argparse
import json
import os
import re
import stat
import sys
import tempfile
import unittest
from datetime import datetime
from unittest.mock import MagicMock, patch

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))
sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', '..'))

import db_compare.top_level_table_checksum as tl  # noqa: E402

MYSQL_HOST = "db1"
CH_HOST = "ch-host"
MD5_A = "0123456789abcdef0123456789abcdef"
MD5_B = "fedcba9876543210fedcba9876543210"
MD5_EMPTY = "5f1de31ae1fd2a3d9d0cd6ba4cbd6a45"


def side_line(level, message, thread="ThreadPoolExecutor-0_0"):
    return f"2026-10-01 10:00:00,000 - {level} - {thread} - {message}"


def side_output(db_table, md5, count, extra=()):
    lines = list(extra) + [side_line("INFO", f"Checksum for table {db_table} = {md5} count {count}")]
    return ("\n".join(lines) + "\n").encode("utf-8")


def driver_args(**overrides):
    values = dict(
        mysql_user=None, defaults_file="~/.my.cnf", mysql_database="shop", mysql_port=3306,
        source_timezone="UTC", tables_regex=".", threads=1, binary_encoding="base64", where=None,
        debug_output=False, lock_tables_on_source=False, sleep_after_lock=0, lock_wait_timeout=30,
        fail_on_lock_timeout=False, no_wc=False, include_partitions_regex=None,
        exclude_tables_regex=None, non_partitioned_tables_only=False,
        include_floating_point_columns=False, include_json_columns=False, partition_date=None,
        threads_per_table=1, fail_on_empty=False,
    )
    values.update(overrides)
    return argparse.Namespace(**values)


def run_driver(side_outputs, tables=("orders",), config=None, source_columns=(), **arg_overrides):
    """Run the real run_config()/compute_checksum()/command builders with only
    the catalog helpers and the process runner stubbed.

    ``side_outputs(cmd)`` returns the (rc, stdout) a side command would give.
    ``source_columns`` is what the stubbed information_schema lists as the
    source table's columns (spec 11.02 section 3.3).
    Returns (exit code, log lines)."""
    config = config or {"source": {"mysql": {"host": MYSQL_HOST}}, "replicas": [{"clickhouse": {"host": CH_HOST}}]}
    table_rows = MagicMock()
    table_rows.mappings.return_value.fetchall.return_value = [{"table_name": t} for t in tables]
    patches = [
        patch.object(tl, "args", driver_args(**arg_overrides), create=True),
        patch.object(tl, "resolve_credentials_from_config", return_value=("u", "p")),
        patch.object(tl, "get_mysql_connection", return_value=MagicMock()),
        patch.object(tl, "resolve_source_timezone", return_value="UTC"),
        patch.object(tl, "get_tables_from_regexp", return_value=table_rows),
        patch.object(tl, "mysql_pk_columns", return_value=["id"]),
        patch.object(tl, "get_min_max_pk_value", return_value=(1, 10)),
        patch.object(tl, "get_table_partition_key", return_value=None),
        patch.object(tl, "mysql_columns_by_data_type", return_value=[]),
        patch.object(tl, "mysql_column_names", return_value=list(source_columns)),
        patch.object(tl, "run_quick_safe_command", side_effect=side_outputs),
    ]
    for p in patches:
        p.start()
    try:
        with unittest.TestCase().assertLogs(level="INFO") as logs:
            try:
                tl.run_config(config)
                code = None
            except SystemExit as exit_:
                code = exit_.code
        return code, logs.output
    finally:
        for p in reversed(patches):
            p.stop()


def is_mysql_side(cmd):
    return tl.MYSQL_SIDE_MODULE in cmd


class TestFailedSidesAreErrors(unittest.TestCase):
    """FM-13.06-1 (legacy part): a side that fails or prints nothing usable is an ERROR."""

    def test_both_sides_failing_exits_non_zero_and_never_reports_equal(self):
        code, logs = run_driver(lambda cmd: ("1", b"Traceback (most recent call last):\nModuleNotFoundError: No module named 'db'\n"))
        self.assertEqual(code, 1)
        self.assertFalse(any("No difference" in line for line in logs), logs)
        self.assertTrue(any("Checksum ERROR for shop.orders" in line for line in logs), logs)
        self.assertTrue(any("No module named 'db'" in line for line in logs), "the side's own error must be logged")

    def test_both_sides_without_a_checksum_line_exit_non_zero(self):
        code, logs = run_driver(lambda cmd: ("0", b"python: can't open file 'db_compare/x.py'\n"))
        self.assertEqual(code, 1)
        self.assertFalse(any("No difference" in line for line in logs), logs)

    def test_missing_replica_table_is_an_error(self):
        def outputs(cmd):
            if is_mysql_side(cmd):
                return "0", side_output("shop.orders", MD5_A, 10)
            return "0", (side_line("INFO", "REGEX QUERY: select name from system.tables ...") + "\n").encode()
        code, logs = run_driver(outputs)
        self.assertEqual(code, 1)
        self.assertTrue(any("1 table(s) have NO verdict" in line for line in logs), logs)

    def test_a_side_that_cannot_start_is_an_error(self):
        with patch.object(tl.subprocess, "Popen", side_effect=FileNotFoundError("python")):
            rc, out = tl.run_quick_safe_command(["python", "db_compare/mysql_table_checksum.py"])
        self.assertNotEqual(rc, "0")
        self.assertEqual(tl.analyze_differences([None, None], MYSQL_HOST, [CH_HOST], "shop.orders"), tl.VERDICT_ERROR)

    def test_result_count_mismatch_is_an_error(self):
        verdict = tl.analyze_differences([(MYSQL_HOST, "shop.orders", MD5_A, 3)], MYSQL_HOST, [CH_HOST])
        self.assertEqual(verdict, tl.VERDICT_ERROR)


class TestChecksumWordInNames(unittest.TestCase):
    """FM-13.06-2: a column, table or database name containing "checksum"."""

    NOISE = (
        side_line("INFO", "REGEX QUERY: select name from system.tables where match(name,'^orders$')"),
        side_line("WARNING", "Not compared in table shop.orders: floating point columns ['checksum_ratio'] "
                             "(pass --include_floating_point_columns to compare their text renderings)"),
        side_line("INFO", "Excluded columns, ['checksum_note']"),
    )

    def test_parse_takes_only_the_result_line(self):
        name, md5, count = tl.parse_checksum(side_output("shop.orders", MD5_A, 2, self.NOISE), "orders", "shop.orders")
        self.assertEqual((name, md5, count), ("shop.orders", MD5_A, 2))

    def test_two_result_lines_are_invalid(self):
        data = side_output("shop.orders", MD5_A, 2) + side_output("shop.orders", MD5_B, 2)
        with self.assertLogs(level="ERROR"):
            self.assertIsNone(tl.parse_checksum(data, "orders")[1])

    def test_result_for_another_table_is_invalid(self):
        with self.assertLogs(level="ERROR") as logs:
            self.assertIsNone(tl.parse_checksum(side_output("shop.orders", MD5_A, 2), "orders$archive",
                                                "shop.orders$archive")[1])
        self.assertTrue(any("expected shop.orders$archive" in line for line in logs.output), logs.output)

    def test_differing_data_with_checksum_named_column_reports_a_difference(self):
        def outputs(cmd):
            md5 = MD5_A if is_mysql_side(cmd) else MD5_B
            return "0", side_output("shop.orders", md5, 2, self.NOISE)
        code, logs = run_driver(outputs)
        self.assertTrue(any("Checksum difference" in line for line in logs), logs)
        self.assertFalse(any("No difference" in line for line in logs), logs)

    def test_checksum_named_table_is_compared(self):
        def outputs(cmd):
            return "0", side_output("shop.checksums", MD5_A, 4, (
                side_line("INFO", "REGEX QUERY: ... match(name,'^checksums$')"),))
        code, logs = run_driver(outputs, tables=("checksums",))
        self.assertEqual(code, 0)
        self.assertTrue(any("No difference for shop.checksums" in line for line in logs), logs)


def stand_in_python(directory, exit_code=0):
    """An executable named ``python`` that prints its argv as JSON."""
    path = os.path.join(directory, "python")
    with open(path, "w") as script:
        script.write(f"#!{sys.executable}\nimport json, sys\nprint(json.dumps(sys.argv[1:]))\nsys.exit({exit_code})\n")
    os.chmod(path, os.stat(path).st_mode | stat.S_IXUSR)
    return path


class TestArgumentsReachTheSideUnchanged(unittest.TestCase):
    """FM-13.06-3 and FM-13.06-10: no shell between the driver and the sides."""

    TABLE = "orders$archive"
    WHERE = "`status` = 'A' and note <> '$HOME' and x = \"q\" and y = '\\\\'"

    def setUp(self):
        tl.args = driver_args(partition_date=datetime(2026, 9, 28))
        self.tmp = tempfile.TemporaryDirectory()
        stand_in_python(self.tmp.name)
        self.env = patch.dict(os.environ, {"PATH": self.tmp.name + os.pathsep + os.environ.get("PATH", "")})
        self.env.start()
        # The sides are started as `<interpreter> -m <side module>` (spec 13.06 FM-13.06-1); the
        # stand-in takes the interpreter's place so the real argv is still what is checked.
        self.launcher = patch.object(tl, "side_command",
                                     lambda module: [os.path.join(self.tmp.name, "python"), "-m", module])
        self.launcher.start()

    def tearDown(self):
        self.launcher.stop()
        self.env.stop()
        self.tmp.cleanup()

    def received(self, cmd):
        rc, stdout = tl.run_quick_safe_command(cmd)
        self.assertEqual(rc, "0", stdout)
        return json.loads(stdout.decode())

    def test_mysql_side_receives_table_and_where_byte_for_byte(self):
        argv = self.received(tl.get_mysql_checksum_command(MYSQL_HOST, "shop", self.TABLE, "id", 10, where=self.WHERE))
        self.assertEqual(argv[argv.index("--where") + 1], f" 1=1  and ({self.WHERE})  and {{partition_expression}}=20260928")
        regex = argv[argv.index("--tables_regex") + 1]
        self.assertTrue(re.fullmatch(regex, self.TABLE), regex)
        self.assertFalse(re.fullmatch(regex, "orders"), regex)

    def test_clickhouse_side_receives_table_where_and_function_partition_key(self):
        argv = self.received(tl.get_clickhouse_checksum_command(CH_HOST, "shop", self.TABLE, "id", 10, where=self.WHERE,
                                                                 partition_key="to_days(`created`)"))
        self.assertEqual(argv[argv.index("--where") + 1],
                         f" 1=1  and ({self.WHERE})  and {{partition_expression}}=toDate('2026-09-28') ")
        self.assertEqual(argv[argv.index("--partition_key") + 1], "to_days(created)")
        regex = argv[argv.index("--tables_regex") + 1]
        self.assertTrue(re.fullmatch(regex, self.TABLE), regex)
        self.assertFalse(re.fullmatch(regex, "orders"), regex)

    def test_plain_table_regex_is_unchanged(self):
        self.assertEqual(tl.exact_table_regex("order_items2"), "^order_items2$")

    def test_side_exit_code_is_the_scripts_own(self):
        stand_in_python(self.tmp.name, exit_code=3)
        rc, _ = tl.run_quick_safe_command(tl.get_mysql_checksum_command(MYSQL_HOST, "shop", "t1", "id", 10, where=None))
        self.assertEqual(rc, "3")


class TestSameHostString(unittest.TestCase):
    """FM-13.06-4: the source is identified by position, not by host string."""

    def test_equal_host_strings_still_get_a_difference_verdict(self):
        results = [("localhost", "shop.orders", MD5_A, 2), ("localhost", "shop.orders", MD5_B, 2)]
        with self.assertLogs(level="INFO") as logs:
            verdict = tl.analyze_differences(results, "localhost", ["localhost"], "shop.orders")
        self.assertEqual(verdict, tl.VERDICT_DIFFERENT)
        self.assertTrue(any("Checksum difference" in line for line in logs.output), logs.output)

    def test_run_with_equal_host_strings_logs_a_verdict(self):
        config = {"source": {"mysql": {"host": "localhost"}}, "replicas": [{"clickhouse": {"host": "localhost"}}]}
        code, logs = run_driver(lambda cmd: ("0", side_output("shop.orders", MD5_A, 2)), config=config)
        self.assertEqual(code, 0)
        self.assertTrue(any("No difference for shop.orders" in line for line in logs), logs)
        self.assertTrue(any("1 MATCH" in line for line in logs), logs)


class TestEmptyOnBothSides(unittest.TestCase):
    """FM-13.06-5: zero rows on both sides is EMPTY, never a silent match."""

    def outputs(self, cmd):
        return "0", side_output("shop.orders", MD5_EMPTY, 0)

    def test_empty_is_logged_at_info_and_exit_zero_by_default(self):
        # INFO, not WARNING: scheduled jobs fail on any WARNING line, and that
        # word is reserved for "Checksum difference" (spec 13.06 section 3.8).
        code, logs = run_driver(self.outputs)
        self.assertEqual(code, 0)
        self.assertFalse(any("No difference" in line for line in logs), logs)
        self.assertIn("INFO:root:EMPTY on both sides for shop.orders: 0 rows compared (empty table, or a filter "
                      "or --partition_date that matched nothing)", logs)
        self.assertTrue(any(line.startswith("INFO:") and "EMPTY on both sides: 1 table(s)" in line for line in logs), logs)
        self.assertFalse(any("WARNING" in line for line in logs), logs)

    def test_fail_on_empty_makes_it_non_zero(self):
        code, logs = run_driver(self.outputs, fail_on_empty=True)
        self.assertEqual(code, 1)
        self.assertTrue(any(line.startswith("ERROR:") and "EMPTY on both sides: 1 table(s)" in line for line in logs), logs)

    def test_fail_on_empty_flag_exists(self):
        with patch.object(sys, "argv", ["x", "--config_file", "/nonexistent.yaml", "--fail_on_empty",
                                        "--source_timezone", "America/Chicago"]), \
                patch.object(tl, "parse_config", side_effect=SystemExit(7)):
            with self.assertRaises(SystemExit) as raised:
                tl.main()
        self.assertEqual(raised.exception.code, 7)
        self.assertTrue(tl.args.fail_on_empty)

    def test_rows_on_one_side_only_is_a_difference(self):
        def outputs(cmd):
            return "0", (side_output("shop.orders", MD5_EMPTY, 0) if is_mysql_side(cmd) else side_output("shop.orders", MD5_A, 3))
        code, logs = run_driver(outputs)
        self.assertTrue(any("Checksum difference" in line for line in logs), logs)


class TestSideWarningsReachTheDriverLog(unittest.TestCase):
    """FM-13.06-8: coverage WARNINGs of the sides are relayed, at INFO as side
    notes without the word WARNING (spec 13.06 section 3.17). A clamp is
    relayed the same way and by default does not change the verdict
    (TestClampedValuesKeepTheVerdictUnlessOptedIn); with --fail_on_clamped the
    same clamp makes the table DIFFERENT (TestClampedValuesMakeTheVerdictDifferent)."""

    def test_side_warnings_are_logged_by_the_driver(self):
        coverage = "Not compared in table shop.orders: floating point columns ['ratio'] (pass --include_floating_point_columns ...)"
        clamp = "3 out-of-range datetime values clamped to [1900-01-01 00:00:00, 2299-12-31 23:59:59] in table shop.orders"
        def outputs(cmd):
            return "0", side_output("shop.orders", MD5_A, 2, (side_line("WARNING", coverage), side_line("WARNING", clamp)))
        code, logs = run_driver(outputs)
        self.assertEqual(code, 0)
        self.assertTrue(any(line.startswith("INFO:") and "side note" in line and coverage in line for line in logs), logs)
        self.assertTrue(any(line.startswith("INFO:") and "side note" in line and clamp in line for line in logs), logs)
        # A clamped sentinel is clamped on both sides by design, so by default the
        # matching table keeps MATCH, the clamp gets one INFO line per side, and
        # nothing is logged at WARNING (spec 11.02 section 3.4).
        self.assertEqual([line for line in logs if line.startswith("WARNING:")], [], logs)
        self.assertEqual(len([line for line in logs if line.startswith("INFO:") and "Clamped values on" in line]), 2, logs)
        self.assertTrue(any("No difference for shop.orders" in line for line in logs), logs)
        self.assertFalse(any("Mixed-zone limit for shop.orders:" in line for line in logs), logs)
        self.assertTrue(any("1 MATCH" in line for line in logs), logs)

    def test_a_skipped_floating_point_column_is_a_side_note_at_info_never_a_warning(self):
        """The line a side really prints carries the count. The scheduled job fails on any WARNING line (spec 13.06
        section 3.17), so a table whose values match must pass; the hole is named at INFO, per side and in the run
        summary (spec 11.02 section 3.9)."""
        coverage = ("Not compared in table shop.orders: 1 floating point column ['ratio'] "
                    "(pass --include_floating_point_columns to compare their text renderings)")
        def outputs(cmd):
            return "0", side_output("shop.orders", MD5_A, 2, (side_line("WARNING", coverage),))
        with patch.dict(tl.not_compared_findings, clear=True):
            code, logs = run_driver(outputs)
        self.assertEqual(code, 0)
        self.assertEqual([line for line in logs if line.startswith("WARNING:")], [], logs)
        self.assertEqual(len([line for line in logs if line.startswith("INFO:") and "side note" in line
                              and "1 floating point column ['ratio']" in line]), 2, logs)
        self.assertTrue(any(line.startswith("INFO:") and "NOT COMPARED (named" in line
                            and "shop.orders: floating point columns ['ratio']" in line for line in logs), logs)
        self.assertTrue(any("No difference for shop.orders" in line for line in logs), logs)


MYSQL_CLAMP_NOTICE =("3 out-of-range date/datetime values clamped (datetime to [1900-01-01 00:00:00, 2299-12-31 23:59:59], "
                      "date to [1000-01-01, 9999-12-31]) in table shop.orders")
CH_CLAMP_NOTICE = "2 out-of-range datetime values clamped to [1900-01-01 00:00:00, 2299-12-31 23:59:59] in table shop.orders"


class TestClampedValuesKeepTheVerdictUnlessOptedIn(unittest.TestCase):
    """An open-ended sentinel (`9999-12-31 23:59:59`) is clamped on both sides
    by design, so by default a clamp is a note, not a verdict: a matching table
    is MATCH, the clamp is one INFO line per side, and the run logs no WARNING
    (spec 11.02 section 3.4). A real difference on a table that also clamped is
    still DIFFERENT, with its WARNING."""

    def side_outputs(self, mysql_notice=None, ch_notice=None, mysql_md5=MD5_A, ch_md5=MD5_A,
                     mysql_count=5, ch_count=5):
        def outputs(cmd):
            notice = mysql_notice if is_mysql_side(cmd) else ch_notice
            extra = (side_line("WARNING", notice),) if notice else ()
            if is_mysql_side(cmd):
                return "0", side_output("shop.orders", mysql_md5, mysql_count, extra)
            return "0", side_output("shop.orders", ch_md5, ch_count, extra)
        return outputs

    def clamp_lines(self, logs):
        return [line for line in logs if "Clamped values on" in line]

    def test_a_clamp_on_matching_sides_is_a_match_with_an_info_note(self):
        code, logs = run_driver(self.side_outputs(mysql_notice=MYSQL_CLAMP_NOTICE))
        self.assertEqual(code, 0)
        self.assertTrue(any("No difference for shop.orders" in line for line in logs), logs)
        self.assertTrue(any("1 MATCH" in line for line in logs), logs)
        self.assertFalse(any("1 table(s) DIFFERENT" in line for line in logs), logs)
        self.assertEqual([line for line in logs if line.startswith("WARNING:")], [], logs)

    def test_the_info_note_names_the_host_the_count_and_the_effect(self):
        _code, logs = run_driver(self.side_outputs(mysql_notice=MYSQL_CLAMP_NOTICE, ch_notice=CH_CLAMP_NOTICE))
        notes = [line for line in self.clamp_lines(logs) if line.startswith("INFO:")]
        self.assertEqual(len(notes), 2, logs)
        self.assertTrue(any("Clamped values on db1 for shop.orders: 3 out-of-range value(s) were clamped to the "
                            "datetime bounds; hashes compared on clamped values" in line for line in notes), notes)
        self.assertTrue(any("Clamped values on ch-host for shop.orders: 2 out-of-range value(s)" in line
                            for line in notes), notes)
        self.assertFalse(any("verdict DIFFERENT" in line for line in notes), notes)

    def test_a_replica_clamp_alone_does_not_change_the_verdict(self):
        code, logs = run_driver(self.side_outputs(ch_notice=CH_CLAMP_NOTICE))
        self.assertEqual(code, 0)
        self.assertTrue(any("1 MATCH" in line for line in logs), logs)
        self.assertEqual([line for line in logs if line.startswith("WARNING:")], [], logs)

    def test_fail_on_different_still_exits_zero_for_a_clamped_match(self):
        code, logs = run_driver(self.side_outputs(mysql_notice=MYSQL_CLAMP_NOTICE), fail_on_different=True)
        self.assertEqual(code, 0, logs)
        self.assertFalse(any("failing the run" in line for line in logs), logs)

    def test_a_different_table_that_also_clamped_still_logs_the_difference_warning(self):
        """--fail_on_clamped is a verdict rule for the clamp alone; unequal
        checksums are DIFFERENT either way."""
        code, logs = run_driver(self.side_outputs(mysql_notice=MYSQL_CLAMP_NOTICE, ch_md5=MD5_B))
        self.assertEqual(code, 0)
        self.assertTrue(any(line.startswith("WARNING:") and "Checksum difference" in line for line in logs), logs)
        self.assertTrue(any("1 table(s) DIFFERENT" in line for line in logs), logs)
        self.assertFalse(any("No difference for shop.orders" in line for line in logs), logs)

    def test_a_row_count_difference_that_also_clamped_is_different(self):
        code, logs = run_driver(self.side_outputs(ch_notice=CH_CLAMP_NOTICE, ch_count=4))
        self.assertTrue(any(line.startswith("WARNING:") and "Checksum difference" in line for line in logs), logs)
        self.assertTrue(any("1 table(s) DIFFERENT" in line for line in logs), logs)

    def test_a_difference_on_a_clamped_table_fails_with_fail_on_different(self):
        code, _logs = run_driver(self.side_outputs(mysql_notice=MYSQL_CLAMP_NOTICE, ch_md5=MD5_B),
                                 fail_on_different=True)
        self.assertEqual(code, 1)

    def test_no_clamp_logs_no_clamp_line(self):
        code, logs = run_driver(self.side_outputs())
        self.assertEqual(code, 0)
        self.assertFalse(any("Clamped values" in line for line in logs), logs)

    def test_analyze_differences_keeps_a_clamped_match(self):
        with unittest.TestCase().assertLogs(level="INFO") as logs:
            clamped = [tl.SideResult(MYSQL_HOST, "shop.orders", MD5_A, 5, 1),
                       tl.SideResult(CH_HOST, "shop.orders", MD5_A, 5)]
            self.assertEqual(tl.analyze_differences(clamped, MYSQL_HOST, [CH_HOST], "shop.orders"), tl.VERDICT_MATCH)
        self.assertEqual(sum(line.startswith("WARNING:") for line in logs.output), 0, logs.output)
        self.assertTrue(any(line.startswith("INFO:") and "Clamped values on db1" in line for line in logs.output),
                        logs.output)

    def test_analyze_differences_is_still_different_when_the_hashes_differ(self):
        with unittest.TestCase().assertLogs(level="WARNING") as logs:
            differ = [tl.SideResult(MYSQL_HOST, "shop.orders", MD5_A, 5, 1),
                      tl.SideResult(CH_HOST, "shop.orders", MD5_B, 5)]
            self.assertEqual(tl.analyze_differences(differ, MYSQL_HOST, [CH_HOST], "shop.orders"), tl.VERDICT_DIFFERENT)
        self.assertTrue(any("Checksum difference" in line for line in logs.output), logs.output)

    def test_analyze_differences_is_still_different_when_the_counts_differ(self):
        differ = [tl.SideResult(MYSQL_HOST, "shop.orders", MD5_A, 5, 1),
                  tl.SideResult(CH_HOST, "shop.orders", MD5_A, 6)]
        with unittest.TestCase().assertLogs(level="WARNING"):
            self.assertEqual(tl.analyze_differences(differ, MYSQL_HOST, [CH_HOST], "shop.orders"), tl.VERDICT_DIFFERENT)

    def test_compare_slice_keeps_a_clamped_match(self):
        condition = "`id` >= 1"
        clamped = [tl.SideResult(MYSQL_HOST, "shop.orders", MD5_A, 5, 1),
                   tl.SideResult(CH_HOST, "shop.orders", MD5_A, 5)]
        with unittest.TestCase().assertLogs(level="INFO") as logs:
            self.assertEqual(tl.compare_slice(clamped, MYSQL_HOST, [CH_HOST], "shop.orders", condition),
                             tl.VERDICT_MATCH)
        self.assertEqual(sum(line.startswith("WARNING:") for line in logs.output), 0, logs.output)
        self.assertTrue(any(line.startswith("INFO:") and "Clamped values on db1" in line for line in logs.output),
                        logs.output)

    def test_compare_slice_is_still_different_when_the_hashes_differ(self):
        condition = "`id` >= 1"
        differ = [tl.SideResult(MYSQL_HOST, "shop.orders", MD5_A, 5, 1),
                  tl.SideResult(CH_HOST, "shop.orders", MD5_B, 5)]
        with unittest.TestCase().assertLogs(level="WARNING") as logs:
            self.assertEqual(tl.compare_slice(differ, MYSQL_HOST, [CH_HOST], "shop.orders", condition),
                             tl.VERDICT_DIFFERENT)
        self.assertTrue(any("Checksum difference" in line for line in logs.output), logs.output)

    def test_a_recheck_pass_logs_the_clamp_note_and_the_note_names_the_pass(self):
        clamped = [tl.SideResult(MYSQL_HOST, "shop.orders", MD5_A, 5, 1),
                   tl.SideResult(CH_HOST, "shop.orders", MD5_A, 5)]
        with unittest.TestCase().assertLogs(level="INFO") as logs:
            verdict = tl.verify_table(lambda: clamped, MYSQL_HOST, [CH_HOST], "shop.orders", 1, 0)
        self.assertEqual(verdict, tl.VERDICT_MATCH, "a clamped match is not re-checked")
        self.assertEqual(sum(line.startswith("WARNING:") for line in logs.output), 0, logs.output)
        self.assertTrue(any(line.startswith("INFO:") and "Clamped values on db1 for shop.orders: 1 out-of-range"
                            in line for line in logs.output), logs.output)

    def test_a_recheck_note_is_appended_to_the_info_line(self):
        clamped = [tl.SideResult(MYSQL_HOST, "shop.orders", MD5_A, 5, 1),
                   tl.SideResult(CH_HOST, "shop.orders", MD5_A, 5)]
        with unittest.TestCase().assertLogs(level="INFO") as logs:
            tl.analyze_differences(clamped, MYSQL_HOST, [CH_HOST], "shop.orders",
                                   recheck_note="on pass 1 of 2, checksumming again in 60 s")
        self.assertTrue(any("(on pass 1 of 2, checksumming again in 60 s)" in line for line in logs.output),
                        logs.output)


class TestClampedValuesMakeTheVerdictDifferent(unittest.TestCase):
    """--fail_on_clamped: a clamped value compares as the bound on both sides,
    so equal checksums do not prove equal rows: any clamp on any side makes the
    table DIFFERENT, never MATCH with an INFO count (spec 11.02 section 3.4,
    MySQL is the source of truth)."""

    def side_outputs(self, mysql_notice=None, ch_notice=None):
        def outputs(cmd):
            notice = mysql_notice if is_mysql_side(cmd) else ch_notice
            extra = (side_line("WARNING", notice),) if notice else ()
            return "0", side_output("shop.orders", MD5_A, 5, extra)
        return outputs

    def run_strict(self, outputs, **kwargs):
        return run_driver(outputs, fail_on_clamped=True, **kwargs)

    def test_mysql_clamp_with_equal_checksums_is_different(self):
        code, logs = self.run_strict(self.side_outputs(mysql_notice=MYSQL_CLAMP_NOTICE))
        self.assertEqual(code, 0)
        self.assertFalse(any("No difference for shop.orders" in line for line in logs), logs)
        self.assertTrue(any("1 table(s) DIFFERENT" in line for line in logs), logs)
        self.assertTrue(any(line.startswith("WARNING:") and "Clamped values on db1 for shop.orders: 3 out-of-range" in line
                            for line in logs), logs)

    def test_clickhouse_clamp_on_a_replica_is_different(self):
        code, logs = self.run_strict(self.side_outputs(ch_notice=CH_CLAMP_NOTICE))
        self.assertFalse(any("No difference for shop.orders" in line for line in logs), logs)
        self.assertTrue(any("Clamped values on ch-host for shop.orders: 2 out-of-range" in line for line in logs), logs)
        self.assertTrue(any("1 table(s) DIFFERENT" in line for line in logs), logs)

    def test_a_single_clamped_value_is_different(self):
        one = "1 out-of-range datetime values clamped to [1900-01-01 00:00:00, 2299-12-31 23:59:59] in table shop.orders"
        code, logs = self.run_strict(self.side_outputs(ch_notice=one))
        self.assertFalse(any("No difference for shop.orders" in line for line in logs), logs)
        self.assertTrue(any("1 table(s) DIFFERENT" in line for line in logs), logs)

    def test_clamp_on_both_sides_is_different(self):
        _code, logs = self.run_strict(self.side_outputs(mysql_notice=MYSQL_CLAMP_NOTICE, ch_notice=CH_CLAMP_NOTICE))
        self.assertFalse(any("No difference for shop.orders" in line for line in logs), logs)
        self.assertEqual(sum(line.startswith("WARNING:") and "Clamped values on" in line for line in logs), 2, logs)

    def test_clamp_fails_the_run_with_fail_on_different(self):
        code, _logs = self.run_strict(self.side_outputs(mysql_notice=MYSQL_CLAMP_NOTICE), fail_on_different=True)
        self.assertEqual(code, 1)

    def test_the_warning_keeps_the_strict_wording(self):
        _code, logs = self.run_strict(self.side_outputs(mysql_notice=MYSQL_CLAMP_NOTICE))
        self.assertTrue(any("so their true values are not compared; verdict DIFFERENT" in line for line in logs), logs)

    def test_no_clamp_still_matches(self):
        code, logs = self.run_strict(self.side_outputs())
        self.assertEqual(code, 0)
        self.assertTrue(any("No difference for shop.orders" in line for line in logs), logs)
        self.assertFalse(any("1 table(s) DIFFERENT" in line for line in logs), logs)
        self.assertFalse(any("Clamped values" in line for line in logs), logs)

    def test_both_side_texts_are_read_back_by_the_driver(self):
        self.assertEqual(tl.clamped_side_count(side_output("shop.orders", MD5_A, 1, (side_line("WARNING", MYSQL_CLAMP_NOTICE),))), 3)
        self.assertEqual(tl.clamped_side_count(side_output("shop.orders", MD5_A, 1, (side_line("WARNING", CH_CLAMP_NOTICE),))), 2)
        self.assertEqual(tl.clamped_side_count(side_output("shop.orders", MD5_A, 1, (side_line("INFO", CH_CLAMP_NOTICE),))), 0)
        self.assertEqual(tl.clamped_side_count(side_output("shop.orders", MD5_A, 1)), 0)

    def test_side_result_carries_the_clamp_count(self):
        output = side_output("shop.orders", MD5_A, 5, (side_line("WARNING", MYSQL_CLAMP_NOTICE),))
        result = tl.side_result(["x", "--mysql_database", "shop"], MYSQL_HOST, "orders", "0", output, 0.1)
        self.assertEqual(result, (MYSQL_HOST, "shop.orders", MD5_A, 5))
        self.assertEqual(result.clamped, 3)

    def test_analyze_differences_clamp_is_different(self):
        clamped = [tl.SideResult(MYSQL_HOST, "shop.orders", MD5_A, 5, 1), tl.SideResult(CH_HOST, "shop.orders", MD5_A, 5)]
        self.assertEqual(tl.analyze_differences(clamped, MYSQL_HOST, [CH_HOST], "shop.orders",
                                               fail_on_clamped=True), tl.VERDICT_DIFFERENT)
        clean = [tl.SideResult(MYSQL_HOST, "shop.orders", MD5_A, 5), tl.SideResult(CH_HOST, "shop.orders", MD5_A, 5)]
        self.assertEqual(tl.analyze_differences(clean, MYSQL_HOST, [CH_HOST], "shop.orders",
                                               fail_on_clamped=True), tl.VERDICT_MATCH)

    def test_plain_four_field_results_clamp_none(self):
        four = [(MYSQL_HOST, "shop.orders", MD5_A, 5), (CH_HOST, "shop.orders", MD5_A, 5)]
        self.assertEqual(tl.analyze_differences(four, MYSQL_HOST, [CH_HOST], "shop.orders",
                                               fail_on_clamped=True), tl.VERDICT_MATCH)

    def test_slice_clamp_is_different(self):
        condition = "`id` >= 1"
        clamped = [tl.SideResult(MYSQL_HOST, "shop.orders", MD5_A, 5, 1), tl.SideResult(CH_HOST, "shop.orders", MD5_A, 5)]
        self.assertEqual(tl.compare_slice(clamped, MYSQL_HOST, [CH_HOST], "shop.orders", condition,
                                         fail_on_clamped=True), tl.VERDICT_DIFFERENT)
        clean = [tl.SideResult(MYSQL_HOST, "shop.orders", MD5_A, 5), tl.SideResult(CH_HOST, "shop.orders", MD5_A, 5)]
        self.assertEqual(tl.compare_slice(clean, MYSQL_HOST, [CH_HOST], "shop.orders", condition,
                                         fail_on_clamped=True), tl.VERDICT_MATCH)

    def test_recheck_pass_logs_the_clamp_at_info_and_the_last_pass_at_warning(self):
        clamped = [tl.SideResult(MYSQL_HOST, "shop.orders", MD5_A, 5, 1), tl.SideResult(CH_HOST, "shop.orders", MD5_A, 5)]
        calls = []
        def checksum():
            calls.append(1)
            return clamped
        with unittest.TestCase().assertLogs(level="INFO") as logs:
            verdict = tl.verify_table(checksum, MYSQL_HOST, [CH_HOST], "shop.orders", 1, 0, fail_on_clamped=True)
        self.assertEqual(verdict, tl.VERDICT_DIFFERENT)
        self.assertEqual(len(calls), 2)
        self.assertEqual(sum(line.startswith("WARNING:") for line in logs.output), 1, logs.output)
        self.assertTrue(any(line.startswith("INFO:") and "Clamped values on db1" in line for line in logs.output), logs.output)

    def test_the_flag_exists_and_defaults_off(self):
        with patch.object(sys, "argv", ["top_level_table_checksum.py", "--config_file", "/nonexistent.yaml",
                                        "--source_timezone", "UTC"]), \
                patch.object(tl, "parse_config", side_effect=SystemExit(7)):
            with self.assertRaises(SystemExit):
                tl.main()
        self.assertFalse(tl.args.fail_on_clamped)

    def test_the_flag_is_accepted_on_the_command_line(self):
        with patch.object(sys, "argv", ["top_level_table_checksum.py", "--config_file", "/nonexistent.yaml",
                                        "--source_timezone", "UTC", "--fail_on_clamped"]), \
                patch.object(tl, "parse_config", side_effect=SystemExit(7)):
            with self.assertRaises(SystemExit):
                tl.main()
        self.assertTrue(tl.args.fail_on_clamped)

    def test_report_clamped_returns_true_only_in_strict_mode(self):
        results = [tl.SideResult(MYSQL_HOST, "shop.orders", MD5_A, 5, 1),
                   tl.SideResult(CH_HOST, "shop.orders", MD5_A, 5)]
        with unittest.TestCase().assertLogs(level="INFO"):
            self.assertFalse(tl.report_clamped(results, MYSQL_HOST, [CH_HOST], "shop.orders"))
        with unittest.TestCase().assertLogs(level="WARNING"):
            self.assertTrue(tl.report_clamped(results, MYSQL_HOST, [CH_HOST], "shop.orders", fail_on_clamped=True))
        self.assertFalse(tl.report_clamped([], MYSQL_HOST, [CH_HOST], "shop.orders", fail_on_clamped=True),
                         "no result clamps, so nothing is logged and nothing is reported")

    def test_side_error_line_fails_the_table_even_with_exit_zero(self):
        def outputs(cmd):
            extra = (side_line("ERROR", "Exception in table orders"),) if is_mysql_side(cmd) else ()
            return "0", side_output("shop.orders", MD5_A, 2, extra)
        code, logs = run_driver(outputs)
        self.assertEqual(code, 1)
        self.assertTrue(any(line.startswith("ERROR:") and "Exception in table orders" in line for line in logs), logs)
        self.assertTrue(any("Checksum ERROR for shop.orders" in line for line in logs), logs)
        self.assertFalse(any("No difference" in line for line in logs), logs)


def mixed_side_outputs(cmd):
    """The MySQL side reads MD5_A and the replica side MD5_B, so the table is DIFFERENT with no clamp."""
    return "0", side_output("shop.orders", MD5_A if is_mysql_side(cmd) else MD5_B, 3)


class TestMixedZoneLimitIsNamed(unittest.TestCase):
    """A table the connector wrote in another zone is DIFFERENT, and no checksum can tell that from drift.
    Each DIFFERENT table gets one INFO line that names it and the run's zone (spec 11.02 section 3.2 step 1),
    never a WARNING: the job log keeps WARNING for the difference itself, one line per table (spec 13.06
    section 3.17); a clean run gets none."""

    def mixed_zone_notes(self, verdicts, **kwargs):
        with patch.object(tl.logging, "info") as info, patch.object(tl.logging, "warning") as warn:
            code = tl.report_run_summary(verdicts, False, **kwargs)
        self.assertEqual([call for call in warn.call_args_list if "Mixed-zone limit" in call.args[0]], [])
        return code, [call.args[0] for call in info.call_args_list if "Mixed-zone limit" in call.args[0]]

    def test_a_different_table_gets_a_mixed_zone_note(self):
        code, lines = self.mixed_zone_notes({"orders": tl.VERDICT_DIFFERENT, "users": tl.VERDICT_MATCH})
        self.assertEqual(len(lines), 1, lines)
        self.assertIn("Mixed-zone limit for orders:", lines[0])
        self.assertNotIn("users", lines[0])
        self.assertEqual(code, 0)

    def test_the_note_names_the_run_zone(self):
        code, lines = self.mixed_zone_notes({"orders": tl.VERDICT_DIFFERENT}, source_zone="America/Chicago")
        self.assertEqual(len(lines), 1, lines)
        self.assertIn("America/Chicago (--source_timezone)", lines[0])
        self.assertNotIn("not given", lines[0])

    def test_each_different_table_gets_its_own_note(self):
        code, lines = self.mixed_zone_notes(
            {"a_tbl": tl.VERDICT_DIFFERENT, "b_tbl": tl.VERDICT_DIFFERENT, "c_tbl": tl.VERDICT_MATCH}, source_zone="UTC")
        self.assertEqual(len(lines), 2, lines)
        self.assertTrue(any("for a_tbl:" in line for line in lines), lines)
        self.assertTrue(any("for b_tbl:" in line for line in lines), lines)
        self.assertFalse(any("for c_tbl:" in line for line in lines), lines)

    def test_a_clean_run_gets_no_mixed_zone_note(self):
        code, lines = self.mixed_zone_notes({"users": tl.VERDICT_MATCH, "empty_t": tl.VERDICT_EMPTY})
        self.assertEqual(lines, [])
        self.assertEqual(code, 0)

    def test_the_driver_names_the_run_zone_in_the_note_at_info(self):
        code, logs = run_driver(mixed_side_outputs)
        self.assertEqual(code, 0)
        notices = [line for line in logs if "Mixed-zone limit for shop.orders:" in line]
        self.assertEqual(len(notices), 1, logs)
        self.assertTrue(notices[0].startswith("INFO:"), notices)
        self.assertIn("in UTC (--source_timezone)", notices[0])
        # The difference itself is the only WARNING of the table: one line, which fails the job scan.
        self.assertEqual(len([line for line in logs if line.startswith("WARNING:")]), 1, logs)


class TestSourceColumnSetReachesTheReplicaSide(unittest.TestCase):
    """Spec 11.02 sections 3.3 (column set) and 3.9: the driver hands the
    source table's column names to every ClickHouse side, never to the MySQL
    side. A replica-only column is out of parity scope (Invariant I6 "Parity
    scope", `specs/CONSTITUTION.md`): it is always tolerated, logged at INFO,
    and never affects the exit code, with or without
    --allow_replica_only_columns (a no-op); the data verdict is about the
    replicated columns either way."""

    REPORT = ("Replica-only columns in table shop.orders: ['name'] "
              "(present on the ClickHouse destination, absent from the source table; tolerated, not compared)")

    def run_with_replica_only_column(self, **arg_overrides):
        commands = []

        def outputs(cmd):
            commands.append(list(cmd))
            extra = () if is_mysql_side(cmd) else (side_line("INFO", self.REPORT),)
            return "0", side_output("shop.orders", MD5_A, 2, extra)
        code, logs = run_driver(outputs, source_columns=("id", "user"), **arg_overrides)
        return code, logs, commands

    def test_replica_sides_get_the_source_columns(self):
        _, _, commands = self.run_with_replica_only_column()
        mysql_cmds = [cmd for cmd in commands if is_mysql_side(cmd)]
        replica_cmds = [cmd for cmd in commands if not is_mysql_side(cmd)]
        self.assertTrue(mysql_cmds and replica_cmds, commands)
        for cmd in replica_cmds:
            self.assertEqual(json.loads(cmd[cmd.index("--source_columns") + 1]), ["id", "user"])
        for cmd in mysql_cmds:
            self.assertNotIn("--source_columns", cmd)

    def test_by_default_a_replica_only_column_is_tolerated_at_info(self):
        code, logs, _ = self.run_with_replica_only_column()
        self.assertEqual(code, 0)
        self.assertFalse(any("WARNING" in line for line in logs), logs)
        findings = [line for line in logs if line.startswith("INFO:")
                    and "side note: replica-only columns ['name'] tolerated" in line
                    and "ch-host shop.orders" in line]
        self.assertEqual(len(findings), 1, logs)
        self.assertTrue(any(line.startswith("INFO:") and "1 replica table(s) carry columns" in line
                            and "ch-host shop.orders ['name']" in line for line in logs), logs)
        # The replicated columns still get their own verdict.
        self.assertTrue(any("No difference for shop.orders" in line for line in logs), logs)
        self.assertFalse(any("Checksum difference" in line for line in logs), logs)

    def test_the_allow_flag_is_a_no_op(self):
        code, logs, _ = self.run_with_replica_only_column(allow_replica_only_columns=True)
        self.assertEqual(code, 0)
        self.assertTrue(any(line.startswith("INFO:") and "side note: replica-only columns ['name'] tolerated" in line
                            for line in logs), logs)
        self.assertFalse(any("WARNING" in line for line in logs), logs)

    def test_a_later_run_does_not_inherit_earlier_findings(self):
        self.run_with_replica_only_column()

        def clean(cmd):
            return "0", side_output("shop.orders", MD5_A, 2)
        code, logs = run_driver(clean, source_columns=("id", "user"))
        self.assertEqual(code, 0)
        self.assertFalse(any("REPLICA-ONLY" in line for line in logs), logs)

    def test_unknown_source_columns_pass_no_flag(self):
        commands = []

        def outputs(cmd):
            commands.append(list(cmd))
            return "0", side_output("shop.orders", MD5_A, 2)
        run_driver(outputs, source_columns=())
        self.assertTrue(commands)
        self.assertFalse(any("--source_columns" in cmd for cmd in commands), commands)


if __name__ == "__main__":
    unittest.main()
