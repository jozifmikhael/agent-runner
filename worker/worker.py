"""Creates a worker to claim runs from the control plane."""

import argparse
import contextvars
import logging
import os
import sys
import threading
import time
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from datetime import datetime
from functools import partial
from typing import Any, NamedTuple

import requests
from opentelemetry.trace import Span, Status, StatusCode, Tracer

import agent
import guards
import llm
import log_format
import tracing
from control_plane import (
    KIND_STAGE_COMPLETED,
    POLL_INTERVAL_SECONDS,
    ControlPlaneAuthError,
    Evaluation,
    RunLostError,
    StageUsage,
    claim_run,
    complete_run,
    describe_error,
    is_transient,
    new_session,
    post_event,
    send_heartbeat,
)
from llm import ChatModel, ModelCallError, ModelReply, ModelUnavailableError

DEFAULT_BASE_URL = "http://127.0.0.1:8080"
# A 529 or an unreadable answer usually means the whole service is affected, so claiming
# the next run at once would only fail it too.
MODEL_ERROR_BACKOFF_SECONDS = 60
CLAIM_ERROR_BACKOFF_SECONDS = 10
# A control plane that hands out claims but refuses events would otherwise use up the
# attempts of every queued run. Below its `agent-runner.workers.offline-after` (75s).
RUN_ERROR_BACKOFF_SECONDS = 60
# Together the control plane's default 30s lease (`agent-runner.lease.duration`), long
# enough for a restart; losing the lease ends the wait sooner.
COMPLETION_RETRY_DELAYS_SECONDS = (1, 2, 4, 8, 15)
EXIT_MODEL_CONFIG = 3
EXIT_AUTH_CONFIG = 4
EXIT_LOG_CONFIG = 5
API_KEY_ENV = "AGENT_RUNNER_API_KEY"
# Printable ASCII without space: anything else could split or corrupt the header;
# the key format itself is the control plane's rule.
FIRST_KEY_CHAR = "\x21"
LAST_KEY_CHAR = "\x7e"

# A third of the control plane's default 30s lease (`agent-runner.lease.duration`), so a
# run survives two missed beats. The lease length itself is read from the claim.
HEARTBEAT_INTERVAL_SECONDS = 10

log = logging.getLogger(__name__)


class HeartbeatHandle(NamedTuple):
    thread: threading.Thread
    stop: threading.Event
    lost: threading.Event


class RunContext(NamedTuple):
    session: requests.Session
    base_url: str
    worker_id: str
    run_id: str
    attempt: int
    heartbeat: HeartbeatHandle
    model: ChatModel
    tracer: Tracer


def _heartbeat_until_stopped(
    base_url: str,
    worker_id: str,
    run_id: str,
    attempt: int,
    lease_seconds: float,
    stop: threading.Event,
    lost: threading.Event,
    *,
    api_key: str,
) -> None:
    """Runs on its own thread with its own Session, since Session is not thread-safe.

    `stop.wait` doubles as the loop's sleep, so `stop_heartbeat` wakes it right away
    instead of waiting out the rest of the interval. A transport error or 5xx does not
    mean the lease is lost by itself, so the thread keeps beating; the lease is lost
    once a whole lease length passes with no successful renewal. That is measured from
    the last renewal (the claim, before the first), because the lease started then, on
    this worker's monotonic clock, so clock skew with the control plane cannot matter.
    Any other way out of the loop also sets `lost`: a thread that dies quietly would
    leave the run working with no lease behind it.
    """
    last_renewed = time.monotonic()
    try:
        with new_session(api_key) as session:
            while not stop.wait(HEARTBEAT_INTERVAL_SECONDS):
                try:
                    send_heartbeat(session, base_url, worker_id, run_id, attempt)
                    last_renewed = time.monotonic()
                except (RunLostError, ControlPlaneAuthError) as error:
                    log.warning("%s; heartbeat stopping", error)
                    lost.set()
                    return
                except requests.RequestException as error:
                    log.warning(
                        "run %s: heartbeat failed (%s)", run_id, type(error).__name__
                    )
                    if time.monotonic() - last_renewed >= lease_seconds:
                        log.warning("run %s: no renewal for a full lease", run_id)
                        lost.set()
                        return
    except BaseException:
        lost.set()
        raise


