package br.com.fiap.execution.adapter.out;

import br.com.fiap.execution.application.ReservationPort;
import br.com.fiap.execution.application.command.EnqueueExecutionCommand;
import br.com.fiap.execution.application.command.ReleasePartsCommand;
import br.com.fiap.execution.application.command.RegisterPartCommand;
import br.com.fiap.execution.application.command.ReservationOutcome;
import br.com.fiap.execution.application.command.ReservePartsCommand;
import br.com.fiap.execution.domain.PartQuantity;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;

@ApplicationScoped
public class DynamoReservationAdapter implements ReservationPort {
  private static final String INSUFFICIENT_CODE = "INSUFFICIENT_PART_STOCK";
  private static final String INSUFFICIENT_MESSAGE = "One or more parts have insufficient stock";

  private final DynamoDbClient db;
  private final ObjectMapper mapper;
  private final String stockTable;
  private final String reservationTable;
  private final String inboxTable;
  private final String outboxTable;

  @Inject
  public DynamoReservationAdapter(
      DynamoDbClient db,
      ObjectMapper mapper,
      @ConfigProperty(name = "execution.dynamo.table") String stockTable,
      @ConfigProperty(name = "execution.dynamo.reservations-table") String reservationTable,
      @ConfigProperty(name = "execution.dynamo.inbox-table") String inboxTable,
      @ConfigProperty(name = "execution.dynamo.outbox-table") String outboxTable) {
    this.db = db;
    this.mapper = mapper;
    this.stockTable = stockTable;
    this.reservationTable = reservationTable;
    this.inboxTable = inboxTable;
    this.outboxTable = outboxTable;
  }

  @Override
  public ReservationOutcome reserve(ReservePartsCommand command) {
    if (processed(command.eventId())) {
      return findOutcome(command.estimateId(), command.workOrderId());
    }
    var existing = getReservation(command.estimateId());
    if (existing != null) {
      verifyOwner(existing, command.workOrderId());
      if ("RESERVED".equals(value(existing, "status"))) {
        recordInbox(command.eventId(), command.workOrderId(), "work-order.estimate-submission-requested");
        return outcome(command.estimateId(), command.workOrderId(), ReservationOutcome.Status.RESERVED, null, null);
      }
      return writeOutcome(command.eventId(), command.workOrderId(), command.estimateId(), command.sagaId(),
          command.correlationId(), command.traceparent(), ReservationOutcome.Status.REJECTED,
          "RESERVATION_ALREADY_RELEASED", "The estimate reservation was already released");
    }

    var parts = combine(command.parts());
    var outcome = outcome(command.estimateId(), command.workOrderId(), ReservationOutcome.Status.RESERVED, null, null);
    var request = new ArrayList<TransactWriteItem>();
    for (PartQuantity part : parts) {
      request.add(TransactWriteItem.builder().update(Update.builder()
          .tableName(stockTable).key(stockKey(part.partId()))
          .updateExpression("SET balance = balance - :quantity")
          .conditionExpression("attribute_exists(partId) AND balance >= :quantity")
          .expressionAttributeValues(Map.of(":quantity", number(part.quantity())))
          .build()).build());
    }
    request.add(TransactWriteItem.builder().put(Put.builder().tableName(reservationTable)
        .item(reservationItem(command.estimateId(), command.workOrderId(), "RESERVED", parts))
        .conditionExpression("attribute_not_exists(reservationId)").build()).build());
    request.add(inboxPut(command.eventId(), command.workOrderId(), "work-order.estimate-submission-requested"));
    request.add(outboxPut(command.workOrderId(), command.estimateId(), command.eventId(), command.sagaId(),
        command.correlationId(), command.traceparent(), outcome));
    try {
      db.transactWriteItems(r -> r.transactItems(request));
      return outcome;
    } catch (TransactionCanceledException exception) {
      if (processed(command.eventId())) {
        return findOutcome(command.estimateId(), command.workOrderId());
      }
      existing = getReservation(command.estimateId());
      if (existing != null) {
        verifyOwner(existing, command.workOrderId());
        recordInbox(command.eventId(), command.workOrderId(), "work-order.estimate-submission-requested");
        if ("RESERVED".equals(value(existing, "status"))) {
          return outcome;
        }
      }
      if (parts.stream().anyMatch(part -> !hasStock(part))) {
        return writeOutcome(command.eventId(), command.workOrderId(), command.estimateId(), command.sagaId(),
            command.correlationId(), command.traceparent(), ReservationOutcome.Status.REJECTED,
            INSUFFICIENT_CODE, INSUFFICIENT_MESSAGE);
      }
      throw exception;
    }
  }

