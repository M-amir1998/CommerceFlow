"""Runs the CommerceFlow checkout benchmarks against the local Compose stack and records results.

    python benchmarks/run_benchmarks.py                 # short smoke profile (default)
    python benchmarks/run_benchmarks.py --profile full  # the recorded studies

Prerequisites: the stack is running (scripts/observe.sh for resource metrics, or scripts/demo.sh)
and the service images are current. Everything is local and synthetic; the payment provider is
simulated. Secrets are read from .env and passed to containers through the environment, never on
a command line and never printed.

Studies (see docs/benchmarks/checkout-load.md):
  ladder      acceptance latency and throughput at 10/25/50/100 concurrent clients, two passes;
              completion time from the orders database; invariants per level
  limited     limited stock: 100 units, 500 one-unit purchase attempts
  idempotency each key shared by several concurrent clients and repeated, plus a mismatching body
  recovery    broker frozen for 30 s under steady load; backlog and drain measured

Resource guard: aborts before a study when free disk is below 5 GiB or a container of the stack is
not running, and k6 aborts a study when transport errors pile up. Every study has a time limit.
Results: results/<run-id>/ (manifest, environment, per-study JSON, plots). Raw k6 output goes to
results/<run-id>/raw/, which is git-ignored.
"""
import argparse
import json
import os
import platform
import shutil
import statistics
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
K6_IMAGE = "grafana/k6:2.4.0@sha256:d41bb79cd8de5a7ad619b53570e3712633e8bff0937010a5c6c57a4747e7a276"
COMPOSE = ["docker", "compose", "-f", "compose.yaml", "-f", "compose.observe.yaml", "--profile", "demo"]
NETWORK = "commerceflow_default"
TERMINAL = ("CONFIRMED", "FAILED", "MANUAL_REVIEW")
PROMETHEUS = "http://127.0.0.1:9090"
MIN_FREE_DISK = 5 * 1024**3

PROFILES = {
    "smoke": {"levels": [10], "passes": 1, "duration": "20s", "limited": (20, 50, 20),
              "idempotency": (6, 2, 3), "recovery": None},
    "full": {"levels": [10, 25, 50, 100], "passes": 2, "duration": "45s", "limited": (100, 500, 50),
             "idempotency": (20, 5, 10), "recovery": {"vus": 5, "duration": "90s", "pause_at": 20, "pause_for": 30}},
}


def log(msg):
    print(f"[{datetime.now(timezone.utc).strftime('%H:%M:%S')}] {msg}", flush=True)


def dotenv():
    values = {}
    for line in (ROOT / ".env").read_text(encoding="utf-8").splitlines():
        if "=" in line and not line.startswith("#"):
            k, v = line.split("=", 1)
            values[k.strip()] = v.strip()
    return values


ENV = dotenv()


def run(cmd, env_extra=None, timeout=600, check=True):
    env = dict(os.environ)
    env.update(env_extra or {})
    p = subprocess.run(cmd, cwd=ROOT, env=env, capture_output=True, text=True, timeout=timeout)
    if check and p.returncode != 0:
        raise RuntimeError(f"{cmd[:4]}... failed ({p.returncode}): {p.stderr[-500:]}")
    return p


def psql(database, sql):
    # The SQL travels in an environment variable of the exec, so quoting stays simple.
    p = run(COMPOSE + ["exec", "-T", "-e", "SQL", "postgres", "sh", "-c",
                       f'psql -U "$POSTGRES_USER" -d {database} -AtF"|" -c "$SQL"'],
            env_extra={"SQL": sql}, timeout=120)
    return [line.split("|") for line in p.stdout.strip().splitlines() if line]


def http_json(method, url, body=None, token=None, form=None, timeout=20):
    headers = {}
    data = None
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
        headers["Content-Type"] = "application/x-www-form-urlencoded"
    elif body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        return e.code, None


def admin_token():
    status, body = http_json("POST", "http://127.0.0.1:8180/realms/commerceflow/protocol/openid-connect/token",
                             form={"grant_type": "client_credentials", "client_id": "commerceflow-ci-admin",
                                   "client_secret": ENV["KC_CI_ADMIN_SECRET"]})
    if status != 200:
        raise RuntimeError(f"admin token: HTTP {status}")
    return body["access_token"]


