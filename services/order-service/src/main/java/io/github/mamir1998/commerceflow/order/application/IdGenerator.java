package io.github.mamir1998.commerceflow.order.application;

import java.util.UUID;

/** Source of new ids (orders, messages). A port so tests can use predictable ids. */
@FunctionalInterface
public interface IdGenerator {

  UUID newId();
}
