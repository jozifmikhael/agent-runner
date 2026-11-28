import pytest
import requests
import responses

import worker


@responses.activate
def test_poll_once_logs_warning_and_returns_on_connection_error(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    caplog: pytest.LogCaptureFixture,
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        body=requests.ConnectionError("connection refused"),
    )

    with caplog.at_level("WARNING"):
        worker.poll_once(session, base_url, worker_id)

    assert "unreachable" in caplog.text


@responses.activate
def test_poll_once_abandons_run_on_run_lost_mid_run(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    caplog: pytest.LogCaptureFixture,
) -> None:
    run = {"id": "run-1"}
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        json=run,
        status=200,
    )
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{run['id']}/events",
        status=409,
    )

    with caplog.at_level("WARNING"):
        worker.poll_once(session, base_url, worker_id)

    assert "abandoning" in caplog.text


@responses.activate
def test_poll_once_propagates_errors_other_than_run_lost(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=500,
    )

    with pytest.raises(requests.HTTPError):
        worker.poll_once(session, base_url, worker_id)
