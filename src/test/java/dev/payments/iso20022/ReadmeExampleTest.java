package dev.payments.iso20022;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payments.iso20022.support.PostgresIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import dev.payments.iso20022.support.TestXml;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The README's worked example, executed.
 *
 * <p>A README that promises something the code does not do is the single most common reason a
 * portfolio repository fails to convert, and the usual cause is drift: the example was true once.
 * This runs the committed request against the real service and checks the responses the README
 * shows, so the two cannot drift apart silently.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReadmeExampleTest extends PostgresIntegrationTest {

    private static final Path README = Path.of("README.md");
    private static final Path EXAMPLE = Path.of("src/test/resources/fixtures/pain001/signed-example.xml");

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
    void thePostTheReadmeShowsReturns202WithTheLocationItClaims() throws Exception {
        byte[] example = Files.readAllBytes(EXAMPLE);

        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_XML);
        var response = restTemplate.exchange(
                "http://localhost:" + port + "/v1/payments/instructions",
                HttpMethod.POST,
                new HttpEntity<>(example, headers),
                String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getHeaders().getLocation()).hasToString("/v1/payments/instructions/DEMO-0001");
        assertThat(response.getHeaders().getFirst("X-Correlation-Id")).isNotBlank();
    }

    @Test
    void theStatusResponseHasTheShapeTheReadmeShows() throws Exception {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_XML);
        restTemplate.exchange(
                "http://localhost:" + port + "/v1/payments/instructions",
                HttpMethod.POST,
                new HttpEntity<>(Files.readAllBytes(EXAMPLE), headers),
                String.class);

        var body = new ObjectMapper()
                .readTree(restTemplate
                        .getForEntity("http://localhost:" + port + "/v1/payments/instructions/DEMO-0001", String.class)
                        .getBody());

        assertThat(body.get("msgId").asText()).isEqualTo("DEMO-0001");
        assertThat(body.get("nbOfTxs").asInt()).isEqualTo(3);
        assertThat(body.get("nbOfPmtInf").asInt()).isEqualTo(2);
        assertThat(body.get("history").get(0).get("toStatus").asText()).isEqualTo("ACCEPTED");
    }

    @Test
    void resubmittingTheSameBytesReplaysExactlyAsTheReadmePromises() throws Exception {
        byte[] example = Files.readAllBytes(EXAMPLE);
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_XML);
        var request = new HttpEntity<>(example, headers);
        String url = "http://localhost:" + port + "/v1/payments/instructions";

        var first = restTemplate.exchange(url, HttpMethod.POST, request, String.class);
        var second = restTemplate.exchange(url, HttpMethod.POST, request, String.class);

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(second.getHeaders().getLocation())
                .isEqualTo(first.getHeaders().getLocation());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_instruction", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void theReadmeReferencesAFileThatExistsAndIsStillSigned() throws Exception {
        assertThat(Files.exists(EXAMPLE)).isTrue();

        String readme = Files.readString(README, StandardCharsets.UTF_8);
        assertThat(readme)
                .as("the README's curl command must point at a file that is actually here")
                .contains("src/test/resources/fixtures/pain001/signed-example.xml");

        var document = TestXml.parse(Files.readAllBytes(EXAMPLE));
        assertThat(document.getElementsByTagNameNS("http://www.w3.org/2000/09/xmldsig#", "Signature")
                        .getLength())
                .as("re-generate with the signer if this fails; a reformatted example breaks its own signature")
                .isEqualTo(1);
    }

    @Test
    void theLoadTestTableReportsPublishLag() throws Exception {
        // The column is the deliverable of T018. Without this, a future edit to the results table
        // could drop it and nothing would notice - and a load-test table without publish lag says
        // only how fast requests were accepted, not whether anything was actually delivered.
        String readme = Files.readString(README, StandardCharsets.UTF_8);

        assertThat(readme)
                .as("the load-test results table must carry a publish-lag p99 column")
                .contains("Publish-lag p99");
        assertThat(readme)
                .as("and the metric that produces it must be named, so a reader can go and look")
                .contains("payments.outbox.publish_lag");
    }

    @Test
    void everyEndpointTheReadmeAdvertisesIsReachable() {
        for (String path :
                new String[] {"/actuator/health", "/actuator/info", "/actuator/prometheus", "/v3/api-docs", "/v1/dlq"
                }) {
            assertThat(restTemplate
                            .getForEntity("http://localhost:" + port + path, String.class)
                            .getStatusCode())
                    .as("the README advertises %s", path)
                    .isEqualTo(HttpStatus.OK);
        }
    }

    @Test
    void theReadmeDoesNotPromiseAnythingTheCodeDoesNotDo() throws Exception {
        String readme = Files.readString(README, StandardCharsets.UTF_8);

        // Every problem type the README's error table lists must actually exist in the taxonomy.
        // Anchored on that table's status-code column. An earlier version matched any backticked
        // token in any table cell, and started failing on `records-per-request-avg` in the T019
        // throughput comparison - a false positive that says nothing about the error taxonomy.
        Matcher matcher =
                Pattern.compile("\\|\\s*\\d{3}\\s*\\| `([a-z0-9-]+)` \\|").matcher(readme);
        int checked = 0;
        while (matcher.find()) {
            String suffix = matcher.group(1);
            boolean known = java.util.Arrays.stream(dev.payments.iso20022.api.ProblemType.values())
                    .anyMatch(type -> type.type().toString().endsWith(":" + suffix));
            assertThat(known)
                    .as("README documents problem type '%s' which the code does not define", suffix)
                    .isTrue();
            checked++;
        }
        assertThat(checked)
                .as("the error table should have been found and checked")
                .isGreaterThan(5);
    }
}
