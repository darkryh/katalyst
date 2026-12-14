"""One black-box contract for the installed JVM app and the standalone image."""

from contextlib import contextmanager
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time
from urllib.error import URLError
from urllib.request import urlopen
import uuid

BUILD = Path(__file__).resolve().parent / "build"


@contextmanager
def database(name):
    if name == "h2":
        yield dict(DB_DRIVER="org.h2.Driver", DB_USERNAME="sa", DB_PASSWORD="",
                   DB_URL="jdbc:h2:mem:native;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
        return
    url = os.environ["DB_URL"]
    schema = "native_smoke_" + uuid.uuid4().hex

    def sql(statement):
        subprocess.run(["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "-U", os.environ["DB_USERNAME"],
                        url.removeprefix("jdbc:"), "-c", statement], check=True,
                       env={**os.environ, "PGPASSWORD": os.environ.get("DB_PASSWORD", "")})

    sql(f"CREATE SCHEMA {schema}")
    try:
        separator = "&" if "?" in url else "?"
        yield dict(DB_DRIVER="org.postgresql.Driver", DB_URL=f"{url}{separator}currentSchema={schema}")
    finally:
        sql(f"DROP SCHEMA {schema} CASCADE")


def verify(app, port):
    def get(route):
        with urlopen(f"http://127.0.0.1:{port}/{route}", timeout=10) as response:
            return json.load(response)

    deadline = time.monotonic() + 60
    while app.poll() is None and time.monotonic() < deadline:
        try:
            widgets = get("smoke")
            break
        except URLError as error:
            if hasattr(error, "code"):
                raise
            time.sleep(0.01)
    else:
        raise RuntimeError(f"Application failed to start, exit status {app.poll()}")
    elapsed = time.monotonic()
    assert widgets == [{"id": 1, "name": "smoke-widget"}], widgets
    assert get("ping") == {"id": 1, "name": "pong"}
    assert get("object") == {}
    assert get("enum") == "LOW"
    assert get("shapes") == dict(greeter="hello UTC", vault="UTC true", region="region UTC",
                                 job="kept true", audits=["read"], marker=0)
    assert get("region") == {"id": 2, "name": "region UTC"}
    assert get("hidden") == {"id": 3, "name": "hello UTC"}
    for n in range(1, 12):
        result = get("rich")
        jobs = result.pop("jobs")
        assert result == dict(base="https://smoke.local", level="HIGH", retries=3, hidden=7,
                              events=n, nested=n, parts=n, zone="UTC"), result
        if jobs > 0 and n >= 2:
            return elapsed
        time.sleep(0.2)
    raise AssertionError("Private scheduler job never ran")


def run(target, db, command):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    path = BUILD / f"{target}-{db}.log"
    with database(db) as settings, tempfile.TemporaryDirectory() as cwd, path.open("w") as log:
        env = dict(os.environ, **settings, SERVER_PORT=str(port), SERVER_HOST="127.0.0.1",
                   NOTIFICATION_BASE_URL="https://smoke.local")
        env.pop("CLASSPATH", None)
        start = time.monotonic()
        app = subprocess.Popen(command, env=env, cwd=cwd, stdout=log, stderr=subprocess.STDOUT)
        try:
            elapsed = verify(app, port) - start
        finally:
            if app.poll() is not None:
                raise RuntimeError(f"{path} exited early ({app.returncode})\n{path.read_text()[-5000:]}")
            app.terminate()
            deadline = time.monotonic() + 15
            while True:
                pid, status, usage = os.wait4(app.pid, os.WNOHANG)
                if pid:
                    app.returncode = os.waitstatus_to_exitcode(status)
                    break
                if time.monotonic() > deadline:
                    app.kill()
                time.sleep(0.02)
            output = path.read_text()
            if app.returncode not in (0, 143, -15) or "RegistrationError:" in output:
                raise RuntimeError(f"{path} exit {app.returncode}\n{output[-5000:]}")
        assert "SLF4J(E)" not in output and "No SLF4J providers" not in output, (path, output[:1500])
        assert "Application startup complete: ready for traffic" in output, (path, output[-1500:])
        peak = usage.ru_maxrss / (1024 if sys.platform == "darwin" else 1)
        print(f"{target} {db} first DB response {elapsed * 1000:.0f} ms, peak RSS {peak:.0f} KiB", flush=True)
        for expected in ("server-configuration", "Katalyst discovery path: AOT", "1_seed", "2 registration(s)"):
            assert expected in output, (path, expected)


if __name__ == "__main__":
    if not __debug__:
        sys.exit("Run this harness with Python assertions enabled")
    image = BUILD / "native/nativeCompile/native-smoke"
    # The JDK reads locale data reflectively. Strict mode needs the locale that the image always contains,
    # or the result would depend on the language of the machine that runs this script.
    english = ["-Duser.language=en", "-Duser.country=US"]
    for target, command in [
        ("jvm", [BUILD / "install/native-smoke/bin/native-smoke"]),
        ("native", [image, *english, "-XX:MissingRegistrationReportingMode=Exit"]),
    ]:
        for db in ("postgres", "h2"):
            run(target, db, command)
