package br.com.fiap.execution.adapter.out;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import br.com.fiap.execution.application.ReservationService;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class ExecutionStallWorkerTest {
  @Test
  void marksStalledExecutionsForManualReviewUsingConfiguredTimeout() {
    ReservationService reservations = mock(ReservationService.class);
    when(reservations.failStalledExecutions(any(Instant.class), any(String.class))).thenReturn(2);
    var worker = new ExecutionStallWorker(reservations, Duration.ofHours(3));
    assertEquals(2, worker.scan());

    verify(reservations).failStalledExecutions(any(Instant.class),
        eq("Execution stopped making progress before completion"));
  }

  @Test
  void rejectsZeroOrNegativeTimeout() {
    ReservationService reservations = mock(ReservationService.class);
    assertThrows(IllegalStateException.class,
        () -> new ExecutionStallWorker(reservations, Duration.ZERO).scan());
    assertThrows(IllegalStateException.class,
        () -> new ExecutionStallWorker(reservations, Duration.ofMinutes(-1)).scan());
  }

  @Test
  void scheduledScanLogsOnlyWhenExecutionsWereFailed() {
    ReservationService reservations = mock(ReservationService.class);
    var worker = new ExecutionStallWorker(reservations, Duration.ofHours(1));
    when(reservations.failStalledExecutions(any(Instant.class), any(String.class))).thenReturn(0);

    worker.scheduledScan();

    verify(reservations).failStalledExecutions(any(Instant.class), any(String.class));
    when(reservations.failStalledExecutions(any(Instant.class), any(String.class))).thenReturn(1);
    worker.scheduledScan();
  }
}
