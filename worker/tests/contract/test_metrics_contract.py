import math
import re
import time

import requests
from conftest import PASSING_EVALUATION, SUCCEEDED, claim_submitted_run

import control_plane

MODEL = "contract-metrics-model"
INPUT_TOKENS = 11
OUTPUT_TOKENS = 7
GAUGE_WAIT_SECONDS = 15  # three default gauge-refresh intervals
GAUGE_POLL_SECONDS = 0.5

Series = dict[tuple[str, frozenset[tuple[str, str]]], float]

SUBMITTED = ("agent_runner_runs_submitted_total", frozenset())
INPUT = (
    "agent_runner_llm_tokens_total",
    frozenset({("kind", "input"), ("model", MODEL)}),
)
OUTPUT = (
    "agent_runner_llm_tokens_total",
    frozenset({("kind", "output"), ("model", MODEL)}),
)
CLAIMED = (
    "agent_runner_claim_wait_seconds_count",
    frozenset({("result", "claimed")}),
)
SUCCEEDED_RUNS = (
    "agent_runner_runs_finished_total",
    frozenset({("status", "succeeded")}),
)
QUEUE_DEPTH = ("agent_runner_queue_depth", frozenset())
AWAITING_APPROVAL = ("agent_runner_runs_awaiting_approval", frozenset())

_LINE = re.compile(r"^([A-Za-z_:][A-Za-z0-9_:]*)(?:\{(.*)\})?\s+(\S+)")
_LABEL = re.compile(r'([A-Za-z_][A-Za-z0-9_]*)="((?:[^"\\]|\\.)*)"')


def _scrape_text(management_url: str) -> str:
    response = requests.get(
        f"{management_url}/actuator/prometheus",
        timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
    )
    response.raise_for_status()
    return response.text


def _scrape(management_url: str) -> Series:
    """Every non-comment `name{labels} value` line. A series absent from the scrape is
    read with `.get(key, 0.0)` by the caller: counters appear on first use."""
    series: Series = {}
    for line in _scrape_text(management_url).splitlines():
        if line.startswith("#"):
            continue
        match = _LINE.match(line)
        if match is None:
            continue
        labels = frozenset(_LABEL.findall(match.group(2) or ""))
        series[(match.group(1), labels)] = float(match.group(3))
    return series


def _delta(before: Series, after: Series, key: tuple[str, frozenset]) -> float:
    return after.get(key, 0.0) - before.get(key, 0.0)


def test_a_finished_run_moves_the_run_claim_and_token_series(
    session: requests.Session,
    client_session: requests.Session,
    base_url: str,
    management_url: str,
    worker_id: str,
) -> None:
    before = _scrape(management_url)

    run = claim_submitted_run(session, client_session, base_url, worker_id)
    control_plane.post_event(
        session,
        base_url,
        worker_id,
        run["id"],
        run["attempt"],
        "plan",
        "Completed plan",
        kind=control_plane.KIND_STAGE_COMPLETED,
        output="plan",
        usage=control_plane.StageUsage(MODEL, INPUT_TOKENS, OUTPUT_TOKENS, 0, 0),
    )
    control_plane.complete_run(
        session,
        base_url,
        worker_id,
        run["id"],
        run["attempt"],
        SUCCEEDED,
        evaluation=PASSING_EVALUATION,
    )
    after = _scrape(management_url)

    assert _delta(before, after, SUBMITTED) == 1
    assert _delta(before, after, INPUT) == INPUT_TOKENS
    assert _delta(before, after, OUTPUT) == OUTPUT_TOKENS
    # Leftover runs claimed and completed on the way add to these two.
    assert _delta(before, after, CLAIMED) >= 1
    assert _delta(before, after, SUCCEEDED_RUNS) >= 1


def test_gauges_report_a_number_after_a_refresh(management_url: str) -> None:
    deadline = time.monotonic() + GAUGE_WAIT_SECONDS
    while True:
        series = _scrape(management_url)
        values = [
            series.get(QUEUE_DEPTH, math.nan),
            series.get(AWAITING_APPROVAL, math.nan),
        ]
        if all(math.isfinite(value) for value in values):
            return
        assert time.monotonic() < deadline, (
            f"gauges still not finite after {GAUGE_WAIT_SECONDS}s: {values}"
        )
        time.sleep(GAUGE_POLL_SECONDS)


def test_the_scrape_carries_no_run_or_worker_id(
    session: requests.Session,
    client_session: requests.Session,
    base_url: str,
    management_url: str,
    worker_id: str,
) -> None:
    run = claim_submitted_run(session, client_session, base_url, worker_id)
    control_plane.complete_run(
        session,
        base_url,
        worker_id,
        run["id"],
        run["attempt"],
        SUCCEEDED,
        evaluation=PASSING_EVALUATION,
    )

    text = _scrape_text(management_url)

    assert "agent_runner_runs_submitted_total" in text
    assert run["id"] not in text
    assert worker_id not in text
