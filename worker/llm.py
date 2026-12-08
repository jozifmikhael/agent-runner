"""The model backends; the only module that imports `anthropic`."""

import json
from typing import Any, NamedTuple, Protocol

import anthropic

from control_plane import truncate_utf16

MODEL_MAX_RETRIES = 2
MODEL_TIMEOUT_SECONDS = 600
FALLBACK_BETA = "server-side-fallback-2026-07-01"
# Mirrors TextLimits.MAX_MODEL_LENGTH on the control plane (UTF-16 code units).
MAX_MODEL_LENGTH = 64
UNKNOWN_MODEL = "unknown"
SPEND_LIMIT_ERROR_CODE = "enforced_spend_limit_reached"
STATUS_OVERLOADED = 529
STOP_END_TURN = "end_turn"
FAKE_MODEL_NAME = "fake"
BACKEND_ENV = "AGENT_LLM"
MODEL_ENV = "AGENT_MODEL"
FAKE_EVAL_ENV = "AGENT_FAKE_EVAL"
FAKE_EVAL_PASS = "pass"
FAKE_EVAL_FAIL = "fail"
BACKEND_ANTHROPIC = "anthropic"
BACKEND_FAKE = "fake"
DEFAULT_MODEL = "claude-opus-5-5"
FAKE_PLAN_TASK_CHARS = 50
FAKE_FAILING_SCORE = 0.2
FAKE_FAILING_REASON = "fake evaluation set to fail"

FATAL_ERRORS = (
    anthropic.AuthenticationError,
    anthropic.PermissionDeniedError,
    anthropic.NotFoundError,
    anthropic.PaymentRequiredError,
    anthropic.CredentialsError,
)


class ModelConfigError(Exception):
    """AGENT_LLM or AGENT_FAKE_EVAL is unset or invalid."""


class ModelUnavailableError(Exception):
    """The backend cannot serve any run: bad credential, no access, spend cap.

    Fatal for the worker: retrying or failing the run would only repeat it, so the run
    is left to its lease and the worker stops.
    """


class ModelCallError(Exception):
    """One call failed in a way that may not repeat; affects that run only.

    Carries the exception class name and nothing else, because exception text can echo
    request content.
    """

    def __init__(self, error_class: str, *, overloaded: bool = False) -> None:
        super().__init__(error_class)
        self.error_class = error_class
        self.overloaded = overloaded


class Usage(NamedTuple):
    input_tokens: int
    output_tokens: int
    cache_read_input_tokens: int
    cache_creation_input_tokens: int


ZERO_USAGE = Usage(0, 0, 0, 0)


class ModelReply(NamedTuple):
    text: str
    stop_reason: str | None
    model: str
    usage: Usage


class ChatModel(Protocol):
    name: str

    def check_available(self) -> None: ...

    def reply(
        self,
        *,
        system: str,
        user: str,
        effort: str,
        max_tokens: int,
        json_schema: dict[str, Any] | None,
    ) -> ModelReply: ...


class AnthropicModel:
    def __init__(self, client: anthropic.Anthropic, model_id: str) -> None:
        self._client = client
        self._model_id = model_id
        self.name = f"{BACKEND_ANTHROPIC} model {model_id}"

    def check_available(self) -> None:
        try:
            self._client.models.retrieve(self._model_id)
        except (anthropic.APIError, anthropic.CredentialsError) as error:
            raise _translate(error) from error

    def reply(
        self,
        *,
        system: str,
        user: str,
        effort: str,
        max_tokens: int,
        json_schema: dict[str, Any] | None,
    ) -> ModelReply:
        output_config: dict[str, Any] = {"effort": effort}
        if json_schema is not None:
            output_config["format"] = {"type": "json_schema", "schema": json_schema}
        try:
            response = self._client.beta.messages.create(
                model=self._model_id,
                max_tokens=max_tokens,
                betas=[FALLBACK_BETA],
                fallbacks="default",
                system=[
                    {
                        "type": "text",
                        "text": system,
                        "cache_control": {"type": "ephemeral"},
                    }
                ],
                messages=[{"role": "user", "content": user}],
                output_config=output_config,
            )
        except (anthropic.APIError, anthropic.CredentialsError) as error:
            raise _translate(error) from error
        return ModelReply(
            text=_text_of(response),
            stop_reason=response.stop_reason,
            model=_model_name(response.model),
            usage=_usage_of(response.usage),
        )


