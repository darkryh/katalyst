#!/usr/bin/env bash
# Publish to the same isolated repository first. DB_URL points at a disposable PostgreSQL database.
set -euo pipefail
cd "$(dirname "$0")"
: "${NATIVE_M2:?Set NATIVE_M2 to the isolated local Maven repository}"
: "${DB_URL:?Set the PostgreSQL JDBC URL}" "${DB_USERNAME:?Set the PostgreSQL user}"
../../gradlew --no-daemon "-Dmaven.repo.local=$NATIVE_M2" -p . --configuration-cache installDist nativeCompile
python3 verify.py
