"""Runs the same feature checks against the installed JVM app and the native image.

Usage: verify.py [--engine netty|cio|jetty] [--only jvm|native|jar] [--scenario name]... [--check name]...
"""

import argparse
import base64
from contextlib import contextmanager
import fcntl
import gzip
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import pty
import re
import select
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import termios
import threading
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
import uuid

HERE = Path(__file__).resolve().parent
BUILD = HERE / "app/build"
SECRET = b"coverage-secret-coverage-secret-32"


def tool(*command, **options):
    return subprocess.run(command, check=True, capture_output=True, **options).stdout


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


# --- tokens and the local key server ---------------------------------------------------------------

def b64(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


class Keys:
    """An RSA key pair, its JWKS document and a counter of how often the application fetched it."""

    def __init__(self, directory):
        self.key = directory / "jwt.pem"
        tool("openssl", "genrsa", "-out", self.key, "2048")
        modulus = tool("openssl", "rsa", "-in", self.key, "-noout", "-modulus").decode().strip().split("=")[1]
        jwks = json.dumps(dict(keys=[dict(kty="RSA", kid="k1", use="sig", alg="RS256", e="AQAB",
                                          n=b64(bytes.fromhex(modulus)))])).encode()
        self.requests = 0
        keys = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                keys.requests += 1
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(jwks)

            def log_message(self, *_):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.url = f"http://127.0.0.1:{self.server.server_port}/jwks.json"

    def token(self, remote, **changes):
        claims = dict(iss="coverage", sub="ann", exp=int(time.time()) + 600, level=3, big=1 << 40, admin=True,
                      ratio=0.5, roles=["a", "b"], nested=dict(team="core"), **changes)
        header = dict(typ="JWT", alg="RS256", kid="k1") if remote else dict(typ="JWT", alg="HS256")
        body = f"{b64(json.dumps(header).encode())}.{b64(json.dumps(claims).encode())}"
        sign = tool("openssl", "dgst", "-sha256", "-sign", self.key, input=body.encode()) if remote \
            else hmac.digest(SECRET, body.encode(), hashlib.sha256)
        return f"{body}.{b64(sign)}"


# --- a minimal WebSocket client --------------------------------------------------------------------

class WebSocket:
    def __init__(self, port, path):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=10)
        key = base64.b64encode(os.urandom(16)).decode()
        self.sock.sendall(f"GET {path} HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                          f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n".encode())
        self.input = self.sock.makefile("rb")
        status = self.input.readline()
        assert b"101" in status, status
        while self.input.readline() != b"\r\n":
            pass

    def send(self, text):
        data, mask = text.encode(), os.urandom(4)
        assert len(data) < 65536
        size = bytes([0x80 | len(data)]) if len(data) < 126 else bytes([0x80 | 126]) + struct.pack("!H", len(data))
        self.sock.sendall(b"\x81" + size + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(data)))

    def receive(self):
        while True:
            opcode, size = self.input.read(2)
            size &= 0x7F
            if size > 125:
                size = struct.unpack("!H" if size == 126 else "!Q", self.input.read(2 if size == 126 else 8))[0]
            data = self.input.read(size)
            if opcode & 0xF == 1:
                return data.decode()
            assert opcode & 0xF != 8, f"closed: {data}"

    def close(self):
        self.sock.close()


# --- the application process -----------------------------------------------------------------------

class App:
    def __init__(self, process, port, ssl_port, directory, output):
        self.process, self.port, self.ssl_port = process, port, ssl_port
        self.directory, self.output = directory, output

    def request(self, path, body=None, token=None, timeout=20):
        headers = {"Content-Type": "application/json"} if body is not None else {}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        data = None if body is None else json.dumps(body).encode()
        try:
            with urlopen(Request(f"http://127.0.0.1:{self.port}/{path}", data, headers), timeout=timeout) as response:
                return response.status, response.read().decode()
        except HTTPError as error:
            return error.code, error.read().decode()

    def get(self, path, **options):
        status, body = self.request(path, **options)
        assert status == 200, (path, status, body)
        return body

    def wait_ready(self):
        deadline = time.monotonic() + 60
        while self.process.poll() is None and time.monotonic() < deadline:
            try:
                if self.request("readiness")[0] == 200:
                    return
            except URLError:
                pass
            time.sleep(0.02)
        raise AssertionError(f"The application did not become ready, exit status {self.process.poll()}")

    def wait_exit(self):
        status = self.process.wait(timeout=20)
        # The shutdown hooks ran only if the runtime turned SIGTERM into an exit status.
        assert status in (0, 143), f"exit status {status}"


