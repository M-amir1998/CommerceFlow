# Project status

Status legend: **IMPLEMENTED** (code exists), **VALIDATED** (tests or measurements show it
working, with evidence), **BLOCKED** (cannot run; prerequisite named), **PLANNED** (not started).

| Field | Value |
|---|---|
| Repository | https://github.com/M-amir1998/CommerceFlow |
| Version | 0.2.0-SNAPSHOT (development); latest release `v0.1.0` (see Release gate) |
| Branch | `main` |
| Current milestone | All 16 milestones complete |
| Last verified remote SHA | see the Git verification log below |
| Tested OS | Windows 11 Pro 10.0.26300, Git Bash and Windows PowerShell 5.1 |
| Hardware | 12 logical CPUs, 15.6 GiB RAM, about 70 GiB free disk |
| Java / build | Temurin 21.0.13.1+2 (portable, in `.local/`), Maven 3.9.16 via Wrapper 3.3.4 |
| Frameworks | Spring Boot 4.1.3, Spring Framework 7.0.11, Hibernate 7.4.15, Flyway 12.4.0, Spring Cloud 2025.1.5 (BOM only) |
| Containers | Docker Desktop, Engine 29.8.1 (8 GB VM limit); PostgreSQL 18.7 (pinned digest) |

## Milestones

