package dev.payments.iso20022.signature;

import dev.payments.iso20022.api.ProblemType;
import java.io.IOException;
import java.io.InputStream;
import java.security.InvalidAlgorithmParameterException;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertPath;
import java.security.cert.CertPathValidator;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Decides whether a certificate chain is one we trust - the second of the two checks ADR 0004 keeps
 * apart. {@link XmlSignatureVerifier} has established that the signature matches the certificate in
 * {@code KeyInfo}, which proves possession of a private key and nothing about who holds it; an
 * attacker generates a keypair in a second. Only this class turns a valid signature into an
 * authenticated one.
 *
 * <p>Expired and untrusted are reported separately: one tells the client to renew, the other means
 * looking at the mounted truststore.
 */
@Component
public final class CertificateTrustValidator {

    private static final Logger log = LoggerFactory.getLogger(CertificateTrustValidator.class);

    private static final String NO_CERTIFICATE_MESSAGE = "No certificate found in %s. Refusing to start rather than"
            + " rejecting every message with a misleading certificate-untrusted.";

    private final Set<TrustAnchor> trustAnchors;

    public CertificateTrustValidator(SignatureProperties properties) {
        this.trustAnchors = loadTrustAnchors(properties);
        log.info(
                "Loaded {} trust anchor(s) from {}",
                trustAnchors.size(),
                properties.trustAnchorsPem().getDescription());
    }

    public void requireTrusted(List<X509Certificate> chain) {
        if (chain.isEmpty()) {
            throw new SignatureRejectedException(ProblemType.CERTIFICATE_UNTRUSTED, "No certificate to validate");
        }

        // Validity is checked first and reported separately. PKIX would also catch an expired
        // certificate, but it reports it as a path failure, and "your certificate expired" is a
        // different conversation from "we have never heard of your issuer".
        requireWithinValidityWindow(chain);

        List<X509Certificate> path = pathExcludingSelfSignedAnchor(chain);

        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            CertPath certPath = factory.generateCertPath(path);

            PKIXParameters parameters = new PKIXParameters(trustAnchors);
            // Explicitly off, not left to the default. Revocation needs a third-party call on the
            // ingest path, putting the p99 target at the mercy of someone else's availability and
            // forcing a fail-open/fail-closed decision. ADR 0004 records this as the largest
            // accepted security gap and docs/THREAT_MODEL.md carries it as residual risk.
            parameters.setRevocationEnabled(false);

            CertPathValidator.getInstance("PKIX").validate(certPath, parameters);
        } catch (CertPathValidatorException e) {
            throw new SignatureRejectedException(
                    ProblemType.CERTIFICATE_UNTRUSTED,
                    "Certificate chain does not build to a configured trust anchor",
                    e);
        } catch (CertificateException | NoSuchAlgorithmException | InvalidAlgorithmParameterException e) {
            throw new SignatureRejectedException(
                    ProblemType.CERTIFICATE_UNTRUSTED, "Certificate chain could not be validated", e);
        }
    }

    private static void requireWithinValidityWindow(List<X509Certificate> chain) {
        for (X509Certificate certificate : chain) {
            try {
                // Application clock, which is the one deliberate exception to the database-time
                // rule in ARCHITECTURE.md 6. Threading a database timestamp into PKIX would buy
                // accuracy measured in seconds against a window measured in years.
                certificate.checkValidity();
            } catch (CertificateExpiredException | CertificateNotYetValidException e) {
                throw new SignatureRejectedException(
                        ProblemType.CERTIFICATE_EXPIRED,
                        "Certificate %s is outside its validity window"
                                .formatted(certificate.getSubjectX500Principal().getName()),
                        e);
            }
        }
    }

    /**
     * PKIX validates a path <em>from</em> an anchor, so the anchor must not be in the path. Senders
     * routinely include the root in {@code KeyInfo}, so it is stripped rather than rejected. A lone
     * self-signed certificate is kept: it correctly fails to chain, which is
     * {@code certificate-untrusted}.
     */
    private static List<X509Certificate> pathExcludingSelfSignedAnchor(List<X509Certificate> chain) {
        List<X509Certificate> path = new ArrayList<>(chain);
        while (path.size() > 1 && isSelfSigned(path.getLast())) {
            path.removeLast();
        }
        return path;
    }

    private static boolean isSelfSigned(X509Certificate certificate) {
        return certificate.getSubjectX500Principal().equals(certificate.getIssuerX500Principal());
    }

    private static Set<TrustAnchor> loadTrustAnchors(SignatureProperties properties) {
        var resource = properties.trustAnchorsPem();
        if (resource == null || !resource.exists()) {
            throw new IllegalStateException("iso20022.signature.trust-anchors-pem does not exist: "
                    + (resource == null ? "<unset>" : resource.getDescription())
                    + ". Refusing to start: an empty trust set would reject every message with"
                    + " certificate-untrusted, which reads as a client fault and is not.");
        }

        Set<TrustAnchor> anchors = new LinkedHashSet<>();
        try (InputStream in = resource.getInputStream()) {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            for (var certificate : factory.generateCertificates(in)) {
                anchors.add(new TrustAnchor((X509Certificate) certificate, null));
            }
        } catch (IOException | CertificateException e) {
            // A PEM with no certificate throws here rather than yielding an empty collection, so
            // both routes lead to the same operator problem and must read the same way.
            throw new IllegalStateException(NO_CERTIFICATE_MESSAGE.formatted(resource.getDescription()), e);
        }

        if (anchors.isEmpty()) {
            throw new IllegalStateException(NO_CERTIFICATE_MESSAGE.formatted(resource.getDescription()));
        }
        return Set.copyOf(anchors);
    }
}
