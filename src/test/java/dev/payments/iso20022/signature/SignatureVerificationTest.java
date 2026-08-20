package dev.payments.iso20022.signature;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payments.iso20022.ingest.HardenedXmlParser;
import dev.payments.iso20022.ingest.IngestProperties;
import dev.payments.iso20022.ingest.Pain001Validator;
import dev.payments.iso20022.ingest.PaymentIngestService;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.PostgresIntegrationTest;
import dev.payments.iso20022.support.TestXml;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.unit.DataSize;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SignatureVerificationTest extends PostgresIntegrationTest {

    private static final String PATH = "/v1/payments/instructions";

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private Pain001Validator validator;

    @Autowired
    private XmlSignatureVerifier verifier;

    @Autowired
    private CertificateTrustValidator trustValidator;

    @Autowired
    private dev.payments.iso20022.ingest.InstructionRecorder recorder;

    @Autowired
    private dev.payments.iso20022.outbox.Pacs008Mapper mapper;

    private byte[] fixture() {
        return TestXml.fixture("fixtures/pain001/valid-two-payment-info.xml");
    }

    @Test
    void acceptsADocumentSignedByTheTestKey() {
        assertThat(post(Pain001Signer.sign(fixture())).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    @Test
    void rejectsTamperedContentAsSignatureInvalid() throws Exception {
        byte[] tampered = Pain001Signer.tamperWith(Pain001Signer.sign(fixture()), "MsgId", "MSG-TAMPERED-0001");

        var response = post(tampered);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(typeOf(response)).isEqualTo("urn:iso20022-processor:problem:signature-invalid");
    }

    @Test
    void rejectsAnUnsignedDocumentAsSignatureMissing() throws Exception {
        var response = post(fixture());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(typeOf(response)).isEqualTo("urn:iso20022-processor:problem:signature-missing");
    }

    @Test
    void rejectsASignatureOutsideSupplementaryDataAsMissing() throws Exception {
        // Signature wrapping in miniature: a perfectly valid ds:Signature, relocated. Because the
        // verifier reads one exact path rather than searching, a relocated signature is simply not
        // found - it never gets the chance to be "the" signature for a tree it does not cover.
        byte[] signed = Pain001Signer.sign(fixture());
        String relocated = new String(signed, StandardCharsets.UTF_8)
                .replace(
                        "<SplmtryData><Envlp>",
                        "<SplmtryData><Envlp><Placeholder/></Envlp></SplmtryData></CstmrCdtTrfInitn>")
                .replace("</Envlp></SplmtryData></CstmrCdtTrfInitn></Document>", "</Document>");

        var response = post(relocated.getBytes(StandardCharsets.UTF_8));

        assertThat(response.getStatusCode())
                .as("a relocated signature must not be honoured")
                .isIn(HttpStatus.UNAUTHORIZED, HttpStatus.BAD_REQUEST);
    }

    @Test
    void rejectsASchemaValidDocumentCarryingTwoSignatures() throws Exception {
        // SplmtryData is maxOccurs="unbounded", so TWO blocks each holding one signature is
        // perfectly schema-valid and reaches the verifier. That is the case that matters: a
        // document where an implementation could plausibly pick one signature and honour it.
        String text = new String(Pain001Signer.sign(fixture()), StandardCharsets.UTF_8);

        int start = text.indexOf("<SplmtryData>");
        int end = text.indexOf("</SplmtryData>") + "</SplmtryData>".length();
        String supplementaryBlock = text.substring(start, end);
        String doubled = text.substring(0, end) + supplementaryBlock + text.substring(end);

        var response = post(doubled.getBytes(StandardCharsets.UTF_8));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(typeOf(response))
                .as("neither signature may be chosen; the document is ambiguous and must be refused")
                .isEqualTo("urn:iso20022-processor:problem:signature-invalid");
    }

    @Test
    void twoSignaturesInOneEnvelopeAreRejectedBySchemaValidationFirst() throws Exception {
        // The other shape of the same attack, and it never reaches the verifier: Envlp is
        // <xs:any> with maxOccurs="1", so two children is a schema violation. Recorded as its own
        // test because the 400-not-401 outcome is a consequence of validate-before-verify
        // ordering, and a future reordering should have to change this assertion deliberately.
        String text = new String(Pain001Signer.sign(fixture()), StandardCharsets.UTF_8);

        int end = text.indexOf("</Signature>") + "</Signature>".length();
        String signatureElement = text.substring(text.indexOf("<Signature"), end);
        String doubled = text.substring(0, end) + signatureElement + text.substring(end);

        var response = post(doubled.getBytes(StandardCharsets.UTF_8));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(typeOf(response)).isEqualTo("urn:iso20022-processor:problem:xsd-validation-failed");
    }

    @Test
    void rejectsAReferenceThatDoesNotCoverTheWholeDocument() {
        byte[] signed = Pain001Signer.sign(fixture());
        String withFragmentReference =
                new String(signed, StandardCharsets.UTF_8).replace("<Reference URI=\"\">", "<Reference URI=\"#frag\">");

        var response = post(withFragmentReference.getBytes(StandardCharsets.UTF_8));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void secureValidationIsAssertedOnTheValidateContext() throws Exception {
        // The property is set on a JDK context object that exposes no getter, so behaviour cannot
        // distinguish it: a valid signature still validates with secure validation switched off.
        // Asserting the source is the only way to hold ADR 0004's claim to account, and it fails
        // loudly if someone removes the line to make an exotic algorithm work.
        String source = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/java/dev/payments/iso20022/signature/XmlSignatureVerifier.java"),
                StandardCharsets.UTF_8);

        assertThat(source)
                .contains("org.jcp.xml.dsig.secureValidation")
                .contains("context.setProperty(SECURE_VALIDATION, Boolean.TRUE)");
    }

    @Test
    void theDocumentIsParsedExactlyOncePerIngest() {
        // ADR 0005's whole claim in one assertion. A second parse would reopen the window in which
        // the tree that was verified is not the tree that was bound.
        HardenedXmlParser countingParser = spy(new HardenedXmlParser(
                new IngestProperties(DataSize.ofMegabytes(1), 256, java.time.Duration.ofMillis(50))));
        var service = new PaymentIngestService(countingParser, validator, verifier, trustValidator, recorder, mapper);

        service.ingest(Pain001Signer.sign(fixture()));

        verify(countingParser, times(1)).parse(any());
    }

    @Test
    void theVerifierReturnsTheChainSoTrustCanBeEvaluatedSeparately() {
        var dom = TestXml.parse(Pain001Signer.sign(fixture()));

        var chain = verifier.verify(dom);

        assertThat(chain)
                .as("a valid signature is not authentication; the next step needs the chain")
                .hasSizeGreaterThanOrEqualTo(2);
        assertThat(chain.getFirst().getSubjectX500Principal().getName()).contains("TEST-ONLY-DO-NOT-USE-IN-PRODUCTION");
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
