package dev.payments.iso20022.signature;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.io.Resource;

/**
 * @param trustAnchorsPem PEM bundle of trust anchors, mounted into the container. Deliberately has
 *     no default: an empty trust set would reject every message with {@code certificate-untrusted},
 *     which looks exactly like a client problem and is not. Better to refuse to start.
 */
@ConfigurationProperties(prefix = "iso20022.signature")
public record SignatureProperties(Resource trustAnchorsPem) {}
