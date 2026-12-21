#!/usr/bin/env python3
"""Regression benchmark for the dynamic-mapper /test/mapping endpoint (stdlib only).

  bench.py run  <request-file>... [-w 200] [-n 2000] [--rounds 3] [--label NAME] [--pid PID]
  bench.py compare <baseline.json> <candidate.json> [--threshold 15]

Why this replaces the curl loop in test-generator.sh
  * One keep-alive connection. The curl loop paid a process spawn, TLS-less connect, sed and
    python per request, which is the same order of magnitude as a warm Smart Function call.
  * Percentiles (p50/p90/p99), not only avg/min/max. A regression often shows in p50 first.
  * A request only counts as OK when the mapping really ran: HTTP 200 AND an empty `errors` list
    AND the same number of generated requests as the first reply. HTTP 200 alone also passes for a
    mapping that failed or silently returned [], which is the fast "improvement" you do not want.
  * Several rounds, reported per round, plus the drift between the first and last quarter of a
    round. Slow degradation (leak, growing cache, context churn) shows up as drift.
  * Optional JFR + heap-after-GC capture around the measured phase (--pid).
  * Machine-readable result file with git sha and JVM info, and a `compare` command that exits
    non-zero on a regression, so it works in CI and with `git bisect run`.

Auth: MAPPER_TENANT / MAPPER_USER / MAPPER_PASSWORD of a user with a Dynamic Mapper admin or create role
(falls back to the C8Y_* session variables). Service URL: MAPPER_URL (default http://localhost:8080).

The endpoint serializes runs per tenant and clears the mock identity/inventory caches around each
run, so it measures one cold in-process pipeline pass. Concurrency would only measure lock
contention, so there is none here. For concurrent, end-to-end throughput use ../mqtt/loadTest_04.py.
"""
import argparse, base64, http.client, json, math, os, re, statistics, subprocess, sys, time
from datetime import datetime, timezone
from urllib.parse import urlparse

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "../../../.."))
ENDPOINT = "/test/mapping"


def safe_label(label):
    """Filename-safe form of a label (a branch such as fix/latency must not create a sub-directory)."""
    return re.sub(r"[^A-Za-z0-9._-]+", "_", label).strip("._") or "run"


def sh(cmd, **kw):
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=kw.pop("timeout", 60), **kw).stdout.strip()
    except Exception:
        return ""


def auth_header():
    """Credentials of a user that holds ROLE_DYNAMIC_MAPPER_ADMIN or _CREATE (the endpoint requires one).

    Order: MAPPER_TOKEN / C8Y_TOKEN (Bearer), MAPPER_TENANT/USER/PASSWORD, then the c8y session (C8Y_TENANT/C8Y_USER/C8Y_PASSWORD),
    then the microservice bootstrap user. The bootstrap user holds no mapper role and gets 403.
    """
    tok = os.environ.get("MAPPER_TOKEN") or os.environ.get("C8Y_TOKEN")
    if tok:  # JWT from `eval $(c8y sessions login)` or from the UI; works for SSO / 2FA users
        return "Bearer " + tok.removeprefix("Bearer ").strip()
    for pre in ("MAPPER", "C8Y"):
        tenant, user, pw = (os.environ.get(f"{pre}_{k}") for k in ("TENANT", "USER", "PASSWORD"))
        if tenant and user and pw:
            return "Basic " + base64.b64encode(f"{tenant}/{user}:{pw}".encode()).decode()
    svc = os.environ.get("MAPPER_SERVICE", "dynamic-mapper-service")
    out = sh(["c8y", "microservices", "getBootstrapUser", "--id", svc, "--output", "json"], stdin=subprocess.DEVNULL)
    if not out:
        sys.exit("ERROR: no credentials. Set MAPPER_TENANT/MAPPER_USER/MAPPER_PASSWORD for a user with a Dynamic Mapper role.")
    print("note: using the bootstrap user, which usually gets HTTP 403 on /test/mapping", file=sys.stderr)
    j = json.loads(out)
    return "Basic " + base64.b64encode(f"{j['tenant']}/{j['name']}:{j['password']}".encode()).decode()


def pct(sorted_vals, p):
    if not sorted_vals:
        return float("nan")
    k = (len(sorted_vals) - 1) * p / 100
    lo, hi = math.floor(k), math.ceil(k)
    return sorted_vals[lo] + (sorted_vals[hi] - sorted_vals[lo]) * (k - lo)


