# Changelog

All notable changes are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
[Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added

- `Retry-After` on the order service's 503 `CATALOG_UNAVAILABLE`: the circuit breaker's open
  period while it is open, otherwise 1 s. The showcase client honours it.

### Changed

- Version 0.2.0-SNAPSHOT (development after `v0.1.0`).

### Fixed

- The first checkout burst after a start was refused with 503. A fresh product-service answered
  20 concurrent first price lookups in 3.4 to 4.0 s, beyond the order service's 2 s read
  timeout, so the lookups timed out and opened the circuit breaker (a cold showcase run accepted
  0 of 20 orders). product-service now warms its lookup path against its own port before it
  reports ready (`LookupWarmUp`, bounded, best effort). Measured after a fresh start: 20
  concurrent first lookups in 17 to 168 ms; a cold showcase run accepted 20 of 20, with only the
  four lookups beyond the bulkhead's 16 shed and retried.

## [0.1.0] - 2026-11-29

First development release, built and tested locally (not production-ready; payments are
simulated). Release gate: one `./mvnw clean verify -Pintegration` run with 481 tests passing,
Gitleaks and Trivy scans clean, Helm validation, and a recorded showcase run.

### Added

- Documentation: ADRs 0010 to 0013 (bounded resources, Redis failure modes, trace context
  through the outbox, Jenkins-only CI), tutorials, an interview guide, and operational runbooks
  for Kafka, Redis and PostgreSQL outages, outbox growth, rate limiting, resource exhaustion,
  migration failures and a local reset.
- `Demo.java showcase`: 20 buyers race for 5 units, a duplicate request, and a compensated
  checkout, printed as a timestamped transcript. `docs/assets/render_demo_gif.py` renders the
  README animation from a recorded transcript, with a manifest (source, hash).
- Helm chart for the six services (probes, rolling updates, hardened security contexts,
  per-service NetworkPolicies, optional HPA, PDB and ingress), schema-validated with
  kubeconform, plus a kind setup that deploys it with dev-only dependencies and runs the demo.
- Jenkinsfile hardened: Gitleaks secret scan, CycloneDX SBOM, Trivy dependency and image scans,
  Helm lint and schema checks, a separate authenticated end-to-end stage, and opt-in failure
  drills, load test, kind deployment and docs-drift stages. All tools are pinned images.
  `scripts/ci-local.sh` runs the same gates locally.
- Load studies (`benchmarks/`): a k6 2.4 script and a Python orchestrator with a resource guard,
  a clean warm-up, quiescence between studies, completion times from database timestamps,
  independent invariants per service database, Prometheus resource capture, plots and a
  `--recheck` mode. Studies: a concurrency ladder (10 to 100 clients, two passes), limited stock
  (100 units, 500 attempts), idempotency contention, and a broker freeze under load. Three
  recorded runs in `results/`; report in `docs/benchmarks/checkout-load.md`.
- Failure drills (`FailureDrillsIT`): kill and restart payment, inventory and order services,
  freeze Kafka and PostgreSQL, a slow provider, and an exhausted saga budget, on real processes,
  with safety and liveness checked separately and recovery times recorded. Every specification
  scenario is mapped to a test in `docs/reliability/failure-drills.md`.
- `tools/dlq-redrive`: lists dead letters (metadata only) and redrives explicitly selected records
  to their recorded original topic, with a dry run by default, an operator and a reason, an
  append-only audit log, and repeats refused.
- Observability: a Prometheus endpoint in every service (the gateway's only on an unpublished
  management port) and business metrics with bounded labels (saga backlog by state and the
  oldest running saga, payment outcomes and reconciliation backlog, reservation expirations,
  dead letters). OpenTelemetry tracing: the W3C `traceparent` is stored with each outbox row
  (an additive migration with a format CHECK) and continued by the relay, so one checkout is
  one trace across all services. Baggage is disabled. ECS JSON logs in containers, and bounded
  latency histograms.
- `compose.observe.yaml` and `scripts/observe`: Prometheus 3.16, Grafana 13.3 (five provisioned
  dashboards, generated from a script) and Jaeger 2.23, with loopback ports and short retention.
  Eight alert rules with demo thresholds, runbooks, SLO definitions, and evidence from a real
  run (traces and screenshots).
- Demo `compensation` scenario (capture rejected; the saga reverses stock and voids the payment).
- Full local stack in Compose: one Dockerfile for the six services (Temurin 21 JRE on Alpine,
  pinned digest, Spring Boot layers, uid 10001, container-aware heap), read-only containers with
  all capabilities dropped, memory and CPU limits, health-checked startup ordering (topics before
  services, services before the gateway), profiles `core` and `demo`, and loopback-only ports.
- `scripts/build-images`, `scripts/demo` (Bash and PowerShell; logic in `scripts/demo/Demo.java`):
  real Keycloak tokens without printing them, fixtures, an order through the gateway, polling to
  a terminal state, then stock, ledger and notifications. `scripts/reset`: a dry run by default,
  limited to this Compose project's volumes.

- Gateway rate limiting: Redis token buckets updated atomically by a Lua script on the Redis
  clock, so all replicas share one limit. Order writes are limited per token subject and fail
  closed (503) without Redis. Order and catalog reads fail open, and every decision is counted.
  Over the limit: 429 problem+json with `Retry-After`. Keys hold hashes, never raw ids or IPs.
- Order service: circuit breaker and bulkhead (Resilience4j core API) around the catalog price
  lookup, with logged and metered state transitions. Still no retries. Rejections are the
  existing 503 `CATALOG_UNAVAILABLE`, and no order is created.
- Explicit bounds: Tomcat 50 threads, accept-count 50 and 500 connections in every HTTP service.
  The gateway's upstream pool is FIXED at 200 connections with a 2 s acquire timeout.
- Measured cache vs database comparison (`docs/benchmarks/cache-latency.md`) and a resilience
  overview with the dependency failure matrix and every bound (`docs/architecture/resilience.md`).
- Product read cache (see `docs/architecture/caching.md`): Redis 8.12
  cache-aside for `GET /api/v1/products/{id}` with versioned keys, a 30 s TTL, eviction after
  commit and a Resilience4j circuit breaker. On Redis failure, reads go to PostgreSQL. The
  order service's price lookup never reads the cache. Redis joins Compose (password from
  `init-env`, no persistence, `maxmemory 64mb`, `volatile-lru`, loopback port).
