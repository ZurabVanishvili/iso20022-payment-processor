package dev.payments.iso20022;

import static io.restassured.RestAssured.given;
import static io.restassured.config.EncoderConfig.encoderConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import dev.payments.iso20022.support.PostgresIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import io.restassured.config.RestAssuredConfig;
import io.restassured.response.ValidatableResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The committed demo messages, sent in the order {@code demo/send.sh} sends them, against the real
 * pipeline. The demo is what a reviewer runs first; if a committed signed message stopped verifying,
 * or an expected status drifted, this fails rather than the demo quietly showing something else.
 * Regenerate the messages with {@code scripts/sign-examples.sh}, never by hand.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DemoMessagesTest extends PostgresIntegrationTest {

    private static final Path MESSAGES = Path.of("demo/messages");
    private static final String PATH = "/v1/payments/instructions";
    private static final String PROBLEM = "urn:iso20022-processor:problem:";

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
    void everyDemoMessageGetsTheAnswerTheDemoScriptExpects() throws IOException {
        send("01-valid.xml").statusCode(202).header("Location", PATH + "/DEMO-SEND-0001");
        send("02-duplicate.xml").statusCode(202).header("Location", PATH + "/DEMO-SEND-0001");
        send("03-conflict-same-msgid.xml")
                .statusCode(409)
                .body("type", equalTo(PROBLEM + "duplicate-message-id-payload-mismatch"));
        send("04-invalid-xsd.xml").statusCode(400).body("type", equalTo(PROBLEM + "xsd-validation-failed"));
        send("05-tampered-signature.xml").statusCode(401).body("type", equalTo(PROBLEM + "signature-invalid"));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_instruction", Integer.class))
                .as("only the valid message was stored, and only once")
                .isEqualTo(1);
    }

    private ValidatableResponse send(String file) throws IOException {
        return given().config(RAW_XML)
                .port(port)
                .contentType("application/xml")
                .body(Files.readAllBytes(MESSAGES.resolve(file)))
                .when()
                .post(PATH)
                .then();
    }
}
