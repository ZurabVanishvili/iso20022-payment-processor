package dev.payments.iso20022.ingest;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payments.iso20022.support.PostgresIntegrationTest;
import java.net.URI;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.RequestEntity;

/**
 * The externally observable behaviour of the schema slice: an operator can ask a running instance
 * which ISO 20022 schema build it is enforcing, and get an answer with digests.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SchemaProvenanceInfoTest extends PostgresIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private Iso20022Schemas schemas;

    @Test
    @SuppressWarnings("unchecked")
    void actuatorInfoPublishesSchemaProvenanceWithDigests() {
        var response = restTemplate.exchange(
                RequestEntity.get(URI.create("http://localhost:" + port + "/actuator/info"))
                        .build(),
                new ParameterizedTypeReference<Map<String, Object>>() {});

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        var iso20022 = (Map<String, Object>) response.getBody().get("iso20022");
        var published = (Map<String, Object>) iso20022.get("schemas");

        assertThat(published).containsOnlyKeys("pain.001.001.09", "pacs.008.001.09");

        for (var entry : schemas.provenance()) {
            var detail = (Map<String, Object>) published.get(entry.messageIdentifier());
            assertThat(detail)
                    .as("provenance for %s", entry.messageIdentifier())
                    .containsEntry("resource", entry.resource())
                    .containsEntry("sha256", entry.sha256());
            assertThat((String) detail.get("sha256")).matches("[0-9a-f]{64}");
        }
    }
}