def problem(output):
    """The missing registration with the code that needed it, or the end of the log."""
    start = output.find("RegistrationError")
    return output[-3000:] if start < 0 else output[max(0, start - 200):start + 4000]


@contextmanager
def launch(command, settings, name, properties=()):
    with tempfile.TemporaryDirectory() as temporary:
        directory = Path(temporary)
        port, ssl_port = free_port(), free_port()
        external = directory / "config"
        external.mkdir()
        (external / "application.yaml").write_text("coverage:\n  external: external\n  external-profile: external\n"
                                                   "  tags: [one, two]\n")
        (external / "application-cloud.yaml").write_text("coverage:\n  external-profile: external-profile\n")
        env = dict(os.environ, SERVER_PORT=str(port), SERVER_SSL_PORT=str(ssl_port), LOG_DIR=str(directory / "logs"),
                   KATALYST_PROFILE="cloud", KATALYST_CONFIG_DIR=str(external), COVERAGE_VARIABLE="variable",
                   XDG_STATE_HOME=str(directory / "state"), **settings)
        env.pop("CLASSPATH", None)
        path = BUILD / f"{name}.log"
        # An image takes system properties as arguments, a JVM takes them from its environment.
        options = properties if "-native-" in name else ()
        if properties and not options:
            env["JAVA_TOOL_OPTIONS"] = " ".join(properties)
        with path.open("w") as output:
            process = subprocess.Popen([*command, *options, "-P:coverage.command-line=command=line"], env=env,
                                       cwd=directory, stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT)
        try:
            yield App(process, port, ssl_port, directory, path)
        except BaseException:
            print(f"--- {path}\n{problem(path.read_text())}", file=sys.stderr)
            raise
        finally:
            if process.poll() is None:
                process.kill()
                process.wait()
        output = path.read_text()
        assert "SLF4J(E)" not in output and "No SLF4J providers" not in output, (path, output[:1500])
        assert "Application startup complete: ready for traffic" in output, (path, output[-1500:])
        assert "RegistrationError" not in output, f"{path}\n{problem(output)}"


# --- checks ----------------------------------------------------------------------------------------

ITEM = dict(id=1, mood="loud")
WIRE = {
    "class": ITEM,
    "generic": dict(items=[ITEM], next=2),
    "nested-generic": dict(items=[dict(first="CALM", second=dict(items=[1, None], next=None))], next=None),
    "list": [ITEM],
    "map": dict(a=[ITEM]),
    "set": ["CALM", "loud"],
    "array": [ITEM],
    "pair": dict(first=ITEM, second=4),
    "sealed": dict(type="circle", radius=2.5),
    "sealed-list": [dict(type="circle", radius=2.5), dict(type="nothing")],
    "sealed-leaf": dict(radius=2.5),
    "open": dict(type="dog", name="rex", good=False),
    "interface": dict(job=dict(type="cook", dish="soup"), pet=dict(type="dog", name="rex", good=True)),
    "named-companion": dict(value="v"),
    "object": {},
    "enum": "loud",
    "contextual": dict(id="00000000-0000-0000-0000-000000000001", wait="PT1M30S", code="c", hex="ff"),
}


def check_json(app, _):
    for name, value in WIRE.items():
        status, body = app.request(f"json/{name}", value)
        assert (status, json.loads(body or "null")) == (200, value), (name, status, body)
    assert app.request("json/class", dict(id="x"))[0] == 400
    ws = WebSocket(app.port, "/ws/json")
    for name in ("sealed", "generic", "interface", "contextual", "named-companion"):
        ws.send(json.dumps(WIRE[name]))
        received = json.loads(ws.receive())
        assert received == WIRE[name], (name, received)
    ws.close()


def check_jwt(app, keys):
    before = keys.requests
    for scheme, remote in (("shared-secret", False), ("remote-keys", True)):
        path = f"claims/{scheme}"
        claims = json.loads(app.get(path, token=keys.token(remote)))
        assert claims == dict(subject="ann", level=3, big=1 << 40, admin=True, ratio=0.5, roles=["a", "b"],
                              expires=True, nested=dict(team="core")), claims
        token = keys.token(remote)
        for bad in (None, token[:-8] + "AAAAAAAA", keys.token(remote, iss2="x").replace(".", ".x", 1), keys.token(not remote)):
            assert app.request(path, token=bad)[0] == 401, (scheme, bad)
    assert keys.requests > before


