package dev.payments.iso20022.scenario;

import static io.restassured.RestAssured.given;
import static io.restassured.config.EncoderConfig.encoderConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.payments.iso20022.support.KafkaIntegrationTest;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.TestDatabase;
import dev.payments.iso20022.support.TestXml;
import io.restassured.config.RestAssuredConfig;
import java.time.Duration;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * Failure mode: the broker is unavailable while instructions keep arriving.
 *
 * <p>The broker container is <em>paused</em> - its process frozen, its port still mapped - which is
 * what an unreachable or hung broker looks like to a producer: requests go out and nothing comes back.
 * Stopping it instead would give it a new mapped port on restart, and that would test the bootstrap
 * address rather than the outbox.
 *
 * <p>The contract: ingest keeps answering {@code 202} because it never touches Kafka; the outbox keeps
 * retrying with backoff for as long as the outage lasts; nothing is dead-lettered for it, because a
 * dead broker is not a poison message; and once the broker is back every event is published. The
 * retry budget is shrunk here (three attempts, sub-second backoff, two-second delivery timeout) so the
 * outage outlasts it in seconds rather than minutes. With the shipped settings the same thing happens
 * after roughly a minute of outage - see {@code docs/audit.md}, defect D1.
 *
 * <p>Delivery after recovery is at-least-once, as everywhere else in this system: a request that was
 * already in the frozen broker's socket buffer when it was paused can still be appended when it
 * resumes, after the producer has given up on it. So this asserts that every {@code PmtInf} arrived,
 * not that each arrived exactly once.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(
        properties = {
            "iso20022.relay.enabled=true",
            "iso20022.sweeper.enabled=true",
            "iso20022.relay.max-attempts=" + BrokerOutageRecoveryTest.MAX_ATTEMPTS,
            "iso20022.relay.backoff-base=PT0.2S",
            "iso20022.relay.backoff-cap=PT1S",
            "iso20022.relay.publish-timeout=PT3S",
            "spring.kafka.producer.properties.request.timeout.ms=1000",
            "spring.kafka.producer.properties.delivery.timeout.ms=2000",
            "spring.kafka.producer.properties.max.block.ms=2000"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class BrokerOutageRecoveryTest extends KafkaIntegrationTest {

    static final int MAX_ATTEMPTS = 3;

    private static final String PATH = "/v1/payments/instructions";
    private static final String TOPIC = "payments.pacs008.v1";

    private static final RestAssuredConfig RAW_XML = RestAssuredConfig.config()
            .encoderConfig(encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false));

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
    }

    @AfterEach
    void brokerIsAlwaysResumed() {
        // The broker is shared with every other test class in this JVM.
        resumeBroker();
    }

    @Test
    void instructionsAcceptedDuringABrokerOutageArePublishedOnceTheBrokerRecovers() {
        // The broker fails while the service is running, not before it ever reached it: one instruction
        // is published first, so the producer holds metadata and a cluster id. (A broker that is down
        // before the client has ever connected is the first-poll case ADR 0008 measures separately.)
        submit("SCN-BROKER-WARM-01");
        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(jdbc.queryForObject(
                                "SELECT count(*) FROM payment_outbox WHERE msg_id = ? AND status = 'SENT'",
                                Integer.class,
                                "SCN-BROKER-WARM-01"))
                        .isEqualTo(2));

        String msgId = "SCN-BROKER-DOWN-01";
        pauseBroker();

        submit(msgId);

        assertThat(jdbc.queryForObject("SELECT status FROM payment_instruction WHERE msg_id = ?", String.class, msgId))
                .as("ingest does not depend on the broker: the instruction is committed")
                .isEqualTo("ACCEPTED");

        // Let the outage outlast the poison-message budget: every row fails more times than
        // max-attempts allows. If a broker outage were treated as a bad message, the rows would have
        // been dead-lettered by now and this wait would end on that instead.
        await().atMost(Duration.ofSeconds(90))
                .pollInterval(Duration.ofMillis(250))
                .until(() -> deadLettered(msgId) > 0 || fewestAttempts(msgId) > MAX_ATTEMPTS);

        assertThat(deadLettered(msgId))
                .as("a broker outage is not a poison message; nothing may be dead-lettered for it")
                .isZero();
        assertThat(jdbc.queryForList("SELECT status FROM payment_outbox WHERE msg_id = ?", String.class, msgId))
                .as("both events are still waiting in the outbox, retrying")
                .containsExactly("PENDING", "PENDING");

        resumeBroker();

        await().atMost(Duration.ofSeconds(60))
                .untilAsserted(() -> assertThat(jdbc.queryForObject(
                                "SELECT count(*) FROM payment_outbox WHERE msg_id = ? AND status = 'SENT'",
                                Integer.class,
                                msgId))
                        .isEqualTo(2));
        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(jdbc.queryForObject(
                                "SELECT status FROM payment_instruction WHERE msg_id = ?", String.class, msgId))
                        .as("the sweeper sees every event delivered")
                        .isEqualTo("PUBLISHED"));

        List<ConsumerRecord<String, byte[]>> published = drain(TOPIC, Duration.ofSeconds(5)).stream()
                .filter(record -> msgId.equals(record.key()))
                .toList();
        assertThat(published)
                .extracting(record -> header(record, "pmt_inf_id"))
                .as("every PmtInf reached the broker after it recovered (at-least-once)")
                .contains("PMT-A", "PMT-B")
                .containsOnly("PMT-A", "PMT-B");
    }

    private void submit(String msgId) {
        given().config(RAW_XML)
                .port(port)
                .contentType("application/xml")
                .body(Pain001Signer.sign(TestXml.fixtureWithMsgId(msgId)))
                .when()
                .post(PATH)
                .then()
                .statusCode(202);
    }

    private int deadLettered(String msgId) {
        return jdbc.queryForObject("SELECT count(*) FROM payment_dead_letter WHERE msg_id = ?", Integer.class, msgId);
    }

    private int fewestAttempts(String msgId) {
        Integer fewest =
                jdbc.queryForObject("SELECT min(attempts) FROM payment_outbox WHERE msg_id = ?", Integer.class, msgId);
        return fewest == null ? 0 : fewest;
    }
}
