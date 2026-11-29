package io.github.mamir1998.commerceflow.payment.adapter.in.scheduling;

import io.github.mamir1998.commerceflow.payment.application.PaymentProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Periodically resolves unsettled payment operations (crashed in flight, ambiguous timeouts,
 * provider outages) by asking the provider about the same operation id. Safe on several instances:
 * operations are claimed with {@code FOR UPDATE SKIP LOCKED}.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "commerceflow.payments.reconciler-enabled", havingValue = "true")
class ReconciliationScheduler {

  private static final Logger log = LoggerFactory.getLogger(ReconciliationScheduler.class);
  private final PaymentProcessor processor;

  ReconciliationScheduler(PaymentProcessor processor) {
    this.processor = processor;
  }

  @Scheduled(fixedDelayString = "${commerceflow.payments.reconcile-interval}")
  void reconcile() {
    try {
      processor.reconcileDue();
    } catch (RuntimeException e) {
      log.warn("Payment reconciliation run failed; will retry", e);
    }
  }
}
