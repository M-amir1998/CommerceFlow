package io.github.mamir1998.commerceflow.product.application;

import java.util.UUID;

/** Source of new product ids. A port so tests can use predictable ids. */
@FunctionalInterface
public interface IdGenerator {

  UUID newId();
}
