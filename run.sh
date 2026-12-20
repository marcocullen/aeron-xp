#!/bin/bash
# Runs the whole pipeline natively and opens its pages: the dashboard, the control panel and the one that asks for quotes.
# Ctrl-C stops all of it.
#   ./run.sh [ticksPerSecond]      200,000 by default. Logs are in build/run/
#   LOW_LATENCY=1 ./run.sh         no thread on the price's path sleeps. Needs 6 free cores
#   NO_OPEN=1 ./run.sh             do not open a browser
#   DASHBOARD_PORT=9082 CONTROL_PORT=9081 RFQ_PORT=9083 ./run.sh    if 8082, 8081 or 8083 is taken
#   LIST=1 ./run.sh                start nothing, print what would be. ./measure-rfq.sh starts the same pipeline from that
# What the desk sets is kept in state/control, also over a rebuild. Remove it to start with the standard settings.
# One of the two RFQ instances may be killed to see the other one take over. It is started again after a moment.
set -euo pipefail
cd "$(dirname "$0")"

ticks=${1:-200000}
dashboard_port=${DASHBOARD_PORT:-8082}
control_port=${CONTROL_PORT:-8081}
rfq_port=${RFQ_PORT:-8083}
state=${STATE_DIR:-state/control}

# The pages link to each other, and expect the usual ports unless told of the others.
page() {
    local own=$1 url=$2 told=''
    [[ $own == dashboard || $dashboard_port == 8082 ]] || told+="&dashboard=$dashboard_port"
    [[ $own == control || $control_port == 8081 ]] || told+="&control=$control_port"
    [[ $own == rfq || $rfq_port == 8083 ]] || told+="&rfq=$rfq_port"
    echo "$url${told:+?${told#&}}"
}
dashboard=$(page dashboard "http://localhost:$dashboard_port/")
panel=$(page control "http://localhost:$control_port/control/")
clients=$(page control "http://localhost:$control_port/control/clients/")
ask=$(page rfq "http://localhost:$rfq_port/rfq/")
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
if [[ -z ${LIST:-} ]]; then
    check_free DASHBOARD_PORT "$dashboard_port"
    check_free CONTROL_PORT "$control_port"
    check_free RFQ_PORT "$rfq_port"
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
# Where Media Drivers keep their buffers.
if [[ -d /dev/shm ]]; then
    shared=/dev/shm
else
    shared=${TMPDIR:-/tmp}
fi

pids=()
# By instance, and when each was started.
rfq_pids=()
rfq_since=()
stop_all() {
    trap - EXIT INT TERM HUP
    kill ${pids[@]+"${pids[@]}"} ${rfq_pids[@]+"${rfq_pids[@]}"} 2>/dev/null || true
    wait
    # Whatever could not clean up after itself, because it was killed.
    rm -rf "$shared/aeron-xp-$$"-*
    echo "Stopped."
}
if [[ -z ${LIST:-} ]]; then
    ./gradlew -q shadowJar
    mkdir -p "$logs"
    trap stop_all EXIT
    trap 'exit 0' INT TERM HUP
fi

# start <name> <heap> <main class> <arguments>. Each has all the heap it needs and no more, so that the memory of the whole
# pipeline is known. The name becomes part of its Media Driver's directory: see stop_all.
start() {
    local name=$1 heap=$2
    shift 2
    local command=(java "${jvm[@]}" "-Xms$heap" "-Xmx$heap" "-Duser.name=xp-$$-$name" -cp build/libs/aeron-app-0.0.1-all.jar "$@")
    if [[ -n ${LIST:-} ]]; then
        printf '%s' "$name"
        printf '\t%s' "${command[@]}"
        echo
        return
    fi
    "${command[@]}" >>"$logs/$name.log" 2>&1 &
    pids+=($!)
}

