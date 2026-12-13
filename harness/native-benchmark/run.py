#!/usr/bin/env python3
"""One experiment per input fingerprint. Commit a trial only after all its checks finish."""
import argparse
import fcntl
import hashlib
import itertools
import json
import random
import signal
import sys

from lab import BUILD, Lab, POOL, group, inputs, guarded, sample
from report import summary


def shuffled(items, seed):
    rows = list(items)
    random.Random(seed).shuffle(rows)
    return rows


def save(directory, data):
    tmp = directory / "pending"
    tmp.write_text(json.dumps(data, separators=(",", ":")) + "\n")
    tmp.replace(directory / "raw.json")


def run(lab, path, data):
    options = data["options"]
    jobs = list(itertools.product(("cio", "netty"), options["variants"]))
    cold, loads = data["cold"], data["loads"]
    for engine in ("cio", "netty"):
        lab.build(engine, "native" in options["variants"])
    lab.start()
    for engine in ("cio", "netty"):
        # Train through readiness on this VM. Prime both existing schemas after every resume.
        print(f"Training {engine}", flush=True)
        log = guarded(lab, lambda: lab.app(engine, "train", "training"))
        if "[error][aot]" in log or "AOTCache creation is complete" not in log:
            raise RuntimeError(log[-1600:])
        guarded(lab, lambda: lab.app(engine, "aot", "prime", trust=True))

    if "canaries" not in data:
        data["canaries"] = lab.calibrate()
        save(path, data)

    def record(rows, key, measure):
        if key not in rows:
            print(key, flush=True)
            def discard(row):
                data.setdefault("discarded", []).append(dict(key=key, **row))
                save(path, data)
            value = sample(lab, measure, data["canaries"], discard)
            rows[key] = value
            save(path, data)
        return rows[key]

    for r in range(options["starts"]):
        cases = ["empty", "existing", "trust"]
        for (engine, variant), case in shuffled(itertools.product(jobs, cases), r):
            record(cold, f"{engine}/{variant}/{case}/{r}", lambda: lab.cold(engine, variant, case))

    # Descend from the connection ceiling. Retest all repetitions at the new count after a rejection.
    for r in range(options["reps"]):
        for engine, variant in shuffled(jobs, 100+r):
            key = f"{engine}/{variant}"
            def trial(n, rep):
                return record(loads, f"{key}/{n}/{rep}",
                              lambda: group(lab, engine, variant, n, options["seconds"]))
            if not trial(1, r)["ok"]:
                failed = f"{key}/1/{r}"
                data.setdefault("failures", []).append({failed: loads.pop(failed)})
                save(path, data)
                raise RuntimeError(f"{key} failed at one instance, see raw.json")
            n = data["density"].get(key, options["max_n"])
            while n > 1:
                if all(trial(n, i)["ok"] for i in range(r+1)):
                    break
                print(f"{key} rejected at {n} instances, trying {n-1}", flush=True)
                n -= 1
            data["density"][key] = n
            save(path, data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["quick", "full"])
    parser.add_argument("--jvm-only", action="store_true", help="pipeline validation without native compilation")
    parser.add_argument("--series", default="main", help="new result set without replacing earlier measurements")
    args = parser.parse_args()
    if not args.series.isalnum():
        parser.error("series must be alphanumeric")
    quick = args.mode == "quick"
    options = dict(starts=1 if quick else 30, reps=1 if quick else 3, max_n=2 if quick else POOL,
                   seconds=[2, 2, 2] if quick else [12, 25, 15],
                   variants=["default", "tuned", "tunedc2", "aot"] + ([] if args.jvm_only else ["native", "capped"]))
    BUILD.mkdir(exist_ok=True)
    lock = (BUILD / "lock").open("w")
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    print("Estimated time with cached binaries", "4–6 minutes" if quick else "95–120 minutes",
          "plus about 20–30 minutes for two uncached native builds." if not args.jvm_only else "(JVM only).")
    metadata = inputs()
    print("App, PostgreSQL, k6 CPU sets", metadata["cpus"], flush=True)
    tag = hashlib.sha256(json.dumps(metadata, sort_keys=True).encode()).hexdigest()[:16]
    out = BUILD / (tag + ("-jvm" if args.jvm_only else ""))
    path = out / f"{args.mode}-{args.series}"
    path.mkdir(parents=True, exist_ok=True)
    raw = path / "raw.json"
    print("Results:", path.relative_to(BUILD.parent), flush=True)
    data = json.loads(raw.read_text()) if raw.exists() else dict(
        inputs=metadata, options=options, cold={}, loads={}, density={}, done=False)
    if data["inputs"] != metadata or data["options"] != options:
        raise RuntimeError("incompatible checkpoint")
    if not data["done"]:
        lab = Lab(out, metadata["images"])
        signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
        try:
            run(lab, path, data)
        finally:
            lab.close()
        data["done"] = True
        save(path, data)
    (path / "summary.md").write_text(summary(data))
    print("Complete:", (path / "summary.md").relative_to(BUILD.parent))


if __name__ == "__main__":
    main()
