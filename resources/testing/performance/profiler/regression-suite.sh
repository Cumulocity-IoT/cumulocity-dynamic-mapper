#!/bin/bash
# Usage: regression-suite.sh <label> [extra bench.py args]
# Runs the fixed Smart Function / JSONata / outbound scenarios and writes results/<label>.json.
# Then compare with:  python3 bench.py compare results/<baseline>.json results/<label>.json
# Set PID (or start the service with test-dynamic-mapper.sh, which writes the pid file) to also
# capture JFR and heap-after-GC.
DIR="$(cd "$(dirname "$0")" && pwd)"
LABEL="${1:?label required, e.g. a branch or commit name}"; shift
PID_FILE="${DM_PID_FILE:-/tmp/dynamic-mapper-profiler.pid}"
[ -z "${PID}" ] && [ -f "${PID_FILE}" ] && PID=$(cat "${PID_FILE}")
kill -0 "${PID:-0}" 2>/dev/null || PID=""
# The outbound fixture is not part of the default set: its embedded decoder passes an object to
# context.logMessage(), which fails on Smart Function contexts. Add it with INCLUDE_OUTBOUND=1.
SCENARIOS="test-inbound-request_04.json test-inbound-request_05.json test-inbound-request_02.json"
[ -n "${INCLUDE_OUTBOUND}" ] && SCENARIOS="${SCENARIOS} test-outbound-request_01.json"
exec python3 "${DIR}/bench.py" run ${SCENARIOS} \
  --label "${LABEL}" ${PID:+--pid "$PID" --idle-seconds "${IDLE_SECONDS:-45}"} "$@"
