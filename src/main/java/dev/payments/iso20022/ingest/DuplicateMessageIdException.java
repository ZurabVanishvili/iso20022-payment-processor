package dev.payments.iso20022.ingest;

import java.io.Serial;
import java.util.HexFormat;

/**
 * The same {@code MsgId} arrived carrying different bytes - a client defect, and loud on purpose: a
 * sender whose reference allocation is broken would otherwise keep overwriting its own instructions.
 * Both digests go on the wire so the client can diff its own two payloads.
 */
public class DuplicateMessageIdException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String msgId;
    private final String storedSha256;
    private final String submittedSha256;

    public DuplicateMessageIdException(String msgId, byte[] storedSha256, byte[] submittedSha256) {
        super("MsgId %s was already used for a different payload".formatted(msgId));
        this.msgId = msgId;
        this.storedSha256 = HexFormat.of().formatHex(storedSha256);
        this.submittedSha256 = HexFormat.of().formatHex(submittedSha256);
    }

    public String msgId() {
        return msgId;
    }

    public String storedSha256() {
        return storedSha256;
    }

    public String submittedSha256() {
        return submittedSha256;
    }
}
