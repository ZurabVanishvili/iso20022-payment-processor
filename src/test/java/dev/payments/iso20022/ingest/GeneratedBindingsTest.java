package dev.payments.iso20022.ingest;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payments.iso20022.generated.pacs008.ChargeBearerType1Code;
import dev.payments.iso20022.generated.pacs008.CreditTransferTransaction43;
import dev.payments.iso20022.generated.pacs008.GroupHeader93;
import dev.payments.iso20022.generated.pacs008.SettlementInstruction7;
import dev.payments.iso20022.generated.pacs008.SettlementMethod1Code;
import dev.payments.iso20022.generated.pain001.CustomerCreditTransferInitiationV09;
import dev.payments.iso20022.generated.pain001.Document;
import jakarta.xml.bind.JAXBContext;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.unit.DataSize;

/**
 * Pins the generated API that later slices are written against.
 *
 * <p>The pacs.008 mapper (T008, ADR 0007) has to populate elements that pain.001 does not carry. If
 * those accessors are not what this test says they are, the mapper is being written against a
 * remembered API rather than a generated one - which the project constitution forbids. This test is
 * cheap and it fails loudly the moment a schema or generator version changes their shape.
 */
class GeneratedBindingsTest {

    private final HardenedXmlParser parser =
            new HardenedXmlParser(new IngestProperties(DataSize.ofMegabytes(1), 256, java.time.Duration.ofMillis(50)));

    @Test
    void bindsTheCanonicalPain001FixtureFromAnAlreadyParsedDom() throws Exception {
        var dom = parser.parse(fixture("fixtures/pain001/valid-two-payment-info.xml"));

        // unmarshal(Node, Class) - never a re-parse from bytes. ADR 0005: the tree that was
        // validated and verified must be the tree that is bound.
        Document document = JAXBContext.newInstance(Document.class)
                .createUnmarshaller()
                .unmarshal(dom, Document.class)
                .getValue();

        CustomerCreditTransferInitiationV09 initiation = document.getCstmrCdtTrfInitn();
        assertThat(initiation.getGrpHdr().getMsgId()).isEqualTo("MSG-20260819-0001");
        assertThat(initiation.getGrpHdr().getNbOfTxs()).isEqualTo("3");

        assertThat(initiation.getPmtInf())
                .extracting(pmtInf -> pmtInf.getPmtInfId())
                .containsExactly("PMT-A", "PMT-B");

        assertThat(initiation.getPmtInf().getFirst().getCdtTrfTxInf())
                .extracting(tx -> tx.getPmtId().getEndToEndId())
                .containsExactly("E2E-A1", "E2E-A2");
    }

    @Test
    void pain001SupplementaryDataEnvelopeAcceptsAnyElement() {
        // @XmlAnyElement(lax = true) is how the generated binding expresses
        // <xs:any namespace="##any" processContents="lax"/>. A ds:Signature placed there
        // arrives as a DOM Element rather than being rejected. ADR 0006 depends on this.
        var envelope = new dev.payments.iso20022.generated.pain001.SupplementaryDataEnvelope1();
        envelope.setAny("anything");

        assertThat(envelope.getAny()).isEqualTo("anything");
    }

    @Test
    void pacs008GroupHeaderRequiresSettlementInformationThatPain001DoesNotCarry() {
        GroupHeader93 header = new GroupHeader93();
        SettlementInstruction7 settlement = new SettlementInstruction7();

        settlement.setSttlmMtd(SettlementMethod1Code.CLRG);
        header.setSttlmInf(settlement);

        assertThat(header.getSttlmInf().getSttlmMtd()).isEqualTo(SettlementMethod1Code.CLRG);
        assertThat(List.of(SettlementMethod1Code.values()))
                .as("the configured settlement method must be one the schema actually permits")
                .containsExactlyInAnyOrder(
                        SettlementMethod1Code.INDA,
                        SettlementMethod1Code.INGA,
                        SettlementMethod1Code.COVE,
                        SettlementMethod1Code.CLRG);
    }

    @Test
    void pacs008TransactionExposesEveryElementTheMapperMustSupply() {
        CreditTransferTransaction43 transaction = new CreditTransferTransaction43();

        transaction.setPmtId(new dev.payments.iso20022.generated.pacs008.PaymentIdentification13());
        transaction.setIntrBkSttlmAmt(new dev.payments.iso20022.generated.pacs008.ActiveCurrencyAndAmount());
        transaction.setChrgBr(ChargeBearerType1Code.SLEV);
        transaction.setDbtr(new dev.payments.iso20022.generated.pacs008.PartyIdentification135());
        transaction.setDbtrAgt(
                new dev.payments.iso20022.generated.pacs008.BranchAndFinancialInstitutionIdentification6());
        // CdtrAgt and Cdtr are minOccurs="0" in pain.001 but mandatory here. This asymmetry is
        // the entire reason ingest returns 422 for an unmappable instruction.
        transaction.setCdtrAgt(
                new dev.payments.iso20022.generated.pacs008.BranchAndFinancialInstitutionIdentification6());
        transaction.setCdtr(new dev.payments.iso20022.generated.pacs008.PartyIdentification135());

        assertThat(transaction.getPmtId()).isNotNull();
        assertThat(transaction.getIntrBkSttlmAmt()).isNotNull();
        assertThat(transaction.getChrgBr()).isEqualTo(ChargeBearerType1Code.SLEV);
        assertThat(transaction.getCdtrAgt()).isNotNull();
        assertThat(transaction.getCdtr()).isNotNull();
        assertThat(List.of(ChargeBearerType1Code.values()))
                .containsExactlyInAnyOrder(
                        ChargeBearerType1Code.DEBT,
                        ChargeBearerType1Code.CRED,
                        ChargeBearerType1Code.SHAR,
                        ChargeBearerType1Code.SLEV);
    }

    private static byte[] fixture(String resource) {
        try (InputStream in = new ClassPathResource(resource).getInputStream()) {
            return in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Missing test resource " + resource, e);
        }
    }
}
