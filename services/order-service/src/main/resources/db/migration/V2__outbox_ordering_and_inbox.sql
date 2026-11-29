-- Outbox relay support (milestone 6) and the inbox for consumers (used by the saga, milestone 8).

-- Commit-order sequence: the relay publishes an aggregate's messages strictly in seq order and
-- only one at a time (see messaging-support OutboxStore.claim). Existing rows receive values in
-- insertion order when the identity column is added.
ALTER TABLE outbox_message ADD COLUMN seq BIGINT GENERATED ALWAYS AS IDENTITY;
ALTER TABLE outbox_message ADD CONSTRAINT uq_outbox_message_seq UNIQUE (seq);

-- Supports the "no older unpublished message for this aggregate" check of the claim query.
CREATE INDEX ix_outbox_message_unpublished_aggregate
    ON outbox_message (aggregate_id, seq) WHERE status <> 'PUBLISHED';
-- Supports retention cleanup of published rows.
CREATE INDEX ix_outbox_message_published_at
    ON outbox_message (published_at) WHERE status = 'PUBLISHED';

-- Inbox: one row per (consumer, event id) processed, inserted in the same transaction as the
-- business change. A redelivered message hits the primary key and becomes a no-op.
CREATE TABLE inbox_message (
    consumer    VARCHAR(80) NOT NULL,
    event_id    UUID        NOT NULL,
    received_at TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_inbox_message PRIMARY KEY (consumer, event_id)
);

CREATE INDEX ix_inbox_message_received ON inbox_message (received_at);
