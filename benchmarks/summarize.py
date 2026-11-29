"""Prints Markdown tables for one benchmark run directory, and (re)draws its plots.

    python benchmarks/summarize.py results/<run-id> [--plots]

Only reads the run's JSON files; numbers are printed exactly as recorded.
"""
import json
import sys
from pathlib import Path


def load(run_dir, name):
    f = run_dir / f"{name}.json"
    return json.loads(f.read_text(encoding="utf-8")) if f.exists() else None


def fmt(v, digits=0):
    if v is None:
        return "-"
    return f"{v:.{digits}f}" if isinstance(v, float) else str(v)


def main():
    run_dir = Path(sys.argv[1])
    final = load(run_dir, "final-invariants") or {}
    ladder = load(run_dir, "ladder")
    if ladder:
        print("| Clients | Pass | Accepted | Accepted/s | p50 ms | p95 ms | p99 ms | Non-202 | Completion p50 s | p95 s | Drain s | Peak CPU (order, gateway) | Invariants |")
        print("|---|---|---|---|---|---|---|---|---|---|---|---|---|")
        for r in ladder:
            k = r["k6"]
            lat = k["accept_latency_ms"]
            inv = final.get(r["sku"], r["invariants"])
            comp = inv.get("completion_ms") or {}
            cpu = r.get("resource_peaks", {}).get("cpu") or {}
            ok = all(v is not False for v in inv["checks"].values())
            print(f"| {r['vus']} | {r['pass']} | {k['accepted_202']} | {r['throughput_accepted_per_s']} | "
                  f"{fmt(lat.get('med'))} | {fmt(lat.get('p(95)'))} | {fmt(lat.get('p(99)'))} | "
                  f"{k.get('non_202_by_status') or {}} | {fmt((comp.get('p50') or 0) / 1000, 1)} | "
                  f"{fmt((comp.get('p95') or 0) / 1000, 1)} | {r['drain_s']}{' (timed out, ' + str(r['unfinished']) + ' unfinished)' if r['unfinished'] else ''} | "
                  f"{fmt(cpu.get('order-service'), 2)}, {fmt(cpu.get('api-gateway'), 2)} | {'all hold' if ok else inv['checks']} |")
    for name in ("limited", "idempotency", "recovery"):
        d = load(run_dir, name)
        if not d:
            continue
        inv = final.get(d["sku"], d["invariants"])
        k = d["k6"]
        print(f"\n{name}: accepted {k['accepted_202']}, non-202 {k.get('non_202_by_status') or {}}, "
              f"states {inv['states']}, stock {inv['stock']}, captures {inv['captures']}, "
              f"orders captured twice {inv['orders_captured_more_than_once']}")
        print(f"  checks: {inv['checks']}")
        if name == "idempotency":
            print(f"  clients {d.get('clients')}, keys {d['keys']}, repeat {d['repeat']}: same order {k['idempotent_same_order']}, "
                  f"another order {k['idempotent_other_order']}, mismatches refused (409) {k['idempotent_conflict_409']}")
        if name == "recovery":
            ev = d.get("events", {})
            print(f"  broker frozen {fmt(ev.get('unpaused', 0) - ev.get('paused', 0), 1)} s; peak outbox pending {d['peak_outbox_pending']}; "
                  f"empty again {d['seconds_to_empty_after_unpause']} s after unpause; drain {d.get('unfinished')} unfinished")
    if "--plots" in sys.argv:
        sys.path.insert(0, str(Path(__file__).parent))
        import run_benchmarks
        results = {n: load(run_dir, n) for n in ("ladder", "limited", "idempotency", "recovery") if load(run_dir, n)}
        print("\nplots:", run_benchmarks.plots(run_dir, results))


if __name__ == "__main__":
    main()
