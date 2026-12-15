# Native smoke test

Run from the repository root with JDK 25, GraalVM 25 in `GRAALVM_HOME`, Python 3.9+ and `psql` on the path.
Set `DB_URL` to a plain PostgreSQL JDBC URL, `DB_USERNAME` to a user with schema creation privileges
and `DB_PASSWORD` as needed. Each launch creates and drops a unique schema. H2 runs in memory.

```sh
export NATIVE_M2="$(mktemp -d)"
./gradlew --no-daemon "-Dmaven.repo.local=$NATIVE_M2" publishToMavenLocal
harness/native-smoke/run.sh
```

The script builds one distribution and one image, then runs both against both databases from
empty directories. The logs live in `harness/native-smoke/build/{jvm,native}-{postgres,h2}.log`.
Timing includes process creation, polling, the first insert and the JSON response. RSS is the
process high-water mark through shutdown. Neither number is a performance gate.

`Shapes.kt` and `audit/Audit.kt` hold one declaration for each JVM access shape the linker treats differently. The
truly private ones (`Vault`, `hiddenRoutes`, the companion in `Markers`) are the only application members in the
generated metadata.

## Strict metadata

The image uses `--exact-reachability-metadata` and exits on any missing registration. There are
two expected negative lookups, both registered in `katalyst-persistence` so strict mode stays on.

- Exposed 1.6.1 probes for a `TransactionsHolder` service descriptor before using its default holder.
- H2 2.5.252 probes for the optional JTS `Geometry` class when converting result columns.

The runs use the `en-US` locale. The JDK loads locale data reflectively, and an image holds only the locales
chosen at build time, so a strict image would otherwise depend on the host language. Ordinary images, built
without `--exact-reachability-metadata`, fall back to neutral formatting instead. Applications that format
text for other languages add `-H:IncludeLocales=es,de` to their build arguments.

Katalyst generates metadata for the Logback provider, configurators, XML resources and the
components used in the configuration. The verifier requires a logged readiness message. HikariCP's debug configuration
dump calls each getter selected by `PropertyElf.getPropertyNames(HikariConfig.class)`. The
persistence module registers those getters. The fixture enables the dump with no receiving
appender to keep the connection settings out of test output.
