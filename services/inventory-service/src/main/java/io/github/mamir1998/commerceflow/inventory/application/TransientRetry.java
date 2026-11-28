package io.github.mamir1998.commerceflow.inventory.application;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;

/**
 * Re-runs a whole transaction after a lock conflict: PostgreSQL deadlock ({@code 40P01}) or lock
 * timeout ({@code 55P03}), which Spring translates to {@link PessimisticLockingFailureException}.
 * The failed transaction has already been rolled back, so a retry never sees half-applied work.
 *
 * <p>Retries are bounded and counted ({@code inventory.transaction.retries}). With the documented
 * lock order, deadlocks should not happen at all. The concurrency tests assert that the counter
 * stays at zero, so a lock-ordering bug cannot hide behind retries.
 */
@Component
public class TransientRetry {

  static final String RETRY_METRIC = "inventory.transaction.retries";
  private static final Logger log = LoggerFactory.getLogger(TransientRetry.class);

  private final int maxAttempts;
  private final MeterRegistry meters;

  public TransientRetry(InventoryProperties properties, MeterRegistry meters) {
    this.maxAttempts = properties.retry().maxAttempts();
    this.meters = meters;
  }

  public <T> T run(String operation, Supplier<T> transaction) {
    for (int attempt = 1; ; attempt++) {
      try {
        return transaction.get();
      } catch (PessimisticLockingFailureException e) {
        meters.counter(RETRY_METRIC, "operation", operation).increment();
        if (attempt >= maxAttempts) {
          throw e;
        }
        log.warn("Lock conflict in {} (attempt {}/{}), retrying", operation, attempt, maxAttempts);
        sleepWithJitter(attempt);
      }
    }
  }

  private static void sleepWithJitter(int attempt) {
    long base = 10L * attempt;
    try {
      Thread.sleep(base + ThreadLocalRandom.current().nextLong(base + 1));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while backing off", e);
    }
  }
}
