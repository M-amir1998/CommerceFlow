package io.github.mamir1998.commerceflow.payment.adapter.out.provider;

import io.github.mamir1998.commerceflow.payment.application.PaymentProvider;
import io.github.mamir1998.commerceflow.payment.domain.OperationKind;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * SIMULATED payment provider: no real money, no card data, no network. It behaves like the external
 * system the service would talk to, including the failure modes that matter. It keeps its own
 * ledger ({@code sim_provider_operation}) and commits its own transactions, independently of the
 * service's.
 *
 * <p>Deterministic scenarios, chosen by the amount in minor units (the order total), as payment
 * sandboxes commonly do:
 *
 * <table>
 *   <caption>Scenarios</caption>
 *   <tr><th>{@code amountMinor % 1000}</th><th>Behaviour</th></tr>
 *   <tr><td>401</td><td>AUTHORIZE is declined ({@code INSUFFICIENT_FUNDS})</td></tr>
 *   <tr><td>503</td><td>unavailable for the first two attempts per operation, then normal</td></tr>
 *   <tr><td>402</td><td>CAPTURE is rejected ({@code CAPTURE_REJECTED}); authorize succeeds</td></tr>
 *   <tr><td>504</td><td>the effect <em>is applied</em>, then the call times out (response lost)</td></tr>
 *   <tr><td>505</td><td>AUTHORIZE times out with no effect and the operation stays unreachable for
 *       lookups: the outcome can never be confirmed (drives manual review)</td></tr>
 *   <tr><td>anything else</td><td>approved</td></tr>
 * </table>
 *
 * Every operation id is processed at most once: a repeated {@code execute} returns the stored
 * result. {@link #simulateOutage} makes every call fail as unavailable (for outage tests and
 * demos).
 */
@Component
public class SimulatedPaymentProvider implements PaymentProvider {

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final Duration latency;
  private final AtomicBoolean outage = new AtomicBoolean(false);

  SimulatedPaymentProvider(
      JdbcClient jdbc,
      TransactionTemplate tx,
      Clock clock,
      @Value("${commerceflow.payments.simulator.latency:PT0S}") Duration latency) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.clock = clock;
    this.latency = latency;
  }

  /** Simulator control: while true, every call fails as {@code ProviderUnavailableException}. */
  public void simulateOutage(boolean down) {
    outage.set(down);
  }

  @Override
  public ProviderResult execute(ProviderRequest request) {
    pause();
    if (outage.get()) {
      throw new ProviderUnavailableException("simulated provider outage");
    }
    Optional<ProviderResult> existing = lookupInternal(request.operationId());
    if (existing.isPresent()) {
      return existing.get(); // idempotent: never a second effect for the same operation id
    }
    long marker = request.amountMinor() % 1000;
    if (marker == 503 && attempt(request.operationId()) <= 2) {
      throw new ProviderUnavailableException("simulated transient failure");
    }
    if (marker == 505 && request.kind() == OperationKind.AUTHORIZE) {
      // The provider becomes unreachable for this operation: no effect, no answer, and lookups
      // keep failing, so the outcome can never be confirmed automatically.
      markUnreachable(request.operationId());
      throw new ProviderTimeoutException(
          "simulated timeout; provider unreachable for this operation");
    }
    boolean decline =
        (request.kind() == OperationKind.AUTHORIZE && marker == 401)
            || (request.kind() == OperationKind.CAPTURE && marker == 402);
    String reference =
        "sim-"
            + request.kind().name().toLowerCase()
            + "-"
            + request.operationId().toString().substring(0, 8);
    tx.executeWithoutResult(
        s ->
            jdbc.sql(
                    """
                    INSERT INTO sim_provider_operation (operation_id, kind, order_id, amount_minor,
                        currency, outcome, reference, reason, created_at)
                    VALUES (:id, :kind, :order, :amount, :currency, :outcome, :reference, :reason, :now)
                    ON CONFLICT (operation_id) DO NOTHING
                    """)
                .param("id", request.operationId())
                .param("kind", request.kind().name())
                .param("order", request.orderId())
                .param("amount", request.amountMinor())
                .param("currency", request.currency())
                .param("outcome", decline ? "DECLINED" : "APPROVED")
                .param("reference", reference)
                .param(
                    "reason",
                    decline
                        ? (request.kind() == OperationKind.CAPTURE
                            ? "CAPTURE_REJECTED"
                            : "INSUFFICIENT_FUNDS")
                        : null)
                .param("now", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .update());
    if (marker == 504) {
      throw new ProviderTimeoutException("simulated timeout after the effect was applied");
    }
    return lookupInternal(request.operationId()).orElseThrow();
  }

  @Override
  public Optional<ProviderResult> lookup(UUID operationId) {
    pause();
    if (outage.get() || isUnreachable(operationId)) {
      throw new ProviderUnavailableException("simulated provider outage");
    }
    return lookupInternal(operationId);
  }

  private static final int UNREACHABLE = 1_000_000;

  private void markUnreachable(UUID operationId) {
    tx.executeWithoutResult(
        s ->
            jdbc.sql(
                    """
                    INSERT INTO sim_provider_attempt (operation_id, attempts) VALUES (:id, :n)
                    ON CONFLICT (operation_id) DO UPDATE SET attempts = :n
                    """)
                .param("id", operationId)
                .param("n", UNREACHABLE)
                .update());
  }

  private boolean isUnreachable(UUID operationId) {
    return jdbc.sql("SELECT attempts FROM sim_provider_attempt WHERE operation_id = :id")
        .param("id", operationId)
        .query(Integer.class)
        .optional()
        .map(n -> n >= UNREACHABLE)
        .orElse(false);
  }

  private Optional<ProviderResult> lookupInternal(UUID operationId) {
    return jdbc.sql(
            "SELECT outcome, reference, reason FROM sim_provider_operation WHERE operation_id = :id")
        .param("id", operationId)
        .query(
            (rs, n) ->
                new ProviderResult(
                    operationId,
                    "APPROVED".equals(rs.getString("outcome")),
                    rs.getString("reference"),
                    Optional.ofNullable(rs.getString("reason"))))
        .optional();
  }

  private int attempt(UUID operationId) {
    return tx.execute(
        s ->
            jdbc.sql(
                    """
                    INSERT INTO sim_provider_attempt (operation_id, attempts) VALUES (:id, 1)
                    ON CONFLICT (operation_id) DO UPDATE SET attempts = sim_provider_attempt.attempts + 1
                    RETURNING attempts
                    """)
                .param("id", operationId)
                .query(Integer.class)
                .single());
  }

  private void pause() {
    if (latency.isZero()) {
      return;
    }
    try {
      Thread.sleep(latency.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ProviderTimeoutException("interrupted while waiting for the provider");
    }
  }
}
