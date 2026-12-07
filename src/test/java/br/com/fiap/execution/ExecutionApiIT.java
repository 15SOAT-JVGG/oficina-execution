package br.com.fiap.execution;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import br.com.fiap.execution.adapter.out.DynamoReservationAdapter;
import br.com.fiap.execution.application.command.EnqueueExecutionCommand;
import br.com.fiap.execution.application.command.ReservePartsCommand;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.jwt.build.Jwt;
import jakarta.inject.Inject;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

@QuarkusTest
@QuarkusTestResource(TestResources.class)
class ExecutionApiIT {
  @Inject DynamoReservationAdapter reservations;
  @Inject DynamoDbClient db;

  @Test
  void authenticatedQueueLaborAndCloseUseExecutionAndPublishOnce() {
    UUID workOrder = UUID.randomUUID();
    UUID estimate = UUID.randomUUID();
    UUID approvalEvent = UUID.randomUUID();
    var reserve = new ReservePartsCommand(UUID.randomUUID(), workOrder, estimate, UUID.randomUUID(),
        UUID.randomUUID(), java.util.List.of(), null);
    reservations.reserve(reserve);
    reservations.enqueue(new EnqueueExecutionCommand(approvalEvent, workOrder, estimate, UUID.randomUUID(),
        UUID.randomUUID(), null));
    String token = Jwt.issuer("oficina-api").upn("mechanic").groups(Set.of("MECHANIC"))
        .sign(TestResources.privateKey);

    given().get("/execution/queue").then().statusCode(401);
    given().auth().oauth2(token).get("/execution/queue").then().statusCode(200)
        .body("find { it.workOrderId == '%s' }.status".formatted(workOrder), org.hamcrest.Matchers.equalTo("ENQUEUED"));
    given().auth().oauth2(token).contentType("application/json").body("null")
        .post("/execution/work-orders/" + workOrder + "/services").then().statusCode(400);
    given().auth().oauth2(token).contentType("application/json").body(Map.of("price", 5))
        .post("/execution/work-orders/" + workOrder + "/services").then().statusCode(400);
    given().auth().oauth2(token).contentType("application/json").body(Map.of("description", "  ", "price", 5))
        .post("/execution/work-orders/" + workOrder + "/services").then().statusCode(400);
    given().auth().oauth2(token).contentType("application/json").body(Map.of("description", "Reparo"))
        .post("/execution/work-orders/" + workOrder + "/services").then().statusCode(400);
    given().auth().oauth2(token).contentType("application/json").body(Map.of("description", "Reparo", "price", 0))
        .post("/execution/work-orders/" + workOrder + "/services").then().statusCode(400);
    given().auth().oauth2(token).contentType("application/json").body(Map.of("description", "Reparo", "price", 25.5))
        .post("/execution/work-orders/" + workOrder + "/services").then().statusCode(200).body("labor.size()", org.hamcrest.Matchers.equalTo(1));
    UUID serviceItemId = UUID.randomUUID();
    given().auth().oauth2(token).contentType("application/json")
        .body(Map.of("description", "Alinhamento", "price", 15.0, "serviceItemId", serviceItemId))
        .post("/execution/work-orders/" + workOrder + "/services").then().statusCode(200)
        .body("labor.size()", org.hamcrest.Matchers.equalTo(2))
        .body("labor[1].serviceItemId", org.hamcrest.Matchers.equalTo(serviceItemId.toString()));
    given().auth().oauth2(token).contentType("application/json").body(Map.of("finalValue", 0))
        .patch("/execution/work-orders/" + workOrder + "/close").then().statusCode(400);
    given().auth().oauth2(token).contentType("application/json").body(Map.of("finalValue", 125.50))
        .patch("/execution/work-orders/" + workOrder + "/close").then().statusCode(200).body("status", org.hamcrest.Matchers.equalTo("COMPLETED"));
    given().auth().oauth2(token).contentType("application/json").body(Map.of())
        .patch("/execution/work-orders/" + workOrder + "/close").then().statusCode(200);

    long count = db.scan(r -> r.tableName("execution-test-outbox").consistentRead(true)
        .filterExpression("eventType = :type")
        .expressionAttributeValues(Map.of(":type", AttributeValue.fromS("execution.completed"))))
        .items().stream().filter(item -> {
          try { return new ObjectMapper().readTree(item.get("payload").s()).path("workOrderId").asText().equals(workOrder.toString()); }
          catch (Exception e) { throw new IllegalStateException(e); }
        }).count();
    assertEquals(1, count);
  }

