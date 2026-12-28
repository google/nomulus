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

import io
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

        with mock.patch.object(check_diff, "ref_exists", return_value=True):
            with mock.patch.object(check_diff, "run_cmd", side_effect=fake_run_cmd):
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

        with mock.patch.object(check_diff, "ref_exists", return_value=True):
            with mock.patch.object(check_diff, "run_cmd", side_effect=fake_run_cmd):
                self.assertEqual(check_diff.get_diff_base(), "local123")

    def test_find_protostuff_field_changes_catches_inline_annotations_and_superclasses(self):
        diff = (
            "+++ b/core/src/main/java/google/registry/model/domain/DomainBase.java\n"
            "+  @Expose @Transient Set<String> newField;\n"
            "+++ b/core/src/main/java/google/registry/model/domain/GracePeriodBase.java\n"
            "+  @Column(name = \"extra\") String extraColumn;\n"
            "+++ b/core/src/main/java/google/registry/model/EppResource.java\n"
            "+  @Expose\n"
            "+  private transient int cachedOnly;\n"
            "+  private static final int CONSTANT = 1;\n"
            "+  @Override public String toString() {\n"
        )
        self.assertEqual(
            check_diff.find_protostuff_field_changes(diff),
            [
                "core/src/main/java/google/registry/model/domain/DomainBase.java",
                "core/src/main/java/google/registry/model/domain/GracePeriodBase.java",
            ],
        )

    def test_check_diff_anti_patterns_skips_java_comments_keeps_package_and_prints_full_fqn(self):
        diff = (
            "+++ b/core/src/main/java/google/registry/example/Foo.java\n"
            "+  // Avoid Instant.now() and ZoneId.of(\"UTC\") here.\n"
            "+  /* Javadoc: never call instant.toString() */\n"
            "+  /* package */ void helper() {}\n"
            "+  java.time.temporal.ChronoUnit unit;\n"
        )
        prev_errors = check_diff.errors_found
        prev_warnings = check_diff.warnings_found
        buf = io.StringIO()
        try:
            with mock.patch("sys.stdout", buf):
                check_diff.check_diff_anti_patterns(diff)
            self.assertEqual(check_diff.errors_found, prev_errors + 1)
            self.assertEqual(check_diff.warnings_found, prev_warnings + 1)
            output = buf.getvalue()
            self.assertIn("/* package */", output)
            self.assertIn("java.time.temporal.ChronoUnit", output)
            self.assertNotIn("un-injected clock", output)
            self.assertNotIn("Instant.toString()", output)
        finally:
            check_diff.errors_found = prev_errors
            check_diff.warnings_found = prev_warnings

    def test_check_commit_message_reports_ok_even_with_prior_errors(self):
        prev_errors = check_diff.errors_found
        buf = io.StringIO()
        try:
            check_diff.errors_found = 1
            with mock.patch.object(
                check_diff,
                "run_cmd",
                return_value="Valid short subject\n\nBody explaining why.",
            ):
                with mock.patch("sys.stdout", buf):
                    check_diff.check_commit_message()
            self.assertIn("Commit message format looks good.", buf.getvalue())
            self.assertEqual(check_diff.errors_found, 1)
        finally:
            check_diff.errors_found = prev_errors

    def test_internal_leak_patterns_catch_configs_and_cl_and_allow_bug_refs(self):
        def matches_any(text):
            return any(p.search(text) for p, _ in check_diff.INTERNAL_LEAK_PATTERNS)

        self.assertTrue(matches_any("//depot/" + "configs/users/foo/bar"))
        self.assertTrue(matches_any("See " + "cl/" + "123456789 for details"))
        self.assertTrue(matches_any("http://" + "cl/" + "987654321"))
        self.assertFalse(matches_any("BUG=http://b/593117423"))
        self.assertFalse(matches_any("https://example.com/" + "cl/" + "not-digits"))

    def test_check_diff_anti_patterns_warns_on_console_bloat_and_double_casts(self):
        below_html = "+<div>ok</div>\n" * (check_diff.CONSOLE_HTML_ADDED_LINES_WARNING - 1)
        at_html = "+<div>row</div>\n" * check_diff.CONSOLE_HTML_ADDED_LINES_WARNING
        below_spec = "+it('x', () => {});\n" * (check_diff.CONSOLE_SPEC_ADDED_LINES_WARNING - 1)
        at_spec = (
            "+// comment with as unknown as ignored\n"
            "+const a = null as unknown as string;\n"
            "+const b = null as unknown as number;\n"
            + "+it('y', () => {});\n" * (check_diff.CONSOLE_SPEC_ADDED_LINES_WARNING - 3)
        )
        diff = (
            "+++ b/console-webapp/src/app/small.component.html\n"
            + below_html
            + "+++ b/console-webapp/src/app/big.component.html\n"
            + at_html
            + "+++ b/console-webapp/src/app/small.component.spec.ts\n"
            + below_spec
            + "+++ b/console-webapp/src/app/big.component.spec.ts\n"
            + at_spec
        )
        prev_errors = check_diff.errors_found
        prev_warnings = check_diff.warnings_found
        buf = io.StringIO()
        try:
            with mock.patch("sys.stdout", buf):
                check_diff.check_diff_anti_patterns(diff)
            self.assertEqual(check_diff.errors_found, prev_errors)
            self.assertEqual(check_diff.warnings_found, prev_warnings + 3)
            output = buf.getvalue()
            self.assertIn("[console-webapp/src/app/big.component.html]", output)
            self.assertNotIn("[console-webapp/src/app/small.component.html]", output)
            self.assertIn("Added 250 lines to a single Vitest spec", output)
            self.assertNotIn("[console-webapp/src/app/small.component.spec.ts]", output)
            self.assertIn("Found 2 'as unknown as' cast(s)", output)
        finally:
            check_diff.errors_found = prev_errors
            check_diff.warnings_found = prev_warnings

    def test_check_diff_anti_patterns_exempts_system_print_in_cli_tools_only(self):
        out_println = "System." + "out.println"
        err_printf = "System." + "err.printf"
        stack_trace = ".printStack" + "Trace()"
        allowed_diff = (
            "+++ b/core/src/main/java/google/registry/tools/FooCommand.java\n"
            f'+    {out_println}("ok");\n'
            f'+    {err_printf}("warn %s%n", msg);\n'
            "+++ b/core/src/main/java/google/registry/tools/javascrap/BarCommand.java\n"
            f'+    {out_println}("ok");\n'
            f'+    {err_printf}("warn %s%n", msg);\n'
            "+++ b/core/src/nonprod/java/google/registry/tools/BazCommand.java\n"
            f'+    {out_println}("ok");\n'
            f'+    {err_printf}("warn %s%n", msg);\n'
            "+++ b/core/src/main/java/google/registry/tools/RegistryCli.java\n"
            f'+    {out_println}("ok");\n'
            "+++ b/core/src/main/java/google/registry/tools/ForwardingServerReceiver.java\n"
            f'+    {out_println}("ok");\n'
            "+++ b/core/src/main/java/google/registry/tools/CreateCdnsTld.java\n"
            f'+    {out_println}("ok");\n'
        )
        flagged_diff = (
            "+++ b/core/src/main/java/google/registry/tools/DomainLockUtils.java\n"
            f'+    {out_println}("nope");\n'
            "+++ b/core/src/main/java/google/registry/tools/params/DateParameter.java\n"
            f'+    {out_println}("nope");\n'
            "+++ b/core/src/main/java/google/registry/tools/params/ParamCommand.java\n"
            f'+    {out_println}("nope");\n'
            "+++ b/core/src/main/java/google/registry/tools/server/FooAction.java\n"
            f'+    {out_println}("nope");\n'
            "+++ b/core/src/main/java/google/registry/tools/server/ServerCommand.java\n"
            f'+    {out_println}("nope");\n'
            "+++ b/core/src/test/java/google/registry/tools/TestCommand.java\n"
            f'+    {out_println}("nope");\n'
            "+++ b/core/src/main/java/google/registry/flows/BarFlow.java\n"
            f'+    {err_printf}("nope %s%n", msg);\n'
            "+++ b/core/src/main/java/google/registry/tools/FooCommand.java\n"
            f"+    e{stack_trace};\n"
        )
        prev_errors = check_diff.errors_found
        prev_warnings = check_diff.warnings_found
        buf = io.StringIO()
        try:
            with mock.patch("sys.stdout", buf):
                check_diff.check_diff_anti_patterns(allowed_diff)
                self.assertEqual(check_diff.errors_found, prev_errors)
                check_diff.check_diff_anti_patterns(flagged_diff)
            self.assertEqual(check_diff.errors_found, prev_errors + 8)
            self.assertEqual(check_diff.warnings_found, prev_warnings)
            output = buf.getvalue()
            self.assertIn(
                "[core/src/main/java/google/registry/tools/DomainLockUtils.java]", output
            )
            self.assertIn(
                "[core/src/main/java/google/registry/tools/params/DateParameter.java]", output
            )
            self.assertIn(
                "[core/src/main/java/google/registry/tools/params/ParamCommand.java]", output
            )
            self.assertIn(
                "[core/src/main/java/google/registry/tools/server/FooAction.java]", output
            )
            self.assertIn(
                "[core/src/main/java/google/registry/tools/server/ServerCommand.java]", output
            )
            self.assertIn(
                "[core/src/test/java/google/registry/tools/TestCommand.java]", output
            )
            self.assertIn("[core/src/main/java/google/registry/flows/BarFlow.java]", output)
            self.assertIn("[core/src/main/java/google/registry/tools/FooCommand.java]", output)
            self.assertNotIn("BarCommand.java", output)
            self.assertNotIn("BazCommand.java", output)
            self.assertNotIn("RegistryCli.java", output)
            self.assertNotIn("ForwardingServerReceiver.java", output)
            self.assertNotIn("CreateCdnsTld.java", output)
        finally:
            check_diff.errors_found = prev_errors
            check_diff.warnings_found = prev_warnings

    def test_check_missing_tests_warns_on_console_ts_without_spec(self):
        prev_warnings = check_diff.warnings_found
        buf = io.StringIO()
        try:
            with mock.patch("sys.stdout", buf):
                check_diff.check_missing_tests(["console-webapp/src/app/foo.component.ts"])
                self.assertEqual(check_diff.warnings_found, prev_warnings + 1)
                check_diff.check_missing_tests([
                    "console-webapp/src/app/foo.component.ts",
                    "console-webapp/src/app/foo.component.spec.ts",
                ])
                self.assertEqual(check_diff.warnings_found, prev_warnings + 1)
            self.assertIn("Vitest specs (.spec.ts)", buf.getvalue())
        finally:
            check_diff.warnings_found = prev_warnings


if __name__ == "__main__":
    unittest.main()
