package dev.payments.iso20022;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payments.iso20022.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;

/**
 * Proves the gate exists before there is much to gate: the context starts against a real
 * PostgreSQL, the health probe answers over real HTTP, and the settings the rest of the project
 * depends on are actually in effect rather than merely written down.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApplicationBootstrapTest extends PostgresIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private Environment environment;

    @Test
    void healthEndpointReportsUp() {
        var response = restTemplate.getForEntity("http://localhost:" + port + "/actuator/health", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"status\":\"UP\"");
    }

    @Test
    void virtualThreadsAreEnabled() {
        assertThat(environment.getProperty("spring.threads.virtual.enabled", Boolean.class))
                .as("the ingest path blocks on IO; virtual threads are a stated technical constraint")
                .isTrue();
    }

    @Test
    void hibernateSchemaManagementIsValidateOnly() {
        assertThat(environment.getProperty("spring.jpa.hibernate.ddl-auto"))
                .as("Flyway owns the schema in every profile")
                .isEqualTo("validate");
    }
}
