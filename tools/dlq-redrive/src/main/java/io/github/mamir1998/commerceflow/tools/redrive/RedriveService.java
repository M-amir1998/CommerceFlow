package io.github.mamir1998.commerceflow.tools.redrive;

import io.github.mamir1998.commerceflow.contracts.events.Headers;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;

/**
 * Lists and redrives dead-lettered messages.
 *
 * <p>Rules that keep a redrive safe:
 *
 * <ul>
 *   <li>Only {@code <topic>.dlq} topics, and only back to {@code <topic>}, which must also be the
 *       record's recorded original topic. A record is never sent anywhere else.
 *   <li>Explicit selection by partition and offset. There is no "redrive everything".
 *   <li>A dry run by default. Nothing is produced or audited without {@code apply}.
 *   <li>A record already redriven (per the audit log) is refused, so a mistaken repeat cannot flood
 *       consumers. Consumers deduplicate by event id anyway (inbox).
 *   <li>The record is sent unchanged (key, value, contract headers). Spring Kafka's {@code
 *       kafka_dlt-*} diagnostic headers are removed, and {@code cf-redrive-*} headers record who
 *       redrove it, when and from where.
 *   <li>Payloads are never printed or written to the audit log: only their size and the event id.
 * </ul>
 */
public class RedriveService {

  static final String DLQ_SUFFIX = ".dlq";
  static final String ORIGINAL_TOPIC_HEADER = "kafka_dlt-original-topic";
  static final String EXCEPTION_HEADER = "kafka_dlt-exception-fqcn";
  static final String REDRIVE_BY = "cf-redrive-by";
  static final String REDRIVE_AT = "cf-redrive-at";
  static final String REDRIVE_SOURCE = "cf-redrive-source";
  private static final Pattern OPERATOR = Pattern.compile("[A-Za-z0-9._@-]{2,64}");

  private final String bootstrap;
  private final AuditLog audit;
  private final Clock clock;

  public RedriveService(String bootstrap, AuditLog audit, Clock clock) {
    this.bootstrap = bootstrap;
    this.audit = audit;
    this.clock = clock;
  }

  /** Position of one record in a DLQ topic. */
  public record Coordinate(int partition, long offset) {
    static Coordinate parse(String text) {
      String[] parts = text.split(":");
      if (parts.length != 2) {
        throw new IllegalArgumentException("expected partition:offset, got " + text);
      }
      return new Coordinate(Integer.parseInt(parts[0]), Long.parseLong(parts[1]));
    }

    @Override
    public String toString() {
      return partition + ":" + offset;
    }
  }

  /** What an operator sees about a dead-lettered record (no payload). */
  public record DeadLetter(
      Coordinate at,
      String key,
      String originalTopic,
      String eventId,
      String eventType,
      String exception,
      int valueBytes,
      Instant timestamp,
      boolean alreadyRedriven) {}

  public record Outcome(Coordinate at, String result) {}

  public List<DeadLetter> list(String dlqTopic, int max) {
    requireDlq(dlqTopic);
    List<DeadLetter> found = new ArrayList<>();
    Set<String> done = audit.redrivenSources();
    try (KafkaConsumer<byte[], byte[]> consumer = consumer()) {
      List<TopicPartition> partitions = partitions(consumer, dlqTopic);
      consumer.assign(partitions);
      consumer.seekToBeginning(partitions);
      Map<TopicPartition, Long> end = consumer.endOffsets(partitions);
      while (found.size() < max && !caughtUp(consumer, end)) {
        for (ConsumerRecord<byte[], byte[]> r : consumer.poll(Duration.ofMillis(500))) {
          if (found.size() < max) {
            found.add(view(r, done.contains(source(dlqTopic, r))));
          }
        }
      }
    }
    found.sort(
        Comparator.comparingInt((DeadLetter d) -> d.at().partition())
            .thenComparingLong(d -> d.at().offset()));
    return found;
  }

