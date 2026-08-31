package dev.payments.iso20022.api;

import dev.payments.iso20022.ingest.AdmissionControl;
import dev.payments.iso20022.ingest.DuplicateMessageIdException;
import dev.payments.iso20022.ingest.MalformedXmlException;
import dev.payments.iso20022.ingest.PayloadTooLargeException;
import dev.payments.iso20022.ingest.XsdValidationException;
import dev.payments.iso20022.instruction.InstructionNotFoundException;
import dev.payments.iso20022.observability.PaymentMetrics;
import dev.payments.iso20022.outbox.UnmappableInstructionException;
import dev.payments.iso20022.signature.SignatureRejectedException;
import jakarta.validation.ConstraintViolationException;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Turns domain failures into RFC 9457 problem documents. Two rules hold throughout: nothing derived
 * from an exception's stack, class name or cause reaches the wire, and every response carries a
 * {@code type} from {@link ProblemType} so no endpoint can invent an ad-hoc error shape.
 *
 * <p>{@link #handleAnythingElse} closes that second rule for failures nobody foresaw. It is scoped to
 * this application's own packages so it cannot claim an actuator or springdoc failure and relabel it
 * as a payment problem - those endpoints are not this API and should not answer in its vocabulary.
 *
 * <p>Ordering matters and is not left to luck. Spring Boot's {@code ProblemDetailsExceptionHandler}
 * is registered at {@code @Order(0)} and handles the framework's own exceptions - {@code 415} for an
 * unsupported media type, {@code 405} for a wrong method. This advice is unordered, therefore
 * {@code LOWEST_PRECEDENCE}, so those are answered before the catch-all here is ever consulted.
 * {@code InternalErrorTest} asserts that, rather than trusting it.
 */
@RestControllerAdvice(basePackages = "dev.payments.iso20022")
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    private final PaymentMetrics metrics;

    public ApiExceptionHandler(PaymentMetrics metrics) {
        this.metrics = metrics;
    }

    @ExceptionHandler(MalformedXmlException.class)
    public ProblemDetail handleMalformedXml(MalformedXmlException e) {
        log.debug("Rejected malformed request body: {}", e.getMessage());
        return problem(ProblemType.MALFORMED_XML, ProblemType.MALFORMED_XML.title());
    }

    @ExceptionHandler(PayloadTooLargeException.class)
    public ProblemDetail handlePayloadTooLarge(PayloadTooLargeException e) {
        log.debug("Rejected oversized request body: {}", e.getMessage());
        return problem(ProblemType.PAYLOAD_TOO_LARGE, e.getMessage());
    }

    @ExceptionHandler(XsdValidationException.class)
    public ProblemDetail handleXsdValidation(XsdValidationException e) {
        log.debug(
                "Rejected schema-invalid document with {} violation(s)",
                e.violations().size());

        ProblemDetail problem = problem(
                ProblemType.XSD_VALIDATION_FAILED,
                "Document failed pain.001.001.09 validation with %d violation(s)"
                        .formatted(e.violations().size()));

        List<Map<String, String>> errors = e.violations().stream()
                .map(violation -> Map.of("xpath", violation.xpath(), "message", violation.message()))
                .toList();
        problem.setProperty("errors", errors);

        return problem;
    }

    @ExceptionHandler(SignatureRejectedException.class)
    public ProblemDetail handleSignatureRejected(SignatureRejectedException e) {
        log.warn(
                "Rejected document on signature grounds [{}]: {}",
                e.problemType().type(),
                e.getMessage());
        metrics.signatureRejected();
        return problem(e.problemType(), e.problemType().title());
    }

    @ExceptionHandler(DuplicateMessageIdException.class)
    public ProblemDetail handleDuplicateMessageId(DuplicateMessageIdException e) {
        log.warn("MsgId collision for msg_id={}", e.msgId());

        ProblemDetail problem = problem(ProblemType.DUPLICATE_MESSAGE_ID_PAYLOAD_MISMATCH, e.getMessage());
        problem.setProperty("msgId", e.msgId());
        problem.setProperty("storedPayloadSha256", e.storedSha256());
        problem.setProperty("submittedPayloadSha256", e.submittedSha256());
        return problem;
    }

    @ExceptionHandler(UnmappableInstructionException.class)
    public ProblemDetail handleUnmappableInstruction(UnmappableInstructionException e) {
        log.info(
                "Rejected schema-valid but unmappable instruction: {} reason(s)",
                e.reasons().size());
        metrics.instructionUnmappable();

        ProblemDetail problem = problem(ProblemType.UNMAPPABLE_INSTRUCTION, e.getMessage());
        problem.setProperty(
                "errors",
                e.reasons().stream()
                        .map(reason -> Map.of("xpath", reason.xpath(), "message", reason.message()))
                        .toList());
        return problem;
    }

    @ExceptionHandler(InstructionNotFoundException.class)
    public ProblemDetail handleInstructionNotFound(InstructionNotFoundException e) {
        return problem(ProblemType.INSTRUCTION_NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ProblemDetail handleConstraintViolation(ConstraintViolationException e) {
        // Bean Validation messages name the parameter and the bound, and nothing about our
        // internals, so they are safe to pass through. The violation list is flattened rather
        // than serialised, because ConstraintViolation drags its whole object graph with it.
        String detail = e.getConstraintViolations().stream()
                .map(violation -> violation.getPropertyPath() + " " + violation.getMessage())
                .reduce((a, b) -> a + "; " + b)
                .orElse(ProblemType.INVALID_REQUEST.title());
        return problem(ProblemType.INVALID_REQUEST, detail);
    }

    /**
     * The database could not be reached, or the transaction could not be started or committed.
     *
     * <p>{@code ARCHITECTURE.md} §6 has always said this answers {@code 503}
     * {@code urn:...:storage-unavailable}, and until this handler existed it did not: the exception
     * fell through to Spring's default error handling and the caller got a bare {@code 500}. The
     * distinction is not cosmetic. A {@code 500} tells a client its request may have been applied;
     * a {@code 503} with {@code Retry-After} tells it to try again, which is free here because
     * {@code MsgId} makes the retry idempotent (ADR 0002). <strong>No {@code 202} is ever returned
     * for an instruction that did not commit</strong>, so a client that retries on this cannot
     * duplicate a payment.
     *
     * <p>The listed types are exactly the ones a sick database produces, and no more. A
     * {@link org.springframework.dao.DataIntegrityViolationException} or a
     * {@code BadSqlGrammarException} is a defect in <em>this</em> service and is deliberately left
     * to fail as one: dressing a broken statement up as "storage unavailable" would send an operator
     * to look at PostgreSQL and hide the bug for as long as that took.
     */
    @ExceptionHandler({
        // Query timeout, deadlock loser, optimistic/pessimistic concurrency failure - retryable.
        TransientDataAccessException.class,
        RecoverableDataAccessException.class,
        // The connection could not be obtained or was lost mid-statement. Spring classifies this as
        // non-transient, which is a statement about the SQL rather than about the outage.
        DataAccessResourceFailureException.class,
        // No connection to even begin with, and a COMMIT that did not complete.
        CannotCreateTransactionException.class,
        TransactionSystemException.class
    })
    public ResponseEntity<ProblemDetail> handleStorageUnavailable(Exception e) {
        // WARN with the message only. The cause chain carries JDBC URLs and credentials in some
        // drivers' messages, and none of it reaches the wire either way.
        log.warn("Instruction store unavailable: {}: {}", e.getClass().getSimpleName(), e.getMessage());
        metrics.storageUnavailable();

        return ResponseEntity.status(ProblemType.STORAGE_UNAVAILABLE.status())
                .header(HttpHeaders.RETRY_AFTER, "5")
                .body(problem(ProblemType.STORAGE_UNAVAILABLE, ProblemType.STORAGE_UNAVAILABLE.title()));
    }

    @ExceptionHandler(AdmissionControl.IngestOverloadedException.class)
    public ResponseEntity<ProblemDetail> handleOverloaded(AdmissionControl.IngestOverloadedException e) {
        log.debug("Shed request: {}", e.getMessage());
        metrics.requestShed();

        return ResponseEntity.status(ProblemType.INGEST_OVERLOADED.status())
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(problem(ProblemType.INGEST_OVERLOADED, ProblemType.INGEST_OVERLOADED.title()));
    }

    /**
     * Anything not named above.
     *
     * <p>{@code CLAUDE.md} forbids bare {@code 500}s, and until this existed the rule held only for
     * failures that had been anticipated: an unforeseen {@code RuntimeException} fell through to
     * Spring's default error handling and came back as
     * {@code {"timestamp","status","error","path"}} - a second error shape a client would have to
     * parse, for the one case where it has least information to work with.
     *
     * <p><strong>Logged at ERROR with the stack, answered without it.</strong> This is the only
     * handler that logs a stack trace, because it is the only one where the stack is the entire
     * diagnostic - every other failure here is a client's fault and fully described by its type. The
     * correlation id is in the MDC and therefore on the log line, and it is already on the response,
     * so a caller reporting "500, correlation id X" leads straight to it. Logged once and not
     * rethrown: rethrowing would double-log it and change nothing.
     */
    @ExceptionHandler(Exception.class)
    public ProblemDetail handleAnythingElse(Exception e) {
        log.error("Unhandled exception; answering {}", ProblemType.INTERNAL_ERROR.type(), e);
        return problem(ProblemType.INTERNAL_ERROR, ProblemType.INTERNAL_ERROR.title());
    }

    private static ProblemDetail problem(ProblemType type, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(type.status(), detail);
        problem.setType(type.type());
        problem.setTitle(type.title());
        return problem;
    }
}
