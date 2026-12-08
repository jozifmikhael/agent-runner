import sys

import pytest
import responses
from scripted import ScriptedModel

import llm
import worker


def _run_main(monkeypatch: pytest.MonkeyPatch, **env: str | None) -> int:
    monkeypatch.setattr(sys, "argv", ["worker.py", "worker-1"])
    for key in (llm.BACKEND_ENV, llm.MODEL_ENV, llm.FAKE_EVAL_ENV):
        monkeypatch.delenv(key, raising=False)
    for key, value in env.items():
        if value is not None:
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
    assert "anthropic or fake" in caplog.text
    assert len(responses.calls) == 0


@responses.activate
def test_main_exits_3_without_claiming_when_the_startup_check_finds_the_model_unusable(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    class UnusableModel(ScriptedModel):
        def check_available(self) -> None:
            raise llm.ModelUnavailableError("NotFoundError")

    def claim_loop(*_: object) -> None:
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
    def fail(*_: object) -> None:
        raise llm.ModelUnavailableError("PaymentRequiredError")

    monkeypatch.setattr(worker, "run_loop", fail)

    exit_code = _run_main(monkeypatch, AGENT_LLM="fake")

    assert exit_code == 3
    assert "stopping: ModelUnavailableError (PaymentRequiredError)" in caplog.text


def test_main_logs_the_backend_and_model_and_returns_0_on_interrupt(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    def interrupt(*_: object) -> None:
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
    def claim_loop(*_: object) -> None:
        pytest.fail("the worker started claiming with an invalid AGENT_FAKE_EVAL")

    monkeypatch.setattr(worker, "run_loop", claim_loop)

    exit_code = _run_main(monkeypatch, AGENT_LLM="fake", AGENT_FAKE_EVAL="maybe")

    assert exit_code == worker.EXIT_MODEL_CONFIG
    assert "AGENT_FAKE_EVAL must be pass or fail" in caplog.text
    assert len(responses.calls) == 0
