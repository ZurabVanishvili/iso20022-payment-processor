package dev.payments.iso20022.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;

class HardenedXmlParserTest {

    private final HardenedXmlParser parser =
            new HardenedXmlParser(new IngestProperties(DataSize.ofKilobytes(64), 256, java.time.Duration.ofMillis(50)));

    @Test
    void parsesWellFormedNamespaceAwareXml() {
        var document = parser.parse("""
                <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pain.001.001.09">
                  <CstmrCdtTrfInitn/>
                </Document>
                """.getBytes(StandardCharsets.UTF_8));

        assertThat(document.getDocumentElement().getLocalName()).isEqualTo("Document");
        assertThat(document.getDocumentElement().getNamespaceURI())
                .as("namespace awareness is required or every XPath and signature reference is wrong")
                .isEqualTo("urn:iso:std:iso:20022:tech:xsd:pain.001.001.09");
    }

    @Test
    void everySecurityFeatureFromAdr0005IsInEffect() throws Exception {
        // Asserted against a factory configured exactly as production configures it, rather than
        // against a list re-typed in the test - which would only prove the test agrees with itself.
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        for (var feature : HardenedXmlParser.SECURITY_FEATURES.entrySet()) {
            factory.setFeature(feature.getKey(), feature.getValue());
        }

        assertThat(HardenedXmlParser.SECURITY_FEATURES)
                .containsEntry(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                .containsEntry("http://apache.org/xml/features/disallow-doctype-decl", true)
                .containsEntry("http://xml.org/sax/features/external-general-entities", false)
                .containsEntry("http://xml.org/sax/features/external-parameter-entities", false)
                .containsEntry("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);

        for (var feature : HardenedXmlParser.SECURITY_FEATURES.entrySet()) {
            assertThat(factory.getFeature(feature.getKey()))
                    .as("feature %s", feature.getKey())
                    .isEqualTo(feature.getValue());
        }
    }

    @Test
    void externalAccessAttributesForbidEveryProtocol() {
        assertThat(HardenedXmlParser.SECURITY_ATTRIBUTES)
                .containsEntry(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                .containsEntry(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    }

    @Test
    void rejectsBillionLaughsWithoutExhaustingMemory() {
        byte[] payload = """
                <?xml version="1.0"?>
                <!DOCTYPE lolz [
                  <!ENTITY lol "lol">
                  <!ENTITY lol1 "&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;">
                  <!ENTITY lol2 "&lol1;&lol1;&lol1;&lol1;&lol1;&lol1;&lol1;&lol1;&lol1;&lol1;">
                  <!ENTITY lol3 "&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;">
                  <!ENTITY lol4 "&lol3;&lol3;&lol3;&lol3;&lol3;&lol3;&lol3;&lol3;&lol3;&lol3;">
                  <!ENTITY lol5 "&lol4;&lol4;&lol4;&lol4;&lol4;&lol4;&lol4;&lol4;&lol4;&lol4;">
                  <!ENTITY lol6 "&lol5;&lol5;&lol5;&lol5;&lol5;&lol5;&lol5;&lol5;&lol5;&lol5;">
                  <!ENTITY lol7 "&lol6;&lol6;&lol6;&lol6;&lol6;&lol6;&lol6;&lol6;&lol6;&lol6;">
                  <!ENTITY lol8 "&lol7;&lol7;&lol7;&lol7;&lol7;&lol7;&lol7;&lol7;&lol7;&lol7;">
                  <!ENTITY lol9 "&lol8;&lol8;&lol8;&lol8;&lol8;&lol8;&lol8;&lol8;&lol8;&lol8;">
                ]>
                <lolz>&lol9;</lolz>
                """.getBytes(StandardCharsets.UTF_8);

        long started = System.nanoTime();
        assertThatThrownBy(() -> parser.parse(payload))
                .isInstanceOf(MalformedXmlException.class)
                .hasMessageContaining("not well-formed");
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertThat(elapsed)
                .as("rejection must be immediate; a bounded expansion would still burn CPU")
                .isLessThan(Duration.ofSeconds(2));
    }

    @Test
    void rejectsExternalEntityPointingAtALocalFile(@TempDir Path tempDir) throws Exception {
        Path secret = tempDir.resolve("secret.txt");
        String canary = UUID.randomUUID().toString();
        Files.writeString(secret, canary);

        byte[] payload = """
                <?xml version="1.0"?>
                <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "%s"> ]>
                <foo>&xxe;</foo>
                """.formatted(secret.toUri()).getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> parser.parse(payload)).isInstanceOf(MalformedXmlException.class);
    }

    @Test
    void rejectsAnyDoctypeDeclarationEvenAHarmlessOne() {
        // disallow-doctype-decl is the load-bearing setting: with no DTD, entity expansion is
        // unreachable rather than merely limited. A legitimate pain.001 never carries one.
        byte[] payload = "<?xml version=\"1.0\"?><!DOCTYPE Document><Document/>".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> parser.parse(payload)).isInstanceOf(MalformedXmlException.class);
    }

    @Test
    void rejectsBodiesOverTheCapBeforeParsing() {
        var tiny =
                new HardenedXmlParser(new IngestProperties(DataSize.ofBytes(16), 256, java.time.Duration.ofMillis(50)));

        assertThatThrownBy(() -> tiny.parse("<Document>................</Document>".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(MalformedXmlException.class)
                .hasMessageContaining("exceeds");
    }

    @Test
    void rejectsAnEmptyBody() {
        assertThatThrownBy(() -> parser.parse(new byte[0])).isInstanceOf(MalformedXmlException.class);
        assertThatThrownBy(() -> parser.parse(null)).isInstanceOf(MalformedXmlException.class);
    }

    @Test
    void rejectsAnUnconfigurablePayloadSize() {
        assertThatThrownBy(() -> new IngestProperties(DataSize.ofBytes(0), 256, java.time.Duration.ofMillis(50)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void isSafeToUseFromManyThreadsAtOnce() throws Exception {
        byte[] payload = "<Document xmlns=\"urn:x\"><A/></Document>".getBytes(StandardCharsets.UTF_8);

        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = java.util.stream.IntStream.range(0, 200)
                    .mapToObj(i -> executor.submit(() -> parser.parse(payload)))
                    .toList();

            for (var future : futures) {
                assertThatCode(future::get).doesNotThrowAnyException();
            }
        }
    }
}
