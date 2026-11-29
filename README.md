# CommerceFlow

Event-driven e-commerce microservices platform built with Java 21 and Spring Boot. It is a
learning and portfolio project: the goal is a backend whose transactional correctness, failure
handling and engineering trade-offs can be explained, reproduced and tested independently.

> **Status: early development (milestone 16 of 16).** Catalog, inventory, order and a simulated
> payment service run on PostgreSQL. A transactional outbox, idempotent Kafka consumers and DLQs
> connect them. The checkout saga (reserve, authorize, commit stock, capture, confirm, with
> compensation and manual review) runs **end to end across the real services**: an automated suite
> launches the service jars as processes against real Kafka and PostgreSQL. A notification
> worker records each outcome to a local fake sink. Every HTTP service validates Keycloak tokens
> itself (tested against the real Keycloak image), and a thin API gateway is the only public
> entrypoint (route allowlist, edge token check, request ids, Redis-backed rate limits). Product
> reads are cached in Redis with bounded staleness. The whole platform runs in Docker Compose with one
> command (`scripts/demo.sh`), and with `scripts/observe.sh` every checkout is one trace across all
> services, next to Prometheus metrics and Grafana dashboards. Failure drills kill and restart
> services and freeze the broker and the database, then check that nobody was charged twice and no
> stock was lost. k6 load studies measure where it saturates on a laptop (and found a relay bug
> that stalled the outbox under large backlogs, now fixed). Still to come: Kubernetes and the
> release gate. [PROJECT_STATUS.md](PROJECT_STATUS.md) lists what is
> VALIDATED and with which evidence. Benchmark numbers are laptop measurements, not capacity claims.

## The problem

Accept orders for limited stock under concurrent requests. Coordinate inventory and a
**simulated** payment provider across independent service databases. Survive duplicate messages,
crashes and partial failures. Prove it with tests and measured workloads, not claims.

## Target architecture

```mermaid
flowchart LR
  client([Client]) --> gw[API gateway]
  gw --> product[Product service]
  gw --> order[Order service<br/>saga orchestrator]
  order <-- commands / events --> kafka[(Kafka)]
  kafka <--> inventory[Inventory service]
  kafka <--> payment[Payment service<br/>simulated provider]
  kafka --> notify[Notification worker]
  product --- pdb[(catalog DB)]
  order --- odb[(orders DB)]
  inventory --- idb[(inventory DB)]
  payment --- paydb[(payments DB)]
  kc[Keycloak OIDC] -. tokens .- gw
```

Each service owns its own PostgreSQL database and schema migrations. There is no distributed
ACID transaction. The order service runs an orchestrated saga (reserve stock, authorize payment,
commit stock, capture payment, confirm), with explicit compensation, a transactional outbox and
idempotent inbox consumers. Kafka delivery is designed as **at-least-once** with idempotent
business effects. Details: [docs/architecture/overview.md](docs/architecture/overview.md).

## What exists today

| Area | State |
|---|---|
| Maven multi-module build, Maven Wrapper (pinned and checksummed), Enforcer, Spotless, SpotBugs, JaCoCo | Implemented, runs locally |
| `product-service` domain core: `Money` (integer minor units), `Sku`, `Product` lifecycle | Implemented, unit tested |
| Catalog REST API: CRUD, lifecycle, filter/sort allowlist, bounded paging, `ETag`/`If-Match` optimistic locking, RFC 9457 errors | Implemented, tested against real PostgreSQL (Testcontainers) |
| Flyway migrations, DB CHECK/UNIQUE constraints, concurrency tests (duplicate-SKU race, lost-update race) | Implemented, passing |
| OpenAPI 3.1 contract with drift test | `contracts/openapi/product-service.json` |
| Inventory service: all-or-nothing, idempotent stock reservations with a global lock order; audited stock movements | Implemented. Tests show no oversell (40 buyers, 10 units), no deadlock and no duplicate holds, against real PostgreSQL |
| Order service: `POST /orders` with `Idempotency-Key` (one order per customer and key, also under concurrency), frozen prices, 202 + Location, keyset history, JWT roles and object-level authorization, transactional outbox row | Implemented, tested against real PostgreSQL with test JWTs |
| Event contracts: versioned envelope, 25 command/event types, JSON Schemas and examples, codec with allowlist, size limit and version gate | Implemented; contract tests and a real-broker test pass |
| Transactional outbox relay and idempotent consumers (inbox, DLQ), shared mechanism library | Implemented; tested on a real broker, including crash windows and a paused broker |
| Simulated payment service: idempotent authorize/capture/void/refund, append-only ledger, reconciliation of crashes and ambiguous timeouts | Implemented; tests show one charge per operation under duplicates, crashes, timeouts and races |
| Checkout saga with compensation (release; void; reverse+void), manual review, deadlines and an audited operator retry | Implemented; tested in-service and end to end |
| Notification worker: one notification per order outcome (inbox plus unique business key), retried delivery to a local fake sink, synthetic `example.invalid` recipients only | Implemented; tested on a real broker and end to end |
| OIDC in every service: Keycloak realm import (PKCE public client, client-credential automation clients, no password grant), audience check, realm roles, deny by default | Implemented; tested per service, end to end with forged tokens, and against the real Keycloak image |
| End-to-end suite: 5 service processes, real Kafka and PostgreSQL, test-only token issuer | 8 scenarios pass, including 20 concurrent buyers for 5 units (exactly 5 confirmed) and forged-token rejection |
| Compose file with PostgreSQL (per-service databases and non-superuser roles) and one Kafka broker (KRaft) | Implemented, started locally |
| ArchUnit layering rules | Implemented, passing |
| Jenkinsfile (lean stages) | Written, **not yet executed on a Jenkins controller** |
| Everything else in the architecture diagram | Planned, see the [implementation plan](docs/development/IMPLEMENTATION_PLAN.md) |

