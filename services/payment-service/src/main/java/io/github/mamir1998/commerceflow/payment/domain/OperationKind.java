package io.github.mamir1998.commerceflow.payment.domain;

/** The four simulated payment operations. */
public enum OperationKind {
  /** Reserve the amount on the (simulated) customer account. */
  AUTHORIZE,
  /** Take an authorized amount. At most once per authorization. */
  CAPTURE,
  /** Cancel an authorization that was not captured. */
  VOID,
  /** Return captured money. The sum of refunds never exceeds the capture. */
  REFUND
}
