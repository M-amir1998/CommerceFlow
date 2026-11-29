package io.github.mamir1998.commerceflow.payment.adapter.in.web;

import io.github.mamir1998.commerceflow.payment.application.PaymentRepository;
import io.github.mamir1998.commerceflow.payment.application.PaymentRepository.LedgerLine;
import io.github.mamir1998.commerceflow.payment.domain.PaymentOperation;
import java.util.List;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only operator view of an order's payment operations and ledger (role {@code
 * operations-admin}; OIDC enforcement arrives in milestone 9, until then loopback only). There is
 * deliberately no endpoint that edits payment state.
 */
@RestController
@RequestMapping("/api/v1/admin/payments")
class PaymentAdminController {

  private final PaymentRepository repository;

  PaymentAdminController(PaymentRepository repository) {
    this.repository = repository;
  }

  record OperationView(
      UUID operationId,
      String kind,
      String status,
      long amountMinor,
      String currency,
      String providerReference,
      String failureReason,
      int attempts,
      boolean escalated) {
    static OperationView from(PaymentOperation op) {
      return new OperationView(
          op.operationId(),
          op.kind().name(),
          op.status().name(),
          op.amountMinor(),
          op.currency(),
          op.providerReference().orElse(null),
          op.failureReason().orElse(null),
          op.attempts(),
          op.escalatedAt().isPresent());
    }
  }

  record OrderPayments(UUID orderId, List<OperationView> operations, List<LedgerLine> ledger) {}

  @GetMapping("/{orderId}")
  @Transactional(readOnly = true)
  OrderPayments get(@PathVariable UUID orderId) {
    return new OrderPayments(
        orderId,
        repository.findByOrder(orderId).stream().map(OperationView::from).toList(),
        repository.ledgerOf(orderId));
  }
}
