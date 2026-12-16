"""Tests for desktop.py: fake docker, worker process and clock; real files."""

from __future__ import annotations

import ast
import hashlib
import http.server
import json
import os
import socket
import subprocess
import sys
import threading
import time
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass, field
from pathlib import Path

import desktop
import pytest
from desktop import (
    Compose,
    InstanceLock,
    LauncherError,
    Paths,
    read_desktop_env,
)

KEY = "ar_" + "A1b2C3d4" * 5 + "xyz"
OTHER_KEY = "ar_" + "Z9y8X7w6" * 5 + "abc"
DASHBOARD_KEY = "ar_" + "Q1w2E3r4" * 5 + "tyu"
TEST_KEY = "ar_test-desktop-worker-key-not-a-secret0000000"
REQUIREMENTS = b"pkg==1.0\n"
REQUIREMENTS_SHA = hashlib.sha256(REQUIREMENTS).hexdigest()
TEST_DASHBOARD_KEY = "ar_test-client-key-not-a-secret000000000000000"


def sha(key: str) -> str:
    return hashlib.sha256(key.encode("ascii")).hexdigest()


def env_text(**overrides: str | None) -> str:
    values: dict[str, str | None] = {
        "DATABASE": "agent_runner",
        "DATABASE_USER": "agent",
        "DATABASE_PASSWORD": "pw",
        "DASHBOARD_KEY": DASHBOARD_KEY,
        "DESKTOP_WORKER_KEY": KEY,
        "DESKTOP_WORKER_KEY_SHA256": sha(KEY),
        "DESKTOP_AGENT_LLM": "fake",
    }
    values.update(overrides)
    return "".join(f"{k}={v}\n" for k, v in values.items() if v is not None)


def completed(
    stdout: str = "", returncode: int = 0, stderr: str = ""
) -> subprocess.CompletedProcess[str]:
    return subprocess.CompletedProcess([], returncode, stdout, stderr)


def config_json(
    dashboard: object = 8080,
    control_plane: object = 8180,
    host_ip: str | None = "127.0.0.1",
) -> str:
    def entry(published: object) -> dict[str, object]:
        port: dict[str, object] = {
            "mode": "ingress",
            "target": 8080,
            "published": published,
            "protocol": "tcp",
        }
        if host_ip is not None:
            port["host_ip"] = host_ip
        return port

    return json.dumps(
        {
            "services": {
                "dashboard": {"ports": [entry(dashboard)]},
                "control-plane": {"ports": [entry(control_plane)]},
            }
        }
    )


class FakeRun:
    """A scripted `Run`: answers by compose subcommand, and records every call."""

    def __init__(self) -> None:
        self.calls: list[tuple[list[str], bool, dict[str, str]]] = []
        self.responses: dict[str, object] = {
            "info": completed("29.0\n"),
            "config": completed(config_json()),
            "ps": completed(""),
            "port": completed("", returncode=1),
            "up": completed(),
            "stop": completed(),
        }

    def __call__(
        self, argv: Sequence[str], capture: bool, env: Mapping[str, str]
    ) -> subprocess.CompletedProcess[str]:
        argv = list(argv)
        self.calls.append((argv, capture, dict(env)))
        if argv[1] == "info":
            name = "info"
        else:
            name = argv[argv.index("--env-file") + 2]
        response = self.responses[name]
        if callable(response):
            response = response(argv)
        assert isinstance(response, subprocess.CompletedProcess)
        return response

    def commands(self) -> list[str]:
        return [
            "info" if argv[1] == "info" else argv[argv.index("--env-file") + 2]
            for argv, _, _ in self.calls
        ]


class FakeSetupRun:
    """A `Run` for the venv and pip commands: records them, answers by exit code."""

    def __init__(self) -> None:
        self.calls: list[tuple[list[str], bool]] = []
        self.exit_codes: dict[str, int] = {"venv": 0, "pip": 0}
        self.callbacks: dict[str, Callable[[], None]] = {}

    def __call__(
        self, argv: Sequence[str], capture: bool, env: Mapping[str, str]
    ) -> subprocess.CompletedProcess[str]:
        argv = list(argv)
        names = {"venv": "venv", "pip": "pip"}
        name = names.get(argv[2]) if argv[1] == "-m" else None
        if name is None:
            raise AssertionError(f"unexpected setup command: {argv}")
        self.calls.append((argv, capture))
        if name in self.callbacks:
            self.callbacks[name]()
        return completed(returncode=self.exit_codes[name])


class FakeProcess:
    """Stands in for the worker: times out `timeouts` times, then exits."""

    pid = 4242

    def __init__(
        self,
        exit_code: int | None = 0,
        timeouts: int = 0,
        on_wait: Callable[[], None] | None = None,
    ) -> None:
        self.exit_code = exit_code
        self.timeouts = timeouts
        self.on_wait = on_wait
        self.waits = 0
        self.returncode: int | None = None

    def wait(self, timeout: float | None = None) -> int:
        self.waits += 1
        if self.on_wait is not None:
            self.on_wait()
        if self.exit_code is None or self.waits <= self.timeouts:
            raise subprocess.TimeoutExpired("worker", timeout or 0)
        self.returncode = self.exit_code
        return self.exit_code

    def poll(self) -> int | None:
        return self.returncode


@dataclass
class Kills:
    """Records `kill`; like the real kill_tree it leaves the process exited."""

    processes: list[FakeProcess] = field(default_factory=list)

    def __call__(self, process: FakeProcess) -> None:
        self.processes.append(process)
        process.returncode = -15


@dataclass
class Spawns:
    process: FakeProcess
    calls: list[tuple[list[str], dict[str, str], Path]] = field(default_factory=list)

    def __call__(
        self, argv: Sequence[str], env: Mapping[str, str], cwd: Path
    ) -> FakeProcess:
        self.calls.append((list(argv), dict(env), cwd))
        return self.process


