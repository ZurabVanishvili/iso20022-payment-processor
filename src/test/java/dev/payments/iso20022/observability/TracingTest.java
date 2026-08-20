package dev.payments.iso20022.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.payments.iso20022.support.KafkaIntegrationTest;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.TestDatabase;
import dev.payments.iso20022.support.TestXml;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * Distributed tracing, asserted against real spans.
 *
 * <p>An in-memory exporter is substituted for OTLP so the assertion is about spans that were
 * actually recorded, not about a collector being reachable. Standing up a collector and polling it
 * would test the collector; this tests the instrumentation.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(
        properties = {
            "iso20022.relay.enabled=true",
            "management.tracing.sampling.probability=1.0",
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TracingTest extends KafkaIntegrationTest {

    @TestConfiguration
    static class InMemoryTracing {

        // One bean, not two. InMemorySpanExporter already implements SpanExporter, so Boot
        // collects it as the exporter; declaring a second SpanExporter bean returning the same
        // instance just makes the type ambiguous.
        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private InMemorySpanExporter spans;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
        spans.reset();
    }

    @Test
    void oneSubmissionProducesLinkedSpansAcrossHttpAndTheBroker() {
        post(Pain001Signer.sign(TestXml.fixtureWithMsgId("TRACE-01")));

        await().atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(jdbc.queryForObject(
                                "SELECT count(*) FROM payment_outbox WHERE msg_id = ? AND status = 'PENDING'",
                                Integer.class,
                                "TRACE-01"))
                        .isZero());

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            List<SpanData> recorded = spans.getFinishedSpanItems();

            assertThat(recorded)
                    .as("nothing was traced at all; sampling or the exporter is not wired")
                    .isNotEmpty();

            // The HTTP request span. Its name is the mapped path, so it is stable across ports.
            List<SpanData> http = recorded.stream()
                    .filter(span -> span.getName().contains("/v1/payments/instructions"))
                    .toList();
            assertThat(http).as("the ingest request must be traced").isNotEmpty();

            // Every span from one request shares its trace id, which is the whole point: an
            // operator holding one identifier can see the request and the publish together.
            Set<String> traceIds = http.stream().map(SpanData::getTraceId).collect(Collectors.toSet());
            assertThat(traceIds).hasSize(1);

            List<SpanData> kafka = recorded.stream()
                    .filter(span ->
                            span.getName().toLowerCase(java.util.Locale.ROOT).contains("payments.pacs008"))
                    .toList();
            assertThat(kafka)
                    .as("the publish must be traced too, or a trace stops at the boundary that matters most")
                    .isNotEmpty();
        });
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
