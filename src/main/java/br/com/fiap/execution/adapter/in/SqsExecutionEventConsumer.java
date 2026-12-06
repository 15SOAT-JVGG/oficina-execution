package br.com.fiap.execution.adapter.in;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;

@ApplicationScoped
public class SqsExecutionEventConsumer {
  private static final Logger LOG = Logger.getLogger(SqsExecutionEventConsumer.class);

  private final SqsClient sqs;
  private final ExecutionEventHandler handler;
  private final Optional<String> queueUrl;

  @Inject
  public SqsExecutionEventConsumer(
      SqsClient sqs,
      ExecutionEventHandler handler,
      @ConfigProperty(name = "execution.events.sqs-queue-url") Optional<String> queueUrl) {
    this.sqs = sqs;
    this.handler = handler;
    this.queueUrl = queueUrl;
  }

  @Scheduled(every = "${execution.events.poll-interval:1s}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void poll() {
    if (queueUrl.isEmpty() || queueUrl.get().isBlank()) {
      return;
    }
    var request = ReceiveMessageRequest.builder().queueUrl(queueUrl.get()).maxNumberOfMessages(10)
        .waitTimeSeconds(1).messageAttributeNames("All").build();
    for (Message message : sqs.receiveMessage(request).messages()) {
      try {
        String traceparent = message.messageAttributes().containsKey("traceparent")
            ? message.messageAttributes().get("traceparent").stringValue() : null;
        handler.handle(message.body(), traceparent);
        sqs.deleteMessage(DeleteMessageRequest.builder().queueUrl(queueUrl.get())
            .receiptHandle(message.receiptHandle()).build());
      } catch (RuntimeException exception) {
        LOG.error("Could not process Execution event; the SQS message will be retried", exception);
      }
    }
  }
}
