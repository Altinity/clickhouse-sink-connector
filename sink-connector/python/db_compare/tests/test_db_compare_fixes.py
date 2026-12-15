"""Regression tests for the checksum tools (spec 11.02).

Every test here fails on the code before the fix it guards; each class names the
behaviour the unfixed code had. No test opens a connection: the database layer
is stubbed, and the one test that needs a compiled statement uses SQLAlchemy's
own text() so the bind-parameter rewrite is exercised for real.
"""
import argparse
import os
import re
import sys
import unittest
from unittest import mock

sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..")))

from sqlalchemy import text  # noqa: E402
from sqlalchemy.dialects.mysql import pymysql as pymysql_dialect  # noqa: E402

from ch_sink_tools.db.checksum_common import (  # noqa: E402
    DATETIME_MAX, DATETIME_MIN, saturation_floor,
)
from ch_sink_tools.db_compare import clickhouse_table_checksum as ch  # noqa: E402
from ch_sink_tools.db_compare import clickhouse_table_count as ch_count  # noqa: E402
from ch_sink_tools.db_compare import mysql_table_checksum as my  # noqa: E402
from ch_sink_tools.db_compare import postgres_table_checksum as pg  # noqa: E402


def mysql_options(**overrides):
    values = dict(
        min_date_value="1900-01-01", max_date_value="2299-12-31",
        min_datetime_value=DATETIME_MIN, max_datetime_value=DATETIME_MAX,
        source_timezone="UTC",
    )
    values.update(overrides)
    return argparse.Namespace(**values)


def mysql_column(name, data_type, nullable="NO", column_type=None):
    """One information_schema.columns row as build_mysql_row_expression reads it."""
    return {"column_name": name, "data_type": data_type,
            "column_type": column_type if column_type is not None else data_type,
            "is_nullable": nullable, "collation": None, "datetime_precision": None}


class TestJsonExpressionSurvivesSQLAlchemyText(unittest.TestCase):
    r"""The JSON expression reaches MySQL through ``text()`` byte-for-byte.

    Every statement the MySQL side runs is executed as SQLAlchemy ``text()``
    (``ch_sink_tools/db/mysql.py``). A token the compiler's bind-parameter
    pattern matches is rendered as a parameter marker, and pymysql then
    substitutes with ``query % args`` -- so an unmatched ``%`` form in the
    statement raises ``KeyError`` before the server ever sees it.

    SQLAlchemy 2.0.54 (``sql/compiler.py:258``) widened that pattern to
    ``(?<![:\w\$\x5c]):([\w\$]+)(?![:\w\$])``: ``$`` is now part of the bind
    name, so a literal ``'":$1'`` is a bind parameter named ``$1``. The
    replacement therefore has to separate the colon from the group reference,
    ``CONCAT('":', '$1')``, which no version of the pattern can match (1.4 and
    2.1.x keep ``$`` out of the name class). MySQL evaluates ``CONCAT`` to the
    same literal ``'":$1'``, so the checksum the server computes is unchanged.

    ``test_the_bind_pattern_of_2_0_54_matches_the_old_literal_and_not_the_fix``
    pins both directions against the 2.0.54 pattern itself, so the fix cannot
    regress on a machine whose installed SQLAlchemy still has the narrower
    pattern (which would make the compile assertions vacuous).
    """

    # SQLAlchemy 2.0.54 sql/compiler.py:258, quoted so the check bites whatever
    # version runs pytest.
    BIND_PARAMS_2_0_54 = re.compile(r"(?<![:\w\$\x5c]):([\w\$]+)(?![:\w\$])")

    def setUp(self):
        self.expression = my.mysql_column_expression(
            mysql_column("payload", "json", nullable="YES"), mysql_options(), "raw", None)

    def test_the_replacement_is_a_concat_so_the_colon_cannot_be_a_bind_name(self):
        self.assertIn(r"""CONCAT('":', '$1')""", self.expression)
        self.assertNotIn(r"""'":$1'""", self.expression)

    def test_the_bind_pattern_of_2_0_54_matches_the_old_literal_and_not_the_fix(self):
        # The mutation check: the pre-fix literal IS a bind parameter to 2.0.54,
        # and the fixed expression is not. Both halves matter -- the first proves
        # the test bites, the second proves the fix holds.
        old_statement = r"""select regexp_replace(x, 'a', '":$1') from t"""
        self.assertEqual(self.BIND_PARAMS_2_0_54.findall(old_statement), ["$1"])
        self.assertEqual(self.BIND_PARAMS_2_0_54.findall("select " + self.expression + " from t"), [])

    def test_text_rewrites_no_part_of_the_expression(self):
        statement = "select " + self.expression + " from t"
        compiled = text(statement).compile(dialect=pymysql_dialect.dialect())
        # A bind parameter would show up as params and as a '%(...)s' marker in
        # the rendered text; the fixed expression has neither.
        self.assertEqual(compiled.params, {})
        self.assertEqual(str(compiled), statement)
        self.assertNotIn("%($1)s", str(compiled))

    def test_pymysql_percent_substitution_does_not_raise(self):
        statement = text("select " + self.expression + " from t")
        compiled = str(statement.compile(dialect=pymysql_dialect.dialect()))
        # pymysql renders the statement with '%' when it is handed no parameters.
        self.assertIsInstance(compiled % {}, str)

    def test_the_rewrite_fires_on_a_colon_word_token_so_the_assertion_bites(self):
        # Mutation check for test_text_rewrites_no_part_of_the_expression: a
        # ':' followed by a word character IS a bind parameter to text(), which
        # is why no SQL literal may carry a bare ':name' or ':$1' token.
        colon_word = "select regexp_replace(x, 'a', ':group')"
        compiled = str(text(colon_word).compile(dialect=pymysql_dialect.dialect()))
        self.assertNotEqual(compiled, colon_word)
        self.assertNotIn(":group", compiled)