  @Test
  void failedExecutionRequiresProgressAndPublishesFailureOnce() {
    UUID workOrder = UUID.randomUUID();
    UUID estimate = UUID.randomUUID();
    String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    reservations.reserve(new ReservePartsCommand(UUID.randomUUID(), workOrder, estimate, UUID.randomUUID(),
        UUID.randomUUID(), java.util.List.of(), traceparent));
    reservations.enqueue(new EnqueueExecutionCommand(UUID.randomUUID(), workOrder, estimate, UUID.randomUUID(),
        UUID.randomUUID(), traceparent));
    String token = Jwt.issuer("oficina-api").upn("mechanic").groups(Set.of("MECHANIC"))
        .sign(TestResources.privateKey);
    String path = "/execution/work-orders/" + workOrder + "/failure";

    given().contentType("application/json").body("{}").post(path).then().statusCode(401);
    given().auth().oauth2(token).contentType("application/json").body(Map.of("reason", "Falha no reparo"))
        .post(path).then().statusCode(409);
    given().auth().oauth2(token).contentType("application/json").body("null")
        .post(path).then().statusCode(400);
    given().auth().oauth2(token).contentType("application/json").body(Map.of("reason", "  "))
        .post(path).then().statusCode(400);

    reservations.registerLabor(workOrder, new br.com.fiap.execution.application.ReservationPort.LaborEntry(
        "Inspecao", new java.math.BigDecimal("10.00"), null));
    given().auth().oauth2(token).contentType("application/json").body(Map.of("reason", "Falha no reparo"))
        .post(path).then().statusCode(200).body("status", org.hamcrest.Matchers.equalTo("FAILED"))
        .body("failureReason", org.hamcrest.Matchers.equalTo("Falha no reparo"));
    given().auth().oauth2(token).contentType("application/json").body(Map.of("reason", "outra falha"))
        .post(path).then().statusCode(200).body("failureReason", org.hamcrest.Matchers.equalTo("Falha no reparo"));

    var failures = db.scan(r -> r.tableName("execution-test-outbox").consistentRead(true)
        .filterExpression("eventType = :type")
        .expressionAttributeValues(Map.of(":type", AttributeValue.fromS("execution.failed"))))
        .items().stream().filter(item -> {
          try {
            return new ObjectMapper().readTree(item.get("payload").s()).path("workOrderId").asText()
                .equals(workOrder.toString());
          } catch (Exception exception) {
            throw new IllegalStateException(exception);
          }
        }).toList();
    assertEquals(1, failures.size());
    assertEquals(traceparent, failures.get(0).get("traceparent").s());
  }

  @Test
  void stallsOnlyInProgressExecutionsOlderThanCutoff() {
    UUID staleOrder = UUID.randomUUID();
    UUID staleEstimate = UUID.randomUUID();
    reservations.reserve(new ReservePartsCommand(UUID.randomUUID(), staleOrder, staleEstimate, UUID.randomUUID(),
        UUID.randomUUID(), java.util.List.of(), null));
    reservations.enqueue(new EnqueueExecutionCommand(UUID.randomUUID(), staleOrder, staleEstimate,
        UUID.randomUUID(), UUID.randomUUID(), null));
    reservations.registerLabor(staleOrder, new br.com.fiap.execution.application.ReservationPort.LaborEntry(
        "Inspecao", new java.math.BigDecimal("10.00"), null));
    db.updateItem(r -> r.tableName("execution-test-reservations")
        .key(Map.of("reservationId", AttributeValue.fromS(staleEstimate.toString())))
        .updateExpression("SET updatedAt = :old")
        .expressionAttributeValues(Map.of(":old", AttributeValue.fromS("1999-01-01T00:00:00Z"))));

    assertEquals(1, reservations.failStalledExecutions(java.time.Instant.parse("2000-01-01T00:00:00Z"),
        "Execution stopped making progress before completion"));
    assertEquals("FAILED", db.getItem(r -> r.tableName("execution-test-reservations")
        .key(Map.of("reservationId", AttributeValue.fromS(staleEstimate.toString())))
        .consistentRead(true)).item().get("status").s());
  }
}
