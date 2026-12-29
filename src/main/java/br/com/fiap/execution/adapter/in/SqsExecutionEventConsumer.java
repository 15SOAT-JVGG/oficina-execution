package br.com.fiap.execution.adapter.in;

import io.opentelemetry.api.trace.Span;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.ChangeMessageVisibilityRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;

@ApplicationScoped
public class SqsExecutionEventConsumer {
  private static final Logger LOG = Logger.getLogger(SqsExecutionEventConsumer.class);

  private final SqsClient sqs;
  private final ExecutionEventHandler handler;
  private final EventTracing tracing;
  private final Optional<String> queueUrl;

  @Inject
  public SqsExecutionEventConsumer(
      SqsClient sqs,
      ExecutionEventHandler handler,
      EventTracing tracing,
      @ConfigProperty(name = "execution.events.sqs-queue-url") Optional<String> queueUrl) {
    this.sqs = sqs;
    this.handler = handler;
    this.tracing = tracing;
    this.queueUrl = queueUrl;
  }

  @Scheduled(every = "${execution.events.poll-interval:1s}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void poll() {
    if (queueUrl.isEmpty() || queueUrl.get().isBlank()) {
      return;
    }
    var request = ReceiveMessageRequest.builder().queueUrl(queueUrl.get()).maxNumberOfMessages(10)
        .waitTimeSeconds(1).messageAttributeNames("All")
        .messageSystemAttributeNames(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT).build();
    for (Message message : sqs.receiveMessage(request).messages()) {
      String traceparent = message.messageAttributes().containsKey("traceparent")
          ? message.messageAttributes().get("traceparent").stringValue() : null;
      Span span = tracing.startConsumer(message.body(), traceparent);
      RuntimeException failure = null;
      try (var ignored = span.makeCurrent()) {
        handler.handle(message.body(), EventTracing.traceparent(span, traceparent));
        sqs.deleteMessage(DeleteMessageRequest.builder().queueUrl(queueUrl.get())
            .receiptHandle(message.receiptHandle()).build());
      } catch (RuntimeException exception) {
        failure = exception;
        String receiveCount = message.attributes().get(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT);
        int delay = SqsRetryPolicy.visibilitySeconds(receiveCount);
        try {
          sqs.changeMessageVisibility(ChangeMessageVisibilityRequest.builder().queueUrl(queueUrl.get())
              .receiptHandle(message.receiptHandle()).visibilityTimeout(delay).build());
          LOG.errorf(exception, "Execution event failed on attempt %s; retrying with %d seconds visibility delay",
              receiveCount, delay);
        } catch (RuntimeException visibilityFailure) {
          exception.addSuppressed(visibilityFailure);
          LOG.error("Execution event failed and retry visibility could not be extended", exception);
        }
      } finally {
        tracing.end(span, message.body(), failure);
      }
    }
  }
}
