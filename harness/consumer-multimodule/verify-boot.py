"""Require a successful HTTP write/read and release the application's port."""

import argparse
from http.client import HTTPConnection, HTTPException
import os
from pathlib import Path
import shlex
import signal
import socket
import subprocess
import time


HOST = "127.0.0.1"


def require_free_port(port):
    with socket.socket() as probe:
        probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            probe.bind((HOST, port))
        except OSError as error:
            raise RuntimeError(f"Cannot bind {HOST}:{port}: {error.strerror}") from error


def app_ready(port):
    connection = HTTPConnection(HOST, port, timeout=1)
    try:
        connection.request("GET", "/ready")
        response = connection.getresponse()
        return response.status == 200 and response.read() == b"APP_READY"
    except (OSError, HTTPException):
        return False
    finally:
        connection.close()


def stop(process):
    try:
        os.killpg(process.pid, signal.SIGTERM)
    except ProcessLookupError:
        pass
    try:
        process.wait(timeout=10)
    except subprocess.TimeoutExpired:
        os.killpg(process.pid, signal.SIGKILL)
        process.wait()


def verify(mode):
    root = Path(__file__).resolve().parent
    env = os.environ.copy()
    for option in ("JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS"):
        env.pop(option, None)

    if mode == "fat":
        java_home = env.get("JAVA_HOME")
        java = str(Path(java_home) / "bin/java") if java_home else "java"
        command = [java, "-cp", "external-config:app/build/libs/app-all.jar", "multimodule.app.MainKt"]
        port = 29142
    else:
        command = ["app/build/install/app/bin/app"]
        port = 29141

    require_free_port(port)
    interrupted = None

    def record_signal(signum, _frame):
        nonlocal interrupted
        interrupted = signum

    for signum in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
        signal.signal(signum, record_signal)

    log_path = root / "build" / f"{mode}-boot.log"
    log_path.parent.mkdir(exist_ok=True)
    with log_path.open("w") as log:
        print(f"$ {shlex.join(command)}", file=log, flush=True)
        process = subprocess.Popen(
            command, cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT, start_new_session=True,
        )
        try:
            deadline = time.monotonic() + 60
            while interrupted is None and time.monotonic() < deadline:
                if process.poll() is not None:
                    raise RuntimeError(f"Launch exited with status {process.returncode}. See {log_path}")
                if app_ready(port):
                    print(f"HTTP 200 http://{HOST}:{port}/ready APP_READY", flush=True)
                    break
                time.sleep(0.25)
            else:
                if interrupted is None:
                    raise RuntimeError(f"Timed out waiting for {HOST}:{port}/ready. See {log_path}")
        finally:
            stop(process)
            require_free_port(port)
            print(f"SERVER_STOPPED port={port}", flush=True)

    if interrupted is not None:
        raise SystemExit(128 + interrupted)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("fat", "installed"))
    try:
        verify(parser.parse_args().mode)
    except (OSError, RuntimeError) as error:
        parser.exit(1, f"ERROR: {error}\n")
