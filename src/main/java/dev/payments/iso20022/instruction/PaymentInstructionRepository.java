package dev.payments.iso20022.instruction;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Hand-written SQL for the instruction tables.
 *
 * <p>JPA carries read models elsewhere; these statements are written out because their correctness
 * <em>is</em> the exact statement issued. {@code ON CONFLICT (msg_id) DO NOTHING} is the idempotency
 * guarantee (ADR 0002), and an ORM that decided on its own to {@code SELECT} first and
 * {@code INSERT} second would reintroduce the check-then-act race the constraint exists to remove.
 */
@Repository
public class PaymentInstructionRepository {

    private final JdbcTemplate jdbc;

    public PaymentInstructionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts unless the {@code msg_id} is already taken.
     *
     * @return {@code true} if this call created the row. {@code false} means someone else did -
     *     possibly a concurrent request on another thread or another instance, which is precisely
     *     why this is one statement and not a {@code SELECT} followed by an {@code INSERT}.
     */
    public boolean insertIfAbsent(NewInstruction instruction) {
        int inserted = jdbc.update(
                """
                INSERT INTO payment_instruction
                    (msg_id, payload_sha256, raw_payload, status, nb_of_txs, nb_of_pmt_inf,
                     ctrl_sum, initg_pty_nm, signer_subject_dn, signer_serial, correlation_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (msg_id) DO NOTHING
                """,
                instruction.msgId(),
                instruction.payloadSha256(),
                instruction.rawPayload(),
                InstructionStatus.ACCEPTED.name(),
                instruction.nbOfTxs(),
                instruction.nbOfPmtInf(),
                instruction.ctrlSum(),
                instruction.initiatingPartyName(),
                instruction.signerSubjectDn(),
                instruction.signerSerial(),
                instruction.correlationId());

        return inserted == 1;
    }

    /** The stored digest for an existing {@code msg_id}, used to tell a replay from a collision. */
    public Optional<byte[]> findPayloadSha256(String msgId) {
        return jdbc
                .query(
                        "SELECT payload_sha256 FROM payment_instruction WHERE msg_id = ?",
                        (rs, row) -> rs.getBytes("payload_sha256"),
                        msgId)
                .stream()
                .findFirst();
    }

    public Optional<StoredInstruction> find(String msgId) {
        return jdbc
                .query(
                        """
                        SELECT msg_id, status, nb_of_txs, nb_of_pmt_inf, ctrl_sum, initg_pty_nm,
                               signer_subject_dn, correlation_id, received_at
                          FROM payment_instruction
                         WHERE msg_id = ?
                        """,
                        (rs, row) -> new StoredInstruction(
                                rs.getString("msg_id"),
                                InstructionStatus.valueOf(rs.getString("status")),
                                rs.getInt("nb_of_txs"),
                                rs.getInt("nb_of_pmt_inf"),
                                rs.getBigDecimal("ctrl_sum"),
                                rs.getString("initg_pty_nm"),
                                rs.getString("signer_subject_dn"),
                                rs.getObject("correlation_id", UUID.class),
                                rs.getTimestamp("received_at").toInstant()),
                        msgId)
                .stream()
                .findFirst();
    }

    /**
     * Appends a transition.
     *
     * <p>Called only when the guarded status {@code UPDATE} reported one affected row, which is what
     * keeps history idempotent under relay and sweeper retries without a unique constraint that
     * would turn a benign re-run into an error the caller has to catch and ignore.
     */
    public void appendHistory(
            String msgId, InstructionStatus from, InstructionStatus to, String detail, UUID correlationId) {
        jdbc.update("""
                INSERT INTO payment_instruction_status_history
                    (msg_id, from_status, to_status, detail, correlation_id)
                VALUES (?, ?, ?, ?, ?)
                """, msgId, from == null ? null : from.name(), to.name(), detail, correlationId);
    }

