import json
import math

import pytest
from scripted import ScriptedModel, reply

import agent
from llm import ModelReply

TASK = "summarise the report"


def _stage_request(call, *args) -> dict:
    model = ScriptedModel(reply())
    call(model, *args)
    return model.requests[0]


def test_plan_wraps_the_task_in_tags_and_asks_for_medium_effort() -> None:
    request = _stage_request(agent.plan, TASK)

    assert request["system"] == agent.PLAN_SYSTEM
    assert f"<task>\n{TASK}\n</task>" in request["user"]
    assert agent.DATA_NOTICE in request["user"]
    assert request["effort"] == agent.EFFORT_PLAN
    assert request["max_tokens"] == agent.MAX_TOKENS_PLAN
    assert request["json_schema"] is None


def test_implement_sends_task_and_plan_verbatim_in_tags() -> None:
    request = _stage_request(agent.implement, TASK, "1. do it")

    assert request["system"] == agent.IMPLEMENT_SYSTEM
    assert f"<task>\n{TASK}\n</task>" in request["user"]
    assert "<plan>\n1. do it\n</plan>" in request["user"]
    assert request["effort"] == agent.EFFORT_IMPLEMENT
    assert request["max_tokens"] == agent.MAX_TOKENS_IMPLEMENT
    assert request["json_schema"] is None


def test_plan_prompt_says_the_next_stage_has_no_tools() -> None:
    request = _stage_request(agent.plan, TASK)

    assert "it has no tools" in request["system"]


def test_implement_prompt_says_it_has_no_tools_and_must_not_claim_a_test() -> None:
    request = _stage_request(agent.implement, TASK, "1. do it")

    assert "you have no tools" in request["system"]
    assert (
        "Never claim that you ran, tested, saved or looked up anything"
        in request["system"]
    )


def test_verify_sends_the_result_and_asks_for_the_schema() -> None:
    request = _stage_request(agent.verify, TASK, "the summary")

    assert request["system"] == agent.VERIFY_SYSTEM
    assert "<result>\nthe summary\n</result>" in request["user"]
    assert request["effort"] == agent.EFFORT_VERIFY
    assert request["json_schema"] == agent.VERIFY_SCHEMA


def test_verify_schema_has_no_numeric_or_size_bounds() -> None:
    schema_text = repr(agent.VERIFY_SCHEMA)

    for keyword in ("minimum", "maximum", "maxItems"):
        assert keyword not in schema_text


@pytest.mark.parametrize(
    ("stop_reason", "text", "expected"),
    [
        ("refusal", "no", agent.MESSAGE_REFUSED),
        ("max_tokens", "half", agent.MESSAGE_TRUNCATED),
        ("pause_turn", "x", agent.MESSAGE_UNEXPECTED_STOP),
        (None, "x", agent.MESSAGE_UNEXPECTED_STOP),
        ("end_turn", "", agent.MESSAGE_EMPTY),
        ("end_turn", "fine", None),
    ],
)
def test_failure_message_maps_stop_reason_and_empty_text(
    stop_reason: str | None, text: str, expected: str | None
) -> None:
    model_reply: ModelReply = reply(text, stop_reason)

    assert agent.failure_message(model_reply) == expected


def test_parse_evaluation_reads_a_valid_verdict() -> None:
    evaluation = agent.parse_evaluation(
        '{"passed": true, "score": 0.75, "reasons": ["a", "b"]}'
    )

    assert evaluation == agent.Evaluation(True, 0.75, ("a", "b"))


def test_parse_evaluation_cuts_reasons_by_utf16_units_without_splitting_a_pair() -> (
    None
):
    reason = "x" * (agent.MAX_REASON_CHARS - 1) + "\U0001f600"
    verdict = json.dumps({"passed": True, "score": 1, "reasons": [reason]})

    evaluation = agent.parse_evaluation(verdict)

    assert evaluation.reasons == ("x" * (agent.MAX_REASON_CHARS - 1),)


def test_parse_evaluation_strips_nul_from_reasons() -> None:
    verdict = json.dumps({"passed": True, "score": 1, "reasons": ["a\x00b"]})

    assert agent.parse_evaluation(verdict).reasons == ("ab",)


def test_parse_evaluation_accepts_integer_scores_at_the_bounds() -> None:
    assert agent.parse_evaluation('{"passed": false, "score": 0, "reasons": []}') == (
        agent.Evaluation(False, 0.0, ())
    )
    assert (
        agent.parse_evaluation('{"passed": true, "score": 1, "reasons": []}').score
        == 1.0
    )


@pytest.mark.parametrize(
    "text",
    [
        "not json",
        "[]",
        '"passed"',
        '{"passed": "yes", "score": 1, "reasons": []}',
        '{"passed": true, "score": 1.5, "reasons": []}',
        '{"passed": true, "score": -0.1, "reasons": []}',
        '{"passed": true, "score": true, "reasons": []}',
        '{"passed": true, "score": "1", "reasons": []}',
        '{"passed": true, "score": NaN, "reasons": []}',
        '{"passed": true, "score": Infinity, "reasons": []}',
        '{"passed": true, "score": 1e999, "reasons": []}',
        '{"passed": true, "score": 1, "reasons": "fine"}',
        '{"passed": true, "score": 1, "reasons": [1]}',
        '{"passed": true, "score": 1}',
        "[" * 100_000,
    ],
)
def test_parse_evaluation_turns_anything_invalid_into_the_unreadable_value(
    text: str,
) -> None:
    assert agent.parse_evaluation(text) is agent.UNREADABLE_EVALUATION


def test_unreadable_evaluation_is_the_exact_value_the_gate_sends() -> None:
    assert agent.UNREADABLE_EVALUATION == agent.Evaluation(
        False, 0.0, ("evaluation unreadable",)
    )
    assert not math.isnan(agent.UNREADABLE_EVALUATION.score)


def test_parse_evaluation_drops_reasons_beyond_the_maximum() -> None:
    reasons = ", ".join(f'"r{i}"' for i in range(agent.MAX_REASONS + 1))

    evaluation = agent.parse_evaluation(
        '{"passed": true, "score": 1, "reasons": [' + reasons + "]}"
    )

    assert len(evaluation.reasons) == agent.MAX_REASONS
    assert evaluation.reasons[-1] == f"r{agent.MAX_REASONS - 1}"


def test_parse_evaluation_cuts_each_reason_to_the_maximum_length() -> None:
    long_reason = "x" * (agent.MAX_REASON_CHARS + 100)

    evaluation = agent.parse_evaluation(
        '{"passed": true, "score": 1, "reasons": ["' + long_reason + '"]}'
    )

    assert evaluation.reasons == ("x" * agent.MAX_REASON_CHARS,)
