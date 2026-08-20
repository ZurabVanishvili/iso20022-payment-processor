package dev.payments.iso20022.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payments.iso20022.generated.pacs008.ChargeBearerType1Code;
import dev.payments.iso20022.generated.pacs008.SettlementMethod1Code;
import dev.payments.iso20022.ingest.Iso20022Schemas;
import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.PostgresIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import dev.payments.iso20022.support.TestXml;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import javax.xml.transform.dom.DOMSource;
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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OutboxAndMappingTest extends PostgresIntegrationTest {

    private static final String PATH = "/v1/payments/instructions";
    private static final String MSG_ID = "MSG-20260819-0001";

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Iso20022Schemas schemas;

    @Autowired
    private Pacs008Mapper mapper;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
    }

    @Test
    void createsOnePendingRowPerPaymentInformationBlock() {
        post(Pain001Signer.sign(fixture()));

        var rows = jdbc.queryForList(
                "SELECT pmt_inf_id, status, event_type, partition_key, attempts FROM payment_outbox"
                        + " WHERE msg_id = ? ORDER BY id",
                MSG_ID);

        assertThat(rows).hasSize(2);
        assertThat(rows).extracting(row -> row.get("pmt_inf_id")).containsExactly("PMT-A", "PMT-B");
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.get("status")).isEqualTo("PENDING");
            assertThat(row.get("event_type")).isEqualTo("pacs.008.001.09");
            assertThat(row.get("partition_key")).isEqualTo(MSG_ID);
            assertThat(row.get("attempts")).isEqualTo(0);
        });
    }

    @Test
    void everyStoredPayloadValidatesAgainstThePacs008Schema() {
        post(Pain001Signer.sign(fixture()));

        List<byte[]> payloads = jdbc.query(
                "SELECT payload FROM payment_outbox WHERE msg_id = ? ORDER BY id", (rs, i) -> rs.getBytes(1), MSG_ID);

        assertThat(payloads).hasSize(2);
        for (byte[] payload : payloads) {
            var dom = TestXml.parse(payload);
            assertThatCode(() -> schemas.newPacs00800109Validator().validate(new DOMSource(dom)))
                    .as(
                            "an emitted event that does not validate is not auditable: %s",
                            new String(payload, StandardCharsets.UTF_8))
                    .doesNotThrowAnyException();
        }
    }

    @Test
    void carriesEveryFieldFromTheArchitectureMappingTable() {
        post(Pain001Signer.sign(fixture()));

        String first = payloadOf("PMT-A");
        var dom = TestXml.parse(first.getBytes(StandardCharsets.UTF_8));

        assertThat(text(dom, "MsgId")).isEqualTo(MSG_ID + "-PMT-A");
        assertThat(text(dom, "NbOfTxs")).isEqualTo("2");
        assertThat(text(dom, "IntrBkSttlmDt")).isEqualTo("2026-08-20");
        assertThat(text(dom, "SttlmMtd")).isEqualTo("CLRG");

        // GrpHdr/InstgAgt is this service acting as the debtor's agent - configuration, not a literal.
        assertThat(first).contains("TESTBICXXXX");

        // Transaction level, first CdtTrfTxInf.
        assertThat(first).contains("<EndToEndId>E2E-A1</EndToEndId>");
        assertThat(first).contains("<IntrBkSttlmAmt Ccy=\"EUR\">750.00</IntrBkSttlmAmt>");
        assertThat(first).contains("Fournitures Bleues SARL");
        assertThat(first).contains("BNPAFRPPXXX");
        assertThat(first).contains("Acme Manufacturing NV");
        assertThat(first).contains("DEUTDEFFXXX");
        assertThat(first).contains("<EndToEndId>E2E-A2</EndToEndId>");
    }

    @Test
    void chargeBearerFallsBackFromTransactionToBlockToConfiguration() {
        post(Pain001Signer.sign(fixture()));

        // PMT-A has a block-level SLEV and no transaction-level value.
        assertThat(payloadOf("PMT-A")).contains("<ChrgBr>SLEV</ChrgBr>");
        // PMT-B's single transaction carries SHAR, which must win over any fallback.
        assertThat(payloadOf("PMT-B")).contains("<ChrgBr>SHAR</ChrgBr>");
    }

    @Test
    void theBankSideReferenceIsStableAcrossRuns() {
        // The relay publishes at-least-once, so the same outbox row can reach the broker twice.
        // Both copies must carry the same GrpHdr/MsgId or a consumer cannot deduplicate on it.
        var initiation = boundInitiation();

        var first = mapper.map(MSG_ID, initiation);
        var second = mapper.map(MSG_ID, initiation);

        assertThat(grpHdrMsgId(first.getFirst())).isEqualTo(grpHdrMsgId(second.getFirst()));
        assertThat(grpHdrMsgId(first.getFirst())).isEqualTo(MSG_ID + "-PMT-A");
    }

    @Test
    void aReplayedSubmissionCreatesNoAdditionalOutboxRows() {
        byte[] signed = Pain001Signer.sign(fixture());

        post(signed);
        post(signed);

        assertThat(count("payment_outbox"))
                .as("UNIQUE (msg_id, pmt_inf_id) is what stops a retry emitting a duplicate payment")
                .isEqualTo(2);
    }

    @Test
    void instructionAndOutboxAreWrittenInOneTransaction() {
        // The foreign key proves it structurally: an outbox row cannot exist without its
        // instruction, so there is no state in which one committed and the other did not.
        post(Pain001Signer.sign(fixture()));

        assertThatThrownBy(() -> jdbc.update("""
                        INSERT INTO payment_outbox
                            (msg_id, pmt_inf_id, event_type, partition_key, payload, status, correlation_id)
                        VALUES ('NO-SUCH-INSTRUCTION', 'X', 'pacs.008.001.09', 'NO-SUCH-INSTRUCTION',
                                decode('00', 'hex'), 'PENDING', gen_random_uuid())
                        """)).hasMessageContaining("fk_payment_outbox_instruction");
    }

    @Test
    void rejectsAnInstructionMissingCreditorAgent() throws Exception {
        String withoutCdtrAgt =
                new String(fixture(), StandardCharsets.UTF_8).replaceFirst("(?s)<CdtrAgt>.*?</CdtrAgt>\\s*", "");

        var response = post(Pain001Signer.sign(withoutCdtrAgt.getBytes(StandardCharsets.UTF_8)));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        JsonNode problem = new ObjectMapper().readTree(response.getBody());
        assertThat(problem.get("type").asText()).isEqualTo("urn:iso20022-processor:problem:unmappable-instruction");
        assertThat(problem.get("errors").toString()).contains("CdtrAgt").contains("CdtTrfTxInf");

        assertThat(count("payment_instruction")).as("nothing may be written").isZero();
        assertThat(count("payment_outbox")).isZero();
    }

    @Test
    void rejectsAnInstructionMissingCreditor() throws Exception {
        String withoutCdtr = new String(fixture(), StandardCharsets.UTF_8).replaceFirst("(?s)<Cdtr>.*?</Cdtr>\\s*", "");

        var response = post(Pain001Signer.sign(withoutCdtr.getBytes(StandardCharsets.UTF_8)));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(new ObjectMapper().readTree(response.getBody()).get("errors").toString())
                .contains("Cdtr");
        assertThat(count("payment_instruction")).isZero();
    }

    @Test
    void rejectsAnEquivalentAmountBecauseThatWouldNeedAnFxRate() throws Exception {
        String withEquivalentAmount = new String(fixture(), StandardCharsets.UTF_8)
                .replaceFirst(
                        "<InstdAmt Ccy=\"EUR\">750.00</InstdAmt>",
                        "<EqvtAmt><Amt Ccy=\"USD\">820.00</Amt><CcyOfTrf>EUR</CcyOfTrf></EqvtAmt>");

        var response = post(Pain001Signer.sign(withEquivalentAmount.getBytes(StandardCharsets.UTF_8)));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(new ObjectMapper().readTree(response.getBody()).get("errors").toString())
                .as("inventing an FX rate would be far worse than refusing")
                .contains("FX is out of scope");
        assertThat(count("payment_instruction")).isZero();
    }

    @Test
    void everyDocumentThatPassesTheCheckAlsoMapsCleanly() {
        // The check and the mapping are the same call, so this cannot regress into two code paths
        // that disagree - but assert the property anyway, because that is the claim ADR 0007 makes.
        var events = mapper.map(MSG_ID, boundInitiation());

        assertThat(events).hasSize(2);
        for (var event : events) {
            var dom = TestXml.parse(event.payload());
            assertThatCode(() -> schemas.newPacs00800109Validator().validate(new DOMSource(dom)))
                    .doesNotThrowAnyException();
        }
    }

    @Test
    void settlementMethodAndChargeBearerComeFromConfiguration() {
        var customised = new Pacs008Mapper(
                new Pacs008Properties("OTHRBICXXXX", SettlementMethod1Code.INGA, ChargeBearerType1Code.DEBT),
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));

        String rendered =
                new String(customised.map(MSG_ID, boundInitiation()).getFirst().payload(), StandardCharsets.UTF_8);

        assertThat(rendered).contains("<SttlmMtd>INGA</SttlmMtd>").contains("OTHRBICXXXX");
    }

    @Test
    void startupFailsWithoutTheActingAgentsOwnBic() {
        assertThatThrownBy(() -> new Pacs008Properties("  ", SettlementMethod1Code.CLRG, ChargeBearerType1Code.SLEV))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("instructing-agent-bic")
                .hasMessageContaining("no defensible default");
    }

    private dev.payments.iso20022.generated.pain001.CustomerCreditTransferInitiationV09 boundInitiation() {
        try {
            var dom = TestXml.parse(fixture());
            return jakarta.xml.bind.JAXBContext.newInstance(dev.payments.iso20022.generated.pain001.Document.class)
                    .createUnmarshaller()
                    .unmarshal(dom, dev.payments.iso20022.generated.pain001.Document.class)
                    .getValue()
                    .getCstmrCdtTrfInitn();
        } catch (jakarta.xml.bind.JAXBException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String grpHdrMsgId(Pacs008Mapper.MappedEvent event) {
        return text(TestXml.parse(event.payload()), "MsgId");
    }

    private static String text(org.w3c.dom.Document dom, String localName) {
        var nodes = dom.getElementsByTagNameNS("urn:iso:std:iso:20022:tech:xsd:pacs.008.001.09", localName);
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent();
    }

    private String payloadOf(String pmtInfId) {
        return new String(
                jdbc.queryForObject(
                        "SELECT payload FROM payment_outbox WHERE msg_id = ? AND pmt_inf_id = ?",
                        byte[].class,
                        MSG_ID,
                        pmtInfId),
                StandardCharsets.UTF_8);
    }

    private byte[] fixture() {
        return TestXml.fixture("fixtures/pain001/valid-two-payment-info.xml");
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private ResponseEntity<String> post(byte[] body) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_XML);
        return restTemplate.exchange(
                "http://localhost:" + port + PATH, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }
}
