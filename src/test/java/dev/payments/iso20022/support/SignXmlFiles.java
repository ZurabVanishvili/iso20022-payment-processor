package dev.payments.iso20022.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Signs committed example documents with the TEST-ONLY key: {@code input output [input output ...]}.
 *
 * <p>Run through {@code scripts/sign-examples.sh}. Tests sign their fixtures at run time; this exists
 * only for the few documents a person sends by hand - the README example and the demo messages - which
 * must be committed already signed. Any edit to such a file breaks its signature, so it is regenerated
 * from an unsigned source rather than edited.
 */
public final class SignXmlFiles {

    private SignXmlFiles() {}

    public static void main(String[] args) throws IOException {
        if (args.length == 0 || args.length % 2 != 0) {
            throw new IllegalArgumentException("usage: input output [input output ...]");
        }
        for (int i = 0; i < args.length; i += 2) {
            byte[] unsigned = Files.readAllBytes(Path.of(args[i]));
            Files.write(Path.of(args[i + 1]), Pain001Signer.sign(unsigned));
        }
    }
}
