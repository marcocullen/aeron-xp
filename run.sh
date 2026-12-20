#!/bin/bash
# Runs the whole pipeline natively and opens the dashboard and the control panel. Ctrl-C stops all of it.
#   ./run.sh [ticksPerSecond]      200,000 by default. Logs are in build/run/
#   LOW_LATENCY=1 ./run.sh         no thread on the price's path sleeps. Needs 6 free cores
#   NO_OPEN=1 ./run.sh             do not open a browser
#   DASHBOARD_PORT=9082 CONTROL_PORT=9081 ./run.sh    if 8082 or 8081 is taken
# What the desk sets is kept in state/control, also over a rebuild. Remove it to start with the standard settings.
set -euo pipefail
cd "$(dirname "$0")"

ticks=${1:-200000}
dashboard_port=${DASHBOARD_PORT:-8082}
control_port=${CONTROL_PORT:-8081}
dashboard=http://localhost:$dashboard_port/
panel=http://localhost:$control_port/control/
if [[ $dashboard_port != 8082 || $control_port != 8081 ]]; then
    # The pages link to each other, and expect the usual ports unless told.
    dashboard+="?other=$control_port"
    panel+="?other=$dashboard_port"
fi
logs=build/run
stream='control-mode=dynamic'
observation='aeron:udp?endpoint=localhost:40010'
house='aeron:udp?endpoint=localhost:40021'

check_free() {
    if lsof -nP -iTCP:"$2" -sTCP:LISTEN >/dev/null 2>&1; then
        echo "Port $2 is in use. Is it already running? If it is another program, set $1 to a free port." >&2
        exit 1
    fi
}
check_free DASHBOARD_PORT "$dashboard_port"
check_free CONTROL_PORT "$control_port"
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

# If one process dies, say so and stop the rest, rather than show half a pipeline.
check_alive() {
    for pid in "${pids[@]}"; do
        if ! kill -0 "$pid" 2>/dev/null; then
            echo "A process has stopped. See $logs." >&2
            exit 1
        fi
    done
}

# The vendor last: prices that wait for a client to arrive would show up as huge latencies.
start observation org.starquake.observe.ObservationServiceMain "$observation" "$dashboard_port" dashboard/public
start control org.starquake.control.ControlMain "aeron:udp?control=localhost:40020|$stream" "$house" \
    "aeron:udp?endpoint=localhost:0|control=localhost:40004|$stream" 'aeron:udp?endpoint=localhost:40023' \
    127.0.0.1 "$control_port" dashboard/public state/control
start client org.starquake.client.ClientSimMain "aeron:udp?endpoint=localhost:0|control=localhost:40004|$stream"
start engine org.starquake.engine.PricingMain 1 "aeron:udp?control=localhost:40004|$stream" 1-28 \
    "aeron:udp?endpoint=localhost:0|control=localhost:40002|$stream" "$observation" \
    "aeron:udp?endpoint=localhost:0|control=localhost:40020|$stream" "$house"
start feed-handler org.starquake.feed.FeedHandlerMain 1 'aeron:udp?endpoint=localhost:40001' 1001 \
    "aeron:udp?control=localhost:40002|$stream" "$observation"
sleep 3
# Another pipeline holds the UDP ports, whatever our web ports are. Find out before our vendor sends it ticks.
check_alive
start vendor org.starquake.vendor.VendorSimMain "$ticks"

echo "Dashboard:     $dashboard"
echo "Control panel: $panel"
echo "$ticks ticks a second, logs in $logs, Ctrl-C to stop"
if [[ -z ${NO_OPEN:-} ]] && command -v open >/dev/null; then
    # One at a time, as Linux's open takes only one. Without a browser the pipeline still runs.
    for page in "$dashboard" "$panel"; do
        open "$page" >/dev/null 2>&1 || echo "Could not open $page" >&2
    done
fi

while sleep 1; do
    check_alive
done
