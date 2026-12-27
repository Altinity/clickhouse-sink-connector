#!/usr/bin/env python3
"""Dynamically compute and resolve the ClickHouse compatibility test matrix.

Policy:
  - Stable LTS releases (YY.3 and YY.8) released within the last 24 calendar
    months up to and including the reference date (--as-of, default today UTC).
  - Latest 3 calendar months' monthly releases up to and including the
    reference date.
  - Deduplicated in ascending version order; when a release falls in both
    windows (e.g. YY.3 or YY.8 within the last 3 months), its channel is "lts".

Each minor line (YY.M) is resolved to the latest numeric patch tag from
Docker Hub (clickhouse/clickhouse-server) or an OCI registry
(--registry), or kept as the rolling minor tag under --offline.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

DEFAULT_DOCKERHUB_REPO = "clickhouse/clickhouse-server"
LTS_MONTHS = (3, 8)
LTS_WINDOW_MONTHS = 24
MONTHLY_WINDOW_MONTHS = 3

# Pure numeric ClickHouse version tags (e.g. 25.3.14.14, 26.8.1.2345).
# Excludes suffixed variants like 25.3.14.14-alpine or 25.3-alpine.
NUMERIC_TAG_RE = re.compile(r"^(\d+)\.(\d+)(?:\.(\d+))+(?:$)")


def ym_index(year: int, month: int) -> int:
    return year * 12 + (month - 1)


def from_ym_index(index: int) -> Tuple[int, int]:
    year, month0 = divmod(index, 12)
    return year, month0 + 1


def format_minor(year: int, month: int) -> str:
    return f"{year % 100}.{month}"


def parse_version_tuple(tag: str) -> Tuple[int, ...]:
    return tuple(int(part) for part in tag.split("."))


def compute_designated_minors(as_of: dt.date) -> List[Dict[str, str]]:
    """Return designated ClickHouse minor lines as of ``as_of`` in ascending order.

    Each entry is ``{"minor": "YY.M", "channel": "lts" | "monthly"}``.
    """
    ref_idx = ym_index(as_of.year, as_of.month)

    channels_by_idx: Dict[int, str] = {}

    # 1. Last 24 calendar months' LTS releases (.3 and .8).
    lts_start = ref_idx - (LTS_WINDOW_MONTHS - 1)
    for idx in range(lts_start, ref_idx + 1):
        _year, month = from_ym_index(idx)
        if month in LTS_MONTHS:
            channels_by_idx[idx] = "lts"

    # 2. Latest 3 calendar months' monthly releases (LTS wins on overlap).
    monthly_start = ref_idx - (MONTHLY_WINDOW_MONTHS - 1)
    for idx in range(monthly_start, ref_idx + 1):
        if idx not in channels_by_idx:
            channels_by_idx[idx] = "monthly"

    result: List[Dict[str, str]] = []
    for idx in sorted(channels_by_idx):
        year, month = from_ym_index(idx)
        result.append({
            "minor": format_minor(year, month),
            "channel": channels_by_idx[idx],
        })
    return result


def parse_explicit_versions(raw: str) -> List[Dict[str, str]]:
    """Parse a comma-separated list of explicit minor lines or full tags."""
    entries: List[Dict[str, str]] = []
    seen = set()
    for token in raw.split(","):
        val = token.strip()
        if not val or val in seen:
            continue
        seen.add(val)
        parts = val.split(".")
        minor = f"{parts[0]}.{parts[1]}" if len(parts) >= 2 else val
        month = int(parts[1]) if len(parts) >= 2 and parts[1].isdigit() else -1
        channel = "lts" if month in LTS_MONTHS else "monthly"
        entry: Dict[str, str] = {"minor": minor, "channel": channel}
        if len(parts) > 2:
            entry["pinned_tag"] = val
        entries.append(entry)
    return entries


def pick_latest_patch_tag(minor: str, tags: Iterable[str]) -> Optional[str]:
    """Select the highest pure-numeric patch tag matching ``<minor>.*``."""
    prefix = f"{minor}."
    candidates: List[Tuple[Tuple[int, ...], str]] = []
    for tag in tags:
        if not tag.startswith(prefix):
            continue
        if not NUMERIC_TAG_RE.match(tag):
            continue
        candidates.append((parse_version_tuple(tag), tag))
    if not candidates:
        return None
    candidates.sort(key=lambda item: item[0])
    return candidates[-1][1]


def _http_get_json(url: str, headers: Optional[Dict[str, str]] = None, timeout: float = 15.0) -> object:
    req = urllib.request.Request(url, headers=headers or {"Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def fetch_dockerhub_tags(repo: str, minor: str, timeout: float = 15.0) -> List[str]:
    """Query Docker Hub v2 tag API for tags matching ``<minor>.``."""
    query = urllib.parse.urlencode({"name": f"{minor}.", "page_size": "100"})
    url: Optional[str] = f"https://hub.docker.com/v2/repositories/{repo}/tags?{query}"
    tags: List[str] = []
    pages = 0
    while url and pages < 5:
        data = _http_get_json(url, timeout=timeout)
        if not isinstance(data, dict):
            break
        for item in data.get("results", []):
            name = item.get("name")
            if isinstance(name, str):
                tags.append(name)
        next_url = data.get("next")
        url = next_url if isinstance(next_url, str) and next_url else None
        pages += 1
    return tags


def _parse_www_authenticate_bearer(header: str) -> Optional[Tuple[str, Dict[str, str]]]:
    if not header.lower().startswith("bearer "):
        return None
    params: Dict[str, str] = {}
    for match in re.finditer(r'([a-zA-Z0-9_]+)="([^"]*)"', header[7:]):
        params[match.group(1)] = match.group(2)
    realm = params.pop("realm", None)
    if not realm:
        return None
    return realm, params


def fetch_oci_registry_tags(registry: str, repo: str, timeout: float = 15.0) -> List[str]:
    """Query an OCI Distribution registry via ``/v2/<repo>/tags/list``."""
    base = registry.rstrip("/")
    if not base.startswith(("http://", "https://")):
        base = f"https://{base}"
    url = f"{base}/v2/{repo}/tags/list"
    headers = {"Accept": "application/json"}
    try:
        data = _http_get_json(url, headers=headers, timeout=timeout)
    except urllib.error.HTTPError as exc:
        if exc.code != 401:
            raise
        www_auth = exc.headers.get("WWW-Authenticate", "")
        parsed = _parse_www_authenticate_bearer(www_auth)
        if not parsed:
            raise
        realm, params = parsed
        token_url = f"{realm}?{urllib.parse.urlencode(params)}" if params else realm
        token_data = _http_get_json(token_url, timeout=timeout)
        token = ""
        if isinstance(token_data, dict):
            token = str(token_data.get("token") or token_data.get("access_token") or "")
        if not token:
            raise
        headers["Authorization"] = f"Bearer {token}"
        data = _http_get_json(url, headers=headers, timeout=timeout)

    if isinstance(data, dict) and isinstance(data.get("tags"), list):
        return [str(t) for t in data["tags"]]
    return []


def resolve_matrix(
    entries: Sequence[Dict[str, str]],
    *,
    offline: bool = False,
    registry: Optional[str] = None,
    repo: str = DEFAULT_DOCKERHUB_REPO,
    timeout: float = 15.0,
) -> List[Dict[str, str]]:
    """Resolve each entry's ``minor`` line to its latest patch ``tag``."""
    oci_tags_cache: Optional[List[str]] = None
    if not offline and registry:
        try:
            oci_tags_cache = fetch_oci_registry_tags(registry, repo, timeout=timeout)
        except Exception as exc:  # noqa: BLE001
            print(
                f"WARNING: failed to fetch tags from registry {registry}: {exc}; "
                "falling back to rolling minor tags",
                file=sys.stderr,
            )
            oci_tags_cache = []

    resolved: List[Dict[str, str]] = []
    for entry in entries:
        minor = entry["minor"]
        channel = entry["channel"]
        if "pinned_tag" in entry:
            tag = entry["pinned_tag"]
        elif offline:
            tag = minor
        elif registry:
            tag = pick_latest_patch_tag(minor, oci_tags_cache or []) or minor
        else:
            try:
                tags = fetch_dockerhub_tags(repo, minor, timeout=timeout)
                tag = pick_latest_patch_tag(minor, tags) or minor
            except Exception as exc:  # noqa: BLE001
                print(
                    f"WARNING: failed to resolve {minor} from Docker Hub ({repo}): {exc}; "
                    f"falling back to rolling tag {minor}",
                    file=sys.stderr,
                )
                tag = minor
        resolved.append({"minor": minor, "tag": tag, "channel": channel})
    return resolved


