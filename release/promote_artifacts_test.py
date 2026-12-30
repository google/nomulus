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
"""Unit tests for release/promote_artifacts.py."""

from __future__ import annotations

import contextlib
import email.message
import http.client
import io
import json
import os
import socket
import subprocess
import sys
import tempfile
import unittest
import unittest.mock
import urllib.error
import urllib.request
import urllib.response

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

import promote_artifacts  # noqa: E402

PROJECT = "example-project"
TAG = "nomulus-20261215-RC00"
PROXY_TAG = "proxy-20261215-RC00"
NOMULUS_DIGEST = "sha256:" + "a" * 64
PROXY_DIGEST = "sha256:" + "b" * 64
SECRET_TOKEN = "synthetic-bearer-token-for-test"
ENDPOINT = (
    f"https://artifactregistry.googleapis.com/v1/projects/{PROJECT}/"
    "locations/us/repositories/gcr.io:promoteArtifact"
)


class _FakeResponse(io.BytesIO):
    """Minimal context-manager HTTP response for opener.open fakes."""

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        self.close()
        return False


class _FakeOpener:
    """Records outgoing urllib requests and yields scripted responses."""

    def __init__(self, outcomes):
        self._outcomes = iter(outcomes)
        self.requests: list[tuple[urllib.request.Request, float]] = []

    def open(self, request, timeout=None):
        self.requests.append((request, timeout))
        outcome = next(self._outcomes)
        if isinstance(outcome, BaseException):
            raise outcome
        return _FakeResponse(outcome.encode("utf-8"))


def _completed(cmd, returncode=0, stdout="", stderr=""):
    return subprocess.CompletedProcess(
        args=cmd, returncode=returncode, stdout=stdout, stderr=stderr
    )


