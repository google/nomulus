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
"""Unit tests for release/prepare_release_tree.py."""

from __future__ import annotations

import contextlib
import io
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
import unittest.mock

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

import prepare_release_tree  # noqa: E402

REPO_ROOT = Path(_SCRIPT_DIR).parent
HEX = "0123456789abcdef" * 4
DIGEST = f"sha256:{HEX}"
PROJECT = "example-project"
BASE_IMAGE = "launcher.gcr.io/google/ubuntu2404"
EXPECTED_PIN = f"FROM gcr.io/{PROJECT}/ubuntu2404@{DIGEST}"
PINNED_FROM_RE = re.compile(
    r"^FROM gcr\.io/.+/ubuntu2404@sha256:[0-9a-f]{64}$", re.MULTILINE
)
VALID_REPO_URL = "https://example.googlesource.com/internal.git"


def _stage_tree(root: Path) -> Path:
    for subdir in ("release", "core", "jetty", "proxy/kubernetes"):
        (root / subdir).mkdir(parents=True)
    shutil.copy(
        REPO_ROOT / "release" / "prepare_release_tree.py",
        root / "release" / "prepare_release_tree.py",
    )
    # Release builds run presubmits after pinning Dockerfiles; unpin the staged
    # copy so this test passes both on a raw checkout and in a release build.
    for comp in ("core", "proxy", "jetty"):
        text = (REPO_ROOT / comp / "Dockerfile").read_text(encoding="utf-8")
        text = PINNED_FROM_RE.sub(f"FROM {BASE_IMAGE}", text)
        (root / comp / "Dockerfile").write_text(text, encoding="utf-8")
    (root / "proxy" / "kubernetes" / "proxy-deployment-alpha.yaml").write_text(
        "image: gcr.io/GCP_PROJECT/proxy\n", encoding="utf-8"
    )
    return root


