# Checkout load and recovery studies (k6)

> Three runs of the full profile on one developer laptop, with synthetic data and a **simulated**
> payment provider. Every number below comes from the recorded results in `results/<run-id>/`.
> These numbers describe this laptop and this configuration (1 CPU and 512 MiB per service). They
> are **not** capacity figures for any real deployment. Missed expectations are shown, not hidden.

## How to reproduce

```bash
scripts/build-images.sh                       # clean build of jars and images (see finding 3)
scripts/observe.sh                            # stack plus Prometheus (resource metrics)
python benchmarks/run_benchmarks.py --profile full   # about 25 to 60 minutes; --profile smoke: about 4
python benchmarks/summarize.py results/<run-id> --plots
python benchmarks/run_benchmarks.py --recheck <run-id>   # final-state invariants after everything drained
```

k6 2.4.0 runs in a container on the Compose network, so it targets `api-gateway:8080`. One
synthetic customer (a client-credentials service account) places every order. For the run,
the gateway's rate limits are raised; they are restored afterwards. Every study uses its own SKU
and unique idempotency keys. Before each study, the orchestrator waits until every order in the
system is terminal and every outbox is empty, so one study's backlog never leaks into the next.

**What is measured where:**

| Quantity | Source |
|---|---|
| Acceptance latency and throughput (HTTP 202) | k6, client side, gateway to order service and back |
| Completion time (accepted to CONFIRMED) | the orders database: `updated_at - created_at` of terminal orders. Never polling, which would distort it |
| Refusals by status | k6 counters per status code, plus the gateway's own counters (rate-limit decisions, HTTP statuses) from Prometheus |
| Invariants | independent read-only queries per service database: order states, stock (`on_hand`, `reserved`), and approved captures **at the simulated provider**, counted per order |
| Resources | Prometheus over the run window: CPU per service, Hikari connections and waiters, consumer lag, outbox age |

Machine: Windows 11 Pro, 12 logical CPUs, 15.6 GiB RAM, Docker Desktop 29.8.1 (WSL2 VM with 12
CPUs and 7.6 GiB), Temurin 21.0.13.1+2. The service containers are limited to 1 CPU and 512 MiB
each.

## Runs

| Run | Code | Notes |
|---|---|---|
| `B20261129T151623Z` | old outbox claim query | No quiescence between studies: later studies queued behind earlier backlogs. Drain windows of 180 to 300 s were too short, so the final invariants were rechecked after everything drained |
| `B20261129T160640Z` | old outbox claim query (stale jars; see finding 3) | Quiescence between studies. The recovery study's backlog stalled the relay |
| `B20261129T171244Z` | fixed claim query, clean-built images | The recorded "after" run; quiescence between studies |

## Results of the fixed run (`B20261129T171244Z`)

### Ladder: closed model, each client places orders back to back for 45 s, two passes

| Clients | Pass | Accepted | Accepted/s | p50 ms | p95 ms | p99 ms | Non-202 | Completion p50 s | p95 s | Drain s | Peak CPU (order, gateway) | Invariants |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 10 | 1 | 1053 | 22.7 | 402 | 691 | 801 | {} | 66.2 | 80.9 | 41.0 | 0.99, 0.97 | all hold |
| 25 | 1 | 1748 | 37.2 | 597 | 1035 | 1301 | {'503': 28} | 95.0 | 107.4 | 77.6 | 0.99, 0.84 | all hold |
| 50 | 1 | 1733 | 36.6 | 1089 | 2198 | 2940 | {'503': 236} | 117.9 | 129.4 | 102.8 | 0.98, 0.85 | all hold |
| 100 | 1 | 1988 | 41.4 | 1985 | 3280 | 4059 | {'503': 344} | 126.5 | 142.0 | 107.2 | 0.98, 0.78 | all hold |
| 10 | 2 | 2143 | 46.0 | 200 | 314 | 402 | {} | 140.4 | 152.9 | 128.0 | 0.98, 0.60 | all hold |
| 25 | 2 | 1746 | 36.9 | 602 | 1092 | 1389 | {'503': 41} | 126.3 | 138.5 | 105.6 | 0.97, 0.44 | all hold |
| 50 | 2 | 2561 | 54.1 | 805 | 1530 | 1994 | {'503': 115} | 147.3 | 169.7 | 138.3 | 0.98, 0.47 | all hold |
| 100 | 2 | 2535 | 52.7 | 1711 | 2801 | 3320 | {'503': 27} | 135.9 | 149.1 | 111.8 | 0.97, 0.49 | all hold |

