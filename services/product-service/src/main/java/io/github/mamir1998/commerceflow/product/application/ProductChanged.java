package io.github.mamir1998.commerceflow.product.application;

import java.util.UUID;

/**
 * Published inside the transaction that changed a product. Listeners that must only see committed
 * changes (cache invalidation) listen after commit, so a rolled-back change never evicts and a
 * committed one always tries to.
 */
public record ProductChanged(UUID productId) {}