## Quick start

Requirements: JDK 21, Git. Docker is needed later for integration tests and the local stack.

If you don't have a JDK, `scripts/bootstrap-jdk.sh` (Bash) or `scripts\bootstrap-jdk.ps1`
(PowerShell) downloads a portable Temurin 21 into the git-ignored `.local/` folder and verifies
its checksum. It needs no admin rights and does not change PATH.

```bash
# Bash (Linux, macOS, WSL, Git Bash)
scripts/bootstrap-jdk.sh                      # optional
export JAVA_HOME="$(scripts/bootstrap-jdk.sh --print-home)"
scripts/doctor.sh                             # read-only environment check
./mvnw verify                                 # format check, unit tests, SpotBugs, coverage report
```

```powershell
# Windows PowerShell
.\scripts\bootstrap-jdk.ps1                   # optional
$env:JAVA_HOME = (& .\scripts\bootstrap-jdk.ps1 -PrintHome)
.\scripts\doctor.ps1
.\mvnw.cmd verify
```

### Run the whole platform (needs Docker, about 3 GiB of RAM)

```bash
scripts/init-env.sh                 # .env with generated local secrets (git-ignored, never printed)
scripts/build-images.sh             # jars on the host, then six service images
scripts/demo.sh                     # starts the stack, places an order through the gateway, shows the result
docker compose --profile demo down  # stop (data kept); scripts/reset.sh lists what a reset would delete
```

PowerShell: `scripts\init-env.ps1`, `scripts\build-images.ps1`, `scripts\demo.ps1`. Details,
profiles, the measured memory and known quirks: [docs/development/local-stack.md](docs/development/local-stack.md).

### Run one service from the IDE or the shell (needs Docker for its database)

```bash
scripts/init-env.sh                          # writes .env with random local passwords (git-ignored)
docker compose up -d --wait postgres         # PostgreSQL on 127.0.0.1:5432
./mvnw -pl services/product-service package -DskipTests
set -a; . ./.env; set +a                     # export the generated credentials
java -jar services/product-service/target/product-service-0.1.0-SNAPSHOT.jar
```

PowerShell: `.\scripts\init-env.ps1`, then
`Get-Content .env | ForEach-Object { if ($_ -match '^([A-Z_]+)=(.*)$') { Set-Item "env:$($Matches[1])" $Matches[2] } }`
before `java -jar ...`.

Other useful commands:

| Command | Purpose |
|---|---|
| `./mvnw test` | Unit tests only; no Docker, database or broker required |
| `./mvnw -Pintegration verify` | Adds Testcontainers integration tests (needs Docker) |
| `./mvnw spotless:apply` | Format the code (google-java-format) |
| `scripts/storage-status.sh` | Disk usage of project-owned paths |
| `scripts/clean.sh` | Dry run of build-output cleanup; `--yes` to delete |
| `docker compose down` | Stop the local stack (data kept in the `commerceflow_postgres-data` volume) |

## API examples (catalog)

