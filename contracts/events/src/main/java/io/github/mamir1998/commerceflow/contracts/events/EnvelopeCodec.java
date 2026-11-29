package io.github.mamir1998.commerceflow.contracts.events;

import io.github.mamir1998.commerceflow.contracts.events.PoisonMessageException.Reason;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Encodes and decodes envelopes as JSON, with the safety rules every consumer needs:
 *
 * <ul>
 *   <li><b>Size limit:</b> messages above {@value #MAX_MESSAGE_BYTES} bytes are rejected before
 *       parsing.
 *   <li><b>Allowlist:</b> only types registered in {@link MessageType} decode, and only into their
 *       registered record. No polymorphic or Java native deserialization.
 *   <li><b>Versioning:</b> versions up to {@link MessageType#CURRENT_SCHEMA_VERSION} are accepted.
 *       A newer version is rejected, never reinterpreted.
 *   <li><b>Tolerant reader:</b> unknown JSON fields are ignored, so v1 can gain optional fields
 *       without breaking older consumers. Missing required fields fail the record's constructor.
 * </ul>
 *
 * Every failure is a {@link PoisonMessageException}; its message never contains payload content.
 * Thread-safe.
 */
public final class EnvelopeCodec {

  public static final int MAX_MESSAGE_BYTES = 64 * 1024;

  private final JsonMapper json =
      JsonMapper.builder()
          .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  /** Builds an envelope for a payload whose type is derived from its record class. */
  public EventEnvelope wrap(
      Record payload,
      String producer,
      String aggregateType,
      UUID aggregateId,
      long aggregateVersion,
      UUID correlationId,
      UUID causationId,
      UUID eventId,
      Instant occurredAt) {
    MessageType type = MessageType.of(payload);
    return new EventEnvelope(
        eventId,
        type.typeName(),
        MessageType.CURRENT_SCHEMA_VERSION,
        occurredAt,
        producer,
        aggregateType,
        aggregateId,
        aggregateVersion,
        correlationId,
        causationId,
        json.valueToTree(payload));
  }

  public byte[] encode(EventEnvelope envelope) {
    byte[] bytes = json.writeValueAsBytes(envelope);
    if (bytes.length > MAX_MESSAGE_BYTES) {
      throw new IllegalArgumentException("Envelope exceeds " + MAX_MESSAGE_BYTES + " bytes");
    }
    return bytes;
  }

  /** JSON text of a payload, for storing in an outbox column. */
  public String payloadJson(Record payload) {
    MessageType.of(payload);
    return json.writeValueAsString(payload);
  }

  /** Parses stored payload JSON back into a tree (used by the outbox relay). */
  public JsonNode payloadTree(String payloadJson) {
    return json.readTree(payloadJson);
  }

  /**
   * Parses and validates an envelope.
   *
   * @throws PoisonMessageException if the message can never be processed
   */
  public EventEnvelope decode(byte[] bytes) {
    if (bytes == null || bytes.length == 0) {
      throw new PoisonMessageException(Reason.MALFORMED, "empty message");
    }
    if (bytes.length > MAX_MESSAGE_BYTES) {
      throw new PoisonMessageException(Reason.TOO_LARGE, bytes.length + " bytes");
    }
    EventEnvelope envelope;
    try {
      envelope = json.readValue(bytes, EventEnvelope.class);
    } catch (JacksonException | IllegalArgumentException e) {
      throw new PoisonMessageException(Reason.MALFORMED, "not a valid envelope", e);
    }
    if (envelope == null) {
      throw new PoisonMessageException(Reason.MALFORMED, "null envelope");
    }
    MessageType.byName(envelope.eventType())
        .orElseThrow(
            () -> new PoisonMessageException(Reason.UNKNOWN_TYPE, safeName(envelope.eventType())));
    if (envelope.schemaVersion() > MessageType.CURRENT_SCHEMA_VERSION) {
      throw new PoisonMessageException(
          Reason.UNSUPPORTED_VERSION,
          envelope.eventType()
              + " v"
              + envelope.schemaVersion()
              + " (supported: up to v"
              + MessageType.CURRENT_SCHEMA_VERSION
              + ")");
    }
    return envelope;
  }

  /**
   * Decodes the payload into the record registered for the envelope's type.
   *
   * @throws PoisonMessageException if the payload does not form a valid record of that type
   * @throws IllegalArgumentException if {@code expected} is not the registered class (a bug)
   */
  public <P extends Record> P payload(EventEnvelope envelope, Class<P> expected) {
    MessageType type =
        MessageType.byName(envelope.eventType())
            .orElseThrow(
                () ->
                    new PoisonMessageException(
                        Reason.UNKNOWN_TYPE, safeName(envelope.eventType())));
    if (!type.payloadClass().equals(expected)) {
      throw new IllegalArgumentException(
          "Payload of " + type.typeName() + " is " + type.payloadClass().getSimpleName());
    }
    try {
      return Objects.requireNonNull(json.treeToValue(envelope.payload(), expected));
    } catch (JacksonException | IllegalArgumentException e) {
      throw new PoisonMessageException(
          Reason.INVALID_PAYLOAD, type.typeName() + " payload invalid", e);
    }
  }

  /** Decodes the payload into whatever record is registered for the type. */
  public Record payload(EventEnvelope envelope) {
    MessageType type =
        MessageType.byName(envelope.eventType())
            .orElseThrow(
                () ->
                    new PoisonMessageException(
                        Reason.UNKNOWN_TYPE, safeName(envelope.eventType())));
    return payload(envelope, type.payloadClass());
  }

  /**
   * Type names come from untrusted input. They are echoed into diagnostics only if they look like a
   * type name (letters only, at most 60), so a crafted value cannot smuggle data such as card
   * numbers or log-forging line breaks into logs.
   */
  private static String safeName(String name) {
    if (name == null) {
      return "<null>";
    }
    return name.matches("[A-Za-z]{1,60}")
        ? name
        : "<invalid type name, " + name.length() + " chars>";
  }
}
