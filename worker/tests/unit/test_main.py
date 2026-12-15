import sys
from pathlib import Path

import pytest
import responses
from claude_fake import LOGGED_IN, fake_model
from keys import API_KEY
from scripted import ScriptedModel

import llm
import worker


def _run_main(monkeypatch: pytest.MonkeyPatch, **env: str | None) -> int:
    monkeypatch.setattr(sys, "argv", ["worker.py", "worker-1"])
    for key in (llm.BACKEND_ENV, llm.MODEL_ENV, llm.FAKE_EVAL_ENV):
        monkeypatch.delenv(key, raising=False)
    monkeypatch.delenv("CONTROL_PLANE_URL", raising=False)
    monkeypatch.setenv(worker.API_KEY_ENV, API_KEY)
    for key, value in env.items():
        if value is None:
            monkeypatch.delenv(key, raising=False)
        else:
            monkeypatch.setenv(key, value)
    return worker.main()


@responses.activate
@pytest.mark.parametrize("backend", [None, "", "openai", "FAKE"])
def test_main_exits_3_before_claiming_when_the_backend_is_unset_or_invalid(
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
    backend: str | None,
) -> None:
    exit_code = _run_main(monkeypatch, AGENT_LLM=backend)

    assert exit_code == worker.EXIT_MODEL_CONFIG == 3
    assert "AGENT_LLM must be set to anthropic, claude-code or fake" in caplog.text
    assert len(responses.calls) == 0


