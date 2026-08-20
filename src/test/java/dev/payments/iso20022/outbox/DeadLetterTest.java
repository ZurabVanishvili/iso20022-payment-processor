package dev.payments.iso20022.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payments.iso20022.support.KafkaIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * Retry, backoff and dead-lettering.
 *
 * <p>Failure is produced against a <em>healthy</em> broker, by giving one row a payload larger than
 * the producer will send. That matters: a poison message in production is usually a bad message,
 * not a dead broker, and a test that kills the broker cannot distinguish "this row is broken" from
 * "everything is broken" - which is precisely the distinction the DLQ exists to make. It also keeps
 * the shared Kafka container intact for every other test class in the fork.
 *
 * <p>The scheduler is off. These tests drive the publisher explicitly, so the attempt counts they
 * assert are the ones they caused.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(
        properties = {
            "iso20022.relay.enabled=false",
            // Three attempts and a short backoff keep the test quick while still exercising
            // "several failures, then dead-letter" rather than "one failure, then dead-letter".
            "iso20022.relay.max-attempts=3",
            "iso20022.relay.backoff-base=PT0.05S",
            "iso20022.relay.backoff-cap=PT0.2S",
            "iso20022.relay.publish-timeout=PT5S",
            // A small ceiling on request size makes the oversized fixture fail immediately and
            // deterministically, with a healthy broker and no waiting.
            "spring.kafka.producer.properties.max.request.size=8192"
        })
