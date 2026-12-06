package br.com.fiap.execution;

import static org.junit.jupiter.api.Assertions.assertThrows;

import br.com.fiap.execution.domain.PartQuantity;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PartQuantityTest {
  @Test
  void requiresPartIdAndPositiveQuantity() {
    assertThrows(IllegalArgumentException.class, () -> new PartQuantity(null, 1));
    assertThrows(IllegalArgumentException.class, () -> new PartQuantity(UUID.randomUUID(), 0));
  }
}
