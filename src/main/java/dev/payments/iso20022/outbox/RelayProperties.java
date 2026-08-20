package dev.payments.iso20022.outbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Relay tuning.
 *
 * @param batchSize rows claimed per poll. Small on purpose: the claim transaction is held across a
 *     network publish, so a large batch pins a database connection for a long time.
 * @param publishTimeout must stay strictly below {@code transactionTimeout}, and the constructor
 *     enforces it: a publish that could outlive its transaction lets a slow broker hold database
 *     connections until the pool starves - the coupling ADR 0001 accepts only while it is bounded.
 * @param maxAttempts failures after which a row is dead-lettered rather than retried forever
 * @param backoffCap ceiling on the doubling. Without it the fifth retry lands hours away, long after
 *     an outage is fixed.
 */
@ConfigurationProperties(prefix = "iso20022.relay")
public record RelayProperties(
        String topic,
        int batchSize,
        Duration pollInterval,
        Duration transactionTimeout,
        Duration publishTimeout,
        int maxAttempts,
        Duration backoffBase,
        Duration backoffCap) {

    public RelayProperties {
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("iso20022.relay.topic must be set");
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("iso20022.relay.batch-size must be positive");
        }
        if (publishTimeout.compareTo(transactionTimeout) >= 0) {
            throw new IllegalArgumentException(
                    "iso20022.relay.publish-timeout (%s) must be strictly less than transaction-timeout (%s):"
                                    .formatted(publishTimeout, transactionTimeout)
                            + " otherwise a slow broker holds database connections past the transaction ceiling"
                            + " and the pool starves while ingest is still healthy.");
        }
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("iso20022.relay.max-attempts must be positive");
        }
        if (backoffCap.compareTo(backoffBase) < 0) {
            throw new IllegalArgumentException("iso20022.relay.backoff-cap must not be smaller than backoff-base");
        }
    }

    public int transactionTimeoutSeconds() {
        return Math.toIntExact(transactionTimeout.toSeconds());
    }
}
