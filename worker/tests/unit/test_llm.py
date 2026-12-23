import json
import shutil
from pathlib import Path
from types import SimpleNamespace
from typing import Any

import anthropic
import httpx2
import pytest

import agent
import llm
from llm import (
    AnthropicModel,
    ClaudeCodeModel,
    FakeModel,
    ModelCallError,
    ModelUnavailableError,
)

REQUEST = httpx2.Request("POST", "http://api.test/v1/messages")


def _status_error(
    error_class: type[anthropic.APIStatusError],
    status: int,
    body: object = None,
) -> anthropic.APIStatusError:
    response = httpx2.Response(status, request=REQUEST)
    return error_class("failed", response=response, body=body)


def _usage(**fields: Any) -> SimpleNamespace:
    values = {
        "input_tokens": 1,
        "output_tokens": 2,
        "cache_read_input_tokens": 3,
        "cache_creation_input_tokens": 4,
        "iterations": None,
    }
    return SimpleNamespace(**(values | fields))


def _response(**fields: Any) -> SimpleNamespace:
    values = {
        "content": [SimpleNamespace(type="text", text="hello")],
        "stop_reason": "end_turn",
        "model": "claude-test",
        "usage": _usage(),
    }
    return SimpleNamespace(**(values | fields))


class _RecordingClient:
    """Records what the SDK would send; the real SDK is never called."""

    def __init__(self, response: Any = None, error: Exception | None = None) -> None:
        self.requests: list[dict[str, Any]] = []
        self.retrieved: list[str] = []
        self._response = response if response is not None else _response()
        self._error = error
        self.beta = SimpleNamespace(messages=SimpleNamespace(create=self._create))
        self.models = SimpleNamespace(retrieve=self._retrieve)

    def _create(self, **request: Any) -> Any:
        self.requests.append(request)
        if self._error is not None:
            raise self._error
        return self._response

    def _retrieve(self, model_id: str) -> None:
        self.retrieved.append(model_id)
        if self._error is not None:
            raise self._error


def _call(client: _RecordingClient, schema: dict | None = None) -> llm.ModelReply:
    return AnthropicModel(client, "claude-test").reply(  # type: ignore[arg-type]
        system="SYS", user="USER", effort="medium", max_tokens=100, json_schema=schema
    )


def test_request_carries_system_cache_control_fallbacks_and_effort() -> None:
    client = _RecordingClient()

    _call(client)

    assert client.requests == [
        {
            "model": "claude-test",
            "max_tokens": 100,
            "betas": ["server-side-fallback-2026-07-01"],
            "fallbacks": "default",
            "system": [
                {
                    "type": "text",
                    "text": "SYS",
                    "cache_control": {"type": "ephemeral"},
                }
            ],
            "messages": [{"role": "user", "content": "USER"}],
            "output_config": {"effort": "medium"},
        }
    ]


def test_request_never_sets_sampling_thinking_or_top_level_cache_control() -> None:
    client = _RecordingClient()

    _call(client)

    for forbidden in ("temperature", "top_p", "top_k", "thinking", "cache_control"):
        assert forbidden not in client.requests[0]


def test_json_schema_goes_inside_output_config_unchanged() -> None:
    client = _RecordingClient()
    schema = {"type": "object"}

    _call(client, schema)

    assert client.requests[0]["output_config"] == {
        "effort": "medium",
        "format": {"type": "json_schema", "schema": schema},
    }


def test_text_concatenates_text_blocks_in_order_and_ignores_the_rest() -> None:
    content = [
        SimpleNamespace(type="thinking", thinking="secret reasoning"),
        SimpleNamespace(type="text", text="one "),
        SimpleNamespace(type="fallback"),
        SimpleNamespace(type="text", text="two"),
    ]

    reply = _call(_RecordingClient(_response(content=content)))

    assert reply.text == "one two"


def test_reply_reports_stop_reason_and_model_and_usage() -> None:
    reply = _call(_RecordingClient(_response(stop_reason="refusal")))

    assert reply.stop_reason == "refusal"
    assert reply.model == "claude-test"
    assert reply.usage == llm.Usage(1, 2, 3, 4)


def test_none_cache_fields_count_as_zero() -> None:
    usage = _usage(cache_read_input_tokens=None, cache_creation_input_tokens=None)

    reply = _call(_RecordingClient(_response(usage=usage)))

    assert reply.usage == llm.Usage(1, 2, 0, 0)


