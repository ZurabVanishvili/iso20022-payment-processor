package dev.payments.iso20022.scenario;

import static io.restassured.RestAssured.given;
import static io.restassured.config.EncoderConfig.encoderConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.blankOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;

import dev.payments.iso20022.support.PostgresIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import dev.payments.iso20022.support.TestXml;
import io.restassured.config.RestAssuredConfig;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Failure mode: a document that is well-formed XML but not a valid {@code pain.001.001.09}.
 *
 * <p>The contract is an RFC 9457 problem document - {@code application/problem+json} with a stable
 * {@code type}, a {@code title}, the HTTP {@code status}, a {@code detail}, and one entry per violation
 * with the XPath of the offending element - and <strong>nothing persisted</strong>. Schema validation
 * runs before signature verification and long before the transaction, so the document is unsigned
 * here on purpose: if this ever reached the signature check, the answer would be a 401 and the test
 * would say so.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class InvalidXsdRejectedWithProblemDetailTest extends PostgresIntegrationTest {

    private static final String PATH = "/v1/payments/instructions";

    private static final RestAssuredConfig RAW_XML = RestAssuredConfig.config()
            .encoderConfig(encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false));

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
    }

    @Test
    void aSchemaInvalidDocumentIsAProblemDocumentListingEveryViolationAndNothingIsStored() {
        // Two independent violations: a mandatory element removed, and a code outside its enumeration.
        byte[] invalid = new String(TestXml.fixtureWithMsgId("SCN-INVALID-XSD-01"), StandardCharsets.UTF_8)
                .replace("      <NbOfTxs>3</NbOfTxs>\n", "")
                .replace("<PmtMtd>TRF</PmtMtd>", "<PmtMtd>NOPE</PmtMtd>")
                .getBytes(StandardCharsets.UTF_8);

        given().config(RAW_XML)
                .port(port)
                .contentType("application/xml")
                .body(invalid)
                .when()
                .post(PATH)
                .then()
                .statusCode(400)
                .contentType("application/problem+json")
                .header("X-Correlation-Id", not(blankOrNullString()))
                .body("type", equalTo("urn:iso20022-processor:problem:xsd-validation-failed"))
                .body("title", equalTo("Request body does not conform to pain.001.001.09"))
                .body("status", equalTo(400))
                .body(
                        "detail",
                        matchesPattern("Document failed pain\\.001\\.001\\.09 validation with \\d+ violation\\(s\\)"))
                .body("errors", hasSize(greaterThanOrEqualTo(2)))
                .body("errors.xpath", everyItem(startsWith("/Document")))
                .body("errors.message", everyItem(not(blankOrNullString())));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_instruction", Integer.class))
                .as("a rejected document is never stored")
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_outbox", Integer.class))
                .as("and so can never be published")
                .isZero();
    }

    @Test
    void aBodyThatIsNotXmlAtAllIsAMalformedXmlProblemDocument() {
        given().config(RAW_XML)
                .port(port)
                .contentType("application/xml")
                .body("this is not xml".getBytes(StandardCharsets.UTF_8))
                .when()
                .post(PATH)
                .then()
                .statusCode(400)
                .contentType("application/problem+json")
                .body("type", equalTo("urn:iso20022-processor:problem:malformed-xml"))
                .body("status", equalTo(400))
                .body("title", not(blankOrNullString()));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_instruction", Integer.class))
                .isZero();
    }
}
