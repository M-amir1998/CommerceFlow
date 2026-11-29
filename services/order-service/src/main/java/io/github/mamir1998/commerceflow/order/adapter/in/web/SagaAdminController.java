package io.github.mamir1998.commerceflow.order.adapter.in.web;

import io.github.mamir1998.commerceflow.order.application.OrderExceptions.OrderNotFoundException;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga;
import io.github.mamir1998.commerceflow.order.application.saga.SagaCoordinator;
import io.github.mamir1998.commerceflow.order.application.saga.SagaCoordinator.RetryResult;
import io.github.mamir1998.commerceflow.order.application.saga.SagaRepository;
import io.github.mamir1998.commerceflow.order.application.saga.SagaRepository.AuditEntry;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator view and safe actions on a checkout saga (role {@code operations-admin}). Inspection
 * shows state, operation ids, outstanding compensations, deadlines and the audit trail. The only
 * action is "retry", which re-sends the pending commands with their original operation ids; there
 * is deliberately no endpoint that sets a state.
 */
@RestController
@RequestMapping("/api/v1/admin/orders/{orderId}/saga")
class SagaAdminController {

  private final SagaRepository sagas;
  private final SagaCoordinator coordinator;

  SagaAdminController(SagaRepository sagas, SagaCoordinator coordinator) {
    this.sagas = sagas;
    this.coordinator = coordinator;
  }

  record SagaView(
      UUID orderId,
      String state,
      UUID authorizationOperationId,
      UUID captureOperationId,
      UUID voidOperationId,
      List<String> pendingCompensations,
      int stepAttempts,
      Instant stepDeadlineAt,
      String failureReason,
      String reviewNote,
      List<String> waitingFor,
      List<AuditEntry> audit) {}

  @GetMapping
  // Not read-only: the view takes the same row lock as writers, for a consistent snapshot.
  @Transactional
  SagaView inspect(@PathVariable UUID orderId) {
    var record = sagas.lock(orderId).orElseThrow(() -> new OrderNotFoundException(orderId));
    var s = record.saga();
    return new SagaView(
        orderId,
        s.state().name(),
        s.authorizationId().orElse(null),
        s.captureId().orElse(null),
        s.voidId().orElse(null),
        s.pending().stream().map(Enum::name).sorted().toList(),
        s.stepAttempts(),
        record.stepDeadlineAt().orElse(null),
        s.failureReason().orElse(null),
        s.reviewNote().orElse(null),
        CheckoutSaga.currentSteps(s).stream().map(Enum::name).toList(),
        sagas.auditTrail(orderId));
  }

  @PostMapping("/retry")
  ResponseEntity<RetryResult> retry(@PathVariable UUID orderId, Authentication auth) {
    RetryResult result = coordinator.retry(orderId, auth.getName());
    return ResponseEntity.status(result.resent() ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT)
        .body(result);
  }
}
