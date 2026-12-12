"""Linux containers, cold-start instrumentation and memory snapshots."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import time
import uuid

HERE = Path(__file__).resolve().parent
BUILD = HERE / "build"
GRAAL = "container-registry.oracle.com/graalvm/native-image:25"
JDK = "eclipse-temurin:25.0.1_8-jdk-noble"
PG = "postgres:17.7-alpine"
K6 = "grafana/k6:1.4.2"
BUDGET = 768  # MiB shared across all app containers
POOL = 10
APP_CPUS, PG_CPUS, LOAD_CPUS = "0-1", "2-4", "5-8"
LABEL = "kat-bench.run"


def docker(*args, timeout=90):
    result = subprocess.run(["docker", *args], text=True, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT if args[0] == "logs" else subprocess.PIPE, timeout=timeout)
    if result.returncode:
        raise RuntimeError(f"docker {args[0]} failed ({result.returncode})\n"
                           f"{result.stdout[-3000:]}\n{(result.stderr or '')[-3000:]}")
    return result.stdout.strip()


def inputs():
    m2 = Path(os.environ["NATIVE_M2"]).resolve()
    artifacts = m2 / "io/github/darkryh/katalyst"
    if not artifacts.is_dir() or m2 == (Path.home() / ".m2/repository").resolve():
        raise ValueError("NATIVE_M2 must contain the isolated Katalyst build")
    host = docker("info", "--format", "{{.Architecture}} {{.NCPU}} {{.MemTotal}} {{.CgroupVersion}}").split()
    if int(host[1]) < 9 or int(host[2]) < 7 * 1024**3 or host[3] != "2":
        raise RuntimeError("need at least 9 Linux CPUs, 7 GiB and cgroup v2 with memory.peak")
    images = {}
    for image in (GRAAL, JDK, PG, K6):
        if not docker("image", "ls", "-q", image):
            docker("pull", image, timeout=600)
        images[image] = docker("image", "inspect", "--format", "{{.Id}}", image)
    digest = hashlib.sha256()
    for base, files in [(HERE, [*HERE.glob("*.kts"), *HERE.glob("*.sh"), HERE / "run.py", HERE / "lab.py",
                                HERE / "load.js", *HERE.glob("src/**/*")]),
                        (HERE.parent.parent, [HERE.parent.parent / "gradle/wrapper/gradle-wrapper.properties"]),
                        (artifacts, [*artifacts.rglob("*.jar"), *artifacts.rglob("*.pom"), *artifacts.rglob("*.module")])]:
        for file in sorted(files):
            if file.is_file():
                digest.update(str(file.relative_to(base)).encode())
                digest.update(file.read_bytes())
    return dict(host=host, images=images, source=digest.hexdigest(), cpus=[APP_CPUS, PG_CPUS, LOAD_CPUS],
                memory_mib=BUDGET, connections=POOL)


class Lab:
    def __init__(self, out, images):
        self.out, self.images = out, images
        self.name = "kat-bench-" + uuid.uuid4().hex[:12]
        self.label = f"{LABEL}={self.name}"
        self.pg = self.name + "-pg"

    def run(self, name, image, flags, *args, timeout=90):
        return docker("run", "--name", self.name + "-" + name, "--label", self.label,
                      *flags, self.images[image], *args, timeout=timeout)

    def close(self):
        # Even a timeout can leave a container behind. Match only this invocation's random label.
        for tool, remove in [("container", ["rm", "-fv"]), ("network", ["network", "rm"]),
                             ("volume", ["volume", "rm"])]:
            ids = docker(tool, "ls", "-q", "--filter", "label=" + self.label,
                         *(["-a"] if tool == "container" else [])).split()
            if ids:
                docker(*remove, *ids)

    def build(self, engine, native):
        target = self.out / engine
        if (target / "done").exists():
            return
        if native and docker("ps", "-q"):
            raise RuntimeError("Native compilation needs an idle Docker VM. Other containers are running.")
        target.mkdir(parents=True, exist_ok=True)
        flags = ["--rm", "--entrypoint", "bash", "-v", f"{HERE}:/input:ro",
                 "-v", f"{HERE.parent.parent}:/wrapper:ro", "-v", f"{target}:/out",
                 "-v", f"{Path(os.environ['NATIVE_M2']).resolve()}:/m2:ro"]
        cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches"
        if cache.is_dir():
            flags += ["-v", f"{cache}:/cache:ro", "-e", "GRADLE_RO_DEP_CACHE=/cache"]
        print(f"Building {engine} in Linux", flush=True)
        self.run("build", GRAAL, flags, "/input/build.sh", engine, "native" if native else "jvm", timeout=2400)
        (target / "done").touch()

    def sql(self, sql):
        return docker("exec", self.pg, "psql", "-XAtq", "-U", "postgres", "-v", "ON_ERROR_STOP=1", "-c", sql)

    def start(self):
        docker("network", "create", "--internal", "--label", self.label, self.name)
        docker("volume", "create", "--label", self.label, self.name)
        self.run("pg", PG, ["-d", "--cpuset-cpus", PG_CPUS, "--network", self.name, "--network-alias", "pg",
                            "-v", self.name + ":/var/lib/postgresql/data", "-e", "POSTGRES_PASSWORD=bench"],
                 "postgres", "-c", "log_connections=on", "-c", "log_line_prefix=%n %p ")
        for _ in range(120):
            if docker("exec", self.pg, "sh", "-c", "pg_isready -h 127.0.0.1 -U postgres || true").endswith("accepting connections"):
                break
            time.sleep(.25)
        else:
            raise RuntimeError(docker("logs", "--tail", "30", self.pg))
        self.sql("CREATE DATABASE trusted")
        docker("exec", self.pg, "sh", "-ec",
               """sed -i '1i host trusted postgres all trust' "$PGDATA/pg_hba.conf" """)
        self.sql("SELECT pg_reload_conf()")

    def app(self, engine, variant, action, n=1, i=0, schema="public", trust=False):
        pool = POOL // n + (i < POOL % n)
        db = "trusted" if trust else "postgres"
        url = f"jdbc:postgresql://pg:5432/{db}?currentSchema={schema}&sslmode=disable"
        if action == "cold":
            url += "&options=-c%20log_min_duration_statement%3D0"
        flags = ["--network", self.name, "--cpuset-cpus", APP_CPUS, "--entrypoint", "bash",
                 "-e", f"POOL={pool}", "-e", "DB_URL=" + url, "-v", f"{HERE}/launch.sh:/launch:ro",
                 "-v", f"{self.out / engine}:/app" + ("" if variant == "train" else ":ro")]
        if variant != "train":
            limit = str(BUDGET * 1024**2 // n)
            flags += ["--memory", limit, "--memory-swap", limit]
        if action == "serve":
            flags += ["-d", "--network-alias", f"app{i}"]
        else:
            flags += ["--rm"]
        return self.run(f"app{i}", JDK, flags, "/launch", variant, action, timeout=180)

    def cold(self, engine, variant, case):
        schema = "public"
        if case == "empty":
            self.sql("DROP SCHEMA IF EXISTS fresh CASCADE; CREATE SCHEMA fresh")
            schema = "fresh"
        start = time.monotonic()
        log = self.app(engine, variant, "cold", schema=schema, trust=case == "trust")
        wall = time.monotonic() - start
        pg = docker("logs", "--tail", "500", self.pg)
        return phases(log, pg, case, wall)


def phases(log, pg, case, wall):
    start = float(re.search(r"^BEGIN (\S+)", log, re.M)[1]) * 1000
    first = re.search(r"^FIRST (\S+) (.+) (\S+)$", log, re.M)
    if not first or json.loads(first[2]) != {"id": 42, "name": "item-42"}:
        raise ValueError("bad first response: " + log[-500:])
    end = float(first[1]) * 1000
    def stamp(text):
        for line in log.splitlines():
            if text in line:
                return datetime.fromisoformat(line.split()[0]).replace(tzinfo=timezone.utc).timestamp() * 1000
        raise ValueError("missing startup marker: " + text)

    stamp("Starting migration" if case == "empty" else "No pending migrations")
    ready = stamp("Application startup complete")
    # PostgreSQL %n = Unix time with millisecond precision. Match authentication and lock by backend PID.
    lines = [(float(t) * 1000, pid, msg) for t, pid, msg in re.findall(r"^(\d+\.\d+) (\d+) (.*)", pg, re.M)
             if start <= float(t) * 1000 <= end]
    def event(text, pid=None):
        for t, p, msg in lines:
            if text in msg and (pid is None or p == pid):
                return t, p
        raise ValueError(f"missing PostgreSQL event {text}: {lines[-4:]}")
    auth, pid = event("connection authorized:")
    event("method=trust" if case == "trust" else "method=scram-sha-256", pid)
    def statement(function):
        return next((t, p, float(re.search(r"duration: ([\d.]+) ms", msg)[1])) for t, p, msg in lines
                    if function in msg and ("execute " in msg or "statement:" in msg))
    lock, locker, wait = statement("pg_advisory_lock(")
    unlock, release_pid, _ = statement("pg_advisory_unlock(")
    if locker != release_pid:
        raise ValueError("lock backend changed")
    before, resolved, connected = map(float, re.search(r"^NETWORK (.*)$", log, re.M)[1].split())
    return dict(total=end-start, docker_wall=wall*1000, pool=stamp("Start completed.")-stamp("pool - Starting"),
                auth=auth-event("connection received:", pid)[0],
                lock_auth=event("connection authorized:", locker)[0]-event("connection received:", locker)[0],
                lock_setup=lock-stamp("Running 1 migration"), lock_sql=wait, migrations=unlock-lock,
                schema=stamp("Database schema policy")-stamp("Applying schema policy"),
                scheduler=stamp("Scheduler initialization completed")-stamp("Scheduler runtime-ready"),
                readiness=ready-stamp("Starting runtime-ready"), ready=ready-start,
                dns=(resolved-before)*1000, tcp=(connected-resolved)*1000,
                first_http=end-float(first[3])*1000, after_ready=end-ready)


def parallel(fn, items):
    with ThreadPoolExecutor(max_workers=POOL) as workers:
        return list(workers.map(fn, items))


def memory(apps):
    def read(app):
        out = docker("exec", app, "bash", "-ec", """
            cd /sys/fs/cgroup
            echo "current $(<memory.current)"
            echo "peak $(<memory.peak)"
            cat memory.stat memory.events
        """)
        stats = dict(line.split() for line in out.splitlines())
        return {key: int(stats[key]) for key in ("current", "peak", "anon", "file", "oom_kill")}
    samples = parallel(read, apps)
    return dict(instances=samples, total={key: sum(s[key] for s in samples) for key in samples[0]})


def load(lab, count, seconds, rate, check=False):
    output = lab.run("load", K6, ["--rm", "--network", lab.name, "--cpuset-cpus", LOAD_CPUS,
                                  "-v", f"{HERE}/load.js:/load.js:ro", "-e", f"APPS={count}",
                                  "-e", f"SECONDS_IN_RUN={seconds}", "-e", f"RATE={rate}",
                                  "-e", "CHECK=" + ("yes" if check else "no")],
                     "run", "--quiet", "--no-usage-report", "/load.js", timeout=seconds+40)
    try:
        sample = json.loads(output)
    except ValueError as error:
        raise RuntimeError(f"invalid k6 summary: {output[-1000:]}") from error
    sample["errors"] = sample["network"] + sample["non2xx"] + sample["dropped"]
    if rate:
        sample["missing"] = max(0, seconds * rate - sample["count"] - sample["dropped"])
        sample["errors"] += sample["missing"]
    return sample


def group(lab, engine, variant, n, seconds):
    """Fail hard on a broken tool or application. Only observed capacity failures permit a smaller group."""
    apps = []
    result = dict(n=n, ok=False)
    try:
        lab.sql("TRUNCATE writes")
        def start(i):
            app = lab.app(engine, variant, "serve", n, i)
            apps.append(app)
            return app
        ordered = parallel(start, range(n))
        deadline = time.monotonic() + 50
        while True:
            states = json.loads(docker("inspect", *ordered))
            if not all(c["State"]["Running"] for c in states):
                raise RuntimeError("application exited during startup")
            ready = all("Application startup complete" in log for log in
                        parallel(lambda c: docker("logs", "--tail", "15", c), ordered))
            if ready and lab.sql("SELECT count(*) FROM pg_stat_activity WHERE application_name='PostgreSQL JDBC Driver'") == str(POOL):
                break
            if time.monotonic() > deadline:
                raise RuntimeError("timeout waiting for readiness and all PostgreSQL connections")
            time.sleep(.25)
        time.sleep(1)
        result["idle"] = memory(ordered)
        warm, closed, fixed = seconds
        result["warm"] = load(lab, n, warm, 0, check=True)
        if result["warm"]["errors"]:
            result["reason"] = "warmup errors"
            return result
        with ThreadPoolExecutor(max_workers=1) as worker:
            for mode, duration, rate in [("closed", closed, 0), ("fixed", fixed, 1000)]:
                future = worker.submit(load, lab, n, duration, rate)
                time.sleep(duration * .7)
                result[mode + "_memory"] = memory(ordered)
                if future.done():
                    raise RuntimeError(f"{mode} ended before memory sampling: {future.result()}")
                result[mode] = future.result()
        result["end"] = memory(ordered)
        if result["end"]["total"]["oom_kill"]:
            result["reason"] = "OOM"
        elif result["closed"]["errors"] or result["fixed"]["errors"]:
            result["reason"] = "request errors or dropped arrivals"
        else:
            result["ok"] = True
    except RuntimeError as error:
        if not apps:
            raise
        logs = [docker("logs", "--tail", "30", c) for c in apps]
        oom = any(c["State"]["OOMKilled"] for c in json.loads(docker("inspect", *apps)))
        if not oom and not any("OutOfMemoryError" in text for text in logs):
            raise RuntimeError(f"{error}\n" + "\n".join(logs)[-2500:]) from error
        result["reason"] = "OOM"
    finally:
        if apps:
            docker("rm", "-fv", *apps)
    return result
