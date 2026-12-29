package br.com.fiap.execution.adapter.in;

import java.util.List;

import jakarta.enterprise.context.ApplicationScoped;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;

import io.micrometer.core.instrument.Metrics;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;

/** O SQS não propaga trace: o {@code traceparent} chega como atributo e cada consumo vira um span filho dele. */
@ApplicationScoped
public class EventTracing {

  private static final String TRACEPARENT = "traceparent";
  private static final TextMapGetter<String> TRACEPARENT_GETTER = new TextMapGetter<>() {
    @Override
    public Iterable<String> keys(String carrier) {
      return List.of(TRACEPARENT);
    }

    @Override
    public String get(String carrier, String key) {
      return TRACEPARENT.equals(key) ? carrier : null;
    }
  };

  private final OpenTelemetry openTelemetry;
  private final ObjectMapper mapper = new ObjectMapper();

  public EventTracing(OpenTelemetry openTelemetry) {
    this.openTelemetry = openTelemetry;
  }

  /** Só identificadores vão para o span; o corpo pode ter dados do cliente. */
  public Span startConsumer(String body, String traceparent) {
    JsonNode event = parse(body);
    String type = event.path("type").asText("unknown");
    var span = openTelemetry.getTracer("oficina.events").spanBuilder("process " + type)
        .setSpanKind(SpanKind.CONSUMER)
        .setParent(W3CTraceContextPropagator.getInstance()
            .extract(Context.root(), traceparent, TRACEPARENT_GETTER))
        .setAttribute("messaging.system", "aws_sqs")
        .setAttribute("messaging.operation.type", "process")
        .setAttribute("event.type", type);
    copy(event, "eventId", span, "messaging.message.id");
    copy(event, "sagaId", span, "saga.id");
    copy(event, "workOrderId", span, "work_order.id");
    return span.startSpan();
  }

  /** Encerra o consumo: fecha o span e conta o resultado por tipo de evento, base dos alertas da Saga. */
  public void end(Span span, String body, Throwable failure) {
    Metrics.counter("workshop.events.consumed", "type", parse(body).path("type").asText("unknown"),
        "outcome", failure == null ? "success" : "failure").increment();
    if (failure != null) {
      span.setStatus(StatusCode.ERROR, failure.getClass().getSimpleName());
    }
    span.end();
  }

  /** Com o tracing desligado não há contexto válido e o valor recebido segue adiante sem alteração. */
  public static String traceparent(Span span, String received) {
    SpanContext context = span.getSpanContext();
    return context.isValid()
        ? "00-" + context.getTraceId() + "-" + context.getSpanId() + "-" + context.getTraceFlags().asHex()
        : received;
  }

  private static void copy(JsonNode event, String field, SpanBuilder span, String attribute) {
    if (event.path(field).isTextual()) {
      span.setAttribute(attribute, event.path(field).asText());
    }
  }

  private JsonNode parse(String body) {
    try {
      JsonNode event = mapper.readTree(body);
      return event == null ? MissingNode.getInstance() : event;
    } catch (JsonProcessingException exception) {
      return MissingNode.getInstance();
    }
  }
}
