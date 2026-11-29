package io.github.mamir1998.commerceflow.product.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.mamir1998.commerceflow.product.application.ProductCommands.CreateProduct;
import io.github.mamir1998.commerceflow.product.application.ProductCommands.UpdateProduct;
import io.github.mamir1998.commerceflow.product.domain.DomainValidationException;
import io.github.mamir1998.commerceflow.product.domain.Money;
import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.mamir1998.commerceflow.product.domain.ProductStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ProductCatalogServiceTest {

  private static final Instant NOW = Instant.parse("2026-03-01T12:00:00Z");
  private static final CatalogProperties PROPERTIES = new CatalogProperties("EUR", 20, 100, 1000);

  private InMemoryProductStore store;
  private ProductCatalogService service;
  private final List<Object> events = new ArrayList<>();

  @BeforeEach
  void setUp() {
    store = new InMemoryProductStore();
    AtomicLong sequence = new AtomicLong();
    IdGenerator ids = () -> new UUID(0, sequence.incrementAndGet());
    events.clear();
    service =
        new ProductCatalogService(
            store, PROPERTIES, Clock.fixed(NOW, ZoneOffset.UTC), ids, events::add);
  }

  @Test
  void onlyRealChangesPublishProductChanged() {
    Product mug = createMug();
    assertThat(events).as("a new product has no cache entry to evict").isEmpty();

    Product renamed =
        service.update(mug.id(), mug.version(), new UpdateProduct("Red mug", 1299, "EUR"));
    Product inactive = service.deactivate(mug.id(), renamed.version());
    service.deactivate(mug.id(), inactive.version());

    assertThat(events)
        .as("rename and first deactivation; the repeated deactivation changes nothing")
        .containsExactly(new ProductChanged(mug.id()), new ProductChanged(mug.id()));
  }

  private Product createMug() {
    return service.create(new CreateProduct("mug-01", "Blue mug", 1299, "EUR"));
  }

  @Test
  void createsActiveProductWithNormalizedSkuServerTimestampAndGeneratedId() {
    Product created = createMug();

    assertThat(created.id()).isEqualTo(new UUID(0, 1));
    assertThat(created.sku().value()).isEqualTo("MUG-01");
    assertThat(created.price()).isEqualTo(Money.ofMinor(1299, "EUR"));
    assertThat(created.status()).isEqualTo(ProductStatus.ACTIVE);
    assertThat(created.createdAt()).isEqualTo(NOW);
  }

  @Test
  void rejectsDuplicateSkuEvenWithDifferentSpelling() {
    createMug();

    assertThatThrownBy(() -> service.create(new CreateProduct("MUG-01", "Other", 100, "EUR")))
        .isInstanceOf(DuplicateSkuException.class);
    assertThat(store.size()).isEqualTo(1);
  }

  @Test
  void rejectsCurrenciesOtherThanTheConfiguredOne() {
    assertThatThrownBy(() -> service.create(new CreateProduct("MUG-01", "Mug", 100, "USD")))
        .isInstanceOf(UnsupportedCurrencyException.class)
        .extracting(e -> ((CatalogException) e).code())
        .isEqualTo("CURRENCY_NOT_SUPPORTED");
  }

  @Test
  void rejectsNonPositivePricesThroughTheDomainRule() {
    assertThatThrownBy(() -> service.create(new CreateProduct("MUG-01", "Mug", 0, "EUR")))
        .isInstanceOf(DomainValidationException.class);
  }

  @Test
  void updateWithCurrentVersionSucceedsAndIncrementsVersion() {
    Product created = createMug();

    Product updated = service.update(created.id(), 0, new UpdateProduct("Red mug", 1499, "EUR"));

    assertThat(updated.name()).isEqualTo("Red mug");
    assertThat(updated.price().minorUnits()).isEqualTo(1499);
    assertThat(updated.version()).isEqualTo(1);
  }

  @Test
  void updateWithStaleVersionIsRejectedAndChangesNothing() {
    Product created = createMug();
    service.update(created.id(), 0, new UpdateProduct("Red mug", 1499, "EUR"));

    assertThatThrownBy(
            () -> service.update(created.id(), 0, new UpdateProduct("Green mug", 999, "EUR")))
        .isInstanceOf(StaleVersionException.class);
    assertThat(service.get(created.id()).name()).isEqualTo("Red mug");
  }

  @Test
  void deactivateIsIdempotentAndDoesNotBumpVersionWhenAlreadyInactive() {
    Product created = createMug();

    Product inactive = service.deactivate(created.id(), 0);
    Product again = service.deactivate(created.id(), inactive.version());

    assertThat(inactive.status()).isEqualTo(ProductStatus.INACTIVE);
    assertThat(inactive.version()).isEqualTo(1);
    assertThat(again.version()).isEqualTo(1);
  }

  @Test
  void unknownIdsAndSkusAreNotFound() {
    assertThatThrownBy(() -> service.get(UUID.randomUUID()))
        .isInstanceOf(ProductNotFoundException.class);
    assertThatThrownBy(() -> service.getBySku("NOPE-1"))
        .isInstanceOf(ProductNotFoundException.class);
  }
}
