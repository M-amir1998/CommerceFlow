-- Durable checkout saga state, stored on the order it orchestrates (milestone 8).

ALTER TABLE customer_order
    -- Deadline sent with ReserveInventory; longer than the saga budget up to the stock commit.
    ADD COLUMN reservation_expires_at TIMESTAMPTZ,
    -- Operation ids chosen by the saga and kept across retries (idempotency at the receivers).
    ADD COLUMN authorization_operation_id UUID,
    ADD COLUMN capture_operation_id UUID,
    ADD COLUMN void_operation_id UUID,
    -- Compensations still outstanding while COMPENSATING, e.g. 'RELEASE' or 'REVERSE,VOID'.
    ADD COLUMN pending_compensations VARCHAR(64) NOT NULL DEFAULT '',
    -- When the current step is considered overdue (backstop for lost messages).
    ADD COLUMN step_deadline_at TIMESTAMPTZ,
    ADD COLUMN step_attempts INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN failure_reason VARCHAR(64),
    -- Late facts observed while in MANUAL_REVIEW (for the operator), never auto-applied.
    ADD COLUMN review_note VARCHAR(300),
    -- Last event that changed the saga, for diagnosis.
    ADD COLUMN last_event_id UUID;

ALTER TABLE customer_order
    ADD CONSTRAINT ck_customer_order_step_attempts CHECK (step_attempts >= 0);

-- The deadline worker scans only orders whose saga is still running.
CREATE INDEX ix_customer_order_saga_deadline ON customer_order (step_deadline_at)
    WHERE state IN ('RESERVING', 'AUTHORIZING', 'COMMITTING_STOCK', 'CAPTURING', 'COMPENSATING');

-- Audit of operator actions on sagas (inspection is free; every retry is recorded).
CREATE TABLE saga_audit (
    id          BIGINT       GENERATED ALWAYS AS IDENTITY,
    order_id    UUID         NOT NULL,
    actor       VARCHAR(255) NOT NULL,
    action      VARCHAR(40)  NOT NULL,
    detail      VARCHAR(500),
    occurred_at TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_saga_audit PRIMARY KEY (id),
    CONSTRAINT fk_saga_audit_order FOREIGN KEY (order_id) REFERENCES customer_order (id)
);

CREATE INDEX ix_saga_audit_order ON saga_audit (order_id, id);
