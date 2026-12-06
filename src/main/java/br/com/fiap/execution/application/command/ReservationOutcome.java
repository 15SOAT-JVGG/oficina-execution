package br.com.fiap.execution.application.command;

import java.util.UUID;

public record ReservationOutcome(
    UUID reservationId, UUID estimateId, UUID workOrderId, Status status, String code, String message) {
  public enum Status {
    RESERVED,
    ENQUEUED,
    REJECTED,
    RELEASED
  }
}
