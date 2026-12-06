package br.com.fiap.execution;

import static org.junit.jupiter.api.Assertions.assertThrows;

import br.com.fiap.execution.adapter.in.ExecutionEventHandler;
import br.com.fiap.execution.application.ReservationPort;
import br.com.fiap.execution.application.ReservationService;
import br.com.fiap.execution.application.command.ReleasePartsCommand;
import br.com.fiap.execution.application.command.ReservationOutcome;
import br.com.fiap.execution.application.command.ReservePartsCommand;
import br.com.fiap.execution.application.command.RegisterPartCommand;
import br.com.fiap.execution.application.command.EnqueueExecutionCommand;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExecutionEventHandlerTest {
  private final ExecutionEventHandler handler = new ExecutionEventHandler(new ObjectMapper(), new ReservationService(new NoopPort()));

  @Test
  void rejectsInvalidJsonAndUnsupportedEnvelope() {
    assertThrows(IllegalArgumentException.class, () -> handler.handle("{", null));
    assertThrows(IllegalArgumentException.class, () -> handler.handle("{\"version\":2}", null));
    assertThrows(IllegalArgumentException.class, () -> handler.handle("{\"version\":1}", null));
    assertThrows(IllegalArgumentException.class, () -> handler.handle("{\"version\":1,\"type\":\"unknown\"}", null));
  }

  @Test
  void rejectsInvalidIdsAndParts() {
    String event = "{\"version\":1,\"type\":\"part.created\",\"eventId\":\"bad\",\"data\":{\"partId\":\"bad\"}}";
    assertThrows(IllegalArgumentException.class, () -> handler.handle(event, null));
    String request = "{\"version\":1,\"type\":\"work-order.estimate-submission-requested\","
        + "\"eventId\":\"" + UUID.randomUUID() + "\",\"workOrderId\":\"" + UUID.randomUUID() + "\","
        + "\"sagaId\":\"" + UUID.randomUUID() + "\",\"correlationId\":\"" + UUID.randomUUID() + "\","
        + "\"data\":{\"estimateId\":\"" + UUID.randomUUID() + "\",\"parts\":{}}}";
    assertThrows(IllegalArgumentException.class, () -> handler.handle(request, null));
    String nonPositiveQuantity = "{\"version\":1,\"type\":\"work-order.estimate-submission-requested\","
        + "\"eventId\":\"" + UUID.randomUUID() + "\",\"workOrderId\":\"" + UUID.randomUUID() + "\","
        + "\"sagaId\":\"" + UUID.randomUUID() + "\",\"correlationId\":\"" + UUID.randomUUID() + "\","
        + "\"data\":{\"estimateId\":\"" + UUID.randomUUID() + "\",\"parts\":[{\"partId\":\""
        + UUID.randomUUID() + "\",\"quantity\":0}]}}";
    assertThrows(IllegalArgumentException.class, () -> handler.handle(nonPositiveQuantity, null));
  }

  private static class NoopPort implements ReservationPort {
    @Override public ReservationOutcome reserve(ReservePartsCommand command) { throw new AssertionError("Unexpected reserve"); }
    @Override public ReservationOutcome enqueue(EnqueueExecutionCommand command) { throw new AssertionError("Unexpected enqueue"); }
    @Override public ReservationOutcome release(ReleasePartsCommand command) { throw new AssertionError("Unexpected release"); }
    @Override public void registerPart(RegisterPartCommand command) { throw new AssertionError("Unexpected register"); }
    @Override public List<ExecutionSummary> queue() { throw new AssertionError("Unexpected queue"); }
    @Override public ExecutionSummary registerLabor(UUID workOrderId, LaborEntry labor) { throw new AssertionError("Unexpected labor"); }
    @Override public ExecutionSummary complete(UUID workOrderId, BigDecimal finalAmount) { throw new AssertionError("Unexpected complete"); }
  }
}
