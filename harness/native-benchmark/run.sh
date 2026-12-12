#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${NATIVE_M2:?Set NATIVE_M2 to the isolated Maven repository}"
exec python3 -Bu run.py "$@"
