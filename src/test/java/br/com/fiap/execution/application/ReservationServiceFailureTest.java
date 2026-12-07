package br.com.fiap.execution.application;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class ReservationServiceFailureTest {
  @Test
  void rejectsMissingAndOversizedFailureReasons() {
    var service = new ReservationService(mock(ReservationPort.class));

    assertThrows(IllegalArgumentException.class, () -> service.failExecution(UUID.randomUUID(), null));
    assertThrows(IllegalArgumentException.class,
        () -> service.failExecution(UUID.randomUUID(), "x".repeat(1001)));
  }
}
