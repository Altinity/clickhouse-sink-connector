#!/usr/bin/env python3
"""Deterministic review gates for pull requests (Spec 11.06).

Runs over the lines a change ADDS between a base ref and a head ref and
reports findings as ``path:line: [gate] message``. No network, no LLM,
standard library only (PyYAML is used for the YAML syntax check when it is
installed and skipped with a notice when it is not).

Gates
-----
destructive  Every added line that irreversibly removes data or objects
             (DROP TABLE/DATABASE/PARTITION/COLUMN/..., TRUNCATE, DELETE FROM,
             ALTER TABLE ... DELETE, DETACH PARTITION, SYSTEM DROP REPLICA,
             recursive+force rm) must carry a ``DESTRUCTIVE:`` comment of at
             least 20 characters within 5 lines, and every commit that adds
             sites must attest them in its own message with
             ``Destructive-Op-Check: sites=<N>; result=pass`` (several such
             lines, as a squash merge collects them, are summed).
merge-stop   No added code may stop or pause ClickHouse merges: the SYSTEM
             statement that stops (TTL) merges, a statement template whose
             verb is interpolated, or a helper named after pausing merges
             (patterns below). Copies are verified by value-level
             checksums, not by freezing the part layout; a table whose merges
             are stopped piles up parts until inserts are rejected, and the
             stop aborts every in-flight merge. ``SYSTEM START MERGES`` is
             always allowed: it is the recovery action.
license      A dependency added to a Maven POM at compile/runtime scope (or
             with no scope) must not be a known GPL/LGPL/AGPL (ASF Category X)
             artifact or a test framework, and must be listed in
             THIRD_PARTY_NOTICES.md. Python requirement additions must not be
             known Category X packages.
hygiene      No merge-conflict markers, no swallowed exceptions (empty Java
             catch block, Python ``except ...: pass``, bare ``except:``), no
             debugger leftovers, no private keys or well-known token formats,
             and every changed YAML/JSON file must still parse.

The checks are not retroactive: when the commit that introduced this script
lies inside base..head (a long-lived release branch compared with an older
base), only changes from that commit onward are checked. Code that predates
the checks was reviewed under the rules of its time.

Exit codes: 0 no findings, 1 findings, 2 usage or git error.
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import PurePosixPath
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

GATE_NAMES = ("destructive", "merge-stop", "license", "hygiene")

# Files that implement or test this tool quote every pattern it detects.
SELF_PATHS = frozenset({
    "scripts/review_gates.py",
    "scripts/tests/test_review_gates.py",
})

PROSE_SUFFIXES = (".md", ".rst", ".txt", ".adoc", ".markdown")
# Grammars and proofs describe syntax and models; they execute nothing.
NON_EXECUTING_SUFFIXES = (".g4", ".lean")
PROSE_DIRS = ("doc/", "specs/", "formal_specs/", "release-notes/", ".claude/")
TEST_SEGMENTS = frozenset({"test", "tests", "__tests__", "testflows", "testdata", "tests_e2e"})
TEST_BASENAME_RE = re.compile(
    r"^(?:test_.*|.*_test\.[^.]+|conftest\.py|.*Tests?\.(?:java|kt|groovy)|.*IT\.java)$"
)


@dataclass(frozen=True)
class Finding:
    path: str
    line: int
    gate: str
    message: str

    def render(self) -> str:
        return f"{self.path}:{self.line}: [{self.gate}] {self.message}"


class GitError(RuntimeError):
    pass


# --------------------------------------------------------------------------
# git plumbing
# --------------------------------------------------------------------------

def git(repo: str, *args: str) -> str:
    proc = subprocess.run(
        ["git", "-C", repo, *args],
        capture_output=True, text=True, encoding="utf-8", errors="replace", check=False,
    )
    if proc.returncode != 0:
        raise GitError(f"git {' '.join(args)} failed: {proc.stderr.strip()}")
    return proc.stdout


def changed_diff(repo: str, base: str, head: str) -> str:
    return git(repo, "diff", "--no-color", "--no-ext-diff", "--no-renames",
               "-U0", f"{base}...{head}")


def show_file(repo: str, ref: str, path: str) -> Optional[str]:
    proc = subprocess.run(
        ["git", "-C", repo, "show", f"{ref}:{path}"],
        capture_output=True, text=True, encoding="utf-8", errors="replace", check=False,
    )
    if proc.returncode != 0:
        return None
    return proc.stdout


def merge_base(repo: str, base: str, head: str) -> str:
    return git(repo, "merge-base", base, head).strip()


def is_ancestor(repo: str, ancestor: str, descendant: str) -> bool:
    proc = subprocess.run(
        ["git", "-C", repo, "merge-base", "--is-ancestor", ancestor, descendant],
        capture_output=True, text=True, check=False,
    )
    if proc.returncode not in (0, 1):
        raise GitError(f"git merge-base --is-ancestor failed: {proc.stderr.strip()}")
    return proc.returncode == 0


def effective_base(repo: str, merge_base_sha: str, head: str) -> str:
    """The checks are not retroactive (Spec 11.06 section 3.1): when the commit
    that introduced this script lies inside merge-base..head, start from its
    parent, so that commit and everything after it are checked and nothing
    older is."""
    added_in = git(repo, "log", "--diff-filter=A", "--format=%H", head, "--",
                   "scripts/review_gates.py").split()
    if not added_in:
        return merge_base_sha
    intro = added_in[-1]  # oldest commit that added the file
    if is_ancestor(repo, intro, merge_base_sha):
        return merge_base_sha
    parents = git(repo, "rev-list", "--parents", "-n", "1", intro).split()[1:]
    return parents[0] if parents else merge_base_sha


def range_commits(repo: str, base: str, head: str) -> List[Tuple[str, str, Dict[str, List[Tuple[int, str]]]]]:
    """``(sha, message, lines the commit adds)`` for each non-merge commit in base..head."""
    shas = git(repo, "rev-list", "--no-merges", f"{base}..{head}").split()
    result = []
    for sha in shas:
        message = git(repo, "log", "-1", "--format=%B", sha)
        diff = git(repo, "show", "--format=", "--no-color", "--no-ext-diff", "--no-renames", "-U0", sha)
        result.append((sha, message, parse_added_lines(diff)))
    return result


HUNK_RE = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")


def parse_added_lines(diff: str) -> Dict[str, List[Tuple[int, str]]]:
    """``git diff -U0`` -> {path: [(new line number, text)]} for added lines."""
    added: Dict[str, List[Tuple[int, str]]] = {}
    path: Optional[str] = None
    lineno = 0
    for raw in diff.splitlines():
        if raw.startswith("+++ "):
            target = raw[4:]
            path = None if target == "/dev/null" else target[2:] if target.startswith("b/") else target
            continue
        if raw.startswith("--- ") or raw.startswith("diff --git"):
            continue
        m = HUNK_RE.match(raw)
        if m:
            lineno = int(m.group(1))
            continue
        if path is None:
            continue
        if raw.startswith("+"):
            added.setdefault(path, []).append((lineno, raw[1:]))
            lineno += 1
        elif raw.startswith(" "):
            lineno += 1
    return added


# --------------------------------------------------------------------------
# path classification
# --------------------------------------------------------------------------

def is_prose(path: str) -> bool:
    return path.endswith(PROSE_SUFFIXES) or path.startswith(PROSE_DIRS)


def is_test(path: str) -> bool:
    p = PurePosixPath(path)
    if any(part in TEST_SEGMENTS for part in p.parts[:-1]):
        return True
    return bool(TEST_BASENAME_RE.match(p.name))


def exempt_from_code_gates(path: str) -> bool:
    return (path in SELF_PATHS or is_prose(path) or is_test(path)
            or path.endswith(NON_EXECUTING_SUFFIXES))


# --------------------------------------------------------------------------
# destructive gate
# --------------------------------------------------------------------------

DESTRUCTIVE_PATTERNS = (
    re.compile(
        r"\bDROP\s+(?:(?:MATERIALIZED|TEMPORARY|LIVE|WINDOW)\s+)?"
        r"(?:TABLE|DATABASE|PARTITION|VIEW|DICTIONARY|INDEX|COLUMN|PART|DETACHED)\b",
        re.IGNORECASE,
    ),
    re.compile(r"\bTRUNCATE\s+(?:TABLE\s+)?\S", re.IGNORECASE),
    re.compile(r"\bDELETE\s+FROM\b", re.IGNORECASE),
    re.compile(r"\bALTER\s+TABLE\b.*\bDELETE\b", re.IGNORECASE),
    re.compile(r"\bDELETE\s+WHERE\b", re.IGNORECASE),
    re.compile(r"\bDETACH\s+PARTITION\b", re.IGNORECASE),
    re.compile(r"\bSYSTEM\s+DROP\s+REPLICA\b", re.IGNORECASE),
)
WARNING_MARKER = "DESTRUCTIVE:"
WARNING_WINDOW = 5
MIN_WARNING_TEXT = 20
COMMENT_PREFIXES = ("#", "//", "<!--", "*", "/*", ";", "rem ")
COMMENT_STARTERS = ("#", "//", "--", "/*", "<!--", ";", "*")
TRAILER_RE = re.compile(r"^Destructive-Op-Check:\s*(.+)$", re.IGNORECASE | re.MULTILINE)
SQUASH_SUBJECT_RE = re.compile(r"\(#\d+\)\s*$")
RM_WORD_RE = re.compile(r"\brm\b")
RM_RECURSIVE_RE = re.compile(r"^-\w*r\w*$|^--recursive$", re.IGNORECASE)
RM_FORCE_RE = re.compile(r"^-\w*f\w*$|^--force$", re.IGNORECASE)
STRING_LITERAL_RE = re.compile(r"\"(?:[^\"\\]|\\.)*\"|'(?:[^'\\]|\\.)*'")
ESCAPED_BREAK_RE = re.compile(r"\\r\\n|\\n|\\r")
SCALAR_OPENER_RE = re.compile(r"^\s*[A-Za-z0-9_./-]+:\s*[\"']")


def is_comment_only(line: str) -> bool:
    stripped = line.lstrip()
    if stripped.startswith("--"):
        rest = stripped[2:]
        # "--word" is a shell long option; an SQL comment is "-- ".
        return rest == "" or rest[0] in (" ", "\t", "-")
    return stripped.lower().startswith(COMMENT_PREFIXES)


def is_rm_recursive_force(line: str) -> bool:
    m = RM_WORD_RE.search(line)
    if not m:
        return False
    tokens = [t.replace('"', "").replace("'", "") for t in line[m.end():].split()]
    return any(RM_RECURSIVE_RE.match(t) for t in tokens) and any(RM_FORCE_RE.match(t) for t in tokens)


def is_destructive_line(line: str, legacy: bool = False) -> bool:
    """Whether a line is a destructive site.

    ``legacy`` classifies the physical line the way this gate did before commit
    642b448058 gave it the embedded-config rule (``code_text``). A commit made
    under that rule attested the count it could see, so it is scored under that
    rule too: refining the counter must not retroactively invalidate an attested,
    published commit.
    """
    if is_comment_only(line):
        return False
    code = line if legacy else code_text(line)
    if not code:
        return False
    candidates = [code]
    no_block = re.sub(r"/\*.*?\*/", " ", code)
    unquoted = code.replace('"', "").replace("'", "").replace("\\", "")
    candidates += [no_block, unquoted, re.sub(r"\s*\+\s*", " ", unquoted)]
    for text in candidates:
        if is_rm_recursive_force(text) or any(p.search(text) for p in DESTRUCTIVE_PATTERNS):
            return True
    return False


def code_text(line: str) -> str:
    """The line with its comment-only logical lines removed.

    A single added line can carry many logical lines: a Kubernetes ConfigMap
    embeds a whole configuration file as one YAML scalar, where every newline
    is written ``\\n``. Such a line has no comment prefix of its own, so
    classifying the physical line as code makes the documentation inside the
    embedded file read as statements -- the comment "the connector will ignore
    drop and truncate events" is prose, not a TRUNCATE. Each logical line is
    classified on its own instead, and only the non-comment ones are matched.
    A line with no escaped break is returned unchanged, so ordinary source
    keeps exactly the previous behaviour.
    """
    segments = ESCAPED_BREAK_RE.split(line)
    if len(segments) == 1:
        return line
    # The scalar's own opener ("  config.yml: \"") prefixes the first logical
    # line; strip it so that line is classified on its own content too.
    first = SCALAR_OPENER_RE.sub("", segments[0], count=1)
    last = re.sub(r"[\"']\s*$", "", segments[-1])
    segments = [first] + segments[1:-1] + [last]
    kept = [s for s in segments if s.strip() and not is_comment_only(s)]
    return " ".join(kept)


def window_has_warning(window: Sequence[str]) -> bool:
    for wl in window:
        no_strings = STRING_LITERAL_RE.sub("", wl)
        at = no_strings.find(WARNING_MARKER)
        if at < 0:
            continue
        before = no_strings[:at]
        if not (is_comment_only(no_strings) or any(s in before for s in COMMENT_STARTERS)):
            continue
        if len(no_strings[at + len(WARNING_MARKER):].strip()) >= MIN_WARNING_TEXT:
            return True
    return False


def parse_trailers(message: str) -> List[Dict[str, str]]:
    """Every ``Destructive-Op-Check:`` line of a commit message, parsed."""
    result: List[Dict[str, str]] = []
    for m in TRAILER_RE.finditer(message):
        fields: Dict[str, str] = {}
        for chunk in re.split(r";", m.group(1)):
            if "=" in chunk:
                key, _, value = chunk.partition("=")
                fields[key.strip().lower()] = value.strip()
        result.append(fields)
    return result


def destructive_sites(added: Dict[str, List[Tuple[int, str]]],
                      legacy: bool = False) -> List[Tuple[str, int]]:
    return [(path, lineno)
            for path, lines in sorted(added.items()) if not exempt_from_code_gates(path)
            for lineno, text in lines if is_destructive_line(text, legacy)]


COMMIT_REF_RE = re.compile(r"^[0-9a-f]{7,40}$")


def _evaluate_trailers(trailers: Sequence[Dict[str, str]], short: str,
                       path: str, line: int, site_count: int,
                       allowed: set, expected: str,
                       squashed: bool) -> List[Finding]:
    findings: List[Finding] = []
    bad_results = [t.get("result", "") for t in trailers if t.get("result", "").lower() not in ("pass", "passed")]
    if bad_results:
        findings.append(Finding(path, line, "destructive",
                                f"commit {short}: Destructive-Op-Check trailer has result="
                                f"{bad_results[0] or '<missing>'}; every site must be reviewed and warned "
                                "(result=pass)"))
    values = [t.get("sites", "") for t in trailers]
    total = sum(int(v) for v in values) if all(v.isdigit() for v in values) else None
    if total is None or (total < site_count if squashed else total not in allowed):
        findings.append(Finding(path, line, "destructive",
                                f"commit {short}: Destructive-Op-Check trailer(s) attest sites="
                                f"{'+'.join(v or '<missing>' for v in values)} but the commit adds "
                                f"{site_count} destructive site(s); expected '{expected}'"))
    return findings


def _collect_followup_trailers(
    commits: Sequence[Tuple[str, str, Dict[str, List[Tuple[int, str]]]]],
    is_descendant,
) -> Tuple[Dict[str, List[Dict[str, str]]], List[Finding]]:
    """Resolve ``Destructive-Op-Check: commit=<sha>; sites=<N>; result=pass``
    trailers in descendant commits back to their target ancestor commit.

    A commit already published to a shared branch cannot be amended without
    rewriting history; a strict descendant commit may attest it by an
    unambiguous >= 7-hex SHA prefix. A targeted trailer never attests the
    commit that carries it."""
    all_shas = [sha for sha, _, _ in commits]
    by_target: Dict[str, Dict[str, List[Dict[str, str]]]] = {}
    findings: List[Finding] = []
    for att_sha, message, _ in commits:
        for trailer in parse_trailers(message):
            if "commit" not in trailer:
                continue
            ref = trailer["commit"].lower()
            if not COMMIT_REF_RE.match(ref):
                findings.append(Finding(
                    "(commit)", 0, "destructive",
                    f"commit {att_sha[:10]}: Destructive-Op-Check has invalid commit="
                    f"{trailer['commit']!r}; expected a 7-40 hex commit SHA prefix",
                ))
                continue
            matches = [sha for sha in all_shas if sha.lower().startswith(ref)]
            if not matches:
                continue
            if len(matches) > 1:
                findings.append(Finding(
                    "(commit)", 0, "destructive",
                    f"commit {att_sha[:10]}: Destructive-Op-Check commit={ref} is ambiguous "
                    f"across {len(matches)} commits; use a longer SHA prefix",
                ))
                continue
            target_sha = matches[0]
            if not is_descendant(target_sha, att_sha):
                findings.append(Finding(
                    "(commit)", 0, "destructive",
                    f"commit {att_sha[:10]}: Destructive-Op-Check commit={ref} must be in a "
                    f"strict descendant commit of {target_sha[:10]}",
                ))
                continue
            by_target.setdefault(target_sha, {}).setdefault(att_sha, []).append(trailer)
    resolved: Dict[str, List[Dict[str, str]]] = {}
    for target_sha, per_attester in by_target.items():
        attesters = list(per_attester)
        # If a newer descendant follow-up supersedes an earlier follow-up for
        # the same target commit, keep only the maximal (un-superseded) ones.
        latest = [a for a in attesters
                  if not any(other != a and is_descendant(a, other) for other in attesters)]
        resolved[target_sha] = [t for a in latest for t in per_attester[a]]
    return resolved, findings


# The commit that stopped counting a Kubernetes ConfigMap's embedded configuration
# file as one destructive site (``code_text``). A commit at or before it counted
# under the older rule, so it may attest either count; a commit after it counted
# only under the current rule, so there the legacy count is stale, not correct.
LEGACY_COUNTER_REFINED_SHA = "642b4480581c650fd4690da42dc6d65dff921d85"


def is_legacy_counter_commit(repo: str, sha: str,
                             refined: str = LEGACY_COUNTER_REFINED_SHA) -> bool:
    """Whether ``sha`` was scored only by the pre-refinement counter.

    True at or before the refinement commit. Asking git keeps the answer right
    on a rewritten history, and a repository without that commit (a shallow
    clone, or a test fixture) grants no allowance: failing closed here means a
    stale count is reported rather than silently accepted."""
    if sha == refined:
        return True
    try:
        return is_ancestor(repo, sha, refined)
    except GitError:
        return False


def check_commit_attestation(sha: str, message: str,
                             added: Dict[str, List[Tuple[int, str]]],
                             followup_trailers: Sequence[Dict[str, str]] = (),
                             is_legacy: bool = False) -> List[Finding]:
    """One commit's own sites must be attested by that commit's own message
    (or, for an already-published commit on a shared branch, by a targeted
    follow-up trailer in a strict descendant commit).

    ``is_legacy`` says the attested commit was made before the counter was
    refined (see ``LEGACY_COUNTER_REFINED_SHA``), which is the only case in which
    the count that older counter produced is an acceptable answer. Without that
    ordering the allowance would attest every future commit, and a counter
    regression would pass silently instead of being reported."""
    sites = destructive_sites(added)
    if not sites:
        return []
    allowed = {len(sites)}
    # The count a commit can honestly attest is the one the counter of its own
    # time produced. A commit made before the refinement attested the legacy
    # count, so accepting it is correct, not stale. Only a positive count is an
    # answer: a commit here adds at least one site.
    legacy_sites = destructive_sites(added, legacy=True)
    if is_legacy and legacy_sites and len(legacy_sites) != len(sites):
        allowed.add(len(legacy_sites))
    path, line = sites[0]
    short = sha[:10]
    expected = " or ".join(f"Destructive-Op-Check: sites={n}; result=pass" for n in sorted(allowed))
    # A squash merge ("subject (#N)") concatenates the trailers of the PR's
    # commits, each of which was checked exactly in that PR. Their sum can
    # exceed the squashed diff's net count when the PR reworked a destructive
    # line, never fall short of it.
    squashed = bool(SQUASH_SUBJECT_RE.search(message.strip().splitlines()[0] if message.strip() else ""))
    all_trailers = parse_trailers(message)
    # On a non-squash commit, trailers targeting another commit (commit=<sha>)
    # never attest the carrying commit's own sites. On a squash merge, all
    # concatenated trailers from the squashed PR belong to the squashed diff.
    own_trailers = all_trailers if squashed else [t for t in all_trailers if "commit" not in t]
    if own_trailers:
        own_findings = _evaluate_trailers(own_trailers, short, path, line, len(sites),
                                          allowed, expected, squashed)
        if not own_findings:
            return []
        if followup_trailers:
            return _evaluate_trailers(followup_trailers, short, path, line, len(sites),
                                      allowed, expected, False)
        return own_findings
    if followup_trailers:
        return _evaluate_trailers(followup_trailers, short, path, line, len(sites),
                                  allowed, expected, False)
    return [Finding(path, line, "destructive",
                    f"commit {short} adds {len(sites)} destructive site(s) but its message has no "
                    f"'{expected}' trailer")]


def check_destructive(added: Dict[str, List[Tuple[int, str]]], head_text,
                      commits: Sequence[Tuple[str, str, Dict[str, List[Tuple[int, str]]]]],
                      is_descendant=None, is_legacy=None) -> List[Finding]:
    """Warning comments are checked on the head version of every line the
    change adds; attestation is checked per commit (``commits`` holds
    ``(sha, message, lines that commit adds)`` for each non-merge commit)."""
    findings: List[Finding] = []
    for path, lines in sorted(added.items()):
        if exempt_from_code_gates(path):
            continue
        content = None
        for lineno, text in lines:
            if not is_destructive_line(text):
                continue
            if content is None:
                content = (head_text(path) or "").splitlines()
            lo = max(0, lineno - 1 - WARNING_WINDOW)
            window = content[lo:lineno + WARNING_WINDOW]
            if not window_has_warning(window):
                findings.append(Finding(
                    path, lineno, "destructive",
                    f"destructive operation without a '{WARNING_MARKER}' comment "
                    f"(>= {MIN_WARNING_TEXT} chars: what is destroyed and how the "
                    f"blast radius is bounded) within {WARNING_WINDOW} lines",
                ))
    if is_descendant is None:
        idx = {sha: i for i, (sha, _, _) in enumerate(commits)}
        is_descendant = lambda anc, desc: anc != desc and idx[desc] < idx[anc]
    followups, followup_findings = _collect_followup_trailers(commits, is_descendant)
    findings += followup_findings
    # ``sha`` is the commit whose sites are being attested, whether the trailer
    # sits in its own message or in a follow-up descendant, so this one call is
    # the target-commit scoping for both paths.
    for sha, message, commit_added in commits:
        legacy = is_legacy(sha) if is_legacy is not None else False
        findings += check_commit_attestation(sha, message, commit_added, followups.get(sha, ()),
                                             is_legacy=legacy)
    return findings


# --------------------------------------------------------------------------
# merge-stop gate
# --------------------------------------------------------------------------

STOP_MERGES_SQL_RE = re.compile(r"\bSYSTEM\s+STOP\s+(?:TTL\s+)?MERGES\b", re.IGNORECASE)
INTERP = (
    r"\{\{?[^{}\n]*\}\}?|%s|%\([^)\n]*\)s|\$\{[^}\n]*\}|\$\([^()\n]*\)"
    r"|`[^`\n]+`|\$\w+|<[^<>\n]+>|[\"']\s*\+\s*[\w.\[\]()]+\s*\+\s*[\"']"
)
TEMPLATED_MERGES_RE = re.compile(
    r"\bSYSTEM\s+[^\s(]*?(?:" + INTERP + r")[^\s]*?\s+(?:TTL\s+)?MERGES\b"
    r"|\bSYSTEM[\"']\s*,\s*[\w.\[\]()]+\s*,\s*[\"'](?:TTL[\"']\s*,\s*[\"'])?MERGES\b",
    re.IGNORECASE,
)
EMPTY_VERB_RE = re.compile(r"\bSYSTEM\s+(?:TTL\s+)?MERGES\b", re.IGNORECASE)
STOP_MERGES_IDENT_RE = re.compile(
    r"(?i:\b(?:stop|pause|disable|halt|suspend|freeze)_(?:ttl_)?merges\b"
    r"|(?:^|[\s\"'=(`])(?:\./|/(?:[\w.-]+/)*|--)(?:stop|pause|disable|halt|suspend|freeze)-(?:ttl-)?merges\b"
    r"|\b(?:stop|pause|disable|halt|suspend|freeze)-(?:ttl-)?merges"
    r"(?:\.(?:sh|bash|py|yml|yaml|sql|j2|groovy)\b|\s*\())"
    r"|\b(?:stop|pause|disable|halt|suspend|freeze)(?:Ttl)?Merges\b",
)
SQL_COMMENT_RE = re.compile(r"/\*.*?\*/|--\s[^\n]*|--$", re.DOTALL | re.MULTILINE)
LITERAL_SPLICE_RE = re.compile(r"[\"']\s*(?:\+|\\|,|\.)?\s*[\"']")


def _merge_stop_hit(text: str) -> bool:
    if STOP_MERGES_SQL_RE.search(text) or TEMPLATED_MERGES_RE.search(text):
        return True
    if STOP_MERGES_IDENT_RE.search(text):
        return True
    spliced = LITERAL_SPLICE_RE.sub("", SQL_COMMENT_RE.sub(" ", text))
    if STOP_MERGES_SQL_RE.search(spliced):
        return True
    detemplated = re.sub(INTERP, " ", text)
    return bool(EMPTY_VERB_RE.search(detemplated))


def check_merge_stop(added: Dict[str, List[Tuple[int, str]]]) -> List[Finding]:
    findings: List[Finding] = []
    for path, lines in sorted(added.items()):
        if exempt_from_code_gates(path):
            continue
        reported = set()
        # single lines, then runs of up to 4 consecutive added lines so a
        # statement split across lines is still seen whole
        for i, (lineno, text) in enumerate(lines):
            if lineno in reported:
                continue
            joined = text
            hit = _merge_stop_hit(text)
            j = i
            while not hit and j + 1 < len(lines) and j - i < 3 and lines[j + 1][0] == lines[j][0] + 1:
                j += 1
                joined += " " + lines[j][1].strip()
                hit = _merge_stop_hit(joined)
            if hit:
                reported.update(n for n, _ in lines[i:j + 1])
                findings.append(Finding(
                    path, lineno, "merge-stop",
                    "code stops or pauses ClickHouse merges; verify copies with value-level "
                    "checksums instead (SYSTEM START MERGES alone is allowed)",
                ))
    return findings


# --------------------------------------------------------------------------
# license gate
# --------------------------------------------------------------------------

# ASF Category X artifacts (and test frameworks) that must never reach the
# compile or runtime scope. Kept in sync with doc/licensing.md.
BANNED_MAVEN = (
    ("com.mysql", "mysql-connector-j", "GPL-2.0 with the Universal FOSS Exception"),
    ("mysql", "mysql-connector-java", "GPL-2.0 with the FOSS Exception"),
    ("org.mariadb.jdbc", "*", "LGPL-2.1"),
    ("junit", "junit", "a test framework (CPL-1.0)"),
    ("org.junit.jupiter", "*", "a test framework"),
    ("org.testcontainers", "*", "a test framework"),
    ("net.sourceforge.jtds", "jtds", "LGPL-2.1"),
    ("org.hibernate", "*", "LGPL-2.1"),
)
BANNED_PYTHON = {
    "psycopg2": "LGPL-3.0 (use pg8000)",
    "psycopg2-binary": "LGPL-3.0 (use pg8000)",
    "mysql-connector-python": "GPL-2.0 (use PyMySQL)",
    "mysqlclient": "GPL-2.0 (use PyMySQL)",
    "mysql-python": "GPL-2.0 (use PyMySQL)",
    "pyqt5": "GPL-3.0",
    "pyqt6": "GPL-3.0",
}
RUNTIME_SCOPES = ("", "compile", "runtime")
PY_REQ_FILE_RE = re.compile(r"(?:^|/)(?:requirements[^/]*\.txt|pyproject\.toml|setup\.cfg|setup\.py)$")
PY_REQ_NAME_RE = re.compile(r"""^\s*["']?([A-Za-z0-9][A-Za-z0-9._-]*)\s*(?:\[[^\]]*\])?\s*(?:[<>=!~;,"'\s]|$)""")


def _strip_ns(tag: str) -> str:
    return tag.split("}", 1)[1] if "}" in tag else tag


def maven_runtime_deps(pom_text: Optional[str]) -> Dict[Tuple[str, str], int]:
    """{(groupId, artifactId): line} for direct compile/runtime dependencies.

    Dependencies inside <dependencyManagement> only pin versions and are not
    dependencies; they are skipped. Line numbers are best-effort (the first
    line of the file that names the artifactId)."""
    if not pom_text:
        return {}
    try:
        root = ET.fromstring(pom_text)
    except ET.ParseError:
        return {}
    lines = pom_text.splitlines()
    result: Dict[Tuple[str, str], int] = {}

    def walk(node, in_mgmt: bool) -> None:
        for child in node:
            tag = _strip_ns(child.tag)
            if tag == "dependencyManagement":
                continue
            if tag == "dependency" and not in_mgmt:
                fields = {_strip_ns(c.tag): (c.text or "").strip() for c in child}
                if fields.get("scope", "") in RUNTIME_SCOPES and fields.get("optional", "") != "true":
                    key = (fields.get("groupId", ""), fields.get("artifactId", ""))
                    needle = f"<artifactId>{key[1]}</artifactId>"
                    line = next((i + 1 for i, l in enumerate(lines) if needle in l), 1)
                    result[key] = line
                continue
            walk(child, in_mgmt)

    walk(root, False)
    return result


def _banned_reason(group: str, artifact: str) -> Optional[str]:
    for g, a, why in BANNED_MAVEN:
        if g == group and (a == "*" or a == artifact):
            return why
    return None


def check_license(added: Dict[str, List[Tuple[int, str]]], base_text, head_text) -> List[Finding]:
    findings: List[Finding] = []
    notices = head_text("THIRD_PARTY_NOTICES.md") or ""
    for path in sorted(added):
        if path in SELF_PATHS or is_test(path):
            continue
        if PurePosixPath(path).name == "pom.xml":
            head_text_pom = head_text(path)
            if head_text_pom is not None:
                try:
                    ET.fromstring(head_text_pom)
                except ET.ParseError as exc:
                    findings.append(Finding(path, 1, "license", f"POM does not parse: {exc}"))
                    continue
            before = maven_runtime_deps(base_text(path))
            after = maven_runtime_deps(head_text_pom)
            for (group, artifact), line in sorted(after.items()):
                if (group, artifact) in before:
                    continue
                why = _banned_reason(group, artifact)
                if why:
                    findings.append(Finding(path, line, "license",
                                            f"{group}:{artifact} is {why}; it must not reach the compile/runtime "
                                            "scope of an Apache-2.0 artifact (use test/provided scope, exclude it, "
                                            "or replace it; see doc/licensing.md)"))
                elif artifact and artifact not in notices:
                    findings.append(Finding(path, line, "license",
                                            f"new runtime dependency {group}:{artifact} is not listed in "
                                            "THIRD_PARTY_NOTICES.md; add it with its license"))
        elif PY_REQ_FILE_RE.search(path):
            for lineno, text in added[path]:
                m = PY_REQ_NAME_RE.match(text)
                if not m:
                    continue
                name = m.group(1).lower().replace("_", "-")
                if name in BANNED_PYTHON:
                    findings.append(Finding(path, lineno, "license",
                                            f"Python dependency '{name}' is {BANNED_PYTHON[name]}; "
                                            "Category X licenses cannot be distributed with this project"))
    return findings


# --------------------------------------------------------------------------
# hygiene gate
# --------------------------------------------------------------------------

CONFLICT_RE = re.compile(r"^(?:<{7}|>{7})(?:\s|$)")
JAVA_EMPTY_CATCH_RE = re.compile(r"\bcatch\s*\([^)]*\)\s*\{\s*\}")
JAVA_CATCH_OPEN_RE = re.compile(r"\bcatch\s*\([^)]*\)\s*\{\s*$")
PY_BARE_EXCEPT_RE = re.compile(r"^\s*except\s*:\s*(?:#.*)?$")
PY_EXCEPT_PASS_RE = re.compile(r"^\s*except\b[^:]*:\s*pass\s*(?:#.*)?$")
PY_EXCEPT_OPEN_RE = re.compile(r"^\s*except\b[^:]*:\s*(?:#.*)?$")
PY_PASS_RE = re.compile(r"^\s*pass\s*(?:#.*)?$")
# Best-effort cleanup (closing a pipe, removing a temp file, reaping a child)
# may ignore these narrow OS errors; anything broader must be handled.
_CLEANUP_ERRORS = r"(?:OSError|FileNotFoundError|ProcessLookupError|ChildProcessError)"
PY_CLEANUP_EXCEPT_RE = re.compile(
    r"^\s*except\s*\(?\s*" + _CLEANUP_ERRORS + r"(?:\s*,\s*" + _CLEANUP_ERRORS + r")*"
    r"\s*\)?\s*(?:as\s+\w+\s*)?:")
DEBUGGER_RE = re.compile(r"\b(?:pdb\.set_trace\(\)|ipdb\.set_trace\(\)|breakpoint\(\)|import\s+i?pdb\b)")
SECRET_PATTERNS = (
    (re.compile(r"-----BEGIN (?:RSA |EC |DSA |OPENSSH |ENCRYPTED )?PRIVATE KEY-----"), "a private key"),
    (re.compile(r"\bAKIA[0-9A-Z]{16}\b"), "an AWS access key id"),
    (re.compile(r"\bgh[pousr]_[A-Za-z0-9]{36,}\b"), "a GitHub token"),
    (re.compile(r"\bxox[abprs]-[A-Za-z0-9-]{10,}\b"), "a chat-service token"),
    (re.compile(r"\bglpat-[A-Za-z0-9_-]{20,}\b"), "a GitLab token"),
)
TEMPLATE_MARKERS = ("{{", "{%")


def _swallowed(path: str, lines: List[Tuple[int, str]]) -> List[Finding]:
    findings: List[Finding] = []
    java = path.endswith((".java", ".kt", ".groovy", ".scala"))
    py = path.endswith(".py")
    for i, (lineno, text) in enumerate(lines):
        nxt = lines[i + 1] if i + 1 < len(lines) and lines[i + 1][0] == lineno + 1 else None
        if java:
            if JAVA_EMPTY_CATCH_RE.search(text) or (
                    JAVA_CATCH_OPEN_RE.search(text) and nxt is not None and nxt[1].strip() == "}"):
                findings.append(Finding(path, lineno, "hygiene",
                                        "empty catch block swallows the exception; handle it, rethrow it, "
                                        "or log it with the reason it is safe to continue"))
        elif py:
            if PY_BARE_EXCEPT_RE.match(text):
                findings.append(Finding(path, lineno, "hygiene",
                                        "bare 'except:' also catches KeyboardInterrupt/SystemExit; name the exception"))
            if PY_CLEANUP_EXCEPT_RE.match(text):
                continue
            if PY_EXCEPT_PASS_RE.match(text) or (
                    PY_EXCEPT_OPEN_RE.match(text) and nxt is not None and PY_PASS_RE.match(nxt[1])):
                findings.append(Finding(path, lineno, "hygiene",
                                        "'except ...: pass' swallows the exception; handle it, re-raise it, "
                                        "or log why it is safe to ignore"))
    return findings


def check_hygiene(added: Dict[str, List[Tuple[int, str]]], head_text) -> Tuple[List[Finding], List[str]]:
    findings: List[Finding] = []
    notices: List[str] = []
    yaml_mod = None
    try:
        import yaml as yaml_mod  # type: ignore
    except ImportError:
        yaml_mod = None
    yaml_skipped = False
    for path, lines in sorted(added.items()):
        if path in SELF_PATHS:
            continue
        for lineno, text in lines:
            if CONFLICT_RE.match(text):
                findings.append(Finding(path, lineno, "hygiene", "merge-conflict marker"))
            for pattern, what in SECRET_PATTERNS:
                if pattern.search(text):
                    findings.append(Finding(path, lineno, "hygiene",
                                            f"looks like {what}; never commit credentials"))
            if path.endswith(".py") and not is_test(path) and DEBUGGER_RE.search(text):
                findings.append(Finding(path, lineno, "hygiene", "debugger leftover"))
        if not is_test(path):
            findings += _swallowed(path, lines)
        if path.endswith((".yml", ".yaml")):
            text = head_text(path)
            if text is None or any(m in text for m in TEMPLATE_MARKERS):
                continue
            if yaml_mod is None:
                yaml_skipped = True
                continue
            try:
                list(yaml_mod.safe_load_all(text))
            except yaml_mod.YAMLError as exc:
                mark = getattr(exc, "problem_mark", None)
                findings.append(Finding(path, (mark.line + 1) if mark else 1, "hygiene",
                                        f"YAML does not parse: {str(exc).splitlines()[0]}"))
        elif path.endswith(".json"):
            text = head_text(path)
            if text is None:
                continue
            try:
                json.loads(text)
            except ValueError as exc:
                findings.append(Finding(path, getattr(exc, "lineno", 1), "hygiene",
                                        f"JSON does not parse: {exc}"))
    if yaml_skipped:
        notices.append("PyYAML is not installed: YAML syntax check skipped (pip install pyyaml)")
    return findings, notices


# --------------------------------------------------------------------------
# driver
# --------------------------------------------------------------------------

def run_gates(repo: str, base: str, head: str, gates: Iterable[str],
              legacy_refined: str = LEGACY_COUNTER_REFINED_SHA) -> Tuple[List[Finding], List[str]]:
    gates = list(gates)
    mb = effective_base(repo, merge_base(repo, base, head), head)
    added = parse_added_lines(changed_diff(repo, mb, head))
    cache: Dict[Tuple[str, str], Optional[str]] = {}

    def text_at(ref: str):
        def get(path: str) -> Optional[str]:
            key = (ref, path)
            if key not in cache:
                cache[key] = show_file(repo, ref, path)
            return cache[key]
        return get

    head_text, base_text = text_at(head), text_at(mb)
    findings: List[Finding] = []
    notices: List[str] = []
    if "destructive" in gates:
        def _is_descendant(ancestor: str, descendant: str) -> bool:
            return ancestor != descendant and is_ancestor(repo, ancestor, descendant)

        def _is_legacy(sha: str) -> bool:
            return is_legacy_counter_commit(repo, sha, legacy_refined)

        findings += check_destructive(added, head_text, range_commits(repo, mb, head),
                                      is_descendant=_is_descendant, is_legacy=_is_legacy)
    if "merge-stop" in gates:
        findings += check_merge_stop(added)
    if "license" in gates:
        findings += check_license(added, base_text, head_text)
    if "hygiene" in gates:
        hyg, notes = check_hygiene(added, head_text)
        findings += hyg
        notices += notes
    findings.sort(key=lambda f: (f.path, f.line, f.gate))
    return findings, notices


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Deterministic review gates over the lines a change adds (Spec 11.06).")
    parser.add_argument("--base", required=True, help="base ref, e.g. origin/2.11.0")
    parser.add_argument("--head", default="HEAD", help="head ref (default HEAD)")
    parser.add_argument("--gate", action="append", choices=("all",) + GATE_NAMES,
                        help="gate to run; repeatable (default all)")
    parser.add_argument("--repo", default=".", help="repository path (default .)")
    args = parser.parse_args(argv)
    gates = GATE_NAMES if not args.gate or "all" in args.gate else tuple(args.gate)
    try:
        findings, notices = run_gates(args.repo, args.base, args.head, gates)
    except GitError as exc:
        print(f"review_gates: {exc}", file=sys.stderr)
        return 2
    for note in notices:
        print(f"review_gates: notice: {note}", file=sys.stderr)
    for f in findings:
        print(f.render())
    print(f"review_gates: {len(findings)} finding(s) from gate(s) {', '.join(gates)}", file=sys.stderr)
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main())
