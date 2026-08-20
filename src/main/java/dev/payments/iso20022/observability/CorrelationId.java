package dev.payments.iso20022.observability;

import java.util.UUID;
import org.slf4j.MDC;

/**
 * The correlation id for the request currently being handled.
 *
 * <p>Held in the SLF4J MDC so every log line beneath the request carries it without threading it
 * through each method. MDC is thread-bound, so anything leaving the request thread must carry the id
 * deliberately - which is why it is written onto the instruction row and onto the Kafka record as a
 * header rather than expected to survive the hop.
 */
public final class CorrelationId {

    /** MDC key. Snake case because it lands as a field name in the structured log output. */
    public static final String MDC_KEY = "correlation_id";

    public static final String HEADER = "X-Correlation-Id";

    private CorrelationId() {}

    public static UUID current() {
        String value = MDC.get(MDC_KEY);
        return value == null ? UUID.randomUUID() : parseOrRandom(value);
    }

    static void set(UUID correlationId) {
        MDC.put(MDC_KEY, correlationId.toString());
    }

    static void clear() {
        MDC.remove(MDC_KEY);
    }

    /**
     * A caller-supplied id is honoured only if it is a UUID. The value reaches logs and a database
     * column, so accepting arbitrary text would let a caller inject newlines and forge log entries.
     * Replacing a malformed value beats rejecting the request: the payment still gets processed.
     */
    static UUID parseOrRandom(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return UUID.randomUUID();
        }
        try {
            return UUID.fromString(candidate.trim());
        } catch (IllegalArgumentException e) {
            return UUID.randomUUID();
        }
    }
}
