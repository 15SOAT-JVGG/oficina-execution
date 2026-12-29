package br.com.fiap.execution.adapter.in;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.opentelemetry.api.OpenTelemetry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.ChangeMessageVisibilityRequest;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;

class SqsExecutionEventConsumerTest {
  private static final EventTracing TRACING = new EventTracing(OpenTelemetry.noop());

  @Test
  void skipsPollingWhenQueueUrlIsMissing() {
    SqsClient sqs = mock(SqsClient.class);
    var consumer = new SqsExecutionEventConsumer(sqs, mock(ExecutionEventHandler.class), TRACING, Optional.empty());

    consumer.poll();

    verify(sqs, never()).receiveMessage(any(ReceiveMessageRequest.class));
  }

  @Test
  void handlesMessageAndDeletesItWhilePreservingTraceparent() {
    SqsClient sqs = mock(SqsClient.class);
    ExecutionEventHandler handler = mock(ExecutionEventHandler.class);
    var message = Message.builder().body("{}").receiptHandle("receipt")
        .messageAttributes(Map.of("traceparent", MessageAttributeValue.builder()
            .dataType("String").stringValue("00-trace-span-01").build())).build();
    when(sqs.receiveMessage(any(ReceiveMessageRequest.class)))
        .thenReturn(ReceiveMessageResponse.builder().messages(message).build());
    var consumer = new SqsExecutionEventConsumer(sqs, handler, TRACING, Optional.of("queue"));

    consumer.poll();

    verify(handler).handle("{}", "00-trace-span-01");
    verify(sqs).deleteMessage(any(DeleteMessageRequest.class));
  }

  @Test
  void extendsVisibilityAfterHandlerFailureAndSuppressesVisibilityFailure() {
    SqsClient sqs = mock(SqsClient.class);
    ExecutionEventHandler handler = mock(ExecutionEventHandler.class);
    var message = Message.builder().body("bad").receiptHandle("receipt")
        .attributes(Map.of(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT, "3")).build();
    when(sqs.receiveMessage(any(ReceiveMessageRequest.class)))
        .thenReturn(ReceiveMessageResponse.builder().messages(message).build());
    doThrow(new IllegalArgumentException("bad event")).when(handler).handle("bad", null);
    var consumer = new SqsExecutionEventConsumer(sqs, handler, TRACING, Optional.of("queue"));

    consumer.poll();

    verify(sqs).changeMessageVisibility(any(ChangeMessageVisibilityRequest.class));
    verify(sqs, never()).deleteMessage(any(DeleteMessageRequest.class));

    doThrow(new IllegalStateException("visibility unavailable"))
        .when(sqs).changeMessageVisibility(any(ChangeMessageVisibilityRequest.class));
    consumer.poll();
    verify(sqs, never()).deleteMessage(any(DeleteMessageRequest.class));
  }
}
