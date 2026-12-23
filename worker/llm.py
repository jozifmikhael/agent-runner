"""The model backends; the only module that imports `anthropic` or runs the `claude` CLI."""  # noqa: E501

import json
import os
import re
import shutil
import subprocess
import tempfile
from collections.abc import Iterator, Mapping
from contextlib import contextmanager
from pathlib import Path
from typing import Any, NamedTuple, Protocol

import anthropic

from control_plane import storable_text, truncate_utf16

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
BACKEND_CLAUDE_CODE = "claude-code"
DEFAULT_MODEL = "claude-opus-5-5"
FAKE_PLAN_TASK_CHARS = 50
FAKE_FAILING_SCORE = 0.2
FAKE_FAILING_REASON = "fake evaluation set to fail"

CLAUDE_EXECUTABLE = "claude"
SHIM_SUFFIXES = (".cmd", ".bat", ".ps1")
# npm's global install puts the shims in the prefix folder and the package under
# `node_modules` beside them; the package's `bin` entry is this native binary.
NPM_NATIVE_EXECUTABLE = (
    "node_modules",
    "@anthropic-ai",
    "claude-code",
    "bin",
    "claude.exe",
)
DEFAULT_CLAUDE_CODE_MODEL = "sonnet"
# No `[1m]` suffix and no Fable model: in `-p` mode Claude Code bills Fable and some
# 1M-context requests to usage credits without asking. Nothing may start with `-`, which
# would be read as a flag.
CLAUDE_CODE_MODEL_PATTERN = re.compile(
    r"(?:opus|sonnet|haiku|claude-(?:opus|sonnet|haiku)-[a-z0-9][a-z0-9-]{0,40})"
)
# A whole-call wall clock that includes the CLI's own API retries, so it is longer than
# the SDK's per-attempt MODEL_TIMEOUT_SECONDS.
CLAUDE_CODE_TIMEOUT_SECONDS = 900
CLAUDE_CODE_AUTH_TIMEOUT_SECONDS = 30
CLAUDE_WORKDIR_PREFIX = "agent-runner-claude-"
CLAUDE_AUTH_STATUS_ARGS = ("auth", "status", "--json")
# Each is removed from the CLI's environment: API credentials, so it cannot switch to
# API billing; the OAuth token, so it uses the stored claude.ai login that
# check_available verifies; the base URL, so the login token goes only to Anthropic; the
# model overrides, so `--model sonnet` cannot be remapped to a model the pattern
# refuses; telemetry, so no OpenTelemetry export can carry prompt text.
CLAUDE_REMOVED_ENV = (
    "ANTHROPIC_API_KEY",
    "ANTHROPIC_AUTH_TOKEN",
    "CLAUDE_CODE_OAUTH_TOKEN",
    "ANTHROPIC_BASE_URL",
    "ANTHROPIC_MODEL",
    "ANTHROPIC_DEFAULT_OPUS_MODEL",
    "ANTHROPIC_DEFAULT_SONNET_MODEL",
    "ANTHROPIC_DEFAULT_HAIKU_MODEL",
    "ANTHROPIC_SMALL_FAST_MODEL",
    "CLAUDE_CODE_ENABLE_TELEMETRY",
)
CLAUDE_FIXED_ENV = (
    ("CLAUDE_CODE_DISABLE_AUTO_MEMORY", "1"),
    ("ENABLE_CLAUDEAI_MCP_SERVERS", "false"),
    ("DISABLE_AUTOUPDATER", "1"),
    ("CLAUDE_CODE_DISABLE_1M_CONTEXT", "1"),
)
MAX_OUTPUT_TOKENS_ENV = "CLAUDE_CODE_MAX_OUTPUT_TOKENS"
SUBSCRIPTION_AUTH_METHOD = "claude.ai"
FIRST_PARTY_PROVIDER = "firstParty"
RESULT_TYPE = "result"
RESULT_SUCCESS = "success"
RESULT_STRUCTURED_OUTPUT_RETRIES = "error_max_structured_output_retries"
STOP_REASON_PATTERN = re.compile(r"[a-z_]{1,32}")
# Mirrors the Integer token fields of StageUsageRequest on the control plane.
MAX_TOKEN_COUNT = 2_147_483_647
STATUS_ACCOUNT_REFUSED = (401, 402, 403)
STATUS_NOT_FOUND = 404
STATUS_RATE_LIMITED = 429
USAGE_FIELDS = (
    "inputTokens",
    "outputTokens",
    "cacheReadInputTokens",
    "cacheCreationInputTokens",
)
OUTPUT_TOKENS_INDEX = USAGE_FIELDS.index("outputTokens")
# Checked against `claude --help` of Claude Code 2.1.346. Every tool, MCP server, hook,
# skill, plugin, memory and settings file is off, and no transcript is saved. `--bare`
# is never used (it needs an API key), and no positional argument may follow the
# variadic `--disallowedTools` and `--tools`: the prompt goes on stdin.
CLAUDE_ISOLATION_ARGS = (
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
)

