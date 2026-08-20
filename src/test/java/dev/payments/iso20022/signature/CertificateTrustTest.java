package dev.payments.iso20022.signature;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.PostgresIntegrationTest;
import dev.payments.iso20022.support.TestXml;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * The distinction this whole design exists to preserve: a cryptographically perfect signature from
 * an issuer we do not know is <em>not</em> an invalid signature, and must not be reported as one.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CertificateTrustTest extends PostgresIntegrationTest {

    private static final String PATH = "/v1/payments/instructions";

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    private byte[] fixture() {
        return TestXml.fixture("fixtures/pain001/valid-two-payment-info.xml");
    }

    @Test
    void acceptsACertificateThatChainsToTheConfiguredAnchor() {
        var response = post(Pain001Signer.sign(fixture()));

        assertThat(response.getStatusCode())
                .as("proves the anchor is actually consulted rather than the check being vacuous")
                .isEqualTo(HttpStatus.ACCEPTED);
    }

    @Test
    void rejectsAValidSignatureFromAnUntrustedIssuer() throws Exception {
        // The self-signed key produces a perfectly correct signature. Everything about the
        // cryptography is right; the only thing wrong is who signed it.
        byte[] signed = Pain001Signer.sign(fixture(), "pki/untrusted-signer.p12", "untrusted-signer");

        var response = post(signed);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(typeOf(response))
                .as("this must NOT be reported as signature-invalid - the signature is valid")
                .isEqualTo("urn:iso20022-processor:problem:certificate-untrusted");
    }

    @Test
    void rejectsACertificateThatChainsCorrectlyButHasExpired() throws Exception {
        byte[] signed = Pain001Signer.sign(fixture(), "pki/expired-signer.p12", "expired-signer");

        var response = post(signed);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(typeOf(response))
                .as("expired is a different conversation from untrusted: renew, versus who are you")
                .isEqualTo("urn:iso20022-processor:problem:certificate-expired");
    }

    @Test
    void refusesToStartWhenTheTrustAnchorFileIsMissing() {
        var missing = new FileSystemResource("target/no-such-trust-anchors.pem");

        assertThatThrownBy(() -> new CertificateTrustValidator(new SignatureProperties(missing)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not exist")
                .hasMessageContaining("Refusing to start");
    }

    @Test
    void refusesToStartWhenTheTrustAnchorFileCarriesNoCertificate() throws Exception {
        var empty = java.nio.file.Path.of("target/empty-trust-anchors.pem");
        java.nio.file.Files.writeString(empty, "# no certificates here\n");

        assertThatThrownBy(() ->
                        new CertificateTrustValidator(new SignatureProperties(new FileSystemResource(empty.toFile()))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No certificate found");
    }

    @Test
    void loadsTheAnchorsItWasPointedAt() {
        var validator =
                new CertificateTrustValidator(new SignatureProperties(new ClassPathResource("pki/trust-anchors.pem")));

        assertThat(validator).isNotNull();
    }

    @Test
    void revocationCheckingIsExplicitlyDisabledRatherThanLeftToTheDefault() throws Exception {
        // The largest accepted security gap in the design. Asserting the source keeps it visible:
        // if someone later removes the line, this fails and they must decide deliberately rather
        // than inherit a default. ADR 0004 and docs/THREAT_MODEL.md both record the reasoning.
        String source = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/java/dev/payments/iso20022/signature/CertificateTrustValidator.java"));

        assertThat(source).contains("parameters.setRevocationEnabled(false)");
    }

    private ResponseEntity<String> post(byte[] body) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_XML);
        return restTemplate.exchange(
                "http://localhost:" + port + PATH, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private static String typeOf(ResponseEntity<String> response) throws Exception {
        return new ObjectMapper().readTree(response.getBody()).get("type").asText();
    }
}
