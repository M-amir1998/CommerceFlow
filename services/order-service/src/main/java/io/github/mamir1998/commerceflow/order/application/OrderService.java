package io.github.mamir1998.commerceflow.order.application;

import io.github.mamir1998.commerceflow.contracts.events.MessageType;
import io.github.mamir1998.commerceflow.contracts.events.OrderMessages;
import io.github.mamir1998.commerceflow.messaging.OutboxMessage;
import io.github.mamir1998.commerceflow.order.application.CatalogPort.PriceQuote;
import io.github.mamir1998.commerceflow.order.application.OrderExceptions.IdempotencyConflictException;
import io.github.mamir1998.commerceflow.order.application.OrderExceptions.InvalidPageSizeException;
import io.github.mamir1998.commerceflow.order.application.OrderExceptions.OrderNotFoundException;
import io.github.mamir1998.commerceflow.order.application.OrderExceptions.ProductsUnavailableException;
import io.github.mamir1998.commerceflow.order.application.OrderRepository.IdempotencyRecord;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga;
import io.github.mamir1998.commerceflow.order.application.saga.SagaMessages;
import io.github.mamir1998.commerceflow.order.application.saga.SagaProperties;
import io.github.mamir1998.commerceflow.order.application.saga.SagaRepository;
import io.github.mamir1998.commerceflow.order.domain.IdempotencyKey;
import io.github.mamir1998.commerceflow.order.domain.Order;
import io.github.mamir1998.commerceflow.order.domain.OrderLine;
import io.github.mamir1998.commerceflow.order.domain.OrderRequest;
import io.github.mamir1998.commerceflow.order.domain.OrderState;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Order use cases.
 *
 * <h2>Placing an order idempotently</h2>
 *
 * <ol>
 *   <li>Canonicalize the request and hash it; hash the Idempotency-Key.
 *   <li>Fast path: if this customer already used the key, return that order (same request) or 409
 *       (different request), without calling the catalog.
 *   <li>Read prices from the catalog, outside any transaction (HTTP must never hold a database
 *       connection or lock).
 *   <li>One transaction: claim the key ({@code ON CONFLICT DO NOTHING}), insert the order with its
 *       frozen prices, and insert the {@code OrderPlaced} outbox message. If another request
 *       claimed the key first, this transaction inserts nothing and returns the winner's order.
 * </ol>
 *
 * The client gets {@code 202 Accepted}: the order exists durably in PENDING, and the checkout saga
 * (milestone 8) drives it to an outcome asynchronously. A client that timed out can retry with the
 * same key and will never create a second order.
 */
@Service
public class OrderService {

  private static final Logger log = LoggerFactory.getLogger(OrderService.class);

  private final OrderRepository repository;
  private final CatalogPort catalog;
  private final TransactionTemplate tx;
  private final OrderProperties properties;
  private final Clock clock;
  private final IdGenerator ids;
  private final SagaRepository sagas;
  private final SagaMessages sagaMessages;
  private final SagaProperties sagaProperties;

  public OrderService(
      OrderRepository repository,
      CatalogPort catalog,
      TransactionTemplate tx,
      OrderProperties properties,
      Clock clock,
      IdGenerator ids,
      SagaRepository sagas,
      SagaMessages sagaMessages,
      SagaProperties sagaProperties) {
    this.repository = repository;
    this.catalog = catalog;
    this.tx = tx;
    this.properties = properties;
    this.clock = clock;
    this.ids = ids;
    this.sagas = sagas;
    this.sagaMessages = sagaMessages;
    this.sagaProperties = sagaProperties;
  }

  /**
   * @param order the order created by this call, or by an earlier call with the same key
   * @param replayed true if the order already existed (idempotent retry)
   */
  public record PlaceOrderResult(Order order, boolean replayed) {}

  public PlaceOrderResult place(Requester customer, IdempotencyKey key, OrderRequest request) {
    String keyHash = key.hash();
    String requestHash = request.fingerprint();

    Optional<PlaceOrderResult> earlier =
        tx.execute(status -> replayIfKnown(customer.subject(), keyHash, requestHash));
    if (earlier.isPresent()) {
      return earlier.get();
    }

    List<OrderLine> lines = priceLines(request);
    Instant now = now();
    // The saga starts in the same transaction as the order: it is stored directly in RESERVING,
    // together with its first command, so no placed order can be left without a running saga.
    Order order =
        Order.place(ids.newId(), customer.subject(), lines, now)
            .transitionTo(OrderState.RESERVING, now);
    Instant reservationExpiresAt = now.plus(sagaProperties.reservationTtl());
    Instant expiresAt = now.plus(properties.idempotencyRetention());

    return tx.execute(
        status -> {
          boolean claimed =
              repository.claimIdempotencyKey(
                  customer.subject(), keyHash, requestHash, order.id(), now, expiresAt);
          if (!claimed) {
            // A concurrent request with the same key won the race; answer with its order.
            return replayIfKnown(customer.subject(), keyHash, requestHash)
                .orElseThrow(() -> new IllegalStateException("Claimed key has no record"));
          }
          repository.insertOrder(order);
          sagas.start(order.id(), reservationExpiresAt, now.plus(sagaProperties.timeoutAfter(0)));
          repository.insertOutbox(orderPlaced(order, now));
          sagaMessages
              .build(
                  List.of(CheckoutSaga.Step.RESERVE_INVENTORY),
                  order,
                  initialSaga(),
                  reservationExpiresAt,
                  order.version(),
                  Optional.empty(),
                  now)
              .forEach(repository::insertOutbox);
          log.info("Order {} placed with {} line(s), key {}", order.id(), lines.size(), key);
          return new PlaceOrderResult(order, false);
        });
  }

