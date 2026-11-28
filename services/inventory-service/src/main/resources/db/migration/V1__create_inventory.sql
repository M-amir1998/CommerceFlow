-- Inventory schema, owned exclusively by inventory-service.
--
-- Invariants enforced here (and again in Java):
--   * on_hand >= 0, reserved >= 0, reserved <= on_hand   (so available = on_hand - reserved >= 0)
--   * at most one reservation per order (order_id is the business/idempotency key)
--   * every change to on_hand or reserved is recorded as an append-only stock_movement row,
--     written in the same transaction, so stock can be reconciled from its history.

CREATE TABLE stock_item (
    sku        VARCHAR(40) COLLATE "C" NOT NULL,
    on_hand    INTEGER     NOT NULL,
    reserved   INTEGER     NOT NULL,
    version    BIGINT      NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_stock_item PRIMARY KEY (sku),
    CONSTRAINT ck_stock_item_sku_format CHECK (sku ~ '^[A-Z0-9][A-Z0-9-]{2,39}$'),
    CONSTRAINT ck_stock_item_on_hand_non_negative CHECK (on_hand >= 0),
    -- Upper bound keeps on_hand + any accepted receipt far below the INTEGER limit.
    CONSTRAINT ck_stock_item_on_hand_bounded CHECK (on_hand <= 1000000000),
    CONSTRAINT ck_stock_item_reserved_non_negative CHECK (reserved >= 0),
    CONSTRAINT ck_stock_item_reserved_within_on_hand CHECK (reserved <= on_hand)
);

CREATE TABLE reservation (
    id            UUID        NOT NULL,
    order_id      UUID        NOT NULL,
    state         VARCHAR(16) NOT NULL,
    reject_reason VARCHAR(32),
    -- NULL only for a release tombstone (a release that arrived before any reserve).
    expires_at    TIMESTAMPTZ,
    version       BIGINT      NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL,
    updated_at    TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_reservation PRIMARY KEY (id),
    CONSTRAINT uq_reservation_order UNIQUE (order_id),
    CONSTRAINT ck_reservation_state CHECK (
        state IN ('RESERVED', 'REJECTED', 'COMMITTED', 'RELEASED', 'EXPIRED', 'REVERSED')),
    CONSTRAINT ck_reservation_reject_reason CHECK ((state = 'REJECTED') = (reject_reason IS NOT NULL)),
    CONSTRAINT ck_reservation_reject_reason_values CHECK (
        reject_reason IS NULL OR reject_reason IN ('INSUFFICIENT_STOCK', 'UNKNOWN_SKU')),
    CONSTRAINT ck_reservation_expiry_present CHECK (state = 'RELEASED' OR expires_at IS NOT NULL),
    CONSTRAINT ck_reservation_updated_after_created CHECK (updated_at >= created_at)
);

-- The expiry worker scans only live reservations, ordered by deadline.
CREATE INDEX ix_reservation_live_expiry ON reservation (expires_at) WHERE state = 'RESERVED';

CREATE TABLE reservation_line (
    reservation_id UUID        NOT NULL,
    sku            VARCHAR(40) COLLATE "C" NOT NULL,
    quantity       INTEGER     NOT NULL,

    CONSTRAINT pk_reservation_line PRIMARY KEY (reservation_id, sku),
    CONSTRAINT fk_reservation_line_reservation FOREIGN KEY (reservation_id) REFERENCES reservation (id),
    CONSTRAINT ck_reservation_line_quantity CHECK (quantity BETWEEN 1 AND 1000)
);

CREATE TABLE stock_movement (
    id             BIGINT GENERATED ALWAYS AS IDENTITY,
    sku            VARCHAR(40) COLLATE "C" NOT NULL,
    kind           VARCHAR(16) NOT NULL,
    on_hand_delta  INTEGER     NOT NULL,
    reserved_delta INTEGER     NOT NULL,
    order_id       UUID,
    reason         VARCHAR(200),
    occurred_at    TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_stock_movement PRIMARY KEY (id),
    CONSTRAINT fk_stock_movement_stock_item FOREIGN KEY (sku) REFERENCES stock_item (sku),
    CONSTRAINT ck_stock_movement_kind CHECK (
        kind IN ('RECEIVE', 'ADJUST', 'RESERVE', 'RELEASE', 'EXPIRE', 'COMMIT', 'REVERSE')),
    CONSTRAINT ck_stock_movement_changes_something CHECK (on_hand_delta <> 0 OR reserved_delta <> 0)
);

CREATE INDEX ix_stock_movement_sku ON stock_movement (sku, id);
CREATE INDEX ix_stock_movement_order ON stock_movement (order_id) WHERE order_id IS NOT NULL;

COMMENT ON TABLE stock_movement IS
    'Append-only audit of every stock change. Never updated or deleted by the application.';