  /**
   * @param apply false for a dry run: reports what would happen, produces and audits nothing
   */
  public List<Outcome> redrive(
      String dlqTopic, List<Coordinate> selection, String operator, String reason, boolean apply) {
    requireDlq(dlqTopic);
    if (selection.isEmpty()) {
      throw new IllegalArgumentException("select at least one record (partition:offset)");
    }
    if (!OPERATOR.matcher(operator).matches()) {
      throw new IllegalArgumentException("operator must be 2-64 characters [A-Za-z0-9._@-]");
    }
    if (reason == null || reason.isBlank() || reason.length() > 200) {
      throw new IllegalArgumentException("a reason of 1-200 characters is required");
    }
    String target = dlqTopic.substring(0, dlqTopic.length() - DLQ_SUFFIX.length());
    Set<String> done = audit.redrivenSources();
    List<Outcome> outcomes = new ArrayList<>();
    try (KafkaConsumer<byte[], byte[]> consumer = consumer();
        KafkaProducer<byte[], byte[]> producer = apply ? producer() : null) {
      for (Coordinate c : selection) {
        ConsumerRecord<byte[], byte[]> r = read(consumer, dlqTopic, c);
        if (r == null) {
          outcomes.add(new Outcome(c, "NOT_FOUND"));
          continue;
        }
        String original = header(r, ORIGINAL_TOPIC_HEADER);
        if (!target.equals(original)) {
          outcomes.add(new Outcome(c, "REFUSED_ORIGINAL_TOPIC_" + original));
          continue;
        }
        if (done.contains(source(dlqTopic, r))) {
          outcomes.add(new Outcome(c, "REFUSED_ALREADY_REDRIVEN"));
          continue;
        }
        if (!apply) {
          outcomes.add(new Outcome(c, "WOULD_REDRIVE_TO_" + target));
          continue;
        }
        Instant now = clock.instant();
        ProducerRecord<byte[], byte[]> out = new ProducerRecord<>(target, r.key(), r.value());
        for (Header h : r.headers()) {
          if (!h.key().startsWith("kafka_dlt-")) {
            out.headers().add(h.key(), h.value());
          }
        }
        out.headers().add(REDRIVE_BY, operator.getBytes(StandardCharsets.UTF_8));
        out.headers().add(REDRIVE_AT, now.toString().getBytes(StandardCharsets.UTF_8));
        out.headers().add(REDRIVE_SOURCE, source(dlqTopic, r).getBytes(StandardCharsets.UTF_8));
        try {
          producer.send(out).get();
        } catch (Exception e) {
          outcomes.add(new Outcome(c, "FAILED_" + e.getClass().getSimpleName()));
          continue;
        }
        // Audited only after the broker acknowledged the record.
        audit.append(
            new AuditLog.Entry(
                now,
                operator,
                reason,
                source(dlqTopic, r),
                target,
                header(r, Headers.EVENT_ID),
                header(r, Headers.EVENT_TYPE),
                r.value() == null ? 0 : r.value().length));
        outcomes.add(new Outcome(c, "REDRIVEN_TO_" + target));
      }
    }
    return outcomes;
  }

  private static void requireDlq(String topic) {
    if (topic == null || !topic.endsWith(DLQ_SUFFIX) || topic.length() <= DLQ_SUFFIX.length()) {
      throw new IllegalArgumentException(
          "only dead-letter topics (*.dlq) can be listed or redriven");
    }
  }

  private static String source(String dlqTopic, ConsumerRecord<?, ?> r) {
    return dlqTopic + "/" + r.partition() + "/" + r.offset();
  }

  private ConsumerRecord<byte[], byte[]> read(
      KafkaConsumer<byte[], byte[]> consumer, String topic, Coordinate c) {
    TopicPartition tp = new TopicPartition(topic, c.partition());
    consumer.assign(List.of(tp));
    consumer.seek(tp, c.offset());
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      for (ConsumerRecord<byte[], byte[]> r : consumer.poll(Duration.ofMillis(500))) {
        if (r.offset() == c.offset()) {
          return r;
        }
        if (r.offset() > c.offset()) {
          return null;
        }
      }
      if (consumer.position(tp) >= consumer.endOffsets(List.of(tp)).get(tp)) {
        return null;
      }
    }
    return null;
  }

  private static DeadLetter view(ConsumerRecord<byte[], byte[]> r, boolean redriven) {
    return new DeadLetter(
        new Coordinate(r.partition(), r.offset()),
        r.key() == null ? null : new String(r.key(), StandardCharsets.UTF_8),
        header(r, ORIGINAL_TOPIC_HEADER),
        header(r, Headers.EVENT_ID),
        header(r, Headers.EVENT_TYPE),
        header(r, EXCEPTION_HEADER),
        r.value() == null ? 0 : r.value().length,
        Instant.ofEpochMilli(r.timestamp()),
        redriven);
  }

  static String header(ConsumerRecord<?, ?> r, String name) {
    Header h = r.headers().lastHeader(name);
    return h == null || h.value() == null ? null : new String(h.value(), StandardCharsets.UTF_8);
  }

  private static boolean caughtUp(
      KafkaConsumer<byte[], byte[]> consumer, Map<TopicPartition, Long> end) {
    for (Map.Entry<TopicPartition, Long> e : end.entrySet()) {
      if (consumer.position(e.getKey()) < e.getValue()) {
        return false;
      }
    }
    return true;
  }

  private static List<TopicPartition> partitions(
      KafkaConsumer<byte[], byte[]> consumer, String topic) {
    var info = consumer.partitionsFor(topic, Duration.ofSeconds(10));
    if (info == null || info.isEmpty()) {
      throw new IllegalArgumentException("topic not found: " + topic);
    }
    return info.stream().map(p -> new TopicPartition(topic, p.partition())).toList();
  }

  private KafkaConsumer<byte[], byte[]> consumer() {
    Properties p = new Properties();
    p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
    // Manual assignment, no group and no commits: reading a DLQ never moves anyone's offsets.
    p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
    p.put(ConsumerConfig.CLIENT_ID_CONFIG, "dlq-redrive-" + UUID.randomUUID());
    p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
    p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
    p.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
    return new KafkaConsumer<>(p);
  }

  private KafkaProducer<byte[], byte[]> producer() {
    Properties p = new Properties();
    p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
    p.put(ProducerConfig.ACKS_CONFIG, "all");
    p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
    p.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "15000");
    p.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, "5000");
    p.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "5000");
    p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
    p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
    return new KafkaProducer<>(p);
  }
}
