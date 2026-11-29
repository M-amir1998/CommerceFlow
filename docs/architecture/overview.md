# Architecture overview

> This document describes the **target** design. Implementation status per component is in
> [PROJECT_STATUS.md](../../PROJECT_STATUS.md). Sections are refined as each milestone lands.

## Components and ownership

| Component | Owns | Talks to |
|---|---|---|
| API gateway | Edge routing, JWT validation, request IDs, size limits, rate limits ([details](gateway.md)) | Product, order (HTTP) |
| Product service | Products, SKUs, prices, product lifecycle | Own DB; Redis cache |
| Order service | Orders, price snapshots, idempotency records, saga state | Product (HTTP price lookup), Kafka |
| Inventory service | Stock on hand, reservations, commit/release/reversal | Own DB, Kafka |
| Payment service | Payment operations, append-only ledger, simulated provider | Own DB, Kafka |
| Notification worker | Notification records written to a local fake sink ([details](notification-worker.md)) | Own DB, Kafka |
| Keycloak | Users, roles, OIDC clients (versioned realm import, [details](security.md)) | Issues tokens |

Rules that hold for every service:

- A service reads and writes only its own database. No cross-service SQL, no shared JPA entities.
  Locally, one PostgreSQL server hosts separate logical databases with separate credentials.
- Two shared artifacts exist: a contracts module with immutable event DTOs and schemas, and a
  messaging-mechanism library (outbox relay, inbox, DLQ wiring; ADR 0007) with no domain code
  and no schema of its own.
  There is no shared domain or "common" library. Small value objects such as `Money` are
  deliberately duplicated per service so that each service can evolve them independently.
- There are no circular service dependencies. Notifications never influence order outcomes.

## Checkout flow (target)

The order service orchestrates a saga. Each step is a local transaction plus an outbox message.

```mermaid
sequenceDiagram
  participant C as Client
  participant O as Order service
  participant I as Inventory
  participant P as Payment (simulated)
  C->>O: POST /api/v1/orders (Idempotency-Key)
  O-->>C: 202 Accepted + Location
  O->>I: ReserveInventory
  I-->>O: InventoryReserved
  O->>P: AuthorizePayment
  P-->>O: PaymentAuthorized
  O->>I: CommitInventory
  I-->>O: InventoryCommitted
  O->>P: CapturePayment
  P-->>O: PaymentCaptured
  O->>O: CONFIRMED
```

Details, guards and compensation diagrams: [checkout-saga.md](checkout-saga.md).

## Layering inside a service

Package by feature, with a framework-free domain core:

```text
<service>/
  domain/        business rules and invariants; depends only on the JDK (ArchUnit-enforced)
  application/   use cases, transaction boundaries, ports (interfaces) for outside systems
  adapter/in/    HTTP controllers, Kafka listeners, request/response DTOs
  adapter/out/   JPA/JDBC persistence, Kafka publishing, HTTP clients
```
