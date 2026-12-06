package br.com.fiap.execution.application.command;

import br.com.fiap.execution.domain.PartQuantity;
import java.util.List;
import java.util.UUID;

public record ReservePartsCommand(
    UUID eventId,
    UUID workOrderId,
    UUID estimateId,
    UUID sagaId,
    UUID correlationId,
    List<PartQuantity> parts,
    String traceparent) {
  public ReservePartsCommand {
    if (eventId == null || workOrderId == null || estimateId == null || sagaId == null || correlationId == null) {
      throw new IllegalArgumentException("Event, work order, estimate, saga and correlation ids are required");
    }
    parts = List.copyOf(parts);
  }
}
