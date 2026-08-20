package dev.payments.iso20022.ingest;

import java.io.Serial;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * Bounds how many requests may be inside the CPU-bound part of ingest at once.
 *
 * <p>Virtual threads make <em>blocking</em> cheap and do nothing for XSD validation and RSA
 * verification, which are CPU-bound. Unbounded virtual threads on a CPU-bound path do not add
 * throughput; they add requests sharing the same cores, so every latency figure degrades together
 * and the p99 target stops meaning anything under load.
 *
 * <p>Each admitted request also holds a materialised DOM (ADR 0005) of up to the body cap, so
 * bounding concurrency is what makes peak memory calculable rather than a function of arrival rate.
 */
@Component
public class AdmissionControl {

    private final Semaphore permits;
    private final Duration acquireTimeout;

    public AdmissionControl(IngestProperties properties) {
        this.permits = new Semaphore(properties.maxConcurrentIngests());
        this.acquireTimeout = properties.admissionTimeout();
    }

    /**
     * @throws IngestOverloadedException if no permit becomes available in time
     */
    public Permit acquire() {
        boolean acquired;
        try {
            acquired = permits.tryAcquire(acquireTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IngestOverloadedException("Interrupted while waiting for ingest capacity");
        }
        if (!acquired) {
            throw new IngestOverloadedException("No ingest capacity within %s".formatted(acquireTimeout));
        }
        return permits::release;
    }

    public int availablePermits() {
        return permits.availablePermits();
    }

    /**
     * Released with try-with-resources, so every exit path releases including the ones that throw. A
     * permit leaked on a validation failure shrinks capacity with every bad request until the service
     * accepts nothing - a denial of service an attacker gets for free.
     */
    @FunctionalInterface
    public interface Permit extends AutoCloseable {

        @Override
        void close();
    }

    /** Capacity is saturated. Mapped to {@code 429} with a {@code Retry-After}. */
    public static class IngestOverloadedException extends RuntimeException {

        @Serial
        private static final long serialVersionUID = 1L;

        public IngestOverloadedException(String message) {
            super(message);
        }
    }
}