# Class names only, never exception or CLI text, which can echo the task.
ERROR_MODEL_RESPONSE = "ModelResponseError"
ERROR_CLAUDE_NOT_RUNNABLE = "ClaudeCodeNotRunnableError"
ERROR_CLAUDE_WORKDIR = "ClaudeCodeWorkdirError"
ERROR_CLAUDE_TIMEOUT = "ClaudeCodeTimeoutError"
ERROR_CLAUDE_EXIT = "ClaudeCodeExitError"
ERROR_CLAUDE_OUTPUT = "ClaudeCodeOutputError"
ERROR_CLAUDE_ACCOUNT = "ClaudeCodeAccountError"
ERROR_CLAUDE_MODEL_NOT_FOUND = "ClaudeCodeModelNotFoundError"
ERROR_CLAUDE_USAGE_LIMIT = "ClaudeCodeUsageLimitError"
ERROR_CLAUDE_OVERLOADED = "ClaudeCodeOverloadedError"
ERROR_CLAUDE_STRUCTURED_OUTPUT = "ClaudeCodeStructuredOutputError"
ERROR_CLAUDE_RUN = "ClaudeCodeRunError"
ERROR_CLAUDE_AUTH_STATUS = "ClaudeCodeAuthStatusError"
ERROR_CLAUDE_NOT_LOGGED_IN = "ClaudeCodeNotLoggedInError"
ERROR_CLAUDE_NOT_SUBSCRIPTION = "ClaudeCodeNotSubscriptionError"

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
        with _model_errors():
            self._client.models.retrieve(self._model_id)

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
        with _model_errors():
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
        # The SDK does not check a response's shape, so any field can be missing.
        return ModelReply(
            text=_text_of(response),
            stop_reason=_stop_reason(getattr(response, "stop_reason", None)),
            model=_model_name(getattr(response, "model", None)),
            usage=_usage_of(getattr(response, "usage", None)),
        )


class ClaudeCodeModel:
    """Runs each stage through the Claude Code CLI on the owner's claude.ai login.

    Text in, text out, no tools: the task text is untrusted, so the CLI gets nothing
    an injected instruction could use.
    """

    def __init__(
        self, command: tuple[str, ...], model_id: str, base_env: Mapping[str, str]
    ) -> None:
        self.command = command
        self._model_id = model_id
        self._base_env = base_env
        self.name = f"{BACKEND_CLAUDE_CODE} model {model_id}"

    def check_available(self) -> None:
        completed = _run_claude(
            [*self.command, *CLAUDE_AUTH_STATUS_ARGS],
            env=_child_env(self._base_env),
            prompt=None,
            timeout=CLAUDE_CODE_AUTH_TIMEOUT_SECONDS,
        )
        try:
            status = json.loads(_decode(completed.stdout))
        except (ValueError, RecursionError):
            raise ModelUnavailableError(ERROR_CLAUDE_AUTH_STATUS) from None
        if not isinstance(status, dict):
            raise ModelUnavailableError(ERROR_CLAUDE_AUTH_STATUS)
        if completed.returncode != 0 or status.get("loggedIn") is not True:
            raise ModelUnavailableError(ERROR_CLAUDE_NOT_LOGGED_IN)
        if (
            status.get("authMethod") != SUBSCRIPTION_AUTH_METHOD
            or status.get("apiProvider") != FIRST_PARTY_PROVIDER
        ):
            raise ModelUnavailableError(ERROR_CLAUDE_NOT_SUBSCRIPTION)

    def reply(
        self,
        *,
        system: str,
        user: str,
        effort: str,
        max_tokens: int,
        json_schema: dict[str, Any] | None,
    ) -> ModelReply:
        argv = [
            *self.command,
            *CLAUDE_ISOLATION_ARGS,
            "--model",
            self._model_id,
            "--effort",
            effort,
            "--system-prompt",
            system,
        ]
        if json_schema is not None:
            argv += ["--json-schema", json.dumps(json_schema, separators=(",", ":"))]
        completed = _run_claude(
            argv,
            env=_child_env(self._base_env, {MAX_OUTPUT_TOKENS_ENV: str(max_tokens)}),
            prompt=user,
            timeout=CLAUDE_CODE_TIMEOUT_SECONDS,
        )
        return _parse_result(
            _decode(completed.stdout),
            completed.returncode,
            wants_json=json_schema is not None,
        )


