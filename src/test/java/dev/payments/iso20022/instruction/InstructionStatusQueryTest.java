package dev.payments.iso20022.instruction;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.PostgresIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import dev.payments.iso20022.support.TestXml;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class InstructionStatusQueryTest extends PostgresIntegrationTest {

    private static final String PATH = "/v1/payments/instructions";
    private static final String MSG_ID = "STATUS-QUERY-01";

    /** Every party name and account identifier in the canonical fixture. None may be echoed back. */
    private static final List<String> PII_IN_THE_FIXTURE = List.of(
            "Acme Manufacturing NV",
            "Fournitures Bleues SARL",
            "Van Dijk Logistiek BV",
            "Northgate Supplies Ltd",
            "DE89370400440532013000",
            "FR1420041010050500013M02606",
            "NL91ABNA0417164300",
            "GB29NWBK60161331926819");

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
    }

    @Test
    void returnsCurrentStateAndHistoryForAnAcceptedInstruction() throws Exception {
        submit();

        var response = get(MSG_ID);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode body = json(response);
        assertThat(body.get("msgId").asText()).isEqualTo(MSG_ID);
        assertThat(body.get("status").asText()).isEqualTo("ACCEPTED");
        assertThat(body.get("nbOfTxs").asInt()).isEqualTo(3);
        assertThat(body.get("nbOfPmtInf").asInt()).isEqualTo(2);
        assertThat(body.get("receivedAt").asText()).isNotBlank();

        JsonNode history = body.get("history");
        assertThat(history).hasSize(1);
        assertThat(history.get(0).get("fromStatus").isNull()).isTrue();
        assertThat(history.get(0).get("toStatus").asText()).isEqualTo("ACCEPTED");
        assertThat(history.get(0).get("occurredAt").asText()).isNotBlank();
        assertThat(history.get(0).get("correlationId").asText()).isNotBlank();
    }

    @Test
    void historyIsOrderedOldestFirst() throws Exception {
        submit();
        // A second transition, written the way the sweeper will write it in T012.
        jdbc.update("""
                INSERT INTO payment_instruction_status_history
                    (msg_id, from_status, to_status, correlation_id, occurred_at)
                VALUES (?, 'ACCEPTED', 'PUBLISHED', gen_random_uuid(), now() + interval '1 second')
                """, MSG_ID);

        JsonNode history = json(get(MSG_ID)).get("history");

        assertThat(history).hasSize(2);
        assertThat(history.get(0).get("toStatus").asText()).isEqualTo("ACCEPTED");
        assertThat(history.get(1).get("fromStatus").asText()).isEqualTo("ACCEPTED");
        assertThat(history.get(1).get("toStatus").asText()).isEqualTo("PUBLISHED");
    }

    @Test
    void theResponseCarriesNoPayloadAndNoPersonalData() throws Exception {
        submit();

        String body = get(MSG_ID).getBody();

        assertThat(body).doesNotContain("rawPayload").doesNotContain("payload");
        for (String pii : PII_IN_THE_FIXTURE) {
            assertThat(body)
                    .as("a status response must not become a way to read back payment details: %s", pii)
                    .doesNotContain(pii);
        }
    }

    @Test
    void anUnknownMsgIdIsFourOhFour() throws Exception {
        var response = get("NO-SUCH-INSTRUCTION");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(json(response).get("type").asText())
                .isEqualTo("urn:iso20022-processor:problem:instruction-not-found");
    }

    @Test
    void aMsgIdLongerThanMax35TextIsRejectedBeforeTheDatabase() throws Exception {
        var response = get("X".repeat(36));

        assertThat(response.getStatusCode())
                .as("Max35Text is the schema's own bound; a longer value cannot match anything stored")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).get("type").asText()).isEqualTo("urn:iso20022-processor:problem:invalid-request");
    }

    @Test
    void theEndpointIsDocumented() throws Exception {
        var api = new ObjectMapper()
                .readTree(restTemplate
                        .getForEntity("http://localhost:" + port + "/v3/api-docs", String.class)
                        .getBody());

        var operation = api.get("paths").get(PATH + "/{msgId}").get("get");

        assertThat(operation).isNotNull();
        assertThat(operation.get("responses").fieldNames()).toIterable().contains("200", "400", "404");
    }

    private void submit() {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_XML);
        restTemplate.exchange(
                "http://localhost:" + port + PATH,
                HttpMethod.POST,
                new HttpEntity<>(Pain001Signer.sign(TestXml.fixtureWithMsgId(MSG_ID)), headers),
                String.class);
    }

    private ResponseEntity<String> get(String msgId) {
        return restTemplate.getForEntity("http://localhost:" + port + PATH + "/" + msgId, String.class);
    }

    private static JsonNode json(ResponseEntity<String> response) throws Exception {
        return new ObjectMapper().readTree(response.getBody());
    }
}
