"""Density controls and paired trials against an existing Linux build."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import fcntl
import hashlib
import json
from pathlib import Path
import random
import signal
from statistics import median
import sys
import tempfile
import time

import lab

from lab import busy

def heartbeat(path):
    """Optional external exact-name monitor for sandboxed clients. Consume even transient busy states."""
    offset, previous, active = 0, None, False

    def check():
        nonlocal offset, previous, active
        with path.open() as stream:
            stream.seek(offset)
            lines = stream.readlines()
            offset = stream.tell()
        if previous is None:
            lines = lines[-1:]
        interrupted = False
        for line in lines:
            stamp, state = line.split()
            stamp = int(stamp)
            if state not in ("busy", "idle") or (previous and not 0 <= stamp - previous <= 2):
                raise RuntimeError("invalid or interrupted process monitor")
            previous = stamp
            active = state == "busy"
            interrupted |= active
        if previous is None or not 0 <= time.time() - previous <= 2.5:
            raise RuntimeError("stale process monitor")
        return interrupted or active
    return check


def cases(test, n):
    if test == "warmup":
        return [(4, 10, "mix"), (4, 10, "long")]
    if test == "generator":
        return [(1, 10, "json"), (1, 10, "json-light")]
    if test == "sweep":
        counts = (1, 2, 5, 10) if n == 10 else (1, 2, 4)
        return ([(i, 10, mode) for i in counts for mode in ("mix", "json")]
                + [(i, 20, "mix") for i in counts] + [(min(5, n), 5, "mix"), (n, 10, "sticky")])
    return [(n, 10, "mix"), (n, 20, "mix") if test == "pool" else (n, 10, test)]


def order(items, rep):
    rows = list(items)
    random.Random(rep // 2).shuffle(rows)
    return rows[::-1] if rep % 2 else rows


def save(path, row):
    with path.open("a") as stream:
        print(json.dumps(row, separators=(",", ":")), file=stream)


def resume(path, metadata):
    if not path.is_file():
        save(path, metadata)
        return []
    with path.open("rb+") as stream:
        if json.loads(stream.readline()) != metadata:
            raise ValueError("checkpoint inputs changed, use a new file")
        rows = []
        while line := stream.readline():
            if not line.endswith(b"\n"):
                # Preserve a torn final write separately before appending again.
                with path.with_suffix(".partial").open("ab") as partial:
                    partial.write(line + b"\n")
                stream.truncate(stream.tell() - len(line))
                break
            row = json.loads(line)
            if "ok" in row and not row.get("discarded") and "fatal" not in row:
                rows.append(row)
        return rows


def passes(a, b, single):
    if min(len(a), len(b)) < 5 or not all(x["ok"] for x in a + b):
        return False
    base, candidate = ([x["closed"]["rps"] for x in rows] for rows in (a, b))
    if single:
        return median(candidate) >= median(base) * .97
    return min(candidate) >= max(base) * 1.03


def launch(mode):
    source = (lab.HERE / "launch.sh").read_text()
    if mode not in ("io4", "io8"):
        return source
    target = 'if [[ ${cmd[0]} == java ]]'
    if source.count(target) != 1:
        raise ValueError("launch.sh changed")
    return source.replace(target, f'cmd+=(-Dkotlinx.coroutines.io.parallelism={mode[2:]})\n' + target)


def script(mode):
    if mode == "json-light":
        return script("json").replace("maxRedirects: 0,", "maxRedirects: 0, discardResponseBodies: __ENV.CHECK !== 'yes',")
    source = (lab.HERE / "load.js").read_text()
    if mode == "json":
        old, new = ", 'id', 'page', 'write'", ""
    elif mode == "sticky":
        old = "const r = request(index % n, routes[route]);"
        new = "const r = request(rate ? index % n : (__VU - 1) % n, routes[route]);"
    else:
        return source
    if source.count(old) != 1:
        raise ValueError("load.js changed")
    return source.replace(old, new)


# PID 1 is the server (launch uses exec). Account only for threads present at both ends.
PROBE = r"""
cat /sys/fs/cgroup/cpu.stat
awk '/^Name:/ {name=$2} /^Pid:/ {tid=$2} /^voluntary_ctxt_switches:/ {v=$2}
     /^nonvoluntary_ctxt_switches:/ {print "t",tid,name,v,$2}' /proc/1/task/*/status
