package io.github.mamir1998.commerceflow.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class RecipientsTest {

  @Test
  void customerAddressIsStableSyntheticAndDoesNotRevealTheReference() {
    String a = Recipients.forCustomer("3f1c9a52-subject");

    assertThat(a).isEqualTo(Recipients.forCustomer("3f1c9a52-subject"));
    assertThat(a).matches("customer-[0-9a-f]{12}@example\\.invalid").doesNotContain("3f1c9a52");
    assertThat(Recipients.forCustomer("other")).isNotEqualTo(a);
  }

  @Test
  void blankReferenceIsRejected() {
    assertThatThrownBy(() -> Recipients.forCustomer(" "))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void keyIsPerOrderAndKind() {
    UUID order = UUID.randomUUID();
    assertThat(NotificationKind.ORDER_CONFIRMED.keyFor(order))
        .isEqualTo(order + ":ORDER_CONFIRMED")
        .isNotEqualTo(NotificationKind.ORDER_FAILED.keyFor(order));
  }
}
