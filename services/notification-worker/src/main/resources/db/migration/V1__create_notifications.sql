-- Notification worker schema. Notifications go to a LOCAL FAKE SINK only: addresses are synthetic
-- (example.invalid) and nothing is ever sent to a real person.

CREATE TABLE notification (
    id               UUID         NOT NULL,
    -- Business key: one notification per order and kind, whatever the delivery count.
    notification_key VARCHAR(120) NOT NULL,
    order_id         UUID         NOT NULL,
    kind             VARCHAR(32)  NOT NULL,
    recipient        VARCHAR(120) NOT NULL,
    body             VARCHAR(500) NOT NULL,
    status           VARCHAR(16)  NOT NULL,
    attempts         INTEGER      NOT NULL DEFAULT 0,
    next_attempt_at  TIMESTAMPTZ  NOT NULL,
    lease_until      TIMESTAMPTZ,
    last_error       VARCHAR(200),
    source_event_id  UUID         NOT NULL,
    created_at       TIMESTAMPTZ  NOT NULL,
    sent_at          TIMESTAMPTZ,

    CONSTRAINT pk_notification PRIMARY KEY (id),
    CONSTRAINT uq_notification_key UNIQUE (notification_key),
    CONSTRAINT ck_notification_kind CHECK (kind IN ('ORDER_CONFIRMED', 'ORDER_FAILED', 'ORDER_NEEDS_REVIEW')),
    CONSTRAINT ck_notification_status CHECK (status IN ('PENDING', 'SENT', 'FAILED')),
    CONSTRAINT ck_notification_recipient CHECK (recipient LIKE '%@example.invalid'),
    CONSTRAINT ck_notification_sent CHECK ((status = 'SENT') = (sent_at IS NOT NULL))
);

CREATE INDEX ix_notification_due ON notification (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX ix_notification_order ON notification (order_id);

CREATE TABLE inbox_message (
    consumer    VARCHAR(80) NOT NULL,
    event_id    UUID        NOT NULL,
    received_at TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_inbox_message PRIMARY KEY (consumer, event_id)
);

CREATE INDEX ix_inbox_message_received ON inbox_message (received_at);

-- The shared messaging configuration expects an outbox table; this worker publishes nothing,
-- so it stays empty.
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
    CONSTRAINT ck_outbox_message_published CHECK ((status = 'PUBLISHED') = (published_at IS NOT NULL))
);

CREATE INDEX ix_outbox_message_due ON outbox_message (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX ix_outbox_message_unpublished_aggregate
    ON outbox_message (aggregate_id, seq) WHERE status <> 'PUBLISHED';
CREATE INDEX ix_outbox_message_published_at ON outbox_message (published_at) WHERE status = 'PUBLISHED';
