package br.com.fiap.execution.application.command;

import java.util.UUID;

public record ReleasePartsCommand(
    UUID eventId,
    UUID workOrderId,
    UUID estimateId,
    UUID sagaId,
    UUID correlationId,
    String eventType,
    String reason,
    String traceparent) {
  public ReleasePartsCommand {
    if (eventId == null || workOrderId == null || estimateId == null || sagaId == null || correlationId == null) {
      throw new IllegalArgumentException("Event, work order, estimate, saga and correlation ids are required");
    }
    if (!("estimate.rejected".equals(eventType) && "CUSTOMER_REJECTION".equals(reason))
        && !("estimate.expired".equals(eventType) && "ESTIMATE_EXPIRED".equals(reason))) {
      throw new IllegalArgumentException("Release event type and reason do not match");
    }
  }
}