    public List<StatusTransition> findHistory(String msgId) {
        return jdbc.query(
                """
                SELECT from_status, to_status, detail, correlation_id, occurred_at
                  FROM payment_instruction_status_history
                 WHERE msg_id = ?
                 ORDER BY occurred_at, id
                """,
                (rs, row) -> new StatusTransition(
                        rs.getString("from_status") == null
                                ? null
                                : InstructionStatus.valueOf(rs.getString("from_status")),
                        InstructionStatus.valueOf(rs.getString("to_status")),
                        rs.getString("detail"),
                        rs.getObject("correlation_id", UUID.class),
                        rs.getTimestamp("occurred_at").toInstant()),
                msgId);
    }

    /**
     * Claims instructions that are still in flight, for the terminal-status sweeper.
     *
     * <p>{@code SKIP LOCKED} again, for the same reason as the outbox claim: two sweepers must not
     * contend. The partial index on {@code (received_at) WHERE status = 'ACCEPTED'} keeps this from
     * scanning every instruction ever accepted.
     */
    public List<SweepCandidate> claimInFlight(int batchSize) {
        return jdbc.query(
                """
                SELECT msg_id, nb_of_pmt_inf
                  FROM payment_instruction
                 WHERE status = 'ACCEPTED'
                 ORDER BY received_at
                 LIMIT ?
                 FOR UPDATE SKIP LOCKED
                """, (rs, row) -> new SweepCandidate(rs.getString("msg_id"), rs.getInt("nb_of_pmt_inf")), batchSize);
    }

    /**
     * How many of an instruction's events have reached a final outcome: SENT outbox rows
     * <em>plus</em> dead-letter rows, because dead-lettering DELETES the outbox row. See
     * {@link InstructionStatusSweeper} for why the obvious predicate is wrong.
     */
    public Outcomes countOutcomes(String msgId) {
        return jdbc.queryForObject("""
                SELECT (SELECT count(*) FROM payment_outbox      WHERE msg_id = ? AND status = 'SENT') AS sent,
                       (SELECT count(*) FROM payment_dead_letter WHERE msg_id = ?)                     AS dead
                """, (rs, row) -> new Outcomes(rs.getInt("sent"), rs.getInt("dead")), msgId, msgId);
    }

    /**
     * Moves an instruction out of {@code ACCEPTED}, if it is still there.
     *
     * @return rows changed. Zero means someone else already made the transition, and the caller
     *     must then NOT append a history row - that guard is what makes the sweeper idempotent
     *     without a unique constraint that would turn a benign re-run into an error.
     */
    public int transitionFromAccepted(String msgId, InstructionStatus to) {
        return jdbc.update(
                "UPDATE payment_instruction SET status = ? WHERE msg_id = ? AND status = 'ACCEPTED'", to.name(), msgId);
    }

    public record SweepCandidate(String msgId, int nbOfPmtInf) {}

    /**
     * @param sent outbox rows for this instruction that reached the broker
     * @param dead rows that exhausted their attempts and were moved to the dead-letter table
     */
    public record Outcomes(int sent, int dead) {

        public int total() {
            return sent + dead;
        }
    }

    public record NewInstruction(
            String msgId,
            byte[] payloadSha256,
            byte[] rawPayload,
            int nbOfTxs,
            int nbOfPmtInf,
            BigDecimal ctrlSum,
            String initiatingPartyName,
            String signerSubjectDn,
            String signerSerial,
            UUID correlationId) {

        public NewInstruction {
            payloadSha256 = payloadSha256.clone();
            rawPayload = rawPayload.clone();
        }

        @Override
        public byte[] payloadSha256() {
            return payloadSha256.clone();
        }

        @Override
        public byte[] rawPayload() {
            return rawPayload.clone();
        }
    }

    /**
     * A stored instruction as the status endpoint sees it.
     *
     * <p>Deliberately carries no {@code raw_payload} and no account identifiers: the projection is
     * where PII is dropped, so no caller can leak it by accident.
     */
    public record StoredInstruction(
            String msgId,
            InstructionStatus status,
            int nbOfTxs,
            int nbOfPmtInf,
            BigDecimal ctrlSum,
            String initiatingPartyName,
            String signerSubjectDn,
            UUID correlationId,
            Instant receivedAt) {}

    public record StatusTransition(
            InstructionStatus fromStatus,
            InstructionStatus toStatus,
            String detail,
            UUID correlationId,
            Instant occurredAt) {}
}
