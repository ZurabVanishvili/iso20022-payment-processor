package dev.payments.iso20022.instruction;

import java.io.Serial;

/** No instruction is stored under that {@code MsgId}. */
public class InstructionNotFoundException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public InstructionNotFoundException(String msgId) {
        super("No instruction with MsgId " + msgId);
    }
}
