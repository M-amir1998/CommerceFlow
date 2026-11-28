# Changelog

All notable changes are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
[Semantic Versioning](https://semver.org/). No release has been tagged yet.

## [Unreleased]

### Added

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
