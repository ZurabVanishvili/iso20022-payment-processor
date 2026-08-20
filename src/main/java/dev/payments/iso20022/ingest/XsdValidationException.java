package dev.payments.iso20022.ingest;

import java.io.Serial;
import java.util.List;

/**
 * The document is well-formed XML but does not conform to {@code pain.001.001.09}. Carries
 * <em>every</em> violation, not the first: one response should be enough to fix the document.
 */
public class XsdValidationException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient List<Violation> violations;

    public XsdValidationException(List<Violation> violations) {
        super("Document failed pain.001.001.09 validation with %d violation(s)".formatted(violations.size()));
        this.violations = List.copyOf(violations);
    }

    public List<Violation> violations() {
        return violations;
    }

    /**
     * @param xpath e.g. {@code /Document/CstmrCdtTrfInitn/PmtInf[2]/CdtTrfTxInf/Amt}. There is no
     *     line number because the document is validated from a DOM, which has no source positions.
     * @param message the validator's own wording, passed through unedited
     */
    public record Violation(String xpath, String message) {}
}
