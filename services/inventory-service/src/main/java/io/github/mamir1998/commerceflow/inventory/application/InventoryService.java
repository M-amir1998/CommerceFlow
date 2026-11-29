package io.github.mamir1998.commerceflow.inventory.application;

import io.github.mamir1998.commerceflow.inventory.application.InventoryExceptions.InvalidDeadlineException;
import io.github.mamir1998.commerceflow.inventory.application.InventoryExceptions.StockAdjustmentRejectedException;
import io.github.mamir1998.commerceflow.inventory.application.InventoryExceptions.StockItemNotFoundException;
import io.github.mamir1998.commerceflow.inventory.application.ReservationResult.Outcome;
import io.github.mamir1998.commerceflow.inventory.domain.DomainValidationException;
import io.github.mamir1998.commerceflow.inventory.domain.MovementKind;
import io.github.mamir1998.commerceflow.inventory.domain.RejectReason;
import io.github.mamir1998.commerceflow.inventory.domain.Reservation;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationLine;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationRequest;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationState;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationTransitions;
import io.github.mamir1998.commerceflow.inventory.domain.Sku;
import io.github.mamir1998.commerceflow.inventory.domain.StockItem;
import io.github.mamir1998.commerceflow.inventory.domain.StockLevel;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Inventory use cases. Each command is one short READ COMMITTED transaction, wrapped in a bounded
 * retry for lock conflicts. Correctness never depends on JVM locks or on running a single instance:
 * all mutual exclusion comes from PostgreSQL row locks and constraints, so any number of replicas
 * can run this code concurrently.
 *
 * <h2>Reserve: all or nothing</h2>
 *
 * <ol>
 *   <li>Insert the reservation row for the order, or find the existing one (idempotency by order
 *       id; a retried command gets the stored answer).
 *   <li>Lock every requested stock row, in ascending SKU order ({@code SELECT ... FOR UPDATE}).
 *   <li>Check every line against the locked rows. If any line cannot be satisfied, record the
 *       reservation as REJECTED and change no stock. Otherwise increase {@code reserved} on every
 *       row and write one movement per line.
 * </ol>
 *
 * Because the decision is made while all rows are locked, no concurrent transaction can change
 * availability between the check and the write. That gap is exactly what lets an unprotected
 * read-then-write oversell.
 */
@Service
public class InventoryService {

  private final InventoryRepository repository;
  private final TransactionTemplate tx;
  private final TransientRetry retry;
  private final InventoryProperties properties;
  private final Clock clock;
  private final IdGenerator ids;

  public InventoryService(
      InventoryRepository repository,
      TransactionTemplate tx,
      TransientRetry retry,
      InventoryProperties properties,
      Clock clock,
      IdGenerator ids) {
    this.repository = repository;
    this.tx = tx;
    this.retry = retry;
    this.properties = properties;
    this.clock = clock;
    this.ids = ids;
  }

  public ReservationResult reserve(ReservationRequest request) {
    Instant now = now();
    Optional<String> deadlineProblem = deadlineProblem(request.expiresAt(), now);
    if (deadlineProblem.isPresent()) {
      throw new InvalidDeadlineException(deadlineProblem.get());
    }
    return retry.run("reserve", () -> tx.execute(status -> reserveInTransaction(request, now)));
  }

  /**
   * Why a deadline is unacceptable, if it is: in the past, or further away than the maximum TTL. A
   * past deadline stays past, so a command rejected for it gets the same answer on every retry.
   */
  Optional<String> deadlineProblem(Instant expiresAt, Instant now) {
    if (!expiresAt.isAfter(now)) {
      return Optional.of("expiresAt must be in the future");
    }
    if (expiresAt.isAfter(now.plus(properties.maxReservationTtl()))) {
      return Optional.of(
          "expiresAt must be at most " + properties.maxReservationTtl() + " from now");
    }
    return Optional.empty();
  }

  /**
   * Reserve body without retry or transaction handling. Callers must run it inside a transaction
   * (the message handler combines it with the inbox insert and the reply outbox row).
   */
  ReservationResult reserveInTransaction(ReservationRequest request, Instant now) {
    UUID id = ids.newId();
    if (!repository.insertReservationIfAbsent(id, request.orderId(), request.expiresAt(), now)) {
      Reservation existing =
          repository
              .lockReservation(request.orderId())
              .orElseThrow(() -> new IllegalStateException("Reservation vanished after conflict"));
      return replay(existing, request);
    }

    Map<Sku, StockLevel> locked = repository.lockStock(request.skus());
    repository.insertLines(id, request.lines());

    Optional<RejectReason> rejection = check(request, locked);
    if (rejection.isPresent()) {
      repository.updateState(id, ReservationState.REJECTED, rejection, now);
    } else {
      for (ReservationLine line : request.lines()) {
        repository.changeStock(line.sku(), 0, line.quantity(), now);
        repository.recordMovement(
            line.sku(),
            MovementKind.RESERVE,
            0,
            line.quantity(),
            Optional.of(request.orderId()),
            Optional.empty(),
            now);
      }
    }
    Reservation stored = repository.lockReservation(request.orderId()).orElseThrow();
    return new ReservationResult(
        rejection.isPresent() ? Outcome.REJECTED : Outcome.RESERVED, stored, false);
  }

