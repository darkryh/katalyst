# 1.0.0-RC1 benchmark observations

One round of [the traffic matrix](README.md#rc-traffic-matrix), seed 421, Linux
arm64, 14 GiB Docker VM. Netty ran on CPUs 0–3 with ten pool connections and
768 MiB. PostgreSQL used a volume on CPUs 4–6. The driver ran on CPUs 7–9.
Both native binaries used Oracle GraalVM 25 without PGO. The JVM used Temurin
25.0.1 defaults. These are fixture results, not production capacity estimates.

| Workload | JVM | Native Serial | Native G1 |
| --- | ---: | ---: | ---: |
| Unsent of 18,000 immediate read slots | 391 | 0 | 0 |
| Unsent of 57,600 random slots | 210 | 0 | 0 |
| Unsent of 10,800 initial write slots | 59 | 0 | 0 |
| Sustained mixed p99, ms | 0.7 | 0.8 | 0.5 |
| Extended write p99, ms | 1.0 | 1.1 | 0.7 |
| Burst p99, ms | 3.6 | 1.5 | 2.0 |
| Recovery p99, ms | 1.5 | 1.2 | 1.6 |

The matrix exited 1 for capacity. Every missed slot occurred in the first
second of a fresh JVM launch. The load driver reached its 256 outstanding
request limit. The cause of the delay cannot be isolated to a single component
from these measurements. The gradual runs missed no slots. They do not cancel
the immediate-load results. A separate earlier application test had a prolonged
JVM write stall that has not been explained or reproduced here.

The driver received 1,762,140 valid responses from 1,762,800 scheduled slots.
There were no HTTP, transport or body validation errors. All 746,631
acknowledged inserts matched the PostgreSQL count and expected value. The
fixture uses simple inserts and reads. It cannot certify idempotency, event
delivery, or correctness under contention on shared application records.
