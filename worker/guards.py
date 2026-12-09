"""Cheap checks on an implement result, run before spending a verify call.

Each guard returns the reason the result is unacceptable, or None. A false positive is
held for a person, so the guards stay conservative.
"""

from collections.abc import Callable

Guard = Callable[[str, str], str | None]


def _normalise(text: str) -> str:
    return " ".join(text.casefold().split())


def blank_output(task: str, result: str) -> str | None:
    return "output is blank" if result.strip() == "" else None


def restates_task(task: str, result: str) -> str | None:
    if _normalise(result) == _normalise(task):
        return "output only restates the task"
    return None


GUARDS: tuple[Guard, ...] = (blank_output, restates_task)


def first_failure(task: str, result: str) -> str | None:
    for guard in GUARDS:
        reason = guard(task, result)
        if reason is not None:
            return reason
    return None