  /** A reserve for an order that already has a reservation: same request, same answer. */
  private static ReservationResult replay(Reservation existing, ReservationRequest request) {
    if (existing.isTombstone()) {
      // The order was released before this reserve arrived (out-of-order delivery). Holding
      // stock now would leak it, because nothing would ever release it again.
      return new ReservationResult(Outcome.RELEASED, existing, true);
    }
    if (!request.sameLinesAs(existing.lines())) {
      return new ReservationResult(Outcome.CONFLICT, existing, false);
    }
    return new ReservationResult(ReservationResult.outcomeOf(existing.state()), existing, true);
  }

  private static Optional<RejectReason> check(
      ReservationRequest request, Map<Sku, StockLevel> locked) {
    boolean insufficient = false;
    for (ReservationLine line : request.lines()) {
      StockLevel level = locked.get(line.sku());
      if (level == null) {
        return Optional.of(RejectReason.UNKNOWN_SKU);
      }
      if (!level.canReserve(line.quantity())) {
        insufficient = true;
      }
    }
    return insufficient ? Optional.of(RejectReason.INSUFFICIENT_STOCK) : Optional.empty();
  }

  // ---- Lifecycle: commit, release, reverse, expire --------------------------------------------
  //
  // Each command locks the reservation row first (FOR UPDATE), consults the transition table, and
  // only then locks stock rows in SKU order. Two commands for the same order therefore run one
  // after the other, and the second sees the first one's result. This is why a reservation can
  // never be both committed and released.

  /**
   * Takes reserved units out of stock (order confirmed). If the deadline has passed, the commit
   * loses: the reservation expires now and EXPIRED is returned. The result depends on the clock,
   * not on whether the background worker happened to run already.
   */
  public ReservationResult commit(UUID orderId) {
    Instant now = now();
    return retry.run("commit", () -> tx.execute(status -> commitInTransaction(orderId, now)));
  }

  ReservationResult commitInTransaction(UUID orderId, Instant now) {
    Optional<Reservation> locked = repository.lockReservation(orderId);
    if (locked.isEmpty()) {
      return ReservationResult.notFound();
    }
    Reservation r = locked.get();
    return switch (ReservationTransitions.onCommit(r.state(), r.deadlinePassed(now))) {
      case APPLY -> {
        moveStock(r, MovementKind.COMMIT, -1, -1, now);
        yield changed(r, ReservationState.COMMITTED, Outcome.COMMITTED, now);
      }
      case EXPIRE -> expireLocked(r, now);
      case NO_OP -> replayOf(r);
      case REFUSE -> new ReservationResult(Outcome.NOT_ALLOWED, r, false);
    };
  }

  /**
   * Gives held units back (order failed or was cancelled before commit). Releasing an order with no
   * reservation stores a tombstone, so a reserve that arrives late (out of order) holds nothing.
   */
  public ReservationResult release(UUID orderId) {
    Instant now = now();
    return retry.run("release", () -> tx.execute(status -> releaseInTransaction(orderId, now)));
  }

  ReservationResult releaseInTransaction(UUID orderId, Instant now) {
    Optional<Reservation> locked = repository.lockReservation(orderId);
    if (locked.isEmpty()) {
      if (repository.insertTombstoneIfAbsent(ids.newId(), orderId, now)) {
        Reservation tombstone = repository.lockReservation(orderId).orElseThrow();
        return new ReservationResult(Outcome.RELEASED, tombstone, false);
      }
      // A concurrent reserve won the insert; continue with its row.
      locked = repository.lockReservation(orderId);
    }
    Reservation r = locked.orElseThrow();
    return switch (ReservationTransitions.onRelease(r.state())) {
      case APPLY -> {
        moveStock(r, MovementKind.RELEASE, 0, -1, now);
        yield changed(r, ReservationState.RELEASED, Outcome.RELEASED, now);
      }
      case NO_OP -> replayOf(r);
      case REFUSE, EXPIRE -> new ReservationResult(Outcome.NOT_ALLOWED, r, false);
    };
  }

  /**
   * Undoes a commit (compensation after a later step failed): puts the units back on hand, exactly
   * once. Repeating it is a no-op.
   */
  public ReservationResult reverse(UUID orderId) {
    Instant now = now();
    return retry.run("reverse", () -> tx.execute(status -> reverseInTransaction(orderId, now)));
  }

  ReservationResult reverseInTransaction(UUID orderId, Instant now) {
    Optional<Reservation> locked = repository.lockReservation(orderId);
    if (locked.isEmpty()) {
      return ReservationResult.notFound();
    }
    Reservation r = locked.get();
    return switch (ReservationTransitions.onReverse(r.state())) {
      case APPLY -> {
        moveStock(r, MovementKind.REVERSE, 1, 0, now);
        yield changed(r, ReservationState.REVERSED, Outcome.REVERSED, now);
      }
      case NO_OP -> replayOf(r);
      case REFUSE, EXPIRE -> new ReservationResult(Outcome.NOT_ALLOWED, r, false);
    };
  }

