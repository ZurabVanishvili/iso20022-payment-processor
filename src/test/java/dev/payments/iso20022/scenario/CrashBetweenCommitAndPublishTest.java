package dev.payments.iso20022.scenario;

import static io.restassured.RestAssured.given;
import static io.restassured.config.EncoderConfig.encoderConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.payments.iso20022.PaymentProcessorApplication;
import dev.payments.iso20022.support.KafkaIntegrationTest;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.TestDatabase;
import dev.payments.iso20022.support.TestXml;
import io.restassured.config.RestAssuredConfig;
import java.time.Duration;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Failure mode: the process dies after the ingest transaction commits and before the relay publishes.
 *
 * <p>Two processes, as in production. The first is this test's own application context, whose relay
 * is off: it accepts the instruction, commits it, and never publishes - exactly the state a process
 * killed in that window leaves behind, because everything it had done was already committed and
 * everything it had not done was never started. The second is a <em>separate</em> application
 * context, started afterwards against the same database and broker: the restart. It must find the
 * committed outbox rows, publish each one, and publish it once.
 *
 * <p><strong>What this proves, and what it does not.</strong> In this window the guarantee is no loss
 * and no duplicate, because nothing reached the broker before the crash. The neighbouring window -
 * after the broker acknowledged and before the {@code SENT} mark committed - is different: there the
 * event is published twice, by design, and consumers deduplicate on {@code (msg_id, pmt_inf_id)}.
 * That window is proved by {@code outbox.CrashBetweenPublishAndMarkTest}; a real {@code SIGKILL} of
 * the container under load is proved by {@code durability.DockerKillDurabilityIT}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CrashBetweenCommitAndPublishTest extends KafkaIntegrationTest {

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

    @Test
    void anInstructionCommittedBeforeTheCrashIsPublishedExactlyOnceByTheRestartedProcess() {
        String msgId = "SCN-CRASH-COMMIT-01";

        // Process one: accept and commit. Its relay never runs, so nothing is published.
        given().config(RAW_XML)
                .port(port)
                .contentType("application/xml")
                .body(Pain001Signer.sign(TestXml.fixtureWithMsgId(msgId)))
                .when()
                .post(PATH)
                .then()
                .statusCode(202);

        assertThat(jdbc.queryForList(
                        "SELECT status FROM payment_outbox WHERE msg_id = ? AND attempts = 0", String.class, msgId))
                .as("committed and waiting: the crash cannot take back what was already committed")
                .containsExactly("PENDING", "PENDING");
        assertThat(publishedFor(msgId, Duration.ofSeconds(3)))
                .as("and nothing reached the broker before the crash")
                .isEmpty();

        // Process two: a fresh application against the same database and broker.
        try (ConfigurableApplicationContext restarted = startRestartedProcess()) {
            await().atMost(Duration.ofSeconds(30))
                    .untilAsserted(() -> assertThat(sentCount(msgId)).isEqualTo(2));

            // Several more relay polls: a SENT row must never be claimed and published again.
            await().during(Duration.ofSeconds(2))
                    .atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(sentCount(msgId)).isEqualTo(2));
        }

        assertThat(publishedFor(msgId, Duration.ofSeconds(5)))
                .extracting(record -> header(record, "pmt_inf_id"))
                .as("no loss and no duplicate: exactly one record per PmtInf")
                .containsExactlyInAnyOrder("PMT-A", "PMT-B");
    }

    /**
     * Command-line arguments rather than default properties: those have the lowest precedence, and the
     * test {@code application.properties} switches the relay off.
     */
    private static ConfigurableApplicationContext startRestartedProcess() {
        return new SpringApplicationBuilder(PaymentProcessorApplication.class)
                .run(
                        "--server.port=0",
                        "--spring.datasource.url=" + jdbcUrl(),
                        "--spring.datasource.username=payments",
                        "--spring.datasource.password=payments",
                        "--spring.datasource.hikari.maximum-pool-size=5",
                        "--spring.kafka.bootstrap-servers=" + kafkaBootstrapServers(),
                        "--iso20022.signature.trust-anchors-pem=classpath:pki/trust-anchors.pem",
                        "--iso20022.pacs008.instructing-agent-bic=TESTBICXXXX",
                        "--iso20022.relay.enabled=true",
                        "--iso20022.sweeper.enabled=false");
    }

    private int sentCount(String msgId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM payment_outbox WHERE msg_id = ? AND status = 'SENT'", Integer.class, msgId);
    }

    private static List<ConsumerRecord<String, byte[]>> publishedFor(String msgId, Duration timeout) {
        return drain(TOPIC, timeout).stream()
                .filter(record -> msgId.equals(record.key()))
                .toList();
    }
}
