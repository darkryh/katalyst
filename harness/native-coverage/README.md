# Native coverage

Runs the features that real applications use on the JVM and in a strict native image: JSON over HTTP and WebSocket,
JWT with a shared secret and with remote keys, every Exposed column type, DAO entities, PostgreSQL (also with TLS and
SCRAM), MySQL and MariaDB, profiles and external configuration, Logback XML, telemetry, the TUI inspector, HTTP/2,
Netty's native transport and shutdown. `harness/native-smoke` covers the smallest application and the other engines.

Run from the repository root with JDK 25, GraalVM 25 in `GRAALVM_HOME`, Python 3.9+, Docker, `psql`, `openssl` and
`curl` with HTTP/2. Set `DB_URL`, `DB_USERNAME` and `DB_PASSWORD` as for the native smoke test. MySQL and MariaDB run
when `MYSQL_URL` and `MARIADB_URL` are set, as `MYSQL_USERNAME` (default `root`) with `MYSQL_PASSWORD`.

```sh
export NATIVE_M2="$(mktemp -d)"
./gradlew --no-daemon "-Dmaven.repo.local=$NATIVE_M2" publishToMavenLocal
harness/native-coverage/run.sh
```

The script builds and checks the Netty image and then the Jetty image. `ENGINES=netty` limits it. It also runs the
application's test plan, and the fat JAR on PostgreSQL.

`model` is a library module with the wire types, tables, entities and a Katalyst service. `app` is the application.
`verify.py` starts the program, checks each feature against an expected value and stops it, once per scenario. Logs are
in `app/build/<engine>-<target>-<scenario>.log`. Useful options:

- `--only jvm|native|jar`, `--scenario postgres|mysql|mariadb|tls|inspector` and `--check json` narrow a run.
- `--warn` reports every missing registration instead of stopping at the first.
- `--engine jetty`, after a build with `-Pengine=jetty`. That image is an ordinary one, without the strict flag, because
  the shared metadata for Jetty names a constructor that JDK 25 does not have, and a strict build rejects that.

The key server for JWT is local, so no check needs the internet. The TLS database is a temporary container.
