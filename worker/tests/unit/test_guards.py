import guards


def test_blank_output_flags_whitespace_only() -> None:
    assert guards.blank_output("task", " \n\t ") == "output is blank"


def test_blank_output_passes_text() -> None:
    assert guards.blank_output("task", "an answer") is None


def test_restates_task_flags_the_task_with_different_case_and_spacing() -> None:
    reason = guards.restates_task("Write  a Haiku", "  write a\nhaiku ")

    assert reason == "output only restates the task"


def test_restates_task_passes_an_answer_that_contains_the_task() -> None:
    assert guards.restates_task("write a haiku", "write a haiku: old pond") is None


def test_first_failure_returns_the_first_guard_in_order() -> None:
    # A blank task makes both guards fail, so only the order decides the reason.
    assert guards.first_failure("  ", "") == "output is blank"


def test_first_failure_returns_none_for_good_output() -> None:
    assert guards.first_failure("write a haiku", "old pond") is None
