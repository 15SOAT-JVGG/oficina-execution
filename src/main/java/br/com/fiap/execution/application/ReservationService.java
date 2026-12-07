package br.com.fiap.execution.application;

import br.com.fiap.execution.application.command.ReleasePartsCommand;
import br.com.fiap.execution.application.command.ReservationOutcome;
import br.com.fiap.execution.application.command.ReservePartsCommand;
import br.com.fiap.execution.application.command.RegisterPartCommand;
import br.com.fiap.execution.application.command.EnqueueExecutionCommand;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@ApplicationScoped
public class ReservationService {
  private final ReservationPort port;

  @Inject
  public ReservationService(ReservationPort port) {
    this.port = port;
  }

  public ReservationOutcome reserve(ReservePartsCommand command) {
    return port.reserve(command);
  }

  public ReservationOutcome enqueue(EnqueueExecutionCommand command) {
    return port.enqueue(command);
  }

  public ReservationOutcome release(ReleasePartsCommand command) {
    return port.release(command);
  }

  public void registerPart(RegisterPartCommand command) {
    port.registerPart(command);
  }

  public List<ReservationPort.ExecutionSummary> queue() {
    return port.queue();
  }

  public ReservationPort.ExecutionSummary registerLabor(UUID workOrderId, ReservationPort.LaborEntry labor) {
    return port.registerLabor(workOrderId, labor);
  }

  public ReservationPort.ExecutionSummary complete(UUID workOrderId, BigDecimal finalAmount) {
    if (finalAmount != null && finalAmount.signum() <= 0) {
      throw new IllegalArgumentException("Final amount must be greater than zero");
    }
    return port.complete(workOrderId, finalAmount);
  }

  public ReservationPort.ExecutionSummary failExecution(UUID workOrderId, String reason) {
    if (reason == null || reason.isBlank() || reason.trim().length() > 1000) {
      throw new IllegalArgumentException("A failure reason must contain between 1 and 1000 characters");
    }
    return port.failExecution(workOrderId, reason.trim());
  }

  public int failStalledExecutions(java.time.Instant updatedBefore, String reason) {
    return port.failStalledExecutions(updatedBefore, reason);
  }
}
