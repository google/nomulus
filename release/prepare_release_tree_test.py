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
import stat
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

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


def _stage_tree(root: Path) -> Path:
    (root / "release").mkdir(parents=True)
    (root / "core").mkdir(parents=True)
    (root / "proxy" / "kubernetes").mkdir(parents=True)
    (root / "jetty").mkdir(parents=True)
    shutil.copy(
        REPO_ROOT / "release" / "prepare_release_tree.py",
        root / "release" / "prepare_release_tree.py",
    )
    # Release builds run presubmits after pinning Dockerfiles; unpin the staged
    # copy so this test passes both on a raw checkout and in a release build.
    for comp in ("core", "proxy", "jetty"):
        text = (REPO_ROOT / comp / "Dockerfile").read_text(encoding="utf-8")
        if PINNED_FROM_RE.search(text):
            text = re.sub(
                r"^FROM gcr\.io/.+",
                f"FROM {BASE_IMAGE}",
                text,
                flags=re.MULTILINE,
            )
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

        code, _out, err = self._run_main(
            tree,
            ["pin-base-images", PROJECT, f"--ubuntu=@{DIGEST}", "core",
             "unknown"],
        )
        self.assertEqual(code, 1)
        self.assertIn("Unknown component: unknown", err)
        self.assertEqual(
            (tree / "core" / "Dockerfile").read_text(encoding="utf-8"),
            core_orig,
        )

        (tree / "jetty" / "Dockerfile").write_text(
            "FROM other:latest\n", encoding="utf-8"
        )
        code, _out, err = self._run_main(
            tree,
            ["pin-base-images", PROJECT, f"--ubuntu=@{DIGEST}", "core",
             "jetty"],
        )
        self.assertEqual(code, 1)
        self.assertIn(f"jetty/Dockerfile doesn't use {BASE_IMAGE}", err)
        self.assertEqual(
            (tree / "core" / "Dockerfile").read_text(encoding="utf-8"),
            core_orig,
        )

        (tree / "jetty" / "Dockerfile").unlink()
        code, _out, err = self._run_main(
            tree,
            ["pin-base-images", PROJECT, f"--ubuntu=@{DIGEST}", "core",
             "jetty"],
        )
        self.assertEqual(code, 1)
        self.assertIn("jetty/Dockerfile does not exist", err)
        self.assertEqual(
            (tree / "core" / "Dockerfile").read_text(encoding="utf-8"),
            core_orig,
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
            ["set-proxy-project", "a", "b"],
        ):
            with self.subTest(args=args):
                code, _out, _err = self._run_main(tree, args)
                self.assertEqual(code, 1)

        manifest = (
            tree / "proxy" / "kubernetes" / "proxy-deployment-alpha.yaml"
        )
        manifest.unlink()
        code, _out, err = self._run_main(tree, ["set-proxy-project", PROJECT])
        self.assertEqual(code, 1)
        self.assertIn("No proxy/kubernetes/proxy-*.yaml", err)

    def test_merge_internal_copies_dotfiles_overwrites_and_cleans_git(self):
        tree = self.tmp_root / "merge"
        (tree / ".git").mkdir(parents=True)
        (tree / ".git" / "HEAD").write_text("ref: main\n", encoding="utf-8")
        (tree / "keep.txt").write_text("keep", encoding="utf-8")
        ro_file = tree / "nested" / "config.yaml"
        ro_file.parent.mkdir(parents=True)
        ro_file.write_text("old", encoding="utf-8")
        ro_file.chmod(0o444)
        os.symlink("old-target", tree / "link")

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
        os.symlink("new-target", internal / "link")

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
        self.assertTrue((tree / "link").is_symlink())
        self.assertEqual(os.readlink(tree / "link"), "new-target")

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

    def test_clone_internal_rewrites_daemon_and_clones_tag(self):
        tree = self.tmp_root / "repo"
        tree.mkdir()
        tools_dir = self.tmp_root / "tools"
        tools_dir.mkdir()
        calls: list[list[str]] = []

        def fake_run(cmd, **kwargs):
            self.assertEqual(kwargs["cwd"], tree)
            self.assertNotIn("shell", kwargs)
            calls.append(list(cmd))
            if cmd[:2] == ["git", "clone"] and cmd[2] == (
                prepare_release_tree.GCOMPUTE_TOOLS_URL
            ):
                daemon = Path(cmd[3]) / "git-cookie-authdaemon"
                daemon.write_text(
                    "#!/usr/bin/python\n# /usr/bin/python\n", encoding="utf-8"
                )
                daemon.chmod(0o755)
                return subprocess.CompletedProcess(cmd, 0)
            if cmd == ["git", "-C", "nomulus-internal", "rev-parse", "HEAD"]:
                return subprocess.CompletedProcess(cmd, 0, stdout="deadbeef\n")
            return subprocess.CompletedProcess(cmd, 0)

        with mock.patch.object(
            tempfile, "mkdtemp", return_value=str(tools_dir)
        ):
            with mock.patch.object(subprocess, "run", side_effect=fake_run):
                code, out, err = self._run_main(
                    tree,
                    [
                        "clone-internal",
                        "https://example.com/internal.git",
                        "nomulus-20261215-RC00",
                    ],
                )

        self.assertEqual(code, 0, err)
        daemon = tools_dir / "git-cookie-authdaemon"
        self.assertEqual(
            daemon.read_text(encoding="utf-8"),
            "#!/usr/bin/python3\n# /usr/bin/python3\n",
        )
        self.assertTrue(daemon.stat().st_mode & stat.S_IXUSR)
        self.assertEqual(
            calls,
            [
                [
                    "git",
                    "clone",
                    prepare_release_tree.GCOMPUTE_TOOLS_URL,
                    str(tools_dir),
                ],
                [str(daemon)],
                [
                    "git",
                    "clone",
                    "--depth",
                    "1",
                    "--branch",
                    "nomulus-20261215-RC00",
                    "https://example.com/internal.git",
                    "nomulus-internal",
                ],
                ["git", "-C", "nomulus-internal", "rev-parse", "HEAD"],
            ],
        )
        self.assertEqual(
            out.strip(), "nomulus-internal nomulus-20261215-RC00 at deadbeef"
        )

    def test_clone_internal_wrong_args_and_subprocess_failure(self):
        tree = self.tmp_root / "clone_err"
        tree.mkdir()
        with mock.patch.object(subprocess, "run") as run_mock:
            code, _out, err = self._run_main(tree, ["clone-internal", "only1"])
        self.assertEqual(code, 1)
        self.assertIn("Usage:", err)
        run_mock.assert_not_called()

        tools_dir = self.tmp_root / "tools_err"
        tools_dir.mkdir()
        with mock.patch.object(
            tempfile, "mkdtemp", return_value=str(tools_dir)
        ):
            with mock.patch.object(
                subprocess,
                "run",
                side_effect=subprocess.CalledProcessError(128, ["git"]),
            ):
                code, _out, _err = self._run_main(
                    tree,
                    ["clone-internal", "https://example.com/r.git", "tag1"],
                )
        self.assertEqual(code, 128)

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
