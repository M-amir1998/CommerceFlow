package io.github.mamir1998.commerceflow.inventory.application;

import java.util.UUID;

/** Source of new reservation ids. A port so tests can use predictable ids. */
@FunctionalInterface
public interface IdGenerator {

  UUID newId();
}
