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
"""Runs the BEAM pipeline smoke test as part of the build process.

Assumes that all pipelines have been built and staged.

Arguments in order:
- The release tag.
- The GCP project that serves the release artifacts.
- The GCP project ID where the smoke test should run. This ID should have the
  Nomulus environment name as suffix, following the last '-' in the project ID,
  e.g., example-project-crash. Only crash and sandbox are allowed as the test
  environment. Use 'NONE' as project ID to skip this test.
- Optional GCP region to run the test (defaults to us-central1).
"""

from __future__ import annotations

import os
import re
import subprocess
import sys
import time
from typing import Callable, Sequence

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

import polling  # noqa: E402

DEFAULT_REGION = "us-central1"
ALLOWED_ENVS = frozenset(("CRASH", "SANDBOX"))
PROJECT_ID_RE = re.compile(r"[a-z][a-z0-9-]{4,28}[a-z0-9]")
RELEASE_TAG_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
REGION_RE = re.compile(r"[a-z]+-[a-z]+[0-9]+")
JOB_ID_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]*")
IN_PROGRESS_STATES = frozenset(
    ("JOB_STATE_QUEUED", "JOB_STATE_RUNNING", "JOB_STATE_PENDING")
)
# Wait up to ~30 minutes (30 checks, 60s apart) for the smoke test to finish,
# roughly 5x a typical run.
MAX_POLL_ATTEMPTS = 30
POLL_INTERVAL_SECONDS = 60


def main(
    argv: Sequence[str],
    *,
    sleep: Callable[[float], object] = time.sleep,
) -> int:
    """Launches the Dataflow smoke test pipeline and waits for completion."""
    if len(argv) not in (4, 5):
        print(
            f"Usage: {argv[0]} <release_tag> <build_project_id>"
            " <test_project_id> [<gcp_region>]",
            flush=True,
        )
        return 1

    release_tag, build_project, test_project = argv[1], argv[2], argv[3]
    region = argv[4] if len(argv) == 5 and argv[4] else DEFAULT_REGION

    if test_project == "NONE":
        print("BEAM smoke test skipped as requested.", flush=True)
        return 0

    if not RELEASE_TAG_RE.fullmatch(release_tag) or ".." in release_tag:
        print(f"Invalid release tag: {release_tag!r}", flush=True)
        return 1
    if not PROJECT_ID_RE.fullmatch(build_project):
        print(f"Invalid build project id: {build_project!r}", flush=True)
        return 1
    if not PROJECT_ID_RE.fullmatch(test_project):
        print(f"Invalid test project id: {test_project!r}", flush=True)
        return 1
    if not REGION_RE.fullmatch(region):
        print(f"Invalid GCP region: {region!r}", flush=True)
        return 1

    test_env = (
        test_project.rsplit("-", 1)[1].upper() if "-" in test_project else ""
    )
    if not test_env:
        print(
            f"Cannot extract environment from project id {test_project}",
            flush=True,
        )
        return 1

    if test_env not in ALLOWED_ENVS:
        print(
            f"Expecting CRASH or SANDBOX as test environment, got {test_env}",
            flush=True,
        )
        return 1

    template = (
        f"gs://{build_project}-deploy/{release_tag}/beam/"
        "smoke_test_pipeline_metadata.json"
    )
    job_name = f"beam-smoketest-{release_tag}".lower().replace("_", "-")

    try:
        launch = subprocess.run(
            [
                "gcloud",
                "dataflow",
                "flex-template",
                "run",
                job_name,
                f"--template-file-gcs-location={template}",
                f"--region={region}",
                f"--parameters=registryEnvironment={test_env}",
                f"--project={test_project}",
                "--format=value(job.id)",
            ],
            stdout=subprocess.PIPE,
            text=True,
            check=True,
        )
        job_id = launch.stdout.strip()
        if not job_id:
            print("Error: Failed to obtain Dataflow job ID.", flush=True)
            return 1
        if not JOB_ID_RE.fullmatch(job_id):
            print(f"Error: Invalid Dataflow job ID: {job_id!r}.", flush=True)
            return 1
        print(f"Test pipeline started as {job_id}", flush=True)

        def check_job(attempt: int) -> polling.PollStep[bool]:
            proc = subprocess.run(
                [
                    "gcloud",
                    "dataflow",
                    "jobs",
                    "describe",
                    f"--region={region}",
                    "--format=value(currentState)",
                    f"--project={test_project}",
                    "--",
                    job_id,
                ],
                stdout=subprocess.PIPE,
                text=True,
                check=True,
            )
            job_state = proc.stdout.strip()
            print(f"Test pipeline state is {job_state}", flush=True)

            if job_state == "JOB_STATE_DONE":
                print("Smoke test completed successfully.", flush=True)
                return polling.PollStep.done(True)
            if job_state in IN_PROGRESS_STATES:
                if attempt < MAX_POLL_ATTEMPTS:
                    print(
                        f"Sleeping for {POLL_INTERVAL_SECONDS} seconds",
                        flush=True,
                    )
                return polling.PollStep.pending()
            print(f"Unexpected job state {job_state}", flush=True)
            return polling.PollStep.done(False)

        result = polling.poll_until(
            check_job,
            interval_seconds=POLL_INTERVAL_SECONDS,
            max_attempts=MAX_POLL_ATTEMPTS,
            sleep=sleep,
        )
    except subprocess.CalledProcessError as err:
        return err.returncode if err.returncode > 0 else 128 - err.returncode

    if result.outcome is polling.PollOutcome.DONE:
        return 0 if result.value else 1

    print("Error: Smoke test did not complete in time.", flush=True)
    return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
