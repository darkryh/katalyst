# Native benchmark

Run from the repository root with Python 3.9+, the Docker CLI and Linux containers
(arm64 or x86_64, 7 GiB and cgroup v2 with `memory.peak`).
Set `NATIVE_M2` to an absolute path to an isolated Maven repository containing the
matching Katalyst build, including the plugin markers and BOM. Nothing is published.

```sh
harness/native-benchmark/run.sh quick
harness/native-benchmark/run.sh full
```

The default CPU sets require nine logical CPUs. To use eight with sibling pairs
four apart, export these variables before running any benchmark command.

```sh
export KAT_APP_CPUS=0,4 KAT_PG_CPUS=1,5 KAT_LOAD_CPUS=2,3,6,7
```

Each set must be nonempty, disjoint and within Docker's CPU count. Results record
the sets in app, PostgreSQL and k6 order. Keep each physical core's siblings together.

By default PostgreSQL uses a fresh Docker volume. If storage sync dominates writes,
`export KAT_PG_STORAGE=tmpfs` puts its data on a private 2 GiB RAM filesystem.
This keeps PostgreSQL's commit settings but removes durable storage. Report that
choice and use the same storage on both sides. Do not infer production write rates.

Use an idle host. Native compilation refuses to start alongside any running container.
The first run builds both engines serially with Oracle GraalVM native-image:25,
six compiler threads and a 5 GiB heap. Allow roughly 20–30 minutes extra for this
one-time step. With cached binaries, quick takes about 4–6 minutes and full targets
95–120 minutes on a fast VM. Budget extra time for 1,080 container launches.
For example, an extra three seconds per launch adds 54 minutes before load tests.
OOM retries, downloads and slow hardware can extend that estimate.
`quick --jvm-only` exercises the pipeline without native compilation.

The command prints its results directory under `harness/native-benchmark/build/`.
Keep `raw.json` and `summary.md` together. Rerun the same command after an interruption.
Completed samples are saved atomically. A failed single-instance trial stops the run
and is retained under `failures` for diagnosis. A complete run just regenerates the
summary. Use `--series repeat2` to collect another set. Changes to inputs, local
artifacts or image IDs select a new directory. The runner removes only resources
labelled with its random run ID, including on errors, Ctrl-C and SIGTERM.

## Workload and budget

- Each engine uses the same installed JARs for the default JVM, a tuned JVM
  (64 MiB heap, Serial GC, compact headers, C1 only), the same without the C1 limit
  (`tunedc2`), since C1 saves memory but can cost throughput, and the tuned JVM with a
  trained HotSpot archive. Training uses the installed classpath order, the
  Katalyst readiness file and `AOTCacheOutput` as in the plugin. `AOTMode=on`
  requires that archive. The other launches use the same sources compiled with
  `nativeCompile`, at default heap size and with `-Xmx64m`.
- By default, launches use Temurin 25.0.1+8 on CPUs 0–1. PostgreSQL 17.7 uses 2–4.
  Grafana k6 1.4.2 uses 5–8. One instance gets 768 MiB and ten JDBC connections.
  Density divides those same limits among N instances sharing the same CPUs.
  Remainder connections go to the first instances. Swap is disabled for the apps.
  The runner verifies ten live JDBC sessions before load. Migration locks briefly
  use separate sessions during boot.
- Full tries ten instances down to one. Ten is the connection ceiling. Quick
  only tries up to two. An OOM, dropped arrival, network failure or non-2xx
  rejects a group. The highest count that passes every repetition wins. A
  result at the ceiling is a lower bound on memory capacity. A failed setup
  or a bad response body stops the benchmark.
- Each group starts fresh. Warmup validates each response on each instance.
  Equal request counts go to small JSON, 8 KiB JSON, one indexed row, a page of
  20 rows and an insert. Reads use 10,000 immutable rows. Inserts go to a
  separate unindexed table truncated before each group.
- Full uses three interleaved rounds with deterministic shuffling. Each has
  12 s warmup, 25 s closed loop at 40 virtual users, then 15 s at 1,000 arrivals/s
  across the group. Quick uses one round and 2 s per phase. The
  [open arrival schedule](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/open-vs-closed/)
  does not wait for responses. Drops and missing arrivals invalidate a run.
  The closed result measures throughput at that concurrency. Check generator
  and database headroom before interpreting it as an application ceiling.

## Host checks

