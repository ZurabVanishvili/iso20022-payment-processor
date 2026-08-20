package dev.payments.iso20022.instruction;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Decides when an instruction is finished.
 *
 * <p>Runs in its <strong>own transaction, independent of the relay claim</strong>. The obvious
 * implementation - deciding inside the claiming transaction on "no non-SENT outbox rows remain" - is
 * wrong twice over:
 *
 * <ul>
 *   <li>dead-lettering DELETES the outbox row, so that predicate is also satisfied by a permanent
 *       failure, and a partially dead-lettered instruction gets reported PUBLISHED;
 *   <li>two relays can hold one outbox row each for the same instruction. Under READ COMMITTED
 *       neither sees the other's uncommitted SENT, so the check fails for both and the instruction
 *       sticks in ACCEPTED forever.
 * </ul>
 *
 * <p>Instead it counts committed outcomes - SENT rows plus dead-letter rows - against
 * {@code nb_of_pmt_inf}. ARCHITECTURE.md 4.2b.
 */
@Component
public class InstructionStatusSweeper {

    private static final Logger log = LoggerFactory.getLogger(InstructionStatusSweeper.class);

    private final PaymentInstructionRepository repository;
    private final int batchSize;

    public InstructionStatusSweeper(
            PaymentInstructionRepository repository, @Value("${iso20022.sweeper.batch-size:200}") int batchSize) {
        this.repository = repository;
        this.batchSize = batchSize;
    }

    @Transactional(timeout = 15)
    public int sweep() {
        int transitioned = 0;

        for (var candidate : repository.claimInFlight(batchSize)) {
            var outcomes = repository.countOutcomes(candidate.msgId());
            if (outcomes.total() < candidate.nbOfPmtInf()) {
                continue; // still in flight; nothing to decide yet
            }

            InstructionStatus terminal = terminalStatusFor(outcomes, candidate.nbOfPmtInf());

            if (repository.transitionFromAccepted(candidate.msgId(), terminal) == 1) {
                // Only when the guarded UPDATE actually changed a row. Appending unconditionally
                // would write a duplicate transition on every re-run of the sweeper.
                repository.appendHistory(
                        candidate.msgId(),
                        InstructionStatus.ACCEPTED,
                        terminal,
                        detailFor(outcomes, candidate.nbOfPmtInf()),
                        UUID.randomUUID());
                transitioned++;
                log.info(
                        "Instruction msg_id={} reached {} ({} sent, {} dead-lettered of {})",
                        candidate.msgId(),
                        terminal,
                        outcomes.sent(),
                        outcomes.dead(),
                        candidate.nbOfPmtInf());
            }
        }
        return transitioned;
    }

    private static InstructionStatus terminalStatusFor(PaymentInstructionRepository.Outcomes outcomes, int expected) {
        if (outcomes.dead() == 0) {
            return InstructionStatus.PUBLISHED;
        }
        return outcomes.dead() == expected
                ? InstructionStatus.DEAD_LETTERED
                : InstructionStatus.PARTIALLY_DEAD_LETTERED;
    }

    private static String detailFor(PaymentInstructionRepository.Outcomes outcomes, int expected) {
        return outcomes.dead() == 0
                ? null
                : "%d of %d payment information blocks dead-lettered".formatted(outcomes.dead(), expected);
    }
}
