"""Offline checks for the Strimzi sink Dockerfile.

These tests read the repository file only: standard library, no network, no
container runtime.

Run with:
    python3 -m unittest discover -s scripts/tests -v
"""

from __future__ import annotations

import re
import shlex
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DOCKERFILE_REL = "sink-connector/docker/Dockerfile-sink-on-strimzi-image"

# kafka-serde-tools-package 7.2.1 declares <packaging>pom</packaging> in its POM
# and publishes no jar at that version; the jar URL returns HTTP 404.
SERDE_TOOLS_JAR_RE = re.compile(r"kafka-serde-tools-package[^\s'\"]*\.jar")

# The Confluent registry SERVER jar is Confluent Community License 1.0, not OSI
# open source; the client/serializer jars used by the Avro converter are
# Apache-2.0.
FORBIDDEN_SCHEMA_REGISTRY_SERVER_RE = re.compile(
    r"kafka-schema-registry(?:-(?!client(?:[-/]|$))|/)"
)

CONFLUENT_URL_PREFIX = "https://packages.confluent.io/maven/io/confluent/"
CONFLUENT_721_URL_RE = re.compile(
    r"^https://packages\.confluent\.io/maven/io/confluent/"
    r"(?P<name>[a-z0-9-]+)/7\.2\.1/(?P=name)-7\.2\.1\.jar$"
)

HARDENED_CURL_FLAGS = (
    ("--retry", "5"),
    ("--retry-connrefused",),
    ("--retry-all-errors",),
    ("--connect-timeout", "30"),
    ("--max-time", "600"),
)


def active_run_lines(text: str) -> list[tuple[int, str]]:
    """Return (1-based starting line number, joined text) for active RUN lines.

    Comment lines are dropped; backslash continuations are joined so a RUN
    whose curl call sits on a continuation line is still inspected as one line.
    """
    runs: list[tuple[int, str]] = []
    buffer: list[str] = []
    start = 0
    for lineno, raw in enumerate(text.splitlines(), 1):
        stripped = raw.strip()
        if not buffer:
            if not stripped or stripped.startswith("#"):
                continue
            start = lineno
        if stripped.endswith("\\"):
            buffer.append(stripped[:-1].rstrip())
            continue
        buffer.append(stripped)
        logical = " ".join(part for part in buffer if part)
        buffer = []
        instruction = logical.split(None, 1)
        if instruction and instruction[0].upper() == "RUN":
            runs.append((start, instruction[1] if len(instruction) > 1 else ""))
    return runs


def curl_invocations(run_text: str) -> list[list[str]]:
    """Arguments (without the command word) of each curl invocation in a RUN."""
    tokens = shlex.split(run_text, posix=True)
    invocations: list[list[str]] = []
    current: list[str] | None = None
    for token in tokens:
        if token == "curl":
            if current is not None:
                invocations.append(current)
            current = []
        elif current is not None:
            if token in ("&&", "||", ";", "|"):
                invocations.append(current)
                current = None
            else:
                current.append(token)
    if current is not None:
        invocations.append(current)
    return invocations


def curl_urls(args: list[str]) -> list[str]:
    return [arg for arg in args if arg.startswith(("http://", "https://"))]


def is_confluent_curl(args: list[str]) -> bool:
    return any(url.startswith(CONFLUENT_URL_PREFIX) for url in curl_urls(args))


def curl_has_fail_flag(args: list[str]) -> bool:
    """True when curl fails loudly on HTTP errors (-fsSL or --fail)."""
    for arg in args:
        if arg == "--fail":
            return True
        if arg.startswith("-") and not arg.startswith("--") and set("fsSL").issubset(arg[1:]):
            return True
    return False


def curl_has_hardening(args: list[str]) -> bool:
    """True when curl carries retry and timeout bounds."""
    for flag in HARDENED_CURL_FLAGS:
        if len(flag) == 1:
            if flag[0] not in args:
                return False
        elif not any(
            args[index] == flag[0]
            and index + 1 < len(args)
            and args[index + 1] == flag[1]
            for index in range(len(args))
        ):
            return False
    return True


def curl_has_hardened_flags(args: list[str]) -> bool:
    """True when curl fails loudly and bounds retries and timeouts."""
    return curl_has_fail_flag(args) and curl_has_hardening(args)


def is_serde_tools_jar(text: str) -> bool:
    """True when text names a kafka-serde-tools-package jar artifact."""
    return SERDE_TOOLS_JAR_RE.search(text) is not None


def is_forbidden_schema_registry_server(text: str) -> bool:
    """True when text names the registry server jar (not the -client jar)."""
    return FORBIDDEN_SCHEMA_REGISTRY_SERVER_RE.search(text) is not None


class DockerfileSinkStrimziTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.dockerfile_text = (REPO_ROOT / DOCKERFILE_REL).read_text(encoding="utf-8")
        cls.runs = active_run_lines(cls.dockerfile_text)
        cls.curls = [
            (lineno, args)
            for lineno, run_text in cls.runs
            for args in curl_invocations(run_text)
        ]

    def test_no_active_run_downloads_serde_tools_package_jar(self) -> None:
        offenders = [
            f"{DOCKERFILE_REL}:{lineno}: {run_text}"
            for lineno, run_text in self.runs
            if is_serde_tools_jar(run_text)
        ]
        self.assertEqual(offenders, [], "active RUN downloads the nonexistent kafka-serde-tools-package jar")

    def test_serde_tools_jar_helper_rejects_jar_urls(self) -> None:
        self.assertTrue(is_serde_tools_jar("kafka-serde-tools-package-7.2.1.jar"))
        self.assertTrue(
            is_serde_tools_jar(
                "https://packages.confluent.io/maven/io/confluent/"
                "kafka-serde-tools-package/7.2.1/kafka-serde-tools-package-7.2.1.jar"
            )
        )
        self.assertFalse(is_serde_tools_jar("kafka-serde-tools-package-7.2.1.pom"))
        self.assertFalse(is_serde_tools_jar("kafka-avro-serializer-7.2.1.jar"))

    def test_no_active_run_downloads_schema_registry_server_jar(self) -> None:
        offenders = [
            f"{DOCKERFILE_REL}:{lineno}: {run_text}"
            for lineno, run_text in self.runs
            if is_forbidden_schema_registry_server(run_text)
        ]
        self.assertEqual(offenders, [], "active RUN names the registry server jar")

    def test_schema_registry_server_regex_rejects_server_and_accepts_client(self) -> None:
        self.assertTrue(is_forbidden_schema_registry_server("kafka-schema-registry-7.2.1.jar"))
        self.assertTrue(is_forbidden_schema_registry_server("io/confluent/kafka-schema-registry/7.2.1/"))
        self.assertFalse(is_forbidden_schema_registry_server("kafka-schema-registry-client-7.2.1.jar"))
        self.assertFalse(is_forbidden_schema_registry_server("io/confluent/kafka-schema-registry-client/7.2.1/"))

    def test_every_active_confluent_curl_uses_hardened_flags(self) -> None:
        confluent = [(lineno, args) for lineno, args in self.curls if is_confluent_curl(args)]
        self.assertTrue(confluent, f"no active Confluent curl invocation found in {DOCKERFILE_REL}")
        for lineno, args in confluent:
            self.assertTrue(
                curl_has_hardened_flags(args),
                f"{DOCKERFILE_REL}:{lineno}: Confluent curl missing hardened flags: {args}",
            )
            self.assertIn(
                "--output",
                args,
                f"{DOCKERFILE_REL}:{lineno}: Confluent curl must use --output: {args}",
            )

    def test_curl_hardening_helper_rejects_bare_curl_l(self) -> None:
        bare = shlex.split(
            "-L --output /tmp/x.jar https://packages.confluent.io/maven/io/confluent/"
            "kafka-avro-serializer/7.2.1/kafka-avro-serializer-7.2.1.jar"
        )
        self.assertFalse(curl_has_fail_flag(bare), "bare curl -L must be rejected")
        self.assertFalse(curl_has_hardened_flags(bare), "bare curl -L must be rejected")
        hardened = shlex.split(
            "-fsSL --retry 5 --retry-connrefused --retry-all-errors "
            "--connect-timeout 30 --max-time 600 --output /tmp/x.jar "
            "https://packages.confluent.io/maven/io/confluent/"
            "kafka-avro-serializer/7.2.1/kafka-avro-serializer-7.2.1.jar"
        )
        self.assertTrue(curl_has_fail_flag(hardened))
        self.assertTrue(curl_has_hardening(hardened))
        self.assertTrue(curl_has_hardened_flags(hardened))

    def test_every_active_confluent_download_targets_7_2_1(self) -> None:
        confluent = [(lineno, args) for lineno, args in self.curls if is_confluent_curl(args)]
        self.assertTrue(confluent, f"no active Confluent curl invocation found in {DOCKERFILE_REL}")
        for lineno, args in confluent:
            urls = curl_urls(args)
            self.assertEqual(
                len(urls),
                1,
                f"{DOCKERFILE_REL}:{lineno}: expected one Confluent URL, got {urls}",
            )
            self.assertRegex(
                urls[0],
                CONFLUENT_721_URL_RE,
                f"{DOCKERFILE_REL}:{lineno}: Confluent download does not target 7.2.1: {urls[0]}",
            )


if __name__ == "__main__":
    unittest.main()