On Linux the runner watches for a GitHub Actions job. Set `KAT_BUSY` to an exact
`pgrep -x` pattern to watch for other heavy programs instead. It checks before each build and trial, every half second during
them and at completion. If the host becomes busy it stops its own work, waits
and repeats the interrupted unit. A failed process check stops the run.

Before each cold launch or load group, two parallel SHA-256 streams each hash
64 MiB on the app CPUs. `canary` is elapsed time in seconds inside the container.
The reference is the median of seven initial runs and accepted readings so far.
A deviation over 25% in either direction discards the attempt before the workload
and retries it. The raw results keep the rejected attempts. This detects a slow
host at the boundary of a trial. It cannot exclude interference that starts later.

## Reading the results

Full interleaves 30 new processes per engine, runtime and case. Quick runs one.
PostgreSQL stays up. The cases are a fresh schema, an existing schema and an
existing schema in a separate trust-only database on the private network.
The primary comparison uses SCRAM. The trust control includes all authentication
differences, so it cannot isolate key derivation by itself.

`total` runs from process launch to the complete first checked PostgreSQL response
over loopback, after the readiness log. `docker_wall` includes container creation,
network setup, process execution, probes and teardown. DNS and TCP are separate
post-response probes from the same container. DNS includes starting `getent`.
PostgreSQL logs give receive-to-authorization intervals for the first connection
and the dedicated lock session. `lock_setup` starts at the migration feature log
and includes opening the session. `lock_sql` is server execution time.
`migrations` spans lock acquisition through unlock. Statement logging is enabled
only on cold launches. Pool creation overlaps DI. Scheduler time is inside
readiness. Do not sum nested intervals.

Raw memory samples give cgroup bytes per instance and in total at idle, during
each measured phase and at the end. `current` includes cache. Compare `anon` and
`file` separately. `peak` is the lifetime high-water mark. Summed peaks are an
upper bound, since peaks can occur at different times. Raw k6 results include
per-route latency and counts. Group percentiles come from one generator across
all instances. The summary compares medians with the trained JVM and flags
overlapping ranges or changes below 3% as noise. Quick numbers are diagnostic only.

See [follow-up experiments](proposals.md). This fixture cannot establish the
pre-change JVM regression gate or real-application compatibility.

## Density diagnostics

Use the same isolated repository, cached binaries and idle host as above.
Run one command at a time from the repository root. Use a new output file for a new run.
Reuse it to resume the same run.

```sh
python3 -B harness/native-benchmark/ab.py sweep --reps 3 --output native.jsonl
python3 -B harness/native-benchmark/ab.py sweep --reps 3 --jvm --output jvm.jsonl
python3 -B harness/native-benchmark/ab.py generator --reps 5 --output generator.jsonl
python3 -B harness/native-benchmark/ab.py warmup --reps 5 --output warmup.jsonl
python3 -B harness/native-benchmark/ab.py share --engine netty --output share.jsonl
python3 -B harness/native-benchmark/ab.py pool --engine cio --output pool.jsonl
python3 -B harness/native-benchmark/ab.py io8 --engine cio --output io8.jsonl
python3 -B harness/native-benchmark/ab.py io4 --engine cio --output io4.jsonl
```

The runner shares the full benchmark's lock and host checks. A sandbox
without process access can use `--watch FILE` with a host monitor appending Unix
seconds and `idle` or `busy` once a second. A stale or broken feed stops the run.

- **Sweep** runs each control once per engine in shuffled order. Use `--reps` for
  more rounds. Native uses 1, 2, 5 and 10 processes. The default JVM uses 1, 2
  and 4, the largest group in the initial JVM baseline. Compare 10 and 20 total connections at every count,
  plus 5 connections at five native or four JVM instances. JSON-only runs keep
  both payload sizes. The sticky control pins each of the 40 closed-loop virtual
  users to one app. This changes load balancing as well as the number of sockets.
  Warmup, closed loop and fixed rate take 4, 8 and 4 seconds per group.
- **Controls** use the same short phases. `generator` compares JSON-only runs
  on one instance with and without keeping response bodies in k6. Warmup
  validates the same bodies in both cases. `warmup` compares 4 and 45 seconds
  of warmup on four default JVMs with ten connections.
