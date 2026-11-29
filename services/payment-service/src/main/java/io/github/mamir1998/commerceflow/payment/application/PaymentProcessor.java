package io.github.mamir1998.commerceflow.payment.application;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.MessageType;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.AuthorizePayment;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.CapturePayment;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.RefundPayment;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.VoidPayment;
import io.github.mamir1998.commerceflow.contracts.events.PoisonMessageException;
import io.github.mamir1998.commerceflow.contracts.events.Topics;
import io.github.mamir1998.commerceflow.messaging.InboxStore;
import io.github.mamir1998.commerceflow.messaging.OutboxMessage;
import io.github.mamir1998.commerceflow.messaging.OutboxWriter;
import io.github.mamir1998.commerceflow.payment.application.PaymentProvider.ProviderRequest;
import io.github.mamir1998.commerceflow.payment.application.PaymentProvider.ProviderResult;
import io.github.mamir1998.commerceflow.payment.application.PaymentProvider.ProviderTimeoutException;
import io.github.mamir1998.commerceflow.payment.application.PaymentProvider.ProviderUnavailableException;
import io.github.mamir1998.commerceflow.payment.application.PaymentRepository.StoredOperation;
import io.github.mamir1998.commerceflow.payment.domain.OperationKind;
import io.github.mamir1998.commerceflow.payment.domain.OperationStatus;
import io.github.mamir1998.commerceflow.payment.domain.PaymentOperation;
import io.github.mamir1998.commerceflow.payment.domain.PaymentRules;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Executes payment commands against the simulated provider without ever charging twice.
 *
 * <h2>Three phases per command</h2>
 *
 * <ol>
 *   <li><b>Intent</b> (one transaction): inbox insert, guard checks, and the operation stored as
 *       PENDING with a lease <em>before</em> the provider is called. A replayed command whose
 *       operation is already settled gets its stored answer here.
 *   <li><b>Provider call</b> (no transaction, no lock): {@code execute} with the operation id,
 *       which the provider deduplicates.
 *   <li><b>Record</b> (one transaction): settle the operation (guarded: only if still unsettled),
 *       append the ledger entry, write the reply fact to the outbox.
 * </ol>
 *
 * <h2>Crash and ambiguity</h2>
 *
 * <ul>
 *   <li>Crash between 1 and 3: the operation stays PENDING; when its lease expires the reconciler
 *       asks the provider by operation id: found means record it, absent means send it now (the
 *       provider never saw it, so this cannot be a second charge).
 *   <li>Provider timeout: the operation becomes UNKNOWN. It is never treated as failed, never
 *       compensated, never retried blindly. The reconciler resolves it by lookup.
 *   <li>Provider unreachable for {@code escalateAfterAttempts} rounds: {@code
 *       PaymentOutcomeUnknown} is published once (the order goes to manual review) and
 *       reconciliation continues.
 * </ul>
 */
@Service
public class PaymentProcessor {

  public static final String CONSUMER = "payment-service";
  private static final Logger log = LoggerFactory.getLogger(PaymentProcessor.class);

  private final PaymentRepository repository;
  private final PaymentProvider provider;
  private final InboxStore inbox;
  private final OutboxWriter outbox;
  private final EnvelopeCodec codec;
  private final TransactionTemplate tx;
  private final PaymentProperties properties;
  private final Clock clock;
  private final PaymentFaultHook faultHook;
  private final MeterRegistry meters;

  public PaymentProcessor(
      PaymentRepository repository,
      PaymentProvider provider,
      InboxStore inbox,
      OutboxWriter outbox,
      EnvelopeCodec codec,
      TransactionTemplate tx,
      PaymentProperties properties,
      Clock clock,
      ObjectProvider<PaymentFaultHook> faultHook,
      MeterRegistry meters) {
    this.repository = repository;
    this.provider = provider;
    this.inbox = inbox;
    this.outbox = outbox;
    this.codec = codec;
    this.tx = tx;
    this.properties = properties;
    this.clock = clock;
    this.faultHook = faultHook.getIfAvailable(() -> PaymentFaultHook.NONE);
    this.meters = meters;
  }

  /** What phase 1 decided. */
  private sealed interface Start {}

  private record Duplicate() implements Start {}

  private record Answered() implements Start {}

  private record CallProvider(StoredOperation operation) implements Start {}

