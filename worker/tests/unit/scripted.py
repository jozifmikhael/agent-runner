from typing import Any

from llm import ModelReply, Usage

USAGE = Usage(11, 22, 33, 44)

GOOD_VERDICT = '{"passed": true, "score": 1, "reasons": ["ok"]}'
BAD_VERDICT = '{"passed": false, "score": 0.2, "reasons": ["no"]}'


def reply(
    text: str = "text",
    stop_reason: str | None = "end_turn",
    usage: Usage = USAGE,
    model: str = "claude-test",
) -> ModelReply:
    return ModelReply(text, stop_reason, model, usage)


class ScriptedModel:
    """Plays back one scripted reply or exception per call and records the requests."""

    name = "scripted"

    def __init__(self, *script: ModelReply | BaseException) -> None:
        self._script = list(script)
        self.requests: list[dict[str, Any]] = []

    def check_available(self) -> None:
        return None

    def reply(self, **request: Any) -> ModelReply:
        self.requests.append(request)
        step = self._script.pop(0)
        if isinstance(step, BaseException):
            raise step
        return step
