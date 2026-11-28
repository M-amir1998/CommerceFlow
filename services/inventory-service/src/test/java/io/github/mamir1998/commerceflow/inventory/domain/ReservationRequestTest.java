package io.github.mamir1998.commerceflow.inventory.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ReservationRequestTest {

  private static final UUID ORDER = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
  private static final Instant DEADLINE = Instant.parse("2026-06-01T10:15:00Z");

  private static ReservationLine line(String sku, int qty) {
    return new ReservationLine(Sku.of(sku), qty);
  }

  @Test
  void normalizationSortsBySkuAndMergesDuplicates() {
    ReservationRequest request =
        ReservationRequest.normalize(
            ORDER, List.of(line("zeta-1", 1), line("ALPHA-1", 2), line("zeta-1", 4)), DEADLINE);

    assertThat(request.lines()).containsExactly(line("ALPHA-1", 2), line("ZETA-1", 5));
    assertThat(request.skus()).extracting(Sku::value).containsExactly("ALPHA-1", "ZETA-1");
  }

  @Test
  void requestsInDifferentClientOrderAreEqualAfterNormalization() {
    ReservationRequest ab =
        ReservationRequest.normalize(ORDER, List.of(line("A-01", 1), line("B-01", 2)), DEADLINE);
    ReservationRequest ba =
        ReservationRequest.normalize(ORDER, List.of(line("B-01", 2), line("A-01", 1)), DEADLINE);

    assertThat(ab).isEqualTo(ba);
    assertThat(ab.sameLinesAs(ba.lines())).isTrue();
    assertThat(ab.sameLinesAs(List.of(line("A-01", 1)))).isFalse();
  }

  @Test
  void mergedQuantityIsStillBounded() {
    assertThatThrownBy(
            () ->
                ReservationRequest.normalize(
                    ORDER, List.of(line("A-01", 600), line("A-01", 600)), DEADLINE))
        .isInstanceOf(DomainValidationException.class);
  }

  @Test
  void needsBetweenOneAndFiftyDistinctSkus() {
    assertThatThrownBy(() -> ReservationRequest.normalize(ORDER, List.of(), DEADLINE))
        .isInstanceOf(DomainValidationException.class);
    List<ReservationLine> many = new ArrayList<>();
    for (int i = 0; i < 51; i++) {
      many.add(line(String.format("SKU-%03d", i), 1));
    }
    assertThatThrownBy(() -> ReservationRequest.normalize(ORDER, many, DEADLINE))
        .isInstanceOf(DomainValidationException.class);
  }

  @Test
  void lineQuantitiesAreBounded() {
    assertThatThrownBy(() -> line("A-01", 0)).isInstanceOf(DomainValidationException.class);
    assertThatThrownBy(() -> line("A-01", 1001)).isInstanceOf(DomainValidationException.class);
  }

  @Test
  void stockLevelEnforcesItsInvariant() {
    assertThat(new StockLevel(5, 2).available()).isEqualTo(3);
    assertThat(new StockLevel(5, 2).canReserve(3)).isTrue();
    assertThat(new StockLevel(5, 2).canReserve(4)).isFalse();
    assertThat(new StockLevel(5, 2).canReserve(0)).isFalse();
    assertThatThrownBy(() -> new StockLevel(1, 2)).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new StockLevel(-1, 0)).isInstanceOf(IllegalStateException.class);
  }
}
