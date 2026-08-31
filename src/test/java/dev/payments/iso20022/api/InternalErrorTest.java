package dev.payments.iso20022.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payments.iso20022.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The last hole in "no bare 500s".
 *
 * <p>{@link ApiExceptionHandler} names every failure this service expects. Until it had a catch-all,
 * the rule held only for failures somebody had anticipated: an unforeseen exception fell through to
 * Spring's default error handling and came back as {@code {"timestamp","status","error","path"}} -
 * a second error shape, in the one case where a client has least to go on. That is the case this
 * class covers.
 *
 * <p>It also pins the two behaviours a catch-all most easily breaks. Spring Boot's
 * {@code ProblemDetailsExceptionHandler} answers {@code 415} and {@code 405} at {@code @Order(0)},
 * ahead of this unordered advice - but "ahead of" is a claim about resolution order, and turning
 * three correct responses into one wrong one would be a worse regression than the defect being
 * fixed. So it is asserted here rather than reasoned about.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(InternalErrorTest.ExplodingController.class)
class InternalErrorTest extends PostgresIntegrationTest {

    /** Text that must never appear in a response body. */
    private static final String LEAKY_MESSAGE = "jdbc:postgresql://secret-host/payments";

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    void anUnforeseenFailureIsAProblemDocumentLikeEveryOtherError() throws Exception {
        ResponseEntity<String> response =
                restTemplate.getForEntity("http://localhost:" + port + "/internal-error-probe", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getHeaders().getContentType())
                .as("a client should never have to parse a second error shape, least of all for a 500")
                .isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);

        var problem = new ObjectMapper().readTree(response.getBody());
        assertThat(problem.get("type").asText()).isEqualTo("urn:iso20022-processor:problem:internal-error");
    }

    @Test
    void thatDocumentCarriesNothingFromTheException() {
        String body = restTemplate
                .getForEntity("http://localhost:" + port + "/internal-error-probe", String.class)
                .getBody();

        assertThat(body)
                .as("the thrown message contains a JDBC URL on purpose; an unhandled failure is exactly"
                        + " when internals are most likely to be interesting and least safe to publish")
                .doesNotContain(LEAKY_MESSAGE)
                .doesNotContain("secret-host")
                .doesNotContain("IllegalStateException")
                .doesNotContain("dev.payments")
                .doesNotContain("\tat ");
    }

    @Test
    void anUnsupportedMediaTypeIsStill415AndNot500() {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = restTemplate.exchange(
                "http://localhost:" + port + "/v1/payments/instructions",
                HttpMethod.POST,
                new HttpEntity<>("{}", headers),
                String.class);

        assertThat(response.getStatusCode())
                .as("Boot's ProblemDetailsExceptionHandler is ordered ahead of this advice; if the"
                        + " catch-all ever won this race, a client fault would read as a server one")
                .isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
    }

    @Test
    void aWrongMethodIsStill405AndNot500() {
        ResponseEntity<String> response = restTemplate.exchange(
                "http://localhost:" + port + "/v1/payments/instructions", HttpMethod.GET, null, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
    }

    @Test
    void actuatorIsNotThisApiAndDoesNotAnswerInItsVocabulary() {
        // The advice is scoped to dev.payments.iso20022 precisely so it cannot relabel an actuator or
        // springdoc failure as a payment problem. Asserted through its endpoints still working.
        assertThat(restTemplate
                        .getForEntity("http://localhost:" + port + "/actuator/health", String.class)
                        .getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    /**
     * Imported into this context only, so no other test in the suite gains a route that throws.
     * Registered by {@code @Import} rather than component scan for the same reason.
     */
    @RestController
    static class ExplodingController {

        @GetMapping("/internal-error-probe")
        String explode() {
            throw new IllegalStateException("Connection refused to " + LEAKY_MESSAGE);
        }
    }
}
