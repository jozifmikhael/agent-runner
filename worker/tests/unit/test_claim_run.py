import itertools
from collections.abc import Callable

import pytest
import requests
import responses

import control_plane

SLOW_204_SECONDS = control_plane.CLAIM_WAIT_SECONDS
FAST_204_SECONDS = control_plane.MIN_LONG_POLL_SECONDS - 1
MALFORMED_RETRY_AFTER = (
    "1.5",
    "Wed, 21 Oct 2026 07:28:00 GMT",
    "",
    "-5",
    "9" * 5000,
)


@pytest.fixture
def claim_takes(monkeypatch: pytest.MonkeyPatch) -> Callable[[float], None]:
    """Makes the next claim look like it took `seconds`, without actually waiting."""

    def set_duration(seconds: float) -> None:
        readings = itertools.chain((0.0,), itertools.repeat(seconds))
        monkeypatch.setattr("worker.time.monotonic", lambda: next(readings))

    return set_duration


@responses.activate
def test_claim_returns_no_run_on_204(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    claim_takes: Callable[[float], None],
) -> None:
    claim_takes(SLOW_204_SECONDS)
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=204,
    )

    result = control_plane.claim_run(session, base_url, worker_id)

    assert result.run is None


@responses.activate
def test_claim_sends_wait_seconds_and_a_read_timeout_longer_than_it(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=204,
    )

    control_plane.claim_run(session, base_url, worker_id)

    call = responses.calls[0]
    assert f"waitSeconds={control_plane.CLAIM_WAIT_SECONDS}" in call.request.url
    connect_timeout, read_timeout = call.request.req_kwargs["timeout"]
    assert connect_timeout == control_plane.REQUEST_TIMEOUT_SECONDS
    assert read_timeout > control_plane.CLAIM_WAIT_SECONDS


@responses.activate
def test_claim_204_with_retry_after_asks_to_wait_that_long(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    claim_takes: Callable[[float], None],
) -> None:
    claim_takes(SLOW_204_SECONDS)
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=204,
        headers={"Retry-After": "3"},
    )

    result = control_plane.claim_run(session, base_url, worker_id)

    assert result.retry_after == 3


@responses.activate
def test_claim_204_without_retry_after_after_a_full_wait_claims_again_at_once(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    claim_takes: Callable[[float], None],
) -> None:
    claim_takes(SLOW_204_SECONDS)
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=204,
    )

    result = control_plane.claim_run(session, base_url, worker_id)

    assert result.retry_after == 0


@responses.activate
def test_claim_caps_a_huge_retry_after(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    claim_takes: Callable[[float], None],
) -> None:
    claim_takes(SLOW_204_SECONDS)
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=204,
        headers={"Retry-After": "3600"},
    )

    result = control_plane.claim_run(session, base_url, worker_id)

    assert result.retry_after == control_plane.MAX_RETRY_AFTER_SECONDS


@responses.activate
def test_claim_backs_off_on_a_204_that_came_back_too_fast_to_have_waited(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    claim_takes: Callable[[float], None],
) -> None:
    claim_takes(FAST_204_SECONDS)
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=204,
    )

    result = control_plane.claim_run(session, base_url, worker_id)

    assert result.retry_after == control_plane.POLL_INTERVAL_SECONDS


@pytest.mark.parametrize("retry_after", MALFORMED_RETRY_AFTER)
@responses.activate
def test_claim_treats_a_malformed_retry_after_as_absent_after_a_full_wait(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    claim_takes: Callable[[float], None],
    retry_after: str,
) -> None:
    claim_takes(SLOW_204_SECONDS)
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=204,
        headers={"Retry-After": retry_after},
    )

    result = control_plane.claim_run(session, base_url, worker_id)

    assert result.retry_after == 0


@pytest.mark.parametrize("retry_after", ("0", *MALFORMED_RETRY_AFTER))
@responses.activate
def test_claim_backs_off_on_a_fast_204_whatever_retry_after_says(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    claim_takes: Callable[[float], None],
    retry_after: str,
) -> None:
    claim_takes(FAST_204_SECONDS)
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=204,
        headers={"Retry-After": retry_after},
    )

    result = control_plane.claim_run(session, base_url, worker_id)

    assert result.retry_after == control_plane.POLL_INTERVAL_SECONDS


@responses.activate
def test_claim_returns_run_on_200(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    run = {"id": "run-1", "status": "claimed"}
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        json=run,
        status=200,
    )

    result = control_plane.claim_run(session, base_url, worker_id)

    assert result.run == run
    assert result.retry_after == 0


@responses.activate
def test_claim_raises_http_error_on_500(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=500,
    )

    with pytest.raises(requests.HTTPError):
        control_plane.claim_run(session, base_url, worker_id)
