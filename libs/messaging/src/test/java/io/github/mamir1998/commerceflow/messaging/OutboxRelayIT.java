package io.github.mamir1998.commerceflow.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.Headers;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.CommitInventory;
import io.github.mamir1998.commerceflow.contracts.events.OrderMessages;
import io.github.mamir1998.commerceflow.messaging.MessagingTestSupport.CrashAfterPublish;
import io.github.mamir1998.commerceflow.messaging.MessagingTestSupport.MutableClock;
import io.github.mamir1998.commerceflow.messaging.MessagingTestSupport.TestApp;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Outbox relay against real PostgreSQL and a real Kafka broker: ordering, concurrency, crash
 * recovery, broker outage and permanent failures.
 */
@SpringBootTest(classes = TestApp.class)
class OutboxRelayIT {

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url", MessagingTestSupport.POSTGRES::getJdbcUrl);
    r.add("spring.datasource.username", MessagingTestSupport.POSTGRES::getUsername);
    r.add("spring.datasource.password", MessagingTestSupport.POSTGRES::getPassword);
    r.add("spring.kafka.bootstrap-servers", MessagingTestSupport.KAFKA::getBootstrapServers);
  }

  @Autowired private OutboxRelay relay;
  @Autowired private OutboxWriter writer;
  @Autowired private OutboxStore store;
  @Autowired private MessagingConfiguration.OutboxBacklogGauges gauges;
  @Autowired private JdbcClient jdbc;
  @Autowired private TransactionTemplate tx;
  @Autowired private MutableClock clock;
  @Autowired private CrashAfterPublish crash;

  private String topic;

  @BeforeEach
  void setUp() throws Exception {
    jdbc.sql("DELETE FROM outbox_message").update();
    crash.disarm();
    // A fresh topic per test keeps assertions independent of other tests.
    topic = "relay-test-" + UUID.randomUUID();
    try (Admin admin =
        Admin.create(
            Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
                MessagingTestSupport.KAFKA.getBootstrapServers()))) {
      admin.createTopics(List.of(new NewTopic(topic, 3, (short) 1))).all().get();
    }
  }

  private UUID write(UUID aggregateId, long version) {
    UUID id = UUID.randomUUID();
    tx.executeWithoutResult(
        s ->
            writer.write(
                new OutboxMessage(
                    id,
                    "Order",
                    aggregateId,
                    version,
                    "CommitInventory",
                    1,
                    topic,
                    aggregateId.toString(),
                    new CommitInventory(aggregateId),
                    aggregateId,
                    Optional.empty(),
                    clock.instant())));
    return id;
  }

  /**
   * Regression (found by the load test): with a large backlog and statistics from an empty table,
   * the old claim query took 33.6 s (nested loop over the whole index per row) and the relay
   * stalled behind the 5 s statement timeout. The claim must stay fast and still return only the
   * head of each aggregate.
   */
  @Test
  void claimingFromALargeBacklogIsFastAndReturnsOnlyAggregateHeads() {
    jdbc.sql("ANALYZE outbox_message").update(); // statistics of an empty table, as in production
    jdbc.sql(
            """
            INSERT INTO outbox_message (id, aggregate_type, aggregate_id, aggregate_version,
                message_type, schema_version, topic, message_key, payload, correlation_id, status,
                attempts, next_attempt_at, created_at)
            SELECT gen_random_uuid(), 'Order', a.id, v, 'CommitInventory', 1, :topic, a.id::text,
                   '{}'::jsonb, a.id, 'PENDING', 0, :due, :due
            FROM (SELECT gen_random_uuid() AS id FROM generate_series(1, 4000)) a,
                 generate_series(1, 3) v
            """)
        .param("topic", topic)
        .param(
            "due",
            java.time.OffsetDateTime.ofInstant(
                clock.instant().minusSeconds(60), java.time.ZoneOffset.UTC))
        .update();

    long start = System.nanoTime();
    List<OutboxStore.ClaimedMessage> claimed =
        tx.execute(s -> store.claim(clock.instant(), clock.instant().plusSeconds(60), 100));
    java.time.Duration took = java.time.Duration.ofNanos(System.nanoTime() - start);

    assertThat(claimed).hasSize(100);
    assertThat(claimed).extracting(OutboxStore.ClaimedMessage::aggregateVersion).containsOnly(1L);
    assertThat(claimed).extracting(OutboxStore.ClaimedMessage::aggregateId).doesNotHaveDuplicates();
    assertThat(took)
        .as("claim from 12,000 pending rows")
        .isLessThan(java.time.Duration.ofSeconds(2));
  }

  private void drain() {
    for (int i = 0; i < 100 && relay.relayOnce() > 0; i++) {
      // keep relaying until nothing is due
    }
  }

  private List<ConsumerRecord<String, byte[]>> consumeAtLeast(int expected) {
    Properties c = new Properties();
    c.put(
        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, MessagingTestSupport.KAFKA.getBootstrapServers());
    c.put(ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID());
    c.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    c.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
    c.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
    List<ConsumerRecord<String, byte[]>> out = new ArrayList<>();
    try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(c)) {
      consumer.subscribe(List.of(topic));
      long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
      while (out.size() < expected && System.nanoTime() < deadline) {
        consumer.poll(Duration.ofMillis(300)).forEach(out::add);
      }
      // A short extra poll catches unexpected duplicates.
      consumer.poll(Duration.ofSeconds(1)).forEach(out::add);
    }
    return out;
  }

  private static Map<String, List<Long>> versionsByKey(
      List<ConsumerRecord<String, byte[]>> records) {
    EnvelopeCodec codec = new EnvelopeCodec();
    Map<String, List<Long>> byKey = new HashMap<>();
    for (ConsumerRecord<String, byte[]> r : records) {
      byKey
          .computeIfAbsent(r.key(), k -> new ArrayList<>())
          .add(codec.decode(r.value()).aggregateVersion());
    }
    return byKey;
  }

  private String status(UUID id) {
    return jdbc.sql("SELECT status FROM outbox_message WHERE id = :id")
        .param("id", id)
        .query(String.class)
        .single();
  }

  @Test
  void publishesEnvelopesWithHeadersInPerAggregateOrderAndMarksThemPublished() {
    List<UUID> aggregates = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    for (long v = 1; v <= 5; v++) {
      for (UUID a : aggregates) {
        write(a, v);
      }
    }

    drain();

    List<ConsumerRecord<String, byte[]>> records = consumeAtLeast(15);
    assertThat(records).hasSize(15);
    versionsByKey(records).values().forEach(v -> assertThat(v).containsExactly(1L, 2L, 3L, 4L, 5L));
    ConsumerRecord<String, byte[]> first = records.get(0);
    EventEnvelope env = new EnvelopeCodec().decode(first.value());
    assertThat(
            new String(
                first.headers().lastHeader(Headers.EVENT_ID).value(), StandardCharsets.UTF_8))
        .isEqualTo(env.eventId().toString());
    assertThat(env.producer()).isEqualTo("messaging-test");
    assertThat(store.backlog().pending()).isZero();
  }

  /** Two relays race over the same table: nothing lost, nothing duplicated, order kept per key. */
  @Test
  void twoConcurrentRelaysKeepPerAggregateOrderWithoutDuplicates() throws Exception {
    List<UUID> aggregates = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      aggregates.add(UUID.randomUUID());
    }
    for (long v = 1; v <= 8; v++) {
      for (UUID a : aggregates) {
        write(a, v);
      }
    }

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<?>> runners = new ArrayList<>();
      for (int r = 0; r < 2; r++) {
        runners.add(pool.submit(this::drain));
      }
      for (Future<?> f : runners) {
        f.get(60, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    drain();

    List<ConsumerRecord<String, byte[]>> records = consumeAtLeast(48);
    assertThat(records).hasSize(48);
    Map<String, List<Long>> byKey = versionsByKey(records);
    assertThat(byKey).hasSize(6);
    byKey.values().forEach(v -> assertThat(v).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L));
  }

  /**
   * Crash after the broker acked but before the row was marked: the message is published again with
   * the same event id once the lease expires. This duplicate is expected; consumers deduplicate.
   */
  @Test
  void crashAfterPublishBeforeMarkRepublishesWithTheSameEventId() {
    UUID aggregate = UUID.randomUUID();
    UUID id = write(aggregate, 1);
    crash.armOnce(id);

    relay.relayOnce();
    assertThat(status(id)).isEqualTo("PENDING");
    assertThat(relay.relayOnce()).as("still leased, not re-claimed yet").isZero();

    clock.advance(Duration.ofMinutes(2)); // lease expired
    drain();

    assertThat(status(id)).isEqualTo("PUBLISHED");
    List<ConsumerRecord<String, byte[]>> records = consumeAtLeast(2);
    assertThat(records).hasSize(2);
    EnvelopeCodec codec = new EnvelopeCodec();
    assertThat(records).extracting(r -> codec.decode(r.value()).eventId()).containsOnly(id);
  }

  /**
   * The broker is unreachable for several retry rounds, longer than any fixed attempt budget would
   * allow. Messages must stay PENDING (never FAILED) and drain once the broker is back.
   */
  @Test
  void brokerOutageKeepsMessagesPendingAndTheBacklogDrainsAfterRecovery() {
    UUID aggregate = UUID.randomUUID();
    List<UUID> ids = new ArrayList<>();
    for (long v = 1; v <= 3; v++) {
      ids.add(write(aggregate, v));
    }
    var docker = MessagingTestSupport.KAFKA.getDockerClient();
    String container = MessagingTestSupport.KAFKA.getContainerId();
    docker.pauseContainerCmd(container).exec();
    try {
      for (int round = 0; round < 4; round++) {
        relay.relayOnce();
        clock.advance(Duration.ofMinutes(5));
      }
      Integer attempts =
          jdbc.sql("SELECT attempts FROM outbox_message WHERE id = :id")
              .param("id", ids.get(0))
              .query(Integer.class)
              .single();
      assertThat(attempts).isGreaterThanOrEqualTo(4);
      ids.forEach(id -> assertThat(status(id)).isEqualTo("PENDING"));
      gauges.refresh();
      assertThat(gauges.current().pending()).isEqualTo(3);
    } finally {
      docker.unpauseContainerCmd(container).exec();
    }

    long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
    while (store.backlog().pending() > 0 && System.nanoTime() < deadline) {
      clock.advance(Duration.ofMinutes(5));
      drain();
    }

    ids.forEach(id -> assertThat(status(id)).isEqualTo("PUBLISHED"));
    Map<String, List<Long>> byKey = versionsByKey(consumeAtLeast(3));
    // Order is preserved; a message the broker had accepted just before the pause may appear twice.
    List<Long> versions = byKey.get(aggregate.toString());
    assertThat(new ArrayList<>(new java.util.LinkedHashSet<>(versions)))
        .containsExactly(1L, 2L, 3L);
    assertThat(versions).isSorted();
  }

  /** A message that can never be published fails permanently and blocks only its own aggregate. */
  @Test
  void permanentFailureBlocksOnlyItsAggregate() {
    UUID blocked = UUID.randomUUID();
    UUID healthy = UUID.randomUUID();
    UUID tooLarge = UUID.randomUUID();
    String huge = "x".repeat(EnvelopeCodec.MAX_MESSAGE_BYTES);
    tx.executeWithoutResult(
        s ->
            writer.write(
                new OutboxMessage(
                    tooLarge,
                    "Order",
                    blocked,
                    1,
                    "OrderFailed",
                    1,
                    topic,
                    blocked.toString(),
                    new OrderMessages.OrderFailed(blocked, "X"),
                    blocked,
                    Optional.empty(),
                    clock.instant())));
    jdbc.sql(
            "UPDATE outbox_message SET payload = jsonb_set(payload, '{reason}', to_jsonb(CAST(:huge AS text))) WHERE id = :id")
        .param("huge", huge)
        .param("id", tooLarge)
        .update();
    UUID behind = write(blocked, 2);
    UUID other = write(healthy, 1);

    drain();
    clock.advance(Duration.ofMinutes(10));
    drain();

    assertThat(status(tooLarge)).isEqualTo("FAILED");
    assertThat(status(behind)).as("must not overtake the failed message").isEqualTo("PENDING");
    assertThat(status(other)).isEqualTo("PUBLISHED");
    gauges.refresh();
    assertThat(gauges.current().failed()).isEqualTo(1);
    assertThat(
            Collections.frequency(
                versionsByKey(consumeAtLeast(1)).keySet().stream().toList(), healthy.toString()))
        .isEqualTo(1);
  }

  @Test
  void backoffGrowsAndIsCapped() {
    Duration first = relay.backoff(1);
    Duration later = relay.backoff(30);
    assertThat(first).isBetween(Duration.ofMillis(50), Duration.ofMillis(100));
    assertThat(later)
        .isLessThanOrEqualTo(Duration.ofSeconds(30))
        .isGreaterThanOrEqualTo(Duration.ofSeconds(15));
  }
}
