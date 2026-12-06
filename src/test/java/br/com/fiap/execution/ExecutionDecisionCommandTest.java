package br.com.fiap.execution;

import static org.junit.jupiter.api.Assertions.assertThrows;

import br.com.fiap.execution.application.command.EnqueueExecutionCommand;
import br.com.fiap.execution.application.command.ReleasePartsCommand;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ExecutionDecisionCommandTest {
  @Test
  void enqueueRequiresAllIdentifiers() {
    assertThrows(IllegalArgumentException.class, () -> new EnqueueExecutionCommand(
        null, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null));
  }

  @Test
  void releaseRequiresMatchingDecisionAndReason() {
    assertThrows(IllegalArgumentException.class, () -> new ReleasePartsCommand(
        UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
        "estimate.rejected", "ESTIMATE_EXPIRED", null));
  }

  @Test
  void releaseRequiresAllIdentifiers() {
    assertThrows(IllegalArgumentException.class, () -> new ReleasePartsCommand(
        null, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
        "estimate.rejected", "CUSTOMER_REJECTION", null));
  }
}
