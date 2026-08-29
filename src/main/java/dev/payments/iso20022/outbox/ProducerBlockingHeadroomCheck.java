package dev.payments.iso20022.outbox;

import java.time.Duration;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Refuses to start if the producer can block inside the relay's transaction for longer than the
 * transaction has left.
 *
 * <p>{@link RelayProperties} already refuses to start when {@code publish-timeout} could outlive
 * {@code transaction-timeout}. This is the same rule applied to the one remaining way a batch can
 * overrun that nothing else caught: {@code max.block.ms}, which bounds how long
 * {@code KafkaProducer.send()} itself blocks waiting for topic metadata or for buffer space.
 *
 * <p><strong>The ceiling is not the transaction timeout - it is what the batch budget leaves.</strong>
 * {@link OutboxPublisher} checks its deadline <em>between</em> sends, so a send issued one nanosecond
 * inside the budget still runs to completion. A batch can therefore last
 * {@link RelayProperties#batchBudget()} plus one blocking call:
 *
 * <pre>
 *   batchBudget (10.5 s)  +  max.block.ms  &lt;  transaction-timeout (15 s)
 *   =&gt;  max.block.ms  &lt;  blockingHeadroom (4.5 s)
 * </pre>
 *
 * <p>Overrunning is not a slow batch, it is a lost one: the transaction times out on its next
 * statement and the whole batch rolls back, discarding every attempt count and backoff it had
 * recorded. That is precisely the pathology {@code batchBudget()} exists to prevent, so leaving the
 * last gap in it unasserted made the other two bounds read stronger than they were.
 *
 * <p><strong>An unset {@code max.block.ms} fails too, deliberately.</strong> Kafka's default is 60
 * seconds - four times the entire transaction timeout - so "not configured" is the worst case rather
 * than a neutral one. Failing on absence is what forces the value to be a decision.
 * <p>{@code final} because the constructor throws. SpotBugs' {@code CT_CONSTRUCTOR_THROW} is right
 * to object otherwise: a subclass could observe a partially constructed instance through a
 * finalizer. {@link dev.payments.iso20022.signature.CertificateTrustValidator} refuses to start the
 * same way and is final for the same reason.
 */
@Component
public final class ProducerBlockingHeadroomCheck {

    private static final Logger log = LoggerFactory.getLogger(ProducerBlockingHeadroomCheck.class);

    /** Kafka's own default, applied when the property is absent. */
    private static final long KAFKA_DEFAULT_MAX_BLOCK_MS = 60_000L;

    public ProducerBlockingHeadroomCheck(KafkaTemplate<String, byte[]> kafkaTemplate, RelayProperties properties) {
        Duration headroom = properties.blockingHeadroom();
        Duration maxBlock = configuredMaxBlock(kafkaTemplate);

        if (maxBlock.compareTo(headroom) >= 0) {
            throw new IllegalStateException(
                    ("spring.kafka.producer.properties.max.block.ms is %s, which is not strictly below the %s"
                                            + " the batch budget leaves inside a %s transaction.")
                                    .formatted(maxBlock, headroom, properties.transactionTimeout())
                            + " A send issued at the end of the budget blocks for up to max.block.ms beyond it,"
                            + " so the transaction would time out and roll the whole batch back - discarding the"
                            + " attempt counts and backoff it had recorded. Lower max.block.ms, or raise"
                            + " iso20022.relay.transaction-timeout.");
        }

        log.info(
                "Producer blocking bound: max.block.ms {} is within the {} headroom left by a {} batch budget",
                maxBlock,
                headroom,
                properties.batchBudget());
    }

    private static Duration configuredMaxBlock(KafkaTemplate<String, byte[]> kafkaTemplate) {
        Object configured =
                kafkaTemplate.getProducerFactory().getConfigurationProperties().get(ProducerConfig.MAX_BLOCK_MS_CONFIG);
        if (configured == null) {
            return Duration.ofMillis(KAFKA_DEFAULT_MAX_BLOCK_MS);
        }
        // Spring hands these through as whatever the YAML produced - a String here, an Integer when
        // set programmatically in a test. Parsing the text form covers both without caring which.
        return Duration.ofMillis(Long.parseLong(configured.toString().trim()));
    }
}
