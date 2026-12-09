import os
import uuid
from typing import Any

import pytest
import requests

import control_plane

MAX_CLAIMS_PER_RUN = 50
SUCCEEDED = "succeeded"
PASSING_EVALUATION = control_plane.Evaluation(True, 1.0, ("contract",))


@pytest.fixture(scope="session")
def base_url() -> str:
    """Fails instead of skipping when CONTRACT_REQUIRED is set, so CI cannot go green
    on a suite that never ran."""
    url = os.environ.get("CONTROL_PLANE_URL")
    if url:
        return url
    if os.environ.get("CONTRACT_REQUIRED"):
        pytest.fail("CONTRACT_REQUIRED is set but CONTROL_PLANE_URL is not")
    pytest.skip("CONTROL_PLANE_URL is not set; no control plane to test against")


@pytest.fixture
def session() -> requests.Session:
    return requests.Session()


@pytest.fixture
def worker_id() -> str:
    return f"contract-{uuid.uuid4().hex[:12]}"


def submit_run(session: requests.Session, base_url: str) -> str:
    response = session.post(
        f"{base_url}/api/v1/runs",
        json={"task": f"contract-{uuid.uuid4()}"},
        timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
    )
    response.raise_for_status()
    return response.json()["id"]


@pytest.fixture
def claimed_run(
    session: requests.Session, base_url: str, worker_id: str
) -> dict[str, Any]:
    """Submits a run and claims until that run comes back.

    Other runs met on the way (left by other tests or earlier suite runs) are completed,
    so the test depends neither on queue order nor on the queue being empty.
    """
    run_id = submit_run(session, base_url)
    for _ in range(MAX_CLAIMS_PER_RUN):
        run = control_plane.claim_run(session, base_url, worker_id).run
        assert run is not None, f"queue empty before run {run_id} was claimed"
        if run["id"] == run_id:
            return run
        control_plane.complete_run(
            session,
            base_url,
            worker_id,
            run["id"],
            run["attempt"],
            SUCCEEDED,
            evaluation=PASSING_EVALUATION,
        )
    pytest.fail(f"run {run_id} not claimed within {MAX_CLAIMS_PER_RUN} claims")