def fixture(sku, stock):
    token = admin_token()
    status, _ = http_json("POST", "http://127.0.0.1:8081/api/v1/admin/products", token=token,
                          body={"sku": sku, "name": sku, "price": {"amountMinor": 1299, "currency": "EUR"}})
    if status not in (201, 409):
        raise RuntimeError(f"create product {sku}: HTTP {status}")
    status, _ = http_json("POST", f"http://127.0.0.1:8083/api/v1/admin/inventory/{sku}/receipts", token=token,
                          body={"quantity": stock, "reason": "benchmark fixture"})
    if status != 200:
        raise RuntimeError(f"stock receipt {sku}: HTTP {status}")


# ---- guard -------------------------------------------------------------------------------------

def guard():
    free = shutil.disk_usage(ROOT).free
    if free < MIN_FREE_DISK:
        raise SystemExit(f"resource guard: only {free / 1024**3:.1f} GiB free disk (< 5 GiB)")
    p = run(COMPOSE + ["ps", "--format", "{{.Service}} {{.State}}"])
    states = dict(line.split(" ", 1) for line in p.stdout.strip().splitlines())
    needed = ["postgres", "kafka", "keycloak", "redis", "product-service", "inventory-service",
              "order-service", "payment-service", "notification-worker", "api-gateway"]
    missing = [s for s in needed if states.get(s) != "running"]
    if missing:
        raise SystemExit(f"resource guard: not running: {missing} (start with scripts/observe.sh)")
    return free


def set_gateway_limits(high):
    limits = {"GATEWAY_RL_ORDER_WRITE_CAPACITY": "100000", "GATEWAY_RL_ORDER_WRITE_RATE": "100000",
              "GATEWAY_RL_ORDER_READ_CAPACITY": "100000", "GATEWAY_RL_ORDER_READ_RATE": "100000"} if high else {}
    run(COMPOSE + ["up", "-d", "--wait", "--no-deps", "api-gateway"], env_extra=limits, timeout=300)


# ---- measurement -------------------------------------------------------------------------------

def k6(run_dir, study, mode, sku, vus, extra=None, timeout=900):
    raw = run_dir / "raw" / study
    raw.mkdir(parents=True, exist_ok=True)
    env = {"MODE": mode, "SKU": sku, "VUS": str(vus), "RUN_ID": run_dir.name, "STUDY": study,
           "KC_CI_CUSTOMER_SECRET": ENV["KC_CI_CUSTOMER_SECRET"]}
    env.update(extra or {})
    cmd = ["docker", "run", "--rm", "--network", NETWORK,
           "-v", f"{ROOT / 'benchmarks' / 'k6'}:/scripts:ro", "-v", f"{raw}:/results"]
    for k in env:
        cmd += ["-e", k]  # value comes from this process's environment, not the command line
    cmd += [K6_IMAGE, "run", "--quiet", "/scripts/checkout.js"]
    before = gateway_counters()
    started = time.time()
    p = run(cmd, env_extra=env, timeout=timeout, check=False)
    ended = time.time()
    time.sleep(16)  # one Prometheus scrape interval, so the counters include the whole run
    after = gateway_counters()
    (raw / "k6-stdout.txt").write_text(p.stdout[-20000:], encoding="utf-8")
    summary = json.loads((raw / "k6-summary.json").read_text(encoding="utf-8"))
    m = summary["metrics"]

    def count(name):
        return int(m.get(name, {}).get("values", {}).get("count", 0))

    lat = m.get("place_latency", {}).get("values", {})
    return {
        "exit_code": p.returncode, "started": started, "ended": ended,
        "seconds": round(ended - started, 1),
        "requests": int(m.get("http_reqs", {}).get("values", {}).get("count", 0)),
        "accepted_202": count("orders_accepted"), "rejected_4xx": count("orders_rejected_4xx"),
        "rate_limited_429": count("orders_rate_limited"), "failed_5xx": count("orders_failed_5xx"),
        "transport_errors": count("orders_transport_errors"),
        "idempotent_same_order": count("idempotent_same_order"),
        "idempotent_other_order": count("idempotent_other_order"),
        "idempotent_conflict_409": count("idempotent_conflict_409"),
        "gateway_during_run": {k: round(after.get(k, 0) - before.get(k, 0)) for k in after
                               if round(after.get(k, 0) - before.get(k, 0))},
        "non_202_by_status": {k[len("status_"):]: count(k) for k in m if k.startswith("status_") and count(k)},
        "accept_latency_ms": {k: round(lat.get(k), 1) for k in ("count", "med", "p(95)", "p(99)", "max") if k in lat},
        "k6_iteration_duration_s": round(m.get("iteration_duration", {}).get("values", {}).get("avg", 0) / 1000, 3),
    }


