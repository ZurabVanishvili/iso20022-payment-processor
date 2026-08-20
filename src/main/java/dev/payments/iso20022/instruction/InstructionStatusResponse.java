package dev.payments.iso20022.instruction;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What a customer sees when they ask about an instruction.
 *
 * <p>A projection, and what it leaves out is the point: no {@code raw_payload}, no account
 * identifier, no debtor, creditor or initiating-party name. Dropping PII in the type rather than at
 * each call site means no future endpoint can leak it by reusing this record. {@code ctrlSum} and
 * {@code nbOfTxs} stay because reconciling a batch needs them and neither identifies a person.
 *
 * @param nbOfPmtInf how many events this instruction owes the clearing side - the sweeper's
 *     denominator, exposed so an operator can see why one is still in flight
 */
@Schema(description = "Current state of a submitted payment instruction and how it got there")
public record InstructionStatusResponse(
        String msgId,
        InstructionStatus status,
        Instant receivedAt,
        int nbOfTxs,
        int nbOfPmtInf,
        BigDecimal ctrlSum,
        String signerSubjectDn,
        List<Transition> history) {

    public InstructionStatusResponse {
        history = List.copyOf(history);
    }

    public static InstructionStatusResponse of(
            PaymentInstructionRepository.StoredInstruction stored,
            List<PaymentInstructionRepository.StatusTransition> history) {

        return new InstructionStatusResponse(
                stored.msgId(),
                stored.status(),
                stored.receivedAt(),
                stored.nbOfTxs(),
                stored.nbOfPmtInf(),
                stored.ctrlSum(),
                stored.signerSubjectDn(),
                history.stream().map(Transition::of).toList());
    }

    /**
     * @param fromStatus null for the first transition into {@code ACCEPTED}
     */
    public record Transition(
            InstructionStatus fromStatus,
            InstructionStatus toStatus,
            Instant occurredAt,
            UUID correlationId,
            String detail) {

        static Transition of(PaymentInstructionRepository.StatusTransition transition) {
            return new Transition(
                    transition.fromStatus(),
                    transition.toStatus(),
                    transition.occurredAt(),
                    transition.correlationId(),
                    transition.detail());
        }
    }
}
