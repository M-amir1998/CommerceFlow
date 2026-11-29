package io.github.mamir1998.commerceflow.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.AuthorizePayment;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.CapturePayment;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.RefundPayment;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.VoidPayment;
import io.github.mamir1998.commerceflow.contracts.events.PoisonMessageException;
import io.github.mamir1998.commerceflow.payment.adapter.out.provider.SimulatedPaymentProvider;
import io.github.mamir1998.commerceflow.payment.support.PostgresIntegrationTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;

/**
 * Payment correctness against real PostgreSQL with the simulated provider: one charge per operation
 * under duplicates, crashes, timeouts, outages and races; money guards; reconciliation.
 */
@Import(PaymentProcessorIT.Faults.class)
class PaymentProcessorIT extends PostgresIntegrationTest {

  @TestConfiguration(proxyBeanMethods = false)
  static class Faults {
    static final Set<UUID> CRASH_AFTER_PROVIDER = ConcurrentHashMap.newKeySet();

    @Bean
    PaymentFaultHook crashAfterProviderCall() {
      return opId -> {
        if (CRASH_AFTER_PROVIDER.remove(opId)) {
          throw new IllegalStateException("simulated crash: provider charged, nothing recorded");
        }
      };
    }
  }

  @Autowired private PaymentProcessor processor;
  @Autowired private SimulatedPaymentProvider provider;
  private final EnvelopeCodec codec = new EnvelopeCodec();
  private UUID orderId;

  @BeforeEach
  void setUp() {
    resetDatabase();
    provider.simulateOutage(false);
    Faults.CRASH_AFTER_PROVIDER.clear();
    orderId = UUID.randomUUID();
  }

  @AfterEach
  void noLedgerEntryWithoutAProviderRecord() {
    // Every booked movement corresponds to an effect the provider actually applied.
    Long orphans =
        jdbc.sql(
                """
                SELECT count(*) FROM payment_ledger_entry l
                WHERE NOT EXISTS (SELECT 1 FROM sim_provider_operation p
                                  WHERE p.operation_id = l.operation_id AND p.outcome = 'APPROVED')
                """)
            .query(Long.class)
            .single();
    assertThat(orphans).isZero();
  }

  private EventEnvelope command(Record payload) {
    return codec.wrap(
        payload,
        "order-service",
        "Order",
        orderId,
        1,
        orderId,
        null,
        UUID.randomUUID(),
        clock.instant());
  }

  private UUID authorize(long amount) {
    UUID op = UUID.randomUUID();
    processor.handle(command(new AuthorizePayment(orderId, op, amount, "EUR")));
    return op;
  }

  private String status(UUID op) {
    return jdbc.sql("SELECT status FROM payment_operation WHERE operation_id = :id")
        .param("id", op)
        .query(String.class)
        .single();
  }

  private long providerEffects(UUID op) {
    return jdbc.sql("SELECT count(*) FROM sim_provider_operation WHERE operation_id = :id")
        .param("id", op)
        .query(Long.class)
        .single();
  }

  private List<String> replies() {
    return jdbc.sql("SELECT message_type FROM outbox_message WHERE aggregate_id = :id ORDER BY seq")
        .param("id", orderId)
        .query(String.class)
        .list();
  }

  private List<String> ledger() {
    return jdbc.sql(
            "SELECT entry_type || ':' || amount_minor FROM payment_ledger_entry WHERE order_id = :id ORDER BY id")
        .param("id", orderId)
        .query(String.class)
        .list();
  }

  private String lastReason() {
    return jdbc.sql(
            "SELECT payload->>'reason' FROM outbox_message WHERE aggregate_id = :id ORDER BY seq DESC LIMIT 1")
        .param("id", orderId)
        .query(String.class)
        .single();
  }

  @Test
  void authorizeAndCaptureBookTheLedgerAndReplyWithFacts() {
    UUID auth = authorize(2598);
    UUID capture = UUID.randomUUID();
    processor.handle(command(new CapturePayment(orderId, capture, auth, 2598, "EUR")));

    assertThat(status(auth)).isEqualTo("SUCCEEDED");
    assertThat(status(capture)).isEqualTo("SUCCEEDED");
    assertThat(ledger()).containsExactly("AUTHORIZED:2598", "CAPTURED:2598");
    assertThat(replies()).containsExactly("PaymentAuthorized", "PaymentCaptured");
  }