class FakeTime:
    def __init__(self) -> None:
        self.now = 0.0
        self.slept: list[float] = []

    def clock(self) -> float:
        return self.now

    def sleep(self, seconds: float) -> None:
        self.slept.append(seconds)
        self.now += seconds


@dataclass
class Desktop:
    paths: Paths
    run: FakeRun
    setup: FakeSetupRun
    compose: Compose
    time: FakeTime
    kills: Kills
    opened: list[str]

    def start(
        self,
        process: FakeProcess | None = None,
        probe: Callable[[str], bool] = lambda url: True,
        port_in_use: Callable[[str, int], bool] = lambda host, port: False,
        no_browser: bool = False,
    ) -> tuple[int, Spawns]:
        spawns = Spawns(process or FakeProcess(exit_code=0))
        try:
            code = desktop.start(
                self.paths,
                self.compose,
                self.setup,
                spawns,
                self.kills,
                probe,
                port_in_use,
                None if no_browser else self.opened.append,
                self.time.sleep,
                self.time.clock,
            )
        except LauncherError as error:  # main prints the message and exits 1
            desktop.emit(str(error))
            code = desktop.EXIT_FAILED
        return code, spawns

    def stop(self) -> int:
        try:
            return desktop.stop(
                self.paths, self.compose, self.time.sleep, self.time.clock
            )
        except LauncherError as error:
            desktop.emit(str(error))
            return desktop.EXIT_FAILED

    def write_env(self, text: str) -> None:
        self.paths.env_file.write_text(text, encoding="utf-8")

    def state(self) -> list[str]:
        return json.loads(self.paths.services_file.read_text(encoding="utf-8"))

    def compose_prefix(self) -> list[str]:
        return [
            "docker",
            "compose",
            "-f",
            str(self.paths.compose_file),
            "-f",
            str(self.paths.desktop_compose_file),
            "--env-file",
            str(self.paths.env_file),
        ]


@pytest.fixture
def desk(tmp_path: Path) -> Desktop:
    paths = Paths(repo=tmp_path)
    (tmp_path / "deploy").mkdir()
    paths.venv_python.parent.mkdir(parents=True)
    paths.venv_python.write_text("", encoding="utf-8")
    paths.requirements_file.parent.mkdir(parents=True, exist_ok=True)
    paths.requirements_file.write_bytes(REQUIREMENTS)
    paths.requirements_record.write_text(REQUIREMENTS_SHA + "\n", encoding="ascii")
    run = FakeRun()
    compose = Compose(paths, run, {"PATH": "p"})
    result = Desktop(paths, run, FakeSetupRun(), compose, FakeTime(), Kills(), [])
    result.write_env(env_text())
    return result


def only_docker_info(desk: Desktop) -> bool:
    return desk.run.commands() == ["info"]


def output(capsys: pytest.CaptureFixture[str]) -> str:
    captured = capsys.readouterr()
    return captured.out + captured.err


def refused(desk: Desktop, capsys: pytest.CaptureFixture[str], message: str) -> None:
    code, spawns = desk.start()
    assert code == 1
    assert output(capsys).strip() == message
    assert spawns.calls == []
    assert "up" not in desk.run.commands()


# --- Docker -------------------------------------------------------------------