COLUMNS = dict(
    c_byte="1", c_ubyte="200", c_short="2", c_ushort="60000", c_int="3", c_uint="4000000000", c_long="4", c_ulong="5",
    c_float="1.5", c_double="2.5", c_decimal="12.345", c_char="x", c_code="abcd", c_varchar="name", c_text="text",
    c_medium="medium", c_large="large", c_binary="[1, 2]", c_sized="[3, 4]",
    c_uuid="00000000-0000-0000-0000-000000000001", c_java_uuid="00000000-0000-0000-0000-000000000002", c_bool="true",
    c_enum="LOUD", c_enum_name="LOUD", c_enum_native="LOUD", c_date="2026-01-02", c_datetime="2026-01-02T03:04:05.123456",
    c_time="03:04:05", c_timestamp="2026-01-02T03:04:05.123456Z", c_offset="2026-01-02T03:04:05.123456Z",
    c_duration="PT1M30S", c_array="[1, 2]", c_money="Money(cents=1999)", c_label="Code(text=label)",
)


def check_columns(app, _):
    result = json.loads(app.get("columns"))
    expected = dict(COLUMNS, **{f"{prefix}{name}": value for name, value in COLUMNS.items() for prefix in "ro"},
                    id="1", c_blob="[9]", c_json="Page(items=[Item(id=7, mood=CALM)], next=null)", c_texts="[a, b]",
                    c_jsonb="Item(id=1, mood=LOUD)", c_grid="[[1, 2], [3, 4]]", c_uuids="[00000000-0000-0000-0000-000000000000]", c_null="null")
    assert result == expected, {key: (result.get(key), expected.get(key)) for key in {*result, *expected}
                                if result.get(key) != expected.get(key)}


def check_driver_types(app, _):
    result = json.loads(app.get("driver-types"))
    assert result == {
        "point(1, 2)": "PGpoint (1.0,2.0)", "interval '1 day 2 hours'": "PGInterval 1 days 2 hours",
        "int4range(1, 5)": "PGobject [1,5)", "'(1,2),(3,4)'::box": "PGbox (3.0,4.0),(1.0,2.0)", "'12.5'::money": "Double 12.5",
        "'{\"a\":1}'::jsonb": 'PGobject {"a": 1}', "'192.168.0.1'::inet": "PGobject 192.168.0.1",
        "ARRAY[1.5, 2.5]::numeric[]": "[1.5, 2.5]", "now() > '2020-01-01'": "Boolean true", "'<a/>'::xml": "<a/>",
        "'a b'::tsvector": "PGobject 'a' 'b'", "B'101'::bit(3)": "PGobject 101", "'{one,two}'::text[]": "[one, two]",
        "current_date > '2020-01-01'": "Boolean true", "12::oid": "Long 12",
    }, result
    arrays = json.loads(app.get("driver-arrays"))
    names = dict(oid="Long", int8="Long", int4="Integer", int2="Short", float8="Double", float4="Float", bool="Boolean", text="String",
                 bytea="byte[]", numeric="BigDecimal", date="Date", time="Time", timestamptz="Timestamp", uuid="UUID")
    assert arrays == {key: [name + "[]" * depth for depth in (1, 2, 3)] for key, name in names.items()}, arrays


def check_data(app, _):
    version = app.get(f"accounts/{uuid.uuid4().hex}@x")
    entities = json.loads(app.get("entities"))
    assert entities == ["first studio null []", "second studio first [space]", "2 films", "broken true"], entities
    assert json.loads(app.get("events")) == ["ordered", "billed"]
    print(f"    {version}")


def check_locale(app, _):
    # Prove the process picked up the host locale and the image lacks that language.
    locale = app.get("locale")
    assert locale == "de-DE bundled=false", locale
    version = app.get(f"accounts/{uuid.uuid4().hex}@x")
    assert version.startswith("PostgreSQL "), version


def check_config(app, _):
    values = json.loads(app.get("config"))
    assert values == ["packaged", "profile", "external", "external-profile", "command=line", "variable", "one", "two"], values


