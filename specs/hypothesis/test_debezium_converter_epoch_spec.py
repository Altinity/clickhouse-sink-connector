# model
# spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/converters/DebeziumConverter.java::bindsAsEpochText
# spec-for: sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/converters/DebeziumConverter.java::padEpochIntegerDigits
# Request: ClickHouse 26.8–26.12 DateTime64 epoch-text compatibility (#1599 + 11-digit epoch rejection Code: 41).
# Note: Python model of Java static methods in DebeziumConverter.java (Java code cannot be imported in Python without subprocess).

from __future__ import annotations

import re
from pathlib import Path

from hypothesis import given, settings
from hypothesis import strategies as st

REPO_ROOT = Path(__file__).resolve().parents[2]
SOURCE_PATH = "sink-connector/src/main/java/com/altinity/clickhouse/sink/connector/converters/DebeziumConverter.java"
_JAVA_TEXT = (REPO_ROOT / SOURCE_PATH).read_text(encoding="utf-8")

MIN_EPOCH_INTEGER_DIGITS = 10
MAX_EPOCH_TEXT_SECONDS = 9_999_999_999

# Keep the model constants pinned to the real Java source (read once outside @given).
assert re.search(r"MIN_EPOCH_INTEGER_DIGITS\s*=\s*10\b", _JAVA_TEXT)
assert re.search(r"MAX_EPOCH_TEXT_SECONDS\s*=\s*9_999_999_999L\b", _JAVA_TEXT)

TARGET_TYPES = (
    "DateTime64",
    "DateTime",
    "DateTime32",
    "Date",
    "Date32",
    "String",
    None,
)


def binds_as_epoch_text(target_type: str | None, epoch_second: int) -> bool:
    """Model of DebeziumConverter.bindsAsEpochText(ClickHouseDataType, Instant)."""
    if target_type != "DateTime64":
        return False
    return 0 <= epoch_second <= MAX_EPOCH_TEXT_SECONDS


def pad_epoch_integer_digits(plain: str) -> str:
    """Model of DebeziumConverter.padEpochIntegerDigits(String)."""
    if plain.startswith("-"):
        return plain
    dot = plain.find(".")
    int_len = dot if dot >= 0 else len(plain)
    if int_len >= MIN_EPOCH_INTEGER_DIGITS:
        return plain
    return ("0" * (MIN_EPOCH_INTEGER_DIGITS - int_len)) + plain


@settings(derandomize=True, database=None, deadline=None, max_examples=100)
@given(
    target_type=st.sampled_from(TARGET_TYPES),
    epoch_second=st.integers(min_value=-10**12, max_value=10**12),
)
def test_binds_as_epoch_text_iff_datetime64_in_range(
    target_type: str | None, epoch_second: int
) -> None:
    expected = target_type == "DateTime64" and 0 <= epoch_second <= MAX_EPOCH_TEXT_SECONDS
    assert binds_as_epoch_text(target_type, epoch_second) is expected


@settings(derandomize=True, database=None, deadline=None, max_examples=100)
@given(
    epoch_second=st.integers(min_value=0, max_value=MAX_EPOCH_TEXT_SECONDS),
    epoch_second_b=st.integers(min_value=0, max_value=MAX_EPOCH_TEXT_SECONDS),
)
def test_pad_epoch_integer_digits_exact_length_roundtrip_and_monotonic(
    epoch_second: int, epoch_second_b: int
) -> None:
    padded = pad_epoch_integer_digits(str(epoch_second))
    padded_b = pad_epoch_integer_digits(str(epoch_second_b))

    # Exact length 10 (never < 9, never > 10).
    assert len(padded) == 10
    assert not (len(padded) < 9 or len(padded) > 10)
    assert padded.isdigit()

    # Parses back to the exact epochSecond.
    assert int(padded) == epoch_second

    # Preserves monotonic ordering (lexicographic == numeric when zero-padded to fixed width).
    if epoch_second < epoch_second_b:
        assert padded < padded_b
    elif epoch_second == epoch_second_b:
        assert padded == padded_b
    else:
        assert padded > padded_b


@settings(derandomize=True, database=None, deadline=None, max_examples=100)
@given(
    epoch_second=st.integers(min_value=0, max_value=MAX_EPOCH_TEXT_SECONDS),
    frac=st.integers(min_value=0, max_value=999_999),
)
def test_pad_epoch_integer_digits_with_fractional_part(
    epoch_second: int, frac: int
) -> None:
    plain = f"{epoch_second}.{frac:06d}"
    padded = pad_epoch_integer_digits(plain)
    int_part, frac_part = padded.split(".")
    assert len(int_part) == 10
    assert int(int_part) == epoch_second
    assert frac_part == f"{frac:06d}"


@settings(derandomize=True, database=None, deadline=None, max_examples=100)
@given(
    epoch_second=st.one_of(
        st.integers(min_value=-10**12, max_value=-1),
        st.integers(min_value=MAX_EPOCH_TEXT_SECONDS + 1, max_value=10**12),
    ),
)
def test_out_of_range_epochs_route_to_wall_clock_digits(epoch_second: int) -> None:
    # Negative epochs and 11+ digit epochs must never bind as epoch text (Code: 41 / #108091).
    assert binds_as_epoch_text("DateTime64", epoch_second) is False
