"""Unit tests for Strimzi Helm chart ClickHouse password Secret support (#55).

Pure stdlib so the suite runs under spec-governance.yml without PyYAML. When
`helm` is installed on PATH, the template rendering tests also execute
`helm template` directly against the chart.

Run with:
    python3 -m unittest discover -s scripts/tests -v
"""

from __future__ import annotations

import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
HELM_DIR = REPO_ROOT / "sink-connector" / "deploy" / "helm"
CHART_DIR = HELM_DIR / "altinity-sink-connector"
VALUES_YAML = CHART_DIR / "values.yaml"
CONNECT_TEMPLATE = CHART_DIR / "templates" / "sink-kafkaconnect.yaml"
CONNECTOR_TEMPLATE = CHART_DIR / "templates" / "sink-kafkaconnector.yaml"
README_MD = HELM_DIR / "README.md"

DIR_PROVIDER_CLASS = "org.apache.kafka.common.config.provider.DirectoryConfigProvider"
EXT_CONFIG_PREFIX = "/opt/kafka/external-configuration/"


def strip_chart_dependencies(text: str) -> str:
    """Return Chart.yaml text with its top-level ``dependencies:`` block removed.

    The chart declares bitnami ``kafka`` and ``schema-registry`` dependencies
    that are not vendored into ``charts/``, so ``helm template`` refuses to
    run without ``helm dependency build``. These tests only render the chart's
    own templates and do not use the subcharts, so the block is stripped from
    a temporary copy of Chart.yaml (never from the repository file).
    """
    lines = text.splitlines(keepends=True)
    kept: list[str] = []
    skipping = False
    for line in lines:
        if not skipping and re.match(r"^dependencies:\s*(#.*)?$", line):
            skipping = True
            continue
        if skipping:
            # Indented entries, blank lines and comments belong to the block;
            # the next unindented, non-comment line starts a new top-level key.
            if line.strip() == "" or line[:1] in (" ", "\t") or line.startswith("#"):
                continue
            skipping = False
        kept.append(line)
    return "".join(kept)


