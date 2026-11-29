package io.github.mamir1998.commerceflow.order.adapter.out.persistence;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Saga backlog gauges, refreshed every 10 s by one small aggregate query, so a Prometheus scrape
 * never touches the database.
 *
 * <ul>
 *   <li>{@code saga.active{state}}: orders per non-terminal state (a fixed set of label values);
 *   <li>{@code saga.oldest.active.age.seconds}: age since <em>creation</em> of the oldest order
 *       whose saga is still running, the "stuck order" signal. Measured from {@code created_at},
 *       not {@code updated_at}: every deadline re-send touches the row, so an order stuck for
 *       minutes would otherwise always look a few seconds old (found in the alert drill);
 *   <li>{@code orders.manual.review}: orders waiting for an operator.
 * </ul>
 *
 * <p>Order outcomes are counted as they happen by {@code saga.transitions{to}}.
 */
@Component
@EnableScheduling
public class SagaBacklogMetrics {

  static final List<String> RUNNING =
      List.of(
          "PENDING", "RESERVING", "AUTHORIZING", "COMMITTING_STOCK", "CAPTURING", "COMPENSATING");

  private final JdbcClient jdbc;
  private final Clock clock;
  private final Map<String, Long> active = new ConcurrentHashMap<>();
  private final AtomicReference<Instant> oldestRunning = new AtomicReference<>();
  private volatile long manualReview;

  SagaBacklogMetrics(JdbcClient jdbc, Clock clock, MeterRegistry meters) {
    this.jdbc = jdbc;
    this.clock = clock;
    for (String state : RUNNING) {
      active.put(state, 0L);
      Gauge.builder("saga.active", active, m -> m.getOrDefault(state, 0L))
          .tag("state", state)
          .register(meters);
    }
    Gauge.builder("saga.oldest.active.age.seconds", this, SagaBacklogMetrics::oldestAgeSeconds)
        .register(meters);
    Gauge.builder("orders.manual.review", this, m -> m.manualReview).register(meters);
  }

  @Scheduled(fixedDelay = 10_000, initialDelay = 5_000)
  public void refresh() {
    try {
      Map<String, Long> counts = new ConcurrentHashMap<>();
      RUNNING.forEach(s -> counts.put(s, 0L));
      long[] review = {0};
      Instant[] oldest = {null};
      jdbc.sql(
              """
              SELECT state, count(*) AS n, min(created_at) AS oldest
              FROM customer_order
              WHERE state NOT IN ('CONFIRMED', 'FAILED', 'CANCELLED')
              GROUP BY state
              """)
          .query(
              rs -> {
                String state = rs.getString("state");
                long n = rs.getLong("n");
                if ("MANUAL_REVIEW".equals(state)) {
                  review[0] = n;
                } else {
                  counts.put(state, n);
                  Instant t = rs.getObject("oldest", OffsetDateTime.class).toInstant();
                  if (oldest[0] == null || t.isBefore(oldest[0])) {
                    oldest[0] = t;
                  }
                }
              });
      active.putAll(counts);
      manualReview = review[0];
      oldestRunning.set(oldest[0]);
    } catch (RuntimeException e) {
      // Keep the previous values; the next refresh retries. A database outage shows elsewhere.
    }
  }

  private double oldestAgeSeconds() {
    Instant t = oldestRunning.get();
    return t == null ? 0 : Duration.between(t, clock.instant()).toSeconds();
  }
}