def gateway_counters():
    """Rate-limit decisions and HTTP statuses of the gateway (cumulative), from Prometheus."""
    out = {}
    for q, label in (("sum by (policy, result) (gateway_ratelimit_decisions_total)", ("policy", "result")),
                     ('sum by (status) (http_server_requests_seconds_count{job="api-gateway"})', ("status",))):
        try:
            with urllib.request.urlopen(f"{PROMETHEUS}/api/v1/query?" + urllib.parse.urlencode({"query": q}), timeout=10) as r:
                for x in json.load(r)["data"]["result"]:
                    key = ("ratelimit " if "policy" in label else "http ") + " ".join(x["metric"].get(l, "") for l in label)
                    out[key] = float(x["value"][1])
        except Exception:
            pass
    return out


def quiesce(timeout_s=900):
    """Waits until every order in the system is terminal and every outbox is empty, so one study's
    backlog never leaks into the next. Returns the seconds waited."""
    started = time.time()
    while time.time() - started < timeout_s:
        running = int(psql("orders", "SELECT count(*) FROM customer_order WHERE state NOT IN "
                                     "('CONFIRMED','FAILED','MANUAL_REVIEW','CANCELLED')")[0][0])
        pending = sum(int(psql(db, "SELECT count(*) FROM outbox_message WHERE status <> 'PUBLISHED'")[0][0])
                      for db in ("orders", "inventory", "payments"))
        if running == 0 and pending == 0:
            return round(time.time() - started, 1)
        time.sleep(3)
    raise SystemExit("resource guard: the system did not drain within 15 minutes")


def drain(sku, timeout_s=900):
    deadline = time.time() + timeout_s
    started = time.time()
    while time.time() < deadline:
        rows = psql("orders", f"SELECT count(*) FROM customer_order o JOIN order_line l ON l.order_id = o.id "
                              f"WHERE l.sku = '{sku}' AND o.state NOT IN ('CONFIRMED','FAILED','MANUAL_REVIEW','CANCELLED')")
        if int(rows[0][0]) == 0:
            return round(time.time() - started, 1), 0
        time.sleep(2)
    return round(time.time() - started, 1), int(rows[0][0])


def invariants(sku, initial_stock):
    orders = psql("orders", f"SELECT o.id, o.state, round(extract(epoch FROM (o.updated_at - o.created_at)) * 1000) "
                            f"FROM customer_order o JOIN order_line l ON l.order_id = o.id WHERE l.sku = '{sku}'")
    states = {}
    completion = []
    for oid, state, ms in orders:
        states[state] = states.get(state, 0) + 1
        if state == "CONFIRMED":
            completion.append(float(ms))
    stock = psql("inventory", f"SELECT on_hand, reserved FROM stock_item WHERE sku = '{sku}'")
    on_hand, reserved = (int(stock[0][0]), int(stock[0][1])) if stock else (None, None)
    ids = [o[0] for o in orders]
    captures = {}
    for i in range(0, len(ids), 500):
        chunk = ",".join(f"'{x}'" for x in ids[i:i + 500])
        for oid, n in psql("payments", f"SELECT order_id, count(*) FROM sim_provider_operation WHERE kind = 'CAPTURE' "
                                       f"AND outcome = 'APPROVED' AND order_id IN ({chunk}) GROUP BY order_id"):
            captures[oid] = int(n)
    confirmed = states.get("CONFIRMED", 0)
    result = {
        "orders": len(orders), "states": states,
        "stock": {"initial": initial_stock, "on_hand": on_hand, "reserved": reserved},
        "captures": sum(captures.values()), "orders_captured_more_than_once": sum(1 for n in captures.values() if n > 1),
        "checks": {
            "no_duplicate_capture": all(n == 1 for n in captures.values()),
            "captures_equal_confirmed": sum(captures.values()) == confirmed,
            "stock_conserved": on_hand is not None and initial_stock - on_hand == confirmed,
            "nothing_left_reserved": reserved == 0,
            "never_oversold": confirmed <= initial_stock,
        },
    }
    if completion:
        completion.sort()
        result["completion_ms"] = {
            "count": len(completion), "p50": percentile(completion, 50), "p95": percentile(completion, 95),
            "p99": percentile(completion, 99), "max": completion[-1]}
    return result


