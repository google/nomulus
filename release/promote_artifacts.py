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
import re
import subprocess
import sys
import time
from typing import Callable, Optional, Sequence
import urllib.error
import urllib.parse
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
PROJECT_ID_RE = re.compile(r"[a-z][a-z0-9-]{4,28}[a-z0-9]")
TAG_NAME_RE = re.compile(r"[A-Za-z0-9_][A-Za-z0-9._-]{0,127}")
DIGEST_RE = re.compile(r"sha256:[0-9a-f]{64}")
OPERATION_NAME_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._/-]*")

# 60 attempts at 5-second intervals (~5 minutes) for Artifact Registry
# promotion long-running operations to finish.
MAX_POLL_ATTEMPTS = 60
POLL_INTERVAL_SECONDS = 5
# promoteArtifact returns a long-running operation immediately; bound hangs.
HTTP_TIMEOUT_SECONDS = 60


def _log(msg: str) -> None:
    print(msg, flush=True)


def _banner(*lines: str) -> None:
    _log(BANNER)
    for line in lines:
        _log(line)
    _log(BANNER)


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
            "gcloud", "artifacts", "docker", "images", "describe",
            image_ref, "--format=value(image_summary.digest)",
        ],
        stdout=subprocess.PIPE,
        text=True,
        check=True,
    )
    digest = result.stdout.strip()
    if not digest:
        _log(f"ERROR: Empty digest returned for {image_ref}.")
        return None
    if not DIGEST_RE.fullmatch(digest):
        _log(f"ERROR: Invalid digest returned for {image_ref}: {digest!r}.")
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
    encoded_project = urllib.parse.quote(project_id, safe="")
    endpoint = (
        "https://artifactregistry.googleapis.com/v1/projects/"
        f"{encoded_project}/locations/{LOCATION}/repositories/{DEST_REPO}"
        ":promoteArtifact"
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
                error_body = (
                    err.read().decode("utf-8", errors="replace").strip()
                )
            except (OSError, http.client.HTTPException) as read_err:
                error_body = f"(failed to read response body: {read_err})"
            finally:
                err.close()
        status = f"HTTP {err.code}: {err.reason}"
        raw_detail = f"{status} {error_body}" if error_body else status
        detail = raw_detail.replace(token, "[REDACTED]")
        _log(f"Failed to initiate promotion for {pkg}: {detail}")
        return None
    except (urllib.error.URLError, OSError, http.client.HTTPException) as err:
        raw_detail = (
            err.reason if isinstance(err, urllib.error.URLError) else err
        )
        detail = str(raw_detail).replace(token, "[REDACTED]")
        _log(f"Failed to initiate promotion for {pkg}: {detail}")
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
        or not OPERATION_NAME_RE.fullmatch(operation_name)
        or ".." in operation_name
    ):
        safe_body = operation_json.replace(token, "[REDACTED]")
        _log(f"Failed to initiate promotion for {pkg}: {safe_body}")
        return None
    return operation_name


