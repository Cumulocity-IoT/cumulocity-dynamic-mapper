# Local Performance Profiling — Run Guide

## Directory layout

```
profiler/
  bench.py                       Benchmark + compare tool (python3, stdlib only)
  regression-suite.sh            Fixed scenario set -> results/<label>.json
  test-dynamic-mapper.sh         Start the service with JVM profiling flags
  setup.sh                       One-time setup: device + mapping (only for request_03)
  test-generator.sh              Wrapper around bench.py (old argument order)
  warmup-outbound.sh             Wrapper around bench.py
  test-inbound-request_01.json   Java extension mapping (EXTENSION_JAVA, not a Smart Function)
  test-inbound-request_02.json   JSONata mapping
  test-inbound-request_03.json   Smart Function, inventory enrichment (needs setup.sh)
  test-inbound-request_04.json   Smart Function, pure compute, small payload   <- baseline
  test-inbound-request_05.json   Smart Function, pure compute, 200 readings    <- baseline
  test-outbound-request_01.json  Outbound EMU meter mapping
```

---

## Prerequisites

- `go-c8y-cli` session active: `eval $(c8y sessions login)`
- JAR built: `cd dynamic-mapper-service && mvn clean package -DskipTests`
- JDK 25 (the launcher script finds it via `JAVA_HOME`, SDKMAN or Homebrew)
- python3 (3.8+); no extra packages
- Scenarios 04 and 05 need no `setup.sh`; only 03 does

---

## Step 0 — Start the service

```bash
./test-dynamic-mapper.sh
```

Profiles `memtest,dev` are activated. Credentials are read from `application-dev.properties`.
The PID and JFR attach command are printed at startup.

---

## Step 1 — One-time setup

Run once (or after a tenant reset) to create the test device and load the Smart Function mapping:

```bash
./setup.sh
```

This:
- Creates device **Sensor Berlin 01** with `c8y_Sensor.type.voltage=true`
- Binds external ID `sensor-berlin-01` (type `c8y_Serial`)
- Loads `test-inbound-mapping_03.json` into the local service
- Writes `.generated/test-inbound-request_03.json` (git-ignored) with the real device ID; the tracked file stays untouched and `bench.py` picks the generated one automatically

---

## Step 2 — Measure

```bash
python3 bench.py run test-inbound-request_04.json -n 1000 --rounds 3 --label mybranch
# or the whole fixed set, with JFR + heap-after-GC when the service was started by test-dynamic-mapper.sh:
./regression-suite.sh mybranch
```

Each run warms up (`-w`, default 300, unmeasured), then measures `--rounds` rounds of `-n` requests and
writes `results/<label>.json` (p50/p90/p99, throughput, drift, git sha, JVM). With `--pid <PID>` it also
records a JFR file per scenario and the heap after a full GC before and after the run.

A request only counts as valid when HTTP 200, `errors` is empty and the number of generated requests
matches the first reply. A mapping that fails or returns `[]` makes the run fail instead of looking fast.

## Step 3 — Compare against a baseline

```bash
git checkout main && mvn clean package -DskipTests && ./test-dynamic-mapper.sh      # terminal 1
./regression-suite.sh main                                                          # terminal 2
# stop the service, check out the branch under test, rebuild, restart, then:
./regression-suite.sh mybranch
python3 bench.py compare results/main.json results/mybranch.json                    # exit 1 on > 15% p50/p90
```

Use the same machine, the same JVM flags and nothing else running. The `noise` line in the output
is the spread of p50 across rounds; a delta below it means nothing. Repeat a surprising result.

### Finding the PR that slowed Smart Functions down

Run the suite at the last known good commit and at `HEAD`, then bisect on the p50 of scenario 04/05.
`bench.py compare` returns a non-zero exit code on regression, so it fits `git bisect run` (build,
start the service, `regression-suite.sh`, `compare` against the good baseline, stop the service).

Reading the scenarios:

| Scenario | Slow compared to baseline means |
|----------|----------------------------------|
| 04 (small, compute only) | fixed per-message cost grew: context acquire/reset, binding setup, host-access proxies, payload or result conversion, logging |
| 05 (200 readings) | cost per element grew: payload or result conversion, interpreter-visible helpers |
| 03 (inventory enrichment) vs 04 | the difference is inventory lookup and enrichment, not GraalVM |
| 02 (JSONata) | stays flat while 04 grows: the regression is in Smart Function specific code, not in the shared pipeline |

The runtime is interpreter-only (no Graal JIT, see [../graalvm-memory/RESULTS.md](../graalvm-memory/RESULTS.md)),
so any extra work done in JavaScript or through a host-access proxy costs real time on every call.

### Limits of this endpoint

`/test/mapping` runs one cold pass per call in-process: runs of a tenant are serialized, and the mock
identity and inventory caches are cleared around every run. It measures the processing cost of one message,
not cache hit behaviour, connector I/O or concurrency. For end-to-end throughput use the MQTT tests below.

---

## Step 4 — Analyse the JFR file

Open `results/<label>-<scenario>.jfr` in **JDK Mission Control** (`jmc`), or from the CLI:

```bash
jfr print --events jdk.ExecutionSample results/mybranch-test-inbound-request_04.json.jfr | grep 'at ' | sort | uniq -c | sort -rn | head -30
jfr summary results/mybranch-test-inbound-request_04.json.jfr
```

Compare the hottest frames of the baseline and the candidate recording. `-XX:+DebugNonSafepoints` is set by
`test-dynamic-mapper.sh`, so the sampling is not biased to safepoints. Memory: `jcmd <PID> GC.heap_info`.

---

## What to look for

| Goal | Approach |
|------|----------|
| Memory leaks | `bench.py run -n 5000 --pid <PID>`: heap after GC before/after, and `drift` within a round |
| Latency hotspots | `bench.py` percentiles; flame graph in JMC |
| CPU hotspots | JFR → Method Profiling view |
| GC pressure | `/tmp/gc-logs/gc_<timestamp>.log` or JMC → GC view |

---

## MQTT load tests (optional)

For end-to-end throughput tests via the broker:

```bash
# JSONata mapping
python3 ../mqtt/loadTest_03.py

# Smart Function mapping
python3 ../mqtt/loadTest_04.py
```

Requires `C8Y_TENANT`, `C8Y_USERNAME`, and `C8Y_HEADER_AUTHORIZATION` in the environment (set by `c8y sessions login`).