def percentile(sorted_values, p):
    if not sorted_values:
        return None
    k = (len(sorted_values) - 1) * p / 100
    f, c = int(k), min(int(k) + 1, len(sorted_values) - 1)
    return round(sorted_values[f] + (sorted_values[c] - sorted_values[f]) * (k - f), 1)


def prometheus_range(query, start, end, step=5):
    url = f"{PROMETHEUS}/api/v1/query_range?" + urllib.parse.urlencode(
        {"query": query, "start": start, "end": end, "step": step})
    try:
        with urllib.request.urlopen(url, timeout=20) as r:
            return json.load(r)["data"]["result"]
    except Exception:
        return None


RESOURCE_QUERIES = {
    "cpu": "max by (job) (process_cpu_usage)",
    "heap_bytes": 'sum by (job) (jvm_memory_used_bytes{area="heap"})',
    "db_active": "max by (job) (hikaricp_connections_active)",
    "db_pending": "max by (job) (hikaricp_connections_pending)",
    "tomcat_busy": "max by (job) (tomcat_threads_busy_threads)",
    "consumer_lag_max": "max by (job) (kafka_consumer_fetch_manager_records_lag_max)",
    "outbox_oldest_age_s": "max by (job) (outbox_oldest_pending_age_seconds)",
    "saga_running": "sum(saga_active)",
}


def resources(start, end):
    out = {}
    for name, q in RESOURCE_QUERIES.items():
        series = prometheus_range(q, int(start), int(end) + 5)
        if series is None:
            return None
        out[name] = {s["metric"].get("job", "all"): [[int(t), float(v)] for t, v in s["values"]] for s in series}
    return out


def peak(res, name):
    if not res or name not in res:
        return None
    return {job: round(max(v for _, v in pts), 3) for job, pts in res[name].items() if pts}


# ---- studies -----------------------------------------------------------------------------------

def study_ladder(run_dir, prof):
    rows = []
    for p in range(1, prof["passes"] + 1):
        for vus in prof["levels"]:
            guard()
            sku = f"{run_dir.name}-L{vus}P{p}"
            fixture(sku, 1_000_000)
            log(f"ladder pass {p}: {vus} clients for {prof['duration']}")
            res = k6(run_dir, f"ladder-{vus}-p{p}", "accept", sku, vus, {"DURATION": prof["duration"]})
            drain_s, unfinished = drain(sku)
            inv = invariants(sku, 1_000_000)
            rsc = resources(res["started"], res["ended"])
            rows.append({"vus": vus, "pass": p, "sku": sku, "k6": res,
                         "throughput_accepted_per_s": round(res["accepted_202"] / max(res["seconds"], 1), 1),
                         "drain_s": drain_s, "unfinished": unfinished, "invariants": inv,
                         "resource_peaks": {k: peak(rsc, k) for k in ("cpu", "db_active", "db_pending", "tomcat_busy", "consumer_lag_max", "outbox_oldest_age_s")},
                         "resources": rsc})
            log(f"  accepted {res['accepted_202']} ({rows[-1]['throughput_accepted_per_s']}/s), p95 "
                f"{res['accept_latency_ms'].get('p(95)')} ms, 5xx {res['failed_5xx']}, unfinished {unfinished}, "
                f"checks {inv['checks']}")
    return rows