  @Override
  public ReservationOutcome enqueue(EnqueueExecutionCommand command) {
    if (processed(command.eventId())) {
      return findOutcome(command.estimateId(), command.workOrderId());
    }
    var existing = getReservation(command.estimateId());
    if (existing == null) {
      throw new IllegalStateException("Cannot enqueue execution without a reservation");
    }
    verifyOwner(existing, command.workOrderId());
    String status = value(existing, "status");
    if ("ENQUEUED".equals(status)) {
      recordInbox(command.eventId(), command.workOrderId(), "estimate.approved");
      return outcome(command.estimateId(), command.workOrderId(), ReservationOutcome.Status.ENQUEUED, null, null);
    }
    if (!"RESERVED".equals(status)) {
      throw new IllegalStateException("Cannot enqueue execution from reservation status " + status);
    }

    var enqueued = outcome(command.estimateId(), command.workOrderId(), ReservationOutcome.Status.ENQUEUED, null, null);
    UUID enqueuedEventId = UUID.randomUUID();
    String enqueuedAt = Instant.now().toString();
    try {
      db.transactWriteItems(r -> r.transactItems(
          TransactWriteItem.builder().update(Update.builder().tableName(reservationTable)
              .key(reservationKey(command.estimateId()))
              .updateExpression("SET #status = :enqueued, updatedAt = :updatedAt, enqueuedAt = :enqueuedAt, "
                  + "enqueuedEventId = :enqueuedEventId, sagaId = :sagaId, correlationId = :correlationId"
                  + (command.traceparent() == null || command.traceparent().isBlank() ? "" : ", traceparent = :traceparent"))
              .conditionExpression("#status = :reserved")
              .expressionAttributeNames(Map.of("#status", "status"))
              .expressionAttributeValues(enqueueValues(command, enqueuedEventId, enqueuedAt))
              .build()).build(),
          inboxPut(command.eventId(), command.workOrderId(), "estimate.approved"),
          outboxPut(command.workOrderId(), command.estimateId(), command.eventId(), command.sagaId(),
              command.correlationId(), command.traceparent(), enqueued, null, enqueuedEventId)));
      return enqueued;
    } catch (TransactionCanceledException exception) {
      if (processed(command.eventId())) {
        return findOutcome(command.estimateId(), command.workOrderId());
      }
      existing = getReservation(command.estimateId());
      if (existing != null) {
        verifyOwner(existing, command.workOrderId());
        if ("ENQUEUED".equals(value(existing, "status"))) {
          recordInbox(command.eventId(), command.workOrderId(), "estimate.approved");
          return enqueued;
        }
      }
      throw exception;
    }
  }