def check_logging(app, _):
    app.get("log")
    time.sleep(0.5)
    logs = app.directory / "logs"
    plain = (logs / "plain.log").read_text()
    assert plain.startswith("WARN r1 warn! a notice 1\n") and "RuntimeException: cause" in plain, plain
    assert (logs / "custom.log").read_text() == "a warning 1\n"
    record = json.loads((logs / "rolling.log").read_text().splitlines()[0])
    assert record["level"] == "WARN" and record["throwable"]["cause"]["message"] == "cause", record


def check_protocols(app, engine):
    def protocol(url, *flags):
        return tool("curl", "-sSk", "--max-time", "10", "-w", " %{http_version}", *flags, f"{url}/protocol") \
            .decode().replace("HTTP/2.0", "HTTP/2")

    plain, tls = f"http://localhost:{app.port}", f"https://localhost:{app.ssl_port}"
    http = protocol(plain, "--http1.1")
    assert http == "HTTP/1.1 1.1", http
    if engine == "cio":
        print("    HTTP/1.1 only (CIO has no HTTPS or HTTP/2)")
        return
    results = [protocol(tls, "--http1.1"), protocol(tls, "--http2"), protocol(plain, "--http2-prior-knowledge")]
    assert results == ["HTTP/1.1 1.1", "HTTP/2 2", "HTTP/2 2"], results


def check_transport(app, expected):
    assert app.get("transport") == expected, app.get("transport")


def telemetry(app):
    run, = (app.directory / "state/katalyst/run").glob("*.json")
    return json.loads(run.read_text())


def check_telemetry(app, _):
    run = telemetry(app)
    port, token = run["telemetryPort"], run["wsToken"]
    with urlopen(f"http://127.0.0.1:{port}/snapshot?token={token}", timeout=10) as response:
        snapshot = json.load(response)
    stream = WebSocket(port, f"/stream?token={token}")
    frame = json.loads(stream.receive())
    assert frame.keys() == snapshot.keys() and len(json.dumps(snapshot)) > 1000, snapshot
    stream.close()


def stop_by_signal(app):
    """A request that is already running must finish after SIGTERM."""
    answer = []
    thread = threading.Thread(target=lambda: answer.append(app.request("slow")))
    thread.start()
    time.sleep(0.3)
    app.process.send_signal(signal.SIGTERM)
    thread.join()
    assert answer == [(200, "finished")], answer
    app.wait_exit()


def stop_by_telemetry(app):
    run = telemetry(app)
    with urlopen(Request(f"http://127.0.0.1:{run['telemetryPort']}/shutdown?token={run['wsToken']}", method="POST"),
                 timeout=10) as response:
        assert response.status == 202
    app.wait_exit()


def inspector(command, settings, name):
    """Runs the application on a pseudo terminal, where the embedded inspector takes the screen."""
    with tempfile.TemporaryDirectory() as temporary:
        pid, terminal = pty.fork()
        if pid == 0:
            try:
                os.chdir(temporary)
                os.execve(command[0], [str(part) for part in command], dict(
                    os.environ, TERM="xterm-256color", SERVER_PORT=str(free_port()), SERVER_SSL_PORT=str(free_port()),
                    LOG_DIR=temporary, KATALYST_PROFILE="cloud", XDG_STATE_HOME=temporary, **settings))
            finally:
                os._exit(127)
        fcntl.ioctl(terminal, termios.TIOCSWINSZ, struct.pack("HHHH", 40, 120, 0, 0))
        screen, status = b"", None
        deadline, interrupts = time.monotonic() + 40, []
        while time.monotonic() < deadline:
            if select.select([terminal], [], [], 0.1)[0]:
                try:
                    screen += os.read(terminal, 65536)
                except OSError:
                    pass
            text = re.sub(rb"\x1b\[[0-9;?]*[A-Za-z]", b"", screen)
            # The dashboard shows the bound telemetry once the application is up.
            now = time.monotonic()
            if b"READY" in text.upper() and len(interrupts) < 2 and (not interrupts or now - interrupts[-1] > 0.3):
                interrupts.append(now)
                if len(interrupts) == 1:
                    time.sleep(1)
                os.write(terminal, b"\x03")
            done, result = os.waitpid(pid, os.WNOHANG)
            if done:
                status = os.waitstatus_to_exitcode(result)
                break
        else:
            os.kill(pid, signal.SIGKILL)
            os.waitpid(pid, 0)
        os.close(terminal)
        (BUILD / f"{name}.log").write_bytes(screen)
        assert interrupts and status in (0, 130), (status, problem(screen.decode(errors="replace")))
        assert b"RegistrationError" not in screen
        assert b"SLF4J(E)" not in screen and b"No SLF4J providers" not in screen, screen[:1500]


