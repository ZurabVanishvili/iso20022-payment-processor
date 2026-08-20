package dev.payments.iso20022.outbox;

import java.io.Serial;
import java.util.List;

/**
 * The document is schema-valid and correctly signed, and still cannot become a {@code pacs.008}.
 *
 * <p>{@code CdtrAgt} and {@code Cdtr} are {@code minOccurs="0"} in {@code pain.001} and mandatory in
 * {@code pacs.008}; {@code Amt/EqvtAmt} needs an FX rate this system does not have. Defaulting them
 * would fabricate a creditor agent and route money to the wrong bank, so the instruction is refused
 * at the boundary while the client is still listening (ADR 0007).
 *
 * <p>{@code 422}, not {@code 400}: the XML matches the published schema, and overloading
 * {@code 400} would make those two cases indistinguishable.
 */
public class UnmappableInstructionException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient List<Unmappable> reasons;

    public UnmappableInstructionException(List<Unmappable> reasons) {
        super("Instruction cannot be mapped to pacs.008: %d problem(s)".formatted(reasons.size()));
        this.reasons = List.copyOf(reasons);
    }

    public List<Unmappable> reasons() {
        return reasons;
    }

    /**
     * @param message what is missing or unsupported
     */
    public record Unmappable(String xpath, String message) {}
}
