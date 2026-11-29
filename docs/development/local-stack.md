# Local stack (Docker Compose)

> **Development topology only.** One PostgreSQL server with one database and role per service,
> one Kafka broker (replication factor 1), Keycloak in dev mode, and a cache-only Redis. Nothing
> is highly available, and none of this is a production deployment.

## Profiles

| Profile | Starts | Use |
|---|---|---|
| (none) | postgres, kafka, keycloak, redis | Infrastructure for running services from the IDE or for tests |
| `core` | infrastructure, topic creation, product, inventory, payment and order services | Backend without the edge |
| `demo` | `core`, plus notification-worker and api-gateway | The full authenticated workflow |
| observe (overlay `compose.observe.yaml`, `scripts/observe.sh`) | `demo` plus Prometheus, Grafana and Jaeger, and trace export from every service | Metrics, dashboards, traces ([docs/observability](../observability/README.md)) |

Every profile uses real Keycloak tokens. No profile disables authentication.

## Commands

| Step | Bash | PowerShell |
|---|---|---|
| Secrets (once) | `scripts/init-env.sh` | `scripts\init-env.ps1` |
| Build jars and images | `scripts/build-images.sh` | `scripts\build-images.ps1` |
| Start everything | `docker compose --profile demo up -d --wait` | same |
| Demo (start if needed, order through the gateway) | `scripts/demo.sh` | `scripts\demo.ps1` |
| Status | `docker compose --profile demo ps` | same |
| Logs of one service | `docker compose logs -f order-service` | same |
| Stop (keep data) | `docker compose --profile demo down` | same |
| Reset (dry run, then delete project volumes) | `scripts/reset.sh`, then `scripts/reset.sh --yes` | `scripts\reset.ps1`, then `-Yes` |

`init-env` generates every password and client secret into `.env` (git-ignored) and never prints
them. The demo reads the two client secrets from `.env` and keeps tokens in memory only.

## Images (`deployment/docker/Dockerfile`)

- One recipe for all six services (`--build-arg SERVICE=<module>`). The jar is built on the
  host, so the image build needs no Maven, network or credentials, and `.dockerignore` sends
  only the jars to the daemon.
- Base: `eclipse-temurin:21-jre-alpine`, pinned by digest (Temurin 21.0.13.1+2, Alpine 3.24).
  It is a JRE, not a JDK.
- Spring Boot layers (dependencies, loader, snapshot dependencies, application), so a code
  change rebuilds only the small top layer.
- Runs as uid 10001 with no shell login. In Compose the containers also run with a read-only
  root filesystem (`/tmp` is a 64 MB tmpfs), `cap_drop: ALL` and `no-new-privileges`.
- JVM: `-XX:MaxRAMPercentage=60` of the container limit (512 MB, so a heap of about 300 MB),
  `-XX:+ExitOnOutOfMemoryError`, Serial GC (single-core-friendly, small footprint), 512 KB thread
  stacks.

## Startup ordering

Health checks, not sleeps:

1. postgres (`pg_isready`), kafka (`kafka-broker-api-versions`), redis (`PING`), keycloak
   (`/health/ready` on the management port).
2. kafka-init creates the topics and DLQ topics and exits 0. The services wait for
   `service_completed_successfully`.
3. Each service runs its Flyway migrations at start. Its health check is
   `/actuator/health/readiness`.
4. order-service waits for product-service. The gateway waits for product-service,
   order-service and Redis.

`docker compose up --wait --wait-timeout 300` returns when everything is healthy, or fails
after 5 minutes.

## Networking

- Inside the Compose network: `postgres:5432`, `kafka:29092`, `redis:6379`, `keycloak:8080` and
  the service names.
- Published on `127.0.0.1` only: gateway 8080 (the public entrypoint), services 8081 to 8085
  (admin and operator APIs, used by the demo for fixtures), and PostgreSQL, Kafka, Redis and
  Keycloak for development tools. Nothing listens on other interfaces.
