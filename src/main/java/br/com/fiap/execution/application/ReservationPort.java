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

  record LaborEntry(String description, BigDecimal price, UUID serviceItemId) {}

  record ExecutionSummary(UUID workOrderId, UUID estimateId, String status, String enqueuedAt,
      List<LaborEntry> labor) {}
}
