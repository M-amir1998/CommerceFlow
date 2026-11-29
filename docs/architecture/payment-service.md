# Payment service (simulated)

**Everything here is simulated.** There is no real money, no card number, no CVV, no bank
connection and no payment credential anywhere in the system. No PCI or other compliance is
claimed. The point is to exercise the failure modes of a real payment integration: lost
responses, crashes after the money moved, duplicates and outages.

## Components

| Part | Role |
|---|---|
| `PaymentProcessor` | Executes commands in three phases (intent, provider call, record) and runs reconciliation |
| `SimulatedPaymentProvider` | Stands in for the external provider. It keeps its **own** ledger (`sim_provider_operation`) and commits independently of the service. It is idempotent by operation id and supports lookup by operation id |
| `payment_operation` | Service-side state per operation: PENDING, UNKNOWN, SUCCEEDED, DECLINED or FAILED, plus lease, attempts and escalation |
| `payment_ledger_entry` | Append-only money movements (AUTHORIZED, CAPTURED, VOIDED, REFUNDED). A database trigger rejects UPDATE and DELETE. One entry per operation (unique) |
| Kafka consumer | `payment.commands`, with inbox deduplication; replies go out on `payment.events` through the outbox |

## Three phases, and why the provider call has no transaction

```mermaid
sequenceDiagram
  participant K as payment.commands
  participant P as PaymentProcessor
  participant DB as payments DB
  participant S as Simulated provider
  K->>P: CapturePayment(operationId, authorizationId, amount)
  P->>DB: tx1: inbox insert; guards (lock auth row); INSERT operation PENDING + lease
  P->>S: execute(operationId) (no transaction, no lock held)
  S-->>P: approved / declined / timeout / unavailable
  P->>DB: tx2: settle if still unsettled; ledger entry; outbox reply
```

A database transaction is never held open across the provider call. That would hold row locks
and a connection for the provider's latency, and it would still not make the provider's effect
atomic with our commit.

## Failure handling

| Situation | What happens | Never |
|---|---|---|
| Duplicate delivery (same event id) | inbox no-op | second call |
| Re-sent command (new event id, same operation id) | stored answer replayed from `payment_operation` | second charge |
| Provider charged, service crashed before recording | operation stays PENDING; after the lease expires the reconciler **looks up the operation id** at the provider, finds the charge, books it once and replies | blind retry |
| Provider timeout (response lost; maybe charged) | UNKNOWN; reconciler looks it up; found means settle, absent means send now with the same id | treating it as failed, compensating, charging again |
| Provider unavailable (definitely not applied) | stays PENDING; retried with backoff, same operation id | |
| Provider unreachable for `escalate-after-attempts` rounds | **one** `PaymentOutcomeUnknown` (order goes to manual review); reconciliation continues and later settles the real outcome | `PaymentOperationFailed` without proof |
| Capture > authorization, capture without authorization, second capture, void after capture, refunds > captured | definite `PaymentOperationFailed` with a reason code; provider not called | money movement |
| Concurrent captures of one authorization | serialized on the authorization row lock; unique index "one live capture per authorization" as a safety net | double capture |

## Simulator scenarios (by `amountMinor % 1000`)

| Value | Behaviour |
|---|---|
| 401 | AUTHORIZE declined (`INSUFFICIENT_FUNDS`) |
| 402 | CAPTURE rejected (`CAPTURE_REJECTED`); authorize succeeds (drives the reverse+void compensation) |
| 503 | unavailable for the first two attempts per operation, then normal |
| 504 | effect applied, then timeout: the "money moved but we don't know" case |
| 505 | AUTHORIZE times out with no effect, and lookups for it keep failing: the outcome can never be confirmed (drives manual review) |
| other | approved |

`SimulatedPaymentProvider.simulateOutage(true)` makes every call fail as unavailable (tests,
demos). `commerceflow.payments.simulator.latency` adds a fixed delay.

## Tests (`PaymentProcessorIT`, real PostgreSQL)

| Scenario | Test |
|---|---|
| Authorize and capture book the ledger and reply | `authorizeAndCaptureBookTheLedgerAndReplyWithFacts` |
| Decline is a business outcome, no ledger entry | `declinedAuthorizationIsADefiniteBusinessOutcome` |
| Duplicate and re-sent commands: one provider effect | `duplicateAndResentCommandsNeverChargeTwice` |
| Second capture rejected without a provider call | `aSecondCaptureOfTheSameAuthorizationIsRejectedWithoutCallingTheProvider` |
| 4 concurrent captures of one authorization: exactly one charge | `concurrentCapturesOfOneAuthorizationChargeExactlyOnce` |
| Unauthorized or over-capture, over-refund, void after capture | `moneyGuardsRejectUnauthorizedOverCaptureOverRefundAndVoidAfterCapture` |
| Crash after the provider charged: reconciled to exactly one capture | `crashAfterTheProviderChargedIsReconciledToExactlyOneCapture` |
| Ambiguous timeout: UNKNOWN, no reply, reconciled without a second charge | `ambiguousTimeoutBecomesUnknownAndIsReconciledWithoutASecondCharge` |
| Transient failures retried with the same operation id | `transientProviderFailuresAreRetriedWithTheSameOperationId` |
| Prolonged outage: escalates once, settles after recovery | `prolongedProviderOutageEscalatesOnceAndSettlesAfterRecovery` |
| Settled operations are never settled or booked again | `settledOperationsAreNeverSettledOrBookedAgain` |
| Ledger is append-only in the database | `theLedgerIsAppendOnlyInTheDatabase` |
| Every ledger entry has an approved provider record | checked after every test |

`PaymentMessagingIT` runs the same loop through a real broker. A command delivered twice is
charged and answered once.

## Configuration

| Property | Default | |
|---|---|---|
| `commerceflow.payments.lease` | `PT30S` | how long the processing instance owns an in-flight operation |
| `reconcile-interval` / `reconcile-batch` | `PT2S` / 50 | |
| `backoff-base` / `backoff-max` | `PT1S` / `PT60S` | per-operation retry delay |
| `escalate-after-attempts` | 5 | then `PaymentOutcomeUnknown` (once) |
| `PAYMENTS_DB_*`, `SERVER_PORT` | `payments` DB, 8084 | loopback bind |

The read-only operator view `GET /api/v1/admin/payments/{orderId}` lists an order's operations
and ledger. There is deliberately no endpoint that edits payment state. Authentication arrives
in milestone 9.