  /**
   * Handles one payment command envelope.
   *
   * @return false if it was a duplicate delivery
   * @throws PoisonMessageException if it is not a valid payment command
   */
  public boolean handle(EventEnvelope envelope) {
    MessageType type =
        MessageType.byName(envelope.eventType())
            .filter(t -> t.topic().equals(Topics.PAYMENT_COMMANDS))
            .orElseThrow(
                () ->
                    new PoisonMessageException(
                        PoisonMessageException.Reason.UNKNOWN_TYPE,
                        "not a payment command: " + envelope.eventType()));
    Record command = codec.payload(envelope, type.payloadClass());

    Start start = tx.execute(status -> begin(envelope, command, now()));
    return switch (start) {
      case Duplicate d -> {
        meters.counter("inbox.duplicates", "consumer", CONSUMER).increment();
        yield false;
      }
      case Answered a -> true;
      case CallProvider c -> {
        callAndRecord(c.operation());
        yield true;
      }
    };
  }

  private Start begin(EventEnvelope envelope, Record command, Instant now) {
    if (!inbox.firstDelivery(CONSUMER, envelope.eventId(), now)) {
      return new Duplicate();
    }
    PaymentOperation requested = toOperation(command, now);
    Optional<StoredOperation> existing = repository.lockOperation(requested.operationId());
    if (existing.isPresent()) {
      PaymentOperation stored = existing.get().operation();
      if (stored.kind() != requested.kind() || !stored.orderId().equals(requested.orderId())) {
        // The same operation id was reused for a different operation: a saga bug. Answer without
        // touching the stored operation.
        writeReply(
            failedFact(requested, "OPERATION_ID_CONFLICT"),
            requested,
            envelope.correlationId(),
            envelope.eventId(),
            now);
        return new Answered();
      }
      if (stored.status().isSettled()) {
        writeReply(
            factFor(stored), stored, existing.get().correlationId(), envelope.eventId(), now);
      }
      // Unsettled: the lease owner or the reconciler will answer when it is known.
      return new Answered();
    }

    Optional<String> problem = guard(requested);
    if (problem.isPresent()) {
      PaymentOperation failed =
          withStatus(requested, OperationStatus.FAILED, Optional.empty(), problem);
      repository.insert(
          failed, envelope.correlationId(), envelope.eventId(), Optional.empty(), now, now);
      writeReply(
          failedFact(failed, problem.get()),
          failed,
          envelope.correlationId(),
          envelope.eventId(),
          now);
      meters
          .counter("payments.rejected", "kind", failed.kind().name(), "reason", problem.get())
          .increment();
      return new Answered();
    }

    PaymentOperation amountResolved = resolveVoidAmount(requested);
    repository.insert(
        amountResolved,
        envelope.correlationId(),
        envelope.eventId(),
        Optional.of(now.plus(properties.lease())),
        now.plus(properties.lease()),
        now);
    return new CallProvider(
        new StoredOperation(amountResolved, envelope.correlationId(), envelope.eventId()));
  }

  /** Phases 2 and 3. Also used by the reconciler when the provider never received an operation. */
  private void callAndRecord(StoredOperation stored) {
    PaymentOperation op = stored.operation();
    ProviderResult result;
    try {
      result = provider.execute(requestOf(op));
    } catch (ProviderTimeoutException ambiguous) {
      meters.counter("payments.unknown", "kind", op.kind().name()).increment();
      log.warn("Provider outcome unknown for {} {}; will reconcile", op.kind(), op.operationId());
      tx.executeWithoutResult(
          s -> repository.markUnknown(op.operationId(), now().plus(backoff(1)), now()));
      return;
    } catch (ProviderUnavailableException unavailable) {
      log.warn("Provider unavailable for {} {}; will retry", op.kind(), op.operationId());
      tx.executeWithoutResult(
          s -> repository.reschedule(op.operationId(), now().plus(backoff(1)), now()));
      return;
    }
    faultHook.afterProviderCallBeforeRecord(op.operationId());
    tx.executeWithoutResult(s -> record(stored, result, now()));
  }

  /** Settles the operation from a provider result: ledger entry and reply, at most once. */
  private void record(StoredOperation stored, ProviderResult result, Instant now) {
    PaymentOperation op = stored.operation();
    OperationStatus status =
        result.approved()
            ? OperationStatus.SUCCEEDED
            : op.kind() == OperationKind.AUTHORIZE
                ? OperationStatus.DECLINED
                : OperationStatus.FAILED;
    Optional<String> reference =
        result.approved() ? Optional.of(result.reference()) : Optional.empty();
    if (!repository.settle(op.operationId(), status, reference, result.declineReason(), now)) {
      return; // already settled by a concurrent path; its reply was written then
    }
    // Business outcome, separate from infrastructure errors: a decline is a legitimate answer.
    meters
        .counter("payments.outcomes", "kind", op.kind().name(), "status", status.name())
        .increment();
    PaymentOperation settled = withStatus(op, status, reference, result.declineReason());
    if (result.approved()) {
      repository.appendLedger(settled, ledgerType(op.kind()), now);
    }
    writeReply(factFor(settled), settled, stored.correlationId(), stored.commandEventId(), now);
    meters
        .counter("payments.settled", "kind", op.kind().name(), "status", status.name())
        .increment();
  }