  /**
   * Expires overdue reservations, one per transaction, at most {@code batchSize} per call.
   *
   * <p>One reservation per transaction keeps the global lock order (reservation, then its SKUs in
   * order); a batch transaction touching many reservations' SKUs could deadlock with a concurrent
   * reserve. {@code SKIP LOCKED} means a reservation that is being committed right now is skipped,
   * not waited for: whichever transaction holds the row decides, and the state guard makes the
   * other a no-op.
   *
   * @return how many reservations this call expired
   */
  public int expireOverdue() {
    Instant now = now();
    int expired = 0;
    for (UUID orderId :
        tx.execute(
            status -> repository.findOverdueReservations(now, properties.expiry().batchSize()))) {
      Boolean done =
          retry.run(
              "expire",
              () ->
                  tx.execute(
                      status ->
                          repository
                              .lockOverdueReservation(orderId, now)
                              .filter(
                                  r ->
                                      ReservationTransitions.onExpire(
                                              r.state(), r.deadlinePassed(now))
                                          == ReservationTransitions.Action.EXPIRE)
                              .map(
                                  r -> {
                                    expireLocked(r, now);
                                    return true;
                                  })
                              .orElse(false)));
      if (Boolean.TRUE.equals(done)) {
        expired++;
      }
    }
    return expired;
  }

  private ReservationResult expireLocked(Reservation r, Instant now) {
    moveStock(r, MovementKind.EXPIRE, 0, -1, now);
    return changed(r, ReservationState.EXPIRED, Outcome.EXPIRED, now);
  }

  /**
   * Locks the reservation's stock rows in SKU order and applies {@code sign * quantity} per line to
   * on-hand and reserved, writing one movement per line. Signs are -1, 0 or +1.
   */
  private void moveStock(
      Reservation r, MovementKind kind, int onHandSign, int reservedSign, Instant now) {
    repository.lockStock(r.lines().stream().map(ReservationLine::sku).toList());
    for (ReservationLine line : r.lines()) {
      int onHand = onHandSign * line.quantity();
      int reserved = reservedSign * line.quantity();
      repository.changeStock(line.sku(), onHand, reserved, now);
      repository.recordMovement(
          line.sku(), kind, onHand, reserved, Optional.of(r.orderId()), Optional.empty(), now);
    }
  }

  private ReservationResult changed(
      Reservation r, ReservationState state, Outcome outcome, Instant now) {
    repository.updateState(r.id(), state, Optional.empty(), now);
    return new ReservationResult(
        outcome, repository.lockReservation(r.orderId()).orElseThrow(), false);
  }

  private static ReservationResult replayOf(Reservation r) {
    return new ReservationResult(ReservationResult.outcomeOf(r.state()), r, true);
  }

  public Optional<Reservation> findReservation(UUID orderId) {
    return tx.execute(status -> repository.findReservation(orderId));
  }

  // ---- Stock administration (synchronous, audited) -------------------------------------------

  public StockItem receive(Sku sku, int quantity, String reason) {
    requirePositive(quantity);
    Instant now = now();
    return retry.run(
        "receive",
        () ->
            tx.execute(
                status -> {
                  StockItem item =
                      repository
                          .receive(sku, quantity, now)
                          .orElseThrow(() -> new StockAdjustmentRejectedException(sku, quantity));
                  repository.recordMovement(
                      sku,
                      MovementKind.RECEIVE,
                      quantity,
                      0,
                      Optional.empty(),
                      Optional.of(reason),
                      now);
                  return item;
                }));
  }

  /**
   * Corrects on-hand by {@code delta} (positive or negative), e.g. after a stock count. On-hand can
   * never drop below what is currently reserved: units promised to customers cannot be written off
   * through this path.
   */
  public StockItem adjust(Sku sku, int delta, String reason) {
    if (delta == 0) {
      throw new StockAdjustmentRejectedException(sku, delta);
    }
    Instant now = now();
    return retry.run(
        "adjust",
        () ->
            tx.execute(
                status -> {
                  Optional<StockItem> adjusted = repository.adjust(sku, delta, now);
                  if (adjusted.isEmpty()) {
                    if (repository.findStock(sku).isEmpty()) {
                      throw new StockItemNotFoundException(sku);
                    }
                    throw new StockAdjustmentRejectedException(sku, delta);
                  }
                  repository.recordMovement(
                      sku,
                      MovementKind.ADJUST,
                      delta,
                      0,
                      Optional.empty(),
                      Optional.of(reason),
                      now);
                  return adjusted.get();
                }));
  }

  public StockItem getStock(Sku sku) {
    return tx.execute(
        status -> repository.findStock(sku).orElseThrow(() -> new StockItemNotFoundException(sku)));
  }

  private static void requirePositive(int quantity) {
    if (quantity < 1) {
      throw new DomainValidationException("quantity must be positive");
    }
  }

  /** Truncated to microseconds, the precision PostgreSQL stores. */
  Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
