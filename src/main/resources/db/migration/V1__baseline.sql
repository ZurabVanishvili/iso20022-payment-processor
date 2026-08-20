-- V1 — instruction baseline.
--
-- Flyway owns the schema; ddl-auto is 'validate' in every profile. Nothing in the
-- application may create, alter or drop a table.
--
-- Idempotency lives in the primary key, not in application code: see ADR 0002.

CREATE TABLE payment_instruction (
    -- GrpHdr/MsgId. Max35Text in pain.001.001.09, so varchar(35) is the schema's own
    -- bound rather than a guess. THIS COLUMN ENFORCES INGEST IDEMPOTENCY.
    msg_id            varchar(35)  NOT NULL,

    -- SHA-256 over the raw request bytes, computed before parsing. Discriminates a
    -- client retry (202, replay) from a MsgId collision (409). ADR 0002.
    payload_sha256    bytea        NOT NULL,

    -- Exactly as received: a re-serialised copy would not re-verify at audit time. Contains
    -- payment PII - never logged, never returned by any endpoint.
    raw_payload       bytea        NOT NULL,

    status            varchar(24)  NOT NULL,

    nb_of_txs         integer      NOT NULL,

    -- Count of PmtInf blocks = the number of outbox rows this instruction must produce.
    -- The terminal-status sweeper compares sent + dead-lettered against this, which is what
    -- makes the status correct even though dead-lettering DELETES the outbox row.
    -- ARCHITECTURE.md 4.2b. Do not replace with "no non-SENT rows remain".
    nb_of_pmt_inf     integer      NOT NULL,

    ctrl_sum          numeric(18,5),
    initg_pty_nm      varchar(140),

    signer_subject_dn varchar(500) NOT NULL,
    signer_serial     varchar(64)  NOT NULL,

    correlation_id    uuid         NOT NULL,

    -- Database time, never the application clock. All instances then share one clock,
    -- which is the whole answer to clock skew.
    received_at       timestamptz  NOT NULL DEFAULT now(),

    CONSTRAINT pk_payment_instruction PRIMARY KEY (msg_id),
    CONSTRAINT ck_payment_instruction_status
        CHECK (status IN ('ACCEPTED', 'PUBLISHED', 'PARTIALLY_DEAD_LETTERED', 'DEAD_LETTERED')),
    CONSTRAINT ck_payment_instruction_nb_of_pmt_inf CHECK (nb_of_pmt_inf > 0),
    CONSTRAINT ck_payment_instruction_sha256_length CHECK (octet_length(payload_sha256) = 32)
);

-- Partial index for the terminal-status sweeper, which claims only ACCEPTED rows.
-- Without the WHERE clause the sweeper would scan every completed instruction forever.
CREATE INDEX ix_payment_instruction_accepted
    ON payment_instruction (received_at)
    WHERE status = 'ACCEPTED';


CREATE TABLE payment_instruction_status_history (
    id             bigserial    NOT NULL,
    msg_id         varchar(35)  NOT NULL,

    -- NULL for the initial transition into ACCEPTED.
    from_status    varchar(24),
    to_status      varchar(24)  NOT NULL,

    detail         text,
    correlation_id uuid         NOT NULL,
    occurred_at    timestamptz  NOT NULL DEFAULT now(),

    CONSTRAINT pk_payment_instruction_status_history PRIMARY KEY (id),
    CONSTRAINT fk_payment_instruction_status_history_instruction
        FOREIGN KEY (msg_id) REFERENCES payment_instruction (msg_id)
);

CREATE INDEX ix_payment_instruction_status_history_msg_id
    ON payment_instruction_status_history (msg_id, occurred_at);

-- Append-only, and deliberately no unique constraint on (msg_id, to_status): a history row is
-- appended only when the guarded status UPDATE reports one affected row, so a sweeper re-run
-- writes nothing. A unique constraint would turn a benign re-run into an error the caller has to
-- catch and ignore, hiding real double-transitions.

COMMENT ON TABLE payment_instruction IS
    'One row per accepted pain.001. Primary key is the ISO 20022 GrpHdr/MsgId and is the idempotency key.';
COMMENT ON COLUMN payment_instruction.payload_sha256 IS
    'SHA-256 of the raw request bytes. Equal digest on conflict = replay (202); different = client defect (409).';
COMMENT ON COLUMN payment_instruction.nb_of_pmt_inf IS
    'Expected outbox row count. Sweeper compares sent + dead-lettered against this (ARCHITECTURE.md 4.2b).';
