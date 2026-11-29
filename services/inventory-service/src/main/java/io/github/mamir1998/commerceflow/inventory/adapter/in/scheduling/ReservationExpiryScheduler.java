package io.github.mamir1998.commerceflow.inventory.adapter.in.scheduling;

import io.github.mamir1998.commerceflow.inventory.application.InventoryService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Periodically returns stock held by overdue reservations. It is a safety net: the order saga owns
 * its own deadlines and normally releases or commits well before a reservation expires. If the
 * order service is down for longer than the reservation TTL, this worker keeps stock from leaking.
 *
 * <p>Safe with several replicas: each reservation is claimed with {@code FOR UPDATE SKIP LOCKED},
 * so two workers never expire the same reservation, and state guards make any overlap a no-op.
 * Disabled in integration tests ({@code commerceflow.inventory.expiry.enabled=false}), which call
 * {@link InventoryService#expireOverdue()} directly with a controllable clock.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "commerceflow.inventory.expiry.enabled", havingValue = "true")
class ReservationExpiryScheduler {

  private static final Logger log = LoggerFactory.getLogger(ReservationExpiryScheduler.class);

  private final InventoryService inventory;
  private final Counter expiredCounter;

  ReservationExpiryScheduler(InventoryService inventory, MeterRegistry meters) {
    this.inventory = inventory;
    this.expiredCounter = meters.counter("inventory.reservations.expired");
  }

  @Scheduled(
      fixedDelayString = "${commerceflow.inventory.expiry.interval}",
      initialDelayString = "${commerceflow.inventory.expiry.interval}")
  void expireOverdueReservations() {
    try {
      int expired = inventory.expireOverdue();
      if (expired > 0) {
        expiredCounter.increment(expired);
        log.info("Expired {} overdue reservation(s)", expired);
      }
    } catch (RuntimeException e) {
      // Never let one failed scan stop future scans; the next run retries.
      log.error("Reservation expiry scan failed", e);
    }
  }
}
