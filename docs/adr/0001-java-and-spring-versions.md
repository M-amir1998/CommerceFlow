# ADR 0001: Java 21 and Spring Boot 4.1 on a blocking servlet stack

- Status: accepted
- Date: 2026-11-28

## Context

The project needs a supported Java LTS and a Spring Boot line with open-source support for the
lifetime of the work. Supported lines on 2026-11-28 were Boot 4.2 (to 2027-12), 4.1 (to
2027-07) and 4.0 (to 2026-12). Boot 4.2.0 had been released nine days earlier. springdoc-openapi,
which the services will use for OpenAPI documents, was built against Boot 4.1.x.

## Decision

- **Java 21 LTS** (Temurin). Boot 4.1 supports Java 17 through 27. Java 25 LTS also exists, but
  21 is the brief's default, and nothing here needs newer language features.
- **Spring Boot 4.1.3** with **Spring Cloud 2025.1.5**, which its release notes declare compatible
  with Boot 4.0.x and 4.1.x.
- Business services use **Spring MVC** (blocking, servlet) with JPA/JDBC. The gateway may use
  the reactive Spring Cloud Gateway server. Reactive and servlet stacks are not mixed within one
  service.
- No Lombok. DTOs are Java records and domain logic is explicit.

## Consequences

- One coherent threading model per service. JDBC transactions, `@Transactional` and thread-bound
  security context work as documented.
- Upgrading to Boot 4.2 / Spring Cloud 2026.0 is a planned, separate change once the ecosystem
  catches up. It is recorded in `docs/development/NEXT_STEPS.md`.
- Versions are verified in `docs/architecture/dependency-matrix.md`.
