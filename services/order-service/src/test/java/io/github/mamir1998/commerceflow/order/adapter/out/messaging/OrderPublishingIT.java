package io.github.mamir1998.commerceflow.order.adapter.out.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.OrderMessages.OrderPlaced;
import io.github.mamir1998.commerceflow.contracts.events.Topics;
import io.github.mamir1998.commerceflow.messaging.OutboxRelay;
import io.github.mamir1998.commerceflow.order.application.OrderService;
import io.github.mamir1998.commerceflow.order.application.Requester;
import io.github.mamir1998.commerceflow.order.domain.IdempotencyKey;
import io.github.mamir1998.commerceflow.order.domain.Order;
import io.github.mamir1998.commerceflow.order.domain.OrderRequest;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import io.github.mamir1998.commerceflow.order.support.PostgresIntegrationTest;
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
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * End to end inside the order service: placing an order writes an outbox row in the same
 * transaction, and the relay publishes it to {@code order.events} as a contract {@code OrderPlaced}
 * v1 envelope on a real broker.
 */
class OrderPublishingIT extends PostgresIntegrationTest {

  static final KafkaContainer KAFKA =
      new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));

  static {
    KAFKA.start();
  }

  @DynamicPropertySource
  static void kafka(DynamicPropertyRegistry r) {
    r.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
  }

  @BeforeAll
  static void topics() throws Exception {
    try (Admin admin =
        Admin.create(
            Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
      admin.createTopics(List.of(new NewTopic(Topics.ORDER_EVENTS, 3, (short) 1))).all().get();
    }
  }

  @Autowired private OrderService orders;
  @Autowired private OutboxRelay relay;

  @Test
  void placedOrderIsPublishedAsContractEnvelopeKeyedByOrderId() {
    resetDatabase();
    catalog.put("MUG-1", 1299, true);
    Order order =
        orders
            .place(
                new Requester("alice", false),
                new IdempotencyKey("publish-key-1"),
                OrderRequest.normalize(List.of(new OrderRequest.Item(Sku.of("MUG-1"), 2))))
            .order();

    // OrderPlaced and the first saga command (ReserveInventory, on another topic).
    assertThat(relay.relayOnce()).isEqualTo(1);
    relay.relayOnce();

    EnvelopeCodec codec = new EnvelopeCodec();
    ConsumerRecord<String, byte[]> record = consumeOne(order.id().toString());
    EventEnvelope envelope = codec.decode(record.value());
    OrderPlaced placed = codec.payload(envelope, OrderPlaced.class);

    assertThat(envelope.eventType()).isEqualTo("OrderPlaced");
    assertThat(envelope.producer()).isEqualTo("order-service");
    assertThat(envelope.correlationId()).isEqualTo(order.id());
    assertThat(placed.orderId()).isEqualTo(order.id());
    assertThat(placed.totalMinor()).isEqualTo(2598);
    assertThat(new String(record.value())).doesNotContain("alice");
    assertThat(
            jdbc.sql(
                    "SELECT status FROM outbox_message WHERE aggregate_id = :id AND message_type = 'OrderPlaced'")
                .param("id", order.id())
                .query(String.class)
                .single())
        .isEqualTo("PUBLISHED");
  }

  private static ConsumerRecord<String, byte[]> consumeOne(String key) {
    Properties c = new Properties();
    c.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    c.put(ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID());
    c.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    c.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
    c.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
    List<ConsumerRecord<String, byte[]>> found = new ArrayList<>();
    try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(c)) {
      consumer.subscribe(List.of(Topics.ORDER_EVENTS));
      long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
      while (found.isEmpty() && System.nanoTime() < deadline) {
        consumer
            .poll(Duration.ofMillis(300))
            .forEach(
                r -> {
                  if (key.equals(r.key())) {
                    found.add(r);
                  }
                });
      }
    }
    assertThat(found).as("OrderPlaced for %s", key).hasSize(1);
    return found.get(0);
  }
}
