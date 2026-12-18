# Performance Tests

## Structure

| Directory | Contents |
|-----------|----------|
| `mqtt/` | Python MQTT load tests (`loadTest_01–04.py`) |
| `jmeter/` | JMeter test plan |
| `mappings/` | Mapping definition files for C8Y import |
| `profiler/` | Local JVM profiling — service launcher, HTTP load tests, setup |
| `graalvm-memory/` | Consolidated GraalVM / Smart Function memory results (live set, context pool, Engine retention, `atob`/`btoa`) with the scripts that produce them — see [graalvm-memory/RESULTS.md](graalvm-memory/RESULTS.md) and [graalvm-memory/README-live-set-measurement.md](graalvm-memory/README-live-set-measurement.md) |

## Quick start

See **[profiler/TEST.md](profiler/TEST.md)** for the full profiling workflow.

### MQTT load tests

See **[mqtt/README.md](mqtt/README.md)** for full details (options, auth modes).

```bash
pip install -r requirements.txt
eval $(c8y sessions login)

# JSONata via MQTT
python3 mqtt/loadTest_03.py

# Smart Function via MQTT, targeting 250 msg/s aggregate
python3 mqtt/loadTest_04.py --total-tps 250
```

### Local HTTP profiling

```bash
cd profiler
./test-dynamic-mapper.sh   # start service
./setup.sh                 # one-time: create device + load mapping
./regression-suite.sh main      # fixed scenarios -> results/main.json (percentiles, JFR, heap)
python3 bench.py compare results/main.json results/mybranch.json   # exit 1 on regression
```

Scenarios `test-inbound-request_04/05.json` are pure-compute Smart Function baselines (no inventory), added to
track Smart Function performance across PRs.