def test_start_refuses_when_docker_is_not_installed(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    def missing(argv: Sequence[str]) -> subprocess.CompletedProcess[str]:
        raise FileNotFoundError("docker")

    desk.run.responses["info"] = missing
    refused(desk, capsys, desktop.MSG_DOCKER_MISSING)
    assert desk.run.commands() == ["info"]


def test_start_refuses_when_docker_is_not_running(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.run.responses["info"] = completed(returncode=1)
    refused(desk, capsys, desktop.MSG_DOCKER_DOWN)
    assert desk.run.commands() == ["info"]


# --- Reading deploy/.env ------------------------------------------------------


def test_start_refuses_without_deploy_env(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.paths.env_file.unlink()
    refused(desk, capsys, desktop.MSG_ENV_MISSING)
    assert desk.run.commands() == ["info"]


def test_stop_refuses_without_deploy_env(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.paths.env_file.unlink()
    assert desk.stop() == 1
    assert output(capsys).strip() == desktop.MSG_ENV_MISSING
    assert "stop" not in desk.run.commands()


@pytest.mark.parametrize(
    "bad_key",
    [
        pytest.param(KEY + " x", id="space"),
        pytest.param("ar_" + "a" * 42, id="42-characters"),
        pytest.param("ar_" + "a" * 42 + "+", id="plus"),
    ],
)
def test_start_refuses_a_malformed_desktop_worker_key(
    desk: Desktop, capsys: pytest.CaptureFixture[str], bad_key: str
) -> None:
    desk.write_env(env_text(DESKTOP_WORKER_KEY=f'"{bad_key}"'))
    refused(desk, capsys, desktop.MSG_ENV_VALUE.format(name="DESKTOP_WORKER_KEY"))


def test_malformed_key_value_is_not_echoed(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    bad_key = "ar_" + "a" * 42 + "+"
    desk.write_env(env_text(DESKTOP_WORKER_KEY=bad_key))
    desk.start()
    assert bad_key not in output(capsys)


@pytest.mark.parametrize("name", ["DASHBOARD_KEY", "DATABASE_PASSWORD"])
def test_start_refuses_an_env_with_a_change_me_value(
    desk: Desktop, capsys: pytest.CaptureFixture[str], name: str
) -> None:
    desk.write_env(env_text(**{name: "change-me"}))
    code, _ = desk.start()
    shown = output(capsys)
    assert code == 1
    assert shown.strip() == desktop.MSG_ENV_MISSING
    assert "change-me" not in shown.replace(desktop.MSG_ENV_MISSING, "")
    assert desk.run.commands() == ["info"]


@pytest.mark.parametrize(
    "bad_hash",
    [
        pytest.param(sha(OTHER_KEY), id="another-keys-hash"),
        pytest.param(sha(KEY).upper(), id="uppercase-hex"),
    ],
)
def test_start_refuses_a_key_that_does_not_match_its_sha256(
    desk: Desktop, capsys: pytest.CaptureFixture[str], bad_hash: str
) -> None:
    desk.write_env(env_text(DESKTOP_WORKER_KEY_SHA256=bad_hash))
    refused(desk, capsys, desktop.MSG_KEY_MISMATCH)


def test_start_names_a_missing_key_hash(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.write_env(env_text(DESKTOP_WORKER_KEY_SHA256=None))
    refused(
        desk,
        capsys,
        desktop.MSG_ENV_VALUE.format(name="DESKTOP_WORKER_KEY_SHA256"),
    )


@pytest.mark.parametrize("llm", [None, ""])
def test_start_refuses_without_an_explicit_backend(
    desk: Desktop, capsys: pytest.CaptureFixture[str], llm: str | None
) -> None:
    desk.write_env(env_text(DESKTOP_AGENT_LLM=llm))
    refused(desk, capsys, desktop.MSG_ENV_VALUE.format(name="DESKTOP_AGENT_LLM"))


def test_start_refuses_an_uppercase_backend(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.write_env(env_text(DESKTOP_AGENT_LLM="Fake"))
    refused(desk, capsys, desktop.MSG_ENV_VALUE.format(name="DESKTOP_AGENT_LLM"))


def test_start_refuses_a_65_character_model(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.write_env(env_text(DESKTOP_AGENT_MODEL="m" * 65))
    refused(desk, capsys, desktop.MSG_ENV_VALUE.format(name="DESKTOP_AGENT_MODEL"))


@pytest.mark.parametrize(
    ("llm", "overrides", "name"),
    [
        ("claude-code", {"DESKTOP_WORKER_KEY": TEST_KEY}, "DESKTOP_WORKER_KEY"),
        ("anthropic", {"DASHBOARD_KEY": TEST_DASHBOARD_KEY}, "DASHBOARD_KEY"),
    ],
)
def test_start_refuses_a_test_key_with_a_non_fake_backend(
    desk: Desktop,
    capsys: pytest.CaptureFixture[str],
    llm: str,
    overrides: dict[str, str],
    name: str,
) -> None:
    overrides = dict(overrides)
    if "DESKTOP_WORKER_KEY" in overrides:
        overrides["DESKTOP_WORKER_KEY_SHA256"] = sha(TEST_KEY)
    desk.write_env(env_text(DESKTOP_AGENT_LLM=llm, **overrides))
    refused(desk, capsys, desktop.MSG_TEST_KEY.format(name=name))


def test_start_accepts_test_keys_with_the_fake_backend(desk: Desktop) -> None:
    desk.write_env(
        env_text(
            DESKTOP_WORKER_KEY=TEST_KEY,
            DESKTOP_WORKER_KEY_SHA256=sha(TEST_KEY),
            DASHBOARD_KEY=TEST_DASHBOARD_KEY,
        )
    )
    code, spawns = desk.start()
    assert code == 0
    assert len(spawns.calls) == 1


def test_read_desktop_env_takes_the_last_value_and_strips_one_pair_of_quotes() -> None:
    text = (
        f"DESKTOP_WORKER_KEY='{OTHER_KEY}'\n"
        f'DESKTOP_WORKER_KEY="{KEY}"\n'
        f"DESKTOP_WORKER_KEY_SHA256={sha(KEY)}\n"
        "DESKTOP_AGENT_LLM=fake\n"
        "DESKTOP_AGENT_MODEL= 'sonnet' \n"
    )
    assert read_desktop_env(text) == desktop.DesktopEnv(KEY, "fake", "sonnet")


def test_read_desktop_env_keeps_the_inner_quotes_of_a_doubly_quoted_value() -> None:
    with pytest.raises(LauncherError, match="DESKTOP_AGENT_LLM"):
        read_desktop_env(env_text(DESKTOP_AGENT_LLM="\"'fake'\""))


def test_read_desktop_env_rejects_mismatched_quotes() -> None:
    text = env_text(DESKTOP_AGENT_LLM="\"fake'")
    with pytest.raises(LauncherError, match="DESKTOP_AGENT_LLM"):
        read_desktop_env(text)


def test_read_desktop_env_rejects_a_model_with_a_space() -> None:
    with pytest.raises(LauncherError, match="DESKTOP_AGENT_MODEL"):
        read_desktop_env(env_text(DESKTOP_AGENT_MODEL='"claude sonnet"'))


def test_read_desktop_env_parses_crlf_lines() -> None:
    text = (
        env_text()
        .replace("\n", "\r\n")
        .replace("DESKTOP_AGENT_LLM=fake", 'DESKTOP_AGENT_LLM="fake"')
    )
    assert "\r\n" in text
    assert read_desktop_env(text) == desktop.DesktopEnv(KEY, "fake", None)


def test_read_desktop_env_skips_comments_and_lines_without_an_equals_sign() -> None:
    text = env_text() + "# DESKTOP_AGENT_LLM=anthropic\njust some words\n"
    assert read_desktop_env(text).agent_llm == "fake"


# --- Venv ---------------------------------------------------------------------


def venv_command(desk: Desktop) -> list[str]:
    return [sys.executable, "-m", "venv", "--clear", str(desk.paths.venv_dir)]


def pip_command(desk: Desktop) -> list[str]:
    return [
        str(desk.paths.venv_python),
        "-m",
        "pip",
        "install",
        "--disable-pip-version-check",
        "-r",
        str(desk.paths.requirements_file),
    ]


def recorded_hash(desk: Desktop) -> str:
    return desk.paths.requirements_record.read_text(encoding="ascii")


def test_start_creates_the_worker_venv_when_missing(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.paths.venv_python.unlink()
    desk.paths.requirements_record.unlink()
    code, spawns = desk.start()
    assert code == 0
    assert desk.setup.calls == [
        (venv_command(desk), False),
        (pip_command(desk), False),
    ]
    text = output(capsys)
    assert text.index(desktop.MSG_VENV_CREATE) < text.index(desktop.MSG_PIP_INSTALL)
    assert recorded_hash(desk) == REQUIREMENTS_SHA + "\n"
    assert len(spawns.calls) == 1


def test_start_installs_packages_after_creating_the_venv_even_with_a_matching_hash(
    desk: Desktop,
) -> None:
    desk.paths.venv_python.unlink()
    code, _ = desk.start()
    assert code == 0
    assert [argv for argv, _ in desk.setup.calls] == [
        venv_command(desk),
        pip_command(desk),
    ]


def test_start_installs_packages_when_no_hash_is_recorded(desk: Desktop) -> None:
    desk.paths.requirements_record.unlink()
    code, _ = desk.start()
    assert code == 0
    assert [argv for argv, _ in desk.setup.calls] == [pip_command(desk)]


@pytest.mark.parametrize(
    "record", [hashlib.sha256(b"old").hexdigest() + "\n", "garbage", ""]
)
def test_start_reinstalls_packages_when_the_record_does_not_match(
    desk: Desktop, record: str
) -> None:
    desk.paths.requirements_record.write_text(record, encoding="ascii")
    code, _ = desk.start()
    assert code == 0
    assert [argv for argv, _ in desk.setup.calls] == [pip_command(desk)]
    assert recorded_hash(desk) == REQUIREMENTS_SHA + "\n"


def test_start_skips_pip_when_requirements_are_unchanged(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    code, _ = desk.start()
    assert code == 0
    assert desk.setup.calls == []
    text = output(capsys)
    assert desktop.MSG_VENV_CREATE not in text
    assert desktop.MSG_PIP_INSTALL not in text


def test_start_reports_a_failed_venv_creation(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.paths.venv_python.unlink()
    desk.paths.requirements_record.unlink()
    desk.setup.exit_codes["venv"] = 1
    code, spawns = desk.start()
    assert code == 1
    assert output(capsys).splitlines()[-1] == desktop.MSG_VENV_FAILED.format(code=1)
    assert [argv for argv, _ in desk.setup.calls] == [venv_command(desk)]
    assert "up" not in desk.run.commands()
    assert spawns.calls == []
    assert not desk.paths.requirements_record.exists()


def test_start_reports_a_failed_pip_install_and_records_no_hash(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.paths.requirements_record.unlink()
    desk.setup.exit_codes["pip"] = 1
    code, spawns = desk.start()
    assert code == 1
    assert output(capsys).splitlines()[-1] == desktop.MSG_PIP_FAILED.format(code=1)
    assert not desk.paths.requirements_record.exists()
    assert "up" not in desk.run.commands()
    assert spawns.calls == []


def test_start_checks_env_and_ports_before_creating_the_venv(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.paths.venv_python.unlink()
    code, _ = desk.start(port_in_use=lambda host, port: port == 8080)
    assert code == 1
    assert output(capsys).strip() == desktop.MSG_PORT_IN_USE.format(
        port=8080, variable="DASHBOARD_PORT"
    )
    assert desk.setup.calls == []


def test_start_starts_nothing_when_a_stop_arrived_during_setup(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.paths.requirements_record.unlink()
    desk.paths.state_dir.mkdir(parents=True, exist_ok=True)
    desk.setup.callbacks["pip"] = desk.paths.stop_file.touch
    code, spawns = desk.start()
    assert code == 0
    assert output(capsys).splitlines()[-1] == desktop.MSG_STOP_REQUESTED
    assert "up" not in desk.run.commands()
    assert spawns.calls == []
    assert not desk.paths.services_file.exists()


def test_start_reads_running_services_after_setup(desk: Desktop) -> None:
    desk.paths.requirements_record.unlink()

    def postgres_comes_up() -> None:
        desk.run.responses["ps"] = completed("postgres\n")

    desk.setup.callbacks["pip"] = postgres_comes_up
    code, _ = desk.start()
    assert code == 0
    assert desk.state() == ["control-plane", "dashboard"]


# --- Compose configuration ----------------------------------------------------


def test_start_names_a_missing_compose_variable(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.run.responses["config"] = completed(
        returncode=1,
        stderr='error: required variable DASHBOARD_KEY is missing a value: "x"',
    )
    refused(desk, capsys, desktop.MSG_MISSING_VARIABLE.format(name="DASHBOARD_KEY"))


def test_start_reports_other_config_errors_without_their_text(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.run.responses["config"] = completed(
        returncode=1, stderr="bad value ar_secretlike"
    )
    code, _ = desk.start()
    shown = output(capsys)
    assert code == 1
    assert shown.strip() == desktop.MSG_CONFIG
    assert "ar_secretlike" not in shown


def test_start_reports_config_output_that_is_not_json(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.run.responses["config"] = completed("not json")
    refused(desk, capsys, desktop.MSG_CONFIG_UNREADABLE)


@pytest.mark.parametrize("host_ip", ["0.0.0.0", None])
def test_start_refuses_a_port_published_beyond_localhost(
    desk: Desktop, capsys: pytest.CaptureFixture[str], host_ip: str | None
) -> None:
    desk.run.responses["config"] = completed(config_json(host_ip=host_ip))
    refused(desk, capsys, desktop.MSG_NOT_LOCAL.format(service="dashboard"))


@pytest.mark.parametrize("published", ["abc", "0", "70000", None])
def test_config_rejects_a_malformed_published_port(
    desk: Desktop, published: str | None
) -> None:
    desk.run.responses["config"] = completed(config_json(dashboard=published))
    with pytest.raises(LauncherError) as raised:
        desk.compose.published("dashboard")
    assert str(raised.value) == desktop.MSG_CONFIG_UNREADABLE


def test_config_rejects_a_service_without_the_api_port() -> None:
    run = FakeRun()
    paths = Paths(repo=Path("/x"))
    run.responses["config"] = completed(
        json.dumps({"services": {"dashboard": {"ports": []}}})
    )
    with pytest.raises(LauncherError) as raised:
        Compose(paths, run, {}).published("dashboard")
    assert str(raised.value) == desktop.MSG_CONFIG_UNREADABLE


def test_config_reads_a_published_port_given_as_an_integer_or_a_string(
    desk: Desktop,
) -> None:
    desk.run.responses["config"] = completed(config_json(dashboard="9090"))
    assert desk.compose.published("dashboard") == 9090
    assert desk.compose.published("control-plane") == 8180


def test_start_reports_a_failed_ps(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.run.responses["ps"] = completed(returncode=7)
    refused(desk, capsys, desktop.MSG_COMPOSE_FAILED.format(command="ps", code=7))


def test_running_services_ignores_names_outside_the_desktop_set(
    desk: Desktop,
) -> None:
    desk.run.responses["ps"] = completed("jaeger\ncontrol-plane\nworker-1\n\n")
    assert desk.compose.running_services() == frozenset({"control-plane"})
    argv = desk.run.calls[-1][0]
    assert argv == [*desk.compose_prefix(), "ps", "--status", "running", "--services"]


def test_bound_returns_none_when_port_fails(desk: Desktop) -> None:
    desk.run.responses["port"] = completed("127.0.0.1:8080\n", returncode=1)
    assert desk.compose.bound("dashboard") is None


@pytest.mark.parametrize("line", ["", "\n", "invalid IP:0\n", "0.0.0.0:0"])
def test_bound_returns_none_for_an_unpublished_port(desk: Desktop, line: str) -> None:
    desk.run.responses["port"] = completed(line)
    assert desk.compose.bound("dashboard") is None


def test_bound_returns_the_published_address(desk: Desktop) -> None:
    desk.run.responses["port"] = completed("127.0.0.1:8080\n")
    assert desk.compose.bound("dashboard") == "127.0.0.1:8080"
    argv = desk.run.calls[-1][0]
    assert argv == [*desk.compose_prefix(), "port", "dashboard", "8080"]


# --- Ports --------------------------------------------------------------------


def test_start_refuses_a_dashboard_port_in_use_when_the_dashboard_is_not_running(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    code, spawns = desk.start(port_in_use=lambda host, port: port == 8080)
    assert code == 1
    assert output(capsys).strip() == desktop.MSG_PORT_IN_USE.format(
        port=8080, variable="DASHBOARD_PORT"
    )
    assert "up" not in desk.run.commands()
    assert not desk.paths.services_file.exists()
    assert spawns.calls == []


def test_start_skips_the_port_check_for_a_service_already_publishing_that_port(
    desk: Desktop,
) -> None:
    ports = {"dashboard": "127.0.0.1:8080\n", "control-plane": "127.0.0.1:8180\n"}
    desk.run.responses["port"] = lambda argv: completed(ports[argv[-2]])
    code, spawns = desk.start(port_in_use=lambda host, port: True)
    assert code == 0
    assert len(spawns.calls) == 1


def test_start_checks_the_control_plane_port_when_it_runs_without_the_desktop_overlay(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.run.responses["ps"] = completed("postgres\ncontrol-plane\ndashboard\n")
    desk.run.responses["port"] = lambda argv: (
        completed("127.0.0.1:8080\n") if argv[-2] == "dashboard" else completed(":0\n")
    )
    code, _ = desk.start(port_in_use=lambda host, port: True)
    assert code == 1
    assert output(capsys).strip() == desktop.MSG_PORT_IN_USE.format(
        port=8180, variable="CONTROL_PLANE_PORT"
    )
    assert "up" not in desk.run.commands()
    assert not desk.paths.services_file.exists()


# --- State and compose calls --------------------------------------------------


def test_start_records_only_services_that_were_not_running(desk: Desktop) -> None:
    desk.run.responses["ps"] = completed("postgres\n")
    desk.start()
    assert desk.state() == ["control-plane", "dashboard"]


def test_start_ignores_services_outside_the_desktop_set(desk: Desktop) -> None:
    desk.run.responses["ps"] = completed("worker-1\nworker-2\njaeger\npostgres\n")
    desk.start()
    assert desk.state() == ["control-plane", "dashboard"]


def test_start_keeps_services_recorded_by_an_earlier_start(desk: Desktop) -> None:
    desk.paths.state_dir.mkdir(parents=True)
    desk.paths.services_file.write_text('["postgres"]', encoding="utf-8")
    desk.run.responses["ps"] = completed("postgres\ncontrol-plane\n")
    desk.start()
    assert desk.state() == ["dashboard", "postgres"]


@pytest.mark.parametrize("content", ["not json", '{"a": 1}', '["worker-1"]', "[1]"])
def test_start_refuses_a_malformed_state_file(
    desk: Desktop, capsys: pytest.CaptureFixture[str], content: str
) -> None:
    desk.paths.state_dir.mkdir(parents=True)
    desk.paths.services_file.write_text(content, encoding="utf-8")
    refused(desk, capsys, desktop.MSG_STATE_UNREADABLE)
    assert desk.paths.services_file.read_text(encoding="utf-8") == content


def test_compose_passes_each_file_with_its_own_flag_and_drops_compose_variables(
    desk: Desktop,
) -> None:
    inherited = {
        "PATH": "p",
        "COMPOSE_FILE": "a:b",
        "COMPOSE_PROJECT_NAME": "other",
        "COMPOSE_PROFILES": "x",
        "COMPOSE_PATH_SEPARATOR": ";",
        "COMPOSE_ENV_FILES": "f",
        "DESKTOP_AGENT_LLM": "anthropic",
        "DESKTOP_WORKER_KEY": "k",
        "DESKTOP_WORKER_KEY_SHA256": "h",
        "DESKTOP_AGENT_MODEL": "m",
        "DASHBOARD_KEY": "d",
    }
    compose = Compose(desk.paths, desk.run, inherited)
    compose.up()
    argv, capture, env = desk.run.calls[-1]
    assert argv[:8] == desk.compose_prefix()
    assert capture is False
    assert env == {"PATH": "p"}


def test_start_runs_up_with_wait_and_without_removing_orphans(desk: Desktop) -> None:
    desk.start()
    ups = [argv for argv, _, _ in desk.run.calls if "up" in argv]
    assert ups == [
        [
            *desk.compose_prefix(),
            "up",
            "-d",
            "--build",
            "--wait",
            "--wait-timeout",
            "300",
            "postgres",
            "control-plane",
            "dashboard",
        ]
    ]


def test_start_reports_a_failed_up_and_keeps_the_state(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.run.responses["up"] = completed(returncode=1)
    code, spawns = desk.start()
    assert code == 1
    assert output(capsys).splitlines()[-1] == desktop.MSG_UP_FAILED.format(code=1)
    assert desk.state() == ["control-plane", "dashboard", "postgres"]
    assert spawns.calls == []


def test_start_reports_an_unreachable_control_plane(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    code, spawns = desk.start(probe=lambda url: False)
    assert code == 1
    assert output(capsys).splitlines()[-1] == desktop.MSG_UNREACHABLE.format(
        url="http://127.0.0.1:8180/v3/api-docs"
    )
    assert desk.time.now == desktop.READY_TIMEOUT_SECONDS
    assert spawns.calls == []


def test_start_waits_for_the_control_plane_to_answer(desk: Desktop) -> None:
    urls: list[str] = []

    def answers_on_third_try(url: str) -> bool:
        urls.append(url)
        return len(urls) == 3

    code, spawns = desk.start(probe=answers_on_third_try)
    assert code == 0
    assert urls == ["http://127.0.0.1:8180/v3/api-docs"] * 3
    assert desk.time.slept == [1, 1]
    assert len(spawns.calls) == 1


# --- Worker and messages ------------------------------------------------------


def test_start_runs_the_worker_with_the_desktop_identity_and_backend(
    desk: Desktop, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("AGENT_MODEL", "inherited-model")
    monkeypatch.setenv("SOME_OTHER", "kept")
    code, spawns = desk.start()
    assert code == 0
    ((argv, env, cwd),) = spawns.calls
    assert argv == [str(desk.paths.venv_python), "worker.py", "desktop-worker"]
    assert cwd == desk.paths.worker_dir
    assert env["CONTROL_PLANE_URL"] == "http://127.0.0.1:8180"
    assert env["AGENT_RUNNER_API_KEY"] == KEY
    assert env["AGENT_LLM"] == "fake"
    assert env["AGENT_LOG_FORMAT"] == "text"
    assert "AGENT_MODEL" not in env
    assert env["SOME_OTHER"] == "kept"


def test_start_passes_the_desktop_model_when_set(desk: Desktop) -> None:
    desk.write_env(env_text(DESKTOP_AGENT_MODEL="opus"))
    _, spawns = desk.start()
    assert spawns.calls[0][1]["AGENT_MODEL"] == "opus"


def test_start_prints_the_subscription_reminder_for_claude_code(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.write_env(env_text(DESKTOP_AGENT_LLM="claude-code"))
    desk.start()
    shown = output(capsys)
    assert desktop.MSG_SUBSCRIPTION in shown
    assert desktop.MSG_PAID_API not in shown


def test_start_prints_the_paid_api_reminder_for_anthropic(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.write_env(env_text(DESKTOP_AGENT_LLM="anthropic"))
    desk.start()
    shown = output(capsys)
    assert desktop.MSG_PAID_API in shown
    assert desktop.MSG_SUBSCRIPTION not in shown


def test_start_prints_no_backend_reminder_for_fake(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.start()
    shown = output(capsys)
    assert desktop.MSG_SUBSCRIPTION not in shown
    assert desktop.MSG_PAID_API not in shown


def test_start_prints_the_running_line_and_opens_the_dashboard(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    code, _ = desk.start()
    lines = output(capsys).splitlines()
    assert code == 0
    assert desktop.MSG_RUNNING.format(url="http://127.0.0.1:8080") in lines
    assert desktop.MSG_KEEP_OPEN.format(llm="fake") in lines
    assert lines.index(desktop.MSG_RUNNING.format(url="http://127.0.0.1:8080")) < (
        lines.index(desktop.MSG_KEEP_OPEN.format(llm="fake"))
    )
    assert desk.opened == ["http://127.0.0.1:8080"]


def test_start_with_no_browser_opens_nothing(desk: Desktop) -> None:
    code, _ = desk.start(no_browser=True)
    assert code == 0
    assert desk.opened == []


@pytest.mark.parametrize(
    ("exit_code", "message"),
    [
        (3, desktop.MSG_WORKER_EXIT_MODEL),
        (4, desktop.MSG_WORKER_EXIT_KEY),
        (1, desktop.MSG_WORKER_EXIT_OTHER.format(code=1)),
    ],
)
def test_start_explains_each_worker_exit(
    desk: Desktop,
    capsys: pytest.CaptureFixture[str],
    exit_code: int,
    message: str,
) -> None:
    code, _ = desk.start(process=FakeProcess(exit_code=exit_code))
    assert code == 1
    assert output(capsys).splitlines()[-1] == message


def test_start_returns_0_when_the_worker_exits_0(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    code, _ = desk.start(process=FakeProcess(exit_code=0, timeouts=2))
    assert code == 0
    assert output(capsys).splitlines()[-1] == desktop.MSG_WORKER_STOPPED
    assert desk.kills.processes == []


def test_start_never_prints_a_key(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.write_env(env_text(DESKTOP_AGENT_LLM="claude-code"))
    desk.start()
    desk.write_env(env_text(DESKTOP_WORKER_KEY_SHA256=sha(OTHER_KEY)))
    desk.start()
    shown = output(capsys)
    assert desktop.MSG_KEY_MISMATCH in shown
    assert desktop.MSG_RUNNING.format(url="http://127.0.0.1:8080") in shown
    for secret in (KEY, OTHER_KEY, DASHBOARD_KEY, sha(KEY)):
        assert secret not in shown


# --- Lock and stop ------------------------------------------------------------


def test_second_start_reports_already_running_and_starts_nothing(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    holder = InstanceLock(desk.paths.lock_file)
    assert holder.try_acquire()
    try:
        code, spawns = desk.start()
    finally:
        holder.release()
    assert code == 0
    assert output(capsys).strip() == desktop.MSG_ALREADY_RUNNING.format(
        url="http://127.0.0.1:8080"
    )
    assert desk.opened == ["http://127.0.0.1:8080"]
    assert spawns.calls == []
    assert "up" not in desk.run.commands()
    assert not desk.paths.services_file.exists()


def test_start_removes_a_stale_stop_request(desk: Desktop) -> None:
    desk.paths.state_dir.mkdir(parents=True)
    desk.paths.stop_file.touch()
    code, spawns = desk.start(process=FakeProcess(exit_code=0, timeouts=1))
    assert code == 0
    assert len(spawns.calls) == 1
    assert desk.kills.processes == []
    assert not desk.paths.stop_file.exists()


def test_start_spawns_no_worker_when_a_stop_arrived_during_up(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    def stop_arrives(url: str) -> bool:
        desk.paths.stop_file.touch()
        return True

    code, spawns = desk.start(probe=stop_arrives)
    assert code == 0
    assert spawns.calls == []
    assert output(capsys).splitlines()[-1] == desktop.MSG_STOP_REQUESTED


def test_stop_request_ends_the_worker(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    process = FakeProcess(exit_code=None, on_wait=lambda: None)
    waits = {"n": 0}

    def request_stop() -> None:
        waits["n"] += 1
        if waits["n"] == 2:
            desk.paths.stop_file.touch()

    process.on_wait = request_stop
    code, _ = desk.start(process=process)
    assert code == 0
    assert desk.kills.processes == [process]
    assert process.waits == 2
    assert output(capsys).splitlines()[-1] == desktop.MSG_STOP_REQUESTED
    assert not desk.paths.stop_file.exists()
    assert InstanceLock(desk.paths.lock_file).try_acquire()


def test_a_launcher_error_still_releases_the_lock(
    desk: Desktop, monkeypatch: pytest.MonkeyPatch
) -> None:
    held: list[InstanceLock] = []  # keeps each lock alive, so only release() frees it

    class Recording(InstanceLock):
        def __init__(self, path: Path) -> None:
            super().__init__(path)
            held.append(self)

    monkeypatch.setattr(desktop, "InstanceLock", Recording)
    desk.paths.env_file.unlink()
    code, _ = desk.start()
    assert code == 1
    other = InstanceLock(desk.paths.lock_file)
    assert other.try_acquire()
    other.release()


def test_keyboard_interrupt_ends_the_worker_and_returns_0(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    process = FakeProcess(exit_code=None)

    def interrupt() -> None:
        raise KeyboardInterrupt

    process.on_wait = interrupt
    code, _ = desk.start(process=process)
    assert code == 0
    assert desk.kills.processes == [process]
    assert output(capsys).splitlines()[-1] == desktop.MSG_WORKER_STOPPED


def pid_is_gone(pid: int) -> bool:
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return True
    try:
        with open(f"/proc/{pid}/stat", encoding="utf-8") as stat:
            return stat.read().rsplit(")", 1)[1].split()[0] == "Z"
    except FileNotFoundError:
        return True


@pytest.mark.skipif(os.name == "nt", reason="uses process groups and /proc")
def test_stop_request_ends_the_worker_and_its_children(tmp_path: Path) -> None:
    script = tmp_path / "worker_like.py"
    script.write_text(
        "import subprocess, sys, time\n"
        "sleeper = 'import time; time.sleep(60)'\n"
        "child = subprocess.Popen([sys.executable, '-c', sleeper])\n"
        "open(sys.argv[1], 'w').write(str(child.pid))\n"
        "time.sleep(60)\n",
        encoding="utf-8",
    )
    pid_file = tmp_path / "child.pid"
    process = desktop.spawn_worker(
        [sys.executable, str(script), str(pid_file)], dict(os.environ), tmp_path
    )
    try:
        deadline = time.monotonic() + 10
        while not (pid_file.exists() and pid_file.read_text(encoding="utf-8")):
            assert time.monotonic() < deadline, "the worker never started its child"
            time.sleep(0.05)
        child_pid = int(pid_file.read_text(encoding="utf-8"))
        assert not pid_is_gone(child_pid)
        desktop.kill_tree(process)
        deadline = time.monotonic() + 10
        while not pid_is_gone(child_pid):
            assert time.monotonic() < deadline, "the worker's child survived"
            time.sleep(0.05)
        assert process.returncode is not None
    finally:
        if process.poll() is None:
            process.kill()


def test_stop_waits_for_the_start_window_then_stops_recorded_services(
    desk: Desktop,
) -> None:
    desk.paths.state_dir.mkdir(parents=True)
    desk.paths.services_file.write_text(
        '["dashboard", "control-plane"]', encoding="utf-8"
    )
    holder = InstanceLock(desk.paths.lock_file)
    assert holder.try_acquire()
    released = threading.Event()
    stop_requested: list[bool] = []

    def start_window() -> None:
        deadline = time.monotonic() + 5
        while not desk.paths.stop_file.exists() and time.monotonic() < deadline:
            time.sleep(0.01)
        stop_requested.append(desk.paths.stop_file.exists())
        holder.release()
        released.set()

    thread = threading.Thread(target=start_window)
    thread.start()

    def sleep(seconds: float) -> None:
        released.wait(5)
        desk.time.now += 1

    try:
        code = desktop.stop(desk.paths, desk.compose, sleep, desk.time.clock)
    finally:
        thread.join(timeout=10)
    assert stop_requested == [True]
    assert code == 0
    stops = [argv for argv, _, _ in desk.run.calls if "stop" in argv]
    assert stops == [[*desk.compose_prefix(), "stop", "control-plane", "dashboard"]]
    assert not desk.paths.services_file.exists()


def test_stop_times_out_when_the_start_window_does_not_stop(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.paths.state_dir.mkdir(parents=True)
    desk.paths.services_file.write_text('["dashboard"]', encoding="utf-8")
    holder = InstanceLock(desk.paths.lock_file)
    assert holder.try_acquire()
    try:
        code = desk.stop()
    finally:
        holder.release()
    assert code == 1
    assert output(capsys).strip() == desktop.MSG_STOP_TIMEOUT.format(seconds=30)
    assert "stop" not in desk.run.commands()
    assert desk.paths.stop_file.exists()
    assert desk.paths.services_file.exists()


def test_stop_with_nothing_recorded_stops_nothing(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    assert desk.stop() == 0
    assert output(capsys).strip() == desktop.MSG_NOTHING_TO_STOP
    desk.paths.services_file.write_text("[]", encoding="utf-8")
    assert desk.stop() == 0
    assert "stop" not in desk.run.commands()


@pytest.mark.parametrize("content", ["not json", '{"a": 1}', '["worker-1"]'])
def test_stop_refuses_a_malformed_state_file(
    desk: Desktop, capsys: pytest.CaptureFixture[str], content: str
) -> None:
    desk.paths.state_dir.mkdir(parents=True)
    desk.paths.services_file.write_text(content, encoding="utf-8")
    assert desk.stop() == 1
    assert output(capsys).strip() == desktop.MSG_STATE_UNREADABLE
    assert "stop" not in desk.run.commands()
    assert desk.paths.services_file.exists()


def test_stop_keeps_the_state_when_compose_stop_fails(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.paths.state_dir.mkdir(parents=True)
    desk.paths.services_file.write_text('["dashboard"]', encoding="utf-8")
    desk.run.responses["stop"] = completed(returncode=1)
    assert desk.stop() == 1
    assert output(capsys).strip() == desktop.MSG_STOP_FAILED.format(code=1)
    assert desk.state() == ["dashboard"]


def test_stop_refuses_when_docker_is_not_running(
    desk: Desktop, capsys: pytest.CaptureFixture[str]
) -> None:
    desk.run.responses["info"] = completed(returncode=1)
    assert desk.stop() == 1
    assert output(capsys).strip() == desktop.MSG_DOCKER_DOWN


def test_instance_lock_is_exclusive_until_released(tmp_path: Path) -> None:
    path = tmp_path / "state" / "launcher.lock"
    first = InstanceLock(path)
    second = InstanceLock(path)
    assert first.try_acquire()
    assert not second.try_acquire()
    first.release()
    assert second.try_acquire()
    second.release()


# --- Probes -------------------------------------------------------------------


class Answers(http.server.BaseHTTPRequestHandler):
    status = 404

    def do_GET(self) -> None:
        self.send_response(self.status)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def log_message(self, format: str, *args: object) -> None:
        pass


def serve(status: int) -> tuple[http.server.HTTPServer, int]:
    handler = type("Handler", (Answers,), {"status": status})
    server = http.server.HTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, server.server_address[1]


def closed_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def test_probe_returns_false_when_nothing_listens() -> None:
    assert not desktop.probe(f"http://127.0.0.1:{closed_port()}/v3/api-docs")


def test_probe_returns_false_on_a_non_200() -> None:
    server, port = serve(404)
    try:
        assert not desktop.probe(f"http://127.0.0.1:{port}/v3/api-docs")
    finally:
        server.shutdown()


def test_probe_returns_false_on_a_2xx_that_is_not_200() -> None:
    server, port = serve(204)
    try:
        assert not desktop.probe(f"http://127.0.0.1:{port}/v3/api-docs")
    finally:
        server.shutdown()


def test_probe_returns_true_on_a_200() -> None:
    server, port = serve(200)
    try:
        assert desktop.probe(f"http://127.0.0.1:{port}/v3/api-docs")
    finally:
        server.shutdown()


def test_port_in_use_is_true_only_while_a_socket_listens() -> None:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        sock.listen()
        port = sock.getsockname()[1]
        assert desktop.port_in_use("127.0.0.1", port)
    assert not desktop.port_in_use("127.0.0.1", port)


# --- The launcher itself ------------------------------------------------------


def test_main_refuses_python_older_than_3_12(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.setattr(sys, "version_info", (3, 11, 4, "final", 0))
    code = desktop.main(["start"])
    shown = output(capsys)
    monkeypatch.undo()
    assert code == 1
    assert shown.strip() == desktop.MSG_PYTHON_TOO_OLD.format(major=3, minor=11)


def test_main_prints_a_launcher_error_and_returns_1(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    def fails(*args: object) -> int:
        raise LauncherError("something readable")

    monkeypatch.setattr(desktop, "start", fails)
    assert desktop.main(["start"]) == 1
    assert output(capsys) == "something readable\n"


def test_main_rejects_a_bad_argument() -> None:
    with pytest.raises(SystemExit) as raised:
        desktop.main(["restart"])
    assert raised.value.code == 2


def test_launcher_parses_with_the_python_3_9_grammar() -> None:
    source = Path(desktop.__file__).read_text(encoding="utf-8")
    ast.parse(source, feature_version=(3, 9))
