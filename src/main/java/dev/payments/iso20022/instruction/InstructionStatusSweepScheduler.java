package dev.payments.iso20022.instruction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives {@link InstructionStatusSweeper} on a fixed delay. Scheduling only, in its own bean, so the
 * sweeper's {@code @Transactional} is reached through a proxy rather than by self-invocation.
 */
@Component
@ConditionalOnProperty(name = "iso20022.sweeper.enabled", havingValue = "true", matchIfMissing = true)
public class InstructionStatusSweepScheduler {

    private static final Logger log = LoggerFactory.getLogger(InstructionStatusSweepScheduler.class);

    private final InstructionStatusSweeper sweeper;

    public InstructionStatusSweepScheduler(InstructionStatusSweeper sweeper) {
        this.sweeper = sweeper;
    }

    @Scheduled(fixedDelayString = "${iso20022.sweeper.poll-interval:PT1S}")
    public void poll() {
        try {
            sweeper.sweep();
        } catch (DataAccessException e) {
            // The sweep is idempotent and runs again next tick, so one failed pass changes nothing.
            // Logged once rather than rethrown into the scheduler, which would log it twice.
            log.warn("Instruction status sweep could not reach the database: {}", e.getMessage());
        }
    }
}