def _child_env(
    base_env: Mapping[str, str], extra: Mapping[str, str] | None = None
) -> dict[str, str]:
    env = {k: v for k, v in base_env.items() if k not in CLAUDE_REMOVED_ENV}
    env.update(CLAUDE_FIXED_ENV)
    env.update(extra or {})
    return env


def _decode(stdout: bytes) -> str:
    return stdout.decode("utf-8", errors="replace")


def _run_claude(
    argv: list[str], *, env: dict[str, str], prompt: str | None, timeout: float
) -> subprocess.CompletedProcess[bytes]:
    # Bytes mode: text mode on Windows rewrites each "\n" written to stdin as "\r\n".
    stdin: dict[str, Any] = (
        {"stdin": subprocess.DEVNULL}
        if prompt is None
        else {"input": prompt.encode("utf-8", errors="replace")}
    )
    try:
        # Windows can refuse to delete a directory a just-killed process had open; the
        # leftover is an empty directory in the temp folder.
        workdir = tempfile.TemporaryDirectory(
            prefix=CLAUDE_WORKDIR_PREFIX, ignore_cleanup_errors=True
        )
    except OSError as error:
        raise ModelUnavailableError(ERROR_CLAUDE_WORKDIR) from error
    with workdir as cwd:
        try:
            return subprocess.run(
                argv,
                cwd=cwd,
                env=env,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                timeout=timeout,
                check=False,
                **stdin,
            )
        except subprocess.TimeoutExpired as error:
            raise ModelCallError(ERROR_CLAUDE_TIMEOUT) from error
        except OSError as error:
            raise ModelUnavailableError(ERROR_CLAUDE_NOT_RUNNABLE) from error


def _unreadable_stdout(returncode: int) -> ModelUnavailableError:
    return ModelUnavailableError(
        ERROR_CLAUDE_EXIT if returncode != 0 else ERROR_CLAUDE_OUTPUT
    )


def _parse_result(stdout: str, returncode: int, *, wants_json: bool) -> ModelReply:
    try:
        result = json.loads(stdout)
    except (ValueError, RecursionError):
        # `from None`: JSONDecodeError.doc holds the whole stdout.
        raise _unreadable_stdout(returncode) from None
    if not isinstance(result, dict) or result.get("type") != RESULT_TYPE:
        raise _unreadable_stdout(returncode)
    if (
        returncode != 0
        or result.get("is_error") is not False
        or result.get("subtype") != RESULT_SUCCESS
    ):
        raise _error_of(result)
    structured = result.get("structured_output")
    if wants_json and isinstance(structured, dict):
        # The CLI validated it against the schema, and its last message's own stop
        # reason is a tool call, not end_turn. parse_evaluation still validates it.
        text, stop_reason = json.dumps(structured), STOP_END_TURN
    else:
        text = result.get("result")
        if not isinstance(text, str):
            raise ModelUnavailableError(ERROR_CLAUDE_OUTPUT)
        stop_reason = _stop_reason(result.get("stop_reason"))
    usage, model = _usage_and_model(result.get("modelUsage"))
    return ModelReply(storable_text(text), stop_reason, model, usage)


def _error_of(result: dict[str, Any]) -> Exception:
    """The `result` text of an error result is never read: it can echo the task."""
    status = result.get("api_error_status")
    if isinstance(status, int) and not isinstance(status, bool):
        if status in STATUS_ACCOUNT_REFUSED:
            return ModelUnavailableError(ERROR_CLAUDE_ACCOUNT)
        if status == STATUS_NOT_FOUND:
            return ModelUnavailableError(ERROR_CLAUDE_MODEL_NOT_FOUND)
        if status == STATUS_RATE_LIMITED:
            return ModelUnavailableError(ERROR_CLAUDE_USAGE_LIMIT)
        if status == STATUS_OVERLOADED:
            return ModelCallError(ERROR_CLAUDE_OVERLOADED, overloaded=True)
    if result.get("subtype") == RESULT_STRUCTURED_OUTPUT_RETRIES:
        return ModelCallError(ERROR_CLAUDE_STRUCTURED_OUTPUT)
    return ModelCallError(ERROR_CLAUDE_RUN)


def _stop_reason(value: object) -> str | None:
    if isinstance(value, str) and STOP_REASON_PATTERN.fullmatch(value):
        return value
    return None


def _token_count(value: object) -> int:
    if isinstance(value, int) and not isinstance(value, bool):
        return value if 0 <= value <= MAX_TOKEN_COUNT else 0
    return 0