def study_limited(run_dir, prof):
    stock, attempts, vus = prof["limited"]
    guard()
    sku = f"{run_dir.name}-LIM"
    fixture(sku, stock)
    log(f"limited stock: {stock} units, {attempts} attempts by {vus} clients")
    res = k6(run_dir, "limited", "limited", sku, vus, {"ATTEMPTS": str(attempts)})
    drain_s, unfinished = drain(sku)
    inv = invariants(sku, stock)
    settled_cleanly = unfinished == 0 and res["failed_5xx"] == 0 and res["transport_errors"] == 0
    inv["checks"]["exactly_stock_confirmed_when_settled"] = (
        inv["states"].get("CONFIRMED", 0) == stock if settled_cleanly else None)
    log(f"  states {inv['states']}, checks {inv['checks']}")
    return {"stock": stock, "attempts": attempts, "vus": vus, "sku": sku, "k6": res, "drain_s": drain_s,
            "unfinished": unfinished, "invariants": inv}


def study_idempotency(run_dir, prof):
    vus, keys, repeat = prof["idempotency"]
    guard()
    sku = f"{run_dir.name}-IDEM"
    fixture(sku, 1_000_000)
    log(f"idempotency: {vus} clients share {keys} keys; each client sends its key {repeat} times, then a mismatch")
    res = k6(run_dir, "idempotency", "idempotency", sku, vus, {"REPEAT": str(repeat), "KEYS": str(keys)})
    drain(sku)
    inv = invariants(sku, 1_000_000)
    inv["checks"]["one_order_per_key"] = inv["orders"] == keys
    # A repeat may be refused (503 from the catalog bulkhead under contention), but it must never
    # return a different order.
    inv["checks"]["no_repeat_returned_another_order"] = res["idempotent_other_order"] == 0
    inv["checks"]["every_mismatch_refused_409"] = res["idempotent_conflict_409"] == vus
    log(f"  orders {inv['orders']}, same {res['idempotent_same_order']}, 409 {res['idempotent_conflict_409']}")
    return {"clients": vus, "keys": keys, "repeat": repeat, "sku": sku, "k6": res, "invariants": inv}


def study_recovery(run_dir, prof):
    cfg = prof["recovery"]
    guard()
    sku = f"{run_dir.name}-REC"
    fixture(sku, 1_000_000)
    samples = []
    stop = threading.Event()

    def sample():
        while not stop.is_set():
            try:
                rows = psql("orders", "SELECT count(*) FILTER (WHERE status = 'PENDING') FROM outbox_message")
                running = psql("orders", f"SELECT count(*) FROM customer_order o JOIN order_line l ON l.order_id = o.id "
                                         f"WHERE l.sku = '{sku}' AND o.state NOT IN ('CONFIRMED','FAILED','MANUAL_REVIEW','CANCELLED')")
                samples.append([time.time(), int(rows[0][0]), int(running[0][0])])
            except Exception:
                pass
            time.sleep(2)

    events = {}

    def chaos():
        time.sleep(cfg["pause_at"])
        events["paused"] = time.time()
        run(["docker", "pause", "commerceflow-kafka-1"])
        time.sleep(cfg["pause_for"])
        run(["docker", "unpause", "commerceflow-kafka-1"])
        events["unpaused"] = time.time()

    sampler = threading.Thread(target=sample, daemon=True)
    chaos_thread = threading.Thread(target=chaos, daemon=True)
    log(f"recovery: {cfg['vus']} clients for {cfg['duration']}, broker frozen at +{cfg['pause_at']} s for {cfg['pause_for']} s")
    sampler.start()
    chaos_thread.start()
    try:
        res = k6(run_dir, "recovery", "accept", sku, cfg["vus"], {"DURATION": cfg["duration"]})
    finally:
        chaos_thread.join(timeout=cfg["pause_at"] + cfg["pause_for"] + 30)
        run(["docker", "unpause", "commerceflow-kafka-1"], check=False)
    drain_s, unfinished = drain(sku)
    after = time.time()
    time.sleep(4)
    stop.set()
    sampler.join(timeout=10)
    inv = invariants(sku, 1_000_000)
    peak_backlog = max((s[1] for s in samples), default=None)
    zero_after = next((round(s[0] - events["unpaused"], 1) for s in samples
                       if s[0] > events.get("unpaused", 0) and s[1] == 0 and s[2] == 0), None)
    log(f"  accepted {res['accepted_202']}, peak outbox backlog {peak_backlog}, drained {zero_after} s after unpause, checks {inv['checks']}")
    return {"sku": sku, "config": cfg, "k6": res, "events": events, "samples": samples, "peak_outbox_pending": peak_backlog,
            "seconds_to_empty_after_unpause": zero_after, "unfinished": unfinished, "invariants": inv,
            "resources": resources(res["started"], after)}