class PromoteArtifactsTest(unittest.TestCase):

    def _run_main(self, args, *, opener=None, sleeps=None):
        stdout = io.StringIO()
        stderr = io.StringIO()
        recorded_sleeps = [] if sleeps is None else sleeps
        with contextlib.redirect_stdout(stdout):
            with contextlib.redirect_stderr(stderr):
                code = promote_artifacts.main(
                    ["release/promote_artifacts.py", *args],
                    sleep=recorded_sleeps.append,
                    opener=opener,
                )
        return code, stdout.getvalue(), stderr.getvalue(), recorded_sleeps

    def _run_proxy(
        self,
        *,
        opener,
        on_poll=None,
        on_sign=None,
        token=SECRET_TOKEN,
    ):
        def fake_run(cmd, **_kwargs):
            if "images" in cmd:
                return _completed(cmd, stdout=PROXY_DIGEST)
            if "print-access-token" in cmd:
                return _completed(cmd, stdout=token)
            if "operations" in cmd and on_poll is not None:
                return on_poll(cmd)
            if "sign-and-create" in cmd and on_sign is not None:
                return on_sign(cmd)
            raise AssertionError(f"Unexpected command: {cmd}")

        with unittest.mock.patch.object(
            subprocess, "run", side_effect=fake_run
        ):
            return self._run_main(["proxy", PROXY_TAG, PROJECT], opener=opener)

    def test_usage_error_on_wrong_arg_count(self):
        for args in ([], ["nomulus"], ["nomulus", TAG], ["a", "b", "c", "d"]):
            with self.subTest(args=args):
                with unittest.mock.patch.object(subprocess, "run") as run_mock:
                    code, out, _err, _ = self._run_main(args)
                self.assertEqual(code, 1)
                self.assertIn(
                    "Usage: release/promote_artifacts.py"
                    " <nomulus|proxy> <tag_name> <project_id>",
                    out,
                )
                run_mock.assert_not_called()

    def test_unknown_release_type(self):
        with unittest.mock.patch.object(subprocess, "run") as run_mock:
            code, out, _err, _ = self._run_main(["other", TAG, PROJECT])
        self.assertEqual(code, 1)
        self.assertIn("Unknown release type: other", out)
        run_mock.assert_not_called()

    def test_nomulus_happy_path_order_payload_and_signing(self):
        events: list[str] = []
        tokens = iter([f"{SECRET_TOKEN}-1", f"{SECRET_TOKEN}-2"])
        op_names = {
            "op-nomulus": '{"done": true}\n',
            "op-proxy": '{"done": true}\n',
        }
        calls: list[list[str]] = []

        def fake_run(cmd, **kwargs):
            self.assertNotIn("shell", kwargs)
            calls.append(list(cmd))
            if cmd[:5] == ["gcloud", "artifacts", "docker", "images",
                           "describe"]:
                if f"/nomulus:{TAG}" in cmd[5]:
                    events.append("describe:nomulus")
                    return _completed(cmd, stdout=f"{NOMULUS_DIGEST}\n")
                events.append("describe:proxy")
                return _completed(cmd, stdout=f"{PROXY_DIGEST}\n")
            if cmd == ["gcloud", "auth", "print-access-token"]:
                events.append("token")
                return _completed(cmd, stdout=f"{next(tokens)}\n")
            if cmd[:4] == ["gcloud", "artifacts", "operations", "describe"]:
                op = cmd[-1]
                events.append(f"poll:{op}")
                self.assertEqual(kwargs["stderr"], subprocess.PIPE)
                return _completed(cmd, stdout=op_names[op])
            if "sign-and-create" in cmd:
                target = "nomulus" if "/nomulus@" in cmd[7] else "proxy"
                events.append(f"sign:{target}")
                return _completed(cmd)
            raise AssertionError(f"Unexpected command: {cmd}")

        opener = _FakeOpener(
            ['{"name": "op-nomulus"}', '{"name": "op-proxy"}']
        )
        with unittest.mock.patch.object(
            subprocess, "run", side_effect=fake_run
        ):
            code, out, err, sleeps = self._run_main(
                ["nomulus", TAG, PROJECT], opener=opener
            )

        self.assertEqual(code, 0)
        self.assertEqual(err, "")
        self.assertEqual(sleeps, [])
        # Both promotions must finish before either image is signed.
        self.assertEqual(
            events,
            [
                "describe:nomulus",
                "describe:proxy",
                "token",
                "poll:op-nomulus",
                "token",
                "poll:op-proxy",
                "sign:nomulus",
                "sign:proxy",
            ],
        )
        self.assertNotIn(SECRET_TOKEN, out)
        self.assertNotIn(SECRET_TOKEN, err)
        self.assertIn(f"nomulus digest: {NOMULUS_DIGEST}", out)
        self.assertIn(f"proxy digest:   {PROXY_DIGEST}", out)

        self.assertEqual(len(opener.requests), 2)
        for idx, (pkg, digest) in enumerate(
            [("nomulus", NOMULUS_DIGEST), ("proxy", PROXY_DIGEST)], start=1
        ):
            req, timeout = opener.requests[idx - 1]
            self.assertEqual(req.full_url, ENDPOINT)
            self.assertEqual(req.get_method(), "POST")
            self.assertEqual(timeout, promote_artifacts.HTTP_TIMEOUT_SECONDS)
            self.assertEqual(
                req.get_header("Authorization"),
                f"Bearer {SECRET_TOKEN}-{idx}",
            )
            self.assertEqual(
                req.get_header("Content-type"), "application/json"
            )
            src_repo = f"projects/{PROJECT}/locations/us/repositories/staging"
            self.assertEqual(
                json.loads(req.data.decode("utf-8")),
                {
                    "source_repository": src_repo,
                    "source_version": (
                        f"{src_repo}/packages/{pkg}/versions/{digest}"
                    ),
                    "include_all_tags": True,
                    "overwrite_tags": True,
                    "attachment_behavior": "PUBLIC_BCID_VSA_ONLY",
                },
            )

        for idx, pkg in ((0, "nomulus"), (1, "proxy")):
            self.assertEqual(
                calls[idx],
                [
                    "gcloud", "artifacts", "docker", "images", "describe",
                    f"us-docker.pkg.dev/{PROJECT}/staging/{pkg}:{TAG}",
                    "--format=value(image_summary.digest)",
                ],
            )
        for idx, op_name in ((3, "op-nomulus"), (5, "op-proxy")):
            self.assertEqual(
                calls[idx],
                [
                    "gcloud", "artifacts", "operations", "describe",
                    f"--project={PROJECT}", "--location=us",
                    "--format=json", "--", op_name,
                ],
            )
        expected_sign_nomulus = [
            "gcloud", f"--project={PROJECT}",
            "beta", "container", "binauthz", "attestations", "sign-and-create",
            f"--artifact-url=gcr.io/{PROJECT}/nomulus@{NOMULUS_DIGEST}",
            "--attestor=build-attestor",
            f"--attestor-project={PROJECT}",
            f"--keyversion-project={PROJECT}",
            "--keyversion-location=global",
            "--keyversion-keyring=attestor-keys",
            "--keyversion-key=signing",
            "--keyversion=1",
        ]
        self.assertEqual(calls[-2], expected_sign_nomulus)
        self.assertIn(
            f"--artifact-url=gcr.io/{PROJECT}/proxy@{PROXY_DIGEST}", calls[-1]
        )

    def test_proxy_happy_path_only_touches_proxy(self):
        signed: list[list[str]] = []

        def on_sign(cmd):
            signed.append(list(cmd))
            return _completed(cmd)

        opener = _FakeOpener(['{"name": "op-proxy"}'])
        code, out, _err, _ = self._run_proxy(
            opener=opener,
            on_poll=lambda cmd: _completed(cmd, stdout='{"done": true}'),
            on_sign=on_sign,
        )

        self.assertEqual(code, 0)
        self.assertEqual(len(opener.requests), 1)
        self.assertEqual(len(signed), 1)
        self.assertIn(f"proxy digest: {PROXY_DIGEST}", out)
        self.assertNotIn("nomulus", out)
        self.assertNotIn(SECRET_TOKEN, out)

    def test_start_promotion_escapes_json_and_encodes_project_id(self):
        weird_digest = 'sha256:abc"def\\ghi'
        opener = _FakeOpener(['{"name": "op-1"}'])
        op = promote_artifacts._start_promotion(
            "proxy",
            weird_digest,
            "proj/with?chars#1",
            SECRET_TOKEN,
            opener=opener,
        )
        self.assertEqual(op, "op-1")
        req, _timeout = opener.requests[0]
        self.assertEqual(
            req.full_url,
            "https://artifactregistry.googleapis.com/v1/projects/"
            "proj%2Fwith%3Fchars%231/locations/us/repositories/"
            "gcr.io:promoteArtifact",
        )
        parsed = json.loads(req.data.decode("utf-8"))
        self.assertTrue(parsed["source_version"].endswith(weird_digest))

    def test_invalid_inputs_rejected_before_gcloud_or_http(self):
        bad_tags = (
            "",
            "-flag",
            ".leading-dot",
            f"{PROXY_TAG}@{PROXY_DIGEST}",
            "tag/sub",
            "a" * 129,
            f"{PROXY_TAG}\n",
        )
        for tag in bad_tags:
            with self.subTest(tag=tag):
                with unittest.mock.patch.object(subprocess, "run") as run_mock:
                    code, out, _err, _ = self._run_main(
                        ["proxy", tag, PROJECT]
                    )
                self.assertEqual(code, 1)
                self.assertIn("Invalid tag name", out)
                run_mock.assert_not_called()

        bad_projects = (
            "",
            "a/b",
            "../other",
            "proj?x=1",
            "proj#frag",
            "UPPER-1",
            "short",
            "a" * 31,
            "-proj1",
            "proj1-",
        )
        for project in bad_projects:
            with self.subTest(project=project):
                with unittest.mock.patch.object(subprocess, "run") as run_mock:
                    code, out, _err, _ = self._run_main(
                        ["proxy", PROXY_TAG, project]
                    )
                self.assertEqual(code, 1)
                self.assertIn("Invalid GCP project ID", out)
                run_mock.assert_not_called()

    def test_empty_or_malformed_digest_fails_closed(self):
        cases = (
            ("  \n", "Empty digest returned"),
            ("sha256:XYZ\n", "Invalid digest returned"),
            (f"sha256:{'A' * 64}\n", "Invalid digest returned"),
            (f"{PROXY_DIGEST}/extra\n", "Invalid digest returned"),
            (f"{PROXY_DIGEST}\n{NOMULUS_DIGEST}\n", "Invalid digest returned"),
        )
        for raw, expected in cases:
            with self.subTest(raw=raw):
                opener = _FakeOpener([])
                with unittest.mock.patch.object(
                    subprocess, "run", return_value=_completed([], stdout=raw)
                ) as run_mock:
                    code, out, _err, _ = self._run_main(
                        ["proxy", PROXY_TAG, PROJECT], opener=opener
                    )
                self.assertEqual(code, 1)
                self.assertIn(expected, out)
                self.assertEqual(run_mock.call_count, 1)
                self.assertEqual(opener.requests, [])

    def test_empty_or_multiline_token_fails_without_leaking(self):
        for bad_token in ("", "   \n", f"{SECRET_TOKEN}\r\nX-Injected: 1"):
            with self.subTest(bad_token=repr(bad_token)):
                opener = _FakeOpener([])
                code, out, err, _ = self._run_proxy(
                    opener=opener, token=bad_token
                )
                self.assertEqual(code, 1)
                self.assertEqual(opener.requests, [])
                self.assertIn("invalid or empty access token", out)
                self.assertNotIn(SECRET_TOKEN, out)
                self.assertNotIn(SECRET_TOKEN, err)

    def test_token_command_failure_returns_code_without_leaking_stdout(self):
        def fake_run(cmd, **_kwargs):
            if "images" in cmd:
                return _completed(cmd, stdout=PROXY_DIGEST)
            raise subprocess.CalledProcessError(
                7, cmd, output=f"partial-{SECRET_TOKEN}"
            )

        opener = _FakeOpener([])
        with unittest.mock.patch.object(
            subprocess, "run", side_effect=fake_run
        ):
            code, out, err, _ = self._run_main(
                ["proxy", PROXY_TAG, PROJECT], opener=opener
            )
        self.assertEqual(code, 7)
        self.assertNotIn(SECRET_TOKEN, out)
        self.assertNotIn(SECRET_TOKEN, err)
        self.assertEqual(opener.requests, [])

    def test_http_and_transport_errors_fail_and_redact_token(self):
        headers = email.message.Message()
        # Simulate Python 3.9's HTTPError(..., fp=None) on newer Pythons that
        # substitute an empty BytesIO, verifying close() is skipped.
        none_fp_err = urllib.error.HTTPError(
            ENDPOINT, 503, "Unavailable", headers, None
        )
        if none_fp_err.fp is not None:
            none_fp_err.close()
            none_fp_err.fp = None
        none_fp_close = unittest.mock.Mock(side_effect=KeyError("file"))
        none_fp_err.close = none_fp_close

        class _FailingBody(io.BytesIO):

            def __init__(self, exc):
                super().__init__()
                self._exc = exc
                self.was_closed = False

            def read(self, *_args):
                raise self._exc

            def close(self):
                self.was_closed = True
                super().close()

        os_err_body = _FailingBody(
            socket.timeout(f"read timed out {SECRET_TOKEN}")
        )
        http_err_body = _FailingBody(
            http.client.HTTPException(f"truncated {SECRET_TOKEN}")
        )
        cases = [
            (
                "http_json_body",
                urllib.error.HTTPError(
                    ENDPOINT,
                    403,
                    "Forbidden",
                    headers,
                    io.BytesIO(
                        f'{{"error":"denied {SECRET_TOKEN}"}}\n'.encode(
                            "utf-8"
                        )
                    ),
                ),
                'HTTP 403: Forbidden {"error":"denied [REDACTED]"}',
            ),
            (
                "http_empty_body",
                urllib.error.HTTPError(
                    ENDPOINT, 502, "Bad Gateway", headers, io.BytesIO(b"")
                ),
                "HTTP 502: Bad Gateway",
            ),
            (
                "http_whitespace_body",
                urllib.error.HTTPError(
                    ENDPOINT,
                    502,
                    "Bad Gateway",
                    headers,
                    io.BytesIO(b"  \n\t "),
                ),
                "HTTP 502: Bad Gateway",
            ),
            (
                "http_none_fp",
                none_fp_err,
                "HTTP 503: Unavailable",
            ),
            (
                "http_read_oserror",
                urllib.error.HTTPError(
                    ENDPOINT, 500, "Server Error", headers, os_err_body
                ),
                "HTTP 500: Server Error (failed to read response body:"
                " read timed out [REDACTED])",
            ),
            (
                "http_read_http_exception",
                urllib.error.HTTPError(
                    ENDPOINT, 502, "Bad Gateway", headers, http_err_body
                ),
                "HTTP 502: Bad Gateway (failed to read response body:"
                " truncated [REDACTED])",
            ),
            (
                "url_error",
                urllib.error.URLError(f"proxy refused {SECRET_TOKEN}"),
                "proxy refused [REDACTED]",
            ),
            (
                "socket_timeout",
                socket.timeout("timed out"),
                "timed out",
            ),
            (
                "remote_disconnected",
                http.client.RemoteDisconnected("closed"),
                "closed",
            ),
        ]
        for name, exc, expected in cases:
            with self.subTest(name=name):
                code, out, err, _ = self._run_proxy(opener=_FakeOpener([exc]))
                self.assertEqual(code, 1)
                self.assertIn(
                    f"Failed to initiate promotion for proxy: {expected}\n",
                    out,
                )
                self.assertNotIn(SECRET_TOKEN, out)
                self.assertNotIn(SECRET_TOKEN, err)
        none_fp_close.assert_not_called()
        self.assertTrue(os_err_body.was_closed)
        self.assertTrue(http_err_body.was_closed)

    def test_no_redirect_handler_blocks_redirects(self):
        redirect_handlers = [
            handler
            for handler in promote_artifacts._build_opener().handlers
            if isinstance(handler, urllib.request.HTTPRedirectHandler)
        ]
        self.assertEqual(
            [type(h) for h in redirect_handlers],
            [promote_artifacts._NoRedirectHandler],
        )

        locations = (
            "https://artifactregistry.googleapis.com/other",
            "https://other.example.com/steal",
        )
        for status_code in (301, 302, 303, 307, 308):
            for location in locations:
                with self.subTest(code=status_code, location=location):
                    seen_urls: list[str] = []

                    class _RedirectingHttpsHandler(
                        urllib.request.HTTPSHandler
                    ):

                        def https_open(
                            self, req, code=status_code, loc=location
                        ):
                            seen_urls.append(req.full_url)
                            hdrs = email.message.Message()
                            if len(seen_urls) > 1:
                                resp = urllib.response.addinfourl(
                                    io.BytesIO(b"{}"),
                                    hdrs,
                                    req.full_url,
                                    code=200,
                                )
                                resp.msg = "OK"
                                return resp
                            hdrs["Location"] = loc
                            resp = urllib.response.addinfourl(
                                io.BytesIO(b"redirect"),
                                hdrs,
                                req.full_url,
                                code=code,
                            )
                            resp.msg = "Redirect"
                            return resp

                    opener = urllib.request.build_opener(
                        promote_artifacts._NoRedirectHandler(),
                        _RedirectingHttpsHandler(),
                    )
                    req = urllib.request.Request(
                        ENDPOINT,
                        data=b"{}",
                        headers={"Authorization": f"Bearer {SECRET_TOKEN}"},
                        method="POST",
                    )
                    with self.assertRaises(urllib.error.HTTPError) as ctx:
                        opener.open(req)
                    ctx.exception.close()
                    self.assertEqual(ctx.exception.code, status_code)
                    self.assertEqual(seen_urls, [ENDPOINT])

    def test_invalid_promote_responses_fail_without_polling(self):
        bad_bodies = [
            '{"error": {"code": 400, "message": "bad"}}',
            "{}",
            '{"name": ""}',
            '{"name": 123}',
            '{"name": "--flags-file=/tmp/x"}',
            '{"name": "projects/123/locations/us/operations/../other"}',
            '{"name": "op with space"}',
            "[]",
            "not-json",
            f"echo {SECRET_TOKEN}",
        ]
        for body in bad_bodies:
            with self.subTest(body=body):
                code, out, _err, _ = self._run_proxy(
                    opener=_FakeOpener([body])
                )
                self.assertEqual(code, 1)
                self.assertIn("Failed to initiate promotion for proxy:", out)
                self.assertNotIn(SECRET_TOKEN, out)

    def test_polling_retries_transient_failures_and_in_progress(self):
        poll_outputs = iter([
            (1, "partial out\n", "transient gcloud error\n"),
            (1, "", ""),
            (0, "\n", "empty stdout notice\n"),
            (0, "not-json", ""),
            (0, "[]", ""),
            (0, '{"done": "false"}', ""),
            (0, '{"done": 1}', ""),
            (0, '{"done": null}', ""),
            (0, "{}", ""),
            (0, '{"done": false}', ""),
            (0, '{"done": true}', "WARNING: update available\n"),
        ])

        def on_poll(cmd):
            rc, out_text, err_text = next(poll_outputs)
            return _completed(
                cmd, returncode=rc, stdout=out_text, stderr=err_text
            )

        opener = _FakeOpener(
            ['{"name": "projects/123456/locations/us/operations/op-1"}']
        )
        code, out, _err, sleeps = self._run_proxy(
            opener=opener, on_poll=on_poll, on_sign=_completed
        )

        self.assertEqual(code, 0)
        self.assertEqual(sleeps, [5] * 10)
        self.assertIn("partial out\ntransient gcloud error", out)
        self.assertIn("empty stdout notice", out)
        self.assertIn(
            "Warning: Invalid JSON operation status response (attempt 4/60)",
            out,
        )
        self.assertNotIn("Operation in progress... (attempt 4/60)", out)
        self.assertIn(
            "Warning: Operation status has non-boolean 'done' field"
            " (attempt 6/60)",
            out,
        )
        self.assertIn("Operation in progress... (attempt 10/60)", out)
        self.assertIn("WARNING: update available", out)
        self.assertIn("Artifact promotion succeeded!", out)

    def test_polling_non_boolean_done_never_signs(self):
        code, out, _err, _sleeps = self._run_proxy(
            opener=_FakeOpener(['{"name": "op-str-done"}']),
            on_poll=lambda cmd: _completed(cmd, stdout='{"done": "false"}'),
        )
        self.assertEqual(code, 1)
        self.assertIn("non-boolean 'done' field", out)
        self.assertIn("Timed out waiting", out)

    def test_polling_terminal_error_stops_immediately(self):
        for payload in (
            '{"done": true, "error": {"message": "policy denied"}}',
            '{"done": true, "error": null}',
        ):
            with self.subTest(payload=payload):
                code, out, _err, sleeps = self._run_proxy(
                    opener=_FakeOpener(['{"name": "op-1"}']),
                    on_poll=lambda cmd, b=payload: _completed(cmd, stdout=b),
                )
                self.assertEqual(code, 1)
                self.assertEqual(sleeps, [])
                self.assertIn(
                    "Artifact promotion failed policy evaluation", out
                )

    def test_nomulus_stops_before_signing_if_second_promotion_fails(self):
        signed = []

        def fake_run(cmd, **_kwargs):
            if "images" in cmd:
                digest = (
                    NOMULUS_DIGEST if "/nomulus:" in cmd[5] else PROXY_DIGEST
                )
                return _completed(cmd, stdout=digest)
            if "print-access-token" in cmd:
                return _completed(cmd, stdout=SECRET_TOKEN)
            if "operations" in cmd:
                if cmd[-1] == "op-nomulus":
                    return _completed(cmd, stdout='{"done": true}')
                return _completed(
                    cmd, stdout='{"done": true, "error": {"code": 9}}'
                )
            if "sign-and-create" in cmd:
                signed.append(cmd)
            return _completed(cmd)

        opener = _FakeOpener(
            ['{"name": "op-nomulus"}', '{"name": "op-proxy"}']
        )
        with unittest.mock.patch.object(
            subprocess, "run", side_effect=fake_run
        ):
            code, _out, _err, _ = self._run_main(
                ["nomulus", TAG, PROJECT], opener=opener
            )
        self.assertEqual(code, 1)
        self.assertEqual(signed, [])

    def test_polling_timeout_reports_last_status(self):
        code, out, _err, sleeps = self._run_proxy(
            opener=_FakeOpener(['{"name": "op-slow"}']),
            on_poll=lambda cmd: _completed(cmd, stdout='{"done": false}\n'),
        )
        self.assertEqual(code, 1)
        self.assertEqual(sleeps, [5] * 59)
        self.assertIn(
            "Timed out waiting for promotion operation on proxy", out
        )
        self.assertIn('Last operation status: {"done": false}', out)

    def test_polling_timeout_omits_empty_last_status(self):
        code, out, _err, _ = self._run_proxy(
            opener=_FakeOpener(['{"name": "op-empty"}']),
            on_poll=lambda cmd: _completed(cmd, returncode=1, stdout=""),
        )
        self.assertEqual(code, 1)
        self.assertIn("Timed out waiting", out)
        self.assertNotIn("Last operation status:", out)

    def test_sign_failure_propagates_exit_code_and_signal(self):
        for rc, expected in ((2, 2), (-9, 137)):
            with self.subTest(rc=rc):
                def fail_sign(cmd, code=rc):
                    raise subprocess.CalledProcessError(code, cmd)

                code, _out, _err, _ = self._run_proxy(
                    opener=_FakeOpener(['{"name": "op-1"}']),
                    on_poll=lambda cmd: _completed(
                        cmd, stdout='{"done": true}'
                    ),
                    on_sign=fail_sign,
                )
                self.assertEqual(code, expected)

    def test_cli_invocation_from_outside_repo_resolves_polling(self):
        script = os.path.join(_SCRIPT_DIR, "promote_artifacts.py")
        with tempfile.TemporaryDirectory() as tmpdir:
            proc = subprocess.run(
                [sys.executable, "-B", script],
                cwd=tmpdir,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                check=False,
            )
        self.assertEqual(proc.returncode, 1)
        self.assertIn("Usage:", proc.stdout)
        self.assertEqual(proc.stderr, "")


if __name__ == "__main__":
    unittest.main()