Acceptance latency is measured at the client (send to response). "Non-202" counts the refused
requests by status. Completion is the time from acceptance to CONFIRMED (database timestamps),
for all CONFIRMED orders of that level. "Drain" is the time after the load stopped until the
level's last order was terminal. "Peak CPU" is the highest share of the 1-CPU limit
(Prometheus `process_cpu_usage`).

![Acceptance latency and throughput](../../results/B20261129T171244Z/plots/ladder.png)
![Completion time](../../results/B20261129T171244Z/plots/completion.png)

Reading it:

- **Acceptance** peaks at about 37 to 54 orders per second, depending on the pass, with p95
  rising from 0.3 to 0.7 s at 10 clients to 2.8 to 3.3 s at 100. More clients beyond about 25
  mostly add queueing, not throughput.
- **Completion** is the limit: median 66 to 147 s from acceptance to CONFIRMED, because orders
  queue behind each other in a pipeline that completes far fewer than it accepts. Order-service
  runs at its CPU limit (0.97 to 0.99) at every level (finding 4).
- **Variability is large.** The two passes and the three runs differ by up to about 2x in
  throughput on the same machine (run 2 reached 78.5 per second at 50 clients). Background load
  on the laptop and JIT warm-up both play in. Treat every number as one sample.
- **No level lost or duplicated anything:** see "Safety across all runs".

### Limited stock: 100 units, 500 one-unit purchase attempts by 50 clients

460 accepted, 40 refused at the door (503, catalog bulkhead). **CONFIRMED 100, FAILED 360**
(insufficient stock): exactly the stock, never more. On hand 0, reserved 0, 100 captures, none
twice. The orchestrator's "exactly 100 when settled cleanly" check is reported as not applicable
in this run because of the 40 refusals at the door. The final count is still exactly 100.

### Idempotency: 20 concurrent clients share 5 keys, each sends its key 10 times, then once with another body

5 orders (one per key). All 180 repeats returned the same order, none returned another order, and
all 20 mismatching bodies were refused with 409. 5 captures, none twice.

### Recovery: 5 clients for 90 s, broker frozen with `docker pause` for 30 s at +20 s

![Outbox backlog and drain around a broker freeze](../../results/B20261129T171244Z/plots/recovery.png)

6,551 orders were accepted, including during the freeze: acceptance does not need Kafka. The
order-service outbox peaked at 11,035 pending messages, after the load stopped. It was empty
again about 200 s later, and every order was terminal 533 s after the broker came back: **all
6,551 CONFIRMED**, with 6,551 captures, none twice, and stock conserved.

The same study with the old claim query (run 2): the relay stalled behind its statement
timeout, and saga deadlines expired. **6,254 FAILED** (compensated) and 40 CONFIRMED. Safety still
held: no charge without a confirmed order, no lost stock. But almost every customer's order failed.


## Against the SLO definitions ([slo.md](../observability/slo.md))

| Objective | Target | Measured (fixed run) | Verdict |
|---|---|---|---|
| Acceptance latency | p99 <= 500 ms for valid orders | 10 clients: p99 801 ms (pass 1), 402 ms (pass 2); 25 or more clients: 1.3 to 4.1 s | **Met only at 10 clients with a warm JVM; missed otherwise** |
| Outcome within 60 s | 99.9% of accepted orders terminal within 60 s | median 66 to 147 s under sustained load at every level | **Missed under sustained load.** Single orders on an idle stack complete in about 5 s (the demo and the traces), but this load exceeds the completion rate |

These are honest misses of laptop-sized resources (one CPU per service) against objectives
written for an unconstrained system. The fixes that would matter are listed in finding 4. None
of them is applied in this milestone.

## Findings

