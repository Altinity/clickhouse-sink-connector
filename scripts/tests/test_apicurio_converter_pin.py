"""Regression tests for the Apicurio converter pin (Issue #11).

The Kafka Connect images download
``io.apicurio:apicurio-registry-distro-connect-converter`` from Maven Central
and THIRD_PARTY_NOTICES.md records its license. 2.1.5.Final bundles
apicurio-common-rest-client 0.1.5.Final, which throws
ArrayIndexOutOfBoundsException when several Kafka Connect tasks start at once
(Apicurio #2637). 2.3.0.Final bundles apicurio-common-rest-client 0.1.13.Final
with the fix.

These tests are offline: they only parse the Dockerfiles and the notices file.
ENV-SETUP: none-required (stdlib only; no network, no Docker).
Run with ``python3 -m unittest discover -s scripts/tests -v``.
"""

import os
import re
import unittest

REPO_ROOT = os.path.dirname(
    os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
DOCKER_DIR = os.path.join(REPO_ROOT, "sink-connector", "docker")
NOTICES = os.path.join(REPO_ROOT, "THIRD_PARTY_NOTICES.md")

CONVERTER_ARTIFACT = "apicurio-registry-distro-connect-converter"
MIN_VERSION = (2, 3, 0)

# The Dockerfiles we ship. Dockerfile-debezium-on-strimzi-image is intentionally
# absent: its apicurio line is commented out.
DOCKERFILES = (
    "Dockerfile-sink-on-debezium-base-image",
    "Dockerfile-sink-on-graalvm-image",
    "Dockerfile-sink-on-strimzi-image",
)

URL_RE = re.compile(
    r"https://repo1\.maven\.org/maven2/io/apicurio/"
    + re.escape(CONVERTER_ARTIFACT)
    + r"/(?P<version>\d+\.\d+\.\d+[0-9A-Za-z.-]*)/"
    + re.escape(CONVERTER_ARTIFACT)
    + r"-(?P<file_version>\d+\.\d+\.\d+[0-9A-Za-z.-]*)\.tar\.gz"
)

NOTICE_ROW_RE = re.compile(
    r"^\|\s*io\.apicurio:"
    + re.escape(CONVERTER_ARTIFACT)
    + r":(?P<version>[^|\s]+)\s*\|\s*Apache-2\.0\s*\|\s*"
    r"https://github\.com/Apicurio/apicurio-registry/blob/"
    r"(?P<url_version>[^/|\s]+)/LICENSE\s*\|$",
    re.MULTILINE,
)


def active_instructions(path):
    """Return [(start_line, text)] for each non-comment instruction.

    Comment lines are dropped before line-continuation joining, as the Docker
    builder does, so a commented-out RUN can never satisfy a check.
    """
    instructions = []
    start = None
    buf = []
    with open(path, encoding="utf-8") as fh:
        for lineno, raw in enumerate(fh, 1):
            line = raw.rstrip("\n")
            if not buf:
                stripped = line.strip()
                if not stripped or stripped.startswith("#"):
                    continue
                start = lineno
            buf.append(line)
            if not line.rstrip().endswith("\\"):
                instructions.append((start, "\n".join(buf)))
                start = None
                buf = []
    if buf:
        instructions.append((start, "\n".join(buf)))
    return instructions


def converter_urls(path):
    """Return [(lineno, version, file_version)] for active converter URLs."""
    found = []
    for lineno, text in active_instructions(path):
        for match in URL_RE.finditer(text):
            found.append(
                (lineno, match.group("version"), match.group("file_version")))
    return found


def numeric(version):
    parts = version.split(".")
    return tuple(int(part) for part in parts[:3])


class ApicurioConverterPinTest(unittest.TestCase):
    def dockerfile_path(self, name):
        return os.path.join(DOCKER_DIR, name)

    def pinned_versions(self):
        versions = {}
        for name in DOCKERFILES:
            versions[name] = {
                version for _, version, _ in
                converter_urls(self.dockerfile_path(name))}
        return versions

    def test_parser_ignores_commented_out_instructions(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp_dir:
            tmp_path = os.path.join(tmp_dir, "Dockerfile")
            with open(tmp_path, "w", encoding="utf-8") as fh:
                fh.write(
                    "# RUN curl https://repo1.maven.org/maven2/io/apicurio/"
                    + CONVERTER_ARTIFACT + "/2.1.5.Final/"
                    + CONVERTER_ARTIFACT + "-2.1.5.Final.tar.gz\n"
                    "RUN curl https://repo1.maven.org/maven2/io/apicurio/"
                    + CONVERTER_ARTIFACT + "/2.3.0.Final/"
                    + CONVERTER_ARTIFACT + "-2.3.0.Final.tar.gz \\\n"
                    "    && tar xvfz x.tgz\n")
            self.assertEqual(
                converter_urls(tmp_path), [(2, "2.3.0.Final", "2.3.0.Final")])

    def test_each_dockerfile_downloads_the_converter(self):
        for name, versions in self.pinned_versions().items():
            with self.subTest(dockerfile=name):
                self.assertTrue(
                    versions,
                    "%s has no active %s URL" % (name, CONVERTER_ARTIFACT))

    def test_url_version_matches_archive_filename(self):
        for name in DOCKERFILES:
            for lineno, version, file_version in converter_urls(
                    self.dockerfile_path(name)):
                with self.subTest(dockerfile=name, line=lineno):
                    self.assertEqual(version, file_version)

    def test_converter_version_is_at_least_2_3_0(self):
        # Apicurio #2637 (ArrayIndexOutOfBoundsException with multiple Kafka
        # Connect tasks) is fixed in 2.3.0.Final, which bundles the fixed
        # apicurio-common-rest-client.
        for name in DOCKERFILES:
            for lineno, version, _ in converter_urls(
                    self.dockerfile_path(name)):
                with self.subTest(dockerfile=name, line=lineno,
                                  version=version):
                    self.assertGreaterEqual(
                        numeric(version), MIN_VERSION,
                        "%s:%d pins %s; need >= 2.3.0.Final (Apicurio #2637)"
                        % (name, lineno, version))

    def test_all_dockerfiles_pin_the_same_version(self):
        versions = self.pinned_versions()
        distinct = set()
        for found in versions.values():
            distinct |= found
        self.assertEqual(
            len(distinct), 1,
            "Dockerfiles disagree on the converter version: %r" % (versions,))

    def test_third_party_notices_lists_pinned_version_and_license(self):
        versions = set()
        for found in self.pinned_versions().values():
            versions |= found
        self.assertEqual(len(versions), 1)
        pinned = versions.pop()

        with open(NOTICES, encoding="utf-8") as fh:
            text = fh.read()
        rows = list(NOTICE_ROW_RE.finditer(text))
        self.assertEqual(
            len(rows), 1,
            "THIRD_PARTY_NOTICES.md must have exactly one %s row, found %d"
            % (CONVERTER_ARTIFACT, len(rows)))
        row = rows[0]
        self.assertEqual(row.group("version"), pinned)
        self.assertEqual(row.group("url_version"), pinned)


if __name__ == "__main__":
    unittest.main()
