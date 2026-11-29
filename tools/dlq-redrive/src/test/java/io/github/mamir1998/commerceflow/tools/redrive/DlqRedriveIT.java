package io.github.mamir1998.commerceflow.tools.redrive;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.contracts.events.Headers;
import io.github.mamir1998.commerceflow.tools.redrive.RedriveService.Coordinate;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The redrive tool against a real broker, with DLQ records shaped like Spring Kafka writes them.
 */
class DlqRedriveIT {

  static final KafkaContainer KAFKA =
      new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));

  @TempDir Path dir;

  @BeforeAll
  static void broker() throws Exception {
    KAFKA.start();
    try (Admin admin =
        Admin.create(
            Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
      admin
          .createTopics(
              List.of(
                  new NewTopic("inventory.commands", 1, (short) 1),
                  new NewTopic("inventory.commands.dlq", 1, (short) 1),
                  new NewTopic("payment.commands.dlq", 1, (short) 1)))
          .all()
          .get();
    }
    dead("inventory.commands.dlq", "inventory.commands", "order-1", "evt-1", "{\"n\":1}");
    dead("inventory.commands.dlq", "inventory.commands", "order-2", "evt-2", "{\"n\":2}");
    // Recorded as coming from another topic: must never be redriven into inventory.commands.
    dead("inventory.commands.dlq", "payment.commands", "order-3", "evt-3", "{\"n\":3}");
  }

  private RedriveService service() {
    return new RedriveService(
        KAFKA.getBootstrapServers(), new AuditLog(dir.resolve("audit.jsonl")), Clock.systemUTC());
  }

  @Test
  void listShowsMetadataButNoPayload() {
    var letters = service().list("inventory.commands.dlq", 10);
    assertThat(letters).hasSize(3);
    assertThat(letters.get(0).eventId()).isEqualTo("evt-1");
    assertThat(letters.get(0).originalTopic()).isEqualTo("inventory.commands");
    assertThat(letters.get(0).exception()).isEqualTo("java.lang.IllegalStateException");
    assertThat(letters.get(0).valueBytes()).isEqualTo(7);
    assertThat(letters.get(0).toString()).doesNotContain("\"n\"");
  }

  @Test
  void aDryRunSendsAndAuditsNothing() throws Exception {
    int before = consume("inventory.commands", Duration.ofSeconds(3)).size();
    var outcomes =
        service()
            .redrive(
                "inventory.commands.dlq", List.of(new Coordinate(0, 0)), "alice", "check", false);
    assertThat(outcomes)
        .extracting(RedriveService.Outcome::result)
        .containsExactly("WOULD_REDRIVE_TO_inventory.commands");
    assertThat(Files.exists(dir.resolve("audit.jsonl"))).isFalse();
    assertThat(consume("inventory.commands", Duration.ofSeconds(3))).hasSize(before);
  }

  @Test
  void redriveSendsTheRecordUnchangedOnceAuditsItAndRefusesRepeatsAndForeignOrigins()
      throws Exception {
    RedriveService service = service();
    var outcomes =
        service.redrive(
            "inventory.commands.dlq",
            List.of(new Coordinate(0, 1), new Coordinate(0, 2), new Coordinate(0, 99)),
            "alice",
            "consumer bug fixed",
            true);
    assertThat(outcomes)
        .extracting(RedriveService.Outcome::result)
        .containsExactly(
            "REDRIVEN_TO_inventory.commands",
            "REFUSED_ORIGINAL_TOPIC_payment.commands",
            "NOT_FOUND");

    List<ConsumerRecord<byte[], byte[]>> sent =
        consume("inventory.commands", Duration.ofSeconds(10));
    assertThat(sent).hasSize(1);
    ConsumerRecord<byte[], byte[]> r = sent.get(0);
    assertThat(new String(r.key(), StandardCharsets.UTF_8)).isEqualTo("order-2");
    assertThat(new String(r.value(), StandardCharsets.UTF_8)).isEqualTo("{\"n\":2}");
    assertThat(RedriveService.header(r, Headers.EVENT_ID))
        .as("same event id: inbox dedups")
        .isEqualTo("evt-2");
    assertThat(RedriveService.header(r, RedriveService.REDRIVE_BY)).isEqualTo("alice");
    assertThat(RedriveService.header(r, RedriveService.REDRIVE_SOURCE))
        .isEqualTo("inventory.commands.dlq/0/1");
    assertThat(r.headers().toArray()).noneMatch(h -> h.key().startsWith("kafka_dlt-"));

    var audit = Files.readAllLines(dir.resolve("audit.jsonl"));
    assertThat(audit).hasSize(1);
    assertThat(audit.get(0))
        .contains("\"operator\":\"alice\"")
        .contains("\"source\":\"inventory.commands.dlq/0/1\"")
        .doesNotContain("\\\"n\\\"");

    // A repeat is refused and sends nothing.
    assertThat(
            service.redrive(
                "inventory.commands.dlq", List.of(new Coordinate(0, 1)), "bob", "again", true))
        .extracting(RedriveService.Outcome::result)
        .containsExactly("REFUSED_ALREADY_REDRIVEN");
    assertThat(consume("inventory.commands", Duration.ofSeconds(3))).hasSize(1);
    assertThat(service.list("inventory.commands.dlq", 10).get(1).alreadyRedriven()).isTrue();
  }

  private static void dead(String dlq, String original, String key, String eventId, String value)
      throws Exception {
    Properties p = new Properties();
    p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
    p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
    try (KafkaProducer<byte[], byte[]> producer = new KafkaProducer<>(p)) {
      ProducerRecord<byte[], byte[]> r =
          new ProducerRecord<>(
              dlq, key.getBytes(StandardCharsets.UTF_8), value.getBytes(StandardCharsets.UTF_8));
      r.headers().add(Headers.EVENT_ID, eventId.getBytes(StandardCharsets.UTF_8));
      r.headers().add(Headers.EVENT_TYPE, "ReserveInventory".getBytes(StandardCharsets.UTF_8));
      r.headers().add("kafka_dlt-original-topic", original.getBytes(StandardCharsets.UTF_8));
      r.headers()
          .add(
              "kafka_dlt-exception-fqcn",
              "java.lang.IllegalStateException".getBytes(StandardCharsets.UTF_8));
      producer.send(r).get();
    }
  }

  private static List<ConsumerRecord<byte[], byte[]>> consume(String topic, Duration wait) {
    Properties c = new Properties();
    c.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    c.put(ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID());
    c.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    c.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
    c.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
    List<ConsumerRecord<byte[], byte[]>> found = new ArrayList<>();
    try (KafkaConsumer<byte[], byte[]> consumer = new KafkaConsumer<>(c)) {
      consumer.subscribe(List.of(topic));
      long deadline = System.nanoTime() + wait.toNanos();
      while (System.nanoTime() < deadline) {
        consumer.poll(Duration.ofMillis(300)).forEach(found::add);
      }
    }
    return found;
  }
}