def test_usage_sums_both_attempts_when_a_fallback_served_the_reply() -> None:
    declined = SimpleNamespace(
        type="message",
        input_tokens=10,
        output_tokens=20,
        cache_read_input_tokens=30,
        cache_creation_input_tokens=40,
    )
    served = SimpleNamespace(
        type="fallback_message",
        input_tokens=1,
        output_tokens=2,
        cache_read_input_tokens=3,
        cache_creation_input_tokens=4,
    )

    reply = _call(
        _RecordingClient(_response(usage=_usage(iterations=[declined, served])))
    )

    assert reply.usage == llm.Usage(11, 22, 33, 44)


def test_usage_ignores_iterations_when_no_fallback_served() -> None:
    only_message = SimpleNamespace(
        type="message",
        input_tokens=99,
        output_tokens=99,
        cache_read_input_tokens=99,
        cache_creation_input_tokens=99,
    )

    reply = _call(_RecordingClient(_response(usage=_usage(iterations=[only_message]))))

    assert reply.usage == llm.Usage(1, 2, 3, 4)


def test_model_name_is_cut_and_stripped_of_nul() -> None:
    long_name = "m\x00" + "x" * 200

    reply = _call(_RecordingClient(_response(model=long_name)))

    assert reply.model == "m" + "x" * (llm.MAX_MODEL_LENGTH - 1)


