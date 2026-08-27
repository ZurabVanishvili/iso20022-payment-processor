package dev.payments.iso20022.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.PostgresIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import dev.payments.iso20022.support.TestXml;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import javax.sql.DataSource;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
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
import org.springframework.test.annotation.DirtiesContext;

/**
 * What a caller gets when the instruction store is unreachable.
 *
 * <p>{@code ARCHITECTURE.md} §6 has always promised {@code 503}
 * {@code urn:...:storage-unavailable} here, and nothing checked it - so for a long time the answer
 * was a bare {@code 500}. The difference matters to a client and nowhere else: a {@code 500} says
 * "your request may or may not have been applied and we cannot tell you which", while a {@code 503}
 * with {@code Retry-After} says "try again", which is free because {@code MsgId} makes the retry
 * idempotent (ADR 0002). Get it wrong and an outage produces either duplicated payments or abandoned
 * ones.
 *
 * <p><strong>The outage is real and the request travels the whole pipeline.</strong> Closing the
 * connection pool means the ingest transaction genuinely cannot obtain a connection, and it fails at
 * the point a real outage fails it - after admission control, the hardened parse, XSD validation,
 * signature verification and PKIX have all run and passed. Two alternatives were rejected: stopping
 * the shared PostgreSQL container takes every other class in the fork down with it, and suspending
 * the pool does not work at all - HikariCP's suspend <em>blocks</em> acquisition indefinitely rather
 * than failing it, so the request never returns and the test hangs instead of asserting.
 *
 * <p>Closing a pool is not reversible, so the tests are ordered and the context is marked dirty. The
 * post-outage database assertions therefore go through {@link DriverManager} rather than the pool
 * this test just destroyed.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StorageUnavailableTest extends PostgresIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    @Order(1)
    void aHealthyStoreAcceptsTheSameRequest() {
        // The only chance to clear: the next test closes the pool and it never comes back. Done here
        // rather than in a @BeforeEach for that reason, and it is also what stops this class leaving
        // its own rows behind for the rest of the fork - every MsgId here is unique, but a stray
        // ACCEPTED instruction with PENDING outbox rows is still work the shared database does not
        // need.
        TestDatabase.clear(jdbc);

        // The baseline. Without it, a 503 in the next test could just as easily mean the fixture is
        // broken, and the assertion would pass for the wrong reason.
        assertThat(submit("STORAGE-BASELINE-01").getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    @Test
    @Order(2)
    void aDatabaseOutageIsAProblemDocumentAndNeverABareFiveHundred() throws Exception {
        closeTheConnectionPool();

        ResponseEntity<String> response = submit("STORAGE-DOWN-01");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getContentType())
                .as("every error on this API is RFC 9457; a bare 500 body is a different shape that a"
                        + " client would have to special-case")
                .isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))
                .as("retrying is safe and free here - MsgId makes it idempotent - so the client is told to")
                .isNotBlank();

        var problem = new ObjectMapper().readTree(response.getBody());
        assertThat(problem.get("type").asText()).isEqualTo("urn:iso20022-processor:problem:storage-unavailable");
        assertThat(response.getBody())
                .as("nothing derived from the exception's class, cause or stack may reach the wire")
                .doesNotContain("Hikari")
                .doesNotContain("SQLException")
                .doesNotContain("org.springframework")
                .doesNotContain("jdbc:postgresql");
    }

    @Test
    @Order(3)
    void nothingIsAcknowledgedThatWasNotCommitted() throws Exception {
        // The pool is still closed from the previous test - deliberately, because this is the
        // assertion that matters most and it has to be made while the store is genuinely down.
        ResponseEntity<String> refused = submit("STORAGE-DOWN-02");

        assertThat(refused.getStatusCode())
                .as("a 202 for an instruction that never committed is the single outcome this whole"
                        + " design exists to make unreachable")
                .isNotEqualTo(HttpStatus.ACCEPTED);

        assertThat(rowCount("SELECT count(*) FROM payment_instruction WHERE msg_id = ?", "STORAGE-DOWN-02"))
                .isZero();
        assertThat(rowCount("SELECT count(*) FROM payment_outbox WHERE msg_id = ?", "STORAGE-DOWN-02"))
                .as("no orphan outbox row either: the instruction and its events are one transaction")
                .isZero();
    }

    private void closeTheConnectionPool() throws Exception {
        dataSource.unwrap(HikariDataSource.class).close();
    }

    /** Straight to PostgreSQL: the pool this context owns no longer exists. */
    private static int rowCount(String sql, String msgId) throws Exception {
        try (Connection connection = DriverManager.getConnection(jdbcUrl(), "payments", "payments");
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, msgId);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private ResponseEntity<String> submit(String msgId) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_XML);
        return restTemplate.exchange(
                "http://localhost:" + port + "/v1/payments/instructions",
                HttpMethod.POST,
                new HttpEntity<>(Pain001Signer.sign(TestXml.fixtureWithMsgId(msgId)), headers),
                String.class);
    }
}
