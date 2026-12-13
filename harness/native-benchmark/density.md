# Sharing one physical core

Linux x86_64, four physical cores with two threads each. The apps share CPUs
0 and 4 and 768 MiB. PostgreSQL uses 1 and 5. k6 uses 2, 3, 6 and 7.
These results apply to this hardware, workload and concurrency.

## Controls

On the Docker volume, Netty native with ten connections spent most of the
measurement waiting on storage. Over five interleaved pairs, PostgreSQL
reported a median 4,996 ms syncing its write-ahead log in a 5.30 s interval.
On tmpfs it spent 9 ms in 5.49 s. Throughput rose from 1,973 [1,895–2,101]
to 8,770 [8,743–8,791] requests/s. All remaining tests used tmpfs. This
removes durable storage from the comparison.

The highest median JSON-only client CPU use in the native sweep was 2.87 of its four logical
CPUs. In five fresh pairs, discarding response bodies in k6 changed throughput
by 1.9% for Netty and 1.3% for CIO. Both fall below our decision threshold.
The app used 1.91–1.93 CPUs in those controls. The client can affect the
exact rate, but these checks give no evidence it caused the much larger loss
at ten processes, where client CPU use fell.

## Three-round sweep

Medians of total closed-loop requests/s across 40 virtual users. Each column
holds the **total** pool budget constant. JSON uses both payload sizes and
does no database work. The mixed workload splits requests equally across all
five routes. Warmup, closed loop and fixed rate lasted 4, 8 and 4 seconds.

| Native engine | Instances | JSON only | Mixed, 10 connections | Mixed, 20 connections |
|---|---:|---:|---:|---:|
| Netty | 1 | 18,181 | 8,780 | 8,929 |
| Netty | 2 | 16,284 | 7,599 | 7,945 |
| Netty | 5 | 13,339 | 5,940 | 6,187 |
| Netty | 10 | 10,606 | 4,858 | 4,986 |
| CIO | 1 | 12,692 | 6,029 | 6,655 |
| CIO | 2 | 8,992 | 4,598 | 5,372 |
| CIO | 5 | 7,380 | 3,554 | 3,871 |
| CIO | 10 | 6,257 | 2,762 | 3,085 |

At five instances and five connections, Netty served 5,663 and CIO 3,153 requests/s.
In one Netty two-instance trial k6 sent 3,999 of 4,000 fixed arrivals and dropped none. One CIO counter
probe ran past k6 shutdown. The failed attempt was kept and the probe timing
corrected before resuming.

### Where CPU time went

Mixed workload, ten total connections. CPU times are approximate microseconds
per request summed across app cgroups. We divided sampled CPU seconds per
wall second by total requests/s. Switch counts cover threads alive at both
snapshots. Counts and latencies are medians, rounded independently.

| Engine | Instances | User µs | System µs | Threads | Switches/req | JSON p99 ms | Read by ID p99 ms | Fixed p99 ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Netty | 1 | 150 | 74 | 61 | 4.06 | 9.0 | 21.4 | 2.0 |
| Netty | 10 | 277 | 136 | 369 | 8.38 | 17.3 | 64.1 | 16.2 |
| CIO | 1 | 220 | 108 | 69 | 9.77 | 8.4 | 59.1 | 4.4 |
| CIO | 10 | 437 | 270 | 373 | 31.62 | 20.6 | 160.0 | 14.2 |

Both engines used about two logical CPUs at either count. PostgreSQL used
at most 0.70 of two and k6 at most 1.68 of four in these four cases.
Netty event-loop switches rose from 1.35 to 4.58 per request. CIO's coroutine
workers went from 9.52 to 31.09. These include voluntary switches. They do
not directly measure time lost to scheduling or the number of requests
processed per wakeup.

Doubling connections at ten instances recovered 128 requests/s on Netty and
323 on CIO. Holding each virtual user on one instance cut established sockets
from 400 to 40. Netty then served 4,862 requests/s and CIO 3,870. This also
changes how work reaches busy instances. A pool cannot lend its idle connection
to another process, but no probe measured live checkout queues in the application.
The controls overlap and their gains cannot be added. Even without SQL,
splitting the work cost 42% on Netty and 51% on CIO. That includes the engine
and its scheduling policy. It does not establish an unavoidable operating-system cost.

