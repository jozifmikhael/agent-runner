from typing import Any

import pytest
import requests

import control_plane

CANCELLED = "cancelled"


def test_heartbeat_after_cancel_raises_run_lost(
    session: requests.Session,
    client_session: requests.Session,
    base_url: str,
    worker_id: str,
    claimed_run: dict[str, Any],
) -> None:
    run_id, attempt = claimed_run["id"], claimed_run["attempt"]

    response = client_session.post(
        f"{base_url}/api/v1/runs/{run_id}/cancel",
        timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
    )

    assert response.status_code == 200
    assert response.json()["status"] == CANCELLED
    with pytest.raises(control_plane.RunLostError):
        control_plane.send_heartbeat(session, base_url, worker_id, run_id, attempt)
