-- Payment schema, owned exclusively by payment-service. ALL PAYMENTS ARE SIMULATED: no card
-- numbers, CVV, bank details or real money exist anywhere in this system.

-- One row per payment operation requested by the order saga. operation_id is chosen by the saga
-- and kept across retries; it is the idempotency key end to end (here and at the provider).
CREATE TABLE payment_operation (
    operation_id        UUID         NOT NULL,
    order_id            UUID         NOT NULL,
    kind                VARCHAR(16)  NOT NULL,
    -- For CAPTURE and VOID: the authorization; for REFUND: the capture. Deliberately no foreign
    -- key: a command that names a non-existent parent is stored as FAILED (UNKNOWN_AUTHORIZATION)
    -- so that a re-sent command gets the same stored answer. Existence is checked by the guards.
    parent_operation_id UUID,
    amount_minor        BIGINT       NOT NULL,
    currency            VARCHAR(3)   NOT NULL,
    -- PENDING: intent stored, provider call may be in flight. UNKNOWN: call outcome ambiguous.
    status              VARCHAR(16)  NOT NULL,
    provider_reference  VARCHAR(80),
    failure_reason      VARCHAR(64),
    attempts            INTEGER      NOT NULL DEFAULT 0,
    lease_until         TIMESTAMPTZ,
    next_check_at       TIMESTAMPTZ  NOT NULL,
    -- Set once PaymentOutcomeUnknown was published, so it is published at most once.
    escalated_at        TIMESTAMPTZ,
    -- The command that requested the operation, so replies sent later (by the reconciler) still
    -- carry the right correlation and causation ids.
    correlation_id      UUID         NOT NULL,
    command_event_id    UUID         NOT NULL,
    version             BIGINT       NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ  NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_payment_operation PRIMARY KEY (operation_id),
    CONSTRAINT ck_payment_operation_kind CHECK (kind IN ('AUTHORIZE', 'CAPTURE', 'VOID', 'REFUND')),
    CONSTRAINT ck_payment_operation_status CHECK (
        status IN ('PENDING', 'UNKNOWN', 'SUCCEEDED', 'DECLINED', 'FAILED')),
    CONSTRAINT ck_payment_operation_parent CHECK ((kind = 'AUTHORIZE') = (parent_operation_id IS NULL)),
    CONSTRAINT ck_payment_operation_amount CHECK (amount_minor >= 0),
    CONSTRAINT ck_payment_operation_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_payment_operation_reference CHECK (
        (status = 'SUCCEEDED') = (provider_reference IS NOT NULL)),
    CONSTRAINT ck_payment_operation_attempts CHECK (attempts >= 0)
);

-- At most one capture per authorization that is not definitely failed: a second capture (even
-- under a race, with a different operation id) violates this index instead of charging twice.
CREATE UNIQUE INDEX uq_payment_operation_one_live_capture
    ON payment_operation (parent_operation_id)
    WHERE kind = 'CAPTURE' AND status IN ('PENDING', 'UNKNOWN', 'SUCCEEDED');
-- Likewise at most one live void per authorization.
CREATE UNIQUE INDEX uq_payment_operation_one_live_void
    ON payment_operation (parent_operation_id)
    WHERE kind = 'VOID' AND status IN ('PENDING', 'UNKNOWN', 'SUCCEEDED');

CREATE INDEX ix_payment_operation_order ON payment_operation (order_id, created_at);
-- The reconciler scans unsettled operations that are due.
CREATE INDEX ix_payment_operation_unsettled
    ON payment_operation (next_check_at) WHERE status IN ('PENDING', 'UNKNOWN');

-- Append-only money movements, written in the same transaction as the operation's success.
CREATE TABLE payment_ledger_entry (
    id           BIGINT       GENERATED ALWAYS AS IDENTITY,
    order_id     UUID         NOT NULL,
    operation_id UUID         NOT NULL,
    entry_type   VARCHAR(16)  NOT NULL,
    amount_minor BIGINT       NOT NULL,
    currency     VARCHAR(3)   NOT NULL,
    occurred_at  TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_payment_ledger_entry PRIMARY KEY (id),
    CONSTRAINT fk_payment_ledger_entry_operation FOREIGN KEY (operation_id)
        REFERENCES payment_operation (operation_id),
    -- One entry per operation: a duplicate result can never be booked twice.
    CONSTRAINT uq_payment_ledger_entry_operation UNIQUE (operation_id),
    CONSTRAINT ck_payment_ledger_entry_type CHECK (
        entry_type IN ('AUTHORIZED', 'CAPTURED', 'VOIDED', 'REFUNDED')),
    CONSTRAINT ck_payment_ledger_entry_amount CHECK (amount_minor >= 0)
);

CREATE INDEX ix_payment_ledger_entry_order ON payment_ledger_entry (order_id, id);

-- The ledger is immutable history: UPDATE and DELETE are rejected by the database itself.
CREATE FUNCTION payment_ledger_entry_immutable() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'payment_ledger_entry is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER payment_ledger_entry_no_update_delete
    BEFORE UPDATE OR DELETE ON payment_ledger_entry
    FOR EACH ROW EXECUTE FUNCTION payment_ledger_entry_immutable();

-- SIMULATED PROVIDER'S OWN LEDGER. Conceptually this lives at the external provider, not in our
-- service; it shares the database only to keep the local setup small. The service never reads it
-- directly: it goes through the provider interface (execute / lookup by operation id). Keeping it
-- separate from payment_operation is what lets tests produce the dangerous gap "the provider
-- charged, but our service crashed before recording it".
CREATE TABLE sim_provider_operation (
    operation_id UUID        NOT NULL,
    kind         VARCHAR(16) NOT NULL,
    order_id     UUID        NOT NULL,
    amount_minor BIGINT      NOT NULL,
    currency     VARCHAR(3)  NOT NULL,
    outcome      VARCHAR(16) NOT NULL,
    reference    VARCHAR(80) NOT NULL,
    reason       VARCHAR(64),
    created_at   TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_sim_provider_operation PRIMARY KEY (operation_id),
    CONSTRAINT ck_sim_provider_operation_outcome CHECK (outcome IN ('APPROVED', 'DECLINED'))
);

-- Attempts per operation, used only to simulate "fails twice, then succeeds".
CREATE TABLE sim_provider_attempt (
    operation_id UUID    NOT NULL,
    attempts     INTEGER NOT NULL,

    CONSTRAINT pk_sim_provider_attempt PRIMARY KEY (operation_id)
);

-- Messaging tables (same shape as every service; see libs/messaging).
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

CREATE TABLE inbox_message (
    consumer    VARCHAR(80) NOT NULL,
    event_id    UUID        NOT NULL,
    received_at TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_inbox_message PRIMARY KEY (consumer, event_id)
);

CREATE INDEX ix_inbox_message_received ON inbox_message (received_at);
