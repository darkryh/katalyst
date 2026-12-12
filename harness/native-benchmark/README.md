# Native benchmark

Run from the repository root with Python 3.9+, the Docker CLI and a Linux Docker VM
(arm64 or x86_64, at least 9 CPUs, 7 GiB and cgroup v2 with `memory.peak`).
Set `NATIVE_M2` to an absolute path to an isolated Maven repository containing the
matching Katalyst build, including the plugin markers and BOM. Nothing is published.

```sh
harness/native-benchmark/run.sh quick
harness/native-benchmark/run.sh full
```

Use an idle VM. Native compilation refuses to start alongside any running container.
The first run builds both engines serially with Oracle GraalVM native-image:25,
six compiler threads and a 5 GiB heap. Allow roughly 20–30 minutes extra for this
one-time step. With cached binaries, quick takes about 4–6 minutes and full targets
95–120 minutes. OOM retries, downloads and slow hardware can extend that estimate.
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
- All launches use Temurin 25.0.1+8 on CPUs 0–1. PostgreSQL 17.7 uses 2–4.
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
