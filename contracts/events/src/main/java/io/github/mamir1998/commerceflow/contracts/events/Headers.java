package io.github.mamir1998.commerceflow.contracts.events;

/**
 * Kafka header names set by producers. They duplicate envelope fields so that brokers, tools and
 * dead-letter handling can route or inspect a message without parsing its body. The envelope stays
 * authoritative. Headers never carry tokens, secrets or customer data, and consumers ignore any
 * header not listed here.
 */
public final class Headers {

  private Headers() {}

  public static final String EVENT_ID = "cf-event-id";
  public static final String EVENT_TYPE = "cf-event-type";
  public static final String SCHEMA_VERSION = "cf-schema-version";
  public static final String CORRELATION_ID = "cf-correlation-id";
  public static final String CAUSATION_ID = "cf-causation-id";
}