class TestPartitionPredicateUsesPartitionId(unittest.TestCase):
    """The per-partition count filters on _partition_id, never on system.parts.partition.

    ``system.parts.partition`` is a display string (raw ``a'b`` for a String key,
    ``(202603,'a\\'b')`` for a composite one), so emitting it as an expression is a
    syntax error; ``partition_id`` is the id ClickHouse derives from the value.
    """

    def test_numeric_id_is_a_quoted_string_literal(self):
        sql = ch_count.build_count_sql("db1", "t1", None, "", False, partition_id="202609")
        self.assertEqual(sql, "select count(*) cnt from \"db1\".\"t1\" final where 1=1 and _partition_id = '202609'")

    def test_a_quote_in_the_id_is_escaped_not_emitted_raw(self):
        sql = ch_count.build_count_sql("db1", "t1", None, "", False, partition_id="a'b")
        self.assertEqual(sql, "select count(*) cnt from \"db1\".\"t1\" final where 1=1 and _partition_id = 'a\\'b'")

    def test_where_and_sign_and_setting_follow_the_partition_predicate(self):
        sql = ch_count.build_count_sql("db1", "t1", "x > 0", "_sign", True, partition_id="202609")
        self.assertEqual(sql, "select count(*) cnt from \"db1\".\"t1\" final where 1=1 and _partition_id = '202609'"
                              " and (x > 0) and _sign > 0 settings do_not_merge_across_partitions_select_final=1")

    def test_no_partition_id_means_no_predicate(self):
        sql = ch_count.build_count_sql("db1", "t1", None, "", False)
        self.assertNotIn("_partition_id", sql)
        self.assertEqual(sql, "select count(*) cnt from \"db1\".\"t1\" final where 1=1")