  // ---- reconciliation -------------------------------------------------------------------------

  /**
   * Resolves unsettled operations whose lease expired: crashed in flight, ambiguous timeouts and
   * provider outages. Bounded per call; safe to run on several instances (SKIP LOCKED claims).
   *
   * @return number of operations examined
   */
  public int reconcileDue() {
    Instant now = now();
    List<StoredOperation> due =
        tx.execute(
            s ->
                repository.claimUnsettled(
                    now, now.plus(properties.lease()), properties.reconcileBatch()));
    for (StoredOperation stored : due) {
      reconcile(stored);
    }
    return due.size();
  }

  private void reconcile(StoredOperation stored) {
    PaymentOperation op = stored.operation();
    Optional<ProviderResult> known;
    try {
      known = provider.lookup(op.operationId());
    } catch (ProviderUnavailableException | ProviderTimeoutException unreachable) {
      providerUnreachable(stored);
      return;
    }
    if (known.isPresent()) {
      log.info("Reconciled {} {} from provider record", op.kind(), op.operationId());
      meters.counter("payments.reconciled", "kind", op.kind().name()).increment();
      tx.executeWithoutResult(s -> record(stored, known.get(), now()));
      return;
    }
    // The provider has no record: it never received the operation, so sending it now (with the
    // same id) cannot be a second effect.
    callAndRecord(stored);
  }

  private void providerUnreachable(StoredOperation stored) {
    PaymentOperation op = stored.operation();
    Instant now = now();
    tx.executeWithoutResult(
        s -> {
          if (op.attempts() >= properties.escalateAfterAttempts()
              && repository.markEscalated(op.operationId(), now)) {
            log.error(
                "Payment {} {} unresolved after {} attempts; order needs manual review",
                op.kind(),
                op.operationId(),
                op.attempts());
            writeReply(
                new PaymentMessages.PaymentOutcomeUnknown(
                    op.orderId(), op.operationId(), op.kind().name()),
                op,
                stored.correlationId(),
                stored.commandEventId(),
                now);
            meters.counter("payments.escalated", "kind", op.kind().name()).increment();
          }
          repository.reschedule(op.operationId(), now.plus(backoff(op.attempts())), now);
        });
  }

  // ---- helpers --------------------------------------------------------------------------------

  private Optional<String> guard(PaymentOperation op) {
    return switch (op.kind()) {
      case AUTHORIZE -> op.amountMinor() > 0 ? Optional.empty() : Optional.of("INVALID_AMOUNT");
      case CAPTURE -> {
        UUID authId = op.parentOperationId().orElseThrow();
        Optional<PaymentOperation> auth =
            repository.lockOperation(authId).map(StoredOperation::operation);
        yield PaymentRules.captureProblem(
            auth,
            op.amountMinor(),
            op.currency(),
            repository.hasLiveChild(authId, OperationKind.CAPTURE),
            repository.hasLiveChild(authId, OperationKind.VOID));
      }
      case VOID -> {
        UUID authId = op.parentOperationId().orElseThrow();
        Optional<PaymentOperation> auth =
            repository.lockOperation(authId).map(StoredOperation::operation);
        yield PaymentRules.voidProblem(
            auth,
            repository.hasLiveChild(authId, OperationKind.CAPTURE),
            repository.hasLiveChild(authId, OperationKind.VOID));
      }
      case REFUND -> {
        UUID captureId = op.parentOperationId().orElseThrow();
        Optional<PaymentOperation> capture =
            repository.lockOperation(captureId).map(StoredOperation::operation);
        yield PaymentRules.refundProblem(
            capture, op.amountMinor(), op.currency(), repository.liveRefundTotal(captureId));
      }
    };
  }

  /** A void releases the whole authorization; its ledger amount is the authorized amount. */
  private PaymentOperation resolveVoidAmount(PaymentOperation op) {
    if (op.kind() != OperationKind.VOID) {
      return op;
    }
    PaymentOperation auth =
        repository.lockOperation(op.parentOperationId().orElseThrow()).orElseThrow().operation();
    return new PaymentOperation(
        op.operationId(),
        op.orderId(),
        op.kind(),
        op.parentOperationId(),
        auth.amountMinor(),
        auth.currency(),
        op.status(),
        op.providerReference(),
        op.failureReason(),
        op.attempts(),
        op.escalatedAt(),
        op.createdAt());
  }