def start_heartbeat(
    base_url: str,
    worker_id: str,
    run_id: str,
    attempt: int,
    lease_seconds: float,
    *,
    api_key: str,
) -> HeartbeatHandle:
    stop = threading.Event()
    lost = threading.Event()
    # A copy of the caller's context, so heartbeats carry the run's span and log fields.
    context = contextvars.copy_context()
    thread = threading.Thread(
        target=context.run,
        args=(
            _heartbeat_until_stopped,
            base_url,
            worker_id,
            run_id,
            attempt,
            lease_seconds,
            stop,
            lost,
        ),
        kwargs={"api_key": api_key},
        name=f"heartbeat-{run_id}",
        daemon=True,
    )
    thread.start()
    return HeartbeatHandle(thread, stop, lost)


def stop_heartbeat(heartbeat: HeartbeatHandle) -> None:
    heartbeat.stop.set()
    heartbeat.thread.join()


def lease_length_seconds(run: dict[str, Any]) -> float:
    claimed_at = datetime.fromisoformat(run["claimedAt"])
    lease_expires_at = datetime.fromisoformat(run["leaseExpiresAt"])
    return (lease_expires_at - claimed_at).total_seconds()


def _check_lease(context: RunContext) -> None:
    if context.heartbeat.lost.is_set():
        raise RunLostError(f"run {context.run_id}: lease lost while heartbeating")


def _stage_usage(reply: ModelReply) -> StageUsage:
    usage = reply.usage
    return StageUsage(
        reply.model,
        usage.input_tokens,
        usage.output_tokens,
        usage.cache_read_input_tokens,
        usage.cache_creation_input_tokens,
    )


@contextmanager
def _span(
    tracer: Tracer, name: str, attributes: dict[str, str | int]
) -> Iterator[Span]:
    """A span whose error status has only the class name: messages can echo the task."""
    with tracer.start_as_current_span(
        name,
        record_exception=False,
        set_status_on_exception=False,
        attributes=attributes,
    ) as span:
        try:
            yield span
        except BaseException as error:
            span.set_status(Status(StatusCode.ERROR, type(error).__name__))
            raise


def _set_stage_attributes(span: Span, reply: ModelReply) -> None:
    usage = reply.usage
    attributes: dict[str, str | int | None] = {
        "agent_runner.model": reply.model,
        "agent_runner.input_tokens": usage.input_tokens,
        "agent_runner.output_tokens": usage.output_tokens,
        "agent_runner.cache_read_input_tokens": usage.cache_read_input_tokens,
        "agent_runner.cache_creation_input_tokens": usage.cache_creation_input_tokens,
        "agent_runner.stop_reason": reply.stop_reason,
    }
    for key, value in attributes.items():
        if value is not None:
            span.set_attribute(key, value)


def _run_stage(context: RunContext, stage: str, call: Callable[[], ModelReply]) -> str:
    """Post a stage's start and completion around one model call; return its text.

    A reply is reported whatever its stop reason, because the tokens were spent, but its
    text is posted only when the stage can proceed. The lease is checked after the call:
    a call can outlast the heartbeat, and a lost run must not report its usage.
    """
    with _span(context.tracer, f"stage {stage}", {}) as span:
        _check_lease(context)
        post_event(
            context.session,
            context.base_url,
            context.worker_id,
            context.run_id,
            context.attempt,
            stage,
            f"Started {stage}",
        )
        reply = call()
        _set_stage_attributes(span, reply)
        _check_lease(context)
        usage = reply.usage
        log.info(
            "run %s: %s model=%s in=%d out=%d cache_read=%d cache_write=%d stop=%s",
            context.run_id,
            stage,
            reply.model,
            usage.input_tokens,
            usage.output_tokens,
            usage.cache_read_input_tokens,
            usage.cache_creation_input_tokens,
            reply.stop_reason,
        )
        failure = agent.failure_message(reply)
        post_event(
            context.session,
            context.base_url,
            context.worker_id,
            context.run_id,
            context.attempt,
            stage,
            f"Completed {stage}" if failure is None else f"Failed {stage}: {failure}",
            kind=KIND_STAGE_COMPLETED,
            output=reply.text if failure is None else None,
            usage=_stage_usage(reply),
        )
        if failure is not None:
            raise agent.StageFailedError(stage, failure, reply.text)
        return reply.text


