# Architecture decision records

| ADR | Title | Status |
|---|---|---|
| [0001](0001-java-and-spring-versions.md) | Java 21 and Spring Boot 4.1 on a blocking servlet stack | accepted |
| [0002](0002-monorepo-with-independent-services.md) | Maven monorepo with independently deployable services and owned databases | accepted |
| [0003](0003-money-as-integer-minor-units.md) | Money as integer minor units with an explicit currency | accepted |
| [0004](0004-stock-locking-strategy.md) | Stock reservations with row locks in a global order, decided under lock | accepted |
| [0005](0005-order-idempotency-contract.md) | Idempotent order creation with a client key and a canonical request hash | accepted |
| [0006](0006-kafka-at-least-once-with-idempotent-effects.md) | Kafka with at-least-once delivery and idempotent business effects | accepted |
| [0007](0007-shared-messaging-mechanism-library.md) | A small shared library for the reliable-messaging mechanism | accepted |
| [0008](0008-orchestrated-checkout-saga.md) | Orchestrated checkout saga, order of effects, and no distributed transaction | accepted |
| [0009](0009-oidc-resource-servers-and-keycloak-realm.md) | Every service is an OIDC resource server; one versioned Keycloak realm | accepted |
| [0010](0010-bounded-resources-and-local-profiles.md) | Explicitly bounded resources and opt-in local profiles | accepted |
| [0011](0011-redis-as-optional-cache-and-rate-limit-store.md) | Redis only for the read cache and rate limits, with declared failure modes | accepted |
| [0012](0012-trace-context-through-the-outbox.md) | W3C trace context carried through the outbox | accepted |
| [0013](0013-jenkins-only-ci-with-local-equivalents.md) | Jenkins-only CI, with a script that runs the same gates locally | accepted |

Why not distributed two-phase commit, separate database ownership and the order of effects are part of ADRs [0002](0002-monorepo-with-independent-services.md) and [0008](0008-orchestrated-checkout-saga.md).

New ADRs copy the structure of the existing ones: context, decision, consequences.
