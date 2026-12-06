package br.com.fiap.execution;

import static org.junit.jupiter.api.Assertions.*;

import br.com.fiap.execution.adapter.out.DynamoStockAdapter;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

@QuarkusTest
@QuarkusTestResource(TestResources.class)
class ReservationIT {
  @Inject DynamoStockAdapter stock;

  @BeforeEach
  void clearResponseQueue() throws Exception {
    String endpoint = TestResources.endpoint;
    try (var sqs = SqsClient.builder().endpointOverride(java.net.URI.create(endpoint)).region(Region.US_EAST_1)
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build()) {
      String queue = endpoint + "/queue/us-east-1/000000000000/assert-events.fifo";
      var messages = sqs.receiveMessage(r -> r.queueUrl(queue).maxNumberOfMessages(10).waitTimeSeconds(1)).messages();
      messages.forEach(message -> sqs.deleteMessage(r -> r.queueUrl(queue).receiptHandle(message.receiptHandle())));
    }
  }

  @Test
  void reservesAtomicallyAndDeduplicatesRequest() throws Exception {
    UUID workOrder = UUID.randomUUID(), estimate = UUID.randomUUID(), part = UUID.randomUUID(), event = UUID.randomUUID();
    stock.adjust(part, 5);
    String payload = request(event, workOrder, estimate, part, 3);
    publish("os-events.fifo", payload, workOrder.toString(), event.toString(), "00-abc-def-01");
    var response = receive();
    assertEquals("parts.reserved", response.type);
    assertEquals(estimate.toString(), response.body.path("data").path("reservationId").asText());
    assertEquals("00-abc-def-01", response.traceparent);
    assertEquals(2, stock.get(part).orElseThrow().balance());

    publish("os-events.fifo", payload, workOrder.toString(), event.toString(), null);
    assertEquals(2, stock.get(part).orElseThrow().balance());
  }

  @Test
  void concurrentWorkOrdersCompeteForLastUnitAndFailureIsAtomic() throws Exception {
    UUID part = UUID.randomUUID(), extra = UUID.randomUUID();
    stock.adjust(part, 1);
    stock.adjust(extra, 0);
    UUID orderA = UUID.randomUUID(), orderB = UUID.randomUUID();
    try (var pool = Executors.newFixedThreadPool(2)) {
      var gate = new CountDownLatch(1);
      var tasks = List.of(
          pool.submit(() -> { gate.await(); publish("os-events.fifo", request(UUID.randomUUID(), orderA, UUID.randomUUID(), part, 1), orderA.toString(), UUID.randomUUID().toString(), null); return null; }),
          pool.submit(() -> { gate.await(); publish("os-events.fifo", request(UUID.randomUUID(), orderB, UUID.randomUUID(), part, 1), orderB.toString(), UUID.randomUUID().toString(), null); return null; }));
      gate.countDown();
      tasks.forEach(f -> { try { f.get(10, TimeUnit.SECONDS); } catch (Exception e) { throw new RuntimeException(e); } });
    }
    var a = receive(); var b = receive();
    assertNotEquals(a.type, b.type);
    assertEquals(Set.of("parts.reserved", "parts.reservation-failed"), Set.of(a.type, b.type));
    assertEquals(0, stock.get(part).orElseThrow().balance());

    UUID estimate = UUID.randomUUID(), order = UUID.randomUUID();
    publish("os-events.fifo", request(UUID.randomUUID(), order, estimate, part, 1, extra, 1), order.toString(), UUID.randomUUID().toString(), null);
    var failure = receive();
    assertEquals("parts.reservation-failed", failure.type);
    assertEquals("INSUFFICIENT_PART_STOCK", failure.body.path("data").path("code").asText());
    assertEquals(0, stock.get(part).orElseThrow().balance());
  }