def _finish(
    context: RunContext,
    status: str,
    result: str | None = None,
    message: str | None = None,
    *,
    evaluation: Evaluation | None = None,
) -> None:
    """Complete the run, retrying because its model calls are already paid for.

    A retry is safe: if the first request was stored and only its answer was lost, the
    control plane refuses the second with 409. Events have no such check, so they are
    not retried.
    """
    complete = partial(
        complete_run,
        context.session,
        context.base_url,
        context.worker_id,
        context.run_id,
        context.attempt,
        status,
        result,
        message,
        evaluation=evaluation,
    )
    _check_lease(context)
    for delay in COMPLETION_RETRY_DELAYS_SECONDS:
        try:
            complete()
            break
        except requests.RequestException as error:
            if not is_transient(error):
                raise
            log.warning(
                "run %s: completion failed (%s); retrying in %ds",
                context.run_id,
                describe_error(error),
                delay,
            )
        context.heartbeat.lost.wait(delay)
        _check_lease(context)
    else:
        complete()
    log.info("run %s: %s", context.run_id, status)


def _verify_and_finish(context: RunContext, task: str, result: str) -> None:
    """Complete a run that has a result, whatever verify says: the gate decides.

    A verify that cannot be read is held for a person, not failed, so `failed` keeps
    meaning that no result was produced.
    """
    reason = guards.first_failure(task, result)
    if reason is not None:
        _finish(
            context,
            agent.STATUS_SUCCEEDED,
            result,
            evaluation=Evaluation(False, 0.0, (reason,)),
        )
        return
    try:
        verdict = _run_stage(
            context,
            agent.STAGE_VERIFY,
            lambda: agent.verify(context.model, task, result),
        )
    except agent.StageFailedError as error:
        _finish_unreadable(context, result, error.message)
        return
    except ModelCallError as error:
        _finish_unreadable(context, result, error.error_class)
        if error.overloaded:
            raise
        return
    evaluation = agent.parse_evaluation(verdict)
    log.info(
        "run %s: evaluation passed=%s score=%s",
        context.run_id,
        evaluation.passed,
        evaluation.score,
    )
    _finish(context, agent.STATUS_SUCCEEDED, result, evaluation=evaluation)


def _finish_unreadable(context: RunContext, result: str, cause: str) -> None:
    _finish(
        context,
        agent.STATUS_SUCCEEDED,
        result,
        f"verify failed: {cause}",
        evaluation=agent.UNREADABLE_EVALUATION,
    )


def process_run(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    run: dict[str, Any],
    model: ChatModel,
    *,
    api_key: str,
    tracer: Tracer,
) -> None:
    run_id = run["id"]
    attempt = run["attempt"]
    run_token = log_format.RUN_CONTEXT.set((run_id, attempt))
    try:
        with _span(
            tracer,
            "run",
            {"agent_runner.run_id": run_id, "agent_runner.attempt": attempt},
        ):
            _process_traced_run(
                session, base_url, worker_id, run, model, api_key, tracer
            )
    finally:
        log_format.RUN_CONTEXT.reset(run_token)


def _process_traced_run(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    run: dict[str, Any],
    model: ChatModel,
    api_key: str,
    tracer: Tracer,
) -> None:
    run_id = run["id"]
    attempt = run["attempt"]
    task = run["task"]
    heartbeat = start_heartbeat(
        base_url,
        worker_id,
        run_id,
        attempt,
        lease_length_seconds(run),
        api_key=api_key,
    )
    context = RunContext(
        session, base_url, worker_id, run_id, attempt, heartbeat, model, tracer
    )
    result: str | None = None
    try:
        plan_text = _run_stage(
            context, agent.STAGE_PLAN, lambda: agent.plan(model, task)
        )
        result = _run_stage(
            context,
            agent.STAGE_IMPLEMENT,
            lambda: agent.implement(model, task, plan_text),
        )
    except agent.StageFailedError as error:
        # A failed implement still has whatever text the model produced.
        if error.stage == agent.STAGE_IMPLEMENT and error.text:
            result = error.text
        _finish(context, agent.STATUS_FAILED, result, error.message)
    except ModelCallError as error:
        _finish(context, agent.STATUS_FAILED, result, error.error_class)
        if error.overloaded:
            raise
    else:
        # In `else` so a verify error is not caught by the handlers above, which would
        # complete the run a second time as failed.
        _verify_and_finish(context, task, result)
    finally:
        stop_heartbeat(heartbeat)


