#!/bin/bash
# Usage: warmup-outbound.sh [request-file] [iterations]
# Warm-up is now part of every bench.py run (-w). This wrapper only exercises a request file.
DIR="$(cd "$(dirname "$0")" && pwd)"
exec python3 "${DIR}/bench.py" run "${1:-test-outbound-request_01.json}" -w "${2:-50}" -n 1 --rounds 1 --label warmup --out-dir "${TMPDIR:-/tmp}/bench-warmup"
