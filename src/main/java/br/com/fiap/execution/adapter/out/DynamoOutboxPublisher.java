package br.com.fiap.execution.adapter.out;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Comparator;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.MessageAttributeValue;
import software.amazon.awssdk.services.sns.model.PublishRequest;

@ApplicationScoped
public class DynamoOutboxPublisher {
  private static final Logger LOG = Logger.getLogger(DynamoOutboxPublisher.class);
  private final DynamoDbClient db;
  private final SnsClient sns;
  private final ObjectMapper mapper;
  private final String table;
  private final Optional<String> topicArn;

  @Inject
  public DynamoOutboxPublisher(
      DynamoDbClient db,
      SnsClient sns,
      ObjectMapper mapper,
      @ConfigProperty(name = "execution.dynamo.outbox-table") String table,
      @ConfigProperty(name = "execution.events.sns-topic-arn") Optional<String> topicArn) {
    this.db = db;
    this.sns = sns;
    this.mapper = mapper;
    this.table = table;
    this.topicArn = topicArn;
  }

  @Scheduled(every = "${execution.events.outbox-interval:5s}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void publishPending() {
    if (topicArn.isEmpty() || topicArn.get().isBlank()) {
      return;
    }
    var items = db.scan(ScanRequest.builder().tableName(table)
        .filterExpression("published = :pending")
        .expressionAttributeValues(java.util.Map.of(":pending", AttributeValue.fromBool(false)))
        .limit(100).build()).items().stream()
        .sorted(Comparator.comparing(item -> item.get("createdAt").s())).toList();
    for (var item : items) {
      try {
        JsonNode event = mapper.readTree(item.get("payload").s());
        var attributes = new java.util.HashMap<String, MessageAttributeValue>();
        attributes.put("type", MessageAttributeValue.builder().dataType("String")
            .stringValue(item.get("eventType").s()).build());
        if (item.containsKey("traceparent")) {
          attributes.put("traceparent", MessageAttributeValue.builder().dataType("String")
              .stringValue(item.get("traceparent").s()).build());
        }
        var publish = PublishRequest.builder().topicArn(topicArn.get()).message(item.get("payload").s())
            .messageGroupId(item.get("workOrderId").s())
            .messageDeduplicationId(item.get("eventId").s()).messageAttributes(attributes).build();
        sns.publish(publish);
        db.updateItem(r -> r.tableName(table)
            .key(java.util.Map.of("eventId", AttributeValue.fromS(item.get("eventId").s())))
            .updateExpression("SET published = :published")
            .conditionExpression("published = :pending")
            .expressionAttributeValues(java.util.Map.of(":published", AttributeValue.fromBool(true),
                ":pending", AttributeValue.fromBool(false))));
      } catch (Exception exception) {
        LOG.error("Execution outbox publication failed; the event remains pending", exception);
      }
    }
  }
}