  @Override
  public ReservationOutcome release(ReleasePartsCommand command) {
    if (processed(command.eventId())) {
      return findOutcome(command.estimateId(), command.workOrderId());
    }
    var existing = getReservation(command.estimateId());
    if (existing != null) {
      verifyOwner(existing, command.workOrderId());
      if ("RELEASED".equals(value(existing, "status"))) {
        return writeReleasedOutcome(command);
      }
    }

    List<PartQuantity> parts = existing == null ? List.of() : readParts(existing);
    var released = outcome(command.estimateId(), command.workOrderId(), ReservationOutcome.Status.RELEASED, null, null);
    var request = new ArrayList<TransactWriteItem>();
    if (existing == null) {
      request.add(TransactWriteItem.builder().put(Put.builder().tableName(reservationTable)
          .item(reservationItem(command.estimateId(), command.workOrderId(), "RELEASED", parts))
          .conditionExpression("attribute_not_exists(reservationId)").build()).build());
    } else {
      for (PartQuantity part : parts) {
        request.add(TransactWriteItem.builder().update(Update.builder()
            .tableName(stockTable).key(stockKey(part.partId()))
            .updateExpression("SET balance = if_not_exists(balance, :zero) + :quantity")
            .conditionExpression("attribute_exists(partId)")
            .expressionAttributeValues(Map.of(":zero", number(0), ":quantity", number(part.quantity())))
            .build()).build());
      }
      request.add(TransactWriteItem.builder().update(Update.builder().tableName(reservationTable)
          .key(reservationKey(command.estimateId())).updateExpression("SET #status = :released")
          .conditionExpression("#status = :reserved")
          .expressionAttributeNames(Map.of("#status", "status"))
          .expressionAttributeValues(Map.of(":released", string("RELEASED"), ":reserved", string("RESERVED")))
          .build()).build());
    }
    request.add(inboxPut(command.eventId(), command.workOrderId(), command.eventType()));
    request.add(outboxPut(command.workOrderId(), command.estimateId(), command.eventId(), command.sagaId(),
        command.correlationId(), command.traceparent(), released, command.reason()));
    try {
      db.transactWriteItems(r -> r.transactItems(request));
      return released;
    } catch (TransactionCanceledException exception) {
      if (processed(command.eventId())) {
        return findOutcome(command.estimateId(), command.workOrderId());
      }
      existing = getReservation(command.estimateId());
      if (existing != null && "RELEASED".equals(value(existing, "status"))) {
        return writeReleasedOutcome(command);
      }
      throw exception;
    }
  }

  private ReservationOutcome writeReleasedOutcome(ReleasePartsCommand command) {
    var result = outcome(command.estimateId(), command.workOrderId(), ReservationOutcome.Status.RELEASED, null, null);
    try {
      db.transactWriteItems(r -> r.transactItems(
          inboxPut(command.eventId(), command.workOrderId(), command.eventType()),
          outboxPut(command.workOrderId(), command.estimateId(), command.eventId(), command.sagaId(),
              command.correlationId(), command.traceparent(), result, command.reason())));
    } catch (TransactionCanceledException exception) {
      if (!processed(command.eventId())) throw exception;
    }
    return result;
  }

  @Override
  public void registerPart(RegisterPartCommand command) {
    if (processed(command.eventId())) {
      return;
    }
    var item = new HashMap<String, AttributeValue>();
    item.put("partId", string(command.partId().toString()));
    item.put("balance", number(0));
    try {
      db.transactWriteItems(r -> r.transactItems(
          TransactWriteItem.builder().put(Put.builder().tableName(stockTable).item(item)
              .conditionExpression("attribute_not_exists(partId)").build()).build(),
          inboxPut(command.eventId(), null, "part.created")));
    } catch (TransactionCanceledException exception) {
      if (processed(command.eventId())) {
        return;
      }
      recordInbox(command.eventId(), null, "part.created");
    }
  }

  @Override
  public List<ExecutionSummary> queue() {
    return scanAll(reservationTable).stream()
        .filter(item -> "ENQUEUED".equals(value(item, "status")) || "IN_PROGRESS".equals(value(item, "status")))
        .sorted(Comparator.comparing(item -> value(item, "enqueuedAt")))
        .map(this::summary).toList();
  }