def format_output(
    resolved: Sequence[Dict[str, str]],
    fmt: str,
    as_of: dt.date,
    registry: Optional[str],
    repo: str,
) -> str:
    if fmt == "github-matrix":
        return json.dumps({"include": list(resolved)}, separators=(",", ":"))
    if fmt == "json":
        payload = {
            "as_of": as_of.isoformat(),
            "registry": registry or "docker.io",
            "repository": repo,
            "versions": list(resolved),
        }
        return json.dumps(payload, indent=2)
    if fmt == "text":
        lines = [f"{item['minor']}\t{item['tag']}\t{item['channel']}" for item in resolved]
        return "\n".join(lines)
    raise ValueError(f"Unsupported format: {fmt}")


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Resolve the ClickHouse compatibility matrix (last 2y LTS + latest 3m monthly)."
    )
    parser.add_argument(
        "--as-of",
        default=None,
        help="Reference date in YYYY-MM-DD (default: today UTC).",
    )
    parser.add_argument(
        "--versions",
        default=None,
        help="Optional comma-separated explicit ClickHouse minor lines or patch tags (overrides date policy).",
    )
    parser.add_argument(
        "--registry",
        default=None,
        help="Optional OCI registry host or base URL (default: Docker Hub API).",
    )
    parser.add_argument(
        "--repo",
        default=DEFAULT_DOCKERHUB_REPO,
        help=f"Container image repository path (default: {DEFAULT_DOCKERHUB_REPO}).",
    )
    parser.add_argument(
        "--offline",
        action="store_true",
        help="Do not query any remote registry; use rolling YY.M tags.",
    )
    parser.add_argument(
        "--timeout",
        type=float,
        default=15.0,
        help="HTTP request timeout in seconds (default: 15).",
    )
    parser.add_argument(
        "--format",
        choices=("github-matrix", "json", "text"),
        default="text",
        help="Output format (default: text).",
    )
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    if args.as_of:
        as_of = dt.date.fromisoformat(args.as_of)
    else:
        as_of = dt.datetime.now(dt.timezone.utc).date()

    if args.versions:
        entries = parse_explicit_versions(args.versions)
    else:
        entries = compute_designated_minors(as_of)

    resolved = resolve_matrix(
        entries,
        offline=args.offline,
        registry=args.registry,
        repo=args.repo,
        timeout=args.timeout,
    )
    print(format_output(resolved, args.format, as_of, args.registry, args.repo))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
