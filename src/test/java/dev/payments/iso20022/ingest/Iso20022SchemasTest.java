package dev.payments.iso20022.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.transform.dom.DOMSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.unit.DataSize;
import org.xml.sax.SAXParseException;

class Iso20022SchemasTest {

    private final Iso20022Schemas schemas = new Iso20022Schemas();
    private final HardenedXmlParser parser =
            new HardenedXmlParser(new IngestProperties(DataSize.ofMegabytes(1), 256, java.time.Duration.ofMillis(50)));

    @Test
    void acceptsTheCanonicalValidPain001() throws Exception {
        var document = parser.parse(fixture("fixtures/pain001/valid-two-payment-info.xml"));

        assertThatCode(() -> schemas.newPain00100109Validator().validate(new DOMSource(document)))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsAPain001MissingAMandatoryElement() {
        // GrpHdr without NbOfTxs. Mandatory in GroupHeader85.
        var document = parser.parse("""
                <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pain.001.001.09">
                  <CstmrCdtTrfInitn>
                    <GrpHdr>
                      <MsgId>MSG-1</MsgId>
                      <CreDtTm>2026-08-19T09:00:00</CreDtTm>
                      <InitgPty/>
                    </GrpHdr>
                  </CstmrCdtTrfInitn>
                </Document>
                """.getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> schemas.newPain00100109Validator().validate(new DOMSource(document)))
                .isInstanceOf(SAXParseException.class);
    }

    @Test
    void acceptsAnEnvelopedSignatureInsideSupplementaryData() throws Exception {
        // The fact ADR 0006 rests on: SupplementaryDataEnvelope1 is
        // <xs:any namespace="##any" processContents="lax"/>, so a ds:Signature there is skipped
        // by the validator rather than rejected. If this ever fails, the whole signature
        // placement decision is void and the BAH alternative has to be revisited.
        byte[] withSignature = new String(
                        fixture("fixtures/pain001/valid-two-payment-info.xml"), StandardCharsets.UTF_8)
                .replace("</CstmrCdtTrfInitn>", """
                          <SplmtryData>
                            <Envlp>
                              <ds:Signature xmlns:ds="http://www.w3.org/2000/09/xmldsig#">
                                <ds:SignedInfo><ds:Reference URI=""/></ds:SignedInfo>
                              </ds:Signature>
                            </Envlp>
                          </SplmtryData>
                        </CstmrCdtTrfInitn>
                        """)
                .getBytes(StandardCharsets.UTF_8);

        var document = parser.parse(withSignature);

        assertThatCode(() -> schemas.newPain00100109Validator().validate(new DOMSource(document)))
                .as("an enveloped ds:Signature in SplmtryData/Envlp must pass the UNMODIFIED official schema")
                .doesNotThrowAnyException();
    }

    @Test
    void producesAFreshValidatorEachTimeBecauseValidatorsAreNotThreadSafe() {
        assertThat(schemas.newPain00100109Validator())
                .as("Schema is thread-safe and shared; Validator is not and must never be")
                .isNotSameAs(schemas.newPain00100109Validator());
    }

    @Test
    void compilesThePacs008SchemaTooSoEmittedDocumentsCanBeProvenValid() {
        assertThat(schemas.newPacs00800109Validator()).isNotNull();
    }

    @Test
    void reportsProvenanceForBothSchemas() {
        assertThat(schemas.provenance())
                .extracting(Iso20022Schemas.SchemaProvenance::messageIdentifier)
                .containsExactly("pain.001.001.09", "pacs.008.001.09");
    }

    @Test
    void shippedSchemaDigestsMatchTheOnesRecordedInNotice() throws Exception {
        // NOTICE.md is the licence and provenance record. If a schema is edited - or silently
        // swapped - the digest drifts and this fails. Reading the expected values back out of
        // NOTICE.md rather than re-typing them means the document cannot go stale unnoticed.
        String notice = new String(fixture("xsd/NOTICE.md"), StandardCharsets.UTF_8);
        List<Iso20022Schemas.SchemaProvenance> provenance = schemas.provenance();

        assertThat(provenance).isNotEmpty();
        for (var entry : provenance) {
            assertThat(entry.sha256())
                    .as("runtime digest of %s", entry.resource())
                    .isEqualTo(actualDigest(entry.resource()));
            assertThat(recordedDigest(notice, entry.resource()))
                    .as("NOTICE.md digest for %s", entry.resource())
                    .isEqualTo(entry.sha256());
        }
    }

    @Test
    void noticeStatesThatTheLicenceIsUnverified() {
        String notice = new String(fixture("xsd/NOTICE.md"), StandardCharsets.UTF_8);

        assertThat(notice)
                .as("the ISO 20022 terms could not be read from the build environment; that must stay visible")
                .contains("has NOT been verified");
    }

    private static String recordedDigest(String notice, String resource) {
        String fileName = resource.substring(resource.lastIndexOf('/') + 1);
        Matcher matcher = Pattern.compile("`" + Pattern.quote(fileName) + "` \\| `([0-9a-f]{64})`")
                .matcher(notice);
        assertThat(matcher.find())
                .as("NOTICE.md must carry a digest row for %s", fileName)
                .isTrue();
        return matcher.group(1);
    }

    private static String actualDigest(String resource) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(fixture(resource)));
    }

    private static byte[] fixture(String resource) {
        try (InputStream in = new ClassPathResource(resource).getInputStream()) {
            return in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Missing test resource " + resource, e);
        }
    }
}