1. **The outbox relay stalled under a large backlog (fixed).** The claim query (each aggregate's
   oldest unpublished message, `NOT EXISTS` form) ran as a nested loop over the whole index for
   every row, because PostgreSQL's statistics still described an empty backlog. On the real table
   with a synthetic 12,000-message backlog: **33.6 s** per claim, beyond the 5 s statement
   timeout. In run 2 the relay therefore published almost nothing for 15 minutes while 21,000
   messages waited (216 claim timeouts in run 1, 189 in run 2). Rewritten as one ordered
   `DISTINCT ON` pass that locks at most `limit` rows by primary key: **17 ms** on the same data,
   193 ms on the live 21,761-message backlog. Same semantics (one message per aggregate in flight,
   commit order). Regression test: `OutboxRelayIT.claimingFromALargeBacklogIsFastAndReturnsOnlyAggregateHeads`.
   After the fix, the stalled backlog drained at about 100 to 170 messages per second.
2. **The gateway's rate limiter refused valid orders under bursts (fixed).** The Redis decision
   had a 200 ms deadline, and order writes fail closed. A 20-client burst on a cold, 1-CPU gateway
   refused 15 of 50 orders (503), and 6 of 50 when warm. A Redis round trip takes about 2 ms, but
   with one Netty event loop under load, replies waited behind other work. With 500 ms: 0 of 50
   refused when warm, 1 of 139 during the cold warm-up. A down Redis still fails at once, or at
   the deadline.
3. **Images went stale without `clean` (fixed).** After a change in `libs/messaging`,
   `mvn install` rebuilt the library but not the service jars: the jar plugin only rebuilds when
   the module's own classes change. Run 2 therefore measured the old relay, although the fix was
   built. `scripts/build-images` now always runs `clean package`. The deployed SQL was checked in
   the container's log.
4. **Acceptance outruns completion.** Accepting an order (one transaction plus a catalog call)
   is far cheaper than completing it: about ten Kafka hops across four services, each through an
   outbox polled every 0.5 s. At every load level, order-service ran at its 1-CPU limit (0.94 to
   0.99), so orders are accepted faster than they complete, a backlog builds during the run, and
   it drains afterwards (see the completion and drain columns). This is the intended behavior of
   an asynchronous checkout: the 202 says "accepted", not "done". But it means sustained load
   above the completion rate only grows the backlog. The remedies, not applied here: more CPU or
   replicas for order-service, a shorter relay poll or a wake-up after commit (the traces show
   about 0.5 s per hop), and admission control on acceptance (the gateway rate limit) set at the
   completion rate.
5. **Refusals under contention are backpressure, not crashes.** At 25 or more clients, 503s
   appear. They come from the catalog bulkhead in order-service (at most 16 concurrent price
   lookups: "Too many concurrent catalog lookups"), which refuses at once instead of tying up
   request threads. None of them created an order, and none was a 5xx from a crash.
6. **Deadlines under a stalled pipeline compensate rather than wait forever.** When run 2's
   relay stalled, thousands of orders outlived their saga step budgets. The saga compensated
   them (release, void), so they ended FAILED, not stuck. Safety held for all of them (see the
   recheck).

## Safety across all runs

In every study of all three runs, checked on the final state after everything drained:

- no order was captured twice at the provider;
- approved captures equal CONFIRMED orders;
- stock is conserved (initial minus on hand equals confirmed units), and nothing stays reserved;
- the limited-stock study confirmed **exactly 100** orders for 100 units in every run;
- the idempotency study created exactly one order per key, no repeat returned a different
  order, and every mismatching body was refused with 409.

## Limitations

- One laptop runs the load generator, all services, the database, Kafka and the observability
  stack. Client-side latency includes Docker networking and CPU contention with the system
  under test.
- One synthetic customer places all orders: per-customer contention (idempotency records, rate
  buckets) is not representative.
- 45 s per level is short. The runs show the shape (where acceptance and completion diverge), not
  a stable steady state. The two passes show the variability: JIT warm-up makes pass 2 faster.
- The payment provider is simulated in-process (no network latency, except in the slow-provider
  drill).
