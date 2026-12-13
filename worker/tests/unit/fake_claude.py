"""Stands in for the `claude` CLI in tests; run as a script, never imported.

Stdlib only, so it lists the watched environment names again instead of importing `llm`.
Behaviour comes from environment variables the test sets:

- FAKE_CLAUDE_RECORD: a file to append one JSON line to (argv, stdin, cwd, env).
- FAKE_CLAUDE_HANG_SECONDS: sleep this long first.
- FAKE_CLAUDE_STDOUT: a file whose bytes are written to stdout unchanged.
- FAKE_CLAUDE_EXIT: the exit code.
"""

import json
import os
import sys
import time

# Every name in llm.CLAUDE_REMOVED_ENV and llm.CLAUDE_FIXED_ENV, then the output cap.
WATCHED = (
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
    "CLAUDE_CODE_DISABLE_AUTO_MEMORY",
    "ENABLE_CLAUDEAI_MCP_SERVERS",
    "DISABLE_AUTOUPDATER",
    "CLAUDE_CODE_DISABLE_1M_CONTEXT",
    "CLAUDE_CODE_MAX_OUTPUT_TOKENS",
    "AGENT_RUNNER_PASSTHROUGH",
)


def main() -> int:
    record = os.environ.get("FAKE_CLAUDE_RECORD")
    if record:
        entry = {
            "argv": sys.argv[1:],
            "stdin": sys.stdin.buffer.read().decode("utf-8"),
            "cwd": os.getcwd(),
            "cwd_entries": sorted(os.listdir(".")),
            "env": {name: os.environ.get(name) for name in WATCHED},
        }
        with open(record, "a", encoding="utf-8") as handle:
            handle.write(json.dumps(entry) + "\n")
    time.sleep(float(os.environ.get("FAKE_CLAUDE_HANG_SECONDS", "0")))
    stdout = os.environ.get("FAKE_CLAUDE_STDOUT")
    if stdout:
        with open(stdout, "rb") as handle:
            sys.stdout.buffer.write(handle.read())
        sys.stdout.buffer.flush()
    return int(os.environ.get("FAKE_CLAUDE_EXIT", "0"))


if __name__ == "__main__":
    sys.exit(main())
