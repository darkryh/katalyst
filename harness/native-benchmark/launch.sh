#!/usr/bin/env bash
# Executed inside the same Linux image for training, startup and load.
set -euo pipefail
cd /app
tuned=(-Xmx64m -XX:+UseSerialGC -XX:+UseCompactObjectHeaders -XX:TieredStopAtLevel=1)
cmd=(java)
case "$1" in
    default) ;;
    tuned) cmd+=("${tuned[@]}") ;;
    tunedc2) cmd+=("${tuned[@]:0:3}") ;;
    aot) cmd+=("${tuned[@]}" -XX:AOTMode=on -XX:AOTCache=/app/bench.aot) ;;
    train) cmd+=("${tuned[@]}" -XX:AOTCacheOutput=/app/bench.aot -Dkatalyst.aot-cache.ready-file=/tmp/ready) ;;
    native) cmd=(./bench) ;;
    capped) cmd=(./bench -Xmx64m) ;;
    *) exit 2 ;;
esac
if [[ ${cmd[0]} == java ]]; then
    cmd+=(-cp "$(<classpath)" com.example.bench.MainKt)
fi
if [[ $1 == train ]]; then
    "${cmd[@]}"
    test -f /tmp/ready && test -s bench.aot || exit 1
    exit 0
fi
if [[ $2 == serve ]]; then exec "${cmd[@]}"; fi

# Measure in the guest. Don't put docker exec, host port forwarding or polling in the first request.
echo "BEGIN $EPOCHREALTIME"
coproc SERVER { exec "${cmd[@]}" 2>&1; }
while IFS= read -r line; do
    echo "$line"
    if [[ $line == *"Application startup complete: ready for traffic"* ]]; then
        sent=$EPOCHREALTIME
        exec 3<>/dev/tcp/127.0.0.1/8080
        printf 'GET /id HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n' >&3
        response=$(cat <&3)
        received=$EPOCHREALTIME
        [[ $response == HTTP/1.1\ 200* ]] || exit 1
        echo "FIRST $received ${response#*$'\r\n\r\n'} $sent"
        # Stop the isolated cold process immediately. Shutdown time isn't part of this measurement.
        kill -KILL "$SERVER_PID"
        before=$EPOCHREALTIME
        addresses=$(getent ahostsv4 pg)
        resolved=$EPOCHREALTIME
        exec 4<>/dev/tcp/"${addresses%% *}"/5432
        echo "NETWORK $before $resolved $EPOCHREALTIME"
        exit 0
    fi
done <&"${SERVER[0]}"
exit 1
