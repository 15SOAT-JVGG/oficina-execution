package br.com.fiap.execution.application;

import br.com.fiap.execution.application.command.ReleasePartsCommand;
import br.com.fiap.execution.application.command.ReservationOutcome;
import br.com.fiap.execution.application.command.ReservePartsCommand;
import br.com.fiap.execution.application.command.RegisterPartCommand;
import br.com.fiap.execution.application.command.EnqueueExecutionCommand;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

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
}
