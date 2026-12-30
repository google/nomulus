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
"""Unit tests for release/polling.py."""

from __future__ import annotations

import os
import sys
import unittest

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

import polling  # noqa: E402


class FakeClock:
    """Deterministic monotonic clock and matching sleep function."""

    def __init__(self, start: float = 0.0) -> None:
        self.now = start
        self.sleeps: list[float] = []

    def __call__(self) -> float:
        return self.now

    def sleep(self, seconds: float) -> None:
        self.sleeps.append(seconds)
        self.now += seconds


class PollingTest(unittest.TestCase):

    def test_done_on_first_attempt_does_not_sleep(self):
        clock = FakeClock()
        seen: list[int] = []

        def check(attempt: int) -> polling.PollStep[str]:
            seen.append(attempt)
            return polling.PollStep.done("ok")

        result = polling.poll_until(
            check,
            interval_seconds=5,
            max_attempts=3,
            sleep=clock.sleep,
            clock=clock,
        )
        self.assertEqual(result.outcome, polling.PollOutcome.DONE)
        self.assertEqual(result.value, "ok")
        self.assertEqual(result.attempts, 1)
        self.assertEqual(seen, [1])
        self.assertEqual(clock.sleeps, [])

    def test_preserves_falsy_done_values(self):
        for value in (False, 0, "", None):
            with self.subTest(value=value):
                result = polling.poll_until(
                    lambda _attempt, v=value: polling.PollStep.done(v),
                    interval_seconds=1,
                    max_attempts=2,
                    sleep=lambda _s: self.fail("unexpected sleep"),
                )
                self.assertEqual(result.outcome, polling.PollOutcome.DONE)
                self.assertEqual(result.value, value)

    def test_done_after_pending_steps(self):
        clock = FakeClock()
        steps = iter([
            polling.PollStep.pending(),
            polling.PollStep.pending(),
            polling.PollStep.done(42),
        ])
        seen: list[int] = []

        def check(attempt: int) -> polling.PollStep[int]:
            seen.append(attempt)
            return next(steps)

        result = polling.poll_until(
            check,
            interval_seconds=10,
            max_attempts=5,
            sleep=clock.sleep,
            clock=clock,
        )
        self.assertEqual(result.outcome, polling.PollOutcome.DONE)
        self.assertEqual(result.value, 42)
        self.assertEqual(result.attempts, 3)
        self.assertEqual(seen, [1, 2, 3])
        self.assertEqual(clock.sleeps, [10, 10])

    def test_max_attempts_timeout_skips_trailing_sleep(self):
        clock = FakeClock()
        result = polling.poll_until(
            lambda _attempt: polling.PollStep.pending(),
            interval_seconds=5,
            max_attempts=3,
            sleep=clock.sleep,
            clock=clock,
        )
        self.assertEqual(result.outcome, polling.PollOutcome.TIMED_OUT)
        self.assertIsNone(result.value)
        self.assertEqual(result.attempts, 3)
        self.assertEqual(clock.sleeps, [5, 5])

    def test_deadline_clamps_final_sleep_and_probes_at_deadline(self):
        clock = FakeClock(start=100.0)
        result = polling.poll_until(
            lambda _attempt: polling.PollStep.pending(),
            interval_seconds=6,
            timeout_seconds=10,
            sleep=clock.sleep,
            clock=clock,
        )
        self.assertEqual(result.outcome, polling.PollOutcome.TIMED_OUT)
        self.assertEqual(result.attempts, 3)
        self.assertEqual(clock.sleeps, [6, 4])
        self.assertEqual(clock.now, 110.0)

    def test_deadline_allows_success_on_final_probe(self):
        clock = FakeClock()

        def check(attempt: int) -> polling.PollStep[bool]:
            if attempt == 3:
                return polling.PollStep.done(True)
            return polling.PollStep.pending()

        result = polling.poll_until(
            check,
            interval_seconds=6,
            timeout_seconds=10,
            sleep=clock.sleep,
            clock=clock,
        )
        self.assertEqual(result.outcome, polling.PollOutcome.DONE)
        self.assertIs(result.value, True)
        self.assertEqual(clock.sleeps, [6, 4])

    def test_deadline_overrun_inside_check_stops_without_sleeping(self):
        clock = FakeClock()

        def slow_check(_attempt: int) -> polling.PollStep[bool]:
            clock.now += 15
            return polling.PollStep.pending()

        result = polling.poll_until(
            slow_check,
            interval_seconds=5,
            timeout_seconds=10,
            sleep=clock.sleep,
            clock=clock,
        )
        self.assertEqual(result.outcome, polling.PollOutcome.TIMED_OUT)
        self.assertEqual(result.attempts, 1)
        self.assertEqual(clock.sleeps, [])

    def test_whichever_of_max_attempts_or_deadline_hits_first_wins(self):
        with self.subTest(winner="max_attempts"):
            clock = FakeClock()
            result = polling.poll_until(
                lambda _attempt: polling.PollStep.pending(),
                interval_seconds=5,
                max_attempts=2,
                timeout_seconds=100,
                sleep=clock.sleep,
                clock=clock,
            )
            self.assertEqual(result.outcome, polling.PollOutcome.TIMED_OUT)
            self.assertEqual(result.attempts, 2)
            self.assertEqual(clock.sleeps, [5])

        with self.subTest(winner="timeout_seconds"):
            clock = FakeClock()
            result = polling.poll_until(
                lambda _attempt: polling.PollStep.pending(),
                interval_seconds=6,
                max_attempts=10,
                timeout_seconds=10,
                sleep=clock.sleep,
                clock=clock,
            )
            self.assertEqual(result.outcome, polling.PollOutcome.TIMED_OUT)
            self.assertEqual(result.attempts, 3)
            self.assertEqual(clock.sleeps, [6, 4])

    def test_consecutive_errors_exhaust_budget_without_trailing_sleep(self):
        clock = FakeClock()
        steps = iter([
            polling.PollStep.retryable_error("err-1"),
            polling.PollStep.retryable_error("err-2"),
            polling.PollStep.retryable_error("err-3"),
        ])
        result = polling.poll_until(
            lambda _attempt: next(steps),
            interval_seconds=30,
            max_attempts=10,
            max_consecutive_errors=3,
            sleep=clock.sleep,
            clock=clock,
        )
        self.assertEqual(result.outcome, polling.PollOutcome.TOO_MANY_ERRORS)
        self.assertEqual(result.attempts, 3)
        self.assertEqual(result.consecutive_errors, 3)
        self.assertEqual(result.last_error, "err-3")
        self.assertEqual(clock.sleeps, [30, 30])

    def test_pending_resets_consecutive_error_counter(self):
        clock = FakeClock()
        steps = iter([
            polling.PollStep.retryable_error("e1"),
            polling.PollStep.retryable_error("e2"),
            polling.PollStep.pending(),
            polling.PollStep.retryable_error("e3"),
            polling.PollStep.retryable_error("e4"),
            polling.PollStep.done("recovered"),
        ])
        result = polling.poll_until(
            lambda _attempt: next(steps),
            interval_seconds=5,
            max_attempts=10,
            max_consecutive_errors=3,
            sleep=clock.sleep,
            clock=clock,
        )
        self.assertEqual(result.outcome, polling.PollOutcome.DONE)
        self.assertEqual(result.value, "recovered")
        self.assertEqual(result.attempts, 6)
        self.assertEqual(result.consecutive_errors, 0)

    def test_retryable_errors_without_budget_count_toward_max_attempts(self):
        clock = FakeClock()
        result = polling.poll_until(
            lambda attempt: polling.PollStep.retryable_error(f"e{attempt}"),
            interval_seconds=2,
            max_attempts=3,
            sleep=clock.sleep,
            clock=clock,
        )
        self.assertEqual(result.outcome, polling.PollOutcome.TIMED_OUT)
        self.assertEqual(result.attempts, 3)
        self.assertEqual(result.consecutive_errors, 3)
        self.assertEqual(result.last_error, "e3")
        self.assertEqual(clock.sleeps, [2, 2])

    def test_invalid_arguments_raise_value_error(self):
        bad_kwargs = [
            {"interval_seconds": -1, "max_attempts": 1},
            {"interval_seconds": 1},
            {"interval_seconds": 1, "max_attempts": 0},
            {"interval_seconds": 1, "timeout_seconds": 0},
            {"interval_seconds": 1, "timeout_seconds": -5},
            {
                "interval_seconds": 1,
                "max_attempts": 1,
                "max_consecutive_errors": 0,
            },
        ]
        for kwargs in bad_kwargs:
            with self.subTest(kwargs=kwargs):
                with self.assertRaises(ValueError):
                    polling.poll_until(
                        lambda _a: polling.PollStep.pending(), **kwargs
                    )

    def test_unexpected_poll_status_raises_value_error(self):
        bad_step = polling.PollStep(status="bogus")  # type: ignore[arg-type]
        with self.assertRaises(ValueError):
            polling.poll_until(
                lambda _a: bad_step,
                interval_seconds=1,
                max_attempts=2,
                sleep=lambda _s: None,
            )


if __name__ == "__main__":
    unittest.main()
