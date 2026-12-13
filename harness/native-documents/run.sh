#!/usr/bin/env bash
# Publish to the same isolated repository first.
set -euo pipefail
cd "$(dirname "$0")"
: "${NATIVE_M2:?Set NATIVE_M2 to the isolated local Maven repository}"

../../gradlew --no-daemon "-Dmaven.repo.local=$NATIVE_M2" -p . installDist nativeCompile
python3 ../native-libraries/verify.py build native-documents
