package br.com.fiap.execution.adapter.in;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;

@DisplayName("EventTracing — continuidade do trace entre serviços")
class EventTracingTest {

  private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
  private static final String PARENT = "00-" + TRACE_ID + "-00f067aa0ba902b7-01";
  private static final String EVENT = """
      {"eventId":"e1","type":"parts.reserved","sagaId":"s1","workOrderId":"w1","data":{"email":"a@b.c"}}
      """;

  private final InMemorySpanExporter exporter = InMemorySpanExporter.create();
  private final OpenTelemetrySdk sdk = OpenTelemetrySdk.builder().setTracerProvider(
      SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()).build();
  private final EventTracing tracing = new EventTracing(sdk);
  private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

  @BeforeEach
  void openMetrics() {
    Metrics.addRegistry(metrics);
  }

  @AfterEach
  void close() {
    Metrics.removeRegistry(metrics);
    sdk.close();
  }

  @Test
  @DisplayName("o consumo é filho do traceparent recebido e repassa o próprio span")
  void continuesReceivedTrace() {
    var span = tracing.startConsumer(EVENT, PARENT);
    String next = EventTracing.traceparent(span, PARENT);
    tracing.end(span, EVENT, null);

    var exported = exporter.getFinishedSpanItems().getFirst();
    assertEquals("process parts.reserved", exported.getName());
    assertEquals(SpanKind.CONSUMER, exported.getKind());
    assertEquals(TRACE_ID, exported.getTraceId());
    assertEquals("00f067aa0ba902b7", exported.getParentSpanId());
    assertEquals("s1", exported.getAttributes().get(AttributeKey.stringKey("saga.id")));
    assertEquals("w1", exported.getAttributes().get(AttributeKey.stringKey("work_order.id")));
    assertEquals("00-" + TRACE_ID + "-" + exported.getSpanId() + "-01", next);
    assertEquals(1, consumed("parts.reserved", "success"));
  }

  @Test
  @DisplayName("mensagem inválida e sem traceparent abre um trace novo e registra a falha")
  void startsNewTraceForInvalidMessage() {
    var span = tracing.startConsumer("not json", null);
    tracing.end(span, "not json", new IllegalArgumentException("detalhe que não vai para o span"));

    var exported = exporter.getFinishedSpanItems().getFirst();
    assertEquals("process unknown", exported.getName());
    assertNotEquals(TRACE_ID, exported.getTraceId());
    assertEquals(StatusCode.ERROR, exported.getStatus().getStatusCode());
    assertEquals("IllegalArgumentException", exported.getStatus().getDescription());
    assertEquals(1, consumed("unknown", "failure"));
  }

  @Test
  @DisplayName("com o tracing desligado preserva o traceparent recebido")
  void keepsReceivedValueWhenDisabled() {
    var disabled = new EventTracing(OpenTelemetry.noop());

    assertEquals("trace", EventTracing.traceparent(disabled.startConsumer("", "trace"), "trace"));
  }

  private double consumed(String type, String outcome) {
    return metrics.get("workshop.events.consumed").tag("type", type).tag("outcome", outcome).counter().count();
  }
}