def test_model_name_is_cut_by_utf16_units_not_code_points() -> None:
    reply = _call(_RecordingClient(_response(model="\U0001f600" * 100)))

    assert reply.model == "\U0001f600" * (llm.MAX_MODEL_LENGTH // 2)


@pytest.mark.parametrize("blank", ["", " \t", "\x00"])
def test_a_blank_model_name_becomes_unknown(blank: str) -> None:
    reply = _call(_RecordingClient(_response(model=blank)))

    assert reply.model == llm.UNKNOWN_MODEL


@pytest.mark.parametrize(
    "error",
    [
        _status_error(anthropic.AuthenticationError, 401),
        _status_error(anthropic.PermissionDeniedError, 403),
        _status_error(anthropic.NotFoundError, 404),
        _status_error(anthropic.PaymentRequiredError, 402),
        anthropic.CredentialsError("no credential"),
        _status_error(
            anthropic.RateLimitError,
            429,
            {"error": {"details": {"error_code": "enforced_spend_limit_reached"}}},
        ),
    ],
)
def test_account_level_errors_are_fatal(error: Exception) -> None:
    with pytest.raises(ModelUnavailableError) as raised:
        _call(_RecordingClient(error=error))

    assert str(raised.value) == type(error).__name__


def test_an_ordinary_rate_limit_fails_only_the_run() -> None:
    error = _status_error(anthropic.RateLimitError, 429, {"error": {}})

    with pytest.raises(ModelCallError) as raised:
        _call(_RecordingClient(error=error))

    assert raised.value.error_class == "RateLimitError"
    assert not raised.value.overloaded


def test_a_529_is_marked_overloaded() -> None:
    error = _status_error(anthropic.OverloadedError, 529)

    with pytest.raises(ModelCallError) as raised:
        _call(_RecordingClient(error=error))

    assert raised.value.error_class == "OverloadedError"
    assert raised.value.overloaded


def test_a_connection_error_carries_only_its_class_name() -> None:
    error = anthropic.APIConnectionError(request=REQUEST)

    with pytest.raises(ModelCallError) as raised:
        _call(_RecordingClient(error=error))

    assert str(raised.value) == "APIConnectionError"


def test_check_available_retrieves_the_model() -> None:
    client = _RecordingClient()

    AnthropicModel(client, "claude-test").check_available()  # type: ignore[arg-type]

    assert client.retrieved == ["claude-test"]


def test_check_available_raises_unavailable_for_an_unknown_model() -> None:
    client = _RecordingClient(error=_status_error(anthropic.NotFoundError, 404))

    with pytest.raises(ModelUnavailableError):
        AnthropicModel(client, "nope").check_available()  # type: ignore[arg-type]


def _fake_reply(user: str, schema: dict | None = None) -> llm.ModelReply:
    return FakeModel().reply(
        system="s", user=user, effort="low", max_tokens=1, json_schema=schema
    )


def test_fake_plan_is_numbered_first_fifty_characters_of_the_task() -> None:
    task = "t" * 80

    reply = _fake_reply(f"<task>\n{task}\n</task>\n\nnotice")

    assert reply.text == "1. " + "t" * 50
    assert (reply.stop_reason, reply.model) == ("end_turn", "fake")
    assert reply.usage == llm.ZERO_USAGE


def test_fake_result_echoes_the_task() -> None:
    user = "<task>\ndo it\n</task>\n\n<plan>\n1. x\n</plan>"

    assert _fake_reply(user).text == "Result for: do it"


def test_fake_verify_passes() -> None:
    reply = _fake_reply("<task>\nx\n</task>", {"type": "object"})

    assert reply.text == '{"passed": true, "score": 1, "reasons": ["fake"]}'


def test_build_model_requires_an_explicit_backend() -> None:
    for backend in (None, "", "openai", "FAKE", "Claude-Code", "claude_code"):
        with pytest.raises(llm.ModelConfigError) as error:
            llm.build_model(backend, None, None)

        assert (
            str(error.value)
            == "AGENT_LLM must be set to anthropic, claude-code or fake"
        )


def test_build_model_returns_the_fake_without_any_credential() -> None:
    assert isinstance(llm.build_model("fake", None, None), FakeModel)


def test_fake_verify_fails_when_set_to_fail() -> None:
    model = FakeModel(evaluation_passes=False)

    reply = model.reply(
        system="s",
        user="<task>\nx\n</task>",
        effort="low",
        max_tokens=1,
        json_schema={"type": "object"},
    )

    assert json.loads(reply.text) == {
        "passed": False,
        "score": llm.FAKE_FAILING_SCORE,
        "reasons": [llm.FAKE_FAILING_REASON],
    }
    assert llm.FAKE_FAILING_SCORE == 0.2


def test_build_model_rejects_an_unknown_fake_eval() -> None:
    for value in ("PASS", "yes", " fail"):
        with pytest.raises(
            llm.ModelConfigError, match="AGENT_FAKE_EVAL must be pass or fail"
        ):
            llm.build_model("fake", None, value)


def test_build_model_defaults_the_fake_to_pass() -> None:
    for value in (None, "", "pass"):
        reply = llm.build_model("fake", None, value).reply(
            system="s",
            user="<task>\nx\n</task>",
            effort="low",
            max_tokens=1,
            json_schema={"type": "object"},
        )

        assert json.loads(reply.text)["passed"] is True


def test_build_model_builds_a_failing_fake_for_fail() -> None:
    model = llm.build_model("fake", None, "fail")

    assert isinstance(model, FakeModel)
    assert model.evaluation_passes is False


def test_build_model_ignores_fake_eval_for_anthropic(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setenv("ANTHROPIC_API_KEY", "unused")

    model = llm.build_model("anthropic", None, "garbage")

    assert isinstance(model, AnthropicModel)


MODEL_ERROR = (
    "AGENT_MODEL for claude-code must be opus, sonnet, haiku or a claude-opus-, "
    "claude-sonnet- or claude-haiku- model id"
)


def _claude_on_path(monkeypatch: pytest.MonkeyPatch, path: str | None) -> None:
    monkeypatch.setattr(shutil, "which", lambda _: path)


def test_build_model_builds_claude_code_with_the_resolved_executable(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setattr(shutil, "which", lambda name: f"/opt/bin/{name}")

    model = llm.build_model("claude-code", None, None)

    assert isinstance(model, ClaudeCodeModel)
    assert model.command == ("/opt/bin/claude",)
    assert model.name == "claude-code model sonnet"


@pytest.mark.parametrize("model_id", [None, ""], ids=repr)
def test_build_model_defaults_claude_code_to_sonnet(
    monkeypatch: pytest.MonkeyPatch, model_id: str | None
) -> None:
    _claude_on_path(monkeypatch, "/opt/bin/claude")

    model = llm.build_model("claude-code", model_id, None)

    assert model.name == "claude-code model sonnet"


@pytest.mark.parametrize(
    "model_id", ["opus", "haiku", "claude-sonnet-5-5", "claude-opus-5-5"]
)
def test_build_model_accepts_claude_code_model_ids(
    monkeypatch: pytest.MonkeyPatch, model_id: str
) -> None:
    _claude_on_path(monkeypatch, "/opt/bin/claude")

    model = llm.build_model("claude-code", model_id, None)

    assert model.name == f"claude-code model {model_id}"


@pytest.mark.parametrize(
    "model_id",
    [
        "-p",
        "--dangerously-skip-permissions",
        "fable",
        "claude-fable-5-1",
        "opus[1m]",
        "claude-sonnet-5-5[1m]",
        "Sonnet",
        "sonnet ",
        "gpt-5",
    ],
    ids=repr,
)
def test_build_model_rejects_unsafe_or_credit_billed_models(
    monkeypatch: pytest.MonkeyPatch, model_id: str
) -> None:
    def fail(_: str) -> None:
        pytest.fail("the executable was looked up before the model was validated")

    monkeypatch.setattr(shutil, "which", fail)

    with pytest.raises(llm.ModelConfigError) as error:
        llm.build_model("claude-code", model_id, None)

    assert str(error.value) == MODEL_ERROR


def test_build_model_rejects_a_missing_claude_executable(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _claude_on_path(monkeypatch, None)

    with pytest.raises(llm.ModelConfigError) as error:
        llm.build_model("claude-code", None, None)

    assert str(error.value) == "claude-code needs the claude executable on PATH"


NO_NATIVE_EXE_MESSAGE = (
    "claude resolves to a .cmd, .bat or .ps1 shim with no native claude.exe in its "
    "npm package; reinstall Claude Code"
)


def _npm_native_exe(npm_dir: Path) -> Path:
    return npm_dir.joinpath(*llm.NPM_NATIVE_EXECUTABLE)


@pytest.mark.parametrize("shim", ["claude.cmd", "claude.ps1", "CLAUDE.CMD"])
def test_build_model_runs_the_native_exe_inside_an_npm_install(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path, shim: str
) -> None:
    npm_dir = tmp_path / "npm"
    exe = _npm_native_exe(npm_dir)
    exe.parent.mkdir(parents=True)
    exe.write_text("native")
    _claude_on_path(monkeypatch, str(npm_dir / shim))

    model = llm.build_model("claude-code", None, None)

    assert isinstance(model, ClaudeCodeModel)
    assert model.command == (str(exe),)


@pytest.mark.parametrize(
    "shim", ["claude.cmd", "CLAUDE.CMD", "claude.bat", "claude.ps1"]
)
def test_build_model_rejects_a_shim_without_a_native_exe_in_its_npm_package(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path, shim: str
) -> None:
    _claude_on_path(monkeypatch, str(tmp_path / "npm" / shim))

    with pytest.raises(llm.ModelConfigError) as error:
        llm.build_model("claude-code", None, None)

    assert str(error.value) == NO_NATIVE_EXE_MESSAGE


def test_build_model_rejects_a_folder_in_place_of_the_native_exe(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    npm_dir = tmp_path / "npm"
    _npm_native_exe(npm_dir).mkdir(parents=True)
    _claude_on_path(monkeypatch, str(npm_dir / "claude.cmd"))

    with pytest.raises(llm.ModelConfigError) as error:
        llm.build_model("claude-code", None, None)

    assert str(error.value) == NO_NATIVE_EXE_MESSAGE


def test_build_model_looks_only_beside_the_shim(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    exe = _npm_native_exe(tmp_path)
    exe.parent.mkdir(parents=True)
    exe.write_text("native")
    _claude_on_path(monkeypatch, str(tmp_path / "npm" / "claude.cmd"))

    with pytest.raises(llm.ModelConfigError) as error:
        llm.build_model("claude-code", None, None)

    assert str(error.value) == NO_NATIVE_EXE_MESSAGE


def test_build_model_ignores_fake_eval_for_claude_code(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _claude_on_path(monkeypatch, "/opt/bin/claude")

    model = llm.build_model("claude-code", None, "garbage")

    assert isinstance(model, ClaudeCodeModel)


MESSAGE = {
    "id": "msg_test",
    "type": "message",
    "role": "assistant",
    "model": "claude-test",
    "content": [{"type": "text", "text": "hello"}],
    "stop_reason": "end_turn",
    "stop_sequence": None,
    "usage": {"input_tokens": 1, "output_tokens": 2},
}


def _model_serving(
    content: bytes,
    content_type: str = "application/json",
    sent: list[bytes] | None = None,
) -> AnthropicModel:
    """The real SDK, answered by a transport that never leaves the process."""

    def serve(request: httpx2.Request) -> httpx2.Response:
        if sent is not None:
            sent.append(request.read())
        return httpx2.Response(
            200, content=content, headers={"content-type": content_type}
        )

    client = anthropic.Anthropic(
        api_key="test-key-not-a-secret",
        base_url="http://api.test",
        http_client=httpx2.Client(transport=httpx2.MockTransport(serve)),
    )
    return AnthropicModel(client, "claude-test")


def _message(**fields: Any) -> bytes:
    return json.dumps(MESSAGE | fields).encode("ascii")


@pytest.mark.parametrize(
    ("content", "content_type"),
    [
        (b'{"id":"m","content":[{"ty', "application/json"),
        (b'{"id":"\xff"}', "application/json"),
        (b"[" * 20_000 + b"]" * 20_000, "application/json"),
        (b"<html></html>", "text/html"),
        (b"[]", "application/json"),
        (_message(content=None), "application/json"),
        (_message(content=[{"type": "text", "text": None}]), "application/json"),
    ],
    ids=[
        "cut-short",
        "not-utf8",
        "deeply-nested",
        "html",
        "array",
        "null-content",
        "null-text",
    ],
)
def test_a_malformed_response_fails_the_run_and_backs_off(
    content: bytes, content_type: str
) -> None:
    with pytest.raises(ModelCallError) as caught:
        agent.plan(_model_serving(content, content_type), "task")

    assert caught.value.error_class == "ModelResponseError"
    assert caught.value.overloaded
    assert caught.value.__cause__ is None


def test_check_available_reports_a_malformed_response() -> None:
    with pytest.raises(ModelCallError):
        _model_serving(b'{"id":').check_available()


@pytest.mark.parametrize("field", ["model", "usage", "stop_reason"])
def test_a_reply_without_one_of_its_other_fields_is_kept(field: str) -> None:
    plan = agent.plan(_model_serving(_message(**{field: None})), "task")

    assert plan.text == "hello"
    assert plan.model == ("unknown" if field == "model" else "claude-test")
    assert plan.usage.output_tokens == (0 if field == "usage" else 2)
    assert plan.stop_reason == (None if field == "stop_reason" else "end_turn")


@pytest.mark.parametrize("count", [-1, 2_147_483_648, None, "7", True])
def test_token_counts_the_control_plane_refuses_are_not_sent(count: object) -> None:
    usage = {"input_tokens": count, "output_tokens": 2}

    plan = agent.plan(_model_serving(_message(usage=usage)), "task")

    assert plan.usage == llm.Usage(0, 2, 0, 0)


@pytest.mark.parametrize(
    "iterations", [5, [None], ["x"], {"a": 1}, [{"type": "message"}]], ids=str
)
def test_malformed_iterations_fall_back_to_the_top_level_usage(
    iterations: object,
) -> None:
    usage = {"input_tokens": 1, "output_tokens": 2, "iterations": iterations}

    plan = agent.plan(_model_serving(_message(usage=usage)), "task")

    assert plan.usage == llm.Usage(1, 2, 0, 0)


def test_a_fallback_attempt_without_counts_is_zero() -> None:
    usage = {
        "input_tokens": 1,
        "output_tokens": 2,
        "iterations": [{"type": "fallback_message"}],
    }

    plan = agent.plan(_model_serving(_message(usage=usage)), "task")

    assert plan.usage == llm.ZERO_USAGE


def test_a_token_sum_stays_within_what_the_control_plane_accepts() -> None:
    attempt = _usage(input_tokens=2_000_000_000)
    iterations = [
        SimpleNamespace(**(vars(attempt) | {"type": kind}))
        for kind in ("message", "fallback_message")
    ]
    client = _RecordingClient(_response(usage=_usage(iterations=iterations)))

    assert _call(client).usage.input_tokens == 2_147_483_647


@pytest.mark.parametrize("stop_reason", ["", "End turn\n", "x" * 33, 5])
def test_an_unreadable_stop_reason_is_dropped(stop_reason: object) -> None:
    client = _RecordingClient(_response(stop_reason=stop_reason))

    assert _call(client).stop_reason is None


def test_a_reply_with_a_lone_surrogate_can_be_sent_in_the_next_prompt() -> None:
    sent: list[bytes] = []
    text = [{"type": "text", "text": "a\ud800b\x00c"}]
    model = _model_serving(_message(content=text), sent=sent)

    plan = agent.plan(model, "task")
    agent.implement(model, "task", plan.text)

    assert plan.text == "a?bc"
    assert "<plan>\\na?bc\\n</plan>" in sent[1].decode("utf-8")
