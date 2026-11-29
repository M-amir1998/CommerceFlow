-- Test-only schema: the same outbox and inbox DDL every service carries in its own migrations.
CREATE TABLE outbox_message (
    id                UUID         NOT NULL PRIMARY KEY,
    seq               BIGINT       GENERATED ALWAYS AS IDENTITY UNIQUE,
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
    status            VARCHAR(16)  NOT NULL CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED')),
    attempts          INTEGER      NOT NULL DEFAULT 0,
    next_attempt_at   TIMESTAMPTZ  NOT NULL,
    lease_until       TIMESTAMPTZ,
    last_error        VARCHAR(500),
    created_at        TIMESTAMPTZ  NOT NULL,
    published_at      TIMESTAMPTZ,
    CHECK ((status = 'PUBLISHED') = (published_at IS NOT NULL))
);
CREATE INDEX ix_outbox_message_due ON outbox_message (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX ix_outbox_message_unpublished_aggregate ON outbox_message (aggregate_id, seq) WHERE status <> 'PUBLISHED';

CREATE TABLE inbox_message (
    consumer    VARCHAR(80) NOT NULL,
    event_id    UUID        NOT NULL,
    received_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (consumer, event_id)
);
CREATE INDEX ix_inbox_message_received ON inbox_message (received_at);
