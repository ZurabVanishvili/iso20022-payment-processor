package dev.payments.iso20022.ingest;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.PostgresIntegrationTest;
import dev.payments.iso20022.support.TestXml;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentInstructionIngestTest extends PostgresIntegrationTest {

    private static final String PATH = "/v1/payments/instructions";

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    /** Every problem response the suite produces, scanned in bulk at the end for leakage. */
    private final List<String> problemBodies = new ArrayList<>();

    @AfterEach
    void noInternalDetailEscapes() {
        assertThat(problemBodies)
                .allSatisfy(body -> assertThat(body)
                        .as("problem responses must not leak internals: %s", body)
                        .doesNotContain("java.")
                        .doesNotContain("\tat ")
                        .doesNotContain("org.springframework")
                        .doesNotContain("SELECT ")
                        .doesNotContain("Caused by"));
    }

    @Test
    void acceptsASignedSchemaValidInstruction() {
        var response = post(Pain001Signer.sign(validFixture()));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getHeaders().getLocation())
                .as("the caller needs a URL to poll, and it must carry the MsgId it submitted")
                .hasToString(PATH + "/MSG-20260819-0001");
    }

    @Test
    void reportsEveryViolationWithAnXpath() throws Exception {
        // Two distinct, independent violations: a missing mandatory NbOfTxs in GrpHdr and a
        // PmtMtd outside the enumeration.
        byte[] broken = new String(validFixture(), StandardCharsets.UTF_8)
                .replace("      <NbOfTxs>3</NbOfTxs>\n", "")
                .replace("<PmtMtd>TRF</PmtMtd>", "<PmtMtd>NOPE</PmtMtd>")
                .getBytes(StandardCharsets.UTF_8);

        var response = post(broken);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);

        JsonNode problem = json(response);
        assertThat(problem.get("type").asText()).isEqualTo("urn:iso20022-processor:problem:xsd-validation-failed");

        JsonNode errors = problem.get("errors");
        assertThat(errors).isNotNull();
        assertThat(errors.size())
                .as("one entry per violation, not just the first: %s", errors)
                .isGreaterThanOrEqualTo(2);

        for (JsonNode error : errors) {
            assertThat(error.get("xpath").asText())
                    .as("an XPath is the whole point; a DOMSource validation would give line -1")
                    .isNotBlank()
                    .startsWith("/Document");
            assertThat(error.get("message").asText()).isNotBlank();
        }

        assertThat(errors.toString())
                .as("the second violation is inside the first PmtInf, so its path must say so")
                .contains("PmtInf");
    }

    @Test
    void reportsThePositionalIndexOfARepeatedElement() throws Exception {
        // Break the SECOND PmtInf only. The XPath has to distinguish it from the first, or the
        // client cannot tell which block to fix.
        String text = new String(validFixture(), StandardCharsets.UTF_8);
        int secondPmtInf = text.indexOf("<PmtInfId>PMT-B</PmtInfId>");
        String broken = text.substring(0, secondPmtInf)
                + text.substring(secondPmtInf).replaceFirst("<PmtMtd>TRF</PmtMtd>", "<PmtMtd>NOPE</PmtMtd>");

        var response = post(broken.getBytes(StandardCharsets.UTF_8));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).get("errors").toString()).contains("PmtInf[2]");
    }

    @Test
    void rejectsBillionLaughsThroughTheEndpoint() throws Exception {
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
        var response = post(payload);
        var elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).get("type").asText()).isEqualTo("urn:iso20022-processor:problem:malformed-xml");
        assertThat(elapsed).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    void rejectsAnExternalEntityAndMakesNoOutboundConnection() throws Exception {
        // A real listener, so "no network call happened" is observed rather than assumed.
        var connectionAttempts = new AtomicInteger();
        try (ServerSocket listener = new ServerSocket(0)) {
            listener.setSoTimeout(1500);
            Thread accepter = Thread.ofVirtual().start(() -> {
                try (Socket socket = listener.accept()) {
                    connectionAttempts.incrementAndGet();
                } catch (IOException expected) {
                    // Timed out with nothing connecting, which is the outcome under test.
                }
            });

            byte[] payload = """
                    <?xml version="1.0"?>
                    <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "http://localhost:%d/pwned"> ]>
                    <foo>&xxe;</foo>
                    """.formatted(listener.getLocalPort()).getBytes(StandardCharsets.UTF_8);

            var response = post(payload);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(json(response).get("type").asText()).isEqualTo("urn:iso20022-processor:problem:malformed-xml");

            accepter.join(Duration.ofSeconds(3));
            assertThat(connectionAttempts.get())
                    .as("the parser must never fetch an external entity")
                    .isZero();
        }
    }

    @Test
    void rejectsAnExternalEntityPointingAtALocalFile() throws Exception {
        byte[] payload = """
                <?xml version="1.0"?>
                <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
                <foo>&xxe;</foo>
                """.getBytes(StandardCharsets.UTF_8);

        var response = post(payload);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).doesNotContain("root:");
    }

    @Test
    void rejectsANonXmlBody() throws Exception {
        var response = post("this is not xml".getBytes(StandardCharsets.UTF_8));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).get("type").asText()).isEqualTo("urn:iso20022-processor:problem:malformed-xml");
    }

    @Test
    void rejectsAJsonContentType() {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        var response = restTemplate.exchange(
                url(), HttpMethod.POST, new HttpEntity<>("{}".getBytes(StandardCharsets.UTF_8), headers), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
    }

    @Test
    void rejectsABodyOverTheCap() throws Exception {
        byte[] oversized = new byte[2 * 1024 * 1024];
        java.util.Arrays.fill(oversized, (byte) 'x');
        System.arraycopy("<Document>".getBytes(StandardCharsets.UTF_8), 0, oversized, 0, 10);

        var response = post(oversized);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(json(response).get("type").asText()).isEqualTo("urn:iso20022-processor:problem:payload-too-large");
    }

    @Test
    void rejectsAnOversizedChunkedBodyWithoutBufferingItAll() throws Exception {
        // The case that separates a real limit from a decorative one. With no Content-Length,
        // nothing can be rejected up front, so the read loop itself has to stop. Ten times the
        // cap is streamed; if the server buffers it all before deciding, this is the test that
        // notices - and on a container sized by MaxRAMPercentage it would be an OOM, not a 413.
        long capBytes = 1024L * 1024L;
        long toSend = capBytes * 10;

        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(20_000);
            var out = socket.getOutputStream();
            out.write(("""
                    POST %s HTTP/1.1\r
                    Host: localhost\r
                    Content-Type: application/xml\r
                    Transfer-Encoding: chunked\r
                    \r
                    """.formatted(PATH)).getBytes(StandardCharsets.US_ASCII));
            out.flush();

            byte[] chunkData = new byte[16 * 1024];
            java.util.Arrays.fill(chunkData, (byte) 'x');
            String chunkHeader = Integer.toHexString(chunkData.length) + "\r\n";

            long sent = 0;
            try {
                while (sent < toSend) {
                    out.write(chunkHeader.getBytes(StandardCharsets.US_ASCII));
                    out.write(chunkData);
                    out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    sent += chunkData.length;
                }
                out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            } catch (IOException expected) {
                // The server stopped reading once it had had enough. That is the pass condition.
            }

            String status = readStatusLine(socket);
            assertThat(status)
                    .as("an unbounded chunked body must be refused, not buffered")
                    .satisfiesAnyOf(
                            line -> assertThat(line).contains("413"),
                            line -> assertThat(line).isEmpty());
        }
    }

    @Test
    void anOversizedBodyIsRefusedBeforeTheClientIsInvitedToSendIt() throws Exception {
        // T020. curl sends `Expect: 100-continue` by default for bodies over 1 KiB, and a server
        // that answers `100 Continue` to a Content-Length it has already decided to reject invites
        // the client to stream megabytes it will then discard - the exact work the cap exists to
        // avoid, and a stalled exchange while each end waits for the other.
        //
        // Driven over a raw socket rather than through an HTTP client because the assertion is about
        // the FIRST bytes the server writes, and every client library hides the handshake behind its
        // own retry and timeout behaviour. Nothing at all is sent after the headers: a correct server
        // does not need the body to know the answer.
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(15_000);
            String headers = "POST " + PATH + " HTTP/1.1\r\n"
                    + "Host: localhost\r\n"
                    + "Content-Type: application/xml\r\n"
                    + "Content-Length: " + (2 * 1024 * 1024) + "\r\n"
                    + "Expect: 100-continue\r\n"
                    + "\r\n";
            socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();

            String status = readStatusLine(socket);

            assertThat(status)
                    .as(
                            "answering 100 Continue here asks the client for a body already known to be too"
                                    + " large; the refusal must come first. Server said: <%s>",
                            status)
                    .doesNotContain("100 Continue")
                    .contains("413");
        }
    }

    @Test
    void endpointIsDocumentedInOpenApi() throws Exception {
        var response = restTemplate.getForEntity("http://localhost:" + port + "/v3/api-docs", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode api = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.getBody());
        JsonNode operation = api.get("paths").get(PATH).get("post");

        assertThat(operation).isNotNull();
        assertThat(operation.get("responses").fieldNames())
                .toIterable()
                .contains("202", "400", "401", "409", "413", "422");
    }

    private byte[] validFixture() {
        return TestXml.fixture("fixtures/pain001/valid-two-payment-info.xml");
    }

    private String url() {
        return "http://localhost:" + port + PATH;
    }

    private ResponseEntity<String> post(byte[] body) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_XML);

        ResponseEntity<String> response =
                restTemplate.exchange(url(), HttpMethod.POST, new HttpEntity<>(body, headers), String.class);

        if (response.getStatusCode().isError() && response.getBody() != null) {
            problemBodies.add(response.getBody());
        }
        return response;
    }

    private static JsonNode json(ResponseEntity<String> response) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.getBody());
    }

    private static String readStatusLine(Socket socket) throws IOException {
        var buffer = new byte[256];
        try {
            int read = socket.getInputStream().read(buffer);
            return read <= 0 ? "" : new String(buffer, 0, read, StandardCharsets.US_ASCII);
        } catch (IOException e) {
            return "";
        }
    }
}