  private static PaymentOperation toOperation(Record command, Instant now) {
    return switch (command) {
      case AuthorizePayment c ->
          pending(
              c.operationId(),
              c.orderId(),
              OperationKind.AUTHORIZE,
              Optional.empty(),
              c.amountMinor(),
              c.currency(),
              now);
      case CapturePayment c ->
          pending(
              c.operationId(),
              c.orderId(),
              OperationKind.CAPTURE,
              Optional.of(c.authorizationId()),
              c.amountMinor(),
              c.currency(),
              now);
      case VoidPayment c ->
          // Amount and currency come from the authorization (resolveVoidAmount); "XXX" is the
          // ISO 4217 code for "no currency" until then.
          pending(
              c.operationId(),
              c.orderId(),
              OperationKind.VOID,
              Optional.of(c.authorizationId()),
              0,
              "XXX",
              now);
      case RefundPayment c ->
          pending(
              c.operationId(),
              c.orderId(),
              OperationKind.REFUND,
              Optional.of(c.captureId()),
              c.amountMinor(),
              c.currency(),
              now);
      default -> throw new IllegalStateException("Unhandled command " + command.getClass());
    };
  }

  private static PaymentOperation pending(
      UUID opId,
      UUID orderId,
      OperationKind kind,
      Optional<UUID> parent,
      long amount,
      String currency,
      Instant now) {
    return new PaymentOperation(
        opId,
        orderId,
        kind,
        parent,
        amount,
        currency,
        OperationStatus.PENDING,
        Optional.empty(),
        Optional.empty(),
        0,
        Optional.empty(),
        now);
  }

  private static PaymentOperation withStatus(
      PaymentOperation op,
      OperationStatus status,
      Optional<String> reference,
      Optional<String> reason) {
    return new PaymentOperation(
        op.operationId(),
        op.orderId(),
        op.kind(),
        op.parentOperationId(),
        op.amountMinor(),
        op.currency(),
        status,
        reference,
        reason,
        op.attempts(),
        op.escalatedAt(),
        op.createdAt());
  }

  private static ProviderRequest requestOf(PaymentOperation op) {
    return new ProviderRequest(
        op.operationId(),
        op.kind(),
        op.orderId(),
        op.parentOperationId(),
        op.amountMinor(),
        op.currency());
  }

  private static String ledgerType(OperationKind kind) {
    return switch (kind) {
      case AUTHORIZE -> "AUTHORIZED";
      case CAPTURE -> "CAPTURED";
      case VOID -> "VOIDED";
      case REFUND -> "REFUNDED";
    };
  }

  /** The reply fact for a settled operation. */
  static Record factFor(PaymentOperation op) {
    String reference = op.providerReference().orElse("none");
    return switch (op.status()) {
      case SUCCEEDED ->
          switch (op.kind()) {
            case AUTHORIZE ->
                new PaymentMessages.PaymentAuthorized(op.orderId(), op.operationId(), reference);
            case CAPTURE ->
                new PaymentMessages.PaymentCaptured(op.orderId(), op.operationId(), reference);
            case VOID -> new PaymentMessages.PaymentVoided(op.orderId(), op.operationId());
            case REFUND -> new PaymentMessages.PaymentRefunded(op.orderId(), op.operationId());
          };
      case DECLINED ->
          new PaymentMessages.PaymentDeclined(
              op.orderId(), op.operationId(), op.failureReason().orElse("DECLINED"));
      default -> failedFact(op, op.failureReason().orElse("FAILED"));
    };
  }

  private static Record failedFact(PaymentOperation op, String reason) {
    return new PaymentMessages.PaymentOperationFailed(
        op.orderId(), op.operationId(), op.kind().name(), reason);
  }

  private void writeReply(
      Record fact, PaymentOperation op, UUID correlationId, UUID causationId, Instant now) {
    MessageType type = MessageType.of(fact);
    outbox.write(
        new OutboxMessage(
            UUID.randomUUID(),
            "Order",
            op.orderId(),
            0,
            type.typeName(),
            MessageType.CURRENT_SCHEMA_VERSION,
            type.topic(),
            op.orderId().toString(),
            fact,
            correlationId,
            Optional.of(causationId),
            now));
  }

  Duration backoff(int attempts) {
    long base = properties.backoffBase().toMillis();
    long cap = properties.backoffMax().toMillis();
    long exp = base << Math.min(Math.max(attempts - 1, 0), 20);
    long capped = Math.min(Math.max(exp, base), cap);
    return Duration.ofMillis(
        (long) (capped * (0.5 + ThreadLocalRandom.current().nextDouble() * 0.5)));
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
