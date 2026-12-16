"""Start and stop agent-runner from a double-click on Windows.

`Start agent-runner.cmd` runs `desktop.py start`: it brings up Postgres, the control
plane and the dashboard from the persistent deploy/compose.yaml stack, waits until
they answer, runs one worker on the host (so AGENT_LLM=claude-code can use the
owner's own Claude Code login) and opens the browser. `Stop agent-runner.cmd` runs
`desktop.py stop`: it ends that worker and stops only the services Start started.

Standard library only. The oldest Python that may run this file parses it, so it
uses no syntax newer than Python 3.9: the version check in `main` has to be reachable.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import signal
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request
import webbrowser
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass
from pathlib import Path
from typing import IO

EXIT_OK = 0
EXIT_FAILED = 1

MIN_PYTHON = (3, 12)

DESKTOP_SERVICES = ("postgres", "control-plane", "dashboard")
DESKTOP_WORKER_ID = "desktop-worker"
# EXPOSE 8080 in control-plane/Dockerfile and dashboard/Dockerfile.
CONTAINER_API_PORT = 8080
LOOPBACK = "127.0.0.1"

COMPOSE_WAIT_TIMEOUT_SECONDS = 300
READY_TIMEOUT_SECONDS = 30
READY_POLL_SECONDS = 1
PROBE_TIMEOUT_SECONDS = 2
PORT_PROBE_TIMEOUT_SECONDS = 1
STOP_POLL_SECONDS = 1
STOP_TIMEOUT_SECONDS = 30
WORKER_STOP_TIMEOUT_SECONDS = 10

WORKER_EXIT_MODEL_CONFIG = 3  # EXIT_MODEL_CONFIG in worker/worker.py
WORKER_EXIT_AUTH_CONFIG = 4  # EXIT_AUTH_CONFIG in worker/worker.py

# The backend names worker/llm.py accepts.
BACKEND_FAKE = "fake"
BACKEND_CLAUDE_CODE = "claude-code"
BACKEND_ANTHROPIC = "anthropic"

# The prefix of the public keys in TestApiKeys: they open only a throwaway control
# plane.
TEST_KEY_PREFIX = "ar_test-"
# ApiKeys.KEY_FORMAT in the control plane.
KEY_FORMAT = re.compile(r"ar_[A-Za-z0-9_-]{43}")
BACKEND_FORMAT = re.compile(r"[a-z-]{1,32}")
MODEL_FORMAT = re.compile(r"[\x21-\x7e]{1,64}")
MISSING_VARIABLE = re.compile(r"required variable ([A-Z0-9_]+) is missing a value")
PLACEHOLDER = "change-me"

# Inherited values that would change which stack Compose acts on.
COMPOSE_ENV_DROPPED = (
    "COMPOSE_FILE",
    "COMPOSE_PROJECT_NAME",
    "COMPOSE_PROFILES",
    "COMPOSE_PATH_SEPARATOR",
    "COMPOSE_ENV_FILES",
)
# Compose interpolation prefers the process environment over --env-file, so an inherited
# value would override the one the owner wrote in deploy/.env.
COMPOSE_INTERPOLATION_DROPPED = (
    "DESKTOP_WORKER_KEY",
    "DESKTOP_WORKER_KEY_SHA256",
    "DESKTOP_AGENT_LLM",
    "DESKTOP_AGENT_MODEL",
    "DASHBOARD_KEY",
)

DASHBOARD_PORT_VARIABLE = "DASHBOARD_PORT"
CONTROL_PLANE_PORT_VARIABLE = "CONTROL_PLANE_PORT"

MSG_PYTHON_TOO_OLD = (
    "agent-runner needs Python 3.12 or later; this is Python {major}.{minor}."
)
MSG_DOCKER_MISSING = (
    "Docker was not found. Install Docker Desktop, start it, "
    "then start agent-runner again."
)
MSG_DOCKER_DOWN = (
    "Docker is not running. Start Docker Desktop, wait until it says it is running, "
    "then start agent-runner again."
)
MSG_ENV_MISSING = (
    "deploy/.env was not found, or still has a change-me value. Set it up once as "
    "README.md, "
    'section "Desktop start", says, then start agent-runner again.'
)
MSG_ENV_VALUE = (
    "deploy/.env has no valid {name}. "
    'README.md, section "Desktop start", says what it needs.'
)
MSG_KEY_MISMATCH = (
    "DESKTOP_WORKER_KEY_SHA256 in deploy/.env is not the sha256 of DESKTOP_WORKER_KEY. "
    "Copy both lines from one run of the key generator."
)
MSG_TEST_KEY = (
    "{name} in deploy/.env is a public test key, which only DESKTOP_AGENT_LLM=fake "
    "may use. "
    'Generate a key as README.md, section "Generating a key", says.'
)
MSG_VENV_CREATE = "Creating the worker's Python environment in worker/.venv."
MSG_VENV_FAILED = (
    "Creating worker/.venv failed (exit {code}); its output is above. "
    "Delete the worker/.venv folder, then start agent-runner again."
)
MSG_PIP_INSTALL = (
    "Installing the worker's Python packages from worker/requirements.txt. "
    "This needs an internet connection and takes a minute or two."
)
MSG_PIP_FAILED = (
    "Installing the worker's Python packages failed (exit {code}); pip's output is "
    "above. Check the internet connection, then start agent-runner again. "
    "If it fails again, delete the worker/.venv folder first."
)
MSG_MISSING_VARIABLE = "deploy/.env has no value for {name}."
MSG_CONFIG = (
    "Docker Compose rejected the configuration. To see why, run this in a terminal "
    "from the "
    "agent-runner folder: docker compose -f deploy/compose.yaml -f "
    "deploy/compose.desktop.yaml "
    "config -q"
)
MSG_CONFIG_UNREADABLE = (
    "Docker Compose printed a configuration the launcher cannot read."
)
MSG_NOT_LOCAL = (
    "{service} must be published on 127.0.0.1 only, "
    "but the compose files publish it elsewhere."
)
MSG_COMPOSE_FAILED = "docker compose {command} failed (exit {code})."
MSG_PORT_IN_USE = (
    "Port {port} on 127.0.0.1 is in use by another program. Close that program, or set "
    "{variable} in deploy/.env to a free port, then start agent-runner again."
)
MSG_STARTING = (
    "Starting Postgres, the control plane and the dashboard. "
    "The first start builds the images and takes several minutes."
)
MSG_UP_FAILED = (
    "Docker Compose could not start agent-runner (exit {code}); its output is above. "
    "To see why a service failed, run: docker compose -f deploy/compose.yaml "
    "-f deploy/compose.desktop.yaml logs <service>"
)
MSG_UNREACHABLE = (
    "The control plane is running but does not answer on {url}. Set "
    "CONTROL_PLANE_PORT in "
    "deploy/.env to a free port, then start agent-runner again."
)
MSG_SUBSCRIPTION = (
    "DESKTOP_AGENT_LLM=claude-code runs every task on your Claude subscription login. "
    "Turn off extra usage (usage credits) on your claude.ai account first: the worker "
    "cannot "
    "tell whether a request bills to them."
)
MSG_PAID_API = (
    "DESKTOP_AGENT_LLM=anthropic makes paid API calls with your own credential."
)
MSG_RUNNING = "agent-runner is running: {url}"
MSG_KEEP_OPEN = (
    "Keep this window open: it runs the worker desktop-worker with "
    "DESKTOP_AGENT_LLM={llm}. "
    "Closing it stops the worker; Stop agent-runner.cmd stops everything."
)
MSG_ALREADY_RUNNING = "agent-runner is already running: {url}"
MSG_WORKER_EXIT_MODEL = (
    "The worker stopped because it cannot use its model (exit 3); the line above "
    "names the "
    "cause. For claude-code, sign in with claude auth login using your claude.ai "
    "account and "
    'check your usage limit; README.md, section "Using your Claude subscription", has '
    "more."
)
MSG_WORKER_EXIT_KEY = (
    "The worker stopped because the control plane refused its key (exit 4). Check "
    "DESKTOP_WORKER_KEY and DESKTOP_WORKER_KEY_SHA256 in deploy/.env, run Stop "
    "agent-runner, "
    "then start again."
)
MSG_WORKER_EXIT_OTHER = (
    "The worker stopped unexpectedly (exit {code}); its log is above."
)
MSG_WORKER_STOPPED = (
    "The worker stopped. The control plane and the dashboard keep running; "
    "Stop agent-runner.cmd stops them."
)
MSG_STOP_REQUESTED = "Stop requested: the worker is stopping."
MSG_STOP_TIMEOUT = (
    "The Start agent-runner window did not stop within {seconds} s. "
    "Close that window, then run Stop agent-runner again."
)
MSG_NOTHING_TO_STOP = "Nothing that Start agent-runner started is running."
MSG_STATE_UNREADABLE = (
    "deploy/desktop/.state/started-services.json is unreadable. Delete it, then stop "
    "the "
    "services with: docker compose -f deploy/compose.yaml -f "
    "deploy/compose.desktop.yaml stop"
)
MSG_STOP_FAILED = (
    "Docker Compose could not stop agent-runner (exit {code}); its output is above."
)
MSG_STOPPED = "agent-runner stopped. Runs are kept in the database."

Run = Callable[
    [Sequence[str], bool, Mapping[str, str]], subprocess.CompletedProcess[str]
]  # argv, capture, env
Probe = Callable[[str], bool]  # url -> answered HTTP 200
PortInUse = Callable[[str, int], bool]  # host, port -> something accepts a connection
Spawn = Callable[[Sequence[str], Mapping[str, str], Path], "subprocess.Popen[bytes]"]
KillTree = Callable[["subprocess.Popen[bytes]"], None]
OpenBrowser = Callable[[str], object]
Sleep = Callable[[float], None]
Clock = Callable[[], float]


class LauncherError(Exception):
    """Its message is shown to the owner exactly as it is."""


@dataclass(frozen=True)
class Paths:
    repo: Path

    @property
    def compose_file(self) -> Path:
        return self.repo / "deploy" / "compose.yaml"

    @property
    def desktop_compose_file(self) -> Path:
        return self.repo / "deploy" / "compose.desktop.yaml"

    @property
    def env_file(self) -> Path:
        return self.repo / "deploy" / ".env"

    @property
    def state_dir(self) -> Path:
        return self.repo / "deploy" / "desktop" / ".state"

    @property
    def lock_file(self) -> Path:
        return self.state_dir / "launcher.lock"

    @property
    def stop_file(self) -> Path:
        return self.state_dir / "stop-requested"

    @property
    def services_file(self) -> Path:
        return self.state_dir / "started-services.json"

    @property
    def worker_dir(self) -> Path:
        return self.repo / "worker"

    @property
    def venv_dir(self) -> Path:
        return self.worker_dir / ".venv"

    @property
    def venv_python(self) -> Path:
        if os.name == "nt":
            return self.venv_dir / "Scripts" / "python.exe"
        return self.venv_dir / "bin" / "python"

    @property
    def requirements_file(self) -> Path:
        return self.worker_dir / "requirements.txt"

    @property
    def requirements_record(self) -> Path:
        # Inside the venv, so deleting or recreating the venv discards the record.
        return self.venv_dir / "agent-runner-requirements.sha256"


@dataclass(frozen=True)
class DesktopEnv:
    worker_key: str
    agent_llm: str
    agent_model: str | None


def emit(message: str) -> None:
    print(message, flush=True)


def _unquote(value: str) -> str:
    value = value.strip()
    if len(value) >= 2 and value[0] == value[-1] and value[0] in "'\"":
        return value[1:-1]
    return value


def _env_assignments(text: str) -> list[tuple[str, str]]:
    assignments: list[tuple[str, str]] = []
    # A CRLF file leaves "\r" on each line; stripping the value removes it.
    for line in text.split("\n"):
        if not line.strip() or line.lstrip().startswith("#") or "=" not in line:
            continue
        name, _, value = line.partition("=")
        assignments.append((name.strip(), _unquote(value)))
    return assignments


def read_desktop_env(text: str) -> DesktopEnv:
    """Read only the names the launcher needs; a value is never echoed in an error."""
    assignments = _env_assignments(text)
    if any(value == PLACEHOLDER for _, value in assignments):
        raise LauncherError(MSG_ENV_MISSING)
    values = dict(assignments)

    key = values.get("DESKTOP_WORKER_KEY", "")
    if not KEY_FORMAT.fullmatch(key):
        raise LauncherError(MSG_ENV_VALUE.format(name="DESKTOP_WORKER_KEY"))

    key_hash = values.get("DESKTOP_WORKER_KEY_SHA256", "")
    if not key_hash:
        raise LauncherError(MSG_ENV_VALUE.format(name="DESKTOP_WORKER_KEY_SHA256"))
    # The digest is lowercase hex, so this also refuses uppercase or malformed hex.
    if key_hash != hashlib.sha256(key.encode("ascii")).hexdigest():
        raise LauncherError(MSG_KEY_MISMATCH)

    agent_llm = values.get("DESKTOP_AGENT_LLM", "")
    if not BACKEND_FORMAT.fullmatch(agent_llm):
        raise LauncherError(MSG_ENV_VALUE.format(name="DESKTOP_AGENT_LLM"))

    agent_model = values.get("DESKTOP_AGENT_MODEL") or None
    if agent_model is not None and not MODEL_FORMAT.fullmatch(agent_model):
        raise LauncherError(MSG_ENV_VALUE.format(name="DESKTOP_AGENT_MODEL"))

    if agent_llm != BACKEND_FAKE:
        for name, value in (
            ("DESKTOP_WORKER_KEY", key),
            ("DASHBOARD_KEY", values.get("DASHBOARD_KEY", "")),
        ):
            if value.startswith(TEST_KEY_PREFIX):
                raise LauncherError(MSG_TEST_KEY.format(name=name))

    return DesktopEnv(worker_key=key, agent_llm=agent_llm, agent_model=agent_model)


class InstanceLock:
    """An exclusive lock on one file: held by Start, or by Stop while it stops."""

    def __init__(self, path: Path) -> None:
        self._path = path
        self._file: IO[bytes] | None = None

    def try_acquire(self) -> bool:
        self._path.parent.mkdir(parents=True, exist_ok=True)
        handle = open(self._path, "a+b")
        handle.seek(0)
        try:
            if os.name == "nt":
                import msvcrt

                msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                # flock, not lockf: it conflicts between two descriptors of one process.
                import fcntl

                fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            handle.close()
            return False
        self._file = handle
        return True

    def release(self) -> None:
        handle = self._file
        if handle is None:
            return
        self._file = None
        if os.name == "nt":
            import msvcrt

            handle.seek(0)
            msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)
        else:
            import fcntl

            fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
        handle.close()


class Compose:
    """The docker commands: every call names both compose files and deploy/.env."""

    def __init__(self, paths: Paths, run: Run, environ: Mapping[str, str]) -> None:
        self._paths = paths
        self._run = run
        dropped = COMPOSE_ENV_DROPPED + COMPOSE_INTERPOLATION_DROPPED
        self._env = {k: v for k, v in environ.items() if k not in dropped}

    def _compose(self, *args: str) -> list[str]:
        return [
            "docker",
            "compose",
            "-f",
            str(self._paths.compose_file),
            "-f",
            str(self._paths.desktop_compose_file),
            "--env-file",
            str(self._paths.env_file),
            *args,
        ]

    def check_docker(self) -> None:
        argv = ["docker", "info", "--format", "{{.ServerVersion}}"]
        try:
            result = self._run(argv, True, self._env)
        except FileNotFoundError:
            raise LauncherError(MSG_DOCKER_MISSING) from None
        if result.returncode != 0:
            raise LauncherError(MSG_DOCKER_DOWN)

    def published(self, service: str) -> int:
        result = self._run(self._compose("config", "--format", "json"), True, self._env)
        if result.returncode != 0:
            # Only the variable name is shown: the rest of the text may hold a value.
            missing = MISSING_VARIABLE.search(result.stderr or "")
            if missing:
                raise LauncherError(MSG_MISSING_VARIABLE.format(name=missing.group(1)))
            raise LauncherError(MSG_CONFIG)
        entry = _api_port_entry(result.stdout, service)
        port = _port_number(entry)
        if entry.get("host_ip") != LOOPBACK:
            raise LauncherError(MSG_NOT_LOCAL.format(service=service))
        return port

    def bound(self, service: str) -> str | None:
        argv = self._compose("port", service, str(CONTAINER_API_PORT))
        result = self._run(argv, True, self._env)
        if result.returncode != 0:
            return None
        line = (result.stdout or "").strip()
        if not line or line.endswith(":0"):
            return None
        return line

    def running_services(self) -> frozenset[str]:
        argv = self._compose("ps", "--status", "running", "--services")
        result = self._run(argv, True, self._env)
        if result.returncode != 0:
            raise LauncherError(
                MSG_COMPOSE_FAILED.format(command="ps", code=result.returncode)
            )
        names = {line.strip() for line in (result.stdout or "").splitlines()}
        return frozenset(names & set(DESKTOP_SERVICES))

    def up(self) -> None:
        argv = self._compose(
            "up",
            "-d",
            "--build",
            "--wait",
            "--wait-timeout",
            str(COMPOSE_WAIT_TIMEOUT_SECONDS),
            *DESKTOP_SERVICES,
        )
        result = self._run(argv, False, self._env)
        if result.returncode != 0:
            raise LauncherError(MSG_UP_FAILED.format(code=result.returncode))

    def stop(self, services: Sequence[str]) -> None:
        result = self._run(self._compose("stop", *sorted(services)), False, self._env)
        if result.returncode != 0:
            raise LauncherError(MSG_STOP_FAILED.format(code=result.returncode))


def _api_port_entry(config_json: str, service: str) -> Mapping[str, object]:
    try:
        ports = json.loads(config_json)["services"][service]["ports"]
        for entry in ports:
            if entry["target"] == CONTAINER_API_PORT:
                return entry
    except (json.JSONDecodeError, KeyError, TypeError):
        pass
    raise LauncherError(MSG_CONFIG_UNREADABLE)


def _port_number(entry: Mapping[str, object]) -> int:
    text = str(entry.get("published"))
    if not (text.isascii() and text.isdecimal()) or not 1 <= int(text) <= 65535:
        raise LauncherError(MSG_CONFIG_UNREADABLE)
    return int(text)


def _read_started_services(path: Path) -> list[str]:
    if not path.exists():
        return []
    try:
        services = json.loads(path.read_text(encoding="utf-8"))
    except (json.JSONDecodeError, UnicodeDecodeError):
        raise LauncherError(MSG_STATE_UNREADABLE) from None
    if not isinstance(services, list) or not all(
        isinstance(name, str) and name in DESKTOP_SERVICES for name in services
    ):
        raise LauncherError(MSG_STATE_UNREADABLE)
    return services


def _write_started_services(path: Path, services: Sequence[str]) -> None:
    temporary = path.with_name(path.name + ".tmp")
    temporary.write_text(json.dumps(sorted(services)), encoding="utf-8")
    os.replace(temporary, path)


def _check_ports_free(
    compose: Compose, ports: Mapping[str, int], port_in_use: PortInUse
) -> None:
    for service, variable in (
        ("dashboard", DASHBOARD_PORT_VARIABLE),
        ("control-plane", CONTROL_PLANE_PORT_VARIABLE),
    ):
        port = ports[service]
        # A service already publishing this port is ours: nothing else can hold it.
        if compose.bound(service) == f"{LOOPBACK}:{port}":
            continue
        if port_in_use(LOOPBACK, port):
            raise LauncherError(MSG_PORT_IN_USE.format(port=port, variable=variable))


def _wait_until_ready(url: str, probe: Probe, sleep: Sleep, clock: Clock) -> None:
    deadline = clock() + READY_TIMEOUT_SECONDS
    while not probe(url):
        if clock() >= deadline:
            raise LauncherError(MSG_UNREACHABLE.format(url=url))
        sleep(READY_POLL_SECONDS)


def _worker_env(desktop_env: DesktopEnv, control_plane_port: int) -> dict[str, str]:
    env = {k: v for k, v in os.environ.items() if k != "AGENT_MODEL"}
    env["CONTROL_PLANE_URL"] = f"http://{LOOPBACK}:{control_plane_port}"
    env["AGENT_RUNNER_API_KEY"] = desktop_env.worker_key
    env["AGENT_LLM"] = desktop_env.agent_llm
    env["AGENT_LOG_FORMAT"] = "text"
    if desktop_env.agent_model is not None:
        env["AGENT_MODEL"] = desktop_env.agent_model
    return env


def _explain_worker_exit(code: int) -> int:
    if code == 0:
        emit(MSG_WORKER_STOPPED)
        return EXIT_OK
    if code == WORKER_EXIT_MODEL_CONFIG:
        emit(MSG_WORKER_EXIT_MODEL)
    elif code == WORKER_EXIT_AUTH_CONFIG:
        emit(MSG_WORKER_EXIT_KEY)
    else:
        emit(MSG_WORKER_EXIT_OTHER.format(code=code))
    return EXIT_FAILED


def _open(open_browser: OpenBrowser | None, url: str) -> None:
    if open_browser is not None:
        open_browser(url)


def ensure_worker_venv(paths: Paths, run: Run, environ: Mapping[str, str]) -> None:
    created = not paths.venv_python.is_file()
    if created:
        emit(MSG_VENV_CREATE)
        # The launcher's own interpreter, which main checked is new enough.
        result = run(
            [sys.executable, "-m", "venv", "--clear", str(paths.venv_dir)],
            False,
            environ,
        )
        if result.returncode != 0:
            raise LauncherError(MSG_VENV_FAILED.format(code=result.returncode))
    wanted = hashlib.sha256(paths.requirements_file.read_bytes()).hexdigest()
    if not created and _recorded_requirements(paths.requirements_record) == wanted:
        return
    emit(MSG_PIP_INSTALL)
    result = run(
        [
            str(paths.venv_python),
            "-m",
            "pip",
            "install",
            "--disable-pip-version-check",
            "-r",
            str(paths.requirements_file),
        ],
        False,
        environ,
    )
    if result.returncode != 0:
        raise LauncherError(MSG_PIP_FAILED.format(code=result.returncode))
    paths.requirements_record.write_text(wanted + "\n", encoding="ascii")


def _recorded_requirements(record: Path) -> str | None:
    if not record.is_file():
        return None
    return record.read_text(encoding="ascii", errors="replace").strip()


def start(
    paths: Paths,
    compose: Compose,
    run: Run,
    spawn: Spawn,
    kill: KillTree,
    probe: Probe,
    port_in_use: PortInUse,
    open_browser: OpenBrowser | None,
    sleep: Sleep,
    clock: Clock,
) -> int:
    lock = InstanceLock(paths.lock_file)
    if not lock.try_acquire():
        compose.check_docker()
        url = f"http://{LOOPBACK}:{compose.published('dashboard')}"
        _open(open_browser, url)
        emit(MSG_ALREADY_RUNNING.format(url=url))
        return EXIT_OK
    worker: subprocess.Popen[bytes] | None = None
    try:
        paths.stop_file.unlink(missing_ok=True)
        compose.check_docker()
        if not paths.env_file.is_file():
            raise LauncherError(MSG_ENV_MISSING)
        desktop_env = read_desktop_env(paths.env_file.read_text(encoding="utf-8-sig"))
        ports = {
            service: compose.published(service)
            for service in ("dashboard", "control-plane")
        }
        _check_ports_free(compose, ports, port_in_use)
        ensure_worker_venv(paths, run, os.environ)
        if paths.stop_file.exists():
            emit(MSG_STOP_REQUESTED)
            return EXIT_OK
        # Read after setup, which takes minutes: a service that came up meanwhile
        # was not started by this Start, so Stop must not stop it.
        running = compose.running_services()
        dashboard_url = f"http://{LOOPBACK}:{ports['dashboard']}"
        control_plane_port = ports["control-plane"]
        recorded = _read_started_services(paths.services_file)
        _write_started_services(
            paths.services_file,
            set(recorded) | (set(DESKTOP_SERVICES) - running),
        )
        emit(MSG_STARTING)
        compose.up()
        _wait_until_ready(
            f"http://{LOOPBACK}:{control_plane_port}/v3/api-docs", probe, sleep, clock
        )
        if desktop_env.agent_llm == BACKEND_CLAUDE_CODE:
            emit(MSG_SUBSCRIPTION)
        elif desktop_env.agent_llm == BACKEND_ANTHROPIC:
            emit(MSG_PAID_API)
        if paths.stop_file.exists():
            emit(MSG_STOP_REQUESTED)
            return EXIT_OK
        worker = spawn(
            [str(paths.venv_python), "worker.py", DESKTOP_WORKER_ID],
            _worker_env(desktop_env, control_plane_port),
            paths.worker_dir,
        )
        emit(MSG_RUNNING.format(url=dashboard_url))
        emit(MSG_KEEP_OPEN.format(llm=desktop_env.agent_llm))
        _open(open_browser, dashboard_url)
        while True:
            try:
                return _explain_worker_exit(worker.wait(timeout=STOP_POLL_SECONDS))
            except subprocess.TimeoutExpired:
                if paths.stop_file.exists():
                    emit(MSG_STOP_REQUESTED)
                    return EXIT_OK  # the finally block kills the worker tree
    except KeyboardInterrupt:
        emit(MSG_WORKER_STOPPED)
        return EXIT_OK
    finally:
        if worker is not None and worker.poll() is None:
            kill(worker)
        paths.stop_file.unlink(missing_ok=True)
        lock.release()


def stop(paths: Paths, compose: Compose, sleep: Sleep, clock: Clock) -> int:
    lock = InstanceLock(paths.lock_file)
    if not lock.try_acquire():
        paths.stop_file.touch()
        deadline = clock() + STOP_TIMEOUT_SECONDS
        while not lock.try_acquire():
            if clock() >= deadline:
                emit(MSG_STOP_TIMEOUT.format(seconds=STOP_TIMEOUT_SECONDS))
                return EXIT_FAILED
            sleep(STOP_POLL_SECONDS)
    try:
        compose.check_docker()
        if not paths.env_file.is_file():
            raise LauncherError(MSG_ENV_MISSING)
        services = _read_started_services(paths.services_file)
        if not services:
            emit(MSG_NOTHING_TO_STOP)
            return EXIT_OK
        compose.stop(services)
        paths.services_file.unlink()
        emit(MSG_STOPPED)
        return EXIT_OK
    finally:
        lock.release()


def run_command(
    argv: Sequence[str], capture: bool, env: Mapping[str, str]
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        list(argv),
        capture_output=capture,
        text=True,
        encoding="utf-8",
        errors="replace",
        env=dict(env),
        check=False,
    )


def probe(url: str) -> bool:
    # A system or environment proxy must never handle the loopback probe.
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(url, timeout=PROBE_TIMEOUT_SECONDS) as response:
            return response.status == 200
    except (urllib.error.URLError, TimeoutError, ConnectionError):
        return False


def port_in_use(host: str, port: int) -> bool:
    try:
        socket.create_connection((host, port), PORT_PROBE_TIMEOUT_SECONDS).close()
    except (ConnectionError, TimeoutError):
        return False
    return True


def spawn_worker(
    argv: Sequence[str], env: Mapping[str, str], cwd: Path
) -> subprocess.Popen[bytes]:
    # On Windows the worker shares the console, so closing the window ends it. On
    # POSIX it gets its own process group, which kill_tree signals.
    return subprocess.Popen(
        list(argv), env=dict(env), cwd=cwd, start_new_session=os.name != "nt"
    )


def kill_tree(process: subprocess.Popen[bytes]) -> None:
    if os.name == "nt":
        subprocess.run(
            ["taskkill", "/PID", str(process.pid), "/T", "/F"],
            capture_output=True,
            check=False,
        )
        process.wait()
        return
    try:
        os.killpg(process.pid, signal.SIGTERM)
        try:
            process.wait(timeout=WORKER_STOP_TIMEOUT_SECONDS)
        except subprocess.TimeoutExpired:
            os.killpg(process.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    process.wait()


def main(argv: Sequence[str] | None = None) -> int:
    if sys.version_info < MIN_PYTHON:
        emit(
            MSG_PYTHON_TOO_OLD.format(
                major=sys.version_info[0], minor=sys.version_info[1]
            )
        )
        return EXIT_FAILED
    parser = argparse.ArgumentParser(description="Start or stop agent-runner.")
    commands = parser.add_subparsers(dest="command", required=True)
    start_parser = commands.add_parser("start")
    start_parser.add_argument("--no-browser", action="store_true")
    commands.add_parser("stop")
    args = parser.parse_args(argv)

    paths = Paths(repo=Path(__file__).resolve().parents[2])
    compose = Compose(paths, run_command, os.environ)
    try:
        if args.command == "start":
            return start(
                paths,
                compose,
                run_command,
                spawn_worker,
                kill_tree,
                probe,
                port_in_use,
                None if args.no_browser else webbrowser.open,
                time.sleep,
                time.monotonic,
            )
        return stop(paths, compose, time.sleep, time.monotonic)
    except LauncherError as error:
        emit(str(error))
        return EXIT_FAILED


if __name__ == "__main__":
    sys.exit(main())
