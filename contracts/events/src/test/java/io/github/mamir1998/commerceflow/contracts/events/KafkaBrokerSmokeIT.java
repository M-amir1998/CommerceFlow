package io.github.mamir1998.commerceflow.contracts.events;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.CommitInventory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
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
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real-broker smoke test (single KRaft node in Docker, same image as compose.yaml): envelopes are
 * produced with the documented producer settings, consumed, decoded, and keep their correlation
 * headers. Also shows the ordering guarantee we rely on: messages with the same key arrive in
 * production order because they land on one partition. This says nothing about ordering across
 * keys, partitions or topics.
 */
class KafkaBrokerSmokeIT {

  private static final KafkaContainer KAFKA =
      new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));

  private final EnvelopeCodec codec = new EnvelopeCodec();

  @BeforeAll
  static void start() throws Exception {
    KAFKA.start();
    try (Admin admin =
        Admin.create(
            Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
      admin
          .createTopics(List.of(new NewTopic(Topics.INVENTORY_COMMANDS, 3, (short) 1)))
          .all()
          .get();
    }
  }

  @AfterAll
  static void stop() {
    KAFKA.stop();
  }

  /** The producer settings the services use: idempotent, all in-sync replicas must ack. */
  private static KafkaProducer<String, byte[]> producer() {
    Properties p = new Properties();
    p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    p.put(ProducerConfig.ACKS_CONFIG, "all");
    p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
    p.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 5);
    // delivery.timeout.ms must be >= linger.ms + request.timeout.ms (Kafka validates this).
    p.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 10_000);
    p.put(ProducerConfig.LINGER_MS_CONFIG, 5);
    p.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 30_000);
    p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
    p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
    return new KafkaProducer<>(p);
  }

  private static KafkaConsumer<String, byte[]> consumer(String group) {
    Properties c = new Properties();
    c.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    c.put(ConsumerConfig.GROUP_ID_CONFIG, group);
    c.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    c.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
    c.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
    c.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
    c.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
    return new KafkaConsumer<>(c);
  }

  private ProducerRecord<String, byte[]> record(UUID orderId, long version) {
    EventEnvelope env =
        codec.wrap(
            new CommitInventory(orderId),
            "order-service",
            "Order",
            orderId,
            version,
            orderId,
            null,
            UUID.randomUUID(),
            Instant.now());
    ProducerRecord<String, byte[]> rec =
        new ProducerRecord<>(Topics.INVENTORY_COMMANDS, orderId.toString(), codec.encode(env));
    rec.headers().add(Headers.EVENT_ID, env.eventId().toString().getBytes(StandardCharsets.UTF_8));
    rec.headers().add(Headers.EVENT_TYPE, env.eventType().getBytes(StandardCharsets.UTF_8));
    rec.headers().add(Headers.CORRELATION_ID, orderId.toString().getBytes(StandardCharsets.UTF_8));
    return rec;
  }

  @Test
  void envelopesSurviveARealBrokerAndKeepPerKeyOrder() throws Exception {
    UUID hotOrder = UUID.randomUUID();
    List<UUID> others = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    try (KafkaProducer<String, byte[]> producer = producer()) {
      for (long v = 1; v <= 20; v++) {
        producer.send(record(hotOrder, v)).get();
        producer.send(record(others.get((int) (v % 3)), v)).get();
      }
    }

    List<ConsumerRecord<String, byte[]>> received = new ArrayList<>();
    try (KafkaConsumer<String, byte[]> consumer = consumer("smoke-" + UUID.randomUUID())) {
      consumer.subscribe(List.of(Topics.INVENTORY_COMMANDS));
      long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (received.size() < 40 && System.nanoTime() < deadline) {
        consumer.poll(Duration.ofMillis(500)).forEach(received::add);
      }
    }

    assertThat(received).hasSize(40);
    List<Long> hotVersions = new ArrayList<>();
    Set<Integer> hotPartitions = new HashSet<>();
    for (ConsumerRecord<String, byte[]> rec : received) {
      EventEnvelope env = codec.decode(rec.value());
      CommitInventory payload = codec.payload(env, CommitInventory.class);
      assertThat(payload.orderId().toString()).isEqualTo(rec.key());
      Header correlation = rec.headers().lastHeader(Headers.CORRELATION_ID);
      assertThat(new String(correlation.value(), StandardCharsets.UTF_8))
          .isEqualTo(env.correlationId().toString());
      if (rec.key().equals(hotOrder.toString())) {
        hotVersions.add(env.aggregateVersion());
        hotPartitions.add(rec.partition());
      }
    }
    assertThat(hotPartitions).as("one key, one partition").hasSize(1);
    assertThat(hotVersions).as("per-key order preserved").isSorted().hasSize(20);
  }
}
