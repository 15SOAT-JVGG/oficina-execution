package br.com.fiap.execution.application;

import br.com.fiap.execution.application.command.ReleasePartsCommand;
import br.com.fiap.execution.application.command.ReservationOutcome;
import br.com.fiap.execution.application.command.ReservePartsCommand;
import br.com.fiap.execution.application.command.RegisterPartCommand;
import br.com.fiap.execution.application.command.EnqueueExecutionCommand;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public interface ReservationPort {
  ReservationOutcome reserve(ReservePartsCommand command);

  ReservationOutcome enqueue(EnqueueExecutionCommand command);

  ReservationOutcome release(ReleasePartsCommand command);

  void registerPart(RegisterPartCommand command);

  List<ExecutionSummary> queue();

  ExecutionSummary registerLabor(UUID workOrderId, LaborEntry labor);

  ExecutionSummary complete(UUID workOrderId, BigDecimal finalAmount);

  default ExecutionSummary failExecution(UUID workOrderId, String reason) {
    throw new UnsupportedOperationException("Execution failure is unavailable");
  }

  default int failStalledExecutions(java.time.Instant updatedBefore, String reason) {
    return 0;
  }

  record LaborEntry(String description, BigDecimal price, UUID serviceItemId) {}

  record ExecutionSummary(UUID workOrderId, UUID estimateId, String status, String enqueuedAt,
      List<LaborEntry> labor, String failureReason) {
    public ExecutionSummary(UUID workOrderId, UUID estimateId, String status, String enqueuedAt,
        List<LaborEntry> labor) {
      this(workOrderId, estimateId, status, enqueuedAt, labor, null);
    }
  }
}
