import pytest
import requests

BASE_URL = "http://control-plane.test"
WORKER_ID = "worker-1"


@pytest.fixture
def session() -> requests.Session:
    return requests.Session()


@pytest.fixture
def base_url() -> str:
    return BASE_URL


@pytest.fixture
def worker_id() -> str:
    return WORKER_ID


@pytest.fixture(autouse=True)
def no_sleep(monkeypatch: pytest.MonkeyPatch) -> None:
    """Every test here runs instantly; sleeping would only slow the suite down."""
    monkeypatch.setattr("worker.time.sleep", lambda seconds: None)