# --- databases ------------------------------------------------------------------------------------

@contextmanager
def postgres():
    url = os.environ["DB_URL"]
    schema = "native_coverage_" + uuid.uuid4().hex

    def sql(statement):
        tool("psql", "-Xq", "-v", "ON_ERROR_STOP=1", "-U", os.environ["DB_USERNAME"], url.removeprefix("jdbc:"),
             "-c", statement, env=dict(os.environ, PGPASSWORD=os.environ.get("DB_PASSWORD", "")))

    sql(f"CREATE SCHEMA {schema}")
    try:
        yield dict(DB_DRIVER="org.postgresql.Driver", DB_URL=f"{url}{'&' if '?' in url else '?'}currentSchema={schema}")
    finally:
        sql(f"DROP SCHEMA {schema} CASCADE")


@contextmanager
def tls_postgres(directory):
    """A server that only accepts TLS with SCRAM, and a client that verifies the server certificate."""
    name = "kat-native-tls-" + uuid.uuid4().hex[:8]
    key, certificate = directory / "server.key", directory / "server.crt"
    tool("openssl", "req", "-new", "-x509", "-nodes", "-days", "2", "-subj", "/CN=localhost", "-addext",
         "subjectAltName=DNS:localhost", "-keyout", key, "-out", certificate)
    setup = ("cp /tls/server.* /var/lib/postgresql/ && chown postgres /var/lib/postgresql/server.* && "
             "chmod 600 /var/lib/postgresql/server.key && "
             "printf 'local all all trust\\nhostssl all all all scram-sha-256\\n' > /var/lib/postgresql/hba.conf && "
             "exec docker-entrypoint.sh postgres -c ssl=on -c ssl_cert_file=/var/lib/postgresql/server.crt "
             "-c ssl_key_file=/var/lib/postgresql/server.key -c hba_file=/var/lib/postgresql/hba.conf")
    key.chmod(0o644)
    tool("docker", "create", "--name", name, "-e", "POSTGRES_PASSWORD=secret", "-p", "127.0.0.1::5432",
         "--entrypoint", "sh", "postgres:17-alpine", "-c", setup)
    try:
        tool("docker", "cp", str(directory) + "/.", f"{name}:/tls")
        tool("docker", "start", name)
        port = tool("docker", "port", name, "5432").decode().strip().rsplit(":", 1)[1]
        for _ in range(100):
            if subprocess.run(["docker", "exec", name, "pg_isready", "-h", "127.0.0.1"], capture_output=True).returncode == 0:
                break
            time.sleep(0.2)
        yield dict(DB_DRIVER="org.postgresql.Driver", DB_USERNAME="postgres", DB_PASSWORD="secret", DB_URL=
                   f"jdbc:postgresql://localhost:{port}/postgres?sslmode=verify-full&channelBinding=require"
                   f"&sslrootcert={certificate}")
    finally:
        tool("docker", "rm", "-f", "-v", name)


def mysql_family(variable, driver):
    url = os.environ.get(variable)
    if not url:
        return None
    return dict(DB_DRIVER=driver, DB_URL=url, DB_USERNAME=os.environ.get("MYSQL_USERNAME", "root"),
                DB_PASSWORD=os.environ.get("MYSQL_PASSWORD", ""))