def summarize(lat):
    s = sorted(lat)
    q = max(1, len(lat) // 4)
    first, last = statistics.median(lat[:q]), statistics.median(lat[-q:])
    return {
        "n": len(lat), "mean": statistics.fmean(lat), "stdev": statistics.pstdev(lat),
        "min": s[0], "p50": pct(s, 50), "p90": pct(s, 90), "p99": pct(s, 99), "max": s[-1],
        "drift_pct": (last - first) / first * 100 if first else 0.0,  # last-quarter vs first-quarter median
    }


class Client:
    def __init__(self, base, auth):
        u = urlparse(base)
        self.cls = http.client.HTTPSConnection if u.scheme == "https" else http.client.HTTPConnection
        self.host, self.port = u.hostname, u.port
        self.prefix = u.path.rstrip("/")  # keep a context path in MAPPER_URL, e.g. https://host/service/dynamic-mapper-service
        self.headers = {"accept": "application/json", "content-type": "application/json", "Authorization": auth}
        self.conn = None

    def post(self, body):
        for attempt in (0, 1):
            try:
                if self.conn is None:
                    self.conn = self.cls(self.host, self.port, timeout=120)
                t0 = time.perf_counter()
                self.conn.request("POST", self.prefix + ENDPOINT, body=body, headers=self.headers)
                r = self.conn.getresponse()
                data = r.read()
                return r.status, data, (time.perf_counter() - t0) * 1000
            except (http.client.HTTPException, OSError):
                self.conn = None
                if attempt:
                    raise


def check(status, data):
    """Return (ok, n_requests, reason)."""
    if status != 200:
        return False, -1, f"HTTP {status}"
    try:
        j = json.loads(data)
    except ValueError:
        return False, -1, "non-JSON reply"
    errs = j.get("errors") or []
    if errs:
        return False, len(j.get("requests") or []), str(errs[0])[:200]
    return True, len(j.get("requests") or []), ""


def jcmd(pid, *args):
    return sh(["jcmd", str(pid), *args], timeout=120)


def cpu_seconds(pid):
    """CPU time consumed so far by the service process (user+system, all threads incl. GC and JIT)."""
    out = sh(["ps", "-o", "cputime=", "-p", str(pid)])
    if not out:
        return None
    secs = 0.0
    for part in out.strip().split(":"):
        secs = secs * 60 + float(part)
    return secs


def idle_cpu_pct(pid, seconds):
    """Average CPU use of the service with no traffic, in percent of one core."""
    c0 = cpu_seconds(pid)
    t0 = time.time()
    time.sleep(seconds)
    c1 = cpu_seconds(pid)
    return None if c0 is None or c1 is None else round((c1 - c0) / (time.time() - t0) * 100, 2)


def heap_used_mb(pid):
    """Heap in use after a full GC, parsed from GC.heap_info ('... total 123K, used 45K ...')."""
    jcmd(pid, "GC.run")
    import re
    tot = 0.0
    for m in re.finditer(r"used (\d+)([KM])", jcmd(pid, "GC.heap_info")):
        tot += int(m.group(1)) / (1024 if m.group(2) == "K" else 1)
        break  # first heap line (G1 total); region lines follow and would double count
    return round(tot, 1)


class ScenarioError(Exception):
    pass


def run_scenario(client, name, body, warmup, iters, rounds, pid, jfr_dir, label, want=None, allow_empty=False):
    print(f"\n== {name}  (warmup {warmup}, {rounds} x {iters})")
    expected = None
    for i in range(warmup):
        st, data, _ = client.post(body)
        ok, nreq, why = check(st, data)
        if not ok:
            hint = ""
            if why == "HTTP 401":
                hint = ("\n401 = the platform rejected the credentials (wrong tenant/user/password, or Basic auth not allowed, e.g. SSO/2FA). "
                        "Try a token: export MAPPER_TOKEN=<JWT>  (c8y sessions login sets C8Y_TOKEN).")
            elif why == "HTTP 403":
                hint = "\n403 = authenticated but missing ROLE_DYNAMIC_MAPPER_ADMIN / _CREATE (the bootstrap user has no mapper role)."
            raise ScenarioError(f"ERROR: warmup request {i + 1} failed: {why}{hint}\nThe scenario is not valid; fix it before measuring.")
        expected = nreq  # last warmup reply wins: the first call may also create the test device
    if expected is None:
        st, data, _ = client.post(body)
        ok, expected, why = check(st, data)
        if not ok:
            raise ScenarioError(f"ERROR: {why}")
    if want is not None and expected != want:
        raise ScenarioError(f"ERROR: expected {want} generated request(s) per message, the mapping produced {expected}")
    if expected == 0 and not allow_empty:
        raise ScenarioError("ERROR: the mapping generated 0 requests, so it did no work (a broken mapping looks like this). "
                            "Pass --allow-empty if that is the intended result for this scenario.")
    print(f"   expected result: {expected} request(s) per message")

    res = {"expected_requests": expected, "rounds": [], "heap_mb_before": None, "heap_mb_after": None, "jfr": None}
    if pid:
        res["heap_mb_before"] = heap_used_mb(pid)
        res["jfr"] = os.path.join(jfr_dir, f"{safe_label(label)}-{name}.jfr")
        jcmd(pid, "JFR.start", "name=bench", "settings=profile", f"filename={res['jfr']}")
    all_lat, bad, reasons = [], 0, {}
    cpu0 = cpu_seconds(pid) if pid else None
    for r in range(rounds):
        lat = []
        t0 = time.perf_counter()
        for _ in range(iters):
            st, data, ms = client.post(body)
            ok, nreq, why = check(st, data)
            if ok and nreq != expected:
                ok, why = False, f"result changed: {nreq} requests, expected {expected}"
            if ok:
                lat.append(ms)
            else:
                bad += 1
                reasons[why] = reasons.get(why, 0) + 1
        wall = time.perf_counter() - t0
        if not lat:
            if pid:
                jcmd(pid, "JFR.stop", "name=bench")  # do not leave the recording running for the next scenario
            raise ScenarioError(f"ERROR: every request failed: {reasons}")
        s = summarize(lat)
        s["throughput_rps"] = len(lat) / wall
        res["rounds"].append(s)
        all_lat += lat
        print(f"   round {r + 1}: p50={s['p50']:.2f} p90={s['p90']:.2f} p99={s['p99']:.2f} max={s['max']:.1f} ms"
              f"  {s['throughput_rps']:.0f} req/s  drift={s['drift_pct']:+.1f}%")
    cpu1 = cpu_seconds(pid) if pid else None
    if cpu0 is not None and cpu1 is not None:
        res["cpu_ms_per_request"] = round((cpu1 - cpu0) * 1000 / (iters * rounds), 3)
        print(f"   CPU: {res['cpu_ms_per_request']} ms of service CPU per request")
    if pid:
        jcmd(pid, "JFR.stop", "name=bench")
        res["heap_mb_after"] = heap_used_mb(pid)
        print(f"   heap after GC: {res['heap_mb_before']} -> {res['heap_mb_after']} MB   JFR: {res['jfr']}")
    res["summary"] = summarize(all_lat)
    res["summary"]["p50_of_rounds"] = statistics.median(r["p50"] for r in res["rounds"])
    res["failed"], res["failure_reasons"] = bad, reasons
    if bad:
        print(f"   !! {bad} invalid response(s): {reasons}")
    return res


def cmd_run(a):
    pid = a.pid
    base = os.environ.get("MAPPER_URL", "http://localhost:8080")
    client = Client(base, auth_header())
    meta = {
        "label": a.label, "label_file": safe_label(a.label), "time": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "git_sha": sh(["git", "-C", ROOT, "rev-parse", "--short", "HEAD"]),
        "git_dirty": bool(sh(["git", "-C", ROOT, "status", "--porcelain", "--untracked-files=no"])),
        "git_branch": sh(["git", "-C", ROOT, "rev-parse", "--abbrev-ref", "HEAD"]),
        "host": os.uname().nodename, "cpus": os.cpu_count(),
        "jvm": jcmd(pid, "VM.version").replace("\n", " | ")[:300] if pid else None,
        "service_cmdline": jcmd(pid, "VM.command_line").replace("\n", " ")[-400:] if pid else None,  # which JAR was actually under test
        "jvm_flags": jcmd(pid, "VM.flags")[:600] if pid else None,
        "args": {"warmup": a.warmup, "iterations": a.iterations, "rounds": a.rounds},
    }
    out_dir = os.path.abspath(a.out_dir)
    os.makedirs(out_dir, exist_ok=True)
    if pid and a.idle_seconds:
        print(f"Measuring idle CPU for {a.idle_seconds}s (no traffic) ...")
        meta["idle_cpu_pct"] = idle_cpu_pct(pid, a.idle_seconds)
        print(f"   idle CPU: {meta['idle_cpu_pct']}% of one core")
    expect = {}
    for item in a.expect:
        k, _, v = item.partition("=")
        if not v.isdigit():
            sys.exit(f"ERROR: --expect wants NAME=COUNT, got {item!r}")
        expect[k] = int(v)
    scenarios = {}
    for f in a.requests:
        path = f if os.path.isabs(f) else os.path.join(HERE, f)
        gen = os.path.join(HERE, ".generated", os.path.basename(path))
        if not os.path.isabs(f) and os.path.exists(gen):  # written by setup.sh (real device ID)
            path = gen
        with open(path, "rb") as fh:
            body = fh.read()
        m = json.loads(body).get("mapping", {})
        meta.setdefault("mappings", {})[os.path.basename(path)] = f"{m.get('direction')}/{m.get('transformationType')}"
        sname = os.path.basename(path)
        try:
            scenarios[sname] = run_scenario(client, sname, body, a.warmup, a.iterations, a.rounds, pid, out_dir, a.label,
                                       expect.get(sname), a.allow_empty)
        except ScenarioError as ex:
            print(f"   SKIPPED: {ex}")
            scenarios[sname] = {"error": str(ex), "failed": 1}
    result = {"meta": meta, "scenarios": scenarios}
    out = os.path.join(out_dir, f"{safe_label(a.label)}.json")
    with open(out, "w") as fh:
        json.dump(result, fh, indent=2)
    print(f"\nResult written: {out}")
    return 1 if any(s["failed"] for s in scenarios.values()) else 0


def cmd_compare(a):
    for p in (a.baseline, a.candidate):
        if not os.path.exists(p):
            have = sorted(f for f in os.listdir(os.path.dirname(p) or ".") if f.endswith(".json")) if os.path.isdir(os.path.dirname(p) or ".") else []
            sys.exit(f"ERROR: {p} not found. Available result files: {', '.join(have) or 'none'}")
    b, c = (json.load(open(p)) for p in (a.baseline, a.candidate))
    bm, cm = b["meta"], c["meta"]
    for tag, m in (("baseline ", bm), ("candidate", cm)):
        cl = m.get("service_cmdline") or ""
        import re as _re
        j = _re.search(r"dynamic-mapper-service-[\w.\-]+\.jar", cl)
        m["_jar"] = j.group(0) if j else "?"
    print(f"service JARs: baseline={bm['_jar']}  candidate={cm['_jar']}  (git sha below is the benchmark checkout, not the service)")
    print(f"baseline : {bm['label']}  {bm['git_branch']}@{bm['git_sha']}{'+dirty' if bm['git_dirty'] else ''}")
    print(f"candidate: {cm['label']}  {cm['git_branch']}@{cm['git_sha']}{'+dirty' if cm['git_dirty'] else ''}")
    if bm["args"] != cm["args"] or bm.get("cpus") != cm.get("cpus"):
        print("note: run parameters or CPU count differ; treat the comparison with care")
    if bm.get("idle_cpu_pct") is not None and cm.get("idle_cpu_pct") is not None:
        print(f"idle CPU (no traffic, % of one core): baseline={bm['idle_cpu_pct']}  candidate={cm['idle_cpu_pct']}")
    # Latency of a failed, missing or differently-sized run says nothing: refuse to compare those.
    problems = []
    if not b["scenarios"] or not c["scenarios"]:
        problems.append("a result file has no scenarios")
    if set(b["scenarios"]) != set(c["scenarios"]):
        problems.append(f"scenario sets differ: baseline-only={sorted(set(b['scenarios']) - set(c['scenarios']))}, "
                        f"candidate-only={sorted(set(c['scenarios']) - set(b['scenarios']))}")
    for name in sorted(set(b["scenarios"]) & set(c["scenarios"])):
        bs, cs = b["scenarios"][name], c["scenarios"][name]
        for tag, sc in (("baseline", bs), ("candidate", cs)):
            if "error" in sc:
                problems.append(f"{name}: scenario failed in the {tag} run")
            elif sc.get("failed"):
                problems.append(f"{name}: {sc['failed']} invalid response(s) in the {tag} run")
        if "error" not in bs and "error" not in cs and bs.get("expected_requests") != cs.get("expected_requests"):
            problems.append(f"{name}: generated requests per message differ "
                            f"({bs.get('expected_requests')} vs {cs.get('expected_requests')}), so the runs did different work")
    if problems:
        print("ERROR: cannot compare these runs:")
        for p in problems:
            print("  - " + p)
        return 2
    print(f"\n{'scenario':34}{'metric':8}{'baseline':>10}{'candidate':>11}{'delta':>9}")
    regress = False
    for name, cs in c["scenarios"].items():
        bs = b["scenarios"].get(name)
        if "error" in cs or (bs and "error" in bs):
            print(f"{name:34}(skipped: scenario failed in one of the runs)")
            continue
        if not bs:
            print(f"{name:34}(not in baseline)")
            continue
        for metric in ("p50", "p90", "p99"):
            bv, cv = bs["summary"][metric], cs["summary"][metric]
            d = (cv - bv) / bv * 100
            # p99 is noisy: only p50/p90 gate; p99 is shown for information
            bad = metric != "p99" and d > a.threshold
            regress |= bad
            print(f"{name:34}{metric:8}{bv:10.2f}{cv:11.2f}{d:+8.1f}%{'  REGRESSION' if bad else ''}")
        # noise guide: spread between a scenario's own rounds
        sp = [r["p50"] for r in cs["rounds"]]
        if len(sp) > 1:
            print(f"{'':34}{'noise':8}   p50 across rounds varies {((max(sp) - min(sp)) / statistics.median(sp) * 100):.1f}%")
        if cs.get("cpu_ms_per_request") is not None and bs.get("cpu_ms_per_request") is not None:
            bc, cc = bs["cpu_ms_per_request"], cs["cpu_ms_per_request"]
            print(f"{'':34}{'cpu/req':8}{bc:8.3f}ms{cc:9.3f}ms{(cc - bc) / bc * 100:+8.1f}%")
        if cs.get("heap_mb_after") is not None and bs.get("heap_mb_after") is not None:
            print(f"{'':34}{'heap':8}{bs['heap_mb_after']:9.1f}M{cs['heap_mb_after']:10.1f}M")
        if cs["summary"]["drift_pct"] > 25:
            print(f"{'':34}warning: candidate slows down within a round ({cs['summary']['drift_pct']:+.0f}% first to last quarter)")
    print("\nRESULT:", "REGRESSION (> %g%% on p50/p90)" % a.threshold if regress else "no regression above threshold")
    return 1 if regress else 0


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run", help="measure one or more request files")
    r.add_argument("requests", nargs="+")
    r.add_argument("-w", "--warmup", type=int, default=1000, help="unmeasured requests per scenario (default 1000; the JVM keeps warming for a few thousand calls)")
    r.add_argument("-n", "--iterations", type=int, default=1000, help="measured requests per round")
    r.add_argument("--rounds", type=int, default=3)
    r.add_argument("--label", default=datetime.now().strftime("run-%Y%m%d-%H%M%S"))
    r.add_argument("--pid", type=int, help="service PID: enables JFR + heap-after-GC capture")
    r.add_argument("--idle-seconds", type=int, default=0, help="with --pid: first measure CPU of the idle service for this long")
    r.add_argument("--expect", action="append", default=[], metavar="FILE=N",
                   help="exact number of generated requests per message for a scenario file; a mismatch rejects the scenario (repeatable)")
    r.add_argument("--allow-empty", action="store_true", help="accept a scenario that generates 0 requests")
    r.add_argument("--out-dir", default=os.path.join(HERE, "results"))
    r.set_defaults(fn=cmd_run)
    c = sub.add_parser("compare", help="compare two result files; exit 1 on regression")
    c.add_argument("baseline")
    c.add_argument("candidate")
    c.add_argument("--threshold", type=float, default=15.0, help="percent slowdown of p50/p90 that fails (default 15)")
    c.set_defaults(fn=cmd_compare)
    a = p.parse_args()
    sys.exit(a.fn(a))


if __name__ == "__main__":
    main()