class TestSaturationFloorOnlySaturatesAnEndOfDayBound(unittest.TestCase):
    """A mid-day --max_datetime_value collapsed a whole day to one value."""

    def test_default_end_of_day_bound_saturates_to_the_start_of_its_day(self):
        floor = saturation_floor((DATETIME_MIN, DATETIME_MAX), "UTC")
        self.assertEqual(floor, "2299-12-31 00:00:00.000000")

    def test_a_mid_day_bound_is_not_saturated(self):
        bounds = (DATETIME_MIN, "2024-06-01 12:00:00.000000")
        self.assertIsNone(saturation_floor(bounds, "UTC"))

    def test_a_mid_day_bound_does_not_collapse_earlier_values(self):
        # Mutation check: with the saturating floor the two values below render
        # as the bound and hash identically.
        bounds = (DATETIME_MIN, "2024-06-01 12:00:00.000000")
        floor = saturation_floor(bounds, "UTC")
        early = my.clamp_datetime_expression("'2024-06-01 01:00:00.000000'", bounds[0], bounds[1], "mysql", floor)
        late = my.clamp_datetime_expression("'2024-06-01 11:00:00.000000'", bounds[0], bounds[1], "mysql", floor)
        self.assertNotEqual(early, late)
        self.assertIn("2024-06-01 01:00:00.000000", early)
        self.assertIn("2024-06-01 11:00:00.000000", late)

    def test_an_end_of_day_user_bound_still_saturates(self):
        bounds = (DATETIME_MIN, "2024-06-01 23:59:59.000000")
        self.assertEqual(saturation_floor(bounds, "UTC"), "2024-06-01 00:00:00.000000")


class TestEveryPieceIsNullGuarded(unittest.TestCase):
    """A NULL piece dropped out of concat_ws and shifted the later columns, and a
    NULL row hash was counted by count(*) but skipped by sum().
    """

    def test_a_not_null_column_is_wrapped_too(self):
        (select, nullables, *_rest) = my.build_mysql_row_expression(
            [mysql_column("id", "int", nullable="NO")], mysql_options(), "raw", [], False, False)
        self.assertIn("ifnull(`id`,'')", select)
        self.assertEqual(nullables, [])

    def test_the_nullability_bitmap_suffix_is_wrapped(self):
        (select, *_rest) = my.build_mysql_row_expression(
            [mysql_column("id", "int", nullable="NO")], mysql_options(), "raw", [], False, False)
        self.assertIn("concat(ISNULL(`id`))", select)

    def test_null_and_empty_string_stay_distinct(self):
        # A NULL piece renders as '' but its flag is 1, so the two rows differ.
        (select, *_rest) = my.build_mysql_row_expression(
            [mysql_column("name", "varchar", nullable="YES")], mysql_options(), "raw", [], False, False)
        self.assertIn("ISNULL(`name`)", select)
        self.assertIn("ifnull(`name`,'')", select)


class TestTier2NeverHashesTheStringNone(unittest.TestCase):
    """hash_columns fell back to [pk_col], i.e. [None], for a keyless table."""

    def test_a_missing_primary_key_raises_instead_of_hashing_none(self):
        with self.assertRaises(ValueError):
            pg.build_tier2_chunk_query("t1", "public", None, None, None)

    def test_a_key_column_still_hashes_that_column(self):
        sql = pg.build_tier2_chunk_query("t1", "public", "id", None, None)
        self.assertIn('"id"::text', sql)
        self.assertNotIn('"None"', sql)