class StrimziHelmSecretChartTests(unittest.TestCase):
    def setUp(self) -> None:
        self.values = VALUES_YAML.read_text(encoding="utf-8")
        self.connect = CONNECT_TEMPLATE.read_text(encoding="utf-8")
        self.connector = CONNECTOR_TEMPLATE.read_text(encoding="utf-8")
        self.readme = README_MD.read_text(encoding="utf-8")

    def test_values_defines_secret_keys_and_preserves_legacy_pass(self) -> None:
        self.assertRegex(self.values, r"(?m)^\s{6}pass:\s*root\s*$")
        self.assertRegex(self.values, r'(?m)^\s{6}existingSecret:\s*""\s*$')
        self.assertRegex(self.values, r"(?m)^\s{6}passwordKey:\s*password\s*$")

    def test_kafkaconnect_wires_directory_config_provider_and_secret_volume(self) -> None:
        self.assertIn("existingSecret", self.connect)
        self.assertIn("config.providers: directory", self.connect)
        self.assertIn(f"config.providers.directory.class: {DIR_PROVIDER_CLASS}", self.connect)
        self.assertIn("externalConfiguration:", self.connect)
        self.assertIn("volumes:", self.connect)
        self.assertIn("secretName:", self.connect)
        # Kafka 3.1.0 predates EnvVarConfigProvider (added in Kafka 3.5.0 / KIP-887).
        self.assertNotIn("EnvVarConfigProvider", self.connect)
        self.assertNotRegex(self.connect, r"\bnil\b")

    def test_kafkaconnector_uses_directory_placeholder_and_legacy_fallback(self) -> None:
        self.assertIn("existingSecret", self.connector)
        self.assertIn('required "clickhouseSinkConnector.clickhouse.server.passwordKey', self.connector)
        self.assertIn(r'regexMatch "^[-._a-zA-Z0-9]+$"', self.connector)
        self.assertIn(f"${{directory:{EXT_CONFIG_PREFIX}", self.connector)
        self.assertIn('hasKey $chServer "password"', self.connector)
        self.assertIn('kindIs "invalid" $chServer.password', self.connector)
        self.assertIn("$chServer.pass", self.connector)
        # Go text/template has no bare `nil` identifier.
        self.assertNotRegex(self.connector, r"\bnil\b")

    def test_volume_name_matches_between_connect_and_connector_templates(self) -> None:
        connect_match = re.search(r"(?m)^\s+-\s+name:\s*([a-z0-9-]+)\s*$", self.connect)
        self.assertIsNotNone(connect_match, "expected externalConfiguration volume name in sink-kafkaconnect.yaml")
        volume_name = connect_match.group(1)
        expected_ref = f"${{directory:{EXT_CONFIG_PREFIX}{volume_name}:%s}}"
        self.assertIn(expected_ref, self.connector)

    def test_template_whitespace_keeps_document_separators_on_own_line(self) -> None:
        self.assertRegex(self.connect, r"(?m)^---\s*$")
        self.assertNotIn("{{- end }}---", self.connect)
        self.assertNotIn("{{- end }}    clickhouse.server.port:", self.connector)

    def test_readme_documents_secret_setup_without_trailing_newline(self) -> None:
        self.assertIn("existingSecret", self.readme)
        self.assertIn("passwordKey", self.readme)
        self.assertIn("--from-literal", self.readme)
        self.assertIn("DirectoryConfigProvider", self.readme)

    def _helm_template(self, *extra_args: str) -> subprocess.CompletedProcess[str]:
        # Render a temporary copy of the chart whose Chart.yaml has no
        # dependencies and which has no Chart.lock, so `helm template` does not
        # demand `helm dependency build` for the unvendored bitnami subcharts.
        with tempfile.TemporaryDirectory(prefix="strimzi-helm-") as tmp_dir:
            chart_copy = Path(tmp_dir) / CHART_DIR.name
            shutil.copytree(CHART_DIR, chart_copy)
            chart_yaml = chart_copy / "Chart.yaml"
            chart_yaml.write_text(
                strip_chart_dependencies(chart_yaml.read_text(encoding="utf-8")),
                encoding="utf-8",
            )
            chart_lock = chart_copy / "Chart.lock"
            if chart_lock.exists():
                chart_lock.unlink()
            return subprocess.run(
                [
                    "helm",
                    "template",
                    "test-release",
                    str(chart_copy),
                    "-s",
                    "templates/sink-kafkaconnect.yaml",
                    "-s",
                    "templates/sink-kafkaconnector.yaml",
                    *extra_args,
                ],
                capture_output=True,
                text=True,
                check=False,
            )

    @unittest.skipUnless(shutil.which("helm"), "helm is not installed in this environment")
    def test_helm_template_default_uses_pass_and_omits_provider(self) -> None:
        proc = self._helm_template()
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn('clickhouse.server.password: "root"', proc.stdout)
        self.assertNotIn("externalConfiguration:", proc.stdout)
        self.assertNotIn("config.providers:", proc.stdout)

    @unittest.skipUnless(shutil.which("helm"), "helm is not installed in this environment")
    def test_helm_template_password_override_and_empty_password(self) -> None:
        override = self._helm_template("--set", "clickhouseSinkConnector.clickhouse.server.password=custom-pw")
        self.assertEqual(override.returncode, 0, override.stderr)
        self.assertIn('clickhouse.server.password: "custom-pw"', override.stdout)

        empty = self._helm_template("--set", "clickhouseSinkConnector.clickhouse.server.password=")
        self.assertEqual(empty.returncode, 0, empty.stderr)
        self.assertIn('clickhouse.server.password: ""', empty.stdout)

    @unittest.skipUnless(shutil.which("helm"), "helm is not installed in this environment")
    def test_helm_template_existing_secret_overrides_plaintext_and_mounts_volume(self) -> None:
        proc = self._helm_template(
            "--set", "clickhouseSinkConnector.clickhouse.server.existingSecret=ch-creds",
            "--set", "clickhouseSinkConnector.clickhouse.server.passwordKey=ch-pass",
            "--set", "clickhouseSinkConnector.clickhouse.server.password=should-not-appear",
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertNotIn("should-not-appear", proc.stdout)
        self.assertIn('secretName: "ch-creds"', proc.stdout)
        self.assertIn(f"config.providers.directory.class: {DIR_PROVIDER_CLASS}", proc.stdout)
        self.assertIn(
            f'clickhouse.server.password: "${{directory:{EXT_CONFIG_PREFIX}clickhouse-credentials:ch-pass}}"',
            proc.stdout,
        )

    @unittest.skipUnless(shutil.which("helm"), "helm is not installed in this environment")
    def test_helm_template_rejects_empty_or_invalid_password_key(self) -> None:
        empty_key = self._helm_template(
            "--set", "clickhouseSinkConnector.clickhouse.server.existingSecret=ch-creds",
            "--set", "clickhouseSinkConnector.clickhouse.server.passwordKey=",
        )
        self.assertNotEqual(empty_key.returncode, 0)
        # The failure must be the passwordKey validation, not an unrelated
        # Helm error (e.g. a missing chart dependency).
        self.assertIn("passwordKey", empty_key.stderr + empty_key.stdout)

        bad_key = self._helm_template(
            "--set", "clickhouseSinkConnector.clickhouse.server.existingSecret=ch-creds",
            "--set", "clickhouseSinkConnector.clickhouse.server.passwordKey=bad:key",
        )
        self.assertNotEqual(bad_key.returncode, 0)
        self.assertIn("passwordKey", bad_key.stderr + bad_key.stdout)


if __name__ == "__main__":
    unittest.main()
