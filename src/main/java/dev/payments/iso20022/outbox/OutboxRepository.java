package dev.payments.iso20022.outbox;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Hand-written SQL for the outbox. The exact statements are the correctness argument (ADR 0001). */
@Repository
public class OutboxRepository {

    static final String EVENT_TYPE = "pacs.008.001.09";

    /**
     * A constant so a test can assert the exact statement. Dropping {@code FOR UPDATE SKIP LOCKED}
     * during a refactor would serialise the relay and every functional test would still pass.
     */
    static final String CLAIM_PENDING_SQL = """
            SELECT id, msg_id, pmt_inf_id, event_type, partition_key, payload, correlation_id, attempts
              FROM payment_outbox
             WHERE status = 'PENDING'
               AND next_attempt_at <= now()
             ORDER BY id
             LIMIT ?
             FOR UPDATE SKIP LOCKED
            """;

    private final JdbcTemplate jdbc;

    public OutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Writes one row per mapped event, inside the caller's transaction.
     *
     * <p>{@code ON CONFLICT (msg_id, pmt_inf_id) DO NOTHING} means a replayed ingest produces no
     * second event. Without it a client retry racing the original emits a duplicate
     * {@code pacs.008} - a duplicate payment instruction to the clearing side.
     *
     * @return how many rows this call created
     */
    public int insertAll(String msgId, UUID correlationId, List<Pacs008Mapper.MappedEvent> events) {
        int created = 0;
        for (Pacs008Mapper.MappedEvent event : events) {
            created += jdbc.update("""
                    INSERT INTO payment_outbox
                        (msg_id, pmt_inf_id, event_type, partition_key, payload, status, correlation_id)
                    VALUES (?, ?, ?, ?, ?, 'PENDING', ?)
                    ON CONFLICT (msg_id, pmt_inf_id) DO NOTHING
                    """, msgId, event.pmtInfId(), EVENT_TYPE, msgId, event.payload(), correlationId);
        }
        return created;
    }

    /**
     * Claims a batch of due rows for this transaction and no other.
     *
     * <p>{@code FOR UPDATE SKIP LOCKED} is why N relay instances are safe: a row locked by one is
     * <em>invisible</em> to the others rather than blocking them, so instances add throughput and a
     * slow row stalls nothing behind it. Plain {@code FOR UPDATE} would serialise the relay.
     *
     * <p>Rows stay locked until the caller's transaction commits, which is what makes
     * publish-then-mark safe: a crash in between releases the lock and the row is claimed again.
     */
    public List<ClaimedEvent> claimPending(int batchSize) {
        return jdbc.query(
                CLAIM_PENDING_SQL,
                (rs, row) -> new ClaimedEvent(
                        rs.getLong("id"),
                        rs.getString("msg_id"),
                        rs.getString("pmt_inf_id"),
                        rs.getString("event_type"),
                        rs.getString("partition_key"),
                        rs.getBytes("payload"),
                        rs.getObject("correlation_id", UUID.class),
                        rs.getInt("attempts")),
                batchSize);
    }

    /**
     * Marks a claimed row sent and returns how long it waited.
     *
     * <p>The lag is computed by the database from its own {@code created_at} and {@code sent_at},
     * not "now minus a timestamp carried up into Java". Both endpoints come from one clock, so a
     * drifting host cannot report a different lag for the same row (ARCHITECTURE.md 6).
     * {@code RETURNING} makes it one statement rather than an update and a read with a gap between.
     *
     * @throws org.springframework.dao.EmptyResultDataAccessException if the row is gone. This is
     *     only called on a row this transaction locks, so that is a broken invariant and must be
     *     loud rather than treated as zero lag.
     */
    public Duration markSent(long id) {
        Double seconds = jdbc.queryForObject("""
                UPDATE payment_outbox
                   SET status = 'SENT', sent_at = now()
                 WHERE id = ?
                RETURNING extract(epoch FROM (sent_at - created_at))
                """, Double.class, id);

        if (seconds == null) {
            // Unreachable while the schema holds. Treating it as zero lag would quietly bias every
            // percentile downwards, so raise the broken invariant instead of averaging it in.
            throw new IllegalStateException(
                    "payment_outbox row " + id + " reported a null publish lag; created_at or sent_at is NULL");
        }

        // Nanos, not millis: a healthy lag is a few milliseconds and rounding flattens the histogram.
        return Duration.ofNanos(Math.round(seconds * 1_000_000_000L));
    }

    public record ClaimedEvent(
            long id,
            String msgId,
            String pmtInfId,
            String eventType,
            String partitionKey,
            byte[] payload,
            UUID correlationId,
            int attempts) {

        public ClaimedEvent {
            payload = payload.clone();
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }
    }
}