def poll_once(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    model: ChatModel,
    *,
    api_key: str,
    tracer: Tracer,
) -> None:
    try:
        claim = claim_run(session, base_url, worker_id)
    except (requests.ConnectionError, requests.Timeout):
        # Treated as an empty poll, so the worker survives a control plane restart.
        log.warning("control plane unreachable at %s", base_url)
        time.sleep(POLL_INTERVAL_SECONDS)
        return
    except requests.RequestException as error:
        if not is_transient(error):
            raise
        log.warning("claim failed (%s); backing off", describe_error(error))
        time.sleep(CLAIM_ERROR_BACKOFF_SECONDS)
        return

    run = claim.run
    if run is None:
        log.info("no work")
        if claim.retry_after > 0:
            time.sleep(claim.retry_after)
        return

    log.info("claimed run %s", run["id"])
    try:
        process_run(
            session, base_url, worker_id, run, model, api_key=api_key, tracer=tracer
        )
    except RunLostError as error:
        log.warning("%s; abandoning it", error)
    except ModelCallError as error:
        # Only an error marked `overloaded` gets here, after its run was completed.
        log.warning("model unusable for now (%s); backing off", error.error_class)
        time.sleep(MODEL_ERROR_BACKOFF_SECONDS)
    except requests.RequestException as error:
        log.warning(
            "run %s: control plane error (%s); leaving it to its lease",
            run["id"],
            describe_error(error),
        )
        time.sleep(RUN_ERROR_BACKOFF_SECONDS)


def run_loop(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    model: ChatModel,
    *,
    api_key: str,
    tracer: Tracer,
) -> None:
    while True:
        poll_once(session, base_url, worker_id, model, api_key=api_key, tracer=tracer)


def _api_key_or_none(value: str | None) -> str | None:
    """Keeps only a valid header value; the key format is the control plane's rule."""
    if value and all(FIRST_KEY_CHAR <= char <= LAST_KEY_CHAR for char in value):
        return value
    return None


def _configure_logging(value: str | None, worker_id: str) -> bool:
    """Configure logging; False for an unknown `value`, where text is used."""
    if value == log_format.LOG_FORMAT_JSON:
        handler = logging.StreamHandler()
        handler.setFormatter(log_format.JsonFormatter(worker_id))
        logging.basicConfig(level=logging.INFO, handlers=[handler])
        return True
    logging.basicConfig(level=logging.INFO, format=log_format.TEXT_FORMAT)
    return value in (None, "", log_format.LOG_FORMAT_TEXT)


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Claim runs from the control plane and execute their stages."
    )
    parser.add_argument(
        "worker_id", help="this worker's id: letters, digits, and hyphens"
    )
    args = parser.parse_args()

    log_config_ok = _configure_logging(
        os.environ.get(log_format.LOG_FORMAT_ENV), args.worker_id
    )
    if not log_config_ok:
        # The value is not echoed: it is operator input headed for a log line.
        log.error("AGENT_LOG_FORMAT must be text or json")
        return EXIT_LOG_CONFIG
    base_url = os.environ.get("CONTROL_PLANE_URL", DEFAULT_BASE_URL)

    api_key = _api_key_or_none(os.environ.get(API_KEY_ENV))
    if api_key is None:
        # Literal on purpose: CodeQL flags clear-text logging when the constant is
        # interpolated.
        log.error("AGENT_RUNNER_API_KEY is missing or not a valid header value")
        return EXIT_AUTH_CONFIG
    session = new_session(api_key)

    try:
        model = llm.build_model(
            os.environ.get(llm.BACKEND_ENV),
            os.environ.get(llm.MODEL_ENV),
            os.environ.get(llm.FAKE_EVAL_ENV),
        )
    except llm.ModelConfigError as error:
        log.error("%s", error)
        return EXIT_MODEL_CONFIG

    provider = tracing.build_tracer_provider(
        args.worker_id, os.environ.get(tracing.OTLP_ENDPOINT_ENV)
    )
    tracer = provider.get_tracer(tracing.SERVICE_NAME)

    log.info(
        "worker %s starting against %s with %s", args.worker_id, base_url, model.name
    )
    try:
        model.check_available()
        run_loop(
            session, base_url, args.worker_id, model, api_key=api_key, tracer=tracer
        )
    except KeyboardInterrupt:
        log.info("worker %s shutting down", args.worker_id)
    except ControlPlaneAuthError as error:
        log.error("worker %s stopping: %s", args.worker_id, error)
        return EXIT_AUTH_CONFIG
    except (ModelUnavailableError, ModelCallError) as error:
        # A ModelCallError gets here only from the startup check.
        log.error(
            "worker %s stopping: %s (%s)",
            args.worker_id,
            type(error).__name__,
            error,
        )
        return EXIT_MODEL_CONFIG
    finally:
        provider.shutdown()

    return 0


if __name__ == "__main__":
    sys.exit(main())
