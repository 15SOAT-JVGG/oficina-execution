package br.com.fiap.execution.application.command;

import java.util.UUID;

public record RegisterPartCommand(UUID eventId, UUID partId) {
  public RegisterPartCommand {
    if (eventId == null || partId == null) {
      throw new IllegalArgumentException("Event and part ids are required");
    }
  }
}