  @Override
  public ExecutionSummary registerLabor(UUID workOrderId, LaborEntry labor) {
    var reservation = findActiveExecution(workOrderId);
    var entry = new HashMap<String, AttributeValue>();
    entry.put("description", string(labor.description()));
    entry.put("price", AttributeValue.fromN(labor.price().toPlainString()));
    if (labor.serviceItemId() != null) entry.put("serviceItemId", string(labor.serviceItemId().toString()));
    entry.put("registeredAt", string(Instant.now().toString()));
    String now = Instant.now().toString();
    db.updateItem(r -> r.tableName(reservationTable).key(reservationKey(UUID.fromString(value(reservation, "estimateId"))))
        .updateExpression("SET labor = list_append(if_not_exists(labor, :empty), :entry), #status = :inProgress, "
            + "startedAt = if_not_exists(startedAt, :now), updatedAt = :now")
        .conditionExpression("#status = :enqueued OR #status = :inProgress")
        .expressionAttributeNames(Map.of("#status", "status"))
        .expressionAttributeValues(Map.of(":empty", AttributeValue.fromL(List.of()),
            ":entry", AttributeValue.fromL(List.of(AttributeValue.fromM(entry))), ":now", string(now),
            ":enqueued", string("ENQUEUED"), ":inProgress", string("IN_PROGRESS"))));
    return summary(getReservation(UUID.fromString(value(reservation, "estimateId"))));
  }

  @Override
  public ExecutionSummary complete(UUID workOrderId, BigDecimal finalAmount) {
    var reservation = findByWorkOrder(workOrderId);
    String status = value(reservation, "status");
    if ("COMPLETED".equals(status)) return summary(reservation);
    if (!"ENQUEUED".equals(status) && !"IN_PROGRESS".equals(status)) {
      throw new IllegalStateException("Execution is not active");
    }
    UUID estimateId = UUID.fromString(value(reservation, "estimateId"));
    UUID causationId = UUID.fromString(value(reservation, "enqueuedEventId"));
    UUID sagaId = UUID.fromString(value(reservation, "sagaId"));
    UUID correlationId = UUID.fromString(value(reservation, "correlationId"));
    String traceparent = reservation.containsKey("traceparent") ? value(reservation, "traceparent") : null;
    Instant now = Instant.now();
    try {
      db.transactWriteItems(r -> r.transactItems(
          TransactWriteItem.builder().update(Update.builder().tableName(reservationTable)
              .key(reservationKey(estimateId)).updateExpression("SET #status = :completed, updatedAt = :now")
              .conditionExpression("#status = :expectedStatus")
              .expressionAttributeNames(Map.of("#status", "status"))
              .expressionAttributeValues(Map.of(":completed", string("COMPLETED"), ":expectedStatus", string(status),
                  ":now", string(now.toString()))).build()).build(),
          completionOutboxPut(workOrderId, estimateId, causationId, sagaId, correlationId, traceparent, finalAmount, now)));
      return summary(getReservation(estimateId));
    } catch (TransactionCanceledException exception) {
      reservation = getReservation(estimateId);
      if (reservation != null && "COMPLETED".equals(value(reservation, "status"))) return summary(reservation);
      throw exception;
    }
  }

  @Override
  public ExecutionSummary failExecution(UUID workOrderId, String reason) {
    var reservation = findByWorkOrder(workOrderId);
    String status = value(reservation, "status");
    if ("FAILED".equals(status)) return summary(reservation);
    if (!"IN_PROGRESS".equals(status)) throw new IllegalStateException("Only an in-progress execution can fail");
    UUID estimateId = UUID.fromString(value(reservation, "estimateId"));
    UUID causationId = UUID.fromString(value(reservation, "enqueuedEventId"));
    UUID sagaId = UUID.fromString(value(reservation, "sagaId"));
    UUID correlationId = UUID.fromString(value(reservation, "correlationId"));
    String traceparent = reservation.containsKey("traceparent") ? value(reservation, "traceparent") : null;
    Instant now = Instant.now();
    try {
      db.transactWriteItems(r -> r.transactItems(
          TransactWriteItem.builder().update(Update.builder().tableName(reservationTable)
              .key(reservationKey(estimateId)).updateExpression("SET #status = :failed, failureReason = :reason, updatedAt = :now")
              .conditionExpression("#status = :inProgress")
              .expressionAttributeNames(Map.of("#status", "status"))
              .expressionAttributeValues(Map.of(":failed", string("FAILED"), ":inProgress", string("IN_PROGRESS"),
                  ":reason", string(reason), ":now", string(now.toString()))).build()).build(),
          failureOutboxPut(workOrderId, estimateId, causationId, sagaId, correlationId, traceparent, reason, now)));
      return summary(getReservation(estimateId));
    } catch (TransactionCanceledException exception) {
      reservation = getReservation(estimateId);
      if (reservation != null && "FAILED".equals(value(reservation, "status"))) return summary(reservation);
      throw exception;
    }
  }

