#!/bin/bash
# Usage: measure-ref.sh <git-ref> [label]
# Builds <git-ref> in a worktree (/tmp/dm-<ref>), starts it with this checkout's launcher, runs the
# suite against it, stops it, and writes results/<label>.json (label defaults to the ref).
# Needs MAPPER_TENANT / MAPPER_USER / MAPPER_PASSWORD (or MAPPER_TOKEN) in the environment, and the
# tenant's "Store service logs" setting in the state you want to compare (keep it the same for every ref).
# WT_SUFFIX / PRE_BUILD: build a patched variant of a ref in its own worktree (see the histogram A/B in TEST.md).
# MVN_ARGS: extra Maven arguments for the build, e.g. MVN_ARGS="-Dgraalvm.js.version=25.4.4.1.1" to build a ref with another GraalJS.
# Afterwards: python3 bench.py compare results/v6.5.2.json results/<label>.json
set -u
REF="${1:?git ref required, e.g. v6.6.1}"; LABEL="${2:-$REF}"
DIR="$(cd "$(dirname "$0")" && pwd)"; ROOT="$(cd "${DIR}/../../../.." && pwd)"
WT="/tmp/dm-${REF//\//_}"; LOG="/tmp/dm-${REF//\//_}.log"
export JAVA_HOME="${JAVA_HOME:-$HOME/.sdkman/candidates/java/25.0.3-zulu}"
MVN="$(command -v mvn || echo /opt/homebrew/bin/mvn)"

# REF=current: use the JAR already built in this checkout (no worktree, no build).
# An existing /tmp/dm-<ref without leading v> worktree (e.g. /tmp/dm-6.5.2) is reused.
if [ "${REF}" = "current" ]; then WT="${ROOT}"; fi
[ -d "/tmp/dm-${REF#v}" ] && [ "${REF}" != "current" ] && WT="/tmp/dm-${REF#v}"
# WT_SUFFIX: separate worktree (and JAR) for a variant of the same ref, e.g. a patched build.
[ -n "${WT_SUFFIX:-}" ] && WT="/tmp/dm-${REF//\//_}-${WT_SUFFIX}"
[ -d "${WT}" ] || git -C "${ROOT}" worktree add "${WT}" "${REF}" || exit 1
JAR=$(ls "${WT}"/dynamic-mapper-service/target/dynamic-mapper-service-*.jar 2>/dev/null | grep -v -- '-classes' | head -1)
if [ -z "${JAR}" ]; then
    # PRE_BUILD: shell snippet run in the worktree before the build (patch the sources for an A/B variant).
    [ -n "${PRE_BUILD:-}" ] && { echo "PRE_BUILD in ${WT}: ${PRE_BUILD}"; (cd "${WT}" && eval "${PRE_BUILD}") || exit 1; }
    echo "Building ${REF} (several minutes) ..."
    (cd "${WT}" && "${MVN}" -q clean package -DskipTests ${MVN_ARGS:-}) || { echo "build failed"; exit 1; }
    JAR=$(ls "${WT}"/dynamic-mapper-service/target/dynamic-mapper-service-*.jar | grep -v -- '-classes' | head -1)
fi
echo "JAR: ${JAR}"

SERVICE_JAR="${JAR}" "${DIR}/test-dynamic-mapper.sh" > "${LOG}" 2>&1 &
LAUNCHER=$!
echo "Waiting for the service (log: ${LOG}) ..."
for i in $(seq 1 120); do
    grep -q -E 'Started .* in [0-9.]+ seconds' "${LOG}" 2>/dev/null && break
    kill -0 "${LAUNCHER}" 2>/dev/null || { echo "service exited, see ${LOG}"; exit 1; }
    sleep 2
done
grep -q -E 'Started .* in [0-9.]+ seconds' "${LOG}" || { echo "service did not start in time, see ${LOG}"; kill "${LAUNCHER}"; exit 1; }
sleep 30   # tenant initialisation and JIT settling after startup, so idle CPU is not startup noise

"${DIR}/regression-suite.sh" "${LABEL}" -w 2000 -n 2000
RC=$?

PID=$(cat /tmp/dynamic-mapper-profiler.pid 2>/dev/null)
[ -n "${PID}" ] && kill "${PID}" 2>/dev/null
wait "${LAUNCHER}" 2>/dev/null
echo "Done (exit ${RC}). Compare: python3 bench.py compare results/v6.5.2.json results/${LABEL}.json"
exit ${RC}