- API gateway (`services/api-gateway`, Spring Cloud Gateway 2025.1, port 8080): routes only
  the public catalog and the order API; checks tokens at the edge (the services still check
  roles and ownership); generates or keeps a bounded `X-Request-Id`; strips cookies; limits
  bodies to 64 KB and headers to 16 KB; maps upstream timeouts, outages and resets to
  problem+json 504, 503 and 502. Added to the end-to-end suite with a checkout driven only
  through the gateway.
- Integration tests now fail instead of hanging: a 10-minute JUnit default timeout and a
  hard Failsafe fork timeout.
- OIDC in every HTTP service (ADR 0009): a shared `security-support` library (Keycloak
  realm-role mapping, stateless bearer-token baseline) and per-service route rules that deny
  anything undeclared. Catalog reads stay public; admin routes need `catalog-admin`,
  `inventory-admin` or `operations-admin`; the internal reservation API needs
  `internal-service`.
- Keycloak 26.8.2 (pinned digest) in Compose with a versioned realm import
  (`deployment/keycloak/`): roles, a PKCE public client, client-credential clients for
  automation, no password grant, and secrets as environment placeholders. `init-env`
  now also generates `*_SECRET` values.
- Security tests: per-service route tests, an end-to-end scenario rejecting forged, expired,
  misaddressed and unsigned tokens in all five processes, and `KeycloakRealmIT` against the
  real Keycloak image.
- Notification worker (`services/notification-worker`, port 8085, own `notifications`
  database): consumes `order.events`, records one notification per order and outcome
  (confirmed, failed, needs review) with an inbox and a unique business key, and delivers
  at-least-once to a local fake sink (log line) with leases, backoff and FAILED after max
  attempts. Recipients are synthetic `example.invalid` addresses, enforced by a CHECK
  constraint. Read-only operator API. Added to the end-to-end suite.
