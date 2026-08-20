package dev.payments.iso20022.instruction;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payments.iso20022.support.Concurrently;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.PostgresIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import dev.payments.iso20022.support.TestXml;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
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
class IdempotentPersistenceTest extends PostgresIntegrationTest {

    private static final String PATH = "/v1/payments/instructions";
    private static final String MSG_ID = "MSG-20260819-0001";

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clearInstructions() {
        TestDatabase.clear(jdbc);
    }

    @Test
    void firstSubmissionCreatesExactlyOneRowAndOneHistoryEntry() {
        byte[] signed = Pain001Signer.sign(fixture());

        var response = post(signed);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getHeaders().getLocation()).hasToString(PATH + "/" + MSG_ID);

        assertThat(count("payment_instruction")).isEqualTo(1);
        assertThat(count("payment_instruction_status_history")).isEqualTo(1);

        var history = jdbc.queryForMap(
                "SELECT from_status, to_status FROM payment_instruction_status_history WHERE msg_id = ?", MSG_ID);
        assertThat(history.get("from_status")).isNull();
        assertThat(history.get("to_status")).isEqualTo("ACCEPTED");

        assertThat(jdbc.queryForObject(
                        "SELECT nb_of_pmt_inf FROM payment_instruction WHERE msg_id = ?", Integer.class, MSG_ID))
                .as("the sweeper compares against this; a wrong value makes terminal status undecidable")
                .isEqualTo(2);
        assertThat(jdbc.queryForObject(
                        "SELECT nb_of_txs FROM payment_instruction WHERE msg_id = ?", Integer.class, MSG_ID))
                .isEqualTo(3);
    }

    @Test
    void identicalResubmissionReplaysWithoutWritingAnything() {
        byte[] signed = Pain001Signer.sign(fixture());

        var first = post(signed);
        var second = post(signed);

        assertThat(second.getStatusCode())
                .as("a client retrying after a timeout must converge, not be punished")
                .isEqualTo(HttpStatus.ACCEPTED);
        assertThat(second.getHeaders().getLocation())
                .isEqualTo(first.getHeaders().getLocation());

        assertThat(count("payment_instruction")).isEqualTo(1);
        assertThat(count("payment_instruction_status_history"))
                .as("a replay must not append a second ACCEPTED transition")
                .isEqualTo(1);
    }

    @Test
    void differentPayloadUnderTheSameMsgIdIsRejectedLoudly() throws Exception {
        byte[] first = Pain001Signer.sign(fixture());
        post(first);

        // Same MsgId, different content: change an amount, then re-sign so the signature is valid
        // and the ONLY thing wrong is the reference reuse.
        String altered = new String(fixture(), StandardCharsets.UTF_8).replace("750.00", "751.00");
        byte[] second = Pain001Signer.sign(altered.getBytes(StandardCharsets.UTF_8));

        var response = post(second);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        JsonNode problem = new ObjectMapper().readTree(response.getBody());
        assertThat(problem.get("type").asText())
                .isEqualTo("urn:iso20022-processor:problem:duplicate-message-id-payload-mismatch");
        assertThat(problem.get("msgId").asText()).isEqualTo(MSG_ID);
        assertThat(problem.get("storedPayloadSha256").asText()).isEqualTo(sha256Hex(first));
        assertThat(problem.get("submittedPayloadSha256").asText())
                .as("both digests, so the client can diff its own payloads without a support ticket")
                .isEqualTo(sha256Hex(second));

        assertThat(count("payment_instruction")).isEqualTo(1);
        assertThat(count("payment_instruction_status_history")).isEqualTo(1);
    }

    @Test
    void storesTheDigestOfTheRawRequestBytes() throws Exception {
        byte[] signed = Pain001Signer.sign(fixture());
        post(signed);

        byte[] stored = jdbc.queryForObject(
                "SELECT payload_sha256 FROM payment_instruction WHERE msg_id = ?", byte[].class, MSG_ID);

        assertThat(HexFormat.of().formatHex(stored))
                .as("digest is over the bytes as received, before any parse - ADR 0002")
                .isEqualTo(sha256Hex(signed));
    }

    @Test
    void twentyConcurrentIdenticalSubmissionsProduceOneRow() {
        byte[] signed = Pain001Signer.sign(fixture());

        var statuses = Concurrently.run(20, i -> post(signed).getStatusCode());

        assertThat(statuses)
                .as("ON CONFLICT DO NOTHING resolves the race; no caller sees an error")
                .containsOnly(HttpStatus.ACCEPTED);

        assertThat(count("payment_instruction")).isEqualTo(1);
        assertThat(count("payment_instruction_status_history"))
                .as("exactly one ACCEPTED transition, however many requests raced")
                .isEqualTo(1);
    }

    @Test
    void timestampsComeFromTheDatabaseNotTheApplicationClock() {
        post(Pain001Signer.sign(fixture()));

        var receivedAt = jdbc.queryForObject(
                "SELECT received_at FROM payment_instruction WHERE msg_id = ?", java.sql.Timestamp.class, MSG_ID);
        var databaseNow = jdbc.queryForObject("SELECT now()", java.sql.Timestamp.class);

        // If received_at came from the JVM it would drift from the database clock on any skewed
        // host. Every instance sharing one clock is the whole answer to clock skew.
        assertThat(Math.abs(databaseNow.getTime() - receivedAt.getTime()))
                .as("received_at must be database time")
                .isLessThan(60_000);
    }

    @Test
    void unknownStatusCannotBeWritten() {
        post(Pain001Signer.sign(fixture()));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> jdbc.update("UPDATE payment_instruction SET status = 'MADE_UP' WHERE msg_id = ?", MSG_ID))
                .as("the database, not just a Java enum, must reject an unknown state")
                .hasMessageContaining("ck_payment_instruction_status");
    }

    private byte[] fixture() {
        return TestXml.fixture("fixtures/pain001/valid-two-payment-info.xml");
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private static String sha256Hex(byte[] payload) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
    }

    private ResponseEntity<String> post(byte[] body) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_XML);
        return restTemplate.exchange(
                "http://localhost:" + port + PATH, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }
}
