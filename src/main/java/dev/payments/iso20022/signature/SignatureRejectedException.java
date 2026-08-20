package dev.payments.iso20022.signature;

import dev.payments.iso20022.api.ProblemType;
import java.io.Serial;

/**
 * The document was not accepted on signature or trust grounds. One type, four outcomes carried in
 * {@link #problemType()} - a valid signature from an unknown issuer must never be reported as an
 * invalid signature. Four exception classes would say the same with three more files and one more
 * place for the mapping to drift.
 */
public class SignatureRejectedException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient ProblemType problemType;

    public SignatureRejectedException(ProblemType problemType, String message) {
        super(message);
        this.problemType = problemType;
    }

    public SignatureRejectedException(ProblemType problemType, String message, Throwable cause) {
        super(message, cause);
        this.problemType = problemType;
    }

    public ProblemType problemType() {
        return problemType;
    }
}