  @Test
  void declinedAuthorizationIsADefiniteBusinessOutcome() {
    UUID auth = authorize(1401); // % 1000 == 401: simulated decline

    assertThat(status(auth)).isEqualTo("DECLINED");
    assertThat(replies()).containsExactly("PaymentDeclined");
    assertThat(lastReason()).isEqualTo("INSUFFICIENT_FUNDS");
    assertThat(ledger()).isEmpty();
  }

  /** Same message delivered twice, then re-sent with a new event id: one provider effect. */
  @Test
  void duplicateAndResentCommandsNeverChargeTwice() {
    UUID auth = authorize(1000);
    UUID capture = UUID.randomUUID();
    EventEnvelope cmd = command(new CapturePayment(orderId, capture, auth, 1000, "EUR"));

    assertThat(processor.handle(cmd)).isTrue();
    assertThat(processor.handle(cmd)).as("same event id").isFalse();
    processor.handle(command(new CapturePayment(orderId, capture, auth, 1000, "EUR")));

    assertThat(providerEffects(capture)).isEqualTo(1);
    assertThat(ledger()).containsExactly("AUTHORIZED:1000", "CAPTURED:1000");
    assertThat(replies())
        .containsExactly("PaymentAuthorized", "PaymentCaptured", "PaymentCaptured");
  }

  @Test
  void aSecondCaptureOfTheSameAuthorizationIsRejectedWithoutCallingTheProvider() {
    UUID auth = authorize(1000);
    processor.handle(command(new CapturePayment(orderId, UUID.randomUUID(), auth, 1000, "EUR")));
    UUID second = UUID.randomUUID();

    processor.handle(command(new CapturePayment(orderId, second, auth, 1000, "EUR")));

    assertThat(status(second)).isEqualTo("FAILED");
    assertThat(lastReason()).isEqualTo("ALREADY_CAPTURED");
    assertThat(providerEffects(second)).isZero();
  }

