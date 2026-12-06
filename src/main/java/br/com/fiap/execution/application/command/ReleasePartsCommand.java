package br.com.fiap.execution.application.command;

import java.util.UUID;

public record ReleasePartsCommand(
    UUID eventId,
    UUID workOrderId,
    UUID estimateId,
    UUID sagaId,
    UUID correlationId,
    String traceparent) {
  public ReleasePartsCommand {
    if (eventId == null || workOrderId == null || estimateId == null || sagaId == null || correlationId == null) {
      throw new IllegalArgumentException("Event, work order, estimate, saga and correlation ids are required");
    }
  }
}