### JVM warmup

With ten connections and the same short phases, one default JVM served 4,013
requests/s on Netty and 2,009 on CIO. Four served 711 and 603 in total.
All 24 four-JVM trials with database traffic missed the fixed rate
(11,103 dropped arrivals across the sweep). No network or HTTP errors were recorded.

In five separate pairs at four JVMs, extending only warmup from 4 to 45 seconds
raised Netty from 696 to 1,835 requests/s and CIO from 588 to 1,260.
All ten short runs dropped arrivals. One longer CIO run still dropped 18.
User CPU per request fell from 2,714 to 966 µs on Netty and 3,113 to 1,283 µs
on CIO. The short sweep captures substantial warmup costs. The experiment
did not separate JIT compilation from other startup work.

## Paired trials

Each change has its own five interleaved pairs. Warmup, closed loop and fixed
rate lasted 12, 15 and 8 seconds. Compare only within a pair of columns below.
The density gate requires the slowest candidate to beat the fastest control by
at least 3%. One default JVM may lose at most 3% of median throughput.
Any request error, dropped arrival or more than one missing arrival rejects the comparison.

| Change | Ten native, control | Ten native, candidate | One JVM, control | One JVM, candidate |
|---|---:|---:|---:|---:|
| Netty shared event loops | 5,010 [4,978–5,135] | 5,849 [5,764–5,873] | 5,439 [5,354–5,567] | 5,406 [5,147–5,533] |
| CIO, 20 connections | 2,922 [2,882–2,986] | 3,184 [3,088–3,250] | 2,787 [2,765–3,038] | 3,217 [3,045–3,672] |
| CIO, IO parallelism 8 | 2,903 [2,794–2,960] | 3,256 [3,186–3,273] | 2,853 [2,761–3,129] | 4,034 [3,958–4,101] |
| CIO, IO parallelism 4 | 2,881 [2,851–2,932] | 3,641 [3,539–3,661] | 2,755 [2,640–2,804] | 4,455 [3,579–5,277] |

- **Netty.** Setting `ktor.deployment.shareWorkGroup` to `true` let socket
  and call processing use the same event loops. Total throughput rose 16.7%.
  Switches per request fell from 8.59 to 6.16, including a drop from 4.82
  to 2.02 on the event loops. The app thread count actually rose from 408 to
  450. The single JVM lost 0.6% of throughput and its closed-loop p99 rose
  from 26.7 to 37.0 ms. Try it on shared hosts and check tail latency.
- **CIO pool.** Two connections per instance raised total throughput by 9%.
  This used twice the original connection budget. One JVM's closed-loop p99
  rose from 69 to 101 ms. It is not a solution at a fixed connection count.
- **CIO dispatcher.** Both limits passed. In one JVM trial with eight shared I/O
  workers k6 sent 7,999 of 8,000 arrivals and dropped none. The runner first
  counted that as a failure and now accepts one unsent arrival at the end of
  the window. Four workers did better. At ten instances total throughput
  rose 26.4%, threads fell from 408 to 268 and switches per request fell
  from 33.07 to 22.32. Closed-loop p99 fell from 173 to 79 ms.
  One JVM gained 62% with a wide spread. The property affects the whole
  process, including unrelated blocking work, so it needs a workload-specific test.

Both fixed-budget gains came from changing how requests are scheduled. Even
after tuning, running more processes did not establish a throughput advantage
over one. Leave the defaults alone. No single test isolates the cost of the
process boundary from cache locality, work distribution and scheduling.

The JDBC dispatcher has its own limit. With the default limit a suspended
holder and four waiters on a one-connection pool completed without timeouts.
With limits of two or four JDBC workers, four checkouts timed out in each
case and retries hid the failure. The four-worker **shared I/O** trial left
the JDBC limit unchanged and passed the same progress and burst checks.
