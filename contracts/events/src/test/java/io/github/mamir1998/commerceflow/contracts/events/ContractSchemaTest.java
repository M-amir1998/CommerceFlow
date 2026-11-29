package io.github.mamir1998.commerceflow.contracts.events;

import static org.assertj.core.api.Assertions.assertThat;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Producer and consumer conformance for every message type:
 *
 * <ol>
 *   <li>the committed example validates against the envelope and payload JSON Schemas;
 *   <li>the example decodes into the registered Java record (consumer side);
 *   <li>re-encoding that record produces schema-valid JSON equal to the example (producer side);
 *   <li>the record's fields and the schema's properties/required list are identical (no drift).
 * </ol>
 */
class ContractSchemaTest {

  private static final Path EXAMPLES = Path.of("..", "examples");
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final SchemaRegistry REGISTRY =
      SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
  private static final Schema ENVELOPE = schema("/schemas/v1/envelope.schema.json");

  private final EnvelopeCodec codec = new EnvelopeCodec();

  private static Schema schema(String resource) {
    try (InputStream in = ContractSchemaTest.class.getResourceAsStream(resource)) {
      assertThat(in).as("schema resource %s", resource).isNotNull();
      return REGISTRY.getSchema(in);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static JsonNode schemaTree(MessageType type) {
    try (InputStream in = ContractSchemaTest.class.getResourceAsStream(type.schemaResource())) {
      return JSON.readTree(in);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] example(MessageType type) throws IOException {
    Path file = EXAMPLES.resolve(type.typeName() + ".v1.json");
    assertThat(file).as("example for %s", type.typeName()).exists();
    return Files.readAllBytes(file);
  }

  private static void assertValid(Schema schema, JsonNode node, String what) {
    List<Error> errors = schema.validate(node);
    assertThat(errors).as("%s schema errors", what).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(MessageType.class)
  void exampleValidatesAndRoundTripsThroughTheRecord(MessageType type) throws IOException {
    byte[] raw = example(type);
    JsonNode tree = JSON.readTree(raw);
    assertValid(ENVELOPE, tree, "envelope");
    Schema payloadSchema = schema(type.schemaResource());
    assertValid(payloadSchema, tree.get("payload"), type.typeName());

    EventEnvelope envelope = codec.decode(raw);
    Record payload = codec.payload(envelope);
    assertThat(payload).isInstanceOf(type.payloadClass());

    JsonNode reEncoded = JSON.readTree(codec.payloadJson(payload));
    assertValid(payloadSchema, reEncoded, type.typeName() + " (re-encoded)");
    assertThat(reEncoded).isEqualTo(tree.get("payload"));
    assertThat(type.topic())
        .isIn(
            Topics.INVENTORY_COMMANDS,
            Topics.INVENTORY_EVENTS,
            Topics.PAYMENT_COMMANDS,
            Topics.PAYMENT_EVENTS,
            Topics.ORDER_EVENTS);
  }

  @ParameterizedTest
  @EnumSource(MessageType.class)
  void recordAndSchemaDeclareTheSameFields(MessageType type) {
    JsonNode schema = schemaTree(type);
    Set<String> schemaProps = new HashSet<>(schema.get("properties").propertyNames());
    Set<String> required = new HashSet<>();
    schema.get("required").forEach(n -> required.add(n.asString()));
    Set<String> recordFields =
        new HashSet<>(
            Arrays.stream(type.payloadClass().getRecordComponents())
                .map(RecordComponent::getName)
                .toList());

    assertThat(schemaProps).isEqualTo(recordFields);
    assertThat(required).as("all v1 fields are required").isEqualTo(recordFields);
    assertThat(schema.get("additionalProperties").asBoolean())
        .as("additive evolution: unknown properties must be allowed")
        .isTrue();
  }

  @ParameterizedTest
  @EnumSource(MessageType.class)
  void commandsAndEventsAreNamedAccordingly(MessageType type) {
    boolean pastTense =
        Stream.of("ed", "Unknown", "Placed", "Review").anyMatch(type.typeName()::endsWith);
    if (type.kind() == MessageType.Kind.EVENT) {
      assertThat(pastTense).as("events state facts: %s", type.typeName()).isTrue();
      assertThat(type.topic()).endsWith(".events");
    } else {
      assertThat(type.topic()).endsWith(".commands");
    }
  }
}
