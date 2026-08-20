package dev.payments.iso20022.ingest;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * Ingest limits.
 *
 * @param maxPayloadSize hard cap on the request body. The hardened parser builds a full DOM (ADR
 *     0005) at roughly 5-10x the source size in heap, so without a cap a handful of concurrent large
 *     requests is an out-of-memory condition rather than a slow one.
 * @param maxConcurrentIngests requests allowed inside the CPU-bound part of ingest at once. With
 *     {@code maxPayloadSize} this is what makes peak heap calculable. See {@link AdmissionControl}.
 * @param admissionTimeout wait for a permit before shedding with a 429. Short on purpose: a caller
 *     told "no" immediately can retry, while one left queueing prolongs the overload.
 */
@ConfigurationProperties(prefix = "iso20022.ingest")
public record IngestProperties(DataSize maxPayloadSize, int maxConcurrentIngests, Duration admissionTimeout) {

    public IngestProperties {
        if (maxPayloadSize == null || maxPayloadSize.toBytes() <= 0) {
            throw new IllegalArgumentException("iso20022.ingest.max-payload-size must be a positive size");
        }
        if (maxConcurrentIngests <= 0) {
            throw new IllegalArgumentException("iso20022.ingest.max-concurrent-ingests must be positive");
        }
        if (admissionTimeout == null || admissionTimeout.isNegative()) {
            throw new IllegalArgumentException("iso20022.ingest.admission-timeout must not be negative");
        }
    }
}
