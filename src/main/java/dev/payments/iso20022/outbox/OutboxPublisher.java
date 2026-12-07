package dev.payments.iso20022.outbox;

import dev.payments.iso20022.observability.PaymentMetrics;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.RetriableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Claims a batch of outbox rows, publishes them, and records the outcome of each - all in one
 * transaction.
 *
 * <p>Publish-then-mark, and the ordering is deliberate. A crash between the two rolls back the mark,
 * releases the row lock, and the row is claimed again: the event is published twice. That is the
 * at-least-once contract, and it is the right way round - mark-then-publish loses the event
 * entirely, and a payment that silently never reached the clearing side is far worse than one that
 * arrived twice carrying the keys a consumer needs to deduplicate.
 *
 * <p><strong>A failure does not roll the batch back.</strong> Rolling back would discard the attempt
 * count and the backoff with it, so the row would be reclaimed on the next poll and a permanently
 * broken message would spin as fast as the scheduler runs. Each row's failure is recorded and
 * committed instead, which is also what keeps one poison message from blocking the queue.
 *
 * <p><strong>Two phases: issue every send, then await them.</strong> Awaiting each send before
 * issuing the next makes every record pay a full {@code acks=all} round trip in series and leaves
 * the producer nothing to batch - {@code records-per-request-avg} of exactly 1.0.
 *
 * <p>Both phases share <em>one</em> deadline. A row abandoned in phase two has already been handed to
 * the producer, so it may still arrive while the row stays {@code PENDING} and is published again.
 * That is the existing at-least-once contract; consumers deduplicate on {@code (msg_id, pmt_inf_id)}.
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxRepository repository;
    private final DeadLetterRepository deadLetters;
    private final KafkaTemplate<String, byte[]> kafkaTemplate;
    private final RelayProperties properties;
    private final PaymentMetrics metrics;

    public OutboxPublisher(
            OutboxRepository repository,
            DeadLetterRepository deadLetters,
            KafkaTemplate<String, byte[]> kafkaTemplate,
            RelayProperties properties,
            PaymentMetrics metrics) {
        this.repository = repository;
        this.deadLetters = deadLetters;
        this.kafkaTemplate = kafkaTemplate;
        this.properties = properties;
        this.metrics = metrics;
    }

    @Transactional(timeout = 15)
    public BatchOutcome publishBatch() {
        List<OutboxRepository.ClaimedEvent> claimed = repository.claimPending(properties.batchSize());
        if (claimed.isEmpty()) {
            return BatchOutcome.EMPTY;
        }

        int published = 0;
        int failed = 0;
        int deadLettered = 0;
        int abandoned = 0;

        // A batch must finish inside its transaction. During a broker outage, batch-size 100 at an
        // 8s publish timeout is 800s of work inside a 15s transaction: the transaction times out,
        // everything rolls back, and no attempt count or backoff is ever recorded. Rows past the
        // deadline are left PENDING; their locks release at commit and the next poll takes them.
        long deadline = System.nanoTime() + batchBudget().toNanos();

        // Phase one: hand every record to the producer without waiting for any of them, which is
        // what gives it more than one record to put in a request.
        List<InFlight> inFlight = new ArrayList<>(claimed.size());
        for (OutboxRepository.ClaimedEvent event : claimed) {
            if (System.nanoTime() >= deadline) {
                abandoned++;
                continue;
            }
            try {
                inFlight.add(new InFlight(event, kafkaTemplate.send(recordFor(event))));
            } catch (org.springframework.kafka.KafkaException | org.apache.kafka.common.KafkaException e) {
                // send() does not always fail through the future: an oversized record, a
                // serialisation failure or a fenced producer throws straight out of it, and an
                // uncaught one would abort the whole batch.
                failed++;
                if (recordFailure(event, new OutboxPublishException("Producer rejected outbox row " + event.id(), e))) {
                    deadLettered++;
                }
            }
        }

        // Phase two: await them against the SAME deadline. A fresh timeout per row would let the
        // batch outlive its transaction again.
        for (InFlight pending : inFlight) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                // Already sent to the producer, so it may still arrive; the row stays PENDING and
                // will be published again. At-least-once, as documented.
                abandoned++;
                continue;
            }
            try {
                pending.future()
                        .get(Math.min(remaining, properties.publishTimeout().toNanos()), TimeUnit.NANOSECONDS);
                // Recorded inside the transaction, so a rollback republishes and re-samples the row
                // and the timer over-counts. Accepted: a lag metric that is slightly generous
                // during a database failure beats one that is missing during a broker slowdown.
                java.time.Duration lag = repository.markSent(pending.event().id());
                if (metrics != null) {
                    metrics.outboxPublishLag(lag);
                }
                published++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failed++;
                if (recordFailure(
                        pending.event(),
                        new OutboxPublishException(
                                "Interrupted while publishing outbox row "
                                        + pending.event().id(),
                                e))) {
                    deadLettered++;
                }
            } catch (ExecutionException | TimeoutException e) {
                failed++;
                if (recordFailure(
                        pending.event(),
                        new OutboxPublishException(
                                "Could not publish outbox row "
                                        + pending.event().id(),
                                e))) {
                    deadLettered++;
                }
            }
        }

        if (failed > 0 || abandoned > 0) {
            log.warn(
                    "Outbox batch: {} published, {} failed, {} dead-lettered, {} left for the next poll",
                    published,
                    failed,
                    deadLettered,
                    abandoned);
        } else {
            log.debug("Outbox batch: {} published", published);
        }
        // Nullable only so backoffFor() can be exercised without a registry; the container always
        // supplies one.
        if (metrics != null) {
            metrics.outboxBatch(published, failed, deadLettered);
        }
        return new BatchOutcome(claimed.size(), published, failed, deadLettered, abandoned);
    }

    private boolean recordFailure(OutboxRepository.ClaimedEvent event, OutboxPublishException failure) {
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        int attempts = deadLetters.recordFailure(
                event.id(),
                cause.getClass().getName(),
                // Truncated: a broker can produce a very long message and this is stored per
                // attempt. The class name carries the useful signal.
                abbreviate(cause.getMessage()),
                backoffFor(event.attempts()));

        // A broker that is down, unreachable or too slow fails every row in the same way, and the cure
        // is time, not an operator. Such a failure is recorded and backed off like any other, but it
        // never spends the poison-message budget: dead-lettering it would strand a healthy payment
        // the moment the outage outlasted a few backoff steps, and the DLQ is not re-drivable.
        if (isTransient(failure)) {
            return false;
        }

        if (attempts >= properties.maxAttempts()) {
            deadLetters.deadLetter(event.id());
            log.warn(
                    "Dead-lettered outbox row id={} msg_id={} pmt_inf_id={} after {} attempts",
                    event.id(),
                    event.msgId(),
                    event.pmtInfId(),
                    attempts);
            return true;
        }
        return false;
    }

    /**
     * Whether a failure says "the broker is unavailable" rather than "this record is broken".
     *
     * <p>Kafka marks the first kind itself: {@link RetriableException} covers request and delivery
     * timeouts, disconnections and leader elections. The relay's own await expiring, and the relay
     * thread being interrupted at shutdown, say nothing about the record either. Everything else - a
     * record too large, a serialisation failure, an authorisation error - will fail the same way
     * however often it is retried, and is what the dead-letter table is for.
     */
    static boolean isTransient(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof RetriableException
                    || cause instanceof TimeoutException
                    || cause instanceof InterruptedException) {
                return true;
            }
        }
        return false;
    }

    /**
     * How long this batch may spend publishing before it stops and commits what it has.
     *
     * <p>Derived from the transaction timeout by {@link RelayProperties#batchBudget()} rather than
     * configured separately, so the two cannot drift apart. The margin it leaves is
     * {@link RelayProperties#blockingHeadroom()}, which is what bounds the producer's own blocking
     * calls - see {@code ProducerBlockingHeadroomCheck}.
     */
    private java.time.Duration batchBudget() {
        return properties.batchBudget();
    }

    /**
     * Exponential, capped, computed in <strong>milliseconds</strong>: {@code Duration.toSeconds()}
     * truncates, so a 50 ms backoff would become zero and silently not exist. Capped because
     * doubling forever puts a late retry hours away, long after an outage is fixed.
     */
    java.time.Duration backoffFor(int attemptsBeforeThisFailure) {
        long base = properties.backoffBase().toMillis();
        long cap = properties.backoffCap().toMillis();
        int exponent = Math.min(attemptsBeforeThisFailure, 20);
        long candidate = base << exponent;
        return java.time.Duration.ofMillis(Math.min(candidate <= 0 ? cap : candidate, cap));
    }

    private ProducerRecord<String, byte[]> recordFor(OutboxRepository.ClaimedEvent event) {
        var record = new ProducerRecord<>(properties.topic(), event.partitionKey(), event.payload());

        // Headers, not payload parsing: a consumer must be able to deduplicate and correlate
        // without unmarshalling an ISO 20022 document first.
        record.headers()
                .add("msg_id", event.msgId().getBytes(StandardCharsets.UTF_8))
                .add("pmt_inf_id", event.pmtInfId().getBytes(StandardCharsets.UTF_8))
                .add("event_type", event.eventType().getBytes(StandardCharsets.UTF_8))
                .add("correlation_id", event.correlationId().toString().getBytes(StandardCharsets.UTF_8))
                .add("outbox_id", Long.toString(event.id()).getBytes(StandardCharsets.UTF_8));

        return record;
    }

    private record InFlight(
            OutboxRepository.ClaimedEvent event,
            java.util.concurrent.CompletableFuture<org.springframework.kafka.support.SendResult<String, byte[]>>
                    future) {}

    private static String abbreviate(String message) {
        if (message == null) {
            return "";
        }
        return message.length() <= 500 ? message : message.substring(0, 500) + "...";
    }

    /**
     * @param abandoned rows claimed but not attempted, because the batch ran out of time. They stay
     *     PENDING and their locks release at commit, so the next poll takes them.
     */
    public record BatchOutcome(int claimed, int published, int failed, int deadLettered, int abandoned) {

        static final BatchOutcome EMPTY = new BatchOutcome(0, 0, 0, 0, 0);
    }

    public static class OutboxPublishException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        public OutboxPublishException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
