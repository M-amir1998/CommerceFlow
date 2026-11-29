# ADR 0007: A small shared library for the reliable-messaging mechanism

- Status: accepted (amends [ADR 0002](0002-monorepo-with-independent-services.md))
- Date: 2026-11-29

## Context

ADR 0002 and the brief allow exactly one shared artifact: event contracts and schema utilities.
Three services (order, inventory, payment) need the same correctness-critical mechanism: an
outbox relay (`SKIP LOCKED` claim with leases, per-aggregate ordering, retry and backoff,
crash-window handling), an inbox for deduplication, and Kafka dead-letter wiring. Copying it
three times would triple the chance of a subtle bug in exactly the code that guarantees "no
lost and no duplicated effects", and fixes would have to be applied three times.

## Decision

Add one module, `libs/messaging` (`messaging-support`), with strict limits:

- **Mechanism only:** outbox writer and relay, backlog gauges, inbox insert, consumer error
  handling and DLQ. No domain types, no service names, no business rules.
- **No schema:** each service keeps its own `outbox_message` and `inbox_message` DDL in its own
  Flyway migrations and its own database. The library expects a documented table shape.
- **No shared persistence of business data and no shared repositories.** The library touches only
  the two technical tables.
- **Explicit opt-in:** services `@Import(MessagingConfiguration.class)`. There is no hidden
  auto-configuration.
- **Exit rule:** if the library ever needs a service-specific branch, that code is copied into
  the service instead of being parameterized here.

## Consequences

- Services depend on `event-contracts` and `messaging-support` only. Domain and application
  code stay per service, and ArchUnit rules are unchanged.
- One set of tests (`OutboxRelayIT`, real PostgreSQL and Kafka) covers the relay for every
  service. Each service still has its own end-to-end publishing test.
- A change to the library can affect all services at once. Its tests run in the same reactor
  build as every service.
