import json

import requests
import responses

import worker

RUN = {"id": "run-1"}


@responses.activate
def test_process_run_posts_stages_in_order_then_completes_succeeded(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    for _ in worker.STAGES:
        responses.add(
            responses.POST,
            f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN['id']}/events",
            status=200,
        )
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN['id']}/completion",
        status=200,
    )

    worker.process_run(session, base_url, worker_id, RUN)

    event_calls = [call for call in responses.calls if "/events" in call.request.url]
    stages_posted = [json.loads(call.request.body)["stage"] for call in event_calls]
    assert stages_posted == list(worker.STAGES)

    completion_call = responses.calls[-1]
    assert completion_call.request.url.endswith("/completion")
    assert json.loads(completion_call.request.body)["status"] == "succeeded"