  /** Two different capture operations race for one authorization: exactly one charges. */
  @Test
  void concurrentCapturesOfOneAuthorizationChargeExactlyOnce() throws Exception {
    UUID auth = authorize(1000);
    List<UUID> captures =
        List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    ExecutorService pool = Executors.newFixedThreadPool(captures.size());
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (UUID c : captures) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  try {
                    processor.handle(command(new CapturePayment(orderId, c, auth, 1000, "EUR")));
                  } catch (DataAccessException uniqueIndexSafetyNet) {
                    // acceptable: the unique index rejected a racing insert
                  }
                  return null;
                }));
      }
      start.countDown();
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    long charged = captures.stream().filter(c -> providerEffects(c) == 1).count();
    assertThat(charged).isEqualTo(1);
    assertThat(ledger()).filteredOn(l -> l.startsWith("CAPTURED")).hasSize(1);
  }

  @Test
  void moneyGuardsRejectUnauthorizedOverCaptureOverRefundAndVoidAfterCapture() {
    processor.handle(
        command(new CapturePayment(orderId, UUID.randomUUID(), UUID.randomUUID(), 100, "EUR")));
    assertThat(lastReason()).isEqualTo("UNKNOWN_AUTHORIZATION");

    UUID auth = authorize(1000);
    processor.handle(command(new CapturePayment(orderId, UUID.randomUUID(), auth, 1001, "EUR")));
    assertThat(lastReason()).isEqualTo("AMOUNT_EXCEEDS_AUTHORIZATION");

    UUID capture = UUID.randomUUID();
    processor.handle(command(new CapturePayment(orderId, capture, auth, 1000, "EUR")));
    processor.handle(command(new VoidPayment(orderId, UUID.randomUUID(), auth)));
    assertThat(lastReason()).isEqualTo("ALREADY_CAPTURED");

    processor.handle(command(new RefundPayment(orderId, UUID.randomUUID(), capture, 600, "EUR")));
    UUID tooMuch = UUID.randomUUID();
    processor.handle(command(new RefundPayment(orderId, tooMuch, capture, 401, "EUR")));
    assertThat(lastReason()).isEqualTo("REFUND_EXCEEDS_CAPTURE");
    assertThat(providerEffects(tooMuch)).isZero();
    processor.handle(command(new RefundPayment(orderId, UUID.randomUUID(), capture, 400, "EUR")));

    assertThat(ledger())
        .containsExactly("AUTHORIZED:1000", "CAPTURED:1000", "REFUNDED:600", "REFUNDED:400");
  }

  @Test
  void voidBeforeCaptureReleasesTheAuthorization() {
    UUID auth = authorize(1500);
    processor.handle(command(new VoidPayment(orderId, UUID.randomUUID(), auth)));
    processor.handle(command(new CapturePayment(orderId, UUID.randomUUID(), auth, 1500, "EUR")));

    assertThat(ledger()).containsExactly("AUTHORIZED:1500", "VOIDED:1500");
    assertThat(lastReason()).isEqualTo("AUTHORIZATION_VOIDED");
  }

  /**
   * The provider charged, then the service crashed before recording it. After the lease expires the
   * reconciler finds the provider's record by operation id and books it: exactly one charge, one
   * ledger entry, one reply.
   */
  @Test
  void crashAfterTheProviderChargedIsReconciledToExactlyOneCapture() {
    UUID auth = authorize(1000);
    UUID capture = UUID.randomUUID();
    Faults.CRASH_AFTER_PROVIDER.add(capture);

    assertThatThrownBy(
            () ->
                processor.handle(command(new CapturePayment(orderId, capture, auth, 1000, "EUR"))))
        .hasMessageContaining("simulated crash");
    assertThat(status(capture)).isEqualTo("PENDING");
    assertThat(providerEffects(capture)).isEqualTo(1);
    assertThat(processor.reconcileDue()).as("lease still valid").isZero();

    clock.advance(Duration.ofMinutes(1));
    processor.reconcileDue();

    assertThat(status(capture)).isEqualTo("SUCCEEDED");
    assertThat(providerEffects(capture)).isEqualTo(1);
    assertThat(ledger()).containsExactly("AUTHORIZED:1000", "CAPTURED:1000");
    assertThat(replies()).containsExactly("PaymentAuthorized", "PaymentCaptured");
  }

  /** Timeout after the provider applied the effect: UNKNOWN, never failed; reconciled by lookup. */
  @Test
  void ambiguousTimeoutBecomesUnknownAndIsReconciledWithoutASecondCharge() {
    UUID auth = authorize(2504); // % 1000 == 504: effect applied, response lost

    assertThat(status(auth)).isEqualTo("UNKNOWN");
    assertThat(replies()).as("no answer while unknown").isEmpty();

    clock.advance(Duration.ofSeconds(30));
    processor.reconcileDue();

    assertThat(status(auth)).isEqualTo("SUCCEEDED");
    assertThat(providerEffects(auth)).isEqualTo(1);
    assertThat(replies()).containsExactly("PaymentAuthorized");
  }

  @Test
  void transientProviderFailuresAreRetriedWithTheSameOperationId() {
    UUID auth = authorize(3503); // % 1000 == 503: unavailable twice, then fine
    assertThat(status(auth)).isEqualTo("PENDING");

    for (int i = 0; i < 3 && status(auth).equals("PENDING"); i++) {
      clock.advance(Duration.ofMinutes(1));
      processor.reconcileDue();
    }

    assertThat(status(auth)).isEqualTo("SUCCEEDED");
    assertThat(providerEffects(auth)).isEqualTo(1);
  }

  /**
   * The provider is unreachable for longer than the escalation budget: exactly one
   * PaymentOutcomeUnknown (manual review), nothing failed or compensated; once the provider is
   * back, reconciliation settles the real outcome.
   */
  @Test
  void prolongedProviderOutageEscalatesOnceAndSettlesAfterRecovery() {
    UUID auth = authorize(2504);
    provider.simulateOutage(true);
    for (int i = 0; i < 6; i++) {
      clock.advance(Duration.ofMinutes(1));
      processor.reconcileDue();
    }
    assertThat(status(auth)).isEqualTo("UNKNOWN");
    assertThat(replies()).containsExactly("PaymentOutcomeUnknown");

    provider.simulateOutage(false);
    clock.advance(Duration.ofMinutes(1));
    processor.reconcileDue();

    assertThat(status(auth)).isEqualTo("SUCCEEDED");
    assertThat(replies()).containsExactly("PaymentOutcomeUnknown", "PaymentAuthorized");
    String json =
        jdbc.sql(
                "SELECT payload::text FROM outbox_message WHERE aggregate_id = :id AND message_type = 'PaymentAuthorized'")
            .param("id", orderId)
            .query(String.class)
            .single();
    assertThat(codec.payloadTree(json).get("operationId").asString()).isEqualTo(auth.toString());
  }

  /**
   * A settled operation is never settled again: neither by the reconciler nor by a re-sent command.
   */
  @Test
  void settledOperationsAreNeverSettledOrBookedAgain() {
    UUID auth = authorize(1000);
    clock.advance(Duration.ofMinutes(1));

    assertThat(processor.reconcileDue()).as("nothing unsettled to reconcile").isZero();
    processor.handle(command(new AuthorizePayment(orderId, auth, 1000, "EUR")));

    assertThat(providerEffects(auth)).isEqualTo(1);
    assertThat(ledger()).containsExactly("AUTHORIZED:1000");
    // The re-sent command is answered again with the stored result (same reference).
    List<String> references =
        jdbc.sql(
                "SELECT payload->>'providerReference' FROM outbox_message WHERE aggregate_id = :id ORDER BY seq")
            .param("id", orderId)
            .query(String.class)
            .list();
    assertThat(references).hasSize(2).containsOnly(references.get(0));
  }

  @Test
  void theLedgerIsAppendOnlyInTheDatabase() {
    authorize(1000);
    assertThatThrownBy(() -> jdbc.sql("UPDATE payment_ledger_entry SET amount_minor = 1").update())
        .hasMessageContaining("append-only");
    assertThatThrownBy(() -> jdbc.sql("DELETE FROM payment_ledger_entry").update())
        .hasMessageContaining("append-only");
  }

  @Test
  void nonPaymentMessagesArePoison() {
    EventEnvelope wrong =
        codec.wrap(
            new io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.CommitInventory(
                orderId),
            "order-service",
            "Order",
            orderId,
            1,
            orderId,
            null,
            UUID.randomUUID(),
            clock.instant());
    assertThatThrownBy(() -> processor.handle(wrong)).isInstanceOf(PoisonMessageException.class);
  }

  /** Simulator marker 402: the capture is rejected by the provider after a good authorization. */
  @Test
  void captureRejectionIsADefiniteFailureWithNoMoneyTaken() {
    UUID auth = authorize(1402);
    UUID capture = UUID.randomUUID();
    processor.handle(command(new CapturePayment(orderId, capture, auth, 1402, "EUR")));

    assertThat(status(capture)).isEqualTo("FAILED");
    assertThat(lastReason()).isEqualTo("CAPTURE_REJECTED");
    assertThat(ledger()).containsExactly("AUTHORIZED:1402");
    // The authorization can still be voided (the saga's compensation).
    processor.handle(command(new VoidPayment(orderId, UUID.randomUUID(), auth)));
    assertThat(ledger()).containsExactly("AUTHORIZED:1402", "VOIDED:1402");
  }

  /** Simulator marker 505: the outcome can never be confirmed; escalated once, never failed. */
  @Test
  void anUnconfirmableAuthorizationIsEscalatedExactlyOnce() {
    UUID auth = authorize(2505);
    assertThat(status(auth)).isEqualTo("UNKNOWN");

    for (int i = 0; i < 6; i++) {
      clock.advance(Duration.ofMinutes(1));
      processor.reconcileDue();
    }

    assertThat(status(auth)).isEqualTo("UNKNOWN");
    assertThat(replies()).containsExactly("PaymentOutcomeUnknown");
    assertThat(providerEffects(auth)).isZero();
  }
}
