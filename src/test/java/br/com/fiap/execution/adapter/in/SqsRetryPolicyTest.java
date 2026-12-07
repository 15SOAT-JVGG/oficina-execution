package br.com.fiap.execution.adapter.in;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class SqsRetryPolicyTest {
  @Test
  void increasesVisibilityDelayExponentiallyAndCapsIt() {
    assertEquals(2, SqsRetryPolicy.visibilitySeconds("1"));
    assertEquals(4, SqsRetryPolicy.visibilitySeconds("2"));
    assertEquals(32, SqsRetryPolicy.visibilitySeconds("5"));
    assertEquals(300, SqsRetryPolicy.visibilitySeconds("9"));
    assertEquals(2, SqsRetryPolicy.visibilitySeconds("not-a-count"));
  }
}
