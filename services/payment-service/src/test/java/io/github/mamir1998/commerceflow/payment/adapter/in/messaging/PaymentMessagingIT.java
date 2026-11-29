package io.github.mamir1998.commerceflow.payment.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.AuthorizePayment;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentAuthorized;
import io.github.mamir1998.commerceflow.contracts.events.Topics;
import io.github.mamir1998.commerceflow.payment.support.PostgresIntegrationTest;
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

/** The payment messaging loop on a real broker: command in, simulated charge, fact out. */
class PaymentMessagingIT extends PostgresIntegrationTest {

  static final KafkaContainer KAFKA =
      new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));

  static {
    KAFKA.start();
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    r.add("commerceflow.payments.consumer-enabled", () -> "true");
    r.add("commerceflow.payments.consumer-group", () -> "payment-it-" + UUID.randomUUID());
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
                  new NewTopic(Topics.PAYMENT_COMMANDS, 3, (short) 1),
                  new NewTopic(Topics.PAYMENT_EVENTS, 3, (short) 1),
                  new NewTopic(Topics.PAYMENT_COMMANDS + Topics.DLQ_SUFFIX, 1, (short) 1)))
          .all()
          .get();
    }
  }

  @Test
  void authorizeCommandIsChargedOnceAndAnsweredOnPaymentEvents() throws Exception {
    resetDatabase();
    EnvelopeCodec codec = new EnvelopeCodec();
    UUID orderId = UUID.randomUUID();
    UUID operationId = UUID.randomUUID();
    EventEnvelope cmd =
        codec.wrap(
            new AuthorizePayment(orderId, operationId, 2598, "EUR"),
            "order-service",
            "Order",
            orderId,
            1,
            orderId,
            null,
            UUID.randomUUID(),
            clock.instant());

    Properties p = new Properties();
    p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
    p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
    try (KafkaProducer<String, byte[]> producer = new KafkaProducer<>(p)) {
      byte[] bytes = codec.encode(cmd);
      producer.send(new ProducerRecord<>(Topics.PAYMENT_COMMANDS, orderId.toString(), bytes)).get();
      producer.send(new ProducerRecord<>(Topics.PAYMENT_COMMANDS, orderId.toString(), bytes)).get();
    }

    List<ConsumerRecord<String, byte[]>> replies = new ArrayList<>();
    Properties c = new Properties();
    c.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    c.put(ConsumerConfig.GROUP_ID_CONFIG, "reader-" + UUID.randomUUID());
    c.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    c.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
    c.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
    try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(c)) {
      consumer.subscribe(List.of(Topics.PAYMENT_EVENTS));
      long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (replies.isEmpty() && System.nanoTime() < deadline) {
        consumer.poll(Duration.ofMillis(300)).forEach(replies::add);
      }
      consumer.poll(Duration.ofSeconds(2)).forEach(replies::add);
    }

    assertThat(replies).as("duplicate delivery answered once").hasSize(1);
    EventEnvelope reply = codec.decode(replies.get(0).value());
    assertThat(codec.payload(reply, PaymentAuthorized.class).operationId()).isEqualTo(operationId);
    assertThat(reply.causationId()).isEqualTo(cmd.eventId());
    assertThat(
            jdbc.sql("SELECT count(*) FROM sim_provider_operation WHERE operation_id = :id")
                .param("id", operationId)
                .query(Long.class)
                .single())
        .isEqualTo(1);
  }
}