  @Test
  void partCreatedStartsAtZeroAndReleaseCannotDoubleCredit() throws Exception {
    UUID part = UUID.randomUUID(), workOrder = UUID.randomUUID(), estimate = UUID.randomUUID();
    String partCreated = envelope(UUID.randomUUID(), "part.created", null,
        "\"data\":{\"partId\":\"" + part + "\"}");
    publish("billing-events.fifo", partCreated, part.toString(), UUID.randomUUID().toString(), null);
    assertEquals(0, awaitBalance(part));
    stock.adjust(part, 4);
    publish("os-events.fifo", request(UUID.randomUUID(), workOrder, estimate, part, 3), workOrder.toString(), UUID.randomUUID().toString(), null);
    assertEquals("parts.reserved", receive().type);
    assertEquals(1, stock.get(part).orElseThrow().balance());

    String release = envelope(UUID.randomUUID(), "estimate.rejected", workOrder.toString(),
        "\"data\":{\"estimateId\":\"" + estimate + "\"}");
    publish("billing-events.fifo", release, workOrder.toString(), UUID.randomUUID().toString(), null);
    assertEquals("parts.released", receive().type);
    assertEquals(4, stock.get(part).orElseThrow().balance());
    publish("billing-events.fifo", envelope(UUID.randomUUID(), "estimate.expired", workOrder.toString(),
        "\"data\":{\"estimateId\":\"" + estimate + "\"}"), workOrder.toString(), UUID.randomUUID().toString(), null);
    assertEquals("parts.released", receive().type);
    assertEquals(4, stock.get(part).orElseThrow().balance());
  }

  private long awaitBalance(UUID part) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
    while (System.nanoTime() < deadline) {
      var current = stock.get(part);
      if (current.isPresent()) return current.get().balance();
      Thread.sleep(100);
    }
    fail("Timed out waiting for part.created to initialize stock");
    return -1;
  }

  private void publish(String topic, String body, String group, String dedup, String traceparent) {
    String endpoint = TestResources.endpoint;
    String arn = "arn:aws:sns:us-east-1:000000000000:" + topic;
    try (var sns = SnsClient.builder().endpointOverride(java.net.URI.create(endpoint)).region(Region.US_EAST_1)
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build()) {
      var attributes = new HashMap<String, MessageAttributeValue>();
      var root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
      attributes.put("type", MessageAttributeValue.builder().dataType("String").stringValue(root.path("type").asText()).build());
      if (traceparent != null) attributes.put("traceparent", MessageAttributeValue.builder().dataType("String").stringValue(traceparent).build());
      sns.publish(r -> r.topicArn(arn).message(body).messageGroupId(group).messageDeduplicationId(dedup).messageAttributes(attributes));
    } catch (Exception e) { throw new RuntimeException(e); }
  }

  private record Event(String type, String traceparent, com.fasterxml.jackson.databind.JsonNode body) {}
  private Event receive() throws Exception {
    String endpoint = TestResources.endpoint;
    String queue = endpoint + "/queue/us-east-1/000000000000/assert-events.fifo";
    try (var sqs = SqsClient.builder().endpointOverride(java.net.URI.create(endpoint)).region(Region.US_EAST_1)
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build()) {
      long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
      while (System.nanoTime() < deadline) {
        var messages = sqs.receiveMessage(r -> r.queueUrl(queue).waitTimeSeconds(1).messageAttributeNames("All")).messages();
        if (!messages.isEmpty()) {
          Message message = messages.get(0);
          sqs.deleteMessage(r -> r.queueUrl(queue).receiptHandle(message.receiptHandle()));
          var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
          var body = mapper.readTree(message.body());
          return new Event(body.path("type").asText(), Optional.ofNullable(message.messageAttributes().get("traceparent")).map(value -> value.stringValue()).orElse(null), body);
        }
      }
    }
    fail("Timed out waiting for Execution event");
    return null;
  }

  private String request(UUID event, UUID order, UUID estimate, UUID part, long quantity, Object... more) {
    // Build the array without relying on generated event classes.
    var values = new ArrayList<String>(); values.add("{\"partId\":\"" + part + "\",\"quantity\":" + quantity + "}");
    for (int i=0;i<more.length;i+=2) values.add("{\"partId\":\"" + more[i] + "\",\"quantity\":" + more[i+1] + "}");
    return envelope(event, "work-order.estimate-submission-requested", order.toString(),
        "\"data\":{\"estimateId\":\"" + estimate + "\",\"parts\":[" + String.join(",", values) + "]}");
  }
  private String envelope(UUID event, String type, String order, String data) {
    return "{\"eventId\":\"" + event + "\",\"type\":\"" + type + "\",\"version\":1,"
        + "\"sagaId\":\"" + UUID.randomUUID() + "\",\"correlationId\":\"" + UUID.randomUUID() + "\","
        + (order == null ? "\"workOrderId\":null," : "\"workOrderId\":\"" + order + "\",")
        + "\"occurredAt\":\"2026-12-05T12:00:00Z\"," + data + "}";
  }
}
