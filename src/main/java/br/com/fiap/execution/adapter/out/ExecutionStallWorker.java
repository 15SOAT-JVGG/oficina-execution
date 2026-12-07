package br.com.fiap.execution.adapter.out;

import br.com.fiap.execution.application.ReservationService;
import io.quarkus.logging.Log;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Duration;
import java.time.Instant;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
public class ExecutionStallWorker {
  private static final String FAILURE_REASON = "Execution stopped making progress before completion";

  private final ReservationService reservations;
  private final Duration timeout;

  public ExecutionStallWorker(ReservationService reservations,
      @ConfigProperty(name = "execution.events.stall-timeout", defaultValue = "PT24H") Duration timeout) {
    this.reservations = reservations;
    this.timeout = timeout;
  }

  @Scheduled(every = "${execution.events.stall-scan-interval:PT1M}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void scheduledScan() {
    int failed = scan();
    if (failed > 0) {
      Log.warnf("Moved %d stalled execution(s) to manual review", failed);
    }
  }

  public int scan() {
    if (timeout.isZero() || timeout.isNegative()) {
      throw new IllegalStateException("Execution stall timeout must be positive");
    }
    return reservations.failStalledExecutions(Instant.now().minus(timeout), FAILURE_REASON);
  }
}