@responses.activate
def test_main_exits_3_without_claiming_when_the_startup_check_finds_the_model_unusable(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    class UnusableModel(ScriptedModel):
        def check_available(self) -> None:
            raise llm.ModelUnavailableError("NotFoundError")

    def claim_loop(*_: object, **__: object) -> None:
        pytest.fail("the worker started claiming before the startup check passed")

    monkeypatch.setattr(llm, "build_model", lambda *_: UnusableModel())
    monkeypatch.setattr(worker, "run_loop", claim_loop)

    exit_code = _run_main(monkeypatch, AGENT_LLM="fake")

    assert exit_code == 3
    assert "worker worker-1 stopping: ModelUnavailableError" in caplog.text
    assert len(responses.calls) == 0


def test_main_exits_3_when_the_startup_check_cannot_reach_the_model(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    class UnreachableModel(ScriptedModel):
        def check_available(self) -> None:
            raise llm.ModelCallError("APIConnectionError")

    monkeypatch.setattr(llm, "build_model", lambda *_: UnreachableModel())

    exit_code = _run_main(monkeypatch, AGENT_LLM="fake")

    assert exit_code == 3
    assert "stopping: ModelCallError (APIConnectionError)" in caplog.text


def test_main_exits_3_when_the_model_becomes_unavailable_mid_loop(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    def fail(*_: object, **__: object) -> None:
        raise llm.ModelUnavailableError("PaymentRequiredError")

    monkeypatch.setattr(worker, "run_loop", fail)

    exit_code = _run_main(monkeypatch, AGENT_LLM="fake")

    assert exit_code == 3
    assert "stopping: ModelUnavailableError (PaymentRequiredError)" in caplog.text


def test_main_logs_the_backend_and_model_and_returns_0_on_interrupt(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    def interrupt(*_: object, **__: object) -> None:
        raise KeyboardInterrupt

    monkeypatch.setattr(worker, "run_loop", interrupt)

    with caplog.at_level("INFO"):
        exit_code = _run_main(monkeypatch, AGENT_LLM="fake")

    assert exit_code == 0
    assert "with fake model" in caplog.text


@responses.activate
def test_main_exits_3_before_claiming_when_fake_eval_is_invalid(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    def claim_loop(*_: object, **__: object) -> None:
        pytest.fail("the worker started claiming with an invalid AGENT_FAKE_EVAL")

    monkeypatch.setattr(worker, "run_loop", claim_loop)

    exit_code = _run_main(monkeypatch, AGENT_LLM="fake", AGENT_FAKE_EVAL="maybe")

    assert exit_code == worker.EXIT_MODEL_CONFIG
    assert "AGENT_FAKE_EVAL must be pass or fail" in caplog.text
    assert len(responses.calls) == 0


@responses.activate
def test_main_exits_3_before_claiming_when_claude_is_not_on_path(
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
    tmp_path: Path,
) -> None:
    exit_code = _run_main(monkeypatch, AGENT_LLM="claude-code", PATH=str(tmp_path))

    assert exit_code == worker.EXIT_MODEL_CONFIG
    assert "claude-code needs the claude executable on PATH" in caplog.text
    assert len(responses.calls) == 0


@responses.activate
def test_main_exits_3_without_claiming_when_claude_code_is_not_logged_in(
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
    tmp_path: Path,
) -> None:
    def claim_loop(*_: object, **__: object) -> None:
        pytest.fail("the worker started claiming without a claude.ai login")

    model = fake_model(tmp_path, LOGGED_IN | {"loggedIn": False}, exit_code=1)
    monkeypatch.setattr(llm, "build_model", lambda *_: model)
    monkeypatch.setattr(worker, "run_loop", claim_loop)

    exit_code = _run_main(monkeypatch, AGENT_LLM="claude-code")

    assert exit_code == worker.EXIT_MODEL_CONFIG
    assert (
        "worker worker-1 stopping: ModelUnavailableError (ClaudeCodeNotLoggedInError)"
        in caplog.text
    )
    assert len(responses.calls) == 0


def _fail_if_started(*_: object, **__: object) -> None:
    pytest.fail("the worker went on after the API key check failed")


@responses.activate
@pytest.mark.parametrize(
    "key", [None, "", "ar_x\n", "ar x", "ar_x\x7f", "ar_\u00e9"], ids=repr
)
def test_main_exits_4_before_any_request_when_the_api_key_is_missing_or_invalid(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture, key: str | None
) -> None:
    monkeypatch.setattr(llm, "build_model", _fail_if_started)

    exit_code = _run_main(monkeypatch, AGENT_LLM="fake", AGENT_RUNNER_API_KEY=key)

    assert exit_code == worker.EXIT_AUTH_CONFIG == 4
    assert "AGENT_RUNNER_API_KEY is missing or not a valid header value" in caplog.text


def test_main_exits_4_not_3_when_both_the_key_and_the_backend_are_invalid(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    assert _run_main(monkeypatch, AGENT_LLM=None, AGENT_RUNNER_API_KEY=None) == 4


@responses.activate
def test_main_exits_4_after_one_request_when_the_claim_is_refused(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    responses.add(
        responses.POST,
        f"{worker.DEFAULT_BASE_URL}/api/v1/workers/worker-1/claims",
        status=401,
    )

    exit_code = _run_main(monkeypatch, AGENT_LLM="fake")

    assert exit_code == worker.EXIT_AUTH_CONFIG
    assert len(responses.calls) == 1
    assert responses.calls[0].request.headers["Authorization"] == f"Bearer {API_KEY}"
    assert (
        "worker worker-1 stopping: control plane refused worker worker-1's API key "
        "(401)" in caplog.text
    )


@responses.activate
@pytest.mark.parametrize("refused", [False, True], ids=["invalid-header", "refused"])
def test_api_key_never_logged(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture, refused: bool
) -> None:
    secret = "ar_secretvalue"
    if refused:
        responses.add(
            responses.POST,
            f"{worker.DEFAULT_BASE_URL}/api/v1/workers/worker-1/claims",
            status=401,
        )
    key = secret if refused else f"{secret}\n"

    exit_code = _run_main(monkeypatch, AGENT_LLM="fake", AGENT_RUNNER_API_KEY=key)

    assert exit_code == 4
    assert "secretvalue" not in caplog.text


@responses.activate
@pytest.mark.parametrize("log_format", ["JSON", "yaml", "json\nx"])
def test_main_exits_5_on_unknown_log_format(
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
    log_format: str,
) -> None:
    def claim_loop(*_: object, **__: object) -> None:
        pytest.fail("the worker started claiming with an invalid log format")

    monkeypatch.setattr(worker, "run_loop", claim_loop)

    exit_code = _run_main(monkeypatch, AGENT_LLM="fake", AGENT_LOG_FORMAT=log_format)

    assert exit_code == worker.EXIT_LOG_CONFIG == 5
    assert "AGENT_LOG_FORMAT must be text or json" in caplog.text
    assert log_format not in caplog.text
    assert len(responses.calls) == 0
