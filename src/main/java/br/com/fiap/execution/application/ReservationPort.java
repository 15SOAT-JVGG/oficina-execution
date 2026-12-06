package br.com.fiap.execution.application;

import br.com.fiap.execution.application.command.ReleasePartsCommand;
import br.com.fiap.execution.application.command.ReservationOutcome;
import br.com.fiap.execution.application.command.ReservePartsCommand;
import br.com.fiap.execution.application.command.RegisterPartCommand;

public interface ReservationPort {
  ReservationOutcome reserve(ReservePartsCommand command);

  ReservationOutcome release(ReleasePartsCommand command);

  void registerPart(RegisterPartCommand command);
}