- Tokens: Keycloak issues them for `http://127.0.0.1:8180/realms/commerceflow` (the URL the
  host uses). Inside the network, services fetch the signing keys from `keycloak:8080`, and the
  issuer claim is still checked against the public URL.

## Verified run (2026-11-29, Windows 11, Docker Desktop 29.8.1, WSL2 VM with 7.6 GiB)

| Check | Result |
|---|---|
| `docker compose --profile demo config` | valid; `core` resolves to postgres, kafka, kafka-init, redis, keycloak and the four business services |
| `docker compose --profile demo build` | 6 images, 411 to 446 MB each; application layer 745 kB, dependency layer 62 MB; `id` gives uid 10001 |
| `docker compose --profile demo up -d --wait` | all 10 long-running containers healthy, kafka-init exited 0, about 2 minutes from create to a healthy gateway (Keycloak is the slowest) |
| `scripts/demo/Demo.java` | Keycloak client-credentials tokens, product and stock fixtures, catalog through the gateway, order 202, then RESERVING, AUTHORIZING, COMMITTING_STOCK, CONFIRMED; stock 5 to 4; ledger AUTHORIZED, CAPTURED; notification ORDER_CONFIRMED:SENT |
| Re-run | Fixtures reused (`product: already exists`); a new order each time |
| `scripts/reset.sh` (dry run) | Lists only `commerceflow_kafka-data` and `commerceflow_postgres-data`; deletes nothing |
| `core` profile on its own | configuration validated only; not started separately |

Memory after the demo (`docker stats`, idle):

| Container | Memory | Limit |
|---|---|---|
| keycloak | 602 MiB | 1 GiB |
| kafka | 445 MiB | 1 GiB |
| product-service | 303 MiB | 512 MiB |
| order-service | 249 MiB | 512 MiB |
| payment-service | 238 MiB | 512 MiB |
| inventory-service | 234 MiB | 512 MiB |
| notification-worker | 231 MiB | 512 MiB |
| api-gateway | 210 MiB | 512 MiB |
| postgres | 53 MiB | 512 MiB |
| redis | 10 MiB | 128 MiB |
| **total** | **about 2.6 GiB** | 5.6 GiB |

### Defect found by the real stack: the gateway kept stale DNS answers

The first re-run of the demo failed. Order placement through the gateway answered 503, while the
same request sent directly to order-service was accepted. Keycloak had been recreated with a new
IP and, being dev-mode, a newly imported realm with new signing keys. The gateway's Reactor
Netty resolver caches DNS answers for the TTL Docker's DNS sends (up to 600 s), so the JWKS
refetch for the new key id still went to the old address. The servlet services use the JVM
resolver (30 s) and had recovered on their own.

Fix: `DnsConfig` makes the gateway's upstream client and its JWKS client use the JVM resolver.
The error log now names the whole cause chain (class names only, for example
`IllegalStateException <- ConnectException`). Regression test:
`GatewayIT.upstreamAndJwksClientsUseTheJvmResolver`.

Drill after the fix: Keycloak and order-service were force-recreated while the gateway kept
running. They swapped addresses (Keycloak 172.20.0.5 to .8, order-service .8 to .5, the worst
case for a stale cache). The first order through the gateway after both were healthy again was
accepted 2 s later, without a gateway restart.

### Known quirks

- Keycloak runs in dev mode without a volume. Every recreation re-imports the realm with new
  keys, so earlier tokens stop validating. That is expected locally. Request a new token.
- On this Windows machine, `docker compose up` launched from different shells computed different
  config hashes for the three services with bind mounts (postgres, keycloak, kafka-init) and
  recreated them, although `docker compose config` rendered identical output. Data survives
  (named volumes), but Keycloak keys change (see above). Using the scripts from one shell avoids
  it. The cause was not identified.
- `scripts/provision-databases.sh` is needed once on a PostgreSQL volume created before
  milestone 9 (the notifications database). The init script runs only on an empty volume.
