-- V2 - transactional outbox.
--
-- Rows are written in the SAME transaction as the instruction they belong to (ADR 0001).
-- Nothing is published inside that transaction, so there is no state in which a database
-- commit and a broker publish are expected to succeed or fail together.

CREATE TABLE payment_outbox (
    id              bigserial    NOT NULL,

    msg_id          varchar(35)  NOT NULL,

    -- PmtInf/PmtInfId. One pacs.008 per PmtInf block: a PmtInf is a homogeneous batch with one
    -- debtor, one debtor agent and one requested execution date, which is exactly the grain a
    -- pacs.008 carries.
    pmt_inf_id      varchar(35)  NOT NULL,

    event_type      varchar(32)  NOT NULL,

    -- The Kafka record key. Equal to msg_id, so every event for one instruction lands on one
    -- partition. This gives partition affinity, NOT ordering: SKIP LOCKED across relay instances
    -- can claim rows out of order, and consumers must be order-independent.
    partition_key   varchar(35)  NOT NULL,

    payload         bytea        NOT NULL,

    -- Carried on the row rather than joined from payment_instruction, so the relay can put it on
    -- the Kafka record without a second query on the hot path. This is what lets a trace follow a
    -- payment from the HTTP request all the way to the clearing side.
    correlation_id  uuid         NOT NULL,

    status          varchar(16)  NOT NULL,
    attempts        integer      NOT NULL DEFAULT 0,

    -- Complete per-attempt failure history, carried into payment_dead_letter on exhaustion so the
    -- DLQ can answer "why" without a second table to join.
    failure_history jsonb        NOT NULL DEFAULT '[]'::jsonb,

    -- Backoff gate. Database time, always: two relay instances with skewed clocks would otherwise
    -- disagree about which rows are due.
    next_attempt_at timestamptz  NOT NULL DEFAULT now(),

    created_at      timestamptz  NOT NULL DEFAULT now(),
    sent_at         timestamptz,

    CONSTRAINT pk_payment_outbox PRIMARY KEY (id),

    -- THIS CONSTRAINT ENFORCES EMISSION IDEMPOTENCY. A replayed ingest cannot produce a second
    -- event for a PmtInf block that already has one.
    CONSTRAINT uq_payment_outbox_msg_pmt_inf UNIQUE (msg_id, pmt_inf_id),

    CONSTRAINT fk_payment_outbox_instruction
        FOREIGN KEY (msg_id) REFERENCES payment_instruction (msg_id),
    CONSTRAINT ck_payment_outbox_status CHECK (status IN ('PENDING', 'SENT')),
    CONSTRAINT ck_payment_outbox_attempts CHECK (attempts >= 0)
);

-- Partial index for the relay claim. Without the WHERE clause the claim query would scan every
-- row ever sent, and SENT rows are retained indefinitely because the terminal-status sweeper
-- counts them.
CREATE INDEX ix_payment_outbox_pending
    ON payment_outbox (next_attempt_at, id)
    WHERE status = 'PENDING';

COMMENT ON TABLE payment_outbox IS
    'Transactional outbox. One row per PmtInf block. Written with the instruction, published by the relay.';
COMMENT ON CONSTRAINT uq_payment_outbox_msg_pmt_inf ON payment_outbox IS
    'Emission idempotency: a replayed ingest creates no second event for the same PmtInf.';