  private Optional<PlaceOrderResult> replayIfKnown(
      String customerId, String keyHash, String requestHash) {
    Optional<IdempotencyRecord> known = repository.findIdempotencyRecord(customerId, keyHash);
    if (known.isEmpty()) {
      return Optional.empty();
    }
    if (!known.get().requestHash().equals(requestHash)) {
      throw new IdempotencyConflictException();
    }
    Order order = repository.findOrder(known.get().orderId()).orElseThrow();
    return Optional.of(new PlaceOrderResult(order, true));
  }

  /** Freezes current catalog prices into order lines; rejects unknown or unsellable products. */
  private List<OrderLine> priceLines(OrderRequest request) {
    Map<Sku, PriceQuote> quotes = catalog.quote(request.skus());
    List<String> unavailable = new ArrayList<>();
    List<OrderLine> lines = new ArrayList<>();
    for (OrderRequest.Item item : request.items()) {
      PriceQuote quote = quotes.get(item.sku());
      if (quote == null
          || !quote.active()
          || !quote.price().currency().getCurrencyCode().equals(properties.currency())) {
        unavailable.add(item.sku().value());
        continue;
      }
      lines.add(new OrderLine(item.sku(), item.quantity(), quote.price(), quote.version()));
    }
    if (!unavailable.isEmpty()) {
      throw new ProductsUnavailableException(unavailable);
    }
    return lines;
  }

  /**
   * The {@code OrderPlaced} v1 fact from the shared contracts. Deliberately free of customer
   * identity: other services need what was ordered, not who ordered it.
   */
  private OutboxMessage orderPlaced(Order order, Instant now) {
    OrderMessages.OrderPlaced payload =
        new OrderMessages.OrderPlaced(
            order.id(),
            order.lines().stream()
                .map(
                    l ->
                        new OrderMessages.Line(
                            l.sku().value(), l.quantity(), l.unitPrice().minorUnits()))
                .toList(),
            order.total().minorUnits(),
            order.total().currency().getCurrencyCode());
    MessageType type = MessageType.of(payload);
    return new OutboxMessage(
        ids.newId(),
        "Order",
        order.id(),
        order.version(),
        type.typeName(),
        MessageType.CURRENT_SCHEMA_VERSION,
        type.topic(),
        order.id().toString(),
        payload,
        order.id(),
        Optional.empty(),
        now);
  }

  private static CheckoutSaga.SagaState initialSaga() {
    return new CheckoutSaga.SagaState(
        OrderState.RESERVING,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        java.util.Set.of(),
        0,
        Optional.empty(),
        Optional.empty());
  }

  // ---- Queries --------------------------------------------------------------------------------

  /**
   * Returns the order if the requester owns it or is an operations admin. A non-owner gets "not
   * found", not "forbidden", so order ids cannot be probed for existence.
   */
  public Order get(Requester requester, UUID orderId) {
    Order order =
        tx.execute(status -> repository.findOrder(orderId))
            .orElseThrow(() -> new OrderNotFoundException(orderId));
    if (order.isOwnedBy(requester.subject())) {
      return order;
    }
    if (requester.operationsAdmin()) {
      log.info("Operations admin {} read order {}", requester.subject(), orderId);
      return order;
    }
    throw new OrderNotFoundException(orderId);
  }

  /** One page of the requester's own order history plus the cursor for the next page. */
  public record OrderPage(List<Order> orders, Optional<OrderCursor> next) {}

  public OrderPage history(Requester requester, Optional<OrderCursor> after, Integer limit) {
    int size = limit == null ? properties.defaultPageSize() : limit;
    if (size < 1 || size > properties.maxPageSize()) {
      throw new InvalidPageSizeException(properties.maxPageSize());
    }
    // Fetch one extra row to learn whether another page exists, without a COUNT query.
    List<Order> rows =
        tx.execute(status -> repository.findOrdersByCustomer(requester.subject(), after, size + 1));
    boolean more = rows.size() > size;
    List<Order> page = more ? rows.subList(0, size) : rows;
    Optional<OrderCursor> next =
        more
            ? Optional.of(
                new OrderCursor(
                    page.get(page.size() - 1).createdAt(), page.get(page.size() - 1).id()))
            : Optional.empty();
    return new OrderPage(List.copyOf(page), next);
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
