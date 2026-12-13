"""Run every library job on the JVM and in the native image, and require the same output.

Usage: verify.py <build directory of the application> <application name>
"""
import os
import re
import signal
import subprocess
import sys
import time
from pathlib import Path

LOG_LINE = re.compile(r"^\d\d:\d\d:\d\d|^SLF4J")
# GraalVM supports the JDK's graphics code on Linux only.
LINUX_ONLY = {"pdfbox"}
# Without a UTF-8 locale the JVM prints accents as question marks.
ENV = {**os.environ, "LC_ALL": "C.UTF-8"}


def run(binary, job):
    done = subprocess.run([binary, job], capture_output=True, encoding="utf-8", timeout=120, env=ENV)
    lines = [line for line in done.stdout.splitlines() if not LOG_LINE.match(line)]
    return done.returncode, lines, done.stderr


def serves(binary):
    server = subprocess.Popen([binary], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, encoding="utf-8", env=ENV)
    try:
        deadline = time.monotonic() + 60
        seen = []
        while time.monotonic() < deadline:
            line = server.stdout.readline()
            if not line:
                break
            seen.append(line)
            if "ready for traffic" in line:
                return None
        return "".join(seen[-20:])
    finally:
        server.send_signal(signal.SIGTERM)
        try:
            server.wait(20)
        except subprocess.TimeoutExpired:
            server.kill()


def main():
    build, name = Path(sys.argv[1]).resolve(), sys.argv[2]
    jvm, native = build / f"install/{name}/bin/{name}", build / f"native/nativeCompile/{name}"
    code, jobs, errors = run(jvm, "list")
    assert code == 0 and jobs, errors
    failed, skipped = [], []
    for job in jobs:
        code, expected, errors = run(jvm, job)
        assert code == 0 and expected[-1] == f"PASS {job}", f"{job} fails on the JVM\n{errors}"
        if job in LINUX_ONLY and sys.platform != "linux":
            print("SKIP", job, "needs Linux")
            skipped.append(job)
            continue
        code, actual, errors = run(native, job)
        if job.endswith("-unregistered"):
            passed = code != 0 and re.search("never registered|MissingReflectionRegistration", errors) is not None
        else:
            passed = code == 0 and actual == expected
        print("PASS" if passed else "FAIL", job, flush=True)
        if not passed:
            failed.append(job)
            print(f"exit {code}\nexpected {expected}\nactual   {actual}\n{errors[:3000]}")
    problem = serves(native)
    print("FAIL" if problem else "PASS", "server start", problem or "")
    if failed or problem:
        sys.exit(f"Native differences: {failed}")
    print(f"{len(jobs) - len(skipped)} of {len(jobs)} jobs and the server behave as on the JVM")


if __name__ == "__main__":
    main()
