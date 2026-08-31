package dev.payments.iso20022.api;

import java.net.URI;
import org.springframework.http.HttpStatus;

/**
 * The complete RFC 9457 problem taxonomy. Nothing returns a bare status code.
 *
 * <p>The distinctions are load-bearing. {@link #SIGNATURE_INVALID} and
 * {@link #CERTIFICATE_UNTRUSTED} are both {@code 401} and must never be collapsed: one says the
 * bytes were tampered with, the other that a cryptographically perfect signature came from an issuer
 * we do not trust. An operator seeing one reaches for the client; the other, for the truststore.
 */
public enum ProblemType {
    MALFORMED_XML("malformed-xml", HttpStatus.BAD_REQUEST, "Request body is not well-formed XML"),
    XSD_VALIDATION_FAILED(
            "xsd-validation-failed", HttpStatus.BAD_REQUEST, "Request body does not conform to pain.001.001.09"),
    PAYLOAD_TOO_LARGE("payload-too-large", HttpStatus.PAYLOAD_TOO_LARGE, "Request body exceeds the configured limit"),

    SIGNATURE_MISSING("signature-missing", HttpStatus.UNAUTHORIZED, "Document carries no enveloped signature"),
    SIGNATURE_INVALID("signature-invalid", HttpStatus.UNAUTHORIZED, "Signature did not validate"),
    CERTIFICATE_UNTRUSTED(
            "certificate-untrusted", HttpStatus.UNAUTHORIZED, "Signing certificate does not chain to a trust anchor"),
    CERTIFICATE_EXPIRED(
            "certificate-expired", HttpStatus.UNAUTHORIZED, "Signing certificate is expired or not yet valid"),

    UNMAPPABLE_INSTRUCTION(
            "unmappable-instruction",
            HttpStatus.UNPROCESSABLE_ENTITY,
            "Instruction is schema-valid but cannot be mapped to pacs.008"),
    DUPLICATE_MESSAGE_ID_PAYLOAD_MISMATCH(
            "duplicate-message-id-payload-mismatch",
            HttpStatus.CONFLICT,
            "MsgId was already used for a different payload"),

    INSTRUCTION_NOT_FOUND("instruction-not-found", HttpStatus.NOT_FOUND, "No instruction with that MsgId"),
    INVALID_REQUEST("invalid-request", HttpStatus.BAD_REQUEST, "Request parameter is not acceptable"),
    INGEST_OVERLOADED("ingest-overloaded", HttpStatus.TOO_MANY_REQUESTS, "Ingest capacity is saturated"),
    STORAGE_UNAVAILABLE("storage-unavailable", HttpStatus.SERVICE_UNAVAILABLE, "Instruction store is unavailable"),

    /**
     * The catch-all, and deliberately the least informative entry here.
     *
     * <p>Every other type names something the caller can act on. This one names a defect in this
     * service, so its {@code detail} is fixed text: the exception that produced it may carry a SQL
     * fragment, a JDBC URL or a file path, and none of that belongs on the wire. The correlation id
     * already on the response is what ties a report to the log line that has the stack.
     */
    INTERNAL_ERROR("internal-error", HttpStatus.INTERNAL_SERVER_ERROR, "The request could not be processed");

    private static final String URN_PREFIX = "urn:iso20022-processor:problem:";

    private final URI type;
    private final HttpStatus status;
    private final String title;

    ProblemType(String suffix, HttpStatus status, String title) {
        this.type = URI.create(URN_PREFIX + suffix);
        this.status = status;
        this.title = title;
    }

    public URI type() {
        return type;
    }

    public HttpStatus status() {
        return status;
    }

    public String title() {
        return title;
    }
}
