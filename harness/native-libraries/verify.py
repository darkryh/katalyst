"""Run every library job on the JVM and in the native image, and require the same output.

Usage: verify.py <build directory of the application> <application name>
"""
import os
import re
import signal
import subprocess
import sys
import threading
import urllib.error
import urllib.request
from pathlib import Path

PROVIDER_ERROR = re.compile(r"SLF4J\(E\)|No SLF4J providers were found|Defaulting to no-operation")
LOG_LINE = re.compile(r"^\d\d:\d\d:\d\d|^SLF4J")
# GraalVM supports the JDK's graphics code on Linux only.
LINUX_ONLY = {"pdfbox", "images"}
# A request that each server must answer alike on the JVM and in the image.
PAGES = {"native-documents": "/text"} if sys.platform == "linux" else {}
# Without a UTF-8 locale the JVM prints accents as question marks.
ENV = {**os.environ, "LC_ALL": "C.UTF-8"}


def run(binary, job):
    done = subprocess.run([binary, job], capture_output=True, encoding="utf-8", timeout=120, env=ENV)
    if PROVIDER_ERROR.search(done.stdout) or PROVIDER_ERROR.search(done.stderr):
        raise RuntimeError(f"{binary} {job} failed to load SLF4J\n{done.stderr}\n{done.stdout[:1000]}")
    if done.returncode == 0 and "java.lang.NoSuchMethodError:" in done.stderr:
        raise RuntimeError(f"{binary} {job} reported a linkage error\n{done.stderr[:1500]}")
    lines = [line for line in done.stdout.splitlines() if not LOG_LINE.match(line)]
    return done.returncode, lines, done.stderr


def serves(binary, page=None):
    """Returns the problem or None, then the page."""
    server = subprocess.Popen([binary], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, encoding="utf-8", env=ENV)
    # Stopping the server ends the loop below, so a silent one fails here instead of blocking for ever.
    timer = threading.Timer(60, server.kill)
    timer.start()
    try:
        seen, address = [], None
        for line in server.stdout:
            seen.append(line)
            if PROVIDER_ERROR.search(line):
                return line, None
            address = re.search(r"http://127\.0\.0\.1:\d+", line) or address
            if LOG_LINE.match(line) and "Application startup complete: ready for traffic" in line:
                if page is None:
                    return None, None
                with urllib.request.urlopen(address[0] + page, timeout=60) as response:
                    return None, response.read().decode()
        return "not ready in 60 seconds\n" + "".join(seen[-20:]), None
    except urllib.error.HTTPError as error:
        server.terminate()
        return f"{page} answers {error.code}\n" + "".join(server.stdout.readlines()[-60:]), None
    finally:
        timer.cancel()
        server.send_signal(signal.SIGTERM)
        try:
            server.wait(20)
        except subprocess.TimeoutExpired:
            server.kill()
            server.wait()


def main():
    if not __debug__:
        sys.exit("Run this harness with Python assertions enabled")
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
    page = PAGES.get(name)
    _, expected = serves(jvm, page) if page else (None, None)
    for target, binary in (("JVM", jvm), ("native", native)):
        problem, actual = serves(binary, page)
        if not problem and actual != expected:
            problem = f"{page} differs\nexpected {expected}\nactual   {actual}"
        print("FAIL" if problem else "PASS", target, "server start", problem or "")
        if problem:
            failed.append(f"{target} server")
    if failed:
        sys.exit(f"Native differences: {failed}")
    print(f"{len(jobs) - len(skipped)} of {len(jobs)} jobs and the server behave as on the JVM")


if __name__ == "__main__":
    main()
