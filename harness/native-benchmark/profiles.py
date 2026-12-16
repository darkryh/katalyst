"""Run independent traffic profiles against the same isolated PostgreSQL fixture."""
import argparse
import json
import hashlib
import time

import lab


def ramp(mix, scale):
    return [(f"ramp-{mix}-{r * scale}", mix, r * scale, 2) for r in (1, 2, 4, 6, 8, 10)]


# Each tuple is (phase, workload, arrivals per second, seconds).
READ = ("read", "read", 3000, 16)
WRITE = ("write", "write", 1800, 16)
PROFILES = {
    "immediate": [("cold-read", "read", 3000, 6), READ,
                  ("cold-write", "write", 1800, 6), WRITE],
    "gradual": [*ramp("read", 250), READ, *ramp("write", 150), WRITE],
    "mixed": [("random", "random", 2400, 24), ("sustained", "mixed", 2400, 60)],
    "extended": [("write-start", "write", 1800, 6), ("extended-write", "write", 1800, 60)],
    "burst": [("baseline", "mixed", 1200, 10), ("burst", "mixed", 6000, 5),
              ("recovery", "mixed", 1200, 15)],
}


def assess(plan, rows, committed):
    if len(rows) != len(plan):
        raise ValueError("missing phase")
    for (name, mix, rate, seconds), row in zip(plan, rows):
        counts = [row[k] for k in ("ok", "unsent", "http", "invalid", "client")]
        if (name != row["phase"] or rate * seconds != row["scheduled"] or
                sum(counts) != row["scheduled"] or min(counts) < 0 or
                not 0 <= row["writes"] <= row["ok"] or len(row["skipsBySecond"]) != seconds or
                any(not 0 <= n <= rate for n in row["skipsBySecond"] if mix != "random") or
                (mix == "write" and row["ok"] != row["writes"]) or
                (mix == "read" and row["writes"]) or
                sum(row["skipsBySecond"]) != row["unsent"]):
            raise ValueError(f"inconsistent accounting for {name}")
    if sum(r["writes"] for r in rows) != committed or any(
            r["http"] or r["invalid"] or r["client"] for r in rows):
        return "error"
    return "capacity" if any(r["unsent"] for r in rows) else "pass"


def trial(owner, runtime, profile, seed):
    plan = PROFILES[profile]
    variant = "default" if runtime == "jvm" else "native"
    engine = "netty-" + ("serial" if runtime == "jvm" else runtime)
    app = owner.app(engine, variant, "serve")
    try:
        deadline = time.monotonic() + 50
        while "Application startup complete" not in lab.docker("logs", "--tail", "30", app):
            if time.monotonic() > deadline or lab.docker("inspect", "-f", "{{.State.Running}}", app) != "true":
                raise RuntimeError(f"startup failed for {runtime}")
            time.sleep(.1)
        args = [":".join(map(str, phase)) for phase in plan]
        output = lab.docker("exec", owner.name + "-driver", "java", "-Xmx512m", "-cp", "/tmp",
                            "Traffic", str(seed), *args, timeout=sum(x[3] for x in plan) + len(plan)*15 + 30)
        rows = [json.loads(line) for line in output.splitlines()]
        committed = int(owner.sql("SELECT count(*) FROM writes"))
        status = assess(plan, rows, committed)
        if owner.sql("SELECT count(*) FROM writes WHERE value <> 42") != "0":
            status = "error"
        return dict(runtime=runtime, profile=profile, seed=seed, phases=rows, committed=committed, status=status)
    finally:
        lab.docker("rm", "-fv", app)
        owner.sql("TRUNCATE writes")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rounds", type=int, default=1)
    parser.add_argument("--seed", type=int, default=421)
    parser.add_argument("--profiles", nargs="+", choices=list(PROFILES), default=list(PROFILES))
    args = parser.parse_args()
    if args.rounds < 1:
        parser.error("rounds must be positive")
    inputs = lab.inputs()
    inputs["driver"] = hashlib.sha256((lab.HERE / "Traffic.java").read_bytes()).hexdigest()
    inputs["profiles"] = hashlib.sha256((lab.HERE / "profiles.py").read_bytes()).hexdigest()
    fingerprint = hashlib.sha256(json.dumps(inputs, sort_keys=True).encode()).hexdigest()
    out = lab.BUILD / ("traffic-" + fingerprint[:16])
    owner = lab.Lab(out, inputs["images"])
    results = out / (owner.name + ".jsonl")
    out.mkdir(parents=True, exist_ok=True)
    worst = 0
    try:
        for gc in ("serial", "G1"):
            owner.build("netty", True, gc)
        owner.start()
        owner.run("driver", lab.JDK, ["-d", "--network", owner.name, "--cpuset-cpus", lab.LOAD_CPUS,
                  "-v", f"{lab.HERE}/Traffic.java:/Traffic.java:ro", "--entrypoint", "sleep"], "infinity")
        lab.docker("exec", owner.name + "-driver", "javac", "-d", "/tmp", "/Traffic.java")
        print(results, flush=True)
        with results.open("x") as f:
            print(json.dumps(dict(inputs=inputs, schedules=PROFILES, concurrency=256)), file=f, flush=True)
            runtimes = ["jvm", "serial", "G1"]
            for i in range(args.rounds):
                for profile in args.profiles:
                    for runtime in runtimes:
                        row = trial(owner, runtime, profile, args.seed + i)
                        print(json.dumps(row), file=f, flush=True)
                        print(runtime, profile, row["status"], flush=True)
                        worst = max(worst, {"pass": 0, "capacity": 1, "error": 2}[row["status"]])
                    runtimes = runtimes[1:] + runtimes[:1]
    finally:
        owner.close()
    return worst


if __name__ == "__main__":
    raise SystemExit(main())
