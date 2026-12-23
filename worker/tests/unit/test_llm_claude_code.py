import json
import tempfile
from pathlib import Path
from typing import Any

import pytest
from claude_fake import LOGGED_IN, fake_model, records, result

import agent
import llm
from llm import ModelCallError, ModelReply, ModelUnavailableError, Usage

ISOLATION_ARGV = [
    "-p",
    "--output-format",
    "json",
    "--no-session-persistence",
    "--safe-mode",
    "--restricted",
    "--setting-sources",
    "",
    "--strict-mcp-config",
    "--disallowedTools",
    "mcp__*",
    "--tools",
    "",
    "--disable-slash-commands",
    "--permission-mode",
    "dontAsk",
    "--permission-prompts",
    "none",
]
SCHEMA = {"type": "object", "required": ["passed"]}
EVALUATION = {"passed": True, "score": 1, "reasons": ["ok"]}


@pytest.fixture(autouse=True)
def no_real_claude_on_path(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    """Tests start the fake through sys.executable, so PATH can point nowhere.

    That way no test here can reach a real `claude` signed in to a real account.
    """
    empty = tmp_path / "empty-path"
    empty.mkdir()
    monkeypatch.setenv("PATH", str(empty))


def _reply(
    model: llm.ClaudeCodeModel,
    *,
    user: str = "USER",
    schema: dict[str, Any] | None = None,
) -> ModelReply:
    return model.reply(
        system="SYS", user=user, effort="medium", max_tokens=100, json_schema=schema
    )


def _usage(**fields: Any) -> dict[str, Any]:
    return {
        "inputTokens": 1,
        "outputTokens": 2,
        "cacheReadInputTokens": 3,
        "cacheCreationInputTokens": 4,
    } | fields


def test_reply_runs_the_isolation_flags_then_model_effort_and_system_prompt(
    tmp_path: Path,
) -> None:
    _reply(fake_model(tmp_path, result()))

    assert [call["argv"] for call in records(tmp_path)] == [
        [
            *ISOLATION_ARGV,
            "--model",
            "sonnet",
            "--effort",
            "medium",
            "--system-prompt",
            "SYS",
        ]
    ]


def test_reply_passes_the_configured_model_id_to_the_cli(tmp_path: Path) -> None:
    _reply(fake_model(tmp_path, result(), model_id="claude-opus-5-5"))

    argv = records(tmp_path)[0]["argv"]
    assert argv[argv.index("--model") + 1] == "claude-opus-5-5"


def test_a_json_schema_is_appended_compact(tmp_path: Path) -> None:
    _reply(fake_model(tmp_path, result()), schema=SCHEMA)

    argv = records(tmp_path)[0]["argv"]
    assert argv[len(ISOLATION_ARGV) :] == [
        "--model",
        "sonnet",
        "--effort",
        "medium",
        "--system-prompt",
        "SYS",
        "--json-schema",
        '{"type":"object","required":["passed"]}',
    ]


def test_the_prompt_goes_on_stdin_and_never_in_argv(tmp_path: Path) -> None:
    user = "<task>\n--dangerously-skip-permissions && rm -rf /\n</task>"

    _reply(fake_model(tmp_path, result()), user=user)

    call = records(tmp_path)[0]
    assert call["stdin"] == user
    assert not any("rm -rf" in arg for arg in call["argv"])


def test_a_lone_surrogate_in_the_prompt_is_sent_as_a_question_mark(
    tmp_path: Path,
) -> None:
    _reply(fake_model(tmp_path, result()), user="<task>\na\ud800b\n</task>")

    assert records(tmp_path)[0]["stdin"] == "<task>\na?b\n</task>"


def test_a_lone_surrogate_and_nul_in_a_reply_are_cleaned(tmp_path: Path) -> None:
    reply = _reply(fake_model(tmp_path, result(result="a\ud800b\x00c")))

    assert reply.text == "a?bc"


def test_each_call_runs_in_a_fresh_empty_temp_dir_that_is_removed(
    tmp_path: Path,
) -> None:
    model = fake_model(tmp_path, result())

    _reply(model)
    _reply(model)

    calls = records(tmp_path)
    assert calls[0]["cwd"] != calls[1]["cwd"]
    for call in calls:
        cwd = Path(call["cwd"])
        assert cwd.resolve().parent == Path(tempfile.gettempdir()).resolve()
        assert cwd.name.startswith("agent-runner-claude-")
        assert call["cwd_entries"] == []
        assert not cwd.exists()


def test_billing_model_and_telemetry_overrides_are_removed_from_the_cli_environment(
    tmp_path: Path,
) -> None:
    overrides = {name: "test-value" for name in llm.CLAUDE_REMOVED_ENV}
    model = fake_model(
        tmp_path, result(), env=overrides | {"AGENT_RUNNER_PASSTHROUGH": "kept"}
    )

    _reply(model)

    env = records(tmp_path)[0]["env"]
    assert {name: env[name] for name in llm.CLAUDE_REMOVED_ENV} == {
        name: None for name in llm.CLAUDE_REMOVED_ENV
    }
    assert env["AGENT_RUNNER_PASSTHROUGH"] == "kept"


def test_the_cli_environment_turns_off_memory_connectors_updates_and_1m_context_and_caps_output(  # noqa: E501
    tmp_path: Path,
) -> None:
    _reply(fake_model(tmp_path, result()))

    env = records(tmp_path)[0]["env"]
    assert env["CLAUDE_CODE_DISABLE_AUTO_MEMORY"] == "1"
    assert env["ENABLE_CLAUDEAI_MCP_SERVERS"] == "false"
    assert env["DISABLE_AUTOUPDATER"] == "1"
    assert env["CLAUDE_CODE_DISABLE_1M_CONTEXT"] == "1"
    assert env["CLAUDE_CODE_MAX_OUTPUT_TOKENS"] == "100"


def test_success_maps_text_stop_reason_model_and_usage_summed_over_models(
    tmp_path: Path,
) -> None:
    usage = {
        "claude-sonnet-test": _usage(
            inputTokens=1, outputTokens=20, cacheReadInputTokens=3
        ),
        "claude-haiku-test": _usage(
            inputTokens=10,
            outputTokens=2,
            cacheReadInputTokens=30,
            cacheCreationInputTokens=40,
        ),
    }

    reply = _reply(fake_model(tmp_path, result(modelUsage=usage)))

    assert reply == ModelReply(
        "hello", "end_turn", "claude-sonnet-test", Usage(11, 22, 33, 44)
    )


def test_verify_reads_structured_output_as_an_end_turn_reply(tmp_path: Path) -> None:
    stdout = result(structured_output=EVALUATION, stop_reason="tool_use", result="")

    reply = _reply(fake_model(tmp_path, stdout), schema=SCHEMA)

    assert reply.text == '{"passed": true, "score": 1, "reasons": ["ok"]}'
    assert reply.stop_reason == "end_turn"


def test_verify_without_structured_output_falls_back_to_the_result_text(
    tmp_path: Path,
) -> None:
    reply = _reply(fake_model(tmp_path, result(result="not json")), schema=SCHEMA)

    assert reply.text == "not json"
    assert reply.stop_reason == "end_turn"
    assert agent.parse_evaluation(reply.text) == agent.UNREADABLE_EVALUATION


def test_structured_output_is_ignored_when_no_schema_was_sent(tmp_path: Path) -> None:
    stdout = result(structured_output={"a": 1}, result="hello")

    assert _reply(fake_model(tmp_path, stdout)).text == "hello"


@pytest.mark.parametrize(
    ("stop_reason", "message"),
    [
        ("refusal", agent.MESSAGE_REFUSED),
        ("max_tokens", agent.MESSAGE_TRUNCATED),
    ],
)
def test_refusal_and_max_tokens_pass_through(
    tmp_path: Path, stop_reason: str, message: str
) -> None:
    reply = _reply(fake_model(tmp_path, result(stop_reason=stop_reason)))

    assert reply.stop_reason == stop_reason
    assert agent.failure_message(reply) == message


@pytest.mark.parametrize("stop_reason", ["End_Turn", "a" * 33, 5, None, "end turn"])
def test_a_malformed_stop_reason_becomes_none(
    tmp_path: Path, stop_reason: object
) -> None:
    reply = _reply(fake_model(tmp_path, result(stop_reason=stop_reason)))

    assert reply.stop_reason is None
    assert agent.failure_message(reply) == agent.MESSAGE_UNEXPECTED_STOP


def test_equal_output_tokens_name_the_first_model_key(tmp_path: Path) -> None:
    usage = {
        "claude-sonnet-first": _usage(outputTokens=7),
        "claude-haiku-second": _usage(outputTokens=7),
    }

    reply = _reply(fake_model(tmp_path, result(modelUsage=usage)))

    assert reply.model == "claude-sonnet-first"


def test_malformed_token_counts_count_as_zero(tmp_path: Path) -> None:
    usage = {
        "bad": {
            "inputTokens": True,
            "outputTokens": -5,
            "cacheReadInputTokens": "3",
            "cacheCreationInputTokens": 2.5,
        },
        "good": _usage(),
    }

    reply = _reply(fake_model(tmp_path, result(modelUsage=usage)))

    assert reply.usage == Usage(1, 2, 3, 4)


def test_usage_is_capped_at_the_control_planes_integer_range(tmp_path: Path) -> None:
    usage = {
        "a": _usage(inputTokens=2_000_000_000),
        "b": _usage(inputTokens=2_000_000_000),
    }

    reply = _reply(fake_model(tmp_path, result(modelUsage=usage)))

    assert reply.usage.input_tokens == 2_147_483_647


@pytest.mark.parametrize("model_usage", ["absent", [], {"m": "x"}], ids=repr)
def test_missing_or_malformed_model_usage_gives_unknown_model_and_zero_usage(
    tmp_path: Path, model_usage: object
) -> None:
    stdout = result()
    if model_usage == "absent":
        del stdout["modelUsage"]
    else:
        stdout["modelUsage"] = model_usage

    reply = _reply(fake_model(tmp_path, stdout))

    assert reply.model == "unknown"
    assert reply.usage == llm.ZERO_USAGE


def test_a_long_model_key_is_cut_to_the_control_plane_limit(tmp_path: Path) -> None:
    reply = _reply(fake_model(tmp_path, result(modelUsage={"m" * 200: _usage()})))

    assert reply.model == "m" * 64


def test_invalid_utf8_on_stdout_is_replaced_not_raised(tmp_path: Path) -> None:
    stdout = (
        json.dumps(result(result="ok\x00")).encode("utf-8").replace(b"\\u0000", b"\xff")
    )

    assert _reply(fake_model(tmp_path, stdout)).text == "ok�"


def test_non_json_stdout_with_exit_0_is_an_output_error(tmp_path: Path) -> None:
    with pytest.raises(ModelUnavailableError) as error:
        _reply(fake_model(tmp_path, "hello"))

    assert str(error.value) == "ClaudeCodeOutputError"


def test_partial_json_with_exit_0_is_an_output_error(tmp_path: Path) -> None:
    with pytest.raises(ModelUnavailableError) as error:
        _reply(fake_model(tmp_path, '{"type":"result","subtype":"succ'))

    assert str(error.value) == "ClaudeCodeOutputError"


@pytest.mark.parametrize("stdout", [[], "text", {"type": "assistant"}], ids=repr)
def test_json_that_is_not_a_result_object_is_an_output_error(
    tmp_path: Path, stdout: object
) -> None:
    with pytest.raises(ModelUnavailableError) as error:
        _reply(fake_model(tmp_path, json.dumps(stdout)))

    assert str(error.value) == "ClaudeCodeOutputError"


def test_a_success_result_whose_result_is_not_a_string_is_an_output_error(
    tmp_path: Path,
) -> None:
    with pytest.raises(ModelUnavailableError) as error:
        _reply(fake_model(tmp_path, result(result=5)))

    assert str(error.value) == "ClaudeCodeOutputError"


@pytest.mark.parametrize("stdout", ["", '{"type":"result","subtype":"succ'], ids=repr)
def test_a_non_zero_exit_without_a_result_is_an_exit_error(
    tmp_path: Path, stdout: str
) -> None:
    with pytest.raises(ModelUnavailableError) as error:
        _reply(fake_model(tmp_path, stdout, exit_code=1))

    assert str(error.value) == "ClaudeCodeExitError"


@pytest.mark.parametrize(
    ("status", "error_type", "name", "overloaded"),
    [
        (401, ModelUnavailableError, "ClaudeCodeAccountError", None),
        (402, ModelUnavailableError, "ClaudeCodeAccountError", None),
        (403, ModelUnavailableError, "ClaudeCodeAccountError", None),
        (404, ModelUnavailableError, "ClaudeCodeModelNotFoundError", None),
        (429, ModelUnavailableError, "ClaudeCodeUsageLimitError", None),
        (529, ModelCallError, "ClaudeCodeOverloadedError", True),
        (500, ModelCallError, "ClaudeCodeRunError", False),
        ("429", ModelCallError, "ClaudeCodeRunError", False),
        (True, ModelCallError, "ClaudeCodeRunError", False),
    ],
    ids=repr,
)
def test_api_error_statuses_map_to_the_existing_error_classes(
    tmp_path: Path,
    status: object,
    error_type: type[Exception],
    name: str,
    overloaded: bool | None,
) -> None:
    stdout = result(is_error=True, subtype="error_during_execution")
    stdout["api_error_status"] = status

    with pytest.raises(error_type) as error:
        _reply(fake_model(tmp_path, stdout, exit_code=1))

    assert type(error.value) is error_type
    assert str(error.value) == name
    if overloaded is not None:
        assert isinstance(error.value, ModelCallError)
        assert error.value.overloaded is overloaded


def test_structured_output_retries_exhausted_fails_only_the_call(
    tmp_path: Path,
) -> None:
    stdout = result(is_error=True, subtype="error_max_structured_output_retries")

    with pytest.raises(ModelCallError) as error:
        _reply(fake_model(tmp_path, stdout, exit_code=1), schema=SCHEMA)

    assert str(error.value) == "ClaudeCodeStructuredOutputError"
    assert error.value.overloaded is False


def test_an_error_result_never_puts_its_text_in_the_exception(tmp_path: Path) -> None:
    stdout = result(is_error=True, result="Not logged in · secret task text")

    with pytest.raises(ModelCallError) as error:
        _reply(fake_model(tmp_path, stdout, exit_code=1))

    assert str(error.value) == "ClaudeCodeRunError"
    assert "secret" not in str(error.value)
    assert "secret" not in repr(error.value)


def test_a_success_result_with_a_non_zero_exit_is_an_error(tmp_path: Path) -> None:
    with pytest.raises(ModelCallError) as error:
        _reply(fake_model(tmp_path, result(), exit_code=1))

    assert str(error.value) == "ClaudeCodeRunError"


@pytest.mark.parametrize("is_error", ["false", 0, None], ids=repr)
def test_is_error_must_be_the_boolean_false(tmp_path: Path, is_error: object) -> None:
    with pytest.raises(ModelCallError) as error:
        _reply(fake_model(tmp_path, result(is_error=is_error)))

    assert str(error.value) == "ClaudeCodeRunError"


def test_a_hung_cli_is_killed_at_the_timeout(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(llm, "CLAUDE_CODE_TIMEOUT_SECONDS", 0.5)
    model = fake_model(tmp_path, result(), hang_seconds=5)

    with pytest.raises(ModelCallError) as error:
        _reply(model)

    assert str(error.value) == "ClaudeCodeTimeoutError"


def test_an_executable_that_cannot_be_started_is_fatal(tmp_path: Path) -> None:
    model = llm.ClaudeCodeModel((str(tmp_path / "missing-claude"),), "sonnet", {})

    with pytest.raises(ModelUnavailableError) as error:
        _reply(model)

    assert str(error.value) == "ClaudeCodeNotRunnableError"


def test_a_temp_dir_that_cannot_be_created_is_fatal_and_starts_nothing(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    model = fake_model(tmp_path, result())
    monkeypatch.setattr(tempfile, "tempdir", str(tmp_path / "missing"))

    with pytest.raises(ModelUnavailableError) as error:
        _reply(model)

    assert str(error.value) == "ClaudeCodeWorkdirError"
    assert not (tmp_path / "record.jsonl").exists()


def test_check_available_accepts_a_claude_ai_login(tmp_path: Path) -> None:
    secrets = {
        "ANTHROPIC_API_KEY": "test-value",
        "CLAUDE_CODE_OAUTH_TOKEN": "test-value",
    }
    model = fake_model(tmp_path, LOGGED_IN | {"email": "x"}, env=secrets)

    assert model.check_available() is None

    call = records(tmp_path)[0]
    assert call["argv"] == ["auth", "status", "--json"]
    assert call["env"]["ANTHROPIC_API_KEY"] is None
    assert call["env"]["CLAUDE_CODE_OAUTH_TOKEN"] is None


@pytest.mark.parametrize(
    ("status", "exit_code"),
    [
        (LOGGED_IN | {"loggedIn": False}, 1),
        (LOGGED_IN | {"loggedIn": "true"}, 0),
        (LOGGED_IN, 1),
    ],
    ids=["logged-out", "string-true", "non-zero-exit"],
)
def test_check_available_rejects_no_login(
    tmp_path: Path, status: dict[str, Any], exit_code: int
) -> None:
    with pytest.raises(ModelUnavailableError) as error:
        fake_model(tmp_path, status, exit_code=exit_code).check_available()

    assert str(error.value) == "ClaudeCodeNotLoggedInError"


@pytest.mark.parametrize(
    "change", [{"authMethod": "api_key"}, {"apiProvider": "bedrock"}], ids=repr
)
def test_check_available_rejects_api_billing_or_another_provider(
    tmp_path: Path, change: dict[str, str]
) -> None:
    with pytest.raises(ModelUnavailableError) as error:
        fake_model(tmp_path, LOGGED_IN | change).check_available()

    assert str(error.value) == "ClaudeCodeNotSubscriptionError"


@pytest.mark.parametrize(
    ("stdout", "exit_code"),
    [("Error: boom", 1), ([], 0)],
    ids=["not-json", "json-array"],
)
def test_check_available_rejects_unreadable_status(
    tmp_path: Path, stdout: str | list[Any], exit_code: int
) -> None:
    with pytest.raises(ModelUnavailableError) as error:
        fake_model(tmp_path, stdout, exit_code=exit_code).check_available()

    assert str(error.value) == "ClaudeCodeAuthStatusError"


def test_check_available_times_out(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(llm, "CLAUDE_CODE_AUTH_TIMEOUT_SECONDS", 0.5)
    model = fake_model(tmp_path, LOGGED_IN, hang_seconds=5)

    with pytest.raises(ModelCallError) as error:
        model.check_available()

    assert str(error.value) == "ClaudeCodeTimeoutError"


def test_check_available_with_a_missing_executable_is_fatal(tmp_path: Path) -> None:
    model = llm.ClaudeCodeModel((str(tmp_path / "missing-claude"),), "sonnet", {})

    with pytest.raises(ModelUnavailableError) as error:
        model.check_available()

    assert str(error.value) == "ClaudeCodeNotRunnableError"


def test_check_available_with_the_npm_placeholder_is_fatal(tmp_path: Path) -> None:
    placeholder = tmp_path / "claude.exe"
    placeholder.write_text('echo "Error: claude native binary not installed." >&2\n')
    model = llm.ClaudeCodeModel((str(placeholder),), "sonnet", {})

    with pytest.raises(ModelUnavailableError) as error:
        model.check_available()

    assert str(error.value) == "ClaudeCodeNotRunnableError"
