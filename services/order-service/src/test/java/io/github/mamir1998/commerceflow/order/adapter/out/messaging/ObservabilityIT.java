package io.github.mamir1998.commerceflow.order.adapter.out.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.contracts.events.Topics;
import io.github.mamir1998.commerceflow.messaging.OutboxRelay;
import io.github.mamir1998.commerceflow.messaging.TracePropagation;
import io.github.mamir1998.commerceflow.order.adapter.out.persistence.SagaBacklogMetrics;
import io.github.mamir1998.commerceflow.order.application.OrderService;
import io.github.mamir1998.commerceflow.order.application.Requester;
import io.github.mamir1998.commerceflow.order.domain.IdempotencyKey;
import io.github.mamir1998.commerceflow.order.domain.Order;
import io.github.mamir1998.commerceflow.order.domain.OrderRequest;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import io.github.mamir1998.commerceflow.order.support.PostgresIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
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
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real tracing (OpenTelemetry bridge, no exporter) and a real broker: the trace of the request that
 * placed an order is stored with its outbox row and continues in the Kafka record the relay
 * publishes later, on another thread. Also checks the saga backlog gauges.
 */
@AutoConfigureTracing
class ObservabilityIT extends PostgresIntegrationTest {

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
  @Autowired private Tracer tracer;
  @Autowired private TracePropagation propagation;
  @Autowired private MeterRegistry meters;
  @Autowired private SagaBacklogMetrics backlog;

  @Test
  void theTraceOfThePlacingRequestContinuesInThePublishedRecord() {
    resetDatabase();
    catalog.put("MUG-1", 1299, true);

    Span request = tracer.nextSpan().name("POST /api/v1/orders").start();
    Order order;
    try (Tracer.SpanInScope scope = tracer.withSpan(request)) {
      assertThat(propagation).isInstanceOf(TracePropagation.Micrometer.class);
      assertThat(propagation.currentTraceparent()).as("inside the request span").isPresent();
      order =
          orders
              .place(
                  new Requester("alice", false),
                  new IdempotencyKey("trace-key-1"),
                  OrderRequest.normalize(List.of(new OrderRequest.Item(Sku.of("MUG-1"), 1))))
              .order();
    } finally {
      request.end();
    }
    String traceId = request.context().traceId();

    String stored =
        jdbc.sql(
                "SELECT trace_parent FROM outbox_message"
                    + " WHERE aggregate_id = :id AND message_type = 'OrderPlaced'")
            .param("id", order.id())
            .query(String.class)
            .single();
    assertThat(stored).startsWith("00-" + traceId + "-");

    // The relay runs on this test thread with no current span, like the scheduler would.
    assertThat(tracer.currentSpan()).isNull();
    relay.relayOnce();

    ConsumerRecord<String, byte[]> record = consumeOne(order.id().toString());
    Header traceparent = record.headers().lastHeader("traceparent");
    assertThat(traceparent).as("producer observation adds the W3C header").isNotNull();
    String published = new String(traceparent.value(), StandardCharsets.UTF_8);
    assertThat(published).as("same trace as the request").startsWith("00-" + traceId + "-");
    assertThat(record.headers().lastHeader("baggage")).as("no baggage").isNull();
  }

  @Test
  void sagaBacklogGaugesCountRunningOrders() {
    resetDatabase();
    catalog.put("MUG-1", 1299, true);
    orders.place(
        new Requester("bob", false),
        new IdempotencyKey("gauge-key-1"),
        OrderRequest.normalize(List.of(new OrderRequest.Item(Sku.of("MUG-1"), 1))));

    backlog.refresh();
    double running = meters.find("saga.active").gauges().stream().mapToDouble(g -> g.value()).sum();
    assertThat(running).isEqualTo(1);
    assertThat(meters.get("saga.oldest.active.age.seconds").gauge().value())
        .isGreaterThanOrEqualTo(0);
    assertThat(meters.get("orders.manual.review").gauge().value()).isZero();
    // One series per state: a fixed, small label set.
    assertThat(meters.find("saga.active").gauges()).hasSize(6);

    // A stuck order whose saga keeps re-sending (each re-send touches updated_at) must still age.
    jdbc.sql(
            "UPDATE customer_order SET created_at = now() - interval '10 minutes',"
                + " updated_at = now()")
        .update();
    backlog.refresh();
    assertThat(meters.get("saga.oldest.active.age.seconds").gauge().value())
        .isGreaterThanOrEqualTo(600);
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