class TestEngineSupportsFinal(unittest.TestCase):
    """FINAL is legal only on the MergeTree modes MergeTreeData::supportsFinal() lists.

    ClickHouse 24.8 ``src/Storages/MergeTree/MergeTreeData.cpp:533-541`` returns true
    for the Collapsing, Summing, Aggregating, Replacing, Graphite and
    VersionedCollapsing modes. Plain ``MergeTree`` and ``ReplicatedMergeTree`` are
    mode Ordinary there, so ``FINAL`` on them is
    ``Code: 181 ILLEGAL_FINAL`` (``src/Interpreters/InterpreterSelectQuery.cpp:950-955``).
    """

    SUPPORTED = [
        "ReplacingMergeTree(_version, is_deleted)",
        "ReplacingMergeTree(_version) ORDER BY id",
        "ReplicatedReplacingMergeTree('/clickhouse/tables/{shard}/t', '{replica}', _version, is_deleted) ORDER BY id",
        "SharedReplacingMergeTree(_version) ORDER BY id",
        "CollapsingMergeTree(_sign) ORDER BY id",
        "ReplicatedCollapsingMergeTree('/clickhouse/tables/{shard}/t', '{replica}', _sign) ORDER BY id",
        "SharedCollapsingMergeTree(_sign) ORDER BY id",
        "VersionedCollapsingMergeTree(_sign, _version) ORDER BY id",
        "ReplicatedVersionedCollapsingMergeTree('/clickhouse/tables/{shard}/t', '{replica}', _sign, _version)",
        "AggregatingMergeTree",
        "AggregatingMergeTree() ORDER BY id",
        "ReplicatedAggregatingMergeTree('/clickhouse/tables/{shard}/t', '{replica}') ORDER BY id",
        "SummingMergeTree",
        "SummingMergeTree((total)) ORDER BY id",
        "SharedSummingMergeTree ORDER BY id",
        "GraphiteMergeTree('graphite_rollup')",
        "ReplicatedGraphiteMergeTree('/clickhouse/tables/{shard}/t', '{replica}', 'rollup')",
    ]

    UNSUPPORTED = [
        "MergeTree",
        "MergeTree ORDER BY id",
        "MergeTree PARTITION BY toYYYYMM(d) ORDER BY id SETTINGS index_granularity = 8192",
        "ReplicatedMergeTree('/clickhouse/tables/{shard}/t', '{replica}') ORDER BY id",
        "ReplicatedMergeTree",
        "SharedMergeTree ORDER BY id",
        "Memory",
        "Log",
        "TinyLog",
        "StripeLog",
        "Distributed('cluster', 'db', 't')",
        "View",
        "",
    ]

    def test_every_engine_that_supports_final_is_recognised(self):
        for engine_full in self.SUPPORTED:
            with self.subTest(engine_full=engine_full):
                self.assertTrue(ch.engine_supports_final(engine_full), engine_full)

    def test_plain_merge_tree_is_not_taken_for_a_final_capable_engine(self):
        for engine_full in self.UNSUPPORTED:
            with self.subTest(engine_full=engine_full):
                self.assertFalse(ch.engine_supports_final(engine_full), engine_full)

    def test_an_engine_name_with_a_suffix_is_not_taken_for_its_prefix(self):
        self.assertFalse(ch.engine_supports_final("ReplacingMergeTreeBackup ORDER BY id"))
        self.assertFalse(ch.engine_supports_final("CollapsingMergeTreeArchive"))

    def test_the_name_is_read_without_regard_to_case_or_leading_space(self):
        self.assertTrue(ch.engine_supports_final("  replacingmergetree(_version) ORDER BY id"))
        self.assertTrue(ch.engine_supports_final("\tREPLACINGMERGETREE ORDER BY id"))

    def test_a_non_string_engine_and_none_answer_false(self):
        # engine_full_of() returns '' when the catalog has no row for the table, and a
        # View has no engine at all; neither may turn into an exception.
        for value in (None, 0, b"ReplacingMergeTree(_version)"):
            with self.subTest(value=value):
                self.assertFalse(ch.engine_supports_final(value))