  @Override
  public int failStalledExecutions(Instant updatedBefore, String reason) {
    int failed = 0;
    for (var item : scanAll(reservationTable)) {
      if ("IN_PROGRESS".equals(value(item, "status"))
          && Instant.parse(value(item, "updatedAt")).isBefore(updatedBefore)) {
        failExecution(UUID.fromString(value(item, "workOrderId")), reason);
        failed++;
      }
    }
    return failed;
  }

  private Map<String, AttributeValue> findActiveExecution(UUID workOrderId) {
    var item = findByWorkOrder(workOrderId);
    String status = value(item, "status");
    if (!"ENQUEUED".equals(status) && !"IN_PROGRESS".equals(status)) {
      throw new IllegalStateException("Execution is not active");
    }
    return item;
  }

  private Map<String, AttributeValue> findByWorkOrder(UUID workOrderId) {
    return scanAll(reservationTable).stream()
        .filter(item -> workOrderId.toString().equals(value(item, "workOrderId")))
        .filter(item -> !"RELEASED".equals(value(item, "status"))).findFirst()
        .orElseThrow(() -> new IllegalStateException("Execution not found"));
  }

  private List<Map<String, AttributeValue>> scanAll(String table) {
    var items = new ArrayList<Map<String, AttributeValue>>();
    Map<String, AttributeValue> startKey = null;
    do {
      var builder = ScanRequest.builder().tableName(table).consistentRead(true);
      if (startKey != null) builder.exclusiveStartKey(startKey);
      var page = db.scan(builder.build());
      items.addAll(page.items());
      startKey = page.lastEvaluatedKey();
    } while (startKey != null && !startKey.isEmpty());
    return items;
  }

  private ExecutionSummary summary(Map<String, AttributeValue> item) {
    var labor = item.getOrDefault("labor", AttributeValue.fromL(List.of())).l().stream().map(AttributeValue::m)
        .map(entry -> new LaborEntry(value(entry, "description"), new BigDecimal(entry.get("price").n()),
            entry.containsKey("serviceItemId") ? UUID.fromString(value(entry, "serviceItemId")) : null)).toList();
    return new ExecutionSummary(UUID.fromString(value(item, "workOrderId")), UUID.fromString(value(item, "estimateId")),
        value(item, "status"), item.containsKey("enqueuedAt") ? value(item, "enqueuedAt") : "", labor,
        item.containsKey("failureReason") ? value(item, "failureReason") : null);
  }

