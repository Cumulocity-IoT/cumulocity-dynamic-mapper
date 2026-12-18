#!/bin/bash
# Usage: test-generator.sh <request-file> [iterations] [report-interval] [delay-ms]
# Thin wrapper kept for the old argument order. The work is done by bench.py (keep-alive
# connection, percentiles, result validation). report-interval and delay-ms are ignored:
# a delay between requests only adds idle time and noise to the measurement.
DIR="$(cd "$(dirname "$0")" && pwd)"
[ -z "$1" ] && { echo "Usage: $0 <request-file> [iterations]  (see: python3 bench.py run -h)"; exit 1; }
exec python3 "${DIR}/bench.py" run "$1" -n "${2:-1000}" --rounds 1 -w "${WARMUP:-100}" --label "${LABEL:-adhoc-$(date +%H%M%S)}" ${PID:+--pid "$PID"}
