# ADR 0002: Maven monorepo with independently deployable services and owned databases

- Status: accepted; amended by [ADR 0007](0007-shared-messaging-mechanism-library.md)
- Date: 2026-11-28

## Context

The system has five business components (product, order, inventory, payment, notification) plus
a gateway. A single developer maintains it on a 16 GB laptop. Independent deployability and
data ownership are the point of the exercise. Many repositories, or one database per container,
would mostly add overhead.

## Decision

- One Git repository and a Maven multi-module build (`services/*`, later `contracts/*`,
  `integration-tests`).
- Each service is its own Spring Boot application with its own executable jar, image,
  configuration, Flyway migrations and logical PostgreSQL database with its own credentials.
- Locally, all logical databases live on **one** PostgreSQL server. A production-like deployment
  could split them without code changes.
- Shared modules: a contracts artifact (event DTOs and schemas) and, since ADR 0007, a small
  messaging-mechanism library (outbox relay, inbox, DLQ wiring). No shared domain, repository or
  "common" library. Small value types such as `Money` are duplicated per service
  on purpose.
- Modules are added only when they contain working code. There are no empty placeholder modules.

## Consequences

- One build verifies everything, and services stay independently testable (`./mvnw -pl
  services/<name> verify`).
- Code duplication of a few value objects is accepted in exchange for independent evolution.
- ArchUnit tests guard layering inside each service. Module boundaries prevent compile-time
  coupling between services.