  private TransactWriteItem failureOutboxPut(UUID workOrderId, UUID estimateId, UUID causationId, UUID sagaId,
      UUID correlationId, String traceparent, String reason, Instant now) {
    UUID eventId = UUID.randomUUID();
    ObjectNode root = mapper.createObjectNode();
    root.put("eventId", eventId.toString()); root.put("type", "execution.failed"); root.put("version", 1);
    root.put("sagaId", sagaId.toString()); root.put("correlationId", correlationId.toString());
    root.put("causationId", causationId.toString()); root.put("workOrderId", workOrderId.toString());
    root.put("occurredAt", now.toString());
    ObjectNode data = root.putObject("data"); data.put("estimateId", estimateId.toString());
    data.put("code", "EXECUTION_FAILED"); data.put("reason", reason);
    try {
      String payload = mapper.writeValueAsString(root);
      var item = new HashMap<String, AttributeValue>();
      item.put("eventId", string(eventId.toString())); item.put("workOrderId", string(workOrderId.toString()));
      item.put("eventType", string("execution.failed")); item.put("payload", string(payload));
      item.put("createdAt", string(now.toString())); item.put("published", AttributeValue.fromBool(false));
      if (traceparent != null && !traceparent.isBlank()) item.put("traceparent", string(traceparent));
      return TransactWriteItem.builder().put(Put.builder().tableName(outboxTable).item(item)
          .conditionExpression("attribute_not_exists(eventId)").build()).build();
    } catch (JsonProcessingException exception) {
      throw new IllegalStateException("Could not serialize Execution failure event", exception);
    }
  }

  private TransactWriteItem completionOutboxPut(UUID workOrderId, UUID estimateId, UUID causationId, UUID sagaId,
      UUID correlationId, String traceparent, BigDecimal finalAmount, Instant now) {
    UUID eventId = UUID.randomUUID();
    ObjectNode root = mapper.createObjectNode();
    root.put("eventId", eventId.toString()); root.put("type", "execution.completed"); root.put("version", 1);
    root.put("sagaId", sagaId.toString()); root.put("correlationId", correlationId.toString());
    root.put("causationId", causationId.toString()); root.put("workOrderId", workOrderId.toString());
    root.put("occurredAt", now.toString());
    ObjectNode data = root.putObject("data"); data.put("estimateId", estimateId.toString());
    if (finalAmount != null) data.put("finalAmount", finalAmount);
    try {
      String payload = mapper.writeValueAsString(root);
      var item = new HashMap<String, AttributeValue>();
      item.put("eventId", string(eventId.toString())); item.put("workOrderId", string(workOrderId.toString()));
      item.put("eventType", string("execution.completed")); item.put("payload", string(payload));
      item.put("createdAt", string(now.toString())); item.put("published", AttributeValue.fromBool(false));
      if (traceparent != null && !traceparent.isBlank()) item.put("traceparent", string(traceparent));
      return TransactWriteItem.builder().put(Put.builder().tableName(outboxTable).item(item)
          .conditionExpression("attribute_not_exists(eventId)").build()).build();
    } catch (JsonProcessingException exception) {
      throw new IllegalStateException("Could not serialize Execution completion event", exception);
    }
  }

  private ReservationOutcome writeOutcome(
      UUID eventId, UUID workOrderId, UUID estimateId, UUID sagaId, UUID correlationId, String traceparent,
      ReservationOutcome.Status status, String code, String message) {
    var result = outcome(estimateId, workOrderId, status, code, message);
    try {
      db.transactWriteItems(r -> r.transactItems(
          inboxPut(eventId, workOrderId, "work-order.estimate-submission-requested"),
          outboxPut(workOrderId, estimateId, eventId, sagaId, correlationId, traceparent, result)));
    } catch (TransactionCanceledException exception) {
      if (!processed(eventId)) {
        throw exception;
      }
    }
    return result;
  }

  private boolean hasStock(PartQuantity part) {
    var item = db.getItem(r -> r.tableName(stockTable).key(stockKey(part.partId())).consistentRead(true)).item();
    return item != null && !item.isEmpty() && Long.parseLong(item.get("balance").n()) >= part.quantity();
  }

  private boolean processed(UUID eventId) {
    var item = db.getItem(r -> r.tableName(inboxTable).key(inboxKey(eventId)).consistentRead(true)).item();
    return item != null && !item.isEmpty();
  }

  private void recordInbox(UUID eventId, UUID workOrderId, String type) {
    try {
      db.putItem(r -> r.tableName(inboxTable).item(inboxItem(eventId, workOrderId, type))
          .conditionExpression("attribute_not_exists(eventId)"));
    } catch (software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException ignored) {
      // Another delivery already committed this event.
    }
  }