awk '$2 ~ /:1F90$/ && $4=="01" {n++} END {print "sockets",n+0}' /proc/1/net/tcp*
"""


def parse(text, at):
    snapshot = dict(at=at, tasks={})
    for line in text.splitlines():
        key, *fields = line.split()
        if key == "t":
            tid, name, vol, invol = fields
            snapshot["tasks"][tid] = name, int(vol), int(invol)
        elif key in ("user_usec", "system_usec", "sockets"):
            snapshot[key] = int(fields[0])
    if not snapshot["tasks"] or not {"user_usec", "system_usec", "sockets"} <= snapshot.keys():
        raise ValueError("missing Linux process or cgroup counters")
    return snapshot


def delta(start, end):
    seconds = end["at"] - start["at"]
    before, after = start["tasks"], end["tasks"]
    shared = before.keys() & after.keys()
    result = dict(seconds=seconds, threads=Counter(x[0] for x in after.values()),
                  sockets=end["sockets"], surviving=len(shared))
    for key in ("user", "system"):
        result[key] = (end[key + "_usec"] - start[key + "_usec"]) / 1e6
    for i, key in enumerate(("voluntary", "involuntary"), 1):
        result[key] = sum(after[t][i] - before[t][i] for t in shared)
    result["switches_by_name"] = Counter()
    for tid in shared:
        result["switches_by_name"][after[tid][0]] += sum(after[tid][1:]) - sum(before[tid][1:])
    return result


@contextmanager
def sessions(count):
    # lab.group uses this for both allocation and the live connection check.
    original = lab.POOL
    try:
        lab.POOL = count
        yield
    finally:
        lab.POOL = original


class Trial(lab.Lab):
    yaml = None
    mode = "mix"

    def snapshot(self):
        names = ["pg", "load"] + [f"app{i}" for i in range(self.n)]

        def read(name):
            start = time.monotonic()
            output = lab.docker("exec", self.name + "-" + name, "sh", "-ec", PROBE)
            return parse(output, (start + time.monotonic()) / 2)
        with ThreadPoolExecutor(len(names)) as workers:
            return dict(zip(names, workers.map(read, names)))

    def run(self, name, image, flags, *args, timeout=90):
        if name.startswith("app") and self.mode in ("io4", "io8"):
            flags[flags.index(f"{lab.HERE}/launch.sh:/launch:ro")] = f"{self.directory}/launch:/launch:ro"
        if name.startswith("app") and self.yaml:
            flags += ["-v", f"{self.directory}:/overrides:ro", "-e", "KATALYST_CONFIG_DIR=/overrides"]
            if self.mode == "idle":
                # lab.group waits for POOL open sessions. Keep the original maximum per app.
                flags[flags.index("POOL=1")] = f"POOL={10 // self.n}"
        if image != lab.K6:
            return super().run(name, image, flags, *args, timeout=timeout)
        if self.interrupted:
            raise RuntimeError("interrupted")
        flags[flags.index("-v") + 1] = f"{self.directory}/load.js:/load.js:ro"
        if "RATE=0" not in flags or "CHECK=yes" in flags:
            return super().run(name, image, flags, *args, timeout=timeout)
        with ThreadPoolExecutor(1) as worker:
            load = worker.submit(super().run, name, image, flags, *args, timeout=timeout)
            self.await_load(load)
            deadline = time.monotonic() + self.duration - 2.5
            time.sleep(1)
            first = self.snapshot()
            self.stats["connections"] = int(self.sql(
                "SELECT count(*) FROM pg_stat_activity WHERE application_name='PostgreSQL JDBC Driver'"))
            time.sleep(max(0, deadline - time.monotonic()))
            last = self.snapshot()
            self.stats["cpu"] = {key: delta(first[key], last[key]) for key in first}
            return load.result()

    def measure(self, engine, variant, case, seconds):
        self.n, pool, self.mode = case
        self.stats = {}
        if self.mode == "long":
            seconds = [45, *seconds[1:]]
        self.stats["seconds"] = seconds
        self.duration = seconds[1]
        self.yaml = {
            "jdbc2": f"database:\n  jdbcParallelism: {2 * pool // self.n}",
            "jdbc4": f"database:\n  jdbcParallelism: {4 * pool // self.n}",
            "idle": "database:\n  pool:\n    minIdle: 1",
            "calls": "ktor:\n  deployment:\n    callGroupSize: 2",
            "workers": "ktor:\n  deployment:\n    workerGroupSize: 2",
            "share": "ktor:\n  deployment:\n    shareWorkGroup: true",
        }.get(self.mode)
        idle = self.n if self.mode == "idle" else pool
        with sessions(idle), tempfile.TemporaryDirectory(dir=lab.BUILD) as tmp:
            self.directory = Path(tmp)
            (self.directory / "load.js").write_text(script(self.mode))
            if self.mode in ("io4", "io8"):
                (self.directory / "launch").write_text(launch(self.mode))
            if self.yaml:
                (self.directory / "application.yaml").write_text(self.yaml + "\n")
            return dict(lab.group(self, engine, variant, self.n, seconds), **self.stats)


def describe(row):
    if not row["ok"]:
        return str(row.get("reason")) + " " + str(row.get("fixed", {}).get("errors", ""))
    cpu = row["cpu"]
    apps = [x for key, x in cpu.items() if key.startswith("app")]
    def cores(items):
        return sum((x["user"] + x["system"]) / x["seconds"] for x in items)
    threads = sum(sum(x["threads"].values()) for x in apps)
    sockets = sum(x["sockets"] for x in apps)
    system = sum(x["system"] / x["seconds"] for x in apps)
    switches = sum((x["voluntary"] + x["involuntary"]) / x["seconds"] for x in apps)
    rps = row["closed"]["rps"]
    latency = ", ".join(f"{name} {v['p50']:.2f}/{v['p99']:.2f}" for name, v in row["closed"]["routes"].items())
    return (f"{rps:.0f} rps, cores app/pg/k6 {cores(apps):.2f}/{cores([cpu['pg']]):.2f}/"
            f"{cores([cpu['load']]):.2f}, app system {system:.2f}, {threads} threads, {sockets} sockets, "
            f"{switches/rps:.2f} switches/request, p50/p99 ms {latency}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("test", choices=["sweep", "warmup", "generator", "io4", "io8", "pool", "idle", "sticky", "calls", "workers", "share", "jdbc2", "jdbc4"])
    parser.add_argument("--engine", choices=["netty", "cio"], nargs="+")
    parser.add_argument("--jvm", action="store_true", help="diagnose the default JVM instead of native in sweep")
    parser.add_argument("--watch", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--reps", type=int)
    args = parser.parse_args()
    sweep = args.test in ("sweep", "generator", "warmup")
    if args.test == "warmup":
        args.jvm = True
    args.engine = args.engine or (["netty"] if args.test == "share" else ["netty", "cio"])
    if args.test == "share" and "cio" in args.engine:
        parser.error("shareWorkGroup is Netty only")
    if args.jvm and not sweep:
        parser.error("paired trials already include the JVM guard")
    reps = args.reps if args.reps is not None else (1 if sweep else 5)
    if reps < (1 if sweep else 5):
        parser.error("need at least five pairs for A/B")
    with (lab.BUILD / "lock").open("w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        run(args, sweep, reps)


def run(args, sweep, reps):
    check = heartbeat(args.watch) if args.watch else busy
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    while check():
        time.sleep(1)
    metadata = lab.inputs()
    tag = hashlib.sha256(json.dumps(metadata, sort_keys=True).encode()).hexdigest()[:16]
    out = lab.BUILD / tag
    if not all((out / e / "bench").exists() for e in args.engine):
        sys.exit(f"missing cached build {tag}, run the full harness first")
    seconds = [4, 8, 4] if sweep else [12, 15, 8]
    print("App, PostgreSQL, k6 CPU sets", metadata["cpus"], flush=True)
    previous = resume(args.output, dict(inputs=metadata, seconds=seconds, test=args.test,
                                        reps=reps, engines=args.engine, jvm=args.jvm))
    trial = Trial(out, metadata["images"])
    variants = ["default" if args.jvm else "native"] if sweep else ["native", "default"]
    failed = 0
    decisions = []
    try:
        trial.start()
        lab.guarded(trial, lambda: trial.app(args.engine[0], "native", "prime"), check)
        history = trial.calibrate(check)
        for engine in args.engine:
            for variant in variants:
                n = 5 if args.test == "idle" else 10
                if variant == "default":
                    n = 4 if sweep else 1
                items = cases(args.test, n)
                samples = {key: [] for key in items}
                for rep in range(reps):
                    for case in order(items, rep):
                        label = dict(engine=engine, variant=variant, case=list(case), rep=rep)
                        print(label, flush=True)
                        row = next((r for r in previous if all(r[k] == v for k, v in label.items())), None)
                        if row is None:
                            def record(sample):
                                save(args.output, dict(**label, **sample))
                            try:
                                row = lab.sample(trial, lambda: trial.measure(engine, variant, case, seconds),
                                                 history, record, check)
                            except Exception as error:
                                record(dict(ok=False, fatal=type(error).__name__))
                                raise
                            record(row)
                        samples[case].append(row)
                        failed += not row["ok"]
                        print(describe(row), flush=True)
                for key, rows in samples.items():
                    values = [x["closed"]["rps"] for x in rows if "closed" in x]
                    if values:
                        print(key, f"{median(values):.0f} [{min(values):.0f}, {max(values):.0f}]")
                if not sweep:
                    decisions.append(passes(*samples.values(), variant == "default"))
    finally:
        trial.close()
    if failed:
        sys.exit(f"{failed} failed samples, no decision")
    if decisions:
        print("Throughput gates:", "pass" if all(decisions) else "reject")


if __name__ == "__main__":
    main()
