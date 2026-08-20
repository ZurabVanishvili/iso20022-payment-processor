package dev.payments.iso20022.instruction;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payments.iso20022.support.Concurrently;
import dev.payments.iso20022.support.PostgresIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The terminal-status sweeper.
 *
 * <p>Rows are seeded directly rather than driven through the relay, because the interesting states -
 * "one sent and one dead-lettered", "one sent and one still pending" - are exactly the ones that are
 * awkward to produce on demand and trivial to write down.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class InstructionStatusSweeperTest extends PostgresIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private InstructionStatusSweeper sweeper;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
    }

    @Test
    void everyEventPublishedMeansPublished() {
        seed("SWEEP-ALL-SENT", 2);
        outboxRow("SWEEP-ALL-SENT", "A", "SENT");
        outboxRow("SWEEP-ALL-SENT", "B", "SENT");

        assertThat(sweeper.sweep()).isEqualTo(1);

        assertThat(statusOf("SWEEP-ALL-SENT")).isEqualTo("PUBLISHED");
        assertThat(historyOf("SWEEP-ALL-SENT"))
                .containsExactly(List.of("null", "ACCEPTED"), List.of("ACCEPTED", "PUBLISHED"));
    }

    @Test
    void oneSentAndOneDeadLetteredIsPartiallyDeadLettered() {
        // THE regression test for this slice. Dead-lettering deletes the outbox row, so a
        // predicate of "no non-SENT rows remain" is satisfied here and would report PUBLISHED -
        // telling a customer their payment went out when half of it did not.
        seed("SWEEP-PARTIAL", 2);
        outboxRow("SWEEP-PARTIAL", "A", "SENT");
        deadLetterRow("SWEEP-PARTIAL", "B");

        assertThat(sweeper.sweep()).isEqualTo(1);

        assertThat(statusOf("SWEEP-PARTIAL"))
                .as("a partially dead-lettered instruction must never be reported PUBLISHED")
                .isEqualTo("PARTIALLY_DEAD_LETTERED");
        assertThat(jdbc.queryForObject(
                        "SELECT detail FROM payment_instruction_status_history"
                                + " WHERE msg_id = 'SWEEP-PARTIAL' AND to_status = 'PARTIALLY_DEAD_LETTERED'",
                        String.class))
                .contains("1 of 2");
    }

    @Test
    void everyEventDeadLetteredIsDeadLettered() {
        seed("SWEEP-ALL-DEAD", 2);
        deadLetterRow("SWEEP-ALL-DEAD", "A");
        deadLetterRow("SWEEP-ALL-DEAD", "B");

        assertThat(sweeper.sweep()).isEqualTo(1);

        assertThat(statusOf("SWEEP-ALL-DEAD")).isEqualTo("DEAD_LETTERED");
    }

    @Test
    void anInstructionStillInFlightIsLeftAlone() {
        seed("SWEEP-IN-FLIGHT", 2);
        outboxRow("SWEEP-IN-FLIGHT", "A", "SENT");
        outboxRow("SWEEP-IN-FLIGHT", "B", "PENDING");

        assertThat(sweeper.sweep()).isZero();

        assertThat(statusOf("SWEEP-IN-FLIGHT")).isEqualTo("ACCEPTED");
        assertThat(historyOf("SWEEP-IN-FLIGHT")).hasSize(1);
    }

    @Test
    void reRunningTheSweepChangesNothingAndAppendsNoHistory() {
        seed("SWEEP-IDEMPOTENT", 1);
        outboxRow("SWEEP-IDEMPOTENT", "A", "SENT");

        assertThat(sweeper.sweep()).isEqualTo(1);
        assertThat(sweeper.sweep()).isZero();
        assertThat(sweeper.sweep()).isZero();

        assertThat(historyOf("SWEEP-IDEMPOTENT"))
                .as("the guarded UPDATE is what makes this idempotent without a unique constraint")
                .hasSize(2);
    }

    @Test
    void twoSweepersRacingProduceExactlyOneTransition() {
        // Both see the same committed outcomes. SKIP LOCKED plus the guarded UPDATE means the loser
        // changes zero rows and therefore appends no history.
        for (int i = 0; i < 20; i++) {
            String msgId = "SWEEP-RACE-%02d".formatted(i);
            seed(msgId, 1);
            outboxRow(msgId, "A", "SENT");
        }

        List<Integer> transitioned = Concurrently.run(2, i -> sweeper.sweep());

        assertThat(transitioned.stream().mapToInt(Integer::intValue).sum()).isEqualTo(20);
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM payment_instruction_status_history WHERE to_status = 'PUBLISHED'",
                        Integer.class))
                .as("exactly one PUBLISHED transition per instruction, however many sweepers ran")
                .isEqualTo(20);
    }

    @Test
    void theTerminalStatusIsVisibleOnTheStatusEndpoint() throws Exception {
        seed("SWEEP-VISIBLE", 1);
        outboxRow("SWEEP-VISIBLE", "A", "SENT");
        sweeper.sweep();

        JsonNode body = new ObjectMapper()
                .readTree(restTemplate
                        .getForEntity(
                                "http://localhost:" + port + "/v1/payments/instructions/SWEEP-VISIBLE", String.class)
                        .getBody());

        assertThat(body.get("status").asText()).isEqualTo("PUBLISHED");
        assertThat(body.get("history")).hasSize(2);
        assertThat(body.get("history").get(1).get("toStatus").asText()).isEqualTo("PUBLISHED");
    }

    @Test
    void theSweepDoesNotUseANotExistsPredicateOverOutboxStatus() throws Exception {
        // Asserting the absence of an implementation, because the wrong one passes every
        // happy-path test and only fails once a message dead-letters in production.
        String source = Files.readString(
                Path.of("src/main/java/dev/payments/iso20022/instruction/PaymentInstructionRepository.java"));

        assertThat(source)
                .as("terminal status must be counted against nb_of_pmt_inf, not inferred from outbox emptiness")
                .doesNotContain("NOT EXISTS");
    }

    private String statusOf(String msgId) {
        return jdbc.queryForObject("SELECT status FROM payment_instruction WHERE msg_id = ?", String.class, msgId);
    }

    private List<List<String>> historyOf(String msgId) {
        return jdbc.query(
                "SELECT from_status, to_status FROM payment_instruction_status_history"
                        + " WHERE msg_id = ? ORDER BY occurred_at, id",
                (rs, row) ->
                        List.of(String.valueOf(rs.getString("from_status")), String.valueOf(rs.getString("to_status"))),
                msgId);
    }

    private void seed(String msgId, int nbOfPmtInf) {
        jdbc.update("""
                INSERT INTO payment_instruction
                    (msg_id, payload_sha256, raw_payload, status, nb_of_txs, nb_of_pmt_inf,
                     signer_subject_dn, signer_serial, correlation_id)
                VALUES (?, decode(repeat('00', 32), 'hex'), decode('00', 'hex'), 'ACCEPTED', ?, ?,
                        'CN=TEST-ONLY', '01', gen_random_uuid())
                """, msgId, nbOfPmtInf, nbOfPmtInf);
        jdbc.update("""
                INSERT INTO payment_instruction_status_history (msg_id, from_status, to_status, correlation_id)
                VALUES (?, NULL, 'ACCEPTED', gen_random_uuid())
                """, msgId);
    }

    private void outboxRow(String msgId, String pmtInfId, String status) {
        jdbc.update("""
                INSERT INTO payment_outbox
                    (msg_id, pmt_inf_id, event_type, partition_key, payload, status, correlation_id, sent_at)
                VALUES (?, ?, 'pacs.008.001.09', ?, decode('00', 'hex'), ?, gen_random_uuid(),
                        CASE WHEN ? = 'SENT' THEN now() ELSE NULL END)
                """, msgId, pmtInfId, msgId, status, status);
    }

    /** Mirrors what the publisher does: the dead-letter row exists and the outbox row does NOT. */
    private void deadLetterRow(String msgId, String pmtInfId) {
        jdbc.update("""
                INSERT INTO payment_dead_letter
                    (outbox_id, msg_id, pmt_inf_id, event_type, payload, correlation_id, attempts, failure_history)
                VALUES (nextval('payment_outbox_id_seq'), ?, ?, 'pacs.008.001.09', decode('00', 'hex'),
                        gen_random_uuid(), 5, '[]'::jsonb)
                """, msgId, pmtInfId);
    }
}
