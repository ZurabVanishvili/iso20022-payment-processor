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
 * @param maxAttempts failures after which a row is dead-lettered rather than retried forever. Only a
 *     failure that blames the record reaches it; a broker outage retries until the broker is back.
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

    /**
     * The share of the transaction a batch may spend publishing. The rest is
     * {@link #blockingHeadroom()}, which exists because the budget is only checked between sends.
     */
    private static final int BUDGET_PERCENT = 70;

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

    /**
     * How long one batch may spend publishing before it stops and commits what it has.
     *
     * <p>Derived from the transaction timeout rather than configured beside it, so the two cannot
     * drift apart. The remaining 30% is {@link #blockingHeadroom()}.
     */
    public Duration batchBudget() {
        return transactionTimeout.multipliedBy(BUDGET_PERCENT).dividedBy(100);
    }

    /**
     * What is left of the transaction after the batch budget is spent - and therefore the hard
     * ceiling on any single blocking call the producer can make.
     *
     * <p>The budget is checked <em>between</em> sends, so a send issued one nanosecond inside the
     * deadline still runs to completion. A batch can therefore last {@code batchBudget} plus one
     * blocking call, and if that exceeds the transaction timeout the whole batch rolls back - taking
     * every attempt count and backoff with it, which is the exact pathology the budget exists to
     * prevent. {@code ProducerBlockingHeadroomCheck} enforces this at startup.
     */
    public Duration blockingHeadroom() {
        return transactionTimeout.minus(batchBudget());
    }
}