def main():
    if not __debug__:
        sys.exit("Run this harness with Python assertions enabled")
    options = argparse.ArgumentParser()
    options.add_argument("--engine", choices=("netty", "cio", "jetty"), default="netty")
    options.add_argument("--only", action="append")
    options.add_argument("--scenario", action="append")
    options.add_argument("--check", action="append", help="run only these checks, for example json")
    options.add_argument("--warn", action="store_true", help="log every missing registration instead of stopping at the first")
    options = options.parse_args()
    image = [BUILD / f"native/nativeCompile/coverage-{options.engine}",
             f"-XX:MissingRegistrationReportingMode={'Warn' if options.warn else 'Exit'}"]
    targets = dict(
        jvm=[BUILD / "install/app/bin/app"],
        native=[*image, "-Duser.language=en", "-Duser.country=US"],
        jar=[Path(os.environ["JAVA_HOME"]) / "bin/java", "-jar", BUILD / "libs/app-all.jar"],
    )
    failures = []
    with tempfile.TemporaryDirectory() as temporary:
        directory = Path(temporary)
        keys = Keys(directory)
        store = directory / "keystore.p12"
        tool(Path(os.environ["JAVA_HOME"]) / "bin/keytool", "-genkeypair", "-alias", "coverage", "-keyalg", "RSA", "-dname",
             "CN=localhost", "-storetype", "PKCS12", "-keystore", store, "-storepass", "coverage", "-keypass", "coverage")
        common = dict(JWKS_URL=keys.url, KEY_STORE=str(store))
        (directory / "tls").mkdir()

        def scenario(target, name, settings, checks, stop, properties=()):
            if options.scenario and name not in options.scenario:
                return
            command = targets[target]
            if name == "locale":
                command = image  # Let the host choose the locale, keeping registration reporting on.
                settings = dict(settings, LANG="de_DE.UTF-8", LC_ALL="de_DE.UTF-8")
            with launch(command, {**settings, **common}, f"{options.engine}-{target}-{name}", properties) as app:
                app.wait_ready()
                for check, argument in checks:
                    if options.check and check.__name__[6:] not in options.check:
                        continue
                    try:
                        check(app, argument)
                        print(f"{options.engine} {target} {name} {check.__name__[6:]} ok", flush=True)
                    except Exception as error:
                        failures.append((target, name, check.__name__))
                        print(f"{options.engine} {target} {name} {check.__name__[6:]} FAILED "
                              f"{type(error).__name__} {str(error)[:1500]}", flush=True)
                        if app.process.poll() is not None:
                            raise
                stop(app)
                print(f"{options.engine} {target} {name} {stop.__name__} ok", flush=True)

        def attempt(target, name, database, checks, stop, properties=()):
            try:
                with database as settings:
                    scenario(target, name, settings, checks, stop, properties)
            except Exception as error:
                failures.append((target, name, "run"))
                print(f"{options.engine} {target} {name} FAILED {type(error).__name__} {str(error)[:1500]}", flush=True)

        @contextmanager
        def running(settings):
            yield settings

        transport = "nio" if options.engine != "netty" else "kqueue" if sys.platform == "darwin" else "epoll"
        for target in options.only or ["jvm", "native"]:
            full = [(check_json, None), (check_jwt, keys), (check_columns, None), (check_driver_types, None),
                    (check_data, None), (check_config, None), (check_logging, None), (check_telemetry, None)]
            attempt(target, "postgres", postgres(), full + [(check_protocols, options.engine), (check_transport, transport)],
                    stop_by_signal)
            if target == "native" and options.engine == "jetty":
                attempt(target, "locale", postgres(), [(check_locale, None)], stop_by_signal)
            for name, driver in (("mysql", "com.mysql.cj.jdbc.Driver"), ("mariadb", "org.mariadb.jdbc.Driver")):
                settings = mysql_family(f"{name.upper()}_URL", driver)
                if settings:
                    # Also the plain Java transport, which every platform without Netty's native library uses.
                    attempt(target, name, running(settings), [(check_data, None), (check_transport, "nio")],
                            stop_by_telemetry, ["-Dio.netty.transport.noNative=true"])
                else:
                    print(f"{options.engine} {target} {name} NOT RUN, set {name.upper()}_URL")

            def check_connection(app, _):
                result = app.get("connection")
                assert re.fullmatch(r"(t|true) TLSv1\.[23] postgres", result), result

            attempt(target, "tls", tls_postgres(directory / "tls"), [(check_connection, None), (check_data, None)],
                    stop_by_signal)
            if not options.scenario or "inspector" in options.scenario:
                try:
                    with postgres() as settings:
                        inspector(targets[target], {**settings, **common}, f"{options.engine}-{target}-inspector")
                    print(f"{options.engine} {target} inspector ok", flush=True)
                except Exception as error:
                    failures.append((target, "inspector", "run"))
                    print(f"{options.engine} {target} inspector FAILED {type(error).__name__} {str(error)[-3000:]}", flush=True)
    if failures:
        sys.exit(f"Failed: {failures}")


if __name__ == "__main__":
    main()
