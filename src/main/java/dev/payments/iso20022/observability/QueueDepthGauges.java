package dev.payments.iso20022.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The gauges that say whether the pipeline is keeping up.
 *
 * <p>{@code oldest_pending_seconds} is the one to alert on: a rising pending count during a burst is
 * normal, but a rising <em>age</em> means the relay is not draining, and it crosses a threshold well
 * before anything reaches the dead-letter table.
 *
 * <p>Sampled on a schedule, not inside the gauge callback: Micrometer polls gauges on the scrape
 * thread, and a scrape must never be able to run an unbounded query.
 */
@Component
@ConditionalOnProperty(name = "iso20022.metrics.queue-depth.enabled", havingValue = "true", matchIfMissing = true)
public class QueueDepthGauges {

    private static final Logger log = LoggerFactory.getLogger(QueueDepthGauges.class);

    private final JdbcTemplate jdbc;

    private final AtomicLong pending = new AtomicLong();
    private final AtomicLong oldestPendingSeconds = new AtomicLong();
    private final AtomicLong oldestAcceptedSeconds = new AtomicLong();
    private final AtomicLong deadLettered = new AtomicLong();

    public QueueDepthGauges(JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;

        registry.gauge("payments.outbox.pending", Tags.empty(), pending, AtomicLong::doubleValue);
        registry.gauge(
                "payments.outbox.oldest_pending_seconds", Tags.empty(), oldestPendingSeconds, AtomicLong::doubleValue);
        registry.gauge(
                "payments.instruction.oldest_accepted_seconds",
                Tags.empty(),
                oldestAcceptedSeconds,
                AtomicLong::doubleValue);
        registry.gauge("payments.dead_letter.total", Tags.empty(), deadLettered, AtomicLong::doubleValue);
    }

    @Scheduled(fixedDelayString = "${iso20022.metrics.queue-depth.interval:PT5S}")
    public void sample() {
        try {
            var row = jdbc.queryForMap("""
                    SELECT (SELECT count(*) FROM payment_outbox WHERE status = 'PENDING') AS pending,
                           (SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0)
                              FROM payment_outbox WHERE status = 'PENDING') AS oldest_pending,
                           (SELECT coalesce(extract(epoch FROM now() - min(received_at)), 0)
                              FROM payment_instruction WHERE status = 'ACCEPTED') AS oldest_accepted,
                           (SELECT count(*) FROM payment_dead_letter) AS dead
                    """);

            pending.set(asLong(row.get("pending")));
            oldestPendingSeconds.set(asLong(row.get("oldest_pending")));
            oldestAcceptedSeconds.set(asLong(row.get("oldest_accepted")));
            deadLettered.set(asLong(row.get("dead")));
        } catch (DataAccessException e) {
            // Stale gauges are better than a crashed sampler. The values keep their last reading
            // and the next tick refreshes them; an alert on database availability is a separate
            // signal and does not belong here.
            log.warn("Could not sample queue depth: {}", e.getMessage());
        }
    }

    private static long asLong(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }
}