```bash
# Admin routes need an operator token (catalog-admin role) from Keycloak; see docs/architecture/security.md
curl -i -X POST http://127.0.0.1:8081/api/v1/admin/products -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json'   -d '{"sku":"mug-blue-01","name":"Blue mug","price":{"amountMinor":1299,"currency":"EUR"}}'
# -> 201 Created, Location: /api/v1/products/<id>, ETag: "0"

# Update requires the current version; a stale one is rejected instead of overwriting
curl -X PUT http://127.0.0.1:8081/api/v1/admin/products/<id> -H 'If-Match: "0"'   -H 'Content-Type: application/json'   -d '{"name":"Blue mug","price":{"amountMinor":1499,"currency":"EUR"}}'

# List: allowlisted sort fields, bounded page size
curl 'http://127.0.0.1:8081/api/v1/products?sort=price,desc&size=5&skuPrefix=MUG-'
```

```powershell
$body = @{ sku = 'mug-blue-01'; name = 'Blue mug'; price = @{ amountMinor = 1299; currency = 'EUR' } } | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8081/api/v1/admin/products -ContentType 'application/json' -Body $body
Invoke-RestMethod 'http://127.0.0.1:8081/api/v1/products?sort=price,desc&size=5'
```

Errors are `application/problem+json`, for example
`{"status":412,"code":"STALE_VERSION","type":"urn:commerceflow:problem:stale-version",...}`.
Full API: [docs/architecture/catalog-service.md](docs/architecture/catalog-service.md).

## Guarantees and limitations (design intent)

These are the design targets. Each is marked VALIDATED in `PROJECT_STATUS.md` only once a test
demonstrates it.

- No oversell: reserved stock never exceeds stock on hand (guarded SQL updates, DB constraints).
- At most one simulated capture per order payment operation (provider-side idempotency keys).
- Duplicate events are no-ops (inbox table keyed by consumer and event id).
- Confirmed implies captured and stock committed. Unresolved compensation is never shown as success.
- **Not** claimed: exactly-once delivery, high availability (local Kafka and PostgreSQL are
  single node), production readiness, PCI or any other compliance. Payments are simulated; no
  real card data or money is involved.

## Repository layout

```text
services/product-service   catalog service
services/inventory-service stock and reservations
services/order-service     orders and idempotent checkout API
services/payment-service   simulated payments, ledger and reconciliation
services/notification-worker order-outcome notifications to a local fake sink
services/api-gateway       public entrypoint: allowlisted routes, edge token check, request ids
tools/dlq-redrive          operator CLI: inspect and redrive dead letters (dry run, audit)
libs/messaging             outbox relay, inbox, DLQ wiring (mechanism only, ADR 0007)
libs/security              resource-server baseline: Keycloak roles, stateless (ADR 0009)
integration-tests          end-to-end suite launching the service jars (needs Docker)
contracts/events           message envelope, payload records, JSON Schemas, codec
contracts/examples         one example message per type (validated by tests)
contracts/openapi          committed OpenAPI documents, checked by contract tests
deployment/compose         PostgreSQL and Kafka bootstrap for the Compose stack (compose.yaml at the root)
config/spotbugs            static-analysis exclusions (each one justified)
scripts/                   doctor, storage status, JDK bootstrap, guarded cleanup
docs/                      architecture, ADRs, development plan, CI
Jenkinsfile                CI pipeline (Jenkins only)
```

## Documentation

- [Project status](PROJECT_STATUS.md): what is implemented, validated or blocked, with evidence
- [Implementation plan](docs/development/IMPLEMENTATION_PLAN.md) and [next steps](docs/development/NEXT_STEPS.md)
- [Architecture overview](docs/architecture/overview.md), [catalog service](docs/architecture/catalog-service.md), [inventory service](docs/architecture/inventory-service.md), [order service](docs/architecture/order-service.md), [payments](docs/architecture/payment-service.md), [checkout saga](docs/architecture/checkout-saga.md), [notifications](docs/architecture/notification-worker.md), [security](docs/architecture/security.md), [gateway](docs/architecture/gateway.md), [caching](docs/architecture/caching.md), [resilience](docs/architecture/resilience.md), [observability](docs/observability/README.md), [failure drills](docs/reliability/failure-drills.md), [DLQ redrive](docs/operations/dlq-redrive.md), [load studies](docs/benchmarks/checkout-load.md), [messaging](docs/architecture/messaging.md) and [dependency matrix](docs/architecture/dependency-matrix.md)
- [Architecture decision records](docs/adr/)
- [Jenkins CI](docs/ci/jenkins.md)
- [Contributing](CONTRIBUTING.md) and [security policy](SECURITY.md)

## License

[MIT](LICENSE). Repository: https://github.com/M-amir1998/CommerceFlow
