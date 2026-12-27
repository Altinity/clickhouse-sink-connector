"""Unit tests for scripts/clickhouse_compat_matrix.py."""

from __future__ import annotations

import datetime as dt
import json
import sys
from pathlib import Path

import pytest

SCRIPTS_DIR = Path(__file__).resolve().parents[1]
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import clickhouse_compat_matrix as ccm  # noqa: E402


def test_designated_minors_2026_12_26() -> None:
    result = ccm.compute_designated_minors(dt.date(2026, 12, 26))
    assert result == [
        {"minor": "25.3", "channel": "lts"},
        {"minor": "25.8", "channel": "lts"},
        {"minor": "26.3", "channel": "lts"},
        {"minor": "26.8", "channel": "lts"},
        {"minor": "26.10", "channel": "monthly"},
        {"minor": "26.11", "channel": "monthly"},
        {"minor": "26.12", "channel": "monthly"},
    ]


def test_designated_minors_across_year_boundary_january() -> None:
    result = ccm.compute_designated_minors(dt.date(2026, 1, 15))
    assert result == [
        {"minor": "24.3", "channel": "lts"},
        {"minor": "24.8", "channel": "lts"},
        {"minor": "25.3", "channel": "lts"},
        {"minor": "25.8", "channel": "lts"},
        {"minor": "25.11", "channel": "monthly"},
        {"minor": "25.12", "channel": "monthly"},
        {"minor": "26.1", "channel": "monthly"},
    ]


def test_designated_minors_across_year_boundary_february() -> None:
    result = ccm.compute_designated_minors(dt.date(2026, 2, 1))
    assert result == [
        {"minor": "24.3", "channel": "lts"},
        {"minor": "24.8", "channel": "lts"},
        {"minor": "25.3", "channel": "lts"},
        {"minor": "25.8", "channel": "lts"},
        {"minor": "25.12", "channel": "monthly"},
        {"minor": "26.1", "channel": "monthly"},
        {"minor": "26.2", "channel": "monthly"},
    ]


def test_deduplication_when_monthly_overlaps_lts_march() -> None:
    # As of 2026-04-10: latest 3 months are 26.2, 26.3, 26.4; 26.3 is also LTS.
    result = ccm.compute_designated_minors(dt.date(2026, 4, 10))
    assert result == [
        {"minor": "24.8", "channel": "lts"},
        {"minor": "25.3", "channel": "lts"},
        {"minor": "25.8", "channel": "lts"},
        {"minor": "26.2", "channel": "monthly"},
        {"minor": "26.3", "channel": "lts"},
        {"minor": "26.4", "channel": "monthly"},
    ]


def test_deduplication_when_monthly_overlaps_lts_august() -> None:
    # As of 2026-09-05: latest 3 months are 26.7, 26.8, 26.9; 26.8 is also LTS.
    result = ccm.compute_designated_minors(dt.date(2026, 9, 5))
    assert result == [
        {"minor": "25.3", "channel": "lts"},
        {"minor": "25.8", "channel": "lts"},
        {"minor": "26.3", "channel": "lts"},
        {"minor": "26.7", "channel": "monthly"},
        {"minor": "26.8", "channel": "lts"},
        {"minor": "26.9", "channel": "monthly"},
    ]


def test_pick_latest_patch_tag_numeric_sorting_and_filtering() -> None:
    tags = [
        "25.3",
        "25.3-alpine",
        "25.3.2.39",
        "25.3.14.14",
        "25.3.14.14-alpine",
        "25.3.9.99",
        "25.30.1.1",
    ]
    assert ccm.pick_latest_patch_tag("25.3", tags) == "25.3.14.14"
    assert ccm.pick_latest_patch_tag("26.12", tags) is None


def test_offline_mode_and_github_matrix_output(capsys: pytest.CaptureFixture[str]) -> None:
    rc = ccm.main(["--as-of", "2026-12-26", "--offline", "--format", "github-matrix"])
    assert rc == 0
    captured = capsys.readouterr()
    data = json.loads(captured.out)
    assert "include" in data
    assert data["include"] == [
        {"minor": "25.3", "tag": "25.3", "channel": "lts"},
        {"minor": "25.8", "tag": "25.8", "channel": "lts"},
        {"minor": "26.3", "tag": "26.3", "channel": "lts"},
        {"minor": "26.8", "tag": "26.8", "channel": "lts"},
        {"minor": "26.10", "tag": "26.10", "channel": "monthly"},
        {"minor": "26.11", "tag": "26.11", "channel": "monthly"},
        {"minor": "26.12", "tag": "26.12", "channel": "monthly"},
    ]


def test_json_and_text_formats_with_explicit_versions(capsys: pytest.CaptureFixture[str]) -> None:
    rc = ccm.main([
        "--as-of", "2026-12-26",
        "--versions", "25.3.14.14, 26.12",
        "--offline",
        "--format", "json",
    ])
    assert rc == 0
    payload = json.loads(capsys.readouterr().out)
    assert payload["as_of"] == "2026-12-26"
    assert payload["versions"] == [
        {"minor": "25.3", "tag": "25.3.14.14", "channel": "lts"},
        {"minor": "26.12", "tag": "26.12", "channel": "monthly"},
    ]

    rc = ccm.main([
        "--as-of", "2026-12-26",
        "--versions", "25.8.1.1,26.11",
        "--offline",
        "--format", "text",
    ])
    assert rc == 0
    assert capsys.readouterr().out.strip().splitlines() == [
        "25.8\t25.8.1.1\tlts",
        "26.11\t26.11\tmonthly",
    ]


def test_resolve_matrix_uses_dockerhub_mock(monkeypatch: pytest.MonkeyPatch) -> None:
    fake_tags = {
        "25.3": ["25.3.1.1", "25.3.14.14", "25.3.14.14-alpine"],
        "26.12": ["26.12.1.100", "26.12.2.50"],
    }
    monkeypatch.setattr(
        ccm,
        "fetch_dockerhub_tags",
        lambda repo, minor, timeout=15.0: fake_tags[minor],
    )
    entries = [
        {"minor": "25.3", "channel": "lts"},
        {"minor": "26.12", "channel": "monthly"},
    ]
    resolved = ccm.resolve_matrix(entries, offline=False)
    assert resolved == [
        {"minor": "25.3", "tag": "25.3.14.14", "channel": "lts"},
        {"minor": "26.12", "tag": "26.12.2.50", "channel": "monthly"},
    ]