class FakeModel:
    """Deterministic stand-in for CI, tests and agents: no network, no credential."""

    name = f"{BACKEND_FAKE} model"

    def __init__(self, evaluation_passes: bool = True) -> None:
        self.evaluation_passes = evaluation_passes

    def check_available(self) -> None:
        return None

    def reply(
        self,
        *,
        system: str,
        user: str,
        effort: str,
        max_tokens: int,
        json_schema: dict[str, Any] | None,
    ) -> ModelReply:
        task = _tagged(user, "task")
        if json_schema is not None:
            text = json.dumps(self._evaluation())
        elif "<plan>" in user:
            text = f"Result for: {task}"
        else:
            text = f"1. {task[:FAKE_PLAN_TASK_CHARS]}"
        return ModelReply(text, STOP_END_TURN, FAKE_MODEL_NAME, ZERO_USAGE)

    def _evaluation(self) -> dict[str, Any]:
        if self.evaluation_passes:
            return {"passed": True, "score": 1, "reasons": ["fake"]}
        return {
            "passed": False,
            "score": FAKE_FAILING_SCORE,
            "reasons": [FAKE_FAILING_REASON],
        }


def _fake_evaluation_passes(fake_eval: str | None) -> bool:
    if fake_eval in (None, "", FAKE_EVAL_PASS):
        return True
    if fake_eval == FAKE_EVAL_FAIL:
        return False
    raise ModelConfigError(
        f"{FAKE_EVAL_ENV} must be {FAKE_EVAL_PASS} or {FAKE_EVAL_FAIL}"
    )


def _tagged(user: str, tag: str) -> str:
    start = user.find(f"<{tag}>")
    end = user.find(f"</{tag}>")
    if start == -1 or end == -1:
        return ""
    return user[start + len(tag) + 2 : end].strip("\n")


def _translate(error: Exception) -> Exception:
    if isinstance(error, FATAL_ERRORS):
        return ModelUnavailableError(type(error).__name__)
    if (
        isinstance(error, anthropic.RateLimitError)
        and error.error_code == SPEND_LIMIT_ERROR_CODE
    ):
        return ModelUnavailableError(type(error).__name__)
    overloaded = (
        isinstance(error, anthropic.APIStatusError)
        and error.status_code == STATUS_OVERLOADED
    )
    return ModelCallError(type(error).__name__, overloaded=overloaded)


def _text_of(response: Any) -> str:
    return "".join(
        block.text
        for block in response.content
        if getattr(block, "type", None) == "text"
    )


def _model_name(model: str) -> str:
    # The control plane counts UTF-16 units and rejects a blank name.
    cleaned = truncate_utf16(model, MAX_MODEL_LENGTH).strip()
    return cleaned or UNKNOWN_MODEL


def _usage_of(usage: Any) -> Usage:
    """Sum every attempt when a fallback served the reply.

    Top-level usage covers only the final attempt, but the declined one was billed too.
    """
    iterations = usage.iterations or []
    if any(item.type == "fallback_message" for item in iterations):
        attempts = [
            item for item in iterations if item.type in ("message", "fallback_message")
        ]
    else:
        attempts = [usage]
    return Usage(
        sum(item.input_tokens for item in attempts),
        sum(item.output_tokens for item in attempts),
        sum(item.cache_read_input_tokens or 0 for item in attempts),
        sum(item.cache_creation_input_tokens or 0 for item in attempts),
    )


def build_model(
    backend: str | None, model_id: str | None, fake_eval: str | None
) -> ChatModel:
    """Require an explicit backend, so a worker never spends money by default."""
    if backend == BACKEND_FAKE:
        return FakeModel(evaluation_passes=_fake_evaluation_passes(fake_eval))
    if backend == BACKEND_ANTHROPIC:
        client = anthropic.Anthropic(
            max_retries=MODEL_MAX_RETRIES, timeout=MODEL_TIMEOUT_SECONDS
        )
        return AnthropicModel(client, model_id or DEFAULT_MODEL)
    raise ModelConfigError(
        f"{BACKEND_ENV} must be set to {BACKEND_ANTHROPIC} or {BACKEND_FAKE}"
    )
