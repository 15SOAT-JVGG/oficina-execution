package br.com.fiap.execution.adapter.out;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class DynamoConfigTest {
  @Test
  void usesTheAwsEndpointWhenNoneIsConfigured() {
    try (var client = new DynamoConfig().client(
        "us-east-2", Optional.empty(), Optional.empty(), Optional.empty())) {
      assertTrue(client.serviceClientConfiguration().endpointOverride().isEmpty());
    }
  }

  @Test
  void ignoresABlankEndpoint() {
    try (var client = new DynamoConfig().client(
        "us-east-2", Optional.of(" "), Optional.empty(), Optional.empty())) {
      assertTrue(client.serviceClientConfiguration().endpointOverride().isEmpty());
    }
  }

  @Test
  void usesTheConfiguredLocalEndpoint() {
    try (var client = new DynamoConfig().client(
        "us-east-1", Optional.of("http://localhost:4566"), Optional.of("test"), Optional.of("test"))) {
      assertEquals(URI.create("http://localhost:4566"),
          client.serviceClientConfiguration().endpointOverride().orElseThrow());
    }
  }
}
