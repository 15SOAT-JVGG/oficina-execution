package br.com.fiap.execution.adapter.in;

import br.com.fiap.execution.application.ReservationService;
import br.com.fiap.execution.application.command.RegisterPartCommand;
import br.com.fiap.execution.application.command.ReleasePartsCommand;
import br.com.fiap.execution.application.command.ReservePartsCommand;
import br.com.fiap.execution.application.command.EnqueueExecutionCommand;
import br.com.fiap.execution.domain.PartQuantity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.UUID;

@ApplicationScoped
public class ExecutionEventHandler {
  private final ObjectMapper mapper;
  private final ReservationService reservations;

  @Inject
  public ExecutionEventHandler(ObjectMapper mapper, ReservationService reservations) {
    this.mapper = mapper;
    this.reservations = reservations;
  }

  public void handle(String payload, String traceparent) {
    try {
      JsonNode root = mapper.readTree(payload);
      if (root.path("version").asInt() != 1) {
        throw new IllegalArgumentException("Unsupported event version");
      }
      String type = requiredText(root, "type");
      JsonNode data = root.path("data");
      switch (type) {
        case "work-order.estimate-submission-requested" -> reservations.reserve(new ReservePartsCommand(
            uuid(root, "eventId"), uuid(root, "workOrderId"), uuid(data, "estimateId"),
            uuid(root, "sagaId"), uuid(root, "correlationId"), readParts(data.path("parts")), traceparent));
        case "estimate.approved" -> reservations.enqueue(new EnqueueExecutionCommand(
            uuid(root, "eventId"), uuid(root, "workOrderId"), uuid(data, "estimateId"),
            uuid(root, "sagaId"), uuid(root, "correlationId"), traceparent));
        case "estimate.rejected" -> reservations.release(new ReleasePartsCommand(
            uuid(root, "eventId"), uuid(root, "workOrderId"), uuid(data, "estimateId"),
            uuid(root, "sagaId"), uuid(root, "correlationId"), type, "CUSTOMER_REJECTION", traceparent));
        case "estimate.expired" -> reservations.release(new ReleasePartsCommand(
            uuid(root, "eventId"), uuid(root, "workOrderId"), uuid(data, "estimateId"),
            uuid(root, "sagaId"), uuid(root, "correlationId"), type, "ESTIMATE_EXPIRED", traceparent));
        case "part.created" -> reservations.registerPart(new RegisterPartCommand(
            uuid(root, "eventId"), uuid(data, "partId")));
        default -> throw new IllegalArgumentException("Unsupported Execution input event: " + type);
      }
    } catch (java.io.IOException exception) {
      throw new IllegalArgumentException("Invalid Execution event JSON", exception);
    }
  }

  private List<PartQuantity> readParts(JsonNode parts) {
    if (!parts.isArray()) {
      throw new IllegalArgumentException("Event data.parts must be an array");
    }
    var result = new java.util.ArrayList<PartQuantity>();
    for (JsonNode part : parts) {
      result.add(new PartQuantity(uuid(part, "partId"), requiredLong(part, "quantity")));
    }
    return List.copyOf(result);
  }

  private UUID uuid(JsonNode node, String field) {
    try {
      return UUID.fromString(requiredText(node, field));
    } catch (IllegalArgumentException exception) {
      throw new IllegalArgumentException("Event field must be a UUID: " + field, exception);
    }
  }

  private String requiredText(JsonNode node, String field) {
    var value = node.path(field);
    if (!value.isTextual() || value.asText().isBlank()) {
      throw new IllegalArgumentException("Missing event field: " + field);
    }
    return value.asText();
  }

  private long requiredLong(JsonNode node, String field) {
    var value = node.path(field);
    if (!value.canConvertToLong() || value.asLong() <= 0) {
      throw new IllegalArgumentException("Event field must be a positive integer: " + field);
    }
    return value.asLong();
  }
}
