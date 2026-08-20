package dev.payments.iso20022.ingest;

import dev.payments.iso20022.generated.pain001.CustomerCreditTransferInitiationV09;
import dev.payments.iso20022.instruction.InstructionStatus;
import dev.payments.iso20022.instruction.PaymentInstructionRepository;
import dev.payments.iso20022.observability.CorrelationId;
import dev.payments.iso20022.observability.PaymentMetrics;
import dev.payments.iso20022.outbox.OutboxRepository;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The one transaction boundary of the ingest use case.
 *
 * <p>A separate bean rather than a {@code @Transactional} method on {@link PaymentIngestService}: an
 * annotated method invoked through {@code this.} bypasses the proxy and is silently not
 * transactional at all. That failure mode is invisible in review and shows up only as a half-written
 * record after a crash, so the structure rules it out.
 *
 * <p>The outbox rows join this same transaction. Nothing here publishes.
 */
@Component
public class InstructionRecorder {

    private static final Logger log = LoggerFactory.getLogger(InstructionRecorder.class);

    private final PaymentInstructionRepository repository;
    private final OutboxRepository outbox;
    private final PaymentMetrics metrics;

    public InstructionRecorder(
            PaymentInstructionRepository repository, OutboxRepository outbox, PaymentMetrics metrics) {
        this.repository = repository;
        this.outbox = outbox;
        this.metrics = metrics;
    }

    /**
     * @return whether this call created the instruction, or replayed an identical earlier one
     * @throws DuplicateMessageIdException if the {@code MsgId} exists with different bytes
     */
    @Transactional
    public RecordOutcome record(PaymentIngestService.AcceptedInstruction accepted, byte[] rawPayload) {
        CustomerCreditTransferInitiationV09 initiation = accepted.instruction().getCstmrCdtTrfInitn();
        // The id the caller was given in the response header, so a row, a log line, a Kafka
        // header and a trace all name the same request. Generating a fresh one here would make
        // the stored value untraceable back to the customer's own reference.
        UUID correlationId = CorrelationId.current();

        var newInstruction = new PaymentInstructionRepository.NewInstruction(
                accepted.msgId(),
                accepted.payloadSha256(),
                rawPayload,
                Integer.parseInt(initiation.getGrpHdr().getNbOfTxs()),
                initiation.getPmtInf().size(),
                initiation.getGrpHdr().getCtrlSum(),
                initiation.getGrpHdr().getInitgPty() == null
                        ? null
                        : initiation.getGrpHdr().getInitgPty().getNm(),
                subjectDnOf(accepted.signerChain()),
                serialOf(accepted.signerChain()),
                correlationId);

        if (repository.insertIfAbsent(newInstruction)) {
            repository.appendHistory(accepted.msgId(), null, InstructionStatus.ACCEPTED, null, correlationId);

            // Same transaction as the instruction row. Nothing is published here: a broker publish
            // inside a database transaction is exactly the coupling ADR 0001 exists to remove.
            int events = outbox.insertAll(accepted.msgId(), correlationId, accepted.events());

            log.info(
                    "Accepted instruction msg_id={} pmt_inf_count={} outbox_rows={}",
                    accepted.msgId(),
                    newInstruction.nbOfPmtInf(),
                    events);
            metrics.instructionAccepted();
            return RecordOutcome.CREATED;
        }

        // Someone already holds this msg_id. Whether it was an earlier request or a concurrent one
        // does not matter: the digest decides. Comparing bytes is what makes a retry free and a
        // reference collision loud.
        byte[] stored = repository
                .findPayloadSha256(accepted.msgId())
                .orElseThrow(() -> new IllegalStateException(
                        "Insert conflicted on msg_id %s but no row is visible".formatted(accepted.msgId())));

        if (!Arrays.equals(stored, accepted.payloadSha256())) {
            metrics.msgIdCollision();
            throw new DuplicateMessageIdException(accepted.msgId(), stored, accepted.payloadSha256());
        }

        log.info("Replayed identical instruction msg_id={}", accepted.msgId());
        metrics.instructionReplayed();
        return RecordOutcome.REPLAYED;
    }

    private static String subjectDnOf(List<X509Certificate> chain) {
        return chain.getFirst().getSubjectX500Principal().getName();
    }

    private static String serialOf(List<X509Certificate> chain) {
        return chain.getFirst().getSerialNumber().toString(16);
    }

    public enum RecordOutcome {
        CREATED,
        REPLAYED
    }
}