  private ReservationOutcome findOutcome(UUID estimateId, UUID workOrderId) {
    var item = getReservation(estimateId);
    if (item != null) {
      return switch (value(item, "status")) {
        case "RELEASED" -> outcome(estimateId, workOrderId, ReservationOutcome.Status.RELEASED, null, null);
        case "ENQUEUED" -> outcome(estimateId, workOrderId, ReservationOutcome.Status.ENQUEUED, null, null);
        case "COMPLETED" -> outcome(estimateId, workOrderId, ReservationOutcome.Status.ENQUEUED, null, null);
        default -> outcome(estimateId, workOrderId, ReservationOutcome.Status.RESERVED, null, null);
      };
    }
    return outcome(estimateId, workOrderId, ReservationOutcome.Status.RESERVED, null, null);
  }

  private Map<String, AttributeValue> getReservation(UUID estimateId) {
    var item = db.getItem(r -> r.tableName(reservationTable).key(reservationKey(estimateId)).consistentRead(true)).item();
    return item == null || item.isEmpty() ? null : item;
  }

  private void verifyOwner(Map<String, AttributeValue> reservation, UUID workOrderId) {
    if (!workOrderId.toString().equals(value(reservation, "workOrderId"))) {
      throw new IllegalStateException("Reservation id is already bound to another work order");
    }
  }

  private List<PartQuantity> combine(List<PartQuantity> items) {
    var amounts = new java.util.TreeMap<UUID, Long>();
    items.forEach(item -> amounts.merge(item.partId(), item.quantity(), Math::addExact));
    return amounts.entrySet().stream().map(entry -> new PartQuantity(entry.getKey(), entry.getValue())).toList();
  }

  private List<PartQuantity> readParts(Map<String, AttributeValue> item) {
    return item.getOrDefault("parts", AttributeValue.fromL(List.of())).l().stream()
        .map(value -> value.m()).map(value -> new PartQuantity(UUID.fromString(value.get("partId").s()),
            Long.parseLong(value.get("quantity").n()))).toList();
  }

  private Map<String, AttributeValue> reservationItem(UUID estimateId, UUID workOrderId, String status,
      List<PartQuantity> parts) {
    var item = new HashMap<String, AttributeValue>();
    item.put("reservationId", string(estimateId.toString()));
    item.put("estimateId", string(estimateId.toString()));
    item.put("workOrderId", string(workOrderId.toString()));
    item.put("status", string(status));
    item.put("parts", AttributeValue.fromL(parts.stream().map(part -> AttributeValue.fromM(Map.of(
        "partId", string(part.partId().toString()), "quantity", number(part.quantity())))).toList()));
    item.put("updatedAt", string(Instant.now().toString()));
    return item;
  }

  private TransactWriteItem inboxPut(UUID eventId, UUID workOrderId, String type) {
    return TransactWriteItem.builder().put(Put.builder().tableName(inboxTable)
        .item(inboxItem(eventId, workOrderId, type)).conditionExpression("attribute_not_exists(eventId)")
        .build()).build();
  }

  private Map<String, AttributeValue> inboxItem(UUID eventId, UUID workOrderId, String type) {
    var item = new HashMap<String, AttributeValue>();
    item.put("eventId", string(eventId.toString()));
    if (workOrderId != null) {
      item.put("workOrderId", string(workOrderId.toString()));
    }
    item.put("eventType", string(type));
    item.put("receivedAt", string(Instant.now().toString()));
    return item;
  }

  private TransactWriteItem outboxPut(UUID workOrderId, UUID estimateId, UUID causationId, UUID sagaId,
      UUID correlationId, String traceparent, ReservationOutcome outcome) {
    return outboxPut(workOrderId, estimateId, causationId, sagaId, correlationId, traceparent, outcome, null);
  }

