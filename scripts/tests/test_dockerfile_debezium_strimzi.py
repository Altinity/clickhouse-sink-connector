"""Offline checks for the Strimzi Debezium Dockerfile and its license notices.

These tests read repository files only: standard library, no network, no
container runtime.
"""

from __future__ import annotations

import re
import shlex
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DOCKERFILE_REL = "sink-connector/docker/Dockerfile-debezium-on-strimzi-image"
NOTICES_REL = "THIRD_PARTY_NOTICES.md"

# The Confluent registry SERVER jar is Confluent Community License 1.0, not OSI
# open source; the client/serializer jars used by the Avro converter are
# Apache-2.0.
FORBIDDEN_SCHEMA_REGISTRY_SERVER_RE = re.compile(
    r"kafka-schema-registry(?:-(?!client(?:[-/]|$))|/)"
)
CONFLUENT_530_ARTIFACT_RE = re.compile(r"io/confluent/[^\s'\"]+/5\.3\.0/")

CONFLUENT_721_JARS = (
    "kafka-connect-avro-converter",
    "kafka-connect-avro-data",
    "kafka-avro-serializer",
    "kafka-schema-serializer",
    "kafka-schema-converter",
    "kafka-schema-registry-client",
    "common-config",
    "common-utils",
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


def is_forbidden_schema_registry_server(text: str) -> bool:
    """True when text names the registry server jar (not the -client jar)."""
    return FORBIDDEN_SCHEMA_REGISTRY_SERVER_RE.search(text) is not None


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


def curl_downloads(run_text: str) -> list[tuple[str, str]]:
    """(output path, URL) pairs for every curl --output download in a RUN."""
    downloads: list[tuple[str, str]] = []
    for args in curl_invocations(run_text):
        output = None
        for index, arg in enumerate(args):
            if arg in ("--output", "-o") and index + 1 < len(args):
                output = args[index + 1]
            elif arg.startswith(("http://", "https://")) and output is not None:
                downloads.append((output, arg))
    return downloads


class DockerfileDebeziumStrimziTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.dockerfile_text = (REPO_ROOT / DOCKERFILE_REL).read_text(encoding="utf-8")
        cls.notices_text = (REPO_ROOT / NOTICES_REL).read_text(encoding="utf-8")
        cls.runs = active_run_lines(cls.dockerfile_text)

    def _kafka_images_section(self) -> list[str]:
        lines = self.notices_text.splitlines()
        header_index = None
        for index, line in enumerate(lines):
            if line.startswith("Kafka images ("):
                header_index = index
                break
        self.assertIsNotNone(header_index, "THIRD_PARTY_NOTICES.md has no 'Kafka images (' section header")
        section = [lines[header_index]]
        for line in lines[header_index + 1:]:
            if line.startswith("#"):
                break
            section.append(line)
        return section

    def test_no_active_run_downloads_schema_registry_server_jar(self) -> None:
        offenders = [
            f"{DOCKERFILE_REL}:{lineno}: {run_text}"
            for lineno, run_text in self.runs
            if is_forbidden_schema_registry_server(run_text)
        ]
        self.assertEqual(offenders, [], "active RUN names the registry server jar")

    def test_schema_registry_server_regex_rejects_server_and_accepts_client(self) -> None:
        self.assertTrue(is_forbidden_schema_registry_server("kafka-schema-registry-5.3.0.jar"))
        self.assertTrue(is_forbidden_schema_registry_server("kafka-schema-registry-7.2.1.jar"))
        self.assertTrue(is_forbidden_schema_registry_server("io/confluent/kafka-schema-registry/7.2.1/"))
        self.assertFalse(is_forbidden_schema_registry_server("kafka-schema-registry-client-7.2.1.jar"))
        self.assertFalse(is_forbidden_schema_registry_server("io/confluent/kafka-schema-registry-client/7.2.1/"))

    def test_no_active_run_downloads_confluent_5_3_0_artifacts(self) -> None:
        offenders = [
            f"{DOCKERFILE_REL}:{lineno}: {run_text}"
            for lineno, run_text in self.runs
            if CONFLUENT_530_ARTIFACT_RE.search(run_text)
        ]
        self.assertEqual(offenders, [], "active RUN downloads an io/confluent .../5.3.0/ artifact")

    def test_every_active_curl_passes_fail_flag(self) -> None:
        curls = [
            (lineno, args)
            for lineno, run_text in self.runs
            for args in curl_invocations(run_text)
        ]
        self.assertTrue(curls, f"no active curl invocation found in {DOCKERFILE_REL}")
        missing = [
            f"{DOCKERFILE_REL}:{lineno}: {args}"
            for lineno, args in curls
            if not curl_has_fail_flag(args)
        ]
        self.assertEqual(missing, [], "curl without -fsSL/--fail hides HTTP errors at build time")

    def test_every_active_curl_has_retry_and_timeout_hardening(self) -> None:
        for lineno, run_text in self.runs:
            for args in curl_invocations(run_text):
                self.assertTrue(
                    curl_has_hardening(args),
                    f"{DOCKERFILE_REL}:{lineno}: curl missing hardened retry/timeout flags: {args}",
                )

    def test_all_confluent_7_2_1_apache_jars_are_downloaded(self) -> None:
        downloads = [
            (out, url)
            for _, run_text in self.runs
            for out, url in curl_downloads(run_text)
        ]
        for name in CONFLUENT_721_JARS:
            expected_url = (
                f"https://packages.confluent.io/maven/io/confluent/{name}/7.2.1/{name}-7.2.1.jar"
            )
            expected_output = f"/opt/kafka/libs/{name}-7.2.1.jar"
            matching = [
                (out, url)
                for out, url in downloads
                if out == expected_output and url == expected_url
            ]
            self.assertTrue(
                matching,
                f"missing active RUN download {expected_url} -> {expected_output}",
            )

    def test_notices_header_names_the_strimzi_debezium_dockerfile(self) -> None:
        header = self._kafka_images_section()[0]
        self.assertIn("sink-connector/docker/Dockerfile-sink-on-*", header)
        self.assertIn("Dockerfile-debezium-on-strimzi-image", header)

    def test_notices_lists_all_eight_confluent_7_2_1_jars_as_apache_2_0(self) -> None:
        rows = [
            [cell.strip() for cell in line.strip().strip("|").split("|")]
            for line in self._kafka_images_section()
            if line.strip().startswith("|")
        ]
        for name in CONFLUENT_721_JARS:
            component = f"io.confluent:{name}:7.2.1"
            matches = [cells for cells in rows if cells and cells[0] == component]
            self.assertEqual(
                len(matches),
                1,
                f"THIRD_PARTY_NOTICES.md Kafka images table: expected one row for {component}",
            )
            self.assertGreaterEqual(len(matches[0]), 3)
            self.assertEqual(
                matches[0][1],
                "Apache-2.0",
                f"{component} is not marked Apache-2.0 in THIRD_PARTY_NOTICES.md",
            )

    def test_notices_confluent_rows_are_alphabetical(self) -> None:
        components = [
            cells[0]
            for cells in (
                [cell.strip() for cell in line.strip().strip("|").split("|")]
                for line in self._kafka_images_section()
                if line.strip().startswith("| io.confluent:")
            )
        ]
        self.assertEqual(components, sorted(components))


if __name__ == "__main__":
    unittest.main()
