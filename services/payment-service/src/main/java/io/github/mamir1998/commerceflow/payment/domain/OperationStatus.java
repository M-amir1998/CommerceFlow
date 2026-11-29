package io.github.mamir1998.commerceflow.payment.domain;

/**
 * Status of a payment operation.
 *
 * <ul>
 *   <li>{@code PENDING}: intent stored before the provider call; the call may be in flight or the
 *       process may have crashed during it. Never treated as failed: the reconciler asks the
 *       provider.
 *   <li>{@code UNKNOWN}: the provider call ended ambiguously (timeout). The provider may or may not
 *       have applied it. Never retried blindly: reconcile by operation id first.
 *   <li>{@code SUCCEEDED}, {@code DECLINED}, {@code FAILED}: settled, never changed again.
 * </ul>
 */
public enum OperationStatus {
  PENDING,
  UNKNOWN,
  SUCCEEDED,
  DECLINED,
  FAILED;

  public boolean isSettled() {
    return this == SUCCEEDED || this == DECLINED || this == FAILED;
  }
}
