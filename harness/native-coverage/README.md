# Native coverage

Runs the features that real applications use on the JVM and in native images: JSON over HTTP and WebSocket,
JWT with a shared secret and with remote keys, every Exposed column type, DAO entities, PostgreSQL (also with TLS and
SCRAM), MySQL and MariaDB, profiles and external configuration, Logback XML, telemetry, the TUI inspector, HTTP/2,
Netty's native transport and shutdown. `harness/native-smoke` covers CIO with PostgreSQL and H2.

Run from the repository root with JDK 25, GraalVM 25 in `GRAALVM_HOME`, Python 3.9+, Docker, `psql`, `openssl` and
`curl` with HTTP/2. Set `DB_URL`, `DB_USERNAME` and `DB_PASSWORD` as for the native smoke test. MySQL and MariaDB run
when `MYSQL_URL` and `MARIADB_URL` are set, as `MYSQL_USERNAME` (default `root`) with `MYSQL_PASSWORD`.

```sh
export NATIVE_M2="$(mktemp -d)"
./gradlew --no-daemon "-Dmaven.repo.local=$NATIVE_M2" publishToMavenLocal
harness/native-coverage/run.sh
```

The script builds Netty, CIO and Jetty in turn. Set `ENGINES=cio` to run just CIO. Each engine runs the test
plan, the fat JAR on PostgreSQL and the full feature checks on the JVM and in the image.

- Netty and CIO use `--exact-reachability-metadata` and exit on missing registrations.
- The strict CIO image builds with H2 on its classpath. Only Netty excludes H2 because of a GraalVM
  25.0.4 compiler error in `MathUtils.generateAlternativeSeed`. The CIO smoke test exercises H2 at run time.
- Jetty uses an ordinary image because its shared metadata fails a strict build on JDK 25. Only the feature
  checks establish coverage. The runtime reporting flag alone can miss an unregistered lookup.
- CIO has no HTTPS or HTTP/2 server support, so its protocol check covers HTTP/1.1 only. PostgreSQL over
  TLS, WebSockets, JWT, telemetry, the inspector and shutdown checks run on all three engines.

For the Jetty locale check, build under an English locale and have `de_DE.UTF-8` available on the host
(`sudo locale-gen de_DE.UTF-8` on Ubuntu). The check starts the image under that locale, verifies German
is absent from the image and reads back an account from PostgreSQL.

`model` is a library module with the wire types, tables, entities and a Katalyst service. `app` is the application.
`verify.py` starts the program, checks each feature against an expected value and stops it, once per scenario. Logs are
in `app/build/<engine>-<target>-<scenario>.log`. Useful options:

- `--only jvm|native|jar`, `--scenario postgres|mysql|mariadb|tls|inspector|locale` and `--check json` narrow a run.
- `--warn` asks strict images to log missing registrations instead of stopping at the first.
- `--engine netty|cio|jetty` must match the Gradle build's `-Pengine` value.

The key server for JWT is local, so no check needs the internet. The TLS database is a temporary container.
