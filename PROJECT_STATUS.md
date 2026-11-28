# Project status

Status legend: **IMPLEMENTED** (code exists), **VALIDATED** (tests or measurements show it
working, with evidence), **BLOCKED** (cannot run; prerequisite named), **PLANNED** (not started).

| Field | Value |
|---|---|
| Repository | https://github.com/M-amir1998/CommerceFlow |
| Version | 0.1.0-SNAPSHOT (no release tagged) |
| Branch | `main` |
| Current milestone | 1 (foundation): complete locally |
| Last verified remote SHA | recorded in the milestone log below after each push |
| Tested OS | Windows 11 Pro 10.0.26300, Git Bash and Windows PowerShell 5.1 |
| Hardware | 12 logical CPUs, 15.6 GiB RAM, about 70 GiB free disk |
| Java / build | Temurin 21.0.13.1+2 (portable, in `.local/`), Maven 3.9.16 via Wrapper 3.3.4 |
| Frameworks | Spring Boot 4.1.3, Spring Framework 7.0.11, Spring Cloud 2025.1.5 (BOM only) |

## Milestones

| # | Milestone | State | Evidence |
|---|---|---|---|
| 1 | Foundation | VALIDATED (local) | `./mvnw clean verify`: BUILD SUCCESS, 32 tests, 0 failures, 0 skipped, SpotBugs 0 findings, Enforcer passed |
| 2 | Catalog and PostgreSQL | PLANNED | |
| 3 | Inventory concurrency | PLANNED | |
| 4 | Order domain and API | PLANNED | |
| 5 | Event contracts and Kafka | PLANNED | |
| 6 | Outbox and inbox | PLANNED | |
| 7 | Simulated payment | PLANNED | |
| 8 | Saga orchestration | PLANNED | |
| 9 | Notifications, auth, gateway | PLANNED | |
| 10 | Redis and resilience | PLANNED | |
| 11 | Compose and profiles | PLANNED | |
| 12 | Observability | PLANNED | |
| 13 | Failure drills and acceptance | PLANNED | |
| 14 | Benchmarks | PLANNED | |
| 15 | Kubernetes and Jenkins hardening | PLANNED | |
| 16 | Docs, assets and release | PLANNED | |

## Components

| Component | State | Notes |
|---|---|---|
| Parent POM, Enforcer, Spotless, SpotBugs, JaCoCo | VALIDATED | Enforcer rules: Java >= 21, Maven >= 3.9, pinned plugins, no duplicate deps, no JUnit 4 or Log4j 1 |
| Maven Wrapper | VALIDATED | Maven distribution SHA-256 pinned; download verified |
| `product-service` domain (`Money`, `Sku`, `Product`) | VALIDATED | 30 unit tests |
| ArchUnit: domain depends only on the JDK | VALIDATED | 1 rule, passing |
| `product-service` Spring context | VALIDATED | context-load smoke test |
| Other services, contracts, Kafka, PostgreSQL, Redis, Keycloak | PLANNED | |
| Integration tests (Testcontainers) | BLOCKED | Docker Desktop installed but daemon not running on 2026-11-28; none written yet |
| Jenkins pipeline | IMPLEMENTED, not executed | No Jenkins controller available. Local equivalents ran (see below). |
| Compose, Helm, images | PLANNED | |
| Security scans, SBOM | PLANNED | |
| Benchmarks | PLANNED | None have been run; no performance claims are made |

## Test counts (latest local run)

| Suite | Pass | Fail | Skip | Command |
|---|---|---|---|---|
| Unit + ArchUnit (product-service) | 32 | 0 | 0 | `./mvnw clean verify` |
| Integration | not run | | | BLOCKED: no Docker daemon |

Coverage is reported (`services/product-service/target/site/jacoco/`) but not gated until a
baseline exists across business modules.

## Invariants

| Invariant | State |
|---|---|
| Money never uses floating point; arithmetic overflow fails loudly | VALIDATED (`MoneyTest`) |
| Product price strictly positive; name non-blank and bounded; SKU canonical | VALIDATED (`ProductTest`, `SkuTest`) |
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
- **Group id `io.github.m-amir1998.commerceflow`, package `io.github.mamir1998.commerceflow`:**
  based on a namespace the owner controls (GitHub), not an unowned domain.

## Git verification log

| Milestone | Commit | Author/committer verified | Pushed | Remote SHA verified |
|---|---|---|---|---|
| 1 | see `git log` (subject `chore: bootstrap CommerceFlow Java platform`) | pending | pending | pending |

## Blockers

1. **Docker daemon not running:** blocks Testcontainers integration tests, Compose and image
   builds. Docker Desktop is installed; it needs to be started (milestone 2 attempts this).
2. **No Jenkins controller:** the pipeline is unexecuted. Local equivalents are reported instead.
