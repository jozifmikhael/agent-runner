"""Builds the tracer provider; the only module that imports the OpenTelemetry SDK."""

from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor
from opentelemetry.sdk.trace.sampling import ALWAYS_ON, ParentBased

OTLP_ENDPOINT_ENV = "OTEL_EXPORTER_OTLP_ENDPOINT"
SERVICE_NAME = "agent-runner-worker"


def build_tracer_provider(worker_id: str, otlp_endpoint: str | None) -> TracerProvider:
    """Return a provider that is never installed as the global one.

    `anthropic` depends on `opentelemetry-api`, so a global SDK provider would let any
    library instrumentation record prompt or completion text. The worker passes its own
    tracer around instead, and the global stays a no-op.

    Without an endpoint there is no processor: spans still exist, so `traceparent` is
    valid, but nothing is exported. The exporter reads the endpoint from the environment
    and appends `/v1/traces` itself.
    """
    provider = TracerProvider(
        resource=Resource.create(
            {"service.name": SERVICE_NAME, "service.instance.id": worker_id}
        ),
        sampler=ParentBased(ALWAYS_ON),
    )
    if otlp_endpoint:
        provider.add_span_processor(BatchSpanProcessor(OTLPSpanExporter()))
    return provider
