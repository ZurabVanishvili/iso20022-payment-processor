package dev.payments.iso20022.outbox;

import java.time.Duration;
import org.apache.kafka.clients.producer.Producer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Builds the Kafka client once, at start-up, so the relay's first poll does not build it inside a
 * database transaction.
 *
 * <p>Spring Kafka creates the producer lazily, and with {@code observation-enabled} the first
 * {@code KafkaTemplate.send()} also resolves the cluster id through an {@code AdminClient}. Both
 * happen on whichever thread sends first - which, in this service, is
 * {@link OutboxPublisher#publishBatch()}, holding a claimed row and the connection its transaction
 * runs on. Measured on a two-core host: <strong>46 seconds</strong> from the outbox rows committing
 * to them being marked sent, one database connection held throughout, long enough to trip Hikari's
 * 30 s leak detector with a stack rooted at {@link OutboxRelay#poll()}.
 *
 * <p>With this class in place the same cold-stack measurement is <strong>0.146 s</strong> and there
 * is no leak warning. The client still costs about two seconds to build; it is simply built here,
 * on a thread that holds nothing.
 *
 * <p><strong>None of the relay's three time bounds covers that</strong>, for three different
 * reasons, which is why this exists rather than a tighter timeout: the batch budget is checked
 * <em>between</em> sends, {@code delivery.timeout.ms} only starts once a record is in the
 * accumulator, and a JDBC transaction timeout is applied to <em>statements</em>, so time spent not
 * issuing one is never noticed. ADR 0008 sets all three out.
 *
 * <p><strong>Off the start-up thread, and best effort.</strong> Resolving the cluster id contacts
 * the broker, so doing it inline would make the application's readiness depend on the broker being
 * up - exactly the coupling ADR 0001 exists to remove, and it would gate {@code docker compose up}
 * on a service the outbox deliberately tolerates being absent. A failure here is logged and dropped:
 * the relay then pays the cost on its first poll, precisely as it did before this class existed.
 * Nothing is worse for having tried.
 */
@Component
@ConditionalOnProperty(name = "iso20022.relay.enabled", havingValue = "true", matchIfMissing = true)
public class KafkaClientWarmUp {

    private static final Logger log = LoggerFactory.getLogger(KafkaClientWarmUp.class);

    private final KafkaTemplate<String, byte[]> kafkaTemplate;
    private final RelayProperties properties;

    public KafkaClientWarmUp(KafkaTemplate<String, byte[]> kafkaTemplate, RelayProperties properties) {
        this.kafkaTemplate = kafkaTemplate;
        this.properties = properties;
    }

    /**
     * A virtual thread, so a broker that is slow or absent delays nothing. Virtual threads are
     * daemons, so one still blocked on a dead broker cannot hold the JVM open at shutdown either.
     *
     * <p>The uncaught handler is not decoration. {@link #warmUp()} catches the broker failures it
     * expects by name, and anything it does not expect would otherwise reach the JVM's default
     * handler and be printed to stderr - unstructured, uncorrelated, and invisible to the log
     * pipeline. On a thread nobody joins, that is the difference between a diagnosable surprise and
     * a silent one.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUpOffTheStartupThread() {
        Thread.ofVirtual()
                .name("kafka-client-warmup")
                .uncaughtExceptionHandler((thread, failure) ->
                        log.warn("Kafka client warm-up failed unexpectedly on {}", thread.getName(), failure))
                .start(this::warmUp);
    }

    private static long millisSince(long fromNanos) {
        return Duration.ofNanos(System.nanoTime() - fromNanos).toMillis();
    }

    private static long millisBetween(long fromNanos, long toNanos) {
        return Duration.ofNanos(toNanos - fromNanos).toMillis();
    }

    /**
     * Package-private and synchronous so a test can assert what it accomplished rather than race it.
     * Production never calls this directly.
     */
    void warmUp() {
        long startedAt = System.nanoTime();
        try {
            // Constructs the shared producer the factory then reuses. Local work - this does not
            // require a reachable broker.
            Producer<String, byte[]> producer =
                    kafkaTemplate.getProducerFactory().createProducer();
            long producerBuiltAt = System.nanoTime();

            // Forces the topic metadata fetch that the first send would otherwise pay for, bounded
            // by max.block.ms. Deliberately not a send: warming must not put a record on a topic a
            // consumer is reading.
            producer.partitionsFor(properties.topic());
            long metadataFetchedAt = System.nanoTime();

            // The AdminClient round trip. Null when observation is off, since nothing would ask for
            // a cluster id in that case.
            KafkaAdmin admin = kafkaTemplate.getKafkaAdmin();
            if (admin != null) {
                admin.clusterId();
            }

            log.info(
                    "Kafka client warm in {} ms: producer {} ms, metadata for {} {} ms, cluster id {} ms",
                    millisSince(startedAt),
                    millisBetween(startedAt, producerBuiltAt),
                    properties.topic(),
                    millisBetween(producerBuiltAt, metadataFetchedAt),
                    millisSince(metadataFetchedAt));
        } catch (org.springframework.kafka.KafkaException | org.apache.kafka.common.KafkaException e) {
            // The same pair OutboxPublisher catches, and for the same reason: a producer can fail
            // through either the Spring wrapper or the client's own type. Checkstyle forbids
            // catching RuntimeException here, and rightly - naming the failures means an unexpected
            // one still surfaces, through the thread's uncaught handler above.
            //
            // A broker that is down or slow at start-up is a state this system is built to tolerate,
            // not an error. Logged at WARN with the message only, because the relay's own failure
            // handling is what reports a genuinely unreachable broker.
            log.warn(
                    "Kafka client warm-up did not complete ({}: {}); the first relay poll will pay for it,"
                            + " as it did before this warm-up existed",
                    e.getClass().getSimpleName(),
                    e.getMessage());
        }
    }
}