- `integration-tests` module: a cross-service end-to-end suite that launches the product,
  inventory, payment and order jars as processes against Testcontainers PostgreSQL and Kafka,
  with a test-only OIDC issuer (WireMock JWKS, per-run RSA key). 7 scenarios, including
  concurrent limited stock.
- Checkout saga (part 2): compensation (release after a decline, void after a rejected stock
  commit, reverse plus void after a failed capture), FAILED only once all compensations are
  confirmed, MANUAL_REVIEW for unknown payment outcomes, failed compensations or exhausted
  budgets, persisted step deadlines with re-sends using the same operation ids, and an
  operator API (inspect, audited retry). Simulator markers 402 (capture rejected) and 505
  (unconfirmable authorization).
- Checkout saga (part 1, ADR 0008): saga state on the order row (V3), an atomic start on
  placement (RESERVING with `ReserveInventory`), a pure decision function with state-table and
  operation-id guards, a coordinator that locks the order and writes the next commands to the
  outbox, and a Kafka listener on `inventory.events` and `payment.events` with an inbox.
- Simulated payment service: three-phase processing (intent, provider call outside any
  transaction, record), a simulated provider with its own ledger, idempotency and lookup by
  operation id, an append-only ledger (database trigger), money guards (capture <=
  authorization, one live capture or void, refunds <= capture), reconciliation of crashes and
  ambiguous timeouts, one-time `PaymentOutcomeUnknown` escalation, and a Kafka consumer with
  inbox and replies through the outbox.
- Idempotent Kafka consumers: inbox table and `InboxStore`, a shared error handler (poison
  straight to `<topic>.dlq` without stack traces, database outages retried indefinitely, others
  retried 3 times), and an inventory command listener that runs the inbox insert, the business
  command and the reply outbox row in one transaction and acknowledges only after commit.
- Transactional outbox relay (`libs/messaging`, ADR 0007): `SKIP LOCKED` claims with leases,
  per-aggregate ordering via a `seq` column, unlimited capped-backoff retries for broker
  outages, FAILED only for non-retryable errors, backlog gauges, and retention cleanup. The
  order service publishes `OrderPlaced` to `order.events`.
- Event contracts module (`contracts/events`): versioned envelope, 25 v1 command and event
  records, topic and header names, JSON Schemas (2020-12) and examples, and a codec with a
  type allowlist, 64 KiB limit, version gate and tolerant reading (ADR 0006). The order
  service now writes the contract `OrderPlaced` v1 payload.
- Single-node Kafka 4.2.2 (KRaft) in Compose with explicit topics and DLQs; a real-broker
  smoke test with Testcontainers.
- Order service: idempotent `POST /api/v1/orders` (ADR 0005) with a canonical request hash,
  frozen catalog prices and a server-computed total, 202 + Location, `GET` by id with
  object-level authorization, keyset-paginated history, the order state transition table,
  and an `OrderPlaced` outbox row written in the same transaction. Secured as an OAuth2
  resource server (JWT, Keycloak realm roles).
- Product service: batch lookup `GET /api/v1/products/lookup?skus=...` (up to 50 SKUs).
- Catalog HTTP client with connect and read timeouts, tested against WireMock.
- Inventory reservation lifecycle: commit, release and reverse with a tested transition table,
  clock-based deadlines (a late commit expires), release tombstones for out-of-order commands,
  and a `SKIP LOCKED` expiry worker (one reservation per transaction, scheduled, bounded).
- Inventory service (part 1): stock items, all-or-nothing multi-SKU reservations with a global
  lock order (ADR 0004), idempotency by order id (`ON CONFLICT DO NOTHING`), durable rejections,
  audited receipts and adjustments, an append-only stock movement ledger, and bounded,
  metered retry on lock conflicts. Concurrency ITs cover oversell, deadlock and duplicate
  commands, plus a test-only unsafe baseline that shows the oversell being prevented.
