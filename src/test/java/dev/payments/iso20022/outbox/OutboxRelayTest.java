package dev.payments.iso20022.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.payments.iso20022.support.KafkaIntegrationTest;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.TestDatabase;
import dev.payments.iso20022.support.TestXml;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * End to end with the scheduler running: submit over HTTP, and the event turns up on Kafka with
 * nothing else prodding it.
 *
 * <p>Every test uses its own {@code MsgId}. Kafka retains records for the life of the container and
 * these tests drain from the beginning, so clearing the database between tests is not isolation -
 * the key is.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "iso20022.relay.enabled=true")
// The scheduler in a cached context outlives the class that created it and keeps draining the
// shared database underneath later tests. Marking the context dirty is what stops that, and it is
// why this is the only class in the suite with a live relay.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OutboxRelayTest extends KafkaIntegrationTest {

    private static final String TOPIC = "payments.pacs008.v1";

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private RelayProperties relayProperties;

    @Autowired
    private KafkaTemplate<String, byte[]> kafkaTemplate;

    @Autowired
    private KafkaClientWarmUp warmUp;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
    }

    @Test
    void publishesEachOutboxRowWithTheKeysAConsumerNeedsToDeduplicate() {
        String msgId = "RELAY-PUBLISH-01";
        post(Pain001Signer.sign(TestXml.fixtureWithMsgId(msgId)));

        awaitDrained(msgId);

        var published = drain(TOPIC, Duration.ofSeconds(5)).stream()
                .filter(record -> msgId.equals(record.key()))
                .toList();

        assertThat(published).hasSize(2);
        assertThat(published)
                .extracting(record -> header(record, "pmt_inf_id"))
                .containsExactlyInAnyOrder("PMT-A", "PMT-B");

        var first = published.getFirst();
        assertThat(first.key()).as("partition affinity per instruction").isEqualTo(msgId);
        assertThat(header(first, "msg_id")).isEqualTo(msgId);
        assertThat(header(first, "event_type")).isEqualTo("pacs.008.001.09");
        assertThat(header(first, "outbox_id")).isNotBlank();
        assertThat(UUID.fromString(header(first, "correlation_id")))
                .as("a trace has to follow the payment across the broker boundary")
                .isNotNull();
        assertThat(new String(first.value(), StandardCharsets.UTF_8))
                .as("the published bytes must be the stored bytes, or the outbox is not auditable")
                .contains("FIToFICstmrCdtTrf");
    }

    @Test
    void marksRowsSentWithATimestampAndNeverReclaimsThem() {
        String msgId = "RELAY-MARK-01";
        post(Pain001Signer.sign(TestXml.fixtureWithMsgId(msgId)));

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            var rows = jdbc.queryForList("SELECT status, sent_at FROM payment_outbox WHERE msg_id = ?", msgId);
            assertThat(rows).hasSize(2);
            assertThat(rows).allSatisfy(row -> {
                assertThat(row.get("status")).isEqualTo("SENT");
                assertThat(row.get("sent_at")).isNotNull();
            });
        });

        // Let several more poll cycles run. A SENT row must never be claimed again.
        await().during(Duration.ofSeconds(2))
                .atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(jdbc.queryForObject(
                                "SELECT count(*) FROM payment_outbox WHERE msg_id = ? AND status = 'SENT'",
                                Integer.class,
                                msgId))
                        .isEqualTo(2));
    }

    @Test
    void instructionStaysAcceptedAfterPublishing() {
        String msgId = "RELAY-STATUS-01";
        post(Pain001Signer.sign(TestXml.fixtureWithMsgId(msgId)));

        awaitDrained(msgId);

        assertThat(jdbc.queryForObject("SELECT status FROM payment_instruction WHERE msg_id = ?", String.class, msgId))
                .as("the terminal transition belongs to the sweeper in T012 and must not be smuggled in here")
                .isEqualTo("ACCEPTED");
    }

    @Test
    void producerIsIdempotentAndWaitsForAllReplicas() {
        Map<String, Object> config = kafkaTemplate.getProducerFactory().getConfigurationProperties();

        assertThat(config.get("acks")).isEqualTo("all");
        assertThat(String.valueOf(config.get("enable.idempotence")))
                .as("bounds the duplicate rate; the at-least-once contract still comes from the outbox")
                .isEqualTo("true");
    }

    @Test
    void warmingUpResolvesTheClusterIdThatTheFirstSendWouldOtherwiseResolveMidTransaction() {
        // The AdminClient round trip is one half of the 46-second connection hold recorded in
        // ADR 0008 - it happens inside publishBatch()'s transaction because that is simply whoever
        // sends first. Asserted on the cached value rather than on elapsed time, because a stopwatch
        // here would measure the host (T022).
        KafkaAdmin admin = kafkaTemplate.getKafkaAdmin();
        assertThat(admin)
                .as("observation is enabled, so KafkaTemplate resolves a cluster id and must have an admin to do it")
                .isNotNull();

        // Back to the state a freshly started process is in.
        admin.setClusterId(null);
        assertThat(admin.getClusterId()).isNull();

        warmUp.warmUp();

        assertThat(admin.getClusterId())
                .as("after warm-up the round trip is already paid, so the relay's first poll does not pay it")
                .isNotBlank();
    }

    @Test
    void publishTimeoutIsStrictlyBelowTheTransactionTimeout() {
        assertThat(relayProperties.publishTimeout())
                .as("a publish that can outlive its transaction starves the connection pool")
                .isLessThan(relayProperties.transactionTimeout());
    }

    /**
     * Waits for THIS instruction's rows, not for a global count.
     *
     * <p>The database is shared with every other test class in the fork, several of which create
     * pending rows and have no relay running. A global "pending = 0" would never come true and the
     * timeout would look like a relay bug.
     */
    private void awaitDrained(String msgId) {
        await().atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(jdbc.queryForObject(
                                "SELECT count(*) FROM payment_outbox WHERE msg_id = ? AND status = 'PENDING'",
                                Integer.class,
                                msgId))
                        .isZero());
    }

    private static String header(ConsumerRecord<String, byte[]> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private void post(byte[] body) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_XML);
        restTemplate.exchange(
                "http://localhost:" + port + "/v1/payments/instructions",
                HttpMethod.POST,
                new HttpEntity<>(body, headers),
                String.class);
    }
}
