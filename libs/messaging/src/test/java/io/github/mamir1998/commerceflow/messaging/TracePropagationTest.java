package io.github.mamir1998.commerceflow.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.Test;

/** Trace context across the outbox, with the real OpenTelemetry bridge the services use. */
class TracePropagationTest {

  private final OpenTelemetrySdk otel =
      OpenTelemetrySdk.builder()
          .setTracerProvider(SdkTracerProvider.builder().build())
          .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
          .build();
  private final OtelTracer tracer =
      new OtelTracer(otel.getTracer("test"), new OtelCurrentTraceContext(), event -> {});
  private final TracePropagation tracing =
      new TracePropagation.Micrometer(
          tracer, new OtelPropagator(otel.getPropagators(), otel.getTracer("test")));

  @Test
  void theRelaySpanContinuesTheTraceOfTheWritingTransaction() {
    Span request = tracer.nextSpan().name("POST /api/v1/orders").start();
    String stored;
    try (var scope = tracer.withSpan(request)) {
      stored = tracing.currentTraceparent().orElseThrow();
    } finally {
      request.end();
    }
    assertThat(TracePropagation.isValid(stored)).isTrue();
    assertThat(stored).contains(request.context().traceId()).contains(request.context().spanId());

    // Later, on the relay thread, with no current span:
    assertThat(tracer.currentSpan()).isNull();
    String[] seen =
        tracing.inParent(
            stored,
            "outbox publish OrderPlaced",
            () ->
                new String[] {
                  tracer.currentSpan().context().traceId(),
                  tracer.currentSpan().context().parentId()
                });
    assertThat(seen[0]).as("same trace").isEqualTo(request.context().traceId());
    assertThat(seen[1]).as("child of the request span").isEqualTo(request.context().spanId());
    assertThat(tracer.currentSpan()).as("scope closed").isNull();
  }

  @Test
  void withoutAValidParentTheActionRunsWithoutInventingOne() {
    assertThat(tracing.currentTraceparent()).isEmpty();
    for (String bad :
        new String[] {
          null,
          "",
          "garbage",
          "01-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01", // unknown version
          "00-00000000000000000000000000000000-b7ad6b7169203331-01", // zero trace id
          "00-0af7651916cd43dd8448eb211c80319c-0000000000000000-01", // zero span id
          "00-0AF7651916CD43DD8448EB211C80319C-b7ad6b7169203331-01", // upper case
          "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01;baggage=x"
        }) {
      assertThat(TracePropagation.isValid(bad)).as(String.valueOf(bad)).isFalse();
      assertThat(tracing.inParent(bad, "publish", () -> tracer.currentSpan())).isNull();
    }
    assertThat(TracePropagation.isValid("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"))
        .isTrue();
  }

  @Test
  void noTracingMeansNoContext() {
    assertThat(TracePropagation.NONE.currentTraceparent()).isEmpty();
    assertThat(TracePropagation.NONE.inParent("x", "y", () -> 42)).isEqualTo(42);
  }
}