- `scripts/provision-databases.sh` (idempotent, adds new service databases to an existing
  volume). `init-env` now appends missing keys to an existing `.env`.
- Catalog service on PostgreSQL: Flyway migrations with CHECK/UNIQUE constraints, JPA writes
  with optimistic locking (`ETag`/`If-Match`, 412 on stale versions), explicit-SQL list queries
  with allowlisted sort and filters and bounded paging, RFC 9457 problem responses with stable
  codes, and rejection of unknown JSON properties.
- Testcontainers integration tests: constraints, a duplicate-SKU race, a lost-update race and
  the full HTTP lifecycle. OpenAPI 3.1 contract (`contracts/openapi/product-service.json`) with
  a drift test.
- `compose.yaml` with PostgreSQL (a per-service database and a non-superuser role), plus
  `scripts/init-env.*` to generate local credentials into a git-ignored `.env`.
- Clear startup failure when `CATALOG_DB_PASSWORD` is missing.
- Maven multi-module build: Spring Boot 4.1.3 parent, Maven Wrapper 3.3.4 pinned to Maven 3.9.16
  with a SHA-256 checksum, Enforcer, Spotless (google-java-format), SpotBugs, JaCoCo, and a
  Surefire/Failsafe split.
- `product-service` with a framework-free domain core (`Money`, `Sku`, `Product`) and unit and
  ArchUnit tests.
- Helper scripts: `doctor`, `storage-status`, `bootstrap-jdk`, guarded `clean` (dry run by default).
- Lean `Jenkinsfile`, ADRs 0001-0003, dependency matrix, project status and implementation plan.

### Fixed

- End-to-end harness: six service JVMs starting at once on a memory-starved machine froze and
  missed the readiness window (the release gate failed twice this way). Services now start one
  at a time, each ready before the next. A failed start no longer leaks the launched processes.
- Three HIGH vulnerabilities in transitive dependencies of `kafka-clients` (lz4-java 1.11.2,
  snappy-java 1.1.10.7), fixed by pinning lz4-java 1.11.4 and snappy-java 1.1.10.12.
- The outbox claim query could take 33.6 s on a 12,000-message backlog (a nested loop chosen on
  empty-table statistics), beyond the 5 s statement timeout, so relays stalled exactly when
  behind. It is now one ordered `DISTINCT ON` pass that locks at most `limit` rows by key (17 ms
  on the same data); regression test included.
- The gateway's rate-limit Redis deadline (200 ms) refused valid orders under bursts on a
  1-CPU gateway (fail closed). It is now 500 ms and configurable (`GATEWAY_RL_REDIS_TIMEOUT`).
- `scripts/build-images` now builds with `clean`: without it, a changed library was not
  repackaged into the service jars and the images went stale.
- A frozen database (rather than a refused connection) hung requests on open pooled connections
  indefinitely, because server-side timeouts cannot fire then. Every service now sets a JDBC
  `socketTimeout` (10 s) and a `connectTimeout` (3 s).
- `saga.oldest.active.age.seconds` was computed from `updated_at`, which every deadline re-send
  touches, so a stuck order never looked older than one step timeout and `StuckOrders` could not
  fire. It is now measured from `created_at`.
- `MessagesDeadLettered` missed the first dead letter after a start (lazily created counter, so
  `increase()` saw no change). The rule now also matches series that are new in the window.
- Trace context did not cross services while tracing export was disabled (Boot only propagates
  W3C context when export is on). Export now stays on, and only the exporter requires an
  endpoint.
- The order service's catalog call was not traced (hand-built `RestClient` without the
  observation registry).
- The first gateway rate-limit decision after a start paid for the Redis connection and missed
  its 200 ms deadline (fail open for reads; it would have refused an order write). The
  connection is now opened at startup.
- The gateway resolved hostnames with Reactor Netty's DNS cache, which keeps Docker DNS answers
  for up to 600 s. After Keycloak or a service container was recreated with a new IP, requests
  needing that host failed with 503 until the gateway restarted. The gateway now uses the JVM
  resolver (30 s) for upstreams and JWKS, and logs the full cause chain of upstream failures.
