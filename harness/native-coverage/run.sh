#!/usr/bin/env bash
# Publish to the same isolated repository first. README.md lists the databases and tools that this needs.
set -euo pipefail
cd "$(dirname "$0")"
: "${NATIVE_M2:?Set NATIVE_M2 to the isolated local Maven repository}"
: "${DB_URL:?Set the PostgreSQL JDBC URL}" "${DB_USERNAME:?Set the PostgreSQL user}" "${JAVA_HOME:?Set JAVA_HOME to JDK 25}"
for engine in ${ENGINES:-netty cio jetty}; do
  ../../gradlew --no-daemon "-Dmaven.repo.local=$NATIVE_M2" -p . "-Pengine=$engine" \
    :app:test shadowJar installDist nativeCompile
  python3 verify.py --engine "$engine" --only jar --scenario postgres
  python3 verify.py --engine "$engine"
done
