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
"""Unit tests for config/presubmits.py."""

import os
import sys
import unittest
import unittest.mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import presubmits


def _find_junit4_check():
  for check, message in presubmits.PRESUBMITS.items():
    if "JUnit 4/3" in message:
      return check
  raise AssertionError("JUnit 4/3 presubmit check not found in PRESUBMITS")


class JUnit4PresubmitTest(unittest.TestCase):

  def setUp(self):
    super().setUp()
    self.check = _find_junit4_check()

  def _fails(self, path, content):
    with unittest.mock.patch(
        "builtins.open", unittest.mock.mock_open(read_data=content)
    ):
      return bool(self.check.fails(path))

  def test_rejects_junit4_and_junit3_usages(self):
    test_path = "core/src/test/java/google/registry/example/ExampleTest.java"
    forbidden_samples = [
        "import org.junit.Test;\n",
        "import org.junit.Before;\n",
        "import org.junit.After;\n",
        "import org.junit.Ignore;\n",
        "import org.junit.*;\n",
        "import static org.junit.Assert.assertThrows;\n",
        "import org.junit.runner.RunWith;\n",
        "import org.junit.rules.ExpectedException;\n",
        "@org.junit.Test\nvoid foo() {}\n",
        "import junit.framework.TestCase;\n",
        "import org.junit.jupiterlegacy.Test;\n",
        "import org.junit.platformlegacy.Test;\n",
        (
            "import org.junit.jupiter.api.Test;\n"
            "import static org.junit.Assert.assertThrows;\n"
        ),
        (
            "import static org.junit.Assert.assertThrows;\n"
            "import org.junit.jupiter.api.Test;\n"
        ),
        (
            "import org.junit.platform.suite.api.Suite;\n"
            "import org.junit.Test;\n"
        ),
    ]
    for sample in forbidden_samples:
      with self.subTest(sample=sample.strip()):
        self.assertTrue(self._fails(test_path, sample))

  def test_allows_junit5_and_extensions(self):
    test_path = "core/src/test/java/google/registry/example/ExampleTest.java"
    allowed_samples = [
        "import org.junit.jupiter.api.Test;\n",
        "import static org.junit.jupiter.api.Assertions.assertThrows;\n",
        "import org.junit.platform.suite.api.Suite;\n",
        "import org.junit.platform.suite.api.SelectClasses;\n",
        "import org.junitpioneer.jupiter.RetryingTest;\n",
        "import org.mockito.junit.jupiter.MockitoExtension;\n",
        "import org.testcontainers.junit.jupiter.Testcontainers;\n",
        "// Uses org.junit.jupiter and org.junit.platform APIs.\n",
        "import com.example.org.junit.Foo;\n",
        "import com.example.junit.framework.Foo;\n",
        "import myorg.junit.Foo;\n",
        "import myjunit.framework.Foo;\n",
        (
            "import static org.junit.jupiter.api.Assertions.assertThrows;\n"
            "import org.junit.jupiter.api.Test;\n"
            "import org.junit.platform.suite.api.Suite;\n"
        ),
    ]
    for sample in allowed_samples:
      with self.subTest(sample=sample.strip()):
        self.assertFalse(self._fails(test_path, sample))

  def test_allows_legacy_ide_test_suites(self):
    self.assertFalse(
        self._fails(
            "core/src/test/java/google/registry/rde/RdeTestSuite.java",
            "import org.junit.runner.RunWith;\n",
        )
    )
    self.assertFalse(
        self._fails(
            "core/src/test/java/google/registry/tmch/TmchTestSuite.java",
            "import org.junit.runner.RunWith;\nimport org.junit.runners.Suite;\n",
        )
    )


if __name__ == "__main__":
  unittest.main()