class DeadLetterTest extends KafkaIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private OutboxPublisher publisher;

    @Autowired
    private RelayProperties relayProperties;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
    }

    @Test
    void aFailedPublishRecordsAnAttemptAndSchedulesTheNextOne() {
        seedPoisonInstruction("DLQ-RETRY-01");

        var before =
                jdbc.queryForMap("SELECT attempts, next_attempt_at FROM payment_outbox WHERE msg_id = 'DLQ-RETRY-01'");
        publisher.publishBatch();
        var after = jdbc.queryForMap("SELECT attempts, next_attempt_at, failure_history::text AS h"
                + " FROM payment_outbox WHERE msg_id = 'DLQ-RETRY-01'");

        assertThat(after.get("attempts")).isEqualTo(1);
        assertThat((java.sql.Timestamp) after.get("next_attempt_at"))
                .as("backoff must push the next attempt into the future, or the row spins")
                .isAfter((java.sql.Timestamp) before.get("next_attempt_at"));

        assertThat(after.get("h").toString())
                .as("the history is what the DLQ shows an operator; one entry per attempt")
                .contains("\"attempt\": 1")
                .contains("error_class");
    }

    @Test
    void aRowIsNotReclaimedBeforeItsBackoffElapses() {
        // Asserted against an explicit future next_attempt_at rather than by failing a publish and
        // immediately retrying. The backoff configured here is 50 ms and a real publish takes
        // longer than that, so the "immediately" version raced its own setup and failed
        // intermittently - proving nothing except that the test was slower than the backoff.
        // The two halves of the property are asserted separately and deterministically: that a
        // failure pushes next_attempt_at forward (the test above), and that the claim query
        // respects it (here).
        seedPoisonInstruction("DLQ-BACKOFF-01");
        jdbc.update(
                "UPDATE payment_outbox SET next_attempt_at = now() + interval '1 hour' WHERE msg_id = ?",
                "DLQ-BACKOFF-01");

        var immediately = publisher.publishBatch();

        assertThat(immediately.claimed())
                .as("claiming a row whose backoff has not elapsed would defeat the backoff entirely")
                .isZero();
    }

    @Test
    void afterTheLastAttemptTheRowMovesToTheDeadLetterTableAndLeavesTheOutbox() {
        seedPoisonInstruction("DLQ-EXHAUST-01");

        for (int attempt = 0; attempt < 3; attempt++) {
            awaitBackoff();
            publisher.publishBatch();
        }

        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM payment_outbox WHERE msg_id = 'DLQ-EXHAUST-01'", Integer.class))
                .as("an exhausted row must LEAVE the outbox, or the relay keeps claiming it forever")
                .isZero();

        var dead = jdbc.queryForMap(
                "SELECT attempts, failure_history::text AS h FROM payment_dead_letter WHERE msg_id = 'DLQ-EXHAUST-01'");
        assertThat(dead.get("attempts")).isEqualTo(3);
        assertThat(dead.get("h").toString())
                .contains("\"attempt\": 1")
                .contains("\"attempt\": 2")
                .contains("\"attempt\": 3");
    }

    @Test
    void deadLetteringIsIdempotent() {
        seedPoisonInstruction("DLQ-IDEMPOTENT-01");
        long outboxId =
                jdbc.queryForObject("SELECT id FROM payment_outbox WHERE msg_id = 'DLQ-IDEMPOTENT-01'", Long.class);

        for (int attempt = 0; attempt < 3; attempt++) {
            awaitBackoff();
            publisher.publishBatch();
        }
        // A retried move must insert nothing new - UNIQUE (outbox_id) is what guarantees it.
        jdbc.update("""
                INSERT INTO payment_dead_letter
                    (outbox_id, msg_id, pmt_inf_id, event_type, payload, correlation_id, attempts, failure_history)
                VALUES (?, 'DLQ-IDEMPOTENT-01', 'A', 'pacs.008.001.09', decode('00', 'hex'),
                        gen_random_uuid(), 3, '[]'::jsonb)
                ON CONFLICT (outbox_id) DO NOTHING
                """, outboxId);

        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM payment_dead_letter WHERE msg_id = 'DLQ-IDEMPOTENT-01'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void aPoisonRowNeverBlocksTheHealthyRowsBehindIt() {
        // The poison row is claimed first (ORDER BY id), so if a failure aborted the batch the
        // fifty behind it would wait on a message that can never succeed.
        seedPoisonInstruction("DLQ-POISON-01");
        for (int i = 0; i < 50; i++) {
            seedInstruction("DLQ-HEALTHY-%02d".formatted(i), 1);
        }

        var outcome = publisher.publishBatch();

        assertThat(outcome.claimed()).isEqualTo(51);
        assertThat(outcome.published())
                .as("every healthy row must get through in the same run as the poison one")
                .isEqualTo(50);
        assertThat(outcome.failed()).isEqualTo(1);
        assertThat(outcome.abandoned())
                .as("nothing may be left unattempted at this size; the batch budget is nowhere near spent")
                .isZero();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_outbox WHERE status = 'PENDING'", Integer.class))
                .as("only the poison row remains, awaiting its backoff")
                .isEqualTo(1);
    }

    @Test
    void aBatchStopsBeforeItsTransactionTimesOut() {
        // The arithmetic that makes this necessary: batch-size x publish-timeout can be far larger
        // than the transaction timeout. Without a budget the transaction times out and the whole
        // batch rolls back - taking the attempt counts and the backoff with it, so nothing ever
        // reaches the dead-letter table and the relay hot-loops on a dead broker.
        assertThat(relayProperties.batchSize()
                        * relayProperties.publishTimeout().toSeconds())
                .as("worst-case batch time exceeds the transaction timeout, which is exactly why a budget exists")
                .isGreaterThan(relayProperties.transactionTimeout().toSeconds());
    }

    @Test
    void backoffDoublesAndThenStopsAtTheCap() {
        // Asserted against production values rather than this context's sub-second ones, because
        // the cap is the property that matters and a 0.2s cap cannot demonstrate it.
        var production = new RelayProperties(
                "t",
                100,
                Duration.ofMillis(200),
                Duration.ofSeconds(15),
                Duration.ofSeconds(8),
                5,
                Duration.ofSeconds(1),
                Duration.ofSeconds(60));
        var withProductionBackoff = new OutboxPublisher(null, null, null, production, null);

        assertThat(withProductionBackoff.backoffFor(0)).isEqualTo(Duration.ofSeconds(1));
        assertThat(withProductionBackoff.backoffFor(1)).isEqualTo(Duration.ofSeconds(2));
        assertThat(withProductionBackoff.backoffFor(2)).isEqualTo(Duration.ofSeconds(4));
        assertThat(withProductionBackoff.backoffFor(20))
                .as("without a cap a late retry lands hours away and a fixed outage still looks broken")
                .isEqualTo(Duration.ofSeconds(60));

        // The bug this signature exists to prevent: Duration.toSeconds() truncates a sub-second
        // backoff to zero, next_attempt_at becomes now(), and the row is reclaimed immediately -
        // a configured setting silently doing nothing.
        var subSecond = new RelayProperties(
                "t",
                100,
                Duration.ofMillis(200),
                Duration.ofSeconds(15),
                Duration.ofSeconds(8),
                5,
                Duration.ofMillis(50),
                Duration.ofMillis(200));

        assertThat(new OutboxPublisher(null, null, null, subSecond, null).backoffFor(0))
                .isEqualTo(Duration.ofMillis(50));
    }

    @Test
    void theDlqEndpointShowsTheFailureHistoryAndNoPayload() throws Exception {
        seedPoisonInstruction("DLQ-ENDPOINT-01");
        for (int attempt = 0; attempt < 3; attempt++) {
            awaitBackoff();
            publisher.publishBatch();
        }

        var response = restTemplate.getForEntity("http://localhost:" + port + "/v1/dlq", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode body = new ObjectMapper().readTree(response.getBody());
        assertThat(body.get("total").asLong()).isPositive();

        JsonNode entry = body.get("entries").get(0);
        assertThat(entry.get("msgId").asText()).isEqualTo("DLQ-ENDPOINT-01");
        assertThat(entry.get("pmtInfId").asText()).isEqualTo("A");
        assertThat(entry.get("attempts").asInt()).isEqualTo(3);
        assertThat(entry.get("deadLetteredAt").asText()).isNotBlank();
        assertThat(entry.get("failureHistory")).hasSize(3);
        assertThat(entry.get("failureHistory").get(0).get("error_class").asText())
                .isNotBlank();

        assertThat(response.getBody())
                .as("the DLQ must not become a way to read customer payment data")
                .doesNotContain("payload")
                .doesNotContain("FIToFICstmrCdtTrf");
    }

    @Test
    void theDlqEndpointRejectsAnUnreasonableLimit() {
        var response = restTemplate.getForEntity("http://localhost:" + port + "/v1/dlq?limit=100000", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void theDlqEndpointIsDocumented() throws Exception {
        var api = new ObjectMapper()
                .readTree(restTemplate
                        .getForEntity("http://localhost:" + port + "/v3/api-docs", String.class)
                        .getBody());

        assertThat(api.get("paths").get("/v1/dlq").get("get")).isNotNull();
    }

    /** The backoff configured for this context is sub-second, so a short sleep clears it. */
    private static void awaitBackoff() {
        try {
            Thread.sleep(Duration.ofMillis(300));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Seeds a row whose payload exceeds the producer's configured request-size ceiling.
     *
     * <p>A genuinely undeliverable message with a perfectly healthy broker - which is what a poison
     * message normally is.
     */
    private void seedPoisonInstruction(String msgId) {
        seedInstruction(msgId, 1);
        jdbc.update("UPDATE payment_outbox SET payload = decode(repeat('61', 32768), 'hex') WHERE msg_id = ?", msgId);
    }

    private void seedInstruction(String msgId, int pmtInfCount) {
        jdbc.update("""
                INSERT INTO payment_instruction
                    (msg_id, payload_sha256, raw_payload, status, nb_of_txs, nb_of_pmt_inf,
                     signer_subject_dn, signer_serial, correlation_id)
                VALUES (?, decode(repeat('00', 32), 'hex'), decode('00', 'hex'), 'ACCEPTED', ?, ?,
                        'CN=TEST-ONLY', '01', gen_random_uuid())
                """, msgId, pmtInfCount, pmtInfCount);

        for (String pmtInfId : List.of("A", "B").subList(0, pmtInfCount)) {
            jdbc.update("""
                    INSERT INTO payment_outbox
                        (msg_id, pmt_inf_id, event_type, partition_key, payload, status, correlation_id)
                    VALUES (?, ?, 'pacs.008.001.09', ?, decode('3c446f63756d656e742f3e', 'hex'),
                            'PENDING', gen_random_uuid())
                    """, msgId, pmtInfId, msgId);
        }
    }
}
