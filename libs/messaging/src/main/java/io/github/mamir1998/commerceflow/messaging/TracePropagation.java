package io.github.mamir1998.commerceflow.messaging;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Carries W3C trace context across the outbox. The writer stores the {@code traceparent} of the
 * business transaction with the row; the relay, which runs later on a scheduler thread, publishes
 * inside a span whose parent is that context. Kafka producer and consumer observations then carry
 * it on to the next service, so one checkout is one trace across all services.
 *
 * <p>Only the {@code traceparent} value is stored, after validation against the W3C format (version
 * 00, non-zero ids). Baggage and {@code tracestate} are never stored or forwarded.
 */
public interface TracePropagation {

  /** Version 00, 32 hex trace id, 16 hex span id, 2 hex flags; all-zero ids are invalid. */
  Pattern TRACEPARENT =
      Pattern.compile("^00-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}$");

  static boolean isValid(String traceparent) {
    return traceparent != null && TRACEPARENT.matcher(traceparent).matches();
  }

  /** The current span's {@code traceparent}, if there is a current span. */
  Optional<String> currentTraceparent();

  /**
   * Runs {@code action} inside a new span that continues {@code traceparent}. Without a valid
   * parent, the action runs as is (a later observation starts a new trace).
   */
  <T> T inParent(String traceparent, String spanName, Supplier<T> action);

  /** No tracing on the classpath or configured. */
  TracePropagation NONE =
      new TracePropagation() {
        @Override
        public Optional<String> currentTraceparent() {
          return Optional.empty();
        }

        @Override
        public <T> T inParent(String traceparent, String spanName, Supplier<T> action) {
          return action.get();
        }
      };

  /** Micrometer Tracing (OpenTelemetry bridge in the services). */
  final class Micrometer implements TracePropagation {

    private static final String HEADER = "traceparent";
    private final Tracer tracer;
    private final Propagator propagator;

    public Micrometer(Tracer tracer, Propagator propagator) {
      this.tracer = tracer;
      this.propagator = propagator;
    }

    @Override
    public Optional<String> currentTraceparent() {
      Span span = tracer.currentSpan();
      if (span == null) {
        return Optional.empty();
      }
      Map<String, String> carrier = new HashMap<>();
      propagator.inject(span.context(), carrier, Map::put);
      return Optional.ofNullable(carrier.get(HEADER)).filter(TracePropagation::isValid);
    }

    @Override
    public <T> T inParent(String traceparent, String spanName, Supplier<T> action) {
      if (!isValid(traceparent)) {
        return action.get();
      }
      Span span =
          propagator
              .extract(Map.of(HEADER, traceparent), (Map<String, String> c, String k) -> c.get(k))
              .name(spanName)
              .start();
      try (Tracer.SpanInScope scope = tracer.withSpan(span)) {
        return action.get();
      } catch (RuntimeException e) {
        span.error(e);
        throw e;
      } finally {
        span.end();
      }
    }
  }
}
