package br.com.fiap.execution.adapter.in;

import br.com.fiap.execution.application.ReservationPort;
import br.com.fiap.execution.application.ReservationService;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@Path("/execution")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class ExecutionResource {
  @Inject ReservationService service;

  @GET
  @Path("/queue")
  @RolesAllowed({"ADMIN", "MECHANIC"})
  public List<ReservationPort.ExecutionSummary> queue() {
    return service.queue();
  }

  @POST
  @Path("/work-orders/{id}/services")
  @RolesAllowed({"ADMIN", "MECHANIC"})
  public ReservationPort.ExecutionSummary registerLabor(@PathParam("id") UUID workOrderId, LaborRequest request) {
    if (request == null || request.description() == null || request.description().isBlank()
        || request.price() == null || request.price().signum() <= 0) {
      throw new BadRequestException("description and a price greater than zero are required");
    }
    return service.registerLabor(workOrderId,
        new ReservationPort.LaborEntry(request.description().trim(), request.price(), request.serviceItemId()));
  }

  @PATCH
  @Path("/work-orders/{id}/close")
  @RolesAllowed({"ADMIN", "MECHANIC"})
  public ReservationPort.ExecutionSummary complete(@PathParam("id") UUID workOrderId, CloseRequest request) {
    try {
      return service.complete(workOrderId, request == null ? null : request.finalValue());
    } catch (IllegalArgumentException exception) {
      throw new BadRequestException(exception.getMessage());
    }
  }

  @POST
  @Path("/work-orders/{id}/failure")
  @RolesAllowed({"ADMIN", "MECHANIC"})
  public ReservationPort.ExecutionSummary fail(@PathParam("id") UUID workOrderId, FailureRequest request) {
    try {
      return service.failExecution(workOrderId, request == null ? null : request.reason());
    } catch (IllegalArgumentException exception) {
      throw new BadRequestException(exception.getMessage());
    } catch (IllegalStateException exception) {
      throw new WebApplicationException(exception.getMessage(), jakarta.ws.rs.core.Response.Status.CONFLICT);
    }
  }

  public record LaborRequest(String description, BigDecimal price, UUID serviceItemId) {}

  public record CloseRequest(BigDecimal finalValue) {}

  public record FailureRequest(String reason) {}
}
