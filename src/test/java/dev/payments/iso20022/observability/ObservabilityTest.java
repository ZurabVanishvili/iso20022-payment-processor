package dev.payments.iso20022.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payments.iso20022.support.KafkaIntegrationTest;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.TestDatabase;
import dev.payments.iso20022.support.TestXml;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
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
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * Correlation, structured logs and metrics.
 *
 * <p>The relay is on here so the correlation id can be followed all the way across the broker
 * boundary, and the context is marked dirty so its scheduler does not outlive the class.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {"iso20022.relay.enabled=true", "iso20022.sweeper.enabled=true"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ObservabilityTest extends KafkaIntegrationTest {

    private static final String PATH = "/v1/payments/instructions";
    private static final String TOPIC = "payments.pacs008.v1";

    /** Values from the canonical fixture that must never appear in a log line or a metric tag. */
    private static final List<String> PII_IN_THE_FIXTURE =
            List.of("Acme Manufacturing NV", "Fournitures Bleues SARL", "DE89370400440532013000", "NL91ABNA0417164300");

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
    void aRequestWithoutACorrelationIdGetsOneBack() {
        var response = post(Pain001Signer.sign(TestXml.fixtureWithMsgId("OBS-GENERATED")), null);

        String echoed = response.getHeaders().getFirst(CorrelationId.HEADER);
        assertThat(echoed).isNotNull();
        assertThat(UUID.fromString(echoed)).isNotNull();
    }

    @Test
    void aCallerSuppliedCorrelationIdIsHonoured() {
        UUID supplied = UUID.randomUUID();

        var response = post(Pain001Signer.sign(TestXml.fixtureWithMsgId("OBS-SUPPLIED")), supplied.toString());

        assertThat(response.getHeaders().getFirst(CorrelationId.HEADER)).isEqualTo(supplied.toString());
        assertThat(jdbc.queryForObject(
                        "SELECT correlation_id FROM payment_instruction WHERE msg_id = 'OBS-SUPPLIED'", UUID.class))
                .as("the stored id must be the one the caller was given, or a row cannot be traced back to a request")
                .isEqualTo(supplied);
    }

    @Test
    void aMalformedCorrelationIdIsReplacedRatherThanTrusted() {
        var response = post(Pain001Signer.sign(TestXml.fixtureWithMsgId("OBS-HOSTILE")), "not-a-uuid");

        String echoed = response.getHeaders().getFirst(CorrelationId.HEADER);
        assertThat(echoed).isNotEqualTo("not-a-uuid");
        assertThat(UUID.fromString(echoed)).isNotNull();
    }

    @Test
    void aLogInjectingCorrelationIdIsNeverPassedThrough() {
        // Asserted at the unit level because an HTTP client refuses to send a header containing a
        // newline at all - so an endpoint test cannot reach this case, and the parse rule is where
        // the protection actually lives. The value ends up in a log line and a database column;
        // accepting arbitrary text would let a caller forge log entries.
        UUID parsed = CorrelationId.parseOrRandom("not-a-uuid\nlevel=ERROR message=forged");

        assertThat(parsed.toString()).doesNotContain("forged").doesNotContain("\n");
        assertThat(CorrelationId.parseOrRandom(null)).isNotNull();
        assertThat(CorrelationId.parseOrRandom("   ")).isNotNull();
    }

    @Test
    void theCorrelationIdSurvivesTheBrokerBoundary() {
        UUID supplied = UUID.randomUUID();
        post(Pain001Signer.sign(TestXml.fixtureWithMsgId("OBS-ACROSS-KAFKA")), supplied.toString());

        await().atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(jdbc.queryForObject(
                                "SELECT count(*) FROM payment_outbox WHERE msg_id = ? AND status = 'PENDING'",
                                Integer.class,
                                "OBS-ACROSS-KAFKA"))
                        .isZero());

        var published = drain(TOPIC, Duration.ofSeconds(5)).stream()
                .filter(record -> "OBS-ACROSS-KAFKA".equals(record.key()))
                .toList();

        assertThat(published).isNotEmpty();
        assertThat(published)
                .allSatisfy(record -> assertThat(header(record, "correlation_id"))
                        .as("a trace must follow the payment from the HTTP request to the clearing side")
                        .isEqualTo(supplied.toString()));
    }

    @Test
    void logsAreOneJsonObjectPerLineCarryingTheCorrelationId() throws Exception {
        // Captured by attaching an appender that shares the CONSOLE appender's own encoder, so what
        // is asserted is byte-for-byte what the console receives. Swapping System.out does not work
        // here: Logback's ConsoleAppender resolves the stream once at initialisation and keeps it,
        // so a later System.setOut captures nothing and the test would silently assert on an empty
        // string.
        var root = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        var console = (ch.qos.logback.core.ConsoleAppender<ch.qos.logback.classic.spi.ILoggingEvent>)
                root.getAppender("CONSOLE");
        assertThat(console)
                .as("the application must log to a console appender for this to mean anything")
                .isNotNull();

        var captured = new java.io.ByteArrayOutputStream();
        var probeAppender = new ch.qos.logback.core.OutputStreamAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        probeAppender.setContext(root.getLoggerContext());
        probeAppender.setEncoder(console.getEncoder());
        probeAppender.setOutputStream(captured);
        probeAppender.start();
        root.addAppender(probeAppender);

        UUID correlationId = UUID.randomUUID();
        try {
            CorrelationId.set(correlationId);
            org.slf4j.LoggerFactory.getLogger(ObservabilityTest.class).info("structured logging probe");
        } finally {
            CorrelationId.clear();
            root.detachAppender(probeAppender);
            probeAppender.stop();
        }

        String output = captured.toString(StandardCharsets.UTF_8);
        String probeLine = output.lines()
                .filter(line -> line.contains("structured logging probe"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no log line captured, output was: " + output));

        JsonNode line = new ObjectMapper().readTree(probeLine);
        assertThat(line.get("message").asText()).isEqualTo("structured logging probe");
        // ECS nests these rather than using flat dotted keys: {"log":{"level":..,"logger":..}}.
        assertThat(line.get("log").get("level").asText()).isEqualTo("INFO");
        assertThat(line.get("log").get("logger").asText()).contains("ObservabilityTest");
        assertThat(line.get("@timestamp").asText()).isNotBlank();
        assertThat(line.get(CorrelationId.MDC_KEY).asText())
                .as("without the correlation id in the log line, none of this is searchable")
                .isEqualTo(correlationId.toString());
    }

    @Test
    void everyOutcomeHasACounterAndTheFailurePathsAreAmongThem() {
        post(Pain001Signer.sign(TestXml.fixtureWithMsgId("OBS-METRICS-01")), null);
        post(Pain001Signer.sign(TestXml.fixtureWithMsgId("OBS-METRICS-01")), null); // a replay
        post(TestXml.fixtureWithMsgId("OBS-METRICS-UNSIGNED"), null); // a 401

        String actuatorIndex = restTemplate
                .getForEntity("http://localhost:" + port + "/actuator", String.class)
                .getBody();
        assertThat(scrape()).as("actuator exposed: %s", actuatorIndex).contains("payments_ingest_accepted_total");

        String metrics = scrape();
        // Printed on failure rather than left to a bare "does not contain": a missing meter is
        // almost always a wiring problem, and the list of what IS registered says which.
        String registered = metrics.lines()
                .filter(line -> line.startsWith("payments"))
                .collect(java.util.stream.Collectors.joining(System.lineSeparator()));
        assertThat(metrics)
                .as(
                        "a dashboard built only on the happy path stays flat while everything fails."
                                + " Registered payments meters were:%s",
                        registered)
                .contains("payments_ingest_accepted_total")
                .contains("payments_ingest_duplicate_total")
                .contains("payments_ingest_msgid_collision_total")
                .contains("payments_ingest_rejected_total")
                .contains("payments_ingest_unmappable_total")
                .contains("payments_ingest_signature_rejected_total")
                .contains("payments_ingest_storage_unavailable_total")
                .contains("payments_outbox_published_total")
                .contains("payments_outbox_failed_total")
                .contains("payments_outbox_dead_lettered_total")
                .contains("payments_outbox_pending")
                .contains("payments_outbox_oldest_pending_seconds")
                .contains("payments_instruction_oldest_accepted_seconds");
    }

    @Test
    void noMetricTagCarriesPaymentData() {
        post(Pain001Signer.sign(TestXml.fixtureWithMsgId("OBS-NO-PII")), null);

        String metrics = scrape();
        for (String pii : PII_IN_THE_FIXTURE) {
            assertThat(metrics)
                    .as("a tag drawn from user input is unbounded cardinality as well as a data leak: %s", pii)
                    .doesNotContain(pii);
        }
        assertThat(metrics).doesNotContain("OBS-NO-PII");
    }

    private String scrape() {
        return restTemplate
                .getForEntity("http://localhost:" + port + "/actuator/prometheus", String.class)
                .getBody();
    }

    private static String header(ConsumerRecord<String, byte[]> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private ResponseEntity<String> post(byte[] body, String correlationId) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_XML);
        if (correlationId != null) {
            headers.set(CorrelationId.HEADER, correlationId);
        }
        return restTemplate.exchange(
                "http://localhost:" + port + PATH, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }
}
