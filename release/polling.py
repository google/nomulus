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
"""Shared stdlib-only polling helper for release scripts (Python 3.9+)."""

from __future__ import annotations

import dataclasses
import enum
import time
from typing import Callable, Generic, Optional, TypeVar

T = TypeVar("T")


class PollStatus(enum.Enum):
    """Status returned by a single poll probe."""

    DONE = "done"
    PENDING = "pending"
    RETRYABLE_ERROR = "retryable_error"


@dataclasses.dataclass(frozen=True)
class PollStep(Generic[T]):
    """Outcome of a single poll probe."""

    status: PollStatus
    value: Optional[T] = None
    message: str = ""

    @classmethod
    def done(cls, value: T) -> PollStep[T]:
        """Signals that polling reached a terminal value."""
        return cls(PollStatus.DONE, value=value)

    @classmethod
    def pending(cls) -> PollStep[T]:
        """Signals that the operation is still running (resets error count)."""
        return cls(PollStatus.PENDING)

    @classmethod
    def retryable_error(cls, message: str = "") -> PollStep[T]:
        """Signals a transient probe failure counted against error budget."""
        return cls(PollStatus.RETRYABLE_ERROR, message=message)


class PollOutcome(enum.Enum):
    """Reason poll_until returned."""

    DONE = "done"
    TIMED_OUT = "timed_out"
    TOO_MANY_ERRORS = "too_many_errors"


@dataclasses.dataclass(frozen=True)
class PollResult(Generic[T]):
    """Final result returned by poll_until."""

    outcome: PollOutcome
    value: Optional[T] = None
    attempts: int = 0
    consecutive_errors: int = 0
    last_error: str = ""


def poll_until(
    check: Callable[[int], PollStep[T]],
    *,
    interval_seconds: float,
    max_attempts: Optional[int] = None,
    timeout_seconds: Optional[float] = None,
    max_consecutive_errors: Optional[int] = None,
    sleep: Callable[[float], object] = time.sleep,
    clock: Callable[[], float] = time.monotonic,
) -> PollResult[T]:
    """Calls check(attempt) until done, timed out, or error budget expires.

    Args:
        check: Probe called with the 1-based attempt number.
        interval_seconds: Delay between consecutive probes (must be >= 0).
        max_attempts: Optional maximum number of probes (must be >= 1).
        timeout_seconds: Optional monotonic deadline in seconds (must be > 0).
            At least one of max_attempts or timeout_seconds must be provided.
            The final sleep is clamped to the remaining time before running one
            last probe at the deadline.
        max_consecutive_errors: Optional limit on consecutive RETRYABLE_ERROR
            steps before stopping with TOO_MANY_ERRORS (must be >= 1). A
            PENDING step resets the counter.
        sleep: Sleep function, injectable for tests.
        clock: Monotonic clock function, injectable for tests.

    Returns:
        A PollResult describing why polling stopped and any terminal value.
    """
    if interval_seconds < 0:
        raise ValueError("interval_seconds must be non-negative")
    if max_attempts is None and timeout_seconds is None:
        raise ValueError(
            "At least one of max_attempts or timeout_seconds must be set"
        )
    if max_attempts is not None and max_attempts < 1:
        raise ValueError("max_attempts must be at least 1")
    if timeout_seconds is not None and timeout_seconds <= 0:
        raise ValueError("timeout_seconds must be positive")
    if max_consecutive_errors is not None and max_consecutive_errors < 1:
        raise ValueError("max_consecutive_errors must be at least 1")

    deadline = None if timeout_seconds is None else clock() + timeout_seconds
    attempt = 0
    consecutive_errors = 0
    last_error = ""

    while True:
        attempt += 1
        step = check(attempt)
        if step.status is PollStatus.DONE:
            return PollResult(
                outcome=PollOutcome.DONE,
                value=step.value,
                attempts=attempt,
            )
        if step.status is PollStatus.RETRYABLE_ERROR:
            consecutive_errors += 1
            last_error = step.message
            if (
                max_consecutive_errors is not None
                and consecutive_errors >= max_consecutive_errors
            ):
                return PollResult(
                    outcome=PollOutcome.TOO_MANY_ERRORS,
                    attempts=attempt,
                    consecutive_errors=consecutive_errors,
                    last_error=last_error,
                )
        elif step.status is PollStatus.PENDING:
            consecutive_errors = 0
        else:
            raise ValueError(f"Unexpected poll status: {step.status!r}")

        if max_attempts is not None and attempt >= max_attempts:
            return PollResult(
                outcome=PollOutcome.TIMED_OUT,
                attempts=attempt,
                consecutive_errors=consecutive_errors,
                last_error=last_error,
            )

        wait_seconds = interval_seconds
        if deadline is not None:
            remaining = deadline - clock()
            if remaining <= 0:
                return PollResult(
                    outcome=PollOutcome.TIMED_OUT,
                    attempts=attempt,
                    consecutive_errors=consecutive_errors,
                    last_error=last_error,
                )
            wait_seconds = min(wait_seconds, remaining)

        sleep(wait_seconds)