def _usage_and_model(model_usage: object) -> tuple[Usage, str]:
    """Sum every model the call used, as _usage_of sums fallback attempts."""
    if not isinstance(model_usage, dict):
        return ZERO_USAGE, UNKNOWN_MODEL
    totals = [0] * len(USAGE_FIELDS)
    model = UNKNOWN_MODEL
    most_output = -1
    for name, entry in model_usage.items():
        if not isinstance(entry, dict):
            continue
        counts = [_token_count(entry.get(field)) for field in USAGE_FIELDS]
        totals = [
            min(total + count, MAX_TOKEN_COUNT)
            for total, count in zip(totals, counts, strict=True)
        ]
        if counts[OUTPUT_TOKENS_INDEX] > most_output:
            most_output = counts[OUTPUT_TOKENS_INDEX]
            model = _model_name(name)
    return Usage(*totals), model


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


@contextmanager
def _model_errors() -> Iterator[None]:
    try:
        yield
    except (anthropic.APIError, anthropic.CredentialsError) as error:
        raise _translate(error) from error
    except (ValueError, RecursionError):
        # A 200 whose body is not JSON. `from None`: JSONDecodeError.doc holds the body.
        raise _response_error() from None


def _response_error() -> ModelCallError:
    # `overloaded`: a proxy answering every call with a page would fail the whole queue.
    return ModelCallError(ERROR_MODEL_RESPONSE, overloaded=True)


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
    content = getattr(response, "content", None)
    if not isinstance(content, list):
        raise _response_error()
    texts = [
        getattr(block, "text", None)
        for block in content
        if getattr(block, "type", None) == "text"
    ]
    if not all(isinstance(text, str) for text in texts):
        raise _response_error()
    # The next stage's prompt repeats this text, and the SDK cannot encode a surrogate.
    return storable_text("".join(texts))


def _model_name(model: object) -> str:
    if not isinstance(model, str):
        return UNKNOWN_MODEL
    # The control plane counts UTF-16 units and rejects a blank name.
    cleaned = truncate_utf16(model, MAX_MODEL_LENGTH).strip()
    return cleaned or UNKNOWN_MODEL


def _usage_of(usage: Any) -> Usage:
    """Sum every attempt when a fallback served the reply.

    Top-level usage covers only the final attempt, but the declined one was billed too.
    """
    iterations = getattr(usage, "iterations", None)
    billed = [
        (item, getattr(item, "type", None))
        for item in (iterations if isinstance(iterations, list) else [])
    ]
    if any(kind == "fallback_message" for _, kind in billed):
        attempts = [
            item for item, kind in billed if kind in ("message", "fallback_message")
        ]
    else:
        attempts = [usage]
    return Usage(*(_total_tokens(attempts, field) for field in Usage._fields))


def _total_tokens(attempts: list[Any], field: str) -> int:
    total = sum(_token_count(getattr(item, field, None)) for item in attempts)
    return min(total, MAX_TOKEN_COUNT)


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
    if backend == BACKEND_CLAUDE_CODE:
        return _build_claude_code_model(model_id)
    raise ModelConfigError(
        f"{BACKEND_ENV} must be set to {BACKEND_ANTHROPIC}, {BACKEND_CLAUDE_CODE} "
        f"or {BACKEND_FAKE}"
    )


def _build_claude_code_model(model_id: str | None) -> ClaudeCodeModel:
    model = model_id or DEFAULT_CLAUDE_CODE_MODEL
    if CLAUDE_CODE_MODEL_PATTERN.fullmatch(model) is None:
        raise ModelConfigError(
            f"{MODEL_ENV} for {BACKEND_CLAUDE_CODE} must be opus, sonnet, haiku or a "
            "claude-opus-, claude-sonnet- or claude-haiku- model id"
        )
    path = shutil.which(CLAUDE_EXECUTABLE)
    if path is None:
        raise ModelConfigError(
            f"{BACKEND_CLAUDE_CODE} needs the {CLAUDE_EXECUTABLE} executable on PATH"
        )
    if os.path.splitext(path)[1].lower() in SHIM_SUFFIXES:
        # A shim runs the CLI as a grandchild of cmd.exe, so a timeout kill would leave
        # it running and holding the output pipe, and cmd.exe re-parses the arguments.
        # npm's package ships the native binary itself, which is a direct child.
        native = Path(path).parent.joinpath(*NPM_NATIVE_EXECUTABLE)
        if native.is_file():
            return ClaudeCodeModel((str(native),), model, dict(os.environ))
        raise ModelConfigError(
            f"{CLAUDE_EXECUTABLE} resolves to a .cmd, .bat or .ps1 shim with no native "
            "claude.exe in its npm package; reinstall Claude Code"
        )
    return ClaudeCodeModel((path,), model, dict(os.environ))
