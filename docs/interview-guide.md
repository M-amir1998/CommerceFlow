# Interview guide

A study aid for explaining CommerceFlow's design: the questions an interviewer is likely to ask,
answers grounded in this repository's code and measurements, and the alternatives that were
rejected and why. This repository is also a learning artifact; use the answers to understand the
system, then check them against the code and tests.

## The one-minute pitch

Customers order limited stock. The order service accepts an order with an idempotency key,
freezes prices from the catalog, and stores the order and its first message in one transaction
(the outbox). A saga in the order service then drives inventory (reserve, then commit) and a
simulated payment provider (authorize, then capture) over Kafka, with compensation on failure and
manual review when an outcome cannot be known. Every consumer is idempotent (inbox). Safety
properties are tested under concurrency, crashes and outages, and the load studies measure where
it saturates on a laptop.

## Invariants (and where they are enforced)

| Invariant | Enforced by | Proven by |
|---|---|---|
| Stock is never oversold | Row locks in a global order, decided under the lock (ADR 0004); `CHECK (reserved <= on_hand)` | `ReservationConcurrencyIT`; 20 buyers for 5 units (`CheckoutEndToEndIT`); 500 attempts for 100 units in every load run |
| A customer is charged at most once per order | Saga-chosen operation ids, a unique ledger entry per operation, the provider's own idempotency, reconciliation for unknown outcomes | `PaymentProcessorIT`; checked at the simulated provider in every drill and load study |
| A retried POST never creates a second order | `(customer, key)` claim plus a canonical request hash (ADR 0005) | `OrderIdempotencyIT`; the load study (180 replays, one order per key) |
| No message is lost between a database change and Kafka | Transactional outbox (ADR 0006, 0007) | `OutboxRelayIT`; the Kafka-freeze drill and benchmark |
| A redelivered message has no second effect | Inbox in the same transaction as the effect | `InventoryMessagingIT.redeliveryAfterCommitBeforeAckIsAbsorbedByTheInbox` |
| Every accepted order ends terminal | Step deadlines with budgets, compensation, manual review | `CheckoutSagaCompensationTest`; the saga-budget drill |

## Likely questions

**Why a saga and not a distributed transaction (2PC/XA)?** Each service owns its database, and
Kafka is not an XA resource worth coordinating. 2PC would couple availability (every participant
must be up to commit) and hold locks across network calls. The saga gives up atomic visibility:
an order is briefly RESERVING or AUTHORIZING, and that is visible. In exchange it gets
independent services and explicit compensation. See ADR 0008.

**Why orchestration rather than choreography?** The checkout has an order of effects that
matters (reserve, authorize, commit, capture) and compensation that depends on how far it got.
One explicit state machine in the order service (`CheckoutSaga`, a pure function of state and
fact) is easier to test and to reason about than rules spread across four services. The cost is
that the order service knows the flow.

**Why reserve stock before authorizing payment, and commit before capture?** It avoids charging
for stock that is gone. A reservation is cheap to release, while a capture is expensive to
reverse. A capture failure after the stock commit reverses the stock and voids the authorization
(`CheckoutEndToEndIT.captureRejectedAfterStockCommit...`).

**Exactly-once?** No. Delivery is at-least-once, and effects are idempotent (inbox, unique keys,
operation ids). The combination gives exactly-once *effects* for the tested cases, which is the
claim actually made.

**What happens if the service crashes between the database commit and the Kafka publish?** The
message is in the outbox in the same transaction and is published on the next relay run. A
crash after the publish but before marking it published republishes it with the same event id,
and the consumer's inbox drops it (`OutboxRelayIT.crashAfterPublishBeforeMarkRepublishesWithTheSameEventId`).

**And if the payment provider charged but the response was lost?** The operation becomes
UNKNOWN, and the reconciler asks the provider with backoff, using the same operation id. It is
never retried blindly. After a bounded number of attempts it escalates to manual review
(`PaymentProcessorIT.crashAfterTheProviderChargedIsReconciledToExactlyOneCapture`).

**How do you prevent overselling across several inventory replicas?** Not with JVM locks: they
do not cross processes. The database row lock decides, with locks taken in a global order (by
SKU) to avoid deadlocks, a short `lock_timeout`, and a bounded retry
(`ReservationConcurrencyIT`, the oversell baseline `UnsafeReadThenWriteBaselineIT`).

**How is the API protected?** Every service validates JWTs itself (issuer, audience, signature,
expiry) and decides roles and ownership. The gateway checks authentication early, rate-limits,
strips cookies, limits sizes, and adds request ids. A forged, expired or misaddressed token is
rejected by all six processes (`CheckoutEndToEndIT.everyServiceRejectsForged...`). Customers see
only their own orders (404 for others, not 403, so ids do not leak).

**What did the load test find?** Three real defects: an outbox claim query that degraded to 33.6 s
on a large backlog and stalled the relay (fixed: 17 ms), a rate-limit deadline that refused
valid orders under bursts (fixed: 500 ms), and stale images from an incremental build (fixed:
clean builds). Also a capacity fact: acceptance (up to about 54 to 94 orders/s, depending on the
run) far exceeds completion on a 1-CPU order service, so a backlog builds under sustained load.
See docs/benchmarks/checkout-load.md.

**What would you change for production?** Several replicas with static Kafka group membership
(the drills measured up to about 40 s of consumer failover after a crash). A managed PostgreSQL
with backups and failover. A Kafka cluster with replication factor 3 and authentication. A
separate Redis for rate limiting. Admission control at the measured completion rate. The relay
woken after commit instead of polling. TLS between services. Real secret management.

## Rejected alternatives

| Alternative | Why not |
|---|---|
| Two-phase commit across services | Couples availability, holds locks across the network, Kafka is not a practical XA participant |
| Optimistic retry loops for stock (read version, update where version) | High contention on popular SKUs means many retries; row locks in a global order decide once |
| Publishing to Kafka inside the request transaction | Not atomic with the database. A crash in between loses or invents events |
| Change-data-capture (Debezium) instead of a polling relay | Another moving part to operate locally. The polling outbox is explainable and measured (its cost shows in the traces) |
| Caching prices for order placement | Would let an order be priced from stale data. Only public product pages are cached |
| In-memory rate limit counters | Not a global limit with several gateway replicas |
| A shared "common" domain library | Couples services' models. Only the event contracts and the messaging mechanism are shared |
| GitHub Actions | Project rule: Jenkins only (ADR 0013) |

## Where the evidence is

- Tests: PROJECT_STATUS.md (counts per suite).
- Failures: docs/reliability/failure-drills.md (drills, alert drill, findings).
- Load: docs/benchmarks/checkout-load.md (three runs, before and after the relay fix).
- Traces and dashboards: docs/observability/evidence.md.
- Decisions: docs/adr/.
