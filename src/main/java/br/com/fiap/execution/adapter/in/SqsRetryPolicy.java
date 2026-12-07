package br.com.fiap.execution.adapter.in;

final class SqsRetryPolicy {
  private static final int MAX_VISIBILITY_SECONDS = 300;

  private SqsRetryPolicy() {}

  static int visibilitySeconds(String receiveCount) {
    int attempts;
    try {
      attempts = Math.max(1, Integer.parseInt(receiveCount));
    } catch (NumberFormatException exception) {
      attempts = 1;
    }
    int exponent = Math.min(attempts - 1, 8);
    return Math.min(MAX_VISIBILITY_SECONDS, 2 << exponent);
  }
}
