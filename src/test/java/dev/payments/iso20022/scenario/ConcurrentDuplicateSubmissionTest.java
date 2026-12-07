package dev.payments.iso20022.scenario;

import static io.restassured.RestAssured.given;
import static io.restassured.config.EncoderConfig.encoderConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.payments.iso20022.support.KafkaIntegrationTest;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.TestDatabase;
import dev.payments.iso20022.support.TestXml;
import io.micrometer.core.instrument.MeterRegistry;
import io.restassured.config.RestAssuredConfig;
import io.restassured.response.Response;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * Failure mode: the same instruction arrives many times at once.
 *
 * <p>A client that times out and retries, a load balancer that replays, two instances behind it: the
 * duplicates do not arrive politely one after another. Every request here is released by one
 * {@link CountDownLatch} so they genuinely race on the {@code INSERT ... ON CONFLICT DO NOTHING}, and the
 * relay is running, so the assertion reaches all the way to the broker: one instruction row, one outbox
 * row per {@code PmtInf}, one Kafka record per {@code PmtInf}.
 *
 * <p>The documented duplicate response is {@code 202} with the original {@code Location} - a replay is
 * not an error, so a client converges on the same answer however many times it retried. The counters
 * prove which request created the row and which were replays, because the HTTP answer deliberately
 * does not distinguish them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "iso20022.relay.enabled=true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConcurrentDuplicateSubmissionTest extends KafkaIntegrationTest {

    private static final String PATH = "/v1/payments/instructions";
    private static final String TOPIC = "payments.pacs008.v1";
    private static final int CLIENTS = 16;

    /** The XML carries its own encoding; REST Assured must not append a charset it guessed. */
    private static final RestAssuredConfig RAW_XML = RestAssuredConfig.config()
            .encoderConfig(encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false));

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MeterRegistry meterRegistry;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
    }

    @Test
    void identicalConcurrentSubmissionsAreStoredOutboxedAndPublishedExactlyOnce() throws Exception {
        String msgId = "SCN-CONCURRENT-DUP-01";
        byte[] signed = Pain001Signer.sign(TestXml.fixtureWithMsgId(msgId));
        double acceptedBefore = counter("payments.ingest.accepted");
        double duplicatesBefore = counter("payments.ingest.duplicate");

        List<Response> responses = submitConcurrently(client -> signed);

        assertThat(responses)
                .extracting(Response::statusCode)
                .as("a replay is not an error: every racing client gets 202")
                .containsOnly(202);
        assertThat(responses)
                .extracting(response -> response.header("Location"))
                .as("and every one of them is pointed at the same instruction")
                .containsOnly(PATH + "/" + msgId);
        assertThat(counter("payments.ingest.accepted") - acceptedBefore)
                .as("exactly one request created the instruction")
                .isEqualTo(1.0);
        assertThat(counter("payments.ingest.duplicate") - duplicatesBefore)
                .as("every other request took the replay branch")
                .isEqualTo(CLIENTS - 1.0);

        assertThat(countFor("payment_instruction", msgId)).isEqualTo(1);
        assertThat(countFor("payment_instruction_status_history", msgId))
                .as("one ACCEPTED transition, however many requests raced")
                .isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT pmt_inf_id FROM payment_outbox WHERE msg_id = ?", String.class, msgId))
                .as("one outbox row per PmtInf block, never one per request")
                .containsExactlyInAnyOrder("PMT-A", "PMT-B");

        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(jdbc.queryForObject(
                                "SELECT count(*) FROM payment_outbox WHERE msg_id = ? AND status = 'SENT'",
                                Integer.class,
                                msgId))
                        .isEqualTo(2));

        List<ConsumerRecord<String, byte[]>> published = publishedFor(msgId);
        assertThat(published)
                .extracting(record -> header(record, "pmt_inf_id"))
                .as("one Kafka record per PmtInf block - no duplicate payment reaches clearing")
                .containsExactlyInAnyOrder("PMT-A", "PMT-B");
    }

    @Test
    void concurrentSubmissionsOfDifferentPayloadsUnderOneMsgIdAcceptExactlyOne() throws Exception {
        String msgId = "SCN-CONCURRENT-COLLIDE-01";
        List<byte[]> payloads = new ArrayList<>();
        for (int client = 0; client < CLIENTS; client++) {
            // Same MsgId, a different amount per client, each validly signed: the ONLY defect is the
            // reused reference, which is what the digest comparison exists to catch.
            String amount = "%d.00".formatted(750 + client);
            String xml = new String(TestXml.fixtureWithMsgId(msgId), StandardCharsets.UTF_8).replace("750.00", amount);
            payloads.add(Pain001Signer.sign(xml.getBytes(StandardCharsets.UTF_8)));
        }

        List<Response> responses = submitConcurrently(payloads::get);

        assertThat(responses)
                .filteredOn(response -> response.statusCode() == 202)
                .as("the database picks exactly one winner")
                .hasSize(1);
        List<Response> losers = responses.stream()
                .filter(response -> response.statusCode() != 202)
                .toList();
        assertThat(losers).hasSize(CLIENTS - 1).allSatisfy(response -> {
            assertThat(response.statusCode()).isEqualTo(409);
            assertThat(response.contentType()).startsWith("application/problem+json");
            assertThat(response.jsonPath().getString("type"))
                    .isEqualTo("urn:iso20022-processor:problem:duplicate-message-id-payload-mismatch");
            assertThat(response.jsonPath().getString("msgId")).isEqualTo(msgId);
        });

        assertThat(countFor("payment_instruction", msgId)).isEqualTo(1);
        assertThat(countFor("payment_outbox", msgId))
                .as("only the winner's events exist")
                .isEqualTo(2);
    }

    /**
     * Starts every request behind one gate, so they race on the insert rather than queueing on thread
     * start-up. A platform thread per client: the point is real concurrency on the HTTP connector.
     */
    private List<Response> submitConcurrently(IntFunction<byte[]> bodyFor) throws Exception {
        ExecutorService clients = Executors.newFixedThreadPool(CLIENTS);
        CountDownLatch ready = new CountDownLatch(CLIENTS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Response>> inFlight = new ArrayList<>();
            for (int client = 0; client < CLIENTS; client++) {
                byte[] body = bodyFor.apply(client);
                inFlight.add(clients.submit(() -> {
                    ready.countDown();
                    start.await();
                    return post(body);
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS))
                    .as("every client thread reached the gate")
                    .isTrue();
            start.countDown();

            List<Response> responses = new ArrayList<>();
            for (Future<Response> response : inFlight) {
                responses.add(response.get(60, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            clients.shutdownNow();
        }
    }

    private Response post(byte[] body) {
        return given().config(RAW_XML)
                .port(port)
                .contentType("application/xml")
                .body(body)
                .when()
                .post(PATH)
                .andReturn();
    }

    private List<ConsumerRecord<String, byte[]>> publishedFor(String msgId) {
        return drain(TOPIC, Duration.ofSeconds(5)).stream()
                .filter(record -> msgId.equals(record.key()))
                .toList();
    }

    private int countFor(String table, String msgId) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE msg_id = ?", Integer.class, msgId);
    }

    private double counter(String name) {
        var counter = meterRegistry.find(name).counter();
        return counter == null ? 0.0 : counter.count();
    }
}
