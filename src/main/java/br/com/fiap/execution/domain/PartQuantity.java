package br.com.fiap.execution.domain;

import java.util.UUID;

public record PartQuantity(UUID partId, long quantity) {
  public PartQuantity {
    if (partId == null || quantity <= 0) {
      throw new IllegalArgumentException("Part id and positive quantity are required");
    }
  }
}
