-- Additive (expand) change: W3C trace context of the transaction that wrote the message, so the
-- relay can publish it inside the same trace. Nullable: rows written without an active trace,
-- and every row written before this migration, simply start a new trace when published.
-- The CHECK keeps anything but a well-formed traceparent out of the table.
ALTER TABLE outbox_message
    ADD COLUMN trace_parent VARCHAR(55)
        CONSTRAINT ck_outbox_trace_parent
            CHECK (trace_parent IS NULL OR trace_parent ~ '^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$');
