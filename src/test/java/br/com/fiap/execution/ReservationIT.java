package br.com.fiap.execution;

import static org.junit.jupiter.api.Assertions.*;

import br.com.fiap.execution.adapter.out.DynamoStockAdapter;
import br.com.fiap.execution.adapter.out.DynamoReservationAdapter;
import br.com.fiap.execution.application.command.EnqueueExecutionCommand;
import br.com.fiap.execution.application.command.RegisterPartCommand;
import br.com.fiap.execution.application.command.ReleasePartsCommand;
import br.com.fiap.execution.application.command.ReservationOutcome;
import br.com.fiap.execution.application.command.ReservePartsCommand;
import br.com.fiap.execution.domain.PartQuantity;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.math.BigDecimal;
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
  @Inject DynamoReservationAdapter reservations;
  @Inject DynamoDbClient db;
  private final ConcurrentLinkedQueue<Event> unmatchedResponses = new ConcurrentLinkedQueue<>();

  private static final String TRACEPARENT = "00-11111111111111111111111111111111-2222222222222222-01";

  /** A resposta fica no trace recebido, como filha do span deste consumo. */
  private static void assertContinuesTrace(String received, String sent) {
    String[] parent = received.split("-");
    String[] child = sent.split("-");
    assertEquals(4, child.length);
    assertEquals(parent[1], child[1]);
    org.junit.jupiter.api.Assertions.assertNotEquals(parent[2], child[2]);
  }

  @BeforeEach
  void clearResponseQueue() throws Exception {
    unmatchedResponses.clear();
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
    publish("os-events.fifo", payload, workOrder.toString(), event.toString(), TRACEPARENT);
    var response = receiveFor(workOrder, estimate, "parts.reserved");
    assertEquals("parts.reserved", response.type);
    assertEquals(estimate.toString(), response.body.path("data").path("reservationId").asText());
    assertContinuesTrace(TRACEPARENT, response.traceparent);
    assertEquals(2, stock.get(part).orElseThrow().balance());

    publish("os-events.fifo", payload, workOrder.toString(), event.toString(), null);
    assertEquals(2, stock.get(part).orElseThrow().balance());
  }

  @Test
  void resumesPersistedReservationAfterServiceAdapterRestart() {
    UUID workOrder = UUID.randomUUID(), estimate = UUID.randomUUID(), part = UUID.randomUUID(), event = UUID.randomUUID();
    stock.adjust(part, 5);
    var command = reserve(event, workOrder, estimate, new PartQuantity(part, 3));
    assertEquals(ReservationOutcome.Status.RESERVED, reservations.reserve(command).status());

    try (var restartedDb = DynamoDbClient.builder().endpointOverride(java.net.URI.create(TestResources.endpoint))
        .region(Region.US_EAST_1)
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build()) {
      var restartedAdapter = new DynamoReservationAdapter(restartedDb, new com.fasterxml.jackson.databind.ObjectMapper(),
          "execution-test-stock", "execution-test-reservations", "execution-test-execution-inbox", "execution-test-outbox");
      assertEquals(ReservationOutcome.Status.RESERVED, restartedAdapter.reserve(command).status());
    }

    assertEquals(2, stock.get(part).orElseThrow().balance());
    assertTrue(db.getItem(r -> r.tableName("execution-test-execution-inbox")
        .key(Map.of("eventId", AttributeValue.fromS(event.toString()))).consistentRead(true)).item().containsKey("eventId"));
    assertEquals(1, db.scan(r -> r.tableName("execution-test-outbox")
        .filterExpression("contains(payload, :causation)")
        .expressionAttributeValues(Map.of(":causation", AttributeValue.fromS(event.toString())))).items().size());
  }

  @Test
  void concurrentWorkOrdersCompeteForLastUnitAndFailureIsAtomic() throws Exception {
    UUID part = UUID.randomUUID(), extra = UUID.randomUUID();
    stock.adjust(part, 1);
    stock.adjust(extra, 0);
    UUID orderA = UUID.randomUUID(), orderB = UUID.randomUUID();
    UUID estimateA = UUID.randomUUID(), estimateB = UUID.randomUUID();
    try (var pool = Executors.newFixedThreadPool(2)) {
      var gate = new CountDownLatch(1);
      var tasks = List.of(
          pool.submit(() -> { gate.await(); publish("os-events.fifo", request(UUID.randomUUID(), orderA, estimateA, part, 1), orderA.toString(), UUID.randomUUID().toString(), null); return null; }),
          pool.submit(() -> { gate.await(); publish("os-events.fifo", request(UUID.randomUUID(), orderB, estimateB, part, 1), orderB.toString(), UUID.randomUUID().toString(), null); return null; }));
      gate.countDown();
      tasks.forEach(f -> { try { f.get(10, TimeUnit.SECONDS); } catch (Exception e) { throw new RuntimeException(e); } });
    }
    var a = receiveFor(orderA, estimateA, null);
    var b = receiveFor(orderB, estimateB, null);
    assertNotEquals(a.type, b.type);
    assertEquals(Set.of("parts.reserved", "parts.reservation-failed"), Set.of(a.type, b.type));
    assertEquals(0, stock.get(part).orElseThrow().balance());

    UUID estimate = UUID.randomUUID(), order = UUID.randomUUID();
    publish("os-events.fifo", request(UUID.randomUUID(), order, estimate, part, 1, extra, 1), order.toString(), UUID.randomUUID().toString(), null);
    var failure = receiveFor(order, estimate, "parts.reservation-failed");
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
    assertEquals("parts.reserved", receiveFor(workOrder, estimate, "parts.reserved").type);
    assertEquals(1, stock.get(part).orElseThrow().balance());

    UUID rejectionId = UUID.randomUUID();
    String release = envelope(rejectionId, "estimate.rejected", workOrder.toString(),
        "\"data\":{\"estimateId\":\"" + estimate + "\"}");
    publish("billing-events.fifo", release, workOrder.toString(), UUID.randomUUID().toString(), null);
    var released = receiveFor(workOrder, estimate, "parts.released");
    assertEquals("CUSTOMER_REJECTION", released.body.path("data").path("reason").asText());
    assertEquals(4, stock.get(part).orElseThrow().balance());
    publish("billing-events.fifo", envelope(UUID.randomUUID(), "estimate.expired", workOrder.toString(),
        "\"data\":{\"estimateId\":\"" + estimate + "\"}"), workOrder.toString(), UUID.randomUUID().toString(), null);
    assertEquals("parts.released", receiveFor(workOrder, estimate, "parts.released").type);
    assertEquals(4, stock.get(part).orElseThrow().balance());
  }

  @Test
  void expiredDecisionReleasesReservationOnceWithExpirationReason() throws Exception {
    UUID part = UUID.randomUUID(), workOrder = UUID.randomUUID(), estimate = UUID.randomUUID();
    UUID sagaId = UUID.randomUUID(), correlationId = UUID.randomUUID();
    UUID reservationEventId = UUID.randomUUID(), sentEventId = UUID.randomUUID();
    UUID expirationEventId = UUID.randomUUID();
    stock.adjust(part, 5);

    var reservation = new ReservePartsCommand(reservationEventId, workOrder, estimate, sagaId, correlationId,
        List.of(new PartQuantity(part, 3)), null);
    assertEquals(ReservationOutcome.Status.RESERVED, reservations.reserve(reservation).status());
    assertEquals(2, stock.get(part).orElseThrow().balance());

    String expired = "{\"eventId\":\"" + expirationEventId + "\",\"type\":\"estimate.expired\","
        + "\"version\":1,\"sagaId\":\"" + sagaId + "\",\"correlationId\":\"" + correlationId
        + "\",\"causationId\":\"" + sentEventId + "\",\"workOrderId\":\"" + workOrder
        + "\",\"occurredAt\":\"2026-12-06T12:00:00Z\",\"data\":{\"estimateId\":\"" + estimate
        + "\"}}";
    publish("billing-events.fifo", expired, workOrder.toString(), expirationEventId.toString(), null);

    var released = receiveFor(workOrder, estimate, "parts.released");
    assertEquals("ESTIMATE_EXPIRED", released.body.path("data").path("reason").asText());
    assertEquals(expirationEventId.toString(), released.body.path("causationId").asText());
    assertEquals(estimate.toString(), released.body.path("data").path("reservationId").asText());
    assertEquals(5, stock.get(part).orElseThrow().balance());
    assertEquals("RELEASED", db.getItem(r -> r.tableName("execution-test-reservations")
        .key(Map.of("reservationId", AttributeValue.fromS(estimate.toString()))).consistentRead(true))
        .item().get("status").s());

    var duplicate = new ReleasePartsCommand(expirationEventId, workOrder, estimate, sagaId, correlationId,
        "estimate.expired", "ESTIMATE_EXPIRED", null);
    assertEquals(ReservationOutcome.Status.RELEASED, reservations.release(duplicate).status());
    assertEquals(5, stock.get(part).orElseThrow().balance());
    var emitted = outboxEventsCausedBy(expirationEventId).stream()
        .filter(outboxEvent -> "parts.released".equals(outboxEvent.path("type").asText())).toList();
    assertEquals(1, emitted.size());
    assertEquals("ESTIMATE_EXPIRED", emitted.getFirst().path("data").path("reason").asText());
  }

  @Test
  void approvalEnqueuesReservedEstimateOnceAndPreservesDecisionContext() throws Exception {
    UUID part = UUID.randomUUID(), workOrder = UUID.randomUUID(), estimate = UUID.randomUUID();
    stock.adjust(part, 4);
    var reservation = reserve(UUID.randomUUID(), workOrder, estimate, new PartQuantity(part, 3));
    assertEquals(ReservationOutcome.Status.RESERVED, reservations.reserve(reservation).status());

    UUID decisionEvent = UUID.randomUUID();
    String traceparent = TRACEPARENT;
    String approval = envelope(decisionEvent, "estimate.approved", workOrder.toString(),
        "\"data\":{\"estimateId\":\"" + estimate + "\"}");
    publish("billing-events.fifo", approval, workOrder.toString(), decisionEvent.toString(), traceparent);

    var enqueued = receiveFor(workOrder, estimate, "execution.enqueued");
    assertEquals(decisionEvent.toString(), enqueued.body.path("causationId").asText());
    assertEquals(estimate.toString(), enqueued.body.path("data").path("reservationId").asText());
    assertEquals(estimate.toString(), enqueued.body.path("data").path("estimateId").asText());
    assertContinuesTrace(traceparent, enqueued.traceparent);
    assertEquals(1, stock.get(part).orElseThrow().balance());
    assertEquals("ENQUEUED", db.getItem(r -> r.tableName("execution-test-reservations")
        .key(Map.of("reservationId", AttributeValue.fromS(estimate.toString()))).consistentRead(true))
        .item().get("status").s());

    var duplicate = new EnqueueExecutionCommand(decisionEvent, workOrder, estimate,
        UUID.fromString(enqueued.body.path("sagaId").asText()),
        UUID.fromString(enqueued.body.path("correlationId").asText()), traceparent);
    assertEquals(ReservationOutcome.Status.ENQUEUED, reservations.enqueue(duplicate).status());
    assertEquals(1, stock.get(part).orElseThrow().balance());
    assertEquals(1, db.scan(r -> r.tableName("execution-test-outbox")
        .filterExpression("contains(payload, :causation)")
        .expressionAttributeValues(Map.of(":causation", AttributeValue.fromS(decisionEvent.toString()))))
        .items().size());
  }

  @Test
  void approvalWithoutReservationFailsWithoutInboxOrOutbox() {
    UUID decisionEvent = UUID.randomUUID(), workOrder = UUID.randomUUID(), estimate = UUID.randomUUID();
    var command = new EnqueueExecutionCommand(decisionEvent, workOrder, estimate,
        UUID.randomUUID(), UUID.randomUUID(), null);

    assertThrows(IllegalStateException.class, () -> reservations.enqueue(command));
    assertTrue(db.getItem(r -> r.tableName("execution-test-execution-inbox")
        .key(Map.of("eventId", AttributeValue.fromS(decisionEvent.toString()))).consistentRead(true))
        .item().isEmpty());
    assertTrue(db.scan(r -> r.tableName("execution-test-outbox")
        .filterExpression("contains(payload, :causation)")
        .expressionAttributeValues(Map.of(":causation", AttributeValue.fromS(decisionEvent.toString()))))
        .items().isEmpty());
  }

  @Test
  void rejectionAfterEnqueueCannotReleaseStock() {
    UUID part = UUID.randomUUID(), workOrder = UUID.randomUUID(), estimate = UUID.randomUUID();
    stock.adjust(part, 4);
    assertEquals(ReservationOutcome.Status.RESERVED,
        reservations.reserve(reserve(UUID.randomUUID(), workOrder, estimate, new PartQuantity(part, 3))).status());
    assertEquals(ReservationOutcome.Status.ENQUEUED,
        reservations.enqueue(new EnqueueExecutionCommand(UUID.randomUUID(), workOrder, estimate,
            UUID.randomUUID(), UUID.randomUUID(), null)).status());

    var rejection = release(UUID.randomUUID(), workOrder, estimate);
    assertThrows(software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException.class,
        () -> reservations.release(rejection));
    assertEquals(1, stock.get(part).orElseThrow().balance());
    assertEquals("ENQUEUED", db.getItem(r -> r.tableName("execution-test-reservations")
        .key(Map.of("reservationId", AttributeValue.fromS(estimate.toString()))).consistentRead(true))
        .item().get("status").s());
  }

  @Test
  void reservationReplayOwnershipAndReleasedEstimatePaths() {
    UUID part = UUID.randomUUID(), order = UUID.randomUUID(), estimate = UUID.randomUUID();
    stock.adjust(part, 5);
    UUID firstEvent = UUID.randomUUID();
    var first = reservations.reserve(reserve(firstEvent, order, estimate, new PartQuantity(part, 2)));
    assertEquals(ReservationOutcome.Status.RESERVED, first.status());
    assertEquals(3, stock.get(part).orElseThrow().balance());

    var replay = reservations.reserve(reserve(firstEvent, order, estimate, new PartQuantity(part, 2)));
    assertEquals(ReservationOutcome.Status.RESERVED, replay.status());
    assertEquals(3, stock.get(part).orElseThrow().balance());

    var sameEstimate = reservations.reserve(reserve(UUID.randomUUID(), order, estimate, new PartQuantity(part, 2)));
    assertEquals(ReservationOutcome.Status.RESERVED, sameEstimate.status());
    assertEquals(3, stock.get(part).orElseThrow().balance());
    assertThrows(IllegalStateException.class, () -> reservations.reserve(
        reserve(UUID.randomUUID(), UUID.randomUUID(), estimate, new PartQuantity(part, 1))));

    var release = reservations.release(release(UUID.randomUUID(), order, estimate));
    assertEquals(ReservationOutcome.Status.RELEASED, release.status());
    assertEquals(5, stock.get(part).orElseThrow().balance());
    var rejected = reservations.reserve(reserve(UUID.randomUUID(), order, estimate, new PartQuantity(part, 1)));
    assertEquals(ReservationOutcome.Status.REJECTED, rejected.status());
    assertEquals("RESERVATION_ALREADY_RELEASED", rejected.code());
    assertEquals(5, stock.get(part).orElseThrow().balance());
  }

  @Test
  void missingStockFailsAndDuplicatePartCreatedDoesNotResetBalance() {
    UUID order = UUID.randomUUID(), estimate = UUID.randomUUID();
    var missing = reservations.reserve(reserve(UUID.randomUUID(), order, estimate,
        new PartQuantity(UUID.randomUUID(), 1)));
    assertEquals(ReservationOutcome.Status.REJECTED, missing.status());
    assertEquals("INSUFFICIENT_PART_STOCK", missing.code());

    UUID part = UUID.randomUUID(), event = UUID.randomUUID();
    reservations.registerPart(new RegisterPartCommand(event, part));
    assertEquals(0, stock.get(part).orElseThrow().balance());
    stock.adjust(part, 4);
    reservations.registerPart(new RegisterPartCommand(event, part));
    assertEquals(4, stock.get(part).orElseThrow().balance());
    reservations.registerPart(new RegisterPartCommand(UUID.randomUUID(), part));
    assertEquals(4, stock.get(part).orElseThrow().balance());

    UUID releasedEstimate = UUID.randomUUID();
    assertEquals(ReservationOutcome.Status.RELEASED,
        reservations.release(release(UUID.randomUUID(), order, releasedEstimate)).status());
    assertEquals(ReservationOutcome.Status.RELEASED,
        reservations.release(release(UUID.randomUUID(), order, releasedEstimate)).status());
    assertEquals(4, stock.get(part).orElseThrow().balance());
  }

  @Test
  void queueKeepsEnqueueAgeWhileLaborCanBeRepeatedAndCompletionPublishesOnce() {
    UUID order = UUID.randomUUID(), estimate = UUID.randomUUID();
    var approved = new EnqueueExecutionCommand(UUID.randomUUID(), order, estimate,
        UUID.randomUUID(), UUID.randomUUID(), "00-abc-def-01");
    reservations.reserve(reserve(UUID.randomUUID(), order, estimate));
    reservations.enqueue(approved);
    var enqueuedEvent = outboxEventsCausedBy(approved.eventId()).stream()
        .filter(event -> "execution.enqueued".equals(event.path("type").asText())).findFirst().orElseThrow();
    var initialQueue = reservations.queue();
    assertTrue(initialQueue.stream().anyMatch(row -> row.workOrderId().equals(order)));
    String enqueuedAt = initialQueue.stream().filter(row -> row.workOrderId().equals(order)).findFirst().orElseThrow().enqueuedAt();

    var labor = new br.com.fiap.execution.application.ReservationPort.LaborEntry("Troca", new BigDecimal("25.50"), UUID.randomUUID());
    reservations.registerLabor(order, labor);
    reservations.registerLabor(order, labor);
    var afterLabor = reservations.queue().stream().filter(row -> row.workOrderId().equals(order)).findFirst().orElseThrow();
    assertEquals(enqueuedAt, afterLabor.enqueuedAt());
    assertEquals(2, afterLabor.labor().size());

    var completed = reservations.complete(order, new BigDecimal("51.00"));
    assertEquals("COMPLETED", completed.status());
    var event = outboxEventsFor(estimate, "execution.completed").getFirst();
    assertEquals(enqueuedEvent.path("eventId").asText(), event.path("causationId").asText());
    assertEquals(estimate.toString(), event.path("data").path("estimateId").asText());
    assertEquals(0, new BigDecimal("51.00").compareTo(event.path("data").path("finalAmount").decimalValue()));
    assertEquals("COMPLETED", reservations.complete(order, new BigDecimal("51.00")).status());
    assertEquals(ReservationOutcome.Status.ENQUEUED, reservations.enqueue(approved).status());
    assertEquals(1, outboxEventsFor(estimate, "execution.completed").size());
  }

  @Test
  void completionWithoutFinalAmountOmitsItAndInvalidAmountIsRejected() {
    UUID order = UUID.randomUUID(), estimate = UUID.randomUUID();
    reservations.reserve(reserve(UUID.randomUUID(), order, estimate));
    reservations.enqueue(new EnqueueExecutionCommand(UUID.randomUUID(), order, estimate,
        UUID.randomUUID(), UUID.randomUUID(), null));
    var service = new br.com.fiap.execution.application.ReservationService(reservations);
    assertThrows(IllegalArgumentException.class, () -> service.complete(order, BigDecimal.ZERO));
    assertEquals("ENQUEUED", reservations.queue().stream().filter(row -> row.workOrderId().equals(order))
        .findFirst().orElseThrow().status());
    service.complete(order, null);
    var event = outboxEventsFor(estimate, "execution.completed").getFirst();
    assertFalse(event.path("data").has("finalAmount"));
    assertEquals(1, outboxEventsFor(estimate, "execution.completed").size());
  }

  @Test
  void concurrentRedeliveryOfSameEventChangesStockOnlyOnce() throws Exception {
    UUID part = UUID.randomUUID(), order = UUID.randomUUID(), estimate = UUID.randomUUID();
    stock.adjust(part, 4);
    UUID event = UUID.randomUUID();
    var command = reserve(event, order, estimate, new PartQuantity(part, 3));
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(() -> { start.await(); return reservations.reserve(command); });
      var duplicate = pool.submit(() -> { start.await(); return reservations.reserve(command); });
      start.countDown();
      assertEquals(ReservationOutcome.Status.RESERVED, first.get(10, TimeUnit.SECONDS).status());
      assertEquals(ReservationOutcome.Status.RESERVED, duplicate.get(10, TimeUnit.SECONDS).status());
    }
    assertEquals(1, stock.get(part).orElseThrow().balance());

    UUID releaseEvent = UUID.randomUUID();
    var release = release(releaseEvent, order, estimate);
    assertEquals(ReservationOutcome.Status.RELEASED, reservations.release(release).status());
    assertEquals(ReservationOutcome.Status.RELEASED, reservations.release(release).status());
    assertEquals(4, stock.get(part).orElseThrow().balance());
    assertEquals(1, outboxEventsCausedBy(releaseEvent).stream()
        .filter(outboxEvent -> "parts.released".equals(outboxEvent.path("type").asText())).count());
    assertTrue(outboxEventsCausedBy(releaseEvent).stream()
        .filter(outboxEvent -> "parts.released".equals(outboxEvent.path("type").asText()))
        .allMatch(outboxEvent -> "CUSTOMER_REJECTION".equals(outboxEvent.path("data").path("reason").asText())));
  }

  private List<com.fasterxml.jackson.databind.JsonNode> outboxEventsCausedBy(UUID causationId) {
    return db.scan(r -> r.tableName("execution-test-outbox").consistentRead(true)
        .filterExpression("contains(payload, :causation)")
        .expressionAttributeValues(Map.of(":causation", AttributeValue.fromS(causationId.toString()))))
        .items().stream().map(item -> {
          try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(item.get("payload").s());
          } catch (java.io.IOException exception) {
            throw new IllegalStateException(exception);
          }
        }).toList();
  }

  private List<com.fasterxml.jackson.databind.JsonNode> outboxEventsFor(UUID estimateId, String type) {
    return db.scan(r -> r.tableName("execution-test-outbox").consistentRead(true)
        .filterExpression("eventType = :type")
        .expressionAttributeValues(Map.of(":type", AttributeValue.fromS(type))))
        .items().stream().map(item -> {
          try { return new com.fasterxml.jackson.databind.ObjectMapper().readTree(item.get("payload").s()); }
          catch (java.io.IOException exception) { throw new IllegalStateException(exception); }
        }).filter(event -> estimateId.toString().equals(event.path("data").path("estimateId").asText())).toList();
  }

  private ReservePartsCommand reserve(UUID event, UUID order, UUID estimate, PartQuantity... parts) {
    return new ReservePartsCommand(event, order, estimate, UUID.randomUUID(), UUID.randomUUID(),
        List.of(parts), "00-abc-def-01");
  }

  private ReleasePartsCommand release(UUID event, UUID order, UUID estimate) {
    return new ReleasePartsCommand(event, order, estimate, UUID.randomUUID(), UUID.randomUUID(),
        "estimate.rejected", "CUSTOMER_REJECTION", null);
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
  private Event receiveFor(UUID workOrder, UUID estimate, String type) throws Exception {
    return receive(event -> workOrder.toString().equals(event.body.path("workOrderId").asText())
        && estimate.toString().equals(event.body.path("data").path("estimateId").asText())
        && (type == null || type.equals(event.type)));
  }

  private Event receive(String... expectedTypes) throws Exception {
    var expected = Set.of(expectedTypes);
    return receive(event -> expected.contains(event.type));
  }

  private Event receive(java.util.function.Predicate<Event> matches) throws Exception {
    for (Event event : unmatchedResponses) {
      if (matches.test(event) && unmatchedResponses.remove(event)) return event;
    }
    String endpoint = TestResources.endpoint;
    String queue = endpoint + "/queue/us-east-1/000000000000/assert-events.fifo";
    try (var sqs = SqsClient.builder().endpointOverride(java.net.URI.create(endpoint)).region(Region.US_EAST_1)
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build()) {
      long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (System.nanoTime() < deadline) {
        var messages = sqs.receiveMessage(r -> r.queueUrl(queue).waitTimeSeconds(1).messageAttributeNames("All")).messages();
        if (!messages.isEmpty()) {
          Message message = messages.get(0);
          sqs.deleteMessage(r -> r.queueUrl(queue).receiptHandle(message.receiptHandle()));
          var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
          var body = mapper.readTree(message.body());
          var event = new Event(body.path("type").asText(), Optional.ofNullable(message.messageAttributes().get("traceparent")).map(value -> value.stringValue()).orElse(null), body);
          if (matches.test(event)) return event;
          unmatchedResponses.add(event);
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
