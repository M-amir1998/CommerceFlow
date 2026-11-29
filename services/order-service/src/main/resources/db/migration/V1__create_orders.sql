-- Order schema, owned exclusively by order-service.

CREATE TABLE customer_order (
    id          UUID         NOT NULL,
    -- OIDC subject of the customer (JWT 'sub'); never taken from a request header or body.
    customer_id VARCHAR(255) NOT NULL,
    state       VARCHAR(24)  NOT NULL,
    currency    VARCHAR(3)   NOT NULL,
    -- Server-computed from the frozen line prices. Clients never send a total.
    total_minor BIGINT       NOT NULL,
    version     BIGINT       NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_customer_order PRIMARY KEY (id),
    CONSTRAINT ck_customer_order_state CHECK (state IN (
        'PENDING', 'RESERVING', 'AUTHORIZING', 'COMMITTING_STOCK', 'CAPTURING', 'CONFIRMED',
        'COMPENSATING', 'FAILED', 'CANCELLED', 'MANUAL_REVIEW')),
    CONSTRAINT ck_customer_order_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_customer_order_total_positive CHECK (total_minor > 0),
    CONSTRAINT ck_customer_order_updated_after_created CHECK (updated_at >= created_at)
);

-- Order history per customer, newest first, with id as tie-breaker (keyset pagination).
CREATE INDEX ix_customer_order_customer_created ON customer_order (customer_id, created_at DESC, id DESC);

CREATE TABLE order_line (
    order_id          UUID        NOT NULL,
    sku               VARCHAR(40) COLLATE "C" NOT NULL,
    quantity          INTEGER     NOT NULL,
    -- Price snapshot at purchase time. A later catalog change never alters this order.
    unit_price_minor  BIGINT      NOT NULL,
    catalog_version   BIGINT      NOT NULL,
    line_total_minor  BIGINT      NOT NULL,

    CONSTRAINT pk_order_line PRIMARY KEY (order_id, sku),
    CONSTRAINT fk_order_line_order FOREIGN KEY (order_id) REFERENCES customer_order (id),
    CONSTRAINT ck_order_line_quantity CHECK (quantity BETWEEN 1 AND 100),
    CONSTRAINT ck_order_line_unit_price_positive CHECK (unit_price_minor > 0),
    CONSTRAINT ck_order_line_total CHECK (line_total_minor = unit_price_minor * quantity)
);

-- Idempotency for POST /orders: one record per (customer, key). The key itself is not stored,
-- only its SHA-256, so logs and dumps never contain client-chosen keys.
CREATE TABLE idempotency_record (
    customer_id  VARCHAR(255) NOT NULL,
    key_hash     CHAR(64)     NOT NULL,
    -- SHA-256 of the canonical request; same key + different request = 409 conflict.
    request_hash CHAR(64)     NOT NULL,
    order_id     UUID         NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL,
    expires_at   TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_idempotency_record PRIMARY KEY (customer_id, key_hash),
    -- Deferred: the record is inserted (claiming the key) before the order row in the same
    -- transaction; the reference is checked at commit.
    CONSTRAINT fk_idempotency_record_order FOREIGN KEY (order_id) REFERENCES customer_order (id)
        DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT ck_idempotency_record_expiry CHECK (expires_at > created_at)
);

CREATE INDEX ix_idempotency_record_expiry ON idempotency_record (expires_at);

-- Transactional outbox: messages written in the same transaction as the state change that
-- causes them. The relay that publishes them to Kafka is added in milestone 6.
CREATE TABLE outbox_message (
    id                UUID         NOT NULL,
    aggregate_type    VARCHAR(40)  NOT NULL,
    aggregate_id      UUID         NOT NULL,
    aggregate_version BIGINT       NOT NULL,
    message_type      VARCHAR(80)  NOT NULL,
    schema_version    INTEGER      NOT NULL,
    topic             VARCHAR(120) NOT NULL,
    message_key       VARCHAR(120) NOT NULL,
    payload           JSONB        NOT NULL,
    correlation_id    UUID         NOT NULL,
    causation_id      UUID,
    status            VARCHAR(16)  NOT NULL,
    attempts          INTEGER      NOT NULL DEFAULT 0,
    next_attempt_at   TIMESTAMPTZ  NOT NULL,
    lease_until       TIMESTAMPTZ,
    last_error        VARCHAR(500),
    created_at        TIMESTAMPTZ  NOT NULL,
    published_at      TIMESTAMPTZ,

    CONSTRAINT pk_outbox_message PRIMARY KEY (id),
    CONSTRAINT ck_outbox_message_status CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED')),
    CONSTRAINT ck_outbox_message_attempts CHECK (attempts >= 0),
    CONSTRAINT ck_outbox_message_published CHECK ((status = 'PUBLISHED') = (published_at IS NOT NULL))
);

-- The relay scans only unpublished messages, in due order.
CREATE INDEX ix_outbox_message_due ON outbox_message (next_attempt_at) WHERE status = 'PENDING';