def _promote_artifact(
    pkg: str,
    digest: str,
    tag_name: str,
    project_id: str,
    *,
    sleep: Callable[[float], object] = time.sleep,
    opener: Optional[urllib.request.OpenerDirector] = None,
) -> bool:
    """Promotes one staged image to DEST_REPO and waits for completion."""
    _banner(
        f"Promoting {pkg}:{tag_name} ({digest}) to {DEST_REPO} via Artifact"
        " Registry"
    )
    token = _get_access_token()
    if token is None:
        _log(
            f"Failed to initiate promotion for {pkg}: gcloud returned an"
            " invalid or empty access token."
        )
        return False

    operation_name = _start_promotion(
        pkg, digest, project_id, token, opener=opener
    )
    if operation_name is None:
        return False

    _log(f"Promotion operation started: {operation_name}")
    _log("Polling operation status until completion...")

    last_status_output = ""

    def check_operation(attempt: int) -> polling.PollStep[bool]:
        nonlocal last_status_output
        proc = subprocess.run(
            [
                "gcloud", "artifacts", "operations", "describe",
                f"--project={project_id}", f"--location={LOCATION}",
                "--format=json", "--", operation_name,
            ],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            check=False,
        )
        stdout_text = proc.stdout.rstrip("\n")
        stderr_text = (proc.stderr or "").rstrip("\n")
        if proc.returncode != 0 or not stdout_text:
            last_status_output = "\n".join(
                part for part in (stdout_text, stderr_text) if part
            )
            retry = (
                f"; retrying in {POLL_INTERVAL_SECONDS}s..."
                if attempt < MAX_POLL_ATTEMPTS
                else "."
            )
            _log(f"Warning: Failed to query operation status{retry}")
            if last_status_output:
                _log(last_status_output)
            return polling.PollStep.retryable_error(last_status_output)

        if stderr_text:
            _log(stderr_text)
        last_status_output = stdout_text

        try:
            status = json.loads(stdout_text)
        except json.JSONDecodeError:
            status = None

        suffix = (
            f", retrying in {POLL_INTERVAL_SECONDS}s..."
            if attempt < MAX_POLL_ATTEMPTS
            else "."
        )
        if not isinstance(status, dict):
            _log(
                "Warning: Invalid JSON operation status response"
                f" (attempt {attempt}/{MAX_POLL_ATTEMPTS}){suffix}"
            )
            return polling.PollStep.retryable_error("invalid JSON response")

        done = status.get("done")
        if "done" in status and not isinstance(done, bool):
            _log(
                "Warning: Operation status has non-boolean 'done' field"
                f" (attempt {attempt}/{MAX_POLL_ATTEMPTS}){suffix}"
            )
            return polling.PollStep.retryable_error("invalid 'done' field")

        if done is True:
            if "error" in status:
                _banner(
                    "ERROR: Artifact promotion failed policy evaluation or"
                    f" execution for {pkg}:",
                    f"ERROR: {json.dumps(status['error'])}",
                )
                return polling.PollStep.done(False)
            _banner(
                "Artifact promotion succeeded! VSA attached to"
                f" {DEST_REPO}/{pkg}."
            )
            return polling.PollStep.done(True)

        _log(
            f"Operation in progress... (attempt {attempt}/{MAX_POLL_ATTEMPTS})"
            f"{suffix}"
        )
        return polling.PollStep.pending()

    result = polling.poll_until(
        check_operation,
        interval_seconds=POLL_INTERVAL_SECONDS,
        max_attempts=MAX_POLL_ATTEMPTS,
        sleep=sleep,
    )
    if result.outcome is polling.PollOutcome.DONE:
        return bool(result.value)

    _log(
        f"ERROR: Timed out waiting for promotion operation on {pkg} to"
        " complete."
    )
    if last_status_output:
        _log(f"Last operation status: {last_status_output}")
    return False


def _sign_binauthz(image_name: str, digest: str, project_id: str) -> None:
    """Signs a promoted image digest with Binary Authorization."""
    _banner(f"Signing {image_name}@{digest} with Binary Authorization")
    subprocess.run(
        [
            "gcloud", f"--project={project_id}",
            "beta", "container", "binauthz", "attestations", "sign-and-create",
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
        _log(f"Usage: {argv[0]} <nomulus|proxy> <tag_name> <project_id>")
        return 1

    release_type, tag_name, project_id = argv[1], argv[2], argv[3]
    if release_type not in ("nomulus", "proxy"):
        _log(f"Unknown release type: {release_type}")
        return 1
    if not TAG_NAME_RE.fullmatch(tag_name):
        _log(f"ERROR: Invalid tag name: {tag_name!r}.")
        return 1
    if not PROJECT_ID_RE.fullmatch(project_id):
        _log(f"ERROR: Invalid GCP project ID: {project_id!r}.")
        return 1

    images = ("nomulus", "proxy") if release_type == "nomulus" else ("proxy",)
    noun = "digests" if len(images) > 1 else "digest"
    try:
        _log(f"Retrieving {noun} from staging for {release_type} release...")
        digests: list[tuple[str, str]] = []
        for image in images:
            digest = _get_staging_digest(project_id, image, tag_name)
            if digest is None:
                return 1
            digests.append((image, digest))

        label_width = max(len(f"{image} digest:") for image in images)
        for image, digest in digests:
            label = f"{image} digest:"
            _log(f"{label:<{label_width}} {digest}")

        for image, digest in digests:
            if not _promote_artifact(
                image,
                digest,
                tag_name,
                project_id,
                sleep=sleep,
                opener=opener,
            ):
                return 1

        for image, digest in digests:
            _sign_binauthz(image, digest, project_id)
        return 0
    except subprocess.CalledProcessError as err:
        # Do not print err.stdout; it may contain partial token output.
        return err.returncode if err.returncode > 0 else 128 - err.returncode


if __name__ == "__main__":
    sys.exit(main(sys.argv))
