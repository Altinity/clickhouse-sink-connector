# spec-for: scripts/clickhouse_compat_matrix.py::compute_designated_minors
# spec-for: scripts/clickhouse_compat_matrix.py::pick_latest_patch_tag
# spec-for: scripts/clickhouse_compat_matrix.py::parse_explicit_versions
# Request: ClickHouse version compatibility matrix resolver (24-month LTS .3/.8 + 3-month monthly, deduplicated, ascending, LTS wins on overlap).

from __future__ import annotations

import datetime as dt
import sys
from pathlib import Path

from hypothesis import given, settings
from hypothesis import strategies as st

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from scripts import clickhouse_compat_matrix as mod


def _parse_minor_tuple(minor: str) -> tuple[int, int]:
    year_s, month_s = minor.split(".")
    return int(year_s), int(month_s)


def _minor_str(year: int, month: int) -> str:
    return f"{year % 100}.{month}"


@settings(derandomize=True, database=None, deadline=None, max_examples=50)
@given(
    as_of=st.dates(min_value=dt.date(2002, 1, 1), max_value=dt.date(2099, 12, 31)),
)
def test_compute_designated_minors_invariants(as_of: dt.date) -> None:
    entries = mod.compute_designated_minors(as_of)

    # Total count is between 5 and 7:
    # 24 calendar months always contain exactly 4 LTS months (.3 and .8).
    # 3 consecutive calendar months contain 0, 1, or 2 LTS months (actually 0 or 1),
    # adding 1, 2, or 3 distinct monthly entries => total 5..7.
    assert 5 <= len(entries) <= 7

    minors = [e["minor"] for e in entries]
    tuples = [_parse_minor_tuple(m) for m in minors]

    # Strictly ascending (year, month) and no duplicate minors.
    assert tuples == sorted(tuples)
    assert len(set(minors)) == len(minors)

    by_minor = {e["minor"]: e["channel"] for e in entries}

    ref_idx = mod.ym_index(as_of.year, as_of.month)

    # Every .3/.8 in the 24-month window is included with channel == "lts" (LTS wins on overlap).
    for idx in range(ref_idx - (mod.LTS_WINDOW_MONTHS - 1), ref_idx + 1):
        year, month = mod.from_ym_index(idx)
        minor = _minor_str(year, month)
        if month in mod.LTS_MONTHS:
            assert minor in by_minor
            assert by_minor[minor] == "lts"

    # Every month in the 3-month window is included.
    for idx in range(ref_idx - (mod.MONTHLY_WINDOW_MONTHS - 1), ref_idx + 1):
        year, month = mod.from_ym_index(idx)
        minor = _minor_str(year, month)
        assert minor in by_minor

    # Non-.3/.8 entries have channel == "monthly", and .3/.8 entries have channel == "lts".
    for entry in entries:
        _, month = _parse_minor_tuple(entry["minor"])
        if month in mod.LTS_MONTHS:
            assert entry["channel"] == "lts"
        else:
            assert entry["channel"] == "monthly"


_MINOR_ST = st.tuples(
    st.integers(min_value=20, max_value=30),
    st.integers(min_value=1, max_value=12),
).map(lambda ym: f"{ym[0]}.{ym[1]}")

_SUFFIX_ST = st.sampled_from(["-alpine", "-slim", "-ubi", "-rc1", "alpha"])


@st.composite
def _minor_and_tags(draw: st.DrawFn) -> tuple[str, list[str]]:
    minor = draw(_MINOR_ST)
    other_minor = draw(_MINOR_ST)
    patch = st.integers(min_value=0, max_value=99)
    build = st.integers(min_value=0, max_value=9999)

    numeric_match = st.builds(lambda p, b: f"{minor}.{p}.{b}", patch, build)
    numeric_3part = st.builds(lambda p: f"{minor}.{p}", patch)
    suffixed_match = st.builds(
        lambda p, b, s: f"{minor}.{p}.{b}{s}", patch, build, _SUFFIX_ST
    )
    other_tag = st.builds(lambda p, b: f"{other_minor}.{p}.{b}", patch, build)
    bare_minor = st.just(minor)
    noise = st.sampled_from(["latest", "head", f"{minor}-alpine", f"{minor}.", ""])

    tags = draw(
        st.lists(
            st.one_of(
                numeric_match,
                numeric_3part,
                suffixed_match,
                other_tag,
                bare_minor,
                noise,
            ),
            max_size=25,
        )
    )
    return minor, tags


@settings(derandomize=True, database=None, deadline=None, max_examples=50)
@given(data=_minor_and_tags())
def test_pick_latest_patch_tag_invariants(data: tuple[str, list[str]]) -> None:
    minor, tags = data
    prefix = f"{minor}."
    valid_numeric = [
        t for t in tags if t.startswith(prefix) and mod.NUMERIC_TAG_RE.match(t)
    ]

    picked = mod.pick_latest_patch_tag(minor, tags)

    if not valid_numeric:
        assert picked is None
    else:
        assert picked is not None
        assert picked in valid_numeric
        assert mod.NUMERIC_TAG_RE.match(picked) is not None
        assert "-alpine" not in picked
        expected_max = max(mod.parse_version_tuple(t) for t in valid_numeric)
        assert mod.parse_version_tuple(picked) == expected_max


_VERSION_TOKEN_ST = st.one_of(
    _MINOR_ST,
    st.builds(
        lambda m, p, b: f"{m}.{p}.{b}",
        _MINOR_ST,
        st.integers(min_value=0, max_value=50),
        st.integers(min_value=0, max_value=5000),
    ),
    st.builds(
        lambda m, p: f"{m}.{p}",
        _MINOR_ST,
        st.integers(min_value=0, max_value=50),
    ),
    st.just(""),
    st.just("   "),
)


@settings(derandomize=True, database=None, deadline=None, max_examples=50)
@given(
    tokens=st.lists(_VERSION_TOKEN_ST, max_size=20),
    ws_pad=st.lists(st.sampled_from(["", " ", "  "]), min_size=1, max_size=3),
)
def test_parse_explicit_versions_invariants(tokens: list[str], ws_pad: list[str]) -> None:
    padded = [f"{ws_pad[i % len(ws_pad)]}{tok}{ws_pad[(i + 1) % len(ws_pad)]}" for i, tok in enumerate(tokens)]
    raw = ",".join(padded)
    entries = mod.parse_explicit_versions(raw)

    # Recompute expected deduplicated ordered token list.
    expected_tokens: list[str] = []
    seen: set[str] = set()
    for tok in tokens:
        val = tok.strip()
        if not val or val in seen:
            continue
        seen.add(val)
        expected_tokens.append(val)

    # Preserves order and deduplicates.
    assert len(entries) == len(expected_tokens)

    for entry, tok in zip(entries, expected_tokens):
        parts = tok.split(".")
        assert entry["minor"] == (f"{parts[0]}.{parts[1]}" if len(parts) >= 2 else tok)
        month = int(parts[1]) if len(parts) >= 2 and parts[1].isdigit() else -1
        expected_channel = "lts" if month in (3, 8) else "monthly"
        assert entry["channel"] == expected_channel

        if len(parts) > 2:
            assert entry.get("pinned_tag") == tok
        else:
            assert "pinned_tag" not in entry
