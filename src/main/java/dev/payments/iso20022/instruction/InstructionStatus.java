package dev.payments.iso20022.instruction;

/**
 * The lifecycle of an accepted instruction.
 *
 * <p>Mirrored by a {@code CHECK} constraint on {@code payment_instruction.status}: an unknown state
 * must be impossible in the database, not merely unrepresentable in Java. A process writing to this
 * schema without going through this enum is exactly the case the constraint is for.
 */
public enum InstructionStatus {

    /** Committed, with its outbox rows. Nothing has been published yet. */
    ACCEPTED,

    /** Every {@code PmtInf} produced an event that reached the broker. */
    PUBLISHED,

    /** Some {@code PmtInf} events published; at least one exhausted its attempts. */
    PARTIALLY_DEAD_LETTERED,

    /** No {@code PmtInf} event reached the broker; all exhausted their attempts. */
    DEAD_LETTERED
}
