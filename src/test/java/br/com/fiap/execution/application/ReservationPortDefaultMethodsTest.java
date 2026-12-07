package br.com.fiap.execution.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import br.com.fiap.execution.application.command.EnqueueExecutionCommand;
import br.com.fiap.execution.application.command.ReleasePartsCommand;
import br.com.fiap.execution.application.command.RegisterPartCommand;
import br.com.fiap.execution.application.command.ReservationOutcome;
import br.com.fiap.execution.application.command.ReservePartsCommand;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ReservationPortDefaultMethodsTest {
  @Test
  void exposesBackwardCompatibleDefaultsForFailureSupport() {
    ReservationPort port = new ReservationPort() {
      @Override public ReservationOutcome reserve(ReservePartsCommand command) { throw new UnsupportedOperationException(); }
      @Override public ReservationOutcome enqueue(EnqueueExecutionCommand command) { throw new UnsupportedOperationException(); }
      @Override public ReservationOutcome release(ReleasePartsCommand command) { throw new UnsupportedOperationException(); }
      @Override public void registerPart(RegisterPartCommand command) { throw new UnsupportedOperationException(); }
      @Override public List<ExecutionSummary> queue() { return List.of(); }
      @Override public ExecutionSummary registerLabor(UUID workOrderId, LaborEntry labor) { return null; }
      @Override public ExecutionSummary complete(UUID workOrderId, BigDecimal finalAmount) { return null; }
    };

    assertThrows(UnsupportedOperationException.class, () -> port.failExecution(UUID.randomUUID(), "failure"));
    assertEquals(0, port.failStalledExecutions(Instant.now(), "timeout"));
    var summary = new ReservationPort.ExecutionSummary(UUID.randomUUID(), UUID.randomUUID(), "ENQUEUED", "now", List.of());
    assertNull(summary.failureReason());
  }
}
