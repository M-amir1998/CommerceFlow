package io.github.mamir1998.commerceflow.notification.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.OrderMessages.OrderConfirmed;
import io.github.mamir1998.commerceflow.contracts.events.Topics;
import io.github.mamir1998.commerceflow.notification.support.PostgresIntegrationTest;
import java.nio.charset.StandardCharsets;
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
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/** The worker on a real broker: a duplicated fact yields one delivery; poison goes to the DLQ. */
class NotificationMessagingIT extends PostgresIntegrationTest {

  static final KafkaContainer KAFKA =
      new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));

  static {
    KAFKA.start();
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    r.add("commerceflow.notifications.consumer-enabled", () -> "true");
    r.add("commerceflow.notifications.consumer-group", () -> "notify-it-" + UUID.randomUUID());
    r.add("commerceflow.notifications.delivery-enabled", () -> "true");
    r.add("commerceflow.notifications.delivery-interval", () -> "PT0.2S");
  }

  @BeforeAll
  static void topics() throws Exception {
    try (Admin admin =
        Admin.create(
            Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
      admin
          .createTopics(
              List.of(
                  new NewTopic(Topics.ORDER_EVENTS, 3, (short) 1),
                  new NewTopic(Topics.ORDER_EVENTS + Topics.DLQ_SUFFIX, 1, (short) 1)))
          .all()
          .get();
    }
  }

  @Test
  void duplicatedFactIsDeliveredOnceAndPoisonIsDeadLettered() throws Exception {
    reset();
    EnvelopeCodec codec = new EnvelopeCodec();
    UUID orderId = UUID.randomUUID();
    EventEnvelope confirmed =
        codec.wrap(
            new OrderConfirmed(orderId, "frank", 2598, "EUR"),
            "order-service",
            "Order",
            orderId,
            7,
            orderId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            clock.instant());

    Properties p = new Properties();
    p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
    p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
    String poisonKey = "poison-" + UUID.randomUUID();
    try (KafkaProducer<String, byte[]> producer = new KafkaProducer<>(p)) {
      byte[] bytes = codec.encode(confirmed);
      producer.send(new ProducerRecord<>(Topics.ORDER_EVENTS, orderId.toString(), bytes)).get();
      producer.send(new ProducerRecord<>(Topics.ORDER_EVENTS, orderId.toString(), bytes)).get();
      producer
          .send(
              new ProducerRecord<>(
                  Topics.ORDER_EVENTS, poisonKey, "{not json".getBytes(StandardCharsets.UTF_8)))
          .get();
    }

    await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> sink.delivered().size() == 1 && sent(orderId) == 1);
    // Give a redelivered duplicate time to show up if deduplication were broken.
    Thread.sleep(1500);
    assertThat(sink.delivered()).hasSize(1);

    List<ConsumerRecord<String, byte[]>> dead = new ArrayList<>();
    Properties c = new Properties();
    c.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    c.put(ConsumerConfig.GROUP_ID_CONFIG, "reader-" + UUID.randomUUID());
    c.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    c.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
    c.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
    try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(c)) {
      consumer.subscribe(List.of(Topics.ORDER_EVENTS + Topics.DLQ_SUFFIX));
      long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (dead.isEmpty() && System.nanoTime() < deadline) {
        consumer.poll(Duration.ofMillis(300)).forEach(dead::add);
      }
    }
    assertThat(dead).extracting(ConsumerRecord::key).containsExactly(poisonKey);
  }

  private long sent(UUID orderId) {
    return jdbc.sql("SELECT count(*) FROM notification WHERE order_id = :o AND status = 'SENT'")
        .param("o", orderId)
        .query(Long.class)
        .single();
  }
}
