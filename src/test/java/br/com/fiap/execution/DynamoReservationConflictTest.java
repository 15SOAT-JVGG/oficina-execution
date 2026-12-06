package br.com.fiap.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import br.com.fiap.execution.adapter.out.DynamoReservationAdapter;
import br.com.fiap.execution.application.command.ReleasePartsCommand;
import br.com.fiap.execution.application.command.ReservationOutcome;
import br.com.fiap.execution.application.command.ReservePartsCommand;
import br.com.fiap.execution.domain.PartQuantity;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;

class DynamoReservationConflictTest {
  @Test
  void reservationConflictReturnsExistingReservationWithoutDecrementingAgain() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    UUID order = UUID.randomUUID(), estimate = UUID.randomUUID(), part = UUID.randomUUID();
    Map<String, AttributeValue> reserved = reservation(order, "RESERVED", part);
    sequenceReads(db, List.of(Map.of(), Map.of(), Map.of(), reserved));
    doAnswer(invocation -> {
      throw TransactionCanceledException.builder().message("Another event reserved this estimate").build();
    }).when(db).transactWriteItems(any(Consumer.class));
    when(db.putItem(any(Consumer.class))).thenReturn(PutItemResponse.builder().build());
    var adapter = adapter(db);

    var result = adapter.reserve(new ReservePartsCommand(UUID.randomUUID(), order, estimate, UUID.randomUUID(),
        UUID.randomUUID(), List.of(new PartQuantity(part, 2)), null));

    assertEquals(ReservationOutcome.Status.RESERVED, result.status());
  }

  @Test
  void releaseConflictThatAlreadyCommittedWritesReleaseConfirmation() {
    DynamoDbClient db = mock(DynamoDbClient.class);
    UUID order = UUID.randomUUID(), estimate = UUID.randomUUID(), part = UUID.randomUUID();
    sequenceReads(db, List.of(Map.of(), reservation(order, "RESERVED", part), Map.of(),
        reservation(order, "RELEASED", part)));
    var transactionCalls = new AtomicInteger();
    doAnswer(invocation -> {
      if (transactionCalls.getAndIncrement() == 0) {
        throw TransactionCanceledException.builder().message("Concurrent release won").build();
      }
      return TransactWriteItemsResponse.builder().build();
    }).when(db).transactWriteItems(any(Consumer.class));
    var adapter = adapter(db);

    var result = adapter.release(new ReleasePartsCommand(UUID.randomUUID(), order, estimate, UUID.randomUUID(),
        UUID.randomUUID(), "estimate.rejected", "CUSTOMER_REJECTION", null));

    assertEquals(ReservationOutcome.Status.RELEASED, result.status());
    assertEquals(2, transactionCalls.get());
  }

  private DynamoReservationAdapter adapter(DynamoDbClient db) {
    return new DynamoReservationAdapter(db, new ObjectMapper(), "stock", "reservations", "inbox", "outbox");
  }

  private void sequenceReads(DynamoDbClient db, List<Map<String, AttributeValue>> items) {
    var index = new AtomicInteger();
    when(db.getItem(any(Consumer.class))).thenAnswer(invocation -> {
      @SuppressWarnings("unchecked")
      Consumer<GetItemRequest.Builder> request = invocation.getArgument(0);
      var builder = GetItemRequest.builder();
      request.accept(builder);
      int current = index.getAndIncrement();
      return GetItemResponse.builder().item(items.get(current)).build();
    });
  }

  private Map<String, AttributeValue> reservation(UUID order, String status, UUID part) {
    return Map.of(
        "workOrderId", AttributeValue.fromS(order.toString()),
        "status", AttributeValue.fromS(status),
        "parts", AttributeValue.fromL(List.of(AttributeValue.fromM(Map.of(
            "partId", AttributeValue.fromS(part.toString()), "quantity", AttributeValue.fromN("2"))))));
  }
}
