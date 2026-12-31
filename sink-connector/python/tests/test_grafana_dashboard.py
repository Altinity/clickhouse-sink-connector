"""
Grafana dashboard checks: time-series panels must use the timeseries panel type
so horizontal drag-to-zoom and readable time axes work across multi-hour/day
ranges, rate/lag/memory panels must declare explicit units, and timepicker
presets must be populated.
"""

import json
import pathlib

REPO_ROOT = pathlib.Path(__file__).resolve().parents[3]
DASHBOARDS = (
    REPO_ROOT / "sink-connector-lightweight" / "docker" / "config" / "grafana" / "config" / "altinity_sink_connector.json",
    REPO_ROOT / "sink-connector" / "docker" / "grafana" / "config" / "altinity_sink_connector.json",
)
TIMESERIES_PANEL_IDS = {10, 14, 16, 18, 24, 46, 64}
BARCHART_ONLY_OPTIONS = {"barRadius", "barWidth", "groupWidth", "xField", "xTickLabelSpacing", "showValue"}
EXPECTED_UNITS = {
    8: "ops",
    10: "ops",
    14: "s",
    16: "s",
    18: "decmbytes",
    24: "decmbytes",
    60: "s",
}


def _load(path: pathlib.Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def _panels_by_id(dashboard: dict) -> dict:
    return {panel["id"]: panel for panel in dashboard["panels"] if "id" in panel}


def test_time_series_panels_use_timeseries_type_for_zoom():
    for path in DASHBOARDS:
        panels = _panels_by_id(_load(path))
        for pid in sorted(TIMESERIES_PANEL_IDS):
            panel = panels[pid]
            assert panel["type"] == "timeseries", f"{path.name} panel {pid} must be timeseries"
            stale_opts = BARCHART_ONLY_OPTIONS.intersection(panel.get("options") or {})
            assert not stale_opts, f"{path.name} panel {pid} retains barchart options: {sorted(stale_opts)}"
            custom = panel["fieldConfig"]["defaults"]["custom"]
            assert custom["drawStyle"] in {"line", "bars"}, f"{path.name} panel {pid} missing drawStyle"
            for target in panel.get("targets") or []:
                assert target.get("instant") is not True, f"{path.name} panel {pid} uses instant query"
                is_range = target.get("range") is True
                is_ch_ts = target.get("format") == "time_series"
                assert is_range or is_ch_ts, f"{path.name} panel {pid} target is not a time-series query"


def test_rate_lag_uptime_and_memory_panels_declare_units():
    for path in DASHBOARDS:
        panels = _panels_by_id(_load(path))
        for pid, expected in sorted(EXPECTED_UNITS.items()):
            defaults = panels[pid]["fieldConfig"]["defaults"]
            assert defaults.get("unit") == expected, (
                f"{path.name} panel {pid} unit must be {expected!r}, got {defaults.get('unit')!r}"
            )
        for pid in (8, 10):
            expr = panels[pid]["targets"][0]["expr"]
            assert expr.startswith("rate("), f"{path.name} panel {pid} expected rate() query, got {expr!r}"


def test_timepicker_defines_zoom_presets_and_refresh_intervals():
    for path in DASHBOARDS:
        timepicker = _load(path).get("timepicker") or {}
        assert timepicker.get("time_options"), f"{path.name} missing timepicker.time_options"
        assert timepicker.get("refresh_intervals"), f"{path.name} missing timepicker.refresh_intervals"
