#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"
GRADLEW="../../gradlew"

# Give each step a process group so an interrupted run can stop Gradle and its workers.
set -m
active_pid=
cleanup() {
    if [[ -n "$active_pid" ]]; then
        kill -TERM -- "-$active_pid" 2>/dev/null || true
        wait "$active_pid" 2>/dev/null || true
    fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

run_step() {
    "$@" &
    active_pid=$!
    wait "$active_pid"
    active_pid=
}

run_step "$GRADLEW" --no-daemon --console=plain clean build verifyKgpVersion \
    :feature:seed :feature:seedWithResources
echo "PASS build and all tests"
echo "PASS KGP version in all four modules"
echo "PASS :feature:seed"
echo "PASS :feature:seedWithResources"

run_step python3 verify-boot.py fat
echo "PASS fat JAR boot with external config"

run_step "$GRADLEW" --no-daemon --console=plain :app:installDist
echo "PASS :app:installDist"
run_step python3 verify-boot.py installed
echo "PASS installed launcher boot"
