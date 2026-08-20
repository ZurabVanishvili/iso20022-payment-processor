package dev.payments.iso20022.outbox;

import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class DeadLetterRepository {

    private final JdbcTemplate jdbc;

    public DeadLetterRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records one failed attempt and schedules the next.
     *
     * <p>Crucially this <em>commits</em>. Rolling the batch back would discard the attempt count and
     * the backoff with it, so the row would be reclaimed on the next poll and a broken message would
     * spin as fast as the scheduler runs.
     *
     * @return the attempt count after this failure
     */
    public int recordFailure(long outboxId, String errorClass, String message, java.time.Duration backoff) {
        jdbc.update("""
                UPDATE payment_outbox
                   SET attempts = attempts + 1,
                       failure_history = failure_history || jsonb_build_array(jsonb_build_object(
                           'attempt', attempts + 1,
                           'at', to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
                           'error_class', ?::text,
                           'message', ?::text)),
                       -- Database time, so two relays with skewed clocks cannot disagree about
                       -- which rows are due.
                       next_attempt_at = now() + make_interval(secs => ?)
                 WHERE id = ?
                """, errorClass, message, backoff.toMillis() / 1000.0, outboxId);

        Integer attempts =
                jdbc.queryForObject("SELECT attempts FROM payment_outbox WHERE id = ?", Integer.class, outboxId);
        return attempts == null ? 0 : attempts;
    }

    /**
     * Moves an exhausted row to the dead-letter table and deletes it from the outbox.
     *
     * <p>The delete is not tidying: while the row is in the outbox the relay keeps claiming it, so a
     * message that can never succeed would compete with healthy traffic for every batch.
     */
    public void deadLetter(long outboxId) {
        jdbc.update("""
                INSERT INTO payment_dead_letter
                    (outbox_id, msg_id, pmt_inf_id, event_type, payload, correlation_id, attempts, failure_history)
                SELECT id, msg_id, pmt_inf_id, event_type, payload, correlation_id, attempts, failure_history
                  FROM payment_outbox
                 WHERE id = ?
                ON CONFLICT (outbox_id) DO NOTHING
                """, outboxId);

        jdbc.update("DELETE FROM payment_outbox WHERE id = ?", outboxId);
    }

    public List<DeadLetter> findRecent(int limit, int offset) {
        return jdbc.query(
                """
                SELECT id, outbox_id, msg_id, pmt_inf_id, event_type, correlation_id,
                       attempts, failure_history::text AS failure_history, dead_lettered_at
                  FROM payment_dead_letter
                 ORDER BY dead_lettered_at DESC, id DESC
                 LIMIT ? OFFSET ?
                """,
                (rs, row) -> new DeadLetter(
                        rs.getLong("id"),
                        rs.getLong("outbox_id"),
                        rs.getString("msg_id"),
                        rs.getString("pmt_inf_id"),
                        rs.getString("event_type"),
                        rs.getString("correlation_id"),
                        rs.getInt("attempts"),
                        rs.getString("failure_history"),
                        rs.getTimestamp("dead_lettered_at").toInstant()),
                limit,
                offset);
    }

    public long count() {
        Long total = jdbc.queryForObject("SELECT count(*) FROM payment_dead_letter", Long.class);
        return total == null ? 0L : total;
    }

    /**
     * A dead-lettered event as the DLQ endpoint sees it.
     *
     * <p>No {@code payload}. The failure history says what went wrong, which is what an operator
     * needs; the payload is customer payment data and putting it on an unauthenticated endpoint
     * would turn the DLQ into a data-disclosure route.
     */
    public record DeadLetter(
            long id,
            long outboxId,
            String msgId,
            String pmtInfId,
            String eventType,
            String correlationId,
            int attempts,
            String failureHistoryJson,
            Instant deadLetteredAt) {}
}
