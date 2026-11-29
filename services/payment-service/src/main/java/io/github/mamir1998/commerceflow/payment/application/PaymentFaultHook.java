package io.github.mamir1998.commerceflow.payment.application;

import java.util.UUID;

/**
 * Test seam for the most dangerous crash window in payments: the provider has applied the operation
 * (money moved), but the service has not recorded it yet. Production never defines a bean of this
 * type and no property enables one.
 */
@FunctionalInterface
public interface PaymentFaultHook {

  PaymentFaultHook NONE = id -> {};

  void afterProviderCallBeforeRecord(UUID operationId);
}
