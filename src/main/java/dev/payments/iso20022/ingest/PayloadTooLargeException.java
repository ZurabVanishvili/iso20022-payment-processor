package dev.payments.iso20022.ingest;

import java.io.Serial;

/**
 * The request body exceeded the configured cap. Separate from {@link MalformedXmlException} and
 * carrying its own {@code 413}, so a client can tell "fix your XML" from "split your batch".
 */
public class PayloadTooLargeException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public PayloadTooLargeException(String message) {
        super(message);
    }
}
