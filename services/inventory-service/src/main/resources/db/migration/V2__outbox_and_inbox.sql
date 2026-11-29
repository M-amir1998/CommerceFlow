-- Reliable messaging tables for inventory-service (milestone 6). Same shape as in every service
-- (see libs/messaging and ADR 0007), owned by this service's database.

-- Reply facts (InventoryReserved, ...) written in the same transaction as the stock change.
CREATE TABLE outbox_message (
    id                UUID         NOT NULL,
    seq               BIGINT       GENERATED ALWAYS AS IDENTITY,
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
    CONSTRAINT uq_outbox_message_seq UNIQUE (seq),
    CONSTRAINT ck_outbox_message_status CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED')),
    CONSTRAINT ck_outbox_message_attempts CHECK (attempts >= 0),
    CONSTRAINT ck_outbox_message_published CHECK ((status = 'PUBLISHED') = (published_at IS NOT NULL))
);

CREATE INDEX ix_outbox_message_due ON outbox_message (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX ix_outbox_message_unpublished_aggregate
    ON outbox_message (aggregate_id, seq) WHERE status <> 'PUBLISHED';
CREATE INDEX ix_outbox_message_published_at ON outbox_message (published_at) WHERE status = 'PUBLISHED';

-- Commands already processed, per consumer; inserted in the same transaction as their effect.
CREATE TABLE inbox_message (
    consumer    VARCHAR(80) NOT NULL,
    event_id    UUID        NOT NULL,
    received_at TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_inbox_message PRIMARY KEY (consumer, event_id)
);

CREATE INDEX ix_inbox_message_received ON inbox_message (received_at);
