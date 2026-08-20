package dev.payments.iso20022.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives {@link OutboxPublisher} on a fixed delay. Scheduling only, so the publisher's
 * {@code @Transactional} is reached through its proxy rather than by self-invocation.
 *
 * <p>Safe to run on every instance: {@code FOR UPDATE SKIP LOCKED} means two relays never contend
 * for the same row, so this needs no leader election.
 */
@Component
@ConditionalOnProperty(name = "iso20022.relay.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxPublisher publisher;

    public OutboxRelay(OutboxPublisher publisher) {
        this.publisher = publisher;
    }

    @Scheduled(fixedDelayString = "${iso20022.relay.poll-interval:PT0.2S}")
    public void poll() {
        try {
            publisher.publishBatch();
        } catch (DataAccessException e) {
            // The database, not the broker: a broker failure is recorded against the row inside the
            // batch and never reaches here. Logged once rather than rethrown into the scheduler,
            // which would log it twice and not change the outcome - the next poll retries.
            log.warn("Outbox poll could not reach the database: {}", e.getMessage());
        }
    }
}