# ---- report ------------------------------------------------------------------------------------

def environment():
    info = json.loads(run(["docker", "info", "--format", "{{json .}}"]).stdout)
    git = run(["git", "rev-parse", "HEAD"]).stdout.strip()
    return {"os": platform.platform(), "cpus_visible_to_python": os.cpu_count(), "python": platform.python_version(),
            "docker": {"server": info.get("ServerVersion"), "os": info.get("OperatingSystem"), "cpus": info.get("NCPU"),
                       "memory_gib": round(info.get("MemTotal", 0) / 1024**3, 1)},
            "k6_image": K6_IMAGE, "git_commit": git,
            "stack": "Compose demo profile + compose.observe.yaml; service limits 512M / 1 CPU each"}


def plots(run_dir, results):
    try:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
    except ImportError:
        log("matplotlib not available: no plots")
        return []
    made = []
    out = run_dir / "plots"
    out.mkdir(exist_ok=True)
    ladder = results.get("ladder")
    if ladder:
        fig, (a1, a2) = plt.subplots(1, 2, figsize=(11, 4))
        for p in sorted({r["pass"] for r in ladder}):
            rows = [r for r in ladder if r["pass"] == p]
            x = [r["vus"] for r in rows]
            a1.plot(x, [r["k6"]["accept_latency_ms"].get("med") for r in rows], "o-", label=f"p50, pass {p}")
            a1.plot(x, [r["k6"]["accept_latency_ms"].get("p(95)") for r in rows], "s--", label=f"p95, pass {p}")
            a1.plot(x, [r["k6"]["accept_latency_ms"].get("p(99)") for r in rows], "^:", label=f"p99, pass {p}")
            a2.plot(x, [r["throughput_accepted_per_s"] for r in rows], "o-", label=f"pass {p}")
        a1.set(xlabel="concurrent clients", ylabel="order acceptance latency (ms)", title="POST /api/v1/orders via gateway")
        a2.set(xlabel="concurrent clients", ylabel="accepted orders per second", title="Acceptance throughput")
        for a in (a1, a2):
            a.grid(alpha=0.3)
            a.legend(fontsize=8)
        fig.tight_layout()
        fig.savefig(out / "ladder.png", dpi=110)
        plt.close(fig)
        made.append("plots/ladder.png")
        fig, ax = plt.subplots(figsize=(6, 4))
        for p in sorted({r["pass"] for r in ladder}):
            rows = [r for r in ladder if r["pass"] == p and r["invariants"].get("completion_ms")]
            ax.plot([r["vus"] for r in rows], [r["invariants"]["completion_ms"]["p50"] / 1000 for r in rows], "o-", label=f"p50, pass {p}")
            ax.plot([r["vus"] for r in rows], [r["invariants"]["completion_ms"]["p95"] / 1000 for r in rows], "s--", label=f"p95, pass {p}")
        ax.set(xlabel="concurrent clients", ylabel="seconds from accepted to CONFIRMED", title="Checkout completion time (database timestamps)")
        ax.grid(alpha=0.3)
        ax.legend(fontsize=8)
        fig.tight_layout()
        fig.savefig(out / "completion.png", dpi=110)
        plt.close(fig)
        made.append("plots/completion.png")
    rec = results.get("recovery")
    if rec and rec.get("samples"):
        t0 = rec["samples"][0][0]
        fig, ax = plt.subplots(figsize=(8, 4))
        ax.plot([s[0] - t0 for s in rec["samples"]], [s[1] for s in rec["samples"]], label="order-service outbox pending")
        ax.plot([s[0] - t0 for s in rec["samples"]], [s[2] for s in rec["samples"]], label="orders not yet terminal")
        ev = rec.get("events", {})
        if "paused" in ev and "unpaused" in ev:
            ax.axvspan(ev["paused"] - t0, ev["unpaused"] - t0, color="red", alpha=0.12, label="broker frozen")
        ax.set(xlabel="seconds", ylabel="count", title="Outbox backlog and drain around a broker freeze")
        ax.grid(alpha=0.3)
        ax.legend(fontsize=8)
        fig.tight_layout()
        fig.savefig(out / "recovery.png", dpi=110)
        plt.close(fig)
        made.append("plots/recovery.png")
    return made