class TestCountSqlIsGatedOnEngineSupport(unittest.TestCase):
    """clickhouse_table_count emits FINAL and the per-partition setting only where legal."""

    def test_a_plain_merge_tree_is_counted_without_final_or_the_setting(self):
        sql = ch_count.build_count_sql("db1", "t", None, "", False, supports_final=False)
        self.assertEqual(sql, 'select count(*) cnt from "db1"."t" where 1=1')

    def test_a_plain_merge_tree_gets_no_setting_even_when_the_partition_key_is_within_the_sorting_key(self):
        sql = ch_count.build_count_sql("db1", "t", None, "", True, supports_final=False)
        self.assertNotIn("final", sql)
        self.assertNotIn("do_not_merge_across_partitions_select_final", sql)

    def test_a_replacing_engine_keeps_final_and_gains_the_setting(self):
        sql = ch_count.build_count_sql("db1", "t", None, "", True, supports_final=True)
        self.assertEqual(sql, 'select count(*) cnt from "db1"."t" final where 1=1'
                              ' settings do_not_merge_across_partitions_select_final=1')

    def test_count_falls_back_to_the_query_that_runs_on_any_engine(self):
        """The whole statement, with every optional clause, in both states."""
        plain = ch_count.build_count_sql("db1", "t", "x > 0", "_sign", False, partition_id="202609", supports_final=False)
        self.assertEqual(plain, 'select count(*) cnt from "db1"."t" where 1=1 and _partition_id = \'202609\''
                                ' and (x > 0) and _sign > 0')
        replacing = ch_count.build_count_sql("db1", "t", "x > 0", "_sign", False, partition_id="202609", supports_final=True)
        self.assertEqual(replacing, 'select count(*) cnt from "db1"."t" final where 1=1 and _partition_id = \'202609\''
                                    ' and (x > 0) and _sign > 0')

    def count(self, engine_full, columns, **overrides):
        """The count statement calculate_table_count builds for ``engine_full``."""
        values = dict(clickhouse_database="db1", ignore_tables_regex=None, include_partitions_regex=None,
                      where=None, sign_column="")
        values.update(overrides)
        ch_count.args = argparse.Namespace(**values)
        executed = []

        def execute_sql(conn, sql):
            executed.append(sql)
            if "engine_full" in sql:
                return ([(engine_full,)], 1)
            if "from system.columns" in sql:
                return (columns, len(columns))
            return ([(7,)], 1)

        with mock.patch.object(ch_count, "get_connection", return_value=mock.MagicMock()), \
                mock.patch.object(ch_count, "execute_sql", side_effect=execute_sql), \
                self.assertLogs(level="INFO"):
            ch_count.calculate_table_count("t", "u", "p")
        return [sql for sql in executed if sql.startswith("select count(*)")][0]

    def test_a_plain_merge_tree_counts_in_the_full_run(self):
        sql = self.count("MergeTree ORDER BY id", [])
        self.assertNotIn(" final ", sql)
        self.assertNotIn("do_not_merge_across_partitions_select_final", sql)

    def test_a_replacing_table_still_reads_final_in_the_full_run(self):
        self.assertIn(" final where 1=1", self.count("ReplacingMergeTree(_version, is_deleted) ORDER BY id", []))

    def test_a_plain_merge_tree_does_not_even_read_the_partition_key_catalog(self):
        # The setting would be dropped anyway, so its system.columns read is skipped.
        executed = []
        ch_count.args = argparse.Namespace(clickhouse_database="db1", ignore_tables_regex=None,
                                           include_partitions_regex=None, where=None, sign_column="")

        def execute_sql(conn, sql):
            executed.append(sql)
            if "engine_full" in sql:
                return ([("MergeTree ORDER BY id",)], 1)
            return ([(7,)], 1)

        with mock.patch.object(ch_count, "get_connection", return_value=mock.MagicMock()), \
                mock.patch.object(ch_count, "execute_sql", side_effect=execute_sql), \
                self.assertLogs(level="INFO"):
            ch_count.calculate_table_count("t", "u", "p")
        self.assertFalse(any("from system.columns" in sql for sql in executed), executed)

    def test_a_replicated_merge_tree_with_parameters_counts_in_the_full_run(self):
        engine = "ReplicatedMergeTree('/clickhouse/tables/{shard}/t', '{replica}') ORDER BY id"
        self.assertNotIn(" final ", self.count(engine, []))

    def test_an_unreadable_engine_falls_back_to_counting_without_final(self):
        for engine_full in ("", "View"):
            with self.subTest(engine_full=engine_full):
                self.assertNotIn(" final ", self.count(engine_full, []))


