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
"""Unit tests for release/run_beam_smoketest.py."""

from __future__ import annotations

import contextlib
import io
import os
import subprocess
import sys
import tempfile
import unittest
import unittest.mock

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

import run_beam_smoketest  # noqa: E402

TAG = "nomulus-20261215_RC00"
BUILD_PROJECT = "example-build"
CRASH_PROJECT = "example-project-crash"
SANDBOX_PROJECT = "example-project-sandbox"


def _completed(cmd, stdout=""):
    return subprocess.CompletedProcess(args=cmd, returncode=0, stdout=stdout)


class RunBeamSmoketestTest(unittest.TestCase):

    def _run_main(self, args):
        stdout = io.StringIO()
        sleeps: list[float] = []
        with contextlib.redirect_stdout(stdout):
            code = run_beam_smoketest.main(
                ["release/run_beam_smoketest.py", *args],
                sleep=sleeps.append,
            )
        return code, stdout.getvalue(), sleeps

    def test_usage_error_on_wrong_arg_count(self):
        for args in (
            [],
            [TAG, BUILD_PROJECT],
            [TAG, BUILD_PROJECT, CRASH_PROJECT, "us-central1", "extra"],
        ):
            with self.subTest(args=args):
                with unittest.mock.patch.object(subprocess, "run") as run_mock:
                    code, out, _ = self._run_main(args)
                self.assertEqual(code, 1)
                self.assertIn("Usage: release/run_beam_smoketest.py", out)
                run_mock.assert_not_called()

    def test_none_project_skips_test(self):
        with unittest.mock.patch.object(subprocess, "run") as run_mock:
            code, out, sleeps = self._run_main([TAG, BUILD_PROJECT, "NONE"])
        self.assertEqual(code, 0)
        self.assertIn("BEAM smoke test skipped as requested.", out)
        self.assertEqual(sleeps, [])
        run_mock.assert_not_called()

    def test_invalid_or_disallowed_test_project(self):
        cases = [
            ("nohyphen", "Cannot extract environment from project id"
             " nohyphen"),
            ("trailing-", "Invalid test project id"),
            ("-crash", "Invalid test project id"),
            ("--foo-crash", "Invalid test project id"),
            ("example-\u017fandbox", "Invalid test project id"),
            ("example-Crash", "Invalid test project id"),
            ("other/proj-crash", "Invalid test project id"),
            ("short", "Invalid test project id"),
            ("a" * 31, "Invalid test project id"),
            ("example-production", "Expecting CRASH or SANDBOX as test"
             " environment, got PRODUCTION"),
            ("example-alpha", "Expecting CRASH or SANDBOX as test environment,"
             " got ALPHA"),
            ("example-qa", "Expecting CRASH or SANDBOX as test environment,"
             " got QA"),
        ]
        for project, expected in cases:
            with self.subTest(project=project):
                with unittest.mock.patch.object(subprocess, "run") as run_mock:
                    code, out, _ = self._run_main(
                        [TAG, BUILD_PROJECT, project]
                    )
                self.assertEqual(code, 1)
                self.assertIn(expected, out)
                run_mock.assert_not_called()

    def test_invalid_release_tag_or_build_project(self):
        bad_tags = (
            "",
            "-flag",
            ".hidden",
            "tag/sub",
            "tag..other",
            "tag with space",
            "tag\n",
            "a" * 129,
        )
        for tag in bad_tags:
            with self.subTest(tag=tag):
                with unittest.mock.patch.object(subprocess, "run") as run_mock:
                    code, out, _ = self._run_main(
                        [tag, BUILD_PROJECT, CRASH_PROJECT]
                    )
                self.assertEqual(code, 1)
                self.assertIn("Invalid release tag", out)
                run_mock.assert_not_called()

        bad_projects = (
            "",
            "other-bucket/prefix",
            "UPPER-PROJ",
            "-proj1",
            "proj1-",
            "short",
            "a" * 31,
            f"{BUILD_PROJECT}\n",
        )
        for project in bad_projects:
            with self.subTest(build_project=project):
                with unittest.mock.patch.object(subprocess, "run") as run_mock:
                    code, out, _ = self._run_main(
                        [TAG, project, CRASH_PROJECT]
                    )
                self.assertEqual(code, 1)
                self.assertIn("Invalid build project id", out)
                run_mock.assert_not_called()

        bad_regions = (
            "US-CENTRAL1",
            "us-central1-a",
            "us/central1",
            "-region",
            "us-central",
            "us-central1\n",
            "global",
        )
        for region in bad_regions:
            with self.subTest(region=region):
                with unittest.mock.patch.object(subprocess, "run") as run_mock:
                    code, out, _ = self._run_main(
                        [TAG, BUILD_PROJECT, CRASH_PROJECT, region]
                    )
                self.assertEqual(code, 1)
                self.assertIn("Invalid GCP region", out)
                run_mock.assert_not_called()

    def test_happy_path_polls_until_done(self):
        states = iter([
            "JOB_STATE_QUEUED\n",
            "JOB_STATE_PENDING\n",
            "JOB_STATE_RUNNING\n",
            "JOB_STATE_DONE\n",
        ])
        calls: list[list[str]] = []

        job_id = "2026-12-15_10_20_30-1234567890123456789"

        def fake_run(cmd, **kwargs):
            self.assertNotIn("shell", kwargs)
            calls.append(list(cmd))
            if "flex-template" in cmd:
                return _completed(cmd, stdout=f"{job_id}\n")
            return _completed(cmd, stdout=next(states))

        with unittest.mock.patch.object(
            subprocess, "run", side_effect=fake_run
        ):
            code, out, sleeps = self._run_main(
                [TAG, BUILD_PROJECT, CRASH_PROJECT]
            )

        self.assertEqual(code, 0)
        self.assertEqual(sleeps, [60, 60, 60])
        self.assertEqual(
            calls[0],
            [
                "gcloud",
                "dataflow",
                "flex-template",
                "run",
                "beam-smoketest-nomulus-20261215-rc00",
                (
                    f"--template-file-gcs-location=gs://{BUILD_PROJECT}-deploy"
                    f"/{TAG}/beam/smoke_test_pipeline_metadata.json"
                ),
                "--region=us-central1",
                "--parameters=registryEnvironment=CRASH",
                f"--project={CRASH_PROJECT}",
                "--format=value(job.id)",
            ],
        )
        self.assertEqual(
            calls[1],
            [
                "gcloud",
                "dataflow",
                "jobs",
                "describe",
                "--region=us-central1",
                "--format=value(currentState)",
                f"--project={CRASH_PROJECT}",
                "--",
                job_id,
            ],
        )
        self.assertIn(f"Test pipeline started as {job_id}", out)
        self.assertIn("Smoke test completed successfully.", out)

    def test_sandbox_and_region_handling(self):
        for extra_args, expected_region in (
            ([""], "us-central1"),
            (["us-east1"], "us-east1"),
        ):
            with self.subTest(extra_args=extra_args):
                calls: list[list[str]] = []

                def fake_run(cmd, recorded=calls, **_kwargs):
                    recorded.append(list(cmd))
                    if "flex-template" in cmd:
                        return _completed(cmd, stdout="job-456")
                    return _completed(cmd, stdout="JOB_STATE_DONE")

                with unittest.mock.patch.object(
                    subprocess, "run", side_effect=fake_run
                ):
                    code, _out, _ = self._run_main(
                        [TAG, BUILD_PROJECT, SANDBOX_PROJECT, *extra_args]
                    )
                self.assertEqual(code, 0)
                self.assertIn(f"--region={expected_region}", calls[0])
                self.assertIn(
                    "--parameters=registryEnvironment=SANDBOX", calls[0]
                )
                self.assertIn(f"--region={expected_region}", calls[1])

    def test_empty_job_id_fails_without_polling(self):
        with unittest.mock.patch.object(
            subprocess, "run", return_value=_completed([], stdout="\n")
        ) as run_mock:
            code, out, sleeps = self._run_main(
                [TAG, BUILD_PROJECT, CRASH_PROJECT]
            )
        self.assertEqual(code, 1)
        self.assertIn("Failed to obtain Dataflow job ID", out)
        self.assertEqual(run_mock.call_count, 1)
        self.assertEqual(sleeps, [])

    def test_invalid_job_id_fails_without_polling(self):
        for bad_job_id in (
            "--flags-file=/tmp/x",
            "_leading-underscore",
            "projects/p/locations/r/jobs/1",
            "job:1",
            "job 1",
            "job\n2",
            "job.1",
        ):
            with self.subTest(job_id=bad_job_id):
                with unittest.mock.patch.object(
                    subprocess,
                    "run",
                    return_value=_completed([], stdout=f"{bad_job_id}\n"),
                ) as run_mock:
                    code, out, sleeps = self._run_main(
                        [TAG, BUILD_PROJECT, CRASH_PROJECT]
                    )
                self.assertEqual(code, 1)
                self.assertIn("Invalid Dataflow job ID", out)
                self.assertEqual(run_mock.call_count, 1)
                self.assertEqual(sleeps, [])

    def test_unexpected_job_state_fails_immediately(self):
        for state in ("JOB_STATE_FAILED", "JOB_STATE_CANCELLED", ""):
            with self.subTest(state=state):
                def fake_run(cmd, s=state, **_kwargs):
                    if "flex-template" in cmd:
                        return _completed(cmd, stdout="job-1")
                    return _completed(cmd, stdout=s)

                with unittest.mock.patch.object(
                    subprocess, "run", side_effect=fake_run
                ):
                    code, out, sleeps = self._run_main(
                        [TAG, BUILD_PROJECT, CRASH_PROJECT]
                    )
                self.assertEqual(code, 1)
                self.assertIn(f"Unexpected job state {state}", out)
                self.assertEqual(sleeps, [])

    def test_gcloud_errors_exit_immediately_with_returncode(self):
        with unittest.mock.patch.object(
            subprocess,
            "run",
            side_effect=subprocess.CalledProcessError(3, ["gcloud"]),
        ):
            code, _out, sleeps = self._run_main(
                [TAG, BUILD_PROJECT, CRASH_PROJECT]
            )
        self.assertEqual(code, 3)
        self.assertEqual(sleeps, [])

        def fail_describe(cmd, **_kwargs):
            if "flex-template" in cmd:
                return _completed(cmd, stdout="job-1")
            raise subprocess.CalledProcessError(4, cmd)

        with unittest.mock.patch.object(
            subprocess, "run", side_effect=fail_describe
        ):
            code, _out, sleeps = self._run_main(
                [TAG, BUILD_PROJECT, CRASH_PROJECT]
            )
        self.assertEqual(code, 4)
        self.assertEqual(sleeps, [])

    def test_timeout_after_30_attempts(self):
        describe_count = 0

        def fake_run(cmd, **_kwargs):
            nonlocal describe_count
            if "flex-template" in cmd:
                return _completed(cmd, stdout="job-slow")
            describe_count += 1
            return _completed(cmd, stdout="JOB_STATE_RUNNING")

        with unittest.mock.patch.object(
            subprocess, "run", side_effect=fake_run
        ):
            code, out, sleeps = self._run_main(
                [TAG, BUILD_PROJECT, CRASH_PROJECT]
            )
        self.assertEqual(code, 1)
        self.assertEqual(describe_count, 30)
        self.assertEqual(sleeps, [60] * 29)
        self.assertEqual(out.count("Sleeping for 60 seconds"), 29)
        self.assertIn("Error: Smoke test did not complete in time.", out)

    def test_cli_invocation_from_outside_repo_resolves_polling(self):
        script = os.path.join(_SCRIPT_DIR, "run_beam_smoketest.py")
        with tempfile.TemporaryDirectory() as tmpdir:
            proc = subprocess.run(
                [sys.executable, "-B", script, TAG, BUILD_PROJECT, "NONE"],
                cwd=tmpdir,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                check=False,
            )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("BEAM smoke test skipped as requested.", proc.stdout)
        self.assertEqual(proc.stderr, "")


if __name__ == "__main__":
    unittest.main()
