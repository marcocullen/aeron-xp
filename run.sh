#!/bin/bash
# Runs the whole pipeline natively and opens the dashboard. Ctrl-C stops all of it.
#   ./run.sh [ticksPerSecond]      logs are in build/run/
#   LOW_LATENCY=1 ./run.sh         no thread on the price's path sleeps. Needs 6 free cores
set -euo pipefail
cd "$(dirname "$0")"

ticks=${1:-20000}
url=http://localhost:8080
logs=build/run
stream='control-mode=dynamic'
observation='aeron:udp?endpoint=localhost:40010'

if lsof -nP -iTCP:8080 -sTCP:LISTEN >/dev/null 2>&1; then
    echo "Port 8080 is in use. Is it already running?" >&2
    exit 1
fi
jvm=(--add-opens java.base/sun.nio.ch=ALL-UNNAMED)
if [[ ${LOW_LATENCY:-} == 1 ]]; then
    jvm+=(-Dagrona.disable.bounds.checks=true)
    # Whole cores: two spinning threads on the two halves of one core slow each other down.
    if command -v lscpu >/dev/null; then
        cores=$(lscpu -p=CORE,SOCKET | grep -v '^#' | sort -u | wc -l)
    else
        cores=$(sysctl -n hw.physicalcpu)
    fi
    if ((cores < 8)); then
        echo "Warning: 6 threads will spin, and there are $cores physical cores. Expect a worse tail." >&2
    fi
fi
./gradlew -q shadowJar
mkdir -p "$logs"

pids=()
trap 'trap - EXIT; kill "${pids[@]}" 2>/dev/null || true; wait; echo "Stopped."' EXIT
trap 'exit 0' INT TERM

start() {
    local name=$1
    shift
    java "${jvm[@]}" -cp build/libs/aeron-app-0.0.1-all.jar "$@" >"$logs/$name.log" 2>&1 &
    pids+=($!)
}

# The vendor last: prices that wait for a client to arrive would show up as huge latencies.
start observation org.starquake.observe.ObservationServiceMain "$observation" 8080 dashboard/public
start client org.starquake.client.ClientSimMain "aeron:udp?endpoint=localhost:0|control=localhost:40004|$stream"
start engine org.starquake.engine.PricingMain 1 "aeron:udp?control=localhost:40004|$stream" 1,2,3,4 \
    "aeron:udp?endpoint=localhost:0|control=localhost:40002|$stream" "$observation"
start feed-handler org.starquake.feed.FeedHandlerMain 1 'aeron:udp?endpoint=localhost:40001' 1001 \
    "aeron:udp?control=localhost:40002|$stream" "$observation"
sleep 3
start vendor org.starquake.vendor.VendorSimMain "$ticks"

echo "Dashboard: $url   ($ticks ticks a second, logs in $logs, Ctrl-C to stop)"
if [[ -z ${NO_OPEN:-} ]] && command -v open >/dev/null; then
    open "$url"
fi

# If one process dies, say so and stop the rest, rather than show half a pipeline.
while sleep 1; do
    for pid in "${pids[@]}"; do
        if ! kill -0 "$pid" 2>/dev/null; then
            echo "A process has stopped. See $logs." >&2
            exit 1
        fi
    done
done
