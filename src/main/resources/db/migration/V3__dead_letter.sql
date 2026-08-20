-- V3 - dead letter.
--
-- An exhausted row is MOVED here and DELETED from payment_outbox in one transaction. The delete is
-- what stops it blocking the queue: the relay's claim never sees it again.
--
-- Because the outbox row is gone, the terminal-status sweeper counts SENT outbox rows PLUS
-- dead-letter rows against payment_instruction.nb_of_pmt_inf rather than asking whether any rows
-- are still unsent. ARCHITECTURE.md 4.2b - getting this wrong reports a partially dead-lettered
-- instruction as PUBLISHED.

CREATE TABLE payment_dead_letter (
    id               bigserial    NOT NULL,

    -- The id the row had in payment_outbox. UNIQUE, so a retried move is a no-op rather than a
    -- second dead-letter entry: dead-lettering must be as idempotent as everything else here.
    outbox_id        bigint       NOT NULL,

    msg_id           varchar(35)  NOT NULL,
    pmt_inf_id       varchar(35)  NOT NULL,
    event_type       varchar(32)  NOT NULL,
    payload          bytea        NOT NULL,
    correlation_id   uuid         NOT NULL,

    attempts         integer      NOT NULL,

    -- Every attempt, with its error. Carried across from the outbox row so the DLQ answers "why"
    -- without joining anything - the question an operator actually asks at 3am.
    failure_history  jsonb        NOT NULL,

    dead_lettered_at timestamptz  NOT NULL DEFAULT now(),

    CONSTRAINT pk_payment_dead_letter PRIMARY KEY (id),
    CONSTRAINT uq_payment_dead_letter_outbox_id UNIQUE (outbox_id),
    CONSTRAINT fk_payment_dead_letter_instruction
        FOREIGN KEY (msg_id) REFERENCES payment_instruction (msg_id),
    CONSTRAINT ck_payment_dead_letter_attempts CHECK (attempts > 0)
);

CREATE INDEX ix_payment_dead_letter_recent ON payment_dead_letter (dead_lettered_at DESC, id DESC);
CREATE INDEX ix_payment_dead_letter_msg_id ON payment_dead_letter (msg_id);

COMMENT ON TABLE payment_dead_letter IS
    'Outbox rows that exhausted their attempts. Moved and deleted in one transaction so they cannot block the queue.';
COMMENT ON CONSTRAINT uq_payment_dead_letter_outbox_id ON payment_dead_letter IS
    'Dead-lettering is idempotent: a retried move inserts nothing new.';
