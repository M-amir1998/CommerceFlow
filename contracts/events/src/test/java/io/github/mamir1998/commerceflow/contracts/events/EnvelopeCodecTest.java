package io.github.mamir1998.commerceflow.contracts.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.ReserveInventory;
import io.github.mamir1998.commerceflow.contracts.events.PoisonMessageException.Reason;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Consumer-side safety rules of the codec. */
class EnvelopeCodecTest {

  private static final UUID ORDER = UUID.fromString("11111111-2222-4333-8444-555555555555");
  private final EnvelopeCodec codec = new EnvelopeCodec();

  private static String envelope(String type, int version, String payload) {
    return """
        {"eventId": "10000000-0000-4000-8000-000000000001", "eventType": "%s",
         "schemaVersion": %d, "occurredAt": "2026-06-01T10:00:00Z", "producer": "order-service",
         "aggregateType": "Order", "aggregateId": "%s", "aggregateVersion": 1,
         "correlationId": "%s", "causationId": null, "payload": %s}
        """
        .formatted(type, version, ORDER, ORDER, payload);
  }

  private static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  private static Reason reasonOf(Throwable t) {
    return ((PoisonMessageException) t).reason();
  }

  @Test
  void roundTripsAWrappedPayloadWithIsoTimestamps() {
    ReserveInventory command =
        new ReserveInventory(
            ORDER,
            List.of(new InventoryMessages.Line("MUG-1", 2)),
            Instant.parse("2026-06-01T10:15:00Z"));
    EventEnvelope env =
        codec.wrap(
            command,
            "order-service",
            "Order",
            ORDER,
            3,
            ORDER,
            null,
            UUID.randomUUID(),
            Instant.parse("2026-06-01T10:00:00Z"));

    byte[] encoded = codec.encode(env);
    EventEnvelope decoded = codec.decode(encoded);

    assertThat(decoded.eventType()).isEqualTo("ReserveInventory");
    assertThat(decoded.schemaVersion()).isEqualTo(1);
    assertThat(codec.payload(decoded, ReserveInventory.class)).isEqualTo(command);
    assertThat(new String(encoded, StandardCharsets.UTF_8))
        .contains("\"expiresAt\":\"2026-06-01T10:15:00Z\"")
        .contains("\"occurredAt\":\"2026-06-01T10:00:00Z\"");
  }

  @Test
  void additiveFieldsFromANewerProducerAreIgnored() {
    EventEnvelope env =
        codec.decode(
            bytes(
                envelope(
                        "CommitInventory",
                        1,
                        "{\"orderId\": \"" + ORDER + "\", \"priority\": \"HIGH\"}")
                    .replace("\"payload\"", "\"traceFlags\": 1, \"payload\"")));
    assertThat(codec.payload(env, InventoryMessages.CommitInventory.class).orderId())
        .isEqualTo(ORDER);
  }

  @Test
  void typeInformationInThePayloadCannotSelectAClass() {
    EventEnvelope env =
        codec.decode(
            bytes(
                envelope(
                    "CommitInventory",
                    1,
                    "{\"@class\": \"java.lang.ProcessBuilder\", \"orderId\": \"" + ORDER + "\"}")));
    assertThat(codec.payload(env)).isInstanceOf(InventoryMessages.CommitInventory.class);
  }

  @Test
  void unknownTypesAreRejected() {
    assertThatThrownBy(() -> codec.decode(bytes(envelope("DropAllTables", 1, "{}"))))
        .isInstanceOf(PoisonMessageException.class)
        .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(Reason.UNKNOWN_TYPE));
  }

  @Test
  void newerSchemaVersionsAreRejectedNotReinterpreted() {
    assertThatThrownBy(
            () ->
                codec.decode(
                    bytes(envelope("CommitInventory", 2, "{\"orderId\": \"" + ORDER + "\"}"))))
        .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(Reason.UNSUPPORTED_VERSION));
  }

  @Test
  void missingRequiredPayloadFieldsAreRejected() {
    EventEnvelope env =
        codec.decode(bytes(envelope("AuthorizePayment", 1, "{\"orderId\": \"" + ORDER + "\"}")));
    assertThatThrownBy(() -> codec.payload(env))
        .isInstanceOf(PoisonMessageException.class)
        .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(Reason.INVALID_PAYLOAD));
  }

  @Test
  void invalidValuesAreRejected() {
    EventEnvelope env =
        codec.decode(
            bytes(
                envelope(
                    "AuthorizePayment",
                    1,
                    "{\"orderId\": \""
                        + ORDER
                        + "\", \"operationId\": \""
                        + ORDER
                        + "\", \"amountMinor\": -5, \"currency\": \"EUR\"}")));
    assertThatThrownBy(() -> codec.payload(env)).isInstanceOf(PoisonMessageException.class);
  }

  @Test
  void malformedEmptyAndTrailingGarbageAreRejected() {
    assertThatThrownBy(() -> codec.decode(bytes("{not json")))
        .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(Reason.MALFORMED));
    assertThatThrownBy(() -> codec.decode(new byte[0]))
        .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(Reason.MALFORMED));
    assertThatThrownBy(
            () ->
                codec.decode(
                    bytes(
                        envelope("CommitInventory", 1, "{\"orderId\": \"" + ORDER + "\"}")
                            + " {}")))
        .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(Reason.MALFORMED));
    assertThatThrownBy(
            () ->
                codec.decode(
                    bytes(
                        envelope("CommitInventory", 1, "{}")
                            .replace(
                                "\"eventId\": \"10000000-0000-4000-8000-000000000001\",", ""))))
        .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(Reason.MALFORMED));
  }

  @Test
  void oversizedMessagesAreRejectedBeforeParsing() {
    byte[] huge = new byte[EnvelopeCodec.MAX_MESSAGE_BYTES + 1];
    assertThatThrownBy(() -> codec.decode(huge))
        .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(Reason.TOO_LARGE));
  }

  @Test
  void poisonMessagesNeverEchoPayloadContent() {
    // Digits stand in for any sensitive-looking value; never a real card number.
    String secretLooking = "account-90210555512345678";
    assertThatThrownBy(() -> codec.decode(bytes(envelope(secretLooking, 1, "{}"))))
        .hasMessageNotContaining("90210555512345678");
  }

  @Test
  void decodingIntoTheWrongClassIsAProgrammingError() {
    EventEnvelope env =
        codec.decode(bytes(envelope("CommitInventory", 1, "{\"orderId\": \"" + ORDER + "\"}")));
    assertThatThrownBy(() -> codec.payload(env, InventoryMessages.ReleaseInventory.class))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
