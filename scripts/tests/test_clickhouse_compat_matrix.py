"""Unit tests for scripts/clickhouse_compat_matrix.py."""

from __future__ import annotations

import contextlib
import datetime as dt
import io
import json
import sys
import unittest
from pathlib import Path
from unittest import mock

SCRIPTS_DIR = Path(__file__).resolve().parents[1]
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import clickhouse_compat_matrix as ccm  # noqa: E402


class ClickHouseCompatMatrixTests(unittest.TestCase):
    def test_designated_minors_2026_12_26(self) -> None:
        result = ccm.compute_designated_minors(dt.date(2026, 12, 26))
        self.assertEqual(result, [
            {"minor": "25.3", "channel": "lts"},
            {"minor": "25.8", "channel": "lts"},
            {"minor": "26.3", "channel": "lts"},
            {"minor": "26.8", "channel": "lts"},
            {"minor": "26.10", "channel": "monthly"},
            {"minor": "26.11", "channel": "monthly"},
            {"minor": "26.12", "channel": "monthly"},
        ])

    def test_designated_minors_across_year_boundary_january(self) -> None:
        result = ccm.compute_designated_minors(dt.date(2026, 1, 15))
        self.assertEqual(result, [
            {"minor": "24.3", "channel": "lts"},
            {"minor": "24.8", "channel": "lts"},
            {"minor": "25.3", "channel": "lts"},
            {"minor": "25.8", "channel": "lts"},
            {"minor": "25.11", "channel": "monthly"},
            {"minor": "25.12", "channel": "monthly"},
            {"minor": "26.1", "channel": "monthly"},
        ])

    def test_designated_minors_across_year_boundary_february(self) -> None:
        result = ccm.compute_designated_minors(dt.date(2026, 2, 1))
        self.assertEqual(result, [
            {"minor": "24.3", "channel": "lts"},
            {"minor": "24.8", "channel": "lts"},
            {"minor": "25.3", "channel": "lts"},
            {"minor": "25.8", "channel": "lts"},
            {"minor": "25.12", "channel": "monthly"},
            {"minor": "26.1", "channel": "monthly"},
            {"minor": "26.2", "channel": "monthly"},
        ])

    def test_deduplication_when_monthly_overlaps_lts_march(self) -> None:
        # As of 2026-04-10: latest 3 months are 26.2, 26.3, 26.4; 26.3 is also LTS.
        result = ccm.compute_designated_minors(dt.date(2026, 4, 10))
        self.assertEqual(result, [
            {"minor": "24.8", "channel": "lts"},
            {"minor": "25.3", "channel": "lts"},
            {"minor": "25.8", "channel": "lts"},
            {"minor": "26.2", "channel": "monthly"},
            {"minor": "26.3", "channel": "lts"},
            {"minor": "26.4", "channel": "monthly"},
        ])

    def test_deduplication_when_monthly_overlaps_lts_august(self) -> None:
        # As of 2026-09-05: latest 3 months are 26.7, 26.8, 26.9; 26.8 is also LTS.
        result = ccm.compute_designated_minors(dt.date(2026, 9, 5))
        self.assertEqual(result, [
            {"minor": "25.3", "channel": "lts"},
            {"minor": "25.8", "channel": "lts"},
            {"minor": "26.3", "channel": "lts"},
            {"minor": "26.7", "channel": "monthly"},
            {"minor": "26.8", "channel": "lts"},
            {"minor": "26.9", "channel": "monthly"},
        ])

    def test_pick_latest_patch_tag_numeric_sorting_and_filtering(self) -> None:
        tags = [
            "25.3",
            "25.3-alpine",
            "25.3.2.39",
            "25.3.14.14",
            "25.3.14.14-alpine",
            "25.3.9.99",
            "25.30.1.1",
        ]
        self.assertEqual(ccm.pick_latest_patch_tag("25.3", tags), "25.3.14.14")
        self.assertIsNone(ccm.pick_latest_patch_tag("26.12", tags))

    def test_offline_mode_and_github_matrix_output(self) -> None:
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = ccm.main(["--as-of", "2026-12-26", "--offline", "--format", "github-matrix"])
        self.assertEqual(rc, 0)
        data = json.loads(buf.getvalue())
        self.assertIn("include", data)
        self.assertEqual(data["include"], [
            {"minor": "25.3", "tag": "25.3", "channel": "lts"},
            {"minor": "25.8", "tag": "25.8", "channel": "lts"},
            {"minor": "26.3", "tag": "26.3", "channel": "lts"},
            {"minor": "26.8", "tag": "26.8", "channel": "lts"},
            {"minor": "26.10", "tag": "26.10", "channel": "monthly"},
            {"minor": "26.11", "tag": "26.11", "channel": "monthly"},
            {"minor": "26.12", "tag": "26.12", "channel": "monthly"},
        ])

    def test_json_and_text_formats_with_explicit_versions(self) -> None:
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = ccm.main([
                "--as-of", "2026-12-26",
                "--versions", "25.3.14.14, 26.12",
                "--offline",
                "--format", "json",
            ])
        self.assertEqual(rc, 0)
        payload = json.loads(buf.getvalue())
        self.assertEqual(payload["as_of"], "2026-12-26")
        self.assertEqual(payload["versions"], [
            {"minor": "25.3", "tag": "25.3.14.14", "channel": "lts"},
            {"minor": "26.12", "tag": "26.12", "channel": "monthly"},
        ])

        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = ccm.main([
                "--as-of", "2026-12-26",
                "--versions", "25.8.1.1,26.11",
                "--offline",
                "--format", "text",
            ])
        self.assertEqual(rc, 0)
        self.assertEqual(buf.getvalue().strip().splitlines(), [
            "25.8\t25.8.1.1\tlts",
            "26.11\t26.11\tmonthly",
        ])

    def test_resolve_matrix_uses_dockerhub_mock(self) -> None:
        fake_tags = {
            "25.3": ["25.3.1.1", "25.3.14.14", "25.3.14.14-alpine"],
            "26.12": ["26.12.1.100", "26.12.2.50"],
        }
        with mock.patch.object(
            ccm,
            "fetch_dockerhub_tags",
            side_effect=lambda repo, minor, timeout=15.0: fake_tags[minor],
        ):
            entries = [
                {"minor": "25.3", "channel": "lts"},
                {"minor": "26.12", "channel": "monthly"},
            ]
            resolved = ccm.resolve_matrix(entries, offline=False)
        self.assertEqual(resolved, [
            {"minor": "25.3", "tag": "25.3.14.14", "channel": "lts"},
            {"minor": "26.12", "tag": "26.12.2.50", "channel": "monthly"},
        ])


if __name__ == "__main__":
    unittest.main()
