import requests

import control_plane

HTTP_BAD_REQUEST = 400
HTTP_LENGTH_REQUIRED = 411
HTTP_PAYLOAD_TOO_LARGE = 413
HTTP_TOO_MANY_REQUESTS = 429
# One byte over agent-runner.limits.max-request-bytes (1 MiB); the job sets no override.
OVER_LIMIT_BYTES = 1_048_577
# Mirrors agent-runner.rate-limit.submit-per-minute; the job sets no override.
SUBMIT_PER_MINUTE = 60
MAX_LIMIT_ATTEMPTS = 2 * SUBMIT_PER_MINUTE


def _post_without_a_key(base_url: str, data: object) -> requests.Response:
    return requests.post(
        f"{base_url}/api/v1/runs",
        data=data,
        headers={"Content-Type": "application/json"},
        timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
    )


def test_an_oversized_body_without_a_key_is_413_problem(base_url: str) -> None:
    response = _post_without_a_key(base_url, b"x" * OVER_LIMIT_BYTES)

    assert response.status_code == HTTP_PAYLOAD_TOO_LARGE
    assert response.headers["Content-Type"] == "application/problem+json"
    assert response.json()["type"] == "urn:agent-runner:problem:payload-too-large"


def test_a_chunked_body_is_411_problem(base_url: str) -> None:
    # requests sends an iterator body chunked, with no Content-Length.
    response = _post_without_a_key(base_url, iter([b"{}"]))

    assert response.status_code == HTTP_LENGTH_REQUIRED
    assert response.headers["Content-Type"] == "application/problem+json"
    assert response.json()["type"] == "urn:agent-runner:problem:length-required"


def test_the_submit_after_the_bucket_empties_is_429_with_retry_after(
    limit_client_session: requests.Session, base_url: str
) -> None:
    """Spends the whole bucket of contract-limit-client, which no other test uses.

    The filter takes a token before the body is validated, so every `{}` is a 400 that
    creates no run until the bucket is empty. A second run within a minute starts with a
    part-empty bucket and fails the count of 400s; wait a minute or restart the control
    plane.
    """
    rejected = 0
    response = None
    for _ in range(MAX_LIMIT_ATTEMPTS):
        response = limit_client_session.post(
            f"{base_url}/api/v1/runs",
            json={},
            timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
        )
        if response.status_code != HTTP_BAD_REQUEST:
            break
        rejected += 1

    assert response is not None
    assert response.status_code != HTTP_BAD_REQUEST, (
        f"all {MAX_LIMIT_ATTEMPTS} submits were answered 400: the bucket never emptied"
    )
    assert response.status_code == HTTP_TOO_MANY_REQUESTS
    assert rejected >= SUBMIT_PER_MINUTE
    assert response.headers["Content-Type"] == "application/problem+json"
    assert response.json()["type"] == "urn:agent-runner:problem:rate-limited"
    assert response.headers["Retry-After"] == "1"
