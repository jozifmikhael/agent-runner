import pytest
import requests

import control_plane

HTTP_UNAUTHORIZED = 401
HTTP_FORBIDDEN = 403


def test_submit_without_a_key_is_401_problem(base_url: str) -> None:
    response = requests.post(
        f"{base_url}/api/v1/runs",
        json={"task": "contract-auth"},
        timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
    )

    assert response.status_code == HTTP_UNAUTHORIZED
    assert response.headers["Content-Type"] == "application/problem+json"
    assert response.json()["type"] == "urn:agent-runner:problem:unauthenticated"
    assert response.headers["WWW-Authenticate"] == 'Bearer realm="agent-runner"'


def test_claim_as_another_worker_raises_auth_error_403(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    with pytest.raises(control_plane.ControlPlaneAuthError) as refused:
        control_plane.claim_run(session, base_url, f"{worker_id}-other")

    assert refused.value.status == HTTP_FORBIDDEN


def test_client_key_on_a_worker_path_raises_auth_error_403(
    client_session: requests.Session, base_url: str, worker_id: str
) -> None:
    with pytest.raises(control_plane.ControlPlaneAuthError) as refused:
        control_plane.claim_run(client_session, base_url, worker_id)

    assert refused.value.status == HTTP_FORBIDDEN
