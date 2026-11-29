package io.github.mamir1998.commerceflow.inventory.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReserved;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.ReserveInventory;
import io.github.mamir1998.commerceflow.contracts.events.Topics;
import io.github.mamir1998.commerceflow.inventory.application.InventoryService;
import io.github.mamir1998.commerceflow.inventory.domain.Sku;
import io.github.mamir1998.commerceflow.inventory.support.PostgresIntegrationTest;
import io.github.mamir1998.commerceflow.messaging.ConsumerFaultHook;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The full inventory messaging loop on a real broker: command in on {@code inventory.commands}, one
 * database transaction, reply out through the outbox relay on {@code inventory.events}. Covers
 * duplicate delivery, a crash between the database commit and the offset commit, and a poison
 * message reaching the dead-letter topic.
 */
@Import(InventoryMessagingIT.Faults.class)
class InventoryMessagingIT extends PostgresIntegrationTest {

  static final KafkaContainer KAFKA =
      new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));

  static {
    KAFKA.start();
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    r.add("commerceflow.inventory.consumer-enabled", () -> "true");
    r.add("commerceflow.inventory.consumer-group", () -> "inventory-it-" + UUID.randomUUID());
    r.add("commerceflow.outbox.relay-enabled", () -> "true");
    r.add("commerceflow.outbox.poll-interval", () -> "PT0.2S");
  }

  @BeforeAll
  static void topics() throws Exception {
    try (Admin admin =
        Admin.create(
            Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
      admin
          .createTopics(
              List.of(
                  new NewTopic(Topics.INVENTORY_COMMANDS, 3, (short) 1),
                  new NewTopic(Topics.INVENTORY_EVENTS, 3, (short) 1),
                  new NewTopic(Topics.INVENTORY_COMMANDS + Topics.DLQ_SUFFIX, 1, (short) 1)))
          .all()
          .get();
    }
  }

  /** Crashes once, after the commit and before the offset commit, for armed event ids. */
  @TestConfiguration(proxyBeanMethods = false)
  static class Faults {
    static final Set<UUID> CRASH_ONCE = ConcurrentHashMap.newKeySet();

    @Bean
    ConsumerFaultHook crashAfterCommit() {
      return eventId -> {
        if (CRASH_ONCE.remove(eventId)) {
          throw new IllegalStateException("simulated crash after commit, before ack");
        }
      };
    }
  }

  private static final Sku LAMP = Sku.of("LAMP-77");
  private final EnvelopeCodec codec = new EnvelopeCodec();
  @Autowired private InventoryService inventory;

  @BeforeEach
  void setUp() {
    resetDatabase();
    inventory.receive(LAMP, 10, "initial");
  }

  private EventEnvelope reserveCommand(UUID orderId, int qty) {
    return codec.wrap(
        new ReserveInventory(
            orderId,
            List.of(new InventoryMessages.Line("LAMP-77", qty)),
            clock.instant().plusSeconds(600)),
        "order-service",
        "Order",
        orderId,
        1,
        orderId,
        null,
        UUID.randomUUID(),
        clock.instant());
  }

  private static void send(String topic, String key, byte[] value) throws Exception {
    Properties p = new Properties();
    p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
    p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
    try (KafkaProducer<String, byte[]> producer = new KafkaProducer<>(p)) {
      producer.send(new ProducerRecord<>(topic, key, value)).get();
    }
  }

  private static List<ConsumerRecord<String, byte[]>> read(String topic, String key, int atLeast) {
    Properties c = new Properties();
    c.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    c.put(ConsumerConfig.GROUP_ID_CONFIG, "reader-" + UUID.randomUUID());
    c.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    c.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
    c.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
    List<ConsumerRecord<String, byte[]>> out = new ArrayList<>();
    try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(c)) {
      consumer.subscribe(List.of(topic));
      long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (out.size() < atLeast && System.nanoTime() < deadline) {
        consumer
            .poll(Duration.ofMillis(300))
            .forEach(
                r -> {
                  if (key.equals(r.key())) {
                    out.add(r);
                  }
                });
      }
      consumer
          .poll(Duration.ofSeconds(1))
          .forEach(
              r -> {
                if (key.equals(r.key())) {
                  out.add(r);
                }
              });
    }
    return out;
  }

  @Test
  void commandIsConsumedAndTheReplyFactIsPublished() throws Exception {
    UUID orderId = UUID.randomUUID();
    EventEnvelope cmd = reserveCommand(orderId, 3);
    send(Topics.INVENTORY_COMMANDS, orderId.toString(), codec.encode(cmd));

    List<ConsumerRecord<String, byte[]>> replies =
        read(Topics.INVENTORY_EVENTS, orderId.toString(), 1);

    assertThat(replies).hasSize(1);
    EventEnvelope reply = codec.decode(replies.get(0).value());
    assertThat(reply.eventType()).isEqualTo("InventoryReserved");
    assertThat(reply.causationId()).isEqualTo(cmd.eventId());
    assertThat(reply.correlationId()).isEqualTo(orderId);
    assertThat(codec.payload(reply, InventoryReserved.class).orderId()).isEqualTo(orderId);
    assertThat(inventory.getStock(LAMP).level().reserved()).isEqualTo(3);
  }

  /** The broker delivers the same record twice (e.g. producer retry upstream): one effect. */
  @Test
  void duplicateRecordsHaveOneEffect() throws Exception {
    UUID orderId = UUID.randomUUID();
    byte[] bytes = codec.encode(reserveCommand(orderId, 2));
    send(Topics.INVENTORY_COMMANDS, orderId.toString(), bytes);
    send(Topics.INVENTORY_COMMANDS, orderId.toString(), bytes);

    List<ConsumerRecord<String, byte[]>> replies =
        read(Topics.INVENTORY_EVENTS, orderId.toString(), 1);

    assertThat(replies).hasSize(1);
    assertThat(inventory.getStock(LAMP).level().reserved()).isEqualTo(2);
    assertThat(inboxRows(orderId)).isEqualTo(1);
  }

  /**
   * Crash after the database commit, before the offset commit: Kafka redelivers, the inbox
   * recognizes the event, and the effect and reply exist exactly once.
   */
  @Test
  void redeliveryAfterCommitBeforeAckIsAbsorbedByTheInbox() throws Exception {
    UUID orderId = UUID.randomUUID();
    EventEnvelope cmd = reserveCommand(orderId, 4);
    Faults.CRASH_ONCE.add(cmd.eventId());
    send(Topics.INVENTORY_COMMANDS, orderId.toString(), codec.encode(cmd));

    await().atMost(Duration.ofSeconds(30)).until(() -> !Faults.CRASH_ONCE.contains(cmd.eventId()));
    List<ConsumerRecord<String, byte[]>> replies =
        read(Topics.INVENTORY_EVENTS, orderId.toString(), 1);

    assertThat(replies).hasSize(1);
    assertThat(inventory.getStock(LAMP).level().reserved()).isEqualTo(4);
  }

  @Test
  void poisonMessagesGoToTheDeadLetterTopicWithSafeDiagnostics() throws Exception {
    String key = "poison-" + UUID.randomUUID();
    send(Topics.INVENTORY_COMMANDS, key, "{not json".getBytes(StandardCharsets.UTF_8));

    List<ConsumerRecord<String, byte[]>> dead =
        read(Topics.INVENTORY_COMMANDS + Topics.DLQ_SUFFIX, key, 1);

    assertThat(dead).hasSize(1);
    ConsumerRecord<String, byte[]> record = dead.get(0);
    assertThat(new String(record.value(), StandardCharsets.UTF_8)).isEqualTo("{not json");
    assertThat(record.headers().lastHeader("kafka_dlt-original-topic")).isNotNull();
    assertThat(record.headers().lastHeader("kafka_dlt-exception-stacktrace")).isNull();
    assertThat(
            new String(
                record.headers().lastHeader("kafka_dlt-exception-cause-fqcn").value(),
                StandardCharsets.UTF_8))
        .contains("PoisonMessageException");

    // The consumer moved on: a valid command after the poison one is processed normally.
    UUID orderId = UUID.randomUUID();
    send(Topics.INVENTORY_COMMANDS, orderId.toString(), codec.encode(reserveCommand(orderId, 1)));
    assertThat(read(Topics.INVENTORY_EVENTS, orderId.toString(), 1)).hasSize(1);
  }

  private long inboxRows(UUID orderId) {
    return jdbc.sql(
            """
            SELECT count(*) FROM inbox_message i
            WHERE EXISTS (SELECT 1 FROM outbox_message o
                          WHERE o.aggregate_id = :id AND o.causation_id = i.event_id)
            """)
        .param("id", orderId)
        .query(Long.class)
        .single();
  }
}
