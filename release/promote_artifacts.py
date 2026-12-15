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
"""Handles post-build Artifact Registry promotion and BinAuthz signing.

1. Obtains the image digests from the staging repository.
2. Promotes the images from staging to gcr.io via the Artifact Registry
   promoteArtifact API (evaluating exit gate policy and attaching a VSA).
3. Signs the promoted gcr.io images with Binary Authorization.

Usage:
    release/promote_artifacts.py <release_type> <tag_name> <project_id>
where <release_type> is "nomulus" or "proxy".
"""

from __future__ import annotations

import http.client
import json
import os
import subprocess
import sys
import time
from typing import Callable, Optional, Sequence
import urllib.error
import urllib.request

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

import polling  # noqa: E402

LOCATION = "us"
DEST_REPO = "gcr.io"
SRC_REPO = "staging"
ATTACHMENT_BEHAVIOR = "PUBLIC_BCID_VSA_ONLY"
BANNER = "=" * 80

# 60 attempts at 5-second intervals (~5 minutes) for Artifact Registry
# promotion long-running operations to finish.
MAX_POLL_ATTEMPTS = 60
POLL_INTERVAL_SECONDS = 5
# promoteArtifact returns a long-running operation immediately; bound hangs.
HTTP_TIMEOUT_SECONDS = 60


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    """Refuses redirects so bearer credentials are never forwarded."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _build_opener() -> urllib.request.OpenerDirector:
    return urllib.request.build_opener(_NoRedirectHandler())


def _get_access_token() -> Optional[str]:
    result = subprocess.run(
        ["gcloud", "auth", "print-access-token"],
        stdout=subprocess.PIPE,
        text=True,
        check=True,
    )
    token = result.stdout.strip()
    if not token or "\r" in token or "\n" in token:
        return None
    return token


def _get_staging_digest(
    project_id: str, image_name: str, tag_name: str
) -> Optional[str]:
    image_ref = (
        f"{LOCATION}-docker.pkg.dev/{project_id}/{SRC_REPO}/"
        f"{image_name}:{tag_name}"
    )
    result = subprocess.run(
        [
            "gcloud",
            "artifacts",
            "docker",
            "images",
            "describe",
            image_ref,
            "--format=value(image_summary.digest)",
        ],
        stdout=subprocess.PIPE,
        text=True,
        check=True,
    )
    digest = result.stdout.strip()
    if not digest:
        print(
            f"ERROR: Empty digest returned for {image_ref}.",
            flush=True,
        )
        return None
    return digest


def _start_promotion(
    pkg: str,
    digest: str,
    project_id: str,
    token: str,
    opener: Optional[urllib.request.OpenerDirector] = None,
) -> Optional[str]:
    """Calls promoteArtifact and returns the operation name, or None."""
    endpoint = (
        f"https://artifactregistry.googleapis.com/v1/projects/{project_id}/"
        f"locations/{LOCATION}/repositories/{DEST_REPO}:promoteArtifact"
    )
    source_repo = (
        f"projects/{project_id}/locations/{LOCATION}/repositories/{SRC_REPO}"
    )
    payload = {
        "source_repository": source_repo,
        "source_version": f"{source_repo}/packages/{pkg}/versions/{digest}",
        "include_all_tags": True,
        "overwrite_tags": True,
        "attachment_behavior": ATTACHMENT_BEHAVIOR,
    }
    request = urllib.request.Request(
        endpoint,
        data=json.dumps(payload).encode("utf-8"),
        headers={
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/json",
        },
        method="POST",
    )
    http_opener = opener if opener is not None else _build_opener()
    try:
        with http_opener.open(
            request, timeout=HTTP_TIMEOUT_SECONDS
        ) as response:
            operation_json = response.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as err:
        error_body = ""
        # On Python 3.9, HTTPError(..., fp=None) skips initializing the file
        # wrapper, so calling close() when fp is None raises KeyError.
        if err.fp is not None:
            try:
                error_body = err.read().decode("utf-8", errors="replace")
            finally:
                err.close()
        detail = (error_body or f"HTTP {err.code}: {err.reason}").replace(
            token, "[REDACTED]"
        )
        print(f"Failed to initiate promotion for {pkg}: {detail}", flush=True)
        return None
    except (urllib.error.URLError, OSError, http.client.HTTPException) as err:
        raw_detail = (
            err.reason if isinstance(err, urllib.error.URLError) else err
        )
        detail = str(raw_detail).replace(token, "[REDACTED]")
        print(f"Failed to initiate promotion for {pkg}: {detail}", flush=True)
        return None

    try:
        operation = json.loads(operation_json)
    except json.JSONDecodeError:
        operation = None
    operation_name = (
        operation.get("name") if isinstance(operation, dict) else None
    )
    if (
        not isinstance(operation, dict)
        or "error" in operation
        or not isinstance(operation_name, str)
        or not operation_name
    ):
        safe_body = operation_json.replace(token, "[REDACTED]")
        print(
            f"Failed to initiate promotion for {pkg}: {safe_body}",
            flush=True,
        )
        return None
    return operation_name


def promote_artifact(
    pkg: str,
    digest: str,
    tag_name: str,
    project_id: str,
    *,
    sleep: Callable[[float], object] = time.sleep,
    opener: Optional[urllib.request.OpenerDirector] = None,
) -> bool:
    """Promotes one staged image to DEST_REPO and waits for completion."""
    print(BANNER, flush=True)
    print(
        f"Promoting {pkg}:{tag_name} ({digest}) to {DEST_REPO} via Artifact"
        " Registry",
        flush=True,
    )
    print(BANNER, flush=True)

    token = _get_access_token()
    if token is None:
        print(
            f"Failed to initiate promotion for {pkg}: gcloud returned an"
            " invalid or empty access token.",
            flush=True,
        )
        return False

    operation_name = _start_promotion(
        pkg, digest, project_id, token, opener=opener
    )
    if operation_name is None:
        return False

    print(f"Promotion operation started: {operation_name}", flush=True)
    print("Polling operation status until completion...", flush=True)

    last_status_output = ""

    def check_operation(attempt: int) -> polling.PollStep[bool]:
        nonlocal last_status_output
        proc = subprocess.run(
            [
                "gcloud",
                "artifacts",
                "operations",
                "describe",
                operation_name,
                f"--project={project_id}",
                f"--location={LOCATION}",
                "--format=json",
            ],
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            check=False,
        )
        last_status_output = proc.stdout.rstrip("\n")
        if proc.returncode != 0 or not last_status_output:
            if attempt < MAX_POLL_ATTEMPTS:
                print(
                    "Warning: Failed to query operation status; retrying in"
                    f" {POLL_INTERVAL_SECONDS}s...",
                    flush=True,
                )
            else:
                print("Warning: Failed to query operation status.", flush=True)
            if last_status_output:
                print(last_status_output, flush=True)
            return polling.PollStep.retryable_error(last_status_output)

        try:
            status = json.loads(last_status_output)
        except json.JSONDecodeError:
            status = None

        if isinstance(status, dict) and status.get("done"):
            if "error" in status:
                print(BANNER, flush=True)
                print(
                    "ERROR: Artifact promotion failed policy evaluation or"
                    f" execution for {pkg}:",
                    flush=True,
                )
                print(f"ERROR: {json.dumps(status['error'])}", flush=True)
                print(BANNER, flush=True)
                return polling.PollStep.done(False)
            print(BANNER, flush=True)
            print(
                "Artifact promotion succeeded! VSA attached to"
                f" {DEST_REPO}/{pkg}.",
                flush=True,
            )
            print(BANNER, flush=True)
            return polling.PollStep.done(True)

        suffix = (
            f", retrying in {POLL_INTERVAL_SECONDS}s..."
            if attempt < MAX_POLL_ATTEMPTS
            else "."
        )
        print(
            f"Operation in progress... (attempt {attempt}/{MAX_POLL_ATTEMPTS})"
            f"{suffix}",
            flush=True,
        )
        if not isinstance(status, dict):
            return polling.PollStep.retryable_error("invalid JSON response")
        return polling.PollStep.pending()

    result = polling.poll_until(
        check_operation,
        interval_seconds=POLL_INTERVAL_SECONDS,
        max_attempts=MAX_POLL_ATTEMPTS,
        sleep=sleep,
    )
    if result.outcome is polling.PollOutcome.DONE:
        return bool(result.value)

    print(
        f"ERROR: Timed out waiting for promotion operation on {pkg} to"
        " complete.",
        flush=True,
    )
    if last_status_output:
        print(f"Last operation status: {last_status_output}", flush=True)
    return False


def sign_binauthz(image_name: str, digest: str, project_id: str) -> None:
    """Signs a promoted image digest with Binary Authorization."""
    print(BANNER, flush=True)
    print(
        f"Signing {image_name}@{digest} with Binary Authorization",
        flush=True,
    )
    print(BANNER, flush=True)
    subprocess.run(
        [
            "gcloud",
            f"--project={project_id}",
            "beta",
            "container",
            "binauthz",
            "attestations",
            "sign-and-create",
            f"--artifact-url={DEST_REPO}/{project_id}/{image_name}@{digest}",
            "--attestor=build-attestor",
            f"--attestor-project={project_id}",
            f"--keyversion-project={project_id}",
            "--keyversion-location=global",
            "--keyversion-keyring=attestor-keys",
            "--keyversion-key=signing",
            "--keyversion=1",
        ],
        check=True,
    )


def main(
    argv: Sequence[str],
    *,
    sleep: Callable[[float], object] = time.sleep,
    opener: Optional[urllib.request.OpenerDirector] = None,
) -> int:
    """Entry point for release artifact promotion and signing."""
    if len(argv) != 4:
        print(
            f"Usage: {argv[0]} <nomulus|proxy> <tag_name> <project_id>",
            flush=True,
        )
        return 1

    release_type, tag_name, project_id = argv[1], argv[2], argv[3]
    try:
        if release_type == "nomulus":
            print(
                "Retrieving digests from staging for nomulus release...",
                flush=True,
            )
            nomulus_digest = _get_staging_digest(
                project_id, "nomulus", tag_name
            )
            if nomulus_digest is None:
                return 1
            proxy_digest = _get_staging_digest(project_id, "proxy", tag_name)
            if proxy_digest is None:
                return 1

            print(f"nomulus digest: {nomulus_digest}", flush=True)
            print(f"proxy digest:   {proxy_digest}", flush=True)

            if not promote_artifact(
                "nomulus",
                nomulus_digest,
                tag_name,
                project_id,
                sleep=sleep,
                opener=opener,
            ):
                return 1
            if not promote_artifact(
                "proxy",
                proxy_digest,
                tag_name,
                project_id,
                sleep=sleep,
                opener=opener,
            ):
                return 1

            sign_binauthz("nomulus", nomulus_digest, project_id)
            sign_binauthz("proxy", proxy_digest, project_id)
            return 0

        if release_type == "proxy":
            print(
                "Retrieving digest from staging for proxy release...",
                flush=True,
            )
            proxy_digest = _get_staging_digest(project_id, "proxy", tag_name)
            if proxy_digest is None:
                return 1

            print(f"proxy digest: {proxy_digest}", flush=True)

            if not promote_artifact(
                "proxy",
                proxy_digest,
                tag_name,
                project_id,
                sleep=sleep,
                opener=opener,
            ):
                return 1
            sign_binauthz("proxy", proxy_digest, project_id)
            return 0

        print(f"Unknown release type: {release_type}", flush=True)
        return 1
    except subprocess.CalledProcessError as err:
        # Do not print err.stdout; it may contain partial token output.
        return err.returncode if err.returncode > 0 else 128 - err.returncode


if __name__ == "__main__":
    sys.exit(main(sys.argv))
