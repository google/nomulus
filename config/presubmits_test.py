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
"""Unit tests for unittest discovery in config/presubmits.py."""

from __future__ import annotations

import contextlib
import glob
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import unittest.mock

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

import presubmits  # noqa: E402


def _write_marker_test(
    path: Path, marker_file: Path, label: str, extra: str = ""
) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        "import unittest\n"
        f"{extra}"
        "class T(unittest.TestCase):\n"
        "    def test_ok(self):\n"
        f"        with open({str(marker_file)!r}, 'a', encoding='utf-8') as f:"
        "\n"
        f"            f.write({label + chr(10)!r})\n",
        encoding="utf-8",
    )


def _write_marker_init(path: Path, marker_file: Path, label: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        f"with open({str(marker_file)!r}, 'a', encoding='utf-8') as f:\n"
        f"    f.write({label + chr(10)!r})\n",
        encoding="utf-8",
    )


class PresubmitsTest(unittest.TestCase):

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name) / "suite"
        self.root.mkdir()

    def test_find_and_run_unittest_modules_handles_subdirs_and_skips(self):
        tmp = Path(self._tmp.name)
        marker = tmp / "ran.txt"
        (self.root / "top_helper.py").write_text(
            "OK = True\n", encoding="utf-8"
        )
        _write_marker_test(
            self.root / "top_test.py",
            marker,
            "top",
            extra="import top_helper\nassert top_helper.OK\n",
        )
        _write_marker_test(
            self.root / "schema-deployer" / "deploy_test.py",
            marker,
            "hyphenated",
        )
        _write_marker_test(
            self.root / "nested" / "sub_test.py", marker, "nested"
        )
        (self.root / "empty_dir").mkdir()

        # Skipped directories must be ignored even when they contain
        # __init__.py (neither __init__.py nor *_test.py may execute).
        for skipped in (
            "__pycache__",
            "build",
            ".git",
            "cloudbuild-caches",
            os.path.join("src", "main", "generated"),
        ):
            _write_marker_init(
                self.root / skipped / "__init__.py", marker, f"init:{skipped}"
            )
            _write_marker_test(
                self.root / skipped / "ignored_test.py", marker, skipped
            )

        # Symlinked directories and symlinked test files are ignored.
        ext_dir = tmp / "ext_dir"
        _write_marker_init(ext_dir / "__init__.py", marker, "init:ext_dir")
        _write_marker_test(ext_dir / "sym_test.py", marker, "ext_dir")
        os.symlink(ext_dir, self.root / "linked_dir")
        ext_file = tmp / "ext_file_test.py"
        _write_marker_test(ext_file, marker, "ext_file")
        os.symlink(ext_file, self.root / "linked_test.py")

        self.assertEqual(
            presubmits.find_unittest_modules(str(self.root / "linked_dir")), []
        )
        self.assertEqual(
            presubmits.find_unittest_modules(str(self.root)),
            sorted([
                (str(self.root), ["top_test"]),
                (str(self.root / "nested"), ["sub_test"]),
                (str(self.root / "schema-deployer"), ["deploy_test"]),
            ]),
        )

        # Run via run_unittest_suite and capture output to keep presubmit logs
        # clean while verifying real execution and no bytecode writes.
        real_run = subprocess.run
        stderrs: list[str] = []

        def quiet_run(cmd, **kwargs):
            proc = real_run(
                cmd,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                **kwargs,
            )
            if proc.returncode != 0:
                stderrs.append(proc.stderr)
            return proc

        with unittest.mock.patch.object(
            subprocess, "run", side_effect=quiet_run
        ):
            failed = presubmits.run_unittest_suite(str(self.root))
        self.assertFalse(failed, "\n".join(stderrs))
        self.assertEqual(list(self.root.rglob("*.pyc")), [])

        ran = sorted(marker.read_text(encoding="utf-8").splitlines())
        self.assertEqual(ran, ["hyphenated", "nested", "top"])

    def test_run_unittest_suite_reports_failure_and_runs_remaining(self):
        (self.root / "a-dir").mkdir()
        (self.root / "a-dir" / "a_test.py").write_text("", encoding="utf-8")
        (self.root / "b-dir").mkdir()
        (self.root / "b-dir" / "b_test.py").write_text("", encoding="utf-8")

        results = [
            subprocess.CompletedProcess([], returncode=1),
            subprocess.CompletedProcess([], returncode=0),
        ]
        stdout = io.StringIO()
        with unittest.mock.patch.dict(
            os.environ, {"PYTHONPATH": "/existing/path"}, clear=False
        ):
            with unittest.mock.patch.object(
                subprocess, "run", side_effect=results
            ) as run_mock:
                with contextlib.redirect_stdout(stdout):
                    failed = presubmits.run_unittest_suite(str(self.root))

        self.assertTrue(failed)
        self.assertEqual(run_mock.call_count, 2)
        first_cmd = run_mock.call_args_list[0].args[0]
        first_kwargs = run_mock.call_args_list[0].kwargs
        self.assertEqual(
            first_cmd, [sys.executable, "-B", "-m", "unittest", "a_test"]
        )
        self.assertEqual(
            first_kwargs["env"]["PYTHONPATH"],
            f"{os.path.abspath(self.root / 'a-dir')}{os.pathsep}"
            "/existing/path",
        )
        self.assertNotIn("cwd", first_kwargs)
        self.assertIn(
            f"Python unit tests failed in {self.root / 'a-dir'}/"
            " (exit code 1).",
            stdout.getvalue(),
        )

        # Unset/empty PYTHONPATH should not leave a trailing path separator.
        with unittest.mock.patch.dict(
            os.environ, {"PYTHONPATH": ""}, clear=False
        ):
            with unittest.mock.patch.object(
                subprocess,
                "run",
                return_value=subprocess.CompletedProcess([], returncode=0),
            ) as clean_mock:
                self.assertFalse(
                    presubmits.run_unittest_suite(str(self.root))
                )
        self.assertEqual(
            clean_mock.call_args_list[0].kwargs["env"]["PYTHONPATH"],
            os.path.abspath(self.root / "a-dir"),
        )

    def test_verify_release_scripts_runs_all_and_combines_failures(self):
        cases = (
            (False, [0, 0], False),
            (True, [0, 0], True),
            (False, [2, 0], True),
            (True, [0, 3], True),
        )
        scripts = ["release/a_test.sh", "release/b_test.sh"]
        for py_failed, sh_codes, expected_failed in cases:
            with self.subTest(py_failed=py_failed, sh_codes=sh_codes):
                results = [
                    subprocess.CompletedProcess([], returncode=rc)
                    for rc in sh_codes
                ]
                stdout = io.StringIO()
                with unittest.mock.patch.object(
                    presubmits, "run_unittest_suite", return_value=py_failed
                ) as suite_mock:
                    with unittest.mock.patch.object(
                        glob,
                        "glob",
                        return_value=list(reversed(scripts)),
                    ) as glob_mock:
                        with unittest.mock.patch.object(
                            subprocess, "run", side_effect=results
                        ) as run_mock:
                            with contextlib.redirect_stdout(stdout):
                                failed = presubmits.verify_release_scripts()

                self.assertEqual(failed, expected_failed)
                suite_mock.assert_called_once_with("release")
                glob_mock.assert_called_once_with("release/*_test.sh")
                self.assertEqual(
                    run_mock.call_args_list,
                    [
                        unittest.mock.call(["bash", script], check=False)
                        for script in scripts
                    ],
                )
                out = stdout.getvalue()
                for script, rc in zip(scripts, sh_codes):
                    if rc != 0:
                        self.assertIn(
                            f"Release script test failed: {script}"
                            f" (exit code {rc}).",
                            out,
                        )
                    else:
                        self.assertNotIn(script, out)


if __name__ == "__main__":
    unittest.main()