def recheck(run_id):
    """Final-state invariants of an earlier run (after everything drained), per study SKU."""
    run_dir = ROOT / "results" / run_id
    out = {}
    for f in sorted(run_dir.glob("*.json")):
        if f.name in ("manifest.json", "environment.json", "final-invariants.json"):
            continue
        data = json.loads(f.read_text(encoding="utf-8"))
        for entry in data if isinstance(data, list) else [data]:
            stock = entry.get("stock", 1_000_000)
            out[entry["sku"]] = invariants(entry["sku"], stock if isinstance(stock, int) else 1_000_000)
    (run_dir / "final-invariants.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
    failed = [f"{sku}: {k}" for sku, inv in out.items() for k, ok in inv["checks"].items() if ok is False]
    for sku, inv in out.items():
        log(f"{sku}: {inv['states']} checks {'all true' if all(v is not False for v in inv['checks'].values()) else inv['checks']}")
    log(f"recheck {run_id}: failed checks: {failed or 'none'}")
    return 1 if failed else 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--profile", choices=sorted(PROFILES), default="smoke")
    ap.add_argument("--studies", default="ladder,limited,idempotency,recovery")
    ap.add_argument("--recheck", metavar="RUN_ID", help="recompute the invariants of a past run on the final state")
    args = ap.parse_args()
    if args.recheck:
        return recheck(args.recheck)
    prof = PROFILES[args.profile]
    run_id = "B" + datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    run_dir = ROOT / "results" / run_id
    run_dir.mkdir(parents=True)
    free = guard()
    log(f"run {run_id}, profile {args.profile}, free disk {free / 1024**3:.0f} GiB")
    manifest = {"run_id": run_id, "profile": args.profile, "profile_settings": {k: v for k, v in prof.items()},
                "command": f"python benchmarks/run_benchmarks.py --profile {args.profile} --studies {args.studies}",
                "started_utc": datetime.now(timezone.utc).isoformat(), "synthetic_data": True,
                "payment_provider": "simulated", "customer": "one synthetic service account (client credentials)",
                "gateway_rate_limits": "raised for the run, restored afterwards"}
    (run_dir / "environment.json").write_text(json.dumps(environment(), indent=2), encoding="utf-8")
    results = {}
    set_gateway_limits(True)
    try:
        # Every study starts warm: the gateway was just recreated, and a cold JVM under a 1-CPU
        # limit misses the rate limiter's 200 ms Redis deadline (measured: 15 of 50 orders refused).
        warm = f"{run_id}-W"
        fixture(warm, 1_000_000)
        log("warm-up: 10 clients, 20 s (discarded)")
        manifest["warmup"] = k6(run_dir, "warmup", "accept", warm, 10, {"DURATION": "20s"})
        drain(warm)
        for study in args.studies.split(","):
            if study == "recovery" and not prof["recovery"]:
                continue
            waited = quiesce()
            log(f"system quiet before {study} (waited {waited} s)")
            results[study] = {"ladder": study_ladder, "limited": study_limited, "idempotency": study_idempotency,
                              "recovery": study_recovery}[study](run_dir, prof)
            (run_dir / f"{study}.json").write_text(json.dumps(results[study], indent=2), encoding="utf-8")
    finally:
        set_gateway_limits(False)
        manifest["ended_utc"] = datetime.now(timezone.utc).isoformat()
        manifest["studies"] = list(results)
        manifest["plots"] = plots(run_dir, results)
        (run_dir / "manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    failed = [f"{s}: {k}" for s, r in results.items()
              for inv in ([x["invariants"] for x in r] if isinstance(r, list) else [r["invariants"]])
              for k, ok in inv["checks"].items() if ok is False]
    log(f"done: {run_dir}; failed checks: {failed or 'none'}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