class TestChecksumSqlIsGatedOnEngineSupport(unittest.TestCase):
    """clickhouse_table_checksum gates both the FINAL reads and the setting."""

    def setUp(self):
        ch.args = argparse.Namespace(clickhouse_database="db1", debug_limit=None,
                                     max_memory_usage=None, debug_output=False)

    def statements(self, supports_final, final_per_partition=False, sign_column=""):
        return ch.select_table_statements("t1", "select_expr", "select_expr", "", "", "1=1",
                                          "0", final_per_partition, sign_column, supports_final)

    def test_a_plain_merge_tree_is_checksummed_without_final(self):
        aggregate = self.statements(supports_final=False)[0]
        self.assertIn("from \"db1\".\"t1\" where 1=1", aggregate)
        self.assertNotIn(" final ", aggregate)
        self.assertNotIn("do_not_merge_across_partitions_select_final", aggregate)

    def test_a_replacing_engine_keeps_final(self):
        aggregate = self.statements(supports_final=True)[0]
        self.assertIn("from \"db1\".\"t1\" final where 1=1", aggregate)

    def test_the_setting_follows_final_and_both_are_dropped_together(self):
        legal = self.statements(supports_final=True, final_per_partition=True)[0]
        self.assertIn(" final where", legal)
        self.assertIn(" settings do_not_merge_across_partitions_select_final=1", legal)
        illegal = self.statements(supports_final=False, final_per_partition=True)[0]
        self.assertNotIn(" final ", illegal)
        self.assertNotIn("do_not_merge_across_partitions_select_final", illegal)

    def test_the_debug_per_row_statement_is_gated_the_same_way(self):
        ch.args.debug_output = True
        with_final = self.statements(supports_final=True)
        self.assertEqual(len(with_final), 2)
        for statement in with_final:
            self.assertIn(" final ", statement)
        plain = self.statements(supports_final=False)
        self.assertEqual(len(plain), 2)
        for statement in plain:
            self.assertNotIn(" final ", statement)
            self.assertNotIn("do_not_merge_across_partitions_select_final", statement)

    def test_max_memory_usage_survives_without_final(self):
        ch.args.max_memory_usage = "123"
        statement = self.statements(supports_final=False, final_per_partition=True)[0]
        self.assertIn(" settings max_memory_usage = 123", statement)
        self.assertNotIn("settings ,", statement)

    def checksum_statements(self, engine_full):
        """The aggregate statement calculate_checksum issues for ``engine_full``."""
        # The real parser, so every option the row expression reads is present and
        # carries the value a standalone run would use.
        ch.args = ch.build_argument_parser().parse_args(
            ["--clickhouse_host", "h", "--clickhouse_database", "db1", "--tables_regex", ".", "--source_timezone", "UTC"])
        executed = []

        def execute_sql(conn, sql):
            executed.append(sql)
            lowered = sql.lower()
            if "engine_full" in lowered:
                return ([(engine_full,)], 1)
            if "is_in_primary_key" in lowered:
                return ([("id",)], 1)
            if "from system.columns" in lowered:
                return ([("id", "Int32", 0, None, 0, 0), ("name", "String", 0, None, 0, 0)], 2)
            if "partition_key" in lowered:
                return ([("",)], 1)
            return ([(1, 0, 0, 0, 0, 0, 0)], 1)

        # compute_checksum is NOT patched: the statement it issues is what this
        # class is about, and it reaches the stub through execute_sql. Patching
        # it would capture nothing, so every unpacking assertion below would
        # raise on an empty list instead of checking the SQL.
        with mock.patch.object(ch, "get_connection", return_value=mock.MagicMock()), \
                mock.patch.object(ch, "execute_sql", side_effect=execute_sql), \
                self.assertLogs(level="INFO"):
            ch.calculate_checksum("t1", "u", "p", None, None)
        return [sql for sql in executed if 'count(*) as "cnt"' in sql.lower()]

    def test_a_plain_merge_tree_checksums_in_the_full_run(self):
        (aggregate,) = self.checksum_statements("MergeTree ORDER BY id")
        self.assertNotIn(" final ", aggregate)

    def test_a_replacing_table_still_checksums_final_in_the_full_run(self):
        (aggregate,) = self.checksum_statements("ReplacingMergeTree(_version, is_deleted) ORDER BY id")
        self.assertIn(" final where", aggregate)

    def test_a_parameterised_replicated_merge_tree_checksums_without_final(self):
        (aggregate,) = self.checksum_statements(
            "ReplicatedMergeTree('/clickhouse/tables/{shard}/t1', '{replica}') ORDER BY id")
        self.assertNotIn(" final ", aggregate)

    def test_a_parameterised_replicated_replacing_engine_checksums_final(self):
        (aggregate,) = self.checksum_statements(
            "ReplicatedReplacingMergeTree('/clickhouse/tables/{shard}/t1', '{replica}', _version, is_deleted) ORDER BY id")
        self.assertIn(" final where", aggregate)



if __name__ == "__main__":
    unittest.main()
