# Notification worker

**Local fake sink only.** Nothing is ever emailed, texted or sent to a third party. Recipients
are synthetic `example.invalid` addresses (the `.invalid` TLD cannot be delivered), and a
database CHECK constraint rejects any other recipient.

## What it does

The worker consumes `order.events` and records one notification per terminal order outcome.

| Fact | Notification | Recipient |
|---|---|---|
| `OrderConfirmed` | `ORDER_CONFIRMED` | `customer-<first 12 hex of SHA-256(customerRef)>@example.invalid` |
| `OrderFailed` | `ORDER_FAILED` | `operations@example.invalid` (the fact carries no customer reference by design) |
| `OrderNeedsReview` | `ORDER_NEEDS_REVIEW` | `operations@example.invalid` |
| any other order fact | ignored: acknowledged, recorded in the inbox, counted (`notifications.ignored`) | n/a |

The customer reference is the token subject, an opaque identifier. The worker stores no name,
email address or phone number.

## Two steps, each idempotent

```mermaid
sequenceDiagram
  participant K as order.events
  participant W as NotificationService
  participant DB as notifications DB
  participant S as Fake sink (log)
  K->>W: OrderConfirmed(orderId, customerRef, total)
  W->>DB: tx: inbox (consumer, event_id); INSERT notification ON CONFLICT (notification_key) DO NOTHING
  W-->>K: ack after commit
  loop delivery worker (every 1 s)
    W->>DB: claim due PENDING rows (FOR UPDATE SKIP LOCKED, lease, attempts+1)
    W->>S: send(notificationId, recipient, body)
    W->>DB: mark SENT, or record failure with backoff, FAILED after max attempts
  end
```

- **Recording is exactly-once per order and kind.** The inbox drops a redelivered event, and the
  unique `notification_key` (`<orderId>:<KIND>`) also drops a re-published fact that carries a
  new event id.
- **Delivery is at-least-once.** If the worker crashes after the sink call but before marking
  the row SENT, the lease expires and the notification is sent again. The stable notification id
  passed to the sink lets a real provider deduplicate. This is a deliberate choice: losing a
  confirmation is worse than sending it twice.
- **Failures.** A failing sink is retried with exponential backoff (1 s base, 60 s cap). After
  `max-attempts` (5) the row becomes FAILED and `notifications.failures{final="true"}` is
  incremented. Order processing is never affected.
- **Poison messages** (undecodable, unknown type, invalid payload) go straight to
  `order.events.dlq` through the shared error handler ([messaging](messaging.md)).

## Isolation from orders

The worker has its own database (`notifications`, role `notifications_app`) and publishes
nothing. Its outbox table exists only because the shared messaging configuration expects one;
the relay is disabled. If the worker is down, orders still confirm. Notifications are delivered
when it comes back, because its consumer group resumes from its committed offsets.

## Operator API

`GET /api/v1/admin/notifications?orderId=<uuid>` lists an order's notifications with status,
attempts and last error. It is read-only, loopback-bound and returns no message bodies. OIDC
(`operations-admin`) is added in the security step of milestone 9.

## Configuration

| Property | Default | Meaning |
|---|---|---|
| `commerceflow.notifications.consumer-enabled` | `true` | Kafka consumer on `order.events` |
| `commerceflow.notifications.delivery-enabled` | `true` | Scheduled delivery worker |
| `commerceflow.notifications.delivery-interval` | `PT1S` | Delay between delivery runs |
| `commerceflow.notifications.max-attempts` | `5` | Attempts before FAILED |
| `commerceflow.notifications.backoff-base` / `backoff-max` | `PT1S` / `PT60S` | Retry backoff |
| `commerceflow.notifications.lease` | `PT30S` | Claim lease; an expired lease is reclaimed after a crash |
| `NOTIFICATIONS_DB_PASSWORD` | none | Required; startup fails fast without it |

Port 8085, bound to 127.0.0.1.

## Tests

| Test | What it proves |
|---|---|
| `NotificationServiceIT` (7) | Redelivered event and re-published fact each give one notification; synthetic recipient; failure and review go to operations; other facts ignored but acknowledged; wrong-topic type is poison; sink outage retried with backoff until SENT; persistent failure ends FAILED; expired lease reclaimed after a crash |
| `NotificationMessagingIT` (1) | Real broker: a duplicated fact is delivered once; a poison message lands in `order.events.dlq` |
| `RecipientsTest` (3), `ArchitectureTest` (4), `RequiredSettingsCheckTest` (3) | Address derivation, layering, fail-fast configuration |
| `CheckoutEndToEndIT` | Confirmed, failed and manual-review orders each produce exactly one SENT notification of the right kind |
