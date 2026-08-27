package dev.payments.iso20022.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import org.springframework.stereotype.Component;

/**
 * The counters that describe what actually happened to payments.
 *
 * <p>Every failure path has one. A dashboard built only on the happy path shows a flat, healthy line
 * while every message dead-letters, because "requests served" does not distinguish 202 from 401.
 *
 * <p>No tag carries a {@code msgId}, account identifier or party name: a tag value drawn from user
 * input is unbounded cardinality, and these identifiers are payment data besides.
 */
@Component
public class PaymentMetrics {

    private final Counter accepted;
    private final Counter duplicate;
    private final Counter msgIdCollision;
    private final Counter rejected;
    private final Counter unmappable;
    private final Counter signatureRejected;
    private final Counter storageUnavailable;
    private final Counter published;
    private final Counter failed;
    private final Counter deadLettered;
    private final Timer publishLag;

    public PaymentMetrics(MeterRegistry registry) {
        this.accepted = Counter.builder("payments.ingest.accepted")
                .description("Instructions committed with their outbox rows")
                .register(registry);
        this.duplicate = Counter.builder("payments.ingest.duplicate")
                .description("Identical resubmissions replayed without writing")
                .register(registry);
        this.msgIdCollision = Counter.builder("payments.ingest.msgid_collision")
                .description("Same MsgId submitted with different bytes; a client defect")
                .register(registry);
        this.rejected = Counter.builder("payments.ingest.rejected")
                .description("Requests shed by admission control")
                .register(registry);
        this.unmappable = Counter.builder("payments.ingest.unmappable")
                .description("Schema-valid instructions that cannot become a pacs.008")
                .register(registry);
        this.signatureRejected = Counter.builder("payments.ingest.signature_rejected")
                .description("Requests refused on signature or certificate grounds")
                .register(registry);
        this.storageUnavailable = Counter.builder("payments.ingest.storage_unavailable")
                .description("Requests refused because the instruction store could not be reached")
                .register(registry);
        this.published = Counter.builder("payments.outbox.published")
                .description("Events that reached the broker")
                .register(registry);
        this.failed = Counter.builder("payments.outbox.failed")
                .description("Publish attempts that failed and were recorded against the row")
                .register(registry);
        this.deadLettered = Counter.builder("payments.outbox.dead_lettered")
                .description("Events that exhausted their attempts")
                .register(registry);
        this.publishLag = Timer.builder("payments.outbox.publish_lag")
                .description("Time from an outbox row being written to it reaching the broker")
                // Buckets, not a count and a sum: a mean publish lag hides the tail, which is where
                // a relay falling behind shows up first. Buckets also allow a percentile across
                // instances, which a client-side percentile cannot.
                .publishPercentileHistogram()
                .register(registry);
    }

    public void instructionAccepted() {
        accepted.increment();
    }

    public void instructionReplayed() {
        duplicate.increment();
    }

    public void msgIdCollision() {
        msgIdCollision.increment();
    }

    public void requestShed() {
        rejected.increment();
    }

    public void instructionUnmappable() {
        unmappable.increment();
    }

    public void signatureRejected() {
        signatureRejected.increment();
    }

    /**
     * The database refused or dropped the connection and the request was answered {@code 503}.
     *
     * <p>Separate from every other rejection counter on purpose: this is the only one that means
     * <em>this service</em> is unwell rather than that a client sent something wrong, so it is the
     * one that should page someone.
     */
    public void storageUnavailable() {
        storageUnavailable.increment();
    }

    /**
     * How long one event waited between being written and reaching the broker.
     *
     * <p>Recorded only for events that actually got there. A failed publish has no lag, and
     * recording zero would drag the percentile down and hide a real delay.
     */
    public void outboxPublishLag(Duration lag) {
        publishLag.record(lag);
    }

    public void outboxBatch(int publishedCount, int failedCount, int deadLetteredCount) {
        published.increment(publishedCount);
        failed.increment(failedCount);
        deadLettered.increment(deadLetteredCount);
    }
}