class PrepareReleaseTreeTest(unittest.TestCase):

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.tmp_root = Path(self._tmp.name)

    def _run_main(self, tree: Path, args: list[str]):
        stdout = io.StringIO()
        stderr = io.StringIO()
        with contextlib.redirect_stdout(stdout):
            with contextlib.redirect_stderr(stderr):
                code = prepare_release_tree.main(
                    ["release/prepare_release_tree.py", *args],
                    repo_root=tree,
                )
        return code, stdout.getvalue(), stderr.getvalue()

    def test_pin_base_images_cli_from_outside_tree(self):
        tree = _stage_tree(self.tmp_root / "happy")
        outside = self.tmp_root / "outside"
        outside.mkdir()
        proc = subprocess.run(
            [
                sys.executable,
                "-B",
                str(tree / "release" / "prepare_release_tree.py"),
                "pin-base-images",
                PROJECT,
                f"--ubuntu=@{DIGEST}",
                "core",
                "proxy",
                "jetty",
            ],
            cwd=outside,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        for comp in ("core", "proxy", "jetty"):
            lines = (tree / comp / "Dockerfile").read_text(
                encoding="utf-8"
            ).splitlines()
            self.assertIn(EXPECTED_PIN, lines)
            self.assertIn(f"{comp}/Dockerfile: {BASE_IMAGE} ->", proc.stdout)

    def test_pin_base_images_accepts_flag_after_component_and_replaces_all(
        self,
    ):
        tree = _stage_tree(self.tmp_root / "multi")
        (tree / "core" / "Dockerfile").write_text(
            f"FROM {BASE_IMAGE} AS a\nFROM {BASE_IMAGE} AS b\n",
            encoding="utf-8",
        )
        code, _out, err = self._run_main(
            tree,
            [
                "pin-base-images",
                PROJECT,
                "core",
                "--ubuntu=@bad",
                f"--ubuntu=@{DIGEST}",
            ],
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(
            (tree / "core" / "Dockerfile").read_text(encoding="utf-8"),
            f"{EXPECTED_PIN} AS a\n{EXPECTED_PIN} AS b\n",
        )

    def test_pin_base_images_rejects_invalid_digests_and_args(self):
        tree = _stage_tree(self.tmp_root / "bad_args")
        core_orig = (tree / "core" / "Dockerfile").read_text(encoding="utf-8")
        bad_invocations = [
            ["pin-base-images"],
            ["pin-base-images", PROJECT],
            ["pin-base-images", "", f"--ubuntu=@{DIGEST}", "core"],
            ["pin-base-images", "BadUpper", f"--ubuntu=@{DIGEST}", "core"],
            ["pin-base-images", "proj/sub", f"--ubuntu=@{DIGEST}", "core"],
            ["pin-base-images", "proj\nRUN x", f"--ubuntu=@{DIGEST}", "core"],
            ["pin-base-images", "short", f"--ubuntu=@{DIGEST}", "core"],
            ["pin-base-images", "a" * 31, f"--ubuntu=@{DIGEST}", "core"],
            ["pin-base-images", "-proj1", f"--ubuntu=@{DIGEST}", "core"],
            ["pin-base-images", "proj1-", f"--ubuntu=@{DIGEST}", "core"],
            ["pin-base-images", PROJECT, f"--ubuntu=@{DIGEST}"],
            ["pin-base-images", PROJECT, "--other=1", "core"],
            ["pin-base-images", PROJECT, "core"],
            ["pin-base-images", PROJECT, "--ubuntu=@", "core"],
            ["pin-base-images", PROJECT, "--ubuntu=@sha256:XYZ", "core"],
            ["pin-base-images", PROJECT, f"--ubuntu=@sha256:{HEX.upper()}",
             "core"],
            ["pin-base-images", PROJECT, f"--ubuntu=@sha256:{HEX[:-1]}",
             "core"],
            ["pin-base-images", PROJECT, f"--ubuntu=@sha256:{HEX}0", "core"],
            ["pin-base-images", PROJECT, f"--ubuntu=@{DIGEST}\n", "core"],
            ["pin-base-images", PROJECT, f"--ubuntu={DIGEST}", "core"],
        ]
        for args in bad_invocations:
            with self.subTest(args=args):
                code, _out, err = self._run_main(tree, args)
                self.assertEqual(code, 1)
                self.assertTrue(err)
                self.assertEqual(
                    (tree / "core" / "Dockerfile").read_text(encoding="utf-8"),
                    core_orig,
                )

    def test_pin_base_images_fails_closed_without_editing_earlier_files(self):
        tree = _stage_tree(self.tmp_root / "atomic")
        core_orig = (tree / "core" / "Dockerfile").read_text(encoding="utf-8")
        pin_args = ["pin-base-images", PROJECT, f"--ubuntu=@{DIGEST}", "core"]

        code, _out, err = self._run_main(tree, [*pin_args, "unknown"])
        self.assertEqual(code, 1)
        self.assertIn("Unknown component: unknown", err)
        self.assertEqual(
            (tree / "core" / "Dockerfile").read_text(encoding="utf-8"),
            core_orig,
        )

        (tree / "jetty" / "Dockerfile").write_text(
            "FROM other:latest\n", encoding="utf-8"
        )
        code, _out, err = self._run_main(tree, [*pin_args, "jetty"])
        self.assertEqual(code, 1)
        self.assertIn(f"jetty/Dockerfile doesn't use {BASE_IMAGE}", err)
        self.assertEqual(
            (tree / "core" / "Dockerfile").read_text(encoding="utf-8"),
            core_orig,
        )

        (tree / "jetty" / "Dockerfile").unlink()
        code, _out, err = self._run_main(tree, [*pin_args, "jetty"])
        self.assertEqual(code, 1)
        self.assertIn("jetty/Dockerfile does not exist", err)
        self.assertEqual(
            (tree / "core" / "Dockerfile").read_text(encoding="utf-8"),
            core_orig,
        )

    def test_pin_base_images_matches_only_from_instruction(self):
        tree = _stage_tree(self.tmp_root / "from_match")
        core_orig = (tree / "core" / "Dockerfile").read_text(encoding="utf-8")

        for name, body in (
            ("comment_only", f"# FROM {BASE_IMAGE}\nFROM ubuntu:24.04\n"),
            (
                "run_mention_only",
                f"FROM ubuntu:24.04\nRUN echo {BASE_IMAGE}\n",
            ),
            ("tagged_latest", f"FROM {BASE_IMAGE}:latest\n"),
        ):
            with self.subTest(name=name):
                (tree / "jetty" / "Dockerfile").write_text(
                    body, encoding="utf-8"
                )
                code, _out, err = self._run_main(
                    tree,
                    ["pin-base-images", PROJECT, f"--ubuntu=@{DIGEST}",
                     "core", "jetty"],
                )
                self.assertEqual(code, 1)
                self.assertIn(f"doesn't use {BASE_IMAGE}", err)
                self.assertEqual(
                    (tree / "core" / "Dockerfile").read_text(encoding="utf-8"),
                    core_orig,
                )
                self.assertEqual(
                    (tree / "jetty" / "Dockerfile").read_text(
                        encoding="utf-8"
                    ),
                    body,
                )

        # Allows --platform and lowercase from while leaving comments alone.
        (tree / "jetty" / "Dockerfile").write_text(
            f"# base: {BASE_IMAGE}\n"
            f"from --platform=linux/amd64 {BASE_IMAGE} AS base\n",
            encoding="utf-8",
        )
        code, _out, err = self._run_main(
            tree,
            ["pin-base-images", PROJECT, f"--ubuntu=@{DIGEST}", "jetty"],
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(
            (tree / "jetty" / "Dockerfile").read_text(encoding="utf-8"),
            f"# base: {BASE_IMAGE}\n"
            f"from --platform=linux/amd64 gcr.io/{PROJECT}/ubuntu2404"
            f"@{DIGEST} AS base\n",
        )

    def test_pin_base_images_rejects_symlinks_without_mutating(self):
        external = self.tmp_root / "pin_ext"
        external.mkdir()
        ext_dockerfile = external / "Dockerfile"
        ext_body = f"FROM {BASE_IMAGE}\n"
        ext_dockerfile.write_text(ext_body, encoding="utf-8")

        for case in ("file_symlink", "dir_symlink", "broken_symlink", "dir"):
            with self.subTest(case=case):
                tree = _stage_tree(self.tmp_root / f"pin_{case}")
                core_orig = (tree / "core" / "Dockerfile").read_text(
                    encoding="utf-8"
                )
                jetty_df = tree / "jetty" / "Dockerfile"
                if case == "file_symlink":
                    jetty_df.unlink()
                    os.symlink(ext_dockerfile, jetty_df)
                    expected = "Refusing to follow symlink: jetty/Dockerfile"
                elif case == "dir_symlink":
                    shutil.rmtree(tree / "jetty")
                    os.symlink(external, tree / "jetty")
                    expected = "Refusing to follow symlink: jetty"
                elif case == "broken_symlink":
                    jetty_df.unlink()
                    os.symlink(external / "missing", jetty_df)
                    expected = "Refusing to follow symlink: jetty/Dockerfile"
                else:
                    jetty_df.unlink()
                    jetty_df.mkdir()
                    expected = "jetty/Dockerfile is not a regular file."

                code, _out, err = self._run_main(
                    tree,
                    ["pin-base-images", PROJECT, f"--ubuntu=@{DIGEST}",
                     "core", "jetty"],
                )
                self.assertEqual(code, 1)
                self.assertIn(expected, err)
                self.assertEqual(
                    (tree / "core" / "Dockerfile").read_text(encoding="utf-8"),
                    core_orig,
                )
                self.assertEqual(
                    ext_dockerfile.read_text(encoding="utf-8"), ext_body
                )

    def test_set_proxy_project_replaces_first_occurrence_per_line(self):
        tree = _stage_tree(self.tmp_root / "proxy_proj")
        k8s = tree / "proxy" / "kubernetes"
        (k8s / "proxy-deployment-beta.yaml").write_text(
            "a: GCP_PROJECT/GCP_PROJECT\nb: GCP_PROJECT", encoding="utf-8"
        )
        (k8s / "other.yaml").write_text(
            "image: GCP_PROJECT\n", encoding="utf-8"
        )

        code, _out, err = self._run_main(tree, ["set-proxy-project", PROJECT])
        self.assertEqual(code, 0, err)
        self.assertEqual(
            (k8s / "proxy-deployment-alpha.yaml").read_text(encoding="utf-8"),
            f"image: gcr.io/{PROJECT}/proxy\n",
        )
        self.assertEqual(
            (k8s / "proxy-deployment-beta.yaml").read_text(encoding="utf-8"),
            f"a: {PROJECT}/GCP_PROJECT\nb: {PROJECT}",
        )
        self.assertEqual(
            (k8s / "other.yaml").read_text(encoding="utf-8"),
            "image: GCP_PROJECT\n",
        )

    def test_set_proxy_project_errors(self):
        tree = _stage_tree(self.tmp_root / "proxy_err")
        for args in (
            ["set-proxy-project"],
            ["set-proxy-project", ""],
            ["set-proxy-project", "proj/sub"],
            ["set-proxy-project", "proj\n  evil: true"],
            ["set-proxy-project", "UPPER-1"],
            ["set-proxy-project", "a", "b"],
        ):
            with self.subTest(args=args):
                code, _out, _err = self._run_main(tree, args)
                self.assertEqual(code, 1)

        (
            tree / "proxy" / "kubernetes" / "proxy-deployment-alpha.yaml"
        ).unlink()
        code, _out, err = self._run_main(tree, ["set-proxy-project", PROJECT])
        self.assertEqual(code, 1)
        self.assertIn("No proxy/kubernetes/proxy-*.yaml", err)

    def test_set_proxy_project_rejects_symlinks_and_skips_unchanged(self):
        external = self.tmp_root / "proxy_ext"
        ext_k8s = external / "kubernetes"
        ext_k8s.mkdir(parents=True)
        ext_manifest = ext_k8s / "proxy-ext.yaml"
        ext_body = "image: gcr.io/GCP_PROJECT/proxy\n"
        ext_manifest.write_text(ext_body, encoding="utf-8")

        for case in (
            "proxy_dir",
            "k8s_dir",
            "manifest_symlink",
            "broken_symlink",
            "manifest_dir",
        ):
            with self.subTest(case=case):
                tree = _stage_tree(self.tmp_root / f"proxy_sym_{case}")
                alpha = (
                    tree
                    / "proxy"
                    / "kubernetes"
                    / "proxy-deployment-alpha.yaml"
                )
                alpha_orig = alpha.read_text(encoding="utf-8")
                if case == "proxy_dir":
                    shutil.rmtree(tree / "proxy")
                    os.symlink(external, tree / "proxy")
                    expected = "Refusing to follow symlink: proxy"
                elif case == "k8s_dir":
                    shutil.rmtree(tree / "proxy" / "kubernetes")
                    os.symlink(ext_k8s, tree / "proxy" / "kubernetes")
                    expected = "Refusing to follow symlink: proxy/kubernetes"
                elif case == "manifest_symlink":
                    os.symlink(
                        ext_manifest,
                        tree / "proxy" / "kubernetes" / "proxy-z.yaml",
                    )
                    expected = (
                        "Refusing to follow symlink:"
                        " proxy/kubernetes/proxy-z.yaml"
                    )
                elif case == "broken_symlink":
                    os.symlink(
                        external / "missing.yaml",
                        tree / "proxy" / "kubernetes" / "proxy-z.yaml",
                    )
                    expected = (
                        "Refusing to follow symlink:"
                        " proxy/kubernetes/proxy-z.yaml"
                    )
                else:
                    (tree / "proxy" / "kubernetes" / "proxy-z.yaml").mkdir()
                    expected = (
                        "proxy/kubernetes/proxy-z.yaml is not a regular file."
                    )

                code, _out, err = self._run_main(
                    tree, ["set-proxy-project", PROJECT]
                )
                self.assertEqual(code, 1)
                self.assertIn(expected, err)
                self.assertEqual(
                    ext_manifest.read_text(encoding="utf-8"), ext_body
                )
                if case in ("manifest_symlink", "broken_symlink",
                            "manifest_dir"):
                    self.assertEqual(
                        alpha.read_text(encoding="utf-8"), alpha_orig
                    )

        # Unchanged manifests are not rewritten (preserving CRLF and mtime).
        tree = _stage_tree(self.tmp_root / "proxy_unchanged")
        unchanged = tree / "proxy" / "kubernetes" / "proxy-static.yaml"
        unchanged.write_bytes(b"kind: Service\r\nname: proxy\r\n")
        os.utime(unchanged, (1_700_000_000, 1_700_000_000))
        code, _out, err = self._run_main(tree, ["set-proxy-project", PROJECT])
        self.assertEqual(code, 0, err)
        self.assertEqual(
            unchanged.read_bytes(), b"kind: Service\r\nname: proxy\r\n"
        )
        self.assertEqual(int(unchanged.stat().st_mtime), 1_700_000_000)

    def test_merge_internal_copies_dotfiles_overwrites_and_cleans_git(self):
        tree = self.tmp_root / "merge"
        (tree / ".git").mkdir(parents=True)
        (tree / ".git" / "HEAD").write_text("ref: main\n", encoding="utf-8")
        (tree / "keep.txt").write_text("keep", encoding="utf-8")
        ro_file = tree / "nested" / "config.yaml"
        ro_file.parent.mkdir(parents=True)
        ro_file.write_text("old", encoding="utf-8")
        ro_file.chmod(0o444)

        internal = tree / "nomulus-internal"
        (internal / ".git").mkdir(parents=True)
        (internal / ".git" / "HEAD").write_text("ref: tag\n", encoding="utf-8")
        (internal / ".hidden").write_text("dotfile", encoding="utf-8")
        (internal / ".hiddendir").mkdir()
        (internal / ".hiddendir" / "item").write_text("ok", encoding="utf-8")
        (internal / "nested").mkdir()
        (internal / "nested" / "config.yaml").write_text(
            "new", encoding="utf-8"
        )
        (internal / "nested" / "added.yaml").write_text(
            "added", encoding="utf-8"
        )
        script = internal / "nested" / "run.sh"
        script.write_text("#!/bin/sh\n", encoding="utf-8")
        script.chmod(0o755)

        code, _out, err = self._run_main(tree, ["merge-internal"])
        self.assertEqual(code, 0, err)
        self.assertFalse((tree / ".git").exists())
        self.assertFalse(internal.exists())
        self.assertEqual(
            (tree / "keep.txt").read_text(encoding="utf-8"), "keep"
        )
        self.assertEqual(
            (tree / ".hidden").read_text(encoding="utf-8"), "dotfile"
        )
        self.assertEqual(
            (tree / ".hiddendir" / "item").read_text(encoding="utf-8"), "ok"
        )
        self.assertEqual(ro_file.read_text(encoding="utf-8"), "new")
        self.assertEqual(
            (tree / "nested" / "added.yaml").read_text(encoding="utf-8"),
            "added",
        )
        self.assertEqual((tree / "nested" / "run.sh").stat().st_mode & 0o777,
                         0o755)

    def test_merge_internal_handles_worktree_git_file(self):
        tree = self.tmp_root / "worktree"
        (tree / "nomulus-internal").mkdir(parents=True)
        (tree / ".git").write_text("gitdir: /elsewhere\n", encoding="utf-8")
        (tree / "nomulus-internal" / "a.txt").write_text("1", encoding="utf-8")
        code, _out, err = self._run_main(tree, ["merge-internal"])
        self.assertEqual(code, 0, err)
        self.assertFalse((tree / ".git").exists())
        self.assertEqual((tree / "a.txt").read_text(encoding="utf-8"), "1")

    def test_merge_internal_fails_closed_when_missing_or_empty(self):
        tree = self.tmp_root / "merge_err"
        (tree / ".git").mkdir(parents=True)

        code, _out, err = self._run_main(tree, ["merge-internal"])
        self.assertEqual(code, 1)
        self.assertIn("does not exist", err)
        self.assertTrue((tree / ".git").is_dir())

        (tree / "nomulus-internal" / ".git").mkdir(parents=True)
        code, _out, err = self._run_main(tree, ["merge-internal"])
        self.assertEqual(code, 1)
        self.assertIn("contains no files", err)
        self.assertTrue((tree / ".git").is_dir())

        code, _out, _err = self._run_main(tree, ["merge-internal", "extra"])
        self.assertEqual(code, 1)

    def test_merge_internal_rejects_symlinks_without_mutating(self):
        external = self.tmp_root / "external"
        (external / ".git").mkdir(parents=True)
        (external / "secret.txt").write_text("orig", encoding="utf-8")

        # 1. Symlinked nomulus-internal/ root.
        tree = self.tmp_root / "merge_sym_root"
        (tree / ".git").mkdir(parents=True)
        os.symlink(external, tree / "nomulus-internal")
        code, _out, err = self._run_main(tree, ["merge-internal"])
        self.assertEqual(code, 1)
        self.assertIn("symlink", err)
        self.assertTrue((tree / ".git").is_dir())
        self.assertTrue((external / ".git").is_dir())
        self.assertFalse((tree / "secret.txt").exists())

        # 2. Source symlinks (file, dir, broken) and destination symlinks
        #    (dir, file, broken) all fail before deleting .git or copying.
        cases = {
            "src_file": lambda _t, internal: os.symlink(
                "aaa.txt", internal / "link"
            ),
            "src_dir": lambda _t, internal: os.symlink(
                external, internal / "ext_dir"
            ),
            "src_broken": lambda _t, internal: os.symlink(
                "missing", internal / "dangling"
            ),
            "dst_dir": lambda t, internal: (
                (t / "nested").mkdir(),
                os.symlink(external, t / "nested" / "sub"),
                (internal / "nested" / "sub").mkdir(parents=True),
                (internal / "nested" / "sub" / "secret.txt").write_text(
                    "overwritten", encoding="utf-8"
                ),
            ),
            "dst_file": lambda t, internal: (
                os.symlink(external / "secret.txt", t / "target.txt"),
                (internal / "target.txt").write_text(
                    "overwritten", encoding="utf-8"
                ),
            ),
            "dst_broken": lambda t, internal: (
                os.symlink(external / "missing.txt", t / "target.txt"),
                (internal / "target.txt").write_text(
                    "overwritten", encoding="utf-8"
                ),
            ),
        }
        for name, setup in cases.items():
            with self.subTest(case=name):
                case_tree = self.tmp_root / f"merge_sym_{name}"
                (case_tree / ".git").mkdir(parents=True)
                internal = case_tree / "nomulus-internal"
                (internal / ".git").mkdir(parents=True)
                (internal / "aaa.txt").write_text(
                    "should-not-copy", encoding="utf-8"
                )
                setup(case_tree, internal)

                code, _out, err = self._run_main(case_tree, ["merge-internal"])
                self.assertEqual(code, 1)
                self.assertIn("Refusing to merge symlink:", err)
                self.assertTrue((case_tree / ".git").is_dir())
                self.assertTrue((internal / ".git").is_dir())
                self.assertFalse((case_tree / "aaa.txt").exists())
                self.assertEqual(
                    (external / "secret.txt").read_text(encoding="utf-8"),
                    "orig",
                )

    def test_clone_internal_pins_tools_and_fetches_exact_tag(self):
        tree = self.tmp_root / "repo"
        tree.mkdir()
        tools_dir = self.tmp_root / "tools"
        tools_dir.mkdir()
        calls: list[list[str]] = []

        def fake_run(cmd, **kwargs):
            self.assertEqual(kwargs["cwd"], tree)
            self.assertNotIn("shell", kwargs)
            if cmd[:2] == ["git", "clone"] or "fetch" in cmd:
                self.assertEqual(kwargs["env"]["GIT_ALLOW_PROTOCOL"], "https")
            calls.append(list(cmd))
            if cmd == ["git", "-C", str(tools_dir), "rev-parse", "HEAD"]:
                return subprocess.CompletedProcess(
                    cmd,
                    0,
                    stdout=f"{prepare_release_tree.GCOMPUTE_TOOLS_COMMIT}\n",
                )
            if cmd == ["git", "-C", "nomulus-internal", "rev-parse", "HEAD"]:
                return subprocess.CompletedProcess(cmd, 0, stdout="deadbeef\n")
            return subprocess.CompletedProcess(cmd, 0)

        with unittest.mock.patch.object(
            tempfile, "mkdtemp", return_value=str(tools_dir)
        ):
            with unittest.mock.patch.object(
                subprocess, "run", side_effect=fake_run
            ):
                code, out, err = self._run_main(
                    tree,
                    [
                        "clone-internal",
                        VALID_REPO_URL,
                        "nomulus-20261215-RC00",
                    ],
                )

        self.assertEqual(code, 0, err)
        self.assertEqual(
            calls,
            [
                ["git", "clone", "--no-checkout", "--",
                 prepare_release_tree.GCOMPUTE_TOOLS_URL, str(tools_dir)],
                ["git", "-C", str(tools_dir), "checkout", "--detach",
                 prepare_release_tree.GCOMPUTE_TOOLS_COMMIT],
                ["git", "-C", str(tools_dir), "rev-parse", "HEAD"],
                [sys.executable, str(tools_dir / "git-cookie-authdaemon")],
                ["git", "init", "--", "nomulus-internal"],
                ["git", "-C", "nomulus-internal", "fetch", "--depth", "1",
                 "--", VALID_REPO_URL, "refs/tags/nomulus-20261215-RC00"],
                ["git", "-C", "nomulus-internal", "checkout", "--detach",
                 "FETCH_HEAD"],
                ["git", "-C", "nomulus-internal", "rev-parse", "HEAD"],
            ],
        )
        self.assertEqual(
            out.strip(), "nomulus-internal nomulus-20261215-RC00 at deadbeef"
        )

    def test_clone_internal_validates_inputs_and_existing_dest(self):
        tree = self.tmp_root / "clone_validate"
        tree.mkdir()
        bad_urls = (
            "",
            "--upload-pack=evil",
            "http://example.googlesource.com/r.git",
            "git://example.googlesource.com/r.git",
            "ssh://git@example.googlesource.com/r.git",
            "file:///tmp/repo",
            "ext::sh -c id",
            "https://",
            "https:///nohost",
            "https://[invalid",
            "https://example.com/r.git",
            "https://googlesource.com/r.git",
            "https://.googlesource.com/r.git",
            "https://..googlesource.com/r.git",
            "https://.a.googlesource.com/r.git",
            "https://a..b.googlesource.com/r.git",
            "https://evilgooglesource.com/r.git",
            "https://example.googlesource.com.evil.com/r.git",
            "https://user:pass@example.googlesource.com/r.git",
            "https://user@example.googlesource.com/r.git",
            "https://@example.googlesource.com/r.git",
            "https://example.googlesource.com\\@evil.com/r.git",
            "https://example.googlesource.com:bad/r.git",
            "https://example.googlesource.com:99999/r.git",
            "https://example.googlesource.com/r.git\n",
            "https://example.googlesource.com/r git",
            "https://example.googlesource.com/r\x00git",
            "https://example.googlesource.com/r\x7fgit",
        )
        for url in bad_urls:
            with self.subTest(url=url):
                with unittest.mock.patch.object(subprocess, "run") as run_mock:
                    code, _out, err = self._run_main(
                        tree, ["clone-internal", url, "tag1"]
                    )
                self.assertEqual(code, 1)
                self.assertIn("https:// URL", err)
                run_mock.assert_not_called()

        bad_tags = (
            "",
            "-flag",
            "--upload-pack=x",
            ".dot",
            "a..b",
            "a:refs/heads/main",
            "a/b",
            "a b",
            "tag\n",
            "tag.",
            "tag.lock",
            "a" * 129,
        )
        for tag in bad_tags:
            with self.subTest(tag=tag):
                with unittest.mock.patch.object(subprocess, "run") as run_mock:
                    code, _out, err = self._run_main(
                        tree, ["clone-internal", VALID_REPO_URL, tag]
                    )
                self.assertEqual(code, 1)
                self.assertIn("Invalid release tag", err)
                run_mock.assert_not_called()

        # Existing nomulus-internal directory or broken symlink fails closed.
        os.symlink(self.tmp_root / "missing", tree / "nomulus-internal")
        with unittest.mock.patch.object(subprocess, "run") as run_mock:
            code, _out, err = self._run_main(
                tree, ["clone-internal", VALID_REPO_URL, "tag1"]
            )
        self.assertEqual(code, 1)
        self.assertIn("already exists", err)
        run_mock.assert_not_called()

        (tree / "nomulus-internal").unlink()
        (tree / "nomulus-internal").mkdir()
        with unittest.mock.patch.object(subprocess, "run") as run_mock:
            code, _out, err = self._run_main(
                tree, ["clone-internal", VALID_REPO_URL, "tag1"]
            )
        self.assertEqual(code, 1)
        self.assertIn("already exists", err)
        run_mock.assert_not_called()

    def test_clone_internal_wrong_args_and_subprocess_failure(self):
        tree = self.tmp_root / "clone_err"
        tree.mkdir()
        with unittest.mock.patch.object(subprocess, "run") as run_mock:
            code, _out, err = self._run_main(tree, ["clone-internal", "only1"])
        self.assertEqual(code, 1)
        self.assertIn("Usage:", err)
        run_mock.assert_not_called()

        tools_dir = self.tmp_root / "tools_err"
        tools_dir.mkdir()
        with unittest.mock.patch.object(
            tempfile, "mkdtemp", return_value=str(tools_dir)
        ):
            with unittest.mock.patch.object(
                subprocess,
                "run",
                side_effect=subprocess.CalledProcessError(128, ["git"]),
            ):
                code, _out, _err = self._run_main(
                    tree, ["clone-internal", VALID_REPO_URL, "tag1"]
                )
        self.assertEqual(code, 128)

    def test_clone_internal_rejects_tools_head_mismatch(self):
        tree = self.tmp_root / "clone_mismatch"
        tree.mkdir()
        tools_dir = self.tmp_root / "tools_mismatch"
        tools_dir.mkdir()
        calls: list[list[str]] = []

        def fake_run(cmd, **_kwargs):
            calls.append(list(cmd))
            if cmd == ["git", "-C", str(tools_dir), "rev-parse", "HEAD"]:
                return subprocess.CompletedProcess(
                    cmd, 0, stdout=f"{'f' * 64}\n"
                )
            return subprocess.CompletedProcess(cmd, 0)

        with unittest.mock.patch.object(
            tempfile, "mkdtemp", return_value=str(tools_dir)
        ):
            with unittest.mock.patch.object(
                subprocess, "run", side_effect=fake_run
            ):
                code, _out, err = self._run_main(
                    tree, ["clone-internal", VALID_REPO_URL, "tag1"]
                )

        self.assertEqual(code, 1)
        self.assertIn("gcompute-tools HEAD mismatch", err)
        self.assertEqual(len(calls), 3)
        self.assertFalse(
            any("git-cookie-authdaemon" in arg for c in calls for arg in c)
        )
        self.assertFalse((tree / "nomulus-internal").exists())

    def test_clone_internal_cleans_up_dir_on_fetch_failure(self):
        tree = self.tmp_root / "clone_cleanup"
        tree.mkdir()
        tools_dir = self.tmp_root / "tools_cleanup"
        tools_dir.mkdir()

        def fake_run(cmd, **_kwargs):
            if cmd == ["git", "-C", str(tools_dir), "rev-parse", "HEAD"]:
                return subprocess.CompletedProcess(
                    cmd,
                    0,
                    stdout=f"{prepare_release_tree.GCOMPUTE_TOOLS_COMMIT}\n",
                )
            if cmd == ["git", "init", "--", "nomulus-internal"]:
                (tree / "nomulus-internal" / ".git").mkdir(parents=True)
                return subprocess.CompletedProcess(cmd, 0)
            if "fetch" in cmd:
                raise subprocess.CalledProcessError(128, cmd)
            return subprocess.CompletedProcess(cmd, 0)

        with unittest.mock.patch.object(
            tempfile, "mkdtemp", return_value=str(tools_dir)
        ):
            with unittest.mock.patch.object(
                subprocess, "run", side_effect=fake_run
            ):
                code, _out, _err = self._run_main(
                    tree, ["clone-internal", VALID_REPO_URL, "tag1"]
                )

        self.assertEqual(code, 128)
        self.assertFalse((tree / "nomulus-internal").exists())

    def test_missing_or_unknown_subcommand_prints_usage(self):
        tree = self.tmp_root / "usage"
        tree.mkdir()
        for args in ([], ["bogus"]):
            with self.subTest(args=args):
                code, _out, err = self._run_main(tree, args)
                self.assertEqual(code, 1)
                self.assertIn("Usage:", err)


if __name__ == "__main__":
    unittest.main()
