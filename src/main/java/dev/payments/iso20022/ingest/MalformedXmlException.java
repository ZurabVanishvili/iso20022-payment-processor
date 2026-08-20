package dev.payments.iso20022.ingest;

import java.io.Serial;

/**
 * The request body could not be turned into a document tree.
 *
 * <p>Covers ordinary syntax errors and everything the hardened parser refuses on purpose: a DTD
 * declaration, an external entity reference, an oversized body. All map to a single {@code 400},
 * because distinguishing "your XML is broken" from "your XML is hostile" would tell an attacker
 * which probe got closer.
 */
public class MalformedXmlException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public MalformedXmlException(String message, Throwable cause) {
        super(message, cause);
    }

    public MalformedXmlException(String message) {
        super(message);
    }
}
