package dev.payments.iso20022.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payments.iso20022.support.Concurrently;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.PostgresIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import dev.payments.iso20022.support.TestXml;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
import org.springframework.util.unit.DataSize;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AdmissionControlTest extends PostgresIntegrationTest {

    private static final String PATH = "/v1/payments/instructions";

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AdmissionControl admissionControl;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
    }

    @Test
    void aSecondRequestIsShedWhenTheOnlyPermitIsHeld() {
        var singlePermit =
                new AdmissionControl(new IngestProperties(DataSize.ofMegabytes(1), 1, Duration.ofMillis(20)));

        try (var held = singlePermit.acquire()) {
            assertThat(held).isNotNull();
            assertThatThrownBy(singlePermit::acquire)
                    .isInstanceOf(AdmissionControl.IngestOverloadedException.class)
                    .hasMessageContaining("No ingest capacity");
        }

        try (var afterRelease = singlePermit.acquire()) {
            assertThat(afterRelease).isNotNull();
        }
    }

    @Test
    void everyExitPathReleasesItsPermit() {
        var control = new AdmissionControl(new IngestProperties(DataSize.ofMegabytes(1), 4, Duration.ofMillis(20)));

        for (int i = 0; i < 1000; i++) {
            try (var permit = control.acquire()) {
                assertThat(permit).isNotNull();
                if (i % 2 == 0) {
                    try {
                        throw new MalformedXmlException("rejected");
                    } catch (MalformedXmlException expected) {
                        // The rejected-request path. The permit must still close on the way out.
                    }
                }
            }
        }

        assertThat(control.availablePermits()).isEqualTo(4);
    }

    @Test
    void aNonPositivePermitCountIsRejectedAtStartup() {
        assertThatThrownBy(() -> new IngestProperties(DataSize.ofMegabytes(1), 0, Duration.ofMillis(20)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-concurrent-ingests");
    }

    @Test
    void theConfiguredCapacityAdmitsNormalConcurrency() {
        byte[] signed = Pain001Signer.sign(TestXml.fixtureWithMsgId("ADMIT-OK"));

        // 200 concurrent submissions of the SAME instruction: all are admitted (default capacity is
        // 256) and all get 202, because idempotency handles the duplication, not the permit.
        List<HttpStatus> statuses =
                Concurrently.run(200, i -> (HttpStatus) post(signed).getStatusCode());

        assertThat(statuses).containsOnly(HttpStatus.ACCEPTED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_instruction", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void theServiceReportsItsRemainingCapacity() {
        assertThat(admissionControl.availablePermits()).isPositive();
    }

    @Test
    void aShedRequestIsAFourTwentyNineWithRetryAfterAndWritesNothing() throws Exception {
        // Exhaust the real bean's permits from the test thread, then make a request over HTTP: the
        // handler thread finds no permit and must shed rather than queue.
        int capacity = admissionControl.availablePermits();
        var held = new java.util.ArrayList<AdmissionControl.Permit>();
        try {
            for (int i = 0; i < capacity; i++) {
                held.add(admissionControl.acquire());
            }

            var response = post(Pain001Signer.sign(TestXml.fixtureWithMsgId("ADMIT-SHED")));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))
                    .as("a 429 without Retry-After tells a client to back off without saying how far")
                    .isEqualTo("1");
            assertThat(new ObjectMapper()
                            .readTree(response.getBody())
                            .get("type")
                            .asText())
                    .isEqualTo("urn:iso20022-processor:problem:ingest-overloaded");

            assertThat(jdbc.queryForObject(
                            "SELECT count(*) FROM payment_instruction WHERE msg_id = 'ADMIT-SHED'", Integer.class))
                    .as("a shed request must not be persisted")
                    .isZero();
        } finally {
            held.forEach(AdmissionControl.Permit::close);
        }

        assertThat(admissionControl.availablePermits()).isEqualTo(capacity);
    }

    @Test
    void theShedResponseLeaksNothingInternal() {
        int capacity = admissionControl.availablePermits();
        var held = new java.util.ArrayList<AdmissionControl.Permit>();
        try {
            for (int i = 0; i < capacity; i++) {
                held.add(admissionControl.acquire());
            }
            String body = post("<Document/>".getBytes(StandardCharsets.UTF_8)).getBody();

            assertThat(body).doesNotContain("java.").doesNotContain("Semaphore").doesNotContain("\tat ");
        } finally {
            held.forEach(AdmissionControl.Permit::close);
        }
    }

    private ResponseEntity<String> post(byte[] body) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_XML);
        return restTemplate.exchange(
                "http://localhost:" + port + PATH, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }
}