  private TransactWriteItem outboxPut(UUID workOrderId, UUID estimateId, UUID causationId, UUID sagaId,
      UUID correlationId, String traceparent, ReservationOutcome outcome, String reason) {
    return outboxPut(workOrderId, estimateId, causationId, sagaId, correlationId, traceparent, outcome, reason,
        UUID.randomUUID());
  }

  private TransactWriteItem outboxPut(UUID workOrderId, UUID estimateId, UUID causationId, UUID sagaId,
      UUID correlationId, String traceparent, ReservationOutcome outcome, String reason, UUID eventId) {
    String type = switch (outcome.status()) {
      case RESERVED -> "parts.reserved";
      case ENQUEUED -> "execution.enqueued";
      case REJECTED -> "parts.reservation-failed";
      case RELEASED -> "parts.released";
    };
    ObjectNode root = mapper.createObjectNode();
    root.put("eventId", eventId.toString());
    root.put("type", type);
    root.put("version", 1);
    root.put("sagaId", sagaId.toString());
    root.put("correlationId", correlationId.toString());
    root.put("causationId", causationId.toString());
    root.put("workOrderId", workOrderId.toString());
    root.put("occurredAt", Instant.now().toString());
    ObjectNode data = root.putObject("data");
    data.put("reservationId", estimateId.toString());
    data.put("estimateId", estimateId.toString());
    if (outcome.code() != null) {
      data.put("code", outcome.code());
      data.put("message", outcome.message());
    }
    if (reason != null) {
      data.put("reason", reason);
    }
    String payload;
    try {
      payload = mapper.writeValueAsString(root);
    } catch (JsonProcessingException exception) {
      throw new IllegalStateException("Could not serialize Execution event", exception);
    }
    var item = new HashMap<String, AttributeValue>();
    item.put("eventId", string(eventId.toString()));
    item.put("workOrderId", string(workOrderId.toString()));
    item.put("eventType", string(type));
    item.put("payload", string(payload));
    item.put("createdAt", string(Instant.now().toString()));
    item.put("published", AttributeValue.fromBool(false));
    if (traceparent != null && !traceparent.isBlank()) {
      item.put("traceparent", string(traceparent));
    }
    return TransactWriteItem.builder().put(Put.builder().tableName(outboxTable).item(item)
        .conditionExpression("attribute_not_exists(eventId)").build()).build();
  }

  private Map<String, AttributeValue> enqueueValues(EnqueueExecutionCommand command, UUID enqueuedEventId,
      String enqueuedAt) {
    var values = new HashMap<String, AttributeValue>();
    values.put(":enqueued", string("ENQUEUED")); values.put(":reserved", string("RESERVED"));
    values.put(":updatedAt", string(enqueuedAt)); values.put(":enqueuedAt", string(enqueuedAt));
    values.put(":enqueuedEventId", string(enqueuedEventId.toString())); values.put(":sagaId", string(command.sagaId().toString()));
    values.put(":correlationId", string(command.correlationId().toString()));
    if (command.traceparent() != null && !command.traceparent().isBlank()) values.put(":traceparent", string(command.traceparent()));
    return values;
  }

  private Map<String, AttributeValue> stockKey(UUID partId) {
    return Map.of("partId", string(partId.toString()));
  }

  private Map<String, AttributeValue> reservationKey(UUID estimateId) {
    return Map.of("reservationId", string(estimateId.toString()));
  }

  private Map<String, AttributeValue> inboxKey(UUID eventId) {
    return Map.of("eventId", string(eventId.toString()));
  }

  private ReservationOutcome outcome(UUID estimateId, UUID workOrderId, ReservationOutcome.Status status,
      String code, String message) {
    return new ReservationOutcome(estimateId, estimateId, workOrderId, status, code, message);
  }

  private static String value(Map<String, AttributeValue> item, String name) {
    return item.get(name).s();
  }

  private static AttributeValue string(String value) {
    return AttributeValue.fromS(value);
  }

  private static AttributeValue number(long value) {
    return AttributeValue.fromN(Long.toString(value));
  }
}
