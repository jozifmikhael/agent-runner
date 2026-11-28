import pytest
import requests
import responses

import worker


@responses.activate
def test_claim_returns_none_on_204(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=204,
    )

    result = worker.claim_run(session, base_url, worker_id)

    assert result is None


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

    result = worker.claim_run(session, base_url, worker_id)

    assert result == run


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
        worker.claim_run(session, base_url, worker_id)
