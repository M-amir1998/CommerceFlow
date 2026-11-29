package io.github.mamir1998.commerceflow.order.adapter.in.scheduling;

import io.github.mamir1998.commerceflow.order.application.saga.SagaCoordinator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Periodically handles overdue saga steps (re-send, compensate or manual review). Persisted
 * deadlines and bounded batches: no thread sleeps per order and no in-memory timers, so a restart
 * loses nothing.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "commerceflow.saga.deadline-worker-enabled", havingValue = "true")
class SagaDeadlineScheduler {

  private static final Logger log = LoggerFactory.getLogger(SagaDeadlineScheduler.class);
  private final SagaCoordinator saga;

  SagaDeadlineScheduler(SagaCoordinator saga) {
    this.saga = saga;
  }

  @Scheduled(fixedDelayString = "${commerceflow.saga.deadline-interval}")
  void run() {
    try {
      saga.processDeadlines();
    } catch (RuntimeException e) {
      log.warn("Saga deadline run failed; will retry", e);
    }
  }
}
