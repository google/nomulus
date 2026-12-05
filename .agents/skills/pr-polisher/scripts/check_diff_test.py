#!/usr/bin/env python3
# Copyright 2026 The Nomulus Authors. All Rights Reserved.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

import os
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check_diff


class CheckDiffTest(unittest.TestCase):

    def test_parse_k8s_memory_bytes(self):
        self.assertEqual(check_diff.parse_k8s_memory_bytes('"2Gi"'), 2 * 1024**3)
        self.assertEqual(check_diff.parse_k8s_memory_bytes("1.5Gi"), int(1.5 * 1024**3))
        self.assertEqual(check_diff.parse_k8s_memory_bytes("700Mi"), 700 * 1024**2)
        self.assertEqual(check_diff.parse_k8s_memory_bytes("512M"), 512 * 1000**2)
        self.assertIsNone(check_diff.parse_k8s_memory_bytes("not-a-size"))

    def test_parse_max_ram_percentage_ignores_comments(self):
        script = (
            "# -XX:MaxRAMPercentage=75.0\n"
            "JVM_OPTS=(\n"
            "  -XX:InitialRAMPercentage=50.0\n"
            "  -XX:MaxRAMPercentage=50.0\n"
            ")\n"
        )
        self.assertEqual(check_diff.parse_max_ram_percentage(script), 50.0)

    def test_find_gke_memory_issues_flags_requests_at_or_below_max_heap(self):
        manifest = """
apiVersion: apps/v1
kind: Deployment
spec:
  template:
    spec:
      containers:
      - name: backend
        image: gcr.io/GCP_PROJECT/nomulus
        resources:
          requests:
            memory: "2Gi"
          limits:
            memory: "4Gi"
      - name: frontend
        image: gcr.io/GCP_PROJECT/nomulus
        resources:
          requests:
            memory: "3Gi"
          limits:
            memory: "4Gi"
      - name: proxy
        image: gcr.io/GCP_PROJECT/proxy
        resources:
          requests:
            memory: "350Mi"
          limits:
            memory: "512Mi"
"""
        issues = check_diff.find_gke_memory_issues("jetty/kubernetes/test.yaml", manifest, 50.0)
        self.assertEqual(len(issues), 1)
        self.assertIn("Container 'backend'", issues[0])
        self.assertIn("requests.memory=2Gi", issues[0])

    def test_find_gke_memory_issues_respects_container_jdk_java_options_override(self):
        manifest = """
apiVersion: apps/v1
kind: Deployment
spec:
  template:
    spec:
      containers:
      - name: custom
        image: gcr.io/GCP_PROJECT/nomulus
        resources:
          requests:
            memory: "2.5Gi"
          limits:
            memory: "4Gi"
        env:
        - name: JDK_JAVA_OPTIONS
          value: "-XX:MaxRAMPercentage=70.0"
"""
        issues = check_diff.find_gke_memory_issues("jetty/kubernetes/custom.yaml", manifest, 50.0)
        self.assertEqual(len(issues), 1)
        self.assertIn("70%", issues[0])

    def test_find_servlet_stream_dual_injections_flags_optional_json_plus_param(self):
        java_source = """
@Action(service = Service.CONSOLE, path = "/console-api/test")
public class BadAction {
  @Inject
  BadAction(
      @Parameter("registrar") Optional<Registrar> registrar,
      @OptionalJsonPayload Optional<JsonElement> payload) {}
}
"""
        bindings = check_diff.find_servlet_stream_dual_injections(
            java_source, frozenset({"registrar", "contact"})
        )
        self.assertEqual(bindings, ['@Parameter("registrar")', "@OptionalJsonPayload"])

    def test_find_servlet_stream_dual_injections_flags_field_and_ctor_combo(self):
        java_source = """
@Action(service = Service.CONSOLE, path = "/console-api/test")
public class BadFieldAction {
  @Inject @Payload byte[] rawBody;

  @Inject
  BadFieldAction(@OptionalJsonPayload Optional<JsonElement> payload) {}
}
"""
        bindings = check_diff.find_servlet_stream_dual_injections(
            java_source, frozenset({"registrar"})
        )
        self.assertEqual(bindings, ["@Payload", "@OptionalJsonPayload"])

    def test_find_servlet_stream_dual_injections_allows_single_binding_and_modules(self):
        good_action = """
@Action(service = Service.CONSOLE, path = "/console-api/test")
public class GoodAction {
  // Never inject @Parameter("registrar") alongside @OptionalJsonPayload.
  @Inject
  GoodAction(
      @Parameter("registrarId") String registrarId,
      @OptionalJsonPayload Optional<JsonElement> payload) {}
}
"""
        module_source = """
@Module
public final class FakeModule {
  @Provides
  @Parameter("registrar")
  static Optional<Registrar> provideRegistrar(@OptionalJsonPayload Optional<JsonElement> p) {
    return Optional.empty();
  }
}
"""
        self.assertEqual(
            check_diff.find_servlet_stream_dual_injections(
                good_action, frozenset({"registrar", "contact"})
            ),
            [],
        )
        self.assertEqual(
            check_diff.find_servlet_stream_dual_injections(
                module_source, frozenset({"registrar", "contact"})
            ),
            [],
        )

    def test_discover_payload_backed_parameters_scans_repo_modules(self):
        repo_root = os.path.abspath(
            os.path.join(os.path.dirname(__file__), "..", "..", "..", "..")
        )
        params = check_diff.discover_payload_backed_parameters(repo_root)
        self.assertIn("registrar", params)
        self.assertIn("contact", params)
        self.assertIn("bulkTransferDomainNames", params)
        self.assertNotIn("registrarId", params)

    def test_check_gke_memory_requests_checks_manifests_when_start_sh_changes(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            os.makedirs(os.path.join(tmpdir, "jetty", "kubernetes"))
            with open(os.path.join(tmpdir, "jetty", "start.sh"), "w", encoding="utf-8") as f:
                f.write("-XX:MaxRAMPercentage=60.0\n")
            with open(
                os.path.join(tmpdir, "jetty", "kubernetes", "nomulus-test.yaml"),
                "w",
                encoding="utf-8",
            ) as f:
                f.write(
                    "containers:\n"
                    "- name: test\n"
                    "  image: gcr.io/GCP_PROJECT/nomulus\n"
                    "  resources:\n"
                    "    requests:\n"
                    "      memory: \"2Gi\"\n"
                    "    limits:\n"
                    "      memory: \"4Gi\"\n"
                )
            prev_warnings = check_diff.warnings_found
            try:
                check_diff.check_gke_memory_requests(["jetty/start.sh"], root_dir=tmpdir)
                self.assertEqual(check_diff.warnings_found, prev_warnings + 1)
            finally:
                check_diff.warnings_found = prev_warnings

    def test_get_diff_base_handles_shallow_or_unrelated_remote_refs(self):
        def fake_run_cmd(cmd):
            if cmd == "git merge-base HEAD refs/remotes/upstream/master":
                raise subprocess.CalledProcessError(1, cmd)
            if cmd == "git merge-base HEAD refs/remotes/origin/master":
                return "abc123"
            if cmd == "git rev-parse HEAD":
                return "def456"
            raise AssertionError(f"Unexpected cmd: {cmd}")

        with (
            mock.patch.object(check_diff, "ref_exists", return_value=True),
            mock.patch.object(check_diff, "run_cmd", side_effect=fake_run_cmd),
        ):
            self.assertEqual(check_diff.get_diff_base(), "abc123")

    def test_get_diff_base_falls_back_to_local_master_when_remotes_fail(self):
        def fake_run_cmd(cmd):
            if "refs/remotes/" in cmd:
                raise subprocess.CalledProcessError(1, cmd)
            if cmd == "git merge-base HEAD refs/heads/master":
                return "local123"
            if cmd == "git rev-parse HEAD":
                return "head456"
            raise AssertionError(f"Unexpected cmd: {cmd}")

        with (
            mock.patch.object(check_diff, "ref_exists", return_value=True),
            mock.patch.object(check_diff, "run_cmd", side_effect=fake_run_cmd),
        ):
            self.assertEqual(check_diff.get_diff_base(), "local123")


if __name__ == "__main__":
    unittest.main()
