package br.com.fiap.execution.application;

import br.com.fiap.execution.application.command.ReleasePartsCommand;
import br.com.fiap.execution.application.command.ReservationOutcome;
import br.com.fiap.execution.application.command.ReservePartsCommand;
import br.com.fiap.execution.application.command.RegisterPartCommand;
import br.com.fiap.execution.application.command.EnqueueExecutionCommand;

public interface ReservationPort {
  ReservationOutcome reserve(ReservePartsCommand command);

  ReservationOutcome enqueue(EnqueueExecutionCommand command);

  ReservationOutcome release(ReleasePartsCommand command);

  void registerPart(RegisterPartCommand command);
}