- **Paired trials** run at least five interleaved pairs at ten native instances
  and again on a single default JVM, with phases of 12, 15 and 8 seconds.
  Choose one change per invocation. `pool` doubles the total to 20. `idle` sets
  minimum idle to one with the same maximum (five native instances).
  `calls` or `workers` sets that engine group to two. `share` enables Netty's
  shared work group. `sticky` changes client assignment only. `jdbc2` and
  `jdbc4` set JDBC parallelism to two or four times the pool size. Both failed
  the suspended-holder guard and are for diagnosis only.
- Each JSON line after the inputs describes one trial. Failures including dropped
  arrivals remain in the file and reject the run, except a single unsent arrival at the
  end of the window. Interrupted and canary-rejected attempts get repeated. A throughput
  pass requires the slowest density candidate to beat
  the fastest control by at least 3% and the single JVM median to lose at most 3%.
  Never infer a win from the sweep or from changing the load generator.
- `closed.routes` and `fixed.routes` contain p50 and p99 in ms. During closed
  load, `cpu` records cgroup user and system seconds over each sample interval.
  Divide by `seconds` to get logical CPUs used. Check the recorded sets for capacity.
  Thread names and voluntary and involuntary switches cover PID 1 only.
  Linux truncates thread names. `switches_by_name` groups by the visible name.
  Switch deltas exclude threads absent from either snapshot. Established port
  8080 sockets are counted per network namespace. `connections` counts live
  JDBC sessions on PostgreSQL. It cannot show pending application checkouts.

## RC traffic matrix

Use JDK 25 and the Docker prerequisites above. From the repository root, create
a new isolated repository for each candidate. For example, on ten logical CPUs

```sh
export NATIVE_M2="$(mktemp -d)"
./gradlew --no-configuration-cache -Dmaven.repo.local="$NATIVE_M2" publishToMavenLocal
export KAT_APP_CPUS=0-3 KAT_PG_CPUS=4-6 KAT_LOAD_CPUS=7-9
python3 -Bu harness/native-benchmark/profiles.py
```

This builds the Netty fixture for JVM, GraalVM Serial and GraalVM G1 using
Oracle GraalVM 25. No PGO is applied. The application gets 768 MiB and ten
connections. The driver runs on JDK 25 with 256 outstanding requests. Each
profile starts a new application against the same isolated PostgreSQL server.
Tables are migrated on the first launch and writes are cleared between launches.
No endpoint is requested before the first phase. Container launch and driver
startup are outside request timings.

| Profile | Offered requests per second |
| --- | --- |
| immediate | 3,000 reads for 6 + 16 seconds, then 1,800 writes for 6 + 16 seconds |
| gradual | Six two-second steps from 250 to 2,500 reads and 150 to 1,500 writes, each ramp followed by its full 16-second target |
| mixed | 24 seconds of seeded random arrivals and route selection, then 60 seconds evenly spaced, both at 2,400 with about 20% writes |
| extended | 1,800 writes for 6 + 60 seconds starting on a fresh process |
| burst | Mixed traffic at 1,200 for 10 seconds, 6,000 for 5 seconds, then 1,200 for 15 seconds |

Use `--rounds 3` for repeated launches, `--seed 421` to choose a reproducible
random sequence, or `--profiles immediate burst` to diagnose a subset. Compare
matching rounds, hardware and CPU layouts. Each phase drains before the next.
The first six seconds of immediate and extended traffic count in their own
rows. Keep the full-load results even when the gradual run looks better.

The printed JSONL file records inputs and each finished launch. The driver
checks HTTP 200 and the exact fixture body for every request. The test verifies
the count and value of committed inserts against acknowledged writes. This
cannot detect compensating lost and duplicate inserts with identical values.
Read traffic alternates a single item and a 20-item page. These synthetic
queries do not model a specific application's hot records or external services.

* Exit 0 means all requested slots completed successfully.
* Exit 1 with a completed matrix and `capacity` rows means the driver ran out
  of available slots. The affected requests never reached the application.
* Exit 2 with `error` rows indicates an HTTP, transport, body or database
  mismatch. A traceback or incomplete matrix is an infrastructure or evidence
  failure regardless of exit code.

The p50 and p99 cover successful calls from scheduled time through body receipt.
Inspect `maxWakeDelayMs` and `skipsBySecond` before attributing a tail spike
to the application. Never compare latencies without the corresponding misses.
Run `python3 -B -m unittest discover -s harness/native-benchmark` for the
accounting and phase tests.
