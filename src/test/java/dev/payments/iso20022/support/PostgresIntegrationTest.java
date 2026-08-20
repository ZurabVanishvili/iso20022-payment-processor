package dev.payments.iso20022.support;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Base class for tests that need a real PostgreSQL. H2 is forbidden here: this system depends on
 * {@code ON CONFLICT DO NOTHING}, {@code FOR UPDATE SKIP LOCKED}, {@code jsonb} and {@code bytea},
 * none of which an in-memory substitute reproduces faithfully.
 *
 * <p>A deliberately-leaked static singleton rather than a {@code @Container} field: that is stopped
 * when its declaring class finishes, so every test class would pay the start cost again. Ryuk reaps
 * this one when the JVM exits.
 */
@SpringBootTest
public abstract class PostgresIntegrationTest {

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("payments")
            .withUsername("payments")
            .withPassword("payments");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        // Every cached Spring context keeps its pool open for the whole JVM fork, so the production
        // default of 20 exceeds PostgreSQL's max_connections once a few contexts are alive. The
        // symptom is nothing like the cause: the relay stops draining and a test times out.
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 5);

        // TEST-ONLY trust anchors. Production has no default and must be given a mounted bundle.
        registry.add("iso20022.signature.trust-anchors-pem", () -> "classpath:pki/trust-anchors.pem");
        registry.add("iso20022.pacs008.instructing-agent-bic", () -> "TESTBICXXXX");
    }

    protected static String jdbcUrl() {
        return POSTGRES.getJdbcUrl();
    }
}
