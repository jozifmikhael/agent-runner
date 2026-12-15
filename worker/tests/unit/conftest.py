import pytest
import requests
from opentelemetry import trace
from opentelemetry.trace import Tracer

from llm import ChatModel, FakeModel

BASE_URL = "http://control-plane.test"
WORKER_ID = "worker-1"


@pytest.fixture
def session() -> requests.Session:
    return requests.Session()


@pytest.fixture
def model() -> ChatModel:
    return FakeModel()


@pytest.fixture
def base_url() -> str:
    return BASE_URL


@pytest.fixture
def worker_id() -> str:
    return WORKER_ID


@pytest.fixture(autouse=True)
def no_sleep(monkeypatch: pytest.MonkeyPatch) -> list[float]:
    """Every test here runs instantly; sleeping would only slow the suite down.

    Records each call's duration so a test can also assert on the back-off it asked for.
    """
    sleeps: list[float] = []
    monkeypatch.setattr("worker.time.sleep", sleeps.append)
    return sleeps


@pytest.fixture
def tracer() -> Tracer:
    return trace.NoOpTracer()
