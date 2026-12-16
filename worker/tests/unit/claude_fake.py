"""Builds a ClaudeCodeModel that runs fake_claude.py instead of the real CLI."""

import json
import os
import sys
from pathlib import Path
from typing import Any

from llm import ClaudeCodeModel

FAKE_CLAUDE = Path(__file__).with_name("fake_claude.py")
RECORD_NAME = "record.jsonl"
LOGGED_IN = {"loggedIn": True, "authMethod": "claude.ai", "apiProvider": "firstParty"}


def result(**fields: Any) -> dict[str, Any]:
    return {
        "type": "result",
        "subtype": "success",
        "is_error": False,
        "result": "hello",
        "stop_reason": "end_turn",
        "modelUsage": {
            "claude-sonnet-test": {
                "inputTokens": 1,
                "outputTokens": 2,
                "cacheReadInputTokens": 3,
                "cacheCreationInputTokens": 4,
            }
        },
    } | fields


def fake_model(
    tmp_path: Path,
    stdout: bytes | str | dict[str, Any] | list[Any] | None = None,
    *,
    exit_code: int = 0,
    hang_seconds: float = 0,
    env: dict[str, str] | None = None,
    model_id: str = "sonnet",
) -> ClaudeCodeModel:
    """`stdout`: bytes are printed as they are, anything else as JSON text."""
    base_env = dict(os.environ) | {
        "FAKE_CLAUDE_RECORD": str(tmp_path / RECORD_NAME),
        "FAKE_CLAUDE_EXIT": str(exit_code),
        "FAKE_CLAUDE_HANG_SECONDS": str(hang_seconds),
    }
    if stdout is not None:
        stdout_file = tmp_path / "stdout"
        if isinstance(stdout, bytes):
            stdout_file.write_bytes(stdout)
        elif isinstance(stdout, str):
            stdout_file.write_bytes(stdout.encode("utf-8"))
        else:
            stdout_file.write_bytes(json.dumps(stdout).encode("utf-8"))
        base_env["FAKE_CLAUDE_STDOUT"] = str(stdout_file)
    return ClaudeCodeModel(
        (sys.executable, str(FAKE_CLAUDE)), model_id, base_env | (env or {})
    )


def records(tmp_path: Path) -> list[dict[str, Any]]:
    path = tmp_path / RECORD_NAME
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text("utf-8").splitlines()]
