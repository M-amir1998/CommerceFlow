package io.github.mamir1998.commerceflow.payment.adapter.out.persistence;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * {@code payments.reconciliation.backlog}: provider calls with an unknown outcome that the
 * reconciler still has to resolve; {@code payments.pending}: operations not yet sent or answered.
 * Refreshed every 10 s by one aggregate query, never by a scrape.
 */
@Component
@EnableScheduling
class PaymentBacklogMetrics {

  private final JdbcClient jdbc;
  private volatile long unknown;
  private volatile long pending;

  PaymentBacklogMetrics(JdbcClient jdbc, MeterRegistry meters) {
    this.jdbc = jdbc;
    Gauge.builder("payments.reconciliation.backlog", this, m -> m.unknown).register(meters);
    Gauge.builder("payments.pending", this, m -> m.pending).register(meters);
  }

  @Scheduled(fixedDelay = 10_000, initialDelay = 5_000)
  void refresh() {
    try {
      jdbc.sql(
              """
              SELECT count(*) FILTER (WHERE status = 'UNKNOWN') AS unknown,
                     count(*) FILTER (WHERE status = 'PENDING') AS pending
              FROM payment_operation WHERE status IN ('UNKNOWN', 'PENDING')
              """)
          .query(
              rs -> {
                unknown = rs.getLong("unknown");
                pending = rs.getLong("pending");
              });
    } catch (RuntimeException e) {
      // Keep the previous values; the next refresh retries.
    }
  }
}
