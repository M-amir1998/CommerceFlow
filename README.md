# CommerceFlow

Event-driven e-commerce backend in Java 21 and Spring Boot: limited stock, concurrent buyers,
independent service databases, Kafka, and a simulated payment provider. Every guarantee is
backed by a test that tries to break it.

![Java 21](https://img.shields.io/badge/Java-21-blue) ![Spring Boot 4.1](https://img.shields.io/badge/Spring%20Boot-4.1.3-green) ![License: MIT](https://img.shields.io/badge/license-MIT-lightgrey)

> **Status: v0.1.0, a development release built and tested locally.** All 16 planned milestones are
> implemented. PROJECT_STATUS.md marks each item VALIDATED, IMPLEMENTED or BLOCKED with evidence.
> Not claimed: production readiness, high availability, exactly-once delivery, any compliance.
> Payments are **simulated**: no card data and no money is involved. The Jenkins pipeline has
> **not** run on a Jenkins controller yet; its gates run locally (`scripts/ci-local.sh`).

![A real run of the showcase: 20 buyers race for 5 units, a duplicate request, a compensated checkout](docs/assets/checkout-demo.gif)

*A real transcript of `java scripts/demo/Demo.java showcase` against the local stack, rendered by
[docs/assets/render_demo_gif.py](docs/assets/render_demo_gif.py). Nothing in it is scripted text:
20 concurrent buyers (sent to the order service directly, since the gateway would rate-limit one
customer's burst), 5 units, exactly 5 confirmed; a retried request returns the same order; a
rejected capture is compensated.*

## The problem

Accept orders for limited stock under concurrent requests. Coordinate stock and payment across
independent service databases with no distributed transaction. Survive duplicate messages,
crashes and outages. Prove it with tests, failure drills and measured load, not claims.

## Architecture

```mermaid
flowchart LR
  client([Client]) -->|JWT| gw[API gateway<br/>allowlist, edge auth,<br/>rate limit, request ids]
  gw --> product[Product service<br/>catalog, Redis read cache]
  gw --> order[Order service<br/>idempotent API, saga]
  order -->|price lookup<br/>breaker + bulkhead| product
  order <-->|commands / events<br/>outbox + inbox| kafka[(Kafka)]
  kafka <--> inventory[Inventory service<br/>row-locked reservations]
  kafka <--> payment[Payment service<br/>simulated provider, ledger]
  kafka --> notify[Notification worker]
  product --- pdb[(catalog)]
  order --- odb[(orders)]
  inventory --- idb[(inventory)]
  payment --- paydb[(payments)]
  notify --- ndb[(notifications)]
  kc[Keycloak] -. OIDC tokens .- client
```

Each service owns its PostgreSQL database and migrations; nothing reads another service's
tables. The order service orchestrates the checkout as a saga with explicit compensation. Every
message goes through a transactional outbox, and every consumer deduplicates through an inbox.
Delivery is at-least-once with idempotent effects.

### Checkout

```mermaid
sequenceDiagram
  participant C as Client
  participant O as Order service
  participant I as Inventory
  participant P as Payment (simulated)
  C->>O: POST /orders (Idempotency-Key)
  O->>O: claim key, freeze prices, store order + outbox (one tx)
  O-->>C: 202 Accepted (durable, outcome pending)
  O->>I: ReserveInventory
  I-->>O: InventoryReserved
  O->>P: AuthorizePayment
  P-->>O: PaymentAuthorized
  O->>I: CommitInventory
  I-->>O: InventoryCommitted
  O->>P: CapturePayment
  P-->>O: PaymentCaptured
  O->>O: CONFIRMED, notify
```

### When a step fails

```mermaid
sequenceDiagram
  participant O as Order service
  participant I as Inventory
  participant P as Payment (simulated)
  Note over O,P: stock committed, then the capture is rejected
  P-->>O: PaymentOperationFailed (CAPTURE_REJECTED)
  O->>I: ReverseInventory
  I-->>O: InventoryReversed
  O->>P: VoidPayment
  P-->>O: PaymentVoided
  O->>O: FAILED (stock back, authorization voided)
  Note over O: an outcome that cannot be known goes to MANUAL_REVIEW, never to CONFIRMED
```

## Guarantees and where they are proven

| Guarantee | Mechanism | Evidence |
|---|---|---|
| Never oversold | row locks in a global order, decided under lock; DB constraints | 20 buyers for 5 units; 500 attempts for 100 units in every load run: exactly 100 confirmed |
| Charged at most once | saga-chosen operation ids, unique ledger entries, reconciliation of unknown outcomes | counted at the simulated provider in every drill and load study |
| One order per idempotency key | key claim + canonical request hash | 180 concurrent replays, one order per key; mismatching bodies get 409 |
| No lost messages | transactional outbox | Kafka frozen under load: 6,551 of 6,551 orders confirmed afterwards |
| Duplicates have no effect | inbox in the same transaction as the effect | redelivery after commit-before-ack tests |
| Every accepted order ends terminal | deadlines, compensation, manual review | saga budget drill; crash drills |
| Crash-safe | durable saga state | payment, inventory and order services killed (`kill -9`) mid-checkout: all recovered, charged once |

Limitations: single-node Kafka and PostgreSQL locally (no HA), at-least-once (not exactly-once)
delivery, Kafka without authentication, one CPU per service in the measured setup. Details:
[failure drills](docs/reliability/failure-drills.md), [load studies](docs/benchmarks/checkout-load.md).

## Quick start

Requirements: JDK 21 (or `scripts/bootstrap-jdk.sh` for a portable one), Docker with about
3 GiB of free memory, Git.

```bash
scripts/init-env.sh            # .env with generated local secrets (git-ignored, never printed)
scripts/build-images.sh        # clean build: jars, then six service images
scripts/demo.sh                # starts the stack, places an order through the gateway, shows the result
scripts/observe.sh             # optional: Prometheus, Grafana (http://127.0.0.1:3000), Jaeger (http://127.0.0.1:16686)
docker compose --profile demo down
```

PowerShell: `scripts\init-env.ps1`, `scripts\build-images.ps1`, `scripts\demo.ps1`,
`scripts\observe.ps1`. Build and test only: `./mvnw verify` (unit), `./mvnw -Pintegration verify`
(Testcontainers; needs Docker). More: [local stack](docs/development/local-stack.md).

## API

All public traffic goes through the gateway on `127.0.0.1:8080`. Tokens come from Keycloak
(client credentials for automation; `scripts/demo/Demo.java` shows the full flow).

```bash
curl http://127.0.0.1:8080/api/v1/products?size=5                       # public catalog
curl -X POST http://127.0.0.1:8080/api/v1/orders \
  -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: $(uuidgen)" \
  -H 'Content-Type: application/json' -d '{"items":[{"sku":"DEMO-MUG","quantity":1}]}'
# -> 202 Accepted, Location: /api/v1/orders/<id>; poll it until CONFIRMED, FAILED or MANUAL_REVIEW
```

Errors are RFC 9457 `application/problem+json` with a stable `code`. Admin and internal APIs are
never routed by the gateway. API contracts: `contracts/openapi`; event contracts: `contracts/events`.

## Measured evidence

| | Result (one laptop, synthetic data; not capacity claims) |
|---|---|
| Load ladder, 10 to 100 clients | acceptance 37 to 54 orders/s (fixed run); completion CPU-bound in order-service (1 CPU), so backlogs build under sustained load and drain afterwards |
| Broker frozen 30 s under load | all 6,551 orders confirmed; backlog of 11,035 drained |
| Outbox claim query, 12,000-message backlog | **33.6 s → 17 ms** after the fix (found by the load test) |
| Crash drills | services killed and restarted: recovered in about 31 to 39 s after ready (Kafka session timeout), charged once |
| Product cache hit vs database | p50 1.3 ms vs 3.0 ms, about 3x throughput |

![Recovery: outbox backlog and drain around a broker freeze](results/B20261129T171244Z/plots/recovery.png)

Both SLO objectives are **missed** under sustained load on this hardware, and the report says
so: [checkout-load.md](docs/benchmarks/checkout-load.md).

## Observability

One checkout is one trace across all six services (trace context is carried through the outbox).
Prometheus metrics with bounded labels, five provisioned Grafana dashboards, eight alert rules
with runbooks.

![Compensated checkout in Jaeger: 61 spans, 6 services](docs/observability/img/jaeger-compensation-trace.png)

More: [evidence from a real run](docs/observability/evidence.md), [runbooks](docs/observability/runbooks.md).

## Tests and CI

481 automated tests, all passing in the release-gate run (2026-11-29):

| Suite | Tests | What it runs against |
|---|---|---|
| Unit, contract and architecture (`./mvnw verify`) | 292 | domain rules, event schemas in both directions, ArchUnit layering |
| Integration (`./mvnw -Pintegration verify`) | 170 | real PostgreSQL, Kafka and Redis in Testcontainers |
| End to end | 19 | all six services as real processes: 9 checkout scenarios, 7 failure drills (kills, freezes), 3 against the real Keycloak |

SpotBugs (effort Max) and Spotless fail the build. Every suite and command is listed in
[PROJECT_STATUS.md](PROJECT_STATUS.md).

CI is Jenkins only (no GitHub Actions): [Jenkinsfile](Jenkinsfile), [docs/ci/jenkins.md](docs/ci/jenkins.md).
The pipeline has not run on a Jenkins controller; `scripts/ci-local.sh` runs the same gates
locally (secret scan, formatting, tests, SpotBugs, SBOM, integration, end-to-end, Trivy scans of
jars and images, Helm validation), and its latest result is recorded there.

## Security

Every service validates JWTs itself (issuer, audience, signature, expiry) and enforces roles and
ownership; the gateway adds an early check, rate limits, size limits and request ids. Forged,
expired and misaddressed tokens are rejected by all six processes in the end-to-end suite.
Containers run as non-root with read-only file systems; secrets are generated locally and never
committed. See [security](docs/architecture/security.md) and [SECURITY.md](SECURITY.md).

## Deployment profiles

| Profile | What | Validated |
|---|---|---|
| `./mvnw verify` | unit, contract and architecture tests | yes |
| Compose `core` / `demo` | business services; plus gateway and notifications | yes (demo run, about 2.6 GiB) |
| `compose.observe.yaml` | Prometheus, Grafana, Jaeger | yes |
| Helm chart | six services, probes, NetworkPolicies, optional HPA, PDB, ingress | lint and schema (kubeconform); deployed on kind (Kubernetes 1.34.11), demo order CONFIRMED. NetworkPolicy enforcement **blocked** on this machine ([details](docs/deployment/kubernetes.md)) |

## Design decisions

[ADRs](docs/adr/): Java and Spring versions; independent services with owned databases; money in
minor units; stock locking; idempotency contract; at-least-once Kafka with idempotent effects;
the shared messaging library; the orchestrated saga and why not 2PC; OIDC everywhere; bounded
resources; Redis failure modes; trace context through the outbox; Jenkins-only CI.

## Documentation

- [Architecture overview](docs/architecture/overview.md), per-service docs, [checkout saga](docs/architecture/checkout-saga.md), [messaging](docs/architecture/messaging.md), [resilience](docs/architecture/resilience.md), [caching](docs/architecture/caching.md), [gateway](docs/architecture/gateway.md), [security](docs/architecture/security.md)
- [Tutorials](docs/tutorials.md): add a filter, add a state, evolve an event, debug a stuck order, roll back safely
- [Interview guide](docs/interview-guide.md): trade-offs, invariants, rejected alternatives
- [Runbooks](docs/observability/runbooks.md), [DLQ redrive](docs/operations/dlq-redrive.md), [Kubernetes](docs/deployment/kubernetes.md)
- [Project status](PROJECT_STATUS.md), [changelog](CHANGELOG.md), [contributing](CONTRIBUTING.md)

## Repository layout

```text
services/            product, inventory, order, payment, notification-worker, api-gateway
libs/                messaging (outbox, inbox, DLQ), security (resource-server baseline)
contracts/           event envelope and schemas, OpenAPI documents, examples
integration-tests/   end-to-end suite and failure drills (real processes and containers)
tools/dlq-redrive/   operator CLI for dead letters (dry run, audit)
benchmarks/          k6 workloads and the orchestrator; results/ holds recorded runs
deployment/          Compose bootstrap, Dockerfile, Helm chart, kind setup, observability config
docs/                architecture, ADRs, tutorials, runbooks, evidence
scripts/             init-env, demo, build-images, observe, reset, ci-local, doctor
```

## License

[MIT](LICENSE). Repository: https://github.com/M-amir1998/CommerceFlow. This is a learning and
portfolio project; contributions and questions are welcome (see CONTRIBUTING.md).