start_rfq() {
    local id=$1
    start "rfq-$id" 128m org.starquake.rfq.RfqServiceMain "$id" \
        "aeron:udp?endpoint=localhost:0|control=localhost:40004|$stream" \
        "aeron:udp?endpoint=localhost:0|control=localhost:40020|$stream" 'aeron:udp?endpoint=localhost:40023' \
        "aeron:udp?endpoint=localhost:4003$id" "aeron:udp?control-mode=response|control=localhost:4004$id" "$observation" true
    if [[ -z ${LIST:-} ]]; then
        # Not one of those that nothing works without.
        unset "pids[$((${#pids[@]} - 1))]"
        rfq_pids[$id]=$!
        rfq_since[$id]=$SECONDS
    fi
}

# If one process dies, say so and stop the rest, rather than show half a pipeline.
check_alive() {
    for pid in "$@"; do
        if ! kill -0 "$pid" 2>/dev/null; then
            echo "A process has stopped. See $logs." >&2
            exit 1
        fi
    done
}

# The other one answers meanwhile. One that does not live is no accident, so then everything stops.
check_rfq() {
    local id
    for id in 1 2; do
        if ! kill -0 "${rfq_pids[$id]}" 2>/dev/null; then
            if ((SECONDS - rfq_since[$id] < 10)); then
                check_alive "${rfq_pids[$id]}"
            fi
            echo "rfq-$id has stopped, and the other instance answers. Starting it again."
            rm -rf "$shared/aeron-xp-$$-rfq-$id"-*
            start_rfq "$id"
        fi
    done
}

[[ -n ${LIST:-} ]] || rm -f "$logs"/*.log
# The vendor last: prices that wait for a client to arrive would show up as huge latencies.
start observation 256m org.starquake.observe.ObservationServiceMain "$observation" "$dashboard_port" dashboard/public
start control 256m org.starquake.control.ControlMain "aeron:udp?control=localhost:40020|$stream" "$house" \
    "aeron:udp?endpoint=localhost:0|control=localhost:40004|$stream" 'aeron:udp?endpoint=localhost:40023' \
    127.0.0.1 "$control_port" dashboard/public "$state"
start client 128m org.starquake.client.ClientSimMain "aeron:udp?endpoint=localhost:0|control=localhost:40004|$stream"
start_rfq 1
start_rfq 2
start gateway 128m org.starquake.gateway.GatewayMain 'aeron:udp?endpoint=localhost:40031,aeron:udp?endpoint=localhost:40032' \
    'aeron:udp?control-mode=response|control=localhost:40041,aeron:udp?control-mode=response|control=localhost:40042' \
    "aeron:udp?endpoint=localhost:0|control=localhost:40020|$stream" 127.0.0.1 "$rfq_port" dashboard/public
start engine 256m org.starquake.engine.PricingMain 1 "aeron:udp?control=localhost:40004|$stream" 1-28 \
    "aeron:udp?endpoint=localhost:0|control=localhost:40002|$stream" "$observation" \
    "aeron:udp?endpoint=localhost:0|control=localhost:40020|$stream" "$house"
start feed-handler 256m org.starquake.feed.FeedHandlerMain 1 'aeron:udp?endpoint=localhost:40001' 1001 \
    "aeron:udp?control=localhost:40002|$stream" "$observation"
if [[ -z ${LIST:-} ]]; then
    sleep 3
    # Another pipeline holds the UDP ports, whatever our web ports are. Find out before our vendor sends it ticks.
    check_alive "${pids[@]}" "${rfq_pids[@]}"
fi
start vendor 128m org.starquake.vendor.VendorSimMain "$ticks"
[[ -z ${LIST:-} ]] || exit 0

echo "Dashboard:       $dashboard"
echo "Control panel:   $panel"
echo "Clients:         $clients"
echo "Ask for a quote: $ask"
echo "$ticks ticks a second, logs in $logs, Ctrl-C to stop"
if [[ -z ${NO_OPEN:-} ]] && command -v open >/dev/null; then
    # One at a time, as Linux's open takes only one. Without a browser the pipeline still runs.
    for page in "$dashboard" "$panel" "$ask"; do
        open "$page" >/dev/null 2>&1 || echo "Could not open $page" >&2
    done
fi

while sleep 1; do
    check_alive "${pids[@]}"
    check_rfq
done