| # | Milestone | State | Evidence |
|---|---|---|---|
| 1 | Foundation | VALIDATED (local) | `./mvnw clean verify`: BUILD SUCCESS, 32 tests, 0 failures, 0 skipped, SpotBugs 0 findings, Enforcer passed |
| 2 | Catalog and PostgreSQL | VALIDATED (local) | `./mvnw clean verify -Pintegration`: 68 unit + 14 integration tests, 0 failures, 0 skipped; SpotBugs 0; manual smoke run of the jar against Compose PostgreSQL (create, stale update gives 412, wrong currency gives 400, list, actuator/env hidden). EXPLAIN study: VALIDATED, see `docs/benchmarks/catalog-query-plans.md` (run `20261128T232911Z`, 200k synthetic rows) |
| 3 | Inventory concurrency | VALIDATED (local) | inventory-service: 45 unit + 40 integration tests, 0 failures, 0 skipped; SpotBugs 0; manual smoke run of the jar (scheduled expiry observed) |
| 4 | Order domain and API | VALIDATED (local) | order-service: 40 unit + 17 integration tests, 0 failures, 0 skipped; SpotBugs 0. Manual jar run: health UP without Keycloak; anonymous, forged (`alg: none`) and actuator requests answered 401 |
| 5 | Event contracts and Kafka | VALIDATED (local) | contracts/events: 86 unit + 1 real-broker IT, 0 failures; compose Kafka (KRaft) healthy with 10 topics; host listener checked with AdminClient |
| 6 | Outbox and inbox | VALIDATED (local) | `OutboxRelayIT` (6), `OrderPublishingIT` (1), `InventoryCommandHandlerIT` (7), `InventoryMessagingIT` (4, real broker), `FailureClassificationTest` (2) |
| 7 | Simulated payment | VALIDATED (local) | payment-service: 12 unit + 15 integration tests (`PaymentProcessorIT` 14 against real PostgreSQL, `PaymentMessagingIT` 1 on a real broker), 0 failures; SpotBugs 0 |
| 8 | Saga orchestration | VALIDATED (local) | In-service: 16 unit + 15 integration tests. **Cross-service:** `CheckoutEndToEndIT` 7/7 with 4 service processes, real Kafka and PostgreSQL and a test-only token issuer (60 s) |
| 9 | Notifications, auth, gateway | VALIDATED (local) | Part 1 VALIDATED: notification-worker 10 unit + 8 integration tests; end to end, confirmed, failed and review orders each produce one SENT notification. Part 2 VALIDATED: per-service security ITs, forged-token end-to-end scenario, `KeycloakRealmIT` on the real Keycloak 26.8.2 image. Part 3 VALIDATED: `GatewayIT` (7) and a checkout driven only through the gateway in `CheckoutEndToEndIT` (9/9, 6 processes) |
| 10 | Redis and resilience | VALIDATED (local) | Product cache-aside: `ProductCacheIT` (5) on real Redis 8.12 and PostgreSQL, including a stale read after a refused eviction. Gateway rate limiting: `RateLimitIT` (5), with two replicas sharing one bucket and fail-closed order writes. Catalog circuit breaker and bulkhead: `ResilientCatalogPortTest` (3). Explicit Tomcat and gateway pool bounds. Measured cache vs database: hit p50 1.3 ms vs 3.0 ms, about 3x throughput (2 runs, `docs/benchmarks/cache-latency.md`). End to end 12/12 with Redis |
| 11 | Compose and profiles | VALIDATED (local) | Six non-root images from one Dockerfile; `demo` profile: 10 containers healthy in about 2 min, about 2.6 GiB in use; `scripts/demo` places an order through the gateway with real Keycloak tokens to CONFIRMED (stock, ledger, notification checked). The real stack exposed a gateway DNS-cache defect, which is fixed, with a regression test and a recreate drill (recovered 2 s after healthy). `core` profile: configuration only. PowerShell scripts: parse-checked; `demo.ps1` run once (see `docs/development/local-stack.md`) |
| 12 | Observability | VALIDATED (local) | Prometheus endpoint in every service (gateway on an unpublished management port), bounded-label business metrics, OpenTelemetry traces carried across the outbox and Kafka, ECS JSON logs with trace ids, `compose.observe.yaml` (Prometheus, Grafana with 5 provisioned dashboards, Jaeger), 8 alert rules (`promtool` checked), runbooks and SLO definitions. Real run: one checkout = one trace over 6 services (61 spans for a compensation); screenshots in `docs/observability/evidence.md`. `TracePropagationTest` (3), `ObservabilityIT` (2). Alerts not yet seen firing (milestone 13) |
| 13 | Failure drills and acceptance | VALIDATED (local) | `FailureDrillsIT` 7/7 on real processes: payment, inventory and order service killed and restarted, Kafka and PostgreSQL frozen, slow provider, saga budget exhausted. Safety (charged once, stock conserved) and liveness checked separately; recovery times recorded. Every specification scenario is mapped to a test (`docs/reliability/failure-drills.md`). DLQ redrive tool with audit (`DlqRedriveIT` 3, `DlqRedriveTest` 2). Alerts seen firing on the observe stack (`MessagesDeadLettered`, `StuckOrders`). Fixed: hung requests on a frozen database (JDBC socket timeout) and a dead-letter alert that missed the first dead letter |
| 14 | Benchmarks | VALIDATED (local) | k6 2.4 harness with resource guard, quiescence between studies, database-timestamp completion times and independent invariants (`benchmarks/`). Three full runs recorded in `results/`. Fixed run: acceptance peaks at 37 to 54 orders/s; completion is CPU-bound in order-service; limited stock confirms exactly 100 of 100; idempotency exact; a 30 s broker freeze under load fully recovers (6,551 of 6,551 confirmed). The SLOs are missed under sustained load (reported). Found and fixed: outbox claim query 33.6 s to 17 ms on a 12,000-message backlog (the relay had stalled), rate-limit deadline too tight, stale jars without `clean`. `docs/benchmarks/checkout-load.md` |
| 15 | Kubernetes and Jenkins hardening | VALIDATED (local), with blockers | Helm chart: `helm lint --strict` and kubeconform (Kubernetes 1.31 schemas) for the defaults (25 objects) and all optional features (26); deployed to kind (Kubernetes 1.34.11): six pods ready, demo order CONFIRMED. **BLOCKED:** NetworkPolicy enforcement (kindnet's nftables fails on the WSL2 kernel); Kubernetes 1.35+ nodes (cgroup v1 VM). Jenkinsfile with secret scan, SBOM, Trivy jar and image scans, Helm checks, separate end-to-end stage and opt-in drills, load, kind and docs drift. **Not executed on Jenkins** (no controller); `scripts/ci-local.sh` ran all 16 gates: PASS. Three HIGH CVEs in transitive Kafka compression libraries fixed by pinning (0 HIGH or CRITICAL left); gates rerun after the pins: PASS (the end-to-end smoke failed once under host memory pressure, which exposed and fixed leaked service JVMs on a failed start; PASS on rerun) |
| 16 | Docs, assets and release | VALIDATED (local) | README rebuilt around measured evidence, with a demo animation rendered from a real `Demo.java showcase` transcript (20 buyers for 5 units: exactly 5 CONFIRMED; a duplicate POST returns the same order; a rejected capture is compensated). ADRs 0010 to 0013, tutorials, interview guide, runbooks. Release gate passed (below); tagged `v0.1.0` |

## Components

| Component | State | Notes |
|---|---|---|
| Parent POM, Enforcer, Spotless, SpotBugs, JaCoCo | VALIDATED | Enforcer rules: Java >= 21, Maven >= 3.9, pinned plugins, no duplicate deps, no JUnit 4 or Log4j 1 |
| Maven Wrapper | VALIDATED | Maven distribution SHA-256 pinned; download verified |
| `product-service` domain (`Money`, `Sku`, `Product`) | VALIDATED | 30 unit tests |
| ArchUnit: domain depends only on the JDK | VALIDATED | 1 rule, passing |
| Catalog REST API (CRUD, lifecycle, filter/sort allowlist, paging, ETag/If-Match, RFC 9457) | VALIDATED | `ProductWebTest` (13), `ProductApiIT` (3) |
| Catalog persistence (Flyway V1-V2, constraints, optimistic locking, explicit-SQL search) | VALIDATED | `ProductPersistenceIT` (10, including 2 race tests repeated 3x each) |
| OpenAPI contract (`contracts/openapi/product-service.json`) | VALIDATED | `OpenApiContractIT` |
| Gateway rate limiting (Redis token bucket in Lua, per subject or client address; order writes fail closed, reads fail open; 429 with `Retry-After`) | VALIDATED | `RateLimitIT` (5); see `docs/architecture/gateway.md` |
| Catalog-client circuit breaker and bulkhead (Resilience4j core API, observable transitions, 503 without creating an order) | VALIDATED | `ResilientCatalogPortTest` (3); see `docs/architecture/resilience.md` |
| Explicit resource bounds (Tomcat 50 threads, accept 50, 500 connections; gateway FIXED upstream pool 200) | IMPLEMENTED | Configuration only; documented in `docs/architecture/resilience.md`. Saturation behavior is not load-tested yet (milestone 14) |
| Product read cache (Redis cache-aside for `GET /products/{id}`, versioned keys, TTL, after-commit eviction, circuit breaker, fail open to PostgreSQL) | VALIDATED | `ProductCacheIT` (5), `ProductCatalogServiceTest.onlyRealChangesPublishProductChanged`; see `docs/architecture/caching.md` |
| Fail-fast on missing DB password | VALIDATED | `RequiredSettingsCheckTest`, plus manual run (exit 1 with a clear message) |
| Compose PostgreSQL (per-service DB, non-superuser role, loopback port, memory limit 512M) | VALIDATED (local) | `docker compose up -d --wait postgres`; role `catalog_app` has rolsuper=f, rolcreatedb=f |
| Inventory reserve: all-or-nothing, idempotent by order id, durable rejection, conflict detection | VALIDATED | `ReservationRulesIT` (10), `InventoryApiIT` (4) |
| Inventory concurrency: no oversell, no deadlock, duplicate commands | VALIDATED | `ReservationConcurrencyIT` (3 scenarios x 3 repetitions); lock-retry counter asserted 0 |
| Unsafe read-then-write baseline (test-only teaching code) | VALIDATED | `UnsafeReadThenWriteBaselineIT`: 5 buyers promised 1 unit; the real service grants it once |
| Stock movement ledger and conservation check | VALIDATED | `InventoryInvariants`, run after every inventory concurrency/rules test |
| Inventory commit/release/reverse/expiry, tombstones, scheduled expiry worker | VALIDATED | `ReservationLifecycleIT` (13, including 2 races x 3 repetitions), `ReservationTransitionsTest` (32), `InventoryApiIT`; manual run |
| Order placement: idempotency key per customer, canonical request hash, frozen prices, 202 + Location | VALIDATED | `OrderIdempotencyIT` (9, including 10 concurrent identical requests x 3), `OrderApiIT` (7) |
| Order state transition table | VALIDATED (unit) | `OrderDomainTest` (28) |
| Order API security: JWT resource server, roles, object-level authorization (non-owner gets 404) | VALIDATED | `OrderApiIT` (test JWTs), `CheckoutEndToEndIT` (signed tokens, real decoder) |
| OIDC resource server in every HTTP service (shared `security-support` baseline, per-service route rules, deny by default) | VALIDATED | `KeycloakRolesConverterTest` (3), `ProductSecurityIT` (5), `InventorySecurityIT` (4), `PaymentSecurityIT` (3), `NotificationSecurityIT` (3), `CheckoutEndToEndIT.everyServiceRejectsForgedExpiredOrMisaddressedTokens` |
| API gateway (Spring Cloud Gateway 2025.1): route allowlist, edge JWT check, request ids, cookie stripping, 64 KB body and 16 KB header limits, connect/response timeouts, problem+json for 502/503/504 | VALIDATED | `GatewayIT` (7), `CheckoutEndToEndIT.checkoutThroughTheGatewayWithRequestIds`; see `docs/architecture/gateway.md` |
| Keycloak realm import (roles, PKCE public client, client-credential clients, no password grant, secrets as env placeholders) and Compose service | VALIDATED (local) | `KeycloakRealmIT` (3) on `quay.io/keycloak/keycloak:26.8.2`; Compose container healthy in about 80 s at about 590 MiB; claims checked by a local script that never printed tokens |
| Catalog HTTP client: timeouts, failure mapping, tolerant reader | VALIDATED | `HttpCatalogClientTest` (WireMock, 5) |
| Product batch lookup `GET /api/v1/products/lookup` | VALIDATED | `ProductApiIT` |
| Outbox row written atomically with the order | VALIDATED | `OrderIdempotencyIT`; relay PLANNED (milestone 6) |
| Event contracts: envelope, 25 v1 message types, JSON Schemas, examples, codec (allowlist, size limit, version gate) | VALIDATED | `ContractSchemaTest` (75), `EnvelopeCodecTest` (11) |
| Kafka broker (apache/kafka 4.2.2 KRaft, single node) in Compose with explicit topics and DLQs | VALIDATED (local) | `docker compose up -d --wait kafka`, `kafka-init`; about 317 MiB at startup |
| Real-broker produce/consume with headers and per-key ordering | VALIDATED | `KafkaBrokerSmokeIT` (Testcontainers) |
| Transactional outbox relay (shared mechanism library, ADR 0007) | VALIDATED | `OutboxRelayIT` (6), `OrderPublishingIT` (1) |
| Inventory command consumer: inbox dedup, single transaction with reply outbox row, ack after commit | VALIDATED | `InventoryMessagingIT`: duplicate record, crash after commit before ack, reply published |
| Dead-letter handling (poison straight to `<topic>.dlq`, safe headers, consumer continues) | VALIDATED | `poisonMessagesGoToTheDeadLetterTopicWithSafeDiagnostics` |
| Database-outage behaviour on consumers (retry indefinitely, never DLQ) | IMPLEMENTED; classification unit-tested; live outage drill PLANNED (milestone 13) | `FailureClassificationTest` |
| DLQ redrive tooling | PLANNED (milestone 13); manual procedure documented in messaging.md | |
| Simulated payment: three-phase processing, provider idempotency by operation id, append-only ledger, money guards, reconciliation of crashes and ambiguous timeouts, one-time escalation | VALIDATED | `PaymentProcessorIT` (14), `PaymentRulesTest` (5), `PaymentMessagingIT` (1) |
| Checkout saga: atomic start, guarded transitions, compensation (release; void; reverse+void), MANUAL_REVIEW for unknown outcomes or failed compensation, persisted deadlines, audited operator retry | VALIDATED (in-service and end to end) | `SagaCoordinatorIT` (13), saga unit tests (16), `SagaAdminApiIT` (2), `CheckoutEndToEndIT` (7) |
| End-to-end checkout across separate service processes | VALIDATED (local) | `CheckoutEndToEndIT`: happy path, insufficient stock, decline, capture rejected, unknown outcome, duplicate POST and cross-customer denial, 20 buyers for 5 units |
| Notification worker: inbox plus unique business key (one notification per order and kind), at-least-once delivery to a fake sink with leases, backoff and FAILED after max attempts, synthetic `example.invalid` recipients (DB CHECK), DLQ | VALIDATED | `NotificationServiceIT` (7), `NotificationMessagingIT` (1, real broker), `RecipientsTest` (3), `CheckoutEndToEndIT` |
| Redis | PLANNED | |
| Integration tests (Testcontainers) | VALIDATED | Docker Desktop started 2026-11-28; 14 ITs pass |
| Jenkins pipeline | IMPLEMENTED, not executed on Jenkins | No controller available. `scripts/ci-local.sh` runs the same 16 gates with the same pinned images: all PASS (docs/ci/jenkins.md) |
| Compose stack and images | VALIDATED (local) | `docs/development/local-stack.md` |
| Helm chart | VALIDATED (lint, schema, kind deployment) | NetworkPolicy enforcement BLOCKED on this machine (kindnet nftables on WSL2); docs/deployment/kubernetes.md |
| Security scans and SBOM | VALIDATED (local) | Gitleaks (history): 0 findings. Trivy 0.76.2 on jars and six images: 0 HIGH or CRITICAL after pinning lz4-java 1.11.4 and snappy-java 1.1.10.12. CycloneDX 1.6 SBOM, 236 components |
| Benchmarks | VALIDATED (local) | Catalog SQL index study, cache vs database latency, and checkout load and recovery studies (`docs/benchmarks/checkout-load.md`, raw summaries in `results/B2026*`). Laptop numbers only |

## Test counts

Release gate `v0.1.0`: 481 tests in one run. Since then (0.2.0-SNAPSHOT): +1 product-service
integration test (lookup warm-up), +1 order-service unit test (Retry-After); product and order
modules rerun: all pass.

| Suite | Pass | Fail | Skip | Command |
|---|---|---|---|---|
| Unit + web slice + ArchUnit (product-service) | 69 | 0 | 0 | `./mvnw clean verify` |
| Integration, Testcontainers PostgreSQL and Redis (product-service) | 26 | 0 | 0 | `./mvnw -Pintegration -pl services/product-service verify` |
| Unit + ArchUnit (inventory-service) | 45 | 0 | 0 | `./mvnw -pl services/inventory-service verify` |
| Integration, Testcontainers PostgreSQL and Kafka (inventory-service) | 55 | 0 | 0 | `./mvnw -Pintegration -pl services/inventory-service verify` |
| Contract tests (contracts/events) | 86 | 0 | 0 | `./mvnw -pl contracts/events verify` |
| Real Kafka broker smoke (contracts/events) | 1 | 0 | 0 | `./mvnw -Pintegration -pl contracts/events verify` |
| Unit (libs/messaging; failure classification, trace propagation with the real OpenTelemetry bridge) | 5 | 0 | 0 | `./mvnw -pl libs/messaging test` |
| Unit (libs/security; resource-server baseline) | 3 | 0 | 0 | `./mvnw -pl libs/security test` |
| Outbox relay, real PostgreSQL and Kafka (libs/messaging; includes the 12,000-message claim regression) | 7 | 0 | 0 | `./mvnw -Pintegration -pl contracts/events,libs/messaging verify` |
| Unit + WireMock + ArchUnit (order-service) | 61 | 0 | 0 | `./mvnw -pl services/order-service verify` |
| Integration, Testcontainers PostgreSQL and Kafka (order-service) | 35 | 0 | 0 | `./mvnw -Pintegration -pl services/order-service verify` |
| Unit + ArchUnit (payment-service) | 12 | 0 | 0 | `./mvnw -pl services/payment-service verify` |
| Integration, Testcontainers PostgreSQL and Kafka (payment-service) | 20 | 0 | 0 | `./mvnw -Pintegration -pl services/payment-service verify` |
| Unit (notification-worker) | 10 | 0 | 0 | `./mvnw -pl services/notification-worker test` |
| Integration, Testcontainers PostgreSQL and Kafka (notification-worker) | 11 | 0 | 0 | `./mvnw -Pintegration -pl services/notification-worker verify` |
| Integration, WireMock upstream and issuer, real Redis (api-gateway) | 13 | 0 | 0 | `./mvnw -Pintegration -pl services/api-gateway verify` |
| End to end, 5 service processes and the gateway plus PostgreSQL, Kafka, Redis and a test issuer (integration-tests) | 9 | 0 | 0 | `./mvnw -Pintegration verify` |
| Failure drills, real processes and containers (integration-tests) | 7 | 0 | 0 | `./mvnw -Pintegration -pl integration-tests verify -Dit.test=FailureDrillsIT` |
| DLQ redrive tool, unit and real broker (tools/dlq-redrive) | 5 | 0 | 0 | `./mvnw -Pintegration -pl tools/dlq-redrive verify` |
| Real Keycloak 26.8.2 with the realm import, plus product-service (integration-tests) | 3 | 0 | 0 | `./mvnw -Pintegration -pl integration-tests verify -Dit.test=KeycloakRealmIT` |

Coverage (product-service, unit + integration, JaCoCo): 96.0% of lines (453/472) and 79.4% of
branches (104/131). Reported but not gated until a baseline exists across business modules.

## Invariants

| Invariant | State |
|---|---|
| Money never uses floating point; arithmetic overflow fails loudly | VALIDATED (`MoneyTest`) |
| Product price strictly positive; name non-blank and bounded; SKU canonical | VALIDATED (Java: `ProductTest`, `SkuTest`; DB constraints: `ProductPersistenceIT`) |
| SKU unique under concurrent creates (8 threads) | VALIDATED (`concurrentCreatesOfOneSkuProduceExactlyOneProduct`, 3 repetitions) |
| No lost update between two concurrent writers | VALIDATED (`concurrentUpdatesFromTheSameVersionLetExactlyOneWin`, 3 repetitions) |
| Stock: 0 <= reserved <= on_hand (Java plus DB CHECK); reservation all-or-nothing; one reservation per order | VALIDATED (`ReservationRulesIT`, `ReservationConcurrencyIT`) |
| Every stock change is in the movement ledger (conservation) | VALIDATED (`InventoryInvariants`) |
| Reservation never both committed and released; expiry vs commit decided once | VALIDATED (`ReservationLifecycleIT` races) |
| Reversal restores on-hand exactly once | VALIDATED (`committedStockCannotBeReleasedButCanBeReversedExactlyOnce`) |
| One order per (customer, Idempotency-Key); same key with a different request gives 409 | VALIDATED (`OrderIdempotencyIT`) |
| Client cannot set price, total, customer or status | VALIDATED (`clientsCannotSendPricesTotalsOrCustomerIds`) |
| Customer A cannot read customer B's order | VALIDATED with test JWTs (`customersCannotSeeEachOthersOrdersButOperationsAdminsCan`) |
| At most one successful capture per authorization, also under concurrent different capture operations | VALIDATED (`concurrentCapturesOfOneAuthorizationChargeExactlyOnce`) |
| Capture <= authorization, refunds <= capture, no capture after void | VALIDATED (`PaymentRulesTest`, `moneyGuards...`) |
| A crash after the provider charged never leads to a second charge | VALIDATED (`crashAfterTheProviderChargedIsReconciledToExactlyOneCapture`) |
| A timed-out operation is UNKNOWN, never treated as failed; resolved by lookup with the same operation id | VALIDATED (`ambiguousTimeout...`, `prolongedProviderOutage...`) |
| FAILED only after every compensation is confirmed; unresolved compensation is never shown as resolved | VALIDATED (in-service tests and `CheckoutEndToEndIT`) |
| No oversell across services: 20 concurrent checkouts for 5 units confirm exactly 5 | VALIDATED (`limitedStockUnderConcurrentCheckoutsNeverOversells`) |
| Confirmed implies one capture and committed stock | VALIDATED end to end (`happyPath...`: ledger AUTHORIZED+CAPTURED, on-hand deducted) |
| Stock, reservation, idempotency, saga, payment invariants | PLANNED |

## Decisions made without explicit guidance

- **Portable JDK:** no JDK was installed on the machine. A portable Temurin 21 zip was downloaded
  from the Adoptium API into the git-ignored `.local/` directory and checked against the
  published SHA-256. This needed no admin rights and made no PATH or registry changes, so it is
  not a system install. `scripts/bootstrap-jdk.*` reproduces it.
- **Spring Boot 4.1.3 rather than 4.2.0:** 4.2.0 was nine days old and springdoc targets 4.1.x
  (ADR 0001).
- **google-java-format 1.36.1:** 1.37.0 fails inside Spotless 3.12.0.
- **`commons-logging` allowed:** Spring Framework 7 depends on it directly.
- **Strictly positive prices:** the brief says both "non-negative" and "positive" (ADR 0003).
- **Started Docker Desktop:** it was already installed and configured. Starting it needed no
  installation or elevation, and free RAM was checked first (4.2 GiB free).
- **List queries via explicit SQL (`JdbcClient`), writes via JPA:** keeps the SQL easy to EXPLAIN
  and shows both approaches. See `docs/architecture/catalog-service.md`.
- **Deactivation does not affect accepted orders:** they keep their price snapshot
  (`docs/architecture/catalog-service.md`).
- **Inventory uses plain JDBC, no JPA:** every locking statement is visible SQL (ADR 0004).
- **Rejections are stored, not retried:** a retried reserve gets the same answer even after restocking, so late or duplicate commands cannot flip a failed order.
- **Late commit expires instead of committing:** the deadline is decided by the clock under the row lock, not by worker timing.
- **Release before reserve leaves a tombstone**, so a late reserve cannot leak stock.
- **Order API secured with JWT from milestone 4** instead of a temporary trusted header (the brief forbids trusting identity headers). Keycloak wiring comes in milestone 9.
- **Batch catalog lookup** added to product-service, so one bounded call prices a whole order instead of up to 50.
- **JSON Schema used for contract tests, typed records at runtime:** consumers validate through record constructors and the allowlist (no schema engine in the hot path); schemas plus examples are the published contract, checked in both directions.
- **Kafka 4.2.2 broker** to match the client version managed by Spring Boot 4.1.3, rather than the newer 4.3/4.4 broker lines.
- **Shared messaging-mechanism library** (`libs/messaging`, ADR 0007): amends ADR 0002 and the brief's "only contracts are shared" wording, to avoid copying the correctness-critical relay into three services. It contains mechanism only, with no domain code and no schema.
- **Outbox retries forever for broker-unavailable errors** (capped backoff); only non-retryable errors become FAILED, so a long outage never strands messages.
- **Late or invalid commands get a rejection fact, not the DLQ**, so the saga always receives an answer and the answer is stable.
- **Consumers retry database outages indefinitely** (fixed 5 s) instead of dead-lettering healthy commands.
- **The simulated provider keeps its own ledger table** in the payments database (conceptually external), so tests can create the "provider charged, service did not record" gap.
- **No foreign key from payment operations to their parent**: a command naming a non-existent authorization is stored as FAILED so a re-sent command gets the same answer; guards check existence.
- **PaymentOutcomeUnknown only after reconciliation fails repeatedly** (not on the first timeout), published once.
- **End-to-end tests launch the real service jars as processes** with a WireMock-based test-only OIDC issuer (an RSA key generated per run). This is acceptable per the brief for automated tests and is never exposed.
- **Group id `io.github.m-amir1998.commerceflow`, package `io.github.mamir1998.commerceflow`:**
  based on a namespace the owner controls (GitHub), not an unowned domain.

## Git verification log

| Milestone | Commit | Author/committer verified | Pushed | Remote SHA verified |
|---|---|---|---|---|
| 1 | `e1e90da` chore: bootstrap CommerceFlow Java platform | yes (M-amir1998, no trailers) | yes | `e1e90da` = `origin/main` |
| 2 | `0b2afb4` feat(catalog): add transactional product catalog | yes | yes | `0b2afb4` = `origin/main` |
| 2b | `9737f6e` docs(catalog): add measured query-plan study | yes | yes | `9737f6e` = `origin/main` |
| 3a | `afb506a` feat(inventory): enforce atomic stock reservations | yes | yes | `afb506a` = `origin/main` |
| 3b | `c17bb95` feat(inventory): add reservation lifecycle and expiry | yes | yes | `c17bb95` = `origin/main` |
| 4 | `d1161df` feat(orders): add idempotent order creation and state model | yes | yes | `d1161df` = `origin/main` |
| 5 | `e0e82f2` feat(events): add versioned Kafka contracts and transport | yes | yes | `e0e82f2` = `origin/main`. Note: this commit left a trailing blank line in NEXT_STEPS.md (whitespace check flagged it; fixed in the next commit) |
| 6a | `0487bad` feat(messaging): add transactional outbox relay | yes | yes | `0487bad` = `origin/main` |
| 6b | `84f1070` feat(messaging): add idempotent consumer processing | yes | yes | `84f1070` = `origin/main` |
| 7 | `836c736` feat(payments): add idempotent simulated payment lifecycle | yes | yes | `836c736` = `origin/main` |
| 8a | `357652b` feat(checkout): orchestrate durable order saga | yes | yes | `357652b` = `origin/main` |
| 8b | `c904578` feat(checkout): add compensation and reconciliation | yes | yes | `c904578` = `origin/main` |
| 8c | `c9b3f08` test(checkout): verify checkout end to end across services | yes | yes | `c9b3f08` = `origin/main` |
| 9a | `62bf650` feat(notifications): add idempotent confirmation worker | yes | yes | `62bf650` = `origin/main` |
| 9b | `26b96cd` feat(security): enforce OIDC and resource ownership | yes | yes | `26b96cd` = `origin/main` |
| 9c | `71fe102` feat(gateway): add secured API entrypoint | yes | yes | `71fe102` = `origin/main` |
| 10a | `1c053cf` feat(catalog): add bounded Redis read cache | yes | yes | `1c053cf` = `origin/main` |
| 10b | `07e858f` feat(resilience): add bounded caching and rate limiting | yes | yes | `07e858f` = `origin/main` |
| 11 | `25ab04c` feat(deployment): add reproducible resource-bounded local stack | yes | yes | `25ab04c` = `origin/main` |
| 12 | `3564318` feat(observability): instrument checkout and infrastructure | yes | yes | `3564318` = `origin/main` |
| 13 | `67363b8` test(reliability): verify checkout under concurrent failures | yes | yes | `67363b8` = `origin/main` |
| 14 | `8a825e7` feat(benchmarks): add reproducible checkout load and recovery studies | yes | yes | `8a825e7` = `origin/main` |
| 15a | `11add1f` feat(deployment): add Helm-based deployment | yes | yes | `11add1f` = `origin/main` |
| 15b | `7e7cd35` ci: enforce backend quality and security gates | yes | yes | `7e7cd35` = `origin/main` |
| 15c | `f660665` test(e2e): start the service processes one at a time | yes | yes | `f660665` = `origin/main` |
| 16 | see `git log` (subject `docs: publish architecture, measured results and operational guide`), tag `v0.1.0` | yes | yes | checked with `git ls-remote` after the push |

## Release gate (2026-11-29, tag `v0.1.0`)

| Gate | Result |
|---|---|
| `./mvnw clean verify -Pintegration` on the tagged tree (version 0.1.0) | PASS: 481 tests, 0 failures, 0 skipped (292 unit, contract and architecture; 170 integration; 19 end to end, including the 7 failure drills). SpotBugs and Spotless pass |
| Earlier attempts | The same command failed twice in the end-to-end module: six service JVMs starting together froze on this laptop (about 2.4 GB of RAM available, other applications open) and missed the readiness window. Every other module passed. Fixed in the harness (sequential start, `f660665`), not by relaxing a test |
| Secret scan | Gitleaks over the whole history: 0 findings. A working-tree scan finds only git-ignored files (`.env`, `.local/`, `target/`, raw k6 output); no tracked file contains a token |
| Vulnerability scan | Trivy 0.76.2: jars and all six rebuilt images, 0 HIGH or CRITICAL, including unfixed |
| Helm | `deployment/helm/validate.sh`: lint, 25 and 26 objects valid |
| Demo | `Demo.java showcase` against the Compose stack (transcript in `docs/assets`) |
| Jenkins | **Not executed on a controller** (none available); the same gates ran locally |

Not claimed by the tag: production readiness, Jenkins execution, NetworkPolicy enforcement,
meeting the SLOs under sustained load (they are missed on this hardware, see the load report).

## Blockers

1. **No Jenkins controller:** the pipeline is unexecuted. Local equivalents are reported instead.
2. **NetworkPolicy enforcement untested:** kindnet's nftables fails on this WSL2 kernel; the
   policies are applied but not verified (docs/deployment/kubernetes.md).

Resolved: Docker Desktop was installed but stopped. It was started on 2026-11-28 (WSL2 backend
already configured, no elevation or installation needed).
